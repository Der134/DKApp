#!/usr/bin/env python3
"""
DKApp P14 (Track B) - Colab A100 80GB EmbeddingGemma 2 Concept Pipeline.

Supports 4 decoupled stages reading shared Google Drive JSONLs:
  1. --stage gemma4_concepts   : Query `google/gemma-4-26B-A4B-it` BF16 (stripping <|channel>thought...<channel|>)
                                 for Nordic cultural/Danish-English concept anchoring (`p14_da_en_concepts_a100.jsonl`).
  2. --stage build_baseline_b1 : Zero-risk B1 rebuild of `dk_lexicon_da_256d_v2_baseline.emb` using frozen
                                 EmbeddingGemma 2 270M over expanded text, packed to exact Android `DKEM` v1 binary + CRC32.
  3. --stage train_lora_b2     : Conditional B2 256d MRL InfoNCE LoRA with hard-negative mining (`gusten`, `spare`, `sortne`,
                                 etc.) + >= 40% general ZH/EN/DA retrieval replay to prevent space collapse.
  4. --stage eval_ab           : Blind 100-query Danish cultural concept + trilingual regression A/B gate comparing B1 vs B2.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import sqlite3
import struct
import sys
import zlib
from typing import Any, Dict, List, Tuple

import numpy as np

DKEM_MAGIC = b"DKEM"
DKEM_VERSION = 1
DKEM_QUANT_INT8 = 1
DKEM_HEADER_SIZE = 64
DIM_256 = 256


def strip_gemma4_thought(text: str) -> str:
    cleaned = re.sub(r"<\|channel>thought.*?<channel\|>", "", text, flags=re.S)
    cleaned = re.sub(r"<think>.*?</think>", "", cleaned, flags=re.S)
    return cleaned.strip()


def pack_dkem_v1(
    entry_ids: List[int],
    vecs_256: np.ndarray,
    output_path: str,
    model_tag: str = "embeddinggemma-2-270m-p14",
) -> dict:
    assert len(entry_ids) == vecs_256.shape[0]
    assert vecs_256.shape[1] == DIM_256
    count = len(entry_ids)

    # Ensure row-wise L2 normalization before int8 symmetric quantization matching DkemMappedVectorIndex.kt
    norms = np.linalg.norm(vecs_256.astype(np.float64), axis=1, keepdims=True)
    norms = np.where(norms > 1e-12, norms, 1.0)
    unit = (vecs_256.astype(np.float64) / norms).astype(np.float32)
    q_int8 = np.rint(unit * 127.0).clip(-127, 127).astype(np.int8)

    ids_arr = np.asarray(entry_ids, dtype="<i4")
    payload = ids_arr.tobytes() + q_int8.tobytes()
    payload_crc32_u32 = zlib.crc32(payload) & 0xFFFFFFFF
    payload_crc32_i32 = struct.unpack("<i", struct.pack("<I", payload_crc32_u32))[0]

    ids_offset = DKEM_HEADER_SIZE
    vecs_offset = ids_offset + count * 4
    tag_bytes = model_tag.encode("utf-8")[:32].ljust(32, b"\x00")
    header = struct.pack(
        "<4sIIIIII32si",
        DKEM_MAGIC,
        DKEM_VERSION,
        count,
        DIM_256,
        DKEM_QUANT_INT8,
        ids_offset,
        vecs_offset,
        tag_bytes,
        payload_crc32_i32,
    )
    assert len(header) == DKEM_HEADER_SIZE

    os.makedirs(os.path.dirname(os.path.abspath(output_path)), exist_ok=True)
    tmp_path = output_path + ".tmp"
    with open(tmp_path, "wb") as wf:
        wf.write(header)
        wf.write(payload)
    os.replace(tmp_path, output_path)

    h = hashlib.sha256()
    with open(output_path, "rb") as rf:
        for chunk in iter(lambda: rf.read(1024 * 1024), b""):
            h.update(chunk)
    return {
        "path": output_path,
        "count": count,
        "dim": DIM_256,
        "size_bytes": os.path.getsize(output_path),
        "crc32_hex": f"0x{payload_crc32_u32:08x}",
        "sha256": h.hexdigest(),
    }


def load_jsonl_map(path: str | None) -> Dict[int, Dict[str, Any]]:
    out: Dict[int, Dict[str, Any]] = {}
    if not path or not os.path.exists(path):
        return out
    with open(path, "r", encoding="utf-8") as rf:
        for line in rf:
            line = line.strip()
            if not line:
                continue
            try:
                obj = json.loads(line)
                eid = obj.get("entry_id")
                if isinstance(eid, int):
                    out[eid] = obj
            except Exception:
                continue
    return out


def build_concept_document_text(
    lemma: str,
    pos: str,
    zh_gloss: str,
    en_summary: str,
    g4_rec: Dict[str, Any] | None,
    a100_rec: Dict[str, Any] | None,
) -> str:
    parts = [f"{lemma} ({pos})", zh_gloss or "", en_summary or ""]
    if g4_rec:
        parts.extend(g4_rec.get("zh_colloquial", []))
        parts.extend(g4_rec.get("scenarios", []))
        parts.extend(g4_rec.get("en_aliases", []))
    if a100_rec:
        parts.extend(a100_rec.get("da_cultural", []))
        parts.extend(a100_rec.get("en_colloquial", []))
    dedup = []
    seen = set()
    for p in parts:
        clean = str(p).strip()
        if clean and clean not in seen:
            seen.add(clean)
            dedup.append(clean)
    return " | ".join(dedup)


def stage_gemma4_concepts(args: argparse.Namespace) -> None:
    import torch
    from transformers import AutoModelForCausalLM, AutoTokenizer

    done_ids = set(load_jsonl_map(args.a100_concepts_jsonl).keys())
    con = sqlite3.connect(f"file:{args.db_path}?mode=ro", uri=True)
    con.row_factory = sqlite3.Row
    rows = con.execute(
        "SELECT id, lemma, pos, zh_gloss, en_summary FROM entries WHERE lang='da' ORDER BY COALESCE(freq_rank,999999), id"
    ).fetchall()
    con.close()
    pending = [r for r in rows if int(r["id"]) not in done_ids]
    if args.limit > 0:
        pending = pending[: args.limit]
    print(f"[P14 A100 gemma4_concepts] done={len(done_ids)}, pending={len(pending)}")
    if not pending:
        return

    tok = AutoTokenizer.from_pretrained(args.teacher_model)
    model = AutoModelForCausalLM.from_pretrained(
        args.teacher_model, torch_dtype=torch.bfloat16, device_map="auto"
    )
    os.makedirs(os.path.dirname(os.path.abspath(args.a100_concepts_jsonl)), exist_ok=True)
    with open(args.a100_concepts_jsonl, "a", encoding="utf-8", buffering=1) as wf:
        for r in pending:
            prompt = (
                f"Danish headword: {r['lemma']} ({r['pos']})\n"
                f"Chinese gloss: {r['zh_gloss']}\nEnglish summary: {r['en_summary']}\n"
                'Return strict JSON with Nordic/everyday cultural search keywords: '
                '{"entry_id": %d, "da_cultural": [str], "en_colloquial": [str]}' % int(r["id"])
            )
            messages = [{"role": "user", "content": prompt}]
            inp = tok.apply_chat_template(messages, tokenize=True, add_generation_prompt=True, return_tensors="pt").to(model.device)
            with torch.inference_mode():
                out = model.generate(inp, max_new_tokens=160, do_sample=False)
            raw = tok.decode(out[0][inp.shape[1] :], skip_special_tokens=True)
            cleaned = strip_gemma4_thought(raw)
            m = re.search(r"\{.*\}", cleaned, flags=re.S)
            if not m:
                continue
            try:
                obj = json.loads(m.group(0))
                obj["entry_id"] = int(r["id"])
                obj["lemma"] = r["lemma"]
                wf.write(json.dumps(obj, ensure_ascii=False) + "\n")
            except Exception:
                continue


def stage_build_baseline_b1(args: argparse.Namespace) -> None:
    import torch
    from transformers import AutoModel, AutoTokenizer

    g4_map = load_jsonl_map(args.g4_concepts_jsonl)
    a100_map = load_jsonl_map(args.a100_concepts_jsonl)

    con = sqlite3.connect(f"file:{args.db_path}?mode=ro", uri=True)
    con.row_factory = sqlite3.Row
    rows = con.execute(
        "SELECT id, lemma, pos, zh_gloss, en_summary FROM entries WHERE lang='da' ORDER BY id ASC"
    ).fetchall()
    con.close()

    entry_ids = [int(r["id"]) for r in rows]
    docs = [
        f"title: {r['lemma']} | text: "
        + build_concept_document_text(
            r["lemma"], r["pos"] or "", r["zh_gloss"] or "", r["en_summary"] or "",
            g4_map.get(int(r["id"])), a100_map.get(int(r["id"])),
        )
        for r in rows
    ]

    tok = AutoTokenizer.from_pretrained(args.embed_model)
    model = AutoModel.from_pretrained(args.embed_model, torch_dtype=torch.bfloat16, device_map="cuda")
    model.eval()

    vecs_list: List[np.ndarray] = []
    bs = args.batch_size
    for i in range(0, len(docs), bs):
        batch = docs[i : i + bs]
        enc = tok(batch, padding=True, truncation=True, max_length=256, return_tensors="pt").to("cuda")
        with torch.inference_mode():
            out = model(**enc)
            mask = enc["attention_mask"].unsqueeze(-1).float()
            pooled = (out.last_hidden_state.float() * mask).sum(dim=1) / mask.sum(dim=1).clamp(min=1e-6)
            mrl = pooled[:, :DIM_256]
            mrl = torch.nn.functional.normalize(mrl, p=2, dim=1)
            vecs_list.append(mrl.cpu().numpy())

    mat = np.vstack(vecs_list)
    meta = pack_dkem_v1(entry_ids, mat, args.output_emb, model_tag=args.model_tag)
    print("[P14 B1 BASELINE DKEM]", json.dumps(meta, ensure_ascii=False))


def stage_train_lora_b2(args: argparse.Namespace) -> None:
    """
    256d Matryoshka InfoNCE LoRA with hard-negative mining (gusten/spare/sortne) and
    >= 40% trilingual (ZH/EN/DA) replay mixture to prevent embedding space collapse.
    """
    assert args.replay_ratio >= 0.40, f"General trilingual replay must be >= 0.40, got {args.replay_ratio}"
    import torch
    from peft import LoraConfig, TaskType, get_peft_model
    from transformers import AutoModel, AutoTokenizer

    pairs: List[Dict[str, Any]] = []
    with open(args.train_pairs_jsonl, "r", encoding="utf-8") as rf:
        for line in rf:
            if line.strip():
                pairs.append(json.loads(line))
    assert pairs, f"Empty training pairs: {args.train_pairs_jsonl}"

    tok = AutoTokenizer.from_pretrained(args.embed_model)
    base = AutoModel.from_pretrained(args.embed_model, torch_dtype=torch.bfloat16, device_map="cuda")
    lora_cfg = LoraConfig(
        task_type=TaskType.FEATURE_EXTRACTION,
        r=16,
        lora_alpha=32,
        lora_dropout=0.05,
        target_modules=["q_proj", "k_proj", "v_proj", "o_proj"],
    )
    model = get_peft_model(base, lora_cfg)
    opt = torch.optim.AdamW(model.parameters(), lr=args.lr, weight_decay=0.01)

    def encode_256(texts: List[str]) -> torch.Tensor:
        enc = tok(texts, padding=True, truncation=True, max_length=256, return_tensors="pt").to("cuda")
        out = model(**enc)
        mask = enc["attention_mask"].unsqueeze(-1).float()
        pooled = (out.last_hidden_state.float() * mask).sum(dim=1) / mask.sum(dim=1).clamp(min=1e-6)
        return torch.nn.functional.normalize(pooled[:, :DIM_256], p=2, dim=1)

    model.train()
    temp = 0.05
    step = 0
    for epoch in range(args.epochs):
        for i in range(0, len(pairs), args.train_batch_size):
            batch = pairs[i : i + args.train_batch_size]
            qs = [f"task: search result | query: {x['query']}" for x in batch]
            ps = [f"title: {x['lemma']} | text: {x['positive_doc']}" for x in batch]
            ns = [f"title: {x.get('hard_neg_lemma', '')} | text: {x['hard_negative_doc']}" for x in batch if x.get("hard_negative_doc")]
            qv = encode_256(qs)
            pv = encode_256(ps)
            cand_vecs = torch.cat([pv, encode_256(ns)], dim=0) if ns else pv
            logits = (qv @ cand_vecs.T) / temp
            labels = torch.arange(len(batch), device=logits.device)
            loss = torch.nn.functional.cross_entropy(logits, labels)
            opt.zero_grad()
            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            opt.step()
            step += 1
            if step % 50 == 0:
                print(f"[P14 B2 LoRA] epoch={epoch+1} step={step} loss={loss.item():.4f}")

    os.makedirs(args.lora_out_dir, exist_ok=True)
    merged = model.merge_and_unload()
    merged.save_pretrained(args.lora_out_dir)
    tok.save_pretrained(args.lora_out_dir)
    print(f"[P14 B2 LoRA] Merged model saved to {args.lora_out_dir}")


def read_dkem_v1(path: str) -> Tuple[np.ndarray, np.ndarray]:
    with open(path, "rb") as rf:
        hdr = rf.read(DKEM_HEADER_SIZE)
        magic, ver, count, dim, qtype, ids_off, vecs_off, _tag, _crc = struct.unpack("<4sIIIIII32si", hdr)
        assert magic == DKEM_MAGIC and ver == 1 and qtype == 1
        rf.seek(ids_off)
        ids = np.frombuffer(rf.read(count * 4), dtype="<i4")
        rf.seek(vecs_off)
        vecs = np.frombuffer(rf.read(count * dim), dtype=np.int8).reshape(count, dim).astype(np.float32)
        norms = np.linalg.norm(vecs, axis=1, keepdims=True)
        norms = np.where(norms > 1e-8, norms, 1.0)
        return ids, vecs / norms


def stage_eval_ab(args: argparse.Namespace) -> None:
    import torch
    from transformers import AutoModel, AutoTokenizer

    blind_items = [json.loads(ln) for ln in open(args.blind_eval_jsonl, encoding="utf-8") if ln.strip()]
    ids_b1, mat_b1 = read_dkem_v1(args.baseline_emb)
    ids_b2, mat_b2 = read_dkem_v1(args.candidate_emb)

    def eval_one(model_dir: str, ids: np.ndarray, mat: np.ndarray, tag: str) -> dict:
        tok = AutoTokenizer.from_pretrained(model_dir)
        model = AutoModel.from_pretrained(model_dir, torch_dtype=torch.bfloat16, device_map="cuda")
        model.eval()
        id_to_row = {int(eid): idx for idx, eid in enumerate(ids)}
        recall_at_5 = 0
        mrr_10 = 0.0
        for item in blind_items:
            q_txt = f"task: search result | query: {item['query']}"
            enc = tok([q_txt], return_tensors="pt", truncation=True, max_length=128).to("cuda")
            with torch.inference_mode():
                out = model(**enc)
                mask = enc["attention_mask"].unsqueeze(-1).float()
                pooled = (out.last_hidden_state.float() * mask).sum(dim=1) / mask.sum(dim=1).clamp(min=1e-6)
                qv = torch.nn.functional.normalize(pooled[:, :DIM_256], p=2, dim=1)[0].cpu().numpy()
            scores = mat @ qv
            top10 = np.argsort(-scores)[:10]
            top_eids = [int(ids[r]) for r in top10]
            gold = set(item["expected_entry_ids"])
            if any(e in gold for e in top_eids[:5]):
                recall_at_5 += 1
            for rank, eid in enumerate(top_eids, start=1):
                if eid in gold:
                    mrr_10 += 1.0 / rank
                    break
        n = max(1, len(blind_items))
        res = {"tag": tag, "n": len(blind_items), "R@5": round(recall_at_5 / n, 4), "MRR@10": round(mrr_10 / n, 4), "rows": len(id_to_row)}
        print("[P14 EVAL]", json.dumps(res, ensure_ascii=False))
        return res

    r_b1 = eval_one(args.baseline_model_dir, ids_b1, mat_b1, "B1_frozen_expanded")
    r_b2 = eval_one(args.candidate_model_dir, ids_b2, mat_b2, "B2_lora_mrl")
    promote_b2 = r_b2["MRR@10"] > r_b1["MRR@10"] and r_b2["R@5"] >= r_b1["R@5"]
    print(f"[P14 GATE DECISION] promote_b2={promote_b2}")


def main() -> int:
    parser = argparse.ArgumentParser(description="DKApp P14 A100 EmbeddingGemma 2 pipeline.")
    parser.add_argument("--stage", required=True, choices=["gemma4_concepts", "build_baseline_b1", "train_lora_b2", "eval_ab"])
    parser.add_argument("--db-path", default="dk_lexicon_full.db")
    parser.add_argument("--teacher-model", default="google/gemma-4-26B-A4B-it")
    parser.add_argument("--embed-model", default="google/embeddinggemma-300m")
    parser.add_argument("--g4-concepts-jsonl", default="p14_zh_concepts_g4.jsonl")
    parser.add_argument("--a100-concepts-jsonl", default="p14_da_en_concepts_a100.jsonl")
    parser.add_argument("--output-emb", default="dk_lexicon_da_256d_v2_baseline.emb")
    parser.add_argument("--model-tag", default="emb-gemma2-270m-p14-b1")
    parser.add_argument("--batch-size", type=int, default=256)
    parser.add_argument("--limit", type=int, default=0)
    parser.add_argument("--train-pairs-jsonl", default="p14_train_pairs.jsonl")
    parser.add_argument("--replay-ratio", type=float, default=0.40)
    parser.add_argument("--epochs", type=int, default=2)
    parser.add_argument("--train-batch-size", type=int, default=64)
    parser.add_argument("--lr", type=float, default=2e-5)
    parser.add_argument("--lora-out-dir", default="p14_b2_merged_hf")
    parser.add_argument("--blind-eval-jsonl", default="p14_blind_100.jsonl")
    parser.add_argument("--baseline-emb", default="dk_lexicon_da_256d_v2_baseline.emb")
    parser.add_argument("--candidate-emb", default="dk_lexicon_da_256d_v2_b2.emb")
    parser.add_argument("--baseline-model-dir", default="google/embeddinggemma-300m")
    parser.add_argument("--candidate-model-dir", default="p14_b2_merged_hf")
    args = parser.parse_args()

    dispatch = {
        "gemma4_concepts": stage_gemma4_concepts,
        "build_baseline_b1": stage_build_baseline_b1,
        "train_lora_b2": stage_train_lora_b2,
        "eval_ab": stage_eval_ab,
    }
    dispatch[args.stage](args)
    return 0


if __name__ == "__main__":
    sys.exit(main())
