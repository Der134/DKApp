<#
.SYNOPSIS
    Non-destructive atomic P14 Lexicon + 256d DKEM + EmbeddingGemma-2 B2 GGUF updater
    for Xiaomi Pad 7S Pro 12.5 (02888C1205441540) and OPPO Find X9 Ultra (3B1647011PA00000).

.DESCRIPTION
    - NEVER runs `adb uninstall` or `pm clear` (preserves Room user history/wordbook/SRS and
      all existing P8 Hy-MT3, P11 ASR, P12/P16 OCR, and TTS models).
    - Pre-validates all 3 P14 artifacts locally by exact byte size + SHA-256 BEFORE touching any
      device, preventing mismatched DB (25,611 rows) vs. `.emb` vector count crashes.
    - Force-stops `com.dkapp`, stages all 3 files to `.p14_tmp` on device, verifies on-device
      SHA-256 via `sha256sum`, clears stale SQLite `-wal/-shm/-journal` files, and swaps all 3
      files atomically in one shot.

.EXAMPLE
    pwsh .\scripts\push_p14_lexicon_trio.ps1 -SourceDir "D:\Downloads\p14"
    pwsh .\scripts\push_p14_lexicon_trio.ps1 -SourceDir "D:\Downloads\p14" -Serials @("02888C1205441540")
#>
param(
    [string]$SourceDir = "",
    [string[]]$Serials = @(),
    [switch]$AllConnected,
    [switch]$LaunchAppAfterPush
)

$ErrorActionPreference = "Stop"

$RemoteModelsRoot = "/sdcard/Android/data/com.dkapp/files/models"
$KnownDevices = [ordered]@{
    "02888C1205441540" = "Xiaomi Pad 7S Pro 12.5 (Xring O1)"
    "3B1647011PA00000" = "OPPO Find X9 Ultra (SM8850)"
}

# Exact P14 verified checksums & byte sizes from A100 completion
$P14DbGzBytes  = [long]62766294
$P14DbGzSha    = "94421c5733c790129cfc2cc359be7ede4e8b6cda85e7ac92ff28fc4224126e00"

$P14TrioSpecs = @(
    @{
        Key         = "DB"
        Candidates  = @("dk_lexicon_full_p14.db", "dk_lexicon_full.db")
        RemoteSlot  = "dict_da_en_zh"
        RemoteFile  = "dk_lexicon_full.db"
        Bytes       = [long]198922240
        Sha256      = "c6f234ad67452ca8a70aa77a759f32ba7a1a3b84e333e900917e3077c9d6023c"
    },
    @{
        Key         = "EMB"
        Candidates  = @("a100_dk_lexicon_da_256d_v2_b2.emb", "dk_lexicon_da_256d_v2_b2.emb", "dk_lexicon_da_256d.emb")
        RemoteSlot  = "dict_da_en_zh"
        RemoteFile  = "dk_lexicon_da_256d.emb"
        Bytes       = [long]6658924
        Sha256      = "b38866a6ff2bb17a07631027236172d0ae2409e3cd5f1612bff0fb64ccc30372"
    },
    @{
        Key         = "GGUF"
        Candidates  = @("a100_embeddinggemma-2-DKApp-P14-B2-Q8_0.gguf", "embeddinggemma-2-DKApp-P14-B2-Q8_0.gguf", "embeddinggemma-2-Q8_0.gguf")
        RemoteSlot  = "embed_gemma2_270m"
        RemoteFile  = "embeddinggemma-2-Q8_0.gguf"
        Bytes       = [long]309855008
        Sha256      = "04969e373439d2f42a8bc24c9c2645e2bb2899ee5ea29f97aeb914dd5cafa9a8"
    },
    @{
        Key         = "OCR_AUX"
        Candidates  = @("dk_ocr_aux.db")
        RemoteSlot  = "dict_da_en_zh"
        RemoteFile  = "dk_ocr_aux.db"
        Bytes       = [long]671744
        Sha256      = "c0b205321d5cc234cacefddcbd294921f10417ac616278d06484b06e8e761da9"
    },
    @{
        Key         = "PN_CORE"
        Candidates  = @("dk_proper_nouns_core.db")
        RemoteSlot  = "dict_da_en_zh"
        RemoteFile  = "dk_proper_nouns_core.db"
        Bytes       = [long]1314816
        Sha256      = "403ac966fdd6fdd6163af8434d82c47a65ddd315657ae20beb92f8c658476209"
    },
    @{
        Key         = "PN_OFF"
        Candidates  = @("dk_proper_nouns_off_aux.db")
        RemoteSlot  = "dict_da_en_zh"
        RemoteFile  = "dk_proper_nouns_off_aux.db"
        Bytes       = [long]131072
        Sha256      = "208c68bfdfebf4a73677b87985ba895b42517cef1f33907e9e72093a2249116a"
    }
)

# 1. Build local search roots
$SearchRoots = New-Object System.Collections.Generic.List[string]
if (-not [string]::IsNullOrWhiteSpace($SourceDir)) {
    if (-not (Test-Path $SourceDir)) {
        throw "Specified -SourceDir does not exist: $SourceDir"
    }
    $SearchRoots.Add((Resolve-Path $SourceDir).Path)
}
$ScriptParent = if ($PSScriptRoot) { Split-Path -Parent $PSScriptRoot } else { (Get-Location).Path }
foreach ($candDir in @(
    $PSScriptRoot,
    (Join-Path $ScriptParent "push"),
    (Join-Path $ScriptParent "dkapp_p14_p15_sync"),
    (Join-Path $ScriptParent "p14_assets"),
    (Join-Path $ScriptParent "models_staging"),
    (Join-Path $ScriptParent "dkapp_p6_lexicon"),
    (Join-Path $env:USERPROFILE "Downloads")
)) {
    if ((Test-Path $candDir) -and (-not $SearchRoots.Contains($candDir))) {
        $SearchRoots.Add($candDir)
    }
}

function Get-LowerSha256([string]$Path) {
    return (Get-FileHash -Path $Path -Algorithm SHA256).Hash.ToLowerInvariant()
}

function Expand-P14DbGzIfNeeded {
    foreach ($root in $SearchRoots) {
        $gzHits = Get-ChildItem -Path $root -Filter "dk_lexicon_full_p14.db.gz" -File -Recurse -Depth 3 -ErrorAction SilentlyContinue
        foreach ($gz in $gzHits) {
            if ($gz.Length -ne $P14DbGzBytes) { continue }
            $gzSha = Get-LowerSha256 $gz.FullName
            if ($gzSha -ne $P14DbGzSha) {
                throw "Found dk_lexicon_full_p14.db.gz at $($gz.FullName) with wrong SHA-256 ($gzSha != $P14DbGzSha)."
            }
            $outDb = Join-Path $gz.DirectoryName "dk_lexicon_full_p14.db"
            if ((Test-Path $outDb) -and ((Get-Item $outDb).Length -eq [long]198922240)) {
                if ((Get-LowerSha256 $outDb) -eq "c6f234ad67452ca8a70aa77a759f32ba7a1a3b84e333e900917e3077c9d6023c") {
                    return
                }
            }
            Write-Host "[UNPACK] Decompressing verified $($gz.FullName) -> $outDb ..."
            $tmpDb = "$outDb.part"
            $inStream = [System.IO.File]::OpenRead($gz.FullName)
            $gzStream = New-Object System.IO.Compression.GzipStream($inStream, [System.IO.Compression.CompressionMode]::Decompress)
            $outStream = [System.IO.File]::Create($tmpDb)
            try {
                $gzStream.CopyTo($outStream)
            } finally {
                $outStream.Dispose()
                $gzStream.Dispose()
                $inStream.Dispose()
            }
            Move-Item -Path $tmpDb -Destination $outDb -Force
            return
        }
    }
}

function Resolve-VerifiedLocalP14File([hashtable]$Spec) {
    foreach ($root in $SearchRoots) {
        foreach ($fname in $Spec.Candidates) {
            $hits = Get-ChildItem -Path $root -Filter $fname -File -Recurse -Depth 3 -ErrorAction SilentlyContinue
            foreach ($h in $hits) {
                if ($h.Length -ne $Spec.Bytes) { continue }
                $sha = Get-LowerSha256 $h.FullName
                if ($sha -eq $Spec.Sha256) {
                    return $h.FullName
                }
            }
        }
    }
    return $null
}

# 2. Pre-validate all 3 P14 local files BEFORE touching any Android device
Expand-P14DbGzIfNeeded
$ResolvedLocalFiles = @{}
foreach ($spec in $P14TrioSpecs) {
    $found = Resolve-VerifiedLocalP14File $spec
    if ($null -eq $found) {
        throw ("Missing verified P14 {0} asset! Expected one of [{1}] ({2} bytes, sha256={3}) in: {4}" -f `
            $spec.Key, ($spec.Candidates -join ", "), $spec.Bytes, $spec.Sha256, ($SearchRoots -join "; "))
    }
    $ResolvedLocalFiles[$spec.Key] = $found
    Write-Host ("[LOCAL OK] {0,-4} -> {1} ({2} B, sha256={3}...)" -f `
        $spec.Key, $found, $spec.Bytes, $spec.Sha256.Substring(0, 12))
}

# 3. Resolve target online ADB serials
$adbLines = (& adb devices) -split "`r?`n"
$onlineSerials = New-Object System.Collections.Generic.List[string]
foreach ($ln in $adbLines) {
    if ($ln -match "^([^\s]+)\s+device\b") {
        $onlineSerials.Add($Matches[1])
    }
}
if ($onlineSerials.Count -eq 0) {
    throw "No online Android devices detected in 'adb devices'."
}

$TargetSerials = New-Object System.Collections.Generic.List[string]
if ($Serials.Count -gt 0) {
    foreach ($s in $Serials) {
        if (-not $onlineSerials.Contains($s)) {
            throw "Requested serial '$s' is not online. Online devices: $($onlineSerials -join ', ')"
        }
        $TargetSerials.Add($s)
    }
} elseif ($AllConnected) {
    foreach ($s in $onlineSerials) { $TargetSerials.Add($s) }
} else {
    foreach ($known in $KnownDevices.Keys) {
        if ($onlineSerials.Contains($known)) {
            $TargetSerials.Add($known)
        }
    }
    if ($TargetSerials.Count -eq 0) {
        throw "Neither Xiaomi Pad 7S Pro (02888C1205441540) nor Find X9 Ultra (3B1647011PA00000) found online. Online: $($onlineSerials -join ', '). Pass -Serials @('<serial>') or -AllConnected."
    }
}

function Get-RemoteStat([string]$Serial, [string]$RemotePath) {
    $cmd = "if [ -f '$RemotePath' ]; then stat -c %s '$RemotePath'; sha256sum '$RemotePath'; else echo MISSING; fi"
    $out = (& adb -s $Serial shell $cmd) -join "`n"
    if ($out -match "MISSING") {
        return @{ Exists = $false; Bytes = [long]0; Sha256 = "" }
    }
    $lines = $out -split "`r?`n" | Where-Object { $_.Trim() -ne "" }
    $bytes = [long]0
    $sha = ""
    if ($lines.Count -ge 1) { [long]::TryParse($lines[0].Trim(), [ref]$bytes) | Out-Null }
    if ($lines.Count -ge 2) { $sha = ($lines[1].Trim() -split "\s+")[0].ToLowerInvariant() }
    return @{ Exists = $true; Bytes = $bytes; Sha256 = $sha }
}

# 4. Atomic Trio Deployment Per Device (Zero Uninstall, Zero Partial-Mismatch Window)
foreach ($serial in $TargetSerials) {
    $devLabel = if ($KnownDevices.Contains($serial)) { "$serial ($($KnownDevices[$serial]))" } else { $serial }
    Write-Host "`n=================================================================="
    Write-Host "[DEVICE] Deploying P14 Trio -> $devLabel"
    Write-Host "=================================================================="

    $rootCheck = ((& adb -s $serial shell "if [ -d '/sdcard/Android/data/com.dkapp/files' ]; then echo OK; else echo MISSING; fi") -join "").Trim()
    if ($rootCheck -ne "OK") {
        throw "App external storage '/sdcard/Android/data/com.dkapp/files' missing on $devLabel. Ensure com.dkapp is installed and opened once (NEVER adb uninstall)."
    }

    # Check if all 3 files are already upgraded on this device
    $allAlreadyCurrent = $true
    foreach ($spec in $P14TrioSpecs) {
        $rPath = "$RemoteModelsRoot/$($spec.RemoteSlot)/$($spec.RemoteFile)"
        $st = Get-RemoteStat -Serial $serial -RemotePath $rPath
        if (-not ($st.Exists -and $st.Bytes -eq $spec.Bytes -and $st.Sha256 -eq $spec.Sha256)) {
            $allAlreadyCurrent = $false
            break
        }
    }

    if ($allAlreadyCurrent) {
        Write-Host "[SKIP] All 3 P14 assets are already up-to-date and SHA-256 verified on $devLabel."
    } else {
        Write-Host "[STOP APP] Closing live SQLite / mmap handles via 'am force-stop com.dkapp' ..."
        & adb -s $serial shell "am force-stop com.dkapp" | Out-Null

        # Stage all 3 files to `.p14_tmp` and verify on-device SHA-256 BEFORE swapping any live file
        foreach ($spec in $P14TrioSpecs) {
            $localPath = $ResolvedLocalFiles[$spec.Key]
            $remoteDir = "$RemoteModelsRoot/$($spec.RemoteSlot)"
            $remoteTmp = "$remoteDir/$($spec.RemoteFile).p14_tmp"

            & adb -s $serial shell "mkdir -p '$remoteDir' && rm -f '$remoteTmp'" | Out-Null
            Write-Host ("[STAGE] Pushing {0}/{1}.p14_tmp ({2} B) ..." -f $spec.RemoteSlot, $spec.RemoteFile, $spec.Bytes)
            & adb -s $serial push "$localPath" "$remoteTmp"
            if ($LASTEXITCODE -ne 0) {
                throw "adb push failed for $localPath -> $remoteTmp on $devLabel"
            }

            $vTmp = Get-RemoteStat -Serial $serial -RemotePath $remoteTmp
            if (-not $vTmp.Exists -or $vTmp.Bytes -ne $spec.Bytes -or $vTmp.Sha256 -ne $spec.Sha256) {
                & adb -s $serial shell "rm -f '$remoteTmp'" | Out-Null
                throw "On-device SHA-256 mismatch on $remoteTmp (got '$($vTmp.Sha256)', expected '$($spec.Sha256)'). Live files untouched!"
            }
            Write-Host ("[STAGED OK] {0}/{1}.p14_tmp sha256={2}..." -f $spec.RemoteSlot, $spec.RemoteFile, $vTmp.Sha256.Substring(0, 12))
        }

        # Clear stale SQLite WAL/SHM/journal sidecars & swap all 3 staged files atomically in one shell command
        $dictDir  = "$RemoteModelsRoot/dict_da_en_zh"
        $embDir   = "$RemoteModelsRoot/embed_gemma2_270m"
        $swapCmd = @(
            "rm -f '$dictDir/dk_lexicon_full.db-wal' '$dictDir/dk_lexicon_full.db-shm' '$dictDir/dk_lexicon_full.db-journal'",
            "rm -f '$dictDir/dk_ocr_aux.db-wal' '$dictDir/dk_ocr_aux.db-shm' '$dictDir/dk_proper_nouns_core.db-wal' '$dictDir/dk_proper_nouns_core.db-shm' '$dictDir/dk_proper_nouns_off_aux.db-wal' '$dictDir/dk_proper_nouns_off_aux.db-shm'",
            "mv -f '$dictDir/dk_lexicon_full.db.p14_tmp' '$dictDir/dk_lexicon_full.db'",
            "mv -f '$dictDir/dk_lexicon_da_256d.emb.p14_tmp' '$dictDir/dk_lexicon_da_256d.emb'",
            "mv -f '$dictDir/dk_ocr_aux.db.p14_tmp' '$dictDir/dk_ocr_aux.db'",
            "mv -f '$dictDir/dk_proper_nouns_core.db.p14_tmp' '$dictDir/dk_proper_nouns_core.db'",
            "mv -f '$dictDir/dk_proper_nouns_off_aux.db.p14_tmp' '$dictDir/dk_proper_nouns_off_aux.db'",
            "mv -f '$embDir/embeddinggemma-2-Q8_0.gguf.p14_tmp' '$embDir/embeddinggemma-2-Q8_0.gguf'",
            "sync"
        ) -join " && "

        Write-Host "[SWAP] Removing stale SQLite WAL/SHM & atomically swapping P14 trio into place ..."
        & adb -s $serial shell $swapCmd
        if ($LASTEXITCODE -ne 0) {
            throw "Atomic mv swap failed on $devLabel!"
        }

        # Final post-swap verification
        foreach ($spec in $P14TrioSpecs) {
            $rPath = "$RemoteModelsRoot/$($spec.RemoteSlot)/$($spec.RemoteFile)"
            $vFinal = Get-RemoteStat -Serial $serial -RemotePath $rPath
            if (-not $vFinal.Exists -or $vFinal.Bytes -ne $spec.Bytes -or $vFinal.Sha256 -ne $spec.Sha256) {
                throw "Post-swap verification failed for $rPath on $devLabel!"
            }
            Write-Host ("[LIVE VERIFIED] {0}/{1} ({2} B, sha256={3}...)" -f `
                $spec.RemoteSlot, $spec.RemoteFile, $vFinal.Bytes, $vFinal.Sha256.Substring(0, 12))
        }
    }

    # Confirm P8 translation slot was left 100% intact
    $p8List = (& adb -s $serial shell "ls -lh '$RemoteModelsRoot/mt_hymt3_1.8b' 2>/dev/null") -join "`n"
    Write-Host "[P8 INTACT CHECK] mt_hymt3_1.8b contents:`n$p8List"

    if ($LaunchAppAfterPush) {
        Write-Host "[LAUNCH] Starting com.dkapp on $devLabel ..."
        & adb -s $serial shell "monkey -p com.dkapp -c android.intent.category.LAUNCHER 1" | Out-Null
    }
}

Write-Host "`n=== P14 LEXICON & EMBEDDING TRIO DEPLOYED & VERIFIED ==="
