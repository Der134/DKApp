param(
    [string]$LocalStageDir = "$PSScriptRoot\..\models_staging",
    [string]$AdbDeviceSerial = "",
    [switch]$IncludeQ8 = $true,
    [switch]$SkipPush = $false,
    [switch]$UseParakeetV3SmokeFallback = $false
)

$ErrorActionPreference = "Stop"
New-Item -ItemType Directory -Force -Path $LocalStageDir | Out-Null

$pyCode = @'
import hashlib, json, os, shutil, sys, tarfile, urllib.request

stage = sys.argv[1]
include_q8 = sys.argv[2] == "True"
use_fallback = sys.argv[3] == "True"

def download(url, dst):
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    if os.path.exists(dst) and os.path.getsize(dst) > 1024:
        print(f"[SKIP] {dst} ({os.path.getsize(dst)} bytes)")
        return
    tmp = dst + ".part"
    downloaded = os.path.getsize(tmp) if os.path.exists(tmp) else 0
    headers = {"User-Agent": "DKApp-ModelFetcher"}
    if downloaded > 0:
        headers["Range"] = f"bytes={downloaded}-"
    req = urllib.request.Request(url, headers=headers)
    try:
        resp = urllib.request.urlopen(req, timeout=120)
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

def sha256(path):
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

# 1. Hy-MT3-1.8B GGUF (Q4_K_M + 可选 Q8_0 对比用)
mt_dir = os.path.join(models_root, "mt_hymt3_1.8b")
download(
    "https://huggingface.co/tencent/Hy-MT3-1.8B-GGUF/resolve/main/Hy-MT3-1.8B-Q4_K_M.gguf",
    os.path.join(mt_dir, "Hy-MT3-1.8B-Q4_K_M.gguf")
)
if include_q8:
    download(
        "https://huggingface.co/tencent/Hy-MT3-1.8B-GGUF/resolve/main/Hy-MT3-1.8B-Q8_0.gguf",
        os.path.join(mt_dir, "Hy-MT3-1.8B-Q8_0.gguf")
    )

# 2. CAM++ 声纹模型
spk_dir = os.path.join(models_root, "speaker_campp_int8")
download(
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/wespeaker_en_voxceleb_CAM++_LM.onnx",
    os.path.join(spk_dir, "wespeaker_en_voxceleb_CAM++_LM.onnx")
)

# 3. Piper 丹麦语 TTS (da_DK-talesyntese-medium)
tts_tar = os.path.join(stage, "vits-piper-da_DK-talesyntese-medium.tar.bz2")
download(
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-da_DK-talesyntese-medium.tar.bz2",
    tts_tar
)
tts_dir = os.path.join(models_root, "tts_piper_da")
if not os.path.exists(os.path.join(tts_dir, "tokens.txt")):
    print("[EXTRACT] Piper da_DK-talesyntese-medium...")
    extract_tmp = os.path.join(stage, "_tts_extract")
    shutil.rmtree(extract_tmp, ignore_errors=True)
    with tarfile.open(tts_tar, "r:bz2") as tf:
        tf.extractall(extract_tmp)
    sub = os.path.join(extract_tmp, "vits-piper-da_DK-talesyntese-medium")
    src_root = sub if os.path.isdir(sub) else extract_tmp
    shutil.rmtree(tts_dir, ignore_errors=True)
    shutil.copytree(src_root, tts_dir)
    shutil.rmtree(extract_tmp, ignore_errors=True)

# 4. ASR 模型：pianissimo-da.nemo 或即用 Parakeet v3 INT8 冒烟权重
asr_dir = os.path.join(models_root, "asr_pianissimo_da_int8")
os.makedirs(asr_dir, exist_ok=True)
if use_fallback:
    base = "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8/resolve/main"
    for fname in ["encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt"]:
        download(f"{base}/{fname}", os.path.join(asr_dir, fname))
else:
    nemo_dst = os.path.join(stage, "pianissimo-da.nemo")
    download("https://huggingface.co/KlangAI/pianissimo-da/resolve/main/pianissimo-da.nemo", nemo_dst)
    print("\n[NOTE] KlangAI/pianissimo-da 上游为 .nemo 格式，请运行 scripts/export_pianissimo_da_sherpa.py 导出为 sherpa-onnx INT8 四件套：")
    print(f"       python scripts/export_pianissimo_da_sherpa.py --nemo {nemo_dst} --out {asr_dir}")
    print("       或先追加参数 -UseParakeetV3SmokeFallback 下载预导出 Parakeet-TDT-0.6B-v3-int8（含丹麦语）进行真机冒烟跑分。\n")

manifest = {}
for root, _, files in os.walk(models_root):
    for fn in sorted(files):
        p = os.path.join(root, fn)
        rel = os.path.relpath(p, models_root).replace("\\", "/")
        manifest[rel] = {"size": os.path.getsize(p), "sha256": sha256(p)}

with open(os.path.join(models_root, "manifest.json"), "w", encoding="utf-8") as f:
    json.dump(manifest, f, indent=2, ensure_ascii=False)
print("[DONE] Generated manifest.json with", len(manifest), "files.")
'@

$pyFile = Join-Path $LocalStageDir "_fetch.py"
Set-Content -Path $pyFile -Value $pyCode -Encoding UTF8
python $pyFile $LocalStageDir $IncludeQ8.IsPresent $UseParakeetV3SmokeFallback.IsPresent
Remove-Item $pyFile -ErrorAction SilentlyContinue

if (-not $SkipPush) {
    $adbArgs = @()
    if ($AdbDeviceSerial) { $adbArgs += @("-s", $AdbDeviceSerial) }
    $devices = & adb @adbArgs get-state 2>$null
    if ($LASTEXITCODE -ne 0) {
        Write-Warning "未检测到已连接的 ADB 真机（跳过 adb push）。连接 Find X9 Ultra 并安装 APK 后执行："
        Write-Host "  adb push `"$LocalStageDir\models`" /sdcard/Android/data/com.dkapp/files/"
    } else {
        $remoteBase = "/sdcard/Android/data/com.dkapp/files"
        & adb @adbArgs shell "mkdir -p $remoteBase/models"
        & adb @adbArgs push "$LocalStageDir\models\." "$remoteBase/models/"
        & adb @adbArgs shell "chmod -R 777 $remoteBase/models"
        Write-Host "模型已全部推送至 Find X9 Ultra: $remoteBase/models/"
    }
}
