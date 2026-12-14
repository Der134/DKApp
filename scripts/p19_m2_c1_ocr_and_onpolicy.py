#!/usr/bin/env python3
"""
DKApp P19 Milestone 2 — Stage C1:
  - Persistent `llama-server --mmproj` Mode 4 OCR + Task B OTSL cleaning + Dual-Sidecar Snapper
  - `maxChunkChars=260` chunking + Bad-Image/GT Audit + Cross-Eval Decontamination
  - Pure FLEURS P11 ASR extraction + Active P8 Q8_0 On-Policy `p19_rule_pass` difficulty bucketing
"""

from __future__ import annotations

import argparse
import base64
import concurrent.futures
import io
import json
import os
import re
import sqlite3
import subprocess
import sys
import time
import urllib.error
import urllib.request
from collections import Counter
from pathlib import Path
from typing import Any, Dict, List, Mapping, Optional, Sequence, Set, Tuple

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import p16_ocr_common as p16  # noqa: E402
import p17_mt_eval_fixes as mtf  # noqa: E402
import p18_common as p18c  # noqa: E402
import p19_common as p19c  # noqa: E402
import p19_m2_common as m2  # noqa: E402


def _alnum_count(text: str) -> int:
    return sum(1 for ch in str(text or "") if ch.isalnum())


def _is_truncated_speech(text: str) -> bool:
    s = str(text or "").strip()
    if not s:
        return True
    low = re.sub(r"[.,;:!?]+$", "", s.lower()).strip()
    for tail in (" og", " men", " eller", " fordi", " at", " som", " i", " på", " til", " med", " for", " af"):
        if low.endswith(tail):
            return True
    return False


def _calibrate_fleurs_max_idx(p15_eval_p11: Sequence[Mapping[str, Any]]) -> int:
    fleurs_idxs: List[int] = []
    for r in p15_eval_p11:
        m = re.match(r"speech_(\d+)_", str(r.get("sample_id") or ""))
        if not m:
            continue
        if "fleurs" in str(r.get("source") or "").lower():
            fleurs_idxs.append(int(m.group(1)))
    if not fleurs_idxs:
        raise RuntimeError("Could not calibrate FLEURS index bound from p15_eval_p11_coral.jsonl")
    return max(fleurs_idxs)


def _encode_pil_jpeg_b64(img: Any, quality: int = 92) -> str:
    buf = io.BytesIO()
    img.convert("RGB").save(buf, format="JPEG", quality=quality)
    return base64.b64encode(buf.getvalue()).decode("ascii")


def _call_llama_server_ocr(
    *,
    base_url: str,
    img_b64: str,
    prompt_text: str,
    max_tokens: int = 512,
    timeout_sec: int = 120,
) -> str:
    payload = json.dumps(
        {
            "model": "xiaomi-ocr",
            "temperature": 0.0,
            "max_tokens": max_tokens,
            "messages": [
                {
                    "role": "user",
                    "content": [
                        {"type": "image_url", "image_url": {"url": f"data:image/jpeg;base64,{img_b64}"}},
                        {"type": "text", "text": prompt_text},
                    ],
                }
            ],
        }
    ).encode("utf-8")
    req = urllib.request.Request(
        f"{base_url.rstrip('/')}/v1/chat/completions",
        data=payload,
        headers={"Content-Type": "application/json"},
    )
    with urllib.request.urlopen(req, timeout=timeout_sec) as resp:
        data = json.loads(resp.read().decode("utf-8"))
    return str(data["choices"][0]["message"]["content"] or "")


def _wait_llama_server_ready(base_url: str, proc: subprocess.Popen[Any], timeout_sec: int = 180) -> None:
    deadline = time.time() + timeout_sec
    while time.time() < deadline:
        if proc.poll() is not None:
            raise RuntimeError(f"llama-server exited prematurely with code {proc.returncode}")
        try:
            with urllib.request.urlopen(f"{base_url.rstrip('/')}/health", timeout=3) as r:
                if r.status == 200:
                    return
        except Exception:
            pass
        time.sleep(2.0)
    raise TimeoutError(f"llama-server did not become healthy within {timeout_sec}s")


def _run_mode4_ocr_persistent_server(
    *,
    items: Sequence[Mapping[str, Any]],
    img_root: Path,
    cache_path: Path,
    llama_server_bin: Path,
    ocr_gguf: Path,
    mmproj_gguf: Path,
    lexicon_db: Path,
    aux_db: Path,
    core_db: Path,
    off_db: Path,
    workers: int = 4,
    port: int = 8089,
) -> Dict[str, Dict[str, Any]]:
    existing_rows = m2.load_jsonl_safe(cache_path)
    by_id: Dict[str, Dict[str, Any]] = {str(r["sample_id"]): r for r in existing_rows if r.get("sample_id")}
    pending = [it for it in items if str(it["sample_id"]) not in by_id]
    print(f"[C1 OCR] total={len(items)}, cached={len(by_id)}, pending={len(pending)}", flush=True)
    if not pending:
        return by_id

    for p in (llama_server_bin, ocr_gguf, mmproj_gguf):
        if not p.is_file():
            raise FileNotFoundError(f"Missing llama-server OCR dependency: {p}")

    snapper = p16.DanishOcrLexiconSnapperPy(
        str(lexicon_db),
        aux_db_path=str(aux_db),
        enable_v2=True,
        proper_noun_core_db=str(core_db),
        proper_noun_off_db=str(off_db),
    )

    log_path = cache_path.parent / "llama_server_ocr.log"
    cache_path.parent.mkdir(parents=True, exist_ok=True)
    base_url = f"http://127.0.0.1:{port}"
    cmd = [
        str(llama_server_bin),
        "-m", str(ocr_gguf),
        "--mmproj", str(mmproj_gguf),
        "-ngl", "99",
        "-c", "16384",
        "-np", str(workers),
        "--host", "127.0.0.1",
        "--port", str(port),
    ]
    log_f = open(log_path, "w", encoding="utf-8")
    proc = subprocess.Popen(cmd, stdout=log_f, stderr=subprocess.STDOUT)
    try:
        _wait_llama_server_ready(base_url, proc, timeout_sec=180)
        print("[C1 OCR] llama-server healthy; running 5-image smoke test...", flush=True)
        user_prompt = p16.XIAOMI_OCR_USER_PROMPT

        def _ocr_one(it: Mapping[str, Any]) -> Dict[str, Any]:
            sid = str(it["sample_id"])
            img_path = img_root / str(it["rel_path"])
            if not img_path.is_file():
                return {"sample_id": sid, "error": f"missing_image:{img_path}", "merged_text": ""}
            scaled = p16.resize_for_xiaomi_ocr(str(img_path), max_long_edge=p16.DEFAULT_FULL_MAX_EDGE, align=p16.PATCH_ALIGN)
            raw_full = _call_llama_server_ocr(
                base_url=base_url,
                img_b64=_encode_pil_jpeg_b64(scaled),
                prompt_text=user_prompt,
                max_tokens=p16.DEFAULT_FULL_MAX_TOKENS,
            )
            full_clean = p16.clean_vlm_ocr_text(raw_full)
            merged_text = full_clean
            roi_ran = False
            if p16.should_run_roi_pass(full_clean):
                roi_ran = True
                w, h = scaled.size
                crop = scaled.crop((int(w * 0.1), int(h * 0.1), int(w * 0.9), int(h * 0.9)))
                roi_scaled = p16.resize_for_xiaomi_ocr(crop, max_long_edge=p16.DEFAULT_ROI_MAX_EDGE, align=p16.PATCH_ALIGN)
                raw_roi = _call_llama_server_ocr(
                    base_url=base_url,
                    img_b64=_encode_pil_jpeg_b64(roi_scaled),
                    prompt_text=user_prompt,
                    max_tokens=p16.DEFAULT_ROI_MAX_TOKENS,
                )
                roi_clean = p16.clean_vlm_ocr_text(raw_roi)
                merged_text = p16.merge_full_and_roi_texts(full_clean, [("center_roi", roi_clean)])

            return {
                "sample_id": sid,
                "source": it.get("source"),
                "rel_path": it.get("rel_path"),
                "phash": it.get("phash", ""),
                "gt_text": it.get("gt_text", ""),
                "raw_full": raw_full,
                "merged_text": merged_text,
                "roi_ran": roi_ran,
                "error": "",
            }

        def _finalize_with_snapper(res: Dict[str, Any]) -> Dict[str, Any]:
            if res["error"]:
                res["mode4_text"] = ""
                res["snap_count"] = 0
                res["has_loop"] = False
                return res
            snapped_text, snap_changes = snapper.snap_document(res["merged_text"])
            res["mode4_text"] = snapped_text
            res["snap_count"] = len(snap_changes)
            res["has_loop"] = p16.detect_repetition_loop(snapped_text)
            return res

        smoke_items = pending[: min(5, len(pending))]
        smoke_ok = 0
        with open(cache_path, "a", encoding="utf-8") as af:
            for sit in smoke_items:
                res = _finalize_with_snapper(_ocr_one(sit))
                if not res["error"] and res["mode4_text"].strip():
                    smoke_ok += 1
                by_id[res["sample_id"]] = res
                af.write(json.dumps(res, ensure_ascii=False) + "\n")
            af.flush()
        if smoke_ok == 0 and smoke_items:
            raise RuntimeError("5-image llama-server OCR smoke test returned 0 non-empty results! Check llama_server_ocr.log")
        print(f"[C1 OCR] 5-image smoke test PASSED ({smoke_ok}/{len(smoke_items)} non-empty)", flush=True)

        rest = pending[len(smoke_items) :]
        if rest:
            with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as ex, open(cache_path, "a", encoding="utf-8") as af:
                done_cnt = 0
                for raw_res in ex.map(_ocr_one, rest):
                    res = _finalize_with_snapper(raw_res)
                    by_id[res["sample_id"]] = res
                    af.write(json.dumps(res, ensure_ascii=False) + "\n")
                    done_cnt += 1
                    if done_cnt % 100 == 0 or done_cnt == len(rest):
                        af.flush()
                        print(f"[C1 OCR] progress={done_cnt}/{len(rest)} total_cached={len(by_id)}", flush=True)
    finally:
        snapper.close()
        if proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout=15)
            except subprocess.TimeoutExpired:
                proc.kill()
        log_f.close()

    m2.write_sha256_sidecar(cache_path)
    return by_id


def _run_p8_onpolicy_jni(
    *,
    records: Sequence[Dict[str, Any]],
    jni_bin: Path,
    p8_q8_gguf: Path,
    work_dir: Path,
    tag: str,
) -> List[str]:
    if not records:
        return []
    in_jsonl = work_dir / f"c1_jni_in_{tag}.jsonl"
    out_jsonl = work_dir / f"c1_jni_out_{tag}.jsonl"

    # Resume safely from any already-completed rows (skips truncated last line if interrupted)
    cached_hyps: Dict[int, str] = {}
    for row in m2.load_jsonl_safe(out_jsonl):
        try:
            i = int(row.get("id", -1))
        except Exception:
            continue
        pred = str(row.get("pred") or row.get("output") or row.get("text") or "").strip()
        if 0 <= i < len(records) and pred:
            cached_hyps[i] = pred

    pending_idxs = [i for i in range(len(records)) if i not in cached_hyps]
    print(f"[C1 ONPOLICY] {tag}: total={len(records)}, cached={len(cached_hyps)}, pending={len(pending_idxs)}", flush=True)

    if pending_idxs:
        pend_in = work_dir / f"c1_jni_in_{tag}_pending.jsonl"
        pend_out = work_dir / f"c1_jni_out_{tag}_pending.jsonl"
        if pend_out.exists():
            pend_out.unlink()
        with open(pend_in, "w", encoding="utf-8") as wf:
            for idx in pending_idxs:
                wf.write(json.dumps({"id": str(idx), "prompt": records[idx]["prompt"]}, ensure_ascii=False) + "\n")
        cmd = [
            str(jni_bin),
            "--model", str(p8_q8_gguf),
            "--in-jsonl", str(pend_in),
            "--out-jsonl", str(pend_out),
            "--ngl", "99",
            "--n-ctx", "2048",
            "--max-new-tokens", "384",
            "--threads", "8",
        ]
        subprocess.run(cmd, check=True)
        for row in m2.load_jsonl_safe(pend_out):
            try:
                i = int(row.get("id", -1))
            except Exception:
                continue
            pred = str(row.get("pred") or row.get("output") or row.get("text") or "").strip()
            if 0 <= i < len(records):
                cached_hyps[i] = pred
        with open(in_jsonl, "w", encoding="utf-8") as wf:
            for idx, rec in enumerate(records):
                wf.write(json.dumps({"id": str(idx), "prompt": rec["prompt"]}, ensure_ascii=False) + "\n")
        with open(out_jsonl, "w", encoding="utf-8") as wf:
            for idx in range(len(records)):
                wf.write(json.dumps({"id": str(idx), "pred": cached_hyps.get(idx, "")}, ensure_ascii=False) + "\n")

    return [cached_hyps.get(i, "") for i in range(len(records))]


def run_stage_c1(args: argparse.Namespace) -> Dict[str, Any]:
    repo_root = Path(args.repo_root).resolve()
    p19_dir = Path(args.p19_dir)
    p16_dir = Path(args.p16_dir)
    p18_dir = Path(args.p18_dir)
    p82_dir = Path(args.p82_dir)
    p15_dir = Path(args.p15_dir)
    work_dir = Path(args.work_dir)
    sidecar_dir = p19_dir / "sidecar_dbs"
    lexicon_db = work_dir / "dkapp_p6_lexicon" / "dk_lexicon_full_p14.db"
    ocr_aux_db = work_dir / "dkapp_p6_lexicon" / "dk_ocr_aux.db"
    core_db = sidecar_dir / "dk_proper_nouns_core.db"
    off_db = sidecar_dir / "dk_proper_nouns_off_aux.db"

    m2.verify_p19_m2_pinned_assets(
        repo_root=repo_root,
        sidecar_dir=sidecar_dir,
        lexicon_db=lexicon_db,
        ocr_aux_db=ocr_aux_db,
    )

    stage_dir = p19_dir / "stage_c1"
    stage_dir.mkdir(parents=True, exist_ok=True)
    img_root = work_dir / "p16_imgs"
    p16.extract_tar_once(str(p16_dir / "p16_train_real.tar"), str(img_root))

    decontam = m2.load_all_eval_decontam_index(
        repo_root=repo_root,
        p18_dir=p18_dir,
        p16_dir=p16_dir,
        p82_dir=p82_dir,
        p15_dir=p15_dir,
    )

    # 1. Load unique real Danish images from P16
    manifest_map = {
        str(r["sample_id"]): r
        for r in m2.load_jsonl_safe(p16_dir / "p16_train_manifest.jsonl")
        if r.get("sample_id")
    }
    curated_rows = m2.load_jsonl_safe(p16_dir / "g4_p16_train_curated.jsonl")
    uniq_real_imgs: Dict[str, Dict[str, Any]] = {}
    for r in curated_rows:
        src_ds = str(r.get("source") or "")
        if src_ds not in ("openfoodfacts_da", "wikimedia_da"):
            continue
        bid = str(r.get("base_sample_id") or r.get("sample_id") or "").split("__")[0]
        if not bid or bid in uniq_real_imgs:
            continue
        man = manifest_map.get(bid, {})
        uniq_real_imgs[bid] = {
            "sample_id": bid,
            "source": src_ds,
            "rel_path": r.get("rel_path") or man.get("rel_path") or "",
            "phash": str(man.get("phash") or ""),
            "gt_text": str(r.get("text") or ""),
        }

    img_decontam_drops: Counter[str] = Counter()
    clean_imgs: List[Dict[str, Any]] = []
    for bid, item in sorted(uniq_real_imgs.items()):
        leak = decontam.has_image_leak(item["phash"], bid)
        if leak:
            img_decontam_drops[leak.split(":")[0]] += 1
            continue
        clean_imgs.append(item)

    # 2. Run persistent llama-server Mode 4 OCR
    ocr_cache = _run_mode4_ocr_persistent_server(
        items=clean_imgs,
        img_root=img_root,
        cache_path=stage_dir / "c1_mode4_ocr_cache.jsonl",
        llama_server_bin=repo_root / "third_party" / "llama.cpp" / "build" / "bin" / "llama-server",
        ocr_gguf=p16_dir / "exports" / "Xiaomi-OCR-0-DKApp-P16.Q5_K_M.gguf",
        mmproj_gguf=p16_dir / "exports" / "Xiaomi-OCR-0-DKApp-P16.mmproj-bf16.gguf",
        lexicon_db=lexicon_db,
        aux_db=ocr_aux_db,
        core_db=core_db,
        off_db=off_db,
        workers=args.ocr_workers,
    )

    # 3. Chunk (maxChunkChars=260), bad-image audit, and chunk decontamination
    ocr_drop_reasons: Counter[str] = Counter()
    ocr_candidates: List[Dict[str, Any]] = []
    seen_chunk_keys: Set[str] = set()

    for it in clean_imgs:
        bid = it["sample_id"]
        rec = ocr_cache.get(bid) or {}
        if rec.get("error"):
            ocr_drop_reasons["ocr_error"] += 1
            continue
        mode4 = str(rec.get("mode4_text") or "").strip()
        gt = str(it.get("gt_text") or "").strip()
        if not mode4 or _alnum_count(mode4) < 10:
            ocr_drop_reasons["too_short_or_empty"] += 1
            continue
        if rec.get("has_loop") or p16.detect_repetition_loop(mode4):
            ocr_drop_reasons["repetition_loop"] += 1
            continue
        ocr_cer = p16.normalized_cer(mode4, gt) if gt else 0.0
        if ocr_cer > 0.45:
            ocr_drop_reasons["bad_image_cer>0.45"] += 1
            continue

        chunks = m2.split_into_translation_chunks(mode4, max_chunk_chars=260)
        # Prefer multiline chunks (>=2 lines, >=25 chars); keep up to 1 for OFF, 2 for Wikimedia
        max_chunks = 2 if it["source"] == "wikimedia_da" else 1
        ranked = sorted(
            chunks,
            key=lambda c: (0 if ("\n" in c and len(c) >= 25) else 1, -min(len(c), 200)),
        )
        added = 0
        for c_idx, ch in enumerate(ranked):
            if added >= max_chunks:
                break
            if _alnum_count(ch) < 12 or len(ch) < 16:
                continue
            nk = m2.norm_key(ch)
            if nk in seen_chunk_keys:
                continue
            leak = decontam.has_text_leak(ch)
            if leak:
                ocr_drop_reasons[f"eval_leak_{leak.split(':')[0]}"] += 1
                continue
            seen_chunk_keys.add(nk)
            ocr_candidates.append(
                {
                    "sample_id": f"{bid}__c{c_idx}",
                    "base_sample_id": bid,
                    "source": it["source"],
                    "phash": it["phash"],
                    "noisy_src": ch,
                    "gt_full": gt,
                    "ocr_cer": round(ocr_cer, 4),
                    "is_multiline": "\n" in ch,
                }
            )
            added += 1

    # 4. Extract pure FLEURS P11 ASR candidates
    p15_eval_p11 = m2.load_jsonl_safe(p15_dir / "a100_p15_eval_p11_coral.jsonl")
    max_fleurs_idx = _calibrate_fleurs_max_idx(p15_eval_p11)
    noisy_rows = m2.load_jsonl_safe(p15_dir / "a100_p15_noisy_sources.jsonl")
    asr_drop_reasons: Counter[str] = Counter()
    asr_candidates: List[Dict[str, Any]] = []
    seen_asr_keys: Set[str] = set()

    for r in noisy_rows:
        if r.get("kind") != "p11_asr_real":
            continue
        sid = str(r.get("sample_id") or "")
        m = re.match(r"speech_(\d+)_", sid)
        if not m or int(m.group(1)) > max_fleurs_idx:
            asr_drop_reasons["non_fleurs_index"] += 1
            continue
        c_src = str(r.get("clean_src") or "").strip()
        n_src = str(r.get("noisy_src") or "").strip()
        if not c_src or not n_src or _is_truncated_speech(c_src) or _is_truncated_speech(n_src):
            asr_drop_reasons["truncated_or_empty"] += 1
            continue
        if len(c_src) < 16 or m2.norm_key(c_src) == m2.norm_key(n_src):
            asr_drop_reasons["no_asr_error_or_short"] += 1
            continue
        ratio = len(n_src) / float(max(1, len(c_src)))
        if not (0.80 <= ratio <= 1.20):
            asr_drop_reasons["length_ratio_bad"] += 1
            continue
        asr_cer = p16.normalized_cer(n_src, c_src)
        if asr_cer > 0.25:
            asr_drop_reasons["asr_cer>0.25"] += 1
            continue
        nk = m2.norm_key(n_src)
        if nk in seen_asr_keys:
            asr_drop_reasons["dup_asr"] += 1
            continue
        if decontam.has_text_leak(n_src) or decontam.has_text_leak(c_src):
            asr_drop_reasons["eval_leak"] += 1
            continue
        seen_asr_keys.add(nk)
        asr_candidates.append(
            {
                "sample_id": sid,
                "source": "p11_fleurs_asr",
                "noisy_src": n_src,
                "clean_src": c_src,
                "asr_cer": round(asr_cer, 4),
                "is_multiline": False,
            }
        )

    # 5. Build runtime-aligned DA->ZH prompts and run Active P8 Q8_0 On-Policy evaluation
    with p19c.open_sqlite_exonym_lookup(core_db) as exo_lookup:
        for rec in ocr_candidates:
            eff = p19c.select_glossary_and_exonyms(rec["noisy_src"], [], "中文", exonym_lookup_fn=exo_lookup)
            rec["glossary"] = [list(x) for x in eff]
            rec["prompt"] = mtf.build_hymt3_prompt(rec["noisy_src"], "中文", rec["glossary"])
        for rec in asr_candidates:
            eff = p19c.select_glossary_and_exonyms(rec["noisy_src"], [], "中文", exonym_lookup_fn=exo_lookup)
            rec["glossary"] = [list(x) for x in eff]
            rec["prompt"] = mtf.build_hymt3_prompt(rec["noisy_src"], "中文", rec["glossary"])

    jni_bin = Path(args.jni_bin)
    p8_q8 = Path(args.p8_q8_gguf)
    ocr_hyps = _run_p8_onpolicy_jni(records=ocr_candidates, jni_bin=jni_bin, p8_q8_gguf=p8_q8, work_dir=work_dir, tag="ocr")
    asr_hyps = _run_p8_onpolicy_jni(records=asr_candidates, jni_bin=jni_bin, p8_q8_gguf=p8_q8, work_dir=work_dir, tag="asr")

    ocr_buckets: Counter[str] = Counter()
    for rec, hyp in zip(ocr_candidates, ocr_hyps):
        detail = p18c.evaluate_p19_rule_detail(m2.val_rules_basic, rec["noisy_src"], hyp, "中文")
        rec["p8_hyp"] = hyp
        rec["p19_rule_detail"] = detail
        if rec["ocr_cer"] > 0.35:
            rec["onpolicy_bucket"] = "noisy_cer_0.35_0.45_unweighted"
            rec["sample_weight"] = 1.0
        elif not detail["ok"]:
            rec["onpolicy_bucket"] = "medium_hard_rule_fail"
            rec["sample_weight"] = 1.75
        else:
            rec["onpolicy_bucket"] = "normal_pass"
            rec["sample_weight"] = 1.0
        ocr_buckets[rec["onpolicy_bucket"]] += 1

    asr_buckets: Counter[str] = Counter()
    for rec, hyp in zip(asr_candidates, asr_hyps):
        detail = p18c.evaluate_p19_rule_detail(m2.val_rules_basic, rec["noisy_src"], hyp, "中文")
        rec["p8_hyp"] = hyp
        rec["p19_rule_detail"] = detail
        if rec["asr_cer"] > 0.22:
            rec["onpolicy_bucket"] = "noisy_cer_0.22_0.25_unweighted"
            rec["sample_weight"] = 1.0
        elif not detail["ok"]:
            rec["onpolicy_bucket"] = "medium_hard_rule_fail"
            rec["sample_weight"] = 1.75
        else:
            rec["onpolicy_bucket"] = "normal_pass"
            rec["sample_weight"] = 1.0
        asr_buckets[rec["onpolicy_bucket"]] += 1

    ocr_out = stage_dir / "c1_ocr_onpolicy_candidates.jsonl"
    asr_out = stage_dir / "c1_asr_onpolicy_candidates.jsonl"
    ocr_sha = m2.atomic_write_jsonl(ocr_out, ocr_candidates, write_sha256=True)
    asr_sha = m2.atomic_write_jsonl(asr_out, asr_candidates, write_sha256=True)

    audit = {
        "unique_p16_real_images": len(uniq_real_imgs),
        "img_decontam_drops": dict(img_decontam_drops),
        "ocr_chunk_drop_reasons": dict(ocr_drop_reasons),
        "ocr_candidates_valid": len(ocr_candidates),
        "ocr_multiline_candidates": sum(1 for r in ocr_candidates if r["is_multiline"]),
        "ocr_onpolicy_buckets": dict(ocr_buckets),
        "ocr_candidates_sha256": ocr_sha,
        "fleurs_max_idx": max_fleurs_idx,
        "asr_drop_reasons": dict(asr_drop_reasons),
        "asr_candidates_valid": len(asr_candidates),
        "asr_onpolicy_buckets": dict(asr_buckets),
        "asr_candidates_sha256": asr_sha,
    }
    m2.atomic_write_json(stage_dir / "c1_audit_report.json", audit, write_sha256=True)
    print("[C1 DONE]", json.dumps(audit, ensure_ascii=False, indent=2), flush=True)
    return audit


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description="P19 M2 Stage C1: Mode 4 OCR + On-Policy P8 Q8_0 Bucketing")
    ap.add_argument("--repo-root", default="/content/DKApp")
    ap.add_argument("--p19-dir", default="/content/drive/MyDrive/dkapp_p19_surgical")
    ap.add_argument("--p16-dir", default="/content/drive/MyDrive/dkapp_p16_ocr_real")
    ap.add_argument("--p18-dir", default="/content/drive/MyDrive/dkapp_p18_surgical")
    ap.add_argument("--p82-dir", default="/content/drive/MyDrive/dkapp_p8_2_surgical")
    ap.add_argument("--p15-dir", default="/content/drive/MyDrive/dkapp_p14_p15_sync")
    ap.add_argument("--work-dir", default="/content/p19_work")
    ap.add_argument("--jni-bin", default="/content/dkapp_p18_work/p18_jni_batch_eval_build/p18_jni_batch_eval")
    ap.add_argument("--p8-q8-gguf", default="/content/drive/MyDrive/dkapp_p8_hymt3_denmark/Hy-MT3-1.8B-DKApp-Q8_0.gguf")
    ap.add_argument("--ocr-workers", type=int, default=4)
    args = ap.parse_args(argv)
    run_stage_c1(args)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
