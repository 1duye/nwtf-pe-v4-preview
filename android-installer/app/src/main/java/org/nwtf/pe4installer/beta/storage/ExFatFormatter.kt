package org.nwtf.pe4installer.beta.storage

import org.nwtf.pe4installer.beta.core.HashUtils
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Calendar
import java.util.TimeZone
import kotlin.coroutines.cancellation.CancellationException

data class ExFatWriteResult(
    val clusterSize: Int,
    val clusterCount: Long,
    val rootCluster: Int,
    val fileFirstCluster: Int,
    val fileSize: Long,
    val fileSha256: String
)

object ExFatFormatter {
    private const val SECTOR_SIZE = 512
    private const val BYTES_PER_SECTOR_SHIFT = 9

    private val upcaseMap: CharArray by lazy { buildFullUpcaseMap() }
    private val compressedUpcaseTable: ByteArray by lazy { buildCompressedUpcaseTable(upcaseMap) }
    private val upcaseTableChecksum: Int by lazy { computeTableChecksum(compressedUpcaseTable) }

    internal fun compressedUpcaseTableBytes(): ByteArray = compressedUpcaseTable.copyOf()

    fun formatAndWriteSingleFile(
        device: BlockDevice,
        partitionStartLba: Long,
        partitionSectorCount: Long,
        volumeLabel: String = "Ventoy",
        fileName: String,
        fileSize: Long,
        fileStream: InputStream,
        expectedSha256: String? = null,
        isCancelled: () -> Boolean = { false },
        onStage: (String) -> Unit = {},
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): ExFatWriteResult {
        require(device.blockSize == SECTOR_SIZE) { "当前仅支持 512 字节逻辑扇区的块设备" }
        require(fileSize > 0L) { "镜像文件大小必须大于 0" }
        require(fileName.isNotEmpty() && fileName.length <= 255) { "文件名长度无效" }
        require(volumeLabel.length <= 11) { "卷标长度不能超过 11 个字符" }

        val partitionBytes = partitionSectorCount * SECTOR_SIZE.toLong()
        val sectorsPerClusterShift = if (partitionBytes > 32L * 1024 * 1024 * 1024) 8 else 6
        val sectorsPerCluster = 1 shl sectorsPerClusterShift
        val clusterSize = sectorsPerCluster * SECTOR_SIZE

        val fatOffset = 24L
        val maxApproxClusters = (partitionSectorCount - fatOffset) / sectorsPerCluster
        val fatLength = (((maxApproxClusters + 2L) * 4L) + SECTOR_SIZE - 1) / SECTOR_SIZE
        val clusterHeapOffset = alignUp(fatOffset + fatLength, sectorsPerCluster.toLong())
        val clusterCount = (partitionSectorCount - clusterHeapOffset) / sectorsPerCluster

        if (clusterCount < 16L || clusterCount > 0xFFFFFFF0L) {
            throw IOException("数据分区簇数量超出有效范围：$clusterCount")
        }

        val bitmapBytes = (clusterCount + 7L) / 8L
        val bitmapClusters = ((bitmapBytes + clusterSize - 1L) / clusterSize).toInt().coerceAtLeast(1)
        val upcaseBytes = compressedUpcaseTable
        val upcaseClusters = ((upcaseBytes.size.toLong() + clusterSize - 1L) / clusterSize).toInt().coerceAtLeast(1)
        val rootClusters = 1
        val fileClusters = ((fileSize + clusterSize - 1L) / clusterSize).toInt().coerceAtLeast(1)

        val bitmapFirstCluster = 2
        val upcaseFirstCluster = bitmapFirstCluster + bitmapClusters
        val rootFirstCluster = upcaseFirstCluster + upcaseClusters
        val fileFirstCluster = rootFirstCluster + rootClusters
        val totalAllocatedClusters = bitmapClusters.toLong() + upcaseClusters + rootClusters + fileClusters

        if (totalAllocatedClusters > clusterCount) {
            throw IOException("数据分区空间不足：需要 $totalAllocatedClusters 个簇，仅有 $clusterCount 个簇。")
        }

        val percentInUse = ((totalAllocatedClusters * 100L) / clusterCount).toInt().coerceIn(0, 100)
        val volumeSerial = SecureRandom().nextInt()

        onStage("正在写入 exFAT 引导区与备份引导区…")
        val bootRegion = buildBootRegion(
            partitionOffset = partitionStartLba,
            volumeLength = partitionSectorCount,
            fatOffset = fatOffset.toInt(),
            fatLength = fatLength.toInt(),
            clusterHeapOffset = clusterHeapOffset.toInt(),
            clusterCount = clusterCount.toInt(),
            rootFirstCluster = rootFirstCluster,
            volumeSerial = volumeSerial,
            sectorsPerClusterShift = sectorsPerClusterShift,
            percentInUse = percentInUse
        )
        writeByteArrayInChunks(device, partitionStartLba, bootRegion)
        writeByteArrayInChunks(device, partitionStartLba + 12L, bootRegion)

        onStage("正在写入 exFAT 文件分配表 (FAT)…")
        writeFatTable(
            device = device,
            fatStartLba = partitionStartLba + fatOffset,
            fatSectors = fatLength,
            bitmapFirst = bitmapFirstCluster,
            bitmapCount = bitmapClusters,
            upcaseFirst = upcaseFirstCluster,
            upcaseCount = upcaseClusters,
            rootFirst = rootFirstCluster,
            fileFirst = fileFirstCluster,
            fileCount = fileClusters,
            isCancelled = isCancelled
        )

        fun clusterToLba(cluster: Int): Long {
            return partitionStartLba + clusterHeapOffset + (cluster.toLong() - 2L) * sectorsPerCluster.toLong()
        }

        onStage("正在写入分配位图、大写表与根目录…")
        writeAllocationBitmap(
            device = device,
            startLba = clusterToLba(bitmapFirstCluster),
            bitmapClusters = bitmapClusters,
            clusterSize = clusterSize,
            allocatedClusterCount = totalAllocatedClusters
        )

        val upcasePadded = ByteArray(upcaseClusters * clusterSize)
        System.arraycopy(upcaseBytes, 0, upcasePadded, 0, upcaseBytes.size)
        writeByteArrayInChunks(device, clusterToLba(upcaseFirstCluster), upcasePadded)

        val rootDirData = buildRootDirectory(
            clusterSize = clusterSize,
            volumeLabel = volumeLabel,
            bitmapFirstCluster = bitmapFirstCluster,
            bitmapBytes = bitmapBytes,
            upcaseFirstCluster = upcaseFirstCluster,
            upcaseBytesLength = upcaseBytes.size.toLong(),
            upcaseChecksum = upcaseTableChecksum,
            fileName = fileName,
            fileFirstCluster = fileFirstCluster,
            fileSize = fileSize
        )
        writeByteArrayInChunks(device, clusterToLba(rootFirstCluster), rootDirData)

        onStage("正在写入 $fileName 到数据分区…")
        val actualSha256 = streamFileToClusters(
            device = device,
            startLba = clusterToLba(fileFirstCluster),
            clusterSize = clusterSize,
            fileSize = fileSize,
            input = fileStream,
            isCancelled = isCancelled,
            onProgress = onProgress
        )

        if (expectedSha256 != null && !actualSha256.equals(expectedSha256, ignoreCase = true)) {
            throw IOException(
                "镜像 SHA-256 校验失败！预期：$expectedSha256，实际：$actualSha256"
            )
        }

        return ExFatWriteResult(
            clusterSize = clusterSize,
            clusterCount = clusterCount,
            rootCluster = rootFirstCluster,
            fileFirstCluster = fileFirstCluster,
            fileSize = fileSize,
            fileSha256 = actualSha256
        )
    }

    internal fun buildBootRegion(
        partitionOffset: Long,
        volumeLength: Long,
        fatOffset: Int,
        fatLength: Int,
        clusterHeapOffset: Int,
        clusterCount: Int,
        rootFirstCluster: Int,
        volumeSerial: Int,
        sectorsPerClusterShift: Int,
        percentInUse: Int
    ): ByteArray {
        val region = ByteArray(12 * SECTOR_SIZE)
        val vbr = ByteBuffer.wrap(region, 0, SECTOR_SIZE).order(ByteOrder.LITTLE_ENDIAN)

        // JumpBoot + FileSystemName
        vbr.put(0, 0xEB.toByte())
        vbr.put(1, 0x76.toByte())
        vbr.put(2, 0x90.toByte())
        val fsName = "EXFAT   ".toByteArray(Charsets.US_ASCII)
        for (i in fsName.indices) vbr.put(3 + i, fsName[i])

        vbr.putLong(0x40, partitionOffset)
        vbr.putLong(0x48, volumeLength)
        vbr.putInt(0x50, fatOffset)
        vbr.putInt(0x54, fatLength)
        vbr.putInt(0x58, clusterHeapOffset)
        vbr.putInt(0x5C, clusterCount)
        vbr.putInt(0x60, rootFirstCluster)
        vbr.putInt(0x64, volumeSerial)
        vbr.putShort(0x68, 0x0100.toShort()) // FileSystemRevision 1.00
        vbr.putShort(0x6A, 0x0000.toShort()) // VolumeFlags
        vbr.put(0x6C, BYTES_PER_SECTOR_SHIFT.toByte())
        vbr.put(0x6D, sectorsPerClusterShift.toByte())
        vbr.put(0x6E, 1.toByte()) // NumberOfFats
        vbr.put(0x6F, 0x80.toByte()) // DriveSelect
        vbr.put(0x70, percentInUse.toByte())
        vbr.put(0x1FE, 0x55.toByte())
        vbr.put(0x1FF, 0xAA.toByte())

        // Extended Boot Sectors (sectors 1..8): 00 00 55 AA at end of each sector
        for (s in 1..8) {
            val base = s * SECTOR_SIZE
            region[base + 510] = 0x55.toByte()
            region[base + 511] = 0xAA.toByte()
        }
        // Sectors 9 (OEM parameters) and 10 (Reserved) stay zeroed.

        // Boot Checksum Sector (sector 11)
        val checksum = computeBootChecksum(region, 11 * SECTOR_SIZE)
        val csumBuf = ByteBuffer.wrap(region, 11 * SECTOR_SIZE, SECTOR_SIZE).slice().order(ByteOrder.LITTLE_ENDIAN)
        repeat(SECTOR_SIZE / 4) {
            csumBuf.putInt(checksum)
        }
        return region
    }

    internal fun computeBootChecksum(sectors0To10: ByteArray, length: Int = 11 * SECTOR_SIZE): Int {
        var checksum = 0
        for (i in 0 until length) {
            if (i == 106 || i == 107 || i == 112) continue
            checksum = (((checksum and 1) shl 31) or (checksum ushr 1)) + (sectors0To10[i].toInt() and 0xFF)
        }
        return checksum
    }

    internal fun computeTableChecksum(data: ByteArray): Int {
        var checksum = 0
        for (b in data) {
            checksum = (((checksum and 1) shl 31) or (checksum ushr 1)) + (b.toInt() and 0xFF)
        }
        return checksum
    }

    private fun writeFatTable(
        device: BlockDevice,
        fatStartLba: Long,
        fatSectors: Long,
        bitmapFirst: Int,
        bitmapCount: Int,
        upcaseFirst: Int,
        upcaseCount: Int,
        rootFirst: Int,
        fileFirst: Int,
        fileCount: Int,
        isCancelled: () -> Boolean
    ) {
        val chunkSectors = 128 // 64 KiB = 16384 FAT entries per chunk
        val buf = ByteArray(chunkSectors * SECTOR_SIZE)
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)

        fun fatValueForIndex(index: Int): Int {
            if (index == 0) return 0xFFFFFFF8.toInt()
            if (index == 1) return 0xFFFFFFFF.toInt()
            if (index in bitmapFirst until (bitmapFirst + bitmapCount)) {
                return if (index == bitmapFirst + bitmapCount - 1) 0xFFFFFFFF.toInt() else index + 1
            }
            if (index in upcaseFirst until (upcaseFirst + upcaseCount)) {
                return if (index == upcaseFirst + upcaseCount - 1) 0xFFFFFFFF.toInt() else index + 1
            }
            if (index == rootFirst) {
                return 0xFFFFFFFF.toInt()
            }
            if (index in fileFirst until (fileFirst + fileCount)) {
                return if (index == fileFirst + fileCount - 1) 0xFFFFFFFF.toInt() else index + 1
            }
            return 0
        }

        val lastUsedEntry = fileFirst + fileCount - 1
        var sectorOffset = 0L
        var zeroFilled = false
        while (sectorOffset < fatSectors) {
            if (isCancelled()) throw CancellationException("操作已取消")
            val count = minOf(chunkSectors.toLong(), fatSectors - sectorOffset).toInt()
            val firstEntryIdx = (sectorOffset * (SECTOR_SIZE / 4)).toInt()
            val entryCount = count * (SECTOR_SIZE / 4)

            if (firstEntryIdx <= lastUsedEntry) {
                bb.clear()
                for (i in 0 until entryCount) {
                    bb.putInt(fatValueForIndex(firstEntryIdx + i))
                }
                zeroFilled = false
            } else if (!zeroFilled) {
                buf.fill(0)
                zeroFilled = true
            }
            device.writeBlocks(fatStartLba + sectorOffset, count, buf, 0)
            sectorOffset += count
        }
    }

    private fun writeAllocationBitmap(
        device: BlockDevice,
        startLba: Long,
        bitmapClusters: Int,
        clusterSize: Int,
        allocatedClusterCount: Long
    ) {
        val totalBytes = bitmapClusters * clusterSize
        val chunkSize = minOf(64 * 1024, totalBytes)
        val buf = ByteArray(chunkSize)
        var byteOffset = 0
        var lba = startLba

        while (byteOffset < totalBytes) {
            val len = minOf(chunkSize, totalBytes - byteOffset)
            buf.fill(0, 0, len)
            val firstBit = byteOffset.toLong() * 8L
            val lastBitExclusive = minOf(allocatedClusterCount, (byteOffset + len).toLong() * 8L)
            if (firstBit < lastBitExclusive) {
                var bit = firstBit
                while (bit < lastBitExclusive) {
                    val relByte = ((bit / 8L) - byteOffset.toLong()).toInt()
                    val bitInByte = (bit % 8L).toInt()
                    if (bitInByte == 0 && bit + 8L <= lastBitExclusive) {
                        buf[relByte] = 0xFF.toByte()
                        bit += 8L
                    } else {
                        buf[relByte] = (buf[relByte].toInt() or (1 shl bitInByte)).toByte()
                        bit += 1L
                    }
                }
            }
            device.writeBlocks(lba, len / SECTOR_SIZE, buf, 0)
            lba += len / SECTOR_SIZE
            byteOffset += len
        }
    }

    private fun buildRootDirectory(
        clusterSize: Int,
        volumeLabel: String,
        bitmapFirstCluster: Int,
        bitmapBytes: Long,
        upcaseFirstCluster: Int,
        upcaseBytesLength: Long,
        upcaseChecksum: Int,
        fileName: String,
        fileFirstCluster: Int,
        fileSize: Long
    ): ByteArray {
        val dir = ByteArray(clusterSize)
        val bb = ByteBuffer.wrap(dir).order(ByteOrder.LITTLE_ENDIAN)

        // Entry 0 (offset 0): Volume Label (0x83)
        bb.put(0, 0x83.toByte())
        bb.put(1, volumeLabel.length.toByte())
        for (i in volumeLabel.indices) {
            bb.putShort(2 + i * 2, volumeLabel[i].code.toShort())
        }

        // Entry 1 (offset 32): Allocation Bitmap (0x81)
        val bmpOff = 32
        bb.put(bmpOff, 0x81.toByte())
        bb.put(bmpOff + 1, 0x00.toByte())
        bb.putInt(bmpOff + 20, bitmapFirstCluster)
        bb.putLong(bmpOff + 24, bitmapBytes)

        // Entry 2 (offset 64): Up-case Table (0x82)
        val upOff = 64
        bb.put(upOff, 0x82.toByte())
        bb.putInt(upOff + 4, upcaseChecksum)
        bb.putInt(upOff + 20, upcaseFirstCluster)
        bb.putLong(upOff + 24, upcaseBytesLength)

        // Entry 3+ (offset 96): File Directory Entry Set (0x85 + 0xC0 + N*0xC1)
        val nameChars = fileName.toCharArray()
        val nameEntryCount = (nameChars.size + 14) / 15
        val secondaryCount = 1 + nameEntryCount
        val setBuf = ByteArray((1 + secondaryCount) * 32)
        val setBb = ByteBuffer.wrap(setBuf).order(ByteOrder.LITTLE_ENDIAN)

        val dosTime = currentDosTimestamp()
        val utcOffsetByte = 0x80.toByte() // UTC+0 valid

        // Primary File Entry (0x85)
        setBb.put(0, 0x85.toByte())
        setBb.put(1, secondaryCount.toByte())
        setBb.putShort(4, 0x0020.toShort()) // Archive attribute
        setBb.putInt(8, dosTime)  // CreateTimestamp
        setBb.putInt(12, dosTime) // LastModifiedTimestamp
        setBb.putInt(16, dosTime) // LastAccessedTimestamp
        setBb.put(22, utcOffsetByte)
        setBb.put(23, utcOffsetByte)
        setBb.put(24, utcOffsetByte)

        // Stream Extension Entry (0xC0)
        val streamOff = 32
        setBb.put(streamOff, 0xC0.toByte())
        setBb.put(streamOff + 1, 0x01.toByte()) // AllocationPossible=1, NoFatChain=0 (FAT chain populated)
        setBb.put(streamOff + 3, nameChars.size.toByte())
        setBb.putShort(streamOff + 4, computeNameHash(nameChars).toShort())
        setBb.putLong(streamOff + 8, fileSize)  // ValidDataLength
        setBb.putInt(streamOff + 20, fileFirstCluster)
        setBb.putLong(streamOff + 24, fileSize) // DataLength

        // File Name Entries (0xC1)
        for (idx in 0 until nameEntryCount) {
            val entryOff = 64 + idx * 32
            setBb.put(entryOff, 0xC1.toByte())
            setBb.put(entryOff + 1, 0x00.toByte())
            val startChar = idx * 15
            val endChar = minOf(startChar + 15, nameChars.size)
            for (c in startChar until endChar) {
                setBb.putShort(entryOff + 2 + (c - startChar) * 2, nameChars[c].code.toShort())
            }
        }

        // Compute and write SetChecksum (bytes 2..3 skipped)
        var setChecksum = 0
        for (i in setBuf.indices) {
            if (i == 2 || i == 3) continue
            setChecksum = ((((setChecksum and 1) shl 15) or (setChecksum ushr 1)) + (setBuf[i].toInt() and 0xFF)) and 0xFFFF
        }
        setBb.putShort(2, setChecksum.toShort())

        System.arraycopy(setBuf, 0, dir, 96, setBuf.size)
        return dir
    }

    private fun streamFileToClusters(
        device: BlockDevice,
        startLba: Long,
        clusterSize: Int,
        fileSize: Long,
        input: InputStream,
        isCancelled: () -> Boolean,
        onProgress: (Long, Long) -> Unit
    ): String {
        val md = MessageDigest.getInstance("SHA-256")
        // Use 64 KiB aligned buffer (multiple of 512 and cleanly divides/multiplies 32 KiB / 128 KiB)
        val bufSize = maxOf(64 * 1024, clusterSize)
        val buf = ByteArray(bufSize)
        var writtenFileBytes = 0L
        var currentLba = startLba
        var lastReport = 0L

        while (writtenFileBytes < fileSize) {
            if (isCancelled()) throw CancellationException("写入已取消")
            val want = minOf(bufSize.toLong(), fileSize - writtenFileBytes).toInt()
            var filled = 0
            while (filled < want) {
                val r = input.read(buf, filled, want - filled)
                if (r <= 0) {
                    throw IOException("读取 ISO 提前结束：已读 ${writtenFileBytes + filled} / $fileSize 字节")
                }
                filled += r
            }
            md.update(buf, 0, filled)
            writtenFileBytes += filled

            // Pad final chunk to full cluster boundary (guaranteed multiple of 512)
            val paddedLen = if (writtenFileBytes == fileSize) {
                val rem = filled % clusterSize
                if (rem == 0) filled else {
                    val target = filled + (clusterSize - rem)
                    buf.fill(0, filled, target)
                    target
                }
            } else {
                filled
            }

            writeByteArrayInChunks(device, currentLba, buf, paddedLen)
            currentLba += paddedLen / SECTOR_SIZE

            if (writtenFileBytes - lastReport >= 2L * 1024 * 1024 || writtenFileBytes == fileSize) {
                onProgress(writtenFileBytes, fileSize)
                lastReport = writtenFileBytes
            }
        }
        return HashUtils.toHex(md.digest())
    }

    private fun writeByteArrayInChunks(
        device: BlockDevice,
        startLba: Long,
        data: ByteArray,
        byteLength: Int = data.size
    ) {
        require(byteLength % SECTOR_SIZE == 0) { "写入字节长度必须是 512 的整数倍：$byteLength" }
        val maxBlocksPerWrite = 128 // 64 KiB per USB SCSI transfer
        val totalBlocks = byteLength / SECTOR_SIZE
        var doneBlocks = 0
        while (doneBlocks < totalBlocks) {
            val count = minOf(maxBlocksPerWrite, totalBlocks - doneBlocks)
            device.writeBlocks(startLba + doneBlocks, count, data, doneBlocks * SECTOR_SIZE)
            doneBlocks += count
        }
    }

    internal fun computeNameHash(chars: CharArray): Int {
        var hash = 0
        for (ch in chars) {
            val up = upcaseMap[ch.code].code
            val lo = up and 0xFF
            val hi = (up ushr 8) and 0xFF
            hash = ((((hash and 1) shl 15) or (hash ushr 1)) + lo) and 0xFFFF
            hash = ((((hash and 1) shl 15) or (hash ushr 1)) + hi) and 0xFFFF
        }
        return hash
    }

    private fun buildFullUpcaseMap(): CharArray {
        val map = CharArray(65536)
        for (code in 0..65535) {
            val ch = code.toChar()
            val upper = Character.toUpperCase(ch)
            // Keep 1-to-1 BMP mappings only; avoid surrogate range or special 0xFFFF marker collision
            map[code] = if (code in 0xD800..0xDFFF || code == 0xFFFF) ch else upper
        }
        return map
    }

    private fun buildCompressedUpcaseTable(map: CharArray): ByteArray {
        // Per exFAT spec Section 7.2: 0xFFFF followed by N encodes N identity mappings.
        // Trailing identity mappings are omitted so 0xFFFF never appears at EOF without a count.
        var lastChanged = -1
        for (code in 0..0xFFFE) {
            if (map[code].code != code) lastChanged = code
        }
        val limit = (lastChanged + 1).coerceAtLeast(1)
        val out = ByteBuffer.allocate(65536 * 2).order(ByteOrder.LITTLE_ENDIAN)
        var i = 0
        while (i < limit) {
            if (map[i].code == i && i != 0xFFFF) {
                var run = 1
                while (i + run < limit && run < 0xFFFF && map[i + run].code == i + run && (i + run) != 0xFFFF) {
                    run++
                }
                if (run >= 3) {
                    out.putShort(0xFFFF.toShort())
                    out.putShort(run.toShort())
                    i += run
                    continue
                }
            }
            out.putShort(map[i].code.toShort())
            i++
        }
        val result = ByteArray(out.position())
        out.flip()
        out.get(result)
        return result
    }

    private fun currentDosTimestamp(): Int {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        val year = (cal.get(Calendar.YEAR) - 1980).coerceIn(0, 127)
        val month = cal.get(Calendar.MONTH) + 1
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val minute = cal.get(Calendar.MINUTE)
        val sec2 = cal.get(Calendar.SECOND) / 2
        return (year shl 25) or (month shl 21) or (day shl 16) or (hour shl 11) or (minute shl 5) or sec2
    }

    private fun alignUp(value: Long, alignment: Long): Long {
        val rem = value % alignment
        return if (rem == 0L) value else value + (alignment - rem)
    }
}
