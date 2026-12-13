package org.nwtf.pe4installer.beta.storage

import org.nwtf.pe4installer.beta.core.HashUtils
import org.nwtf.pe4installer.beta.core.Pe4Spec
import org.tukaani.xz.XZInputStream
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import kotlin.coroutines.cancellation.CancellationException

data class VentoyAssets(
    val bootImg: ByteArray,
    val coreImgXz: ByteArray,
    val ventoyDiskImgXz: ByteArray
)

data class VentoyLayout(
    val totalSectors: Long,
    val part1StartSector: Long,
    val part1SectorCount: Long,
    val part2StartSector: Long,
    val part2SectorCount: Long
)

data class VentoyInstallReport(
    val layout: VentoyLayout,
    val exFat: ExFatWriteResult,
    val verifiedReadback: Boolean
)

data class VentoyProbeResult(
    val isVentoyMbr: Boolean,
    val hasExistingPartitions: Boolean,
    val summary: String
)

object VentoyDiskWriter {
    const val SECTOR_SIZE = 512
    const val PART1_START_SECTOR = 2048L
    const val CORE_IMG_SECTORS = 2047
    const val CORE_IMG_BYTES = CORE_IMG_SECTORS * SECTOR_SIZE // 1,048,064
    const val VTOYEFI_SECTORS = 65536L
    const val VTOYEFI_BYTES = VTOYEFI_SECTORS * SECTOR_SIZE // 33,554,432 (32 MiB)

    fun computeLayout(totalSectors: Long): VentoyLayout {
        val totalBytes = totalSectors * SECTOR_SIZE.toLong()
        if (totalBytes < Pe4Spec.MIN_USB_BYTES) {
            throw IOException("目标磁盘容量不足（需要至少 4 GB，当前 ${HashUtils.formatDecimalCapacity(totalBytes)}）。")
        }
        if (totalSectors > 0xFFFFFFFFL) {
            throw IOException("目标磁盘超过 2 TiB MBR 上限，当前 Beta 版 OTG 底层直写仅支持 4 GB ~ 2 TB U 盘。")
        }
        // Align Partition 2 start to 4 KiB boundary (matching VentoyFillMBR in Utility.c)
        val reservedMod = totalSectors % 8L
        val part1Sectors = totalSectors - reservedMod - VTOYEFI_SECTORS - PART1_START_SECTOR
        if (part1Sectors <= 0L) {
            throw IOException("目标磁盘分区计算异常。")
        }
        val part2Start = PART1_START_SECTOR + part1Sectors
        return VentoyLayout(
            totalSectors = totalSectors,
            part1StartSector = PART1_START_SECTOR,
            part1SectorCount = part1Sectors,
            part2StartSector = part2Start,
            part2SectorCount = VTOYEFI_SECTORS
        )
    }

    fun probeExistingDisk(device: BlockDevice): VentoyProbeResult {
        if (device.blockSize != SECTOR_SIZE || device.blockCount < 2048L + VTOYEFI_SECTORS) {
            return VentoyProbeResult(false, false, "非标准 512B 扇区或容量过小")
        }
        val mbr = device.readBytes(0L, 1)
        val sigOk = (mbr[510].toInt() and 0xFF) == 0x55 && (mbr[511].toInt() and 0xFF) == 0xAA
        if (!sigOk) {
            return VentoyProbeResult(false, false, "空白盘或无 MBR 签名")
        }
        val bb = ByteBuffer.wrap(mbr).order(ByteOrder.LITTLE_ENDIAN)
        val p1Type = mbr[0x1BE + 4].toInt() and 0xFF
        val p1Start = bb.getInt(0x1BE + 8).toLong() and 0xFFFFFFFFL
        val p1Count = bb.getInt(0x1BE + 12).toLong() and 0xFFFFFFFFL
        val p2Type = mbr[0x1CE + 4].toInt() and 0xFF
        val p2Start = bb.getInt(0x1CE + 8).toLong() and 0xFFFFFFFFL
        val p2Count = bb.getInt(0x1CE + 12).toLong() and 0xFFFFFFFFL

        val hasAnyPart = p1Type != 0 || p2Type != 0
        if (p1Start == PART1_START_SECTOR && p2Type == 0xEF && p2Count == VTOYEFI_SECTORS &&
            p2Start == p1Start + p1Count && p2Start + p2Count <= device.blockCount
        ) {
            val vtoyBoot = device.readBytes(p2Start, 1)
            val label = String(vtoyBoot, 43, 11, Charsets.US_ASCII).trim()
            if (label.equals("VTOYEFI", ignoreCase = true)) {
                return VentoyProbeResult(
                    isVentoyMbr = true,
                    hasExistingPartitions = true,
                    summary = "检测到已有 Ventoy 分区（建议改用“保留数据添加”模式）"
                )
            }
        }
        return VentoyProbeResult(
            isVentoyMbr = false,
            hasExistingPartitions = hasAnyPart,
            summary = if (hasAnyPart) "已有其他分区（全新制作将清空整盘）" else "未分区磁盘"
        )
    }

    fun verifyVentoyAssets(assets: VentoyAssets) {
        if (assets.bootImg.size.toLong() != Pe4Spec.VENTOY_BOOT_IMG_SIZE ||
            HashUtils.sha256(assets.bootImg) != Pe4Spec.VENTOY_BOOT_IMG_SHA256
        ) {
            throw IOException("内置 Ventoy boot.img 校验失败。")
        }
        if (HashUtils.sha256(assets.coreImgXz) != Pe4Spec.VENTOY_CORE_XZ_SHA256) {
            throw IOException("内置 Ventoy core.img.xz 校验失败。")
        }
        if (HashUtils.sha256(assets.ventoyDiskImgXz) != Pe4Spec.VENTOY_DISK_XZ_SHA256) {
            throw IOException("内置 Ventoy ventoy.disk.img.xz 校验失败。")
        }
    }

    fun installVentoyAndPe4(
        device: BlockDevice,
        assets: VentoyAssets,
        isoFileName: String = Pe4Spec.IMAGE_NAME,
        isoSize: Long,
        isoStream: InputStream,
        expectedIsoSha256: String?,
        isCancelled: () -> Boolean = { false },
        onStage: (String) -> Unit = {},
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): VentoyInstallReport {
        if (device.blockSize != SECTOR_SIZE) {
            throw IOException("当前仅支持 512 字节扇区 U 盘（设备报告为 ${device.blockSize} 字节）。")
        }

        onStage("正在校验内置 Ventoy ${Pe4Spec.VENTOY_VERSION} 引导组件…")
        verifyVentoyAssets(assets)

        val layout = computeLayout(device.blockCount)
        if (isCancelled()) throw CancellationException("操作已取消")

        // Wipe leading MBR/GPT area, Partition 2 head, and trailing backup GPT area
        onStage("正在清理旧分区表与 GPT 残留…")
        device.zeroBlocks(0L, 64L)
        device.zeroBlocks(layout.part2StartSector, 32L)
        if (device.blockCount > 64L) {
            device.zeroBlocks(device.blockCount - 34L, 34L)
        }

        // Build & write Ventoy MBR
        onStage("正在写入 Ventoy MBR 与引导代码…")
        val mbr = buildVentoyMbr(assets.bootImg, layout)
        device.writeBlocks(0L, 1, mbr, 0)

        // Decompress and write GRUB core.img to LBA 1..2047
        onStage("正在写入 Ventoy core.img (LBA 1..2047)…")
        writeXzToBlocks(
            device = device,
            xzData = assets.coreImgXz,
            startLba = 1L,
            expectedBytes = CORE_IMG_BYTES.toLong(),
            isCancelled = isCancelled
        )

        // Decompress and write 32 MiB VTOYEFI partition image to Partition 2
        onStage("正在写入 VTOYEFI 引导分区 (32 MiB)…")
        writeXzToBlocks(
            device = device,
            xzData = assets.ventoyDiskImgXz,
            startLba = layout.part2StartSector,
            expectedBytes = VTOYEFI_BYTES,
            isCancelled = isCancelled
        )

        // Format Partition 1 as exFAT and write PE4-pre ISO
        val exFatResult = ExFatFormatter.formatAndWriteSingleFile(
            device = device,
            partitionStartLba = layout.part1StartSector,
            partitionSectorCount = layout.part1SectorCount,
            volumeLabel = "Ventoy",
            fileName = isoFileName,
            fileSize = isoSize,
            fileStream = isoStream,
            expectedSha256 = expectedIsoSha256,
            isCancelled = isCancelled,
            onStage = onStage,
            onProgress = onProgress
        )

        onStage("正在刷新缓存并回读校验分区结构…")
        device.sync()
        verifyReadback(device, layout)

        return VentoyInstallReport(
            layout = layout,
            exFat = exFatResult,
            verifiedReadback = true
        )
    }

    internal fun buildVentoyMbr(bootImg: ByteArray, layout: VentoyLayout): ByteArray {
        require(bootImg.size == SECTOR_SIZE)
        val mbr = ByteArray(SECTOR_SIZE)
        System.arraycopy(bootImg, 0, mbr, 0, 446)

        val guid = ByteArray(16)
        SecureRandom().nextBytes(guid)
        // Ventoy unique Disk GUID at 0x180 and MBR Disk Signature at 0x1B8 (matching Utility.c)
        System.arraycopy(guid, 0, mbr, 0x180, 16)
        System.arraycopy(guid, 0, mbr, 0x1B8, 4)
        mbr[0x1BC] = 0
        mbr[0x1BD] = 0

        val diskSizeBytes = layout.totalSectors * SECTOR_SIZE.toLong()
        fillPartitionEntry(
            mbr = mbr,
            offset = 0x1BE,
            diskSizeBytes = diskSizeBytes,
            active = 0x80,
            fsFlag = 0x07, // exFAT
            startSector = layout.part1StartSector,
            sectorCount = layout.part1SectorCount
        )
        fillPartitionEntry(
            mbr = mbr,
            offset = 0x1CE,
            diskSizeBytes = diskSizeBytes,
            active = 0x00,
            fsFlag = 0xEF, // EFI System Partition
            startSector = layout.part2StartSector,
            sectorCount = layout.part2SectorCount
        )
        mbr[0x1FE] = 0x55.toByte()
        mbr[0x1FF] = 0xAA.toByte()
        return mbr
    }

    private fun fillPartitionEntry(
        mbr: ByteArray,
        offset: Int,
        diskSizeBytes: Long,
        active: Int,
        fsFlag: Int,
        startSector: Long,
        sectorCount: Long
    ) {
        val nSector = 63L
        var nHead = 8
        while (nHead in 1..255 && (diskSizeBytes / 512L / nSector / nHead) > 1024L) {
            nHead = if (nHead * 2 >= 256) 0 else nHead * 2
        }
        if (nHead == 0) nHead = 255

        fun packChs(lba: Long): Triple<Int, Int, Int> {
            val cyl = ((lba / nSector / nHead).coerceAtMost(1023L)).toInt()
            val head = ((lba / nSector) % nHead).toInt()
            val sec = ((lba % nSector) + 1L).toInt()
            val secByte = (sec and 0x3F) or ((cyl ushr 2) and 0xC0)
            val cylByte = cyl and 0xFF
            return Triple(head, secByte, cylByte)
        }

        val (sh, ss, sc) = packChs(startSector)
        val (eh, es, ec) = packChs(startSector + sectorCount - 1L)

        val bb = ByteBuffer.wrap(mbr, offset, 16).slice().order(ByteOrder.LITTLE_ENDIAN)
        bb.put(0, active.toByte())
        bb.put(1, sh.toByte())
        bb.put(2, ss.toByte())
        bb.put(3, sc.toByte())
        bb.put(4, fsFlag.toByte())
        bb.put(5, eh.toByte())
        bb.put(6, es.toByte())
        bb.put(7, ec.toByte())
        bb.putInt(8, startSector.toInt())
        bb.putInt(12, sectorCount.toInt())
    }

    private fun writeXzToBlocks(
        device: BlockDevice,
        xzData: ByteArray,
        startLba: Long,
        expectedBytes: Long,
        isCancelled: () -> Boolean
    ) {
        val chunkBytes = 64 * 1024 // 128 sectors
        val buf = ByteArray(chunkBytes)
        var totalWritten = 0L
        var lba = startLba

        XZInputStream(ByteArrayInputStream(xzData)).use { xz ->
            while (true) {
                if (isCancelled()) throw CancellationException("操作已取消")
                var filled = 0
                while (filled < chunkBytes) {
                    val r = xz.read(buf, filled, chunkBytes - filled)
                    if (r <= 0) break
                    filled += r
                }
                if (filled == 0) break
                if (filled % SECTOR_SIZE != 0) {
                    throw IOException("解压后的引导镜像未按 512 字节对齐：$filled")
                }
                device.writeBlocks(lba, filled / SECTOR_SIZE, buf, 0)
                lba += filled / SECTOR_SIZE
                totalWritten += filled
            }
        }
        if (totalWritten != expectedBytes) {
            throw IOException("引导镜像解压长度不匹配：预期 $expectedBytes，实际 $totalWritten")
        }
    }

    private fun verifyReadback(device: BlockDevice, layout: VentoyLayout) {
        val mbr = device.readBytes(0L, 1)
        if ((mbr[510].toInt() and 0xFF) != 0x55 || (mbr[511].toInt() and 0xFF) != 0xAA) {
            throw IOException("MBR 回读校验失败：缺少 0x55AA 签名。")
        }
        if ((mbr[0x1BE + 4].toInt() and 0xFF) != 0x07 || (mbr[0x1CE + 4].toInt() and 0xFF) != 0xEF) {
            throw IOException("MBR 回读校验失败：分区类型不匹配。")
        }
        val exfatRegion = device.readBytes(layout.part1StartSector, 12)
        val fsName = String(exfatRegion, 3, 8, Charsets.US_ASCII)
        if (fsName != "EXFAT   ") {
            throw IOException("exFAT 引导区回读校验失败：$fsName")
        }
        val expectedCsum = ExFatFormatter.computeBootChecksum(exfatRegion, 11 * SECTOR_SIZE)
        val storedCsum = ByteBuffer.wrap(exfatRegion, 11 * SECTOR_SIZE, 4).slice()
            .order(ByteOrder.LITTLE_ENDIAN)
            .getInt(0)
        if (expectedCsum != storedCsum) {
            throw IOException("exFAT 引导扇区校验和回读不匹配。")
        }
        val vtoyBoot = device.readBytes(layout.part2StartSector, 1)
        val label = String(vtoyBoot, 43, 11, Charsets.US_ASCII).trim()
        val fat16 = String(vtoyBoot, 54, 8, Charsets.US_ASCII).trim()
        if (!label.equals("VTOYEFI", ignoreCase = true) || !fat16.startsWith("FAT16")) {
            throw IOException("VTOYEFI 分区回读校验失败（卷标：$label，文件系统：$fat16）。")
        }
    }
}
