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
package com.kunzisoft.keepass.database.keeshare

import com.kunzisoft.keepass.database.element.DateInstant
import com.kunzisoft.keepass.database.element.DeletedObject
import com.kunzisoft.keepass.database.element.binary.BinaryCache
import com.kunzisoft.keepass.database.element.database.DatabaseKDBX
import com.kunzisoft.keepass.database.element.entry.EntryKDBX
import com.kunzisoft.keepass.database.element.group.GroupKDBX
import com.kunzisoft.keepass.database.merge.EntryKDBXCopier
import com.kunzisoft.keepass.utils.readAllBytes
import java.security.MessageDigest
import java.util.UUID

/**
 * Build the content of KeeShare containers, the same way KeePassXC does (ShareExport.cpp):
 *  - the shared group is the root of the container (same UUID), without its KeeShare reference,
 *  - the entries of the shared group with their history and attachments,
 *  - the sub groups and their entries if [KeeShareReference.keepGroups],
 *  - the custom icons used,
 *  - all the deleted objects of the source database.
 */
object KeeShareContainer {

    /**
     * True if [content] is only the beginning of [expected], left by an interrupted write
     */
    fun isIncompleteCopy(content: ByteArray, expected: ByteArray): Boolean {
        return content.size < expected.size
                && content.indices.all { content[it] == expected[it] }
    }

    fun build(
        sourceDatabase: DatabaseKDBX,
        sharedGroup: GroupKDBX,
        keepGroups: Boolean,
        isRAMSufficient: (memoryWanted: ULong) -> Boolean
    ): DatabaseKDBX {
        val container = DatabaseKDBX(sharedGroup.title, sharedGroup.title)
        container.isRecycleBinEnabled = false
        // Same cache directory but independent binaries
        container.binaryCache = BinaryCache().apply {
            cacheDirectory = sourceDatabase.binaryCache.cacheDirectory
        }

        // The root of the container is a copy of the shared group
        val containerRoot = container.rootGroup!!
        container.removeGroupIndex(containerRoot)
        containerRoot.updateWith(sharedGroup, updateParents = false)
        containerRoot.customData.remove(KeeShareReference.CUSTOM_DATA_KEY)
        container.addGroupIndex(containerRoot)

        val usedIcons = mutableSetOf<UUID>()
        val binaryMapping = mutableMapOf<Int, Int>()
        usedIcons.addCustomIcon(sharedGroup)
        copyChildren(
            sourceDatabase, sharedGroup, container, containerRoot,
            keepGroups, usedIcons, binaryMapping, isRAMSufficient
        )

        // Custom icons
        sourceDatabase.iconsManager.doForEachCustomIcon { iconImageCustom, binaryData ->
            if (usedIcons.contains(iconImageCustom.uuid)) {
                container.addCustomIcon(
                    iconImageCustom.uuid,
                    iconImageCustom.name,
                    iconImageCustom.lastModificationTime,
                    false
                ) { _, newBinaryData ->
                    binaryData.getInputDataStream(sourceDatabase.binaryCache).use { inputStream ->
                        newBinaryData?.getOutputDataStream(container.binaryCache).use { outputStream ->
                            inputStream.readAllBytes { buffer ->
                                outputStream?.write(buffer)
                            }
                        }
                    }
                }
            }
        }

        // Push all deletions of the source database
        sourceDatabase.deletedObjects.forEach { deletedObject ->
            container.addDeletedObject(
                DeletedObject(deletedObject.uuid, DateInstant(deletedObject.deletionTime))
            )
        }
        return container
    }

    private fun copyChildren(
        sourceDatabase: DatabaseKDBX,
        sourceGroup: GroupKDBX,
        container: DatabaseKDBX,
        containerGroup: GroupKDBX,
        keepGroups: Boolean,
        usedIcons: MutableSet<UUID>,
        binaryMapping: MutableMap<Int, Int>,
        isRAMSufficient: (memoryWanted: ULong) -> Boolean
    ) {
        sourceGroup.getChildEntries().forEach { sourceEntry ->
            val entryCopy = EntryKDBXCopier.copy(
                sourceEntry, sourceDatabase, container, isRAMSufficient, binaryMapping
            )
            usedIcons.addCustomIcon(sourceEntry)
            sourceEntry.getHistory().forEach { usedIcons.addCustomIcon(it) }
            container.addEntryTo(entryCopy, containerGroup)
        }
        if (keepGroups) {
            sourceGroup.getChildGroups().forEach { sourceChildGroup ->
                val groupCopy = GroupKDBX().apply {
                    updateWith(sourceChildGroup, updateParents = false)
                    customData.remove(KeeShareReference.CUSTOM_DATA_KEY)
                }
                usedIcons.addCustomIcon(sourceChildGroup)
                container.addGroupTo(groupCopy, containerGroup)
                copyChildren(
                    sourceDatabase, sourceChildGroup, container, groupCopy,
                    true, usedIcons, binaryMapping, isRAMSufficient
                )
            }
        }
    }

    private fun MutableSet<UUID>.addCustomIcon(group: GroupKDBX) {
        if (!group.icon.custom.isUnknown)
            add(group.icon.custom.uuid)
    }

    private fun MutableSet<UUID>.addCustomIcon(entry: EntryKDBX) {
        if (!entry.icon.custom.isUnknown)
            add(entry.icon.custom.uuid)
    }

    /**
     * Fingerprint of the shared content of a group, independent of the encryption,
     * used to know if a container must be written again.
     * It takes into account the nodes shared (identifier, modification and location times)
     * and the deleted objects.
     */
    fun fingerprint(
        database: DatabaseKDBX,
        group: GroupKDBX,
        keepGroups: Boolean
    ): String {
        val lines = mutableListOf<String>()
        fun addEntries(currentGroup: GroupKDBX, path: String) {
            currentGroup.getChildEntries().forEach { entry ->
                lines.add("E|${entry.nodeId.id}|$path|${entry.lastModificationTime.toMilliseconds() / 1000}")
            }
            if (keepGroups) {
                currentGroup.getChildGroups().forEach { childGroup ->
                    val childPath = "$path/${childGroup.nodeId.id}"
                    lines.add("G|${childGroup.nodeId.id}|$path|${childGroup.lastModificationTime.toMilliseconds() / 1000}")
                    addEntries(childGroup, childPath)
                }
            }
        }
        addEntries(group, "")
        database.deletedObjects.forEach { deletedObject ->
            lines.add("D|${deletedObject.uuid}")
        }
        lines.sort()
        val messageDigest = MessageDigest.getInstance("SHA-256")
        lines.forEach { messageDigest.update((it + "\n").toByteArray(Charsets.UTF_8)) }
        return messageDigest.digest().joinToString("") { "%02x".format(it) }
    }
}
