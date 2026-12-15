#!/usr/bin/env python3
"""
DKApp P19 Milestone 3 — Stage D1 (Full 3-Epoch BF16 LoRA Training) & Stage D2 (Non-Blind Checkpoint Selection):
  - D1: Trains BF16 LoRA (r=64, alpha=128.0, dropout=0.05, 7 linear projections) on M2.2b p19_train_mix.jsonl
        with 5-end BOS [120000, 120006, ..., 120007], max_seq_len=1024, eff_bs=32, 3 epochs,
        AdamW(lr=6e-5, wd=0.02), 7.5% warmup, cosine decay to 0.1*lr, token-normalized weighted CE loss.
        Saves epoch 1/2/3 LoRA checkpoints (+ .sha256) and p19_loss_history.json (+ .sha256).
  - D2: Evaluates epochs (default 2,3,1) on the 6 non-blind suites using
        mtf.LlamaCppRepeatPenaltyProcessor(last_n=64, penalty=1.05) + 32-sample left-pad gate,
        scores with untied MetricX-24 XXL + COMET + p19_rule_pass + glossary + floor_probe,
        applies pre-gate on Epoch 2 & 3, writes m3_d2_checkpoint_selection.{json,md},
        and exits with code 42 if pre_gate_passed is False.
"""

from __future__ import annotations

import argparse
import gc
import json
import math
import random
import sqlite3
import sys
import time
from pathlib import Path
from typing import Any, Dict, List, Mapping, Optional, Sequence, Tuple

import numpy as np
import torch
import torch.nn as nn

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import p17_mt_eval_fixes as mtf  # noqa: E402
import p18_common as p18c  # noqa: E402
import p19_common as p19c  # noqa: E402
import p19_m2_c3_ablation_2x2 as c3  # noqa: E402
import p19_m2_common as m2  # noqa: E402

HY_BOS_ID = 120000
HY_PAD_ID = 120002
HY_USER_ID = 120006
HY_ASSISTANT_ID = 120007
HY_EOS_ID = 120020

EXIT_PREGATE_FAILED = 42


def _extract_lora_state_dict(model: nn.Module) -> Dict[str, torch.Tensor]:
    sd: Dict[str, torch.Tensor] = {}
    for name, mod in model.named_modules():
        if isinstance(mod, c3.NativeLoRALinear):
            sd[f"{name}.lora_A"] = mod.lora_A.detach().cpu().clone()
            sd[f"{name}.lora_B"] = mod.lora_B.detach().cpu().clone()
    return sd


def _load_lora_state_dict(model: nn.Module, lora_sd: Mapping[str, torch.Tensor]) -> None:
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


def _all_epoch_ckpts_valid(ckpt_dir: Path, train_mix_sha: str, epochs: Sequence[int] = (1, 2, 3)) -> bool:
    for ep in epochs:
        p = ckpt_dir / f"p19_lora_ep{ep}.pt"
        if not m2.verify_sha256_sidecar(p, min_bytes=1024):
            return False
        obj = torch.load(str(p), map_location="cpu", weights_only=False)
        if str(obj.get("train_mix_sha256") or "") != train_mix_sha:
            return False
    return True


def run_stage_d1(
    *,
    train_rows: Sequence[Mapping[str, Any]],
    train_mix_sha: str,
    base_dir: Path,
    ckpt_dir: Path,
    p19_dir: Path,
    seed: int = 42,
    epochs: int = 3,
) -> Dict[str, Any]:
    ckpt_dir.mkdir(parents=True, exist_ok=True)
    loss_hist_path = p19_dir / "p19_loss_history.json"
    if _all_epoch_ckpts_valid(ckpt_dir, train_mix_sha, tuple(range(1, epochs + 1))) and m2.verify_sha256_sidecar(loss_hist_path):
        print("[D1 SKIP] Verified epoch 1..3 LoRA checkpoints & loss history exist for current train_mix.", flush=True)
        return json.loads(loss_hist_path.read_text(encoding="utf-8"))

    from transformers import AutoModelForCausalLM, AutoTokenizer

    random.seed(seed)
    np.random.seed(seed)
    torch.manual_seed(seed)
    torch.cuda.manual_seed_all(seed)

    tokenizer = AutoTokenizer.from_pretrained(str(base_dir))
    try:
        model = AutoModelForCausalLM.from_pretrained(str(base_dir), dtype=torch.bfloat16, device_map="cuda")
    except TypeError:
        model = AutoModelForCausalLM.from_pretrained(str(base_dir), torch_dtype=torch.bfloat16, device_map="cuda")

    encoded: List[Tuple[List[int], List[int], float]] = []
    for r in train_rows:
        p_ids = [HY_BOS_ID, HY_USER_ID] + tokenizer.encode(r["prompt"], add_special_tokens=False) + [HY_ASSISTANT_ID]
        t_ids = tokenizer.encode(r["target"], add_special_tokens=False) + [HY_EOS_ID]
        if len(p_ids) + len(t_ids) <= 1024 and len(t_ids) >= 2:
            encoded.append((p_ids + t_ids, ([-100] * len(p_ids)) + t_ids, float(r.get("sample_weight", 1.0))))

    lora_params = c3._inject_lora(model, r=64, alpha=128.0)
    opt = torch.optim.AdamW(lora_params, lr=6.0e-5, weight_decay=0.02, betas=(0.9, 0.95))

    micro_bs = 8
    grad_accum = 4  # effective batch = 32
    steps_per_epoch = max(1, math.ceil(math.ceil(len(encoded) / micro_bs) / grad_accum))
    total_steps = steps_per_epoch * epochs
    warmup_steps = max(5, int(round(total_steps * 0.075)))

    def _lr_lambda(st: int) -> float:
        if st < warmup_steps:
            return float(st + 1) / float(warmup_steps)
        prog = min(1.0, (st - warmup_steps) / float(max(1, total_steps - warmup_steps)))
        return 0.1 + 0.9 * 0.5 * (1.0 + math.cos(math.pi * prog))

    sched = torch.optim.lr_scheduler.LambdaLR(opt, _lr_lambda)

    device = next(model.parameters()).device
    backbone = model.model
    lm_head = model.lm_head

    config = {
        "r": 64,
        "alpha": 128.0,
        "dropout": 0.05,
        "target_modules": sorted(c3.TARGET_LINEAR_NAMES),
        "lr": 6.0e-5,
        "weight_decay": 0.02,
        "betas": [0.9, 0.95],
        "warmup_frac": 0.075,
        "warmup_steps": warmup_steps,
        "total_steps": total_steps,
        "micro_bs": micro_bs,
        "grad_accum": grad_accum,
        "epochs": epochs,
        "seed": seed,
        "n_train": len(encoded),
    }

    epoch_summaries: List[Dict[str, Any]] = []
    all_losses: List[float] = []
    t_start = time.time()

    for ep in range(1, epochs + 1):
        model.train()
        rng_ep = random.Random(seed + ep * 100)
        jittered = sorted(encoded, key=lambda x: len(x[0]) + rng_ep.randint(-8, 8))
        micro_batches = [jittered[i : i + micro_bs] for i in range(0, len(jittered), micro_bs)]
        rng_ep.shuffle(micro_batches)

        opt.zero_grad(set_to_none=True)
        ep_losses: List[float] = []
        accum_loss = 0.0
        t_ep = time.time()

        for m_idx, mb in enumerate(micro_batches):
            max_l = max(len(x[0]) for x in mb)
            in_ids = torch.full((len(mb), max_l), HY_PAD_ID, dtype=torch.long, device=device)
            labels = torch.full((len(mb), max_l), -100, dtype=torch.long, device=device)
            attn_m = torch.zeros((len(mb), max_l), dtype=torch.long, device=device)
            weights = torch.tensor([x[2] for x in mb], dtype=torch.float32, device=device)
            for ri, (ids, lbl, _) in enumerate(mb):
                L = len(ids)
                in_ids[ri, :L] = torch.tensor(ids, dtype=torch.long, device=device)
                labels[ri, :L] = torch.tensor(lbl, dtype=torch.long, device=device)
                attn_m[ri, :L] = 1

            with torch.amp.autocast("cuda", dtype=torch.bfloat16):
                hidden = backbone(input_ids=in_ids, attention_mask=attn_m, use_cache=False).last_hidden_state
                logits = lm_head(hidden)
                loss = m2.token_normalized_weighted_ce_loss(logits, labels, weights) / float(grad_accum)
            loss.backward()
            accum_loss += float(loss.detach().cpu())

            if (m_idx + 1) % grad_accum == 0 or (m_idx + 1) == len(micro_batches):
                torch.nn.utils.clip_grad_norm_(lora_params, 1.0)
                opt.step()
                sched.step()
                opt.zero_grad(set_to_none=True)
                val_l = round(accum_loss, 4)
                ep_losses.append(val_l)
                all_losses.append(val_l)
                accum_loss = 0.0

        ep_sec = round(time.time() - t_ep, 1)
        ckpt_path = ckpt_dir / f"p19_lora_ep{ep}.pt"
        tmp_ckpt = ckpt_path.with_suffix(".pt.tmp")
        torch.save(
            {
                "epoch": ep,
                "train_mix_sha256": train_mix_sha,
                "config": config,
                "lora_state_dict": _extract_lora_state_dict(model),
            },
            str(tmp_ckpt),
        )
        tmp_ckpt.replace(ckpt_path)
        ckpt_sha = m2.write_sha256_sidecar(ckpt_path)
        ep_mean = round(sum(ep_losses) / float(max(1, len(ep_losses))), 4)
        print(f"[D1 EP{ep}] steps={len(ep_losses)} mean_loss={ep_mean} sec={ep_sec} sha={ckpt_sha[:12]}", flush=True)
        epoch_summaries.append({
            "epoch": ep,
            "steps": len(ep_losses),
            "mean_loss": ep_mean,
            "first5": ep_losses[:5],
            "last5": ep_losses[-5:],
            "sec": ep_sec,
            "ckpt_sha256": ckpt_sha,
        })

    loss_hist = {
        "train_mix_sha256": train_mix_sha,
        "total_sec": round(time.time() - t_start, 1),
        "config": config,
        "epochs": epoch_summaries,
        "losses": all_losses,
    }
    m2.atomic_write_json(loss_hist_path, loss_hist, write_sha256=True)

    del model, opt, sched, lora_params
    gc.collect()
    torch.cuda.empty_cache()
    return loss_hist


def _eval_one_epoch_d2(
    *,
    epoch: int,
    ckpt_path: Path,
    train_mix_sha: str,
    base_dir: Path,
    eval_suites: Mapping[str, Sequence[Mapping[str, Any]]],
    out_path: Path,
) -> Dict[str, Any]:
    if m2.verify_sha256_sidecar(out_path, min_bytes=512):
        cached = json.loads(out_path.read_text(encoding="utf-8"))
        if str(cached.get("train_mix_sha256") or "") == train_mix_sha:
            print(f"[D2 SKIP] Verified cached predictions exist: {out_path.name}", flush=True)
            return cached

    from transformers import AutoModelForCausalLM, AutoTokenizer

    ckpt = torch.load(str(ckpt_path), map_location="cpu", weights_only=False)
    if str(ckpt.get("train_mix_sha256") or "") != train_mix_sha:
        raise RuntimeError(f"Checkpoint {ckpt_path} train_mix_sha256 mismatch!")

    tokenizer = AutoTokenizer.from_pretrained(str(base_dir))
    try:
        model = AutoModelForCausalLM.from_pretrained(str(base_dir), dtype=torch.bfloat16, device_map="cuda")
    except TypeError:
        model = AutoModelForCausalLM.from_pretrained(str(base_dir), torch_dtype=torch.bfloat16, device_map="cuda")

    c3._inject_lora(model, r=64, alpha=128.0)
    _load_lora_state_dict(model, ckpt["lora_state_dict"])
    model.eval()

    preds_by_suite: Dict[str, List[str]] = {}
    leftpad_gates: Dict[str, bool] = {}
    known_drift = False
    for s_name, s_items in eval_suites.items():
        prompts = [str(it["prompt"]) for it in s_items]
        preds, lp_ok = c3._generate_bf16_with_leftpad_gate(
            model,
            tokenizer,
            prompts,
            batch_size=16,
            max_new_tokens=384,
            use_llamacpp_penalty=True,
            skip_probe_if_known_drift=known_drift,
        )
        if not lp_ok:
            known_drift = True
        preds_by_suite[s_name] = preds
        leftpad_gates[s_name] = lp_ok
        print(f"[D2 EP{epoch}] {s_name}: n={len(preds)} leftpad_ok={lp_ok}", flush=True)

    payload = {
        "tag": f"ep{epoch}",
        "epoch": epoch,
        "train_mix_sha256": train_mix_sha,
        "leftpad_gates": leftpad_gates,
        "preds_by_suite": preds_by_suite,
    }
    m2.atomic_write_json(out_path, payload, write_sha256=True)

    del model
    gc.collect()
    torch.cuda.empty_cache()
    return payload


def run_stage_d1_d2(args: argparse.Namespace) -> Tuple[Dict[str, Any], int]:
    repo_root = Path(args.repo_root).resolve()
    p19_dir = Path(args.p19_dir)
    p18_dir = Path(args.p18_dir)
    p82_dir = Path(args.p82_dir)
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

    ckpt_dir = p19_dir / "ckpts"
    run_stage_d1(
        train_rows=all_train,
        train_mix_sha=train_mix_sha,
        base_dir=base_dir,
        ckpt_dir=ckpt_dir,
        p19_dir=p19_dir,
        seed=int(args.seed),
        epochs=3,
    )

    # Build ONLY the 6 non-blind evaluation suites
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
                it["prompt"] = _prompt_for_eval(src, str(it.get("target_lang") or "中文"))
    finally:
        lex_conn.close()

    gl_100 = json.loads((repo_root / "p19_eval_sets" / "p19_glossary_eval_100.json").read_text(encoding="utf-8"))
    floor_20 = m2.load_jsonl_safe(repo_root / "p19_eval_sets" / "p19_floor_probe.jsonl")
    zh2da_40 = m2.load_jsonl_safe(eval_zh2da_path)

    eval_suites: Dict[str, List[Dict[str, Any]]] = {
        "clean_pure": clean_pure,
        "p19_internal_val_multiline": val_ml,
        "p16_wild_dev_17": dev17,
        "p19_glossary_eval_100": gl_100,
        "p19_floor_probe": floor_20,
        "p19_eval_zh2da_flores": zh2da_40,
    }

    eval_epochs = [int(x.strip()) for x in str(args.eval_epochs).split(",") if x.strip()]
    d2_dir = p19_dir / "m3_d2"
    d2_dir.mkdir(parents=True, exist_ok=True)
    run_payloads: Dict[str, Dict[str, Any]] = {}
    for ep in eval_epochs:
        tag = f"ep{ep}"
        run_payloads[tag] = _eval_one_epoch_d2(
            epoch=ep,
            ckpt_path=ckpt_dir / f"p19_lora_ep{ep}.pt",
            train_mix_sha=train_mix_sha,
            base_dir=base_dir,
            eval_suites=eval_suites,
            out_path=d2_dir / f"preds_bf16_ep{ep}.json",
        )

    mx_scores = c3._score_metricx_all(eval_suites, run_payloads)
    comet_scores = c3._score_comet_all(eval_suites, run_payloads, work_dir)

    def _val_basic(s: str, h: str, tl: str) -> bool:
        return bool(str(h or "").strip()) and not m2.has_degenerate_repetition(h)

    summary_by_epoch: Dict[str, Dict[str, Any]] = {tag: {} for tag in run_payloads}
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
                entry["floor_acc"] = fl_res["accuracy"]
            summary_by_epoch[tag][s_name] = entry

    # Pre-gate check on Epoch 2 & 3
    passing_candidates: List[Tuple[float, float, float, int]] = []
    pre_gate_details: Dict[str, Dict[str, Any]] = {}
    for ep in (2, 3):
        tag = f"ep{ep}"
        if tag not in summary_by_epoch:
            continue
        se = summary_by_epoch[tag]
        fl_acc = float(se["p19_floor_probe"]["floor_acc"])
        gl_strict = float(se["p19_glossary_eval_100"]["strict_acc"])
        gl_lenient = float(se["p19_glossary_eval_100"]["lenient_acc"])
        cp_mx = float(se["clean_pure"]["metricx_mean"])
        ml_eos = int(se["p19_internal_val_multiline"]["multiline_early_eos_count"])
        ml_mx = float(se["p19_internal_val_multiline"]["metricx_mean"])
        dev17_mx = float(se["p16_wild_dev_17"]["metricx_mean"])

        ok = (
            fl_acc >= 0.85
            and gl_strict >= 0.90
            and gl_lenient >= 0.95
            and cp_mx <= 0.76
            and ml_eos == 0
        )
        pre_gate_details[tag] = {
            "passed": ok,
            "floor_acc": fl_acc,
            "glossary_strict": gl_strict,
            "glossary_lenient": gl_lenient,
            "clean_pure_metricx": cp_mx,
            "val_multiline_early_eos": ml_eos,
            "mean_cp_ml_metricx": round((cp_mx + ml_mx) / 2.0, 4),
        }
        if ok:
            # Lower mean_cp_ml_metricx is better, higher floor_acc is better, lower dev17_mx is better
            passing_candidates.append(((cp_mx + ml_mx) / 2.0, -fl_acc, dev17_mx, ep))

    pre_gate_passed = len(passing_candidates) > 0
    winner_epoch: Optional[int] = None
    winner_ckpt: Optional[str] = None
    if pre_gate_passed:
        passing_candidates.sort()
        winner_epoch = passing_candidates[0][3]
        winner_ckpt = str(ckpt_dir / f"p19_lora_ep{winner_epoch}.pt")

    selection = {
        "train_mix_sha256": train_mix_sha,
        "blind_eval_set_accessed": False,
        "eval_epochs": eval_epochs,
        "pre_gate_passed": pre_gate_passed,
        "winner_epoch": winner_epoch,
        "winner_ckpt": winner_ckpt,
        "pre_gate_details": pre_gate_details,
        "leftpad_gates_all_true": all(all(run_payloads[t]["leftpad_gates"].values()) for t in run_payloads),
        "summary_by_epoch": summary_by_epoch,
    }
    m2.atomic_write_json(d2_dir / "m3_d2_checkpoint_selection.json", selection, write_sha256=True)

    md = [
        "# DKApp P19 M3 D2 非盲测 Checkpoint 选优报告\n",
        f"- **`train_mix_sha256`**: `{train_mix_sha}`",
        f"- **`pre_gate_passed`**: `{pre_gate_passed}`",
        f"- **`winner_epoch`**: `{winner_epoch}`",
        f"- **`leftpad_gates_all_true`**: `{selection['leftpad_gates_all_true']}`\n",
        "## 各 Epoch 指标摘要",
        "| Epoch | clean_pure MX | val_ml MX (eos) | dev_17 MX | glossary (S/L) | floor_acc | zh2da MX | Pre-Gate |",
        "|---|---:|---:|---:|---|---:|---:|---|",
    ]
    for ep in eval_epochs:
        tag = f"ep{ep}"
        se = summary_by_epoch[tag]
        pg = pre_gate_details.get(tag, {}).get("passed", "N/A")
        md.append(
            f"| `ep{ep}` | {se['clean_pure']['metricx_mean']} | "
            f"{se['p19_internal_val_multiline']['metricx_mean']} ({se['p19_internal_val_multiline']['multiline_early_eos_count']}) | "
            f"{se['p16_wild_dev_17']['metricx_mean']} | "
            f"{se['p19_glossary_eval_100']['strict_acc']}/{se['p19_glossary_eval_100']['lenient_acc']} | "
            f"{se['p19_floor_probe']['floor_acc']} | "
            f"{se['p19_eval_zh2da_flores']['metricx_mean']} | `{pg}` |"
        )
    m2.atomic_write_bytes(
        d2_dir / "m3_d2_checkpoint_selection.md",
        ("\n".join(md) + "\n").encode("utf-8"),
        write_sha256=True,
    )

    if not pre_gate_passed:
        print("[D2 FAIL] Pre-gate failed on Epoch 2 & 3! Exiting with code 42.", flush=True)
        return selection, EXIT_PREGATE_FAILED
    print(f"[D2 PASS] Winner epoch={winner_epoch} ckpt={winner_ckpt}", flush=True)
    return selection, 0


def main(argv: Optional[Sequence[str]] = None) -> int:
    ap = argparse.ArgumentParser(description="P19 M3 Stage D1 & D2: 3-Epoch BF16 LoRA & Non-Blind Selection")
    ap.add_argument("--repo-root", default="/content/DKApp")
    ap.add_argument("--p19-dir", default="/content/drive/MyDrive/dkapp_p19_surgical")
    ap.add_argument("--p18-dir", default="/content/drive/MyDrive/dkapp_p18_surgical")
    ap.add_argument("--p82-dir", default="/content/drive/MyDrive/dkapp_p8_2_surgical")
    ap.add_argument("--work-dir", default="/content/p19_work")
    ap.add_argument("--seed", type=int, default=42)
    ap.add_argument("--eval-epochs", default="2,3,1")
    args = ap.parse_args(argv)
    _, rc = run_stage_d1_d2(args)
    return rc


if __name__ == "__main__":
    raise SystemExit(main())
