#!/usr/bin/env python3
"""
DKApp P19 Milestone 2 — Stage C3: 2×2 Dual-Seed Small Ablation (`seed=42, 2026`, `4,000 rows × 1 epoch`).
  - Treatment (`treat_s42`, `treat_s2026`): Full P19 multiline + `token_normalized_weighted_ce_loss` (`sample_weight=1.75`).
  - Control (`ctrl_s42`, `ctrl_s2026`): Single-line-only distribution, uniform `sample_weight=1.0`.
  - Five-end BOS `120000` aligned + 32-sample left-pad consistency gate.
  - Evaluates ONLY allowed suites (`p19_internal_val_multiline`, `p16_wild_dev_17`, `p19_glossary_eval_100`,
    `p19_floor_probe`, `clean_pure`, `p19_eval_zh2da_flores`).
  - ABSOLUTE SEAL: NEVER reads or scores `p16_wild_real_150`.
"""

from __future__ import annotations

import argparse
import gc
import json
import math
import os
import random
import re
import sqlite3
import subprocess
import sys
import time
from collections import Counter
from pathlib import Path
from typing import Any, Dict, List, Mapping, Optional, Sequence, Tuple

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F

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

TARGET_LINEAR_NAMES = {"q_proj", "k_proj", "v_proj", "o_proj", "gate_proj", "up_proj", "down_proj"}
METRICX_MODEL_ID = "google/metricx-24-hybrid-xxl-v2p6-bfloat16"
METRICX_TOKENIZER_ID = "google/mt5-xl"
METRICX_SENTINEL_ID = 250089


class NativeLoRALinear(nn.Module):
    def __init__(self, base: nn.Linear, r: int = 64, alpha: float = 128.0, dropout: float = 0.05) -> None:
        super().__init__()
        self.base = base
        self.base.weight.requires_grad_(False)
        if self.base.bias is not None:
            self.base.bias.requires_grad_(False)
        self.r = r
        self.scale = float(alpha) / float(r)
        self.drop = nn.Dropout(dropout)
        dev = base.weight.device
        self.lora_A = nn.Parameter(torch.empty((r, base.in_features), device=dev, dtype=torch.float32))
        self.lora_B = nn.Parameter(torch.zeros((base.out_features, r), device=dev, dtype=torch.float32))
        nn.init.kaiming_uniform_(self.lora_A, a=math.sqrt(5))

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        out = self.base(x)
        if self.scale == 0.0:
            return out
        dx = self.drop(x)
        lora_out = F.linear(F.linear(dx, self.lora_A.to(dx.dtype)), self.lora_B.to(dx.dtype))
        return out + lora_out * self.scale


def _inject_lora(model: nn.Module, r: int = 64, alpha: float = 128.0, dropout: float = 0.05) -> List[nn.Parameter]:
    for p in model.parameters():
        p.requires_grad_(False)
    params: List[nn.Parameter] = []
    for _, module in model.named_modules():
        for cname, child in list(module.named_children()):
            if cname in TARGET_LINEAR_NAMES and isinstance(child, nn.Linear):
                w = NativeLoRALinear(child, r=r, alpha=alpha, dropout=dropout)
                setattr(module, cname, w)
                params.extend([w.lora_A, w.lora_B])
    return params


def _sample_4000_ablation_rows(
    all_rows: Sequence[Mapping[str, Any]],
    *,
    is_treatment: bool,
    seed: int,
    budget: int = 4000,
) -> List[Dict[str, Any]]:
    rng = random.Random(seed)
    if is_treatment:
        by_mod: Dict[str, List[Dict[str, Any]]] = {}
        for r in all_rows:
            by_mod.setdefault(str(r["module"]), []).append(dict(r))
        total_n = len(all_rows)
        out: List[Dict[str, Any]] = []
        for m_name, m_list in sorted(by_mod.items()):
            rng.shuffle(m_list)
            k = max(1, int(round(budget * (len(m_list) / float(total_n)))))
            out.extend(m_list[:k])
        rng.shuffle(out)
        return out[:budget]
    else:
        single_rows = [dict(r, sample_weight=1.0) for r in all_rows if not r.get("is_multiline")]
        rng.shuffle(single_rows)
        if len(single_rows) < budget:
            raise RuntimeError(f"Not enough single-line rows ({len(single_rows)}) for Control {budget}")
        return single_rows[:budget]


@torch.no_grad()
def _generate_bf16_with_leftpad_gate(
    model: nn.Module,
    tokenizer: Any,
    prompts: Sequence[str],
    *,
    batch_size: int = 16,
    max_new_tokens: int = 384,
    use_llamacpp_penalty: bool = True,
    skip_probe_if_known_drift: bool = False,
    force_bs1: bool = False,
) -> Tuple[List[str], bool]:
    from transformers import LogitsProcessorList

    device = next(model.parameters()).device
    seqs = [[HY_BOS_ID, HY_USER_ID] + tokenizer.encode(p, add_special_tokens=False) + [HY_ASSISTANT_ID] for p in prompts]
    stop_set = {HY_EOS_ID, HY_PAD_ID, HY_BOS_ID}

    def _run_batch(idxs: Sequence[int]) -> List[str]:
        b_seqs = [seqs[i] for i in idxs]
        max_l = max(len(s) for s in b_seqs)
        in_ids = torch.full((len(b_seqs), max_l), HY_PAD_ID, dtype=torch.long, device=device)
        attn_m = torch.zeros((len(b_seqs), max_l), dtype=torch.long, device=device)
        for ri, s in enumerate(b_seqs):
            pad_l = max_l - len(s)
            in_ids[ri, pad_l:] = torch.tensor(s, dtype=torch.long, device=device)
            attn_m[ri, pad_l:] = 1
        gen_kwargs: Dict[str, Any] = {
            "input_ids": in_ids,
            "attention_mask": attn_m,
            "max_new_tokens": max_new_tokens,
            "do_sample": False,
            "pad_token_id": HY_PAD_ID,
            "eos_token_id": [HY_EOS_ID],
        }
        if use_llamacpp_penalty:
            gen_kwargs["repetition_penalty"] = 1.0
            gen_kwargs["logits_processor"] = LogitsProcessorList(
                [mtf.LlamaCppRepeatPenaltyProcessor(prompt_len=max_l, last_n=64, penalty=1.05)]
            )
        else:
            gen_kwargs["repetition_penalty"] = 1.05
        with torch.amp.autocast("cuda", dtype=torch.bfloat16):
            gen = model.generate(**gen_kwargs)
        gen_cpu = gen[:, max_l:].cpu().tolist()
        res: List[str] = []
        for ri in range(len(b_seqs)):
            toks: List[int] = []
            for tid in gen_cpu[ri]:
                if tid in stop_set:
                    break
                toks.append(tid)
            txt = tokenizer.decode(toks, skip_special_tokens=True, clean_up_tokenization_spaces=False).strip()
            for sp in ("<｜hy_place▁holder▁no▁2｜>", "<｜hy_Assistant｜>", "<｜hy_End｜>"):
                txt = txt.replace(sp, "")
            res.append(txt.strip())
        return res

    if force_bs1:
        outs = [_run_batch([i])[0] for i in range(len(seqs))]
        return outs, True

    if skip_probe_if_known_drift:
        leftpad_ok = False
        bs1_probe: List[str] = []
        probe_n = 0
    else:
        # 32-sample left-pad consistency gate
        probe_n = min(32, len(seqs))
        bs1_probe = [_run_batch([i])[0] for i in range(probe_n)]
        bsn_probe = []
        for b0 in range(0, probe_n, batch_size):
            bsn_probe.extend(_run_batch(list(range(b0, min(probe_n, b0 + batch_size)))))
        leftpad_ok = (bs1_probe == bsn_probe)
        if not leftpad_ok:
            print("[C3 GATE WARN] Left-pad drift detected on 32-sample gate; falling back to exact-len/bs=1!", flush=True)

    outs = [""] * len(seqs)
    if leftpad_ok:
        order = sorted(range(len(seqs)), key=lambda i: len(seqs[i]))
        for b0 in range(0, len(order), batch_size):
            b_idx = order[b0 : b0 + batch_size]
            b_out = _run_batch(b_idx)
            for oi, txt in zip(b_idx, b_out):
                outs[oi] = txt
    else:
        for i in range(probe_n):
            outs[i] = bs1_probe[i]
        rem = [i for i in range(probe_n, len(seqs))]
        by_len: Dict[int, List[int]] = {}
        for i in rem:
            by_len.setdefault(len(seqs[i]), []).append(i)
        eq_len_verified: Optional[bool] = None
        for _, grp in by_len.items():
            if len(grp) == 1 or eq_len_verified is False:
                for i in grp:
                    outs[i] = _run_batch([i])[0]
            else:
                for b0 in range(0, len(grp), batch_size):
                    b_idx = grp[b0 : b0 + batch_size]
                    b_out = _run_batch(b_idx)
                    if eq_len_verified is None and len(b_idx) >= 2:
                        bs1_vals = [_run_batch([i])[0] for i in b_idx]
                        eq_len_verified = (b_out == bs1_vals)
                        if not eq_len_verified:
                            print("[C3 GATE WARN] Equal-len batching drifted vs bs=1; using strict bs=1!", flush=True)
                            b_out = bs1_vals
                    for oi, txt in zip(b_idx, b_out):
                        outs[oi] = txt
    return outs, leftpad_ok


def _train_and_eval_one_run(
    *,
    tag: str,
    train_rows: Sequence[Mapping[str, Any]],
    seed: int,
    base_model_dir: Path,
    eval_suites: Mapping[str, Sequence[Mapping[str, Any]]],
    out_path: Path,
    train_mix_sha256: str = "",
    kl_beta: float = 0.0,
    force_bs1: bool = False,
) -> Dict[str, Any]:
    if m2.verify_sha256_sidecar(out_path, min_bytes=512):
        cached = json.loads(out_path.read_text(encoding="utf-8"))
        if float(cached.get("kl_beta", 0.0)) == float(kl_beta) and str(cached.get("train_mix_sha256") or "") == str(train_mix_sha256):
            print(f"[C3 SKIP] Verified run output exists: {out_path.name}", flush=True)
            return cached

    from transformers import AutoModelForCausalLM, AutoTokenizer

    random.seed(seed)
    np.random.seed(seed)
    torch.manual_seed(seed)
    torch.cuda.manual_seed_all(seed)

    tokenizer = AutoTokenizer.from_pretrained(str(base_model_dir))
    try:
        model = AutoModelForCausalLM.from_pretrained(str(base_model_dir), dtype=torch.bfloat16, device_map="cuda")
    except TypeError:
        model = AutoModelForCausalLM.from_pretrained(str(base_model_dir), torch_dtype=torch.bfloat16, device_map="cuda")

    encoded: List[Tuple[List[int], List[int], float, bool]] = []
    for r in train_rows:
        p_ids = [HY_BOS_ID, HY_USER_ID] + tokenizer.encode(r["prompt"], add_special_tokens=False) + [HY_ASSISTANT_ID]
        t_ids = tokenizer.encode(r["target"], add_special_tokens=False) + [HY_EOS_ID]
        if len(p_ids) + len(t_ids) <= 1024 and len(t_ids) >= 2:
            use_kl = (kl_beta > 0.0) and m2.should_apply_kl_anchor(r)
            encoded.append((p_ids + t_ids, ([-100] * len(p_ids)) + t_ids, float(r.get("sample_weight", 1.0)), use_kl))

    lora_params = _inject_lora(model, r=64, alpha=128.0)
    lora_mods = [mod for _, mod in model.named_modules() if isinstance(mod, NativeLoRALinear)]
    orig_scales = [mod.scale for mod in lora_mods]
    opt = torch.optim.AdamW(lora_params, lr=6.0e-5, weight_decay=0.02, betas=(0.9, 0.95))

    micro_bs = 8
    grad_accum = 4  # effective batch = 32
    rng_ep = random.Random(seed + 100)
    jittered = sorted(encoded, key=lambda x: len(x[0]) + rng_ep.randint(-8, 8))
    micro_batches = [jittered[i : i + micro_bs] for i in range(0, len(jittered), micro_bs)]
    rng_ep.shuffle(micro_batches)

    total_steps = max(1, math.ceil(len(micro_batches) / grad_accum))
    warmup_steps = max(5, int(total_steps * 0.10))
    sched = torch.optim.lr_scheduler.LambdaLR(
        opt,
        lambda st: (float(st + 1) / float(warmup_steps)) if st < warmup_steps else (0.1 + 0.9 * 0.5 * (1.0 + math.cos(math.pi * min(1.0, (st - warmup_steps) / float(max(1, total_steps - warmup_steps)))))),
    )

    device = next(model.parameters()).device
    backbone = model.model
    lm_head = model.lm_head
    model.train()
    opt.zero_grad(set_to_none=True)
    losses: List[float] = []
    kl_losses: List[float] = []
    accum_loss = 0.0
    accum_kl = 0.0
    t0 = time.time()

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
            raw_loss, _, kl_s = m2.token_normalized_ce_plus_kl_loss(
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
        accum_kl += kl_s / float(win_size)

        if (m_idx + 1) % grad_accum == 0 or (m_idx + 1) == len(micro_batches):
            torch.nn.utils.clip_grad_norm_(lora_params, 1.0)
            opt.step()
            sched.step()
            opt.zero_grad(set_to_none=True)
            losses.append(round(accum_loss, 4))
            kl_losses.append(round(accum_kl, 4))
            accum_loss = 0.0
            accum_kl = 0.0

    train_sec = round(time.time() - t0, 1)
    model.eval()

    preds_by_suite: Dict[str, List[str]] = {}
    leftpad_gates: Dict[str, bool] = {}
    known_drift = False
    for s_name, s_items in eval_suites.items():
        prompts = [str(it["prompt"]) for it in s_items]
        preds, lp_ok = _generate_bf16_with_leftpad_gate(
            model,
            tokenizer,
            prompts,
            batch_size=16,
            max_new_tokens=384,
            use_llamacpp_penalty=True,
            skip_probe_if_known_drift=known_drift,
            force_bs1=force_bs1,
        )
        if not lp_ok:
            known_drift = True
        preds_by_suite[s_name] = preds
        leftpad_gates[s_name] = lp_ok
        print(f"[C3 EVAL {tag}] {s_name}: n={len(preds)} leftpad_ok={lp_ok} force_bs1={force_bs1}", flush=True)

    payload = {
        "tag": tag,
        "seed": seed,
        "kl_beta": float(kl_beta),
        "kl_anchored_rows": sum(1 for x in encoded if x[3]),
        "force_bs1": bool(force_bs1),
        "train_mix_sha256": train_mix_sha256,
        "n_train": len(encoded),
        "multiline_train": sum(1 for r in train_rows if r.get("is_multiline")),
        "train_sec": train_sec,
        "loss_first5": losses[:5],
        "loss_last5": losses[-5:],
        "kl_loss_last5": kl_losses[-5:],
        "leftpad_gates": leftpad_gates,
        "preds_by_suite": preds_by_suite,
    }
    m2.atomic_write_json(out_path, payload, write_sha256=True)

    del model, opt, sched, lora_params
    gc.collect()
    torch.cuda.empty_cache()
    return payload


@torch.no_grad()
def _score_metricx_all(
    eval_suites: Mapping[str, Sequence[Mapping[str, Any]]],
    run_payloads: Mapping[str, Mapping[str, Any]],
    *,
    force_qe: bool = False,
) -> Dict[str, Dict[str, List[float]]]:
    import sentencepiece as spm
    from huggingface_hub import hf_hub_download
    from safetensors import safe_open
    from transformers import MT5Config, MT5ForConditionalGeneration

    print("[C3 METRICX] Loading untied MetricX-24 XXL...", flush=True)
    sp_path = hf_hub_download(repo_id=METRICX_TOKENIZER_ID, filename="spiece.model")
    sp = spm.SentencePieceProcessor(model_file=sp_path)

    class _UntiedMT5ForRegression(MT5ForConditionalGeneration):
        _tied_weights_keys = []

        def tie_weights(self, *args: Any, **kwargs: Any) -> None:
            if hasattr(self, "encoder") and hasattr(self, "shared"):
                self.encoder.embed_tokens.weight = self.shared.weight
            if hasattr(self, "decoder") and hasattr(self, "shared"):
                self.decoder.embed_tokens.weight = self.shared.weight

    cfg = MT5Config.from_pretrained(METRICX_MODEL_ID)
    cfg.tie_word_embeddings = False
    try:
        model = _UntiedMT5ForRegression.from_pretrained(
            METRICX_MODEL_ID, config=cfg, dtype=torch.bfloat16, device_map="auto", attn_implementation="eager"
        )
    except TypeError:
        model = _UntiedMT5ForRegression.from_pretrained(
            METRICX_MODEL_ID, config=cfg, torch_dtype=torch.bfloat16, device_map="auto"
        )

    lm_w = model.lm_head.weight
    sh_w = model.shared.weight
    if lm_w.data_ptr() == sh_w.data_ptr() or torch.equal(lm_w[METRICX_SENTINEL_ID].cpu(), sh_w[METRICX_SENTINEL_ID].cpu()):
        print("[C3 METRICX] Recovering independent lm_head.weight from safetensors...", flush=True)
        from huggingface_hub import snapshot_download
        snap_dir = Path(snapshot_download(repo_id=METRICX_MODEL_ID, allow_patterns=["*.safetensors", "*.json"]))
        idx_json = snap_dir / "model.safetensors.index.json"
        if idx_json.is_file():
            wmap = json.loads(idx_json.read_text(encoding="utf-8")).get("weight_map", {})
            shard_file = snap_dir / wmap["lm_head.weight"]
        else:
            shard_file = snap_dir / "model.safetensors"
        with safe_open(str(shard_file), framework="pt", device="cpu") as sf:
            raw_lm = sf.get_tensor("lm_head.weight").to(dtype=torch.bfloat16).clone()
        dev = lm_w.device
        new_head = nn.Linear(cfg.d_model, cfg.vocab_size, bias=False, device=dev, dtype=torch.bfloat16)
        new_head.weight.copy_(raw_lm.to(dev))
        model.lm_head = new_head
    model.eval()
    dev = model.shared.weight.device

    def _score_prompts(prompts: Sequence[str]) -> List[float]:
        s_vals: List[float] = []
        for b0 in range(0, len(prompts), 32):
            chunk = prompts[b0 : b0 + 32]
            seqs = [list(sp.encode(p, out_type=int))[:1536] for p in chunk]
            seqs = [s[:-1] if (len(s) > 1 and s[-1] == 1) else (s or [0]) for s in seqs]
            max_l = max(len(s) for s in seqs)
            padded = [s + [0] * (max_l - len(s)) for s in seqs]
            masks = [[1] * len(s) + [0] * (max_l - len(s)) for s in seqs]
            enc_ids = torch.tensor(padded, dtype=torch.long, device=dev)
            att_m = torch.tensor(masks, dtype=torch.long, device=dev)
            dec_in = torch.zeros((len(chunk), 1), dtype=torch.long, device=dev)
            out = model(input_ids=enc_ids, attention_mask=att_m, decoder_input_ids=dec_in, use_cache=False)
            vals = out.logits[:, 0, METRICX_SENTINEL_ID].float().clamp(0.0, 25.0).cpu().tolist()
            s_vals.extend(round(float(v), 4) for v in vals)
        return s_vals

    cal = _score_prompts([
        "source: Vi ses klokken halv fire i morgen. candidate: 我们明天三点半见。",
        "source: Vi ses klokken halv fire i morgen. candidate: banana toaster purple 99999",
    ])
    print(f"[C3 METRICX CALIB] good={cal[0]:.4f} bad={cal[1]:.4f}", flush=True)
    if not (cal[0] < 5.0 and cal[1] > 5.0 and cal[0] < cal[1]):
        raise RuntimeError(f"MetricX-24 calibration failed: good={cal[0]:.4f}, bad={cal[1]:.4f}")

    scores: Dict[str, Dict[str, List[float]]] = {tag: {} for tag in run_payloads}
    for s_name, s_items in eval_suites.items():
        for tag, payload in run_payloads.items():
            hyps = payload["preds_by_suite"][s_name]
            prompts = []
            for it, h in zip(s_items, hyps):
                src_s = str(it.get("clean_src") or it.get("noisy_src") or it.get("src") or "").strip()
                ref_s = "" if force_qe else str(it.get("gold_translation") or it.get("ref") or it.get("target") or "").strip()
                if ref_s:
                    prompts.append(f"source: {src_s} candidate: {str(h).strip()} reference: {ref_s}")
                else:
                    prompts.append(f"source: {src_s} candidate: {str(h).strip()}")
            scores[tag][s_name] = _score_prompts(prompts)

    del model
    gc.collect()
    torch.cuda.empty_cache()
    return scores


def _score_comet_all(
    eval_suites: Mapping[str, Sequence[Mapping[str, Any]]],
    run_payloads: Mapping[str, Mapping[str, Any]],
    work_dir: Path,
) -> Dict[str, Dict[str, List[float]]]:
    comet_py = "/content/comet_venv/bin/python"
    if not Path(comet_py).is_file():
        return {}
    in_items: List[Dict[str, Any]] = []
    keys: List[Tuple[str, str, int]] = []
    for s_name, s_items in eval_suites.items():
        for tag, payload in run_payloads.items():
            for idx, (it, h) in enumerate(zip(s_items, payload["preds_by_suite"][s_name])):
                in_items.append({
                    "src": str(it.get("clean_src") or it.get("noisy_src") or it.get("src") or "").strip(),
                    "mt": str(h),
                    "ref": str(it.get("gold_translation") or it.get("ref") or it.get("target") or "").strip(),
                })
                keys.append((tag, s_name, idx))
    in_p = work_dir / "c3_comet_in.json"
    out_p = work_dir / "c3_comet_out.json"
    in_p.write_text(json.dumps(in_items, ensure_ascii=False), encoding="utf-8")
    code = (
        "import json; from comet import download_model, load_from_checkpoint; "
        f"m = load_from_checkpoint(download_model('{p18c.COMET_MODEL_ID}')); "
        f"data = json.load(open('{in_p}')); "
        "res = m.predict(data, batch_size=64, gpus=1, progress_bar=False); "
        f"json.dump([round(float(x), 4) for x in res['scores']], open('{out_p}', 'w'))"
    )
    subprocess.run([comet_py, "-c", code], check=True)
    flat = json.loads(out_p.read_text(encoding="utf-8"))
    scores: Dict[str, Dict[str, List[float]]] = {tag: {s: [] for s in eval_suites} for tag in run_payloads}
    for (tag, s_name, _), val in zip(keys, flat):
        scores[tag][s_name].append(float(val))
    return scores


def run_stage_c3(args: argparse.Namespace) -> Dict[str, Any]:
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

    # Build ONLY the 6 allowed evaluation suites (NEVER p16_wild_real_150)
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
        "p19_internal_val_multiline": val_ml,
        "p16_wild_dev_17": dev17,
        "p19_glossary_eval_100": gl_100,
        "p19_floor_probe": floor_20,
        "clean_pure": clean_pure,
        "p19_eval_zh2da_flores": zh2da_40,
    }

    ab_dir = p19_dir / "ablation_2x2"
    ab_dir.mkdir(parents=True, exist_ok=True)
    mode = str(getattr(args, "mode", "full") or "full")
    if mode == "p19_3_kl_ablation":
        nc_40 = m2.load_jsonl_safe(repo_root / "p19_eval_sets" / "p19_num_clock_probe.jsonl")
        nc_40_e2e = [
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
        p19_3_suites: Dict[str, List[Dict[str, Any]]] = {
            "clean_pure": clean_pure,
            "p19_num_clock_probe": nc_40,
            "p19_num_clock_probe_e2e": nc_40_e2e,
            "p19_floor_probe": floor_20,
            "p19_internal_val_multiline": val_ml,
            "p19_glossary_eval_100": gl_100,
            "p19_eval_zh2da_flores": zh2da_40,
        }
        ab3_dir = p19_dir / "ablation_p19_3"
        ab3_dir.mkdir(parents=True, exist_ok=True)
        arm_specs = (
            ("arm_a_ce_s42", 42, 0.0),
            ("arm_a_ce_s2026", 2026, 0.0),
            ("arm_b_kl04_s42", 42, 0.4),
            ("arm_b_kl04_s2026", 2026, 0.4),
        )
        ab3_payloads: Dict[str, Dict[str, Any]] = {}
        for tag, seed, kl_b in arm_specs:
            sub_rows = _sample_4000_ablation_rows(all_train, is_treatment=True, seed=seed, budget=4000)
            ab3_payloads[tag] = _train_and_eval_one_run(
                tag=tag,
                train_rows=sub_rows,
                seed=seed,
                base_model_dir=base_dir,
                eval_suites=p19_3_suites,
                out_path=ab3_dir / f"preds_{tag}.json",
                train_mix_sha256=train_mix_sha,
                kl_beta=kl_b,
                force_bs1=True,
            )

        mx_ref = _score_metricx_all(p19_3_suites, ab3_payloads, force_qe=False)
        mx_qe_cp = _score_metricx_all({"clean_pure": clean_pure}, ab3_payloads, force_qe=True)
        cm_3 = _score_comet_all(p19_3_suites, ab3_payloads, work_dir)

        zh_idxs = [i for i, it in enumerate(clean_pure) if str(it.get("target_lang") or "中文") in ("中文", "Chinese")]
        fleurs_zh_idxs = [i for i in zh_idxs if i < 50]
        wikt_zh_idxs = [i for i in zh_idxs if i >= 100]
        wikt_zh_excl108_idxs = [i for i in wikt_zh_idxs if i != 108]
        en_idxs = [i for i, it in enumerate(clean_pure) if str(it.get("target_lang") or "") in ("英语", "English")]

        def _val_b3(s: str, h: str, tl: str) -> bool:
            return bool(str(h or "").strip()) and not m2.has_degenerate_repetition(h)

        sum3: Dict[str, Dict[str, Any]] = {tag: {} for tag in ab3_payloads}
        for s_name, s_items in p19_3_suites.items():
            for tag in ab3_payloads:
                hyps = ab3_payloads[tag]["preds_by_suite"][s_name]
                mx = mx_ref[tag][s_name]
                cm = cm_3.get(tag, {}).get(s_name, [])
                rule_ok = sum(
                    1 for it, h in zip(s_items, hyps)
                    if p18c.p19_rule_pass(_val_b3, str(it.get("noisy_src") or it.get("clean_src") or it.get("src") or ""), h, str(it.get("target_lang") or "中文"))
                )
                ent: Dict[str, Any] = {
                    "n": len(s_items),
                    "metricx_mean": round(float(np.mean(mx)), 4),
                    "comet_mean": round(float(np.mean(cm)), 4) if cm else None,
                    "p19_rule_pass_rate": round(rule_ok / float(len(s_items)), 4),
                }
                if s_name == "clean_pure":
                    qe = mx_qe_cp[tag]["clean_pure"]
                    ent["qe_metricx_mean"] = round(float(np.mean(qe)), 4)
                    ent["da2zh_mx"] = round(float(np.mean([mx[i] for i in zh_idxs])), 4)
                    ent["da2zh_fleurs50_mx"] = round(float(np.mean([mx[i] for i in fleurs_zh_idxs])), 4)
                    ent["da2zh_wikt9_mx"] = round(float(np.mean([mx[i] for i in wikt_zh_idxs])), 4)
                    ent["da2zh_wikt8_excl108_mx"] = round(float(np.mean([mx[i] for i in wikt_zh_excl108_idxs])), 4)
                    ent["da2en_mx"] = round(float(np.mean([mx[i] for i in en_idxs])), 4)
                    ent["da2en_qe_mx"] = round(float(np.mean([qe[i] for i in en_idxs])), 4)
                    if cm:
                        ent["da2zh_comet"] = round(float(np.mean([cm[i] for i in zh_idxs])), 4)
                        ent["da2zh_fleurs50_comet"] = round(float(np.mean([cm[i] for i in fleurs_zh_idxs])), 4)
                        ent["da2en_comet"] = round(float(np.mean([cm[i] for i in en_idxs])), 4)
                if s_name in ("p19_num_clock_probe", "p19_num_clock_probe_e2e"):
                    ent["num_clock_acc"] = p19c.score_num_clock_probe(s_items, hyps)["accuracy"]
                if s_name == "p19_floor_probe":
                    ent["floor_acc"] = p19c.score_floor_probe(s_items, hyps)["accuracy"]
                if s_name == "p19_glossary_eval_100":
                    gl_r = mtf.score_glossary_track(s_items, hyps, gate_threshold=0.95)
                    ent["strict_acc"] = gl_r["strict_rate"]
                    ent["lenient_acc"] = gl_r["lenient_rate"]
                if s_name == "p19_internal_val_multiline":
                    eos = sum(
                        1 for it, h in zip(s_items, hyps)
                        if "\n" in str(it.get("noisy_src") or it.get("clean_src") or it.get("src") or "")
                        and any(r.startswith("multiline_") for r in p18c.evaluate_p19_rule_detail(_val_b3, str(it.get("noisy_src") or it.get("clean_src") or it.get("src") or ""), h, str(it.get("target_lang") or "中文"))["reasons"])
                    )
                    ent["multiline_early_eos_count"] = eos
                sum3[tag][s_name] = ent

        # Pooled Arm B (KL=0.4) vs Arm A (KL=0.0) across 2 seeds
        pooled_comp: Dict[str, Any] = {}
        for s_name in p19_3_suites:
            a_mx = mx_ref["arm_a_ce_s42"][s_name] + mx_ref["arm_a_ce_s2026"][s_name]
            b_mx = mx_ref["arm_b_kl04_s42"][s_name] + mx_ref["arm_b_kl04_s2026"][s_name]
            pooled_comp[s_name] = {
                "arm_b_minus_arm_a_mx": p18c.paired_bootstrap_ci(b_mx, a_mx, higher_is_better=False),
            }
            if cm_3:
                a_cm = cm_3["arm_a_ce_s42"][s_name] + cm_3["arm_a_ce_s2026"][s_name]
                b_cm = cm_3["arm_b_kl04_s42"][s_name] + cm_3["arm_b_kl04_s2026"][s_name]
                if a_cm and b_cm:
                    pooled_comp[s_name]["arm_b_minus_arm_a_comet"] = p18c.paired_bootstrap_ci(b_cm, a_cm, higher_is_better=True)

        arm_a_en = (sum3["arm_a_ce_s42"]["clean_pure"]["da2en_mx"] + sum3["arm_a_ce_s2026"]["clean_pure"]["da2en_mx"]) / 2.0
        arm_b_en = (sum3["arm_b_kl04_s42"]["clean_pure"]["da2en_mx"] + sum3["arm_b_kl04_s2026"]["clean_pure"]["da2en_mx"]) / 2.0
        arm_a_zh2da = (sum3["arm_a_ce_s42"]["p19_eval_zh2da_flores"]["metricx_mean"] + sum3["arm_a_ce_s2026"]["p19_eval_zh2da_flores"]["metricx_mean"]) / 2.0
        arm_b_zh2da = (sum3["arm_b_kl04_s42"]["p19_eval_zh2da_flores"]["metricx_mean"] + sum3["arm_b_kl04_s2026"]["p19_eval_zh2da_flores"]["metricx_mean"]) / 2.0
        arm_a_fl = (sum3["arm_a_ce_s42"]["clean_pure"]["da2zh_fleurs50_mx"] + sum3["arm_a_ce_s2026"]["clean_pure"]["da2zh_fleurs50_mx"]) / 2.0
        arm_b_fl = (sum3["arm_b_kl04_s42"]["clean_pure"]["da2zh_fleurs50_mx"] + sum3["arm_b_kl04_s2026"]["clean_pure"]["da2zh_fleurs50_mx"]) / 2.0
        arm_b_ml_eos = sum3["arm_b_kl04_s42"]["p19_internal_val_multiline"]["multiline_early_eos_count"] + sum3["arm_b_kl04_s2026"]["p19_internal_val_multiline"]["multiline_early_eos_count"]
        arm_b_wins = (arm_b_en <= arm_a_en + 0.005) and (arm_b_zh2da <= arm_a_zh2da + 0.02) and (arm_b_fl <= arm_a_fl + 0.02) and (arm_b_ml_eos == 0)
        recommended_kl_beta = 0.4 if arm_b_wins else 0.0

        rep3 = {
            "mode": mode,
            "train_mix_sha256": train_mix_sha,
            "p16_wild_real_150_accessed": False,
            "force_bs1": True,
            "recommended_kl_beta": recommended_kl_beta,
            "arm_comparison_means": {
                "arm_a_da2en_mx": round(arm_a_en, 4),
                "arm_b_da2en_mx": round(arm_b_en, 4),
                "arm_a_zh2da_mx": round(arm_a_zh2da, 4),
                "arm_b_zh2da_mx": round(arm_b_zh2da, 4),
                "arm_a_fleurs50_mx": round(arm_a_fl, 4),
                "arm_b_fleurs50_mx": round(arm_b_fl, 4),
                "arm_b_val_ml_eos_sum": arm_b_ml_eos,
            },
            "summary_by_run_and_suite": sum3,
            "pooled_arm_b_vs_arm_a": pooled_comp,
        }
        m2.atomic_write_json(ab3_dir / "p19_3_ablation_2seed_kl_report.json", rep3, write_sha256=True)
        md3 = [
            "# DKApp P19.3 双种子方向非对称 KL 消融报告 (`seed=42, 2026`, `strict_bs1`)\n",
            f"- **`p16_wild_real_150_accessed`**: `false`",
            f"- **`train_mix_sha256`**: `{train_mix_sha}`",
            f"- **`recommended_kl_beta`**: `{recommended_kl_beta}` (Arm A `da2en={arm_a_en:.4f}, zh2da={arm_a_zh2da:.4f}, fl50={arm_a_fl:.4f}` vs Arm B `da2en={arm_b_en:.4f}, zh2da={arm_b_zh2da:.4f}, fl50={arm_b_fl:.4f}`)\n",
            "| 套件 | Arm A (CE) s42/s2026 MX | Arm B (KL=0.4) s42/s2026 MX | ΔMX (B-A CI95) | 专项 (A vs B) |",
            "|---|---:|---:|---|---|",
        ]
        for s_name in p19_3_suites:
            a1, a2 = sum3["arm_a_ce_s42"][s_name], sum3["arm_a_ce_s2026"][s_name]
            b1, b2 = sum3["arm_b_kl04_s42"][s_name], sum3["arm_b_kl04_s2026"][s_name]
            ci = pooled_comp[s_name]["arm_b_minus_arm_a_mx"]
            ex = f"rule={a1['p19_rule_pass_rate']}/{a2['p19_rule_pass_rate']} vs {b1['p19_rule_pass_rate']}/{b2['p19_rule_pass_rate']}"
            if "da2en_mx" in a1:
                ex = f"da2en={a1['da2en_mx']}/{a2['da2en_mx']} vs {b1['da2en_mx']}/{b2['da2en_mx']}, fl50={a1['da2zh_fleurs50_mx']}/{a2['da2zh_fleurs50_mx']} vs {b1['da2zh_fleurs50_mx']}/{b2['da2zh_fleurs50_mx']}"
            elif "num_clock_acc" in a1:
                ex = f"nc={a1['num_clock_acc']}/{a2['num_clock_acc']} vs {b1['num_clock_acc']}/{b2['num_clock_acc']}"
            elif "floor_acc" in a1:
                ex = f"fl={a1['floor_acc']}/{a2['floor_acc']} vs {b1['floor_acc']}/{b2['floor_acc']}"
            md3.append(
                f"| `{s_name}` | {a1['metricx_mean']}/{a2['metricx_mean']} | {b1['metricx_mean']}/{b2['metricx_mean']} | "
                f"{ci['mean_delta']:+.4f} [{ci['ci95_lo']:+.4f}, {ci['ci95_hi']:+.4f}] | {ex} |"
            )
        m2.atomic_write_bytes(ab3_dir / "p19_3_ablation_2seed_kl_report.md", ("\n".join(md3) + "\n").encode("utf-8"), write_sha256=True)
        print(f"[C3 DONE] P19.3 2-seed KL Ablation complete! recommended_kl_beta={recommended_kl_beta}", flush=True)
        return rep3

    if mode == "p19_2_ablation":
        nc_40 = m2.load_jsonl_safe(repo_root / "p19_eval_sets" / "p19_num_clock_probe.jsonl")
        p19_2_suites: Dict[str, List[Dict[str, Any]]] = {
            "clean_pure": clean_pure,
            "p19_num_clock_probe": nc_40,
            "p19_floor_probe": floor_20,
            "p19_internal_val_multiline": val_ml,
            "p19_glossary_eval_100": gl_100,
            "p19_eval_zh2da_flores": zh2da_40,
        }
        ab2_dir = p19_dir / "ablation_p19_2"
        ab2_dir.mkdir(parents=True, exist_ok=True)
        p19_2_payloads: Dict[str, Dict[str, Any]] = {}
        for seed in (42, 2026):
            tag = f"p19_2_s{seed}"
            sub_rows = _sample_4000_ablation_rows(all_train, is_treatment=True, seed=seed, budget=4000)
            p19_2_payloads[tag] = _train_and_eval_one_run(
                tag=tag,
                train_rows=sub_rows,
                seed=seed,
                base_model_dir=base_dir,
                eval_suites=p19_2_suites,
                out_path=ab2_dir / f"preds_{tag}.json",
                train_mix_sha256=train_mix_sha,
            )
        mx_2 = _score_metricx_all(p19_2_suites, p19_2_payloads)
        cm_2 = _score_comet_all(p19_2_suites, p19_2_payloads, work_dir)
        zh_idxs = [i for i, it in enumerate(clean_pure) if str(it.get("target_lang") or "中文") in ("中文", "Chinese")]
        en_idxs = [i for i, it in enumerate(clean_pure) if str(it.get("target_lang") or "") in ("英语", "English")]

        def _val_b2(s: str, h: str, tl: str) -> bool:
            return bool(str(h or "").strip()) and not m2.has_degenerate_repetition(h)

        sum2: Dict[str, Dict[str, Any]] = {tag: {} for tag in p19_2_payloads}
        for s_name, s_items in p19_2_suites.items():
            for tag in p19_2_payloads:
                hyps = p19_2_payloads[tag]["preds_by_suite"][s_name]
                mx = mx_2[tag][s_name]
                cm = cm_2.get(tag, {}).get(s_name, [])
                rule_ok = sum(
                    1 for it, h in zip(s_items, hyps)
                    if p18c.p19_rule_pass(_val_b2, str(it.get("noisy_src") or it.get("clean_src") or it.get("src") or ""), h, str(it.get("target_lang") or "中文"))
                )
                ent: Dict[str, Any] = {
                    "n": len(s_items),
                    "metricx_mean": round(float(np.mean(mx)), 4),
                    "comet_mean": round(float(np.mean(cm)), 4) if cm else None,
                    "p19_rule_pass_rate": round(rule_ok / float(len(s_items)), 4),
                }
                if s_name == "clean_pure":
                    ent["da2zh_mx"] = round(float(np.mean([mx[i] for i in zh_idxs])), 4)
                    ent["da2en_mx"] = round(float(np.mean([mx[i] for i in en_idxs])), 4)
                if s_name == "p19_num_clock_probe":
                    ent["num_clock_acc"] = p19c.score_num_clock_probe(s_items, hyps)["accuracy"]
                if s_name == "p19_floor_probe":
                    ent["floor_acc"] = p19c.score_floor_probe(s_items, hyps)["accuracy"]
                if s_name == "p19_glossary_eval_100":
                    gl_r = mtf.score_glossary_track(s_items, hyps, gate_threshold=0.95)
                    ent["strict_acc"] = gl_r["strict_rate"]
                    ent["lenient_acc"] = gl_r["lenient_rate"]
                if s_name == "p19_internal_val_multiline":
                    eos = sum(
                        1 for it, h in zip(s_items, hyps)
                        if "\n" in str(it.get("noisy_src") or it.get("clean_src") or it.get("src") or "")
                        and any(r.startswith("multiline_") for r in p18c.evaluate_p19_rule_detail(_val_b2, str(it.get("noisy_src") or it.get("clean_src") or it.get("src") or ""), h, str(it.get("target_lang") or "中文"))["reasons"])
                    )
                    ent["multiline_early_eos_count"] = eos
                sum2[tag][s_name] = ent

        rep2 = {
            "mode": mode,
            "train_mix_sha256": train_mix_sha,
            "p16_wild_real_150_accessed": False,
            "leftpad_gates_all_true": all(all(p19_2_payloads[t]["leftpad_gates"].values()) for t in p19_2_payloads),
            "summary_by_run_and_suite": sum2,
        }
        m2.atomic_write_json(ab2_dir / "p19_2_ablation_2seed_report.json", rep2, write_sha256=True)
        md2 = [
            "# DKApp P19.2 双种子小消融报告 (`seed=42, 2026`)\n",
            f"- **`p16_wild_real_150_accessed`**: `false`",
            f"- **`train_mix_sha256`**: `{train_mix_sha}`\n",
            "| 套件 | s42 MetricX | s2026 MetricX | 专项指标 |",
            "|---|---:|---:|---|",
        ]
        for s_name in p19_2_suites:
            a, b = sum2["p19_2_s42"][s_name], sum2["p19_2_s2026"][s_name]
            extra = f"rule={a['p19_rule_pass_rate']}/{b['p19_rule_pass_rate']}"
            if "da2en_mx" in a:
                extra += f", da2zh={a['da2zh_mx']}/{b['da2zh_mx']}, da2en={a['da2en_mx']}/{b['da2en_mx']}"
            if "num_clock_acc" in a:
                extra += f", nc={a['num_clock_acc']}/{b['num_clock_acc']}"
            if "floor_acc" in a:
                extra += f", floor={a['floor_acc']}/{b['floor_acc']}"
            md2.append(f"| `{s_name}` | {a['metricx_mean']} | {b['metricx_mean']} | {extra} |")
        m2.atomic_write_bytes(ab2_dir / "p19_2_ablation_2seed_report.md", ("\n".join(md2) + "\n").encode("utf-8"), write_sha256=True)
        print("[C3 DONE] P19.2 2-seed Ablation complete!", flush=True)
        return rep2

    if mode in ("treatment_v2", "treatment_v3"):
        t42_tag, t26_tag = (
            ("treat_v3_s42", "treat_v3_s2026")
            if mode == "treatment_v3"
            else ("treat_v2_s42", "treat_v2_s2026")
        )
        runs = (
            (t42_tag, True, 42),
            (t26_tag, True, 2026),
            ("ctrl_s42", False, 42),
            ("ctrl_s2026", False, 2026),
        )
        run_payloads: Dict[str, Dict[str, Any]] = {}
        for tag, is_treat, seed in runs[:2]:
            sub_rows = _sample_4000_ablation_rows(all_train, is_treatment=is_treat, seed=seed, budget=4000)
            run_payloads[tag] = _train_and_eval_one_run(
                tag=tag,
                train_rows=sub_rows,
                seed=seed,
                base_model_dir=base_dir,
                eval_suites=eval_suites,
                out_path=ab_dir / f"preds_{tag}.json",
                train_mix_sha256=train_mix_sha,
            )
        for c_tag in ("ctrl_s42", "ctrl_s2026"):
            c_path = ab_dir / f"preds_{c_tag}.json"
            if not m2.verify_sha256_sidecar(c_path, min_bytes=512):
                raise RuntimeError(f"Missing verified Control predictions for {mode} mode: {c_path}")
            run_payloads[c_tag] = json.loads(c_path.read_text(encoding="utf-8"))
    else:
        t42_tag, t26_tag = "treat_s42", "treat_s2026"
        runs = (
            (t42_tag, True, 42),
            (t26_tag, True, 2026),
            ("ctrl_s42", False, 42),
            ("ctrl_s2026", False, 2026),
        )
        run_payloads = {}
        for tag, is_treat, seed in runs:
            sub_rows = _sample_4000_ablation_rows(all_train, is_treatment=is_treat, seed=seed, budget=4000)
            run_payloads[tag] = _train_and_eval_one_run(
                tag=tag,
                train_rows=sub_rows,
                seed=seed,
                base_model_dir=base_dir,
                eval_suites=eval_suites,
                out_path=ab_dir / f"preds_{tag}.json",
                train_mix_sha256=train_mix_sha,
            )

    mx_scores = _score_metricx_all(eval_suites, run_payloads)
    comet_scores = _score_comet_all(eval_suites, run_payloads, work_dir)

    def _val_basic(s: str, h: str, tl: str) -> bool:
        return bool(str(h or "").strip()) and not m2.has_degenerate_repetition(h)

    summary_table: Dict[str, Dict[str, Any]] = {tag: {} for tag, _, _ in runs}
    for s_name, s_items in eval_suites.items():
        for tag, _, _ in runs:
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
            summary_table[tag][s_name] = entry

    # Paired Bootstrap (Treatment vs Control) per seed and pooled
    bootstrap_comparisons: Dict[str, Dict[str, Any]] = {}
    for s_name in eval_suites:
        comp: Dict[str, Any] = {}
        for label, t_tags, c_tags in (
            ("seed_42", [t42_tag], ["ctrl_s42"]),
            ("seed_2026", [t26_tag], ["ctrl_s2026"]),
            ("pooled_2seeds", [t42_tag, t26_tag], ["ctrl_s42", "ctrl_s2026"]),
        ):
            mx_t = [v for t in t_tags for v in mx_scores[t][s_name]]
            mx_c = [v for c in c_tags for v in mx_scores[c][s_name]]
            comp[label] = {"metricx_delta_treat_minus_ctrl": p18c.paired_bootstrap_ci(mx_t, mx_c, higher_is_better=False)}
            if comet_scores:
                cm_t = [v for t in t_tags for v in comet_scores[t][s_name]]
                cm_c = [v for c in c_tags for v in comet_scores[c][s_name]]
                comp[label]["comet_delta_treat_minus_ctrl"] = p18c.paired_bootstrap_ci(cm_t, cm_c, higher_is_better=True)
        bootstrap_comparisons[s_name] = comp

    if mode == "treatment_v3":
        decoding_note = (
            "treat_v3 uses p17_mt_eval_fixes.LlamaCppRepeatPenaltyProcessor(last_n=64, penalty=1.05) "
            "+ 32-sample left-pad gate + 5-end BOS [120000, 120006, ..., 120007]; "
            "reused ctrl_s42/ctrl_s2026 keep M2 repetition_penalty=1.05 baseline."
        )
        rep_stem = "p19_m2_2_ablation_v3_report"
        md_title = "M2.2 Treatment-v3 快速复验报告"
    elif mode == "treatment_v2":
        decoding_note = (
            "treat_v2 uses LlamaCppRepeatPenaltyProcessor(last_n=64, penalty=1.05); "
            "reused ctrl_s42/ctrl_s2026 keep M2 repetition_penalty=1.05 decoding baseline."
        )
        rep_stem = "p19_m2_1_ablation_v2_report"
        md_title = "M2.1 Treatment-v2 快速复验报告"
    else:
        decoding_note = "All 4 runs use LlamaCppRepeatPenaltyProcessor(last_n=64, penalty=1.05)."
        rep_stem = "p19_m2_ablation_2x2_report"
        md_title = "M2 2×2 双种子小消融报告"

    report = {
        "mode": mode,
        "train_mix_sha256": train_mix_sha,
        "decoding_note": decoding_note,
        "p16_wild_real_150_accessed": False,
        "leftpad_gates_all_true": all(all(run_payloads[t]["leftpad_gates"].values()) for t in run_payloads),
        "summary_by_run_and_suite": summary_table,
        "paired_bootstrap_treat_vs_ctrl": bootstrap_comparisons,
    }
    m2.atomic_write_json(ab_dir / f"{rep_stem}.json", report, write_sha256=True)

    md = [
        f"# DKApp P19 {md_title} (`seed=42, 2026`)\n",
        f"- **`p16_wild_real_150_accessed`**: `false`（100% 封存未读/未评）",
        f"- **`train_mix_sha256`**: `{train_mix_sha}`",
        f"- **解码口径说明**：`{decoding_note}`",
        f"- **32 样本左填充一致性门控全部通过**: `{report['leftpad_gates_all_true']}`\n",
        "## 各套件 Pooled 对比（Treatment [multiline + sample_weight=1.75] vs Control [single-line, w=1.0]）",
        "| 套件 | Treat MetricX (42/2026) | Ctrl MetricX (42/2026) | ΔMetricX (CI95, 负为优) | Treat 规则/专项 | Ctrl 规则/专项 |",
        "|---|---:|---:|---|---|---|",
    ]
    for s_name in eval_suites:
        t42, t26 = summary_table[t42_tag][s_name], summary_table[t26_tag][s_name]
        c42, c26 = summary_table["ctrl_s42"][s_name], summary_table["ctrl_s2026"][s_name]
        b_pool = bootstrap_comparisons[s_name]["pooled_2seeds"]["metricx_delta_treat_minus_ctrl"]
        extra_t = f"rule={t42['p19_rule_pass_rate']}/{t26['p19_rule_pass_rate']}"
        extra_c = f"rule={c42['p19_rule_pass_rate']}/{c26['p19_rule_pass_rate']}"
        if "multiline_early_eos_count" in t42:
            extra_t += f", eos={t42['multiline_early_eos_count']}/{t26['multiline_early_eos_count']}"
            extra_c += f", eos={c42['multiline_early_eos_count']}/{c26['multiline_early_eos_count']}"
        if "strict_acc" in t42:
            extra_t += f", strict={t42['strict_acc']}/{t26['strict_acc']}"
            extra_c += f", strict={c42['strict_acc']}/{c26['strict_acc']}"
        if "floor_acc" in t42:
            extra_t += f", floor={t42['floor_acc']}/{t26['floor_acc']}"
            extra_c += f", floor={c42['floor_acc']}/{c26['floor_acc']}"
        md.append(
            f"| `{s_name}` | {t42['metricx_mean']}/{t26['metricx_mean']} | {c42['metricx_mean']}/{c26['metricx_mean']} "
            f"| {b_pool['mean_delta']:+.4f} [{b_pool['ci95_lo']:+.4f}, {b_pool['ci95_hi']:+.4f}] | {extra_t} | {extra_c} |"
        )
    m2.atomic_write_bytes(ab_dir / f"{rep_stem}.md", ("\n".join(md) + "\n").encode("utf-8"), write_sha256=True)
    print("[C3 DONE] 2x2 Ablation complete!", flush=True)
    return report


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description="P19 M2 Stage C3: 2x2 Dual-Seed Small Ablation")
    ap.add_argument("--repo-root", default="/content/DKApp")
    ap.add_argument("--p19-dir", default="/content/drive/MyDrive/dkapp_p19_surgical")
    ap.add_argument("--p18-dir", default="/content/drive/MyDrive/dkapp_p18_surgical")
    ap.add_argument("--p82-dir", default="/content/drive/MyDrive/dkapp_p8_2_surgical")
    ap.add_argument("--work-dir", default="/content/p19_work")
    ap.add_argument("--mode", choices=("full", "treatment_v2", "treatment_v3", "p19_2_ablation", "p19_3_kl_ablation"), default="full")
    args = ap.parse_args(argv)
    run_stage_c3(args)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
