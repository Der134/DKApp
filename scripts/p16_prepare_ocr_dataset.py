#!/usr/bin/env python3
"""
DKApp Milestone P16 - Stage 0: Pure-CPU Dataset Collector, Hard-Case Synthesizer & .tar Packager.

Runs identically on:
  1. Free Colab CPU runtime (direct Drive write, 0 GPU cost),
  2. G4 multi-core CPU automatically when Drive has no P16 dataset yet, or
  3. Local Windows/Linux CPU (including `--mock-offline` fast contract verification).

Strictly isolated: writes ONLY to `--sync-root /content/drive/MyDrive/dkapp_p16_ocr_real/`.
"""

from __future__ import annotations

import argparse
import collections
import concurrent.futures
import dataclasses
import hashlib
import importlib.util
import io
import json
import math
import os
import random
import re
import sqlite3
import sys
import tarfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from typing import Any, Callable, Dict, Iterable, Iterator, List, Mapping, Optional, Sequence, Set, Tuple

import numpy as np
from PIL import Image, ImageDraw, ImageFilter, ImageFont

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if SCRIPT_DIR not in sys.path:
    sys.path.insert(0, SCRIPT_DIR)

import p14_p15_drive_sync as ds
import p16_ocr_common as p16

OFF_DATASET_PARQUET_URL = "hf://datasets/openfoodfacts/product-database/food.parquet"
OFF_HTTPS_PARQUET_URLS = (
    "https://huggingface.co/datasets/openfoodfacts/product-database/resolve/main/food.parquet",
    "https://huggingface.co/datasets/openfoodfacts/product-database/resolve/refs%2Fconvert%2Fparquet/default/food/0000.parquet",
)
OFF_REQUIRED_COLUMNS = (
    "code",
    "countries_tags",
    "images",
    "ingredients_text",
    "product_name",
    "lang",
)

CORD_PARQUET_URLS = (
    "https://huggingface.co/datasets/naver-clova-ix/cord-v2/resolve/refs%2Fconvert%2Fparquet/default/train/0000.parquet",
    "https://huggingface.co/datasets/naver-clova-ix/cord-v2/resolve/refs%2Fconvert%2Fparquet/default/train/0001.parquet",
)

WIKIMEDIA_CATEGORIES_DA = (
    "Bus_stop_signs_in_Denmark",
    "Movia",
    "Parking_signs_in_Denmark",
    "Informational_road_signs_in_Denmark",
    "Street_signs_in_Denmark",
    "City_limit_signs_in_Denmark",
    "Road_signs_in_Copenhagen",
    "Plaques_in_Denmark",
    "Menus_in_Denmark",
    "Shop_fronts_in_Denmark",
    "Supermarkets_in_Denmark",
    "Railway_stations_in_Denmark",
)

WIKIMEDIA_SEARCH_QUERIES_EN_ZH = (
    "restaurant menu board english",
    "street sign chinese hong kong taipei",
    "supermarket price tag english",
)

_FALLBACK_DANISH_WORDS = [
    "rugbrød", "hørfrø", "sødmælk", "skummetmælk", "kærnemælk", "fløde", "smør",
    "gulerødder", "rødbede", "kartofler", "løg", "hvidløg", "ærter", "bønner",
    "svinekød", "oksekød", "kyllingebryst", "laks", "torsk", "rejer", "sild",
    "fuldkornsrugmel", "hvedemel", "havregryn", "boghvede", "tørret", "før",
    "opbevaring", "tørt", "uåbnet", "emballage", "genanvendeligt", "affald",
    "sundhedskort", "kørekort", "rejsekort", "ungdomskort", "børnebillet",
    "åbningstider", "mandag", "lørdag", "søndag", "lukket", "afgang", "ankomst",
    "perron", "spor", "københavn", "århus", "odense", "aalborg", "esbjerg",
    "roskilde", "helsingør", "næstved", "køge", "sønderborg", "ørsted",
    "nørreport", "østerport", "værløse", "brøndbyøster", "rødovre", "tåstrup",
    "dagens", "tilbud", "rabat", "udsalg", "kvittering", "moms", "i", "alt",
    "pant", "flaske", "øl", "kaffe", "te", "kage", "wienerbrød", "kanelsnegl",
    "leverpostej", "spegepølse", "ost", "skæreost", "knækbrød", "surdej",
    "ingredienser", "næringsindhold", "energi", "kulhydrat", "sukkerarter",
    "kostfibre", "mættede", "fedtsyrer", "børn", "miljø", "forbydes", "cykler",
    "pas", "på", "hensynsfuld", "vejret", "grøntsager", "økologisk", "måltid",
]


# ---------------------------------------------------------------------------
# Helpers: HTTP / Image Validation / CPU Text Presence Detection
# ---------------------------------------------------------------------------

_WIKIMEDIA_PACE_LOCK = threading.Lock()
_WIKIMEDIA_NEXT_ALLOWED_TS = 0.0


def _is_wikimedia_url(url: str) -> bool:
    host = (urllib.parse.urlsplit(url or "").hostname or "").lower()
    return (
        host == "wikimedia.org"
        or host.endswith(".wikimedia.org")
        or host == "wikipedia.org"
        or host.endswith(".wikipedia.org")
    )


def _http_get_bytes(
    url: str,
    timeout: float = 25.0,
    headers: Optional[Dict[str, str]] = None,
    *,
    max_retries: int = 4,
    backoff_base: float = 2.0,
    min_wikimedia_interval: float = 0.65,
    urlopen_fn: Optional[Callable[..., Any]] = None,
    sleep_fn: Callable[[float], None] = time.sleep,
) -> bytes:
    """
    Fetches raw bytes with a Wikimedia-compliant User-Agent, shared thread-safe Wikimedia
    request pacing, and exponential backoff honoring Retry-After on HTTP 429 / 5xx errors.
    """
    global _WIKIMEDIA_NEXT_ALLOWED_TS

    hdrs = {"User-Agent": "DKApp-P16-DatasetPrep/1.1 (https://github.com/Der134/DKApp; offline-research)"}
    if headers:
        hdrs.update(headers)
    is_wiki = _is_wikimedia_url(url)
    open_fn = urlopen_fn or urllib.request.urlopen

    for attempt in range(max(0, int(max_retries)) + 1):
        if attempt == 0 and is_wiki and min_wikimedia_interval > 0.0:
            with _WIKIMEDIA_PACE_LOCK:
                now = time.monotonic()
                wait_for_pace = max(0.0, _WIKIMEDIA_NEXT_ALLOWED_TS - now)
                _WIKIMEDIA_NEXT_ALLOWED_TS = max(_WIKIMEDIA_NEXT_ALLOWED_TS, now) + float(min_wikimedia_interval)
            if wait_for_pace > 0.0:
                sleep_fn(min(wait_for_pace, 35.0))

        req = urllib.request.Request(url, headers=hdrs)
        try:
            with open_fn(req, timeout=timeout) as resp:
                return resp.read()
        except urllib.error.HTTPError as exc:
            is_retryable = exc.code in (429, 500, 502, 503, 504)
            if (not is_retryable) or attempt >= max_retries:
                raise
            wait_s: Optional[float] = None
            raw_ra = exc.headers.get("Retry-After") if exc.headers else None
            if raw_ra is not None:
                try:
                    wait_s = max(1.0, min(35.0, float(str(raw_ra).strip())))
                except ValueError:
                    wait_s = None
            if wait_s is None:
                wait_s = min(30.0, float(backoff_base) * (2**attempt) + random.uniform(0.25, 0.9))
            if is_wiki:
                with _WIKIMEDIA_PACE_LOCK:
                    _WIKIMEDIA_NEXT_ALLOWED_TS = max(_WIKIMEDIA_NEXT_ALLOWED_TS, time.monotonic() + wait_s)
            sleep_fn(wait_s)
        except (urllib.error.URLError, TimeoutError, ConnectionResetError):
            if attempt >= max_retries:
                raise
            wait_s = min(30.0, float(backoff_base) * (2**attempt) + random.uniform(0.25, 0.9))
            sleep_fn(wait_s)

    raise RuntimeError(f"Unreachable retry exit fetching {url}")


def _expand_scene_candidate_urls(sc: Mapping[str, Any]) -> List[str]:
    """
    Collects explicit candidate URLs (`urls`, fallback `url`) and appends alternate Wikimedia
    Special:FilePath cache endpoints so HTTP 429 on upload.wikimedia.org has a live fallback.
    """
    urls: List[str] = []

    def _add(u: Any) -> None:
        s = str(u or "").strip()
        if s and s not in urls:
            urls.append(s)

    raw_urls = sc.get("urls")
    if isinstance(raw_urls, str):
        _add(raw_urls)
    elif isinstance(raw_urls, (list, tuple)):
        for elem in raw_urls:
            _add(elem)
    _add(sc.get("url"))

    derived: List[str] = []
    for u in urls:
        m_thumb = re.match(
            r"^https?://upload\.wikimedia\.org/wikipedia/commons/thumb/[^/]+/[^/]+/([^/]+)/[^/?#]+",
            u,
        )
        if m_thumb:
            derived.append(f"https://commons.wikimedia.org/wiki/Special:FilePath/{m_thumb.group(1)}?width=1280")
            continue
        m_direct = re.match(
            r"^https?://upload\.wikimedia\.org/wikipedia/commons/(?!thumb/)[^/]+/[^/]+/([^/?#]+)",
            u,
        )
        if m_direct:
            derived.append(f"https://commons.wikimedia.org/wiki/Special:FilePath/{m_direct.group(1)}?width=1600")
    for du in derived:
        _add(du)
    return urls


def _iter_bounded_downloads(
    cands: Sequence[Dict[str, Any]],
    download_fn: Callable[[str], Optional[bytes]],
    *,
    max_workers: int,
    window_size: Optional[int] = None,
) -> Iterator[Tuple[Dict[str, Any], Optional[bytes]]]:
    """
    Sliding-window ThreadPoolExecutor downloader that keeps at most `window_size` futures queued
    and cancels remaining futures immediately when the consumer stops early (preventing pool hang).
    """
    if not cands:
        return
    workers = max(1, int(max_workers))
    win = max(workers, int(window_size or workers * 2))
    it = iter(cands)
    pending: collections.deque[Tuple[Dict[str, Any], concurrent.futures.Future[Optional[bytes]]]] = collections.deque()
    pool = concurrent.futures.ThreadPoolExecutor(max_workers=workers)
    try:
        while len(pending) < win:
            try:
                cand = next(it)
            except StopIteration:
                break
            pending.append((cand, pool.submit(download_fn, cand["url"])))
        while pending:
            cand, fut = pending.popleft()
            try:
                res = fut.result()
            except Exception:
                res = None
            try:
                nxt = next(it)
            except StopIteration:
                nxt = None
            if nxt is not None:
                pending.append((nxt, pool.submit(download_fn, nxt["url"])))
            yield cand, res
    finally:
        for _cand, fut in pending:
            fut.cancel()
        pool.shutdown(wait=False, cancel_futures=True)


def _validate_and_encode_jpeg(raw_bytes: bytes, *, min_short_edge: int = 400, max_long_edge: int = 1600) -> Optional[Tuple[bytes, int, int, str]]:
    try:
        with Image.open(io.BytesIO(raw_bytes)) as opened:
            img = p16.open_upright_rgb(opened)
    except Exception:
        return None
    w, h = img.size
    if min(w, h) < min_short_edge:
        return None
    if max(w, h) > max_long_edge:
        scale = float(max_long_edge) / float(max(w, h))
        resample = Image.Resampling.BICUBIC if hasattr(Image, "Resampling") else Image.BICUBIC
        img = img.resize((max(min_short_edge, int(round(w * scale))), max(min_short_edge, int(round(h * scale)))), resample=resample)
    ph = p16.compute_phash64(img)
    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=92)
    return buf.getvalue(), img.width, img.height, ph


_RAPID_OCR_SINGLETON: Any = None
_RAPID_OCR_PROBED = False


def _extract_rapidocr_texts(raw_output: Any) -> Optional[List[str]]:
    """
    Normalizes RapidOCR output across API generations:
      - rapidocr 3.x (`RapidOCROutput` object exposing `.txts` tuple/list or None)
      - legacy rapidocr_onnxruntime 2-tuple `(res, elapse)` where `res` items have `(box, text, score)`.
    Returns None only when `raw_output` has an unrecognized shape.
    """
    if hasattr(raw_output, "txts"):
        txts = getattr(raw_output, "txts", None)
        return [str(t).strip() for t in (txts or ()) if t is not None and str(t).strip()]
    if isinstance(raw_output, tuple) and len(raw_output) == 2:
        res, _ = raw_output
        if not res:
            return []
        out: List[str] = []
        for item in res:
            if isinstance(item, (list, tuple)) and len(item) >= 2 and item[1] is not None:
                s = str(item[1]).strip()
                if s:
                    out.append(s)
        return out
    return None


def has_readable_text_cpu(img_or_bytes: Any) -> Tuple[bool, str]:
    """
    Lightweight CPU text filter to discard blank/landscape Wikimedia photos.
    Tries rapidocr (3.x) -> rapidocr_onnxruntime (legacy) -> pytesseract -> NumPy ink stroke density fallback.
    """
    global _RAPID_OCR_SINGLETON, _RAPID_OCR_PROBED
    img = (
        p16.open_upright_rgb(io.BytesIO(img_or_bytes))
        if isinstance(img_or_bytes, (bytes, bytearray))
        else p16.open_upright_rgb(img_or_bytes)
    )
    # Resize for fast detection
    if max(img.size) > 1024:
        sc = 1024.0 / float(max(img.size))
        resample = Image.Resampling.BILINEAR if hasattr(Image, "Resampling") else Image.BILINEAR
        det_img = img.resize((max(64, int(round(img.width * sc))), max(64, int(round(img.height * sc)))), resample=resample)
    else:
        det_img = img

    if not _RAPID_OCR_PROBED:
        _RAPID_OCR_PROBED = True
        try:
            from rapidocr import RapidOCR  # type: ignore

            _RAPID_OCR_SINGLETON = RapidOCR()
        except Exception:
            try:
                from rapidocr_onnxruntime import RapidOCR  # type: ignore

                _RAPID_OCR_SINGLETON = RapidOCR()
            except Exception:
                _RAPID_OCR_SINGLETON = None

    if _RAPID_OCR_SINGLETON is not None:
        try:
            raw_out = _RAPID_OCR_SINGLETON(np.asarray(det_img))
            texts = _extract_rapidocr_texts(raw_out)
            if texts is not None:
                chars = sum(len(t) for t in texts)
                if chars >= 4:
                    return True, "rapidocr"
                return False, "rapidocr_sparse"
        except Exception:
            pass

    try:
        import pytesseract  # type: ignore

        txt = pytesseract.image_to_string(det_img, lang="eng")
        alnum = re.findall(r"[A-Za-zÆØÅæøå0-9]+", txt or "")
        return (sum(len(w) for w in alnum) >= 5), "pytesseract"
    except Exception:
        pass

    # Fallback: gradient / stroke contrast component density heuristic (zero external deps)
    arr = np.asarray(det_img.convert("L"), dtype=np.float32)
    gx = np.abs(np.diff(arr, axis=1, prepend=arr[:, :1]))
    gy = np.abs(np.diff(arr, axis=0, prepend=arr[:1, :]))
    grad = gx + gy
    strong = grad > 38.0
    # Divide image into 12x12 cells; printed signs have concentrated localized stroke cells
    h, w = strong.shape
    ch, cw = max(8, h // 12), max(8, w // 12)
    dense_cells = 0
    total_cells = 0
    for y in range(0, h - ch + 1, ch):
        for x in range(0, w - cw + 1, cw):
            total_cells += 1
            frac = float(np.mean(strong[y : y + ch, x : x + cw]))
            if 0.04 <= frac <= 0.42:
                dense_cells += 1
    ok = dense_cells >= max(3, int(0.08 * max(1, total_cells)))
    return ok, "numpy_stroke_density"


# ---------------------------------------------------------------------------
# OpenFoodFacts Column-Pruned Streaming Reader (Requirement #2)
# ---------------------------------------------------------------------------

def _split_off_barcode(code: str) -> str:
    c = str(code or "").strip()
    if not c:
        return ""
    if len(c) <= 8:
        return c
    if len(c) < 13:
        c = c.zfill(13)
    return f"{c[:3]}/{c[3:6]}/{c[6:9]}/{c[9:]}"


def _extract_off_lang_text(val: Any, preferred_langs: Sequence[str] = ("da", "main", "en")) -> str:
    if isinstance(val, str):
        return val.strip()
    if isinstance(val, dict):
        for lg in preferred_langs:
            if isinstance(val.get(lg), str) and val[lg].strip():
                return val[lg].strip()
    if isinstance(val, (list, tuple)):
        by_lang: Dict[str, str] = {}
        for item in val:
            if isinstance(item, dict):
                lg = str(item.get("lang") or "").strip().lower()
                tx = str(item.get("text") or "").strip()
                if lg and tx and lg not in by_lang:
                    by_lang[lg] = tx
        for lg in preferred_langs:
            if lg in by_lang:
                return by_lang[lg]
        for tx in by_lang.values():
            if tx:
                return tx
    return ""


def _pick_off_image_urls(code: str, images_val: Any) -> List[Tuple[str, str]]:
    """
    Returns prioritized [(image_key, url), ...] preferring Danish packaging captures:
    ingredients_da > nutrition_da > front_da > ingredients > front.
    Supports both HF Parquet list<struct{key, imgid, rev, ...}> and dict shapes.
    """
    split_code = _split_off_barcode(code)
    if not split_code:
        return []
    priority = {
        "ingredients_da": 0,
        "nutrition_da": 1,
        "front_da": 2,
        "packaging_da": 3,
        "ingredients": 4,
        "front": 5,
    }
    found: List[Tuple[int, str, str]] = []
    items: List[Tuple[str, Any]] = []
    if isinstance(images_val, (list, tuple)):
        for elem in images_val:
            if isinstance(elem, dict) and elem.get("key"):
                items.append((str(elem["key"]), elem))
    elif isinstance(images_val, dict):
        for k, v in images_val.items():
            items.append((str(k), v))

    for key, info in items:
        if key not in priority:
            continue
        if not isinstance(info, dict):
            continue
        rev = info.get("rev")
        imgid = info.get("imgid")
        if rev not in (None, "", 0, "0"):
            url = f"https://images.openfoodfacts.org/images/products/{split_code}/{key}.{rev}.full.jpg"
        elif imgid not in (None, ""):
            url = f"https://images.openfoodfacts.org/images/products/{split_code}/{imgid}.jpg"
        else:
            continue
        found.append((priority[key], key, url))
    found.sort(key=lambda x: x[0])
    return [(k, u) for _, k, u in found]


def _is_danish_country_tags(countries: Any) -> bool:
    if not countries:
        return False
    if isinstance(countries, str):
        countries = [countries]
    elif not isinstance(countries, (list, tuple, set)):
        return False
    return any(str(c).lower() in ("en:denmark", "da:danmark", "denmark") for c in countries)


def _format_off_row(row: Mapping[str, Any]) -> Optional[Dict[str, Any]]:
    if not _is_danish_country_tags(row.get("countries_tags")):
        return None
    code = str(row.get("code") or "").strip()
    img_urls = _pick_off_image_urls(code, row.get("images"))
    if not img_urls:
        return None
    key, url = img_urls[0]
    ing_da = _extract_off_lang_text(row.get("ingredients_text"), ("da", "main", "en"))
    prod_name = _extract_off_lang_text(row.get("product_name"), ("da", "main", "en"))
    return {
        "code": code,
        "image_key": key,
        "url": url,
        "ingredients_text_da": ing_da,
        "product_name": prod_name,
        "lang": str(row.get("lang") or ""),
    }


def iter_openfoodfacts_danish_records(
    parquet_source: Any = None,
    *,
    columns: Sequence[str] = OFF_REQUIRED_COLUMNS,
    batch_size: int = 4096,
    max_candidates: int = 12000,
    parquet_file_factory: Optional[Callable[[Any], Any]] = None,
) -> Iterator[Dict[str, Any]]:
    """
    Streams ONLY pruned required columns row-group/batch-by-batch from OpenFoodFacts `food.parquet`.
    Uses two-stage row-group filtering when `num_row_groups` + `read_row_group` are available (reading
    only `countries_tags` first and calling `.take(dk_indices)` on remaining pruned columns only for
    row groups with Danish rows), falling back to `iter_batches(columns=selected_cols)`.
    """
    if parquet_file_factory is None:
        import pyarrow.parquet as pq  # type: ignore

        def _open_pq_file(target: Any, **kw: Any) -> Any:
            try:
                return pq.ParquetFile(target, pre_buffer=True, buffer_size=16 * 1024 * 1024, **kw)
            except TypeError:
                return pq.ParquetFile(target, **kw)

        def _default_factory(src: Any) -> Any:
            if src is None or (isinstance(src, str) and src.startswith("hf://")):
                from huggingface_hub import HfFileSystem  # type: ignore

                fs = HfFileSystem()
                if isinstance(src, str) and src.startswith("hf://"):
                    rel = src[len("hf://") :]
                    return _open_pq_file(rel, filesystem=fs)
                # Prefer direct parquet food/0000.parquet if food.parquet root missing
                try:
                    return _open_pq_file("datasets/openfoodfacts/product-database/food.parquet", filesystem=fs)
                except Exception:
                    return _open_pq_file(
                        "datasets/openfoodfacts/product-database/refs/convert/parquet/default/food/0000.parquet",
                        filesystem=fs,
                    )
            return _open_pq_file(src)

        parquet_file_factory = _default_factory

    pf = parquet_file_factory(parquet_source)
    schema_names = list(getattr(getattr(pf, "schema_arrow", None), "names", None) or pf.schema.names)
    selected_cols = [c for c in columns if c in schema_names]
    if "code" not in selected_cols or "countries_tags" not in selected_cols or "images" not in selected_cols:
        raise RuntimeError(
            f"OpenFoodFacts Parquet schema missing essential columns; projected={selected_cols}, available={schema_names}"
        )

    num_rgs_raw = getattr(pf, "num_row_groups", None)
    read_rg_fn = getattr(pf, "read_row_group", None)
    use_two_stage_rg = (
        isinstance(num_rgs_raw, int) and not isinstance(num_rgs_raw, bool) and num_rgs_raw >= 0 and callable(read_rg_fn)
    )

    emitted = 0
    if use_two_stage_rg:
        total_rgs = int(num_rgs_raw)
        t0 = time.monotonic()
        last_log = t0
        scanned_rows = 0
        for rg_idx in range(total_rgs):
            tag_tbl = read_rg_fn(rg_idx, columns=["countries_tags"])
            if hasattr(tag_tbl, "column"):
                countries_list = tag_tbl.column("countries_tags").to_pylist()
            else:
                countries_list = [r.get("countries_tags") for r in tag_tbl.to_pylist()]
            scanned_rows += len(countries_list)
            dk_indices = [idx for idx, c_val in enumerate(countries_list) if _is_danish_country_tags(c_val)]
            if dk_indices:
                dk_tbl = read_rg_fn(rg_idx, columns=selected_cols)
                dk_rows = dk_tbl.take(dk_indices).to_pylist()
                for row in dk_rows:
                    rec = _format_off_row(row)
                    if rec is None:
                        continue
                    yield rec
                    emitted += 1
                    if max_candidates > 0 and emitted >= max_candidates:
                        now = time.monotonic()
                        print(
                            f"[P16 PREP OFF SCAN] rg={rg_idx + 1}/{total_rgs} scanned={scanned_rows} "
                            f"dk_cands={emitted} elapsed={now - t0:.1f}s",
                            flush=True,
                        )
                        return
            now = time.monotonic()
            if (rg_idx + 1) % 15 == 0 or (now - last_log) >= 10.0 or (rg_idx + 1) == total_rgs:
                print(
                    f"[P16 PREP OFF SCAN] rg={rg_idx + 1}/{total_rgs} scanned={scanned_rows} "
                    f"dk_cands={emitted} elapsed={now - t0:.1f}s",
                    flush=True,
                )
                last_log = now
        return

    for batch in pf.iter_batches(batch_size=int(batch_size), columns=selected_cols):
        rows = batch.to_pylist()
        for row in rows:
            rec = _format_off_row(row)
            if rec is None:
                continue
            yield rec
            emitted += 1
            if max_candidates > 0 and emitted >= max_candidates:
                return


# ---------------------------------------------------------------------------
# Load P12 Baseline 7 Wild Scenes + Wikimedia + CORD-v2 Collectors
# ---------------------------------------------------------------------------

def _coerce_scene_to_dict(raw_item: Any) -> Dict[str, Any]:
    if dataclasses.is_dataclass(raw_item) and not isinstance(raw_item, type):
        return dataclasses.asdict(raw_item)
    if isinstance(raw_item, Mapping):
        return dict(raw_item)
    out: Dict[str, Any] = {}
    for attr in (
        "id",
        "scene_id",
        "name",
        "short_label",
        "title",
        "url",
        "urls",
        "image_url",
        "src_url",
        "local_path",
        "image_path",
        "ground_truth",
        "gt",
        "expected_text",
        "is_full_transcription_gt",
        "hard_target_terms",
        "danish_aeoa_words",
    ):
        if hasattr(raw_item, attr):
            out[attr] = getattr(raw_item, attr)
    return out


def _extract_scene_urls(item: Mapping[str, Any]) -> List[str]:
    urls_list: List[str] = []
    raw_urls = item.get("urls")
    if isinstance(raw_urls, str):
        u = raw_urls.strip()
        if u:
            urls_list.append(u)
    elif isinstance(raw_urls, (list, tuple)):
        for elem in raw_urls:
            u = str(elem or "").strip()
            if u and u not in urls_list:
                urls_list.append(u)
    for k in ("url", "image_url", "src_url"):
        u = str(item.get(k) or "").strip()
        if u and u not in urls_list:
            urls_list.append(u)
    return urls_list


def load_p12_wild_scenes(retest_script_path: Optional[str] = None) -> List[Dict[str, Any]]:
    """
    Loads the immutable original P12 7 wild Danish test scenes from
    MyDrive/dkapp_p12_ocr/colab_p12_xiaomi_retest.py (fallback to local dkapp_p12_ocr/wild_samples).
    """
    script = retest_script_path or p16.DEFAULT_P12_RETEST_SCRIPT
    if script and os.path.isfile(script):
        spec = importlib.util.spec_from_file_location("colab_p12_xiaomi_retest", script)
        if spec is None or spec.loader is None:
            raise RuntimeError(f"Failed to import spec from {script}")
        mod = importlib.util.module_from_spec(spec)
        # Register module before exec_module so Python 3.13+ `from __future__ import annotations`
        # + @dataclasses.dataclass can resolve cls.__module__ in sys.modules cleanly.
        sys.modules[spec.name] = mod
        try:
            spec.loader.exec_module(mod)  # type: ignore
        except Exception:
            sys.modules.pop(spec.name, None)
            raise
        if not hasattr(mod, "get_wild_danish_scenes"):
            raise RuntimeError(f"{script} does not expose get_wild_danish_scenes()")
        raw_scenes = mod.get_wild_danish_scenes()
        if isinstance(raw_scenes, dict):
            raw_list = []
            for k, v in raw_scenes.items():
                if dataclasses.is_dataclass(v) and not isinstance(v, type):
                    raw_list.append({"id": k, **dataclasses.asdict(v)})
                elif isinstance(v, Mapping):
                    raw_list.append({"id": k, **dict(v)})
                else:
                    raw_list.append({"id": k, "url": str(v)})
        else:
            raw_list = [_coerce_scene_to_dict(elem) for elem in raw_scenes]
        normalized: List[Dict[str, Any]] = []
        for idx, item in enumerate(raw_list):
            sid = str(item.get("scene_id") or item.get("id") or item.get("name") or f"wild_{idx + 1:02d}")
            gt = str(item.get("ground_truth") or item.get("gt") or item.get("expected_text") or "").strip()
            urls_list = _extract_scene_urls(item)
            url = urls_list[0] if urls_list else ""
            local_p = str(item.get("local_path") or item.get("image_path") or "").strip()
            is_full_gt = bool(item.get("is_full_transcription_gt", True))
            hard_terms = list(item.get("hard_target_terms") or p16.extract_hard_target_terms(gt))
            aeoa_words = list(item.get("danish_aeoa_words") or p16.extract_danish_aeoa_words(gt))
            normalized.append(
                {
                    "sample_id": sid,
                    "short_label": str(item.get("short_label") or ""),
                    "title": str(item.get("title") or ""),
                    "scene_group": "p12_orig_7",
                    "gt_immutable": True,
                    "gt_status": "locked_human",
                    "ground_truth": gt,
                    "is_full_transcription_gt": is_full_gt,
                    "hard_target_terms": hard_terms,
                    "danish_aeoa_words": aeoa_words,
                    "urls": urls_list,
                    "url": url,
                    "local_path": local_p,
                }
            )
        if not normalized:
            raise RuntimeError(f"get_wild_danish_scenes() in {script} returned empty list")
        print(f"[P16 EVAL] Loaded {len(normalized)} immutable P12 wild scenes from {script}")
        return normalized

    # Fallback: local dkapp_p12_ocr/wild_samples/ when retest script is not mounted locally
    local_dir = os.path.abspath("dkapp_p12_ocr/wild_samples")
    out: List[Dict[str, Any]] = []
    if os.path.isdir(local_dir):
        for fn in sorted(os.listdir(local_dir)):
            if fn.lower().endswith((".jpg", ".jpeg", ".png")):
                sid = os.path.splitext(fn)[0]
                out.append(
                    {
                        "sample_id": sid,
                        "scene_group": "p12_orig_7",
                        "gt_immutable": True,
                        "gt_status": "pending_adjudication",
                        "ground_truth": "",
                        "is_full_transcription_gt": True,
                        "hard_target_terms": [],
                        "danish_aeoa_words": [],
                        "urls": [],
                        "url": "",
                        "local_path": os.path.join(local_dir, fn),
                    }
                )
    print(f"[P16 EVAL WARN] {script} not found; loaded {len(out)} local wild samples from {local_dir}")
    return out


def _find_local_p12_scene_path(
    sid: str,
    sc: Mapping[str, Any],
    *,
    retest_script_path: Optional[str] = None,
    cache_dir: Optional[str] = None,
) -> Optional[str]:
    cand_paths: List[str] = []
    explicit = str(sc.get("local_path") or "").strip()
    if explicit:
        cand_paths.append(explicit)

    search_dirs: List[str] = []
    if cache_dir:
        search_dirs.append(cache_dir)
    if retest_script_path:
        base_dir = os.path.dirname(os.path.abspath(retest_script_path))
        search_dirs.extend(
            [
                base_dir,
                os.path.join(base_dir, "wild_samples"),
                os.path.join(base_dir, "images"),
                os.path.join(base_dir, "cache"),
            ]
        )
    search_dirs.append(os.path.abspath("dkapp_p12_ocr/wild_samples"))

    for d in search_dirs:
        if not d:
            continue
        for ext in (".jpg", ".jpeg", ".png"):
            cand_paths.append(os.path.join(d, f"{sid}{ext}"))

    for p in cand_paths:
        if p and os.path.isfile(p):
            return p
    return None


def _fetch_p12_wild_scenes_for_eval(
    p12_scenes: Sequence[Mapping[str, Any]],
    *,
    http_get_fn: Optional[Callable[[str, float], bytes]] = None,
    require_min_count: int = 7,
    retest_script_path: Optional[str] = None,
    cache_dir: Optional[str] = None,
) -> Tuple[List[Tuple[str, bytes]], Dict[str, str], List[Dict[str, Any]]]:
    """
    Fetches and validates every P12 baseline wild scene, trying local/cached paths first and then all
    mirror URLs (including Special:FilePath Wikimedia fallbacks) with retry backoff.
    Raises RuntimeError if any expected p12_orig_7 scene fails to download/validate.
    """
    eval_tar_entries: List[Tuple[str, bytes]] = []
    eval_hashes: Dict[str, str] = {}
    eval_gt_records: List[Dict[str, Any]] = []
    failed_ids: List[str] = []

    if cache_dir:
        os.makedirs(cache_dir, exist_ok=True)

    for sc in p12_scenes:
        sid = str(sc["sample_id"])
        val: Optional[Tuple[bytes, int, int, str]] = None

        local_p = _find_local_p12_scene_path(
            sid, sc, retest_script_path=retest_script_path, cache_dir=cache_dir
        )
        if local_p:
            try:
                with open(local_p, "rb") as rf:
                    val = _validate_and_encode_jpeg(rf.read(), min_short_edge=200)
            except Exception as exc:
                print(f"[P16 EVAL WARN] Failed reading local {sid} ({local_p}): {exc}")

        if val is None:
            candidate_urls = _expand_scene_candidate_urls(sc)
            for cand_url in candidate_urls:
                try:
                    if http_get_fn is not None:
                        raw_bytes = http_get_fn(cand_url, 30.0)
                    else:
                        raw_bytes = _http_get_bytes(cand_url, timeout=30.0, max_retries=5, backoff_base=2.5)
                    cand_val = _validate_and_encode_jpeg(raw_bytes, min_short_edge=200)
                    if cand_val is not None:
                        val = cand_val
                        if cache_dir:
                            ds.atomic_write_bytes(os.path.join(cache_dir, f"{sid}.jpg"), cand_val[0], write_sha256=False)
                        break
                    print(f"[P16 EVAL WARN] Invalid/small image for {sid} from mirror ({cand_url})")
                except Exception as exc:
                    print(f"[P16 EVAL WARN] Mirror failed for {sid} ({cand_url}): {exc}")

        if val is None:
            failed_ids.append(sid)
            continue

        jb, w, h, ph = val
        rel_p = f"eval/{sid}.jpg"
        eval_tar_entries.append((rel_p, jb))
        eval_hashes[sid] = ph
        eval_gt_records.append(
            {
                **dict(sc),
                "is_full_transcription_gt": bool(sc.get("is_full_transcription_gt", True)),
                "rel_path": rel_p,
                "phash": ph,
                "width": w,
                "height": h,
            }
        )

    if len(p12_scenes) < require_min_count or len(eval_gt_records) != len(p12_scenes) or failed_ids:
        raise RuntimeError(
            f"p12_orig_7 completeness gate failed: packaged {len(eval_gt_records)}/{len(p12_scenes)} "
            f"(require_min_count={require_min_count}), failed_ids={failed_ids}"
        )
    return eval_tar_entries, eval_hashes, eval_gt_records


def is_excluded_wikimedia_category(cat_title: str) -> bool:
    """Excludes Diagrams_of_*, SVG_*, and non-photo diagram subcategories."""
    norm = (cat_title or "").strip()
    if norm.lower().startswith("category:"):
        norm = norm[len("category:") :]
    norm = re.sub(r"[\s_]+", "_", norm).strip("_").lower()
    if not norm:
        return True
    return (
        "diagrams_of_" in norm
        or norm.startswith("svg_")
        or "_svg_" in norm
        or norm.endswith("_svg")
        or "pictograms_of_" in norm
        or norm.startswith("vector_")
    )


def is_real_photo_wikimedia_file(title: str, mime: str, url: str) -> bool:
    """
    Filters Wikimedia Commons files strictly to real camera photos:
    rejects .svg / .svg.png rasterized thumbnails, vector diagrams, PDFs, GIFs, etc.
    """
    t_low = (title or "").strip().lower()
    m_low = (mime or "").strip().lower()
    u_low = (url or "").strip().lower()
    if not t_low or not u_low:
        return False
    if "svg" in m_low or ".svg" in t_low or ".svg" in u_low:
        return False
    if t_low.endswith((".pdf", ".gif", ".djvu", ".tif", ".tiff", ".ogv", ".webm")):
        return False
    if m_low in ("image/jpeg", "image/jpg", "image/webp"):
        return True
    if m_low == "image/png" or (not m_low and t_low.endswith(".png")):
        if any(tok in t_low for tok in ("diagram", "pictogram", "vector", "icon", "logo")):
            return False
        return True
    return t_low.endswith((".jpg", ".jpeg", ".webp"))


def fetch_wikimedia_candidates(
    *,
    categories: Sequence[str] = WIKIMEDIA_CATEGORIES_DA,
    search_queries: Sequence[str] = (),
    max_per_source: int = 180,
    max_depth: int = 2,
    max_subcats: int = 36,
    api_get_json_fn: Optional[Callable[[Dict[str, Any]], Dict[str, Any]]] = None,
) -> List[Dict[str, Any]]:
    candidates: List[Dict[str, Any]] = []
    seen_titles: Set[str] = set()
    api = "https://commons.wikimedia.org/w/api.php"

    def _call_api(params: Dict[str, Any]) -> Optional[Dict[str, Any]]:
        if api_get_json_fn is not None:
            return api_get_json_fn(params)
        try:
            url = api + "?" + urllib.parse.urlencode(params)
            return json.loads(_http_get_bytes(url, timeout=20.0).decode("utf-8"))
        except Exception:
            return None

    def _query_images(params: Dict[str, Any], tag: str) -> None:
        data = _call_api(params)
        if not data:
            return
        pages = (data.get("query") or {}).get("pages") or {}
        iter_pages = pages.values() if isinstance(pages, dict) else pages
        for page in iter_pages:
            title = str(page.get("title") or "")
            if not title or title in seen_titles:
                continue
            ii = (page.get("imageinfo") or [{}])[0]
            thumb_or_url = str(ii.get("thumburl") or ii.get("url") or "")
            mime = str(ii.get("mime") or "")
            w = int(ii.get("width") or 0)
            h = int(ii.get("height") or 0)
            if not is_real_photo_wikimedia_file(title, mime, thumb_or_url):
                continue
            if min(w, h) < 400 and w > 0 and h > 0:
                continue
            seen_titles.add(title)
            candidates.append(
                {
                    "title": title,
                    "url": thumb_or_url,
                    "mime": mime,
                    "source_tag": tag,
                }
            )

    visited_cats: Set[str] = set()
    queue: List[Tuple[str, int]] = []
    for raw_cat in categories:
        clean_cat = raw_cat[len("Category:") :] if raw_cat.lower().startswith("category:") else raw_cat
        if not is_excluded_wikimedia_category(clean_cat):
            norm_k = re.sub(r"[\s_]+", "_", clean_cat.strip()).lower()
            if norm_k not in visited_cats:
                visited_cats.add(norm_k)
                queue.append((clean_cat.strip(), 0))

    cand_cap = max(int(max_per_source) * 6, 1400)
    visited_count = 0
    while queue:
        cat, depth = queue.pop(0)
        if depth > 0 and len(candidates) >= cand_cap:
            break
        _query_images(
            {
                "action": "query",
                "format": "json",
                "generator": "categorymembers",
                "gcmtitle": f"Category:{cat}",
                "gcmtype": "file",
                "gcmlimit": str(min(500, max_per_source)),
                "prop": "imageinfo",
                "iiprop": "url|size|mime",
                "iiurlwidth": "1400",
            },
            f"wikimedia:{cat}",
        )
        visited_count += 1
        if visited_count % 5 == 0 or not queue:
            print(
                f"[P16 PREP WIKI API] visited={visited_count} queue={len(queue)} cands={len(candidates)}",
                flush=True,
            )
        if depth < max_depth and len(visited_cats) < max_subcats and len(candidates) < cand_cap:
            sub_data = _call_api(
                {
                    "action": "query",
                    "format": "json",
                    "list": "categorymembers",
                    "cmtitle": f"Category:{cat}",
                    "cmtype": "subcat",
                    "cmlimit": "50",
                }
            )
            sub_members = ((sub_data or {}).get("query") or {}).get("categorymembers") or []
            for sm in sub_members:
                sub_title = str(sm.get("title") or "").strip()
                if not sub_title or is_excluded_wikimedia_category(sub_title):
                    continue
                sub_clean = sub_title[len("Category:") :] if sub_title.lower().startswith("category:") else sub_title
                norm_k = re.sub(r"[\s_]+", "_", sub_clean).lower()
                if norm_k not in visited_cats and len(visited_cats) < max_subcats:
                    visited_cats.add(norm_k)
                    queue.append((sub_clean, depth + 1))

    for q in search_queries:
        _query_images(
            {
                "action": "query",
                "format": "json",
                "generator": "search",
                "gsrsearch": f"{q} filetype:bitmap",
                "gsrnamespace": "6",
                "gsrlimit": str(min(100, max_per_source)),
                "prop": "imageinfo",
                "iiprop": "url|size|mime",
                "iiurlwidth": "1400",
            },
            f"wikimedia_search:{q}",
        )

    candidates.sort(key=lambda c: (0 if c["title"].lower().endswith((".jpg", ".jpeg")) else 1))
    return candidates


def iter_cord_replay_images(limit: int = 800) -> Iterator[Tuple[str, bytes, str]]:
    """Streams English receipt images & text GT from public CORD-v2 Parquet."""
    try:
        import pyarrow.parquet as pq  # type: ignore
        from huggingface_hub import HfFileSystem  # type: ignore

        fs = HfFileSystem()
        emitted = 0
        for shard_idx in range(4):
            rel = f"datasets/naver-clova-ix/cord-v2/refs/convert/parquet/default/train/{shard_idx:04d}.parquet"
            try:
                pf = pq.ParquetFile(rel, filesystem=fs)
            except Exception:
                continue
            for batch in pf.iter_batches(batch_size=128, columns=["image", "ground_truth"]):
                for row in batch.to_pylist():
                    img_obj = row.get("image")
                    raw = img_obj.get("bytes") if isinstance(img_obj, dict) else None
                    if not raw:
                        continue
                    gt_txt = ""
                    try:
                        gt_json = json.loads(row.get("ground_truth") or "{}")
                        gt_lines: List[str] = []
                        for ln in gt_json.get("valid_line") or []:
                            words = [str(w.get("text") or "").strip() for w in ln.get("words") or []]
                            joined = " ".join(w for w in words if w)
                            if joined:
                                gt_lines.append(joined)
                        gt_txt = "\n".join(gt_lines)
                    except Exception:
                        gt_txt = ""
                    yield f"cord_{emitted:05d}", raw, gt_txt
                    emitted += 1
                    if emitted >= limit:
                        return
    except Exception as exc:
        print(f"[P16 REPLAY WARN] CORD-v2 streaming skipped: {exc}")
        return


# ---------------------------------------------------------------------------
# Targeted Danish Hard-Case Synthetic Renderer + Optical Degradations
# ---------------------------------------------------------------------------

def _load_danish_lexicon_words(db_path: Optional[str], limit: int = 6000) -> Tuple[List[str], List[str]]:
    """Reads Danish lemmas/inflections read-only from dk_lexicon_full_p14.db; returns (all_words, aeoa_words)."""
    if not db_path or not os.path.isfile(db_path):
        aeoa = [w for w in _FALLBACK_DANISH_WORDS if any(c in "æøå" for c in w)]
        return list(_FALLBACK_DANISH_WORDS), aeoa
    try:
        conn = sqlite3.connect(f"file:{os.path.abspath(db_path)}?mode=ro", uri=True)
        try:
            cur = conn.cursor()
            rows = cur.execute(
                "SELECT lemma FROM entries WHERE lang = 'da' AND length(lemma) BETWEEN 3 AND 20 "
                "ORDER BY freq_rank ASC LIMIT ?",
                (int(limit),),
            ).fetchall()
            infl_cols = {str(r[1]) for r in cur.execute("PRAGMA table_info(inflections)").fetchall()}
            form_col = "form_lower" if "form_lower" in infl_cols else ("form" if "form" in infl_cols else None)
            if form_col is not None:
                infl = cur.execute(
                    f"SELECT {form_col} FROM inflections WHERE lang = 'da' AND length({form_col}) BETWEEN 4 AND 22 LIMIT ?",
                    (int(limit // 2),),
                ).fetchall()
            else:
                infl = []
        finally:
            conn.close()
        words = []
        seen: Set[str] = set()
        for (w,) in [*rows, *infl]:
            ws = str(w or "").strip()
            if ws and ws not in seen and re.fullmatch(r"[A-Za-zÆØÅæøå-]+", ws):
                seen.add(ws)
                words.append(ws)
        aeoa = [w for w in words if any(c in "æøåÆØÅ" for c in w)]
        if words and aeoa:
            return words, aeoa
    except Exception as exc:
        print(f"[P16 SYNTH WARN] Could not load DB vocab ({exc}); using built-in Danish vocab.")
    aeoa = [w for w in _FALLBACK_DANISH_WORDS if any(c in "æøå" for c in w)]
    return list(_FALLBACK_DANISH_WORDS), aeoa


def _find_unicode_fonts() -> Tuple[Optional[str], Optional[str], Optional[str]]:
    """Finds (sans_regular, sans_bold, mono_regular) TTF paths supporting æøåÆØÅ across Linux & Windows."""
    sans_cands = [
        "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf",
        "/usr/share/fonts/truetype/liberation/LiberationSans-Regular.ttf",
        "/usr/share/fonts/truetype/noto/NotoSans-Regular.ttf",
        r"C:\Windows\Fonts\arial.ttf",
        r"C:\Windows\Fonts\segoeui.ttf",
        r"C:\Windows\Fonts\calibri.ttf",
    ]
    bold_cands = [
        "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf",
        "/usr/share/fonts/truetype/liberation/LiberationSans-Bold.ttf",
        r"C:\Windows\Fonts\arialbd.ttf",
        r"C:\Windows\Fonts\segoeuib.ttf",
        r"C:\Windows\Fonts\calibrib.ttf",
    ]
    mono_cands = [
        "/usr/share/fonts/truetype/dejavu/DejaVuSansMono.ttf",
        "/usr/share/fonts/truetype/liberation/LiberationMono-Regular.ttf",
        r"C:\Windows\Fonts\consola.ttf",
        r"C:\Windows\Fonts\cour.ttf",
    ]
    pick = lambda xs: next((p for p in xs if os.path.isfile(p)), None)
    return pick(sans_cands), pick(bold_cands) or pick(sans_cands), pick(mono_cands) or pick(sans_cands)


def _get_font(path: Optional[str], size: int) -> Any:
    if path and os.path.isfile(path):
        try:
            return ImageFont.truetype(path, size=size)
        except Exception:
            pass
    try:
        return ImageFont.load_default(size=size)
    except TypeError:
        return ImageFont.load_default()


def _apply_optical_degradations(img: Image.Image, rng: random.Random, *, strong: bool = True) -> Image.Image:
    """
    Applies specular glare hotspots, glass ghost reflections, sinusoidal wrinkle warp,
    perspective tilt, blur and JPEG compression (uses albumentations/augraphy if installed, plus deterministic PIL/NumPy pipeline).
    """
    arr = np.asarray(img.convert("RGB"), dtype=np.float32)
    h, w, _ = arr.shape

    # 1. Optional Albumentations / Augraphy pass if installed
    try:
        import albumentations as A  # type: ignore

        aug = A.Compose(
            [
                A.RandomBrightnessContrast(brightness_limit=0.18, contrast_limit=0.18, p=0.6),
                A.GaussNoise(p=0.4) if not hasattr(A, "GaussianBlur") else A.GaussianBlur(blur_limit=(3, 3), p=0.35),
            ]
        )
        arr = aug(image=arr.astype(np.uint8))["image"].astype(np.float32)
    except Exception:
        pass

    # 2. Specular glare / flash overexposure hotspot (mimics wild_02 & wild_05)
    if rng.random() < (0.85 if strong else 0.35):
        cx = rng.uniform(0.15, 0.85) * w
        cy = rng.uniform(0.15, 0.85) * h
        rad = rng.uniform(0.16, 0.38) * min(w, h)
        ys = np.arange(h, dtype=np.float32)[:, None]
        xs = np.arange(w, dtype=np.float32)[None, :]
        dist2 = ((xs - cx) ** 2 + (ys - cy) ** 2) / max(1.0, rad * rad)
        hotspot = np.exp(-dist2)[:, :, None] * rng.uniform(55.0, 130.0)
        arr = np.clip(arr + hotspot, 0.0, 255.0)

    # 3. Semi-transparent glass / bicycle street reflection (mimics wild_03)
    if rng.random() < (0.55 if strong else 0.2):
        ghost = np.zeros_like(arr)
        for _ in range(rng.randint(3, 7)):
            x0, y0 = rng.randint(0, w - 1), rng.randint(0, h - 1)
            x1, y1 = rng.randint(0, w - 1), rng.randint(0, h - 1)
            col = rng.uniform(160.0, 240.0)
            t_steps = max(abs(x1 - x0), abs(y1 - y0), 1)
            ts = np.linspace(0.0, 1.0, t_steps)
            px = np.clip((x0 + ts * (x1 - x0)).astype(np.int32), 0, w - 1)
            py = np.clip((y0 + ts * (y1 - y0)).astype(np.int32), 0, h - 1)
            ghost[py, px] = col
        alpha = rng.uniform(0.12, 0.28)
        arr = np.clip(arr * (1.0 - alpha) + ghost * alpha, 0.0, 255.0)

    # 4. Sinusoidal wrinkle / wrapper fold illumination & gentle warp (mimics wild_04)
    if rng.random() < (0.70 if strong else 0.25):
        ys = np.arange(h, dtype=np.float32)[:, None]
        xs = np.arange(w, dtype=np.float32)[None, :]
        angle = rng.uniform(0.0, math.pi)
        freq = rng.uniform(0.025, 0.065)
        phase = rng.uniform(0.0, math.tau)
        wave = np.sin((xs * math.cos(angle) + ys * math.sin(angle)) * freq + phase)
        shade = (1.0 + wave[:, :, None] * rng.uniform(0.08, 0.20))
        arr = np.clip(arr * shade, 0.0, 255.0)
        shift_x = np.clip(xs + wave * rng.uniform(1.5, 4.5), 0, w - 1).astype(np.int32)
        arr = arr[np.arange(h)[:, None], shift_x]

    out = Image.fromarray(arr.astype(np.uint8), mode="RGB")

    # 5. Mild perspective / rotation tilt
    if rng.random() < (0.75 if strong else 0.35):
        deg = rng.uniform(-3.8, 3.8)
        fill = tuple(int(np.median(arr[:, :, c])) for c in range(3))
        out = out.rotate(deg, expand=False, fillcolor=fill)

    # 6. Slight optical defocus
    if rng.random() < (0.45 if strong else 0.2):
        out = out.filter(ImageFilter.GaussianBlur(radius=rng.uniform(0.4, 1.1)))

    # 7. Real JPEG recompression artifact
    buf = io.BytesIO()
    out.save(buf, format="JPEG", quality=rng.randint(68, 90) if strong else rng.randint(84, 95))
    buf.seek(0)
    return Image.open(buf).convert("RGB")


def render_synthetic_hard_sample(
    sample_idx: int,
    layout_kind: str,
    all_words: Sequence[str],
    aeoa_words: Sequence[str],
    fonts: Tuple[Optional[str], Optional[str], Optional[str]],
    rng: random.Random,
) -> Tuple[bytes, int, int, str, str]:
    """
    Renders a targeted Danish OCR hard case with 100% exact plain-text GT.
    Returns (jpeg_bytes, w, h, phash, exact_gt).
    """
    sans_p, bold_p, mono_p = fonts
    w = rng.randint(920, 1280)
    h = rng.randint(720, 1120)
    bg_choices = [(244, 240, 228), (235, 242, 248), (248, 224, 92), (242, 242, 242), (250, 246, 236)]
    bg = bg_choices[rng.randrange(len(bg_choices))]
    img = Image.new("RGB", (w, h), bg)
    draw = ImageDraw.Draw(img)
    gt_lines: List[str] = []

    def _pick_aeoa() -> str:
        return aeoa_words[rng.randrange(len(aeoa_words))] if aeoa_words else "hørfrø"

    def _pick_word() -> str:
        return _pick_aeoa() if rng.random() < 0.45 else all_words[rng.randrange(len(all_words))]

    if layout_kind == "timetable_dense":
        # 10..17 column DSB / Letbane timetable (targets wild_07 dense multi-column gap)
        n_cols = rng.randint(10, 17)
        w = max(w, n_cols * 76 + 120)
        img = Image.new("RGB", (w, h), (246, 248, 250))
        draw = ImageDraw.Draw(img)
        f_title = _get_font(bold_p, 24)
        f_cell = _get_font(mono_p, 15)
        stations = ["København H", "Nørreport", "Østerport", "Århus H", "Helsingør", "Rødovre", "Brøndbyøster", "Værløse", "Høje Taastrup", "Køge Nord", "Sønderborg", "Odense"]
        title = f"Afgange {stations[rng.randrange(len(stations))]} - Køreplan Uge {rng.randint(1, 52)}"
        draw.text((24, 20), title, fill=(18, 28, 44), font=f_title)
        gt_lines.append(title)
        headers = ["Tog", "Rute"] + [f"K{c}" for c in range(1, n_cols - 1)]
        col_w = max(58, (w - 48) // n_cols)
        y = 66
        draw.rectangle([20, y - 4, w - 20, y + 24], fill=(22, 48, 86))
        for ci, hc in enumerate(headers):
            draw.text((24 + ci * col_w, y), hc, fill=(255, 255, 255), font=f_cell)
        gt_lines.append(" ".join(headers))
        y += 32
        n_rows = rng.randint(12, 18)
        for r in range(n_rows):
            if y > h - 42:
                break
            if r % 2 == 1:
                draw.rectangle([20, y - 2, w - 20, y + 22], fill=(232, 238, 244))
            hh = rng.randint(5, 23)
            mm = rng.randint(0, 59)
            row_cells = [f"IC{100 + r * 7}", stations[rng.randrange(len(stations))].split()[0]]
            for _ in range(n_cols - 2):
                mm = (mm + rng.randint(3, 18))
                if mm >= 60:
                    hh = (hh + mm // 60) % 24
                    mm %= 60
                row_cells.append(f"{hh:02d}:{mm:02d}")
            for ci, val in enumerate(row_cells):
                draw.text((24 + ci * col_w, y), val, fill=(20, 24, 30), font=f_cell)
            gt_lines.append(" ".join(row_cells))
            y += 28

    elif layout_kind == "receipt_dk":
        w = rng.randint(680, 860)
        h = rng.randint(860, 1140)
        img = Image.new("RGB", (w, h), (249, 248, 244))
        draw = ImageDraw.Draw(img)
        f_hdr = _get_font(bold_p, 28)
        f_mono = _get_font(mono_p, 20)
        stores = ["FØTEX AARHUS C", "NETTO NØRREBRO", "REMA 1000 KØGE", "BILKA SØNDERBORG", "SUPERBRUGSEN ØSTERBRO"]
        hdr = stores[rng.randrange(len(stores))]
        sub = f"CVR {rng.randint(10000000, 39999999)} - Uge {rng.randint(1, 52)} kl. {rng.randint(8, 21):02d}:{rng.randint(0, 59):02d}"
        y = 32
        gt_lines = [hdr, sub]
        draw.text((36, y), hdr, fill=(22, 22, 24), font=f_hdr)
        y += 46
        draw.text((36, y), sub, fill=(40, 40, 44), font=f_mono)
        y += 38
        total = 0.0
        for _ in range(rng.randint(7, 12)):
            if y > h - 150:
                break
            item = f"{_pick_word().capitalize()} {_pick_word()}"[:26]
            price = round(rng.uniform(4.5, 89.95), 2)
            total += price
            p_str = f"{price:.2f}".replace(".", ",") + " kr."
            line = f"{item} {p_str}"
            draw.text((36, y), line, fill=(24, 24, 28), font=f_mono)
            gt_lines.append(line)
            y += 34
        tot_s = f"{total:.2f}".replace(".", ",") + " kr."
        for ln in ("RABAT -4,50 kr.", f"I ALT {tot_s}", "HERAF MOMS 25%"):
            draw.text((36, y), ln, fill=(16, 16, 18), font=f_mono)
            gt_lines.append(ln)
            y += 36

    elif layout_kind == "ingredients_bilingual":
        w, h = rng.randint(860, 1080), rng.randint(760, 980)
        bg_food = [(240, 232, 212), (245, 241, 226), (225, 234, 219)][rng.randrange(3)]
        img = Image.new("RGB", (w, h), bg_food)
        draw = ImageDraw.Draw(img)
        f_h = _get_font(bold_p, 26)
        f_b = _get_font(sans_p, 21)
        head = f"ØKOLOGISK { _pick_aeoa().upper() } - {rng.randint(400, 950)} g"
        ing_words = [_pick_aeoa() for _ in range(8)] + [_pick_word() for _ in range(6)]
        lines = [
            head,
            f"Ingredienser: Vand, {ing_words[0]} {rng.randint(12, 45)}%, {ing_words[1]},",
            f"{ing_words[2]}, fuldkornsrugmel, {ing_words[3]}, hørfrø {rng.randint(2, 9)}%, salt.",
            f"Opbevaring: Tørt og ikke for varmt. Bedst før: {rng.randint(1, 28):02d}.{rng.randint(1, 12):02d}.2027.",
            f"Næringsindhold pr. 100 g: Energi {rng.randint(820, 1450)} kJ / {rng.randint(195, 340)} kcal.",
            f"Fedt {rng.randint(1, 14)},{rng.randint(0, 9)} g - heraf mættede fedtsyrer 0,{rng.randint(1, 9)} g.",
            f"Kulhydrat {rng.randint(28, 52)},{rng.randint(0, 9)} g - heraf sukkerarter {rng.randint(1, 9)},{rng.randint(0, 9)} g.",
            f"Kostfibre {rng.randint(4, 12)},{rng.randint(0, 9)} g · Protein {rng.randint(5, 16)},{rng.randint(0, 9)} g.",
        ]
        y = 36
        for idx, ln in enumerate(lines):
            font = f_h if idx == 0 else f_b
            draw.text((34, y), ln, fill=(24, 22, 20), font=font)
            gt_lines.append(ln)
            y += 48 if idx == 0 else 42

    else:  # municipal_sign_micro (big æ/ø/å header + main body + tiny edge micro-text)
        w, h = rng.randint(860, 1080), rng.randint(760, 980)
        bg_sign = [(248, 222, 74), (242, 245, 248), (234, 224, 205)][rng.randrange(3)]
        img = Image.new("RGB", (w, h), bg_sign)
        draw = ImageDraw.Draw(img)
        f_micro = _get_font(sans_p, 13)
        f_big = _get_font(bold_p, 42)
        f_mid = _get_font(bold_p, 26)
        cities = ["Aarhus Kommune", "Københavns Kommune", "Helsingør Havn", "Øresundsbroen", "Sønderjylland"]
        hdr_micro = f"{cities[rng.randrange(len(cities))]} · NATUR OG MILJØ"
        draw.text((48, 26), hdr_micro, fill=(38, 36, 32), font=f_micro)
        gt_lines.append(hdr_micro)
        big_lines = [
            f"PAS PÅ! {_pick_aeoa().upper()} OG {_pick_aeoa().upper()}",
            f"Mødes kl. halv {['tre', 'fire', 'seks', 'ni'][rng.randrange(4)]} i uge {rng.randint(2, 50)}.",
            f"Børn og cykler forbydes på pladsen.",
            f"Husk sundhedskort, MitID og rejsekort.",
        ]
        y = 95
        for idx, bl in enumerate(big_lines):
            fnt = f_big if idx == 0 else f_mid
            draw.text((48, y), bl, fill=(18, 18, 22), font=fnt)
            gt_lines.append(bl)
            y += 74 if idx == 0 else 56
        footer = f"Kontakt: naturogmiljo@{cities[0].split()[0].lower()}.dk · Tlf. 8940 {rng.randint(1000, 9999)}"
        draw.text((48, h - 54), footer, fill=(44, 42, 38), font=f_micro)
        gt_lines.append(footer)

    aug_img = _apply_optical_degradations(img, rng, strong=True)
    ph = p16.compute_phash64(aug_img)
    buf = io.BytesIO()
    aug_img.save(buf, format="JPEG", quality=92)
    return buf.getvalue(), aug_img.width, aug_img.height, ph, "\n".join(gt_lines)


def _assert_font_covers(fnt: Any, text: str) -> None:
    """Fail fast if a font renders non-ASCII non-whitespace characters as .notdef tofu."""
    try:
        missing_mask = fnt.getmask("\U0010FFFD")
        missing_sig: Optional[Tuple[Tuple[int, int], bytes]] = (missing_mask.size, bytes(missing_mask))
    except Exception:
        missing_sig = None

    for ch in text:
        if ord(ch) < 128 or ch.isspace():
            continue
        if hasattr(fnt, "getbbox"):
            try:
                bbox = fnt.getbbox(ch)
            except Exception:
                bbox = None
            if not bbox or (bbox[2] - bbox[0]) <= 0 or (bbox[3] - bbox[1]) <= 0:
                raise RuntimeError(f"Font lacks glyph bbox for {ch!r} (U+{ord(ch):04X}); install fonts-noto-cjk")
        mask = fnt.getmask(ch)
        sig = (mask.size, bytes(mask))
        if sig[0][0] <= 0 or sig[0][1] <= 0 or (missing_sig is not None and sig == missing_sig):
            raise RuntimeError(f"Font lacks glyph mask for {ch!r} (U+{ord(ch):04X}); install fonts-noto-cjk")


def render_clean_en_zh_doc(sample_idx: int, lang: str, fonts: Tuple[Optional[str], Optional[str], Optional[str]], rng: random.Random) -> Tuple[bytes, int, int, str, str]:
    """Generates crisp layout-varied English or Chinese doc/receipt for anti-regression & replay."""
    sans_p, bold_p, mono_p = fonts
    w = rng.randint(680, 960)
    h = rng.randint(540, 820)
    bg_lum = rng.randint(238, 252)
    img = Image.new("RGB", (w, h), (bg_lum, bg_lum, max(230, bg_lum - rng.randint(0, 6))))
    draw = ImageDraw.Draw(img)
    x_pad = rng.randint(28, 72)
    y = rng.randint(36, 96)
    line_step = rng.randint(46, 68)
    font_sz = rng.randint(20, 26)
    if lang == "zh":
        zh_fonts = [
            "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc",
            "/usr/share/fonts/truetype/noto/NotoSansCJK-Regular.ttc",
            "/usr/share/fonts/truetype/wqy/wqy-zenhei.ttc",
            r"C:\Windows\Fonts\msyh.ttc",
            r"C:\Windows\Fonts\simsun.ttc",
        ]
        zf = next((p for p in zh_fonts if os.path.isfile(p)), None)
        if not zf:
            raise RuntimeError("CJK font missing: apt-get install -y fonts-noto-cjk")
        fnt = _get_font(zf, font_sz)
        tmpl = sample_idx % 3
        if tmpl == 0:
            p1 = rng.randint(24, 58)
            q1 = rng.randint(1, 3)
            p2 = rng.randint(18, 36)
            total = p1 * q1 + p2
            lines = [
                f"订单编号 #{1000 + sample_idx}",
                f"拿铁咖啡 (大杯) x{q1}   {p1 * q1}.00",
                f"全麦吐司三明治 x1   {p2}.50",
                f"合计金额: {total}.50 元",
                "谢谢惠顾 · 请保留小票",
            ]
        elif tmpl == 1:
            p1 = rng.randint(14, 28)
            p2 = rng.randint(22, 42)
            p3 = rng.randint(12, 24)
            lines = [
                f"超市购物小票 #{3000 + sample_idx}",
                f"有机纯牛奶 1L x1      {p1}.00",
                f"黑麦酸面团面包 x1     {p2}.00",
                f"鲜榨橙汁 500ml x1     {p3}.50",
                f"实付总额: {p1 + p2 + p3}.50 元",
                "欢迎再次光临 · 售后凭证",
            ]
        else:
            p1 = rng.randint(15, 45)
            p2 = rng.randint(30, 75)
            lines = [
                f"服务受理凭证 #{5000 + sample_idx}",
                f"城市交通一日通票 x1   {p1}.00",
                f"站内行李寄存 24h x1   {p2}.00",
                f"应收合计: {p1 + p2}.00 元",
                "请妥善保管 · 窗口服务确认",
            ]
        _assert_font_covers(fnt, "\n".join(lines))
    else:
        fnt = _get_font(mono_p or sans_p, font_sz)
        price1 = round(rng.uniform(3.2, 19.9), 2)
        price2 = round(rng.uniform(2.5, 14.5), 2)
        tmpl_en = sample_idx % 3
        if tmpl_en == 0:
            lines = [
                f"FRESH MARKET RECEIPT #{2040 + sample_idx}",
                f"Sourdough Bread Loaf      {price1:.2f}",
                f"Organic Whole Milk 1L     {price2:.2f}",
                f"TOTAL DUE GBP             {price1 + price2:.2f}",
                "THANK YOU FOR SHOPPING",
            ]
        elif tmpl_en == 1:
            lines = [
                f"CITY BAKERY ORDER #{4080 + sample_idx}",
                f"Rye Sandwich Roll x2      {price1:.2f}",
                f"Filter Coffee Medium      {price2:.2f}",
                f"AMOUNT PAID EUR           {price1 + price2:.2f}",
                "PLEASE KEEP YOUR RECEIPT",
            ]
        else:
            lines = [
                f"STATION TICKET SLIP #{6120 + sample_idx}",
                f"Zone 1-4 Day Pass         {price1:.2f}",
                f"Airport Express Supplement {price2:.2f}",
                f"CARD TOTAL DKK            {price1 + price2:.2f}",
                "VALID FOR DATE OF ISSUE",
            ]
    for ln in lines:
        draw.text((x_pad, y), ln, fill=(24, 24, 28), font=fnt)
        y += line_step
    ph = p16.compute_phash64(img)
    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=93)
    return buf.getvalue(), w, h, ph, "\n".join(lines)


# ---------------------------------------------------------------------------
# Sequential .tar & Atomic Sidecar Writer
# ---------------------------------------------------------------------------

def _write_tar_from_entries(tar_path: str, entries: Sequence[Tuple[str, bytes]]) -> str:
    os.makedirs(os.path.dirname(os.path.abspath(tar_path)), exist_ok=True)
    part = f"{tar_path}.part"
    with open(part, "wb") as wf:
        with tarfile.open(fileobj=wf, mode="w") as tf:
            for arcname, data in entries:
                ti = tarfile.TarInfo(name=arcname)
                ti.size = len(data)
                ti.mtime = 1734000000
                tf.addfile(ti, io.BytesIO(data))
        wf.flush()
        os.fsync(wf.fileno())
    os.replace(part, tar_path)
    return ds.write_sha256_sidecar(tar_path)


# ---------------------------------------------------------------------------
# End-to-End Stage 0 Orchestration
# ---------------------------------------------------------------------------

def run_prepare_dataset(args: argparse.Namespace) -> Dict[str, Any]:
    sync_root = p16.assert_p16_isolated_sync_root(args.sync_root)
    os.makedirs(sync_root, exist_ok=True)
    rng = random.Random(int(args.seed))
    fonts = _find_unicode_fonts()

    db_path = p16.resolve_readonly_lexicon_db(args.db_path, sync_root, args.work_dir)
    all_da_words, aeoa_da_words = _load_danish_lexicon_words(db_path)

    eval_tar_entries: List[Tuple[str, bytes]] = []
    eval_gt_records: List[Dict[str, Any]] = []
    eval_hashes: Dict[str, str] = {}

    if args.mock_offline:
        # Fast deterministic offline build for tests/smoke verification
        n_eval = max(4, min(10, args.limit or 10))
        for i in range(n_eval):
            sid = f"wild_{i + 1:02d}"
            raw_b, w, h, ph, gt = render_synthetic_hard_sample(
                i, ("municipal_sign_micro", "ingredients_bilingual", "receipt_dk", "timetable_dense")[i % 4],
                all_da_words, aeoa_da_words, fonts, rng,
            )
            rel_path = f"eval/{sid}.jpg"
            eval_tar_entries.append((rel_path, raw_b))
            eval_hashes[sid] = ph
            eval_gt_records.append(
                {
                    "sample_id": sid,
                    "rel_path": rel_path,
                    "scene_group": "p12_orig_7" if i < 7 else ("p16_ext_da" if i < n_eval - 2 else "anti_reg_en_zh"),
                    "gt_immutable": i < 7,
                    "gt_status": "locked_human" if i < 7 else "pending_adjudication",
                    "ground_truth": gt if i < 7 else "",
                    "is_full_transcription_gt": True,
                    "hard_target_terms": p16.extract_hard_target_terms(gt),
                    "danish_aeoa_words": p16.extract_danish_aeoa_words(gt),
                    "phash": ph,
                    "width": w,
                    "height": h,
                }
            )
        real_tar_entries: List[Tuple[str, bytes]] = []
        synth_tar_entries: List[Tuple[str, bytes]] = []
        manifest_rows: List[Dict[str, Any]] = []
        train_hashes: Dict[str, str] = {}

        n_real = max(4, (args.limit or 12) // 2)
        n_synth = max(4, (args.limit or 12) // 2)
        n_replay = max(2, (n_real + n_synth) // 4)

        def _render_non_leaking_mock(idx_seed: int, layout: str) -> Tuple[bytes, int, int, str, str]:
            for attempt in range(24):
                cand_rng = random.Random(int(args.seed) + idx_seed * 97 + attempt * 1009)
                raw_b, w, h, ph, gt = render_synthetic_hard_sample(
                    idx_seed + attempt, layout, all_da_words, aeoa_da_words, fonts, cand_rng
                )
                if all(p16.phash_hamming_distance(ph, eph) > 10 for eph in eval_hashes.values()):
                    return raw_b, w, h, ph, gt
            return raw_b, w, h, ph, gt

        for idx in range(n_real):
            sid = f"off_mock_{idx:05d}"
            raw_b, w, h, ph, gt = _render_non_leaking_mock(100 + idx, ("receipt_dk", "timetable_dense", "ingredients_bilingual", "municipal_sign_micro")[idx % 4])
            rel_p = f"train_real/{sid}.jpg"
            real_tar_entries.append((rel_p, raw_b))
            train_hashes[sid] = ph
            manifest_rows.append(
                {
                    "sample_id": sid,
                    "rel_path": rel_p,
                    "tar_file": "p16_train_real.tar",
                    "source": "openfoodfacts_da",
                    "needs_teacher": True,
                    "phash": ph,
                    "width": w,
                    "height": h,
                    "off_ingredients_hint": gt,
                }
            )
        for idx in range(n_replay):
            sid = f"replay_mock_{idx:05d}"
            for attempt in range(24):
                cand_rng = random.Random(int(args.seed) + 7000 + idx * 31 + attempt * 101)
                raw_b, w, h, ph, gt = render_clean_en_zh_doc(idx + attempt, "en" if idx % 2 == 0 else "zh", fonts, cand_rng)
                if all(p16.phash_hamming_distance(ph, eph) > 10 for eph in eval_hashes.values()):
                    break
            rel_p = f"train_real/{sid}.jpg"
            real_tar_entries.append((rel_p, raw_b))
            train_hashes[sid] = ph
            manifest_rows.append(
                {
                    "sample_id": sid,
                    "rel_path": rel_p,
                    "tar_file": "p16_train_real.tar",
                    "source": "general_replay",
                    "needs_teacher": False,
                    "phash": ph,
                    "width": w,
                    "height": h,
                    "exact_gt": gt,
                }
            )
        layouts = ("timetable_dense", "receipt_dk", "ingredients_bilingual", "municipal_sign_micro")
        for idx in range(n_synth):
            sid = f"synth_mock_{idx:05d}"
            raw_b, w, h, ph, gt = _render_non_leaking_mock(500 + idx, layouts[idx % len(layouts)])
            rel_p = f"train_synth/{sid}.jpg"
            synth_tar_entries.append((rel_p, raw_b))
            train_hashes[sid] = ph
            manifest_rows.append(
                {
                    "sample_id": sid,
                    "rel_path": rel_p,
                    "tar_file": "p16_train_synth.tar",
                    "source": "synthetic_hard",
                    "layout": layouts[idx % len(layouts)],
                    "needs_teacher": False,
                    "phash": ph,
                    "width": w,
                    "height": h,
                    "exact_gt": gt,
                }
            )
    else:
        # Production Stage 0 collector
        # 1) Load immutable P12 7 scenes (local cache reuse + mirror URLs + Special:FilePath fallback + 429 retry)
        p12_scenes = load_p12_wild_scenes(args.p12_retest_script)
        eval_tar_entries, eval_hashes, eval_gt_records = _fetch_p12_wild_scenes_for_eval(
            p12_scenes,
            retest_script_path=args.p12_retest_script,
            cache_dir=os.path.join(args.work_dir, "p12_eval_cache"),
        )

        # 2) Stream OpenFoodFacts food.parquet column-pruned (reserve top 6 for ext eval, up to args.off_target for train)
        off_target = min(args.off_target, args.limit) if args.limit > 0 else args.off_target
        wiki_target = min(args.wiki_target, max(10, args.limit // 4)) if args.limit > 0 else args.wiki_target
        synth_target = min(args.synth_target, max(10, args.limit // 2)) if args.limit > 0 else args.synth_target
        replay_target = min(args.replay_target, max(10, args.limit // 3)) if args.limit > 0 else args.replay_target

        cands_cache_path = os.path.join(args.work_dir, "p16_stage0_candidates_cache.json")
        off_cands: Optional[List[Dict[str, Any]]] = None
        wiki_da_cands: Optional[List[Dict[str, Any]]] = None
        if os.path.isfile(cands_cache_path):
            try:
                with open(cands_cache_path, "r", encoding="utf-8") as rf:
                    cached_obj = json.load(rf)
                if (
                    isinstance(cached_obj, dict)
                    and isinstance(cached_obj.get("off_cands"), list)
                    and len(cached_obj["off_cands"]) > 0
                    and isinstance(cached_obj.get("wiki_da_cands"), list)
                ):
                    off_cands = cached_obj["off_cands"]
                    wiki_da_cands = cached_obj["wiki_da_cands"]
                    print(
                        f"[P16 PREP] Reused cached Stage 0 candidates from {cands_cache_path}: "
                        f"off={len(off_cands)} wikimedia={len(wiki_da_cands)}",
                        flush=True,
                    )
            except Exception as exc:
                print(f"[P16 PREP WARN] Ignoring invalid candidate cache ({exc}); re-scanning.", flush=True)

        if off_cands is None or wiki_da_cands is None:
            print("[P16 PREP] Streaming OpenFoodFacts Danish records & fetching Wikimedia photo candidates ...", flush=True)
            off_max_cands = min(max(int(off_target * 1.6), 600), 5600)
            off_cands = list(
                iter_openfoodfacts_danish_records(
                    args.off_parquet or OFF_DATASET_PARQUET_URL,
                    max_candidates=off_max_cands,
                )
            )
            wiki_da_cands = fetch_wikimedia_candidates(
                categories=WIKIMEDIA_CATEGORIES_DA,
                max_per_source=max(120, wiki_target // len(WIKIMEDIA_CATEGORIES_DA) + 80),
            )
            print(f"[P16 PREP] Discovered candidates: off={len(off_cands)} wikimedia={len(wiki_da_cands)}", flush=True)
            if off_cands or wiki_da_cands:
                os.makedirs(args.work_dir, exist_ok=True)
                ds.atomic_write_json(
                    cands_cache_path,
                    {"off_cands": off_cands, "wiki_da_cands": wiki_da_cands},
                    write_sha256=False,
                    indent=2,
                )

        real_tar_entries = []
        synth_tar_entries = []
        manifest_rows = []
        train_hashes = {}
        seen_train_phashes: Set[int] = set()

        def _is_unique_non_leak(ph_hex: str) -> bool:
            ph_i = int(ph_hex, 16)
            for eph in eval_hashes.values():
                if (ph_i ^ int(eph, 16)).bit_count() <= 10:
                    return False
            for prev in seen_train_phashes:
                if (ph_i ^ prev).bit_count() <= 4:
                    return False
            seen_train_phashes.add(ph_i)
            return True

        def _dl_off(url: str) -> Optional[bytes]:
            try:
                return _http_get_bytes(url, timeout=20.0, max_retries=2, min_wikimedia_interval=0.0)
            except Exception:
                return None

        def _dl_wiki(url: str) -> Optional[bytes]:
            try:
                return _http_get_bytes(url, timeout=25.0, max_retries=3, backoff_base=2.5, min_wikimedia_interval=0.75)
            except Exception:
                return None

        # Reserve up to 6 OFF + 6 Wikimedia Danish wild images into eval_p16_wild.tar BEFORE building train sets
        ext_eval_off_budget = 6
        ext_eval_wiki_budget = 6
        off_kept = 0
        off_tried = 0
        off_dl_t0 = time.monotonic()
        off_last_log = off_dl_t0
        for cand, raw_b in _iter_bounded_downloads(off_cands, _dl_off, max_workers=12, window_size=24):
            off_tried += 1
            now_dl = time.monotonic()
            if (now_dl - off_last_log) >= 15.0:
                print(
                    f"[P16 PREP OFF] tried={off_tried}/{len(off_cands)} kept={off_kept}/{off_target} "
                    f"elapsed={now_dl - off_dl_t0:.1f}s",
                    flush=True,
                )
                off_last_log = now_dl
            if off_kept >= off_target and ext_eval_off_budget <= 0:
                break
            if not raw_b:
                continue
            val = _validate_and_encode_jpeg(raw_b, min_short_edge=400)
            if not val:
                continue
            jb, w, h, ph = val
            if ext_eval_off_budget > 0 and cand.get("ingredients_text_da"):
                if any((int(ph, 16) ^ int(eph, 16)).bit_count() <= 10 for eph in eval_hashes.values()):
                    continue
                sid = f"ext_off_{cand['code']}"
                rel_p = f"eval/{sid}.jpg"
                eval_tar_entries.append((rel_p, jb))
                eval_hashes[sid] = ph
                eval_gt_records.append(
                    {
                        "sample_id": sid,
                        "rel_path": rel_p,
                        "scene_group": "p16_ext_da",
                        "gt_immutable": False,
                        "gt_status": "pending_adjudication",
                        "ground_truth": "",
                        "is_full_transcription_gt": True,
                        "off_ingredients_hint": cand.get("ingredients_text_da", ""),
                        "hard_target_terms": [],
                        "danish_aeoa_words": [],
                        "phash": ph,
                        "width": w,
                        "height": h,
                    }
                )
                ext_eval_off_budget -= 1
                continue
            if off_kept >= off_target or not _is_unique_non_leak(ph):
                continue
            sid = f"off_{cand['code']}_{off_kept:05d}"
            rel_p = f"train_real/{sid}.jpg"
            real_tar_entries.append((rel_p, jb))
            train_hashes[sid] = ph
            manifest_rows.append(
                {
                    "sample_id": sid,
                    "rel_path": rel_p,
                    "tar_file": "p16_train_real.tar",
                    "source": "openfoodfacts_da",
                    "image_key": cand["image_key"],
                    "needs_teacher": True,
                    "phash": ph,
                    "width": w,
                    "height": h,
                    "off_ingredients_hint": cand.get("ingredients_text_da", ""),
                    "product_name": cand.get("product_name", ""),
                }
            )
            off_kept += 1
            now_dl = time.monotonic()
            if off_kept % 50 == 0 or off_kept == off_target or (now_dl - off_last_log) >= 15.0:
                print(
                    f"[P16 PREP OFF] kept={off_kept}/{off_target} tried={off_tried}/{len(off_cands)} "
                    f"elapsed={now_dl - off_dl_t0:.1f}s",
                    flush=True,
                )
                off_last_log = now_dl

        wiki_kept = 0
        wiki_tried = 0
        wiki_consec_failures = 0
        wiki_dl_t0 = time.monotonic()
        wiki_last_log = wiki_dl_t0
        for cand, raw_b in _iter_bounded_downloads(wiki_da_cands, _dl_wiki, max_workers=2, window_size=4):
            wiki_tried += 1
            now_w = time.monotonic()
            if (now_w - wiki_last_log) >= 15.0:
                print(
                    f"[P16 PREP WIKI] tried={wiki_tried}/{len(wiki_da_cands)} kept={wiki_kept}/{wiki_target} "
                    f"elapsed={now_w - wiki_dl_t0:.1f}s",
                    flush=True,
                )
                wiki_last_log = now_w
            if wiki_kept >= wiki_target and ext_eval_wiki_budget <= 0:
                break
            if not raw_b:
                wiki_consec_failures += 1
                if wiki_consec_failures >= 10:
                    print(
                        f"[P16 PREP WARN] Stopping Wikimedia bulk download after {wiki_consec_failures} "
                        f"consecutive HTTP failures (kept={wiki_kept}, ext_remaining={ext_eval_wiki_budget}).",
                        flush=True,
                    )
                    break
                continue
            wiki_consec_failures = 0
            val = _validate_and_encode_jpeg(raw_b, min_short_edge=400)
            if not val:
                continue
            jb, w, h, ph = val
            has_txt, _ = has_readable_text_cpu(jb)
            if not has_txt:
                continue
            if ext_eval_wiki_budget > 0:
                if any((int(ph, 16) ^ int(eph, 16)).bit_count() <= 10 for eph in eval_hashes.values()):
                    continue
                sid = f"ext_wiki_{ext_eval_wiki_budget:02d}"
                rel_p = f"eval/{sid}.jpg"
                eval_tar_entries.append((rel_p, jb))
                eval_hashes[sid] = ph
                eval_gt_records.append(
                    {
                        "sample_id": sid,
                        "rel_path": rel_p,
                        "scene_group": "p16_ext_da",
                        "gt_immutable": False,
                        "gt_status": "pending_adjudication",
                        "ground_truth": "",
                        "is_full_transcription_gt": True,
                        "hard_target_terms": [],
                        "danish_aeoa_words": [],
                        "phash": ph,
                        "width": w,
                        "height": h,
                    }
                )
                ext_eval_wiki_budget -= 1
                continue
            if wiki_kept >= wiki_target or not _is_unique_non_leak(ph):
                continue
            sid = f"wiki_{wiki_kept:05d}"
            rel_p = f"train_real/{sid}.jpg"
            real_tar_entries.append((rel_p, jb))
            train_hashes[sid] = ph
            manifest_rows.append(
                {
                    "sample_id": sid,
                    "rel_path": rel_p,
                    "tar_file": "p16_train_real.tar",
                    "source": "wikimedia_da",
                    "source_tag": cand["source_tag"],
                    "needs_teacher": True,
                    "phash": ph,
                    "width": w,
                    "height": h,
                }
            )
            wiki_kept += 1
            now_w = time.monotonic()
            if wiki_kept % 50 == 0 or wiki_kept == wiki_target or (now_w - wiki_last_log) >= 15.0:
                print(
                    f"[P16 PREP WIKI] kept={wiki_kept}/{wiki_target} tried={wiki_tried}/{len(wiki_da_cands)} "
                    f"elapsed={now_w - wiki_dl_t0:.1f}s",
                    flush=True,
                )
                wiki_last_log = now_w

        # Add 10 EN + 10 ZH anti-regression eval images (CORD receipts + clean EN/ZH docs)
        cord_iter = iter_cord_replay_images(limit=replay_target + 30)
        used_eval_cord_ids: Set[str] = set()
        en_anti_count = 0
        for cid, raw_b, cord_gt in cord_iter:
            if en_anti_count >= 10:
                break
            if not str(cord_gt or "").strip():
                continue
            val = _validate_and_encode_jpeg(raw_b, min_short_edge=300)
            if not val:
                continue
            jb, w, h, ph = val
            if any((int(ph, 16) ^ int(eph, 16)).bit_count() <= 10 for eph in eval_hashes.values()):
                continue
            en_anti_count += 1
            used_eval_cord_ids.add(cid)
            sid = f"anti_reg_en_{en_anti_count:02d}"
            rel_p = f"eval/{sid}.jpg"
            eval_tar_entries.append((rel_p, jb))
            eval_hashes[sid] = ph
            eval_gt_records.append(
                {
                    "sample_id": sid,
                    "rel_path": rel_p,
                    "scene_group": "anti_reg_en_zh",
                    "gt_immutable": True,
                    "gt_status": "locked_human",
                    "ground_truth": cord_gt,
                    "is_full_transcription_gt": True,
                    "hard_target_terms": [],
                    "danish_aeoa_words": [],
                    "phash": ph,
                    "width": w,
                    "height": h,
                }
            )
        while en_anti_count < 10:
            en_anti_count += 1
            jb, w, h, ph, en_gt = render_clean_en_zh_doc(9100 + en_anti_count, "en", fonts, rng)
            sid = f"anti_reg_en_{en_anti_count:02d}"
            rel_p = f"eval/{sid}.jpg"
            eval_tar_entries.append((rel_p, jb))
            eval_hashes[sid] = ph
            eval_gt_records.append(
                {
                    "sample_id": sid,
                    "rel_path": rel_p,
                    "scene_group": "anti_reg_en_zh",
                    "gt_immutable": True,
                    "gt_status": "locked_exact",
                    "ground_truth": en_gt,
                    "is_full_transcription_gt": True,
                    "hard_target_terms": [],
                    "danish_aeoa_words": [],
                    "phash": ph,
                    "width": w,
                    "height": h,
                }
            )
        # 10 ZH anti-regression samples (9001..9010)
        for zh_idx in range(1, 11):
            zh_jb, zh_w, zh_h, zh_ph, zh_gt = render_clean_en_zh_doc(9000 + zh_idx, "zh", fonts, rng)
            sid = f"anti_reg_zh_{zh_idx:02d}"
            rel_p = f"eval/{sid}.jpg"
            eval_tar_entries.append((rel_p, zh_jb))
            eval_hashes[sid] = zh_ph
            eval_gt_records.append(
                {
                    "sample_id": sid,
                    "rel_path": rel_p,
                    "scene_group": "anti_reg_en_zh",
                    "gt_immutable": True,
                    "gt_status": "locked_exact",
                    "ground_truth": zh_gt,
                    "is_full_transcription_gt": True,
                    "hard_target_terms": [],
                    "danish_aeoa_words": [],
                    "phash": zh_ph,
                    "width": zh_w,
                    "height": zh_h,
                }
            )

        # General replay train pool (~1200-1500 EN receipts + ZH/EN docs)
        replay_kept = 0
        for cid, raw_b, cord_gt in cord_iter:
            if replay_kept >= replay_target:
                break
            if cid in used_eval_cord_ids:
                continue
            val = _validate_and_encode_jpeg(raw_b, min_short_edge=320)
            if not val:
                continue
            jb, w, h, ph = val
            if not _is_unique_non_leak(ph):
                continue
            sid = f"replay_{cid}"
            rel_p = f"train_real/{sid}.jpg"
            real_tar_entries.append((rel_p, jb))
            train_hashes[sid] = ph
            manifest_rows.append(
                {
                    "sample_id": sid,
                    "rel_path": rel_p,
                    "tar_file": "p16_train_real.tar",
                    "source": "general_replay",
                    "needs_teacher": False,
                    "phash": ph,
                    "width": w,
                    "height": h,
                    "exact_gt": cord_gt,
                }
            )
            replay_kept += 1
        fallback_attempts = 0
        max_fallback_attempts = max(20, replay_target * 4)
        while replay_kept < replay_target and fallback_attempts < max_fallback_attempts:
            fallback_attempts += 1
            lg = "zh" if replay_kept % 2 == 1 else "en"
            jb, w, h, ph, gt = render_clean_en_zh_doc(replay_kept + fallback_attempts, lg, fonts, rng)
            if any((int(ph, 16) ^ int(eph, 16)).bit_count() <= 10 for eph in eval_hashes.values()):
                continue
            sid = f"replay_{lg}_{replay_kept:05d}"
            rel_p = f"train_real/{sid}.jpg"
            real_tar_entries.append((rel_p, jb))
            train_hashes[sid] = ph
            manifest_rows.append(
                {
                    "sample_id": sid,
                    "rel_path": rel_p,
                    "tar_file": "p16_train_real.tar",
                    "source": "general_replay",
                    "needs_teacher": False,
                    "phash": ph,
                    "width": w,
                    "height": h,
                    "exact_gt": gt,
                }
            )
            replay_kept += 1

        # 3) Targeted Danish Synthetic Hard Cases (1500-2000 exact GT)
        layouts = ("timetable_dense", "receipt_dk", "ingredients_bilingual", "municipal_sign_micro")
        for s_idx in range(synth_target):
            ly = layouts[s_idx % len(layouts)]
            jb, w, h, ph, gt = render_synthetic_hard_sample(s_idx, ly, all_da_words, aeoa_da_words, fonts, rng)
            if not _is_unique_non_leak(ph):
                continue
            sid = f"synth_{ly}_{s_idx:05d}"
            rel_p = f"train_synth/{sid}.jpg"
            synth_tar_entries.append((rel_p, jb))
            train_hashes[sid] = ph
            manifest_rows.append(
                {
                    "sample_id": sid,
                    "rel_path": rel_p,
                    "tar_file": "p16_train_synth.tar",
                    "source": "synthetic_hard",
                    "layout": ly,
                    "needs_teacher": False,
                    "phash": ph,
                    "width": w,
                    "height": h,
                    "exact_gt": gt,
                }
            )

    # Hard Zero-Leakage pHash Gate BEFORE writing tar archives!
    leakage_report = p16.assert_zero_eval_leakage(train_hashes, eval_hashes, max_hamming=10)

    eval_tar_path = os.path.join(sync_root, "eval_p16_wild.tar")
    eval_gt_path = os.path.join(sync_root, "eval_p16_gt.json")
    real_tar_path = os.path.join(sync_root, "p16_train_real.tar")
    synth_tar_path = os.path.join(sync_root, "p16_train_synth.tar")
    manifest_path = os.path.join(sync_root, "p16_train_manifest.jsonl")

    eval_sha = _write_tar_from_entries(eval_tar_path, eval_tar_entries)
    real_sha = _write_tar_from_entries(real_tar_path, real_tar_entries)
    synth_sha = _write_tar_from_entries(synth_tar_path, synth_tar_entries)
    ds.atomic_write_json(eval_gt_path, {"version": 1, "created_at": ds.utc_now_iso(), "records": eval_gt_records}, write_sha256=True)

    manifest_bytes = ("\n".join(json.dumps(r, ensure_ascii=False) for r in manifest_rows) + ("\n" if manifest_rows else "")).encode("utf-8")
    ds.atomic_write_bytes(manifest_path, manifest_bytes, write_sha256=True)

    summary = {
        "eval_count": len(eval_gt_records),
        "train_total": len(manifest_rows),
        "train_real_tar_count": len(real_tar_entries),
        "train_synth_tar_count": len(synth_tar_entries),
        "leakage_gate": leakage_report,
        "archives": {
            "eval_p16_wild.tar": eval_sha,
            "p16_train_real.tar": real_sha,
            "p16_train_synth.tar": synth_sha,
        },
        "limit_used": int(args.limit),
    }
    ds.write_done_flag(sync_root, "p16", "p16_stage0_prep_done.json", summary, limit=int(args.limit))
    print(f"[P16 STAGE 0 DONE] {json.dumps(summary, ensure_ascii=False)}")
    return summary


def parse_args(argv: Optional[List[str]] = None) -> argparse.Namespace:
    ap = argparse.ArgumentParser(description="DKApp P16 CPU OCR Dataset Preparation & Tar Packager")
    ap.add_argument("--sync-root", default=p16.DEFAULT_P16_SYNC_ROOT)
    ap.add_argument("--work-dir", default="/content/p16_work")
    ap.add_argument("--db-path", default="")
    ap.add_argument("--p12-retest-script", default=p16.DEFAULT_P12_RETEST_SCRIPT)
    ap.add_argument("--off-parquet", default="")
    ap.add_argument("--off-target", type=int, default=3500)
    ap.add_argument("--wiki-target", type=int, default=750)
    ap.add_argument("--synth-target", type=int, default=1800)
    ap.add_argument("--replay-target", type=int, default=1400)
    ap.add_argument("--seed", type=int, default=20261213)
    ap.add_argument("--limit", type=int, default=0)
    ap.add_argument("--mock-offline", action="store_true")
    return ap.parse_args(argv)


def main(argv: Optional[List[str]] = None) -> int:
    args = parse_args(argv)
    run_prepare_dataset(args)
    return 0


if __name__ == "__main__":
    sys.exit(main())
