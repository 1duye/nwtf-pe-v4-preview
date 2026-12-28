# NWTF PE Windows 安装器

适用于 64 位 Windows 10 / 11（.NET Framework 4.7.2）。以管理员身份打开 EXE，选择「本机硬盘」或「制作 U 盘」。

## 本机硬盘

1. 选择现有的、未加密的 NTFS 基本分区，可选符合条件的系统分区。目标需有 2 GiB 可用空间。如果 Windows 使用了 BitLocker，请先确认能取回恢复密钥。
2. 默认从 GitHub 下载镜像，约 1.5 GiB，缓存到 `%LOCALAPPDATA%\NWTF-PE\images`。已有对应的官方 ISO 时可点「选择本地 ISO」离线安装。Beta 3 内置的校验清单对应 `v4-preview-beta3` 镜像，与 Beta 1 的 ISO 内容相同。
3. 点击「添加启动项」。确认后安装器会校验 SHA-256，提取 PE 和工具，备份启动配置，并在备份副本中试运行本次修改。成功后把 `NWTF PE` 加到 Windows 启动菜单末尾。
4. 手动重启，在菜单选择 `NWTF PE`。默认启动项不变。如果原来隐藏了启动菜单，安装器会显示菜单。原等待时间为 0 秒时改为 8 秒。

本机部署不格式化、不重新分区。启动文件保存在目标分区的 `\NWTF-PE`，配套工具保存在 `\Programs`，供 PE 启动后从 `Y:\Programs` 加载。已有同名文件或目录时会停止。若分区被加密或无法核实加密状态，请换用其他分区或 U 盘。安装器不会关闭 BitLocker 或安全启动。

**撤销或换版**　打开安装器，选择同一分区并点「移除本机 PE」。移除时会核对启动项归属和文件清单，保留新增或修改过的文件。由安装器调整且之后未变动的菜单选项会恢复。换版请先移除再重新安装。启动配置备份放在 `%ProgramData%\NWTF-PE-Setup-<随机编号>\before.bcd`，完成窗口会给出具体位置。

本机模式依赖这台电脑的 Windows 启动管理器。若硬盘故障或启动管理器损坏，请使用独立救援 U 盘。

## 制作 U 盘

只列出 USB 磁盘。已有 Ventoy 的设备会保留其他文件并更新同名镜像。首次安装 Ventoy 1.1.18 会清空目标盘，需先备份并输入 `ERASE <磁盘编号>`。

## 构建与测试

在仓库根目录运行以下命令。第二条可选，用本机官方 ISO 在临时目录中验证解包、发布和移除。

```powershell
dotnet run --project installer-tests/NwtfInstaller.Tests.csproj -c Release
dotnet run --project installer-tests/NwtfInstaller.Tests.csproj -c Release -- 'C:\path\NWTF社区PE-v4-preview.iso'
.\installer\Build.ps1 -VentoyZip 'C:\path\ventoy-1.1.18-windows.zip' -Output '.\NWTF-PE-v4-preview-Setup.exe'
```

Windows CI 使用 `--offline-bcd` 额外创建空白的临时 BCD 文件，验证两种固件的启动项添加和移除。此项需要管理员权限。测试不会修改本机启动菜单。
