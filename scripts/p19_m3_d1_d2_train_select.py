#!/usr/bin/env python3
"""
DKApp P19.2 Milestone 3.2 — Stage D1-v3 (Cooled 2-Epoch BF16 LoRA) & Stage D2-v3 (WiSE-FT + Q8_0-in-the-Loop):
  - Physical blind isolation: ZERO references to any blind test set anywhere in this file.
  - D1-v3: Trains BF16 LoRA (r=64, alpha=128.0, dropout=0.10, 7 linear projections) on p19_train_mix.jsonl
           with 5-end BOS [120000, 120006, ..., 120007], max_seq_len=1024, micro_bs=8, grad_accum=8 (eff=64),
           2 epochs, lr=3.5e-5, wd=0.05, 8% warmup, cosine decay to 0.08*lr, token-normalized weighted CE loss.
           Saves checkpoints at exact 1.0 / 1.5 / 2.0 epoch steps into ckpts_{tag}/.
  - D2-v3: Evaluates 6 WiSE-FT candidates {ep1p5, ep2p0} x alpha_eff in {128.0, 96.0, 80.0} (+ ep1p0_a128 ref)
           on 8 non-blind suites (+ p8_Q8_0 on clean_pure), applies 7 BF16 pre-gates, runs Q8_0-in-the-loop
           on Top-2 passing BF16 candidates, selects winner, writes m3_d2_{tag}/m3_d2_{tag}_checkpoint_selection.{json,md},
           and exits with code 42 if none pass.
"""

from __future__ import annotations

import argparse
import gc
import importlib.util
import json
import math
import os
import random
import shutil
import sqlite3
import subprocess
import sys
import time
from pathlib import Path
from typing import Any, Dict, List, Mapping, Optional, Sequence, Tuple

import numpy as np

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import p17_mt_eval_fixes as mtf  # noqa: E402
import p18_common as p18c  # noqa: E402
import p19_common as p19c  # noqa: E402
import p19_m2_common as m2  # noqa: E402

HY_BOS_ID = 120000
HY_PAD_ID = 120002
HY_USER_ID = 120006
HY_ASSISTANT_ID = 120007
HY_EOS_ID = 120020

EXIT_PREGATE_FAILED = 42


def _ckpt_specs_for_tag(version_tag: str, steps_per_epoch: int) -> Tuple[Tuple[int, str, float], ...]:
    s1 = max(1, steps_per_epoch)
    s15 = s1 + max(1, steps_per_epoch // 2)
    s2 = s1 * 2
    return (
        (s1, f"p19_lora_{version_tag}_ep1p0.pt", 1.0),
        (s15, f"p19_lora_{version_tag}_ep1p5.pt", 1.5),
        (s2, f"p19_lora_{version_tag}_ep2p0.pt", 2.0),
    )


def _wise_ft_candidates(version_tag: str) -> Tuple[Tuple[str, str, float, bool], ...]:
    return (
        ("ep1p5_a128", f"p19_lora_{version_tag}_ep1p5.pt", 128.0, True),
        ("ep1p5_a96", f"p19_lora_{version_tag}_ep1p5.pt", 96.0, True),
        ("ep1p5_a80", f"p19_lora_{version_tag}_ep1p5.pt", 80.0, True),
        ("ep2p0_a128", f"p19_lora_{version_tag}_ep2p0.pt", 128.0, True),
        ("ep2p0_a96", f"p19_lora_{version_tag}_ep2p0.pt", 96.0, True),
        ("ep2p0_a80", f"p19_lora_{version_tag}_ep2p0.pt", 80.0, True),
        ("ep1p0_a128", f"p19_lora_{version_tag}_ep1p0.pt", 128.0, False),
    )


def _extract_lora_state_dict(model: Any) -> Dict[str, Any]:
    import p19_m2_c3_ablation_2x2 as c3

    sd: Dict[str, Any] = {}
    for name, mod in model.named_modules():
        if isinstance(mod, c3.NativeLoRALinear):
            sd[f"{name}.lora_A"] = mod.lora_A.detach().cpu().clone()
            sd[f"{name}.lora_B"] = mod.lora_B.detach().cpu().clone()
    return sd


def _load_lora_state_dict(model: Any, lora_sd: Mapping[str, Any]) -> None:
    import torch
    import p19_m2_c3_ablation_2x2 as c3

    loaded = 0
    for name, mod in model.named_modules():
        if isinstance(mod, c3.NativeLoRALinear):
            ka = f"{name}.lora_A"
            kb = f"{name}.lora_B"
            if ka in lora_sd and kb in lora_sd:
                with torch.no_grad():
                    mod.lora_A.copy_(lora_sd[ka].to(mod.lora_A.device, dtype=mod.lora_A.dtype))
                    mod.lora_B.copy_(lora_sd[kb].to(mod.lora_B.device, dtype=mod.lora_B.dtype))
                loaded += 1
    if loaded == 0:
        raise RuntimeError("Loaded 0 LoRA modules from checkpoint!")


def _set_lora_alpha_eff(model: Any, alpha_eff: float) -> int:
    import p19_m2_c3_ablation_2x2 as c3

    updated = 0
    for _, mod in model.named_modules():
        if isinstance(mod, c3.NativeLoRALinear):
            mod.scale = float(alpha_eff) / float(mod.r)
            updated += 1
    if updated == 0:
        raise RuntimeError("Updated 0 NativeLoRALinear modules for WiSE-FT alpha_eff!")
    return updated


def compute_clean_pure_by_dir(
    clean_pure_items: Sequence[Mapping[str, Any]],
    mx_vals: Sequence[float],
    cm_vals: Optional[Sequence[float]] = None,
    qe_vals: Optional[Sequence[float]] = None,
) -> Dict[str, Any]:
    """Fix #1 (CD-3) + P19.3 sub-splits (FLEURS 50 / Wikt 9 / Wikt 8 excl #108 / DA->EN 50) + Ref/QE/COMET."""
    zh_idxs = [i for i, it in enumerate(clean_pure_items) if str(it.get("target_lang") or "中文") in ("中文", "Chinese")]
    en_idxs = [i for i, it in enumerate(clean_pure_items) if str(it.get("target_lang") or "") in ("英语", "English")]
    assert len(zh_idxs) == 59 and len(en_idxs) == 50, (
        f"clean_pure directional split mismatch: zh={len(zh_idxs)}, en={len(en_idxs)}"
    )
    fleurs_zh = [i for i in zh_idxs if i < 50]
    wikt_zh = [i for i in zh_idxs if i >= 100]
    wikt_excl_108 = [i for i in wikt_zh if i != 108]
    return {
        "da2zh_n": len(zh_idxs),
        "da2zh_mx": round(float(np.mean([mx_vals[i] for i in zh_idxs])), 4),
        "da2zh_qe_mx": round(float(np.mean([qe_vals[i] for i in zh_idxs])), 4) if qe_vals else None,
        "da2zh_comet": round(float(np.mean([cm_vals[i] for i in zh_idxs])), 4) if cm_vals else None,
        "da2zh_fleurs50_mx": round(float(np.mean([mx_vals[i] for i in fleurs_zh])), 4) if fleurs_zh else None,
        "da2zh_fleurs50_qe_mx": round(float(np.mean([qe_vals[i] for i in fleurs_zh])), 4) if (qe_vals and fleurs_zh) else None,
        "da2zh_fleurs50_comet": round(float(np.mean([cm_vals[i] for i in fleurs_zh])), 4) if (cm_vals and fleurs_zh) else None,
        "da2zh_wikt9_mx": round(float(np.mean([mx_vals[i] for i in wikt_zh])), 4) if wikt_zh else None,
        "da2zh_wikt9_qe_mx": round(float(np.mean([qe_vals[i] for i in wikt_zh])), 4) if (qe_vals and wikt_zh) else None,
        "da2zh_wikt9_comet": round(float(np.mean([cm_vals[i] for i in wikt_zh])), 4) if (cm_vals and wikt_zh) else None,
        "da2zh_wikt8_excl108_mx": round(float(np.mean([mx_vals[i] for i in wikt_excl_108])), 4) if wikt_excl_108 else None,
        "da2zh_wikt8_excl108_qe_mx": round(float(np.mean([qe_vals[i] for i in wikt_excl_108])), 4) if (qe_vals and wikt_excl_108) else None,
        "da2zh_wikt8_excl108_comet": round(float(np.mean([cm_vals[i] for i in wikt_excl_108])), 4) if (cm_vals and wikt_excl_108) else None,
        "da2en_n": len(en_idxs),
        "da2en_mx": round(float(np.mean([mx_vals[i] for i in en_idxs])), 4),
        "da2en_qe_mx": round(float(np.mean([qe_vals[i] for i in en_idxs])), 4) if qe_vals else None,
        "da2en_comet": round(float(np.mean([cm_vals[i] for i in en_idxs])), 4) if cm_vals else None,
    }


def evaluate_d2_v3_pregate(
    *,
    summary_by_cand: Mapping[str, Mapping[str, Any]],
    clean_pure_by_dir: Mapping[str, Mapping[str, Any]],
    holdout_by_cand: Optional[Mapping[str, Mapping[str, Any]]] = None,
    version_tag: str = "v3",
) -> Dict[str, Any]:
    """
    Evaluate 6 BF16 Pre-Gates on the 6 WiSE-FT candidates and return Top-2 passing tags:
      - P19.3 governance authorization: `holdout_160 (g7)` is REMOVED from D2 hard gates
        (kept only as informational telemetry); `p19_num_clock_probe >= 0.925` (`g6`).
    """
    passing: List[Tuple[float, float, float, str]] = []
    details: Dict[str, Dict[str, Any]] = {}
    ho_map = holdout_by_cand or {}

    for tag, _, alpha_eff, is_main in _wise_ft_candidates(version_tag):
        if not is_main or tag not in summary_by_cand:
            continue
        se = summary_by_cand[tag]
        fl_acc = float(se["p19_floor_probe"]["floor_acc"])
        gl_strict = float(se["p19_glossary_eval_100"]["strict_acc"])
        gl_lenient = float(se["p19_glossary_eval_100"]["lenient_acc"])
        ml_eos = int(se["p19_internal_val_multiline"]["multiline_early_eos_count"])
        zh2da_mx = float(se["p19_eval_zh2da_flores"]["metricx_mean"])
        cp_mx = float(se["clean_pure"]["metricx_mean"])
        da2en_mx = float(clean_pure_by_dir[tag]["da2en_mx"])
        nc_acc = float(se["p19_num_clock_probe"]["num_clock_acc"])
        asr_obs = float(ho_map.get(tag, {}).get("asr_spoken", {}).get("term_or_num_hit_pct", 0.0))
        ml_mx = float(se["p19_internal_val_multiline"]["metricx_mean"])
        dev17_mx = float(se["p16_wild_dev_17"]["metricx_mean"])

        g1 = fl_acc >= 0.90
        g2 = (gl_strict >= 0.90) and (gl_lenient >= 0.95)
        g3 = ml_eos == 0
        g4 = zh2da_mx <= 3.60
        g5 = (cp_mx <= 0.72) and (da2en_mx <= 0.53)
        g6 = nc_acc >= 0.925
        ok = bool(g1 and g2 and g3 and g4 and g5 and g6)

        mean_cp_ml = round((cp_mx + ml_mx) / 2.0, 4)
        details[tag] = {
            "passed": ok,
            "alpha_eff": alpha_eff,
            "g1_floor_ge_090": g1,
            "g2_glossary_ok": g2,
            "g3_val_ml_eos_0": g3,
            "g4_zh2da_le_360": g4,
            "g5_clean_pure_ok": g5,
            "g6_num_clock_ge_0925": g6,
            "floor_acc": fl_acc,
            "glossary_strict": gl_strict,
            "glossary_lenient": gl_lenient,
            "val_multiline_early_eos": ml_eos,
            "zh2da_metricx": zh2da_mx,
            "clean_pure_metricx": cp_mx,
            "da2en_metricx": da2en_mx,
            "num_clock_acc": nc_acc,
            "holdout_asr_spoken_pct_info": asr_obs,
            "mean_cp_ml_metricx": mean_cp_ml,
        }
        if ok:
            passing.append((mean_cp_ml, -fl_acc, dev17_mx, tag))

    passing.sort()
    top2 = [x[3] for x in passing[:2]]
    return {
        "pre_gate_passed": len(passing) > 0,
        "top2_bf16_tags": top2,
        "pre_gate_details": details,
    }


def evaluate_q8_in_the_loop_gate(
    *,
    q8_clean_pure_mx: float,
    bf16_clean_pure_mx: float,
    q8_floor_acc: float,
    q8_num_clock_acc: float,
) -> Dict[str, Any]:
    delta = round(float(q8_clean_pure_mx) - float(bf16_clean_pure_mx), 4)
    passed = bool(
        q8_clean_pure_mx <= 0.75
        and delta <= 0.04
        and q8_floor_acc >= 0.90
        and q8_num_clock_acc >= 0.925
    )
    return {
        "passed": passed,
        "q8_clean_pure_mx": round(float(q8_clean_pure_mx), 4),
        "bf16_clean_pure_mx": round(float(bf16_clean_pure_mx), 4),
        "q8_minus_bf16_mx": delta,
        "q8_floor_acc": round(float(q8_floor_acc), 4),
        "q8_num_clock_acc": round(float(q8_num_clock_acc), 4),
    }


def _all_v3_ckpts_valid(ckpt_dir: Path, train_mix_sha: str, version_tag: str, kl_beta: float = 0.0) -> bool:
    import torch

    loss_hist_path = ckpt_dir / f"p19_loss_history_{version_tag}.json"
    if not m2.verify_sha256_sidecar(loss_hist_path):
        return False
    hist = json.loads(loss_hist_path.read_text(encoding="utf-8"))
    if str(hist.get("train_mix_sha256") or "") != train_mix_sha:
        return False
    if float(hist.get("config", {}).get("kl_beta", 0.0)) != float(kl_beta):
        return False
    for ep_suf in ("ep1p0", "ep1p5", "ep2p0"):
        p = ckpt_dir / f"p19_lora_{version_tag}_{ep_suf}.pt"
        if not m2.verify_sha256_sidecar(p, min_bytes=1024):
            return False
        obj = torch.load(str(p), map_location="cpu", weights_only=False)
        if str(obj.get("train_mix_sha256") or "") != train_mix_sha:
            return False
        if float(obj.get("config", {}).get("kl_beta", 0.0)) != float(kl_beta):
            return False
    return True


def run_stage_d1_v3(
    *,
    train_rows: Sequence[Mapping[str, Any]],
    train_mix_sha: str,
    base_dir: Path,
    ckpt_dir: Path,
    version_tag: str = "v3",
    seed: int = 42,
    kl_beta: float = 0.0,
) -> Dict[str, Any]:
    import torch
    import p19_m2_c3_ablation_2x2 as c3
    from transformers import AutoModelForCausalLM, AutoTokenizer

    ckpt_dir.mkdir(parents=True, exist_ok=True)
    loss_hist_path = ckpt_dir / f"p19_loss_history_{version_tag}.json"
    if _all_v3_ckpts_valid(ckpt_dir, train_mix_sha, version_tag, kl_beta=kl_beta):
        print(f"[D1-{version_tag} SKIP] Verified checkpoints & loss history exist for current train_mix (kl_beta={kl_beta}).", flush=True)
        return json.loads(loss_hist_path.read_text(encoding="utf-8"))

    random.seed(seed)
    np.random.seed(seed)
    torch.manual_seed(seed)
    torch.cuda.manual_seed_all(seed)

    tokenizer = AutoTokenizer.from_pretrained(str(base_dir))
    try:
        model = AutoModelForCausalLM.from_pretrained(str(base_dir), dtype=torch.bfloat16, device_map="cuda")
    except TypeError:
        model = AutoModelForCausalLM.from_pretrained(str(base_dir), torch_dtype=torch.bfloat16, device_map="cuda")

    encoded: List[Tuple[List[int], List[int], float, bool]] = []
    for r in train_rows:
        p_ids = [HY_BOS_ID, HY_USER_ID] + tokenizer.encode(r["prompt"], add_special_tokens=False) + [HY_ASSISTANT_ID]
        t_ids = tokenizer.encode(r["target"], add_special_tokens=False) + [HY_EOS_ID]
        if len(p_ids) + len(t_ids) <= 1024 and len(t_ids) >= 2:
            use_kl = (kl_beta > 0.0) and m2.should_apply_kl_anchor(r)
            encoded.append((p_ids + t_ids, ([-100] * len(p_ids)) + t_ids, float(r.get("sample_weight", 1.0)), use_kl))

    lora_params = c3._inject_lora(model, r=64, alpha=128.0, dropout=0.10)
    lora_mods = [mod for _, mod in model.named_modules() if isinstance(mod, c3.NativeLoRALinear)]
    orig_scales = [mod.scale for mod in lora_mods]
    opt = torch.optim.AdamW(lora_params, lr=3.5e-5, weight_decay=0.05, betas=(0.9, 0.95))

    micro_bs = 8
    grad_accum = 8  # effective batch = 64
    epochs = 2
    steps_per_epoch = max(1, math.ceil(math.ceil(len(encoded) / micro_bs) / grad_accum))
    total_steps = steps_per_epoch * epochs
    warmup_steps = max(5, int(round(total_steps * 0.08)))

    def _lr_lambda(st: int) -> float:
        if st < warmup_steps:
            return float(st + 1) / float(warmup_steps)
        prog = min(1.0, (st - warmup_steps) / float(max(1, total_steps - warmup_steps)))
        return 0.08 + 0.92 * 0.5 * (1.0 + math.cos(math.pi * prog))

    sched = torch.optim.lr_scheduler.LambdaLR(opt, _lr_lambda)

    device = next(model.parameters()).device
    backbone = model.model
    lm_head = model.lm_head

    config = {
        "version_tag": version_tag,
        "r": 64,
        "alpha": 128.0,
        "dropout": 0.10,
        "target_modules": sorted(c3.TARGET_LINEAR_NAMES),
        "lr": 3.5e-5,
        "weight_decay": 0.05,
        "betas": [0.9, 0.95],
        "warmup_frac": 0.08,
        "warmup_steps": warmup_steps,
        "min_lr_ratio": 0.08,
        "total_steps": total_steps,
        "steps_per_epoch": steps_per_epoch,
        "micro_bs": micro_bs,
        "grad_accum": grad_accum,
        "epochs": epochs,
        "seed": seed,
        "kl_beta": float(kl_beta),
        "kl_anchored_rows": sum(1 for x in encoded if x[3]),
        "n_train": len(encoded),
    }

    ckpt_specs = _ckpt_specs_for_tag(version_tag, steps_per_epoch)
    step_targets = {step: (fname, ep_frac) for step, fname, ep_frac in ckpt_specs}
    ckpt_records: List[Dict[str, Any]] = []
    all_losses: List[float] = []
    global_step = 0
    t_start = time.time()

    for ep in range(1, epochs + 1):
        model.train()
        rng_ep = random.Random(seed + ep * 100)
        jittered = sorted(encoded, key=lambda x: len(x[0]) + rng_ep.randint(-8, 8))
        micro_batches = [jittered[i : i + micro_bs] for i in range(0, len(jittered), micro_bs)]
        rng_ep.shuffle(micro_batches)

        opt.zero_grad(set_to_none=True)
        accum_loss = 0.0

        for m_idx, mb in enumerate(micro_batches):
            max_l = max(len(x[0]) for x in mb)
            in_ids = torch.full((len(mb), max_l), HY_PAD_ID, dtype=torch.long, device=device)
            labels = torch.full((len(mb), max_l), -100, dtype=torch.long, device=device)
            attn_m = torch.zeros((len(mb), max_l), dtype=torch.long, device=device)
            weights = torch.tensor([x[2] for x in mb], dtype=torch.float32, device=device)
            kl_row_indices = [ri for ri, item in enumerate(mb) if item[3]]
            for ri, (ids, lbl, _, _) in enumerate(mb):
                L = len(ids)
                in_ids[ri, :L] = torch.tensor(ids, dtype=torch.long, device=device)
                labels[ri, :L] = torch.tensor(lbl, dtype=torch.long, device=device)
                attn_m[ri, :L] = 1

            ref_logits_sub = None
            if kl_beta > 0.0 and kl_row_indices:
                for mod in lora_mods:
                    mod.scale = 0.0
                with torch.no_grad(), torch.amp.autocast("cuda", dtype=torch.bfloat16):
                    idx_t = torch.tensor(kl_row_indices, dtype=torch.long, device=device)
                    ref_hidden = backbone(
                        input_ids=in_ids.index_select(0, idx_t),
                        attention_mask=attn_m.index_select(0, idx_t),
                        use_cache=False,
                    ).last_hidden_state
                    ref_logits_sub = lm_head(ref_hidden).detach()
                for mod, sc in zip(lora_mods, orig_scales):
                    mod.scale = sc

            win_size = m2.compute_accum_window_size(m_idx, len(micro_batches), grad_accum)
            with torch.amp.autocast("cuda", dtype=torch.bfloat16):
                hidden = backbone(input_ids=in_ids, attention_mask=attn_m, use_cache=False).last_hidden_state
                logits = lm_head(hidden)
                raw_loss, _, _ = m2.token_normalized_ce_plus_kl_loss(
                    logits,
                    labels,
                    weights,
                    ref_logits_sub=ref_logits_sub,
                    kl_row_indices=kl_row_indices,
                    kl_beta=kl_beta,
                )
                loss = raw_loss / float(win_size)
            del ref_logits_sub
            loss.backward()
            accum_loss += float(loss.detach().cpu())

            if (m_idx + 1) % grad_accum == 0 or (m_idx + 1) == len(micro_batches):
                torch.nn.utils.clip_grad_norm_(lora_params, 1.0)
                opt.step()
                sched.step()
                opt.zero_grad(set_to_none=True)
                global_step += 1
                val_l = round(accum_loss, 4)
                all_losses.append(val_l)
                accum_loss = 0.0

                if global_step in step_targets:
                    fname, ep_frac = step_targets[global_step]
                    ckpt_path = ckpt_dir / fname
                    tmp_ckpt = ckpt_path.with_suffix(".pt.tmp")
                    torch.save(
                        {
                            "epoch_frac": ep_frac,
                            "global_step": global_step,
                            "train_mix_sha256": train_mix_sha,
                            "config": config,
                            "lora_state_dict": _extract_lora_state_dict(model),
                        },
                        str(tmp_ckpt),
                    )
                    tmp_ckpt.replace(ckpt_path)
                    ckpt_sha = m2.write_sha256_sidecar(ckpt_path)
                    ckpt_records.append({
                        "file": fname,
                        "epoch_frac": ep_frac,
                        "global_step": global_step,
                        "ckpt_sha256": ckpt_sha,
                        "loss_at_step": val_l,
                    })
                    print(f"[D1-{version_tag} SAVE] step={global_step} ep={ep_frac} -> {fname} sha={ckpt_sha[:12]}", flush=True)

    loss_hist = {
        "train_mix_sha256": train_mix_sha,
        "total_sec": round(time.time() - t_start, 1),
        "global_steps": global_step,
        "config": config,
        "checkpoints": ckpt_records,
        "losses": all_losses,
    }
    m2.atomic_write_json(loss_hist_path, loss_hist, write_sha256=True)

    del model, opt, sched, lora_params
    gc.collect()
    torch.cuda.empty_cache()
    return loss_hist


def _load_p82_module_verified(p82_dir: Path) -> Any:
    p82_path = p82_dir / "dkapp_p8_2_g4_surgical.py"
    if not p82_path.is_file():
        raise FileNotFoundError(f"Missing P8.2 script: {p82_path}")
    actual_sha = m2.compute_sha256(p82_path)
    if actual_sha != p18c.P82_SCRIPT_SHA256:
        raise RuntimeError(f"P8.2 script SHA mismatch: {actual_sha} != {p18c.P82_SCRIPT_SHA256}")
    spec = importlib.util.spec_from_file_location("dkapp_p8_2_g4_surgical", str(p82_path))
    if spec is None or spec.loader is None:
        raise RuntimeError(f"Cannot load spec for {p82_path}")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def _stage_p8_q8_0(work_dir: Path, p8_dir: Path) -> Path:
    info = p18c.P8_ONLINE_BASELINE_MANIFEST["Q8_0"]
    fname = str(info["filename"])
    exp_bytes = int(info["bytes"])
    exp_sha = str(info["sha256"])

    staged_dir = work_dir / "p8_baseline"
    staged_dir.mkdir(parents=True, exist_ok=True)
    staged_path = staged_dir / fname
    if staged_path.is_file() and staged_path.stat().st_size == exp_bytes and m2.compute_sha256(staged_path) == exp_sha:
        return staged_path

    src_cand = p8_dir / fname
    if not src_cand.is_file():
        src_cand = Path("/content/drive/MyDrive/dkapp_p8_surgical") / fname
    if not src_cand.is_file():
        raise FileNotFoundError(f"Missing P8 Q8_0 baseline GGUF: {src_cand}")
    tmp = staged_path.with_suffix(".gguf.tmp")
    shutil.copy2(src_cand, tmp)
    tmp.replace(staged_path)
    if staged_path.stat().st_size != exp_bytes or m2.compute_sha256(staged_path) != exp_sha:
        raise RuntimeError(f"P8 Q8_0 baseline SHA/size mismatch: {staged_path}")
    return staged_path


def _parse_gguf_eval_outputs(
    out_rows: Sequence[Mapping[str, Any]],
    index_map: Sequence[Tuple[str, int, str]],
    suites: Mapping[str, Sequence[Mapping[str, Any]]],
) -> Dict[str, List[str]]:
    assert len(out_rows) == len(index_map), f"GGUF output row count mismatch: {len(out_rows)} != {len(index_map)}"
    preds_by_suite: Dict[str, List[str]] = {s: [""] * len(items) for s, items in suites.items()}
    for (s_name, idx, exp_id), row in zip(index_map, out_rows):
        got_id = str(row.get("id") or "")
        assert got_id == exp_id, f"GGUF output id mismatch: {got_id!r} != {exp_id!r}"
        preds_by_suite[s_name][idx] = str(row.get("pred") or row.get("output") or "").strip()
    return preds_by_suite


def _eval_gguf_suites(
    *,
    gguf_path: Path,
    jni_bin: Path,
    suites: Mapping[str, Sequence[Mapping[str, Any]]],
    work_dir: Path,
    prefix: str,
) -> Dict[str, List[str]]:
    in_rows: List[Dict[str, Any]] = []
    index_map: List[Tuple[str, int, str]] = []
    for s_name, s_items in suites.items():
        for idx, it in enumerate(s_items):
            eid = f"{s_name}__{idx}"
            in_rows.append({"id": eid, "prompt": str(it["prompt"])})
            index_map.append((s_name, idx, eid))
    in_p = work_dir / f"{prefix}_in.jsonl"
    out_p = work_dir / f"{prefix}_out.jsonl"
    m2.atomic_write_jsonl(in_p, in_rows, write_sha256=False)
    subprocess.run(
        [
            str(jni_bin),
            "--model", str(gguf_path),
            "--in-jsonl", str(in_p),
            "--out-jsonl", str(out_p),
            "--ngl", "99",
            "--n-ctx", "2048",
            "--n-batch", "512",
            "--max-new-tokens", "384",
            "--threads", "8",
        ],
        check=True,
    )
    out_rows = m2.load_jsonl_safe(out_p)
    return _parse_gguf_eval_outputs(out_rows, index_map, suites)


def run_stage_d1_d2_v3(args: argparse.Namespace) -> Tuple[Dict[str, Any], int]:
    import torch
    import p19_m2_c3_ablation_2x2 as c3
    import p19_m3_d3_d4_export_blind as d34
    from transformers import AutoModelForCausalLM, AutoTokenizer

    version_tag = str(args.version_tag or "v3")
    repo_root = Path(args.repo_root).resolve()
    p19_dir = Path(args.p19_dir)
    p18_dir = Path(args.p18_dir)
    p82_dir = Path(args.p82_dir)
    p8_dir = Path(args.p8_dir)
    work_dir = Path(args.work_dir)
    sidecar_dir = p19_dir / "sidecar_dbs"
    lexicon_db = work_dir / "dkapp_p6_lexicon" / "dk_lexicon_full_p14.db"
    ocr_aux_db = work_dir / "dkapp_p6_lexicon" / "dk_ocr_aux.db"
    core_db = sidecar_dir / "dk_proper_nouns_core.db"

    m2.verify_p19_m2_pinned_assets(
        repo_root=repo_root,
        sidecar_dir=sidecar_dir,
        lexicon_db=lexicon_db,
        ocr_aux_db=ocr_aux_db,
    )

    train_mix_path = p19_dir / "p19_train_mix.jsonl"
    val_ml_path = p19_dir / "p19_internal_val_multiline.jsonl"
    eval_zh2da_path = p19_dir / "p19_eval_zh2da_flores.jsonl"
    for p in (train_mix_path, val_ml_path, eval_zh2da_path):
        if not m2.verify_sha256_sidecar(p):
            raise RuntimeError(f"Missing or invalid SHA-256 sidecar for {p}")

    train_mix_sha = m2.compute_sha256(train_mix_path)
    all_train = m2.load_jsonl_safe(train_mix_path)
    base_dir = work_dir / "hy_mt3_1p8b_base"
    if not base_dir.is_dir():
        base_dir = Path("/content/dkapp_p18_work/hy_mt3_1p8b_base")

    kl_beta = float(getattr(args, "kl_beta", 0.0) or 0.0)
    ckpt_dir = p19_dir / f"ckpts_{version_tag}"
    run_stage_d1_v3(
        train_rows=all_train,
        train_mix_sha=train_mix_sha,
        base_dir=base_dir,
        ckpt_dir=ckpt_dir,
        version_tag=version_tag,
        seed=int(args.seed),
        kl_beta=kl_beta,
    )

    p82_mod = _load_p82_module_verified(p82_dir)
    seen_keys = set(json.loads((p82_dir / "p8_2_baseline_seen_keys.json").read_text(encoding="utf-8")))

    # Build ONLY the 8 non-blind evaluation suites
    lex_conn = sqlite3.connect(f"file:{lexicon_db.resolve()}?mode=ro", uri=True)
    try:
        with p19c.open_sqlite_exonym_lookup(core_db) as exo_lookup:
            def _prompt_for_eval(src: str, tl: str) -> str:
                if tl == "中文":
                    lm = p19c.load_sqlite_lemma_map(lex_conn, p19c.tokenize_lower(src))
                    eff = p19c.select_glossary_and_exonyms(src, [], "中文", lemma_map=lm, exonym_lookup_fn=exo_lookup)
                    return mtf.build_hymt3_prompt(src, "中文", [list(x) for x in eff])
                return mtf.build_hymt3_prompt(src, tl, [])

            val_ml = m2.load_jsonl_safe(val_ml_path)
            dev17 = m2.load_jsonl_safe(p18_dir / "p16_wild_dev_17.jsonl")
            for it in dev17:
                src = str(it.get("noisy_src") or it.get("clean_src") or "")
                it["prompt"] = _prompt_for_eval(src, str(it.get("target_lang") or "中文"))
            clean_pure = m2.load_jsonl_safe(p82_dir / "p8_2_eval_clean_pure.jsonl")
            for it in clean_pure:
                src = str(it.get("clean_src") or "")
                it["prompt"] = mtf.build_hymt3_prompt(src, str(it.get("target_lang") or "中文"), [])
            holdout_raw = json.loads((p82_dir / "p8_2_holdout_160.json").read_text(encoding="utf-8"))
            holdout_160 = mtf.fix_holdout_glossary_track(holdout_raw)
            for it in holdout_160:
                s = str(it.get("src") or it.get("clean_src") or "")
                if not it.get("prompt"):
                    it["prompt"] = mtf.build_hymt3_prompt(s, str(it.get("target_lang") or "中文"), it.get("glossary") or [])
    finally:
        lex_conn.close()

    gl_100 = json.loads((repo_root / "p19_eval_sets" / "p19_glossary_eval_100.json").read_text(encoding="utf-8"))
    floor_20 = m2.load_jsonl_safe(repo_root / "p19_eval_sets" / "p19_floor_probe.jsonl")
    nc_40 = m2.load_jsonl_safe(repo_root / "p19_eval_sets" / "p19_num_clock_probe.jsonl")
    zh2da_40 = m2.load_jsonl_safe(eval_zh2da_path)

    eval_suites: Dict[str, List[Dict[str, Any]]] = {
        "clean_pure": clean_pure,
        "p19_internal_val_multiline": val_ml,
        "p16_wild_dev_17": dev17,
        "p19_glossary_eval_100": gl_100,
        "p19_floor_probe": floor_20,
        "p19_num_clock_probe": nc_40,
        "holdout_160": holdout_160,
        "p19_eval_zh2da_flores": zh2da_40,
    }

    e2e_suites_meta: Dict[str, Dict[str, Any]] = {}
    for e2e_name, base_name in (
        ("p19_num_clock_probe_e2e", "p19_num_clock_probe"),
        ("p19_floor_probe_e2e", "p19_floor_probe"),
        ("holdout_160_e2e", "holdout_160"),
        ("clean_pure_e2e", "clean_pure"),
    ):
        base_items = eval_suites[base_name]
        changed_idxs: List[int] = []
        changed_items: List[Dict[str, Any]] = []
        for idx, it in enumerate(base_items):
            tl = str(it.get("target_lang") or "中文")
            raw_src = str(it.get("clean_src") or it.get("src") or "")
            norm_src = p19c.normalize_danish_for_mt(raw_src, tl)
            if norm_src != raw_src:
                it_c = dict(it)
                it_c["src_raw"] = raw_src
                it_c["norm_src"] = norm_src
                it_c["prompt"] = mtf.build_hymt3_prompt(norm_src, tl, it.get("glossary") or [])
                changed_idxs.append(idx)
                changed_items.append(it_c)
        e2e_suites_meta[e2e_name] = {
            "base_suite": base_name,
            "changed_idxs": changed_idxs,
            "changed_items": changed_items,
        }

    d2_dir = p19_dir / f"m3_d2_{version_tag}"
    d2_dir.mkdir(parents=True, exist_ok=True)
    run_payloads: Dict[str, Dict[str, Any]] = {}
    candidates = _wise_ft_candidates(version_tag)

    by_ckpt: Dict[str, List[Tuple[str, float]]] = {}
    for tag, ckpt_fname, alpha_eff, _ in candidates:
        ckpt_path = ckpt_dir / ckpt_fname
        ckpt_sha = m2.compute_sha256(ckpt_path)
        cache_path = d2_dir / f"preds_bf16_{tag}.json"
        if m2.verify_sha256_sidecar(cache_path, min_bytes=512):
            cached = json.loads(cache_path.read_text(encoding="utf-8"))
            req_e2e = set(e2e_suites_meta.keys())
            if (
                str(cached.get("train_mix_sha256") or "") == train_mix_sha
                and str(cached.get("ckpt_sha256") or "") == ckpt_sha
                and float(cached.get("alpha_eff", -1.0)) == float(alpha_eff)
                and str(cached.get("inference_fallback_mode") or "") == "strict_bs1"
                and (set(eval_suites.keys()) | req_e2e).issubset(set(cached.get("preds_by_suite", {}).keys()))
            ):
                run_payloads[tag] = cached
                print(f"[D2-{version_tag} SKIP] Cached {cache_path.name}", flush=True)
                continue
        by_ckpt.setdefault(ckpt_fname, []).append((tag, alpha_eff))

    if by_ckpt:
        tokenizer = AutoTokenizer.from_pretrained(str(base_dir))
        try:
            model = AutoModelForCausalLM.from_pretrained(str(base_dir), dtype=torch.bfloat16, device_map="cuda")
        except TypeError:
            model = AutoModelForCausalLM.from_pretrained(str(base_dir), torch_dtype=torch.bfloat16, device_map="cuda")
        c3._inject_lora(model, r=64, alpha=128.0, dropout=0.10)
        model.eval()

        for ckpt_fname, cand_list in by_ckpt.items():
            ckpt_path = ckpt_dir / ckpt_fname
            ckpt_sha = m2.compute_sha256(ckpt_path)
            ckpt = torch.load(str(ckpt_path), map_location="cpu", weights_only=False)
            _load_lora_state_dict(model, ckpt["lora_state_dict"])

            for tag, alpha_eff in cand_list:
                _set_lora_alpha_eff(model, alpha_eff)
                preds_by_suite: Dict[str, List[str]] = {}
                leftpad_gates: Dict[str, bool] = {}
                for s_name, s_items in eval_suites.items():
                    prompts = [str(it["prompt"]) for it in s_items]
                    preds, lp_ok = c3._generate_bf16_with_leftpad_gate(
                        model,
                        tokenizer,
                        prompts,
                        batch_size=16,
                        max_new_tokens=384,
                        use_llamacpp_penalty=True,
                        force_bs1=True,
                    )
                    preds_by_suite[s_name] = preds
                    leftpad_gates[s_name] = lp_ok

                for e2e_name, meta in e2e_suites_meta.items():
                    base_preds = list(preds_by_suite[meta["base_suite"]])
                    if meta["changed_items"]:
                        ch_prompts = [str(it["prompt"]) for it in meta["changed_items"]]
                        ch_preds, _ = c3._generate_bf16_with_leftpad_gate(
                            model,
                            tokenizer,
                            ch_prompts,
                            batch_size=16,
                            max_new_tokens=384,
                            use_llamacpp_penalty=True,
                            force_bs1=True,
                        )
                        for idx, pr in zip(meta["changed_idxs"], ch_preds):
                            base_preds[idx] = pr
                    preds_by_suite[e2e_name] = base_preds

                fb_mode = "strict_bs1"
                payload = {
                    "tag": tag,
                    "ckpt_file": ckpt_fname,
                    "ckpt_sha256": ckpt_sha,
                    "alpha_eff": float(alpha_eff),
                    "train_mix_sha256": train_mix_sha,
                    "leftpad_gates": leftpad_gates,
                    "inference_fallback_mode": fb_mode,
                    "preds_by_suite": preds_by_suite,
                }
                m2.atomic_write_json(d2_dir / f"preds_bf16_{tag}.json", payload, write_sha256=True)
                run_payloads[tag] = payload
                print(f"[D2-{version_tag} EVAL] {tag} done (alpha_eff={alpha_eff}, mode={fb_mode})", flush=True)

        del model
        gc.collect()
        torch.cuda.empty_cache()

    jni_bin = work_dir / "p18_jni_batch_eval_build" / "p18_jni_batch_eval"
    p8_gguf = _stage_p8_q8_0(work_dir, p8_dir)
    p8_cp_cache = d2_dir / "preds_p8_Q8_0_clean_pure.json"
    if m2.verify_sha256_sidecar(p8_cp_cache, min_bytes=256):
        p8_payload = json.loads(p8_cp_cache.read_text(encoding="utf-8"))
    else:
        p8_preds = _eval_gguf_suites(
            gguf_path=p8_gguf, jni_bin=jni_bin, suites={"clean_pure": clean_pure}, work_dir=work_dir, prefix=f"d2_{version_tag}_p8q8"
        )
        p8_payload = {"tag": "p8_Q8_0", "preds_by_suite": p8_preds}
        m2.atomic_write_json(p8_cp_cache, p8_payload, write_sha256=True)

    # Single-pass MetricX (Ref + QE on clean_pure) & COMET scoring across all 7 candidates + p8_Q8_0 (clean_pure)
    mx_suites = {**eval_suites, "clean_pure_e2e": clean_pure}
    mx_scores = c3._score_metricx_all(mx_suites, run_payloads, force_qe=False)
    mx_qe_cp = c3._score_metricx_all({"clean_pure": clean_pure, "clean_pure_e2e": clean_pure}, run_payloads, force_qe=True)
    mx_p8_cp = c3._score_metricx_all({"clean_pure": clean_pure}, {"p8_Q8_0": p8_payload}, force_qe=False)["p8_Q8_0"]["clean_pure"]
    mx_p8_cp_qe = c3._score_metricx_all({"clean_pure": clean_pure}, {"p8_Q8_0": p8_payload}, force_qe=True)["p8_Q8_0"]["clean_pure"]

    comet_scores = c3._score_comet_all(mx_suites, run_payloads, work_dir)
    cm_p8_cp = c3._score_comet_all({"clean_pure": clean_pure}, {"p8_Q8_0": p8_payload}, work_dir).get("p8_Q8_0", {}).get("clean_pure", [])

    def _val_basic(s: str, h: str, tl: str) -> bool:
        return bool(str(h or "").strip()) and not m2.has_degenerate_repetition(h)

    summary_by_cand: Dict[str, Dict[str, Any]] = {tag: {} for tag in run_payloads}
    clean_pure_vs_p8_ci: Dict[str, Dict[str, Any]] = {}
    clean_pure_by_dir: Dict[str, Dict[str, Any]] = {}
    clean_pure_e2e_by_dir: Dict[str, Dict[str, Any]] = {}
    holdout_by_cand: Dict[str, Dict[str, Any]] = {}

    for s_name, s_items in eval_suites.items():
        for tag in run_payloads:
            hyps = run_payloads[tag]["preds_by_suite"][s_name]
            mx = mx_scores[tag][s_name]
            cm = comet_scores.get(tag, {}).get(s_name, [])
            rule_ok = sum(
                1 for it, h in zip(s_items, hyps)
                if p18c.p19_rule_pass(
                    _val_basic,
                    str(it.get("noisy_src") or it.get("clean_src") or it.get("src") or ""),
                    h,
                    str(it.get("target_lang") or "中文"),
                )
            )
            entry: Dict[str, Any] = {
                "n": len(s_items),
                "metricx_mean": round(float(np.mean(mx)), 4),
                "comet_mean": round(float(np.mean(cm)), 4) if cm else None,
                "p19_rule_pass_rate": round(rule_ok / float(len(s_items)), 4),
            }
            if s_name in ("p19_internal_val_multiline", "p16_wild_dev_17"):
                early_eos = 0
                for it, h in zip(s_items, hyps):
                    src = str(it.get("noisy_src") or it.get("clean_src") or it.get("src") or "")
                    if "\n" in src:
                        detail = p18c.evaluate_p19_rule_detail(_val_basic, src, h, str(it.get("target_lang") or "中文"))
                        if any(r.startswith("multiline_") for r in detail["reasons"]):
                            early_eos += 1
                entry["multiline_early_eos_count"] = early_eos
            if s_name == "p19_glossary_eval_100":
                gl_res = mtf.score_glossary_track(s_items, hyps, gate_threshold=0.95)
                entry["strict_acc"] = gl_res["strict_rate"]
                entry["lenient_acc"] = gl_res["lenient_rate"]
            if s_name == "p19_floor_probe":
                fl_res = p19c.score_floor_probe(s_items, hyps)
                fl_e2e = p19c.score_floor_probe(s_items, run_payloads[tag]["preds_by_suite"]["p19_floor_probe_e2e"])
                entry["floor_acc"] = fl_res["accuracy"]
                entry["floor_acc_e2e"] = fl_e2e["accuracy"]
            if s_name == "p19_num_clock_probe":
                nc_res = p19c.score_num_clock_probe(s_items, hyps)
                nc_e2e = p19c.score_num_clock_probe(s_items, run_payloads[tag]["preds_by_suite"]["p19_num_clock_probe_e2e"])
                entry["num_clock_acc"] = nc_res["accuracy"]
                entry["num_clock_by_cat"] = nc_res["by_category"]
                entry["num_clock_acc_e2e"] = nc_e2e["accuracy"]
                entry["num_clock_e2e_by_cat"] = nc_e2e["by_category"]
            if s_name == "holdout_160":
                ho_bare = p82_mod.score_p8_holdout_160(s_items, hyps, tag, p8_seen_keys=seen_keys)
                hyps_e2e = run_payloads[tag]["preds_by_suite"]["holdout_160_e2e"]
                ho_e2e = p82_mod.score_p8_holdout_160(s_items, hyps_e2e, f"{tag}_e2e", p8_seen_keys=seen_keys)
                asr_items = [it for it in s_items if str(it.get("track") or "") == "asr_spoken"]
                asr_bare = [h for it, h in zip(s_items, hyps) if str(it.get("track") or "") == "asr_spoken"]
                asr_e2e = [h for it, h in zip(s_items, hyps_e2e) if str(it.get("track") or "") == "asr_spoken"]
                asr_constr = [(it, hb, he) for it, hb, he in zip(asr_items, asr_bare, asr_e2e) if it.get("must_contain")]
                bare_norm_pct = round(100.0 * sum(p19c.must_contain_hit_symmetric(hb, it["must_contain"], track="asr_spoken") for it, hb, _ in asr_constr) / max(1, len(asr_constr)), 2)
                e2e_norm_pct = round(100.0 * sum(p19c.must_contain_hit_symmetric(he, it["must_contain"], track="asr_spoken") for it, _, he in asr_constr) / max(1, len(asr_constr)), 2)
                ho_bare["asr_spoken_norm_pct"] = bare_norm_pct
                ho_bare["e2e"] = {**ho_e2e, "asr_spoken_norm_pct": e2e_norm_pct}
                holdout_by_cand[tag] = ho_bare
            summary_by_cand[tag][s_name] = entry

            if s_name == "clean_pure":
                qe_v = mx_qe_cp[tag]["clean_pure"]
                entry["qe_metricx_mean"] = round(float(np.mean(qe_v)), 4)
                clean_pure_vs_p8_ci[tag] = p18c.paired_bootstrap_ci(
                    mx, mx_p8_cp, n_resamples=1000, seed=20261218, higher_is_better=False
                )
                clean_pure_by_dir[tag] = compute_clean_pure_by_dir(clean_pure, mx, cm or None, qe_v)
                clean_pure_e2e_by_dir[tag] = compute_clean_pure_by_dir(
                    clean_pure,
                    mx_scores[tag]["clean_pure_e2e"],
                    comet_scores.get(tag, {}).get("clean_pure_e2e") or None,
                    mx_qe_cp[tag]["clean_pure_e2e"],
                )

    p8_dir_bd = compute_clean_pure_by_dir(clean_pure, mx_p8_cp, cm_p8_cp or None, mx_p8_cp_qe)
    p8_q8_0_clean_pure = {"n": len(clean_pure), "metricx_mean": round(float(np.mean(mx_p8_cp)), 4), **p8_dir_bd}

    gate_res = evaluate_d2_v3_pregate(
        summary_by_cand=summary_by_cand,
        clean_pure_by_dir=clean_pure_by_dir,
        holdout_by_cand=holdout_by_cand,
        version_tag=version_tag,
    )

    # Q8_0-in-the-loop for Top-2 passing BF16 candidates
    q8_loop_results: Dict[str, Dict[str, Any]] = {}
    q8_passing: List[Tuple[float, str]] = []
    if gate_res["pre_gate_passed"]:
        llama_dir = repo_root / "third_party" / "llama.cpp"
        head = subprocess.check_output(["git", "-C", str(llama_dir), "rev-parse", "HEAD"], text=True).strip()
        if head != d34.PINNED_LLAMA_CPP_HEAD:
            raise RuntimeError(f"third_party/llama.cpp HEAD={head} != pinned {d34.PINNED_LLAMA_CPP_HEAD}")
        bins_dir = work_dir / "llama_bins_sm80"
        llama_env = {**os.environ, "LD_LIBRARY_PATH": f"{bins_dir}:{os.environ.get('LD_LIBRARY_PATH', '')}"}
        nc_e2e_items = [
            {
                **it,
                "prompt": mtf.build_hymt3_prompt(
                    p19c.normalize_danish_for_mt(str(it["src"]), str(it["target_lang"])),
                    str(it["target_lang"]),
                    [],
                ),
            }
            for it in nc_40
        ]
        q8_suites = {
            "clean_pure": clean_pure,
            "p19_num_clock_probe": nc_40,
            "p19_num_clock_probe_e2e": nc_e2e_items,
            "p19_floor_probe": floor_20,
        }
        q8_payloads: Dict[str, Dict[str, Any]] = {}

        for cand_tag in gate_res["top2_bf16_tags"]:
            rp = run_payloads[cand_tag]
            tmp_hf = work_dir / f"d2_q8loop_{cand_tag}_hf"
            tmp_f16 = work_dir / f"d2_q8loop_{cand_tag}_f16.gguf"
            tmp_q8 = work_dir / f"d2_q8loop_{cand_tag}_q8.gguf"
            try:
                d34._merge_lora_cpu_fp32(
                    base_dir=base_dir,
                    ckpt_path=ckpt_dir / rp["ckpt_file"],
                    merged_hf_dir=tmp_hf,
                    alpha_eff=float(rp["alpha_eff"]),
                    winner_ckpt_sha256=str(rp["ckpt_sha256"]),
                    merge_dtype="float16",
                )
                d34._ensure_hy_mt3_eog_120020_in_hf_configs(tmp_hf)
                if tmp_f16.is_file():
                    tmp_f16.unlink()
                subprocess.run(
                    [sys.executable, str(llama_dir / "convert_hf_to_gguf.py"), str(tmp_hf), "--outfile", str(tmp_f16), "--outtype", "f16"],
                    check=True,
                )
                d34._verify_gguf_bos_eog(tmp_f16, llama_dir)
                if tmp_q8.is_file():
                    tmp_q8.unlink()
                subprocess.run([str(bins_dir / "llama-quantize"), str(tmp_f16), str(tmp_q8), "Q8_0"], env=llama_env, check=True)
                d34._verify_gguf_bos_eog(tmp_q8, llama_dir)
                preds_q8 = _eval_gguf_suites(
                    gguf_path=tmp_q8, jni_bin=jni_bin, suites=q8_suites, work_dir=work_dir, prefix=f"d2_q8loop_{cand_tag}"
                )
                q8_payloads[cand_tag] = {"preds_by_suite": preds_q8}
            finally:
                if tmp_hf.exists():
                    shutil.rmtree(tmp_hf, ignore_errors=True)
                for tmp_f in (tmp_f16, tmp_q8):
                    if tmp_f.is_file():
                        tmp_f.unlink()

        mx_q8_loop = c3._score_metricx_all({"clean_pure": clean_pure}, q8_payloads)
        for cand_tag in gate_res["top2_bf16_tags"]:
            q8_cp_mx = float(np.mean(mx_q8_loop[cand_tag]["clean_pure"]))
            bf16_cp_mx = float(summary_by_cand[cand_tag]["clean_pure"]["metricx_mean"])
            q8_fl = float(p19c.score_floor_probe(floor_20, q8_payloads[cand_tag]["preds_by_suite"]["p19_floor_probe"])["accuracy"])
            q8_nc = float(p19c.score_num_clock_probe(nc_40, q8_payloads[cand_tag]["preds_by_suite"]["p19_num_clock_probe"])["accuracy"])
            q8_nc_e2e = float(p19c.score_num_clock_probe(nc_40, q8_payloads[cand_tag]["preds_by_suite"]["p19_num_clock_probe_e2e"])["accuracy"])
            q8_res = evaluate_q8_in_the_loop_gate(
                q8_clean_pure_mx=q8_cp_mx,
                bf16_clean_pure_mx=bf16_cp_mx,
                q8_floor_acc=q8_fl,
                q8_num_clock_acc=q8_nc,
            )
            q8_res["q8_num_clock_acc_e2e"] = round(q8_nc_e2e, 4)
            q8_loop_results[cand_tag] = q8_res
            if q8_res["passed"]:
                q8_passing.append((q8_cp_mx, cand_tag))

    final_passed = len(q8_passing) > 0
    winner_tag: Optional[str] = None
    winner_ckpt: Optional[str] = None
    winner_ckpt_sha: Optional[str] = None
    winner_alpha_eff: Optional[float] = None
    winner_preds_path: Optional[str] = None
    if final_passed:
        q8_passing.sort()
        winner_tag = q8_passing[0][1]
        wp = run_payloads[winner_tag]
        winner_ckpt = str(ckpt_dir / wp["ckpt_file"])
        winner_ckpt_sha = str(wp["ckpt_sha256"])
        winner_alpha_eff = float(wp["alpha_eff"])
        winner_preds_path = str(d2_dir / f"preds_bf16_{winner_tag}.json")

    fb_modes = {t: run_payloads[t]["inference_fallback_mode"] for t in run_payloads}
    selection = {
        "version_tag": version_tag,
        "kl_beta": kl_beta,
        "train_mix_sha256": train_mix_sha,
        "blind_eval_set_accessed": False,
        "pre_gate_passed": final_passed,
        "bf16_pre_gate_passed": gate_res["pre_gate_passed"],
        "top2_bf16_tags": gate_res["top2_bf16_tags"],
        "q8_in_the_loop_results": q8_loop_results,
        "winner_tag": winner_tag,
        "winner_ckpt": winner_ckpt,
        "winner_ckpt_sha256": winner_ckpt_sha,
        "winner_alpha_eff": winner_alpha_eff,
        "winner_preds_path": winner_preds_path,
        "inference_fallback_modes": fb_modes,
        "p8_q8_0_clean_pure": p8_q8_0_clean_pure,
        "clean_pure_vs_p8_ci": clean_pure_vs_p8_ci,
        "clean_pure_by_dir": clean_pure_by_dir,
        "clean_pure_e2e_by_dir": clean_pure_e2e_by_dir,
        "holdout_by_cand": holdout_by_cand,
        "pre_gate_details": gate_res["pre_gate_details"],
        "leftpad_gates_all_true": all(all(run_payloads[t]["leftpad_gates"].values()) for t in run_payloads),
        "summary_by_candidate": summary_by_cand,
    }
    m2.atomic_write_json(d2_dir / f"m3_d2_{version_tag}_checkpoint_selection.json", selection, write_sha256=True)

    md = [
        f"# DKApp P19.3 D2-{version_tag} WiSE-FT + Q8_0-in-the-Loop 选优报告 (`kl_beta={kl_beta}`)\n",
        f"- **`train_mix_sha256`**: `{train_mix_sha}`",
        f"- **`pre_gate_passed`**: `{final_passed}` (BF16=`{gate_res['pre_gate_passed']}`, Top2=`{gate_res['top2_bf16_tags']}`)",
        f"- **`winner_tag`**: `{winner_tag}` (`alpha_eff={winner_alpha_eff}`)",
        f"- **`p8_Q8_0 clean_pure`**: Ref-MX=`{p8_q8_0_clean_pure['metricx_mean']}` / QE-MX=`{round(float(np.mean(mx_p8_cp_qe)), 4)}` / COMET=`{round(float(np.mean(cm_p8_cp)), 4) if cm_p8_cp else None}` (FL50=`{p8_q8_0_clean_pure['da2zh_fleurs50_mx']}`, Wikt9=`{p8_q8_0_clean_pure['da2zh_wikt9_mx']}`, DA->EN=`{p8_q8_0_clean_pure['da2en_mx']}`)\n",
        "## 各候选 WiSE-FT 指标摘要（裸模 vs 端到端预归一化）",
        "| Tag | clean_pure Ref/QE/COMET (FL50 / DA->EN) | val_ml MX (eos) | nc_40 (Bare/E2E) | floor_20 (Bare/E2E) | glossary (S/L) | zh2da MX | holdout asr_norm (Bare/E2E) | BF16 Gate | Q8 Loop |",
        "|---|---|---|---|---|---|---|---|---|---|",
    ]
    for tag, _, _, _ in candidates:
        se = summary_by_cand[tag]
        bd = clean_pure_by_dir[tag]
        d_en = bd["da2en_mx"]
        fl50 = bd["da2zh_fleurs50_mx"]
        qe_cp = se["clean_pure"].get("qe_metricx_mean")
        cm_cp = se["clean_pure"].get("comet_mean")
        pg = gate_res["pre_gate_details"].get(tag, {}).get("passed", "REF")
        q8p = q8_loop_results.get(tag, {}).get("passed", "-")
        ho = holdout_by_cand[tag]
        md.append(
            f"| `{tag}` | {se['clean_pure']['metricx_mean']}/{qe_cp}/{cm_cp} ({fl50} / {d_en}) | "
            f"{se['p19_internal_val_multiline']['metricx_mean']} ({se['p19_internal_val_multiline']['multiline_early_eos_count']}) | "
            f"{se['p19_num_clock_probe']['num_clock_acc']}/{se['p19_num_clock_probe']['num_clock_acc_e2e']} | "
            f"{se['p19_floor_probe']['floor_acc']}/{se['p19_floor_probe']['floor_acc_e2e']} | "
            f"{se['p19_glossary_eval_100']['strict_acc']}/{se['p19_glossary_eval_100']['lenient_acc']} | "
            f"{se['p19_eval_zh2da_flores']['metricx_mean']} | "
            f"{ho['asr_spoken_norm_pct']}%/{ho['e2e']['asr_spoken_norm_pct']}% | `{pg}` | `{q8p}` |"
        )
    m2.atomic_write_bytes(
        d2_dir / f"m3_d2_{version_tag}_checkpoint_selection.md",
        ("\n".join(md) + "\n").encode("utf-8"),
        write_sha256=True,
    )

    if not final_passed:
        print(f"[D2-{version_tag} FAIL] Pre-gate / Q8_0-in-the-loop failed! Exiting with code 42.", flush=True)
        return selection, EXIT_PREGATE_FAILED
    print(f"[D2-{version_tag} PASS] Winner={winner_tag} alpha_eff={winner_alpha_eff} ckpt={winner_ckpt}", flush=True)
    return selection, 0


def main(argv: Optional[Sequence[str]] = None) -> int:
    ap = argparse.ArgumentParser(description="P19.2 Stage D1 & D2: Cooled 2-Epoch LoRA & WiSE-FT + Q8_0-in-the-Loop")
    ap.add_argument("--repo-root", default="/content/DKApp")
    ap.add_argument("--p19-dir", default="/content/drive/MyDrive/dkapp_p19_surgical")
    ap.add_argument("--p18-dir", default="/content/drive/MyDrive/dkapp_p18_surgical")
    ap.add_argument("--p82-dir", default="/content/drive/MyDrive/dkapp_p8_2_surgical")
    ap.add_argument("--p8-dir", default="/content/drive/MyDrive/dkapp_p8_hymt3_denmark")
    ap.add_argument("--work-dir", default="/content/p19_work")
    ap.add_argument("--version-tag", default="v3")
    ap.add_argument("--seed", type=int, default=42)
    ap.add_argument("--kl-beta", type=float, default=0.0)
    args = ap.parse_args(argv)
    _, rc = run_stage_d1_d2_v3(args)
    return rc


if __name__ == "__main__":
    raise SystemExit(main())
