#!/usr/bin/env python3
"""Unit tests for P19 M2.2b rebalance + M3 D1/D2/D3/D4 pipeline."""

from __future__ import annotations

import inspect
import re
import sqlite3
import sys
import unittest
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import p18_common as p18c  # noqa: E402
import p19_common as p19c  # noqa: E402
import p19_m2_2_patch_mix as pm22  # noqa: E402
import p19_m2_2b_rebalance_mix as pm22b  # noqa: E402
import p19_m2_common as m2  # noqa: E402
import p19_m3_d1_d2_train_select as d12  # noqa: E402
import p19_m3_d3_d4_export_blind as d34  # noqa: E402


class P19M3PipelineTests(unittest.TestCase):
    def test_floor_v3b_pairs_and_st_regex(self) -> None:
        # Verify st./stuen regex matches st. and stuen, NOT unrelated words like "støtte"
        self.assertIsNotNone(pm22b.ST_STUEN_RE.search("Bageriet ligger i st. th."))
        self.assertIsNotNone(pm22b.ST_STUEN_RE.search("Receptionen i stuen."))
        self.assertIsNone(pm22b.ST_STUEN_RE.search("Vi yder støtte til familier."))

        fp_path = REPO_ROOT / "p19_eval_sets" / "p19_floor_probe.jsonl"
        probe_rows = m2.load_jsonl_safe(fp_path) if fp_path.is_file() else []
        dec = m2.DecontaminationIndex(jaccard_max=0.50, phash_max_dist=10)
        for r in probe_rows:
            dec.add_text(str(r.get("src") or ""))
            if r.get("target"):
                dec.add_text(str(r["target"]))

        pairs = pm22b.generate_deterministic_floor_v3b_pairs(dec, probe_rows)
        self.assertGreaterEqual(len(pairs), 130)

        probe_5grams = set()
        for r in probe_rows:
            g, _ = pm22._word_5grams_and_keys(str(r.get("src") or ""))
            probe_5grams.update(g)

        single_1 = sum(1 for p in pairs if p["category"] == "1_sal_v3b" and "\n" not in p["src"])
        single_3 = sum(1 for p in pairs if p["category"] == "3_sal_v3b" and "\n" not in p["src"])
        self.assertGreaterEqual(single_1, 58)
        self.assertGreaterEqual(single_3, 38)

        for p in pairs:
            self.assertTrue(p18c.p19_rule_pass(m2.val_rules_basic, p["src"], p["target"], "中文"))
            self.assertIsNotNone(re.search(p["exp_re"], p["target"], re.DOTALL))
            self.assertIsNone(re.search(p["forb_re"], p["target"], re.DOTALL))
            self.assertIsNone(dec.has_text_leak(p["src"]))
            self.assertIsNone(dec.has_text_leak(p["target"]))
            g, _ = pm22._word_5grams_and_keys(p["src"])
            self.assertFalse(g & probe_5grams, f"5-gram overlap for {p['src']}")

        lex_db = REPO_ROOT / "dkapp_p6_lexicon" / "dk_lexicon_full_p14.db"
        core_db = REPO_ROOT / "dkapp_p6_lexicon" / "dk_proper_nouns_core.db"
        if lex_db.is_file() and core_db.is_file():
            lex_conn = sqlite3.connect(f"file:{lex_db.resolve()}?mode=ro", uri=True)
            try:
                with p19c.open_sqlite_exonym_lookup(core_db) as exo_lookup:
                    for p in pairs:
                        lm = p19c.load_sqlite_lemma_map(lex_conn, p19c.tokenize_lower(p["src"]))
                        eff = p19c.select_glossary_and_exonyms(
                            p["src"], [], "中文", lemma_map=lm, exonym_lookup_fn=exo_lookup
                        )
                        self.assertEqual(eff, [], f"Unexpected glossary/exonym {eff} on {p['src']}")
            finally:
                lex_conn.close()

    def test_explicit_profanity_regex_precision(self) -> None:
        for bad in (
            "Han er en pikslikker.",
            "Det var fucking koldt.",
            "Hvad fuck laver du?",
            "mindreårig luder",
            "未成年妓女",
            "他妈的太贵了",
            "strittende pik",
        ):
            self.assertIsNotNone(pm22b._EXPLICIT_PROFANITY_RE.search(bad), f"Failed to catch: {bad}")

        for ok in (
            "Toget nåede til slut.",
            "I slutningen af ugen.",
            "Er du bøsse?",
            "Butikken lukker til slut.",
            "Han købte en ny bil i går.",
        ):
            self.assertIsNone(pm22b._EXPLICIT_PROFANITY_RE.search(ok), f"False positive on: {ok}")

    def test_d1_d2_static_blind_isolation_and_pregate(self) -> None:
        src = (SCRIPT_DIR / "p19_m3_d1_d2_train_select.py").read_text(encoding="utf-8")
        self.assertNotIn("p16_wild_real_150", src)
        self.assertIn("EXIT_PREGATE_FAILED = 42", src)
        self.assertIn("use_llamacpp_penalty=True", src)
        self.assertIn("dropout=0.10", src)
        self.assertIn("evaluate_q8_in_the_loop_gate", src)
        c3_src = (SCRIPT_DIR / "p19_m2_c3_ablation_2x2.py").read_text(encoding="utf-8")
        self.assertIn("LlamaCppRepeatPenaltyProcessor", c3_src)
        self.assertIn("dropout: float = 0.05", c3_src)
        self.assertIn("dropout=dropout", c3_src)

        # Fix #1 (CD-3): clean_pure_by_dir supports 中文/Chinese (59) & 英语/English (50)
        cp_items = [{"target_lang": "中文"}] * 30 + [{"target_lang": "Chinese"}] * 29 + [{"target_lang": "英语"}] * 25 + [{"target_lang": "English"}] * 25
        bd = d12.compute_clean_pure_by_dir(cp_items, [0.7] * 59 + [0.4] * 50)
        self.assertEqual(bd["da2zh_n"], 59)
        self.assertEqual(bd["da2en_n"], 50)
        self.assertAlmostEqual(bd["da2en_mx"], 0.4, places=4)

        # Test 7-gate D2-v3 pregate logic & Q8_0-in-the-loop gate
        def _mk_cand(fl: float, gl_s: float, gl_l: float, eos: int, zh2da: float, cp: float, ml: float, dev17: float, nc: float):
            return {
                "p19_floor_probe": {"floor_acc": fl},
                "p19_glossary_eval_100": {"strict_acc": gl_s, "lenient_acc": gl_l},
                "p19_internal_val_multiline": {"multiline_early_eos_count": eos, "metricx_mean": ml},
                "p19_eval_zh2da_flores": {"metricx_mean": zh2da},
                "clean_pure": {"metricx_mean": cp},
                "p16_wild_dev_17": {"metricx_mean": dev17},
                "p19_num_clock_probe": {"num_clock_acc": nc},
            }

        summary = {
            "ep1p5_a128": _mk_cand(0.85, 0.94, 0.97, 0, 3.30, 0.68, 1.00, 1.10, 0.95),  # fails floor < 0.90
            "ep1p5_a96": _mk_cand(0.95, 0.94, 0.97, 0, 3.30, 0.69, 1.02, 1.10, 0.95),   # passes
            "ep1p5_a80": _mk_cand(0.90, 0.94, 0.97, 0, 3.30, 0.70, 1.05, 1.10, 0.925),  # passes (>= 0.925)
            "ep2p0_a128": _mk_cand(0.95, 0.94, 0.97, 0, 3.30, 0.68, 0.99, 1.10, 0.90),  # fails nc < 0.925
            "ep2p0_a96": _mk_cand(0.95, 0.94, 0.97, 0, 3.30, 0.68, 0.99, 1.10, 0.95),   # fails g5 da2en > 0.53
            "ep2p0_a80": _mk_cand(0.95, 0.94, 0.97, 0, 3.30, 0.68, 1.08, 1.10, 0.95),   # passes even with asr=80 (g7 removed from D2!)
        }
        dir_map = {
            "ep1p5_a128": {"da2en_mx": 0.49},
            "ep1p5_a96": {"da2en_mx": 0.50},
            "ep1p5_a80": {"da2en_mx": 0.51},
            "ep2p0_a128": {"da2en_mx": 0.49},
            "ep2p0_a96": {"da2en_mx": 0.56},
            "ep2p0_a80": {"da2en_mx": 0.49},
        }
        ho_map = {k: {"asr_spoken": {"term_or_num_hit_pct": 90.0 if k != "ep2p0_a80" else 80.0}} for k in summary}
        res = d12.evaluate_d2_v3_pregate(summary_by_cand=summary, clean_pure_by_dir=dir_map, holdout_by_cand=ho_map)
        self.assertTrue(res["pre_gate_passed"])
        self.assertTrue(res["pre_gate_details"]["ep2p0_a80"]["passed"])
        self.assertFalse(res["pre_gate_details"]["ep2p0_a128"]["g6_num_clock_ge_0925"])
        self.assertEqual(res["top2_bf16_tags"], ["ep1p5_a96", "ep1p5_a80"])

        q8_ok = d12.evaluate_q8_in_the_loop_gate(q8_clean_pure_mx=0.71, bf16_clean_pure_mx=0.69, q8_floor_acc=0.95, q8_num_clock_acc=0.925)
        self.assertTrue(q8_ok["passed"])
        q8_bad_nc = d12.evaluate_q8_in_the_loop_gate(q8_clean_pure_mx=0.71, bf16_clean_pure_mx=0.69, q8_floor_acc=0.95, q8_num_clock_acc=0.90)
        self.assertFalse(q8_bad_nc["passed"])
        q8_bad = d12.evaluate_q8_in_the_loop_gate(q8_clean_pure_mx=0.74, bf16_clean_pure_mx=0.69, q8_floor_acc=0.95, q8_num_clock_acc=0.95)
        self.assertFalse(q8_bad["passed"])  # delta 0.05 > 0.04
        self.assertIn("force_bs1=True", src)

        # Verify _parse_gguf_eval_outputs id & length checks and q8loop cleanup
        suites_mock = {"clean_pure": [{"prompt": "p0"}], "p19_floor_probe": [{"prompt": "p1"}]}
        idx_map = [("clean_pure", 0, "clean_pure__0"), ("p19_floor_probe", 0, "p19_floor_probe__0")]
        parsed = d12._parse_gguf_eval_outputs(
            [{"id": "clean_pure__0", "pred": "ok0"}, {"id": "p19_floor_probe__0", "pred": "ok1"}],
            idx_map,
            suites_mock,
        )
        self.assertEqual(parsed, {"clean_pure": ["ok0"], "p19_floor_probe": ["ok1"]})
        with self.assertRaises(AssertionError):
            d12._parse_gguf_eval_outputs(
                [{"id": "wrong_id", "pred": "ok0"}, {"id": "p19_floor_probe__0", "pred": "ok1"}],
                idx_map,
                suites_mock,
            )
        self.assertIn("shutil.rmtree(tmp_hf, ignore_errors=True)", src)

    def test_d3_d4_metricx_dual_prompt_and_tier_promotion(self) -> None:
        ref_p = d34.format_metricx_prompt("Hej verden", "你好世界", "你好，世界")
        self.assertEqual(ref_p, "source: Hej verden candidate: 你好世界 reference: 你好，世界")
        qe_p = d34.format_metricx_prompt("Hej verden", "你好世界", None)
        self.assertEqual(qe_p, "source: Hej verden candidate: 你好世界")
        self.assertNotIn("reference:", qe_p)

        # Static checks for all 5 bug fixes + winner_alpha_eff
        d34_src = (SCRIPT_DIR / "p19_m3_d3_d4_export_blind.py").read_text(encoding="utf-8")
        self.assertIn("<｜hy_place▁holder▁no▁2｜>", d34_src)
        self.assertNotIn("<｜hy_End｜>", d34_src)
        self.assertIn("LD_LIBRARY_PATH", d34_src)
        self.assertIn("p19_imatrix_calib_manifest.json", d34_src)
        self.assertIn("a100_p15_eval_p12_wild.jsonl", d34_src)
        self.assertIn("P8_ONLINE_BASELINE_MANIFEST", d34_src)
        self.assertIn("P82_SCRIPT_SHA256", d34_src)
        self.assertIn("winner_alpha_eff", d34_src)
        self.assertIn("alpha_eff", inspect.signature(d34._merge_lora_cpu_fp32).parameters)
        self.assertEqual(inspect.signature(d34._merge_lora_cpu_fp32).parameters["merge_dtype"].default, "float16")
        self.assertIn("60000.0", d34_src)
        self.assertIn("assert len(out_rows) == len(index_map)", d34_src)
        self.assertIn("post_unseal_confirmation", d34_src)

        # Holdout-160 glossary-only + NOLEAK_BLIND.chrf_pp + |ΔchrF++| <= 0.30 + list seen_keys test
        class _DummyP82:
            @staticmethod
            def score_p8_holdout_160(items, preds, label, p8_seen_keys=None):
                assert label.startswith("p19_Q8_0")
                assert isinstance(p8_seen_keys, set)
                return {
                    "ALL_160": {"zero_chatter_pct": 100.0},
                    "NOLEAK_BLIND": {"chrf_pp": 77.77},
                    "asr_spoken": {"term_or_num_hit_pct": 75.0},
                }

        ho_items = [
            {"id": "g1", "track": "glossary", "src": "Hej", "glossary": [["Hej", "你好"]], "must_contain": ["你好"], "gold_translation": "你好"},
            {"id": "a1", "track": "asr_spoken", "src": "Det koster halvfems kroner.", "must_contain": ["90"], "gold_translation": "要90克朗。"},
            {"id": "n1", "track": "noleak", "src": "God dag", "gold_translation": "你好世界", "seen_in_p8": False},
            {"id": "n2", "track": "noleak", "src": "Tak", "gold_translation": "谢谢", "seen_in_p8": False},
        ]
        ho_res = d34.score_holdout_160_suite(
            holdout_items=ho_items,
            tier_hyps=["你好", "要九十克朗。", "你好世界", "谢谢"],
            bf16_hyps=["你好", "要九十克朗。", "你好世界", "谢谢"],
            p8_hyps=["你好", "要九十克朗。", "你好", "谢"],
            seen_keys=["Seen phrase"],
            p82_mod=_DummyP82(),
            label="p19_Q8_0",
            chrf_fn=lambda hs, rs: sum(100.0 if h == r else 50.0 for h, r in zip(hs, rs)) / float(len(rs)),
            e2e_hyps=["你好", "要90克朗。", "你好世界", "谢谢"],
        )
        self.assertEqual(ho_res["glossary_n"], 1)
        self.assertEqual(ho_res["noleak_blind_n"], 3)
        self.assertEqual(ho_res["p82_mod_noleak_chrf"], 77.77)
        self.assertEqual(ho_res["zero_chatter_rate"], 1.0)
        self.assertEqual(ho_res["asr_spoken_norm_pct"], 100.0)
        self.assertEqual(ho_res["e2e"]["asr_spoken_norm_pct"], 100.0)
        self.assertTrue(ho_res["q8_vs_bf16_noleak_chrf_ok"])
        self.assertGreater(ho_res["noleak_chrf_ci_vs_p8"]["ci95_lo"], -0.50)

        # Full 4-tier Paired Bootstrap + non-blocking p16_wild_real_150 + decoupled holdout_160_ok
        bf16 = {
            "clean_pure": {"metricx_mean": 0.65, "comet_mean": 0.90},
            "p11_aligned": {"metricx_mean": 0.90, "comet_mean": 0.88},
            "p16_wild_real_150": {"metricx_mean": 1.20},
            "p16_wild_real_150_otsl_clean": {"p19_rule_pass_rate": 0.98},
            "p19_glossary_eval_100": {"strict_acc": 0.95, "lenient_acc": 0.98, "strict_hits": 95},
            "p19_floor_probe": {"floor_acc": 0.90},
            "p19_num_clock_probe": {"num_clock_acc": 0.95},
            "p19_eval_zh2da_flores": {"metricx_mean": 3.20, "comet_mean": 0.85},
        }
        p8 = {
            "clean_pure": {"metricx_mean": 0.72, "comet_mean": 0.89},
            "p11_aligned": {"metricx_mean": 0.95, "comet_mean": 0.87},
            "p16_wild_real_150": {"metricx_mean": 1.50},
            "p19_eval_zh2da_flores": {"metricx_mean": 3.30, "comet_mean": 0.84},
        }
        boot = {
            "clean_pure": {"mean_delta": -0.05, "ci95_hi": 0.02},
            "p11_aligned": {"mean_delta": -0.04, "ci95_hi": 0.03},
            "p16_wild_real_150": {"mean_delta": +0.10, "ci95_hi": +0.25},  # raw real_150 fails legacy gate, MUST NOT block!
            "p16_wild_real_150_otsl_clean": {"mean_delta": -0.15, "ci95_hi": -0.02},
            "p19_eval_zh2da_flores": {"mean_delta": -0.05, "ci95_hi": 0.05},
        }
        boot_cm = {
            "p16_wild_real_150_otsl_clean": {"mean_delta": 0.004, "ci95_lo": -0.002},
        }
        good_q4 = {
            "clean_pure": {"metricx_mean": 0.72, "comet_mean": 0.895},
            "p11_aligned": {"metricx_mean": 0.96, "comet_mean": 0.875},
            "p16_wild_real_150": {"metricx_mean": 1.35, "multiline_early_eos_count": 0},
            "p16_wild_real_150_otsl_clean": {"p19_rule_pass_rate": 0.97, "multiline_early_eos_count": 0},
            "p19_floor_probe": {"floor_acc": 0.90},
            "p19_num_clock_probe": {"num_clock_acc": 0.95},
            "p19_glossary_eval_100": {"strict_acc": 0.94, "lenient_acc": 0.97, "strict_hits": 94},
            "p19_eval_zh2da_flores": {"metricx_mean": 3.25, "comet_mean": 0.848},
        }
        # Even if chrF++ vs P8 is -2.0, decoupled holdout_160_ok passes via zero_chatter + glossary + norm asr >= 85%
        ho_decoupled = dict(ho_res, noleak_chrf_ci_vs_p8={"mean_delta": -1.2, "ci95_lo": -2.0, "ci95_hi": -0.4})
        res_ok = d34.evaluate_tier_promotion(
            tier="Q4_K_M",
            p19_tier_summary=good_q4,
            p8_tier_summary=p8,
            p19_bf16_summary=bf16,
            bootstrap_vs_p8=boot,
            holdout_res=ho_decoupled,
            bootstrap_comet_vs_p8=boot_cm,
        )
        self.assertTrue(res_ok["passed"])
        self.assertTrue(res_ok["gates"]["real_confirm_ok"])
        self.assertFalse(res_ok["gates"]["p16_wild_real_150_legacy_info_ok"])
        self.assertTrue(res_ok["confirmation_columns"]["non_blocking"])
        self.assertTrue(res_ok["gates"]["holdout_160_ok"])
        self.assertIsNone(res_ok["gates"]["q8_vs_bf16_noleak_chrf_ok"])
        self.assertTrue(res_ok["gates"]["zh2da_quant_loss_ok"])
        self.assertTrue(res_ok["gates"]["num_clock_probe_ok"])

        # Q4_K_M fails if num_clock_acc < 0.925
        bad_nc_q4 = dict(good_q4, p19_num_clock_probe={"num_clock_acc": 0.90})
        self.assertFalse(
            d34.evaluate_tier_promotion(
                tier="Q4_K_M",
                p19_tier_summary=bad_nc_q4,
                p8_tier_summary=p8,
                p19_bf16_summary=bf16,
                bootstrap_vs_p8=boot,
                holdout_res=ho_decoupled,
            )["passed"]
        )

        # Q8_0 fails if quant loss > 0.05 on clean_pure
        bad_q8 = dict(good_q4, clean_pure={"metricx_mean": 0.73, "comet_mean": 0.895})  # 0.73 - 0.65 = 0.08 > 0.05
        res_q8_bad = d34.evaluate_tier_promotion(
            tier="Q8_0",
            p19_tier_summary=bad_q8,
            p8_tier_summary=p8,
            p19_bf16_summary=bf16,
            bootstrap_vs_p8=boot,
            holdout_res=ho_res,
        )
        self.assertFalse(res_q8_bad["gates"]["quant_loss_ok"])
        self.assertFalse(res_q8_bad["passed"])

        # IQ4_NL includes delta vs p8_Q4_K_M
        res_nl = d34.evaluate_tier_promotion(
            tier="IQ4_NL",
            p19_tier_summary=good_q4,
            p8_tier_summary=p8,
            p19_bf16_summary=bf16,
            bootstrap_vs_p8=boot,
            holdout_res=ho_res,
            p8_q4km_summary=p8,
        )
        self.assertTrue(res_nl["passed"])
        self.assertIn("iq4_nl_vs_p8_q4km_clean_pure_mx_delta", res_nl)

    def test_verify_gguf_bos_eog_1d_numpy_scalar(self) -> None:
        import types
        import numpy as np

        class _FakeField:
            def __init__(self, val: int) -> None:
                self.data = [0]
                self.parts = [np.array([val], dtype=np.uint32)]

        class _FakeReader:
            def __init__(self, path: str, mode: str) -> None:
                self.fields = {
                    "tokenizer.ggml.bos_token_id": _FakeField(120000),
                    "tokenizer.ggml.eos_token_id": _FakeField(120020),
                }

        fake_gguf = types.SimpleNamespace(GGUFReader=_FakeReader)
        orig_gguf = sys.modules.get("gguf")
        sys.modules["gguf"] = fake_gguf  # type: ignore[assignment]
        try:
            d34._verify_gguf_bos_eog(Path("dummy.gguf"), REPO_ROOT / "third_party" / "llama.cpp")
        finally:
            if orig_gguf is None:
                sys.modules.pop("gguf", None)
            else:
                sys.modules["gguf"] = orig_gguf

    def test_ensure_hy_mt3_eog_120020_in_hf_configs(self) -> None:
        import json
        import tempfile

        with tempfile.TemporaryDirectory() as td:
            hf_dir = Path(td)
            (hf_dir / "config.json").write_text(
                json.dumps({"bos_token_id": 120000, "eos_token_id": 120020, "eod_token_id": 3}),
                encoding="utf-8",
            )
            (hf_dir / "generation_config.json").write_text(
                json.dumps({"bos_token_id": 120000, "eos_token_id": 3, "eod_token_id": 3}),
                encoding="utf-8",
            )
            d34._ensure_hy_mt3_eog_120020_in_hf_configs(hf_dir)
            cfg = json.loads((hf_dir / "config.json").read_text(encoding="utf-8"))
            gcfg = json.loads((hf_dir / "generation_config.json").read_text(encoding="utf-8"))
            self.assertEqual(cfg["bos_token_id"], 120000)
            self.assertEqual(cfg["eos_token_id"], 120020)
            self.assertEqual(cfg["eod_token_id"], 120020)
            self.assertEqual(gcfg["bos_token_id"], 120000)
            self.assertEqual(gcfg["eos_token_id"], 120020)
            self.assertEqual(gcfg["eod_token_id"], 120020)

    def test_build_stratified_imatrix_calib_5_buckets_shuffled(self) -> None:
        import json
        import tempfile

        fake_rows = []
        for i in range(40):
            fake_rows.append({"module": "C_real_ocr_onpolicy", "is_multiline": True, "target_lang": "中文", "src": f"Linje {i}\nB", "target": f"行{i}\nB", "prompt": f"p_ml_{i}", "seed_cell": "a|b|ocr|da2zh"})
            fake_rows.append({"module": "B_glossary_aligned", "is_multiline": False, "target_lang": "中文", "src": f"Ord {i}", "target": f"词{i}", "prompt": f"p_gl_{i}", "seed_cell": "a|b|clean|da2zh"})
            fake_rows.append({"module": "A_lexicon_bilingual", "is_multiline": False, "target_lang": "中文", "src": f"Dag {i}", "target": f"天{i}", "prompt": f"p_zh_{i}", "seed_cell": "a|b|clean|da2zh"})
            fake_rows.append({"module": "D1_clean_flores_multidir", "is_multiline": False, "target_lang": "English", "src": f"Eng {i}", "target": f"Eng {i}", "prompt": f"p_en_{i}", "seed_cell": "a|b|clean|da2en"})
            fake_rows.append({"module": "D2_real_asr_onpolicy", "is_multiline": False, "target_lang": "丹麦语", "src": f"中文{i}", "target": f"Dansk {i}", "prompt": f"p_as_{i}", "seed_cell": "a|b|asr|zh2da"})

        dec = m2.DecontaminationIndex()
        with tempfile.TemporaryDirectory() as td:
            out_txt = Path(td) / "calib.txt"
            man_p = Path(td) / "manifest.json"
            d34._build_stratified_imatrix_calib(
                train_rows=fake_rows, decontam=dec, out_path=out_txt, manifest_path=man_p, target_bytes=4000
            )
            man = json.loads(man_p.read_text(encoding="utf-8"))
            self.assertTrue(man["shuffled"])
            self.assertEqual(man["llama_imatrix_chunks"], 160)
            self.assertTrue(man["first_80_chunks_all_5_buckets_present"])
            self.assertEqual(len(man["first_80_chunks_bucket_shares"]), 5)

            # Verify bucket priority: multiline B_glossary_aligned -> glossary_floor; survival DA->EN -> clean_da2en
            prio_rows = [
                {"module": "B_glossary_aligned", "is_multiline": True, "target_lang": "中文", "src": "A\nB", "target": "甲\n乙", "prompt": "p1", "seed_cell": "a|b|clean|da2zh"},
                {"module": "D1_clean_flores_multidir", "is_multiline": False, "target_lang": "英语", "src": "Survival DA", "target": "Survival EN", "prompt": "p2", "source": "p19_4_survival_num_clock", "seed_cell": "a|b|clean|da2en"},
                {"module": "C_real_ocr_onpolicy", "is_multiline": True, "target_lang": "中文", "src": "OCR\nLine", "target": "识别\n行", "prompt": "p3", "seed_cell": "a|b|ocr|da2zh"},
                {"module": "A_lexicon_bilingual", "is_multiline": False, "target_lang": "中文", "src": "Ord", "target": "词", "prompt": "p4", "seed_cell": "a|b|clean|da2zh"},
                {"module": "D2_real_asr_onpolicy", "is_multiline": False, "target_lang": "丹麦语", "src": "你好", "target": "Hej", "prompt": "p5", "seed_cell": "a|b|asr|zh2da"},
            ] * 30
            out_p2 = Path(td) / "calib2.txt"
            man_p2 = Path(td) / "manifest2.json"
            d34._build_stratified_imatrix_calib(
                train_rows=prio_rows, decontam=dec, out_path=out_p2, manifest_path=man_p2, target_bytes=4000
            )
            man2 = json.loads(man_p2.read_text(encoding="utf-8"))
            self.assertGreater(man2["bucket_bytes"]["glossary_floor"], 0)
            self.assertGreater(man2["bucket_bytes"]["clean_da2en"], 0)


if __name__ == "__main__":
    unittest.main()
