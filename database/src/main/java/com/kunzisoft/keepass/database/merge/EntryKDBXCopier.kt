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
package com.kunzisoft.keepass.database.merge

import com.kunzisoft.keepass.database.element.binary.BinaryData
import com.kunzisoft.keepass.database.element.database.DatabaseKDBX
import com.kunzisoft.keepass.database.element.entry.EntryKDBX
import com.kunzisoft.keepass.utils.readAllBytes

/**
 * Deep copy of an entry from one KDBX database to another one,
 * the history is copied and the attachments of the entry and of its history
 * are copied in the attachment pool of the destination database.
 */
object EntryKDBXCopier {

    /**
     * @param binaryMapping cache of the binaries already copied (source pool key -> destination pool key),
     * share it between calls to avoid duplicating the same binary
     */
    fun copy(
        source: EntryKDBX,
        sourceDatabase: DatabaseKDBX,
        destinationDatabase: DatabaseKDBX,
        isRAMSufficient: (memoryWanted: ULong) -> Boolean,
        binaryMapping: MutableMap<Int, Int> = mutableMapOf()
    ): EntryKDBX {
        val entryCopy = EntryKDBX().apply {
            updateWith(source, copyHistory = false, updateParents = false)
        }
        remapBinaries(entryCopy, sourceDatabase, destinationDatabase, isRAMSufficient, binaryMapping)
        val historyCopy = source.getHistory().map { history ->
            EntryKDBX().apply {
                updateWith(history, copyHistory = false, updateParents = false)
                parent = null
                remapBinaries(this, sourceDatabase, destinationDatabase, isRAMSufficient, binaryMapping)
            }
        }
        entryCopy.setHistory(historyCopy)
        return entryCopy
    }

    private fun remapBinaries(
        entry: EntryKDBX,
        sourceDatabase: DatabaseKDBX,
        destinationDatabase: DatabaseKDBX,
        isRAMSufficient: (memoryWanted: ULong) -> Boolean,
        binaryMapping: MutableMap<Int, Int>
    ) {
        val binaries = entry.getBinaries()
        LinkedHashMap(binaries).forEach { (label, sourcePoolKey) ->
            val sourceBinary = sourceDatabase.attachmentPool[sourcePoolKey]
            if (sourceBinary == null) {
                binaries.remove(label)
            } else {
                binaries[label] = binaryMapping.getOrPut(sourcePoolKey) {
                    copyBinary(sourceBinary, sourceDatabase, destinationDatabase, isRAMSufficient)
                }
            }
        }
    }

    private fun copyBinary(
        sourceBinary: BinaryData,
        sourceDatabase: DatabaseKDBX,
        destinationDatabase: DatabaseKDBX,
        isRAMSufficient: (memoryWanted: ULong) -> Boolean
    ): Int {
        val binaryData = destinationDatabase.buildNewBinaryAttachment(
            isRAMSufficient.invoke(sourceBinary.getSize().toULong()),
            sourceBinary.isCompressed,
            sourceBinary.isProtected
        )
        sourceBinary.getInputDataStream(sourceDatabase.binaryCache).use { inputStream ->
            binaryData.getOutputDataStream(destinationDatabase.binaryCache).use { outputStream ->
                inputStream.readAllBytes { buffer ->
                    outputStream.write(buffer)
                }
            }
        }
        return destinationDatabase.attachmentPool.put(binaryData)
    }
}
