#!/usr/bin/env python3
"""
DKApp Milestone P16 - Colab G4 (RTX PRO 6000 Blackwell 96GiB sm_120) One-Click Orchestrator.

Strictly isolated from P14/P15 (`dkapp_p14_p15_sync`) and Android source code:
  - Writes ONLY to `--sync-root /content/drive/MyDrive/dkapp_p16_ocr_real`.
  - Auto-runs Stage 0 (`p16_prepare_ocr_dataset.py`) if Drive has no prepared P16 `.tar` bundle yet;
    otherwise verifies `.sha256` sidecars and resumes in seconds.
  - Orchestrates Stage 1 (Xiaomi baseline + Qwen3.8-27B + Gemma-4-31B-it), Stage 2 (Curate + Hard Mining),
    Stage 3 (BF16 LoRA + visual.merger), Stage 4 (imatrix Q5_K_M + mmproj-q8_0/bf16 + 3-sample parity),
    and Stage 5 (Dual-mode A/B eval & 4-gate PROMOTE report).
"""

from __future__ import annotations

import argparse
import importlib
import json
import os
import subprocess
import sys
from typing import Any, Dict, List, Optional, Tuple

GITHUB_REPO_URL = "https://github.com/Der134/DKApp.git"
LOCAL_REPO_DIR = "/content/DKApp"
DEFAULT_P16_SYNC_ROOT = "/content/drive/MyDrive/dkapp_p16_ocr_real"
DEFAULT_P12_RETEST_SCRIPT = "/content/drive/MyDrive/dkapp_p12_ocr/colab_p12_xiaomi_retest.py"

P16_G4_PACKAGES: Dict[str, str] = {
    "vllm": "vllm",
    "peft": "peft",
    "accelerate": "accelerate",
    "safetensors": "safetensors",
    "pyarrow": "pyarrow",
    "datasets": "datasets>=5.2.0",
    "albumentations": "albumentations",
    "augraphy": "augraphy",
    "cv2": "opencv-python-headless",
    "gguf": "gguf",
    "huggingface_hub": "huggingface_hub",
    "PIL": "Pillow",
    "numpy": "numpy",
    "requests": "requests",
    "sentencepiece": "sentencepiece",
}

P16_OPTIONAL_OCR_PACKAGES: Dict[str, str] = {
    "rapidocr": "rapidocr",
    "onnxruntime": "onnxruntime",
}

# Reused P15 G4 runtimes often retain tencent/Hy-MT3-30B-A3B (~60 GiB); evict it before Stage 0
# while intentionally preserving Qwen/Qwen3.8-27B so Stage 1 can reuse its cached weights.
NON_P16_LEGACY_MODELS_TO_EVICT: Tuple[str, ...] = ("tencent/Hy-MT3-30B-A3B",)


def install_optional_p16_packages(
    ds: Any,
    packages: Optional[Dict[str, str]] = None,
    min_transformers: str = "5.6.0",
) -> bool:
    """Best-effort installer for optional OCR pre-filter dependencies (never blocks launch)."""
    pkg_map = dict(packages or P16_OPTIONAL_OCR_PACKAGES)
    try:
        ds.ensure_pip_packages(pkg_map, min_transformers=min_transformers)
        return True
    except Exception as exc:
        print(
            f"[P16 WARN] Optional OCR pre-filter install failed ({exc}); "
            "Wikimedia CPU filter will fall back to pytesseract / NumPy stroke density."
        )
        return False


def _ensure_p16_mods_importable(repo_dir: str = LOCAL_REPO_DIR) -> Any:
    here = os.path.dirname(os.path.abspath(__file__))
    candidates = [here, os.path.join(here, "scripts"), os.path.join(repo_dir, "scripts")]
    for d in candidates:
        if os.path.isfile(os.path.join(d, "p14_p15_drive_sync.py")) and os.path.isfile(
            os.path.join(d, "p16_ocr_common.py")
        ):
            if d not in sys.path:
                sys.path.insert(0, d)
            import p14_p15_drive_sync as sync_mod
            import p16_ocr_common as p16_mod

            return sync_mod, p16_mod

    subprocess.run(
        ["git", "clone", "--depth", "1", "--recurse-submodules", "--shallow-submodules", GITHUB_REPO_URL, repo_dir],
        check=True,
    )
    scripts_dir = os.path.join(repo_dir, "scripts")
    sys.path.insert(0, scripts_dir)
    import p14_p15_drive_sync as sync_mod
    import p16_ocr_common as p16_mod

    return sync_mod, p16_mod


def parse_args(argv: Optional[List[str]] = None) -> argparse.Namespace:
    ap = argparse.ArgumentParser(description="DKApp P16 Colab G4 96GiB One-Click Pipeline")
    ap.add_argument("--sync-root", default=DEFAULT_P16_SYNC_ROOT)
    ap.add_argument("--repo-dir", default=LOCAL_REPO_DIR)
    ap.add_argument("--work-dir", default="/content/p16_work")
    ap.add_argument("--img-root", default="/content/p16_imgs")
    ap.add_argument("--db-path", default="")
    ap.add_argument("--p12-retest-script", default=DEFAULT_P12_RETEST_SCRIPT)
    ap.add_argument("--xiaomi-model", default="xiaomi-research/Xiaomi-OCR-0")
    ap.add_argument("--qwen-model", default="Qwen/Qwen3.8-27B")
    ap.add_argument("--gemma-model", default="google/gemma-4-31B-it")
    ap.add_argument("--workers", type=int, default=16)
    ap.add_argument("--epochs", type=int, default=2)
    ap.add_argument("--grad-accum", type=int, default=8)
    ap.add_argument("--llm-lr", type=float, default=1e-4)
    ap.add_argument("--merger-lr-ratio", type=float, default=0.15)
    ap.add_argument("--lora-r", type=int, default=16)
    ap.add_argument("--lora-alpha", type=int, default=32)
    ap.add_argument("--save-steps", type=int, default=150)
    ap.add_argument("--limit", type=int, default=0)
    ap.add_argument("--skip-eval", action="store_true")
    ap.add_argument("--allow-no-hf-token", action="store_true")
    ap.add_argument("--dry-run", action="store_true")
    return ap.parse_args(argv)


def _stage0_bundle_ready(ds: Any, sync_root: str) -> bool:
    done_flag = os.path.join(sync_root, "p16_stage0_prep_done.json")
    if not os.path.isfile(done_flag):
        return False
    required = ("eval_p16_wild.tar", "p16_train_real.tar", "p16_train_synth.tar", "eval_p16_gt.json", "p16_train_manifest.jsonl")
    return all(ds.verify_artifact_sha256(os.path.join(sync_root, fn)) for fn in required)


def build_stage_commands(args: argparse.Namespace, scripts_dir: str) -> List[Dict[str, Any]]:
    limit_args = ["--limit", str(args.limit)] if int(args.limit) > 0 else []
    db_args = ["--db-path", args.db_path] if args.db_path else []
    return [
        {
            "name": "stage0_prepare",
            "flag": "p16_stage0_prep_done.json",
            "cmd": [
                sys.executable,
                os.path.join(scripts_dir, "p16_prepare_ocr_dataset.py"),
                "--sync-root",
                args.sync_root,
                "--work-dir",
                args.work_dir,
                "--p12-retest-script",
                args.p12_retest_script,
                *db_args,
                *limit_args,
            ],
        },
        {
            "name": "stage1_baseline_xiaomi",
            "flag": "g4_p16_xiaomi_base_done.json",
            "cmd": [
                sys.executable,
                os.path.join(scripts_dir, "p16_g4_label_and_curate.py"),
                "--stage",
                "baseline_xiaomi",
                "--sync-root",
                args.sync_root,
                "--img-root",
                args.img_root,
                "--xiaomi-model",
                args.xiaomi_model,
                *limit_args,
            ],
        },
        {
            "name": "stage1_teacher_qwen",
            "flag": "g4_p16_teacher_qwen_done.json",
            "cmd": [
                sys.executable,
                os.path.join(scripts_dir, "p16_g4_label_and_curate.py"),
                "--stage",
                "teacher_qwen",
                "--sync-root",
                args.sync_root,
                "--img-root",
                args.img_root,
                "--qwen-model",
                args.qwen_model,
                "--workers",
                str(args.workers),
                "--evict-cache",
                *limit_args,
            ],
        },
        {
            "name": "stage1_teacher_gemma",
            "flag": "g4_p16_teacher_gemma_done.json",
            "cmd": [
                sys.executable,
                os.path.join(scripts_dir, "p16_g4_label_and_curate.py"),
                "--stage",
                "teacher_gemma",
                "--sync-root",
                args.sync_root,
                "--img-root",
                args.img_root,
                "--gemma-model",
                args.gemma_model,
                "--workers",
                str(args.workers),
                "--evict-cache",
                *limit_args,
            ],
        },
        {
            "name": "stage2_curate_mix",
            "flag": "g4_p16_curate_done.json",
            "cmd": [
                sys.executable,
                os.path.join(scripts_dir, "p16_g4_label_and_curate.py"),
                "--stage",
                "curate_mix",
                "--sync-root",
                args.sync_root,
                "--img-root",
                args.img_root,
                *limit_args,
            ],
        },
        {
            "name": "stage3_train_lora",
            "flag": "g4_p16_train_done.json",
            "cmd": [
                sys.executable,
                os.path.join(scripts_dir, "p16_g4_train_export_eval.py"),
                "--stage",
                "train_lora",
                "--sync-root",
                args.sync_root,
                "--work-dir",
                args.work_dir,
                "--img-root",
                args.img_root,
                "--xiaomi-model",
                args.xiaomi_model,
                "--epochs",
                str(args.epochs),
                "--grad-accum",
                str(args.grad_accum),
                "--llm-lr",
                str(args.llm_lr),
                "--merger-lr-ratio",
                str(args.merger_lr_ratio),
                "--lora-r",
                str(args.lora_r),
                "--lora-alpha",
                str(args.lora_alpha),
                "--save-steps",
                str(args.save_steps),
                *limit_args,
            ],
        },
        {
            "name": "stage4_export_gguf",
            "flag": "g4_p16_export_done.json",
            "cmd": [
                sys.executable,
                os.path.join(scripts_dir, "p16_g4_train_export_eval.py"),
                "--stage",
                "export_gguf",
                "--sync-root",
                args.sync_root,
                "--repo-dir",
                args.repo_dir,
                "--work-dir",
                args.work_dir,
                "--img-root",
                args.img_root,
                *limit_args,
            ],
        },
        {
            "name": "stage5_eval_ab",
            "flag": "g4_p16_eval_done.json",
            "cmd": [
                sys.executable,
                os.path.join(scripts_dir, "p16_g4_train_export_eval.py"),
                "--stage",
                "eval_ab",
                "--sync-root",
                args.sync_root,
                "--repo-dir",
                args.repo_dir,
                "--work-dir",
                args.work_dir,
                "--img-root",
                args.img_root,
                *db_args,
                *limit_args,
            ],
        },
    ]


def main(argv: Optional[List[str]] = None) -> int:
    args = parse_args(argv)
    ds, p16 = _ensure_p16_mods_importable(args.repo_dir)
    # Enforce hard P16 Drive isolation immediately (blocks P14/P15 sync root even in --dry-run)
    p16.assert_p16_isolated_sync_root(args.sync_root)

    if args.dry_run:
        scripts_dir = os.path.join(os.path.abspath(args.repo_dir), "scripts")
        plan = build_stage_commands(args, scripts_dir)
        print("[P16 G4 DRY-RUN] Isolation check PASSED:", args.sync_root)
        print("[P16 G4 DRY-RUN] Planned stages:")
        for st in plan:
            print(f"  - {st['name']} (flag={st['flag']}): {' '.join(st['cmd'])}")
        return 0

    ds.ensure_drive_mounted(args.sync_root)
    os.makedirs(args.sync_root, exist_ok=True)
    os.makedirs(args.work_dir, exist_ok=True)
    os.makedirs(args.img_root, exist_ok=True)

    ds.ensure_hf_token(allow_missing=args.allow_no_hf_token)
    ds.sync_github_repo(GITHUB_REPO_URL, args.repo_dir, with_submodules=True)
    if os.path.normcase(os.path.abspath(getattr(ds, "__file__", ""))).startswith(
        os.path.normcase(os.path.abspath(args.repo_dir))
    ):
        ds = importlib.reload(ds)
        p16 = importlib.reload(p16)

    ds.ensure_pip_packages(P16_G4_PACKAGES, min_transformers="5.6.0")
    install_optional_p16_packages(ds, P16_OPTIONAL_OCR_PACKAGES, min_transformers="5.6.0")
    for legacy_model in NON_P16_LEGACY_MODELS_TO_EVICT:
        ds.evict_hf_model_cache(legacy_model)
    ds.print_disk_usage("P16 G4 INITIAL")

    scripts_dir = os.path.join(os.path.abspath(args.repo_dir), "scripts")
    stages = build_stage_commands(args, scripts_dir)

    for st in stages:
        name = st["name"]
        if args.skip_eval and name == "stage5_eval_ab":
            print("[P16 G4] Skipping stage5_eval_ab (--skip-eval)")
            continue
        if name == "stage0_prepare":
            if int(args.limit) == 0 and _stage0_bundle_ready(ds, args.sync_root):
                print("[P16 G4] Stage 0 bundle already verified on Drive (.tar + .sha256); skipping.")
                continue
        else:
            flag_path = os.path.join(args.sync_root, st["flag"])
            if int(args.limit) == 0 and os.path.isfile(flag_path):
                print(f"[P16 G4] Skipping {name} (flag present: {st['flag']})")
                continue

        print(f"[P16 G4] Running {name} ...")
        subprocess.run(st["cmd"], check=True)
        if name == "stage0_prepare":
            p16.extract_tar_once(os.path.join(args.sync_root, "eval_p16_wild.tar"), args.img_root)
            p16.extract_tar_once(os.path.join(args.sync_root, "p16_train_real.tar"), args.img_root)
            p16.extract_tar_once(os.path.join(args.sync_root, "p16_train_synth.tar"), args.img_root)
        ds.print_disk_usage(f"P16 {name.upper()}")

    eval_flag = os.path.join(args.sync_root, "g4_p16_eval_done.json")
    if os.path.isfile(eval_flag):
        with open(eval_flag, "r", encoding="utf-8") as rf:
            print("[P16 G4 FINAL PROMOTE REPORT]", json.load(rf))
    print("[P16 G4 ALL DONE]")
    return 0


if __name__ == "__main__":
    sys.exit(main())
