#!/usr/bin/env python3
"""
DKApp P19 Shared Pure Logic:
  - 1:1 Python mirror of `GlossaryHitFilter.kt` two-phase priority + non-overlapping span dedup + exonym lookup.
  - Shared `p19_floor_probe` scoring & zero-overlap validation helpers.
"""

from __future__ import annotations

import re
import sqlite3
from contextlib import contextmanager
from pathlib import Path
from typing import Any, Callable, Dict, Iterable, Iterator, List, Mapping, Optional, Sequence, Set, Tuple, Union

_TOKEN_REGEX = re.compile(r"[^\W_]+(?:-[^\W_]+)*", re.UNICODE)
_INFLECTION_SUFFIXES: Tuple[str, ...] = (
    "erne", "ene", "ede", "ere", "et", "en", "er", "es", "te", "de", "e", "r", "s"
)
_DOUBLE_CONS_SUFFIXES = frozenset({"et", "en", "er", "e", "ede"})
_APPEND_E_SUFFIXES = frozenset({"erne", "en", "te", "de", "et", "er", "es", "s"})


def tokenize_raw(text: str) -> List[str]:
    return [m.group(0) for m in _TOKEN_REGEX.finditer(str(text or ""))]


def tokenize_lower(text: str) -> List[str]:
    return [t.lower() for t in tokenize_raw(text)]


def _starts_with_upper(tok: str) -> bool:
    return bool(tok) and tok[0].isupper()


def rule_inflection_candidates(tok_lower: str) -> Set[str]:
    if len(tok_lower) < 4:
        return set()
    cands: Set[str] = set()
    for suf in _INFLECTION_SUFFIXES:
        if tok_lower.endswith(suf):
            stem = tok_lower[: -len(suf)]
            if len(stem) >= 4:
                cands.add(stem)
                if suf in _DOUBLE_CONS_SUFFIXES and len(stem) >= 5 and stem[-1] == stem[-2] and stem[-1].isalpha():
                    cands.add(stem[:-1])
                if suf in _APPEND_E_SUFFIXES and not stem.endswith("e"):
                    cands.add(stem + "e")
    return cands


def _strip_genitive_s(tok: str) -> Optional[str]:
    if tok.endswith("'s") and len(tok) >= 4:
        return tok[:-2]
    if tok.endswith("’s") and len(tok) >= 4:
        return tok[:-2]
    if tok.endswith("s") and len(tok) >= 4 and not tok.endswith("ss"):
        return tok[:-1]
    return None


def select_glossary_and_exonyms(
    source: str,
    glossary: Sequence[Tuple[str, str]],
    target_lang: str = "中文",
    *,
    lemma_map: Optional[Mapping[str, Set[str]]] = None,
    exonym_lookup_fn: Optional[Callable[[Set[str]], Mapping[str, Tuple[str, str]]]] = None,
    max_terms: int = 4,
) -> List[Tuple[str, str]]:
    """
    1:1 Python mirror of `GlossaryHitFilter.select(...)`:
      1. Phase 1: User `glossary` gets exclusive priority (longer span wins on overlap).
      2. Phase 2: Remaining `max_terms - len(user_hits)` slots filled by `exonym_lookup_fn`
         using 1..3-grams + genitive `-s` fallback, rejecting spans overlapping user hits.
      3. Final list sorted by `first_pos` ascending; returns `[]` if nothing hits.
    """
    if target_lang != "中文" or (not glossary and exonym_lookup_fn is None) or not str(source or "").strip() or max_terms <= 0:
        return []

    src_raw_tokens = tokenize_raw(source)
    if not src_raw_tokens:
        return []
    src_tokens = [t.lower() for t in src_raw_tokens]

    lemmas = lemma_map or {}
    rule_cands_by_tok: Dict[str, Set[str]] = {}
    for tok in src_tokens:
        if len(tok) >= 4 and tok not in rule_cands_by_tok:
            rule_cands_by_tok[tok] = rule_inflection_candidates(tok)

    # Phase 1: User Glossary
    user_accepted: List[Tuple[int, int, int, int, Tuple[str, str]]] = []
    if glossary:
        raw_user: List[Tuple[int, int, int, Tuple[str, str]]] = []
        for idx, pair in enumerate(glossary):
            src_d, tgt_c = str(pair[0]).strip(), str(pair[1]).strip()
            if not src_d or not tgt_c:
                continue
            term_toks = tokenize_lower(src_d)
            if not term_toks or len(term_toks) > len(src_tokens):
                continue
            for i in range(len(src_tokens) - len(term_toks) + 1):
                matched = True
                for k, t_tok in enumerate(term_toks):
                    s_tok = src_tokens[i + k]
                    if (
                        t_tok != s_tok
                        and t_tok not in lemmas.get(s_tok, ())
                        and t_tok not in rule_cands_by_tok.get(s_tok, ())
                    ):
                        matched = False
                        break
                if matched:
                    raw_user.append((i, len(term_toks), idx, (src_d, tgt_c)))
                    break

        raw_user.sort(key=lambda h: (-h[1], h[0], h[2]))
        seen_keys: Set[str] = set()
        for pos, tlen, idx, pair in raw_user:
            k = pair[0].lower()
            if k in seen_keys:
                continue
            end = pos + tlen
            if any(pos < u_pos + u_len and u_pos < end for u_pos, u_len, _, _, _ in user_accepted):
                continue
            seen_keys.add(k)
            user_accepted.append((pos, tlen, 0, idx, pair))
            if len(user_accepted) >= max_terms:
                break

    # Phase 2: Exonyms
    exo_accepted: List[Tuple[int, int, int, int, Tuple[str, str]]] = []
    rem_slots = max_terms - len(user_accepted)
    if rem_slots > 0 and exonym_lookup_fn is not None:
        max_n = min(3, len(src_tokens))
        ngram_cands: Set[str] = set()
        for n in range(1, max_n + 1):
            for i in range(len(src_tokens) - n + 1):
                if not _starts_with_upper(src_raw_tokens[i]):
                    continue
                sub = src_tokens[i : i + n]
                ngram_cands.add(" ".join(sub))
                stem = _strip_genitive_s(sub[-1])
                if stem is not None:
                    ngram_cands.add(" ".join(sub[:-1] + [stem]))

        exo_map = exonym_lookup_fn(ngram_cands) if ngram_cands else {}
        if exo_map:
            raw_exo: List[Tuple[int, int, int, Tuple[str, str]]] = []
            e_idx = 0
            for n in range(max_n, 0, -1):
                for i in range(len(src_tokens) - n + 1):
                    if not _starts_with_upper(src_raw_tokens[i]):
                        continue
                    sub = src_tokens[i : i + n]
                    exact_k = " ".join(sub)
                    stem = _strip_genitive_s(sub[-1])
                    stem_k = " ".join(sub[:-1] + [stem]) if stem is not None else None
                    pair = exo_map.get(exact_k) or (exo_map.get(stem_k) if stem_k else None)
                    if not pair:
                        continue
                    src_d, tgt_c = str(pair[0]).strip(), str(pair[1]).strip()
                    if src_d and tgt_c:
                        raw_exo.append((i, n, e_idx, (src_d, tgt_c)))
                        e_idx += 1

            raw_exo.sort(key=lambda h: (-h[1], h[0], h[2]))
            seen_keys = {p[0].lower() for _, _, _, _, p in user_accepted}
            for pos, tlen, idx, pair in raw_exo:
                k = pair[0].lower()
                if k in seen_keys:
                    continue
                end = pos + tlen
                if any(pos < u_pos + u_len and u_pos < end for u_pos, u_len, _, _, _ in user_accepted):
                    continue
                if any(pos < e_pos + e_len and e_pos < end for e_pos, e_len, _, _, _ in exo_accepted):
                    continue
                seen_keys.add(k)
                exo_accepted.append((pos, tlen, 1, idx, pair))
                if len(exo_accepted) >= rem_slots:
                    break

    combined = user_accepted + exo_accepted
    combined.sort(key=lambda h: (h[0], h[2], h[3]))
    return [h[4] for h in combined]


def score_floor_probe(items: Sequence[Mapping[str, Any]], preds: Sequence[str]) -> Dict[str, Any]:
    """Deterministic scorer for `p19_floor_probe.jsonl` (`expected_floor_regex` & `forbidden_floor_regex`)."""
    if len(items) != len(preds):
        raise ValueError(f"items ({len(items)}) and preds ({len(preds)}) length mismatch")
    if not items:
        raise ValueError("items must be non-empty")
    hits = 0
    per_item: List[Dict[str, Any]] = []
    for it, pred in zip(items, preds):
        p = str(pred or "").strip()
        exp_re = re.compile(str(it["expected_floor_regex"]), re.DOTALL)
        forb_re_str = str(it.get("forbidden_floor_regex") or "").strip()
        exp_ok = bool(exp_re.search(p))
        forb_hit = bool(re.search(forb_re_str, p, re.DOTALL)) if forb_re_str else False
        ok = exp_ok and not forb_hit
        if ok:
            hits += 1
        per_item.append({"id": it.get("id"), "ok": ok, "exp_ok": exp_ok, "forb_hit": forb_hit, "pred": p})
    return {
        "n": len(items),
        "hits": hits,
        "accuracy": round(hits / float(len(items)), 4),
        "per_item": per_item,
    }


def load_sqlite_lemma_map(
    lexicon_db_or_conn: Union[Path, sqlite3.Connection],
    src_tokens: Iterable[str],
) -> Dict[str, Set[str]]:
    """Query Danish `inflections -> entries.lemma_lower` from `dk_lexicon_full_p14.db`."""
    cands = sorted({str(t).strip().lower() for t in src_tokens if len(str(t).strip()) >= 3})
    if not cands:
        return {}
    own_conn = isinstance(lexicon_db_or_conn, Path)
    con = (
        sqlite3.connect(f"file:{lexicon_db_or_conn.resolve()}?mode=ro", uri=True)
        if own_conn
        else lexicon_db_or_conn
    )
    try:
        ph = ",".join("?" for _ in cands)
        out: Dict[str, Set[str]] = {}
        for form_l, lem_l in con.execute(
            f"SELECT i.form_lower, e.lemma_lower "
            f"FROM inflections i JOIN entries e ON i.entry_id = e.id "
            f"WHERE e.lang = 'da' AND i.form_lower IN ({ph})",
            cands,
        ):
            out.setdefault(str(form_l).lower(), set()).add(str(lem_l).lower())
        return out
    finally:
        if own_conn:
            con.close()


@contextmanager
def open_sqlite_exonym_lookup(
    core_db: Path,
) -> Iterator[Callable[[Set[str]], Dict[str, Tuple[str, str]]]]:
    """Context manager yielding an `exonym_lookup_fn` backed by read-only `dk_proper_nouns_core.db`."""
    con = sqlite3.connect(f"file:{core_db.resolve()}?mode=ro", uri=True)
    try:
        def _lookup(ngrams: Set[str]) -> Dict[str, Tuple[str, str]]:
            if not ngrams:
                return {}
            lst = sorted(ngrams)
            ph = ",".join("?" for _ in lst)
            out: Dict[str, Tuple[str, str]] = {}
            for k, disp, zh in con.execute(
                f"SELECT key_lower, display_name, zh_exonym FROM proper_nouns "
                f"WHERE use_in_mt_glossary = 1 AND zh_exonym IS NOT NULL AND key_lower IN ({ph})",
                lst,
            ):
                out[str(k)] = (str(disp), str(zh))
            return out

        yield _lookup
    finally:
        con.close()
