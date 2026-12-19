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

import android.util.Base64
import com.kunzisoft.keepass.database.element.CustomData
import com.kunzisoft.keepass.database.element.CustomDataItem
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.io.StringWriter
import java.nio.ByteBuffer
import java.util.UUID

/**
 * KeeShare reference of a group, binary compatible with KeePassXC.
 *
 * KeePassXC stores it in the custom data of the group under the key [CUSTOM_DATA_KEY],
 * as Base64( XML ), the XML being:
 * ```
 * <KeeShare>
 *   <Type><Import/><Export/></Type>
 *   <Group>base64(uuid rfc4122)</Group>
 *   <Path>base64(utf8 path)</Path>
 *   <Password>base64(utf8 password)</Password>
 *   <KeepGroups>True|False</KeepGroups>
 * </KeeShare>
 * ```
 * The path is only meaningful on the device that wrote it, KeePassDX keeps
 * the container location (an Android Uri) in its own preferences.
 */
data class KeeShareReference(
    val type: Int = INACTIVE,
    val uuid: UUID = UUID.randomUUID(),
    val path: String = "",
    val password: String = "",
    val keepGroups: Boolean = false
) {

    val isImporting: Boolean get() = type and IMPORT_FROM != 0

    val isExporting: Boolean get() = type and EXPORT_TO != 0

    val isSynchronizing: Boolean get() = isImporting && isExporting

    val isActive: Boolean get() = type != INACTIVE

    override fun toString(): String {
        // Never print the password
        return "KeeShareReference(type=$type, uuid=$uuid, path=$path, keepGroups=$keepGroups)"
    }

    fun serializeXml(): String {
        val writer = StringWriter()
        val serializer = XmlPullParserFactory.newInstance().newSerializer()
        serializer.setOutput(writer)
        serializer.startDocument("UTF-8", null)
        serializer.startTag(null, TAG_ROOT)
        serializer.startTag(null, TAG_TYPE)
        if (isImporting) {
            serializer.startTag(null, TAG_IMPORT)
            serializer.endTag(null, TAG_IMPORT)
        }
        if (isExporting) {
            serializer.startTag(null, TAG_EXPORT)
            serializer.endTag(null, TAG_EXPORT)
        }
        serializer.endTag(null, TAG_TYPE)
        serializer.textElement(TAG_GROUP, encode(uuidToBytes(uuid)))
        serializer.textElement(TAG_PATH, encode(path.toByteArray(Charsets.UTF_8)))
        serializer.textElement(TAG_PASSWORD, encode(password.toByteArray(Charsets.UTF_8)))
        serializer.textElement(TAG_KEEP_GROUPS, if (keepGroups) "True" else "False")
        serializer.endTag(null, TAG_ROOT)
        serializer.endDocument()
        return writer.toString()
    }

    /**
     * Value to store in the group custom data
     */
    fun serialize(): String {
        return encode(serializeXml().toByteArray(Charsets.UTF_8))
    }

    fun writeTo(customData: CustomData) {
        customData.put(CustomDataItem(CUSTOM_DATA_KEY, serialize()))
    }

    companion object {
        const val CUSTOM_DATA_KEY = "KeeShare/Reference"

        const val INACTIVE = 0
        const val IMPORT_FROM = 1
        const val EXPORT_TO = 2
        const val SYNCHRONIZE = IMPORT_FROM or EXPORT_TO

        private const val TAG_ROOT = "KeeShare"
        private const val TAG_TYPE = "Type"
        private const val TAG_IMPORT = "Import"
        private const val TAG_EXPORT = "Export"
        private const val TAG_GROUP = "Group"
        private const val TAG_PATH = "Path"
        private const val TAG_PASSWORD = "Password"
        private const val TAG_KEEP_GROUPS = "KeepGroups"

        fun fromCustomData(customData: CustomData): KeeShareReference? {
            val value = customData.get(CUSTOM_DATA_KEY)?.value ?: return null
            return deserialize(value)
        }

        /**
         * Deserialize the custom data value, null if invalid
         */
        fun deserialize(value: String): KeeShareReference? {
            return try {
                val xml = String(Base64.decode(value, Base64.DEFAULT), Charsets.UTF_8)
                deserializeXml(xml)
            } catch (_: Exception) {
                null
            }
        }

        fun deserializeXml(xml: String): KeeShareReference? {
            val parser = XmlPullParserFactory.newInstance().newPullParser()
            parser.setInput(StringReader(xml))

            var type = INACTIVE
            var uuid: UUID? = null
            var path = ""
            var password = ""
            var keepGroups = false

            // Root element must be <KeeShare>
            var eventType = parser.next()
            while (eventType != XmlPullParser.START_TAG && eventType != XmlPullParser.END_DOCUMENT) {
                eventType = parser.next()
            }
            if (eventType != XmlPullParser.START_TAG || parser.name != TAG_ROOT)
                return null

            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType != XmlPullParser.START_TAG || parser.depth != 2)
                    continue
                when (parser.name) {
                    TAG_TYPE -> {
                        while (!(parser.next() == XmlPullParser.END_TAG && parser.name == TAG_TYPE)) {
                            if (parser.eventType == XmlPullParser.END_DOCUMENT)
                                return null
                            if (parser.eventType == XmlPullParser.START_TAG) {
                                when (parser.name) {
                                    TAG_IMPORT -> type = type or IMPORT_FROM
                                    TAG_EXPORT -> type = type or EXPORT_TO
                                }
                            }
                        }
                    }
                    TAG_GROUP -> uuid = bytesToUuid(decode(parser.nextText()))
                    TAG_PATH -> path = String(decode(parser.nextText()), Charsets.UTF_8)
                    TAG_PASSWORD -> password = String(decode(parser.nextText()), Charsets.UTF_8)
                    TAG_KEEP_GROUPS -> keepGroups = parser.nextText().trim() == "True"
                }
            }
            // Like KeePassXC, a reference without a valid group UUID is invalid
            val referenceUuid = uuid ?: return null
            return KeeShareReference(type, referenceUuid, path, password, keepGroups)
        }

        private fun encode(bytes: ByteArray): String {
            return Base64.encodeToString(bytes, Base64.NO_WRAP)
        }

        private fun decode(text: String): ByteArray {
            return Base64.decode(text.trim(), Base64.DEFAULT)
        }

        private fun uuidToBytes(uuid: UUID): ByteArray {
            return ByteBuffer.allocate(16)
                .putLong(uuid.mostSignificantBits)
                .putLong(uuid.leastSignificantBits)
                .array()
        }

        private fun bytesToUuid(bytes: ByteArray): UUID? {
            if (bytes.size != 16)
                return null
            val buffer = ByteBuffer.wrap(bytes)
            val uuid = UUID(buffer.long, buffer.long)
            return if (uuid.mostSignificantBits == 0L && uuid.leastSignificantBits == 0L) null else uuid
        }

        private fun org.xmlpull.v1.XmlSerializer.textElement(name: String, text: String) {
            startTag(null, name)
            text(text)
            endTag(null, name)
        }
    }
}
