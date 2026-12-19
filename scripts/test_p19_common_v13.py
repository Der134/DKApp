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

import p19_common as legacy_c  # noqa: E402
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

    def test_04_exact_probe_nc_80_wrong_and_legacy_reproduction(self) -> None:
        # Exact 40 cases & 80 wrong strings from F:\workspace\DKApp_research_1218\probe_nc.py
        cases = (
            ["50", "60", "70", "80", "90", "51", "63", "75", "88", "99", "270", "84"]
            + [f"{h}:30" for h in [12] + list(range(1, 12))]
            + ["7:45", "9:15", "9:45", "2:15", "4:45", "12:15"]
            + ["第7周", "第14周", "第23周", "第38周", "week 49"]
            + [f"{n} DKK" for n in (450, 3500, 120, 48, 295)]
        )
        self.assertEqual(len(cases), 40)
        prepend_wrong = [re.sub(r"\d+", r"6\g<0>", s, count=1) for s in cases]
        append_wrong = [re.sub(r"\d+(?!.*\d)", r"\g<0>6", s, count=1) for s in cases]

        # Reproduce legacy p19_common false-pass baseline (27/40 + 24/40 = 51/80)
        old_probe_items = _load_jsonl(ROOT / "p19_eval_sets/p19_num_clock_probe.jsonl")
        old_pre = legacy_c.score_num_clock_probe(old_probe_items, prepend_wrong)
        old_suf = legacy_c.score_num_clock_probe(old_probe_items, append_wrong)
        self.assertEqual(old_pre["hits"], 27)
        self.assertEqual(old_suf["hits"], 24)
        self.assertEqual(old_pre["hits"] + old_suf["hits"], 51)

        # New v13.2: exact cases = 40/40 in numeric_probe; 80 wrong = 0/80 in BOTH modes
        new_cases = v13.score_num_clock_probe(self.probe_items, cases, mode="numeric_probe")
        self.assertEqual(
            new_cases["hits"],
            40,
            f"Exact probe_nc cases failed in numeric_probe: {[r for r in new_cases['per_item'] if not r['ok']]}",
        )
        for mode in ("numeric_probe", "full"):
            r_pre = v13.score_num_clock_probe(self.probe_items, prepend_wrong, mode=mode)
            r_suf = v13.score_num_clock_probe(self.probe_items, append_wrong, mode=mode)
            self.assertEqual(
                r_pre["hits"],
                0,
                f"probe_nc prepend leaked ({mode}): {[r for r in r_pre['per_item'] if r['ok']]}",
            )
            self.assertEqual(
                r_suf["hits"],
                0,
                f"probe_nc append leaked ({mode}): {[r for r in r_suf['per_item'] if r['ok']]}",
            )

    def test_04b_exact_probe_nc_verify_core_8_of_8(self) -> None:
        # Layer 1: numeric/clock core on exact verbatim 8 verify cases from F:\workspace\DKApp_research_1218\probe_nc.out
        checks = [
            ("120,50 kr.", "120.99丹麦克朗", False),
            ("120 kr.", "120.99丹麦克朗", False),
            ("3.500 kr.", "3500丹麦克朗", True),
            ("Mød mig klokken fem i halv fem.", "请在4:30见我。", False),
            ("hundrede og en halv krone", "101克朗", False),
            ("hundrede og en halv krone", "100.5克朗", True),
            ("Vi ses halv 4.", "3:30见。", True),
            ("Mød mig halv fem og halv seks.", "4:30和5:30见。", True),
        ]
        for src, hyp, expected_core_ok in checks:
            core = v13._evaluate_core(src, hyp, "中文", mode="full")
            self.assertEqual(
                core["ok"],
                expected_core_ok,
                f"core verify mismatch for src={src!r} hyp={hyp!r}: got={core}",
            )

    def test_04c_exact_probe_nc_verify_full_entrypoint(self) -> None:
        # Layer 3: full verify_num_clock_translation entrypoint (includes p18_common script filter).
        # Explicitly separates 7/7 non-divergent verbatim strings from the 1 ultra-short divergence.
        non_divergent = [
            ("120,50 kr.", "120.99丹麦克朗", False),
            ("120 kr.", "120.99丹麦克朗", False),
            ("3.500 kr.", "3500丹麦克朗", True),
            ("Mød mig klokken fem i halv fem.", "请在4:30见我。", False),
            ("hundrede og en halv krone", "101克朗", False),
            ("hundrede og en halv krone", "100.5克朗", True),
            ("Mød mig halv fem og halv seks.", "4:30和5:30见。", True),
        ]
        for src, hyp, expected_ok in non_divergent:
            det = v13.verify_num_clock_translation(src, hyp, "中文", return_detail=True)
            self.assertEqual(
                det["ok"],
                expected_ok,
                f"full verify mismatch for src={src!r} hyp={hyp!r}: got={det}",
            )

        # Documented divergence (do NOT relax p18_common.py; awaits product confirmation)
        div = v13.verify_num_clock_translation("Vi ses halv 4.", "3:30见。", "中文", return_detail=True)
        self.assertFalse(div["ok"])
        self.assertEqual(div["reasons"], ["target_script_failed"])
        # Same sentence with normal Chinese clause context passes full verify
        self.assertTrue(v13.verify_num_clock_translation("Vi ses halv 4.", "我们3:30见。", "中文"))

    def test_04d_multi_event_amount_quantity_unit_swaps(self) -> None:
        # Multi-event ZH positives
        zh_pos = [
            ("Køb 2 kg æbler for 40 kr. og 5 liter mælk for 60 kr.", "买2公斤苹果40克朗，买5升牛奶60克朗。", "中文"),
            ("Køb to kg æbler for 40 kr. og fem liter mælk for 60 kr.", "买两公斤苹果40克朗，买五升牛奶60克朗。", "中文"),
            ("Prisen er 120 kr. for 500 g kaffe og 20% rabat.", "价格是120丹麦克朗，500克咖啡，优惠20%。", "中文"),
        ]
        for src, hyp, tl in zh_pos:
            det = v13.verify_num_clock_translation(src, hyp, tl, return_detail=True)
            self.assertTrue(det["ok"], f"Multi-event ZH positive failed: {src!r} -> {hyp!r}: {det}")

        # Multi-event ZH swaps (amount, quantity, unit, kg vs g, % vs DKK)
        zh_neg = [
            ("Køb 2 kg æbler for 40 kr. og 5 liter mælk for 60 kr.", "买2公斤苹果60克朗，买5升牛奶40克朗。", "中文"),
            ("Køb 2 kg æbler for 40 kr. og 5 liter mælk for 60 kr.", "买5公斤苹果40克朗，买2升牛奶60克朗。", "中文"),
            ("Køb 2 kg æbler for 40 kr. og 5 liter mælk for 60 kr.", "买2升苹果40克朗，买5公斤牛奶60克朗。", "中文"),
            ("Køb to kg æbler for 40 kr. og fem liter mælk for 60 kr.", "买五公斤苹果40克朗，买两升牛奶60克朗。", "中文"),
            ("Køb to kg æbler for 40 kr. og fem liter mælk for 60 kr.", "买两升苹果40克朗，买五公斤牛奶60克朗。", "中文"),
            ("Prisen er 120 kr. for 500 g kaffe og 20% rabat.", "价格是120丹麦克朗，500千克咖啡，优惠20%。", "中文"),
            ("Prisen er 120 kr. for 500 g kaffe og 20% rabat.", "价格是120%，500克咖啡，优惠20丹麦克朗。", "中文"),
            ("Bestil 300 ml vand og 300 g sukker.", "点300克水和300毫升糖。", "中文"),
            ("Prisen er hundrede og en halv krone.", "价格是100.5公斤。", "中文"),
        ]
        for src, hyp, tl in zh_neg:
            det = v13.verify_num_clock_translation(src, hyp, tl, return_detail=True)
            self.assertFalse(det["ok"], f"Multi-event ZH swap leaked: {src!r} -> {hyp!r}: {det}")

        # Multi-event EN positives & swaps (Danish source -> English target)
        en_pos = [
            ("Køb 2 kg æbler for 40 kr. og 5 liter mælk for 60 kr.", "Buy 2 kg apples for 40 DKK and 5 liters milk for 60 DKK.", "英语"),
            ("Køb to kg æbler for 40 kr. og fem liter mælk for 60 kr.", "Buy two kg apples for 40 kr. and five liters milk for 60 kr.", "英语"),
        ]
        for src, hyp, tl in en_pos:
            det = v13.verify_num_clock_translation(src, hyp, tl, return_detail=True)
            self.assertTrue(det["ok"], f"Multi-event EN positive failed: {src!r} -> {hyp!r}: {det}")

        en_neg = [
            ("Køb 2 kg æbler for 40 kr. og 5 liter mælk for 60 kr.", "Buy 2 kg apples for 60 DKK and 5 liters milk for 40 DKK.", "英语"),
            ("Køb 2 kg æbler for 40 kr. og 5 liter mælk for 60 kr.", "Buy 5 kg apples for 40 DKK and 2 liters milk for 60 DKK.", "英语"),
            ("Køb 2 kg æbler for 40 kr. og 5 liter mælk for 60 kr.", "Buy 2 liters apples for 40 DKK and 5 kg milk for 60 DKK.", "英语"),
            ("Bestil 300 ml vand og 300 g sukker.", "Order 300 g water and 300 ml sugar.", "英语"),
            ("Køb to kg sukker og fem liter mælk.", "Buy five kg sugar and two liters milk.", "英语"),
        ]
        for src, hyp, tl in en_neg:
            det = v13.verify_num_clock_translation(src, hyp, tl, return_detail=True)
            self.assertFalse(det["ok"], f"Multi-event EN swap leaked: {src!r} -> {hyp!r}: {det}")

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
