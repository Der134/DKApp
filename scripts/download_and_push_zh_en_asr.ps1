param(
    [string]$LocalStageDir = "$PSScriptRoot\..\models_staging",
    [string]$AdbDeviceSerial = "",
    [switch]$IncludeXAsr = $true,
    [switch]$IncludeSenseVoice = $true,
    [switch]$SkipPush = $false
)

$ErrorActionPreference = "Stop"
New-Item -ItemType Directory -Force -Path $LocalStageDir | Out-Null

$pyCode = @'
import hashlib, json, os, shutil, sys, tarfile, urllib.error, urllib.request

stage = sys.argv[1]
include_xasr = sys.argv[2] == "True"
include_sv = sys.argv[3] == "True"

XASR_URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-x-asr-480ms-streaming-zipformer-transducer-zh-en-punct-int8-2026-06-05.tar.bz2"
SV_URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17.tar.bz2"

def download(url, dst):
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    if os.path.exists(dst) and os.path.getsize(dst) > 1024 * 1024:
        print(f"[SKIP] {dst} ({os.path.getsize(dst)} bytes)")
        return
    tmp = dst + ".part"
    downloaded = os.path.getsize(tmp) if os.path.exists(tmp) else 0
    headers = {"User-Agent": "DKApp-ModelFetcher"}
    if downloaded > 0:
        headers["Range"] = f"bytes={downloaded}-"
    req = urllib.request.Request(url, headers=headers)
    try:
        resp = urllib.request.urlopen(req, timeout=180)
        mode = "ab" if downloaded > 0 and resp.status == 206 else "wb"
        if mode == "wb":
            downloaded = 0
        total = resp.headers.get("Content-Length")
        total_bytes = (int(total) + downloaded) if total else None
        print(f"[GET] {url} -> {dst}")
        with resp, open(tmp, mode) as f:
            while True:
                chunk = resp.read(1024 * 512)
                if not chunk:
                    break
                f.write(chunk)
                downloaded += len(chunk)
                if total_bytes:
                    pct = downloaded * 100.0 / total_bytes
                    print(f"\r    {downloaded // (1024*1024)} / {total_bytes // (1024*1024)} MB ({pct:.1f}%)", end="", flush=True)
        print()
        os.replace(tmp, dst)
    except urllib.error.HTTPError as e:
        if e.code == 416 and os.path.exists(tmp):
            os.replace(tmp, dst)
        else:
            raise

def extract_tar_bz2(archive_path, target_dir):
    if os.path.exists(os.path.join(target_dir, "tokens.txt")):
        print(f"[SKIP EXTRACT] {target_dir} already contains tokens.txt")
        return
    print(f"[EXTRACT] {archive_path} -> {target_dir}")
    tmp_dir = target_dir + "_extract_tmp"
    shutil.rmtree(tmp_dir, ignore_errors=True)
    os.makedirs(tmp_dir, exist_ok=True)
    with tarfile.open(archive_path, "r:bz2") as tf:
        tf.extractall(tmp_dir)
    entries = [os.path.join(tmp_dir, e) for e in os.listdir(tmp_dir)]
    src_root = entries[0] if len(entries) == 1 and os.path.isdir(entries[0]) else tmp_dir
    shutil.rmtree(target_dir, ignore_errors=True)
    shutil.copytree(src_root, target_dir)
    shutil.rmtree(tmp_dir, ignore_errors=True)

def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            b = f.read(1024 * 1024)
            if not b:
                break
            h.update(b)
    return h.hexdigest()

models_root = os.path.join(stage, "models")
os.makedirs(models_root, exist_ok=True)

updated_dirs = []
if include_xasr:
    arc = os.path.join(stage, os.path.basename(XASR_URL))
    download(XASR_URL, arc)
    dst = os.path.join(models_root, "asr_xasr_zh_en_int8")
    extract_tar_bz2(arc, dst)
    updated_dirs.append("asr_xasr_zh_en_int8")

if include_sv:
    arc = os.path.join(stage, os.path.basename(SV_URL))
    download(SV_URL, arc)
    dst = os.path.join(models_root, "asr_sensevoice_int8")
    extract_tar_bz2(arc, dst)
    updated_dirs.append("asr_sensevoice_int8")

manifest_path = os.path.join(models_root, "manifest.json")
manifest = {}
if os.path.exists(manifest_path):
    try:
        with open(manifest_path, "r", encoding="utf-8") as f:
            manifest = json.load(f)
    except Exception:
        manifest = {}

for slot_name in updated_dirs:
    slot_dir = os.path.join(models_root, slot_name)
    for root, _, files in os.walk(slot_dir):
        for fn in sorted(files):
            p = os.path.join(root, fn)
            rel = os.path.relpath(p, models_root).replace("\\", "/")
            manifest[rel] = {"size": os.path.getsize(p), "sha256": sha256_file(p)}

with open(manifest_path, "w", encoding="utf-8") as f:
    json.dump(manifest, f, indent=2, ensure_ascii=False)
print("[DONE] Updated manifest.json for:", ", ".join(updated_dirs))
'@

$pyFile = Join-Path $LocalStageDir "_fetch_zh_en.py"
Set-Content -Path $pyFile -Value $pyCode -Encoding UTF8
try {
    python $pyFile $LocalStageDir $IncludeXAsr.IsPresent $IncludeSenseVoice.IsPresent
    if ($LASTEXITCODE -ne 0) {
        throw "下载或解压中英 ASR 模型失败 (exit=$LASTEXITCODE)"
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
        Write-Host "  adb push `"$LocalStageDir\models\asr_xasr_zh_en_int8`" /sdcard/Android/data/com.dkapp/files/models/"
        Write-Host "  adb push `"$LocalStageDir\models\asr_sensevoice_int8`" /sdcard/Android/data/com.dkapp/files/models/"
    } else {
        $remoteModels = "/sdcard/Android/data/com.dkapp/files/models"
        & adb @adbArgs shell "mkdir -p $remoteModels"
        if ($IncludeXAsr) {
            & adb @adbArgs shell "mkdir -p $remoteModels/asr_xasr_zh_en_int8"
            & adb @adbArgs push "$LocalStageDir\models\asr_xasr_zh_en_int8\." "$remoteModels/asr_xasr_zh_en_int8/"
        }
        if ($IncludeSenseVoice) {
            & adb @adbArgs shell "mkdir -p $remoteModels/asr_sensevoice_int8"
            & adb @adbArgs push "$LocalStageDir\models\asr_sensevoice_int8\." "$remoteModels/asr_sensevoice_int8/"
        }
        & adb @adbArgs shell "chmod -R 777 $remoteModels/asr_xasr_zh_en_int8 $remoteModels/asr_sensevoice_int8 2>/dev/null || true"
        Write-Host "中英轻量 ASR 模型已全部推送至设备: $remoteModels"
    }
}
