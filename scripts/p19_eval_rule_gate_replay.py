#!/usr/bin/env python3
"""
DKApp P19 M1 Replay Verification: Old `p18_rule_pass` vs New `p19_rule_pass`.

Reads ONLY from `local_readonly_cache/p18_p8_snapshot/` and outputs
`p19_m1_rule_gate_report.json` + `p19_m1_rule_gate_report.md` there.
"""

from __future__ import annotations

import importlib.util
import json
import os
import sys
from pathlib import Path
from typing import Any, Dict, List, Mapping, Sequence, Tuple

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import p18_common as p18c  # noqa: E402


def _load_validate_fn(p82_path: Path):
    import ast
    import re

    src_text = p82_path.read_text(encoding="utf-8")
    tree = ast.parse(src_text, filename=str(p82_path))
    wanted_names = {
        "normalize_target_lang",
        "DANISH_ONES",
        "DANISH_TEENS",
        "DANISH_TENS",
        "HALF_HOUR_WORDS",
        "ZH_DIGITS",
        "_danish_num_word",
        "DANISH_WORD_TO_NUM",
        "_int_to_zh",
        "validate_danish_rules",
    }
    ns: Dict[str, Any] = {"re": re, "Dict": Dict}
    for node in tree.body:
        name = None
        if isinstance(node, ast.FunctionDef):
            name = node.name
        elif isinstance(node, ast.Assign):
            for t in node.targets:
                if isinstance(t, ast.Name):
                    name = t.id
        elif isinstance(node, ast.AnnAssign) and isinstance(node.target, ast.Name):
            name = node.target.id
        if name in wanted_names:
            mod_ast = ast.Module(body=[node], type_ignores=[])
            exec(compile(mod_ast, str(p82_path), "exec"), ns)
    return ns["validate_danish_rules"]


def _load_jsonl(path: Path) -> List[Dict[str, Any]]:
    rows: List[Dict[str, Any]] = []
    with open(path, "r", encoding="utf-8") as rf:
        for line in rf:
            s = line.strip()
            if s:
                rows.append(json.loads(s))
    return rows


def _eval_suite_gold(
    rows: Sequence[Mapping[str, Any]],
    validate_fn: Any,
    *,
    src_key: str = "clean_src",
) -> Dict[str, Any]:
    total = 0
    p18_ok = 0
    p19_ok = 0
    p19_failures: List[Dict[str, Any]] = []
    for idx, r in enumerate(rows):
        ref = r.get("ref") or r.get("reference") or r.get("gold_translation") or r.get("target")
        if ref is None or not str(ref).strip():
            continue
        src = str(r.get(src_key) or r.get("src") or "")
        tl = str(r.get("target_lang") or "中文")
        ref_s = str(ref)
        total += 1
        if p18c.p18_rule_pass(validate_fn, src, ref_s, tl):
            p18_ok += 1
        det = p18c.evaluate_p19_rule_detail(validate_fn, src, ref_s, tl)
        if det["ok"]:
            p19_ok += 1
        else:
            p19_failures.append(
                {
                    "id": r.get("id") or r.get("sample_id") or idx,
                    "tl": tl,
                    "reasons": det["reasons"],
                    "src_head": src[:100],
                    "ref_head": ref_s[:100],
                }
            )
    return {
        "n": total,
        "p18_pass": p18_ok,
        "p18_rate": round(p18_ok / max(1, total), 4),
        "p19_pass": p19_ok,
        "p19_rate": round(p19_ok / max(1, total), 4),
        "p19_failures": p19_failures,
    }


def _eval_hyps(
    rows: Sequence[Mapping[str, Any]],
    preds: Sequence[str],
    validate_fn: Any,
) -> Dict[str, Any]:
    if len(rows) != len(preds):
        raise ValueError(f"Row/pred count mismatch: {len(rows)} vs {len(preds)}")
    total = len(rows)
    p18_ok = 0
    p19_ok = 0
    fail_examples: List[Dict[str, Any]] = []
    for idx, (r, pred) in enumerate(zip(rows, preds)):
        input_src = str(r.get("noisy_src") or r.get("src") or r.get("clean_src") or "")
        tl = str(r.get("target_lang") or "中文")
        if p18c.p18_rule_pass(validate_fn, input_src, pred, tl):
            p18_ok += 1
        det = p18c.evaluate_p19_rule_detail(validate_fn, input_src, pred, tl)
        if det["ok"]:
            p19_ok += 1
        else:
            fail_examples.append(
                {
                    "id": r.get("id") or r.get("sample_id") or idx,
                    "tl": tl,
                    "reasons": det["reasons"],
                    "pred_head": str(pred)[:80],
                }
            )
    return {
        "n": total,
        "p18_pass": p18_ok,
        "p18_rate": round(p18_ok / max(1, total), 4),
        "p19_pass": p19_ok,
        "p19_rate": round(p19_ok / max(1, total), 4),
        "p19_fail_count": total - p19_ok,
        "p19_fail_rate": round((total - p19_ok) / max(1, total), 4),
        "fail_examples": fail_examples[:15],
    }


def main() -> int:
    snap = REPO_ROOT / "local_readonly_cache" / "p18_p8_snapshot"
    validate_fn = _load_validate_fn(snap / "dkapp_p8_2_g4_surgical.py")

    clean_rows = _load_jsonl(snap / "p8_2_eval_clean_pure.jsonl")
    p11_rows = _load_jsonl(snap / "p8_2_eval_p11_aligned.jsonl")
    wild_150_rows = _load_jsonl(snap / "p16_wild_real_150.jsonl")
    dev_17_rows = _load_jsonl(snap / "p16_wild_dev_17.jsonl")
    hyps = json.loads((snap / "p18_alpha_sweep_hyps.json").read_text(encoding="utf-8"))

    gold_report = {
        "clean_pure": _eval_suite_gold(clean_rows, validate_fn, src_key="clean_src"),
        "p11_aligned": _eval_suite_gold(p11_rows, validate_fn, src_key="noisy_src"),
        "p11_aligned_clean_src": _eval_suite_gold(p11_rows, validate_fn, src_key="clean_src"),
        "p16_wild_real_150": _eval_suite_gold(wild_150_rows, validate_fn, src_key="clean_src"),
        "p16_wild_dev_17": _eval_suite_gold(dev_17_rows, validate_fn, src_key="clean_src"),
    }

    cand_report: Dict[str, Any] = {}
    for cand_tag in ("alpha_0.00", "alpha_1.00", "p8_q8_jni"):
        suites_map = hyps[cand_tag]["suites"]
        cand_report[cand_tag] = {}
        if "p16_wild_real_150" in suites_map:
            cand_report[cand_tag]["p16_wild_real_150"] = _eval_hyps(
                wild_150_rows, suites_map["p16_wild_real_150"], validate_fn
            )
        if "p16_wild_dev_17" in suites_map:
            cand_report[cand_tag]["p16_wild_dev_17"] = _eval_hyps(
                dev_17_rows, suites_map["p16_wild_dev_17"], validate_fn
            )

    report = {"gold_suites": gold_report, "candidates": cand_report}
    out_json = snap / "p19_m1_rule_gate_report.json"
    out_json.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    md_lines = [
        "# P19 M1 Rule Gate Replay Report (`p18_rule_pass` vs `p19_rule_pass`)",
        "",
        "## 1. Gold Reference Self-Check (4 Primary Suites + dev_17)",
        "| Suite | N | Old `p18_rule_pass` | New `p19_rule_pass` | Gate (>= 0.98) |",
        "| --- | ---: | ---: | ---: | --- |",
    ]
    for sname, sres in gold_report.items():
        ok = "PASS" if sres["p19_rate"] >= 0.98 else "FAIL"
        md_lines.append(
            f"| `{sname}` | {sres['n']} | {sres['p18_rate']:.4f} ({sres['p18_pass']}) | "
            f"{sres['p19_rate']:.4f} ({sres['p19_pass']}) | {ok} |"
        )

    md_lines.extend(
        [
            "",
            "## 2. Candidate Replay (`alpha_0.00` FP Check vs `alpha_1.00` Early-EOS Interception)",
            "| Candidate | Suite | N | Old `p18_rule_pass` | New `p19_rule_pass` | Intercepted / Fail Rate |",
            "| --- | --- | ---: | ---: | ---: | ---: |",
        ]
    )
    for ctag, smap in cand_report.items():
        for sname, sres in smap.items():
            md_lines.append(
                f"| `{ctag}` | `{sname}` | {sres['n']} | {sres['p18_rate']:.4f} ({sres['p18_pass']}) | "
                f"{sres['p19_rate']:.4f} ({sres['p19_pass']}) | {sres['p19_fail_count']}/{sres['n']} ({sres['p19_fail_rate']*100:.1f}%) |"
            )

    out_md = snap / "p19_m1_rule_gate_report.md"
    out_md.write_text("\n".join(md_lines) + "\n", encoding="utf-8")
    print("\n".join(md_lines))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
