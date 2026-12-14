#!/usr/bin/env python3
"""
Offline backtest for P17 P4 (`dk_ocr_aux.db` + `DanishOcrLexiconSnapper v2`)
against `scripts/p17_ocr_raw_preds.json`.
"""

from __future__ import annotations

import argparse
import json
import os
import sys
from typing import Any, Dict, List, Mapping, Optional, Sequence, Tuple

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if SCRIPT_DIR not in sys.path:
    sys.path.insert(0, SCRIPT_DIR)

import p16_ocr_common as p16  # noqa: E402

NON_FULL_GT = frozenset({
    "wild_03_kbh_glass_reflect",
    "wild_05_kohberg_glare_bag",
    "wild_07_dsb_1944_timetable",
})


def _run_mode(
    rows: Mapping[str, Any],
    lexicon_db: str,
    aux_db: Optional[str],
    enable_v2: bool,
    proper_noun_core_db: Optional[str] = None,
    proper_noun_off_db: Optional[str] = None,
) -> Tuple[Dict[str, Any], Dict[str, Dict[str, Any]]]:
    snapper = p16.DanishOcrLexiconSnapperPy(
        lexicon_db,
        aux_db_path=aux_db,
        enable_v2=enable_v2,
        proper_noun_core_db=proper_noun_core_db,
        proper_noun_off_db=proper_noun_off_db,
    )
    per_sample: Dict[str, Dict[str, Any]] = {}
    da_full_cers: List[float] = []
    da_aeoas: List[float] = []
    da_terms: List[float] = []
    anti_cers: List[float] = []

    try:
        for sid, r in rows.items():
            gt = str(r["ground_truth"])
            raw = str(r["raw_pred"])
            rois = [(str(z), str(t)) for z, t in (r.get("roi_outputs") or [])]
            gate = p16.should_run_roi_pass(raw)
            merged = p16.merge_full_and_roi_texts(raw, rois if gate else [])
            grp = str(r.get("scene_group") or "unknown")
            if grp != "anti_reg_en_zh":
                out, changes = snapper.snap_document(merged)
            else:
                out, changes = merged, []

            m = p16.evaluate_ocr_sample(
                out,
                gt,
                p16.extract_hard_target_terms(gt),
                p16.extract_danish_aeoa_words(gt),
            )
            m["changes"] = changes
            m["scene_group"] = grp
            per_sample[sid] = m

            if grp in ("p12_orig_7", "p16_ext_da"):
                if sid not in NON_FULL_GT:
                    da_full_cers.append(float(m["cer"]))
                da_aeoas.append(float(m["danish_aeoa_acc"]))
                da_terms.append(float(m["hard_term_recall"]))
            elif grp == "anti_reg_en_zh":
                anti_cers.append(float(m["cer"]))
    finally:
        snapper.close()

    summary = {
        "n_da_full": len(da_full_cers),
        "n_da_all": len(da_aeoas),
        "n_anti": len(anti_cers),
        "cer_14": sum(da_full_cers) / max(1, len(da_full_cers)),
        "aeoa_17": sum(da_aeoas) / max(1, len(da_aeoas)),
        "hard_term_17": sum(da_terms) / max(1, len(da_terms)),
        "anti_reg_cer_20": sum(anti_cers) / max(1, len(anti_cers)),
    }
    return summary, per_sample


def run_backtest(
    preds_path: str,
    lexicon_db: str,
    aux_db: str,
    config_name: str = "p16_cand_q8_0",
    proper_noun_core_db: Optional[str] = None,
    proper_noun_off_db: Optional[str] = None,
) -> Tuple[bool, Dict[str, Any]]:
    with open(preds_path, "r", encoding="utf-8") as rf:
        all_preds = json.load(rf)
    rows = all_preds[config_name]

    base_sum, base_ps = _run_mode(rows, lexicon_db, None, enable_v2=False)
    noaux_sum, noaux_ps = _run_mode(rows, lexicon_db, None, enable_v2=True)
    v2_sum, v2_ps = _run_mode(
        rows,
        lexicon_db,
        aux_db,
        enable_v2=True,
        proper_noun_core_db=proper_noun_core_db,
        proper_noun_off_db=proper_noun_off_db,
    )

    checks: List[Tuple[str, bool, str]] = []

    base_repro_ok = (
        base_sum["cer_14"] <= 0.0253
        and abs(base_sum["aeoa_17"] - 0.7844) <= 0.0001
    )
    checks.append((
        "baseline_repro",
        base_repro_ok,
        f"cer_14={base_sum['cer_14']:.6f} (exp <= 0.0253, OTSL-cleaned), aeoa_17={base_sum['aeoa_17']:.6f} (exp 0.7844+-0.0001)",
    ))

    all_v2_changes = [chg for m in v2_ps.values() for chg in m["changes"]]
    forbidden = ("bevere -> bævere", "here -> høre", "tvar -> tvær")
    no_forbidden = all(f not in all_v2_changes for f in forbidden)
    checks.append(("v2_no_forbidden_false_snaps", no_forbidden, f"found={[f for f in forbidden if f in all_v2_changes]}"))

    umlaut_targets = (
        ("wild_04_schulstad_crumpled", "Tört -> Tørt"),
        ("ext_off_20005733", "Tört -> Tørt"),
        ("ext_off_20044350", "Tört -> Tørt"),
        ("ext_off_20044350", "för -> før"),
        ("ext_off_20106065", "Tört -> Tørt"),
    )
    umlaut_ok = all(chg in v2_ps[sid]["changes"] for sid, chg in umlaut_targets)
    checks.append((
        "v2_umlaut_fixes",
        umlaut_ok,
        f"missing={[(sid, chg) for sid, chg in umlaut_targets if chg not in v2_ps[sid]['changes']]}",
    ))

    preserved_targets = (
        ("wild_02_aarhus_flash_sign", "Miljo -> Miljø"),
        ("wild_05_kohberg_glare_bag", "rugbred -> rugbrød"),
        ("wild_05_kohberg_glare_bag", "abnet -> åbnet"),
        ("wild_05_kohberg_glare_bag", "Familierrugbred -> Familierrugbrød"),
        ("wild_04_schulstad_crumpled", "for -> før"),
        ("wild_05_kohberg_glare_bag", "for -> før"),
        ("ext_off_20005733", "for -> før"),
        ("ext_off_20106065", "for -> før"),
        ("ext_off_20107338", "for -> før"),
    )
    preserved_ok = all(chg in v2_ps[sid]["changes"] for sid, chg in preserved_targets)
    checks.append((
        "v2_preserved_positive_snaps",
        preserved_ok,
        f"missing={[(sid, chg) for sid, chg in preserved_targets if chg not in v2_ps[sid]['changes']]}",
    ))

    metrics_lift_ok = (
        v2_sum["cer_14"] < 0.02518
        and v2_sum["aeoa_17"] > 0.784444
        and v2_sum["hard_term_17"] >= 0.81078
    )
    checks.append((
        "v2_metrics_lift",
        metrics_lift_ok,
        f"cer_14={v2_sum['cer_14']:.6f}, aeoa_17={v2_sum['aeoa_17']:.6f}, hard_term_17={v2_sum['hard_term_17']:.6f}",
    ))

    noaux_ok = noaux_sum["cer_14"] <= base_sum["cer_14"] + 1e-9
    checks.append((
        "v2_noaux_non_regression",
        noaux_ok,
        f"noaux_cer_14={noaux_sum['cer_14']:.6f} <= base_cer_14={base_sum['cer_14']:.6f}",
    ))

    all_pass = all(ok for _, ok, _ in checks)
    report = {
        "config": config_name,
        "summary": {
            "baseline": base_sum,
            "v2_noaux": noaux_sum,
            "v2": v2_sum,
        },
        "checks": [{"name": n, "pass": ok, "detail": d} for n, ok, d in checks],
        "per_sample": {
            sid: {
                "scene_group": v2_ps[sid]["scene_group"],
                "baseline_cer": base_ps[sid]["cer"],
                "v2_cer": v2_ps[sid]["cer"],
                "delta_cer": round(v2_ps[sid]["cer"] - base_ps[sid]["cer"], 6),
                "baseline_aeoa": base_ps[sid]["danish_aeoa_acc"],
                "v2_aeoa": v2_ps[sid]["danish_aeoa_acc"],
                "baseline_changes": base_ps[sid]["changes"],
                "v2_noaux_changes": noaux_ps[sid]["changes"],
                "v2_changes": v2_ps[sid]["changes"],
            }
            for sid in rows.keys()
        },
    }
    return all_pass, report


def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    ap = argparse.ArgumentParser(description="DKApp P17 P4 Offline Backtest")
    ap.add_argument("--preds", default=os.path.join("scripts", "p17_ocr_raw_preds.json"))
    ap.add_argument("--lexicon-db", default=os.path.join("dkapp_p6_lexicon", "dk_lexicon_full_p14.db"))
    ap.add_argument("--aux-db", default=os.path.join("dkapp_p6_lexicon", "dk_ocr_aux.db"))
    ap.add_argument("--proper-nouns-core", default="")
    ap.add_argument("--proper-nouns-off", default="")
    ap.add_argument("--config", default="p16_cand_q8_0")
    ap.add_argument("--out-json", default="")
    return ap.parse_args(argv)


def main(argv: Optional[Sequence[str]] = None) -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
    args = parse_args(argv)
    ok, report = run_backtest(
        args.preds,
        args.lexicon_db,
        args.aux_db,
        args.config,
        proper_noun_core_db=args.proper_nouns_core or None,
        proper_noun_off_db=args.proper_nouns_off or None,
    )

    print("=== Summary (Mode 4 Merged -> Snapper) ===")
    for name in ("baseline", "v2_noaux", "v2"):
        s = report["summary"][name]
        print(
            f"  {name:9s} | CER(14)={s['cer_14']:.6f} | aeoa(17)={s['aeoa_17']:.6f} | "
            f"HardTerm(17)={s['hard_term_17']:.6f} | anti_reg(20)={s['anti_reg_cer_20']:.6f}"
        )

    print("\n=== Per-Sample Danish Deltas & Changes ===")
    for sid, r in report["per_sample"].items():
        if r["scene_group"] == "anti_reg_en_zh":
            continue
        print(
            f"  {sid:26s} | cer: {r['baseline_cer']:.6f} -> {r['v2_cer']:.6f} ({r['delta_cer']:+.6f}) "
            f"| aeoa: {r['baseline_aeoa']:.4f} -> {r['v2_aeoa']:.4f} | v2_changes={r['v2_changes']}"
        )

    print("\n=== Acceptance Checks ===")
    for chk in report["checks"]:
        tag = "PASS" if chk["pass"] else "FAIL"
        print(f"  [{tag}] {chk['name']}: {chk['detail']}")

    if args.out_json:
        with open(args.out_json, "w", encoding="utf-8") as wf:
            json.dump(report, wf, ensure_ascii=False, indent=2)

    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
