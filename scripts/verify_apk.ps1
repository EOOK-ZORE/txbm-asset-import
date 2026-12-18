#requires -Version 5.1
<#
.SYNOPSIS
    全量条目哈希比对：验证改造产物相对原始 APK 仅改动了允许的极少条目，其余字节完全未变。

.DESCRIPTION
    支持两种校验模式（默认 auto 自动识别）：
      - inline  （原版界面直嵌模式，默认 import 产物）：
          仅允许变更 classes4.dex、新增 classes5.dex 及重签 META-INF/*，
          断言 AndroidManifest.xml / resources.arsc / res/ / assets/ / lib/ / classes.dex~classes3.dex 全部零变更。
      - manifest（probe 探针模式）：
          仅允许变更 AndroidManifest.xml、新增 classes5.dex 及重签 META-INF/*，
          断言 resources.arsc / res/ / assets/ / lib/ / 原有全部 dex 零变更。

    校验不通过时返回退出码 1。

.EXAMPLE
    ./scripts/verify_apk.ps1 -BaseApk base.apk -TargetApk tkfm-import.apk
#>
param(
    [Parameter(Mandatory = $true)][string]$BaseApk,
    [Parameter(Mandatory = $true)][string]$TargetApk,
    [ValidateSet('auto', 'inline', 'manifest')]
    [string]$Mode = 'auto'
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression.FileSystem

foreach ($f in @($BaseApk, $TargetApk)) {
    if (-not (Test-Path $f)) { throw "找不到文件: $f" }
}

function Get-AllEntries {
    param([string]$ApkPath)
    $map = @{}
    $zip = [System.IO.Compression.ZipFile]::OpenRead($ApkPath)
    try {
        foreach ($e in $zip.Entries) {
            if ($e.FullName.EndsWith('/')) { continue }
            $s = $e.Open()
            $sha = [System.Security.Cryptography.SHA256]::Create()
            try {
                $bytes = $sha.ComputeHash($s)
            } finally {
                $s.Dispose()
                $sha.Dispose()
            }
            $hex = ($bytes | ForEach-Object { $_.ToString('x2') }) -join ''
            $map[$e.FullName] = [PSCustomObject]@{ Hash = $hex; Size = $e.Length }
        }
    } finally { $zip.Dispose() }
    return $map
}

function Test-IsSignatureEntry {
    param([string]$Name)
    return ($Name -match '^META-INF/[^/]+\.(SF|RSA|DSA|EC)$') -or ($Name -eq 'META-INF/MANIFEST.MF')
}

Write-Output '计算原版条目哈希...'
$base = Get-AllEntries $BaseApk
Write-Output ("  {0} 个条目" -f $base.Count)

Write-Output '计算产物条目哈希...'
$new = Get-AllEntries $TargetApk
Write-Output ("  {0} 个条目" -f $new.Count)

$added = @(); $removed = @(); $changed = @()
foreach ($k in $new.Keys) {
    if (-not $base.ContainsKey($k)) { $added += $k }
    elseif ($base[$k].Hash -ne $new[$k].Hash) { $changed += $k }
}
foreach ($k in $base.Keys) {
    if (-not $new.ContainsKey($k)) { $removed += $k }
}

$added   = $added   | Sort-Object
$removed = $removed | Sort-Object
$changed = $changed | Sort-Object

Write-Output ''
Write-Output '=== 新增条目 ==='
if ($added.Count -eq 0) { Write-Output '  (无)' }
else { $added | ForEach-Object { Write-Output ("  + {0}  ({1} bytes)" -f $_, $new[$_].Size) } }

Write-Output ''
Write-Output '=== 删除条目 ==='
if ($removed.Count -eq 0) { Write-Output '  (无)' }
else { $removed | ForEach-Object { Write-Output ("  - {0}" -f $_) } }

Write-Output ''
Write-Output '=== 内容变更条目 ==='
if ($changed.Count -eq 0) { Write-Output '  (无)' }
else { $changed | ForEach-Object { Write-Output ("  * {0}  {1} -> {2}" -f $_, $base[$_].Hash.Substring(0,12), $new[$_].Hash.Substring(0,12)) } }

$arscSame = $base['resources.arsc'] -and $new['resources.arsc'] -and ($base['resources.arsc'].Hash -eq $new['resources.arsc'].Hash)
$manifestSame = $base['AndroidManifest.xml'] -and $new['AndroidManifest.xml'] -and ($base['AndroidManifest.xml'].Hash -eq $new['AndroidManifest.xml'].Hash)
$resChanged     = @($changed | Where-Object { $_ -like 'res/*' }).Count
$assetsChanged  = @($changed | Where-Object { $_ -like 'assets/*' }).Count
$libChanged     = @($changed | Where-Object { $_ -like 'lib/*' }).Count
$coreDexChanged = @($changed | Where-Object { $_ -in @('classes.dex', 'classes2.dex', 'classes3.dex') }).Count
$dex4Changed    = $changed -contains 'classes4.dex'
$hasClasses5    = $new.ContainsKey('classes5.dex')

$resolvedMode = $Mode
if ($resolvedMode -eq 'auto') {
    if ($dex4Changed -and $manifestSame) { $resolvedMode = 'inline' }
    elseif (-not $manifestSame -and -not $dex4Changed) { $resolvedMode = 'manifest' }
    else { $resolvedMode = 'inline' }
}

$allowedChange = if ($resolvedMode -eq 'inline') { 'classes4.dex' } else { 'AndroidManifest.xml' }
$unexpectedAdded   = @($added   | Where-Object { $_ -ne 'classes5.dex' -and -not (Test-IsSignatureEntry $_) })
$unexpectedRemoved = @($removed | Where-Object { -not (Test-IsSignatureEntry $_) })
$unexpectedChanged = @($changed | Where-Object { $_ -ne $allowedChange -and -not (Test-IsSignatureEntry $_) })

Write-Output ''
Write-Output ("=== 关键结论 (模式: {0}) ===" -f $resolvedMode)
Write-Output ("resources.arsc 与原版一致     : {0}" -f $arscSame)
Write-Output ("AndroidManifest.xml 与原版一致: {0}" -f $manifestSame)
Write-Output ("res/ 变更文件数               : {0}" -f $resChanged)
Write-Output ("assets/ 变更文件数            : {0}" -f $assetsChanged)
Write-Output ("lib/ 变更文件数               : {0}" -f $libChanged)
Write-Output ("加固壳 dex(1~3) 变更数        : {0}" -f $coreDexChanged)
Write-Output ("classes4.dex 已更新           : {0}" -f $dex4Changed)
Write-Output ("包含 classes5.dex             : {0}" -f $hasClasses5)

$modeCheck = if ($resolvedMode -eq 'inline') {
    $manifestSame -and $dex4Changed
} else {
    (-not $manifestSame) -and (-not $dex4Changed)
}

$passed = $arscSame -and $hasClasses5 -and $modeCheck `
    -and ($resChanged -eq 0) -and ($assetsChanged -eq 0) -and ($libChanged -eq 0) -and ($coreDexChanged -eq 0) `
    -and ($unexpectedAdded.Count -eq 0) -and ($unexpectedRemoved.Count -eq 0) -and ($unexpectedChanged.Count -eq 0)

if (-not $passed) {
    Write-Output ''
    Write-Output '>>> 校验失败：检测到非预期条目变化！'
    if ($unexpectedAdded.Count -gt 0)   { Write-Output ("  非预期新增: " + ($unexpectedAdded -join ', ')) }
    if ($unexpectedRemoved.Count -gt 0) { Write-Output ("  非预期删除: " + ($unexpectedRemoved -join ', ')) }
    if ($unexpectedChanged.Count -gt 0) { Write-Output ("  非预期变更: " + ($unexpectedChanged -join ', ')) }
    exit 1
}

Write-Output ''
if ($resolvedMode -eq 'inline') {
    Write-Output '>>> 校验通过：除 classes4.dex（原版启动页最小钩子）、classes5.dex 与签名外，其余全部条目（含 AndroidManifest.xml 与加固壳）字节级零改动。'
} else {
    Write-Output '>>> 校验通过：除 AndroidManifest.xml、classes5.dex 与签名外，其余条目字节级零改动。'
}
exit 0
