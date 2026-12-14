#!/usr/bin/env python3
"""
DKApp Milestone P16 shared utilities, on-device Xiaomi-OCR-0 contract mirrors,
64-bit DCT perceptual hash leakage gate, P12 ROI + Danish lexicon snapper mirrors,
dedicated P16 llama.cpp MTMD builder, and G4 dual-backend vision session.

Strictly isolated from P14/P15 (`dkapp_p14_p15_sync`) and Android source code.
"""

from __future__ import annotations

import base64
import gzip
import hashlib
import io
import json
import math
import os
import re
import shutil
import sqlite3
import subprocess
import sys
import tarfile
import unicodedata
import urllib.error
import urllib.request
from dataclasses import dataclass
from typing import Any, Callable, Dict, Iterable, List, Mapping, Optional, Sequence, Set, Tuple

import numpy as np
from PIL import Image, ImageOps

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if SCRIPT_DIR not in sys.path:
    sys.path.insert(0, SCRIPT_DIR)

import p14_p15_drive_sync as ds

# ---------------------------------------------------------------------------
# Strict Isolation & On-Device Constants
# ---------------------------------------------------------------------------

DEFAULT_P16_SYNC_ROOT = "/content/drive/MyDrive/dkapp_p16_ocr_real"
DEFAULT_P12_RETEST_SCRIPT = "/content/drive/MyDrive/dkapp_p12_ocr/colab_p12_xiaomi_retest.py"
DEFAULT_P14_READONLY_SYNC_ROOT = "/content/drive/MyDrive/dkapp_p14_p15_sync"

FORBIDDEN_WRITE_DIR_NAMES = frozenset({"dkapp_p14_p15_sync", "dkapp_p12_ocr"})

XIAOMI_OCR_MODEL_ID = "xiaomi-research/Xiaomi-OCR-0"
XIAOMI_OCR_GGUF_BASE_REPO = "prithivMLmods/Xiaomi-OCR-0-GGUF"
XIAOMI_OCR_USER_PROMPT = "Extract the text in the image."

DEFAULT_FULL_MAX_EDGE = 1008
DEFAULT_ROI_MAX_EDGE = 896
PATCH_ALIGN = 28
DEFAULT_N_CTX = 3072
DEFAULT_IMAGE_MAX_TOKENS = 1024
DEFAULT_FULL_MAX_TOKENS = 896
DEFAULT_ROI_MAX_TOKENS = 192

P16_DELIVERABLE_MAIN_Q5 = "Xiaomi-OCR-0-DKApp-P16.Q5_K_M.gguf"
P16_DELIVERABLE_MMPROJ_Q8 = "Xiaomi-OCR-0-DKApp-P16.mmproj-q8_0.gguf"
P16_DELIVERABLE_MMPROJ_BF16 = "Xiaomi-OCR-0-DKApp-P16.mmproj-bf16.gguf"

P12_BASE_MAIN_Q5 = "Xiaomi-OCR-0.Q5_K_M.gguf"
P12_BASE_MMPROJ_Q8 = "Xiaomi-OCR-0.mmproj-q8_0.gguf"
P12_BASE_MMPROJ_BF16 = "Xiaomi-OCR-0.mmproj-bf16.gguf"


def assert_p16_isolated_sync_root(sync_root: str) -> str:
    """Rejects writing into P14/P15 or P12 Drive folders."""
    raw = (sync_root or "").strip()
    if not raw:
        raise ValueError("P16 sync_root must not be empty")
    norm = os.path.abspath(raw).replace("\\", "/")
    parts = [p.lower() for p in re.split(r"[\\/]+", raw.strip()) if p]
    abs_parts = [p.lower() for p in norm.split("/") if p]
    for seg in set(parts + abs_parts):
        if seg in FORBIDDEN_WRITE_DIR_NAMES:
            raise ValueError(
                f"ISOLATION VIOLATION: P16 must NEVER write to forbidden directory '{seg}' "
                f"(got sync_root={sync_root!r}); use MyDrive/dkapp_p16_ocr_real/."
            )
    return raw


# ---------------------------------------------------------------------------
# Exact On-Device Xiaomi-OCR-0 Prompt, Resize, Cleaning & Loop Detection
# ---------------------------------------------------------------------------

def build_xiaomi_mtmd_prompt(marker: str = "<__media__>") -> str:
    """Matches core-mt/src/main/cpp/llama_mtmd_jni.cpp lines 320-322 byte-for-byte."""
    return (
        "<|im_start|>user\n"
        f"{marker}{XIAOMI_OCR_USER_PROMPT}<|im_end|>\n"
        "<|im_start|>assistant\n<think>\n\n</think>\n\n"
    )


def build_xiaomi_hf_train_prefix() -> str:
    """HF chat template prefix matching llama_mtmd_jni.cpp non-thinking OCR decoding."""
    return build_xiaomi_mtmd_prompt(marker="<|vision_start|><|image_pad|><|vision_end|>")


def align_to_patch_multiple(value: int, multiple: int = PATCH_ALIGN, max_bound: int = DEFAULT_FULL_MAX_EDGE) -> int:
    """Matches EdgeMicroTextRoiDetector.alignToPatchMultiple exactly."""
    step = max(1, int(multiple))
    min_size = min(step * 2, max_bound)
    rounded = ((int(value) + step // 2) // step) * step
    capped_max = max(min_size, (max_bound // step) * step)
    return max(min_size, min(capped_max, rounded))


def open_upright_rgb(img_or_path: Any) -> Image.Image:
    if isinstance(img_or_path, Image.Image):
        img = img_or_path
    else:
        with Image.open(img_or_path) as opened:
            img = ImageOps.exif_transpose(opened)
            return img.convert("RGB")
    transposed = ImageOps.exif_transpose(img)
    return transposed.convert("RGB")


def resize_for_xiaomi_ocr(
    img_or_path: Any,
    max_long_edge: int = DEFAULT_FULL_MAX_EDGE,
    align: int = PATCH_ALIGN,
) -> Image.Image:
    """EXIF-upright RGB resize aligned to 28px ViT patch multiples (<=1008px)."""
    img = open_upright_rgb(img_or_path)
    w, h = img.size
    w = max(1, w)
    h = max(1, h)
    long_side = max(w, h)
    scale = (float(max_long_edge) / float(long_side)) if long_side > max_long_edge else 1.0
    target_w = align_to_patch_multiple(int(round(w * scale)), align, max_long_edge)
    target_h = align_to_patch_multiple(int(round(h * scale)), align, max_long_edge)
    if (w, h) == (target_w, target_h):
        return img
    resample = Image.Resampling.BICUBIC if hasattr(Image, "Resampling") else Image.BICUBIC
    return img.resize((target_w, target_h), resample=resample)


_THINK_BLOCK_RE = re.compile(r"<think>[\s\S]*?</think>", re.IGNORECASE)
_DANISH_HYPHEN_WRAP_RE = re.compile(r"([a-zæøåA-ZÆØÅ])-\s*\n\s*([a-zæøåA-ZÆØÅ])")
_OTSL_LOOP_TAIL_RE = re.compile(
    r"(?:>?\s*(?:</?(?:fcel|ecel|lcel|ucel|xcel|ched|rhed|srow|otsl)>|<nl>|><)){4,}(?:\s*<[^>]*>|\s*<[a-z]{0,6}|\s*>)?\s*$",
    re.IGNORECASE,
)
_OTSL_CELL_TAG_RE = re.compile(r"</?(?:fcel|ecel|lcel|ucel|xcel|ched|rhed|srow|otsl)>", re.IGNORECASE)
_OTSL_NL_RE = re.compile(r"<nl>", re.IGNORECASE)
_OTSL_GLUED_GT_BEFORE_LT_NUM_RE = re.compile(r"(?<=[A-Za-zÆØÅæøå])>(?=<\s*\d)")
_OTSL_STRAY_GTLT_RE = re.compile(r"><(?!\s*\d)")
_MULTI_HSPACE_RE = re.compile(r"[ \t]{2,}")
_CODE_FENCE_RE = re.compile(r"^\s*```[a-zA-Z0-9_-]*\s*|\s*```\s*$")
_MD_HEADING_RE = re.compile(r"^\s{0,3}#{1,6}\s+", re.MULTILINE)
_MD_BOLD_RE = re.compile(r"(\*\*|__)(.+?)\1", re.DOTALL)
_HTML_BR_RE = re.compile(r"<br\s*/?>|</p>|</div>|</tr>", re.IGNORECASE)
_HTML_TAG_RE = re.compile(r"</?(?:p|div|span|table|thead|tbody|tr|td|th|b|strong|i|em|u|ul|ol|li|sup|sub)[^>]*>", re.IGNORECASE)
_MD_TABLE_SEP_RE = re.compile(r"^\s*\|?(?:\s*:?-{2,}:?\s*\|)+\s*:?-{0,}:?\s*$")


def strip_otsl_artifacts(text: str) -> str:
    """Strip Xiaomi-OCR-0 OTSL loop tails and stray `><` artifacts while preserving `<0,5 g`."""
    if not text:
        return ""
    s = _OTSL_LOOP_TAIL_RE.sub("", text)
    s = _OTSL_NL_RE.sub("\n", s)
    s = _OTSL_CELL_TAG_RE.sub(" ", s)
    s = _OTSL_GLUED_GT_BEFORE_LT_NUM_RE.sub(" ", s)
    s = _OTSL_STRAY_GTLT_RE.sub(" ", s)
    lines = [_MULTI_HSPACE_RE.sub(" ", ln).strip() for ln in s.split("\n")]
    while lines and not lines[0]:
        lines.pop(0)
    while lines and not lines[-1]:
        lines.pop()
    return "\n".join(lines)


def clean_vlm_ocr_text(raw: str) -> str:
    """1:1 mirror of XiaomiOcrEngine.cleanVlmOcrText plus Gemma channel tag stripping."""
    if not raw:
        return ""
    s = ds.strip_thinking_tags(raw)
    s = s.replace("\r\n", "\n").replace("\r", "\n")
    s = _THINK_BLOCK_RE.sub("", s)
    open_idx = s.lower().find("<think>")
    if open_idx >= 0:
        s = s[:open_idx]
    s = re.sub(r"</think>", "", s, flags=re.IGNORECASE)
    for tok in ("<|im_end|>", "<|im_start|>assistant", "<|im_start|>user", "<|endoftext|>", "<eos>"):
        s = s.replace(tok, "")
    s = _DANISH_HYPHEN_WRAP_RE.sub(lambda m: m.group(1) + m.group(2), s)
    return strip_otsl_artifacts(s)


def strip_teacher_markdown(raw: str) -> str:
    """Converts teacher Markdown/HTML formatting into plain text aligned with Xiaomi-OCR-0."""
    s = clean_vlm_ocr_text(raw)
    if not s:
        return ""
    s = _CODE_FENCE_RE.sub("", s)
    s = _HTML_BR_RE.sub("\n", s)
    s = _HTML_TAG_RE.sub(" ", s)
    s = _MD_HEADING_RE.sub("", s)
    s = _MD_BOLD_RE.sub(lambda m: m.group(2), s)
    # Convert markdown tables into plain text rows while preserving columns with spaces
    out_lines: List[str] = []
    for ln in s.split("\n"):
        if _MD_TABLE_SEP_RE.match(ln):
            continue
        stripped = ln.strip()
        if "|" in stripped and stripped.count("|") >= 2:
            cells = [c.strip() for c in stripped.strip("|").split("|")]
            joined = " ".join(c for c in cells if c)
            if joined:
                out_lines.append(joined)
        else:
            out_lines.append(ln.rstrip())
    return clean_vlm_ocr_text("\n".join(out_lines))


def trim_repetitive_token_tail(
    tokens: Sequence[int],
    min_n: int = 4,
    max_n: int = 24,
    min_repeats: int = 6,
    max_single_repeat: int = 16,
) -> int:
    """1:1 mirror of XiaomiOcrEngine.trimRepetitiveNgramTail & llama_mtmd_jni.cpp."""
    total = len(tokens)
    if total >= max_single_repeat >= 2:
        last = tokens[-1]
        if all(tokens[i] == last for i in range(total - max_single_repeat, total)):
            return total - (max_single_repeat - 1)
    if min_repeats < 2 or min_n < 1:
        return total
    upper_w = min(max_n, total // min_repeats)
    for w in range(min_n, upper_w + 1):
        base = total - w * min_repeats
        if all(
            tokens[base + k] == tokens[base + r * w + k]
            for r in range(1, min_repeats)
            for k in range(w)
        ):
            return total - w * (min_repeats - 1)
    return total


def detect_repetition_loop(
    text: str,
    min_n: int = 4,
    max_n: int = 24,
    min_repeats: int = 6,
    max_single_repeat: int = 16,
) -> bool:
    """Detects character/word-level runaway loops in OCR output."""
    if not text:
        return False
    # Char-level check (catches repeated glyphs like 'PPPPPPPPPPPPPPPP' or 4-char blocks)
    non_ws = re.sub(r"\s+", "", text)
    if len(non_ws) >= max_single_repeat:
        char_ords = [ord(c) for c in non_ws]
        if trim_repetitive_token_tail(char_ords, min_n=min_n, max_n=max_n, min_repeats=min_repeats, max_single_repeat=max_single_repeat) < len(char_ords):
            return True
    # Word-token-level check (catches repeated lines/tokens)
    words = text.split()
    if len(words) >= min_n * min_repeats:
        vocab: Dict[str, int] = {}
        w_ids = [vocab.setdefault(w, len(vocab)) for w in words]
        if trim_repetitive_token_tail(w_ids, min_n=min_n, max_n=max_n, min_repeats=min_repeats, max_single_repeat=max_single_repeat) < len(w_ids):
            return True
    return False


# ---------------------------------------------------------------------------
# Pure PIL + NumPy 64-bit DCT Perceptual Hash & Leakage Gate
# ---------------------------------------------------------------------------

def _dct_matrix_1d(n: int) -> np.ndarray:
    k = np.arange(n, dtype=np.float64)[:, None]
    i = np.arange(n, dtype=np.float64)[None, :]
    alpha = np.sqrt(2.0 / n) * np.ones((n, 1), dtype=np.float64)
    alpha[0, 0] = np.sqrt(1.0 / n)
    return alpha * np.cos(math.pi * (2.0 * i + 1.0) * k / (2.0 * n))


_DCT32 = _dct_matrix_1d(32)


def compute_phash64(img_or_path: Any) -> str:
    """Deterministic 64-bit low-frequency AC DCT pHash using pure PIL + NumPy."""
    img = open_upright_rgb(img_or_path).convert("L")
    resample = Image.Resampling.BILINEAR if hasattr(Image, "Resampling") else Image.BILINEAR
    arr = np.asarray(img.resize((32, 32), resample=resample), dtype=np.float64)
    dct = _DCT32 @ arr @ _DCT32.T
    low = dct[1:9, 1:9].reshape(64)
    med = float(np.median(low))
    bits = low > med
    val = 0
    for b in bits:
        val = (val << 1) | int(bool(b))
    return f"{val:016x}"


def phash_hamming_distance(h1: str, h2: str) -> int:
    return (int(h1, 16) ^ int(h2, 16)).bit_count()


def assert_zero_eval_leakage(
    train_hashes: Mapping[str, str],
    eval_hashes: Mapping[str, str],
    max_hamming: int = 10,
) -> Dict[str, Any]:
    """Hard gate verifying zero near-duplicates (hamming <= max_hamming) between train and eval."""
    eval_items = [(eid, int(eh, 16)) for eid, eh in eval_hashes.items() if eh]
    collisions: List[Dict[str, Any]] = []
    min_dist = 64
    for tid, th_str in train_hashes.items():
        if not th_str:
            continue
        th = int(th_str, 16)
        for eid, eh in eval_items:
            dist = (th ^ eh).bit_count()
            if dist < min_dist:
                min_dist = dist
            if dist <= max_hamming:
                collisions.append({"train_id": tid, "eval_id": eid, "hamming": dist})
                if len(collisions) >= 10:
                    break
        if len(collisions) >= 10:
            break
    if collisions:
        raise RuntimeError(
            f"EVAL LEAKAGE DETECTED ({len(collisions)} collisions <= {max_hamming} bits): {collisions[:5]}"
        )
    return {
        "train_checked": len(train_hashes),
        "eval_checked": len(eval_items),
        "max_allowed_hamming": max_hamming,
        "min_observed_hamming": min_dist if eval_items and train_hashes else 64,
        "collisions": 0,
    }


# ---------------------------------------------------------------------------
# OCR Evaluation Metrics
# ---------------------------------------------------------------------------

def normalize_ocr_for_eval(text: str, collapse_ws: bool = True) -> str:
    s = unicodedata.normalize("NFC", text or "").replace("\r\n", "\n").replace("\r", "\n")
    if collapse_ws:
        s = re.sub(r"\s+", " ", s).strip()
    else:
        s = "\n".join(ln.strip() for ln in s.split("\n") if ln.strip())
    return s


def levenshtein_distance(a: str, b: str) -> int:
    if a == b:
        return 0
    if not a:
        return len(b)
    if not b:
        return len(a)
    if len(a) < len(b):
        a, b = b, a
    prev = list(range(len(b) + 1))
    for i, ca in enumerate(a, start=1):
        curr = [i]
        for j, cb in enumerate(b, start=1):
            cost = 0 if ca == cb else 1
            curr.append(min(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost))
        prev = curr
    return prev[-1]


def normalized_cer(pred: str, gt: str, collapse_ws: bool = True) -> float:
    p = normalize_ocr_for_eval(pred, collapse_ws=collapse_ws)
    g = normalize_ocr_for_eval(gt, collapse_ws=collapse_ws)
    if not g:
        return 0.0 if not p else 1.0
    return float(levenshtein_distance(p, g)) / float(len(g))


def extract_danish_aeoa_words(text: str) -> List[str]:
    words = re.findall(r"[A-Za-zÆØÅæøå]+", unicodedata.normalize("NFC", text or ""))
    seen: Set[str] = set()
    out: List[str] = []
    for w in words:
        if any(ch in w for ch in "æøåÆØÅ"):
            low = w.lower()
            if low not in seen:
                seen.add(low)
                out.append(low)
    return out


def extract_hard_target_terms(text: str, max_terms: int = 12) -> List[str]:
    norm = unicodedata.normalize("NFC", text or "")
    candidates = re.findall(r"[A-Za-zÆØÅæøå0-9@._/%:-]{3,}", norm)
    seen: Set[str] = set()
    out: List[str] = []
    # Prioritize Danish diacritic words, numbers/prices, emails, and longer content words
    scored: List[Tuple[int, str]] = []
    for tok in candidates:
        t = tok.strip(".,;:()[]{}\"'")
        if len(t) < 3:
            continue
        score = 0
        if any(c in t for c in "æøåÆØÅ"):
            score += 4
        if any(c.isdigit() for c in t):
            score += 3
        if "@" in t or "kr" in t.lower() or "kl." in t.lower() or "uge" in t.lower():
            score += 3
        if len(t) >= 7:
            score += 2
        scored.append((score, t))
    scored.sort(key=lambda x: (-x[0], -len(x[1]), x[1].lower()))
    for _, t in scored:
        key = t.lower()
        if key not in seen:
            seen.add(key)
            out.append(t)
            if len(out) >= max_terms:
                break
    return out


def compute_hard_term_recall(pred: str, terms: Sequence[str]) -> float:
    if not terms:
        return 1.0
    p_low = unicodedata.normalize("NFC", pred or "").lower()
    hits = sum(1 for t in terms if unicodedata.normalize("NFC", str(t)).lower() in p_low)
    return float(hits) / float(len(terms))


def compute_danish_aeoa_accuracy(pred: str, aeoa_words: Sequence[str]) -> float:
    if not aeoa_words:
        return 1.0
    p_low = unicodedata.normalize("NFC", pred or "").lower()
    p_tokens = set(re.findall(r"[a-zæøå]+", p_low))
    hits = 0
    for w in aeoa_words:
        wl = unicodedata.normalize("NFC", str(w)).lower()
        if wl in p_tokens or wl in p_low:
            hits += 1
    return float(hits) / float(len(aeoa_words))


def evaluate_ocr_sample(
    pred: str,
    gt: str,
    hard_terms: Sequence[str] = (),
    aeoa_words: Sequence[str] = (),
) -> Dict[str, Any]:
    cleaned = clean_vlm_ocr_text(pred)
    looped = detect_repetition_loop(cleaned)
    cer = normalized_cer(cleaned, gt, collapse_ws=True)
    hard_recall = compute_hard_term_recall(cleaned, hard_terms)
    aeoa_acc = compute_danish_aeoa_accuracy(cleaned, aeoa_words)
    return {
        "cer": round(cer, 6),
        "hard_term_recall": round(hard_recall, 6),
        "danish_aeoa_acc": round(aeoa_acc, 6),
        "has_loop": bool(looped),
        "pred_chars": len(cleaned),
        "gt_chars": len(normalize_ocr_for_eval(gt, collapse_ws=True)),
    }


# ---------------------------------------------------------------------------
# P12 Edge Micro-Text ROI & Lexicon Snapper 1:1 Python Mirrors
# ---------------------------------------------------------------------------

def _integral_box_sum(ii: np.ndarray, y0: np.ndarray, y1: np.ndarray, x0: np.ndarray, x1: np.ndarray) -> np.ndarray:
    return ii[y1 + 1, x1 + 1] - ii[y1 + 1, x0] - ii[y0, x1 + 1] + ii[y0, x0]


def _connected_boxes(mask: np.ndarray) -> List[Tuple[int, int, int, int]]:
    h, w = mask.shape
    visited = np.zeros_like(mask, dtype=bool)
    ys, xs = np.nonzero(mask)
    boxes: List[Tuple[int, int, int, int]] = []
    for sy, sx in zip(ys.tolist(), xs.tolist()):
        if visited[sy, sx]:
            continue
        stack = [(sy, sx)]
        visited[sy, sx] = True
        min_x = max_x = sx
        min_y = max_y = sy
        while stack:
            cy, cx = stack.pop()
            if cx < min_x:
                min_x = cx
            if cx > max_x:
                max_x = cx
            if cy < min_y:
                min_y = cy
            if cy > max_y:
                max_y = cy
            if cx > 0 and mask[cy, cx - 1] and not visited[cy, cx - 1]:
                visited[cy, cx - 1] = True
                stack.append((cy, cx - 1))
            if cx + 1 < w and mask[cy, cx + 1] and not visited[cy, cx + 1]:
                visited[cy, cx + 1] = True
                stack.append((cy, cx + 1))
            if cy > 0 and mask[cy - 1, cx] and not visited[cy - 1, cx]:
                visited[cy - 1, cx] = True
                stack.append((cy - 1, cx))
            if cy + 1 < h and mask[cy + 1, cx] and not visited[cy + 1, cx]:
                visited[cy + 1, cx] = True
                stack.append((cy + 1, cx))
        boxes.append((min_x, min_y, max_x, max_y))
    return boxes


def detect_edge_micro_text_rois_py(img_or_path: Any) -> List[Dict[str, Any]]:
    """
    1:1 NumPy mirror of core-data EdgeMicroTextRoiDetector.detectMicroTextRoisFromRgb.
    Returns up to 4 normalized ROI dicts with keys: zone ('HEADER'|'FOOTER'), box_norm (l,t,r,b),
    component_count, median_bg_std.
    """
    img = open_upright_rgb(img_or_path)
    w0, h0 = img.size
    if max(w0, h0) > 1280:
        scale = 1280.0 / float(max(w0, h0))
        nw = max(64, int(round(w0 * scale)))
        nh = max(64, int(round(h0 * scale)))
        resample = Image.Resampling.BILINEAR if hasattr(Image, "Resampling") else Image.BILINEAR
        img = img.resize((nw, nh), resample=resample)
    w, h = img.size
    if w < 120 or h < 120:
        return []
    rgb = np.asarray(img, dtype=np.float64)
    r_ch = rgb[:, :, 0]
    g_ch = rgb[:, :, 1]
    b_ch = rgb[:, :, 2]
    gray = ((299 * r_ch.astype(np.int64) + 587 * g_ch.astype(np.int64) + 114 * b_ch.astype(np.int64) + 500) // 1000).astype(np.float64)

    def _ii(mat: np.ndarray) -> np.ndarray:
        out = np.zeros((h + 1, w + 1), dtype=np.float64)
        out[1:, 1:] = np.cumsum(np.cumsum(mat, axis=0), axis=1)
        return out

    ii_g = _ii(gray)
    ii_g2 = _ii(gray * gray)
    ii_r = _ii(r_ch)
    ii_gr = _ii(g_ch)
    ii_b = _ii(b_ch)

    ys = np.arange(h)[:, None]
    xs = np.arange(w)[None, :]
    gy0 = np.maximum(0, ys - 10)
    gy1 = np.minimum(h - 1, ys + 10)
    gx0 = np.maximum(0, xs - 10)
    gx1 = np.minimum(w - 1, xs + 10)
    area21 = ((gy1 - gy0 + 1) * (gx1 - gx0 + 1)).astype(np.float64)
    bg_mean = _integral_box_sum(ii_g, gy0, gy1, gx0, gx1) / area21
    bg_var = np.maximum(0.0, _integral_box_sum(ii_g2, gy0, gy1, gx0, gx1) / area21 - bg_mean * bg_mean)
    bg_std = np.sqrt(bg_var)

    mx = int(w * 0.04)
    my = int(h * 0.04)
    in_inner = np.zeros((h, w), dtype=bool)
    in_inner[my : h - my, mx : w - mx] = True
    diff = bg_mean - gray
    ink_strong = in_inner & (bg_mean > 85.0) & (diff > np.maximum(15.0, 0.50 * bg_std))
    ink_faint = in_inner & (bg_mean > 85.0) & (diff > np.maximum(6.0, 0.34 * bg_std))

    strong_boxes = _connected_boxes(ink_strong)
    norm_cands: List[Tuple[int, int, int, int, int, int, float]] = []
    for x0, y0, x1, y1 in strong_boxes:
        gw = x1 - x0 + 1
        gh = y1 - y0 + 1
        ar = gw / float(max(1, gh))
        if 16 <= gh <= 85 and 3 <= gw <= 140 and 0.12 <= ar <= 6.0:
            norm_cands.append((x0, y0, x1, y1, gw, gh, 0.5 * (y0 + y1)))

    aligned: List[Tuple[int, int, int, int, int]] = []
    for i, (x0, y0, x1, y1, _, gh, cy) in enumerate(norm_cands):
        lmin, lmax, partners = x0, x1, 0
        for ox0, _, ox1, _, _, ogh, ocy in norm_cands:
            max_h = max(gh, ogh)
            if abs(ocy - cy) <= 0.65 * max_h and abs(ogh - gh) / float(max_h) <= 0.55:
                partners += 1
                if ox0 < lmin:
                    lmin = ox0
                if ox1 > lmax:
                    lmax = ox1
        if partners >= 7 and (lmax - lmin + 1) >= w * 0.18:
            aligned.append((x0, y0, x1, y1, gh))

    if len(aligned) < 15:
        return []
    heights = sorted(b[4] for b in aligned)
    p92_idx = max(0, min(len(heights) - 1, int(round((len(heights) - 1) * 0.92))))
    p92_h = float(heights[p92_idx])
    if p92_h < 36.0:
        return []

    bx0 = min(b[0] for b in aligned)
    by0 = min(b[1] for b in aligned)
    bx1 = max(b[2] for b in aligned)
    by1 = max(b[3] for b in aligned)

    step = 2 if (bx1 - bx0 + 1) * (by1 - by0 + 1) > 120_000 else 1
    sub_mask = ~ink_strong[by0 : by1 + 1 : step, bx0 : bx1 + 1 : step]
    sub_rgb = rgb[by0 : by1 + 1 : step, bx0 : bx1 + 1 : step]
    if not np.any(sub_mask):
        return []
    med_r = float(np.median(sub_rgb[:, :, 0][sub_mask]))
    med_g = float(np.median(sub_rgb[:, :, 1][sub_mask]))
    med_b = float(np.median(sub_rgb[:, :, 2][sub_mask]))
    ref_sum = max(1.0, med_r + med_g + med_b)
    ref_cr, ref_cg, ref_cb = med_r / ref_sum, med_g / ref_sum, med_b / ref_sum
    ref_lum = max(1.0, 0.299 * med_r + 0.587 * med_g + 0.114 * med_b)

    cy0 = np.maximum(0, ys - 17)
    cy1 = np.minimum(h - 1, ys + 17)
    cx0 = np.maximum(0, xs - 17)
    cx1 = np.minimum(w - 1, xs + 17)
    area35 = ((cy1 - cy0 + 1) * (cx1 - cx0 + 1)).astype(np.float64)
    br = _integral_box_sum(ii_r, cy0, cy1, cx0, cx1) / area35
    bg = _integral_box_sum(ii_gr, cy0, cy1, cx0, cx1) / area35
    bb = _integral_box_sum(ii_b, cy0, cy1, cx0, cx1) / area35
    bsum = np.maximum(1.0, br + bg + bb)
    chrom_dist = np.sqrt((br / bsum - ref_cr) ** 2 + (bg / bsum - ref_cg) ** 2 + (bb / bsum - ref_cb) ** 2)
    lum_ratio = (0.299 * br + 0.587 * bg + 0.114 * bb) / ref_lum

    h_min_x = max(0, bx0 - 45)
    h_max_x = min(w - 1, bx1 + 45)
    zone_band = np.zeros((h, w), dtype=bool)
    if by0 - 8 >= 0:
        zone_band[: max(0, by0 - 7), h_min_x : h_max_x + 1] = True
    if by1 + 28 < h:
        zone_band[by1 + 28 :, h_min_x : h_max_x + 1] = True

    micro_mask = zone_band & ink_faint & (chrom_dist < 0.095) & (lum_ratio >= 0.40) & (lum_ratio <= 1.65)
    max_micro_h = max(5, min(int(p92_h / 2.5), 14))
    raw_micro = [
        (x0, y0, x1, y1)
        for (x0, y0, x1, y1) in _connected_boxes(micro_mask)
        if 4 <= (y1 - y0 + 1) <= max_micro_h
        and 2 <= (x1 - x0 + 1) <= 95
        and (y1 <= by0 - 8 or y0 >= by1 + 28)
        and (bx0 - 45) <= 0.5 * (x0 + x1) <= (bx1 + 45)
    ]
    paired: List[Tuple[int, int, int, int]] = []
    for i, (x0, y0, x1, y1) in enumerate(raw_micro):
        cy = 0.5 * (y0 + y1)
        has_partner = False
        for j, (ox0, oy0, ox1, oy1) in enumerate(raw_micro):
            if i == j:
                continue
            h_gap = max(0, max(x0 - ox1, ox0 - x1))
            if abs(cy - 0.5 * (oy0 + oy1)) <= 10.0 and h_gap <= 36:
                has_partner = True
                break
        if has_partner:
            paired.append((x0, y0, x1, y1))
    if not paired:
        return []

    visited = [False] * len(paired)
    rois: List[Dict[str, Any]] = []
    for i in range(len(paired)):
        if visited[i]:
            continue
        visited[i] = True
        zone = "HEADER" if paired[i][3] <= by0 - 8 else "FOOTER"
        q = [i]
        members: List[Tuple[int, int, int, int]] = []
        while q:
            cur = paired[q.pop(0)]
            members.append(cur)
            for j, o in enumerate(paired):
                if visited[j]:
                    continue
                oz = "HEADER" if o[3] <= by0 - 8 else "FOOTER"
                if oz != zone:
                    continue
                if o[0] <= cur[2] + 24 and cur[0] <= o[2] + 24 and o[1] <= cur[3] + 20 and cur[1] <= o[3] + 20:
                    visited[j] = True
                    q.append(j)
        comp_cnt = len(members)
        tot_w = sum(m[2] - m[0] + 1 for m in members)
        if comp_cnt < 14 and tot_w < 180:
            continue
        cx0 = min(m[0] for m in members)
        cy0_b = min(m[1] for m in members)
        cx1 = max(m[2] for m in members)
        cy1_b = max(m[3] for m in members)
        cw = cx1 - cx0 + 1
        ch = cy1_b - cy0_b + 1
        if cw < 65 or (cw / float(max(1, ch))) < 1.25:
            continue
        tile_stds: List[float] = []
        for tx in range(cx0, cx1 + 1, 32):
            tx_end = min(cx1, tx + 31)
            sub_mask_t = ~ink_faint[cy0_b : cy1_b + 1, tx : tx_end + 1]
            vals = gray[cy0_b : cy1_b + 1, tx : tx_end + 1][sub_mask_t]
            if vals.size >= 16:
                tile_stds.append(float(np.std(vals)))
        if not tile_stds:
            continue
        med_std = float(np.median(tile_stds))
        if med_std >= 28.0:
            continue
        l_px = max(0, min(w - 1, cx0 - 16))
        t_px = max(0, min(h - 1, cy0_b - 12))
        r_px = max(l_px + 1, min(w, cx1 + 16))
        b_px = max(t_px + 1, min(h, cy1_b + 12))
        rois.append(
            {
                "zone": zone,
                "box_norm": (l_px / float(w), t_px / float(h), r_px / float(w), b_px / float(h)),
                "component_count": comp_cnt,
                "median_bg_std": round(med_std, 3),
            }
        )
    rois.sort(key=lambda r: (0 if r["zone"] == "HEADER" else 1, r["box_norm"][1]))
    return rois[:4]


def crop_upscale_and_stretch_roi(
    img_or_path: Any,
    roi: Mapping[str, Any],
    max_edge: int = DEFAULT_ROI_MAX_EDGE,
    align: int = PATCH_ALIGN,
) -> Image.Image:
    src = open_upright_rgb(img_or_path)
    sw, sh = src.size
    l_n, t_n, r_n, b_n = roi["box_norm"]
    l = max(0, min(sw - 2, int(l_n * sw)))
    t = max(0, min(sh - 2, int(t_n * sh)))
    r = max(l + 2, min(sw, int(round(r_n * sw))))
    b = max(t + 2, min(sh, int(round(b_n * sh))))
    crop = src.crop((l, t, r, b))
    desired_long = max(crop.size) * 3
    capped_long = min(max_edge, max(desired_long, 168))
    cw, ch = crop.size
    scale = (float(capped_long) / float(max(cw, ch))) if max(cw, ch) != capped_long else 1.0
    tw = align_to_patch_multiple(int(round(cw * scale)), align, max_edge)
    th = align_to_patch_multiple(int(round(ch * scale)), align, max_edge)
    resample = Image.Resampling.BICUBIC if hasattr(Image, "Resampling") else Image.BICUBIC
    scaled = crop.resize((tw, th), resample=resample)
    arr = np.asarray(scaled, dtype=np.float32)
    lum = (0.299 * arr[:, :, 0] + 0.587 * arr[:, :, 1] + 0.114 * arr[:, :, 2])
    lo = float(np.percentile(lum, 0.4))
    hi = float(np.percentile(lum, 99.6))
    if hi - lo >= 16.0:
        arr = np.clip((arr - lo) * (255.0 / (hi - lo)), 0.0, 255.0).astype(np.uint8)
        return Image.fromarray(arr, mode="RGB")
    return scaled


ROI_GATE_MAX_FULL_ALNUM = 120
_FOLD_NON_ALNUM_RE = re.compile(r"[^a-z0-9]+")


def fold_for_dedup(s: str) -> str:
    """1:1 mirror of EdgeMicroTextRoiDetector.foldForDedup."""
    if not s:
        return ""
    low = s.lower().replace("æ", "ae").replace("ø", "o").replace("å", "aa")
    return _FOLD_NON_ALNUM_RE.sub(" ", low).strip()


def semi_global_coverage(pattern: str, text: str) -> float:
    """1:1 mirror of EdgeMicroTextRoiDetector.semiGlobalCoverage (Sellers algorithm)."""
    m = len(pattern)
    if m == 0:
        return 0.0
    n = len(text)
    if n == 0:
        return 0.0
    prev = [0] * (n + 1)
    cur = [0] * (n + 1)
    for i in range(1, m + 1):
        cur[0] = i
        pi = pattern[i - 1]
        for j in range(1, n + 1):
            cost = 0 if pi == text[j - 1] else 1
            a = prev[j] + 1
            b = cur[j - 1] + 1
            c = prev[j - 1] + cost
            cur[j] = a if (a <= b and a <= c) else (b if b <= c else c)
        prev, cur = cur, prev
    best = min(prev)
    return max(0.0, 1.0 - float(best) / float(m))


def is_covered(folded_line: str, folded_corpus: str) -> bool:
    """1:1 mirror of EdgeMicroTextRoiDetector.isCovered."""
    m = len(folded_line)
    if m == 0 or not folded_corpus:
        return False
    if m < 6:
        return folded_line in folded_corpus
    cov = semi_global_coverage(folded_line, folded_corpus)
    return cov >= 0.80 if m >= 12 else cov >= 0.90


def _levenshtein_at_most_1(a: str, b: str) -> bool:
    if a == b:
        return True
    la, lb = len(a), len(b)
    if abs(la - lb) > 1:
        return False
    if la == lb:
        diffs = 0
        for i in range(la):
            if a[i] != b[i]:
                diffs += 1
                if diffs > 1:
                    return False
        return True
    shorter, longer = (a, b) if la < lb else (b, a)
    i = 0
    j = 0
    skipped = False
    while i < len(shorter) and j < len(longer):
        if shorter[i] == longer[j]:
            i += 1
            j += 1
        else:
            if skipped:
                return False
            skipped = True
            j += 1
    return True


def has_novel_content(folded_line: str, folded_full_tokens: Set[str]) -> bool:
    """1:1 mirror of EdgeMicroTextRoiDetector.hasNovelContent."""
    if not folded_line:
        return False
    cand_tokens = list(dict.fromkeys(tok for tok in folded_line.split(" ") if len(tok) >= 3))
    if not cand_tokens:
        return False
    novel_count = 0
    for tok in cand_tokens:
        has_digit = any("0" <= c <= "9" for c in tok)
        if has_digit or len(tok) <= 4:
            known = tok in folded_full_tokens
        else:
            known = (tok in folded_full_tokens) or any(_levenshtein_at_most_1(tok, ft) for ft in folded_full_tokens)
        if not known:
            novel_count += 1
    return novel_count >= 2 and novel_count * 2 >= len(cand_tokens)


def should_run_roi_pass(full_text: Optional[str]) -> bool:
    """1:1 mirror of EdgeMicroTextRoiDetector.shouldRunRoiPass."""
    if full_text is None:
        return False
    folded = fold_for_dedup(full_text)
    alnum = sum(1 for c in folded if c != " ")
    return alnum < ROI_GATE_MAX_FULL_ALNUM


def merge_full_and_roi_texts_legacy_exact(full_text: str, roi_outputs: Sequence[Tuple[str, str]]) -> str:
    """Legacy exact-substring mirror retained for historical P12 A/B regression comparison."""
    def _norm(s: str) -> str:
        return re.sub(r"\s+", " ", s.lower()).strip()

    full_lines = [ln.rstrip() for ln in (full_text or "").replace("\r\n", "\n").split("\n") if ln.strip()]
    norm_full = [_norm(ln) for ln in full_lines]
    header_lines: List[str] = []
    footer_lines: List[str] = []
    for zone, text in roi_outputs:
        for raw_ln in (text or "").replace("\r\n", "\n").split("\n"):
            ln = raw_ln.strip()
            if not ln:
                continue
            nrm = _norm(ln)
            if not nrm:
                continue
            exists = any(
                ex == nrm or (len(nrm) >= 4 and nrm in ex) or (len(ex) >= 6 and ex in nrm)
                for ex in norm_full
            )
            if exists:
                continue
            if zone == "HEADER":
                if all(_norm(h) != nrm for h in header_lines):
                    header_lines.append(ln)
            else:
                if all(_norm(f) != nrm for f in footer_lines):
                    footer_lines.append(ln)
    return "\n".join([*header_lines, *full_lines, *footer_lines])


def merge_full_and_roi_texts(full_text: str, roi_outputs: Sequence[Tuple[str, str]]) -> str:
    """1:1 mirror of EdgeMicroTextRoiDetector.mergeFullAndRoiTexts (P17 fuzzy dedup + novel gate)."""
    def _norm(s: str) -> str:
        return re.sub(r"\s+", " ", s.lower()).strip()

    full_lines = [ln.rstrip() for ln in (full_text or "").replace("\r\n", "\n").split("\n") if ln.strip()]
    norm_full = [_norm(ln) for ln in full_lines]
    folded_full_lines = [f for f in (fold_for_dedup(ln) for ln in full_lines) if f]
    full_corpus = " ".join(folded_full_lines)
    full_tokens: Set[str] = set(tok for tok in full_corpus.split(" ") if tok)

    header_lines: List[str] = []
    footer_lines: List[str] = []
    added_folded_lines: List[str] = []

    for zone, text in roi_outputs:
        for raw_ln in (text or "").replace("\r\n", "\n").split("\n"):
            ln = raw_ln.strip()
            if not ln:
                continue
            folded = fold_for_dedup(ln)
            if not folded:
                nrm = _norm(ln)
                if not nrm:
                    continue
                exists = any(
                    ex == nrm or (len(nrm) >= 4 and nrm in ex) or (len(ex) >= 6 and ex in nrm)
                    for ex in norm_full
                )
                if exists:
                    continue
                if zone == "HEADER":
                    if all(_norm(h) != nrm for h in header_lines):
                        header_lines.append(ln)
                else:
                    if all(_norm(f) != nrm for f in footer_lines):
                        footer_lines.append(ln)
                continue

            if is_covered(folded, full_corpus):
                continue
            added_corpus = " ".join(added_folded_lines)
            if added_corpus and is_covered(folded, added_corpus):
                continue
            if not has_novel_content(folded, full_tokens):
                continue

            added_folded_lines.append(folded)
            if zone == "HEADER":
                header_lines.append(ln)
            else:
                footer_lines.append(ln)
    return "\n".join([*header_lines, *full_lines, *footer_lines])


class DanishOcrLexiconSnapperPy:
    """
    1:1 read-only Python mirror of core-dictionary/DanishOcrLexiconSnapper.kt
    backed directly by `dk_lexicon_full_p14.db` (or any compatible v2/v3 SQLite lexicon)
    and optional sidecar `dk_ocr_aux.db` (`schema=dkapp_ocr_aux_v1`).

    Note: `enable_v2=False` preserves the exact P12 v1 path (legacy line protection,
    legacy collocations, no ö/ä channel, no aux guards) solely for offline baseline backtests.
    """

    _WORD_RE = re.compile(r"[a-zæøåA-ZÆØÅ]+")
    _WORD_V2_RE = re.compile(r"[a-zæøåäöA-ZÆØÅÄÖ]+")
    _LETTER_WORD_RE = re.compile(r"[^\W\d_]+")
    _SECTION_HEADER_RE = re.compile(r"^\s*((?:[A-Z]{2}[\s/]+)+)(.*)$")
    _HEADER_SPLIT_RE = re.compile(r"[\s/]+")
    _GERMAN_SPECIAL_RE = re.compile(r"[äöüßÄÖÜ]")
    _STRONG_GERMAN_RE = re.compile(r"[üßÜ]")
    _UMLAUT_RE = re.compile(r"[äöÄÖ]")
    _BEDST_FOR_RE = re.compile(r"\b([Bb][Ee][Dd][Ss][Tt])(\s+)([Ff][OoEe][Rr])\b")
    _OPBEVARING_TORT_RE = re.compile(r"(\b[Oo][Pp][Bb][Ee][Vv][Aa][Rr][Ii][Nn][Gg]\s*:\s*)([Tt][OoEe][Rr][Tt])\b")
    _BEDST_FOR_V2_RE = re.compile(r"\b([Bb][Ee][Dd][Ss][Tt])(\s+)([Ff][OoEeÖö][Rr])\b")
    _OPBEVARING_TORT_V2_RE = re.compile(r"(\b[Oo][Pp][Bb][Ee][Vv][Aa][Rr][Ii][Nn][Gg]\s*:\s*)([Tt][OoEeÖö][Rr][Tt])\b")
    _DANISH_CODES = frozenset({"DK", "DA"})
    _FOREIGN_CODES = frozenset({"FI", "SE", "NO", "DE", "NL", "PL", "CZ", "HR", "GB", "UK"})
    _ALL_COUNTRY_CODES = _DANISH_CODES | _FOREIGN_CODES
    _DANISH_ANCHORS = frozenset({"opbevaring", "opbevares", "bedst"})
    _DANISH_EDIT1_ALPHABET = "abcdefghijklmnopqrstuvwxyzæøå"
    _LOANWORDS = frozenset({
        "menu", "burger", "cheese", "bacon", "nuggets", "mix",
        "hotdog", "sandwich", "services", "corona", "virus", "video", "mail", "email",
    })
    _GERMAN_MARKERS = frozenset({
        "zutaten", "wasser", "roggenkörner", "roggenmehl", "saurteig", "sauerteig",
        "mindestens", "haltbar", "aufbewahrung", "trocken", "davon",
        "gesättigte", "kohlenhydrate", "ballaststoffe", "eiweiß", "nährwerte",
    })
    _EN_WARNING_WORDS = frozenset({
        "careful", "stags", "rutting", "aggressive", "distance",
        "keep", "the", "and", "are", "you", "during", "animals",
    })
    _EN_WINDOW_WORDS = frozenset({
        "be", "the", "and", "are", "is", "can", "you", "your", "this", "that",
        "with", "from", "keep", "careful", "stags", "rutting", "aggressive",
        "distance", "alert", "warning", "please", "not", "will", "animals",
    })

    def __init__(
        self,
        db_path: str,
        aux_db_path: Optional[str] = None,
        enable_v2: bool = True,
        proper_noun_core_db: Optional[str] = None,
        proper_noun_off_db: Optional[str] = None,
    ) -> None:
        self.db_path = db_path
        self.aux_db_path = aux_db_path
        self.enable_v2 = bool(enable_v2)
        self._conn = sqlite3.connect(f"file:{os.path.abspath(db_path)}?mode=ro", uri=True)
        self._aux_conn: Optional[sqlite3.Connection] = None
        self._pn_conns: List[sqlite3.Connection] = []
        if aux_db_path and self.enable_v2:
            self._open_aux(aux_db_path)
        if self.enable_v2:
            for pn_path in (proper_noun_core_db, proper_noun_off_db):
                if pn_path:
                    self._open_proper_noun_db(pn_path)

    def _open_proper_noun_db(self, db_path: str) -> None:
        try:
            abs_p = os.path.abspath(db_path)
            if not os.path.isfile(abs_p) or os.path.getsize(abs_p) <= 1024:
                return
            conn = sqlite3.connect(f"file:{abs_p}?mode=ro", uri=True)
            row = conn.execute("SELECT value FROM meta WHERE key = 'schema' LIMIT 1").fetchone()
            if not row or str(row[0]) != "dkapp_proper_nouns_v1":
                conn.close()
                return
            self._pn_conns.append(conn)
        except Exception:
            pass

    def _open_aux(self, aux_db_path: str) -> None:
        try:
            abs_aux = os.path.abspath(aux_db_path)
            if not os.path.isfile(abs_aux) or os.path.getsize(abs_aux) <= 1024:
                print(f"[P17 AUX WARN] Aux DB missing or too small: {aux_db_path}")
                return
            conn = sqlite3.connect(f"file:{abs_aux}?mode=ro", uri=True)
            row = conn.execute("SELECT value FROM meta WHERE key = 'schema' LIMIT 1").fetchone()
            schema = str(row[0]) if row else ""
            if schema != "dkapp_ocr_aux_v1":
                conn.close()
                print(f"[P17 AUX WARN] Aux DB schema mismatch ({schema!r}); degrading smoothly")
                return
            self._aux_conn = conn
        except Exception as exc:
            if self._aux_conn is not None:
                try:
                    self._aux_conn.close()
                except Exception:
                    pass
                self._aux_conn = None
            print(f"[P17 AUX WARN] Failed to open aux DB ({exc}); degrading smoothly")

    def close(self) -> None:
        self._conn.close()
        if self._aux_conn is not None:
            try:
                self._aux_conn.close()
            finally:
                self._aux_conn = None
        for c in self._pn_conns:
            try:
                c.close()
            except Exception:
                pass
        self._pn_conns.clear()

    def _find_proper_noun_hits(self, keys_lower: Iterable[str]) -> Set[str]:
        if not self._pn_conns:
            return set()
        clean = sorted({k.strip().lower() for k in keys_lower if k and k.strip()})
        if not clean:
            return set()
        out: Set[str] = set()
        for conn in self._pn_conns:
            try:
                cur = conn.cursor()
                for i in range(0, len(clean), 400):
                    chunk = clean[i : i + 400]
                    ph = ",".join(["?"] * len(chunk))
                    for (k,) in cur.execute(f"SELECT key_lower FROM proper_nouns WHERE key_lower IN ({ph})", chunk):
                        out.add(str(k).strip().lower())
            except Exception:
                pass
        return out

    def _find_form_zipf(self, words_lower: Iterable[str]) -> Optional[Dict[str, float]]:
        if self._aux_conn is None:
            return None
        clean = sorted({w.strip().lower() for w in words_lower if w and w.strip()})
        if not clean:
            return {}
        out: Dict[str, float] = {}
        try:
            cur = self._aux_conn.cursor()
            for i in range(0, len(clean), 500):
                chunk = clean[i : i + 500]
                ph = ",".join(["?"] * len(chunk))
                for f, z in cur.execute(f"SELECT form, zipf FROM form_zipf WHERE form IN ({ph})", chunk):
                    out[str(f).strip().lower()] = float(z)
            return out
        except Exception as exc:
            print(f"[P17 AUX WARN] form_zipf query failed ({exc})")
            return None

    def _find_en_guard(self, words_lower: Iterable[str]) -> Optional[Set[str]]:
        if self._aux_conn is None:
            return None
        clean = sorted({w.strip().lower() for w in words_lower if w and w.strip()})
        if not clean:
            return set()
        out: Set[str] = set()
        try:
            cur = self._aux_conn.cursor()
            for i in range(0, len(clean), 500):
                chunk = clean[i : i + 500]
                ph = ",".join(["?"] * len(chunk))
                for (w,) in cur.execute(f"SELECT word FROM en_guard WHERE word IN ({ph})", chunk):
                    out.add(str(w).strip().lower())
            return out
        except Exception as exc:
            print(f"[P17 AUX WARN] en_guard query failed ({exc})")
            return None

    def _find_exact_ranks(self, words_lower: Iterable[str]) -> Dict[str, int]:
        clean = sorted({w.strip().lower() for w in words_lower if w and w.strip()})
        if not clean:
            return {}
        ranks: Dict[str, int] = {}

        def _rec(w: str, rk: int) -> None:
            prev = ranks.get(w)
            if prev is None or rk < prev:
                ranks[w] = int(rk)

        cur = self._conn.cursor()
        for i in range(0, len(clean), 200):
            chunk = clean[i : i + 200]
            ph = ",".join(["?"] * len(chunk))
            for w, rk in cur.execute(
                f"SELECT lemma_lower, MIN(freq_rank) FROM entries WHERE lang = 'da' AND lemma_lower IN ({ph}) GROUP BY lemma_lower",
                chunk,
            ):
                _rec(str(w), int(rk or 999_999))
            for w, rk in cur.execute(
                f"SELECT i.form_lower, MIN(e.freq_rank) FROM inflections i "
                f"JOIN entries e ON e.id = i.entry_id WHERE i.lang = 'da' AND i.form_lower IN ({ph}) GROUP BY i.form_lower",
                chunk,
            ):
                _rec(str(w), int(rk or 999_999))

        passive: Dict[str, List[str]] = {}
        for w in clean:
            if w not in ranks and len(w) >= 4 and w.endswith("s") and w[:-1].endswith("e"):
                passive.setdefault(w[:-1], []).append(w)
        if passive:
            stems = list(passive.keys())
            for i in range(0, len(stems), 200):
                chunk = stems[i : i + 200]
                ph = ",".join(["?"] * len(chunk))
                for stem, rk in cur.execute(
                    f"SELECT lemma_lower, MIN(freq_rank) FROM entries WHERE lang = 'da' AND pos = 'verb' AND lemma_lower IN ({ph}) GROUP BY lemma_lower",
                    chunk,
                ):
                    eff_rk = int(rk or 999_999) + 1500
                    for pw in passive.get(str(stem), []):
                        _rec(pw, eff_rk)
        return ranks

    def _find_diacritic_candidates(self, ascii_keys: Iterable[str]) -> List[Tuple[str, int]]:
        clean = sorted({k.strip().lower() for k in ascii_keys if k and k.strip()})
        if not clean:
            return []
        best: Dict[str, int] = {}

        def _accept(w: str, rk: int) -> None:
            if any(c in "æøå" for c in w):
                prev = best.get(w)
                if prev is None or rk < prev:
                    best[w] = int(rk)

        cur = self._conn.cursor()
        for i in range(0, len(clean), 180):
            chunk = clean[i : i + 180]
            ph = ",".join(["?"] * len(chunk))
            for w, rk in cur.execute(
                f"SELECT lemma_lower, freq_rank FROM entries WHERE lang = 'da' AND search_ascii IN ({ph})",
                chunk,
            ):
                _accept(str(w), int(rk or 999_999))
            for w, rk in cur.execute(
                f"SELECT i.form_lower, e.freq_rank FROM inflections i "
                f"JOIN entries e ON e.id = i.entry_id WHERE i.lang = 'da' AND i.form_ascii IN ({ph})",
                chunk,
            ):
                _accept(str(w), int(rk or 999_999))
        return list(best.items())

    @classmethod
    def _is_foreign_protected_line(cls, line: str) -> bool:
        if cls._GERMAN_SPECIAL_RE.search(line):
            return True
        words = [m.group(0).lower() for m in cls._WORD_RE.finditer(line)]
        if not words:
            return False
        if sum(1 for w in words if w in cls._GERMAN_MARKERS) >= 2:
            return True
        if not any(c in "æøåÆØÅ" for c in line):
            if sum(1 for w in words if w in cls._EN_WARNING_WORDS) >= 3:
                return True
        return False

    @classmethod
    def _parse_section_header(cls, line: str) -> Optional[str]:
        m = cls._SECTION_HEADER_RE.match(line)
        if not m:
            return None
        rest = m.group(2)
        if not any(c.islower() for c in rest):
            return None
        codes = [c for c in cls._HEADER_SPLIT_RE.split(m.group(1).strip()) if c]
        if not codes or not all(c in cls._ALL_COUNTRY_CODES for c in codes):
            return None
        return "DANISH" if any(c in cls._DANISH_CODES for c in codes) else "FOREIGN"

    @classmethod
    def _is_foreign_protected_line_v2(cls, line: str, state: str) -> bool:
        if state == "FOREIGN":
            return True
        if cls._STRONG_GERMAN_RE.search(line):
            return True
        alpha_words = [m.group(0).lower() for m in cls._LETTER_WORD_RE.finditer(line)]
        if sum(1 for w in alpha_words if w in cls._GERMAN_MARKERS) >= 2:
            return True
        if not any(c in "æøåÆØÅ" for c in line):
            if sum(1 for w in alpha_words if w in cls._EN_WARNING_WORDS) >= 3:
                return True
        if state == "NEUTRAL" and cls._UMLAUT_RE.search(line) and not any(w in cls._DANISH_ANCHORS for w in alpha_words):
            return True
        return False

    @staticmethod
    def _is_url_or_email_protected(line: str, s: int, e: int) -> bool:
        prev_c = line[s - 1] if s > 0 else None
        next_c = line[e] if e < len(line) else None
        if prev_c in ("@", "/", "_") or next_c in ("@", "/", "_"):
            return True
        if prev_c == "." and s >= 2 and line[s - 2].isalnum():
            return True
        if next_c == "." and e + 1 < len(line) and line[e + 1].isalnum():
            return True
        return False

    @staticmethod
    def _apply_case_style(original: str, fixed_lower: str) -> str:
        if not original:
            return fixed_lower
        letters = [c for c in original if c.isalpha()]
        if letters and all(c.isupper() for c in letters):
            return fixed_lower.upper()
        if original[0].isupper():
            return fixed_lower[0].upper() + fixed_lower[1:]
        return fixed_lower

    @staticmethod
    def _fold_ascii(word: str, a_for_aa: bool) -> str:
        out: List[str] = []
        for ch in word:
            if ch == "æ":
                out.append("ae")
            elif ch == "ø":
                out.append("o")
            elif ch == "å":
                out.append("a" if a_for_aa else "aa")
            else:
                out.append(ch)
        return "".join(out)

    @classmethod
    def _collect_ascii_keys(cls, word: str, out: Set[str]) -> None:
        base = cls._fold_ascii(word, False)
        out.add(base)
        out.add(cls._fold_ascii(word, True))
        q = [base]
        emitted = 0
        while q and emitted < 16:
            cur = q.pop(0)
            for idx in range(len(cur) - 1):
                pair = cur[idx : idx + 2]
                if pair in ("ae", "aa"):
                    nxt = cur[:idx] + "a" + cur[idx + 2 :]
                    if nxt not in out:
                        out.add(nxt)
                        q.append(nxt)
                        emitted += 1
        alts = {"e": ("o", "ae", "a"), "a": ("aa", "ae", "a")}
        pos = [i for i, c in enumerate(base) if c in ("e", "o", "a")][:6]
        for idx1 in pos:
            for alt in alts.get(base[idx1], ()):
                out.add(base[:idx1] + alt + base[idx1 + 1 :])
            for idx2 in pos:
                if idx2 > idx1:
                    for r1 in alts.get(base[idx1], ()):
                        mid = base[:idx1] + r1 + base[idx1 + 1 :]
                        j = idx2 + len(r1) - 1
                        if 0 <= j < len(mid):
                            for r2 in alts.get(mid[j], ()):
                                out.add(mid[:j] + r2 + mid[j + 1 :])

    @staticmethod
    def _align_diacritic_subs(ocr: str, cand: str) -> Tuple[int, bool]:
        if abs(len(ocr) - len(cand)) > 2:
            return -1, False
        i = j = subs = 0
        used_weak_e = False
        while i < len(ocr) and j < len(cand):
            a, b = ocr[i], cand[j]
            if a == b:
                i += 1
                j += 1
                continue
            if b == "å" and i + 1 < len(ocr) and ocr[i : i + 2] == "aa":
                subs += 1
                i += 2
                j += 1
                continue
            if b == "æ" and i + 1 < len(ocr) and ocr[i : i + 2] == "ae":
                subs += 1
                i += 2
                j += 1
                continue
            if (b == "ø" and a in "oeø") or (b == "å" and a in "aå") or (b == "æ" and a in "aeæ"):
                if a == "e" and b in ("ø", "æ"):
                    used_weak_e = True
                subs += 1
                i += 1
                j += 1
                if subs > 2:
                    return -1, False
                continue
            return -1, False
        if i != len(ocr) or j != len(cand):
            return -1, False
        return subs, used_weak_e

    @classmethod
    def _count_diacritic_subs(cls, ocr: str, cand: str) -> int:
        return cls._align_diacritic_subs(ocr, cand)[0]

    @classmethod
    def _has_weak_e_diacritic_sub(cls, ocr: str, cand: str) -> bool:
        subs, used_weak_e = cls._align_diacritic_subs(ocr, cand)
        return 1 <= subs <= 2 and used_weak_e

    @staticmethod
    def _fold_umlaut_to_danish(word: str) -> str:
        if "ö" in word or "ä" in word:
            return word.replace("ö", "ø").replace("ä", "æ")
        return word

    @classmethod
    def _build_competitor_set(cls, word: str, candidate: str) -> Set[str]:
        splits = [(word[:i], word[i:]) for i in range(len(word) + 1)]
        deletes = [L + R[1:] for L, R in splits if R]
        replaces = [L + ch + R[1:] for L, R in splits if R for ch in cls._DANISH_EDIT1_ALPHABET if ch != R[0]]
        inserts = [L + ch + R for L, R in splits for ch in cls._DANISH_EDIT1_ALPHABET]
        comp = set(deletes)
        comp.update(replaces)
        comp.update(inserts)
        comp.add(word)
        comp.discard(candidate)
        return comp

    @classmethod
    def _best_tier1(cls, word: str, cands: Sequence[Tuple[str, int]]) -> Optional[Tuple[str, Tuple[int, int]]]:
        best: Optional[Tuple[str, Tuple[int, int]]] = None
        for cand, rk in cands:
            subs = cls._count_diacritic_subs(word, cand)
            if 1 <= subs <= 2:
                key = (subs, rk)
                if best is None or key < best[1]:
                    best = (cand, key)
        return best

    @staticmethod
    def _optical_variants(word: str) -> Set[str]:
        out: Set[str] = set()
        n = len(word)
        table_ge6 = {"u": "y", "y": "u", "g": "c", "c": "g", "n": "hm", "h": "n", "m": "n", "z": "t", "t": "z", "l": "fi", "f": "l", "i": "l"}
        for i, ch in enumerate(word):
            reps = ""
            if ch == "w":
                reps = "v"
            elif ch == "v":
                reps = "w"
            elif n >= 6 and ch in table_ge6:
                reps = table_ge6[ch]
            for r in reps:
                out.add(word[:i] + r + word[i + 1 :])
        if n >= 6:
            ligs = {"ru": "o", "rn": "m", "vv": "w", "cl": "d"}
            for i in range(n - 1):
                rep = ligs.get(word[i : i + 2])
                if rep:
                    out.add(word[:i] + rep + word[i + 2 :])
        return out

    @staticmethod
    def _is_valid_compound(word: str, exact_ranks: Mapping[str, int]) -> bool:
        if len(word) < 8:
            return False
        for split in range(4, len(word) - 2):
            pr = exact_ranks.get(word[:split])
            if pr is None or pr > 80_000:
                continue
            sr1 = exact_ranks.get(word[split:])
            if sr1 is not None and sr1 <= 80_000:
                return True
            if word[split] == "s" and len(word) - split - 1 >= 3:
                sr2 = exact_ranks.get(word[split + 1 :])
                if sr2 is not None and sr2 <= 80_000:
                    return True
        return False

    def snap_document(self, raw_text: str) -> Tuple[str, List[str]]:
        if not raw_text or not raw_text.strip():
            return raw_text, []
        if not self.enable_v2:
            return self._snap_document_v1(raw_text)
        return self._snap_document_v2(raw_text)

    def _snap_document_v1(self, raw_text: str) -> Tuple[str, List[str]]:
        raw_lines = raw_text.replace("\r\n", "\n").split("\n")
        working: List[str] = []
        foreign_flags: List[bool] = []
        changes: List[str] = []
        for orig in raw_lines:
            if self._is_foreign_protected_line(orig):
                foreign_flags.append(True)
                working.append(orig)
                continue
            foreign_flags.append(False)
            ln = self._BEDST_FOR_RE.sub(
                lambda m: (
                    changes.append(f"{m.group(3)} -> {self._apply_case_style(m.group(3), 'før')}") or ""
                    if m.group(3) != self._apply_case_style(m.group(3), "før")
                    else ""
                )
                or (m.group(1) + m.group(2) + self._apply_case_style(m.group(3), "før")),
                orig,
            )
            ln = self._OPBEVARING_TORT_RE.sub(
                lambda m: (
                    changes.append(f"{m.group(2)} -> {self._apply_case_style(m.group(2), 'tørt')}") or ""
                    if m.group(2) != self._apply_case_style(m.group(2), "tørt")
                    else ""
                )
                or (m.group(1) + self._apply_case_style(m.group(2), "tørt")),
                ln,
            )
            working.append(ln)

        occs: List[Tuple[int, int, int, str, str]] = []
        protected_idx: Set[int] = set()
        exact_q: Set[str] = set()
        for l_idx, ln in enumerate(working):
            if foreign_flags[l_idx]:
                continue
            line_toks = [
                (l_idx, m.start(), m.end(), m.group(0), m.group(0).lower())
                for m in self._WORD_RE.finditer(ln)
                if not self._is_url_or_email_protected(ln, m.start(), m.end())
            ]
            for k, occ in enumerate(line_toks):
                low = occ[4]
                ws, we = max(0, k - 3), min(len(line_toks) - 1, k + 3)
                ts, te = max(0, k - 2), min(len(line_toks) - 1, k + 2)
                is_en = (
                    low in self._EN_WINDOW_WORDS
                    and not any(c in "æøå" for c in low)
                    and not any(any(c in "æøå" for c in line_toks[i][4]) for i in range(ts, te + 1))
                    and sum(1 for i in range(ws, we + 1) if i != k and line_toks[i][4] in self._EN_WINDOW_WORDS) >= 2
                )
                g_idx = len(occs)
                occs.append(occ)
                if is_en:
                    protected_idx.add(g_idx)
                elif len(low) >= 3 and low not in self._LOANWORDS:
                    exact_q.add(low)
                    if len(low) >= 8:
                        for sp in range(4, len(low) - 2):
                            exact_q.add(low[:sp])
                            exact_q.add(low[sp:])
                            if low[sp] == "s" and len(low) - sp - 1 >= 3:
                                exact_q.add(low[sp + 1 :])

        if not occs:
            return "\n".join(working), changes
        exact_ranks = self._find_exact_ranks(exact_q)
        oovs = sorted(
            {
                occs[i][4]
                for i in range(len(occs))
                if i not in protected_idx
                and len(occs[i][4]) >= 3
                and occs[i][4] not in self._LOANWORDS
                and occs[i][4] not in exact_ranks
                and not self._is_valid_compound(occs[i][4], exact_ranks)
            }
        )
        if not oovs:
            return "\n".join(working), changes

        ascii_keys: Set[str] = set()
        opt_map: Dict[str, Set[str]] = {}
        for oov in oovs:
            self._collect_ascii_keys(oov, ascii_keys)
            if len(oov) >= 9:
                for sp in range(4, len(oov) - 3):
                    if oov[:sp] in exact_ranks:
                        self._collect_ascii_keys(oov[sp:], ascii_keys)
                        if oov[sp] == "s" and len(oov) - sp - 1 >= 4:
                            self._collect_ascii_keys(oov[sp + 1 :], ascii_keys)
            if len(oov) >= 4:
                ov = self._optical_variants(oov)
                if ov:
                    opt_map[oov] = ov

        diac_cands = self._find_diacritic_candidates(ascii_keys)
        all_opts = {v for vs in opt_map.values() for v in vs}
        opt_ranks = self._find_exact_ranks(all_opts)
        repl: Dict[str, Optional[str]] = {}
        for oov in oovs:
            t1 = self._best_tier1(oov, diac_cands)
            if t1 is not None:
                repl[oov] = t1[0]
                continue
            best_comp: Optional[Tuple[str, Tuple[int, int]]] = None
            if len(oov) >= 9:
                for sp in range(len(oov) - 4, 3, -1):
                    pref = oov[:sp]
                    if pref not in exact_ranks:
                        continue
                    suff = oov[sp:]
                    if len(suff) >= 4:
                        m1 = self._best_tier1(suff, diac_cands)
                        if m1 is not None and (best_comp is None or m1[1] < best_comp[1]):
                            best_comp = (pref + m1[0], m1[1])
                    if oov[sp] == "s" and len(oov) - sp - 1 >= 4:
                        m2 = self._best_tier1(oov[sp + 1 :], diac_cands)
                        if m2 is not None and (best_comp is None or m2[1] < best_comp[1]):
                            best_comp = (pref + "s" + m2[0], m2[1])
            if best_comp is not None:
                repl[oov] = best_comp[0]
                continue
            ovs = opt_map.get(oov)
            if ovs and (len(oov) >= 6 or (len(oov) >= 4 and ("w" in oov or "v" in oov))):
                cands_rk = []
                for v in ovs:
                    rk = opt_ranks.get(v)
                    if rk is None:
                        continue
                    if len(oov) < 6 and rk > 40_000:
                        continue
                    cands_rk.append((rk, v))
                cands_rk.sort()
                if cands_rk and (len(cands_rk) == 1 or cands_rk[0][0] * 4 < cands_rk[1][0]):
                    repl[oov] = cands_rk[0][1]
                    continue
            repl[oov] = None

        by_line: Dict[int, List[Tuple[int, Tuple[int, int, int, str, str]]]] = {}
        for gi, occ in enumerate(occs):
            by_line.setdefault(occ[0], []).append((gi, occ))
        out_lines: List[str] = []
        for l_idx, ln in enumerate(working):
            if foreign_flags[l_idx] or l_idx not in by_line:
                out_lines.append(ln)
                continue
            parts: List[str] = []
            cur_pos = 0
            for gi, (_, s, e, surf, low) in by_line[l_idx]:
                parts.append(ln[cur_pos:s])
                fixed_low = None if gi in protected_idx else repl.get(low)
                if fixed_low and fixed_low != low:
                    styled = self._apply_case_style(surf, fixed_low)
                    parts.append(styled)
                    changes.append(f"{surf} -> {styled}")
                else:
                    parts.append(surf)
                cur_pos = e
            parts.append(ln[cur_pos:])
            out_lines.append("".join(parts))
        return "\n".join(out_lines), changes

    def _resolve_tier12(
        self,
        oov: str,
        exact_ranks: Mapping[str, int],
        diac_cands: Sequence[Tuple[str, int]],
    ) -> Optional[str]:
        t1 = self._best_tier1(oov, diac_cands)
        if t1 is not None:
            return t1[0]
        best_comp: Optional[Tuple[str, Tuple[int, int]]] = None
        if len(oov) >= 9:
            for sp in range(len(oov) - 4, 3, -1):
                pref = oov[:sp]
                if pref not in exact_ranks:
                    continue
                suff = oov[sp:]
                if len(suff) >= 4:
                    m1 = self._best_tier1(suff, diac_cands)
                    if m1 is not None and (best_comp is None or m1[1] < best_comp[1]):
                        best_comp = (pref + m1[0], m1[1])
                if oov[sp] == "s" and len(oov) - sp - 1 >= 4:
                    m2 = self._best_tier1(oov[sp + 1 :], diac_cands)
                    if m2 is not None and (best_comp is None or m2[1] < best_comp[1]):
                        best_comp = (pref + "s" + m2[0], m2[1])
        return best_comp[0] if best_comp is not None else None

    def _resolve_tier3_optical(
        self,
        oov: str,
        ovs: Optional[Set[str]],
        opt_ranks: Mapping[str, int],
    ) -> Optional[str]:
        if ovs and (len(oov) >= 6 or (len(oov) >= 4 and ("w" in oov or "v" in oov))):
            cands_rk = []
            for v in ovs:
                rk = opt_ranks.get(v)
                if rk is None:
                    continue
                if len(oov) < 6 and rk > 40_000:
                    continue
                cands_rk.append((rk, v))
            cands_rk.sort()
            if cands_rk and (len(cands_rk) == 1 or cands_rk[0][0] * 4 < cands_rk[1][0]):
                return cands_rk[0][1]
        return None

    def _snap_document_v2(self, raw_text: str) -> Tuple[str, List[str]]:
        raw_lines = raw_text.replace("\r\n", "\n").split("\n")
        working: List[str] = []
        foreign_flags: List[bool] = []
        changes: List[str] = []
        section_state = "NEUTRAL"

        for orig in raw_lines:
            hdr = self._parse_section_header(orig)
            if hdr is not None:
                section_state = hdr
            if self._is_foreign_protected_line_v2(orig, section_state):
                foreign_flags.append(True)
                working.append(orig)
                continue
            foreign_flags.append(False)
            ln = self._BEDST_FOR_V2_RE.sub(
                lambda m: (
                    changes.append(f"{m.group(3)} -> {self._apply_case_style(m.group(3), 'før')}") or ""
                    if m.group(3) != self._apply_case_style(m.group(3), "før")
                    else ""
                )
                or (m.group(1) + m.group(2) + self._apply_case_style(m.group(3), "før")),
                orig,
            )
            ln = self._OPBEVARING_TORT_V2_RE.sub(
                lambda m: (
                    changes.append(f"{m.group(2)} -> {self._apply_case_style(m.group(2), 'tørt')}") or ""
                    if m.group(2) != self._apply_case_style(m.group(2), "tørt")
                    else ""
                )
                or (m.group(1) + self._apply_case_style(m.group(2), "tørt")),
                ln,
            )
            working.append(ln)

        occs: List[Tuple[int, int, int, str, str, str]] = []
        protected_idx: Set[int] = set()
        exact_q: Set[str] = set()
        pn_phrase_cands: Set[str] = set()
        pn_single_cands: Set[str] = set()
        line_token_ranges: List[Tuple[int, List[Tuple[int, int, int, str, str, str]], int]] = []
        for l_idx, ln in enumerate(working):
            if foreign_flags[l_idx]:
                continue
            line_toks = [
                (
                    l_idx,
                    m.start(),
                    m.end(),
                    m.group(0),
                    m.group(0).lower(),
                    self._fold_umlaut_to_danish(m.group(0).lower()),
                )
                for m in self._WORD_V2_RE.finditer(ln)
                if not self._is_url_or_email_protected(ln, m.start(), m.end())
            ]
            base_gi = len(occs)
            line_token_ranges.append((l_idx, line_toks, base_gi))
            for k, occ in enumerate(line_toks):
                surf, low = occ[3], occ[4]
                if any(ch.isupper() for ch in surf):
                    if len(low) >= 3:
                        pn_single_cands.add(low)
                    for n in (2, 3):
                        if k + n <= len(line_toks):
                            span = line_toks[k : k + n]
                            if any(any(ch.isupper() for ch in t[3]) for t in span):
                                pn_phrase_cands.add(" ".join(t[4] for t in span))
            for k, occ in enumerate(line_toks):
                low = occ[4]
                key = occ[5]
                ws, we = max(0, k - 3), min(len(line_toks) - 1, k + 3)
                ts, te = max(0, k - 2), min(len(line_toks) - 1, k + 2)
                is_en = (
                    low in self._EN_WINDOW_WORDS
                    and not any(c in "æøåäö" for c in low)
                    and not any(any(c in "æøåäö" for c in line_toks[i][4]) for i in range(ts, te + 1))
                    and sum(1 for i in range(ws, we + 1) if i != k and line_toks[i][4] in self._EN_WINDOW_WORDS) >= 2
                )
                g_idx = len(occs)
                occs.append(occ)
                if is_en:
                    protected_idx.add(g_idx)
                elif len(low) >= 3 and low not in self._LOANWORDS:
                    exact_q.add(key)
                    if len(key) >= 8:
                        for sp in range(4, len(key) - 2):
                            exact_q.add(key[:sp])
                            exact_q.add(key[sp:])
                            if key[sp] == "s" and len(key) - sp - 1 >= 3:
                                exact_q.add(key[sp + 1 :])

        if not occs:
            return "\n".join(working), changes

        pn_hits = self._find_proper_noun_hits(pn_phrase_cands | pn_single_cands) if (pn_phrase_cands or pn_single_cands) else set()
        if pn_hits:
            for _, line_toks, base_gi in line_token_ranges:
                for k in range(len(line_toks)):
                    for n in (3, 2):
                        if k + n <= len(line_toks):
                            span = line_toks[k : k + n]
                            if any(any(ch.isupper() for ch in t[3]) for t in span):
                                if " ".join(t[4] for t in span) in pn_hits:
                                    for j in range(n):
                                        protected_idx.add(base_gi + k + j)

        exact_ranks = self._find_exact_ranks(exact_q)
        repl_cache: Dict[str, Optional[str]] = {}
        oov_key_to_lows: Dict[str, Set[str]] = {}
        cand_zipf_cache: Dict[str, float] = {}

        for gi, occ in enumerate(occs):
            if gi in protected_idx:
                continue
            low, key = occ[4], occ[5]
            if len(low) < 3 or low in self._LOANWORDS:
                continue
            if key != low:
                if key in exact_ranks:
                    repl_cache[low] = key
                else:
                    oov_key_to_lows.setdefault(key, set()).add(low)
            else:
                if low in exact_ranks or self._is_valid_compound(low, exact_ranks):
                    continue
                oov_key_to_lows.setdefault(low, set()).add(low)

        if oov_key_to_lows:
            oov_keys = sorted(oov_key_to_lows.keys())
            ascii_keys: Set[str] = set()
            opt_map: Dict[str, Set[str]] = {}
            for oov in oov_keys:
                self._collect_ascii_keys(oov, ascii_keys)
                if len(oov) >= 9:
                    for sp in range(4, len(oov) - 3):
                        if oov[:sp] in exact_ranks:
                            self._collect_ascii_keys(oov[sp:], ascii_keys)
                            if oov[sp] == "s" and len(oov) - sp - 1 >= 4:
                                self._collect_ascii_keys(oov[sp + 1 :], ascii_keys)
                if len(oov) >= 4:
                    ov = self._optical_variants(oov)
                    if ov:
                        opt_map[oov] = ov

            diac_cands = self._find_diacritic_candidates(ascii_keys)
            all_opts = {v for vs in opt_map.values() for v in vs}
            opt_ranks = self._find_exact_ranks(all_opts)

            tier12_cands: Dict[str, str] = {}
            tier3_repl: Dict[str, Optional[str]] = {}
            for oov in oov_keys:
                t12 = self._resolve_tier12(oov, exact_ranks, diac_cands)
                if t12 is not None and t12 != oov:
                    tier12_cands[oov] = t12
                elif t12 is None:
                    tier3_repl[oov] = self._resolve_tier3_optical(oov, opt_map.get(oov), opt_ranks)

            repl_key: Dict[str, Optional[str]] = {}
            if tier12_cands:
                comp_sets: Dict[str, Set[str]] = {}
                all_zipf_words: Set[str] = set()
                for w, cand in tier12_cands.items():
                    cset = self._build_competitor_set(w, cand)
                    comp_sets[w] = cset
                    all_zipf_words.add(cand)
                    all_zipf_words.update(cset)
                zipf_map = self._find_form_zipf(all_zipf_words)
                if zipf_map is not None:
                    cand_zipf_cache.update(zipf_map)
                en_guard_hits = self._find_en_guard(tier12_cands.keys())

                for w, cand in tier12_cands.items():
                    blocked = False
                    if zipf_map is not None:
                        zipf_c = zipf_map.get(cand, 0.0)
                        max_comp = max((zipf_map.get(cw, 0.0) for cw in comp_sets[w]), default=0.0)
                        if max_comp > 0.0 and max_comp >= zipf_c:
                            blocked = True
                    if not blocked and en_guard_hits is not None and w in en_guard_hits and self._has_weak_e_diacritic_sub(w, cand):
                        blocked = True
                    repl_key[w] = None if blocked else cand

            for w, opt_c in tier3_repl.items():
                repl_key[w] = opt_c
            t3_cands = {c for c in tier3_repl.values() if c}
            if t3_cands and pn_hits:
                z3 = self._find_form_zipf(t3_cands)
                if z3:
                    cand_zipf_cache.update(z3)

            for key, orig_lows in oov_key_to_lows.items():
                resolved = repl_key.get(key)
                for orig_low in orig_lows:
                    repl_cache[orig_low] = resolved

        by_line: Dict[int, List[Tuple[int, Tuple[int, int, int, str, str, str]]]] = {}
        for gi, occ in enumerate(occs):
            by_line.setdefault(occ[0], []).append((gi, occ))
        out_lines: List[str] = []
        for l_idx, ln in enumerate(working):
            if foreign_flags[l_idx] or l_idx not in by_line:
                out_lines.append(ln)
                continue
            parts: List[str] = []
            cur_pos = 0
            for gi, (_, s, e, surf, low, _) in by_line[l_idx]:
                parts.append(ln[cur_pos:s])
                fixed_low = None if gi in protected_idx else repl_cache.get(low)
                if fixed_low and fixed_low != low and pn_hits and low in pn_hits and any(ch.isupper() for ch in surf):
                    cand_zipf = cand_zipf_cache.get(fixed_low, 0.0)
                    is_all_caps = all((not ch.isalpha()) or ch.isupper() for ch in surf)
                    pref_txt = ln[:s].rstrip()
                    is_line_init = (s == 0) or (not pref_txt) or (pref_txt[-1] in ".!?:")
                    if not (cand_zipf >= 4.0 and (is_all_caps or is_line_init)):
                        fixed_low = None
                if fixed_low and fixed_low != low:
                    styled = self._apply_case_style(surf, fixed_low)
                    parts.append(styled)
                    changes.append(f"{surf} -> {styled}")
                else:
                    parts.append(surf)
                cur_pos = e
            parts.append(ln[cur_pos:])
            out_lines.append("".join(parts))
        return "\n".join(out_lines), changes


# ---------------------------------------------------------------------------
# Dedicated P16 Static llama.cpp (MTMD + Quantize + Imatrix) Cache & Runner
# ---------------------------------------------------------------------------

def build_p16_llama_cpp_cmake_args(llama_src_dir: str, build_dir: str, arch_tag: str) -> List[str]:
    args = [
        "cmake",
        "-S",
        llama_src_dir,
        "-B",
        build_dir,
        "-DCMAKE_BUILD_TYPE=Release",
        "-DBUILD_SHARED_LIBS=OFF",
        "-DLLAMA_BUILD_TESTS=OFF",
        "-DLLAMA_OPENSSL=OFF",
        "-DLLAMA_BUILD_MTMD=ON",
        "-DMTMD_VIDEO=OFF",
    ]
    if arch_tag.startswith("sm"):
        args.extend(["-DGGML_CUDA=ON", f"-DCMAKE_CUDA_ARCHITECTURES={arch_tag[2:]}"])
    return args


def ensure_p16_llama_mtmd_bins(
    llama_src_dir: str,
    build_dir: str,
    p16_cache_dir: str,
    *,
    arch_tag: Optional[str] = None,
    targets: Sequence[str] = ("llama-imatrix", "llama-quantize", "llama-mtmd-cli"),
    runner_fn: Optional[Callable[[List[str]], Any]] = None,
) -> str:
    """Builds static llama.cpp MTMD binaries and caches strictly inside P16 sync root."""
    assert_p16_isolated_sync_root(p16_cache_dir)
    tag = arch_tag or ds.detect_gpu_arch_tag()
    bin_dir = os.path.join(build_dir, "bin")
    os.makedirs(bin_dir, exist_ok=True)
    os.makedirs(p16_cache_dir, exist_ok=True)

    def _chmod() -> None:
        if os.name != "nt":
            for fname in os.listdir(bin_dir):
                fpath = os.path.join(bin_dir, fname)
                if os.path.isfile(fpath):
                    try:
                        os.chmod(fpath, 0o755)
                    except OSError:
                        pass

    tar_path = os.path.join(p16_cache_dir, f"llama_p16_bins_{tag}.tar.gz")
    if ds.verify_artifact_sha256(tar_path):
        with tarfile.open(tar_path, "r:gz") as tf:
            tf.extractall(bin_dir, filter="data")
        _chmod()
        all_hit = all(
            os.path.exists(os.path.join(bin_dir, t)) or os.path.exists(os.path.join(bin_dir, t + ".exe"))
            for t in targets
        )
        if all_hit:
            return bin_dir

    exec_fn = runner_fn or (lambda cmd: subprocess.run(cmd, check=True))
    all_present = all(
        os.path.exists(os.path.join(bin_dir, t)) or os.path.exists(os.path.join(bin_dir, t + ".exe"))
        for t in targets
    )
    if not all_present:
        exec_fn(build_p16_llama_cpp_cmake_args(llama_src_dir, build_dir, tag))
        exec_fn(
            [
                "cmake",
                "--build",
                build_dir,
                "--config",
                "Release",
                "-j",
                str(os.cpu_count() or 8),
                "--target",
                *targets,
            ]
        )

    part_tar = f"{tar_path}.part"
    target_set = set(targets)
    with open(part_tar, "wb") as wf:
        with tarfile.open(fileobj=wf, mode="w:gz") as tf:
            for fname in sorted(os.listdir(bin_dir)):
                fpath = os.path.join(bin_dir, fname)
                if not os.path.isfile(fpath):
                    continue
                stem = fname[:-4] if fname.endswith(".exe") else fname
                if stem in target_set:
                    tf.add(fpath, arcname=fname)
        wf.flush()
        os.fsync(wf.fileno())
    os.replace(part_tar, tar_path)
    ds.write_sha256_sidecar(tar_path)
    _chmod()
    return bin_dir


def resolve_llama_bin(bin_dir: str, name: str) -> str:
    for cand in (os.path.join(bin_dir, name), os.path.join(bin_dir, name + ".exe")):
        if os.path.isfile(cand):
            return cand
    raise FileNotFoundError(f"Missing llama.cpp binary {name} in {bin_dir}")


def run_llama_mtmd_ocr(
    mtmd_cli_bin: str,
    model_gguf: str,
    mmproj_gguf: str,
    image_path: str,
    *,
    max_predict_tokens: int = DEFAULT_FULL_MAX_TOKENS,
    image_max_tokens: int = DEFAULT_IMAGE_MAX_TOKENS,
    n_ctx: int = DEFAULT_N_CTX,
    threads: int = 8,
    temp_dir: Optional[str] = None,
) -> str:
    """Runs llama-mtmd-cli with exact on-device Xiaomi-OCR-0 parameters & greedy decoding."""
    os.makedirs(temp_dir or "/content/p16_tmp_imgs", exist_ok=True)
    scaled = resize_for_xiaomi_ocr(image_path, max_long_edge=DEFAULT_FULL_MAX_EDGE, align=PATCH_ALIGN)
    stem = os.path.splitext(os.path.basename(image_path))[0]
    tmp_img = os.path.join(temp_dir or "/content/p16_tmp_imgs", f"{stem}_{scaled.width}x{scaled.height}.png")
    scaled.save(tmp_img, format="PNG")
    prompt = build_xiaomi_mtmd_prompt(marker="<__media__>")
    cmd = [
        mtmd_cli_bin,
        "-m",
        model_gguf,
        "--mmproj",
        mmproj_gguf,
        "--image",
        tmp_img,
        "-p",
        prompt,
        "-c",
        str(n_ctx),
        "-n",
        str(max_predict_tokens),
        "-t",
        str(threads),
        "--temp",
        "0.0",
        "--repeat-penalty",
        "1.0",
        "--no-display-prompt",
        "--image-max-tokens",
        str(image_max_tokens),
    ]
    res = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace")
    if res.returncode != 0:
        # Retry once without --image-max-tokens if binary flags differ slightly
        if "unknown argument" in (res.stderr or "").lower() and "--image-max-tokens" in (res.stderr or ""):
            cmd = [c for c in cmd if c not in ("--image-max-tokens", str(image_max_tokens))]
            res = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace")
    if res.returncode != 0:
        raise RuntimeError(f"llama-mtmd-cli failed (rc={res.returncode}): {(res.stderr or '')[-800:]}")
    return clean_vlm_ocr_text(res.stdout or "")


# ---------------------------------------------------------------------------
# Read-only DB & Tar Helpers
# ---------------------------------------------------------------------------

def resolve_readonly_lexicon_db(
    db_path: Optional[str],
    sync_root: str,
    work_dir: str = "/content/p16_work",
) -> Optional[str]:
    """Finds or copies (strictly read-only) dk_lexicon_full_p14.db into local scratch."""
    candidates: List[str] = []
    if db_path:
        candidates.append(db_path)
    candidates.extend([
        os.path.join(sync_root, "dk_lexicon_full_p14.db"),
        os.path.join(sync_root, "dk_lexicon_full_p14.db.gz"),
        os.path.abspath("dkapp_p6_lexicon/dk_lexicon_full_p14.db"),
        os.path.abspath("dkapp_p6_lexicon/dk_lexicon_full_p14.db.gz"),
        os.path.join(DEFAULT_P14_READONLY_SYNC_ROOT, "dk_lexicon_full_p14.db"),
        os.path.join(DEFAULT_P14_READONLY_SYNC_ROOT, "dk_lexicon_full_p14.db.gz"),
    ])
    os.makedirs(work_dir, exist_ok=True)
    local_target = os.path.join(work_dir, "dk_lexicon_full_p14.db")
    if os.path.isfile(local_target) and os.path.getsize(local_target) > 100_000:
        return local_target
    for cand in candidates:
        if not cand or not os.path.isfile(cand):
            continue
        if cand.endswith(".gz"):
            part = local_target + ".part"
            with gzip.open(cand, "rb") as gz, open(part, "wb") as wf:
                shutil.copyfileobj(gz, wf, length=4 * 1024 * 1024)
            os.replace(part, local_target)
            return local_target
        if cand == os.path.abspath(cand) and not cand.startswith("/content/drive/"):
            return cand
        part = local_target + ".part"
        shutil.copyfile(cand, part)
        os.replace(part, local_target)
        return local_target
    return None


def extract_tar_once(tar_path: str, dest_dir: str) -> int:
    if not os.path.isfile(tar_path):
        raise FileNotFoundError(f"Missing tar archive: {tar_path}")
    marker = os.path.join(dest_dir, f".extracted_{os.path.basename(tar_path)}.done")
    expected_sha = ds.read_sha256_sidecar(tar_path) or ""
    if os.path.isfile(marker):
        try:
            with open(marker, "r", encoding="utf-8") as rf:
                if rf.read().strip() == expected_sha:
                    return 0
        except OSError:
            pass
    os.makedirs(dest_dir, exist_ok=True)
    count = 0
    with tarfile.open(tar_path, "r") as tf:
        members = tf.getmembers()
        tf.extractall(dest_dir, filter="data")
        count = sum(1 for m in members if m.isfile())
    with open(marker, "w", encoding="utf-8") as wf:
        wf.write(expected_sha)
    return count


# ---------------------------------------------------------------------------
# G4 sm_120 Vision Session (vLLM Vision -> Auto Transformers SDPA Fallback)
# ---------------------------------------------------------------------------

def image_to_base64_jpeg(img_or_path: Any, max_long_edge: int = 1280, quality: int = 92) -> str:
    img = open_upright_rgb(img_or_path)
    w, h = img.size
    if max(w, h) > max_long_edge:
        scale = float(max_long_edge) / float(max(w, h))
        resample = Image.Resampling.BICUBIC if hasattr(Image, "Resampling") else Image.BICUBIC
        img = img.resize((max(56, int(round(w * scale))), max(56, int(round(h * scale)))), resample=resample)
    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=quality)
    return base64.b64encode(buf.getvalue()).decode("ascii")


def vllm_vision_chat_completion(
    base_url: str,
    model: str,
    image_b64_jpeg: str,
    system_prompt: str,
    user_prompt: str,
    *,
    max_tokens: int = 1024,
    temperature: float = 0.0,
    timeout_sec: float = 120.0,
    enable_thinking: bool = False,
) -> str:
    """OpenAI-compatible multimodal chat completion with top-level chat_template_kwargs."""
    payload: Dict[str, Any] = {
        "model": model,
        "messages": [
            {"role": "system", "content": system_prompt},
            {
                "role": "user",
                "content": [
                    {"type": "image_url", "image_url": {"url": f"data:image/jpeg;base64,{image_b64_jpeg}"}},
                    {"type": "text", "text": user_prompt},
                ],
            },
        ],
        "max_tokens": int(max_tokens),
        "temperature": float(temperature),
        "chat_template_kwargs": {"enable_thinking": bool(enable_thinking)},
    }
    req = urllib.request.Request(
        base_url.rstrip("/") + "/chat/completions",
        data=json.dumps(payload).encode("utf-8"),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout_sec) as resp:
            body = json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        err_text = exc.read().decode("utf-8", errors="replace")[:500] if hasattr(exc, "read") else str(exc)
        raise RuntimeError(f"vLLM vision HTTP {exc.code}: {err_text}") from exc
    msg = body["choices"][0]["message"]
    content = msg.get("content")
    if isinstance(content, list):
        content = "".join(part.get("text", "") for part in content if isinstance(part, dict))
    return ds.strip_thinking_tags(str(content or ""))


def from_pretrained_with_dtype(
    cls_obj: Any,
    model_id: str,
    *,
    dtype: Any,
    **kwargs: Any,
) -> Any:
    """Prefer `dtype=` for transformers>=5.x, falling back to `torch_dtype=` on older versions."""
    try:
        return cls_obj.from_pretrained(model_id, dtype=dtype, **kwargs)
    except TypeError:
        return cls_obj.from_pretrained(model_id, torch_dtype=dtype, **kwargs)


class TransformersVisionBatchRunner:
    """Fallback HF BF16 SDPA vision runner when G4 vLLM ViT hits FA2/PTX driver mismatch."""

    def __init__(self, model_id: str, max_new_tokens: int = 1024) -> None:
        import torch
        from transformers import AutoModelForImageTextToText, AutoProcessor

        self.model_id = model_id
        self.max_new_tokens = max_new_tokens
        self.processor = AutoProcessor.from_pretrained(model_id, trust_remote_code=True)
        try:
            self.model = from_pretrained_with_dtype(
                AutoModelForImageTextToText,
                model_id,
                dtype=torch.bfloat16,
                device_map="auto",
                attn_implementation="sdpa",
                trust_remote_code=True,
            ).eval()
        except Exception:
            self.model = from_pretrained_with_dtype(
                AutoModelForImageTextToText,
                model_id,
                dtype=torch.bfloat16,
                device_map="auto",
                trust_remote_code=True,
            ).eval()

    def infer_one(self, image_path: str, system_prompt: str, user_prompt: str) -> str:
        import torch

        img = open_upright_rgb(image_path)
        if max(img.size) > 1280:
            scale = 1280.0 / float(max(img.size))
            resample = Image.Resampling.BICUBIC if hasattr(Image, "Resampling") else Image.BICUBIC
            img = img.resize((max(56, int(round(img.width * scale))), max(56, int(round(img.height * scale)))), resample=resample)
        messages = [
            {"role": "system", "content": [{"type": "text", "text": system_prompt}]},
            {"role": "user", "content": [{"type": "image", "image": img}, {"type": "text", "text": user_prompt}]},
        ]
        try:
            text_prompt = self.processor.apply_chat_template(
                messages, tokenize=False, add_generation_prompt=True, enable_thinking=False
            )
        except TypeError:
            text_prompt = self.processor.apply_chat_template(
                messages, tokenize=False, add_generation_prompt=True
            )
        inputs = self.processor(text=[text_prompt], images=[img], return_tensors="pt").to(self.model.device)
        with torch.inference_mode():
            out_ids = self.model.generate(
                **inputs,
                max_new_tokens=self.max_new_tokens,
                do_sample=False,
                repetition_penalty=1.0,
            )
        in_len = inputs["input_ids"].shape[1]
        gen = self.processor.batch_decode(out_ids[:, in_len:], skip_special_tokens=True)[0]
        return ds.strip_thinking_tags(gen)

    def close(self) -> None:
        import gc
        import torch

        del self.model
        del self.processor
        gc.collect()
        if torch.cuda.is_available():
            torch.cuda.empty_cache()


class VllmVisionOrTransformersSession:
    """
    Launches vLLM vision server (TRITON_ATTN + TORCH_SDPA, NO --language-model-only)
    and falls back automatically to TransformersVisionBatchRunner if vLLM ViT hits PTX errors.
    """

    def __init__(
        self,
        model_id: str,
        *,
        port: int = 8000,
        log_dir: str = "/content",
        max_model_len: int = 8192,
        gpu_memory_utilization: float = 0.88,
    ) -> None:
        self.model_id = model_id
        self.port = port
        self.log_dir = log_dir
        self.max_model_len = max_model_len
        self.gpu_memory_utilization = gpu_memory_utilization
        self.srv: Optional[ds.VllmServerGuard] = None
        self.tf_runner: Optional[TransformersVisionBatchRunner] = None
        self.backend: str = "uninitialized"

    def _probe_vllm_vision_first_frame(self, srv: Any, *, timeout_sec: float = 120.0) -> Tuple[bool, str]:
        """Sends a minimal 56x56 white JPEG probe to verify ViT + attention kernels actually execute."""
        probe_img = Image.new("RGB", (56, 56), (255, 255, 255))
        probe_b64 = image_to_base64_jpeg(probe_img, max_long_edge=56, quality=92)
        try:
            vllm_vision_chat_completion(
                f"http://127.0.0.1:{self.port}/v1",
                self.model_id,
                probe_b64,
                "You are a vision health check.",
                "Reply OK.",
                max_tokens=4,
                temperature=0.0,
                timeout_sec=timeout_sec,
                enable_thinking=False,
            )
            proc = getattr(srv, "proc", None)
            if proc is not None and proc.poll() is not None:
                raise RuntimeError(f"vLLM exited during first-frame vision probe (rc={proc.returncode})")
            print(f"[P16 VISION] First-frame 56x56 vision probe PASSED for {self.model_id} on 127.0.0.1:{self.port}")
            return True, ""
        except Exception as exc:
            tail_fn = getattr(srv, "_tail_log", None)
            if callable(tail_fn):
                log_prefix = getattr(srv, "log_prefix", "vllm_p16_vis")
                log_path = os.path.join(self.log_dir, f"{log_prefix}_{self.port}.log")
                try:
                    tail_fn(log_path, lines=80)
                except Exception:
                    pass
            print(f"[P16 VISION WARN] First-frame 56x56 vision probe FAILED for {self.model_id}: {exc}")
            return False, str(exc)

    def start(self) -> "VllmVisionOrTransformersSession":
        limit_mm = json.dumps({"image": 1})
        base_args = [
            "--attention-backend",
            "TRITON_ATTN",
            "--mm-encoder-attn-backend",
            "TORCH_SDPA",
            "--max-num-seqs",
            "64",
            "--limit-mm-per-prompt",
            limit_mm,
        ]
        srv = ds.VllmServerGuard(
            self.model_id,
            port=self.port,
            log_prefix="vllm_p16_vis",
            extra_args=base_args,
            gpu_memory_utilization=self.gpu_memory_utilization,
            max_model_len=self.max_model_len,
            max_num_seqs=64,
            log_dir=self.log_dir,
        )
        if srv.start(timeout_sec=600.0):
            self.srv = srv
            probe_ok, _ = self._probe_vllm_vision_first_frame(srv)
            if probe_ok:
                self.backend = "vllm"
                return self
            self.stop()
        else:
            tail = srv.last_log_tail or ""
            srv.stop()
            if "unrecognized arguments" in tail and "--mm-encoder-attn-backend" in tail:
                args_no_mm = [a for a in base_args if a not in ("--mm-encoder-attn-backend", "TORCH_SDPA")]
                srv2 = ds.VllmServerGuard(
                    self.model_id,
                    port=self.port,
                    log_prefix="vllm_p16_vis_nomm",
                    extra_args=args_no_mm,
                    gpu_memory_utilization=self.gpu_memory_utilization,
                    max_model_len=self.max_model_len,
                    max_num_seqs=64,
                    log_dir=self.log_dir,
                )
                if srv2.start(timeout_sec=600.0):
                    self.srv = srv2
                    probe_ok2, _ = self._probe_vllm_vision_first_frame(srv2)
                    if probe_ok2:
                        self.backend = "vllm"
                        return self
                    self.stop()
                else:
                    srv2.stop()

        print(
            f"[P16 VISION] vLLM vision server unavailable or failed first-frame probe for {self.model_id}; "
            "falling back to Transformers BF16 SDPA ..."
        )
        self.tf_runner = TransformersVisionBatchRunner(self.model_id)
        self.backend = "transformers_sdpa"
        return self

    def infer_image(
        self,
        image_path: str,
        system_prompt: str,
        user_prompt: str,
        *,
        max_tokens: int = 1024,
    ) -> str:
        if self.backend == "vllm" and self.srv is not None:
            b64 = image_to_base64_jpeg(image_path, max_long_edge=1280, quality=92)
            return vllm_vision_chat_completion(
                f"http://127.0.0.1:{self.port}/v1",
                self.model_id,
                b64,
                system_prompt,
                user_prompt,
                max_tokens=max_tokens,
                temperature=0.0,
            )
        if self.tf_runner is not None:
            return self.tf_runner.infer_one(image_path, system_prompt, user_prompt)
        raise RuntimeError("Vision session not started")

    def stop(self) -> None:
        if self.srv is not None:
            self.srv.stop()
            self.srv = None
        if self.tf_runner is not None:
            self.tf_runner.close()
            self.tf_runner = None
        self.backend = "stopped"

    def __enter__(self) -> "VllmVisionOrTransformersSession":
        return self.start()

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.stop()
