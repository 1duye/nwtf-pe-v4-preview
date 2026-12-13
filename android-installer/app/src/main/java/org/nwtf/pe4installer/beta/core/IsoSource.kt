package org.nwtf.pe4installer.beta.core

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.IOException
import java.io.InputStream

sealed class IsoSource {
    abstract val displayName: String
    abstract val sizeBytes: Long
    abstract val isEmbedded: Boolean
    abstract val expectedSha256: String?

    abstract fun openStream(context: Context): InputStream

    data class Embedded(
        override val displayName: String = Pe4Spec.IMAGE_NAME,
        override val sizeBytes: Long = Pe4Spec.IMAGE_SIZE
    ) : IsoSource() {
        override val isEmbedded: Boolean = true
        override val expectedSha256: String = Pe4Spec.IMAGE_SHA256

        override fun openStream(context: Context): InputStream {
            return context.assets.open(Pe4Spec.IMAGE_ASSET_NAME)
        }
    }

    data class External(
        val uri: Uri,
        override val displayName: String,
        override val sizeBytes: Long,
        val matchesOfficialPin: Boolean? = null
    ) : IsoSource() {
        override val isEmbedded: Boolean = false
        override val expectedSha256: String?
            get() = if (sizeBytes == Pe4Spec.IMAGE_SIZE && matchesOfficialPin != false) {
                Pe4Spec.IMAGE_SHA256
            } else {
                null
            }

        override fun openStream(context: Context): InputStream {
            return context.contentResolver.openInputStream(uri)
                ?: throw IOException("无法打开所选 ISO 文件：$displayName")
        }
    }

    companion object {
        fun hasEmbeddedIso(context: Context): Boolean {
            return try {
                val list = context.assets.list("") ?: emptyArray()
                Pe4Spec.IMAGE_ASSET_NAME in list
            } catch (_: Exception) {
                false
            }
        }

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
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        name = cursor.getString(nameIdx)
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx)
                    }
                }
            }
            if (size <= 0L) {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length > 0L) size = afd.length
                }
            }
            if (size <= 0L) {
                throw IOException("无法读取所选 ISO 文件的大小，请重新选择本地文件。")
            }
            return External(uri = uri, displayName = name, sizeBytes = size)
        }
    }
}
