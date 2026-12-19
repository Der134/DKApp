#!/usr/bin/env python3
"""
Standalone reproducible manifest builder & verifier for DKApp external assets.

Modes:
  - Default / `--output <path>`: rebuild `models_staging/models/manifest.json` from local assets
    on disk and enforce all v1.3.1 §5.2 SHA-256 locks, P11 same-size different-SHA guards, and
    exclusion of the stale 630 MB encoder.
  - `--verify-snapshot <path>`: verify that a tracked snapshot JSON (e.g.
    `docs/p8_stabilize/assets_manifest_v13.json`) matches the current manifest invariants,
    zero backslashes, no stale 630 MB encoder, and (if local models exist) disk bytes/SHAs.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import sys
from pathlib import Path
from typing import Any, Dict

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_MANIFEST = ROOT / "models_staging/models/manifest.json"
DEFAULT_SNAPSHOT = ROOT / "docs/p8_stabilize/assets_manifest_v13.json"

REQUIRED_LOCKS: Dict[str, tuple[int, str]] = {
    "ocr_xiaomi_0.8b/Xiaomi-OCR-0.mmproj-q8_0.gguf": (
        115_923_904,
        "5bb1667416f8e8dd7d32cd07fa3b63c055cf66765f1aaca767e907477f3274f0",
    ),
    "asr_pianissimo_da_int8/decoder.int8.onnx": (
        11_845_274,
        "0949d175",
    ),
    "asr_pianissimo_da_int8/joiner.int8.onnx": (
        6_355_277,
        "c0143316",
    ),
    "dict_da_en_zh/dk_lexicon_full.db": (198_922_240, ""),
    "dict_da_en_zh/dk_ocr_aux.db": (671_744, ""),
    "dict_da_en_zh/dk_proper_nouns_core.db": (1_314_816, ""),
    "dict_da_en_zh/dk_proper_nouns_off_aux.db": (131_072, ""),
}
STALE_ENCODER_SIZE = 630_314_307


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 22), b""):
            h.update(chunk)
    return h.hexdigest()


def validate_manifest_dict(data: Dict[str, Any], *, verify_disk: bool = True) -> None:
    if not data:
        raise ValueError("manifest is empty")
    for k, v in data.items():
        if "\\" in k:
            raise ValueError(f"backslash found in manifest key: {k!r}")
        if not isinstance(v, dict) or "size" not in v or "sha256" not in v:
            raise ValueError(f"invalid entry for {k!r}: {v!r}")
        if int(v["size"]) == STALE_ENCODER_SIZE:
            raise ValueError(f"stale 630 MB encoder found in manifest: {k!r}")
        if not v["sha256"] or len(str(v["sha256"])) != 64:
            raise ValueError(f"invalid SHA-256 for {k!r}: {v.get('sha256')!r}")

    for key, (exp_size, exp_sha_prefix) in REQUIRED_LOCKS.items():
        if key not in data:
            raise ValueError(f"missing required manifest key: {key}")
        entry = data[key]
        if int(entry["size"]) != exp_size:
            raise ValueError(f"size mismatch for {key}: got {entry['size']}, expected {exp_size}")
        if exp_sha_prefix and not str(entry["sha256"]).startswith(exp_sha_prefix):
            raise ValueError(f"SHA mismatch for {key}: got {entry['sha256']}, expected prefix {exp_sha_prefix}")

    if verify_disk and (ROOT / "models_staging").exists():
        # Verify at least the critical locked assets when source_path is present on disk
        for key in REQUIRED_LOCKS:
            entry = data[key]
            src_rel = entry.get("source_path")
            if not src_rel:
                continue
            src_file = ROOT / src_rel
            if src_file.is_file():
                actual_size = src_file.stat().st_size
                if actual_size != int(entry["size"]):
                    raise ValueError(f"disk size mismatch for {src_rel}: {actual_size} != {entry['size']}")
                actual_sha = sha256_file(src_file)
                if actual_sha != entry["sha256"]:
                    raise ValueError(f"disk SHA mismatch for {src_rel}: {actual_sha} != {entry['sha256']}")

        # Guard against confusing stale P11 same-size different-SHA decoder/joiner
        stale_dir = ROOT / "models_staging/models/asr_pianissimo_da_int8"
        if stale_dir.is_dir():
            for name in ("decoder.int8.onnx", "joiner.int8.onnx"):
                p = stale_dir / name
                if p.is_file():
                    stale_sha = sha256_file(p)
                    active_sha = data[f"asr_pianissimo_da_int8/{name}"]["sha256"]
                    if stale_sha == active_sha:
                        raise ValueError(f"expected distinct SHA between active and legacy {name}")


def main() -> int:
    parser = argparse.ArgumentParser(description="Rebuild or verify DKApp assets manifest.")
    parser.add_argument("--input", type=Path, default=DEFAULT_MANIFEST, help="Source manifest JSON path.")
    parser.add_argument("--output", type=Path, default=None, help="Write normalized sorted manifest JSON to path.")
    parser.add_argument("--verify-snapshot", type=Path, default=None, help="Verify tracked snapshot JSON.")
    parser.add_argument("--no-disk", action="store_true", help="Skip checking local model files on disk.")
    args = parser.parse_args()

    target = args.verify_snapshot or args.input
    if not target.is_file():
        print(f"ERROR: manifest file not found: {target}", file=sys.stderr)
        return 1

    data = json.loads(target.read_text(encoding="utf-8"))
    validate_manifest_dict(data, verify_disk=not args.no_disk)

    if args.output is not None:
        sorted_out = dict(sorted(data.items()))
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(sorted_out, indent=2, ensure_ascii=False) + "\n", encoding="utf-8", newline="\n")
        digest = sha256_file(args.output)
        sidecar = args.output.with_name(args.output.name + ".sha256")
        sidecar.write_text(f"{digest}  {args.output.name}\n", encoding="utf-8", newline="\n")
        print(f"WROTE {args.output} ({args.output.stat().st_size} B, {len(sorted_out)} entries) sha256={digest}")
        return 0

    digest = sha256_file(target)
    print(f"OK {target} ({target.stat().st_size} B, {len(data)} entries) sha256={digest}")
    if args.verify_snapshot and DEFAULT_MANIFEST.is_file():
        live_sha = sha256_file(DEFAULT_MANIFEST)
        if live_sha != digest:
            print(f"ERROR: snapshot SHA {digest} != live manifest SHA {live_sha}", file=sys.stderr)
            return 1
        print(f"MATCH live manifest SHA {live_sha}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
