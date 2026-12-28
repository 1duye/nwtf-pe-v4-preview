# Android 安装器 (Beta 3)

Android 8.0+ 在线安装器（约 18 MiB），支持 **SAF 保留数据写入** 与 **USB OTG 直写 Ventoy 1.1.18**。

安装时从 GitHub 最新 Release 下载 PE ISO，按发布清单校验 SHA-256 后缓存到应用缓存目录。也可手动选择本地 ISO。

```powershell
.\Build-Apk.ps1
```

Release 签名需自备 `signing/nwtf-beta-release.jks`。
