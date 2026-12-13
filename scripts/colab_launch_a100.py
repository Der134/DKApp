#!/usr/bin/env python3
"""
DKApp P14 + P15 - Colab A100 (80GiB Ampere sm_80) One-Click Resumable Launcher.

Lives in `scripts/colab_launch_a100.py` inside https://github.com/Der134/DKApp.
All outputs stream continuously into `<sync_root>/a100_*` with fine-grained stage flags,
PyTorch CUDA wheel constraint protection, static `llama.cpp` caching, staged HF cache eviction
(preventing Colab SSD ENOSPC), and strict `.sha256` verification.
"""

from __future__ import annotations

import argparse
import importlib
import json
import os
import shutil
import subprocess
import sys
import time
import urllib.request
from typing import Any, Dict, List, Optional, Set, Tuple

GITHUB_REPO_URL = "https://github.com/Der134/DKApp.git"
LOCAL_REPO_DIR = "/content/DKApp"
DEFAULT_SYNC_ROOT = "/content/drive/MyDrive/dkapp_p14_p15_sync"

P14_DB_SHA256 = "c6f234ad67452ca8a70aa77a759f32ba7a1a3b84e333e900917e3077c9d6023c"
P14_DB_BYTES = 198_922_240
P14_DB_GZ_SHA256 = "94421c5733c790129cfc2cc359be7ede4e8b6cda85e7ac92ff28fc4224126e00"

P7_GGUF_URL = "https://huggingface.co/ggml-org/embeddinggemma-2-GGUF/resolve/main/embeddinggemma-2-Q8_0.gguf"
P7_GGUF_SHA256 = "2188ac1deca4b77dffefd603c2776a9d76d9d74ec01841392982ebb840b09135"
P7_GGUF_BYTES = 309_855_456

P11_ASSETS: Dict[str, Tuple[int, str]] = {
    "encoder.int8.onnx": (880_169_218, "a4049f39323e16636d0204ef9c6e5ccb535ad7bebb5d399045d4dfae935ab6b6"),
    "decoder.int8.onnx": (11_845_274, "0949d1753e9d945a82f67b6a98fec0ff84acb3a641556b1c1e1acb70bf681af6"),
    "joiner.int8.onnx": (6_355_277, "c0143316840cee98c5e0a94369580d062057e88d81d46687ad17a05f60336849"),
    "tokens.txt": (93_939, "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d"),
}

P8_BASELINE_GGUFS: Dict[str, Tuple[int, str]] = {
    "Hy-MT3-1.8B-DKApp-Q8_0.gguf": (1_908_529_824, "733c30887d6d71105b934626d52a0842b785f81e01b52a319248da1937a9d822"),
    "Hy-MT3-1.8B-DKApp-Q4_K_M.gguf": (1_133_082_048, "f040a4646a2810347625e55d818716c4a3f373fd5d3e0a30b439041a237e1696"),
}

A100_MODULE_PACKAGES: Dict[str, str] = {
    "vllm": "vllm",
    "peft": "peft",
    "datasets": "datasets",
    "accelerate": "accelerate",
    "sentence_transformers": "sentence-transformers>=6.1.0",
    "sentencepiece": "sentencepiece",
    "google.protobuf": "protobuf",
    "soundfile": "soundfile",
    "librosa": "librosa",
    "sherpa_onnx": "sherpa-onnx",
    "gguf": "gguf",
}


def _ensure_sync_mod_importable() -> Any:
    here = os.path.dirname(os.path.abspath(__file__))
    candidates = [here, os.path.join(here, "scripts"), os.path.join(LOCAL_REPO_DIR, "scripts")]
    for d in candidates:
        if os.path.isfile(os.path.join(d, "p14_p15_drive_sync.py")):
            if d not in sys.path:
                sys.path.insert(0, d)
            import p14_p15_drive_sync as sync_mod

            return sync_mod

    subprocess.run(
        ["git", "clone", "--depth", "1", "--recurse-submodules", "--shallow-submodules", GITHUB_REPO_URL, LOCAL_REPO_DIR],
        check=True,
    )
    scripts_dir = os.path.join(LOCAL_REPO_DIR, "scripts")
    sys.path.insert(0, scripts_dir)
    import p14_p15_drive_sync as sync_mod

    return sync_mod


def _download_with_retry(url: str, dst_part: str, ds: Any, expected_bytes: int, expected_sha: str) -> None:
    headers = {}
    hf_tok = os.environ.get("HF_TOKEN") or os.environ.get("HUGGING_FACE_HUB_TOKEN")
    if hf_tok:
        headers["Authorization"] = f"Bearer {hf_tok}"
    last_err: Optional[Exception] = None
    for attempt in range(3):
        try:
            req = urllib.request.Request(url, headers=headers)
            with urllib.request.urlopen(req, timeout=120.0) as resp, open(dst_part, "wb") as wf:
                shutil.copyfileobj(resp, wf, length=4 * 1024 * 1024)
                wf.flush()
                os.fsync(wf.fileno())
            if ds.verify_exact_file(dst_part, expected_bytes, expected_sha):
                return
            raise RuntimeError("Downloaded file size/SHA-256 mismatch")
        except Exception as exc:
            last_err = exc
            if os.path.exists(dst_part):
                os.remove(dst_part)
            time.sleep(min(6.0, 1.5 * (attempt + 1)))
    raise RuntimeError(f"Failed downloading {url} after 3 attempts: {last_err}") from last_err


def stage_p7_stock_gguf(sync_root: str, ds: Any, local_gguf: str = "/content/embeddinggemma-2-Q8_0.gguf") -> str:
    if ds.verify_exact_file(local_gguf, P7_GGUF_BYTES, P7_GGUF_SHA256):
        return local_gguf
    drive_copy = os.path.join(sync_root, "embeddinggemma-2-Q8_0.gguf")
    candidates = [drive_copy, "/content/drive/MyDrive/dkapp_p7_embeddings/embeddinggemma-2-Q8_0.gguf"]
    for c in candidates:
        if ds.verify_exact_file(c, P7_GGUF_BYTES, P7_GGUF_SHA256):
            print(f"[A100 P7 GGUF] Found verified copy at {c} -> staging {local_gguf}")
            ds.atomic_copy_file(c, local_gguf, write_sha256=False)
            return local_gguf
    print(f"[A100 P7 GGUF] Streaming official {P7_GGUF_URL} -> {local_gguf} ...")
    _download_with_retry(P7_GGUF_URL, local_gguf + ".part", ds, P7_GGUF_BYTES, P7_GGUF_SHA256)
    os.replace(local_gguf + ".part", local_gguf)
    # Mirror verified copy back to Drive sync folder so respawns skip re-downloading 310 MB
    ds.atomic_copy_file(local_gguf, drive_copy, write_sha256=True)
    return local_gguf


def stage_verified_asset_dir(
    asset_map: Dict[str, Tuple[int, str]],
    search_dirs: List[str],
    local_dir: str,
    label: str,
    ds: Any,
) -> str:
    os.makedirs(local_dir, exist_ok=True)
    for fname, (exp_b, exp_sha) in asset_map.items():
        dst = os.path.join(local_dir, fname)
        if ds.verify_exact_file(dst, exp_b, exp_sha):
            continue
        matched = next((os.path.join(sd, fname) for sd in search_dirs if ds.verify_exact_file(os.path.join(sd, fname), exp_b, exp_sha)), None)
        if matched is None:
            raise FileNotFoundError(
                f"未找到与 SHA-256 ({exp_sha[:12]}...) 匹配的 {label} 文件 {fname}！已搜索目录: {search_dirs}"
            )
        print(f"[A100 {label}] Verified {fname} ({exp_sha[:12]}...) -> {dst}")
        ds.atomic_copy_file(matched, dst, write_sha256=False)
    return local_dir


def parse_args(argv: Optional[List[str]] = None) -> argparse.Namespace:
    ap = argparse.ArgumentParser(description="DKApp Colab A100 80GiB Worker Orchestrator")
    ap.add_argument("--sync-root", default=DEFAULT_SYNC_ROOT)
    ap.add_argument("--repo-dir", default=LOCAL_REPO_DIR)
    ap.add_argument("--gemma-model", default="google/gemma-4-26B-A4B-it")
    ap.add_argument("--harrier-model", default="microsoft/harrier-oss-v1-27b")
    ap.add_argument("--reranker-model", default="Qwen/Qwen3-Reranker-8B")
    ap.add_argument("--embed-model", default="google/embeddinggemma-2")
    ap.add_argument("--metricx-model", default="google/metricx-24-hybrid-xxl-v2p6-bfloat16")
    ap.add_argument("--workers", type=int, default=20)
    ap.add_argument("--limit", type=int, default=0)
    ap.add_argument("--skip-p15", action="store_true")
    ap.add_argument("--p15-run-tag", default="")
    ap.add_argument("--allow-no-hf-token", action="store_true")
    ap.add_argument("--dry-run", action="store_true")
    return ap.parse_args(argv)


def resolve_p15_run_paths(sync_root: str, p15_run_tag: str = "") -> Dict[str, str]:
    raw_tag = (p15_run_tag or "").strip()
    if any(bad in raw_tag for bad in ("/", "\\", "..")):
        raise ValueError(f"Invalid --p15-run-tag {raw_tag!r}: must be a single path-safe identifier")
    tag = raw_tag if raw_tag else "p15"
    done_name = f"a100_{tag}_done.json"
    return {
        "tag": tag,
        "p15_done_flag_name": done_name,
        "p15_done_flag": os.path.join(sync_root, done_name),
        "mix_jsonl": os.path.join(sync_root, f"a100_{tag}_train_mix.jsonl"),
        "calib_txt": os.path.join(sync_root, f"a100_{tag}_imatrix_calib.txt"),
        "checkpoint_dir": os.path.join(sync_root, f"a100_{tag}_lora_ckpts"),
        "gguf_out_dir": os.path.join(sync_root, f"a100_{tag}_gguf_out"),
        "eval_report_json": os.path.join(sync_root, f"a100_{tag}_eval_ab_report.json"),
        "hf_out_dir": f"/content/{tag}_1p8b_out",
        "gguf_work_dir": f"/content/{tag}_gguf_work",
    }


def is_prepare_corpora_ready(
    ds: Any,
    *,
    clean_parallel_jsonl: str,
    ocr_pairs_jsonl: str,
    eval_clean_jsonl: str,
    eval_p11_jsonl: str,
    eval_p12_jsonl: str,
    audio_manifest_jsonl: str,
    audio_wav_dir: str,
) -> bool:
    """Returns True when all 6 prepare_corpora JSONLs pass .sha256 check and WAV dir has audio clips."""
    required = (
        clean_parallel_jsonl,
        ocr_pairs_jsonl,
        eval_clean_jsonl,
        eval_p11_jsonl,
        eval_p12_jsonl,
        audio_manifest_jsonl,
    )
    if not all(ds.verify_artifact_sha256(p) for p in required):
        return False
    if not os.path.isdir(audio_wav_dir):
        return False
    try:
        return any(fn.lower().endswith(".wav") for fn in os.listdir(audio_wav_dir))
    except OSError:
        return False


def _is_mbr_gold_ready(
    mbr_flag: str,
    mbr_jsonl: str,
    *,
    min_asr_rows: int = 1000,
    min_unique_ocr_ids: int = 2000,
) -> bool:
    if not (os.path.exists(mbr_flag) and os.path.exists(mbr_jsonl)):
        return False
    try:
        if os.path.getsize(mbr_jsonl) <= 0:
            return False
    except OSError:
        return False
    asr_rows = 0
    ocr_ids: Set[str] = set()
    try:
        with open(mbr_jsonl, "rb") as rf:
            for raw_line in rf:
                stripped = raw_line.strip()
                if not stripped:
                    continue
                try:
                    obj = json.loads(stripped.decode("utf-8"))
                except (UnicodeDecodeError, json.JSONDecodeError):
                    continue
                if not isinstance(obj, dict) or not obj.get("gold_translation"):
                    continue
                kind = obj.get("kind")
                if kind == "p11_asr_real":
                    asr_rows += 1
                elif kind == "p12_ocr_noise":
                    sid = str(obj.get("sample_id") or obj.get("noisy_src") or obj.get("clean_src") or "").strip()
                    if sid:
                        ocr_ids.add(sid)
    except OSError:
        return False
    return asr_rows >= int(min_asr_rows) and len(ocr_ids) >= int(min_unique_ocr_ids)


def main(argv: Optional[List[str]] = None) -> int:
    args = parse_args(argv)
    ds = _ensure_sync_mod_importable()
    p15_run_tag = (args.p15_run_tag or "").strip()
    p15_paths = resolve_p15_run_paths(args.sync_root, p15_run_tag)
    if args.dry_run:
        print("[A100 DRY-RUN] Orchestrator syntax & args OK:", vars(args), "p15_paths:", p15_paths)
        return 0
    ds.ensure_drive_mounted(args.sync_root)
    os.makedirs(args.sync_root, exist_ok=True)

    ds.ensure_hf_token(allow_missing=args.allow_no_hf_token)
    commit = ds.sync_github_repo(GITHUB_REPO_URL, args.repo_dir, with_submodules=True)
    if os.path.normcase(os.path.abspath(getattr(ds, "__file__", ""))).startswith(
        os.path.normcase(os.path.abspath(args.repo_dir))
    ):
        ds = importlib.reload(ds)
    ds.ensure_pip_packages(A100_MODULE_PACKAGES, min_transformers="5.6.0")

    local_db = ds.stage_verified_db_from_sync(
        args.sync_root,
        "/content/dk_lexicon_full_p14.db",
        expected_bytes=P14_DB_BYTES,
        expected_sha256=P14_DB_SHA256,
        expected_gz_sha256=P14_DB_GZ_SHA256,
    )
    stock_p7_gguf = stage_p7_stock_gguf(args.sync_root, ds)

    # Compile or restore static llama.cpp binaries inside third_party/llama.cpp/build/bin
    llama_src = os.path.join(args.repo_dir, "third_party/llama.cpp")
    llama_build = os.path.join(llama_src, "build")
    llama_bin_dir = ds.ensure_llama_cpp_bins(
        llama_src_dir=llama_src,
        build_dir=llama_build,
        cache_dir=os.path.join(args.sync_root, "llama_bin_cache"),
    )
    print(f"[A100 LLAMA.CPP] Static binaries ready at {llama_bin_dir}")

    # Belt-and-suspenders: export llama_bin_dir on LD_LIBRARY_PATH for subprocess invocations
    child_env = os.environ.copy()
    child_env["LD_LIBRARY_PATH"] = f"{llama_bin_dir}:{child_env.get('LD_LIBRARY_PATH', '')}".rstrip(":")

    scripts_dir = os.path.join(args.repo_dir, "scripts")
    p14_script = os.path.join(scripts_dir, "p14_a100_embed_pipeline.py")
    p15_script = os.path.join(scripts_dir, "p15_g4_a100_mt_distill.py")
    a100_concepts_jsonl = os.path.join(args.sync_root, "a100_p14_da_en_concepts.jsonl")
    g4_concepts_jsonl = os.path.join(args.sync_root, "g4_p14_zh_concepts.jsonl")
    eval_clean_jsonl = os.path.join(args.sync_root, "a100_p15_eval_clean.jsonl")
    eval_p11_jsonl = os.path.join(args.sync_root, "a100_p15_eval_p11_coral.jsonl")
    eval_p12_jsonl = os.path.join(args.sync_root, "a100_p15_eval_p12_wild.jsonl")
    clean_parallel_jsonl = os.path.join(args.sync_root, "a100_p15_clean_parallel.jsonl")
    ocr_pairs_jsonl = os.path.join(args.sync_root, "a100_p15_ocr_pairs.jsonl")
    audio_wav_dir = "/content/p15_audio_wavs"
    audio_manifest_jsonl = "/content/p15_audio_manifest.jsonl"

    ds.print_disk_usage("A100 INITIAL")

    # Step 1: P15 corpus prep + frozen P11 ASR harvest (also fills noisy_src in eval_p11_jsonl!)
    harvest_flag = os.path.join(args.sync_root, "a100_p15_harvest_done.json")
    if not args.skip_p15 and (args.limit > 0 or not os.path.exists(harvest_flag)):
        p11_dir = stage_verified_asset_dir(
            P11_ASSETS,
            [
                os.path.join(args.sync_root, "asr_pianissimo_da_int8"),
                "/content/drive/MyDrive/dkapp_p11_asr_pianissimo_large/asr_pianissimo_da_int8",
            ],
            "/content/asr_pianissimo_da_int8",
            "P11 ASR",
            ds,
        )
        if args.limit == 0 and is_prepare_corpora_ready(
            ds,
            clean_parallel_jsonl=clean_parallel_jsonl,
            ocr_pairs_jsonl=ocr_pairs_jsonl,
            eval_clean_jsonl=eval_clean_jsonl,
            eval_p11_jsonl=eval_p11_jsonl,
            eval_p12_jsonl=eval_p12_jsonl,
            audio_manifest_jsonl=audio_manifest_jsonl,
            audio_wav_dir=audio_wav_dir,
        ):
            print("[A100 SKIP prepare_corpora] Verified local WAVs + corpus JSONLs already present; resuming a100_harvest_p11 directly.")
        else:
            subprocess.run(
                [
                    sys.executable,
                    p15_script,
                    "--stage",
                    "prepare_corpora",
                    "--sync-root",
                    args.sync_root,
                    "--writer-id",
                    "a100",
                    "--db-path",
                    local_db,
                    "--clean-parallel-jsonl",
                    clean_parallel_jsonl,
                    "--ocr-pairs-jsonl",
                    ocr_pairs_jsonl,
                    "--eval-clean-jsonl",
                    eval_clean_jsonl,
                    "--eval-p11-jsonl",
                    eval_p11_jsonl,
                    "--eval-p12-jsonl",
                    eval_p12_jsonl,
                    "--audio-manifest-jsonl",
                    audio_manifest_jsonl,
                    "--audio-out-dir",
                    audio_wav_dir,
                ],
                env=child_env,
                check=True,
            )
        harvest_cmd = [
            sys.executable,
            p15_script,
            "--stage",
            "a100_harvest_p11",
            "--sync-root",
            args.sync_root,
            "--writer-id",
            "a100",
            "--p11-dir",
            p11_dir,
            "--audio-manifest-jsonl",
            audio_manifest_jsonl,
            "--ocr-pairs-jsonl",
            ocr_pairs_jsonl,
            "--eval-p11-jsonl",
            eval_p11_jsonl,
        ]
        if args.limit > 0:
            harvest_cmd.extend(["--limit", str(args.limit)])
        subprocess.run(harvest_cmd, env=child_env, check=True)
        ds.write_done_flag(
            args.sync_root,
            "a100",
            "a100_p15_harvest_done.json",
            {"commit": commit, "ts": time.time()},
            limit=args.limit,
        )
        # Safe to delete raw WAV clips once both train + eval_p11 are transcribed to JSONL
        ds.evict_local_path(audio_wav_dir, "P15 WAVS")
        ds.evict_local_path("/content/asr_pianissimo_da_int8", "P11 ONNX TMP")

    # Step 2: Single Gemma-4-26B-A4B-it vLLM session for P14 concepts + P15 DA->EN gold
    gemma_p14_flag = os.path.join(args.sync_root, "a100_p14_gemma_done.json")
    gemma_p15_flag = os.path.join(args.sync_root, "a100_p15_da_en_done.json")
    need_gemma_p14 = args.limit > 0 or not os.path.exists(gemma_p14_flag)
    need_gemma_p15 = (not args.skip_p15) and (args.limit > 0 or not os.path.exists(gemma_p15_flag))

    if need_gemma_p14 or need_gemma_p15:
        gemma_srv = ds.VllmServerGuard(
            args.gemma_model,
            port=8001,
            log_prefix="vllm_a100",
            gpu_memory_utilization=0.85,
            extra_args=["--language-model-only"],
        )
        use_vllm = gemma_srv.start()
        if not use_vllm:
            # Fallback to --limit-mm-per-prompt in case an image/audio flag variant is needed
            gemma_srv = ds.VllmServerGuard(
                args.gemma_model,
                port=8001,
                log_prefix="vllm_a100_fallback",
                gpu_memory_utilization=0.85,
                extra_args=["--limit-mm-per-prompt", '{"image": 0, "video": 0, "audio": 0}'],
            )
            use_vllm = gemma_srv.start()

        backend = "vllm" if use_vllm else "transformers"
        try:
            if need_gemma_p14:
                cmd_g4c = [
                    sys.executable,
                    p14_script,
                    "--stage",
                    "gemma4_concepts",
                    "--sync-root",
                    args.sync_root,
                    "--writer-id",
                    "a100",
                    "--db-path",
                    local_db,
                    "--a100-concepts-jsonl",
                    a100_concepts_jsonl,
                    "--teacher-model",
                    args.gemma_model,
                    "--concept-backend",
                    backend,
                    "--vllm-endpoint",
                    "http://127.0.0.1:8001",
                    "--workers",
                    str(args.workers),
                ]
                if args.limit > 0:
                    cmd_g4c.extend(["--limit", str(args.limit)])
                subprocess.run(cmd_g4c, env=child_env, check=True)
                ds.write_done_flag(
                    args.sync_root,
                    "a100",
                    "a100_p14_gemma_done.json",
                    {"commit": commit, "model": args.gemma_model, "backend": backend},
                    limit=args.limit,
                )

            if need_gemma_p15:
                cmd_da_en = [
                    sys.executable,
                    p15_script,
                    "--stage",
                    "a100_teacher_da_en",
                    "--sync-root",
                    args.sync_root,
                    "--writer-id",
                    "a100",
                    "--a100-teacher-model",
                    args.gemma_model,
                    "--teacher-backend",
                    backend,
                    "--a100-endpoint",
                    "http://127.0.0.1:8001",
                    "--workers",
                    str(args.workers),
                ]
                if args.limit > 0:
                    cmd_da_en.extend(["--limit", str(args.limit)])
                subprocess.run(cmd_da_en, env=child_env, check=True)
                ds.write_done_flag(
                    args.sync_root,
                    "a100",
                    "a100_p15_da_en_done.json",
                    {"commit": commit, "model": args.gemma_model, "backend": backend},
                    limit=args.limit,
                )
        finally:
            gemma_srv.stop()
        ds.evict_hf_model_cache(args.gemma_model)
    else:
        print("[A100 SKIP STEP 2] Gemma-4 P14 & P15 teacher flags already present.")

    # Step 3: Wait for G4 P14 ZH concepts -> Harrier-27B + Qwen3-Reranker-8B -> B1 -> B2 LoRA -> Blind Gate
    p14_done_flag = os.path.join(args.sync_root, "a100_p14_done.json")
    if args.limit > 0 or not os.path.exists(p14_done_flag):
        ds.wait_for_peer_file(os.path.join(args.sync_root, "g4_p14_done.json"), "G4 P14 Chinese concepts flag")

        b1_emb = os.path.join(args.sync_root, "a100_dk_lexicon_da_256d_v2_baseline.emb")
        b2_emb = os.path.join(args.sync_root, "a100_dk_lexicon_da_256d_v2_b2.emb")
        b2_gguf = os.path.join(args.sync_root, "a100_embeddinggemma-2-DKApp-P14-B2-Q8_0.gguf")
        blind_jsonl = os.path.join(args.sync_root, "a100_p14_blind_100.jsonl")
        pairs_jsonl = os.path.join(args.sync_root, "a100_p14_train_pairs.jsonl")
        pairs_flag = os.path.join(args.sync_root, "a100_p14_pairs_done.json")

        if args.limit > 0 or not (os.path.exists(pairs_flag) and ds.verify_artifact_sha256(pairs_jsonl)):
            ds.run_logged_subprocess(
                [
                    sys.executable,
                    p14_script,
                    "--stage",
                    "build_pairs_and_blind",
                    "--sync-root",
                    args.sync_root,
                    "--writer-id",
                    "a100",
                    "--db-path",
                    local_db,
                    "--g4-concepts-jsonl",
                    g4_concepts_jsonl,
                    "--a100-concepts-jsonl",
                    a100_concepts_jsonl,
                    "--harrier-model",
                    args.harrier_model,
                    "--reranker-model",
                    args.reranker_model,
                    "--harrier-shard-dir",
                    os.path.join(args.sync_root, "a100_harrier_shards"),
                    "--blind-eval-jsonl",
                    blind_jsonl,
                    "--train-pairs-jsonl",
                    pairs_jsonl,
                ],
                env=child_env,
            )
            ds.write_done_flag(
                args.sync_root,
                "a100",
                "a100_p14_pairs_done.json",
                {"commit": commit, "ts": time.time()},
                limit=args.limit,
            )
            # Evict 54GB Harrier + 16GB Reranker (~70 GiB freed!) before B1/B2 & MetricX
            ds.evict_hf_model_cache(args.harrier_model)
            ds.evict_hf_model_cache(args.reranker_model)

        ds.run_logged_subprocess(
            [
                sys.executable,
                p14_script,
                "--stage",
                "build_baseline_b1",
                "--sync-root",
                args.sync_root,
                "--writer-id",
                "a100",
                "--db-path",
                local_db,
                "--embed-model",
                args.embed_model,
                "--g4-concepts-jsonl",
                g4_concepts_jsonl,
                "--a100-concepts-jsonl",
                a100_concepts_jsonl,
                "--gguf-path",
                stock_p7_gguf,
                "--expected-gguf-sha256",
                P7_GGUF_SHA256,
                "--llama-cpp-bin-dir",
                llama_bin_dir,
                "--output-emb",
                b1_emb,
            ],
            env=child_env,
        )

        ds.run_logged_subprocess(
            [
                sys.executable,
                p14_script,
                "--stage",
                "train_lora_b2",
                "--sync-root",
                args.sync_root,
                "--writer-id",
                "a100",
                "--db-path",
                local_db,
                "--embed-model",
                args.embed_model,
                "--g4-concepts-jsonl",
                g4_concepts_jsonl,
                "--a100-concepts-jsonl",
                a100_concepts_jsonl,
                "--train-pairs-jsonl",
                pairs_jsonl,
                "--llama-cpp-bin-dir",
                llama_bin_dir,
                "--checkpoint-dir",
                os.path.join(args.sync_root, "a100_p14_lora_ckpts"),
                "--lora-out-dir",
                "/content/p14_b2_merged_hf",
                "--candidate-gguf",
                b2_gguf,
                "--candidate-emb",
                b2_emb,
            ],
            env=child_env,
        )

        ds.run_logged_subprocess(
            [
                sys.executable,
                p14_script,
                "--stage",
                "eval_ab",
                "--sync-root",
                args.sync_root,
                "--writer-id",
                "a100",
                "--blind-eval-jsonl",
                blind_jsonl,
                "--baseline-emb",
                b1_emb,
                "--candidate-emb",
                b2_emb,
                "--baseline-gguf",
                stock_p7_gguf,
                "--candidate-gguf",
                b2_gguf,
                "--llama-cpp-bin-dir",
                llama_bin_dir,
                "--eval-report-json",
                os.path.join(args.sync_root, "a100_p14_eval_ab_report.json"),
            ],
            env=child_env,
        )
        ds.write_done_flag(
            args.sync_root,
            "a100",
            "a100_p14_done.json",
            {"commit": commit, "ts": time.time()},
            limit=args.limit,
        )
        ds.evict_hf_model_cache(args.embed_model)
        ds.evict_local_path("/content/p14_b2_merged_hf", "P14 MERGED HF")
    else:
        print("[A100 SKIP STEP 3] a100_p14_done.json already present.")

    # Step 4: Wait for G4 P15 teachers -> MetricX-24 QE+MBR -> Mix -> 1.8B LoRA + GGUF -> Blind Gate
    p15_done_flag = p15_paths["p15_done_flag"]
    if (not args.skip_p15) and (args.limit > 0 or not os.path.exists(p15_done_flag)):
        ds.wait_for_peer_file(
            os.path.join(args.sync_root, "g4_p15_done.json"),
            "G4 P15 Hy-MT3-30B-A3B completion flag",
        )
        p8_base_dir = stage_verified_asset_dir(
            P8_BASELINE_GGUFS,
            [
                os.path.join(args.sync_root, "p8_baseline_gguf"),
                "/content/drive/MyDrive/dkapp_p8_hymt3_denmark",
            ],
            "/content/p8_baseline_gguf",
            "P8 GGUF",
            ds,
        )
        gguf_out_dir = p15_paths["gguf_out_dir"]
        mbr_flag = os.path.join(args.sync_root, "a100_p15_mbr_done.json")
        mbr_jsonl = os.path.join(args.sync_root, "a100_p15_mbr_gold.jsonl")

        if args.limit > 0 or not _is_mbr_gold_ready(mbr_flag, mbr_jsonl):
            if args.limit == 0 and os.path.exists(mbr_flag):
                print(
                    f"[A100 P15 MBR BACKFILL] {mbr_flag} exists but {mbr_jsonl} lacks sufficient "
                    "ASR/OCR coverage; running incremental qe_mbr_filter OCR backfill.",
                    flush=True,
                )
            ds.run_logged_subprocess(
                [
                    sys.executable,
                    p15_script,
                    "--stage",
                    "qe_mbr_filter",
                    "--sync-root",
                    args.sync_root,
                    "--writer-id",
                    "a100",
                    "--metricx-model",
                    args.metricx_model,
                    "--max-ocr-metricx",
                    "12.0",
                    "--min-ocr-mbr-unique-ids",
                    "2200",
                ],
                env=child_env,
            )
            ds.write_done_flag(
                args.sync_root,
                "a100",
                "a100_p15_mbr_done.json",
                {"commit": commit, "ts": time.time()},
                limit=args.limit,
            )

        mix_jsonl = p15_paths["mix_jsonl"]
        calib_txt = p15_paths["calib_txt"]
        build_mix_cmd = [
            sys.executable,
            p15_script,
            "--stage",
            "a100_build_mix",
            "--sync-root",
            args.sync_root,
            "--writer-id",
            "a100",
            "--clean-parallel-jsonl",
            clean_parallel_jsonl,
            "--mbr-gold-jsonl",
            mbr_jsonl,
            "--mix-jsonl",
            mix_jsonl,
            "--imatrix-calib-txt",
            calib_txt,
        ]
        if p15_run_tag:
            build_mix_cmd.extend(
                [
                    "--db-path",
                    local_db,
                    "--total-samples",
                    "40000",
                    "--clean-ratio",
                    "0.70",
                    "--asr-ratio",
                    "0.20",
                    "--max-asr-cer",
                    "0.35",
                    "--max-asr-mix-metricx",
                    "2.2",
                ]
            )
        ds.run_logged_subprocess(build_mix_cmd, env=child_env)

        hf_out_dir = p15_paths["hf_out_dir"]
        gguf_work_dir = p15_paths["gguf_work_dir"]
        train_cmd = [
            sys.executable,
            p15_script,
            "--stage",
            "a100_train_1p8b",
            "--sync-root",
            args.sync_root,
            "--writer-id",
            "a100",
            "--mix-jsonl",
            mix_jsonl,
            "--checkpoint-dir",
            p15_paths["checkpoint_dir"],
            "--hf-out-dir",
            hf_out_dir,
            "--gguf-out-dir",
            gguf_out_dir,
            "--gguf-work-dir",
            gguf_work_dir,
            "--llama-cpp-bin-dir",
            llama_bin_dir,
            "--imatrix-calib-txt",
            calib_txt,
        ]
        if p15_run_tag:
            train_cmd.extend(
                [
                    "--epochs",
                    "1",
                    "--lr",
                    "5e-5",
                    "--lora-r",
                    "16",
                    "--lora-alpha",
                    "32",
                    "--warmup-steps",
                    "75",
                ]
            )
        ds.run_logged_subprocess(train_cmd, env=child_env)
        ds.evict_hf_model_cache("tencent/Hy-MT3-1.8B")
        ds.evict_local_path(hf_out_dir, f"{p15_paths['tag'].upper()} MERGED HF")
        ds.evict_local_path(gguf_work_dir, f"{p15_paths['tag'].upper()} GGUF WORK")

        ds.run_logged_subprocess(
            [
                sys.executable,
                p15_script,
                "--stage",
                "eval_ab_1p8b",
                "--sync-root",
                args.sync_root,
                "--writer-id",
                "a100",
                "--gguf-out-dir",
                gguf_out_dir,
                "--baseline-gguf-dir",
                p8_base_dir,
                "--llama-cpp-bin-dir",
                llama_bin_dir,
                "--metricx-model",
                args.metricx_model,
                "--eval-clean-jsonl",
                eval_clean_jsonl,
                "--eval-p11-jsonl",
                eval_p11_jsonl,
                "--eval-p12-jsonl",
                eval_p12_jsonl,
                "--eval-report-json",
                p15_paths["eval_report_json"],
            ],
            env=child_env,
        )
        ds.evict_hf_model_cache(args.metricx_model)
        ds.write_done_flag(
            args.sync_root,
            "a100",
            p15_paths["p15_done_flag_name"],
            {"commit": commit, "ts": time.time(), "run_tag": p15_paths["tag"]},
            limit=args.limit,
        )
    elif not args.skip_p15:
        print(f"[A100 SKIP STEP 4] {p15_paths['p15_done_flag_name']} already present.")

    print("[A100 ALL DONE] P14 + P15 deliverables & A/B reports verified in", args.sync_root)
    return 0


if __name__ == "__main__":
    sys.exit(main())
