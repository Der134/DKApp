#!/usr/bin/env python3
"""
DKApp P14 (Track B) - Colab G4 (RTX PRO 6000 Blackwell 96GiB sm_120) Chinese Concept Expander.

Connects concurrently to a local vLLM OpenAI-compatible server hosting `Qwen/Qwen3.8-27B` BF16
(or `Qwen/Qwen4-35B-A3B` with `thinking="off"`), reads Danish lemmas from `dk_lexicon_full_p14.db`
(`zh_summary` column), and streams resumable records to `g4_p14_zh_concepts.jsonl` on Google Drive
using single-writer isolation and micro-batch `flush + os.fsync` preemption protection.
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
from typing import Any, Dict, List, Optional, Sequence, Set

try:
    from scripts.p14_p15_drive_sync import (
        DEFAULT_SYNC_ROOT,
        ResumableDriveJsonlWriter,
        load_resumable_jsonl,
        resolve_sync_path,
        strip_thinking_tags,
        vllm_chat_completion,
    )
except ImportError:
    from p14_p15_drive_sync import (
        DEFAULT_SYNC_ROOT,
        ResumableDriveJsonlWriter,
        load_resumable_jsonl,
        resolve_sync_path,
        strip_thinking_tags,
        vllm_chat_completion,
    )

SYSTEM_PROMPT = (
    "你是精通丹麦语社会文化与现代中文口语表达的双语词典专家。"
    "针对给定丹麦语词条，请产出最贴近中国人在丹麦生活/学习/就医/出行时实际搜索意图的中文口语同义词与情景检索词。"
    "严禁输出思维过程或多余解释，必须仅返回一行合法 JSON 对象："
    '{"entry_id": int, "zh_colloquial": [str], "scenarios": [str], "en_aliases": [str]}'
)


def load_done_ids(output_jsonl: str, extra_done_jsonls: Sequence[str] = ()) -> Set[int]:
    paths = [output_jsonl] + [p for p in extra_done_jsonls if p]
    _records, done = load_resumable_jsonl(
        paths,
        key_fn=lambda obj: int(obj["entry_id"]) if isinstance(obj.get("entry_id"), int) else None,
        repair_primary=True,
    )
    return done


def load_danish_entries(db_path: str, done_ids: Set[int], limit: int = 0) -> List[Dict[str, Any]]:
    con = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
    con.row_factory = sqlite3.Row
    try:
        rows = con.execute(
            """
            SELECT id, lemma, pos, gender, zh_summary, en_summary, freq_rank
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
        out.append(
            {
                "entry_id": eid,
                "lemma": r["lemma"] or "",
                "pos": r["pos"] or "",
                "gender": r["gender"] or "",
                "zh_summary": r["zh_summary"] or "",
                "en_summary": r["en_summary"] or "",
                "freq_rank": int(r["freq_rank"] or 999999),
            }
        )
        if 0 < limit <= len(out):
            break
    return out


def strip_thinking_and_extract_json(text: str) -> Dict[str, Any]:
    cleaned = strip_thinking_tags(text)
    # Strip optional markdown code fences
    cleaned = re.sub(r"^```(?:json)?\s*|\s*```$", "", cleaned, flags=re.I | re.S).strip()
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
        f"existing_zh={entry['zh_summary']}\n"
        f"en_summary={entry['en_summary']}\n"
        "请生成：\n"
        "1) 3~6 个中文口语/文化生活同义搜索词（例如 sundhedskort->看病黄卡/丹麦医保卡, pant->退瓶子押金/空瓶回收）；\n"
        "2) 1~2 个高频使用场景短语；\n"
        "3) 1~3 个地道英文口语检索别名。严格返回单行 JSON。"
    )
    content = vllm_chat_completion(
        endpoint,
        model_name,
        [
            {"role": "system", "content": SYSTEM_PROMPT},
            {"role": "user", "content": user_msg},
        ],
        temperature=0.2,
        max_tokens=240,
        enable_thinking=False,
        timeout_sec=timeout_sec,
        retries=3,
    )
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


def run_g4_expand_concepts(args: argparse.Namespace) -> Dict[str, Any]:
    output_jsonl = resolve_sync_path(
        args.sync_root,
        args.output_jsonl,
        args.writer_id,
        "p14_zh_concepts.jsonl",
        enforce_isolation=not args.allow_cross_writer_takeover,
    )
    heartbeat_path = args.heartbeat_path or os.path.join(
        os.path.dirname(os.path.abspath(output_jsonl)), f"{args.writer_id}_heartbeat.json"
    )
    extra_done = [p for p in (args.extra_done_jsonl or []) if p]

    done_ids = load_done_ids(output_jsonl, extra_done)
    pending = load_danish_entries(args.db_path, done_ids, limit=args.limit)
    print(
        f"[P14 G4] writer={args.writer_id} already_done={len(done_ids)} "
        f"pending={len(pending)} model={args.model} out={output_jsonl}"
    )
    if not pending:
        return {"already_done": len(done_ids), "ok": 0, "err": 0, "output_jsonl": output_jsonl}

    t0 = time.time()
    ok = 0
    err = 0
    with ResumableDriveJsonlWriter(
        output_jsonl,
        writer_id=args.writer_id if not args.allow_cross_writer_takeover else None,
        flush_every_rows=args.flush_every_rows,
        flush_every_sec=args.flush_every_sec,
        heartbeat_path=heartbeat_path,
        stage_name="p14_g4_expand_concepts",
        initial_done_count=len(done_ids),
    ) as writer:
        with concurrent.futures.ThreadPoolExecutor(max_workers=max(1, args.workers)) as ex:
            futs = {
                ex.submit(call_vllm_chat, args.endpoint, args.model, e, args.timeout_sec): e["entry_id"]
                for e in pending
            }
            for fut in concurrent.futures.as_completed(futs):
                eid = futs[fut]
                try:
                    rec = fut.result()
                    writer.write_record(rec)
                    ok += 1
                    if ok % 250 == 0:
                        elapsed = time.time() - t0
                        print(f"[P14 G4] ok={ok}/{len(pending)} err={err} rate={ok / max(elapsed, 0.1):.1f} req/s")
                except Exception as exc:
                    err += 1
                    if err <= 10:
                        print(f"[P14 G4 WARN] entry_id={eid} failed: {exc}", file=sys.stderr)

    print(f"[P14 G4 DONE] ok={ok} err={err} elapsed={time.time() - t0:.1f}s")
    if pending and ok == 0 and err > 0:
        raise RuntimeError(f"All {err} vLLM concept expansion requests failed (ok=0); refusing to mark stage complete!")
    return {"already_done": len(done_ids), "ok": ok, "err": err, "output_jsonl": output_jsonl}


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="G4 vLLM concept expansion for DKApp P14.")
    parser.add_argument("--db-path", required=True, help="Path to dk_lexicon_full_p14.db")
    parser.add_argument("--sync-root", default=DEFAULT_SYNC_ROOT, help="Shared Google Drive sync folder")
    parser.add_argument("--writer-id", default="g4", help="Single-writer prefix ID (default: g4)")
    parser.add_argument("--output-jsonl", default=None, help="Output JSONL path (defaults to <sync-root>/g4_p14_zh_concepts.jsonl)")
    parser.add_argument("--extra-done-jsonl", action="append", default=[], help="Optional peer JSONL(s) read-only for cross-VM takeover")
    parser.add_argument("--allow-cross-writer-takeover", action="store_true", help="Allow writing to a peer-prefixed file during manual takeover")
    parser.add_argument("--heartbeat-path", default="", help="Optional heartbeat JSON path")
    parser.add_argument("--endpoint", default="http://127.0.0.1:8000")
    parser.add_argument("--model", default="Qwen/Qwen3.8-27B")
    parser.add_argument("--workers", type=int, default=24)
    parser.add_argument("--timeout-sec", type=float, default=45.0)
    parser.add_argument("--limit", type=int, default=0)
    parser.add_argument("--flush-every-rows", type=int, default=50)
    parser.add_argument("--flush-every-sec", type=float, default=30.0)
    return parser


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(argv)
    run_g4_expand_concepts(args)
    return 0


if __name__ == "__main__":
    sys.exit(main())
