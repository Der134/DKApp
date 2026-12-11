param(
    [string]$Serial = "3B1647011PA00000",
    [string]$SourceDir = ""
)

$ErrorActionPreference = "Stop"

$RemoteModelsRoot = "/sdcard/Android/data/com.dkapp/files/models"
$LegacyBackupRoot = "/sdcard/Android/data/com.dkapp/files/models_legacy_backup/mt_hymt3_1.8b"

$Assets = @(
    @{ Milestone = "P9 ASR 编码器";    Slot = "asr_pianissimo_da_int8"; File = "encoder.int8.onnx";                 ExpectedBytes = 880169250;  ExpectedSha = "8a673e944ae8c0f382a665faf258c447063d153c7867d401f0a388e2bc1dc065"; PushIfMismatch = $true },
    @{ Milestone = "P9 ASR 解码器";    Slot = "asr_pianissimo_da_int8"; File = "decoder.int8.onnx";                 ExpectedBytes = 11845274;   ExpectedSha = "96a37c3058565e43cc34d96df36ff69c7667f31b8dbac9318ad00183bb929bad"; PushIfMismatch = $true },
    @{ Milestone = "P9 ASR 联合网络";  Slot = "asr_pianissimo_da_int8"; File = "joiner.int8.onnx";                  ExpectedBytes = 6355277;    ExpectedSha = "eb9bbdff3b4180b0ef4827de774a336ae82857d4b042efa7394272fcea1cfbfc"; PushIfMismatch = $true },
    @{ Milestone = "P9 ASR 词表";      Slot = "asr_pianissimo_da_int8"; File = "tokens.txt";                        ExpectedBytes = 93939;      ExpectedSha = "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d"; PushIfMismatch = $true },
    @{ Milestone = "P8 MT 主力档";     Slot = "mt_hymt3_1.8b";          File = "Hy-MT3-1.8B-DKApp-Q8_0.gguf";       ExpectedBytes = 1908529824; ExpectedSha = "733c30887d6d71105b934626d52a0842b785f81e01b52a319248da1937a9d822"; PushIfMismatch = $true },
    @{ Milestone = "P8 MT 均衡高速档"; Slot = "mt_hymt3_1.8b";          File = "Hy-MT3-1.8B-DKApp-Q4_K_M.gguf";     ExpectedBytes = 1133082048; ExpectedSha = "f040a4646a2810347625e55d818716c4a3f373fd5d3e0a30b439041a237e1696"; PushIfMismatch = $true },
    @{ Milestone = "P8 MT 超轻极速档"; Slot = "mt_hymt3_1.8b";          File = "Hy-MT3-1.8B-DKApp-IQ4_XS.gguf";     ExpectedBytes = 1033860544; ExpectedSha = "efca89dd1e79419f3a143bdf46050d42bbad788ea9e3372f38b241f8df29499e"; PushIfMismatch = $true },
    @{ Milestone = "P6 词库复核";      Slot = "dict_da_en_zh";          File = "dk_lexicon_full.db";                ExpectedBytes = 0;          ExpectedSha = "06003f577bd5b694a07ade5fd32e2b1a53643d68a4854c65545120f57089c0bb"; PushIfMismatch = $false },
    @{ Milestone = "P7 向量索引复核";  Slot = "dict_da_en_zh";          File = "dk_lexicon_da_256d.emb";            ExpectedBytes = 6651648;    ExpectedSha = "63234eed346e8ce8d50d97daba43da94edd32691ac981c77c5ba4882a72aa611"; PushIfMismatch = $true },
    @{ Milestone = "P7 语义模型复核";  Slot = "embed_gemma2_270m";      File = "embeddinggemma-2-Q8_0.gguf";        ExpectedBytes = 309855456;  ExpectedSha = "2188ac1deca4b77dffefd603c2776a9d76d9d74ec01841392982ebb840b09135"; PushIfMismatch = $true }
)

function Get-RemoteFileStat($remotePath) {
    $out = (& adb -s $Serial shell "if [ -f '$remotePath' ]; then stat -c %s '$remotePath'; sha256sum '$remotePath'; else echo MISSING; fi" 2>$null) -join "`n"
    if ($out -match "MISSING" -or [string]::IsNullOrWhiteSpace($out)) {
        return @{ Exists = $false; Bytes = 0; Sha256 = "" }
    }
    $lines = $out -split "`r?`n" | Where-Object { $_.Trim() -ne "" }
    if ($lines.Count -lt 2) {
        return @{ Exists = $false; Bytes = 0; Sha256 = "" }
    }
    $bytes = 0L
    [long]::TryParse($lines[0].Trim(), [ref]$bytes) | Out-Null
    $sha = ($lines[1].Trim() -split "\s+")[0].ToLowerInvariant()
    return @{ Exists = $true; Bytes = $bytes; Sha256 = $sha }
}

function Find-LocalAsset([string]$fileName, [long]$expectedBytes, [string]$expectedSha) {
    $repoRoot = Split-Path -Parent $PSScriptRoot
    $candidates = New-Object System.Collections.Generic.List[string]
    if (-not [string]::IsNullOrWhiteSpace($SourceDir) -and (Test-Path $SourceDir)) {
        $candidates.Add($SourceDir)
    }
    $defaultRoots = @(
        (Join-Path $repoRoot "models_staging"),
        (Join-Path $repoRoot "dkapp_p6_lexicon"),
        (Join-Path $env:USERPROFILE "Downloads"),
        "G:\My Drive",
        "G:\我的云端硬盘",
        "H:\My Drive",
        "D:\Google Drive"
    )
    foreach ($r in $defaultRoots) {
        if (Test-Path $r) { $candidates.Add($r) }
    }

    foreach ($dir in $candidates) {
        $hits = Get-ChildItem -Path $dir -Filter $fileName -File -Recurse -Depth 3 -ErrorAction SilentlyContinue
        foreach ($h in $hits) {
            if ($expectedBytes -gt 0 -and $h.Length -ne $expectedBytes) { continue }
            $hash = (Get-FileHash -Path $h.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
            if ($expectedSha -and $hash -ne $expectedSha.ToLowerInvariant()) {
                Write-Warning "Skipping local $($h.FullName): SHA mismatch ($hash != $expectedSha)"
                continue
            }
            return $h.FullName
        }
    }
    return $null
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
    $sizeMatch = ($a.ExpectedBytes -le 0) -or ($stat.Bytes -eq $a.ExpectedBytes)
    $shaMatch = $stat.Sha256 -eq $a.ExpectedSha.ToLowerInvariant()
    $action = "SKIPPED_VERIFIED"

    if (-not ($stat.Exists -and $sizeMatch -and $shaMatch)) {
        if ($a.PushIfMismatch) {
            $localPath = Find-LocalAsset $a.File $a.ExpectedBytes $a.ExpectedSha
            if ($null -ne $localPath) {
                & adb -s $Serial shell "mkdir -p '$RemoteModelsRoot/$($a.Slot)'" | Out-Null
                Write-Host "[PUSH] $localPath -> $remotePath"
                & adb -s $Serial push "$localPath" "$remotePath"
                if ($LASTEXITCODE -ne 0) { throw "adb push failed for $($a.File)" }
                $stat = Get-RemoteFileStat $remotePath
                $shaMatch = $stat.Sha256 -eq $a.ExpectedSha.ToLowerInvariant()
                $sizeMatch = ($a.ExpectedBytes -le 0) -or ($stat.Bytes -eq $a.ExpectedBytes)
                $action = if ($stat.Exists -and $sizeMatch -and $shaMatch) { "PUSHED_VERIFIED" } else { "PUSHED_HASH_MISMATCH" }
            } else {
                $action = if ($stat.Exists) { "ON_DEVICE_MISMATCH_NO_LOCAL_SRC" } else { "MISSING_ON_DEVICE_AND_LOCAL" }
            }
        } else {
            $action = if ($stat.Exists) { "ON_DEVICE_EXISTING" } else { "MISSING_ON_DEVICE" }
        }
    }

    if ($a.Slot -eq "mt_hymt3_1.8b" -and $a.File -like "*DKApp*.gguf" -and $shaMatch -and $sizeMatch) {
        $verifiedDkappMtFiles += $a.File
    }

    $results += [pscustomobject]@{
        Milestone = $a.Milestone
        Slot      = $a.Slot
        File      = $a.File
        Bytes     = $stat.Bytes
        Sha256    = $stat.Sha256
        Expected  = $a.ExpectedSha
        Status    = $action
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

Write-Host "`n=== TABLE 2 RAW AUDIT ==="
$results | Format-Table -AutoSize

Write-Host "`n=== 7B SLOT (mt_hymt3_7b/) ==="
& adb -s $Serial shell "if [ -d '$RemoteModelsRoot/mt_hymt3_7b' ]; then ls -la '$RemoteModelsRoot/mt_hymt3_7b'; else echo 'NOT_PRESENT'; fi"
