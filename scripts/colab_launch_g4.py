#!/usr/bin/env python3
"""
DKApp P14 + P15 - Colab G4 (RTX PRO 6000 Blackwell 96GiB sm_120) One-Click Resumable Launcher.

Lives in `scripts/colab_launch_g4.py` inside https://github.com/Der134/DKApp.
All outputs stream via `ResumableDriveJsonlWriter` into `<sync_root>/g4_*` with fine-grained
stage completion flags, Blackwell `sm_120` PyTorch wheel protection, and staged cache eviction.
"""

from __future__ import annotations

import argparse
import importlib
import os
import subprocess
import sys
import time
from typing import Any, List, Optional

GITHUB_REPO_URL = "https://github.com/Der134/DKApp.git"
LOCAL_REPO_DIR = "/content/DKApp"
DEFAULT_SYNC_ROOT = "/content/drive/MyDrive/dkapp_p14_p15_sync"

P14_DB_SHA256 = "c6f234ad67452ca8a70aa77a759f32ba7a1a3b84e333e900917e3077c9d6023c"
P14_DB_BYTES = 198_922_240
P14_DB_GZ_SHA256 = "94421c5733c790129cfc2cc359be7ede4e8b6cda85e7ac92ff28fc4224126e00"


def _ensure_sync_mod_importable() -> Any:
    """Allows running either directly from `DKApp/scripts/` or pasted standalone in `/content`."""
    here = os.path.dirname(os.path.abspath(__file__))
    candidates = [here, os.path.join(here, "scripts"), os.path.join(LOCAL_REPO_DIR, "scripts")]
    for d in candidates:
        if os.path.isfile(os.path.join(d, "p14_p15_drive_sync.py")):
            if d not in sys.path:
                sys.path.insert(0, d)
            import p14_p15_drive_sync as sync_mod

            return sync_mod

    # Minimal standalone bootstrap clone if pasted outside repo
    subprocess.run(["git", "clone", "--depth", "1", GITHUB_REPO_URL, LOCAL_REPO_DIR], check=True)
    scripts_dir = os.path.join(LOCAL_REPO_DIR, "scripts")
    sys.path.insert(0, scripts_dir)
    import p14_p15_drive_sync as sync_mod

    return sync_mod


def parse_args(argv: Optional[List[str]] = None) -> argparse.Namespace:
    ap = argparse.ArgumentParser(description="DKApp Colab G4 96GiB Worker Orchestrator")
    ap.add_argument("--sync-root", default=DEFAULT_SYNC_ROOT)
    ap.add_argument("--repo-dir", default=LOCAL_REPO_DIR)
    ap.add_argument("--qwen-model", default="Qwen/Qwen3.8-27B")
    ap.add_argument("--hymt-model", default="tencent/Hy-MT3-30B-A3B")
    ap.add_argument("--workers", type=int, default=24)
    ap.add_argument("--limit", type=int, default=0)
    ap.add_argument("--skip-p15", action="store_true")
    ap.add_argument("--allow-no-hf-token", action="store_true")
    ap.add_argument("--dry-run", action="store_true")
    return ap.parse_args(argv)


def main(argv: Optional[List[str]] = None) -> int:
    args = parse_args(argv)
    ds = _ensure_sync_mod_importable()
    if args.dry_run:
        print("[G4 DRY-RUN] Orchestrator syntax & args OK:", vars(args))
        return 0
    ds.ensure_drive_mounted(args.sync_root)
    os.makedirs(args.sync_root, exist_ok=True)

    ds.ensure_hf_token(allow_missing=args.allow_no_hf_token)
    commit = ds.sync_github_repo(GITHUB_REPO_URL, args.repo_dir, with_submodules=False)
    if os.path.normcase(os.path.abspath(getattr(ds, "__file__", ""))).startswith(
        os.path.normcase(os.path.abspath(args.repo_dir))
    ):
        ds = importlib.reload(ds)
    ds.ensure_pip_packages(
        {
            "vllm": "vllm",
            "accelerate": "accelerate",
            "sentencepiece": "sentencepiece",
        },
        min_transformers="5.6.0",
    )
    scripts_dir = os.path.join(args.repo_dir, "scripts")
    local_db = ds.stage_verified_db_from_sync(
        args.sync_root,
        "/content/dk_lexicon_full_p14.db",
        expected_bytes=P14_DB_BYTES,
        expected_sha256=P14_DB_SHA256,
        expected_gz_sha256=P14_DB_GZ_SHA256,
    )
    ds.print_disk_usage("G4 INITIAL")

    g4_p14_flag = os.path.join(args.sync_root, "g4_p14_done.json")
    g4_p15_zh_flag = os.path.join(args.sync_root, "g4_p15_zh_done.json")
    g4_p15_flag = os.path.join(args.sync_root, "g4_p15_done.json")

    need_p14 = args.limit > 0 or not os.path.exists(g4_p14_flag)
    need_p15_zh = (not args.skip_p15) and (args.limit > 0 or not os.path.exists(g4_p15_zh_flag))

    # Phase 1: Single Qwen/Qwen3.8-27B vLLM session for P14 concepts + P15 ZH gold (skip on resume if done!)
    if need_p14 or need_p15_zh:
        qwen_srv = ds.VllmServerGuard(
            args.qwen_model,
            port=8000,
            log_prefix="vllm_g4",
            extra_args=["--language-model-only", "--attention-backend", "TRITON_ATTN"],
        )
        if not qwen_srv.start():
            raise RuntimeError(f"Failed to launch vLLM for {args.qwen_model}; inspect /content/vllm_g4_8000.log")
        try:
            if need_p14:
                cmd_p14 = [
                    sys.executable,
                    os.path.join(scripts_dir, "p14_g4_expand_concepts.py"),
                    "--db-path",
                    local_db,
                    "--sync-root",
                    args.sync_root,
                    "--writer-id",
                    "g4",
                    "--endpoint",
                    "http://127.0.0.1:8000",
                    "--model",
                    args.qwen_model,
                    "--workers",
                    str(args.workers),
                ]
                if args.limit > 0:
                    cmd_p14.extend(["--limit", str(args.limit)])
                subprocess.run(cmd_p14, check=True)
                ds.write_done_flag(
                    args.sync_root,
                    "g4",
                    "g4_p14_done.json",
                    {"commit": commit, "model": args.qwen_model, "ts": time.time()},
                    limit=args.limit,
                )

            if need_p15_zh:
                ds.wait_for_peer_file(
                    os.path.join(args.sync_root, "a100_p15_harvest_done.json"),
                    "A100 P15 harvest completion flag",
                )
                cmd_p15_zh = [
                    sys.executable,
                    os.path.join(scripts_dir, "p15_g4_a100_mt_distill.py"),
                    "--stage",
                    "g4_teacher_zh",
                    "--sync-root",
                    args.sync_root,
                    "--writer-id",
                    "g4",
                    "--endpoint",
                    "http://127.0.0.1:8000",
                    "--g4-zh-model",
                    args.qwen_model,
                    "--workers",
                    str(args.workers),
                ]
                if args.limit > 0:
                    cmd_p15_zh.extend(["--limit", str(args.limit)])
                subprocess.run(cmd_p15_zh, check=True)
                ds.write_done_flag(
                    args.sync_root,
                    "g4",
                    "g4_p15_zh_done.json",
                    {"commit": commit, "model": args.qwen_model, "ts": time.time()},
                    limit=args.limit,
                )
        finally:
            qwen_srv.stop()
        # Evict 54GB Qwen BF16 cache before loading 60GB Hy-MT3-30B-A3B
        ds.evict_hf_model_cache(args.qwen_model)
    else:
        print("[G4 SKIP PHASE 1] g4_p14_done.json and g4_p15_zh_done.json already present.")

    # Phase 2: Homologous teacher tencent/Hy-MT3-30B-A3B on G4 96GiB
    need_hymt3 = (not args.skip_p15) and (args.limit > 0 or not os.path.exists(g4_p15_flag))
    if need_hymt3:
        ds.wait_for_peer_file(
            os.path.join(args.sync_root, "a100_p15_harvest_done.json"),
            "A100 P15 harvest completion flag",
        )
        hymt_srv = ds.VllmServerGuard(args.hymt_model, port=8000, log_prefix="vllm_g4")
        use_vllm = hymt_srv.start()
        try:
            backend = "vllm" if use_vllm else "transformers"
            print(f"[G4 P15 Hy-MT3-30B-A3B] Running with backend={backend}")
            cmd_hymt = [
                sys.executable,
                os.path.join(scripts_dir, "p15_g4_a100_mt_distill.py"),
                "--stage",
                "g4_teacher_hymt3_30b",
                "--sync-root",
                args.sync_root,
                "--writer-id",
                "g4",
                "--endpoint",
                "http://127.0.0.1:8000",
                "--g4-hymt-model",
                args.hymt_model,
                "--hymt3-backend",
                backend,
                "--workers",
                str(args.workers if use_vllm else 16),
            ]
            if args.limit > 0:
                cmd_hymt.extend(["--limit", str(args.limit)])
            subprocess.run(cmd_hymt, check=True)
            ds.write_done_flag(
                args.sync_root,
                "g4",
                "g4_p15_done.json",
                {"commit": commit, "hymt_model": args.hymt_model, "backend": backend, "ts": time.time()},
                limit=args.limit,
            )
        finally:
            hymt_srv.stop()
        ds.evict_hf_model_cache(args.hymt_model)
    elif not args.skip_p15:
        print("[G4 SKIP PHASE 2] g4_p15_done.json already present.")

    print("[G4 ALL DONE] All G4 P14 + P15 outputs synced to", args.sync_root)
    return 0


if __name__ == "__main__":
    sys.exit(main())
