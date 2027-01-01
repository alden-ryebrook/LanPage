param(
    [Parameter(Mandatory = $true)][string]$Jar,
    [Parameter(Mandatory = $true)][string]$OutDir,
    [string]$Jdk = 'C:\Program Files\Java\jdk-21.0.10',
    [string]$PackageSrc = (Join-Path $PSScriptRoot '网站'),
    [switch]$SkipJlink
)
# 轻页 LanPage 0.0.1 Windows 免安装包构建脚本
# 把 lanpage.jar 打成自带运行时的 Windows 桌面程序（app-image）：
#   OutDir\LanPage.exe + app\lanpage.jar + runtime\ + 网站\示例网站 + 使用说明.txt
$ErrorActionPreference = 'Stop'
$bin = Join-Path $Jdk 'bin'
$jdeps = Join-Path $bin 'jdeps.exe'
$jlink = Join-Path $bin 'jlink.exe'
$Jpackage = Join-Path $bin 'jpackage.exe'
foreach ($t in @($jdeps, $jlink, $Jpackage)) { if (-not (Test-Path $t)) { throw "找不到 $t" } }
if (-not (Test-Path $Jar)) { throw "找不到 jar：$Jar" }

$work = Join-Path $env:TEMP ("lanpage-build-" + [guid]::NewGuid().ToString('N').Substring(0, 8))
New-Item -ItemType Directory -Path $work | Out-Null
Write-Host "==> 工作目录 $work"

Write-Host '==> jdeps 分析所需模块'
$mods = (& $jdeps --multi-release 21 --ignore-missing-deps --print-module-deps $Jar 2>$null | Select-Object -Last 1).Trim()
Write-Host "    jdeps => $mods"
$need = @($mods -split ',' | Where-Object { $_ }) + @('java.logging', 'java.naming', 'jdk.httpserver', 'jdk.crypto.ec', 'jdk.unsupported')
$available = & (Join-Path $bin 'java.exe') --list-modules 2>$null
$final = @()
foreach ($m in ($need | Select-Object -Unique)) {
    if ($available -contains $m) { $final += $m } else { Write-Host "    (模块 $m 在此 JDK 中不存在，跳过)" }
}
$modList = $final -join ','
Write-Host "    jlink 模块 => $modList"

$runtime = Join-Path $work 'runtime'
if (-not $SkipJlink -or -not (Test-Path $runtime)) {
    Write-Host '==> jlink 生成精简运行时'
    & $jlink --module-path (Join-Path $Jdk 'jmods') --add-modules $modList --output $runtime --strip-debug --no-header-files --no-man-pages --compress zip-6 2>$null
    if ($LASTEXITCODE -ne 0) {
        Write-Host '    zip-6 压缩不支持，改用 --compress=2'
        if (Test-Path $runtime) { Remove-Item -Recurse -Force $runtime }
        & $jlink --module-path (Join-Path $Jdk 'jmods') --add-modules $modList --output $runtime --strip-debug --no-header-files --no-man-pages --compress 2
        if ($LASTEXITCODE -ne 0) { throw 'jlink 失败' }
    }
}

$inputDir = Join-Path $work 'input'
New-Item -ItemType Directory -Path $inputDir | Out-Null
Copy-Item $Jar (Join-Path $inputDir 'lanpage.jar') -Force

$stage = Join-Path $work 'stage'
Write-Host '==> jpackage 生成 app-image'
& $Jpackage --type app-image --name LanPage --input $inputDir --main-jar 'lanpage.jar' --main-class 'com.lanpage.win.MainKt' --runtime-image $runtime --java-options '-Dfile.encoding=UTF-8' --win-console --dest $stage
if ($LASTEXITCODE -ne 0) { throw 'jpackage 失败' }
$appImage = Join-Path $stage 'LanPage'
if (-not (Test-Path (Join-Path $appImage 'LanPage.exe'))) { throw 'jpackage 未生成 LanPage.exe' }

if (Test-Path $OutDir) { Remove-Item -Recurse -Force $OutDir }
New-Item -ItemType Directory -Path $OutDir | Out-Null
Copy-Item (Join-Path $appImage '*') $OutDir -Recurse -Force
# 示例网站（「网站」文件夹是站点来源）
$siteTarget = Join-Path $OutDir '网站'
if (Test-Path $PackageSrc) { Copy-Item $PackageSrc $siteTarget -Recurse -Force }
else { New-Item -ItemType Directory -Path $siteTarget | Out-Null }

Write-Host "==> 完成：$OutDir"
Get-ChildItem $OutDir | Select-Object Name, Length | Format-Table -AutoSize | Out-String | Write-Host
$total = (Get-ChildItem $OutDir -Recurse -File | Measure-Object -Property Length -Sum).Sum
Write-Host ("    总大小 {0:N1} MB（{1} 个文件）" -f ($total / 1MB), (Get-ChildItem $OutDir -Recurse -File).Count)