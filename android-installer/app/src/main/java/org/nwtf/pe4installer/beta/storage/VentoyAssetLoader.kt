package org.nwtf.pe4installer.beta.storage

import android.content.Context
import org.nwtf.pe4installer.beta.core.HashUtils
import org.nwtf.pe4installer.beta.core.Pe4Spec
import java.io.IOException

data class AssetVerifyItem(
    val label: String,
    val expectedHash: String,
    val actualHash: String,
    val sizeBytes: Long,
    val matched: Boolean
)

object VentoyAssetLoader {
    fun load(context: Context): VentoyAssets {
        val boot = readAsset(context, Pe4Spec.VENTOY_BOOT_IMG)
        val core = readAsset(context, Pe4Spec.VENTOY_CORE_XZ)
        val disk = readAsset(context, Pe4Spec.VENTOY_DISK_XZ)
        return VentoyAssets(bootImg = boot, coreImgXz = core, ventoyDiskImgXz = disk)
    }

    fun verifyAll(context: Context): List<AssetVerifyItem> {
        val specs = listOf(
            Triple("Ventoy boot.img", Pe4Spec.VENTOY_BOOT_IMG, Pe4Spec.VENTOY_BOOT_IMG_SHA256),
            Triple("Ventoy core.img.xz", Pe4Spec.VENTOY_CORE_XZ, Pe4Spec.VENTOY_CORE_XZ_SHA256),
            Triple("Ventoy ventoy.disk.img.xz", Pe4Spec.VENTOY_DISK_XZ, Pe4Spec.VENTOY_DISK_XZ_SHA256),
            Triple("Ventoy ventoy_4k.disk.img.xz", Pe4Spec.VENTOY_DISK_4K_XZ, Pe4Spec.VENTOY_DISK_4K_XZ_SHA256)
        )
        return specs.map { (label, assetPath, expected) ->
            val bytes = readAsset(context, assetPath)
            val actual = HashUtils.sha256(bytes)
            AssetVerifyItem(
                label = label,
                expectedHash = expected,
                actualHash = actual,
                sizeBytes = bytes.size.toLong(),
                matched = actual.equals(expected, ignoreCase = true)
            )
        }
    }

    private fun readAsset(context: Context, path: String): ByteArray {
        return try {
            context.assets.open(path).use { it.readBytes() }
        } catch (e: Exception) {
            throw IOException("读取内置 Ventoy 资源失败：$path", e)
        }
    }
}
