# NWTF 社区 PE v4-preview · Beta 3

[Windows 安装器](https://github.com/1duye/nwtf-pe-v4-preview/releases/latest/download/NWTF-PE-v4-preview-Online-Setup.exe) · [Android 安装器](https://github.com/1duye/nwtf-pe-v4-preview/releases/latest/download/NWTF-PE-v4-preview-Android-Beta-Online.apk) · [PE 镜像](https://github.com/1duye/nwtf-pe-v4-preview/releases/latest/download/NWTF-PE-v4-preview.iso) · [发行说明](https://github.com/1duye/nwtf-pe-v4-preview/releases/latest)

基于 Win10 21H2 LTSC x64（约 1.51 GiB）。Windows 版可制作 Ventoy U 盘，也可以把 PE 加入本机 Windows 启动菜单。

**不用 U 盘进入 PE**　以管理员身份运行 Windows 安装器，选择「本机硬盘」，选中未加密的 NTFS 分区，再点「添加启动项」。重启时选择 **NWTF PE**。需要撤销时，选回同一分区，点「移除本机 PE」。

- `android-installer/`：Android 在线安装器（Beta，SAF / USB OTG）
- [Windows 安装器与使用说明](installer/README.md)（.NET Framework 4.7.2）
- `network/`：网卡驱动恢复脚本
- `assets/`、`wallpaper.html`：壁纸与图标

两个安装器均小于 20 MiB，安装时从最新发行版下载 ISO 并校验 SHA-256。Beta 3 沿用 Beta 1 的官方 ISO，已有镜像可以直接选用。
