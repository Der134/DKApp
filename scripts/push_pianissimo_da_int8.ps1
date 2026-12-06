param(
    [Parameter(Mandatory = $true)]
    [string]$SourcePath,
    [string]$LocalStageDir = "$PSScriptRoot\..\models_staging",
    [string]$AdbDeviceSerial = "",
    [switch]$SkipPush = $false
)

$ErrorActionPreference = "Stop"

if (-not (Test-Path $SourcePath)) {
    throw "未找到输入路径: $SourcePath"
}

$resolvedSrc = (Resolve-Path $SourcePath).Path
$extractTemp = $null
$candidateDir = $resolvedSrc

if ((Get-Item $resolvedSrc) -is [System.IO.FileInfo]) {
    if ($resolvedSrc -notmatch '\.zip$') {
        throw "输入文件必须是 .zip 压缩包或包含四件套的目录: $resolvedSrc"
    }
    $extractTemp = Join-Path $env:TEMP ("dkapp_pianissimo_extract_" + [guid]::NewGuid().ToString("N"))
    New-Item -ItemType Directory -Force -Path $extractTemp | Out-Null
    Write-Host "[1/4] 正在解压 $resolvedSrc ..."
    Expand-Archive -Path $resolvedSrc -DestinationPath $extractTemp -Force

    $foundEncoder = Get-ChildItem -Path $extractTemp -Recurse -Filter "encoder.int8.onnx" | Select-Object -First 1
    if (-not $foundEncoder) {
        throw "压缩包内未找到 encoder.int8.onnx"
    }
    $candidateDir = $foundEncoder.Directory.FullName
}

$required = @("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt")
Write-Host "[2/4] 校验四件套完整性 ($candidateDir) ..."
foreach ($name in $required) {
    $f = Join-Path $candidateDir $name
    if (-not (Test-Path $f)) {
        throw "缺少必需文件: $f"
    }
}

$encSize = (Get-Item (Join-Path $candidateDir "encoder.int8.onnx")).Length
if ($encSize -lt 350MB) {
    throw "encoder.int8.onnx 体积仅 $([math]::Round($encSize / 1MB, 1)) MB (< 350 MB)，怀疑缺少权重分片，已拒绝覆盖！"
}

$dstAsrDir = Join-Path $LocalStageDir "models\asr_pianissimo_da_int8"
New-Item -ItemType Directory -Force -Path $dstAsrDir | Out-Null

# 备份或清理旧冒烟权重并复制真正的 pianissimo-da INT8 四件套
foreach ($name in $required) {
    $srcFile = Join-Path $candidateDir $name
    $dstFile = Join-Path $dstAsrDir $name
    Copy-Item -Path $srcFile -Destination $dstFile -Force
    $sizeMb = [math]::Round((Get-Item $dstFile).Length / 1MB, 2)
    Write-Host ("  OK {0} ({1} MB)" -f $name, $sizeMb)
}

if ($extractTemp -and (Test-Path $extractTemp)) {
    Remove-Item $extractTemp -Recurse -Force -ErrorAction SilentlyContinue
}

# 更新 manifest.json 中的 SHA-256 与大小
$modelsRoot = Join-Path $LocalStageDir "models"
$manifestPath = Join-Path $modelsRoot "manifest.json"
$manifestScript = @"
import hashlib, json, os
root = r'$modelsRoot'
out = {}
for r, _, files in os.walk(root):
    for fn in sorted(files):
        if fn == 'manifest.json': continue
        p = os.path.join(r, fn)
        h = hashlib.sha256()
        with open(p, 'rb') as f:
            while True:
                b = f.read(1048576)
                if not b: break
                h.update(b)
        rel = os.path.relpath(p, root).replace('\\\\', '/')
        out[rel] = {'size': os.path.getsize(p), 'sha256': h.hexdigest()}
with open(r'$manifestPath', 'w', encoding='utf-8') as f:
    json.dump(out, f, indent=2, ensure_ascii=False)
"@
Write-Host "[3/4] 更新本地 manifest.json ..."
python -c $manifestScript

if (-not $SkipPush) {
    $adb = Get-Command adb -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Source
    if (-not $adb -and (Test-Path 'D:\Android\sdk\platform-tools\adb.exe')) {
        $adb = 'D:\Android\sdk\platform-tools\adb.exe'
    }
    if (-not $adb) {
        Write-Warning "未找到 adb.exe，仅完成本地替换: $dstAsrDir"
        return
    }
    $adbArgs = @()
    if ($AdbDeviceSerial) { $adbArgs += @("-s", $AdbDeviceSerial) }
    $state = & $adb @adbArgs get-state 2>$null
    if ($LASTEXITCODE -ne 0) {
        Write-Warning "未检测到在线 ADB 设备，已更新本地目录: $dstAsrDir"
        return
    }

    $remoteAsr = "/sdcard/Android/data/com.dkapp/files/models/asr_pianissimo_da_int8"
    Write-Host "[4/4] 正在热替换推送至 OPPO Find X9 Ultra ($remoteAsr) ..."
    & $adb @adbArgs shell "mkdir -p $remoteAsr && rm -f $remoteAsr/*.onnx $remoteAsr/tokens.txt"
    foreach ($name in $required) {
        & $adb @adbArgs push (Join-Path $dstAsrDir $name) "$remoteAsr/$name"
    }
    & $adb @adbArgs push $manifestPath "/sdcard/Android/data/com.dkapp/files/models/manifest.json"
    & $adb @adbArgs shell "chmod -R 777 /sdcard/Android/data/com.dkapp/files/models"
    & $adb @adbArgs shell "am force-stop com.dkapp"
    Write-Host "`n完成！真·丹麦语 KlangAI/pianissimo-da INT8 四件套已热替换到手机。"
    Write-Host "现在可以直接点开手机桌面 DKApp 验证真实丹麦语识别准确率（如 æ/ø/å 与 halv 4 / ønsbruen）！"
}
