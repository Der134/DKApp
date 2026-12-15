#!/usr/bin/env python3
"""Unit tests for P19 M2 pipeline helpers (`p19_m2_common.py` & `p19_m2_c3_ablation_2x2.py` static guard)."""

from __future__ import annotations

import json
import re
import sqlite3
import sys
import tarfile
import tempfile
import unittest
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import p17_mt_eval_fixes as mtf  # noqa: E402
import p18_common as p18c  # noqa: E402
import p19_common as p19c  # noqa: E402
import p19_m2_2_patch_mix as pm22  # noqa: E402
import p19_m2_3_danish_survival_and_en_patch as pm23  # noqa: E402
import p19_m2_4_pruned_clean_mix as pm24  # noqa: E402
import p19_m2_c2_distill_and_assemble as c2  # noqa: E402
import p19_m2_common as m2  # noqa: E402
import p19_verify_synced_artifacts as vsync  # noqa: E402


class P19M2PipelineTests(unittest.TestCase):
    def test_split_into_translation_chunks_parity_with_kotlin(self) -> None:
        text = "Linje 1 med tekst\n\nLinje 2 kort\n" + ("A" * 250) + "\nLinje 4 efter"
        chunks = m2.split_into_translation_chunks(text, max_chunk_chars=260)
        self.assertEqual(len(chunks), 3)
        self.assertEqual(chunks[0], "Linje 1 med tekst\nLinje 2 kort")
        self.assertEqual(chunks[1], "A" * 250)
        self.assertEqual(chunks[2], "Linje 4 efter")

    def test_decontamination_index_blocks_exact_5gram_phash_and_barcode(self) -> None:
        idx = m2.DecontaminationIndex(jaccard_max=0.50, phash_max_dist=10)
        idx.add_text("Regionaltoget afgår fra København H mod Roskilde klokken 14.")
        idx.add_phash("0f0f0f0f0f0f0f0f")
        idx.add_barcode("off_5701410403355")

        self.assertIsNotNone(idx.has_text_leak("regionaltoget afgår fra københavn h mod roskilde klokken 14."))
        self.assertIsNotNone(idx.has_text_leak("Regionaltoget afgår fra København H mod Roskilde klokken 15."))
        self.assertIsNone(idx.has_text_leak("Frisk økologisk sødmælk fra danske gårde."))
        self.assertIsNotNone(idx.has_image_leak("0f0f0f0f0f0f0f0e", "wiki_999"))
        self.assertIsNotNone(idx.has_image_leak("ffffffffffffffff", "off_5701410403355"))
        self.assertIsNone(idx.has_image_leak("ffffffffffffffff", "off_9999999999999"))

    def test_compute_dynamic_mix_targets_bounds(self) -> None:
        for n_ocr in (1200, 1800, 2500, 3500):
            t = m2.compute_dynamic_mix_targets(n_ocr)
            tot = t["total"]
            self.assertLessEqual(t["A_lexicon_bilingual"] / tot, 0.40)
            self.assertGreaterEqual(t["C_real_ocr_onpolicy"] / tot, 0.149)
            self.assertLessEqual(t["C_real_ocr_onpolicy"] / tot, 0.205)
            self.assertGreaterEqual(tot, 6000)
            self.assertLessEqual(tot, 16000)

    def test_assign_seed_cell_and_grid_summary(self) -> None:
        c1 = m2.assign_seed_cell(
            module="C_multiline_clean",
            src="Tandlægeklinikken ligger på 1. sal.",
            target_lang="中文",
            channel="clean",
            has_floor=True,
        )
        self.assertEqual(c1, "medical|euro_floor|clean|da2zh")
        summary = m2.build_seed_grid_summary([{"seed_cell": c1}])
        self.assertEqual(summary["unique_4d_cells"], 1)
        self.assertEqual(summary["by_domain"]["medical"], 1)
        self.assertEqual(summary["by_phenomenon"]["euro_floor"], 1)

    def test_token_normalized_weighted_ce_loss(self) -> None:
        try:
            import torch
        except ImportError:
            self.skipTest("torch not installed locally")
        logits = torch.randn(2, 5, 16, requires_grad=True)
        labels = torch.tensor([[-100, -100, 3, 4, 5], [-100, 1, 2, -100, -100]])
        w1 = torch.tensor([1.0, 1.0])
        l1 = m2.token_normalized_weighted_ce_loss(logits, labels, w1)
        w2 = torch.tensor([2.0, 2.0])
        l2 = m2.token_normalized_weighted_ce_loss(logits, labels, w2)
        # Uniform scaling cancels out in token-normalized weighted loss
        self.assertAlmostEqual(float(l1), float(l2), places=5)

    def test_c3_ablation_never_accesses_p16_wild_real_150(self) -> None:
        src = (SCRIPT_DIR / "p19_m2_c3_ablation_2x2.py").read_text(encoding="utf-8")
        # Only allowed in docstring / report key `p16_wild_real_150_accessed`
        for line in src.splitlines():
            if "p16_wild_real_150" in line:
                self.assertTrue(
                    "p16_wild_real_150_accessed" in line or "NEVER" in line,
                    f"Forbidden p16_wild_real_150 reference in C3: {line}",
                )

    def test_repetition_rule_detail_bootstrap_and_lexicon_pools(self) -> None:
        self.assertTrue(m2.has_degenerate_repetition("Hej " + ("abc" * 5)))
        self.assertFalse(m2.has_degenerate_repetition("God morgen i dag."))

        det = p18c.evaluate_p19_rule_detail(m2.val_rules_basic, "Linje 1\nLinje 2\nLinje 3", "第一行", "中文")
        self.assertIn("ok", det)
        self.assertIn("reasons", det)
        self.assertFalse(det["ok"])

        ci = p18c.paired_bootstrap_ci([1.0, 2.0, 3.0], [2.0, 3.0, 4.0], n_resamples=50)
        self.assertIn("mean_delta", ci)

        lex_db = REPO_ROOT / "dkapp_p6_lexicon" / "dk_lexicon_full_p14.db"
        if lex_db.is_file():
            a_pairs, b_pairs, terms = c2._extract_lexicon_pools(lex_db, m2.DecontaminationIndex(), a_unique_count=2100)
            self.assertGreaterEqual(len(a_pairs), 1800)
            self.assertGreaterEqual(len(b_pairs), 500)
            self.assertGreaterEqual(len(terms), 1000)

    def test_glossary_and_floor_scorer_keys(self) -> None:
        gl_res = mtf.score_glossary_track(
            [{"id": "t1", "src": "Hej", "glossary": [["Hej", "你好"]], "must_contain": ["你好"]}],
            ["你好"],
            gate_threshold=0.95,
        )
        self.assertIn("strict_rate", gl_res)
        self.assertIn("lenient_rate", gl_res)
        fl_res = p19c.score_floor_probe(
            [{"id": "f1", "expected_floor_regex": "2楼", "forbidden_floor_regex": "1楼"}],
            ["在2楼"],
        )
        self.assertIn("accuracy", fl_res)
        self.assertEqual(fl_res["accuracy"], 1.0)

    def test_m2_1_senses0_wikt_v2_html_slash_floor_v2_and_penalty(self) -> None:
        # 1. _BAD_WIKT_V2_RE blocks single-year bibliographic, unicode arrow, slash poetry, archaic Norwegian
        for bad in (
            "1992, radio broadcast from Danmarks Radio, quoted after Den Danske Ordbog",
            "sær- + skrivning → særskrivning",
            "Det stod et vaatt Drev / skjønt Solen skinnet",
            'skal ("shall")',
        ):
            self.assertIsNotNone(c2._BAD_WIKT_V2_RE.search(bad), f"Failed to block: {bad}")
        self.assertTrue(c2.is_clean_lexicon_pair("Han spiste et æble.", "他吃了一个苹果。"))

        # 2. HTML residual stripping & 3x Chinese slash repetition
        self.assertEqual(c2.strip_html_residuals("underline>Ingrediensliste</underline>\n<b>Salt</b>"), "Ingrediensliste\nSalt")
        self.assertIsNotNone(c2._REPEAT_ZH_SLASH_RE.search("其中糖/总糖/其中糖/其中糖/其中糖"))
        self.assertIsNone(c2._REPEAT_ZH_SLASH_RE.search("水/盐/糖"))

        # 3. strict senses[0]-only + _EXCLUDED_GENERIC_LEMMAS
        lex_db = REPO_ROOT / "dkapp_p6_lexicon" / "dk_lexicon_full_p14.db"
        if lex_db.is_file():
            _, _, terms = c2._extract_lexicon_pools(lex_db, m2.DecontaminationIndex(), a_unique_count=2100)
            lkp: dict = {}
            for d, z in terms:
                lkp.setdefault(d.lower(), (d, z))
            for g in ("vand", "folk", "tage", "station"):
                self.assertNotIn(g, lkp)
            self.assertEqual(lkp.get("helligdom"), ("helligdom", "神殿"))

        # 4. _generate_floor_variants_v2 diversity & zero overlap with p19_floor_probe.jsonl
        fp_path = REPO_ROOT / "p19_eval_sets" / "p19_floor_probe.jsonl"
        dec = m2.DecontaminationIndex(jaccard_max=0.50, phash_max_dist=10)
        if fp_path.is_file():
            for r in m2.load_jsonl_safe(fp_path):
                dec.add_text(str(r.get("src") or ""))
        fl_v2 = c2._generate_floor_variants_v2(dec, limit=540)
        self.assertGreaterEqual(len(fl_v2), 500)
        joined = "\n".join(x["src"] for x in fl_v2)
        for marker in ("Stuen:", "i st.", "2. sal", "3. sal", "tv.", "th.", "mf.", "Opgang"):
            self.assertIn(marker, joined)

        # 5. LlamaCppRepeatPenaltyProcessor instantiation
        proc = mtf.LlamaCppRepeatPenaltyProcessor(prompt_len=10, last_n=64, penalty=1.05)
        self.assertEqual(proc.last_n, 64)

    def test_m2_2_deterministic_floor_v3_pairs(self) -> None:
        fp_path = REPO_ROOT / "p19_eval_sets" / "p19_floor_probe.jsonl"
        probe_rows = m2.load_jsonl_safe(fp_path) if fp_path.is_file() else []
        dec = m2.DecontaminationIndex(jaccard_max=0.50, phash_max_dist=10)
        for r in probe_rows:
            dec.add_text(str(r.get("src") or ""))
            if r.get("target"):
                dec.add_text(str(r["target"]))

        pairs = pm22.generate_deterministic_floor_v3_pairs(dec, probe_rows, limit=160)
        self.assertGreaterEqual(len(pairs), 150)
        cats = {p["category"] for p in pairs}
        self.assertEqual(len(cats), 10)

        probe_5grams = set()
        for r in probe_rows:
            g, _ = pm22._word_5grams_and_keys(str(r.get("src") or ""))
            probe_5grams.update(g)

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

    def test_c2_blocks_val_asr_zh_clean_src_in_decontam(self) -> None:
        c2_src = (SCRIPT_DIR / "p19_m2_c2_distill_and_assemble.py").read_text(encoding="utf-8")
        self.assertIn("for r in val_ocr_zh + val_ocr_en + val_asr_zh:", c2_src)
        self.assertIn('if r.get("clean_src"):', c2_src)
        self.assertIn('decontam.add_text(r["clean_src"])', c2_src)

    def test_c3_supports_treatment_v3_mode(self) -> None:
        c3_src = (SCRIPT_DIR / "p19_m2_c3_ablation_2x2.py").read_text(encoding="utf-8")
        self.assertIn('"treatment_v3"', c3_src)
        self.assertIn('"p19_2_ablation"', c3_src)
        self.assertIn("p19_2_ablation_2seed_report", c3_src)
        self.assertIn("p19_m2_2_ablation_v3_report", c3_src)
        self.assertIn("treat_v3_s42", c3_src)
        self.assertIn("train_mix_sha256", c3_src)
        # Fix #2: clean_src first in MetricX & COMET
        self.assertIn("it.get(\"clean_src\") or it.get(\"noisy_src\")", c3_src)

    def test_num_clock_probe_and_m2_3_survival_helpers(self) -> None:
        nc_path = REPO_ROOT / "p19_eval_sets" / "p19_num_clock_probe.jsonl"
        self.assertTrue(m2.verify_sha256_sidecar(nc_path))
        rows = m2.load_jsonl_safe(nc_path)
        self.assertEqual(len(rows), 40)
        self.assertEqual(sum(1 for r in rows if r["target_lang"] == "中文"), 30)
        self.assertEqual(sum(1 for r in rows if r["target_lang"] == "英语"), 10)
        for r in rows:
            self.assertIn(r["target_lang"], ("中文", "英语", "丹麦语"))
            self.assertNotIn("翻译为English", r["prompt"])

        res = p19c.score_num_clock_probe(rows, [r["gold_translation"] for r in rows])
        self.assertEqual(res["hits"], 40)
        self.assertEqual(res["accuracy"], 1.0)

        for r in rows:
            self.assertTrue(
                p19c.verify_num_clock_translation(
                    r["src"], r["gold_translation"], r["target_lang"],
                    category=r["category"], expected_regex=r["expected_regex"], forbidden_regex=r["forbidden_regex"],
                )
            )
            self.assertTrue(p18c.p19_rule_pass(m2.val_rules_basic, r["src"], r["gold_translation"], r["target_lang"]))

        # Off-by-one half hour, kvart i / kvart over, 3-digit hundrede og & SEK/NOK rejection
        self.assertFalse(p19c.verify_num_clock_translation("Toget afgår klokken halv otte.", "火车8点半发车。", "中文"))
        self.assertTrue(p19c.verify_num_clock_translation("Toget afgår klokken halv otte.", "火车7点半发车。", "中文"))
        self.assertFalse(p19c.verify_num_clock_translation("Prisen er 100 kr.", "价格是100瑞典克朗。", "中文"))
        self.assertTrue(p19c.verify_num_clock_translation("Vi ses kvart i otte.", "我们7点45分见。", "中文"))
        self.assertFalse(p19c.verify_num_clock_translation("Vi ses kvart i otte.", "我们8点15分见。", "中文"))
        self.assertTrue(p19c.verify_num_clock_translation("Vi ses kvart over ni.", "We meet at quarter past nine.", "英语"))
        self.assertFalse(p19c.verify_num_clock_translation("Vi ses kvart over ni.", "We meet at quarter to nine.", "英语"))
        self.assertTrue(
            p19c.verify_num_clock_translation("Afstanden er to hundrede og otteogtres kilometer.", "距离是268公里。", "中文")
        )
        self.assertFalse(
            p19c.verify_num_clock_translation("Afstanden er to hundrede og otteogtres kilometer.", "距离是286公里。", "中文")
        )

        lex_db = REPO_ROOT / "dkapp_p6_lexicon" / "dk_lexicon_full_p14.db"
        core_db = REPO_ROOT / "dkapp_p6_lexicon" / "dk_proper_nouns_core.db"
        if lex_db.is_file() and core_db.is_file():
            lex_conn = sqlite3.connect(f"file:{lex_db.resolve()}?mode=ro", uri=True)
            try:
                with p19c.open_sqlite_exonym_lookup(core_db) as exo_lookup:
                    for r in rows:
                        if r["target_lang"] == "中文":
                            lm = p19c.load_sqlite_lemma_map(lex_conn, p19c.tokenize_lower(r["src"]))
                            eff = p19c.select_glossary_and_exonyms(
                                r["src"], [], "中文", lemma_map=lm, exonym_lookup_fn=exo_lookup
                            )
                            self.assertEqual(eff, [])
            finally:
                lex_conn.close()

        # M2.3 pure builders & FLORES tar extraction
        dec = m2.DecontaminationIndex(jaccard_max=0.50, phash_max_dist=10)
        a1 = pm23.build_a1_num_clock_sources(dec)
        a2 = pm23.build_a2_menu_retail_sources(dec)
        a3 = pm23.build_a3_zh2da_survival_sources(dec)
        self.assertGreaterEqual(len(a1), 630)
        self.assertGreaterEqual(len(a2), 360)
        self.assertGreaterEqual(len(a3), 400)
        self.assertTrue({x["target_lang"] for x in a1}.issubset({"中文", "英语"}))
        self.assertTrue({x["target_lang"] for x in a2}.issubset({"中文", "英语"}))
        self.assertTrue(all(x.get("hint") for x in a1))

        if lex_db.is_file() and core_db.is_file():
            lex_conn = sqlite3.connect(f"file:{lex_db.resolve()}?mode=ro", uri=True)
            try:
                with p19c.open_sqlite_exonym_lookup(core_db) as exo_lookup:
                    b_hits = 0
                    for x in a2:
                        if x["target_lang"] == "中文":
                            lm = p19c.load_sqlite_lemma_map(lex_conn, p19c.tokenize_lower(x["src"]))
                            eff = p19c.select_glossary_and_exonyms(
                                x["src"], [], "中文", lemma_map=lm, exonym_lookup_fn=exo_lookup
                            )
                            if eff:
                                b_hits += 1
                    self.assertGreaterEqual(b_hits, 200)
            finally:
                lex_conn.close()

        m23_src = (SCRIPT_DIR / "p19_m2_3_danish_survival_and_en_patch.py").read_text(encoding="utf-8")
        self.assertIn("clean_opus_", m23_src)  # only in assertion banning it
        self.assertNotIn('load_dataset("google/fleurs"', m23_src)
        self.assertNotIn("p8_2_baseline_seen_keys.json", m23_src)
        self.assertIn("evict_hf_cache_dir", m23_src)
        self.assertIn("a1_cal_", m23_src)
        self.assertIn("a2_v2_", m23_src)
        self.assertIn("0.15 <= c_ocr_ratio <= 0.20", m23_src)
        self.assertIn("880", m23_src)
        self.assertIn("flores200_dataset.tar.gz", m23_src)

        with tempfile.TemporaryDirectory() as td:
            td_p = Path(td)
            p82_d = td_p / "p82"
            p82_d.mkdir()
            (p82_d / "p8_2_baseline_seen_keys.json").write_text(
                json.dumps({"Eksempel fra gammel træningssæt": True}), encoding="utf-8"
            )
            (p82_d / "p8_2_holdout_160.json").write_text(
                json.dumps([{"src": "Blind holdout sætning til test.", "gold_translation": "盲测保留句子。"}]), encoding="utf-8"
            )
            dec2 = pm23._build_comprehensive_decontam(
                repo_root=td_p, p19_dir=td_p, p18_dir=td_p, p16_dir=td_p, p82_dir=p82_d, p15_dir=td_p
            )
            self.assertIsNone(dec2.has_text_leak("Eksempel fra gammel træningssæt"))
            self.assertIsNotNone(dec2.has_text_leak("Blind holdout sætning til test."))

        with tempfile.TemporaryDirectory() as td:
            tar_p = Path(td) / "flores.tar.gz"
            (Path(td) / "dan_Latn.dev").write_text("Hej med dig.\nGod morgen.\n", encoding="utf-8")
            (Path(td) / "eng_Latn.dev").write_text("Hello there.\nGood morning.\n", encoding="utf-8")
            with tarfile.open(str(tar_p), "w:gz") as tf:
                tf.add(Path(td) / "dan_Latn.dev", arcname="flores200_dataset/dev/dan_Latn.dev")
                tf.add(Path(td) / "eng_Latn.dev", arcname="flores200_dataset/dev/eng_Latn.dev")
            pairs = pm23.extract_flores_da_en_from_tar(tar_p, dec)
            self.assertEqual(len(pairs), 2)
            self.assertEqual(pairs[0], ("Hej med dig.", "Hello there."))

    def test_p19_3_num_clock_boundaries_percent_prenorm_and_symmetric_norm(self) -> None:
        # 1. nc_05 collision & 370 vs 375 & kvart i & halvotte without space
        nc_rows = m2.load_jsonl_safe(REPO_ROOT / "p19_eval_sets" / "p19_num_clock_probe.jsonl")
        nc_by_id = {r["id"]: r for r in nc_rows}
        self.assertIn("Der går tres minutter mellem hver bus om natten.", nc_by_id["nc_02"]["src"])

        nc05 = nc_by_id["nc_05"]
        self.assertFalse(p19c.score_num_clock_probe([nc05], ["我们收到了九十五份报名。"])["hits"])
        self.assertFalse(p19c.score_num_clock_probe([nc05], ["我们收到了95份报名。"])["hits"])
        self.assertTrue(p19c.score_num_clock_probe([nc05], ["我们收到了九十份报名。"])["hits"])
        self.assertFalse(p19c.verify_num_clock_translation("Vi har modtaget halvfems tilmeldinger.", "我们收到了九十五份。", "中文"))
        self.assertFalse(p19c.verify_num_clock_translation("Vi har modtaget halvfems tilmeldinger.", "我们收到了95份。", "中文"))
        self.assertFalse(p19c.verify_num_clock_translation("Det koster tre hundrede og halvfjerds kroner.", "费用为三百七十五克朗。", "中文"))
        self.assertTrue(p19c.verify_num_clock_translation("Det koster tre hundrede og halvfjerds kroner.", "费用为370克朗。", "中文"))

        nc25 = nc_by_id["nc_25"]
        self.assertFalse(p19c.score_num_clock_probe([nc25], ["公交车八点一刻来。"])["hits"])
        self.assertTrue(p19c.score_num_clock_probe([nc25], ["公交车七点三刻来。"])["hits"])

        self.assertTrue(p19c.verify_num_clock_translation("De vågner sjældent før halvotte.", "他们很少在七点半前醒来。", "中文"))
        self.assertFalse(p19c.verify_num_clock_translation("De vågner sjældent før halvotte.", "他们很少在八点半前醒来。", "中文"))

        # 2. Percentage alignment check in p18_common._number_recall_reason
        self.assertIsNotNone(p18c._number_recall_reason("Rabat på 76% i dag.", "今天折扣76点。"))
        self.assertIsNone(p18c._number_recall_reason("Rabat på 76% i dag.", "今天享受76%折扣。"))
        self.assertIsNone(p18c._number_recall_reason("Rabat på 76 procent i dag.", "今天优惠百分之76。"))

        # 3. Symmetric number normalizer self-check
        self.assertTrue(p19c.verify_symmetric_number_normalizer()["ok"])

        # 4. 1:1 Kotlin/Python DanishMtPreNormalizer golden parity fixture
        cases_p = REPO_ROOT / "core-mt" / "src" / "test" / "resources" / "p19_danish_mt_prenorm_cases.json"
        cases = json.loads(cases_p.read_text(encoding="utf-8"))
        self.assertGreaterEqual(len(cases), 20)
        for c in cases:
            self.assertEqual(
                p19c.normalize_danish_for_mt(c["raw"], c["target_lang"]),
                c["expected"],
                f"Parity mismatch on {c['name']}",
            )

    def test_p19_3_m2_4_builders_and_skeleton_caps(self) -> None:
        from collections import Counter

        dec = m2.DecontaminationIndex(jaccard_max=0.50, phash_max_dist=10)
        a1 = pm24.build_m24_a1_num_clock_sources(dec)
        sub_cnts = Counter(x["sub_cat"] for x in a1)
        self.assertGreaterEqual(sub_cnts["kvart_i_zh"], 60)
        self.assertGreaterEqual(sub_cnts["vigesimal_20_99_and_hundreds"], 140)
        self.assertGreaterEqual(sub_cnts["week_num"], 45)
        self.assertGreaterEqual(sub_cnts["half_hour"], 50)
        self.assertGreaterEqual(sub_cnts["currency"], 25)
        self.assertTrue(any("halvotte" in x["src"].lower() for x in a1))

        a2 = pm24.build_m24_a2_menu_retail_sources(dec)
        self.assertGreaterEqual(len(a2["place_cands"]), 60)
        self.assertGreaterEqual(len(a2["general_cands"]), 165)
        joined_place = "\n".join(x["src"] for x in a2["place_cands"])
        self.assertIn("Apoteket i ", joined_place)
        self.assertNotIn("Apoteket på ", joined_place)
        joined_gen = "\n".join(x["src"] for x in a2["general_cands"])
        for dish in ("Stegt flæsk", "Stjerneskud", "Pariserbøf", "Smørrebrød"):
            self.assertIn(dish, joined_gen)

        a3 = pm24.build_m24_a3_zh2da_sources(dec)
        self.assertGreaterEqual(len(a3), 140)
        for s in a3:
            self.assertIsNone(pm24._BAD_ZH_HOUR_RE.search(s), f"Invalid hour in A3: {s}")
        joined_a3 = "\n".join(a3)
        for anchor in ("Aarhus Hovedbanegård", "Den Gamle By", "flaskeautomat", "billetautomat", "til at tage med"):
            self.assertIn(anchor, joined_a3)

        # Verify skeleton cap <= 5 across each builder
        for name, srcs in (
            ("a1", [x["src"] for x in a1]),
            ("a2_place", [x["src"] for x in a2["place_cands"]]),
            ("a2_gen", [x["src"] for x in a2["general_cands"]]),
            ("a3", a3),
        ):
            sk = Counter(pm24.template_skeleton(s) for s in srcs)
            self.assertLessEqual(max(sk.values()), 5, f"Skeleton cap > 5 in {name}: {sk.most_common(3)}")

    def test_p19_3_tail_window_evict_kl_and_sync_verifier(self) -> None:
        import os

        self.assertEqual(m2.compute_accum_window_size(0, 11, 8), 8)
        self.assertEqual(m2.compute_accum_window_size(7, 11, 8), 8)
        self.assertEqual(m2.compute_accum_window_size(8, 11, 8), 3)
        self.assertEqual(m2.compute_accum_window_size(10, 11, 8), 3)

        self.assertTrue(m2.should_apply_kl_anchor({"module": "D1_clean_flores_multidir", "target_lang": "英语", "src": "Hej verden.", "is_multiline": False}))
        self.assertTrue(m2.should_apply_kl_anchor({"module": "D1_clean_flores_multidir", "target_lang": "丹麦语", "src": "你好世界。", "is_multiline": False}))
        self.assertFalse(m2.should_apply_kl_anchor({"module": "D1_clean_flores_multidir", "target_lang": "中文", "src": "Hej verden.", "is_multiline": False}))
        self.assertFalse(m2.should_apply_kl_anchor({"module": "B_glossary_aligned", "target_lang": "英语", "src": "Hej.", "is_multiline": False, "glossary": [["a", "b"]]}))
        self.assertFalse(m2.should_apply_kl_anchor({"module": "D1_clean_flores_multidir", "target_lang": "英语", "src": "Linje 1\nLinje 2", "is_multiline": True}))
        self.assertFalse(m2.should_apply_kl_anchor({"module": "D1_clean_flores_multidir", "target_lang": "英语", "src": "Vi ses halv otte.", "source": "p19_4_survival_num_clock", "is_multiline": False}))

        with tempfile.TemporaryDirectory() as td:
            td_p = Path(td)
            hub_dir = td_p / "custom_hub"
            xet_dir = td_p / "custom_xet"
            model_dir = hub_dir / "models--Qwen--Qwen3.8-27B"
            model_dir.mkdir(parents=True)
            xet_dir.mkdir(parents=True)
            (model_dir / "w.bin").write_bytes(b"123")
            (xet_dir / "x.bin").write_bytes(b"456")
            old_hub = os.environ.get("HF_HUB_CACHE")
            old_xet = os.environ.get("HF_XET_CACHE")
            os.environ["HF_HUB_CACHE"] = str(hub_dir)
            os.environ["HF_XET_CACHE"] = str(xet_dir)
            try:
                removed = m2.evict_hf_cache_dir("Qwen/Qwen3.8-27B")
                self.assertEqual(len(removed), 2)
                self.assertFalse(model_dir.exists())
                self.assertFalse(xet_dir.exists())
            finally:
                if old_hub is None:
                    os.environ.pop("HF_HUB_CACHE", None)
                else:
                    os.environ["HF_HUB_CACHE"] = old_hub
                if old_xet is None:
                    os.environ.pop("HF_XET_CACHE", None)
                else:
                    os.environ["HF_XET_CACHE"] = old_xet

            # Synced artifact verifier: valid UTF-8 passes, Jupytext .md fails
            sync_d = td_p / "sync_ok"
            m2.atomic_write_bytes(sync_d / "rep.md", b"# Report\n\nOK\n", write_sha256=True)
            m2.atomic_write_json(sync_d / "rep.json", {"ok": True}, write_sha256=True)
            res = vsync.verify_synced_directory(sync_d)
            self.assertEqual(res["md_count"], 1)
            self.assertEqual(res["sha_count"], 2)

            bad_d = td_p / "sync_bad"
            m2.atomic_write_bytes(bad_d / "rep.md", b'{"nbformat": 4, "cells": []}', write_sha256=True)
            with self.assertRaises(RuntimeError):
                vsync.verify_synced_directory(bad_d)

        try:
            import torch
            logits = torch.randn(2, 6, 12, requires_grad=True)
            ref = torch.randn(2, 6, 12)
            labels = torch.tensor([[-100, -100, 1, 2, 3, 4], [-100, 2, 3, 4, -100, -100]])
            w = torch.tensor([1.0, 1.0])
            tot, ce_v, kl_v = m2.token_normalized_ce_plus_kl_loss(
                logits, labels, w, ref_logits_sub=ref[:1], kl_row_indices=[0], kl_beta=0.4
            )
            self.assertGreater(kl_v, 0.0)
            self.assertGreater(float(tot), ce_v)
            tot.backward()
            self.assertIsNotNone(logits.grad)
        except ImportError:
            pass


if __name__ == "__main__":
    unittest.main()
