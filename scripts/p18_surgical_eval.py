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
        for metric_key in ("ALL_160", "NOLEAK_BLIND"):
            got = float(scores[metric_key]["chrf_pp"])
            exp = float(reported[metric_key]["chrf_pp"])
            diff = abs(got - exp)
            _log(f"[PHASE2 SANITY {label} {metric_key}] repro={got:.2f} vs reported={exp:.2f} (|diff|={diff:.2f})")
            if diff > 0.15:
                raise RuntimeError(f"Phase 2.4 sanity gate FAILED for {label} {metric_key}: |{got} - {exp}| = {diff:.4f} > 0.15")
        results[label] = {"repro": scores, "reported": reported}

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

def _compute_phash_hex(img_path: Path) -> str:
    from PIL import Image

    with Image.open(img_path) as im:
        g = im.convert("L").resize((32, 32), Image.Resampling.BICUBIC)
        arr = np.asarray(g, dtype=np.float32)
    # 8x8 low-freq DCT-free mean hash (compatible fallback if p16 lacks raw bytes helper)
    small = np.asarray(
        Image.open(img_path).convert("L").resize((8, 8), Image.Resampling.BILINEAR),
        dtype=np.float32,
    )
    med = float(np.median(small))
    bits = "".join("1" if v > med else "0" for v in small.flatten())
    return f"{int(bits, 2):016x}"


def run_phase3_fetch(args: argparse.Namespace, p16: Any, p16_prep: Any) -> Path:
    work_dir = Path(args.work_dir)
    nvme = work_dir / "staged_inputs"
    save_dir = Path(args.save_dir)
    cands_dir = work_dir / "p16_wild_fresh_imgs"
    cands_dir.mkdir(parents=True, exist_ok=True)
    out_manifest = work_dir / "p16_wild_fresh_candidates.json"
    if out_manifest.is_file() and not args.force:
        _log(f"[PHASE3 FETCH SKIP] Reusing {out_manifest}")
        return out_manifest

    # Build ALL-P16 zero-leak reference sets (including rejected rows in manifest + eval_p16_gt_locked)
    p16_manifest = _load_jsonl(nvme / "p16_meta" / "p16_train_manifest.jsonl")
    eval_locked = json.loads((nvme / "p16_meta" / "eval_p16_gt_locked.json").read_text(encoding="utf-8")).get("records") or []
    forbidden_phashes: List[str] = []
    forbidden_barcodes: Set[str] = set()
    forbidden_texts: List[str] = []
    for row in p16_manifest + eval_locked:
        if row.get("phash"):
            forbidden_phashes.append(str(row["phash"]))
        sid = str(row.get("sample_id") or "")
        bc_m = re.search(r"(\d{8,14})", sid)
        if bc_m:
            forbidden_barcodes.add(p18c.normalize_off_barcode(bc_m.group(1)))
        for tk in ("ground_truth", "exact_gt", "off_ingredients_hint"):
            tv = str(row.get(tk) or "").strip()
            if len(tv) >= 20:
                forbidden_texts.append(tv)

    # Fetch ~260 OFF + ~130 Wikimedia fresh candidates
    off_rows = list(p16_prep.iter_openfoodfacts_danish_records(max_candidates=260))
    wiki_rows = list(p16_prep.fetch_wikimedia_candidates(target=130))

    candidates: List[Dict[str, Any]] = []
    rejected_audit: List[Dict[str, Any]] = []
    seen_barcodes: Set[str] = set(forbidden_barcodes)
    seen_phashes: List[str] = list(forbidden_phashes)

    def _try_register(source: str, sid: str, url: str, raw_bytes: bytes, hint: str = "") -> None:
        img_p = cands_dir / f"{sid}.jpg"
        img_p.write_bytes(raw_bytes)
        sha = p18c.compute_file_sha256(img_p)
        ph = p16.compute_image_phash(str(img_p)) if hasattr(p16, "compute_image_phash") else _compute_phash_hex(img_p)
        if any(p16.phash_hamming_distance(ph, fph) <= 10 for fph in seen_phashes):
            img_p.unlink(missing_ok=True)
            rejected_audit.append({"sample_id": sid, "source": source, "url": url, "sha256": sha, "reason": "phash_le_10"})
            return
        if hint and any(p18c.char_5gram_jaccard(hint, ft) > 0.5 for ft in forbidden_texts):
            img_p.unlink(missing_ok=True)
            rejected_audit.append({"sample_id": sid, "source": source, "url": url, "sha256": sha, "reason": "hint_5gram_gt_0.5"})
            return
        seen_phashes.append(ph)
        candidates.append({
            "sample_id": sid,
            "source": source,
            "rel_path": img_p.name,
            "local_path": str(img_p),
            "url": url,
            "sha256": sha,
            "phash": ph,
            "fetched_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        })

    for idx, r in enumerate(off_rows):
        bc = p18c.normalize_off_barcode(str(r.get("code") or r.get("sample_id") or ""))
        if not bc or bc in seen_barcodes:
            rejected_audit.append({"sample_id": f"off_{idx}", "source": "openfoodfacts_da", "reason": "duplicate_barcode"})
            continue
        url = str(r.get("image_url") or "")
        raw_b = r.get("image_bytes")
        if raw_b is None and url:
            try:
                raw_b = p16_prep._http_get_bytes(url)
            except Exception as exc:
                rejected_audit.append({"sample_id": f"off_{bc}", "source": "openfoodfacts_da", "url": url, "reason": f"download_err:{exc}"})
                continue
        if not raw_b:
            continue
        seen_barcodes.add(bc)
        _try_register("openfoodfacts_da", f"p18_off_{bc}", url, raw_b, hint=str(r.get("ingredients_text") or ""))

    for idx, r in enumerate(wiki_rows):
        url = str(r.get("url") or "")
        raw_b = r.get("image_bytes")
        if raw_b is None and url:
            try:
                raw_b = p16_prep._http_get_bytes(url)
            except Exception as exc:
                rejected_audit.append({"sample_id": f"wiki_{idx}", "source": "wikimedia_da", "url": url, "reason": f"download_err:{exc}"})
                continue
        if not raw_b:
            continue
        _try_register("wikimedia_da", f"p18_wiki_{idx:04d}", url, raw_b)

    bundle = {
        "seed": p18c.BOOTSTRAP_SEED,
        "created_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "candidates": candidates,
        "rejected": rejected_audit,
    }
    _atomic_write_json(out_manifest, bundle)
    _atomic_copy_to_drive(out_manifest, save_dir / "p16_wild_real_candidates_audit.json")
    _log(f"[PHASE3 FETCH] Registered {len(candidates)} fresh candidates ({len(rejected_audit)} rejected).")
    return out_manifest


def run_phase3_vision_gt(args: argparse.Namespace, p16: Any) -> Path:
    import torch

    work_dir = Path(args.work_dir)
    save_dir = Path(args.save_dir)
    gate1_path = save_dir / "human_gate1_ocr_gt_10.json"
    out_raw150 = work_dir / "p16_wild_real_150_gt_pending.json"
    if out_raw150.is_file() and not args.force:
        _log(f"[PHASE3 VISION GT SKIP] Reusing {out_raw150}")
        return out_raw150

    bundle = json.loads((work_dir / "p16_wild_fresh_candidates.json").read_text(encoding="utf-8"))
    candidates = list(bundle["candidates"])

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

    def _infer_teacher(model_id: str) -> Dict[str, str]:
        preds: Dict[str, str] = {}
        with p16.VllmVisionOrTransformersSession(model_id, port=8000, log_dir=str(work_dir)) as sess:
            for it in candidates:
                try:
                    raw = sess.infer_image(it["local_path"], sys_prompt, user_prompt, max_tokens=1024)
                    preds[it["sample_id"]] = p16.strip_teacher_markdown(raw)
                except Exception:
                    preds[it["sample_id"]] = ""
        gc.collect()
        if torch.cuda.is_available():
            torch.cuda.empty_cache()
        return preds

    qwen_preds = _infer_teacher(QWEN_VISION_MODEL)
    gemma_preds = _infer_teacher(GEMMA_VISION_MODEL)

    wiki_keep: List[Dict[str, Any]] = []
    off_keep: List[Dict[str, Any]] = []
    seen_texts: List[str] = []
    cer_pass_cnt = 0
    cer_eval_cnt = 0

    for it in candidates:
        sid = it["sample_id"]
        q_txt = qwen_preds.get(sid, "")
        g_txt = gemma_preds.get(sid, "")
        if not q_txt or not g_txt or p16.detect_repetition_loop(q_txt) or p16.detect_repetition_loop(g_txt):
            continue
        cer_eval_cnt += 1
        cer_qg = p16.normalized_cer(q_txt, g_txt, collapse_ws=True)
        if cer_qg > 0.08:
            continue
        cer_pass_cnt += 1
        chosen = g_txt if len(g_txt) >= len(q_txt) else q_txt
        dk_txt = p18c.extract_dk_section_text(chosen)
        if not (40 <= len(dk_txt) <= 240):
            continue
        if any(p18c.char_5gram_jaccard(dk_txt, st) > 0.5 for st in seen_texts):
            continue
        seen_texts.append(dk_txt)
        rec = {**it, "clean_src": dk_txt, "teacher_cer_qg": round(cer_qg, 5)}
        if it["source"] == "wikimedia_da":
            wiki_keep.append(rec)
        else:
            off_keep.append(rec)

    selected_wiki = wiki_keep[:50]
    need_off = 150 - len(selected_wiki)
    selected_off = off_keep[:need_off]
    selected = selected_wiki + selected_off
    if len(selected) < 150:
        raise RuntimeError(
            f"Only {len(selected)} consensus (CER<=0.08, 40..240 chars) fresh images available (<150)! "
            f"wiki={len(selected_wiki)}, off={len(selected_off)}, consensus_pass={cer_pass_cnt}/{max(1, cer_eval_cnt)}"
        )

    rng = random.Random(p18c.BOOTSTRAP_SEED)
    review_10 = rng.sample(selected, 10)
    out_obj = {
        "consensus_pass_rate": round(cer_pass_cnt / float(max(1, cer_eval_cnt)), 4),
        "actual_counts": {"wikimedia_da": len(selected_wiki), "openfoodfacts_da": len(selected_off)},
        "records": selected,
    }
    _atomic_write_json(out_raw150, out_obj)
    _atomic_write_json(gate1_path, [{"sample_id": r["sample_id"], "url": r["url"], "clean_src": r["clean_src"], "teacher_cer_qg": r["teacher_cer_qg"]} for r in review_10])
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


def _call_gemini_translate(api_key: str, model_id: str, prompt: str) -> Tuple[str, str, str]:
    url = f"https://generativelanguage.googleapis.com/v1beta/models/{model_id}:generateContent"
    body = json.dumps({
        "contents": [{"parts": [{"text": prompt}]}],
        "generationConfig": {"temperature": 0.0, "maxOutputTokens": 512},
    }).encode("utf-8")
    req = urllib.request.Request(
        url, data=body,
        headers={"Content-Type": "application/json", "x-goog-api-key": api_key},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=45) as resp:
        raw = json.loads(resp.read().decode("utf-8"))
    model_ver = str(raw.get("modelVersion") or model_id)
    text = raw["candidates"][0]["content"]["parts"][0]["text"].strip()
    return text, model_ver, json.dumps(raw, ensure_ascii=False)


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
        self.jinja_path = os.path.join(cfg_dir, "xiaomi_non_thinking.jinja")
        Path(self.jinja_path).write_text(
            "{%- if messages %}{%- for message in messages %}{{- '<|im_start|>' + message['role'] + '\\n' }}"
            "{%- if message['content'] is string %}{{- message['content'] }}{%- elif message['content'] is iterable %}"
            "{%- for item in message['content'] %}{%- if item['type'] == 'image' or item['type'] == 'image_url' or 'image' in item %}"
            "{{- '<|vision_start|><|image_pad|><|vision_end|>' }}{%- elif item['type'] == 'text' %}{{- item['text'] }}{%- endif %}{%- endfor %}"
            "{%- endif %}{{- '<|im_end|>\\n' }}{%- endfor %}{%- endif %}"
            "{%- if add_generation_prompt %}{{- '<|im_start|>assistant\\n<think>\\n\\n</think>\\n\\n' }}{%- endif %}\n",
            encoding="utf-8",
        )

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
            "--jinja", "--chat-template-file", self.jinja_path, "--reasoning-budget", "0",
        ]
        res = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace")
        if res.returncode != 0:
            raise RuntimeError(f"llama-mtmd-cli failed (rc={res.returncode}): {(res.stderr or '')[-500:]}")
        s = res.stdout or ""
        if "<|im_start|>assistant" in s:
            s = s.split("<|im_start|>assistant", 1)[1]
        return self.p16.clean_vlm_ocr_text(s)


def run_phase3_freeze_ocr_and_refs(args: argparse.Namespace, p16: Any, p82: Any, staged: Mapping[str, Path]) -> None:
    import tarfile

    work_dir = Path(args.work_dir)
    nvme = work_dir / "staged_inputs"
    save_dir = Path(args.save_dir)
    pending_obj = json.loads((work_dir / "p16_wild_real_150_gt_pending.json").read_text(encoding="utf-8"))
    records = list(pending_obj["records"])
    assert len(records) == 150

    # 1) Freeze raw photos into tar
    local_tar = work_dir / "p16_wild_real_150.tar"
    if not local_tar.is_file() or args.force:
        part_tar = Path(str(local_tar) + ".part")
        with tarfile.open(part_tar, "w") as tf:
            for r in records:
                tf.add(r["local_path"], arcname=r["rel_path"])
        os.replace(part_tar, local_tar)
        _atomic_copy_to_drive(local_tar, save_dir / "p16_wild_real_150.tar", write_sha256=True)

    # 2) Run exact Mode 4 OCR with Snapper v2 + dk_ocr_aux.db
    _, bin_dir, _ = p82.resolve_llama_cpp_toolchain(work_dir)
    mtmd_bin = bin_dir / "llama-mtmd-cli"
    if not mtmd_bin.is_file():
        raise RuntimeError(f"Missing llama-mtmd-cli at {mtmd_bin}")

    snapper = p16.DanishOcrLexiconSnapperPy(str(staged["lex_db"]), aux_db_path=str(staged["aux_db"]), enable_v2=True)
    if getattr(snapper, "_aux_conn", None) is None:
        raise RuntimeError("Snapper v2 failed to attach dk_ocr_aux.db!")

    runner = _CalibratedMtmdRunnerCompat(p16, str(mtmd_bin), str(work_dir / "mtmd_cfg"))
    ocr_tmp = str(work_dir / "p18_mode4_tmp")
    model_gguf = str(nvme / "p16_exports" / "Xiaomi-OCR-0-DKApp-P16.Q5_K_M.gguf")
    mmproj_gguf = str(nvme / "p16_exports" / "Xiaomi-OCR-0-DKApp-P16.mmproj-q8_0.gguf")

    ocr_empty = 0
    cers: List[float] = []
    try:
        for r in records:
            noisy, meta = p18c.run_mode4_ocr_exact(p16, runner, model_gguf, mmproj_gguf, r["local_path"], snapper, ocr_tmp)
            if meta["is_empty"]:
                ocr_empty += 1
            cer = float(p16.normalized_cer(noisy, r["clean_src"], collapse_ws=True))
            r["noisy_src"] = noisy
            r["ocr_cer"] = round(cer, 5)
            r["mode4_meta"] = meta
            cers.append(cer)
    finally:
        snapper.close()

    # 3) Gemini GA ref generation (120 DA->ZH + 30 DA->EN + dev_17)
    api_key = os.environ.get("GEMINI_API_KEY", "").strip()
    if not api_key:
        raise RuntimeError("GEMINI_API_KEY must be set in Colab environment for Phase 3 ref generation!")
    pinned_model = _call_gemini_live_select_model(api_key)
    _log(f"[GEMINI PINNED] Live GA model selected: {pinned_model}")

    tlang_map = p18c.assign_target_langs_120zh_30en([r["sample_id"] for r in records], seed=p18c.BOOTSTRAP_SEED)
    refs_raw: List[Dict[str, Any]] = []
    for r in records:
        tl = tlang_map[r["sample_id"]]
        prompt = p18c.build_gemini_ref_prompt(r["clean_src"], tl)
        ref_txt, model_ver, raw_resp = _call_gemini_translate(api_key, pinned_model, prompt)
        qc = p18c.check_ref_translation_rules(r["clean_src"], ref_txt, tl)
        r["target_lang"] = tl
        r["gold_translation"] = ref_txt
        r["ref_rule_qc"] = qc
        refs_raw.append({
            "sample_id": r["sample_id"],
            "target_lang": tl,
            "requested_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            "model_id": pinned_model,
            "model_version": model_ver,
            "prompt": prompt,
            "ref_text": ref_txt,
            "raw_response": raw_resp,
            "rule_qc": qc,
        })

    # Segmented p16_wild_dev_17 (<=220 chars per segment)
    eval_locked = json.loads((nvme / "p16_meta" / "eval_p16_gt_locked.json").read_text(encoding="utf-8")).get("records") or []
    dev_rows: List[Dict[str, Any]] = []
    for er in eval_locked:
        if er.get("scene_group") == "anti_reg_en_zh" or str(er.get("sample_id", "")).startswith("anti_reg_"):
            continue
        gt = str(er.get("ground_truth") or "").strip()
        if not gt:
            continue
        dk_seg = p18c.extract_dk_section_text(gt)[:220].strip()
        ref_txt, model_ver, _ = _call_gemini_translate(api_key, pinned_model, p18c.build_gemini_ref_prompt(dk_seg, "中文"))
        dev_rows.append({
            "sample_id": er["sample_id"],
            "clean_src": dk_seg,
            "noisy_src": dk_seg,
            "target_lang": "中文",
            "gold_translation": ref_txt,
            "model_version": model_ver,
        })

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
    rand10 = rng.sample(records, 10)

    _atomic_write_jsonl(work_dir / "p16_wild_real_150_refs_raw.jsonl", refs_raw)
    _atomic_copy_to_drive(work_dir / "p16_wild_real_150_refs_raw.jsonl", save_dir / "p16_wild_real_150_refs_raw.jsonl")
    _atomic_write_json(work_dir / "p16_wild_real_150_pending_lock.json", {
        "ocr_empty_count": ocr_empty,
        "mean_ocr_cer": round(float(np.mean(cers)), 5),
        "noisy_ne_clean_pct": round(100.0 * sum(1 for r in records if r["noisy_src"] != r["clean_src"]) / 150.0, 2),
        "consensus_pass_rate": pending_obj["consensus_pass_rate"],
        "actual_counts": pending_obj["actual_counts"],
        "pinned_gemini_model": pinned_model,
        "records": records,
        "dev_17": dev_rows,
    })
    _atomic_write_json(save_dir / "human_gate2_refs_20.json", {
        "worst10_qe": [{"sample_id": r["sample_id"], "clean_src": r["clean_src"], "gold_translation": r["gold_translation"], "qe": r["ref_qe_score"], "qc": r["ref_rule_qc"]} for r in worst10],
        "random10": [{"sample_id": r["sample_id"], "clean_src": r["clean_src"], "gold_translation": r["gold_translation"], "qe": r["ref_qe_score"], "qc": r["ref_rule_qc"]} for r in rand10],
    })
    if not args.approve_gate2:
        raise RuntimeError(
            f"[HUMAN GATE #2] Exported worst-10 QE + random-10 refs -> {save_dir / 'human_gate2_refs_20.json'}. "
            "Review & record any fixes in ref_fix_log.json, then re-run with --approve-gate2."
        )


def run_phase3_lock_dataset(args: argparse.Namespace) -> None:
    work_dir = Path(args.work_dir)
    save_dir = Path(args.save_dir)
    pending = json.loads((work_dir / "p16_wild_real_150_pending_lock.json").read_text(encoding="utf-8"))
    records = list(pending["records"])

    fix_log_path = save_dir / "ref_fix_log.json"
    if fix_log_path.is_file():
        fixes = {x["sample_id"]: x["fixed_translation"] for x in json.loads(fix_log_path.read_text(encoding="utf-8"))}
        for r in records:
            if r["sample_id"] in fixes:
                r["gold_translation"] = str(fixes[r["sample_id"]]).strip()

    assert len(records) == 150
    assert all(str(r.get("clean_src") or "").strip() for r in records)
    assert all(str(r.get("gold_translation") or "").strip() for r in records)

    local_150 = work_dir / "p16_wild_real_150.jsonl"
    local_dev17 = work_dir / "p16_wild_dev_17.jsonl"
    _atomic_write_jsonl(local_150, records)
    _atomic_write_jsonl(local_dev17, pending["dev_17"])
    _atomic_copy_to_drive(local_150, save_dir / "p16_wild_real_150.jsonl")
    _atomic_copy_to_drive(local_dev17, save_dir / "p16_wild_dev_17.jsonl")
    _log(f"[PHASE3 LOCKED] p16_wild_real_150.jsonl (n=150, mean_ocr_cer={pending['mean_ocr_cer']}, ocr_empty={pending['ocr_empty_count']})")


# ---------------------------------------------------------------------------
# Phase 4: C++ JNI Evaluator, Left-Pad Gate, Alpha-Sweep, COMET & 4-Tier Export
# ---------------------------------------------------------------------------

def _build_jni_batch_eval_bin(repo_dir: str, work_dir: Path) -> Path:
    src_dir = Path(repo_dir) / "tools" / "p18_jni_batch_eval"
    bld_dir = work_dir / "p18_jni_batch_eval_build"
    exe = bld_dir / "p18_jni_batch_eval"
    if exe.is_file():
        return exe
    _log("[BUILD] Compiling tools/p18_jni_batch_eval with GGML_CUDA=ON ...")
    subprocess.run(["cmake", "-S", str(src_dir), "-B", str(bld_dir), "-DGGML_CUDA=ON"], check=True)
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


def _prepare_eval_suites(p82: Any, nvme: Path, save_dir: Path) -> Dict[str, Dict[str, Any]]:
    raw_specs = {
        "clean_pure": (_load_jsonl(nvme / "p82" / "p8_2_eval_clean_pure.jsonl"), False),
        "p11_aligned": (_load_jsonl(nvme / "p82" / "p8_2_eval_p11_aligned.jsonl"), True),
        "p11_aligned_clean_src": (_load_jsonl(nvme / "p82" / "p8_2_eval_p11_aligned.jsonl"), False),
        "p16_wild_real_150": (_load_jsonl(save_dir / "p16_wild_real_150.jsonl"), True),
        "p16_wild_dev_17": (_load_jsonl(save_dir / "p16_wild_dev_17.jsonl"), False),
        "p12_wild": (_load_jsonl(nvme / "p15" / "a100_p15_eval_p12_wild.jsonl"), True),
    }
    prepared: Dict[str, Dict[str, Any]] = {}
    for sn, (rows, use_noisy) in raw_specs.items():
        prompts, clean_srcs, refs, tlangs = [], [], [], []
        for r in rows:
            tl = p82.normalize_target_lang(str(r.get("target_lang") or "中文"))
            cs = str(r.get("clean_src") or r.get("ref_text") or r.get("src") or "").strip()
            inp = str(r.get("noisy_src") or r.get("noisy_input") or cs).strip() if use_noisy else cs
            ref = str(r.get("gold_translation") or r.get("reference") or r.get("target") or "").strip()
            if not cs or not inp or not ref:
                raise RuntimeError(f"Suite {sn} contains empty clean_src/input/ref row (refusing MetricX QE degradation!)")
            prompts.append(p82.build_hymt3_prompt(inp, tl, None))
            clean_srcs.append(cs)
            refs.append(ref)
            tlangs.append(tl)
        if not prompts:
            raise RuntimeError(f"Suite {sn} is empty!")
        prepared[sn] = {"prompts": prompts, "clean_srcs": clean_srcs, "refs": refs, "tlangs": tlangs}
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


def _score_comet_suites(suites: Mapping[str, Mapping[str, Any]], hyps_by_suite: Mapping[str, Sequence[str]]) -> Dict[str, List[float]]:
    from comet import download_model, load_from_checkpoint

    ckpt_path = download_model(p18c.COMET_MODEL_ID)
    comet_model = load_from_checkpoint(ckpt_path)
    out: Dict[str, List[float]] = {}
    try:
        for sn, sd in suites.items():
            data = [{"src": s, "mt": h, "ref": r} for s, h, r in zip(sd["clean_srcs"], hyps_by_suite[sn], sd["refs"])]
            res = comet_model.predict(data, batch_size=32, gpus=1)
            out[sn] = [float(x) for x in res.scores]
    finally:
        del comet_model
        gc.collect()
    return out


def run_phase4a_sweep(args: argparse.Namespace, mtf: Any, p82: Any, staged: Mapping[str, Path]) -> Optional[str]:
    import torch
    from transformers import AutoTokenizer

    work_dir = Path(args.work_dir)
    nvme = work_dir / "staged_inputs"
    save_dir = Path(args.save_dir)
    preds_dir = save_dir / "p18_eval_preds"
    preds_dir.mkdir(parents=True, exist_ok=True)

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
    _atomic_write_json(self_check_local, self_check)
    _atomic_copy_to_drive(self_check_local, save_dir / "p18_verifier_self_check.json")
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
            "suites": {sn: _run_jni_batch_eval(jni_exe, staged["p8_Q8_0"], sd["prompts"], work_dir, f"p8_q8_{sn}") for sn, sd in suites.items()},
        }
        _atomic_write_json(hyps_cache_path, all_hyps)
    if "p8_q8_server" not in all_hyps:
        all_hyps["p8_q8_server"] = {
            "holdout_160": p82.gguf_translate_batch_via_server(h160_prompts, staged["p8_Q8_0"], bin_dir, work_dir),
            "suites": {sn: p82.gguf_translate_batch_via_server(sd["prompts"], staged["p8_Q8_0"], bin_dir, work_dir) for sn, sd in suites.items()},
        }
        _atomic_write_json(hyps_cache_path, all_hyps)

    # 7-point BF16 alpha-sweep on single in-memory model
    orig_hf_dir = work_dir / "hy_mt3_1p8b_base"
    tokenizer = AutoTokenizer.from_pretrained(str(orig_hf_dir))
    ck1 = work_dir / "final_ckpts" / "p8_1_final_step_00312.pt"
    ck2 = work_dir / "final_ckpts" / "p8_2_final_step_00250.pt"
    lora_p81 = p18c.load_lora_ab_fp32(ck1, expected_r=64)
    lora_p82 = p18c.load_lora_ab_fp32(ck2, expected_r=64)

    need_alphas = [a for a in p18c.ALPHA_GRID if f"alpha_{a:.2f}" not in all_hyps]
    if need_alphas:
        model = p82.load_causal_lm_bf16(str(orig_hf_dir)).eval()
        base_snap = {k_w: p.detach().cpu().clone() for k_w, p in model.named_parameters() if k_w in lora_p81}
        p18c.apply_soup_alpha_inplace(model, base_snap, lora_p81, lora_p82, alpha=need_alphas[0])
        bs, use_pos = _verify_left_padding_consistency(mtf, model, tokenizer, clean_holdout)
        for alpha in need_alphas:
            tag = f"alpha_{alpha:.2f}"
            _log(f"[ALPHA SWEEP] Generating BF16 predictions for {tag} (bs={bs}, explicit_pos={use_pos}) ...")
            p18c.apply_soup_alpha_inplace(model, base_snap, lora_p81, lora_p82, alpha=alpha)
            all_hyps[tag] = {
                "holdout_160": _batch_generate_bf16(mtf, model, tokenizer, h160_prompts, batch_size=bs, explicit_pos_ids=use_pos),
                "suites": {sn: _batch_generate_bf16(mtf, model, tokenizer, sd["prompts"], batch_size=bs, explicit_pos_ids=use_pos) for sn, sd in suites.items()},
            }
            _atomic_write_json(hyps_cache_path, all_hyps)
        del model, base_snap
        gc.collect()
        torch.cuda.empty_cache()

    # Unified MetricX-24 XXL + Unbabel/wmt22-comet-da scoring
    tags = ["p8_q8_jni", "p8_q8_server"] + [f"alpha_{a:.2f}" for a in p18c.ALPHA_GRID]
    mx_scores: Dict[str, Dict[str, List[float]]] = {t: {} for t in tags}
    scorer = p82.StandaloneMetricX24Scorer(model_name=METRICX_MODEL_ID, batch_size=12)
    try:
        ordering_res: Dict[str, Any] = {}
        ordering_failures: List[str] = []
        for sn in p18c.VERIFIER_PRIMARY_SUITES:
            sd = suites[sn]
            mx_ref = scorer.score_batch(list(zip(sd["clean_srcs"], sd["refs"], sd["refs"])))
            mx_copy = scorer.score_batch(list(zip(sd["clean_srcs"], sd["clean_srcs"], sd["refs"])))
            mx_trunc = scorer.score_batch(
                list(zip(sd["clean_srcs"], [p18c.truncate_half(r) for r in sd["refs"]], sd["refs"]))
            )
            ord_s = p18c.evaluate_metricx_ordering(mx_ref, mx_copy, mx_trunc)
            ordering_res[sn] = ord_s
            if not ord_s["ok"]:
                ordering_failures.append(
                    f"{sn}(copy={ord_s['copy_order_rate']}, trunc={ord_s['trunc_order_rate']})"
                )
        self_check["metricx_ordering"] = ordering_res
        _atomic_write_json(self_check_local, self_check)
        _atomic_copy_to_drive(self_check_local, save_dir / "p18_verifier_self_check.json")
        if ordering_failures:
            raise RuntimeError("[METRICX ORDERING SELF-CHECK FAILED] " + "; ".join(ordering_failures))

        for t in tags:
            for sn, sd in suites.items():
                mx_scores[t][sn] = scorer.score_batch(list(zip(sd["clean_srcs"], all_hyps[t]["suites"][sn], sd["refs"])))
    finally:
        scorer.unload()

    comet_scores = {t: _score_comet_suites(suites, all_hyps[t]["suites"]) for t in tags}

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
        h160_sc = p82.score_p8_holdout_160(clean_holdout, blk["holdout_160"], tag, p8_seen_keys=seen_keys)
        gl_preds = [p for c, p in zip(clean_holdout, blk["holdout_160"]) if c.get("track") == "glossary"]
        gl_res = mtf.score_glossary_track(gl_items, gl_preds, gate_threshold=p18c.GLOSSARY_LENIENT_GATE)
        mtf.dump_per_item_jsonl(gl_res, str(preds_dir / f"glossary_per_item_{tag}.jsonl"))

        noleak_idx = [
            i for i, c in enumerate(clean_holdout)
            if p82.norm_key(c.get("src", "")) not in seen_keys and not (c.get("track") == "glossary" and len(c.get("glossary") or []) == 1)
        ]
        chrf_boot = p18c.paired_bootstrap_chrf_ci(
            [blk["holdout_160"][i] for i in noleak_idx],
            [all_hyps[base82]["holdout_160"][i] for i in noleak_idx],
            [clean_holdout[i]["target"] for i in noleak_idx],
            chrf_fn=p82.compute_chrf_pp,
        )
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
        metrics = {
            "clean_pure_mx": round(float(np.mean(mx_scores[tag]["clean_pure"])), 4),
            "p11_aligned_mx": round(float(np.mean(mx_scores[tag]["p11_aligned"])), 4),
            "p11_aligned_clean_src_mx": round(float(np.mean(mx_scores[tag]["p11_aligned_clean_src"])), 4),
            "p16_wild_real_150_mx": round(float(np.mean(mx_scores[tag]["p16_wild_real_150"])), 4),
            "p16_wild_real_150_rule_pass_rate": round(sum(1 for f in r_flags if f) / max(1, len(r_flags)), 4),
            "p16_wild_real_150_rule_pass_rate_legacy": round(sum(1 for f in r_flags_legacy if f) / max(1, len(r_flags_legacy)), 4),
            "holdout_noleak_chrf": float(h160_sc["NOLEAK_BLIND"]["chrf_pp"]),
            "glossary_strict_rate": float(gl_res["strict_rate"]),
            "glossary_strict_hits": int(gl_res["strict_hits"]),
            "glossary_lenient_rate": float(gl_res["lenient_rate"]),
            "zero_chatter_pct": float(h160_sc["ALL_160"]["zero_chatter_pct"]),
            "comet_clean_pure": round(float(np.mean(comet_scores[tag]["clean_pure"])), 5),
            "comet_p16_wild_real_150": round(float(np.mean(comet_scores[tag]["p16_wild_real_150"])), 5),
        }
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
    report_4a = {
        "p8_leak_note": p18c.P8_LEAK_ANNOTATION,
        "p8_q8_dual_decode_diff": {
            sn: round(float(np.mean(mx_scores["p8_q8_jni"][sn])) - float(np.mean(mx_scores["p8_q8_server"][sn])), 4)
            for sn in suites
        },
        "alpha_results": alpha_results,
        "winner": winner,
    }
    _atomic_write_json(work_dir / "p18_phase4a_report.json", report_4a)
    _atomic_copy_to_drive(work_dir / "p18_phase4a_report.json", save_dir / "p18_phase4a_report.json")

    if winner is None:
        pareto_txt = p18c.build_pareto_report_md(alpha_results, p18c.P8_LEAK_ANNOTATION)
        _atomic_write_bytes(work_dir / "p18_phase4a_pareto_report.md", pareto_txt.encode("utf-8"))
        _atomic_copy_to_drive(work_dir / "p18_phase4a_pareto_report.md", save_dir / "p18_phase4a_pareto_report.md")
        _log("[CIRCUIT BREAKER] 0/7 alphas passed all 4 gates; halting before GGUF export.")
        return None

    # Revision #4 COMET vs MetricX direction conflict check on winner vs P8.2 & P8
    w_m = alpha_results[winner]["metrics"]
    b82_m = alpha_results[base82]["metrics"]
    mx_d = w_m["p16_wild_real_150_mx"] - b82_m["p16_wild_real_150_mx"]
    cm_d = w_m["comet_p16_wild_real_150"] - b82_m["comet_p16_wild_real_150"]
    if p18c.detect_comet_metricx_direction_conflict(mx_d, cm_d) and not args.ignore_comet_conflict:
        raise RuntimeError(
            f"[COMET vs MetricX CONFLICT] On {winner} vs P8.2 (p16_wild_real_150): "
            f"MetricX delta={mx_d:+.4f}, COMET delta={cm_d:+.5f}. Halting for user adjudication."
        )
    return winner


def run_phase4b_export_and_verify(args: argparse.Namespace, mtf: Any, p82: Any, staged: Mapping[str, Path], winner_tag: str) -> Dict[str, Any]:
    import torch
    from safetensors.torch import load_file, save_file
    from transformers import AutoTokenizer

    work_dir = Path(args.work_dir)
    nvme = work_dir / "staged_inputs"
    save_dir = Path(args.save_dir)
    orig_hf_dir = work_dir / "hy_mt3_1p8b_base"
    alpha_val = float(winner_tag.split("_", 1)[1])

    # 1) Save winning BF16 model on NVMe
    winner_dir = work_dir / f"Winner-{winner_tag}-BF16"
    if not (winner_dir / "model.safetensors").is_file() or args.force:
        ck1 = work_dir / "final_ckpts" / "p8_1_final_step_00312.pt"
        ck2 = work_dir / "final_ckpts" / "p8_2_final_step_00250.pt"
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
    for sd in suites.values():
        for s, r in zip(sd["clean_srcs"], sd["refs"]):
            forbid_keys.add(re.sub(r"\s+", " ", s.strip().lower()))
            forbid_keys.add(re.sub(r"\s+", " ", r.strip().lower()))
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

    gguf_hyps: Dict[str, Dict[str, Any]] = {}
    for mtag, gpath in eval_models.items():
        gguf_hyps[mtag] = {
            "holdout_160": _run_jni_batch_eval(jni_exe, gpath, h160_prompts, work_dir, f"4b_{mtag}_h160"),
            "suites": {sn: _run_jni_batch_eval(jni_exe, gpath, sd["prompts"], work_dir, f"4b_{mtag}_{sn}") for sn, sd in suites.items()},
        }

    mx_4b: Dict[str, Dict[str, List[float]]] = {m: {} for m in eval_models}
    scorer = p82.StandaloneMetricX24Scorer(model_name=METRICX_MODEL_ID, batch_size=12)
    try:
        for mtag in eval_models:
            for sn, sd in suites.items():
                mx_4b[mtag][sn] = scorer.score_batch(list(zip(sd["clean_srcs"], gguf_hyps[mtag]["suites"][sn], sd["refs"])))
    finally:
        scorer.unload()
    comet_4b = {mtag: _score_comet_suites(suites, gguf_hyps[mtag]["suites"]) for mtag in eval_models}

    # Check Q8_0 vs BF16 parity on holdout_160 (<= 0.30 chrF++) & compute same-tier gates
    bf16_hyps = json.loads((save_dir / "p18_alpha_sweep_hyps.json").read_text(encoding="utf-8"))
    bf16_phase4a = json.loads((save_dir / "p18_phase4a_report.json").read_text(encoding="utf-8"))
    bf16_h160_chrf = float(bf16_phase4a["alpha_results"][winner_tag]["holdout_160"]["NOLEAK_BLIND"]["chrf_pp"])
    q8_h160_sc = p82.score_p8_holdout_160(clean_holdout, gguf_hyps["cand_Q8_0"]["holdout_160"], "cand_Q8_0", p8_seen_keys=seen_keys)
    q8_bf16_diff = abs(float(q8_h160_sc["NOLEAK_BLIND"]["chrf_pp"]) - bf16_h160_chrf)
    if q8_bf16_diff > 0.30:
        raise RuntimeError(f"Q8_0 vs BF16 NOLEAK_BLIND chrF++ parity failed: |diff|={q8_bf16_diff:.3f} > 0.30")

    # Save phase 4b summary
    out_4b = {"winner": winner_tag, "q8_vs_bf16_chrf_diff": round(q8_bf16_diff, 4), "p8_leak_note": p18c.P8_LEAK_ANNOTATION, "tiers": {}}
    # Note: BF16 per-item mx_vals for quant loss should also be scored once if needed; score winner BF16 clean_pure & p16_wild_real_150
    bf16_mx_ref: Dict[str, List[float]] = {}
    scorer = p82.StandaloneMetricX24Scorer(model_name=METRICX_MODEL_ID, batch_size=12)
    try:
        for sn in ("clean_pure", "p16_wild_real_150", "p11_aligned"):
            sd = suites[sn]
            bf16_mx_ref[sn] = scorer.score_batch(list(zip(sd["clean_srcs"], bf16_hyps[winner_tag]["suites"][sn], sd["refs"])))
    finally:
        scorer.unload()
    bf16_gl = mtf.score_glossary_track(gl_items, [p for c, p in zip(clean_holdout, bf16_hyps[winner_tag]["holdout_160"]) if c.get("track") == "glossary"])

    p82_mx_ref: Dict[str, List[float]] = {}
    scorer = p82.StandaloneMetricX24Scorer(model_name=METRICX_MODEL_ID, batch_size=12)
    try:
        for sn in ("clean_pure", "p16_wild_real_150", "p11_aligned"):
            sd = suites[sn]
            p82_mx_ref[sn] = scorer.score_batch(list(zip(sd["clean_srcs"], bf16_hyps["alpha_0.00"]["suites"][sn], sd["refs"])))
    finally:
        scorer.unload()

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

    for tier in all_export_tiers:
        cm = f"cand_{tier}"
        pm = f"p8_{tier}" if tier in p18c.EXPORT_PROMOTION_TIERS else "p8_IQ4_XS"
        h_sc = p82.score_p8_holdout_160(clean_holdout, gguf_hyps[cm]["holdout_160"], cm, p8_seen_keys=seen_keys)
        gl_res = mtf.score_glossary_track(gl_items, [p for c, p in zip(clean_holdout, gguf_hyps[cm]["holdout_160"]) if c.get("track") == "glossary"], gate_threshold=p18c.GLOSSARY_LENIENT_GATE)
        mtf.dump_per_item_jsonl(gl_res, str(save_dir / "p18_eval_preds" / f"glossary_per_item_{cm}.jsonl"))
        wild_sd_4b = suites["p16_wild_real_150"]
        wild_hyps_4b = gguf_hyps[cm]["suites"]["p16_wild_real_150"]
        r_flags = [
            p18c.p18_rule_pass(p82.validate_danish_rules, cs, h, tl)
            for cs, h, tl in zip(wild_sd_4b["clean_srcs"], wild_hyps_4b, wild_sd_4b["tlangs"])
        ]
        r_flags_legacy = [
            p82.validate_danish_rules(cs, h, tl)
            for cs, h, tl in zip(wild_sd_4b["clean_srcs"], wild_hyps_4b, wild_sd_4b["tlangs"])
        ]
        metrics = {
            "clean_pure_mx": round(float(np.mean(mx_4b[cm]["clean_pure"])), 4),
            "p11_aligned_mx": round(float(np.mean(mx_4b[cm]["p11_aligned"])), 4),
            "p16_wild_real_150_mx": round(float(np.mean(mx_4b[cm]["p16_wild_real_150"])), 4),
            "p16_wild_real_150_rule_pass_rate": round(sum(1 for f in r_flags if f) / max(1, len(r_flags)), 4),
            "p16_wild_real_150_rule_pass_rate_legacy": round(sum(1 for f in r_flags_legacy if f) / max(1, len(r_flags_legacy)), 4),
            "holdout_noleak_chrf": float(h_sc["NOLEAK_BLIND"]["chrf_pp"]),
            "glossary_strict_rate": float(gl_res["strict_rate"]),
            "glossary_strict_hits": int(gl_res["strict_hits"]),
            "glossary_lenient_rate": float(gl_res["lenient_rate"]),
            "zero_chatter_pct": float(h_sc["ALL_160"]["zero_chatter_pct"]),
            "comet_clean_pure": round(float(np.mean(comet_4b[cm]["clean_pure"])), 5),
            "comet_p16_wild_real_150": round(float(np.mean(comet_4b[cm]["p16_wild_real_150"])), 5),
        }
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
        else:
            gates = {"observation_only": True}
            qloss = {"observation_only": True}
            tier_pass = False
        out_4b["tiers"][tier] = {"metrics": metrics, "boot_vs_p8": boot8, "gates": gates, "quant_loss": qloss, "tier_pass": tier_pass}

    promo = p18c.evaluate_three_tier_promotion(out_4b["tiers"], winner_tag=winner_tag)
    out_4b["promotion"] = promo
    out_4b["future_recommendation"] = "后续新增 LoRA 微调脚本应在训练 loop 结束后、merge_all_native_lora 前补存终态 checkpoint。"
    _atomic_write_json(work_dir / "p18_phase4b_report.json", out_4b)
    _atomic_copy_to_drive(work_dir / "p18_phase4b_report.json", save_dir / "p18_phase4b_report.json")

    md_lines = [
        "# DKApp P18 Phase 1-4 Evaluation & GGUF Signoff Report",
        "",
        f"- **Selected Winner:** `{winner_tag}`",
        f"- **PROMOTE_MAIN (`Q8_0` & `Q4_K_M`):** `{promo['PROMOTE_MAIN']}`",
        f"- **PROMOTE_IQ4 (`IQ4_XS`):** `{promo['PROMOTE_IQ4']}`",
        f"- **Q8_0 vs BF16 Holdout-160 NOLEAK_BLIND |ΔchrF++|:** `{q8_bf16_diff:.4f}` (<= 0.30)",
        f"- **Baseline Leak Caveat:** {p18c.P8_LEAK_ANNOTATION}",
        "- **Distribution Caveat:** `p16_wild_real_150` measures translation quality on clear real-world photos passing dual-teacher consensus (`CER <= 0.08`); absolute `chrF++` reflects independent Gemini reference style while paired Bootstrap deltas isolate model differences.",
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
        "## Exported GGUF Verification (`p18_jni_batch_eval`)",
        "",
        "| Tier | `clean_pure` MX | `p16_wild_real_150` MX | Glossary Lenient | Glossary Strict | COMET `clean_pure` | COMET `wild_150` | `tier_pass` |",
        "| --- | --- | --- | --- | --- | --- | --- | --- |",
    ])
    for tier_name, blk in out_4b["tiers"].items():
        m = blk["metrics"]
        md_lines.append(
            f"| `{tier_name}` | {m['clean_pure_mx']:.4f} | {m['p16_wild_real_150_mx']:.4f} | "
            f"{m['glossary_lenient_rate']*100:.1f}% | {m['glossary_strict_rate']*100:.1f}% | "
            f"{m['comet_clean_pure']:.5f} | {m['comet_p16_wild_real_150']:.5f} | `{blk['tier_pass']}` |"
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
    if "phase3_vision_gt" in stages:
        run_phase3_vision_gt(args, p16)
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
