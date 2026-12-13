#!/usr/bin/env python3
"""
Offline mock/CPU end-to-end verification suite for DKApp P14 & P15 Colab pipelines.
Runs completely without GPUs, HuggingFace weights, or network access using:
  - Temporary mini SQLite databases (both FTS4 and legacy FTS5 schemas)
  - Real local loopback HTTP Mock vLLM OpenAI server
  - Deterministic NumPy/CPU mocks verifying parity, CRC32, MetricX-24 `<extra_id_10>` polarity,
    procedural >= 2,000 OCR diversity, 60/30/10 mix, 100-step checkpoints, and promotion gates.
"""

from __future__ import annotations

import contextlib
import http.server
import inspect
import io
import json
import os
import sqlite3
import subprocess
import sys
import tempfile
import threading
import types
import unittest
from unittest import mock
from typing import Any, Dict, List, Optional, Sequence, Tuple

import numpy as np

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if SCRIPT_DIR not in sys.path:
    sys.path.insert(0, SCRIPT_DIR)

import p14_a100_embed_pipeline as p14_a100  # noqa: E402
import p14_g4_expand_concepts as p14_g4  # noqa: E402
import p14_p15_drive_sync as drive_sync  # noqa: E402
import p15_g4_a100_mt_distill as p15  # noqa: E402
import colab_launch_a100  # noqa: E402
import colab_launch_g4  # noqa: E402


def create_mini_lexicon_db(db_path: str, *, use_fts5: bool = False) -> None:
    """Creates a realistic miniature SQLite lexicon DB matching real `dk_lexicon_full.db` schema."""
    con = sqlite3.connect(db_path)
    cur = con.cursor()
    cur.executescript(
        """
        CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);
        CREATE TABLE entries (
            id INTEGER PRIMARY KEY,
            lang TEXT NOT NULL,
            lemma TEXT NOT NULL,
            lemma_lower TEXT NOT NULL,
            search_ascii TEXT NOT NULL,
            pos TEXT NOT NULL,
            gender TEXT,
            ipa TEXT,
            freq_rank INTEGER DEFAULT 999999,
            tags TEXT,
            zh_summary TEXT,
            en_summary TEXT,
            senses_json TEXT NOT NULL,
            inflections_json TEXT,
            etymology TEXT,
            related_json TEXT
        );
        CREATE TABLE topic_items (
            topic_key TEXT NOT NULL,
            sort_order INTEGER NOT NULL,
            entry_id INTEGER NOT NULL,
            scene_note_zh TEXT,
            scene_note_en TEXT,
            PRIMARY KEY (topic_key, sort_order)
        );
        CREATE TABLE inflections (
            form_lower TEXT NOT NULL,
            form_ascii TEXT NOT NULL,
            lang TEXT NOT NULL,
            entry_id INTEGER NOT NULL,
            gram_tag TEXT,
            PRIMARY KEY (form_lower, lang, entry_id)
        ) WITHOUT ROWID;
        CREATE INDEX idx_entries_lang_lemma ON entries(lang, lemma_lower);
        CREATE INDEX idx_entries_ascii ON entries(search_ascii, freq_rank);
        CREATE INDEX idx_inflections_ascii ON inflections(form_ascii);
        """
    )
    if use_fts5:
        cur.execute(
            "CREATE VIRTUAL TABLE entries_fts USING fts5(lemma, search_ascii, zh_tokens, en_summary, tokenize='unicode61')"
        )
        cur.execute("INSERT INTO meta VALUES ('fts_engine', 'fts5')")
    else:
        cur.execute(
            "CREATE VIRTUAL TABLE entries_fts USING fts4(lemma, search_ascii, zh_tokens, en_summary, tokenize=unicode61)"
        )
        cur.execute("INSERT INTO meta VALUES ('fts_engine', 'fts4_unicode61')")
    cur.execute("INSERT INTO meta VALUES ('schema_version', '2')")

    seed_da = [
        (10, "pant", "noun", "en/et", "抵押品；空瓶押金", "pawn; bottle deposit", 58),
        (11, "spare", "verb", None, "节俭；节省；储蓄", "to save; spare; economize", 65),
        (12, "gusten", "adj", None, "面色苍白；灰暗无光", "pale; sallow; dull", 2500),
        (13, "skattekort", "noun", "et", "税务卡；电子税率卡", "tax card; withholding card", 70),
        (14, "rejsekort", "noun", "et", "丹麦全国交通卡", "Danish transit smartcard", 55),
        (15, "lægevagten", "noun", "en", "丹麦夜间急诊医疗热线", "out-of-hours medical service", 55),
        (16, "dagpenge", "noun", None, "失业保险救济金", "unemployment benefit", 80),
        (17, "a-kasse", "noun", "en", "失业保险机构", "unemployment insurance fund", 85),
        (18, "opholdstilladelse", "noun", "en", "居留许可证", "residence permit", 90),
        (19, "recept", "noun", "en", "医生处方；药方", "prescription; recipe", 64),
        (20, "apotek", "noun", "et", "药店；药房", "pharmacy", 75),
        (21, "hygge", "noun", "en", "温馨舒适的氛围", "cosiness; warm conviviality", 120),
        (22, "udsalg", "noun", "et", "季末大减价；清仓特卖", "clearance sale", 55),
        (23, "skattefri", "adj", None, "免税的；可办退税的", "tax-free; duty-free", 55),
        (24, "forsinket", "adj", None, "晚点的；延误的", "delayed; late", 55),
        (25, "aflyst", "adj", None, "已取消的班次", "cancelled departure", 55),
        (26, "rabat", "noun", "en", "打折；折扣优惠", "discount; rebate", 55),
        (27, "aftale", "noun", "en", "约定；预约", "appointment; agreement", 55),
        (28, "rugbrød", "noun", "et", "黑麦面包", "rye bread", 67),
        (29, "wienerbrød", "noun", "et", "丹麦酥皮点心", "Danish pastry", 67),
        (30, "hørfrø", "noun", "et", "亚麻籽", "flaxseed; linseed", 300),
        (31, "gulerod", "noun", "en", "胡萝卜", "carrot", 320),
        (32, "tog", "noun", "et", "火车；列车", "train", 64),
        (33, "bus", "noun", "en", "公共汽车；公交", "bus", 67),
        (34, "kommune", "noun", "en", "市政厅；市政府", "municipality", 110),
    ]
    for eid, lm, pos, gen, zs, es, fr in seed_da:
        senses = json.dumps([{"pos": pos, "zh": zs, "en": es, "examples": []}], ensure_ascii=False)
        cur.execute(
            "INSERT INTO entries VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            (eid, "da", lm, lm.lower(), p14_a100.fold_ascii_btree(lm), pos, gen, None, fr, None, zs, es, senses, "[]", None, None),
        )
        col = "rowid" if use_fts5 else "docid"
        cur.execute(
            f"INSERT INTO entries_fts({col}, lemma, search_ascii, zh_tokens, en_summary) VALUES (?,?,?,?,?)",
            (eid, lm, p14_a100.fold_ascii_fts(lm), p14_a100.cjk_index_tokens(zs), es),
        )
    # Include an English row to confirm `WHERE lang='da'` filtering works accurately
    cur.execute(
        "INSERT INTO entries VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
        (999, "en", "deposit", "deposit", "deposit", "noun", None, None, 100, None, "押金；存款", "deposit", "[]", "[]", None, None),
    )
    con.commit()
    con.close()


class _MockVllmServer:
    """Thread-safe local HTTP server mocking OpenAI `/v1/chat/completions` for G4 & A100 tests."""

    def __init__(self) -> None:
        self.requests: List[Dict[str, Any]] = []
        parent = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_POST(self) -> None:
                length = int(self.headers.get("Content-Length", "0"))
                body = json.loads(self.rfile.read(length).decode("utf-8"))
                parent.requests.append(body)
                msg = body["messages"][-1]["content"]
                model = body.get("model", "")

                if "entry_id=" in msg:
                    # P14 G4 concept expansion mock with <think> noise
                    eid_line = [ln for ln in msg.splitlines() if ln.startswith("entry_id=")][0]
                    eid = int(eid_line.split("=", 1)[1])
                    lemma_line = [ln for ln in msg.splitlines() if ln.startswith("lemma=")][0]
                    lemma = lemma_line.split("=", 1)[1].split(" ")[0]
                    content = (
                        "<think>internal reasoning</think>"
                        + json.dumps(
                            {
                                "entry_id": eid,
                                "zh_colloquial": [f"{lemma}口语搜词", f"{lemma}生活服务"],
                                "scenarios": [f"在丹麦使用{lemma}"],
                                "en_aliases": [f"{lemma} alias"],
                            },
                            ensure_ascii=False,
                        )
                    )
                elif "Nordic cultural" in msg or "da_cultural" in msg:
                    # P14 Gemma 4 mock with <|channel>thought...<channel|>
                    content = (
                        "<|channel>thought thinking carefully <channel|>"
                        + json.dumps(
                            {
                                "entry_id": 1,
                                "da_cultural": ["hverdag i Danmark"],
                                "en_colloquial": ["everyday Danish term"],
                            },
                            ensure_ascii=False,
                        )
                    )
                elif "翻译为英语" in msg or "Translate the following Danish text" in msg:
                    extra = " Week 42 at half past three (3:30) for your children." if "halv" in msg.lower() or "børn" in msg.lower() else ""
                    content = f"<|channel>thought check <channel|>Natural English translation ({model}).{extra}"
                else:
                    extra = " 第42周 03:30 照看好你们的孩子" if ("halv fire" in msg.lower() or "uge toogfyrre" in msg.lower() or "børn" in msg.lower()) else ""
                    content = f"<think>draft</think>地道中文译文（{model}）{extra}"

                resp = json.dumps({"choices": [{"message": {"content": content}}]}).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(resp)))
                self.end_headers()
                self.wfile.write(resp)

            def log_message(self, format: str, *args: Any) -> None:
                return

        self._srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.endpoint = f"http://127.0.0.1:{self._srv.server_port}"
        self._thread = threading.Thread(target=self._srv.serve_forever, daemon=True)

    def __enter__(self) -> "_MockVllmServer":
        self._thread.start()
        return self

    def __exit__(self, *_: Any) -> None:
        self._srv.shutdown()
        self._srv.server_close()


def _deterministic_text_embedder(texts: Sequence[str], dim: int = 256) -> np.ndarray:
    """Pure CPU deterministic trigram hashed embedder capturing cultural/lemma similarity cleanly."""
    mat = np.zeros((len(texts), dim), dtype=np.float64)
    for row_i, txt in enumerate(texts):
        s = (txt or "").lower()
        for tok in s.replace("|", " ").replace("：", " ").split():
            h = int(hash(tok) if False else int.from_bytes(__import__("hashlib").md5(tok.encode("utf-8")).digest()[:4], "little"))
            mat[row_i, h % dim] += 2.0
        for i in range(max(1, len(s) - 1)):
            sub = s[i : i + 2]
            h = int.from_bytes(__import__("hashlib").md5(sub.encode("utf-8")).digest()[:4], "little")
            mat[row_i, h % dim] += 1.0
    return p14_a100.l2_normalize_fp64(mat)


class TestDriveSyncResilience(unittest.TestCase):
    def test_single_writer_isolation_and_tail_repair_resume(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(ValueError):
                drive_sync.assert_single_writer_path(os.path.join(tmp, "a100_out.jsonl"), "g4")
            with self.assertRaises(ValueError):
                drive_sync.assert_single_writer_path(os.path.join(tmp, "g4_out.jsonl"), "a100")

            path = os.path.join(tmp, "g4_p14_zh_concepts.jsonl")
            hb = os.path.join(tmp, "g4_heartbeat.json")
            with drive_sync.ResumableDriveJsonlWriter(
                path, writer_id="g4", flush_every_rows=50, flush_every_sec=30.0, heartbeat_path=hb, stage_name="test"
            ) as w:
                for i in range(55):
                    w.write_record({"entry_id": i, "val": f"item_{i}"})
                # Check micro-batch 50-row sync happened mid-run
                self.assertGreaterEqual(w.sync_count, 1)

            # Simulate unexpected VM preemption leaving partial UTF-8 & truncated JSON line at EOF
            with open(path, "ab") as af:
                af.write('{"entry_id": 999, "val": "中'.encode("utf-8"))

            recs, done = drive_sync.load_resumable_jsonl(
                path, key_fn=lambda o: int(o["entry_id"]), repair_primary=True
            )
            self.assertEqual(len(recs), 55)
            self.assertEqual(done, set(range(55)))

            # Resume in append mode; ensure record #55 preserves #0..54 intact
            with drive_sync.ResumableDriveJsonlWriter(
                path, writer_id="g4", flush_every_rows=50, flush_every_sec=30.0, heartbeat_path=hb, initial_done_count=len(done)
            ) as w2:
                w2.write_record({"entry_id": 55, "val": "item_55"})

            recs2, done2 = drive_sync.load_resumable_jsonl(path, key_fn=lambda o: int(o["entry_id"]))
            self.assertEqual(len(recs2), 56)
            self.assertEqual(done2, set(range(56)))
            self.assertTrue(os.path.exists(hb))

    def test_drive_sync_id_field_fsync_alias_and_flat_hf_eviction(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            jpath = os.path.join(tmp, "g4_records.jsonl")
            with open(jpath, "wb") as wf:
                wf.write((json.dumps({"sample_id": "s1", "val": 1}) + "\n").encode("utf-8"))
                wf.write((json.dumps({"sample_id": "s2", "val": 2}) + "\n").encode("utf-8"))
                wf.write((json.dumps({"sample_id": "s1", "val": 3}) + "\n").encode("utf-8"))
                wf.write(b'{"sample_id": "broken')

            recs, done = drive_sync.load_resumable_jsonl(jpath, id_field="sample_id")
            self.assertEqual(done, {"s1", "s2"})
            self.assertEqual({r["sample_id"]: r["val"] for r in recs}, {"s1": 3, "s2": 2})

            wpath = os.path.join(tmp, "g4_writer.jsonl")
            with drive_sync.ResumableDriveJsonlWriter(wpath, writer_id="g4", fsync_every_lines=25) as w:
                self.assertEqual(w.flush_every_rows, 25)
                for idx in range(26):
                    w.write_record({"sample_id": f"x_{idx}"})
                self.assertGreaterEqual(w.sync_count, 1)

            # Verify flat-layout HF_HUB_CACHE eviction (no hub/ subdir, case-insensitive)
            flat_hub = os.path.join(tmp, "hf_cache")
            empty_home = os.path.join(tmp, "empty_home")
            fake_user_hf = os.path.join(tmp, "user_home", ".cache", "huggingface")
            os.makedirs(empty_home, exist_ok=True)
            os.makedirs(fake_user_hf, exist_ok=True)
            legacy_flat = os.path.join(flat_hub, "models--tencent--Hy-MT3-30B-A3B")
            keep_flat = os.path.join(flat_hub, "models--Qwen--Qwen3.8-27B")
            os.makedirs(legacy_flat, exist_ok=True)
            os.makedirs(keep_flat, exist_ok=True)
            with open(os.path.join(legacy_flat, "weights.bin"), "wb") as bf:
                bf.write(b"a" * 2048)
            with open(os.path.join(keep_flat, "weights.bin"), "wb") as bf:
                bf.write(b"b" * 4096)

            with (
                mock.patch.dict(
                    os.environ,
                    {
                        "HF_HUB_CACHE": flat_hub,
                        "HUGGINGFACE_HUB_CACHE": "",
                        "HF_HOME": empty_home,
                    },
                ),
                mock.patch("os.path.expanduser", return_value=fake_user_hf),
                mock.patch.object(drive_sync, "print_disk_usage"),
            ):
                freed = drive_sync.evict_hf_model_cache("tencent/Hy-MT3-30B-A3B")
            self.assertEqual(freed, 2048)
            self.assertFalse(os.path.exists(legacy_flat))
            self.assertTrue(os.path.isfile(os.path.join(keep_flat, "weights.bin")))

    def test_atomic_sha256_npz_shards_and_checkpoint_discovery(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            shard = os.path.join(tmp, "shard_0000.npz")
            drive_sync.save_npz_shard_atomic(shard, entry_ids=np.array([1, 2]), embeddings=np.ones((2, 4), dtype=np.float32))
            self.assertTrue(drive_sync.verify_artifact_sha256(shard))
            with open(shard, "ab") as af:
                af.write(b"\x00")
            self.assertFalse(drive_sync.verify_artifact_sha256(shard))

            ckpt_root = os.path.join(tmp, "ckpts")
            os.makedirs(os.path.join(ckpt_root, "checkpoint-100"), exist_ok=True)
            os.makedirs(os.path.join(ckpt_root, "checkpoint-200"), exist_ok=True)
            os.makedirs(os.path.join(ckpt_root, "checkpoint-300"), exist_ok=True)  # Empty broken folder -> ignored
            drive_sync.atomic_write_json(os.path.join(ckpt_root, "checkpoint-100", "trainer_state.json"), {"global_step": 100})
            drive_sync.atomic_write_json(os.path.join(ckpt_root, "checkpoint-200", "adapter_config.json"), {"r": 16})
            self.assertEqual(
                os.path.basename(drive_sync.find_latest_hf_checkpoint(ckpt_root) or ""),
                "checkpoint-200",
            )


class TestP14PipelineEndToEnd(unittest.TestCase):
    def test_patch_cultural_db_fts4_and_legacy_fts5_upgrade(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            for legacy_fts5 in (False, True):
                tag = "fts5" if legacy_fts5 else "fts4"
                src_db = os.path.join(tmp, f"src_{tag}.db")
                dst_db = os.path.join(tmp, f"patched_{tag}.db")
                create_mini_lexicon_db(src_db, use_fts5=legacy_fts5)
                src_sha_before = drive_sync.compute_sha256(src_db)

                args = p14_a100.build_arg_parser().parse_args(
                    ["--stage", "patch_cultural_db", "--db-path", src_db, "--patched-db-path", dst_db, "--write-gz"]
                )
                rep = p14_a100.stage_patch_cultural_db(args)
                # Source DB strictly untouched
                self.assertEqual(drive_sync.compute_sha256(src_db), src_sha_before)
                self.assertEqual(rep["entries_added"], 28)
                self.assertEqual(rep["da_count"], 25 + 28)
                self.assertEqual(rep["fts_engine"], "fts4_unicode61")
                self.assertEqual(rep["rebuilt_fts_from_legacy"], legacy_fts5)
                self.assertTrue(drive_sync.verify_artifact_sha256(dst_db))
                self.assertTrue(drive_sync.verify_artifact_sha256(dst_db + ".gz"))

                con = sqlite3.connect(dst_db)
                fts_sql = con.execute("SELECT sql FROM sqlite_master WHERE name='entries_fts'").fetchone()[0]
                self.assertIn("fts4", fts_sql.lower())
                self.assertNotIn("fts5", fts_sql.lower())
                hits = con.execute(
                    "SELECT e.lemma FROM entries_fts f JOIN entries e ON e.id=f.docid WHERE f.entries_fts MATCH 'zh_tokens:黄'"
                ).fetchall()
                self.assertTrue(any(r[0] == "sundhedskort" for r in hits))
                infl = con.execute(
                    "SELECT entry_id FROM inflections WHERE form_lower='ungdomskortet' AND lang='da'"
                ).fetchone()
                self.assertIsNotNone(infl)
                con.close()

    def test_p14_full_stages_vllm_harrier_parity_b2_eval(self) -> None:
        with tempfile.TemporaryDirectory() as tmp, _MockVllmServer() as srv:
            src_db = os.path.join(tmp, "src.db")
            patched_db = os.path.join(tmp, "dk_lexicon_full_p14.db")
            create_mini_lexicon_db(src_db, use_fts5=False)
            p14_a100.stage_patch_cultural_db(
                p14_a100.build_arg_parser().parse_args(
                    ["--stage", "patch_cultural_db", "--db-path", src_db, "--patched-db-path", patched_db, "--no-write-gz"]
                )
            )

            sync_dir = os.path.join(tmp, "drive_sync")
            os.makedirs(sync_dir, exist_ok=True)
            g4_jsonl = os.path.join(sync_dir, "g4_p14_zh_concepts.jsonl")
            # Seed partial pre-existing JSONL with truncated tail to verify resume
            with open(g4_jsonl, "w", encoding="utf-8") as wf:
                wf.write(json.dumps({"entry_id": 10, "lemma": "pant", "zh_colloquial": ["退瓶押金"], "scenarios": [], "en_aliases": []}) + "\n")
                wf.write('{"entry_id": 9999, "broken": ')

            g4_args = p14_g4.build_arg_parser().parse_args(
                ["--db-path", patched_db, "--sync-root", sync_dir, "--endpoint", srv.endpoint, "--workers", "4"]
            )
            g4_rep = p14_g4.run_g4_expand_concepts(g4_args)
            self.assertEqual(g4_rep["already_done"], 1)
            self.assertEqual(g4_rep["ok"], 52)  # 53 total da - 1 pre-done

            # A100 gemma4_concepts
            a100_jsonl = os.path.join(sync_dir, "a100_p14_da_en_concepts.jsonl")
            g4c_args = p14_a100.build_arg_parser().parse_args(
                [
                    "--stage", "gemma4_concepts", "--db-path", patched_db, "--sync-root", sync_dir,
                    "--a100-concepts-jsonl", a100_jsonl, "--vllm-endpoint", srv.endpoint, "--workers", "4",
                ]
            )
            g4c_rep = p14_a100.stage_gemma4_concepts(g4c_args)
            self.assertEqual(g4c_rep["ok"], 53)

            # build_pairs_and_blind with mocked Harrier & Reranker
            blind_jsonl = os.path.join(sync_dir, "p14_blind_100.jsonl")
            pairs_jsonl = os.path.join(sync_dir, "a100_p14_train_pairs.jsonl")
            shard_dir = os.path.join(sync_dir, "harrier_shards")

            harrier_doc_calls = 0

            def mock_harrier(texts: Sequence[str], _model: str) -> np.ndarray:
                nonlocal harrier_doc_calls
                if texts and not str(texts[0]).startswith("Instruct:"):
                    harrier_doc_calls += 1
                return _deterministic_text_embedder(texts, 256)

            def mock_rerank(pairs: Sequence[Tuple[str, str]], _model: str) -> List[float]:
                out = []
                for q, d in pairs:
                    qv = _deterministic_text_embedder([q], 256)[0]
                    dv = _deterministic_text_embedder([d], 256)[0]
                    out.append(float(np.clip(0.5 + 0.5 * (qv @ dv), 0.0, 1.0)))
                return out

            bp_args = p14_a100.build_arg_parser().parse_args(
                [
                    "--stage", "build_pairs_and_blind", "--db-path", patched_db, "--sync-root", sync_dir,
                    "--g4-concepts-jsonl", g4_jsonl, "--a100-concepts-jsonl", a100_jsonl,
                    "--blind-eval-jsonl", blind_jsonl, "--train-pairs-jsonl", pairs_jsonl,
                    "--harrier-shard-dir", shard_dir, "--harrier-shard-size", "20", "--blind-size", "35",
                ]
            )
            bp_rep = p14_a100.stage_build_pairs_and_blind(bp_args, harrier_encoder_fn=mock_harrier, reranker_fn=mock_rerank)
            self.assertEqual(bp_rep["blind_count"], 35)
            self.assertGreaterEqual(bp_rep["actual_replay_ratio"], 0.40)
            self.assertTrue(os.path.exists(os.path.join(shard_dir, "shard_0000.npz")))
            self.assertEqual(harrier_doc_calls, 3)  # 53 rows with shard_size=20 -> 3 shards
            # Verify Harrier shards are skipped on re-run without calling encoder on docs
            harrier_doc_calls_before = harrier_doc_calls
            p14_a100.stage_build_pairs_and_blind(bp_args, harrier_encoder_fn=mock_harrier, reranker_fn=mock_rerank)
            self.assertEqual(harrier_doc_calls, harrier_doc_calls_before)
            # Verify blind query 看病黄卡 is NOT in train_pairs
            blind_qs = {x["query"].lower() for x in drive_sync.load_resumable_jsonl(blind_jsonl)[0]}
            train_qs = {x["query"].lower() for x in drive_sync.load_resumable_jsonl(pairs_jsonl)[0]}
            self.assertFalse(blind_qs & train_qs)

            # build_baseline_b1: float16 MUST fail, mismatch parity MUST fail, valid parity MUST pass
            b1_emb = os.path.join(sync_dir, "dk_lexicon_da_256d_v2_baseline.emb")
            with self.assertRaises(ValueError):
                p14_a100.assert_valid_embed_dtype("float16")

            bad_parity_args = p14_a100.build_arg_parser().parse_args(
                ["--stage", "build_baseline_b1", "--db-path", patched_db, "--output-emb", b1_emb, "--gguf-path", "mock_b1.gguf"]
            )
            with self.assertRaises(RuntimeError):
                p14_a100.stage_build_baseline_b1(
                    bad_parity_args,
                    py_encoder_fn=lambda ts, _: _deterministic_text_embedder(ts, 256),
                    gguf_encoder_fn=lambda ts, _: np.ones((len(ts), 256), dtype=np.float32) / np.sqrt(256),
                )

            b1_meta = p14_a100.stage_build_baseline_b1(
                bad_parity_args,
                py_encoder_fn=lambda ts, _: _deterministic_text_embedder(ts, 256),
                gguf_encoder_fn=lambda ts, _: _deterministic_text_embedder(ts, 256),
            )
            self.assertEqual(b1_meta["count"], 53)
            self.assertGreaterEqual(b1_meta["parity"]["min_cosine"], 0.999)
            ids_r, _ = p14_a100.read_dkem_v1(b1_emb, verify_crc32=True)
            self.assertEqual(len(ids_r), 53)

            # Pure-NumPy MarginMSE + InfoNCE loss sanity
            loss_dict = p14_a100.compute_mrl_infonce_and_margin_mse_numpy(
                np.eye(4, 256), np.eye(4, 256), np.roll(np.eye(4, 256), 1, axis=0), np.array([0.5, 0.5, 0.5, 0.5])
            )
            self.assertTrue(np.isfinite(loss_dict["total_loss"]))

            # train_lora_b2 closed loop + checkpoint resume check + eval_ab
            ckpt_dir = os.path.join(sync_dir, "b2_ckpts")
            os.makedirs(os.path.join(ckpt_dir, "checkpoint-100"), exist_ok=True)
            drive_sync.atomic_write_json(os.path.join(ckpt_dir, "checkpoint-100", "trainer_state.json"), {"global_step": 100})
            b2_emb = os.path.join(sync_dir, "dk_lexicon_da_256d_v2_b2.emb")
            b2_gguf = os.path.join(sync_dir, "b2_q8.gguf")
            lora_out = os.path.join(sync_dir, "b2_merged")

            saw_resume_ckpt: List[Optional[str]] = []

            def mock_b2_trainer(t_args: Any, t_pairs: List[Dict[str, Any]], res_ckpt: Optional[str]) -> Dict[str, Any]:
                saw_resume_ckpt.append(res_ckpt)
                os.makedirs(t_args.lora_out_dir, exist_ok=True)
                return {"final_step": 120, "frozen_proj_params": 512 * 768}

            def mock_b2_exporter(_hf_dir: str, out_gguf: str) -> str:
                drive_sync.atomic_write_bytes(out_gguf, b"GGUF_MOCK_B2")
                return out_gguf

            # Give B2 sharper cultural alignment on "看病黄卡" -> "sundhedskort"
            def b2_encoder(texts: Sequence[str], _ref: str) -> np.ndarray:
                augmented = [
                    (t + " 看病黄卡 sundhedskort 丹麦医保卡") if ("看病黄卡" in t or "sundhedskort" in t.lower()) else t
                    for t in texts
                ]
                return _deterministic_text_embedder(augmented, 256)

            b2_args = p14_a100.build_arg_parser().parse_args(
                [
                    "--stage", "train_lora_b2", "--db-path", patched_db, "--sync-root", sync_dir,
                    "--g4-concepts-jsonl", g4_jsonl, "--a100-concepts-jsonl", a100_jsonl,
                    "--train-pairs-jsonl", pairs_jsonl, "--checkpoint-dir", ckpt_dir,
                    "--lora-out-dir", lora_out, "--candidate-gguf", b2_gguf, "--candidate-emb", b2_emb,
                ]
            )
            b2_rep = p14_a100.stage_train_lora_b2(
                b2_args,
                b2_trainer_fn=mock_b2_trainer,
                gguf_exporter_fn=mock_b2_exporter,
                py_encoder_fn=b2_encoder,
                gguf_encoder_fn=b2_encoder,
            )
            self.assertEqual(os.path.basename(saw_resume_ckpt[0] or ""), "checkpoint-100")
            self.assertEqual(b2_rep["candidate_emb"]["count"], 53)

            # Re-running train_lora_b2 when both GGUF and DKEM pass .sha256 MUST skip!
            skip_rep = p14_a100.stage_train_lora_b2(
                b2_args,
                b2_trainer_fn=lambda *_a: self.fail("Should skip trainer when verified artifacts exist"),
            )
            self.assertTrue(skip_rep.get("skipped"))

            # eval_ab comparing B1 weak vs B2 improved encoder
            def dispatch_eval_encoder(texts: Sequence[str], model_ref: str) -> np.ndarray:
                if "b2" in model_ref:
                    return b2_encoder(texts, model_ref)
                # Slightly degrade B1 on 看病黄卡 vs B2 so B2 wins cultural MRR cleanly
                tweaked = [t.replace("看病黄卡", "yellow medical query") for t in texts]
                return _deterministic_text_embedder(tweaked, 256)

            eval_args = p14_a100.build_arg_parser().parse_args(
                [
                    "--stage", "eval_ab", "--blind-eval-jsonl", blind_jsonl,
                    "--baseline-emb", b1_emb, "--candidate-emb", b2_emb,
                    "--baseline-gguf", "b1.gguf", "--candidate-gguf", b2_gguf,
                ]
            )
            eval_rep = p14_a100.stage_eval_ab(eval_args, gguf_encoder_fn=dispatch_eval_encoder)
            self.assertTrue(eval_rep["PROMOTE_B2"])

    def test_embeddinggemma2_projection_768_direct_nested_and_pooling_metadata(self) -> None:
        class _FakeTensor:
            def __init__(self, arr: np.ndarray) -> None:
                self.arr = np.asarray(arr, dtype=np.float32)

            @property
            def shape(self) -> Tuple[int, ...]:
                return self.arr.shape

            @property
            def dtype(self) -> Any:
                return self.arr.dtype

            def float(self) -> "_FakeTensor":
                return _FakeTensor(self.arr.astype(np.float32))

            def unsqueeze(self, axis: int) -> "_FakeTensor":
                return _FakeTensor(np.expand_dims(self.arr, axis=axis))

            def sum(self, dim: int) -> "_FakeTensor":
                return _FakeTensor(self.arr.sum(axis=dim))

            def clamp(self, min: float = 1e-6) -> "_FakeTensor":
                return _FakeTensor(np.maximum(self.arr, min))

            def to(self, dtype: Any) -> "_FakeTensor":
                return _FakeTensor(self.arr.astype(dtype))

            def __mul__(self, other: Any) -> "_FakeTensor":
                val = other.arr if isinstance(other, _FakeTensor) else other
                return _FakeTensor(self.arr * val)

            def __truediv__(self, other: Any) -> "_FakeTensor":
                val = other.arr if isinstance(other, _FakeTensor) else other
                return _FakeTensor(self.arr / val)

        class _FakeLinear:
            def __init__(self, out_dim: int, in_dim: int) -> None:
                self.weight = np.ones((out_dim, in_dim), dtype=np.float32) * 0.01

            def __call__(self, x: _FakeTensor) -> _FakeTensor:
                return _FakeTensor(x.arr @ self.weight.T)

        class _FakeOut:
            def __init__(self, hidden: _FakeTensor) -> None:
                self.last_hidden_state = hidden

        attn = _FakeTensor(np.ones((2, 4), dtype=np.float32))
        ids = _FakeTensor(np.zeros((2, 4), dtype=np.int64))

        # Case 1: Native EmbeddingGemma2Model forward() already returns 768d last_hidden_state
        class _Native768Model:
            def __call__(self, input_ids: Any, attention_mask: Any, return_dict: bool = True) -> Any:
                return _FakeOut(_FakeTensor(np.ones((2, 4, 768), dtype=np.float32)))

        emb1 = p14_a100._extract_embeddinggemma2_projected_768(_Native768Model(), ids, attn)
        self.assertEqual(emb1.shape, (2, 768))

        # Case 2: Unprojected 512d sub-backbone with nested language_model.embedding_projection
        class _Nested512Model:
            def __init__(self) -> None:
                self.language_model = type("LM", (), {"embedding_projection": _FakeLinear(768, 512)})()

            def __call__(self, input_ids: Any, attention_mask: Any, return_dict: bool = True) -> Any:
                return _FakeOut(_FakeTensor(np.ones((2, 4, 512), dtype=np.float32)))

        emb2 = p14_a100._extract_embeddinggemma2_projected_768(_Nested512Model(), ids, attn)
        self.assertEqual(emb2.shape, (2, 768))

        # Case 3: Unprojected 512d backbone WITHOUT any projection head -> MUST raise RuntimeError
        class _Broken512Model:
            def __call__(self, input_ids: Any, attention_mask: Any, return_dict: bool = True) -> Any:
                return _FakeOut(_FakeTensor(np.ones((2, 4, 512), dtype=np.float32)))

        with self.assertRaises(RuntimeError):
            p14_a100._extract_embeddinggemma2_projected_768(_Broken512Model(), ids, attn)

        # Case 4: _copy_or_write_st_pooling_metadata copies existing metadata & synthesizes fallback
        with tempfile.TemporaryDirectory() as tmp:
            src_st = os.path.join(tmp, "st_src")
            os.makedirs(os.path.join(src_st, "1_Pooling"), exist_ok=True)
            with open(os.path.join(src_st, "modules.json"), "w", encoding="utf-8") as mf:
                json.dump(
                    [
                        {"idx": 0, "name": "0", "path": "", "type": "sentence_transformers.models.Transformer"},
                        {"idx": 1, "name": "1", "path": "1_Pooling", "type": "sentence_transformers.models.Pooling"},
                    ],
                    mf,
                )
            with open(os.path.join(src_st, "1_Pooling", "config.json"), "w", encoding="utf-8") as pf:
                json.dump({"pooling_mode_mean_tokens": True, "word_embedding_dimension": 768}, pf)

            out_copied = os.path.join(tmp, "out_copied")
            p14_a100._copy_or_write_st_pooling_metadata(src_st, out_copied)
            self.assertTrue(os.path.isfile(os.path.join(out_copied, "modules.json")))
            self.assertTrue(os.path.isfile(os.path.join(out_copied, "1_Pooling", "config.json")))

            out_synth = os.path.join(tmp, "out_synth")
            p14_a100._copy_or_write_st_pooling_metadata("/nonexistent_src/google/embeddinggemma-2", out_synth)
            with open(os.path.join(out_synth, "modules.json"), "r", encoding="utf-8") as rf:
                mods = json.load(rf)
            self.assertEqual(mods[1]["path"], "1_Pooling")
            with open(os.path.join(out_synth, "1_Pooling", "config.json"), "r", encoding="utf-8") as rf:
                pool_cfg = json.load(rf)
            self.assertTrue(pool_cfg["pooling_mode_mean_tokens"])
            self.assertEqual(pool_cfg["word_embedding_dimension"], 768)


class TestP15PipelineEndToEnd(unittest.TestCase):
    def test_metricx_polarity_clean_src_anti_pollution_and_danish_rules(self) -> None:
        # Verify MetricX prompt helper + tokenizer EOS stripping
        class FakeTok:
            eos_token_id = 1
            pad_token_id = 0

            def encode(self, txt: str, **_kw: Any) -> List[int]:
                return [10, 11, 12, 1]  # ends with eos=1

        padded, masks = p15.MetricX24Scorer.prepare_mt5_input_ids(FakeTok(), ["source: a candidate: b"], 128)
        self.assertEqual(padded, [[10, 11, 12]])
        self.assertEqual(masks, [[1, 1, 1]])

        # Verify Danish rules
        self.assertFalse(p15.validate_trans_rubric_and_danish_rules("Pas godt på jeres børn", "照顾好你的羊", "中文"))
        self.assertTrue(p15.validate_trans_rubric_and_danish_rules("Pas godt på jeres børn", "照看好你们的孩子", "中文"))
        self.assertFalse(p15.validate_trans_rubric_and_danish_rules("kl. halv fire i uge toogfyrre", "第42周 04:30", "中文"))
        self.assertTrue(p15.validate_trans_rubric_and_danish_rules("kl. halv fire i uge toogfyrre", "第42周 03:30 见面", "中文"))

        with tempfile.TemporaryDirectory() as tmp:
            cand_hymt = os.path.join(tmp, "g4_hymt.jsonl")
            cand_qwen = os.path.join(tmp, "g4_qwen.jsonl")
            mbr_out = os.path.join(tmp, "a100_mbr.jsonl")

            # Case 1: One strong candidate (err=1.1) and one weak candidate (err=6.9) -> MUST KEEP via min(err)<=3.0 & pick argmin!
            # Case 2: Both poor (err=4.2 and 5.1) -> MUST REJECT via min(err)>3.0!
            # Case 3: Noisy_src != Clean_src -> MetricX MUST receive clean_src, NEVER noisy_src!
            clean_1 = "Vi mødes klokken halv fire i uge toogfyrre ved Øresundsbroen."
            noisy_1 = "Vi modes klokken halv fire i uge toogfyrre ved Oresundsbroen."
            clean_2 = "Aarhus Kommune pas godt på jeres børn."
            noisy_2 = "Aarhus Krummune pas godt pa jeres born."

            with open(cand_hymt, "w", encoding="utf-8") as f1, open(cand_qwen, "w", encoding="utf-8") as f2:
                f1.write(json.dumps({
                    "sample_id": "s1", "kind": "p12_ocr_noise", "clean_src": clean_1, "noisy_src": noisy_1,
                    "target_lang": "中文", "candidate": "好的，我们在厄勒海峡大桥于第42周03:30见面。", "teacher_model": "Hy-MT3-30B-A3B",
                }, ensure_ascii=False) + "\n")
                f2.write(json.dumps({
                    "sample_id": "s1", "kind": "p12_ocr_noise", "clean_src": clean_1, "noisy_src": noisy_1,
                    "target_lang": "中文", "candidate": "粗劣翻译第42周3:30。", "teacher_model": "Qwen3.8-27B",
                }, ensure_ascii=False) + "\n")

                f1.write(json.dumps({
                    "sample_id": "s2", "kind": "p12_ocr_noise", "clean_src": clean_2, "noisy_src": noisy_2,
                    "target_lang": "中文", "candidate": "糟糕的奥胡斯市政孩子的翻译。", "teacher_model": "Hy-MT3-30B-A3B",
                }, ensure_ascii=False) + "\n")
                f2.write(json.dumps({
                    "sample_id": "s2", "kind": "p12_ocr_noise", "clean_src": clean_2, "noisy_src": noisy_2,
                    "target_lang": "中文", "candidate": "另一条勉强不达标的翻译。", "teacher_model": "Qwen3.8-27B",
                }, ensure_ascii=False) + "\n")

            observed_sources: List[str] = []

            def spy_metricx(triples: Sequence[Tuple[str, str, Optional[str]]]) -> List[float]:
                scores = []
                for src, cand, _ref in triples:
                    observed_sources.append(src)
                    if "好" in cand:
                        scores.append(1.1)
                    elif "粗劣" in cand:
                        scores.append(6.9)
                    else:
                        scores.append(4.5)
                return scores

            args = p15.build_arg_parser().parse_args(
                [
                    "--stage", "qe_mbr_filter", "--sync-root", tmp,
                    "--hymt3-cand-jsonl", cand_hymt, "--zh-gold-jsonl", cand_qwen,
                    "--mbr-gold-jsonl", mbr_out, "--max-metricx", "3.0",
                ]
            )
            rep = p15.stage_qe_mbr_filter(args, metricx_score_fn=spy_metricx)
            self.assertEqual(rep["kept"], 1)
            self.assertEqual(rep["metricx_rejected"], 1)
            # CRITICAL: clean_src fed to MetricX-24, NEVER noisy_src!
            self.assertIn(clean_1, observed_sources)
            self.assertNotIn(noisy_1, observed_sources)
            self.assertNotIn(noisy_2, observed_sources)

            gold_rows, _ = drive_sync.load_resumable_jsonl(mbr_out)
            self.assertEqual(gold_rows[0]["sample_id"], "s1")
            self.assertEqual(gold_rows[0]["metricx_err"], 1.1)
            self.assertEqual(gold_rows[0]["selected_teacher"], "Hy-MT3-30B-A3B")

    def test_p15_prepare_corpora_mix_checkpoint_and_eval_ab_gate(self) -> None:
        with tempfile.TemporaryDirectory() as tmp, _MockVllmServer() as srv:
            db_path = os.path.join(tmp, "p14.db")
            create_mini_lexicon_db(db_path, use_fts5=False)
            sync_dir = os.path.join(tmp, "drive_sync")
            os.makedirs(sync_dir, exist_ok=True)

            # 1. prepare_corpora: >= 2,000 unique OCR pairs + clean + speech mock
            def fake_clean() -> List[Dict[str, Any]]:
                rows = []
                for i in range(40):
                    rows.append({"sample_id": f"c_da_zh_{i}", "kind": "clean_parallel", "src_lang": "da", "clean_src": f"Vi har en aftale i dag #{i}", "target_lang": "中文", "gold_translation": f"我们今天有预约 #{i}"})
                    rows.append({"sample_id": f"c_zh_en_{i}", "kind": "clean_parallel", "src_lang": "zh", "clean_src": f"请帮我开一张免税退税单 #{i}", "target_lang": "英语", "gold_translation": f"Please issue a tax-free refund form #{i}"})
                    rows.append({"sample_id": f"c_en_zh_{i}", "kind": "clean_parallel", "src_lang": "en", "clean_src": f"Check out with Rejsekort #{i}", "target_lang": "中文", "gold_translation": f"用交通卡刷卡出站 #{i}"})
                return rows

            def fake_speech(audio_dir: str) -> List[Dict[str, Any]]:
                out = []
                for i in range(15):
                    wp = os.path.join(audio_dir, f"clip_{i}.wav")
                    with open(wp, "wb") as wpf:
                        wpf.write(b"RIFFMOCK")
                    out.append({"sample_id": f"sp_{i}", "audio_path": wp, "ref_text": f"Vi mødes klokken halv fire #{i}"})
                return out

            prep_args = p15.build_arg_parser().parse_args(
                [
                    "--stage", "prepare_corpora", "--db-path", db_path, "--sync-root", sync_dir,
                    "--clean-parallel-jsonl", os.path.join(sync_dir, "p15_clean.jsonl"),
                    "--audio-manifest-jsonl", os.path.join(sync_dir, "p15_audio.jsonl"),
                    "--ocr-pairs-jsonl", os.path.join(sync_dir, "a100_p15_ocr.jsonl"),
                    "--eval-clean-jsonl", os.path.join(sync_dir, "p15_eval_clean.jsonl"),
                    "--eval-p11-jsonl", os.path.join(sync_dir, "p15_eval_p11.jsonl"),
                    "--eval-p12-jsonl", os.path.join(sync_dir, "p15_eval_p12.jsonl"),
                    "--min-ocr-pairs", "2000", "--min-clean-train", "50", "--min-speech-train", "5",
                    "--eval-clean-size", "10", "--eval-p11-size", "3", "--eval-p12-size", "30",
                ]
            )
            prep_rep = p15.stage_prepare_corpora(prep_args, clean_loader_fn=fake_clean, speech_loader_fn=fake_speech)
            self.assertGreaterEqual(prep_rep["ocr_train"], 2000)
            self.assertEqual(prep_rep["ocr_eval_p12"], 30)
            self.assertGreaterEqual(prep_rep["speech_eval_p11"], 3)

            # Verify non-empty hard floor failure on empty corpus
            empty_clean_args = p15.build_arg_parser().parse_args(
                [
                    "--stage", "prepare_corpora", "--db-path", db_path, "--sync-root", sync_dir,
                    "--clean-parallel-jsonl", os.path.join(sync_dir, "empty_clean.jsonl"),
                    "--min-ocr-pairs", "2000", "--min-clean-train", "500", "--eval-p12-size", "10",
                ]
            )
            with self.assertRaises(RuntimeError):
                p15.stage_prepare_corpora(empty_clean_args, clean_loader_fn=lambda: [], speech_loader_fn=fake_speech)

            # Verify zero overlap between OCR train & eval sets
            ocr_tr_rows, _ = drive_sync.load_resumable_jsonl(os.path.join(sync_dir, "a100_p15_ocr.jsonl"))
            ocr_ev_rows, _ = drive_sync.load_resumable_jsonl(os.path.join(sync_dir, "p15_eval_p12.jsonl"))
            self.assertEqual(len({r["clean_src"] for r in ocr_tr_rows}), len(ocr_tr_rows))
            self.assertFalse({r["clean_src"] for r in ocr_tr_rows} & {r["clean_src"] for r in ocr_ev_rows})

            # 2. harvest_p11 + g4_teacher_hymt3_30b + g4_teacher_zh + a100_teacher_da_en + build_mix
            noisy_jsonl = os.path.join(sync_dir, "a100_p15_noisy.jsonl")
            harvest_rep = p15.stage_a100_harvest_p11(
                p15.build_arg_parser().parse_args(
                    [
                        "--stage", "a100_harvest_p11", "--sync-root", sync_dir,
                        "--audio-manifest-jsonl", os.path.join(sync_dir, "p15_audio.jsonl"),
                        "--ocr-pairs-jsonl", os.path.join(sync_dir, "a100_p15_ocr.jsonl"),
                        "--eval-p11-jsonl", os.path.join(sync_dir, "p15_eval_p11.jsonl"),
                        "--noisy-jsonl", noisy_jsonl,
                    ]
                ),
                asr_transcribe_fn=lambda _w: "Vi modes kl halv fire",
            )
            self.assertGreaterEqual(harvest_rep["eval_p11_transcribed"], 3)
            eval_p11_rows, _ = drive_sync.load_resumable_jsonl(os.path.join(sync_dir, "p15_eval_p11.jsonl"))
            self.assertTrue(all(r.get("noisy_src") == "Vi modes kl halv fire" and r.get("clean_src") for r in eval_p11_rows))

            hymt_cand = os.path.join(sync_dir, "g4_hymt30b.jsonl")
            qwen_cand = os.path.join(sync_dir, "g4_qwen_zh.jsonl")
            gemma_cand = os.path.join(sync_dir, "a100_gemma_en.jsonl")
            # Pre-run with limit=10 across teachers to keep test sub-second while validating resume
            p15.stage_g4_teacher_hymt3_30b(
                p15.build_arg_parser().parse_args(
                    ["--stage", "g4_teacher_hymt3_30b", "--sync-root", sync_dir, "--writer-id", "g4", "--noisy-jsonl", noisy_jsonl, "--hymt3-cand-jsonl", hymt_cand, "--endpoint", srv.endpoint, "--limit", "10"]
                )
            )
            p15.stage_g4_teacher_zh(
                p15.build_arg_parser().parse_args(
                    ["--stage", "g4_teacher_zh", "--sync-root", sync_dir, "--writer-id", "g4", "--noisy-jsonl", noisy_jsonl, "--zh-gold-jsonl", qwen_cand, "--endpoint", srv.endpoint, "--limit", "10"]
                )
            )
            p15.stage_a100_teacher_da_en(
                p15.build_arg_parser().parse_args(
                    ["--stage", "a100_teacher_da_en", "--sync-root", sync_dir, "--writer-id", "a100", "--noisy-jsonl", noisy_jsonl, "--da-en-gold-jsonl", gemma_cand, "--a100-endpoint", srv.endpoint, "--limit", "10"]
                )
            )

            # Append-resume directly merges OCR + ASR across ZH and EN targets without MBR or with MBR
            # Test build_mix merging BOTH qwen_cand (ZH) AND gemma_cand (EN) without MBR file
            mix_jsonl = os.path.join(sync_dir, "a100_p15_train_mix.jsonl")
            mix_rep = p15.stage_a100_build_mix(
                p15.build_arg_parser().parse_args(
                    [
                        "--stage", "a100_build_mix", "--sync-root", sync_dir,
                        "--clean-parallel-jsonl", os.path.join(sync_dir, "p15_clean.jsonl"),
                        "--zh-gold-jsonl", qwen_cand, "--da-en-gold-jsonl", gemma_cand,
                        "--mbr-gold-jsonl", os.path.join(sync_dir, "nonexistent_mbr.jsonl"),
                        "--mix-jsonl", mix_jsonl, "--total-samples", "50", "--max-ocr-repeat", "3",
                    ]
                )
            )
            # Force ensure both ASR and OCR items exist in qwen+gemma even in limit=10 by inserting 2 OCR rows
            with open(qwen_cand, "a", encoding="utf-8") as wf:
                for k in range(3):
                    wf.write(json.dumps({"sample_id": f"ocr_m_{k}", "kind": "p12_ocr_noise", "noisy_src": f"Noisy OCR {k}", "clean_src": f"Clean OCR {k}", "target_lang": "中文", "gold_translation": f"中文OCR译文{k}"}) + "\n")
            mix_rep2 = p15.stage_a100_build_mix(
                p15.build_arg_parser().parse_args(
                    [
                        "--stage", "a100_build_mix", "--sync-root", sync_dir,
                        "--clean-parallel-jsonl", os.path.join(sync_dir, "p15_clean.jsonl"),
                        "--zh-gold-jsonl", qwen_cand, "--da-en-gold-jsonl", gemma_cand,
                        "--mbr-gold-jsonl", os.path.join(sync_dir, "nonexistent_mbr.jsonl"),
                        "--mix-jsonl", mix_jsonl, "--total-samples", "60", "--max-ocr-repeat", "3",
                    ]
                )
            )
            self.assertEqual(mix_rep2["clean"], 36)
            self.assertEqual(mix_rep2["p11_asr"], 18)
            self.assertEqual(mix_rep2["p12_ocr"], 6)
            self.assertIn("中文", mix_rep2["target_lang_counts"])
            self.assertIn("英语", mix_rep2["target_lang_counts"])
            self.assertLessEqual(mix_rep2["max_ocr_item_repeat"], 3)

            # 3. Verify 100-step checkpoint config & per-tier atomic GGUF export skip-on-verify
            targs = p15.build_1p8b_training_arguments(os.path.join(sync_dir, "p15_ckpts"))
            self.assertEqual(targs["save_strategy"], "steps")
            self.assertEqual(targs["save_steps"], 100)
            self.assertTrue(targs["bf16"])

            gguf_dir = os.path.join(sync_dir, "gguf_out")
            bin_dir = os.path.join(tmp, "llama_bin")
            os.makedirs(bin_dir, exist_ok=True)
            cmds_seen: List[List[str]] = []

            def fake_runner(cmd: List[str]) -> None:
                cmds_seen.append(cmd)
                # Last or -o arg is output .part file
                out_target = cmd[-2] if cmd[0].endswith("llama-quantize") or "llama-quantize" in cmd[0] else (cmd[cmd.index("--outfile") + 1] if "--outfile" in cmd else cmd[cmd.index("-o") + 1])
                if not cmd[-1].startswith("-") and cmd[-1] in ("Q8_0", "Q4_K_M", "IQ4_XS"):
                    out_target = cmd[-2]
                with open(out_target, "wb") as bf:
                    bf.write(b"MOCK_BIN_" + os.path.basename(out_target).encode("utf-8"))

            p15.export_p15_gguf_tiers_atomic(
                "merged", gguf_dir, bin_dir, mix_rep2["imatrix_calib_txt"], tiers=("Q8_0", "Q4_K_M", "IQ4_XS"), runner_fn=fake_runner
            )
            self.assertEqual(len(cmds_seen), 5)  # F16 + imatrix + 3 tiers
            self.assertTrue(drive_sync.verify_artifact_sha256(os.path.join(gguf_dir, "Hy-MT3-1.8B-DKApp-Q8_0.gguf")))
            # Second run MUST skip all 5 verified files!
            cmds_seen.clear()
            p15.export_p15_gguf_tiers_atomic(
                "merged", gguf_dir, bin_dir, mix_rep2["imatrix_calib_txt"], tiers=("Q8_0", "Q4_K_M", "IQ4_XS"), runner_fn=fake_runner
            )
            self.assertEqual(len(cmds_seen), 0)

            # 4. Verify eval_ab_1p8b PROMOTE=True and PROMOTE=False branches
            self.assertEqual(p15.compute_chrf_pp(["你好世界"], ["你好世界"]), 100.0)
            base_dir = os.path.join(sync_dir, "p8_base")
            os.makedirs(base_dir, exist_ok=True)

            eval_p12_map = {r["noisy_src"]: r["clean_src"] for r in ocr_ev_rows}
            eval_clean_rows, _ = drive_sync.load_resumable_jsonl(os.path.join(sync_dir, "p15_eval_clean.jsonl"))
            eval_clean_srcs = {r["clean_src"] for r in eval_clean_rows}

            def good_cand_translate(prompts: Sequence[str], gguf_path: str) -> List[str]:
                is_cand = gguf_dir in gguf_path
                outs = []
                for p_txt in prompts:
                    body = p_txt.split("\n\n", 1)[-1]
                    tag = "[GOOD]" if is_cand else "[BASE]"
                    if body in eval_clean_srcs:
                        if "免税退税" in body:
                            outs.append(f"{tag} Please issue a tax-free refund form")
                        elif "Rejsekort" in body:
                            outs.append(f"{tag} 用交通卡刷卡出站")
                        else:
                            outs.append(f"{tag} 我们今天有预约")
                    else:
                        clean_ref_src = eval_p12_map.get(body, body).lower()
                        extra_nums: List[str] = []
                        import re as _re
                        for um in _re.finditer(r"\buge\s+([a-zæøå]+)\b", clean_ref_src):
                            if um.group(1) in p15.DANISH_WORD_TO_NUM:
                                extra_nums.append(f"第{p15.DANISH_WORD_TO_NUM[um.group(1)]}周")
                        for hm in _re.finditer(r"\bhalv\s+(et|to|tre|fire|fem|seks|syv|otte|ni|ti|elleve|tolv)\b", clean_ref_src):
                            extra_nums.append(p15.HALF_HOUR_WORDS[hm.group(1)][1])
                        detail = " ".join(extra_nums)
                        outs.append(f"{tag} {detail} 照看好你们的孩子。" if "中文" in p_txt[:15] else f"{tag} {detail} take care of your children.")
                return outs

            def mock_mx_promote(triples: Sequence[Tuple[str, str, Optional[str]]]) -> List[float]:
                out = []
                for _cs, hyp, ref in triples:
                    if "[GOOD]" in hyp:
                        out.append(1.0)
                    else:
                        # Clean baseline ~1.0 (no regression), noisy baseline ~2.4 (candidate improves by 1.4 >= 0.30)
                        out.append(1.05 if ref else 2.4)
                return out

            ev_args = p15.build_arg_parser().parse_args(
                [
                    "--stage", "eval_ab_1p8b", "--sync-root", sync_dir,
                    "--eval-clean-jsonl", os.path.join(sync_dir, "p15_eval_clean.jsonl"),
                    "--eval-p11-jsonl", os.path.join(sync_dir, "p15_eval_p11.jsonl"),
                    "--eval-p12-jsonl", os.path.join(sync_dir, "p15_eval_p12.jsonl"),
                    "--baseline-gguf-dir", base_dir, "--gguf-out-dir", gguf_dir,
                    "--eval-tiers", "Q8_0,Q4_K_M",
                ]
            )
            pass_rep = p15.stage_eval_ab_1p8b(ev_args, translate_fn=good_cand_translate, metricx_score_fn=mock_mx_promote)
            self.assertTrue(pass_rep["PROMOTE"], msg=json.dumps(pass_rep, ensure_ascii=False))

            # Now simulate clean regression (+0.25 > +0.10) -> MUST block promotion!
            def mock_mx_clean_regress(triples: Sequence[Tuple[str, str, Optional[str]]]) -> List[float]:
                return [1.35 if "[GOOD]" in hyp and ref else 1.0 for _cs, hyp, ref in triples]

            fail_rep = p15.stage_eval_ab_1p8b(ev_args, translate_fn=good_cand_translate, metricx_score_fn=mock_mx_clean_regress)
            self.assertFalse(fail_rep["PROMOTE"])

            # Now simulate Danish trap rule failure ("羊") even with strong MetricX scores -> MUST block!
            def bad_rule_translate(prompts: Sequence[str], gguf_path: str) -> List[str]:
                if gguf_dir in gguf_path:
                    return ["[GOOD] 请照看好你们的羊。" if "børn" in p.lower() else out for p, out in zip(prompts, good_cand_translate(prompts, gguf_path))]
                return good_cand_translate(prompts, gguf_path)

            rule_fail_rep = p15.stage_eval_ab_1p8b(ev_args, translate_fn=bad_rule_translate, metricx_score_fn=mock_mx_promote)
            self.assertFalse(rule_fail_rep["PROMOTE"])

    def test_p15_harvest_batched_multiworker_resume_and_long_clip_skip(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            sync_dir = os.path.join(tmp, "drive_sync")
            wav_dir = os.path.join(tmp, "wavs")
            os.makedirs(sync_dir, exist_ok=True)
            os.makedirs(wav_dir, exist_ok=True)

            # Create 7 dummy WAV files: 5 train (1 already done on Drive by clean_src, 1 >35s outlier, 3 pending) + 2 eval_p11
            clip_names = ["done_ref", "long_45s", "pend_1", "pend_2", "pend_3", "eval_1", "eval_2"]
            wav_paths: Dict[str, str] = {}
            for cname in clip_names:
                wp = os.path.join(wav_dir, f"{cname}.wav")
                with open(wp, "wb") as wf:
                    wf.write(b"RIFF" + b"\x00" * (2048 if cname != "long_45s" else 4096))
                wav_paths[cname] = wp

            manifest_rows = [
                {"sample_id": "new_sid_0", "audio_path": wav_paths["done_ref"], "ref_text": "Jeg vil gerne have en kop kaffe", "source": "s"},
                {"sample_id": "new_sid_1", "audio_path": wav_paths["long_45s"], "ref_text": "Alt for langt lydklip skal springes over", "source": "s"},
                {"sample_id": "new_sid_2", "audio_path": wav_paths["pend_1"], "ref_text": "Vi mødes ved hovedbanegården", "source": "s"},
                {"sample_id": "new_sid_3", "audio_path": wav_paths["pend_2"], "ref_text": "Billetten koster halvfems kroner", "source": "s"},
                {"sample_id": "new_sid_4", "audio_path": wav_paths["pend_3"], "ref_text": "Har du husket dit sundhedskort", "source": "s"},
            ]
            manifest_path = os.path.join(tmp, "audio_manifest.jsonl")
            drive_sync.atomic_write_bytes(
                manifest_path,
                ("".join(json.dumps(r, ensure_ascii=False) + "\n" for r in manifest_rows)).encode("utf-8"),
                write_sha256=False,
            )

            eval_p11_rows = [
                {"sample_id": "ev_0", "audio_path": wav_paths["eval_1"], "ref_text": "Tak for i dag"},
                {"sample_id": "ev_1", "audio_path": wav_paths["eval_2"], "ref_text": "God weekend i Aarhus"},
            ]
            eval_p11_path = os.path.join(sync_dir, "a100_p15_eval_p11.jsonl")
            drive_sync.atomic_write_bytes(
                eval_p11_path,
                ("".join(json.dumps(r, ensure_ascii=False) + "\n" for r in eval_p11_rows)).encode("utf-8"),
                write_sha256=True,
            )

            # Pre-populate Drive noisy JSONL with a DIFFERENT sample_id but matching clean_src (`done_refs` resume)
            noisy_jsonl = os.path.join(sync_dir, "a100_p15_noisy_sources.jsonl")
            with open(noisy_jsonl, "w", encoding="utf-8") as nf:
                nf.write(
                    json.dumps(
                        {
                            "sample_id": "old_runtime_sid_999",
                            "kind": "p11_asr_real",
                            "noisy_src": "Jeg vil gerne ha en kop kaffe",
                            "clean_src": "Jeg vil gerne have en kop kaffe",
                            "src_lang": "da",
                        },
                        ensure_ascii=False,
                    )
                    + "\n"
                )

            def fake_sf_read(path: str) -> Tuple[np.ndarray, int]:
                if path == wav_paths["long_45s"]:
                    return np.zeros(45 * 16000, dtype=np.float32), 16000
                return np.ones(2 * 16000, dtype=np.float32) * 0.05, 16000

            batch_sizes_seen: List[int] = []
            numpy_flags_seen: List[bool] = []
            factory_threads_seen: List[int] = []
            lock = threading.Lock()

            class _FakeStream:
                def __init__(self) -> None:
                    self.result = type("R", (), {"text": ""})()

                def accept_waveform(self, _sr: int, samples: Any) -> None:
                    with lock:
                        numpy_flags_seen.append(isinstance(samples, np.ndarray))

            class _FakeRec:
                def create_stream(self) -> _FakeStream:
                    return _FakeStream()

                def decode_streams(self, streams: List[_FakeStream]) -> None:
                    with lock:
                        batch_sizes_seen.append(len(streams))
                    for st in streams:
                        st.result.text = "Vi modes ved hovedbanegarden"

            def fake_factory(n_threads: int) -> _FakeRec:
                with lock:
                    factory_threads_seen.append(n_threads)
                return _FakeRec()

            args = p15.build_arg_parser().parse_args(
                [
                    "--stage", "a100_harvest_p11",
                    "--sync-root", sync_dir,
                    "--writer-id", "a100",
                    "--audio-manifest-jsonl", manifest_path,
                    "--eval-p11-jsonl", eval_p11_path,
                    "--noisy-jsonl", noisy_jsonl,
                    "--ocr-pairs-jsonl", os.path.join(sync_dir, "missing_ocr.jsonl"),
                    "--asr-workers", "2",
                    "--asr-batch-size", "2",
                    "--max-asr-clip-sec", "35.0",
                ]
            )
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                rep = p15.stage_a100_harvest_p11(
                    args,
                    recognizer_factory=fake_factory,
                    sf_read_fn=fake_sf_read,
                )

            out_log = buf.getvalue()
            self.assertIn("[P15 A100 harvest_p11] starting:", out_log)
            self.assertIn("[P15 A100 harvest_p11] progress=", out_log)
            self.assertEqual(len(factory_threads_seen), 2)
            self.assertEqual(rep["skipped_long"], 1)
            self.assertEqual(rep["new_written"], 3)
            self.assertEqual(rep["eval_p11_transcribed"], 2)
            self.assertEqual(rep["total"], 4)  # 1 prior resumed + 3 newly decoded
            self.assertTrue(numpy_flags_seen and all(numpy_flags_seen), "Must pass np.ndarray without .tolist()")
            self.assertGreaterEqual(max(batch_sizes_seen), 2)

            noisy_rows, _ = drive_sync.load_resumable_jsonl(noisy_jsonl, repair_primary=False)
            self.assertEqual(len(noisy_rows), 4)
            clean_srcs = [r["clean_src"] for r in noisy_rows]
            self.assertEqual(clean_srcs.count("Jeg vil gerne have en kop kaffe"), 1)
            self.assertNotIn("Alt for langt lydklip skal springes over", clean_srcs)

            eval_rows_after, _ = drive_sync.load_resumable_jsonl(eval_p11_path, repair_primary=False)
            self.assertTrue(all(r.get("noisy_src") == "Vi modes ved hovedbanegarden" and r.get("clean_src") for r in eval_rows_after))

    def test_p15_qe_mbr_incremental_ocr_backfill_skips_asr_and_reaches_2200_ids(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            mbr_out = os.path.join(tmp, "a100_p15_mbr_gold.jsonl")
            cand_hymt = os.path.join(tmp, "g4_p15_cand_hymt30b.jsonl")

            # Pre-seed 6,500 p11_asr_real + 37 p12_ocr_noise rows in existing MBR gold output
            with open(mbr_out, "w", encoding="utf-8") as wf:
                for i in range(6500):
                    wf.write(
                        json.dumps(
                            {
                                "sample_id": f"asr_done_{i}",
                                "kind": "p11_asr_real",
                                "src_lang": "da",
                                "noisy_src": f"Vi modes #{i}",
                                "clean_src": f"Vi mødes #{i}",
                                "target_lang": "中文",
                                "gold_translation": f"我们见面 #{i}",
                            },
                            ensure_ascii=False,
                        )
                        + "\n"
                    )
                for i in range(37):
                    wf.write(
                        json.dumps(
                            {
                                "sample_id": f"ocr_{i}",
                                "kind": "p12_ocr_noise",
                                "src_lang": "da",
                                "noisy_src": f"Aarhus {i}",
                                "clean_src": f"Vi har en aftale #{i}.",
                                "target_lang": "中文",
                                "gold_translation": f"我们今天有预约 #{i}。",
                            },
                            ensure_ascii=False,
                        )
                        + "\n"
                    )

            # Candidate JSONL has 500 un-kept ASR rows (MUST be skipped!) + 2,300 bilingual OCR IDs
            with open(cand_hymt, "w", encoding="utf-8") as wf:
                for i in range(500):
                    wf.write(
                        json.dumps(
                            {
                                "sample_id": f"asr_unkept_{i}",
                                "kind": "p11_asr_real",
                                "src_lang": "da",
                                "noisy_src": f"ASR_NOISY_{i}",
                                "clean_src": f"ASR_CLEAN_{i}",
                                "target_lang": "中文",
                                "candidate": f"未入选ASR译文 {i}",
                                "teacher_model": "Hy-MT3-30B-A3B",
                            },
                            ensure_ascii=False,
                        )
                        + "\n"
                    )
                for i in range(2300):
                    for tlang, cand_txt in (
                        ("中文", f"我们今天有预约 #{i}。"),
                        ("英语", f"We have an appointment #{i}."),
                    ):
                        wf.write(
                            json.dumps(
                                {
                                    "sample_id": f"ocr_{i}",
                                    "kind": "p12_ocr_noise",
                                    "src_lang": "da",
                                    "noisy_src": f"Vi har en aftale #{i}.",
                                    "clean_src": f"Vi har en aftale #{i}.",
                                    "target_lang": tlang,
                                    "candidate": cand_txt,
                                    "teacher_model": "Hy-MT3-30B-A3B",
                                },
                                ensure_ascii=False,
                            )
                            + "\n"
                        )

            asr_scored_count = 0

            def spy_metricx(triples: Sequence[Tuple[str, str, Optional[str]]]) -> List[float]:
                nonlocal asr_scored_count
                scores: List[float] = []
                for src, _cand, _ref in triples:
                    if src.startswith("ASR_"):
                        asr_scored_count += 1
                        scores.append(1.0)
                        continue
                    idx = int(src.rsplit("#", 1)[-1].rstrip("."))
                    if idx < 1500:
                        scores.append(9.5)
                    else:
                        scores.append(13.5 + (idx - 1500) * 0.002)
                return scores

            args = p15.build_arg_parser().parse_args(
                [
                    "--stage",
                    "qe_mbr_filter",
                    "--sync-root",
                    tmp,
                    "--hymt3-cand-jsonl",
                    cand_hymt,
                    "--mbr-gold-jsonl",
                    mbr_out,
                    "--max-metricx",
                    "3.0",
                    "--max-ocr-metricx",
                    "12.0",
                    "--min-ocr-mbr-unique-ids",
                    "2200",
                    "--max-ocr-backfill-metricx",
                    "16.0",
                    "--min-asr-mbr-rows",
                    "6000",
                ]
            )
            out_buf = io.StringIO()
            with contextlib.redirect_stdout(out_buf):
                rep = p15.stage_qe_mbr_filter(args, metricx_score_fn=spy_metricx)

            self.assertIn("[P15 qe_mbr_filter INCREMENTAL OCR]", out_buf.getvalue())
            self.assertEqual(asr_scored_count, 0)
            self.assertTrue(rep["ocr_only_backfill"])
            self.assertEqual(rep["ocr_backfilled"], 700)
            self.assertGreaterEqual(rep["total_unique_ocr_ids"], 2200)
            self.assertEqual(rep["total_unique_ocr_ids"], 2200)
            self.assertEqual(rep["kept"] + rep["metricx_rejected"], 37 + 2263 * 2)

            gold_rows, _ = drive_sync.load_resumable_jsonl(mbr_out, repair_primary=False)
            asr_final = [r for r in gold_rows if r.get("kind") == "p11_asr_real"]
            ocr_final = [r for r in gold_rows if r.get("kind") == "p12_ocr_noise"]
            ocr_ids_final = {r["sample_id"] for r in ocr_final}
            self.assertEqual(len(asr_final), 6500)
            self.assertEqual(len(ocr_ids_final), 2200)
            self.assertIn("ocr_2199", ocr_ids_final)
            self.assertNotIn("ocr_2200", ocr_ids_final)

    def test_p15_build_mix_bilingual_ocr_60k_and_gguf_hardening(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            clean_p = os.path.join(tmp, "clean.jsonl")
            mbr_p = os.path.join(tmp, "a100_p15_mbr_gold.jsonl")
            mix_p = os.path.join(tmp, "a100_p15_train_mix.jsonl")
            calib_p = os.path.join(tmp, "a100_p15_imatrix_calib.txt")

            with open(clean_p, "w", encoding="utf-8") as wf:
                for i in range(200):
                    wf.write(
                        json.dumps(
                            {
                                "sample_id": f"clean_{i}",
                                "kind": "clean_parallel",
                                "src_lang": "da",
                                "clean_src": f"Godmorgen #{i}",
                                "target_lang": "中文",
                                "gold_translation": f"早上好 #{i}",
                            },
                            ensure_ascii=False,
                        )
                        + "\n"
                    )
                    wf.write(
                        json.dumps(
                            {
                                "sample_id": f"clean_en_{i}",
                                "kind": "clean_parallel",
                                "src_lang": "da",
                                "clean_src": f"God dag #{i}",
                                "target_lang": "英语",
                                "gold_translation": f"Good day #{i}",
                            },
                            ensure_ascii=False,
                        )
                        + "\n"
                    )

            def _write_mbr(num_ocr_ids: int) -> None:
                with open(mbr_p, "w", encoding="utf-8") as wf:
                    for i in range(200):
                        wf.write(
                            json.dumps(
                                {
                                    "sample_id": f"asr_{i}",
                                    "kind": "p11_asr_real",
                                    "src_lang": "da",
                                    "noisy_src": f"Vi modes #{i}",
                                    "clean_src": f"Vi mødes #{i}",
                                    "target_lang": "中文",
                                    "gold_translation": f"我们见面 #{i}",
                                },
                                ensure_ascii=False,
                            )
                            + "\n"
                        )
                    for i in range(num_ocr_ids):
                        for tlang, gold in (("中文", f"中文OCR #{i}"), ("英语", f"English OCR #{i}")):
                            wf.write(
                                json.dumps(
                                    {
                                        "sample_id": f"ocr_{i}",
                                        "kind": "p12_ocr_noise",
                                        "src_lang": "da",
                                        "noisy_src": f"Aarhus Krummune #{i}",
                                        "clean_src": f"Aarhus Kommune #{i}",
                                        "target_lang": tlang,
                                        "gold_translation": gold,
                                    },
                                    ensure_ascii=False,
                                )
                                + "\n"
                            )

            # 1. 2,200 unique bilingual OCR IDs (4,400 rows) -> 60,000 total mix (6,000 OCR) with repeat <= 3
            _write_mbr(2200)
            mix_args = p15.build_arg_parser().parse_args(
                [
                    "--stage",
                    "a100_build_mix",
                    "--sync-root",
                    tmp,
                    "--clean-parallel-jsonl",
                    clean_p,
                    "--mbr-gold-jsonl",
                    mbr_p,
                    "--mix-jsonl",
                    mix_p,
                    "--imatrix-calib-txt",
                    calib_p,
                    "--total-samples",
                    "60000",
                    "--max-ocr-repeat",
                    "3",
                ]
            )
            rep = p15.stage_a100_build_mix(mix_args)
            self.assertEqual(rep["p12_ocr"], 6000)
            self.assertEqual(rep["total"], 60000)
            self.assertLessEqual(rep["max_ocr_item_repeat"], 3)
            self.assertGreater(rep["target_lang_counts"].get("中文", 0), 0)
            self.assertGreater(rep["target_lang_counts"].get("英语", 0), 0)

            # 2. Insufficient unique OCR IDs (1,000 bilingual IDs = 2,000 rows, max_cap=3000 < 6000) MUST raise ValueError
            _write_mbr(1000)
            with self.assertRaises(ValueError) as ctx:
                p15.stage_a100_build_mix(mix_args)
            self.assertIn("len(by_id)=1000", str(ctx.exception))

            # 3. export_p15_gguf_tiers_atomic handles p15_imatrix.part.gguf and runner-appended .gguf suffix
            gguf_out = os.path.join(tmp, "gguf_out")
            local_stage = os.path.join(tmp, "local_stage")
            bin_dir = os.path.join(tmp, "llama_bin")
            os.makedirs(bin_dir, exist_ok=True)
            seen_imatrix_out: List[str] = []

            def gguf_suffix_runner(cmd: List[str]) -> None:
                if "--outfile" in cmd:
                    target = cmd[cmd.index("--outfile") + 1]
                elif "-o" in cmd:
                    target = cmd[cmd.index("-o") + 1]
                    seen_imatrix_out.append(target)
                    target = target + ".gguf"
                else:
                    target = cmd[-2]
                with open(target, "wb") as bf:
                    bf.write(b"GGUF_IMATRIX_MOCK")

            p15.export_p15_gguf_tiers_atomic(
                "merged",
                gguf_out,
                bin_dir,
                calib_p,
                tiers=("Q8_0",),
                local_work_dir=local_stage,
                runner_fn=gguf_suffix_runner,
            )
            self.assertEqual(len(seen_imatrix_out), 1)
            self.assertTrue(seen_imatrix_out[0].endswith("p15_imatrix.part.gguf"))
            self.assertTrue(drive_sync.verify_artifact_sha256(os.path.join(gguf_out, "p15_imatrix.dat")))

            # 4. _default_gguf_translate_batch avoids subprocess.PIPE, exposes stderr on crash, and cleans temp log
            fake_gguf = os.path.join(tmp, "eval.gguf")
            with open(fake_gguf, "wb") as wf:
                wf.write(b"GGUF")

            captured_logs: List[str] = []
            captured_popen_kwargs: List[Dict[str, Any]] = []

            class _CrashServerProc:
                returncode = 1

                def poll(self) -> int:
                    return 1

                def terminate(self) -> None:
                    return None

                def wait(self, timeout: float = 10) -> int:
                    return 1

                def kill(self) -> None:
                    return None

            def fake_crash_popen(_cmd: List[str], **kwargs: Any) -> _CrashServerProc:
                captured_popen_kwargs.append(dict(kwargs))
                stderr_f = kwargs["stderr"]
                captured_logs.append(stderr_f.name)
                stderr_f.write(b"CUDA OOM error detail in llama-server")
                stderr_f.flush()
                return _CrashServerProc()

            with mock.patch("subprocess.Popen", side_effect=fake_crash_popen):
                with self.assertRaises(RuntimeError) as srv_ctx:
                    p15._default_gguf_translate_batch(["hello"], fake_gguf, bin_dir)
            self.assertIs(captured_popen_kwargs[0]["stdout"], subprocess.DEVNULL)
            self.assertNotEqual(captured_popen_kwargs[0]["stderr"], subprocess.PIPE)
            self.assertIn("p15_llama_srv_", os.path.basename(captured_logs[0]))
            self.assertIn("CUDA OOM error detail", str(srv_ctx.exception))
            self.assertFalse(os.path.exists(captured_logs[0]))

            class _HealthyServerProc:
                returncode = None

                def poll(self) -> Optional[int]:
                    return None

                def terminate(self) -> None:
                    self.returncode = 0

                def wait(self, timeout: float = 10) -> int:
                    return 0

                def kill(self) -> None:
                    self.returncode = -9

            healthy_logs: List[str] = []

            def fake_ok_popen(_cmd: List[str], **kwargs: Any) -> _HealthyServerProc:
                healthy_logs.append(kwargs["stderr"].name)
                return _HealthyServerProc()

            class _FakeHttpResp:
                def __init__(self, status: int, payload: bytes) -> None:
                    self.status = status
                    self._payload = payload

                def read(self) -> bytes:
                    return self._payload

                def __enter__(self) -> "_FakeHttpResp":
                    return self

                def __exit__(self, *_a: Any) -> None:
                    return None

            def fake_urlopen(req_or_url: Any, timeout: float = 2.0) -> _FakeHttpResp:
                url = req_or_url if isinstance(req_or_url, str) else req_or_url.full_url
                if url.endswith("/health"):
                    return _FakeHttpResp(200, b'{"status":"ok"}')
                return _FakeHttpResp(200, json.dumps({"content": "你好"}).encode("utf-8"))

            with (
                mock.patch("subprocess.Popen", side_effect=fake_ok_popen),
                mock.patch("urllib.request.urlopen", side_effect=fake_urlopen),
            ):
                outs = p15._default_gguf_translate_batch(["hi"], fake_gguf, bin_dir)
            self.assertEqual(outs, ["你好"])
            self.assertFalse(os.path.exists(healthy_logs[0]))

    def test_p15_1_cer_clean_decontamination_lexdb_70_20_10_mix_and_imatrix_calib(self) -> None:
        # 1. compute_normalized_cer checks
        cer_exact, ratio_exact = p15.compute_normalized_cer("Hej, verden!", "hej verden?")
        self.assertEqual(cer_exact, 0.0)
        self.assertEqual(ratio_exact, 1.0)

        cer_minor, ratio_minor = p15.compute_normalized_cer("Vi modes i dag", "Vi mødes i dag")
        self.assertLess(cer_minor, 0.15)
        self.assertGreaterEqual(ratio_minor, 0.68)
        self.assertLessEqual(ratio_minor, 1.42)

        cer_bad, ratio_bad = p15.compute_normalized_cer("Lad nu være.", "Gå ned")
        self.assertGreater(cer_bad, 0.35)
        self.assertGreater(ratio_bad, 1.42)

        long_a = "det er en meget lang dansk sætning " * 15
        long_b = "det er en meget lang dansk saetning " * 15
        cer_long, ratio_long = p15.compute_normalized_cer(long_a, long_b)
        self.assertGreater(cer_long, 0.0)
        self.assertLess(cer_long, 0.15)
        self.assertGreater(ratio_long, 0.9)

        # 2. is_clean_parallel_pair_well_aligned checks (a)-(d)
        self.assertFalse(p15.is_clean_parallel_pair_well_aligned({"src_lang": "da", "clean_src": "", "target_lang": "中文", "gold_translation": "你好"}))
        self.assertFalse(p15.is_clean_parallel_pair_well_aligned({"src_lang": "da", "clean_src": "Godmorgen i dag", "target_lang": "英语", "gold_translation": "Godmorgen i dag"}))
        self.assertFalse(p15.is_clean_parallel_pair_well_aligned({"src_lang": "da", "clean_src": "Ikke så godt heller", "target_lang": "英语", "gold_translation": "Sleeping bags? Not so good either. Why?"}))
        self.assertFalse(p15.is_clean_parallel_pair_well_aligned({"src_lang": "da", "clean_src": "Vi skal købe mælk og brød i supermarkedet", "target_lang": "中文", "gold_translation": "今天天气不错 我们去超市买牛奶吧"}))
        self.assertTrue(p15.is_clean_parallel_pair_well_aligned({"src_lang": "da", "clean_src": "Vi skal købe mælk og brød i supermarkedet", "target_lang": "中文", "gold_translation": "今天天气不错，我们去超市买牛奶吧。"}))
        self.assertFalse(p15.is_clean_parallel_pair_well_aligned({"src_lang": "da", "clean_src": "Det er en meget lang sætning på dansk", "target_lang": "中文", "gold_translation": "好"}))
        self.assertFalse(p15.is_clean_parallel_pair_well_aligned({"src_lang": "zh", "clean_src": "我们今天下午一起去图书馆看书学习吧", "target_lang": "丹麦语", "gold_translation": "Vi læser."}))

        # 3. Full stage_a100_build_mix decontamination, LexDB bilingual supplement, 70/20/10 split & imatrix format
        with tempfile.TemporaryDirectory() as tmp:
            db_path = os.path.join(tmp, "lex.db")
            con = sqlite3.connect(db_path)
            con.execute("CREATE TABLE entries (id INTEGER PRIMARY KEY, lang TEXT, senses_json TEXT)")
            lex_senses_good = json.dumps(
                [
                    {
                        "pos": "noun",
                        "examples": [
                            {"src": "Husk dit sundhedskort når du besøger lægen.", "tr": "去看医生时记得带上你的医保黄卡。"},
                            {"src": "Kort", "tr": "短"},
                            {"src": "Eval leak sentence skal ikke med i mixen.", "tr": "这条评测集句子不能混入训练集。"},
                        ],
                    }
                ],
                ensure_ascii=False,
            )
            con.execute("INSERT INTO entries VALUES (1, 'da', ?)", (lex_senses_good,))
            con.commit()
            con.close()

            eval_clean_p = os.path.join(tmp, "a100_p15_eval_clean.jsonl")
            with open(eval_clean_p, "w", encoding="utf-8") as wf:
                wf.write(
                    json.dumps(
                        {
                            "sample_id": "ev_c0",
                            "clean_src": "Eval leak sentence skal ikke med i mixen.",
                            "target_lang": "中文",
                            "gold_translation": "这条评测集句子不能混入训练集。",
                        },
                        ensure_ascii=False,
                    )
                    + "\n"
                )

            clean_p = os.path.join(tmp, "clean.jsonl")
            with open(clean_p, "w", encoding="utf-8") as wf:
                for i in range(210):
                    wf.write(
                        json.dumps(
                            {
                                "sample_id": f"c_{i}",
                                "kind": "clean_parallel",
                                "src_lang": "da",
                                "clean_src": f"Vi har en aftale på rådhuset i dag nummer {i}.",
                                "target_lang": "中文",
                                "gold_translation": f"我们今天在市政厅有第{i}号预约。",
                            },
                            ensure_ascii=False,
                        )
                        + "\n"
                    )
                for bad_idx, bad_row in enumerate(
                    [
                        {
                            "sample_id": "bad_q",
                            "kind": "clean_parallel",
                            "src_lang": "da",
                            "clean_src": "Ikke så godt heller",
                            "target_lang": "英语",
                            "gold_translation": "Sleeping bags? Not so good either. Why?",
                        },
                        {
                            "sample_id": "bad_zh_space",
                            "kind": "clean_parallel",
                            "src_lang": "da",
                            "clean_src": "Vi tager bussen til stationen nu.",
                            "target_lang": "中文",
                            "gold_translation": "今天天气不错 我们去超市买牛奶吧",
                        },
                        {
                            "sample_id": "bad_ratio",
                            "kind": "clean_parallel",
                            "src_lang": "da",
                            "clean_src": "Dette er en lang dansk sætning om vejret i Danmark.",
                            "target_lang": "中文",
                            "gold_translation": "好",
                        },
                    ]
                ):
                    wf.write(json.dumps(bad_row, ensure_ascii=False) + "\n")

            mbr_p = os.path.join(tmp, "mbr.jsonl")
            with open(mbr_p, "w", encoding="utf-8") as wf:
                for i in range(110):
                    wf.write(
                        json.dumps(
                            {
                                "sample_id": f"asr_ok_{i}",
                                "kind": "p11_asr_real",
                                "src_lang": "da",
                                "noisy_src": f"Vi modes ved banegarden nummer {i}",
                                "clean_src": f"Vi mødes ved banegården nummer {i}",
                                "target_lang": "中文",
                                "gold_translation": f"我们在火车站第{i}号见面。",
                                "metricx_err": 1.6,
                            },
                            ensure_ascii=False,
                        )
                        + "\n"
                    )
                wf.write(
                    json.dumps(
                        {
                            "sample_id": "asr_bad_cer",
                            "kind": "p11_asr_real",
                            "src_lang": "da",
                            "noisy_src": "Lad nu være.",
                            "clean_src": "Gå ned",
                            "target_lang": "中文",
                            "gold_translation": "DIRTY_ASR_CER_LEAK",
                            "metricx_err": 1.0,
                        },
                        ensure_ascii=False,
                    )
                    + "\n"
                )
                wf.write(
                    json.dumps(
                        {
                            "sample_id": "asr_bad_mx",
                            "kind": "p11_asr_real",
                            "src_lang": "da",
                            "noisy_src": "Vi mødes ved apoteket i dag",
                            "clean_src": "Vi mødes ved apoteket i dag",
                            "target_lang": "中文",
                            "gold_translation": "DIRTY_ASR_METRICX_LEAK",
                            "metricx_err": 2.8,
                        },
                        ensure_ascii=False,
                    )
                    + "\n"
                )
                for i in range(20):
                    wf.write(
                        json.dumps(
                            {
                                "sample_id": f"ocr_{i}",
                                "kind": "p12_ocr_noise",
                                "src_lang": "da",
                                "noisy_src": f"Aarhus Krummune {i}",
                                "clean_src": f"Aarhus Kommune {i}",
                                "target_lang": "英语",
                                "gold_translation": f"Aarhus Municipality {i}",
                                "metricx_err": 2.0,
                            },
                            ensure_ascii=False,
                        )
                        + "\n"
                    )

            mix_p = os.path.join(tmp, "mix.jsonl")
            calib_p = os.path.join(tmp, "calib.txt")
            mix_args = p15.build_arg_parser().parse_args(
                [
                    "--stage",
                    "a100_build_mix",
                    "--sync-root",
                    tmp,
                    "--db-path",
                    db_path,
                    "--clean-parallel-jsonl",
                    clean_p,
                    "--mbr-gold-jsonl",
                    mbr_p,
                    "--eval-clean-jsonl",
                    eval_clean_p,
                    "--mix-jsonl",
                    mix_p,
                    "--imatrix-calib-txt",
                    calib_p,
                    "--total-samples",
                    "100",
                    "--clean-ratio",
                    "0.70",
                    "--asr-ratio",
                    "0.20",
                    "--max-asr-cer",
                    "0.35",
                    "--max-asr-mix-metricx",
                    "2.2",
                    "--max-ocr-repeat",
                    "3",
                ]
            )
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                rep = p15.stage_a100_build_mix(mix_args)

            self.assertIn("[P15 A100 build_mix FILTER]", buf.getvalue())
            self.assertEqual(rep["clean"], 70)
            self.assertEqual(rep["p11_asr"], 20)
            self.assertEqual(rep["p12_ocr"], 10)
            self.assertEqual(rep["total"], 100)
            self.assertEqual(rep["filter_stats"]["clean_raw"], 213)
            self.assertEqual(rep["filter_stats"]["clean_filtered"], 210)
            self.assertEqual(rep["filter_stats"]["lexdb_rows_added"], 2)
            self.assertEqual(rep["filter_stats"]["asr_raw"], 112)
            self.assertEqual(rep["filter_stats"]["asr_final"], 110)

            with open(mix_p, "r", encoding="utf-8") as rf:
                mix_text = rf.read()
            for forbidden in (
                "Lad nu være.",
                "DIRTY_ASR_CER_LEAK",
                "DIRTY_ASR_METRICX_LEAK",
                "Sleeping bags? Not so good either. Why?",
                "今天天气不错 我们去超市买牛奶吧",
                "Eval leak sentence skal ikke med i mixen.",
                "<｜hy_End｜>",
            ):
                self.assertNotIn(forbidden, mix_text)

            with open(calib_p, "r", encoding="utf-8") as cf:
                calib_raw = cf.read()
            self.assertNotIn("<｜hy_End｜>", calib_raw)
            self.assertTrue(calib_raw.endswith(p15.HY_EOS_TOKEN))
            calib_entries = [
                seg if seg.endswith(p15.HY_EOS_TOKEN) else seg + p15.HY_EOS_TOKEN
                for seg in calib_raw.split(p15.HY_EOS_TOKEN + "\n")
                if seg
            ]
            self.assertEqual(len(calib_entries), 100)
            for entry in calib_entries:
                self.assertTrue(entry.startswith(p15.HY_BOS_TOKEN + p15.HY_USER_TOKEN))
                self.assertIn(p15.HY_ASSISTANT_TOKEN, entry)
                self.assertTrue(entry.endswith(p15.HY_EOS_TOKEN))

    def test_p15_1_hymt_eog_120020_config_patch_tokenization_imatrix_and_eval_strip(self) -> None:
        # 1. No <｜hy_End｜> in stage_a100_train_and_export or encode_hymt_sft_example
        self.assertNotIn("<｜hy_End｜>", inspect.getsource(p15.stage_a100_train_and_export))
        self.assertNotIn("<｜hy_End｜>", inspect.getsource(p15.encode_hymt_sft_example))

        # 2. finalize_merged_hymt_hf_dir copies missing metadata & patches Hunyuan config.json EOG -> 120020
        with tempfile.TemporaryDirectory() as tmp:
            base_dir = os.path.join(tmp, "base_hf")
            merged_dir = os.path.join(tmp, "merged_hf")
            os.makedirs(base_dir, exist_ok=True)
            os.makedirs(merged_dir, exist_ok=True)

            with open(os.path.join(base_dir, "chat_template.jinja"), "w", encoding="utf-8") as wf:
                wf.write("{{ bos_token }}")
            with open(os.path.join(base_dir, "generation_config.json"), "w", encoding="utf-8") as wf:
                json.dump({"eos_token_id": 120020}, wf)
            with open(os.path.join(base_dir, "config.json"), "w", encoding="utf-8") as wf:
                json.dump({"source": "base"}, wf)
            with open(os.path.join(base_dir, "model.safetensors"), "wb") as bf:
                bf.write(b"BASE_WEIGHTS")

            with open(os.path.join(merged_dir, "config.json"), "w", encoding="utf-8") as wf:
                json.dump(
                    {
                        "model_type": "hunyuan_v1_dense",
                        "architectures": ["HunYuanDenseV1ForCausalLM"],
                        "eos_token_id": 2,
                        "eod_token_id": 3,
                    },
                    wf,
                )

            patch_rep = p15.finalize_merged_hymt_hf_dir(base_dir, merged_dir)
            self.assertTrue(patch_rep["eog_patched"])
            self.assertEqual(patch_rep["eos_token_id"], 120020)
            self.assertEqual(patch_rep["eod_token_id"], 120020)
            self.assertTrue(os.path.isfile(os.path.join(merged_dir, "chat_template.jinja")))
            self.assertTrue(os.path.isfile(os.path.join(merged_dir, "generation_config.json")))
            self.assertFalse(os.path.exists(os.path.join(merged_dir, "model.safetensors")))
            with open(os.path.join(merged_dir, "config.json"), "r", encoding="utf-8") as rf:
                patched_cfg = json.load(rf)
            self.assertEqual(patched_cfg["model_type"], "hunyuan_v1_dense")
            self.assertEqual(patched_cfg["eos_token_id"], 120020)
            self.assertEqual(patched_cfg["eod_token_id"], 120020)

        # 3. Hy-MT3 tokenizer pad_token_id=120002 + exact SFT token IDs & truncation preserving 120020
        class _FakeHunyuanTok:
            unk_token_id = 3
            bos_token_id = 120000
            eos_token_id = 120020
            eos_token = p15.HY_EOS_TOKEN
            pad_token_id = None
            pad_token = None
            _special_map = {
                p15.HY_BOS_TOKEN: 120000,
                p15.HY_USER_TOKEN: 120006,
                p15.HY_ASSISTANT_TOKEN: 120007,
                p15.HY_EOS_TOKEN: 120020,
            }

            def __len__(self) -> int:
                return 120500

            def convert_tokens_to_ids(self, tok_str: str) -> int:
                return self._special_map.get(tok_str, self.unk_token_id)

            def convert_ids_to_tokens(self, tid: int) -> str:
                return "<｜hy_pad｜>" if tid == 120002 else "<unk>"

            def encode(self, txt: str, add_special_tokens: bool = True) -> List[int]:
                return [100 + (i % 50) for i in range(max(1, len(txt.split())))]

        hy_tok = _FakeHunyuanTok()
        p15.configure_hymt_tokenizer_pad_token(hy_tok)
        self.assertEqual(hy_tok.pad_token_id, 120002)
        self.assertEqual(hy_tok.pad_token, "<｜hy_pad｜>")

        ex = p15.encode_hymt_sft_example(hy_tok, "a b c", "x y", max_length=512)
        self.assertEqual(ex["input_ids"][:2], [120000, 120006])
        self.assertEqual(ex["input_ids"][5], 120007)
        self.assertEqual(ex["input_ids"][-1], 120020)
        self.assertEqual(ex["labels"][:6], [-100] * 6)
        self.assertEqual(ex["labels"][6:], ex["input_ids"][6:])

        long_ex = p15.encode_hymt_sft_example(hy_tok, "u " * 10, "t " * 600, max_length=512)
        self.assertEqual(len(long_ex["input_ids"]), 512)
        self.assertEqual(long_ex["input_ids"][-1], 120020)
        self.assertEqual(long_ex["labels"][-1], 120020)

        # Mock fallback tokenizer without Hy-MT3 special tokens still uses HY_EOS_TOKEN, never <｜hy_End｜>
        seen_mock_texts: List[str] = []

        class _FakePlainTok:
            unk_token_id = 0
            eos_token_id = 2
            eos_token = "</s>"
            pad_token_id = None
            pad_token = None
            vocab_size = 1000

            def convert_tokens_to_ids(self, _s: str) -> int:
                return 0

            def encode(self, _s: str, add_special_tokens: bool = False) -> List[int]:
                return [10, 11]

            def __call__(self, txt: str, truncation: bool = True, max_length: int = 512) -> Dict[str, List[int]]:
                seen_mock_texts.append(txt)
                return {"input_ids": [1, 2, 3, 4, 5][:max_length]}

        plain_tok = _FakePlainTok()
        p15.configure_hymt_tokenizer_pad_token(plain_tok)
        self.assertEqual(plain_tok.pad_token, "</s>")
        p15.encode_hymt_sft_example(plain_tok, "hello", "world", max_length=512)
        self.assertTrue(seen_mock_texts[0].endswith(p15.HY_EOS_TOKEN))
        self.assertNotIn("<｜hy_End｜>", seen_mock_texts[0])

        # 4. TrainingArguments warmup_steps (never warmup_ratio) + lr_scheduler_type
        targs = p15.build_1p8b_training_arguments(
            "ckpts",
            epochs=1,
            lr=5e-5,
            lr_scheduler_type="cosine",
            warmup_steps=75,
            weight_decay=0.01,
        )
        self.assertEqual(targs["lr_scheduler_type"], "cosine")
        self.assertEqual(targs["warmup_steps"], 75)
        self.assertEqual(targs["weight_decay"], 0.01)
        self.assertNotIn("warmup_ratio", targs)

        # 5. llama-imatrix flags + _default_gguf_translate_batch repeat_penalty & special token strip
        with tempfile.TemporaryDirectory() as tmp:
            calib_txt = os.path.join(tmp, "calib.txt")
            with open(calib_txt, "w", encoding="utf-8") as wf:
                wf.write("line\n")
            bin_dir = os.path.join(tmp, "bin")
            os.makedirs(bin_dir, exist_ok=True)
            cmds_seen: List[List[str]] = []

            def cap_runner(cmd: List[str]) -> None:
                cmds_seen.append(list(cmd))
                target = (
                    cmd[cmd.index("--outfile") + 1]
                    if "--outfile" in cmd
                    else (cmd[cmd.index("-o") + 1] if "-o" in cmd else cmd[-2])
                )
                with open(target, "wb") as bf:
                    bf.write(b"BIN")

            p15.export_p15_gguf_tiers_atomic(
                "merged",
                os.path.join(tmp, "out"),
                bin_dir,
                calib_txt,
                tiers=("Q8_0",),
                runner_fn=cap_runner,
            )
            im_cmd = next(c for c in cmds_seen if "llama-imatrix" in c[0])
            for flag in ("--parse-special", "--process-output", "--no-ppl", "-c", "512", "--chunks", "40"):
                self.assertIn(flag, im_cmd)

            fake_gguf = os.path.join(tmp, "m.gguf")
            with open(fake_gguf, "wb") as wf:
                wf.write(b"GGUF")
            posted_payloads: List[Dict[str, Any]] = []

            class _HealthyProc:
                returncode = None

                def poll(self) -> Optional[int]:
                    return None

                def terminate(self) -> None:
                    self.returncode = 0

                def wait(self, timeout: float = 10) -> int:
                    return 0

                def kill(self) -> None:
                    return None

            class _FakeResp:
                def __init__(self, status: int, body: bytes) -> None:
                    self.status = status
                    self._body = body

                def read(self) -> bytes:
                    return self._body

                def __enter__(self) -> "_FakeResp":
                    return self

                def __exit__(self, *_a: Any) -> None:
                    return None

            def fake_urlopen(req_or_url: Any, timeout: float = 2.0) -> _FakeResp:
                url = req_or_url if isinstance(req_or_url, str) else req_or_url.full_url
                if url.endswith("/health"):
                    return _FakeResp(200, b'{"status":"ok"}')
                posted_payloads.append(json.loads(req_or_url.data.decode("utf-8")))
                return _FakeResp(
                    200,
                    json.dumps(
                        {"content": f"  {p15.HY_ASSISTANT_TOKEN}你好世界<｜hy_End｜>{p15.HY_EOS_TOKEN} "}
                    ).encode("utf-8"),
                )

            with (
                mock.patch("subprocess.Popen", side_effect=lambda *_a, **kw: _HealthyProc()),
                mock.patch("urllib.request.urlopen", side_effect=fake_urlopen),
            ):
                outs = p15._default_gguf_translate_batch(["hi"], fake_gguf, bin_dir)
            self.assertEqual(outs, ["你好世界"])
            self.assertEqual(posted_payloads[0]["repeat_penalty"], 1.05)


class TestColabLaunchersAudit(unittest.TestCase):
    def test_launcher_static_fixes_torch_guard_drive_check_and_dry_run(self) -> None:
        with open(os.path.join(SCRIPT_DIR, "colab_launch_a100.py"), encoding="utf-8") as rf:
            a100_src = rf.read()
        self.assertNotIn("--patched-db-path", a100_src)
        self.assertGreaterEqual(a100_src.count("--a100-concepts-jsonl"), 4)
        self.assertIn("sentence-transformers", a100_src)
        self.assertIn("--eval-p11-jsonl", a100_src)

        cmake_args = drive_sync.build_llama_cpp_cmake_args("/src", "/bld", "sm80")
        self.assertIn("-DBUILD_SHARED_LIBS=OFF", cmake_args)
        self.assertIn("-DCMAKE_CUDA_ARCHITECTURES=80", cmake_args)

        self.assertEqual(colab_launch_a100.main(["--dry-run"]), 0)
        self.assertEqual(colab_launch_g4.main(["--dry-run"]), 0)

        with self.assertRaises(RuntimeError):
            drive_sync.ensure_drive_mounted("/content/drive/MyDrive/dkapp_p14_p15_sync")

        with tempfile.TemporaryDirectory() as tmp:
            # --limit > 0 MUST NOT write completion flags
            wrote_smoke = drive_sync.write_done_flag(tmp, "g4", "g4_p14_done.json", {"ok": True}, limit=10)
            self.assertFalse(wrote_smoke)
            self.assertFalse(os.path.exists(os.path.join(tmp, "g4_p14_done.json")))

            wrote_full = drive_sync.write_done_flag(tmp, "g4", "g4_p14_done.json", {"ok": True}, limit=0)
            self.assertTrue(wrote_full)
            self.assertTrue(os.path.exists(os.path.join(tmp, "g4_p14_done.json")))

            # Torch Blackwell sm_120 constraint pinning
            fake_env = {
                "installed": True,
                "torch_version": "2.7.0+cu128",
                "cuda_version": "12.8",
                "capability": "sm_120",
                "supports_device_arch": True,
                "pinned_packages": {"torch": "2.7.0+cu128", "torchaudio": "2.7.0+cu128"},
            }
            c_path = drive_sync.write_torch_constraints_file(
                os.path.join(tmp, "constraints.txt"), env_info=fake_env
            )
            self.assertIsNotNone(c_path)
            with open(c_path, encoding="utf-8") as cf:
                c_txt = cf.read()
            self.assertIn("torch==2.7.0+cu128", c_txt)
            self.assertIn("torchaudio==2.7.0+cu128", c_txt)

            # HF cache eviction
            hub_model_dir = os.path.join(tmp, "hf_cache", "hub", "models--Qwen--Qwen3.8-27B")
            os.makedirs(hub_model_dir, exist_ok=True)
            with open(os.path.join(hub_model_dir, "weights.safetensors"), "wb") as wf:
                wf.write(b"0" * 1024)
            freed = drive_sync.evict_hf_model_cache("Qwen/Qwen3.8-27B", hf_home=os.path.join(tmp, "hf_cache"))
            self.assertEqual(freed, 1024)
            self.assertFalse(os.path.exists(hub_model_dir))

    def test_ensure_pip_packages_vllm_two_phase_and_transformers_cap(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            # 1. Missing vllm + sherpa-onnx + gguf on Colab torch==2.14.1+cu130 -> vllm aligns torch to 2.14.0
            c_path = os.path.join(tmp, "constraints1.txt")
            cmds: List[List[str]] = []
            inspect_seq = iter([
                {
                    "installed": True,
                    "torch_version": "2.14.1+cu130",
                    "cuda_version": "13.0",
                    "capability": "sm_120",
                    "supports_device_arch": True,
                    "pinned_packages": {"torch": "2.14.1+cu130", "torchaudio": "2.11.0+cu130"},
                },
                {
                    "installed": True,
                    "torch_version": "2.14.0",
                    "cuda_version": "13.0",
                    "capability": "sm_120",
                    "supports_device_arch": True,
                    "pinned_packages": {"torch": "2.14.0", "torchaudio": "2.11.1"},
                },
                {
                    "installed": True,
                    "torch_version": "2.14.0",
                    "cuda_version": "13.0",
                    "capability": "sm_120",
                    "supports_device_arch": True,
                    "pinned_packages": {"torch": "2.14.0", "torchaudio": "2.11.1"},
                },
            ])
            drive_sync.ensure_pip_packages(
                {"vllm": "vllm", "sherpa_onnx": "sherpa-onnx", "gguf": "gguf", "json": "json"},
                min_transformers="5.6.0",
                runner_fn=lambda cmd: cmds.append(list(cmd)),
                inspect_fn=lambda: next(inspect_seq),
                find_spec_fn=lambda mod: object() if mod == "json" else None,
                dist_version_fn=lambda pkg: "5.20.0" if pkg == "transformers" else None,
                constraint_path=c_path,
            )
            self.assertEqual(len(cmds), 2, msg=str(cmds))
            self.assertIn("--prefer-binary", cmds[0])
            self.assertIn("--only-binary=vllm,numba,llvmlite", cmds[0])
            self.assertNotIn("-c", cmds[0])
            self.assertIn("vllm", cmds[0])
            self.assertIn("-c", cmds[1])
            self.assertIn(c_path, cmds[1])
            self.assertIn("sherpa-onnx", cmds[1])
            self.assertIn("gguf", cmds[1])
            with open(c_path, encoding="utf-8") as cf:
                c_txt = cf.read()
            self.assertIn("torch==2.14.0", c_txt)
            self.assertIn("torchaudio==2.11.1", c_txt)

            # 2. Missing only gguf (vllm already present): single call WITH -c torch==2.14.1+cu130
            c_path2 = os.path.join(tmp, "constraints2.txt")
            cmds2: List[List[str]] = []
            colab_env = {
                "installed": True,
                "torch_version": "2.14.1+cu130",
                "cuda_version": "13.0",
                "capability": "sm_120",
                "supports_device_arch": True,
                "pinned_packages": {"torch": "2.14.1+cu130"},
            }
            drive_sync.ensure_pip_packages(
                {"vllm": "vllm", "gguf": "gguf"},
                min_transformers="5.6.0",
                runner_fn=lambda cmd: cmds2.append(list(cmd)),
                inspect_fn=lambda: colab_env,
                find_spec_fn=lambda mod: None if mod == "gguf" else object(),
                dist_version_fn=lambda pkg: "5.20.0" if pkg == "transformers" else None,
                constraint_path=c_path2,
            )
            self.assertEqual(len(cmds2), 1)
            self.assertIn("-c", cmds2[0])
            self.assertIn(c_path2, cmds2[0])
            self.assertIn("gguf", cmds2[0])
            with open(c_path2, encoding="utf-8") as cf:
                self.assertIn("torch==2.14.1+cu130", cf.read())

            # Non-vLLM package unexpectedly mutating torch_version MUST raise RuntimeError
            bad_seq = iter([
                colab_env,
                {
                    "installed": True,
                    "torch_version": "2.5.1+cu124",
                    "cuda_version": "12.4",
                    "capability": "sm_120",
                    "supports_device_arch": True,
                    "pinned_packages": {"torch": "2.5.1+cu124"},
                },
            ])
            with self.assertRaises(RuntimeError):
                drive_sync.ensure_pip_packages(
                    {"gguf": "gguf"},
                    min_transformers="5.6.0",
                    runner_fn=lambda cmd: None,
                    inspect_fn=lambda: next(bad_seq),
                    find_spec_fn=lambda mod: None,
                    dist_version_fn=lambda pkg: "5.20.0",
                    constraint_path=os.path.join(tmp, "constraints2b.txt"),
                )

            # 3. Missing vllm where supports_device_arch becomes False MUST raise RuntimeError
            broken_arch_seq = iter([
                colab_env,
                {
                    "installed": True,
                    "torch_version": "2.5.1+cu124",
                    "cuda_version": "12.4",
                    "capability": "sm_120",
                    "supports_device_arch": False,
                    "pinned_packages": {"torch": "2.5.1+cu124"},
                },
            ])
            with self.assertRaises(RuntimeError):
                drive_sync.ensure_pip_packages(
                    {"vllm": "vllm"},
                    min_transformers="5.6.0",
                    runner_fn=lambda cmd: None,
                    inspect_fn=lambda: next(broken_arch_seq),
                    find_spec_fn=lambda mod: None,
                    dist_version_fn=lambda pkg: "5.20.0",
                    constraint_path=os.path.join(tmp, "constraints3.txt"),
                )

            # 4. resolve_transformers_install_spec preserves vllm/trl bounds
            tf_spec = drive_sync.resolve_transformers_install_spec(
                "5.6.0",
                vllm_requires=["transformers<5.26.0,>=5.16.1", "torch==2.14.0"],
                trl_requires=["transformers!=5.25.0,>=4.56.2"],
            )
            self.assertIn(">=5.6.0", tf_spec)
            self.assertIn("<5.26.0", tf_spec)
            self.assertIn("!=5.25.0", tf_spec)

            # 5. Both launchers sync repo BEFORE ensure_pip_packages (with importlib.reload)
            for fname in ("colab_launch_g4.py", "colab_launch_a100.py"):
                with open(os.path.join(SCRIPT_DIR, fname), encoding="utf-8") as lf:
                    l_src = lf.read()
                sync_pos = l_src.find("ds.sync_github_repo(")
                pip_pos = l_src.find("ds.ensure_pip_packages(")
                self.assertGreater(sync_pos, 0, msg=fname)
                self.assertGreater(pip_pos, sync_pos, msg=f"{fname}: ensure_pip_packages must run after sync_github_repo")
                self.assertIn("importlib.reload(ds)", l_src, msg=fname)

    def test_vllm_ptx_fallback_language_model_only_and_datasets_upgrade(self) -> None:
        # 1. Both launchers pass --language-model-only for multimodal teachers
        for fname in ("colab_launch_g4.py", "colab_launch_a100.py"):
            with open(os.path.join(SCRIPT_DIR, fname), encoding="utf-8") as lf:
                self.assertIn("--language-model-only", lf.read(), msg=fname)

        # 2. VllmServerGuard automatically falls back to --attention-backend TRITON_ATTN on PTX mismatch
        with tempfile.TemporaryDirectory() as tmp:
            cmds_seen: List[List[str]] = []

            class FakeProc:
                def __init__(self, rc: Optional[int]) -> None:
                    self.returncode = rc

                def poll(self) -> Optional[int]:
                    return self.returncode

                def terminate(self) -> None:
                    self.returncode = 0

                def wait(self, timeout: float = 20) -> int:
                    return 0

                def kill(self) -> None:
                    self.returncode = -9

            def fake_popen(cmd: List[str], stdout: Any = None, stderr: Any = None) -> FakeProc:
                cmds_seen.append(list(cmd))
                if len(cmds_seen) == 1:
                    stdout.write("Traceback...\nRuntimeError: CUDA error: cudaErrorUnsupportedPtxVersion in _vllm_fa2_C\n")
                    stdout.write("INFO [shutdown] Process manager: send sigterm to process EngineCore\n")
                    stdout.write("".join(f"  APIServer shutdown stack line {i}\n" for i in range(160)))
                    stdout.flush()
                    return FakeProc(1)
                stdout.write("INFO: Application startup complete.\n")
                stdout.flush()
                return FakeProc(None)

            srv = drive_sync.VllmServerGuard(
                "Qwen/Qwen3.8-27B",
                port=8000,
                log_prefix="vllm_test",
                extra_args=["--language-model-only"],
                log_dir=tmp,
                popen_fn=fake_popen,
                health_check_fn=lambda: len(cmds_seen) >= 2,
                poll_interval=0.0,
            )
            self.assertTrue(srv.start(timeout_sec=5.0))
            srv.stop()
            self.assertEqual(len(cmds_seen), 2)
            self.assertIn("--max-num-seqs", cmds_seen[0])
            self.assertEqual(cmds_seen[0][cmds_seen[0].index("--max-num-seqs") + 1], "128")
            self.assertIn("--language-model-only", cmds_seen[0])
            self.assertIn("--language-model-only", cmds_seen[1])
            self.assertIn("--attention-backend", cmds_seen[1])
            self.assertIn("TRITON_ATTN", cmds_seen[1])

            # 2b. VllmServerGuard auto-clamps --max-num-seqs when Mamba cache block error occurs
            mamba_cmds: List[List[str]] = []

            def fake_mamba_popen(cmd: List[str], stdout: Any = None, stderr: Any = None) -> FakeProc:
                mamba_cmds.append(list(cmd))
                if len(mamba_cmds) == 1:
                    stdout.write(
                        "ValueError: max_num_seqs (1024) exceeds available Mamba cache blocks (605). "
                        "Please lower max_num_seqs to at most 605 or increase gpu_memory_utilization.\n"
                    )
                    stdout.write("Process manager: send sigterm\n")
                    stdout.write("".join(f"  shutdown {i}\n" for i in range(130)))
                    stdout.flush()
                    return FakeProc(1)
                return FakeProc(None)

            srv2 = drive_sync.VllmServerGuard(
                "Qwen/Qwen3.8-27B",
                port=8002,
                log_prefix="vllm_mamba",
                log_dir=tmp,
                popen_fn=fake_mamba_popen,
                health_check_fn=lambda: len(mamba_cmds) >= 2,
                poll_interval=0.0,
            )
            self.assertTrue(srv2.start(timeout_sec=5.0))
            srv2.stop()
            self.assertEqual(len(mamba_cmds), 2)
            self.assertEqual(mamba_cmds[1].count("--max-num-seqs"), 1)
            self.assertEqual(mamba_cmds[1][mamba_cmds[1].index("--max-num-seqs") + 1], "64")

            # 3. ensure_pip_packages auto-upgrades datasets 5.0.1 -> >=5.2.0 when huggingface-hub >= 2.0
            c_path = os.path.join(tmp, "ds_constraints.txt")
            pip_cmds: List[List[str]] = []
            colab_env = {
                "installed": True,
                "torch_version": "2.14.0",
                "cuda_version": "13.0",
                "capability": "sm_120",
                "supports_device_arch": True,
                "pinned_packages": {"torch": "2.14.0"},
            }
            versions = {"huggingface-hub": "2.7.0", "datasets": "5.0.1", "transformers": "5.24.1"}
            drive_sync.ensure_pip_packages(
                {"datasets": "datasets", "gguf": "gguf"},
                min_transformers="5.6.0",
                runner_fn=lambda cmd: pip_cmds.append(list(cmd)),
                inspect_fn=lambda: colab_env,
                find_spec_fn=lambda mod: object(),
                dist_version_fn=lambda pkg: versions.get(pkg),
                constraint_path=c_path,
            )
            self.assertEqual(len(pip_cmds), 1, msg=str(pip_cmds))
            self.assertIn("-c", pip_cmds[0])
            self.assertIn(c_path, pip_cmds[0])
            self.assertIn("datasets>=5.2.0", pip_cmds[0])

    def test_p15_speech_parquet_sources_and_audio_decode(self) -> None:
        import io as _io
        import wave as _wave
        import numpy as _np

        # 1. Decode 1.0s 16 kHz PCM WAV bytes (`Audio(decode=False)` dict)
        buf = _io.BytesIO()
        with _wave.open(buf, "wb") as wf:
            wf.setnchannels(1)
            wf.setsampwidth(2)
            wf.setframerate(16000)
            wf.writeframes(b"\x10\x00" * 16000)
        decoded_wav = p15._decode_hf_audio_to_16k({"bytes": buf.getvalue(), "path": None})
        self.assertIsNotNone(decoded_wav)
        self.assertEqual(decoded_wav.shape, (16000,))

        # 2. Resample 24 kHz stereo array down to 16 kHz mono float32
        stereo_24k = _np.ones((24000, 2), dtype=_np.float32) * 0.25
        decoded_rs = p15._decode_hf_audio_to_16k({"array": stereo_24k, "sampling_rate": 24000})
        self.assertIsNotNone(decoded_rs)
        self.assertEqual(decoded_rs.ndim, 1)
        self.assertAlmostEqual(len(decoded_rs), 16000, delta=16)

        # 3. Reject clips shorter than 0.2s (< 3200 samples at 16 kHz)
        self.assertIsNone(p15._decode_hf_audio_to_16k({"array": _np.zeros(1600, dtype=_np.float32), "sampling_rate": 16000}))

        # 4. Verify source-level Parquet FLEURS URL, decode=False, and open Danish ASR fallbacks
        with open(os.path.join(SCRIPT_DIR, "p15_g4_a100_mt_distill.py"), encoding="utf-8") as pf:
            p15_src = pf.read()
        self.assertIn('load_dataset("parquet", data_files=src_url', p15_src)
        self.assertIn("refs%2Fconvert%2Fparquet/da_dk/train/0000.parquet", p15_src)
        self.assertIn("Audio(decode=False)", p15_src)
        self.assertIn("overflowwwww/yt-danish-public-v2", p15_src)
        self.assertIn("syvai/danish-asr-unified", p15_src)

    def test_vllm_chat_top_level_thinking_kwarg_and_g4_triton(self) -> None:
        import http.server as _http_server
        import threading as _threading

        captured_bodies: List[Dict[str, Any]] = []

        class _CaptureHandler(_http_server.BaseHTTPRequestHandler):
            def log_message(self, format: str, *args: Any) -> None:
                return

            def do_POST(self) -> None:
                length = int(self.headers.get("Content-Length", "0"))
                raw = self.rfile.read(length).decode("utf-8")
                captured_bodies.append(json.loads(raw))
                resp = {"choices": [{"message": {"content": '{"zh_colloquial": ["黄卡"]}'}}]}
                body = json.dumps(resp).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        srv = _http_server.HTTPServer(("127.0.0.1", 0), _CaptureHandler)
        port = srv.server_address[1]
        th = _threading.Thread(target=srv.serve_forever, daemon=True)
        th.start()
        try:
            out = drive_sync.vllm_chat_completion(
                f"http://127.0.0.1:{port}",
                "Qwen/Qwen3.8-27B",
                [{"role": "user", "content": "hi"}],
                enable_thinking=False,
            )
            self.assertEqual(out, '{"zh_colloquial": ["黄卡"]}')
        finally:
            srv.shutdown()
            srv.server_close()

        self.assertEqual(len(captured_bodies), 1)
        self.assertEqual(captured_bodies[0].get("chat_template_kwargs"), {"enable_thinking": False})
        self.assertNotIn("extra_body", captured_bodies[0])

        self.assertEqual(
            drive_sync.strip_thinking_tags('thinking text...\n</think>\n{"zh_colloquial": ["黄卡"]}'),
            '{"zh_colloquial": ["黄卡"]}',
        )
        self.assertEqual(
            drive_sync.strip_thinking_tags('thought\n<channel|>{"en": ["hi"]}'),
            '{"en": ["hi"]}',
        )

        with open(os.path.join(SCRIPT_DIR, "colab_launch_g4.py"), encoding="utf-8") as gf:
            g4_src = gf.read()
        self.assertIn("--attention-backend", g4_src)
        self.assertIn("TRITON_ATTN", g4_src)

    def test_a100_launcher_skips_prepare_corpora_when_verified_ready(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            sync_dir = os.path.join(tmp, "drive_sync")
            wav_dir = os.path.join(tmp, "p15_audio_wavs")
            os.makedirs(sync_dir, exist_ok=True)
            os.makedirs(wav_dir, exist_ok=True)

            files = {
                "clean_parallel_jsonl": os.path.join(sync_dir, "a100_p15_clean_parallel.jsonl"),
                "ocr_pairs_jsonl": os.path.join(sync_dir, "a100_p15_ocr_pairs.jsonl"),
                "eval_clean_jsonl": os.path.join(sync_dir, "a100_p15_eval_clean.jsonl"),
                "eval_p11_jsonl": os.path.join(sync_dir, "a100_p15_eval_p11_coral.jsonl"),
                "eval_p12_jsonl": os.path.join(sync_dir, "a100_p15_eval_p12_wild.jsonl"),
                "audio_manifest_jsonl": os.path.join(tmp, "p15_audio_manifest.jsonl"),
            }
            for fp in files.values():
                drive_sync.atomic_write_bytes(fp, b'{"ok":true}\n', write_sha256=True)

            # Missing WAV -> False
            self.assertFalse(colab_launch_a100.is_prepare_corpora_ready(drive_sync, **files, audio_wav_dir=wav_dir))

            # Add WAV -> True
            with open(os.path.join(wav_dir, "clip_000001.wav"), "wb") as wf:
                wf.write(b"RIFF")
            self.assertTrue(colab_launch_a100.is_prepare_corpora_ready(drive_sync, **files, audio_wav_dir=wav_dir))

            # Missing/tampered .sha256 -> False
            os.remove(files["audio_manifest_jsonl"] + ".sha256")
            self.assertFalse(colab_launch_a100.is_prepare_corpora_ready(drive_sync, **files, audio_wav_dir=wav_dir))

            # Verify --limit forwarding in a100 launcher source
            with open(os.path.join(SCRIPT_DIR, "colab_launch_a100.py"), encoding="utf-8") as af:
                a100_src = af.read()
            self.assertIn("is_prepare_corpora_ready", a100_src)
            self.assertIn('harvest_cmd.extend(["--limit", str(args.limit)])', a100_src)

    def test_ensure_pip_packages_upgrades_sentence_transformers_6_1(self) -> None:
        self.assertEqual(
            colab_launch_a100.A100_MODULE_PACKAGES["sentence_transformers"],
            "sentence-transformers>=6.1.0",
        )
        with tempfile.TemporaryDirectory() as tmp:
            colab_env = {
                "installed": True,
                "torch_version": "2.14.0",
                "cuda_version": "13.0",
                "capability": "sm_80",
                "supports_device_arch": True,
                "pinned_packages": {"torch": "2.14.0"},
            }
            # 1) Old 5.7.0 -> MUST upgrade sentence-transformers>=6.1.0 with torch constraint
            cmds_old: List[List[str]] = []
            c1 = os.path.join(tmp, "c1.txt")
            drive_sync.ensure_pip_packages(
                {"sentence_transformers": "sentence-transformers>=6.1.0", "gguf": "gguf"},
                min_transformers="5.6.0",
                runner_fn=lambda cmd: cmds_old.append(list(cmd)),
                inspect_fn=lambda: colab_env,
                find_spec_fn=lambda _mod: object(),
                dist_version_fn=lambda pkg: "5.7.0" if pkg == "sentence-transformers" else "5.24.1",
                constraint_path=c1,
            )
            self.assertEqual(len(cmds_old), 1, msg=str(cmds_old))
            self.assertIn("-c", cmds_old[0])
            self.assertIn(c1, cmds_old[0])
            self.assertIn("sentence-transformers>=6.1.0", cmds_old[0])

            # 2) Already 6.1.0 -> NO upgrade command
            cmds_ok: List[List[str]] = []
            c2 = os.path.join(tmp, "c2.txt")
            drive_sync.ensure_pip_packages(
                {"sentence_transformers": "sentence-transformers>=6.1.0", "gguf": "gguf"},
                min_transformers="5.6.0",
                runner_fn=lambda cmd: cmds_ok.append(list(cmd)),
                inspect_fn=lambda: colab_env,
                find_spec_fn=lambda _mod: object(),
                dist_version_fn=lambda pkg: "6.1.0" if pkg == "sentence-transformers" else "5.24.1",
                constraint_path=c2,
            )
            self.assertEqual(cmds_ok, [])

    def test_p14_copy_processor_metadata_preserves_merged_and_st_oserror_fallback(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            src_st = os.path.join(tmp, "embed_src")
            out_merged = os.path.join(tmp, "b2_merged")
            os.makedirs(os.path.join(src_st, "1_Pooling"), exist_ok=True)
            os.makedirs(os.path.join(src_st, "2_Normalize"), exist_ok=True)
            os.makedirs(out_merged, exist_ok=True)

            # Populate source HF/ST repo files mirroring google/embeddinggemma-2
            with open(os.path.join(src_st, "modules.json"), "w", encoding="utf-8") as mf:
                json.dump(
                    [
                        {"idx": 0, "name": "0", "path": "", "type": "sentence_transformers.models.Transformer"},
                        {"idx": 1, "name": "1", "path": "1_Pooling", "type": "sentence_transformers.models.Pooling"},
                        {"idx": 2, "name": "2", "path": "2_Normalize", "type": "sentence_transformers.models.Normalize"},
                    ],
                    mf,
                )
            with open(os.path.join(src_st, "1_Pooling", "config.json"), "w", encoding="utf-8") as pf:
                json.dump({"pooling_mode_mean_tokens": True, "word_embedding_dimension": 768}, pf)
            with open(os.path.join(src_st, "2_Normalize", "config.json"), "w", encoding="utf-8") as nf:
                json.dump({}, nf)
            for fname, payload in (
                ("preprocessor_config.json", '{"processor_class": "Gemma4Processor"}'),
                ("processor_config.json", '{"processor_class": "Gemma4Processor"}'),
                ("chat_template.jinja", "{% for m in messages %}{{ m.content }}{% endfor %}"),
                ("special_tokens_map.json", '{"eos_token": "<eos>"}'),
                ("config.json", '{"source": "base"}'),
                (".gitattributes", "*.safetensors filter=lfs"),
                ("README.md", "# model card"),
            ):
                with open(os.path.join(src_st, fname), "w", encoding="utf-8") as wf:
                    wf.write(payload)
            for wname in ("model.safetensors", "model.safetensors.index.json", "pytorch_model.bin"):
                with open(os.path.join(src_st, wname), "wb") as bf:
                    bf.write(b"BASE_WEIGHT_OR_INDEX")

            # Existing merged B2 weights + merged config MUST NOT be overwritten
            with open(os.path.join(out_merged, "config.json"), "w", encoding="utf-8") as wf:
                wf.write('{"source": "merged_b2"}')
            with open(os.path.join(out_merged, "model-00001-of-00001.safetensors"), "wb") as bf:
                bf.write(b"MERGED_WEIGHTS")

            p14_a100._copy_or_write_st_pooling_metadata(src_st, out_merged)

            for expected_meta in (
                "preprocessor_config.json",
                "processor_config.json",
                "chat_template.jinja",
                "special_tokens_map.json",
                "modules.json",
                os.path.join("1_Pooling", "config.json"),
                os.path.join("2_Normalize", "config.json"),
            ):
                self.assertTrue(
                    os.path.isfile(os.path.join(out_merged, expected_meta)),
                    msg=f"Missing copied metadata: {expected_meta}",
                )
            with open(os.path.join(out_merged, "config.json"), "r", encoding="utf-8") as rf:
                self.assertEqual(json.load(rf), {"source": "merged_b2"})
            with open(os.path.join(out_merged, "model-00001-of-00001.safetensors"), "rb") as rf:
                self.assertEqual(rf.read(), b"MERGED_WEIGHTS")
            for forbidden in (
                "model.safetensors",
                "model.safetensors.index.json",
                "pytorch_model.bin",
                ".gitattributes",
                "README.md",
            ):
                self.assertFalse(
                    os.path.exists(os.path.join(out_merged, forbidden)),
                    msg=f"Forbidden file leaked into merged dir: {forbidden}",
                )

            # Verify SentenceTransformer OSError falls back smoothly to pure-text AutoModel + 768d projection
            class _FakeTensor:
                def __init__(self, arr: np.ndarray) -> None:
                    self.arr = np.asarray(arr)

                @property
                def shape(self) -> Tuple[int, ...]:
                    return self.arr.shape

                def float(self) -> "_FakeTensor":
                    return _FakeTensor(self.arr.astype(np.float32))

                def unsqueeze(self, axis: int) -> "_FakeTensor":
                    return _FakeTensor(np.expand_dims(self.arr, axis=axis))

                def sum(self, dim: int) -> "_FakeTensor":
                    return _FakeTensor(self.arr.sum(axis=dim))

                def clamp(self, min: float = 1e-6) -> "_FakeTensor":
                    return _FakeTensor(np.maximum(self.arr, min))

                def cpu(self) -> "_FakeTensor":
                    return self

                def numpy(self) -> np.ndarray:
                    return np.asarray(self.arr, dtype=np.float32)

                def __getitem__(self, item: Any) -> "_FakeTensor":
                    return _FakeTensor(self.arr[item])

                def __mul__(self, other: Any) -> "_FakeTensor":
                    val = other.arr if isinstance(other, _FakeTensor) else other
                    return _FakeTensor(self.arr * val)

                def __truediv__(self, other: Any) -> "_FakeTensor":
                    val = other.arr if isinstance(other, _FakeTensor) else other
                    return _FakeTensor(self.arr / val)

            class _FakeBatch(dict):
                def to(self, _device: str) -> "_FakeBatch":
                    return self

            class _FakeTokenizer:
                @classmethod
                def from_pretrained(cls, *_a: Any, **_kw: Any) -> "_FakeTokenizer":
                    return cls()

                def __call__(self, batch: Sequence[str], **_kw: Any) -> _FakeBatch:
                    n = len(batch)
                    ids = _FakeTensor(np.arange(1, n * 3 + 1, dtype=np.int64).reshape(n, 3))
                    mask = _FakeTensor(np.ones((n, 3), dtype=np.float32))
                    return _FakeBatch({"input_ids": ids, "attention_mask": mask})

            class _FakeAutoModel:
                @classmethod
                def from_pretrained(cls, *_a: Any, **_kw: Any) -> "_FakeAutoModel":
                    return cls()

                def to(self, _device: str) -> "_FakeAutoModel":
                    return self

                def eval(self) -> "_FakeAutoModel":
                    return self

                def __call__(self, input_ids: _FakeTensor, attention_mask: _FakeTensor, return_dict: bool = True) -> Any:
                    b, t = input_ids.shape
                    hidden = np.zeros((b, t, 768), dtype=np.float32)
                    for row_i in range(b):
                        hidden[row_i, :, row_i % 256] = 1.0
                        hidden[row_i, :, (row_i + 10) % 256] = 0.5
                    return types.SimpleNamespace(last_hidden_state=_FakeTensor(hidden))

            class _FailingST:
                def __init__(self, *_a: Any, **_kw: Any) -> None:
                    raise OSError("missing Gemma4Processor config")

            fake_torch = types.ModuleType("torch")
            fake_torch.bfloat16 = "bfloat16"
            fake_torch.float32 = "float32"
            fake_torch.cuda = types.SimpleNamespace(is_available=lambda: False)
            fake_torch.inference_mode = lambda: contextlib.nullcontext()

            fake_st = types.ModuleType("sentence_transformers")
            fake_st.SentenceTransformer = _FailingST

            fake_tf = types.ModuleType("transformers")
            fake_tf.AutoModel = _FakeAutoModel
            fake_tf.AutoTokenizer = _FakeTokenizer

            stdout_buf = io.StringIO()
            with (
                mock.patch.dict(
                    sys.modules,
                    {"torch": fake_torch, "sentence_transformers": fake_st, "transformers": fake_tf},
                ),
                contextlib.redirect_stdout(stdout_buf),
            ):
                vecs = p14_a100.encode_texts_hf_embeddinggemma2(["query1", "query2"], out_merged)
            self.assertIn("[P14 EMBED WARN] SentenceTransformer load failed", stdout_buf.getvalue())
            self.assertEqual(vecs.shape, (2, 256))
            self.assertEqual(vecs.dtype, np.float32)
            self.assertTrue(np.allclose(np.linalg.norm(vecs.astype(np.float64), axis=1), 1.0, atol=1e-5))

            # Verify stage_train_lora_b2 post-merge resume fast-path when b2_gguf & merged HF dir exist
            db_path = os.path.join(tmp, "mini.db")
            create_mini_lexicon_db(db_path, use_fts5=False)
            sync_dir = os.path.join(tmp, "sync")
            os.makedirs(sync_dir, exist_ok=True)
            g4_jsonl = os.path.join(sync_dir, "g4_concepts.jsonl")
            a100_jsonl = os.path.join(sync_dir, "a100_concepts.jsonl")
            pairs_jsonl = os.path.join(sync_dir, "a100_p14_train_pairs.jsonl")
            open(g4_jsonl, "w", encoding="utf-8").close()
            open(a100_jsonl, "w", encoding="utf-8").close()
            with open(pairs_jsonl, "w", encoding="utf-8") as pf:
                pf.write(json.dumps({"query": "q1", "lemma": "pant", "positive_doc": "d1", "is_replay": False}) + "\n")
                pf.write(json.dumps({"query": "q2", "lemma": "tog", "positive_doc": "d2", "is_replay": True}) + "\n")

            resume_merged = os.path.join(tmp, "resume_merged")
            os.makedirs(resume_merged, exist_ok=True)
            with open(os.path.join(resume_merged, "config.json"), "w", encoding="utf-8") as wf:
                wf.write('{"source": "merged_b2"}')
            with open(os.path.join(resume_merged, "model.safetensors"), "wb") as bf:
                bf.write(b"WEIGHTS")
            b2_gguf = os.path.join(sync_dir, "b2.gguf")
            drive_sync.atomic_write_bytes(b2_gguf, b"GGUF_VERIFIED", write_sha256=True)
            b2_emb = os.path.join(sync_dir, "b2.emb")

            b2_args = p14_a100.build_arg_parser().parse_args(
                [
                    "--stage",
                    "train_lora_b2",
                    "--db-path",
                    db_path,
                    "--sync-root",
                    sync_dir,
                    "--embed-model",
                    src_st,
                    "--g4-concepts-jsonl",
                    g4_jsonl,
                    "--a100-concepts-jsonl",
                    a100_jsonl,
                    "--train-pairs-jsonl",
                    pairs_jsonl,
                    "--lora-out-dir",
                    resume_merged,
                    "--candidate-gguf",
                    b2_gguf,
                    "--candidate-emb",
                    b2_emb,
                ]
            )
            rep = p14_a100.stage_train_lora_b2(
                b2_args,
                py_encoder_fn=lambda ts, _: _deterministic_text_embedder(ts, 256),
                gguf_encoder_fn=lambda ts, _: _deterministic_text_embedder(ts, 256),
            )
            self.assertTrue(rep["train"].get("skipped_trainer"))
            self.assertTrue(rep["train"].get("resumed_from_verified_gguf"))
            self.assertTrue(os.path.isfile(os.path.join(resume_merged, "preprocessor_config.json")))
            self.assertEqual(rep["candidate_emb"]["count"], 25)

    def test_p15_from_pretrained_dtype_compat_transformers_5_24(self) -> None:
        seen_calls: List[Tuple[str, Dict[str, Any]]] = []

        class _Transformers5Model:
            @classmethod
            def from_pretrained(cls, name: str, **kwargs: Any) -> Tuple[str, str, Dict[str, Any]]:
                if "torch_dtype" in kwargs:
                    raise TypeError("from_pretrained() got an unexpected keyword argument 'torch_dtype'")
                seen_calls.append(("v5", dict(kwargs)))
                return ("v5", name, kwargs)

        class _LegacyTransformersModel:
            @classmethod
            def from_pretrained(cls, name: str, **kwargs: Any) -> Tuple[str, str, Dict[str, Any]]:
                if "dtype" in kwargs:
                    raise TypeError("from_pretrained() got an unexpected keyword argument 'dtype'")
                seen_calls.append(("legacy", dict(kwargs)))
                return ("legacy", name, kwargs)

        out_v5 = p15._from_pretrained_with_dtype(_Transformers5Model, "m5", dtype="mock_bf16", device_map="auto")
        self.assertEqual(out_v5[0], "v5")
        self.assertEqual(out_v5[2]["dtype"], "mock_bf16")

        out_legacy = p15._from_pretrained_with_dtype(_LegacyTransformersModel, "m4", dtype="mock_bf16", device_map="auto")
        self.assertEqual(out_legacy[0], "legacy")
        self.assertEqual(out_legacy[2]["torch_dtype"], "mock_bf16")

        # Verify MetricX24Scorer._lazy_load loads google/mt5-xl tokenizer directly (no legacy=False,
        # never loading dummy 104-token T5Tokenizer from metricx repo) and passes dtype= + attn_implementation=eager
        class _FakeMT5:
            called_kwargs: Dict[str, Any] = {}

            @classmethod
            def from_pretrained(cls, _name: str, **kwargs: Any) -> Any:
                if "torch_dtype" in kwargs:
                    raise TypeError("got an unexpected keyword argument 'torch_dtype'")
                _FakeMT5.called_kwargs = dict(kwargs)
                return types.SimpleNamespace(
                    config=types.SimpleNamespace(tie_word_embeddings=True),
                    eval=lambda: None,
                )

        class _FakeTok:
            called_names: List[str] = []
            called_kwargs: List[Dict[str, Any]] = []

            @classmethod
            def from_pretrained(cls, name: str, **kwargs: Any) -> Any:
                cls.called_names.append(name)
                cls.called_kwargs.append(dict(kwargs))
                return types.SimpleNamespace(
                    vocab_size=250100,
                    eos_token_id=1,
                    pad_token_id=0,
                    unk_token_id=2,
                    encode=lambda _txt, **_kw: [10, 20, 30, 40, 50, 60, 70, 1],
                )

        fake_torch = types.ModuleType("torch")
        fake_torch.bfloat16 = "mock_bf16"
        fake_tf = types.ModuleType("transformers")
        fake_tf.AutoTokenizer = _FakeTok
        fake_tf.MT5ForConditionalGeneration = _FakeMT5

        scorer = p15.MetricX24Scorer()
        with mock.patch.dict(sys.modules, {"torch": fake_torch, "transformers": fake_tf, "sentencepiece": None}):
            scorer._lazy_load()

        self.assertIsNotNone(scorer._model)
        self.assertIsNotNone(scorer._tok)
        self.assertEqual(_FakeTok.called_names, [p15.METRICX_TOKENIZER_ID])
        self.assertNotIn("legacy", _FakeTok.called_kwargs[0])
        self.assertEqual(_FakeMT5.called_kwargs.get("dtype"), "mock_bf16")
        self.assertEqual(_FakeMT5.called_kwargs.get("attn_implementation"), "eager")
        self.assertFalse(scorer._model.config.tie_word_embeddings)

        # Verify stage_a100_train_and_export and p15 module use _from_pretrained_with_dtype without bare torch_dtype=
        train_src = inspect.getsource(p15.stage_a100_train_and_export)
        self.assertIn("_from_pretrained_with_dtype", train_src)
        self.assertNotIn("torch_dtype=", train_src)
        with open(os.path.join(SCRIPT_DIR, "p15_g4_a100_mt_distill.py"), "r", encoding="utf-8") as rf:
            p15_src = rf.read()
        for call_pat in (
            "MT5ForConditionalGeneration.from_pretrained",
            "AutoModelForCausalLM.from_pretrained",
        ):
            self.assertNotIn(call_pat, p15_src, msg=f"Unexpected direct {call_pat} in p15_g4_a100_mt_distill.py")

    def test_p15_metricx_v5_dummy_vocab_guard_empty_mbr_guard_and_local_gguf_staging(self) -> None:
        # 1. Dummy 104-token tokenizer and high-<unk> tokenizer MUST be rejected
        dummy_tok = types.SimpleNamespace(
            vocab_size=104,
            eos_token_id=1,
            pad_token_id=0,
            unk_token_id=2,
            encode=lambda _txt, **_kw: [2, 2, 2, 2, 2, 2, 2, 1],
        )
        with self.assertRaises(RuntimeError):
            p15.MetricX24Scorer._validate_tokenizer(dummy_tok, "google/metricx-24-dummy")

        high_unk_tok = types.SimpleNamespace(
            vocab_size=250100,
            eos_token_id=1,
            pad_token_id=0,
            unk_token_id=2,
            encode=lambda _txt, **_kw: [2, 2, 2, 2, 2, 2, 1],
        )
        with self.assertRaises(RuntimeError):
            p15.MetricX24Scorer._validate_tokenizer(high_unk_tok, "broken_spm")

        # 2. MetricX-24 self-calibration sanity check: fail on flat/inverted scores, pass on good<bad
        class _FakeScoreTensor:
            def __init__(self, vals: List[float]) -> None:
                self.vals = list(vals)

            def float(self) -> "_FakeScoreTensor":
                return self

            def clamp(self, lo: float, hi: float) -> "_FakeScoreTensor":
                return _FakeScoreTensor([max(lo, min(hi, float(v))) for v in self.vals])

            def cpu(self) -> "_FakeScoreTensor":
                return self

            def tolist(self) -> List[float]:
                return list(self.vals)

        class _FakeLogits:
            def __init__(self, scores: List[float]) -> None:
                self._scores = scores

            def __getitem__(self, idx: Any) -> _FakeScoreTensor:
                self._test_idx = idx
                return _FakeScoreTensor(self._scores)

        class _FakeCalibModel:
            def __init__(self, scores_pair: List[float]) -> None:
                self._scores_pair = scores_pair
                self.config = types.SimpleNamespace(tie_word_embeddings=True)
                self.shared = types.SimpleNamespace(weight=types.SimpleNamespace(device="cpu", data_ptr=lambda: 1001))
                self.lm_head = types.SimpleNamespace(weight=types.SimpleNamespace(device="cpu", data_ptr=lambda: 2002))

            def eval(self) -> None:
                return None

            def __call__(self, input_ids: Any, **_kw: Any) -> Any:
                n = len(input_ids.data)
                return types.SimpleNamespace(logits=_FakeLogits(self._scores_pair[:n]))

        import contextlib

        class _FakeInputTensor:
            def __init__(self, data: Any) -> None:
                self.data = data

        fake_torch = types.ModuleType("torch")
        fake_torch.bfloat16 = "mock_bf16"
        fake_torch.long = "mock_long"
        fake_torch.tensor = lambda data, **_kw: _FakeInputTensor(data)
        fake_torch.zeros = lambda shape, **_kw: _FakeInputTensor([[0] * shape[1] for _ in range(shape[0])])
        fake_torch.inference_mode = contextlib.nullcontext

        calib_scores_state: Dict[str, List[float]] = {"pair": [18.0, 18.0]}

        class _FakeCalibMT5:
            @classmethod
            def from_pretrained(cls, _name: str, **kwargs: Any) -> Any:
                if "attn_implementation" in kwargs:
                    raise TypeError("unexpected keyword argument 'attn_implementation'")
                return _FakeCalibModel(calib_scores_state["pair"])

        class _FakeValidTok:
            @classmethod
            def from_pretrained(cls, _name: str, **_kw: Any) -> Any:
                return types.SimpleNamespace(
                    vocab_size=250100,
                    eos_token_id=1,
                    pad_token_id=0,
                    unk_token_id=2,
                    encode=lambda _txt, **_kw: [10, 20, 30, 40, 50, 60, 1],
                )

        fake_tf = types.ModuleType("transformers")
        fake_tf.AutoTokenizer = _FakeValidTok
        fake_tf.MT5ForConditionalGeneration = _FakeCalibMT5

        with mock.patch.dict(sys.modules, {"torch": fake_torch, "transformers": fake_tf, "sentencepiece": None}):
            bad_scorer = p15.MetricX24Scorer()
            with self.assertRaises(RuntimeError):
                bad_scorer._lazy_load()

            calib_scores_state["pair"] = [0.8, 19.2]
            good_scorer = p15.MetricX24Scorer()
            good_scorer._lazy_load()
            self.assertFalse(good_scorer._model.config.tie_word_embeddings)

        # 3. stage_qe_mbr_filter MUST raise RuntimeError when 100% of items fail MetricX-24 (kept == 0)
        with tempfile.TemporaryDirectory() as tmp:
            cand_qwen = os.path.join(tmp, "qwen.jsonl")
            mbr_out = os.path.join(tmp, "mbr_out.jsonl")
            with open(cand_qwen, "w", encoding="utf-8") as wf:
                wf.write(
                    json.dumps(
                        {
                            "sample_id": "s_bad",
                            "kind": "p11_asr_real",
                            "noisy_src": "Vi modes halv fire",
                            "clean_src": "Vi mødes halv fire",
                            "target_lang": "中文",
                            "candidate": "我们03:30见。",
                            "teacher_model": "Qwen3.8-27B",
                        },
                        ensure_ascii=False,
                    )
                    + "\n"
                )
            mbr_args = p15.build_arg_parser().parse_args(
                [
                    "--stage",
                    "qe_mbr_filter",
                    "--sync-root",
                    tmp,
                    "--zh-gold-jsonl",
                    cand_qwen,
                    "--mbr-gold-jsonl",
                    mbr_out,
                    "--max-metricx",
                    "3.0",
                ]
            )
            with self.assertRaises(RuntimeError):
                p15.stage_qe_mbr_filter(mbr_args, metricx_score_fn=lambda triples: [15.0] * len(triples))

            # 4. stage_a100_build_mix MUST raise RuntimeError when mbr_gold_jsonl has 0 ASR or 0 OCR rows
            clean_p = os.path.join(tmp, "clean.jsonl")
            with open(clean_p, "w", encoding="utf-8") as wf:
                wf.write(
                    json.dumps(
                        {
                            "sample_id": "c0",
                            "kind": "clean_parallel",
                            "src_lang": "da",
                            "clean_src": "Godmorgen",
                            "target_lang": "中文",
                            "gold_translation": "早上好",
                        },
                        ensure_ascii=False,
                    )
                    + "\n"
                )
            empty_mbr = os.path.join(tmp, "empty_mbr.jsonl")
            with open(empty_mbr, "w", encoding="utf-8") as wf:
                wf.write("")
            mix_args = p15.build_arg_parser().parse_args(
                [
                    "--stage",
                    "a100_build_mix",
                    "--sync-root",
                    tmp,
                    "--clean-parallel-jsonl",
                    clean_p,
                    "--mbr-gold-jsonl",
                    empty_mbr,
                    "--mix-jsonl",
                    os.path.join(tmp, "mix.jsonl"),
                    "--total-samples",
                    "20",
                ]
            )
            with self.assertRaises(RuntimeError):
                p15.stage_a100_build_mix(mix_args)

            # 5. export_p15_gguf_tiers_atomic local_work_dir: F16 & .part live ONLY in local_stage,
            # finalized tiers + .sha256 copied atomically to drive_out, temp F16 cleaned up, and 2nd run skips!
            local_stage = os.path.join(tmp, "local_stage")
            drive_out = os.path.join(tmp, "drive_out")
            bin_dir = os.path.join(tmp, "bin")
            os.makedirs(bin_dir, exist_ok=True)
            calib_txt = os.path.join(tmp, "calib.txt")
            with open(calib_txt, "w", encoding="utf-8") as wf:
                wf.write("hello\n")

            cmds: List[List[str]] = []

            def staged_runner(cmd: List[str]) -> None:
                cmds.append(cmd)
                # Confirm Drive destination never holds temporary F16 GGUF at any point!
                self.assertFalse(os.path.exists(os.path.join(drive_out, "Hy-MT3-1.8B-DKApp-P15-F16.gguf")))
                if "--outfile" in cmd:
                    out_target = cmd[cmd.index("--outfile") + 1]
                elif "-o" in cmd:
                    out_target = cmd[cmd.index("-o") + 1]
                else:
                    out_target = cmd[-2]
                self.assertTrue(os.path.abspath(out_target).startswith(os.path.abspath(local_stage)))
                self.assertFalse(os.path.abspath(out_target).startswith(os.path.abspath(drive_out)))
                with open(out_target, "wb") as bf:
                    bf.write(b"STAGED_" + os.path.basename(out_target).encode("utf-8"))

            res_map = p15.export_p15_gguf_tiers_atomic(
                "merged",
                drive_out,
                bin_dir,
                calib_txt,
                tiers=("Q8_0", "Q4_K_M", "IQ4_XS"),
                local_work_dir=local_stage,
                runner_fn=staged_runner,
            )
            self.assertEqual(len(cmds), 5)
            self.assertEqual(set(res_map.keys()), {"Q8_0", "Q4_K_M", "IQ4_XS"})
            for qtype in ("Q8_0", "Q4_K_M", "IQ4_XS"):
                drv_file = os.path.join(drive_out, f"Hy-MT3-1.8B-DKApp-{qtype}.gguf")
                self.assertTrue(drive_sync.verify_artifact_sha256(drv_file))
                self.assertFalse(os.path.exists(os.path.join(local_stage, f"Hy-MT3-1.8B-DKApp-{qtype}.gguf")))
            self.assertTrue(drive_sync.verify_artifact_sha256(os.path.join(drive_out, "p15_imatrix.dat")))
            self.assertFalse(os.path.exists(os.path.join(drive_out, "Hy-MT3-1.8B-DKApp-P15-F16.gguf")))
            self.assertFalse(os.path.exists(os.path.join(local_stage, "Hy-MT3-1.8B-DKApp-P15-F16.gguf")))

            # Second run MUST skip all 5 steps when final Drive tiers are verified!
            cmds.clear()
            p15.export_p15_gguf_tiers_atomic(
                "merged",
                drive_out,
                bin_dir,
                calib_txt,
                tiers=("Q8_0", "Q4_K_M", "IQ4_XS"),
                local_work_dir=local_stage,
                runner_fn=staged_runner,
            )
            self.assertEqual(len(cmds), 0)

    def test_p15_sentencepiece_mt5_tokenizer_encode_padding_and_fallback(self) -> None:
        seen_model_files: List[str] = []

        class _FakeSentencePieceProcessor:
            def __init__(self, model_file: str) -> None:
                seen_model_files.append(model_file)

            def get_piece_size(self) -> int:
                return 250100

            def encode_as_ids(self, text: str) -> List[int]:
                if "long" in text:
                    return [101, 102, 103, 104, 105, 106]
                return [201, 202]

        fake_sp = types.ModuleType("sentencepiece")
        fake_sp.SentencePieceProcessor = _FakeSentencePieceProcessor

        hub_downloads: List[Tuple[str, str]] = []
        with tempfile.TemporaryDirectory() as tmp:
            local_spm_dir = os.path.join(tmp, "local_mt5")
            os.makedirs(local_spm_dir, exist_ok=True)
            local_spm_file = os.path.join(local_spm_dir, "spiece.model")
            with open(local_spm_file, "wb") as wf:
                wf.write(b"SPM")

            json_only_dir = os.path.join(tmp, "json_only")
            os.makedirs(json_only_dir, exist_ok=True)
            with open(os.path.join(json_only_dir, "tokenizer.json"), "w", encoding="utf-8") as wf:
                wf.write("{}")

            def fake_hf_hub_download(repo_id: str, filename: str) -> str:
                hub_downloads.append((repo_id, filename))
                return local_spm_file

            fake_hub = types.ModuleType("huggingface_hub")
            fake_hub.hf_hub_download = fake_hf_hub_download

            with mock.patch.dict(sys.modules, {"sentencepiece": fake_sp, "huggingface_hub": fake_hub}):
                tok = p15._SentencePieceMt5Tokenizer(local_spm_file)
                self.assertEqual(tok.pad_token_id, 0)
                self.assertEqual(tok.eos_token_id, 1)
                self.assertEqual(tok.unk_token_id, 2)
                self.assertEqual(tok.vocab_size, 250100)
                self.assertEqual(len(tok), 250100)

                # Truncation keeps max_length-1 content IDs and appends eos_token_id=1
                self.assertEqual(tok.encode("long text", truncation=True, max_length=4), [101, 102, 103, 1])
                self.assertEqual(tok.encode("short", truncation=True, max_length=1536), [201, 202, 1])

                # prepare_mt5_input_ids strips trailing EOS and pads with 0
                padded, masks = p15.MetricX24Scorer.prepare_mt5_input_ids(tok, ["long text", "short"], 4)
                self.assertEqual(padded, [[101, 102, 103], [201, 202, 0]])
                self.assertEqual(masks, [[1, 1, 1], [1, 1, 0]])

                # Local dir with spiece.model loads directly without hub download
                hub_downloads.clear()
                tok_local = p15.MetricX24Scorer._try_load_sentencepiece_tokenizer(local_spm_dir)
                self.assertIsNotNone(tok_local)
                self.assertEqual(hub_downloads, [])

                # Remote repo ID downloads spiece.model via hf_hub_download
                tok_remote = p15.MetricX24Scorer._try_load_sentencepiece_tokenizer("google/mt5-xl")
                self.assertIsNotNone(tok_remote)
                self.assertEqual(hub_downloads, [("google/mt5-xl", "spiece.model")])

                # Pure tokenizer.json directory returns None -> falls back to AutoTokenizer
                self.assertIsNone(p15.MetricX24Scorer._try_load_sentencepiece_tokenizer(json_only_dir))

    def test_p15_metricx_untied_mt5_config_and_lm_head_shard_hotfix(self) -> None:
        class _FakeParam:
            def __init__(
                self,
                rows: Dict[int, List[float]],
                *,
                ptr: int,
                device: str = "cuda:0",
                dtype: str = "mock_bf16",
                requires_grad: bool = True,
            ) -> None:
                self.rows = {k: list(v) for k, v in rows.items()}
                self._ptr = ptr
                self.device = device
                self.dtype = dtype
                self.requires_grad = requires_grad

            def data_ptr(self) -> int:
                return self._ptr

            def __getitem__(self, idx: int) -> "_FakeParam":
                return _FakeParam({0: self.rows[idx]}, ptr=self._ptr, device=self.device, dtype=self.dtype)

            def to(self, device: Any = None, dtype: Any = None) -> "_FakeParam":
                return _FakeParam(
                    self.rows,
                    ptr=self._ptr + 1000,
                    device=device or self.device,
                    dtype=dtype or self.dtype,
                    requires_grad=self.requires_grad,
                )

        class _FakeScoreTensor:
            def __init__(self, vals: List[float]) -> None:
                self.vals = list(vals)

            def float(self) -> "_FakeScoreTensor":
                return self

            def clamp(self, lo: float, hi: float) -> "_FakeScoreTensor":
                return _FakeScoreTensor([max(lo, min(hi, float(v))) for v in self.vals])

            def cpu(self) -> "_FakeScoreTensor":
                return self

            def tolist(self) -> List[float]:
                return list(self.vals)

        class _FakeInputTensor:
            def __init__(self, data: Any) -> None:
                self.data = data

        class _ForcedTiedMT5Config:
            seen_configs: List[Any] = []

            @classmethod
            def from_pretrained(cls, _name: str) -> Any:
                # Simulates transformers 5.24.1 MT5Config.__post_init__ forcing tie_word_embeddings=True
                cfg = types.SimpleNamespace(tie_word_embeddings=True)
                cls.seen_configs.append(cfg)
                return cfg

        shared_row = [0.25, -0.5]
        true_head_row = [4.0, 8.0]
        state_holder: Dict[str, Any] = {"simulate_tied": False, "seen_prompts": [], "hub_calls": [], "loaded_shards": []}

        class _FakeBaseMT5:
            last_instance: Any = None
            last_kwargs: Dict[str, Any] = {}
            last_subclass_tied_keys: Any = None

            def __init__(self, config: Any, tied_mode: bool) -> None:
                self.config = config
                sh_w = _FakeParam({p15.METRICX_SENTINEL_ID: shared_row}, ptr=1111)
                if tied_mode:
                    # Simulate distinct tensor ptr but identical row values copied from shared.weight
                    lm_w = _FakeParam({p15.METRICX_SENTINEL_ID: shared_row}, ptr=2222)
                else:
                    lm_w = _FakeParam({p15.METRICX_SENTINEL_ID: true_head_row}, ptr=3333)
                self.shared = types.SimpleNamespace(weight=sh_w)
                self.lm_head = types.SimpleNamespace(weight=lm_w)

            def _tie_or_clone_weights(self, output_embeddings: Any, input_embeddings: Any) -> None:
                output_embeddings.weight = input_embeddings.weight

            def tie_weights(self, *_args: Any, **_kwargs: Any) -> None:
                # Simulate aggressive transformers tie_weights trying to alias lm_head to shared
                self.lm_head.weight = self.shared.weight

            def eval(self) -> None:
                return None

            def __call__(self, input_ids: Any, **_kw: Any) -> Any:
                # Verify self-calibration probes and return realistic scores when head is restored
                scores = [1.2 if "哥本哈根是丹麦的首都" in p else 16.5 for p in state_holder["seen_prompts"][-len(input_ids.data) :]]
                return types.SimpleNamespace(
                    logits={slice(None): None} if False else type(
                        "_Logits",
                        (),
                        {"__getitem__": lambda _s, _idx: _FakeScoreTensor(scores)},
                    )()
                )

            @classmethod
            def from_pretrained(cls, _name: str, **kwargs: Any) -> Any:
                if "attn_implementation" in kwargs:
                    raise ValueError("attn_implementation='eager' rejected in mock")
                _FakeBaseMT5.last_kwargs = dict(kwargs)
                _FakeBaseMT5.last_subclass_tied_keys = dict(getattr(cls, "_tied_weights_keys", {}))
                inst = cls.__new__(cls)
                _FakeBaseMT5.__init__(inst, kwargs["config"], state_holder["simulate_tied"])
                # Exercise subclass _tie_or_clone_weights and tie_weights hooks
                inst._tie_or_clone_weights(inst.lm_head, inst.shared)
                inst.tie_weights()
                _FakeBaseMT5.last_instance = inst
                return inst

        class _FakeValidTok:
            @classmethod
            def from_pretrained(cls, _name: str, **_kw: Any) -> Any:
                return types.SimpleNamespace(
                    vocab_size=250100,
                    eos_token_id=1,
                    pad_token_id=0,
                    unk_token_id=2,
                    encode=lambda txt, **_kw: (
                        state_holder["seen_prompts"].append(txt) or [10, 20, 30, 40, 50, 60, 1]
                    ),
                )

        fake_torch = types.ModuleType("torch")
        fake_torch.bfloat16 = "mock_bf16"
        fake_torch.long = "mock_long"
        fake_torch.tensor = lambda data, **_kw: _FakeInputTensor(data)
        fake_torch.zeros = lambda shape, **_kw: _FakeInputTensor([[0] * shape[1] for _ in range(shape[0])])
        fake_torch.inference_mode = contextlib.nullcontext
        fake_torch.equal = lambda a, b: getattr(a, "rows", None) == getattr(b, "rows", None)
        fake_torch.nn = types.SimpleNamespace(
            Parameter=lambda data, requires_grad=True: _FakeParam(
                data.rows, ptr=9999, device=data.device, dtype=data.dtype, requires_grad=requires_grad
            )
        )
        fake_torch.load = lambda path, map_location="cpu": (
            state_holder["loaded_shards"].append((path, map_location))
            or {"lm_head.weight": _FakeParam({p15.METRICX_SENTINEL_ID: true_head_row}, ptr=5555, device="cpu")}
        )

        fake_tf = types.ModuleType("transformers")
        fake_tf.AutoTokenizer = _FakeValidTok
        fake_tf.MT5Config = _ForcedTiedMT5Config
        fake_tf.MT5ForConditionalGeneration = _FakeBaseMT5

        with tempfile.TemporaryDirectory() as tmp:
            fake_hub_shard = os.path.join(tmp, "hub_shard.bin")
            with open(fake_hub_shard, "wb") as wf:
                wf.write(b"HUB")

            fake_hub = types.ModuleType("huggingface_hub")
            fake_hub.hf_hub_download = lambda repo, fname: (
                state_holder["hub_calls"].append((repo, fname)) or fake_hub_shard
            )

            with mock.patch.dict(
                sys.modules,
                {
                    "torch": fake_torch,
                    "transformers": fake_tf,
                    "huggingface_hub": fake_hub,
                    "sentencepiece": None,
                },
            ):
                # 1. Clean untied load: cfg.tie_word_embeddings=False passed in, lm_head excluded from _tied_weights_keys
                state_holder["simulate_tied"] = False
                scorer1 = p15.MetricX24Scorer()
                scorer1._lazy_load()
                self.assertFalse(_FakeBaseMT5.last_kwargs["config"].tie_word_embeddings)
                self.assertEqual(
                    _FakeBaseMT5.last_subclass_tied_keys,
                    {
                        "encoder.embed_tokens.weight": "shared.weight",
                        "decoder.embed_tokens.weight": "shared.weight",
                    },
                )
                self.assertNotIn("lm_head.weight", _FakeBaseMT5.last_subclass_tied_keys)
                self.assertEqual(state_holder["hub_calls"], [])
                self.assertTrue(any("København er Danmarks hovedstad." in p for p in state_holder["seen_prompts"]))
                self.assertTrue(any("banana toaster purple 99999 @@@" in p for p in state_holder["seen_prompts"]))

                # 2. Tied sentinel hotfix via Hub shard
                state_holder["simulate_tied"] = True
                stdout_buf = io.StringIO()
                with contextlib.redirect_stdout(stdout_buf):
                    scorer2 = p15.MetricX24Scorer()
                    scorer2._lazy_load()
                self.assertIn("[P15 METRICX HEAD RESTORED]", stdout_buf.getvalue())
                self.assertEqual(
                    state_holder["hub_calls"],
                    [(p15.METRICX_MODEL_ID, "pytorch_model-00003-of-00003.bin")],
                )
                self.assertEqual(scorer2._model.lm_head.weight.rows[p15.METRICX_SENTINEL_ID], true_head_row)
                self.assertFalse(scorer2._model.lm_head.weight.requires_grad)

                # 3. Local model directory reads local pytorch_model-00003-of-00003.bin directly
                local_model_dir = os.path.join(tmp, "local_metricx")
                os.makedirs(local_model_dir, exist_ok=True)
                local_shard = os.path.join(local_model_dir, "pytorch_model-00003-of-00003.bin")
                with open(local_shard, "wb") as wf:
                    wf.write(b"LOCAL")
                with open(os.path.join(local_model_dir, "tokenizer.json"), "w", encoding="utf-8") as wf:
                    wf.write("{}")
                state_holder["hub_calls"].clear()
                scorer3 = p15.MetricX24Scorer(model_name=local_model_dir)
                scorer3._lazy_load()
                self.assertEqual(state_holder["hub_calls"], [])
                self.assertEqual(state_holder["loaded_shards"][-1][0], local_shard)

    def test_run_logged_subprocess_streaming_tail_and_a100_wiring(self) -> None:
        caller_env = {"DKAPP_TEST_MARKER": "yes"}
        out_buf = io.StringIO()
        with contextlib.redirect_stdout(out_buf):
            rc = drive_sync.run_logged_subprocess(
                [
                    sys.executable,
                    "-c",
                    "import os, sys; print('unbuf=' + os.environ.get('PYTHONUNBUFFERED', ''), flush=True); "
                    "print('err_line', file=sys.stderr, flush=True)",
                ],
                env=caller_env,
            )
        self.assertEqual(rc, 0)
        self.assertNotIn("PYTHONUNBUFFERED", caller_env)
        self.assertIn("unbuf=1", out_buf.getvalue())
        self.assertIn("err_line", out_buf.getvalue())

        fail_buf = io.StringIO()
        fail_script = (
            "import sys\n"
            "for i in range(80):\n"
            "    print(f'line_{i:03d}')\n"
            "print('Traceback (most recent call last):\\nValueError: boom', file=sys.stderr)\n"
            "sys.exit(2)\n"
        )
        with contextlib.redirect_stdout(fail_buf):
            with self.assertRaises(subprocess.CalledProcessError) as ctx:
                drive_sync.run_logged_subprocess([sys.executable, "-c", fail_script])

        self.assertEqual(ctx.exception.returncode, 2)
        self.assertIn("line_079", fail_buf.getvalue())
        self.assertIn("line_079", ctx.exception.output)
        self.assertIn("ValueError: boom", str(ctx.exception))
        self.assertNotIn("line_000", ctx.exception.output)
        self.assertNotIn("line_000", str(ctx.exception))

        # Verify colab_launch_a100.py Step 3 and Step 4 use ds.run_logged_subprocess exclusively
        with open(os.path.join(SCRIPT_DIR, "colab_launch_a100.py"), encoding="utf-8") as af:
            a100_src = af.read()
        step3_src = a100_src.split("# Step 3:", 1)[1]
        self.assertEqual(step3_src.count("ds.run_logged_subprocess("), 8)
        self.assertNotIn("subprocess.run(", step3_src)

    def test_a100_launcher_is_mbr_gold_ready_and_backfill_wiring(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            mbr_flag = os.path.join(tmp, "a100_p15_mbr_done.json")
            mbr_jsonl = os.path.join(tmp, "a100_p15_mbr_gold.jsonl")

            # Missing flag or JSONL -> False
            self.assertFalse(colab_launch_a100._is_mbr_gold_ready(mbr_flag, mbr_jsonl))
            drive_sync.atomic_write_json(mbr_flag, {"ok": True})
            self.assertFalse(colab_launch_a100._is_mbr_gold_ready(mbr_flag, mbr_jsonl))

            def _write_mbr_sample(n_asr: int, ocr_id_list: Sequence[str], *, corrupt_tail: bool = True) -> None:
                with open(mbr_jsonl, "wb") as wf:
                    for i in range(n_asr):
                        wf.write(
                            (
                                json.dumps(
                                    {
                                        "sample_id": f"asr_{i}",
                                        "kind": "p11_asr_real",
                                        "gold_translation": f"译文 {i}",
                                    },
                                    ensure_ascii=False,
                                )
                                + "\n"
                            ).encode("utf-8")
                        )
                    for idx, sid in enumerate(ocr_id_list):
                        wf.write(
                            (
                                json.dumps(
                                    {
                                        "sample_id": sid,
                                        "kind": "p12_ocr_noise",
                                        "target_lang": "中文" if idx % 2 == 0 else "英语",
                                        "gold_translation": f"OCR {idx}",
                                    },
                                    ensure_ascii=False,
                                )
                                + "\n"
                            ).encode("utf-8")
                        )
                    if corrupt_tail:
                        wf.write(b'{"sample_id": "broken_tail')

            # 1,500 ASR + 37 OCR IDs (with corrupt tail line) -> False
            _write_mbr_sample(1500, [f"ocr_{i}" for i in range(37)])
            self.assertFalse(colab_launch_a100._is_mbr_gold_ready(mbr_flag, mbr_jsonl))

            # 1,500 ASR + 2,000 OCR rows from only 1,000 unique IDs -> False
            _write_mbr_sample(1500, [f"ocr_{i}" for i in range(1000)] * 2)
            self.assertFalse(colab_launch_a100._is_mbr_gold_ready(mbr_flag, mbr_jsonl))

            # 1,500 ASR + 2,000 unique OCR IDs (with corrupt tail) -> True only when flag exists
            _write_mbr_sample(1500, [f"ocr_{i}" for i in range(2000)])
            self.assertTrue(colab_launch_a100._is_mbr_gold_ready(mbr_flag, mbr_jsonl))
            os.remove(mbr_flag)
            self.assertFalse(colab_launch_a100._is_mbr_gold_ready(mbr_flag, mbr_jsonl))

        with open(os.path.join(SCRIPT_DIR, "colab_launch_a100.py"), encoding="utf-8") as af:
            a100_src = af.read()
        for expected in (
            "_is_mbr_gold_ready",
            "[A100 P15 MBR BACKFILL]",
            '"--max-ocr-metricx"',
            '"12.0"',
            '"--min-ocr-mbr-unique-ids"',
            '"2200"',
        ):
            self.assertIn(expected, a100_src)

    def test_a100_launcher_p15_run_tag_isolation_and_dry_run(self) -> None:
        parsed = colab_launch_a100.parse_args(["--p15-run-tag", "p15_1", "--dry-run"])
        self.assertEqual(parsed.p15_run_tag, "p15_1")
        self.assertTrue(parsed.dry_run)
        self.assertEqual(colab_launch_a100.main(["--p15-run-tag", "p15_1", "--dry-run"]), 0)

        default_paths = colab_launch_a100.resolve_p15_run_paths("/sync", "")
        self.assertEqual(default_paths["p15_done_flag_name"], "a100_p15_done.json")
        self.assertEqual(default_paths["mix_jsonl"], os.path.join("/sync", "a100_p15_train_mix.jsonl"))
        self.assertEqual(default_paths["calib_txt"], os.path.join("/sync", "a100_p15_imatrix_calib.txt"))
        self.assertEqual(default_paths["checkpoint_dir"], os.path.join("/sync", "a100_p15_lora_ckpts"))
        self.assertEqual(default_paths["gguf_out_dir"], os.path.join("/sync", "a100_p15_gguf_out"))
        self.assertEqual(default_paths["eval_report_json"], os.path.join("/sync", "a100_p15_eval_ab_report.json"))
        self.assertEqual(default_paths["hf_out_dir"], "/content/p15_1p8b_out")
        self.assertEqual(default_paths["gguf_work_dir"], "/content/p15_gguf_work")

        tag_paths = colab_launch_a100.resolve_p15_run_paths("/sync", "p15_1")
        self.assertEqual(tag_paths["p15_done_flag_name"], "a100_p15_1_done.json")
        self.assertEqual(tag_paths["p15_done_flag"], os.path.join("/sync", "a100_p15_1_done.json"))
        self.assertEqual(tag_paths["mix_jsonl"], os.path.join("/sync", "a100_p15_1_train_mix.jsonl"))
        self.assertEqual(tag_paths["calib_txt"], os.path.join("/sync", "a100_p15_1_imatrix_calib.txt"))
        self.assertEqual(tag_paths["checkpoint_dir"], os.path.join("/sync", "a100_p15_1_lora_ckpts"))
        self.assertEqual(tag_paths["gguf_out_dir"], os.path.join("/sync", "a100_p15_1_gguf_out"))
        self.assertEqual(tag_paths["eval_report_json"], os.path.join("/sync", "a100_p15_1_eval_ab_report.json"))
        self.assertEqual(tag_paths["hf_out_dir"], "/content/p15_1_1p8b_out")
        self.assertEqual(tag_paths["gguf_work_dir"], "/content/p15_1_gguf_work")

        with self.assertRaises(ValueError):
            colab_launch_a100.resolve_p15_run_paths("/sync", "../escape")

        with open(os.path.join(SCRIPT_DIR, "colab_launch_a100.py"), encoding="utf-8") as af:
            a100_src = af.read()
        for expected in (
            '"--p15-run-tag"',
            "resolve_p15_run_paths",
            "a100_p15_harvest_done.json",
            "a100_p14_done.json",
            "g4_p15_done.json",
            "a100_p15_mbr_done.json",
            "a100_p15_mbr_gold.jsonl",
            "a100_p15_clean_parallel.jsonl",
            '"--db-path"',
            '"--total-samples"',
            '"40000"',
            '"--clean-ratio"',
            '"0.70"',
            '"--asr-ratio"',
            '"0.20"',
            '"--max-asr-cer"',
            '"0.35"',
            '"--max-asr-mix-metricx"',
            '"2.2"',
            '"--epochs"',
            '"1"',
            '"--lr"',
            '"5e-5"',
            '"--lora-r"',
            '"16"',
            '"--lora-alpha"',
            '"32"',
            '"--warmup-steps"',
            '"75"',
        ):
            self.assertIn(expected, a100_src)


if __name__ == "__main__":
    unittest.main(verbosity=2)
