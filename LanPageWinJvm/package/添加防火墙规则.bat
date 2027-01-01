@echo off
chcp 65001 >nul
net session >nul 2>&1
if %errorlevel% neq 0 (
  powershell -NoProfile -Command "Start-Process -FilePath '%~f0' -Verb RunAs"
  exit /b
)
netsh advfirewall firewall add rule name="LanPage (TCP 80)" dir=in action=allow protocol=TCP localport=80 profile=any >nul
netsh advfirewall firewall add rule name="LanPage (TCP 8080)" dir=in action=allow protocol=TCP localport=8080 profile=any >nul
netsh advfirewall firewall add rule name="LanPage (TCP 8443)" dir=in action=allow protocol=TCP localport=8443 profile=any >nul
netsh advfirewall firewall add rule name="LanPage (UDP 53)" dir=in action=allow protocol=UDP localport=53 profile=any >nul
echo 已添加 Windows 防火墙放行规则：TCP 80 / 8080 / 8443、UDP 53（入站）。
echo 现在可以启动 LanPage.exe 或 LanPage-CMD.exe 了。按任意键关闭本窗口。
pause >nul
