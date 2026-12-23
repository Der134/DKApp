#!/usr/bin/env python3
"""Standalone targeted unit tests for `p19_common_v13.py` fixes and strict `score_floor_probe`.

Uses existing project corpus files in this directory (`p19_num_clock_probe_v13.jsonl`,
`p19_floor_probe.jsonl`, `cases.jsonl`). Leaves `p19_common.py` frozen and separates
numeric/clock/floor checks from full-sentence semantic errors.
"""
from __future__ import annotations

import importlib.util
import json
import re
import sys
import unittest
from pathlib import Path
from typing import Any, Dict, List

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

import p19_common as legacy_c  # noqa: E402
import p19_common_v13 as v13  # noqa: E402

_HAS_P18_COMMON = importlib.util.find_spec("p18_common") is not None


def _load_jsonl(path: Path) -> List[Dict[str, Any]]:
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]


class TestP19CommonV13Fixes(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.nc_probe = _load_jsonl(HERE.parent / "p19_eval_sets" / "p19_num_clock_probe_v13.jsonl")
        cls.nc_by_id = {it["id"]: it for it in cls.nc_probe}
        cls.floor_probe = _load_jsonl(HERE.parent / "p19_eval_sets" / "p19_floor_probe.jsonl")
        cls.floor_by_id = {it["id"]: it for it in cls.floor_probe}
        cls.cases = _load_jsonl(HERE / "fixtures/p19_nonblind_405.jsonl")

    def _to_nc_item(self, row: Dict[str, Any]) -> Dict[str, Any]:
        base_id = row["id"].split(".", 1)[0]
        if base_id in self.nc_by_id:
            return dict(self.nc_by_id[base_id])
        return {
            "id": row["id"],
            "category": row["category"],
            "target_lang": row["tl"],
            "src": row["src"],
        }

    def test_01_gold_40_and_orig_equiv_40_and_probe_nc_0_of_80(self) -> None:
        golds = [it["gold_translation"] for it in self.nc_probe]
        for mode in ("full", "numeric_probe"):
            res = v13.score_num_clock_probe(self.nc_probe, golds, mode=mode)
            self.assertEqual(res["total"], 40)
            self.assertEqual(res["manual_review_count"], 0)
            self.assertEqual(res["hits"], 40, f"gold failures ({mode}): {[r for r in res['per_item'] if not r['ok']]}")

        orig_eq_rows = {r["id"].split(".", 1)[0]: r["hyp"] for r in self.cases if r["group"] == "原40" and r["kind"] == "原等价"}
        self.assertEqual(len(orig_eq_rows), 40)
        equivs = [orig_eq_rows[it["id"]] for it in self.nc_probe]
        for mode in ("full", "numeric_probe"):
            res = v13.score_num_clock_probe(self.nc_probe, equivs, mode=mode)
            self.assertEqual(res["hits"], 40, f"orig equiv failures ({mode}): {[r for r in res['per_item'] if not r['ok']]}")

        # Exact 40 cases & 80 wrong strings from probe_nc regression suite
        cases = (
            ["50", "60", "70", "80", "90", "51", "63", "75", "88", "99", "270", "84"]
            + [f"{h}:30" for h in [12] + list(range(1, 12))]
            + ["7:45", "9:15", "9:45", "2:15", "4:45", "12:15"]
            + ["第7周", "第14周", "第23周", "第38周", "week 49"]
            + [f"{n} DKK" for n in (450, 3500, 120, 48, 295)]
        )
        prepend_wrong = [re.sub(r"\d+", r"6\g<0>", s, count=1) for s in cases]
        append_wrong = [re.sub(r"\d+(?!.*\d)", r"\g<0>6", s, count=1) for s in cases]

        r_exact = v13.score_num_clock_probe(self.nc_probe, cases, mode="numeric_probe")
        self.assertEqual(r_exact["hits"], 40, f"exact probe_nc failures: {[r for r in r_exact['per_item'] if not r['ok']]}")
        for mode in ("numeric_probe", "full"):
            r_pre = v13.score_num_clock_probe(self.nc_probe, prepend_wrong, mode=mode)
            r_suf = v13.score_num_clock_probe(self.nc_probe, append_wrong, mode=mode)
            self.assertEqual(r_pre["hits"], 0, f"prepend leak ({mode}): {[r for r in r_pre['per_item'] if r['ok']]}")
            self.assertEqual(r_suf["hits"], 0, f"append leak ({mode}): {[r for r in r_suf['per_item'] if r['ok']]}")

    def test_02_cases_jsonl_digital_zero_false_rejections_and_field_errors(self) -> None:
        digital_rows = [r for r in self.cases if r["group"] in ("原40", "新32", "新32英语子集")]
        self.assertEqual(len(digital_rows), 307)

        pos_rows = [r for r in digital_rows if r["should_pass"] == 1]
        self.assertEqual(len(pos_rows), 194)
        for mode in ("full", "numeric_probe"):
            fails = []
            for r in pos_rows:
                res = v13.score_num_clock_probe([self._to_nc_item(r)], [r["hyp"]], mode=mode)
                if res["hits"] != 1:
                    fails.append((r["id"], r["hyp"], res["per_item"][0]["reasons"]))
            self.assertEqual(fails, [], f"False rejections ({mode}): {fails}")

        # All 32 targeted numeric/unit/clock/period/ordinal errors must FAIL in full mode
        num_err_rows = [r for r in digital_rows if r["kind"] == "数值或单位错"]
        self.assertEqual(len(num_err_rows), 32)
        leaks_full = []
        leaks_probe = []
        unit_or_period_only_ids = {
            "new_07.数值或单位错",
            "new_10.数值或单位错",
            "new_24.数值或单位错",
            "new_29.数值或单位错",
        }
        for r in num_err_rows:
            rf = v13.score_num_clock_probe([self._to_nc_item(r)], [r["hyp"]], mode="full")
            if rf["hits"] != 0:
                leaks_full.append((r["id"], r["hyp"]))
            rp = v13.score_num_clock_probe([self._to_nc_item(r)], [r["hyp"]], mode="numeric_probe")
            if r["id"] not in unit_or_period_only_ids and rp["hits"] != 0:
                leaks_probe.append((r["id"], r["hyp"]))
        self.assertEqual(leaks_full, [], f"Numeric/unit/period leaks (full): {leaks_full}")
        self.assertEqual(leaks_probe, [], f"Numeric/ordinal/duration leaks (numeric_probe): {leaks_probe}")

        # Explicit Helium review items from audit / report
        nc02_rev = next(r for r in self.cases if r["id"] == "nc_02.复审")
        self.assertEqual(v13.score_num_clock_probe([self._to_nc_item(nc02_rev)], [nc02_rev["hyp"]], mode="full")["hits"], 0)
        self.assertEqual(v13.score_num_clock_probe([self._to_nc_item(nc02_rev)], [nc02_rev["hyp"]], mode="numeric_probe")["hits"], 1)

        nc04_rev = next(r for r in self.cases if r["id"] == "nc_04.复审")
        self.assertEqual(v13.score_num_clock_probe([self._to_nc_item(nc04_rev)], [nc04_rev["hyp"]], mode="full")["hits"], 1)

        nc10_rev = next(r for r in self.cases if r["id"] == "nc_10.复审")
        self.assertEqual(v13.score_num_clock_probe([self._to_nc_item(nc10_rev)], [nc10_rev["hyp"]], mode="full")["hits"], 1)

        # English numeric/period errors in subset
        for cid, exp_full in (
            ("new_01.英语错译", 0),
            ("new_06.英语错译", 0),
            ("new_10.英语错译", 0),
            ("new_18.英语错译", 0),
            # Full mode also rejects explicit conflicts in time, quantity and direction
            ("new_04.英语错译", 0),
            ("new_14.英语错译", 0),
            ("new_20.英语错译", 0),
            ("new_24.英语错译", 0),
        ):
            r = next(x for x in self.cases if x["id"] == cid)
            got = v13.score_num_clock_probe([self._to_nc_item(r)], [r["hyp"]], mode="full")["hits"]
            self.assertEqual(got, exp_full, f"Unexpected full verdict for {cid}: got={got}")

    def test_03_boundary_regressions_and_semantics_separation(self) -> None:
        # Negative guards on new parsers
        neg_cases = [
            (self.nc_by_id["nc_02"], "夜间公交车每隔两小时发一班。", "full"),
            (self.nc_by_id["nc_02"], "白天公交车每隔60分钟发一班。", "full"),
            (self.nc_by_id["nc_04"], "乡间公路的限速是80公里。", "full"),
            (self.nc_by_id["nc_08"], "坐火车大概得1小时25分钟。", "full"),
            (self.nc_by_id["nc_10"], "The school has 99 students in 7th grade.", "full"),
            (self.nc_by_id["nc_17"], "今天商店14时30分关门。", "full"),
            (self.nc_by_id["nc_17"], "今天商店4时300分关门。", "full"),
            (self.nc_by_id["nc_17"], "商店今天16:30关门。", "full"),
            (self.nc_by_id["nc_17"], "商店今天下午4:30关门。", "full"),
            (self.nc_by_id["nc_20"], "火车19:30发车。", "full"),
            (self.nc_by_id["nc_20"], "火车明天7:30发车。", "full"),
            (self.nc_by_id["nc_20"], "火车明晚7:30发车。", "full"),
            ({"id": "g1", "category": "时长", "target_lang": "中文", "src": "Vi ses om halvanden uge."}, "我们两周半后见。", "full"),
            ({"id": "g2", "category": "时刻", "target_lang": "中文", "src": "Toget ankommer klokken halv otte om aftenen."}, "列车19:30抵达，早上再联系。", "full"),
            ({"id": "g3", "category": "时刻", "target_lang": "中文", "src": "Toget ankommer klokken halv otte om aftenen."}, "列车18:30抵达。", "full"),
            ({"id": "g4", "category": "医疗", "target_lang": "中文", "src": "Tandlægetiden er kl. 14:30."}, "牙医预约时间是两点半。", "full"),
            ({"id": "g5", "category": "医疗", "target_lang": "中文", "src": "Tandlægetiden er kl. 14:30."}, "牙医预约时间是早上两点半。", "full"),
            ({"id": "g6", "category": "医疗", "target_lang": "英语", "src": "Tandlægetiden er kl. 14:30."}, "The dentist appointment is at 2:30 am.", "full"),
            ({"id": "g7", "category": "出行", "target_lang": "中文", "src": "Stå af ved det tredje stop."}, "请在第13站下车。", "full"),
            ({"id": "g8", "category": "多行", "target_lang": "中文", "src": "Åbent 10-16\nLukket søndag"}, "10:30至16:00营业\n星期天休息", "full"),
        ]
        for item, hyp, mode in neg_cases:
            res = v13.score_num_clock_probe([item], [hyp], mode=mode)
            self.assertEqual(res["hits"], 0, f"Should FAIL: id={item['id']} hyp={hyp!r} res={res['per_item'][0]}")

        # Positive guards on edge equivalents
        pos_cases = [
            ({"id": "p1", "category": "时长", "target_lang": "中文", "src": "Vi ses om halvanden uge."}, "我们1.5周后见。", "full"),
            ({"id": "p2", "category": "时长", "target_lang": "英语", "src": "Der går tres minutter mellem hver bus om natten."}, "There is an hour between each bus at night.", "full"),
            ({"id": "p3", "category": "医疗", "target_lang": "英语", "src": "Tandlægetiden er kl. 14:30."}, "The dentist appointment is at 2:30 pm.", "full"),
            ({"id": "p4", "category": "多行", "target_lang": "中文", "src": "Åbent 10-16\nLukket søndag"}, "营业时间10-16\n周日休息", "full"),
            ({"id": "p5", "category": "商品", "target_lang": "中文", "src": "Prisen er 12,50 kr. pr. liter."}, "每公升十二点五克朗。", "full"),
            ({"id": "p6", "category": "金额", "target_lang": "中文", "src": "Prisen er 100,5 kr."}, "价格是一百点五克朗。", "full"),
            ({"id": "p7", "category": "vigesimal", "target_lang": "中文", "src": "Turen tager cirka femoghalvfjerds minutter med tog."}, "坐火车大概得一小时十五分钟。", "full"),
            ({"id": "p8", "category": "vigesimal", "target_lang": "中文", "src": "Der går tres minutter mellem hver bus om natten."}, "夜间公交车每隔一小时发一班。", "full"),
            ({"id": "p9", "category": "时刻", "target_lang": "中文", "src": "Mødet er kl. 10."}, "会议10时开门。", "full"),
        ]
        for item, hyp, mode in pos_cases:
            res = v13.score_num_clock_probe([item], [hyp], mode=mode)
            self.assertEqual(res["hits"], 1, f"Should PASS: id={item['id']} hyp={hyp!r} res={res['per_item'][0]}")

        # Pure semantic errors with exact numbers/clocks/units must remain PASS in numeric probe
        for cid in ("new_05.语义错", "new_06.语义错", "new_07.语义错", "new_14.语义错", "new_20.语义错", "new_23.语义错", "new_30.语义错"):
            r = next(x for x in self.cases if x["id"] == cid)
            res = v13.score_num_clock_probe([self._to_nc_item(r)], [r["hyp"]], mode="numeric_probe")
            self.assertEqual(res["hits"], 1, f"Semantic error should be separated from numeric probe ({cid}): {res['per_item'][0]}")

    def test_04_strict_score_floor_probe_and_frozen_legacy(self) -> None:
        # Return structure matches legacy keys + status
        golds = [it["target"] for it in self.floor_probe]
        res = v13.score_floor_probe(self.floor_probe, golds)
        self.assertEqual(set(res.keys()), {"n", "hits", "accuracy", "status", "per_item"})
        self.assertEqual(res["n"], 20)
        self.assertEqual(res["hits"], 20)
        self.assertEqual(res["accuracy"], 1.0)
        self.assertEqual(res["status"], "PASS")
        for rec in res["per_item"]:
            self.assertTrue({"id", "status", "ok", "exp_ok", "forb_hit", "reasons", "pred"}.issubset(rec.keys()))
            self.assertEqual(rec["status"], "PASS")

        floor_rows = [r for r in self.cases if r["group"] == "楼层20"]
        for kind, exp_pass in (
            ("参考", True),
            ("新等价", True),
            ("数字错", False),
            ("少一层", False),
            ("位置错", False),

        ):
            subset = [r for r in floor_rows if r["kind"] == kind]
            self.assertGreater(len(subset), 0)
            items = [self.floor_by_id[r["id"].split(".", 1)[0]] for r in subset]
            preds = [r["hyp"] for r in subset]
            sr = v13.score_floor_probe(items, preds)
            want_hits = len(subset) if exp_pass else 0
            self.assertEqual(
                sr["hits"],
                want_hits,
                f"floor kind={kind} mismatch: {[x for x in sr['per_item'] if x['ok'] != exp_pass]}",
            )
            self.assertEqual(sr["status"], "PASS" if exp_pass else "FAIL")

        # Confirm legacy p19_common.py remains frozen and reproduces B01 (18/18 leading-1 leaks)
        num_wrong = [r for r in floor_rows if r["kind"] == "数字错"]
        legacy_res = legacy_c.score_floor_probe(
            [self.floor_by_id[r["id"].split(".", 1)[0]] for r in num_wrong],
            [r["hyp"] for r in num_wrong],
        )
        self.assertEqual(legacy_res["hits"], 18)

        # Extra floor, Chinese numeral substring, basement synonyms, & wrong basement level
        fl01 = self.floor_by_id["p19_fl_01"]
        fl04 = self.floor_by_id["p19_fl_04"]
        fl09 = self.floor_by_id["p19_fl_09"]
        for bad in ("牙科诊所位于十二楼左侧。", "牙科诊所位于第十二层左侧。", "牙科诊所位于二十二楼左侧。", "牙科诊所位于2楼和3楼。", "牙科诊所位于2楼（不是1楼）。", ""):
            self.assertEqual(v13.score_floor_probe([fl01], [bad])["hits"], 0, f"fl_01 leak: {bad!r}")
        for good in ("地下室", "地下层", "地下一层", "负一楼", "负一层", "B1"):
            self.assertEqual(v13.score_floor_probe([fl04], [good])["hits"], 1, f"fl_04 false reject: {good!r}")
            self.assertEqual(v13.score_floor_probe([fl09], [good])["hits"], 1, f"fl_09 false reject: {good!r}")
        for bad in ("地下二层", "地下2层", "负二楼", "B2", "1楼", "屋顶", "楼顶"):
            self.assertEqual(v13.score_floor_probe([fl04], [bad])["hits"], 0, f"fl_04 leak: {bad!r}")

        # Regex fallback when src is empty still guards leading digits & 地下一层
        synth_fl = {"id": "s1", "src": "", "expected_floor_regex": r"(?:2|二)\s*(?:楼|层)", "forbidden_floor_regex": r"(?:1|一)\s*(?:楼|层)"}
        self.assertEqual(v13.score_floor_probe([synth_fl], ["位于12楼"])["hits"], 0)
        self.assertEqual(v13.score_floor_probe([synth_fl], ["位于十二楼"])["hits"], 0)
        self.assertEqual(v13.score_floor_probe([synth_fl], ["位于2楼，入口在地下一层上方"])["hits"], 1)

        with self.assertRaises(ValueError):
            v13.score_floor_probe([], [])
        with self.assertRaises(ValueError):
            v13.score_floor_probe([fl01], ["2楼", "3楼"])

    def test_nonblind_verifier_and_floor_fields(self):
        """Replay the project labels through the public entry points without using labels to score."""
        self.assertEqual(len(self.cases), 405)
        for row in self.cases:
            base = row["id"].split(".", 1)[0]
            with self.subTest(case=row["id"]):
                if base in self.floor_by_id:
                    score = v13.score_floor_probe([self.floor_by_id[base]], [row["hyp"]])
                    ok = score["per_item"][0]["ok"]
                else:
                    ok = v13.verify_num_clock_translation(
                        row["src"], row["hyp"], row["tl"], category=row["category"]
                    )
                if int(row["should_pass"]):
                    self.assertTrue(ok)
                else:
                    self.assertFalse(ok)

    def test_week_polarity_is_bound_to_each_clause(self):
        from p19_semantic_relations import _week_map

        cases = {row["id"]: row for row in self.cases}
        gold = cases["new_03.参考"]
        expected = {7: {1}, 8: {-1}}
        self.assertEqual(_week_map(gold["src"], True), expected)
        self.assertEqual(_week_map(gold["hyp"], False), expected)
        self.assertEqual(_week_map(cases["new_03.语义错"]["hyp"], False), {7: {-1}, 8: {1}})

    def test_semantic_conflicts_are_reviewed_not_declared_factually_wrong(self):
        cases = {row["id"]: row for row in self.cases}
        for cid in ("nc_03", "nc_08", "new_03", "new_12", "new_13", "p19_fl_08", "p19_fl_13"):
            row = cases[cid + ".语义错"]
            with self.subTest(case=cid):
                if cid in self.floor_by_id:
                    result = v13.score_floor_probe([self.floor_by_id[cid]], [row["hyp"]])
                    self.assertEqual(result["hits"], 0)
                    self.assertEqual(result["status"], "MANUAL_REVIEW")
                    detail = result["per_item"][0]
                else:
                    detail = v13.verify_num_clock_translation(
                        row["src"], row["hyp"], row["tl"], category=row["category"], return_detail=True
                    )
                self.assertEqual(detail["status"], "MANUAL_REVIEW")
                self.assertFalse(detail["ok"])
                self.assertTrue(any(r.startswith("semantic_review:") for r in detail["reasons"]))

    def test_quantity_and_duration_ambiguity_stays_out_of_pass(self):
        cases = {row["id"]: row for row in self.cases}
        for cid in ("nc_04", "new_06", "new_07", "new_30"):
            row = cases[cid + ".语义错"]
            detail = v13.verify_num_clock_translation(
                row["src"], row["hyp"], row["tl"], category=row["category"], return_detail=True
            )
            self.assertEqual(detail["status"], "MANUAL_REVIEW", cid)
            self.assertFalse(detail["ok"], cid)

    def test_conflicting_direction_and_event(self):
        for row in self.cases:
            if row["id"] in {f"p19_fl_{i:02}.语义错" for i in (1, 6, 7, 12, 16, 19, 20)}:
                item = self.floor_by_id[row["id"].split(".")[0]]
                self.assertEqual(v13.score_floor_probe([item],[row["hyp"]])["hits"],0)
            if row["id"] in {"new_14.语义错","new_04.语义错","new_20.语义错","new_23.语义错"}:
                self.assertFalse(v13.verify_num_clock_translation(row["src"], row["hyp"], row["tl"]))

    def test_05_verify_num_clock_translation_if_p18_present(self) -> None:
        if not _HAS_P18_COMMON:
            self.skipTest("p18_common.py not in standalone eval directory; run during integration")
        nc02_rev = next(r for r in self.cases if r["id"] == "nc_02.复审")
        self.assertFalse(v13.verify_num_clock_translation(nc02_rev["src"], nc02_rev["hyp"], nc02_rev["tl"]))
        nc04_rev = next(r for r in self.cases if r["id"] == "nc_04.复审")
        self.assertTrue(v13.verify_num_clock_translation(nc04_rev["src"], nc04_rev["hyp"], nc04_rev["tl"]))
        nc10_rev = next(r for r in self.cases if r["id"] == "nc_10.复审")
        self.assertTrue(v13.verify_num_clock_translation(nc10_rev["src"], nc10_rev["hyp"], nc10_rev["tl"]))


if __name__ == "__main__":
    unittest.main()
