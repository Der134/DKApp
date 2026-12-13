#!/usr/bin/env python3
"""
Builds the optional read-only P17 OCR auxiliary sidecar database (`dk_ocr_aux.db`).

Never modifies `dk_lexicon_full_p14.db` or `dk_lexicon_da_256d.emb`.
"""

from __future__ import annotations

import argparse
import datetime
import hashlib
import importlib.metadata
import os
import re
import sqlite3
import sys
from typing import Set

_DA_WORD_RE = re.compile(r"^[a-zæøå]+$")
_EN_WORD_RE = re.compile(r"^[a-z]{3,}$")

_PROBE_WORDS = (
    "bevare", "bævere", "høre", "here", "tvær", "tvar",
    "miljø", "miljo", "rugbrød", "rugbred", "åbnet", "abnet", "tørt", "før",
)


def _ensure_wordfreq_importable() -> Any:
    try:
        import wordfreq  # type: ignore
        return wordfreq
    except ImportError:
        appdata = os.environ.get("APPDATA")
        if appdata:
            ver = f"Python{sys.version_info.major}{sys.version_info.minor}"
            cand = os.path.join(appdata, "Python", ver, "site-packages")
            if os.path.isdir(cand) and cand not in sys.path:
                sys.path.insert(0, cand)
        import wordfreq  # type: ignore
        return wordfreq


def _sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as rf:
        while True:
            chunk = rf.read(1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def build_aux_db(
    lexicon_db: str,
    out_path: str,
    da_top_n: int = 50_000,
    en_top_n: int = 3_000,
) -> dict:
    wordfreq = _ensure_wordfreq_importable()
    abs_lex = os.path.abspath(lexicon_db)
    if not os.path.isfile(abs_lex):
        raise FileNotFoundError(f"Lexicon DB not found: {abs_lex}")

    src_sha = _sha256_file(abs_lex)
    conn_ro = sqlite3.connect(f"file:{abs_lex}?mode=ro", uri=True)
    try:
        cur = conn_ro.cursor()
        da_lex_words: Set[str] = set()
        for (w,) in cur.execute("SELECT lemma_lower FROM entries WHERE lang = 'da'"):
            if w:
                da_lex_words.add(str(w).strip().lower())
        for (w,) in cur.execute("SELECT form_lower FROM inflections WHERE lang = 'da'"):
            if w:
                da_lex_words.add(str(w).strip().lower())
    finally:
        conn_ro.close()

    da_union: Set[str] = set(da_lex_words)
    for w in wordfreq.top_n_list("da", int(da_top_n)):
        if w:
            da_union.add(str(w).strip().lower())

    form_zipf_rows = []
    for w in sorted(da_union):
        if not _DA_WORD_RE.fullmatch(w):
            continue
        z = round(float(wordfreq.zipf_frequency(w, "da")), 2)
        if z > 0.0:
            form_zipf_rows.append((w, z))

    en_guard_rows = []
    for w in wordfreq.top_n_list("en", int(en_top_n)):
        wl = str(w or "").strip().lower()
        if _EN_WORD_RE.fullmatch(wl) and wl not in da_lex_words:
            en_guard_rows.append((wl,))
    en_guard_rows = sorted(set(en_guard_rows))

    try:
        wf_ver = importlib.metadata.version("wordfreq")
    except Exception:
        wf_ver = getattr(wordfreq, "__version__", "unknown")

    abs_out = os.path.abspath(out_path)
    os.makedirs(os.path.dirname(abs_out), exist_ok=True)
    part_out = f"{abs_out}.part"
    if os.path.exists(part_out):
        os.remove(part_out)

    out_conn = sqlite3.connect(part_out)
    try:
        out_conn.executescript(
            """
            CREATE TABLE meta (
                key TEXT PRIMARY KEY,
                value TEXT
            ) WITHOUT ROWID;
            CREATE TABLE form_zipf (
                form TEXT PRIMARY KEY,
                zipf REAL NOT NULL
            ) WITHOUT ROWID;
            CREATE TABLE en_guard (
                word TEXT PRIMARY KEY
            ) WITHOUT ROWID;
            """
        )
        built_at = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        out_conn.executemany(
            "INSERT INTO meta (key, value) VALUES (?, ?)",
            [
                ("schema", "dkapp_ocr_aux_v1"),
                ("source_lexicon_sha256", src_sha),
                ("wordfreq_version", str(wf_ver)),
                ("built_at", built_at),
            ],
        )
        out_conn.executemany("INSERT INTO form_zipf (form, zipf) VALUES (?, ?)", form_zipf_rows)
        out_conn.executemany("INSERT INTO en_guard (word) VALUES (?)", en_guard_rows)
        out_conn.commit()
        out_conn.execute("VACUUM")
    finally:
        out_conn.close()

    os.replace(part_out, abs_out)
    size_bytes = os.path.getsize(abs_out)
    if not (300_000 <= size_bytes <= 8 * 1024 * 1024):
        raise AssertionError(f"Aux DB size {size_bytes} bytes outside expected 300 KB - 8 MB band")

    chk = sqlite3.connect(f"file:{abs_out}?mode=ro", uri=True)
    try:
        here_ok = chk.execute("SELECT 1 FROM en_guard WHERE word = 'here'").fetchone() is not None
        if not here_ok:
            raise AssertionError("Expected 'here' to be in en_guard")
        zipf_probe = {}
        for pw in _PROBE_WORDS:
            row = chk.execute("SELECT zipf FROM form_zipf WHERE form = ?", (pw,)).fetchone()
            zipf_probe[pw] = float(row[0]) if row else 0.0
    finally:
        chk.close()

    return {
        "out_path": abs_out,
        "size_bytes": size_bytes,
        "form_zipf_rows": len(form_zipf_rows),
        "en_guard_rows": len(en_guard_rows),
        "source_lexicon_sha256": src_sha,
        "wordfreq_version": wf_ver,
        "here_in_en_guard": here_ok,
        "zipf_probe": zipf_probe,
    }


def parse_args(argv=None):
    ap = argparse.ArgumentParser(description="Build DKApp P17 dk_ocr_aux.db sidecar")
    ap.add_argument("--lexicon-db", default=os.path.join("dkapp_p6_lexicon", "dk_lexicon_full_p14.db"))
    ap.add_argument("--out", default=os.path.join("dkapp_p6_lexicon", "dk_ocr_aux.db"))
    ap.add_argument("--da-top-n", type=int, default=50_000)
    ap.add_argument("--en-top-n", type=int, default=3_000)
    return ap.parse_args(argv)


def main(argv=None) -> int:
    args = parse_args(argv)
    stats = build_aux_db(
        lexicon_db=args.lexicon_db,
        out_path=args.out,
        da_top_n=args.da_top_n,
        en_top_n=args.en_top_n,
    )
    print(f"[P17 AUX DB] path={stats['out_path']} size={stats['size_bytes']} B ({stats['size_bytes'] / (1024 * 1024):.2f} MiB)")
    print(f"[P17 AUX DB] form_zipf={stats['form_zipf_rows']} rows, en_guard={stats['en_guard_rows']} rows, here_in_en_guard={stats['here_in_en_guard']}")
    print(f"[P17 AUX DB] wordfreq={stats['wordfreq_version']} src_sha256={stats['source_lexicon_sha256']}")
    for k, v in stats["zipf_probe"].items():
        print(f"  zipf({k}) = {v}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
