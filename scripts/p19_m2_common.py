#!/usr/bin/env python3
"""
DKApp P19 Milestone 2 Shared Utilities:
  - Pinned M1.1 SHA-256 verification (7 immutable/locked assets)
  - 1:1 `split_into_translation_chunks(maxChunkChars=260)` mirror of `DictionaryAiHelper.kt:191-210`
  - 4D Seed Grid (`domain × phenomenon × channel × direction`) assignment & coverage matrix
  - Cross-eval `DecontaminationIndex` (exact + char 5-gram Jaccard <= 0.50 + phash <= 10 + barcode)
  - Token-normalized sample-weighted CE loss (`token_normalized_weighted_ce_loss`)
  - Dynamic dataset sizing (`compute_dynamic_mix_targets`) & atomic `.part` + `.sha256` I/O
"""

from __future__ import annotations

import hashlib
import json
import os
import re
from collections import Counter
from pathlib import Path
from typing import Any, Dict, Iterable, List, Mapping, Optional, Sequence, Set, Tuple

PROMPT_VERSION = "hymt3_p19_bos120000_v1"

REQUIRED_PROVENANCE_FIELDS: Tuple[str, ...] = (
    "source",
    "generator_model",
    "prompt_version",
    "seed_cell",
    "filter_trace",
    "created_at",
)

PINNED_M2_SHA256: Dict[str, str] = {
    "dk_proper_nouns_core.db": "403ac966fdd6fdd6163af8434d82c47a65ddd315657ae20beb92f8c658476209",
    "dk_proper_nouns_off_aux.db": "208c68bfdfebf4a73677b87985ba895b42517cef1f33907e9e72093a2249116a",
    "p19_glossary_eval_100.json": "72e7b29a3108207f595d7872f857ef568c838830e728ba9c48aaa62693eee56a",
    "p19_floor_probe.jsonl": "b3bd848a602515ee3a54f9e7924cba0d2dd2a7b40794760f6426b41027281335",
    "dk_lexicon_full_p14.db": "c6f234ad67452ca8a70aa77a759f32ba7a1a3b84e333e900917e3077c9d6023c",
    "dk_ocr_aux.db": "c0b205321d5cc234cacefddcbd294921f10417ac616278d06484b06e8e761da9",
    "p17_mt_eval_fixes.py": "8b2535d97e86df10b62b0e9aece99dd78d4b521f8378a74ea5bc9a665eea69ee",
}

_BARCODE_RE = re.compile(r"off[_-](\d{8,14})")
_FLOOR_TEXT_RE = re.compile(r"\b(?:\d+\.\s*sal|stuen|st\.\s*(?:th|tv|mf)?|kælderen|kælder)\b", re.IGNORECASE)
_NEGATION_RE = re.compile(r"\b(?:ikke|aldrig|ingen|intet|uden|hverken|nej|not|never|no)\b", re.IGNORECASE)
_NUMBER_RE = re.compile(r"\d+(?:[.,:/-]\d+)*")


def compute_sha256(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as rf:
        while True:
            blk = rf.read(4 * 1024 * 1024)
            if not blk:
                break
            h.update(blk)
    return h.hexdigest().lower()


def write_sha256_sidecar(path: Path) -> str:
    sha = compute_sha256(path)
    sidecar = Path(str(path) + ".sha256")
    tmp = Path(str(sidecar) + ".part")
    tmp.write_bytes(f"{sha}  {path.name}\n".encode("utf-8"))
    os.replace(tmp, sidecar)
    return sha


def verify_sha256_sidecar(path: Path, min_bytes: int = 16) -> bool:
    sidecar = Path(str(path) + ".sha256")
    if not path.is_file() or not sidecar.is_file() or path.stat().st_size < min_bytes:
        return False
    parts = sidecar.read_text(encoding="utf-8").strip().split()
    if not parts or len(parts[0]) != 64:
        return False
    return compute_sha256(path) == parts[0].lower()


def atomic_write_bytes(path: Path, data: bytes, *, write_sha256: bool = True) -> str:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = Path(str(path) + ".part")
    with open(tmp, "wb") as wf:
        wf.write(data)
        wf.flush()
        os.fsync(wf.fileno())
    os.replace(tmp, path)
    return write_sha256_sidecar(path) if write_sha256 else compute_sha256(path)


def atomic_write_json(path: Path, obj: Any, *, write_sha256: bool = True) -> str:
    return atomic_write_bytes(
        path,
        (json.dumps(obj, ensure_ascii=False, indent=2) + "\n").encode("utf-8"),
        write_sha256=write_sha256,
    )


def atomic_write_jsonl(path: Path, rows: Sequence[Mapping[str, Any]], *, write_sha256: bool = True) -> str:
    payload = "".join(json.dumps(r, ensure_ascii=False) + "\n" for r in rows).encode("utf-8")
    return atomic_write_bytes(path, payload, write_sha256=write_sha256)


def load_jsonl_safe(path: Path) -> List[Dict[str, Any]]:
    rows: List[Dict[str, Any]] = []
    if not path.is_file():
        return rows
    with open(path, "r", encoding="utf-8", errors="replace") as rf:
        for line in rf:
            s = line.strip()
            if not s:
                continue
            try:
                obj = json.loads(s)
                if isinstance(obj, dict):
                    rows.append(obj)
            except json.JSONDecodeError:
                continue
    return rows


def verify_p19_m2_pinned_assets(
    *,
    repo_root: Path,
    sidecar_dir: Path,
    lexicon_db: Path,
    ocr_aux_db: Path,
) -> Dict[str, str]:
    """Hard-verify all 7 pinned M1.1 & immutable baseline SHA-256s at script entry."""
    checks: Dict[str, Path] = {
        "dk_proper_nouns_core.db": sidecar_dir / "dk_proper_nouns_core.db",
        "dk_proper_nouns_off_aux.db": sidecar_dir / "dk_proper_nouns_off_aux.db",
        "p19_glossary_eval_100.json": repo_root / "p19_eval_sets" / "p19_glossary_eval_100.json",
        "p19_floor_probe.jsonl": repo_root / "p19_eval_sets" / "p19_floor_probe.jsonl",
        "dk_lexicon_full_p14.db": lexicon_db,
        "dk_ocr_aux.db": ocr_aux_db,
        "p17_mt_eval_fixes.py": repo_root / "scripts" / "p17_mt_eval_fixes.py",
    }
    verified: Dict[str, str] = {}
    for name, path in checks.items():
        if not path.is_file():
            raise FileNotFoundError(f"Pinned asset missing: {path}")
        actual = compute_sha256(path)
        expected = PINNED_M2_SHA256[name]
        if actual != expected:
            raise RuntimeError(f"Pinned SHA-256 mismatch for {name} ({path}): got {actual}, expected {expected}")
        verified[name] = actual
    return verified


def norm_key(text: str) -> str:
    return re.sub(r"\s+", " ", str(text or "").strip().lower())


def split_into_translation_chunks(text: str, max_chunk_chars: int = 260) -> List[str]:
    """1:1 Python mirror of `DictionaryAiHelper.kt:191-210` (`splitIntoTranslationChunks`)."""
    lines = [ln.strip() for ln in str(text or "").replace("\r\n", "\n").split("\n") if ln.strip()]
    if not lines:
        return []
    out: List[str] = []
    cur: List[str] = []
    cur_len = 0
    for ln in lines:
        add_len = len(ln) if not cur else (1 + len(ln))
        if cur and cur_len + add_len > max_chunk_chars:
            out.append("\n".join(cur))
            cur = [ln]
            cur_len = len(ln)
        else:
            cur.append(ln)
            cur_len += add_len
    if cur:
        out.append("\n".join(cur))
    return out


def extract_barcode(identifier: str) -> str:
    m = _BARCODE_RE.search(str(identifier or ""))
    return m.group(1).lstrip("0") if m else ""


def phash_hamming(h1: str, h2: str) -> int:
    try:
        return bin(int(h1, 16) ^ int(h2, 16)).count("1")
    except Exception:
        return 999


def _char_5grams(norm_txt: str) -> Set[str]:
    if len(norm_txt) <= 5:
        return {norm_txt} if norm_txt else set()
    return {norm_txt[i : i + 5] for i in range(len(norm_txt) - 4)}


class DecontaminationIndex:
    """Exact + char 5-gram Jaccard (> 0.50) + phash (<= 10) + barcode decontamination index."""

    def __init__(self, *, jaccard_max: float = 0.50, phash_max_dist: int = 10) -> None:
        self.jaccard_max = jaccard_max
        self.phash_max_dist = phash_max_dist
        self.exact_keys: Set[str] = set()
        self.corpus_grams: List[Set[str]] = []
        self.gram_index: Dict[str, List[int]] = {}
        self.phashes: List[str] = []
        self.barcodes: Set[str] = set()

    def add_text(self, text: str) -> None:
        nk = norm_key(text)
        if not nk or nk in self.exact_keys:
            return
        self.exact_keys.add(nk)
        if len(nk) >= 12:
            gs = _char_5grams(nk)
            idx = len(self.corpus_grams)
            self.corpus_grams.append(gs)
            for g in gs:
                self.gram_index.setdefault(g, []).append(idx)

    def add_phash(self, phash: str) -> None:
        p = str(phash or "").strip().lower()
        if p:
            self.phashes.append(p)

    def add_barcode(self, identifier: str) -> None:
        bc = extract_barcode(identifier)
        if bc:
            self.barcodes.add(bc)

    def has_text_leak(self, text: str) -> Optional[str]:
        nk = norm_key(text)
        if not nk:
            return None
        if nk in self.exact_keys:
            return "exact_match"
        if len(nk) < 12:
            return None
        vg = _char_5grams(nk)
        if not vg:
            return None
        cand_counts: Dict[int, int] = {}
        for g in vg:
            for ci in self.gram_index.get(g, ()):
                cand_counts[ci] = cand_counts.get(ci, 0) + 1
        min_inter = max(1, int(len(vg) * (self.jaccard_max / (1.0 + self.jaccard_max))))
        for ci, inter in cand_counts.items():
            if inter < min_inter:
                continue
            cg = self.corpus_grams[ci]
            jacc = inter / float(max(1, len(vg) + len(cg) - inter))
            if jacc > self.jaccard_max:
                return f"5gram_jaccard:{jacc:.3f}"
        return None

    def has_image_leak(self, phash: str, identifier: str = "") -> Optional[str]:
        bc = extract_barcode(identifier)
        if bc and bc in self.barcodes:
            return f"barcode:{bc}"
        p = str(phash or "").strip().lower()
        if p and any(phash_hamming(p, ep) <= self.phash_max_dist for ep in self.phashes):
            return "phash<=10"
        return None


def load_all_eval_decontam_index(
    *,
    repo_root: Path,
    p18_dir: Path,
    p16_dir: Path,
    p82_dir: Path,
    p15_dir: Path,
    extra_eval_paths: Sequence[Path] = (),
) -> DecontaminationIndex:
    idx = DecontaminationIndex(jaccard_max=0.50, phash_max_dist=10)

    def _ingest_obj(obj: Mapping[str, Any]) -> None:
        for fld in ("src", "clean_src", "noisy_src", "target", "ref", "reference", "gold_translation", "ref_text", "gt_text"):
            if obj.get(fld):
                idx.add_text(str(obj[fld]))
        if obj.get("phash"):
            idx.add_phash(str(obj["phash"]))
        for id_fld in ("sample_id", "base_sample_id", "rel_path", "image_key"):
            if obj.get(id_fld):
                idx.add_barcode(str(obj[id_fld]))

    # 1. JSONL eval suites (including p16_wild_real_150 strictly for decontamination!)
    jsonl_files = [
        p18_dir / "p16_wild_real_150.jsonl",
        p18_dir / "p16_wild_dev_17.jsonl",
        p82_dir / "p8_2_eval_clean_pure.jsonl",
        p82_dir / "p8_2_eval_p11_aligned.jsonl",
        p15_dir / "a100_p15_eval_p12_wild.jsonl",
        repo_root / "p19_eval_sets" / "p19_floor_probe.jsonl",
        repo_root / "p15_eval_p12_wild.jsonl",
    ] + list(extra_eval_paths)

    for fp in jsonl_files:
        if not fp.is_file():
            continue
        if fp.suffix == ".json":
            data = json.loads(fp.read_text(encoding="utf-8"))
            recs = data.get("records") if isinstance(data, dict) else data
            if isinstance(recs, list):
                for r in recs:
                    if isinstance(r, dict):
                        _ingest_obj(r)
        else:
            for r in load_jsonl_safe(fp):
                _ingest_obj(r)

    # 2. JSON eval suites
    for jp in (
        repo_root / "p19_eval_sets" / "p19_glossary_eval_100.json",
        p82_dir / "p8_2_holdout_160.json",
        p16_dir / "eval_p16_gt_locked.json",
    ):
        if not jp.is_file():
            continue
        data = json.loads(jp.read_text(encoding="utf-8"))
        recs = data.get("records") if isinstance(data, dict) else data
        if isinstance(recs, list):
            for r in recs:
                if isinstance(r, dict):
                    _ingest_obj(r)

    return idx


def assign_seed_cell(
    *,
    module: str,
    src: str,
    target_lang: str,
    channel: str,
    has_floor: bool = False,
    has_glossary: bool = False,
) -> str:
    """Assign 4D seed grid cell `domain|phenomenon|channel|direction` per spec §3."""
    low = str(src or "").lower()

    # 1. Domain
    if any(w in low for w in ("tog", "bus", "station", "billet", "rejsekort", "letbane", "færge", "lufthavn", "spor", "perron", "parkering")):
        domain = "transit"
    elif any(w in low for w in ("ingrediens", "næringsindhold", "kcal", "kj", "fedt", "sukker", "salt", "økologisk", "netto", "mælk", "hvede", "allergen", "opbevares")):
        domain = "food_packaging"
    elif any(w in low for w in ("læge", "hospital", "apotek", "medicin", "tablet", "symptom", "klinik", "patient", "tandlæge", "sundhedskort", "sygehus", "recept")):
        domain = "medical"
    elif any(w in low for w in ("kommune", "borger", "skat", "folketing", "politi", "mitid", "nemkonto", "e-boks", "ansøgning", "afgørelse", "folkeregister", "pas")):
        domain = "civic"
    else:
        domain = "daily"

    # 2. Phenomenon
    if has_floor or _FLOOR_TEXT_RE.search(src or ""):
        phenom = "euro_floor"
    elif has_glossary:
        phenom = "proper_noun_glossary"
    elif _NEGATION_RE.search(low):
        phenom = "negation_polarity"
    elif _NUMBER_RE.search(low):
        phenom = "numbers_time"
    elif "\n" in (src or ""):
        phenom = "general_multiline"
    elif any(len(w) >= 14 for w in re.findall(r"[a-zæøå]{10,}", low)):
        phenom = "compound"
    else:
        phenom = "inflection"

    # 3. Direction
    tl = str(target_lang or "中文").strip()
    if tl == "中文":
        direction = "da2zh"
    elif tl == "英语":
        direction = "da2en"
    elif tl == "丹麦语":
        direction = "zh2da" if re.search(r"[\u4e00-\u9fff]", src or "") else "en2da"
    else:
        direction = "da2zh"

    return f"{domain}|{phenom}|{channel}|{direction}"


def build_seed_grid_summary(rows: Sequence[Mapping[str, Any]]) -> Dict[str, Any]:
    cells = Counter(str(r.get("seed_cell") or "unknown") for r in rows)
    by_domain = Counter()
    by_phenom = Counter()
    by_channel = Counter()
    by_dir = Counter()
    for cell, cnt in cells.items():
        parts = cell.split("|")
        if len(parts) == 4:
            d, p, c, dr = parts
            by_domain[d] += cnt
            by_phenom[p] += cnt
            by_channel[c] += cnt
            by_dir[dr] += cnt
    return {
        "unique_4d_cells": len(cells),
        "by_domain": dict(by_domain),
        "by_phenomenon": dict(by_phenom),
        "by_channel": dict(by_channel),
        "by_direction": dict(by_dir),
        "top_4d_cells": dict(cells.most_common(30)),
    }


def compute_dynamic_mix_targets(n_ocr_valid: int) -> Dict[str, int]:
    """
    Dynamic P19 mix sizing bounded by valid decontaminated OCR count `N_ocr_valid`:
      `total = min(16000, max(8000, floor(N_ocr_valid / 0.17)))`
      - `C_real_ocr_onpolicy`: 15%..20% (zero physical duplication)
      - `A_lexicon_bilingual`: <= 40% (target ~27%)
      - `B_glossary_aligned`: ~17%
      - `C_multiline_clean`: ~13.5%
      - `D1_clean_flores_multidir`: ~14.5%
      - `D2_real_asr_onpolicy`: ~10.5%
    """
    total = min(16000, max(8000, int(n_ocr_valid / 0.17)))
    c_ocr = min(n_ocr_valid, int(round(total * 0.175)))
    # If n_ocr_valid is smaller than 15% of 8000 (1200), adjust total down cleanly to preserve 15..20%
    if c_ocr < int(round(total * 0.15)):
        total = max(6000, int(c_ocr / 0.17))
    a_lex = int(round(total * 0.27))
    b_gl = int(round(total * 0.175))
    c_ml = int(round(total * 0.135))
    d1_fl = int(round(total * 0.145))
    d2_asr = max(0, total - (a_lex + b_gl + c_ocr + c_ml + d1_fl))
    return {
        "total": a_lex + b_gl + c_ocr + c_ml + d1_fl + d2_asr,
        "A_lexicon_bilingual": a_lex,
        "B_glossary_aligned": b_gl,
        "C_real_ocr_onpolicy": c_ocr,
        "C_multiline_clean": c_ml,
        "D1_clean_flores_multidir": d1_fl,
        "D2_real_asr_onpolicy": d2_asr,
    }


def token_normalized_weighted_ce_loss(logits: Any, labels: Any, sample_weights: Any) -> Any:
    """
    Exact token-normalized sample-weighted causal LM cross-entropy loss:
      loss = sum_{b,t: label!=-100} w_b * CE(logits_{b,t}, label_{b,t+1})
             / clamp_min(sum_{b,t: label!=-100} w_b, 1.0)
    """
    import torch
    import torch.nn.functional as F

    shift_logits = logits[:, :-1, :].contiguous()
    shift_labels = labels[:, 1:].contiguous()
    valid_mask = shift_labels.ne(-100)
    per_tok_ce = F.cross_entropy(
        shift_logits.view(-1, shift_logits.size(-1)),
        shift_labels.view(-1),
        ignore_index=-100,
        reduction="none",
    ).view(shift_labels.shape)

    w = sample_weights.to(device=per_tok_ce.device, dtype=torch.float32).view(-1, 1)
    tok_weights = w * valid_mask.to(dtype=torch.float32)
    denom = tok_weights.sum().clamp_min(1.0)
    return (per_tok_ce.float() * tok_weights).sum() / denom


def compute_accum_window_size(micro_idx: int, total_micro_batches: int, grad_accum: int) -> int:
    """
    Actual number of microbatches in the current gradient accumulation window:
      - Normal windows: `grad_accum`
      - Final tail window when `total_micro_batches % grad_accum != 0`: `total_micro_batches - win_start`
    Fixes the 8x tail gradient shrink when dividing the last partial window by `grad_accum`.
    """
    if grad_accum <= 0 or total_micro_batches <= 0:
        raise ValueError("grad_accum and total_micro_batches must be positive")
    win_start = (micro_idx // grad_accum) * grad_accum
    return max(1, min(grad_accum, total_micro_batches - win_start))


def evict_hf_cache_dir(model_id: str) -> List[str]:
    """
    Evict HF Hub model cache & Xet cache while respecting `HF_HOME`, `HF_HUB_CACHE`, and `HF_XET_CACHE`.
    """
    import shutil

    removed: List[str] = []
    slug = "models--" + str(model_id).replace("/", "--")
    hf_home = Path(os.environ.get("HF_HOME") or (Path.home() / ".cache" / "huggingface"))
    hub_base = Path(os.environ.get("HF_HUB_CACHE") or (hf_home / "hub"))
    xet_dir = Path(os.environ.get("HF_XET_CACHE") or (hf_home / "xet"))

    hub_dir = hub_base / slug
    if hub_dir.is_dir():
        shutil.rmtree(hub_dir, ignore_errors=True)
        removed.append(str(hub_dir))
        print(f"[HF EVICT] Removed hub cache: {hub_dir}", flush=True)
    if xet_dir.is_dir():
        shutil.rmtree(xet_dir, ignore_errors=True)
        removed.append(str(xet_dir))
        print(f"[HF EVICT] Removed xet cache: {xet_dir}", flush=True)
    return removed


def should_apply_kl_anchor(row: Mapping[str, Any]) -> bool:
    """
    Directional Asymmetric Functional KL Anchor predicate:
      - Applies ONLY to clean, single-line, non-glossary, non-floor, non-num_clock rows in:
        1) `DA -> EN` (`target_lang in ("英语", "English")`)
        2) `ZH -> DA` (`target_lang == "丹麦语"` and source contains CJK)
      - All `DA -> ZH` / OCR / ASR / floor / glossary / num_clock rows get `beta=0.0`.
    """
    if row.get("is_multiline"):
        return False
    mod = str(row.get("module") or "")
    if mod in ("C_real_ocr_onpolicy", "D2_real_asr_onpolicy", "B_glossary_aligned"):
        return False
    if row.get("glossary"):
        return False
    src = str(row.get("src") or "")
    if "\n" in src:
        return False
    src_tag = str(row.get("source") or "")
    if "num_clock" in src_tag or "floor" in src_tag or "euro_floor" in str(row.get("seed_cell") or ""):
        return False
    tl = str(row.get("target_lang") or "")
    if tl in ("英语", "English"):
        return True
    if tl == "丹麦语" and bool(_CJK_RE_COMMON.search(src)):
        return True
    return False


_CJK_RE_COMMON = re.compile(r"[\u4e00-\u9fff]")


def token_normalized_ce_plus_kl_loss(
    logits: Any,
    labels: Any,
    sample_weights: Any,
    *,
    ref_logits_sub: Optional[Any] = None,
    kl_row_indices: Optional[Sequence[int]] = None,
    kl_beta: float = 0.0,
) -> Tuple[Any, float, float]:
    """
    Compute token-normalized weighted CE loss + optional directional forward KL anchor:
      L = L_CE + beta * sum_{i in kl_row_indices, t valid} KL(p_ref || p_theta) / max(1, N_valid_batch_tokens)
    Returns `(total_loss, ce_scalar, kl_scalar)`.
    """
    import torch
    import torch.nn.functional as F

    ce_loss = token_normalized_weighted_ce_loss(logits, labels, sample_weights)
    if kl_beta <= 0.0 or ref_logits_sub is None or not kl_row_indices:
        return ce_loss, float(ce_loss.detach().cpu()), 0.0

    shift_labels = labels[:, 1:]
    valid_batch_toks = shift_labels.ne(-100).sum().to(dtype=torch.float32).clamp_min(1.0)

    idx_t = torch.tensor(list(kl_row_indices), dtype=torch.long, device=logits.device)
    stu_sub = logits.index_select(0, idx_t)[:, :-1, :].float()
    ref_sub = ref_logits_sub[:, :-1, :].detach().float()
    lbl_sub = shift_labels.index_select(0, idx_t)
    mask_sub = lbl_sub.ne(-100).unsqueeze(-1)

    log_p_stu = F.log_softmax(stu_sub, dim=-1)
    log_p_ref = F.log_softmax(ref_sub, dim=-1)
    p_ref = log_p_ref.exp()
    # Forward KL(p_ref || p_stu) = sum_v p_ref * (log p_ref - log p_stu)
    tok_kl = (p_ref * (log_p_ref - log_p_stu)).sum(dim=-1)
    kl_sum = (tok_kl * mask_sub.squeeze(-1).to(dtype=torch.float32)).sum()
    kl_term = (float(kl_beta) * kl_sum) / valid_batch_toks
    total = ce_loss + kl_term
    return total, float(ce_loss.detach().cpu()), float(kl_term.detach().cpu())


_REP_CHAR_TAIL_RE = re.compile(r"(.{3,24})\1{3,}")


def has_degenerate_repetition(text: str) -> bool:
    s = str(text or "").strip()
    if not s:
        return False
    if _REP_CHAR_TAIL_RE.search(s):
        return True
    toks = s.split()
    if len(toks) >= 12:
        last4 = tuple(toks[-4:])
        if tuple(toks[-8:-4]) == last4 and tuple(toks[-12:-8]) == last4:
            return True
    return False


def val_rules_basic(src: str, hyp: str, tl: str) -> bool:
    h = str(hyp or "").strip()
    if not h or "<think>" in h.lower():
        return False
    if has_degenerate_repetition(h):
        return False
    if any(b in h for b in ("解释：", "注：", "Note:", "Translation:")):
        return False
    if tl == "中文" and not re.search(r"[\u4e00-\u9fff]", h):
        return False
    if tl in ("英语", "丹麦语") and not re.search(r"[A-Za-zÆØÅæøå]", h):
        return False
    return True
