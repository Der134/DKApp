#!/usr/bin/env python3
"""G10 self-check suite for `scripts/p19_common_v13.py` (unittest)."""
from __future__ import annotations

import hashlib
import json
import re
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "scripts"))

import p19_common_v13 as v13  # noqa: E402

IMMUTABLE_EXPECTED = {
    "DKApp_研发执行方案_v1.3.1.md": (
        71621,
        "e175b998ed65f5d0bc5bbe4a0685f2c59772d9426dd2fdfe93cb81afe96299cd",
    ),
    "scripts/p17_mt_eval_fixes.py": (
        9313,
        "8b2535d97e86df10b62b0e9aece99dd78d4b521f8378a74ea5bc9a665eea69ee",
    ),
    "p19_eval_sets/p19_num_clock_probe.jsonl": (
        23361,
        "d2a79e23b53d82595f6b44764db1eb4d102becebeab9882e09cccfac5315075d",
    ),
    "scripts/p19_common.py": (
        38766,
        "1e59783737f4357c594700af9a0add606f09bb13279c3a2f6ad67f6ba8e5dc56",
    ),
}

_FIRST_ARABIC_RE = re.compile(r"\d+")


def _load_jsonl(path: Path) -> list[dict]:
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]


def _sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


class TestP19CommonV13(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.probe_items = _load_jsonl(ROOT / "p19_eval_sets/p19_num_clock_probe_v13.jsonl")
        cls.equiv_items = _load_jsonl(ROOT / "p19_eval_sets/p19_num_clock_equiv_40_v13.jsonl")

    def test_01_immutable_originals_unchanged(self) -> None:
        for rel, (exp_size, exp_sha) in IMMUTABLE_EXPECTED.items():
            p = ROOT / rel
            self.assertEqual(p.stat().st_size, exp_size, f"Size changed for {rel}")
            self.assertEqual(_sha256(p), exp_sha, f"SHA-256 changed for {rel}")

    def test_02_gold_40_of_40(self) -> None:
        golds = [it["gold_translation"] for it in self.probe_items]
        res = v13.score_num_clock_probe(self.probe_items, golds, mode="full")
        self.assertEqual(res["total"], 40)
        self.assertEqual(res["manual_review_count"], 0)
        self.assertEqual(
            res["hits"],
            40,
            f"Gold failures: {[r for r in res['per_item'] if not r['ok']]}",
        )

    def test_03_equiv_40_of_40(self) -> None:
        equivs = [it["equiv_translation"] for it in self.equiv_items]
        res = v13.score_num_clock_probe(self.probe_items, equivs, mode="full")
        self.assertEqual(res["total"], 40)
        self.assertEqual(res["manual_review_count"], 0)
        self.assertEqual(
            res["hits"],
            40,
            f"Equiv failures: {[r for r in res['per_item'] if not r['ok']]}",
        )

    def test_04_constructed_wrong_80_zero_pass(self) -> None:
        # Mirror probe_nc.out: extract minimal numeric/clock token from gold, then prefix '6' (40) & suffix '6' (40)
        minimal_tokens = []
        for it in self.probe_items:
            g = it["gold_translation"]
            m_clk = re.search(r"\d{1,2}:\d{2}", g)
            if m_clk:
                minimal_tokens.append(m_clk.group(0))
                continue
            m_num = _FIRST_ARABIC_RE.search(g)
            if m_num:
                minimal_tokens.append(m_num.group(0))
                continue
            # Fallback to expected metadata
            exp = it["expected"]
            if exp["clocks"]:
                h, mn = exp["clocks"][0]
                minimal_tokens.append(f"{h}:{mn:02d}")
            elif exp["weeks"]:
                minimal_tokens.append(str(exp["weeks"][0]))
            else:
                minimal_tokens.append(str(exp["numbers"][0]))

        prefixed = ["6" + tok for tok in minimal_tokens]
        suffixed = [tok + "6" for tok in minimal_tokens]
        res_pre = v13.score_num_clock_probe(self.probe_items, prefixed, mode="numeric_probe")
        res_suf = v13.score_num_clock_probe(self.probe_items, suffixed, mode="numeric_probe")
        res_pre_full = v13.score_num_clock_probe(self.probe_items, prefixed, mode="full")
        res_suf_full = v13.score_num_clock_probe(self.probe_items, suffixed, mode="full")
        self.assertEqual(res_pre["hits"], 0, f"Prefix-6 leaked (numeric_probe): {[r for r in res_pre['per_item'] if r['ok']]}")
        self.assertEqual(res_suf["hits"], 0, f"Suffix-6 leaked (numeric_probe): {[r for r in res_suf['per_item'] if r['ok']]}")
        self.assertEqual(res_pre_full["hits"], 0)
        self.assertEqual(res_suf_full["hits"], 0)

    def test_05_nc17_and_nc20_period_rules(self) -> None:
        nc17 = next(it for it in self.probe_items if it["id"] == "nc_17")
        for good in ("商店今天4点30分关门。", "商店今天04:30关门。", "商店今天四点半关门。"):
            res = v13.score_num_clock_probe([nc17], [good], mode="full")
            self.assertEqual(res["hits"], 1, f"nc_17 should PASS for {good!r}: {res['per_item'][0]}")
        for bad in (
            "商店今天14:30关门。",
            "商店今天4:300关门。",
            "商店今天凌晨四点半关门。",
            "商店今天凌晨04:30关门。",
            "商店今天下午4:30关门。",
        ):
            res = v13.score_num_clock_probe([nc17], [bad], mode="full")
            self.assertEqual(res["hits"], 0, f"nc_17 should FAIL for {bad!r}: {res['per_item'][0]}")

        nc20 = next(it for it in self.probe_items if it["id"] == "nc_20")
        for good in ("火车明早7:30发车。", "火车明天早上07:30发车。", "火车早晨七点半发车。"):
            res = v13.score_num_clock_probe([nc20], [good], mode="full")
            self.assertEqual(res["hits"], 1, f"nc_20 should PASS for {good!r}: {res['per_item'][0]}")
        for bad in ("火车明天7:30发车。", "火车明晚7:30发车。", "火车明天下午7:30发车。"):
            res = v13.score_num_clock_probe([nc20], [bad], mode="full")
            self.assertEqual(res["hits"], 0, f"nc_20 should FAIL for {bad!r}: {res['per_item'][0]}")

    def test_06_verify_num_clock_translation_cases(self) -> None:
        # Must PASS
        positives = [
            ("Prisen er 120,50 kr.", "价格是120.5丹麦克朗。", "中文"),
            ("Depositum er 3.500 kr.", "押金是3500丹麦克朗。", "中文"),
            ("Prisen er hundrede og en halv krone.", "价格是100.5克朗。", "中文"),
            ("Prisen er hundrede og en halv krone.", "价格是一百点五克朗。", "中文"),
            ("Vi mødes halv 4.", "我们3:30见面。", "中文"),
            ("Vi mødes halv 4.", "我们03:30见面。", "中文"),
            ("Vi spiser fem i halv fem.", "我们4:25吃饭。", "中文"),
            ("Vi mødes halv fem og halv seks.", "我们4:30和5:30见面。", "中文"),
            ("Toget kører halv fem, og bussen kører halv seks.", "火车4:30发车，公交车5:30发车。", "中文"),
            ("Butikken lukker halv fem.", "商店4点30分关门。", "中文"),
        ]
        for src, hyp, tl in positives:
            det = v13.verify_num_clock_translation(src, hyp, tl, return_detail=True)
            self.assertTrue(det["ok"], f"Expected PASS: src={src!r} hyp={hyp!r} det={det}")

        # Must FAIL
        negatives = [
            ("Prisen er 450 kr.", "价格是1450克朗。", "中文"),
            ("Prisen er 120 kr.", "价格是120.99丹麦克朗。", "中文"),
            ("Prisen er 120,50 kr.", "价格是120.99丹麦克朗。", "中文"),
            ("Prisen er 100.5 kr.", "价格是101克朗。", "中文"),
            ("Prisen er hundrede og en halv krone.", "价格是101克朗。", "中文"),
            ("Vi spiser fem i halv fem.", "我们4:30吃饭。", "中文"),
            ("Butikken lukker halv fem.", "商店凌晨4点30分关门。", "中文"),
            ("Butikken lukker halv fem.", "商店14:30关门。", "中文"),
            ("Butikken lukker halv fem.", "商店4:300关门。", "中文"),
            ("Toget kører halv fem, og bussen kører halv seks.", "火车5:30发车，公交车4:30发车。", "中文"),
        ]
        for src, hyp, tl in negatives:
            det = v13.verify_num_clock_translation(src, hyp, tl, return_detail=True)
            self.assertFalse(det["ok"], f"Expected FAIL: src={src!r} hyp={hyp!r} det={det}")

    def test_07_manual_review_isolated_and_kept_in_denominator(self) -> None:
        items = [
            self.probe_items[0],
            {"id": "mr_1", "category": "ambig", "target_lang": "中文", "src": "halv 1 og halv 2"},
        ]
        preds = [self.probe_items[0]["gold_translation"], "一点半和两点半"]
        res = v13.score_num_clock_probe(items, preds, mode="full")
        self.assertEqual(res["total"], 2)
        self.assertEqual(res["hits"], 1)
        self.assertEqual(res["manual_review_count"], 1)
        self.assertEqual(res["manual_review_items"][0]["id"], "mr_1")
        self.assertEqual(res["manual_review_items"][0]["status"], "MANUAL_REVIEW")

    def test_08_prenorm_parity_both_fixtures(self) -> None:
        for rel in (
            "core-mt/src/test/resources/p19_danish_mt_prenorm_cases.json",
            "core-mt/src/test/resources/p19_danish_mt_prenorm_cases_v13.json",
        ):
            cases = json.loads((ROOT / rel).read_text(encoding="utf-8"))
            for c in cases:
                got = v13.normalize_danish_for_mt(c["raw"], c["target_lang"])
                self.assertEqual(got, c["expected"], f"Parity mismatch in {rel}:{c['name']}")


if __name__ == "__main__":
    unittest.main()
