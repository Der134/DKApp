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


DANISH_WORD_TO_NUM: Dict[str, int] = {
    "halvtreds": 50,
    "enoghalvtreds": 51,
    "tooghalvtreds": 52,
    "treoghalvtreds": 53,
    "fireoghalvtreds": 54,
    "femoghalvtreds": 55,
    "seksoghalvtreds": 56,
    "syvoghalvtreds": 57,
    "otteoghalvtreds": 58,
    "nioghalvtreds": 59,
    "tres": 60,
    "enogtres": 61,
    "toogtres": 62,
    "treogtres": 63,
    "fireogtres": 64,
    "femogtres": 65,
    "seksogtres": 66,
    "syvogtres": 67,
    "otteogtres": 68,
    "niogtres": 69,
    "halvfjerds": 70,
    "enoghalvfjerds": 71,
    "tooghalvfjerds": 72,
    "treoghalvfjerds": 73,
    "fireoghalvfjerds": 74,
    "femoghalvfjerds": 75,
    "seksoghalvfjerds": 76,
    "syvoghalvfjerds": 77,
    "otteoghalvfjerds": 78,
    "nioghalvfjerds": 79,
    "firs": 80,
    "enogfirs": 81,
    "toogfirs": 82,
    "treogfirs": 83,
    "fireogfirs": 84,
    "femogfirs": 85,
    "seksogfirs": 86,
    "syvogfirs": 87,
    "otteogfirs": 88,
    "niogfirs": 89,
    "halvfems": 90,
    "enoghalvfems": 91,
    "tooghalvfems": 92,
    "treoghalvfems": 93,
    "fireoghalvfems": 94,
    "femoghalvfems": 95,
    "seksoghalvfems": 96,
    "syvoghalvfems": 97,
    "otteoghalvfems": 98,
    "nioghalvfems": 99,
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
_ZH_VIGESIMAL_WORD_MAP: Dict[int, str] = {
    50: "五十", 51: "五十一", 52: "五十二", 53: "五十三", 54: "五十四", 55: "五十五",
    56: "五十六", 57: "五十七", 58: "五十八", 59: "五十九",
    60: "六十", 61: "六十一", 62: "六十二", 63: "六十三", 64: "六十四", 65: "六十五",
    66: "六十六", 67: "六十七", 68: "六十八", 69: "六十九",
    70: "七十", 71: "七十一", 72: "七十二", 73: "七十三", 74: "七十四", 75: "七十五",
    76: "七十六", 77: "七十七", 78: "七十八", 79: "七十九",
    80: "八十", 81: "八十一", 82: "八十二", 83: "八十三", 84: "八十四", 85: "八十五",
    86: "八十六", 87: "八十七", 88: "八十八", 89: "八十九",
    90: "九十", 91: "九十一", 92: "九十二", 93: "九十三", 94: "九十四", 95: "九十五",
    96: "九十六", 97: "九十七", 98: "九十八", 99: "九十九",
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
    tens = {50: "fifty", 60: "sixty", 70: "seventy", 80: "eighty", 90: "ninety"}
    ones = {1: "one", 2: "two", 3: "three", 4: "four", 5: "five", 6: "six", 7: "seven", 8: "eight", 9: "nine"}
    t, o = (n // 10) * 10, n % 10
    if t not in tens:
        return ""
    return tens[t] if o == 0 else f"{tens[t]}-{ones[o]}"
_ZH_HALF_HOUR_WORDS: Dict[int, str] = {
    1: "一点半", 2: "两点半|二点半", 3: "三点半", 4: "四点半",
    5: "五点半", 6: "六点半", 7: "七点半", 8: "八点半",
    9: "九点半", 10: "十点半", 11: "十一点半", 12: "十二点半",
}
_DA_HOUR_WORD_TO_INT: Dict[str, int] = {
    "et": 1, "to": 2, "tre": 3, "fire": 4, "fem": 5, "seks": 6,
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
_DA_HUNDRED_MAP: Dict[str, int] = {"et": 1, "to": 2, "tre": 3, "fire": 4, "fem": 5}
_ZH_HUNDRED_CHAR: Dict[int, str] = {1: "一百", 2: "(?:二百|两百)", 3: "三百", 4: "四百", 5: "五百"}
_EN_HUNDRED_WORD: Dict[int, str] = {1: "one", 2: "two", 3: "three", 4: "four", 5: "five"}
_KVART_RE = re.compile(
    r"\bkvart\s+(i|over)\s+(et|to|tre|fire|fem|seks|syv|otte|ni|ti|elleve|tolv|\d{1,2})\b",
    re.IGNORECASE,
)
_HUNDREDE_OG_RE = re.compile(r"\b(et|to|tre|fire|fem)\s+hundrede\s+og\s+([a-zæøå]+)\b", re.IGNORECASE)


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
    # Half-hour offset check
    for hw_phrase, exp_hr in DANISH_WORD_TO_NUM.items():
        if hw_phrase.startswith("halv ") and re.search(rf"\b{re.escape(hw_phrase)}\b", s_low):
            bad_hr = 1 if exp_hr == 12 else exp_hr + 1
            if tl in ("中文", "Chinese"):
                exp_pat = rf"(?:{exp_hr:02d}|{exp_hr}):30|{exp_hr}点半|{_ZH_HALF_HOUR_WORDS[exp_hr]}"
                bad_pat = rf"(?<!\d)(?:{bad_hr:02d}|{bad_hr}):30|(?<!\d){bad_hr}点半|{_ZH_HALF_HOUR_WORDS[bad_hr]}"
            else:
                exp_pat = rf"(?:{exp_hr:02d}|{exp_hr}):30|{_EN_HALF_HOUR_WORDS[exp_hr]}"
                bad_pat = rf"(?<!\d)(?:{bad_hr:02d}|{bad_hr}):30|{_EN_HALF_HOUR_WORDS[bad_hr]}"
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
                    rf"(?:0?{prev_h}:45|(?:{prev_h}|{zh_prev})点(?:45|四十五|三刻)|"
                    rf"差(?:一刻|15分|十五分)(?:{hr}|{zh_hr})点)"
                )
                bad_p = (
                    rf"(?<!\d)(?:0?{hr}:15|0?{hr}:45|"
                    rf"(?:{hr}|{zh_hr})点(?:15|十五|45|四十五|一刻|三刻))"
                )
            else:
                exp_p = rf"(?:0?{prev_h}:45|quarter\s+to\s+(?:{hr}|{en_hr})|(?:{prev_h}|{en_prev})\s+forty[- ]five)"
                bad_p = rf"(?<!\d)(?:0?{hr}:15|0?{hr}:45|quarter\s+past\s+(?:{hr}|{en_hr}))"
        else:  # "over"
            if tl in ("中文", "Chinese"):
                exp_p = rf"(?:0?{hr}:15|(?:{hr}|{zh_hr})点(?:15|十五|一刻))"
                bad_p = (
                    rf"(?<!\d)(?:0?{prev_h}:45|0?{hr}:45|"
                    rf"(?:{prev_h}|{zh_prev})点(?:45|四十五)|差(?:一刻|15分|十五分)(?:{hr}|{zh_hr})点)"
                )
            else:
                exp_p = rf"(?:0?{hr}:15|quarter\s+past\s+(?:{hr}|{en_hr})|(?:{hr}|{en_hr})\s+fifteen)"
                bad_p = rf"(?<!\d)(?:0?{prev_h}:45|0?{hr}:45|quarter\s+to\s+(?:{hr}|{en_hr}))"
        if not re.search(exp_p, h, re.IGNORECASE) or re.search(bad_p, h, re.IGNORECASE):
            return False

    # 3-digit hundreds + vigesimal check: (et|to|tre|fire|fem) hundrede og <vigesimal>
    h_low = h.lower()
    for hm in _HUNDREDE_OG_RE.finditer(s_low):
        h_word, vig_w = hm.group(1).lower(), hm.group(2).lower()
        h_val = _DA_HUNDRED_MAP.get(h_word)
        vig_val = DANISH_WORD_TO_NUM.get(vig_w)
        if h_val is None or vig_val is None:
            continue
        total = h_val * 100 + vig_val
        zh_3 = f"{_ZH_HUNDRED_CHAR[h_val]}{_ZH_VIGESIMAL_WORD_MAP.get(vig_val, '')}"
        en_vig = _en_vigesimal_word(vig_val)
        en_3 = rf"{_EN_HUNDRED_WORD[h_val]}\s+hundred\s+(?:and\s+)?{en_vig.replace('-', '[- ]')}" if en_vig else ""
        ok_3 = (str(total) in h) or bool(re.search(zh_3, h)) or (bool(en_3) and bool(re.search(en_3, h_low)))
        if not ok_3:
            return False

    # Vigesimal check
    for vig_word, num_val in DANISH_WORD_TO_NUM.items():
        if not vig_word.startswith("halv ") and re.search(rf"\b{re.escape(vig_word)}\b", s_low):
            zh_w = _ZH_VIGESIMAL_WORD_MAP.get(num_val, "")
            en_w = _en_vigesimal_word(num_val)
            en_ok = (tl not in ("中文", "Chinese")) and bool(en_w) and (en_w in h_low or en_w.replace("-", " ") in h_low)
            zh_ok = bool(zh_w) and (zh_w in h)
            if str(num_val) not in h and not zh_ok and not en_ok:
                return False

    # Week number check
    for m in _UGE_SRC_RE.finditer(s_low):
        wk = m.group(1)
        if tl in ("中文", "Chinese"):
            if not re.search(rf"第\s*{wk}\s*周", h):
                return False
        else:
            if not re.search(rf"\bweek\s*{wk}\b", h, re.IGNORECASE):
                return False

    # Numeric preservation check for digits in src
    for num_m in _NUM_TOKEN_RE.finditer(s):
        tok = num_m.group(0).replace(",", ".")
        base_int = tok.split(".")[0]
        if base_int not in h and tok not in h:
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
