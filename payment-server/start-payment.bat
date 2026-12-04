@echo off
REM Laaper 支付服务启动器
REM
REM 用法：
REM   start-payment.bat          启动（局域网可访问）
REM   start-payment.bat status   看状态
REM   start-payment.bat stop     停止
REM
REM 为什么默认 HOST=0.0.0.0：手机是另一台设备，绑回环它连不上。
REM 这样做的前提是 PAY_API_TOKEN 必须配好 —— 服务端自己会检查，没配就拒绝启动。

setlocal
cd /d "%~dp0"

set HOST=0.0.0.0
set PORT=8787

REM 从 state 读 token（避免写在这份可提交的脚本里）
for /f "usebackq delims=" %%i in (`powershell -NoProfile -Command "(Get-Content 'D:\LAAP\_state\laaper-payment.json' -Raw | ConvertFrom-Json).payApiToken"`) do set PAY_API_TOKEN=%%i

if "%PAY_API_TOKEN%"=="" (
  echo [错误] 读不到 PAY_API_TOKEN，检查 D:\LAAP\_state\laaper-payment.json
  exit /b 1
)

if /i "%1"=="status" (
  powershell -NoProfile -Command "try { $r = Invoke-RestMethod 'http://127.0.0.1:8787/health' -TimeoutSec 3; Write-Host ('  运行中  sandbox=' + $r.sandbox + '  entitlementSync=' + $r.entitlementSync) } catch { Write-Host '  未运行' }"
  exit /b 0
)

if /i "%1"=="stop" (
  for /f "tokens=5" %%p in ('netstat -ano ^| findstr ":8787" ^| findstr LISTENING') do (
    taskkill /F /PID %%p >nul 2>&1
    echo   已停止 PID %%p
  )
  exit /b 0
)

echo [Laaper 支付服务] 监听 %HOST%:%PORT%
echo   手机访问地址：http://192.168.10.167:%PORT%
node --no-warnings src/index.js
