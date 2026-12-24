/*
 * Copyright 2026 Jeremy Jamet / Kunzisoft.
 *
 * This file is part of KeePassDX.
 *
 *  KeePassDX is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  KeePassDX is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with KeePassDX.  If not, see <http://www.gnu.org/licenses/>.
 *
 */
package com.kunzisoft.keepass.tests.keeshare

import com.kunzisoft.keepass.database.crypto.kdf.AesKdf
import com.kunzisoft.keepass.database.crypto.kdf.Limits
import com.kunzisoft.keepass.database.element.Database
import com.kunzisoft.keepass.database.element.DateInstant
import com.kunzisoft.keepass.database.element.Entry
import com.kunzisoft.keepass.database.element.Group
import com.kunzisoft.keepass.database.element.MasterCredential
import com.kunzisoft.keepass.database.element.node.EmptyNodeFilter
import com.kunzisoft.keepass.database.exception.CorruptedDatabaseException
import com.kunzisoft.keepass.database.exception.InvalidCredentialsDatabaseException
import com.kunzisoft.keepass.database.keeshare.KeeShareContainer
import com.kunzisoft.keepass.database.keeshare.KeeShareReference
import com.kunzisoft.keepass.model.DatabaseInfo
import com.kunzisoft.keepass.model.SortedGroupInfo
import org.joda.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KeeShareTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val limits = Limits({ _, _ -> true }, 1)
    private val password = "share-password"

    private class Device(val database: Database, val sharedGroup: Group, val otherGroup: Group)

    private fun newDevice(name: String, reference: KeeShareReference): Device {
        val database = Database()
        database.createData(name, "Root $name", null)
        val root = database.rootGroup!!
        val sharedGroup = database.createGroup()!!.apply { title = "Shared" }
        database.addGroupTo(sharedGroup, root)
        reference.writeTo(sharedGroup.customData)
        val otherGroup = database.createGroup()!!.apply { title = "Personal" }
        database.addGroupTo(otherGroup, root)
        return Device(database, sharedGroup, otherGroup)
    }

    private fun Database.newEntry(parent: Group, title: String, password: String = "secret"): Entry {
        val entry = createEntry()!!
        entry.title = title
        entry.username = "user-$title"
        entry.password = password.toCharArray()
        addEntryTo(entry, parent)
        return entry
    }

    private fun Database.entryTitles(group: Group): Set<String> {
        return getGroupById(group.nodeId)!!.getChildEntries().map { it.title }.toSet()
    }

    /**
     * Same flow as the app: import the container if it exists, export if the content differs
     * @return the new container content, or the same if not written
     */
    private fun sync(device: Device, container: ByteArray?): ByteArray? {
        val database = device.database
        val group = database.getGroupById(device.sharedGroup.nodeId)!!
        val reference = database.getKeeShareReference(group)!!
        var containerFingerprint: String? = null
        if (container != null) {
            containerFingerprint = database.importKeeShareContainer(
                group, reference, container.inputStream(), limits
            ).containerFingerprint
        }
        if (reference.isExporting
            && containerFingerprint != database.getKeeShareFingerprint(group, reference)) {
            val output = ByteArrayOutputStream()
            database.exportKeeShareContainer(
                group, reference, temporaryFolder.newFile(), { output }, limits
            )
            return output.toByteArray()
        }
        return container
    }

    private fun synchronizeReference(keepGroups: Boolean = false) = KeeShareReference(
        type = KeeShareReference.SYNCHRONIZE,
        path = "share.kdbx",
        password = password,
        keepGroups = keepGroups
    )

    @Test
    fun parseKeePassXCReference() {
        // Reference as written by KeePassXC (QXmlStreamWriter + QByteArray::toBase64)
        val uuid = UUID.randomUUID()
        val uuidBytes = java.nio.ByteBuffer.allocate(16)
            .putLong(uuid.mostSignificantBits).putLong(uuid.leastSignificantBits).array()
        val encoder = Base64.getEncoder()
        val xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><KeeShare><Type><Import/><Export/></Type>" +
                "<Group>${encoder.encodeToString(uuidBytes)}</Group>" +
                "<Path>${encoder.encodeToString("../Shares/équipe.kdbx".toByteArray())}</Path>" +
                "<Password>${encoder.encodeToString("pàss".toByteArray())}</Password>" +
                "<KeepGroups>True</KeepGroups></KeeShare>"
        val reference = KeeShareReference.deserialize(encoder.encodeToString(xml.toByteArray()))
        assertNotNull(reference)
        reference!!
        assertEquals(KeeShareReference.SYNCHRONIZE, reference.type)
        assertTrue(reference.isSynchronizing)
        assertEquals(uuid, reference.uuid)
        assertEquals("../Shares/équipe.kdbx", reference.path)
        assertEquals("pàss", reference.password)
        assertTrue(reference.keepGroups)

        // Round trip
        assertEquals(reference, KeeShareReference.deserialize(reference.serialize()))
        // Import only, without KeepGroups (older KeePassXC)
        val importXml = "<?xml version=\"1.0\"?><KeeShare><Type><Import/></Type>" +
                "<Group>${encoder.encodeToString(uuidBytes)}</Group><Path></Path><Password></Password></KeeShare>"
        val importReference = KeeShareReference.deserialize(encoder.encodeToString(importXml.toByteArray()))!!
        assertTrue(importReference.isImporting)
        assertFalse(importReference.isExporting)
        assertFalse(importReference.keepGroups)
        // Invalid
        assertNull(KeeShareReference.deserialize("not base64 xml"))
        val noGroup = "<KeeShare><Type><Export/></Type></KeeShare>"
        assertNull(KeeShareReference.deserialize(encoder.encodeToString(noGroup.toByteArray())))
    }

    @Test
    fun bidirectionalSynchronization() {
        val phone = newDevice("Phone", synchronizeReference())
        val computer = newDevice("Computer", synchronizeReference())
        phone.database.newEntry(phone.sharedGroup, "Bank")
        phone.database.newEntry(phone.otherGroup, "Private")
        computer.database.newEntry(computer.sharedGroup, "Mail")

        // Phone creates the container
        var container = sync(phone, null)
        assertNotNull(container)
        // Computer imports Bank and writes Bank + Mail
        container = sync(computer, container)
        assertEquals(setOf("Bank", "Mail"), computer.database.entryTitles(computer.sharedGroup))
        assertFalse(computer.database.entryTitles(computer.otherGroup).contains("Private"))
        // Phone imports Mail, nothing new to write
        val containerBefore = container
        container = sync(phone, container)
        assertEquals(setOf("Bank", "Mail"), phone.database.entryTitles(phone.sharedGroup))
        assertTrue("Container must not be rewritten when nothing changed", containerBefore === container)
        // Shared group of the computer kept its name and its reference
        val computerShared = computer.database.getGroupById(computer.sharedGroup.nodeId)!!
        assertEquals("Shared", computerShared.title)
        assertNotNull(computer.database.getKeeShareReference(computerShared))

        // Modification on the computer
        val mail = computer.database.getGroupById(computer.sharedGroup.nodeId)!!
            .getChildEntries().first { it.title == "Mail" }
        val updatedMail = Entry(mail).apply {
            password = "new-password".toCharArray()
            lastModificationTime = DateInstant(Instant.now().plus(5000))
        }
        computer.database.updateEntry(updatedMail)
        container = sync(computer, container)
        container = sync(phone, container)
        val phoneMail = phone.database.getGroupById(phone.sharedGroup.nodeId)!!
            .getChildEntries().first { it.title == "Mail" }
        assertEquals("new-password", String(phoneMail.password))
        // Settings of the phone database are not touched by the share
        assertEquals("Phone", phone.database.name)
        assertEquals("Root Phone", phone.database.rootGroup!!.title)
    }

    @Test
    fun noDuplicateHistoryOnRepeatedSync() {
        val phone = newDevice("Phone", synchronizeReference())
        val computer = newDevice("Computer", synchronizeReference())
        phone.database.newEntry(phone.sharedGroup, "Bank")
        var container = sync(phone, null)
        repeat(3) {
            container = sync(computer, container)
            container = sync(phone, container)
        }
        val bank = phone.database.getGroupById(phone.sharedGroup.nodeId)!!.getChildEntries().first()
        assertEquals(0, bank.getHistory().size)
        val computerBank = computer.database.getGroupById(computer.sharedGroup.nodeId)!!.getChildEntries().first()
        assertEquals(0, computerBank.getHistory().size)
    }

    @Test
    fun deletionIsPropagated() {
        val phone = newDevice("Phone", synchronizeReference())
        val computer = newDevice("Computer", synchronizeReference())
        phone.database.newEntry(phone.sharedGroup, "Bank")
        phone.database.newEntry(phone.sharedGroup, "Old")
        var container = sync(phone, null)
        container = sync(computer, container)
        assertEquals(setOf("Bank", "Old"), computer.database.entryTitles(computer.sharedGroup))

        // Definitive deletion on the computer, later than the modification
        Thread.sleep(1100)
        val old = computer.database.getGroupById(computer.sharedGroup.nodeId)!!
            .getChildEntries().first { it.title == "Old" }
        computer.database.deleteEntry(old)
        container = sync(computer, container)
        sync(phone, container)
        assertEquals(setOf("Bank"), phone.database.entryTitles(phone.sharedGroup))
    }

    @Test
    fun entryMovedOutOfTheShareStaysOut() {
        val phone = newDevice("Phone", synchronizeReference())
        val computer = newDevice("Computer", synchronizeReference())
        phone.database.newEntry(phone.sharedGroup, "Bank")
        var container = sync(phone, null)
        container = sync(computer, container)

        // The phone moves the entry in its personal group
        Thread.sleep(1100)
        val bank = phone.database.getGroupById(phone.sharedGroup.nodeId)!!.getChildEntries().first()
        phone.database.moveEntryTo(bank, phone.database.getGroupById(phone.otherGroup.nodeId)!!)
        // The computer still shares it
        container = sync(computer, container)
        sync(phone, container)
        assertTrue(phone.database.entryTitles(phone.sharedGroup).isEmpty())
        assertEquals(setOf("Bank"), phone.database.entryTitles(phone.otherGroup))
    }

    @Test
    fun keepGroupsSharesSubGroups() {
        val phone = newDevice("Phone", synchronizeReference(keepGroups = true))
        val computer = newDevice("Computer", synchronizeReference(keepGroups = true))
        val subGroup = phone.database.createGroup()!!.apply { title = "Sub" }
        phone.database.addGroupTo(subGroup, phone.sharedGroup)
        phone.database.newEntry(subGroup, "Deep")
        val container = sync(phone, null)
        sync(computer, container)
        val computerShared = computer.database.getGroupById(computer.sharedGroup.nodeId)!!
        val computerSub = computerShared.getChildGroups().first()
        assertEquals("Sub", computerSub.title)
        assertEquals(listOf("Deep"), computerSub.getChildEntries().map { it.title })
    }

    @Test
    fun withoutKeepGroupsOnlyDirectEntriesAreShared() {
        val phone = newDevice("Phone", synchronizeReference(keepGroups = false))
        val computer = newDevice("Computer", synchronizeReference(keepGroups = false))
        val subGroup = phone.database.createGroup()!!.apply { title = "Sub" }
        phone.database.addGroupTo(subGroup, phone.sharedGroup)
        phone.database.newEntry(subGroup, "Deep")
        phone.database.newEntry(phone.sharedGroup, "Direct")
        val container = sync(phone, null)
        sync(computer, container)
        val computerShared = computer.database.getGroupById(computer.sharedGroup.nodeId)!!
        assertTrue(computerShared.getChildGroups().isEmpty())
        assertEquals(setOf("Direct"), computer.database.entryTitles(computerShared))
    }

    @Test
    fun containerIsAPasswordProtectedDatabase() {
        val phone = newDevice("Phone", synchronizeReference())
        phone.database.newEntry(phone.sharedGroup, "Bank", "bank-password")
        val container = sync(phone, null)!!

        // Readable as a standard database with the share password
        val read = Database()
        read.loadData(
            container.inputStream(),
            MasterCredential(password.toCharArray()),
            { _, _ -> ByteArray(0) },
            readOnly = true,
            allowUserVerification = false,
            cacheDirectory = temporaryFolder.newFolder(),
            limits = limits,
            fixDuplicateUUID = false,
            progressTaskUpdater = null
        )
        val root = read.rootGroup!!
        assertEquals("Shared", root.title)
        assertNull("The reference must not be exported", read.getKeeShareReference(root))
        val bank = root.getChildEntries().single()
        assertEquals("Bank", bank.title)
        assertEquals("bank-password", String(bank.password))
        read.clearAndClose()

        // Not with another password
        val wrong = Database()
        try {
            wrong.loadData(
                container.inputStream(),
                MasterCredential("wrong".toCharArray()),
                { _, _ -> ByteArray(0) },
                readOnly = true,
                allowUserVerification = false,
                cacheDirectory = temporaryFolder.newFolder(),
                limits = limits,
                fixDuplicateUUID = false,
                progressTaskUpdater = null
            )
            fail("Container opened with a wrong password")
        } catch (_: InvalidCredentialsDatabaseException) {
        }
    }

    @Test
    fun incompleteOrDamagedContainerIsNotMerged() {
        val phone = newDevice("Phone", synchronizeReference())
        val computer = newDevice("Computer", synchronizeReference())
        repeat(20) { phone.database.newEntry(phone.sharedGroup, "Entry $it") }
        val container = sync(phone, null)!!

        val damaged = container.copyOf().apply { this[size / 2] = (this[size / 2] + 1).toByte() }
        val invalidContainers = listOf(
            container.copyOf(4),
            container.copyOf(container.size / 2),
            container.copyOf(container.size * 3 / 4),
            container.copyOf(container.size - 40),
            damaged
        )
        invalidContainers.forEach { invalidContainer ->
            try {
                sync(computer, invalidContainer)
                fail("Invalid container of ${invalidContainer.size} bytes accepted")
            } catch (_: CorruptedDatabaseException) {
            }
            assertTrue(computer.database.entryTitles(computer.sharedGroup).isEmpty())
        }

        // Still readable once complete
        sync(computer, container)
        assertEquals(20, computer.database.entryTitles(computer.sharedGroup).size)
    }

    @Test
    fun incompleteCopyIsTheBeginningOfTheContent() {
        val expected = byteArrayOf(1, 2, 3)
        assertTrue(KeeShareContainer.isIncompleteCopy(byteArrayOf(), expected))
        assertTrue(KeeShareContainer.isIncompleteCopy(byteArrayOf(1, 2), expected))
        assertFalse(KeeShareContainer.isIncompleteCopy(byteArrayOf(1, 2, 3), expected))
        assertFalse(KeeShareContainer.isIncompleteCopy(byteArrayOf(1, 4), expected))
        assertFalse(KeeShareContainer.isIncompleteCopy(byteArrayOf(1, 2, 3, 4), expected))
    }

    @Test
    fun onlyAGroupWithAnActiveReferenceIsShown() {
        val database = DatabaseInfo()
        database.createData("Phone", "Root", null)
        val root = database.rootGroup!!
        fun addGroup(name: String, reference: KeeShareReference?) {
            val group = database.createGroup()!!.apply { title = name }
            database.addGroupTo(group, root)
            reference?.writeTo(group.customData)
        }
        addGroup("Shared", synchronizeReference())
        addGroup("Inactive", KeeShareReference(type = KeeShareReference.INACTIVE, path = "share.kdbx"))
        addGroup("Personal", null)

        val shared = database.getSortedChildrenOf(root.nodeId, false, EmptyNodeFilter())
            .filterIsInstance<SortedGroupInfo>()
            .associate { it.title to it.isShared }
        assertEquals(mapOf("Shared" to true, "Inactive" to false, "Personal" to false), shared)
    }

    @Test
    fun mainDatabaseKdfParametersArePreserved() {
        val phone = newDevice("Phone", synchronizeReference())
        val computer = newDevice("Computer", synchronizeReference())
        phone.database.newEntry(phone.sharedGroup, "Bank")
        val engine = phone.database.kdfEngine!!
        assertTrue(engine is AesKdf)
        engine.setKeyRounds(1_234_567u)
        val seedBefore = engine.getSeed()?.copyOf()

        var container = sync(phone, null)
        container = sync(computer, container)
        computer.database.newEntry(computer.database.getGroupById(computer.sharedGroup.nodeId)!!, "Mail")
        container = sync(computer, container)
        sync(phone, container)

        assertTrue(phone.database.kdfEngine is AesKdf)
        assertEquals(1_234_567uL, phone.database.kdfEngine!!.getKeyRounds())
        assertTrue(seedBefore.contentEquals(phone.database.kdfEngine!!.getSeed()))
    }
}
