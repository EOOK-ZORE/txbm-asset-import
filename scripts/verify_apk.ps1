#requires -Version 7.0
<#
.SYNOPSIS
    全量条目哈希比对：验证产物相对原始 APK 只改了 AndroidManifest.xml
    和新增了 classes5.dex，其余字节完全未变。

.DESCRIPTION
    逐个计算两个 APK 中每个条目的 SHA256，输出：
      - 新增条目
      - 删除条目
      - 内容变更条目
    并单独断言 resources.arsc / res/ / assets/ / lib/ 是否零变更。

.EXAMPLE
    ./verify_apk.ps1 -BaseApk base.apk -TargetApk tkfm-import.apk
#>
param(
    [Parameter(Mandatory = $true)][string]$BaseApk,
    [Parameter(Mandatory = $true)][string]$TargetApk
)

$ErrorActionPreference = 'Continue'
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
            $bytes = $sha.ComputeHash($s)
            $s.Dispose(); $sha.Dispose()
            $hex = ($bytes | ForEach-Object { $_.ToString('x2') }) -join ''
            $map[$e.FullName] = [PSCustomObject]@{ Hash = $hex; Size = $e.Length }
        }
    } finally { $zip.Dispose() }
    return $map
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

Write-Output ''
Write-Output '=== 关键结论 ==='
if ($base['resources.arsc'] -and $new['resources.arsc']) {
    $arscSame = $base['resources.arsc'].Hash -eq $new['resources.arsc'].Hash
    Write-Output ("resources.arsc 与原版一致: {0}" -f $arscSame)
}
foreach ($prefix in @('res/', 'assets/', 'lib/')) {
    $n = @($changed | Where-Object { $_ -like "$prefix*" }).Count
    Write-Output ("{0} 变更文件数: {1}" -f $prefix, $n)
}
$dexChanged = @($changed | Where-Object { $_ -match '^classes\d*\.dex$' }).Count
Write-Output ("原有 dex 变更数: {0}" -f $dexChanged)
