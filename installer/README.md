# Windows 安装器

64 位 Windows 10/11 安装器（.NET 4.7.2），内置 `NWTF社区PE-v4-preview.iso` 与 [Ventoy 1.1.18](https://github.com/ventoy/Ventoy/releases/tag/v1.1.18)。

```powershell
.\Build.ps1 -Iso 'C:\path\NWTF社区PE-v4-preview.iso' -VentoyZip 'C:\path\ventoy-1.1.18-windows.zip' -Output '.\NWTF-PE-v4-preview-Setup.exe'
Start-Process .\NWTF-PE-v4-preview-Setup.exe -ArgumentList '--check', '.\check.txt' -Wait
```

Ventoy 盘保留数据追加 ISO；空白/非 Ventoy 盘需输入 `ERASE <磁盘编号>` 后写入。
