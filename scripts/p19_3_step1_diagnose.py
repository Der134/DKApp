#!/usr/bin/env python3
"""
DKApp P19.3 Step 1 — Zero-Retrain Diagnostics (~7 min on A100):
  1.1) CPU/GPU per-item attribution across `p8_Q8_0`, `m3_1_bf16`, `m3_2_ep1p5_{a128,a96,a80}`
       on `clean_pure` (FLEURS-50 / Wikt-9 [annotating #108 bad ref] / Wikt-8 / DA->EN-50;
       MetricX Ref + MetricX QE + COMET) and `holdout_160` (4-track, raw vs symmetric-norm, cloned vs non-cloned).
  1.2) 5-min zero-retrain empirical check of `normalize_danish_for_mt()` (1:1 mirror of
       `DanishMtPreNormalizer.kt`) on `v3 ep1p5_{a80,a96,a128}` across `nc_40`, `floor_20`,
       `holdout_160`, `clean_pure` (bare vs E2E strict bs=1).
"""

from __future__ import annotations

import argparse
import gc
import json
import sys
from pathlib import Path
from typing import Any, Dict, List, Mapping, Sequence, Tuple

import numpy as np

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import p17_mt_eval_fixes as mtf  # noqa: E402
import p18_common as p18c  # noqa: E402
import p19_common as p19c  # noqa: E402
import p19_m2_c3_ablation_2x2 as c3  # noqa: E402
import p19_m2_common as m2  # noqa: E402
import p19_m3_d1_d2_train_select as d12  # noqa: E402


def _load_eval_suites(repo_root: Path, p82_dir: Path) -> Dict[str, List[Dict[str, Any]]]:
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

    nc_40 = m2.load_jsonl_safe(repo_root / "p19_eval_sets" / "p19_num_clock_probe.jsonl")
    floor_20 = m2.load_jsonl_safe(repo_root / "p19_eval_sets" / "p19_floor_probe.jsonl")
    return {
        "clean_pure": clean_pure,
        "holdout_160": holdout_160,
        "p19_num_clock_probe": nc_40,
        "p19_floor_probe": floor_20,
    }


def _score_holdout_detailed(
    holdout_160: Sequence[Mapping[str, Any]],
    preds: Sequence[str],
    seen_keys: set[str],
    p82_mod: Any,
    label: str,
) -> Dict[str, Any]:
    p82_sum = p82_mod.score_p8_holdout_160(holdout_160, preds, label, p8_seen_keys=seen_keys)

    def _subset_metrics(idxs: Sequence[int]) -> Dict[str, Any]:
        sub_it = [holdout_160[i] for i in idxs]
        sub_pr = [preds[i] for i in idxs]
        constr = [(it, p) for it, p in zip(sub_it, sub_pr) if it.get("must_contain")]
        raw_hits = 0
        norm_hits = 0
        for it, p in constr:
            trk = str(it.get("track") or "")
            mcs = it["must_contain"]
            if trk == "glossary":
                raw_hits += int(all(str(mc).lower() in p.lower() for mc in mcs))
            else:
                raw_hits += int(any(str(mc).lower() in p.lower() for mc in mcs))
            norm_hits += int(p19c.must_contain_hit_symmetric(p, mcs, track=trk))
        zc = sum(
            1
            for it, h in zip(sub_it, sub_pr)
            if len(h) > 0
            and "\n\n" not in h
            and not any(b in h for b in ("解释", "注：", "Note:", "Translation:", "<think>"))
            and len(h) <= max(len(str(it.get("target") or it.get("gold_translation") or "")) * 2.2, 40)
        )
        return {
            "n": len(idxs),
            "constrained_n": len(constr),
            "raw_hit_pct": round(100.0 * raw_hits / max(1, len(constr)), 2) if constr else None,
            "norm_hit_pct": round(100.0 * norm_hits / max(1, len(constr)), 2) if constr else None,
            "zero_chatter_pct": round(100.0 * zc / max(1, len(idxs)), 2),
        }

    cloned_idxs: List[int] = []
    non_cloned_idxs: List[int] = []
    for i, it in enumerate(holdout_160):
        src_k = m2.norm_key(str(it.get("src") or it.get("clean_src") or ""))
        is_single_gl = (str(it.get("track") or "") == "glossary") and (len(it.get("glossary") or []) == 1)
        is_seen = bool(it.get("seen_in_p8")) or (src_k in seen_keys) or is_single_gl
        (cloned_idxs if is_seen else non_cloned_idxs).append(i)

    by_track = {}
    for trk in ("asr_spoken", "ocr_signs", "glossary", "zh_to_da"):
        t_idxs = [i for i, it in enumerate(holdout_160) if str(it.get("track") or "") == trk]
        by_track[trk] = _subset_metrics(t_idxs)

    return {
        "p82_summary": p82_sum,
        "by_track_raw_vs_norm": by_track,
        "cloned_split": _subset_metrics(cloned_idxs),
        "non_cloned_split": _subset_metrics(non_cloned_idxs),
    }


def run_step1(args: argparse.Namespace) -> Dict[str, Any]:
    import torch
    from transformers import AutoModelForCausalLM, AutoTokenizer

    repo_root = Path(args.repo_root).resolve()
    p19_dir = Path(args.p19_dir)
    p82_dir = Path(args.p82_dir)
    work_dir = Path(args.work_dir)
    out_dir = p19_dir / "p19_3_step1"
    out_dir.mkdir(parents=True, exist_ok=True)

    suites = _load_eval_suites(repo_root, p82_dir)
    clean_pure = suites["clean_pure"]
    holdout_160 = suites["holdout_160"]
    nc_40 = suites["p19_num_clock_probe"]
    floor_20 = suites["p19_floor_probe"]

    p82_mod = d12._load_p82_module_verified(p82_dir)
    seen_keys = set(json.loads((p82_dir / "p8_2_baseline_seen_keys.json").read_text(encoding="utf-8")))

    # --- 1.1 Per-item diagnosis from cached predictions ---
    diag_sources = {
        "p8_Q8_0": p19_dir / "archive_m3_1_v2" / "m3_final" / "preds_p8_Q8_0.json",
        "m3_1_bf16": p19_dir / "archive_m3_1_v2" / "m3_final" / "preds_p19_bf16.json",
        "m3_2_ep1p5_a128": p19_dir / "m3_d2_v3" / "preds_bf16_ep1p5_a128.json",
        "m3_2_ep1p5_a96": p19_dir / "m3_d2_v3" / "preds_bf16_ep1p5_a96.json",
        "m3_2_ep1p5_a80": p19_dir / "m3_d2_v3" / "preds_bf16_ep1p5_a80.json",
    }
    diag_payloads: Dict[str, Dict[str, Any]] = {}
    for m_tag, path in diag_sources.items():
        if not path.is_file():
            raise FileNotFoundError(f"Missing cached Step 1.1 prediction file: {path}")
        obj = json.loads(path.read_text(encoding="utf-8"))
        diag_payloads[m_tag] = {
            "preds_by_suite": {
                "clean_pure": list(obj["preds_by_suite"]["clean_pure"]),
                "holdout_160": list(obj["preds_by_suite"]["holdout_160"]),
            }
        }

    diag_suites = {"clean_pure": clean_pure, "holdout_160": holdout_160}
    mx_ref = c3._score_metricx_all({"clean_pure": clean_pure}, diag_payloads, force_qe=False)
    mx_qe = c3._score_metricx_all({"clean_pure": clean_pure}, diag_payloads, force_qe=True)
    cm_all = c3._score_comet_all(diag_suites, diag_payloads, work_dir)

    cp_summary: Dict[str, Any] = {}
    for m_tag in diag_payloads:
        mx_v = mx_ref[m_tag]["clean_pure"]
        qe_v = mx_qe[m_tag]["clean_pure"]
        cm_v = cm_all.get(m_tag, {}).get("clean_pure", [])
        cp_summary[m_tag] = {
            "overall_ref_mx": round(float(np.mean(mx_v)), 4),
            "overall_qe_mx": round(float(np.mean(qe_v)), 4),
            "overall_comet": round(float(np.mean(cm_v)), 4) if cm_v else None,
            **d12.compute_clean_pure_by_dir(clean_pure, mx_v, cm_v or None, qe_v),
        }

    # Worst item deltas: m3_2_ep1p5_a96 vs p8_Q8_0 & m3_1_bf16
    per_item_cp: List[Dict[str, Any]] = []
    for i, it in enumerate(clean_pure):
        sub_split = "da2zh_fleurs50" if i < 50 else ("da2en_50" if i < 100 else "da2zh_wikt9")
        per_item_cp.append({
            "idx": i,
            "sample_id": it.get("sample_id"),
            "split": sub_split,
            "bad_ref_annotated": (i == 108),
            "src": it.get("clean_src"),
            "ref": it.get("gold_translation"),
            "p8_pred": diag_payloads["p8_Q8_0"]["preds_by_suite"]["clean_pure"][i],
            "m3_1_pred": diag_payloads["m3_1_bf16"]["preds_by_suite"]["clean_pure"][i],
            "m3_2_a96_pred": diag_payloads["m3_2_ep1p5_a96"]["preds_by_suite"]["clean_pure"][i],
            "mx_ref": {t: mx_ref[t]["clean_pure"][i] for t in diag_payloads},
            "mx_qe": {t: mx_qe[t]["clean_pure"][i] for t in diag_payloads},
            "comet": {t: cm_all[t]["clean_pure"][i] for t in diag_payloads if t in cm_all and cm_all[t]["clean_pure"]},
            "delta_a96_minus_p8_ref_mx": round(mx_ref["m3_2_ep1p5_a96"]["clean_pure"][i] - mx_ref["p8_Q8_0"]["clean_pure"][i], 4),
            "delta_a96_minus_m31_ref_mx": round(mx_ref["m3_2_ep1p5_a96"]["clean_pure"][i] - mx_ref["m3_1_bf16"]["clean_pure"][i], 4),
        })

    worst_by_split = {}
    for sp in ("da2zh_fleurs50", "da2zh_wikt9", "da2en_50"):
        sub = [x for x in per_item_cp if x["split"] == sp]
        sub.sort(key=lambda x: -x["delta_a96_minus_p8_ref_mx"])
        worst_by_split[sp] = sub[:8]

    ho_summary = {
        m_tag: _score_holdout_detailed(holdout_160, diag_payloads[m_tag]["preds_by_suite"]["holdout_160"], seen_keys, p82_mod, m_tag)
        for m_tag in diag_payloads
    }

    asr_failures_a96: List[Dict[str, Any]] = []
    for i, it in enumerate(holdout_160):
        if str(it.get("track") or "") != "asr_spoken" or not it.get("must_contain"):
            continue
        p_a96 = diag_payloads["m3_2_ep1p5_a96"]["preds_by_suite"]["holdout_160"][i]
        p_p8 = diag_payloads["p8_Q8_0"]["preds_by_suite"]["holdout_160"][i]
        raw_ok = any(str(mc).lower() in p_a96.lower() for mc in it["must_contain"])
        norm_ok = p19c.must_contain_hit_symmetric(p_a96, it["must_contain"], track="asr_spoken")
        if not raw_ok or not norm_ok:
            asr_failures_a96.append({
                "idx": i,
                "src": it.get("src"),
                "ref": it.get("target"),
                "must_contain": it.get("must_contain"),
                "p8_pred": p_p8,
                "a96_pred": p_a96,
                "raw_ok": raw_ok,
                "norm_ok": norm_ok,
            })

    diag_report = {
        "p16_wild_real_150_accessed": False,
        "halvotte_108_note": "clean_pure[108] gold_translation has bad ref '8 点前' for Danish 'halvotte' (=07:30); annotated without mutating frozen file.",
        "clean_pure_summary": cp_summary,
        "clean_pure_worst_regressions_by_split": worst_by_split,
        "holdout_160_summary": ho_summary,
        "holdout_160_asr_failures_a96": asr_failures_a96,
    }
    m2.atomic_write_json(out_dir / "p19_3_step1_diagnosis.json", diag_report, write_sha256=True)

    md_1 = [
        "# DKApp P19.3 Step 1.1 零重训逐题诊断报告\n",
        "- **注记**：`clean_pure[108]` (`halvotte`) 参考译文误写为 `8 点前`（丹麦语实为 `7点半`）；本诊断保留原始冻结文件零改动并单列 `wikt8_excl108`。\n",
        "## `clean_pure` 五轨对比（Ref-MX / QE-MX / COMET，分列 FLEURS-50 / Wikt-9 / Wikt-8 / DA->EN-50）",
        "| Model | Overall Ref/QE/COMET | FLEURS-50 Ref/QE/COMET | Wikt-9 (Wikt-8 excl #108) Ref | DA->EN-50 Ref/QE/COMET |",
        "|---|---|---|---|---|",
    ]
    for m_tag in diag_sources:
        s = cp_summary[m_tag]
        md_1.append(
            f"| `{m_tag}` | {s['overall_ref_mx']}/{s['overall_qe_mx']}/{s['overall_comet']} | "
            f"{s['da2zh_fleurs50_mx']}/{s['da2zh_fleurs50_qe_mx']}/{s['da2zh_fleurs50_comet']} | "
            f"{s['da2zh_wikt9_mx']} ({s['da2zh_wikt8_excl108_mx']}) | "
            f"{s['da2en_mx']}/{s['da2en_qe_mx']}/{s['da2en_comet']} |"
        )
    md_1.append("\n## `holdout_160` 4 轨与 Raw vs 对称规范化对照")
    md_1.append("| Model | ASR Raw/Norm % | OCR Raw/Norm % | Glossary Raw/Norm % | Cloned Raw/Norm % | Non-Cloned Raw/Norm % | ZeroChatter % |")
    md_1.append("|---|---|---|---|---|---|---|")
    for m_tag in diag_sources:
        h = ho_summary[m_tag]
        bt = h["by_track_raw_vs_norm"]
        cl, ncl = h["cloned_split"], h["non_cloned_split"]
        zc = h["p82_summary"].get("ALL_160", {}).get("zero_chatter_pct", "-")
        md_1.append(
            f"| `{m_tag}` | {bt['asr_spoken']['raw_hit_pct']}/{bt['asr_spoken']['norm_hit_pct']} | "
            f"{bt['ocr_signs']['raw_hit_pct']}/{bt['ocr_signs']['norm_hit_pct']} | "
            f"{bt['glossary']['raw_hit_pct']}/{bt['glossary']['norm_hit_pct']} | "
            f"{cl['raw_hit_pct']}/{cl['norm_hit_pct']} | {ncl['raw_hit_pct']}/{ncl['norm_hit_pct']} | {zc} |"
        )
    m2.atomic_write_bytes(out_dir / "p19_3_step1_diagnosis.md", ("\n".join(md_1) + "\n").encode("utf-8"), write_sha256=True)

    # --- 1.2 Zero-retrain E2E DanishMtPreNormalizer empirical test on v3 ep1p5_{a80,a96,a128} ---
    base_dir = work_dir / "hy_mt3_1p8b_base"
    if not base_dir.is_dir():
        base_dir = Path("/content/dkapp_p18_work/hy_mt3_1p8b_base")
    ckpt_p = p19_dir / "ckpts_v3" / "p19_lora_v3_ep1p5.pt"
    if not ckpt_p.is_file():
        raise FileNotFoundError(f"Missing v3 ep1p5 checkpoint: {ckpt_p}")

    e2e_meta: Dict[str, Dict[str, Any]] = {}
    for s_name, s_items in suites.items():
        changed_idxs: List[int] = []
        changed_prompts: List[str] = []
        for idx, it in enumerate(s_items):
            tl = str(it.get("target_lang") or "中文")
            raw_src = str(it.get("clean_src") or it.get("src") or "")
            norm_src = p19c.normalize_danish_for_mt(raw_src, tl)
            if norm_src != raw_src:
                changed_idxs.append(idx)
                changed_prompts.append(mtf.build_hymt3_prompt(norm_src, tl, it.get("glossary") or []))
        e2e_meta[s_name] = {"changed_idxs": changed_idxs, "changed_prompts": changed_prompts}

    tokenizer = AutoTokenizer.from_pretrained(str(base_dir))
    try:
        model = AutoModelForCausalLM.from_pretrained(str(base_dir), dtype=torch.bfloat16, device_map="cuda")
    except TypeError:
        model = AutoModelForCausalLM.from_pretrained(str(base_dir), torch_dtype=torch.bfloat16, device_map="cuda")
    c3._inject_lora(model, r=64, alpha=128.0, dropout=0.10)
    ckpt = torch.load(str(ckpt_p), map_location="cpu", weights_only=False)
    d12._load_lora_state_dict(model, ckpt["lora_state_dict"])
    model.eval()

    prenorm_payloads: Dict[str, Dict[str, Any]] = {}
    for cand_tag, alpha_eff in (("ep1p5_a128", 128.0), ("ep1p5_a96", 96.0), ("ep1p5_a80", 80.0)):
        d12._set_lora_alpha_eff(model, alpha_eff)
        bare_preds: Dict[str, List[str]] = {}
        e2e_preds: Dict[str, List[str]] = {}
        for s_name, s_items in suites.items():
            prompts = [str(it["prompt"]) for it in s_items]
            b_out, _ = c3._generate_bf16_with_leftpad_gate(
                model, tokenizer, prompts, batch_size=16, max_new_tokens=384, use_llamacpp_penalty=True, force_bs1=True
            )
            bare_preds[s_name] = b_out
            e_out = list(b_out)
            ch_prompts = e2e_meta[s_name]["changed_prompts"]
            if ch_prompts:
                c_out, _ = c3._generate_bf16_with_leftpad_gate(
                    model, tokenizer, ch_prompts, batch_size=16, max_new_tokens=384, use_llamacpp_penalty=True, force_bs1=True
                )
                for idx, val in zip(e2e_meta[s_name]["changed_idxs"], c_out):
                    e_out[idx] = val
            e2e_preds[s_name] = e_out
            print(f"[STEP1.2] {cand_tag} {s_name}: bare={len(b_out)}, e2e_changed={len(ch_prompts)}", flush=True)
        prenorm_payloads[f"{cand_tag}_bare"] = {"preds_by_suite": bare_preds}
        prenorm_payloads[f"{cand_tag}_e2e"] = {"preds_by_suite": e2e_preds}

    del model
    gc.collect()
    torch.cuda.empty_cache()

    pn_mx_ref = c3._score_metricx_all({"clean_pure": clean_pure}, prenorm_payloads, force_qe=False)
    pn_mx_qe = c3._score_metricx_all({"clean_pure": clean_pure}, prenorm_payloads, force_qe=True)
    pn_cm = c3._score_comet_all({"clean_pure": clean_pure}, prenorm_payloads, work_dir)

    prenorm_summary: Dict[str, Any] = {}
    for cand_tag in ("ep1p5_a128", "ep1p5_a96", "ep1p5_a80"):
        row_s: Dict[str, Any] = {}
        for mode_k in ("bare", "e2e"):
            pk = f"{cand_tag}_{mode_k}"
            preds_m = prenorm_payloads[pk]["preds_by_suite"]
            nc_r = p19c.score_num_clock_probe(nc_40, preds_m["p19_num_clock_probe"])
            fl_r = p19c.score_floor_probe(floor_20, preds_m["p19_floor_probe"])
            ho_r = _score_holdout_detailed(holdout_160, preds_m["holdout_160"], seen_keys, p82_mod, pk)
            mx_v = pn_mx_ref[pk]["clean_pure"]
            qe_v = pn_mx_qe[pk]["clean_pure"]
            cm_v = pn_cm.get(pk, {}).get("clean_pure", [])
            row_s[mode_k] = {
                "nc_40_acc": nc_r["accuracy"],
                "nc_40_by_cat": nc_r["by_category"],
                "floor_20_acc": fl_r["accuracy"],
                "holdout_160": ho_r,
                "clean_pure_ref_mx": round(float(np.mean(mx_v)), 4),
                "clean_pure_qe_mx": round(float(np.mean(qe_v)), 4),
                "clean_pure_comet": round(float(np.mean(cm_v)), 4) if cm_v else None,
                "clean_pure_by_dir": d12.compute_clean_pure_by_dir(clean_pure, mx_v, cm_v or None, qe_v),
            }
        prenorm_summary[cand_tag] = row_s

    prenorm_report = {
        "p16_wild_real_150_accessed": False,
        "force_bs1": True,
        "changed_counts_by_suite": {k: len(v["changed_idxs"]) for k, v in e2e_meta.items()},
        "summary_bare_vs_e2e": prenorm_summary,
    }
    m2.atomic_write_json(out_dir / "p19_3_step1_prenorm_ablation.json", prenorm_report, write_sha256=True)

    md_2 = [
        "# DKApp P19.3 Step 1.2 零重训 `DanishMtPreNormalizer` 裸模 vs 端到端实证 (`v3 ep1p5`, `strict_bs1`)\n",
        f"- **各套件被预归一化改写条数**: `{prenorm_report['changed_counts_by_suite']}`\n",
        "| Candidate | Mode | nc_40 | floor_20 | holdout ASR Raw/Norm % | clean_pure Ref/QE/COMET |",
        "|---|---|---:|---:|---|---|",
    ]
    for cand_tag in ("ep1p5_a128", "ep1p5_a96", "ep1p5_a80"):
        for mode_k in ("bare", "e2e"):
            r = prenorm_summary[cand_tag][mode_k]
            asr = r["holdout_160"]["by_track_raw_vs_norm"]["asr_spoken"]
            md_2.append(
                f"| `{cand_tag}` | `{mode_k}` | {r['nc_40_acc']} | {r['floor_20_acc']} | "
                f"{asr['raw_hit_pct']}%/{asr['norm_hit_pct']}% | "
                f"{r['clean_pure_ref_mx']}/{r['clean_pure_qe_mx']}/{r['clean_pure_comet']} |"
            )
    m2.atomic_write_bytes(out_dir / "p19_3_step1_prenorm_ablation.md", ("\n".join(md_2) + "\n").encode("utf-8"), write_sha256=True)
    print(f"[STEP 1 DONE] Outputs written to {out_dir}", flush=True)
    return {"diagnosis": diag_report, "prenorm": prenorm_report}


def main(argv: Sequence[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="P19.3 Step 1: Zero-Retrain Diagnosis & PreNormalizer Empirical Test")
    ap.add_argument("--repo-root", default="/content/DKApp")
    ap.add_argument("--p19-dir", default="/content/drive/MyDrive/dkapp_p19_surgical")
    ap.add_argument("--p82-dir", default="/content/drive/MyDrive/dkapp_p8_2_surgical")
    ap.add_argument("--work-dir", default="/content/p19_work")
    args = ap.parse_args(argv)
    run_step1(args)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
