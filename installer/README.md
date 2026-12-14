# Windows 在线安装器

64 位 Windows 10/11（.NET Framework 4.7.2）。EXE 约 17 MiB，只内嵌 Ventoy 1.1.18；安装时从 GitHub 最新 Release 下载 ISO，校验 SHA-256 后写入。镜像缓存在 `%LOCALAPPDATA%\NWTF-PE\images`。

```powershell
.\Build.ps1 -VentoyZip 'C:\path\ventoy-1.1.18-windows.zip' -Output '.\NWTF-PE-v4-preview-Setup.exe'
```

Ventoy 盘保留其他文件并更新同名镜像；空白/非 Ventoy 盘需输入 `ERASE <磁盘编号>`。
