#!/usr/bin/env python3
"""Unit tests for `scripts/p18_common.py` (runnable locally without PyTorch)."""

from __future__ import annotations

import hashlib
import json
import os
import re
import sqlite3
import sys
import tempfile
import unittest
from pathlib import Path
from typing import Any, Dict, List, Sequence, Tuple

import numpy as np

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if SCRIPT_DIR not in sys.path:
    sys.path.insert(0, SCRIPT_DIR)

try:
    import torch  # noqa: F401
    HAS_TORCH = True
except ImportError:
    HAS_TORCH = False

import p18_common as p18  # noqa: E402


class P18CommonTests(unittest.TestCase):
    def test_pinned_hashes_and_tiers(self) -> None:
        self.assertEqual(p18.P14_EMB_BYTES, 6_658_924)
        self.assertTrue(p18.P14_EMB_SHA256.startswith("b38866a6ff2b"))
        self.assertEqual(len(p18.P14_EMB_SHA256), 64)
        self.assertEqual(p18.P82_SCRIPT_SHA256, "b9ed1b6b2485688db327c32a2847cf50d187ed43fa0459f0dae7ce95b7bdf866")
        self.assertEqual(p18.EXPORT_PROMOTION_TIERS, ("Q8_0", "Q4_K_M", "IQ4_XS"))
        self.assertEqual(p18.EXPORT_OBSERVATION_TIERS, ("IQ4_NL",))
        self.assertEqual(p18.COMET_MODEL_ID, "Unbabel/wmt22-comet-da")
        self.assertIn("泄漏", p18.P8_LEAK_ANNOTATION)

    def test_verify_file_sha256_strict(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            p = Path(td) / "sample.bin"
            data = b"dkapp-p18-test"
            p.write_bytes(data)
            sha = hashlib.sha256(data).hexdigest()
            self.assertEqual(p18.verify_file_sha256(p, sha, expected_bytes=len(data)), sha)
            self.assertEqual(p18.verify_file_sha256(p, sha[:8], prefix_only=True), sha)
            with self.assertRaises(RuntimeError):
                p18.verify_file_sha256(p, "0" * 64)
            with self.assertRaises(RuntimeError):
                p18.verify_file_sha256(p, sha, expected_bytes=999)
            with self.assertRaises(RuntimeError):
                p18.verify_file_sha256(Path(td) / "missing.bin", sha)

    def test_fp32_lora_mixing_numpy_single_cast(self) -> None:
        rng = np.random.default_rng(7)
        base = rng.normal(0.0, 0.2, size=(16, 12)).astype(np.float32)
        a1 = rng.normal(0.0, 0.05, size=(4, 12)).astype(np.float32)
        b1 = rng.normal(0.0, 0.05, size=(16, 4)).astype(np.float32)
        a2 = rng.normal(0.0, 0.05, size=(4, 12)).astype(np.float32)
        b2 = rng.normal(0.0, 0.05, size=(16, 4)).astype(np.float32)
        s1 = s2 = 2.0

        w0 = p18.mix_lora_weights_fp32_numpy(base, a1, b1, s1, a2, b2, s2, alpha=0.0)
        w1 = p18.mix_lora_weights_fp32_numpy(base, a1, b1, s1, a2, b2, s2, alpha=1.0)
        w_half = p18.mix_lora_weights_fp32_numpy(base, a1, b1, s1, a2, b2, s2, alpha=0.5)

        np.testing.assert_allclose(w0, base + (b2 @ a2) * s2, atol=1e-6)
        np.testing.assert_allclose(w1, base + (b1 @ a1) * s1, atol=1e-6)
        np.testing.assert_allclose(w_half, 0.5 * w1 + 0.5 * w0, atol=1e-6)

    @unittest.skipUnless(HAS_TORCH, "torch not installed locally")
    def test_fp32_lora_mixing_torch_inplace_matches_numpy(self) -> None:
        import torch
        import torch.nn as nn

        with tempfile.TemporaryDirectory() as td:
            c1 = Path(td) / "c1.pt"
            c2 = Path(td) / "c2.pt"
            a1 = torch.randn(4, 8, dtype=torch.float32) * 0.05
            b1 = torch.randn(6, 4, dtype=torch.float32) * 0.05
            a2 = torch.randn(4, 8, dtype=torch.float32) * 0.05
            b2 = torch.randn(6, 4, dtype=torch.float32) * 0.05
            torch.save({"lora_state": {"proj.lora_A": a1, "proj.lora_B": b1}}, c1)
            torch.save({"lora_state": {"proj.lora_A": a2, "proj.lora_B": b2}}, c2)

            l1 = p18.load_lora_ab_fp32(c1, expected_r=4)
            l2 = p18.load_lora_ab_fp32(c2, expected_r=4)
            mod = nn.Module()
            mod.proj = nn.Linear(8, 6, bias=False).to(torch.bfloat16)
            base_snap = {"proj.weight": mod.proj.weight.detach().clone()}
            p18.apply_soup_alpha_inplace(mod, base_snap, l1, l2, alpha=0.35)
            expected = p18.mix_lora_weights_fp32_numpy(
                base_snap["proj.weight"].float().numpy(),
                a1.numpy(), b1.numpy(), 2.0,
                a2.numpy(), b2.numpy(), 2.0,
                alpha=0.35,
            )
            torch_expected = torch.from_numpy(expected).to(torch.bfloat16)
            self.assertTrue(torch.equal(mod.proj.weight.cpu(), torch_expected))

    def test_paired_bootstrap_ci_determinism_and_direction(self) -> None:
        cand = [1.0, 1.2, 0.8, 1.1, 0.9, 1.0, 1.1, 0.95]
        base = [1.5, 1.6, 1.3, 1.5, 1.4, 1.5, 1.4, 1.35]
        r1 = p18.paired_bootstrap_ci(cand, base, n_resamples=1000, seed=20261218)
        r2 = p18.paired_bootstrap_ci(cand, base, n_resamples=1000, seed=20261218)
        self.assertEqual(r1, r2)
        self.assertLess(r1["mean_delta"], 0.0)
        self.assertLess(r1["ci95_hi"], 0.0)
        self.assertGreater(r1["p_cand_better"], 0.99)

        # Higher-is-better (COMET)
        rc = p18.paired_bootstrap_ci(base, cand, n_resamples=1000, seed=20261218, higher_is_better=True)
        self.assertGreater(rc["mean_delta"], 0.0)
        self.assertGreater(rc["p_cand_better"], 0.99)

    def test_comet_metricx_direction_conflict(self) -> None:
        # MetricX improved (-0.15) while COMET dropped (-0.015) -> conflict!
        self.assertTrue(p18.detect_comet_metricx_direction_conflict(-0.15, -0.015))
        # Both improved -> no conflict
        self.assertFalse(p18.detect_comet_metricx_direction_conflict(-0.15, +0.012))
        # Both worsened -> no conflict
        self.assertFalse(p18.detect_comet_metricx_direction_conflict(+0.15, -0.012))
        # Tiny jitter within tolerance -> no conflict
        self.assertFalse(p18.detect_comet_metricx_direction_conflict(-0.005, -0.001))

    def test_evaluate_alpha_gates_uses_lenient_glossary_and_tiebreaker(self) -> None:
        def _make_metrics(
            mx_clean: float,
            mx_wild: float,
            strict_r: float,
            lenient_r: float,
            strict_hits: int = 36,
        ) -> Dict[str, Any]:
            return {
                "clean_pure_mx": mx_clean,
                "p11_aligned_mx": 2.1,
                "p16_wild_real_150_mx": mx_wild,
                "p16_wild_real_150_rule_pass_rate": 0.98,
                "holdout_noleak_chrf": 52.0,
                "glossary_strict_rate": strict_r,
                "glossary_strict_hits": strict_hits,
                "glossary_lenient_rate": lenient_r,
                "zero_chatter_pct": 100.0,
            }

        boot_p82_ok = {
            "clean_pure": {"mean_delta": 0.01, "ci95_hi": 0.05},
            "p11_aligned": {"mean_delta": 0.02, "ci95_hi": 0.07},
            "p16_wild_real_150": {"mean_delta": -0.25, "ci95_hi": -0.05},
            "holdout_noleak_chrf": {"mean_delta": 0.10, "ci95_lo": -0.20},
        }
        boot_p8_ok = {
            "clean_pure": {"mean_delta": -0.10, "ci95_hi": 0.02},
            "p16_wild_real_150": {"mean_delta": -0.35, "ci95_hi": -0.10},
        }

        # Lenient = 0.95 and strict_hits = p82 - 1 (35 vs 36) -> MUST PASS
        g_pass = p18.evaluate_alpha_gates(
            _make_metrics(1.40, 1.80, 0.875, 0.95, strict_hits=35),
            boot_p82_ok,
            boot_p8_ok,
            p82_strict_hits=36,
        )
        self.assertTrue(g_pass["all_pass"])

        # Lenient = 0.95 but strict_hits = p82 - 2 (34 vs 36) -> holdout_160_ok MUST FAIL
        g_drop2 = p18.evaluate_alpha_gates(
            _make_metrics(1.40, 1.80, 0.85, 0.95, strict_hits=34),
            boot_p82_ok,
            boot_p8_ok,
            p82_strict_hits=36,
        )
        self.assertFalse(g_drop2["all_pass"])
        self.assertFalse(g_drop2["checks"]["holdout_160_ok"])

        # Lenient = 0.925 even with strict_hits equal to p82 (36 vs 36) -> MUST FAIL
        g_fail = p18.evaluate_alpha_gates(
            _make_metrics(1.40, 1.80, 0.90, 0.925, strict_hits=36),
            boot_p82_ok,
            boot_p8_ok,
            p82_strict_hits=36,
        )
        self.assertFalse(g_fail["all_pass"])
        self.assertFalse(g_fail["checks"]["holdout_160_ok"])

        # Tiebreaker: wild MX diff < 0.03 -> pick lower clean_pure MX
        res_map = {
            "0.50": {"metrics": _make_metrics(1.45, 1.80, 0.95, 0.975), "gates": {"all_pass": True}},
            "0.35": {"metrics": _make_metrics(1.38, 1.82, 0.95, 0.975), "gates": {"all_pass": True}},
        }
        self.assertEqual(p18.select_winning_alpha(res_map), "0.35")

        # Non-tie: wild MX diff >= 0.03 -> pick lowest wild MX
        res_map["0.50"]["metrics"]["p16_wild_real_150_mx"] = 1.78
        self.assertEqual(p18.select_winning_alpha(res_map), "0.50")

    def test_frozen_lenient_synonyms_match_p17(self) -> None:
        import p17_mt_eval_fixes as mtf

        p17_path = Path(SCRIPT_DIR) / "p17_mt_eval_fixes.py"
        self.assertEqual(mtf.DEFAULT_LENIENT_SYNONYMS, p18.FROZEN_LENIENT_SYNONYMS)
        self.assertEqual(p18.compute_file_sha256(p17_path), p18.P17_MT_EVAL_FIXES_SHA256)

    def test_pareto_report_md_never_recommends_finetune(self) -> None:
        all_gates = ("clean_pure_ok", "p11_aligned_ok", "p16_wild_real_150_ok", "holdout_160_ok")
        alpha_results: Dict[str, Any] = {}
        for i, a in enumerate(p18.ALPHA_GRID):
            tag = f"alpha_{a:.2f}"
            checks = {g: (i % 4 != gi) for gi, g in enumerate(all_gates)}
            checks[all_gates[i % 4]] = False
            alpha_results[tag] = {
                "metrics": {
                    "clean_pure_mx": 1.40 + 0.01 * i,
                    "p11_aligned_mx": 2.10 + 0.01 * i,
                    "p16_wild_real_150_mx": 1.80 - 0.01 * i,
                    "glossary_lenient_rate": 0.925,
                    "glossary_strict_rate": 0.85,
                    "glossary_strict_hits": 34,
                },
                "gates": {"checks": checks, "all_pass": False},
            }
        md = p18.build_pareto_report_md(alpha_results, p18.P8_LEAK_ANNOTATION)
        low = md.lower()
        self.assertNotIn("p8.3", low)
        self.assertNotIn("fine-tun", low)
        self.assertNotIn("微调", md)
        for gate_name in all_gates:
            self.assertIn(gate_name, md)
        self.assertIn("glossary_per_item_alpha_0.00.jsonl", md)

    def test_evaluate_quant_loss_and_three_tier_promotion(self) -> None:
        bf16_mx = {
            "clean_pure": [1.0, 1.2, 1.1, 1.0, 1.15, 1.05],
            "p16_wild_real_150": [1.5, 1.6, 1.4, 1.55, 1.45, 1.5],
        }
        q4_ok_mx = {
            "clean_pure": [x + 0.08 for x in bf16_mx["clean_pure"]],
            "p16_wild_real_150": [x + 0.10 for x in bf16_mx["p16_wild_real_150"]],
        }
        q4_ok = p18.evaluate_quant_loss("Q4_K_M", q4_ok_mx, bf16_mx, tier_strict_glossary_hits=37, bf16_strict_glossary_hits=38)
        self.assertTrue(q4_ok["quant_loss_ok"])

        # Strict glossary drop of 2 vs BF16 -> FAIL
        q4_drop2 = p18.evaluate_quant_loss("Q4_K_M", q4_ok_mx, bf16_mx, tier_strict_glossary_hits=36, bf16_strict_glossary_hits=38)
        self.assertFalse(q4_drop2["quant_loss_ok"])

        # Promotion logic: Q4_K_M fails -> PROMOTE_MAIN=False AND PROMOTE_IQ4=False
        p1 = p18.evaluate_three_tier_promotion(
            {
                "Q8_0": {"tier_pass": True},
                "Q4_K_M": {"tier_pass": False},
                "IQ4_XS": {"tier_pass": True},
            },
            winner_tag="alpha_0.50",
        )
        self.assertFalse(p1["PROMOTE_MAIN"])
        self.assertFalse(p1["PROMOTE_IQ4"])
        self.assertEqual(p1["tier_version_table"]["Q8_0"], "P8")
        self.assertEqual(p1["tier_version_table"]["Q4_K_M"], "P8")
        self.assertEqual(p1["tier_version_table"]["IQ4_XS"], "P8")
        self.assertIn("OBSERVATION_ONLY", p1["tier_version_table"]["IQ4_NL"])

        # Q8_0 & Q4_K_M pass, IQ4_XS fails -> PROMOTE_MAIN=True, PROMOTE_IQ4=False
        p2 = p18.evaluate_three_tier_promotion(
            {
                "Q8_0": {"tier_pass": True},
                "Q4_K_M": {"tier_pass": True},
                "IQ4_XS": {"tier_pass": False},
            },
            winner_tag="alpha_0.50",
        )
        self.assertTrue(p2["PROMOTE_MAIN"])
        self.assertFalse(p2["PROMOTE_IQ4"])
        self.assertEqual(p2["tier_version_table"]["Q8_0"], "alpha_0.50")
        self.assertEqual(p2["tier_version_table"]["Q4_K_M"], "alpha_0.50")
        self.assertEqual(p2["tier_version_table"]["IQ4_XS"], "P8")

    def test_dk_section_extraction_and_dedup_helpers(self) -> None:
        multi = (
            "SE Ingredienser: Vetemjöl, vatten.\n"
            "DK/NO Ingredienser: Rugmel, vand, salt, gær.\n"
            "Opbevaring: Tørt og ikke for varmt.\n"
            "FI Ainesosat: Ruisjauho, vesi.\n"
            "DE Zutaten: Roggenmehl, Wasser."
        )
        dk = p18.extract_dk_section_text(multi)
        self.assertIn("Rugmel, vand, salt, gær.", dk)
        self.assertIn("Opbevaring:", dk)
        self.assertNotIn("Vetemjöl", dk)
        self.assertNotIn("Ruisjauho", dk)
        self.assertNotIn("Roggenmehl", dk)

        self.assertEqual(p18.normalize_off_barcode("0005701234567890"), "5701234567890")
        self.assertGreater(p18.char_5gram_jaccard("Rugmel, vand, salt og gær", "Rugmel, vand, salt, gær!"), 0.5)
        self.assertLess(p18.char_5gram_jaccard("Rugmel, vand, salt", "Københavns Lufthavn terminal 3"), 0.2)

    def test_gemini_model_selection_direction_assignment_and_rule_qc(self) -> None:
        with self.assertRaises(RuntimeError):
            p18.select_live_pinned_gemini_model(["gemini-pro-latest", "gemini-2.5-pro-preview"])
        picked = p18.select_live_pinned_gemini_model(
            ["models/gemini-2.5-flash", "models/gemini-2.5-pro", "models/gemini-2.5-pro-preview"]
        )
        self.assertEqual(picked, "gemini-2.5-pro")

        sids = [f"s_{i:03d}" for i in range(150)]
        dirs = p18.assign_target_langs_120zh_30en(sids, seed=20261218)
        self.assertEqual(len(dirs), 150)
        self.assertEqual(sum(1 for v in dirs.values() if v == "中文"), 120)
        self.assertEqual(sum(1 for v in dirs.values() if v == "英语"), 30)

        qc_ok = p18.check_ref_translation_rules("Nettovægt: 500 g. Pris 24,95 kr.", "净重：500克。价格24.95丹麦克朗。", "中文")
        self.assertTrue(qc_ok["ok"])
        qc_bad_num = p18.check_ref_translation_rules("Nettovægt: 500 g.", "净重：400克。", "中文")
        self.assertFalse(qc_bad_num["ok"])
        qc_bad_md = p18.check_ref_translation_rules("Rugbrød 500 g", "**黑麦面包** 500克", "中文")
        self.assertFalse(qc_bad_md["ok"])

    def test_run_mode4_ocr_exact_preserves_4_rois_and_zero_empty_fallback(self) -> None:
        calls: List[Tuple[str, int]] = []

        class _FakeCrop:
            def save(self, path: str, format: str = "PNG") -> None:
                Path(path).write_bytes(b"png")

        class _FakeP16:
            DEFAULT_FULL_MAX_TOKENS = 256
            DEFAULT_ROI_MAX_TOKENS = 96

            @staticmethod
            def should_run_roi_pass(_txt: str) -> bool:
                return True

            @staticmethod
            def detect_edge_micro_text_rois_py(_img: str) -> List[Dict[str, Any]]:
                return [{"zone": "HEADER"}, {"zone": "FOOTER"}, {"zone": "FOOTER"}, {"zone": "HEADER"}]

            @staticmethod
            def crop_upscale_and_stretch_roi(_img: str, _box: Dict[str, Any]) -> _FakeCrop:
                return _FakeCrop()

            @staticmethod
            def merge_full_and_roi_texts(full: str, rois: Sequence[Tuple[str, str]]) -> str:
                return "\n".join([full] + [f"{z}:{t}" for z, t in rois])

        class _FakeRunner:
            def __init__(self, empty: bool = False) -> None:
                self.empty = empty

            def run_once(self, _m: str, _mm: str, img_p: str, *, max_predict_tokens: int, temp_dir: str) -> str:
                calls.append((Path(img_p).name, max_predict_tokens))
                return "" if self.empty else f"txt_{Path(img_p).stem}"

        class _FakeSnapper:
            _aux_conn = object()

            @staticmethod
            def snap_document(txt: str) -> Tuple[str, List[str]]:
                return txt, (["a -> b"] if txt else [])

        with tempfile.TemporaryDirectory() as td:
            img = Path(td) / "photo.jpg"
            img.write_bytes(b"jpg")
            out, meta = p18.run_mode4_ocr_exact(_FakeP16(), _FakeRunner(empty=False), "m.gguf", "mm.gguf", str(img), _FakeSnapper(), td)
            self.assertEqual(meta["roi_used"], 4)
            self.assertFalse(meta["is_empty"])
            self.assertEqual(len(calls), 5)

            calls.clear()
            out_e, meta_e = p18.run_mode4_ocr_exact(_FakeP16(), _FakeRunner(empty=True), "m.gguf", "mm.gguf", str(img), _FakeSnapper(), td)
            self.assertEqual(out_e, "")
            self.assertTrue(meta_e["is_empty"])

    def test_build_p18_imatrix_calib_4_buckets_zero_leak(self) -> None:
        p81_rows = [
            {
                "module": "C_p12_ocr_gold",
                "prompt": f"p81_ocr_{i}",
                "target": f"t81_ocr_{i}",
                "clean_src": f"Dette er en dansk tekst nummer {i}.",
            }
            for i in range(160)
        ]
        # Inject one eval-leaking sample and one non-Danish sample
        p81_rows[0]["clean_src"] = "LEAK_ME"
        p82_rows = (
            [{"module": "B_p8_4track_glossary", "prompt": f"参考下面的翻译：\ng_{i}", "target": f"tg_{i}", "src": f"sg_{i}"} for i in range(140)]
            + [{"module": "D1_clean_flores_multidir", "target_lang": "中文", "prompt": f"d1z_{i}", "target": f"td1z_{i}", "src": f"sd1z_{i}"} for i in range(50)]
            + [{"module": "D1_clean_flores_multidir", "target_lang": "英语", "prompt": f"d1e_{i}", "target": f"td1e_{i}", "src": f"sd1e_{i}"} for i in range(50)]
            + [{"module": "D1_clean_flores_multidir", "target_lang": "丹麦语", "prompt": f"d1d_{i}", "target": f"td1d_{i}", "src": f"sd1d_{i}"} for i in range(50)]
            + [{"module": "A_lexicon_bilingual", "prompt": f"ax_{i}", "target": f"tax_{i}", "src": f"sax_{i}"} for i in range(70)]
            + [{"module": "D2_fleurs_aligned_asr", "prompt": f"d2_{i}", "target": f"td2_{i}", "src": f"sd2_{i}"} for i in range(50)]
        )
        forbid = {"leak_me"}
        with tempfile.TemporaryDirectory() as td:
            out_txt = Path(td) / "calib.txt"
            man_json = Path(td) / "calib_manifest.json"
            man = p18.build_p18_imatrix_calib(p81_rows, p82_rows, [], forbid, out_txt, man_json)
            self.assertGreaterEqual(man["bucket_counts"]["ocr"], 120)
            self.assertEqual(man["leak_hits_blocked"], 1)
            txt = out_txt.read_text(encoding="utf-8")
            self.assertNotIn("LEAK_ME", txt)
            self.assertIn("<｜hy_place▁holder▁no▁2｜>", txt)

            # Assert <120 OCR rows raises RuntimeError
            with self.assertRaises(RuntimeError):
                p18.build_p18_imatrix_calib(p81_rows[:50], p82_rows, [], forbid, out_txt, man_json)

    def test_target_script_ok_and_en_copy(self) -> None:
        legacy_validate = lambda _s, h, t: (
            bool(re.search(r"[\u4e00-\u9fff0-9]", h))
            if t == "中文"
            else (bool(re.search(r"[a-zA-Z]", h)) if t == "英语" else bool(str(h or "").strip()))
        )
        da_num_src = "Bedst før 12.05.2027, opbevares tørt"
        self.assertTrue(legacy_validate(da_num_src, da_num_src, "中文"))
        self.assertFalse(p18.p18_rule_pass(legacy_validate, da_num_src, da_num_src, "中文"))
        self.assertTrue(
            p18.p18_rule_pass(legacy_validate, da_num_src, "最佳食用期至2027年5月12日，请干燥保存", "中文")
        )
        self.assertFalse(p18.p18_rule_pass(legacy_validate, "今天天气不错", "今天天气不错", "丹麦语"))

        long_da = "Dette er en lang dansk meddelelse om åbningstider i butikken."
        self.assertFalse(p18.p18_rule_pass(legacy_validate, long_da, long_da, "英语"))
        self.assertTrue(p18.p18_rule_pass(legacy_validate, "Coca-Cola Zero", "Coca-Cola Zero", "英语"))

    def test_rule_and_glossary_self_check(self) -> None:
        import p17_mt_eval_fixes as mtf

        legacy_validate = lambda _s, h, t: (
            bool(str(h or "").strip())
            and (
                bool(re.search(r"[\u4e00-\u9fff0-9]", h))
                if t == "中文"
                else (bool(re.search(r"[a-zA-Z]", h)) if t == "英语" else True)
            )
        )
        mini_suite = {
            "clean_srcs": [
                "Bedst før 12.05.2027, opbevares tørt",
                "Dette er en lang dansk meddelelse om åbningstider i butikken.",
                "今天天气很好，我们去图书馆。",
            ],
            "refs": [
                "最佳食用期至2027年5月12日，请干燥保存",
                "This is a long Danish notice about opening hours in the store.",
                "Det er godt vejr i dag, vi går på biblioteket.",
            ],
            "tlangs": ["中文", "英语", "丹麦语"],
        }
        suites = {sn: mini_suite for sn in p18.VERIFIER_PRIMARY_SUITES}
        gl_items = [
            {
                "id": "g1",
                "track": "glossary",
                "src": "Hvorfor er det sådan?",
                "must_contain": ["因此"],
                "target": "因此就是这样。",
                "glossary": [["hvorfor", "因此"]],
            },
            {
                "id": "g2",
                "track": "glossary",
                "src": "Toget er forsinket.",
                "must_contain": ["晚点"],
                "target": "列车晚点了。",
                "glossary": [["forsinke", "晚点"]],
            },
        ]
        res = p18.run_rule_and_glossary_self_check(suites, legacy_validate, gl_items, mtf.score_glossary_track)
        self.assertTrue(res["ok"], msg=f"Unexpected failures: {res['failures']}")
        self.assertEqual(res["glossary"]["gold_strict_hits"], 2)
        self.assertEqual(res["glossary"]["gold_lenient_hits"], 2)
        self.assertEqual(res["glossary"]["neg_strict_hits"], 0)
        self.assertEqual(res["glossary"]["neg_lenient_hits"], 0)
        self.assertGreaterEqual(res["glossary"]["synonym_probe_count"], 1)
        self.assertEqual(res["glossary"]["synonym_strict_hits"], 0)
        self.assertEqual(res["glossary"]["synonym_lenient_hits"], res["glossary"]["synonym_probe_count"])
        self.assertGreater(res["suites"]["clean_pure"]["legacy_copy_pass_rate"], 0.0)

        bad_suites = {
            sn: {
                "clean_srcs": mini_suite["clean_srcs"],
                "refs": ["", "", ""],
                "tlangs": mini_suite["tlangs"],
            }
            for sn in p18.VERIFIER_PRIMARY_SUITES
        }
        res_bad = p18.run_rule_and_glossary_self_check(bad_suites, lambda *_a: True, gl_items, mtf.score_glossary_track)
        self.assertFalse(res_bad["ok"])
        self.assertTrue(len(res_bad["failures"]) > 0)

    def test_evaluate_metricx_ordering(self) -> None:
        mx_ref = [1.0] * 20
        mx_copy = [4.0] * 20
        mx_trunc = [2.5] * 20
        ok_res = p18.evaluate_metricx_ordering(mx_ref, mx_copy, mx_trunc)
        self.assertTrue(ok_res["ok"])
        self.assertEqual(ok_res["copy_order_rate"], 1.0)
        self.assertEqual(ok_res["trunc_order_rate"], 1.0)

        low_copy = [1.8] * 20
        bad_res = p18.evaluate_metricx_ordering(mx_ref, low_copy, mx_trunc)
        self.assertFalse(bad_res["ok"])

        with self.assertRaises(ValueError):
            p18.evaluate_metricx_ordering([1.0, 2.0], [3.0], [2.0, 3.0])

    def test_extract_dk_section_text_rejects_foreign_only_headers(self) -> None:
        foreign_only = (
            "SE Ingredienser: Vetemjöl, vatten, salt.\n"
            "FI Ainesosat: Vehnäjauho, vesi, suola.\n"
            "DE Zutaten: Weizenmehl, Wasser, Salz."
        )
        self.assertEqual(p18.extract_dk_section_text(foreign_only), "")

        with_dk = (
            "SE Ingredienser: Vetemjöl.\n"
            "DK/NO Ingredienser: Rugmel, vand og salt.\n"
            "DE Zutaten: Roggenmehl."
        )
        self.assertEqual(p18.extract_dk_section_text(with_dk), "Ingredienser: Rugmel, vand og salt.")

        plain_no_headers = "Rugbrød med kerner og salt, opbevares tørt."
        self.assertEqual(p18.extract_dk_section_text(plain_no_headers), plain_no_headers)

    def test_danish_lexicon_ratio_filter(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            db_p = Path(td) / "lex.db"
            con = sqlite3.connect(str(db_p))
            try:
                con.execute("CREATE TABLE entries (id INTEGER PRIMARY KEY, lang TEXT, lemma_lower TEXT)")
                con.execute("CREATE TABLE inflections (id INTEGER PRIMARY KEY, entry_id INTEGER, form_lower TEXT)")
                da_lemmas = ["rugbrød", "vand", "salt", "opbevare", "tør", "spise", "mælk", "og", "med"]
                for i, w in enumerate(da_lemmas, 1):
                    con.execute("INSERT INTO entries VALUES (?, 'da', ?)", (i, w))
                con.execute("INSERT INTO inflections VALUES (1, 4, 'opbevares')")
                con.execute("INSERT INTO inflections VALUES (2, 5, 'tørt')")
                con.execute("INSERT INTO entries VALUES (100, 'en', 'ingredients')")
                con.commit()
            finally:
                con.close()

            vocab = p18.load_danish_vocab_from_db(db_p)
            self.assertIn("opbevares", vocab)
            self.assertIn("rugbrød", vocab)
            self.assertNotIn("ingredients", vocab)

            da_res = p18.is_danish_text_by_lexicon("Rugbrød med vand og salt, opbevares tørt", vocab)
            self.assertTrue(da_res["ok"])
            self.assertGreaterEqual(da_res["ratio"], 0.50)

            sv_res = p18.is_danish_text_by_lexicon("Vetemjöl, vatten, socker, jäst, mjölk, smör", vocab)
            self.assertFalse(sv_res["ok"])
            de_res = p18.is_danish_text_by_lexicon("Zutaten: Weizenmehl, Wasser, Zucker, Hefe", vocab)
            self.assertFalse(de_res["ok"])
            en_res = p18.is_danish_text_by_lexicon("Ingredients: wheat flour, water, sugar, yeast", vocab)
            self.assertFalse(en_res["ok"])
            short_res = p18.is_danish_text_by_lexicon("Rugbrød og salt", vocab)
            self.assertFalse(short_res["ok"])

    def test_empty_ocr_mask_and_score_cache_binding(self) -> None:
        called_prompts: List[List[str]] = []

        def _fake_translate(ps: List[str]) -> List[str]:
            called_prompts.append(list(ps))
            return [f"tr:{p}" for p in ps]

        out = p18.translate_with_empty_ocr_mask(
            ["p0", "", "p2", ""],
            [False, True, False, True],
            _fake_translate,
        )
        self.assertEqual(called_prompts, [["p0", "p2"]])
        self.assertEqual(out, ["tr:p0", "", "tr:p2", ""])

        called_prompts.clear()
        all_empty = p18.translate_with_empty_ocr_mask(["", ""], [True, True], _fake_translate)
        self.assertEqual(called_prompts, [])
        self.assertEqual(all_empty, ["", ""])

        valid_cache = {
            "hyps_sha256": "abc123",
            "mx_scores": {"t1": {"s1": [1.0], "s2": [2.0]}},
            "comet_scores": {"t1": {"s1": [0.8], "s2": [0.7]}},
        }
        self.assertTrue(p18.is_score_cache_valid(valid_cache, "ABC123", ["t1"], ["s1", "s2"]))
        self.assertFalse(p18.is_score_cache_valid(valid_cache, "def456", ["t1"], ["s1", "s2"]))
        self.assertFalse(p18.is_score_cache_valid(valid_cache, "abc123", ["t1", "t2"], ["s1", "s2"]))
        self.assertFalse(p18.is_score_cache_valid(valid_cache, "abc123", ["t1"], ["s1", "s3"]))


class P18ResumeHelpersTests(unittest.TestCase):
    def test_run_ordered_parallel_preserves_order_and_isolates_errors(self) -> None:
        import threading
        import time as _time

        seen_threads = set()

        def _fn(x: int) -> int:
            seen_threads.add(threading.get_ident())
            _time.sleep(0.02 * ((7 - x) % 5))  # finish out of order
            if x == 3:
                raise ValueError("boom3")
            return x * 10

        items = list(range(8))
        out = p18.run_ordered_parallel(_fn, items, max_workers=4)
        self.assertEqual([it for it, _, _ in out], items)
        self.assertEqual([r for _, r, e in out if not e], [0, 10, 20, 40, 50, 60, 70])
        self.assertEqual(out[3][1], None)
        self.assertIn("ValueError", out[3][2])
        self.assertIn("boom3", out[3][2])
        self.assertTrue(all(e == "" for i, (_, _, e) in enumerate(out) if i != 3))
        self.assertGreater(len(seen_threads), 1)
        self.assertEqual(p18.run_ordered_parallel(_fn, [], max_workers=8), [])
        single = p18.run_ordered_parallel(lambda x: x + 1, [1, 2], max_workers=1)
        self.assertEqual(single, [(1, 2, ""), (2, 3, "")])

    def test_phash_restore_ok_boundaries(self) -> None:
        base = "0000000000000000"
        self.assertTrue(p18.phash_restore_ok(base, base))
        self.assertTrue(p18.phash_restore_ok(base, "000000000000000f"))  # dist 4
        self.assertFalse(p18.phash_restore_ok(base, "000000000000001f"))  # dist 5
        self.assertTrue(p18.phash_restore_ok(base, "000000000000001f", max_dist=5))
        self.assertFalse(p18.phash_restore_ok("", base))
        self.assertFalse(p18.phash_restore_ok(base, "zz"))
        self.assertEqual(p18.phash_hamming_distance_hex("ffffffffffffffff", base), 64)
        try:
            import p16_ocr_common as p16c
        except Exception:
            p16c = None
        if p16c is not None:
            for a, b in (("0123456789abcdef", "fedcba9876543210"), (base, "000000000000001f")):
                self.assertEqual(p18.phash_hamming_distance_hex(a, b), p16c.phash_hamming_distance(a, b))

    def test_should_run_gemma_given_qwen(self) -> None:
        vocab = {"mælk", "sukker", "salt", "vand", "hvede", "mel", "indeholder", "og", "kan", "spor", "af"}
        good = "Ingredienser: hvede mel, vand, sukker, salt og mælk. Kan indeholde spor af nødder."
        self.assertGreaterEqual(len(good), 40)
        self.assertEqual(p18.should_run_gemma_given_qwen(good, vocab), (True, "ok"))
        self.assertEqual(p18.should_run_gemma_given_qwen("", vocab), (False, "qwen_empty_or_loop"))
        self.assertEqual(
            p18.should_run_gemma_given_qwen(good, vocab, loop_fn=lambda t: True), (False, "qwen_empty_or_loop")
        )
        self.assertEqual(
            p18.should_run_gemma_given_qwen("SE\nsocker salt vatten\nFI\nsokeri suola vesi", vocab),
            (False, "qwen_no_dk_section"),
        )
        # length slack: 30..(max+35) passes the length check, outside is pruned
        short_ok = "mælk sukker salt vand hvede mel og"  # 34 chars
        self.assertEqual(len(short_ok), 34)
        self.assertEqual(p18.should_run_gemma_given_qwen(short_ok, vocab), (True, "ok"))
        self.assertEqual(p18.should_run_gemma_given_qwen("mælk sukker salt vand", vocab), (False, "qwen_len_far_out_of_range"))
        long_ok = ("mælk og " * 40)[: 240 + 35].strip()
        self.assertLessEqual(len(long_ok), 275)
        self.assertTrue(p18.should_run_gemma_given_qwen(long_ok, vocab)[0])
        too_long = "mælk og " * 40  # 320 chars
        self.assertEqual(p18.should_run_gemma_given_qwen(too_long, vocab), (False, "qwen_len_far_out_of_range"))
        self.assertTrue(p18.should_run_gemma_given_qwen(too_long, vocab, max_dk_chars=300)[0])
        # lexicon: ratio 0.40 passes (looser than real 0.50 gate), below is pruned
        words5 = "mælk sukker qqqa qqqb qqqc mælk sukker qqqd qqqe qqqf"  # 4/10 = 0.40
        self.assertEqual(p18.should_run_gemma_given_qwen(words5, vocab), (True, "ok"))
        words3 = "mælk qqqa qqqb qqqc qqqd qqqe mælk qqqf qqqg qqqh sukker"  # 3/11 < 0.40
        self.assertEqual(p18.should_run_gemma_given_qwen(words3, vocab), (False, "qwen_non_danish_far_below"))
        # strip_fn is applied before checks
        self.assertEqual(
            p18.should_run_gemma_given_qwen("**" + good + "**", vocab, strip_fn=lambda t: t.replace("**", "")),
            (True, "ok"),
        )


class P18OffIdleAndFetchTests(unittest.TestCase):
    def test_off_idle_stopper_ignores_seen_prefix(self) -> None:
        st = p18.OffIdleStopper(5)
        for _ in range(400):  # already-harvested tail: no fresh barcodes at all
            self.assertFalse(st.step(had_fresh=False, kept_delta=0))
        self.assertFalse(st.seen_any_fresh)
        self.assertEqual(st.idle_rgs_since_last_keep, 0)
        for _ in range(400):  # unseen-but-unusable rows before the first keep must not arm the stopper
            self.assertFalse(st.step(had_fresh=True, kept_delta=0))
        self.assertTrue(st.seen_any_fresh)
        self.assertFalse(st.armed)
        self.assertEqual(st.idle_rgs_since_last_keep, 0)
        legacy = p18.OffIdleStopper(5, arm_on_first_keep=False)
        for _ in range(400):
            self.assertFalse(legacy.step(had_fresh=False, kept_delta=0))
        self.assertFalse(legacy.step(had_fresh=True, kept_delta=0))
        self.assertTrue(legacy.armed)

    def test_off_idle_stopper_triggers_on_exhaustion_and_resets(self) -> None:
        st = p18.OffIdleStopper(3)
        self.assertFalse(st.step(had_fresh=True, kept_delta=1))   # first keep arms
        self.assertFalse(st.step(had_fresh=True, kept_delta=0))   # idle 1
        self.assertFalse(st.step(had_fresh=False, kept_delta=0))  # idle 2
        self.assertFalse(st.step(had_fresh=True, kept_delta=2))   # reset
        self.assertEqual(st.idle_rgs_since_last_keep, 0)
        self.assertFalse(st.step(had_fresh=False, kept_delta=0))
        self.assertFalse(st.step(had_fresh=False, kept_delta=0))
        self.assertTrue(st.step(had_fresh=False, kept_delta=0))   # idle 3 -> stop
        st.note_keep()
        self.assertFalse(st.should_stop())
        off = p18.OffIdleStopper(0)
        for _ in range(1000):
            self.assertFalse(off.step(had_fresh=True, kept_delta=1 if _ == 0 else 0))

    def test_incremental_fetch_checkpoints_preserve_prefix_and_early_stop(self) -> None:
        import argparse
        import io
        import types

        from PIL import Image

        try:
            import p16_ocr_common as p16c
            import p16_prepare_ocr_dataset as realprep
            import p18_surgical_eval as ev
        except Exception as exc:  # pragma: no cover - optional deps missing
            self.skipTest(f"p16/p18 modules unavailable: {exc}")

        def mkimg(seed: int) -> bytes:
            rng = np.random.default_rng(seed)
            small = (rng.random((8, 8, 3)) * 255).astype("uint8")
            img = Image.fromarray(small).resize((600, 450), resample=Image.NEAREST)
            buf = io.BytesIO()
            img.save(buf, format="PNG")
            return buf.getvalue()

        def http_get(url: str) -> bytes:
            import zlib

            return mkimg(zlib.crc32(url.encode("utf-8")))  # deterministic per URL (thread-safe)

        class Col:
            def __init__(self, v: List[Any]) -> None:
                self.v = v

            def to_pylist(self) -> List[Any]:
                return self.v

        class Tbl:
            def __init__(self, rows: List[Dict[str, Any]]) -> None:
                self.rows = rows

            def column(self, n: str) -> Col:
                return Col([r[n] for r in self.rows])

            def take(self, idx: Sequence[int]) -> "Tbl":
                return Tbl([self.rows[i] for i in idx])

            def to_pylist(self) -> List[Dict[str, Any]]:
                return self.rows

        n_rg = 40
        # rg 39..36 = already-seen tail prefix; 35..30 fresh with images; below: fresh but no images (exhausted)
        rows_by_rg: Dict[int, List[Dict[str, Any]]] = {}
        for rg in range(n_rg):
            rows_by_rg[rg] = [
                {"code": f"57{rg:03d}{i:07d}", "countries_tags": ["en:denmark"],
                 "url": (f"https://off/{rg}/{i}.jpg" if rg >= 30 else "")}
                for i in range(3)
            ]

        class FakePF:
            def __init__(self, *a: Any, **k: Any) -> None:
                self.num_row_groups = n_rg
                self.schema = types.SimpleNamespace(names=["code", "countries_tags", "url"])
                self.schema_arrow = self.schema

            def read_row_group(self, rg: int, columns: Any = None) -> Tbl:
                return Tbl(rows_by_rg[rg])

        fake_prep = types.SimpleNamespace(
            WIKIMEDIA_CATEGORIES_DA=("A",),
            OFF_REQUIRED_COLUMNS=("code", "countries_tags", "url"),
            _validate_and_encode_jpeg=realprep._validate_and_encode_jpeg,
            has_readable_text_cpu=lambda b: (True, "fake"),
            fetch_wikimedia_candidates=lambda **kw: [{"url": f"https://w/{i}.jpg"} for i in range(6)],
            _http_get_bytes=http_get,
            _is_danish_country_tags=lambda v: True,
            _format_off_row=lambda row: {"code": row["code"], "url": row["url"], "ingredients_text_da": ""},
        )

        saved_mods = {k: sys.modules.get(k) for k in ("pyarrow", "pyarrow.parquet", "huggingface_hub")}
        pa_mod = types.ModuleType("pyarrow")
        pq_mod = types.ModuleType("pyarrow.parquet")
        pq_mod.ParquetFile = FakePF  # type: ignore[attr-defined]
        pa_mod.parquet = pq_mod  # type: ignore[attr-defined]
        hf_mod = types.ModuleType("huggingface_hub")
        hf_mod.HfFileSystem = lambda: None  # type: ignore[attr-defined]
        sys.modules.update({"pyarrow": pa_mod, "pyarrow.parquet": pq_mod, "huggingface_hub": hf_mod})
        old_ckpt = ev.OFF_CHECKPOINT_EVERY
        ev.OFF_CHECKPOINT_EVERY = 4
        try:
            with tempfile.TemporaryDirectory() as td:
                work, save = Path(td) / "work", Path(td) / "drive"
                meta = work / "staged_inputs" / "p16_meta"
                meta.mkdir(parents=True)
                save.mkdir()
                (meta / "p16_train_manifest.jsonl").write_text("", encoding="utf-8")
                (meta / "eval_p16_gt_locked.json").write_text(json.dumps({"records": []}), encoding="utf-8")
                prev = []
                for sid, src, url in (
                    ("p18_wiki_0000", "wikimedia_da", "https://w/0.jpg"),
                    ("p18_off_57039" + "0000000", "openfoodfacts_da", "https://off/39/0.jpg"),
                ):
                    jpeg = realprep._validate_and_encode_jpeg(http_get(url))[0]
                    tmp_img = Path(td) / "o.jpg"
                    tmp_img.write_bytes(jpeg)
                    prev.append({"sample_id": sid, "source": src, "rel_path": f"{sid}.jpg", "local_path": "x",
                                 "url": url, "sha256": p18.compute_file_sha256(tmp_img),
                                 "phash": p16c.compute_phash64(str(tmp_img))})
                # mark the 4 tail row groups as already harvested
                rej = [{"sample_id": f"off_{r['code']}", "source": "openfoodfacts_da", "url": r["url"], "reason": "dup"}
                       for rg in range(36, 40) for r in rows_by_rg[rg]]
                ev._atomic_write_json(save / ev.CANDS_AUDIT_DRIVE_NAME, {"candidates": prev, "rejected": rej})
                orig_sha = p18.compute_file_sha256(save / ev.CANDS_AUDIT_DRIVE_NAME)

                args = argparse.Namespace(work_dir=str(work), save_dir=str(save), force=False,
                                          target_wiki=4, target_off=50, off_max_idle_rgs=5)
                ev.run_phase3_fetch(args, p16c, fake_prep)
                b = json.loads((save / ev.CANDS_AUDIT_DRIVE_NAME).read_text(encoding="utf-8"))
                ids = [c["sample_id"] for c in b["candidates"]]
                self.assertEqual(ids[:2], [c["sample_id"] for c in prev])
                self.assertEqual(b["n_preserved_prefix"], 2)
                new_rej = [r.get("reason") for r in b["rejected"][len(rej):]]
                self.assertEqual(b["counts"]["wikimedia_da"], 4, msg=f"rejected={new_rej}")
                self.assertEqual(b["counts"]["openfoodfacts_da"], 1 + 18)  # rg 35..30 x 3 rows
                self.assertEqual(b["off_early_stopped_idle_rgs"], 5)
                self.assertTrue(b["fetch_complete"])
                self.assertEqual(len(set(ids)), len(ids))
                self.assertEqual(p18.compute_file_sha256(save / ev.CANDS_AUDIT_V1_BACKUP_NAME), orig_sha)
                # stopper arms on the first keep (rg30 flush of 18 rows); rg29..25 are idle -> stop at rg25.
                self.assertEqual(b["off_scan_last_rg"], 25)
        finally:
            ev.OFF_CHECKPOINT_EVERY = old_ckpt
            for k, v in saved_mods.items():
                if v is None:
                    sys.modules.pop(k, None)
                else:
                    sys.modules[k] = v


class P18DynamicCountAndAlnumTests(unittest.TestCase):
    def test_strip_to_alnum_for_cer(self) -> None:
        self.assertEqual(p18.strip_to_alnum_for_cer("Se efter tog | ← → | TRENO_IN!"), "Se efter tog TRENO IN")
        self.assertEqual(p18.strip_to_alnum_for_cer("Grød, æble & ØKO: 120 g."), "Grød æble ØKO 120 g")
        self.assertEqual(p18.strip_to_alnum_for_cer("Süß ß ä ö ü Å"), "Süß ß ä ö ü Å")
        self.assertEqual(p18.strip_to_alnum_for_cer("  ← | → ...  "), "")
        self.assertEqual(p18.strip_to_alnum_for_cer(None), "")  # type: ignore[arg-type]

    def test_alnum_normalized_cer(self) -> None:
        calls = []

        def fake_cer(a: str, b: str) -> float:
            calls.append((a, b))
            return 0.0 if a == b else 0.5

        self.assertEqual(p18.alnum_normalized_cer("Se efter tog | ← →", "Se efter tog", fake_cer), 0.0)
        self.assertEqual(calls[-1], ("Se efter tog", "Se efter tog"))
        self.assertEqual(p18.alnum_normalized_cer("", "abc", fake_cer), 1.0)
        self.assertEqual(p18.alnum_normalized_cer("← →", "abc", fake_cer), 1.0)
        self.assertEqual(p18.alnum_normalized_cer("abc", "abd", fake_cer), 0.5)

    def test_assign_target_langs_dynamic_counts(self) -> None:
        sids150 = [f"s_{i:03d}" for i in range(150)]
        d150 = p18.assign_target_langs_120zh_30en(sids150, seed=20261218)
        self.assertEqual(sum(1 for v in d150.values() if v == "中文"), 120)
        self.assertEqual(sum(1 for v in d150.values() if v == "英语"), 30)
        # identical to the legacy fixed 120/30 shuffle
        import random as _r

        legacy = ["中文"] * 120 + ["英语"] * 30
        _r.Random(20261218).shuffle(legacy)
        self.assertEqual(d150, dict(zip(sorted(sids150), legacy)))
        sids112 = [f"s_{i:03d}" for i in range(112)]
        d112 = p18.assign_target_langs_120zh_30en(sids112, seed=20261218)
        self.assertEqual(len(d112), 112)
        self.assertEqual(sum(1 for v in d112.values() if v == "英语"), 22)  # round(112*0.2)=22
        self.assertEqual(sum(1 for v in d112.values() if v == "中文"), 90)
        self.assertEqual(d112, p18.assign_target_langs_120zh_30en(list(reversed(sids112)), seed=20261218))
        with self.assertRaises(ValueError):
            p18.assign_target_langs_120zh_30en([f"s_{i}" for i in range(89)])
        self.assertEqual(len(p18.assign_target_langs_120zh_30en([f"s_{i}" for i in range(90)])), 90)


class P18Commit9FixesTests(unittest.TestCase):
    def _da_vocab(self) -> set[str]:
        return {
            "ingredienser", "rugmel", "vand", "salt", "gær", "sukker", "mælk",
            "opbevaring", "tørt", "og", "med", "fra", "til", "kan", "af", "på",
            "økologisk", "kaffe", "flasken", "er", "lavet", "dansk", "butik",
            "åbningstider", "kartofler", "kog", "min", "ved", "fløde", "stivelse",
        }

    def test_merge_adjudication_consensus_drop_override_max_dk_chars_and_idempotency(self) -> None:
        import argparse
        import p18_surgical_eval as ev

        vocab = self._da_vocab()
        long_custom = (
            "Ingredienser: Økologisk rugmel, vand, salt, gær, mælk og sukker fra dansk butik. "
            "Opbevaring: Tørt og ikke for varmt. Kartofler og fløde med stivelse kog til 25 min ved 200 grader. "
            "Flasken er lavet af økologisk vand med salt og rugmel fra dansk kaffe på åbningstider 279."
        )
        self.assertGreater(len(long_custom), 240)
        self.assertLessEqual(len(long_custom), 320)

        with tempfile.TemporaryDirectory() as td:
            work, save = Path(td) / "work", Path(td) / "drive"
            work.mkdir()
            save.mkdir()
            pending_path = work / "p16_wild_real_150_gt_pending.json"
            pending_obj = {
                "consensus_pass_rate": 0.9,
                "max_dk_chars": 320,
                "adjudication_merged": False,
                "records": [
                    {
                        "sample_id": "c_keep",
                        "source": "openfoodfacts_da",
                        "clean_src": "Ingredienser: Rugmel, vand, salt, gær og mælk fra dansk butik.",
                    },
                    {
                        "sample_id": "c_override",
                        "source": "wikimedia_da",
                        "clean_src": "Kaffe og mælk med vand og salt i dansk butik med åbningstider.",
                    },
                    {
                        "sample_id": "c_drop",
                        "source": "openfoodfacts_da",
                        "clean_src": "Flasken er lavet af vand med salt og sukker fra dansk butik.",
                    },
                ],
            }
            band_items = [
                {
                    "sample_id": "b_qwen",
                    "source": "openfoodfacts_da",
                    "rel_path": "b_qwen.jpg",
                    "alnum_cer_qg": 0.11,
                    "raw_cer_qg": 0.12,
                    "qwen_dk_text": "Opbevaring tørt med kartofler og fløde og stivelse til dansk butik.",
                    "gemma_dk_text": "Other text",
                },
                {
                    "sample_id": "b_custom_long",
                    "source": "openfoodfacts_da",
                    "rel_path": "b_custom_long.jpg",
                    "alnum_cer_qg": 0.13,
                    "raw_cer_qg": 0.14,
                    "qwen_dk_text": "short",
                    "gemma_dk_text": "short",
                },
                {
                    "sample_id": "b_drop",
                    "source": "wikimedia_da",
                    "rel_path": "b_drop.jpg",
                    "alnum_cer_qg": 0.14,
                    "raw_cer_qg": 0.14,
                    "qwen_dk_text": "drop me",
                    "gemma_dk_text": "drop me",
                },
            ]
            decisions = [
                {"sample_id": "c_override", "gt_override": "Kaffe og mælk med vand og salt til åbningstider i dansk butik."},
                {"sample_id": "c_drop", "action": "drop"},
                {"sample_id": "b_qwen", "action": "use_qwen"},
                {"sample_id": "b_custom_long", "action": "custom", "text": long_custom},
                {"sample_id": "b_drop", "action": "drop"},
            ]
            ev._atomic_write_json(save / ev.ADJUDICATION_BAND_NAME, band_items)
            ev._atomic_write_json(save / ev.ADJUDICATION_DECISIONS_NAME, decisions)

            # Note: args.max_dk_chars deliberately left at 240; must inherit 320 from pending_obj!
            args = argparse.Namespace(
                work_dir=str(work),
                save_dir=str(save),
                max_dk_chars=240,
                min_selected=3,
                adjudication_decisions="",
            )
            merged = ev._merge_adjudication_decisions(args, pending_obj, pending_path, vocab)
            self.assertTrue(merged["adjudication_merged"])
            self.assertEqual(merged["max_dk_chars"], 320)
            sids = [r["sample_id"] for r in merged["records"]]
            self.assertEqual(sids, ["c_keep", "c_override", "b_qwen", "b_custom_long"])
            self.assertNotIn("c_drop", sids)
            summ = merged["adjudication_summary"]
            self.assertEqual(summ["consensus_dropped"], 1)
            self.assertEqual(summ["dropped"], 1)
            self.assertEqual(summ["accepted"], 2)
            self.assertEqual(summ["gt_overrides"], 1)
            self.assertEqual(summ["rejected"], {})
            overridden = next(r for r in merged["records"] if r["sample_id"] == "c_override")
            self.assertTrue(overridden["gt_override_applied"])
            self.assertIn("til åbningstider", overridden["clean_src"])

            # Idempotency: second call returns unchanged object without re-dropping/re-adding
            merged2 = ev._merge_adjudication_decisions(args, merged, pending_path, vocab)
            self.assertEqual([r["sample_id"] for r in merged2["records"]], sids)

            # Guard: dropping below min_selected must raise RuntimeError and NOT set adjudication_merged
            pending_small = {
                "consensus_pass_rate": 0.9,
                "max_dk_chars": 320,
                "adjudication_merged": False,
                "records": [
                    {"sample_id": "c_drop", "source": "openfoodfacts_da", "clean_src": "x" * 50},
                    {"sample_id": "c_keep", "source": "openfoodfacts_da", "clean_src": "y" * 50},
                ],
            }
            ev._atomic_write_json(save / ev.ADJUDICATION_DECISIONS_NAME, [{"sample_id": "c_drop", "action": "drop"}])
            args_strict = argparse.Namespace(
                work_dir=str(work), save_dir=str(save), max_dk_chars=240, min_selected=2, adjudication_decisions=""
            )
            with self.assertRaises(RuntimeError):
                ev._merge_adjudication_decisions(args_strict, pending_small, work / "p_small.json", vocab)
            self.assertFalse(pending_small["adjudication_merged"])

    def test_gemini_translate_thinking_filter_and_non_stop_error(self) -> None:
        from unittest import mock
        import p18_surgical_eval as ev

        captured_bodies: List[Dict[str, Any]] = []

        class _FakeResp:
            def __init__(self, payload: Dict[str, Any]) -> None:
                self._data = json.dumps(payload).encode("utf-8")

            def read(self) -> bytes:
                return self._data

            def __enter__(self) -> "_FakeResp":
                return self

            def __exit__(self, *_a: Any) -> bool:
                return False

        def _make_urlopen(payload: Dict[str, Any]):
            def _fake_open(req: Any, timeout: int = 60) -> _FakeResp:
                captured_bodies.append(json.loads(req.data.decode("utf-8")))
                return _FakeResp(payload)

            return _fake_open

        ok_payload = {
            "modelVersion": "gemini-2.5-pro-001",
            "candidates": [
                {
                    "finishReason": "STOP",
                    "content": {
                        "parts": [
                            {"text": "Internal chain of thought...", "thought": True},
                            {"text": "净重：400克。"},
                        ]
                    },
                }
            ],
        }
        with mock.patch("urllib.request.urlopen", side_effect=_make_urlopen(ok_payload)):
            txt, ver, _ = ev._call_gemini_translate("dummy_key", "gemini-2.5-pro", "translate this", max_retries=0)
        self.assertEqual(txt, "净重：400克。")
        self.assertEqual(ver, "gemini-2.5-pro-001")
        self.assertEqual(captured_bodies[-1]["generationConfig"]["maxOutputTokens"], 4096)
        self.assertEqual(captured_bodies[-1]["generationConfig"]["thinkingConfig"], {"thinkingBudget": 128})

        # gemini-4-hydrogen priority selection and thinkingConfig / maxOutputTokens=4096
        picked_g4 = p18.select_live_pinned_gemini_model(
            [
                "models/gemini-2.5-pro",
                "models/gemini-3.8-flash",
                "models/gemini-4-neon",
                "models/gemini-4-hydrogen",
                "models/gemini-3.1-pro-preview",
            ]
        )
        self.assertEqual(picked_g4, "gemini-4-hydrogen")
        with mock.patch("urllib.request.urlopen", side_effect=_make_urlopen(ok_payload)):
            ev._call_gemini_translate("dummy_key", "gemini-4-hydrogen", "translate this", max_retries=0)
        self.assertEqual(captured_bodies[-1]["generationConfig"]["maxOutputTokens"], 4096)
        self.assertEqual(captured_bodies[-1]["generationConfig"]["thinkingConfig"], {"thinkingBudget": 128})

        with mock.patch("urllib.request.urlopen", side_effect=_make_urlopen(ok_payload)):
            ev._call_gemini_translate("dummy_key", "gemini-3.8-flash", "translate this", max_retries=0)
        self.assertEqual(captured_bodies[-1]["generationConfig"]["thinkingConfig"], {"thinkingBudget": 0})

        # Non-STOP (MAX_TOKENS) must raise RuntimeError immediately
        trunc_payload = {
            "modelVersion": "gemini-2.5-pro",
            "candidates": [
                {
                    "finishReason": "MAX_TOKENS",
                    "content": {"parts": [{"text": "截断的"}]},
                }
            ],
        }
        with mock.patch("urllib.request.urlopen", side_effect=_make_urlopen(trunc_payload)):
            with self.assertRaises(RuntimeError) as ctx:
                ev._call_gemini_translate("dummy_key", "gemini-2.5-pro", "translate this", max_retries=2)
        self.assertIn("MAX_TOKENS", str(ctx.exception))

        # Only thought parts (empty non-thought output) must raise RuntimeError
        thought_only = {
            "modelVersion": "gemini-2.5-pro",
            "candidates": [
                {
                    "finishReason": "STOP",
                    "content": {"parts": [{"text": "only thinking", "thought": True}]},
                }
            ],
        }
        with mock.patch("urllib.request.urlopen", side_effect=_make_urlopen(thought_only)):
            with self.assertRaises(RuntimeError):
                ev._call_gemini_translate("dummy_key", "gemini-2.5-pro", "translate this", max_retries=0)

    def test_comet_python_subprocess_mock_and_gold_rule_preview(self) -> None:
        from unittest import mock
        import p18_surgical_eval as ev

        suites = {
            "s1": {"clean_srcs": ["src1", "src2"], "refs": ["ref1", "ref2"]},
        }
        all_hyps = {
            "t1": {"suites": {"s1": ["hyp1", "hyp2"]}},
        }
        seen_cmds: List[List[str]] = []

        def _fake_subproc_run(cmd: List[str], check: bool = True) -> Any:
            seen_cmds.append(list(cmd))
            in_p, out_p, model_id = Path(cmd[3]), Path(cmd[4]), cmd[5]
            self.assertEqual(model_id, p18.COMET_MODEL_ID)
            payload = json.loads(in_p.read_text(encoding="utf-8"))
            self.assertEqual(len(payload["t1"]["s1"]), 2)
            out_p.write_text(json.dumps({"t1": {"s1": [0.81, 0.92]}}), encoding="utf-8")
            return mock.MagicMock(returncode=0)

        with mock.patch("subprocess.run", side_effect=_fake_subproc_run):
            res = ev._score_comet_all_tags(suites, all_hyps, ["t1"], comet_python="/fake/comet_venv/bin/python")
        self.assertEqual(seen_cmds[0][0], "/fake/comet_venv/bin/python")
        self.assertEqual(seen_cmds[0][1], "-c")
        self.assertEqual(res, {"t1": {"s1": [0.81, 0.92]}})

        # Gold rule preview checks breakdown fields
        legacy = lambda _s, h, t: bool(str(h or "").strip())
        recs = [
            {
                "sample_id": "ok_zh",
                "target_lang": "中文",
                "clean_src": "Bedst før 12.05.2027, opbevares tørt",
                "gold_translation": "最佳食用期至2027年5月12日，请干燥保存",
            },
            {
                "sample_id": "bad_en_copy",
                "target_lang": "英语",
                "clean_src": "Dette er en lang dansk meddelelse om åbningstider i butikken.",
                "gold_translation": "Dette er en lang dansk meddelelse om åbningstider i butikken.",
            },
        ]
        prev = ev._build_gold_rule_self_check_preview(recs, legacy)
        self.assertEqual(prev["n"], 2)
        self.assertEqual(prev["gold_pass_count"], 1)
        self.assertEqual(prev["gold_pass_rate"], 0.5)
        self.assertFalse(prev["meets_098_gate"])
        self.assertEqual(len(prev["failed_items"]), 1)
        fi = prev["failed_items"][0]
        self.assertEqual(fi["sample_id"], "bad_en_copy")
        self.assertTrue(fi["legacy_ok"])
        self.assertTrue(fi["target_script_ok"])
        self.assertTrue(fi["en_copy"])

    def test_phase3_lock_and_phase4_restore_from_drive(self) -> None:
        import argparse
        import types
        from unittest import mock
        import p18_surgical_eval as ev

        with tempfile.TemporaryDirectory() as td:
            work, save = Path(td) / "work", Path(td) / "drive"
            work.mkdir()
            save.mkdir()
            # 1) run_phase3_lock_dataset restores pending_lock from Drive
            pending_payload = {
                "mean_ocr_cer": 0.03,
                "ocr_empty_count": 0,
                "records": [
                    {
                        "sample_id": f"s_{i}",
                        "source": "openfoodfacts_da",
                        "clean_src": f"Dansk tekst {i}",
                        "gold_translation": f"中文译文 {i}",
                    }
                    for i in range(3)
                ],
                "dev_17": [],
            }
            ev._atomic_write_json(save / "p16_wild_real_150_pending_lock.json", pending_payload)
            args_lock = argparse.Namespace(work_dir=str(work), save_dir=str(save), min_selected=3)
            ev.run_phase3_lock_dataset(args_lock)
            self.assertTrue((work / "p16_wild_real_150_pending_lock.json").is_file())
            self.assertTrue((save / "p16_wild_real_n3.jsonl").is_file())

            # 2) _ensure_phase4_model_and_ckpts restores checkpoints + downloads base model
            for cname in ("p8_1_final_step_00312.pt", "p8_2_final_step_00250.pt"):
                ev._atomic_write_bytes(save / "final_ckpts" / cname, f"dummy-{cname}".encode("utf-8"))

            dl_calls: List[Tuple[str, str]] = []

            def _fake_snap(repo_id: str, local_dir: str) -> str:
                dl_calls.append((repo_id, local_dir))
                p = Path(local_dir)
                p.mkdir(parents=True, exist_ok=True)
                (p / "model.safetensors").write_bytes(b"safetensors")
                return local_dir

            hf_mod = types.ModuleType("huggingface_hub")
            hf_mod.snapshot_download = _fake_snap  # type: ignore[attr-defined]
            with mock.patch.dict(sys.modules, {"huggingface_hub": hf_mod}):
                args_p4 = argparse.Namespace(work_dir=str(work), save_dir=str(save))
                hf_dir, c1, c2 = ev._ensure_phase4_model_and_ckpts(args_p4)
            self.assertTrue((hf_dir / "model.safetensors").is_file())
            self.assertTrue(c1.is_file() and c2.is_file())
            self.assertEqual(len(dl_calls), 1)
            self.assertEqual(dl_calls[0][0], ev.STUDENT_REPO)

    def test_calibrated_mtmd_runner_uses_inline_chat_template(self) -> None:
        import types
        from unittest import mock
        import p18_surgical_eval as ev

        class _FakeImg:
            width = 280
            height = 280

            def save(self, path: str, format: str = "PNG") -> None:
                Path(path).write_bytes(b"png")

        fake_p16 = types.SimpleNamespace(
            DEFAULT_FULL_MAX_EDGE=1008,
            PATCH_ALIGN=28,
            XIAOMI_OCR_USER_PROMPT="Transcribe text.",
            DEFAULT_N_CTX=4096,
            DEFAULT_IMAGE_MAX_TOKENS=1024,
            resize_for_xiaomi_ocr=lambda *_a, **_kw: _FakeImg(),
            clean_vlm_ocr_text=lambda s: s.strip(),
        )
        seen_cmds: List[List[str]] = []

        def _fake_run(cmd: List[str], **_kw: Any) -> Any:
            seen_cmds.append(list(cmd))
            return mock.MagicMock(returncode=0, stdout="DANSK TEKST\n", stderr="")

        with tempfile.TemporaryDirectory() as td:
            runner = ev._CalibratedMtmdRunnerCompat(fake_p16, "/bin/llama-mtmd-cli", td)
            with mock.patch("subprocess.run", side_effect=_fake_run):
                out = runner.run_once("m.gguf", "mm.gguf", str(Path(td) / "a.jpg"), max_predict_tokens=256, temp_dir=td)
            self.assertEqual(out, "DANSK TEKST")
            cmd = seen_cmds[0]
            self.assertIn("--jinja", cmd)
            self.assertIn("--chat-template", cmd)
            self.assertNotIn("--chat-template-file", cmd)
            self.assertNotIn("--reasoning-budget", cmd)


class P18HybridAndQeSuitesTests(unittest.TestCase):
    def test_rule_self_check_hybrid_and_all_none_primary_suite(self) -> None:
        import p17_mt_eval_fixes as mtf

        legacy_validate = lambda _s, h, t: (
            bool(str(h or "").strip())
            and (
                bool(re.search(r"[\u4e00-\u9fff0-9]", h))
                if t == "中文"
                else (bool(re.search(r"[a-zA-Z]", h)) if t == "英语" else True)
            )
        )
        hybrid_suite = {
            "clean_srcs": [
                "Bedst før 12.05.2027, opbevares tørt",
                "Dette er en lang dansk meddelelse om åbningstider i butikken.",
                "Ingredienser: Vand, rugmel, salt og gær fra dansk bageri.",
            ],
            "refs": [
                "最佳食用期至2027年5月12日，请干燥保存",
                None,
                "配料：水、黑麦粉、盐和来自丹麦面包店的酵母。",
            ],
            "tlangs": ["中文", "英语", "中文"],
        }
        suites = {sn: hybrid_suite for sn in p18.VERIFIER_PRIMARY_SUITES}
        gl_items = [
            {
                "id": "g1",
                "track": "glossary",
                "src": "Hvorfor er det sådan?",
                "must_contain": ["因此"],
                "target": "因此就是这样。",
                "glossary": [["hvorfor", "因此"]],
            },
            {
                "id": "g2_superset",
                "track": "glossary",
                "src": "Engelsk er et lingua franca.",
                "must_contain": ["通用语"],
                "target": "英语是一种通用语。",
                "glossary": [["lingua franca", "通用语"]],
            },
        ]
        res = p18.run_rule_and_glossary_self_check(suites, legacy_validate, gl_items, mtf.score_glossary_track)
        self.assertTrue(res["ok"], msg=f"Unexpected failures: {res['failures']}")
        self.assertEqual(res["glossary"]["synonym_probe_count"], 1)  # superset "通用语"->"通用语言" skipped
        self.assertEqual(res["glossary"]["synonym_strict_hits"], 0)
        self.assertEqual(res["glossary"]["synonym_lenient_hits"], 1)
        self.assertEqual(res["suites"]["p11_aligned"]["n"], 3)
        self.assertEqual(res["suites"]["p11_aligned"]["ref_n"], 2)
        self.assertEqual(res["suites"]["p11_aligned"]["gold_pass_rate"], 1.0)
        self.assertEqual(res["suites"]["p11_aligned"]["empty_fail_rate"], 1.0)
        self.assertEqual(res["suites"]["p11_aligned"]["copy_fail_rate"], 1.0)

        # Primary suite with all None refs MUST fail
        all_none = dict(suites)
        all_none["p11_aligned"] = {
            "clean_srcs": hybrid_suite["clean_srcs"],
            "refs": [None, None, None],
            "tlangs": hybrid_suite["tlangs"],
        }
        res_bad = p18.run_rule_and_glossary_self_check(all_none, legacy_validate, gl_items, mtf.score_glossary_track)
        self.assertFalse(res_bad["ok"])
        self.assertTrue(any("zero gold references" in f for f in res_bad["failures"]))

    def test_is_score_cache_valid_with_comet_required_suites(self) -> None:
        cache = {
            "hyps_sha256": "abc123",
            "mx_scores": {"t1": {"clean_pure": [1.2], "p11_aligned": [2.1], "p12_wild": [1.8]}},
            "comet_scores": {"t1": {"clean_pure": [0.85], "p11_aligned": [0.78], "p12_wild": []}},
        }
        # Default strict mode rejects empty comet array on p12_wild
        self.assertFalse(p18.is_score_cache_valid(cache, "abc123", ["t1"], ["clean_pure", "p11_aligned", "p12_wild"]))
        # Passing comet_required_suites allows empty list on zero-ref p12_wild
        self.assertTrue(
            p18.is_score_cache_valid(
                cache,
                "abc123",
                ["t1"],
                ["clean_pure", "p11_aligned", "p12_wild"],
                comet_required_suites=["clean_pure", "p11_aligned"],
            )
        )
        # Still rejects non-list on zero-ref suite or empty list on required suite
        bad_non_list = {
            **cache,
            "comet_scores": {"t1": {"clean_pure": [0.85], "p11_aligned": [0.78], "p12_wild": None}},
        }
        self.assertFalse(
            p18.is_score_cache_valid(
                bad_non_list,
                "abc123",
                ["t1"],
                ["clean_pure", "p11_aligned", "p12_wild"],
                comet_required_suites=["clean_pure", "p11_aligned"],
            )
        )
        bad_req_empty = {
            **cache,
            "comet_scores": {"t1": {"clean_pure": [], "p11_aligned": [0.78], "p12_wild": []}},
        }
        self.assertFalse(
            p18.is_score_cache_valid(
                bad_req_empty,
                "abc123",
                ["t1"],
                ["clean_pure", "p11_aligned", "p12_wild"],
                comet_required_suites=["clean_pure", "p11_aligned"],
            )
        )

    def test_null_safe_forbid_keys_mean_or_none_and_zero_ref_comet_guard(self) -> None:
        from unittest import mock
        import p18_surgical_eval as ev

        self.assertEqual(ev._mean_or_none([0.8, 0.9]), 0.85)
        self.assertIsNone(ev._mean_or_none([]))

        suites = {
            "p11_aligned": {
                "clean_srcs": ["  Rugmel  og vand ", "Salt"],
                "refs": ["黑麦粉和水", None],
                "ref_count": 1,
            },
            "p12_wild": {
                "clean_srcs": ["Åbningstider 08-18"],
                "refs": [None],
                "ref_count": 0,
            },
        }
        fkeys = ev._collect_suite_forbid_keys(suites)
        self.assertEqual(fkeys, {"rugmel og vand", "salt", "黑麦粉和水", "åbningstider 08-18"})

        all_hyps = {
            "t1": {
                "suites": {
                    "p11_aligned": ["h1", "h2"],
                    "p12_wild": ["h3"],
                }
            }
        }

        def _fake_subproc_run(cmd: List[str], check: bool = True) -> Any:
            in_p, out_p = Path(cmd[3]), Path(cmd[4])
            payload = json.loads(in_p.read_text(encoding="utf-8"))
            # Only ref-bearing rows forwarded; zero-ref p12_wild has []
            self.assertEqual(len(payload["t1"]["p11_aligned"]), 1)
            self.assertEqual(payload["t1"]["p12_wild"], [])
            out_p.write_text(json.dumps({"t1": {"p11_aligned": [0.84], "p12_wild": []}}), encoding="utf-8")
            return mock.MagicMock(returncode=0)

        with mock.patch("subprocess.run", side_effect=_fake_subproc_run):
            res = ev._score_comet_all_tags(suites, all_hyps, ["t1"], comet_python="/fake/comet_venv/bin/python")
        self.assertEqual(res, {"t1": {"p11_aligned": [0.84], "p12_wild": []}})

    def test_jni_batch_eval_mtime_incremental_rebuild_and_bos_utf8_parity(self) -> None:
        import os
        from unittest import mock
        import p18_surgical_eval as ev

        # 1) Verify exact UTF-8 BOS + User token parity across llama_jni.cpp, main.cpp, and p18_common.py
        expected_bos_user = "\u003c\uff5chy_begin\u2581of\u2581sentence\uff5c\u003e\u003c\uff5chy_User\uff5c\u003e"
        expected_assistant = "\u003c\uff5chy_Assistant\uff5c\u003e"
        repo_root = Path(__file__).resolve().parent.parent
        jni_src = (repo_root / "core-mt" / "src" / "main" / "cpp" / "llama_jni.cpp").read_text(encoding="utf-8")
        batch_src = (repo_root / "tools" / "p18_jni_batch_eval" / "main.cpp").read_text(encoding="utf-8")
        common_src = (repo_root / "scripts" / "p18_common.py").read_text(encoding="utf-8")

        self.assertIn(expected_bos_user, common_src)
        self.assertIn(f'std::string("{expected_bos_user}") + prefix;', jni_src)
        self.assertIn(f'std::string("{expected_bos_user}") + prompt + std::string("{expected_assistant}");', jni_src)
        self.assertIn(f'std::string("{expected_bos_user}") + prompt + std::string("{expected_assistant}");', batch_src)
        self.assertEqual(jni_src.count("const bool add_special = (s->chat_template_kind == ChatTemplateKind::LLAMA_DEFAULT);"), 2)
        self.assertIn("/*add_special=*/false, /*parse_special=*/true", batch_src)
        # Ensure wrap_user_suffix was NOT modified to include BOS
        suffix_fn_start = jni_src.index("static std::string wrap_user_suffix(")
        suffix_fn_end = jni_src.index("static std::string wrap_full_user_prompt(")
        self.assertNotIn("hy_begin", jni_src[suffix_fn_start:suffix_fn_end])

        # 2) Verify _build_jni_batch_eval_bin mtime-triggered incremental rebuild vs configure
        with tempfile.TemporaryDirectory() as td:
            repo_dir = Path(td) / "repo"
            src_dir = repo_dir / "tools" / "p18_jni_batch_eval"
            src_dir.mkdir(parents=True)
            work_dir = Path(td) / "work"
            work_dir.mkdir()
            main_cpp = src_dir / "main.cpp"
            cmake_lists = src_dir / "CMakeLists.txt"
            main_cpp.write_text("// v1\n", encoding="utf-8")
            cmake_lists.write_text("cmake_minimum_required(VERSION 3.16)\n", encoding="utf-8")
            os.utime(main_cpp, (1000.0, 1000.0))
            os.utime(cmake_lists, (1000.0, 1000.0))

            bld_dir = work_dir / "p18_jni_batch_eval_build"
            exe = bld_dir / "p18_jni_batch_eval"
            cache = bld_dir / "CMakeCache.txt"
            calls: List[List[str]] = []

            def _fake_cmake(cmd: List[str], check: bool = True) -> Any:
                calls.append(list(cmd))
                bld_dir.mkdir(parents=True, exist_ok=True)
                if "-S" in cmd:
                    cache.write_text("# cache\n", encoding="utf-8")
                    os.utime(cache, (2000.0, 2000.0))
                if "--build" in cmd:
                    exe.write_text("bin", encoding="utf-8")
                    os.utime(exe, (2000.0, 2000.0))
                return mock.MagicMock(returncode=0)

            with mock.patch("subprocess.run", side_effect=_fake_cmake):
                # Fresh build -> configure + build
                out1 = ev._build_jni_batch_eval_bin(str(repo_dir), work_dir)
                self.assertEqual(out1, exe)
                self.assertEqual(len(calls), 2)
                self.assertIn("-S", calls[0])
                self.assertIn("--build", calls[1])

                # Up-to-date exe -> skip completely
                calls.clear()
                ev._build_jni_batch_eval_bin(str(repo_dir), work_dir)
                self.assertEqual(calls, [])

                # Newer main.cpp, unchanged CMakeLists.txt -> incremental build only (no configure)
                os.utime(main_cpp, (3000.0, 3000.0))
                calls.clear()
                ev._build_jni_batch_eval_bin(str(repo_dir), work_dir)
                self.assertEqual(len(calls), 1)
                self.assertIn("--build", calls[0])
                self.assertNotIn("-S", calls[0])

                # Newer CMakeLists.txt than CMakeCache.txt -> reconfigure + build
                os.utime(exe, (3000.0, 3000.0))
                os.utime(cmake_lists, (4000.0, 4000.0))
                calls.clear()
                ev._build_jni_batch_eval_bin(str(repo_dir), work_dir)
                self.assertEqual(len(calls), 2)
                self.assertIn("-S", calls[0])
                self.assertIn("--build", calls[1])

    def test_p19_rule_pass_multiline_otsl_and_number_recall(self) -> None:
        def _val(src: str, hyp: str, tl: str) -> bool:
            return bool(hyp.strip())

        # Legacy p18_rule_pass default remains backward-compatible (ignores multiline early-EOS)
        ml_src = (
            "Økologiske havregryn\n"
            "Nettovægt: 500 g\n"
            "Opbevares tørt og ikke for varmt.\n"
            "Bedst før: 12.10.2027\n"
            "><ecel><nl><fcel>><fcel><fcel><fcel><fcel>"
        )
        early_eos_hyp = "有机燕麦片"
        self.assertTrue(p18.p18_rule_pass(_val, ml_src, early_eos_hyp, "中文"))
        self.assertFalse(p18.p19_rule_pass(_val, ml_src, early_eos_hyp, "中文"))

        # Full translation passes p19_rule_pass even though raw input_src had OTSL tail
        full_hyp = "有机燕麦片\n净重：500克\n请置于阴凉干燥处保存。\n最佳食用日期：2027年10月12日"
        self.assertTrue(p18.p19_rule_pass(_val, ml_src, full_hyp, "中文"))

        # European floor exemption + one-way extra number + DD.MM.YY -> 20YY + merged decimal 36.95
        floor_src = "Klinik på 1. sal. Døgnpleje. Dato: 13.02.26. Pris 36 95"
        floor_hyp = "诊所位于2楼。24小时护理。日期：2026年2月13日。价格36.95"
        self.assertTrue(p18.p19_rule_pass(_val, floor_src, floor_hyp, "中文"))

        # Dropped multi-digit number fails p19_rule_pass
        self.assertFalse(p18.p19_rule_pass(_val, "Nettovægt: 350 g, pris 29,95 kr.", "净重：350克，价格优惠。", "中文"))


if __name__ == "__main__":
    unittest.main()
