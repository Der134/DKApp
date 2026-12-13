#!/usr/bin/env python3
"""Unit tests for P17 cloud MT evaluation fixes (`scripts/p17_mt_eval_fixes.py`)."""

from __future__ import annotations

import json
import os
import sys
import tempfile
import unittest

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if SCRIPT_DIR not in sys.path:
    sys.path.insert(0, SCRIPT_DIR)

import p17_mt_eval_fixes as p17  # noqa: E402


class _FakeSlice1D:
    def __init__(self, data):
        self._data = list(data)

    def tolist(self):
        return list(self._data)


class _FakeTensor2D:
    def __init__(self, rows):
        self._rows = [list(r) for r in rows]

    @property
    def shape(self):
        return (len(self._rows), len(self._rows[0]) if self._rows else 0)

    def __getitem__(self, key):
        r, c = key
        if isinstance(c, slice):
            return _FakeSlice1D(self._rows[r][c])
        return self._rows[r][c]

    def __setitem__(self, key, value):
        r, c = key
        self._rows[r][c] = value


class P17MtEvalFixesTests(unittest.TestCase):

    def test_processor_numerical_semantics_without_prompt_penalty_and_window_64(self) -> None:
        # Prompt tokens: [1, 2, 3] (prompt_len=3)
        # Generated tokens: 65 tokens total -> token 4 is outside last 64, token 5..68 inside last 64
        prompt = [1, 2, 3]
        generated = [4] + list(range(5, 69))
        self.assertEqual(len(generated), 65)
        input_ids = _FakeTensor2D([prompt + generated])

        scores_init = [[0.0] * 80]
        scores_init[0][1] = 2.0     # prompt token -> untouched
        scores_init[0][4] = 3.0     # generated 65 steps ago -> outside last 64 -> untouched
        scores_init[0][5] = 4.2     # inside last 64, positive -> / 1.05
        scores_init[0][68] = -2.0   # inside last 64, negative -> * 1.05
        scores = _FakeTensor2D(scores_init)

        proc = p17.LlamaCppRepeatPenaltyProcessor(prompt_len=3, last_n=64, penalty=1.05)
        proc(input_ids, scores)

        self.assertAlmostEqual(scores[0, 1], 2.0, places=6)
        self.assertAlmostEqual(scores[0, 4], 3.0, places=6)
        self.assertAlmostEqual(scores[0, 5], 4.2 / 1.05, places=6)
        self.assertAlmostEqual(scores[0, 68], -2.0 * 1.05, places=6)

    def test_processor_with_real_torch_when_available(self) -> None:
        try:
            import torch  # type: ignore
        except ImportError:
            self.skipTest("torch not installed locally")

        input_ids = torch.tensor([[10, 11, 20, 20, 21]], dtype=torch.long)
        scores = torch.tensor([[0.0] * 30], dtype=torch.float32)
        scores[0, 10] = 5.0
        scores[0, 20] = 2.1
        scores[0, 21] = -3.0

        proc = p17.LlamaCppRepeatPenaltyProcessor(prompt_len=2, last_n=64, penalty=1.05)
        out = proc(input_ids, scores)
        self.assertAlmostEqual(float(out[0, 10]), 5.0, places=5)
        self.assertAlmostEqual(float(out[0, 20]), 2.1 / 1.05, places=5)
        self.assertAlmostEqual(float(out[0, 21]), -3.0 * 1.05, places=5)

    def test_fix_holdout_glossary_track_replaces_dirty_onym_and_keeps_n40(self) -> None:
        items = []
        # 120 non-glossary items
        for i in range(120):
            items.append({"id": f"other_{i}", "src": f"Sætning {i}", "glossary": [], "must_contain": []})
        # 39 clean glossary items + 1 dirty -onym item
        for i in range(39):
            items.append({
                "id": f"gl_{i}",
                "src": f"København {i}",
                "glossary": [["København", "哥本哈根"]],
                "must_contain": ["哥本哈根"],
            })
        items.append({
            "id": "gl_dirty",
            "src": "akro- + -onym → akronym",
            "glossary": [["-onym", "-onym"]],
            "must_contain": ["-onym"],
            "prompt": "参考下面的翻译：\n-onym 翻译成 -onym\n将以下文本翻译为中文，注意只需要输出翻译后的结果，不要额外解释：\n\nakro- + -onym → akronym",
            "target": "akro- + -onym 构成 akronym",
            "ref": "akro- + -onym 构成 akronym",
        })

        fixed = p17.fix_holdout_glossary_track(items)
        self.assertEqual(len(fixed), 160)
        gl_items = [x for x in fixed if x.get("glossary")]
        self.assertEqual(len(gl_items), 40)
        self.assertFalse(any("akro- + -onym" in x["src"] for x in gl_items))

        rep = [x for x in gl_items if x["id"] == "gl_dirty_p17_replace"]
        self.assertEqual(len(rep), 1)
        self.assertEqual(rep[0]["glossary"], [["forsinke", "晚点"]])
        self.assertEqual(rep[0]["must_contain"], ["晚点"])
        self.assertIn("forsinket", rep[0]["src"])
        expected_prompt = (
            "参考下面的翻译：\nforsinke 翻译成 晚点\n"
            "将以下文本翻译为中文，注意只需要输出翻译后的结果，不要额外解释：\n\n"
            "Toget til Aarhus var forsinket i morges, og mange pendlere kom for sent på arbejde."
        )
        self.assertEqual(rep[0]["prompt"], expected_prompt)
        self.assertIn("forsinke", rep[0]["prompt"])
        self.assertIn("晚点", rep[0]["prompt"])
        self.assertNotIn("-onym", rep[0]["prompt"])
        self.assertEqual(rep[0]["target"], "今天早上开往奥胡斯的列车晚点了，许多通勤者上班迟到了。")
        self.assertEqual(rep[0]["ref"], "今天早上开往奥胡斯的列车晚点了，许多通勤者上班迟到了。")
        self.assertIn("晚点", rep[0]["target"])
        self.assertNotIn("-onym", rep[0]["target"])

    def test_score_glossary_track_strict_lenient_gate_and_dump(self) -> None:
        items = []
        for i in range(37):
            items.append({"id": f"ok_{i}", "src": "København", "glossary": [["København", "哥本哈根"]], "must_contain": ["哥本哈根"]})
        items.append({"id": "syn_1", "src": "ikke en døjt", "glossary": [["ikke en døjt", "一点儿也不"]], "must_contain": ["一点儿也不"]})
        items.append({"id": "syn_2", "src": "harakiriens", "glossary": [["harakiri", "切腹自杀"]], "must_contain": ["切腹自杀"]})
        items.append({"id": "syn_3", "src": "hvorfor", "glossary": [["hvorfor", "因此"]], "must_contain": ["因此"]})

        # Case A: 38/40 strict (pass >= 0.95), 40/40 lenient
        preds_38 = ["哥本哈根"] * 37 + ["一点儿也不明白", "切腹", "所以"]
        res_pass = p17.score_glossary_track(items, preds_38)
        self.assertEqual(res_pass["n"], 40)
        self.assertEqual(res_pass["strict_hits"], 38)
        self.assertEqual(res_pass["strict_rate"], 0.95)
        self.assertEqual(res_pass["lenient_hits"], 40)
        self.assertEqual(res_pass["lenient_rate"], 1.0)
        self.assertTrue(res_pass["gate_pass"])

        # Case B: 37/40 strict (fail < 0.95), 40/40 lenient
        preds_37 = ["哥本哈根"] * 37 + ["一点也不明白", "切腹", "所以"]
        res_fail = p17.score_glossary_track(items, preds_37)
        self.assertEqual(res_fail["strict_hits"], 37)
        self.assertEqual(res_fail["strict_rate"], 0.925)
        self.assertEqual(res_fail["lenient_hits"], 40)
        self.assertFalse(res_fail["gate_pass"])

        with tempfile.TemporaryDirectory() as tmp:
            out_p = os.path.join(tmp, "glossary_per_item.jsonl")
            p17.dump_per_item_jsonl(res_fail, out_p)
            lines = open(out_p, "r", encoding="utf-8").read().strip().splitlines()
            self.assertEqual(len(lines), 40)
            row37 = json.loads(lines[37])
            self.assertFalse(row37["strict"])
            self.assertTrue(row37["lenient"])


if __name__ == "__main__":
    unittest.main()
