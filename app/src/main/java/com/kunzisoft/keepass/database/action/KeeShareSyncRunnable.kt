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
import com.kunzisoft.keepass.BuildConfig
import com.kunzisoft.keepass.R
import com.kunzisoft.keepass.database.ContextualDatabase
import com.kunzisoft.keepass.database.element.Group
import com.kunzisoft.keepass.database.element.GroupId
import com.kunzisoft.keepass.database.exception.CorruptedDatabaseException
import com.kunzisoft.keepass.database.exception.DatabaseOutputException
import com.kunzisoft.keepass.database.exception.InvalidCredentialsDatabaseException
import com.kunzisoft.keepass.database.keeshare.KeeShareContainer
import com.kunzisoft.keepass.database.keeshare.KeeShareReference
import com.kunzisoft.keepass.hardware.HardwareKey
import com.kunzisoft.keepass.keeshare.KeeShareSettings
import com.kunzisoft.keepass.utils.AppUtil.getLimits
import com.kunzisoft.keepass.utils.getUriInputStream
import com.kunzisoft.keepass.utils.getUriOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * KeeShare synchronization of each shared group with its container (KeePassXC compatible):
 *  1. read the container (an unreachable container, offline WebDAV for example, is skipped),
 *  2. merge it in the shared group if the reference imports,
 *  3. write the shared group in the container if the reference exports and the content differs,
 *     after checking the container was not modified in the meantime, then read it again
 *     to check that it was entirely written,
 *  4. save the database if the merge modified it.
 *
 * The user can lock the database at any time except during the operations on the database itself
 * ([DatabaseSession]), the synchronization then stops without any error.
 *
 * Optionally, a new reference is first assigned to a group ([configureGroupId]).
 */
class KeeShareSyncRunnable(
    context: Context,
    database: ContextualDatabase,
    private val saveAllowed: Boolean,
    private val configureGroupId: GroupId?,
    private val configureReference: String?,
    private val databaseSession: DatabaseSession,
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
    private var unsavedChanges = false
    private var synchronizedShares = 0
    private var failedShares = 0
    // Reason of the first failure, to show it directly
    private var failureMessage: String? = null

    // TODO Remove after the KeeShare tests, technical report shown by the debug build only
    private val report = StringBuilder()
    private var currentStep = ""

    override fun onActionRun() {
        try {
            // Saved without waiting for the synchronization, to not lose the new reference
            // if the database is locked in the meantime
            databaseSession.withDatabase {
                configureGroup()
                saveChanges()
            }
        } catch (_: DatabaseClosedException) {
            Log.i(TAG, "Database closed before the configuration of the KeeShare group")
            return
        }
        if (!result.isSuccess)
            return
        // The network operations are made without the database lock,
        // a slow or unreachable container does not block the other actions
        synchronized(LOCK) {
            try {
                synchronizeShares()
            } catch (_: DatabaseClosedException) {
                Log.i(TAG, "Database closed, KeeShare synchronization stopped")
                return
            } catch (e: Exception) {
                Log.e(TAG, "KeeShare synchronization failed", e)
                setError(e)
            }
            if (result.isSuccess) {
                try {
                    databaseSession.withDatabase {
                        saveChanges()
                    }
                } catch (_: DatabaseClosedException) {
                    // The container still has the changes, merged at the next opening
                    Log.i(TAG, "Database closed before saving the KeeShare changes")
                }
            }
        }
    }

    private fun saveChanges() {
        if (!unsavedChanges)
            return
        unsavedChanges = false
        // No reload flag, it would close the screens in edition, the group list is refreshed
        if (saveAllowed) {
            // Save the database
            super.onActionRun()
            databaseSaved = result.isSuccess
        } else {
            database.indicateNotSavedData()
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
        unsavedChanges = true
    }

    private fun synchronizeShares() {
        val limits = context.getLimits()
        val databaseUri = database.fileUri
        val shares = databaseSession.withDatabase { database.getKeeShareGroups() }
        shares.forEach { (group, reference) ->
            val groupUuid = group.nodeId.toString()
            val containerUri = KeeShareSettings.getContainerUri(context, databaseUri, groupUuid)
            if (containerUri == null) {
                KeeShareSettings.setStatus(
                    context, databaseUri, groupUuid,
                    KeeShareSettings.Status(System.currentTimeMillis(), KeeShareSettings.State.NOT_CONFIGURED, null)
                )
                addToReport(groupUuid, null, null, null)
                return@forEach
            }
            val status = try {
                synchronizeShare(group, reference, containerUri, limits)
                synchronizedShares++
                KeeShareSettings.Status(System.currentTimeMillis(), KeeShareSettings.State.SUCCESS, null)
            } catch (e: DatabaseClosedException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Unable to synchronize the KeeShare container", e)
                val cause = if (e is UnreachableContainerException) e.cause else e
                // Do not wait again for a provider that does not answer
                val access = if (cause is TimeoutException)
                    ContainerAccess.UNKNOWN else getContainerAccess(containerUri)
                addToReport(groupUuid, containerUri, access, e)
                failedShares++
                failureStatus(access, e, cause).also {
                    if (failureMessage == null)
                        failureMessage = it.message
                }
            }
            KeeShareSettings.setStatus(context, databaseUri, groupUuid, status)
        }
    }

    /**
     * Distinguish a container temporarily unreachable, retried later,
     * from an error that needs an action of the user
     */
    private fun failureStatus(
        access: ContainerAccess,
        exception: Exception,
        cause: Throwable?
    ): KeeShareSettings.Status {
        val (state, message) = when {
            // Once DAVx5 is updated, the old location is only missing
            exception is OldDavx5Exception && access != ContainerAccess.MISSING ->
                KeeShareSettings.State.ERROR to context.getString(R.string.keeshare_error_old_davx5)
            exception is InvalidCredentialsDatabaseException ->
                KeeShareSettings.State.ERROR to context.getString(R.string.keeshare_error_password)
            exception is CorruptedDatabaseException ->
                KeeShareSettings.State.ERROR to context.getString(R.string.keeshare_error_corrupted)
            cause is SecurityException || access == ContainerAccess.DENIED ->
                KeeShareSettings.State.ERROR to context.getString(R.string.keeshare_error_permission)
            access == ContainerAccess.MISSING ->
                KeeShareSettings.State.ERROR to context.getString(R.string.keeshare_error_missing)
            cause is TimeoutException ->
                KeeShareSettings.State.OFFLINE to context.getString(R.string.keeshare_error_timeout)
            else -> {
                val state = if (exception is UnreachableContainerException)
                    KeeShareSettings.State.OFFLINE else KeeShareSettings.State.ERROR
                state to (cause?.message ?: (cause ?: exception).javaClass.simpleName)
            }
        }
        return KeeShareSettings.Status(System.currentTimeMillis(), state, message)
    }

    private enum class ContainerAccess {
        KNOWN, MISSING, DENIED, UNKNOWN
    }

    /**
     * Ask the document provider if it still knows the container. A provider can assign a new
     * identifier to a file deleted then created again (DAVx5 does it when it lists the folder
     * in the meantime): the location stored here is then definitively invalid, even if
     * a file with the same name exists.
     */
    private fun getContainerAccess(uri: Uri): ContainerAccess {
        if (uri.scheme != "content")
            return ContainerAccess.UNKNOWN
        return try {
            withTimeout(READ_TIMEOUT_SECONDS) {
                context.contentResolver.query(
                    uri,
                    arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                    null, null, null
                ).use { cursor ->
                    // DocumentsProvider returns null if the document is not found
                    if (cursor?.moveToFirst() == true)
                        ContainerAccess.KNOWN
                    else
                        ContainerAccess.MISSING
                }
            }
        } catch (_: SecurityException) {
            ContainerAccess.DENIED
        } catch (e: Exception) {
            Log.w(TAG, "Unable to check the KeeShare container", e)
            ContainerAccess.UNKNOWN
        }
    }

    /**
     * Technical description of a failure, without any content of the database.
     * No [containerUri] if none is stored for this group and this database location.
     */
    private fun addToReport(
        groupUuid: String,
        containerUri: Uri?,
        access: ContainerAccess?,
        exception: Exception?
    ) {
        if (!BuildConfig.DEBUG)
            return
        val description = StringBuilder().apply {
            appendLine("Group: $groupUuid")
            appendLine("Container: ${containerUri ?: "no location stored for this database"}")
            if (containerUri != null) {
                val permission = context.contentResolver.persistedUriPermissions
                    .find { it.uri == containerUri }
                appendLine("Persisted permission: read=${permission?.isReadPermission == true}" +
                        " write=${permission?.isWritePermission == true}")
                appendLine("Document in provider: $access")
                appendLine("Step: $currentStep")
            }
        }
        // The exception is already in the log
        description.lineSequence().filter { it.isNotEmpty() }.forEach { Log.i(TAG, it) }
        report.append(description)
        exception?.let { report.appendLine(it.stackTraceToString()) }
        report.appendLine()
    }

    /**
     * Trace each step, attempt and error in the log of the debug build,
     * without any content of the database
     */
    private fun logDebug(message: String, exception: Exception? = null) {
        if (!BuildConfig.DEBUG)
            return
        if (exception == null)
            Log.d(TAG, "KeeShare: $message")
        else
            Log.w(TAG, "KeeShare: $message", exception)
    }

    /**
     * Wait before a new attempt, the database can be used and locked in the meantime
     */
    private fun waitBeforeRetry(seconds: Long) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (System.nanoTime() < end) {
            if (databaseSession.isClosed)
                throw DatabaseClosedException()
            TimeUnit.MILLISECONDS.sleep(CLOSED_CHECK_INTERVAL_MILLISECONDS)
        }
    }

    @Throws(Exception::class)
    private fun synchronizeShare(
        group: Group,
        reference: KeeShareReference,
        containerUri: Uri,
        limits: com.kunzisoft.keepass.database.crypto.kdf.Limits
    ) {
        if (containerUri.authority == OLD_DAVX5_AUTHORITY)
            throw OldDavx5Exception()
        val contentResolver = context.contentResolver
        // Last content sent, if the container only received a part of it
        var incompleteWrite: ByteArray? = null
        var failedReads = 0
        var attempt = 1
        while (attempt <= MAX_ATTEMPTS) {
            // 1. Read the container, empty or absent if new
            currentStep = "read metadata, attempt $attempt"
            val containerMetadata = readMetadata(containerUri)
            currentStep = "read container, attempt $attempt, $failedReads failed reads"
            logDebug("$currentStep, $containerMetadata")
            val containerBytes = try {
                readContainer(containerUri)
            } catch (e: UnreachableContainerException) {
                // The file can be temporarily not readable, if it is replaced by another device
                if (!e.isTemporary || failedReads >= READ_RETRY_DELAYS_SECONDS.size)
                    throw e
                val delay = READ_RETRY_DELAYS_SECONDS[failedReads++]
                logDebug("container not readable, new read in $delay s", e)
                waitBeforeRetry(delay)
                continue
            }
            // The rest of an interrupted write contains nothing to merge, write it again
            val isIncompleteWrite = incompleteWrite?.let {
                KeeShareContainer.isIncompleteCopy(containerBytes, it)
            } == true
            // 2. Merge and build the new container content, in memory
            currentStep = "merge and export, ${containerBytes.size} bytes read, attempt $attempt" +
                    ", $failedReads failed reads"
            logDebug(currentStep)
            val bytes = try {
                if (incompleteWrite != null && isIncompleteWrite && databaseSession.isClosed) {
                    // Do not leave a damaged container, the content to write is already known
                    incompleteWrite
                } else {
                    databaseSession.withDatabase {
                        mergeAndExport(
                            group,
                            reference,
                            if (isIncompleteWrite) ByteArray(0) else containerBytes,
                            limits
                        )
                    }?.toByteArray() ?: return
                }
            } catch (e: CorruptedDatabaseException) {
                // Another device may still be sending the container, read it again later
                if (failedReads >= READ_RETRY_DELAYS_SECONDS.size)
                    throw e
                Log.w(TAG, "KeeShare container incomplete or damaged, ${containerBytes.size} bytes read")
                val delay = READ_RETRY_DELAYS_SECONDS[failedReads++]
                logDebug("container incomplete or damaged, new read in $delay s", e)
                waitBeforeRetry(delay)
                continue
            }
            // Do not overwrite a container modified since it was read, merge it again
            currentStep = "check container before writing, attempt $attempt"
            if (containerMetadata != null && containerMetadata != readMetadata(containerUri)) {
                Log.i(TAG, "KeeShare container modified during the synchronization, attempt $attempt")
                attempt++
                continue
            }
            // 3. Write the container and check its content
            currentStep = "write container, ${bytes.size} bytes, attempt $attempt"
            logDebug(currentStep)
            withTimeout(WRITE_TIMEOUT_SECONDS) {
                contentResolver.getUriOutputStream(containerUri)?.use { outputStream ->
                    outputStream.write(bytes)
                } ?: throw UnreachableContainerException(null)
            }
            currentStep = "check written container, ${bytes.size} bytes, attempt $attempt"
            when (checkWrittenContainer(containerUri, containerBytes, bytes)) {
                WriteResult.COMPLETE -> return
                WriteResult.INCOMPLETE -> incompleteWrite = bytes
                // Written by another device in the meantime, merge it
                WriteResult.REPLACED -> incompleteWrite = null
            }
            Log.w(TAG, "KeeShare container not written as expected, attempt $attempt")
            attempt++
        }
        if (incompleteWrite != null)
            throw CorruptedDatabaseException()
        throw DatabaseOutputException("Container modified continuously")
    }

    private fun readContainer(uri: Uri): ByteArray {
        return withTimeout(READ_TIMEOUT_SECONDS) {
            context.contentResolver.getUriInputStream(uri)?.use { it.readBytes() }
                ?: throw UnreachableContainerException(null)
        }
    }

    private enum class WriteResult {
        COMPLETE, INCOMPLETE, REPLACED
    }

    /**
     * Read the container until it has the [written] content. A document provider can send
     * the file after the stream is closed, and without any error if it fails (DAVx5 does it).
     * An [UnreachableContainerException] is thrown if the container still has its [previous] content.
     */
    private fun checkWrittenContainer(
        uri: Uri,
        previous: ByteArray,
        written: ByteArray
    ): WriteResult {
        for (delay in WRITE_CHECK_DELAYS_SECONDS) {
            TimeUnit.SECONDS.sleep(delay)
            val isLastCheck = delay == WRITE_CHECK_DELAYS_SECONDS.last()
            val content = try {
                readContainer(uri)
            } catch (e: UnreachableContainerException) {
                // The file can be temporarily not readable while it is replaced
                logDebug("written container not readable", e)
                if (isLastCheck || e.cause is TimeoutException)
                    throw e
                continue
            }
            logDebug("written container read, ${content.size} of ${written.size} bytes")
            when {
                content.contentEquals(written) -> return WriteResult.COMPLETE
                content.contentEquals(previous) -> if (isLastCheck)
                    throw UnreachableContainerException(
                        IOException(context.getString(R.string.keeshare_error_not_written))
                    )
                KeeShareContainer.isIncompleteCopy(content, written) -> if (isLastCheck)
                    return WriteResult.INCOMPLETE
                else -> return WriteResult.REPLACED
            }
        }
        return WriteResult.INCOMPLETE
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
                unsavedChanges = true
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

    private class OldDavx5Exception : Exception()

    private class UnreachableContainerException(cause: Throwable?) : Exception(cause) {
        // Do not wait again for a provider that does not answer or a missing document
        val isTemporary: Boolean
            get() = cause is IOException && cause !is FileNotFoundException
    }

    /**
     * Opening of the database during which the synchronization was requested
     */
    interface DatabaseSession {
        /** True as soon as the database is locked, even if it is opened again */
        val isClosed: Boolean

        /**
         * Run [action] alone on the database, which can't be locked in the meantime
         * @throws DatabaseClosedException if the database is closed
         */
        fun <T> withDatabase(action: () -> T): T
    }

    class DatabaseClosedException : Exception()

    override fun onFinishRun() {
        result.data = Bundle().apply {
            putBoolean(KEESHARE_DATABASE_MODIFIED_KEY, databaseModified)
            putBoolean(KEESHARE_DATABASE_SAVED_KEY, databaseSaved)
            putInt(KEESHARE_SYNCHRONIZED_KEY, synchronizedShares)
            putInt(KEESHARE_FAILED_KEY, failedShares)
            putString(KEESHARE_FAILURE_MESSAGE_KEY, failureMessage)
            putBoolean(KEESHARE_CONFIGURED_KEY, configureGroupId != null)
            if (BuildConfig.DEBUG) {
                // Error outside of the shares, the save of the database for example
                if (!result.isSuccess) {
                    report.appendLine("Synchronization or save of the database: ${result.message}")
                    result.exception?.let { report.appendLine(it.stackTraceToString()) }
                }
                if (report.isNotEmpty())
                    putString(KEESHARE_REPORT_KEY, report.toString())
            }
        }
        super.onFinishRun()
    }

    companion object {
        private val TAG = KeeShareSyncRunnable::class.java.name
        private val LOCK = Any()
        private val EXECUTOR: ExecutorService = Executors.newCachedThreadPool()
        // DAVx5 before 4.4.5 can return the old content of a file modified by another device,
        // whose changes would be overwritten. The recent versions have another authority.
        private const val OLD_DAVX5_AUTHORITY = "at.bitfire.davdroid.webdav"
        private const val MAX_ATTEMPTS = 3
        private const val READ_TIMEOUT_SECONDS = 30L
        private const val WRITE_TIMEOUT_SECONDS = 60L
        // Delay before each new read of a container not readable, incomplete or damaged
        private val READ_RETRY_DELAYS_SECONDS = longArrayOf(2, 5, 10)
        private const val CLOSED_CHECK_INTERVAL_MILLISECONDS = 200L
        // Delay before each check of the written container, increasing
        private val WRITE_CHECK_DELAYS_SECONDS = longArrayOf(0, 1, 2, 4, 8, 15, 30)

        const val KEESHARE_DATABASE_MODIFIED_KEY = "KEESHARE_DATABASE_MODIFIED_KEY"
        const val KEESHARE_DATABASE_SAVED_KEY = "KEESHARE_DATABASE_SAVED_KEY"
        const val KEESHARE_SYNCHRONIZED_KEY = "KEESHARE_SYNCHRONIZED_KEY"
        const val KEESHARE_FAILED_KEY = "KEESHARE_FAILED_KEY"
        const val KEESHARE_FAILURE_MESSAGE_KEY = "KEESHARE_FAILURE_MESSAGE_KEY"
        const val KEESHARE_CONFIGURED_KEY = "KEESHARE_CONFIGURED_KEY"
        const val KEESHARE_REPORT_KEY = "KEESHARE_REPORT_KEY"
    }
}
