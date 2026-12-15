#requires -Version 5.1
<#
.SYNOPSIS
    全量条目哈希比对：验证产物相对原始 APK 只改了 AndroidManifest.xml
    和新增了 classes5.dex，其余字节完全未变。

.DESCRIPTION
    逐个计算两个 APK 中每个条目的 SHA256，输出：
      - 新增条目
      - 删除条目
      - 内容变更条目
    并严格断言 resources.arsc / res/ / assets/ / lib/ / 原有 dex 零变更，
    且无非预期新增、删除或修改；校验不通过时返回退出码 1。

.EXAMPLE
    ./scripts/verify_apk.ps1 -BaseApk base.apk -TargetApk tkfm-import.apk
#>
param(
    [Parameter(Mandatory = $true)][string]$BaseApk,
    [Parameter(Mandatory = $true)][string]$TargetApk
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

$arscSame = $false
if ($base['resources.arsc'] -and $new['resources.arsc']) {
    $arscSame = $base['resources.arsc'].Hash -eq $new['resources.arsc'].Hash
}
$resChanged    = @($changed | Where-Object { $_ -like 'res/*' }).Count
$assetsChanged = @($changed | Where-Object { $_ -like 'assets/*' }).Count
$libChanged    = @($changed | Where-Object { $_ -like 'lib/*' }).Count
$dexChanged    = @($changed | Where-Object { $_ -match '^classes\d*\.dex$' }).Count

$unexpectedAdded   = @($added   | Where-Object { $_ -ne 'classes5.dex' -and -not (Test-IsSignatureEntry $_) })
$unexpectedRemoved = @($removed | Where-Object { -not (Test-IsSignatureEntry $_) })
$unexpectedChanged = @($changed | Where-Object { $_ -ne 'AndroidManifest.xml' -and -not (Test-IsSignatureEntry $_) })
$hasClasses5       = $new.ContainsKey('classes5.dex')
$manifestChanged   = $changed -contains 'AndroidManifest.xml'

Write-Output ''
Write-Output '=== 关键结论 ==='
Write-Output ("resources.arsc 与原版一致 : {0}" -f $arscSame)
Write-Output ("res/ 变更文件数           : {0}" -f $resChanged)
Write-Output ("assets/ 变更文件数        : {0}" -f $assetsChanged)
Write-Output ("lib/ 变更文件数           : {0}" -f $libChanged)
Write-Output ("原有 dex 变更数           : {0}" -f $dexChanged)
Write-Output ("包含 classes5.dex         : {0}" -f $hasClasses5)
Write-Output ("AndroidManifest.xml 已更新: {0}" -f $manifestChanged)

$passed = $arscSame -and $hasClasses5 -and $manifestChanged `
    -and ($resChanged -eq 0) -and ($assetsChanged -eq 0) -and ($libChanged -eq 0) -and ($dexChanged -eq 0) `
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
Write-Output '>>> 校验通过：除 AndroidManifest.xml、classes5.dex 与签名外，其余条目字节级零改动。'
exit 0
