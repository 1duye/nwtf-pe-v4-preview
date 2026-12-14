package org.nwtf.pe4installer.beta.core

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

sealed class IsoSource {
    abstract val displayName: String
    abstract val sizeBytes: Long
    abstract val expectedSha256: String?
    abstract val isDownloaded: Boolean

    abstract fun openStream(context: Context): InputStream

    data class Downloaded(
        val file: File,
        val image: RemoteImage
    ) : IsoSource() {
        override val displayName: String = image.assetName
        override val sizeBytes: Long = image.size
        override val expectedSha256: String = image.sha256
        override val isDownloaded: Boolean = true

        override fun openStream(context: Context): InputStream = FileInputStream(file)
    }

    data class External(
        val uri: Uri,
        override val displayName: String,
        override val sizeBytes: Long
    ) : IsoSource() {
        override val expectedSha256: String? = null
        override val isDownloaded: Boolean = false

        override fun openStream(context: Context): InputStream {
            return context.contentResolver.openInputStream(uri)
                ?: throw IOException("无法打开所选 ISO 文件：$displayName")
        }
    }

    companion object {
        fun fromExternalUri(context: Context, uri: Uri): External {
            var name = Pe4Spec.IMAGE_NAME
            var size = -1L
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) name = cursor.getString(nameIdx)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                }
            }
            if (size <= 0L) {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length > 0L) size = afd.length
                }
            }
            if (size <= 0L) throw IOException("无法读取所选 ISO 文件的大小，请重新选择本地文件。")
            return External(uri = uri, displayName = name, sizeBytes = size)
        }
    }
}
