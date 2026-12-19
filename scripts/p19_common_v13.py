#!/usr/bin/env python3
"""
DKApp P19 v1.3.1 Numeric & Clock Evaluator (independent revision; leaves `p19_common.py` untouched).

Key upgrades over `scripts/p19_common.py`:
  1. `normalize_danish_for_mt`: 1:1 mirror of updated Kotlin `DanishMtPreNormalizer.kt`
     using explicit horizontal whitespace `[ \\t\\u00A0]` (no `\\s`, no `(?u)`), teen-year guard
     (`i nitten hundrede og treogfirs`), `Douglas firs` guard, unit/fraction/hyphen/coord guards,
     `kl` word-boundary guard (`Cykl halv otte` -> `Cykl kl. 07:30`), and `en kvart i fem` -> `kl. 04:45`.
  2. Structured `Decimal` extractor with strict numeric/word/Chinese boundaries (no substring false passes).
  3. Q5 time-of-day period fidelity:
     - Source period unknown -> reject added `凌晨/早上/上午/下午/晚上/夜里/am/pm` etc.
     - Source period explicit (e.g. `nc_20` `i morgen tidlig`) -> require matching period, reject missing/conflict.
     - Meal nouns (`午餐/午饭/晚饭/早饭`) are NOT treated as period modifiers.
  4. Dual-event ordered comparison (accepts `halv fem og halv seks` -> `4:30和5:30`, rejects swapped times).
  5. Explicit `MANUAL_REVIEW` isolation: never counted as PASS/hit, never removed from denominator.
  6. Two independent entry points:
     - `score_num_clock_probe(items, preds, *, mode="full"|"numeric_probe")`
     - `verify_num_clock_translation(src, hyp, tl, *, category="", return_detail=False)`
"""

from __future__ import annotations

import re
from collections import Counter
from decimal import Decimal, InvalidOperation
from typing import Any, Dict, List, Mapping, Optional, Sequence, Tuple, Union

VERSION = "p19_common_v13.2"

HWS = r"[ \t\u00A0]"
_MT_PRENORM_TARGETS = frozenset({"中文", "英语", "Chinese", "English"})

_HOUR_WORDS: Dict[str, int] = {
    "et": 1, "ét": 1, "1": 1, "to": 2, "2": 2, "tre": 3, "3": 3, "fire": 4, "4": 4,
    "fem": 5, "5": 5, "seks": 6, "6": 6, "syv": 7, "7": 7, "otte": 8, "8": 8,
    "ni": 9, "9": 9, "ti": 10, "10": 10, "elleve": 11, "11": 11, "tolv": 12, "12": 12,
}
_DA_SMALL_WORD_TO_INT: Dict[str, int] = {
    "nul": 0, "en": 1, "én": 1, "et": 1, "ét": 1, "to": 2, "tre": 3, "fire": 4,
    "fem": 5, "seks": 6, "syv": 7, "otte": 8, "ni": 9, "ti": 10, "elleve": 11,
    "tolv": 12, "tretten": 13, "fjorten": 14, "femten": 15, "seksten": 16,
    "sytten": 17, "atten": 18, "nitten": 19,
}
_DA_TENS_TO_INT: Dict[str, int] = {
    "tyve": 20, "tredive": 30, "fyrre": 40, "fyrretyve": 40,
    "halvtreds": 50, "halvtredsindstyve": 50,
    "tres": 60, "tresindstyve": 60,
    "halvfjerds": 70, "halvfjerdsindstyve": 70,
    "firs": 80, "firsindstyve": 80,
    "halvfems": 90, "halvfemsindstyve": 90,
}
_DA_UNIT_DIGITS: Dict[str, int] = {
    "en": 1, "én": 1, "et": 1, "ét": 1, "to": 2, "tre": 3, "fire": 4,
    "fem": 5, "seks": 6, "syv": 7, "otte": 8, "ni": 9,
}
_DA_HUNDRED_MAP: Dict[str, int] = {
    "et": 1, "ét": 1, "to": 2, "tre": 3, "fire": 4, "fem": 5,
    "seks": 6, "syv": 7, "otte": 8, "ni": 9,
}
_TEEN_MULTIPLIERS = frozenset({
    "elleve", "tolv", "tretten", "fjorten", "femten", "seksten", "sytten", "atten", "nitten",
})
_NON_CLOCK_UNIT_SUFFIXES = frozenset({
    "procent", "liter", "l", "ml", "dl", "cl",
    "kg", "g", "mg", "meter", "m", "cm", "mm", "km",
    "kr", "kroner", "dkk", "øre", "euro", "stk", "styk", "stykker",
    "gang", "gange", "år", "måned", "måneder", "uge", "uger", "dag", "dage",
    "time", "timer", "minut", "minutter", "sekund", "sekunder",
    "flaske", "flasker", "glas", "kop", "kopper", "pose", "poser",
    "pakke", "pakker", "kasse", "kasser", "værelses", "værelse",
    "side", "sider", "person", "personer", "point", "grader", "grad",
})

# Canonical measurement / currency / count units (v13.2)
# Ordered from longest / most specific to shortest so "克朗" never matches "克", "千克" never matches "克".
_UNIT_PATTERNS_DA: Tuple[Tuple[str, re.Pattern[str]], ...] = (
    ("KMH", re.compile(rf"^{HWS}*(?:km/t|km/h|kilometer{HWS}+i{HWS}+timen)(?![a-zæøåé0-9_])", re.IGNORECASE)),
    ("M2", re.compile(rf"^{HWS}*(?:kvadratmeter|m²|m2)(?![a-zæøåé0-9_])", re.IGNORECASE)),
    ("DKK", re.compile(rf"^{HWS}*(?:danske{HWS}+kroner?|kroner?|dkk|kr\.?)(?![a-zæøåé0-9_])", re.IGNORECASE)),
    ("PERCENT", re.compile(rf"^{HWS}*(?:%|procent)(?![a-zæøåé0-9_])", re.IGNORECASE)),
    ("KG", re.compile(rf"^{HWS}*(?:kilogram|kilo|kg\.?)(?![a-zæøåé0-9_])", re.IGNORECASE)),
    ("G", re.compile(rf"^{HWS}*(?:gram|g\.?)(?![a-zæøåé0-9_])", re.IGNORECASE)),
    ("ML", re.compile(rf"^{HWS}*(?:milliliter|ml\.?)(?![a-zæøåé0-9_])", re.IGNORECASE)),
    ("L", re.compile(rf"^{HWS}*(?:liter|l\.?)(?![a-zæøåé0-9_])", re.IGNORECASE)),
    ("KM", re.compile(rf"^{HWS}*(?:kilometer|km\.?)(?![a-zæøåé0-9_])", re.IGNORECASE)),
    ("CM", re.compile(rf"^{HWS}*(?:centimeter|cm\.?)(?![a-zæøåé0-9_])", re.IGNORECASE)),
    ("MM", re.compile(rf"^{HWS}*(?:millimeter|mm\.?)(?![a-zæøåé0-9_])", re.IGNORECASE)),
    ("M", re.compile(rf"^{HWS}*(?:meter|m\.?)(?![a-zæøåé0-9_])", re.IGNORECASE)),
    ("MIN", re.compile(rf"^{HWS}*(?:minutter|minut|min\.?)(?![a-zæøåé0-9_])", re.IGNORECASE)),
    ("HOUR", re.compile(rf"^{HWS}*(?:timer|time)(?![a-zæøåé0-9_])", re.IGNORECASE)),
    ("DAY", re.compile(rf"^{HWS}*(?:dage|dag)(?![a-zæøåé0-9_])", re.IGNORECASE)),
    ("WEEK", re.compile(rf"^{HWS}*(?:uger|uge)(?![a-zæøåé0-9_])", re.IGNORECASE)),
    ("MONTH", re.compile(rf"^{HWS}*(?:måneder|måned)(?![a-zæøåé0-9_])", re.IGNORECASE)),
    ("YEAR", re.compile(rf"^{HWS}*år(?![a-zæøåé0-9_])", re.IGNORECASE)),
    ("DEG_C", re.compile(rf"^{HWS}*(?:°\s*c|grader|grad)(?![a-zæøåé0-9_])", re.IGNORECASE)),
    ("PCS", re.compile(rf"^{HWS}*(?:stykker|styk|stk\.?|flasker|flaske|kopper|kop|poser|pose|pakker|pakke|kasser|kasse)(?![a-zæøåé0-9_])", re.IGNORECASE)),
)

_UNIT_PATTERNS_ZH: Tuple[Tuple[str, re.Pattern[str]], ...] = (
    ("KMH", re.compile(rf"^{HWS}*(?:公里/小时|千米/小时|公里每小时|千米每小时|km/h|km/t)", re.IGNORECASE)),
    ("M2", re.compile(rf"^{HWS}*(?:平方米|平米|平方公尺|m²|m2)", re.IGNORECASE)),
    ("DKK", re.compile(rf"^{HWS}*(?:丹麦克朗|克朗|DKK|kroner|(?<![a-z])kr\.?(?![a-z]))", re.IGNORECASE)),
    ("PERCENT", re.compile(rf"^{HWS}*(?:%|％|百分比|个百分点)")),
    ("KG", re.compile(rf"^{HWS}*(?:千克|公斤|kg(?![a-z]))", re.IGNORECASE)),
    ("G", re.compile(rf"^{HWS}*(?:克(?!朗)|(?<![a-z])g(?![a-z]))", re.IGNORECASE)),
    ("ML", re.compile(rf"^{HWS}*(?:毫升|ml(?![a-z]))", re.IGNORECASE)),
    ("L", re.compile(rf"^{HWS}*(?:公升|升|(?<![a-z])l(?![a-z]))", re.IGNORECASE)),
    ("KM", re.compile(rf"^{HWS}*(?:公里|千米|km(?![a-z]))", re.IGNORECASE)),
    ("CM", re.compile(rf"^{HWS}*(?:厘米|公分|cm(?![a-z]))", re.IGNORECASE)),
    ("MM", re.compile(rf"^{HWS}*(?:毫米|mm(?![a-z]))", re.IGNORECASE)),
    ("M", re.compile(rf"^{HWS}*(?:米|(?<![a-z])m(?![a-z]))", re.IGNORECASE)),
    ("MIN", re.compile(rf"^{HWS}*(?:分钟|分(?!钟))")),
    ("HOUR", re.compile(rf"^{HWS}*(?:个小时|小时|个钟头|钟头)")),
    ("DAY", re.compile(rf"^{HWS}*(?:天|日)")),
    ("WEEK", re.compile(rf"^{HWS}*(?:个星期|星期|周)")),
    ("MONTH", re.compile(rf"^{HWS}*(?:个月|月)")),
    ("YEAR", re.compile(rf"^{HWS}*(?:年|岁|周岁)")),
    ("DEG_C", re.compile(rf"^{HWS}*(?:摄氏度|°\s*C|度)")),
    ("PCS", re.compile(rf"^{HWS}*(?:个|件|瓶|杯|包|盒|箱|袋|套|支|份|把|张|本)")),
)

_UNIT_PATTERNS_EN: Tuple[Tuple[str, re.Pattern[str]], ...] = (
    ("KMH", re.compile(rf"^{HWS}*(?:km/h|km/t|kilometers?{HWS}+per{HWS}+hour|kph)\b", re.IGNORECASE)),
    ("M2", re.compile(rf"^{HWS}*(?:square{HWS}+meters?|sq\.?{HWS}*m|m²|m2)\b", re.IGNORECASE)),
    ("DKK", re.compile(rf"^{HWS}*(?:Danish{HWS}+kroner|kroner|DKK|kr\.?(?![a-z]))", re.IGNORECASE)),
    ("PERCENT", re.compile(rf"^{HWS}*(?:%|percent|per{HWS}+cent)\b", re.IGNORECASE)),
    ("KG", re.compile(rf"^{HWS}*(?:kilograms?|kilos?|kg\.?)\b", re.IGNORECASE)),
    ("G", re.compile(rf"^{HWS}*(?:grams?|g\.?)\b", re.IGNORECASE)),
    ("ML", re.compile(rf"^{HWS}*(?:milliliters?|millilitres?|ml\.?)\b", re.IGNORECASE)),
    ("L", re.compile(rf"^{HWS}*(?:liters?|litres?|l\.?)\b", re.IGNORECASE)),
    ("KM", re.compile(rf"^{HWS}*(?:kilometers?|kilometres?|km\.?)\b", re.IGNORECASE)),
    ("CM", re.compile(rf"^{HWS}*(?:centimeters?|centimetres?|cm\.?)\b", re.IGNORECASE)),
    ("MM", re.compile(rf"^{HWS}*(?:millimeters?|millimetres?|mm\.?)\b", re.IGNORECASE)),
    ("M", re.compile(rf"^{HWS}*(?:meters?|metres?|m\.?)\b", re.IGNORECASE)),
    ("MIN", re.compile(rf"^{HWS}*(?:minutes?|mins?\.?)\b", re.IGNORECASE)),
    ("HOUR", re.compile(rf"^{HWS}*(?:hours?|hrs?\.?)\b", re.IGNORECASE)),
    ("DAY", re.compile(rf"^{HWS}*(?:days?)\b", re.IGNORECASE)),
    ("WEEK", re.compile(rf"^{HWS}*(?:weeks?)\b", re.IGNORECASE)),
    ("MONTH", re.compile(rf"^{HWS}*(?:months?)\b", re.IGNORECASE)),
    ("YEAR", re.compile(rf"^{HWS}*(?:years?{HWS}+old|years?|yrs?\.?)\b", re.IGNORECASE)),
    ("DEG_C", re.compile(rf"^{HWS}*(?:°\s*C|degrees?{HWS}+Celsius|degrees?)\b", re.IGNORECASE)),
    ("PCS", re.compile(rf"^{HWS}*(?:pieces?|pcs\.?|bottles?|cups?|bags?|packs?|packages?|boxes?)\b", re.IGNORECASE)),
)

# Anchored single-number unit patterns (strictly require a canonical measurement/currency/count unit)
_DA_ANCHORED_WORD_NUM_RE = re.compile(
    rf"(?<![a-zæøåé0-9_])(en|én|et|ét|to|tre|fire|fem|seks|syv|otte|ni|ti|elleve|tolv|tretten|fjorten|femten|seksten|sytten|atten|nitten|tyve|tredive|fyrre|fyrretyve)"
    rf"(?={HWS}*(?:km/t|km/h|kilometer|kvadratmeter|m²|m2|danske{HWS}+kroner?|kroner?|dkk|kr\.?|%|procent|kilogram|kilo|kg|gram|milliliter|ml|liter|centimeter|cm|millimeter|mm|meter|°\s*c|grader|stykker|styk|stk|flasker|flaske|kopper|kop|poser|pose|pakker|pakke|kasser|kasse)(?![a-zæøåé0-9_]))",
    re.IGNORECASE,
)
_ZH_ANCHORED_SINGLE_NUM_RE = re.compile(
    r"(?<![一二两三四五六七八九十百千万点\d])([一二两三四五六七八九十](?:\s*点\s*[零一二三四五六七八九]+)?)"
    r"(?=\s*(?:公里/小时|千米/小时|公里每小时|千米每小时|平方米|平米|丹麦克朗|克朗|DKK|%|％|千克|公斤|克(?!朗)|毫升|公升|升|公里|千米|厘米|公分|毫米|米|摄氏度|°\s*C|个|件|瓶|杯|包|盒|箱|袋))",
    re.IGNORECASE,
)
_EN_ANCHORED_SINGLE_NUM_RE = re.compile(
    r"\b(one|two|three|four|five|six|seven|eight|nine)\b"
    r"(?=\s*(?:km/h|km/t|kph|square\s+meters?|sq\.?\s*m|m²|m2|Danish\s+kroner|kroner|DKK|kr\.?|%|percent|per\s+cent|kilograms?|kilos?|kg|grams?|milliliters?|millilitres?|ml|liters?|litres?|kilometers?|kilometres?|km|centimeters?|centimetres?|cm|millimeters?|millimetres?|mm|meters?|metres?|°\s*C|degrees?\s+Celsius|pieces?|pcs|bottles?|cups?|bags?|packs?|packages?|boxes?)\b)",
    re.IGNORECASE,
)


def _detect_unit(text: str, start: int, end: int, lang: str) -> str:
    after = text[end:]
    before = text[:start]
    if lang == "zh":
        if re.search(r"百分之\s*$", before):
            return "PERCENT"
        if re.search(rf"每小时{HWS}*$", before):
            if re.match(rf"^{HWS}*(?:公里|千米|km)", after, re.IGNORECASE):
                return "KMH"
        pats = _UNIT_PATTERNS_ZH
    elif lang == "en":
        pats = _UNIT_PATTERNS_EN
    else:
        pats = _UNIT_PATTERNS_DA
    for tag, pat in pats:
        if pat.match(after):
            return tag
    # Prefix currency symbols (rare in DA/ZH, common in EN/mixed)
    if lang in ("zh", "en") and re.search(r"(?:DKK|kr\.?)\s*$", before, re.IGNORECASE):
        return "DKK"
    return "NONE"

# Regexes using explicit HWS (`[ \t\u00A0]`) — never `\s` and never inline `(?u)`
_PRECEDING_WORD_RE = re.compile(rf"(?<![a-zæøåé0-9_])([a-zæøåé]+){HWS}+$", re.IGNORECASE)
_TRAILING_WORD_RE = re.compile(rf"^{HWS}+([a-zæøåé%]+)(?![a-zæøåé0-9_])", re.IGNORECASE)
_TRAILING_FRACTION_RE = re.compile(r"^/\d+")
_AMBIG_HALV_AFTER_RE = re.compile(rf"^{HWS}+og{HWS}+halv{HWS}+\d+(?![a-zæøåé0-9_])", re.IGNORECASE)
_AMBIG_HALV_BEFORE_RE = re.compile(rf"(?<![a-zæøåé0-9_])halv{HWS}+\d+{HWS}+og{HWS}+$", re.IGNORECASE)
_KL_PREFIX_BOUNDARY_RE = re.compile(r"(?<![a-zæøåé0-9_])(?:kl\.?|klokken)$", re.IGNORECASE)
_TEEN_HUNDRED_PREFIX_RE = re.compile(
    rf"(?<![a-zæøåé0-9_])(?:elleve|tolv|tretten|fjorten|femten|seksten|sytten|atten|nitten){HWS}+hundrede{HWS}+og{HWS}+$",
    re.IGNORECASE,
)

_MT_MIN_AROUND_HALV_RE = re.compile(
    rf"(?<![a-zæøåé0-9_])(?:(kl\.?|klokken){HWS}+)?(fem|ti|5|10){HWS}+(i|over){HWS}+halv(?:{HWS}+(et|ét|1[0-2]|[1-9])|{HWS}*(to|tre|fire|fem|seks|syv|otte|ni|ti|elleve|tolv))(?![a-zæøåé0-9_])",
    re.IGNORECASE,
)
_MT_HALV_CLOCK_RE = re.compile(
    rf"(?<![a-zæøåé0-9_])(?:(kl\.?|klokken){HWS}+)?halv(?:{HWS}+(et|ét|1[0-2]|[1-9])|{HWS}*(to|tre|fire|fem|seks|syv|otte|ni|ti|elleve|tolv))(?![a-zæøåé0-9_])",
    re.IGNORECASE,
)
_MT_KVART_CLOCK_RE = re.compile(
    rf"(?<![a-zæøåé0-9_])(?:(kl\.?|klokken|en|et|én|ét){HWS}+)?kvart{HWS}+(i|over){HWS}+(et|ét|to|tre|fire|fem|seks|syv|otte|ni|ti|elleve|tolv|1[0-2]|[1-9])(?![a-zæøåé0-9_])",
    re.IGNORECASE,
)
_MT_HUNDREDE_OG_RE = re.compile(
    rf"(?<![a-zæøåé0-9_])(?:(et|ét|to|tre|fire|fem|seks|syv|otte|ni){HWS}+)?hundrede{HWS}+og{HWS}+([a-zæøåé]+)(?![a-zæøåé0-9_])(?!{HWS}+(?:halv|halvt|halve|kvart)(?![a-zæøåé0-9_]))",
    re.IGNORECASE,
)
_MT_VIGESIMAL_RE = re.compile(
    r"(?<![a-zæøåé0-9_])((?:(?:en|én|et|ét|to|tre|fire|fem|seks|syv|otte|ni)og)?(?:halvtreds|tres|halvfjerds|firs|halvfems)(?:indstyve)?)(?![a-zæøåé0-9_])",
    re.IGNORECASE,
)


def _parse_single_danish_int(word: str) -> Optional[int]:
    w = str(word or "").strip().lower()
    if w in _DA_SMALL_WORD_TO_INT:
        return _DA_SMALL_WORD_TO_INT[w]
    if w in _DA_TENS_TO_INT:
        return _DA_TENS_TO_INT[w]
    m = re.match(r"^([a-zæøåé]+)og([a-zæøå]+)$", w)
    if m:
        ones = _DA_UNIT_DIGITS.get(m.group(1))
        tens = _DA_TENS_TO_INT.get(m.group(2))
        if ones is not None and tens is not None:
            return tens + ones
    return None


def _is_non_clock_halv_match(text: str, start: int, end: int) -> bool:
    before = text[:start]
    after = text[end:]
    if after.startswith("-"):
        return True
    if _TRAILING_FRACTION_RE.match(after):
        return True
    pm = _PRECEDING_WORD_RE.search(before)
    if pm and pm.group(1).lower() in ("en", "et", "én", "ét"):
        return True
    tm = _TRAILING_WORD_RE.match(after)
    if tm:
        nw = tm.group(1).lower()
        if nw == "%" or nw in _NON_CLOCK_UNIT_SUFFIXES:
            return True
    if _AMBIG_HALV_AFTER_RE.match(after) or _AMBIG_HALV_BEFORE_RE.search(before):
        return True
    return False


def _normalize_clock_traps_for_mt(danish_text: str) -> str:
    occupied: List[Tuple[int, int]] = []
    traps: List[Tuple[int, int, str]] = []

    def _overlaps(st: int, en: int) -> bool:
        return any(a < en and st < b for a, b in occupied)

    for m in _MT_MIN_AROUND_HALV_RE.finditer(danish_text):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        has_kl = bool(m.group(1))
        if not has_kl and _is_non_clock_halv_match(danish_text, st, en):
            continue
        mw = m.group(2).lower()
        mv = 5 if mw in ("fem", "5") else (10 if mw in ("ti", "10") else None)
        hr = _HOUR_WORDS.get((m.group(4) or m.group(5) or "").lower())
        if mv is not None and hr is not None:
            prev_h = 12 if hr == 1 else hr - 1
            minute = (30 - mv) if m.group(3).lower() == "i" else (30 + mv)
            occupied.append((st, en))
            traps.append((st, en, f"{prev_h:02d}:{minute:02d}"))

    for m in _MT_HALV_CLOCK_RE.finditer(danish_text):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        has_kl = bool(m.group(1))
        if not has_kl and _is_non_clock_halv_match(danish_text, st, en):
            continue
        hr = _HOUR_WORDS.get((m.group(2) or m.group(3) or "").lower())
        if hr is not None:
            prev_h = 12 if hr == 1 else hr - 1
            occupied.append((st, en))
            traps.append((st, en, f"{prev_h:02d}:30"))

    for m in _MT_KVART_CLOCK_RE.finditer(danish_text):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        hr = _HOUR_WORDS.get(m.group(3).lower())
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
        prefix_before = out[:st].rstrip(" \t\u00A0")
        already_kl = bool(_KL_PREFIX_BOUNDARY_RE.search(prefix_before))
        repl = disp if already_kl else f"kl. {disp}"
        out = out[:st] + repl + out[en:]
    return out


def normalize_danish_for_mt(source_text: str, target_lang: str = "中文") -> str:
    """1:1 mirror of updated Kotlin `DanishMtPreNormalizer.normalizeForMt`."""
    if not source_text or target_lang not in _MT_PRENORM_TARGETS:
        return source_text
    out = _normalize_clock_traps_for_mt(source_text)

    def _repl_hundrede(m: re.Match[str]) -> str:
        mult_w = (m.group(1) or "").lower()
        tail_w = m.group(2).lower()
        if not mult_w:
            pm = _PRECEDING_WORD_RE.search(out[: m.start()])
            if pm and pm.group(1).lower() in _TEEN_MULTIPLIERS:
                return m.group(0)
        mult_v = 1 if not mult_w else _DA_HUNDRED_MAP.get(mult_w)
        tail_v = _parse_single_danish_int(tail_w)
        if mult_v is None or tail_v is None or not (1 <= tail_v <= 99):
            return m.group(0)
        return str(mult_v * 100 + tail_v)

    out = _MT_HUNDREDE_OG_RE.sub(_repl_hundrede, out)

    def _repl_vig(m: re.Match[str]) -> str:
        word = m.group(1)
        prefix = out[: m.start()]
        if _TEEN_HUNDRED_PREFIX_RE.search(prefix):
            return m.group(0)
        if word.lower() == "firs":
            pm = _PRECEDING_WORD_RE.search(prefix)
            if pm and pm.group(1).lower() == "douglas":
                return m.group(0)
        val = _parse_single_danish_int(word)
        if val is not None and 50 <= val <= 99:
            return str(val)
        return m.group(0)

    out = _MT_VIGESIMAL_RE.sub(_repl_vig, out)
    return out


# ---------------------------------------------------------------------------
# Structured Decimal / Clock / Period / Currency / Week Extractors
# ---------------------------------------------------------------------------

def _norm_dec(val: Union[Decimal, int, str]) -> Decimal:
    d = val if isinstance(val, Decimal) else Decimal(str(val))
    return d.normalize() if d != 0 else Decimal("0")


def _parse_arabic_danish(raw: str) -> Optional[Decimal]:
    s = raw.strip()
    if not s or not any(ch.isdigit() for ch in s):
        return None
    if not all(ch.isdigit() or ch in ".," for ch in s):
        return None
    if "." in s and "," in s:
        if s.rfind(",") > s.rfind("."):
            norm = s.replace(".", "").replace(",", ".")
        else:
            norm = s.replace(",", "")
    elif "," in s:
        parts = s.split(",")
        if len(parts) == 2 and len(parts[1]) <= 2:
            norm = s.replace(",", ".")
        elif all(parts) and all(len(p) == 3 for p in parts[1:]):
            norm = s.replace(",", "")
        else:
            norm = s.replace(",", ".")
    elif "." in s:
        parts = s.split(".")
        if len(parts) >= 2 and 1 <= len(parts[0]) <= 3 and all(len(p) == 3 for p in parts[1:]):
            norm = s.replace(".", "")
        else:
            norm = s
    else:
        norm = s
    try:
        return _norm_dec(Decimal(norm))
    except InvalidOperation:
        return None


def _parse_arabic_general(raw: str) -> Optional[Decimal]:
    s = raw.strip()
    if not s or not any(ch.isdigit() for ch in s):
        return None
    if "." in s and "," in s:
        norm = s.replace(".", "").replace(",", ".") if s.rfind(",") > s.rfind(".") else s.replace(",", "")
    elif "," in s:
        parts = s.split(",")
        if len(parts) >= 2 and 1 <= len(parts[0]) <= 3 and all(len(p) == 3 for p in parts[1:]):
            norm = s.replace(",", "")
        else:
            norm = s.replace(",", ".")
    else:
        norm = s
    try:
        return _norm_dec(Decimal(norm))
    except InvalidOperation:
        return None


# Source period rules (Q5)
_SRC_PERIOD_PATTERNS: Tuple[Tuple[str, re.Pattern[str]], ...] = (
    ("morning", re.compile(rf"(?<![a-zæøåé])(?:i{HWS}+morgen{HWS}+tidlig|om{HWS}+morgenen|i{HWS}+morges|om{HWS}+formiddagen)(?![a-zæøåé])", re.IGNORECASE)),
    ("afternoon", re.compile(rf"(?<![a-zæøåé])(?:om{HWS}+eftermiddagen|i{HWS}+eftermiddag)(?![a-zæøåé])", re.IGNORECASE)),
    ("evening", re.compile(rf"(?<![a-zæøåé])(?:om{HWS}+aftenen|i{HWS}+aften)(?![a-zæøåé])", re.IGNORECASE)),
    ("night", re.compile(rf"(?<![a-zæøåé])(?:om{HWS}+natten|i{HWS}+nat)(?![a-zæøåé])", re.IGNORECASE)),
    ("noon", re.compile(rf"(?<![a-zæøåé])(?:om{HWS}+middagen|til{HWS}+middag)(?![a-zæøåé])", re.IGNORECASE)),
)

# Hyp period rules (carefully excludes meal nouns 午餐/午饭/晚饭/早饭/早餐/晚餐/breakfast/lunch/dinner)
_HYP_PERIOD_PATTERNS: Tuple[Tuple[str, re.Pattern[str]], ...] = (
    ("dawn", re.compile(r"凌晨|半夜|午夜|子夜|\bmidnight\b", re.IGNORECASE)),
    ("morning", re.compile(r"明早|今早|明天早上|明天早晨|今天早上|早上|早晨|清晨|上午|\b(?:in\s+the\s+morning|tomorrow\s+morning|this\s+morning)\b|\b\d{1,2}(?::\d{2})?\s*a\.?m\.?\b|\ba\.m\.\b", re.IGNORECASE)),
    ("noon", re.compile(r"中午|正午|\b(?:noon|midday)\b", re.IGNORECASE)),
    ("afternoon", re.compile(r"下午|\b(?:in\s+the\s+afternoon|this\s+afternoon|tomorrow\s+afternoon)\b", re.IGNORECASE)),
    ("evening", re.compile(r"傍晚|晚上|今晚|明晚|\b(?:in\s+the\s+evening|this\s+evening|tonight|tomorrow\s+evening)\b", re.IGNORECASE)),
    ("night", re.compile(r"夜里|夜间|深夜|\b(?:at\s+night|in\s+the\s+night)\b", re.IGNORECASE)),
    ("pm", re.compile(r"\b\d{1,2}(?::\d{2})?\s*p\.?m\.?\b|\bp\.m\.\b", re.IGNORECASE)),
)

_CURRENCY_SRC_RE = re.compile(r"(?<![a-zæøåé])(?:kr\.?(?!\w)|kroner|dkk)(?![a-zæøåé])", re.IGNORECASE)
_CURRENCY_OK_ZH_RE = re.compile(r"丹麦克朗|克朗|DKK|kroner|(?<![a-z])kr\.?(?![a-z])", re.IGNORECASE)
_CURRENCY_OK_EN_RE = re.compile(r"\b(?:DKK|Danish\s+kroner|kroner|kr\.?)\b", re.IGNORECASE)
_CURRENCY_FORBIDDEN_RE = re.compile(
    r"瑞典克朗|挪威克朗|美元|欧元|人民币|英镑|日元|\b(?:SEK|NOK|USD|EUR|CNY|RMB|GBP|JPY|Swedish|Norwegian|euros?|dollars?|pounds?)\b|[$€¥£]",
    re.IGNORECASE,
)

_SRC_UGE_RE = re.compile(rf"(?<![a-zæøåé0-9_])uge{HWS}+(\d{{1,2}}|halvanden|halvtredje|[a-zæøåé]+(?:og[a-zæøå]+)?)(?![a-zæøåé0-9_])", re.IGNORECASE)
_SRC_EXPLICIT_CLOCK_RE = re.compile(
    rf"(?<![a-zæøåé0-9_])(?:kl\.?|klokken){HWS}*(\d{{1,2}})[:.](\d{{2}})(?![\d])|(?<![\d:])([01]?\d|2[0-3]):([0-5]\d)(?![\d:])",
    re.IGNORECASE,
)
_SRC_MIXED_HALF_RE = re.compile(
    rf"(?<![a-zæøåé0-9_])(?:(et|ét|to|tre|fire|fem|seks|syv|otte|ni){HWS}+)?hundrede{HWS}+og{HWS}+(?:(?:en|én){HWS}+halv|(?:et|ét){HWS}+halvt)(?![a-zæøåé0-9_])",
    re.IGNORECASE,
)
_SRC_HUNDREDE_OG_RE = re.compile(
    rf"(?<![a-zæøåé0-9_])(?:(et|ét|to|tre|fire|fem|seks|syv|otte|ni){HWS}+)?hundrede{HWS}+og{HWS}+([a-zæøåé]+)(?![a-zæøåé0-9_])(?!{HWS}+(?:halv|halvt|halve|kvart)(?![a-zæøåé0-9_]))",
    re.IGNORECASE,
)
_SRC_NUM_RE = re.compile(r"(?<![a-zæøåé\d.,])\d+(?:\.\d{3})*(?:,\d+)?(?![a-zæøåé\d])|(?<![a-zæøåé\d.,])\d+(?:[.,]\d+)?(?![a-zæøåé\d])")

_MALFORMED_CLOCK_RE = re.compile(r"(?<!\d)\d{1,2}:\d{3,}(?!\d)|(?<!\d)\d{3,}:\d{2}(?!\d)|(?<!\d)\d{1,2}:[6-9]\d(?!\d)")
_AMBIG_SRC_RE = re.compile(
    rf"(?<![a-zæøåé0-9_])(?:halv{HWS}+\d+{HWS}+og{HWS}+halv{HWS}+\d+|uge{HWS}+halv(?:anden|tredje|fjerde))(?![a-zæøåé0-9_])",
    re.IGNORECASE,
)

# Chinese & English numeric/clock helpers
_ZH_DIGIT: Dict[str, int] = {
    "零": 0, "〇": 0, "一": 1, "二": 2, "两": 2, "三": 3, "四": 4,
    "五": 5, "六": 6, "七": 7, "八": 8, "九": 9,
}
_ZH_HOUR_MAP: Dict[str, int] = {
    "一": 1, "二": 2, "两": 2, "三": 3, "四": 4, "五": 5, "六": 6,
    "七": 7, "八": 8, "九": 9, "十": 10, "十一": 11, "十二": 12,
}
_EN_ONES: Dict[str, int] = {
    "zero": 0, "one": 1, "two": 2, "three": 3, "four": 4, "five": 5,
    "six": 6, "seven": 7, "eight": 8, "nine": 9, "ten": 10,
    "eleven": 11, "twelve": 12, "thirteen": 13, "fourteen": 14, "fifteen": 15,
    "sixteen": 16, "seventeen": 17, "eighteen": 18, "nineteen": 19,
}
_EN_TENS: Dict[str, int] = {
    "twenty": 20, "thirty": 30, "forty": 40, "fifty": 50,
    "sixty": 60, "seventy": 70, "eighty": 80, "ninety": 90,
}


def _parse_zh_int(s: str) -> Optional[int]:
    if not s:
        return None
    if s.isdigit():
        return int(s)
    if s in _ZH_DIGIT:
        return _ZH_DIGIT[s]
    if s == "十":
        return 10
    total = 0
    cur = 0
    saw_unit = False
    units = {"十": 10, "百": 100, "千": 1000, "万": 10000}
    for ch in s:
        if ch in _ZH_DIGIT:
            cur = _ZH_DIGIT[ch]
        elif ch in units:
            u = units[ch]
            if u == 10000:
                total = (total + cur) * 10000
                cur = 0
            else:
                total += (cur if cur != 0 or saw_unit else 1) * u
                if cur == 0 and not saw_unit and u == 10:
                    pass
                cur = 0
            saw_unit = True
        else:
            return None
    return total + cur


def _parse_zh_decimal_str(s: str) -> Optional[Decimal]:
    if "点" in s:
        parts = s.split("点")
        if len(parts) != 2:
            return None
        ip = _parse_zh_int(parts[0])
        if ip is None:
            return None
        frac_digits = []
        for ch in parts[1]:
            if ch in _ZH_DIGIT:
                frac_digits.append(str(_ZH_DIGIT[ch]))
            elif ch.isdigit():
                frac_digits.append(ch)
            else:
                return None
        if not frac_digits:
            return None
        return _norm_dec(f"{ip}.{''.join(frac_digits)}")
    val = _parse_zh_int(s)
    return _norm_dec(val) if val is not None else None


def _parse_en_hour(tok: str) -> Optional[int]:
    t = tok.strip().lower()
    if t.isdigit():
        v = int(t)
        return v if 0 <= v <= 23 else None
    v = _EN_ONES.get(t)
    return v if v is not None and 1 <= v <= 12 else None


def _parse_en_minute(tok: str) -> Optional[int]:
    t = re.sub(r"[- ]+", " ", tok.strip().lower())
    if t.isdigit():
        v = int(t)
        return v if 0 <= v <= 59 else None
    if t in _EN_ONES:
        return _EN_ONES[t]
    if t in _EN_TENS:
        return _EN_TENS[t]
    parts = t.split()
    if len(parts) == 2 and parts[0] in _EN_TENS and parts[1] in _EN_ONES and _EN_ONES[parts[1]] < 10:
        return _EN_TENS[parts[0]] + _EN_ONES[parts[1]]
    return None


def _parse_en_cardinal(phrase: str) -> Optional[Decimal]:
    t = re.sub(r"[- ]+", " ", phrase.strip().lower())
    t = re.sub(r"\band\b", " ", t)
    t = re.sub(r"\s+", " ", t).strip()
    if not t:
        return None
    half_add = Decimal("0")
    if t.endswith(" a half"):
        t = t[: -len(" a half")].strip()
        half_add = Decimal("0.5")
    if " point " in t:
        left, right = t.split(" point ", 1)
        lv = _parse_en_cardinal(left)
        if lv is None:
            return None
        rdigs = []
        for w in right.split():
            if w in _EN_ONES and _EN_ONES[w] < 10:
                rdigs.append(str(_EN_ONES[w]))
            elif w == "oh":
                rdigs.append("0")
            elif w.isdigit():
                rdigs.append(w)
            else:
                return None
        return _norm_dec(f"{int(lv)}.{''.join(rdigs)}")
    total = 0
    cur = 0
    saw = False
    for w in t.split():
        if w in _EN_ONES:
            cur += _EN_ONES[w]
            saw = True
        elif w in _EN_TENS:
            cur += _EN_TENS[w]
            saw = True
        elif w == "hundred":
            cur = (cur or 1) * 100
            saw = True
        elif w == "thousand":
            total += (cur or 1) * 1000
            cur = 0
            saw = True
        else:
            return None
    if not saw:
        return None
    return _norm_dec(Decimal(total + cur) + half_add)


def _extract_source_facts(src: str) -> Dict[str, Any]:
    s = str(src or "").strip()
    if _AMBIG_SRC_RE.search(s):
        return {"ambiguous": True, "reason": "ambiguous_source_expression"}

    periods = [name for name, pat in _SRC_PERIOD_PATTERNS if pat.search(s)]
    occupied: List[Tuple[int, int]] = []

    def _overlaps(st: int, en: int) -> bool:
        return any(a < en and st < b for a, b in occupied)

    def _mask(st: int, en: int) -> None:
        occupied.append((st, en))

    # 1. Clocks (ordered by start index)
    clocks_pos: List[Tuple[int, Tuple[int, int]]] = []
    for m in _MT_MIN_AROUND_HALV_RE.finditer(s):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        if not m.group(1) and _is_non_clock_halv_match(s, st, en):
            continue
        mw = m.group(2).lower()
        mv = 5 if mw in ("fem", "5") else (10 if mw in ("ti", "10") else None)
        hr = _HOUR_WORDS.get((m.group(4) or m.group(5) or "").lower())
        if mv is not None and hr is not None:
            prev_h = 12 if hr == 1 else hr - 1
            minute = (30 - mv) if m.group(3).lower() == "i" else (30 + mv)
            _mask(st, en)
            clocks_pos.append((st, (prev_h, minute)))

    for m in _MT_HALV_CLOCK_RE.finditer(s):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        if not m.group(1) and _is_non_clock_halv_match(s, st, en):
            continue
        hr = _HOUR_WORDS.get((m.group(2) or m.group(3) or "").lower())
        if hr is not None:
            prev_h = 12 if hr == 1 else hr - 1
            _mask(st, en)
            clocks_pos.append((st, (prev_h, 30)))

    for m in _MT_KVART_CLOCK_RE.finditer(s):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        hr = _HOUR_WORDS.get(m.group(3).lower())
        if hr is not None:
            if m.group(2).lower() == "i":
                hm = (12 if hr == 1 else hr - 1, 45)
            else:
                hm = (hr, 15)
            _mask(st, en)
            clocks_pos.append((st, hm))

    for m in _SRC_EXPLICIT_CLOCK_RE.finditer(s):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        h = int(m.group(1) or m.group(3))
        mn = int(m.group(2) or m.group(4))
        if 0 <= h <= 23 and 0 <= mn <= 59:
            _mask(st, en)
            clocks_pos.append((st, (h, mn)))

    clocks_pos.sort(key=lambda x: x[0])
    clocks = [hm for _, hm in clocks_pos]

    # 2. Weeks
    weeks: List[int] = []
    for m in _SRC_UGE_RE.finditer(s):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        raw_w = m.group(1).lower()
        if raw_w.isdigit():
            wv = int(raw_w)
        else:
            wv = _parse_single_danish_int(raw_w)
        if wv is None or not (1 <= wv <= 53):
            return {"ambiguous": True, "reason": f"invalid_week:{raw_w}"}
        _mask(st, en)
        weeks.append(wv)

    # 3. Numbers (mixed half -> hundreds -> vigesimals -> 21..49 -> anchored words -> Arabic)
    nums_pos: List[Tuple[int, Decimal, str]] = []
    for m in _SRC_MIXED_HALF_RE.finditer(s):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        mult_w = (m.group(1) or "et").lower()
        mult_v = _DA_HUNDRED_MAP.get(mult_w, 1)
        _mask(st, en)
        nums_pos.append((st, _norm_dec(Decimal(mult_v * 100) + Decimal("0.5")), _detect_unit(s, st, en, "da")))

    for m in _SRC_HUNDREDE_OG_RE.finditer(s):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        mult_w = (m.group(1) or "").lower()
        if not mult_w:
            pm = _PRECEDING_WORD_RE.search(s[:st])
            if pm and pm.group(1).lower() in _TEEN_MULTIPLIERS:
                continue
        mult_v = 1 if not mult_w else _DA_HUNDRED_MAP.get(mult_w)
        tail_v = _parse_single_danish_int(m.group(2).lower())
        if mult_v is not None and tail_v is not None and 1 <= tail_v <= 99:
            _mask(st, en)
            nums_pos.append((st, _norm_dec(mult_v * 100 + tail_v), _detect_unit(s, st, en, "da")))

    for m in _MT_VIGESIMAL_RE.finditer(s):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        word = m.group(1)
        if _TEEN_HUNDRED_PREFIX_RE.search(s[:st]):
            continue
        if word.lower() == "firs":
            pm = _PRECEDING_WORD_RE.search(s[:st])
            if pm and pm.group(1).lower() == "douglas":
                continue
        val = _parse_single_danish_int(word)
        if val is not None and 50 <= val <= 99:
            _mask(st, en)
            nums_pos.append((st, _norm_dec(val), _detect_unit(s, st, en, "da")))

    # Mask remaining inverted compounds 21..49 (e.g. toogfyrre, femogtyve)
    _inv_21_49 = re.compile(
        r"(?<![a-zæøåé0-9_])((?:en|én|et|ét|to|tre|fire|fem|seks|syv|otte|ni)og(?:tyve|tredive|fyrre(?:tyve)?))(?![a-zæøåé0-9_])",
        re.IGNORECASE,
    )
    for m in _inv_21_49.finditer(s):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        val = _parse_single_danish_int(m.group(1))
        if val is not None:
            _mask(st, en)
            nums_pos.append((st, _norm_dec(val), _detect_unit(s, st, en, "da")))

    # Anchored single/small Danish word numbers followed by a canonical unit (e.g. "to kg", "fem liter")
    for m in _DA_ANCHORED_WORD_NUM_RE.finditer(s):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        val = _parse_single_danish_int(m.group(1))
        if val is not None:
            unit = _detect_unit(s, st, en, "da")
            if unit != "NONE":
                _mask(st, en)
                nums_pos.append((st, _norm_dec(val), unit))

    for m in _SRC_NUM_RE.finditer(s):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        d = _parse_arabic_danish(m.group(0))
        if d is not None:
            _mask(st, en)
            nums_pos.append((st, d, _detect_unit(s, st, en, "da")))

    nums_pos.sort(key=lambda x: x[0])
    numbers = [d for _, d, _ in nums_pos]
    number_units = [u for _, _, u in nums_pos]
    has_currency = bool(_CURRENCY_SRC_RE.search(s))

    return {
        "ambiguous": False,
        "clocks": clocks,
        "weeks": weeks,
        "numbers": numbers,
        "number_units": number_units,
        "has_currency": has_currency,
        "periods": periods,
    }


_EN_HR_ALT = r"(?:twelve|eleven|ten|nine|eight|seven|six|five|four|three|two|one|1[0-2]|[1-9])"
_EN_MIN_ALT = r"(?:forty[- ]five|thirty|fifteen|twenty[- ]five|forty|twenty|fifty|ten|five|[0-5]\d)"

_HYP_CLOCK_PATTERNS: Tuple[Tuple[str, re.Pattern[str]], ...] = (
    ("colon", re.compile(r"(?<!\d)(\d{1,2}):(\d{2})(?!\d)")),
    ("zh_cha_ke", re.compile(r"差(?:一刻|15分|十五分)([一二两三四五六七八九十]{1,2}|\d{1,2})点")),
    ("zh_cha_fen", re.compile(r"差(\d{1,2}|[一二两三四五六七八九十]{1,2})分(?:钟)?(\d{1,2}|[一二两三四五六七八九十]{1,2})点半")),
    ("zh_ban", re.compile(r"(?<![一二两三四五六七八九十\d])(\d{1,2}|十[一二]|[一二两三四五六七八九十])点半")),
    ("zh_ke", re.compile(r"(?<![一二两三四五六七八九十\d])(\d{1,2}|十[一二]|[一二两三四五六七八九十])点(一刻|三刻)")),
    ("zh_min", re.compile(r"(?<![一二两三四五六七八九十\d])(\d{1,2}|十[一二]|[一二两三四五六七八九十])点(\d{1,2}|[一二三四五]?十[一二三四五六七八九]?)(?:分)?(?!\d)")),
    ("en_half_past", re.compile(rf"\bhalf\s+past\s+({_EN_HR_ALT})\b", re.IGNORECASE)),
    ("en_quarter_to", re.compile(rf"\bquarter\s+to\s+({_EN_HR_ALT})\b", re.IGNORECASE)),
    ("en_quarter_past", re.compile(rf"\bquarter\s+past\s+({_EN_HR_ALT})\b", re.IGNORECASE)),
    ("en_hr_min", re.compile(rf"\b({_EN_HR_ALT})[- ]+(forty[- ]five|thirty|fifteen|twenty[- ]five|forty|twenty|fifty)\b", re.IGNORECASE)),
)

_HYP_WEEK_ZH_RE = re.compile(r"第\s*(?<!\d)(\d{1,2}|[一二三四五]?十[一二三四五六七八九]?|[一二三四五六七八九])(?!\d)\s*周")
_HYP_WEEK_EN_RE = re.compile(r"\bweek\s*(?<!\d)(\d{1,2})(?!\d)\b", re.IGNORECASE)

_HYP_ARABIC_RE = re.compile(r"(?<![\d.])\d+(?:,\d{3})+(?:\.\d+)?(?![\d.])|(?<![\d.])\d+(?:\.\d{3})+(?:,\d+)?(?![\d.])|(?<![\d.])\d+(?:[.,]\d+)?(?![\d.])")
_HYP_ZH_NUM_RE = re.compile(
    r"(?<![一二两三四五六七八九十百千万点\d])("
    r"[一二两三四五六七八九]千(?:零?[一二两三四五六七八九]百(?:(?:零?[一二两三四五六七八九])|(?:[一二两三四五六七八九]?十[一二三四五六七八九]?))?|零[一二两三四五六七八九])?"
    r"|[一二两三四五六七八九]百(?:[一二两三四五六七八九]十[一二三四五六七八九]?|十[一二三四五六七八九]?|零[一二三四五六七八九])?"
    r"|[二三四五六七八九]十[一二三四五六七八九]?"
    r"|十[一二三四五六七八九]"
    r")(?:\s*点\s*[零一二三四五六七八九]+)?"
    r"(?![一二两三四五六七八九十百千万\d])"
)
_HYP_EN_NUM_RE = re.compile(
    r"\b("
    r"(?:(?:one|two|three|four|five|six|seven|eight|nine)\s+hundred(?:\s+(?:and\s+)?(?:a\s+half|(?:twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety)(?:[- ](?:one|two|three|four|five|six|seven|eight|nine))?|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|one|two|three|four|five|six|seven|eight|nine))?)"
    r"|(?:twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety)(?:[- ](?:one|two|three|four|five|six|seven|eight|nine))?"
    r"|(?:ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen)"
    r")(?:\s+point\s+(?:zero|oh|one|two|three|four|five|six|seven|eight|nine)(?:\s+(?:zero|oh|one|two|three|four|five|six|seven|eight|nine))*)?\b",
    re.IGNORECASE,
)


def _extract_hyp_facts(hyp: str, tl: str) -> Dict[str, Any]:
    h = str(hyp or "").strip()
    if _MALFORMED_CLOCK_RE.search(h):
        return {"malformed": True, "reason": "malformed_clock_token"}

    periods = [name for name, pat in _HYP_PERIOD_PATTERNS if pat.search(h)]
    occupied: List[Tuple[int, int]] = []

    def _overlaps(st: int, en: int) -> bool:
        return any(a < en and st < b for a, b in occupied)

    def _mask(st: int, en: int) -> None:
        occupied.append((st, en))

    def _parse_zh_or_int_hr(tok: str) -> Optional[int]:
        if tok.isdigit():
            v = int(tok)
            return v if 0 <= v <= 23 else None
        return _ZH_HOUR_MAP.get(tok)

    clocks_pos: List[Tuple[int, Tuple[int, int]]] = []
    for kind, pat in _HYP_CLOCK_PATTERNS:
        for m in pat.finditer(h):
            st, en = m.start(), m.end()
            if _overlaps(st, en):
                continue
            if kind == "colon":
                hr, mn = int(m.group(1)), int(m.group(2))
                if not (0 <= hr <= 23 and 0 <= mn <= 59):
                    return {"malformed": True, "reason": f"invalid_clock:{m.group(0)}"}
                _mask(st, en)
                clocks_pos.append((st, (hr, mn)))
            elif kind == "zh_cha_ke":
                hr = _parse_zh_or_int_hr(m.group(1))
                if hr is not None and 1 <= hr <= 12:
                    _mask(st, en)
                    clocks_pos.append((st, (12 if hr == 1 else hr - 1, 45)))
            elif kind == "zh_cha_fen":
                mv = _parse_zh_int(m.group(1))
                hr = _parse_zh_or_int_hr(m.group(2))
                if mv is not None and hr is not None and 1 <= mv <= 29:
                    _mask(st, en)
                    clocks_pos.append((st, (hr, 30 - mv)))
            elif kind == "zh_ban":
                hr = _parse_zh_or_int_hr(m.group(1))
                if hr is not None:
                    _mask(st, en)
                    clocks_pos.append((st, (hr, 30)))
            elif kind == "zh_ke":
                hr = _parse_zh_or_int_hr(m.group(1))
                if hr is not None:
                    _mask(st, en)
                    clocks_pos.append((st, (hr, 15 if m.group(2) == "一刻" else 45)))
            elif kind == "zh_min":
                hr = _parse_zh_or_int_hr(m.group(1))
                mn = _parse_zh_int(m.group(2))
                if hr is not None and mn is not None and 0 <= mn <= 59:
                    _mask(st, en)
                    clocks_pos.append((st, (hr, mn)))
            elif kind == "en_half_past":
                hr = _parse_en_hour(m.group(1))
                if hr is not None:
                    _mask(st, en)
                    clocks_pos.append((st, (hr, 30)))
            elif kind == "en_quarter_to":
                hr = _parse_en_hour(m.group(1))
                if hr is not None and 1 <= hr <= 12:
                    _mask(st, en)
                    clocks_pos.append((st, (12 if hr == 1 else hr - 1, 45)))
            elif kind == "en_quarter_past":
                hr = _parse_en_hour(m.group(1))
                if hr is not None:
                    _mask(st, en)
                    clocks_pos.append((st, (hr, 15)))
            elif kind == "en_hr_min":
                hr = _parse_en_hour(m.group(1))
                mn = _parse_en_minute(m.group(2))
                if hr is not None and mn is not None:
                    _mask(st, en)
                    clocks_pos.append((st, (hr, mn)))

    clocks_pos.sort(key=lambda x: x[0])
    clocks = [hm for _, hm in clocks_pos]

    weeks: List[int] = []
    week_pat = _HYP_WEEK_ZH_RE if tl in ("中文", "Chinese") else _HYP_WEEK_EN_RE
    for m in week_pat.finditer(h):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        wv = int(m.group(1)) if m.group(1).isdigit() else _parse_zh_int(m.group(1))
        if wv is not None:
            _mask(st, en)
            weeks.append(wv)

    hyp_lang = "zh" if tl in ("中文", "Chinese") else "en"
    nums_pos: List[Tuple[int, Decimal, str]] = []
    for m in _HYP_ARABIC_RE.finditer(h):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        d = _parse_arabic_general(m.group(0))
        if d is not None:
            _mask(st, en)
            nums_pos.append((st, d, _detect_unit(h, st, en, hyp_lang)))

    if hyp_lang == "zh":
        for m in _HYP_ZH_NUM_RE.finditer(h):
            st, en = m.start(), m.end()
            if _overlaps(st, en):
                continue
            raw_zh = re.sub(r"\s+", "", m.group(0))
            d = _parse_zh_decimal_str(raw_zh)
            if d is not None:
                _mask(st, en)
                nums_pos.append((st, d, _detect_unit(h, st, en, "zh")))
        for m in _ZH_ANCHORED_SINGLE_NUM_RE.finditer(h):
            st, en = m.start(), m.end()
            if _overlaps(st, en):
                continue
            raw_zh = re.sub(r"\s+", "", m.group(1))
            d = _parse_zh_decimal_str(raw_zh)
            if d is not None:
                unit = _detect_unit(h, st, en, "zh")
                if unit != "NONE":
                    _mask(st, en)
                    nums_pos.append((st, d, unit))
    else:
        for m in _HYP_EN_NUM_RE.finditer(h):
            st, en = m.start(), m.end()
            if _overlaps(st, en):
                continue
            d = _parse_en_cardinal(m.group(0))
            if d is not None:
                _mask(st, en)
                nums_pos.append((st, d, _detect_unit(h, st, en, "en")))
        for m in _EN_ANCHORED_SINGLE_NUM_RE.finditer(h):
            st, en = m.start(), m.end()
            if _overlaps(st, en):
                continue
            d = _parse_en_cardinal(m.group(1))
            if d is not None:
                unit = _detect_unit(h, st, en, "en")
                if unit != "NONE":
                    _mask(st, en)
                    nums_pos.append((st, d, unit))

    nums_pos.sort(key=lambda x: x[0])
    numbers = [d for _, d, _ in nums_pos]
    number_units = [u for _, _, u in nums_pos]

    return {
        "malformed": False,
        "clocks": clocks,
        "weeks": weeks,
        "numbers": numbers,
        "number_units": number_units,
        "periods": periods,
    }


def _evaluate_core(
    src: str,
    hyp: str,
    tl: str,
    *,
    mode: str = "full",
    expected_override: Optional[Mapping[str, Any]] = None,
) -> Dict[str, Any]:
    s = str(src or "").strip()
    h = str(hyp or "").strip()
    if not s or not h:
        return {"status": "FAIL", "ok": False, "reasons": ["empty_input"]}

    reasons: List[str] = []

    if expected_override is not None:
        exp_clocks = [tuple(x) for x in expected_override.get("clocks", [])]
        exp_weeks = [int(x) for x in expected_override.get("weeks", [])]
        exp_numbers = [_norm_dec(x) for x in expected_override.get("numbers", [])]
        exp_units_raw = expected_override.get("number_units")
        exp_units = [str(x) for x in exp_units_raw] if isinstance(exp_units_raw, list) else []
        exp_currency = bool(expected_override.get("has_currency", False))
        exp_period = str(expected_override.get("period", "unknown"))
        exp_periods = [] if exp_period == "unknown" else [exp_period]
        src_ambig = bool(expected_override.get("ambiguous", False))
        ambig_reason = str(expected_override.get("ambiguous_reason", ""))
    else:
        sf = _extract_source_facts(s)
        src_ambig = bool(sf["ambiguous"])
        ambig_reason = str(sf.get("reason", ""))
        exp_clocks = list(sf.get("clocks", []))
        exp_weeks = list(sf.get("weeks", []))
        exp_numbers = list(sf.get("numbers", []))
        exp_units = list(sf.get("number_units", []))
        exp_currency = bool(sf.get("has_currency", False))
        exp_periods = list(sf.get("periods", []))

    if src_ambig:
        return {"status": "MANUAL_REVIEW", "ok": False, "reasons": [ambig_reason or "ambiguous_source"]}

    hf = _extract_hyp_facts(h, tl)
    if hf["malformed"]:
        return {"status": "FAIL", "ok": False, "reasons": [hf["reason"]]}

    # Currency forbidden check (always active)
    if _CURRENCY_FORBIDDEN_RE.search(h):
        reasons.append("forbidden_currency")

    # Clock check (exact ordered sequence -> rejects dual-event swaps & missing/extra clocks)
    if exp_clocks or hf["clocks"]:
        if hf["clocks"] != exp_clocks:
            reasons.append(f"clock_mismatch:expected={exp_clocks},got={hf['clocks']}")

    # Week check (exact ordered sequence + forbidden month/day patterns)
    if exp_weeks or hf["weeks"]:
        if hf["weeks"] != exp_weeks:
            reasons.append(f"week_mismatch:expected={exp_weeks},got={hf['weeks']}")
        if mode == "full":
            for wk in exp_weeks:
                if tl in ("中文", "Chinese"):
                    if re.search(rf"(?<!\d){wk}\s*(?:月|日|号)|星期\s*{wk}(?!\d)", h):
                        reasons.append(f"week_wrong_unit:{wk}")
                else:
                    if re.search(rf"\b(?:month|day)\s*{wk}(?!\d)\b", h, re.IGNORECASE):
                        reasons.append(f"week_wrong_unit:{wk}")

    # Numbers check (strict ordered sequence & Decimal equality -> rejects amount/quantity swaps)
    if exp_numbers or hf["numbers"]:
        if hf["numbers"] != exp_numbers:
            reasons.append(f"number_mismatch:expected={[str(x) for x in exp_numbers]},got={[str(x) for x in hf['numbers']]}")
        elif mode == "full" and exp_units and len(exp_units) == len(hf["number_units"]):
            for idx, (eu, hu) in enumerate(zip(exp_units, hf["number_units"])):
                if eu != "NONE" and hu != eu:
                    reasons.append(f"unit_mismatch:idx={idx},expected={eu},got={hu}")

    # Currency presence check (full mode only)
    if mode == "full" and exp_currency:
        pat = _CURRENCY_OK_ZH_RE if tl in ("中文", "Chinese") else _CURRENCY_OK_EN_RE
        if not pat.search(h):
            reasons.append("missing_dkk_currency_unit")

    # Q5 Time-of-day period check (full mode only)
    if mode == "full" and exp_clocks:
        hyp_periods = set(hf["periods"])
        exp_p_set = set(exp_periods)
        if not exp_p_set:
            if hyp_periods:
                reasons.append(f"unrequested_time_period:{sorted(hyp_periods)}")
        else:
            if not (exp_p_set & hyp_periods):
                reasons.append(f"missing_time_period:expected={sorted(exp_p_set)},got={sorted(hyp_periods)}")
            extra_p = hyp_periods - exp_p_set
            if extra_p:
                reasons.append(f"conflicting_time_period:{sorted(extra_p)}")

    ok = len(reasons) == 0
    return {
        "status": "PASS" if ok else "FAIL",
        "ok": ok,
        "reasons": reasons,
        "expected": {
            "clocks": exp_clocks,
            "weeks": exp_weeks,
            "numbers": [str(x) for x in exp_numbers],
            "number_units": exp_units,
            "has_currency": exp_currency,
            "periods": exp_periods,
        },
        "actual": {
            "clocks": hf["clocks"],
            "weeks": hf["weeks"],
            "numbers": [str(x) for x in hf["numbers"]],
            "number_units": hf["number_units"],
            "periods": hf["periods"],
        },
    }


def verify_num_clock_translation(
    src: str,
    hyp: str,
    tl: str,
    *,
    category: str = "",
    expected_regex: str = "",
    forbidden_regex: str = "",
    return_detail: bool = False,
) -> Union[bool, Dict[str, Any]]:
    """
    Training-filter entry point (v1.3.1).
    Wraps `p18_common.evaluate_p19_rule_detail(..., check_numbers=False)` for script/copy/multiline,
    then enforces structured v1.3.1 numeric/clock/period/currency/event-order checks.
    """
    import p18_common as p18c

    s = str(src or "").strip()
    h = str(hyp or "").strip()
    if not s or not h:
        det: Dict[str, Any] = {"status": "FAIL", "ok": False, "reasons": ["empty_input"], "evaluator_version": VERSION}
        return det if return_detail else False

    p18_det = p18c.evaluate_p19_rule_detail(
        lambda _s, _h, _tl: bool(str(_h or "").strip()),
        s,
        h,
        tl,
        check_multiline=True,
        check_numbers=False,
    )
    core = _evaluate_core(s, h, tl, mode="full")
    reasons = list(p18_det.get("reasons", [])) + list(core.get("reasons", []))
    if not p18_det.get("ok"):
        status = "FAIL"
        ok = False
    else:
        status = core["status"]
        ok = core["ok"]

    detail: Dict[str, Any] = {
        "status": status,
        "ok": ok,
        "reasons": reasons,
        "category": category,
        "evaluator_version": VERSION,
        "expected": core.get("expected"),
        "actual": core.get("actual"),
    }
    return detail if return_detail else bool(ok)


def score_num_clock_probe(
    items: Sequence[Mapping[str, Any]],
    preds: Sequence[str],
    *,
    mode: str = "full",
) -> Dict[str, Any]:
    """
    Dedicated probe scorer entry point (v1.3.1).
    - `mode="full"`: enforces structured clocks, numbers, units/currency, Q5 periods, and dual-event order.
    - `mode="numeric_probe"`: checks value/boundary/multiplicity/order/no-extra without requiring prose units/periods.
    - `MANUAL_REVIEW` is kept in denominator (`total`) and never counted in `hits`.
    """
    if mode not in ("full", "numeric_probe"):
        raise ValueError(f"Unsupported mode: {mode!r}")
    if len(items) != len(preds):
        raise ValueError(f"items ({len(items)}) and preds ({len(preds)}) length mismatch")
    if not items:
        raise ValueError("items must be non-empty")

    hits = 0
    manual_review_items: List[Dict[str, Any]] = []
    by_cat: Dict[str, Dict[str, Any]] = {}
    per_item: List[Dict[str, Any]] = []

    for it, pred in zip(items, preds):
        p = str(pred or "").strip()
        cat = str(it.get("category") or "unknown")
        tl = str(it.get("target_lang") or "中文")
        exp_meta = it.get("expected") if isinstance(it.get("expected"), Mapping) else None
        ev = _evaluate_core(str(it.get("src") or ""), p, tl, mode=mode, expected_override=exp_meta)
        status = ev["status"]
        ok = (status == "PASS")
        if ok:
            hits += 1
        rec = {
            "id": it.get("id"),
            "category": cat,
            "target_lang": tl,
            "status": status,
            "ok": ok,
            "reasons": ev["reasons"],
            "src": it.get("src"),
            "pred": p,
        }
        if status == "MANUAL_REVIEW":
            manual_review_items.append(rec)
        per_item.append(rec)
        st = by_cat.setdefault(cat, {"hits": 0, "total": 0, "manual_review": 0})
        st["total"] += 1
        if ok:
            st["hits"] += 1
        elif status == "MANUAL_REVIEW":
            st["manual_review"] += 1

    for st in by_cat.values():
        st["accuracy"] = round(st["hits"] / float(max(1, st["total"])), 4)

    return {
        "evaluator_version": VERSION,
        "mode": mode,
        "total": len(items),
        "hits": hits,
        "accuracy": round(hits / float(len(items)), 4),
        "manual_review_count": len(manual_review_items),
        "manual_review_items": manual_review_items,
        "by_category": by_cat,
        "per_item": per_item,
    }
