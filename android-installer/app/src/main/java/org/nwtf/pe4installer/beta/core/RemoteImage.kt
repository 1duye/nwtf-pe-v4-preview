package org.nwtf.pe4installer.beta.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.cancellation.CancellationException

data class RemoteImage(
    val releaseTag: String,
    val assetName: String,
    val size: Long,
    val sha256: String,
    val downloadUrl: String
)

object RemoteReleaseClient {
    private const val REPOSITORY = "1duye/nwtf-pe-v4-preview"
    private const val MANIFEST_URL =
        "https://github.com/$REPOSITORY/releases/latest/download/latest-image.json"
    private const val RELEASES_API =
        "https://api.github.com/repos/$REPOSITORY/releases?per_page=20"

    fun getLatest(): RemoteImage {
        return try {
            parseManifest(loadText(MANIFEST_URL))
        } catch (_: Exception) {
            parseReleases(loadText(RELEASES_API))
        }
    }

    private fun parseManifest(text: String): RemoteImage {
        val obj = JSONObject(text)
        return checked(
            obj.getString("release"),
            obj.getString("name"),
            obj.getLong("size"),
            obj.getString("sha256"),
            obj.getString("url")
        )
    }

    private fun parseReleases(text: String): RemoteImage {
        val releases = JSONArray(text)
        for (i in 0 until releases.length()) {
            val release = releases.optJSONObject(i) ?: continue
            if (release.optBoolean("draft")) continue
            val assets = release.optJSONArray("assets") ?: continue
            for (j in 0 until assets.length()) {
                val asset = assets.optJSONObject(j) ?: continue
                val name = asset.optString("name")
                val digest = asset.optString("digest")
                if (!name.endsWith(".iso", ignoreCase = true) ||
                    !digest.startsWith("sha256:", ignoreCase = true)
                ) continue
                try {
                    return checked(
                        release.optString("tag_name"),
                        name,
                        asset.optLong("size"),
                        digest.substringAfter(':'),
                        asset.optString("browser_download_url")
                    )
                } catch (_: IOException) {
                    // Ignore a malformed or unrelated ISO and keep looking.
                }
            }
        }
        throw IOException("最新 Release 中没有带 SHA-256 的 PE 镜像。")
    }

    private fun checked(
        tag: String,
        name: String,
        size: Long,
        sha256: String,
        url: String
    ): RemoteImage {
        if (tag.isBlank() || name.isBlank() || size !in 256L * 1024 * 1024..16L * 1024 * 1024 * 1024) {
            throw IOException("镜像清单中的内容无效。")
        }
        if (!url.startsWith("https://")) throw IOException("镜像下载地址不安全。")
        if (!Regex("^[0-9a-fA-F]{64}$").matches(sha256)) {
            throw IOException("镜像清单缺少有效的 SHA-256。")
        }
        return RemoteImage(tag, name, size, sha256.uppercase(), url)
    }

    private fun loadText(url: String): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "NWTF-PE-Android/4.0")
            setRequestProperty("Accept", "application/json")
        }
        try {
            if (connection.responseCode !in 200..299) {
                throw IOException("GitHub 返回 HTTP ${connection.responseCode}")
            }
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (e: IOException) {
            throw IOException("无法查询最新 PE 版本，请检查网络后重试。", e)
        } finally {
            connection.disconnect()
        }
    }
}

object RemoteImageCache {
    private const val FILE_NAME = "current.iso"
    private const val META_NAME = "current.json"

    fun cached(context: Context): IsoSource.Downloaded? {
        val dir = File(context.cacheDir, "nwtf-pe-images")
        val file = File(dir, FILE_NAME)
        val meta = File(dir, META_NAME)
        if (!file.isFile || !meta.isFile) return null
        return runCatching {
            val obj = JSONObject(meta.readText())
            val image = RemoteImage(
                obj.getString("release"),
                obj.getString("name"),
                obj.getLong("size"),
                obj.getString("sha256"),
                obj.getString("url")
            )
            if (file.length() == image.size) IsoSource.Downloaded(file, image) else null
        }.getOrNull()
    }

    fun download(
        context: Context,
        image: RemoteImage,
        isCancelled: () -> Boolean,
        onStage: (String) -> Unit,
        onProgress: (Long, Long) -> Unit
    ): IsoSource.Downloaded {
        val dir = File(context.cacheDir, "nwtf-pe-images").apply { mkdirs() }
        val target = File(dir, FILE_NAME)
        val partial = File(dir, "$FILE_NAME.partial")
        if (target.isFile && target.length() == image.size) {
            onStage("正在校验已下载的 PE 镜像…")
            if (sha256(target, image.size, isCancelled, onProgress) == image.sha256) {
                writeMeta(dir, image)
                return IsoSource.Downloaded(target, image)
            }
        }
        target.delete()
        partial.delete()

        onStage("正在下载 ${image.releaseTag} 的最新镜像…")
        val connection = (URL(image.downloadUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 30_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "NWTF-PE-Android/4.0")
        }
        try {
            if (connection.responseCode !in 200..299) {
                throw IOException("下载镜像失败：HTTP ${connection.responseCode}")
            }
            val md = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(1024 * 1024)
            var done = 0L
            var lastReport = 0L
            connection.inputStream.use { input ->
                FileOutputStream(partial).use { output ->
                    while (true) {
                        if (isCancelled()) throw CancellationException("下载已取消")
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        md.update(buffer, 0, read)
                        done += read
                        if (done > image.size) throw IOException("下载内容超过清单声明的大小。")
                        if (done - lastReport >= 2L * 1024 * 1024 || done == image.size) {
                            onProgress(done, image.size)
                            lastReport = done
                        }
                    }
                    output.fd.sync()
                }
            }
            if (done != image.size) throw IOException("镜像下载不完整，目标盘未作修改。")
            val actual = HashUtils.toHex(md.digest())
            if (!actual.equals(image.sha256, ignoreCase = true)) {
                throw IOException("镜像 SHA-256 与最新 Release 不一致，目标盘未作修改。")
            }
            if (target.exists() && !target.delete()) throw IOException("无法替换旧的本机镜像缓存。")
            if (!partial.renameTo(target)) throw IOException("无法保存本机镜像缓存。")
            writeMeta(dir, image)
            return IsoSource.Downloaded(target, image)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("下载最新 PE 镜像失败，请检查网络或代理后重试。", e)
        } finally {
            connection.disconnect()
            if (partial.exists()) partial.delete()
        }
    }

    private fun sha256(
        file: File,
        size: Long,
        isCancelled: () -> Boolean,
        onProgress: (Long, Long) -> Unit
    ): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(1024 * 1024)
        var done = 0L
        var lastReport = 0L
        FileInputStream(file).use { input ->
            while (true) {
                if (isCancelled()) throw CancellationException("校验已取消")
                val read = input.read(buffer)
                if (read <= 0) break
                md.update(buffer, 0, read)
                done += read
                if (done - lastReport >= 2L * 1024 * 1024 || done == size) {
                    onProgress(done, size)
                    lastReport = done
                }
            }
        }
        return HashUtils.toHex(md.digest())
    }

    private fun writeMeta(dir: File, image: RemoteImage) {
        val temp = File(dir, "$META_NAME.partial")
        val meta = File(dir, META_NAME)
        temp.writeText(JSONObject().apply {
            put("release", image.releaseTag)
            put("name", image.assetName)
            put("size", image.size)
            put("sha256", image.sha256)
            put("url", image.downloadUrl)
        }.toString())
        if (meta.exists()) meta.delete()
        if (!temp.renameTo(meta)) temp.copyTo(meta, overwrite = true)
    }
}
