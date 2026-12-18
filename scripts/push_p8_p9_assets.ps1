param(
    [string]$Serial = "3B1647011PA00000",
    [string]$SourceDir = "",
    [switch]$DownloadMissingP7Gguf = $true,
    [switch]$DownloadP7GgufOnly = $false,
    [switch]$IncludeP12Ocr = $true,
    [switch]$DownloadMissingP12Gguf = $true,
    [switch]$PrepareP12Only = $false,
    [switch]$PruneRedundantMmproj = $false,
    [switch]$Include7bQ8 = $false
)

$ErrorActionPreference = "Stop"

$RemoteModelsRoot = "/sdcard/Android/data/com.dkapp/files/models"
$LegacyBackupRoot = "/sdcard/Android/data/com.dkapp/files/models_legacy_backup/mt_hymt3_1.8b"
$P7GgufUrl = "https://huggingface.co/ggml-org/embeddinggemma-2-GGUF/resolve/main/embeddinggemma-2-Q8_0.gguf"
$P7GgufBytes = 309855008L
$P7GgufSha = "04969e373439d2f42a8bc24c9c2645e2bb2899ee5ea29f97aeb914dd5cafa9a8"

$P12MainFile = "Xiaomi-OCR-0.Q5_K_M.gguf"
$P12MainUrl = "https://huggingface.co/prithivMLmods/Xiaomi-OCR-0-GGUF/resolve/main/Xiaomi-OCR-0.Q5_K_M.gguf"
$P12MainBytes = 577999104L
$P12MainSha = "941843ae6fd31dc62eff7619eede813e6b3df664a6eb6a25bb8406fc65641e94"

$P12MmprojBf16File = "Xiaomi-OCR-0.mmproj-bf16.gguf"
$P12MmprojBf16Url = "https://huggingface.co/prithivMLmods/Xiaomi-OCR-0-GGUF/resolve/main/Xiaomi-OCR-0.mmproj-bf16.gguf"
$P12MmprojBf16Bytes = 207346624L
$P12MmprojBf16Sha = "634d6bc95781ebf4a3f06570a59859fa5082d488db540fd474bc6b4061aec90e"
$P12MmprojQ8File = "Xiaomi-OCR-0.mmproj-q8_0.gguf"
$P12MmprojQ8Bytes = 115923904L
$P12MmprojQ8Sha = "5bb1667416f8e8dd7d32cd07fa3b63c055cf66765f1aaca767e907477f3274f0"

$Assets = @(
    @{ Milestone = "P11 ASR 编码器";    Slot = "asr_pianissimo_da_int8"; File = "encoder.int8.onnx";              ExpectedBytes = 880169218L;  ExpectedSha = "a4049f39323e16636d0204ef9c6e5ccb535ad7bebb5d399045d4dfae935ab6b6"; PushIfMismatch = $true },
    @{ Milestone = "P11 ASR 解码器";    Slot = "asr_pianissimo_da_int8"; File = "decoder.int8.onnx";              ExpectedBytes = 11845274L;   ExpectedSha = "0949d1753e9d945a82f67b6a98fec0ff84acb3a641556b1c1e1acb70bf681af6"; PushIfMismatch = $true },
    @{ Milestone = "P11 ASR 联合网络";  Slot = "asr_pianissimo_da_int8"; File = "joiner.int8.onnx";               ExpectedBytes = 6355277L;    ExpectedSha = "c0143316840cee98c5e0a94369580d062057e88d81d46687ad17a05f60336849"; PushIfMismatch = $true },
    @{ Milestone = "P11 ASR 词表";      Slot = "asr_pianissimo_da_int8"; File = "tokens.txt";                     ExpectedBytes = 93939L;      ExpectedSha = "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d"; PushIfMismatch = $true },
    @{ Milestone = "P8 MT 主力档";      Slot = "mt_hymt3_1.8b";          File = "Hy-MT3-1.8B-DKApp-Q8_0.gguf";    ExpectedBytes = 1908529824L; ExpectedSha = "733c30887d6d71105b934626d52a0842b785f81e01b52a319248da1937a9d822"; PushIfMismatch = $true },
    @{ Milestone = "P8 MT 均衡高速档";  Slot = "mt_hymt3_1.8b";          File = "Hy-MT3-1.8B-DKApp-Q4_K_M.gguf";  ExpectedBytes = 1133082048L; ExpectedSha = "f040a4646a2810347625e55d818716c4a3f373fd5d3e0a30b439041a237e1696"; PushIfMismatch = $true },
    @{ Milestone = "P8 MT 超轻对照档";  Slot = "mt_hymt3_1.8b";          File = "Hy-MT3-1.8B-DKApp-IQ4_XS.gguf";  ExpectedBytes = 1033860544L; ExpectedSha = "efca89dd1e79419f3a143bdf46050d42bbad788ea9e3372f38b241f8df29499e"; PushIfMismatch = $true },
    @{ Milestone = "P14 词库主库";      Slot = "dict_da_en_zh";          File = "dk_lexicon_full.db";             SourceFile = "dk_lexicon_full_p14.db"; ExpectedBytes = 198922240L;  ExpectedSha = "c6f234ad67452ca8a70aa77a759f32ba7a1a3b84e333e900917e3077c9d6023c"; PushIfMismatch = $true; AtomicSwap = $true },
    @{ Milestone = "P14-B2 向量索引";   Slot = "dict_da_en_zh";          File = "dk_lexicon_da_256d.emb";         SourceFile = "a100_dk_lexicon_da_256d_v2_b2.emb"; ExpectedBytes = 6658924L;    ExpectedSha = "b38866a6ff2bb17a07631027236172d0ae2409e3cd5f1612bff0fb64ccc30372"; PushIfMismatch = $true; AtomicSwap = $true },
    @{ Milestone = "P17 OCR 辅助词库";  Slot = "dict_da_en_zh";          File = "dk_ocr_aux.db";                  ExpectedBytes = 671744L;     ExpectedSha = "c0b205321d5cc234cacefddcbd294921f10417ac616278d06484b06e8e761da9"; PushIfMismatch = $true; AtomicSwap = $true },
    @{ Milestone = "M1.1 核心专名库";   Slot = "dict_da_en_zh";          File = "dk_proper_nouns_core.db";        ExpectedBytes = 1314816L;    ExpectedSha = "403ac966fdd6fdd6163af8434d82c47a65ddd315657ae20beb92f8c658476209"; PushIfMismatch = $true; AtomicSwap = $true },
    @{ Milestone = "M1.1 商超专名副库"; Slot = "dict_da_en_zh";          File = "dk_proper_nouns_off_aux.db";     ExpectedBytes = 131072L;     ExpectedSha = "208c68bfdfebf4a73677b87985ba895b42517cef1f33907e9e72093a2249116a"; PushIfMismatch = $true; AtomicSwap = $true },
    @{ Milestone = "P14-B2 向量模型";   Slot = "embed_gemma2_270m";      File = "embeddinggemma-2-Q8_0.gguf";     SourceFile = "a100_embeddinggemma-2-DKApp-P14-B2-Q8_0.gguf"; ExpectedBytes = 309855008L;  ExpectedSha = "04969e373439d2f42a8bc24c9c2645e2bb2899ee5ea29f97aeb914dd5cafa9a8"; PushIfMismatch = $true; AtomicSwap = $true }
)

function Get-SearchRoots() {
    $repoRoot = Split-Path -Parent $PSScriptRoot
    $candidates = New-Object System.Collections.Generic.List[string]
    if (-not [string]::IsNullOrWhiteSpace($SourceDir) -and (Test-Path $SourceDir)) {
        $candidates.Add($SourceDir)
    }
    $defaultRoots = @(
        (Join-Path $repoRoot "dkapp_p11_asr_pianissimo_large"),
        (Join-Path $repoRoot "dkapp_p12_ocr"),
        (Join-Path $repoRoot "dkapp_p7_embeddings"),
        (Join-Path $repoRoot "models_staging"),
        (Join-Path $repoRoot "push"),
        (Join-Path $repoRoot "dkapp_p6_lexicon"),
        (Join-Path $env:USERPROFILE "Downloads\dkapp_p11_asr_pianissimo_large"),
        (Join-Path $env:USERPROFILE "Downloads\asr_pianissimo_da_int8"),
        (Join-Path $env:USERPROFILE "Downloads\dkapp_p7_embeddings"),
        (Join-Path $env:USERPROFILE "Downloads"),
        "G:\My Drive",
        "G:\我的云端硬盘",
        "H:\My Drive",
        "D:\Google Drive"
    )
    foreach ($r in $defaultRoots) {
        if (Test-Path $r) { $candidates.Add($r) }
    }
    return $candidates
}

function Find-LocalAsset([string]$fileName, [long]$expectedBytes, [string]$expectedSha) {
    $candidates = Get-SearchRoots
    foreach ($dir in $candidates) {
        $hits = Get-ChildItem -Path $dir -Filter $fileName -File -Recurse -Depth 3 -ErrorAction SilentlyContinue
        foreach ($h in $hits) {
            if ($expectedBytes -gt 0 -and $h.Length -ne $expectedBytes) { continue }
            $hash = (Get-FileHash -Path $h.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
            if ($expectedSha -and $hash -ne $expectedSha.ToLowerInvariant()) {
                Write-Warning "Skipping local $($h.FullName): SHA-256 mismatch ($hash != $expectedSha)"
                continue
            }
            return $h.FullName
        }
    }
    return $null
}

function Ensure-LocalP7Gguf() {
    foreach ($candName in @(
        "a100_embeddinggemma-2-DKApp-P14-B2-Q8_0.gguf",
        "embeddinggemma-2-DKApp-P14-B2-Q8_0.gguf",
        "embeddinggemma-2-Q8_0.gguf"
    )) {
        $existing = Find-LocalAsset $candName $P7GgufBytes $P7GgufSha
        if ($null -ne $existing) {
            Write-Host "[P14-B2 GGUF] Verified local source: $existing"
            return $existing
        }
    }
    Write-Warning "Missing fine-tuned P14-B2 EmbeddingGemma GGUF (expected $P7GgufBytes B, sha256=$P7GgufSha). Refusing to download mismatched upstream base model; place verified file in push/ or pass -SourceDir."
    return $null
}

if ($DownloadP7GgufOnly) {
    $gguf = Ensure-LocalP7Gguf
    if ($null -eq $gguf) {
        throw "EmbeddingGemma 2 GGUF is still missing."
    }
    exit 0
}

function Ensure-HfFile([string]$fileName, [string]$url, [long]$expectedBytes, [string]$expectedSha, [string]$targetSubdir, [bool]$allowDownload) {
    $existing = Find-LocalAsset $fileName $expectedBytes $expectedSha
    if ($null -ne $existing) {
        Write-Host "[LOCAL] Verified: $existing"
        return $existing
    }
    if (-not $allowDownload) {
        return $null
    }
    $repoRoot = Split-Path -Parent $PSScriptRoot
    $dstDir = Join-Path $repoRoot $targetSubdir
    New-Item -ItemType Directory -Force -Path $dstDir | Out-Null
    $dstFile = Join-Path $dstDir $fileName
    $tmpFile = "$dstFile.tmp"
    if (Test-Path $tmpFile) { Remove-Item -Force $tmpFile }

    Write-Host "[DOWNLOAD] Fetching $fileName from Hugging Face..."
    & curl.exe -L --fail --retry 3 -o "$tmpFile" "$url"
    if ($LASTEXITCODE -ne 0 -or -not (Test-Path $tmpFile)) {
        if (Test-Path $tmpFile) { Remove-Item -Force $tmpFile }
        throw "Failed to download $fileName from $url"
    }
    $len = (Get-Item $tmpFile).Length
    $sha = (Get-FileHash -Path $tmpFile -Algorithm SHA256).Hash.ToLowerInvariant()
    if (($expectedBytes -gt 0L -and $len -ne $expectedBytes) -or ($expectedSha -and $sha -ne $expectedSha.ToLowerInvariant())) {
        Remove-Item -Force $tmpFile
        throw "Downloaded $fileName mismatch: bytes=$len (expected $expectedBytes), sha256=$sha (expected $expectedSha)"
    }
    Move-Item -Force -Path $tmpFile -Destination $dstFile
    Write-Host "[DOWNLOAD] Verified OK: $dstFile ($len B, $sha)"
    return $dstFile
}

function Ensure-LocalP12Assets() {
    $repoRoot = Split-Path -Parent $PSScriptRoot
    $stagingDir = Join-Path $repoRoot "models_staging\ocr_xiaomi_0.8b"
    New-Item -ItemType Directory -Force -Path $stagingDir | Out-Null

    $mainPath = Ensure-HfFile $P12MainFile $P12MainUrl $P12MainBytes $P12MainSha "models_staging\ocr_xiaomi_0.8b" $DownloadMissingP12Gguf
    if ($null -eq $mainPath) {
        throw "Missing P12 main model $P12MainFile"
    }
    $bf16Path = Ensure-HfFile $P12MmprojBf16File $P12MmprojBf16Url $P12MmprojBf16Bytes $P12MmprojBf16Sha "models_staging\ocr_xiaomi_0.8b" $DownloadMissingP12Gguf
    if ($null -eq $bf16Path) {
        throw "Missing P12 mmproj-bf16 $P12MmprojBf16File"
    }

    $q8Out = Join-Path $stagingDir $P12MmprojQ8File
    $manifestOut = Join-Path $stagingDir "mmproj_q8_0_manifest.json"
    $selectedMmproj = Find-LocalAsset $P12MmprojQ8File $P12MmprojQ8Bytes $P12MmprojQ8Sha
    $selectedFile = $P12MmprojQ8File

    if ($null -eq $selectedMmproj) {
        $quantScript = Join-Path $PSScriptRoot "quantize_p12_mmproj.py"
        if (Test-Path $quantScript) {
            try {
                $jsonLine = & python "$quantScript" --input "$bf16Path" --output "$q8Out" --mode q8_0 --min-cos 0.9995 --manifest-json "$manifestOut"
                if ($LASTEXITCODE -eq 0 -and (Test-Path $q8Out)) {
                    $q8ShaActual = (Get-FileHash -Path $q8Out -Algorithm SHA256).Hash.ToLowerInvariant()
                    $q8LenActual = (Get-Item $q8Out).Length
                    if ($q8LenActual -ne $P12MmprojQ8Bytes -or $q8ShaActual -ne $P12MmprojQ8Sha) {
                        throw "Quantized mmproj-q8_0 SHA mismatch ($q8LenActual B, $q8ShaActual)"
                    }
                    Write-Host "[P12 QUANT] mmproj Q8_0 ready: $jsonLine"
                    $selectedMmproj = $q8Out
                    $selectedFile = $P12MmprojQ8File
                } else {
                    throw "quantize_p12_mmproj.py exited with $LASTEXITCODE"
                }
            } catch {
                throw "Failed to prepare pinned mmproj Q8_0 baseline ($P12MmprojQ8Sha): $_"
            }
        } else {
            throw "Missing pinned mmproj Q8_0 baseline ($P12MmprojQ8Bytes B, $P12MmprojQ8Sha) and quantizer script."
        }
    }

    $selBytes = (Get-Item $selectedMmproj).Length
    $selSha = (Get-FileHash -Path $selectedMmproj -Algorithm SHA256).Hash.ToLowerInvariant()
    $mainBytesActual = (Get-Item $mainPath).Length
    $mainShaActual = (Get-FileHash -Path $mainPath -Algorithm SHA256).Hash.ToLowerInvariant()

    return @{
        MainPath = $mainPath
        MainFile = $P12MainFile
        MainBytes = $mainBytesActual
        MainSha = $mainShaActual
        MmprojPath = $selectedMmproj
        MmprojFile = $selectedFile
        MmprojBytes = $selBytes
        MmprojSha = $selSha
    }
}

if ($PrepareP12Only) {
    $p12Info = Ensure-LocalP12Assets
    Write-Host "`n=== P12 HOST PREPARATION SUMMARY ==="
    Write-Host ("  Main  : {0} | {1} B | sha256={2}" -f $p12Info.MainFile, $p12Info.MainBytes, $p12Info.MainSha)
    Write-Host ("  Mmproj: {0} | {1} B | sha256={2}" -f $p12Info.MmprojFile, $p12Info.MmprojBytes, $p12Info.MmprojSha)
    exit 0
}

function Get-RemoteFileStat($remotePath) {
    $out = (& adb -s $Serial shell "if [ -f '$remotePath' ]; then stat -c %s '$remotePath'; sha256sum '$remotePath'; else echo MISSING; fi" 2>$null) -join "`n"
    if ($out -match "MISSING" -or [string]::IsNullOrWhiteSpace($out)) {
        return @{ Exists = $false; Bytes = 0L; Sha256 = "" }
    }
    $lines = $out -split "`r?`n" | Where-Object { $_.Trim() -ne "" }
    if ($lines.Count -lt 2) {
        return @{ Exists = $false; Bytes = 0L; Sha256 = "" }
    }
    $bytes = 0L
    [long]::TryParse($lines[0].Trim(), [ref]$bytes) | Out-Null
    $sha = ($lines[1].Trim() -split "\s+")[0].ToLowerInvariant()
    return @{ Exists = $true; Bytes = $bytes; Sha256 = $sha }
}

$devicesOut = (& adb devices) -join "`n"
if ($devicesOut -notmatch [regex]::Escape($Serial)) {
    throw "Target device $Serial not found in adb devices."
}

$EffectiveAssets = New-Object System.Collections.Generic.List[hashtable]
foreach ($a in $Assets) { $EffectiveAssets.Add($a) }

if ($Include7bQ8) {
    $EffectiveAssets.Add(@{
        Milestone = "7B Q8_0 对照档（显式启用）"
        Slot = "mt_hymt3_7b"
        File = "Hy-MT3-7B-Q8_0.gguf"
        ExpectedBytes = 8725748608L
        ExpectedSha = "f116ef733c802630375183ba5f6c8f92506f2d354ed708f5b2b9efb7cf621849"
        PushIfMismatch = $true
    })
}

$selectedP12MmprojName = $null
if ($IncludeP12Ocr) {
    $p12Info = Ensure-LocalP12Assets
    $selectedP12MmprojName = $p12Info.MmprojFile
    $EffectiveAssets.Add(@{
        Milestone = "P12 视觉 OCR 主模型"
        Slot = "ocr_xiaomi_0.8b"
        File = $p12Info.MainFile
        LocalPathOverride = $p12Info.MainPath
        ExpectedBytes = $p12Info.MainBytes
        ExpectedSha = $p12Info.MainSha
        PushIfMismatch = $true
    })
    $EffectiveAssets.Add(@{
        Milestone = "P12 视觉投影器"
        Slot = "ocr_xiaomi_0.8b"
        File = $p12Info.MmprojFile
        LocalPathOverride = $p12Info.MmprojPath
        ExpectedBytes = $p12Info.MmprojBytes
        ExpectedSha = $p12Info.MmprojSha
        PushIfMismatch = $true
    })
}

$results = @()
$verifiedDkappMtFiles = @()

foreach ($a in $EffectiveAssets) {
    $remotePath = "$RemoteModelsRoot/$($a.Slot)/$($a.File)"
    $stat = Get-RemoteFileStat $remotePath
    $sizeMatch = ($a.ExpectedBytes -le 0L) -or ($stat.Bytes -eq $a.ExpectedBytes)
    $shaMatch = $stat.Sha256 -eq $a.ExpectedSha.ToLowerInvariant()
    $action = "SKIPPED_VERIFIED"

    if (-not ($stat.Exists -and $sizeMatch -and $shaMatch)) {
        if ($a.PushIfMismatch) {
            if ($a.ContainsKey("LocalPathOverride") -and $a.LocalPathOverride) {
                $localPath = $a.LocalPathOverride
            } elseif ($a.File -eq "embeddinggemma-2-Q8_0.gguf") {
                $localPath = Ensure-LocalP7Gguf
            } else {
                $srcName = if ($a.ContainsKey("SourceFile") -and $a.SourceFile) { $a.SourceFile } else { $a.File }
                $localPath = Find-LocalAsset $srcName $a.ExpectedBytes $a.ExpectedSha
                if ($null -eq $localPath -and $srcName -ne $a.File) {
                    $localPath = Find-LocalAsset $a.File $a.ExpectedBytes $a.ExpectedSha
                }
            }
            if ($null -ne $localPath) {
                & adb -s $Serial shell "mkdir -p '$RemoteModelsRoot/$($a.Slot)'" | Out-Null
                if ($a.ContainsKey("AtomicSwap") -and $a.AtomicSwap) {
                    $remoteTmp = "$remotePath.tmp"
                    Write-Host "[PUSH-ATOMIC] $localPath -> $remoteTmp"
                    & adb -s $Serial push "$localPath" "$remoteTmp"
                    if ($LASTEXITCODE -ne 0) { throw "adb push failed for $($a.File)" }
                    $statTmp = Get-RemoteFileStat $remoteTmp
                    if (-not ($statTmp.Exists -and (($a.ExpectedBytes -le 0L) -or ($statTmp.Bytes -eq $a.ExpectedBytes)) -and ($statTmp.Sha256 -eq $a.ExpectedSha.ToLowerInvariant()))) {
                        & adb -s $Serial shell "rm -f '$remoteTmp'" | Out-Null
                        throw "Staged SHA-256 mismatch for $($a.File)"
                    }
                    $walClean = if ($a.File.EndsWith(".db")) { "rm -f '$remotePath-wal' '$remotePath-shm' '$remotePath-journal' && " } else { "" }
                    & adb -s $Serial shell "${walClean}mv -f '$remoteTmp' '$remotePath' && sync" | Out-Null
                    if ($LASTEXITCODE -ne 0) { throw "Atomic swap failed for $($a.File)" }
                } else {
                    Write-Host "[PUSH] $localPath -> $remotePath"
                    & adb -s $Serial push "$localPath" "$remotePath"
                    if ($LASTEXITCODE -ne 0) { throw "adb push failed for $($a.File)" }
                }
                $stat = Get-RemoteFileStat $remotePath
                $shaMatch = $stat.Sha256 -eq $a.ExpectedSha.ToLowerInvariant()
                $sizeMatch = ($a.ExpectedBytes -le 0L) -or ($stat.Bytes -eq $a.ExpectedBytes)
                $action = if ($stat.Exists -and $sizeMatch -and $shaMatch) { "PUSHED_VERIFIED" } else { "PUSHED_HASH_MISMATCH" }
            } else {
                $action = if ($stat.Exists) { "ON_DEVICE_MISMATCH_NO_LOCAL_SRC" } else { "MISSING_ON_DEVICE_AND_LOCAL" }
            }
        } else {
            $action = if ($stat.Exists -and $sizeMatch -and $shaMatch) {
                "SKIPPED_VERIFIED"
            } elseif ($stat.Exists) {
                "ON_DEVICE_EXISTING_PROTECTED"
            } else {
                "MISSING_ON_DEVICE"
            }
        }
    }

    if ($a.Slot -eq "mt_hymt3_1.8b" -and $a.File -like "*DKApp*.gguf" -and $shaMatch -and $sizeMatch) {
        $verifiedDkappMtFiles += $a.File
    }

    $results += [pscustomobject]@{
        Milestone      = $a.Milestone
        Slot           = $a.Slot
        File           = $a.File
        Bytes          = $stat.Bytes
        Status         = $action
        Sha256         = $stat.Sha256
        ExpectedSha    = $a.ExpectedSha
        PushIfMismatch = $a.PushIfMismatch
    }
}

# 防呆规则 ①: 当至少 1 个新版 DKApp 1.8B GGUF 校验落盘后，将同目录下旧的非 DKApp .gguf 移入备份目录，防止混淆或被旧缓存命中
if ($verifiedDkappMtFiles.Count -gt 0) {
    $mtDir = "$RemoteModelsRoot/mt_hymt3_1.8b"
    $legacyRaw = & adb -s $Serial shell "ls $mtDir" 2>$null
    $legacyList = ($legacyRaw -split "`r?`n") | ForEach-Object { $_.Trim() } | Where-Object { $_ -and ($_ -match "\.gguf$") -and ($_ -notmatch "DKApp") }
    if ($legacyList.Count -gt 0) {
        & adb -s $Serial shell "mkdir -p '$LegacyBackupRoot'" | Out-Null
        foreach ($base in $legacyList) {
            Write-Host "[CLEANUP] Moving legacy GGUF out of mt_hymt3_1.8b: $base -> $LegacyBackupRoot/"
            & adb -s $Serial shell "mv '$mtDir/$base' '$LegacyBackupRoot/$base'"
        }
    }
}

# P12 防冗余（仅在显式传入 -PruneRedundantMmproj 时清理，默认保留既有对照/恢复文件）
if ($PruneRedundantMmproj -and $IncludeP12Ocr -and $selectedP12MmprojName) {
    $ocrDir = "$RemoteModelsRoot/ocr_xiaomi_0.8b"
    $ocrRaw = & adb -s $Serial shell "ls $ocrDir" 2>$null
    $oldMmprojs = ($ocrRaw -split "`r?`n") | ForEach-Object { $_.Trim() } | Where-Object { $_ -and ($_ -match "mmproj.*\.gguf$") -and ($_ -ne $selectedP12MmprojName) }
    foreach ($oldM in $oldMmprojs) {
        Write-Host "[CLEANUP] Removing redundant mmproj from ocr_xiaomi_0.8b: $oldM"
        & adb -s $Serial shell "rm -f '$ocrDir/$oldM'" | Out-Null
    }
}

Write-Host "`n=== P12 + P11 + P8 + P7 + P6 DEVICE ASSET AUDIT ==="
$results | Select-Object Milestone, Slot, File, Bytes, Status, @{ Name = "ShaPrefix"; Expression = { if ($_.Sha256.Length -ge 12) { $_.Sha256.Substring(0, 12) } else { $_.Sha256 } } } | Format-Table -AutoSize

Write-Host "`n=== 7B SLOT (mt_hymt3_7b/) ==="
& adb -s $Serial shell "if [ -d '$RemoteModelsRoot/mt_hymt3_7b' ]; then ls -la '$RemoteModelsRoot/mt_hymt3_7b'; else echo 'NOT_PRESENT'; fi"

$failed = $results | Where-Object { $_.PushIfMismatch -and $_.Status -notin @("PUSHED_VERIFIED", "SKIPPED_VERIFIED") }
if ($failed.Count -gt 0) {
    Write-Host "`n=== MISSING OR MISMATCHED CRITICAL ASSETS ===" -ForegroundColor Red
    foreach ($f in $failed) {
        Write-Host ("  - {0}/{1} | bytes={2} | status={3} | expectedSha={4}" -f $f.Slot, $f.File, $f.Bytes, $f.Status, $f.ExpectedSha) -ForegroundColor Red
    }
    throw "Critical P11/P7/P8 asset verification failed ($($failed.Count) items). Aborting to avoid mixed P9/P11 weights!"
}
