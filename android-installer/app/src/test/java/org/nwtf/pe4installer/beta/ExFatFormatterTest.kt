package org.nwtf.pe4installer.beta

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.nwtf.pe4installer.beta.core.HashUtils
import org.nwtf.pe4installer.beta.core.Pe4Spec
import org.nwtf.pe4installer.beta.storage.ExFatFormatter
import org.nwtf.pe4installer.beta.storage.readBytes
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

class ExFatFormatterTest {

    @Test
    fun compressedUpcaseTableDecompressesWithoutEofSentinel() {
        val table = ExFatFormatter.compressedUpcaseTableBytes()
        assertTrue("Table must be even byte length", table.size % 2 == 0)
        val bb = ByteBuffer.wrap(table).order(ByteOrder.LITTLE_ENDIAN)
        val decompressed = CharArray(65536) { it.toChar() }
        var code = 0
        while (bb.hasRemaining()) {
            val entry = bb.short.toInt() and 0xFFFF
            if (entry == 0xFFFF) {
                assertTrue("0xFFFF run marker must have a following count", bb.hasRemaining())
                val run = bb.short.toInt() and 0xFFFF
                assertTrue("Run length must be >= 2", run >= 2)
                code += run
            } else {
                decompressed[code] = entry.toChar()
                code++
            }
        }
        assertTrue("Decompressed length should fit BMP", code <= 65536)
        assertEquals('A', decompressed['a'.code])
        assertEquals('Z', decompressed['z'.code])
        assertEquals('社', decompressed['社'.code])
        assertEquals('Ｚ', decompressed['ｚ'.code])
    }

    @Test
    fun formatAndWriteSingleFileProducesValidExFatAndExactContent() {
        // Simulate 16 GiB partition starting at LBA 2048
        val partStart = 2048L
        val partSectors = 31_250_000L
        val dev = SparseBlockDevice(blockSize = 512, blockCount = partStart + partSectors + 65536L)

        // Non-cluster-aligned payload (100,000 bytes across 4 clusters of 32 KiB)
        val payload = Random(42).nextBytes(100_000)
        val expectedHash = HashUtils.sha256(payload)

        val result = ExFatFormatter.formatAndWriteSingleFile(
            device = dev,
            partitionStartLba = partStart,
            partitionSectorCount = partSectors,
            volumeLabel = "Ventoy",
            fileName = Pe4Spec.IMAGE_NAME,
            fileSize = payload.size.toLong(),
            fileStream = ByteArrayInputStream(payload),
            expectedSha256 = expectedHash
        )

        assertEquals(32768, result.clusterSize)
        assertEquals(expectedHash, result.fileSha256)

        // Verify main and backup boot regions match and checksum is valid
        val mainBoot = dev.readBytes(partStart, 12)
        val backupBoot = dev.readBytes(partStart + 12, 12)
        assertArrayEquals(mainBoot, backupBoot)
        assertEquals("EXFAT   ", String(mainBoot, 3, 8, Charsets.US_ASCII))
        val expectedCsum = ExFatFormatter.computeBootChecksum(mainBoot, 11 * 512)
        val storedCsum = ByteBuffer.wrap(mainBoot).order(ByteOrder.LITTLE_ENDIAN).getInt(11 * 512)
        assertEquals(expectedCsum, storedCsum)

        // Parse boot sector to locate cluster heap and read back file bytes
        val vbr = ByteBuffer.wrap(mainBoot, 0, 512).order(ByteOrder.LITTLE_ENDIAN)
        val clusterHeapOffset = vbr.getInt(0x58).toLong()
        val sectorsPerCluster = 1 shl (vbr.get(0x6D).toInt() and 0xFF)
        val rootCluster = vbr.getInt(0x60)
        assertEquals(result.rootCluster, rootCluster)

        // Verify Root Directory entries: VolumeLabel(0x83), Bitmap(0x81), Upcase(0x82), File(0x85)
        val rootLba = partStart + clusterHeapOffset + (rootCluster.toLong() - 2L) * sectorsPerCluster
        val rootBytes = dev.readBytes(rootLba, sectorsPerCluster)
        assertEquals(0x83, rootBytes[0].toInt() and 0xFF)
        assertEquals(0x81, rootBytes[32].toInt() and 0xFF)
        assertEquals(0x82, rootBytes[64].toInt() and 0xFF)
        assertEquals(0x85, rootBytes[96].toInt() and 0xFF)
        assertEquals(0xC0, rootBytes[128].toInt() and 0xFF)
        assertEquals(0xC1, rootBytes[160].toInt() and 0xFF)

        // Read back file from fileFirstCluster and compare exact bytes
        val fileLba = partStart + clusterHeapOffset + (result.fileFirstCluster.toLong() - 2L) * sectorsPerCluster
        val sectorsNeeded = (payload.size + 511) / 512
        val rawRead = dev.readBytes(fileLba, sectorsNeeded)
        assertArrayEquals(payload, rawRead.copyOf(payload.size))
    }
}
