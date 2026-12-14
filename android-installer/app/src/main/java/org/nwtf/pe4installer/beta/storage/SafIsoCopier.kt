package org.nwtf.pe4installer.beta.storage

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import org.nwtf.pe4installer.beta.core.HashUtils
import org.nwtf.pe4installer.beta.core.IsoSource
import org.nwtf.pe4installer.beta.core.Pe4Spec
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

data class SafCopyReport(
    val skippedIdentical: Boolean,
    val targetName: String,
    val bytesWritten: Long,
    val sha256: String
)

object SafIsoCopier {
    fun copyToDirectory(
        context: Context,
        treeUri: Uri,
        source: IsoSource,
        targetFileName: String = Pe4Spec.IMAGE_NAME,
        isCancelled: () -> Boolean = { false },
        onStage: (String) -> Unit = {},
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): SafCopyReport {
        val dir = DocumentFile.fromTreeUri(context, treeUri)
            ?: throw IOException("无法访问所选目录，请重新授权。")
        if (!dir.canWrite()) {
            throw IOException("所选目录不可写，请确认 U 盘或存储目录未设为只读。")
        }

        val existing = dir.findFile(targetFileName)
        if (existing != null) {
            val existingLen = existing.length()
            val expectedHash = source.expectedSha256
            if (existingLen == source.sizeBytes && expectedHash != null) {
                onStage("发现同名文件，正在校验是否与当前 PE4-pre 完全一致…")
                val existingHash = context.contentResolver.openInputStream(existing.uri)?.use { input ->
                    HashUtils.sha256Stream(
                        input = input,
                        totalBytes = existingLen,
                        isCancelled = isCancelled,
                        onProgress = onProgress
                    ).second
                } ?: throw IOException("无法读取目标目录中已存在的同名文件。")

                if (existingHash.equals(expectedHash, ignoreCase = true)) {
                    return SafCopyReport(
                        skippedIdentical = true,
                        targetName = targetFileName,
                        bytesWritten = existingLen,
                        sha256 = existingHash
                    )
                }
            }
            if (!source.isDownloaded) throw IOException(
                "目标目录已存在不同内容的 $targetFileName。本地 ISO 不会自动覆盖，请先手动重命名或删除该文件。"
            )
        }

        val replacing = existing != null
        val writeName = if (replacing) ".nwtf-" + UUID.randomUUID().toString().replace("-", "") + ".partial" else targetFileName
        val targetFile = dir.createFile("application/octet-stream", writeName)
            ?: throw IOException("无法在所选目录创建 $targetFileName，请检查剩余空间是否足够（需约 1.6 GB）。")

        var completed = false
        var published = false
        try {
            onStage("正在写入 $targetFileName …")
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(1024 * 1024)
            var written = 0L
            var lastReport = 0L

            source.openStream(context).use { input ->
                context.contentResolver.openOutputStream(targetFile.uri, "w")?.use { output ->
                    while (true) {
                        if (isCancelled()) throw CancellationException("写入已取消")
                        val r = input.read(buf)
                        if (r <= 0) break
                        output.write(buf, 0, r)
                        md.update(buf, 0, r)
                        written += r
                        if (written - lastReport >= 2L * 1024 * 1024 || written == source.sizeBytes) {
                            onProgress(written, source.sizeBytes)
                            lastReport = written
                        }
                    }
                    output.flush()
                } ?: throw IOException("无法打开目标输出流。")
            }

            if (written != source.sizeBytes) {
                throw IOException("写入字节数不完整：$written / ${source.sizeBytes}")
            }
            val actualHash = HashUtils.toHex(md.digest())
            val expectedHash = source.expectedSha256
            if (expectedHash != null && !actualHash.equals(expectedHash, ignoreCase = true)) {
                throw IOException("写入数据 SHA-256 校验失败！预期：$expectedHash，实际：$actualHash")
            }

            if (replacing) {
                onStage("校验通过，正在替换旧版镜像…")
                val backupName = ".nwtf-" + UUID.randomUUID().toString().replace("-", "") + ".old"
                if (!existing!!.renameTo(backupName)) {
                    throw IOException("无法暂存旧版镜像，原文件未替换。")
                }
                if (!targetFile.renameTo(targetFileName)) {
                    existing.renameTo(targetFileName)
                    throw IOException("无法发布新版镜像，已尝试恢复原文件。")
                }
                published = true
                dir.findFile(backupName)?.delete()
            } else {
                published = true
            }
            completed = true
            return SafCopyReport(
                skippedIdentical = false,
                targetName = targetFileName,
                bytesWritten = written,
                sha256 = actualHash
            )
        } finally {
            if (!completed && !published) {
                runCatching { targetFile.delete() }
            }
        }
    }
}
