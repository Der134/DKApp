#!/usr/bin/env python3
"""Unit and integration tests for `scripts/p19_build_proper_nouns_db.py` and built sidecar DBs."""

from __future__ import annotations

import os
import re
import sqlite3
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import p19_build_proper_nouns_db as p19db  # noqa: E402


class P19ProperNounsDbTests(unittest.TestCase):
    def test_canonical_categories_and_schema_on_built_dbs(self) -> None:
        core_path = REPO_ROOT / "dkapp_p6_lexicon" / "dk_proper_nouns_core.db"
        off_path = REPO_ROOT / "dkapp_p6_lexicon" / "dk_proper_nouns_off_aux.db"
        lex_path = REPO_ROOT / "dkapp_p6_lexicon" / "dk_lexicon_full_p14.db"
        aux_path = REPO_ROOT / "dkapp_p6_lexicon" / "dk_ocr_aux.db"
        if not core_path.is_file() or not off_path.is_file():
            self.skipTest("Built proper noun DBs not present")

        self.assertLessEqual(core_path.stat().st_size, 25 * 1024 * 1024)
        da_common, _, en_guard = p19db.load_lexicon_and_aux_guards(lex_path, aux_path)

        con_c = sqlite3.connect(f"file:{core_path.resolve()}?mode=ro", uri=True)
        try:
            meta = dict(con_c.execute("SELECT key, value FROM meta").fetchall())
            self.assertEqual(meta["schema"], p19db.SCHEMA_VERSION)
            self.assertEqual(meta["allow_mt_glossary"], "1")
            self.assertIn("CC0", meta["license"])

            cats = con_c.execute("SELECT category_id, category_en, category_zh FROM categories ORDER BY category_id").fetchall()
            self.assertEqual(len(cats), 10)
            self.assertEqual(cats[0], (1, "brand", "品牌"))
            self.assertEqual(cats[4], (5, "place_or_geography", "地名/街道/地理实体"))

            # EXPLAIN QUERY PLAN assertions: must use SEARCH via PK/index, NEVER full table SCAN
            plan_pk = " ".join(
                str(r[3]) for r in con_c.execute(
                    "EXPLAIN QUERY PLAN SELECT key_lower FROM proper_nouns WHERE key_lower IN ('rødovre', 'limfjorden')"
                ).fetchall()
            )
            self.assertIn("SEARCH", plan_pk.upper())
            self.assertNotIn("SCAN", plan_pk.upper())

            plan_mt = " ".join(
                str(r[3]) for r in con_c.execute(
                    "EXPLAIN QUERY PLAN SELECT key_lower, display_name, zh_exonym "
                    "FROM proper_nouns WHERE use_in_mt_glossary = 1 AND key_lower IN ('rødovre', 'limfjorden')"
                ).fetchall()
            )
            self.assertIn("SEARCH", plan_mt.upper())
            self.assertNotIn("SCAN", plan_mt.upper())

            # Exonym count in 300..1500 and head cities excluded from MT glossary
            exo_cnt = con_c.execute("SELECT COUNT(*) FROM proper_nouns WHERE use_in_mt_glossary = 1").fetchone()[0]
            self.assertGreaterEqual(exo_cnt, 300)
            self.assertLessEqual(exo_cnt, 1500)
            for head in ("danmark", "københavn", "aarhus", "odense", "roskilde", "aalborg"):
                row = con_c.execute(
                    "SELECT use_in_mt_glossary FROM proper_nouns WHERE key_lower = ?", (head,)
                ).fetchone()
                if row is not None:
                    self.assertEqual(row[0], 0, f"Head city {head!r} must NOT have use_in_mt_glossary=1")
            for drift in ("rødovre", "limfjorden", "helsingør", "region hovedstaden", "kronborg"):
                row = con_c.execute(
                    "SELECT use_in_mt_glossary, zh_exonym FROM proper_nouns WHERE key_lower = ?", (drift,)
                ).fetchone()
                self.assertIsNotNone(row, f"Missing drift exonym {drift!r}")
                self.assertEqual(row[0], 1, f"{drift!r} must have use_in_mt_glossary=1")
                self.assertTrue(bool(row[1]))

            lufthavn = con_c.execute(
                "SELECT use_in_mt_glossary, zh_exonym FROM proper_nouns WHERE key_lower = 'københavns lufthavn'"
            ).fetchone()
            self.assertEqual(lufthavn, (1, "哥本哈根机场"))

            # Assert 0 common-word collisions on single-word use_in_mt_glossary=1
            for demoted in ("hovedstaden", "tønder", "greve", "strøget", "fur"):
                row = con_c.execute(
                    "SELECT use_in_mt_glossary FROM proper_nouns WHERE key_lower = ?", (demoted,)
                ).fetchone()
                if row is not None:
                    self.assertEqual(row[0], 0, f"{demoted!r} must be demoted to use_in_mt_glossary=0")
            for purged in ("haderlev", "horserød fængsel"):
                self.assertIsNone(
                    con_c.execute("SELECT 1 FROM proper_nouns WHERE key_lower = ?", (purged,)).fetchone(),
                    f"Purged entity {purged!r} still present in core.db",
                )

            # Assert Vindskud moved to core.db category 3, use_in_mt_glossary=0
            vind = con_c.execute(
                "SELECT category_id, use_in_mt_glossary FROM proper_nouns WHERE key_lower = 'vindskud'"
            ).fetchone()
            self.assertEqual(vind, (3, 0))

            # Assert banned calques and ordinary streets are NOT use_in_mt_glossary=1
            for banned in (
                "brødeskov station", "svanemøllen station", "lergravsparken station",
                "mørdrup station", "åmarken station", "fasanvej station", "ryparken",
                "bernstorffsgade", "bredgade", "jagtvej",
            ):
                row = con_c.execute(
                    "SELECT use_in_mt_glossary FROM proper_nouns WHERE key_lower = ?", (banned,)
                ).fetchone()
                if row is not None:
                    self.assertEqual(row[0], 0, f"Banned/street {banned!r} must NOT have use_in_mt_glossary=1")

            # Assert 100% GB2312 (zero Traditional chars) and zero single-word common collisions across ALL use_in_mt_glossary=1
            mt_rows = con_c.execute(
                "SELECT key_lower, zh_exonym FROM proper_nouns WHERE use_in_mt_glossary = 1"
            ).fetchall()
            mt_map = {k: zh for k, zh in mt_rows}
            for k_low, zh_exo in mt_rows:
                self.assertTrue(bool(zh_exo), f"Empty zh_exonym for {k_low}")
                for ch in re.findall(r"[\u4e00-\u9fff]", zh_exo):
                    try:
                        ch.encode("gb2312")
                    except UnicodeEncodeError as exc:
                        self.fail(f"Non-GB2312 (Traditional) char {ch!r} in {k_low}: {zh_exo} ({exc})")
                if " " not in k_low:
                    self.assertNotIn(k_low, da_common, f"Single-word exonym {k_low!r} collides with da_common")
                    self.assertNotIn(k_low, en_guard, f"Single-word exonym {k_low!r} collides with en_guard")

            # Assert <town> station inherits <town> exonym + "站"
            for st_key in (
                "nørreport station", "rødovre station", "taastrup station", "tårnby station",
                "slagelse station", "vanløse station", "korsør station", "albertslund station",
                "vordingborg station", "holbæk station", "vestamager station",
            ):
                if st_key in mt_map:
                    town = st_key[: -len(" station")]
                    if town in mt_map:
                        t_zh = mt_map[town]
                        t_base = t_zh[:-1] if t_zh.endswith("镇") and len(t_zh) >= 3 else t_zh
                        expected = t_base if t_base.endswith("站") else t_base + "站"
                        self.assertEqual(mt_map[st_key], expected, f"Station {st_key!r} mismatch")
            for k_low, zh_exo in mt_rows:
                if k_low.endswith(" station"):
                    town = k_low[: -len(" station")]
                    if town in mt_map:
                        t_zh = mt_map[town]
                        t_base = t_zh[:-1] if t_zh.endswith("镇") and len(t_zh) >= 3 else t_zh
                        expected = t_base if t_base.endswith("站") else t_base + "站"
                        self.assertEqual(zh_exo, expected, f"Station {k_low!r} != {expected!r}")
        finally:
            con_c.close()

        con_o = sqlite3.connect(f"file:{off_path.resolve()}?mode=ro", uri=True)
        try:
            meta_o = dict(con_o.execute("SELECT key, value FROM meta").fetchall())
            self.assertEqual(meta_o["schema"], p19db.SCHEMA_VERSION)
            self.assertEqual(meta_o["license"], "ODbL-1.0")
            self.assertEqual(meta_o["allow_mt_glossary"], "0")
            self.assertTrue(bool(meta_o.get("source_endpoint")))
            mt_bad = con_o.execute("SELECT COUNT(*) FROM proper_nouns WHERE use_in_mt_glossary != 0").fetchone()[0]
            self.assertEqual(mt_bad, 0)
            off_cnt = con_o.execute("SELECT COUNT(*) FROM proper_nouns").fetchone()[0]
            self.assertGreaterEqual(off_cnt, 1000)
            for bad_brand in ("bukø", "albanis", "vindskud"):
                self.assertIsNone(
                    con_o.execute("SELECT 1 FROM proper_nouns WHERE key_lower = ?", (bad_brand,)).fetchone(),
                    f"{bad_brand!r} must NOT be in off_aux.db",
                )
        finally:
            con_o.close()

    def test_single_word_diacritic_collision_filter(self) -> None:
        folded = {"tort", "brod", "for", "kob"}
        self.assertTrue(p19db._should_drop_single_word("tort", 1, folded))
        self.assertTrue(p19db._should_drop_single_word("brod", 1, folded))
        self.assertFalse(p19db._should_drop_single_word("tørt", 1, folded))
        self.assertFalse(p19db._should_drop_single_word("tort kage", 2, folded))


if __name__ == "__main__":
    unittest.main()
