#!/usr/bin/env python3
"""
Offline CPU unit & contract test suite for DKApp Milestone P16 (Xiaomi-OCR-0 Danish OCR).
Runs with zero GPUs, zero internet, and zero Google Drive required.
"""

from __future__ import annotations

import base64
import contextlib
import email.message
import inspect
import io
import json
import os
import pickle
import sqlite3
import subprocess
import sys
import tarfile
import tempfile
import types
import unittest
import urllib.error
from typing import Any, Dict, List, Mapping, Optional, Sequence
from unittest import mock

import numpy as np
from PIL import Image, ImageDraw

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if SCRIPT_DIR not in sys.path:
    sys.path.insert(0, SCRIPT_DIR)

import colab_launch_p16_g4  # noqa: E402
import p14_p15_drive_sync as ds  # noqa: E402
import p16_g4_label_and_curate as p16_label  # noqa: E402
import p16_g4_train_export_eval as p16_train  # noqa: E402
import p16_ocr_common as p16  # noqa: E402
import p16_prepare_ocr_dataset as p16_prep  # noqa: E402


def _create_mini_p14_lexicon_db(db_path: str) -> None:
    con = sqlite3.connect(db_path)
    cur = con.cursor()
    cur.executescript(
        """
        CREATE TABLE entries (
            id INTEGER PRIMARY KEY,
            lang TEXT NOT NULL,
            lemma TEXT NOT NULL,
            lemma_lower TEXT NOT NULL,
            search_ascii TEXT NOT NULL,
            pos TEXT NOT NULL,
            freq_rank INTEGER DEFAULT 999999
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
    entries = [
        (1, "da", "hørfrø", "hørfrø", "horfro", "noun", 400),
        (2, "da", "tørret", "tørret", "torret", "adj", 450),
        (3, "da", "miljø", "miljø", "miljo", "noun", 120),
        (4, "da", "rugbrød", "rugbrød", "rugbrod", "noun", 180),
        (5, "da", "gulerod", "gulerod", "gulerod", "noun", 300),
        (6, "da", "sukker", "sukker", "sukker", "noun", 200),
        (7, "da", "art", "art", "art", "noun", 250),
        (8, "da", "cykel", "cykel", "cykel", "noun", 150),
        (9, "da", "forbyde", "forbyde", "forbyde", "verb", 500),
        (10, "da", "før", "før", "for", "adv", 30),
        (11, "da", "tørt", "tørt", "tort", "adj", 600),
        (12, "da", "børn", "børn", "born", "noun", 50),
        (13, "da", "emballage", "emballage", "emballage", "noun", 700),
        (14, "da", "københavn", "københavn", "kobenhavn", "noun", 80),
        (15, "da", "århus", "århus", "aarhus", "noun", 90),
        (16, "da", "familie", "familie", "familie", "noun", 110),
    ]
    cur.executemany("INSERT INTO entries VALUES (?, ?, ?, ?, ?, ?, ?)", entries)
    infls = [
        ("arter", "arter", "da", 7, "pl"),
        ("cykler", "cykler", "da", 8, "pl"),
        ("københavns", "kobenhavns", "da", 14, "gen"),
        ("rugbrødet", "rugbrodet", "da", 4, "def"),
        ("gulerødder", "gulerodder", "da", 5, "pl"),
    ]
    cur.executemany("INSERT INTO inflections VALUES (?, ?, ?, ?, ?)", infls)
    con.commit()
    con.close()


# ---------------------------------------------------------------------------
# Lightweight NumPy-backed Torch / PEFT Simulation for Windows CPU Verification
# ---------------------------------------------------------------------------

class _FakeTensor:
    def __init__(self, arr: np.ndarray, requires_grad: bool = False) -> None:
        self.arr = np.array(arr, dtype=np.float32, copy=True)
        self.requires_grad = requires_grad
        self.device = "cpu"
        self.dtype = np.float32

    def numel(self) -> int:
        return int(self.arr.size)

    def detach(self) -> "_FakeTensor":
        return _FakeTensor(self.arr, requires_grad=False)

    def cpu(self) -> "_FakeTensor":
        return self

    def clone(self) -> "_FakeTensor":
        return _FakeTensor(self.arr.copy(), requires_grad=self.requires_grad)

    def float(self) -> "_FakeTensor":
        return _FakeTensor(self.arr.astype(np.float32), requires_grad=self.requires_grad)

    def contiguous(self) -> "_FakeTensor":
        return self

    def to(self, device: Any = None, dtype: Any = None) -> "_FakeTensor":
        return _FakeTensor(self.arr, requires_grad=self.requires_grad)

    def copy_(self, other: "_FakeTensor") -> "_FakeTensor":
        self.arr[...] = other.arr
        return self

    def abs(self) -> "_FakeTensor":
        return _FakeTensor(np.abs(self.arr))

    def max(self) -> "_FakeTensor":
        return _FakeTensor(np.array(float(np.max(self.arr)), dtype=np.float32))

    def sum(self) -> "_FakeTensor":
        return _FakeTensor(np.array(float(np.sum(self.arr)), dtype=np.float32))

    def item(self) -> float:
        return float(np.asarray(self.arr).reshape(-1)[0])

    def __mul__(self, other: Any) -> "_FakeTensor":
        ov = other.arr if isinstance(other, _FakeTensor) else other
        return _FakeTensor(self.arr * ov)

    def __sub__(self, other: Any) -> "_FakeTensor":
        ov = other.arr if isinstance(other, _FakeTensor) else other
        return _FakeTensor(self.arr - ov)


class _FakeTorchMod:
    @staticmethod
    @contextlib.contextmanager
    def no_grad():
        yield

    @staticmethod
    def save(obj: Any, path: str) -> None:
        with open(path, "wb") as wf:
            pickle.dump(obj, wf)

    @staticmethod
    def load(path: str, map_location: Any = "cpu", weights_only: bool = False) -> Any:
        with open(path, "rb") as rf:
            return pickle.load(rf)


class _FakeModule:
    def __init__(self) -> None:
        pass


class _FakeXiaomiModel:
    """Mimics HF Qwen3_5ForConditionalGeneration hierarchy (ViT blocks + visual.merger + LLM)."""

    def __init__(self, seed: int = 7) -> None:
        rng = np.random.default_rng(seed)
        self._modules: Dict[str, Any] = {
            "model.visual.patch_embed.proj": _FakeModule(),
            "model.visual.blocks.0.attn.qkv": _FakeModule(),
            "model.visual.merger.norm": _FakeModule(),
            "model.visual.merger.linear_fc1": _FakeModule(),
            "model.visual.merger.linear_fc2": _FakeModule(),
            "model.language_model.layers.0.self_attn.q_proj": _FakeModule(),
            "model.language_model.layers.0.mlp.down_proj": _FakeModule(),
        }
        self._params: Dict[str, _FakeTensor] = {
            "model.visual.patch_embed.proj.weight": _FakeTensor(rng.normal(0, 0.1, (4, 4))),
            "model.visual.pos_embed.weight": _FakeTensor(rng.normal(0, 0.1, (4, 4))),
            "model.visual.blocks.0.attn.qkv.weight": _FakeTensor(rng.normal(0, 0.1, (4, 4))),
            "model.visual.merger.norm.weight": _FakeTensor(np.ones((4,), dtype=np.float32)),
            "model.visual.merger.linear_fc1.weight": _FakeTensor(rng.normal(0, 0.2, (4, 4))),
            "model.visual.merger.linear_fc2.weight": _FakeTensor(rng.normal(0, 0.2, (4, 4))),
            "model.language_model.layers.0.self_attn.q_proj.weight": _FakeTensor(rng.normal(0, 0.1, (4, 4))),
            "model.language_model.layers.0.mlp.down_proj.weight": _FakeTensor(rng.normal(0, 0.1, (4, 4))),
        }

    def named_modules(self):
        return list(self._modules.items())

    def named_parameters(self):
        return list(self._params.items())

    def state_dict(self) -> Dict[str, _FakeTensor]:
        return {k: v.clone() for k, v in self._params.items()}

    def save_pretrained(self, out_dir: str) -> None:
        os.makedirs(out_dir, exist_ok=True)
        _FakeTorchMod.save(self.state_dict(), os.path.join(out_dir, "merged_state.pt"))


class _FakePeftXiaomiModel:
    """
    Mimics PEFT PeftModel wrapping `_FakeXiaomiModel`:
    - Wraps params under `base_model.model.*`, injects `lora_A`/`lora_B` on LLM linears,
    - `save_pretrained` saves ONLY `lora_` weights (simulating PEFT dropping non-LoRA visual.merger!),
    - `merge_and_unload()` intentionally returns a fresh `_FakeXiaomiModel` whose `visual.merger`
      stays at PRETRAINED INIT weights unless caller explicitly restores trained `visual.merger`!
    """

    def __init__(self, base: _FakeXiaomiModel) -> None:
        self._init_snapshot = base.state_dict()
        self._params: Dict[str, _FakeTensor] = {}
        for k, v in base.named_parameters():
            self._params[f"base_model.model.{k}"] = v
        # Add LLM LoRA adapters (excluded from visual.*)
        self._params["base_model.model.model.language_model.layers.0.self_attn.q_proj.lora_A.default.weight"] = _FakeTensor(
            np.full((2, 4), 0.05, dtype=np.float32)
        )
        self._params["base_model.model.model.language_model.layers.0.self_attn.q_proj.lora_B.default.weight"] = _FakeTensor(
            np.full((4, 2), 0.02, dtype=np.float32)
        )

    def named_parameters(self):
        return list(self._params.items())

    def state_dict(self):
        return {k: v.clone() for k, v in self._params.items()}

    def save_pretrained(self, out_dir: str) -> None:
        os.makedirs(out_dir, exist_ok=True)
        lora_only = {k: v.clone() for k, v in self._params.items() if "lora_" in k}
        _FakeTorchMod.save(lora_only, os.path.join(out_dir, "adapter_model.pt"))

    def load_adapter(self, out_dir: str, adapter_name: str = "default", is_trainable: bool = True) -> None:
        loaded = _FakeTorchMod.load(os.path.join(out_dir, "adapter_model.pt"))
        for k, v in loaded.items():
            if k in self._params:
                self._params[k].copy_(v)

    def merge_and_unload(self) -> _FakeXiaomiModel:
        # Deliberately revert base to initial pretrained weights + delta LLM LoRA
        # to prove merge_and_save_p16_hf_model protects visual.merger against PEFT revert!
        fresh = _FakeXiaomiModel(seed=7)
        for k, t in self._init_snapshot.items():
            fresh._params[k].copy_(t)
        return fresh


class P16OcrPipelineTests(unittest.TestCase):

    def test_on_device_prompt_resize_and_cleaning(self) -> None:
        prompt = p16.build_xiaomi_mtmd_prompt("<__media__>")
        self.assertEqual(
            prompt,
            "<|im_start|>user\n<__media__>Extract the text in the image.<|im_end|>\n"
            "<|im_start|>assistant\n<think>\n\n</think>\n\n",
        )
        hf_pref = p16.build_xiaomi_hf_train_prefix()
        self.assertIn("<|vision_start|><|image_pad|><|vision_end|>Extract the text in the image.", hf_pref)

        img = Image.new("RGB", (2400, 1350), (240, 240, 240))
        scaled = p16.resize_for_xiaomi_ocr(img, max_long_edge=1008, align=28)
        self.assertLessEqual(max(scaled.size), 1008)
        self.assertEqual(scaled.width % 28, 0)
        self.assertEqual(scaled.height % 28, 0)

        dirty = "<|channel>thought\nplanning...\n<channel|>### **Aarhus Kommune**\n\n| Dato | Pris |\n| --- | --- |\n| 12.12 | 24,95 kr. |\ngule-\nrødder\n<|im_end|>"
        cleaned = p16.strip_teacher_markdown(dirty)
        self.assertNotIn("thought", cleaned)
        self.assertNotIn("**", cleaned)
        self.assertNotIn("###", cleaned)
        self.assertNotIn("| --- |", cleaned)
        self.assertIn("gulerødder", cleaned)
        self.assertIn("12.12 24,95 kr.", cleaned)

        self.assertTrue(p16.detect_repetition_loop("P " * 30))
        self.assertTrue(p16.detect_repetition_loop("abcdef " * 12))
        self.assertFalse(p16.detect_repetition_loop("100 g: Energi 850 kJ\nFedt 2,5 g\nProtein 8,0 g\nSalt 1,1 g"))

    def test_phash64_and_zero_leakage_gate(self) -> None:
        img_a = Image.new("RGB", (480, 360), (245, 240, 220))
        d = ImageDraw.Draw(img_a)
        d.rectangle([40, 40, 200, 120], fill=(20, 30, 50))
        d.ellipse([240, 140, 420, 300], fill=(160, 40, 40))

        buf = io.BytesIO()
        img_a.save(buf, format="JPEG", quality=75)
        buf.seek(0)
        img_a_recomp = Image.open(buf)

        h1 = p16.compute_phash64(img_a)
        h2 = p16.compute_phash64(img_a_recomp)
        self.assertEqual(len(h1), 16)
        self.assertLessEqual(p16.phash_hamming_distance(h1, h2), 4)

        with self.assertRaises(RuntimeError):
            p16.assert_zero_eval_leakage({"t1": h1}, {"e1": h2}, max_hamming=10)

        # Distinct pattern should pass
        img_b = Image.new("RGB", (480, 360), (30, 40, 60))
        db = ImageDraw.Draw(img_b)
        for y in range(20, 340, 32):
            db.line([20, y, 460, y], fill=(240, 240, 120), width=6)
        h3 = p16.compute_phash64(img_b)
        # Ensure h3 bit-flipped distance > 10 for strict determinism check
        h3_far = f"{(int(h1, 16) ^ 0xFFFFFFFF0000FFFF):016x}"
        rep = p16.assert_zero_eval_leakage({"t1": h3_far}, {"e1": h1}, max_hamming=10)
        self.assertEqual(rep["collisions"], 0)
        self.assertGreater(rep["min_observed_hamming"], 10)

    def test_openfoodfacts_column_pruned_streaming(self) -> None:
        """Requirement #2: verifies food.parquet ONLY requests minimal pruned columns and streams batches."""
        captured_calls: Dict[str, Any] = {"columns": None, "batch_sizes": [], "read_called": False}

        class _FakeBatch:
            def __init__(self, rows: List[Dict[str, Any]]) -> None:
                self._rows = rows

            def to_pylist(self) -> List[Dict[str, Any]]:
                return self._rows

        class _FakeSchema:
            names = [
                *p16_prep.OFF_REQUIRED_COLUMNS,
                "nutriments",
                "additives_tags",
                "categories_tags",
                "traces_tags",
                "stores",
                "brands",
                "emb_codes",
                "nova_group",
                "ecoscore_score",
                "packaging_text",
                "states_tags",
            ]

        full_rows = [
            {
                "code": "5701205009731",
                "countries_tags": ["en:denmark", "en:sweden"],
                "images": [
                    {"key": "front_da", "imgid": 2, "rev": 10},
                    {"key": "ingredients_da", "imgid": 5, "rev": 17},
                ],
                "ingredients_text": [
                    {"lang": "sv", "text": "Vatten, rågmjöl"},
                    {"lang": "da", "text": "Vand, fuldkornsrugmel, hørfrø 5%"},
                ],
                "product_name": [{"lang": "da", "text": "Økologisk Rugbrød"}],
                "lang": "da",
                "nutriments": {"huge_blob": True},
            },
            {
                "code": "3017620422003",
                "countries_tags": ["en:france"],  # Must be filtered out
                "images": [{"key": "front_fr", "imgid": 1, "rev": 3}],
                "ingredients_text": [{"lang": "fr", "text": "Sucre"}],
                "product_name": [{"lang": "fr", "text": "Chocolat"}],
                "lang": "fr",
                "nutriments": {"huge_blob": True},
            },
        ]

        class _FakeParquetFile:
            schema_arrow = _FakeSchema()

            def read(self, *args: Any, **kwargs: Any) -> Any:
                captured_calls["read_called"] = True
                raise AssertionError("Full Parquet read() must NEVER be called!")

            def iter_batches(self, batch_size: int = 4096, columns: Optional[Sequence[str]] = None) -> Any:
                captured_calls["batch_sizes"].append(batch_size)
                captured_calls["columns"] = list(columns or [])
                pruned = [{c: row.get(c) for c in (columns or [])} for row in full_rows]
                yield _FakeBatch(pruned[:1])
                yield _FakeBatch(pruned[1:])

        records = list(
            p16_prep.iter_openfoodfacts_danish_records(
                "mock://food.parquet",
                batch_size=1,
                parquet_file_factory=lambda _src: _FakeParquetFile(),
            )
        )
        self.assertFalse(captured_calls["read_called"])
        self.assertEqual(captured_calls["columns"], list(p16_prep.OFF_REQUIRED_COLUMNS))
        self.assertNotIn("nutriments", captured_calls["columns"])
        self.assertNotIn("additives_tags", captured_calls["columns"])
        self.assertEqual(len(records), 1)
        self.assertEqual(records[0]["image_key"], "ingredients_da")
        self.assertEqual(
            records[0]["url"],
            "https://images.openfoodfacts.org/images/products/570/120/500/9731/ingredients_da.17.full.jpg",
        )
        self.assertIn("hørfrø", records[0]["ingredients_text_da"])

    def test_synthetic_hard_cases_and_mock_tar_prep(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            db_path = os.path.join(tmp, "dk_lexicon_full_p14.db")
            _create_mini_p14_lexicon_db(db_path)
            sync_root = os.path.join(tmp, "dkapp_p16_ocr_real")
            work_dir = os.path.join(tmp, "work")
            summary = p16_prep.run_prepare_dataset(
                p16_prep.parse_args(
                    [
                        "--sync-root",
                        sync_root,
                        "--work-dir",
                        work_dir,
                        "--db-path",
                        db_path,
                        "--mock-offline",
                        "--limit",
                        "8",
                    ]
                )
            )
            self.assertEqual(summary["leakage_gate"]["collisions"], 0)
            for fname in ("eval_p16_wild.tar", "p16_train_real.tar", "p16_train_synth.tar", "eval_p16_gt.json", "p16_train_manifest.jsonl"):
                fp = os.path.join(sync_root, fname)
                self.assertTrue(os.path.isfile(fp), f"Missing {fp}")
                self.assertTrue(ds.verify_artifact_sha256(fp), f"Bad sha256 sidecar for {fp}")
            # --limit > 0 MUST NOT write stage0 full done flag
            self.assertFalse(os.path.isfile(os.path.join(sync_root, "p16_stage0_prep_done.json")))

            # Run full (--limit 0) with --mock-offline -> done flag written
            p16_prep.run_prepare_dataset(
                p16_prep.parse_args(
                    [
                        "--sync-root",
                        sync_root,
                        "--work-dir",
                        work_dir,
                        "--db-path",
                        db_path,
                        "--mock-offline",
                    ]
                )
            )
            self.assertTrue(os.path.isfile(os.path.join(sync_root, "p16_stage0_prep_done.json")))

    def test_three_way_consensus_and_hard_example_mining(self) -> None:
        train_manifest = [
            # Real Tier A: Qwen + Gemma agree, Xiaomi dropped ø -> hørfrø
            {
                "sample_id": "off_hard",
                "rel_path": "train_real/off_hard.jpg",
                "source": "openfoodfacts_da",
                "off_ingredients_hint": "hørfrø rugbrød",
            },
            # Real Tier B: clean agreement
            {
                "sample_id": "wiki_easy",
                "rel_path": "train_real/wiki_easy.jpg",
                "source": "wikimedia_da",
            },
            # Rejected hallucination/disagreement
            {
                "sample_id": "off_noise",
                "rel_path": "train_real/off_noise.jpg",
                "source": "openfoodfacts_da",
            },
            # Exact synthetic GT
            {
                "sample_id": "synth_1",
                "rel_path": "train_synth/synth_1.jpg",
                "source": "synthetic_hard",
                "exact_gt": "Afgang København H kl. 07:15 · Brøndbyøster",
            },
            # General replay pool
            *[
                {"sample_id": f"rp_{i}", "rel_path": f"train_real/rp_{i}.jpg", "source": "general_replay"}
                for i in range(6)
            ],
        ]
        eval_rows = [
            {
                "sample_id": "wild_01",
                "scene_group": "p12_orig_7",
                "gt_immutable": True,
                "ground_truth": "ORIGINAL P12 HUMAN GT",
                "hard_target_terms": ["ORIGINAL"],
                "danish_aeoa_words": [],
            },
            {
                "sample_id": "ext_da_01",
                "scene_group": "p16_ext_da",
                "gt_immutable": False,
                "ground_truth": "",
                "off_ingredients_hint": "hørfrø rugbrød",
            },
        ]
        xiaomi_by_id = {
            "off_hard": {"text": "Ingredienser: horfro, rugbrod, salt."},
            "wiki_easy": {"text": "Aarhus Kommune · Pas på børn"},
            "off_noise": {"text": "P P P P P P P P P P P P P P P P P P"},
            **{f"rp_{i}": {"text": f"Receipt #{i} Total 12.50 USD"} for i in range(6)},
        }
        qwen_by_id = {
            "off_hard": {"text": "**Ingredienser**: hørfrø, rugbrød, salt."},
            "wiki_easy": {"text": "Aarhus Kommune · Pas på børn"},
            "off_noise": {"text": "Completely unrelated text abc"},
            "ext_da_01": {"text": "Økologisk rugbrød med hørfrø"},
        }
        gemma_by_id = {
            "off_hard": {"text": "Ingredienser: hørfrø, rugbrød, salt."},
            "wiki_easy": {"text": "Aarhus Kommune · Pas på børn"},
            "off_noise": {"text": "Another long hallucinated paragraph about nothing similar"},
            "ext_da_01": {"text": "Økologisk rugbrød med hørfrø"},
        }

        locked_eval, curated_train, stats = p16_label.curate_p16_dataset(
            train_manifest_rows=train_manifest,
            eval_gt_rows=eval_rows,
            xiaomi_by_id=xiaomi_by_id,
            qwen_by_id=qwen_by_id,
            gemma_by_id=gemma_by_id,
            target_replay_ratio=0.20,
        )
        by_eval = {r["sample_id"]: r for r in locked_eval}
        self.assertEqual(by_eval["wild_01"]["ground_truth"], "ORIGINAL P12 HUMAN GT")
        self.assertEqual(by_eval["ext_da_01"]["ground_truth"], "Økologisk rugbrød med hørfrø")
        self.assertIn("hørfrø", by_eval["ext_da_01"]["danish_aeoa_words"])

        hard_hits = [r for r in curated_train if r.get("base_sample_id") == "off_hard"]
        self.assertEqual(len(hard_hits), 2, "Tier A hard example must be upweighted 2x")
        self.assertEqual(hard_hits[0]["tier"], "hard_disagreement")
        self.assertEqual(stats["real_rejected"], 1)
        self.assertGreater(stats["general_replay_selected"], 0)
        self.assertLessEqual(abs(stats["replay_fraction"] - 0.20), 0.12)

    def test_visual_merger_persistence_checkpoint_resume_and_merge(self) -> None:
        """
        Requirement #1: verifies ViT backbone freeze, 0.15x merger LR, preemption checkpoint
        saving/reloading `visual.merger` weights bit-for-bit, and `merge_and_save_p16_hf_model`
        preserving trained `visual.merger` weights even when `merge_and_unload()` reverts base tensors!
        """
        fake_torch = _FakeTorchMod()
        with mock.patch.dict(sys.modules, {"torch": fake_torch}):
            base = _FakeXiaomiModel(seed=7)
            init_merger = p16_train.extract_visual_merger_state_dict(base)

            wrapped, param_groups, report = p16_train.configure_xiaomi_trainable_params(
                base,
                llm_lr=1e-4,
                merger_lr_ratio=0.15,
                peft_wrapper_fn=lambda m: _FakePeftXiaomiModel(m),
            )
            self.assertEqual(report["vit_backbone_trainable_params"], 0)
            self.assertAlmostEqual(param_groups[0]["lr"], 1e-4)
            self.assertAlmostEqual(param_groups[1]["lr"], 1.5e-5)

            # Verify ViT backbone truly frozen
            for name, p in wrapped.named_parameters():
                if p16_train.is_vit_backbone_param(name):
                    self.assertFalse(p.requires_grad, f"ViT backbone leaked requires_grad: {name}")

            # Reject out-of-range merger LR ratios outside 1/10..1/5
            with self.assertRaises(ValueError):
                p16_train.configure_xiaomi_trainable_params(
                    _FakeXiaomiModel(seed=7), llm_lr=1e-4, merger_lr_ratio=0.50,
                    peft_wrapper_fn=lambda m: _FakePeftXiaomiModel(m),
                )

            # Simulate optimizer step mutating BOTH LLM LoRA and visual.merger
            for grp in param_groups:
                for p in grp["params"]:
                    p.arr += 0.25
            trained_merger = p16_train.extract_visual_merger_state_dict(wrapped)
            _, delta_l2 = p16_train.compute_merger_l2_and_delta(trained_merger, init_merger)
            self.assertGreater(delta_l2 or 0.0, 0.5)

            with tempfile.TemporaryDirectory() as tmp:
                ckpt_root = os.path.join(tmp, "checkpoints")
                ckpt_dir = p16_train.save_p16_preemption_checkpoint(
                    wrapped,
                    None,
                    None,
                    global_step=150,
                    epoch=0,
                    checkpoints_root=ckpt_root,
                    initial_merger_state=init_merger,
                )
                self.assertTrue(
                    os.path.isfile(os.path.join(ckpt_dir, "visual_merger.pt"))
                    or os.path.isfile(os.path.join(ckpt_dir, "visual_merger.safetensors"))
                )

                # Create a fresh pretrained model & verify resume restores visual.merger bit-for-bit
                fresh_wrapped, _, _ = p16_train.configure_xiaomi_trainable_params(
                    _FakeXiaomiModel(seed=7),
                    llm_lr=1e-4,
                    merger_lr_ratio=0.15,
                    peft_wrapper_fn=lambda m: _FakePeftXiaomiModel(m),
                )
                resumed = p16_train.load_p16_preemption_checkpoint(fresh_wrapped, None, None, ckpt_dir)
                self.assertEqual(resumed["global_step"], 150)
                restored_merger = p16_train.extract_visual_merger_state_dict(fresh_wrapped)
                for k, tv in trained_merger.items():
                    self.assertTrue(
                        np.allclose(restored_merger[k].arr, tv.arr),
                        f"Resumed visual.merger tensor mismatch for {k}",
                    )

                # Verify merge_and_save_p16_hf_model preserves trained visual.merger even though
                # _FakePeftXiaomiModel.merge_and_unload() resets base tensors back to seed=7!
                merged_dir = os.path.join(tmp, "merged_hf")
                manifest = p16_train.merge_and_save_p16_hf_model(
                    fresh_wrapped,
                    None,
                    merged_dir,
                    initial_merger_state=init_merger,
                    require_nonzero_merger_delta=True,
                )
                self.assertGreater(manifest["visual_merger_delta_l2_from_init"], 0.5)
                saved_merged = _FakeTorchMod.load(os.path.join(merged_dir, "merged_state.pt"))
                for ck, tv in trained_merger.items():
                    full_k = f"model.{ck}"
                    self.assertIn(full_k, saved_merged)
                    self.assertTrue(
                        np.allclose(saved_merged[full_k].arr, tv.arr),
                        f"Merged HF reverted visual.merger tensor {full_k}!",
                    )

    def test_sft_loss_masking_alignment(self) -> None:
        # Tokens: [prompt(0..4)=10..14] + [answer(5..7)=101,102,151645] + [pad(8)=151643]
        input_ids = [10, 11, 12, 13, 14, 101, 102, 151645, 151643]
        labels = p16_train.build_ocr_sft_labels(input_ids, prompt_len=5, pad_token_id=151643)
        self.assertEqual(labels, [-100, -100, -100, -100, -100, 101, 102, 151645, -100])

    def test_p12_roi_and_lexicon_snapper_mirror(self) -> None:
        # 1) Uniform medium text canvas -> 0 micro ROIs
        uniform = Image.new("RGB", (500, 320), (242, 238, 224))
        du = ImageDraw.Draw(uniform)
        for y in range(40, 280, 30):
            for x in range(40, 420, 22):
                du.rectangle([x, y, x + 12, y + 20], fill=(24, 24, 28))
        self.assertEqual(p16.detect_edge_micro_text_rois_py(uniform), [])

        # 2) Multi-scale canvas (50px bold main chars + 8px footer micro chars) -> detects FOOTER ROI
        ms_img = Image.new("RGB", (600, 460), (246, 222, 76))
        dm = ImageDraw.Draw(ms_img)
        for y in (120, 195):
            for x in range(60, 520, 34):
                dm.rectangle([x, y, x + 18, y + 48], fill=(18, 18, 22))
        for x in range(80, 440, 11):
            dm.rectangle([x, 380, x + 6, y_bot := 388], fill=(42, 40, 36))
        rois = p16.detect_edge_micro_text_rois_py(ms_img)
        self.assertTrue(any(r["zone"] == "FOOTER" for r in rois), f"Expected FOOTER ROI, got {rois}")

        # 3) Lexicon snapper 5-guard verification
        with tempfile.TemporaryDirectory() as tmp:
            db_path = os.path.join(tmp, "dk.db")
            _create_mini_p14_lexicon_db(db_path)
            snap = p16.DanishOcrLexiconSnapperPy(db_path)
            try:
                sample = (
                    "Ingredienser: horfro, terret rugbrød i Miljo.\n"
                    "Bedst for (uåbnet): 12.12.2027. Opbevaring: Tort.\n"
                    "sukkerarter 5 g · naturogmiljo@aarhus.dk\n"
                    "Zutaten: Wasser, Roggenkörner 25%, trocken.\n"
                    "BE CAREFUL! The stags are rutting and can be aggressive."
                )
                snapped, changes = snap.snap_document(sample)
                self.assertIn("hørfrø", snapped)
                self.assertIn("tørret", snapped)
                self.assertIn("Miljø", snapped)
                self.assertIn("Bedst før", snapped)
                self.assertIn("Opbevaring: Tørt", snapped)
                self.assertIn("sukkerarter", snapped)
                self.assertIn("naturogmiljo@aarhus.dk", snapped)
                self.assertIn("Zutaten: Wasser, Roggenkörner 25%, trocken.", snapped)
                self.assertIn("BE CAREFUL! The stags are rutting and can be aggressive.", snapped)
                self.assertGreater(len(changes), 0)
            finally:
                snap.close()

    def test_eval_ab_four_promotion_gates(self) -> None:
        def _mk(cer7: float, cer_ext: float, cer_ez: float, aeoa: float, term: float, loops: int = 0) -> Dict[str, Any]:
            return {
                "total_loops": loops,
                "groups": {
                    "p12_orig_7": {"mean_cer": cer7, "mean_danish_aeoa_acc": aeoa, "mean_hard_term_recall": term},
                    "p16_ext_da": {"mean_cer": cer_ext, "mean_danish_aeoa_acc": aeoa, "mean_hard_term_recall": term},
                    "all_da": {"mean_cer": (cer7 + cer_ext) / 2.0, "mean_danish_aeoa_acc": aeoa, "mean_hard_term_recall": term},
                    "anti_reg_en_zh": {"mean_cer": cer_ez},
                },
            }

        summary = {
            "p12_base_q8_0": {
                "raw_1008px": _mk(0.11, 0.14, 0.02, 0.84, 0.85, 0),
                "p12_roi_plus_lexicon": _mk(0.05, 0.09, 0.02, 0.90, 0.88, 0),
            },
            "p16_cand_q8_0": {
                "raw_1008px": _mk(0.06, 0.07, 0.022, 0.94, 0.93, 0),
                "p12_roi_plus_lexicon": _mk(0.03, 0.05, 0.022, 0.96, 0.95, 0),
            },
        }
        pass_rep = p16_train.evaluate_promotion_gates(summary, hf_gguf_parity_cer=0.008)
        self.assertTrue(pass_rep["PROMOTE"])

        # Gate 2: loop > 0
        s_loop = json.loads(json.dumps(summary))
        s_loop["p16_cand_q8_0"]["raw_1008px"]["total_loops"] = 1
        self.assertFalse(p16_train.evaluate_promotion_gates(s_loop, 0.008)["PROMOTE"])

        # Gate 3: EN/ZH degradation > 0.5%
        s_ez = json.loads(json.dumps(summary))
        s_ez["p16_cand_q8_0"]["raw_1008px"]["groups"]["anti_reg_en_zh"]["mean_cer"] = 0.030
        self.assertFalse(p16_train.evaluate_promotion_gates(s_ez, 0.008)["PROMOTE"])

        # Gate 4: HF vs GGUF parity > 1.5%
        self.assertFalse(p16_train.evaluate_promotion_gates(summary, 0.020)["PROMOTE"])

        # Gate 1: Danish ext CER regresses
        s_da = json.loads(json.dumps(summary))
        s_da["p16_cand_q8_0"]["raw_1008px"]["groups"]["p16_ext_da"]["mean_cer"] = 0.16
        self.assertFalse(p16_train.evaluate_promotion_gates(s_da, 0.008)["PROMOTE"])

    def test_colab_launcher_dry_run_and_isolation(self) -> None:
        # 1. Valid dry-run
        self.assertEqual(colab_launch_p16_g4.main(["--dry-run"]), 0)

        # 2. Subprocess CLI dry-run
        proc = subprocess.run(
            [sys.executable, os.path.join(SCRIPT_DIR, "colab_launch_p16_g4.py"), "--dry-run"],
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        self.assertIn("stage0_prepare", proc.stdout)
        self.assertIn("stage5_eval_ab", proc.stdout)

        # 3. Hard isolation refusal on P14/P15 or P12 directories
        with self.assertRaises(ValueError):
            colab_launch_p16_g4.main(["--sync-root", "/content/drive/MyDrive/dkapp_p14_p15_sync", "--dry-run"])
        with self.assertRaises(ValueError):
            colab_launch_p16_g4.main(["--sync-root", "/content/drive/MyDrive/dkapp_p12_ocr", "--dry-run"])

    def test_wikimedia_recursive_allowlist_and_svg_diagram_exclusion(self) -> None:
        expected_top8 = (
            "Bus_stop_signs_in_Denmark",
            "Movia",
            "Parking_signs_in_Denmark",
            "Informational_road_signs_in_Denmark",
            "Street_signs_in_Denmark",
            "City_limit_signs_in_Denmark",
            "Road_signs_in_Copenhagen",
            "Plaques_in_Denmark",
        )
        self.assertEqual(p16_prep.WIKIMEDIA_CATEGORIES_DA[:8], expected_top8)
        self.assertTrue(p16_prep.is_excluded_wikimedia_category("Category:Diagrams_of_parking_signs_in_Denmark"))
        self.assertTrue(p16_prep.is_excluded_wikimedia_category("SVG_road_signs_in_Denmark"))
        self.assertFalse(p16_prep.is_excluded_wikimedia_category("Category:Movia_bus_stops"))

        queried_titles: List[str] = []

        def _mock_wiki_api(params: Dict[str, Any]) -> Dict[str, Any]:
            if params.get("list") == "categorymembers" and params.get("cmtype") == "subcat":
                cmtitle = str(params.get("cmtitle") or "")
                if cmtitle == "Category:Movia":
                    return {
                        "query": {
                            "categorymembers": [
                                {"title": "Category:Movia_bus_stops"},
                                {"title": "Category:Diagrams_of_parking_signs_in_Denmark"},
                                {"title": "Category:SVG_road_signs_in_Denmark"},
                            ]
                        }
                    }
                return {"query": {"categorymembers": []}}

            gcm = str(params.get("gcmtitle") or "")
            queried_titles.append(gcm)
            if gcm == "Category:Movia":
                return {
                    "query": {
                        "pages": {
                            "1": {
                                "title": "File:Movia_stop_01.jpg",
                                "imageinfo": [{"thumburl": "https://upload.wikimedia.org/a/Movia_stop_01.jpg", "mime": "image/jpeg", "width": 1200, "height": 900}],
                            },
                            "2": {
                                "title": "File:Danish_sign_vector.svg",
                                "imageinfo": [{"thumburl": "https://upload.wikimedia.org/b/Danish_sign_vector.svg.png", "mime": "image/svg+xml", "width": 1200, "height": 900}],
                            },
                            "3": {
                                "title": "File:Parking_diagram.SVG",
                                "imageinfo": [{"url": "https://upload.wikimedia.org/c/Parking_diagram.SVG", "mime": "image/png", "width": 1200, "height": 900}],
                            },
                        }
                    }
                }
            if gcm == "Category:Movia_bus_stops":
                return {
                    "query": {
                        "pages": {
                            "4": {
                                "title": "File:Stop_Copenhagen.JPG",
                                "imageinfo": [{"thumburl": "https://upload.wikimedia.org/d/Stop_Copenhagen.JPG", "mime": "image/jpeg", "width": 1000, "height": 800}],
                            }
                        }
                    }
                }
            return {"query": {"pages": {}}}

        cands = p16_prep.fetch_wikimedia_candidates(
            categories=("Movia",),
            max_depth=2,
            api_get_json_fn=_mock_wiki_api,
        )
        titles = [c["title"] for c in cands]
        self.assertEqual(titles, ["File:Movia_stop_01.jpg", "File:Stop_Copenhagen.JPG"])
        self.assertNotIn("Category:Diagrams_of_parking_signs_in_Denmark", queried_titles)
        self.assertNotIn("Category:SVG_road_signs_in_Denmark", queried_titles)
        self.assertTrue(all(".svg" not in c["url"].lower() for c in cands))

    def test_colab_launcher_py313_packages_and_optional_ocr_best_effort(self) -> None:
        self.assertNotIn("rapidocr_onnxruntime", colab_launch_p16_g4.P16_G4_PACKAGES)
        self.assertNotIn("rapidocr-onnxruntime", colab_launch_p16_g4.P16_G4_PACKAGES.values())
        self.assertEqual(
            colab_launch_p16_g4.P16_OPTIONAL_OCR_PACKAGES,
            {"rapidocr": "rapidocr", "onnxruntime": "onnxruntime"},
        )

        fake_ds = types.SimpleNamespace(ensure_pip_packages=mock.MagicMock(return_value={}))
        self.assertTrue(colab_launch_p16_g4.install_optional_p16_packages(fake_ds))
        fake_ds.ensure_pip_packages.assert_called_once_with(
            {"rapidocr": "rapidocr", "onnxruntime": "onnxruntime"},
            min_transformers="5.6.0",
        )

        def _fail_pip(*_a: Any, **_kw: Any) -> Any:
            raise subprocess.CalledProcessError(1, ["pip", "install"])

        failing_ds = types.SimpleNamespace(ensure_pip_packages=_fail_pip)
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            ok = colab_launch_p16_g4.install_optional_p16_packages(failing_ds)
        self.assertFalse(ok)
        self.assertIn("Optional OCR pre-filter install failed", buf.getvalue())

    def test_has_readable_text_cpu_rapidocr_v3_and_legacy_compat(self) -> None:
        orig_singleton = p16_prep._RAPID_OCR_SINGLETON
        orig_probed = p16_prep._RAPID_OCR_PROBED
        img = Image.new("RGB", (200, 100), (255, 255, 255))

        try:
            # 1) Prefer rapidocr 3.x (.txts attribute) when both modules exist
            class _FakeV3RapidOCR:
                def __init__(self) -> None:
                    self.next_txts: Any = ("Aarhus", "Hovedbanegård")

                def __call__(self, _arr: Any) -> Any:
                    return types.SimpleNamespace(txts=self.next_txts)

            class _FakeLegacyRapidOCR:
                def __init__(self) -> None:
                    self.next_out: Any = (
                        [[[[0, 0], [10, 0], [10, 10], [0, 10]], "Parkering forbudt", 0.99]],
                        [0.1],
                    )

                def __call__(self, _arr: Any) -> Any:
                    return self.next_out

            v3_mod = types.ModuleType("rapidocr")
            v3_mod.RapidOCR = _FakeV3RapidOCR  # type: ignore[attr-defined]
            legacy_mod = types.ModuleType("rapidocr_onnxruntime")
            legacy_mod.RapidOCR = _FakeLegacyRapidOCR  # type: ignore[attr-defined]

            with mock.patch.dict(sys.modules, {"rapidocr": v3_mod, "rapidocr_onnxruntime": legacy_mod}):
                p16_prep._RAPID_OCR_PROBED = False
                p16_prep._RAPID_OCR_SINGLETON = None
                self.assertEqual(p16_prep.has_readable_text_cpu(img), (True, "rapidocr"))
                self.assertIsInstance(p16_prep._RAPID_OCR_SINGLETON, _FakeV3RapidOCR)

                p16_prep._RAPID_OCR_SINGLETON.next_txts = None
                self.assertEqual(p16_prep.has_readable_text_cpu(img), (False, "rapidocr_sparse"))

            # 2) Fallback to legacy rapidocr_onnxruntime 2-tuple when rapidocr is missing
            with mock.patch.dict(sys.modules, {"rapidocr": None, "rapidocr_onnxruntime": legacy_mod}):
                p16_prep._RAPID_OCR_PROBED = False
                p16_prep._RAPID_OCR_SINGLETON = None
                self.assertEqual(p16_prep.has_readable_text_cpu(img), (True, "rapidocr"))
                self.assertIsInstance(p16_prep._RAPID_OCR_SINGLETON, _FakeLegacyRapidOCR)

                p16_prep._RAPID_OCR_SINGLETON.next_out = (None, None)
                self.assertEqual(p16_prep.has_readable_text_cpu(img), (False, "rapidocr_sparse"))
        finally:
            p16_prep._RAPID_OCR_SINGLETON = orig_singleton
            p16_prep._RAPID_OCR_PROBED = orig_probed

    def test_vllm_vision_first_frame_probe_pass_and_fallback(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            # 1) Pass case: sends 56x56 white JPEG with max_tokens=4 and keeps backend='vllm'
            captured: Dict[str, Any] = {}
            srv_pass = mock.MagicMock()
            srv_pass.start.return_value = True
            srv_pass.last_log_tail = ""
            srv_pass.log_prefix = "vllm_p16_vis"
            srv_pass.proc = types.SimpleNamespace(poll=lambda: None, returncode=None)

            def _ok_completion(
                base_url: str,
                model: str,
                image_b64_jpeg: str,
                system_prompt: str,
                user_prompt: str,
                **kwargs: Any,
            ) -> str:
                captured.update(
                    {
                        "base_url": base_url,
                        "model": model,
                        "image_b64_jpeg": image_b64_jpeg,
                        "system_prompt": system_prompt,
                        "user_prompt": user_prompt,
                        **kwargs,
                    }
                )
                return "OK"

            with mock.patch.object(p16.ds, "VllmServerGuard", return_value=srv_pass) as guard_cls, mock.patch.object(
                p16, "vllm_vision_chat_completion", side_effect=_ok_completion
            ), mock.patch.object(p16, "TransformersVisionBatchRunner") as tf_cls:
                sess = p16.VllmVisionOrTransformersSession("Qwen/Qwen3.8-27B", port=18001, log_dir=tmp).start()
                self.assertEqual(guard_cls.call_count, 1)
                self.assertEqual(sess.backend, "vllm")
                self.assertIs(sess.srv, srv_pass)
                tf_cls.assert_not_called()
                self.assertEqual(captured["max_tokens"], 4)

                decoded = Image.open(io.BytesIO(base64.b64decode(captured["image_b64_jpeg"])))
                self.assertEqual(decoded.size, (56, 56))
                for pt in ((0, 0), (28, 28), (55, 55)):
                    px = decoded.getpixel(pt)
                    self.assertGreaterEqual(min(px), 250)

            # 2) Failure cases: HTTP 500 PTX mismatch & RemoteDisconnected immediately stop() and fallback
            for exc in (
                RuntimeError("vLLM vision HTTP 500: cudaErrorUnsupportedPtxVersion _vllm_fa2_C"),
                ConnectionResetError("RemoteDisconnected"),
            ):
                srv_fail = mock.MagicMock()
                srv_fail.start.return_value = True
                srv_fail.last_log_tail = ""
                srv_fail.log_prefix = "vllm_p16_vis"
                srv_fail.proc = types.SimpleNamespace(poll=lambda: None, returncode=None)
                fake_runner = mock.MagicMock()

                with mock.patch.object(p16.ds, "VllmServerGuard", return_value=srv_fail) as guard_cls, mock.patch.object(
                    p16, "vllm_vision_chat_completion", side_effect=exc
                ), mock.patch.object(
                    p16, "TransformersVisionBatchRunner", return_value=fake_runner
                ) as tf_cls:
                    sess = p16.VllmVisionOrTransformersSession("Qwen/Qwen3.8-27B", port=18002, log_dir=tmp).start()
                    self.assertEqual(guard_cls.call_count, 1)
                    srv_fail.stop.assert_called_once()
                    self.assertIsNone(sess.srv)
                    self.assertIs(sess.tf_runner, fake_runner)
                    self.assertEqual(sess.backend, "transformers_sdpa")
                    tf_cls.assert_called_once_with("Qwen/Qwen3.8-27B")

    def test_load_p12_wild_scenes_future_annotations_dataclass_urls_and_cer_aggregation(self) -> None:
        retest_src = "\n".join(
            [
                "from __future__ import annotations",
                "import dataclasses",
                "from typing import List, Tuple",
                "",
                "@dataclasses.dataclass",
                "class WildDanishScene:",
                "    scene_id: str",
                "    short_label: str",
                "    title: str",
                "    urls: Tuple[str, ...]",
                "    ground_truth: str",
                "    is_full_transcription_gt: bool",
                "    hard_target_terms: Tuple[str, ...]",
                "    danish_aeoa_words: Tuple[str, ...]",
                "",
                "def get_wild_danish_scenes() -> List[WildDanishScene]:",
                "    return [",
                "        WildDanishScene('wild_01', 'Cafe', 'Cafe Menu', ('https://bad.example/w1.jpg', 'https://mirror.example/w1.jpg'), 'Kaffe og kage', True, ('Kaffe',), ()),",
                "        WildDanishScene('wild_02', 'Sign', 'Dyrehaven', ('https://cdn.example/w2.jpg',), 'Pas på dyr', True, ('dyr',), ('på',)),",
                "        WildDanishScene('wild_03', 'Window', 'Bicycle Ghost', ('https://cdn.example/w3.jpg',), 'Åbningstider 08-17', False, ('Åbningstider',), ('åbningstider',)),",
                "        WildDanishScene('wild_04', 'Bread', 'Schulstad', ('https://cdn.example/w4.jpg',), 'Fuldkornsrugmel med hørfrø', True, ('hørfrø',), ('hørfrø',)),",
                "        WildDanishScene('wild_05', 'Store', 'Flash Glare', ('https://cdn.example/w5.jpg',), 'Økologisk mælk', False, ('Økologisk',), ('økologisk', 'mælk')),",
                "        WildDanishScene('wild_06', 'Door', 'Aarhus Door', ('https://cdn.example/w6.jpg',), 'Børn og cykler forbydes', True, ('Børn',), ('børn',)),",
                "        WildDanishScene('wild_07', 'Schedule', '17-Col DSB', ('https://cdn.example/w7.jpg',), 'København H 12:15', False, ('København',), ('københavn',)),",
                "    ]",
            ]
        )

        with tempfile.TemporaryDirectory() as tmp:
            retest_path = os.path.join(tmp, "colab_p12_xiaomi_retest.py")
            with open(retest_path, "w", encoding="utf-8") as wf:
                wf.write(retest_src)

            loaded = p16_prep.load_p12_wild_scenes(retest_path)
            self.assertEqual(len(loaded), 7)
            self.assertEqual(loaded[0]["sample_id"], "wild_01")
            self.assertEqual(
                loaded[0]["urls"],
                ["https://bad.example/w1.jpg", "https://mirror.example/w1.jpg"],
            )
            self.assertEqual(loaded[0]["url"], "https://bad.example/w1.jpg")
            self.assertEqual([bool(x["is_full_transcription_gt"]) for x in loaded], [True, True, False, True, False, True, False])

            img = Image.new("RGB", (320, 240), (240, 240, 230))
            ImageDraw.Draw(img).rectangle([40, 40, 280, 180], fill=(25, 35, 55))
            img_buf = io.BytesIO()
            img.save(img_buf, format="JPEG", quality=90)
            valid_jpeg = img_buf.getvalue()

            seen_urls: List[str] = []

            def _mock_http_get(url: str, timeout: float = 30.0) -> bytes:
                seen_urls.append(url)
                if "bad.example" in url:
                    raise RuntimeError("HTTP 503 primary host down")
                return valid_jpeg

            tar_entries, hashes, eval_recs = p16_prep._fetch_p12_wild_scenes_for_eval(
                loaded, http_get_fn=_mock_http_get, require_min_count=7
            )
            self.assertEqual(len(tar_entries), 7)
            self.assertEqual(len(hashes), 7)
            self.assertEqual(len(eval_recs), 7)
            self.assertIn("https://bad.example/w1.jpg", seen_urls)
            self.assertIn("https://mirror.example/w1.jpg", seen_urls)
            self.assertFalse(eval_recs[2]["is_full_transcription_gt"])
            self.assertFalse(eval_recs[4]["is_full_transcription_gt"])
            self.assertFalse(eval_recs[6]["is_full_transcription_gt"])

            # Verify completeness gate raises RuntimeError when a scene cannot be fetched from any mirror
            with self.assertRaises(RuntimeError):
                p16_prep._fetch_p12_wild_scenes_for_eval(
                    loaded,
                    http_get_fn=lambda u, _t=30.0: (_ for _ in ()).throw(RuntimeError("down"))
                    if "w2.jpg" in u
                    else valid_jpeg,
                    require_min_count=7,
                )

            # Verify curation preserves `is_full_transcription_gt` and Stage 5 aggregates CER strictly
            # on `is_full_transcription_gt=True` while keeping hard_term/aeoa/loops over all 7 scenes
            locked_eval, _, _ = p16_label.curate_p16_dataset(
                train_manifest_rows=[],
                eval_gt_rows=eval_recs,
                xiaomi_by_id={},
                qwen_by_id={},
                gemma_by_id={},
            )
            self.assertFalse(locked_eval[2]["is_full_transcription_gt"])

            full_cers = [0.02, 0.04, 0.06, 0.08]  # mean = 0.05
            per_sample: List[Dict[str, Any]] = []
            full_idx = 0
            for idx, er in enumerate(locked_eval):
                is_full = bool(er["is_full_transcription_gt"])
                if is_full:
                    cer_val = full_cers[full_idx]
                    full_idx += 1
                    recall_val = 1.0
                    aeoa_val = 1.0
                    has_loop = False
                else:
                    # Huge CER caused by extra columns outside partial GT should NOT pollute mean_cer
                    cer_val = 0.95
                    recall_val = 0.5
                    aeoa_val = 0.5
                    has_loop = (idx == 6)
                per_sample.append(
                    {
                        "sample_id": er["sample_id"],
                        "scene_group": er["scene_group"],
                        "is_full_transcription_gt": is_full,
                        "raw_1008px": {
                            "cer": cer_val,
                            "hard_term_recall": recall_val,
                            "danish_aeoa_acc": aeoa_val,
                            "has_loop": has_loop,
                        },
                    }
                )

            agg = p16_train._aggregate_mode_metrics(per_sample, "raw_1008px")
            g7 = agg["groups"]["p12_orig_7"]
            self.assertEqual(g7["count"], 7)
            self.assertEqual(g7["full_gt_count"], 4)
            self.assertAlmostEqual(g7["mean_cer"], 0.05, places=6)
            self.assertAlmostEqual(g7["mean_hard_term_recall"], (4 * 1.0 + 3 * 0.5) / 7.0, places=5)
            self.assertAlmostEqual(g7["mean_danish_aeoa_acc"], (4 * 1.0 + 3 * 0.5) / 7.0, places=5)
            self.assertEqual(g7["loops"], 1)

            # Fallback when all items in a group have is_full_transcription_gt=False
            partial_only = [r for r in per_sample if not r["is_full_transcription_gt"]]
            agg_partial = p16_train._aggregate_mode_metrics(partial_only, "raw_1008px")
            self.assertEqual(agg_partial["groups"]["p12_orig_7"]["full_gt_count"], 0)
            self.assertAlmostEqual(agg_partial["groups"]["p12_orig_7"]["mean_cer"], 0.95, places=6)

    def test_load_danish_lexicon_words_real_schema_form_lower_zero_warnings(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            # 1) Real dk_lexicon_full_p14.db schema (inflections has form_lower, NO form column)
            db_real = os.path.join(tmp, "dk_lexicon_full_p14.db")
            _create_mini_p14_lexicon_db(db_real)
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                words, aeoa = p16_prep._load_danish_lexicon_words(db_real)
            self.assertNotIn("P16 SYNTH WARN", buf.getvalue())
            self.assertIn("hørfrø", words)
            self.assertIn("gulerødder", words)
            self.assertIn("rugbrødet", words)
            self.assertIn("københavns", words)
            self.assertIn("gulerødder", aeoa)

            # 2) Backward compatibility with legacy schema having only `form` column
            db_legacy = os.path.join(tmp, "dk_legacy.db")
            con = sqlite3.connect(db_legacy)
            con.executescript(
                """
                CREATE TABLE entries (id INTEGER PRIMARY KEY, lang TEXT, lemma TEXT, freq_rank INTEGER);
                CREATE TABLE inflections (form TEXT, lang TEXT, entry_id INTEGER);
                INSERT INTO entries VALUES (1, 'da', 'miljø', 100);
                INSERT INTO inflections VALUES ('brødet', 'da', 1);
                """
            )
            con.commit()
            con.close()
            buf2 = io.StringIO()
            with contextlib.redirect_stdout(buf2):
                words2, _ = p16_prep._load_danish_lexicon_words(db_legacy)
            self.assertNotIn("P16 SYNTH WARN", buf2.getvalue())
            self.assertIn("miljø", words2)
            self.assertIn("brødet", words2)

    def test_colab_launcher_evicts_legacy_hymt3_30b_not_qwen(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            sync_root = os.path.join(tmp, "dkapp_p16_ocr_real")
            work_dir = os.path.join(tmp, "p16_work")
            img_root = os.path.join(tmp, "p16_imgs")
            repo_dir = os.path.join(tmp, "DKApp")
            os.makedirs(sync_root, exist_ok=True)
            for flag in (
                "p16_stage0_prep_done.json",
                "g4_p16_xiaomi_base_done.json",
                "g4_p16_teacher_qwen_done.json",
                "g4_p16_teacher_gemma_done.json",
                "g4_p16_curate_done.json",
                "g4_p16_train_done.json",
                "g4_p16_export_done.json",
                "g4_p16_eval_done.json",
            ):
                with open(os.path.join(sync_root, flag), "w", encoding="utf-8") as wf:
                    wf.write('{"PROMOTE": true}')

            events: List[Any] = []

            class _FakeDs:
                @staticmethod
                def ensure_drive_mounted(_sr: str) -> None:
                    events.append("ensure_drive_mounted")

                @staticmethod
                def ensure_hf_token(allow_missing: bool = False) -> str:
                    events.append(("ensure_hf_token", allow_missing))
                    return "hf_mock"

                @staticmethod
                def sync_github_repo(*_a: Any, **_kw: Any) -> str:
                    events.append("sync_github_repo")
                    return "deadbee"

                @staticmethod
                def ensure_pip_packages(pkgs: Mapping[str, str], min_transformers: str = "5.6.0") -> Dict[str, Any]:
                    events.append(("ensure_pip_packages", tuple(sorted(pkgs.keys()))))
                    return {}

                @staticmethod
                def evict_hf_model_cache(model_id: str) -> int:
                    events.append(("evict_hf_model_cache", model_id))
                    return 0

                @staticmethod
                def print_disk_usage(tag: str = "DISK") -> None:
                    events.append(("print_disk_usage", tag))

                @staticmethod
                def verify_artifact_sha256(_path: str) -> bool:
                    return True

            fake_p16 = types.SimpleNamespace(
                assert_p16_isolated_sync_root=p16.assert_p16_isolated_sync_root
            )
            fake_home_root = os.path.join(tmp, "home")
            with mock.patch.dict(os.environ, {"HF_HOME": os.path.join(tmp, "hf_cache")}), mock.patch(
                "os.path.expanduser",
                side_effect=lambda p: os.path.join(fake_home_root, p[2:] if p.startswith("~/") else p),
            ), mock.patch.object(
                colab_launch_p16_g4, "_ensure_p16_mods_importable", return_value=(_FakeDs, fake_p16)
            ):
                rc = colab_launch_p16_g4.main(
                    [
                        "--sync-root",
                        sync_root,
                        "--repo-dir",
                        repo_dir,
                        "--work-dir",
                        work_dir,
                        "--img-root",
                        img_root,
                        "--allow-no-hf-token",
                    ]
                )
            self.assertEqual(rc, 0)
            evict_models = [e[1] for e in events if isinstance(e, tuple) and e[0] == "evict_hf_model_cache"]
            self.assertIn("tencent/Hy-MT3-30B-A3B", evict_models)
            self.assertNotIn("Qwen/Qwen3.8-27B", evict_models)
            pip_idx = next(i for i, e in enumerate(events) if isinstance(e, tuple) and e[0] == "ensure_pip_packages")
            evict_idx = events.index(("evict_hf_model_cache", "tencent/Hy-MT3-30B-A3B"))
            init_disk_idx = events.index(("print_disk_usage", "P16 G4 INITIAL"))
            self.assertLess(pip_idx, evict_idx)
            self.assertLess(evict_idx, init_disk_idx)

    def test_http_get_bytes_retries_429_with_retry_after_and_wikimedia_fallback_urls(self) -> None:
        orig_ts = p16_prep._WIKIMEDIA_NEXT_ALLOWED_TS
        p16_prep._WIKIMEDIA_NEXT_ALLOWED_TS = 0.0
        try:
            seen_ua: List[str] = []
            sleep_calls: List[float] = []
            attempts = {"n": 0}

            def _mock_urlopen(req: Any, timeout: float = 25.0) -> Any:
                attempts["n"] += 1
                seen_ua.append(str(req.get_header("User-agent") or ""))
                if attempts["n"] < 3:
                    hdrs = email.message.Message()
                    hdrs["Retry-After"] = "3"
                    raise urllib.error.HTTPError(req.full_url, 429, "Too many requests", hdrs, None)
                return io.BytesIO(b"OK_IMG_BYTES")

            data = p16_prep._http_get_bytes(
                "https://upload.wikimedia.org/wikipedia/commons/d/d2/Test.jpg",
                max_retries=4,
                min_wikimedia_interval=0.0,
                urlopen_fn=_mock_urlopen,
                sleep_fn=lambda s: sleep_calls.append(float(s)),
            )
            self.assertEqual(data, b"OK_IMG_BYTES")
            self.assertEqual(attempts["n"], 3)
            self.assertEqual(sleep_calls, [3.0, 3.0])
            self.assertTrue(seen_ua[0].startswith("DKApp-P16-DatasetPrep/"))
            self.assertIn("DKApp", seen_ua[0])

            # Special:FilePath fallback URL derivation for both direct & thumb upload.wikimedia.org URLs
            sc_direct = {
                "sample_id": "wild_07_dsb_1944_timetable",
                "urls": [
                    "https://upload.wikimedia.org/wikipedia/commons/d/d2/K%C3%B8replan_Tommerup-Assens_og_omvendt%2C_for%C3%A5r_1944.jpg"
                ],
            }
            expanded_direct = p16_prep._expand_scene_candidate_urls(sc_direct)
            self.assertIn(
                "https://commons.wikimedia.org/wiki/Special:FilePath/K%C3%B8replan_Tommerup-Assens_og_omvendt%2C_for%C3%A5r_1944.jpg?width=1600",
                expanded_direct,
            )
            sc_thumb = {
                "sample_id": "wild_03",
                "urls": ["https://upload.wikimedia.org/wikipedia/commons/thumb/9/94/Foo.jpg/1280px-Foo.jpg"],
            }
            self.assertIn(
                "https://commons.wikimedia.org/wiki/Special:FilePath/Foo.jpg?width=1280",
                p16_prep._expand_scene_candidate_urls(sc_thumb),
            )

            # Eval fetch falls back to Special:FilePath when upload.wikimedia returns 429,
            # caches valid JPEGs locally, and reuses cache on rerun with 0 HTTP calls.
            img = Image.new("RGB", (320, 240), (240, 240, 230))
            ImageDraw.Draw(img).rectangle([40, 40, 280, 180], fill=(25, 35, 55))
            img_buf = io.BytesIO()
            img.save(img_buf, format="JPEG", quality=90)
            valid_jpeg = img_buf.getvalue()

            scenes = [
                {
                    "sample_id": f"wild_{i + 1:02d}",
                    "scene_group": "p12_orig_7",
                    "ground_truth": f"GT {i + 1}",
                    "is_full_transcription_gt": True,
                    "urls": [f"https://upload.wikimedia.org/wikipedia/commons/d/d{i}/Scene_{i + 1}.jpg"],
                    "url": f"https://upload.wikimedia.org/wikipedia/commons/d/d{i}/Scene_{i + 1}.jpg",
                }
                for i in range(7)
            ]

            with tempfile.TemporaryDirectory() as tmp:
                cache_dir = os.path.join(tmp, "p12_eval_cache")
                requested: List[str] = []

                def _mirror_fallback_get(u: str, _t: float = 30.0) -> bytes:
                    requested.append(u)
                    if "wild_07" in u or "Scene_7" in u:
                        if "upload.wikimedia.org" in u:
                            raise RuntimeError("HTTP Error 429: Too many requests")
                    return valid_jpeg

                tars1, _h1, recs1 = p16_prep._fetch_p12_wild_scenes_for_eval(
                    scenes,
                    http_get_fn=_mirror_fallback_get,
                    require_min_count=7,
                    cache_dir=cache_dir,
                )
                self.assertEqual(len(tars1), 7)
                self.assertEqual(len(recs1), 7)
                self.assertTrue(
                    any("commons.wikimedia.org/wiki/Special:FilePath/Scene_7.jpg" in u for u in requested)
                )
                self.assertTrue(os.path.isfile(os.path.join(cache_dir, "wild_07.jpg")))

                # Second run must hit local cache with zero HTTP calls
                def _fail_if_called(u: str, _t: float = 30.0) -> bytes:
                    raise AssertionError(f"Unexpected HTTP call when cache exists: {u}")

                tars2, _h2, recs2 = p16_prep._fetch_p12_wild_scenes_for_eval(
                    scenes,
                    http_get_fn=_fail_if_called,
                    require_min_count=7,
                    cache_dir=cache_dir,
                )
                self.assertEqual(len(tars2), 7)
                self.assertEqual(len(recs2), 7)

            # Bounded sliding-window downloader exits promptly on early break
            dl_calls: List[str] = []
            cands = [{"url": f"https://example.org/{i}.jpg"} for i in range(100)]
            seen = 0
            for _cand, _raw in p16_prep._iter_bounded_downloads(
                cands,
                lambda u: dl_calls.append(u) or b"x",
                max_workers=2,
                window_size=4,
            ):
                seen += 1
                if seen >= 2:
                    break
            self.assertLess(len(dl_calls), 20)
        finally:
            p16_prep._WIKIMEDIA_NEXT_ALLOWED_TS = orig_ts

    def test_reclaim_non_p16_g4_disk_space_cleans_all_hf_roots_and_xet_preserves_qwen(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            hf_root_1 = os.path.join(tmp, "content_hf_cache")
            hf_root_2 = os.path.join(tmp, "home_hf_cache")
            pip_cache = os.path.join(tmp, "pip_cache")

            legacy_30b = os.path.join(hf_root_1, "hub", "models--tencent--Hy-MT3-30B-A3B")
            legacy_gemma_a100 = os.path.join(hf_root_2, "hub", "models--google--gemma-4-26B-A4B-it")
            keep_qwen = os.path.join(hf_root_1, "hub", "models--Qwen--Qwen3.8-27B")
            keep_xiaomi = os.path.join(hf_root_2, "hub", "models--xiaomi-research--Xiaomi-OCR-0")
            xet_dir = os.path.join(hf_root_1, "xet", "chunk_cache")

            for d in (legacy_30b, legacy_gemma_a100, keep_qwen, keep_xiaomi, xet_dir, pip_cache):
                os.makedirs(d, exist_ok=True)
                with open(os.path.join(d, "blob.bin"), "wb") as wf:
                    wf.write(b"x" * 2048)

            evicted_calls: List[str] = []
            fake_ds = types.SimpleNamespace(
                evict_hf_model_cache=lambda m: evicted_calls.append(m) or 0,
                print_disk_usage=lambda _tag="DISK": None,
            )
            rep = colab_launch_p16_g4.reclaim_non_p16_g4_disk_space(
                fake_ds,
                extra_hf_roots=(hf_root_1, hf_root_2),
                extra_cache_dirs=(pip_cache,),
                content_dir=tmp,
            )
            self.assertIn("tencent/Hy-MT3-30B-A3B", evicted_calls)
            self.assertNotIn("Qwen/Qwen3.8-27B", evicted_calls)
            self.assertFalse(os.path.exists(legacy_30b))
            self.assertFalse(os.path.exists(legacy_gemma_a100))
            self.assertFalse(os.path.exists(os.path.join(hf_root_1, "xet")))
            self.assertFalse(os.path.exists(pip_cache))
            self.assertTrue(os.path.isfile(os.path.join(keep_qwen, "blob.bin")))
            self.assertTrue(os.path.isfile(os.path.join(keep_xiaomi, "blob.bin")))
            self.assertGreater(rep["freed_bytes"], 0)

    def test_flat_hf_cache_eviction_breakdown_and_preserved_models(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            hf_cache = os.path.join(tmp, "hf_cache")
            hub_cache = os.path.join(tmp, "custom_hub_cache")
            fake_home_hf = os.path.join(tmp, "home", ".cache", "huggingface")
            os.makedirs(fake_home_hf, exist_ok=True)
            with (
                mock.patch.dict(
                    os.environ,
                    {
                        "HF_HUB_CACHE": hub_cache,
                        "HUGGINGFACE_HUB_CACHE": "",
                        "HF_HOME": hf_cache,
                    },
                ),
                mock.patch("os.path.expanduser", return_value=fake_home_hf),
            ):
                roots = colab_launch_p16_g4._resolve_hf_roots(content_dir=tmp)
            self.assertIn(os.path.abspath(hub_cache), roots)
            self.assertIn(os.path.abspath(hf_cache), roots)

            # Create flat-layout directories directly inside hf_cache (NO hub/ subdir)
            legacy_30b = os.path.join(hf_cache, "models--tencent--Hy-MT3-30B-A3B")
            legacy_ds = os.path.join(hf_cache, "datasets", "openfoodfacts")
            legacy_dl = os.path.join(hf_cache, "downloads")
            keep_qwen = os.path.join(hf_cache, "models--Qwen--Qwen3.8-27B")
            keep_gemma = os.path.join(hf_cache, "models--google--gemma-4-31B-it")
            keep_xiaomi = os.path.join(hf_cache, "models--xiaomi-research--Xiaomi-OCR-0")
            for d in (legacy_30b, legacy_ds, legacy_dl, keep_qwen, keep_gemma, keep_xiaomi):
                os.makedirs(d, exist_ok=True)
                with open(os.path.join(d, "data.bin"), "wb") as bf:
                    bf.write(b"z" * 4096)
            incomp = os.path.join(keep_qwen, "blobs", "abc.incomplete")
            os.makedirs(os.path.dirname(incomp), exist_ok=True)
            with open(incomp, "wb") as bf:
                bf.write(b"p" * 1024)

            fake_ds = types.SimpleNamespace(
                evict_hf_model_cache=lambda _m: 0,
                print_disk_usage=lambda _tag="DISK": None,
            )
            rep = colab_launch_p16_g4.reclaim_non_p16_g4_disk_space(
                fake_ds,
                extra_hf_roots=(hf_cache,),
                extra_cache_dirs=(os.path.join(tmp, "none"),),
                content_dir=tmp,
            )
            self.assertFalse(os.path.exists(legacy_30b))
            self.assertFalse(os.path.exists(os.path.join(hf_cache, "datasets")))
            self.assertFalse(os.path.exists(legacy_dl))
            self.assertFalse(os.path.exists(incomp))
            self.assertTrue(os.path.isfile(os.path.join(keep_qwen, "data.bin")))
            self.assertTrue(os.path.isfile(os.path.join(keep_gemma, "data.bin")))
            self.assertTrue(os.path.isfile(os.path.join(keep_xiaomi, "data.bin")))
            self.assertGreaterEqual(rep["freed_bytes"], 3 * 4096 + 1024)

            # Verify audit lists flat-layout remaining_hf_models and >=0.5 GiB hf_cache_breakdown
            gib_bytes = 1024**3
            size_map = {
                os.path.normcase(os.path.abspath(keep_qwen)): int(1.2 * gib_bytes),
                os.path.normcase(os.path.abspath(keep_gemma)): int(0.6 * gib_bytes),
                os.path.normcase(os.path.abspath(keep_xiaomi)): int(0.2 * gib_bytes),
            }
            with mock.patch.object(
                colab_launch_p16_g4,
                "_dir_size_bytes",
                side_effect=lambda p, **_kw: size_map.get(os.path.normcase(os.path.abspath(p)), 0),
            ):
                rep2 = colab_launch_p16_g4.reclaim_non_p16_g4_disk_space(
                    fake_ds,
                    extra_hf_roots=(hf_cache,),
                    extra_cache_dirs=(os.path.join(tmp, "none"),),
                    content_dir=tmp,
                )
            rem_paths = {os.path.basename(x["path"]) for x in rep2["remaining_hf_models"]}
            self.assertEqual(
                rem_paths,
                {
                    "models--Qwen--Qwen3.8-27B",
                    "models--google--gemma-4-31B-it",
                    "models--xiaomi-research--Xiaomi-OCR-0",
                },
            )
            bd = rep2["hf_cache_breakdown"]
            self.assertEqual([os.path.basename(x["path"]) for x in bd], ["models--Qwen--Qwen3.8-27B", "models--google--gemma-4-31B-it"])

    def test_openfoodfacts_two_stage_row_group_take_skips_non_danish_images(self) -> None:
        rg_reads: List[tuple] = []
        take_calls: List[tuple] = []

        class _FakeCol:
            def __init__(self, vals: List[Any]) -> None:
                self._vals = vals

            def to_pylist(self) -> List[Any]:
                return list(self._vals)

        class _FakeTable:
            def __init__(self, rg_idx: int, rows: List[Dict[str, Any]], cols: List[str]) -> None:
                self._rg_idx = rg_idx
                self._rows = [{c: r.get(c) for c in cols} for r in rows]

            def column(self, name: str) -> _FakeCol:
                return _FakeCol([r.get(name) for r in self._rows])

            def take(self, indices: Sequence[int]) -> "_FakeTable":
                take_calls.append((self._rg_idx, list(indices)))
                picked = [self._rows[i] for i in indices]
                tbl = _FakeTable(self._rg_idx, picked, list(self._rows[0].keys()) if self._rows else [])
                tbl._rows = picked
                return tbl

            def to_pylist(self) -> List[Dict[str, Any]]:
                return list(self._rows)

        class _FakeSchema:
            names = [*p16_prep.OFF_REQUIRED_COLUMNS, "nutriments"]

        rg_data = [
            [
                {"code": "1001", "countries_tags": ["en:france"], "images": [{"key": "front", "rev": 1}], "ingredients_text": [], "product_name": [], "lang": "fr"},
                {"code": "1002", "countries_tags": ["en:germany"], "images": [{"key": "front", "rev": 1}], "ingredients_text": [], "product_name": [], "lang": "de"},
                {"code": "1003", "countries_tags": None, "images": None, "ingredients_text": [], "product_name": [], "lang": ""},
            ],
            [
                {"code": "2001", "countries_tags": ["en:france"], "images": [{"key": "front", "rev": 1}], "ingredients_text": [], "product_name": [], "lang": "fr"},
                {"code": "5700000000001", "countries_tags": ["en:denmark"], "images": [{"key": "ingredients_da", "rev": 3}], "ingredients_text": [{"lang": "da", "text": "Rugmel"}], "product_name": [{"lang": "da", "text": "Brød 1"}], "lang": "da"},
                {"code": "2003", "countries_tags": ["en:spain"], "images": [{"key": "front", "rev": 1}], "ingredients_text": [], "product_name": [], "lang": "es"},
                {"code": "5700000000002", "countries_tags": ["da:danmark"], "images": [{"key": "front_da", "rev": 4}], "ingredients_text": [{"lang": "da", "text": "Mælk"}], "product_name": [{"lang": "da", "text": "Mælk 2"}], "lang": "da"},
            ],
            [
                {"code": "3001", "countries_tags": ["en:sweden"], "images": [{"key": "front", "rev": 1}], "ingredients_text": [], "product_name": [], "lang": "sv"},
                {"code": "3002", "countries_tags": ["en:sweden"], "images": [{"key": "front", "rev": 2}], "ingredients_text": [], "product_name": [], "lang": "sv"},
            ],
        ]

        class _FakeRgParquetFile:
            schema_arrow = _FakeSchema()
            num_row_groups = len(rg_data)

            def read_row_group(self, rg_idx: int, columns: Optional[Sequence[str]] = None) -> _FakeTable:
                cols = list(columns or [])
                rg_reads.append((rg_idx, cols))
                return _FakeTable(rg_idx, rg_data[rg_idx], cols)

            def iter_batches(self, **_kw: Any) -> Any:
                raise AssertionError("iter_batches should not be called when read_row_group two-stage filtering is active")

        out_buf = io.StringIO()
        with contextlib.redirect_stdout(out_buf):
            records = list(
                p16_prep.iter_openfoodfacts_danish_records(
                    "mock://food.parquet",
                    parquet_file_factory=lambda _src: _FakeRgParquetFile(),
                )
            )
        self.assertEqual([r["code"] for r in records], ["5700000000001", "5700000000002"])
        # RG 0 and RG 2 MUST ONLY read ["countries_tags"] and NEVER touch "images"
        self.assertEqual([cols for idx, cols in rg_reads if idx == 0], [["countries_tags"]])
        self.assertEqual([cols for idx, cols in rg_reads if idx == 2], [["countries_tags"]])
        # RG 1 reads countries_tags first, then pruned cols + .take([1, 3])
        self.assertEqual(
            [cols for idx, cols in rg_reads if idx == 1],
            [["countries_tags"], list(p16_prep.OFF_REQUIRED_COLUMNS)],
        )
        self.assertEqual(take_calls, [(1, [1, 3])])
        self.assertIn("[P16 PREP OFF SCAN] rg=3/3 scanned=9 dk_cands=2", out_buf.getvalue())

    def test_p16_dtype_helper_wikimedia_cap_and_no_legacy_calls(self) -> None:
        class _V5Model:
            @classmethod
            def from_pretrained(cls, mid: str, **kw: Any) -> Any:
                if "torch_dtype" in kw:
                    raise TypeError("torch_dtype unsupported")
                return ("v5", mid, kw)

        class _LegacyModel:
            @classmethod
            def from_pretrained(cls, mid: str, **kw: Any) -> Any:
                if "dtype" in kw:
                    raise TypeError("dtype unsupported")
                return ("legacy", mid, kw)

        r1 = p16.from_pretrained_with_dtype(_V5Model, "m1", dtype="bf16", trust_remote_code=True)
        self.assertEqual(r1, ("v5", "m1", {"dtype": "bf16", "trust_remote_code": True}))
        r2 = p16.from_pretrained_with_dtype(_LegacyModel, "m2", dtype="bf16", trust_remote_code=True)
        self.assertEqual(r2, ("legacy", "m2", {"torch_dtype": "bf16", "trust_remote_code": True}))

        # Verify Wikimedia default max_subcats == 36 & candidate cap halts subcat expansion early
        sig = inspect.signature(p16_prep.fetch_wikimedia_candidates)
        self.assertEqual(sig.parameters["max_subcats"].default, 36)

        subcat_queried: List[str] = []

        def _cap_api(params: Dict[str, Any]) -> Dict[str, Any]:
            if params.get("list") == "categorymembers" and params.get("cmtype") == "subcat":
                subcat_queried.append(str(params.get("cmtitle")))
                return {"query": {"categorymembers": [{"title": "Category:Sub_should_not_crawl"}]}}
            gcm = str(params.get("gcmtitle") or "")
            if gcm == "Category:Movia":
                # Emit 1400 unique candidates >= cand_cap (max(10*6, 1400)) on depth 0
                pages = {
                    str(i): {
                        "title": f"File:Sign_{i:04d}.jpg",
                        "imageinfo": [
                            {"thumburl": f"https://upload.wikimedia.org/x/Sign_{i:04d}.jpg", "mime": "image/jpeg", "width": 800, "height": 600}
                        ],
                    }
                    for i in range(1400)
                }
                return {"query": {"pages": pages}}
            subcat_queried.append(gcm)
            return {"query": {"pages": {}}}

        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            capped = p16_prep.fetch_wikimedia_candidates(
                categories=("Movia",),
                max_per_source=10,
                max_depth=2,
                api_get_json_fn=_cap_api,
            )
        self.assertEqual(len(capped), 1400)
        self.assertEqual(subcat_queried, [])
        self.assertIn("[P16 PREP WIKI API]", buf.getvalue())

        # Verify no bare AutoModelForImageTextToText.from_pretrained or fsync_every_lines= remains
        for fname in ("p16_ocr_common.py", "p16_g4_label_and_curate.py", "p16_g4_train_export_eval.py"):
            with open(os.path.join(SCRIPT_DIR, fname), "r", encoding="utf-8") as rf:
                src = rf.read()
            self.assertNotIn("AutoModelForImageTextToText.from_pretrained", src, msg=fname)
            self.assertNotIn("fsync_every_lines", src, msg=fname)

    def test_p17_roi_merge_and_gate_golden_fixture(self) -> None:
        from pathlib import Path

        golden_path = (
            Path(__file__).resolve().parent.parent
            / "core-data"
            / "src"
            / "test"
            / "resources"
            / "p17_roi_merge_golden.json"
        )
        self.assertTrue(golden_path.is_file(), f"Missing golden fixture: {golden_path}")
        golden = json.loads(golden_path.read_text(encoding="utf-8"))

        for case in golden["merge_cases"]:
            rois = [(str(z), str(t)) for z, t in case["rois"]]
            actual = p16.merge_full_and_roi_texts(case["full"], rois)
            self.assertEqual(actual, case["expected"], msg=f"merge_cases[{case['name']}]")
            if case["name"] == "wild_02_single_char_diff_long_line_discarded":
                legacy = p16.merge_full_and_roi_texts_legacy_exact(case["full"], rois)
                self.assertNotEqual(legacy, case["expected"], msg="legacy exact dedup should duplicate wild_02")

        for gcase in golden["gate_cases"]:
            self.assertEqual(
                p16.should_run_roi_pass(gcase["full"]),
                bool(gcase["expected"]),
                msg=f"gate_cases[{gcase['name']}]",
            )
        self.assertFalse(p16.should_run_roi_pass(None))

    def test_p0_zh_font_guard_and_glyph_coverage(self) -> None:
        import random
        from PIL import ImageFont

        rng = random.Random(42)
        orig_isfile = p16_prep.os.path.isfile
        try:
            p16_prep.os.path.isfile = lambda _p: False  # type: ignore[assignment]
            with self.assertRaises(RuntimeError):
                p16_prep.render_clean_en_zh_doc(9001, "zh", (None, None, None), rng)
        finally:
            p16_prep.os.path.isfile = orig_isfile  # type: ignore[assignment]

        arial_path = r"C:\Windows\Fonts\arial.ttf"
        msyh_path = r"C:\Windows\Fonts\msyh.ttc"
        if not (os.path.isfile(arial_path) and os.path.isfile(msyh_path)):
            self.skipTest("Windows reference fonts arial.ttf / msyh.ttc not available")

        latin_fnt = ImageFont.truetype(arial_path, 22)
        with self.assertRaises(RuntimeError):
            p16_prep._assert_font_covers(latin_fnt, "订单编号 #1001")

        cjk_fnt = ImageFont.truetype(msyh_path, 22)
        p16_prep._assert_font_covers(cjk_fnt, "订单编号 #1001 拿铁咖啡 · 谢谢惠顾")

    def test_p17_snapper_v2_golden_fixture(self) -> None:
        from pathlib import Path

        golden_path = (
            Path(__file__).resolve().parent.parent
            / "core-dictionary"
            / "src"
            / "test"
            / "resources"
            / "p17_snapper_v2_golden.json"
        )
        self.assertTrue(golden_path.is_file(), f"Missing golden fixture: {golden_path}")
        golden = json.loads(golden_path.read_text(encoding="utf-8"))

        with tempfile.TemporaryDirectory() as tmp:
            db_path = os.path.join(tmp, "dk.db")
            aux_path = os.path.join(tmp, "aux.db")

            c1 = sqlite3.connect(db_path)
            c1.executescript(
                """
                CREATE TABLE entries (
                    id INTEGER PRIMARY KEY,
                    lang TEXT NOT NULL,
                    lemma TEXT NOT NULL,
                    lemma_lower TEXT NOT NULL,
                    search_ascii TEXT NOT NULL,
                    pos TEXT NOT NULL,
                    freq_rank INTEGER DEFAULT 999999
                );
                CREATE TABLE inflections (
                    form_lower TEXT NOT NULL,
                    form_ascii TEXT NOT NULL,
                    lang TEXT NOT NULL,
                    entry_id INTEGER NOT NULL,
                    gram_tag TEXT,
                    PRIMARY KEY (form_lower, lang, entry_id)
                ) WITHOUT ROWID;
                """
            )
            for idx, (word, rk) in enumerate(golden["vocab"].items(), 1):
                ae_aa = word.replace("æ", "ae").replace("ø", "o").replace("å", "aa")
                a_o_a = word.replace("æ", "a").replace("ø", "o").replace("å", "a")
                ae_o_a = word.replace("æ", "ae").replace("ø", "o").replace("å", "a")
                c1.execute(
                    "INSERT INTO entries VALUES (?, 'da', ?, ?, ?, 'noun', ?)",
                    (idx, word, word, ae_aa, int(rk)),
                )
                c1.execute(
                    "INSERT OR IGNORE INTO inflections VALUES (?, ?, 'da', ?, 'sg')",
                    (word, a_o_a, idx),
                )
                c1.execute(
                    "INSERT OR IGNORE INTO inflections VALUES (?, ?, 'da', ?, 'pl')",
                    (word, ae_o_a, idx),
                )
            c1.commit()
            c1.close()

            c2 = sqlite3.connect(aux_path)
            c2.executescript(
                """
                CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT) WITHOUT ROWID;
                CREATE TABLE form_zipf (form TEXT PRIMARY KEY, zipf REAL NOT NULL) WITHOUT ROWID;
                CREATE TABLE en_guard (word TEXT PRIMARY KEY) WITHOUT ROWID;
                """
            )
            c2.execute("INSERT INTO meta VALUES ('schema', 'dkapp_ocr_aux_v1')")
            c2.execute("INSERT INTO meta VALUES ('pad', ?)", ("x" * 1200,))
            for w, z in golden["form_zipf"].items():
                c2.execute("INSERT INTO form_zipf VALUES (?, ?)", (w, float(z)))
            for w in golden["en_guard"]:
                c2.execute("INSERT INTO en_guard VALUES (?)", (w,))
            c2.commit()
            c2.close()

            snap_aux = p16.DanishOcrLexiconSnapperPy(db_path, aux_db_path=aux_path, enable_v2=True)
            snap_noaux = p16.DanishOcrLexiconSnapperPy(db_path, aux_db_path=None, enable_v2=True)
            try:
                for case in golden["cases"]:
                    snap = snap_aux if case["aux"] else snap_noaux
                    out, changes = snap.snap_document(case["input"])
                    self.assertEqual(out, case["expected_text"], msg=f"case={case['name']}")
                    self.assertEqual(changes, case["expected_changes"], msg=f"changes={case['name']}")
            finally:
                snap_aux.close()
                snap_noaux.close()

    def test_clean_vlm_ocr_text_shared_otsl_fixture(self) -> None:
        fixture_path = os.path.join(
            os.path.dirname(SCRIPT_DIR),
            "core-mt",
            "src",
            "test",
            "resources",
            "p19_otsl_cleaning_cases.json",
        )
        with open(fixture_path, "r", encoding="utf-8") as rf:
            cases = json.load(rf)
        self.assertGreaterEqual(len(cases), 8)
        for c in cases:
            self.assertEqual(
                p16.clean_vlm_ocr_text(c["raw"]),
                c["expected"],
                msg=f"OTSL case failed: {c['name']}",
            )


if __name__ == "__main__":
    unittest.main()
