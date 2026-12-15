#!/usr/bin/env python3
"""
DKApp Milestone P18 Shared Pure Logic, Pinned Hashes & Statistical Gate Helpers.

All constants and gates follow the locked P18 Phase 1-4 specification:
  - Dual-device verified P14 `.emb` (`6,658,924 B`, `b38866a6ff2b...`) and `.db` (`c6f234ad...`).
  - Read-only `dkapp_p8_2_g4_surgical.py` SHA-256 lock (`b9ed1b6b...`).
  - Single-cast FP32 LoRA soup mixing (`alpha * delta_p81 + (1 - alpha) * delta_p82`).
  - Deterministic Paired Bootstrap (`B=1000, seed=20261218`) for MetricX, COMET, and chrF++.
  - Lenient glossary >= 95% primary gate in Phase 4a & 4b, with strict <= 1 drop quant-loss check.
  - Same-tier promotion (`PROMOTE_MAIN` & `PROMOTE_IQ4`) plus observation-only `IQ4_NL`.
"""

from __future__ import annotations

import hashlib
import json
import os
import random
import re
import sqlite3
from pathlib import Path
from typing import Any, Callable, Dict, Iterable, List, Mapping, Optional, Sequence, Set, Tuple

import numpy as np

# ---------------------------------------------------------------------------
# Pinned Immutable Asset Checksums & Constants
# ---------------------------------------------------------------------------

P82_SCRIPT_SHA256 = "b9ed1b6b2485688db327c32a2847cf50d187ed43fa0459f0dae7ce95b7bdf866"

P14_LEXICON_DB_BYTES = 198_922_240
P14_LEXICON_DB_SHA256 = "c6f234ad67452ca8a70aa77a759f32ba7a1a3b84e333e900917e3077c9d6023c"
P14_LEXICON_DB_SHA256_PREFIX = "c6f234ad"

P14_EMB_BYTES = 6_658_924
P14_EMB_SHA256 = "b38866a6ff2bb17a07631027236172d0ae2409e3cd5f1612bff0fb64ccc30372"

P4_AUX_DB_BYTES = 671_744
P4_AUX_DB_SHA256 = "c0b205321d5cc234cacefddcbd294921f10417ac616278d06484b06e8e761da9"

P8_ONLINE_BASELINE_MANIFEST: Dict[str, Dict[str, Any]] = {
    "Q8_0": {
        "filename": "Hy-MT3-1.8B-DKApp-Q8_0.gguf",
        "bytes": 1_908_529_824,
        "sha256": "733c30887d6d71105b934626d52a0842b785f81e01b52a319248da1937a9d822",
    },
    "Q4_K_M": {
        "filename": "Hy-MT3-1.8B-DKApp-Q4_K_M.gguf",
        "bytes": 1_133_082_048,
        "sha256": "f040a4646a2810347625e55d818716c4a3f373fd5d3e0a30b439041a237e1696",
    },
    "IQ4_XS": {
        "filename": "Hy-MT3-1.8B-DKApp-IQ4_XS.gguf",
        "bytes": 1_033_860_544,
        "sha256": "efca89dd1e79419f3a143bdf46050d42bbad788ea9e3372f38b241f8df29499e",
    },
}

ALPHA_GRID: Tuple[float, ...] = (0.00, 0.25, 0.35, 0.50, 0.65, 0.75, 1.00)
BOOTSTRAP_RESAMPLES = 1000
BOOTSTRAP_SEED = 20261218

P17_MT_EVAL_FIXES_SHA256 = "8b2535d97e86df10b62b0e9aece99dd78d4b521f8378a74ea5bc9a665eea69ee"

FROZEN_LENIENT_SYNONYMS: Dict[str, List[str]] = {
    "一点儿也不": ["一点儿也不", "一点也不"],
    "切腹自杀": ["切腹自杀", "切腹"],
    "因此": ["因此", "所以"],
    "强迫性思维": ["强迫性思维", "强迫思维", "强迫观念"],
    "通用语": ["通用语", "通用语言"],
    "否认": ["否认"],
}

GLOSSARY_LENIENT_GATE = 0.95
MAX_STRICT_GLOSSARY_DROP_VS_P82 = 1
MAX_STRICT_GLOSSARY_DROP_VS_BF16 = 1

QUANT_LOSS_THRESHOLDS: Dict[str, Dict[str, float]] = {
    "Q8_0": {"mean_max": 0.05, "ci95_hi_max": 0.10},
    "Q4_K_M": {"mean_max": 0.15, "ci95_hi_max": 0.25},
    "IQ4_XS": {"mean_max": 0.35, "ci95_hi_max": 0.50},
}

EXPORT_PROMOTION_TIERS: Tuple[str, ...] = ("Q8_0", "Q4_K_M", "IQ4_XS")
EXPORT_OBSERVATION_TIERS: Tuple[str, ...] = ("IQ4_NL",)

COMET_MODEL_ID = "Unbabel/wmt22-comet-da"
PREFERRED_GEMINI_STABLE_MODELS: Tuple[str, ...] = (
    "gemini-4-hydrogen",
    "gemini-4-neon",
    "gemini-3.8-flash",
    "gemini-2.5-pro",
    "gemini-2.5-flash",
)

P8_LEAK_ANNOTATION = (
    "基线 P8 存在训练集泄漏（holdout 37 道单术语题中 35 道原文在 p8_2_baseline_seen_keys.json 内）"
)

_DANISH_SECTION_CODES = frozenset({"DK", "DA"})
_FOREIGN_SECTION_CODES = frozenset({"FI", "SE", "NO", "DE", "NL", "PL", "CZ", "HR", "GB", "UK", "FR", "ES", "IT"})
_ALL_SECTION_CODES = _DANISH_SECTION_CODES | _FOREIGN_SECTION_CODES
_SECTION_LINE_RE = re.compile(r"^\s*((?:[A-Z]{2})(?:[\s/]+[A-Z]{2})*)(?:[\s:]+(.*))?$")
_NUMBER_TOKEN_RE = re.compile(r"\d+(?:[.,]\d+)?")

_CJK_RE = re.compile(r"[\u4e00-\u9fff]")
_LATIN_RE = re.compile(r"[A-Za-zÆØÅæøåÄÖÜäöüß]")
_OTSL_LOOP_TAIL_RE = re.compile(
    r"(?:>?\s*(?:</?(?:fcel|ecel|lcel|ucel|xcel|ched|rhed|srow|otsl)>|<nl>|><)){4,}(?:\s*<[^>]*>|\s*<[a-z]{0,6}|\s*>)?\s*$",
    re.IGNORECASE,
)
_OTSL_CELL_TAG_RE = re.compile(r"</?(?:fcel|ecel|lcel|ucel|xcel|ched|rhed|srow|otsl)>", re.IGNORECASE)
_OTSL_NL_RE = re.compile(r"<nl>", re.IGNORECASE)
_OTSL_GLUED_GT_BEFORE_LT_NUM_RE = re.compile(r"(?<=[A-Za-zÆØÅæøå])>(?=<\s*\d)")
_OTSL_STRAY_GTLT_RE = re.compile(r"><(?!\s*\d)")
_DANISH_FLOOR_SAL_RE = re.compile(r"\b(\d+)\.\s*sal\b", re.IGNORECASE)
_DANISH_THOUSANDS_RE = re.compile(r"(?<!\d)(\d{1,3}(?:\.\d{3})+)(?!\d|[.,]\d)")
_SINGLE_DIGIT_ZH = {
    "0": ("零", "0"),
    "1": ("一", "1", "one"),
    "2": ("二", "两", "2", "two"),
    "3": ("三", "3", "three"),
    "4": ("四", "4", "four"),
    "5": ("五", "5", "five"),
    "6": ("六", "6", "six"),
    "7": ("七", "7", "seven"),
    "8": ("八", "8", "eight"),
    "9": ("九", "9", "nine"),
}
EN_COPY_JACCARD_MAX = 0.80
EN_COPY_MIN_SRC_CHARS = 30
VERIFIER_GOLD_RULE_PASS_MIN = 0.98
VERIFIER_COPY_FAIL_MIN = 0.95
VERIFIER_MX_COPY_MARGIN = 1.0
VERIFIER_MX_COPY_ORDER_MIN = 0.95
VERIFIER_MX_TRUNC_ORDER_MIN = 0.90
VERIFIER_PRIMARY_SUITES: Tuple[str, ...] = (
    "clean_pure",
    "p11_aligned",
    "p11_aligned_clean_src",
    "p16_wild_real_150",
)


# ---------------------------------------------------------------------------
# Checksum & Integrity Helpers
# ---------------------------------------------------------------------------

def compute_file_sha256(path: Path, chunk_bytes: int = 4 * 1024 * 1024) -> str:
    """Compute lowercase SHA-256 hex digest of a file without loading all bytes into RAM."""
    h = hashlib.sha256()
    with open(path, "rb") as rf:
        while True:
            blk = rf.read(chunk_bytes)
            if not blk:
                break
            h.update(blk)
    return h.hexdigest().lower()


def verify_file_sha256(
    path: Path,
    expected: str,
    *,
    prefix_only: bool = False,
    expected_bytes: Optional[int] = None,
) -> str:
    """Assert file exists, matches expected byte size (if given) and SHA-256."""
    if not path.is_file():
        raise RuntimeError(f"Required file missing: {path}")
    actual_bytes = path.stat().st_size
    if expected_bytes is not None and actual_bytes != expected_bytes:
        raise RuntimeError(
            f"Byte size mismatch for {path.name}: got {actual_bytes}, expected {expected_bytes}"
        )
    actual = compute_file_sha256(path)
    exp = expected.strip().lower()
    ok = actual.startswith(exp) if prefix_only else (actual == exp)
    if not ok:
        raise RuntimeError(f"SHA-256 mismatch for {path.name}: got {actual}, expected {exp}")
    return actual


# ---------------------------------------------------------------------------
# FP32 Exact LoRA Soup Mixing (PyTorch + NumPy Reference)
# ---------------------------------------------------------------------------

def mix_lora_weights_fp32_numpy(
    base_w: np.ndarray,
    a1: np.ndarray,
    b1: np.ndarray,
    s1: float,
    a2: np.ndarray,
    b2: np.ndarray,
    s2: float,
    alpha: float,
) -> np.ndarray:
    """Exact single-accumulation FP32 weight soup reference: W + alpha*s1*(B1@A1) + (1-alpha)*s2*(B2@A2)."""
    w = np.array(base_w, dtype=np.float32, copy=True)
    if alpha > 0.0:
        w += (float(alpha) * float(s1)) * (b1.astype(np.float32) @ a1.astype(np.float32))
    if alpha < 1.0:
        w += (float(1.0 - alpha) * float(s2)) * (b2.astype(np.float32) @ a2.astype(np.float32))
    return w


def load_lora_ab_fp32(ckpt_path: Path, expected_r: int = 64) -> Dict[str, Tuple[Any, Any, float]]:
    """Load LoRA A/B tensors in FP32 without pre-casting deltas to BF16."""
    import torch

    payload = torch.load(str(ckpt_path), map_location="cpu", weights_only=False)
    state: Dict[str, Any] = payload["lora_state"]
    prefixes = sorted({k[: -len(".lora_A")] for k in state if k.endswith(".lora_A")})
    if not prefixes:
        raise RuntimeError(f"No .lora_A tensors found in {ckpt_path}")
    out: Dict[str, Tuple[Any, Any, float]] = {}
    for pref in prefixes:
        a = state[f"{pref}.lora_A"].float()
        b = state[f"{pref}.lora_B"].float()
        r = int(a.shape[0])
        if r != expected_r:
            raise RuntimeError(f"Unexpected LoRA rank {r} (expected {expected_r}) in {ckpt_path.name}:{pref}")
        scale = float(2 * r) / float(r)
        out[f"{pref}.weight"] = (a, b, scale)
    return out


def apply_soup_alpha_inplace(
    model: Any,
    base_weights_cpu: Dict[str, Any],
    lora_p81: Mapping[str, Tuple[Any, Any, float]],
    lora_p82: Mapping[str, Tuple[Any, Any, float]],
    alpha: float,
) -> None:
    """Accumulate `alpha * P8.1 + (1 - alpha) * P8.2` in FP32 and cast once to BF16 in-place."""
    import torch

    if set(lora_p81.keys()) != set(lora_p82.keys()):
        raise RuntimeError("P8.1 and P8.2 LoRA target key mismatch!")
    param_map = dict(model.named_parameters())
    with torch.no_grad():
        for k_w, (a1, b1, s1) in lora_p81.items():
            a2, b2, s2 = lora_p82[k_w]
            p = param_map[k_w]
            dev = p.device
            w = base_weights_cpu[k_w].to(dev, dtype=torch.float32)
            if alpha > 0.0:
                w.addmm_(b1.to(dev), a1.to(dev), beta=1.0, alpha=float(alpha) * float(s1))
            if alpha < 1.0:
                w.addmm_(b2.to(dev), a2.to(dev), beta=1.0, alpha=float(1.0 - alpha) * float(s2))
            p.data.copy_(w.to(torch.bfloat16))


# ---------------------------------------------------------------------------
# Deterministic Paired Bootstrap & Cross-Family Conflict Check
# ---------------------------------------------------------------------------

def paired_bootstrap_ci(
    cand_vals: Sequence[float],
    base_vals: Sequence[float],
    n_resamples: int = BOOTSTRAP_RESAMPLES,
    seed: int = BOOTSTRAP_SEED,
    *,
    higher_is_better: bool = False,
) -> Dict[str, float]:
    """Paired bootstrap CI on per-item score differences (`cand - base`)."""
    c = np.asarray(cand_vals, dtype=np.float64)
    b = np.asarray(base_vals, dtype=np.float64)
    if len(c) == 0 or len(c) != len(b):
        raise ValueError(f"Paired bootstrap length mismatch: cand={len(c)}, base={len(b)}")
    diffs = c - b
    rng = np.random.default_rng(seed)
    idx = rng.integers(0, len(diffs), size=(n_resamples, len(diffs)))
    boot_means = diffs[idx].mean(axis=1)
    p_better = float((boot_means > 0).mean()) if higher_is_better else float((boot_means < 0).mean())
    return {
        "mean_delta": round(float(diffs.mean()), 4),
        "ci95_lo": round(float(np.percentile(boot_means, 2.5)), 4),
        "ci95_hi": round(float(np.percentile(boot_means, 97.5)), 4),
        "p_cand_better": round(p_better, 4),
    }


def paired_bootstrap_chrf_ci(
    cand_hyps: Sequence[str],
    base_hyps: Sequence[str],
    refs: Sequence[str],
    n_resamples: int = BOOTSTRAP_RESAMPLES,
    seed: int = BOOTSTRAP_SEED,
    chrf_fn: Optional[Callable[[Sequence[str], Sequence[str]], float]] = None,
) -> Dict[str, float]:
    """Paired corpus-level chrF++ bootstrap CI (`cand - base`, higher is better)."""
    n = len(refs)
    if n == 0 or len(cand_hyps) != n or len(base_hyps) != n:
        raise ValueError("chrF++ bootstrap input length mismatch")
    if chrf_fn is None:
        import sacrebleu

        def chrf_fn(hs: Sequence[str], rs: Sequence[str]) -> float:
            return float(sacrebleu.corpus_chrf(list(hs), [list(rs)], word_order=2).score)

    point_delta = float(chrf_fn(cand_hyps, refs)) - float(chrf_fn(base_hyps, refs))
    rng = np.random.default_rng(seed)
    deltas = np.empty(n_resamples, dtype=np.float64)
    for b in range(n_resamples):
        idx = rng.integers(0, n, size=n)
        c_sub = [cand_hyps[i] for i in idx]
        b_sub = [base_hyps[i] for i in idx]
        r_sub = [refs[i] for i in idx]
        deltas[b] = float(chrf_fn(c_sub, r_sub)) - float(chrf_fn(b_sub, r_sub))
    return {
        "mean_delta": round(point_delta, 4),
        "ci95_lo": round(float(np.percentile(deltas, 2.5)), 4),
        "ci95_hi": round(float(np.percentile(deltas, 97.5)), 4),
        "p_cand_better": round(float((deltas > 0).mean()), 4),
    }


def detect_comet_metricx_direction_conflict(
    mx_delta: float,
    comet_delta: float,
    *,
    mx_tol: float = 0.02,
    comet_tol: float = 0.002,
) -> bool:
    """
    Return True when MetricX (`<0` better) and COMET (`>0` better) disagree outside noise tolerance.
    """
    mx_better = mx_delta < -mx_tol
    mx_worse = mx_delta > mx_tol
    comet_better = comet_delta > comet_tol
    comet_worse = comet_delta < -comet_tol
    return (mx_better and comet_worse) or (mx_worse and comet_better)


# ---------------------------------------------------------------------------
# Phase 4a & 4b Promotion Gates + Quantization Loss Logic
# ---------------------------------------------------------------------------

def evaluate_alpha_gates(
    metrics: Mapping[str, Any],
    boot_vs_p82: Mapping[str, Mapping[str, float]],
    boot_vs_p8: Mapping[str, Mapping[str, float]],
    p82_strict_hits: int,
) -> Dict[str, Any]:
    """
    Evaluate the 4 Phase 4 promotion gates for a candidate (vs P8.2 & online P8):
      1. clean_pure non-inferiority: vs P8.2 ci95_hi <= +0.08 & mean_delta <= +0.05; vs P8 ci95_hi <= +0.05.
      2. p11_aligned non-inferiority: vs P8.2 ci95_hi <= +0.08.
      3. p16_wild_real_150 OCR lift: vs P8 ci95_hi <= 0.00, vs P8.2 mean_delta < 0.0, rule_pass_rate >= 0.95.
      4. holdout_160: NOLEAK_BLIND chrF++ vs P8.2 ci95_lo >= -0.50, glossary (宽松口径 >= 0.95，且严格命中数 >= P8.2 - 1), zero_chatter >= 99.0%.
    """
    b82_clean = boot_vs_p82["clean_pure"]
    b8_clean = boot_vs_p8["clean_pure"]
    b82_p11 = boot_vs_p82["p11_aligned"]
    b8_wild = boot_vs_p8["p16_wild_real_150"]
    b82_wild = boot_vs_p82["p16_wild_real_150"]
    b82_chrf = boot_vs_p82["holdout_noleak_chrf"]

    clean_ok = (
        b82_clean["ci95_hi"] <= 0.08
        and b82_clean["mean_delta"] <= 0.05
        and b8_clean["ci95_hi"] <= 0.05
    )
    p11_ok = b82_p11["ci95_hi"] <= 0.08
    wild_ok = (
        b8_wild["ci95_hi"] <= 0.0
        and b82_wild["mean_delta"] < 0.0
        and float(metrics["p16_wild_real_150_rule_pass_rate"]) >= 0.95
    )
    holdout_ok = (
        b82_chrf["ci95_lo"] >= -0.50
        and float(metrics["glossary_lenient_rate"]) >= GLOSSARY_LENIENT_GATE
        and int(metrics["glossary_strict_hits"]) >= int(p82_strict_hits) - MAX_STRICT_GLOSSARY_DROP_VS_P82
        and float(metrics["zero_chatter_pct"]) >= 99.0
    )
    checks = {
        "clean_pure_ok": bool(clean_ok),
        "p11_aligned_ok": bool(p11_ok),
        "p16_wild_real_150_ok": bool(wild_ok),
        "holdout_160_ok": bool(holdout_ok),
    }
    return {"checks": checks, "all_pass": all(checks.values())}


def build_pareto_report_md(
    alpha_results: Mapping[str, Mapping[str, Any]],
    leak_note: str,
    *,
    preds_rel_dir: str = "p18_eval_preds",
) -> str:
    """
    Build the Phase 4a circuit-breaker Pareto report in Markdown.
    Reports candidate metrics, failed gate checks, and per-item glossary error links only;
    never infers next-stage training or tuning actions.
    """
    lines = [
        "# DKApp P18 Phase 4a Pareto Report (Circuit Breaker Triggered)",
        "",
        f"- Note: {leak_note}",
        "- Status: 0/7 alphas passed all 4 gates. GGUF export skipped.",
        "",
        "| Candidate | clean_pure MX | p11_aligned MX | p16_wild_real_150 MX | Glossary Lenient | Glossary Strict (Hits) | Failed Checks | Per-Item Errors |",
        "| --- | --- | --- | --- | --- | --- | --- | --- |",
    ]
    for tag_k, blk_v in alpha_results.items():
        m = blk_v["metrics"]
        failed = [ck for ck, ok in blk_v["gates"]["checks"].items() if not ok]
        strict_hits = int(m.get("glossary_strict_hits", 0))
        err_link = f"[{preds_rel_dir}/glossary_per_item_{tag_k}.jsonl]({preds_rel_dir}/glossary_per_item_{tag_k}.jsonl)"
        lines.append(
            f"| `{tag_k}` | {float(m['clean_pure_mx']):.4f} | {float(m['p11_aligned_mx']):.4f} | "
            f"{float(m['p16_wild_real_150_mx']):.4f} | {float(m['glossary_lenient_rate']) * 100:.1f}% | "
            f"{float(m['glossary_strict_rate']) * 100:.1f}% ({strict_hits}) | "
            f"{', '.join(failed) if failed else '-'} | {err_link} |"
        )
    return "\n".join(lines) + "\n"


def select_winning_alpha(alpha_results: Mapping[str, Mapping[str, Any]]) -> Optional[str]:
    """
    Pick best all-green alpha by lowest `p16_wild_real_150` MetricX;
    if within < 0.03 of the minimum, prefer lowest `clean_pure` MetricX.
    """
    passing = [(k, v) for k, v in alpha_results.items() if v.get("gates", {}).get("all_pass")]
    if not passing:
        return None
    min_wild = min(float(v["metrics"]["p16_wild_real_150_mx"]) for _, v in passing)
    near_best = [
        (k, v) for k, v in passing if float(v["metrics"]["p16_wild_real_150_mx"]) - min_wild < 0.03
    ]
    near_best.sort(key=lambda kv: (float(kv[1]["metrics"]["clean_pure_mx"]), float(kv[1]["metrics"]["p16_wild_real_150_mx"])))
    return near_best[0][0]


def evaluate_quant_loss(
    tier: str,
    tier_suite_mx: Mapping[str, Sequence[float]],
    bf16_suite_mx: Mapping[str, Sequence[float]],
    tier_strict_glossary_hits: int,
    bf16_strict_glossary_hits: int,
    *,
    seed: int = BOOTSTRAP_SEED,
) -> Dict[str, Any]:
    """Verify per-tier quantization degradation vs same-alpha BF16 on clean_pure + p16_wild_real_150 + strict glossary."""
    if tier not in QUANT_LOSS_THRESHOLDS:
        raise ValueError(f"No quant-loss threshold defined for tier {tier!r}")
    lim = QUANT_LOSS_THRESHOLDS[tier]
    suites_out: Dict[str, Dict[str, Any]] = {}
    all_suites_ok = True
    for sname in ("clean_pure", "p16_wild_real_150"):
        ci = paired_bootstrap_ci(tier_suite_mx[sname], bf16_suite_mx[sname], seed=seed)
        ok = (ci["mean_delta"] <= lim["mean_max"]) and (ci["ci95_hi"] <= lim["ci95_hi_max"])
        suites_out[sname] = {**ci, "ok": bool(ok)}
        if not ok:
            all_suites_ok = False
    gloss_drop = int(bf16_strict_glossary_hits) - int(tier_strict_glossary_hits)
    gloss_ok = gloss_drop <= MAX_STRICT_GLOSSARY_DROP_VS_BF16
    return {
        "tier": tier,
        "thresholds": lim,
        "suites": suites_out,
        "strict_glossary_hits": int(tier_strict_glossary_hits),
        "bf16_strict_glossary_hits": int(bf16_strict_glossary_hits),
        "strict_glossary_drop": gloss_drop,
        "strict_glossary_drop_ok": bool(gloss_ok),
        "quant_loss_ok": bool(all_suites_ok and gloss_ok),
    }


def evaluate_three_tier_promotion(
    tier_gate_results: Mapping[str, Mapping[str, Any]],
    *,
    winner_tag: str,
) -> Dict[str, Any]:
    """
    Compute `PROMOTE_MAIN` (Q8_0 & Q4_K_M both pass), `PROMOTE_IQ4` (only if PROMOTE_MAIN & IQ4_XS passes),
    and the final tier -> deployed version table (`IQ4_NL` is strictly observation-only).
    """
    q8_ok = bool(tier_gate_results["Q8_0"]["tier_pass"])
    q4_ok = bool(tier_gate_results["Q4_K_M"]["tier_pass"])
    iq4_ok = bool(tier_gate_results["IQ4_XS"]["tier_pass"])
    promote_main = q8_ok and q4_ok
    promote_iq4 = promote_main and iq4_ok
    return {
        "PROMOTE_MAIN": promote_main,
        "PROMOTE_IQ4": promote_iq4,
        "tier_version_table": {
            "Q8_0": winner_tag if promote_main else "P8",
            "Q4_K_M": winner_tag if promote_main else "P8",
            "IQ4_XS": winner_tag if promote_iq4 else "P8",
            "IQ4_NL": "OBSERVATION_ONLY (not pushed)",
        },
    }


# ---------------------------------------------------------------------------
# Phase 3 Dataset Curation, Deduplication & Gemini Ref QC Helpers
# ---------------------------------------------------------------------------

def extract_dk_section_text(text: str) -> str:
    """
    Extract Danish (`DK`/`DA`) block when a label has explicit country section headers
    (`SE`, `DK/NO`, `FI`, `DE`, etc.). Returns `""` if headers appear without any `DK`/`DA` section,
    or returns full text unchanged if no section headers appear.
    """
    raw = str(text or "").strip()
    if not raw:
        return ""
    lines = raw.splitlines()
    has_any_header = False
    active_dk = False
    dk_lines: List[str] = []

    for ln in lines:
        m = _SECTION_LINE_RE.match(ln)
        if m:
            codes = [c for c in re.split(r"[\s/]+", m.group(1).strip()) if c]
            if codes and all(c in _ALL_SECTION_CODES for c in codes):
                has_any_header = True
                active_dk = any(c in _DANISH_SECTION_CODES for c in codes)
                rest = (m.group(2) or "").strip()
                if active_dk and rest:
                    dk_lines.append(rest)
                continue
        if active_dk:
            dk_lines.append(ln.strip())

    if has_any_header:
        return "\n".join(x for x in dk_lines if x).strip()
    return raw


DANISH_LEXICON_RATIO_MIN = 0.50
DANISH_LEXICON_MIN_WORDS = 4
_DA_ALPHA_WORD_RE = re.compile(r"[A-Za-zÆØÅæøåÄÖÜäöüß]+")


def load_danish_vocab_from_db(db_path: Path) -> Set[str]:
    """Load lowercase Danish lemma and inflection word forms from read-only P14 SQLite DB."""
    abs_db = Path(db_path).resolve()
    if not abs_db.is_file():
        raise FileNotFoundError(f"Danish lexicon DB not found: {abs_db}")
    vocab: Set[str] = set()
    con = sqlite3.connect(f"file:{abs_db}?mode=ro", uri=True)
    try:
        for (w,) in con.execute(
            "SELECT lemma_lower FROM entries WHERE lang = 'da' AND lemma_lower IS NOT NULL"
        ):
            s = str(w or "").strip().lower()
            if s:
                vocab.add(s)
        for (w,) in con.execute(
            "SELECT i.form_lower FROM inflections i "
            "JOIN entries e ON i.entry_id = e.id "
            "WHERE e.lang = 'da' AND i.form_lower IS NOT NULL"
        ):
            s = str(w or "").strip().lower()
            if s:
                vocab.add(s)
    finally:
        con.close()
    return vocab


def is_danish_text_by_lexicon(
    text: str,
    da_vocab: Set[str],
    *,
    min_ratio: float = DANISH_LEXICON_RATIO_MIN,
    min_words: int = DANISH_LEXICON_MIN_WORDS,
) -> Dict[str, Any]:
    """Check whether `text` has enough Danish vocabulary coverage (`len >= 2` alpha words)."""
    words = [w.lower() for w in _DA_ALPHA_WORD_RE.findall(str(text or "")) if len(w) >= 2]
    total = len(words)
    hits = sum(1 for w in words if w in da_vocab)
    ratio = (hits / float(total)) if total > 0 else 0.0
    return {
        "ok": bool(total >= min_words and ratio >= min_ratio),
        "ratio": round(ratio, 4),
        "hits": hits,
        "total": total,
    }


def normalize_off_barcode(raw: str) -> str:
    """Normalize OpenFoodFacts product barcode by stripping non-digits and leading zeros."""
    digits = re.sub(r"\D+", "", str(raw or ""))
    return digits.lstrip("0") or digits


def char_5gram_jaccard(a: str, b: str) -> float:
    """Character 5-gram Jaccard similarity on normalized whitespace-collapsed lowercase strings."""
    na = re.sub(r"\s+", " ", str(a or "").lower().strip())
    nb = re.sub(r"\s+", " ", str(b or "").lower().strip())
    if not na or not nb:
        return 0.0
    ga = {na[i : i + 5] for i in range(max(1, len(na) - 4))}
    gb = {nb[i : i + 5] for i in range(max(1, len(nb) - 4))}
    if not ga or not gb:
        return 0.0
    return float(len(ga & gb)) / float(len(ga | gb))


def run_ordered_parallel(
    fn: Callable[[Any], Any],
    items: Sequence[Any],
    max_workers: int,
) -> List[Tuple[Any, Any, str]]:
    """
    Run `fn(item)` over `items` in a thread pool and return `(item, result, error_str)` tuples
    in the SAME order as `items`. A failing item yields `(item, None, "<ExcType>: msg")` without
    interrupting the others.
    """
    from concurrent.futures import ThreadPoolExecutor

    seq = list(items)
    if not seq:
        return []

    def _safe(it: Any) -> Tuple[Any, str]:
        try:
            return fn(it), ""
        except Exception as exc:  # noqa: BLE001 - isolation is the point
            return None, f"{type(exc).__name__}: {exc}"[:300]

    workers = max(1, min(int(max_workers), len(seq)))
    if workers == 1:
        outs = [_safe(it) for it in seq]
    else:
        with ThreadPoolExecutor(max_workers=workers) as pool:
            outs = list(pool.map(_safe, seq))
    return [(it, res, err) for it, (res, err) in zip(seq, outs)]


def phash_hamming_distance_hex(h1: str, h2: str) -> int:
    """Hamming distance between two 64-bit hex pHashes (same as `p16_ocr_common.phash_hamming_distance`)."""
    return bin(int(str(h1), 16) ^ int(str(h2), 16)).count("1")


def phash_restore_ok(orig_phash: str, new_phash: str, max_dist: int = 4) -> bool:
    """True when a re-downloaded image's pHash is within `max_dist` bits of the original pHash."""
    if not orig_phash or not new_phash:
        return False
    try:
        return phash_hamming_distance_hex(orig_phash, new_phash) <= int(max_dist)
    except ValueError:
        return False


class OffIdleStopper:
    """
    Early-stop tracker for the OpenFoodFacts tail scan.

    Idle row groups are only counted once the tracker is ARMED. By default (`arm_on_first_keep=True`) it arms
    on the first new keep of this run, so neither the already-harvested tail prefix nor a long stretch of
    unseen-but-unusable rows (no image / near-duplicates) before the first keep can trigger an early stop.
    With `arm_on_first_keep=False` it arms as soon as a row group had any fresh (unseen) candidate.
    Any new keep resets the counter. `max_idle_rgs <= 0` disables early stopping.
    """

    def __init__(self, max_idle_rgs: int, *, arm_on_first_keep: bool = True) -> None:
        self.max_idle_rgs = int(max_idle_rgs)
        self.arm_on_first_keep = bool(arm_on_first_keep)
        self.seen_any_fresh = False
        self.armed = False
        self.idle_rgs_since_last_keep = 0

    def step(self, *, had_fresh: bool, kept_delta: int) -> bool:
        if had_fresh:
            self.seen_any_fresh = True
            if not self.arm_on_first_keep:
                self.armed = True
        if kept_delta > 0:
            self.armed = True
            self.idle_rgs_since_last_keep = 0
        elif self.armed:
            self.idle_rgs_since_last_keep += 1
        return self.should_stop()

    def note_keep(self) -> None:
        self.armed = True
        self.idle_rgs_since_last_keep = 0

    def should_stop(self) -> bool:
        return self.max_idle_rgs > 0 and self.armed and self.idle_rgs_since_last_keep >= self.max_idle_rgs


GEMMA_PREFILTER_MIN_DK_CHARS = 30
GEMMA_PREFILTER_LEN_SLACK = 35
GEMMA_PREFILTER_LEX_MIN_RATIO = 0.40
GEMMA_PREFILTER_LEX_MIN_WORDS = 3


def should_run_gemma_given_qwen(
    qwen_text: str,
    da_vocab: Set[str],
    *,
    max_dk_chars: int = 240,
    strip_fn: Optional[Callable[[str], str]] = None,
    loop_fn: Optional[Callable[[str], bool]] = None,
) -> Tuple[bool, str]:
    """
    Conservative superset pre-filter: skip Gemma only when the Qwen transcript already fails the
    downstream Gemma-independent filters by a wide margin (looser thresholds than the real gate).
    """
    txt = str(qwen_text or "")
    if strip_fn is not None:
        txt = strip_fn(txt)
    txt = txt.strip()
    if not txt or (loop_fn is not None and loop_fn(txt)):
        return False, "qwen_empty_or_loop"
    dk = extract_dk_section_text(txt)
    if not dk:
        return False, "qwen_no_dk_section"
    if len(dk) < GEMMA_PREFILTER_MIN_DK_CHARS or len(dk) > int(max_dk_chars) + GEMMA_PREFILTER_LEN_SLACK:
        return False, "qwen_len_far_out_of_range"
    chk = is_danish_text_by_lexicon(
        dk, da_vocab, min_ratio=GEMMA_PREFILTER_LEX_MIN_RATIO, min_words=GEMMA_PREFILTER_LEX_MIN_WORDS
    )
    if not chk["ok"]:
        return False, "qwen_non_danish_far_below"
    return True, "ok"


def strip_to_alnum_for_cer(text: str) -> str:
    """Keep Unicode letters/digits only (drops arrows, pipes, punctuation, underscores); join word chunks by single spaces."""
    return " ".join(re.findall(r"[^\W_]+", str(text or ""), flags=re.UNICODE))


def alnum_normalized_cer(a: str, b: str, cer_fn: Callable[[str, str], float]) -> float:
    """CER on symbol-stripped texts; returns 1.0 if either side is empty after stripping."""
    sa, sb = strip_to_alnum_for_cer(a), strip_to_alnum_for_cer(b)
    if not sa or not sb:
        return 1.0
    return float(cer_fn(sa, sb))


def assign_target_langs_120zh_30en(
    sample_ids: Sequence[str],
    seed: int = BOOTSTRAP_SEED,
    *,
    min_count: int = 90,
    en_ratio: float = 0.20,
) -> Dict[str, str]:
    """Deterministically assign `中文`/`英语` targets (n_en = round(n*en_ratio); n=150 -> exactly 120/30)."""
    n = len(sample_ids)
    if n < int(min_count):
        raise ValueError(f"Expected at least {min_count} sample_ids for zh/en split, got {n}")
    n_en = int(round(n * float(en_ratio)))
    n_zh = n - n_en
    ordered = sorted(str(s) for s in sample_ids)
    langs = ["中文"] * n_zh + ["英语"] * n_en
    rng = random.Random(seed)
    rng.shuffle(langs)
    return dict(zip(ordered, langs))


def select_live_pinned_gemini_model(live_model_names: Sequence[str]) -> str:
    """Pick the highest-priority GA stable Gemini model from live `v1beta/models` (forbids `-latest`/`-preview`)."""
    cleaned: Set[str] = set()
    for m in live_model_names:
        name = str(m or "").strip()
        if name.startswith("models/"):
            name = name[len("models/") :]
        low = name.lower()
        if not low or any(bad in low for bad in ("latest", "preview", "exp", "image", "tts", "audio")):
            continue
        cleaned.add(name)
    for pref in PREFERRED_GEMINI_STABLE_MODELS:
        if pref in cleaned:
            return pref
    raise RuntimeError(
        f"No stable GA Gemini model from {PREFERRED_GEMINI_STABLE_MODELS} found in live list: {sorted(cleaned)[:20]}"
    )


def build_gemini_ref_prompt(clean_src: str, target_lang: str) -> str:
    """Build strict zero-glossary, zero-Markdown prompt for Gemini reference generation."""
    if target_lang == "中文":
        lang_instruction = "将以下丹麦语文本准确翻译为简体中文"
    elif target_lang == "英语":
        lang_instruction = "Translate the following Danish text accurately into English"
    else:
        raise ValueError(f"Unsupported target_lang: {target_lang!r}")
    return (
        f"{lang_instruction}。\n"
        "严格要求：\n"
        "1. 仅输出最终译文，禁止输出任何解释、注释、前言或 Markdown 格式（如 **、#、```）。\n"
        "2. 完整保留原文中的数字、计量单位、价格、日期、条码及品牌专有名词。\n"
        "3. 不要自行扩写或省略信息。\n\n"
        f"{clean_src.strip()}"
    )


def _extract_normalized_numbers(text: str) -> List[str]:
    return sorted(tok.replace(",", ".") for tok in _NUMBER_TOKEN_RE.findall(str(text or "")))


def check_ref_translation_rules(clean_src: str, ref_text: str, target_lang: str) -> Dict[str, Any]:
    """Flag rule violations on generated reference translations (marking only; never picks by Hy-MT metrics)."""
    src = str(clean_src or "").strip()
    ref = str(ref_text or "").strip()
    reasons: List[str] = []
    if not ref:
        reasons.append("empty")
    if any(tok in ref for tok in ("**", "```", "Translation:", "Note:", "解释：", "注：")):
        reasons.append("chatter_or_markdown")
    src_nums = _extract_normalized_numbers(src)
    ref_nums = _extract_normalized_numbers(ref)
    if src_nums != ref_nums:
        reasons.append(f"number_mismatch({src_nums}!={ref_nums})")
    if src and ref:
        ratio = len(ref) / float(max(1, len(src)))
        if target_lang == "中文" and not (0.12 <= ratio <= 2.2):
            reasons.append(f"zh_len_ratio_out_of_range({ratio:.2f})")
        elif target_lang == "英语" and not (0.40 <= ratio <= 2.5):
            reasons.append(f"en_len_ratio_out_of_range({ratio:.2f})")
    return {"ok": len(reasons) == 0, "reasons": reasons}


# ---------------------------------------------------------------------------
# Phase 3.1 Exact P16 Mode 4 Wrapper (Zero Silent Fallback)
# ---------------------------------------------------------------------------

def run_mode4_ocr_exact(
    p16: Any,
    runner: Any,
    model_gguf: str,
    mmproj_gguf: str,
    img_path: str,
    snapper: Any,
    tmp_dir: str,
) -> Tuple[str, Dict[str, Any]]:
    """
    1:1 mirror of `p16_g4_train_export_eval.py:1179-1225`:
      - Requires `snapper._aux_conn is not None` (no silent P4 degradation).
      - Preserves all `detect_edge_micro_text_rois_py` boxes (`rois[:4]`).
      - Merges once via `merge_full_and_roi_texts` + `snapper.snap_document`.
      - Never falls back to `clean_src` when OCR output is empty.
    """
    if getattr(snapper, "_aux_conn", None) is None:
        raise RuntimeError("Snapper v2 aux DB (`dk_ocr_aux.db`) is not attached!")
    raw_pred = runner.run_once(
        model_gguf,
        mmproj_gguf,
        img_path,
        max_predict_tokens=p16.DEFAULT_FULL_MAX_TOKENS,
        temp_dir=tmp_dir,
    )
    roi_outputs: List[Tuple[str, str]] = []
    roi_gate = bool(p16.should_run_roi_pass(raw_pred))
    if roi_gate:
        roi_boxes = p16.detect_edge_micro_text_rois_py(img_path)
        for r_idx, rbox in enumerate(roi_boxes):
            crop_img = p16.crop_upscale_and_stretch_roi(img_path, rbox)
            crop_p = os.path.join(tmp_dir, f"{Path(img_path).stem}_roi_{r_idx}.png")
            crop_img.save(crop_p, format="PNG")
            roi_txt = runner.run_once(
                model_gguf,
                mmproj_gguf,
                crop_p,
                max_predict_tokens=p16.DEFAULT_ROI_MAX_TOKENS,
                temp_dir=tmp_dir,
            )
            if roi_txt:
                roi_outputs.append((rbox["zone"], roi_txt))
    merged = p16.merge_full_and_roi_texts(raw_pred, roi_outputs)
    snapped, changes = snapper.snap_document(merged)
    out = str(snapped or "").strip()
    return out, {
        "roi_gate": roi_gate,
        "roi_used": len(roi_outputs),
        "snap_changes": len(changes),
        "is_empty": len(out) == 0,
    }


# ---------------------------------------------------------------------------
# Phase 4.7 Stratified 4-Bucket imatrix Calibration Builder
# ---------------------------------------------------------------------------

def _row_keys(row: Mapping[str, Any]) -> Tuple[str, ...]:
    keys: List[str] = []
    for k in ("src", "clean_src", "noisy_src", "target", "prompt"):
        v = re.sub(r"\s+", " ", str(row.get(k) or "").strip().lower())
        if v:
            keys.append(v)
    return tuple(keys)


def _looks_danish_text(text: str) -> bool:
    s = str(text or "").strip()
    if len(s) < 6:
        return False
    # Reject CJK/Cyrillic/Arabic-dominated OCR noise while keeping Danish Latin text
    non_latin = sum(1 for ch in s if ord(ch) > 0x024F and not ch.isspace())
    return non_latin <= max(2, int(len(s) * 0.1))


def build_p18_imatrix_calib(
    p81_mix_rows: Sequence[Mapping[str, Any]],
    p82_mix_rows: Sequence[Mapping[str, Any]],
    real_ocr_rows: Sequence[Mapping[str, Any]],
    forbid_keys: Set[str],
    out_txt: Path,
    manifest_json: Path,
    *,
    seed: int = BOOTSTRAP_SEED,
) -> Dict[str, Any]:
    """
    Build ~480-sample 4-bucket stratified `llama-imatrix` calibration file:
      - 30% (~144): LID-filtered P8.1 `C_p12_ocr_gold` + real OCR (HARD assert >= 120!)
      - 25% (~120): `B_p8_4track_glossary` with glossary prefix
      - 25% (~120): Balanced `D1_clean_flores_multidir` (DA->ZH / DA->EN / EN->DA)
      - 20% (~96):  `A_lexicon_bilingual` + `D2_fleurs_aligned_asr`
    """
    rng = random.Random(seed)
    leak_blocked = 0

    def _is_clean(row: Mapping[str, Any]) -> bool:
        nonlocal leak_blocked
        for rk in _row_keys(row):
            if rk in forbid_keys:
                leak_blocked += 1
                return False
        return bool(row.get("prompt")) and bool(row.get("target"))

    # Bucket 1: OCR (~144, >= 120 required)
    ocr_pool: List[Dict[str, Any]] = []
    for r in list(p81_mix_rows) + list(real_ocr_rows):
        if str(r.get("module") or "") != "C_p12_ocr_gold" and r not in real_ocr_rows:
            continue
        if not _is_clean(r):
            continue
        src_txt = str(r.get("clean_src") or r.get("src") or r.get("prompt") or "")
        if _looks_danish_text(src_txt):
            ocr_pool.append(dict(r))
    rng.shuffle(ocr_pool)
    b_ocr = ocr_pool[:144]
    if len(b_ocr) < 120:
        raise RuntimeError(f"Stratified imatrix OCR bucket too small: {len(b_ocr)} < 120 required!")

    # Bucket 2: Glossary (~120)
    gl_pool = [
        dict(r)
        for r in p82_mix_rows
        if (str(r.get("module") or "").startswith("B_") or "参考下面的翻译" in str(r.get("prompt") or ""))
        and _is_clean(r)
    ]
    rng.shuffle(gl_pool)
    b_gl = gl_pool[:120]

    # Bucket 3: Balanced D1 FLORES (~120 across 3 target directions)
    d1_by_lang: Dict[str, List[Dict[str, Any]]] = {"中文": [], "英语": [], "丹麦语": []}
    for r in p82_mix_rows:
        if str(r.get("module") or "").startswith("D1_") and _is_clean(r):
            tl = str(r.get("target_lang") or "中文")
            d1_by_lang.setdefault(tl, []).append(dict(r))
    b_d1: List[Dict[str, Any]] = []
    for tl in ("中文", "英语", "丹麦语"):
        pool = d1_by_lang.get(tl, [])
        rng.shuffle(pool)
        b_d1.extend(pool[:40])
    if len(b_d1) < 120:
        rem = [dict(r) for r in p82_mix_rows if str(r.get("module") or "").startswith("D1_") and _is_clean(r)]
        rng.shuffle(rem)
        seen_p = {x["prompt"] for x in b_d1}
        for x in rem:
            if x["prompt"] not in seen_p:
                b_d1.append(x)
                seen_p.add(x["prompt"])
            if len(b_d1) >= 120:
                break

    # Bucket 4: A_lexicon + D2_asr (~96)
    a_pool = [dict(r) for r in p82_mix_rows if str(r.get("module") or "").startswith("A_") and _is_clean(r)]
    d2_pool = [dict(r) for r in p82_mix_rows if str(r.get("module") or "").startswith("D2_") and _is_clean(r)]
    rng.shuffle(a_pool)
    rng.shuffle(d2_pool)
    b_ad2 = a_pool[:56] + d2_pool[:40]

    all_calib = b_ocr + b_gl + b_d1 + b_ad2
    rng.shuffle(all_calib)

    lines = [
        f"<｜hy_begin▁of▁sentence｜><｜hy_User｜>{r['prompt']}<｜hy_Assistant｜>{r['target']}<｜hy_place▁holder▁no▁2｜>"
        for r in all_calib
    ]
    out_txt.parent.mkdir(parents=True, exist_ok=True)
    out_txt.write_text("\n".join(lines) + "\n", encoding="utf-8")

    est_tokens = sum(max(1, len(ln) // 3) for ln in lines)
    manifest = {
        "total_samples": len(all_calib),
        "estimated_tokens": est_tokens,
        "leak_hits_blocked": leak_blocked,
        "bucket_counts": {
            "ocr": len(b_ocr),
            "glossary": len(b_gl),
            "d1_flores_multidir": len(b_d1),
            "a_lexicon_plus_d2_asr": len(b_ad2),
        },
        "txt_path": str(out_txt),
        "txt_sha256": compute_file_sha256(out_txt),
    }
    manifest_json.parent.mkdir(parents=True, exist_ok=True)
    manifest_json.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return manifest


# ---------------------------------------------------------------------------
# Verifier Self-Check & Hardened Script/Copy Rule Gate
# ---------------------------------------------------------------------------

def target_script_ok(src: str, hyp: str, target_lang: str) -> bool:
    """Reject source-language copies across CJK/Latin script boundaries."""
    hyp_s = str(hyp or "")
    cjk = len(_CJK_RE.findall(hyp_s))
    lat = len(_LATIN_RE.findall(hyp_s))
    if target_lang == "中文":
        src_lat = len(_LATIN_RE.findall(str(src or "")))
        if src_lat >= 6:
            return cjk >= 2 and (cjk / float(max(1, cjk + lat))) >= 0.25
        return True
    if target_lang in ("英语", "丹麦语"):
        return lat >= 2 and (cjk / float(max(1, cjk + lat))) <= 0.10
    return True


def is_en_source_copy(src: str, hyp: str, target_lang: str) -> bool:
    """Detect long Danish->English outputs that copy the Danish source nearly verbatim."""
    if target_lang != "英语":
        return False
    s = str(src or "").strip()
    if len(s) < EN_COPY_MIN_SRC_CHARS:
        return False
    return char_5gram_jaccard(s, str(hyp or "")) >= EN_COPY_JACCARD_MAX


def _strip_otsl_for_rule(text: str) -> str:
    s = str(text or "")
    if not s:
        return ""
    s = _OTSL_LOOP_TAIL_RE.sub("", s)
    s = _OTSL_NL_RE.sub("\n", s)
    s = _OTSL_CELL_TAG_RE.sub(" ", s)
    s = _OTSL_GLUED_GT_BEFORE_LT_NUM_RE.sub(" ", s)
    s = _OTSL_STRAY_GTLT_RE.sub(" ", s)
    lines = [re.sub(r"[ \t]{2,}", " ", ln).strip() for ln in s.splitlines()]
    return "\n".join(ln for ln in lines if ln)


def _normalize_number_tokens(text: str) -> Set[str]:
    cleaned = _DANISH_THOUSANDS_RE.sub(lambda m: m.group(1).replace(".", ""), str(text or ""))
    out: Set[str] = set()
    for raw in _NUMBER_TOKEN_RE.findall(cleaned):
        norm = raw.replace(",", ".")
        if "." in norm:
            int_p, frac_p = norm.split(".", 1)
            int_p = int_p.lstrip("0") or "0"
            out.add(f"{int_p}.{frac_p}")
        else:
            out.add(norm.lstrip("0") or "0")
    return out


def _multiline_truncation_reason(cleaned_src: str, hyp: str, target_lang: str) -> Optional[str]:
    src_lines = [
        ln.strip()
        for ln in cleaned_src.splitlines()
        if len(re.findall(r"[A-Za-zÆØÅæøå0-9]", ln)) >= 2
    ]
    if len(src_lines) < 2 or len(cleaned_src) < 40:
        return None
    hyp_s = str(hyp or "").strip()
    hyp_lines = [ln.strip() for ln in hyp_s.splitlines() if ln.strip()]
    ratio = len(hyp_s) / float(max(1, len(cleaned_src)))
    if target_lang == "中文":
        if ratio < 0.18:
            return f"multiline_ratio_too_low({ratio:.3f}<0.18)"
        if len(src_lines) >= 4 and len(cleaned_src) >= 80 and len(hyp_lines) <= 1 and ratio < 0.22:
            return f"multiline_collapsed_single_line({ratio:.3f}<0.22)"
    else:
        if ratio < 0.40:
            return f"multiline_ratio_too_low({ratio:.3f}<0.40)"
        if len(src_lines) >= 4 and len(cleaned_src) >= 80 and len(hyp_lines) <= 1 and ratio < 0.45:
            return f"multiline_collapsed_single_line({ratio:.3f}<0.45)"
    return None


def _number_recall_reason(cleaned_src: str, hyp: str) -> Optional[str]:
    hyp_s = str(hyp or "")
    hyp_low = hyp_s.lower()
    hyp_nums = _normalize_number_tokens(hyp_s)
    hyp_all_digits = set(re.findall(r"\d+", hyp_s))

    # Percentage alignment check: catch `76% -> 76 points` where digits remain but % marker is lost
    pct_match = re.search(r"(?<!\d)(\d+(?:[.,]\d+)?)\s*(?:%|procent\b)", cleaned_src, re.IGNORECASE)
    if pct_match:
        has_pct = (
            ("%" in hyp_s)
            or ("％" in hyp_s)
            or ("百分之" in hyp_s)
            or bool(re.search(r"\b(?:percent|procent|pct)\b", hyp_low))
        )
        if not has_pct:
            return f"missing_percent_marker({pct_match.group(1)}%)"

    floor_nums: Set[str] = set()
    for m in _DANISH_FLOOR_SAL_RE.finditer(cleaned_src):
        n_str = m.group(1).lstrip("0") or "0"
        n_int = int(n_str)
        floor_nums.add(n_str)
        accepted_floor = {n_str, str(n_int + 1)}
        zh_n1 = _SINGLE_DIGIT_ZH.get(str(n_int + 1), ())
        if not (accepted_floor & hyp_nums) and not any(tok in hyp_low for tok in zh_n1):
            return f"missing_floor_number({n_str}.sal->{n_int+1})"

    # Collect 2-digit years from Danish DD.MM.YY dates so 26 -> 2026 localization passes
    date_yy_map: Dict[str, str] = {}
    for m in re.finditer(r"\b\d{1,2}\.\d{2}\.(\d{2})\b", cleaned_src):
        yy_2 = m.group(1)
        date_yy_map[yy_2.lstrip("0") or "0"] = yy_2

    src_nums = _normalize_number_tokens(cleaned_src)
    for num_s in sorted(src_nums):
        if num_s in floor_nums:
            continue
        if num_s in hyp_nums:
            continue
        if num_s.endswith(".0") and num_s[:-2] in hyp_nums:
            continue
        if "." not in num_s and num_s in hyp_all_digits:
            continue
        if "." not in num_s and num_s in date_yy_map:
            yy_2 = date_yy_map[num_s]
            if f"20{yy_2}" in hyp_all_digits or f"19{yy_2}" in hyp_all_digits:
                continue
        # Match localized Danish DD.MM date (e.g. src "27.02" -> hyp "2月27日")
        if "." in num_s:
            d_part, m_part = num_s.split(".", 1)
            d_norm = d_part.lstrip("0") or "0"
            m_norm = m_part.lstrip("0") or "0"
            if len(m_part) == 2 and 1 <= int(d_norm) <= 31 and 1 <= int(m_norm) <= 12:
                if d_norm in hyp_all_digits and m_norm in hyp_all_digits:
                    continue
        if num_s in _SINGLE_DIGIT_ZH and any(tok in hyp_low for tok in _SINGLE_DIGIT_ZH[num_s]):
            continue
        return f"missing_number({num_s})"
    return None


def evaluate_p19_rule_detail(
    validate_fn: Callable[[str, str, str], bool],
    input_src: str,
    hyp: str,
    tl: str,
    *,
    check_multiline: bool = True,
    check_numbers: bool = True,
) -> Dict[str, Any]:
    """
    Evaluate P19 rule gate with detailed reasons:
      - `input_src` MUST be actual MT input (`noisy_src` for OCR/ASR, `clean_src` for gold refs).
      - Strips OTSL artifacts before measuring multiline ratio and number recall.
      - Number check is one-way recall (src -> hyp) with Danish `<n>. sal -> n+1` floor exemption.
    """
    reasons: List[str] = []
    if not bool(validate_fn(input_src, hyp, tl)):
        reasons.append("legacy_validate_failed")
    if not target_script_ok(input_src, hyp, tl):
        reasons.append("target_script_failed")
    if is_en_source_copy(input_src, hyp, tl):
        reasons.append("en_source_copy")
    cleaned_src = _strip_otsl_for_rule(input_src)
    if check_multiline:
        ml_err = _multiline_truncation_reason(cleaned_src, hyp, tl)
        if ml_err:
            reasons.append(ml_err)
    if check_numbers:
        num_err = _number_recall_reason(cleaned_src, hyp)
        if num_err:
            reasons.append(num_err)
    return {"ok": len(reasons) == 0, "reasons": reasons}


def p18_rule_pass(
    validate_fn: Callable[[str, str, str], bool],
    src: str,
    hyp: str,
    tl: str,
    *,
    check_multiline: bool = False,
    check_numbers: bool = False,
) -> bool:
    """Hardened rule gate wrapping legacy `validate_danish_rules` (P18 defaults preserved)."""
    return bool(
        evaluate_p19_rule_detail(
            validate_fn,
            src,
            hyp,
            tl,
            check_multiline=check_multiline,
            check_numbers=check_numbers,
        )["ok"]
    )


def p19_rule_pass(
    validate_fn: Callable[[str, str, str], bool],
    input_src: str,
    hyp: str,
    tl: str,
) -> bool:
    """P19 upgraded rule gate: enforces multiline truncation and one-way number recall checks."""
    return p18_rule_pass(
        validate_fn,
        input_src,
        hyp,
        tl,
        check_multiline=True,
        check_numbers=True,
    )


def truncate_half(text: str) -> str:
    """Return the first half of trimmed text for truncated-translation MetricX probes."""
    t = str(text or "").strip()
    if not t:
        return ""
    return t[: max(1, len(t) // 2)]


def run_rule_and_glossary_self_check(
    suites: Mapping[str, Mapping[str, Any]],
    validate_fn: Callable[[str, str, str], bool],
    gl_items: Sequence[Mapping[str, Any]],
    score_glossary_fn: Callable[..., Mapping[str, Any]],
) -> Dict[str, Any]:
    """
    Validate rule and glossary verifiers before any model generation:
      - Gold references must pass >= VERIFIER_GOLD_RULE_PASS_MIN.
      - Empty predictions must fail 100%, source-copy predictions >= VERIFIER_COPY_FAIL_MIN.
      - Glossary gold targets hit 100%; term-stripped negatives hit 0%; frozen synonym probes pass lenient & fail strict.
    """
    failures: List[str] = []
    suite_stats: Dict[str, Dict[str, Any]] = {}

    for sn in VERIFIER_PRIMARY_SUITES:
        if sn not in suites:
            failures.append(f"suite[{sn}]: missing primary suite")
            continue
        sd = suites[sn]
        srcs = list(sd.get("clean_srcs") or ())
        refs = list(sd.get("refs") or ())
        tls = list(sd.get("tlangs") or ())
        n = len(srcs)
        if n == 0 or len(refs) != n or len(tls) != n:
            failures.append(f"suite[{sn}]: invalid size n={n}, refs={len(refs)}, tlangs={len(tls)}")
            continue

        ref_pairs = [
            (cs, str(rf), tl)
            for cs, rf, tl in zip(srcs, refs, tls)
            if rf is not None and str(rf).strip()
        ]
        if not ref_pairs:
            failures.append(f"suite[{sn}]: zero gold references in primary suite")
            continue

        gold_pass = sum(1 for cs, rf, tl in ref_pairs if p18_rule_pass(validate_fn, cs, rf, tl))
        empty_fail = sum(1 for cs, tl in zip(srcs, tls) if not p18_rule_pass(validate_fn, cs, "", tl))
        copy_fail = sum(1 for cs, tl in zip(srcs, tls) if not p18_rule_pass(validate_fn, cs, cs, tl))
        legacy_copy_pass = sum(1 for cs, tl in zip(srcs, tls) if bool(validate_fn(cs, cs, tl)))

        gold_rate = gold_pass / float(len(ref_pairs))
        empty_rate = empty_fail / float(n)
        copy_rate = copy_fail / float(n)
        legacy_copy_rate = legacy_copy_pass / float(n)

        suite_stats[sn] = {
            "n": n,
            "ref_n": len(ref_pairs),
            "gold_pass_rate": round(gold_rate, 4),
            "empty_fail_rate": round(empty_rate, 4),
            "copy_fail_rate": round(copy_rate, 4),
            "legacy_copy_pass_rate": round(legacy_copy_rate, 4),
        }
        if gold_rate < VERIFIER_GOLD_RULE_PASS_MIN:
            failures.append(f"suite[{sn}]: gold_pass_rate={gold_rate:.4f} < {VERIFIER_GOLD_RULE_PASS_MIN}")
        if empty_rate < 1.0:
            failures.append(f"suite[{sn}]: empty_fail_rate={empty_rate:.4f} < 1.0")
        if copy_rate < VERIFIER_COPY_FAIL_MIN:
            failures.append(f"suite[{sn}]: copy_fail_rate={copy_rate:.4f} < {VERIFIER_COPY_FAIL_MIN}")

    n_gl = len(gl_items)
    glossary_stats: Dict[str, Any] = {"n": n_gl}
    if n_gl == 0:
        failures.append("glossary: empty gl_items")
    else:
        targets = [str(it.get("target") or "") for it in gl_items]
        gold_res = score_glossary_fn(gl_items, targets, gate_threshold=GLOSSARY_LENIENT_GATE)
        gold_strict = int(gold_res["strict_hits"])
        gold_lenient = int(gold_res["lenient_hits"])
        glossary_stats["gold_strict_hits"] = gold_strict
        glossary_stats["gold_lenient_hits"] = gold_lenient
        if gold_strict != n_gl or gold_lenient != n_gl:
            failures.append(f"glossary: gold hits strict={gold_strict}/{n_gl}, lenient={gold_lenient}/{n_gl}")

        stripped_targets: List[str] = []
        for it in gl_items:
            t = str(it.get("target") or "")
            for term in (it.get("must_contain") or ()):
                t = t.replace(str(term), "")
            stripped_targets.append(t)
        neg_res = score_glossary_fn(gl_items, stripped_targets, gate_threshold=GLOSSARY_LENIENT_GATE)
        neg_strict = int(neg_res["strict_hits"])
        neg_lenient = int(neg_res["lenient_hits"])
        glossary_stats["neg_strict_hits"] = neg_strict
        glossary_stats["neg_lenient_hits"] = neg_lenient
        if neg_strict != 0 or neg_lenient != 0:
            failures.append(f"glossary: negative hits strict={neg_strict}, lenient={neg_lenient} (expected 0/0)")

        syn_items: List[Mapping[str, Any]] = []
        syn_preds: List[str] = []
        for it in gl_items:
            t = str(it.get("target") or "")
            for mc in (it.get("must_contain") or ()):
                mc_s = str(mc)
                alts = [v for v in FROZEN_LENIENT_SYNONYMS.get(mc_s, ()) if v != mc_s and mc_s not in v]
                if alts and mc_s in t:
                    syn_items.append(it)
                    syn_preds.append(t.replace(mc_s, alts[0]))
                    break
        glossary_stats["synonym_probe_count"] = len(syn_items)
        if syn_items:
            syn_res = score_glossary_fn(syn_items, syn_preds, gate_threshold=GLOSSARY_LENIENT_GATE)
            syn_strict = int(syn_res["strict_hits"])
            syn_lenient = int(syn_res["lenient_hits"])
            glossary_stats["synonym_strict_hits"] = syn_strict
            glossary_stats["synonym_lenient_hits"] = syn_lenient
            if syn_strict != 0 or syn_lenient != len(syn_items):
                failures.append(
                    f"glossary: synonym probe strict={syn_strict}/0, lenient={syn_lenient}/{len(syn_items)}"
                )

    return {
        "suites": suite_stats,
        "glossary": glossary_stats,
        "failures": failures,
        "ok": len(failures) == 0,
    }


def evaluate_metricx_ordering(
    mx_ref: Sequence[float],
    mx_copy: Sequence[float],
    mx_trunc: Sequence[float],
) -> Dict[str, Any]:
    """Verify MetricX-24 scores degrade on source-copy and half-truncated probes vs gold references."""
    n = len(mx_ref)
    if n == 0 or len(mx_copy) != n or len(mx_trunc) != n:
        raise ValueError(
            f"MetricX ordering inputs must be non-empty and equal length: ref={n}, copy={len(mx_copy)}, trunc={len(mx_trunc)}"
        )
    ref_arr = [float(x) for x in mx_ref]
    copy_arr = [float(x) for x in mx_copy]
    trunc_arr = [float(x) for x in mx_trunc]
    copy_order_rate = sum(1 for c, r in zip(copy_arr, ref_arr) if c > r + VERIFIER_MX_COPY_MARGIN) / float(n)
    trunc_order_rate = sum(1 for t, r in zip(trunc_arr, ref_arr) if t > r) / float(n)
    ok = (
        copy_order_rate >= VERIFIER_MX_COPY_ORDER_MIN
        and trunc_order_rate >= VERIFIER_MX_TRUNC_ORDER_MIN
    )
    return {
        "n": n,
        "copy_order_rate": round(copy_order_rate, 4),
        "trunc_order_rate": round(trunc_order_rate, 4),
        "mean_mx_ref": round(sum(ref_arr) / float(n), 4),
        "mean_mx_copy": round(sum(copy_arr) / float(n), 4),
        "mean_mx_trunc": round(sum(trunc_arr) / float(n), 4),
        "ok": bool(ok),
    }


def translate_with_empty_ocr_mask(
    prompts: Sequence[str],
    empty_mask: Sequence[bool],
    translate_fn: Callable[[List[str]], List[str]],
) -> List[str]:
    """Translate active prompts only; entries with `empty_mask[i] == True` get `""` without fallback."""
    if len(prompts) != len(empty_mask):
        raise ValueError(f"prompts ({len(prompts)}) and empty_mask ({len(empty_mask)}) length mismatch")
    active_idx = [i for i, emp in enumerate(empty_mask) if not emp]
    out: List[str] = [""] * len(prompts)
    if not active_idx:
        return out
    active_prompts = [str(prompts[i]) for i in active_idx]
    preds = translate_fn(active_prompts)
    if len(preds) != len(active_idx):
        raise RuntimeError(f"translate_fn returned {len(preds)} predictions for {len(active_idx)} active prompts")
    for idx, pred in zip(active_idx, preds):
        out[idx] = str(pred or "")
    return out


def is_score_cache_valid(
    cache_obj: Any,
    expected_hyps_sha256: str,
    required_tags: Sequence[str],
    required_suites: Sequence[str],
    *,
    mx_key: str = "mx_scores",
    comet_key: str = "comet_scores",
    comet_required_suites: Optional[Sequence[str]] = None,
) -> bool:
    """Validate hash-bound score cache coverage before reusing cached MetricX/COMET arrays."""
    if not isinstance(cache_obj, Mapping):
        return False
    exp = str(expected_hyps_sha256 or "").strip().lower()
    if not exp:
        return False
    if str(cache_obj.get("hyps_sha256") or "").strip().lower() != exp:
        return False
    mx_map = cache_obj.get(mx_key)
    cm_map = cache_obj.get(comet_key)
    if not isinstance(mx_map, Mapping) or not isinstance(cm_map, Mapping):
        return False
    comet_req_set = set(required_suites if comet_required_suites is None else comet_required_suites)
    for tag in required_tags:
        mx_t = mx_map.get(tag)
        cm_t = cm_map.get(tag)
        if not isinstance(mx_t, Mapping) or not isinstance(cm_t, Mapping):
            return False
        for sn in required_suites:
            mx_vals = mx_t.get(sn)
            cm_vals = cm_t.get(sn)
            if not isinstance(mx_vals, list) or len(mx_vals) == 0:
                return False
            if not isinstance(cm_vals, list):
                return False
            if sn in comet_req_set and len(cm_vals) == 0:
                return False
    return True
