#!/usr/bin/env python3
"""Unit tests for P19 M2.2b rebalance + M3 D1/D2/D3/D4 pipeline."""

from __future__ import annotations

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
        c3_src = (SCRIPT_DIR / "p19_m2_c3_ablation_2x2.py").read_text(encoding="utf-8")
        self.assertIn("LlamaCppRepeatPenaltyProcessor", c3_src)

    def test_d3_d4_metricx_dual_prompt_and_tier_promotion(self) -> None:
        ref_p = d34.format_metricx_prompt("Hej verden", "你好世界", "你好，世界")
        self.assertEqual(ref_p, "source: Hej verden candidate: 你好世界 reference: 你好，世界")
        qe_p = d34.format_metricx_prompt("Hej verden", "你好世界", None)
        self.assertEqual(qe_p, "source: Hej verden candidate: 你好世界")
        self.assertNotIn("reference:", qe_p)

        bf16 = {
            "clean_pure": {"metricx_mean": 0.65},
            "p16_wild_real_150": {"metricx_mean": 1.20},
        }
        p8 = {
            "clean_pure": {"metricx_mean": 0.72},
            "p16_wild_real_150": {"metricx_mean": 1.50},
        }
        good_q4 = {
            "clean_pure": {"metricx_mean": 0.70},
            "p16_wild_real_150": {"metricx_mean": 1.35},
            "p19_floor_probe": {"floor_acc": 0.90},
            "p19_glossary_eval_100": {"strict_acc": 0.94, "lenient_acc": 0.97},
        }
        res_ok = d34.evaluate_tier_promotion(
            tier="Q4_K_M", p19_tier_summary=good_q4, p8_tier_summary=p8, p19_bf16_summary=bf16
        )
        self.assertTrue(res_ok["passed"])

        bad_quant = dict(good_q4, clean_pure={"metricx_mean": 0.95})  # quant loss 0.30 > 0.25
        res_bad = d34.evaluate_tier_promotion(
            tier="Q4_K_M", p19_tier_summary=bad_quant, p8_tier_summary=p8, p19_bf16_summary=bf16
        )
        self.assertFalse(res_bad["quant_loss_ok"])
        self.assertFalse(res_bad["passed"])


if __name__ == "__main__":
    unittest.main()
