#!/usr/bin/env python3
"""
DKApp P19.2 Milestone 3.2 — Stage D3 (FP16 Direct Merge + Shuffled 5-Bucket imatrix + 4-Tier Quantize)
                        & Stage D4 (Single-Unseal Blind Evaluation across 8 Models, 11 Suites, Hybrid COMET):
  - Default `--d2-selection`: `m3_d2_v3/m3_d2_v3_checkpoint_selection.json`, exports -> `exports_v3/`,
    reports -> `m3_final_v3/`.
  - Fix #3 (CD-4): 5-bucket stratified imatrix (`ml_ocr` 32%, `glossary_floor` 20%, `clean_da2zh` 16%,
    `clean_da2en` 16%, `asr_zh2da_survival` 16%), deterministically shuffled, `--chunks 160`, asserting all
    5 buckets >= 5% in first 80 chunks (`first_80_chunks_all_5_buckets_present`).
  - Fix #4 (IC-2): `_merge_lora_cpu_fp32` verifies `torch.isfinite` + `max_abs < 60000.0` and saves directly
    as `torch.float16` (`merge_dtype=float16`).
  - Fix #6 (CD-1/2/5/6/7): 11 suites (+ `p19_num_clock_probe`), `len(out_rows) == len(index_map)` & `id`
    match assert, `q8_vs_bf16_noleak_chrf_ok` `None` for non-`Q8_0`, `zh2da_quant_loss_ok`,
    `num_clock_probe_ok >= 0.90`, `paired_bootstrap_comet_p19_vs_p8`, dual holdout chrF++ columns,
    and full programmatic Markdown tables.
"""

from __future__ import annotations

import argparse
import gc
import importlib.util
import json
import os
import random
import shutil
import sqlite3
import subprocess
import sys
from pathlib import Path
from typing import Any, Dict, List, Mapping, Optional, Sequence, Set, Tuple, Union

import numpy as np

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import p16_ocr_common as p16c  # noqa: E402
import p17_mt_eval_fixes as mtf  # noqa: E402
import p18_common as p18c  # noqa: E402
import p19_common as p19c  # noqa: E402
import p19_m2_common as m2  # noqa: E402

PINNED_LLAMA_CPP_HEAD = "7258196bf3df9cd7d78e8a00111f5412cf8c55da"
HY_BOS_ID = 120000
HY_EOG_ID = 120020
HY_EOG_TOKEN = "<｜hy_place▁holder▁no▁2｜>"
QUANT_TIERS = ("Q8_0", "Q4_K_M", "IQ4_XS", "IQ4_NL")

QUANT_LOSS_LIMITS: Dict[str, Tuple[float, float]] = {
    "Q8_0": (0.05, 0.10),
    "Q4_K_M": (0.15, 0.25),
    "IQ4_NL": (0.25, 0.40),
    "IQ4_XS": (0.35, 0.50),
}
ZH2DA_QUANT_LOSS_LIMITS: Dict[str, float] = {
    "Q8_0": 0.25,
    "Q4_K_M": 0.60,
    "IQ4_NL": 0.75,
    "IQ4_XS": 0.90,
}


def format_metricx_prompt(
    source_text: str,
    hypothesis_text: str,
    reference_text: Optional[str] = None,
) -> str:
    """Format MetricX-24 prompt in Ref-mode (with reference:) or QE-mode (without reference:)."""
    s = str(source_text or "").strip()
    h = str(hypothesis_text or "").strip()
    r = str(reference_text or "").strip()
    if r:
        return f"source: {s} candidate: {h} reference: {r}"
    return f"source: {s} candidate: {h}"


def _has_comet_conflict(
    *,
    mx_delta_mean: float,
    p19_comet: Optional[float],
    p8_comet: Optional[float],
) -> bool:
    if p19_comet is None or p8_comet is None:
        return False
    return (mx_delta_mean < -0.02) and ((p19_comet - p8_comet) < -0.005)


def evaluate_tier_promotion(
    *,
    tier: str,
    p19_tier_summary: Mapping[str, Mapping[str, Any]],
    p8_tier_summary: Mapping[str, Mapping[str, Any]],
    p19_bf16_summary: Mapping[str, Mapping[str, Any]],
    bootstrap_vs_p8: Mapping[str, Mapping[str, Any]],
    holdout_res: Mapping[str, Any],
    p8_q4km_summary: Optional[Mapping[str, Any]] = None,
    bootstrap_comet_vs_p8: Optional[Mapping[str, Mapping[str, Any]]] = None,
) -> Dict[str, Any]:
    """
    Full Paired-Bootstrap + quant-loss promotion gate for Q8_0, Q4_K_M, IQ4_XS, IQ4_NL (P19.3 governance):
      - `p16_wild_real_150` is a NON-BLOCKING confirmation column (`real_confirm_ok` on `p16_wild_real_150_otsl_clean`
        plus full raw MetricX CI in `confirmation_columns`).
      - `holdout_160_ok` checks `zero_chatter >= 0.99`, `glossary_strict >= 0.95`, and symmetric-normalized
        (E2E if available, else bare) `asr_spoken >= 85.0%` (decoupled from P8 literal `chrF++ >= -0.50`).
      - `num_clock_probe_ok` requires `num_clock_acc >= 0.925`.
    """
    cp_ci = bootstrap_vs_p8["clean_pure"]
    p11_ci = bootstrap_vs_p8["p11_aligned"]
    real_ci = bootstrap_vs_p8["p16_wild_real_150"]
    otsl_ci = bootstrap_vs_p8.get("p16_wild_real_150_otsl_clean", real_ci)
    zh2da_ci = bootstrap_vs_p8["p19_eval_zh2da_flores"]

    cp_ok = (float(cp_ci["ci95_hi"]) <= 0.05) and not _has_comet_conflict(
        mx_delta_mean=float(cp_ci["mean_delta"]),
        p19_comet=p19_tier_summary["clean_pure"].get("comet_mean"),
        p8_comet=p8_tier_summary["clean_pure"].get("comet_mean"),
    )
    p11_ok = (float(p11_ci["ci95_hi"]) <= 0.05) and not _has_comet_conflict(
        mx_delta_mean=float(p11_ci["mean_delta"]),
        p19_comet=p19_tier_summary["p11_aligned"].get("comet_mean"),
        p8_comet=p8_tier_summary["p11_aligned"].get("comet_mean"),
    )
    real_eos = int(p19_tier_summary["p16_wild_real_150"].get("multiline_early_eos_count", 0))
    real_legacy_ok = (float(real_ci["ci95_hi"]) <= 0.00) and (real_eos <= 1)
    otsl_summary = p19_tier_summary["p16_wild_real_150_otsl_clean"]
    otsl_rule = float(otsl_summary["p19_rule_pass_rate"])
    otsl_ok = otsl_rule >= 0.95
    otsl_eos = int(otsl_summary.get("multiline_early_eos_count", real_eos))
    otsl_mx_mean_delta = float(otsl_ci.get("mean_delta", real_ci.get("mean_delta", 0.0)))
    otsl_comet_ci = (bootstrap_comet_vs_p8 or {}).get("p16_wild_real_150_otsl_clean")
    otsl_comet_ci_lo = float(otsl_comet_ci["ci95_lo"]) if (otsl_comet_ci and "ci95_lo" in otsl_comet_ci) else None
    real_confirm_ok = (
        (otsl_eos <= 1)
        and otsl_ok
        and (otsl_mx_mean_delta <= -0.10)
        and ((otsl_comet_ci_lo is None) or (otsl_comet_ci_lo >= -0.005))
    )

    gl_strict = float(p19_tier_summary["p19_glossary_eval_100"]["strict_acc"])
    gl_lenient = float(p19_tier_summary["p19_glossary_eval_100"]["lenient_acc"])
    bf16_hits = int(p19_bf16_summary["p19_glossary_eval_100"].get("strict_hits", round(float(p19_bf16_summary["p19_glossary_eval_100"]["strict_acc"]) * 100)))
    tier_hits = int(p19_tier_summary["p19_glossary_eval_100"].get("strict_hits", round(gl_strict * 100)))
    gl_ok = (gl_strict >= 0.90) and (gl_lenient >= 0.95) and ((bf16_hits - tier_hits) <= 2)

    fl_acc = float(p19_tier_summary["p19_floor_probe"]["floor_acc"])
    fl_ok = fl_acc >= 0.85

    nc_acc = float(p19_tier_summary["p19_num_clock_probe"]["num_clock_acc"])
    nc_ok = nc_acc >= 0.925

    ho_ci_lo = float(holdout_res["noleak_chrf_ci_vs_p8"]["ci95_lo"])
    ho_zc = float(holdout_res["zero_chatter_rate"])
    ho_gl_strict = float(holdout_res.get("glossary_strict_acc", 0.0))
    ho_asr_norm_pct = float(
        holdout_res.get("e2e", {}).get(
            "asr_spoken_norm_pct",
            holdout_res.get(
                "asr_spoken_norm_pct",
                holdout_res.get("p82_summary", {}).get("asr_spoken", {}).get("term_or_num_hit_pct", 0.0) or 0.0,
            ),
        )
    )
    ho_ok = (ho_zc >= 0.99) and (ho_gl_strict >= 0.95) and (ho_asr_norm_pct >= 85.0)

    zh2da_ok = ((float(zh2da_ci["ci95_hi"]) <= 0.10) or (float(zh2da_ci["mean_delta"]) <= 0.0)) and not _has_comet_conflict(
        mx_delta_mean=float(zh2da_ci["mean_delta"]),
        p19_comet=p19_tier_summary["p19_eval_zh2da_flores"].get("comet_mean"),
        p8_comet=p8_tier_summary["p19_eval_zh2da_flores"].get("comet_mean"),
    )

    lim_cp, lim_real = QUANT_LOSS_LIMITS[tier]
    ql_cp = round(float(p19_tier_summary["clean_pure"]["metricx_mean"]) - float(p19_bf16_summary["clean_pure"]["metricx_mean"]), 4)
    ql_real = round(float(p19_tier_summary["p16_wild_real_150"]["metricx_mean"]) - float(p19_bf16_summary["p16_wild_real_150"]["metricx_mean"]), 4)
    ql_zh2da = round(float(p19_tier_summary["p19_eval_zh2da_flores"]["metricx_mean"]) - float(p19_bf16_summary["p19_eval_zh2da_flores"]["metricx_mean"]), 4)
    zh2da_ql_ok = ql_zh2da <= ZH2DA_QUANT_LOSS_LIMITS[tier]
    quant_ok = (ql_cp <= lim_cp) and (ql_real <= lim_real) and zh2da_ql_ok

    q8_chrf_ok: Optional[bool] = None
    if tier == "Q8_0":
        q8_chrf_ok = bool(holdout_res.get("q8_vs_bf16_noleak_chrf_ok", True))
        quant_ok = quant_ok and q8_chrf_ok

    # Non-blocking p16_wild_real_150: `real_legacy_ok` & `real_confirm_ok` are recorded in confirmation_columns/gates only
    passed = bool(cp_ok and p11_ok and gl_ok and fl_ok and nc_ok and ho_ok and zh2da_ok and quant_ok)
    out: Dict[str, Any] = {
        "tier": tier,
        "passed": passed,
        "gates": {
            "clean_pure_ok": cp_ok,
            "p11_aligned_ok": p11_ok,
            "real_confirm_ok": real_confirm_ok,
            "p16_wild_real_150_legacy_info_ok": real_legacy_ok,
            "otsl_clean_rule_ok": otsl_ok,
            "glossary_100_ok": gl_ok,
            "floor_probe_ok": fl_ok,
            "num_clock_probe_ok": nc_ok,
            "holdout_160_ok": ho_ok,
            "zh2da_ok": zh2da_ok,
            "zh2da_quant_loss_ok": zh2da_ql_ok,
            "quant_loss_ok": quant_ok,
            "q8_vs_bf16_noleak_chrf_ok": q8_chrf_ok,
        },
        "confirmation_columns": {
            "non_blocking": True,
            "real_confirm_ok": real_confirm_ok,
            "otsl_clean_early_eos": otsl_eos,
            "otsl_clean_rule_pass_rate": otsl_rule,
            "otsl_clean_mx_ci_vs_p8": dict(otsl_ci),
            "otsl_clean_comet_ci95_lo": otsl_comet_ci_lo,
            "p16_wild_real_150_raw_mx_ci": dict(real_ci),
            "p16_wild_real_150_raw_early_eos": real_eos,
        },
        "quant_loss_clean_pure_mx": ql_cp,
        "quant_loss_wild_real_150_mx": ql_real,
        "quant_loss_zh2da_mx": ql_zh2da,
        "floor_acc": fl_acc,
        "num_clock_acc": nc_acc,
        "glossary_strict": gl_strict,
        "glossary_lenient": gl_lenient,
        "holdout_glossary_strict": ho_gl_strict,
        "holdout_asr_spoken_norm_pct": ho_asr_norm_pct,
        "noleak_chrf_ci95_lo": ho_ci_lo,
        "zero_chatter_rate": ho_zc,
    }
    if tier == "IQ4_NL" and p8_q4km_summary is not None:
        out["iq4_nl_vs_p8_q4km_clean_pure_mx_delta"] = round(
            float(p19_tier_summary["clean_pure"]["metricx_mean"]) - float(p8_q4km_summary["clean_pure"]["metricx_mean"]),
            4,
        )
        out["iq4_nl_vs_p8_q4km_real_150_mx_delta"] = round(
            float(p19_tier_summary["p16_wild_real_150"]["metricx_mean"]) - float(p8_q4km_summary["p16_wild_real_150"]["metricx_mean"]),
            4,
        )
    return out


def score_holdout_160_suite(
    *,
    holdout_items: Sequence[Mapping[str, Any]],
    tier_hyps: Sequence[str],
    bf16_hyps: Sequence[str],
    p8_hyps: Sequence[str],
    seen_keys: Union[Sequence[str], Set[str], Mapping[str, Any]],
    p82_mod: Any,
    label: str = "tier",
    chrf_fn: Optional[Any] = None,
    e2e_hyps: Optional[Sequence[str]] = None,
) -> Dict[str, Any]:
    """
    Score holdout_160:
      - `sacrebleu_noleak_chrf`: `sacrebleu.corpus_chrf(..., word_order=2)` on NOLEAK_BLIND subset.
      - `p82_mod_noleak_chrf`: `p82_mod.compute_chrf_pp` via `score_p8_holdout_160` (kept distinct from sacrebleu).
      - Dual raw P8 `must_contain` vs symmetric-normalized `asr_spoken`, bare vs E2E, and cloned vs non-cloned split.
    """
    seen_set: Set[str] = set(seen_keys.keys()) if isinstance(seen_keys, Mapping) else set(seen_keys)
    gl_items = [it for it in holdout_items if str(it.get("track") or "") == "glossary"]
    gl_hyps = [h for it, h in zip(holdout_items, tier_hyps) if str(it.get("track") or "") == "glossary"]
    gl_res = mtf.score_glossary_track(gl_items, gl_hyps, gate_threshold=0.95)

    p82_res = p82_mod.score_p8_holdout_160(holdout_items, tier_hyps, label, p8_seen_keys=seen_set)

    nl_tier: List[str] = []
    nl_bf16: List[str] = []
    nl_p8: List[str] = []
    nl_refs: List[str] = []
    cloned_flags: List[bool] = []
    for it, h_t, h_b, h_8 in zip(holdout_items, tier_hyps, bf16_hyps, p8_hyps):
        src_k = m2.norm_key(str(it.get("src") or it.get("clean_src") or ""))
        is_single_gl = (str(it.get("track") or "") == "glossary") and (len(it.get("glossary") or []) == 1)
        is_seen = bool(it.get("seen_in_p8")) or (src_k in seen_set) or is_single_gl
        cloned_flags.append(is_seen)
        if not is_seen:
            nl_tier.append(str(h_t))
            nl_bf16.append(str(h_b))
            nl_p8.append(str(h_8))
            nl_refs.append(str(it.get("gold_translation") or it.get("ref") or it.get("target") or ""))

    ci_vs_p8 = p18c.paired_bootstrap_chrf_ci(
        nl_tier, nl_p8, nl_refs, n_resamples=1000, seed=20261218, chrf_fn=chrf_fn
    )
    if chrf_fn is None:
        import sacrebleu
        t_chrf = float(sacrebleu.corpus_chrf(nl_tier, [nl_refs], word_order=2).score)
        b_chrf = float(sacrebleu.corpus_chrf(nl_bf16, [nl_refs], word_order=2).score)
        p8_chrf = float(sacrebleu.corpus_chrf(nl_p8, [nl_refs], word_order=2).score)
    else:
        t_chrf = float(chrf_fn(nl_tier, nl_refs))
        b_chrf = float(chrf_fn(nl_bf16, nl_refs))
        p8_chrf = float(chrf_fn(nl_p8, nl_refs))
    delta_bf16 = round(t_chrf - b_chrf, 4)

    if "ALL_160" in p82_res and "zero_chatter_pct" in p82_res["ALL_160"]:
        zc_rate = float(p82_res["ALL_160"]["zero_chatter_pct"]) / 100.0
    else:
        zc_rate = float(p82_res.get("zero_chatter_rate", 1.0))

    p82_noleak_chrf = p82_res.get("NOLEAK_BLIND", {}).get("chrf_pp", p82_res.get("NOLEAK_BLIND", {}).get("chrf"))

    def _asr_norm_pct(hyps_seq: Sequence[str]) -> float:
        asr_pairs = [
            (it, h) for it, h in zip(holdout_items, hyps_seq)
            if str(it.get("track") or "") == "asr_spoken" and it.get("must_contain")
        ]
        if not asr_pairs:
            return 0.0
        hits = sum(p19c.must_contain_hit_symmetric(h, it["must_contain"], track="asr_spoken") for it, h in asr_pairs)
        return round(100.0 * hits / float(len(asr_pairs)), 2)

    asr_raw_pct = float(p82_res.get("asr_spoken", {}).get("term_or_num_hit_pct") or 0.0)
    asr_norm_pct = _asr_norm_pct(tier_hyps)

    cloned_n = sum(1 for f in cloned_flags if f)
    non_cloned_n = len(cloned_flags) - cloned_n
    out: Dict[str, Any] = {
        "glossary_n": len(gl_items),
        "glossary_strict_acc": gl_res["strict_rate"],
        "glossary_lenient_acc": gl_res["lenient_rate"],
        "noleak_blind_n": len(nl_refs),
        "cloned_n": cloned_n,
        "non_cloned_n": non_cloned_n,
        "sacrebleu_noleak_chrf": round(t_chrf, 4),
        "sacrebleu_p8_noleak_chrf": round(p8_chrf, 4),
        "sacrebleu_bf16_noleak_chrf": round(b_chrf, 4),
        "p82_mod_noleak_chrf": p82_noleak_chrf,
        "noleak_chrf": round(t_chrf, 4),
        "bf16_noleak_chrf": round(b_chrf, 4),
        "delta_vs_bf16_noleak_chrf": delta_bf16,
        "q8_vs_bf16_noleak_chrf_ok": abs(delta_bf16) <= 0.30,
        "noleak_chrf_ci_vs_p8": ci_vs_p8,
        "zero_chatter_rate": zc_rate,
        "asr_spoken_raw_pct": asr_raw_pct,
        "asr_spoken_norm_pct": asr_norm_pct,
        "p82_summary": p82_res,
    }
    if e2e_hyps is not None:
        e2e_p82 = p82_mod.score_p8_holdout_160(holdout_items, e2e_hyps, f"{label}_e2e", p8_seen_keys=seen_set)
        out["e2e"] = {
            "asr_spoken_raw_pct": float(e2e_p82.get("asr_spoken", {}).get("term_or_num_hit_pct") or 0.0),
            "asr_spoken_norm_pct": _asr_norm_pct(e2e_hyps),
            "p82_summary": e2e_p82,
        }
    return out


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


def _stage_and_verify_p8_baselines(work_dir: Path, p8_dir: Path) -> Dict[str, Path]:
    staged_dir = work_dir / "p8_baseline"
    staged_dir.mkdir(parents=True, exist_ok=True)
    out: Dict[str, Path] = {}
    for tier, info in p18c.P8_ONLINE_BASELINE_MANIFEST.items():
        fname = str(info["filename"])
        exp_bytes = int(info["bytes"])
        exp_sha = str(info["sha256"])
        dst = staged_dir / fname
        if not (dst.is_file() and dst.stat().st_size == exp_bytes and m2.compute_sha256(dst) == exp_sha):
            src = p8_dir / fname
            if not src.is_file():
                src = Path("/content/drive/MyDrive/dkapp_p8_surgical") / fname
            if not src.is_file():
                raise FileNotFoundError(f"Missing P8 baseline {tier}: {src}")
            tmp = dst.with_suffix(".gguf.tmp")
            shutil.copy2(src, tmp)
            tmp.replace(dst)
        if dst.stat().st_size != exp_bytes or m2.compute_sha256(dst) != exp_sha:
            raise RuntimeError(f"P8 baseline {tier} SHA/bytes mismatch at {dst}")
        out[tier] = dst
    return out


def _verify_gguf_bos_eog(gguf_path: Path, llama_dir: Path) -> None:
    gguf_py = llama_dir / "gguf-py"
    if str(gguf_py) not in sys.path:
        sys.path.insert(0, str(gguf_py))
    from gguf import GGUFReader  # type: ignore

    reader = GGUFReader(str(gguf_path), "r")
    bos_f = reader.fields.get("tokenizer.ggml.bos_token_id")
    eos_f = reader.fields.get("tokenizer.ggml.eos_token_id")
    bos_id = int(np.asarray(bos_f.parts[bos_f.data[0]]).reshape(-1)[0]) if bos_f else -1
    eos_id = int(np.asarray(eos_f.parts[eos_f.data[0]]).reshape(-1)[0]) if eos_f else -1
    if bos_id != HY_BOS_ID or eos_id != HY_EOG_ID:
        raise RuntimeError(f"GGUF {gguf_path.name} BOS/EOG mismatch: bos={bos_id} eos={eos_id}")


def _ensure_hy_mt3_eog_120020_in_hf_configs(merged_hf_dir: Path) -> None:
    """Ensure config.json and generation_config.json set bos=120000, eos=120020, and eod_token_id=120020."""
    cfg_path = merged_hf_dir / "config.json"
    if cfg_path.is_file():
        cfg = json.loads(cfg_path.read_text(encoding="utf-8"))
        cfg["bos_token_id"] = HY_BOS_ID
        cfg["eos_token_id"] = HY_EOG_ID
        cfg["eod_token_id"] = HY_EOG_ID
        cfg_path.write_text(json.dumps(cfg, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")

    gen_path = merged_hf_dir / "generation_config.json"
    if gen_path.is_file():
        gcfg = json.loads(gen_path.read_text(encoding="utf-8"))
        gcfg["bos_token_id"] = HY_BOS_ID
        gcfg["eos_token_id"] = HY_EOG_ID
        if "eod_token_id" in gcfg:
            gcfg["eod_token_id"] = HY_EOG_ID
        gen_path.write_text(json.dumps(gcfg, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


def _merge_lora_cpu_fp32(
    *,
    base_dir: Path,
    ckpt_path: Path,
    merged_hf_dir: Path,
    alpha_eff: float,
    winner_ckpt_sha256: Optional[str] = None,
    merge_dtype: str = "float16",
) -> Path:
    """Fix #4 (IC-2): merge LoRA in CPU FP32, assert finite & < 60000, save directly as float16."""
    import torch
    from transformers import AutoModelForCausalLM, AutoTokenizer

    ckpt_sha = winner_ckpt_sha256 or m2.compute_sha256(ckpt_path)
    marker = merged_hf_dir / ".merge_done"
    expected_marker = f"winner_ckpt_sha256={ckpt_sha}\nalpha_eff={float(alpha_eff)}\nmerge_dtype={merge_dtype}\n"
    if marker.is_file() and (merged_hf_dir / "config.json").is_file():
        if marker.read_text(encoding="utf-8").startswith(expected_marker):
            print(f"[D3 SKIP] Merged {merge_dtype} HF dir matches ckpt+alpha_eff={alpha_eff}: {merged_hf_dir}", flush=True)
            return merged_hf_dir

    ckpt = torch.load(str(ckpt_path), map_location="cpu", weights_only=False)
    lora_sd: Mapping[str, Any] = ckpt["lora_state_dict"]
    cfg = ckpt.get("config", {})
    r = float(cfg.get("r", 64))
    scale = float(alpha_eff) / r

    tokenizer = AutoTokenizer.from_pretrained(str(base_dir))
    try:
        model = AutoModelForCausalLM.from_pretrained(str(base_dir), dtype=torch.float32, device_map="cpu")
    except TypeError:
        model = AutoModelForCausalLM.from_pretrained(str(base_dir), torch_dtype=torch.float32, device_map="cpu")

    merged_cnt = 0
    for name, mod in model.named_modules():
        if isinstance(mod, torch.nn.Linear):
            ka = f"{name}.lora_A"
            kb = f"{name}.lora_B"
            if ka in lora_sd and kb in lora_sd:
                a = lora_sd[ka].to(dtype=torch.float32, device="cpu")
                b = lora_sd[kb].to(dtype=torch.float32, device="cpu")
                with torch.no_grad():
                    mod.weight.add_((b @ a) * scale)
                merged_cnt += 1
    if merged_cnt == 0:
        raise RuntimeError("Merged 0 LoRA layers!")

    for p_name, p in model.named_parameters():
        if not torch.isfinite(p).all():
            raise RuntimeError(f"Non-finite parameter after FP32 merge: {p_name}")
        if float(p.abs().max().item()) >= 60000.0:
            raise RuntimeError(f"Parameter overflow (>= 60000.0) for FP16 in {p_name}")

    out_dtype = torch.float16 if merge_dtype == "float16" else torch.bfloat16
    model = model.to(dtype=out_dtype)
    if merged_hf_dir.exists():
        shutil.rmtree(merged_hf_dir)
    merged_hf_dir.mkdir(parents=True, exist_ok=True)
    model.save_pretrained(str(merged_hf_dir))
    tokenizer.save_pretrained(str(merged_hf_dir))
    _ensure_hy_mt3_eog_120020_in_hf_configs(merged_hf_dir)
    marker.write_text(f"{expected_marker}merged_layers={merged_cnt}\n", encoding="utf-8")

    del model
    gc.collect()
    return merged_hf_dir


def _build_stratified_imatrix_calib(
    *,
    train_rows: Sequence[Mapping[str, Any]],
    decontam: m2.DecontaminationIndex,
    out_path: Path,
    manifest_path: Path,
    target_bytes: int = 180_000,
) -> Path:
    """Fix #3 (CD-4): 5-bucket stratified imatrix, shuffled so first 80 chunks cover all 5 buckets."""
    rng = random.Random(20261230)
    buckets: Dict[str, List[Tuple[str, str, str]]] = {
        "ml_ocr": [],
        "glossary_floor": [],
        "clean_da2zh": [],
        "clean_da2en": [],
        "asr_zh2da_survival": [],
    }
    for r in train_rows:
        src = str(r.get("src") or "")
        tgt = str(r.get("target") or "")
        if decontam.has_text_leak(src) or decontam.has_text_leak(tgt):
            continue
        txt = f"<｜hy_begin▁of▁sentence｜><｜hy_User｜>{r['prompt']}<｜hy_Assistant｜>{tgt}{HY_EOG_TOKEN}\n"
        mod = str(r.get("module") or "")
        tl = str(r.get("target_lang") or "中文")
        if mod == "C_real_ocr_onpolicy" or (r.get("is_multiline") and mod != "B_glossary_aligned"):
            buckets["ml_ocr"].append((txt, src, tgt))
        elif mod == "B_glossary_aligned" or "euro_floor" in str(r.get("seed_cell") or ""):
            buckets["glossary_floor"].append((txt, src, tgt))
        elif tl in ("English", "英语"):
            buckets["clean_da2en"].append((txt, src, tgt))
        elif mod == "D2_real_asr_onpolicy" or tl == "丹麦语" or "survival" in str(r.get("source") or ""):
            buckets["asr_zh2da_survival"].append((txt, src, tgt))
        else:
            buckets["clean_da2zh"].append((txt, src, tgt))

    for v in buckets.values():
        rng.shuffle(v)

    selected_entries: List[Tuple[str, str, int]] = []
    bucket_bytes: Dict[str, int] = {k: 0 for k in buckets}
    cur_bytes = 0
    leaks = 0
    quotas = [
        ("ml_ocr", 0.32),
        ("glossary_floor", 0.20),
        ("clean_da2zh", 0.16),
        ("clean_da2en", 0.16),
        ("asr_zh2da_survival", 0.16),
    ]
    for b_name, frac in quotas:
        lim = int(target_bytes * frac)
        for txt, src, tgt in buckets[b_name]:
            if bucket_bytes[b_name] >= lim or cur_bytes >= 210_000:
                break
            if decontam.has_text_leak(src) or decontam.has_text_leak(tgt):
                leaks += 1
                continue
            sz = len(txt.encode("utf-8"))
            selected_entries.append((b_name, txt, sz))
            bucket_bytes[b_name] += sz
            cur_bytes += sz

    assert leaks == 0, f"Found {leaks} leaks in imatrix calibration!"
    ml_share = bucket_bytes["ml_ocr"] / float(max(1, cur_bytes))
    assert ml_share >= 0.30, f"ml_ocr share {ml_share:.4f} < 0.30!"

    # Shuffle selected calibration lines so first 80 chunks see all 5 buckets
    rng.shuffle(selected_entries)
    lines = [e[1] for e in selected_entries]

    half_n = max(1, len(selected_entries) // 2)
    first_half_bytes: Dict[str, int] = {k: 0 for k in buckets}
    first_half_tot = 0
    for b_name, _, sz in selected_entries[:half_n]:
        first_half_bytes[b_name] += sz
        first_half_tot += sz
    first_80_shares = {k: round(v / float(max(1, first_half_tot)), 4) for k, v in first_half_bytes.items()}
    all_5_present = all(v >= 0.05 for v in first_80_shares.values())
    assert all_5_present, f"First 80 chunks missing >=5% bucket coverage: {first_80_shares}"

    calib_sha = m2.atomic_write_bytes(out_path, "".join(lines).encode("utf-8"), write_sha256=True)
    manifest = {
        "calib_sha256": calib_sha,
        "total_bytes": cur_bytes,
        "total_lines": len(lines),
        "eog_token": HY_EOG_TOKEN,
        "shuffled": True,
        "llama_imatrix_chunks": 160,
        "leaks": leaks,
        "bucket_bytes": bucket_bytes,
        "bucket_shares": {k: round(v / float(max(1, cur_bytes)), 4) for k, v in bucket_bytes.items()},
        "first_80_chunks_bucket_shares": first_80_shares,
        "first_80_chunks_all_5_buckets_present": all_5_present,
    }
    m2.atomic_write_json(manifest_path, manifest, write_sha256=True)
    return out_path


def run_stage_d3(
    *,
    repo_root: Path,
    p19_dir: Path,
    work_dir: Path,
    winner_ckpt: Path,
    winner_ckpt_sha256: str,
    alpha_eff: float,
    train_rows: Sequence[Mapping[str, Any]],
    decontam: m2.DecontaminationIndex,
    exports_subdir: str = "exports_v3",
) -> Dict[str, Path]:
    llama_dir = repo_root / "third_party" / "llama.cpp"
    head = subprocess.check_output(["git", "-C", str(llama_dir), "rev-parse", "HEAD"], text=True).strip()
    if head != PINNED_LLAMA_CPP_HEAD:
        raise RuntimeError(f"third_party/llama.cpp HEAD={head} != pinned {PINNED_LLAMA_CPP_HEAD}")

    base_dir = work_dir / "hy_mt3_1p8b_base"
    if not base_dir.is_dir():
        base_dir = Path("/content/dkapp_p18_work/hy_mt3_1p8b_base")

    merged_hf = _merge_lora_cpu_fp32(
        base_dir=base_dir,
        ckpt_path=winner_ckpt,
        merged_hf_dir=work_dir / "p19_merged_hf_v3",
        alpha_eff=alpha_eff,
        winner_ckpt_sha256=winner_ckpt_sha256,
        merge_dtype="float16",
    )
    _ensure_hy_mt3_eog_120020_in_hf_configs(merged_hf)

    f16_gguf = work_dir / "p19_merged_f16_v3.gguf"
    if f16_gguf.is_file():
        try:
            _verify_gguf_bos_eog(f16_gguf, llama_dir)
        except Exception as exc:
            print(f"[D3 REGEN] Existing F16 GGUF failed BOS/EOG check ({exc}); unlinking...", flush=True)
            f16_gguf.unlink()
    if not f16_gguf.is_file():
        subprocess.run(
            [sys.executable, str(llama_dir / "convert_hf_to_gguf.py"), str(merged_hf), "--outfile", str(f16_gguf), "--outtype", "f16"],
            check=True,
        )
    _verify_gguf_bos_eog(f16_gguf, llama_dir)

    exports_dir = p19_dir / exports_subdir
    exports_dir.mkdir(parents=True, exist_ok=True)
    calib_txt = _build_stratified_imatrix_calib(
        train_rows=train_rows,
        decontam=decontam,
        out_path=work_dir / "p19_imatrix_calib_v3.txt",
        manifest_path=exports_dir / "p19_imatrix_calib_manifest.json",
    )

    bins_dir = work_dir / "llama_bins_sm80"
    llama_env = {**os.environ, "LD_LIBRARY_PATH": f"{bins_dir}:{os.environ.get('LD_LIBRARY_PATH', '')}"}
    imatrix_bin = bins_dir / "llama-imatrix"
    quantize_bin = bins_dir / "llama-quantize"
    imatrix_dat = work_dir / "p19_imatrix_v3.dat"
    if not imatrix_dat.is_file():
        subprocess.run(
            [
                str(imatrix_bin),
                "-m", str(f16_gguf),
                "-f", str(calib_txt),
                "--parse-special",
                "--process-output",
                "-c", "512",
                "--chunks", "160",
                "-ngl", "99",
                "-o", str(imatrix_dat),
            ],
            env=llama_env,
            check=True,
        )
    exp_imatrix = exports_dir / "p19_imatrix.dat"
    tmp_im = exp_imatrix.with_suffix(".dat.tmp")
    shutil.copy2(imatrix_dat, tmp_im)
    tmp_im.replace(exp_imatrix)
    m2.write_sha256_sidecar(exp_imatrix)

    exported: Dict[str, Path] = {}
    for tier in QUANT_TIERS:
        dst = exports_dir / f"Hy-MT3-1.8B-DKApp-P19-{tier}.gguf"
        if m2.verify_sha256_sidecar(dst, min_bytes=1024 * 1024):
            _verify_gguf_bos_eog(dst, llama_dir)
            exported[tier] = dst
            continue
        local_q = work_dir / f"p19_v3_{tier}.gguf"
        if not local_q.is_file():
            cmd = [str(quantize_bin)]
            if tier != "Q8_0":
                cmd.extend(["--imatrix", str(imatrix_dat)])
            cmd.extend([str(f16_gguf), str(local_q), tier])
            subprocess.run(cmd, env=llama_env, check=True)
        _verify_gguf_bos_eog(local_q, llama_dir)
        tmp_dst = dst.with_suffix(".gguf.tmp")
        shutil.copy2(local_q, tmp_dst)
        tmp_dst.replace(dst)
        m2.write_sha256_sidecar(dst)
        exported[tier] = dst
        print(f"[D3 EXPORT] {tier} -> {dst.name}", flush=True)
    return exported


def _run_gguf_batch_eval(
    *,
    gguf_path: Path,
    jni_bin: Path,
    eval_suites: Mapping[str, Sequence[Mapping[str, Any]]],
    work_dir: Path,
    tag: str,
) -> Dict[str, List[str]]:
    in_rows: List[Dict[str, Any]] = []
    index_map: List[Tuple[str, int, str]] = []
    for s_name, s_items in eval_suites.items():
        for idx, it in enumerate(s_items):
            eid = f"{s_name}__{idx}"
            in_rows.append({"id": eid, "prompt": str(it["prompt"])})
            index_map.append((s_name, idx, eid))
    in_p = work_dir / f"d4_in_{tag}.jsonl"
    out_p = work_dir / f"d4_out_{tag}.jsonl"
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
    assert len(out_rows) == len(index_map), f"GGUF output len mismatch: {len(out_rows)} != {len(index_map)}"
    preds_by_suite: Dict[str, List[str]] = {s: [""] * len(items) for s, items in eval_suites.items()}
    for (s_name, idx, exp_id), row in zip(index_map, out_rows):
        if "id" in row:
            assert str(row["id"]) == exp_id, f"GGUF output id mismatch: {row['id']!r} != {exp_id!r}"
        preds_by_suite[s_name][idx] = str(row.get("pred") or row.get("output") or "").strip()
    return preds_by_suite


def _score_metricx_dual_mode(
    eval_suites: Mapping[str, Sequence[Mapping[str, Any]]],
    run_payloads: Mapping[str, Mapping[str, Any]],
) -> Dict[str, Dict[str, List[float]]]:
    import sentencepiece as spm
    import torch
    import p19_m2_c3_ablation_2x2 as c3
    from huggingface_hub import hf_hub_download, snapshot_download
    from safetensors import safe_open
    from transformers import MT5Config, MT5ForConditionalGeneration

    sp_path = hf_hub_download(repo_id=c3.METRICX_TOKENIZER_ID, filename="spiece.model")
    sp = spm.SentencePieceProcessor(model_file=sp_path)

    class _UntiedMT5(MT5ForConditionalGeneration):
        _tied_weights_keys = []

        def tie_weights(self, *args: Any, **kwargs: Any) -> None:
            if hasattr(self, "encoder") and hasattr(self, "shared"):
                self.encoder.embed_tokens.weight = self.shared.weight
            if hasattr(self, "decoder") and hasattr(self, "shared"):
                self.decoder.embed_tokens.weight = self.shared.weight

    cfg = MT5Config.from_pretrained(c3.METRICX_MODEL_ID)
    cfg.tie_word_embeddings = False
    try:
        model = _UntiedMT5.from_pretrained(
            c3.METRICX_MODEL_ID, config=cfg, dtype=torch.bfloat16, device_map="auto", attn_implementation="eager"
        )
    except TypeError:
        model = _UntiedMT5.from_pretrained(
            c3.METRICX_MODEL_ID, config=cfg, torch_dtype=torch.bfloat16, device_map="auto"
        )

    lm_w = model.lm_head.weight
    sh_w = model.shared.weight
    if lm_w.data_ptr() == sh_w.data_ptr() or torch.equal(lm_w[c3.METRICX_SENTINEL_ID].cpu(), sh_w[c3.METRICX_SENTINEL_ID].cpu()):
        snap_dir = Path(snapshot_download(repo_id=c3.METRICX_MODEL_ID, allow_patterns=["*.safetensors", "*.json"]))
        idx_json = snap_dir / "model.safetensors.index.json"
        if idx_json.is_file():
            wmap = json.loads(idx_json.read_text(encoding="utf-8")).get("weight_map", {})
            shard_file = snap_dir / wmap["lm_head.weight"]
        else:
            shard_file = snap_dir / "model.safetensors"
        with safe_open(str(shard_file), framework="pt", device="cpu") as sf:
            raw_lm = sf.get_tensor("lm_head.weight").to(dtype=torch.bfloat16).clone()
        dev = lm_w.device
        new_head = torch.nn.Linear(cfg.d_model, cfg.vocab_size, bias=False, device=dev, dtype=torch.bfloat16)
        new_head.weight.copy_(raw_lm.to(dev))
        model.lm_head = new_head
    model.eval()
    dev = model.shared.weight.device

    def _score_prompts(prompts: Sequence[str]) -> List[float]:
        s_vals: List[float] = []
        with torch.no_grad():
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
                vals = out.logits[:, 0, c3.METRICX_SENTINEL_ID].float().clamp(0.0, 25.0).cpu().tolist()
                s_vals.extend(round(float(v), 4) for v in vals)
        return s_vals

    cal_ref = _score_prompts([
        format_metricx_prompt("Vi ses klokken halv fire i morgen.", "我们明天三点半见。", "我们明天下午三点半见。"),
        format_metricx_prompt("Vi ses klokken halv fire i morgen.", "banana toaster purple 99999", "我们明天下午三点半见。"),
    ])
    cal_qe = _score_prompts([
        format_metricx_prompt("Vi ses klokken halv fire i morgen.", "我们明天三点半见。", None),
        format_metricx_prompt("Vi ses klokken halv fire i morgen.", "banana toaster purple 99999", None),
    ])
    print(f"[D4 METRICX CALIB] ref=({cal_ref[0]:.4f}, {cal_ref[1]:.4f}) qe=({cal_qe[0]:.4f}, {cal_qe[1]:.4f})", flush=True)
    if not (cal_ref[0] < 5.0 and cal_ref[1] > 5.0 and cal_qe[0] < 5.0 and cal_qe[1] > 5.0):
        raise RuntimeError(f"MetricX dual calibration failed: ref={cal_ref}, qe={cal_qe}")

    scores: Dict[str, Dict[str, List[float]]] = {tag: {} for tag in run_payloads}
    for s_name, s_items in eval_suites.items():
        for tag, payload in run_payloads.items():
            hyps = payload["preds_by_suite"][s_name]
            prompts = [
                format_metricx_prompt(
                    str(it.get("clean_src") or it.get("noisy_src") or it.get("src") or ""),
                    str(h),
                    str(it.get("gold_translation") or it.get("ref") or it.get("target") or "") or None,
                )
                for it, h in zip(s_items, hyps)
            ]
            scores[tag][s_name] = _score_prompts(prompts)

    del model
    gc.collect()
    torch.cuda.empty_cache()
    return scores


def _score_comet_ref_only(
    eval_suites: Mapping[str, Sequence[Mapping[str, Any]]],
    run_payloads: Mapping[str, Mapping[str, Any]],
    work_dir: Path,
) -> Dict[str, Dict[str, Dict[str, Any]]]:
    """Hybrid COMET: score ONLY items with non-empty reference so QE items never get empty ref."""
    comet_py = "/content/comet_venv/bin/python"
    if not Path(comet_py).is_file():
        return {}
    in_items: List[Dict[str, Any]] = []
    keys: List[Tuple[str, str, int]] = []
    ref_counts: Dict[str, int] = {}
    for s_name, s_items in eval_suites.items():
        ref_idxs = [
            idx for idx, it in enumerate(s_items)
            if str(it.get("gold_translation") or it.get("ref") or it.get("target") or "").strip()
        ]
        ref_counts[s_name] = len(ref_idxs)
        if not ref_idxs:
            continue
        for tag, payload in run_payloads.items():
            hyps = payload["preds_by_suite"][s_name]
            for idx in ref_idxs:
                it = s_items[idx]
                ref_s = str(it.get("gold_translation") or it.get("ref") or it.get("target") or "").strip()
                src_s = str(it.get("clean_src") or it.get("noisy_src") or it.get("src") or "").strip()
                in_items.append({"src": src_s, "mt": str(hyps[idx]), "ref": ref_s})
                keys.append((tag, s_name, idx))

    if not in_items:
        return {}
    in_p = work_dir / "d4_comet_ref_in.json"
    out_p = work_dir / "d4_comet_ref_out.json"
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

    out: Dict[str, Dict[str, Dict[str, Any]]] = {
        tag: {s: {"comet_n": ref_counts[s], "scores": []} for s in eval_suites}
        for tag in run_payloads
    }
    for (tag, s_name, _), val in zip(keys, flat):
        out[tag][s_name]["scores"].append(float(val))
    return out


def _build_final_report_md(report: Mapping[str, Any], suite_names: Sequence[str]) -> str:
    tier_promotions = report["tier_promotions"]
    summary_by_model = report["summary_by_model_and_suite"]
    holdout_by_tier = report["holdout_by_tier"]
    iq4_compare = report["iq4_nl_vs_iq4_xs"]
    boot_comet = report.get("paired_bootstrap_comet_p19_vs_p8", {})

    md = [
        "# DKApp P19.2 终局盲测与四档量化验收报告\n",
        f"- **Winner**: `{report.get('winner_tag')}` (`alpha_eff={report.get('winner_alpha_eff')}`) | **`PROMOTE_MAIN` (`Q8_0 && Q4_K_M`)**: `{report['promote_main']}`",
        f"- **`p16_wild_real_150_role`**: `{report.get('p16_wild_real_150_role')}` | **`inference_fallback_mode`**: `{report.get('inference_fallback_mode')}`",
        f"- **`train_mix_sha256`**: `{report.get('train_mix_sha256')}`\n",
        "## 各档位独立晋级判定",
        "| Tier | Passed | CleanPure | Real150 | Glossary100 | Floor20 | NumClock40 | Holdout160 | ZH2DA_QL | QuantLoss |",
        "|---|---|---|---|---|---|---|---|---|---|",
    ]
    for tier in QUANT_TIERS:
        tp = tier_promotions[tier]
        g = tp["gates"]
        md.append(
            f"| `{tier}` | `{tp['passed']}` | `{g['clean_pure_ok']}` | `confirm={g['real_confirm_ok']}` | "
            f"`{g['glossary_100_ok']}` | `{g['floor_probe_ok']}` | `{g['num_clock_probe_ok']}` | "
            f"`{g['holdout_160_ok']}` | `{g['zh2da_quant_loss_ok']}` | `{g['quant_loss_ok']}` |"
        )

    md.append("\n## 8 模型 × 11 套件 MetricX 摘要")
    md.append("| Suite | p19_bf16 | p19_Q8_0 | p8_Q8_0 | p19_Q4_K_M | p8_Q4_K_M | p19_IQ4_NL | p19_IQ4_XS | p8_IQ4_XS |")
    md.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|")
    for s_name in suite_names:
        vals = [str(summary_by_model[m][s_name]["metricx_mean"]) for m in ("p19_bf16", "p19_Q8_0", "p8_Q8_0", "p19_Q4_K_M", "p8_Q4_K_M", "p19_IQ4_NL", "p19_IQ4_XS", "p8_IQ4_XS")]
        md.append(f"| `{s_name}` | " + " | ".join(vals) + " |")

    md.append("\n## `holdout_160` 分档表现（原始 P8 口径 vs 对称规范化，裸模 vs 端到端预归一化）")
    md.append("| Tier | sacrebleu_noleak_chrf | p82_mod_noleak_chrf | asr_raw/norm (Bare) | asr_raw/norm (E2E) | zero_chatter_rate | ΔchrF++ vs P8 [CI95] |")
    md.append("|---|---:|---:|---:|---:|---:|---|")
    for tier in QUANT_TIERS:
        ho = holdout_by_tier[tier]
        asr_raw = ho.get("asr_spoken_raw_pct", "-")
        asr_norm = ho.get("asr_spoken_norm_pct", "-")
        e2e_raw = ho.get("e2e", {}).get("asr_spoken_raw_pct", "-")
        e2e_norm = ho.get("e2e", {}).get("asr_spoken_norm_pct", "-")
        ci = ho["noleak_chrf_ci_vs_p8"]
        md.append(
            f"| `{tier}` | {ho['sacrebleu_noleak_chrf']} | {ho['p82_mod_noleak_chrf']} | {asr_raw}/{asr_norm} | {e2e_raw}/{e2e_norm} | "
            f"{ho['zero_chatter_rate']} | {ci['mean_delta']:+.4f} [{ci['ci95_lo']:+.4f}, {ci['ci95_hi']:+.4f}] |"
        )

    nl_b = int(iq4_compare["gguf_bytes"]["p19_IQ4_NL"])
    xs_b = int(iq4_compare["gguf_bytes"]["p19_IQ4_XS"])
    md.append("\n## `IQ4_NL vs IQ4_XS` 体积与各套件 MetricX 对比")
    md.append(f"- **GGUF 体积**：`p19_IQ4_NL` = `{nl_b}` bytes (`{nl_b / (1024**2):.2f} MB`) vs `p19_IQ4_XS` = `{xs_b}` bytes (`{xs_b / (1024**2):.2f} MB`)")
    md.append("| Suite | p19_IQ4_NL MX | p19_IQ4_XS MX | Δ (NL - XS) |")
    md.append("|---|---:|---:|---:|")
    for s_name in suite_names:
        row_iq = iq4_compare["suites"][s_name]
        md.append(f"| `{s_name}` | {row_iq['p19_IQ4_NL_mx']} | {row_iq['p19_IQ4_XS_mx']} | {row_iq['delta_NL_minus_XS']:+.4f} |")

    md.append("\n## COMET Paired Bootstrap CI (P19 vs P8, 正为优)")
    md.append("| Tier | clean_pure | p11_aligned | p16_wild_real_150 | p19_eval_zh2da_flores |")
    md.append("|---|---|---|---|---|")
    for tier in QUANT_TIERS:
        tc = boot_comet.get(tier, {})
        cells = []
        for s_k in ("clean_pure", "p11_aligned", "p16_wild_real_150", "p19_eval_zh2da_flores"):
            if s_k in tc:
                c = tc[s_k]
                cells.append(f"{c['mean_delta']:+.4f} [{c['ci95_lo']:+.4f}, {c['ci95_hi']:+.4f}]")
            else:
                cells.append("N/A")
        md.append(f"| `{tier}` | " + " | ".join(cells) + " |")
    return "\n".join(md) + "\n"


def run_stage_d3_d4(args: argparse.Namespace) -> Dict[str, Any]:
    import torch
    import p19_m2_c3_ablation_2x2 as c3
    import p19_m3_d1_d2_train_select as d12
    from transformers import AutoModelForCausalLM, AutoTokenizer

    repo_root = Path(args.repo_root).resolve()
    p19_dir = Path(args.p19_dir)
    p18_dir = Path(args.p18_dir)
    p82_dir = Path(args.p82_dir)
    p15_dir = Path(args.p15_dir)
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

    sel_path = Path(args.d2_selection) if args.d2_selection else (p19_dir / "m3_d2_v3" / "m3_d2_v3_checkpoint_selection.json")
    if not m2.verify_sha256_sidecar(sel_path):
        raise RuntimeError(f"Missing or invalid SHA-256 sidecar for {sel_path}")
    sel = json.loads(sel_path.read_text(encoding="utf-8"))
    if sel.get("pre_gate_passed") is not True:
        raise RuntimeError("D2 pre_gate_passed is not True; aborting D3/D4!")

    train_mix_path = p19_dir / "p19_train_mix.jsonl"
    if not m2.verify_sha256_sidecar(train_mix_path):
        raise RuntimeError(f"Missing or invalid SHA-256 sidecar for {train_mix_path}")
    train_mix_sha = m2.compute_sha256(train_mix_path)
    if str(sel.get("train_mix_sha256") or "") != train_mix_sha:
        raise RuntimeError("train_mix_sha256 mismatch between D2 selection and p19_train_mix.jsonl!")

    all_train = m2.load_jsonl_safe(train_mix_path)
    winner_ckpt = Path(sel["winner_ckpt"])
    winner_ckpt_sha = str(sel.get("winner_ckpt_sha256") or m2.compute_sha256(winner_ckpt))
    alpha_eff = float(sel["winner_alpha_eff"])

    p82_mod = _load_p82_module_verified(p82_dir)
    seen_keys = set(json.loads((p82_dir / "p8_2_baseline_seen_keys.json").read_text(encoding="utf-8")))
    p8_ggufs = _stage_and_verify_p8_baselines(work_dir, p8_dir)

    # Load all 11 suites (single unseal of p16_wild_real_150)
    lex_conn = sqlite3.connect(f"file:{lexicon_db.resolve()}?mode=ro", uri=True)
    try:
        with p19c.open_sqlite_exonym_lookup(core_db) as exo_lookup:
            def _prompt_for_eval(src: str, tl: str) -> str:
                if tl == "中文":
                    lm = p19c.load_sqlite_lemma_map(lex_conn, p19c.tokenize_lower(src))
                    eff = p19c.select_glossary_and_exonyms(src, [], "中文", lemma_map=lm, exonym_lookup_fn=exo_lookup)
                    return mtf.build_hymt3_prompt(src, "中文", [list(x) for x in eff])
                return mtf.build_hymt3_prompt(src, tl, [])

            real_150 = m2.load_jsonl_safe(p18_dir / "p16_wild_real_150.jsonl")
            real_150_otsl: List[Dict[str, Any]] = []
            for it in real_150:
                src_raw = str(it.get("noisy_src") or it.get("clean_src") or "")
                tl = str(it.get("target_lang") or "中文")
                it["input_src"] = src_raw
                it["prompt"] = mtf.build_hymt3_prompt(src_raw, tl, [])
                it_c = dict(it)
                src_cln = p16c.clean_vlm_ocr_text(src_raw)
                it_c["input_src"] = src_cln
                it_c["prompt"] = _prompt_for_eval(src_cln, tl)
                real_150_otsl.append(it_c)

            clean_pure = m2.load_jsonl_safe(p82_dir / "p8_2_eval_clean_pure.jsonl")
            for it in clean_pure:
                s = str(it.get("clean_src") or "")
                it["input_src"] = s
                it["prompt"] = mtf.build_hymt3_prompt(s, str(it.get("target_lang") or "中文"), [])

            p11_aligned = m2.load_jsonl_safe(p82_dir / "p8_2_eval_p11_aligned.jsonl")
            for it in p11_aligned:
                s = str(it.get("noisy_src") or it.get("clean_src") or "")
                it["input_src"] = s
                it["prompt"] = _prompt_for_eval(s, str(it.get("target_lang") or "中文"))

            dev17 = m2.load_jsonl_safe(p18_dir / "p16_wild_dev_17.jsonl")
            for it in dev17:
                s = str(it.get("noisy_src") or it.get("clean_src") or "")
                it["input_src"] = s
                it["prompt"] = _prompt_for_eval(s, str(it.get("target_lang") or "中文"))

            p12_wild = m2.load_jsonl_safe(p15_dir / "a100_p15_eval_p12_wild.jsonl")
            for it in p12_wild:
                s = str(it.get("noisy_src") or it.get("clean_src") or "")
                it["input_src"] = s
                it["prompt"] = _prompt_for_eval(s, str(it.get("target_lang") or "中文"))

            holdout_raw = json.loads((p82_dir / "p8_2_holdout_160.json").read_text(encoding="utf-8"))
            holdout_160 = mtf.fix_holdout_glossary_track(holdout_raw)
            for it in holdout_160:
                s = str(it.get("src") or it.get("clean_src") or "")
                it["input_src"] = s
                if not it.get("prompt"):
                    gl = it.get("glossary") or []
                    it["prompt"] = mtf.build_hymt3_prompt(s, str(it.get("target_lang") or "中文"), gl)
    finally:
        lex_conn.close()

    gl_100 = json.loads((repo_root / "p19_eval_sets" / "p19_glossary_eval_100.json").read_text(encoding="utf-8"))
    for it in gl_100:
        it["input_src"] = str(it.get("src") or "")
    floor_20 = m2.load_jsonl_safe(repo_root / "p19_eval_sets" / "p19_floor_probe.jsonl")
    for it in floor_20:
        it["input_src"] = str(it.get("src") or "")
    nc_40 = m2.load_jsonl_safe(repo_root / "p19_eval_sets" / "p19_num_clock_probe.jsonl")
    for it in nc_40:
        it["input_src"] = str(it.get("src") or "")
    zh2da_40 = m2.load_jsonl_safe(p19_dir / "p19_eval_zh2da_flores.jsonl")
    for it in zh2da_40:
        it["input_src"] = str(it.get("src") or it.get("clean_src") or "")

    eval_suites: Dict[str, List[Dict[str, Any]]] = {
        "p16_wild_real_150": real_150,
        "p16_wild_real_150_otsl_clean": real_150_otsl,
        "clean_pure": clean_pure,
        "p11_aligned": p11_aligned,
        "p16_wild_dev_17": dev17,
        "p12_wild": p12_wild,
        "holdout_160": holdout_160,
        "p19_glossary_eval_100": gl_100,
        "p19_floor_probe": floor_20,
        "p19_num_clock_probe": nc_40,
        "p19_eval_zh2da_flores": zh2da_40,
    }
    for s_name, s_items in eval_suites.items():
        assert len(s_items) > 0, f"Eval suite {s_name} is empty!"

    decontam = m2.DecontaminationIndex(jaccard_max=0.50, phash_max_dist=10)
    for s_items in eval_suites.values():
        for it in s_items:
            for k in ("input_src", "clean_src", "noisy_src", "src", "gold_translation", "target"):
                v = str(it.get(k) or "").strip()
                if v:
                    decontam.add_text(v)
    for vf in ("p19_internal_val_multiline.jsonl", "p19_internal_val_clean_50.jsonl", "p19_eval_zh2da_flores.jsonl"):
        vp = p19_dir / vf
        if vp.is_file():
            for it in m2.load_jsonl_safe(vp):
                for k in ("noisy_src", "clean_src", "src", "gold_translation"):
                    v = str(it.get(k) or "").strip()
                    if v:
                        decontam.add_text(v)

    exported_ggufs = run_stage_d3(
        repo_root=repo_root,
        p19_dir=p19_dir,
        work_dir=work_dir,
        winner_ckpt=winner_ckpt,
        winner_ckpt_sha256=winner_ckpt_sha,
        alpha_eff=alpha_eff,
        train_rows=all_train,
        decontam=decontam,
        exports_subdir=str(args.exports_subdir),
    )

    d4_dir = p19_dir / str(args.report_subdir)
    d4_dir.mkdir(parents=True, exist_ok=True)
    run_payloads: Dict[str, Dict[str, Any]] = {}

    bf16_path = d4_dir / "preds_p19_bf16.json"
    if m2.verify_sha256_sidecar(bf16_path, min_bytes=512):
        cached_bf16 = json.loads(bf16_path.read_text(encoding="utf-8"))
        if (
            str(cached_bf16.get("winner_ckpt_sha256") or "") == winner_ckpt_sha
            and float(cached_bf16.get("alpha_eff", -1.0)) == alpha_eff
            and set(eval_suites.keys()).issubset(set(cached_bf16.get("preds_by_suite", {}).keys()))
        ):
            run_payloads["p19_bf16"] = cached_bf16

    if "p19_bf16" not in run_payloads:
        d2_preds_p = Path(sel["winner_preds_path"])
        d2_cached = json.loads(d2_preds_p.read_text(encoding="utf-8")) if d2_preds_p.is_file() else {}
        bf16_fb_mode = str(d2_cached.get("inference_fallback_mode") or "cached_d2")
        preds_bf16: Dict[str, List[str]] = {}
        remaining_suites: Dict[str, List[Dict[str, Any]]] = {}
        for s_name, s_items in eval_suites.items():
            if s_name in d2_cached.get("preds_by_suite", {}):
                preds_bf16[s_name] = list(d2_cached["preds_by_suite"][s_name])
            else:
                remaining_suites[s_name] = s_items

        base_dir = work_dir / "hy_mt3_1p8b_base"
        if not base_dir.is_dir():
            base_dir = Path("/content/dkapp_p18_work/hy_mt3_1p8b_base")
        if remaining_suites:
            tokenizer = AutoTokenizer.from_pretrained(str(base_dir))
            try:
                model = AutoModelForCausalLM.from_pretrained(str(base_dir), dtype=torch.bfloat16, device_map="cuda")
            except TypeError:
                model = AutoModelForCausalLM.from_pretrained(str(base_dir), torch_dtype=torch.bfloat16, device_map="cuda")
            c3._inject_lora(model, r=64, alpha=alpha_eff, dropout=0.10)
            ckpt = torch.load(str(winner_ckpt), map_location="cpu", weights_only=False)
            d12._load_lora_state_dict(model, ckpt["lora_state_dict"])
            model.eval()
            for s_name, s_items in remaining_suites.items():
                prompts = [str(it["prompt"]) for it in s_items]
                preds, _ = c3._generate_bf16_with_leftpad_gate(
                    model, tokenizer, prompts, batch_size=16, max_new_tokens=384,
                    use_llamacpp_penalty=True, force_bs1=True,
                )
                preds_bf16[s_name] = preds
            bf16_fb_mode = "strict_bs1"
            del model
            gc.collect()
            torch.cuda.empty_cache()
        run_payloads["p19_bf16"] = {
            "tag": "p19_bf16",
            "winner_ckpt_sha256": winner_ckpt_sha,
            "alpha_eff": alpha_eff,
            "inference_fallback_mode": bf16_fb_mode,
            "preds_by_suite": preds_bf16,
        }
        m2.atomic_write_json(bf16_path, run_payloads["p19_bf16"], write_sha256=True)

    jni_bin = work_dir / "p18_jni_batch_eval_build" / "p18_jni_batch_eval"
    gguf_models: List[Tuple[str, Path]] = [(f"p19_{t}", exported_ggufs[t]) for t in QUANT_TIERS]
    gguf_models.extend((f"p8_{t}", p8_ggufs[t]) for t in ("Q8_0", "Q4_K_M", "IQ4_XS"))

    for m_tag, m_gguf in gguf_models:
        out_p = d4_dir / f"preds_{m_tag}.json"
        m_sha = m2.compute_sha256(m_gguf)
        if m2.verify_sha256_sidecar(out_p, min_bytes=512):
            cached = json.loads(out_p.read_text(encoding="utf-8"))
            if (
                str(cached.get("gguf_sha256") or "") == m_sha
                and set(eval_suites.keys()).issubset(set(cached.get("preds_by_suite", {}).keys()))
            ):
                run_payloads[m_tag] = cached
                continue
        preds_map = _run_gguf_batch_eval(
            gguf_path=m_gguf, jni_bin=jni_bin, eval_suites=eval_suites, work_dir=work_dir, tag=m_tag
        )
        run_payloads[m_tag] = {"tag": m_tag, "gguf": str(m_gguf), "gguf_sha256": m_sha, "preds_by_suite": preds_map}
        m2.atomic_write_json(out_p, run_payloads[m_tag], write_sha256=True)

    mx_scores = _score_metricx_dual_mode(eval_suites, run_payloads)
    comet_info = _score_comet_ref_only(eval_suites, run_payloads, work_dir)

    def _val_basic(s: str, h: str, tl: str) -> bool:
        return bool(str(h or "").strip()) and not m2.has_degenerate_repetition(h)

    summary_by_model: Dict[str, Dict[str, Any]] = {tag: {} for tag in run_payloads}
    for s_name, s_items in eval_suites.items():
        for tag in run_payloads:
            hyps = run_payloads[tag]["preds_by_suite"][s_name]
            mx = mx_scores[tag][s_name]
            cm_entry = comet_info.get(tag, {}).get(s_name, {})
            cm_scores = cm_entry.get("scores", [])
            rule_ok = sum(
                1 for it, h in zip(s_items, hyps)
                if p18c.p19_rule_pass(_val_basic, str(it["input_src"]), h, str(it.get("target_lang") or "中文"))
            )
            entry: Dict[str, Any] = {
                "n": len(s_items),
                "metricx_mean": round(float(np.mean(mx)), 4),
                "comet_mean": round(float(np.mean(cm_scores)), 4) if cm_scores else None,
                "comet_n": int(cm_entry.get("comet_n", 0)),
                "p19_rule_pass_rate": round(rule_ok / float(len(s_items)), 4),
            }
            if s_name in ("p16_wild_real_150", "p16_wild_real_150_otsl_clean", "p16_wild_dev_17"):
                early_eos = 0
                for it, h in zip(s_items, hyps):
                    if "\n" in str(it["input_src"]):
                        det = p18c.evaluate_p19_rule_detail(_val_basic, str(it["input_src"]), h, str(it.get("target_lang") or "中文"))
                        if any(r.startswith("multiline_") for r in det["reasons"]):
                            early_eos += 1
                entry["multiline_early_eos_count"] = early_eos
            if s_name == "p19_glossary_eval_100":
                gl_res = mtf.score_glossary_track(s_items, hyps, gate_threshold=0.95)
                entry["strict_acc"] = gl_res["strict_rate"]
                entry["lenient_acc"] = gl_res["lenient_rate"]
                entry["strict_hits"] = int(round(gl_res["strict_rate"] * len(s_items)))
            if s_name == "p19_floor_probe":
                fl_res = p19c.score_floor_probe(s_items, hyps)
                entry["floor_acc"] = fl_res["accuracy"]
            if s_name == "p19_num_clock_probe":
                nc_res = p19c.score_num_clock_probe(s_items, hyps)
                entry["num_clock_acc"] = nc_res["accuracy"]
                entry["num_clock_by_cat"] = nc_res["by_category"]
            summary_by_model[tag][s_name] = entry

    bootstrap_vs_p8: Dict[str, Dict[str, Any]] = {}
    bootstrap_comet_vs_p8: Dict[str, Dict[str, Any]] = {}
    holdout_by_tier: Dict[str, Dict[str, Any]] = {}
    bf16_ho_hyps = run_payloads["p19_bf16"]["preds_by_suite"]["holdout_160"]
    for tier in QUANT_TIERS:
        p8_tier = "IQ4_XS" if tier == "IQ4_NL" else tier
        bootstrap_vs_p8[tier] = {
            s_name: p18c.paired_bootstrap_ci(
                mx_scores[f"p19_{tier}"][s_name],
                mx_scores[f"p8_{p8_tier}"][s_name],
                n_resamples=1000,
                seed=20261218,
                higher_is_better=False,
            )
            for s_name in eval_suites
        }
        bootstrap_comet_vs_p8[tier] = {}
        for s_name in eval_suites:
            c19 = comet_info.get(f"p19_{tier}", {}).get(s_name, {}).get("scores", [])
            cp8 = comet_info.get(f"p8_{p8_tier}", {}).get(s_name, {}).get("scores", [])
            if c19 and cp8 and len(c19) == len(cp8):
                bootstrap_comet_vs_p8[tier][s_name] = p18c.paired_bootstrap_ci(
                    c19, cp8, n_resamples=1000, seed=20261218, higher_is_better=True
                )
        ho_e2e_preds = run_payloads[f"p19_{tier}"]["preds_by_suite"].get("holdout_160_e2e")
        holdout_by_tier[tier] = score_holdout_160_suite(
            holdout_items=holdout_160,
            tier_hyps=run_payloads[f"p19_{tier}"]["preds_by_suite"]["holdout_160"],
            bf16_hyps=bf16_ho_hyps,
            p8_hyps=run_payloads[f"p8_{p8_tier}"]["preds_by_suite"]["holdout_160"],
            seen_keys=seen_keys,
            p82_mod=p82_mod,
            label=f"p19_{tier}",
            e2e_hyps=ho_e2e_preds,
        )

    tier_promotions: Dict[str, Any] = {}
    for tier in QUANT_TIERS:
        p8_tier = "IQ4_XS" if tier == "IQ4_NL" else tier
        tier_promotions[tier] = evaluate_tier_promotion(
            tier=tier,
            p19_tier_summary=summary_by_model[f"p19_{tier}"],
            p8_tier_summary=summary_by_model[f"p8_{p8_tier}"],
            p19_bf16_summary=summary_by_model["p19_bf16"],
            bootstrap_vs_p8=bootstrap_vs_p8[tier],
            holdout_res=holdout_by_tier[tier],
            p8_q4km_summary=summary_by_model.get("p8_Q4_K_M"),
            bootstrap_comet_vs_p8=bootstrap_comet_vs_p8.get(tier),
        )
    promote_main = bool(tier_promotions["Q8_0"]["passed"] and tier_promotions["Q4_K_M"]["passed"])

    iq4_compare = {
        "gguf_bytes": {
            "p19_IQ4_NL": exported_ggufs["IQ4_NL"].stat().st_size,
            "p19_IQ4_XS": exported_ggufs["IQ4_XS"].stat().st_size,
        },
        "suites": {
            s_name: {
                "p19_IQ4_NL_mx": summary_by_model["p19_IQ4_NL"][s_name]["metricx_mean"],
                "p19_IQ4_XS_mx": summary_by_model["p19_IQ4_XS"][s_name]["metricx_mean"],
                "delta_NL_minus_XS": round(
                    summary_by_model["p19_IQ4_NL"][s_name]["metricx_mean"]
                    - summary_by_model["p19_IQ4_XS"][s_name]["metricx_mean"],
                    4,
                ),
            }
            for s_name in eval_suites
        },
    }

    report = {
        "train_mix_sha256": train_mix_sha,
        "winner_tag": sel.get("winner_tag"),
        "winner_ckpt_sha256": winner_ckpt_sha,
        "winner_alpha_eff": alpha_eff,
        "p16_wild_real_150_role": "post_unseal_confirmation",
        "inference_fallback_mode": run_payloads["p19_bf16"].get("inference_fallback_mode", bf16_fb_mode),
        "promote_main": promote_main,
        "tier_promotions": tier_promotions,
        "holdout_by_tier": holdout_by_tier,
        "iq4_nl_vs_iq4_xs": iq4_compare,
        "summary_by_model_and_suite": summary_by_model,
        "paired_bootstrap_p19_vs_p8": bootstrap_vs_p8,
        "paired_bootstrap_comet_p19_vs_p8": bootstrap_comet_vs_p8,
    }
    m2.atomic_write_json(d4_dir / "m3_final_eval_report.json", report, write_sha256=True)
    m2.atomic_write_json(
        d4_dir / "m3_per_item_preds_and_scores.json",
        {"run_payloads": run_payloads, "metricx_scores": mx_scores, "comet_info": comet_info},
        write_sha256=True,
    )
    md_text = _build_final_report_md(report, list(eval_suites.keys()))
    m2.atomic_write_bytes(d4_dir / "m3_final_eval_report.md", md_text.encode("utf-8"), write_sha256=True)
    print(f"[D4 DONE] PROMOTE_MAIN={promote_main}", flush=True)
    return report


def main(argv: Optional[Sequence[str]] = None) -> int:
    ap = argparse.ArgumentParser(description="P19.2 Stage D3 & D4: GGUF Export & 8-Model Blind Eval")
    ap.add_argument("--repo-root", default="/content/DKApp")
    ap.add_argument("--p19-dir", default="/content/drive/MyDrive/dkapp_p19_surgical")
    ap.add_argument("--p18-dir", default="/content/drive/MyDrive/dkapp_p18_surgical")
    ap.add_argument("--p82-dir", default="/content/drive/MyDrive/dkapp_p8_2_surgical")
    ap.add_argument("--p15-dir", default="/content/drive/MyDrive/dkapp_p14_p15_sync")
    ap.add_argument("--p8-dir", default="/content/drive/MyDrive/dkapp_p8_hymt3_denmark")
    ap.add_argument("--d2-selection", default="")
    ap.add_argument("--exports-subdir", default="exports_v3")
    ap.add_argument("--report-subdir", default="m3_final_v3")
    ap.add_argument("--work-dir", default="/content/p19_work")
    args = ap.parse_args(argv)
    run_stage_d3_d4(args)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
