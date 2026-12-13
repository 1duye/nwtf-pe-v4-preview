package org.nwtf.pe4installer.beta.storage

import java.io.Closeable

interface BlockDevice : Closeable {
    val blockSize: Int
    val blockCount: Long
    val totalBytes: Long
        get() = blockCount * blockSize.toLong()

    fun readBlocks(lba: Long, count: Int, dest: ByteArray, destOffset: Int = 0)
    fun writeBlocks(lba: Long, count: Int, src: ByteArray, srcOffset: Int = 0)
    fun sync()
}

fun BlockDevice.readBytes(lba: Long, blockCount: Int): ByteArray {
    val buf = ByteArray(blockCount * blockSize)
    readBlocks(lba, blockCount, buf, 0)
    return buf
}

fun BlockDevice.zeroBlocks(startLba: Long, totalBlocks: Long) {
    val chunkBlocks = 128
    val zeros = ByteArray(chunkBlocks * blockSize)
    var written = 0L
    while (written < totalBlocks) {
        val count = minOf(chunkBlocks.toLong(), totalBlocks - written).toInt()
        writeBlocks(startLba + written, count, zeros, 0)
        written += count
    }
}
