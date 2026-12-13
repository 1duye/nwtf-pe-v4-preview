# Android 安装器 (Beta)

Android 8.0+ 安装器，支持 **SAF 保留数据写入** 与 **USB OTG 直写 Ventoy 1.1.18**。

- `lite`：不含镜像（~18 MiB）
- `offline`：内嵌 `pe4-pre.iso`（~1.52 GiB）

```powershell
.\Build-Apk.ps1 -Edition Both
```

Release 签名需自备 `signing/nwtf-beta-release.jks`。
