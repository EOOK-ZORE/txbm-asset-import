#requires -Version 7.0
<#
.SYNOPSIS
    在原始 APK 上做最小改动：替换 AndroidManifest.xml，并追加 classes5.dex。

.DESCRIPTION
    与直接 `apktool b` 全量回编译不同，本脚本只从 apktool 产物中取出编译好的
    二进制 AndroidManifest.xml，其余条目全部沿用原始 APK 的字节，从而保证
    resources.arsc / res/ / assets/ / lib/ / 原有 dex 一个字节都不变。

    完成后还需自行执行 zipalign 与 apksigner。

.EXAMPLE
    ./build_manifest_patch.ps1 -Variant import -Root F:\build
#>
param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('import', 'probe')]
    [string]$Variant,

    # 构建根目录，内部按约定寻找 base.apk / step1_<Variant>.apk / dex_<Variant>/classes.dex
    [string]$Root = '.',

    [string]$BaseApk,
    [string]$Step1Apk,
    [string]$DexFile,
    [string]$OutApk
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression.FileSystem

if (-not $BaseApk)  { $BaseApk  = Join-Path $Root 'base.apk' }
if (-not $Step1Apk) { $Step1Apk = Join-Path $Root "step1_$Variant.apk" }
if (-not $DexFile)  { $DexFile  = Join-Path $Root "dex_$Variant\classes.dex" }
if (-not $OutApk)   { $OutApk   = Join-Path $Root "b_$Variant.apk" }

foreach ($f in @($BaseApk, $Step1Apk, $DexFile)) {
    if (-not (Test-Path $f)) { throw "缺少输入文件: $f" }
}

# 1. 从 apktool 产物中取出编译好的二进制 AndroidManifest.xml
$z = [System.IO.Compression.ZipFile]::OpenRead($Step1Apk)
try {
    $e = $z.Entries | Where-Object { $_.FullName -eq 'AndroidManifest.xml' }
    if (-not $e) { throw "step1 中没有 AndroidManifest.xml: $Step1Apk" }
    $ms = New-Object System.IO.MemoryStream
    $s = $e.Open(); $s.CopyTo($ms); $s.Dispose()
    $manifestBytes = $ms.ToArray(); $ms.Dispose()
} finally { $z.Dispose() }

Write-Output ("manifest 长度: {0} 字节" -f $manifestBytes.Length)

# 2. 复制原始 APK，仅替换 manifest
Copy-Item $BaseApk $OutApk -Force
$zip = [System.IO.Compression.ZipFile]::Open($OutApk, [System.IO.Compression.ZipArchiveMode]::Update)
try {
    $old = $zip.Entries | Where-Object { $_.FullName -eq 'AndroidManifest.xml' }
    if (-not $old) { throw "base.apk 中没有 AndroidManifest.xml" }
    $old.Delete()
    $newEntry = $zip.CreateEntry('AndroidManifest.xml', [System.IO.Compression.CompressionLevel]::Optimal)
    $ws = $newEntry.Open()
    $ws.Write($manifestBytes, 0, $manifestBytes.Length)
    $ws.Dispose()
} finally { $zip.Dispose() }
Write-Output 'manifest 已替换'

# 3. 追加 classes5.dex（store 模式，便于后续按页对齐）
$zip = [System.IO.Compression.ZipFile]::Open($OutApk, [System.IO.Compression.ZipArchiveMode]::Update)
try {
    $exists = $zip.Entries | Where-Object { $_.FullName -eq 'classes5.dex' }
    if ($exists) { $exists.Delete() }
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
        $zip, $DexFile, 'classes5.dex',
        [System.IO.Compression.CompressionLevel]::NoCompression) | Out-Null
} finally { $zip.Dispose() }
Write-Output ('classes5.dex 已追加: {0} 字节' -f (Get-Item $DexFile).Length)

Write-Output ('输出: {0}  {1:N1} MB' -f $OutApk, ((Get-Item $OutApk).Length / 1MB))
Write-Output ''
Write-Output '后续步骤：'
Write-Output ('  zipalign -p -f 4 "{0}" "{0}.aligned"' -f $OutApk)
Write-Output ('  apksigner sign --ks <keystore> --out <final>.apk "{0}.aligned"' -f $OutApk)
