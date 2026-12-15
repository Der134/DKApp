#!/usr/bin/env python3
"""Verify synced local review artifacts: reject Jupytext-wrapped .md files and check all .sha256 sidecars."""

from __future__ import annotations

import sys
from pathlib import Path
from typing import Dict, List

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import p19_m2_common as m2  # noqa: E402


def verify_synced_directory(target_dir: Path) -> Dict[str, object]:
    if not target_dir.is_dir():
        raise FileNotFoundError(f"Sync directory does not exist: {target_dir}")

    md_files = sorted(target_dir.rglob("*.md"))
    sha_files = sorted(target_dir.rglob("*.sha256"))
    if not sha_files:
        raise RuntimeError(f"No .sha256 sidecar files found under {target_dir}")

    checked_md: List[str] = []
    for md_p in md_files:
        raw_text = md_p.read_text(encoding="utf-8")
        if raw_text.lstrip().startswith('{"nbformat"'):
            raise RuntimeError(f"Jupytext-corrupted markdown detected: {md_p}")
        checked_md.append(str(md_p.relative_to(target_dir)))

    verified_sha: List[str] = []
    for sha_p in sha_files:
        data_p = Path(str(sha_p)[: -len(".sha256")])
        if not m2.verify_sha256_sidecar(data_p, min_bytes=1):
            raise RuntimeError(f"SHA-256 sidecar mismatch or missing target for {sha_p}")
        verified_sha.append(str(data_p.relative_to(target_dir)))

    return {
        "dir": str(target_dir),
        "md_count": len(checked_md),
        "sha_count": len(verified_sha),
        "md_files": checked_md,
        "verified_files": verified_sha,
    }


def main(argv: List[str] | None = None) -> int:
    args = sys.argv[1:] if argv is None else argv
    if not args:
        print("Usage: python p19_verify_synced_artifacts.py <dir>", file=sys.stderr)
        return 2
    res = verify_synced_directory(Path(args[0]))
    print(f"ALL OK: verified {res['sha_count']} SHA-256 sidecars and {res['md_count']} raw UTF-8 .md files in {res['dir']}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
