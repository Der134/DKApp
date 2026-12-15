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


_DA_ONES: Tuple[str, ...] = ("", "en", "to", "tre", "fire", "fem", "seks", "syv", "otte", "ni")
_DA_TENS_20_90: Dict[int, str] = {
    20: "tyve",
    30: "tredive",
    40: "fyrre",
    50: "halvtreds",
    60: "tres",
    70: "halvfjerds",
    80: "firs",
    90: "halvfems",
}

_DA_SMALL_WORD_TO_NUM: Dict[str, int] = {
    "nul": 0, "en": 1, "én": 1, "et": 1, "ét": 1, "to": 2, "tre": 3, "fire": 4, "fem": 5,
    "seks": 6, "syv": 7, "otte": 8, "ni": 9, "ti": 10, "elleve": 11, "tolv": 12,
    "tretten": 13, "fjorten": 14, "femten": 15, "seksten": 16, "sytten": 17, "atten": 18, "nitten": 19,
}

DANISH_WORD_TO_NUM: Dict[str, int] = {
    **{
        (base if o == 0 else f"{_DA_ONES[o]}og{base}"): t + o
        for t, base in _DA_TENS_20_90.items()
        for o in range(10)
    },
    "halv et": 12,
    "halv to": 1,
    "halv tre": 2,
    "halv fire": 3,
    "halv fem": 4,
    "halv seks": 5,
    "halv syv": 6,
    "halv otte": 7,
    "halv ni": 8,
    "halv ti": 9,
    "halv elleve": 10,
    "halv tolv": 11,
}

_CURRENCY_FORBIDDEN_RE = re.compile(r"(?:瑞典克朗|挪威克朗|\bSEK\b|\bNOK\b)")
_UGE_SRC_RE = re.compile(r"\buge\s+(\d{1,2})\b", re.IGNORECASE)
_NUM_TOKEN_RE = re.compile(r"\b\d+(?:[.,]\d+)?\b")
_ZH_DIGITS = ("零", "一", "二", "三", "四", "五", "六", "七", "八", "九")


def _zh_cardinal_20_99(n: int) -> str:
    t, o = n // 10, n % 10
    if not (2 <= t <= 9):
        return ""
    return f"{_ZH_DIGITS[t]}十" if o == 0 else f"{_ZH_DIGITS[t]}十{_ZH_DIGITS[o]}"


_ZH_VIGESIMAL_WORD_MAP: Dict[int, str] = {n: _zh_cardinal_20_99(n) for n in range(20, 100)}
_ZH_SMALL_WORD_MAP: Dict[int, str] = {
    1: "一", 2: "(?:二|两)", 3: "三", 4: "四", 5: "五", 6: "六", 7: "七", 8: "八", 9: "九",
    10: "十", 11: "十一", 12: "十二", 13: "十三", 14: "十四", 15: "十五",
    16: "十六", 17: "十七", 18: "十八", 19: "十九",
}
_EN_HALF_HOUR_WORDS: Dict[int, str] = {
    1: "one thirty|half past one",
    2: "two thirty|half past two",
    3: "three thirty|half past three",
    4: "four thirty|half past four",
    5: "five thirty|half past five",
    6: "six thirty|half past six",
    7: "seven thirty|half past seven",
    8: "eight thirty|half past eight",
    9: "nine thirty|half past nine",
    10: "ten thirty|half past ten",
    11: "eleven thirty|half past eleven",
    12: "twelve thirty|half past twelve",
}


def _en_vigesimal_word(n: int) -> str:
    tens = {20: "twenty", 30: "thirty", 40: "forty", 50: "fifty", 60: "sixty", 70: "seventy", 80: "eighty", 90: "ninety"}
    ones = {1: "one", 2: "two", 3: "three", 4: "four", 5: "five", 6: "six", 7: "seven", 8: "eight", 9: "nine"}
    t, o = (n // 10) * 10, n % 10
    if t not in tens:
        return ""
    return tens[t] if o == 0 else f"{tens[t]}-{ones[o]}"


def _en_small_word(n: int) -> str:
    m = {
        1: "one", 2: "two", 3: "three", 4: "four", 5: "five", 6: "six", 7: "seven", 8: "eight", 9: "nine",
        10: "ten", 11: "eleven", 12: "twelve", 13: "thirteen", 14: "fourteen", 15: "fifteen",
        16: "sixteen", 17: "seventeen", 18: "eighteen", 19: "nineteen",
    }
    return m.get(n, "")


_ZH_HALF_HOUR_WORDS: Dict[int, str] = {
    1: "(?<![一二三四五六七八九十])一点半",
    2: "(?<![一二三四五六七八九十])(?:两点半|二点半)",
    3: "(?<![一二三四五六七八九十])三点半",
    4: "(?<![一二三四五六七八九十])四点半",
    5: "(?<![一二三四五六七八九十])五点半",
    6: "(?<![一二三四五六七八九十])六点半",
    7: "(?<![一二三四五六七八九十])七点半",
    8: "(?<![一二三四五六七八九十])八点半",
    9: "(?<![一二三四五六七八九十])九点半",
    10: "十点半",
    11: "十一点半",
    12: "十二点半",
}
_DA_HOUR_WORD_TO_INT: Dict[str, int] = {
    "et": 1, "ét": 1, "to": 2, "tre": 3, "fire": 4, "fem": 5, "seks": 6,
    "syv": 7, "otte": 8, "ni": 9, "ti": 10, "elleve": 11, "tolv": 12,
}
_ZH_HOUR_CHAR: Dict[int, str] = {
    1: "一", 2: "(?:两|二)", 3: "三", 4: "四", 5: "五", 6: "六",
    7: "七", 8: "八", 9: "九", 10: "十", 11: "十一", 12: "十二",
}
_EN_HOUR_WORD: Dict[int, str] = {
    1: "one", 2: "two", 3: "three", 4: "four", 5: "five", 6: "six",
    7: "seven", 8: "eight", 9: "nine", 10: "ten", 11: "eleven", 12: "twelve",
}
_DA_HUNDRED_MAP: Dict[str, int] = {
    "et": 1, "ét": 1, "to": 2, "tre": 3, "fire": 4, "fem": 5,
    "seks": 6, "syv": 7, "otte": 8, "ni": 9,
}
_ZH_HUNDRED_CHAR: Dict[int, str] = {
    1: "一百", 2: "(?:二百|两百)", 3: "三百", 4: "四百", 5: "五百",
    6: "六百", 7: "七百", 8: "八百", 9: "九百",
}
_EN_HUNDRED_WORD: Dict[int, str] = {
    1: "one", 2: "two", 3: "three", 4: "four", 5: "five",
    6: "six", 7: "seven", 8: "eight", 9: "nine",
}
_KVART_RE = re.compile(
    r"\bkvart\s+(i|over)\s+(et|ét|to|tre|fire|fem|seks|syv|otte|ni|ti|elleve|tolv|\d{1,2})\b",
    re.IGNORECASE,
)
_HUNDREDE_OG_RE = re.compile(
    r"\b(?:(et|ét|to|tre|fire|fem|seks|syv|otte|ni)\s+)?hundrede\s+og\s+([a-zæøåé]+)\b",
    re.IGNORECASE,
)
_HALV_COMPOUND_RE = re.compile(
    r"\b(?!(?:fem|ti|5|10)\s+(?:i|over)\s+)(?:(?:kl\.?|klokken)\s+)?halv(?:\s+(et|ét|1[0-2]|[1-9])|\s*(to|tre|fire|fem|seks|syv|otte|ni|ti|elleve|tolv))\b",
    re.IGNORECASE,
)
_MIN_AROUND_HALV_RE = re.compile(
    r"\b(?:(?:kl\.?|klokken)\s+)?(fem|ti|5|10)\s+(i|over)\s+halv(?:\s+(et|ét|1[0-2]|[1-9])|\s*(to|tre|fire|fem|seks|syv|otte|ni|ti|elleve|tolv))\b",
    re.IGNORECASE,
)


def _zh_num_boundary_re(zh_pat: str) -> str:
    return rf"(?<![一二三四五六七八九十百千万]){zh_pat}(?![一二三四五六七八九十])"


def _arabic_boundary_re(num_val: Union[int, str]) -> str:
    return rf"(?<!\d){re.escape(str(num_val))}(?!\d)"


def verify_num_clock_translation(
    src: str,
    hyp: str,
    tl: str,
    *,
    category: str = "",
    expected_regex: str = "",
    forbidden_regex: str = "",
) -> bool:
    """Deterministic verifier for Danish vigesimals, half-hours, quarters, week numbers, and DKK."""
    import p18_common as p18c

    s = str(src or "").strip()
    h = str(hyp or "").strip()
    if not s or not h:
        return False

    def _val_basic(_s: str, _h: str, _tl: str) -> bool:
        return bool(str(_h or "").strip())

    if not p18c.p19_rule_pass(_val_basic, s, h, tl):
        return False
    if _CURRENCY_FORBIDDEN_RE.search(h):
        return False
    if expected_regex and not re.search(expected_regex, h, re.IGNORECASE | re.DOTALL):
        return False
    if forbidden_regex and re.search(forbidden_regex, h, re.IGNORECASE | re.DOTALL):
        return False

    s_low = s.lower()
    # Half-hour offset check (supports both `halv otte` and `halvotte` without space)
    for hm_half in _HALV_COMPOUND_RE.finditer(s_low):
        # Skip if immediately preceded by `<fem|ti|5|10> <i|over> `
        prefix_ctx = s_low[: hm_half.start()]
        if re.search(r"\b(?:fem|ti|5|10)\s+(?:i|over)\s+$", prefix_ctx):
            continue
        hr_tok = (hm_half.group(1) or hm_half.group(2) or "").lower()
        hr_int = int(hr_tok) if hr_tok.isdigit() else _DA_HOUR_WORD_TO_INT.get(hr_tok, 0)
        if not (1 <= hr_int <= 12):
            continue
        exp_hr = 12 if hr_int == 1 else hr_int - 1
        bad_hr = 1 if exp_hr == 12 else exp_hr + 1
        if tl in ("中文", "Chinese"):
            exp_zh_hr = _ZH_HOUR_CHAR[exp_hr]
            bad_zh_hr = _ZH_HOUR_CHAR[bad_hr]
            exp_pat = (
                rf"(?<!\d)(?:{exp_hr:02d}|{exp_hr}):30"
                rf"|(?<!\d){exp_hr}点半"
                rf"|(?<![一二三四五六七八九十]){exp_zh_hr}点半"
            )
            bad_pat = (
                rf"(?<!\d)(?:{bad_hr:02d}|{bad_hr}):30"
                rf"|(?<!\d){bad_hr}点半"
                rf"|(?<![一二三四五六七八九十]){bad_zh_hr}点半"
            )
        else:
            exp_pat = rf"(?<!\d)(?:{exp_hr:02d}|{exp_hr}):30|\b(?:{_EN_HALF_HOUR_WORDS[exp_hr]})\b"
            bad_pat = rf"(?<!\d)(?:{bad_hr:02d}|{bad_hr}):30|\b(?:{_EN_HALF_HOUR_WORDS[bad_hr]})\b"
        if not re.search(exp_pat, h, re.IGNORECASE) or re.search(bad_pat, h, re.IGNORECASE):
            return False

    # Quarter-hour (kvart i / kvart over) check
    for qm in _KVART_RE.finditer(s_low):
        q_dir = qm.group(1).lower()
        hr_tok = qm.group(2).lower()
        hr = int(hr_tok) if hr_tok.isdigit() else _DA_HOUR_WORD_TO_INT.get(hr_tok, 0)
        if not (1 <= hr <= 12):
            continue
        prev_h = 12 if hr == 1 else hr - 1
        zh_hr, zh_prev = _ZH_HOUR_CHAR[hr], _ZH_HOUR_CHAR[prev_h]
        en_hr, en_prev = _EN_HOUR_WORD[hr], _EN_HOUR_WORD[prev_h]
        if q_dir == "i":
            if tl in ("中文", "Chinese"):
                exp_p = (
                    rf"(?<!\d)0?{prev_h}:45(?!\d)"
                    rf"|(?<!\d){prev_h}点(?:45(?!\d)|四十五|三刻)"
                    rf"|(?<![一二三四五六七八九十]){zh_prev}点(?:45(?!\d)|四十五|三刻)"
                    rf"|差(?:一刻|15分|十五分)(?:(?<!\d){hr}|(?<![一二三四五六七八九十]){zh_hr})点"
                )
                bad_p = (
                    rf"(?<!\d)0?{hr}:(?:15|45)(?!\d)"
                    rf"|(?<!\d){hr}点(?:15(?!\d)|45(?!\d)|十五|四十五|一刻|三刻)"
                    rf"|(?<![一二三四五六七八九十]){zh_hr}点(?:15(?!\d)|45(?!\d)|十五|四十五|一刻|三刻)"
                )
            else:
                exp_p = rf"(?<!\d)0?{prev_h}:45(?!\d)|\bquarter\s+to\s+(?:{hr}|{en_hr})\b|\b(?:{prev_h}|{en_prev})[- ]forty[- ]five\b"
                bad_p = rf"(?<!\d)0?{hr}:(?:15|45)(?!\d)|\bquarter\s+past\s+(?:{hr}|{en_hr})\b"
        else:  # "over"
            if tl in ("中文", "Chinese"):
                exp_p = (
                    rf"(?<!\d)0?{hr}:15(?!\d)"
                    rf"|(?<!\d){hr}点(?:15(?!\d)|十五|一刻)"
                    rf"|(?<![一二三四五六七八九十]){zh_hr}点(?:15(?!\d)|十五|一刻)"
                )
                bad_p = (
                    rf"(?<!\d)0?{prev_h}:45(?!\d)|(?<!\d)0?{hr}:45(?!\d)"
                    rf"|(?<!\d){prev_h}点(?:45(?!\d)|四十五|三刻)"
                    rf"|(?<![一二三四五六七八九十]){zh_prev}点(?:45(?!\d)|四十五|三刻)"
                    rf"|差(?:一刻|15分|十五分)(?:(?<!\d){hr}|(?<![一二三四五六七八九十]){zh_hr})点"
                )
            else:
                exp_p = rf"(?<!\d)0?{hr}:15(?!\d)|\bquarter\s+past\s+(?:{hr}|{en_hr})\b|\b(?:{hr}|{en_hr})[- ]fifteen\b"
                bad_p = rf"(?<!\d)0?{prev_h}:45(?!\d)|(?<!\d)0?{hr}:45(?!\d)|\bquarter\s+to\s+(?:{hr}|{en_hr})\b"
        if not re.search(exp_p, h, re.IGNORECASE) or re.search(bad_p, h, re.IGNORECASE):
            return False

    # 3-digit hundreds + vigesimal/cardinal check: [(et|to|...)] hundrede og <1..99>
    h_low = h.lower()
    hundrede_spans: List[Tuple[int, int]] = []
    for hm in _HUNDREDE_OG_RE.finditer(s_low):
        h_word = (hm.group(1) or "et").lower()
        tail_w = hm.group(2).lower()
        h_val = _DA_HUNDRED_MAP.get(h_word)
        tail_val = DANISH_WORD_TO_NUM.get(tail_w)
        if tail_val is None:
            tail_val = _DA_SMALL_WORD_TO_NUM.get(tail_w)
        if h_val is None or tail_val is None or not (1 <= tail_val <= 99):
            continue
        hundrede_spans.append((hm.start(), hm.end()))
        total = h_val * 100 + tail_val
        if tail_val < 10:
            zh_tail = f"零{_ZH_SMALL_WORD_MAP[tail_val]}"
            en_tail = _en_small_word(tail_val)
        elif tail_val < 20:
            zh_tail = f"一{_ZH_SMALL_WORD_MAP[tail_val]}" if tail_val == 10 else f"一{_ZH_SMALL_WORD_MAP[tail_val]}"
            en_tail = _en_small_word(tail_val)
        else:
            zh_tail = _ZH_VIGESIMAL_WORD_MAP.get(tail_val, "")
            en_tail = _en_vigesimal_word(tail_val)
        zh_3_pat = _zh_num_boundary_re(f"{_ZH_HUNDRED_CHAR[h_val]}{zh_tail}") if zh_tail else ""
        en_3_pat = (
            rf"\b{_EN_HUNDRED_WORD[h_val]}\s+hundred\s+(?:and\s+)?{en_tail.replace('-', '[- ]')}\b(?![- ](?:one|two|three|four|five|six|seven|eight|nine)\b)"
            if en_tail
            else ""
        )
        ok_3 = (
            bool(re.search(_arabic_boundary_re(total), h))
            or (bool(zh_3_pat) and bool(re.search(zh_3_pat, h)))
            or ((tl not in ("中文", "Chinese")) and bool(en_3_pat) and bool(re.search(en_3_pat, h_low)))
        )
        if not ok_3:
            return False

    # Mask matched `<hundrede og ...>` spans before standalone vigesimal check
    if hundrede_spans:
        chars = list(s_low)
        for st, en in hundrede_spans:
            for k in range(st, en):
                chars[k] = " "
        s_low_for_vig = "".join(chars)
    else:
        s_low_for_vig = s_low

    # Standalone vigesimal/cardinal (20..99) check with strict numeric & Chinese boundaries
    for vig_word, num_val in DANISH_WORD_TO_NUM.items():
        if not vig_word.startswith("halv ") and re.search(rf"\b{re.escape(vig_word)}\b", s_low_for_vig):
            zh_w = _ZH_VIGESIMAL_WORD_MAP.get(num_val, "")
            en_w = _en_vigesimal_word(num_val)
            arabic_ok = bool(re.search(_arabic_boundary_re(num_val), h))
            zh_ok = bool(zh_w) and bool(re.search(_zh_num_boundary_re(zh_w), h))
            en_ok = False
            if (tl not in ("中文", "Chinese")) and en_w:
                en_pat = rf"\b{en_w.replace('-', '[- ]')}\b(?![- ](?:one|two|three|four|five|six|seven|eight|nine)\b)"
                en_ok = bool(re.search(en_pat, h_low))
            if not arabic_ok and not zh_ok and not en_ok:
                return False

    # Week number check
    for m in _UGE_SRC_RE.finditer(s_low):
        wk = m.group(1)
        if tl in ("中文", "Chinese"):
            if not re.search(rf"第\s*(?<!\d){wk}(?!\d)\s*周", h):
                return False
        else:
            if not re.search(rf"\bweek\s*(?<!\d){wk}(?!\d)\b", h, re.IGNORECASE):
                return False

    # Numeric preservation check for digits in src (with digit boundary)
    for num_m in _NUM_TOKEN_RE.finditer(s):
        tok = num_m.group(0).replace(",", ".")
        base_int = tok.split(".")[0]
        if not (re.search(_arabic_boundary_re(tok), h) or re.search(_arabic_boundary_re(base_int), h)):
            return False
    return True


def score_num_clock_probe(items: Sequence[Mapping[str, Any]], preds: Sequence[str]) -> Dict[str, Any]:
    """Deterministic scorer for `p19_num_clock_probe.jsonl` (`expected_regex` & `forbidden_regex`)."""
    if len(items) != len(preds):
        raise ValueError(f"items ({len(items)}) and preds ({len(preds)}) length mismatch")
    if not items:
        raise ValueError("items must be non-empty")
    hits = 0
    by_cat: Dict[str, Dict[str, Any]] = {}
    per_item: List[Dict[str, Any]] = []
    for it, pred in zip(items, preds):
        p = str(pred or "").strip()
        cat = str(it.get("category") or "unknown")
        exp_re = re.compile(str(it["expected_regex"]), re.IGNORECASE | re.DOTALL)
        forb_re_str = str(it.get("forbidden_regex") or "").strip()
        exp_ok = bool(exp_re.search(p))
        forb_hit = bool(re.search(forb_re_str, p, re.IGNORECASE | re.DOTALL)) if forb_re_str else False
        ok = exp_ok and not forb_hit
        if ok:
            hits += 1
        st = by_cat.setdefault(cat, {"hits": 0, "total": 0})
        st["total"] += 1
        if ok:
            st["hits"] += 1
        per_item.append({"id": it.get("id"), "category": cat, "ok": ok, "exp_ok": exp_ok, "forb_hit": forb_hit, "pred": p})
    for st in by_cat.values():
        st["accuracy"] = round(st["hits"] / float(max(1, st["total"])), 4)
    return {
        "total": len(items),
        "hits": hits,
        "accuracy": round(hits / float(len(items)), 4),
        "by_category": by_cat,
        "per_item": per_item,
    }


# ---------------------------------------------------------------------------
# Pre-registered Symmetric Chinese Number Normalizer & Self-Test
# ---------------------------------------------------------------------------

_ZH_NUM_CHAR_VAL: Dict[str, int] = {
    "零": 0, "〇": 0, "一": 1, "二": 2, "两": 2, "三": 3, "四": 4,
    "五": 5, "六": 6, "七": 7, "八": 8, "九": 9,
}

# Order matters: longer/hundreds+thousands first, then tens (10..99)
_ZH_CARDINAL_EXPR_RE = re.compile(
    r"(?<![一二三四五六七八九十百千万0-9])"
    r"("
    r"[一二两三四五六七八九]千(?:零?[一二两三四五六七八九]百(?:(?:零?[一二两三四五六七八九])|(?:[一二两三四五六七八九]?十[一二三四五六七八九]?))?|零[一二三四五六七八九])?"
    r"|[一二两三四五六七八九]百(?:[一二三四五六七八九]十[一二三四五六七八九]?|十[一二三四五六七八九]?|零[一二三四五六七八九])?"
    r"|[二三四五六七八九]十[一二三四五六七八九]?"
    r"|十[一二三四五六七八九]"
    r")"
    r"(?![一二三四五六七八九十百千万0-9])"
)


def _parse_zh_cardinal_int(expr: str) -> Optional[int]:
    """Parse unambiguous Chinese cardinal integer expression in [11, 9999] or [20, 9999]."""
    s = str(expr or "").strip()
    if not s:
        return None
    if s.startswith("十"):
        if len(s) == 2 and s[1] in _ZH_NUM_CHAR_VAL:
            return 10 + _ZH_NUM_CHAR_VAL[s[1]]
        return None
    total = 0
    cur = 0
    last_unit = 10000
    saw_unit = False
    i = 0
    while i < len(s):
        ch = s[i]
        if ch in _ZH_NUM_CHAR_VAL:
            val = _ZH_NUM_CHAR_VAL[ch]
            if val == 0:
                cur = 0
                i += 1
                continue
            cur = val
            i += 1
        elif ch in ("十", "百", "千"):
            unit = {"十": 10, "百": 100, "千": 1000}[ch]
            if unit >= last_unit:
                return None
            mult = cur if cur > 0 else 1
            total += mult * unit
            cur = 0
            last_unit = unit
            saw_unit = True
            i += 1
        else:
            return None
    if cur > 0:
        # Handle colloquial "一百四" -> 140 when trailing digit after 百/千 without 零
        if last_unit in (100, 1000) and "零" not in s and len(s) >= 3 and s[-2] in ("百", "千"):
            total += cur * (last_unit // 10)
        else:
            total += cur
    if not saw_unit:
        return None
    return total


def normalize_zh_numbers_symmetric(text: str) -> str:
    """
    Pre-registered symmetric normalizer for Chinese cardinal numbers (>=11 or tens >=20) -> Arabic digits.
    Leaves idioms like 十分/一起/一般 untouched and never collapses boundaries.
    """
    s = str(text or "")
    if not s:
        return s

    def _repl(m: re.Match[str]) -> str:
        val = _parse_zh_cardinal_int(m.group(1))
        return str(val) if val is not None else m.group(0)

    out = _ZH_CARDINAL_EXPR_RE.sub(_repl, s)
    # Also normalize standalone Chinese "十" only when clearly part of clock/minute/kr/number contexts
    out = re.sub(r"(?<![一二三四五六七八九十百千万0-9])十(?=(?:点|分钟|克朗|丹麦克朗|块钱|元|人|个|岁|米|公里|千米|平方米))", "10", out)
    return out


def must_contain_hit_symmetric(pred: str, must_contain: Sequence[str], *, track: str = "asr_spoken") -> bool:
    """
    Boundary-safe symmetric `must_contain` matcher:
      - Normalizes Chinese numbers in `pred` via `normalize_zh_numbers_symmetric`.
      - For numeric `mc` tokens (all digits), uses `(?<!\\d){mc}(?!\\d)` so '90' NEVER matches '95' and '70' NEVER matches '370'.
    """
    norm_pred = normalize_zh_numbers_symmetric(str(pred or ""))
    norm_low = norm_pred.lower()
    if not must_contain:
        return True
    checks: List[bool] = []
    for mc in must_contain:
        mc_s = str(mc or "").strip()
        if not mc_s:
            continue
        if mc_s.isdigit():
            checks.append(bool(re.search(rf"(?<!\d){re.escape(mc_s)}(?!\d)", norm_pred)))
        else:
            checks.append(mc_s.lower() in norm_low)
    if not checks:
        return True
    return all(checks) if track == "glossary" else any(checks)


def verify_symmetric_number_normalizer() -> Dict[str, Any]:
    """Self-check with gold positive pairs and wrong-number negative pairs (e.g. 90 != 95)."""
    positives = [
        ("药店里的药要六十克朗", ["60"], True),
        ("延误了九十分钟", ["90"], True),
        ("行李寄存费用为三百七十克朗", ["370"], True),
        ("出租车费用为四百九十克朗", ["490"], True),
        ("车票价格为一百四十克朗", ["140"], True),
        ("延误了二十五分钟", ["25"], True),
        ("延误了十五分钟", ["15"], True),
        ("延误了十分钟", ["10"], True),
    ]
    negatives = [
        ("延误了九十五分钟", ["90"], False),
        ("行李寄存费用为三百七十五克朗", ["370"], False),
        ("延误了七十五分钟", ["70"], False),
        ("门票要五十五克朗", ["50"], False),
        ("延误了六十五分钟", ["60"], False),
        ("行李寄存费用为三百七十克朗", ["70"], False),
        ("今天天气十分好", ["10"], False),
    ]
    for txt, mc, exp in positives + negatives:
        got = must_contain_hit_symmetric(txt, mc, track="asr_spoken")
        assert got == exp, f"Symmetric normalizer self-check failed: text={txt!r} mc={mc} exp={exp} got={got}"
    return {"positives": len(positives), "negatives": len(negatives), "ok": True}


# ---------------------------------------------------------------------------
# 1:1 Python Mirror of `DanishMtPreNormalizer.kt`
# ---------------------------------------------------------------------------

_MT_PRENORM_TARGETS = frozenset({"中文", "英语", "Chinese", "English"})
_MT_MIN_AROUND_HALV_RE = re.compile(
    r"(?<![a-zæøåé0-9_])(?:(kl\.?|klokken)\s+)?(fem|ti|5|10)\s+(i|over)\s+halv(?:\s+(et|ét|1[0-2]|[1-9])|\s*(to|tre|fire|fem|seks|syv|otte|ni|ti|elleve|tolv))(?![a-zæøåé0-9_])",
    re.IGNORECASE,
)
_MT_HALV_CLOCK_RE = re.compile(
    r"(?<![a-zæøåé0-9_])(?:(kl\.?|klokken)\s+)?halv(?:\s+(et|ét|1[0-2]|[1-9])|\s*(to|tre|fire|fem|seks|syv|otte|ni|ti|elleve|tolv))(?![a-zæøåé0-9_])",
    re.IGNORECASE,
)
_MT_KVART_CLOCK_RE = re.compile(
    r"(?<![a-zæøåé0-9_])(?:(kl\.?|klokken)\s+)?kvart\s+(i|over)\s+(et|ét|to|tre|fire|fem|seks|syv|otte|ni|ti|elleve|tolv|1[0-2]|[1-9])(?![a-zæøåé0-9_])",
    re.IGNORECASE,
)
_MT_HUNDREDE_OG_RE = re.compile(
    r"(?<![a-zæøåé0-9_])(?:(et|ét|to|tre|fire|fem|seks|syv|otte|ni)\s+)?hundrede\s+og\s+([a-zæøåé]+)(?![a-zæøåé0-9_])(?!\s+(?:halv|kvart)(?![a-zæøåé0-9_]))",
    re.IGNORECASE,
)
_MT_VIGESIMAL_RE = re.compile(
    r"(?<![a-zæøåé0-9_])((?:(?:en|én|et|ét|to|tre|fire|fem|seks|syv|otte|ni)og)?(?:halvtreds|tres|halvfjerds|firs|halvfems)(?:indstyve)?)(?![a-zæøåé0-9_])",
    re.IGNORECASE,
)
_MT_HOUR_WORDS: Dict[str, int] = {
    "et": 1, "ét": 1, "1": 1, "to": 2, "2": 2, "tre": 3, "3": 3, "fire": 4, "4": 4,
    "fem": 5, "5": 5, "seks": 6, "6": 6, "syv": 7, "7": 7, "otte": 8, "8": 8,
    "ni": 9, "9": 9, "ti": 10, "10": 10, "elleve": 11, "11": 11, "tolv": 12, "12": 12,
}
_MT_TENS_LONG_TO_VAL: Dict[str, int] = {
    "tyve": 20, "tredive": 30, "fyrre": 40, "fyrretyve": 40,
    "halvtreds": 50, "halvtredsindstyve": 50,
    "tres": 60, "tresindstyve": 60,
    "halvfjerds": 70, "halvfjerdsindstyve": 70,
    "firs": 80, "firsindstyve": 80,
    "halvfems": 90, "halvfemsindstyve": 90,
}
_MT_UNIT_DIGITS: Dict[str, int] = {
    "en": 1, "én": 1, "et": 1, "ét": 1, "to": 2, "tre": 3, "fire": 4,
    "fem": 5, "seks": 6, "syv": 7, "otte": 8, "ni": 9,
}


def _parse_single_danish_int_for_mt(word: str) -> Optional[int]:
    w = str(word or "").strip().lower()
    if w in _DA_SMALL_WORD_TO_NUM:
        return _DA_SMALL_WORD_TO_NUM[w]
    if w in _MT_TENS_LONG_TO_VAL:
        return _MT_TENS_LONG_TO_VAL[w]
    m = re.match(r"^([a-zæøåé]+)og([a-zæøå]+)$", w)
    if m:
        ones = _MT_UNIT_DIGITS.get(m.group(1))
        tens = _MT_TENS_LONG_TO_VAL.get(m.group(2))
        if ones is not None and tens is not None:
            return tens + ones
    return None


def _normalize_clock_traps_for_mt(danish_text: str) -> str:
    occupied: List[Tuple[int, int]] = []
    traps: List[Tuple[int, int, str]] = []

    def _overlaps(st: int, en: int) -> bool:
        return any(a < en and st < b for a, b in occupied)

    for m in _MT_MIN_AROUND_HALV_RE.finditer(danish_text):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        mw = m.group(2).lower()
        mv = 5 if mw in ("fem", "5") else (10 if mw in ("ti", "10") else None)
        hr = _MT_HOUR_WORDS.get((m.group(4) or m.group(5) or "").lower())
        if mv is not None and hr is not None:
            prev_h = 12 if hr == 1 else hr - 1
            minute = (30 - mv) if m.group(3).lower() == "i" else (30 + mv)
            occupied.append((st, en))
            traps.append((st, en, f"{prev_h:02d}:{minute:02d}"))

    for m in _MT_HALV_CLOCK_RE.finditer(danish_text):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        hr = _MT_HOUR_WORDS.get((m.group(2) or m.group(3) or "").lower())
        if hr is not None:
            prev_h = 12 if hr == 1 else hr - 1
            occupied.append((st, en))
            traps.append((st, en, f"{prev_h:02d}:30"))

    for m in _MT_KVART_CLOCK_RE.finditer(danish_text):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        hr = _MT_HOUR_WORDS.get(m.group(3).lower())
        if hr is not None:
            if m.group(2).lower() == "i":
                h_out, min_out = (12 if hr == 1 else hr - 1), 45
            else:
                h_out, min_out = hr, 15
            occupied.append((st, en))
            traps.append((st, en, f"{h_out:02d}:{min_out:02d}"))

    if not traps:
        return danish_text

    out = danish_text
    for st, en, disp in sorted(traps, key=lambda x: x[0], reverse=True):
        prefix_before = out[:st].rstrip().lower()
        already_kl = prefix_before.endswith("kl.") or prefix_before.endswith("kl") or prefix_before.endswith("klokken")
        repl = disp if already_kl else f"kl. {disp}"
        out = out[:st] + repl + out[en:]
    return out


def normalize_danish_for_mt(source_text: str, target_lang: str = "中文") -> str:
    """
    1:1 Python mirror of `DanishMtPreNormalizer.normalizeForMt(sourceText, targetLang)`:
      - Active only for DA->ZH and DA->EN (`target_lang in ("中文", "英语", "Chinese", "English")`).
      - 1) Clock traps (`fem/ti i/over halv`, `halv <hr>` incl. `halvotte`, `kvart i/over <hr>`) -> `kl. HH:MM`.
      - 2) `<mult?> hundrede og <1..99>` -> Arabic integer (`tre hundrede og halvfjerds` -> `370`).
      - 3) Spoken vigesimal `50..99` (`tres` -> `60`, `halvfems` -> `90`, etc.) -> Arabic integer.
      - Never rewrites `stuen` / `st.` / `1. sal` floors.
    """
    if not source_text or target_lang not in _MT_PRENORM_TARGETS:
        return source_text
    out = _normalize_clock_traps_for_mt(source_text)

    def _repl_hundrede(m: re.Match[str]) -> str:
        mult_w = (m.group(1) or "et").lower()
        tail_w = m.group(2).lower()
        mult_v = _DA_HUNDRED_MAP.get(mult_w)
        tail_v = _parse_single_danish_int_for_mt(tail_w)
        if mult_v is None or tail_v is None or not (1 <= tail_v <= 99):
            return m.group(0)
        return str(mult_v * 100 + tail_v)

    out = _MT_HUNDREDE_OG_RE.sub(_repl_hundrede, out)

    def _repl_vig(m: re.Match[str]) -> str:
        val = _parse_single_danish_int_for_mt(m.group(1))
        if val is not None and 50 <= val <= 99:
            return str(val)
        return m.group(0)

    out = _MT_VIGESIMAL_RE.sub(_repl_vig, out)
    return out

