package org.nwtf.pe4installer.beta

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.nwtf.pe4installer.beta.core.HashUtils
import org.nwtf.pe4installer.beta.core.Pe4Spec
import org.nwtf.pe4installer.beta.storage.VentoyAssets
import org.nwtf.pe4installer.beta.storage.VentoyDiskWriter
import org.nwtf.pe4installer.beta.storage.readBytes
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

class VentoyDiskWriterTest {

    @Test(expected = IOException::class)
    fun computeLayoutRejectsDiskSmallerThan4Gb() {
        VentoyDiskWriter.computeLayout(4_000_000L) // ~2 GB
    }

    @Test
    fun computeLayoutAlignsVtoyEfiTo4KiB() {
        val totalSectors = 31_266_819L // intentionally non-multiple of 8 (~16 GB)
        val layout = VentoyDiskWriter.computeLayout(totalSectors)
        assertEquals(2048L, layout.part1StartSector)
        assertEquals(65536L, layout.part2SectorCount)
        assertEquals(0L, layout.part2StartSector % 8L)
        assertEquals(layout.part1StartSector + layout.part1SectorCount, layout.part2StartSector)
        assertTrue(layout.part2StartSector + layout.part2SectorCount <= totalSectors)
    }

    @Test
    fun endToEndInstallWithRealVentoyAssetsAndProbeReadback() {
        val assetsDir = File("src/main/assets/ventoy").takeIf { it.isDirectory }
            ?: File("app/src/main/assets/ventoy")
        assertTrue("Ventoy assets directory must exist at ${assetsDir.absolutePath}", assetsDir.isDirectory)

        val assets = VentoyAssets(
            bootImg = File(assetsDir, "boot.img").readBytes(),
            coreImgXz = File(assetsDir, "core.img.xz").readBytes(),
            ventoyDiskImgXz = File(assetsDir, "ventoy.disk.img.xz").readBytes()
        )

        // Simulate 16 GB USB flash drive
        val totalSectors = 31_266_816L
        val dev = SparseBlockDevice(blockSize = 512, blockCount = totalSectors)
        val fakeIso = Random(2026).nextBytes(262_144 + 777) // ~256 KiB test image
        val fakeHash = HashUtils.sha256(fakeIso)

        val report = VentoyDiskWriter.installVentoyAndPe4(
            device = dev,
            assets = assets,
            isoFileName = Pe4Spec.IMAGE_NAME,
            isoSize = fakeIso.size.toLong(),
            isoStream = ByteArrayInputStream(fakeIso),
            expectedIsoSha256 = fakeHash
        )

        assertTrue(report.verifiedReadback)
        assertTrue(dev.synced)
        assertEquals(fakeHash, report.exFat.fileSha256)

        // Probe the virtual USB disk and confirm Ventoy MBR + VTOYEFI detection succeeds
        val probe = VentoyDiskWriter.probeExistingDisk(dev)
        assertTrue("Expected Ventoy MBR probe to succeed: ${probe.summary}", probe.isVentoyMbr)

        // Double-check MBR partition entries
        val mbr = dev.readBytes(0L, 1)
        // Verify GRUB MBR bootstrap code (0x000..0x17F) remained intact from boot.img
        org.junit.Assert.assertArrayEquals(
            assets.bootImg.copyOfRange(0, 0x180),
            mbr.copyOfRange(0, 0x180)
        )
        val bb = ByteBuffer.wrap(mbr).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x80, mbr[0x1BE].toInt() and 0xFF)
        assertEquals(0x07, mbr[0x1BE + 4].toInt() and 0xFF)
        assertEquals(2048, bb.getInt(0x1BE + 8))
        assertEquals(0xEF, mbr[0x1CE + 4].toInt() and 0xFF)
        assertEquals(65536, bb.getInt(0x1CE + 12))
    }
}
