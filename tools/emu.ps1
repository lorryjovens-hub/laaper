<#
.SYNOPSIS
    Laaper 的手机调试工具：起模拟器、装包、打开 App、按文字点击、截图、看日志。

.DESCRIPTION
    为什么要有这个脚本 —— 三个真实踩过的坑：

    1. **不要在 git-bash 里调 adb**。`adb shell cat /sdcard/x.xml` 会被 MSYS
       改写成 `C:/.../sdcard/x.xml`，读回来是空的，看起来像"dump 失败"。
       这个脚本全用 PowerShell，路径原样传给 adb。

    2. **uiautomator dump 不能连着调**。前一个 dump 的 UiAutomationService
       还没释放，后一个就注册，会抛
       `IllegalStateException: UiAutomationService ... already registered`，
       然后系统弹出一个"App isn't responding"——**那不是 App 崩了**，
       是 dump 自己崩了，很容易误判成自己的代码出问题。
       所以这里每次 dump 之间至少隔 DUMP_GAP_MS，并且失败自动重试。

    3. **不要写死坐标**。布局一变，写死的坐标就点错地方（实测点到过 Browser）。
       要按文字找节点，从 bounds 算中心点。

.EXAMPLE
    .\tools\emu.ps1 start
    .\tools\emu.ps1 build
    .\tools\emu.ps1 shot main
    .\tools\emu.ps1 tap "Settings"
    .\tools\emu.ps1 text "17744637667"
    .\tools\emu.ps1 tap-text "获取验证码"
    .\tools\emu.ps1 log
#>
[CmdletBinding()]
param(
    [Parameter(Position = 0)]
    [string]$Action = "status",
    [Parameter(Position = 1)]
    [string]$Arg1,
    [Parameter(Position = 2)]
    [string]$Arg2
)

$ErrorActionPreference = "Stop"

$Sdk = "C:\Users\user\AppData\Local\Android\Sdk"
$Adb = Join-Path $Sdk "platform-tools\adb.exe"
$Emu = Join-Path $Sdk "emulator\emulator.exe"
$Avd = "Medium_Phone_API_36.0"
$Root = Split-Path -Parent $PSScriptRoot
$Pkg = "org.laap.laaper"
$Activity = "$Pkg/com.wangzan101.mika.ui.MainActivity"
$ShotDir = Join-Path $Root "build\shots"

# dump 之间最少隔这么久。实测 800ms 以下容易撞上 already registered。
$script:DumpGapMs = 1200
$script:LastDumpAt = [DateTime]::MinValue

if (-not (Test-Path $Adb)) { throw "找不到 adb：$Adb" }
New-Item -ItemType Directory -Force -Path $ShotDir | Out-Null

function Invoke-Adb {
    param([string[]]$Args, [switch]$Quiet)
    $out = & $Adb @Args 2>&1
    if (-not $Quiet) { $out | ForEach-Object { "  $_" } }
    return $out
}

function Get-Device {
    $lines = & $Adb devices 2>$null
    return ($lines | Where-Object { $_ -match "^(emulator-\d+|\S+)\s+device\b" } | Select-Object -First 1) -replace "\s+device.*$", ""
}

function Wait-Device {
    param([int]$TimeoutSec = 180)
    $t0 = Get-Date
    while (((Get-Date) - $t0).TotalSeconds -lt $TimeoutSec) {
        if (Get-Device) { return $true }
        Start-Sleep -Seconds 3
    }
    return $false
}

# ── UI dump（带节流 + 重试）─────────────────────────────────
function Get-UiXml {
    # 节流：距上次 dump 不够 DumpGapMs 就等
    $since = ((Get-Date) - $script:LastDumpAt).TotalMilliseconds
    if ($since -lt $script:DumpGapMs) {
        Start-Sleep -Milliseconds ([int]($script:DumpGapMs - $since))
    }

    for ($i = 1; $i -le 3; $i++) {
        & $Adb shell uiautomator dump /sdcard/_ui.xml 2>&1 | Out-Null
        $script:LastDumpAt = Get-Date
        Start-Sleep -Milliseconds 300
        $raw = (& $Adb shell cat /sdcard/_ui.xml 2>&1) -join "`n"
        if ($raw -match "<hierarchy") { return $raw }
        if ($i -lt 3) {
            Write-Host "  (dump 第 $i 次没拿到，等 1.5 秒重试)" -ForegroundColor DarkYellow
            Start-Sleep -Milliseconds 1500
        }
    }
    throw "uiautomator dump 连续 3 次失败。常见原因是上一个 dump 的 UiAutomationService 没释放，等几秒再试。"
}

function Find-Node {
    param([string]$Xml, [string]$Text, [switch]$Last)
    $pat = '<node[^>]*text="' + [regex]::Escape($Text) + '"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"'
    $ms = [regex]::Matches($Xml, $pat)
    if ($ms.Count -eq 0) { return $null }
    $m = if ($Last) { $ms[$ms.Count - 1] } else { $ms[0] }
    return @{
        x1 = [int]$m.Groups[1].Value
        y1 = [int]$m.Groups[2].Value
        x2 = [int]$m.Groups[3].Value
        y2 = [int]$m.Groups[4].Value
        cx = [int](([int]$m.Groups[1].Value + [int]$m.Groups[3].Value) / 2)
        cy = [int](([int]$m.Groups[2].Value + [int]$m.Groups[4].Value) / 2)
    }
}

function Show-Texts {
    param([string]$Xml, [int]$Limit = 40)
    [regex]::Matches($Xml, 'text="([^"]{1,60})"') |
        ForEach-Object { $_.Groups[1].Value } |
        Select-Object -First $Limit |
        ForEach-Object { "  $_" }
}

# ── 动作 ───────────────────────────────────────────────────
switch ($Action.ToLower()) {

    "status" {
        $dev = Get-Device
        if ($dev) {
            Write-Host "设备: $dev" -ForegroundColor Green
            $pkg = & $Adb shell pm list packages $Pkg 2>$null
            Write-Host "App 已安装: $(if ($pkg -match $Pkg) { '是' } else { '否' })"
            $pid_ = & $Adb shell pidof $Pkg 2>$null
            Write-Host "进程: $(if ($pid_) { "运行中 ($pid_)" } else { '未运行' })"
        }
        else {
            Write-Host "没有在线设备。跑 `.	ools\emu.ps1 start` 起模拟器。" -ForegroundColor Yellow
        }
    }

    "start" {
        if (Get-Device) { Write-Host "设备已在线，跳过启动" -ForegroundColor Green; break }
        if (-not (Test-Path $Emu)) { throw "找不到 emulator：$Emu" }
        Write-Host "启动 AVD $Avd …"
        # 不用 Start-Process：它的子进程会跟着 PowerShell 退出。
        # .NET 直接起，进程独立存活。
        $psi = New-Object System.Diagnostics.ProcessStartInfo
        $psi.FileName = $Emu
        $psi.Arguments = "-avd $Avd -netdelay none -netspeed full"
        $psi.UseShellExecute = $false
        $psi.CreateNoWindow = $true
        [System.Diagnostics.Process]::Start($psi) | Out-Null

        Write-Host "等待设备上线（最多 4 分钟）…"
        if (-not (Wait-Device 240)) { throw "模拟器没起来" }
        Write-Host "  设备在线，等系统启动完成…"
        $t0 = Get-Date
        while (((Get-Date) - $t0).TotalSeconds -lt 240) {
            $b = (& $Adb shell getprop sys.boot_completed 2>$null) -join ""
            if ($b.Trim() -eq "1") { break }
            Start-Sleep -Seconds 3
        }
        Write-Host "  完成（$([math]::Round(((Get-Date)-$t0).TotalSeconds,0)) 秒）" -ForegroundColor Green
    }

    "build" {
        if (-not (Get-Device)) { throw "没有设备，先跑 start" }
        Push-Location $Root
        try {
            Write-Host "构建 debug APK…"
            & .\gradlew.bat :app:assembleDebug --console=plain 2>&1 | Select-Object -Last 4 | ForEach-Object { "  $_" }
            $apk = Join-Path $Root "app\build\outputs\apk\debug\app-debug.apk"
            if (-not (Test-Path $apk)) { throw "没生成 APK" }
            Write-Host "安装…"
            & $Adb install -r $apk 2>&1 | Select-Object -Last 1 | ForEach-Object { "  $_" }
        }
        finally { Pop-Location }
    }

    "run" {
        if (-not (Get-Device)) { throw "没有设备" }
        & $Adb shell am force-stop $Pkg 2>$null
        Start-Sleep -Milliseconds 800
        & $Adb shell am start -n $Activity 2>&1 | Select-Object -Last 1 | ForEach-Object { "  $_" }
        Start-Sleep -Seconds 5
    }

    "shot" {
        if (-not (Get-Device)) { throw "没有设备" }
        $name = if ($Arg1) { $Arg1 } else { "shot-$(Get-Date -Format 'HHmmss')" }
        $p = Join-Path $ShotDir "$name.png"
        & $Adb exec-out screencap -p > $p 2>$null
        if (-not (Test-Path $p) -or (Get-Item $p).Length -lt 2000) { throw "截图失败" }
        Write-Host "  $p ($([math]::Round((Get-Item $p).Length / 1KB, 0)) KB)" -ForegroundColor Green
    }

    "texts" {
        $xml = Get-UiXml
        Show-Texts $xml
    }

    "tap" {
        # 按屏幕坐标点：tap 500 1200
        $x = [int]$Arg1; $y = [int]$Arg2
        & $Adb shell input tap $x $y | Out-Null
        Write-Host "  点 ($x, $y)"
    }

    "tap-text" {
        # 按文字点：tap-text "Settings" [-last]
        $label = $Arg1
        $useLast = $Arg2 -eq "-last"
        $xml = Get-UiXml
        $n = Find-Node -Xml $xml -Text $label -Last:$useLast
        if (-not $n) {
            Write-Host "  ✗ 页面上没有 '$label'。当前可见文本：" -ForegroundColor Red
            Show-Texts $xml 25
            exit 1
        }
        Write-Host "  '$label' bounds=[$($n.x1),$($n.y1)][$($n.x2),$($n.y2)] → 点($($n.cx),$($n.cy))"
        & $Adb shell input tap $n.cx $n.cy | Out-Null
    }

    "text" {
        # 输入文字。注意 Compose 的输入框对 `input text` 不敏感，
        # 可能要改用 keyevent 逐位输入（见 type-digits）
        & $Adb shell input text $Arg1 | Out-Null
        Write-Host "  已输入: $Arg1"
    }

    "type-digits" {
        # 逐位数字输入（走 keyevent，Compose 认这个）
        $digits = $Arg1 -replace "[^0-9]", ""
        $codes = @{ '0'=7;'1'=8;'2'=9;'3'=10;'4'=11;'5'=12;'6'=13;'7'=14;'8'=15;'9'=16 }
        $seq = $digits.ToCharArray() | ForEach-Object { $codes[[string]$_] }
        & $Adb shell input keyevent @seq | Out-Null
        Write-Host "  已逐位输入: $digits"
    }

    "clear" {
        # 清空输入框：先移动到最后再连续 DEL
        & $Adb shell input keyevent KEYCODE_MOVE_END | Out-Null
        $dels = 1..20 | ForEach-Object { 67 }
        & $Adb shell input keyevent @dels | Out-Null
        Write-Host "  已清空（DEL × 20）"
    }

    "log" {
        $pat = if ($Arg1) { $Arg1 } else { "FATAL|AndroidRuntime|ANR in $Pkg" }
        & $Adb logcat -d -t 400 2>$null | Select-String -Pattern $pat | Select-Object -Last 30 | ForEach-Object { "  $_" }
    }

    "clear-log" {
        & $Adb logcat -c
        Write-Host "  日志已清空"
    }

    default {
        Write-Host "用法: emu.ps1 <status|start|build|run|shot|texts|tap|tap-text|text|type-digits|clear|log|clear-log> [参数]"
    }
}
