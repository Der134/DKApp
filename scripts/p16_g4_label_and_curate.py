#!/usr/bin/env python3
"""
DKApp Milestone P16 - Stage 1 & Stage 2 (G4 96GiB Blackwell):
  - baseline_xiaomi: HF Xiaomi-OCR-0 BF16 inference across real train, replay, and eval pools.
  - teacher_qwen: Qwen/Qwen3.8-27B vision labeling (TRITON_ATTN + TORCH_SDPA / Transformers fallback).
  - teacher_gemma: google/gemma-4-31B-it (or 26B-A4B) vision labeling.
  - curate_mix: 3-way consensus + hard-example mining (2x Tier A) + ~20% self-distilled general replay
    + eval GT adjudication (`eval_p16_gt_locked.json`).
"""

from __future__ import annotations

import argparse
import concurrent.futures
import gc
import json
import os
import random
import re
import sys
from typing import Any, Dict, List, Mapping, Optional, Sequence, Set, Tuple

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if SCRIPT_DIR not in sys.path:
    sys.path.insert(0, SCRIPT_DIR)

import p14_p15_drive_sync as ds
import p16_ocr_common as p16

OCR_TEACHER_SYSTEM_PROMPT = (
    "You are an exact optical character recognition (OCR) transcriber for Danish, English, and German "
    "street signs, menus, timetables, receipts, and food packaging labels."
)

OCR_TEACHER_USER_PROMPT = (
    "Transcribe ALL visible text in this image verbatim in natural reading order.\n"
    "Rules:\n"
    "1. Output ONLY plain transcribed text. Do NOT use Markdown formatting, bold markers (**), headings (#), bullets, code fences, tables with pipes unless literally printed, HTML, or commentary.\n"
    "2. Preserve exact spelling, Danish characters (æ, ø, å, Æ, Ø, Å), German characters (ä, ö, ü, ß), numbers, prices, units (g, %, kJ, kcal, kr.), times (kl., HH:MM), emails, and line breaks.\n"
    "3. Do NOT translate, correct, summarize, or omit small header/footer text."
)


def _load_manifest_and_eval(sync_root: str) -> Tuple[List[Dict[str, Any]], List[Dict[str, Any]]]:
    manifest_path = os.path.join(sync_root, "p16_train_manifest.jsonl")
    eval_gt_path = os.path.join(sync_root, "eval_p16_gt.json")
    if not os.path.isfile(manifest_path):
        raise FileNotFoundError(f"Missing manifest: {manifest_path}")
    if not os.path.isfile(eval_gt_path):
        raise FileNotFoundError(f"Missing eval GT: {eval_gt_path}")
    train_rows = ds.load_resumable_jsonl(manifest_path, id_field="sample_id")[0]
    with open(eval_gt_path, "r", encoding="utf-8") as rf:
        eval_obj = json.load(rf)
    eval_rows = list(eval_obj.get("records") or [])
    return train_rows, eval_rows


def _ensure_extracted_images(sync_root: str, img_root: str, *, include_synth: bool = False) -> None:
    p16.extract_tar_once(os.path.join(sync_root, "eval_p16_wild.tar"), img_root)
    p16.extract_tar_once(os.path.join(sync_root, "p16_train_real.tar"), img_root)
    if include_synth and os.path.isfile(os.path.join(sync_root, "p16_train_synth.tar")):
        p16.extract_tar_once(os.path.join(sync_root, "p16_train_synth.tar"), img_root)


def stage_baseline_xiaomi(args: argparse.Namespace) -> None:
    import torch
    from transformers import AutoModelForImageTextToText, AutoProcessor

    sync_root = p16.assert_p16_isolated_sync_root(args.sync_root)
    _ensure_extracted_images(sync_root, args.img_root, include_synth=False)
    train_rows, eval_rows = _load_manifest_and_eval(sync_root)

    targets: List[Dict[str, Any]] = [
        {"sample_id": r["sample_id"], "rel_path": r["rel_path"], "pool": "eval"}
        for r in eval_rows
    ] + [
        {"sample_id": r["sample_id"], "rel_path": r["rel_path"], "pool": r.get("source", "real")}
        for r in train_rows
        if r.get("tar_file") == "p16_train_real.tar"
    ]
    if args.limit > 0:
        targets = targets[: args.limit]

    out_path = os.path.join(sync_root, "g4_p16_xiaomi_base.jsonl")
    done_rows, done_ids = ds.load_resumable_jsonl(out_path, id_field="sample_id")
    pending = [t for t in targets if t["sample_id"] not in done_ids]
    print(f"[P16 XIAOMI BASE] done={len(done_rows)} pending={len(pending)} model={args.xiaomi_model}")
    if not pending:
        ds.write_done_flag(sync_root, "g4", "g4_p16_xiaomi_base_done.json", {"total": len(done_rows)}, limit=int(args.limit))
        return

    processor = AutoProcessor.from_pretrained(args.xiaomi_model, trust_remote_code=True)
    try:
        model = p16.from_pretrained_with_dtype(
            AutoModelForImageTextToText,
            args.xiaomi_model,
            dtype=torch.bfloat16,
            device_map="auto",
            attn_implementation="sdpa",
            trust_remote_code=True,
        ).eval()
    except Exception:
        model = p16.from_pretrained_with_dtype(
            AutoModelForImageTextToText,
            args.xiaomi_model,
            dtype=torch.bfloat16,
            device_map="auto",
            trust_remote_code=True,
        ).eval()

    prompt_prefix = p16.build_xiaomi_hf_train_prefix()
    ok = 0
    err = 0
    try:
        with ds.ResumableDriveJsonlWriter(out_path, writer_id="g4", flush_every_rows=25) as writer:
            for idx, item in enumerate(pending, start=1):
                img_path = os.path.join(args.img_root, item["rel_path"])
                try:
                    scaled = p16.resize_for_xiaomi_ocr(img_path, max_long_edge=p16.DEFAULT_FULL_MAX_EDGE, align=p16.PATCH_ALIGN)
                    inputs = processor(text=[prompt_prefix], images=[scaled], return_tensors="pt").to(model.device)
                    with torch.inference_mode():
                        out_ids = model.generate(
                            **inputs,
                            max_new_tokens=p16.DEFAULT_FULL_MAX_TOKENS,
                            do_sample=False,
                            repetition_penalty=1.0,
                        )
                    in_len = inputs["input_ids"].shape[1]
                    raw_txt = processor.batch_decode(out_ids[:, in_len:], skip_special_tokens=True)[0]
                    cleaned = p16.clean_vlm_ocr_text(raw_txt)
                    writer.write_record(
                        {
                            "sample_id": item["sample_id"],
                            "pool": item["pool"],
                            "text": cleaned,
                            "raw_text": raw_txt,
                            "has_loop": p16.detect_repetition_loop(cleaned),
                        }
                    )
                    ok += 1
                except Exception as exc:
                    err += 1
                    print(f"[P16 XIAOMI WARN] {item['sample_id']} failed: {exc}")
                if idx % 100 == 0 or idx == len(pending):
                    print(f"[P16 XIAOMI BASE] progress={idx}/{len(pending)} ok={ok} err={err}")
    finally:
        del model
        del processor
        gc.collect()
        if torch.cuda.is_available():
            torch.cuda.empty_cache()

    if ok == 0 and err > 0:
        raise RuntimeError(f"All {err} baseline Xiaomi-OCR-0 inferences failed!")
    ds.write_done_flag(
        sync_root,
        "g4",
        "g4_p16_xiaomi_base_done.json",
        {"total_done": len(done_rows) + ok, "errors": err},
        limit=int(args.limit),
    )


def _run_teacher_stage(args: argparse.Namespace, *, teacher_tag: str, model_id: str, out_filename: str, flag_filename: str) -> None:
    sync_root = p16.assert_p16_isolated_sync_root(args.sync_root)
    _ensure_extracted_images(sync_root, args.img_root, include_synth=False)
    train_rows, eval_rows = _load_manifest_and_eval(sync_root)

    targets: List[Dict[str, Any]] = [
        {"sample_id": r["sample_id"], "rel_path": r["rel_path"], "pool": r.get("scene_group", "eval")}
        for r in eval_rows
        if not r.get("gt_immutable", False)
    ] + [
        {"sample_id": r["sample_id"], "rel_path": r["rel_path"], "pool": r.get("source", "real_da")}
        for r in train_rows
        if r.get("needs_teacher", False)
    ]
    if args.limit > 0:
        targets = targets[: args.limit]

    out_path = os.path.join(sync_root, out_filename)
    done_rows, done_ids = ds.load_resumable_jsonl(out_path, id_field="sample_id")
    pending = [t for t in targets if t["sample_id"] not in done_ids]
    print(f"[P16 {teacher_tag}] done={len(done_rows)} pending={len(pending)} model={model_id}")
    if not pending:
        ds.write_done_flag(
            sync_root, "g4", flag_filename, {"total": len(done_rows), "model": model_id}, limit=int(args.limit)
        )
        if args.evict_cache:
            ds.evict_hf_model_cache(model_id)
        return

    ok = 0
    err = 0
    with p16.VllmVisionOrTransformersSession(model_id, port=int(args.vllm_port), log_dir="/content") as sess:
        with ds.ResumableDriveJsonlWriter(out_path, writer_id="g4", flush_every_rows=25) as writer:
            if sess.backend == "vllm" and int(args.workers) > 1:
                def _job(it: Dict[str, Any]) -> Tuple[Dict[str, Any], Optional[str], Optional[str]]:
                    ip = os.path.join(args.img_root, it["rel_path"])
                    try:
                        txt = sess.infer_image(ip, OCR_TEACHER_SYSTEM_PROMPT, OCR_TEACHER_USER_PROMPT, max_tokens=1024)
                        return it, txt, None
                    except Exception as exc:
                        return it, None, str(exc)

                with concurrent.futures.ThreadPoolExecutor(max_workers=int(args.workers)) as pool:
                    for idx, (it, raw_txt, err_msg) in enumerate(pool.map(_job, pending), start=1):
                        if err_msg or not raw_txt:
                            err += 1
                            if err <= 10:
                                print(f"[P16 {teacher_tag} WARN] {it['sample_id']}: {err_msg or 'empty'}")
                            continue
                        cleaned = p16.strip_teacher_markdown(raw_txt)
                        writer.write_record(
                            {
                                "sample_id": it["sample_id"],
                                "pool": it["pool"],
                                "model": model_id,
                                "backend": sess.backend,
                                "text": cleaned,
                                "raw_text": raw_txt,
                                "has_loop": p16.detect_repetition_loop(cleaned),
                            }
                        )
                        ok += 1
                        if idx % 100 == 0 or idx == len(pending):
                            print(f"[P16 {teacher_tag}] progress={idx}/{len(pending)} ok={ok} err={err}")
            else:
                for idx, it in enumerate(pending, start=1):
                    ip = os.path.join(args.img_root, it["rel_path"])
                    try:
                        raw_txt = sess.infer_image(ip, OCR_TEACHER_SYSTEM_PROMPT, OCR_TEACHER_USER_PROMPT, max_tokens=1024)
                        cleaned = p16.strip_teacher_markdown(raw_txt)
                        writer.write_record(
                            {
                                "sample_id": it["sample_id"],
                                "pool": it["pool"],
                                "model": model_id,
                                "backend": sess.backend,
                                "text": cleaned,
                                "raw_text": raw_txt,
                                "has_loop": p16.detect_repetition_loop(cleaned),
                            }
                        )
                        ok += 1
                    except Exception as exc:
                        err += 1
                        if err <= 10:
                            print(f"[P16 {teacher_tag} WARN] {it['sample_id']}: {exc}")
                    if idx % 50 == 0 or idx == len(pending):
                        print(f"[P16 {teacher_tag}] progress={idx}/{len(pending)} ok={ok} err={err}")

    if ok == 0 and err > 0:
        raise RuntimeError(f"All {err} {teacher_tag} teacher calls failed for {model_id}!")
    if args.evict_cache:
        ds.evict_hf_model_cache(model_id)
    ds.write_done_flag(
        sync_root,
        "g4",
        flag_filename,
        {"total_done": len(done_rows) + ok, "errors": err, "model": model_id},
        limit=int(args.limit),
    )


def _lexical_overlap(text: str, hint: str) -> float:
    if not text or not hint:
        return 0.0
    t_toks = set(re.findall(r"[a-zæøå0-9]{3,}", text.lower()))
    h_toks = set(re.findall(r"[a-zæøå0-9]{3,}", hint.lower()))
    if not h_toks:
        return 0.0
    return float(len(t_toks & h_toks)) / float(len(h_toks))


def curate_p16_dataset(
    *,
    train_manifest_rows: Sequence[Mapping[str, Any]],
    eval_gt_rows: Sequence[Mapping[str, Any]],
    xiaomi_by_id: Mapping[str, Mapping[str, Any]],
    qwen_by_id: Mapping[str, Mapping[str, Any]],
    gemma_by_id: Mapping[str, Mapping[str, Any]],
    seed: int = 20261213,
    target_replay_ratio: float = 0.20,
) -> Tuple[List[Dict[str, Any]], List[Dict[str, Any]], Dict[str, Any]]:
    """
    Pure logic for Stage 2 curation:
      1. Locks eval GT (`gt_immutable` preserved verbatim; new wild images locked only when Qwen/Gemma CER <= 0.06).
      2. Real train 3-way consensus + hard-example mining (Tier A 2x when both teachers agree & baseline fails/drops æøå).
      3. Merges 100% exact synthetic hard cases + ~20% self-distilled general replay.
    Returns (locked_eval_records, curated_train_records, stats_dict).
    """
    locked_eval: List[Dict[str, Any]] = []
    dropped_eval: List[str] = []

    for row in eval_gt_rows:
        sid = str(row["sample_id"])
        rec = dict(row)
        if rec.get("gt_immutable", False) and str(rec.get("ground_truth") or "").strip():
            gt = str(rec["ground_truth"]).strip()
            rec["gt_status"] = "locked_human"
            rec["hard_target_terms"] = list(rec.get("hard_target_terms") or p16.extract_hard_target_terms(gt))
            rec["danish_aeoa_words"] = list(rec.get("danish_aeoa_words") or p16.extract_danish_aeoa_words(gt))
            locked_eval.append(rec)
            continue

        q_txt = p16.strip_teacher_markdown(str((qwen_by_id.get(sid) or {}).get("text") or ""))
        g_txt = p16.strip_teacher_markdown(str((gemma_by_id.get(sid) or {}).get("text") or ""))
        if not q_txt or not g_txt or p16.detect_repetition_loop(q_txt) or p16.detect_repetition_loop(g_txt):
            dropped_eval.append(sid)
            continue
        cer_qg = p16.normalized_cer(q_txt, g_txt, collapse_ws=True)
        if cer_qg > 0.06:
            dropped_eval.append(sid)
            continue
        hint = str(rec.get("off_ingredients_hint") or "")
        if hint:
            ov_q = _lexical_overlap(q_txt, hint)
            ov_g = _lexical_overlap(g_txt, hint)
            chosen = g_txt if ov_g > ov_q else q_txt
        else:
            # Gemma 4 31B slight preference on dense OCR if near tie, else cleaner text
            chosen = g_txt if len(g_txt) >= len(q_txt) else q_txt
        rec["ground_truth"] = chosen
        rec["gt_status"] = "locked_teacher_consensus"
        rec["teacher_cer_qg"] = round(cer_qg, 5)
        rec["hard_target_terms"] = p16.extract_hard_target_terms(chosen)
        rec["danish_aeoa_words"] = p16.extract_danish_aeoa_words(chosen)
        locked_eval.append(rec)

    real_curated: List[Dict[str, Any]] = []
    synth_curated: List[Dict[str, Any]] = []
    replay_pool: List[Dict[str, Any]] = []

    tier_a_count = 0
    tier_b_count = 0
    rejected_real = 0

    for item in train_manifest_rows:
        sid = str(item["sample_id"])
        src = str(item.get("source") or "")
        if src == "synthetic_hard":
            gt = p16.clean_vlm_ocr_text(str(item.get("exact_gt") or ""))
            if gt and not p16.detect_repetition_loop(gt):
                synth_curated.append(
                    {
                        "sample_id": sid,
                        "rel_path": item["rel_path"],
                        "source": src,
                        "tier": "synthetic_exact_gt",
                        "sample_weight": 1,
                        "text": gt,
                    }
                )
            continue

        if src == "general_replay":
            base_rec = xiaomi_by_id.get(sid) or {}
            base_txt = p16.clean_vlm_ocr_text(str(base_rec.get("text") or ""))
            fallback_gt = p16.clean_vlm_ocr_text(str(item.get("exact_gt") or ""))
            chosen_replay = ""
            if base_txt and len(base_txt) >= 8 and not p16.detect_repetition_loop(base_txt):
                chosen_replay = base_txt
            elif fallback_gt and len(fallback_gt) >= 8 and not p16.detect_repetition_loop(fallback_gt):
                chosen_replay = fallback_gt
            if chosen_replay:
                replay_pool.append(
                    {
                        "sample_id": sid,
                        "rel_path": item["rel_path"],
                        "source": src,
                        "tier": "general_replay_self_distill",
                        "sample_weight": 1,
                        "text": chosen_replay,
                    }
                )
            continue

        # Real Danish image (openfoodfacts_da / wikimedia_da): 3-way consensus + hard-example mining
        q_txt = p16.strip_teacher_markdown(str((qwen_by_id.get(sid) or {}).get("text") or ""))
        g_txt = p16.strip_teacher_markdown(str((gemma_by_id.get(sid) or {}).get("text") or ""))
        x_txt = p16.clean_vlm_ocr_text(str((xiaomi_by_id.get(sid) or {}).get("text") or ""))

        valid_q = bool(q_txt) and len(q_txt) >= 6 and not p16.detect_repetition_loop(q_txt)
        valid_g = bool(g_txt) and len(g_txt) >= 6 and not p16.detect_repetition_loop(g_txt)
        valid_x = bool(x_txt) and len(x_txt) >= 6 and not p16.detect_repetition_loop(x_txt)

        if not (valid_q and valid_g) and not (valid_x and (valid_q or valid_g)):
            rejected_real += 1
            continue

        cer_qg = p16.normalized_cer(q_txt, g_txt) if (valid_q and valid_g) else 1.0
        cer_qx = p16.normalized_cer(q_txt, x_txt) if (valid_q and valid_x) else 1.0
        cer_gx = p16.normalized_cer(g_txt, x_txt) if (valid_g and valid_x) else 1.0
        hint = str(item.get("off_ingredients_hint") or "")

        gold: Optional[str] = None
        tier: Optional[str] = None
        if valid_q and valid_g and cer_qg <= 0.08:
            if hint:
                gold = g_txt if _lexical_overlap(g_txt, hint) >= _lexical_overlap(q_txt, hint) else q_txt
            else:
                gold = g_txt if len(g_txt) >= len(q_txt) else q_txt
            shared_aeoa = set(p16.extract_danish_aeoa_words(q_txt)) & set(p16.extract_danish_aeoa_words(g_txt))
            x_aeoa = set(p16.extract_danish_aeoa_words(x_txt)) if valid_x else set()
            missed_aeoa = bool(shared_aeoa - x_aeoa)
            cer_gold_x = p16.normalized_cer(gold, x_txt) if valid_x else 1.0
            if cer_qg <= 0.06 and (cer_gold_x >= 0.03 or missed_aeoa):
                tier = "hard_disagreement"
            else:
                tier = "consensus_clean"
        elif valid_x and valid_g and cer_gx <= 0.05:
            gold = g_txt
            tier = "consensus_clean"
        elif valid_x and valid_q and cer_qx <= 0.05:
            gold = q_txt
            tier = "consensus_clean"

        if not gold or not tier:
            rejected_real += 1
            continue

        if tier == "hard_disagreement":
            tier_a_count += 1
            for rep_i in range(2):
                real_curated.append(
                    {
                        "sample_id": sid if rep_i == 0 else f"{sid}__hard2",
                        "base_sample_id": sid,
                        "rel_path": item["rel_path"],
                        "source": src,
                        "tier": tier,
                        "sample_weight": 2,
                        "text": gold,
                    }
                )
        else:
            tier_b_count += 1
            real_curated.append(
                {
                    "sample_id": sid,
                    "base_sample_id": sid,
                    "rel_path": item["rel_path"],
                    "source": src,
                    "tier": tier,
                    "sample_weight": 1,
                    "text": gold,
                }
            )

    danish_total = len(real_curated) + len(synth_curated)
    rng = random.Random(int(seed))
    rng.shuffle(replay_pool)
    if danish_total > 0 and replay_pool:
        desired_replay = int(round(danish_total * target_replay_ratio / max(1e-6, 1.0 - target_replay_ratio)))
        selected_replay = replay_pool[: max(1, min(len(replay_pool), desired_replay))]
    else:
        selected_replay = replay_pool

    final_train = [*real_curated, *synth_curated, *selected_replay]
    rng.shuffle(final_train)
    stats = {
        "eval_locked": len(locked_eval),
        "eval_dropped": len(dropped_eval),
        "real_tier_a_unique": tier_a_count,
        "real_tier_b_unique": tier_b_count,
        "real_emitted_rows": len(real_curated),
        "real_rejected": rejected_real,
        "synthetic_exact_rows": len(synth_curated),
        "general_replay_available": len(replay_pool),
        "general_replay_selected": len(selected_replay),
        "final_train_rows": len(final_train),
        "replay_fraction": round(len(selected_replay) / float(max(1, len(final_train))), 4),
    }
    return locked_eval, final_train, stats


def stage_curate_mix(args: argparse.Namespace) -> None:
    sync_root = p16.assert_p16_isolated_sync_root(args.sync_root)
    train_rows, eval_rows = _load_manifest_and_eval(sync_root)
    x_rows, _ = ds.load_resumable_jsonl(os.path.join(sync_root, "g4_p16_xiaomi_base.jsonl"), id_field="sample_id")
    q_rows, _ = ds.load_resumable_jsonl(os.path.join(sync_root, "g4_p16_teacher_qwen.jsonl"), id_field="sample_id")
    g_rows, _ = ds.load_resumable_jsonl(os.path.join(sync_root, "g4_p16_teacher_gemma.jsonl"), id_field="sample_id")

    locked_eval, final_train, stats = curate_p16_dataset(
        train_manifest_rows=train_rows,
        eval_gt_rows=eval_rows,
        xiaomi_by_id={r["sample_id"]: r for r in x_rows},
        qwen_by_id={r["sample_id"]: r for r in q_rows},
        gemma_by_id={r["sample_id"]: r for r in g_rows},
        seed=int(args.seed),
        target_replay_ratio=float(args.replay_ratio),
    )
    if not final_train:
        raise RuntimeError(f"Curation produced 0 training examples! stats={stats}")

    locked_eval_path = os.path.join(sync_root, "eval_p16_gt_locked.json")
    curated_path = os.path.join(sync_root, "g4_p16_train_curated.jsonl")
    stats_path = os.path.join(sync_root, "g4_p16_curation_stats.json")
    ds.atomic_write_json(locked_eval_path, {"version": 1, "created_at": ds.utc_now_iso(), "records": locked_eval}, write_sha256=True)
    payload = ("\n".join(json.dumps(r, ensure_ascii=False) for r in final_train) + "\n").encode("utf-8")
    ds.atomic_write_bytes(curated_path, payload, write_sha256=True)
    ds.atomic_write_json(stats_path, stats, write_sha256=False)
    ds.write_done_flag(sync_root, "g4", "g4_p16_curate_done.json", stats, limit=int(args.limit))
    print(f"[P16 CURATE DONE] {json.dumps(stats, ensure_ascii=False)}")


def parse_args(argv: Optional[List[str]] = None) -> argparse.Namespace:
    ap = argparse.ArgumentParser(description="DKApp P16 G4 Teacher Labeling & Consensus Curation")
    ap.add_argument("--stage", required=True, choices=("baseline_xiaomi", "teacher_qwen", "teacher_gemma", "curate_mix"))
    ap.add_argument("--sync-root", default=p16.DEFAULT_P16_SYNC_ROOT)
    ap.add_argument("--img-root", default="/content/p16_imgs")
    ap.add_argument("--xiaomi-model", default=p16.XIAOMI_OCR_MODEL_ID)
    ap.add_argument("--qwen-model", default="Qwen/Qwen3.8-27B")
    ap.add_argument("--gemma-model", default="google/gemma-4-31B-it")
    ap.add_argument("--vllm-port", type=int, default=8000)
    ap.add_argument("--workers", type=int, default=16)
    ap.add_argument("--replay-ratio", type=float, default=0.20)
    ap.add_argument("--seed", type=int, default=20261213)
    ap.add_argument("--limit", type=int, default=0)
    ap.add_argument("--evict-cache", action="store_true")
    return ap.parse_args(argv)


def main(argv: Optional[List[str]] = None) -> int:
    args = parse_args(argv)
    if args.stage == "baseline_xiaomi":
        stage_baseline_xiaomi(args)
    elif args.stage == "teacher_qwen":
        _run_teacher_stage(
            args,
            teacher_tag="TEACHER QWEN",
            model_id=args.qwen_model,
            out_filename="g4_p16_teacher_qwen.jsonl",
            flag_filename="g4_p16_teacher_qwen_done.json",
        )
    elif args.stage == "teacher_gemma":
        _run_teacher_stage(
            args,
            teacher_tag="TEACHER GEMMA",
            model_id=args.gemma_model,
            out_filename="g4_p16_teacher_gemma.jsonl",
            flag_filename="g4_p16_teacher_gemma_done.json",
        )
    elif args.stage == "curate_mix":
        stage_curate_mix(args)
    return 0


if __name__ == "__main__":
    sys.exit(main())
