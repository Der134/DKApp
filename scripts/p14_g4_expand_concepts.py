#!/usr/bin/env python3
"""
DKApp P14 (Track B) - Colab G4 (RTX PRO 6000 Blackwell 96GiB) Chinese & Structured Concept Expander.

Connects to a local vLLM OpenAI-compatible endpoint on G4 hosting `Qwen/Qwen4-35B-A3B`
(FP8 / NVFP4 with host-memory engram offloading, thinking="off") or BF16 `Qwen/Qwen3.8-27B`.
Reads all 25,583 Danish lemmas from `dk_lexicon_full.db` and writes resumable JSONL
(`p14_zh_concepts_g4.jsonl`) to Google Drive for parallel consumption by A100.
"""

from __future__ import annotations

import argparse
import concurrent.futures
import json
import os
import re
import sqlite3
import sys
import time
import urllib.error
import urllib.request
from typing import Any, Dict, List, Set

SYSTEM_PROMPT = (
    "你是精通丹麦语社会文化与现代中文口语表达的双语词典专家。"
    "针对给定丹麦语词条，请产出最贴近中国人在丹麦生活/学习/就医/出行时实际搜索意图的中文口语同义词与情景检索词。"
    "严禁输出思维过程或多余解释，必须仅返回一行合法 JSON 对象："
    '{"entry_id": int, "zh_colloquial": [str], "scenarios": [str], "en_aliases": [str]}'
)


def load_done_ids(output_jsonl: str) -> Set[int]:
    done: Set[int] = set()
    if not os.path.exists(output_jsonl):
        return done
    with open(output_jsonl, "r", encoding="utf-8") as rf:
        for line in rf:
            line = line.strip()
            if not line:
                continue
            try:
                obj = json.loads(line)
                if isinstance(obj.get("entry_id"), int):
                    done.add(obj["entry_id"])
            except Exception:
                continue
    return done


def load_danish_entries(db_path: str, done_ids: Set[int], limit: int = 0) -> List[Dict[str, Any]]:
    con = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
    con.row_factory = sqlite3.Row
    try:
        rows = con.execute(
            """
            SELECT id, lemma, pos, gender, zh_gloss, en_summary, freq_rank
            FROM entries
            WHERE lang = 'da'
            ORDER BY COALESCE(freq_rank, 999999) ASC, id ASC
            """
        ).fetchall()
    finally:
        con.close()

    out: List[Dict[str, Any]] = []
    for r in rows:
        eid = int(r["id"])
        if eid in done_ids:
            continue
        out.append({
            "entry_id": eid,
            "lemma": r["lemma"] or "",
            "pos": r["pos"] or "",
            "gender": r["gender"] or "",
            "zh_gloss": r["zh_gloss"] or "",
            "en_summary": r["en_summary"] or "",
            "freq_rank": int(r["freq_rank"] or 999999),
        })
        if 0 < limit <= len(out):
            break
    return out


def strip_thinking_and_extract_json(text: str) -> Dict[str, Any]:
    cleaned = re.sub(r"<think>.*?</think>", "", text, flags=re.S)
    cleaned = re.sub(r"<\|channel>thought.*?<channel\|>", "", cleaned, flags=re.S).strip()
    m = re.search(r"\{.*\}", cleaned, flags=re.S)
    if not m:
        raise ValueError(f"No JSON object found in model output: {cleaned[:160]!r}")
    return json.loads(m.group(0))


def call_vllm_chat(
    endpoint: str,
    model_name: str,
    entry: Dict[str, Any],
    timeout_sec: float = 45.0,
) -> Dict[str, Any]:
    user_msg = (
        f"entry_id={entry['entry_id']}\n"
        f"lemma={entry['lemma']} ({entry['pos']} {entry['gender']})\n"
        f"existing_zh={entry['zh_gloss']}\n"
        f"en_summary={entry['en_summary']}\n"
        "请生成：\n"
        "1) 3~6 个中文口语/文化生活同义搜索词（例如 sundhedskort->看病黄卡/丹麦医保卡, pant->退瓶子押金/空瓶回收）；\n"
        "2) 1~2 个高频使用场景短语；\n"
        "3) 1~3 个地道英文口语检索别名。严格返回单行 JSON。"
    )
    payload = {
        "model": model_name,
        "messages": [
            {"role": "system", "content": SYSTEM_PROMPT},
            {"role": "user", "content": user_msg},
        ],
        "temperature": 0.2,
        "max_tokens": 220,
        "extra_body": {"chat_template_kwargs": {"enable_thinking": False}},
    }
    req = urllib.request.Request(
        endpoint.rstrip("/") + "/v1/chat/completions",
        data=json.dumps(payload).encode("utf-8"),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=timeout_sec) as resp:
        body = json.loads(resp.read().decode("utf-8"))
    content = body["choices"][0]["message"]["content"]
    parsed = strip_thinking_and_extract_json(content)
    parsed["entry_id"] = entry["entry_id"]
    parsed["lemma"] = entry["lemma"]
    parsed["teacher_model"] = model_name
    for key in ("zh_colloquial", "scenarios", "en_aliases"):
        val = parsed.get(key)
        if not isinstance(val, list):
            parsed[key] = []
        else:
            parsed[key] = [str(x).strip() for x in val if str(x).strip()][:8]
    return parsed


def main() -> int:
    parser = argparse.ArgumentParser(description="G4 vLLM concept expansion for DKApp P14.")
    parser.add_argument("--db-path", required=True, help="Path to dk_lexicon_full.db")
    parser.add_argument("--output-jsonl", required=True, help="Google Drive JSONL output path")
    parser.add_argument("--endpoint", default="http://127.0.0.1:8000")
    parser.add_argument("--model", default="Qwen/Qwen4-35B-A3B")
    parser.add_argument("--workers", type=int, default=24)
    parser.add_argument("--limit", type=int, default=0)
    args = parser.parse_args()

    os.makedirs(os.path.dirname(os.path.abspath(args.output_jsonl)), exist_ok=True)
    done_ids = load_done_ids(args.output_jsonl)
    pending = load_danish_entries(args.db_path, done_ids, limit=args.limit)
    print(f"[P14 G4] already_done={len(done_ids)}, pending={len(pending)}, model={args.model}")
    if not pending:
        return 0

    t0 = time.time()
    ok = 0
    err = 0
    with open(args.output_jsonl, "a", encoding="utf-8", buffering=1) as wf:
        with concurrent.futures.ThreadPoolExecutor(max_workers=max(1, args.workers)) as ex:
            futs = {
                ex.submit(call_vllm_chat, args.endpoint, args.model, e): e["entry_id"]
                for e in pending
            }
            for fut in concurrent.futures.as_completed(futs):
                eid = futs[fut]
                try:
                    rec = fut.result()
                    wf.write(json.dumps(rec, ensure_ascii=False) + "\n")
                    ok += 1
                    if ok % 250 == 0:
                        elapsed = time.time() - t0
                        print(f"[P14 G4] ok={ok}/{len(pending)} err={err} rate={ok/max(elapsed,0.1):.1f} req/s")
                except Exception as exc:
                    err += 1
                    if err <= 10:
                        print(f"[P14 G4 WARN] entry_id={eid} failed: {exc}", file=sys.stderr)
    print(f"[P14 G4 DONE] ok={ok} err={err} elapsed={time.time() - t0:.1f}s")
    return 0


if __name__ == "__main__":
    sys.exit(main())
