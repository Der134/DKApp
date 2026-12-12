param(
    [string]$Serial = "3B1647011PA00000",
    [string]$SourceDir = "",
    [switch]$DownloadMissingP7Gguf = $true,
    [switch]$DownloadP7GgufOnly = $false
)

$ErrorActionPreference = "Stop"

$RemoteModelsRoot = "/sdcard/Android/data/com.dkapp/files/models"
$LegacyBackupRoot = "/sdcard/Android/data/com.dkapp/files/models_legacy_backup/mt_hymt3_1.8b"
$P7GgufUrl = "https://huggingface.co/ggml-org/embeddinggemma-2-GGUF/resolve/main/embeddinggemma-2-Q8_0.gguf"
$P7GgufBytes = 309855456L
$P7GgufSha = "2188ac1deca4b77dffefd603c2776a9d76d9d74ec01841392982ebb840b09135"

$Assets = @(
    @{ Milestone = "P11 ASR 编码器";    Slot = "asr_pianissimo_da_int8"; File = "encoder.int8.onnx";              ExpectedBytes = 880169218L;  ExpectedSha = "a4049f39323e16636d0204ef9c6e5ccb535ad7bebb5d399045d4dfae935ab6b6"; PushIfMismatch = $true },
    @{ Milestone = "P11 ASR 解码器";    Slot = "asr_pianissimo_da_int8"; File = "decoder.int8.onnx";              ExpectedBytes = 11845274L;   ExpectedSha = "0949d1753e9d945a82f67b6a98fec0ff84acb3a641556b1c1e1acb70bf681af6"; PushIfMismatch = $true },
    @{ Milestone = "P11 ASR 联合网络";  Slot = "asr_pianissimo_da_int8"; File = "joiner.int8.onnx";               ExpectedBytes = 6355277L;    ExpectedSha = "c0143316840cee98c5e0a94369580d062057e88d81d46687ad17a05f60336849"; PushIfMismatch = $true },
    @{ Milestone = "P11 ASR 词表";      Slot = "asr_pianissimo_da_int8"; File = "tokens.txt";                     ExpectedBytes = 93939L;      ExpectedSha = "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d"; PushIfMismatch = $true },
    @{ Milestone = "P8 MT 主力档";      Slot = "mt_hymt3_1.8b";          File = "Hy-MT3-1.8B-DKApp-Q8_0.gguf";    ExpectedBytes = 1908529824L; ExpectedSha = "733c30887d6d71105b934626d52a0842b785f81e01b52a319248da1937a9d822"; PushIfMismatch = $true },
    @{ Milestone = "P8 MT 均衡高速档";  Slot = "mt_hymt3_1.8b";          File = "Hy-MT3-1.8B-DKApp-Q4_K_M.gguf";  ExpectedBytes = 1133082048L; ExpectedSha = "f040a4646a2810347625e55d818716c4a3f373fd5d3e0a30b439041a237e1696"; PushIfMismatch = $true },
    @{ Milestone = "P8 MT 超轻极速档";  Slot = "mt_hymt3_1.8b";          File = "Hy-MT3-1.8B-DKApp-IQ4_XS.gguf";  ExpectedBytes = 1033860544L; ExpectedSha = "efca89dd1e79419f3a143bdf46050d42bbad788ea9e3372f38b241f8df29499e"; PushIfMismatch = $true },
    @{ Milestone = "P6 词库只读核验";   Slot = "dict_da_en_zh";          File = "dk_lexicon_full.db";             ExpectedBytes = 198836224L;  ExpectedSha = "dcd742e1115dbbaa1c065384a9539202941ec479fa95e0e5f0a368de396f2c3c"; PushIfMismatch = $false },
    @{ Milestone = "P7 向量索引";       Slot = "dict_da_en_zh";          File = "dk_lexicon_da_256d.emb";         ExpectedBytes = 6651648L;    ExpectedSha = "63234eed346e8ce8d50d97daba43da94edd32691ac981c77c5ba4882a72aa611"; PushIfMismatch = $true },
    @{ Milestone = "P7 语义向量模型";   Slot = "embed_gemma2_270m";      File = "embeddinggemma-2-Q8_0.gguf";     ExpectedBytes = 309855456L;  ExpectedSha = "2188ac1deca4b77dffefd603c2776a9d76d9d74ec01841392982ebb840b09135"; PushIfMismatch = $true }
)

function Get-SearchRoots() {
    $repoRoot = Split-Path -Parent $PSScriptRoot
    $candidates = New-Object System.Collections.Generic.List[string]
    if (-not [string]::IsNullOrWhiteSpace($SourceDir) -and (Test-Path $SourceDir)) {
        $candidates.Add($SourceDir)
    }
    $defaultRoots = @(
        (Join-Path $repoRoot "dkapp_p11_asr_pianissimo_large"),
        (Join-Path $repoRoot "dkapp_p7_embeddings"),
        (Join-Path $repoRoot "models_staging"),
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
    $existing = Find-LocalAsset "embeddinggemma-2-Q8_0.gguf" $P7GgufBytes $P7GgufSha
    if ($null -ne $existing) {
        Write-Host "[P7 GGUF] Verified local source: $existing"
        return $existing
    }
    if (-not $DownloadMissingP7Gguf) {
        return $null
    }

    $repoRoot = Split-Path -Parent $PSScriptRoot
    $dstDir = Join-Path $repoRoot "models_staging\embed_gemma2_270m"
    New-Item -ItemType Directory -Force -Path $dstDir | Out-Null
    $dstFile = Join-Path $dstDir "embeddinggemma-2-Q8_0.gguf"
    $tmpFile = "$dstFile.tmp"
    if (Test-Path $tmpFile) { Remove-Item -Force $tmpFile }

    Write-Host "[DOWNLOAD] Fetching embeddinggemma-2-Q8_0.gguf (295.50 MiB) from Hugging Face..."
    & curl.exe -L --fail --retry 3 -o "$tmpFile" "$P7GgufUrl"
    if ($LASTEXITCODE -ne 0 -or -not (Test-Path $tmpFile)) {
        if (Test-Path $tmpFile) { Remove-Item -Force $tmpFile }
        throw "Failed to download embeddinggemma-2-Q8_0.gguf from $P7GgufUrl"
    }

    $len = (Get-Item $tmpFile).Length
    $sha = (Get-FileHash -Path $tmpFile -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($len -ne $P7GgufBytes -or $sha -ne $P7GgufSha) {
        Remove-Item -Force $tmpFile
        throw "Downloaded embeddinggemma-2-Q8_0.gguf mismatch: bytes=$len (expected $P7GgufBytes), sha256=$sha (expected $P7GgufSha)"
    }
    Move-Item -Force -Path $tmpFile -Destination $dstFile
    Write-Host "[DOWNLOAD] Verified OK: $dstFile ($len B, $sha)"
    return $dstFile
}

if ($DownloadP7GgufOnly) {
    $gguf = Ensure-LocalP7Gguf
    if ($null -eq $gguf) {
        throw "EmbeddingGemma 2 GGUF is still missing."
    }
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

$results = @()
$verifiedDkappMtFiles = @()

foreach ($a in $Assets) {
    $remotePath = "$RemoteModelsRoot/$($a.Slot)/$($a.File)"
    $stat = Get-RemoteFileStat $remotePath
    $sizeMatch = ($a.ExpectedBytes -le 0L) -or ($stat.Bytes -eq $a.ExpectedBytes)
    $shaMatch = $stat.Sha256 -eq $a.ExpectedSha.ToLowerInvariant()
    $action = "SKIPPED_VERIFIED"

    if (-not ($stat.Exists -and $sizeMatch -and $shaMatch)) {
        if ($a.PushIfMismatch) {
            if ($a.File -eq "embeddinggemma-2-Q8_0.gguf") {
                $localPath = Ensure-LocalP7Gguf
            } else {
                $localPath = Find-LocalAsset $a.File $a.ExpectedBytes $a.ExpectedSha
            }
            if ($null -ne $localPath) {
                & adb -s $Serial shell "mkdir -p '$RemoteModelsRoot/$($a.Slot)'" | Out-Null
                Write-Host "[PUSH] $localPath -> $remotePath"
                & adb -s $Serial push "$localPath" "$remotePath"
                if ($LASTEXITCODE -ne 0) { throw "adb push failed for $($a.File)" }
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

Write-Host "`n=== P11 + P8 + P7 + P6 DEVICE ASSET AUDIT ==="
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
