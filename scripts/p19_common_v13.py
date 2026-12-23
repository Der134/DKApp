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
from typing import Any, Dict, List, Mapping, Optional, Sequence, Set, Tuple, Union

if __package__:
    from .p19_semantic_relations import check_relations
    from .p19_semantic_roles import check_roles
else:
    from p19_semantic_relations import check_relations
    from p19_semantic_roles import check_roles

VERSION = "p19_common_v13.4"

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
    ("KMH", re.compile(rf"^{HWS}*(?:km/h|km/t|(?:km|kilometers?|kilometres?){HWS}+(?:per|an){HWS}+hour|kph)\b", re.IGNORECASE)),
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
    rf"(?={HWS}*(?:km/t|km/h|kilometer|kvadratmeter|m²|m2|danske{HWS}+kroner?|kroner?|dkk|kr\.?|%|procent|kilogram|kilo|kg|gram|milliliter|ml|liter|centimeter|cm|millimeter|mm|meter|°\s*c|grader|stykker|styk|stk|flasker|flaske|kopper|kop|poser|pose|pakker|pakke|kasser|kasse|timer|time|minutter|minut|min\.?|dage|dag|uger|uge|måneder|måned|år)(?![a-zæøåé0-9_]))",
    re.IGNORECASE,
)
_DA_STANDALONE_CARDINAL_RE = re.compile(
    r"(?<![a-zæøåé0-9_])(én|ét|to|tre|fire|fem|seks|syv|otte|ni|ti|elleve|tolv|tretten|fjorten|femten|seksten|sytten|atten|nitten|tyve|tredive|fyrre|fyrretyve)(?![a-zæøåé0-9_])",
    re.IGNORECASE,
)
_ZH_ANCHORED_SINGLE_NUM_RE = re.compile(
    r"(?<![一二两三四五六七八九十百千万第点\d])([一二两三四五六七八九十](?:\s*点\s*[零一二三四五六七八九]+)?)"
    r"(?=\s*(?:公里/小时|千米/小时|公里每小时|千米每小时|平方米|平米|丹麦克朗|克朗|DKK|%|％|千克|公斤|克(?!朗)|毫升|公升|升|公里|千米|厘米|公分|毫米|米|摄氏度|°\s*C|个小时|小时|个钟头|钟头|分钟|个星期|星期|周|天|个月|年|个|件|瓶|杯|包|盒|箱|袋))",
    re.IGNORECASE,
)
_ZH_ANCHORED_CLASSIFIER_RE = re.compile(
    r"(?<![一二两三四五六七八九十百千万第点\d])"
    r"(?:([一二两三四五六七八九十])(?=\s*(?:号|站台|室(?!内|外|友)))"
    r"|([二两三四五六七八九十])(?=\s*(?:路|张|本|辆|页|位|名|次|套|支|份|把|间|封|台|票|条|只|双|座|种|人(?!口|家|们|类|士|民|生|员|手)))"
    r"|(一)(?=\s*路(?:公交|公车|巴士|电车|地铁)))"
)
_EN_ANCHORED_SINGLE_NUM_RE = re.compile(
    r"\b(one|two|three|four|five|six|seven|eight|nine)\b"
    r"(?=\s*(?:km/h|km/t|kph|square\s+meters?|sq\.?\s*m|m²|m2|Danish\s+kroner|kroner|DKK|kr\.?|%|percent|per\s+cent|kilograms?|kilos?|kg|grams?|milliliters?|millilitres?|ml|liters?|litres?|kilometers?|kilometres?|km|centimeters?|centimetres?|cm|millimeters?|millimetres?|mm|meters?|metres?|°\s*C|degrees?\s+Celsius|hours?|hrs?\.?|minutes?|mins?\.?|days?|weeks?|months?|years?|pieces?|pcs|bottles?|cups?|bags?|packs?|packages?|boxes?)\b)",
    re.IGNORECASE,
)

# Canonical base-unit dimensional conversion (exact only; never cross dimensions or bare numbers)
_CANON_UNIT_MAP: Dict[str, Tuple[str, Decimal]] = {
    "MIN": ("TIME_MIN", Decimal("1")),
    "HOUR": ("TIME_MIN", Decimal("60")),
    "G": ("MASS_G", Decimal("1")),
    "KG": ("MASS_G", Decimal("1000")),
    "ML": ("VOL_ML", Decimal("1")),
    "L": ("VOL_ML", Decimal("1000")),
    "MM": ("LEN_MM", Decimal("1")),
    "CM": ("LEN_MM", Decimal("10")),
    "M": ("LEN_MM", Decimal("1000")),
    "KM": ("LEN_MM", Decimal("1000000")),
}

_DA_UNIT_TOKEN_MAP: Dict[str, str] = {
    "min": "MIN", "minut": "MIN", "minutter": "MIN",
    "time": "HOUR", "timer": "HOUR",
    "dag": "DAY", "dage": "DAY",
    "uge": "WEEK", "uger": "WEEK",
    "måned": "MONTH", "måneder": "MONTH",
    "år": "YEAR",
    "kg": "KG", "kilo": "KG", "kilogram": "KG",
    "g": "G", "gram": "G",
    "l": "L", "liter": "L",
    "m": "M", "meter": "M",
    "km": "KM", "kilometer": "KM",
    "flaske": "PCS", "kop": "PCS", "pose": "PCS", "pakke": "PCS", "kasse": "PCS",
}
_ZH_UNIT_TOKEN_MAP: Dict[str, str] = {
    "小时": "HOUR", "个小时": "HOUR", "钟头": "HOUR", "个钟头": "HOUR",
    "分钟": "MIN",
    "星期": "WEEK", "个星期": "WEEK", "周": "WEEK",
    "月": "MONTH", "个月": "MONTH",
    "天": "DAY", "年": "YEAR",
    "公斤": "KG", "千克": "KG",
    "升": "L", "公升": "L",
    "公里": "KM", "千米": "KM",
    "米": "M",
}

_DA_SPECIAL_DUR_PATTERNS: Tuple[Tuple[re.Pattern[str], Decimal, Optional[str]], ...] = (
    (re.compile(rf"(?<![a-zæøåé0-9_])hvert{HWS}+kvarter(?![a-zæøåé0-9_])", re.IGNORECASE), Decimal("15"), "MIN"),
    (re.compile(rf"(?<![a-zæøåé0-9_])(?:et|ét){HWS}+kvarter(?!(?:et|s)\b)(?!{HWS}+(?:af|i|med|nær|ved)(?![a-zæøåé0-9_]))", re.IGNORECASE), Decimal("15"), "MIN"),
    (re.compile(rf"(?<![a-zæøåé0-9_])(?:halvanden|halvandet){HWS}+(uge|time|dag|måned|år|minut|kg\.?|kilo|kilogram|liter|l\.?|meter|km\.?|kilometer)(?![a-zæøåé0-9_])", re.IGNORECASE), Decimal("1.5"), None),
    (re.compile(rf"(?<![a-zæøåé0-9_])(?:en|én){HWS}+halv{HWS}+(time|uge|dag|måned|flaske|kop|pose|pakke|kasse|meter|km\.?|kilometer|liter|l\.?)(?![a-zæøåé0-9_])", re.IGNORECASE), Decimal("0.5"), None),
    (re.compile(rf"(?<![a-zæøåé0-9_])(?:et|ét){HWS}+halvt{HWS}+(år|minut|kg\.?|kilo|kilogram|gram|g\.?)(?![a-zæøåé0-9_])", re.IGNORECASE), Decimal("0.5"), None),
)

_ZH_MIXED_HALF_UNIT_RE = re.compile(
    r"(?<![一二两三四五六七八九十百千万点\d])(\d+|[一二两三四五六七八九十]+)(?:个)?半\s*(个小时|小时|个钟头|钟头|分钟|个星期|星期|周|个月|月|天|年|公斤|千克|升|公升|公里|千米|米)"
    r"|(?<![一二两三四五六七八九十百千万点\d])(\d+|[一二两三四五六七八九十]+)\s*(个小时|小时|个钟头|钟头|分钟|个星期|星期|周|个月|月|天|年|公斤|千克|升|公升|公里|千米|米)半"
)
_ZH_SPECIAL_HALF_PATTERNS: Tuple[Tuple[re.Pattern[str], Decimal, str], ...] = (
    (re.compile(r"(?<![一二两三四五六七八九十\d])一刻钟"), Decimal("15"), "MIN"),
    (re.compile(r"(?<![一二两三四五六七八九十\d])三刻钟"), Decimal("45"), "MIN"),
    (re.compile(r"(?<![一二两三四五六七八九十\d])半(?:个小时|小时|个钟头|钟头)"), Decimal("0.5"), "HOUR"),
    (re.compile(r"(?<![一二两三四五六七八九十\d])半分钟"), Decimal("0.5"), "MIN"),
    (re.compile(r"(?<![一二两三四五六七八九十\d])半(?:公斤|千克)"), Decimal("0.5"), "KG"),
    (re.compile(r"(?<![一二两三四五六七八九十\d])半克(?!朗)"), Decimal("0.5"), "G"),
    (re.compile(r"(?<![一二两三四五六七八九十\d])半(?:公升|升)"), Decimal("0.5"), "L"),
    (re.compile(r"(?<![一二两三四五六七八九十\d])半(?:公里|千米)"), Decimal("0.5"), "KM"),
    (re.compile(r"(?<![一二两三四五六七八九十\d])半米"), Decimal("0.5"), "M"),
    (re.compile(r"(?<![一二两三四五六七八九十\d])半天"), Decimal("0.5"), "DAY"),
    (re.compile(r"(?<![一二两三四五六七八九十\d])半(?:个星期|周)"), Decimal("0.5"), "WEEK"),
    (re.compile(r"(?<![一二两三四五六七八九十\d])半(?:个月|月)"), Decimal("0.5"), "MONTH"),
    (re.compile(r"(?<![一二两三四五六七八九十\d])半年"), Decimal("0.5"), "YEAR"),
    (re.compile(r"(?<![一二两三四五六七八九十\d])半(?:瓶|杯|袋|包|盒|箱)"), Decimal("0.5"), "PCS"),
)

_EN_SPECIAL_DUR_PATTERNS: Tuple[Tuple[re.Pattern[str], Decimal, str], ...] = (
    (re.compile(r"\b(?:an\s+hour\s+and\s+a\s+half|one\s+and\s+a\s+half\s+hours?)\b", re.IGNORECASE), Decimal("1.5"), "HOUR"),
    (re.compile(r"\b(?:a\s+minute\s+and\s+a\s+half|one\s+and\s+a\s+half\s+minutes?)\b", re.IGNORECASE), Decimal("1.5"), "MIN"),
    (re.compile(r"\b(?:a\s+day\s+and\s+a\s+half|one\s+and\s+a\s+half\s+days?)\b", re.IGNORECASE), Decimal("1.5"), "DAY"),
    (re.compile(r"\b(?:a\s+week\s+and\s+a\s+half|one\s+and\s+a\s+half\s+weeks?)\b", re.IGNORECASE), Decimal("1.5"), "WEEK"),
    (re.compile(r"\b(?:a\s+month\s+and\s+a\s+half|one\s+and\s+a\s+half\s+months?)\b", re.IGNORECASE), Decimal("1.5"), "MONTH"),
    (re.compile(r"\b(?:a\s+year\s+and\s+a\s+half|one\s+and\s+a\s+half\s+years?)\b", re.IGNORECASE), Decimal("1.5"), "YEAR"),
    (re.compile(r"\b(?:a\s+(?:kilogram|kilo|kg)\s+and\s+a\s+half|one\s+and\s+a\s+half\s+(?:kilograms?|kilos?|kg))\b", re.IGNORECASE), Decimal("1.5"), "KG"),
    (re.compile(r"\b(?:a\s+(?:liter|litre)\s+and\s+a\s+half|one\s+and\s+a\s+half\s+(?:liters?|litres?))\b", re.IGNORECASE), Decimal("1.5"), "L"),
    (re.compile(r"\b(?:a\s+(?:kilometer|kilometre|km)\s+and\s+a\s+half|one\s+and\s+a\s+half\s+(?:kilometers?|kilometres?|km))\b", re.IGNORECASE), Decimal("1.5"), "KM"),
    (re.compile(r"\b(?:a\s+(?:meter|metre)\s+and\s+a\s+half|one\s+and\s+a\s+half\s+(?:meters?|metres?))\b", re.IGNORECASE), Decimal("1.5"), "M"),
    (re.compile(r"\b(?:a\s+)?(?:quarter\s+of\s+an\s+hour|quarter[- ]hour)\b", re.IGNORECASE), Decimal("15"), "MIN"),
    (re.compile(r"\b(?:half\s+an\s+hour|a\s+half[- ]hour)\b", re.IGNORECASE), Decimal("0.5"), "HOUR"),
    (re.compile(r"\b(?:half\s+a\s+minute|a\s+half[- ]minute)\b", re.IGNORECASE), Decimal("0.5"), "MIN"),
    (re.compile(r"\b(?:half\s+a\s+day|a\s+half[- ]day)\b", re.IGNORECASE), Decimal("0.5"), "DAY"),
    (re.compile(r"\b(?:half\s+a\s+week|a\s+half[- ]week)\b", re.IGNORECASE), Decimal("0.5"), "WEEK"),
    (re.compile(r"\b(?:half\s+a\s+month|a\s+half[- ]month)\b", re.IGNORECASE), Decimal("0.5"), "MONTH"),
    (re.compile(r"\b(?:half\s+a\s+year|a\s+half[- ]year)\b", re.IGNORECASE), Decimal("0.5"), "YEAR"),
    (re.compile(r"\bhalf\s+a\s+(?:kilogram|kilo|kg)\b", re.IGNORECASE), Decimal("0.5"), "KG"),
    (re.compile(r"\bhalf\s+a\s+(?:gram|g)\b", re.IGNORECASE), Decimal("0.5"), "G"),
    (re.compile(r"\bhalf\s+a\s+(?:liter|litre)\b", re.IGNORECASE), Decimal("0.5"), "L"),
    (re.compile(r"\bhalf\s+a\s+(?:kilometer|kilometre|km)\b", re.IGNORECASE), Decimal("0.5"), "KM"),
    (re.compile(r"\bhalf\s+a\s+(?:meter|metre)\b", re.IGNORECASE), Decimal("0.5"), "M"),
    (re.compile(r"\bhalf\s+a\s+(?:bottle|cup|bag|package|pack|box)\b", re.IGNORECASE), Decimal("0.5"), "PCS"),
)

# Guarded English singular article-unit expressions ("a minute", "an hour", "a week", "a bottle")
# Excluded after rate/frequency prefixes such as "80 km an hour", "12.50 kroner a liter", "once a week".
_EN_ARTICLE_UNIT_PATTERNS: Tuple[Tuple[re.Pattern[str], Decimal, str], ...] = (
    (re.compile(r"\ban\s+hour\b", re.IGNORECASE), Decimal("1"), "HOUR"),
    (re.compile(r"\ba\s+minute\b", re.IGNORECASE), Decimal("1"), "MIN"),
    (re.compile(r"\ba\s+day\b", re.IGNORECASE), Decimal("1"), "DAY"),
    (re.compile(r"\ba\s+week\b", re.IGNORECASE), Decimal("1"), "WEEK"),
    (re.compile(r"\ba\s+month\b", re.IGNORECASE), Decimal("1"), "MONTH"),
    (re.compile(r"\ba\s+year\b", re.IGNORECASE), Decimal("1"), "YEAR"),
    (re.compile(r"\ba\s+(?:kilogram|kilo|kg)\b", re.IGNORECASE), Decimal("1"), "KG"),
    (re.compile(r"\ba\s+gram\b", re.IGNORECASE), Decimal("1"), "G"),
    (re.compile(r"\ba\s+(?:liter|litre)\b", re.IGNORECASE), Decimal("1"), "L"),
    (re.compile(r"\ba\s+(?:kilometer|kilometre|km)\b", re.IGNORECASE), Decimal("1"), "KM"),
    (re.compile(r"\ba\s+(?:meter|metre)\b", re.IGNORECASE), Decimal("1"), "M"),
    (re.compile(r"\ba\s+(?:bottle|cup|bag|package|pack|box)\b", re.IGNORECASE), Decimal("1"), "PCS"),
)
_EN_RATE_BEFORE_RE = re.compile(
    r"(?:(?<![a-z'])(?:km|kilometers?|kilometres?|miles?|m|cm|mm|kg|kilos?|kilograms?|g|grams?|mg|"
    r"l|liters?|litres?|ml|dl|cl|kroner|dkk|kr\.?|euros?|dollars?|pounds?|gbp|usd|eur|"
    r"per|once|twice|thrice|times|half|quarter|pages?|visits?|stops?|"
    r"hours?|hrs?\.?|minutes?|mins?\.?|days?|weeks?|months?|years?)|"
    r"[$€¥£]\s*\d+(?:[.,]\d+)?|(?<!\d)\d+(?:[.,]\d+)?|%|/)\s*$",
    re.IGNORECASE,
)

_COMPOUND_HOUR_MIN_GAP_RE = re.compile(
    rf"^(?:{HWS}*(?:个小时|小时|个钟头|钟头|hours?|hrs?\.?|timer|time))?{HWS}*(?:零|又|and|og|,)?{HWS}*$",
    re.IGNORECASE,
)

# Ordinals kept strictly separate from cardinals
_DA_ORDINALS: Dict[str, int] = {
    "første": 1, "tredje": 3, "fjerde": 4, "femte": 5, "sjette": 6,
    "syvende": 7, "ottende": 8, "niende": 9, "tiende": 10,
    "ellevte": 11, "tolvte": 12, "trettende": 13, "fjortende": 14,
    "femtende": 15, "sekstende": 16, "syttende": 17, "attende": 18,
    "nittende": 19, "tyvende": 20,
}
_DA_ORDINAL_NOUNS = (
    r"(?:stop|stoppested|station|klasse|plads|gang|række|dør|gade|vej|runde|side|"
    r"kapitel|afsnit|bind|del|etape|sæson|halvleg|udgave|forsøg|"
    r"præmie|linje|afdeling|perron|spor|nummer|år|måned|kvartal|udgang|indgang)"
)
_DA_ORDINAL_NUM_RE = re.compile(
    rf"(?<![a-zæøåé\d.,:])(\d{{1,3}})\.(?={HWS}+{_DA_ORDINAL_NOUNS}(?![a-zæøåé]))",
    re.IGNORECASE,
)
_DA_ORDINAL_RE = re.compile(
    rf"(?<![a-zæøåé0-9_])(første|tredje|fjerde|femte|sjette|syvende|ottende|niende|tiende|ellevte|tolvte|trettende|fjortende|femtende|sekstende|syttende|attende|nittende|tyvende)(?={HWS}+{_DA_ORDINAL_NOUNS}(?![a-zæøåé]))",
    re.IGNORECASE,
)
_DA_ORDINAL_ANDEN_RE = re.compile(
    rf"(?<![a-zæøåé0-9_])(anden|andet)(?={HWS}+{_DA_ORDINAL_NOUNS}(?![a-zæøåé0-9_]))",
    re.IGNORECASE,
)
_EN_ORDINAL_WORDS: Dict[str, int] = {
    "first": 1, "second": 2, "third": 3, "fourth": 4, "fifth": 5, "sixth": 6,
    "seventh": 7, "eighth": 8, "ninth": 9, "tenth": 10, "eleventh": 11,
    "twelfth": 12, "thirteenth": 13, "fourteenth": 14, "fifteenth": 15,
    "sixteenth": 16, "seventeenth": 17, "eighteenth": 18, "nineteenth": 19,
    "twentieth": 20,
}
_EN_ORDINAL_NUM_RE = re.compile(r"(?<![a-z0-9.])(\d+)(?:st|nd|rd|th)(?![a-z0-9])", re.IGNORECASE)
_EN_MONTH_AFTER_RE = re.compile(
    r"^\s+(?:of\s+)?(?:january|february|march|april|may|june|july|august|september|october|november|december|jan\.?|feb\.?|mar\.?|apr\.?|jun\.?|jul\.?|aug\.?|sep\.?|sept\.?|oct\.?|nov\.?|dec\.?)\b",
    re.IGNORECASE,
)
_EN_MONTH_BEFORE_RE = re.compile(
    r"\b(?:january|february|march|april|may|june|july|august|september|october|november|december|jan\.?|feb\.?|mar\.?|apr\.?|jun\.?|jul\.?|aug\.?|sep\.?|sept\.?|oct\.?|nov\.?|dec\.?)\s+$",
    re.IGNORECASE,
)
_EN_ORDINAL_WORD_RE = re.compile(
    r"\b(first|second|third|fourth|fifth|sixth|seventh|eighth|ninth|tenth|eleventh|twelfth|thirteenth|fourteenth|fifteenth|sixteenth|seventeenth|eighteenth|nineteenth|twentieth)\b",
    re.IGNORECASE,
)
_ZH_ORDINAL_RE = re.compile(
    r"第\s*(\d+|[一二两三四五六七八九]?十[一二三四五六七八九]?|[一二三四五六七八九])(?!\s*(?:周|步|天|时间|眼|印象|手|方|者)|\d|\.\d)"
)
_ZH_GRADE_RE = re.compile(
    r"(?<![一二两三四五六七八九十百千万第点\d])(\d{1,2}|十[一二]?|[一二三四五六七八九])(?=\s*年级)"
)


def _merge_compound_durations(
    text: str,
    nums_pos: List[Tuple[int, Decimal, str, int]],
) -> List[Tuple[int, Decimal, str, int]]:
    if len(nums_pos) < 2:
        return nums_pos
    merged: List[Tuple[int, Decimal, str, int]] = []
    i = 0
    while i < len(nums_pos):
        st1, v1, u1, en1 = nums_pos[i]
        if i + 1 < len(nums_pos) and u1 == "HOUR":
            st2, v2, u2, en2 = nums_pos[i + 1]
            if (
                u2 == "MIN"
                and v1 >= 0
                and v1 == int(v1)
                and Decimal("0") <= v2 < Decimal("60")
                and _COMPOUND_HOUR_MIN_GAP_RE.match(text[en1:st2])
            ):
                merged.append((st1, _norm_dec(v1 * Decimal("60") + v2), "MIN", en2))
                i += 2
                continue
        merged.append((st1, v1, u1, en1))
        i += 1
    return merged


def _unit_canon_equal(ev: Decimal, eu: str, hv: Decimal, hu: str) -> bool:
    if eu in _CANON_UNIT_MAP and hu in _CANON_UNIT_MAP:
        edim, efactor = _CANON_UNIT_MAP[eu]
        hdim, hfactor = _CANON_UNIT_MAP[hu]
        return edim == hdim and _norm_dec(ev * efactor) == _norm_dec(hv * hfactor)
    return False


def _inherent_periods_for_24h(hour: int) -> Set[str]:
    if hour == 0:
        return {"dawn"}
    if hour == 12:
        return {"noon"}
    if 13 <= hour <= 16:
        return {"afternoon"}
    if hour in (17, 18):
        return {"afternoon", "evening"}
    if 19 <= hour <= 20:
        return {"evening"}
    if 21 <= hour <= 23:
        return {"evening", "night"}
    return set()


def _period_matches_expected(exp_p: str, hyp_p: str) -> bool:
    if exp_p == hyp_p:
        return True
    if hyp_p == "pm" and exp_p in ("noon", "afternoon", "evening", "night"):
        return True
    return False


def _detect_unit(text: str, start: int, end: int, lang: str) -> str:
    after = text[end:]
    before = text[:start]
    if lang == "zh":
        if re.search(r"百分之\s*$", before):
            return "PERCENT"
        if re.search(rf"(?:每小时|时速(?:为|是)?){HWS}*$", before):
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
_SRC_KL_RANGE_RE = re.compile(
    rf"(?<![a-zæøåé0-9_])(?:kl\.?|klokken){HWS}*(\d{{1,2}}){HWS}*(?:[-–—]|til(?:{HWS}+(?:kl\.?|klokken))?){HWS}*(\d{{1,2}})(?!(?:\d|[:.]\d|[a-zæøåé]))",
    re.IGNORECASE,
)
_SRC_EXPLICIT_HOUR_CLOCK_RE = re.compile(
    rf"(?<![a-zæøåé0-9_])(?:kl\.?|klokken){HWS}*(\d{{1,2}})(?!(?:\d|[:.]\d|[a-zæøåé]))",
    re.IGNORECASE,
)
_SRC_OPEN_HOURS_RANGE_RE = re.compile(
    rf"(?<![a-zæøåé0-9_])(?:åbent|åben|åbningstid(?:er)?)(?:{HWS}+(?:dagligt|hver{HWS}+dag|alle{HWS}+dage))?{HWS}+"
    rf"(?:(?:kl\.?|klokken){HWS}*)?(\d{{1,2}}){HWS}*(?:[-–—]|til){HWS}*(?:(?:kl\.?|klokken){HWS}*)?(\d{{1,2}})(?!(?:\d|[:.]\d|[a-zæøåé]))",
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

    for m in _SRC_KL_RANGE_RE.finditer(s):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        h1, h2 = int(m.group(1)), int(m.group(2))
        if 0 <= h1 <= 23 and 0 <= h2 <= 23:
            _mask(st, en)
            clocks_pos.append((m.start(1), (h1, 0)))
            clocks_pos.append((m.start(2), (h2, 0)))

    for m in _SRC_OPEN_HOURS_RANGE_RE.finditer(s):
        st, en = m.start(1), m.end(2)
        if _overlaps(st, en):
            continue
        h1, h2 = int(m.group(1)), int(m.group(2))
        if 0 <= h1 <= 23 and 0 <= h2 <= 23:
            _mask(st, en)
            clocks_pos.append((m.start(1), (h1, 0)))
            clocks_pos.append((m.start(2), (h2, 0)))

    for m in _SRC_EXPLICIT_HOUR_CLOCK_RE.finditer(s):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        h = int(m.group(1))
        if 0 <= h <= 23:
            _mask(st, en)
            clocks_pos.append((st, (h, 0)))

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

    # 2.5 Ordinals (kept separate from cardinals)
    ordinals_pos: List[Tuple[int, int]] = []
    for m in _DA_ORDINAL_NUM_RE.finditer(s):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        _mask(st, en)
        ordinals_pos.append((st, int(m.group(1))))
    for m in _DA_ORDINAL_RE.finditer(s):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        ov = _DA_ORDINALS.get(m.group(1).lower())
        if ov is not None:
            _mask(st, en)
            ordinals_pos.append((st, ov))
    for m in _DA_ORDINAL_ANDEN_RE.finditer(s):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        _mask(st, en)
        ordinals_pos.append((st, 2))
    ordinals_pos.sort(key=lambda x: x[0])
    ordinals = [v for _, v in ordinals_pos]

    # 3. Numbers (special durations -> mixed half -> hundreds -> vigesimals -> 21..49 -> anchored words -> standalone cardinals -> Arabic)
    nums_pos: List[Tuple[int, Decimal, str, int]] = []
    for pat, val, fixed_unit in _DA_SPECIAL_DUR_PATTERNS:
        for m in pat.finditer(s):
            st, en = m.start(), m.end()
            if _overlaps(st, en):
                continue
            unit = fixed_unit if fixed_unit is not None else _DA_UNIT_TOKEN_MAP.get(m.group(1).lower().rstrip("."), "NONE")
            _mask(st, en)
            nums_pos.append((st, _norm_dec(val), unit, en))

    for m in _SRC_MIXED_HALF_RE.finditer(s):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        mult_w = (m.group(1) or "et").lower()
        mult_v = _DA_HUNDRED_MAP.get(mult_w, 1)
        _mask(st, en)
        nums_pos.append((st, _norm_dec(Decimal(mult_v * 100) + Decimal("0.5")), _detect_unit(s, st, en, "da"), en))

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
            nums_pos.append((st, _norm_dec(mult_v * 100 + tail_v), _detect_unit(s, st, en, "da"), en))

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
            nums_pos.append((st, _norm_dec(val), _detect_unit(s, st, en, "da"), en))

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
            nums_pos.append((st, _norm_dec(val), _detect_unit(s, st, en, "da"), en))

    # Anchored single/small Danish word numbers followed by a canonical unit (e.g. "to kg", "fem liter", "to timer")
    for m in _DA_ANCHORED_WORD_NUM_RE.finditer(s):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        val = _parse_single_danish_int(m.group(1))
        if val is not None:
            unit = _detect_unit(s, st, en, "da")
            if unit != "NONE":
                _mask(st, en)
                nums_pos.append((st, _norm_dec(val), unit, en))

    # Standalone Danish cardinals (accented én/ét and 2..40; unaccented en/et remain articles)
    for m in _DA_STANDALONE_CARDINAL_RE.finditer(s):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        val = _parse_single_danish_int(m.group(1))
        if val is not None:
            _mask(st, en)
            nums_pos.append((st, _norm_dec(val), _detect_unit(s, st, en, "da"), en))

    for m in _SRC_NUM_RE.finditer(s):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        d = _parse_arabic_danish(m.group(0))
        if d is not None:
            _mask(st, en)
            nums_pos.append((st, d, _detect_unit(s, st, en, "da"), en))

    nums_pos.sort(key=lambda x: x[0])
    nums_pos = _merge_compound_durations(s, nums_pos)
    numbers = [d for _, d, _, _ in nums_pos]
    number_units = [u for _, _, u, _ in nums_pos]
    has_currency = bool(_CURRENCY_SRC_RE.search(s))

    return {
        "ambiguous": False,
        "clocks": clocks,
        "weeks": weeks,
        "ordinals": ordinals,
        "numbers": numbers,
        "number_units": number_units,
        "has_currency": has_currency,
        "periods": periods,
    }


_EN_HR_ALT = r"(?:twelve|eleven|ten|nine|eight|seven|six|five|four|three|two|one|1[0-2]|[1-9])"
_EN_MIN_ALT = r"(?:forty[- ]five|thirty|fifteen|twenty[- ]five|forty|twenty|fifty|ten|five|[0-5]\d)"

_HYP_CLOCK_PATTERNS: Tuple[Tuple[str, re.Pattern[str]], ...] = (
    ("colon", re.compile(r"(?<!\d)(\d{1,2}):(\d{2})(?!\d)")),
    ("zh_open_range", re.compile(r"(?:营业时间|开放时间|营业|开放)[ \t]*[:：]?[ \t]*(\d{1,2})[ \t]*[-–—~至到][ \t]*(\d{1,2})([ \t]*[时点](?![零〇一二两三四五六七八九\d半刻分])|(?![\d:：时点]))")),
    ("zh_open_range_post", re.compile(r"(?<!\d)(\d{1,2})[ \t]*[-–—~][ \t]*(\d{1,2})([ \t]*[时点](?![零〇一二两三四五六七八九\d半刻分]))?[ \t]*(?:营业|开放|开门|开馆|接待)")),
    ("en_open_range", re.compile(
        r"\b(?:open\s+(?:daily\s+)?(?:from\s+)?)(\d{1,2})\s*(?:[-–—]|\bto\b|\buntil\b|\btil\b)\s*(\d{1,2})"
        r"(?![\d:]|\.\d|\s*(?:hours?|hrs?\.?|minutes?|mins?\.?|days?|weeks?|months?|years?|km|kph|m|cm|mm|kg|g|l|ml|%|percent\b|degrees?\b|°|dkk\b|kr\.?(?![a-z])|kroner\b|euros?\b|dollars?\b|pages?\b|students?\b|people\b|items?\b|pieces?\b|meters?\b|metres?\b|kilometers?\b|kilometres?\b|liters?\b|litres?\b|grams?\b))",
        re.IGNORECASE,
    )),
    ("zh_cha_ke", re.compile(r"差(?:一刻|15分|十五分)([一二两三四五六七八九十]{1,2}|\d{1,2})点")),
    ("zh_cha_fen", re.compile(r"差(\d{1,2}|[一二两三四五六七八九十]{1,2})分(?:钟)?(\d{1,2}|[一二两三四五六七八九十]{1,2})点半")),
    ("zh_ban", re.compile(r"(?<![一二两三四五六七八九十\d])(\d{1,2}|十[一二]|[一二两三四五六七八九十])[点时]半(?!会)")),
    ("zh_ke", re.compile(r"(?<![一二两三四五六七八九十\d])(\d{1,2}|十[一二]|[一二两三四五六七八九十])[点时](一刻|三刻)")),
    ("zh_min", re.compile(r"(?<![一二两三四五六七八九十\d])(\d{1,2}|二十[一二三]?|十[一二三四五六七八九]?|[一二两三四五六七八九])[点时](\d{1,2}|[一二三四五]?十[一二三四五六七八九]?)(?:分)?(?!\d)")),
    ("zh_hour", re.compile(
        r"(?<![一二两三四五六七八九十百千万\d])"
        r"(\d{1,2}|二十[一二三]?|十[一二三四五六七八九]?|[二两三四五六七八九])点"
        r"(?![零〇一二两三四五六七八九\d半刻分点儿头心]|建议|原因|要求|注意|说明|区别|差异|问题|意见|补充|变化|优势|缺点|好处|坏处|理由|特征|特点|规律|收获|体会|感受|内容|方法|措施|方案|步骤|原则|标准|因素|条件|细节|提示|警告|方面|赞|餐|燃|评|拨|缀|睛)"
        r"|(?<![一二两三四五六七八九十百千万\d])(一)点(?![零〇一二两三四五六七八九\d半刻分点儿都不也水]|问题)"
        r"|(?<![一二两三四五六七八九十百千万小\d])(\d{1,2}|二十[一二三]?|十[一二三四五六七八九]?|[二两三四五六七八九])时"
        r"(?=[，。、；：！？\s至到起开关见出发上下钟抵结整许左右前后]|举行|举办|闭馆|闭店|停止|放学|供应|准时|准点|准备|截止|截至|集合|碰面|$)"
    )),
    ("en_half_past", re.compile(rf"\bhalf\s+past\s+({_EN_HR_ALT})\b", re.IGNORECASE)),
    ("en_quarter_to", re.compile(rf"\bquarter\s+to\s+({_EN_HR_ALT})\b", re.IGNORECASE)),
    ("en_quarter_past", re.compile(rf"\bquarter\s+past\s+({_EN_HR_ALT})\b", re.IGNORECASE)),
    ("en_hr_min", re.compile(rf"\b({_EN_HR_ALT})[- ]+(forty[- ]five|thirty|fifteen|twenty[- ]five|forty|twenty|fifty)\b", re.IGNORECASE)),
    ("en_oclock", re.compile(rf"\b({_EN_HR_ALT}|2[0-3]|1[3-9]|0?\d)\s*o'?clock\b", re.IGNORECASE)),
    ("en_at_hour", re.compile(
        rf"\b(?:at|from|until|til|by)\s+({_EN_HR_ALT}|2[0-3]|1[3-9]|0?\d)\b"
        rf"(?=[.,;:!?)\]\n](?!\d)|$|\s+(?:(?:a\.?m\.?|p\.?m\.?)(?![a-z])|(?:sharp|today|tomorrow|yesterday|tonight|daily|every|on|in|at|and|or|until|til|through|from|for|by|before|after|when|while|because|instead|please|again|this|next|last)\b))",
        re.IGNORECASE,
    )),
)
_ZH_ONE_POINT_BLOCK_BEFORE_RE = re.compile(
    r"(?:早|晚|快|慢|多|少|贵|便宜|大|小|好|近|远|轻|重|高|低|长|短|冷|热|暖|凉|亮|暗|响|强|弱|难|易|累|忙|闲|饿|渴|痛|疼|再|更|有|差|只|稍微|略微)$"
)
_ZH_ONE_POINT_CLOCK_BEFORE_RE = re.compile(
    r"(?:上午|下午|早上|早晨|清晨|凌晨|中午|正午|傍晚|晚上|夜间|夜里|明早|今早|今晚|明晚|明天|今天|昨天|后天|周[一二三四五六日天]|星期[一二三四五六日天]|礼拜[一二三四五六日天]|在|于|从|到|至|约|大约|改到|改成|改为|定在|定于|提前到|推迟到|延迟到|截至|直至|每天|每日|差[一二两三四五六七八九十\d]+分(?:钟)?)$"
)
_ZH_ONE_POINT_CLOCK_AFTER_RE = re.compile(
    r"^(?:钟|整|准时|准点|正|发车|开出|出发|起飞|到站|抵达|到达|开门|关门|营业|开放|开馆|结束|开始|举行|举办|开会|开讲|开场|放学|下班|上班|集合|碰面|见面|见|供应|准备|预约|截止|截至|至|到|起|以后|以前|之后|之前|左右|前后|前|后|没空|有空)"
)
_ZH_N_POINT_LIST_BEFORE_RE = re.compile(r"(?:这|那|以下|上述|下面|以上|共有|只有|提出|列出|强调|记住|注意|有)$")
_ZH_POINT_CLOCK_AFTER_RE = re.compile(
    r"^(?:钟|整|准时|准点|正|发车|开|关|到|至|起|见|开始|结束|举行|举办|出发|抵达|到达|营业|开放|放学|下班|上班|集合|碰面|预约|供应|截止|截至|没空|有空|左右|前后|前|后|多|半|刻|分)"
)

_HYP_WEEK_ZH_RE = re.compile(r"第\s*(?<!\d)(\d{1,2}|[一二三四五]?十[一二三四五六七八九]?|[一二三四五六七八九])(?!\d)\s*周")
_HYP_WEEK_EN_RE = re.compile(r"\bweek\s*(?<!\d)(\d{1,2})(?!\d)\b", re.IGNORECASE)

_HYP_ARABIC_RE = re.compile(
    r"(?<![\d.])\d+(?:,\d{3})+(?:\.\d+)?(?!(?:\.\d|\d))"
    r"|(?<![\d.])\d+(?:\.\d{3})+(?:,\d+)?(?!(?:\.\d|\d))"
    r"|(?<![\d.])\d+(?:[.,]\d+)?(?!(?:\.\d|\d))"
)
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
_EN_STANDALONE_CARDINAL_RE = re.compile(
    r"(?<![a-z0-9'-])\b(two|three|four|five|six|seven|eight|nine)\b(?!\s*[-–/]\s*\d|\s+(?:o'?clock|am|pm|a\.m\.|p\.m\.)\b|-?(?:thirds?|fourths?|fifths?|sixths?|sevenths?|eighths?|ninths?|tenths?)\b)",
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
        v = _parse_zh_int(tok)
        if v is not None and 0 <= v <= 23:
            return v
        return None

    clocks_pos: List[Tuple[int, Tuple[int, int]]] = []
    for kind, pat in _HYP_CLOCK_PATTERNS:
        for m in pat.finditer(h):
            st, en = m.start(), m.end()
            if kind in ("zh_open_range", "zh_open_range_post"):
                st = m.start(1)
                en = m.end(3) if m.group(3) else m.end(2)
            elif kind == "en_open_range":
                st, en = m.start(1), m.end(2)
            if _overlaps(st, en):
                continue
            if kind == "colon":
                hr, mn = int(m.group(1)), int(m.group(2))
                if not (0 <= hr <= 23 and 0 <= mn <= 59):
                    return {"malformed": True, "reason": f"invalid_clock:{m.group(0)}"}
                _mask(st, en)
                clocks_pos.append((st, (hr, mn)))
            elif kind in ("zh_open_range", "zh_open_range_post", "en_open_range"):
                h1, h2 = int(m.group(1)), int(m.group(2))
                if 0 <= h1 <= 23 and 0 <= h2 <= 23:
                    _mask(st, en)
                    clocks_pos.append((m.start(1), (h1, 0)))
                    clocks_pos.append((m.start(2), (h2, 0)))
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
            elif kind == "zh_hour":
                hr_tok = m.group(1) or m.group(2) or m.group(3) or ""
                if m.group(2):
                    before_zh = h[:st]
                    after_zh = h[en:]
                    if _ZH_ONE_POINT_BLOCK_BEFORE_RE.search(before_zh):
                        continue
                    if not (
                        _ZH_ONE_POINT_CLOCK_BEFORE_RE.search(before_zh)
                        or _ZH_ONE_POINT_CLOCK_AFTER_RE.search(after_zh)
                    ):
                        continue
                elif m.group(1):
                    before_zh = h[:st]
                    after_zh = h[en:]
                    if (
                        _ZH_N_POINT_LIST_BEFORE_RE.search(before_zh)
                        and not _ZH_POINT_CLOCK_AFTER_RE.search(after_zh)
                    ):
                        continue
                hr = _parse_zh_or_int_hr(hr_tok)
                if hr is not None:
                    _mask(st, en)
                    clocks_pos.append((st, (hr, 0)))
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
            elif kind in ("en_oclock", "en_at_hour"):
                hr = _parse_en_hour(m.group(1))
                if hr is not None:
                    _mask(st, en)
                    clocks_pos.append((st, (hr, 0)))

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
    ordinals_pos: List[Tuple[int, int, bool]] = []
    if hyp_lang == "zh":
        for m in _ZH_ORDINAL_RE.finditer(h):
            st, en = m.start(), m.end()
            if _overlaps(st, en):
                continue
            ov = _parse_zh_int(m.group(1))
            if ov is not None:
                _mask(st, en)
                ordinals_pos.append((st, ov, True))
        for m in _ZH_GRADE_RE.finditer(h):
            st, en = m.start(), m.end()
            if _overlaps(st, en):
                continue
            ov = _parse_zh_int(m.group(1))
            if ov is not None and 1 <= ov <= 12:
                _mask(st, en)
                ordinals_pos.append((st, ov, True))
    else:
        for m in _EN_ORDINAL_NUM_RE.finditer(h):
            st, en = m.start(), m.end()
            if _overlaps(st, en):
                continue
            if _EN_MONTH_BEFORE_RE.search(h[:st]) or _EN_MONTH_AFTER_RE.search(h[en:]):
                continue
            _mask(st, en)
            ordinals_pos.append((st, int(m.group(1)), True))
        for m in _EN_ORDINAL_WORD_RE.finditer(h):
            st, en = m.start(), m.end()
            if _overlaps(st, en):
                continue
            ov = _EN_ORDINAL_WORDS.get(m.group(1).lower())
            if ov is not None:
                _mask(st, en)
                ordinals_pos.append((st, ov, False))
    ordinals_pos.sort(key=lambda x: x[0])
    ordinals = [v for _, v, _ in ordinals_pos]
    numeric_ordinals = [v for _, v, is_num in ordinals_pos if is_num]

    nums_pos: List[Tuple[int, Decimal, str, int]] = []
    if hyp_lang == "zh":
        for m in _ZH_MIXED_HALF_UNIT_RE.finditer(h):
            st, en = m.start(), m.end()
            if _overlaps(st, en):
                continue
            num_tok = m.group(1) or m.group(3) or ""
            unit_tok = m.group(2) or m.group(4) or ""
            base_v = _parse_zh_int(num_tok)
            unit = _ZH_UNIT_TOKEN_MAP.get(unit_tok, "NONE")
            if base_v is not None and unit != "NONE":
                _mask(st, en)
                nums_pos.append((st, _norm_dec(Decimal(base_v) + Decimal("0.5")), unit, en))
        for pat, val, unit in _ZH_SPECIAL_HALF_PATTERNS:
            for m in pat.finditer(h):
                st, en = m.start(), m.end()
                if _overlaps(st, en):
                    continue
                _mask(st, en)
                nums_pos.append((st, _norm_dec(val), unit, en))
    else:
        for pat, val, unit in _EN_SPECIAL_DUR_PATTERNS:
            for m in pat.finditer(h):
                st, en = m.start(), m.end()
                if _overlaps(st, en):
                    continue
                _mask(st, en)
                nums_pos.append((st, _norm_dec(val), unit, en))
        for pat, val, unit in _EN_ARTICLE_UNIT_PATTERNS:
            for m in pat.finditer(h):
                st, en = m.start(), m.end()
                if _overlaps(st, en):
                    continue
                prefix = h[:st]
                if _EN_RATE_BEFORE_RE.search(prefix):
                    continue
                # A counted plural immediately before a time unit denotes a rate.
                if unit in {"HOUR", "MIN", "DAY", "WEEK", "MONTH", "YEAR"} and re.search(
                    r"\b(?:\d+|two|three|four|five|six|seven|eight|nine|ten)\s+[a-z]+s\s+$", prefix, re.I
                ):
                    continue
                _mask(st, en)
                nums_pos.append((st, _norm_dec(val), unit, en))

    for m in _HYP_ARABIC_RE.finditer(h):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        d = _parse_arabic_general(m.group(0))
        if d is not None:
            _mask(st, en)
            nums_pos.append((st, d, _detect_unit(h, st, en, hyp_lang), en))

    if hyp_lang == "zh":
        for m in _HYP_ZH_NUM_RE.finditer(h):
            st, en = m.start(), m.end()
            if _overlaps(st, en):
                continue
            raw_zh = re.sub(r"\s+", "", m.group(0))
            d = _parse_zh_decimal_str(raw_zh)
            if d is not None:
                _mask(st, en)
                nums_pos.append((st, d, _detect_unit(h, st, en, "zh"), en))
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
                    nums_pos.append((st, d, unit, en))
        for m in _ZH_ANCHORED_CLASSIFIER_RE.finditer(h):
            st, en = m.start(), m.end()
            if _overlaps(st, en):
                continue
            raw_zh = m.group(1) or m.group(2) or m.group(3) or ""
            d = _parse_zh_decimal_str(raw_zh)
            if d is not None:
                _mask(st, en)
                nums_pos.append((st, d, _detect_unit(h, st, en, "zh"), en))
    else:
        for m in _HYP_EN_NUM_RE.finditer(h):
            st, en = m.start(), m.end()
            if _overlaps(st, en):
                continue
            d = _parse_en_cardinal(m.group(0))
            if d is not None:
                _mask(st, en)
                nums_pos.append((st, d, _detect_unit(h, st, en, "en"), en))
        for m in _EN_ANCHORED_SINGLE_NUM_RE.finditer(h):
            st, en = m.start(), m.end()
            if _overlaps(st, en):
                continue
            d = _parse_en_cardinal(m.group(1))
            if d is not None:
                unit = _detect_unit(h, st, en, "en")
                if unit != "NONE":
                    _mask(st, en)
                    nums_pos.append((st, d, unit, en))
        for m in _EN_STANDALONE_CARDINAL_RE.finditer(h):
            st, en = m.start(), m.end()
            if _overlaps(st, en):
                continue
            d = _parse_en_cardinal(m.group(1))
            if d is not None:
                _mask(st, en)
                nums_pos.append((st, d, _detect_unit(h, st, en, "en"), en))

    nums_pos.sort(key=lambda x: x[0])
    nums_pos = _merge_compound_durations(h, nums_pos)
    numbers = [d for _, d, _, _ in nums_pos]
    number_units = [u for _, _, u, _ in nums_pos]

    return {
        "malformed": False,
        "clocks": clocks,
        "weeks": weeks,
        "ordinals": ordinals,
        "numeric_ordinals": numeric_ordinals,
        "numbers": numbers,
        "number_units": number_units,
        "periods": periods,
    }



# Context-qualified checks for explicit direction, weekday, time-event, and negation only.
# Uncertain semantic conflicts are returned separately as MANUAL_REVIEW hints (never numeric FAIL).
_DIR_DA_LEFT_RE = re.compile(
    rf"(?<![a-zæøåé])(?:til{HWS}+venstre|venstre{HWS}+(?:side|hånd|dør|vej|elevatoren?)|(?:st\.|sal|etage|\d+\.){HWS}+tv\.)",
    re.IGNORECASE,
)
_DIR_DA_RIGHT_RE = re.compile(
    rf"(?<![a-zæøåé])(?:til{HWS}+højre|højre{HWS}+(?:side|hånd|dør|vej|elevatoren?)|(?:st\.|sal|etage|\d+\.){HWS}+th\.)",
    re.IGNORECASE,
)
_DIR_HYP_LEFT_RE = re.compile(
    r"左(?!右)|\b(?:turn|keep|bear|go|head|stay|on\s+(?:the|your)|to\s+(?:the|your)|at\s+the)\s+left\b|\bleft\s+(?:side|hand|lane|door|corner|elevator|lift|of\b)",
    re.IGNORECASE,
)
_DIR_HYP_RIGHT_RE = re.compile(
    r"(?<!左)右|\b(?:turn|keep|bear|go|head|stay|on\s+(?:the|your)|to\s+(?:the|your)|at\s+the)\s+right\b|\bright\s+(?:side|hand|lane|door|corner|elevator|lift|of\b)",
    re.IGNORECASE,
)

_WEEKDAY_DA_PATTERNS: Tuple[Tuple[int, re.Pattern[str]], ...] = (
    (0, re.compile(r"(?<![a-zæøåé])mandag(?:en|e)?(?![a-zæøåé])", re.IGNORECASE)),
    (1, re.compile(r"(?<![a-zæøåé])tirsdag(?:en|e)?(?![a-zæøåé])", re.IGNORECASE)),
    (2, re.compile(r"(?<![a-zæøåé])onsdag(?:en|e)?(?![a-zæøåé])", re.IGNORECASE)),
    (3, re.compile(r"(?<![a-zæøåé])torsdag(?:en|e)?(?![a-zæøåé])", re.IGNORECASE)),
    (4, re.compile(r"(?<![a-zæøåé])fredag(?:en|e)?(?![a-zæøåé])", re.IGNORECASE)),
    (5, re.compile(r"(?<![a-zæøåé])lørdag(?:en|e)?(?![a-zæøåé])", re.IGNORECASE)),
    (6, re.compile(r"(?<![a-zæøåé])søndag(?:en|e)?(?![a-zæøåé])", re.IGNORECASE)),
)
_WEEKDAY_HYP_PATTERNS: Tuple[Tuple[int, re.Pattern[str]], ...] = (
    (0, re.compile(r"(?<![\d一二三四五六七八九十])(?:周|星期|礼拜)一(?!年|围|边|期|遭|旋|末|折|般|定|直|共)|\bmonday\b", re.IGNORECASE)),
    (1, re.compile(r"(?<![\d一二三四五六七八九十])(?:周|星期|礼拜)二|\btuesday\b", re.IGNORECASE)),
    (2, re.compile(r"(?<![\d一二三四五六七八九十])(?:周|星期|礼拜)三|\bwednesday\b", re.IGNORECASE)),
    (3, re.compile(r"(?<![\d一二三四五六七八九十])(?:周|星期|礼拜)四|\bthursday\b", re.IGNORECASE)),
    (4, re.compile(r"(?<![\d一二三四五六七八九十])(?:周|星期|礼拜)五|\bfriday\b", re.IGNORECASE)),
    (5, re.compile(r"(?<![\d一二三四五六七八九十])(?:周|星期|礼拜)六|\bsaturday\b", re.IGNORECASE)),
    (6, re.compile(r"(?<![\d一二三四五六七八九十])(?:周|星期|礼拜)[日天](?!气|下|上)|\bsunday\b", re.IGNORECASE)),
)
_WEEKDAY_NAME_TO_IDX: Dict[str, int] = {
    "mandag": 0, "tirsdag": 1, "onsdag": 2, "torsdag": 3, "fredag": 4, "lørdag": 5, "søndag": 6,
}
_WEEKDAY_RANGE_DA_RE = re.compile(
    rf"(?<![a-zæøåé])(mandag|tirsdag|onsdag|torsdag|fredag|lørdag|søndag)(?:en|e)?{HWS}*(?:[-–—]|til){HWS}*(mandag|tirsdag|onsdag|torsdag|fredag|lørdag|søndag)(?:en|e)?(?![a-zæøåé])",
    re.IGNORECASE,
)

_EN_IDIOM_END_BEFORE_RE = re.compile(r"\b(?:at|in|by|to)\s+the\s+$|\bthe\s+$", re.IGNORECASE)
_TIME_EVENT_PAIRS: Tuple[Tuple[re.Pattern[str], re.Pattern[str], re.Pattern[str], re.Pattern[str], Optional[re.Pattern[str]]], ...] = (
    (
        re.compile(r"\b(?:starter|begynder)\b", re.IGNORECASE),
        re.compile(r"\b(?:slutter|ender)\b", re.IGNORECASE),
        re.compile(r"开始|开课|开讲|开场|开赛|开启|启动|举行|举办|召开|\b(?:start(?:s|ed|ing)?|begin(?:s|ning)?|began|commence(?:s|d)?|held)\b", re.IGNORECASE),
        re.compile(r"结束|闭幕|散场|散会|放学|下课|结课|终止|截止|\b(?:end(?:s|ed|ing)?|finish(?:es|ed|ing)?|conclude(?:s|d)?)\b", re.IGNORECASE),
        _EN_IDIOM_END_BEFORE_RE,
    ),
    (
        re.compile(r"\båbner\b", re.IGNORECASE),
        re.compile(r"\blukker\b", re.IGNORECASE),
        re.compile(r"开门|营业|开放|开馆|开店|开张|接待|\bopen(?:s|ed|ing)?\b", re.IGNORECASE),
        re.compile(r"关门|停业|闭馆|打烊|停止营业|休业|关闭|\bclos(?:e|es|ed|ing)\b", re.IGNORECASE),
        None,
    ),
    (
        re.compile(rf"\b(?:afgår|(?:bussen|toget|færgen|flyet){HWS}+(?:går|kører))\b", re.IGNORECASE),
        re.compile(rf"\b(?:ankommer|(?:bussen|toget|færgen|flyet){HWS}+kommer)\b", re.IGNORECASE),
        re.compile(r"出发|发车|开出|开车|离站|驶离|起飞|发出|(?:\d|[一二两三四五六七八九十]|点|分|时)开(?!门|始|放|馆|场|讲|会|启|业|张|课)|开(?=[，。；,;\s]|$)|\b(?:depart(?:s|ed|ing)?|leav(?:e|es|ing)|left)\b", re.IGNORECASE),
        re.compile(r"抵达|到达|到站|进站|降落|(?:\d|[一二两三四五六七八九十]|点|分|时)到(?!处|底|期|\s*[零〇一二两三四五六七八九十\d])|到(?!\s*[零〇一二两三四五六七八九十\d])(?=[，。；,;\s]|$)|\b(?:arriv(?:e|es|ed|ing)|gets?\s+in|reach(?:es|ed)?)\b", re.IGNORECASE),
        None,
    ),
)

_NEG_TIME_SRC_RE = re.compile(r"\b(?:har\s+ikke\s+tid|ikke\s+(?:har\s+)?tid)\b", re.IGNORECASE)
_NEG_TIME_ZH_ALIGNED_RE = re.compile(r"没(?:有)?空|没(?:有)?时间|无暇|抽不出(?:时间|空)|腾不出(?:时间|空)|不得空|不便|无空|无法安排")
_NEG_TIME_EN_ALIGNED_RE = re.compile(
    r"\b(?:unavailable|not\s+available|no\s+time|doesn'?t\s+have\s+time|don'?t\s+have\s+time|has\s+no\s+time|have\s+no\s+time|busy|not\s+free|can'?t\s+make\s+it)\b",
    re.IGNORECASE,
)
_NEG_TIME_ZH_OPP_RE = re.compile(r"(?<![没不无未])(?:有空|有时间|空闲|得空)")
_NEG_TIME_EN_OPP_RE = re.compile(r"\b(?:available|free|has\s+time|have\s+time)\b", re.IGNORECASE)
_NEG_BEFORE_EN_RE = re.compile(r"\b(?:not|never|hardly|no\s+longer|no|isn'?t|aren'?t|won'?t|can'?t)\b[^.,;:!?]{0,24}$", re.IGNORECASE)

_SEMANTIC_REVIEW_RULES: Tuple[Tuple[str, re.Pattern[str], re.Pattern[str], re.Pattern[str]], ...] = (
    (
        "speed_limit_direction",
        re.compile(r"\bhastighedsgrænse(?:n)?\b", re.I),
        re.compile(r"最高|上限|\bmaximum\b", re.I),
        re.compile(r"最低(?:时速|车速|限速)|\bminimum speed\b", re.I),
    ),
    (
        "frequency_as_duration",
        re.compile(r"\bhver(?:t)?\s+(?:kvarter|time|minut|sekund)\b", re.I),
        re.compile(r"每|一班|\bevery\b", re.I),
        re.compile(r"车程|行程耗时|\b(?:journey|trip) takes\b", re.I),
    ),
    (
        "duration_as_start_delay",
        re.compile(r"\bvarer\s+(?:i\s+)?\S+\s+(?:timer?|minutter?|sekunder?)\b", re.I),
        re.compile(r"持续|时长|\b(?:lasts?|runs? for)\b", re.I),
        re.compile(r"(?:小时|分钟|秒)后开始|\bstarts? in\b", re.I),
    ),
    (
        "purchase_quantity_direction",
        re.compile(r"\bkøb\s+\S+\s+og\s+betal\s+for\b", re.I),
        re.compile(r"买|购买|\bbuy\b", re.I),
        re.compile(r"付.{1,12}只得|\bpay for\b.+\bget only\b", re.I),
    ),
    (
        "pricing_scope_conflict",
        re.compile(r"\bper\s+person\b", re.IGNORECASE),
        re.compile(r"每人|每位|一人|按人|单人|每个人|\b(?:per\s+person|each\s+person|per\s+guest|per\s+ticket|each|apiece)\b", re.IGNORECASE),
        re.compile(r"全组|全团|整组|整团|团队合计|小组合计|\b(?:whole|entire)\s+(?:group|team)\b|\bgroup\s+total\b", re.IGNORECASE),
    ),
    (
        "boarding_action_conflict",
        re.compile(r"\b(?:stå|stiger)\s+af\b", re.IGNORECASE),
        re.compile(r"下车|离车|\b(?:get|step)\s+off\b|\b(?:alight|disembark)\b", re.IGNORECASE),
        re.compile(r"上车|登车|\bget\s+on\b|\bboard\b", re.IGNORECASE),
    ),
)


def _first_unblocked_match(
    pat: re.Pattern[str],
    text: str,
    block_before: Optional[re.Pattern[str]] = None,
) -> Optional[re.Match[str]]:
    for m in pat.finditer(text):
        if block_before is not None and block_before.search(text[: m.start()]):
            continue
        return m
    return None


def _explicit_direction_conflict(src: str, hyp: str) -> bool:
    s_left, s_right = _DIR_DA_LEFT_RE.search(src), _DIR_DA_RIGHT_RE.search(src)
    t_left, t_right = _DIR_HYP_LEFT_RE.search(hyp), _DIR_HYP_RIGHT_RE.search(hyp)
    if (s_left and not s_right and t_right and not t_left) or (s_right and not s_left and t_left and not t_right):
        return True
    if s_left and s_right and t_left and t_right and (s_left.start() < s_right.start()) != (t_left.start() < t_right.start()):
        return True
    return False


def _explicit_weekday_conflict(src: str, hyp: str) -> bool:
    src_days: List[Tuple[int, int]] = []
    for idx, pat in _WEEKDAY_DA_PATTERNS:
        for m in pat.finditer(src):
            src_days.append((m.start(), idx))
    if not src_days:
        return False
    hyp_days: List[Tuple[int, int]] = []
    for idx, pat in _WEEKDAY_HYP_PATTERNS:
        for m in pat.finditer(hyp):
            if re.match(r"(?:次|天|个|时|分)", hyp[m.end():]) and m.group(0).startswith(("周", "星期", "礼拜")):
                continue
            hyp_days.append((m.start(), idx))
    if not hyp_days:
        return False
    src_days.sort()
    hyp_days.sort()
    allowed_src: Set[int] = {d for _, d in src_days}
    has_range = False
    for rm in _WEEKDAY_RANGE_DA_RE.finditer(src):
        has_range = True
        d1 = _WEEKDAY_NAME_TO_IDX[rm.group(1).lower()]
        d2 = _WEEKDAY_NAME_TO_IDX[rm.group(2).lower()]
        cur = d1
        for _ in range(7):
            allowed_src.add(cur)
            if cur == d2:
                break
            cur = (cur + 1) % 7
    if any(d not in allowed_src for _, d in hyp_days):
        return True
    if not has_range and len(src_days) >= 2 and len(hyp_days) == len(src_days):
        if [d for _, d in hyp_days] != [d for _, d in src_days]:
            return True
    return False


def _explicit_time_event_conflict(src: str, hyp: str) -> bool:
    for da_a, da_b, hyp_a, hyp_b, block_b_before in _TIME_EVENT_PAIRS:
        s1, s2 = da_a.search(src), da_b.search(src)
        t1 = _first_unblocked_match(hyp_a, hyp)
        t2 = _first_unblocked_match(hyp_b, hyp, block_b_before)
        if (s1 and not s2 and t2 and not t1) or (s2 and not s1 and t1 and not t2):
            return True
        if s1 and s2 and t1 and t2 and (s1.start() < s2.start()) != (t1.start() < t2.start()):
            return True
    return False


def _explicit_negation_conflict(src: str, hyp: str) -> bool:
    if not _NEG_TIME_SRC_RE.search(src):
        return False
    if _NEG_TIME_ZH_ALIGNED_RE.search(hyp) or _NEG_TIME_EN_ALIGNED_RE.search(hyp):
        return False
    if _NEG_TIME_ZH_OPP_RE.search(hyp):
        return True
    for m in _NEG_TIME_EN_OPP_RE.finditer(hyp):
        if not _NEG_BEFORE_EN_RE.search(hyp[: m.start()]):
            return True
    return False


def _semantic_review_hints(src: str, hyp: str) -> List[str]:
    hints: List[str] = []
    for tag, src_pat, aligned_pat, opp_pat in _SEMANTIC_REVIEW_RULES:
        if src_pat.search(src) and opp_pat.search(hyp) and not aligned_pat.search(hyp):
            hints.append(f"semantic_review:{tag}")
    for code in check_relations(src, hyp) + check_roles(src, hyp):
        hints.append(f"semantic_review:{code}")
    return hints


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
        if "ordinals" in expected_override:
            exp_ordinals: Optional[List[int]] = [int(x) for x in expected_override.get("ordinals", [])]
        elif mode == "full":
            sf_ord = _extract_source_facts(s)
            exp_ordinals = [] if sf_ord.get("ambiguous") else list(sf_ord.get("ordinals", []))
        else:
            exp_ordinals = None
    else:
        sf = _extract_source_facts(s)
        src_ambig = bool(sf["ambiguous"])
        ambig_reason = str(sf.get("reason", ""))
        exp_clocks = list(sf.get("clocks", []))
        exp_weeks = list(sf.get("weeks", []))
        exp_ordinals = list(sf.get("ordinals", []))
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

    hyp_periods = set(hf["periods"])
    exp_p_set = set(exp_periods)
    allowed_extra_periods: Set[str] = set()
    converted_to_24h_count = 0

    # Clock check (exact ordered sequence + single-clock 24h<->12h period-guarded equivalence)
    if exp_clocks or hf["clocks"]:
        if len(exp_clocks) != len(hf["clocks"]):
            reasons.append(f"clock_mismatch:expected={exp_clocks},got={hf['clocks']}")
        else:
            clock_ok = True
            single_clock = (len(exp_clocks) == 1)
            for (eh, em), (hh, hm) in zip(exp_clocks, hf["clocks"]):
                if (eh, em) == (hh, hm):
                    if eh == 0:
                        allowed_extra_periods.add("dawn")
                        if re.search(r"\b\d{1,2}(?::\d{2})?\s*a\.?m\.?(?![a-z])|(?<![a-z])a\.m\.(?![a-z])", h, re.IGNORECASE):
                            allowed_extra_periods.add("morning")
                    elif eh == 12:
                        allowed_extra_periods |= _inherent_periods_for_24h(eh)
                    elif eh >= 13:
                        allowed_extra_periods |= _inherent_periods_for_24h(eh)
                elif single_clock and eh == 0 and (hh, hm) == (12, em):
                    has_midnight_am = bool(re.search(r"\b\d{1,2}(?::\d{2})?\s*a\.?m\.?(?![a-z])|(?<![a-z])a\.m\.(?![a-z])|\bmidnight\b|凌晨|半夜|午夜|子夜", h, re.IGNORECASE))
                    has_conflict = any(hp not in ("dawn", "morning") for hp in hyp_periods)
                    if not has_midnight_am or has_conflict:
                        clock_ok = False
                    else:
                        allowed_extra_periods |= {"dawn", "morning"}
                elif single_clock and eh >= 13 and (hh, hm) == (eh - 12, em):
                    inh = _inherent_periods_for_24h(eh)
                    has_match = any(_period_matches_expected(ep, hp) for ep in inh for hp in hyp_periods)
                    has_conflict = any(
                        not any(_period_matches_expected(ep, hp) for ep in inh)
                        for hp in hyp_periods
                    )
                    if not has_match or has_conflict:
                        clock_ok = False
                    else:
                        allowed_extra_periods |= inh
                elif single_clock and 1 <= eh <= 11 and (hh, hm) == (eh + 12, em):
                    inh = _inherent_periods_for_24h(hh)
                    matched_eps = exp_p_set & inh
                    hyp_conflict = any(
                        not any(_period_matches_expected(ep, hp) for ep in matched_eps)
                        for hp in hyp_periods
                    )
                    if not matched_eps or hyp_conflict:
                        clock_ok = False
                    else:
                        converted_to_24h_count += 1
                else:
                    clock_ok = False
            if not clock_ok:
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

    # Ordinal check (strictly separated from cardinals)
    if exp_ordinals is not None:
        if exp_ordinals:
            if hf["ordinals"] != exp_ordinals:
                reasons.append(f"ordinal_mismatch:expected={exp_ordinals},got={hf['ordinals']}")
        elif hf["numeric_ordinals"]:
            reasons.append(f"unexpected_ordinal:{hf['numeric_ordinals']}")

    # Numbers check (strict ordered sequence, Decimal equality, & exact same-dimension unit conversion)
    if exp_numbers or hf["numbers"]:
        if hf["numbers"] == exp_numbers:
            if mode == "full" and exp_units and len(exp_units) == len(hf["number_units"]):
                for idx, (eu, hu) in enumerate(zip(exp_units, hf["number_units"])):
                    if eu != "NONE" and hu != eu:
                        reasons.append(f"unit_mismatch:idx={idx},expected={eu},got={hu}")
        elif (
            len(hf["numbers"]) == len(exp_numbers)
            and len(exp_units) == len(exp_numbers)
            and len(hf["number_units"]) == len(hf["numbers"])
            and all(
                (ev == hv and (mode != "full" or eu == "NONE" or hu == eu))
                or _unit_canon_equal(ev, eu, hv, hu)
                for ev, eu, hv, hu in zip(exp_numbers, exp_units, hf["numbers"], hf["number_units"])
            )
        ):
            pass
        else:
            reasons.append(f"number_mismatch:expected={[str(x) for x in exp_numbers]},got={[str(x) for x in hf['numbers']]}")

    # Currency presence check (full mode only)
    if mode == "full" and exp_currency:
        pat = _CURRENCY_OK_ZH_RE if tl in ("中文", "Chinese") else _CURRENCY_OK_EN_RE
        if not pat.search(h):
            reasons.append("missing_dkk_currency_unit")

    # Q5 Time-of-day period check (full mode only; enforces explicit source period even without clock tokens)
    if mode == "full" and (exp_clocks or exp_p_set):
        effective_allowed = exp_p_set | allowed_extra_periods
        if not exp_p_set:
            extra_p = {
                hp for hp in hyp_periods
                if not any(_period_matches_expected(ep, hp) for ep in effective_allowed)
            }
            if extra_p:
                reasons.append(f"unrequested_time_period:{sorted(extra_p)}")
        else:
            if converted_to_24h_count != len(exp_clocks) or not exp_clocks:
                if not any(_period_matches_expected(ep, hp) for ep in exp_p_set for hp in hyp_periods):
                    reasons.append(f"missing_time_period:expected={sorted(exp_p_set)},got={sorted(hyp_periods)}")
            extra_p = {
                hp for hp in hyp_periods
                if not any(_period_matches_expected(ep, hp) for ep in effective_allowed)
            }
            if extra_p:
                reasons.append(f"conflicting_time_period:{sorted(extra_p)}")

    review_reasons: List[str] = []
    if mode == "full":
        if _explicit_direction_conflict(s, h):
            reasons.append("conflicting_direction")
        if _explicit_weekday_conflict(s, h):
            reasons.append("conflicting_weekday")
        if _explicit_time_event_conflict(s, h):
            reasons.append("conflicting_time_event")
        if _explicit_negation_conflict(s, h):
            reasons.append("conflicting_negation")
        if not reasons:
            review_reasons = _semantic_review_hints(s, h)

    if reasons:
        status = "FAIL"
        ok = False
    elif review_reasons:
        status = "MANUAL_REVIEW"
        ok = False
        reasons = review_reasons
    else:
        status = "PASS"
        ok = True
    return {
        "status": status,
        "ok": ok,
        "reasons": reasons,
        "expected": {
            "clocks": exp_clocks,
            "weeks": exp_weeks,
            "ordinals": exp_ordinals if exp_ordinals is not None else [],
            "numbers": [str(x) for x in exp_numbers],
            "number_units": exp_units,
            "has_currency": exp_currency,
            "periods": exp_periods,
        },
        "actual": {
            "clocks": hf["clocks"],
            "weeks": hf["weeks"],
            "ordinals": hf["ordinals"],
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
    reasons = list(p18_det.get("reasons", []))
    if p18_det.get("ok") or core["status"] == "FAIL":
        reasons.extend(core.get("reasons", []))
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


# ---------------------------------------------------------------------------
# Independent Strict Floor Probe Scorer (leaves legacy `p19_common.py` frozen)
# ---------------------------------------------------------------------------

_DA_MULTI_FLOOR_RE = re.compile(
    r"(?<![a-zæøåé0-9_])((?:\d+\.\s*(?:,|og|samt|eller)\s*)+\d+\.)\s*sal(?![a-zæøåé])",
    re.IGNORECASE,
)
_DA_FLOOR_RE = re.compile(
    r"(?<![a-zæøåé0-9_])"
    r"(?:(kælderen|kælder)|(stuen|st\.)|(\d+)\.\s*sal)"
    r"(?![a-zæøåé])",
    re.IGNORECASE,
)
_DA_ST_PROPER_NAME_AFTER_RE = re.compile(rf"^{HWS}+(?!(?:th|tv|mf|sal)\b)[A-ZÆØÅ](?!\.)")
_ZH_FLOOR_BASEMENT_RE = re.compile(
    r"(?:地下\s*(\d+|[一二两三四五六七八九]?十[一二三四五六七八九]?|[一二两三四五六七八九])\s*[楼层]"
    r"|负\s*(\d+|[一二两三四五六七八九]?十[一二三四五六七八九]?|[一二两三四五六七八九])\s*[楼层]"
    r"|(?<!\d)-\s*(\d+)\s*[楼层]"
    r"|(?<![A-Za-z0-9])B\s*(\d+)(?![A-Za-z0-9])"
    r"|地下(?:室|层))"
)
_ZH_FLOOR_GROUND_RE = re.compile(r"(?:首层|底层|地面层)")
_ZH_FLOOR_ROOF_RE = re.compile(r"(?:屋顶|楼顶|天台)")
_ZH_FLOOR_NUM_RE = re.compile(
    r"(?<![\d.一二两三四五六七八九十百千万负下])"
    r"(?:第\s*)?(\d+|[一二两三四五六七八九]?十[一二三四五六七八九]?|[零〇一二两三四五六七八九])\s*(?:楼|层)"
)
_FLOOR_NUM_ALT_RE = re.compile(
    r"\(\?:((?:\d+|[零〇一二两三四五六七八九十]+)(?:\|(?:\d+|[零〇一二两三四五六七八九十]+))*)\)"
)
_DA_FLOOR_HOURS_COLON_RE = re.compile(
    rf"(?<![:\d])([01]?\d|2[0-3]):([0-5]\d){HWS}*(?:[-–—]|til){HWS}*([01]?\d|2[0-3]):([0-5]\d)(?![:\d])",
    re.IGNORECASE,
)
_DA_FLOOR_HOURS_OPEN_RE = re.compile(
    rf"(?<![a-zæøåé0-9_])(?:åbent|åben|åbningstid(?:er)?)(?:{HWS}+(?:dagligt|hver{HWS}+dag|alle{HWS}+dage))?{HWS}+"
    rf"(?:(?:kl\.?|klokken){HWS}*)?([01]?\d|2[0-3])(?::([0-5]\d))?{HWS}*(?:[-–—]|til){HWS}*"
    rf"(?:(?:kl\.?|klokken){HWS}*)?([01]?\d|2[0-3])(?::([0-5]\d))?(?![:\d])",
    re.IGNORECASE,
)
_DA_FLOOR_HOURS_BETWEEN_RE = re.compile(
    rf"(?<![a-zæøåé0-9_])(?:mellem|fra){HWS}+(?:(?:kl\.?|klokken){HWS}*)?([01]?\d|2[0-3])(?::([0-5]\d))?{HWS}*"
    rf"(?:og|til|[-–—]){HWS}*(?:(?:kl\.?|klokken){HWS}*)?([01]?\d|2[0-3])(?::([0-5]\d))?(?![:\d])"
    rf"(?!{HWS}*(?:meter|m|cm|mm|km|kg|g|l|ml|kr|kroner|dkk|%|procent|år|dage|dag|uger|uge|måneder|måned|minutter|minut|timer|time|personer|værelser)\b)",
    re.IGNORECASE,
)
_ZH_FLOOR_HOURS_RANGE_RE = re.compile(
    r"(?<![:\d])"
    r"(早|早上|上午|中午|下午|晚|晚上|夜里)?\s*"
    r"([01]?\d|2[0-3])"
    r"(?::([0-5]\d)|\s*[点时](?:([0-5]?\d)分?|(半))?)?"
    r"\s*[-–—~至到]\s*"
    r"(早|早上|上午|中午|下午|晚|晚上|夜里)?\s*"
    r"([01]?\d|2[0-3])"
    r"(?::([0-5]\d)|\s*[点时](?:([0-5]?\d)分?|(半))?)?"
    r"(?![:\d楼层号室岁米克公斤升日]|分钟|小时|天|周|月|年)"
)


def _extract_da_floors(src: str) -> List[str]:
    text = str(src or "")
    occupied: List[Tuple[int, int]] = []
    floors_pos: List[Tuple[int, str]] = []

    def _overlaps(st: int, en: int) -> bool:
        return any(a < en and st < b for a, b in occupied)

    for m in _DA_MULTI_FLOOR_RE.finditer(text):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        occupied.append((st, en))
        for nm in re.finditer(r"(\d+)\.", m.group(1)):
            floors_pos.append((m.start(1) + nm.start(), str(int(nm.group(1)) + 1)))

    for m in _DA_FLOOR_RE.finditer(text):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        if m.group(1):
            floors_pos.append((st, "B1"))
        elif m.group(2):
            tok = m.group(2)
            if tok[0].isupper() and tok.endswith(".") and _DA_ST_PROPER_NAME_AFTER_RE.match(text[en:]):
                continue
            floors_pos.append((st, "1"))
        elif m.group(3):
            floors_pos.append((st, str(int(m.group(3)) + 1)))
    floors_pos.sort(key=lambda x: x[0])
    return [f for _, f in floors_pos]


def _extract_zh_floors(pred: str) -> List[str]:
    text = str(pred or "")
    occupied: List[Tuple[int, int]] = []
    floors: List[str] = []

    def _overlaps(st: int, en: int) -> bool:
        return any(a < en and st < b for a, b in occupied)

    for m in _ZH_FLOOR_BASEMENT_RE.finditer(text):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        raw_n = m.group(1) or m.group(2) or m.group(3) or m.group(4)
        if raw_n is None:
            occupied.append((st, en))
            floors.append("B1")
        else:
            nv = int(raw_n) if raw_n.isdigit() else _parse_zh_int(raw_n)
            if nv is not None and nv >= 1:
                occupied.append((st, en))
                floors.append(f"B{nv}")

    for m in _ZH_FLOOR_GROUND_RE.finditer(text):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        occupied.append((st, en))
        floors.append("1")

    for m in _ZH_FLOOR_ROOF_RE.finditer(text):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        occupied.append((st, en))
        floors.append("R")

    for m in _ZH_FLOOR_NUM_RE.finditer(text):
        st, en = m.start(), m.end()
        if _overlaps(st, en):
            continue
        raw_n = m.group(1)
        nv = int(raw_n) if raw_n.isdigit() else _parse_zh_int(raw_n)
        if nv is not None:
            occupied.append((st, en))
            floors.append(str(nv))

    return floors


def _guard_floor_regex(pat: str) -> str:
    if not pat:
        return pat
    return _FLOOR_NUM_ALT_RE.sub(
        lambda m: rf"(?<![\d.一二两三四五六七八九十百千万负下])(?:{m.group(1)})(?!\d)",
        pat,
    )


def _extract_da_hours_range(src: str) -> Optional[Tuple[int, int, int, int]]:
    for pat in (_DA_FLOOR_HOURS_COLON_RE, _DA_FLOOR_HOURS_OPEN_RE, _DA_FLOOR_HOURS_BETWEEN_RE):
        m = pat.search(src)
        if m:
            h1 = int(m.group(1))
            m1 = int(m.group(2)) if m.group(2) is not None else 0
            h2 = int(m.group(3))
            m2 = int(m.group(4)) if m.group(4) is not None else 0
            return (h1, m1, h2, m2)
    return None


def _extract_zh_hours_range(pred: str) -> Optional[Tuple[int, int, int, int]]:
    pred = pred.replace("：", ":")
    m = next((
        candidate for candidate in _ZH_FLOOR_HOURS_RANGE_RE.finditer(pred)
        if re.search(r"[:点时]", candidate.group(0))
        or re.search(r"营业|开放|开门|接待", pred[max(0, candidate.start() - 5):candidate.end() + 4])
    ), None)
    if not m:
        return None
    p1, h1s, cm1, zm1, zhalf1, p2, h2s, cm2, zm2, zhalf2 = m.groups()
    h1, h2 = int(h1s), int(h2s)
    m1 = int(cm1) if cm1 is not None else (int(zm1) if zm1 is not None else (30 if zhalf1 else 0))
    m2 = int(cm2) if cm2 is not None else (int(zm2) if zm2 is not None else (30 if zhalf2 else 0))
    if p1 in ("下午", "晚", "晚上") and 1 <= h1 <= 11:
        h1 += 12
    if p2 in ("下午", "晚", "晚上") and 1 <= h2 <= 11:
        h2 += 12
    elif p2 is None and p1 in ("下午", "晚", "晚上") and 1 <= h2 <= 11 and h2 > int(h1s):
        h2 += 12
    return (h1, m1, h2, m2)


def _floor_address_conflict(src: str, pred: str) -> bool:
    # Check explicit address fields separately from floor numbers.
    src_l = src.lower()
    pred_l = pred.lower()

    exp_num = re.findall(r"\bnummer\s+(\d+)\b", src_l)
    if exp_num:
        act_num: List[str] = []
        for m in re.finditer(r"(?<!\d)(\d+)\s*号(?!\s*[房室楼梯])|门牌\s*(\d+)", pred_l):
            if m.group(1) and re.search(r"[\d一二三四五六七八九十]+\s*月\s*$", pred_l[: m.start()]):
                continue
            act_num.append(m.group(1) or m.group(2))
        if Counter(exp_num) != Counter(act_num):
            return True

    exp_lok = re.findall(r"\blokale\s+(\d+)\b", src_l)
    if exp_lok:
        act_lok = re.findall(r"(?<!\d)(\d+)\s*(?:号?\s*房(?:间)?|室|教室|会议室)", pred_l)
        if Counter(exp_lok) != Counter(act_lok):
            return True

    exp_opg = re.findall(r"\bopgang\s+([a-z])\b", src_l)
    if exp_opg:
        act_opg = re.findall(r"(?<![a-z])([a-z])\s*(?:单元|栋|座|入口)", pred_l)
        if Counter(exp_opg) != Counter(act_opg):
            return True

    source_hours = _extract_da_hours_range(src)
    target_hours = _extract_zh_hours_range(pred)
    if source_hours is not None and target_hours is not None:
        return source_hours != target_hours
    return False


def score_floor_probe(items: Sequence[Mapping[str, Any]], preds: Sequence[str]) -> Dict[str, Any]:
    """
    Independent strict scorer for `p19_floor_probe.jsonl`.
    Preserves `p19_common.score_floor_probe` return keys (`n`, `hits`, `accuracy`, `per_item`)
    plus `status` at both top level and per-item level.
    Enforces exact multiset floor matching (`stuen`/`st.`=1, `N. sal`=N+1, `kælder`/`kælderen`=`B1`),
    preventing leading-digit substring false passes (e.g. `12楼` vs `2楼`), Chinese numeral substring
    false passes (e.g. `十二楼` vs `二楼`), extra/wrong floors, and `地下层` inconsistency.
    Does not claim full-sentence semantic verification.
    """
    if len(items) != len(preds):
        raise ValueError(f"items ({len(items)}) and preds ({len(preds)}) length mismatch")
    if not items:
        raise ValueError("items must be non-empty")

    hits = 0
    per_item: List[Dict[str, Any]] = []
    for it, pred in zip(items, preds):
        p = str(pred or "").strip()
        src = str(it.get("src") or "").strip()
        reasons: List[str] = []

        if not p:
            exp_ok = False
            forb_hit = False
            ok = False
            reasons.append("empty_input")
        else:
            exp_floors = _extract_da_floors(src) if src else []
            if exp_floors:
                got_floors = _extract_zh_floors(p)
                exp_cnt = Counter(exp_floors)
                got_cnt = Counter(got_floors)
                missing = list((exp_cnt - got_cnt).elements())
                extra = list((got_cnt - exp_cnt).elements())
                exp_ok = not missing
                forb_hit = bool(extra)
                ok = exp_ok and not forb_hit
                if not ok:
                    reasons.append(f"floor_mismatch:expected={sorted(exp_floors)},got={sorted(got_floors)}")
            else:
                exp_re_raw = str(it.get("expected_floor_regex") or "").strip()
                if not exp_re_raw:
                    exp_ok = False
                    forb_hit = False
                    ok = False
                    reasons.append("missing_floor_spec")
                else:
                    exp_re_str = _guard_floor_regex(exp_re_raw)
                    forb_re_str = _guard_floor_regex(str(it.get("forbidden_floor_regex") or "").strip())
                    exp_ok = bool(re.search(exp_re_str, p, re.DOTALL))
                    forb_hit = bool(re.search(forb_re_str, p, re.DOTALL)) if forb_re_str else False
                    ok = exp_ok and not forb_hit
                    if not exp_ok:
                        reasons.append("expected_floor_missing")
                    if forb_hit:
                        reasons.append("forbidden_floor_hit")

        if ok and _floor_address_conflict(src, p):
            reasons.append("address_or_hours_mismatch")
            ok = False
        if ok and _explicit_direction_conflict(src, p):
            reasons.append("conflicting_direction")
            ok = False
        review = _semantic_review_hints(src, p) if ok else []
        if review:
            reasons.extend(review)
            ok = False
        item_status = "MANUAL_REVIEW" if review else ("PASS" if ok else "FAIL")
        if ok:
            hits += 1
        per_item.append({
            "id": it.get("id"),
            "status": item_status,
            "ok": ok,
            "exp_ok": exp_ok,
            "forb_hit": forb_hit,
            "reasons": reasons,
            "pred": p,
        })

    status = "PASS"
    if any(row["status"] == "FAIL" for row in per_item):
        status = "FAIL"
    elif hits != len(items):
        status = "MANUAL_REVIEW"
    return {
        "n": len(items),
        "hits": hits,
        "accuracy": round(hits / float(len(items)), 4),
        "status": status,
        "per_item": per_item,
    }
