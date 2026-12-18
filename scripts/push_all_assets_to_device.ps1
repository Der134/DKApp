param(
    [Parameter(Mandatory = $true)]
    [string]$Serial,
    [string]$SourceDir = "",
    [switch]$Include7bQ8 = $false
)

$ErrorActionPreference = "Stop"

$RemoteModelsRoot = "/sdcard/Android/data/com.dkapp/files/models"
$RepoRoot = Split-Path -Parent $PSScriptRoot

# 1. Verify target device is online
$devicesOut = (& adb devices) -join "`n"
if ($devicesOut -notmatch "(?m)^$([regex]::Escape($Serial))\s+device\b") {
    throw "Target device '$Serial' is not online in 'adb devices'. Refusing to push."
}

# 2. Verify app external files root exists (requires APK installed and launched once for Android 16/17 FUSE UID init)
$rootCheck = (& adb -s $Serial shell "if [ -d '/sdcard/Android/data/com.dkapp/files' ]; then echo OK; else echo MISSING; fi").Trim()
if ($rootCheck -ne "OK") {
    throw "/sdcard/Android/data/com.dkapp/files missing on $Serial. Install and launch the signed APK once first so Android initializes app external storage UID."
}

# 3. Ensure paired P14 baseline lexicon DB exists locally (aligned with A01)
$P14DbExpectedBytes = 198922240L
$P14DbExpectedSha = "c6f234ad67452ca8a70aa77a759f32ba7a1a3b84e333e900917e3077c9d6023c"
$p14Dir = Join-Path $RepoRoot "push"
$p14DbPath = Join-Path $p14Dir "dk_lexicon_full_p14.db"
$p14DbGzPath = Join-Path $p14Dir "dk_lexicon_full_p14.db.gz"
if (-not (Test-Path $p14DbPath) -and (Test-Path $p14DbGzPath)) {
    Write-Host "[P14 DB] Decompressing dk_lexicon_full_p14.db.gz -> dk_lexicon_full_p14.db ..."
    $tmpDb = "$p14DbPath.part"
    $inStream = [System.IO.File]::OpenRead($p14DbGzPath)
    $gzStream = New-Object System.IO.Compression.GzipStream($inStream, [System.IO.Compression.CompressionMode]::Decompress)
    $outStream = [System.IO.File]::Create($tmpDb)
    try {
        $gzStream.CopyTo($outStream)
    } finally {
        $outStream.Dispose()
        $gzStream.Dispose()
        $inStream.Dispose()
    }
    Move-Item -Path $tmpDb -Destination $p14DbPath -Force
}
if (Test-Path $p14DbPath) {
    $dbSha = (Get-FileHash -Path $p14DbPath -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($dbSha -ne $P14DbExpectedSha) {
        throw "Local dk_lexicon_full_p14.db SHA-256 mismatch ($dbSha != $P14DbExpectedSha). Refusing to push mismatched P14 lexicon."
    }
}

# 4. Search roots for local assets
$SearchRoots = New-Object System.Collections.Generic.List[string]
if (-not [string]::IsNullOrWhiteSpace($SourceDir) -and (Test-Path $SourceDir)) {
    $SearchRoots.Add($SourceDir)
}
foreach ($rel in @("models_staging", "push", "dkapp_p6_lexicon", "dkapp_p11_asr_pianissimo_large", "dkapp_p12_ocr", "dkapp_p7_embeddings")) {
    $p = Join-Path $RepoRoot $rel
    if (Test-Path $p) { $SearchRoots.Add($p) }
}

function Find-LocalFile([string]$fileName, [string]$expectedSha, [long]$expectedBytes, [string]$excludeSubstr = "") {
    foreach ($root in $SearchRoots) {
        $hits = Get-ChildItem -Path $root -Filter $fileName -File -Recurse -Depth 4 -ErrorAction SilentlyContinue
        foreach ($h in $hits) {
            if ($excludeSubstr -and $h.FullName -match [regex]::Escape($excludeSubstr)) { continue }
            if ($expectedBytes -gt 0 -and $h.Length -ne $expectedBytes) { continue }
            if ($expectedSha) {
                $sha = (Get-FileHash -Path $h.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
                if ($sha -ne $expectedSha.ToLowerInvariant()) { continue }
            }
            return $h.FullName
        }
    }
    return $null
}

function Get-RemoteFileStat([string]$remotePath) {
    $out = (& adb -s $Serial shell "if [ -f '$remotePath' ]; then stat -c %s '$remotePath'; sha256sum '$remotePath'; else echo MISSING; fi") -join "`n"
    if ($out -match "MISSING") {
        return @{ Exists = $false; Bytes = 0L; Sha256 = "" }
    }
    $lines = $out -split "`r?`n" | Where-Object { $_.Trim() -ne "" }
    $bytes = 0L
    $sha = ""
    if ($lines.Count -ge 1) { [long]::TryParse($lines[0].Trim(), [ref]$bytes) | Out-Null }
    if ($lines.Count -ge 2) { $sha = ($lines[1].Trim() -split "\s+")[0].ToLowerInvariant() }
    return @{ Exists = $true; Bytes = $bytes; Sha256 = $sha }
}

function Push-VerifiedFile([string]$localPath, [string]$remoteSlot, [string]$remoteRelPath) {
    $fileInfo = Get-Item $localPath
    $localBytes = $fileInfo.Length
    $localSha = (Get-FileHash -Path $localPath -Algorithm SHA256).Hash.ToLowerInvariant()
    $remotePath = "$RemoteModelsRoot/$remoteSlot/$remoteRelPath"
    $remoteDir = ($remotePath -replace "/[^/]+$", "")

    $stat = Get-RemoteFileStat $remotePath
    if ($stat.Exists -and $stat.Bytes -eq $localBytes -and $stat.Sha256 -eq $localSha) {
        Write-Host "[SKIP_VERIFIED] $remoteSlot/$remoteRelPath ($localBytes B, sha256=$($localSha.Substring(0,8))...)"
        return
    }

    $remoteTmp = "$remotePath.tmp"
    & adb -s $Serial shell "mkdir -p '$remoteDir' && rm -f '$remoteTmp'" | Out-Null
    Write-Host "[PUSH] $remoteSlot/$remoteRelPath ($localBytes B) ..."
    & adb -s $Serial push "$localPath" "$remoteTmp"
    if ($LASTEXITCODE -ne 0) {
        throw "adb push failed for $localPath -> $remoteTmp"
    }

    $verifyTmp = Get-RemoteFileStat $remoteTmp
    if (-not $verifyTmp.Exists -or $verifyTmp.Bytes -ne $localBytes -or $verifyTmp.Sha256 -ne $localSha) {
        & adb -s $Serial shell "rm -f '$remoteTmp'" | Out-Null
        throw "Remote SHA-256 verification failed for $remoteTmp (local=$localSha, remote=$($verifyTmp.Sha256))"
    }
    $walClean = if ($remoteRelPath.EndsWith(".db")) { "rm -f '$remotePath-wal' '$remotePath-shm' '$remotePath-journal' && " } else { "" }
    & adb -s $Serial shell "${walClean}mv -f '$remoteTmp' '$remotePath' && sync" | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw "Atomic mv swap failed for $remotePath"
    }
    Write-Host "[OK]   $remoteSlot/$remoteRelPath verified ($localBytes B, sha256=$($localSha.Substring(0,8))...)"
}

# 5. Core pinned single-file assets across all 10 slots (aligned with A01 & v1.3.1 Q4)
$PinnedAssets = @(
    @{ Slot = "asr_pianissimo_da_int8"; File = "encoder.int8.onnx";              Bytes = 880169218L;  Sha = "a4049f39323e16636d0204ef9c6e5ccb535ad7bebb5d399045d4dfae935ab6b6" },
    @{ Slot = "asr_pianissimo_da_int8"; File = "decoder.int8.onnx";              Bytes = 11845274L;   Sha = "0949d1753e9d945a82f67b6a98fec0ff84acb3a641556b1c1e1acb70bf681af6" },
    @{ Slot = "asr_pianissimo_da_int8"; File = "joiner.int8.onnx";               Bytes = 6355277L;    Sha = "c0143316840cee98c5e0a94369580d062057e88d81d46687ad17a05f60336849" },
    @{ Slot = "asr_pianissimo_da_int8"; File = "tokens.txt";                     Bytes = 93939L;      Sha = "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d" },
    @{ Slot = "mt_hymt3_1.8b";          File = "Hy-MT3-1.8B-DKApp-Q8_0.gguf";    Bytes = 1908529824L; Sha = "733c30887d6d71105b934626d52a0842b785f81e01b52a319248da1937a9d822" },
    @{ Slot = "mt_hymt3_1.8b";          File = "Hy-MT3-1.8B-DKApp-Q4_K_M.gguf";  Bytes = 1133082048L; Sha = "f040a4646a2810347625e55d818716c4a3f373fd5d3e0a30b439041a237e1696" },
    @{ Slot = "mt_hymt3_1.8b";          File = "Hy-MT3-1.8B-DKApp-IQ4_XS.gguf";  Bytes = 1033860544L; Sha = "efca89dd1e79419f3a143bdf46050d42bbad788ea9e3372f38b241f8df29499e" },
    @{ Slot = "mt_hymt3_7b";            File = "Hy-MT3-7B-Q4_K_M.gguf";          Bytes = 5145531232L; Sha = "e08a5098918c6615e1a84fbe714637237bfdc832e17761bdde4bb65878eb17c9" },
    @{ Slot = "dict_da_en_zh";          File = "dk_lexicon_full.db";             SourceFile = "dk_lexicon_full_p14.db"; Bytes = $P14DbExpectedBytes; Sha = $P14DbExpectedSha },
    @{ Slot = "dict_da_en_zh";          File = "dk_lexicon_da_256d.emb";         SourceFile = "a100_dk_lexicon_da_256d_v2_b2.emb"; Bytes = 6658924L;    Sha = "b38866a6ff2bb17a07631027236172d0ae2409e3cd5f1612bff0fb64ccc30372" },
    @{ Slot = "dict_da_en_zh";          File = "dk_ocr_aux.db";                  Bytes = 671744L;     Sha = "c0b205321d5cc234cacefddcbd294921f10417ac616278d06484b06e8e761da9" },
    @{ Slot = "dict_da_en_zh";          File = "dk_proper_nouns_core.db";        Bytes = 1314816L;    Sha = "403ac966fdd6fdd6163af8434d82c47a65ddd315657ae20beb92f8c658476209" },
    @{ Slot = "dict_da_en_zh";          File = "dk_proper_nouns_off_aux.db";     Bytes = 131072L;     Sha = "208c68bfdfebf4a73677b87985ba895b42517cef1f33907e9e72093a2249116a" },
    @{ Slot = "embed_gemma2_270m";      File = "embeddinggemma-2-Q8_0.gguf";     SourceFile = "a100_embeddinggemma-2-DKApp-P14-B2-Q8_0.gguf"; Bytes = 309855008L;  Sha = "04969e373439d2f42a8bc24c9c2645e2bb2899ee5ea29f97aeb914dd5cafa9a8" },
    @{ Slot = "ocr_xiaomi_0.8b";        File = "Xiaomi-OCR-0.Q5_K_M.gguf";       Bytes = 577999104L;  Sha = "941843ae6fd31dc62eff7619eede813e6b3df664a6eb6a25bb8406fc65641e94" },
    @{ Slot = "ocr_xiaomi_0.8b";        File = "Xiaomi-OCR-0.mmproj-q8_0.gguf";  Bytes = 115923904L;  Sha = "5bb1667416f8e8dd7d32cd07fa3b63c055cf66765f1aaca767e907477f3274f0" }
)

foreach ($a in $PinnedAssets) {
    $srcName = if ($a.ContainsKey("SourceFile") -and $a.SourceFile) { $a.SourceFile } else { $a.File }
    $local = Find-LocalFile $srcName $a.Sha $a.Bytes
    if ($null -eq $local -and $srcName -ne $a.File) {
        $local = Find-LocalFile $a.File $a.Sha $a.Bytes
    }
    if ($null -eq $local) {
        throw "Required local asset missing: $($a.Slot)/$($a.File)"
    }
    Push-VerifiedFile $local $a.Slot $a.File
}

# Optional Hy-MT3-7B-Q8_0.gguf (opt-in via -Include7bQ8)
if ($Include7bQ8) {
    $q8_7b = Join-Path $RepoRoot "models_staging\models\mt_hymt3_7b\Hy-MT3-7B-Q8_0.gguf"
    if (Test-Path $q8_7b) {
        Push-VerifiedFile $q8_7b "mt_hymt3_7b" "Hy-MT3-7B-Q8_0.gguf"
    }
}

# 6. Directory-based assets (X-ASR, SenseVoice, CAM++, Piper DA)
$DirSlots = @(
    @{ Slot = "asr_xasr_zh_en_int8"; LocalDir = (Join-Path $RepoRoot "models_staging\models\asr_xasr_zh_en_int8") },
    @{ Slot = "asr_sensevoice_int8"; LocalDir = (Join-Path $RepoRoot "models_staging\models\asr_sensevoice_int8") },
    @{ Slot = "speaker_campp_int8";  LocalDir = (Join-Path $RepoRoot "models_staging\models\speaker_campp_int8") },
    @{ Slot = "tts_piper_da";        LocalDir = (Join-Path $RepoRoot "models_staging\models\tts_piper_da") }
)

foreach ($ds in $DirSlots) {
    $baseDir = $ds.LocalDir
    if (-not (Test-Path $baseDir)) {
        throw "Required directory missing: $baseDir"
    }
    $files = Get-ChildItem -Path $baseDir -File -Recurse
    foreach ($f in $files) {
        if ($f.Name -match "^\.cache" -or $f.FullName -match "\\\.cache\\") { continue }
        $rel = $f.FullName.Substring($baseDir.Length).TrimStart('\', '/').Replace('\', '/')
        Push-VerifiedFile $f.FullName $ds.Slot $rel
    }
}

Write-Host "`n=== ALL 10 SLOTS PUSHED & SHA-256 VERIFIED ON $Serial ==="
& adb -s $Serial shell "ls -lh '$RemoteModelsRoot'"
