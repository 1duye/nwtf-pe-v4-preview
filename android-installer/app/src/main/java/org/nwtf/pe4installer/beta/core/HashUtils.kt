package org.nwtf.pe4installer.beta.core

import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException

object HashUtils {
    private val HEX_CHARS = "0123456789ABCDEF".toCharArray()

    fun toHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }

    fun sha256(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        return toHex(md.digest(bytes))
    }

    fun sha256Stream(
        input: InputStream,
        totalBytes: Long = -1L,
        isCancelled: () -> Boolean = { false },
        onProgress: ((Long, Long) -> Unit)? = null
    ): Pair<Long, String> {
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(1024 * 1024)
        var processed = 0L
        var lastReport = 0L
        while (true) {
            if (isCancelled()) throw CancellationException("操作已取消")
            val read = input.read(buffer)
            if (read <= 0) break
            md.update(buffer, 0, read)
            processed += read
            if (onProgress != null && (processed - lastReport >= 4L * 1024 * 1024 || processed == totalBytes)) {
                onProgress(processed, totalBytes)
                lastReport = processed
            }
        }
        onProgress?.invoke(processed, if (totalBytes > 0) totalBytes else processed)
        return processed to toHex(md.digest())
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 0) return "未知"
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            bytes >= gb -> String.format(Locale.US, "%.2f GiB", bytes / gb)
            bytes >= mb -> String.format(Locale.US, "%.1f MiB", bytes / mb)
            bytes >= kb -> String.format(Locale.US, "%.1f KiB", bytes / kb)
            else -> "$bytes B"
        }
    }

    fun formatDecimalCapacity(bytes: Long): String {
        if (bytes <= 0) return "未知"
        return String.format(Locale.US, "%.1f GB", bytes / 1_000_000_000.0)
    }
}
