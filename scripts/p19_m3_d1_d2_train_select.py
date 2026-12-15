#!/usr/bin/env python3
"""
DKApp P19 Milestone 3.1 — Stage D1-v2 (Cooled 2-Epoch BF16 LoRA) & Stage D2-v2 (WiSE-FT Non-Blind Selection):
  - Physical blind isolation: ZERO references to any blind test set anywhere in this file.
  - D1-v2: Trains BF16 LoRA (r=64, alpha=128.0, dropout=0.10, 7 linear projections) on M2.2b p19_train_mix.jsonl
           with 5-end BOS [120000, 120006, ..., 120007], max_seq_len=1024, micro_bs=8, grad_accum=8 (eff=64),
           2 epochs (378 steps), lr=3.5e-5, wd=0.05, 8% warmup (30 steps), cosine decay to 0.08*lr,
           token-normalized weighted CE loss. Saves ckpts at steps 189 (ep1p0), 284 (ep1p5), 378 (ep2p0).
  - D2-v2: Evaluates 6 WiSE-FT candidates {ep1p5, ep2p0} x alpha_eff in {128.0, 96.0, 80.0}
           (+ ep1p0_a128 reference) on the 6 non-blind suites using LlamaCppRepeatPenaltyProcessor(last_n=64, 1.05)
           + 32-sample left-pad gate, plus p8_Q8_0 on clean_pure in the same MetricX/COMET pass.
           Applies 5-gate pre-gate, writes m3_d2_v2/m3_d2_v2_checkpoint_selection.{json,md}, exits 42 on fail.
"""

from __future__ import annotations

import argparse
import gc
import json
import math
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

EXPECTED_M2_2B_TRAIN_SHA256 = "0dbc7dc14fb23131ae4706ff7f5560aef402427b824f3f9a5a298848585cae41"
EXIT_PREGATE_FAILED = 42

V2_CKPT_SPECS: Tuple[Tuple[int, str, float], ...] = (
    (189, "p19_lora_v2_ep1p0.pt", 1.0),
    (284, "p19_lora_v2_ep1p5.pt", 1.5),
    (378, "p19_lora_v2_ep2p0.pt", 2.0),
)

WISE_FT_CANDIDATES: Tuple[Tuple[str, str, float, bool], ...] = (
    ("ep1p5_a128", "p19_lora_v2_ep1p5.pt", 128.0, True),
    ("ep1p5_a96", "p19_lora_v2_ep1p5.pt", 96.0, True),
    ("ep1p5_a80", "p19_lora_v2_ep1p5.pt", 80.0, True),
    ("ep2p0_a128", "p19_lora_v2_ep2p0.pt", 128.0, True),
    ("ep2p0_a96", "p19_lora_v2_ep2p0.pt", 96.0, True),
    ("ep2p0_a80", "p19_lora_v2_ep2p0.pt", 80.0, True),
    ("ep1p0_a128", "p19_lora_v2_ep1p0.pt", 128.0, False),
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


def evaluate_d2_v2_pregate(
    *,
    summary_by_cand: Mapping[str, Mapping[str, Any]],
    clean_pure_vs_p8_ci: Mapping[str, Mapping[str, Any]],
) -> Dict[str, Any]:
    """Evaluate 5-gate D2-v2 Pre-Gate on the 6 WiSE-FT candidates and pick unique winner."""
    passing: List[Tuple[float, float, float, str]] = []
    details: Dict[str, Dict[str, Any]] = {}

    for tag, _, alpha_eff, is_main in WISE_FT_CANDIDATES:
        if not is_main or tag not in summary_by_cand:
            continue
        se = summary_by_cand[tag]
        fl_acc = float(se["p19_floor_probe"]["floor_acc"])
        gl_strict = float(se["p19_glossary_eval_100"]["strict_acc"])
        gl_lenient = float(se["p19_glossary_eval_100"]["lenient_acc"])
        ml_eos = int(se["p19_internal_val_multiline"]["multiline_early_eos_count"])
        zh2da_mx = float(se["p19_eval_zh2da_flores"]["metricx_mean"])
        cp_mx = float(se["clean_pure"]["metricx_mean"])
        ml_mx = float(se["p19_internal_val_multiline"]["metricx_mean"])
        dev17_mx = float(se["p16_wild_dev_17"]["metricx_mean"])
        ci_hi = float(clean_pure_vs_p8_ci[tag]["ci95_hi"])

        g1 = fl_acc >= 0.90
        g2 = (gl_strict >= 0.90) and (gl_lenient >= 0.95)
        g3 = ml_eos == 0
        g4 = zh2da_mx <= 3.60
        g5 = (cp_mx <= 0.76) or (ci_hi <= 0.04)
        ok = bool(g1 and g2 and g3 and g4 and g5)

        mean_cp_ml = round((cp_mx + ml_mx) / 2.0, 4)
        details[tag] = {
            "passed": ok,
            "alpha_eff": alpha_eff,
            "g1_floor_ge_090": g1,
            "g2_glossary_ok": g2,
            "g3_val_ml_eos_0": g3,
            "g4_zh2da_le_360": g4,
            "g5_clean_pure_ok": g5,
            "floor_acc": fl_acc,
            "glossary_strict": gl_strict,
            "glossary_lenient": gl_lenient,
            "val_multiline_early_eos": ml_eos,
            "zh2da_metricx": zh2da_mx,
            "clean_pure_metricx": cp_mx,
            "clean_pure_vs_p8_ci95_hi": ci_hi,
            "mean_cp_ml_metricx": mean_cp_ml,
        }
        if ok:
            passing.append((mean_cp_ml, -fl_acc, dev17_mx, tag))

    passed = len(passing) > 0
    winner_tag: Optional[str] = None
    if passed:
        passing.sort()
        winner_tag = passing[0][3]
    return {
        "pre_gate_passed": passed,
        "winner_tag": winner_tag,
        "pre_gate_details": details,
    }


def _all_v2_ckpts_valid(ckpt_dir: Path, train_mix_sha: str) -> bool:
    import torch

    for _, fname, _ in V2_CKPT_SPECS:
        p = ckpt_dir / fname
        if not m2.verify_sha256_sidecar(p, min_bytes=1024):
            return False
        obj = torch.load(str(p), map_location="cpu", weights_only=False)
        if str(obj.get("train_mix_sha256") or "") != train_mix_sha:
            return False
    return True


def run_stage_d1_v2(
    *,
    train_rows: Sequence[Mapping[str, Any]],
    train_mix_sha: str,
    base_dir: Path,
    ckpt_dir: Path,
    seed: int = 42,
) -> Dict[str, Any]:
    import torch
    import p19_m2_c3_ablation_2x2 as c3
    from transformers import AutoModelForCausalLM, AutoTokenizer

    ckpt_dir.mkdir(parents=True, exist_ok=True)
    loss_hist_path = ckpt_dir / "p19_loss_history_v2.json"
    if _all_v2_ckpts_valid(ckpt_dir, train_mix_sha) and m2.verify_sha256_sidecar(loss_hist_path):
        print("[D1-v2 SKIP] Verified v2 checkpoints & loss history exist for current train_mix.", flush=True)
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

    encoded: List[Tuple[List[int], List[int], float]] = []
    for r in train_rows:
        p_ids = [HY_BOS_ID, HY_USER_ID] + tokenizer.encode(r["prompt"], add_special_tokens=False) + [HY_ASSISTANT_ID]
        t_ids = tokenizer.encode(r["target"], add_special_tokens=False) + [HY_EOS_ID]
        if len(p_ids) + len(t_ids) <= 1024 and len(t_ids) >= 2:
            encoded.append((p_ids + t_ids, ([-100] * len(p_ids)) + t_ids, float(r.get("sample_weight", 1.0))))

    lora_params = c3._inject_lora(model, r=64, alpha=128.0, dropout=0.10)
    opt = torch.optim.AdamW(lora_params, lr=3.5e-5, weight_decay=0.05, betas=(0.9, 0.95))

    micro_bs = 8
    grad_accum = 8  # effective batch = 64 -> 189 steps/epoch
    epochs = 2
    steps_per_epoch = max(1, math.ceil(math.ceil(len(encoded) / micro_bs) / grad_accum))
    total_steps = steps_per_epoch * epochs
    warmup_steps = max(5, int(round(total_steps * 0.08)))  # ~30 steps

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
        "n_train": len(encoded),
    }

    step_targets = {step: (fname, ep_frac) for step, fname, ep_frac in V2_CKPT_SPECS}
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
                    print(f"[D1-v2 SAVE] step={global_step} ep={ep_frac} -> {fname} sha={ckpt_sha[:12]}", flush=True)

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


def _eval_p8_q8_0_clean_pure(
    *,
    p8_gguf: Path,
    jni_bin: Path,
    clean_pure_items: Sequence[Mapping[str, Any]],
    work_dir: Path,
    out_path: Path,
) -> Dict[str, Any]:
    if m2.verify_sha256_sidecar(out_path, min_bytes=256):
        return json.loads(out_path.read_text(encoding="utf-8"))
    in_p = work_dir / "d2_v2_p8_q8_clean_pure_in.jsonl"
    out_p = work_dir / "d2_v2_p8_q8_clean_pure_out.jsonl"
    in_rows = [{"id": f"cp_{i}", "prompt": str(it["prompt"])} for i, it in enumerate(clean_pure_items)]
    m2.atomic_write_jsonl(in_p, in_rows, write_sha256=False)
    subprocess.run(
        [
            str(jni_bin),
            "--model", str(p8_gguf),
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
    preds = [str(r.get("pred") or r.get("output") or "").strip() for r in m2.load_jsonl_safe(out_p)]
    payload = {"tag": "p8_Q8_0", "preds_by_suite": {"clean_pure": preds}}
    m2.atomic_write_json(out_path, payload, write_sha256=True)
    return payload


def run_stage_d1_d2_v2(args: argparse.Namespace) -> Tuple[Dict[str, Any], int]:
    import torch
    import p19_m2_c3_ablation_2x2 as c3
    from transformers import AutoModelForCausalLM, AutoTokenizer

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
    if train_mix_sha != EXPECTED_M2_2B_TRAIN_SHA256:
        raise RuntimeError(f"Unexpected p19_train_mix.jsonl SHA={train_mix_sha} != {EXPECTED_M2_2B_TRAIN_SHA256}")

    all_train = m2.load_jsonl_safe(train_mix_path)
    base_dir = work_dir / "hy_mt3_1p8b_base"
    if not base_dir.is_dir():
        base_dir = Path("/content/dkapp_p18_work/hy_mt3_1p8b_base")

    ckpt_dir = p19_dir / "ckpts_v2"
    run_stage_d1_v2(
        train_rows=all_train,
        train_mix_sha=train_mix_sha,
        base_dir=base_dir,
        ckpt_dir=ckpt_dir,
        seed=int(args.seed),
    )

    # Build ONLY the 6 non-blind evaluation suites (clean_pure uses glossary=[])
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

    d2_dir = p19_dir / "m3_d2_v2"
    d2_dir.mkdir(parents=True, exist_ok=True)
    run_payloads: Dict[str, Dict[str, Any]] = {}

    # Group candidates by ckpt_file so each checkpoint is loaded at most once
    by_ckpt: Dict[str, List[Tuple[str, float]]] = {}
    for tag, ckpt_fname, alpha_eff, _ in WISE_FT_CANDIDATES:
        ckpt_path = ckpt_dir / ckpt_fname
        ckpt_sha = m2.compute_sha256(ckpt_path)
        cache_path = d2_dir / f"preds_bf16_{tag}.json"
        if m2.verify_sha256_sidecar(cache_path, min_bytes=512):
            cached = json.loads(cache_path.read_text(encoding="utf-8"))
            if (
                str(cached.get("train_mix_sha256") or "") == train_mix_sha
                and str(cached.get("ckpt_sha256") or "") == ckpt_sha
                and float(cached.get("alpha_eff", -1.0)) == float(alpha_eff)
            ):
                run_payloads[tag] = cached
                print(f"[D2-v2 SKIP] Cached {cache_path.name}", flush=True)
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
        known_drift = False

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
                        skip_probe_if_known_drift=known_drift,
                    )
                    if not lp_ok:
                        known_drift = True
                    preds_by_suite[s_name] = preds
                    leftpad_gates[s_name] = lp_ok
                payload = {
                    "tag": tag,
                    "ckpt_file": ckpt_fname,
                    "ckpt_sha256": ckpt_sha,
                    "alpha_eff": float(alpha_eff),
                    "train_mix_sha256": train_mix_sha,
                    "leftpad_gates": leftpad_gates,
                    "preds_by_suite": preds_by_suite,
                }
                m2.atomic_write_json(d2_dir / f"preds_bf16_{tag}.json", payload, write_sha256=True)
                run_payloads[tag] = payload
                print(f"[D2-v2 EVAL] {tag} done (alpha_eff={alpha_eff})", flush=True)

        del model
        gc.collect()
        torch.cuda.empty_cache()

    # Also evaluate staged p8_Q8_0 on clean_pure for direct MetricX/COMET/Bootstrap comparison
    jni_bin = work_dir / "p18_jni_batch_eval_build" / "p18_jni_batch_eval"
    p8_gguf = _stage_p8_q8_0(work_dir, p8_dir)
    p8_payload = _eval_p8_q8_0_clean_pure(
        p8_gguf=p8_gguf,
        jni_bin=jni_bin,
        clean_pure_items=clean_pure,
        work_dir=work_dir,
        out_path=d2_dir / "preds_p8_Q8_0_clean_pure.json",
    )

    # Score all candidates + p8_Q8_0 in the SAME MetricX & COMET pass
    all_for_mx = dict(run_payloads)
    # Build dummy full-suite dict for p8_Q8_0? No, score clean_pure separately or via _score_metricx_all on clean_pure
    mx_scores = c3._score_metricx_all(eval_suites, run_payloads)
    mx_p8_cp = c3._score_metricx_all({"clean_pure": clean_pure}, {"p8_Q8_0": p8_payload})["p8_Q8_0"]["clean_pure"]

    comet_scores = c3._score_comet_all(eval_suites, run_payloads, work_dir)
    cm_p8_cp = c3._score_comet_all({"clean_pure": clean_pure}, {"p8_Q8_0": p8_payload}, work_dir).get("p8_Q8_0", {}).get("clean_pure", [])

    def _val_basic(s: str, h: str, tl: str) -> bool:
        return bool(str(h or "").strip()) and not m2.has_degenerate_repetition(h)

    summary_by_cand: Dict[str, Dict[str, Any]] = {tag: {} for tag in run_payloads}
    clean_pure_vs_p8_ci: Dict[str, Dict[str, Any]] = {}
    clean_pure_by_dir: Dict[str, Dict[str, Any]] = {}

    zh_idxs = [i for i, it in enumerate(clean_pure) if str(it.get("target_lang") or "中文") == "中文"]
    en_idxs = [i for i, it in enumerate(clean_pure) if str(it.get("target_lang") or "") == "English"]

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
            summary_by_cand[tag][s_name] = entry

            if s_name == "clean_pure":
                clean_pure_vs_p8_ci[tag] = p18c.paired_bootstrap_ci(
                    mx, mx_p8_cp, n_resamples=1000, seed=20261218, higher_is_better=False
                )
                clean_pure_by_dir[tag] = {
                    "da2zh_n": len(zh_idxs),
                    "da2zh_mx": round(float(np.mean([mx[i] for i in zh_idxs])), 4),
                    "da2zh_comet": round(float(np.mean([cm[i] for i in zh_idxs])), 4) if cm else None,
                    "da2en_n": len(en_idxs),
                    "da2en_mx": round(float(np.mean([mx[i] for i in en_idxs])), 4),
                    "da2en_comet": round(float(np.mean([cm[i] for i in en_idxs])), 4) if cm else None,
                }

    p8_q8_0_clean_pure = {
        "n": len(clean_pure),
        "metricx_mean": round(float(np.mean(mx_p8_cp)), 4),
        "comet_mean": round(float(np.mean(cm_p8_cp)), 4) if cm_p8_cp else None,
        "da2zh_mx": round(float(np.mean([mx_p8_cp[i] for i in zh_idxs])), 4),
        "da2en_mx": round(float(np.mean([mx_p8_cp[i] for i in en_idxs])), 4),
    }

    gate_res = evaluate_d2_v2_pregate(
        summary_by_cand=summary_by_cand,
        clean_pure_vs_p8_ci=clean_pure_vs_p8_ci,
    )
    winner_tag = gate_res["winner_tag"]
    winner_ckpt: Optional[str] = None
    winner_ckpt_sha: Optional[str] = None
    winner_alpha_eff: Optional[float] = None
    winner_preds_path: Optional[str] = None
    if winner_tag is not None:
        wp = run_payloads[winner_tag]
        winner_ckpt = str(ckpt_dir / wp["ckpt_file"])
        winner_ckpt_sha = str(wp["ckpt_sha256"])
        winner_alpha_eff = float(wp["alpha_eff"])
        winner_preds_path = str(d2_dir / f"preds_bf16_{winner_tag}.json")

    selection = {
        "train_mix_sha256": train_mix_sha,
        "blind_eval_set_accessed": False,
        "pre_gate_passed": gate_res["pre_gate_passed"],
        "winner_tag": winner_tag,
        "winner_ckpt": winner_ckpt,
        "winner_ckpt_sha256": winner_ckpt_sha,
        "winner_alpha_eff": winner_alpha_eff,
        "winner_preds_path": winner_preds_path,
        "p8_q8_0_clean_pure": p8_q8_0_clean_pure,
        "clean_pure_vs_p8_ci": clean_pure_vs_p8_ci,
        "clean_pure_by_dir": clean_pure_by_dir,
        "pre_gate_details": gate_res["pre_gate_details"],
        "leftpad_gates_all_true": all(all(run_payloads[t]["leftpad_gates"].values()) for t in run_payloads),
        "summary_by_candidate": summary_by_cand,
    }
    m2.atomic_write_json(d2_dir / "m3_d2_v2_checkpoint_selection.json", selection, write_sha256=True)

    md = [
        "# DKApp P19 M3.1 D2-v2 WiSE-FT 非盲测选优报告\n",
        f"- **`train_mix_sha256`**: `{train_mix_sha}`",
        f"- **`pre_gate_passed`**: `{gate_res['pre_gate_passed']}` | **`winner_tag`**: `{winner_tag}` (`alpha_eff={winner_alpha_eff}`)",
        f"- **`p8_Q8_0 clean_pure`**: MX=`{p8_q8_0_clean_pure['metricx_mean']}` (DA->ZH=`{p8_q8_0_clean_pure['da2zh_mx']}`, DA->EN=`{p8_q8_0_clean_pure['da2en_mx']}`)\n",
        "## 各候选 WiSE-FT 指标摘要",
        "| Tag | clean_pure MX (CI95_hi vs P8) | val_ml MX (eos) | glossary (S/L) | floor_acc | zh2da MX | Pre-Gate |",
        "|---|---:|---:|---|---:|---:|---|",
    ]
    for tag, _, _, _ in WISE_FT_CANDIDATES:
        se = summary_by_cand[tag]
        ci_hi = clean_pure_vs_p8_ci[tag]["ci95_hi"]
        pg = gate_res["pre_gate_details"].get(tag, {}).get("passed", "REF")
        md.append(
            f"| `{tag}` | {se['clean_pure']['metricx_mean']} ({ci_hi:+.4f}) | "
            f"{se['p19_internal_val_multiline']['metricx_mean']} ({se['p19_internal_val_multiline']['multiline_early_eos_count']}) | "
            f"{se['p19_glossary_eval_100']['strict_acc']}/{se['p19_glossary_eval_100']['lenient_acc']} | "
            f"{se['p19_floor_probe']['floor_acc']} | "
            f"{se['p19_eval_zh2da_flores']['metricx_mean']} | `{pg}` |"
        )
    m2.atomic_write_bytes(
        d2_dir / "m3_d2_v2_checkpoint_selection.md",
        ("\n".join(md) + "\n").encode("utf-8"),
        write_sha256=True,
    )

    if not gate_res["pre_gate_passed"]:
        print("[D2-v2 FAIL] Pre-gate failed on all 6 WiSE-FT candidates! Exiting with code 42.", flush=True)
        return selection, EXIT_PREGATE_FAILED
    print(f"[D2-v2 PASS] Winner={winner_tag} alpha_eff={winner_alpha_eff} ckpt={winner_ckpt}", flush=True)
    return selection, 0


def main(argv: Optional[Sequence[str]] = None) -> int:
    ap = argparse.ArgumentParser(description="P19 M3.1 Stage D1-v2 & D2-v2: Cooled 2-Epoch LoRA & WiSE-FT Selection")
    ap.add_argument("--repo-root", default="/content/DKApp")
    ap.add_argument("--p19-dir", default="/content/drive/MyDrive/dkapp_p19_surgical")
    ap.add_argument("--p18-dir", default="/content/drive/MyDrive/dkapp_p18_surgical")
    ap.add_argument("--p82-dir", default="/content/drive/MyDrive/dkapp_p8_2_surgical")
    ap.add_argument("--p8-dir", default="/content/drive/MyDrive/dkapp_p8_hymt3_denmark")
    ap.add_argument("--work-dir", default="/content/p19_work")
    ap.add_argument("--seed", type=int, default=42)
    args = ap.parse_args(argv)
    _, rc = run_stage_d1_d2_v2(args)
    return rc


if __name__ == "__main__":
    raise SystemExit(main())
