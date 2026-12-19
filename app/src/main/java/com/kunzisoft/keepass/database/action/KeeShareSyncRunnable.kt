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
package com.kunzisoft.keepass.database.action

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.util.Log
import com.kunzisoft.keepass.R
import com.kunzisoft.keepass.database.ContextualDatabase
import com.kunzisoft.keepass.database.element.Group
import com.kunzisoft.keepass.database.element.GroupId
import com.kunzisoft.keepass.database.exception.DatabaseOutputException
import com.kunzisoft.keepass.database.exception.InvalidCredentialsDatabaseException
import com.kunzisoft.keepass.database.keeshare.KeeShareReference
import com.kunzisoft.keepass.hardware.HardwareKey
import com.kunzisoft.keepass.keeshare.KeeShareSettings
import com.kunzisoft.keepass.utils.AppUtil.getLimits
import com.kunzisoft.keepass.utils.getUriInputStream
import com.kunzisoft.keepass.utils.getUriOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.Lock
import kotlin.concurrent.withLock

/**
 * KeeShare synchronization of each shared group with its container (KeePassXC compatible):
 *  1. read the container (an unreachable container, offline WebDAV for example, is skipped),
 *  2. merge it in the shared group if the reference imports,
 *  3. write the shared group in the container if the reference exports and the content differs,
 *     after checking the container was not modified in the meantime,
 *  4. save the database if the merge modified it.
 *
 * Optionally, a new reference is first assigned to a group ([configureGroupId]).
 */
class KeeShareSyncRunnable(
    context: Context,
    database: ContextualDatabase,
    private val saveAllowed: Boolean,
    private val configureGroupId: GroupId?,
    private val configureReference: String?,
    private val databaseLock: Lock,
    challengeResponseRetriever: (HardwareKey, ByteArray?) -> ByteArray
) : SaveDatabaseRunnable(
    context,
    database,
    saveAllowed,
    mainCredential = null,
    challengeResponseRetriever
) {

    private var databaseModified = false
    private var databaseSaved = false
    private var synchronizedShares = 0
    private var failedShares = 0

    override fun onActionRun() {
        // The network operations are made without the database lock,
        // a slow or unreachable container does not block the other actions
        synchronized(LOCK) {
            try {
                databaseLock.withLock {
                    configureGroup()
                }
                synchronizeShares()
            } catch (e: Exception) {
                Log.e(TAG, "KeeShare synchronization failed", e)
                setError(e)
            }
            if (databaseModified && result.isSuccess) {
                // No reload flag, it would close the screens in edition, the group list is refreshed
                databaseLock.withLock {
                    if (saveAllowed) {
                        // Save the database
                        super.onActionRun()
                        databaseSaved = result.isSuccess
                    } else {
                        database.indicateNotSavedData()
                    }
                }
            }
        }
    }

    private fun configureGroup() {
        val groupId = configureGroupId ?: return
        val group = database.getGroupById(groupId) ?: return
        val groupKDBX = group.groupKDBX ?: return
        if (configureReference.isNullOrEmpty()) {
            groupKDBX.customData.remove(KeeShareReference.CUSTOM_DATA_KEY)
        } else {
            KeeShareReference.deserialize(configureReference)?.writeTo(groupKDBX.customData)
        }
        group.touch(modified = true, touchParents = false)
        databaseModified = true
    }

    private fun synchronizeShares() {
        val limits = context.getLimits()
        val databaseUri = database.fileUri
        val shares = databaseLock.withLock { database.getKeeShareGroups() }
        shares.forEach { (group, reference) ->
            val groupUuid = group.nodeId.toString()
            val containerUri = KeeShareSettings.getContainerUri(context, databaseUri, groupUuid)
            if (containerUri == null) {
                KeeShareSettings.setStatus(
                    context, databaseUri, groupUuid,
                    KeeShareSettings.Status(System.currentTimeMillis(), KeeShareSettings.State.NOT_CONFIGURED, null)
                )
                return@forEach
            }
            val status = try {
                synchronizeShare(group, reference, containerUri, limits)
                synchronizedShares++
                KeeShareSettings.Status(System.currentTimeMillis(), KeeShareSettings.State.SUCCESS, null)
            } catch (e: UnreachableContainerException) {
                Log.w(TAG, "KeeShare container unreachable", e)
                failedShares++
                KeeShareSettings.Status(System.currentTimeMillis(), KeeShareSettings.State.OFFLINE, e.cause?.message)
            } catch (e: InvalidCredentialsDatabaseException) {
                failedShares++
                KeeShareSettings.Status(
                    System.currentTimeMillis(), KeeShareSettings.State.ERROR,
                    context.getString(R.string.keeshare_error_password)
                )
            } catch (e: Exception) {
                Log.e(TAG, "Unable to synchronize the KeeShare container", e)
                failedShares++
                KeeShareSettings.Status(
                    System.currentTimeMillis(), KeeShareSettings.State.ERROR,
                    e.message ?: e.javaClass.simpleName
                )
            }
            KeeShareSettings.setStatus(context, databaseUri, groupUuid, status)
        }
    }

    @Throws(Exception::class)
    private fun synchronizeShare(
        group: Group,
        reference: KeeShareReference,
        containerUri: Uri,
        limits: com.kunzisoft.keepass.database.crypto.kdf.Limits
    ) {
        val contentResolver = context.contentResolver
        for (attempt in 1..MAX_ATTEMPTS) {
            // 1. Read the container, empty or absent if new
            val containerMetadata = readMetadata(containerUri)
            val containerBytes = withTimeout(READ_TIMEOUT_SECONDS) {
                contentResolver.getUriInputStream(containerUri)?.use { it.readBytes() }
                    ?: throw UnreachableContainerException(null)
            }
            // 2. Merge and build the new container content, in memory
            val output = databaseLock.withLock {
                mergeAndExport(group, reference, containerBytes, limits)
            } ?: return
            // Do not overwrite a container modified since it was read, merge it again
            if (containerMetadata != null && containerMetadata != readMetadata(containerUri)) {
                Log.i(TAG, "KeeShare container modified during the synchronization, attempt $attempt")
                continue
            }
            val bytes = output.toByteArray()
            withTimeout(WRITE_TIMEOUT_SECONDS) {
                contentResolver.getUriOutputStream(containerUri)?.use { outputStream ->
                    outputStream.write(bytes)
                } ?: throw UnreachableContainerException(null)
            }
            return
        }
        throw DatabaseOutputException("Container modified continuously")
    }

    /**
     * @return the new content of the container, null if it doesn't have to be written
     */
    private fun mergeAndExport(
        group: Group,
        reference: KeeShareReference,
        containerBytes: ByteArray,
        limits: com.kunzisoft.keepass.database.crypto.kdf.Limits
    ): ByteArrayOutputStream? {
        // The group may have been deleted or modified since the start
        val groupInDatabase = database.getGroupById(group.nodeId) ?: return null
        val currentReference = database.getKeeShareReference(groupInDatabase) ?: return null
        if (currentReference != reference)
            return null
        var containerFingerprint: String? = null
        if (containerBytes.isNotEmpty()) {
            val importResult = database.importKeeShareContainer(
                groupInDatabase, reference, containerBytes.inputStream(), limits
            )
            if (importResult.databaseModified) {
                databaseModified = true
            }
            containerFingerprint = importResult.containerFingerprint
        }
        if (!reference.isExporting)
            return null
        if (containerFingerprint == database.getKeeShareFingerprint(groupInDatabase, reference))
            return null
        val output = ByteArrayOutputStream()
        database.exportKeeShareContainer(
            groupInDatabase,
            reference,
            File.createTempFile("keeshare_", ".tmp", context.cacheDir),
            { output },
            limits
        )
        return output
    }

    private data class Metadata(val lastModified: Long?, val size: Long?)

    /**
     * Last modification and size of a document, null if not available
     */
    private fun readMetadata(uri: Uri): Metadata? {
        if (uri.scheme != "content")
            return null
        return try {
            withTimeout(READ_TIMEOUT_SECONDS) {
                context.contentResolver.query(
                    uri,
                    arrayOf(
                        DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                        DocumentsContract.Document.COLUMN_SIZE
                    ),
                    null, null, null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        Metadata(
                            lastModified = if (cursor.isNull(0)) null else cursor.getLong(0),
                            size = if (cursor.isNull(1)) null else cursor.getLong(1)
                        )
                    } else null
                }
            }?.takeIf { it.lastModified != null || it.size != null }
        } catch (e: UnreachableContainerException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Unable to read the KeeShare container metadata", e)
            null
        }
    }

    /**
     * Run [action] in a thread, a document provider can block a long time without network
     */
    private fun <T> withTimeout(seconds: Long, action: () -> T): T {
        val future = EXECUTOR.submit<T> { action() }
        return try {
            future.get(seconds, TimeUnit.SECONDS)
        } catch (e: TimeoutException) {
            future.cancel(true)
            throw UnreachableContainerException(e)
        } catch (e: java.util.concurrent.ExecutionException) {
            when (val cause = e.cause) {
                is UnreachableContainerException -> throw cause
                is java.io.IOException,
                is IllegalStateException -> throw UnreachableContainerException(cause)
                is Exception -> throw cause
                else -> throw e
            }
        }
    }

    private class UnreachableContainerException(cause: Throwable?) : Exception(cause)

    override fun onFinishRun() {
        result.data = Bundle().apply {
            putBoolean(KEESHARE_DATABASE_MODIFIED_KEY, databaseModified)
            putBoolean(KEESHARE_DATABASE_SAVED_KEY, databaseSaved)
            putInt(KEESHARE_SYNCHRONIZED_KEY, synchronizedShares)
            putInt(KEESHARE_FAILED_KEY, failedShares)
        }
        super.onFinishRun()
    }

    companion object {
        private val TAG = KeeShareSyncRunnable::class.java.name
        private val LOCK = Any()
        private val EXECUTOR: ExecutorService = Executors.newCachedThreadPool()
        private const val MAX_ATTEMPTS = 3
        private const val READ_TIMEOUT_SECONDS = 30L
        private const val WRITE_TIMEOUT_SECONDS = 60L

        const val KEESHARE_DATABASE_MODIFIED_KEY = "KEESHARE_DATABASE_MODIFIED_KEY"
        const val KEESHARE_DATABASE_SAVED_KEY = "KEESHARE_DATABASE_SAVED_KEY"
        const val KEESHARE_SYNCHRONIZED_KEY = "KEESHARE_SYNCHRONIZED_KEY"
        const val KEESHARE_FAILED_KEY = "KEESHARE_FAILED_KEY"
    }
}
