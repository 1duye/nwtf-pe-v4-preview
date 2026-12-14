# NWTF 社区 PE v4-preview

基于 Win10 21H2 LTSC x64（~1.51 GiB），配合 Ventoy 1.1.18 使用。

- `android-installer/`：Android 在线安装器（Beta，SAF / USB OTG）
- `installer/`：Windows 在线安装器（.NET 4.7.2）
- `network/`：网卡驱动恢复脚本
- `assets/`、`wallpaper.html`：壁纸与图标

两个安装器都约 17–18 MiB，安装时从最新 Release 拉取 ISO 并校验 SHA-256。成品见 [Releases](https://github.com/1duye/nwtf-pe-v4-preview/releases)。
