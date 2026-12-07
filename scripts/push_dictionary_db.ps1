param(
    [string]$Serial = "3B1647011PA00000",
    [string]$LocalDbPath = "$PSScriptRoot\..\dkapp_p6_lexicon\dk_lexicon_full.db"
)

$ErrorActionPreference = "Stop"
if (-not (Test-Path $LocalDbPath)) {
    throw "Local dictionary database not found: $LocalDbPath"
}

$RemoteDir = "/sdcard/Android/data/com.dkapp/files/models/dict_da_en_zh"
$RemoteDb = "$RemoteDir/dk_lexicon_full.db"

$connected = adb devices | Select-String -Pattern "^$Serial\s+device"
if (-not $connected) {
    throw "Target device $Serial is NOT connected via adb. Refusing to push to other devices."
}

$localFile = Get-Item $LocalDbPath
$localSha = (Get-FileHash -Algorithm SHA256 -Path $LocalDbPath).Hash.ToLower()
Write-Host "[1/3] Local DB: $($localFile.FullName) ($('{0:N2}' -f ($localFile.Length / 1MB)) MB) SHA-256=$localSha"

Write-Host "[2/3] Pushing dk_lexicon_full.db to $Serial -> $RemoteDb ..."
adb -s $Serial shell "mkdir -p $RemoteDir"
adb -s $Serial push $LocalDbPath $RemoteDb

Write-Host "[3/3] Verifying remote size & SHA-256..."
$remoteStat = adb -s $Serial shell "stat -c '%s' $RemoteDb"
$remoteShaLine = adb -s $Serial shell "sha256sum $RemoteDb"
$remoteSha = ($remoteShaLine -split "\s+")[0].Trim().ToLower()
Write-Host "  Remote bytes = $remoteStat | expected = $($localFile.Length)"
Write-Host "  Remote sha256 = $remoteSha"

if ([long]$remoteStat.Trim() -ne $localFile.Length -or $remoteSha -ne $localSha) {
    throw "Verification mismatch after push!"
}
Write-Host "[OK] Offline dictionary DB pushed and SHA-256 verified on $Serial."
