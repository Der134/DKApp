#!/usr/bin/env python3
"""
DKApp Milestone P18 (Phase 2-4) — NVMe-Staged, Resumable Surgical Evaluation & GGUF Pipeline.

Key invariants enforced at runtime:
  - Imports `dkapp_p8_2_g4_surgical` read-only from Drive after verifying exact SHA-256 (`b9ed1b6b...`).
  - Stages all immutable inputs once to `/content/dkapp_p18_work/staged_inputs/` with SHA-256 checks.
  - Writes outputs locally first, verifies SHA-256, and atomically copies to `MyDrive/dkapp_p18_surgical/`.
  - Never mutates `dkapp_p16_ocr_real/`, `dkapp_p8_1_surgical/`, `dkapp_p8_2_surgical/`, or P14/P8 read-only files.
  - Enforces Human Gate #1 (10-image OCR GT), Human Gate #2 (Worst-10 QE + Random-10 Gemini refs),
    Phase 4a circuit breaker (0/7 meltdown), and COMET-vs-MetricX conflict stop.
"""

from __future__ import annotations

import argparse
import gc
import gzip
import hashlib
import importlib
import json
import math
import os
import random
import re
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.request
from collections import Counter
from pathlib import Path
from typing import Any, Dict, List, Mapping, Optional, Sequence, Set, Tuple

import numpy as np

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if SCRIPT_DIR not in sys.path:
    sys.path.insert(0, SCRIPT_DIR)

import p18_common as p18c  # noqa: E402

GITHUB_REPO_URL = "https://github.com/Der134/DKApp.git"
LOCAL_REPO_DIR = "/content/DKApp"
DEFAULT_WORK_DIR = "/content/dkapp_p18_work"
DEFAULT_SAVE_DIR = "/content/drive/MyDrive/dkapp_p18_surgical"
DEFAULT_P8_DIR = "/content/drive/MyDrive/dkapp_p8_hymt3_denmark"
DEFAULT_P81_DIR = "/content/drive/MyDrive/dkapp_p8_1_surgical"
DEFAULT_P82_DIR = "/content/drive/MyDrive/dkapp_p8_2_surgical"
DEFAULT_P15_DIR = "/content/drive/MyDrive/dkapp_p14_p15_sync"
DEFAULT_P16_DIR = "/content/drive/MyDrive/dkapp_p16_ocr_real"

STUDENT_REPO = "tencent/Hy-MT3-1.8B"
METRICX_MODEL_ID = "google/metricx-24-hybrid-xxl-v2p6-bfloat16"
QWEN_VISION_MODEL = "Qwen/Qwen3.8-27B"
GEMMA_VISION_MODEL = "google/gemma-4-31B-it"

HY_BOS_ID = 120000
HY_PAD_ID = 120002
HY_USER_ID = 120006
HY_ASSISTANT_ID = 120007
HY_EOS_ID = 120020

ALL_STAGES: Tuple[str, ...] = (
    "stage_inputs",
    "phase2_tail",
    "phase2_sanity",
    "phase3_fetch",
    "phase3_restore_images",
    "phase3_vision_gt",
    "phase3_freeze_ocr_and_refs",
    "phase3_lock_dataset",
    "phase4a_sweep",
    "phase4b_export_and_verify",
)


def _log(msg: str) -> None:
    print(f"[{time.strftime('%Y-%m-%d %H:%M:%S')}] {msg}", flush=True)


def _atomic_write_bytes(path: Path, data: bytes, *, write_sha256: bool = True) -> str:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = Path(str(path) + ".part")
    with open(tmp, "wb") as wf:
        wf.write(data)
        wf.flush()
        os.fsync(wf.fileno())
    os.replace(tmp, path)
    sha = hashlib.sha256(data).hexdigest().lower()
    if write_sha256:
        sc = Path(str(path) + ".sha256")
        sc_tmp = Path(str(sc) + ".part")
        with open(sc_tmp, "wb") as sf:
            sf.write(f"{sha}  {path.name}\n".encode("utf-8"))
            sf.flush()
            os.fsync(sf.fileno())
        os.replace(sc_tmp, sc)
    return sha


def _atomic_write_json(path: Path, obj: Any, *, write_sha256: bool = True) -> str:
    return _atomic_write_bytes(
        path,
        (json.dumps(obj, ensure_ascii=False, indent=2) + "\n").encode("utf-8"),
        write_sha256=write_sha256,
    )


def _atomic_write_jsonl(path: Path, rows: Sequence[Mapping[str, Any]], *, write_sha256: bool = True) -> str:
    txt = "\n".join(json.dumps(r, ensure_ascii=False) for r in rows) + ("\n" if rows else "")
    return _atomic_write_bytes(path, txt.encode("utf-8"), write_sha256=write_sha256)


def _atomic_copy_to_drive(src_local: Path, dst_drive: Path, *, write_sha256: bool = True) -> str:
    if not src_local.is_file():
        raise RuntimeError(f"Missing local artifact to copy: {src_local}")
    src_sha = p18c.compute_file_sha256(src_local)
    dst_drive.parent.mkdir(parents=True, exist_ok=True)
    tmp = Path(str(dst_drive) + ".part")
    shutil.copyfile(src_local, tmp)
    with open(tmp, "rb+") as fh:
        fh.flush()
        os.fsync(fh.fileno())
    os.replace(tmp, dst_drive)
    p18c.verify_file_sha256(dst_drive, src_sha, expected_bytes=src_local.stat().st_size)
    if write_sha256:
        sc = Path(str(dst_drive) + ".sha256")
        sc_tmp = Path(str(sc) + ".part")
        sc_tmp.write_text(f"{src_sha}  {dst_drive.name}\n", encoding="utf-8")
        os.replace(sc_tmp, sc)
    return src_sha


def _stage_file_once(src: Path, dst: Path, *, expected_sha: Optional[str] = None, expected_bytes: Optional[int] = None, prefix_only: bool = False) -> Path:
    if not src.is_file():
        raise RuntimeError(f"Missing required Drive input: {src}")
    dst.parent.mkdir(parents=True, exist_ok=True)
    if dst.is_file():
        if expected_sha:
            try:
                p18c.verify_file_sha256(dst, expected_sha, prefix_only=prefix_only, expected_bytes=expected_bytes)
                return dst
            except RuntimeError:
                pass
        elif dst.stat().st_size == src.stat().st_size:
            return dst
    tmp = Path(str(dst) + ".part")
    shutil.copyfile(src, tmp)
    os.replace(tmp, dst)
    if expected_sha:
        p18c.verify_file_sha256(dst, expected_sha, prefix_only=prefix_only, expected_bytes=expected_bytes)
    return dst


def _load_jsonl(path: Path) -> List[Dict[str, Any]]:
    out: List[Dict[str, Any]] = []
    with open(path, "r", encoding="utf-8") as rf:
        for ln in rf:
            ln = ln.strip()
            if ln:
                out.append(json.loads(ln))
    return out


def _assert_isolated_save_dir(save_dir: Path) -> None:
    s = str(save_dir)
    for forbidden in ("dkapp_p16_ocr_real", "dkapp_p8_1_surgical", "dkapp_p8_2_surgical", "dkapp_p8_hymt3_denmark"):
        if forbidden in s:
            raise RuntimeError(f"Refusing to write inside protected directory {forbidden}: {save_dir}")


def _import_repo_and_readonly_p82(repo_dir: str, p82_dir: Path) -> Tuple[Any, Any, Any, Any]:
    p82_script = p82_dir / "dkapp_p8_2_g4_surgical.py"
    p18c.verify_file_sha256(p82_script, p18c.P82_SCRIPT_SHA256)
    repo_abs = os.path.abspath(repo_dir)
    scripts_dir = os.path.join(repo_abs, "scripts")
    for p in (scripts_dir, str(p82_dir)):
        if p not in sys.path:
            sys.path.insert(0, p)
    import p17_mt_eval_fixes as mtf
    import p16_ocr_common as p16
    import p16_prepare_ocr_dataset as p16_prep
    import dkapp_p8_2_g4_surgical as p82

    mtf_reloaded = importlib.reload(mtf)
    p18c.verify_file_sha256(Path(scripts_dir) / "p17_mt_eval_fixes.py", p18c.P17_MT_EVAL_FIXES_SHA256)
    if dict(mtf_reloaded.DEFAULT_LENIENT_SYNONYMS) != p18c.FROZEN_LENIENT_SYNONYMS:
        raise RuntimeError(
            "p17_mt_eval_fixes.DEFAULT_LENIENT_SYNONYMS diverged from p18_common.FROZEN_LENIENT_SYNONYMS!"
        )

    return (
        mtf_reloaded,
        importlib.reload(p16),
        importlib.reload(p16_prep),
        importlib.reload(p82),
    )


# ---------------------------------------------------------------------------
# Stage 1 (VM): Stage Immutable Inputs to Local NVMe
# ---------------------------------------------------------------------------

def stage_inputs(args: argparse.Namespace) -> Dict[str, Path]:
    work_dir = Path(args.work_dir)
    nvme = work_dir / "staged_inputs"
    nvme.mkdir(parents=True, exist_ok=True)
    p8_dir = Path(args.p8_dir)
    p81_dir = Path(args.p81_dir)
    p82_dir = Path(args.p82_dir)
    p15_dir = Path(args.p15_dir)
    p16_dir = Path(args.p16_dir)

    _log("[STAGE_INPUTS] Verifying & copying immutable assets from Drive -> NVMe ...")
    p18c.verify_file_sha256(p82_dir / "dkapp_p8_2_g4_surgical.py", p18c.P82_SCRIPT_SHA256)

    # P14 Lexicon DB (.db or .db.gz)
    lex_local = nvme / "dk_lexicon_full_p14.db"
    if not lex_local.is_file():
        db_direct = p15_dir / "dk_lexicon_full_p14.db"
        db_gz = p15_dir / "dk_lexicon_full_p14.db.gz"
        if db_direct.is_file():
            _stage_file_once(db_direct, lex_local, expected_sha=p18c.P14_LEXICON_DB_SHA256, expected_bytes=p18c.P14_LEXICON_DB_BYTES)
        elif db_gz.is_file():
            gz_local = _stage_file_once(db_gz, nvme / "dk_lexicon_full_p14.db.gz")
            part = Path(str(lex_local) + ".part")
            with gzip.open(gz_local, "rb") as gz, open(part, "wb") as wf:
                shutil.copyfileobj(gz, wf, length=4 * 1024 * 1024)
            os.replace(part, lex_local)
        else:
            raise RuntimeError(f"Missing P14 lexicon DB in {p15_dir}")
    p18c.verify_file_sha256(lex_local, p18c.P14_LEXICON_DB_SHA256, expected_bytes=p18c.P14_LEXICON_DB_BYTES)

    aux_local = _stage_file_once(
        p15_dir / "dk_ocr_aux.db",
        nvme / "dk_ocr_aux.db",
        expected_sha=p18c.P4_AUX_DB_SHA256,
        expected_bytes=p18c.P4_AUX_DB_BYTES,
    )

    emb_drive = p15_dir / "a100_dk_lexicon_da_256d_v2_b2.emb"
    if emb_drive.is_file():
        _stage_file_once(emb_drive, nvme / "a100_dk_lexicon_da_256d_v2_b2.emb", expected_sha=p18c.P14_EMB_SHA256, expected_bytes=p18c.P14_EMB_BYTES)

    # Online P8 3-tier GGUFs
    staged_p8: Dict[str, Path] = {}
    for tier, spec in p18c.P8_ONLINE_BASELINE_MANIFEST.items():
        staged_p8[f"p8_{tier}"] = _stage_file_once(
            p8_dir / spec["filename"],
            nvme / "p8_baseline" / spec["filename"],
            expected_sha=spec["sha256"],
            expected_bytes=spec["bytes"],
        )

    # P16 OCR GGUF + mmproj + manifests
    for fname in ("Xiaomi-OCR-0-DKApp-P16.Q5_K_M.gguf", "Xiaomi-OCR-0-DKApp-P16.mmproj-q8_0.gguf"):
        _stage_file_once(p16_dir / "exports" / fname, nvme / "p16_exports" / fname)
    for fname in ("eval_p16_wild.tar", "eval_p16_gt_locked.json", "p16_train_manifest.jsonl"):
        _stage_file_once(p16_dir / fname, nvme / "p16_meta" / fname)

    # P8.1 / P8.2 checkpoints & train/eval artifacts
    for tag, src_dir in (("p81", p81_dir), ("p82", p82_dir)):
        ckpt_dir = src_dir / "checkpoints"
        ckpts = sorted(ckpt_dir.glob("lora_step_*.pt"))
        if not ckpts:
            raise RuntimeError(f"Missing LoRA checkpoints in {ckpt_dir}")
        latest = ckpts[-1]
        _stage_file_once(latest, nvme / tag / latest.name)

    for rel_src, dst_rel in (
        (p81_dir / "p8_1_train_mix.jsonl", "p81/p8_1_train_mix.jsonl"),
        (p81_dir / "p8_1_bf16_holdout160_eval.json", "p81/p8_1_bf16_holdout160_eval.json"),
        (p81_dir / "p8_1_loss_history.json", "p81/p8_1_loss_history.json"),
        (p81_dir / "dkapp_p8_1_g4_surgical.py", "p81/dkapp_p8_1_g4_surgical.py"),
        (p82_dir / "p8_2_train_mix.jsonl", "p82/p8_2_train_mix.jsonl"),
        (p82_dir / "p8_2_bf16_holdout160_eval.json", "p82/p8_2_bf16_holdout160_eval.json"),
        (p82_dir / "p8_2_loss_history.json", "p82/p8_2_loss_history.json"),
        (p82_dir / "p8_2_holdout_160.json", "p82/p8_2_holdout_160.json"),
        (p82_dir / "p8_2_eval_clean_pure.jsonl", "p82/p8_2_eval_clean_pure.jsonl"),
        (p82_dir / "p8_2_eval_p11_aligned.jsonl", "p82/p8_2_eval_p11_aligned.jsonl"),
        (p82_dir / "p8_2_baseline_seen_keys.json", "p82/p8_2_baseline_seen_keys.json"),
        (p15_dir / "a100_p15_eval_p12_wild.jsonl", "p15/a100_p15_eval_p12_wild.jsonl"),
    ):
        _stage_file_once(rel_src, nvme / dst_rel)

    _log("[STAGE_INPUTS] All Drive inputs verified and staged on NVMe.")
    return {"nvme": nvme, "lex_db": lex_local, "aux_db": aux_local, **staged_p8}


# ---------------------------------------------------------------------------
# Phase 2: Tail-Step Resume + FP32 Soup Sanity Gate
# ---------------------------------------------------------------------------

def _inspect_p81_hyperparams(p81_script: Path) -> Dict[str, Any]:
    txt = p81_script.read_text(encoding="utf-8")
    def _m(pat: str, default: Any, cast: Any = float) -> Any:
        m = re.search(pat, txt)
        return cast(m.group(1)) if m else default

    return {
        "epochs": _m(r"epochs:\s*int\s*=\s*(\d+)", 2, int),
        "batch_size": _m(r"batch_size:\s*int\s*=\s*(\d+)", 64, int),
        "lr": _m(r"lr:\s*float\s*=\s*([0-9.eE+-]+)", 5.5e-5, float),
        "lora_r": _m(r"lora_r:\s*int\s*=\s*(\d+)", 64, int),
        "max_seq_len": _m(r"max_seq_len:\s*int\s*=\s*(\d+)", 384, int),
        "rng_base": _m(r"random\.Random\((\d+)\s*\+\s*ep\s*\*\s*97\)", 2028, int),
        "jitter": _m(r"rng_ep\.randint\(-(\d+),", 10, int),
        "cosine_floor": _m(r"return\s+(0\.\d+)\s*\+\s*(?:0\.\d+)\s*\*\s*0\.5\s*\*\s*\(1\.0\s*\+\s*math\.cos", 0.08, float),
    }


def _finish_tail_steps(
    *,
    tag: str,
    p82: Any,
    orig_hf_dir: Path,
    train_mix_path: Path,
    resume_ckpt: Path,
    hist_loss_path: Path,
    out_ckpt_local: Path,
    out_ckpt_drive: Path,
    hp: Mapping[str, Any],
) -> Path:
    if out_ckpt_drive.is_file() and Path(str(out_ckpt_drive) + ".sha256").is_file():
        expected = Path(str(out_ckpt_drive) + ".sha256").read_text(encoding="utf-8").split()[0]
        p18c.verify_file_sha256(out_ckpt_drive, expected)
        _stage_file_once(out_ckpt_drive, out_ckpt_local, expected_sha=expected)
        _log(f"[PHASE2 TAIL SKIP] Verified {out_ckpt_drive.name} already exists on Drive.")
        return out_ckpt_local

    import torch
    import torch.nn.functional as F
    from transformers import AutoTokenizer

    train_records = _load_jsonl(train_mix_path)
    tokenizer = AutoTokenizer.from_pretrained(str(orig_hf_dir))
    model = p82.load_causal_lm_bf16(str(orig_hf_dir))
    model.eval()

    max_seq_len = int(hp["max_seq_len"])
    encoded: List[Tuple[List[int], List[int]]] = []
    for rec in train_records:
        p_ids = [HY_BOS_ID, HY_USER_ID] + tokenizer.encode(rec["prompt"], add_special_tokens=False) + [HY_ASSISTANT_ID]
        t_ids = tokenizer.encode(rec["target"], add_special_tokens=False) + [HY_EOS_ID]
        if len(p_ids) + len(t_ids) > max_seq_len or len(t_ids) < 2:
            continue
        encoded.append((p_ids + t_ids, ([-100] * len(p_ids)) + t_ids))

    batch_size = int(hp["batch_size"])
    epochs = int(hp["epochs"])
    micro_bs = min(16, batch_size)
    grad_accum = max(1, batch_size // micro_bs)
    steps_per_ep = math.ceil(math.ceil(len(encoded) / micro_bs) / grad_accum)
    total_steps = max(1, steps_per_ep * epochs)
    warmup_steps = max(8, int(total_steps * 0.10))
    cos_floor = float(hp["cosine_floor"])

    lora_named = p82.inject_native_lora(model, r=int(hp["lora_r"]), alpha=float(int(hp["lora_r"]) * 2), dropout=0.05)
    trainable_params = list(lora_named.values())
    opt = torch.optim.AdamW(trainable_params, lr=float(hp["lr"]), weight_decay=0.02, betas=(0.9, 0.95))

    def _lr_mult(step: int) -> float:
        if step < warmup_steps:
            return float(step + 1) / float(warmup_steps)
        prog = min(1.0, float(step - warmup_steps) / float(max(1, total_steps - warmup_steps)))
        return cos_floor + (1.0 - cos_floor) * 0.5 * (1.0 + math.cos(math.pi * prog))

    sched = torch.optim.lr_scheduler.LambdaLR(opt, _lr_mult)
    ckpt_obj = torch.load(str(resume_ckpt), map_location="cpu", weights_only=False)
    for k, p_param in lora_named.items():
        p_param.data.copy_(ckpt_obj["lora_state"][k].to(p_param.device, dtype=p_param.dtype))
    opt.load_state_dict(ckpt_obj["optimizer"])
    sched.load_state_dict(ckpt_obj["scheduler"])

    global_step = int(ckpt_obj["global_step"])
    start_ep = int(ckpt_obj["ep"])
    resume_micro_idx = int(ckpt_obj["next_micro_idx"])
    loss_history = list(ckpt_obj.get("loss_history") or [])
    _log(f"[{tag} RESUME] step={global_step}/{total_steps}, ep={start_ep}, next_micro={resume_micro_idx}, hp={dict(hp)}")

    device = next(model.parameters()).device
    backbone = getattr(model, "model")
    lm_head = getattr(model, "lm_head")
    model.train()

    for ep in range(start_ep, epochs):
        rng_ep = random.Random(int(hp["rng_base"]) + ep * 97)
        jit = int(hp["jitter"])
        jittered = sorted(encoded, key=lambda x: len(x[0]) + rng_ep.randint(-jit, jit))
        micro_batches = [jittered[i : i + micro_bs] for i in range(0, len(jittered), micro_bs)]
        rng_ep.shuffle(micro_batches)

        opt.zero_grad(set_to_none=True)
        accum_loss_sum = 0.0
        accum_cnt = 0
        m_start = resume_micro_idx if ep == start_ep else 0

        for m_idx in range(m_start, len(micro_batches)):
            batch = micro_batches[m_idx]
            max_l = max(len(x[0]) for x in batch)
            in_t = torch.full((len(batch), max_l), HY_PAD_ID, dtype=torch.long, device=device)
            am_t = torch.zeros((len(batch), max_l), dtype=torch.long, device=device)
            lb_t = torch.full((len(batch), max_l), -100, dtype=torch.long, device=device)
            for r_i, (inp, lbl) in enumerate(batch):
                L = len(inp)
                in_t[r_i, :L] = torch.tensor(inp, dtype=torch.long, device=device)
                am_t[r_i, :L] = 1
                lb_t[r_i, :L] = torch.tensor(lbl, dtype=torch.long, device=device)

            is_step_end = ((m_idx + 1) % grad_accum == 0) or (m_idx + 1 == len(micro_batches))
            rem_in_ep = len(micro_batches) - (m_idx - (m_idx % grad_accum))
            denom = grad_accum if rem_in_ep >= grad_accum else (len(micro_batches) % grad_accum or grad_accum)

            with torch.amp.autocast("cuda", dtype=torch.bfloat16):
                out_b = backbone(input_ids=in_t, attention_mask=am_t, use_cache=False)
                hidden = out_b.last_hidden_state if hasattr(out_b, "last_hidden_state") else out_b[0]
                shift_hidden = hidden[:, :-1, :]
                shift_labels = lb_t[:, 1:]
                valid_mask = shift_labels.ne(-100)
                active_logits = lm_head(shift_hidden[valid_mask])
                raw_loss = F.cross_entropy(active_logits.float(), shift_labels[valid_mask])
                scaled_loss = raw_loss / float(max(1, denom))

            scaled_loss.backward()
            accum_loss_sum += float(raw_loss.item())
            accum_cnt += 1

            if is_step_end:
                torch.nn.utils.clip_grad_norm_(trainable_params, 1.0)
                opt.step()
                sched.step()
                opt.zero_grad(set_to_none=True)
                step_lv = accum_loss_sum / max(1, accum_cnt)
                loss_history.append(round(step_lv, 5))
                accum_loss_sum = 0.0
                accum_cnt = 0
                global_step += 1
                _log(f"  [{tag} TAIL] Step {global_step}/{total_steps} | loss={step_lv:.5f}")

    if global_step != total_steps:
        raise RuntimeError(f"[{tag}] Expected final step {total_steps}, finished at {global_step}")

    # Compare tail losses against historical loss JSON if available
    if hist_loss_path.is_file():
        hist_losses = json.loads(hist_loss_path.read_text(encoding="utf-8"))
        if len(hist_losses) == total_steps:
            diffs = [abs(float(a) - float(b)) for a, b in zip(loss_history, hist_losses)]
            _log(f"[{tag} LOSS ALIGN] max_abs_diff={max(diffs):.5f}, tail_mean_diff={np.mean(diffs[-12:]):.5f}")

    payload = {
        "global_step": global_step,
        "ep": epochs,
        "next_micro_idx": 0,
        "lora_state": {k: v.detach().cpu() for k, v in lora_named.items()},
        "optimizer": opt.state_dict(),
        "scheduler": sched.state_dict(),
        "loss_history": loss_history,
    }
    out_ckpt_local.parent.mkdir(parents=True, exist_ok=True)
    part = Path(str(out_ckpt_local) + ".part")
    torch.save(payload, str(part))
    os.replace(part, out_ckpt_local)
    sha = p18c.compute_file_sha256(out_ckpt_local)
    Path(str(out_ckpt_local) + ".sha256").write_text(f"{sha}  {out_ckpt_local.name}\n", encoding="utf-8")
    _atomic_copy_to_drive(out_ckpt_local, out_ckpt_drive, write_sha256=True)
    del model, opt, sched
    gc.collect()
    torch.cuda.empty_cache()
    return out_ckpt_local


def run_phase2_tail(args: argparse.Namespace, p82: Any) -> Tuple[Path, Path]:
    nvme = Path(args.work_dir) / "staged_inputs"
    save_dir = Path(args.save_dir)
    from huggingface_hub import snapshot_download

    orig_hf_dir = Path(snapshot_download(repo_id=STUDENT_REPO, local_dir=str(Path(args.work_dir) / "hy_mt3_1p8b_base")))
    hp_p81 = _inspect_p81_hyperparams(nvme / "p81" / "dkapp_p8_1_g4_surgical.py")
    hp_p82 = {"epochs": 2, "batch_size": 64, "lr": 5.5e-5, "lora_r": 64, "max_seq_len": 384, "rng_base": 2028, "jitter": 10, "cosine_floor": 0.08}

    p81_resume = sorted((nvme / "p81").glob("lora_step_*.pt"))[-1]
    p82_resume = sorted((nvme / "p82").glob("lora_step_*.pt"))[-1]

    ck1 = _finish_tail_steps(
        tag="P8.1",
        p82=p82,
        orig_hf_dir=orig_hf_dir,
        train_mix_path=nvme / "p81" / "p8_1_train_mix.jsonl",
        resume_ckpt=p81_resume,
        hist_loss_path=nvme / "p81" / "p8_1_loss_history.json",
        out_ckpt_local=Path(args.work_dir) / "final_ckpts" / "p8_1_final_step_00312.pt",
        out_ckpt_drive=save_dir / "final_ckpts" / "p8_1_final_step_00312.pt",
        hp=hp_p81,
    )
    ck2 = _finish_tail_steps(
        tag="P8.2",
        p82=p82,
        orig_hf_dir=orig_hf_dir,
        train_mix_path=nvme / "p82" / "p8_2_train_mix.jsonl",
        resume_ckpt=p82_resume,
        hist_loss_path=nvme / "p82" / "p8_2_loss_history.json",
        out_ckpt_local=Path(args.work_dir) / "final_ckpts" / "p8_2_final_step_00250.pt",
        out_ckpt_drive=save_dir / "final_ckpts" / "p8_2_final_step_00250.pt",
        hp=hp_p82,
    )
    return ck1, ck2


def _extract_post_ft_bf16_eval(eval_obj: Mapping[str, Any]) -> Mapping[str, Any]:
    for key in ("p8_1_ft_1p8b_bf16", "p8_2_ft_1p8b_bf16"):
        if key in eval_obj:
            return eval_obj[key]
    for k, v in eval_obj.items():
        if "ft" in k.lower() and isinstance(v, dict) and "ALL_160" in v:
            return v
    raise RuntimeError(f"Could not find post-FT BF16 entry in {list(eval_obj.keys())}")


def run_phase2_sanity(args: argparse.Namespace, p82: Any) -> Dict[str, Any]:
    """Revision #2 exact parity: original p82.batch_generate_jni_bf16 (bs=64, max_new_tokens=128, HF rep_pen=1.05) on unmodified holdout."""
    import torch
    from transformers import AutoTokenizer

    work_dir = Path(args.work_dir)
    nvme = work_dir / "staged_inputs"
    save_dir = Path(args.save_dir)
    orig_hf_dir = work_dir / "hy_mt3_1p8b_base"

    holdout_raw = json.loads((nvme / "p82" / "p8_2_holdout_160.json").read_text(encoding="utf-8"))
    seen_keys = set(json.loads((nvme / "p82" / "p8_2_baseline_seen_keys.json").read_text(encoding="utf-8")))
    prompts = [c["prompt"] for c in holdout_raw]

    rep_p81 = _extract_post_ft_bf16_eval(json.loads((nvme / "p81" / "p8_1_bf16_holdout160_eval.json").read_text(encoding="utf-8")))
    rep_p82 = _extract_post_ft_bf16_eval(json.loads((nvme / "p82" / "p8_2_bf16_holdout160_eval.json").read_text(encoding="utf-8")))

    ck1 = work_dir / "final_ckpts" / "p8_1_final_step_00312.pt"
    ck2 = work_dir / "final_ckpts" / "p8_2_final_step_00250.pt"
    lora_p81 = p18c.load_lora_ab_fp32(ck1, expected_r=64)
    lora_p82 = p18c.load_lora_ab_fp32(ck2, expected_r=64)

    tokenizer = AutoTokenizer.from_pretrained(str(orig_hf_dir))
    model = p82.load_causal_lm_bf16(str(orig_hf_dir)).eval()
    base_snap = {k_w: p.detach().cpu().clone() for k_w, p in model.named_parameters() if k_w in lora_p81}

    results: Dict[str, Any] = {}
    for label, alpha, reported in (("P8.1", 1.0, rep_p81), ("P8.2", 0.0, rep_p82)):
        p18c.apply_soup_alpha_inplace(model, base_snap, lora_p81, lora_p82, alpha=alpha)
        preds = p82.batch_generate_jni_bf16(model, tokenizer, prompts, batch_size=64, max_new_tokens=128)
        scores = p82.score_p8_holdout_160(holdout_raw, preds, f"{label}_SANITY", p8_seen_keys=seen_keys)
        required_keys = ("ALL_160",) if label == "P8.1" else ("ALL_160", "NOLEAK_BLIND")
        noleak_historical_absent = "NOLEAK_BLIND" not in reported
        for metric_key in required_keys:
            if metric_key not in reported:
                raise RuntimeError(f"Phase 2.4 sanity missing required key {metric_key} in reported eval for {label}")
            got = float(scores[metric_key]["chrf_pp"])
            exp = float(reported[metric_key]["chrf_pp"])
            diff = abs(got - exp)
            _log(f"[PHASE2 SANITY {label} {metric_key}] repro={got:.2f} vs reported={exp:.2f} (|diff|={diff:.2f})")
            if diff > 0.15:
                raise RuntimeError(f"Phase 2.4 sanity gate FAILED for {label} {metric_key}: |{got} - {exp}| = {diff:.4f} > 0.15")
        if noleak_historical_absent:
            _log(
                f"[PHASE2 SANITY {label} NOLEAK_BLIND] repro={float(scores['NOLEAK_BLIND']['chrf_pp']):.2f} "
                f"(not in historical {label} eval JSON)"
            )
        results[label] = {
            "repro": scores,
            "reported": reported,
            "noleak_historical_absent": noleak_historical_absent,
        }

    del model, base_snap
    gc.collect()
    torch.cuda.empty_cache()
    local_out = work_dir / "phase2_sanity_report.json"
    _atomic_write_json(local_out, results)
    _atomic_copy_to_drive(local_out, save_dir / "phase2_sanity_report.json")
    return results


# ---------------------------------------------------------------------------
# Phase 3: Unbiased Fresh Fetch, Dual Vision Consensus, Mode 4 & Gemini Refs
# ---------------------------------------------------------------------------

CANDS_MANIFEST_NAME = "p16_wild_fresh_candidates.json"
CANDS_AUDIT_DRIVE_NAME = "p16_wild_real_candidates_audit.json"
CANDS_AUDIT_V1_BACKUP_NAME = "p16_wild_real_candidates_audit.v1_390.json"
IMGS_DIR_NAME = "p16_wild_fresh_imgs"
IMGS_TAR_NAME = "p16_wild_fresh_imgs.tar"
RESTORE_REPORT_NAME = "p18_image_restore_report.json"
RESTORE_FAILED_MAX = 25
RESTORE_DOWNLOAD_WORKERS = 8
OFF_DOWNLOAD_WORKERS = 8
OFF_DOWNLOAD_BATCH = 16
OFF_CHECKPOINT_EVERY = 50
ADJUDICATION_BAND_MAX_CER = 0.15
ADJUDICATION_BAND_NAME = "human_gate1_adjudicate_008_015.json"
ADJUDICATION_DECISIONS_NAME = "gate1_adjudication_decisions.json"
VISION_PARALLEL_CHUNK = 24


def _read_sha256_sidecar(path: Path) -> str:
    sc = Path(str(path) + ".sha256")
    if not sc.is_file():
        return ""
    toks = sc.read_text(encoding="utf-8").strip().split()
    return toks[0].lower() if toks else ""


def _ensure_local_candidates_manifest(args: argparse.Namespace) -> Optional[Path]:
    """Return the local candidates manifest, restoring it from the Drive audit copy (SHA-256 verified) if needed."""
    work_dir = Path(args.work_dir)
    local = work_dir / CANDS_MANIFEST_NAME
    if local.is_file():
        return local
    drive = Path(args.save_dir) / CANDS_AUDIT_DRIVE_NAME
    if not drive.is_file():
        return None
    exp = _read_sha256_sidecar(drive)
    if not exp:
        raise RuntimeError(f"Missing/empty SHA-256 sidecar for {drive}; refusing to restore manifest")
    work_dir.mkdir(parents=True, exist_ok=True)
    tmp = Path(str(local) + ".part")
    shutil.copyfile(drive, tmp)
    p18c.verify_file_sha256(tmp, exp)
    os.replace(tmp, local)
    _log(f"[PHASE3 MANIFEST] Restored {local.name} from Drive {drive.name} (sha256={exp[:12]}...)")
    return local


def _load_prev_restore_shas(args: argparse.Namespace) -> Dict[str, str]:
    """sample_id -> accepted re-encoded sha256 for previously `ok_phash`-restored images."""
    for p in (Path(args.work_dir) / RESTORE_REPORT_NAME, Path(args.save_dir) / RESTORE_REPORT_NAME):
        if p.is_file():
            try:
                rep = json.loads(p.read_text(encoding="utf-8"))
            except Exception:
                continue
            return {
                str(r["sample_id"]): str(r["restored_sha256"])
                for r in rep.get("items") or []
                if r.get("status") == "ok_phash" and r.get("restored_sha256")
            }
    return {}


def _sync_images_tar(args: argparse.Namespace, candidates: Sequence[Mapping[str, Any]]) -> Optional[str]:
    """Pack candidate images into `p16_wild_fresh_imgs.tar` and atomically copy it (+ .sha256) to Drive."""
    work_dir = Path(args.work_dir)
    imgs_dir = work_dir / IMGS_DIR_NAME
    missing = [c["sample_id"] for c in candidates if not (imgs_dir / c["rel_path"]).is_file()]
    if missing:
        _log(f"[PHASE3 TAR DEFER] {len(missing)} candidate images not present locally (e.g. {missing[:3]}); "
             "tar sync deferred to phase3_restore_images")
        return None
    import tarfile

    local_tar = work_dir / IMGS_TAR_NAME
    tmp = Path(str(local_tar) + ".part")
    with tarfile.open(tmp, "w") as tf:
        for c in sorted(candidates, key=lambda r: str(r["rel_path"])):
            tf.add(str(imgs_dir / c["rel_path"]), arcname=f"{IMGS_DIR_NAME}/{c['rel_path']}")
    os.replace(tmp, local_tar)
    sha = _atomic_copy_to_drive(local_tar, Path(args.save_dir) / IMGS_TAR_NAME)
    size_mb = local_tar.stat().st_size / 1e6
    local_tar.unlink(missing_ok=True)
    _log(f"[PHASE3 TAR] Synced {len(candidates)} images -> Drive {IMGS_TAR_NAME} ({size_mb:.1f} MB, sha256={sha[:12]}...)")
    return sha


def _extract_images_tar(tar_path: Path, work_dir: Path) -> int:
    import tarfile

    n = 0
    imgs_dir = work_dir / IMGS_DIR_NAME
    imgs_dir.mkdir(parents=True, exist_ok=True)
    with tarfile.open(tar_path, "r") as tf:
        for m in tf.getmembers():
            name = m.name.replace("\\", "/")
            parts = name.split("/")
            if not m.isfile() or len(parts) != 2 or parts[0] != IMGS_DIR_NAME or parts[1] in ("", ".", ".."):
                continue
            src = tf.extractfile(m)
            if src is None:
                continue
            dst = imgs_dir / parts[1]
            tmp = Path(str(dst) + ".part")
            with open(tmp, "wb") as wf:
                shutil.copyfileobj(src, wf)
            os.replace(tmp, dst)
            n += 1
    return n


def run_phase3_restore_images(args: argparse.Namespace, p16: Any, p16_prep: Any) -> Path:
    """Restore candidate images (Drive tar cache, else URL re-download with sha256/pHash checks)."""
    work_dir = Path(args.work_dir)
    save_dir = Path(args.save_dir)
    imgs_dir = work_dir / IMGS_DIR_NAME
    imgs_dir.mkdir(parents=True, exist_ok=True)
    manifest = _ensure_local_candidates_manifest(args)
    if manifest is None:
        raise RuntimeError("No candidates manifest locally or on Drive; run phase3_fetch first")
    cands = list(json.loads(manifest.read_text(encoding="utf-8"))["candidates"])
    prev_ok_sha = _load_prev_restore_shas(args)

    drive_tar = save_dir / IMGS_TAR_NAME
    tar_valid = False
    n_extracted = 0
    if drive_tar.is_file():
        exp = _read_sha256_sidecar(drive_tar)
        act = p18c.compute_file_sha256(drive_tar)
        if exp and act == exp:
            n_extracted = _extract_images_tar(drive_tar, work_dir)
            tar_valid = True
            _log(f"[PHASE3 RESTORE] Extracted {n_extracted} images from Drive {IMGS_TAR_NAME} (sha256 ok)")
        else:
            _log(f"[PHASE3 RESTORE WARN] Drive {IMGS_TAR_NAME} sha256 mismatch/missing sidecar (exp={exp[:12]}, got={act[:12]}); ignoring tar")

    items: Dict[str, Dict[str, Any]] = {}
    to_download: List[Dict[str, Any]] = []
    for c in cands:
        p = imgs_dir / c["rel_path"]
        if p.is_file():
            sha = p18c.compute_file_sha256(p)
            if sha == str(c.get("sha256") or "").lower():
                items[c["sample_id"]] = {"status": "ok_exact", "sha256_match": True, "phash_dist": 0, "via": "local_or_tar"}
                continue
            if prev_ok_sha.get(c["sample_id"]) == sha:
                items[c["sample_id"]] = {"status": "ok_phash", "sha256_match": False, "restored_sha256": sha, "via": "local_or_tar"}
                continue
        to_download.append(c)

    if to_download:
        _log(f"[PHASE3 RESTORE] Re-downloading {len(to_download)}/{len(cands)} images from source URLs "
             f"({RESTORE_DOWNLOAD_WORKERS} threads) ...")

    def _dl(c: Mapping[str, Any]) -> bytes:
        raw = p16_prep._http_get_bytes(str(c["url"]))
        val = p16_prep._validate_and_encode_jpeg(raw)
        if val is None:
            raise RuntimeError("invalid_or_low_res")
        return val[0]

    for done_i, (c, jpeg, err) in enumerate(p18c.run_ordered_parallel(_dl, to_download, RESTORE_DOWNLOAD_WORKERS), 1):
        sid = c["sample_id"]
        p = imgs_dir / c["rel_path"]
        if err or not jpeg:
            p.unlink(missing_ok=True)
            items[sid] = {"status": "restore_failed", "sha256_match": False, "via": "url", "error": err or "empty"}
            continue
        tmp = Path(str(p) + ".part")
        tmp.write_bytes(jpeg)
        os.replace(tmp, p)
        sha = p18c.compute_file_sha256(p)
        new_ph = p16.compute_phash64(str(p))
        orig_ph = str(c.get("phash") or "")
        dist = p18c.phash_hamming_distance_hex(orig_ph, new_ph) if orig_ph else None
        if sha == str(c.get("sha256") or "").lower():
            items[sid] = {"status": "ok_exact", "sha256_match": True, "phash_dist": dist, "via": "url"}
        elif p18c.phash_restore_ok(orig_ph, new_ph):
            items[sid] = {"status": "ok_phash", "sha256_match": False, "phash_dist": dist, "restored_sha256": sha, "via": "url"}
        else:
            p.unlink(missing_ok=True)
            items[sid] = {"status": "restore_failed", "sha256_match": False, "phash_dist": dist, "via": "url", "error": "phash_dist_gt_4"}
        if done_i % 50 == 0 or done_i == len(to_download):
            _log(f"[PHASE3 RESTORE] downloaded {done_i}/{len(to_download)}")

    counts: Dict[str, int] = {"ok_exact": 0, "ok_phash": 0, "restore_failed": 0}
    for v in items.values():
        counts[v["status"]] = counts.get(v["status"], 0) + 1
    failed_ids = [c["sample_id"] for c in cands if items[c["sample_id"]]["status"] == "restore_failed"]
    report = {
        "created_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "n_candidates": len(cands),
        "drive_tar_valid": tar_valid,
        "n_extracted_from_tar": n_extracted,
        "n_redownloaded": len(to_download),
        "counts": counts,
        "restore_failed_ids": failed_ids,
        "items": [{"sample_id": c["sample_id"], "source": c["source"], **items[c["sample_id"]]} for c in cands],
    }
    rep_local = work_dir / RESTORE_REPORT_NAME
    _atomic_write_json(rep_local, report)
    _atomic_copy_to_drive(rep_local, save_dir / RESTORE_REPORT_NAME)
    _log(f"[PHASE3 RESTORE] report: {counts} (n={len(cands)}, tar_valid={tar_valid}, redownloaded={len(to_download)})")
    if len(failed_ids) > RESTORE_FAILED_MAX:
        raise RuntimeError(f"[PHASE3 RESTORE] restore_failed={len(failed_ids)} > {RESTORE_FAILED_MAX}; stopping. ids={failed_ids[:30]}")
    newly_restored = any(
        v.get("via") == "url" and v["status"] != "restore_failed" for v in items.values()
    )
    if newly_restored or not tar_valid:
        ok_cands = [c for c in cands if items[c["sample_id"]]["status"] != "restore_failed"]
        _sync_images_tar(args, ok_cands)
    return rep_local


def run_phase3_fetch(args: argparse.Namespace, p16: Any, p16_prep: Any) -> Path:
    work_dir = Path(args.work_dir)
    nvme = work_dir / "staged_inputs"
    save_dir = Path(args.save_dir)
    cands_dir = work_dir / IMGS_DIR_NAME
    cands_dir.mkdir(parents=True, exist_ok=True)
    out_manifest = work_dir / CANDS_MANIFEST_NAME
    target_wiki = int(getattr(args, "target_wiki", 130))
    target_off = int(getattr(args, "target_off", 260))
    off_max_idle_rgs = int(getattr(args, "off_max_idle_rgs", 0) or 0)

    prev_cands: List[Dict[str, Any]] = []
    prev_rejected: List[Dict[str, Any]] = []
    if not args.force:
        existing = _ensure_local_candidates_manifest(args)
        if existing is not None:
            prev_bundle = json.loads(existing.read_text(encoding="utf-8"))
            prev_cands = list(prev_bundle.get("candidates") or [])
            prev_rejected = list(prev_bundle.get("rejected") or [])
            pw = sum(1 for c in prev_cands if c.get("source") == "wikimedia_da")
            po = sum(1 for c in prev_cands if c.get("source") == "openfoodfacts_da")
            if pw >= target_wiki and po >= target_off:
                _log(f"[PHASE3 FETCH SKIP] Reusing {out_manifest} (wiki={pw}>={target_wiki}, off={po}>={target_off})")
                return out_manifest
            _log(f"[PHASE3 FETCH INCREMENTAL] Existing wiki={pw}/{target_wiki}, off={po}/{target_off}, "
                 f"rejected={len(prev_rejected)}; appending only the gap (existing order preserved)")

    # Build ALL-P16 zero-leak reference sets (including rejected rows in manifest + eval_p16_gt_locked)
    p16_manifest = _load_jsonl(nvme / "p16_meta" / "p16_train_manifest.jsonl")
    eval_locked = json.loads((nvme / "p16_meta" / "eval_p16_gt_locked.json").read_text(encoding="utf-8")).get("records") or []
    forbidden_phashes: List[str] = []
    forbidden_barcodes: Set[str] = set()
    forbidden_urls: Set[str] = set()
    forbidden_texts: List[str] = []
    for row in p16_manifest + eval_locked:
        if row.get("phash"):
            forbidden_phashes.append(str(row["phash"]))
        for uk in ("url", "src_url", "image_url"):
            uv = str(row.get(uk) or "").strip()
            if uv:
                forbidden_urls.add(uv)
        raw_urls = row.get("urls")
        if isinstance(raw_urls, (list, tuple)):
            for uv in raw_urls:
                if str(uv or "").strip():
                    forbidden_urls.add(str(uv).strip())
        sid = str(row.get("sample_id") or "")
        bc_m = re.search(r"(\d{8,14})", sid)
        if bc_m:
            forbidden_barcodes.add(p18c.normalize_off_barcode(bc_m.group(1)))
        for tk in ("ground_truth", "exact_gt", "off_ingredients_hint"):
            tv = str(row.get(tk) or "").strip()
            if len(tv) >= 20:
                forbidden_texts.append(tv)

    candidates: List[Dict[str, Any]] = list(prev_cands)
    rejected_audit: List[Dict[str, Any]] = list(prev_rejected)
    seen_barcodes: Set[str] = set(forbidden_barcodes)
    seen_urls: Set[str] = set(forbidden_urls)
    seen_phashes: List[str] = list(forbidden_phashes)
    used_sids: Set[str] = set()
    for row in prev_cands + prev_rejected:
        uv = str(row.get("url") or "").strip()
        if uv:
            seen_urls.add(uv)
        bc_m = re.search(r"(\d{8,14})", str(row.get("sample_id") or ""))
        if bc_m and str(row.get("source") or "") == "openfoodfacts_da":
            seen_barcodes.add(p18c.normalize_off_barcode(bc_m.group(1)))
    for row in prev_cands:
        used_sids.add(str(row["sample_id"]))
        if row.get("phash"):
            seen_phashes.append(str(row["phash"]))

    def _try_register(source: str, sid: str, url: str, raw_bytes: bytes, hint: str = "", *, check_text_cpu: bool = False) -> bool:
        if sid in used_sids:
            base_sid, k = sid, 2
            while f"{base_sid}_r{k}" in used_sids:
                k += 1
            sid = f"{base_sid}_r{k}"
        val = p16_prep._validate_and_encode_jpeg(raw_bytes)
        if val is None:
            rejected_audit.append({"sample_id": sid, "source": source, "url": url, "reason": "invalid_or_low_res"})
            return False
        jpeg_bytes, width, height, _ = val
        if check_text_cpu:
            has_txt, det_backend = p16_prep.has_readable_text_cpu(jpeg_bytes)
            if not has_txt:
                rejected_audit.append({"sample_id": sid, "source": source, "url": url, "reason": f"no_readable_text:{det_backend}"})
                return False
        img_p = cands_dir / f"{sid}.jpg"
        img_p.write_bytes(jpeg_bytes)
        sha = p18c.compute_file_sha256(img_p)
        ph = p16.compute_phash64(str(img_p))
        if any(p16.phash_hamming_distance(ph, fph) <= 10 for fph in seen_phashes):
            img_p.unlink(missing_ok=True)
            rejected_audit.append({"sample_id": sid, "source": source, "url": url, "sha256": sha, "reason": "phash_le_10"})
            return False
        if hint and any(p18c.char_5gram_jaccard(hint, ft) > 0.5 for ft in forbidden_texts):
            img_p.unlink(missing_ok=True)
            rejected_audit.append({"sample_id": sid, "source": source, "url": url, "sha256": sha, "reason": "hint_5gram_gt_0.5"})
            return False
        seen_phashes.append(ph)
        used_sids.add(sid)
        candidates.append({
            "sample_id": sid,
            "source": source,
            "rel_path": img_p.name,
            "local_path": str(img_p),
            "url": url,
            "width": width,
            "height": height,
            "sha256": sha,
            "phash": ph,
            "fetched_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        })
        return True

    # 1) Wikimedia Commons fresh Danish street/sign/menu/station/packaging photos (target ~130)
    extended_da_categories = tuple(p16_prep.WIKIMEDIA_CATEGORIES_DA) + (
        "Signs_in_Denmark",
        "Advertising_in_Denmark",
        "Billboards_in_Denmark",
        "Food_packaging_in_Denmark",
        "Cafes_in_Denmark",
        "Restaurants_in_Denmark",
        "Bakeries_in_Denmark",
        "Pharmacies_in_Denmark",
        "DSB_stations",
        "Copenhagen_Metro_stations",
        "Notice_boards_in_Denmark",
        "Posters_in_Denmark",
        "Traffic_signs_in_Denmark",
    )
    da_search_queries = (
        "skilt danmark",
        "åbningstider skilt",
        "menu danmark",
        "tilbud supermarked danmark",
        "station skilt københavn",
        "ingredienser dansk",
        "parkering forbudt danmark",
        "busstoppested movia",
    )
    if target_wiki > 130:
        # Incremental expansion: extra Danish real-photo sign/menu sources (appended so original BFS order is kept).
        extended_da_categories = extended_da_categories + (
            "Shop_signs_in_Denmark",
            "Signs_in_Copenhagen",
            "Shops_in_Copenhagen",
            "Restaurants_in_Copenhagen",
            "Markets_in_Denmark",
            "Bus_stations_in_Denmark",
            "Information_boards_in_Denmark",
            "Signs_in_Aarhus",
        )
        da_search_queries = da_search_queries + (
            "skilt butik københavn",
            "menukort restaurant",
            "spisekort café",
            "udsalg skilt",
            "adgang forbudt skilt",
            "indgang skilt dansk",
            "pris kr skilt",
            "informationstavle dansk",
        )
    if target_wiki > 240:
        extended_da_categories = extended_da_categories + (
            "Train_stations_in_Denmark",
            "Street_name_signs_in_Denmark",
            "Memorial_plaques_in_Denmark",
            "Plaques_in_Denmark",
            "Bookshops_in_Denmark",
            "Hotels_in_Denmark",
            "Hospitals_in_Denmark",
            "Supermarkets_in_Denmark",
        )
        da_search_queries = da_search_queries + (
            "åbningstider butik",
            "velkommen skilt",
            "køreplan bus tog",
            "betaling parkering",
            "tilbud pris",
            "mindetavle danmark",
        )
    from concurrent.futures import ThreadPoolExecutor
    import signal as _signal

    stop_flag = {"sigterm": False}
    prev_sigterm = None
    try:
        prev_sigterm = _signal.signal(_signal.SIGTERM, lambda _s, _f: stop_flag.__setitem__("sigterm", True))
    except (ValueError, OSError, AttributeError):
        prev_sigterm = None  # not in main thread / unsupported platform

    drive_audit = save_dir / CANDS_AUDIT_DRIVE_NAME
    drive_backup = save_dir / CANDS_AUDIT_V1_BACKUP_NAME
    fetch_meta: Dict[str, Any] = {"off_early_stopped_idle_rgs": None, "off_scan_last_rg": None, "interrupted": False}

    def _flush_fetch_manifest(*, final: bool) -> None:
        if prev_cands and [c["sample_id"] for c in candidates[: len(prev_cands)]] != [c["sample_id"] for c in prev_cands]:
            raise RuntimeError("Incremental fetch broke the preserved candidate prefix order!")
        n_wiki = sum(1 for c in candidates if c.get("source") == "wikimedia_da")
        n_off = sum(1 for c in candidates if c.get("source") == "openfoodfacts_da")
        bundle = {
            "seed": p18c.BOOTSTRAP_SEED,
            "created_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            "counts": {"wikimedia_da": n_wiki, "openfoodfacts_da": n_off, "total": len(candidates)},
            "targets": {"wikimedia_da": target_wiki, "openfoodfacts_da": target_off},
            "n_preserved_prefix": len(prev_cands),
            "fetch_complete": bool(final and not fetch_meta["interrupted"]),
            "off_max_idle_rgs": off_max_idle_rgs,
            **fetch_meta,
            "candidates": candidates,
            "rejected": rejected_audit,
        }
        if prev_cands and drive_audit.is_file() and not drive_backup.is_file():
            _atomic_copy_to_drive(drive_audit, drive_backup)
            _log(f"[PHASE3 FETCH] Backed up original Drive audit -> {drive_backup.name}")
        _atomic_write_json(out_manifest, bundle)
        _atomic_copy_to_drive(out_manifest, drive_audit)
        _log(f"[PHASE3 FETCH CHECKPOINT] {'final' if final else 'partial'} manifest synced: "
             f"wiki={n_wiki}, off={n_off}, total={len(candidates)}, rejected={len(rejected_audit)}")

    wiki_kept = sum(1 for c in prev_cands if c.get("source") == "wikimedia_da")
    wiki_kept_start = wiki_kept
    wiki_rows: List[Dict[str, Any]] = []
    if wiki_kept < target_wiki:
        wiki_rows = p16_prep.fetch_wikimedia_candidates(
            categories=extended_da_categories,
            search_queries=da_search_queries,
            max_per_source=max(180, int(target_wiki * (3 if target_wiki > 240 else 2.5))),
            max_depth=3,
            max_subcats=72 if target_wiki <= 130 else (120 if target_wiki <= 240 else 180),
        )
    wiki_queue: List[Tuple[int, Dict[str, Any], str]] = []
    for idx, r in enumerate(wiki_rows):
        url = str(r.get("url") or "").strip()
        if not url or url in seen_urls:
            continue
        seen_urls.add(url)
        wiki_queue.append((idx, r, url))

    def _fetch_url_bytes(item_tuple: Tuple[int, Dict[str, Any], str]) -> Tuple[Optional[bytes], Optional[str]]:
        _, row_obj, u = item_tuple
        if row_obj.get("image_bytes") is not None:
            return row_obj.get("image_bytes"), None
        try:
            return p16_prep._http_get_bytes(u), None
        except Exception as exc:
            return None, str(exc)

    for chunk_start in range(0, len(wiki_queue), 16):
        if wiki_kept >= target_wiki or stop_flag["sigterm"]:
            break
        chunk = wiki_queue[chunk_start : chunk_start + 16]
        with ThreadPoolExecutor(max_workers=8) as pool:
            fetched_chunk = list(pool.map(_fetch_url_bytes, chunk))
        for (idx, r, url), (raw_b, err_msg) in zip(chunk, fetched_chunk):
            if wiki_kept >= target_wiki:
                break
            if err_msg is not None:
                rejected_audit.append({"sample_id": f"wiki_{idx}", "source": "wikimedia_da", "url": url, "reason": f"download_err:{err_msg}"})
                continue
            if not raw_b:
                continue
            if _try_register("wikimedia_da", f"p18_wiki_{idx:04d}", url, raw_b, check_text_cpu=True):
                wiki_kept += 1
    _log(f"[P18 WIKI FETCH] kept={wiki_kept}/{target_wiki} (new={wiki_kept - wiki_kept_start}) from {len(wiki_queue)} unique Wikimedia URLs")
    if wiki_kept > wiki_kept_start:
        _flush_fetch_manifest(final=False)

    # 2) OpenFoodFacts tail-first reverse row-group scan (disjoint from P16 rg=0 prefix, zero-leak preserved)
    import pyarrow.parquet as pq
    from huggingface_hub import HfFileSystem

    off_fs = HfFileSystem()
    try:
        off_pf = pq.ParquetFile("datasets/openfoodfacts/product-database/food.parquet", filesystem=off_fs)
    except Exception:
        off_pf = pq.ParquetFile(
            "datasets/openfoodfacts/product-database/refs/convert/parquet/default/food/0000.parquet",
            filesystem=off_fs,
        )
    off_schema = list(getattr(getattr(off_pf, "schema_arrow", None), "names", None) or off_pf.schema.names)
    selected_cols = [c for c in p16_prep.OFF_REQUIRED_COLUMNS if c in off_schema]
    total_rgs = int(off_pf.num_row_groups)

    off_kept = sum(1 for c in prev_cands if c.get("source") == "openfoodfacts_da")
    off_kept_start = off_kept
    fresh_yielded = 0
    last_off_log = time.monotonic()
    stopper = p18c.OffIdleStopper(off_max_idle_rgs)
    pending: List[Dict[str, Any]] = []
    last_ckpt_kept = off_kept

    def _dl_off(item: Mapping[str, Any]) -> bytes:
        if item.get("raw") is not None:
            return item["raw"]
        return p16_prep._http_get_bytes(item["url"])

    def _flush_pending() -> int:
        nonlocal off_kept, last_ckpt_kept
        if not pending:
            return 0
        batch = list(pending)
        pending.clear()
        if off_kept >= target_off:
            return 0
        gained = 0
        for item, raw_b, err in p18c.run_ordered_parallel(_dl_off, batch, OFF_DOWNLOAD_WORKERS):
            if off_kept >= target_off:
                break
            if err:
                rejected_audit.append({"sample_id": f"off_{item['bc']}", "source": "openfoodfacts_da", "url": item["url"], "reason": f"download_err:{err}"})
                continue
            if not raw_b:
                continue
            if _try_register("openfoodfacts_da", f"p18_off_{item['bc']}", item["url"], raw_b, hint=item["hint"], check_text_cpu=False):
                off_kept += 1
                gained += 1
                if off_kept - last_ckpt_kept >= OFF_CHECKPOINT_EVERY:
                    _flush_fetch_manifest(final=False)
                    last_ckpt_kept = off_kept
        return gained

    for rg_step, rg_idx in enumerate(range(total_rgs - 1, -1, -1), 1):
        if off_kept >= target_off:
            break
        if stop_flag["sigterm"]:
            fetch_meta["interrupted"] = True
            break
        kept_before_rg = off_kept
        enq_before_rg = len(pending)
        fetch_meta["off_scan_last_rg"] = rg_idx
        probe_tbl = off_pf.read_row_group(rg_idx, columns=["countries_tags", "code"])
        ctags_col = probe_tbl.column("countries_tags").to_pylist()
        codes_col = probe_tbl.column("code").to_pylist()
        fresh_indices = [
            row_i
            for row_i, (c_val, c_code) in enumerate(zip(ctags_col, codes_col))
            if p16_prep._is_danish_country_tags(c_val)
            and (nb := p18c.normalize_off_barcode(str(c_code or "")))
            and nb not in seen_barcodes
        ]
        if fresh_indices:
            dk_tbl = off_pf.read_row_group(rg_idx, columns=selected_cols).take(fresh_indices)
            for row in dk_tbl.to_pylist():
                if off_kept >= target_off:
                    break
                r = p16_prep._format_off_row(row)
                if r is None:
                    continue
                fresh_yielded += 1
                bc = p18c.normalize_off_barcode(str(r.get("code") or r.get("sample_id") or ""))
                if not bc or bc in seen_barcodes:
                    rejected_audit.append({"sample_id": f"off_{rg_idx}_{fresh_yielded}", "source": "openfoodfacts_da", "reason": "duplicate_barcode"})
                    continue
                url = str(r.get("url") or "").strip()
                if not url or url in seen_urls:
                    continue
                hint = str(r.get("ingredients_text_da") or "")
                if hint and any(p18c.char_5gram_jaccard(hint, ft) > 0.5 for ft in forbidden_texts):
                    rejected_audit.append({"sample_id": f"off_{bc}", "source": "openfoodfacts_da", "url": url, "reason": "hint_5gram_gt_0.5"})
                    continue
                seen_barcodes.add(bc)
                seen_urls.add(url)
                pending.append({"bc": bc, "url": url, "hint": hint, "raw": r.get("image_bytes")})
        had_fresh_rg = len(pending) > enq_before_rg
        if len(pending) >= OFF_DOWNLOAD_BATCH:
            _flush_pending()
        if stopper.step(had_fresh=had_fresh_rg, kept_delta=off_kept - kept_before_rg):
            if pending and _flush_pending() > 0:
                stopper.note_keep()
            else:
                fetch_meta["off_early_stopped_idle_rgs"] = stopper.idle_rgs_since_last_keep
                _log(f"[P18 OFF EARLY STOP] {stopper.idle_rgs_since_last_keep} row groups without a new keep "
                     f"(limit={off_max_idle_rgs}) at rg={rg_idx}; off_kept={off_kept}/{target_off}")
                break
        now_t = time.monotonic()
        if rg_step % 25 == 0 or (now_t - last_off_log) >= 10.0 or off_kept >= target_off:
            _log(f"[P18 OFF TAIL SCAN] rg={rg_idx}/{total_rgs} fresh_yielded={fresh_yielded} off_kept={off_kept}/{target_off} "
                 f"pending={len(pending)} idle_rgs={stopper.idle_rgs_since_last_keep}")
            last_off_log = now_t
    _flush_pending()
    if stop_flag["sigterm"]:
        fetch_meta["interrupted"] = True
    if prev_sigterm is not None:
        try:
            _signal.signal(_signal.SIGTERM, prev_sigterm)
        except (ValueError, OSError):
            pass

    _flush_fetch_manifest(final=True)
    _log(
        f"[PHASE3 FETCH] Registered {len(candidates)} fresh candidates (wiki={wiki_kept} new={wiki_kept - wiki_kept_start}, "
        f"off={off_kept} new={off_kept - off_kept_start}, preserved={len(prev_cands)}, rejected={len(rejected_audit)}, "
        f"early_stop_idle_rgs={fetch_meta['off_early_stopped_idle_rgs']})."
    )
    if fetch_meta["interrupted"]:
        raise RuntimeError("[PHASE3 FETCH] Interrupted by SIGTERM; partial manifest checkpointed (re-run to resume).")
    _sync_images_tar(args, candidates)
    return out_manifest


def run_phase3_vision_gt(args: argparse.Namespace, p16: Any, staged: Mapping[str, Path]) -> Path:
    import torch

    work_dir = Path(args.work_dir)
    save_dir = Path(args.save_dir)
    gate1_path = save_dir / "human_gate1_ocr_gt_10.json"
    out_raw150 = work_dir / "p16_wild_real_150_gt_pending.json"
    if out_raw150.is_file() and not args.force:
        _log(f"[PHASE3 VISION GT SKIP] Reusing {out_raw150}")
        return out_raw150

    manifest = _ensure_local_candidates_manifest(args)
    if manifest is None:
        raise RuntimeError("No candidates manifest locally or on Drive; run phase3_fetch first")
    bundle = json.loads(manifest.read_text(encoding="utf-8"))
    candidates = list(bundle["candidates"])
    imgs_dir = work_dir / IMGS_DIR_NAME
    for it in candidates:
        it["local_path"] = str(imgs_dir / it["rel_path"])
    max_dk_chars = int(getattr(args, "max_dk_chars", 240))
    vllm_workers = int(getattr(args, "vllm_workers", 1) or 1)
    cer_mode = str(getattr(args, "cer_mode", "raw") or "raw")
    export_band = bool(getattr(args, "export_adjudication_band", False))
    band_pending: List[Tuple[Dict[str, Any], str, str, float, float]] = []

    restore_failed_ids: Set[str] = set()
    rep_path = work_dir / RESTORE_REPORT_NAME
    if not rep_path.is_file() and (save_dir / RESTORE_REPORT_NAME).is_file():
        rep_path = save_dir / RESTORE_REPORT_NAME
    if rep_path.is_file():
        rep = json.loads(rep_path.read_text(encoding="utf-8"))
        restore_failed_ids = {str(s) for s in rep.get("restore_failed_ids") or []}
    missing_img_ids = {it["sample_id"] for it in candidates if not Path(it["local_path"]).is_file()}
    excluded_ids = restore_failed_ids | missing_img_ids
    if missing_img_ids - restore_failed_ids:
        _log(f"[VISION WARN] {len(missing_img_ids - restore_failed_ids)} candidate images missing locally "
             f"(not in restore report) -> excluded; run phase3_restore_images first if unexpected")
    eff_candidates = [it for it in candidates if it["sample_id"] not in excluded_ids]
    _log(f"[VISION] candidates={len(candidates)} effective={len(eff_candidates)} excluded={len(excluded_ids)} "
         f"(restore_failed={len(restore_failed_ids)}); max_dk_chars={max_dk_chars}, vllm_workers={vllm_workers}")

    sys_prompt = (
        "You are an exact optical character recognition (OCR) transcriber for Danish, English, and German "
        "street signs, menus, timetables, receipts, and food packaging labels."
    )
    user_prompt = (
        "Transcribe ALL visible text in this image verbatim in natural reading order.\n"
        "Rules:\n"
        "1. Output ONLY plain transcribed text. Do NOT use Markdown formatting, bold markers (**), headings (#), bullets, code fences, or commentary.\n"
        "2. Preserve exact spelling, Danish characters (æ, ø, å, Æ, Ø, Å), German characters (ä, ö, ü, ß), numbers, prices, units, times, and line breaks.\n"
        "3. Do NOT translate, correct, summarize, or omit small header/footer text."
    )

    def _infer_teacher_resumable(
        model_id: str, tag: str, local_jsonl: Path, drive_jsonl: Path, items: Sequence[Mapping[str, Any]]
    ) -> Dict[str, str]:
        preds: Dict[str, str] = {}
        if args.force:
            local_jsonl.unlink(missing_ok=True)
            drive_jsonl.unlink(missing_ok=True)
        else:
            if not local_jsonl.is_file() and drive_jsonl.is_file():
                shutil.copy2(drive_jsonl, local_jsonl)
            if local_jsonl.is_file():
                for row in _load_jsonl(local_jsonl):
                    sid_k = str(row.get("sample_id") or "")
                    if sid_k:
                        preds[sid_k] = str(row.get("text") or "")

        n_items = len(items)
        missing = [it for it in items if it["sample_id"] not in preds]
        n_have = n_items - len(missing)
        if not missing:
            _log(f"[VISION {tag} SKIP] Reused all {n_have}/{n_items} transcripts from {local_jsonl.name}")
            return preds

        _log(f"[VISION {tag}] Resuming {n_have}/{n_items}; {len(missing)} remaining with {model_id} ...")
        local_jsonl.parent.mkdir(parents=True, exist_ok=True)
        with p16.VllmVisionOrTransformersSession(model_id, port=8000, log_dir=str(work_dir)) as sess, open(
            local_jsonl, "a", encoding="utf-8"
        ) as wf:
            backend = str(getattr(sess, "backend", "unknown"))
            conc = vllm_workers if (backend == "vllm" and vllm_workers > 1) else 1
            _log(f"[VISION {tag}] backend={backend} concurrency={conc}")

            def _infer_one(it_row: Mapping[str, Any]) -> str:
                raw_txt = sess.infer_image(it_row["local_path"], sys_prompt, user_prompt, max_tokens=1024)
                return p16.strip_teacher_markdown(raw_txt)

            def _write_row(it_row: Mapping[str, Any], txt_v: str, err_v: str) -> None:
                preds[it_row["sample_id"]] = txt_v
                rec_line = {
                    "sample_id": it_row["sample_id"],
                    "model_id": model_id,
                    "text": txt_v,
                    "ts": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
                    "backend": backend,
                    "concurrency": conc,
                }
                if err_v:
                    rec_line["error"] = err_v
                wf.write(json.dumps(rec_line, ensure_ascii=False) + "\n")
                wf.flush()
                os.fsync(wf.fileno())

            if conc > 1:
                done_n = 0
                for cs in range(0, len(missing), VISION_PARALLEL_CHUNK):
                    chunk = missing[cs : cs + VISION_PARALLEL_CHUNK]
                    t_chunk = time.monotonic()
                    for it_row, txt_v, err_v in p18c.run_ordered_parallel(_infer_one, chunk, conc):
                        _write_row(it_row, "" if err_v else str(txt_v or ""), err_v)
                    done_n += len(chunk)
                    dt = time.monotonic() - t_chunk
                    _log(f"[VISION {tag}] {n_have + done_n}/{n_items} done (new={done_n}/{len(missing)}, "
                         f"chunk {len(chunk)} in {dt:.1f}s = {dt / max(1, len(chunk)):.2f}s/img, conc={conc})")
                    _atomic_copy_to_drive(local_jsonl, drive_jsonl, write_sha256=False)
            else:
                for done_i, it in enumerate(missing, 1):
                    err_msg = ""
                    try:
                        txt = _infer_one(it)
                    except Exception as exc:
                        txt = ""
                        err_msg = str(exc)[:300]
                    _write_row(it, txt, err_msg)
                    if done_i % 10 == 0 or done_i == len(missing):
                        _log(f"[VISION {tag}] {n_have + done_i}/{n_items} done (new={done_i}/{len(missing)})")
                    if done_i % 25 == 0:
                        _atomic_copy_to_drive(local_jsonl, drive_jsonl, write_sha256=False)
        _atomic_copy_to_drive(local_jsonl, drive_jsonl, write_sha256=False)
        gc.collect()
        if torch.cuda.is_available():
            torch.cuda.empty_cache()
        return preds

    da_vocab = p18c.load_danish_vocab_from_db(staged["lex_db"])
    if len(da_vocab) < 20_000:
        raise RuntimeError(f"Danish vocab from {staged['lex_db']} unexpectedly small: {len(da_vocab)}")

    qwen_preds = _infer_teacher_resumable(
        QWEN_VISION_MODEL,
        "QWEN",
        work_dir / "p18_vision_teacher_qwen.jsonl",
        save_dir / "p18_vision_teacher_qwen.jsonl",
        eff_candidates,
    )

    gemma_pruned: Dict[str, str] = {}
    gemma_items = list(eff_candidates)
    if getattr(args, "gemma_prefilter_by_qwen", False):
        gemma_items = []
        for it in eff_candidates:
            ok_run, why = p18c.should_run_gemma_given_qwen(
                qwen_preds.get(it["sample_id"], ""),
                da_vocab,
                max_dk_chars=max_dk_chars,
                strip_fn=p16.strip_teacher_markdown,
                loop_fn=p16.detect_repetition_loop,
            )
            if ok_run:
                gemma_items.append(it)
            else:
                gemma_pruned[it["sample_id"]] = why
        _log(f"[VISION GEMMA PREFILTER] run={len(gemma_items)} pruned={len(gemma_pruned)} "
             f"of {len(eff_candidates)} (reasons={dict(sorted(Counter(gemma_pruned.values()).items()))})")
    gemma_preds = _infer_teacher_resumable(
        GEMMA_VISION_MODEL,
        "GEMMA",
        work_dir / "p18_vision_teacher_gemma.jsonl",
        save_dir / "p18_vision_teacher_gemma.jsonl",
        gemma_items,
    )

    wiki_keep: List[Dict[str, Any]] = []
    off_keep: List[Dict[str, Any]] = []
    seen_texts: List[str] = []
    cer_pass_cnt = 0
    cer_eval_cnt = 0
    filter_reasons: Dict[str, int] = {}
    filter_rejected_details: List[Dict[str, Any]] = []

    def _reject_filter(it_row: Mapping[str, Any], reason: str, **extra: Any) -> None:
        filter_reasons[reason] = filter_reasons.get(reason, 0) + 1
        filter_rejected_details.append({"sample_id": it_row["sample_id"], "source": it_row["source"], "reason": reason, **extra})

    for it in candidates:
        sid = it["sample_id"]
        if sid in excluded_ids:
            _reject_filter(it, "restore_failed" if sid in restore_failed_ids else "image_missing")
            continue
        if sid in gemma_pruned:
            _reject_filter(it, "gemma_pruned_by_qwen_hard_fail", prefilter_reason=gemma_pruned[sid])
            continue
        q_txt = qwen_preds.get(sid, "")
        g_txt = gemma_preds.get(sid, "")
        if not q_txt or not g_txt or p16.detect_repetition_loop(q_txt) or p16.detect_repetition_loop(g_txt):
            _reject_filter(it, "empty_or_loop")
            continue
        cer_eval_cnt += 1
        raw_cer_qg = p16.normalized_cer(q_txt, g_txt, collapse_ws=True)
        if cer_mode == "alnum":
            cer_qg = p18c.alnum_normalized_cer(
                q_txt, g_txt, lambda a, b: p16.normalized_cer(a, b, collapse_ws=True)
            )
        else:
            cer_qg = raw_cer_qg
        if cer_qg > 0.08:
            _reject_filter(it, "cer_gt_0.08", cer_qg=round(cer_qg, 5), raw_cer_qg=round(raw_cer_qg, 5))
            if export_band and cer_qg <= ADJUDICATION_BAND_MAX_CER:
                band_pending.append((it, q_txt, g_txt, cer_qg, raw_cer_qg))
            continue
        cer_pass_cnt += 1
        chosen = g_txt if len(g_txt) >= len(q_txt) else q_txt
        dk_txt = p18c.extract_dk_section_text(chosen)
        if not dk_txt:
            _reject_filter(it, "no_dk_section", cer_qg=round(cer_qg, 5))
            continue
        if not (40 <= len(dk_txt) <= max_dk_chars):
            _reject_filter(it, "len_out_of_range", length=len(dk_txt), cer_qg=round(cer_qg, 5))
            continue
        da_chk = p18c.is_danish_text_by_lexicon(dk_txt, da_vocab)
        if not da_chk["ok"]:
            _reject_filter(
                it,
                "non_danish_lexicon_ratio",
                danish_lex_ratio=da_chk["ratio"],
                hits=da_chk["hits"],
                total=da_chk["total"],
                preview=dk_txt[:120],
            )
            continue
        if any(p18c.char_5gram_jaccard(dk_txt, st) > 0.5 for st in seen_texts):
            _reject_filter(it, "dup_5gram", danish_lex_ratio=da_chk["ratio"])
            continue
        seen_texts.append(dk_txt)
        rec = {
            **it,
            "clean_src": dk_txt,
            "teacher_cer_qg": round(cer_qg, 5),
            "raw_cer_qg": round(raw_cer_qg, 5),
            "cer_mode": cer_mode,
            "danish_lex_ratio": da_chk["ratio"],
            "gt_source": "dual_teacher_consensus",
        }
        if it["source"] == "wikimedia_da":
            wiki_keep.append(rec)
        else:
            off_keep.append(rec)

    selected_wiki = wiki_keep[:50]
    need_off = max(0, 150 - len(selected_wiki))
    selected_off = off_keep[:need_off]
    selected = selected_wiki + selected_off
    min_selected = int(getattr(args, "min_selected", 150))

    # Adjudication band (0.08 < cer <= 0.15): export for human review; dedup against ALL consensus texts.
    band_items: List[Dict[str, Any]] = []
    band_texts: List[str] = []
    band_skip: Dict[str, int] = {}
    for it, q_txt, g_txt, cer_v, raw_v in band_pending:
        q_dk = p18c.extract_dk_section_text(q_txt)
        g_dk = p18c.extract_dk_section_text(g_txt)
        q_lex = p18c.is_danish_text_by_lexicon(q_dk, da_vocab) if q_dk else {"ok": False, "ratio": 0.0}
        g_lex = p18c.is_danish_text_by_lexicon(g_dk, da_vocab) if g_dk else {"ok": False, "ratio": 0.0}
        eligible = [t for t, lx in ((q_dk, q_lex), (g_dk, g_lex)) if t and 40 <= len(t) <= max_dk_chars and lx["ok"]]
        if not eligible:
            band_skip["no_side_passes_len_lex"] = band_skip.get("no_side_passes_len_lex", 0) + 1
            continue
        if any(p18c.char_5gram_jaccard(t, st) > 0.5 for t in eligible for st in seen_texts + band_texts):
            band_skip["dup_5gram"] = band_skip.get("dup_5gram", 0) + 1
            continue
        band_texts.extend(eligible)
        band_items.append({
            "sample_id": it["sample_id"],
            "source": it["source"],
            "url": it.get("url"),
            "local_path": it.get("local_path"),
            "rel_path": it.get("rel_path"),
            "alnum_cer_qg": round(float(cer_v), 5) if cer_mode == "alnum" else round(
                p18c.alnum_normalized_cer(q_txt, g_txt, lambda a, b: p16.normalized_cer(a, b, collapse_ws=True)), 5),
            "raw_cer_qg": round(float(raw_v), 5),
            "qwen_dk_text": q_dk,
            "gemma_dk_text": g_dk,
            "qwen_lex": q_lex.get("ratio"),
            "gemma_lex": g_lex.get("ratio"),
        })
    if export_band:
        _atomic_write_json(save_dir / ADJUDICATION_BAND_NAME, band_items)
        _log(f"[VISION ADJUDICATION] Exported {len(band_items)} band items (0.08<cer<={ADJUDICATION_BAND_MAX_CER}) "
             f"-> {ADJUDICATION_BAND_NAME} (skipped={band_skip})")

    filter_audit = {
        "total_candidates": len(candidates),
        "cer_eval_cnt": cer_eval_cnt,
        "cer_pass_cnt": cer_pass_cnt,
        "consensus_pass_rate": round(cer_pass_cnt / float(max(1, cer_eval_cnt)), 4),
        "da_vocab_size": len(da_vocab),
        "max_dk_chars": max_dk_chars,
        "cer_mode": cer_mode,
        "min_selected": min_selected,
        "adjudication_band_exported": {
            "enabled": export_band,
            "band": [0.08, ADJUDICATION_BAND_MAX_CER],
            "band_candidates": len(band_pending),
            "exported": len(band_items),
            "by_source": dict(Counter(b["source"] for b in band_items)),
            "skipped": band_skip,
        },
        "restore_failed_excluded": {"count": len(excluded_ids), "restore_failed": sorted(restore_failed_ids), "image_missing": sorted(missing_img_ids - restore_failed_ids)},
        "gemma_pruned_by_qwen_hard_fail": {
            "enabled": bool(getattr(args, "gemma_prefilter_by_qwen", False)),
            "count": len(gemma_pruned),
            "reason_counts": dict(Counter(gemma_pruned.values())),
        },
        "teacher_runs": {"qwen_items": len(eff_candidates), "gemma_items": len(gemma_items), "vllm_workers": vllm_workers},
        "wiki_kept": len(wiki_keep),
        "off_kept": len(off_keep),
        "selected_counts": {"wikimedia_da": len(selected_wiki), "openfoodfacts_da": len(selected_off), "total": len(selected)},
        "reject_reason_counts": filter_reasons,
        "rejected_details": filter_rejected_details,
    }
    audit_local = work_dir / "p18_vision_filter_audit.json"
    _atomic_write_json(audit_local, filter_audit)
    _atomic_copy_to_drive(audit_local, save_dir / "p18_vision_filter_audit.json")

    if len(selected) < min_selected:
        raise RuntimeError(
            f"Only {len(selected)} Danish consensus (CER<=0.08 [{cer_mode}], DK lex>={p18c.DANISH_LEXICON_RATIO_MIN}, 40..{max_dk_chars} chars) "
            f"fresh images available (<{min_selected})! wiki={len(selected_wiki)}, off={len(selected_off)}, reasons={filter_reasons}"
        )

    rng = random.Random(p18c.BOOTSTRAP_SEED)
    review_10 = rng.sample(selected, min(10, len(selected)))
    out_obj = {
        "consensus_pass_rate": filter_audit["consensus_pass_rate"],
        "actual_counts": {"wikimedia_da": len(selected_wiki), "openfoodfacts_da": len(selected_off)},
        "n_selected": len(selected),
        "cer_mode": cer_mode,
        "max_dk_chars": max_dk_chars,
        "adjudication_band_exported": len(band_items),
        "adjudication_merged": False,
        "records": selected,
    }
    _atomic_write_json(out_raw150, out_obj)
    _atomic_copy_to_drive(out_raw150, save_dir / out_raw150.name)
    _atomic_write_json(
        gate1_path,
        [
            {
                "sample_id": r["sample_id"],
                "url": r["url"],
                "clean_src": r["clean_src"],
                "teacher_cer_qg": r["teacher_cer_qg"],
                "danish_lex_ratio": r["danish_lex_ratio"],
            }
            for r in review_10
        ],
    )
    if not args.approve_gate1:
        raise RuntimeError(
            f"[HUMAN GATE #1] Exported 10 sampled clean_src items -> {gate1_path}. "
            "Inspect images vs clean_src, then re-run with --approve-gate1."
        )
    return out_raw150


def _call_gemini_live_select_model(api_key: str) -> str:
    req = urllib.request.Request(
        "https://generativelanguage.googleapis.com/v1beta/models?pageSize=100",
        headers={"x-goog-api-key": api_key},
    )
    with urllib.request.urlopen(req, timeout=20) as resp:
        data = json.loads(resp.read().decode("utf-8"))
    names = [m["name"] for m in data.get("models", []) if "gemini" in m.get("name", "").lower()]
    return p18c.select_live_pinned_gemini_model(names)


def _call_gemini_translate(api_key: str, model_id: str, prompt: str, *, max_retries: int = 5) -> Tuple[str, str, str]:
    url = f"https://generativelanguage.googleapis.com/v1beta/models/{model_id}:generateContent"
    gen_cfg: Dict[str, Any] = {"temperature": 0.0, "maxOutputTokens": 4096}
    low_model = str(model_id or "").lower()
    if "gemini-4-" in low_model or "2.5-pro" in low_model:
        gen_cfg["thinkingConfig"] = {"thinkingBudget": 128}
    elif "flash" in low_model:
        gen_cfg["thinkingConfig"] = {"thinkingBudget": 0}
    body = json.dumps({
        "contents": [{"parts": [{"text": prompt}]}],
        "generationConfig": gen_cfg,
    }).encode("utf-8")

    non_retryable_reasons = {"MAX_TOKENS", "SAFETY", "RECITATION", "PROHIBITED_CONTENT", "BLOCKLIST", "SPII"}
    last_exc: Optional[Exception] = None
    for attempt in range(max_retries + 1):
        req = urllib.request.Request(
            url, data=body,
            headers={"Content-Type": "application/json", "x-goog-api-key": api_key},
            method="POST",
        )
        try:
            with urllib.request.urlopen(req, timeout=60) as resp:
                raw = json.loads(resp.read().decode("utf-8"))
            model_ver = str(raw.get("modelVersion") or model_id)
            cands = raw.get("candidates") or []
            if not cands:
                raise ValueError(f"Gemini API returned no candidates (model={model_ver}): {str(raw)[:400]}")
            cand = cands[0]
            finish_reason = str(cand.get("finishReason") or "")
            if finish_reason != "STOP":
                msg = f"Gemini API non-STOP finishReason={finish_reason!r} (model={model_ver}): {str(raw)[:400]}"
                if finish_reason in non_retryable_reasons:
                    raise RuntimeError(msg)
                raise ValueError(msg)
            parts = cand.get("content", {}).get("parts", []) or []
            text = "".join(
                str(p.get("text") or "") for p in parts if isinstance(p, Mapping) and not p.get("thought")
            ).strip()
            if not text:
                raise ValueError(
                    f"Gemini API returned empty non-thought text (model={model_ver}): {str(raw)[:400]}"
                )
            return text, model_ver, json.dumps(raw, ensure_ascii=False)
        except urllib.error.HTTPError as exc:
            err_body = ""
            try:
                err_body = exc.read().decode("utf-8", errors="replace")[:400]
            except Exception:
                pass
            if exc.code in (400, 401, 403):
                raise RuntimeError(f"Gemini API non-retryable HTTP {exc.code}: {err_body}") from exc
            if exc.code not in (429, 500, 503) or attempt >= max_retries:
                raise RuntimeError(f"Gemini API HTTP {exc.code} after {attempt} retries: {err_body}") from exc
            last_exc = exc
        except (urllib.error.URLError, TimeoutError, ConnectionResetError, ValueError) as exc:
            if attempt >= max_retries:
                raise RuntimeError(f"Gemini API failure after {attempt} retries: {exc}") from exc
            last_exc = exc
        time.sleep(2.0 * (2 ** attempt) + random.uniform(0.2, 0.8))
    raise RuntimeError(f"Gemini API failed: {last_exc}")


def _resolve_staged_paths(args: argparse.Namespace) -> Dict[str, Path]:
    nvme = Path(args.work_dir) / "staged_inputs"
    lex_local = nvme / "dk_lexicon_full_p14.db"
    aux_local = nvme / "dk_ocr_aux.db"
    if not (lex_local.is_file() and aux_local.is_file()):
        return stage_inputs(args)
    out: Dict[str, Path] = {"nvme": nvme, "lex_db": lex_local, "aux_db": aux_local}
    for tier, spec in p18c.P8_ONLINE_BASELINE_MANIFEST.items():
        p = nvme / "p8_baseline" / spec["filename"]
        if not p.is_file():
            return stage_inputs(args)
        out[f"p8_{tier}"] = p
    return out


class _CalibratedMtmdRunnerCompat:
    """Thin wrapper calling `llama-mtmd-cli` with Xiaomi-OCR-0 non-thinking config."""

    def __init__(self, p16: Any, mtmd_cli_bin: str, cfg_dir: str) -> None:
        self.p16 = p16
        self.mtmd_cli_bin = mtmd_cli_bin
        os.makedirs(cfg_dir, exist_ok=True)
        self.jinja_template = (
            "{%- if messages %}{%- for message in messages %}{{- '<|im_start|>' + message['role'] + '\\n' }}"
            "{%- if message['content'] is string %}{{- message['content'] }}{%- elif message['content'] is iterable %}"
            "{%- for item in message['content'] %}{%- if item['type'] == 'image' or item['type'] == 'image_url' or 'image' in item %}"
            "{{- '<|vision_start|><|image_pad|><|vision_end|>' }}{%- elif item['type'] == 'text' %}{{- item['text'] }}{%- endif %}{%- endfor %}"
            "{%- endif %}{{- '<|im_end|>\\n' }}{%- endfor %}{%- endif %}"
            "{%- if add_generation_prompt %}{{- '<|im_start|>assistant\\n<think>\\n\\n</think>\\n\\n' }}{%- endif %}\n"
        )
        self.jinja_path = os.path.join(cfg_dir, "xiaomi_non_thinking.jinja")
        Path(self.jinja_path).write_text(self.jinja_template, encoding="utf-8")

    def run_once(self, model_gguf: str, mmproj_gguf: str, image_path: str, *, max_predict_tokens: int, temp_dir: str) -> str:
        os.makedirs(temp_dir, exist_ok=True)
        scaled = self.p16.resize_for_xiaomi_ocr(image_path, max_long_edge=self.p16.DEFAULT_FULL_MAX_EDGE, align=self.p16.PATCH_ALIGN)
        tmp_img = os.path.join(temp_dir, f"{Path(image_path).stem}_{scaled.width}x{scaled.height}.png")
        if not os.path.isfile(tmp_img):
            scaled.save(tmp_img, format="PNG")
        prompt = f"<__media__>{self.p16.XIAOMI_OCR_USER_PROMPT}"
        cmd = [
            self.mtmd_cli_bin, "-m", model_gguf, "--mmproj", mmproj_gguf, "--image", tmp_img,
            "-p", prompt, "-c", str(self.p16.DEFAULT_N_CTX), "-n", str(int(max_predict_tokens)),
            "-t", "8", "-ngl", "99", "--temp", "0.0", "--repeat-penalty", "1.0",
            "--image-max-tokens", str(self.p16.DEFAULT_IMAGE_MAX_TOKENS),
            "--jinja", "--chat-template", self.jinja_template,
        ]
        res = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace")
        if res.returncode != 0:
            raise RuntimeError(f"llama-mtmd-cli failed (rc={res.returncode}): {(res.stderr or '')[-500:]}")
        s = res.stdout or ""
        if "<|im_start|>assistant" in s:
            s = s.split("<|im_start|>assistant", 1)[1]
        return self.p16.clean_vlm_ocr_text(s)


def _merge_adjudication_decisions(
    args: argparse.Namespace, pending_obj: Dict[str, Any], pending_path: Path, da_vocab: Set[str]
) -> Dict[str, Any]:
    """Merge Gate #1 human adjudication decisions (0.08<cer<=0.15 band + consensus drop + gt_override) once."""
    save_dir = Path(args.save_dir)
    if pending_obj.get("adjudication_merged"):
        return pending_obj
    dec_path = Path(args.adjudication_decisions) if getattr(args, "adjudication_decisions", "") else save_dir / ADJUDICATION_DECISIONS_NAME
    if not dec_path.is_file():
        _log(f"[ADJUDICATION] No decisions file ({dec_path}); keeping {len(pending_obj['records'])} consensus records")
        return pending_obj
    raw = json.loads(dec_path.read_text(encoding="utf-8"))
    decisions = raw.get("decisions", []) if isinstance(raw, dict) else list(raw)
    band_path = save_dir / ADJUDICATION_BAND_NAME
    band = {b["sample_id"]: b for b in (json.loads(band_path.read_text(encoding="utf-8")) if band_path.is_file() else [])}
    manifest = _ensure_local_candidates_manifest(args)
    cand_by_id = {c["sample_id"]: c for c in json.loads(manifest.read_text(encoding="utf-8"))["candidates"]} if manifest else {}
    imgs_dir = Path(args.work_dir) / IMGS_DIR_NAME
    max_dk_chars = max(
        int(getattr(args, "max_dk_chars", 240) or 240),
        int(pending_obj.get("max_dk_chars") or 240),
    )
    records: List[Dict[str, Any]] = list(pending_obj["records"])
    by_id = {r["sample_id"]: r for r in records}
    summary: Dict[str, Any] = {
        "decisions_file": str(dec_path),
        "accepted": 0,
        "dropped": 0,
        "consensus_dropped": 0,
        "rejected": {},
        "gt_overrides": 0,
    }

    def _rej(reason: str) -> None:
        summary["rejected"][reason] = summary["rejected"].get(reason, 0) + 1

    for d in decisions:
        sid = str(d.get("sample_id") or "")
        action = str(d.get("action") or "").strip()
        if sid in by_id and d.get("gt_override") is not None:
            r = by_id[sid]
            r.setdefault("clean_src_before_override", r["clean_src"])
            r["clean_src"] = str(d["gt_override"]).strip()
            r["gt_override_applied"] = True
            summary["gt_overrides"] += 1
            continue
        if sid in by_id and action == "drop":
            records = [r for r in records if r["sample_id"] != sid]
            del by_id[sid]
            summary["consensus_dropped"] += 1
            continue
        if action == "drop":
            summary["dropped"] += 1
            continue
        if sid not in band:
            _rej("not_in_band_export")
            continue
        b = band[sid]
        if action == "use_qwen":
            text = str(b.get("qwen_dk_text") or "")
        elif action == "use_gemma":
            text = str(b.get("gemma_dk_text") or "")
        elif action == "custom":
            text = str(d.get("text") or d.get("custom_text") or "")
        else:
            _rej(f"unknown_action:{action}")
            continue
        text = text.strip()
        if len(records) >= 150:
            _rej("cap_150")
            continue
        if not (40 <= len(text) <= max_dk_chars):
            _rej("len_out_of_range")
            continue
        chk = p18c.is_danish_text_by_lexicon(text, da_vocab)
        if not chk["ok"]:
            _rej("non_danish_lexicon_ratio")
            continue
        if any(p18c.char_5gram_jaccard(text, r["clean_src"]) > 0.5 for r in records):
            _rej("dup_5gram")
            continue
        cand = dict(cand_by_id.get(sid) or {k: b.get(k) for k in ("sample_id", "source", "url", "local_path", "rel_path")})
        if cand.get("rel_path"):
            cand["local_path"] = str(imgs_dir / cand["rel_path"])
        rec = {
            **cand,
            "clean_src": text,
            "teacher_cer_qg": b.get("alnum_cer_qg"),
            "raw_cer_qg": b.get("raw_cer_qg"),
            "danish_lex_ratio": chk["ratio"],
            "gt_source": "human_adjudicated_008_015",
            "adjudication_action": action,
        }
        records.append(rec)
        by_id[sid] = rec
        summary["accepted"] += 1

    min_selected = int(getattr(args, "min_selected", 90))
    if not (min_selected <= len(records) <= 150):
        raise RuntimeError(
            f"[ADJUDICATION] Post-merge record count {len(records)} outside [{min_selected}, 150] (summary={summary})"
        )
    pending_obj["records"] = records
    pending_obj["adjudication_merged"] = True
    pending_obj["adjudication_summary"] = summary
    pending_obj["max_dk_chars"] = max_dk_chars
    pending_obj["n_selected"] = len(records)
    pending_obj["actual_counts"] = dict(Counter(r["source"] for r in records))
    _atomic_write_json(pending_path, pending_obj)
    _atomic_copy_to_drive(pending_path, save_dir / pending_path.name)
    _log(f"[ADJUDICATION] Merged decisions: {summary}; records now {len(records)}")
    return pending_obj


def _build_gold_rule_self_check_preview(
    records: Sequence[Mapping[str, Any]],
    validate_fn: Any,
) -> Dict[str, Any]:
    """Run full-dataset `p18_rule_pass` preview on gold references before Gate #2."""
    n = len(records)
    gold_pass_count = 0
    failed_items: List[Dict[str, Any]] = []
    for r in records:
        src = str(r.get("clean_src") or "")
        hyp = str(r.get("gold_translation") or "")
        tl = str(r.get("target_lang") or "")
        legacy_ok = bool(validate_fn(src, hyp, tl))
        script_ok = bool(p18c.target_script_ok(src, hyp, tl))
        en_copy = bool(p18c.is_en_source_copy(src, hyp, tl))
        passed = bool(p18c.p18_rule_pass(validate_fn, src, hyp, tl))
        if passed:
            gold_pass_count += 1
        else:
            failed_items.append({
                "sample_id": r.get("sample_id"),
                "target_lang": tl,
                "clean_src": src,
                "gold_translation": hyp,
                "legacy_ok": legacy_ok,
                "target_script_ok": script_ok,
                "en_copy": en_copy,
            })
    pass_rate = (gold_pass_count / float(n)) if n > 0 else 0.0
    return {
        "n": n,
        "gold_pass_count": gold_pass_count,
        "gold_pass_rate": round(pass_rate, 4),
        "meets_098_gate": bool(n > 0 and pass_rate >= p18c.VERIFIER_GOLD_RULE_PASS_MIN),
        "failed_items": failed_items,
    }


def run_phase3_freeze_ocr_and_refs(args: argparse.Namespace, p16: Any, p82: Any, staged: Mapping[str, Path]) -> None:
    import tarfile

    work_dir = Path(args.work_dir)
    nvme = work_dir / "staged_inputs"
    save_dir = Path(args.save_dir)
    pending_path = work_dir / "p16_wild_real_150_gt_pending.json"
    if not pending_path.is_file() and (save_dir / pending_path.name).is_file():
        shutil.copy2(save_dir / pending_path.name, pending_path)
        _log(f"[PHASE3 FREEZE] Restored {pending_path.name} from Drive")
    pending_obj = json.loads(pending_path.read_text(encoding="utf-8"))
    pending_obj = _merge_adjudication_decisions(args, pending_obj, pending_path, p18c.load_danish_vocab_from_db(staged["lex_db"]))
    records = list(pending_obj["records"])
    imgs_dir = work_dir / IMGS_DIR_NAME
    for r in records:
        if r.get("rel_path"):
            r["local_path"] = str(imgs_dir / r["rel_path"])
    assert int(getattr(args, "min_selected", 150)) <= len(records) <= 150, f"unexpected record count {len(records)}"

    # 1) Freeze raw photos into tar
    local_tar = work_dir / "p16_wild_real_150.tar"
    if not local_tar.is_file() or args.force:
        part_tar = Path(str(local_tar) + ".part")
        with tarfile.open(part_tar, "w") as tf:
            for r in records:
                tf.add(r["local_path"], arcname=r["rel_path"])
        os.replace(part_tar, local_tar)
        _atomic_copy_to_drive(local_tar, save_dir / "p16_wild_real_150.tar", write_sha256=True)

    # 2) Build/load llama-mtmd-cli strictly cached under dkapp_p18_surgical/llama_bins_cache
    mtmd_bin_dir = p16.ensure_p16_llama_mtmd_bins(
        llama_src_dir=os.path.join(args.repo_dir, "third_party", "llama.cpp"),
        build_dir=str(work_dir / "llama_mtmd_build"),
        p16_cache_dir=str(save_dir / "llama_bins_cache"),
    )
    mtmd_bin = Path(p16.resolve_llama_bin(mtmd_bin_dir, "llama-mtmd-cli"))

    snapper = p16.DanishOcrLexiconSnapperPy(str(staged["lex_db"]), aux_db_path=str(staged["aux_db"]), enable_v2=True)
    if getattr(snapper, "_aux_conn", None) is None:
        raise RuntimeError("Snapper v2 failed to attach dk_ocr_aux.db!")

    runner = _CalibratedMtmdRunnerCompat(p16, str(mtmd_bin), str(work_dir / "mtmd_cfg"))
    ocr_tmp = str(work_dir / "p18_mode4_tmp")
    model_gguf = str(nvme / "p16_exports" / "Xiaomi-OCR-0-DKApp-P16.Q5_K_M.gguf")
    mmproj_gguf = str(nvme / "p16_exports" / "Xiaomi-OCR-0-DKApp-P16.mmproj-q8_0.gguf")

    ocr_ckpt_path = work_dir / "p18_mode4_ocr_ckpt.json"
    ocr_ckpt_drive = save_dir / "p18_mode4_ocr_ckpt.json"
    if not args.force and not ocr_ckpt_path.is_file() and ocr_ckpt_drive.is_file():
        shutil.copy2(ocr_ckpt_drive, ocr_ckpt_path)
        _log(f"[PHASE3 FREEZE] Restored {ocr_ckpt_path.name} from Drive")
    ocr_ckpt: Dict[str, Any] = (
        json.loads(ocr_ckpt_path.read_text(encoding="utf-8"))
        if (ocr_ckpt_path.is_file() and not args.force)
        else {"real_150": {}, "dev_17": {}}
    )

    eval_wild_dir = work_dir / "eval_p16_wild_extracted"
    p16.extract_tar_once(str(nvme / "p16_meta" / "eval_p16_wild.tar"), str(eval_wild_dir))
    eval_locked = json.loads((nvme / "p16_meta" / "eval_p16_gt_locked.json").read_text(encoding="utf-8")).get("records") or []

    def _find_dev17_image(er: Mapping[str, Any]) -> Path:
        cands_rel = [str(er.get("rel_path") or "").strip(), f"eval/{er['sample_id']}.jpg", f"{er['sample_id']}.jpg"]
        for rel in cands_rel:
            if rel and (eval_wild_dir / rel).is_file():
                return eval_wild_dir / rel
        hits = list(eval_wild_dir.rglob(f"{er['sample_id']}.*"))
        if hits:
            return hits[0]
        raise RuntimeError(f"Missing extracted eval_p16_wild image for {er['sample_id']} in {eval_wild_dir}")

    ocr_empty = 0
    cers: List[float] = []
    dev_meta_rows: List[Dict[str, Any]] = []
    new_ocr_done = 0
    try:
        for idx_r, r in enumerate(records, 1):
            sid = r["sample_id"]
            if sid in ocr_ckpt["real_150"]:
                noisy = str(ocr_ckpt["real_150"][sid]["noisy_src"])
                meta = dict(ocr_ckpt["real_150"][sid]["mode4_meta"])
            else:
                noisy, meta = p18c.run_mode4_ocr_exact(p16, runner, model_gguf, mmproj_gguf, r["local_path"], snapper, ocr_tmp)
                ocr_ckpt["real_150"][sid] = {"noisy_src": noisy, "mode4_meta": meta}
                _atomic_write_json(ocr_ckpt_path, ocr_ckpt, write_sha256=False)
                new_ocr_done += 1
                if new_ocr_done % 10 == 0 or idx_r == len(records):
                    _log(f"[PHASE3 MODE4] real {idx_r}/{len(records)} (new={new_ocr_done}, sid={sid})")
                if new_ocr_done % 25 == 0:
                    _atomic_copy_to_drive(ocr_ckpt_path, ocr_ckpt_drive, write_sha256=False)
                    _log(f"[PHASE3 MODE4] Synced OCR ckpt to Drive (real={len(ocr_ckpt['real_150'])}/{len(records)})")
            if meta["is_empty"]:
                ocr_empty += 1
            cer = float(p16.normalized_cer(noisy, r["clean_src"], collapse_ws=True))
            r["noisy_src"] = noisy
            r["ocr_cer"] = round(cer, 5)
            r["mode4_meta"] = meta
            cers.append(cer)

        for er in eval_locked:
            if er.get("scene_group") == "anti_reg_en_zh" or str(er.get("sample_id", "")).startswith("anti_reg_"):
                continue
            gt = str(er.get("ground_truth") or "").strip()
            if not gt:
                continue
            sid = str(er["sample_id"])
            dk_seg = p18c.extract_dk_section_text(gt)[:220].strip()
            if sid in ocr_ckpt["dev_17"]:
                noisy_seg = str(ocr_ckpt["dev_17"][sid]["noisy_src"])
                meta_d = dict(ocr_ckpt["dev_17"][sid]["mode4_meta"])
            else:
                img_p = _find_dev17_image(er)
                noisy_full, meta_d = p18c.run_mode4_ocr_exact(p16, runner, model_gguf, mmproj_gguf, str(img_p), snapper, ocr_tmp)
                noisy_seg = p18c.extract_dk_section_text(noisy_full)[:220].strip()
                ocr_ckpt["dev_17"][sid] = {"noisy_src": noisy_seg, "mode4_meta": meta_d}
                _atomic_write_json(ocr_ckpt_path, ocr_ckpt, write_sha256=False)
                new_ocr_done += 1
                if new_ocr_done % 25 == 0:
                    _atomic_copy_to_drive(ocr_ckpt_path, ocr_ckpt_drive, write_sha256=False)
                    _log(f"[PHASE3 MODE4] Synced OCR ckpt to Drive (real={len(ocr_ckpt['real_150'])}, dev={len(ocr_ckpt['dev_17'])})")
            dev_meta_rows.append({
                "sample_id": sid,
                "clean_src": dk_seg,
                "noisy_src": noisy_seg,
                "mode4_meta": meta_d,
            })
        if ocr_ckpt_path.is_file() and (new_ocr_done > 0 or not ocr_ckpt_drive.is_file()):
            _atomic_copy_to_drive(ocr_ckpt_path, ocr_ckpt_drive, write_sha256=False)
            _log(f"[PHASE3 MODE4] Final OCR ckpt synced to Drive (real={len(ocr_ckpt['real_150'])}, dev={len(ocr_ckpt['dev_17'])})")
    finally:
        snapper.close()

    # 3) Gemini GA ref generation (120 DA->ZH + 30 DA->EN + dev_17) with resumable JSONL ckpt
    api_key = os.environ.get("GEMINI_API_KEY", "").strip()
    if not api_key:
        raise RuntimeError("GEMINI_API_KEY must be set in Colab environment for Phase 3 ref generation!")
    pinned_model = _call_gemini_live_select_model(api_key)
    _log(f"[GEMINI PINNED] Live GA model selected: {pinned_model}")

    refs_ckpt_p = save_dir / "p16_wild_real_150_refs_ckpt.jsonl"
    dev_ckpt_p = save_dir / "p16_wild_dev_17_refs_ckpt.jsonl"
    if args.force:
        refs_ckpt_p.unlink(missing_ok=True)
        dev_ckpt_p.unlink(missing_ok=True)

    refs_by_id: Dict[str, Dict[str, Any]] = {}
    if refs_ckpt_p.is_file():
        for row in _load_jsonl(refs_ckpt_p):
            refs_by_id[str(row["sample_id"])] = row
        _log(f"[GEMINI RESUME] Loaded {len(refs_by_id)}/{len(records)} cached refs from {refs_ckpt_p.name}")

    tlang_map = p18c.assign_target_langs_120zh_30en([r["sample_id"] for r in records], seed=p18c.BOOTSTRAP_SEED)
    refs_raw: List[Dict[str, Any]] = []
    with open(refs_ckpt_p, "a", encoding="utf-8") as ck_wf:
        for r in records:
            sid = r["sample_id"]
            tl = tlang_map[sid]
            if sid in refs_by_id:
                item_raw = refs_by_id[sid]
                ref_txt = str(item_raw["ref_text"])
                qc = dict(item_raw["rule_qc"])
            else:
                prompt = p18c.build_gemini_ref_prompt(r["clean_src"], tl)
                ref_txt, model_ver, raw_resp = _call_gemini_translate(api_key, pinned_model, prompt)
                qc = p18c.check_ref_translation_rules(r["clean_src"], ref_txt, tl)
                item_raw = {
                    "sample_id": sid,
                    "target_lang": tl,
                    "requested_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
                    "model_id": pinned_model,
                    "model_version": model_ver,
                    "prompt": prompt,
                    "ref_text": ref_txt,
                    "raw_response": raw_resp,
                    "rule_qc": qc,
                }
                ck_wf.write(json.dumps(item_raw, ensure_ascii=False) + "\n")
                ck_wf.flush()
                os.fsync(ck_wf.fileno())
                refs_by_id[sid] = item_raw
            r["target_lang"] = tl
            r["gold_translation"] = ref_txt
            r["ref_rule_qc"] = qc
            refs_raw.append(item_raw)

    dev_by_id: Dict[str, Dict[str, Any]] = {}
    if dev_ckpt_p.is_file():
        for row in _load_jsonl(dev_ckpt_p):
            dev_by_id[str(row["sample_id"])] = row

    dev_rows: List[Dict[str, Any]] = []
    with open(dev_ckpt_p, "a", encoding="utf-8") as dev_wf:
        for dr in dev_meta_rows:
            sid = dr["sample_id"]
            if sid in dev_by_id:
                row_d = dict(dev_by_id[sid])
                row_d["noisy_src"] = dr["noisy_src"]
                row_d["mode4_meta"] = dr["mode4_meta"]
            else:
                ref_txt, model_ver, _ = _call_gemini_translate(
                    api_key, pinned_model, p18c.build_gemini_ref_prompt(dr["clean_src"], "中文")
                )
                row_d = {
                    "sample_id": sid,
                    "clean_src": dr["clean_src"],
                    "noisy_src": dr["noisy_src"],
                    "mode4_meta": dr["mode4_meta"],
                    "target_lang": "中文",
                    "gold_translation": ref_txt,
                    "model_version": model_ver,
                }
                dev_wf.write(json.dumps(row_d, ensure_ascii=False) + "\n")
                dev_wf.flush()
                os.fsync(dev_wf.fileno())
                dev_by_id[sid] = row_d
            dev_rows.append(row_d)

    # MetricX-24 QE marking only (no Hy-MT selection!)
    scorer = p82.StandaloneMetricX24Scorer(model_name=METRICX_MODEL_ID, batch_size=12)
    try:
        qe_scores = scorer.score_batch([(r["clean_src"], r["gold_translation"], None) for r in records])
    finally:
        scorer.unload()
    for r, qe in zip(records, qe_scores):
        r["ref_qe_score"] = round(float(qe), 4)

    worst10 = sorted(records, key=lambda x: x["ref_qe_score"], reverse=True)[:10]
    rng = random.Random(p18c.BOOTSTRAP_SEED + 1)
    rand10 = rng.sample(records, min(10, len(records)))
    gold_rule_preview = _build_gold_rule_self_check_preview(records, p82.validate_danish_rules)

    _atomic_write_jsonl(work_dir / "p16_wild_real_150_refs_raw.jsonl", refs_raw)
    _atomic_copy_to_drive(work_dir / "p16_wild_real_150_refs_raw.jsonl", save_dir / "p16_wild_real_150_refs_raw.jsonl")
    pending_lock_local = work_dir / "p16_wild_real_150_pending_lock.json"
    _atomic_write_json(pending_lock_local, {
        "ocr_empty_count": ocr_empty,
        "mean_ocr_cer": round(float(np.mean(cers)), 5),
        "noisy_ne_clean_pct": round(100.0 * sum(1 for r in records if r["noisy_src"] != r["clean_src"]) / float(len(records)), 2),
        "consensus_pass_rate": pending_obj["consensus_pass_rate"],
        "actual_counts": pending_obj["actual_counts"],
        "pinned_gemini_model": pinned_model,
        "records": records,
        "dev_17": dev_rows,
    })
    _atomic_copy_to_drive(pending_lock_local, save_dir / pending_lock_local.name)
    _atomic_write_json(save_dir / "human_gate2_refs_20.json", {
        "worst10_qe": [
            {
                "sample_id": r["sample_id"],
                "target_lang": r["target_lang"],
                "clean_src": r["clean_src"],
                "gold_translation": r["gold_translation"],
                "qe": r["ref_qe_score"],
                "qc": r["ref_rule_qc"],
            }
            for r in worst10
        ],
        "random10": [
            {
                "sample_id": r["sample_id"],
                "target_lang": r["target_lang"],
                "clean_src": r["clean_src"],
                "gold_translation": r["gold_translation"],
                "qe": r["ref_qe_score"],
                "qc": r["ref_rule_qc"],
            }
            for r in rand10
        ],
        "gold_rule_self_check_preview": gold_rule_preview,
    })
    _log(
        f"[PHASE3 GATE2 PREVIEW] gold_rule_self_check={gold_rule_preview['gold_pass_count']}/{gold_rule_preview['n']} "
        f"({gold_rule_preview['gold_pass_rate']:.4f}, meets_098_gate={gold_rule_preview['meets_098_gate']}), "
        f"mean_ocr_cer={round(float(np.mean(cers)), 5)}, ocr_empty={ocr_empty}"
    )
    if not args.approve_gate2:
        raise RuntimeError(
            f"[HUMAN GATE #2] Exported worst-10 QE + random-10 refs -> {save_dir / 'human_gate2_refs_20.json'}. "
            "Review & record any fixes in ref_fix_log.json, then re-run with --approve-gate2."
        )


def run_phase3_lock_dataset(args: argparse.Namespace) -> None:
    work_dir = Path(args.work_dir)
    save_dir = Path(args.save_dir)
    pending_lock_local = work_dir / "p16_wild_real_150_pending_lock.json"
    pending_lock_drive = save_dir / pending_lock_local.name
    if not pending_lock_local.is_file() and pending_lock_drive.is_file():
        exp_sha = _read_sha256_sidecar(pending_lock_drive)
        pending_lock_local.parent.mkdir(parents=True, exist_ok=True)
        tmp = Path(str(pending_lock_local) + ".part")
        shutil.copyfile(pending_lock_drive, tmp)
        if exp_sha:
            p18c.verify_file_sha256(tmp, exp_sha)
        os.replace(tmp, pending_lock_local)
        _log(f"[PHASE3 LOCK] Restored {pending_lock_local.name} from Drive")
    pending = json.loads(pending_lock_local.read_text(encoding="utf-8"))
    records = list(pending["records"])

    fix_log_path = save_dir / "ref_fix_log.json"
    if fix_log_path.is_file():
        fixes = {x["sample_id"]: x["fixed_translation"] for x in json.loads(fix_log_path.read_text(encoding="utf-8"))}
        for r in records:
            if r["sample_id"] in fixes:
                r["gold_translation"] = str(fixes[r["sample_id"]]).strip()

    assert int(getattr(args, "min_selected", 150)) <= len(records) <= 150, f"unexpected record count {len(records)}"
    assert all(str(r.get("clean_src") or "").strip() for r in records)
    assert all(str(r.get("gold_translation") or "").strip() for r in records)

    n_rec = len(records)
    local_150 = work_dir / "p16_wild_real_150.jsonl"
    local_dev17 = work_dir / "p16_wild_dev_17.jsonl"
    _atomic_write_jsonl(local_150, records)
    _atomic_write_jsonl(local_dev17, pending["dev_17"])
    _atomic_copy_to_drive(local_150, save_dir / "p16_wild_real_150.jsonl")
    _atomic_copy_to_drive(local_150, save_dir / f"p16_wild_real_n{n_rec}.jsonl")
    _atomic_copy_to_drive(local_dev17, save_dir / "p16_wild_dev_17.jsonl")
    count_summary = {
        "n_records": n_rec,
        "by_source": dict(Counter(str(r.get("source")) for r in records)),
        "by_gt_source": dict(Counter(str(r.get("gt_source") or "dual_teacher_consensus") for r in records)),
        "canonical_file": "p16_wild_real_150.jsonl",
        "n_named_file": f"p16_wild_real_n{n_rec}.jsonl",
    }
    _atomic_write_json(work_dir / "p16_wild_real_count_summary.json", count_summary)
    _atomic_copy_to_drive(work_dir / "p16_wild_real_count_summary.json", save_dir / "p16_wild_real_count_summary.json")
    _log(f"[PHASE3 LOCKED] p16_wild_real_150.jsonl (n={n_rec}, {count_summary['by_gt_source']}, "
         f"mean_ocr_cer={pending['mean_ocr_cer']}, ocr_empty={pending['ocr_empty_count']})")


# ---------------------------------------------------------------------------
# Phase 4: C++ JNI Evaluator, Left-Pad Gate, Alpha-Sweep, COMET & 4-Tier Export
# ---------------------------------------------------------------------------

def _ensure_phase4_model_and_ckpts(args: argparse.Namespace) -> Tuple[Path, Path, Path]:
    """Ensure final P8.1/P8.2 LoRA checkpoints and base HF model exist locally on NVMe."""
    work_dir = Path(args.work_dir)
    save_dir = Path(args.save_dir)
    local_ckpts: List[Path] = []
    for cname in ("p8_1_final_step_00312.pt", "p8_2_final_step_00250.pt"):
        loc = work_dir / "final_ckpts" / cname
        drv = save_dir / "final_ckpts" / cname
        if not loc.is_file():
            if not drv.is_file():
                raise RuntimeError(f"Missing final checkpoint locally ({loc}) and on Drive ({drv})")
            exp_sha = _read_sha256_sidecar(drv)
            if not exp_sha:
                raise RuntimeError(f"Missing/empty SHA-256 sidecar for {drv}; refusing to restore checkpoint")
            _stage_file_once(drv, loc, expected_sha=exp_sha)
            Path(str(loc) + ".sha256").write_text(f"{exp_sha}  {loc.name}\n", encoding="utf-8")
            _log(f"[PHASE4 RESTORE] Restored {cname} from Drive (sha256={exp_sha[:12]}...)")
        else:
            exp_sha = _read_sha256_sidecar(loc) or _read_sha256_sidecar(drv)
            if exp_sha:
                p18c.verify_file_sha256(loc, exp_sha)
        local_ckpts.append(loc)

    orig_hf_dir = work_dir / "hy_mt3_1p8b_base"
    if not (orig_hf_dir / "model.safetensors").is_file():
        from huggingface_hub import snapshot_download

        _log(f"[PHASE4 RESTORE] Downloading {STUDENT_REPO} -> {orig_hf_dir} ...")
        snapshot_download(repo_id=STUDENT_REPO, local_dir=str(orig_hf_dir))
    if not (orig_hf_dir / "model.safetensors").is_file():
        raise RuntimeError(f"Base model safetensors missing after snapshot_download: {orig_hf_dir}")
    return orig_hf_dir, local_ckpts[0], local_ckpts[1]


def _build_jni_batch_eval_bin(repo_dir: str, work_dir: Path) -> Path:
    src_dir = Path(repo_dir) / "tools" / "p18_jni_batch_eval"
    bld_dir = work_dir / "p18_jni_batch_eval_build"
    exe = bld_dir / "p18_jni_batch_eval"
    latest_src_mtime = max(
        (p.stat().st_mtime for p in (src_dir / "main.cpp", src_dir / "CMakeLists.txt") if p.is_file()),
        default=0.0,
    )
    if exe.is_file() and exe.stat().st_mtime >= latest_src_mtime:
        return exe
    cmake_cache = bld_dir / "CMakeCache.txt"
    cmake_lists = src_dir / "CMakeLists.txt"
    need_configure = (
        not cmake_cache.is_file()
        or (cmake_lists.is_file() and cmake_lists.stat().st_mtime > cmake_cache.stat().st_mtime)
    )
    if need_configure:
        _log("[BUILD] Configuring tools/p18_jni_batch_eval with GGML_CUDA=ON ...")
        subprocess.run(
            ["cmake", "-S", str(src_dir), "-B", str(bld_dir), "-DGGML_CUDA=ON", "-DCMAKE_CUDA_ARCHITECTURES=native"],
            check=True,
        )
    else:
        _log("[BUILD] Incremental rebuild of tools/p18_jni_batch_eval ...")
    n_jobs = str(max(4, os.cpu_count() or 8))
    subprocess.run(["cmake", "--build", str(bld_dir), "--config", "Release", "-j", n_jobs, "--target", "p18_jni_batch_eval"], check=True)
    if not exe.is_file():
        raise RuntimeError(f"p18_jni_batch_eval build succeeded but binary missing at {exe}")
    return exe


def _run_jni_batch_eval(exe: Path, gguf_path: Path, prompts: Sequence[str], work_dir: Path, tag: str) -> List[str]:
    in_p = work_dir / f"jni_in_{tag}.jsonl"
    out_p = work_dir / f"jni_out_{tag}.jsonl"
    _atomic_write_jsonl(in_p, [{"id": i, "prompt": pr} for i, pr in enumerate(prompts)], write_sha256=False)
    subprocess.run([str(exe), "--model", str(gguf_path), "--in-jsonl", str(in_p), "--out-jsonl", str(out_p), "--ngl", "99", "--max-new-tokens", "256"], check=True)
    rows = _load_jsonl(out_p)
    by_id = {int(r["id"]): str(r["pred"]) for r in rows}
    if len(by_id) != len(prompts):
        raise RuntimeError(f"p18_jni_batch_eval count mismatch on {tag}: {len(by_id)} != {len(prompts)}")
    return [by_id[i] for i in range(len(prompts))]


FULL_REF_SUITES = frozenset({"clean_pure", "p16_wild_real_150", "p16_wild_dev_17"})


def _mean_or_none(vals: Sequence[float], digits: int = 5) -> Optional[float]:
    return round(float(np.mean(vals)), digits) if vals else None


def _collect_suite_forbid_keys(suites: Mapping[str, Mapping[str, Any]]) -> Set[str]:
    keys: Set[str] = set()
    for sd in suites.values():
        for s, r in zip(sd["clean_srcs"], sd["refs"]):
            if s:
                keys.add(re.sub(r"\s+", " ", str(s).strip().lower()))
            if r is not None and str(r).strip():
                keys.add(re.sub(r"\s+", " ", str(r).strip().lower()))
    keys.discard("")
    return keys


def _prepare_eval_suites(p82: Any, nvme: Path, save_dir: Path) -> Dict[str, Dict[str, Any]]:
    raw_specs = {
        "clean_pure": (_load_jsonl(nvme / "p82" / "p8_2_eval_clean_pure.jsonl"), False),
        "p11_aligned": (_load_jsonl(nvme / "p82" / "p8_2_eval_p11_aligned.jsonl"), True),
        "p11_aligned_clean_src": (_load_jsonl(nvme / "p82" / "p8_2_eval_p11_aligned.jsonl"), False),
        "p16_wild_real_150": (_load_jsonl(save_dir / "p16_wild_real_150.jsonl"), True),
        "p16_wild_dev_17": (_load_jsonl(save_dir / "p16_wild_dev_17.jsonl"), True),
        "p12_wild": (_load_jsonl(nvme / "p15" / "a100_p15_eval_p12_wild.jsonl"), True),
    }
    prepared: Dict[str, Dict[str, Any]] = {}
    for sn, (rows, use_noisy) in raw_specs.items():
        prompts: List[str] = []
        clean_srcs: List[str] = []
        refs: List[Optional[str]] = []
        tlangs: List[str] = []
        empty_mask: List[bool] = []
        ocr_empty_count = 0
        for r in rows:
            tl = p82.normalize_target_lang(str(r.get("target_lang") or "中文"))
            cs = str(r.get("clean_src") or r.get("ref_text") or r.get("src") or "").strip()
            if not cs:
                raise RuntimeError(f"Suite {sn} contains empty clean_src row!")
            raw_ref = str(r.get("gold_translation") or r.get("reference") or r.get("target") or "").strip()
            if sn in FULL_REF_SUITES and not raw_ref:
                raise RuntimeError(f"Full-ref suite {sn} contains empty ref row!")
            ref: Optional[str] = raw_ref if raw_ref else None
            if use_noisy:
                if "noisy_src" in r:
                    inp = str(r["noisy_src"] or "").strip()
                elif "noisy_input" in r:
                    inp = str(r["noisy_input"] or "").strip()
                else:
                    inp = cs
            else:
                inp = cs

            if not inp:
                ocr_empty_count += 1
                empty_mask.append(True)
                prompts.append("")
            else:
                empty_mask.append(False)
                prompts.append(p82.build_hymt3_prompt(inp, tl, None))
            clean_srcs.append(cs)
            refs.append(ref)
            tlangs.append(tl)
        if not prompts:
            raise RuntimeError(f"Suite {sn} is empty!")
        ref_count = sum(1 for x in refs if x is not None)
        _log(
            f"[SUITE {sn}] n={len(prompts)}, ref_count={ref_count}/{len(prompts)}, "
            f"use_noisy={use_noisy}, ocr_empty_count={ocr_empty_count}"
        )
        prepared[sn] = {
            "prompts": prompts,
            "clean_srcs": clean_srcs,
            "refs": refs,
            "ref_count": ref_count,
            "tlangs": tlangs,
            "empty_input_mask": empty_mask,
            "ocr_empty_count": ocr_empty_count,
        }
    return prepared


def _batch_generate_bf16(mtf: Any, model: Any, tokenizer: Any, prompts: Sequence[str], *, batch_size: int = 48, explicit_pos_ids: bool = False) -> List[str]:
    import torch
    from transformers import LogitsProcessorList

    if not prompts:
        return []
    device = next(model.parameters()).device
    seqs = [[HY_BOS_ID, HY_USER_ID] + tokenizer.encode(p, add_special_tokens=False) + [HY_ASSISTANT_ID] for p in prompts]
    order = sorted(range(len(seqs)), key=lambda i: len(seqs[i]))
    outs: List[str] = [""] * len(seqs)
    stop_set = {HY_EOS_ID, HY_PAD_ID, HY_BOS_ID}

    for b0 in range(0, len(order), batch_size):
        b_idx = order[b0 : b0 + batch_size]
        b_seqs = [seqs[i] for i in b_idx]
        max_l = max(len(s) for s in b_seqs)
        in_ids = torch.full((len(b_seqs), max_l), HY_PAD_ID, dtype=torch.long, device=device)
        attn_m = torch.zeros((len(b_seqs), max_l), dtype=torch.long, device=device)
        for r_i, s in enumerate(b_seqs):
            pad_l = max_l - len(s)
            in_ids[r_i, pad_l:] = torch.tensor(s, dtype=torch.long, device=device)
            attn_m[r_i, pad_l:] = 1
        gen_kwargs: Dict[str, Any] = {
            "input_ids": in_ids,
            "attention_mask": attn_m,
            "max_new_tokens": 256,
            "do_sample": False,
            "repetition_penalty": 1.0,
            "logits_processor": LogitsProcessorList([mtf.LlamaCppRepeatPenaltyProcessor(prompt_len=max_l, last_n=64, penalty=1.05)]),
            "pad_token_id": HY_PAD_ID,
            "eos_token_id": [HY_EOS_ID],
        }
        if explicit_pos_ids:
            gen_kwargs["position_ids"] = (attn_m.cumsum(dim=-1) - 1).clamp(min=0)
        with torch.amp.autocast("cuda", dtype=torch.bfloat16):
            gen = model.generate(**gen_kwargs)
        gen_cpu = gen[:, max_l:].cpu().tolist()
        for r_i, orig_i in enumerate(b_idx):
            toks = []
            for tid in gen_cpu[r_i]:
                if tid in stop_set:
                    break
                toks.append(tid)
            txt = tokenizer.decode(toks, skip_special_tokens=True, clean_up_tokenization_spaces=False).strip()
            for sp in ("<｜hy_place▁holder▁no▁2｜>", "<｜hy_Assistant｜>", "<｜hy_End｜>"):
                txt = txt.replace(sp, "")
            outs[orig_i] = txt.strip()
    return outs


def _verify_left_padding_consistency(mtf: Any, model: Any, tokenizer: Any, clean_holdout: Sequence[Mapping[str, Any]]) -> Tuple[int, bool]:
    rng = random.Random(p18c.BOOTSTRAP_SEED)
    ordered = sorted(clean_holdout, key=lambda c: len(c["prompt"]))
    sample = ordered[:4] + ordered[-4:] + rng.sample(ordered[4:-4], 24)
    prompts = [c["prompt"] for c in sample]
    ref_bs1 = _batch_generate_bf16(mtf, model, tokenizer, prompts, batch_size=1)
    bs48 = _batch_generate_bf16(mtf, model, tokenizer, prompts, batch_size=48, explicit_pos_ids=False)
    if bs48 == ref_bs1:
        _log("[LEFT-PAD CHECK] 32/32 exact match at batch_size=48.")
        return 48, False
    bs48_pos = _batch_generate_bf16(mtf, model, tokenizer, prompts, batch_size=48, explicit_pos_ids=True)
    if bs48_pos == ref_bs1:
        _log("[LEFT-PAD CHECK] 32/32 exact match with explicit position_ids at batch_size=48.")
        return 48, True
    _log("[LEFT-PAD CHECK] Batch left-padding diverged; falling back to exact batch_size=1.")
    return 1, False


_COMET_SUBPROCESS_SCRIPT = """
import gc, json, sys, torch
from comet import download_model, load_from_checkpoint

in_path, out_path, model_id = sys.argv[1], sys.argv[2], sys.argv[3]
with open(in_path, "r", encoding="utf-8") as rf:
    payload = json.load(rf)
ckpt_path = download_model(model_id)
comet_model = load_from_checkpoint(ckpt_path)
gpus = 1 if torch.cuda.is_available() else 0
out = {}
try:
    for tag, suite_map in payload.items():
        out[tag] = {}
        for sn, rows in suite_map.items():
            if not rows:
                out[tag][sn] = []
                continue
            res = comet_model.predict(rows, batch_size=32, gpus=gpus)
            out[tag][sn] = [float(x) for x in res.scores]
finally:
    del comet_model
    gc.collect()
    if torch.cuda.is_available():
        torch.cuda.empty_cache()
with open(out_path, "w", encoding="utf-8") as wf:
    json.dump(out, wf, ensure_ascii=False)
"""


def _score_comet_all_tags(
    suites: Mapping[str, Mapping[str, Any]],
    all_hyps: Mapping[str, Mapping[str, Any]],
    tags: Sequence[str],
    *,
    comet_python: str = "",
) -> Dict[str, Dict[str, List[float]]]:
    comet_py = str(comet_python or "").strip()
    if comet_py:
        import tempfile

        payload: Dict[str, Dict[str, List[Dict[str, str]]]] = {
            t: {
                sn: [
                    {"src": s, "mt": h, "ref": r}
                    for s, h, r in zip(sd["clean_srcs"], all_hyps[t]["suites"][sn], sd["refs"])
                    if r is not None
                ]
                for sn, sd in suites.items()
            }
            for t in tags
        }
        with tempfile.TemporaryDirectory(prefix="p18_comet_") as td:
            in_p = Path(td) / "comet_in.json"
            out_p = Path(td) / "comet_out.json"
            in_p.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")
            _log(f"[COMET] Scoring {len(tags)} tags x {len(suites)} suites via isolated python: {comet_py}")
            subprocess.run(
                [comet_py, "-c", _COMET_SUBPROCESS_SCRIPT, str(in_p), str(out_p), p18c.COMET_MODEL_ID],
                check=True,
            )
            raw_out = json.loads(out_p.read_text(encoding="utf-8"))
        out_sub: Dict[str, Dict[str, List[float]]] = {}
        for t in tags:
            out_sub[t] = {}
            for sn, sd in suites.items():
                vals = [float(x) for x in raw_out[t][sn]]
                exp_ref_n = int(sd["ref_count"]) if "ref_count" in sd else sum(1 for r in sd["refs"] if r is not None)
                if len(vals) != exp_ref_n:
                    raise RuntimeError(
                        f"COMET subprocess count mismatch on {t}/{sn}: {len(vals)} != {exp_ref_n}"
                    )
                out_sub[t][sn] = vals
        return out_sub

    import torch
    from comet import download_model, load_from_checkpoint

    ckpt_path = download_model(p18c.COMET_MODEL_ID)
    comet_model = load_from_checkpoint(ckpt_path)
    gpus = 1 if torch.cuda.is_available() else 0
    out: Dict[str, Dict[str, List[float]]] = {t: {} for t in tags}
    try:
        for t in tags:
            for sn, sd in suites.items():
                data = [
                    {"src": s, "mt": h, "ref": r}
                    for s, h, r in zip(sd["clean_srcs"], all_hyps[t]["suites"][sn], sd["refs"])
                    if r is not None
                ]
                if not data:
                    out[t][sn] = []
                    continue
                res = comet_model.predict(data, batch_size=32, gpus=gpus)
                out[t][sn] = [float(x) for x in res.scores]
    finally:
        del comet_model
        gc.collect()
        if torch.cuda.is_available():
            torch.cuda.empty_cache()
    return out


def run_phase4a_sweep(args: argparse.Namespace, mtf: Any, p82: Any, staged: Mapping[str, Path]) -> Optional[str]:
    import torch
    from transformers import AutoTokenizer

    work_dir = Path(args.work_dir)
    nvme = work_dir / "staged_inputs"
    save_dir = Path(args.save_dir)
    preds_dir = save_dir / "p18_eval_preds"
    preds_dir.mkdir(parents=True, exist_ok=True)
    orig_hf_dir, ck1, ck2 = _ensure_phase4_model_and_ckpts(args)

    raw_holdout = json.loads((nvme / "p82" / "p8_2_holdout_160.json").read_text(encoding="utf-8"))
    clean_holdout = mtf.fix_holdout_glossary_track(raw_holdout)
    gl_items = [c for c in clean_holdout if c.get("track") == "glossary"]
    assert len(gl_items) == 40
    seen_keys = set(json.loads((nvme / "p82" / "p8_2_baseline_seen_keys.json").read_text(encoding="utf-8")))
    h160_prompts = [c["prompt"] for c in clean_holdout]

    suites = _prepare_eval_suites(p82, nvme, save_dir)
    self_check = p18c.run_rule_and_glossary_self_check(
        suites, p82.validate_danish_rules, gl_items, mtf.score_glossary_track
    )
    self_check_local = work_dir / "p18_verifier_self_check.json"
    self_check_drive = save_dir / "p18_verifier_self_check.json"
    _atomic_write_json(self_check_local, self_check)
    _atomic_copy_to_drive(self_check_local, self_check_drive)
    if not self_check["ok"]:
        raise RuntimeError("[VERIFIER SELF-CHECK FAILED] " + "; ".join(self_check["failures"]))

    jni_exe = _build_jni_batch_eval_bin(args.repo_dir, work_dir)
    _, bin_dir, _ = p82.resolve_llama_cpp_toolchain(work_dir)

    hyps_cache_path = save_dir / "p18_alpha_sweep_hyps.json"
    all_hyps: Dict[str, Any] = json.loads(hyps_cache_path.read_text(encoding="utf-8")) if (hyps_cache_path.is_file() and not args.force) else {}

    # Revision #6: P8 Q8_0 dual-decode (JNI gate + llama-server alignment diagnostic)
    if "p8_q8_jni" not in all_hyps:
        all_hyps["p8_q8_jni"] = {
            "holdout_160": _run_jni_batch_eval(jni_exe, staged["p8_Q8_0"], h160_prompts, work_dir, "p8_q8_h160"),
            "suites": {
                sn: p18c.translate_with_empty_ocr_mask(
                    sd["prompts"],
                    sd["empty_input_mask"],
                    lambda ps, _sn=sn: _run_jni_batch_eval(jni_exe, staged["p8_Q8_0"], ps, work_dir, f"p8_q8_{_sn}"),
                )
                for sn, sd in suites.items()
            },
        }
        _atomic_write_json(hyps_cache_path, all_hyps)
    if "p8_q8_server" not in all_hyps:
        all_hyps["p8_q8_server"] = {
            "holdout_160": p82.gguf_translate_batch_via_server(h160_prompts, staged["p8_Q8_0"], bin_dir, work_dir),
            "suites": {
                sn: p18c.translate_with_empty_ocr_mask(
                    sd["prompts"],
                    sd["empty_input_mask"],
                    lambda ps: p82.gguf_translate_batch_via_server(ps, staged["p8_Q8_0"], bin_dir, work_dir),
                )
                for sn, sd in suites.items()
            },
        }
        _atomic_write_json(hyps_cache_path, all_hyps)

    # 7-point BF16 alpha-sweep on single in-memory model
    tokenizer = AutoTokenizer.from_pretrained(str(orig_hf_dir))
    lora_p81 = p18c.load_lora_ab_fp32(ck1, expected_r=64)
    lora_p82 = p18c.load_lora_ab_fp32(ck2, expected_r=64)

    need_alphas = [a for a in p18c.ALPHA_GRID if f"alpha_{a:.2f}" not in all_hyps]
    if need_alphas:
        model = p82.load_causal_lm_bf16(str(orig_hf_dir)).eval()
        base_snap = {k_w: p.detach().cpu().clone() for k_w, p in model.named_parameters() if k_w in lora_p81}
        p18c.apply_soup_alpha_inplace(model, base_snap, lora_p81, lora_p82, alpha=need_alphas[0])
        bs, use_pos = _verify_left_padding_consistency(mtf, model, tokenizer, clean_holdout)
        all_hyps["_left_pad_check"] = {"batch_size": bs, "explicit_pos_ids": use_pos}
        for alpha in need_alphas:
            tag = f"alpha_{alpha:.2f}"
            _log(f"[ALPHA SWEEP] Generating BF16 predictions for {tag} (bs={bs}, explicit_pos={use_pos}) ...")
            p18c.apply_soup_alpha_inplace(model, base_snap, lora_p81, lora_p82, alpha=alpha)
            all_hyps[tag] = {
                "holdout_160": _batch_generate_bf16(mtf, model, tokenizer, h160_prompts, batch_size=bs, explicit_pos_ids=use_pos),
                "suites": {
                    sn: p18c.translate_with_empty_ocr_mask(
                        sd["prompts"],
                        sd["empty_input_mask"],
                        lambda ps: _batch_generate_bf16(mtf, model, tokenizer, ps, batch_size=bs, explicit_pos_ids=use_pos),
                    )
                    for sn, sd in suites.items()
                },
            }
            _atomic_write_json(hyps_cache_path, all_hyps)
        del model, base_snap
        gc.collect()
        torch.cuda.empty_cache()

    # Unified MetricX-24 XXL + single-load Unbabel/wmt22-comet-da scoring (hash-bound + ordering self-check)
    tags = ["p8_q8_jni", "p8_q8_server"] + [f"alpha_{a:.2f}" for a in p18c.ALPHA_GRID]
    hyps_sha = p18c.compute_file_sha256(hyps_cache_path)
    scores_cache_local = work_dir / "p18_phase4a_scores_per_item.json"
    scores_cache_drive = save_dir / "p18_phase4a_scores_per_item.json"

    comet_req_suites = [sn for sn, sd in suites.items() if int(sd["ref_count"]) > 0]
    reused_scores = False
    if scores_cache_drive.is_file() and self_check_drive.is_file() and not args.force:
        try:
            cached_sc = json.loads(scores_cache_drive.read_text(encoding="utf-8"))
            prev_self = json.loads(self_check_drive.read_text(encoding="utf-8"))
            prev_ord = prev_self.get("metricx_ordering")
            ord_ok = (
                isinstance(prev_ord, Mapping)
                and all(
                    sn in prev_ord
                    and isinstance(prev_ord[sn], Mapping)
                    and bool(prev_ord[sn].get("ok"))
                    and int(prev_ord[sn].get("n", -1)) == int(suites[sn]["ref_count"])
                    for sn in p18c.VERIFIER_PRIMARY_SUITES
                )
            )
            if ord_ok and p18c.is_score_cache_valid(
                cached_sc,
                hyps_sha,
                tags,
                list(suites.keys()),
                comet_required_suites=comet_req_suites,
            ):
                mx_scores = cached_sc["mx_scores"]
                comet_scores = cached_sc["comet_scores"]
                self_check["metricx_ordering"] = dict(prev_ord)
                _atomic_write_json(self_check_local, self_check)
                _atomic_copy_to_drive(self_check_local, self_check_drive)
                reused_scores = True
                _log(f"[PHASE4A SCORES] Reused hash-verified per-item scores from {scores_cache_drive} (hyps_sha={hyps_sha[:12]})")
        except Exception as exc:
            _log(f"[PHASE4A SCORES WARN] Cache/self-check invalid ({exc}); recomputing ...")

    if not reused_scores:
        mx_scores = {t: {} for t in tags}
        scorer = p82.StandaloneMetricX24Scorer(model_name=METRICX_MODEL_ID, batch_size=12)
        try:
            ordering_res: Dict[str, Any] = {}
            ordering_failures: List[str] = []
            for sn in p18c.VERIFIER_PRIMARY_SUITES:
                sd = suites[sn]
                ref_idx = [i for i, r in enumerate(sd["refs"]) if r is not None]
                if not ref_idx:
                    raise RuntimeError(f"Primary suite {sn} has zero references for metricx_ordering self-check!")
                ref_srcs = [sd["clean_srcs"][i] for i in ref_idx]
                ref_golds = [str(sd["refs"][i]) for i in ref_idx]
                mx_ref = scorer.score_batch(list(zip(ref_srcs, ref_golds, ref_golds)))
                mx_copy = scorer.score_batch(list(zip(ref_srcs, ref_srcs, ref_golds)))
                mx_trunc = scorer.score_batch(
                    list(zip(ref_srcs, [p18c.truncate_half(r) for r in ref_golds], ref_golds))
                )
                ord_s = p18c.evaluate_metricx_ordering(mx_ref, mx_copy, mx_trunc)
                ordering_res[sn] = ord_s
                if not ord_s["ok"]:
                    ordering_failures.append(
                        f"{sn}(copy={ord_s['copy_order_rate']}, trunc={ord_s['trunc_order_rate']})"
                    )
            self_check["metricx_ordering"] = ordering_res
            _atomic_write_json(self_check_local, self_check)
            _atomic_copy_to_drive(self_check_local, self_check_drive)
            if ordering_failures:
                raise RuntimeError("[METRICX ORDERING SELF-CHECK FAILED] " + "; ".join(ordering_failures))

            for t in tags:
                for sn, sd in suites.items():
                    mx_scores[t][sn] = [float(x) for x in scorer.score_batch(list(zip(sd["clean_srcs"], all_hyps[t]["suites"][sn], sd["refs"])))]
        finally:
            scorer.unload()
        comet_scores = _score_comet_all_tags(
            suites, all_hyps, tags, comet_python=getattr(args, "comet_python", "")
        )
        _atomic_write_json(
            scores_cache_local,
            {"hyps_sha256": hyps_sha, "mx_scores": mx_scores, "comet_scores": comet_scores},
        )
        _atomic_copy_to_drive(scores_cache_local, scores_cache_drive)

    def _compute_tag_summary(tag: str) -> Tuple[Dict[str, Any], Dict[str, Any]]:
        blk = all_hyps[tag]
        h160_sc = p82.score_p8_holdout_160(clean_holdout, blk["holdout_160"], tag, p8_seen_keys=seen_keys)
        gl_preds = [p for c, p in zip(clean_holdout, blk["holdout_160"]) if c.get("track") == "glossary"]
        gl_res = mtf.score_glossary_track(gl_items, gl_preds, gate_threshold=p18c.GLOSSARY_LENIENT_GATE)
        mtf.dump_per_item_jsonl(gl_res, str(preds_dir / f"glossary_per_item_{tag}.jsonl"))
        wild_sd = suites["p16_wild_real_150"]
        wild_hyps = blk["suites"]["p16_wild_real_150"]
        r_flags = [
            p18c.p18_rule_pass(p82.validate_danish_rules, cs, h, tl)
            for cs, h, tl in zip(wild_sd["clean_srcs"], wild_hyps, wild_sd["tlangs"])
        ]
        r_flags_legacy = [
            p82.validate_danish_rules(cs, h, tl)
            for cs, h, tl in zip(wild_sd["clean_srcs"], wild_hyps, wild_sd["tlangs"])
        ]
        p11_noisy = float(np.mean(mx_scores[tag]["p11_aligned"]))
        p11_clean = float(np.mean(mx_scores[tag]["p11_aligned_clean_src"]))
        metrics = {
            "clean_pure_mx": round(float(np.mean(mx_scores[tag]["clean_pure"])), 4),
            "p11_aligned_mx": round(p11_noisy, 4),
            "p11_aligned_clean_src_mx": round(p11_clean, 4),
            "p11_asr_vs_mt_gap": round(p11_noisy - p11_clean, 4),
            "p16_wild_real_150_mx": round(float(np.mean(mx_scores[tag]["p16_wild_real_150"])), 4),
            "p16_wild_dev_17_mx": round(float(np.mean(mx_scores[tag]["p16_wild_dev_17"])), 4),
            "p12_wild_mx": round(float(np.mean(mx_scores[tag]["p12_wild"])), 4),
            "p16_wild_real_150_rule_pass_rate": round(sum(1 for f in r_flags if f) / max(1, len(r_flags)), 4),
            "p16_wild_real_150_rule_pass_rate_legacy": round(sum(1 for f in r_flags_legacy if f) / max(1, len(r_flags_legacy)), 4),
            "holdout_noleak_chrf": float(h160_sc["NOLEAK_BLIND"]["chrf_pp"]),
            "holdout_all160_chrf": float(h160_sc["ALL_160"]["chrf_pp"]),
            "glossary_strict_rate": float(gl_res["strict_rate"]),
            "glossary_strict_hits": int(gl_res["strict_hits"]),
            "glossary_lenient_rate": float(gl_res["lenient_rate"]),
            "zero_chatter_pct": float(h160_sc["ALL_160"]["zero_chatter_pct"]),
            "comet_clean_pure": _mean_or_none(comet_scores[tag]["clean_pure"]),
            "comet_p11_aligned": _mean_or_none(comet_scores[tag]["p11_aligned"]),
            "comet_p11_aligned_n": int(suites["p11_aligned"]["ref_count"]),
            "comet_p11_aligned_clean_src": _mean_or_none(comet_scores[tag]["p11_aligned_clean_src"]),
            "comet_p16_wild_real_150": _mean_or_none(comet_scores[tag]["p16_wild_real_150"]),
            "comet_p16_wild_dev_17": _mean_or_none(comet_scores[tag]["p16_wild_dev_17"]),
            "comet_p12_wild": _mean_or_none(comet_scores[tag]["p12_wild"]),
        }
        return metrics, h160_sc

    baseline_results: Dict[str, Any] = {}
    for btag in ("p8_q8_jni", "p8_q8_server"):
        b_metrics, b_h160 = _compute_tag_summary(btag)
        baseline_results[btag] = {
            "p8_leak_note": p18c.P8_LEAK_ANNOTATION,
            "metrics": b_metrics,
            "holdout_160": b_h160,
        }

    p8_dual_diff = {
        "metricx_suites": {
            sn: round(float(np.mean(mx_scores["p8_q8_jni"][sn])) - float(np.mean(mx_scores["p8_q8_server"][sn])), 4)
            for sn in suites
        },
        "comet_suites": {
            sn: (
                round(float(np.mean(comet_scores["p8_q8_jni"][sn])) - float(np.mean(comet_scores["p8_q8_server"][sn])), 5)
                if (comet_scores["p8_q8_jni"][sn] and comet_scores["p8_q8_server"][sn])
                else None
            )
            for sn in suites
        },
        "holdout_noleak_chrf_diff": round(
            baseline_results["p8_q8_jni"]["metrics"]["holdout_noleak_chrf"]
            - baseline_results["p8_q8_server"]["metrics"]["holdout_noleak_chrf"],
            4,
        ),
        "glossary_strict_rate_diff": round(
            baseline_results["p8_q8_jni"]["metrics"]["glossary_strict_rate"]
            - baseline_results["p8_q8_server"]["metrics"]["glossary_strict_rate"],
            6,
        ),
        "glossary_lenient_rate_diff": round(
            baseline_results["p8_q8_jni"]["metrics"]["glossary_lenient_rate"]
            - baseline_results["p8_q8_server"]["metrics"]["glossary_lenient_rate"],
            6,
        ),
    }

    noleak_idx = [
        i for i, c in enumerate(clean_holdout)
        if p82.norm_key(c.get("src", "")) not in seen_keys and not (c.get("track") == "glossary" and len(c.get("glossary") or []) == 1)
    ]

    # Evaluate gates against base_p82 (alpha_0.00) and p8_q8_jni
    alpha_results: Dict[str, Any] = {}
    base82 = "alpha_0.00"
    base8 = "p8_q8_jni"
    p82_gl_res = mtf.score_glossary_track(
        gl_items,
        [p for c, p in zip(clean_holdout, all_hyps[base82]["holdout_160"]) if c.get("track") == "glossary"],
        gate_threshold=p18c.GLOSSARY_LENIENT_GATE,
    )
    p82_strict_hits = int(p82_gl_res["strict_hits"])
    for a in p18c.ALPHA_GRID:
        tag = f"alpha_{a:.2f}"
        blk = all_hyps[tag]
        metrics, h160_sc = _compute_tag_summary(tag)
        chrf_boot = p18c.paired_bootstrap_chrf_ci(
            [blk["holdout_160"][i] for i in noleak_idx],
            [all_hyps[base82]["holdout_160"][i] for i in noleak_idx],
            [clean_holdout[i]["target"] for i in noleak_idx],
            chrf_fn=p82.compute_chrf_pp,
        )
        boot82 = {
            "clean_pure": p18c.paired_bootstrap_ci(mx_scores[tag]["clean_pure"], mx_scores[base82]["clean_pure"]),
            "p11_aligned": p18c.paired_bootstrap_ci(mx_scores[tag]["p11_aligned"], mx_scores[base82]["p11_aligned"]),
            "p16_wild_real_150": p18c.paired_bootstrap_ci(mx_scores[tag]["p16_wild_real_150"], mx_scores[base82]["p16_wild_real_150"]),
            "holdout_noleak_chrf": chrf_boot,
        }
        boot8 = {
            "clean_pure": p18c.paired_bootstrap_ci(mx_scores[tag]["clean_pure"], mx_scores[base8]["clean_pure"]),
            "p16_wild_real_150": p18c.paired_bootstrap_ci(mx_scores[tag]["p16_wild_real_150"], mx_scores[base8]["p16_wild_real_150"]),
        }
        gates = p18c.evaluate_alpha_gates(metrics, boot82, boot8, p82_strict_hits=p82_strict_hits)
        alpha_results[tag] = {"metrics": metrics, "boot_vs_p82": boot82, "boot_vs_p8": boot8, "gates": gates, "holdout_160": h160_sc}

    winner = p18c.select_winning_alpha(alpha_results)
    conflicts: List[Dict[str, Any]] = []
    if winner is not None:
        w_m = alpha_results[winner]["metrics"]
        comp_targets = [
            ("P8.2", alpha_results[base82]["metrics"]),
            ("P8(p8_q8_jni)", baseline_results[base8]["metrics"]),
        ]
        for ref_name, ref_m in comp_targets:
            for suite_key, mx_key, cm_key in (
                ("p16_wild_real_150", "p16_wild_real_150_mx", "comet_p16_wild_real_150"),
                ("clean_pure", "clean_pure_mx", "comet_clean_pure"),
            ):
                mx_d = round(float(w_m[mx_key]) - float(ref_m[mx_key]), 4)
                cm_d = round(float(w_m[cm_key]) - float(ref_m[cm_key]), 5)
                is_conf = p18c.detect_comet_metricx_direction_conflict(mx_d, cm_d)
                conflicts.append({
                    "comparison": f"{winner} vs {ref_name}",
                    "suite": suite_key,
                    "metricx_delta": mx_d,
                    "comet_delta": cm_d,
                    "conflict": is_conf,
                    "is_halt_pair": bool(ref_name == "P8.2" and suite_key == "p16_wild_real_150"),
                })

    report_4a = {
        "p8_leak_note": p18c.P8_LEAK_ANNOTATION,
        "left_pad_check": all_hyps.get("_left_pad_check"),
        "baseline_results": baseline_results,
        "p8_q8_dual_decode_diff": p8_dual_diff,
        "alpha_results": alpha_results,
        "winner": winner,
        "comet_metricx_conflicts": conflicts,
    }
    _atomic_write_json(work_dir / "p18_phase4a_report.json", report_4a)
    _atomic_copy_to_drive(work_dir / "p18_phase4a_report.json", save_dir / "p18_phase4a_report.json")

    def _build_4a_md(title: str, status_line: str) -> str:
        lines = [
            f"# {title}",
            "",
            f"- **Note:** {p18c.P8_LEAK_ANNOTATION}",
            f"- **Status:** {status_line}",
            f"- **P8 Q8_0 Dual-Decode Diff (`p8_q8_jni - p8_q8_server`):** "
            f"`clean_pure={p8_dual_diff['metricx_suites']['clean_pure']:+.4f}`, "
            f"`p16_wild_real_150={p8_dual_diff['metricx_suites']['p16_wild_real_150']:+.4f}`, "
            f"`holdout_noleak_chrf={p8_dual_diff['holdout_noleak_chrf_diff']:+.4f}`",
            "",
            "| Candidate | `clean_pure` MX | `p11_aligned` MX (ASR-MT gap) | `p16_wild_real_150` MX | COMET `clean` / `wild` | `NOLEAK` chrF++ | Glossary Lenient | Glossary Strict | Failed Checks |",
            "| --- | --- | --- | --- | --- | --- | --- | --- | --- |",
        ]
        for btag in ("p8_q8_jni", "p8_q8_server"):
            m = baseline_results[btag]["metrics"]
            lines.append(
                f"| `{btag}` (P8 leak caveat) | {m['clean_pure_mx']:.4f} | {m['p11_aligned_mx']:.4f} ({m['p11_asr_vs_mt_gap']:+.4f}) | "
                f"{m['p16_wild_real_150_mx']:.4f} | {m['comet_clean_pure']:.5f} / {m['comet_p16_wild_real_150']:.5f} | "
                f"{m['holdout_noleak_chrf']:.2f} | {m['glossary_lenient_rate']*100:.1f}% | {m['glossary_strict_rate']*100:.1f}% | baseline |"
            )
        for tag_k, blk_v in alpha_results.items():
            m = blk_v["metrics"]
            failed = [ck for ck, ok in blk_v["gates"]["checks"].items() if not ok]
            lines.append(
                f"| `{tag_k}` | {m['clean_pure_mx']:.4f} | {m['p11_aligned_mx']:.4f} ({m['p11_asr_vs_mt_gap']:+.4f}) | "
                f"{m['p16_wild_real_150_mx']:.4f} | {m['comet_clean_pure']:.5f} / {m['comet_p16_wild_real_150']:.5f} | "
                f"{m['holdout_noleak_chrf']:.2f} | {m['glossary_lenient_rate']*100:.1f}% | {m['glossary_strict_rate']*100:.1f}% | {', '.join(failed) or 'PASS'} |"
            )
        if conflicts:
            lines.extend(["", "## COMET vs MetricX Direction Checks", ""])
            for c in conflicts:
                role = "HALT PAIR" if c.get("is_halt_pair") else "REPORT ONLY"
                lines.append(
                    f"- [{role}] `{c['comparison']}` on `{c['suite']}`: MetricX={c['metricx_delta']:+.4f}, "
                    f"COMET={c['comet_delta']:+.5f}, conflict=`{c['conflict']}`"
                )
        return "\n".join(lines) + "\n"

    if winner is None:
        pareto_txt = p18c.build_pareto_report_md(alpha_results, p18c.P8_LEAK_ANNOTATION)
        _atomic_write_bytes(work_dir / "p18_phase4a_pareto_report.md", pareto_txt.encode("utf-8"))
        _atomic_copy_to_drive(work_dir / "p18_phase4a_pareto_report.md", save_dir / "p18_phase4a_pareto_report.md")
        _log("[CIRCUIT BREAKER] 0/7 alphas passed all 4 gates; halting before GGUF export.")
        return None

    summary_txt = _build_4a_md("DKApp P18 Phase 4a Sweep Summary", f"Selected winner `{winner}`.")
    _atomic_write_bytes(work_dir / "p18_phase4a_summary.md", summary_txt.encode("utf-8"))
    _atomic_copy_to_drive(work_dir / "p18_phase4a_summary.md", save_dir / "p18_phase4a_summary.md")

    active_halt_conflicts = [c for c in conflicts if c["conflict"] and c.get("is_halt_pair")]
    if active_halt_conflicts and not args.ignore_comet_conflict:
        msg = "; ".join(
            f"{c['comparison']} ({c['suite']}): MX={c['metricx_delta']:+.4f}, COMET={c['comet_delta']:+.5f}"
            for c in active_halt_conflicts
        )
        raise RuntimeError(f"[COMET vs MetricX CONFLICT] {msg}. Halting for user adjudication.")
    return winner


def run_phase4b_export_and_verify(args: argparse.Namespace, mtf: Any, p82: Any, staged: Mapping[str, Path], winner_tag: str) -> Dict[str, Any]:
    import torch
    from safetensors.torch import load_file, save_file
    from transformers import AutoTokenizer

    work_dir = Path(args.work_dir)
    nvme = work_dir / "staged_inputs"
    save_dir = Path(args.save_dir)
    orig_hf_dir, ck1, ck2 = _ensure_phase4_model_and_ckpts(args)
    alpha_val = float(winner_tag.split("_", 1)[1])

    # 1) Save winning BF16 model on NVMe
    winner_dir = work_dir / f"Winner-{winner_tag}-BF16"
    if not (winner_dir / "model.safetensors").is_file() or args.force:
        lora_p81 = p18c.load_lora_ab_fp32(ck1, expected_r=64)
        lora_p82 = p18c.load_lora_ab_fp32(ck2, expected_r=64)
        model = p82.load_causal_lm_bf16(str(orig_hf_dir)).eval()
        base_snap = {k_w: p.detach().cpu().clone() for k_w, p in model.named_parameters() if k_w in lora_p81}
        p18c.apply_soup_alpha_inplace(model, base_snap, lora_p81, lora_p82, alpha=alpha_val)
        winner_dir.mkdir(parents=True, exist_ok=True)
        for item in orig_hf_dir.iterdir():
            if item.is_file() and not item.name.endswith(".safetensors"):
                shutil.copy2(item, winner_dir / item.name)
        cfg_p = winner_dir / "config.json"
        cfg_obj = json.loads(cfg_p.read_text(encoding="utf-8"))
        cfg_obj["eos_token_id"] = HY_EOS_ID
        cfg_obj["eod_token_id"] = HY_EOS_ID
        cfg_p.write_text(json.dumps(cfg_obj, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        orig_keys = list(load_file(str(orig_hf_dir / "model.safetensors"), device="cpu").keys())
        sd = model.state_dict()
        clean_sd = {k: sd[k].detach().to(torch.bfloat16).contiguous().cpu() for k in orig_keys}
        save_file(clean_sd, str(winner_dir / "model.safetensors"), metadata={"format": "pt"})
        del model, base_snap, clean_sd
        gc.collect()
        torch.cuda.empty_cache()

    # 2) Build 4-bucket stratified imatrix calib (OCR >= 120, zero eval leak)
    suites = _prepare_eval_suites(p82, nvme, save_dir)
    raw_holdout = json.loads((nvme / "p82" / "p8_2_holdout_160.json").read_text(encoding="utf-8"))
    clean_holdout = mtf.fix_holdout_glossary_track(raw_holdout)
    forbid_keys: Set[str] = set()
    for c in clean_holdout:
        forbid_keys.add(re.sub(r"\s+", " ", str(c.get("src") or "").strip().lower()))
        forbid_keys.add(re.sub(r"\s+", " ", str(c.get("target") or "").strip().lower()))
    forbid_keys.update(_collect_suite_forbid_keys(suites))
    forbid_keys.discard("")

    calib_txt = work_dir / "p18_imatrix_calib.txt"
    calib_man = work_dir / "p18_imatrix_calib_manifest.json"
    p18c.build_p18_imatrix_calib(
        _load_jsonl(nvme / "p81" / "p8_1_train_mix.jsonl"),
        _load_jsonl(nvme / "p82" / "p8_2_train_mix.jsonl"),
        [],
        forbid_keys,
        calib_txt,
        calib_man,
    )
    _atomic_copy_to_drive(calib_man, save_dir / "p18_imatrix_calib_manifest.json")

    # 3) Convert -> F16 -> imatrix -> Q8_0, Q4_K_M, IQ4_XS + observation IQ4_NL
    repo_dir, bin_dir, _ = p82.resolve_llama_cpp_toolchain(work_dir)
    env = dict(os.environ, LD_LIBRARY_PATH=f"{bin_dir}:{os.environ.get('LD_LIBRARY_PATH', '')}")
    f16_gguf = work_dir / f"Hy-MT3-1.8B-DKApp-P18-{winner_tag}-F16.gguf"
    if not f16_gguf.is_file() or args.force:
        subprocess.run([sys.executable, str(repo_dir / "convert_hf_to_gguf.py"), str(winner_dir), "--outfile", str(f16_gguf), "--outtype", "f16"], env=env, check=True)
    p82.verify_gguf_header_eos_120020(f16_gguf)

    im_gguf = work_dir / "p18_imatrix.gguf"
    if not im_gguf.is_file() or args.force:
        n_cpu = str(max(4, os.cpu_count() or 8))
        subprocess.run([str(bin_dir / "llama-imatrix"), "-m", str(f16_gguf), "-f", str(calib_txt), "-o", str(im_gguf), "--parse-special", "--process-output", "-c", "512", "--chunks", "80", "-ngl", "99", "-t", n_cpu], env=env, check=True)

    all_export_tiers = list(p18c.EXPORT_PROMOTION_TIERS) + list(p18c.EXPORT_OBSERVATION_TIERS)
    exported_local: Dict[str, Path] = {}
    n_cpu = str(max(4, os.cpu_count() or 8))
    for qtype in all_export_tiers:
        loc_q = work_dir / f"Hy-MT3-1.8B-DKApp-{qtype}.gguf"
        if not loc_q.is_file() or args.force:
            subprocess.run([str(bin_dir / "llama-quantize"), "--imatrix", str(im_gguf), str(f16_gguf), str(loc_q), qtype, n_cpu], env=env, check=True)
        p82.verify_gguf_header_eos_120020(loc_q)
        _atomic_copy_to_drive(loc_q, save_dir / "gguf_out" / loc_q.name, write_sha256=True)
        exported_local[qtype] = loc_q

    # 4) Run p18_jni_batch_eval across 4 exported GGUFs + 3 P8 baseline GGUFs
    jni_exe = _build_jni_batch_eval_bin(args.repo_dir, work_dir)
    h160_prompts = [c["prompt"] for c in clean_holdout]
    seen_keys = set(json.loads((nvme / "p82" / "p8_2_baseline_seen_keys.json").read_text(encoding="utf-8")))
    gl_items = [c for c in clean_holdout if c.get("track") == "glossary"]

    eval_models: Dict[str, Path] = {f"cand_{t}": exported_local[t] for t in all_export_tiers}
    for t in p18c.EXPORT_PROMOTION_TIERS:
        eval_models[f"p8_{t}"] = staged[f"p8_{t}"]

    gguf_hyps_cache = save_dir / "p18_phase4b_gguf_hyps.json"
    gguf_hyps: Dict[str, Dict[str, Any]] = (
        json.loads(gguf_hyps_cache.read_text(encoding="utf-8"))
        if (gguf_hyps_cache.is_file() and not args.force)
        else {}
    )
    for mtag, gpath in eval_models.items():
        if mtag in gguf_hyps:
            _log(f"[PHASE4B CACHE] Reusing JNI predictions for {mtag}")
            continue
        _log(f"[PHASE4B JNI] Running p18_jni_batch_eval for {mtag} ...")
        gguf_hyps[mtag] = {
            "holdout_160": _run_jni_batch_eval(jni_exe, gpath, h160_prompts, work_dir, f"4b_{mtag}_h160"),
            "suites": {
                sn: p18c.translate_with_empty_ocr_mask(
                    sd["prompts"],
                    sd["empty_input_mask"],
                    lambda ps, _sn=sn, _mt=mtag, _gp=gpath: _run_jni_batch_eval(jni_exe, _gp, ps, work_dir, f"4b_{_mt}_{_sn}"),
                )
                for sn, sd in suites.items()
            },
        }
        _atomic_write_json(gguf_hyps_cache, gguf_hyps)
    if not gguf_hyps_cache.is_file():
        _atomic_write_json(gguf_hyps_cache, gguf_hyps)

    gguf_hyps_sha = p18c.compute_file_sha256(gguf_hyps_cache)
    mx_4b_cache_local = work_dir / "p18_phase4b_scores_per_item.json"
    mx_4b_cache_drive = save_dir / "p18_phase4b_scores_per_item.json"
    comet_req_suites = [sn for sn, sd in suites.items() if int(sd["ref_count"]) > 0]
    reused_4b_scores = False
    if mx_4b_cache_drive.is_file() and not args.force:
        try:
            sc_4b = json.loads(mx_4b_cache_drive.read_text(encoding="utf-8"))
            if p18c.is_score_cache_valid(
                sc_4b,
                gguf_hyps_sha,
                list(eval_models.keys()),
                list(suites.keys()),
                mx_key="mx_4b",
                comet_key="comet_4b",
                comet_required_suites=comet_req_suites,
            ):
                mx_4b = sc_4b["mx_4b"]
                comet_4b = sc_4b["comet_4b"]
                reused_4b_scores = True
                _log(f"[PHASE4B SCORES] Reused hash-verified 4b scores from {mx_4b_cache_drive}")
        except Exception as exc:
            _log(f"[PHASE4B SCORES WARN] Cache invalid ({exc}); recomputing ...")

    if not reused_4b_scores:
        mx_4b = {m: {} for m in eval_models}
        scorer = p82.StandaloneMetricX24Scorer(model_name=METRICX_MODEL_ID, batch_size=12)
        try:
            for mtag in eval_models:
                for sn, sd in suites.items():
                    mx_4b[mtag][sn] = [float(x) for x in scorer.score_batch(list(zip(sd["clean_srcs"], gguf_hyps[mtag]["suites"][sn], sd["refs"])))]
        finally:
            scorer.unload()
        comet_4b = _score_comet_all_tags(
            suites, gguf_hyps, list(eval_models.keys()), comet_python=getattr(args, "comet_python", "")
        )
        _atomic_write_json(
            mx_4b_cache_local,
            {"hyps_sha256": gguf_hyps_sha, "mx_4b": mx_4b, "comet_4b": comet_4b},
        )
        _atomic_copy_to_drive(mx_4b_cache_local, mx_4b_cache_drive)

    # Check Q8_0 vs BF16 parity on holdout_160 (<= 0.30 chrF++) & compute same-tier gates
    bf16_hyps_path = save_dir / "p18_alpha_sweep_hyps.json"
    bf16_hyps = json.loads(bf16_hyps_path.read_text(encoding="utf-8"))
    bf16_phase4a = json.loads((save_dir / "p18_phase4a_report.json").read_text(encoding="utf-8"))
    bf16_h160_chrf = float(bf16_phase4a["alpha_results"][winner_tag]["holdout_160"]["NOLEAK_BLIND"]["chrf_pp"])
    q8_h160_sc = p82.score_p8_holdout_160(clean_holdout, gguf_hyps["cand_Q8_0"]["holdout_160"], "cand_Q8_0", p8_seen_keys=seen_keys)
    q8_bf16_diff = abs(float(q8_h160_sc["NOLEAK_BLIND"]["chrf_pp"]) - bf16_h160_chrf)
    if q8_bf16_diff > 0.30:
        raise RuntimeError(f"Q8_0 vs BF16 NOLEAK_BLIND chrF++ parity failed: |diff|={q8_bf16_diff:.3f} > 0.30")

    # Reuse hash-verified Phase 4a per-item MetricX scores for winner BF16 and alpha_0.00
    scores_4a_p = save_dir / "p18_phase4a_scores_per_item.json"
    alpha_hyps_sha = p18c.compute_file_sha256(bf16_hyps_path)
    reused_4a_ref = False
    if scores_4a_p.is_file() and not args.force:
        try:
            scores_4a = json.loads(scores_4a_p.read_text(encoding="utf-8"))
            if p18c.is_score_cache_valid(
                scores_4a,
                alpha_hyps_sha,
                [winner_tag, "alpha_0.00"],
                list(suites.keys()),
                comet_required_suites=comet_req_suites,
            ):
                bf16_mx_ref = scores_4a["mx_scores"][winner_tag]
                p82_mx_ref = scores_4a["mx_scores"]["alpha_0.00"]
                reused_4a_ref = True
                _log("[PHASE4B] Reused hash-verified winner BF16 & alpha_0.00 per-item MetricX scores from Phase 4a.")
        except Exception:
            reused_4a_ref = False
    if not reused_4a_ref:
        bf16_mx_ref = {}
        p82_mx_ref = {}
        scorer = p82.StandaloneMetricX24Scorer(model_name=METRICX_MODEL_ID, batch_size=12)
        try:
            for sn, sd in suites.items():
                bf16_mx_ref[sn] = [float(x) for x in scorer.score_batch(list(zip(sd["clean_srcs"], bf16_hyps[winner_tag]["suites"][sn], sd["refs"])))]
                p82_mx_ref[sn] = [float(x) for x in scorer.score_batch(list(zip(sd["clean_srcs"], bf16_hyps["alpha_0.00"]["suites"][sn], sd["refs"])))]
        finally:
            scorer.unload()
    bf16_gl = mtf.score_glossary_track(gl_items, [p for c, p in zip(clean_holdout, bf16_hyps[winner_tag]["holdout_160"]) if c.get("track") == "glossary"])

    noleak_idx = [
        i for i, c in enumerate(clean_holdout)
        if p82.norm_key(c.get("src", "")) not in seen_keys and not (c.get("track") == "glossary" and len(c.get("glossary") or []) == 1)
    ]

    p82_gl_4b = mtf.score_glossary_track(
        gl_items,
        [p for c, p in zip(clean_holdout, bf16_hyps["alpha_0.00"]["holdout_160"]) if c.get("track") == "glossary"],
        gate_threshold=p18c.GLOSSARY_LENIENT_GATE,
    )
    p82_strict_hits_4b = int(p82_gl_4b["strict_hits"])

    def _compute_gguf_metrics(mtag: str) -> Tuple[Dict[str, Any], Dict[str, Any], Dict[str, Any]]:
        h_sc = p82.score_p8_holdout_160(clean_holdout, gguf_hyps[mtag]["holdout_160"], mtag, p8_seen_keys=seen_keys)
        gl_res = mtf.score_glossary_track(
            gl_items,
            [p for c, p in zip(clean_holdout, gguf_hyps[mtag]["holdout_160"]) if c.get("track") == "glossary"],
            gate_threshold=p18c.GLOSSARY_LENIENT_GATE,
        )
        mtf.dump_per_item_jsonl(gl_res, str(save_dir / "p18_eval_preds" / f"glossary_per_item_{mtag}.jsonl"))
        wild_sd_4b = suites["p16_wild_real_150"]
        wild_hyps_4b = gguf_hyps[mtag]["suites"]["p16_wild_real_150"]
        r_flags = [
            p18c.p18_rule_pass(p82.validate_danish_rules, cs, h, tl)
            for cs, h, tl in zip(wild_sd_4b["clean_srcs"], wild_hyps_4b, wild_sd_4b["tlangs"])
        ]
        r_flags_legacy = [
            p82.validate_danish_rules(cs, h, tl)
            for cs, h, tl in zip(wild_sd_4b["clean_srcs"], wild_hyps_4b, wild_sd_4b["tlangs"])
        ]
        p11_n = float(np.mean(mx_4b[mtag]["p11_aligned"]))
        p11_c = float(np.mean(mx_4b[mtag]["p11_aligned_clean_src"]))
        metrics = {
            "clean_pure_mx": round(float(np.mean(mx_4b[mtag]["clean_pure"])), 4),
            "p11_aligned_mx": round(p11_n, 4),
            "p11_aligned_clean_src_mx": round(p11_c, 4),
            "p11_asr_vs_mt_gap": round(p11_n - p11_c, 4),
            "p16_wild_real_150_mx": round(float(np.mean(mx_4b[mtag]["p16_wild_real_150"])), 4),
            "p16_wild_dev_17_mx": round(float(np.mean(mx_4b[mtag]["p16_wild_dev_17"])), 4),
            "p12_wild_mx": round(float(np.mean(mx_4b[mtag]["p12_wild"])), 4),
            "p16_wild_real_150_rule_pass_rate": round(sum(1 for f in r_flags if f) / max(1, len(r_flags)), 4),
            "p16_wild_real_150_rule_pass_rate_legacy": round(sum(1 for f in r_flags_legacy if f) / max(1, len(r_flags_legacy)), 4),
            "holdout_noleak_chrf": float(h_sc["NOLEAK_BLIND"]["chrf_pp"]),
            "holdout_all160_chrf": float(h_sc["ALL_160"]["chrf_pp"]),
            "glossary_strict_rate": float(gl_res["strict_rate"]),
            "glossary_strict_hits": int(gl_res["strict_hits"]),
            "glossary_lenient_rate": float(gl_res["lenient_rate"]),
            "zero_chatter_pct": float(h_sc["ALL_160"]["zero_chatter_pct"]),
            "comet_clean_pure": _mean_or_none(comet_4b[mtag]["clean_pure"]),
            "comet_p11_aligned": _mean_or_none(comet_4b[mtag]["p11_aligned"]),
            "comet_p11_aligned_n": int(suites["p11_aligned"]["ref_count"]),
            "comet_p16_wild_real_150": _mean_or_none(comet_4b[mtag]["p16_wild_real_150"]),
            "comet_p16_wild_dev_17": _mean_or_none(comet_4b[mtag]["p16_wild_dev_17"]),
            "comet_p12_wild": _mean_or_none(comet_4b[mtag]["p12_wild"]),
        }
        return metrics, h_sc, gl_res

    out_4b: Dict[str, Any] = {
        "winner": winner_tag,
        "q8_vs_bf16_chrf_diff": round(q8_bf16_diff, 4),
        "p8_leak_note": p18c.P8_LEAK_ANNOTATION,
        "p8_baselines": {},
        "tiers": {},
    }
    for p8t in p18c.EXPORT_PROMOTION_TIERS:
        pm = f"p8_{p8t}"
        pm_metrics, pm_h160, _ = _compute_gguf_metrics(pm)
        out_4b["p8_baselines"][p8t] = {"p8_leak_note": p18c.P8_LEAK_ANNOTATION, "metrics": pm_metrics, "holdout_160": pm_h160}

    for tier in all_export_tiers:
        cm = f"cand_{tier}"
        pm = f"p8_{tier}" if tier in p18c.EXPORT_PROMOTION_TIERS else "p8_IQ4_XS"
        metrics, h_sc, gl_res = _compute_gguf_metrics(cm)
        boot82 = {
            "clean_pure": p18c.paired_bootstrap_ci(mx_4b[cm]["clean_pure"], p82_mx_ref["clean_pure"]),
            "p11_aligned": p18c.paired_bootstrap_ci(mx_4b[cm]["p11_aligned"], p82_mx_ref["p11_aligned"]),
            "p16_wild_real_150": p18c.paired_bootstrap_ci(mx_4b[cm]["p16_wild_real_150"], p82_mx_ref["p16_wild_real_150"]),
            "holdout_noleak_chrf": p18c.paired_bootstrap_chrf_ci(
                [gguf_hyps[cm]["holdout_160"][i] for i in noleak_idx],
                [bf16_hyps["alpha_0.00"]["holdout_160"][i] for i in noleak_idx],
                [clean_holdout[i]["target"] for i in noleak_idx],
                chrf_fn=p82.compute_chrf_pp,
            ),
        }
        boot8 = {
            "clean_pure": p18c.paired_bootstrap_ci(mx_4b[cm]["clean_pure"], mx_4b[pm]["clean_pure"]),
            "p16_wild_real_150": p18c.paired_bootstrap_ci(mx_4b[cm]["p16_wild_real_150"], mx_4b[pm]["p16_wild_real_150"]),
        }
        if tier in p18c.EXPORT_PROMOTION_TIERS:
            gates = p18c.evaluate_alpha_gates(metrics, boot82, boot8, p82_strict_hits=p82_strict_hits_4b)
            qloss = p18c.evaluate_quant_loss(tier, mx_4b[cm], bf16_mx_ref, gl_res["strict_hits"], bf16_gl["strict_hits"])
            tier_pass = bool(gates["all_pass"] and qloss["quant_loss_ok"])
            boot8_extra = {}
        else:
            # IQ4_NL: full Paired Bootstrap CI vs both P8 IQ4_XS & P8 Q4_K_M + quant loss vs winner BF16, strictly observation_only
            boot8_extra = {
                "vs_p8_Q4_K_M": {
                    "clean_pure": p18c.paired_bootstrap_ci(mx_4b[cm]["clean_pure"], mx_4b["p8_Q4_K_M"]["clean_pure"]),
                    "p16_wild_real_150": p18c.paired_bootstrap_ci(mx_4b[cm]["p16_wild_real_150"], mx_4b["p8_Q4_K_M"]["p16_wild_real_150"]),
                }
            }
            qloss = {
                "observation_only": True,
                "suites": {
                    sname: p18c.paired_bootstrap_ci(mx_4b[cm][sname], bf16_mx_ref[sname])
                    for sname in ("clean_pure", "p16_wild_real_150")
                },
                "strict_glossary_hits": int(gl_res["strict_hits"]),
                "bf16_strict_glossary_hits": int(bf16_gl["strict_hits"]),
                "strict_glossary_drop": int(bf16_gl["strict_hits"]) - int(gl_res["strict_hits"]),
            }
            gates = {"observation_only": True}
            tier_pass = False
        out_4b["tiers"][tier] = {
            "observation_only": tier not in p18c.EXPORT_PROMOTION_TIERS,
            "metrics": metrics,
            "boot_vs_p8": boot8,
            **({"boot_vs_p8_extra": boot8_extra} if boot8_extra else {}),
            "gates": gates,
            "quant_loss": qloss,
            "tier_pass": tier_pass,
        }

    promo = p18c.evaluate_three_tier_promotion(out_4b["tiers"], winner_tag=winner_tag)
    out_4b["promotion"] = promo
    out_4b["future_recommendation"] = "后续新增 LoRA 微调脚本应在训练 loop 结束后、merge_all_native_lora 前补存终态 checkpoint。"
    _atomic_write_json(work_dir / "p18_phase4b_report.json", out_4b)
    _atomic_copy_to_drive(work_dir / "p18_phase4b_report.json", save_dir / "p18_phase4b_report.json")

    _p16w_path = save_dir / "p16_wild_real_150.jsonl"
    _p16w_rows = _load_jsonl(_p16w_path) if _p16w_path.is_file() else []
    actual_n = len(_p16w_rows)
    human_adjudicated_n = sum(1 for r in _p16w_rows if r.get("gt_source") == "human_adjudicated_008_015")
    mde_inflation = math.sqrt(150.0 / float(max(1, actual_n)))
    md_lines = [
        "# DKApp P18 Phase 1-4 Evaluation & GGUF Signoff Report",
        "",
        f"- **Selected Winner:** `{winner_tag}`",
        f"- **PROMOTE_MAIN (`Q8_0` & `Q4_K_M`):** `{promo['PROMOTE_MAIN']}`",
        f"- **PROMOTE_IQ4 (`IQ4_XS`):** `{promo['PROMOTE_IQ4']}`",
        f"- **Q8_0 vs BF16 Holdout-160 NOLEAK_BLIND |ΔchrF++|:** `{q8_bf16_diff:.4f}` (<= 0.30)",
        f"- **Baseline Leak Caveat:** {p18c.P8_LEAK_ANNOTATION}",
        (
            f"- **Distribution Caveat:** `p16_wild_real_150` (canonical file name) actually contains `n={actual_n}` real-world photos "
            f"(`{actual_n - human_adjudicated_n}` dual-teacher consensus with `CER <= 0.08`, `{human_adjudicated_n}` human-adjudicated "
            f"from the `0.08 < CER <= 0.15` band). The 95% paired-Bootstrap MDE scales ~`1/sqrt(n)`, i.e. about `x{mde_inflation:.2f}` "
            "of the n=150 design. Selection bias: only clear, short (40..max_dk_chars) Danish texts that pass lexicon/dedup filters are "
            "included, so results under-represent hard/blurred signage. Absolute `chrF++` reflects independent Gemini reference style "
            "while paired Bootstrap deltas isolate model differences."
        ),
        f"- **Future Training Recommendation:** {out_4b['future_recommendation']}",
        "",
        "## Tier -> Deployed Version Mapping",
        "",
        "| Tier | Recommended Deployed Version |",
        "| --- | --- |",
    ]
    for tier_name, ver_name in promo["tier_version_table"].items():
        md_lines.append(f"| `{tier_name}` | `{ver_name}` |")
    md_lines.extend([
        "",
        "## 7-GGUF Same-Harness Verification (`p18_jni_batch_eval`)",
        "",
        "| Model / Tier | `clean_pure` MX (Δ vs BF16) | `p16_wild_real_150` MX (Δ vs BF16) | `NOLEAK` chrF++ | Glossary Lenient | Glossary Strict (drop vs BF16) | COMET `clean` / `wild` | `tier_pass` |",
        "| --- | --- | --- | --- | --- | --- | --- | --- |",
    ])
    for p8t, p8b in out_4b["p8_baselines"].items():
        m = p8b["metrics"]
        md_lines.append(
            f"| `p8_{p8t}` (P8 leak caveat) | {m['clean_pure_mx']:.4f} | {m['p16_wild_real_150_mx']:.4f} | "
            f"{m['holdout_noleak_chrf']:.2f} | {m['glossary_lenient_rate']*100:.1f}% | {m['glossary_strict_rate']*100:.1f}% | "
            f"{m['comet_clean_pure']:.5f} / {m['comet_p16_wild_real_150']:.5f} | baseline |"
        )
    for tier_name, blk in out_4b["tiers"].items():
        m = blk["metrics"]
        ql = blk["quant_loss"]
        d_clean = ql["suites"]["clean_pure"]["mean_delta"]
        d_wild = ql["suites"]["p16_wild_real_150"]["mean_delta"]
        g_drop = ql["strict_glossary_drop"]
        pass_lbl = "`OBSERVATION_ONLY`" if blk["observation_only"] else f"`{blk['tier_pass']}`"
        md_lines.append(
            f"| `cand_{tier_name}` | {m['clean_pure_mx']:.4f} ({d_clean:+.4f}) | {m['p16_wild_real_150_mx']:.4f} ({d_wild:+.4f}) | "
            f"{m['holdout_noleak_chrf']:.2f} | {m['glossary_lenient_rate']*100:.1f}% | {m['glossary_strict_rate']*100:.1f}% ({g_drop:+d}) | "
            f"{m['comet_clean_pure']:.5f} / {m['comet_p16_wild_real_150']:.5f} | {pass_lbl} |"
        )
    _atomic_write_bytes(work_dir / "p18_surgical_and_p16_wild_report.md", ("\n".join(md_lines) + "\n").encode("utf-8"))
    _atomic_copy_to_drive(work_dir / "p18_surgical_and_p16_wild_report.md", save_dir / "p18_surgical_and_p16_wild_report.md")
    return out_4b


def parse_args(argv: Optional[List[str]] = None) -> argparse.Namespace:
    ap = argparse.ArgumentParser(description="DKApp P18 Phase 2-4 Orchestrator")
    ap.add_argument("--repo-dir", default=LOCAL_REPO_DIR)
    ap.add_argument("--work-dir", default=DEFAULT_WORK_DIR)
    ap.add_argument("--save-dir", default=DEFAULT_SAVE_DIR)
    ap.add_argument("--p8-dir", default=DEFAULT_P8_DIR)
    ap.add_argument("--p81-dir", default=DEFAULT_P81_DIR)
    ap.add_argument("--p82-dir", default=DEFAULT_P82_DIR)
    ap.add_argument("--p15-dir", default=DEFAULT_P15_DIR)
    ap.add_argument("--p16-dir", default=DEFAULT_P16_DIR)
    ap.add_argument("--stages", default=",".join(ALL_STAGES))
    ap.add_argument("--winner-tag", default="")
    ap.add_argument("--approve-gate1", action="store_true")
    ap.add_argument("--approve-gate2", action="store_true")
    ap.add_argument("--ignore-comet-conflict", action="store_true")
    ap.add_argument("--force", action="store_true")
    ap.add_argument("--target-wiki", type=int, default=130)
    ap.add_argument("--target-off", type=int, default=260)
    ap.add_argument("--max-dk-chars", type=int, default=240)
    ap.add_argument("--gemma-prefilter-by-qwen", action="store_true")
    ap.add_argument("--vllm-workers", type=int, default=8)
    ap.add_argument("--off-max-idle-rgs", type=int, default=250)
    ap.add_argument("--min-selected", type=int, default=90)
    ap.add_argument("--cer-mode", choices=("raw", "alnum"), default="alnum")
    ap.add_argument("--export-adjudication-band", action="store_true")
    ap.add_argument("--adjudication-decisions", default="")
    ap.add_argument("--comet-python", default="")
    return ap.parse_args(argv)


def main(argv: Optional[List[str]] = None) -> int:
    args = parse_args(argv)
    _assert_isolated_save_dir(Path(args.save_dir))
    mtf, p16, p16_prep, p82 = _import_repo_and_readonly_p82(args.repo_dir, Path(args.p82_dir))
    stages = [s.strip() for s in args.stages.split(",") if s.strip()]
    staged = stage_inputs(args) if "stage_inputs" in stages else _resolve_staged_paths(args)

    if "phase2_tail" in stages:
        run_phase2_tail(args, p82)
    if "phase2_sanity" in stages:
        run_phase2_sanity(args, p82)
    if "phase3_fetch" in stages:
        run_phase3_fetch(args, p16, p16_prep)
    if "phase3_restore_images" in stages:
        run_phase3_restore_images(args, p16, p16_prep)
    if "phase3_vision_gt" in stages:
        run_phase3_vision_gt(args, p16, staged)
    if "phase3_freeze_ocr_and_refs" in stages:
        run_phase3_freeze_ocr_and_refs(args, p16, p82, staged)
    if "phase3_lock_dataset" in stages:
        run_phase3_lock_dataset(args)
    winner = args.winner_tag or None
    if "phase4a_sweep" in stages:
        winner = run_phase4a_sweep(args, mtf, p82, staged)
        if winner is None:
            return 0
    if "phase4b_export_and_verify" in stages:
        if not winner:
            raise RuntimeError("No winner_tag provided or selected for phase4b_export_and_verify")
        run_phase4b_export_and_verify(args, mtf, p82, staged, winner)
    return 0


if __name__ == "__main__":
    sys.exit(main())
