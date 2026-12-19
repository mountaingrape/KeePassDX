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
package com.kunzisoft.keepass.keeshare

import android.content.Context
import android.net.Uri
import androidx.core.content.edit
import androidx.core.net.toUri
import java.security.MessageDigest

/**
 * Settings of KeeShare stored on this device only:
 * the location of the container of each shared group (an Android Uri, the path written
 * by KeePassXC in the reference is meaningless here) and the state of the last synchronization.
 * No secret is stored here, the container password is in the database.
 */
object KeeShareSettings {

    private const val PREFERENCES_NAME = "keeshare"
    private const val PREFIX_URI = "uri|"
    private const val PREFIX_STATUS = "status|"

    enum class State {
        SUCCESS, OFFLINE, ERROR, NOT_CONFIGURED
    }

    data class Status(
        val time: Long,
        val state: State,
        val message: String?
    )

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    /**
     * Key independent of the database location format, a hash to not expose the location
     */
    private fun key(databaseUri: Uri?, groupUuid: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(databaseUri.toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return "$digest|$groupUuid"
    }

    fun getContainerUri(context: Context, databaseUri: Uri?, groupUuid: String): Uri? {
        return preferences(context)
            .getString(PREFIX_URI + key(databaseUri, groupUuid), null)
            ?.toUri()
    }

    fun setContainerUri(context: Context, databaseUri: Uri?, groupUuid: String, containerUri: Uri?) {
        preferences(context).edit {
            val key = PREFIX_URI + key(databaseUri, groupUuid)
            if (containerUri == null)
                remove(key)
            else
                putString(key, containerUri.toString())
        }
    }

    /**
     * All the container locations, their permission must be kept
     */
    fun getAllContainerUris(context: Context): List<Uri> {
        return preferences(context).all.mapNotNull { (key, value) ->
            if (key.startsWith(PREFIX_URI)) (value as? String)?.toUri() else null
        }
    }

    fun getStatus(context: Context, databaseUri: Uri?, groupUuid: String): Status? {
        val value = preferences(context)
            .getString(PREFIX_STATUS + key(databaseUri, groupUuid), null) ?: return null
        return try {
            val parts = value.split(";", limit = 3)
            Status(
                time = parts[0].toLong(),
                state = State.valueOf(parts[1]),
                message = parts.getOrNull(2)?.ifEmpty { null }
            )
        } catch (_: Exception) {
            null
        }
    }

    fun setStatus(context: Context, databaseUri: Uri?, groupUuid: String, status: Status) {
        preferences(context).edit {
            putString(
                PREFIX_STATUS + key(databaseUri, groupUuid),
                "${status.time};${status.state.name};${status.message ?: ""}"
            )
        }
    }
}
