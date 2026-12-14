#!/usr/bin/env python3
"""Unit tests for P19 Task B3 eval sets (`p19_glossary_eval_100.json`, `p19_floor_probe.jsonl`) and `p19_common.py`."""

from __future__ import annotations

import json
import sys
import unittest
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import p17_mt_eval_fixes as mtf  # noqa: E402
import p18_common as p18c  # noqa: E402
import p19_build_eval_sets as b3  # noqa: E402
import p19_common as p19c  # noqa: E402


class P19EvalSetsAndCommonTests(unittest.TestCase):
    def test_glossary_eval_100_and_floor_probe_20_invariants(self) -> None:
        gl_path = REPO_ROOT / "p19_eval_sets" / "p19_glossary_eval_100.json"
        fl_path = REPO_ROOT / "p19_eval_sets" / "p19_floor_probe.jsonl"
        if not gl_path.is_file() or not fl_path.is_file():
            self.skipTest("P19 eval sets not generated yet")

        gl_items = json.loads(gl_path.read_text(encoding="utf-8"))
        self.assertEqual(len(gl_items), 100)
        buckets = {}
        for it in gl_items:
            b = it["bucket"]
            buckets[b] = buckets.get(b, 0) + 1
            if b == "multi_term":
                b3._assert_multi_term_non_overlapping(it["id"], it["src"], it["glossary"])
        self.assertEqual(buckets, {"inflection": 25, "compound": 25, "multi_term": 25, "exonym_and_civic": 25})

        gold_res = mtf.score_glossary_track(gl_items, [it["target"] for it in gl_items], gate_threshold=0.95)
        self.assertEqual(gold_res["strict_hits"], 100)
        self.assertEqual(gold_res["lenient_hits"], 100)

        stripped = []
        for it in gl_items:
            t = it["target"]
            for mc in it["must_contain"]:
                t = t.replace(mc, "")
            stripped.append(t)
        neg_res = mtf.score_glossary_track(gl_items, stripped, gate_threshold=0.95)
        self.assertEqual(neg_res["strict_hits"], 0)
        self.assertEqual(neg_res["lenient_hits"], 0)

        floor_items = [json.loads(l) for l in fl_path.read_text(encoding="utf-8").splitlines() if l.strip()]
        self.assertEqual(len(floor_items), 20)
        for it in floor_items:
            self.assertEqual(it["glossary"], [])
        fl_gold = p19c.score_floor_probe(floor_items, [it["target"] for it in floor_items])
        self.assertEqual(fl_gold["hits"], 20)

        # Literal-wrong floor probe (e.g. translating 1. sal as 1楼) must fail
        fl_bad = p19c.score_floor_probe(floor_items[:1], ["牙科诊所位于1楼左侧。"])
        self.assertEqual(fl_bad["hits"], 0)

    def test_p19_common_select_glossary_and_exonyms_mirror(self) -> None:
        def _exo(ngrams):
            out = {}
            if "øresund" in ngrams:
                out["øresund"] = ("Øresund", "厄勒海峡")
            if "amager" in ngrams:
                out["amager"] = ("Amager", "阿迈厄")
            if "nyhavn færge" in ngrams:
                out["nyhavn færge"] = ("Nyhavn Færge", "新港渡轮")
            if "nyhavn" in ngrams:
                out["nyhavn"] = ("Nyhavn", "新港")
            return out

        # Empty user glossary still hits exonyms + genitive -s
        sel = p19c.select_glossary_and_exonyms(
            "Toget krydser Øresunds kyst mod Amager og Nyhavn Færge.",
            [],
            "中文",
            exonym_lookup_fn=_exo,
        )
        self.assertEqual(sel, [("Øresund", "厄勒海峡"), ("Amager", "阿迈厄"), ("Nyhavn Færge", "新港渡轮")])

        # Zero hits returns empty (KV prefix cache preserved)
        self.assertEqual(p19c.select_glossary_and_exonyms("God morgen i dag.", [], "中文", exonym_lookup_fn=_exo), [])

        # Lowercase common words must NOT trigger Phase 2 exonyms; Title Case / ALL CAPS must trigger
        def _exo_cap(ngrams):
            out = {}
            if "hovedstaden" in ngrams:
                out["hovedstaden"] = ("Hovedstaden", "首都大区")
            if "rødovre" in ngrams:
                out["rødovre"] = ("Rødovre", "勒藻厄")
            return out

        self.assertEqual(
            p19c.select_glossary_and_exonyms(
                "Jerusalem er hovedstaden i Israel og jeg så rødovre.",
                [],
                "中文",
                exonym_lookup_fn=_exo_cap,
            ),
            [],
        )
        self.assertEqual(
            p19c.select_glossary_and_exonyms(
                "Toget kører fra RØDOVRE i dag.",
                [],
                "中文",
                exonym_lookup_fn=_exo_cap,
            ),
            [("Rødovre", "勒藻厄")],
        )

        # Conservative Danish inflection suffix fallback without lemma_map
        for src, pair in (
            ("Kommunen fremsendte afgørelsen.", ("fremsende", "寄送")),
            ("Butikken tilbagekaldte partiet.", ("tilbagekalde", "召回")),
            ("Foreningen indkaldte medlemmerne.", ("indkalde", "召集")),
            ("Passagererne blev ombooket.", ("ombooke", "改签")),
            ("Pas på parkeringsforbuddet.", ("parkeringsforbud", "禁止停车规定")),
            ("Brevet ligger i postkassen.", ("postkasse", "信箱")),
            ("Aflever paraply i garderoben.", ("garderobe", "衣帽间")),
        ):
            self.assertEqual(
                p19c.select_glossary_and_exonyms(src, [pair], "中文"),
                [pair],
            )

    def test_runtime_filter_matches_eval_100_and_zero_false_hits_on_frozen_suites(self) -> None:
        gl_path = REPO_ROOT / "p19_eval_sets" / "p19_glossary_eval_100.json"
        fl_path = REPO_ROOT / "p19_eval_sets" / "p19_floor_probe.jsonl"
        lex_path = REPO_ROOT / "dkapp_p6_lexicon" / "dk_lexicon_full_p14.db"
        core_path = REPO_ROOT / "dkapp_p6_lexicon" / "dk_proper_nouns_core.db"
        if not (gl_path.is_file() and fl_path.is_file() and lex_path.is_file() and core_path.is_file()):
            self.skipTest("P19 eval sets or DBs not present")

        import sqlite3
        gl_items = json.loads(gl_path.read_text(encoding="utf-8"))
        floor_items = [json.loads(l) for l in fl_path.read_text(encoding="utf-8").splitlines() if l.strip()]

        lex_conn = sqlite3.connect(f"file:{lex_path.resolve()}?mode=ro", uri=True)
        try:
            with p19c.open_sqlite_exonym_lookup(core_path) as exo_lookup:
                for it in gl_items:
                    lm = p19c.load_sqlite_lemma_map(lex_conn, p19c.tokenize_lower(it["src"]))
                    eff = p19c.select_glossary_and_exonyms(
                        it["src"],
                        [tuple(x) for x in it["glossary"]],
                        "中文",
                        lemma_map=lm,
                        exonym_lookup_fn=exo_lookup,
                    )
                    self.assertEqual([list(x) for x in eff], it["glossary"], f"Mismatch on {it['id']}")

                for it in floor_items:
                    eff_fl = p19c.select_glossary_and_exonyms(it["src"], [], "中文", exonym_lookup_fn=exo_lookup)
                    self.assertEqual(eff_fl, [], f"Unexpected exonym on floor {it['id']}: {eff_fl}")

                # Frozen p11_aligned & clean_pure zero false-injection check
                snap_dir = REPO_ROOT / "local_readonly_cache" / "p18_p8_snapshot"
                for fname in ("p8_2_eval_p11_aligned.jsonl", "p8_2_eval_clean_pure.jsonl"):
                    fp = snap_dir / fname
                    if not fp.is_file():
                        continue
                    for line in fp.read_text(encoding="utf-8").splitlines():
                        if not line.strip():
                            continue
                        obj = json.loads(line)
                        if obj.get("target_lang", "中文") != "中文":
                            continue
                        src = obj.get("noisy_src") or obj.get("src") or obj.get("clean_src") or ""
                        hits = p19c.select_glossary_and_exonyms(src, [], "中文", exonym_lookup_fn=exo_lookup)
                        if obj.get("sample_id") == "speech_000234_e6b05f9a20":
                            self.assertEqual(hits, [], "speech_000234_e6b05f9a20 must have empty hits")
                        self.assertEqual(hits, [], f"Unexpected hit on {fname} {obj.get('sample_id')}: {hits}")
        finally:
            lex_conn.close()


if __name__ == "__main__":
    unittest.main()
