package org.nwtf.pe4installer.beta

import org.nwtf.pe4installer.beta.storage.BlockDevice

/**
 * Sparse virtual block device for fast, zero-overhead unit testing of multi-GB disk layouts.
 */
class SparseBlockDevice(
    override val blockSize: Int = 512,
    override val blockCount: Long
) : BlockDevice {
    private val sectors = HashMap<Long, ByteArray>()
    var synced: Boolean = false
        private set

    override fun readBlocks(lba: Long, count: Int, dest: ByteArray, destOffset: Int) {
        require(lba >= 0 && lba + count <= blockCount) { "Read out of bounds: $lba + $count > $blockCount" }
        for (i in 0 until count) {
            val sector = sectors[lba + i]
            val off = destOffset + i * blockSize
            if (sector != null) {
                System.arraycopy(sector, 0, dest, off, blockSize)
            } else {
                dest.fill(0, off, off + blockSize)
            }
        }
    }

    override fun writeBlocks(lba: Long, count: Int, src: ByteArray, srcOffset: Int) {
        require(lba >= 0 && lba + count <= blockCount) { "Write out of bounds: $lba + $count > $blockCount" }
        for (i in 0 until count) {
            val off = srcOffset + i * blockSize
            var allZero = true
            for (b in off until off + blockSize) {
                if (src[b].toInt() != 0) {
                    allZero = false
                    break
                }
            }
            if (allZero) {
                sectors.remove(lba + i)
            } else {
                val copy = ByteArray(blockSize)
                System.arraycopy(src, off, copy, 0, blockSize)
                sectors[lba + i] = copy
            }
        }
    }

    override fun sync() {
        synced = true
    }

    override fun close() = Unit
}
