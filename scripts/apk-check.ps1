# APK 体检：出包后一条命令核对「版本号 / 关键资源是否真进包 / 体积」。
#   pwsh -File scripts/apk-check.ps1 [-Apk <安装包路径>]
# 退出码 0 = 通过，1 = 有缺项。默认查 E:\DualPane\app\build\outputs\apk\release\app-release.apk。
param(
    [string]$Apk = "E:\DualPane\app\build\outputs\apk\release\app-release.apk"
)
$ErrorHandling = 'Stop'
if (-not (Test-Path $Apk)) { Write-Host "找不到安装包：$Apk"; exit 1 }

# 必备资源（复古内核 + 副屏页）
$must = @(
    'assets/web/rtc.html',
    'assets/webemu/index.html',
    'assets/webemu/ejs-player.html',
    'assets/webemu/ejs/data/compression/extract7z.js',
    'assets/webemu/ejs/data/compression/extractzip.js',
    'assets/webemu/ejs/data/cores/mgba-wasm.data',
    'assets/webemu/ejs/data/cores/snes9x-wasm.data',
    'assets/webemu/ejs/data/cores/fceumm-wasm.data',
    'assets/webemu/ejs/data/localization/zh-CN.json',
    'assets/webemu/ejs/data/localization/en-US.json'
)

Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [IO.Compression.ZipFile]::OpenRead($Apk)
$entries = @{}
foreach ($e in $zip.Entries) { $entries[$e.FullName] = $e.Length }
$zip.Dispose()

$bad = 0
foreach ($m in $must) {
    if ($entries.ContainsKey($m)) {
        Write-Host ("  OK   {0,-62} {1,10:N0} B" -f $m, $entries[$m])
    } else {
        Write-Host ("  缺失 {0}" -f $m)
        $bad++
    }
}

# 版本号（有 aapt2 才查）
$aapt = Get-ChildItem "E:\DevKit\android-sdk\build-tools\*\aapt2.exe" -ErrorAction SilentlyContinue |
    Sort-Object FullName -Descending | Select-Object -First 1
if ($aapt) {
    $line = (& $aapt.FullName dump badging $Apk 2>$null | Select-String "versionCode=" | Select-Object -First 1).Line
    if ($line -match "versionCode='([^']+)' versionName='([^']+)'") {
        Write-Host ("  版本 versionCode={0} versionName={1}" -f $Matches[1], $Matches[2])
    }
}

$size = (Get-Item $Apk).Length
Write-Host ("  体积 {0:N0} B（{1:N1} MB）  时间 {2}" -f $size, ($size / 1MB), (Get-Item $Apk).LastWriteTime)

if ($bad -eq 0) { Write-Host "体检通过：资源齐全"; exit 0 }
Write-Host ("体检失败：缺 {0} 项" -f $bad); exit 1
