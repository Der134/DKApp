#!/usr/bin/env python3
"""
DKApp P18 Polite Colab GPU Session Helper.

Hard limits (per P18 operational policy):
  - Never touches or stops existing fallback runtime (`gpu-g4-s-asso1c0-2uhqoxis5jij9`).
  - Maximum 3 `colab new` attempts across GPU tiers, with >= 60s spacing between attempts.
  - Aborts immediately on HTTP 403, 429, quota, rate-limit, or ToS/denied responses.
  - Prints `colab drivemount -s <name>` on success, or Plan-3 browser G4 notebook bootstrap on failure.
"""

from __future__ import annotations

import argparse
import re
import subprocess
import sys
import time
from typing import List, Optional, Sequence

MAX_ATTEMPTS_HARD_CAP = 3
MIN_INTERVAL_HARD_FLOOR = 60
DEFAULT_SESSION_NAME = "p18"
FALLBACK_ORPHAN_HINT = "gpu-g4-s-asso1c0-2uhqoxis5jij9"
STOP_ERROR_RE = re.compile(r"(403|429|quota|rate.?limit|exhausted|denied|forbidden|too many)", re.IGNORECASE)


def _print_plan3_fallback() -> None:
    print(
        "\n[PLAN-3 FALLBACK] Could not allocate a fresh managed GPU runtime within policy caps.\n"
        f"Existing fallback G4 runtime ({FALLBACK_ORPHAN_HINT}) was NOT touched.\n"
        "Run the following single cell inside your active browser G4 Colab Notebook (with Drive mounted):\n\n"
        "```python\n"
        "import os, subprocess\n"
        "if not os.path.isdir('/content/DKApp/.git'):\n"
        "    subprocess.run(['git', 'clone', '--depth', '1', '--recurse-submodules', '--shallow-submodules',\n"
        "                    'https://github.com/Der134/DKApp.git', '/content/DKApp'], check=True)\n"
        "else:\n"
        "    subprocess.run(['git', '-C', '/content/DKApp', 'fetch', 'origin', 'main'], check=True)\n"
        "    subprocess.run(['git', '-C', '/content/DKApp', 'reset', '--hard', 'origin/main'], check=True)\n"
        "    subprocess.run(['git', '-C', '/content/DKApp', 'submodule', 'update', '--init', '--depth', '1'], check=True)\n"
        "!mkdir -p /content/drive/MyDrive/dkapp_p18_surgical/logs\n"
        "!nohup python3 -u /content/DKApp/scripts/p18_surgical_eval.py "
        "--stages stage_inputs,phase2_tail,phase2_sanity "
        "> /content/drive/MyDrive/dkapp_p18_surgical/logs/p18_phase2.log 2>&1 &\n"
        "print('Started background P18 Phase 2; tail log via !tail -n 40 /content/drive/MyDrive/dkapp_p18_surgical/logs/p18_phase2.log')\n"
        "```\n",
        flush=True,
    )


def acquire_gpu_session(
    session_name: str = DEFAULT_SESSION_NAME,
    gpus: Sequence[str] = ("G4", "A100", "H100"),
    max_attempts: int = MAX_ATTEMPTS_HARD_CAP,
    interval_sec: int = MIN_INTERVAL_HARD_FLOOR,
) -> int:
    if max_attempts < 1 or max_attempts > MAX_ATTEMPTS_HARD_CAP:
        raise ValueError(f"--max-attempts must be within 1..{MAX_ATTEMPTS_HARD_CAP}, got {max_attempts}")
    if interval_sec < MIN_INTERVAL_HARD_FLOOR:
        raise ValueError(f"--interval must be >= {MIN_INTERVAL_HARD_FLOOR}s, got {interval_sec}")

    sess_res = subprocess.run(["colab", "sessions"], capture_output=True, text=True, encoding="utf-8", errors="replace")
    print("[COLAB SESSIONS]\n" + (sess_res.stdout or sess_res.stderr).strip(), flush=True)

    gpu_list: List[str] = [g.strip() for g in gpus if g.strip()][:max_attempts]
    for idx, gpu in enumerate(gpu_list, start=1):
        print(f"[ATTEMPT {idx}/{len(gpu_list)}] Requesting colab new -s {session_name} --gpu {gpu} ...", flush=True)
        res = subprocess.run(
            ["colab", "new", "-s", session_name, "--gpu", gpu],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        combined = ((res.stdout or "") + "\n" + (res.stderr or "")).strip()
        print(combined, flush=True)
        if res.returncode == 0:
            print(
                f"\n[SUCCESS] Acquired managed {gpu} session '{session_name}'.\n"
                f"Next manual step (interactive TTY required once): run `colab drivemount -s {session_name}`",
                flush=True,
            )
            return 0
        if STOP_ERROR_RE.search(combined):
            print("[ABORT] Quota / rate-limit / permission signal detected; stopping immediately.", flush=True)
            _print_plan3_fallback()
            return 2
        if idx < len(gpu_list):
            print(f"[WAIT] Sleeping {interval_sec}s before next polite attempt ...", flush=True)
            time.sleep(interval_sec)

    _print_plan3_fallback()
    return 1


def parse_args(argv: Optional[List[str]] = None) -> argparse.Namespace:
    ap = argparse.ArgumentParser(description="Polite bounded Colab GPU session helper for DKApp P18")
    ap.add_argument("--session-name", default=DEFAULT_SESSION_NAME)
    ap.add_argument("--gpus", default="G4,A100,H100")
    ap.add_argument("--max-attempts", type=int, default=MAX_ATTEMPTS_HARD_CAP)
    ap.add_argument("--interval", type=int, default=MIN_INTERVAL_HARD_FLOOR)
    return ap.parse_args(argv)


def main(argv: Optional[List[str]] = None) -> int:
    args = parse_args(argv)
    gpus = [g.strip() for g in args.gpus.split(",") if g.strip()]
    return acquire_gpu_session(
        session_name=args.session_name,
        gpus=gpus,
        max_attempts=args.max_attempts,
        interval_sec=args.interval,
    )


if __name__ == "__main__":
    sys.exit(main())
