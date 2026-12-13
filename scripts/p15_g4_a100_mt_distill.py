#!/usr/bin/env python3
"""
DKApp P15 (Track A) - Homologous 30B Teacher (`Hy-MT3-30B-A3B`) + Heterogeneous Teachers +
Apache 2.0 `MetricX-24` MBR Noise-Adaptive Distillation Pipeline for `Hy-MT3-1.8B`.

Stages (all resumable, Drive FUSE single-writer isolated, preemption-safe):
  1. prepare_corpora      : Pull public CoRal/FLEURS/OPUS clean parallel & Danish speech clips
                            (optional `roest-whisper-1.5b-v2` + CTC `roest-wav2vec2-315m-v3` dual
                            check on unlabeled audio) + procedurally synthesize >= 2,000 unique P12
                            OCR/diacritic/layout noise pairs from `dk_lexicon_full_p14.db` with
                            zero-leak blind eval splits.
  2. a100_harvest_p11     : Run frozen P11 `pianissimo-da INT8` (`sherpa_onnx`) over Danish audio
                            manifest + merge procedural OCR pairs -> `a100_p15_noisy_sources.jsonl`.
  3. g4_teacher_hymt3_30b : Run homologous `tencent/Hy-MT3-30B-A3B` (BF16 MoE, same vocab &
                            `<｜hy_User｜>` prompt) over `clean_src` -> `g4_p15_cand_hymt30b.jsonl`.
  4. g4_teacher_zh        : Run heterogeneous `Qwen/Qwen3.8-27B` (`thinking="off"`, concurrent vLLM)
                            for `中文` candidate translations -> `g4_p15_cand_qwen_zh.jsonl`.
  5. a100_teacher_da_en   : Run `google/gemma-4-31B-it` / `26B-A4B-it` (concurrent vLLM, stripping
                            `<|channel>thought...<channel|>`) for `英语`/`丹麦语` ->
                            `a100_p15_cand_gemma_da_en.jsonl`.
  6. qe_mbr_filter        : Google Apache 2.0 `google/metricx-24-hybrid-xxl-v2p6-bfloat16` (exact
                            mT5 `<extra_id_10>` `[0, 25]` error scalar, ALWAYS fed `clean_src`,
                            argmin selection, reject ONLY if `min_err > 3.0`) + TransRubric &
                            Danish number/clock/`BØRN` rules -> `a100_p15_mbr_gold.jsonl`.
  7. a100_build_mix       : Combine clean parallel (60%, DA<->ZH/EN + ZH<->EN anti-forgetting) +
                            P11 real ASR (`noisy_src -> gold_translation`, 30%) + P12 procedural OCR
                            (`noisy_src -> gold_translation`, 10%, max repeat <= 3) across BOTH
                            ZH and EN/DA targets -> `a100_p15_train_mix.jsonl` + imatrix calib.
  8. a100_train_1p8b      : Fine-tune `tencent/Hy-MT3-1.8B` BF16 LoRA with 100-step Drive
                            checkpoints (`save_total_limit=2`) + auto-resume; merge, F16 GGUF,
                            `llama-imatrix`, and atomic per-tier `.part`+`.sha256` `Q8_0/Q4_K_M/IQ4_XS`.
  9. eval_ab_1p8b         : Blind A/B gate comparing baseline P8 vs P15 `Q8_0` & `Q4_K_M` on Clean,
                            P11 CoRal, and P12 Wild sets (MetricX-24, chrF++, Danish rules) ->
                            `PROMOTE=True/False`.
"""

from __future__ import annotations

import argparse
import concurrent.futures
import difflib
import hashlib
import io
import json
import os
import queue
import random
import re
import shutil
import socket
import sqlite3
import subprocess
import sys
import tempfile
import time
import urllib.request
import wave
from collections import Counter
from typing import Any, Callable, Dict, Iterable, List, Optional, Sequence, Set, Tuple

try:
    from scripts.p14_p15_drive_sync import (
        DEFAULT_SYNC_ROOT,
        ResumableDriveJsonlWriter,
        atomic_copy_file,
        atomic_write_bytes,
        atomic_write_json,
        find_latest_hf_checkpoint,
        load_resumable_jsonl,
        resolve_sync_path,
        strip_thinking_tags,
        verify_artifact_sha256,
        vllm_chat_completion,
        write_sha256_sidecar,
    )
except ImportError:
    from p14_p15_drive_sync import (
        DEFAULT_SYNC_ROOT,
        ResumableDriveJsonlWriter,
        atomic_copy_file,
        atomic_write_bytes,
        atomic_write_json,
        find_latest_hf_checkpoint,
        load_resumable_jsonl,
        resolve_sync_path,
        strip_thinking_tags,
        verify_artifact_sha256,
        vllm_chat_completion,
        write_sha256_sidecar,
    )

PROMPT_STATIC_PREFIX_ZH = "将以下文本翻译为中文，注意只需要输出翻译后的结果，不要额外解释：\n\n"
PROMPT_STATIC_PREFIX_EN = "将以下文本翻译为英语，注意只需要输出翻译后的结果，不要额外解释：\n\n"
PROMPT_STATIC_PREFIX_DA = "将以下文本翻译为丹麦语，注意只需要输出翻译后的结果，不要额外解释：\n\n"

HY_BOS_TOKEN = "<｜hy_begin▁of▁sentence｜>"
HY_BOS_ID = 120000
HY_PAD_ID = 120002
HY_USER_TOKEN = "<｜hy_User｜>"
HY_ASSISTANT_TOKEN = "<｜hy_Assistant｜>"
HY_EOS_TOKEN = "<｜hy_place▁holder▁no▁2｜>"
HY_EOS_ID = 120020

METRICX_MODEL_ID = "google/metricx-24-hybrid-xxl-v2p6-bfloat16"
METRICX_TOKENIZER_ID = "google/mt5-xl"
METRICX_SENTINEL_ID = 250089  # mT5 <extra_id_10> regression head logit index

DANISH_ONES = {
    0: "nul",
    1: "en",
    2: "to",
    3: "tre",
    4: "fire",
    5: "fem",
    6: "seks",
    7: "syv",
    8: "otte",
    9: "ni",
}
DANISH_TEENS = {
    10: "ti",
    11: "elleve",
    12: "tolv",
    13: "tretten",
    14: "fjorten",
    15: "femten",
    16: "seksten",
    17: "sytten",
    18: "atten",
    19: "nitten",
}
DANISH_TENS = {
    20: "tyve",
    30: "tredive",
    40: "fyrre",
    50: "halvtreds",
    60: "tres",
    70: "halvfjerds",
    80: "firs",
    90: "halvfems",
}
HALF_HOUR_WORDS = {
    "et": (12, "0:30", "12:30", "十二点半"),
    "to": (1, "1:30", "13:30", "一点半"),
    "tre": (2, "2:30", "14:30", "两点半"),
    "fire": (3, "3:30", "15:30", "三点半"),
    "fem": (4, "4:30", "16:30", "四点半"),
    "seks": (5, "5:30", "17:30", "五点半"),
    "syv": (6, "6:30", "18:30", "六点半"),
    "otte": (7, "7:30", "19:30", "七点半"),
    "ni": (8, "8:30", "20:30", "八点半"),
    "ti": (9, "9:30", "21:30", "九点半"),
    "elleve": (10, "10:30", "22:30", "十点半"),
    "tolv": (11, "11:30", "23:30", "十一点半"),
}


def danish_number_word(n: int) -> str:
    if n in DANISH_ONES:
        return DANISH_ONES[n]
    if n in DANISH_TEENS:
        return DANISH_TEENS[n]
    if n in DANISH_TENS:
        return DANISH_TENS[n]
    if 20 < n < 100:
        tens = (n // 10) * 10
        ones = n % 10
        return f"{DANISH_ONES[ones]}og{DANISH_TENS[tens]}"
    return str(n)


DANISH_WORD_TO_NUM: Dict[str, int] = {danish_number_word(n): n for n in range(1, 100)}
DANISH_WORD_TO_NUM["et"] = 1

ZH_DIGITS = {0: "零", 1: "一", 2: "二", 3: "三", 4: "四", 5: "五", 6: "六", 7: "七", 8: "八", 9: "九"}


def int_to_zh(n: int) -> str:
    if n < 10:
        return ZH_DIGITS[n]
    if n < 20:
        return "十" if n == 10 else f"十{ZH_DIGITS[n % 10]}"
    tens, ones = divmod(n, 10)
    return f"{ZH_DIGITS[tens]}十{ZH_DIGITS[ones] if ones else ''}"


def strip_thoughts(text: str) -> str:
    return strip_thinking_tags(text)


def target_lang_prefix(target_lang: str) -> str:
    if target_lang in ("中文", "zh", "ZH"):
        return PROMPT_STATIC_PREFIX_ZH
    if target_lang in ("英语", "en", "EN"):
        return PROMPT_STATIC_PREFIX_EN
    return PROMPT_STATIC_PREFIX_DA


def normalize_target_lang(label: str) -> str:
    s = (label or "").strip().lower()
    if s in ("zh", "中文", "chinese"):
        return "中文"
    if s in ("en", "英语", "english"):
        return "英语"
    if s in ("da", "丹麦语", "danish"):
        return "丹麦语"
    return label


def format_hymt_chat_sample(source_text: str, target_lang: str, target_text: str) -> Dict[str, Any]:
    prefix = target_lang_prefix(target_lang)
    return {
        "messages": [
            {"role": "user", "content": prefix + source_text.strip()},
            {"role": "assistant", "content": target_text.strip()},
        ]
    }


def make_sample_id(kind: str, idx: int, text: str) -> str:
    digest = hashlib.sha1(text.encode("utf-8")).hexdigest()[:10]
    return f"{kind}_{idx:06d}_{digest}"


# ---------------------------------------------------------------------------
# Hy-MT3 TransRubric & Extended Danish Deterministic Rule Checker
# ---------------------------------------------------------------------------
def validate_danish_rules(src_da: str, out_text: str, target_lang: str = "中文") -> bool:
    cand = (out_text or "").strip()
    if not cand:
        return False
    low_src = (src_da or "").lower()
    low_out = cand.lower()

    # Forbidden thinking/prompt leakage (Hy-MT3 TransRubric clean check)
    for bad_tok in ("<think>", "</think>", "<|channel>", "<channel|>", "<｜hy_", "注意只需要输出翻译后的结果"):
        if bad_tok.lower() in low_out:
            return False

    # Guard abnormal repetition / runaway length hallucination
    if len(cand) > max(140, len(src_da) * 4):
        return False

    # Critical trap: "jeres børn" = your children, NEVER "your sheep" (羊)
    if "jeres børn" in low_src and ("羊" in cand or "sheep" in low_out):
        return False

    # Danish spelled week numbers ("uge toogfyrre" -> 42 / 四十二)
    for m in re.finditer(r"\buge\s+([a-zæøå]+)\b", low_src):
        w = m.group(1)
        if w in DANISH_WORD_TO_NUM:
            num = DANISH_WORD_TO_NUM[w]
            if str(num) not in cand and int_to_zh(num) not in cand:
                return False

    # Danish half-hours ("halv fire" -> 3:30 / 03:30 / 15:30 / 三点半 / half past three)
    for m in re.finditer(r"\bhalv\s+(et|to|tre|fire|fem|seks|syv|otte|ni|ti|elleve|tolv)\b", low_src):
        word = m.group(1)
        hr12, fmt1, fmt2, zh_fmt = HALF_HOUR_WORDS[word]
        accepted = {fmt1, fmt2, f"0{fmt1}", zh_fmt, f"half past {hr12}"}
        if hr12 == 3:
            accepted.add("half past three")
        elif hr12 == 12:
            accepted.add("half past twelve")
        if not any(tok in low_out for tok in accepted):
            return False

    # Target-language script sanity check
    t_norm = normalize_target_lang(target_lang)
    if t_norm == "中文" and not re.search(r"[\u4e00-\u9fff0-9]", cand):
        return False
    if t_norm == "英语" and not re.search(r"[a-zA-Z]", cand):
        return False

    return True


def validate_trans_rubric_and_danish_rules(src_clean: str, cand: str, target_lang: str) -> bool:
    return validate_danish_rules(src_clean, cand, target_lang=target_lang)


# ---------------------------------------------------------------------------
# Procedural Diverse P12 OCR Synthesizer (>= 2,000 Unique Pairs from Real DB)
# ---------------------------------------------------------------------------
def _apply_ocr_noise(clean: str, rng: random.Random) -> str:
    """Applies realistic Danish camera-OCR diacritic, ligature, casing, and line-wrap perturbations."""
    out = clean
    mode = rng.randrange(5)

    # Ligature / glyph confusions seen in real wild images (Kommune->Krummune, hørfrø->horfro, etc.)
    glyph_subs = [
        ("Kommune", "Krummune"),
        ("kommune", "krummune"),
        ("MILJØ", "MILJO"),
        ("BØRN", rng.choice(["BØRN", "BORN"])),
        ("tørret", "terret"),
        ("Tørt", "Tort"),
        ("tørt", "tort"),
        ("før", "for"),
        ("hørfrø", rng.choice(["horfrø", "horfro"])),
        ("rugbrød", rng.choice(["rugbrod", "rugbr0d"])),
        ("m", "rn" if rng.random() < 0.3 else "m"),
        ("d", "cl" if rng.random() < 0.25 else "d"),
        ("v", "w" if rng.random() < 0.25 else "v"),
    ]
    for src_tok, dst_tok in glyph_subs:
        if src_tok in out and rng.random() < 0.65:
            out = out.replace(src_tok, dst_tok, 1)

    # Diacritic loss (common on low-contrast camera crops & ALL-CAPS headlines)
    if mode in (0, 2, 4):
        out = out.replace("æ", rng.choice(["a", "ae", "æ"]))
        out = out.replace("ø", rng.choice(["o", "oe", "ø"]))
        out = out.replace("å", rng.choice(["a", "aa", "å"]))
        out = out.replace("Æ", rng.choice(["AE", "A", "Æ"]))
        out = out.replace("Ø", rng.choice(["O", "OE", "Ø"]))
        out = out.replace("Å", rng.choice(["A", "AA", "Å"]))

    # Multi-line word break or spacing jitter
    if mode in (1, 3):
        words = out.split(" ")
        if len(words) >= 5:
            cut = rng.randint(1, len(words) - 2)
            if len(words[cut]) >= 8:
                mid = len(words[cut]) // 2
                words[cut] = words[cut][:mid] + "-\n" + words[cut][mid:]
            out = " ".join(words)

    if out == clean:
        # Guarantee noisy_src diverges from clean_src for diacritic/punctuation drills
        replaced = (
            out.replace("ø", "o")
            .replace("æ", "ae")
            .replace("å", "a")
            .replace("Ø", "O")
            .replace("Æ", "AE")
            .replace("Å", "A")
        )
        if replaced != clean:
            out = replaced
        elif " " in out:
            out = out.replace(" ", "  ", 1)
    return out


def synthesize_diverse_p12_ocr_pairs(
    db_path: str,
    total_pairs: int = 2400,
    eval_split: int = 150,
    seed: int = 42,
) -> Tuple[List[Dict[str, Any]], List[Dict[str, Any]]]:
    """
    Procedurally synthesizes >= 2,000 diverse P12 Danish OCR & trap noise pairs grounded in
    real lexicon entries from `dk_lexicon_full_p14.db`. Zero hardcoded 3-sentence oversampling!
    Returns `(train_ocr_items, blind_eval_p12_items)` with strict disjointness on `clean_src`.
    """
    con = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
    con.row_factory = sqlite3.Row
    rows = [
        dict(r)
        for r in con.execute(
            """
            SELECT id, lemma, pos, gender, zh_summary, en_summary, freq_rank
            FROM entries
            WHERE lang='da'
            ORDER BY CASE WHEN lemma LIKE '%æ%' OR lemma LIKE '%ø%' OR lemma LIKE '%å%' THEN 0 ELSE 1 END,
                     COALESCE(freq_rank, 999999) ASC,
                     id ASC
            LIMIT 4000
            """
        ).fetchall()
    ]
    con.close()
    if not rows:
        raise RuntimeError(f"No Danish entries in {db_path} for OCR synthesis")

    nouns = [r["lemma"] for r in rows if (r["pos"] or "") == "noun" and 2 <= len(r["lemma"]) <= 24]
    adjs = [r["lemma"] for r in rows if (r["pos"] or "") == "adj" and 2 <= len(r["lemma"]) <= 18]
    all_lemmas = [r["lemma"] for r in rows if 2 <= len(r["lemma"]) <= 26]
    if not nouns:
        nouns = all_lemmas
    if not adjs:
        adjs = ["frisk", "lækker", "varm", "økologisk", "grøn", "billig"]

    rng = random.Random(seed)
    cities = [
        "Aarhus", "København", "Odense", "Aalborg", "Roskilde", "Esbjerg",
        "Vejle", "Kolding", "Randers", "Horsens", "Helsingør", "Øresundsbroen",
    ]
    locations = [
        "Banegården", "Rådhuset", "Biblioteket", "Universitetet", "Havnen",
        "Sundhedshuset", "Borgerservice", "Føtex", "Netto", "Apoteket",
    ]
    half_words = list(HALF_HOUR_WORDS.keys())
    week_nums = list(range(1, 53))

    templates_fns: List[Callable[[int], str]] = [
        # 1. Municipal warning & children trap variants
        lambda i: (
            f"{rng.choice(cities)} Kommune · NATUR OG MILJØ: "
            f"Vis hensyn nær {rng.choice(nouns)} fra kl. halv {rng.choice(half_words)} i uge {danish_number_word(rng.choice(week_nums))}. "
            f"PAS GODT PÅ JERES BØRN!"
        ),
        # 2. Food & supermarket label (Crumpled bag / rye bread / allergen)
        lambda i: (
            f"Ingredienser: {rng.choice(adjs)} {rng.choice(nouns)}, hørfrø, {rng.choice(nouns)} og tørret hvede. "
            f"Bedst før (uåbnet): uge {danish_number_word(rng.choice(week_nums))}. Opbevaring: Tørt ({rng.randint(150, 950)} g)."
        ),
        # 3. Transit & Rejsekort & clock-week schedule
        lambda i: (
            f"Afgang til {rng.choice(cities)} {rng.choice(locations)} kl. halv {rng.choice(half_words)} "
            f"i uge {danish_number_word(rng.choice(week_nums))}. Check ind med rejsekort; billetpris {rng.randint(24, 249)} kr."
        ),
        # 4. Healthcare & Sundhedskort / Borgerservice notices
        lambda i: (
            f"Husk sundhedskort, MitID og {rng.choice(nouns)} ved besøg hos egen læge "
            f"kl. halv {rng.choice(half_words)} ({rng.choice(cities)} Kommune, tlf. {rng.randint(7011, 8940)} {rng.randint(1000, 9999)})."
        ),
        # 5. Cafe / bakery menu & opening hours
        lambda i: (
            f"DAGENS TILBUD · {rng.choice(adjs).capitalize()} {rng.choice(nouns)} med {rng.choice(nouns)}: "
            f"{rng.randint(35, 195)} kr. ÅBNINGSTIDER: man-fre kl. halv {rng.choice(half_words)} - {rng.randint(17, 22)}:00."
        ),
        # 6. Lexicon entry contextual OCR snippet (uses actual DB lemma + gloss context)
        lambda i: (
            f"Opslag: {rows[i % len(rows)]['lemma']} — bruges i forbindelse med {rng.choice(nouns)} "
            f"og {rng.choice(nouns)} i {rng.choice(cities)} (pris ca. {rng.randint(20, 499)} kr. i uge {danish_number_word(rng.choice(week_nums))})."
        ),
    ]

    unique_records: List[Dict[str, Any]] = []
    seen_clean: Set[str] = set()
    attempts = 0
    max_attempts = total_pairs * 8

    # Ensure key Aarhus/Schulstad trap structures appear in distinct unique forms first
    anchor_traps = [
        "Aarhus Kommune · NATUR OG MILJØ PAS PÅ! Hjortene er i brunst. PAS GODT PÅ JERES BØRN.",
        "Gulerodsrugbrødet er bagt med hørfrø og tørret hvede. Bedst før (uåbnet). Opbevaring: Tørt.",
        "Vi mødes klokken halv fire i uge toogfyrre ved Øresundsbroen, og prisen er 94 kr.",
    ]
    for clean_src in anchor_traps:
        seen_clean.add(clean_src)
        noisy_src = _apply_ocr_noise(clean_src, rng)
        sid = make_sample_id("p12_ocr", len(unique_records), clean_src)
        unique_records.append(
            {
                "sample_id": sid,
                "kind": "p12_ocr_noise",
                "noisy_src": noisy_src,
                "clean_src": clean_src,
                "src_lang": "da",
            }
        )

    while len(unique_records) < total_pairs and attempts < max_attempts:
        fn = templates_fns[attempts % len(templates_fns)]
        clean_src = fn(attempts)
        attempts += 1
        if clean_src in seen_clean:
            continue
        seen_clean.add(clean_src)
        noisy_src = _apply_ocr_noise(clean_src, rng)
        sid = make_sample_id("p12_ocr", len(unique_records), clean_src)
        unique_records.append(
            {
                "sample_id": sid,
                "kind": "p12_ocr_noise",
                "noisy_src": noisy_src,
                "clean_src": clean_src,
                "src_lang": "da",
            }
        )

    if len(unique_records) < total_pairs:
        raise RuntimeError(
            f"Only generated {len(unique_records)} unique P12 OCR pairs (< required {total_pairs})"
        )

    # Hold out exactly `eval_split` items deterministically, pinning anchor traps 0 & 2 first
    eval_split = min(eval_split, max(2, len(unique_records) // 10))
    rng_split = random.Random(seed + 101)
    indices = list(range(len(unique_records)))
    rng_split.shuffle(indices)
    eval_idx_set = {0, 2}
    for idx in indices:
        if len(eval_idx_set) >= eval_split:
            break
        eval_idx_set.add(idx)

    train_ocr: List[Dict[str, Any]] = []
    eval_ocr: List[Dict[str, Any]] = []
    for idx, rec in enumerate(unique_records):
        if idx in eval_idx_set:
            eval_ocr.append(rec)
        else:
            train_ocr.append(rec)

    train_clean_set = {x["clean_src"] for x in train_ocr}
    eval_clean_set = {x["clean_src"] for x in eval_ocr}
    assert not (train_clean_set & eval_clean_set), "Data leakage between OCR train and eval!"
    return train_ocr, eval_ocr


def _cer(a: str, b: str) -> float:
    sa, sb = a.lower().strip(), b.lower().strip()
    if not sa and not sb:
        return 0.0
    if not sa or not sb:
        return 1.0
    la, lb = len(sa), len(sb)
    dp = list(range(lb + 1))
    for i, ca in enumerate(sa, 1):
        new_dp = [i]
        for j, cb in enumerate(sb, 1):
            cost = 0 if ca == cb else 1
            new_dp.append(min(new_dp[-1] + 1, dp[j] + 1, dp[j - 1] + cost))
        dp = new_dp
    return dp[-1] / max(la, lb)


def _decode_hf_audio_to_16k(audio_obj: Any) -> Optional[Any]:
    """
    Decodes HuggingFace Audio (`decode=False` bytes/path dict, `array` dict, or `AudioDecoder`)
    into a 1D 16 kHz float32 numpy array, avoiding `torchcodec` ABI dependency issues.
    Returns None if empty or shorter than 0.2s (< 3200 samples at 16 kHz).
    """
    import numpy as np

    arr: Optional[Any] = None
    sr: int = 16000

    def _read_bytes(raw_bytes: bytes) -> Tuple[Optional[Any], int]:
        try:
            import soundfile as sf

            data, rate = sf.read(io.BytesIO(raw_bytes), dtype="float32")
            return np.asarray(data, dtype=np.float32), int(rate)
        except Exception:
            pass
        try:
            with wave.open(io.BytesIO(raw_bytes), "rb") as wf:
                nch = wf.getnchannels()
                sw = wf.getsampwidth()
                rate = wf.getframerate()
                frames = wf.readframes(wf.getnframes())
            if sw == 2:
                pcm = np.frombuffer(frames, dtype="<i2").astype(np.float32) / 32768.0
            elif sw == 4:
                pcm = np.frombuffer(frames, dtype="<i4").astype(np.float32) / 2147483648.0
            elif sw == 1:
                pcm = (np.frombuffer(frames, dtype=np.uint8).astype(np.float32) - 128.0) / 128.0
            else:
                pcm = None
            if pcm is not None:
                if nch > 1:
                    pcm = pcm.reshape(-1, nch)
                return pcm, int(rate)
        except Exception:
            pass
        try:
            import librosa

            data, rate = librosa.load(io.BytesIO(raw_bytes), sr=16000, mono=True)
            return np.asarray(data, dtype=np.float32), int(rate)
        except Exception:
            return None, 16000

    if audio_obj is None:
        return None
    if isinstance(audio_obj, dict):
        raw = audio_obj.get("bytes")
        if raw:
            arr, sr = _read_bytes(bytes(raw))
        elif audio_obj.get("array") is not None:
            arr = np.asarray(audio_obj["array"], dtype=np.float32)
            sr = int(audio_obj.get("sampling_rate") or 16000)
        elif audio_obj.get("path"):
            p = str(audio_obj["path"])
            try:
                import soundfile as sf

                data, rate = sf.read(p, dtype="float32")
                arr, sr = np.asarray(data, dtype=np.float32), int(rate)
            except Exception:
                try:
                    import librosa

                    data, rate = librosa.load(p, sr=16000, mono=True)
                    arr, sr = np.asarray(data, dtype=np.float32), int(rate)
                except Exception:
                    return None
    elif hasattr(audio_obj, "get_all_samples"):
        try:
            samples = audio_obj.get_all_samples()
            data = getattr(samples, "data", samples)
            if hasattr(data, "detach"):
                data = data.detach().cpu().numpy()
            arr = np.asarray(data, dtype=np.float32)
            if arr.ndim == 2:
                arr = arr.T
            sr = int(getattr(samples, "sample_rate", 16000) or 16000)
        except Exception:
            return None

    if arr is None or arr.size == 0:
        return None
    if arr.ndim == 2:
        if arr.shape[0] <= 8 and arr.shape[1] > arr.shape[0]:
            arr = arr.mean(axis=0)
        else:
            arr = arr.mean(axis=-1)
    arr = np.asarray(arr, dtype=np.float32).reshape(-1)

    if sr != 16000 and arr.size > 0:
        try:
            import librosa

            arr = librosa.resample(arr, orig_sr=sr, target_sr=16000).astype(np.float32)
        except Exception:
            new_len = max(1, int(round(arr.size * 16000.0 / float(sr))))
            xp = np.linspace(0.0, 1.0, arr.size, endpoint=False)
            x = np.linspace(0.0, 1.0, new_len, endpoint=False)
            arr = np.interp(x, xp, arr).astype(np.float32)

    if arr.size < 3200:
        return None
    return arr


def _from_pretrained_with_dtype(
    model_cls: Any,
    model_name_or_path: str,
    *,
    dtype: Any,
    **kwargs: Any,
) -> Any:
    """Prefer `dtype=` for transformers>=5.x, falling back to `torch_dtype=` on older versions."""
    try:
        return model_cls.from_pretrained(model_name_or_path, dtype=dtype, **kwargs)
    except TypeError:
        return model_cls.from_pretrained(model_name_or_path, torch_dtype=dtype, **kwargs)


def _asr_pipeline_with_dtype(pipeline_fn: Any, model_name: str, *, dtype: Any, device: int) -> Any:
    try:
        return pipeline_fn("automatic-speech-recognition", model=model_name, dtype=dtype, device=device)
    except TypeError:
        return pipeline_fn("automatic-speech-recognition", model=model_name, torch_dtype=dtype, device=device)


def stage_prepare_corpora(
    args: argparse.Namespace,
    *,
    clean_loader_fn: Optional[Callable[[], List[Dict[str, Any]]]] = None,
    speech_loader_fn: Optional[Callable[[str], List[Dict[str, Any]]]] = None,
) -> Dict[str, Any]:
    """
    Stage 1: Prepares zero-leak clean parallel corpora (DA<->ZH, DA<->EN, ZH<->EN anti-forgetting),
    Danish speech manifest (CoRal / FLEURS + optional dual Whisper/CTC unlabeled checks), and
    >= 2,000 procedural diverse P12 OCR noise pairs grounded in `dk_lexicon_full_p14.db`.
    """
    if args.min_ocr_pairs < 2000:
        raise ValueError(f"--min-ocr-pairs must be >= 2000 to prevent overfitting, got {args.min_ocr_pairs}")

    out_dir = os.path.dirname(os.path.abspath(args.clean_parallel_jsonl))
    os.makedirs(out_dir, exist_ok=True)
    audio_dir = args.audio_out_dir or os.path.join(out_dir, "p15_audio_wavs")
    os.makedirs(audio_dir, exist_ok=True)

    # 1. Procedural diverse P12 OCR synthesis + zero-leak eval split
    total_to_synth = args.min_ocr_pairs + args.eval_p12_size
    ocr_train, ocr_eval = synthesize_diverse_p12_ocr_pairs(
        args.db_path, total_pairs=total_to_synth, eval_split=args.eval_p12_size, seed=args.seed
    )
    ocr_train_path = resolve_sync_path(
        args.sync_root, args.ocr_pairs_jsonl, args.writer_id, "p15_ocr_pairs.jsonl", enforce_isolation=not args.allow_cross_writer_takeover
    )
    atomic_write_bytes(
        ocr_train_path,
        ("".join(json.dumps(x, ensure_ascii=False) + "\n" for x in ocr_train)).encode("utf-8"),
        write_sha256=True,
    )
    atomic_write_bytes(
        args.eval_p12_jsonl,
        ("".join(json.dumps(x, ensure_ascii=False) + "\n" for x in ocr_eval)).encode("utf-8"),
        write_sha256=True,
    )

    # 2. Clean Parallel Corpus (DA<->ZH, DA<->EN, ZH<->EN) - Pure Parquet & Gated FLORES+ ID Join
    clean_records: List[Dict[str, Any]] = []
    if clean_loader_fn is not None:
        clean_records = clean_loader_fn()
    else:
        from datasets import load_dataset

        seen_clean_keys: Set[Tuple[str, str, str]] = set()

        def _add_clean_pair(src_l: str, tgt_l: str, s_txt: str, t_txt: str, tag: str, idx: int) -> None:
            s_clean = (s_txt or "").strip()
            t_clean = (t_txt or "").strip()
            if not s_clean or not t_clean:
                return
            k = (src_l, tgt_l, s_clean)
            if k in seen_clean_keys:
                return
            seen_clean_keys.add(k)
            clean_records.append(
                {
                    "sample_id": make_sample_id(f"clean_{tag}_{src_l}_{tgt_l}", idx, s_clean),
                    "kind": "clean_parallel",
                    "src_lang": src_l,
                    "clean_src": s_clean,
                    "target_lang": tgt_l,
                    "gold_translation": t_clean,
                }
            )

        # 2a. Non-gated pure Parquet backbone: Helsinki-NLP/opus-100 (`da-en` & `en-zh`)
        opus_specs = [
            ("Helsinki-NLP/opus-100", "da-en", "da", "en", "da", "英语", "en", "丹麦语"),
            ("Helsinki-NLP/opus-100", "en-zh", "en", "zh", "en", "中文", "zh", "英语"),
        ]
        for repo, cfg, k1, k2, src1, tgt1, src2, tgt2 in opus_specs:
            try:
                ds = load_dataset(repo, cfg, split="train", streaming=True)
                cnt = 0
                for row in ds:
                    if 0 < args.max_clean_per_dir <= cnt:
                        break
                    tr = row.get("translation") or {}
                    a_txt = str(tr.get(k1) or "").strip()
                    b_txt = str(tr.get(k2) or "").strip()
                    if a_txt and b_txt:
                        _add_clean_pair(src1, tgt1, a_txt, b_txt, "opus", cnt)
                        _add_clean_pair(src2, tgt2, b_txt, a_txt, "opus", cnt)
                        cnt += 1
                print(f"[P15 CLEAN OPUS] {repo}/{cfg}: +{cnt * 2} directional pairs")
            except Exception as exc:
                print(f"[P15 WARN] OPUS {repo}/{cfg} skipped: {exc}", file=sys.stderr)

        # 2b. Optional Parquet Tatoeba `dan-zho`
        try:
            ds_tat = load_dataset(
                "Helsinki-NLP/tatoeba_mt", "dan-zho", split="test", revision="refs/convert/parquet", streaming=True
            )
            cnt_tat = 0
            for row in ds_tat:
                if 0 < args.max_clean_per_dir <= cnt_tat:
                    break
                s_txt = str(row.get("sourceString") or (row.get("translation") or {}).get("da") or "").strip()
                t_txt = str(row.get("targetString") or (row.get("translation") or {}).get("zh") or "").strip()
                if s_txt and t_txt:
                    _add_clean_pair("da", "中文", s_txt, t_txt, "tatoeba", cnt_tat)
                    _add_clean_pair("zh", "丹麦语", t_txt, s_txt, "tatoeba", cnt_tat)
                    cnt_tat += 1
            print(f"[P15 CLEAN TATOEBA] dan-zho: +{cnt_tat * 2} directional pairs")
        except Exception as exc:
            print(f"[P15 WARN] tatoeba_mt/dan-zho skipped: {exc}", file=sys.stderr)

        # 2c. Extract high-quality DA<->ZH example sentences directly from dk_lexicon_full_p14.db
        if os.path.exists(args.db_path):
            try:
                con_ex = sqlite3.connect(f"file:{args.db_path}?mode=ro", uri=True)
                db_cnt = 0
                for (senses_raw,) in con_ex.execute("SELECT senses_json FROM entries WHERE lang='da'"):
                    if not senses_raw:
                        continue
                    try:
                        senses = json.loads(senses_raw)
                    except Exception:
                        continue
                    for s_item in senses:
                        for ex in s_item.get("examples") or []:
                            da_ex = str(ex.get("src") or "").strip()
                            zh_ex = str(ex.get("tr") or "").strip()
                            if da_ex and zh_ex:
                                _add_clean_pair("da", "中文", da_ex, zh_ex, "lexdb", db_cnt)
                                _add_clean_pair("zh", "丹麦语", zh_ex, da_ex, "lexdb", db_cnt)
                                db_cnt += 1
                con_ex.close()
                print(f"[P15 CLEAN LEXDB] +{db_cnt * 2} DA<->ZH lexicon example pairs")
            except Exception as exc:
                print(f"[P15 WARN] Lexicon examples extraction skipped: {exc}", file=sys.stderr)

        # 2d. Gated FLORES+ 3-way `id`-aligned join across single-language configs (`dan_Latn`, `zho_Hans`, `eng_Latn`)
        for fl_split in ("dev", "devtest"):
            try:
                aligned: Dict[Any, Dict[str, str]] = {}
                for cfg in ("dan_Latn", "zho_Hans", "eng_Latn"):
                    ds_fl = load_dataset("openlanguagedata/flores_plus", cfg, split=fl_split)
                    for row in ds_fl:
                        rid = row.get("id")
                        txt = str(row.get("text") or "").strip()
                        if rid is not None and txt:
                            aligned.setdefault(rid, {})[cfg] = txt
                fl_added = 0
                for idx_fl, (_rid, lang_map) in enumerate(sorted(aligned.items(), key=lambda kv: str(kv[0]))):
                    da_t = lang_map.get("dan_Latn")
                    zh_t = lang_map.get("zho_Hans")
                    en_t = lang_map.get("eng_Latn")
                    if da_t and zh_t:
                        _add_clean_pair("da", "中文", da_t, zh_t, f"fl_{fl_split}", idx_fl)
                        _add_clean_pair("zh", "丹麦语", zh_t, da_t, f"fl_{fl_split}", idx_fl)
                        fl_added += 2
                    if da_t and en_t:
                        _add_clean_pair("da", "英语", da_t, en_t, f"fl_{fl_split}", idx_fl)
                        _add_clean_pair("en", "丹麦语", en_t, da_t, f"fl_{fl_split}", idx_fl)
                        fl_added += 2
                    if en_t and zh_t:
                        _add_clean_pair("en", "中文", en_t, zh_t, f"fl_{fl_split}", idx_fl)
                        _add_clean_pair("zh", "英语", zh_t, en_t, f"fl_{fl_split}", idx_fl)
                        fl_added += 2
                print(f"[P15 CLEAN FLORES+] split={fl_split}: +{fl_added} id-aligned 6-dir pairs")
            except Exception as exc:
                print(f"[P15 WARN] flores_plus ({fl_split}) skipped: {exc}", file=sys.stderr)

    # Split clean eval zero-leak & enforce hard floor
    rng = random.Random(args.seed + 7)
    rng.shuffle(clean_records)
    eval_clean = clean_records[: min(args.eval_clean_size, max(1, len(clean_records) // 10))]
    train_clean = clean_records[len(eval_clean) :]
    if len(train_clean) < args.min_clean_train:
        raise RuntimeError(
            f"prepare_corpora produced only {len(train_clean)} clean parallel pairs (< min_clean_train={args.min_clean_train}); "
            "refusing to write under-populated corpus! Check HF_TOKEN / network access."
        )
    atomic_write_bytes(
        args.clean_parallel_jsonl,
        ("".join(json.dumps(x, ensure_ascii=False) + "\n" for x in train_clean)).encode("utf-8"),
        write_sha256=True,
    )
    atomic_write_bytes(
        args.eval_clean_jsonl,
        ("".join(json.dumps(x, ensure_ascii=False) + "\n" for x in eval_clean)).encode("utf-8"),
        write_sha256=True,
    )

    # 3. Danish Speech Manifest (Gated CoRal + direct FLEURS Parquet + open Danish Parquet ASR; decode=False)
    speech_records: List[Dict[str, Any]] = []
    if speech_loader_fn is not None:
        speech_records = speech_loader_fn(audio_dir)
    else:
        import soundfile as sf
        from datasets import Audio, load_dataset

        speech_sources = [
            ("hf", "CoRal-project/coral-v2", "read_aloud", "train", None, ("text",), 5000),
            ("hf", "CoRal-project/coral-v2", "conversation", "train", None, ("text",), 5000),
            ("hf", "CoRal-project/coral", "read_aloud", "train", None, ("text",), 5000),
            ("hf", "alexandrainst/coral", "read_aloud", "train", None, ("text",), 5000),
            (
                "parquet",
                "google/fleurs",
                "da_dk",
                "train",
                "https://huggingface.co/datasets/google/fleurs/resolve/refs%2Fconvert%2Fparquet/da_dk/train/0000.parquet",
                ("raw_transcription", "transcription"),
                3000,
            ),
            (
                "parquet",
                "google/fleurs",
                "da_dk",
                "validation",
                "https://huggingface.co/datasets/google/fleurs/resolve/refs%2Fconvert%2Fparquet/da_dk/validation/0000.parquet",
                ("raw_transcription", "transcription"),
                500,
            ),
            (
                "parquet",
                "google/fleurs",
                "da_dk",
                "test",
                "https://huggingface.co/datasets/google/fleurs/resolve/refs%2Fconvert%2Fparquet/da_dk/test/0000.parquet",
                ("raw_transcription", "transcription"),
                1000,
            ),
            ("hf", "overflowwwww/yt-danish-public-v2", "default", "train", None, ("text",), 6000),
            ("hf", "syvai/danish-asr-unified", "default", "train", None, ("text",), args.max_speech_clips),
        ]
        seen_speech_refs: Set[str] = set()
        for loader_kind, ds_name, ds_cfg, split_name, src_url, text_cols, cap in speech_sources:
            if len(speech_records) >= args.max_speech_clips:
                break
            try:
                if loader_kind == "parquet":
                    ds = load_dataset("parquet", data_files=src_url, split="train", streaming=True)
                elif ds_cfg and ds_cfg != "default":
                    ds = load_dataset(ds_name, ds_cfg, split=split_name, streaming=True)
                else:
                    ds = load_dataset(ds_name, split=split_name, streaming=True)
                try:
                    ds = ds.cast_column("audio", Audio(decode=False))
                except Exception:
                    pass
                added_here = 0
                consec_errs = 0
                for row in ds:
                    if len(speech_records) >= args.max_speech_clips or added_here >= cap:
                        break
                    try:
                        ref = ""
                        for col in text_cols:
                            val = str(row.get(col) or "").strip()
                            if val:
                                ref = val
                                break
                        if not (8 <= len(ref) <= 320 and " " in ref) or ref in seen_speech_refs:
                            continue
                        arr = _decode_hf_audio_to_16k(row.get("audio"))
                        if arr is None:
                            consec_errs += 1
                            if consec_errs >= 50:
                                break
                            continue
                        consec_errs = 0
                        seen_speech_refs.add(ref)
                        wav_idx = len(speech_records)
                        wav_path = os.path.join(audio_dir, f"{ds_name.split('/')[-1]}_{ds_cfg}_{wav_idx:06d}.wav")
                        sf.write(wav_path, arr, 16000)
                        speech_records.append(
                            {
                                "sample_id": make_sample_id("speech", wav_idx, ref + wav_path),
                                "audio_path": wav_path,
                                "ref_text": ref,
                                "source": f"{ds_name}/{ds_cfg}/{split_name}",
                            }
                        )
                        added_here += 1
                    except Exception:
                        consec_errs += 1
                        if consec_errs >= 50:
                            break
                        continue
                print(f"[P15 SPEECH] {ds_name}/{ds_cfg} ({split_name}): +{added_here} clips")
            except Exception as exc:
                print(f"[P15 WARN] Speech dataset {ds_name}/{ds_cfg} ({split_name}) skipped: {exc}", file=sys.stderr)

        # Optional unlabeled audio dual-check (`roest-whisper-1.5b-v2` + zero-hallucination CTC `roest-wav2vec2-315m-v3`)
        if args.unlabeled_audio_dir and os.path.isdir(args.unlabeled_audio_dir):
            import torch
            from transformers import pipeline

            p_whisper = _asr_pipeline_with_dtype(
                pipeline,
                "CoRal-project/roest-whisper-1.5b-v2",
                dtype=torch.bfloat16,
                device=0 if torch.cuda.is_available() else -1,
            )
            p_ctc = _asr_pipeline_with_dtype(
                pipeline,
                "CoRal-project/roest-wav2vec2-315m-v3",
                dtype=torch.bfloat16,
                device=0 if torch.cuda.is_available() else -1,
            )
            for fname in sorted(os.listdir(args.unlabeled_audio_dir)):
                if not fname.lower().endswith(".wav"):
                    continue
                fpath = os.path.join(args.unlabeled_audio_dir, fname)
                t1 = (p_whisper(fpath).get("text") or "").strip()
                t2 = (p_ctc(fpath).get("text") or "").strip()
                if t1 and t2 and _cer(t1, t2) <= 0.12:
                    speech_records.append(
                        {
                            "sample_id": make_sample_id("speech_dual", len(speech_records), fpath),
                            "audio_path": fpath,
                            "ref_text": t1,
                            "source": "roest_dual_checked",
                        }
                    )

    rng.shuffle(speech_records)
    eval_p11_cap = max(1, len(speech_records) // 5) if len(speech_records) >= 4 else 0
    eval_p11 = speech_records[: min(args.eval_p11_size, eval_p11_cap)]
    train_speech = speech_records[len(eval_p11) :]
    if len(train_speech) < args.min_speech_train:
        raise RuntimeError(
            f"prepare_corpora produced only {len(train_speech)} Danish speech clips (< min_speech_train={args.min_speech_train}); "
            "refusing to write empty/under-populated speech manifest!"
        )

    atomic_write_bytes(
        args.audio_manifest_jsonl,
        ("".join(json.dumps(x, ensure_ascii=False) + "\n" for x in train_speech)).encode("utf-8"),
        write_sha256=True,
    )
    atomic_write_bytes(
        args.eval_p11_jsonl,
        ("".join(json.dumps(x, ensure_ascii=False) + "\n" for x in eval_p11)).encode("utf-8"),
        write_sha256=True,
    )

    summary = {
        "ocr_train": len(ocr_train),
        "ocr_eval_p12": len(ocr_eval),
        "clean_train": len(train_clean),
        "clean_eval": len(eval_clean),
        "speech_train": len(train_speech),
        "speech_eval_p11": len(eval_p11),
    }
    print("[P15 prepare_corpora]", json.dumps(summary, ensure_ascii=False))
    return summary


# ---------------------------------------------------------------------------
# Stage 2: a100_harvest_p11 (Append-Only Resumable P11 ASR + Procedural OCR Merge)
# ---------------------------------------------------------------------------
def _resolve_asr_worker_plan(
    requested_workers: int = 0,
    cpu_count: Optional[int] = None,
) -> Tuple[int, int]:
    """Chooses `(num_workers, threads_per_worker)` for batched CPU sherpa_onnx inference."""
    cpus = max(1, int(cpu_count if cpu_count is not None else (os.cpu_count() or 8)))
    if int(requested_workers) <= 0:
        workers = max(1, min(4, cpus // 3))
    else:
        workers = max(1, min(8, int(requested_workers)))
    threads = max(1, min(8, cpus // workers))
    return workers, threads


def _transcribe_sherpa_batch(
    rec_engine: Any,
    items: Sequence[Tuple[str, str, str]],
    *,
    sf_read_fn: Callable[[str], Tuple[Any, int]],
    max_clip_sec: float = 35.0,
) -> Tuple[List[Tuple[str, str, str]], int]:
    """
    Loads WAVs as contiguous float32 NumPy arrays (no `.tolist()`), skips `<0.2s` or
    `> max_clip_sec` outlier clips (preventing FastConformer O(T^2) stalls), and decodes
    the whole chunk in one `decode_streams(...)` batch call.
    """
    import numpy as np

    valid: List[Tuple[str, str, Any]] = []
    skipped_long = 0
    for sid, clean_ref, wav_path in items:
        samples, sr = sf_read_fn(wav_path)
        arr = np.asarray(samples, dtype=np.float32)
        if arr.ndim > 1:
            arr = arr.mean(axis=1)
        arr = np.ascontiguousarray(arr, dtype=np.float32)
        sr_int = max(1, int(sr))
        if arr.size < int(sr_int * 0.2):
            continue
        if max_clip_sec > 0.0 and arr.size > int(sr_int * float(max_clip_sec)):
            skipped_long += 1
            continue
        stream = rec_engine.create_stream()
        try:
            stream.accept_waveform(sr_int, arr)
        except TypeError:
            stream.accept_waveform(sr_int, arr.tolist())
        valid.append((sid, clean_ref, stream))

    if not valid:
        return [], skipped_long

    streams = [st for _, _, st in valid]
    if hasattr(rec_engine, "decode_streams"):
        try:
            rec_engine.decode_streams(streams)
        except Exception:
            for st in streams:
                rec_engine.decode_stream(st)
    else:
        for st in streams:
            rec_engine.decode_stream(st)

    decoded: List[Tuple[str, str, str]] = []
    for sid, clean_ref, st in valid:
        txt = str(getattr(getattr(st, "result", None), "text", "") or "").strip()
        if txt:
            decoded.append((sid, clean_ref, txt))
    return decoded, skipped_long


def stage_a100_harvest_p11(
    args: argparse.Namespace,
    *,
    asr_transcribe_fn: Optional[Callable[[str], str]] = None,
    recognizer_factory: Optional[Callable[[int], Any]] = None,
    sf_read_fn: Optional[Callable[[str], Tuple[Any, int]]] = None,
) -> Dict[str, Any]:
    noisy_out = resolve_sync_path(
        args.sync_root, args.noisy_jsonl, args.writer_id, "p15_noisy_sources.jsonl", enforce_isolation=not args.allow_cross_writer_takeover
    )
    hb_path = os.path.join(os.path.dirname(os.path.abspath(noisy_out)), f"{args.writer_id}_heartbeat.json")
    done_recs, done_ids = load_resumable_jsonl(
        [noisy_out] + list(args.extra_done_jsonl or []),
        key_fn=lambda o: o.get("sample_id"),
        repair_primary=True,
    )
    done_refs: Set[str] = {
        (r.get("clean_src") or "").strip()
        for r in done_recs
        if r.get("kind") == "p11_asr_real" and (r.get("clean_src") or "").strip()
    }

    pending_manifest: List[Tuple[str, str, str]] = []
    if os.path.exists(args.audio_manifest_jsonl):
        manifest_rows, _ = load_resumable_jsonl(args.audio_manifest_jsonl, repair_primary=False)
        for idx, item in enumerate(manifest_rows):
            wav_path = item.get("audio_path") or ""
            clean_ref = (item.get("ref_text") or "").strip()
            sid = item.get("sample_id") or make_sample_id("p11_asr", idx, clean_ref + wav_path)
            if not clean_ref or not wav_path or not os.path.exists(wav_path):
                continue
            if sid in done_ids or clean_ref in done_refs:
                continue
            pending_manifest.append((str(sid), clean_ref, str(wav_path)))

    limit_val = int(getattr(args, "limit", 0) or 0)
    if limit_val > 0:
        pending_manifest = pending_manifest[:limit_val]

    def _safe_file_size(path: str) -> int:
        try:
            return os.path.getsize(path)
        except OSError:
            return 0

    for start in range(0, len(pending_manifest), 64):
        pending_manifest[start : start + 64] = sorted(
            pending_manifest[start : start + 64],
            key=lambda row: _safe_file_size(row[2]),
        )

    num_workers, threads_per_worker = _resolve_asr_worker_plan(int(getattr(args, "asr_workers", 0) or 0))
    batch_size = max(1, int(getattr(args, "asr_batch_size", 8) or 8))
    max_clip_sec = float(getattr(args, "max_asr_clip_sec", 35.0))
    active_workers = num_workers if asr_transcribe_fn is None else 1

    print(
        f"[P15 A100 harvest_p11] starting: pending={len(pending_manifest)} already_done={len(done_ids)} "
        f"workers={active_workers} threads_per_worker={threads_per_worker} batch_size={batch_size} -> {noisy_out}",
        flush=True,
    )

    read_fn = sf_read_fn
    if read_fn is None and asr_transcribe_fn is None:
        import soundfile as sf

        read_fn = lambda wav_path: sf.read(wav_path, dtype="float32")  # noqa: E731

    def _make_recognizer(n_threads: int) -> Any:
        if recognizer_factory is not None:
            return recognizer_factory(n_threads)
        import sherpa_onnx

        kw = dict(
            encoder=os.path.join(args.p11_dir, "encoder.int8.onnx"),
            decoder=os.path.join(args.p11_dir, "decoder.int8.onnx"),
            joiner=os.path.join(args.p11_dir, "joiner.int8.onnx"),
            tokens=os.path.join(args.p11_dir, "tokens.txt"),
            num_threads=n_threads,
            sample_rate=16000,
            feature_dim=80,
            decoding_method="greedy_search",
            model_type="nemo_transducer",
        )
        try:
            return sherpa_onnx.OfflineRecognizer.from_transducer(**kw, provider="cpu")
        except TypeError:
            return sherpa_onnx.OfflineRecognizer.from_transducer(**kw)

    engines: List[Any] = []
    engine_pool: "queue.Queue[Any]" = queue.Queue()

    def _ensure_engine_pool(count: int) -> None:
        while len(engines) < count:
            eng = _make_recognizer(threads_per_worker)
            engines.append(eng)
            engine_pool.put(eng)

    written = 0
    processed = 0
    skipped_long = 0
    eval_p11_transcribed = 0
    t_start = time.monotonic()
    last_log_t = t_start
    last_log_proc = 0
    total_pending = len(pending_manifest)

    def _log_progress(force: bool = False) -> None:
        nonlocal last_log_t, last_log_proc
        if total_pending <= 0:
            return
        now = time.monotonic()
        if force or (processed - last_log_proc >= 100) or (now - last_log_t >= 20.0):
            elapsed = max(1e-3, now - t_start)
            rate = float(processed) / elapsed
            rem = max(0, total_pending - processed)
            eta_min = (float(rem) / rate / 60.0) if rate > 1e-6 else 0.0
            pct = 100.0 * float(processed) / float(total_pending)
            print(
                f"[P15 A100 harvest_p11] progress={processed}/{total_pending} ({pct:.1f}%) "
                f"written={written} skipped_long={skipped_long} rate={rate:.2f} clips/s "
                f"eta={eta_min:.1f}m total_done={len(done_ids)}",
                flush=True,
            )
            last_log_t = now
            last_log_proc = processed

    try:
        if asr_transcribe_fn is None and pending_manifest:
            _ensure_engine_pool(num_workers)

        with ResumableDriveJsonlWriter(
            noisy_out,
            writer_id=args.writer_id if not args.allow_cross_writer_takeover else None,
            flush_every_rows=args.flush_every_rows,
            flush_every_sec=args.flush_every_sec,
            heartbeat_path=hb_path,
            stage_name="p15_a100_harvest_p11",
            initial_done_count=len(done_ids),
        ) as writer:
            # 1. Harvest frozen P11 ASR transcriptions over real audio manifest
            if pending_manifest:
                if asr_transcribe_fn is not None:
                    for sid, clean_ref, wav_path in pending_manifest:
                        asr_text = (asr_transcribe_fn(wav_path) or "").strip()
                        processed += 1
                        if asr_text and sid not in done_ids and clean_ref not in done_refs:
                            writer.write_record(
                                {
                                    "sample_id": sid,
                                    "kind": "p11_asr_real",
                                    "noisy_src": asr_text,
                                    "clean_src": clean_ref,
                                    "src_lang": "da",
                                }
                            )
                            done_ids.add(sid)
                            done_refs.add(clean_ref)
                            written += 1
                        _log_progress()
                    if processed > last_log_proc:
                        _log_progress(force=True)
                else:
                    assert read_fn is not None
                    chunks = [
                        pending_manifest[i : i + batch_size]
                        for i in range(0, len(pending_manifest), batch_size)
                    ]
                    max_in_flight = max(2, num_workers * 2)

                    def _worker_task(
                        chunk_items: List[Tuple[str, str, str]],
                    ) -> Tuple[List[Tuple[str, str, str]], int, int]:
                        eng = engine_pool.get()
                        try:
                            dec, n_long = _transcribe_sherpa_batch(
                                eng,
                                chunk_items,
                                sf_read_fn=read_fn,
                                max_clip_sec=max_clip_sec,
                            )
                            return dec, n_long, len(chunk_items)
                        finally:
                            engine_pool.put(eng)

                    with concurrent.futures.ThreadPoolExecutor(max_workers=num_workers) as pool:
                        chunk_iter = iter(chunks)
                        in_flight: Set[concurrent.futures.Future] = set()
                        for _ in range(min(max_in_flight, len(chunks))):
                            try:
                                in_flight.add(pool.submit(_worker_task, next(chunk_iter)))
                            except StopIteration:
                                break
                        while in_flight:
                            done_futs, in_flight = concurrent.futures.wait(
                                in_flight, return_when=concurrent.futures.FIRST_COMPLETED
                            )
                            for fut in done_futs:
                                dec_list, n_long, n_chunk = fut.result()
                                processed += n_chunk
                                skipped_long += n_long
                                for sid, clean_ref, asr_text in dec_list:
                                    if sid in done_ids or clean_ref in done_refs:
                                        continue
                                    writer.write_record(
                                        {
                                            "sample_id": sid,
                                            "kind": "p11_asr_real",
                                            "noisy_src": asr_text,
                                            "clean_src": clean_ref,
                                            "src_lang": "da",
                                        }
                                    )
                                    done_ids.add(sid)
                                    done_refs.add(clean_ref)
                                    written += 1
                                _log_progress()
                                try:
                                    in_flight.add(pool.submit(_worker_task, next(chunk_iter)))
                                except StopIteration:
                                    pass
                    if processed > last_log_proc:
                        _log_progress(force=True)

            # 2. Merge procedural diverse P12 OCR pairs
            ocr_path = resolve_sync_path(
                args.sync_root, args.ocr_pairs_jsonl, args.writer_id, "p15_ocr_pairs.jsonl", enforce_isolation=False
            )
            if os.path.exists(ocr_path):
                ocr_rows, _ = load_resumable_jsonl(ocr_path, repair_primary=False)
                for item in ocr_rows:
                    sid = item.get("sample_id")
                    if not sid or sid in done_ids:
                        continue
                    writer.write_record(item)
                    done_ids.add(sid)
                    written += 1

        # 3. Also run frozen P11 ASR on `eval_p11_jsonl` so `eval_ab_1p8b` tests REAL P11 noisy errors!
        if args.eval_p11_jsonl and os.path.exists(args.eval_p11_jsonl):
            eval_rows, _ = load_resumable_jsonl(args.eval_p11_jsonl, repair_primary=False)
            changed = False
            enriched_eval: List[Dict[str, Any]] = [dict(er) for er in eval_rows]
            to_decode: List[Tuple[int, Tuple[str, str, str]]] = []
            for idx, row in enumerate(enriched_eval):
                clean_ref = (row.get("clean_src") or row.get("ref_text") or "").strip()
                wav_path = row.get("audio_path") or ""
                if not row.get("noisy_src") and clean_ref and wav_path and os.path.exists(wav_path):
                    tag = f"{idx}::{row.get('sample_id') or make_sample_id('p11_eval', idx, clean_ref + wav_path)}"
                    to_decode.append((idx, (tag, clean_ref, str(wav_path))))

            if to_decode:
                if asr_transcribe_fn is not None:
                    for idx, (_tag, clean_ref, wav_path) in to_decode:
                        asr_text = (asr_transcribe_fn(wav_path) or "").strip()
                        if asr_text:
                            row = enriched_eval[idx]
                            row["kind"] = "p11_asr_real"
                            row["src_lang"] = "da"
                            row["clean_src"] = clean_ref
                            row["noisy_src"] = asr_text
                            row["target_lang"] = row.get("target_lang") or "中文"
                            changed = True
                            eval_p11_transcribed += 1
                else:
                    assert read_fn is not None
                    _ensure_engine_pool(1)
                    eval_eng = engines[0]
                    idx_by_tag = {item[0]: idx for idx, item in to_decode}
                    eval_items = [item for _idx, item in to_decode]
                    for start in range(0, len(eval_items), batch_size):
                        dec_eval, n_long_eval = _transcribe_sherpa_batch(
                            eval_eng,
                            eval_items[start : start + batch_size],
                            sf_read_fn=read_fn,
                            max_clip_sec=max_clip_sec,
                        )
                        skipped_long += n_long_eval
                        for tag, clean_ref, asr_text in dec_eval:
                            idx = idx_by_tag.get(tag)
                            if idx is not None and asr_text:
                                row = enriched_eval[idx]
                                row["kind"] = "p11_asr_real"
                                row["src_lang"] = "da"
                                row["clean_src"] = clean_ref
                                row["noisy_src"] = asr_text
                                row["target_lang"] = row.get("target_lang") or "中文"
                                changed = True
                                eval_p11_transcribed += 1

            if changed:
                atomic_write_bytes(
                    args.eval_p11_jsonl,
                    ("".join(json.dumps(x, ensure_ascii=False) + "\n" for x in enriched_eval)).encode("utf-8"),
                    write_sha256=True,
                )
    finally:
        engines.clear()

    print(
        f"[P15 A100 harvest_p11] new_written={written} skipped_long={skipped_long} "
        f"eval_p11_transcribed={eval_p11_transcribed} total={len(done_ids)} -> {noisy_out}",
        flush=True,
    )
    return {
        "new_written": written,
        "skipped_long": skipped_long,
        "eval_p11_transcribed": eval_p11_transcribed,
        "total": len(done_ids),
        "output_jsonl": noisy_out,
    }


# ---------------------------------------------------------------------------
# Stage 3-5: Multi-Teacher Resumable Candidate Generation ("a" Append Only)
# ---------------------------------------------------------------------------
def _teacher_record_key(obj: Dict[str, Any]) -> Optional[Tuple[str, str]]:
    sid = obj.get("sample_id")
    tlang = obj.get("target_lang")
    if sid and tlang:
        return (str(sid), normalize_target_lang(str(tlang)))
    return None


def _load_source_items_for_teacher(noisy_jsonl: str, clean_jsonl: str = "") -> List[Dict[str, Any]]:
    items, _ = load_resumable_jsonl(noisy_jsonl, repair_primary=False)
    if clean_jsonl and os.path.exists(clean_jsonl):
        clean_rows, _ = load_resumable_jsonl(clean_jsonl, repair_primary=False)
        items.extend(clean_rows)
    return items


def stage_g4_teacher_hymt3_30b(args: argparse.Namespace) -> Dict[str, Any]:
    """
    Homologous teacher `tencent/Hy-MT3-30B-A3B` (BF16 ~60GB, same vocab & `<｜hy_User｜>` chat template).
    Translates `clean_src` into both `中文` and `英语` (and `丹麦语` if source != `da`),
    strictly append-only with `(sample_id, target_lang)` resume.
    """
    _populate_default_paths(args)
    out_jsonl = resolve_sync_path(
        args.sync_root, args.hymt3_cand_jsonl, args.writer_id, "p15_cand_hymt30b.jsonl", enforce_isolation=not args.allow_cross_writer_takeover
    )
    hb_path = os.path.join(os.path.dirname(os.path.abspath(out_jsonl)), f"{args.writer_id}_heartbeat.json")
    _recs, done_keys = load_resumable_jsonl(
        [out_jsonl] + list(args.extra_done_jsonl or []),
        key_fn=_teacher_record_key,
        repair_primary=True,
    )
    src_items = _load_source_items_for_teacher(args.noisy_jsonl)
    tasks: List[Tuple[Dict[str, Any], str]] = []
    for it in src_items:
        sid = it.get("sample_id") or make_sample_id(it.get("kind", "item"), 0, it["clean_src"])
        it["sample_id"] = sid
        s_lang = (it.get("src_lang") or "da").lower()
        targets = ("中文", "英语") if s_lang == "da" else ("丹麦语",)
        for tlang in targets:
            if (sid, tlang) not in done_keys:
                tasks.append((it, tlang))
    if args.limit > 0:
        tasks = tasks[: args.limit]

    print(
        f"[P15 Hy-MT3-30B-A3B] backend={args.hymt3_backend} model={args.g4_hymt_model} "
        f"done={len(done_keys)} pending={len(tasks)} out={out_jsonl}"
    )
    if not tasks:
        return {"already_done": len(done_keys), "ok": 0, "output_jsonl": out_jsonl}

    ok = 0
    err = 0
    with ResumableDriveJsonlWriter(
        out_jsonl,
        writer_id=args.writer_id if not args.allow_cross_writer_takeover else None,
        flush_every_rows=args.flush_every_rows,
        flush_every_sec=args.flush_every_sec,
        heartbeat_path=hb_path,
        stage_name="p15_g4_teacher_hymt3_30b",
        initial_done_count=len(done_keys),
    ) as writer:
        if args.hymt3_backend == "vllm":
            def run_one(pair: Tuple[Dict[str, Any], str]) -> Tuple[Dict[str, Any], str, str]:
                it, tlang = pair
                user_prompt = target_lang_prefix(tlang) + it["clean_src"].strip()
                out = vllm_chat_completion(
                    args.endpoint,
                    args.g4_hymt_model,
                    [{"role": "user", "content": user_prompt}],
                    temperature=0.1,
                    max_tokens=384,
                    enable_thinking=None,
                    timeout_sec=60.0,
                    retries=3,
                )
                return it, tlang, out.strip()

            with concurrent.futures.ThreadPoolExecutor(max_workers=max(1, args.workers)) as ex:
                futs = [ex.submit(run_one, pair) for pair in tasks]
                for fut in concurrent.futures.as_completed(futs):
                    try:
                        it, tlang, cand = fut.result()
                        if cand:
                            rec = dict(it)
                            rec["target_lang"] = tlang
                            rec["candidate"] = cand
                            rec["teacher_model"] = args.g4_hymt_model
                            writer.write_record(rec)
                            ok += 1
                    except Exception:
                        err += 1
        else:
            import torch
            import transformers
            from transformers import AutoModelForCausalLM, AutoTokenizer

            ver_parts = [int(x) for x in re.findall(r"\d+", transformers.__version__)[:2]]
            if len(ver_parts) >= 2 and tuple(ver_parts) < (5, 6):
                raise RuntimeError(
                    f"tencent/Hy-MT3-30B-A3B requires transformers>=5.6.0, found {transformers.__version__}"
                )

            tok = AutoTokenizer.from_pretrained(args.g4_hymt_model, trust_remote_code=True)
            if tok.pad_token_id is None:
                tok.pad_token = tok.eos_token
            tok.padding_side = "left"
            model = _from_pretrained_with_dtype(
                AutoModelForCausalLM,
                args.g4_hymt_model,
                dtype=torch.bfloat16,
                device_map="auto",
                trust_remote_code=True,
            )
            model.eval()
            bs = max(1, min(args.workers, 16))
            for i in range(0, len(tasks), bs):
                chunk = tasks[i : i + bs]
                prompts = [
                    f"<｜hy_User｜>{target_lang_prefix(tlang)}{it['clean_src'].strip()}<｜hy_Assistant｜>"
                    for it, tlang in chunk
                ]
                enc = tok(prompts, return_tensors="pt", padding=True, truncation=True, max_length=768).to(
                    model.device
                )
                with torch.inference_mode():
                    outs = model.generate(**enc, max_new_tokens=320, do_sample=False)
                in_len = enc["input_ids"].shape[1]
                for (it, tlang), out_ids in zip(chunk, outs):
                    cand = strip_thoughts(tok.decode(out_ids[in_len:], skip_special_tokens=True))
                    for sp in ("<｜hy_End｜>", "<｜hy_place▁holder▁no▁2｜>"):
                        cand = cand.replace(sp, "")
                    cand = cand.strip()
                    if cand:
                        rec = dict(it)
                        rec["target_lang"] = tlang
                        rec["candidate"] = cand
                        rec["teacher_model"] = args.g4_hymt_model
                        writer.write_record(rec)
                        ok += 1

    return {"already_done": len(done_keys), "ok": ok, "err": err, "output_jsonl": out_jsonl}


def stage_g4_teacher_zh(args: argparse.Namespace) -> Dict[str, Any]:
    _populate_default_paths(args)
    out_jsonl = resolve_sync_path(
        args.sync_root, args.zh_gold_jsonl, args.writer_id, "p15_cand_qwen_zh.jsonl", enforce_isolation=not args.allow_cross_writer_takeover
    )
    hb_path = os.path.join(os.path.dirname(os.path.abspath(out_jsonl)), f"{args.writer_id}_heartbeat.json")
    _recs, done_keys = load_resumable_jsonl(
        [out_jsonl] + list(args.extra_done_jsonl or []),
        key_fn=_teacher_record_key,
        repair_primary=True,
    )
    items = _load_source_items_for_teacher(args.noisy_jsonl)
    pending: List[Dict[str, Any]] = []
    for it in items:
        sid = it.get("sample_id") or make_sample_id(it.get("kind", "item"), 0, it["clean_src"])
        it["sample_id"] = sid
        if (sid, "中文") not in done_keys:
            pending.append(it)
    if args.limit > 0:
        pending = pending[: args.limit]

    print(f"[P15 G4 teacher_zh] model={args.g4_zh_model} done={len(done_keys)} pending={len(pending)} out={out_jsonl}")
    if not pending:
        return {"already_done": len(done_keys), "ok": 0, "rejected": 0, "output_jsonl": out_jsonl}

    def run_zh(it: Dict[str, Any]) -> Tuple[Dict[str, Any], str]:
        prompt = (
            "请将以下丹麦语或双语参考文本精准翻译为中文。"
            "严格遵循丹麦语数字与时间规则（halv fire = 03:30，uge toogfyrre = 第42周，Pas godt på jeres børn = 照看好你们的孩子），"
            f"仅输出最终译文，不加任何解释：\n\n{it['clean_src'].strip()}"
        )
        out = vllm_chat_completion(
            args.endpoint,
            args.g4_zh_model,
            [{"role": "user", "content": prompt}],
            temperature=0.1,
            max_tokens=384,
            enable_thinking=False,
            timeout_sec=60.0,
            retries=3,
        )
        return it, strip_thoughts(out)

    ok = 0
    rejected = 0
    with ResumableDriveJsonlWriter(
        out_jsonl,
        writer_id=args.writer_id if not args.allow_cross_writer_takeover else None,
        flush_every_rows=args.flush_every_rows,
        flush_every_sec=args.flush_every_sec,
        heartbeat_path=hb_path,
        stage_name="p15_g4_teacher_zh",
        initial_done_count=len(done_keys),
    ) as writer:
        with concurrent.futures.ThreadPoolExecutor(max_workers=max(1, args.workers)) as ex:
            futs = [ex.submit(run_zh, it) for it in pending]
            for fut in concurrent.futures.as_completed(futs):
                try:
                    it, zh_cand = fut.result()
                    if not validate_trans_rubric_and_danish_rules(it["clean_src"], zh_cand, "中文"):
                        rejected += 1
                        continue
                    rec = dict(it)
                    rec["target_lang"] = "中文"
                    rec["candidate"] = zh_cand
                    rec["gold_translation"] = zh_cand
                    rec["teacher_model"] = args.g4_zh_model
                    writer.write_record(rec)
                    ok += 1
                except Exception:
                    rejected += 1

    print(f"[P15 G4 teacher_zh DONE] ok={ok} rejected={rejected}")
    return {"already_done": len(done_keys), "ok": ok, "rejected": rejected, "output_jsonl": out_jsonl}


def stage_a100_teacher_da_en(args: argparse.Namespace) -> Dict[str, Any]:
    """
    Runs concurrent vLLM `google/gemma-4-31B-it` / `26B-A4B-it` (or batched HF fallback),
    stripping `<|channel>thought...<channel|>`, strictly append-only (`"a"`) keyed by `(sample_id, "英语")`.
    """
    _populate_default_paths(args)
    out_jsonl = resolve_sync_path(
        args.sync_root, args.da_en_gold_jsonl, args.writer_id, "p15_cand_gemma_da_en.jsonl", enforce_isolation=not args.allow_cross_writer_takeover
    )
    hb_path = os.path.join(os.path.dirname(os.path.abspath(out_jsonl)), f"{args.writer_id}_heartbeat.json")
    _recs, done_keys = load_resumable_jsonl(
        [out_jsonl] + list(args.extra_done_jsonl or []),
        key_fn=_teacher_record_key,
        repair_primary=True,
    )
    items = _load_source_items_for_teacher(args.noisy_jsonl)
    pending: List[Dict[str, Any]] = []
    for it in items:
        sid = it.get("sample_id") or make_sample_id(it.get("kind", "item"), 0, it["clean_src"])
        it["sample_id"] = sid
        if (sid, "英语") not in done_keys:
            pending.append(it)
    if args.limit > 0:
        pending = pending[: args.limit]

    print(
        f"[P15 A100 teacher_da_en] backend={args.teacher_backend} model={args.a100_teacher_model} "
        f"done={len(done_keys)} pending={len(pending)} out={out_jsonl}"
    )
    if not pending:
        return {"already_done": len(done_keys), "ok": 0, "rejected": 0, "output_jsonl": out_jsonl}

    def make_prompt(clean_src: str) -> str:
        return (
            "Translate the following Danish text accurately into idiomatic English. "
            "Respect Danish half-hours (halv fire = 3:30 / 15:30), week numbers (uge toogfyrre = Week 42), "
            "and 'jeres børn' = your children. Output ONLY the translation without explanation:\n\n"
            + clean_src.strip()
        )

    ok = 0
    rejected = 0
    with ResumableDriveJsonlWriter(
        out_jsonl,
        writer_id=args.writer_id if not args.allow_cross_writer_takeover else None,
        flush_every_rows=args.flush_every_rows,
        flush_every_sec=args.flush_every_sec,
        heartbeat_path=hb_path,
        stage_name="p15_a100_teacher_da_en",
        initial_done_count=len(done_keys),
    ) as writer:
        if args.teacher_backend == "vllm":
            with concurrent.futures.ThreadPoolExecutor(max_workers=max(1, args.workers)) as ex:
                futs = {
                    ex.submit(
                        vllm_chat_completion,
                        args.a100_endpoint,
                        args.a100_teacher_model,
                        [{"role": "user", "content": make_prompt(it["clean_src"])}],
                        temperature=0.1,
                        max_tokens=320,
                        enable_thinking=None,
                        timeout_sec=60.0,
                        retries=3,
                    ): it
                    for it in pending
                }
                for fut in concurrent.futures.as_completed(futs):
                    it = futs[fut]
                    try:
                        en_cand = strip_thoughts(fut.result())
                        if validate_trans_rubric_and_danish_rules(it["clean_src"], en_cand, "英语"):
                            rec = dict(it)
                            rec["target_lang"] = "英语"
                            rec["candidate"] = en_cand
                            rec["gold_translation"] = en_cand
                            rec["teacher_model"] = args.a100_teacher_model
                            writer.write_record(rec)
                            ok += 1
                        else:
                            rejected += 1
                    except Exception:
                        rejected += 1
        else:
            import torch
            from transformers import AutoModelForCausalLM, AutoTokenizer

            tok = AutoTokenizer.from_pretrained(args.a100_teacher_model)
            if tok.pad_token_id is None:
                tok.pad_token = tok.eos_token
            tok.padding_side = "left"
            model = _from_pretrained_with_dtype(
                AutoModelForCausalLM,
                args.a100_teacher_model,
                dtype=torch.bfloat16,
                device_map="auto",
            )
            model.eval()
            bs = max(1, min(args.workers, 16))
            for i in range(0, len(pending), bs):
                chunk = pending[i : i + bs]
                prompts = [
                    tok.apply_chat_template(
                        [{"role": "user", "content": make_prompt(it["clean_src"])}],
                        tokenize=False,
                        add_generation_prompt=True,
                    )
                    for it in chunk
                ]
                enc = tok(prompts, return_tensors="pt", padding=True, truncation=True, max_length=512).to(
                    model.device
                )
                with torch.inference_mode():
                    outs = model.generate(**enc, max_new_tokens=320, do_sample=False)
                in_len = enc["input_ids"].shape[1]
                for it, out_ids in zip(chunk, outs):
                    en_cand = strip_thoughts(tok.decode(out_ids[in_len:], skip_special_tokens=True))
                    if validate_trans_rubric_and_danish_rules(it["clean_src"], en_cand, "英语"):
                        rec = dict(it)
                        rec["target_lang"] = "英语"
                        rec["candidate"] = en_cand
                        rec["gold_translation"] = en_cand
                        rec["teacher_model"] = args.a100_teacher_model
                        writer.write_record(rec)
                        ok += 1
                    else:
                        rejected += 1

    print(f"[P15 A100 teacher_da_en DONE] ok={ok} rejected={rejected} -> {out_jsonl}")
    return {"already_done": len(done_keys), "ok": ok, "rejected": rejected, "output_jsonl": out_jsonl}


# ---------------------------------------------------------------------------
# Stage 6: Google Apache 2.0 MetricX-24 Hybrid/QE MBR Scorer (Official mT5 <extra_id_10> Head)
# ---------------------------------------------------------------------------
def build_metricx_input(clean_src: str, candidate: str, reference: Optional[str] = None) -> str:
    """
    Formats exact MetricX-24 regression input (`source: ... candidate: ... [reference: ...]`).
    Explicitly accepts ONLY `clean_src` (NEVER `noisy_src`) so QE never rewards translating typos.
    """
    src_s = (clean_src or "").strip()
    cand_s = (candidate or "").strip()
    ref_s = (reference or "").strip()
    if ref_s:
        return f"source: {src_s} candidate: {cand_s} reference: {ref_s}"
    return f"source: {src_s} candidate: {cand_s}"


class _SentencePieceMt5Tokenizer:
    """Lightweight mT5 SentencePiece wrapper aligned with MetricX-24's trailing-EOS contract."""

    pad_token_id: int = 0
    eos_token_id: int = 1
    unk_token_id: int = 2

    def __init__(self, spm_path: str) -> None:
        import sentencepiece as spm

        self._sp = spm.SentencePieceProcessor(model_file=spm_path)
        self.spm_path = spm_path
        self.vocab_size = int(self._sp.get_piece_size())

    def __len__(self) -> int:
        return self.vocab_size

    def encode(
        self,
        text: str,
        truncation: bool = True,
        max_length: Optional[int] = 1536,
        **_kwargs: Any,
    ) -> List[int]:
        ids = list(self._sp.encode_as_ids(text or ""))
        if truncation and max_length is not None and int(max_length) > 0:
            ids = ids[: max(1, int(max_length) - 1)]
        ids.append(self.eos_token_id)
        return ids


class MetricX24Scorer:
    """
    Official Google Apache 2.0 `google/metricx-24-hybrid-xxl-v2p6-bfloat16` scorer:
      - mT5 backbone loaded via untied `MT5ForConditionalGeneration` subclass in `bfloat16` (`eager` attention)
      - Loads genuine SentencePiece `spiece.model` from `google/mt5-xl` directly via C++ `sentencepiece`
        (falling back to `AutoTokenizer` only when `spiece.model` is unavailable)
      - Exact `"source: ... candidate: ..."` (+ optional `" reference: ..."`) input format
      - Trailing EOS stripped before padding, `decoder_input_ids = [[0]]`
      - Reads logit index `250089` (`<extra_id_10>`) clamped to `[0.0, 25.0]` (MQM error, LOWER IS BETTER)
    """

    def __init__(
        self,
        model_name: str = METRICX_MODEL_ID,
        max_input_length: int = 1536,
        batch_size: int = 16,
        tokenizer_name: str = METRICX_TOKENIZER_ID,
        run_calibration_check: bool = True,
    ) -> None:
        self.model_name = model_name
        self.max_input_length = max_input_length
        self.batch_size = batch_size
        self.tokenizer_name = tokenizer_name or METRICX_TOKENIZER_ID
        self.run_calibration_check = run_calibration_check
        self._tok = None
        self._model = None

    @staticmethod
    def _validate_tokenizer(tokenizer: Any, source_label: str) -> int:
        vocab_size: Optional[int] = None
        if hasattr(tokenizer, "__len__"):
            try:
                vocab_size = int(len(tokenizer))
            except Exception:
                vocab_size = None
        if vocab_size is None:
            raw_v = getattr(tokenizer, "vocab_size", None)
            if raw_v is not None:
                vocab_size = int(raw_v)
        if vocab_size is not None and vocab_size < 200_000:
            raise RuntimeError(
                f"MetricX-24 tokenizer from '{source_label}' has truncated/dummy vocab_size={vocab_size} "
                "(< 200000); refusing to encode prompts as <unk>!"
            )

        if hasattr(tokenizer, "encode"):
            probe = "source: Vi ses klokken halv fire. candidate: 我们三点半见。"
            try:
                ids = list(tokenizer.encode(probe, truncation=True, max_length=128))
            except TypeError:
                ids = list(tokenizer.encode(probe))
            eos_id = getattr(tokenizer, "eos_token_id", 1)
            if len(ids) > 1 and eos_id is not None and ids[-1] == eos_id:
                ids = ids[:-1]
            if len(ids) < 6:
                raise RuntimeError(
                    f"MetricX-24 tokenizer from '{source_label}' produced too few tokens ({len(ids)}) on probe prompt!"
                )
            unk_id = getattr(tokenizer, "unk_token_id", 2)
            if unk_id is not None:
                unk_ratio = sum(1 for t in ids if int(t) == int(unk_id)) / float(len(ids))
                if unk_ratio >= 0.25:
                    raise RuntimeError(
                        f"MetricX-24 tokenizer from '{source_label}' produced {unk_ratio:.1%} <unk> tokens "
                        f"({ids[:16]}); refusing broken tokenizer!"
                    )
        return int(vocab_size) if vocab_size is not None else -1

    def _resolve_tokenizer_source(self) -> str:
        # ONLY load tokenizer from self.model_name if it is a local directory that physically ships
        # SentencePiece/HF tokenizer files; remote MetricX-24 repos lack spiece.model and cause
        # transformers>=5.24 to silently construct a 104-token dummy T5Tokenizer(vocab=None).
        if os.path.isdir(self.model_name) and (
            os.path.isfile(os.path.join(self.model_name, "spiece.model"))
            or os.path.isfile(os.path.join(self.model_name, "tokenizer.json"))
        ):
            return self.model_name
        return self.tokenizer_name or METRICX_TOKENIZER_ID

    @staticmethod
    def _try_load_sentencepiece_tokenizer(tok_source: str) -> Optional[_SentencePieceMt5Tokenizer]:
        try:
            import sentencepiece as _spm  # noqa: F401
        except ImportError:
            return None

        spm_path: Optional[str] = None
        if os.path.isfile(tok_source):
            spm_path = tok_source
        elif os.path.isdir(tok_source):
            candidate = os.path.join(tok_source, "spiece.model")
            if os.path.isfile(candidate):
                spm_path = candidate
            else:
                return None
        else:
            try:
                from huggingface_hub import hf_hub_download

                spm_path = hf_hub_download(tok_source, "spiece.model")
            except Exception as exc:
                print(
                    f"[P15 METRICX TOK WARN] spiece.model unavailable for {tok_source} ({exc}); falling back to AutoTokenizer",
                    flush=True,
                )
                return None

        return _SentencePieceMt5Tokenizer(spm_path) if spm_path else None

    @staticmethod
    def _is_lm_head_tied_to_shared(lm_w: Any, sh_w: Any, torch_mod: Any) -> bool:
        if lm_w is None or sh_w is None:
            return False
        if (
            callable(getattr(lm_w, "data_ptr", None))
            and callable(getattr(sh_w, "data_ptr", None))
            and lm_w.data_ptr() == sh_w.data_ptr()
        ):
            return True
        if callable(getattr(torch_mod, "equal", None)):
            try:
                lm_row = lm_w[METRICX_SENTINEL_ID]
                sh_row = sh_w[METRICX_SENTINEL_ID]
                if (
                    hasattr(lm_row, "device")
                    and hasattr(sh_row, "device")
                    and lm_row.device != sh_row.device
                    and hasattr(sh_row, "to")
                ):
                    sh_row = sh_row.to(lm_row.device)
                return bool(torch_mod.equal(lm_row, sh_row))
            except (TypeError, IndexError, KeyError, AttributeError):
                pass
        return False

    def _resolve_lm_head_shard_path(self) -> str:
        if os.path.isdir(self.model_name):
            idx_path = os.path.join(self.model_name, "pytorch_model.bin.index.json")
            if os.path.isfile(idx_path):
                try:
                    with open(idx_path, "r", encoding="utf-8") as rf:
                        weight_map = json.load(rf).get("weight_map") or {}
                    shard_rel = weight_map.get("lm_head.weight")
                    if shard_rel:
                        cand = os.path.join(self.model_name, str(shard_rel))
                        if os.path.isfile(cand):
                            return cand
                except Exception:
                    pass
            for fname in ("pytorch_model-00003-of-00003.bin", "pytorch_model.bin"):
                cand = os.path.join(self.model_name, fname)
                if os.path.isfile(cand):
                    return cand
            raise FileNotFoundError(
                f"Unable to locate pytorch_model shard containing lm_head.weight in {self.model_name}"
            )

        from huggingface_hub import hf_hub_download

        return hf_hub_download(self.model_name, "pytorch_model-00003-of-00003.bin")

    def _lazy_load(self) -> None:
        if self._model is not None:
            return
        import torch
        import transformers as transformers_mod
        from transformers import AutoTokenizer, MT5ForConditionalGeneration

        tok_source = self._resolve_tokenizer_source()
        sp_tok = self._try_load_sentencepiece_tokenizer(tok_source)
        if sp_tok is not None:
            self._tok = sp_tok
            tok_backend = "sentencepiece"
        else:
            self._tok = AutoTokenizer.from_pretrained(tok_source)
            tok_backend = "AutoTokenizer"
        vocab_sz = self._validate_tokenizer(self._tok, tok_source)
        print(f"[P15 METRICX TOK] source={tok_source} vocab_size={vocab_sz} backend={tok_backend}", flush=True)

        class _UntiedMT5ForRegression(MT5ForConditionalGeneration):
            # Explicitly exclude lm_head.weight so transformers>=5.24 never ties the MQM regression head.
            _tied_weights_keys = {
                "encoder.embed_tokens.weight": "shared.weight",
                "decoder.embed_tokens.weight": "shared.weight",
            }

            def _tie_or_clone_weights(self, output_embeddings: Any, input_embeddings: Any) -> None:
                if output_embeddings is getattr(self, "lm_head", None):
                    return
                parent_fn = getattr(super(), "_tie_or_clone_weights", None)
                if callable(parent_fn):
                    parent_fn(output_embeddings, input_embeddings)

            def tie_weights(self, *args: Any, **kwargs: Any) -> None:
                cfg_obj = getattr(self, "config", None)
                if cfg_obj is not None and hasattr(cfg_obj, "tie_word_embeddings"):
                    cfg_obj.tie_word_embeddings = False
                tied_keys = getattr(self, "_tied_weights_keys", None)
                if isinstance(tied_keys, dict):
                    tied_keys.pop("lm_head.weight", None)
                elif isinstance(tied_keys, list):
                    self._tied_weights_keys = [k for k in tied_keys if k != "lm_head.weight"]
                lm_head_mod = getattr(self, "lm_head", None)
                saved_lm_w = getattr(lm_head_mod, "weight", None) if lm_head_mod is not None else None
                parent_fn = getattr(super(), "tie_weights", None)
                if callable(parent_fn):
                    parent_fn(*args, **kwargs)
                shared_mod = getattr(self, "shared", None)
                if (
                    lm_head_mod is not None
                    and shared_mod is not None
                    and saved_lm_w is not None
                    and getattr(lm_head_mod, "weight", None) is getattr(shared_mod, "weight", None)
                    and saved_lm_w is not getattr(shared_mod, "weight", None)
                ):
                    lm_head_mod.weight = saved_lm_w

        MT5Config = getattr(transformers_mod, "MT5Config", None)
        load_kwargs: Dict[str, Any] = {"device_map": "auto"}
        if MT5Config is not None:
            cfg = MT5Config.from_pretrained(self.model_name)
            # Bypass MT5Config.__post_init__ hardcoding tie_word_embeddings=True in transformers 5.24.1
            cfg.tie_word_embeddings = False
            load_kwargs["config"] = cfg

        try:
            self._model = _from_pretrained_with_dtype(
                _UntiedMT5ForRegression,
                self.model_name,
                dtype=torch.bfloat16,
                attn_implementation="eager",
                **load_kwargs,
            )
        except (TypeError, ValueError) as exc:
            err_low = str(exc).lower()
            if not any(tok in err_low for tok in ("attn_implementation", "attention", "eager")):
                raise
            self._model = _from_pretrained_with_dtype(
                _UntiedMT5ForRegression,
                self.model_name,
                dtype=torch.bfloat16,
                **load_kwargs,
            )

        if hasattr(self._model, "config") and hasattr(self._model.config, "tie_word_embeddings"):
            self._model.config.tie_word_embeddings = False
        if hasattr(self._model, "lm_head") and hasattr(self._model, "shared"):
            lm_w = getattr(self._model.lm_head, "weight", None)
            sh_w = getattr(self._model.shared, "weight", None)
            if self._is_lm_head_tied_to_shared(lm_w, sh_w, torch):
                shard_path = self._resolve_lm_head_shard_path()
                state_dict = torch.load(shard_path, map_location="cpu")
                true_lm_head = state_dict.get("lm_head.weight") if isinstance(state_dict, dict) else None
                if true_lm_head is None:
                    raise RuntimeError(
                        f"Shard {shard_path} does not contain 'lm_head.weight'; cannot restore MetricX-24 regression head!"
                    )
                target_device = getattr(lm_w, "device", "cpu")
                target_dtype = getattr(lm_w, "dtype", torch.bfloat16)
                self._model.lm_head.weight = torch.nn.Parameter(
                    true_lm_head.to(device=target_device, dtype=target_dtype),
                    requires_grad=False,
                )
                del state_dict
                print(
                    f"[P15 METRICX HEAD RESTORED] shard={shard_path} device={target_device} dtype={target_dtype}",
                    flush=True,
                )
                if self._is_lm_head_tied_to_shared(self._model.lm_head.weight, sh_w, torch):
                    raise RuntimeError(
                        "MetricX-24 lm_head.weight remained tied to shared.weight even after shard restoration!"
                    )

        self._model.eval()

        if self.run_calibration_check and callable(self._model):
            calib_scores = self._score_items_loaded(
                [
                    ("København er Danmarks hovedstad.", "哥本哈根是丹麦的首都。", "哥本哈根是丹麦首都。"),
                    ("København er Danmarks hovedstad.", "banana toaster purple 99999 @@@", "哥本哈根是丹麦首都。"),
                ],
                log_progress=False,
            )
            good_err, bad_err = float(calib_scores[0]), float(calib_scores[1])
            print(f"[P15 METRICX CALIB] good_err={good_err:.4f} bad_err={bad_err:.4f}", flush=True)
            if not (good_err < bad_err and good_err < 8.0 and (bad_err - good_err) >= 3.0):
                raise RuntimeError(
                    f"MetricX-24 self-calibration failed: good_err={good_err:.4f}, bad_err={bad_err:.4f}. "
                    "Check tokenizer vocabulary / model weights before filtering!"
                )

    @staticmethod
    def prepare_mt5_input_ids(tokenizer: Any, prompts: Sequence[str], max_input_length: int) -> Tuple[List[List[int]], List[List[int]]]:
        """Tokenizes each prompt, strips trailing EOS (`[:-1]`) per official MetricX predict.py, and pads."""
        eos_id = getattr(tokenizer, "eos_token_id", 1)
        pad_id = getattr(tokenizer, "pad_token_id", 0)
        seqs: List[List[int]] = []
        for p in prompts:
            ids = tokenizer.encode(p, truncation=True, max_length=max_input_length)
            if len(ids) > 1 and eos_id is not None and ids[-1] == eos_id:
                ids = ids[:-1]
            seqs.append(ids)
        max_len = max((len(s) for s in seqs), default=1)
        padded = [s + [pad_id] * (max_len - len(s)) for s in seqs]
        masks = [[1] * len(s) + [0] * (max_len - len(s)) for s in seqs]
        return padded, masks

    def _resolve_model_device(self) -> Any:
        if hasattr(self._model, "shared") and hasattr(self._model.shared, "weight") and hasattr(self._model.shared.weight, "device"):
            return self._model.shared.weight.device
        if hasattr(self._model, "parameters"):
            try:
                return next(self._model.parameters()).device
            except StopIteration:
                pass
        return "cpu"

    def _score_items_loaded(
        self,
        items: Sequence[Tuple[str, str, Optional[str]]],
        *,
        log_progress: bool = True,
    ) -> List[float]:
        import torch

        prompts = [build_metricx_input(clean_s, cand_s, ref_s) for clean_s, cand_s, ref_s in items]
        all_scores: List[float] = []
        device = self._resolve_model_device()
        bs = max(1, self.batch_size)
        total = len(prompts)
        t0 = time.time()
        next_log_pct = 10
        last_log_t = t0
        for i in range(0, total, bs):
            chunk = prompts[i : i + bs]
            padded, masks = self.prepare_mt5_input_ids(self._tok, chunk, self.max_input_length)
            enc_ids = torch.tensor(padded, dtype=torch.long, device=device)
            att_mask = torch.tensor(masks, dtype=torch.long, device=device)
            dec_inp = torch.zeros((len(chunk), 1), dtype=torch.long, device=device)
            with torch.inference_mode():
                out = self._model(
                    input_ids=enc_ids,
                    attention_mask=att_mask,
                    decoder_input_ids=dec_inp,
                    use_cache=False,
                )
                preds = out.logits[:, 0, METRICX_SENTINEL_ID].float().clamp(0.0, 25.0)
                all_scores.extend(preds.cpu().tolist())
            if log_progress and total >= 100:
                done = len(all_scores)
                now = time.time()
                pct = (done * 100) // total
                if pct >= next_log_pct or (now - last_log_t) >= 30.0 or done >= total:
                    print(f"[P15 METRICX] scored {done}/{total} ({now - t0:.1f}s)", flush=True)
                    while next_log_pct <= pct:
                        next_log_pct += 10
                    last_log_t = now
        return all_scores

    def score_batch(self, items: Sequence[Tuple[str, str, Optional[str]]]) -> List[float]:
        """Returns MQM error scores in [0.0, 25.0] (lower is better). Each tuple is `(clean_src, cand, ref)`."""
        if not items:
            return []
        self._lazy_load()
        return self._score_items_loaded(items, log_progress=True)


def _populate_default_paths(args: argparse.Namespace) -> argparse.Namespace:
    if not getattr(args, "noisy_jsonl", None):
        args.noisy_jsonl = os.path.join(args.sync_root, "a100_p15_noisy_sources.jsonl")
    if not getattr(args, "hymt3_cand_jsonl", None):
        args.hymt3_cand_jsonl = os.path.join(args.sync_root, "g4_p15_cand_hymt30b.jsonl")
    if not getattr(args, "zh_gold_jsonl", None):
        args.zh_gold_jsonl = os.path.join(args.sync_root, "g4_p15_cand_qwen_zh.jsonl")
    if not getattr(args, "da_en_gold_jsonl", None):
        args.da_en_gold_jsonl = os.path.join(args.sync_root, "a100_p15_cand_gemma_da_en.jsonl")
    if not getattr(args, "mbr_gold_jsonl", None):
        args.mbr_gold_jsonl = os.path.join(args.sync_root, "a100_p15_mbr_gold.jsonl")
    return args


def stage_qe_mbr_filter(
    args: argparse.Namespace,
    *,
    metricx_score_fn: Optional[Callable[[Sequence[Tuple[str, str, Optional[str]]]], List[float]]] = None,
) -> Dict[str, Any]:
    _populate_default_paths(args)
    """
    Combines multi-teacher candidate files (homologous Hy-MT3-30B-A3B + heterogeneous Qwen3.8-27B / Gemma-4),
    validates Hy-MT3 TransRubric & Danish rules, scores via MetricX-24 ALWAYS using `clean_src` as source,
    picks argmin(metricx_err) (lowest MQM error wins), and rejects ONLY if min_err > args.max_metricx (3.0).
    """
    out_jsonl = resolve_sync_path(
        args.sync_root, args.mbr_gold_jsonl, args.writer_id, "p15_mbr_gold.jsonl", enforce_isolation=not args.allow_cross_writer_takeover
    )
    hb_path = os.path.join(os.path.dirname(os.path.abspath(out_jsonl)), f"{args.writer_id}_heartbeat.json")
    _done_recs, done_keys = load_resumable_jsonl(
        [out_jsonl] + list(args.extra_done_jsonl or []),
        key_fn=_teacher_record_key,
        repair_primary=True,
    )

    existing_asr_rows = sum(
        1 for r in _done_recs if r.get("kind") == "p11_asr_real" and r.get("gold_translation")
    )
    existing_ocr_ids: Set[str] = {
        str(r.get("sample_id") or r.get("noisy_src") or r.get("clean_src"))
        for r in _done_recs
        if r.get("kind") == "p12_ocr_noise" and r.get("gold_translation")
    }
    min_asr_mbr_rows = int(getattr(args, "min_asr_mbr_rows", 6000))
    min_ocr_mbr_unique_ids = int(getattr(args, "min_ocr_mbr_unique_ids", 2200))
    ocr_only_backfill = (
        (not args.force)
        and existing_asr_rows >= min_asr_mbr_rows
        and len(existing_ocr_ids) < min_ocr_mbr_unique_ids
    )
    if ocr_only_backfill:
        print(
            f"[P15 qe_mbr_filter INCREMENTAL OCR] Reusing {existing_asr_rows} existing ASR rows and "
            f"{len(existing_ocr_ids)} unique OCR IDs; scoring only pending p12_ocr_noise candidates "
            f"(target >= {min_ocr_mbr_unique_ids} unique OCR IDs).",
            flush=True,
        )

    cand_files = [
        p
        for p in (args.hymt3_cand_jsonl, args.zh_gold_jsonl, args.da_en_gold_jsonl)
        if p and os.path.exists(p)
    ]
    if not cand_files:
        raise FileNotFoundError("No teacher candidate JSONL files exist for qe_mbr_filter")

    # Group candidates by (sample_id, target_lang)
    grouped: Dict[Tuple[str, str], Dict[str, Any]] = {}
    for p in cand_files:
        rows, _ = load_resumable_jsonl(p, repair_primary=False)
        for r in rows:
            if ocr_only_backfill and r.get("kind", "p11_asr_real") != "p12_ocr_noise":
                continue
            sid = r.get("sample_id") or make_sample_id(r.get("kind", "item"), 0, r.get("clean_src", ""))
            tlang = normalize_target_lang(r.get("target_lang", "中文"))
            cand_txt = (r.get("candidate") or r.get("gold_translation") or "").strip()
            if not sid or not cand_txt:
                continue
            key = (sid, tlang)
            if key in done_keys:
                continue
            bucket = grouped.setdefault(
                key,
                {
                    "sample_id": sid,
                    "kind": r.get("kind", "p11_asr_real"),
                    "src_lang": r.get("src_lang", "da"),
                    "noisy_src": r.get("noisy_src", r.get("clean_src", "")),
                    "clean_src": r.get("clean_src", ""),
                    "reference": r.get("reference") or "",
                    "target_lang": tlang,
                    "candidates": [],
                },
            )
            bucket["candidates"].append(
                {"text": cand_txt, "teacher_model": r.get("teacher_model", os.path.basename(p))}
            )

    if metricx_score_fn is None:
        scorer = MetricX24Scorer(
            model_name=args.metricx_model,
            batch_size=args.metricx_batch_size,
            tokenizer_name=getattr(args, "metricx_tokenizer", METRICX_TOKENIZER_ID),
        )
        score_fn = scorer.score_batch
    else:
        score_fn = metricx_score_fn

    # Collect rule-passing candidates and batch score with clean_src as source!
    valid_eval_triples: List[Tuple[str, str, Optional[str]]] = []
    triple_owner_keys: List[Tuple[Tuple[str, str], int]] = []
    rule_passing_by_key: Dict[Tuple[str, str], List[Dict[str, Any]]] = {}
    rule_rejected = 0

    for key, grp in grouped.items():
        clean_src = grp["clean_src"]
        tlang = grp["target_lang"]
        ref = grp["reference"] or None
        valid_cands = []
        seen_txt: Set[str] = set()
        for c in grp["candidates"]:
            if c["text"] in seen_txt:
                continue
            seen_txt.add(c["text"])
            if validate_trans_rubric_and_danish_rules(clean_src, c["text"], tlang):
                valid_cands.append(dict(c))
        if not valid_cands:
            rule_rejected += 1
            continue
        rule_passing_by_key[key] = valid_cands
        for c_idx, c in enumerate(valid_cands):
            # CRITICAL: Feed ONLY clean_src into MetricX-24, NEVER noisy_src!
            valid_eval_triples.append((clean_src, c["text"], ref))
            triple_owner_keys.append((key, c_idx))

    all_scores = score_fn(valid_eval_triples) if valid_eval_triples else []
    for (key, c_idx), err_val in zip(triple_owner_keys, all_scores):
        rule_passing_by_key[key][c_idx]["metricx_err"] = float(err_val)

    kept = 0
    metricx_rejected = 0
    best_errs: List[float] = []
    kept_by_kind: Counter = Counter()
    kept_by_target: Counter = Counter()
    sample_previews: List[Dict[str, Any]] = []

    max_asr_metricx = float(args.max_metricx)
    raw_max_ocr = getattr(args, "max_ocr_metricx", None)
    ocr_thresh = float(raw_max_ocr) if raw_max_ocr is not None else max_asr_metricx
    max_ocr_backfill_metricx = float(getattr(args, "max_ocr_backfill_metricx", 16.0))

    def _ocr_id(rec: Dict[str, Any]) -> str:
        return str(rec.get("sample_id") or rec.get("noisy_src") or rec.get("clean_src"))

    selected_items: List[Tuple[Tuple[str, str], Dict[str, Any], List[Dict[str, Any]], Dict[str, Any], float]] = []
    deferred_ocr_items: List[Tuple[Tuple[str, str], Dict[str, Any], List[Dict[str, Any]], Dict[str, Any], float]] = []
    avail_ocr_ids: Set[str] = set(existing_ocr_ids)
    kept_ocr_ids: Set[str] = set(existing_ocr_ids)

    for key, valid_cands in rule_passing_by_key.items():
        # CRITICAL: argmin (lower MetricX-24 MQM error score = higher quality)
        best = min(valid_cands, key=lambda c: c.get("metricx_err", 25.0))
        best_err = float(best.get("metricx_err", 25.0))
        best_errs.append(best_err)
        grp = grouped[key]
        if len(sample_previews) < 3:
            sample_previews.append(
                {
                    "sample_id": grp["sample_id"],
                    "kind": grp["kind"],
                    "target_lang": grp["target_lang"],
                    "best_err": round(best_err, 4),
                    "teacher": best["teacher_model"],
                    "clean_src": grp["clean_src"][:120],
                    "cand": best["text"][:120],
                }
            )
        kind = str(grp.get("kind", "p11_asr_real"))
        if kind == "p12_ocr_noise":
            avail_ocr_ids.add(_ocr_id(grp))
        thresh = ocr_thresh if kind == "p12_ocr_noise" else max_asr_metricx
        if best_err <= thresh:
            selected_items.append((key, grp, valid_cands, best, best_err))
            if kind == "p12_ocr_noise":
                kept_ocr_ids.add(_ocr_id(grp))
        elif kind == "p12_ocr_noise" and best_err <= max_ocr_backfill_metricx:
            deferred_ocr_items.append((key, grp, valid_cands, best, best_err))
        else:
            metricx_rejected += 1

    ocr_backfilled = 0
    if (
        int(getattr(args, "limit", 0)) == 0
        and len(avail_ocr_ids) >= min_ocr_mbr_unique_ids
        and len(kept_ocr_ids) < min_ocr_mbr_unique_ids
        and deferred_ocr_items
    ):
        deferred_ocr_items.sort(key=lambda item: (_ocr_id(item[1]) in kept_ocr_ids, item[4]))
        for item in deferred_ocr_items:
            if len(kept_ocr_ids) >= min_ocr_mbr_unique_ids:
                break
            sid = _ocr_id(item[1])
            if sid in kept_ocr_ids:
                continue
            selected_items.append(item)
            kept_ocr_ids.add(sid)
            ocr_backfilled += 1
        metricx_rejected += len(deferred_ocr_items) - ocr_backfilled
        print(
            f"[P15 qe_mbr_filter OCR BACKFILL] promoted={ocr_backfilled} "
            f"total_unique_ocr_ids={len(kept_ocr_ids)}",
            flush=True,
        )
    else:
        metricx_rejected += len(deferred_ocr_items)

    with ResumableDriveJsonlWriter(
        out_jsonl,
        writer_id=args.writer_id if not args.allow_cross_writer_takeover else None,
        flush_every_rows=args.flush_every_rows,
        flush_every_sec=args.flush_every_sec,
        heartbeat_path=hb_path,
        stage_name="p15_qe_mbr_filter",
        initial_done_count=len(done_keys),
    ) as writer:
        for _key, grp, valid_cands, best, best_err in selected_items:
            writer.write_record(
                {
                    "sample_id": grp["sample_id"],
                    "kind": grp["kind"],
                    "src_lang": grp["src_lang"],
                    "noisy_src": grp["noisy_src"],
                    "clean_src": grp["clean_src"],
                    "target_lang": grp["target_lang"],
                    "gold_translation": best["text"],
                    "selected_teacher": best["teacher_model"],
                    "metricx_err": round(best_err, 4),
                    "candidate_scores": [
                        {
                            "teacher": c["teacher_model"],
                            "metricx_err": round(float(c.get("metricx_err", 25.0)), 4),
                        }
                        for c in valid_cands
                    ],
                }
            )
            kept += 1
            kept_by_kind[str(grp.get("kind", "?"))] += 1
            kept_by_target[str(grp.get("target_lang", "?"))] += 1

    if best_errs:
        s_errs = sorted(best_errs)
        n_e = len(s_errs)

        def _pct(q: float) -> float:
            idx = min(n_e - 1, max(0, int(round(q * (n_e - 1)))))
            return round(s_errs[idx], 4)

        score_dist = {
            "n_items": n_e,
            "min": round(s_errs[0], 4),
            "p10": _pct(0.10),
            "p25": _pct(0.25),
            "p50": _pct(0.50),
            "p75": _pct(0.75),
            "p90": _pct(0.90),
            "max": round(s_errs[-1], 4),
            "le_1": sum(1 for v in s_errs if v <= 1.0),
            "le_2": sum(1 for v in s_errs if v <= 2.0),
            "le_3": sum(1 for v in s_errs if v <= 3.0),
            "le_5": sum(1 for v in s_errs if v <= 5.0),
            "gt_5": sum(1 for v in s_errs if v > 5.0),
        }
        print("[P15 qe_mbr_filter SCORES]", json.dumps(score_dist, ensure_ascii=False), flush=True)
    for sp in sample_previews:
        print("[P15 qe_mbr_filter SAMPLE]", json.dumps(sp, ensure_ascii=False), flush=True)

    summary = {
        "already_done": len(done_keys),
        "kept": kept,
        "rule_rejected": rule_rejected,
        "metricx_rejected": metricx_rejected,
        "kept_by_kind": dict(kept_by_kind),
        "kept_by_target": dict(kept_by_target),
        "ocr_only_backfill": ocr_only_backfill,
        "ocr_backfilled": ocr_backfilled,
        "total_unique_ocr_ids": len(kept_ocr_ids),
        "output_jsonl": out_jsonl,
    }
    print("[P15 qe_mbr_filter DONE]", json.dumps(summary, ensure_ascii=False), flush=True)

    if len(rule_passing_by_key) > 0:
        min_keep_rate = float(getattr(args, "min_keep_rate", 0.05))
        total_kept = len(_done_recs) + kept
        total_eval = len(_done_recs) + len(rule_passing_by_key)
        keep_rate = float(total_kept) / float(total_eval)
        if total_kept == 0 or (total_eval >= 100 and keep_rate < min_keep_rate):
            raise RuntimeError(
                f"stage_qe_mbr_filter kept only {total_kept}/{total_eval} "
                f"(new={kept}/{len(rule_passing_by_key)}, {keep_rate:.1%} < min_keep_rate={min_keep_rate:.1%}); "
                "refusing to emit empty/collapsed MBR output!"
            )

    return summary


# ---------------------------------------------------------------------------
# Stage 7: a100_build_mix (60% Clean + 30% P11 ASR + 10% Diverse P12 OCR, OCR Repeat <= 3)
# ---------------------------------------------------------------------------
def _normalize_cer_text(text: str) -> str:
    cleaned = re.sub(r"[^\w\s]", "", (text or "").lower(), flags=re.UNICODE)
    return " ".join(cleaned.split())


def compute_normalized_cer(noisy_src: str, clean_src: str) -> Tuple[float, float]:
    """Returns `(cer, len_ratio)` after lowercasing, stripping punctuation, and collapsing whitespace."""
    n_norm = _normalize_cer_text(noisy_src)
    c_norm = _normalize_cer_text(clean_src)
    denom = max(1, len(c_norm))
    len_ratio = len(n_norm) / denom
    if n_norm == c_norm:
        return 0.0, float(len_ratio)
    if len(n_norm) > 400 or len(c_norm) > 400:
        cer = 1.0 - difflib.SequenceMatcher(None, n_norm, c_norm, autojunk=False).ratio()
        return float(cer), float(len_ratio)
    a, b = (n_norm, c_norm) if len(n_norm) >= len(c_norm) else (c_norm, n_norm)
    prev = list(range(len(b) + 1))
    for i, ca in enumerate(a, start=1):
        curr = [i]
        for j, cb in enumerate(b, start=1):
            cost = 0 if ca == cb else 1
            curr.append(min(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost))
        prev = curr
    return float(prev[-1]) / denom, float(len_ratio)


def is_clean_parallel_pair_well_aligned(row: Dict[str, Any]) -> bool:
    """Filters OpenSubtitles line-drift, merged unpunctuated Chinese subtitles, and length-ratio outliers."""
    src = str(row.get("clean_src") or "").strip()
    tgt = str(row.get("gold_translation") or row.get("candidate") or "").strip()
    if not src or not tgt:
        return False
    if len(src) > 4 and src == tgt:
        return False
    if (tgt.count("?") + tgt.count("？")) > (src.count("?") + src.count("？") + 1):
        return False

    raw_src_lang = str(row.get("src_lang") or "").strip().lower()
    if raw_src_lang in ("zh", "中文", "chinese"):
        slang = "zh"
    elif raw_src_lang in ("en", "英语", "english"):
        slang = "en"
    elif raw_src_lang in ("da", "丹麦语", "danish"):
        slang = "da"
    else:
        slang = raw_src_lang
    tlang = normalize_target_lang(str(row.get("target_lang") or ""))

    if (
        tlang == "中文"
        and len(tgt) >= 12
        and re.search(r"[\u4e00-\u9fff]\s+[\u4e00-\u9fff]", tgt)
        and not any(p in tgt for p in ("，", "。", "！", "？", "；", "：", "、"))
    ):
        return False

    if len(src) >= 10:
        ratio = len(tgt) / len(src)
        if slang in ("da", "en") and tlang == "中文":
            if not (0.16 <= ratio <= 0.85):
                return False
        elif slang == "zh" and tlang in ("英语", "丹麦语"):
            if not (1.20 <= ratio <= 6.00):
                return False
        elif (slang == "da" and tlang == "英语") or (slang == "en" and tlang == "丹麦语"):
            if not (0.55 <= ratio <= 1.75):
                return False
    return True


def _extract_lexicon_bilingual_examples(
    db_path: str,
    *,
    max_pairs: int = 3000,
    exclude_srcs: Optional[Set[str]] = None,
) -> List[Dict[str, Any]]:
    if not db_path or not os.path.isfile(db_path):
        return []
    excluded = exclude_srcs or set()
    out: List[Dict[str, Any]] = []
    seen_pairs: Set[Tuple[str, str]] = set()
    con: Optional[sqlite3.Connection] = None
    try:
        con = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
        has_entries = con.execute(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='entries'"
        ).fetchone()
        if not has_entries:
            return []
        pair_idx = 0
        for (senses_raw,) in con.execute(
            "SELECT senses_json FROM entries WHERE lang='da' AND senses_json IS NOT NULL"
        ):
            if pair_idx >= max_pairs:
                break
            if not senses_raw:
                continue
            try:
                senses = json.loads(senses_raw)
            except Exception:
                continue
            if not isinstance(senses, list):
                continue
            for s_item in senses:
                if not isinstance(s_item, dict):
                    continue
                for ex in s_item.get("examples") or []:
                    if pair_idx >= max_pairs:
                        break
                    if not isinstance(ex, dict):
                        continue
                    da_ex = str(ex.get("src") or ex.get("da") or "").strip()
                    zh_ex = str(ex.get("tr") or ex.get("zh") or "").strip()
                    if not (12 <= len(da_ex) <= 200 and 4 <= len(zh_ex) <= 200):
                        continue
                    if not re.search(r"[\u4e00-\u9fff]", zh_ex):
                        continue
                    if da_ex in excluded or zh_ex in excluded or (da_ex, zh_ex) in seen_pairs:
                        continue
                    row_da_zh = {
                        "sample_id": make_sample_id("lexdb_da_zh", pair_idx, da_ex),
                        "kind": "clean_parallel",
                        "src_lang": "da",
                        "clean_src": da_ex,
                        "target_lang": "中文",
                        "gold_translation": zh_ex,
                    }
                    row_zh_da = {
                        "sample_id": make_sample_id("lexdb_zh_da", pair_idx, zh_ex),
                        "kind": "clean_parallel",
                        "src_lang": "zh",
                        "clean_src": zh_ex,
                        "target_lang": "丹麦语",
                        "gold_translation": da_ex,
                    }
                    if is_clean_parallel_pair_well_aligned(row_da_zh) and is_clean_parallel_pair_well_aligned(
                        row_zh_da
                    ):
                        seen_pairs.add((da_ex, zh_ex))
                        out.append(row_da_zh)
                        out.append(row_zh_da)
                        pair_idx += 1
    except Exception as exc:
        print(f"[P15 WARN] Lexicon clean mix supplement skipped: {exc}", file=sys.stderr)
    finally:
        if con is not None:
            try:
                con.close()
            except Exception:
                pass
    return out


def stage_a100_build_mix(args: argparse.Namespace) -> Dict[str, Any]:
    _populate_default_paths(args)
    """
    Combines clean parallel (DA<->ZH, DA<->EN, ZH<->EN anti-forgetting) + P11 real ASR
    (`noisy_src -> gold_translation`) + P12 diverse OCR (`noisy_src -> gold_translation`)
    across BOTH ZH and EN/DA targets, capping every unique OCR item at `max_ocr_repeat <= 3`.
    """
    rng = random.Random(args.seed)
    clean_pool, _ = load_resumable_jsonl(args.clean_parallel_jsonl, repair_primary=False)

    # Prefer MBR-selected gold JSONL; if absent, combine BOTH zh_gold_jsonl and da_en_gold_jsonl!
    gold_noisy: List[Dict[str, Any]] = []
    if args.mbr_gold_jsonl and os.path.exists(args.mbr_gold_jsonl):
        gold_noisy, _ = load_resumable_jsonl(args.mbr_gold_jsonl, repair_primary=False)
    else:
        for p in (args.zh_gold_jsonl, args.da_en_gold_jsonl):
            if p and os.path.exists(p):
                rows, _ = load_resumable_jsonl(p, repair_primary=False)
                for r in rows:
                    if "gold_translation" not in r and r.get("candidate"):
                        r["gold_translation"] = r["candidate"]
                gold_noisy.extend(rows)

    asr_pool = [x for x in gold_noisy if x.get("kind") == "p11_asr_real" and x.get("gold_translation")]
    ocr_pool = [x for x in gold_noisy if x.get("kind") == "p12_ocr_noise" and x.get("gold_translation")]

    raw_clean_count = len(clean_pool)
    raw_asr_count = len(asr_pool)

    if raw_clean_count >= 200:
        clean_pool = [r for r in clean_pool if is_clean_parallel_pair_well_aligned(r)]
    clean_filtered_count = len(clean_pool)

    eval_clean_srcs: Set[str] = set()
    for ev_cand_path in (
        getattr(args, "eval_clean_jsonl", None),
        os.path.join(args.sync_root, "a100_p15_eval_clean.jsonl") if getattr(args, "sync_root", None) else None,
    ):
        if ev_cand_path and os.path.isfile(ev_cand_path):
            ev_rows, _ = load_resumable_jsonl(ev_cand_path, repair_primary=False)
            for er in ev_rows:
                cs = str(er.get("clean_src") or "").strip()
                if cs:
                    eval_clean_srcs.add(cs)

    lexdb_rows = _extract_lexicon_bilingual_examples(
        getattr(args, "db_path", ""),
        max_pairs=3000,
        exclude_srcs=eval_clean_srcs,
    )
    lexdb_rows_added = 0
    if lexdb_rows:
        existing_clean_keys = {
            (
                str(r.get("src_lang") or "").strip().lower(),
                normalize_target_lang(str(r.get("target_lang") or "")),
                str(r.get("clean_src") or "").strip(),
            )
            for r in clean_pool
        }
        for lr in lexdb_rows:
            lkey = (
                str(lr.get("src_lang") or "").strip().lower(),
                normalize_target_lang(str(lr.get("target_lang") or "")),
                str(lr.get("clean_src") or "").strip(),
            )
            if lkey not in existing_clean_keys:
                existing_clean_keys.add(lkey)
                clean_pool.append(lr)
                lexdb_rows_added += 1

    asr_metricx_relaxed = False
    if raw_asr_count >= 100:
        max_asr_cer = float(getattr(args, "max_asr_cer", 0.35))
        min_asr_len_ratio = float(getattr(args, "min_asr_len_ratio", 0.68))
        max_asr_len_ratio = float(getattr(args, "max_asr_len_ratio", 1.42))
        max_asr_mix_metricx = float(getattr(args, "max_asr_mix_metricx", 2.2))

        def _filter_asr(mx_limit: float) -> List[Dict[str, Any]]:
            kept_rows: List[Dict[str, Any]] = []
            for r in asr_pool:
                clean_s = str(r.get("clean_src") or "").strip()
                noisy_s = str(r.get("noisy_src") or clean_s).strip()
                if len(_normalize_cer_text(clean_s)) < 6:
                    continue
                cer, len_ratio = compute_normalized_cer(noisy_s, clean_s)
                if not (min_asr_len_ratio <= len_ratio <= max_asr_len_ratio and cer <= max_asr_cer):
                    continue
                mx_val = r.get("metricx_err")
                if mx_val is not None and mx_val != "" and float(mx_val) > mx_limit:
                    continue
                kept_rows.append(r)
            return kept_rows

        filtered_asr = _filter_asr(max_asr_mix_metricx)
        if (
            len(filtered_asr) == 0 or (raw_asr_count >= 500 and len(filtered_asr) < 500)
        ) and max_asr_mix_metricx < 3.0:
            relaxed_asr = _filter_asr(3.0)
            if len(relaxed_asr) > len(filtered_asr):
                filtered_asr = relaxed_asr
                asr_metricx_relaxed = True
        asr_pool = filtered_asr

    filter_summary = {
        "clean_raw": raw_clean_count,
        "clean_filtered": clean_filtered_count,
        "lexdb_rows_added": lexdb_rows_added,
        "clean_final": len(clean_pool),
        "asr_raw": raw_asr_count,
        "asr_final": len(asr_pool),
        "asr_metricx_relaxed": asr_metricx_relaxed,
        "ocr_raw": len(ocr_pool),
    }
    print("[P15 A100 build_mix FILTER]", json.dumps(filter_summary, ensure_ascii=False), flush=True)

    total = int(args.total_samples)
    clean_ratio = float(getattr(args, "clean_ratio", 0.60))
    asr_ratio = float(getattr(args, "asr_ratio", 0.30))
    n_clean = int(round(total * clean_ratio))
    n_asr = int(round(total * asr_ratio))
    n_ocr = max(0, total - n_clean - n_asr)

    using_mbr = bool(args.mbr_gold_jsonl and os.path.exists(args.mbr_gold_jsonl))
    if not getattr(args, "allow_empty_noisy", False):
        if using_mbr:
            if n_asr > 0 and len(asr_pool) == 0:
                raise RuntimeError(
                    f"stage_a100_build_mix found 0 p11_asr_real rows in {args.mbr_gold_jsonl} "
                    f"(needed {n_asr}); refusing clean-only P15 training!"
                )
            if n_ocr > 0 and len(ocr_pool) == 0:
                raise RuntimeError(
                    f"stage_a100_build_mix found 0 p12_ocr_noise rows in {args.mbr_gold_jsonl} "
                    f"(needed {n_ocr}); refusing clean-only P15 training!"
                )
        elif (n_asr > 0 or n_ocr > 0) and not gold_noisy:
            raise RuntimeError(
                "stage_a100_build_mix found 0 noisy gold rows across candidate sources; "
                "refusing clean-only P15 training!"
            )

    def sample_capped(
        pool: List[dict],
        k: int,
        max_repeat: int = 0,
        group_key_fn: Optional[Callable[[dict], str]] = None,
    ) -> List[dict]:
        if not pool or k <= 0:
            return []
        if max_repeat > 0:
            if group_key_fn is not None:
                by_id: Dict[str, List[dict]] = {}
                for rec in pool:
                    gid = group_key_fn(rec)
                    by_id.setdefault(gid, []).append(rec)
                for recs in by_id.values():
                    rng.shuffle(recs)
                cap_total = len(by_id) * max_repeat
                if k > cap_total:
                    raise ValueError(
                        f"Requested k={k} noisy OCR samples exceeds len(by_id)={len(by_id)} * max_ocr_repeat={max_repeat}={cap_total}. "
                        "Increase --min-ocr-pairs in prepare_corpora!"
                    )
                expanded: List[dict] = []
                id_list = list(by_id.keys())
                for rep in range(max_repeat):
                    rng.shuffle(id_list)
                    for gid in id_list:
                        recs = by_id[gid]
                        expanded.append(recs[rep % len(recs)])
                return expanded[:k]
            cap_total = len(pool) * max_repeat
            if k > cap_total:
                raise ValueError(
                    f"Requested k={k} noisy OCR samples exceeds len(pool)={len(pool)} * max_ocr_repeat={max_repeat}={cap_total}. "
                    "Increase --min-ocr-pairs in prepare_corpora!"
                )
            expanded = []
            for _rep in range(max_repeat):
                shuffled = list(pool)
                rng.shuffle(shuffled)
                expanded.extend(shuffled)
            return expanded[:k]
        # Cyclic balanced sampling without heavy variance
        out = []
        while len(out) < k:
            shuffled = list(pool)
            rng.shuffle(shuffled)
            out.extend(shuffled[: k - len(out)])
        return out

    clean_chosen = sample_capped(clean_pool, n_clean)
    asr_chosen = sample_capped(asr_pool, n_asr)
    ocr_chosen = sample_capped(
        ocr_pool,
        n_ocr,
        max_repeat=args.max_ocr_repeat,
        group_key_fn=lambda r: str(r.get("sample_id") or (r.get("noisy_src") or r.get("clean_src") or "").strip()),
    )

    mixed: List[Dict[str, Any]] = []
    target_counts: Counter = Counter()
    bucket_counts: Counter = Counter()

    for x in clean_chosen:
        tlang = normalize_target_lang(x.get("target_lang", "中文"))
        mixed.append(format_hymt_chat_sample(x["clean_src"], tlang, x["gold_translation"]))
        target_counts[tlang] += 1
        bucket_counts[f"clean_{x.get('src_lang', '?')}->{tlang}"] += 1

    # CRITICAL: Train student 1.8B on `noisy_src -> gold_translation` (selected via clean_src QE)
    for x in asr_chosen:
        tlang = normalize_target_lang(x.get("target_lang", "中文"))
        src = (x.get("noisy_src") or x["clean_src"]).strip()
        mixed.append(format_hymt_chat_sample(src, tlang, x["gold_translation"]))
        target_counts[tlang] += 1
        bucket_counts["p11_asr_real"] += 1

    ocr_item_use_counts: Counter = Counter()
    for x in ocr_chosen:
        tlang = normalize_target_lang(x.get("target_lang", "中文"))
        src = (x.get("noisy_src") or x["clean_src"]).strip()
        mixed.append(format_hymt_chat_sample(src, tlang, x["gold_translation"]))
        target_counts[tlang] += 1
        bucket_counts["p12_ocr_noise"] += 1
        ocr_item_use_counts[x.get("sample_id") or src] += 1

    if ocr_item_use_counts and max(ocr_item_use_counts.values()) > args.max_ocr_repeat:
        raise AssertionError("OCR repeat cap exceeded")

    rng.shuffle(mixed)
    out_mix = resolve_sync_path(
        args.sync_root, args.mix_jsonl, args.writer_id, "p15_train_mix.jsonl", enforce_isolation=not args.allow_cross_writer_takeover
    )
    atomic_write_bytes(
        out_mix,
        ("".join(json.dumps(row, ensure_ascii=False) + "\n" for row in mixed)).encode("utf-8"),
        write_sha256=True,
    )

    # Also write imatrix calibration corpus in full Hy-MT3 special-token wrapper format matching Android JNI
    calib_path = args.imatrix_calib_txt or os.path.join(
        os.path.dirname(os.path.abspath(out_mix)), "a100_p15_imatrix_calib.txt"
    )
    calib_lines = [
        f"{HY_BOS_TOKEN}{HY_USER_TOKEN}{m['messages'][0]['content']}{HY_ASSISTANT_TOKEN}{m['messages'][1]['content']}{HY_EOS_TOKEN}"
        for m in mixed[:512]
    ]
    atomic_write_bytes(calib_path, ("\n".join(calib_lines)).encode("utf-8"), write_sha256=False)

    summary = {
        "clean": len(clean_chosen),
        "p11_asr": len(asr_chosen),
        "p12_ocr": len(ocr_chosen),
        "total": len(mixed),
        "max_ocr_item_repeat": max(ocr_item_use_counts.values()) if ocr_item_use_counts else 0,
        "target_lang_counts": dict(target_counts),
        "buckets": dict(bucket_counts),
        "filter_stats": filter_summary,
        "mix_jsonl": out_mix,
        "imatrix_calib_txt": calib_path,
    }
    print("[P15 A100 build_mix]", json.dumps(summary, ensure_ascii=False))
    return summary


# ---------------------------------------------------------------------------
# Stage 8: a100_train_1p8b (100-Step Drive Checkpoint Auto-Resume + Atomic Per-Tier GGUF)
# ---------------------------------------------------------------------------
def build_1p8b_training_arguments(
    output_dir: str,
    *,
    epochs: int = 2,
    lr: float = 1.5e-4,
    save_steps: int = 100,
    save_total_limit: int = 2,
    lr_scheduler_type: str = "cosine",
    warmup_steps: int = 0,
    weight_decay: float = 0.01,
) -> Dict[str, Any]:
    return {
        "output_dir": output_dir,
        "per_device_train_batch_size": 8,
        "gradient_accumulation_steps": 4,
        "num_train_epochs": epochs,
        "learning_rate": lr,
        "lr_scheduler_type": lr_scheduler_type,
        "warmup_steps": int(warmup_steps),
        "weight_decay": float(weight_decay),
        "bf16": True,
        "logging_steps": 25,
        "save_strategy": "steps",
        "save_steps": save_steps,
        "save_total_limit": save_total_limit,
        "report_to": [],
    }


def export_p15_gguf_tiers_atomic(
    merged_dir: str,
    gguf_out_dir: str,
    llama_cpp_bin_dir: str,
    imatrix_calib_txt: str,
    *,
    tiers: Sequence[str] = ("Q8_0", "Q4_K_M", "IQ4_XS"),
    force: bool = False,
    local_work_dir: Optional[str] = None,
    runner_fn: Optional[Callable[[List[str]], None]] = None,
) -> Dict[str, str]:
    """
    Exports FP16 GGUF -> computes `p15_imatrix.dat` -> quantizes `Q8_0`, `Q4_K_M`, `IQ4_XS` one by one.
    When `gguf_out_dir` is on Google Drive (`/content/drive/...`) or `local_work_dir` is supplied,
    stages the temporary 3.6 GiB `F16` GGUF and `.part` quantization files on fast local SSD, then
    atomically copies ONLY final verified outputs (`p15_imatrix.dat` & quantized tiers) to `gguf_out_dir`
    so Drive FUSE never evicts/drops the intermediate F16 file during multi-tier quantization.
    """
    if not force and all(
        verify_artifact_sha256(os.path.join(gguf_out_dir, f"Hy-MT3-1.8B-DKApp-{qtype}.gguf"))
        for qtype in tiers
    ):
        print(f"[P15 GGUF SKIP] All requested tiers verified in {gguf_out_dir}")
        return {qtype: os.path.join(gguf_out_dir, f"Hy-MT3-1.8B-DKApp-{qtype}.gguf") for qtype in tiers}

    def _is_drive_fuse_path(p: str) -> bool:
        norm = (p or "").replace("\\", "/")
        abs_norm = os.path.abspath(p).replace("\\", "/") if p else ""
        return norm.startswith("/content/drive/") or abs_norm.startswith("/content/drive/")

    work_dir = local_work_dir or ("/content/p15_gguf_work" if _is_drive_fuse_path(gguf_out_dir) else gguf_out_dir)
    use_local_stage = os.path.abspath(work_dir) != os.path.abspath(gguf_out_dir)

    os.makedirs(gguf_out_dir, exist_ok=True)
    os.makedirs(work_dir, exist_ok=True)
    exec_fn = runner_fn or (lambda cmd: subprocess.run(cmd, check=True))

    convert_script = os.path.join(llama_cpp_bin_dir, "convert_hf_to_gguf.py")
    if not os.path.exists(convert_script):
        convert_script = os.path.join(os.path.dirname(os.path.dirname(llama_cpp_bin_dir)), "convert_hf_to_gguf.py")

    def resolve_bin(name: str) -> str:
        p = os.path.join(llama_cpp_bin_dir, name)
        return p + ".exe" if (not os.path.exists(p) and os.path.exists(p + ".exe")) else p

    f16_gguf = os.path.join(work_dir, "Hy-MT3-1.8B-DKApp-P15-F16.gguf")
    if force or not verify_artifact_sha256(f16_gguf):
        part_f16 = f16_gguf + ".part"
        exec_fn([sys.executable, convert_script, merged_dir, "--outfile", part_f16, "--outtype", "f16"])
        with open(part_f16, "r+b") as rwf:
            rwf.flush()
            os.fsync(rwf.fileno())
        os.replace(part_f16, f16_gguf)
        write_sha256_sidecar(f16_gguf)
    else:
        print(f"[P15 GGUF SKIP] Verified F16 base: {f16_gguf}")

    imatrix_dat = os.path.join(work_dir, "p15_imatrix.dat")
    drive_imatrix = os.path.join(gguf_out_dir, "p15_imatrix.dat")
    if imatrix_calib_txt and os.path.exists(imatrix_calib_txt):
        if use_local_stage and not force and not verify_artifact_sha256(imatrix_dat) and verify_artifact_sha256(drive_imatrix):
            atomic_copy_file(drive_imatrix, imatrix_dat, write_sha256=True)
        if force or not verify_artifact_sha256(imatrix_dat):
            part_im = os.path.join(work_dir, "p15_imatrix.part.gguf")
            exec_fn(
                [
                    resolve_bin("llama-imatrix"),
                    "-m",
                    f16_gguf,
                    "-f",
                    imatrix_calib_txt,
                    "-o",
                    part_im,
                    "-ngl",
                    "99",
                    "--parse-special",
                    "--process-output",
                    "--no-ppl",
                    "-c",
                    "512",
                    "--chunks",
                    "40",
                ]
            )
            if not os.path.exists(part_im) and os.path.exists(part_im + ".gguf"):
                part_im = part_im + ".gguf"
            with open(part_im, "r+b") as rwf:
                rwf.flush()
                os.fsync(rwf.fileno())
            os.replace(part_im, imatrix_dat)
            write_sha256_sidecar(imatrix_dat)
            if use_local_stage:
                atomic_copy_file(imatrix_dat, drive_imatrix, write_sha256=True)
        else:
            print(f"[P15 IMATRIX SKIP] Verified {imatrix_dat}")
            if use_local_stage and not verify_artifact_sha256(drive_imatrix):
                atomic_copy_file(imatrix_dat, drive_imatrix, write_sha256=True)

    exported: Dict[str, str] = {}
    for qtype in tiers:
        out_gguf = os.path.join(gguf_out_dir, f"Hy-MT3-1.8B-DKApp-{qtype}.gguf")
        if not force and verify_artifact_sha256(out_gguf):
            print(f"[P15 GGUF SKIP] Verified tier {qtype}: {out_gguf}")
            exported[qtype] = out_gguf
            continue
        q_target = os.path.join(work_dir, f"Hy-MT3-1.8B-DKApp-{qtype}.gguf") if use_local_stage else out_gguf
        part_q = q_target + ".part"
        cmd = [resolve_bin("llama-quantize")]
        if os.path.exists(imatrix_dat):
            cmd.extend(["--imatrix", imatrix_dat])
        cmd.extend([f16_gguf, part_q, qtype])
        exec_fn(cmd)
        with open(part_q, "r+b") as rwf:
            rwf.flush()
            os.fsync(rwf.fileno())
        os.replace(part_q, q_target)
        if use_local_stage:
            sha = atomic_copy_file(q_target, out_gguf, write_sha256=True)
            for p_rm in (q_target, q_target + ".sha256"):
                if os.path.exists(p_rm):
                    os.remove(p_rm)
        else:
            sha = write_sha256_sidecar(out_gguf)
        exported[qtype] = out_gguf
        print(f"[P15 GGUF ATOMIC] Exported {qtype}: {out_gguf} sha256={sha}")

    if use_local_stage:
        for p_rm in (f16_gguf, f16_gguf + ".sha256"):
            if os.path.exists(p_rm):
                os.remove(p_rm)
        print(f"[P15 GGUF CLEANUP] Reclaimed temporary local F16 staging file in {work_dir}")

    return exported


def _resolve_single_special_token_id(tok: Any, token_str: str) -> Optional[int]:
    unk_id = getattr(tok, "unk_token_id", None)
    convert_fn = getattr(tok, "convert_tokens_to_ids", None)
    if callable(convert_fn):
        try:
            tid = convert_fn(token_str)
            if isinstance(tid, int) and tid >= 0 and tid != unk_id:
                return tid
        except Exception:
            pass
    encode_fn = getattr(tok, "encode", None)
    if callable(encode_fn):
        try:
            ids = encode_fn(token_str, add_special_tokens=False)
        except TypeError:
            ids = encode_fn(token_str)
        if isinstance(ids, (list, tuple)) and len(ids) == 1:
            tid = ids[0]
            if isinstance(tid, int) and tid >= 0 and tid != unk_id:
                return tid
    return None


def _encode_text_no_special(tok: Any, text: str) -> List[int]:
    encode_fn = getattr(tok, "encode", None)
    if callable(encode_fn):
        try:
            return list(encode_fn(text, add_special_tokens=False))
        except TypeError:
            return list(encode_fn(text))
    return list(tok(text, add_special_tokens=False)["input_ids"])


def configure_hymt_tokenizer_pad_token(tok: Any) -> None:
    if getattr(tok, "pad_token_id", None) is None:
        vocab_len = 0
        try:
            vocab_len = len(tok)
        except Exception:
            vocab_len = int(getattr(tok, "vocab_size", 0) or 0)
        if vocab_len > HY_PAD_ID:
            tok.pad_token_id = HY_PAD_ID
            conv_back = getattr(tok, "convert_ids_to_tokens", None)
            if callable(conv_back):
                try:
                    piece = conv_back(HY_PAD_ID)
                    if isinstance(piece, str) and piece:
                        tok.pad_token = piece
                except Exception:
                    pass
        elif getattr(tok, "pad_token", None) is None:
            tok.pad_token = getattr(tok, "eos_token", None)
            if getattr(tok, "pad_token_id", None) is None and getattr(tok, "eos_token_id", None) is not None:
                tok.pad_token_id = tok.eos_token_id


def encode_hymt_sft_example(
    tok: Any,
    user_msg: str,
    asst_msg: str,
    *,
    max_length: int = 512,
) -> Dict[str, Any]:
    """Encodes a single SFT sample aligned with Hy-MT3-1.8B special tokens (`120000/120006/120007/120020`)."""
    user_id = _resolve_single_special_token_id(tok, HY_USER_TOKEN)
    asst_id = _resolve_single_special_token_id(tok, HY_ASSISTANT_TOKEN)
    eos_id = _resolve_single_special_token_id(tok, HY_EOS_TOKEN)
    bos_id = _resolve_single_special_token_id(tok, HY_BOS_TOKEN)
    if bos_id is None:
        bos_id = getattr(tok, "bos_token_id", None)

    if user_id is not None and asst_id is not None and eos_id is not None:
        bos_prefix = [bos_id] if isinstance(bos_id, int) and bos_id >= 0 else []
        p_ids = bos_prefix + [user_id] + _encode_text_no_special(tok, user_msg) + [asst_id]
        t_ids = _encode_text_no_special(tok, asst_msg) + [eos_id]
        if len(p_ids) + len(t_ids) > max_length:
            if len(p_ids) >= max_length:
                p_ids = (p_ids[: max_length - 2] + [asst_id]) if max_length >= 2 else []
                t_ids = [eos_id]
            else:
                avail = max_length - len(p_ids)
                t_ids = t_ids[: max(0, avail - 1)] + [eos_id]
        input_ids = p_ids + t_ids
        labels = [-100] * len(p_ids) + t_ids
        return {"input_ids": input_ids, "attention_mask": [1] * len(input_ids), "labels": labels}

    full_prompt = f"{HY_BOS_TOKEN}{HY_USER_TOKEN}{user_msg}{HY_ASSISTANT_TOKEN}{asst_msg}{HY_EOS_TOKEN}"
    prefix_only = f"{HY_BOS_TOKEN}{HY_USER_TOKEN}{user_msg}{HY_ASSISTANT_TOKEN}"
    full_ids = tok(full_prompt, truncation=True, max_length=max_length)["input_ids"]
    pref_len = len(tok(prefix_only, truncation=True, max_length=max_length)["input_ids"])
    labels = [-100] * min(pref_len, len(full_ids)) + full_ids[min(pref_len, len(full_ids)) :]
    return {"input_ids": full_ids, "attention_mask": [1] * len(full_ids), "labels": labels}


def finalize_merged_hymt_hf_dir(
    base_model: str,
    merged_dir: str,
    *,
    tok: Any = None,
) -> Dict[str, Any]:
    """
    Backfills missing non-weight metadata (e.g. `chat_template.jinja`) from `base_model` into
    `merged_dir` and explicitly forces `eos_token_id=120020` & `eod_token_id=120020` in Hunyuan
    `config.json` so `convert_hf_to_gguf.py` never writes EOG=3 (`"$"`).
    """
    os.makedirs(merged_dir, exist_ok=True)
    src_dir: Optional[str] = base_model if base_model and os.path.isdir(base_model) else None
    if src_dir is None and base_model:
        try:
            from huggingface_hub import snapshot_download  # type: ignore

            cand_dir = snapshot_download(base_model, local_files_only=True)
            if cand_dir and os.path.isdir(cand_dir):
                src_dir = cand_dir
        except Exception:
            src_dir = None

    copied_files: List[str] = []
    if src_dir:
        weight_suffixes = (
            ".safetensors",
            ".bin",
            ".pt",
            ".pth",
            ".ckpt",
            ".gguf",
            ".onnx",
            ".msgpack",
            ".h5",
            ".ot",
            ".tar",
            ".gz",
            ".zip",
            ".index.json",
        )
        allowed_meta_suffixes = (
            ".json",
            ".jinja",
            ".txt",
            ".model",
            ".vocab",
            ".bpe",
            ".tiktoken",
            ".py",
        )
        for fname in sorted(os.listdir(src_dir)):
            sf = os.path.join(src_dir, fname)
            if not os.path.isfile(sf):
                continue
            lower = fname.lower()
            if fname.startswith(".") or lower.endswith(".md") or lower in {"license", "license.txt", "notice"}:
                continue
            if lower == "config.json" or lower.endswith(weight_suffixes) or "safetensors" in lower:
                continue
            if not lower.endswith(allowed_meta_suffixes):
                continue
            dst = os.path.join(merged_dir, fname)
            if not os.path.exists(dst):
                shutil.copy2(sf, dst)
                copied_files.append(fname)

    cfg_path = os.path.join(merged_dir, "config.json")
    eog_patched = False
    eos_val: Any = None
    eod_val: Any = None
    if os.path.isfile(cfg_path):
        with open(cfg_path, "r", encoding="utf-8") as rf:
            cfg = json.load(rf)
        if isinstance(cfg, dict):
            model_type = str(cfg.get("model_type") or "").lower()
            archs = cfg.get("architectures") or []
            arch_str = " ".join(str(a).lower() for a in archs) if isinstance(archs, list) else str(archs).lower()
            tok_eos = getattr(tok, "eos_token_id", None) if tok is not None else None
            is_hunyuan = (
                ("hunyuan" in model_type)
                or ("hunyuan" in arch_str)
                or (cfg.get("eod_token_id") == 3)
                or (tok_eos == HY_EOS_ID)
            )
            if is_hunyuan:
                cfg["eos_token_id"] = HY_EOS_ID
                cfg["eod_token_id"] = HY_EOS_ID
                atomic_write_json(cfg_path, cfg, write_sha256=False)
                eog_patched = True
                print(
                    f"[P15 HY-MT3 EOG PATCH] Forced eos_token_id={HY_EOS_ID} & "
                    f"eod_token_id={HY_EOS_ID} in {cfg_path}",
                    flush=True,
                )
            eos_val = cfg.get("eos_token_id")
            eod_val = cfg.get("eod_token_id")
    return {
        "copied_files": copied_files,
        "eog_patched": eog_patched,
        "eos_token_id": eos_val,
        "eod_token_id": eod_val,
    }


def stage_a100_train_and_export(args: argparse.Namespace) -> Dict[str, Any]:
    tiers = ("Q8_0", "Q4_K_M", "IQ4_XS")
    if (
        not args.force
        and args.gguf_out_dir
        and all(verify_artifact_sha256(os.path.join(args.gguf_out_dir, f"Hy-MT3-1.8B-DKApp-{t}.gguf")) for t in tiers)
    ):
        print(f"[P15 TRAIN SKIP] All P15 quantized GGUF tiers verified in {args.gguf_out_dir}")
        return {
            "skipped": True,
            "exported_ggufs": {t: os.path.join(args.gguf_out_dir, f"Hy-MT3-1.8B-DKApp-{t}.gguf") for t in tiers},
        }

    gguf_out_norm = (args.gguf_out_dir or "").replace("\\", "/")
    gguf_out_abs = os.path.abspath(args.gguf_out_dir).replace("\\", "/") if args.gguf_out_dir else ""
    gguf_work_dir = getattr(args, "gguf_work_dir", "") or (
        "/content/p15_gguf_work"
        if (gguf_out_norm.startswith("/content/drive/") or gguf_out_abs.startswith("/content/drive/"))
        else ""
    )
    merged_dir = os.path.join(args.hf_out_dir, "merged")
    work_f16 = os.path.join(gguf_work_dir, "Hy-MT3-1.8B-DKApp-P15-F16.gguf") if gguf_work_dir else ""
    drive_f16 = os.path.join(args.gguf_out_dir, "Hy-MT3-1.8B-DKApp-P15-F16.gguf") if args.gguf_out_dir else ""
    has_verified_f16 = bool(
        (work_f16 and verify_artifact_sha256(work_f16))
        or (drive_f16 and verify_artifact_sha256(drive_f16))
    )
    has_merged_hf = os.path.isfile(os.path.join(merged_dir, "config.json")) and any(
        os.path.isfile(os.path.join(merged_dir, fn))
        for fn in ("model.safetensors", "model.safetensors.index.json", "pytorch_model.bin", "pytorch_model.bin.index.json")
    )
    if not args.force and args.llama_cpp_bin_dir and (has_verified_f16 or has_merged_hf):
        print(
            f"[P15 TRAIN RESUME-GGUF] Verified artifacts exist "
            f"(has_f16={has_verified_f16}, has_merged_hf={has_merged_hf}); resuming GGUF export only."
        )
        if has_merged_hf:
            finalize_merged_hymt_hf_dir(args.base_model, merged_dir)
        if gguf_work_dir and not has_merged_hf and not (work_f16 and verify_artifact_sha256(work_f16)) and drive_f16 and verify_artifact_sha256(drive_f16):
            os.makedirs(gguf_work_dir, exist_ok=True)
            atomic_copy_file(drive_f16, work_f16, write_sha256=True)
        exported = export_p15_gguf_tiers_atomic(
            merged_dir,
            args.gguf_out_dir,
            args.llama_cpp_bin_dir,
            args.imatrix_calib_txt,
            tiers=tiers,
            force=args.force,
            local_work_dir=gguf_work_dir or None,
        )
        return {"skipped_trainer": True, "exported_ggufs": exported}

    import torch
    from datasets import load_dataset
    from peft import LoraConfig, TaskType, get_peft_model
    from transformers import AutoModelForCausalLM, AutoTokenizer, DataCollatorForSeq2Seq, Trainer, TrainingArguments

    mix_path = resolve_sync_path(
        args.sync_root, args.mix_jsonl, args.writer_id, "p15_train_mix.jsonl", enforce_isolation=False
    )
    os.makedirs(args.hf_out_dir, exist_ok=True)
    ckpt_dir = args.checkpoint_dir or os.path.join(args.hf_out_dir, "checkpoints")
    os.makedirs(ckpt_dir, exist_ok=True)
    resume_ckpt = find_latest_hf_checkpoint(ckpt_dir)

    tok = AutoTokenizer.from_pretrained(args.base_model, trust_remote_code=True)
    configure_hymt_tokenizer_pad_token(tok)
    model = _from_pretrained_with_dtype(
        AutoModelForCausalLM,
        args.base_model,
        dtype=torch.bfloat16,
        device_map="cuda",
        trust_remote_code=True,
    )
    lora = LoraConfig(
        task_type=TaskType.CAUSAL_LM,
        r=int(getattr(args, "lora_r", 32)),
        lora_alpha=int(getattr(args, "lora_alpha", 64)),
        lora_dropout=0.05,
        target_modules=["q_proj", "k_proj", "v_proj", "o_proj", "gate_proj", "up_proj", "down_proj"],
    )
    model = get_peft_model(model, lora)

    ds = load_dataset("json", data_files=mix_path, split="train")

    def tok_fn(ex: Dict[str, Any]) -> Dict[str, Any]:
        return encode_hymt_sft_example(
            tok,
            ex["messages"][0]["content"],
            ex["messages"][1]["content"],
            max_length=512,
        )

    tok_ds = ds.map(tok_fn, remove_columns=ds.column_names)
    targs_dict = build_1p8b_training_arguments(
        ckpt_dir,
        epochs=args.epochs,
        lr=args.lr,
        save_steps=args.save_steps,
        save_total_limit=args.save_total_limit,
        lr_scheduler_type=str(getattr(args, "lr_scheduler_type", "cosine")),
        warmup_steps=int(getattr(args, "warmup_steps", 60)),
        weight_decay=0.01,
    )
    targs = TrainingArguments(**targs_dict)
    trainer = Trainer(
        model=model,
        args=targs,
        train_dataset=tok_ds,
        data_collator=DataCollatorForSeq2Seq(tok, pad_to_multiple_of=8),
    )
    if resume_ckpt:
        print(f"[P15 TRAIN RESUME] Resuming Trainer from {resume_ckpt}")
    trainer.train(resume_from_checkpoint=resume_ckpt)

    merged_dir = os.path.join(args.hf_out_dir, "merged")
    os.makedirs(merged_dir, exist_ok=True)
    merged = model.merge_and_unload()
    merged.save_pretrained(merged_dir)
    tok.save_pretrained(merged_dir)
    finalize_merged_hymt_hf_dir(args.base_model, merged_dir, tok=tok)
    print(f"[P15 TRAIN] Merged HF saved to {merged_dir}")

    exported: Dict[str, str] = {}
    if args.llama_cpp_bin_dir:
        exported = export_p15_gguf_tiers_atomic(
            merged_dir,
            args.gguf_out_dir,
            args.llama_cpp_bin_dir,
            args.imatrix_calib_txt,
            tiers=("Q8_0", "Q4_K_M", "IQ4_XS"),
            force=args.force,
            local_work_dir=gguf_work_dir or None,
        )
    return {"merged_dir": merged_dir, "resume_ckpt": resume_ckpt, "exported_ggufs": exported}


# ---------------------------------------------------------------------------
# Stage 9: eval_ab_1p8b (MetricX-24 + chrF++ + Danish Rule Promotion Gate)
# ---------------------------------------------------------------------------
def _char_ngrams(text: str, n: int) -> Counter:
    s = text.strip()
    if len(s) < n:
        return Counter()
    return Counter(s[i : i + n] for i in range(len(s) - n + 1))


def _word_ngrams(text: str, n: int) -> Counter:
    tokens = re.findall(r"\w+|[^\w\s]", text.strip(), flags=re.UNICODE)
    if len(tokens) < n:
        return Counter()
    return Counter(tuple(tokens[i : i + n]) for i in range(len(tokens) - n + 1))


def compute_chrf_pp(hypotheses: Sequence[str], references: Sequence[str], beta: float = 2.0) -> float:
    """Pure-Python corpus chrF++ (char 1-6 + word 1-2 n-gram F-beta=2 on [0, 100])."""
    if not hypotheses or len(hypotheses) != len(references):
        return 0.0
    beta_sq = beta * beta
    f_scores: List[float] = []
    # Character orders 1..6 + word orders 1..2
    orders: List[Tuple[str, int]] = [("char", n) for n in range(1, 7)] + [("word", n) for n in range(1, 3)]
    for kind, n in orders:
        tp = 0
        hyp_tot = 0
        ref_tot = 0
        for h, r in zip(hypotheses, references):
            h_ng = _char_ngrams(h, n) if kind == "char" else _word_ngrams(h, n)
            r_ng = _char_ngrams(r, n) if kind == "char" else _word_ngrams(r, n)
            hyp_tot += sum(h_ng.values())
            ref_tot += sum(r_ng.values())
            for k, v in h_ng.items():
                if k in r_ng:
                    tp += min(v, r_ng[k])
        if hyp_tot == 0 and ref_tot == 0:
            continue
        if tp == 0 or hyp_tot == 0 or ref_tot == 0:
            f_scores.append(0.0)
            continue
        prec = tp / hyp_tot
        rec = tp / ref_tot
        denom = beta_sq * prec + rec
        f_scores.append(((1.0 + beta_sq) * prec * rec / denom) if denom > 0 else 0.0)
    return round(100.0 * sum(f_scores) / len(f_scores), 4) if f_scores else 0.0


def _default_gguf_translate_batch(
    prompts: Sequence[str],
    gguf_path: str,
    llama_cpp_bin_dir: str,
    *,
    threads: int = 8,
    ngl: int = 99,
) -> List[str]:
    if not prompts:
        return []
    if not os.path.isfile(gguf_path):
        raise FileNotFoundError(f"GGUF file not found: {gguf_path}")

    server_bin = os.path.join(llama_cpp_bin_dir, "llama-server")
    if not os.path.exists(server_bin) and os.path.exists(server_bin + ".exe"):
        server_bin += ".exe"

    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        port = int(s.getsockname()[1])

    tmp_log = tempfile.NamedTemporaryFile(prefix="p15_llama_srv_", suffix=".log", delete=False)
    err_log_path = tmp_log.name
    tmp_log.close()
    err_writer = open(err_log_path, "wb")
    proc: Optional[subprocess.Popen[Any]] = None
    try:
        proc = subprocess.Popen(
            [
                server_bin,
                "-m",
                gguf_path,
                "-c",
                "2048",
                "-ngl",
                str(ngl),
                "-t",
                str(threads),
                "--host",
                "127.0.0.1",
                "--port",
                str(port),
            ],
            stdout=subprocess.DEVNULL,
            stderr=err_writer,
        )
        health_url = f"http://127.0.0.1:{port}/health"
        deadline = time.time() + 120.0
        while time.time() < deadline:
            if proc.poll() is not None:
                err_writer.flush()
                try:
                    with open(err_log_path, "rb") as rf:
                        err_txt = rf.read().decode("utf-8", errors="ignore")
                except OSError:
                    err_txt = ""
                raise RuntimeError(
                    f"llama-server exited early during eval_ab_1p8b ({proc.returncode}): {err_txt[:600]}"
                )
            try:
                with urllib.request.urlopen(health_url, timeout=2.0) as r:
                    if r.status == 200:
                        break
            except Exception:
                time.sleep(0.5)
        else:
            raise TimeoutError("Timed out waiting for llama-server /health during eval_ab_1p8b")
        outs: List[str] = []
        comp_url = f"http://127.0.0.1:{port}/completion"
        for user_msg in prompts:
            full_p = f"{HY_USER_TOKEN}{user_msg}{HY_ASSISTANT_TOKEN}"
            req = urllib.request.Request(
                comp_url,
                data=json.dumps(
                    {
                        "prompt": full_p,
                        "n_predict": 256,
                        "temperature": 0.0,
                        "repeat_penalty": 1.05,
                        "stop": ["<｜hy_End｜>", HY_EOS_TOKEN],
                    }
                ).encode("utf-8"),
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            with urllib.request.urlopen(req, timeout=60.0) as resp:
                txt = json.loads(resp.read().decode("utf-8")).get("content", "")
            for tok_sp in (HY_EOS_TOKEN, "<｜hy_End｜>", HY_ASSISTANT_TOKEN):
                txt = txt.replace(tok_sp, "")
            outs.append(txt.strip())
        return outs
    finally:
        if proc is not None:
            proc.terminate()
            try:
                proc.wait(timeout=10)
            except Exception:
                proc.kill()
                try:
                    proc.wait(timeout=5)
                except Exception:
                    pass
        try:
            err_writer.close()
        except OSError:
            pass
        try:
            os.remove(err_log_path)
        except OSError:
            pass


def stage_eval_ab_1p8b(
    args: argparse.Namespace,
    *,
    translate_fn: Optional[Callable[[Sequence[str], str], List[str]]] = None,
    metricx_score_fn: Optional[Callable[[Sequence[Tuple[str, str, Optional[str]]]], List[float]]] = None,
) -> Dict[str, Any]:
    clean_eval, _ = load_resumable_jsonl(args.eval_clean_jsonl, repair_primary=False)
    p11_eval, _ = load_resumable_jsonl(args.eval_p11_jsonl, repair_primary=False)
    p12_eval, _ = load_resumable_jsonl(args.eval_p12_jsonl, repair_primary=False)

    if metricx_score_fn is None:
        scorer = MetricX24Scorer(
            model_name=args.metricx_model,
            batch_size=args.metricx_batch_size,
            tokenizer_name=getattr(args, "metricx_tokenizer", METRICX_TOKENIZER_ID),
        )
        mx_fn = scorer.score_batch
    else:
        mx_fn = metricx_score_fn

    t_fn = translate_fn or (
        lambda ps, gpath: _default_gguf_translate_batch(ps, gpath, args.llama_cpp_bin_dir)
    )

    tiers = [t.strip() for t in args.eval_tiers.split(",") if t.strip()]

    def eval_single_gguf(gguf_path: str) -> Dict[str, Any]:
        suite_metrics: Dict[str, Dict[str, Any]] = {}
        suites = [
            ("clean", clean_eval, False),
            ("p11_coral", p11_eval, True),
            ("p12_wild", p12_eval, True),
        ]
        all_rule_pass: List[bool] = []

        for s_name, rows, use_noisy in suites:
            if not rows:
                suite_metrics[s_name] = {"n": 0, "metricx_err": 0.0, "chrf_pp": 100.0, "rule_pass_rate": 1.0}
                continue
            prompts: List[str] = []
            clean_srcs: List[str] = []
            refs: List[Optional[str]] = []
            tlangs: List[str] = []
            for r in rows:
                tlang = normalize_target_lang(r.get("target_lang", "中文"))
                clean_s = (r.get("clean_src") or r.get("ref_text") or "").strip()
                input_s = (r.get("noisy_src") or clean_s).strip() if use_noisy else clean_s
                prompts.append(target_lang_prefix(tlang) + input_s)
                clean_srcs.append(clean_s)
                refs.append((r.get("gold_translation") or r.get("reference") or "").strip() or None)
                tlangs.append(tlang)

            hyps = t_fn(prompts, gguf_path)
            # CRITICAL: Feed ONLY clean_src (never noisy_src!) as source to MetricX-24
            mx_triples = [(cs, hyp, rf) for cs, hyp, rf in zip(clean_srcs, hyps, refs)]
            mx_scores = mx_fn(mx_triples)
            mean_mx = round(sum(mx_scores) / max(1, len(mx_scores)), 4)

            ref_pairs = [(hyp, rf) for hyp, rf in zip(hyps, refs) if rf]
            chrf = compute_chrf_pp([h for h, _ in ref_pairs], [rf for _, rf in ref_pairs]) if ref_pairs else None

            rule_flags = [
                validate_trans_rubric_and_danish_rules(cs, hyp, tl)
                for cs, hyp, tl in zip(clean_srcs, hyps, tlangs)
            ]
            if s_name in ("p11_coral", "p12_wild"):
                all_rule_pass.extend(rule_flags)
            rule_rate = round(sum(1 for f in rule_flags if f) / max(1, len(rule_flags)), 4)
            suite_metrics[s_name] = {
                "n": len(rows),
                "metricx_err": mean_mx,
                "chrf_pp": chrf,
                "rule_pass_rate": rule_rate,
            }

        overall_rule_rate = round(
            sum(1 for f in all_rule_pass if f) / max(1, len(all_rule_pass)), 4
        ) if all_rule_pass else 1.0
        return {"suites": suite_metrics, "overall_noisy_rule_pass_rate": overall_rule_rate}

    tier_results: Dict[str, Any] = {}
    all_tiers_promote = bool(tiers)

    for tier in tiers:
        base_gguf = os.path.join(args.baseline_gguf_dir, f"Hy-MT3-1.8B-DKApp-{tier}.gguf")
        cand_gguf = os.path.join(args.gguf_out_dir, f"Hy-MT3-1.8B-DKApp-{tier}.gguf")
        b_res = eval_single_gguf(base_gguf)
        c_res = eval_single_gguf(cand_gguf)

        d_clean_mx = round(c_res["suites"]["clean"]["metricx_err"] - b_res["suites"]["clean"]["metricx_err"], 4)
        d_p11_mx = round(c_res["suites"]["p11_coral"]["metricx_err"] - b_res["suites"]["p11_coral"]["metricx_err"], 4)
        d_p12_mx = round(c_res["suites"]["p12_wild"]["metricx_err"] - b_res["suites"]["p12_wild"]["metricx_err"], 4)

        b_chrf = b_res["suites"]["clean"]["chrf_pp"]
        c_chrf = c_res["suites"]["clean"]["chrf_pp"]
        d_clean_chrf = round(c_chrf - b_chrf, 4) if (b_chrf is not None and c_chrf is not None) else 0.0

        p11_ok = (c_res["suites"]["p11_coral"]["n"] == 0) or (d_p11_mx <= -args.min_noisy_improve)
        p12_ok = (c_res["suites"]["p12_wild"]["n"] == 0) or (d_p12_mx <= -args.min_noisy_improve)
        clean_ok = (d_clean_mx <= args.max_clean_mx_regress) and (d_clean_chrf >= -args.max_clean_chrf_drop)
        rules_ok = c_res["overall_noisy_rule_pass_rate"] >= 1.0 - 1e-6

        tier_pass = p11_ok and p12_ok and clean_ok and rules_ok
        if not tier_pass:
            all_tiers_promote = False
        tier_results[tier] = {
            "baseline": b_res,
            "candidate": c_res,
            "deltas": {
                "clean_metricx_delta": d_clean_mx,
                "clean_chrf_delta": d_clean_chrf,
                "p11_metricx_delta": d_p11_mx,
                "p12_metricx_delta": d_p12_mx,
            },
            "checks": {"p11_ok": p11_ok, "p12_ok": p12_ok, "clean_ok": clean_ok, "rules_ok": rules_ok},
            "tier_promote": tier_pass,
        }

    report = {"tiers": tier_results, "PROMOTE": all_tiers_promote}
    report_path = args.eval_report_json or os.path.join(args.gguf_out_dir, "a100_p15_eval_ab_report.json")
    atomic_write_json(report_path, report, write_sha256=True)
    print(f"[P15 eval_ab_1p8b GATE] PROMOTE={all_tiers_promote} -> {report_path}")
    return report


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="DKApp P15 G4+A100 Hy-MT3-1.8B distillation pipeline.")
    parser.add_argument(
        "--stage",
        required=True,
        choices=[
            "prepare_corpora",
            "a100_harvest_p11",
            "g4_teacher_hymt3_30b",
            "g4_teacher_zh",
            "a100_teacher_da_en",
            "qe_mbr_filter",
            "a100_build_mix",
            "a100_train_1p8b",
            "eval_ab_1p8b",
        ],
    )
    parser.add_argument("--sync-root", default=DEFAULT_SYNC_ROOT)
    parser.add_argument("--writer-id", default="a100")
    parser.add_argument("--allow-cross-writer-takeover", action="store_true")
    parser.add_argument("--extra-done-jsonl", action="append", default=[])
    parser.add_argument("--flush-every-rows", type=int, default=50)
    parser.add_argument("--flush-every-sec", type=float, default=30.0)
    parser.add_argument("--force", action="store_true")
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--limit", type=int, default=0)

    # Corpus prep & OCR
    parser.add_argument("--db-path", default="dkapp_p6_lexicon/dk_lexicon_full_p14.db")
    parser.add_argument("--min-ocr-pairs", type=int, default=2400)
    parser.add_argument("--min-clean-train", type=int, default=500)
    parser.add_argument("--min-speech-train", type=int, default=50)
    parser.add_argument("--max-clean-per-dir", type=int, default=12000)
    parser.add_argument("--max-speech-clips", type=int, default=15000)
    parser.add_argument("--unlabeled-audio-dir", default="")
    parser.add_argument("--audio-out-dir", default="")
    parser.add_argument("--ocr-pairs-jsonl", default=None)
    parser.add_argument("--eval-clean-jsonl", default="p15_eval_clean.jsonl")
    parser.add_argument("--eval-p11-jsonl", default="p15_eval_p11_coral.jsonl")
    parser.add_argument("--eval-p12-jsonl", default="p15_eval_p12_wild.jsonl")
    parser.add_argument("--eval-clean-size", type=int, default=200)
    parser.add_argument("--eval-p11-size", type=int, default=150)
    parser.add_argument("--eval-p12-size", type=int, default=150)

    # Harvest P11
    parser.add_argument("--p11-dir", default="asr_pianissimo_da_int8")
    parser.add_argument("--audio-manifest-jsonl", default="p15_audio_manifest.jsonl")
    parser.add_argument("--noisy-jsonl", default=None)
    parser.add_argument("--asr-workers", type=int, default=0)
    parser.add_argument("--asr-batch-size", type=int, default=8)
    parser.add_argument("--max-asr-clip-sec", type=float, default=35.0)

    # Teachers
    parser.add_argument("--endpoint", default="http://127.0.0.1:8000")
    parser.add_argument("--a100-endpoint", default="http://127.0.0.1:8001")
    parser.add_argument("--g4-hymt-model", default="tencent/Hy-MT3-30B-A3B")
    parser.add_argument("--hymt3-backend", choices=["vllm", "transformers"], default="vllm")
    parser.add_argument("--g4-zh-model", default="Qwen/Qwen3.8-27B")
    parser.add_argument("--a100-teacher-model", default="google/gemma-4-26B-A4B-it")
    parser.add_argument("--teacher-backend", choices=["vllm", "transformers"], default="vllm")
    parser.add_argument("--workers", type=int, default=16)

    # Candidate / Gold / Mix paths
    parser.add_argument("--hymt3-cand-jsonl", default=None)
    parser.add_argument("--zh-gold-jsonl", default=None)
    parser.add_argument("--da-en-gold-jsonl", default=None)
    parser.add_argument("--mbr-gold-jsonl", default=None)
    parser.add_argument("--clean-parallel-jsonl", default="p15_clean_parallel.jsonl")
    parser.add_argument("--mix-jsonl", default=None)
    parser.add_argument("--total-samples", type=int, default=60000)
    parser.add_argument("--clean-ratio", type=float, default=0.60)
    parser.add_argument("--asr-ratio", type=float, default=0.30)
    parser.add_argument("--max-asr-cer", type=float, default=0.35)
    parser.add_argument("--min-asr-len-ratio", type=float, default=0.68)
    parser.add_argument("--max-asr-len-ratio", type=float, default=1.42)
    parser.add_argument("--max-asr-mix-metricx", type=float, default=2.2)
    parser.add_argument("--max-ocr-repeat", type=int, default=3)
    parser.add_argument("--allow-empty-noisy", action="store_true")

    # MetricX-24 Apache 2.0 Judge
    parser.add_argument("--metricx-model", default=METRICX_MODEL_ID)
    parser.add_argument("--metricx-tokenizer", default=METRICX_TOKENIZER_ID)
    parser.add_argument("--metricx-batch-size", type=int, default=16)
    parser.add_argument("--max-metricx", type=float, default=3.0)
    parser.add_argument("--max-ocr-metricx", type=float, default=None)
    parser.add_argument("--min-ocr-mbr-unique-ids", type=int, default=2200)
    parser.add_argument("--max-ocr-backfill-metricx", type=float, default=16.0)
    parser.add_argument("--min-asr-mbr-rows", type=int, default=6000)
    parser.add_argument("--min-keep-rate", type=float, default=0.05)

    # Training & Export
    parser.add_argument("--base-model", default="tencent/Hy-MT3-1.8B")
    parser.add_argument("--hf-out-dir", default="p15_1p8b_out")
    parser.add_argument("--checkpoint-dir", default="")
    parser.add_argument("--gguf-out-dir", default="p15_gguf_out")
    parser.add_argument("--gguf-work-dir", default="")
    parser.add_argument("--llama-cpp-bin-dir", default="")
    parser.add_argument("--imatrix-calib-txt", default="")
    parser.add_argument("--epochs", type=int, default=2)
    parser.add_argument("--lr", type=float, default=1.5e-4)
    parser.add_argument("--lora-r", type=int, default=32)
    parser.add_argument("--lora-alpha", type=int, default=64)
    parser.add_argument("--warmup-steps", type=int, default=60)
    parser.add_argument("--lr-scheduler-type", default="cosine")
    parser.add_argument("--save-steps", type=int, default=100)
    parser.add_argument("--save-total-limit", type=int, default=2)

    # Eval gate
    parser.add_argument("--baseline-gguf-dir", default="p8_baseline_gguf")
    parser.add_argument("--eval-tiers", default="Q8_0,Q4_K_M")
    parser.add_argument("--min-noisy-improve", type=float, default=0.30)
    parser.add_argument("--max-clean-mx-regress", type=float, default=0.10)
    parser.add_argument("--max-clean-chrf-drop", type=float, default=0.30)
    parser.add_argument("--eval-report-json", default="")
    return parser


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = build_arg_parser()
    args = _populate_default_paths(parser.parse_args(argv))

    dispatch = {
        "prepare_corpora": stage_prepare_corpora,
        "a100_harvest_p11": stage_a100_harvest_p11,
        "g4_teacher_hymt3_30b": stage_g4_teacher_hymt3_30b,
        "g4_teacher_zh": stage_g4_teacher_zh,
        "a100_teacher_da_en": stage_a100_teacher_da_en,
        "qe_mbr_filter": stage_qe_mbr_filter,
        "a100_build_mix": stage_a100_build_mix,
        "a100_train_1p8b": stage_a100_train_and_export,
        "eval_ab_1p8b": stage_eval_ab_1p8b,
    }
    dispatch[args.stage](args)
    return 0


if __name__ == "__main__":
    sys.exit(main())
