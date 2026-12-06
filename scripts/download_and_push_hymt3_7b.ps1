param(
    [ValidateSet("Q4_K_M", "IQ2", "Q8_0")]
    [string]$Quant = "Q4_K_M",
    [string]$LocalStageDir = "$PSScriptRoot\..\models_staging",
    [string]$AdbDeviceSerial = "",
    [switch]$SkipPush = $false
)

$ErrorActionPreference = "Stop"
New-Item -ItemType Directory -Force -Path $LocalStageDir | Out-Null

$fileName = "Hy-MT3-7B-$Quant.gguf"
$url = "https://huggingface.co/tencent/Hy-MT3-7B-GGUF/resolve/main/$fileName"
$targetDir = Join-Path $LocalStageDir "models\mt_hymt3_7b"
$targetFile = Join-Path $targetDir $fileName
New-Item -ItemType Directory -Force -Path $targetDir | Out-Null

$hfCmd = Get-Command hf -ErrorAction SilentlyContinue
if ($null -ne $hfCmd -and ((-not (Test-Path $targetFile)) -or ((Get-Item $targetFile).Length -lt 100MB))) {
    Write-Host "[hf] 检测到 hf CLI ($($hfCmd.Source))，使用多线程加速下载 $fileName ..."
    & $hfCmd.Source download "tencent/Hy-MT3-7B-GGUF" $fileName --local-dir $targetDir
    if ($LASTEXITCODE -ne 0) {
        Write-Warning "hf download 返回 exit=$LASTEXITCODE，回退至 Python 断点续传..."
    }
}

$pyCode = @'
import hashlib, json, os, sys, urllib.error, urllib.request

stage = sys.argv[1]
url = sys.argv[2]
file_name = sys.argv[3]

models_root = os.path.join(stage, "models")
target_dir = os.path.join(models_root, "mt_hymt3_7b")
os.makedirs(target_dir, exist_ok=True)
dst = os.path.join(target_dir, file_name)

def download(u, out_path):
    if os.path.exists(out_path) and os.path.getsize(out_path) > 100 * 1024 * 1024:
        print(f"[SKIP] {out_path} ({os.path.getsize(out_path)} bytes)")
        return
    tmp = out_path + ".part"
    downloaded = os.path.getsize(tmp) if os.path.exists(tmp) else 0
    headers = {"User-Agent": "DKApp-ModelFetcher"}
    if downloaded > 0:
        headers["Range"] = f"bytes={downloaded}-"
    req = urllib.request.Request(u, headers=headers)
    try:
        resp = urllib.request.urlopen(req, timeout=300)
        mode = "ab" if downloaded > 0 and resp.status == 206 else "wb"
        if mode == "wb":
            downloaded = 0
        total = resp.headers.get("Content-Length")
        total_bytes = (int(total) + downloaded) if total else None
        print(f"[GET] {u} -> {out_path}")
        with resp, open(tmp, mode) as f:
            while True:
                chunk = resp.read(1024 * 1024)
                if not chunk:
                    break
                f.write(chunk)
                downloaded += len(chunk)
                if total_bytes:
                    pct = downloaded * 100.0 / total_bytes
                    print(f"\r    {downloaded // (1024*1024)} / {total_bytes // (1024*1024)} MB ({pct:.1f}%)", end="", flush=True)
        print()
        os.replace(tmp, out_path)
    except urllib.error.HTTPError as e:
        if e.code == 416 and os.path.exists(tmp):
            os.replace(tmp, out_path)
        else:
            raise

def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            b = f.read(1024 * 1024)
            if not b:
                break
            h.update(b)
    return h.hexdigest()

download(url, dst)

manifest_path = os.path.join(models_root, "manifest.json")
manifest = {}
if os.path.exists(manifest_path):
    try:
        with open(manifest_path, "r", encoding="utf-8") as f:
            manifest = json.load(f)
    except Exception:
        manifest = {}

rel = os.path.relpath(dst, models_root).replace("\\", "/")
manifest[rel] = {"size": os.path.getsize(dst), "sha256": sha256_file(dst)}
with open(manifest_path, "w", encoding="utf-8") as f:
    json.dump(manifest, f, indent=2, ensure_ascii=False)
print(f"[DONE] {rel}: {os.path.getsize(dst)} bytes, sha256={manifest[rel]['sha256']}")
'@

$pyFile = Join-Path $LocalStageDir "_fetch_7b.py"
Set-Content -Path $pyFile -Value $pyCode -Encoding UTF8
try {
    python $pyFile $LocalStageDir $url $fileName
    if ($LASTEXITCODE -ne 0) {
        throw "下载 Hy-MT3-7B GGUF 失败 (exit=$LASTEXITCODE)"
    }
} finally {
    Remove-Item $pyFile -ErrorAction SilentlyContinue
}

if (-not $SkipPush) {
    $adbArgs = @()
    if ($AdbDeviceSerial) { $adbArgs += @("-s", $AdbDeviceSerial) }
    $null = & adb @adbArgs get-state 2>$null
    if ($LASTEXITCODE -ne 0) {
        Write-Warning "未检测到已连接的 ADB 设备，跳过 adb push。连接真机后运行："
        Write-Host "  adb shell mkdir -p /sdcard/Android/data/com.dkapp/files/models/mt_hymt3_7b"
        Write-Host "  adb push `"$LocalStageDir\models\mt_hymt3_7b\$fileName`" /sdcard/Android/data/com.dkapp/files/models/mt_hymt3_7b/"
    } else {
        $remoteDir = "/sdcard/Android/data/com.dkapp/files/models/mt_hymt3_7b"
        & adb @adbArgs shell "mkdir -p $remoteDir"
        & adb @adbArgs push "$LocalStageDir\models\mt_hymt3_7b\$fileName" "$remoteDir/"
        & adb @adbArgs shell "chmod -R 777 $remoteDir 2>/dev/null || true"
        Write-Host "Hy-MT3-7B ($fileName) 已推送至设备: $remoteDir"
    }
}
