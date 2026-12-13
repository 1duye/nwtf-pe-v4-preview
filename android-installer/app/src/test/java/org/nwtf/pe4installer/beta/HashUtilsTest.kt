package org.nwtf.pe4installer.beta

import org.junit.Assert.assertEquals
import org.junit.Test
import org.nwtf.pe4installer.beta.core.HashUtils
import java.io.ByteArrayInputStream

class HashUtilsTest {
    @Test
    fun sha256MatchesStandardVector() {
        val expected = "BA7816BF8F01CFEA414140DE5DAE2223B00361A396177A9CB410FF61F20015AD"
        assertEquals(expected, HashUtils.sha256("abc".toByteArray(Charsets.US_ASCII)))
        val (len, streamHash) = HashUtils.sha256Stream(ByteArrayInputStream("abc".toByteArray(Charsets.US_ASCII)), 3L)
        assertEquals(3L, len)
        assertEquals(expected, streamHash)
    }

    @Test
    fun formatHelpersProduceReadableUnits() {
        assertEquals("1.50 GiB", HashUtils.formatBytes(1_615_976_448L))
        assertEquals("16.0 GB", HashUtils.formatDecimalCapacity(16_000_000_000L))
    }
}
