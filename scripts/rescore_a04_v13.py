#!/usr/bin/env python3
"""
Stage 1D A04 Rescore Script (non-blind materials only).
Compares legacy `p19_common.score_num_clock_probe` vs `p19_common_v13.score_num_clock_probe`
on locally cached P19.2 v3 BF16 `p19_num_clock_probe` predictions, and records non-blind
P8 suite availability from `m3_per_item_preds_and_scores.json` (STRICTLY excluding blind
`p16_wild_real_150*`).
"""
from __future__ import annotations

import hashlib
import json
import sys
from pathlib import Path
from typing import Any, Dict, List

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "scripts"))

import p19_common as old_c  # noqa: E402
import p19_common_v13 as new_c  # noqa: E402

OUT_JSON = ROOT / "docs/p8_stabilize/a04_rescore_diff.json"
ALLOWED_M3_NON_BLIND_SUITES = ("clean_pure", "p11_aligned", "p16_wild_dev_17")


def _sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def _load_jsonl(path: Path) -> List[Dict[str, Any]]:
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]


def main() -> None:
    old_items = _load_jsonl(ROOT / "p19_eval_sets/p19_num_clock_probe.jsonl")
    new_items = _load_jsonl(ROOT / "p19_eval_sets/p19_num_clock_probe_v13.jsonl")

    nc_comparisons: Dict[str, Any] = {}
    for fname in ("preds_bf16_ep1p5_a128.json", "preds_bf16_ep2p0_a128.json"):
        p = ROOT / "local_readonly_cache/p19_m3_2_review" / fname
        payload = json.loads(p.read_text(encoding="utf-8"))
        preds = payload["preds_by_suite"]["p19_num_clock_probe"]
        old_res = old_c.score_num_clock_probe(old_items, preds)
        new_full = new_c.score_num_clock_probe(new_items, preds, mode="full")
        new_num = new_c.score_num_clock_probe(new_items, preds, mode="numeric_probe")

        diffs = []
        for o_it, n_it, nm_it in zip(old_res["per_item"], new_full["per_item"], new_num["per_item"]):
            if o_it["ok"] != n_it["ok"] or n_it["status"] == "MANUAL_REVIEW" or o_it["ok"] != nm_it["ok"]:
                diffs.append(
                    {
                        "id": o_it["id"],
                        "category": o_it["category"],
                        "src": n_it["src"],
                        "pred": o_it["pred"],
                        "old_ok": o_it["ok"],
                        "new_full_status": n_it["status"],
                        "new_full_reasons": n_it["reasons"],
                        "new_numeric_probe_status": nm_it["status"],
                        "new_numeric_probe_reasons": nm_it["reasons"],
                    }
                )
        nc_comparisons[payload["tag"]] = {
            "source_file": str(p.relative_to(ROOT)).replace("\\", "/"),
            "source_sha256": _sha256(p),
            "old_hits": old_res["hits"],
            "old_total": old_res["total"],
            "old_accuracy": old_res["accuracy"],
            "new_full_hits": new_full["hits"],
            "new_full_total": new_full["total"],
            "new_full_accuracy": new_full["accuracy"],
            "new_full_manual_review_count": new_full["manual_review_count"],
            "new_numeric_probe_hits": new_num["hits"],
            "new_numeric_probe_total": new_num["total"],
            "new_numeric_probe_accuracy": new_num["accuracy"],
            "new_full_by_category": new_full["by_category"],
            "per_item_diffs": diffs,
        }

    # Inventory non-blind P8 suites strictly excluding blind p16_wild_real_150*
    m3_path = ROOT / "local_readonly_cache/p19_m3_review/m3_per_item_preds_and_scores.json"
    m3_data = json.loads(m3_path.read_text(encoding="utf-8"))
    p8_non_blind_inventory: Dict[str, Any] = {}
    for run_key in ("p8_Q8_0", "p8_Q4_K_M", "p8_IQ4_XS"):
        rp = m3_data.get("run_payloads", {}).get(run_key)
        if not rp:
            continue
        suites = rp.get("preds_by_suite", {})
        suite_summary = {}
        for sname in ALLOWED_M3_NON_BLIND_SUITES:
            if sname in suites:
                suite_summary[sname] = {
                    "count": len(suites[sname]),
                    "non_empty_count": sum(1 for x in suites[sname] if str(x or "").strip()),
                }
        p8_non_blind_inventory[run_key] = {
            "gguf_sha256": rp.get("gguf_sha256"),
            "has_p19_num_clock_probe": "p19_num_clock_probe" in suites,
            "excluded_blind_suites": sorted(k for k in suites.keys() if k.startswith("p16_wild_real_150")),
            "non_blind_suites_checked": suite_summary,
        }

    # G10 3-layer entrypoint breakdown (R06: never conflate core vs probe vs full training filter)
    import re
    verbatim_verify_8 = [
        ("120,50 kr.", "120.99丹麦克朗", False),
        ("120 kr.", "120.99丹麦克朗", False),
        ("3.500 kr.", "3500丹麦克朗", True),
        ("Mød mig klokken fem i halv fem.", "请在4:30见我。", False),
        ("hundrede og en halv krone", "101克朗", False),
        ("hundrede og en halv krone", "100.5克朗", True),
        ("Vi ses halv 4.", "3:30见。", True),
        ("Mød mig halv fem og halv seks.", "4:30和5:30见。", True),
    ]
    per_item_verify_8 = []
    core_matched = 0
    full_matched = 0
    for src, hyp, exp_ok in verbatim_verify_8:
        c_det = new_c._evaluate_core(src, hyp, "中文", mode="full")
        v_det = new_c.verify_num_clock_translation(src, hyp, "中文", return_detail=True)
        if c_det["ok"] == exp_ok:
            core_matched += 1
        if v_det["ok"] == exp_ok:
            full_matched += 1
        per_item_verify_8.append(
            {
                "src": src,
                "hyp": hyp,
                "expected_ok": exp_ok,
                "core_ok": c_det["ok"],
                "core_reasons": c_det["reasons"],
                "full_verify_ok": v_det["ok"],
                "full_verify_reasons": v_det["reasons"],
            }
        )

    probe_nc_cases = (
        ["50", "60", "70", "80", "90", "51", "63", "75", "88", "99", "270", "84"]
        + [f"{h}:30" for h in [12] + list(range(1, 12))]
        + ["7:45", "9:15", "9:45", "2:15", "4:45", "12:15"]
        + ["第7周", "第14周", "第23周", "第38周", "week 49"]
        + [f"{n} DKK" for n in (450, 3500, 120, 48, 295)]
    )
    prepend_wrong = [re.sub(r"\d+", r"6\g<0>", s, count=1) for s in probe_nc_cases]
    append_wrong = [re.sub(r"\d+(?!.*\d)", r"\g<0>6", s, count=1) for s in probe_nc_cases]
    old_pre = old_c.score_num_clock_probe(old_items, prepend_wrong)
    old_suf = old_c.score_num_clock_probe(old_items, append_wrong)
    new_gold = new_c.score_num_clock_probe(new_items, [it["gold_translation"] for it in new_items], mode="full")
    equiv_items = _load_jsonl(ROOT / "p19_eval_sets/p19_num_clock_equiv_40_v13.jsonl")
    new_equiv = new_c.score_num_clock_probe(new_items, [it["equiv_translation"] for it in equiv_items], mode="full")
    new_cases = new_c.score_num_clock_probe(new_items, probe_nc_cases, mode="numeric_probe")
    new_pre_num = new_c.score_num_clock_probe(new_items, prepend_wrong, mode="numeric_probe")
    new_suf_num = new_c.score_num_clock_probe(new_items, append_wrong, mode="numeric_probe")
    new_pre_full = new_c.score_num_clock_probe(new_items, prepend_wrong, mode="full")
    new_suf_full = new_c.score_num_clock_probe(new_items, append_wrong, mode="full")

    g10_three_layer_summary = {
        "layer1_numeric_core_verbatim_8": {
            "matched": core_matched,
            "total": len(verbatim_verify_8),
        },
        "layer2_score_num_clock_probe": {
            "gold": f"{new_gold['hits']}/{new_gold['total']}",
            "equiv": f"{new_equiv['hits']}/{new_equiv['total']}",
            "probe_nc_cases": f"{new_cases['hits']}/{new_cases['total']}",
            "probe_nc_wrong_numeric_probe": f"{new_pre_num['hits'] + new_suf_num['hits']}/80",
            "probe_nc_wrong_full": f"{new_pre_full['hits'] + new_suf_full['hits']}/80",
            "legacy_probe_nc_wrong": f"{old_pre['hits'] + old_suf['hits']}/80",
            "manual_review_count": new_gold["manual_review_count"] + new_equiv["manual_review_count"],
        },
        "layer3_verify_full_entrypoint_verbatim_8": {
            "matched": full_matched,
            "total": len(verbatim_verify_8),
            "divergence": {
                "src": "Vi ses halv 4.",
                "hyp": "3:30见。",
                "rule": "p18_common.py:1026 target_script_ok (cjk >= 2 when src_lat >= 6)",
                "reasons": ["target_script_failed"],
                "status": "PENDING_PRODUCT_DECISION",
            },
        },
        "per_item_verify_8": per_item_verify_8,
    }

    out = {
        "evaluator_version": new_c.VERSION,
        "legacy_evaluator_sha256": _sha256(ROOT / "scripts/p19_common.py"),
        "new_evaluator_sha256": _sha256(ROOT / "scripts/p19_common_v13.py"),
        "old_probe_sha256": _sha256(ROOT / "p19_eval_sets/p19_num_clock_probe.jsonl"),
        "new_probe_sha256": _sha256(ROOT / "p19_eval_sets/p19_num_clock_probe_v13.jsonl"),
        "p8_nc40_per_item_predictions_available": False,
        "m3_3_audit_preds_available": False,
        "notes": (
            "本地仓库及 local_readonly_cache 中不存在 P8 的 p19_num_clock_probe (nc_40) 逐题预测文件，"
            "亦不存在 scratch/m3_3_audit 归档目录。"
            "下方对比基于本地仅存的 P19.2 v3 BF16 (ep1p5_a128 / ep2p0_a128) 裸模 nc_40 预测；"
            "m3_per_item_preds_and_scores.json 仅盘点非盲集 (clean_pure, p11_aligned, p16_wild_dev_17)，"
            "严格排除盲测集 p16_wild_real_150*。"
        ),
        "g10_three_layer_summary": g10_three_layer_summary,
        "p19_2_v3_bf16_nc40_rescore": nc_comparisons,
        "p8_non_blind_m3_inventory": p8_non_blind_inventory,
    }
    OUT_JSON.parent.mkdir(parents=True, exist_ok=True)
    OUT_JSON.write_text(json.dumps(out, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"WROTE {OUT_JSON} ({OUT_JSON.stat().st_size} B)")
    for tag, rec in nc_comparisons.items():
        print(
            f"  {tag}: old={rec['old_hits']}/{rec['old_total']} ({rec['old_accuracy']}) | "
            f"v13_full={rec['new_full_hits']}/{rec['new_full_total']} ({rec['new_full_accuracy']}) | "
            f"v13_num={rec['new_numeric_probe_hits']}/{rec['new_numeric_probe_total']} ({rec['new_numeric_probe_accuracy']}) | "
            f"diffs={len(rec['per_item_diffs'])}"
        )


if __name__ == "__main__":
    main()
