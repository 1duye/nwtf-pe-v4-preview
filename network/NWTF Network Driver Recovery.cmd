@echo off
setlocal
set "DRIVER_SCRIPT="
for %%D in (A B C D E F G H I J K L M N O P Q R S T U V W X Y Z) do if not defined DRIVER_SCRIPT if exist "%%D:\Programs\Network Recovery\Load-NIC-Drivers.ps1" set "DRIVER_SCRIPT=%%D:\Programs\Network Recovery\Load-NIC-Drivers.ps1"
if not defined DRIVER_SCRIPT (
  echo 找不到 PE 中的网卡驱动恢复工具。
  pause
  exit /b 1
)
powershell.exe -NoProfile -ExecutionPolicy Bypass -NoExit -File "%DRIVER_SCRIPT%"
