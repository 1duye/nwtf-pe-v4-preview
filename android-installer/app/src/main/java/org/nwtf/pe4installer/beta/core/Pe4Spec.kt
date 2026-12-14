package org.nwtf.pe4installer.beta.core

object Pe4Spec {
    const val APP_TITLE = "NWTF 社区 PE v4-preview 安卓安装器"
    const val APP_STAGE = "Beta"
    const val IMAGE_NAME = "NWTF社区PE-v4-preview.iso"
    const val IMAGE_EDITION = "Windows 10 21H2 x64 (PE4-pre)"

    const val VENTOY_VERSION = "1.1.18"
    const val VENTOY_ASSET_DIR = "ventoy"
    const val VENTOY_BOOT_IMG = "ventoy/boot.img"
    const val VENTOY_CORE_XZ = "ventoy/core.img.xz"
    const val VENTOY_DISK_XZ = "ventoy/ventoy.disk.img.xz"
    const val VENTOY_DISK_4K_XZ = "ventoy/ventoy_4k.disk.img.xz"

    const val VENTOY_BOOT_IMG_SIZE = 512L
    const val VENTOY_BOOT_IMG_SHA256 = "85B4B080765738CA96620C32D8182EDDDBAF6A36149162946D12AA1F9802BC44"
    const val VENTOY_CORE_XZ_SHA256 = "97D70BF738A6E8D72FAE6EB1A8993CEB4AC8BDC92570F2FF87BCD9AEF3723431"
    const val VENTOY_DISK_XZ_SHA256 = "19174F133C4DF8ACDA4423B1BC40AE69961773EF54E286FFD8C42FEFAF6F174F"
    const val VENTOY_DISK_4K_XZ_SHA256 = "FB50A0438491DD7CE339225A9AD554F1AF431F3F1A53C05DD85526718C1C7EE1"

    const val MIN_USB_BYTES = 4_000_000_000L
    const val MAX_MBR_BYTES = 2_199_023_255_040L // ~2 TiB (0xFFFFFFFF * 512)
}
