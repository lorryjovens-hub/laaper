<#
.SYNOPSIS
    把 Laaper 的 Compose 界面在 JVM 上渲染成 PNG。不需要手机、不需要模拟器。

.DESCRIPTION
    底层是 Paparazzi：它把真实的 Compose 渲染管线（layoutlib）搬到 JVM 上跑，
    所以截出来的图跟真机上看到的是同一套布局代码算出来的，不是设计稿。

    基准图存在 app/src/test/snapshots/images/，会进版本库 ——
    这样"界面被谁改坏了"这件事在 diff 里就能看见。

    两种模式：
      默认          重拍，覆盖基准图（改完 UI 觉得对，就重拍一次）
      -Verify       不覆盖，只对比。跟基准图不一致就红 + 退出码非 0，适合挂 CI

.PARAMETER Verify
    对比模式。不写文件，只判断当前代码渲染出来的图跟基准图是否一致。

.PARAMETER Test
    测试类名过滤，默认 "*ScreenshotTest*"。

    为什么必须带过滤：recordPaparazziDebug 默认会把 app 模块**全部**单元测试
    跑一遍（实测 1400 个、4 分 44 秒），而其中有一批是改品牌名时没同步更新的
    老断言（期望 "Mika"、实际 "Laaper"），它们本来就红。带着它们跑，
    截图任务会因为这些无关失败被连带判 FAILED —— 图其实拍出来了，但退出码是 1。
    加上过滤后：22 秒、干净的 0。

.EXAMPLE
    .\tools\screenshot.ps1
    重拍所有截图。

.EXAMPLE
    .\tools\screenshot.ps1 -Verify
    检查界面有没有被改坏。

.EXAMPLE
    .\tools\screenshot.ps1 -Test "*AuthScreen*"
    只拍登录相关的那几张。
#>
[CmdletBinding()]
param(
    [switch]$Verify,
    [string]$Test = "*ScreenshotTest*"
)

$ErrorActionPreference = "Stop"

$root = Split-Path -Parent $PSScriptRoot
if (-not (Test-Path (Join-Path $root "gradlew.bat"))) {
    throw "找不到 gradlew.bat，这个脚本要放在 Laaper 仓库的 tools/ 下"
}

$snapDir = Join-Path $root "app\src\test\snapshots\images"

# ── Java 版本检查 ─────────────────────────────────────────────
# 顺带记一笔：曾经以为 Paparazzi 2.x 必须 JDK 21，实测 JDK 17 完全能渲染。
# 真正卡住的是 Kotlin 元数据版本，跟 JVM 无关。所以这里只要求 >= 17，
# 不去硬找某个特定 JDK —— 用开发者本来就在用的那个就行。
$javaExe = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME "bin\java.exe" } else { "java" }
try {
    $verLine = & $javaExe -version 2>&1 | Select-Object -First 1
    if ($verLine -match '"(?<maj>\d+)(\.(?<min>\d+))?') {
        $major = [int]$Matches['maj']
        if ($major -lt 17) {
            Write-Warning "当前 Java 是 $major，AGP 8.7 要求 17+。请设置 JAVA_HOME 后重试。"
        }
    }
}
catch {
    Write-Warning "找不到 java（$javaExe）。请设置 JAVA_HOME。"
}

# ── 跑任务 ───────────────────────────────────────────────────
$task = if ($Verify) { ":app:verifyPaparazziDebug" } else { ":app:recordPaparazziDebug" }
$mode = if ($Verify) { "对比" } else { "重拍" }

Write-Host ""
Write-Host "  Laaper 截图 $mode" -ForegroundColor Cyan
Write-Host "  测试过滤: $Test" -ForegroundColor DarkGray
Write-Host ""

Push-Location $root
try {
    $t0 = Get-Date
    & .\gradlew.bat $task --tests $Test --console=plain
    $code = $LASTEXITCODE
    $secs = [math]::Round(((Get-Date) - $t0).TotalSeconds, 0)
}
finally {
    Pop-Location
}

Write-Host ""

if ($code -ne 0) {
    if ($Verify) {
        Write-Host "  ✗ 界面跟基准图对不上（可能是改坏的，也可能是你有意改的）" -ForegroundColor Red
        Write-Host "    看过 diff 确认是想要的改动后，跑一次不带 -Verify 的来更新基准图：" -ForegroundColor DarkGray
        Write-Host "      .\tools\screenshot.ps1" -ForegroundColor DarkGray
        Write-Host "    差异报告通常在 app/build/reports/paparazzi/ 或 test-results 下" -ForegroundColor DarkGray
    }
    else {
        Write-Host "  ✗ 截图失败，往上翻 Gradle 的输出找原因（$secs 秒）" -ForegroundColor Red
    }
    exit $code
}

# ── 产物清单 ─────────────────────────────────────────────────
if (Test-Path $snapDir) {
    $pngs = Get-ChildItem $snapDir -Filter *.png -Recurse | Sort-Object Name
    Write-Host "  ✓ $($pngs.Count) 张图（$secs 秒）" -ForegroundColor Green
    Write-Host ""
    foreach ($p in $pngs) {
        $kb = [math]::Round($p.Length / 1KB, 0)
        Write-Host ("    {0,-8} {1}" -f "$kb KB", $p.Name) -ForegroundColor DarkGray
    }
    Write-Host ""
    Write-Host "  目录: $snapDir" -ForegroundColor DarkGray
}
else {
    Write-Host "  ✓ 完成（$secs 秒），但没找到截图目录：$snapDir" -ForegroundColor Yellow
}
