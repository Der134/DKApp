#!/usr/bin/env python3
"""
DKApp P19.3 — M2.4 Subtractive Detox & Balanced Clean Mix (strictly on archived M2.2b):
  - Archives M2.3 `p19_train_mix.jsonl` (if different from M2.2b) to `stage_c2/archive_m2_3/p19_train_mix.m2_3.jsonl`.
  - Reads immutable `M2.2b` (`0dbc7dc14fb23131ae4706ff7f5560aef402427b824f3f9a5a298848585cae41`, 12,080 rows).
  - ZERO reverse FLORES DA->EN or FLORES DA->ZH! (Optional <= 200 clean forward DA->EN via Gemma-4-31B-it).
  - Re-filters `stage_c2_3/` caches with fixed `verify_num_clock_translation` (evicting wrong-number toxic rows),
    caches new M2.4 teacher completions in `stage_c2_4/` with `m2.evict_hf_cache_dir` inside `try...finally`.
  - Enforces single-template skeleton cap <= 5 across all newly added M2.4 rows:
      - A1_num_clock (~320, sample_weight=1.0): kvart_i_zh (~60), vigesimal_20_99_and_hundreds (~140),
        week_num (~45), half_hour (~50, incl. no-klokken & halvotte), currency (~25).
      - A2_menu_retail (~220): place <= 60 (fixed `Apoteket i {pl}`, routed to B_glossary_aligned),
        general_cands >= 160 (classic Danish dishes, multiline menus, receipts, Pant A/B/C, discount signs).
      - A3_zh2da (~140): domain-matched places, valid hours 0..23 (no >=24点 or 上午19点), shuffled, <=5/skeleton.
      - B_gemma_da2en (<= 180): forward Gemma-4-31B-it DA->EN on decontaminated FLEURS DA sentences.
  - Hard assertions: 12850 <= total <= 13150, A <= 0.40, B >= 0.145, C_ocr >= 0.16, 0.28 <= ml <= 0.34,
    max_new_skeleton <= 5, leaks == 0, 0 OPUS/Gemini/Hy-MT3/MBR, all A1 sample_weight == 1.0.
  - Stratified random sample -> `p19_m2_4_human_audit_50.jsonl` (+ .sha256).
"""

from __future__ import annotations

import argparse
import datetime
import gc
import json
import random
import re
import shutil
import sqlite3
import sys
from collections import Counter
from pathlib import Path
from typing import Any, Dict, List, Mapping, Optional, Sequence, Set, Tuple

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import p17_mt_eval_fixes as mtf  # noqa: E402
import p18_common as p18c  # noqa: E402
import p19_common as p19c  # noqa: E402
import p19_m2_3_danish_survival_and_en_patch as pm23  # noqa: E402
import p19_m2_common as m2  # noqa: E402

M2_2B_SHA256 = "0dbc7dc14fb23131ae4706ff7f5560aef402427b824f3f9a5a298848585cae41"

HY_BOS_ID = 120000
HY_USER_ID = 120006
HY_ASSISTANT_ID = 120007
HY_EOS_ID = 120020

QWEN_MODEL_ID = "Qwen/Qwen3.8-27B"
GEMMA_MODEL_ID = "google/gemma-4-31B-it"

_THINK_RE = re.compile(r"<think>.*?</think>", re.DOTALL | re.IGNORECASE)
_ANTI_SEK_NOK_RE = re.compile(r"(?:瑞典克朗|挪威克朗|\bSEK\b|\bNOK\b)")
_DA_SCRIPT_RE = re.compile(r"[a-zA-ZæøåÆØÅ]{3,}")
_CJK_RE = re.compile(r"[\u4e00-\u9fff]")
_BAD_ZH_HOUR_RE = re.compile(r"(?:2[4-9]|[3-9]\d)\s*点|上午\s*(?:1[3-9]|2\d)\s*点")

_DA_ONES = ("", "en", "to", "tre", "fire", "fem", "seks", "syv", "otte", "ni")
_DA_TENS = {20: "tyve", 30: "tredive", 40: "fyrre", 50: "halvtreds", 60: "tres", 70: "halvfjerds", 80: "firs", 90: "halvfems"}
_DA_HOURS = ("et", "to", "tre", "fire", "fem", "seks", "syv", "otte", "ni", "ti", "elleve", "tolv")

_PLACES_FOR_SKELETON = [
    "Aarhus Hovedbanegård", "Københavns Lufthavn", "Odense Banegård", "Nørreport Station",
    "Vesterport Station", "Valby Station", "Helsingør Havn", "Rigshospitalet",
    "Aalborg Sygehus", "Den Gamle By", "Roskilde Domkirke", "Kronborg Slot",
    "Christianshavn", "Christiansborg", "Lyngby Storcenter", "Rødovre Centrum",
    "Frederiksberg Have", "Kongens Nytorv", "Rådhuspladsen", "Amalienborg",
    "Billund", "Bornholm", "Dragør", "Ebeltoft", "Faaborg", "Fanø",
    "Amagerbro", "Albertslund", "Ballerup", "Birkerød", "Bispebjerg",
    "Aabenraa", "Assens", "Brønshøj", "Rødovre", "Helsingør", "Køge",
    "Næstved", "Viborg", "Skagen", "Kolding", "Vejle", "Esbjerg",
    "Silkeborg", "Frederikshavn", "Herning", "Randers", "Nyhavn",
    "Dybbølsbro", "Kalundborg", "Holbæk", "Slagelse", "Korsør",
    "Ringsted", "Taastrup", "Tårnby", "Nørreport", "Middelfart",
    "Christiania", "Frederikssund", "Hillerød", "Tivoli", "Kastrup",
]


def _da_cardinal(n: int) -> str:
    t, o = (n // 10) * 10, n % 10
    base = _DA_TENS[t]
    return base if o == 0 else f"{_DA_ONES[o]}og{base}"


def template_skeleton(src: str) -> str:
    """Canonical template skeleton used to enforce max <= 5 rows per template across all M2.4 additions."""
    s = str(src or "").strip()
    for pl in sorted(_PLACES_FOR_SKELETON, key=len, reverse=True):
        s = re.sub(re.escape(pl), "{PL}", s, flags=re.IGNORECASE)
    s = re.sub(r"\b(?:mandag|tirsdag|onsdag|torsdag|fredag|lørdag|søndag)\b", "{DAY}", s, flags=re.IGNORECASE)
    s = re.sub(r"(?:今天|明天|后天|周[一二三四五六日天]|下周[一二三四五六日])", "{DAY}", s)
    s = re.sub(r"(?<![a-zæøåé])(?:halv\s*(?:et|ét|to|tre|fire|fem|seks|syv|otte|ni|ti|elleve|tolv)|halvotte)(?![a-zæøåé])", "{HALF}", s, flags=re.IGNORECASE)
    s = re.sub(r"\bkvart\s+(?:i|over)\s+(?:et|ét|to|tre|fire|fem|seks|syv|otte|ni|ti|elleve|tolv|\d{1,2})\b", "{KVART}", s, flags=re.IGNORECASE)
    s = re.sub(r"\b(?:(?:et|ét|to|tre|fire|fem|seks|syv|otte|ni)\s+)?hundrede\s+og\s+[a-zæøåé]+\b", "{NUM}", s, flags=re.IGNORECASE)
    s = re.sub(
        r"(?<![a-zæøåé])(?:(?:en|én|et|ét|to|tre|fire|fem|seks|syv|otte|ni)og)?(?:tyve|tredive|fyrre|halvtreds|tres|halvfjerds|firs|halvfems)(?![a-zæøåé])",
        "{NUM}",
        s,
        flags=re.IGNORECASE,
    )
    s = re.sub(r"\d+(?:[.,]\d+)?", "{D}", s)
    s = re.sub(r"\s+", " ", s).strip().lower()
    return s


def _build_a1_hint_v4(cat: str, src: str, tl: str) -> str:
    s_low = src.lower()
    if cat == "half_hour":
        m = p19c._HALV_COMPOUND_RE.search(s_low)
        if m:
            ht = (m.group(1) or m.group(2) or "").lower()
            hi = int(ht) if ht.isdigit() else p19c._DA_HOUR_WORD_TO_INT.get(ht, 0)
            if 1 <= hi <= 12:
                hr = 12 if hi == 1 else hi - 1
                bad = 1 if hr == 12 else hr + 1
                if tl == "中文":
                    return f"{m.group(0)} = {hr}:30 / {hr}点半（不是{bad}点半）"
                return f"{m.group(0)} = {hr}:30 (NOT {bad}:30)"
    qm = p19c._KVART_RE.search(s_low)
    if qm:
        q_dir, hr_tok = qm.group(1).lower(), qm.group(2).lower()
        hr = int(hr_tok) if hr_tok.isdigit() else p19c._DA_HOUR_WORD_TO_INT.get(hr_tok, 0)
        if hr:
            prev_h = 12 if hr == 1 else hr - 1
            if q_dir == "i":
                if tl == "中文":
                    return f"kvart i {hr_tok} = {prev_h}:45 / {prev_h}点45分（不是{hr}:15或{hr}:45）"
                return f"kvart i {hr_tok} = {prev_h}:45 / quarter to {hr} (NOT quarter past {hr})"
            if tl == "中文":
                return f"kvart over {hr_tok} = {hr}:15 / {hr}点15分"
            return f"kvart over {hr_tok} = {hr}:15 / quarter past {hr}"
    hm = p19c._HUNDREDE_OG_RE.search(s_low)
    if hm:
        h_val = p19c._DA_HUNDRED_MAP.get((hm.group(1) or "et").lower(), 0)
        v_val = p19c.DANISH_WORD_TO_NUM.get(hm.group(2).lower(), 0)
        if h_val and v_val:
            tot = h_val * 100 + v_val
            if tl == "中文":
                return f"{hm.group(0)} = {tot}（数值准确为 {tot}，勿翻成其他数字）"
            return f"{hm.group(0)} = {tot} (keep exact number {tot})"
    for vw, nv in p19c.DANISH_WORD_TO_NUM.items():
        if not vw.startswith("halv ") and re.search(rf"\b{re.escape(vw)}\b", s_low):
            if tl == "中文":
                return f"{vw} = {nv}（数值准确为 {nv}，可按中文自然表达）"
            return f"{vw} = {nv} (keep exact number {nv})"
    wm = p19c._UGE_SRC_RE.search(s_low)
    if wm:
        wk = wm.group(1)
        if tl == "中文":
            return f"uge {wk} = 第{wk}周"
        return f"uge {wk} = Week {wk}"
    if tl == "中文":
        return "保留所有金额数字与丹麦克朗/DKK（勿译为瑞典或挪威克朗）"
    return "Keep all amounts and Danish kroner/DKK accurately (do NOT translate as SEK or NOK)."


def build_m24_a1_num_clock_sources(decontam: m2.DecontaminationIndex) -> List[Dict[str, str]]:
    """
    Build balanced A1_num_clock candidate pool (~320 target) with <= 5 rows per skeleton:
      - kvart_i_zh (~60 target, 16 templates)
      - vigesimal_20_99_and_hundreds (~140 target, 32 templates)
      - week_num (~45 target, 12 templates)
      - half_hour (~50 target, 14 templates incl. no-klokken & halvotte)
      - currency (~25 target, 7 templates)
    """
    rng = random.Random(20261301)
    by_sub: Dict[str, List[Tuple[str, str, str]]] = {
        "kvart_i_zh": [],
        "vigesimal_20_99_and_hundreds": [],
        "week_num": [],
        "half_hour": [],
        "currency": [],
    }

    # 1. kvart i (Chinese focus, 18 distinct templates -> >= 85 cands, cap 5/skeleton)
    kvart_i_templates = [
        "Bussen mod centrum kører kvart i {hr}.",
        "Apoteket lukker dørene kvart i {hr}.",
        "Vi mødes foran stationen kvart i {hr}.",
        "Toget ankommer til perronen kvart i {hr}.",
        "Tandlægen kalder patienten ind kvart i {hr}.",
        "Mødet i kantinen begynder kvart i {hr}.",
        "Færgen sejler fra havnen kvart i {hr}.",
        "Biblioteket åbner læsesalen kvart i {hr}.",
        "Foredraget starter i salen kvart i {hr}.",
        "Lægen ringer tilbage omkring kvart i {hr}.",
        "Kassen i supermarkedet lukker kvart i {hr}.",
        "Museet slutter rundvisningen kvart i {hr}.",
        "Flyet letter fra terminalen kvart i {hr}.",
        "Bageriet tager friske boller ud kvart i {hr}.",
        "Skolen ringer ind efter pausen kvart i {hr}.",
        "Banken lukker for ekspedition kvart i {hr}.",
        "Svømmehallen lukker bassinet kvart i {hr}.",
        "Billetsalget ved indgangen åbner kvart i {hr}.",
    ]
    for ti, tmpl in enumerate(kvart_i_templates):
        for hi in range(5):
            hr = _DA_HOURS[(ti * 3 + hi) % len(_DA_HOURS)]
            by_sub["kvart_i_zh"].append(("quarter_hour", tmpl.format(hr=hr), "中文"))
    # Also a few kvart over in ZH/EN so kvart over stays crisp
    for hi, hr in enumerate(("tre", "seks", "ti", "elleve", "fire", "otte")):
        tl = "英语" if hi >= 4 else "中文"
        t_over = [
            f"Undervisningen begynder kvart over {hr}.",
            f"Bussen holder ved torvet kvart over {hr}.",
        ][hi % 2]
        by_sub["kvart_i_zh"].append(("quarter_hour", t_over, tl))

    # 2. Vigesimal 20..99 + hundreds+og+tens (36 distinct templates -> >= 165 cands, cap 5/skeleton)
    vig_templates = [
        "Der er {w} deltagere tilmeldt kurset i morgen.",
        "Billetten til udstillingen koster {w} kroner.",
        "Min onkel fylder {w} år på lørdag.",
        "Turen med regionaltoget tager {w} minutter.",
        "Der ligger {w} nye mapper på skrivebordet.",
        "Vi har ventet næsten {w} minutter ved stoppestedet.",
        "Lejligheden måler {w} kvadratmeter i alt.",
        "Salen har {w} ledige pladser tilbage.",
        "Klassen består af {w} elever fra byen.",
        "Løberuten gennem skoven er {w} kilometer.",
        "Fabrikken producerer {w} enheder om dagen.",
        "Køreturen langs kysten varede {w} minutter.",
        "Butikken fik {w} kasser friske æbler hjem.",
        "Der blev solgt {w} billetter i forsalg.",
        "Manualen indeholder {w} illustrerede sider.",
        "Parkeringen koster {w} kr. for hele dagen.",
        "Lageret har {w} pakker tilbage på hylden.",
        "Bussen kører med {w} minutters interval.",
        "Gennemsnitsalderen i klubben er {w} år.",
        "Vi bestilte {w} kuverter til frokosten.",
        "Pakkens samlede vægt er {w} gram.",
        "Udstillingen viser {w} historiske fotografier.",
        "Der var {w} ansøgere til stillingen.",
        "Stien op til udsigtspunktet har {w} trin.",
        "Restauranten serverede {w} menuer i går.",
        "Vejret faldt til {w} procent luftfugtighed.",
        "Projektet fik {w} forslag fra borgerne.",
        "Holdet vandt med {w} point i finalen.",
        "Der står {w} cykler i gården i dag.",
        "Kontoen blev godskrevet {w} kroner i rabat.",
        "Ruten mellem byerne er {w} kilometer lang.",
        "Arrangørerne modtog {w} tilmeldinger i går.",
        "Afstanden fra havnen er cirka {w} meter.",
        "Der arbejder {w} sygeplejersker på afdelingen.",
        "Bygningen har {w} lejligheder fordelt på fire opgange.",
        "Prisen for abonnementet er {w} DKK pr. måned.",
    ]
    num_words: List[str] = []
    # Standalone tens prioritized across distinct templates
    for tens_v in (20, 30, 40, 50, 60, 70, 80, 90):
        num_words.extend([_da_cardinal(tens_v)] * 5)
    # All 21..49 (non-tens) + all 51..99 (non-tens)
    for n in range(21, 100):
        if n % 10 != 0:
            num_words.append(_da_cardinal(n))
    # Hundreds + tens (including 140, 230, 270, 370, 490)
    hundred_phrases = [
        "hundrede og fyrre", "et hundrede og tres", "et hundrede og firs",
        "to hundrede og tredive", "to hundrede og halvtreds", "to hundrede og halvfjerds",
        "to hundrede og halvfems", "tre hundrede og tyve", "tre hundrede og halvfjerds",
        "tre hundrede og femogfirs", "tre hundrede og halvtreds", "fire hundrede og fyrre",
        "fire hundrede og toogtres", "fire hundrede og halvfems", "fem hundrede og otteogtyve",
        "fem hundrede og halvfjerds", "seks hundrede og halvtreds", "syv hundrede og firs",
        "otte hundrede og halvfems", "ni hundrede og tredive",
    ]
    for hp in hundred_phrases:
        num_words.append(hp)
    # Extra varied tens to ensure >= 170 cands cleanly pass <=5/skeleton
    for tens_v in (50, 60, 70, 80, 90, 25, 35, 45, 55, 65, 75, 85, 95):
        num_words.append(_da_cardinal(tens_v))

    for idx, nw in enumerate(num_words):
        tmpl = vig_templates[idx % len(vig_templates)]
        tl = "英语" if (idx % 5 == 0) else "中文"
        by_sub["vigesimal_20_99_and_hundreds"].append(("vigesimal", tmpl.format(w=nw), tl))

    # 3. Week numbers uge N (14 distinct templates -> >= 60 cands, cap 5/skeleton)
    wk_templates = [
        "Projektet afsluttes i uge {wk} efter planen.",
        "Kontoret har ændrede åbningstider i uge {wk}.",
        "Vi planlægger det årlige eftersyn i uge {wk}.",
        "Den nye køreplan træder i kraft i uge {wk}.",
        "Leveringen fra lageret ankommer i uge {wk}.",
        "Skolen arrangerer emneuge i uge {wk}.",
        "Udstillingen åbner for publikum i uge {wk}.",
        "Byggeriet forventes færdigt i uge {wk}.",
        "Tilmeldingen lukker senest i uge {wk}.",
        "Vi holder personalemøde tirsdag i uge {wk}.",
        "Klinikken holder lukket hele uge {wk}.",
        "Rapporten offentliggøres i uge {wk}.",
        "Kurset begynder mandag morgen i uge {wk}.",
        "Togdriften er omlagt i hele uge {wk}.",
    ]
    weeks = [w for w in range(1, 53) if w not in (7, 14, 23, 38, 49)]
    for wi, wk in enumerate(weeks + weeks[:16]):
        tmpl = wk_templates[wi % len(wk_templates)]
        tl = "英语" if (wi % 5 == 0) else "中文"
        by_sub["week_num"].append(("week_num", tmpl.format(wk=wk), tl))

    # 4. Half-hours (14 distinct templates -> >= 70 cands incl. no-klokken & halvotte)
    hh_templates = [
        "Toget afgår klokken halv {hr} fra spor tre.",
        "Vi spiser middag halv {hr} i kantinen.",
        "Klinikken åbner dørene klokken halv {hr}.",
        "Mødet begynder halv {hr} i lokale tolv.",
        "Bussen kører mod centrum klokken halv {hr}.",
        "Husk at møde op senest halv {hr} i morgen.",
        "Færgen sejler fra havnen klokken halv {hr}.",
        "Biblioteket lukker allerede halv {hr} om fredagen.",
        "Flyet lander i terminalen klokken halv {hr}.",
        "Vi åbner porten præcis halv {hr}.",
        "Vækkeuret ringer hver morgen klokken halv {hr}.",
        "Lægen har frokostpause halv {hr}.",
        "Kantinen serverer varm mad fra klokken halv {hr}.",
        "Butikken lukker kassen halv {hr} på hverdage.",
    ]
    for idx, tmpl in enumerate(hh_templates):
        for j in range(5):
            hr = _DA_HOURS[(idx * 3 + j) % len(_DA_HOURS)]
            tl = "英语" if ((idx + j) % 5 == 0) else "中文"
            by_sub["half_hour"].append(("half_hour", tmpl.format(hr=hr), tl))
    # Explicit no-space `halvotte` coverage (4 distinct templates)
    for ho_s, tl in (
        ("Toget ankommer allerede halvotte i morgen.", "中文"),
        ("Vi vågner sjældent før halvotte i weekenden.", "中文"),
        ("Morgenmaden serveres fra halvotte i spisesalen.", "中文"),
        ("Butikken åbner allerede halvotte på hverdage.", "英语"),
    ):
        by_sub["half_hour"].append(("half_hour", ho_s, tl))

    # 5. Currency (8 distinct templates -> >= 32 cands)
    cur_templates = [
        "Regningen lyder på {amt} kr. inklusive moms.",
        "Det samlede beløb udgør {amt} kroner.",
        "Gebyr for levering er {amt} DKK.",
        "Abonnementet koster {amt} kr. om måneden.",
        "Depositum ved indflytning er {amt} DKK.",
        "Reparationen blev afregnet med {amt} kroner.",
        "Prisen for et årskort er {amt} kr.",
        "Du skal betale {amt} kroner ved kassen.",
    ]
    amts = [25, 39, 45, 58, 65, 79, 85, 95, 110, 125, 149, 175, 199, 240, 290, 320, 395, 480, 550, 620, 750, 890, 995, 1250, 1495, 1800, 2200, 2750, 3200, 3600, 4100, 4500]
    for ai, amt in enumerate(amts):
        tmpl = cur_templates[ai % len(cur_templates)]
        tl = "英语" if (ai % 4 == 0) else "中文"
        by_sub["currency"].append(("currency", tmpl.format(amt=amt), tl))

    out: List[Dict[str, str]] = []
    seen: Set[str] = set()
    skel_counts: Counter[str] = Counter()
    for sub_cat, items in by_sub.items():
        rng.shuffle(items)
        for cat, src, tl in items:
            nk = m2.norm_key(src)
            if nk in seen or decontam.has_text_leak(src):
                continue
            sk = template_skeleton(src)
            if skel_counts[sk] >= 5:
                continue
            seen.add(nk)
            skel_counts[sk] += 1
            out.append({
                "sub_cat": sub_cat,
                "category": cat,
                "src": src,
                "target_lang": tl,
                "hint": _build_a1_hint_v4(cat, src, tl),
            })
    return out


def build_m24_a2_menu_retail_sources(
    decontam: m2.DecontaminationIndex,
    *,
    lexicon_db: Optional[Path] = None,
    core_db: Optional[Path] = None,
) -> Dict[str, List[Dict[str, str]]]:
    """
    Fix M2.3 crowding-out bug:
      - `place_cands` (<= 60): 12 distinct templates (fixed `"Apoteket i {pl}"`) x places hitting verified exonyms.
      - `general_cands` (>= 160): all classic Danish dishes, multiline menus, receipts, Pant A/B/C, discount signs,
        with <= 5 rows per template skeleton!
    """
    rng = random.Random(20261302)
    places_20 = [
        "Billund", "Bornholm", "Christianshavn", "Christiansborg", "Dragør",
        "Ebeltoft", "Faaborg", "Fanø", "Amagerbro", "Helsingør",
        "Køge", "Næstved", "Viborg", "Skagen", "Kolding",
        "Vejle", "Esbjerg", "Silkeborg", "Randers", "Nyhavn",
    ]
    # Filter places that actually hit an exonym when db is available
    if lexicon_db is not None and core_db is not None and lexicon_db.is_file() and core_db.is_file():
        lex_conn = sqlite3.connect(f"file:{lexicon_db.resolve()}?mode=ro", uri=True)
        try:
            with p19c.open_sqlite_exonym_lookup(core_db) as exo_lookup:
                exo_places = []
                for pl in places_20:
                    lm = p19c.load_sqlite_lemma_map(lex_conn, p19c.tokenize_lower(pl))
                    if p19c.select_glossary_and_exonyms(f"I {pl}", [], "中文", lemma_map=lm, exonym_lookup_fn=exo_lookup):
                        exo_places.append(pl)
                if len(exo_places) >= 12:
                    places_20 = exo_places
        finally:
            lex_conn.close()

    place_templates = [
        "Gårdbutik i {pl}\nFriske grøntsager og honning\nTilbud: 2 glas for 75 kr. inkl. moms.",
        "Café ved {pl}\nDagens frokostplatte: 135 kr.\nKaffe ad libitum: 35 kr.\nPant tillægges drikkevarer.",
        "Lokal markedshal i {pl}: Frisk fisk og skaldyr hver fredag fra 45 kr.",
        "Bageriet nær {pl} giver 20% rabat på morgenbrød mellem 07 og 09.",
        "Apoteket i {pl} har åbent til klokken 18:00 på hverdage.",
        "Supermarkedet ved {pl} tilbyder gratis pantaflevering og 25% moms inkluderet i alle priser.",
        "FROKOSTKORT i {pl}\nSmørrebrød med sild: 75 kr.\nDagens suppe med brød: 79 kr.",
        "Fiskehandleren i {pl} har tilbud på rødspættefilet til 89 kr. pr. bakke.",
        "Boghandlen i {pl} giver 15% studierabat ved fremvisning af gyldigt studiekort.",
        "Takeaway i {pl}\nStegt flæsk med persillesovs: 129 kr.\nInkl. emballage og moms.",
        "Slagteren i {pl} tilbyder hjemmelavede frikadeller til 38 kr. pr. pakke.",
        "Kiosken ved {pl} tager imod MobilePay og kort ved køb over 20 kr.",
        "Isbaren ved {pl} sælger gammeldags vaffelis til 42 kr. med flødeskum.",
        "Vinhandlen i {pl} giver 10% rabat ved køb af seks flasker.",
    ]
    place_cands: List[Dict[str, str]] = []
    seen: Set[str] = set()
    skel_counts: Counter[str] = Counter()
    for ti, tmpl in enumerate(place_templates):
        for pi in range(5):
            pl = places_20[(ti * 5 + pi) % len(places_20)]
            src = tmpl.format(pl=pl)
            nk = m2.norm_key(src)
            sk = template_skeleton(src)
            if nk in seen or decontam.has_text_leak(src) or skel_counts[sk] >= 5:
                continue
            seen.add(nk)
            skel_counts[sk] += 1
            place_cands.append({"src": src, "target_lang": "中文", "sub_kind": "place"})

    # General non-place retail/menu/pant/receipt/discount sources (unique + diverse multi-template)
    unique_general: List[str] = [
        "FROKOSTKORT\nSmørrebrød med sild: 75 kr.\nSmørrebrød med æg og rejer: 89 kr.\nDagens suppe med brød: 79 kr.",
        "UGENS TILBUD\nØkologisk havregryn 1 kg: 12 kr.\nDansk skæreost 45+: 39 kr.\nGælder fra mandag til søndag.",
        "KVITTERING\nMælk 1L: 12,00 kr.\nRugbrød: 18,00 kr.\nPant B: 1,50 kr.\nI alt inkl. 25% moms: 31,50 kr.",
        "PANTINFORMATION\nPant A (1,00 kr.): Dåser og glasflasker.\nPant B (1,50 kr.): Plastflasker under 1 liter.\nPant C (3,00 kr.): Store flasker.",
        "CAFÉMENY\nLatte eller cappuccino: 42 kr.\nVarm chokolade med flødeskum: 45 kr.\nFriskbagt croissant: 24 kr.",
        "AFTENMENU\nForret: Rejecocktail - 85 kr.\nHovedret: Laks med nye kartofler - 175 kr.\nDessert: Jordbærtærte - 68 kr.",
        "BAGERIETS ÅBNINGSTIDER\nMandag-fredag: 06:30 - 17:30\nLørdag-søndag: 07:00 - 15:00\nHalv pris på brød sidste time.",
        "RABATREGLER\nStudierabat: 15% mod gyldigt studiekort.\nPensionistrabat: 10% om tirsdagen.\nKan ikke kombineres med andre tilbud.",
        "SUPERMARKED INFO\nAlle oplyste priser er i DKK inkl. moms.\nBytteret 30 dage med original bon.\nFerskvarer byttes ikke.",
        "MADPAKKE TILBUD\n2 stk. smørrebrød efter valg\n1 flaske kildevand (pant inkl.)\nSamlet pris: 99 kr.",
        "Dagens ret: Stegt flæsk med persillesovs og kartofler, 129 kr.",
        "Frokosttilbud: Smørrebrød med laks eller roastbeef for 85 kr.",
        "Økologisk sødmælk 1 liter, normalpris 16 kr., tilbud i dag 11 kr.",
        "Tag 3 poser kaffe og betal kun for 2 ved kassen.",
        "Spar 25% på alt friskbagt rugbrød efter klokken 18.",
        "Alle priser er inklusive 25% moms og pant.",
        "Husk pant A på 1 kr. for dåser og små flasker.",
        "Pant B på 1,50 kr. gælder for plastflasker på en halv liter.",
        "Pant C på 3 kr. tilbagebetales ved flaskeautomaten.",
        "Medlemspris med kundekort: Frisk kyllingebryst 400 g for 32 kr.",
        "Bagerens weekendtilbud: To croissanter og en kaffe til 49 kr.",
        "Køb 2 pakker smør for 30 kr., maks. 4 pakker per kunde.",
        "Returret inden for 14 dage mod forevisning af bon.",
        "Bytteservice gælder ikke for nedsatte tilbudsvarer.",
        "Morgenmadstallerken serveres mellem 08:00 og 11:00 for 95 kr.",
        "Vegetarburger med fritter og chilimayo koster 135 kr.",
        "Børnemenu: Fiskefilet med pomfritter og æblejuice til 69 kr.",
        "Ekstra ost eller bacon kan tilkøbes for 15 kr.",
        "Køleskabstemperatur skal holdes under 5 grader efter åbning.",
        "Mindst holdbar til: Se datomærkningen på låget.",
        "KVITTERING NR. 418\n2 × Stjerneskud: 290,00 kr.\n1 × Dansk vand (pant inkl.): 25,00 kr.\nMoms (25%): 63,00 kr.",
        "FLASKEAUTOMAT\nIndsæt tomme dåser og flasker med dansk pantmærke.\nTryk på den grønne knap for at få pantbon.",
        "FROKOSTTALLERKEN\nMarineret sild med karrysalat\nLun leverpostej med bacon\nBrie med druer og kiks: 145 kr.",
        "UDVERK\n50% rabat på udvalgte sæsonvarer.\nGælder så længe lager haves.\nIngen bytteret på udsalgsvarer.",
        "TAKEAWAY BESTILLING\nRing venligst 20 minutter før afhentning.\nEmballagegebyr: 5 kr. pr. pose.",
        "KASSEREGLER\nVi modtager Dankort, Visa, Mastercard og MobilePay.\nDesværre ingen kontantbetaling efter kl. 20.",
        "BAGERENS FROKOST\nRugbrødssandwich med kylling og bacon: 62 kr.\nFriskpresset appelsinjuice: 34 kr.",
        "DATOVARE\nNedsat på grund af kort holdbarhed.\nStadig god i dag: Halv pris ved kassen.",
        "PANT OG EMBALLAGE\nPant A = 1,00 kr.\nPant B = 1,50 kr.\nPant C = 3,00 kr.\nBeløbet fratrækkes på bonen ved retur.",
        "ÅBNINGSTIDER I WEEKENDEN\nLørdag: 08:00 - 18:00\nSøndag: 09:00 - 16:00\nHelligdage lukket.",
        "APOTEKETS SKILT\nHåndkøbsmedicin betales ved skranken.\nHusk sundhedskort ved receptmedicin.",
        "BILLETSALG & RABAT\nBørn under 12 år gratis i følge med voksen.\nPensionister får 25% rabat på hverdage.",
        "ALLERGENOVERSIGT\nIndeholder gluten, mælk og nødder.\nSpørg personalet før bestilling.",
        "PARKERINGSINFO\nFørste 2 timer gratis med p-skive.\nDerefter 15 kr. pr. påbegyndt time.",
        "SALG AF FRUGT & GRØNT\nJordbær 500 g: 30 kr.\nNye danske kartofler 1 kg: 22 kr.",
        "BRØDUDVALG\nSurdejsbrød: 36 kr.\nFranskbrød med birkes: 26 kr.\nSpeltboller 3 stk.: 30 kr.",
        "KASSESTRIMMEL\nKaffe 500 g: 49,00 kr.\nSmør 250 g: 24,00 kr.\nRabat: -10,00 kr.\nTotal: 63,00 kr.",
        "POSTHUSET I SUPERMARKEDET\nAfhentning af pakker alle dage 08:00 - 20:00.\nMedbring billed-ID.",
        "ØKOLOGISK HJØRNE\nAlle varer i denne reol er statskontrolleret økologiske.\nInkl. 25% moms.",
    ]

    # Diverse grocery templates (20 groceries x 3 = 60 across 13 distinct templates -> <= 5 per skeleton)
    groceries = [
        ("rugbrød", "800 g", 18), ("havregryn", "1 kg", 14), ("skummetmælk", "1 liter", 12),
        ("piskefløde", "500 ml", 22), ("æblejuice", "1 liter", 19), ("olivenolie", "750 ml", 55),
        ("tomatsuppe", "400 g", 17), ("laksefilet", "300 g", 48), ("kyllingelår", "600 g", 39),
        ("kartofler", "2 kg", 20), ("gulerødder", "1 kg", 13), ("æbler", "1,5 kg", 24),
        ("chokolade", "200 g", 26), ("tebreve", "50 stk.", 29), ("kaffebønner", "500 g", 64),
        ("yoghurt", "1 liter", 21), ("smørbar", "250 g", 16), ("osteskiver", "300 g", 31),
        ("frikadeller", "400 g", 34), ("leverpostej", "350 g", 23),
    ]
    groc_templates = [
        "Tilbud i denne uge: Dansk {prod} ({wt}) til kun {pr} kr. inkl. moms.",
        "Spar 20% på {prod} ({wt}) ved køb af mindst to pakker.",
        "Nettovægt: {wt} {prod}.\nOpbevares tørt og køligt.",
        "MEDLEMSPRIS\nFrisk {prod} ({wt}): {pr} kr.\nNormalpris uden kundekort er højere.",
        "Kun i dag: {prod} ({wt}) nedsat til {pr} kr. ved kassen.",
        "Køleskabsvare: {prod} ({wt}).\nPris pr. pakke: {pr},00 kr.",
        "Weekendtilbud på {prod} ({wt}): Tag 2 stk. og betal {pr} kr.",
        "Økologisk {prod} ({wt}) på hylde fire til {pr} kr.",
        "UGENS FRISKVARE\n{prod} ({wt}) til {pr} kr.\nGælder indtil søndag.",
        "FAST LAVPRIS\n{prod} i pakning på {wt}: {pr} DKK.",
        "Køb tre pakker {prod} ({wt}) og spar 25% ved scanning.",
        "Dansk produceret {prod} ({wt}) koster {pr} kr. uden pant.",
        "KAMPAGNE\nFrisk {prod} ({wt}) — nu kun {pr} kr. inkl. moms.",
    ]
    for gi, (prod, wt, pr) in enumerate(groceries):
        for off in (0, 4, 8):
            t_g = groc_templates[(gi + off) % len(groc_templates)]
            unique_general.append(t_g.format(prod=prod, wt=wt, pr=pr))

    # Classic Danish dishes (16 dishes x 4 = 64 across 13 distinct templates -> <= 5 per skeleton)
    dishes = [
        ("Stegt flæsk med persillesovs", 129),
        ("Stjerneskud med rejer og asparges", 145),
        ("Pariserbøf med spejlæg og kapers", 139),
        ("Smørrebrød med fiskefilet og remoulade", 85),
        ("Hakkebøf med bløde løg og brun sovs", 125),
        ("Karbonader med stuvede ærter", 119),
        ("Tarteletter med høns i asparges", 98),
        ("Fiskefrikadeller med grov remoulade", 109),
        ("Æggekage med bacon og purløg", 115),
        ("Boller i karry med jasminris", 105),
        ("Mørbradgryde med kartoffelmos", 132),
        ("Koldskål med sprøde kammerjunkere", 55),
        ("Gammeldags æblekage med flødeskum", 59),
        ("Kanelsnegl og friskbrygget filterkaffe", 45),
        ("Smørrebrød med roastbeef og ristede løg", 89),
        ("Smørrebrød med æg og håndpillede rejer", 92),
    ]
    dish_templates = [
        "Dagens menu: {dish} serveres fra kl. 12 til {pr} kr.",
        "Takeaway: {dish} pakket klar til afhentning, {pr} kr. inkl. emballage.",
        "DAGENS TILBUD\n{dish}: {pr} kr.\nInkl. 25% moms og emballage.",
        "KOKKENS ANBEFALING\n{dish}\nPris pr. portion: {pr} kr.",
        "AFTENENS RET\n{dish} med tilbehør.\nKun {pr} kr. ved bestilling før kl. 19.",
        "LUNCH SPECIAL\n{dish}\nServeres i caféen for {pr} kr. inkl. vand.",
        "WEEKENDMENU\n{dish}: {pr},00 DKK.\nKan også bestilles til at tage med.",
        "FROKOSTPLATTE\n{dish}\nFast pris: {pr} kr. per person.",
        "BESTILLING VED BORDET\n{dish} — {pr} kr.\nInkluderer brød og smør.",
        "CAFÉENS KLASSIKER\n{dish}\nServeres dagligt til {pr} kroner.",
        "GRUPPEMENU\n{dish} for mindst 4 personer: {pr} kr. pr. kuvert.",
        "UD AF HUSET\n{dish} klar på 15 minutter for {pr} kr.",
        "KØKKENETS FAVORIT\n{dish}\nPris inkl. 25% moms: {pr} kr.",
    ]
    for di, (dish, pr) in enumerate(dishes):
        for off in (0, 3, 6, 9):
            t_d = dish_templates[(di + off) % len(dish_templates)]
            unique_general.append(t_d.format(dish=dish, pr=pr))

    # Additional multiline supermarket/menu cards so general_cands covers >= 175 diverse candidates
    extra_ml = [
        "MENU TIL TO PERSONER\nForret: Tomatsuppe med brød\nHovedret: Pariserbøf med tilbehør\nSamlet pris: 295 kr.",
        "BAGERIETS TILBUDSKORT\nRugbrød med kerner: 28 kr.\nSurdejsboller 4 stk.: 32 kr.\nKanelsnegl: 22 kr.",
        "SUPERMARKEDETS KØLEDISK\nLeverpostej 350 g: 21 kr.\nDansk skæreost 400 g: 38 kr.\nRøget laks 200 g: 45 kr.",
        "DRIKKEVARER & PANT\nDanskvand 0,5 L: 10 kr. + pant B (1,50 kr.)\nØl på dåse: 12 kr. + pant A (1,00 kr.)",
        "CAFÉENS EFTERMIDDAGSTILBUD\nValgfri kage fra montren\nFilterkaffe eller te ad libitum\nSamlet pris: 65 kr.",
        "TAKEAWAY KVITTERING\n1 × Stegt flæsk: 129,00 kr.\n1 × Stjerneskud: 145,00 kr.\nPose & emballage: 6,00 kr.\nI alt: 280,00 kr.",
        "MEDLEMSFORDELE\n20% rabat på frisk frugt hver mandag\n10% rabat på økologiske mejerivarer\nVis appen ved kassen.",
        "BYTTE- OG RETURREGLER\nUåbnede varer byttes inden 30 dage.\nMedbring altid den originale bon.\nTilbudsvarer gives der kun tilgodebevis på.",
        "FROKOSTBUFFET\nVarm mad, salater og smørrebrød\nMandag-fredag kl. 11:30 - 14:30\nPris pr. gæst: 159 kr.",
        "ISBODENS PRISLISTE\n1 kugle i vaffel: 28 kr.\n2 kugler med guf: 38 kr.\nEkstra flødebolle: 12 kr.",
    ]
    unique_general.extend(extra_ml)

    rng.shuffle(unique_general)
    general_cands: List[Dict[str, str]] = []
    # Prioritize multiline & classic dish items, keeping ~25% English and ~75% Chinese
    unique_general.sort(key=lambda s: (0 if ("\n" in s or any(d in s for d in ("Stegt flæsk", "Stjerneskud", "Pariserbøf", "Smørrebrød"))) else 1))
    for i, src in enumerate(unique_general):
        nk = m2.norm_key(src)
        sk = template_skeleton(src)
        if nk in seen or decontam.has_text_leak(src) or skel_counts[sk] >= 5:
            continue
        seen.add(nk)
        skel_counts[sk] += 1
        tl = "英语" if (i % 4 == 3) else "中文"
        general_cands.append({"src": src, "target_lang": tl, "sub_kind": "general"})

    return {"place_cands": place_cands, "general_cands": general_cands}


def build_m24_a3_zh2da_sources(decontam: m2.DecontaminationIndex) -> List[str]:
    """
    Build clean, domain-matched Chinese->Danish queries (~140 target):
      - Strictly 0..23h valid times (NO 25..27点, NO 上午19点半).
      - Domain-matched place pairing (transit with stations, medical with hospitals, visit with landmarks).
      - Includes `Aarhus Hovedbanegård`, `Den Gamle By`, `flaskeautomat`, `billetautomat`, `til at tage med`.
      - <= 5 per template skeleton, deterministically shuffled.
    """
    rng = random.Random(20261303)
    transit_places = [
        "Aarhus Hovedbanegård", "Københavns Lufthavn", "Odense Banegård",
        "Nørreport Station", "Vesterport Station", "Valby Station", "Helsingør Havn",
    ]
    medical_places = ["Rigshospitalet", "Aalborg Sygehus"]
    visit_places = [
        "Den Gamle By", "Nyhavn", "Christiansborg", "Roskilde Domkirke",
        "Kronborg Slot", "Amalienborg", "Tivoli", "Lyngby Storcenter",
        "Rødovre Centrum", "Frederiksberg Have",
    ]

    anchor_queries = [
        "请问去Aarhus Hovedbanegård怎么走？",
        "请问Den Gamle By今天几点关门？",
        "请问超市的退瓶机（flaskeautomat）在哪里？",
        "请问火车站的自动售票机（billetautomat）可以用银行卡吗？",
        "请帮我把这份餐打包带走（til at tage med），谢谢。",
        "请问洗手间在哪里？",
        "请给我一杯温水，谢谢。",
        "请问这趟火车到中央车站吗？",
        "我对花生和海鲜过敏，请问这道菜里面有吗？",
        "请问可以开一张带税号的发票吗？",
        "请问这个药品一天吃几次，每次几片？",
        "我发烧并且咳嗽两天了，想预约看医生。",
        "请问这里可以用现金或信用卡支付吗？",
        "请问明天上午九点有空余的预约时间吗？",
        "我想办理一张交通卡，请问怎么充值？",
        "请问这个博物馆有中文语音导览吗？",
        "请说慢一点，我不太明白丹麦语。",
        "请问行李寄存处最晚营业到几点？",
        "我想退掉这件商品，这是我的购物小票。",
        "请问哪里可以买到丹麦本地电话卡？",
        "我的手机没电了，请问这里可以借充电线吗？",
        "请问前面那家药店什么时候关门？",
        "请问去机场的大巴在几号站台乘车？",
        "请问从这里步行到港口大概需要几分钟？",
        "谢谢您的热心帮助，祝您今天愉快！",
    ]

    transit_templates = [
        "请问去{pl}坐几路公交车？",
        "我想买一张前往{pl}的单程火车票。",
        "请问下一班开往{pl}的列车几点发车？",
        "请问去{pl}需要在中途换乘吗？",
        "请问{pl}的机场大巴在哪里乘车？",
        "我在{pl}丢了背包，请问失物招领处在哪里？",
        "请问从这里走路到{pl}大概需要多少分钟？",
        "请问明天上午{hr_am}点半从{pl}出发的班车还有空座吗？",
        "请问今天下午{hr_pm}点去{pl}的渡轮准时开船吗？",
        "请问去{pl}的地铁周末正常运行吗？",
        "请问去{pl}的班车在哪里买票？",
        "请问在{pl}下车后往哪个方向走？",
        "请问从{pl}打车到市中心大概多少钱？",
        "请问{pl}的售票窗口几点开门？",
    ]
    medical_templates = [
        "请问{pl}的急诊室在几楼？",
        "麻烦问一下，在{pl}挂号看病需要提前预约吗？",
        "请问{pl}附近有没有营业到晚上八点的药店？",
        "请问去{pl}看专科医生需要带黄卡（sundhedskort）吗？",
        "请问{pl}的门诊明天上午{hr_am}点开门吗？",
        "请问在{pl}看急诊需要等待多长时间？",
    ]
    visit_templates = [
        "打扰一下，{pl}今天几点关门？",
        "请问{pl}的入口在哪里？",
        "我想预约明天去{pl}参观的门票。",
        "请问{pl}里面可以刷信用卡付款吗？",
        "我想查询{day}{hr_any}点在{pl}举行的导览活动。",
        "请问{pl}附近有没有营业到晚上九点的超市？",
        "我在{pl}买了两张票，请问今天下午{hr_pm}点前能退改吗？",
        "请问{pl}里面有寄存行李的柜子吗？",
        "请问{pl}附近有推荐的丹麦传统餐厅吗？",
        "请问{pl}今天是否正常对游客开放？",
        "请问去{pl}参观需要提前在网上购票吗？",
        "请问{pl}的学生票价格是多少？",
    ]

    pool: List[str] = list(anchor_queries)
    am_hours = (8, 9, 10, 11)
    pm_hours = (1, 2, 3, 4, 5, 6)
    any_hours = (10, 11, 13, 14, 15, 16, 17, 18)
    days = ("今天", "明天", "周六", "周日")

    for i, pl in enumerate(transit_places):
        for j, tmpl in enumerate(transit_templates):
            s = tmpl.format(pl=pl, hr_am=am_hours[(i + j) % len(am_hours)], hr_pm=pm_hours[(i + j) % len(pm_hours)])
            pool.append(s)
    for i, pl in enumerate(medical_places):
        for j, tmpl in enumerate(medical_templates):
            s = tmpl.format(pl=pl, hr_am=am_hours[(i + j) % len(am_hours)])
            pool.append(s)
    for i, pl in enumerate(visit_places):
        for j, tmpl in enumerate(visit_templates):
            s = tmpl.format(
                pl=pl,
                day=days[(i + j) % len(days)],
                hr_any=any_hours[(i + j) % len(any_hours)],
                hr_pm=pm_hours[(i + j) % len(pm_hours)],
            )
            pool.append(s)

    # Keep anchor_queries first, shuffle the rest, enforce <= 5 per skeleton & zero impossible hours
    anchors = pool[: len(anchor_queries)]
    rest = pool[len(anchor_queries) :]
    rng.shuffle(rest)
    ordered = anchors + rest

    out: List[str] = []
    seen: Set[str] = set()
    skel_counts: Counter[str] = Counter()
    for s in ordered:
        assert not _BAD_ZH_HOUR_RE.search(s), f"Invalid Chinese hour in A3: {s}"
        nk = m2.norm_key(s)
        if nk in seen or decontam.has_text_leak(s):
            continue
        sk = template_skeleton(s)
        if skel_counts[sk] >= 5:
            continue
        seen.add(nk)
        skel_counts[sk] += 1
        out.append(s)
    return out


def _bootstrap_stage_c2_3_verified(c23_dir: Path) -> Tuple[Dict[str, str], Dict[str, str]]:
    """Load `stage_c2_3` caches keyed by `(norm_key(src), tl)` if available, NEVER blindly reusing invalid outputs."""
    qwen_file = c23_dir / "qwen_da2zh_cache.jsonl"
    gemma_file = c23_dir / "gemma_en_zh2da_cache.jsonl"
    q_raw = {str(r["cache_key"]): str(r["output"]) for r in m2.load_jsonl_safe(qwen_file)} if qwen_file.is_file() else {}
    g_raw = {str(r["cache_key"]): str(r["output"]) for r in m2.load_jsonl_safe(gemma_file)} if gemma_file.is_file() else {}
    return q_raw, g_raw


def _serial_transformers_translate_v4(
    *,
    model_id: str,
    items: Sequence[Dict[str, Any]],
    cache_path: Path,
    batch_size: int = 16,
    max_new_tokens: int = 384,
) -> Dict[str, str]:
    """Serial native `transformers` BF16 batch inference with persistent cache and guaranteed `try...finally` HF eviction."""
    cached: Dict[str, str] = {}
    if cache_path.is_file():
        for r in m2.load_jsonl_safe(cache_path):
            cached[str(r["cache_key"])] = str(r["output"])

    todo = [it for it in items if str(it["cache_key"]) not in cached]
    if not todo:
        print(f"[M2.4 CACHE HIT] All {len(items)} items cached in {cache_path.name}", flush=True)
        return cached

    import torch
    from transformers import AutoModelForCausalLM, AutoTokenizer

    print(f"[M2.4 TEACHER] Loading {model_id} for {len(todo)} items...", flush=True)
    tokenizer = None
    model = None
    try:
        tokenizer = AutoTokenizer.from_pretrained(model_id)
        if tokenizer.pad_token_id is None:
            tokenizer.pad_token_id = tokenizer.eos_token_id
        tokenizer.padding_side = "left"

        try:
            model = AutoModelForCausalLM.from_pretrained(model_id, dtype=torch.bfloat16, device_map="cuda")
        except TypeError:
            model = AutoModelForCausalLM.from_pretrained(model_id, torch_dtype=torch.bfloat16, device_map="cuda")
        model.eval()

        new_rows: List[Dict[str, Any]] = []
        for b0 in range(0, len(todo), batch_size):
            chunk = todo[b0 : b0 + batch_size]
            chat_prompts: List[str] = []
            for it in chunk:
                msgs = [{"role": "user", "content": str(it["teacher_prompt"])}]
                try:
                    txt = tokenizer.apply_chat_template(msgs, tokenize=False, add_generation_prompt=True, enable_thinking=False)
                except TypeError:
                    txt = tokenizer.apply_chat_template(msgs, tokenize=False, add_generation_prompt=True)
                chat_prompts.append(txt)

            enc = tokenizer(chat_prompts, return_tensors="pt", padding=True, truncation=True, max_length=1024).to(model.device)
            in_len = int(enc["input_ids"].shape[1])
            with torch.no_grad():
                gen = model.generate(**enc, max_new_tokens=max_new_tokens, do_sample=False)
            for ri, it in enumerate(chunk):
                raw = tokenizer.decode(gen[ri, in_len:], skip_special_tokens=True).strip()
                cleaned = _THINK_RE.sub("", raw).strip()
                ck = str(it["cache_key"])
                cached[ck] = cleaned
                new_rows.append({"cache_key": ck, "output": cleaned})

            if len(new_rows) >= 64 or (b0 + batch_size) >= len(todo):
                all_rows = [{"cache_key": k, "output": v} for k, v in cached.items()]
                m2.atomic_write_jsonl(cache_path, all_rows, write_sha256=True)
                new_rows.clear()
    finally:
        if model is not None:
            del model
        if tokenizer is not None:
            del tokenizer
        gc.collect()
        if torch.cuda.is_available():
            torch.cuda.empty_cache()
        m2.evict_hf_cache_dir(model_id)
    return cached


def build_m24_pruned_clean_mix(args: argparse.Namespace) -> Dict[str, Any]:
    from transformers import AutoTokenizer

    repo_root = Path(args.repo_root).resolve()
    p19_dir = Path(args.p19_dir)
    p16_dir = Path(args.p16_dir)
    p18_dir = Path(args.p18_dir)
    p82_dir = Path(args.p82_dir)
    p15_dir = Path(args.p15_dir)
    work_dir = Path(args.work_dir)

    sidecar_dir = p19_dir / "sidecar_dbs"
    lexicon_db = work_dir / "dkapp_p6_lexicon" / "dk_lexicon_full_p14.db"
    ocr_aux_db = work_dir / "dkapp_p6_lexicon" / "dk_ocr_aux.db"
    core_db = sidecar_dir / "dk_proper_nouns_core.db"

    m2.verify_p19_m2_pinned_assets(
        repo_root=repo_root,
        sidecar_dir=sidecar_dir,
        lexicon_db=lexicon_db,
        ocr_aux_db=ocr_aux_db,
    )

    arch_m22b = p19_dir / "stage_c2" / "archive_m2_2b" / "p19_train_mix.m2_2b.jsonl"
    if not m2.verify_sha256_sidecar(arch_m22b, min_bytes=1024 * 1024):
        raise RuntimeError(f"Missing/corrupt M2.2b archive: {arch_m22b}")
    m22b_sha = m2.compute_sha256(arch_m22b)
    if m22b_sha != M2_2B_SHA256:
        raise RuntimeError(f"M2.2b SHA mismatch: {m22b_sha} != {M2_2B_SHA256}")

    train_mix_path = p19_dir / "p19_train_mix.jsonl"
    arch_m23 = p19_dir / "stage_c2" / "archive_m2_3" / "p19_train_mix.m2_3.jsonl"
    if train_mix_path.is_file() and not arch_m23.is_file():
        if m2.compute_sha256(train_mix_path) != M2_2B_SHA256:
            arch_m23.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(train_mix_path, arch_m23)
            m2.write_sha256_sidecar(arch_m23)

    base_rows = m2.load_jsonl_safe(arch_m22b)
    decontam = pm23._build_comprehensive_decontam(
        repo_root=repo_root, p19_dir=p19_dir, p18_dir=p18_dir, p16_dir=p16_dir, p82_dir=p82_dir, p15_dir=p15_dir
    )
    existing_nks = {(m2.norm_key(str(r["src"])), str(r["target_lang"])) for r in base_rows}

    a1_cands = build_m24_a1_num_clock_sources(decontam)
    a2_dict = build_m24_a2_menu_retail_sources(decontam, lexicon_db=lexicon_db, core_db=core_db)
    a2_place_cands = a2_dict["place_cands"]
    a2_general_cands = a2_dict["general_cands"]
    a3_cands = build_m24_a3_zh2da_sources(decontam)

    # Light forward DA->EN (<= 180) from decontaminated FLEURS DA sentences
    b_da2en_cands: List[str] = []
    fleurs_cand_limit = int(getattr(args, "forward_da2en_limit", 180))
    if fleurs_cand_limit > 0:
        p11_eval = m2.load_jsonl_safe(p15_dir / "a100_p15_eval_p11_coral.jsonl")
        max_fl = max(
            int(m.group(1))
            for r in p11_eval
            for m in [re.match(r"speech_(\d+)_", str(r.get("sample_id") or ""))]
            if m and "fleurs" in str(r.get("source") or "").lower()
        )
        seen_fl: Set[str] = set()
        for r in m2.load_jsonl_safe(p15_dir / "a100_p15_noisy_sources.jsonl"):
            if r.get("kind") != "p11_asr_real":
                continue
            m_id = re.match(r"speech_(\d+)_", str(r.get("sample_id") or ""))
            if not m_id or int(m_id.group(1)) > max_fl:
                continue
            s = str(r.get("clean_src") or "").strip()
            if len(s) < 20 or len(s) > 220:
                continue
            nk_s = m2.norm_key(s)
            if nk_s in seen_fl or decontam.has_text_leak(s) or (nk_s, "英语") in existing_nks:
                continue
            seen_fl.add(nk_s)
            b_da2en_cands.append(s)
            if len(b_da2en_cands) >= fleurs_cand_limit + 40:
                break

    c24_dir = p19_dir / "stage_c2_4"
    c24_dir.mkdir(parents=True, exist_ok=True)
    qwen_cache_path = c24_dir / "qwen_m24_cache.jsonl"
    gemma_cache_path = c24_dir / "gemma_m24_cache.jsonl"

    # Bootstrap verified reusable outputs from stage_c2_3 caches if cache_key matches
    q23_pre, g23_pre = _bootstrap_stage_c2_3_verified(p19_dir / "stage_c2_3")
    q24_pre = {str(r["cache_key"]): str(r["output"]) for r in m2.load_jsonl_safe(qwen_cache_path)} if qwen_cache_path.is_file() else {}
    g24_pre = {str(r["cache_key"]): str(r["output"]) for r in m2.load_jsonl_safe(gemma_cache_path)} if gemma_cache_path.is_file() else {}

    # Also build text->output lookup from valid stage_c2_3 A1/B outputs using the FIXED verifier
    a1_old_cands = pm23.build_a1_num_clock_sources(decontam)
    old_a1_verified: Dict[Tuple[str, str], str] = {}
    for idx, it in enumerate(a1_old_cands):
        tl = it["target_lang"]
        src = it["src"]
        pre_map = q23_pre if tl == "中文" else g23_pre
        for prefix in ("a1_cal_", "a1_"):
            ck = f"{prefix}{tl}_{m2.norm_key(src)[:40]}_{idx}"
            out_s = pre_map.get(ck, "")
            if out_s and p19c.verify_num_clock_translation(src, out_s, tl, category=it["category"]):
                old_a1_verified[(m2.norm_key(src), tl)] = out_s
                break

    def _val_basic(s: str, h: str, tl: str) -> bool:
        return bool(str(h or "").strip()) and not m2.has_degenerate_repetition(h)

    qwen_jobs: List[Dict[str, Any]] = []
    gemma_jobs: List[Dict[str, Any]] = []
    reused_a1_c23 = 0

    for idx, it in enumerate(a1_cands):
        tl = it["target_lang"]
        src = it["src"]
        ck = f"m24_a1_{tl}_{m2.norm_key(src)[:40]}_{idx}"
        it["_cache_key"] = ck
        old_hit = old_a1_verified.get((m2.norm_key(src), tl), "")
        if old_hit:
            if tl == "中文" and ck not in q24_pre:
                q24_pre[ck] = old_hit
            elif tl == "英语" and ck not in g24_pre:
                g24_pre[ck] = old_hit
            reused_a1_c23 += 1
            continue
        tp = mtf.build_hymt3_prompt(src, tl, []) + f"\n\n[Calibration/校准提示：{it['hint']}]"
        job = {"cache_key": ck, "teacher_prompt": tp, **it}
        if tl == "中文":
            qwen_jobs.append(job)
        else:
            gemma_jobs.append(job)

    lex_conn_pre = sqlite3.connect(f"file:{lexicon_db.resolve()}?mode=ro", uri=True)
    try:
        with p19c.open_sqlite_exonym_lookup(core_db) as exo_lookup:
            for list_tag, c_list in (("place", a2_place_cands), ("gen", a2_general_cands)):
                for idx, it in enumerate(c_list):
                    tl = it["target_lang"]
                    ck = f"m24_a2_{list_tag}_{tl}_{m2.norm_key(it['src'])[:40]}_{idx}"
                    it["_cache_key"] = ck
                    if tl == "中文":
                        lm = p19c.load_sqlite_lemma_map(lex_conn_pre, p19c.tokenize_lower(it["src"]))
                        eff = p19c.select_glossary_and_exonyms(it["src"], [], "中文", lemma_map=lm, exonym_lookup_fn=exo_lookup)
                        eff_list = [list(x) for x in eff]
                        it["_eff_gl"] = eff_list
                        tp = (
                            mtf.build_hymt3_prompt(it["src"], "中文", eff_list)
                            + "\n\n[校准提示：保留所有阿拉伯数字、百分比（如“20%折扣”，勿改写为“八折”）及“克朗”，如有[术语表]则严格采用其中的指定译名，只输出最终译文。]"
                        )
                        qwen_jobs.append({"cache_key": ck, "teacher_prompt": tp, **it})
                    else:
                        it["_eff_gl"] = []
                        tp = (
                            mtf.build_hymt3_prompt(it["src"], "英语", [])
                            + "\n\n[Calibration hint: Keep all Arabic numerals, percentages, and Danish kroner/DKK accurately. Output ONLY the final English translation.]"
                        )
                        gemma_jobs.append({"cache_key": ck, "teacher_prompt": tp, **it})
    finally:
        lex_conn_pre.close()

    for idx, src in enumerate(a3_cands):
        ck = f"m24_a3_da_{m2.norm_key(src)[:40]}_{idx}"
        tp = f"Translate the following Chinese sentence into natural, polite Danish. Output ONLY the Danish translation:\n\n{src}"
        gemma_jobs.append({"cache_key": ck, "teacher_prompt": tp, "src": src, "target_lang": "丹麦语"})

    for idx, s in enumerate(b_da2en_cands):
        ck = f"m24_b_da2en_{idx}_{m2.norm_key(s)[:32]}"
        # Reuse valid stage_c2_3 Gemma FLEURS outputs if present
        old_ck = f"b_fleurs_{idx}_{m2.norm_key(s)[:32]}"
        if old_ck in g23_pre and ck not in g24_pre:
            g24_pre[ck] = g23_pre[old_ck]
        else:
            gemma_jobs.append({"cache_key": ck, "teacher_prompt": mtf.build_hymt3_prompt(s, "英语", []), "src": s, "target_lang": "英语"})

    if q24_pre:
        m2.atomic_write_jsonl(qwen_cache_path, [{"cache_key": k, "output": v} for k, v in q24_pre.items()], write_sha256=True)
    if g24_pre:
        m2.atomic_write_jsonl(gemma_cache_path, [{"cache_key": k, "output": v} for k, v in g24_pre.items()], write_sha256=True)

    qwen_out = _serial_transformers_translate_v4(model_id=QWEN_MODEL_ID, items=qwen_jobs, cache_path=qwen_cache_path)
    gemma_out = _serial_transformers_translate_v4(model_id=GEMMA_MODEL_ID, items=gemma_jobs, cache_path=gemma_cache_path)

    tok_dir = work_dir / "hy_mt3_1p8b_base"
    if not tok_dir.is_dir():
        tok_dir = Path("/content/dkapp_p18_work/hy_mt3_1p8b_base")
    tokenizer = AutoTokenizer.from_pretrained(str(tok_dir))
    utc_now = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

    new_skel_counts: Counter[str] = Counter()

    def _finalize_rec(
        *, module: str, src: str, tgt: str, tl: str, gl: Sequence[Sequence[str]],
        source: str, gen_model: str, channel: str, ftrace: str,
    ) -> Optional[Dict[str, Any]]:
        nk = (m2.norm_key(src), tl)
        if nk in existing_nks:
            return None
        if decontam.has_text_leak(src) or decontam.has_text_leak(tgt):
            return None
        if not p18c.p19_rule_pass(_val_basic, src, tgt, tl):
            return None
        sk = template_skeleton(src)
        if new_skel_counts[sk] >= 5:
            return None
        prompt = mtf.build_hymt3_prompt(src, tl, [list(x) for x in gl])
        p_ids = [HY_BOS_ID, HY_USER_ID] + tokenizer.encode(prompt, add_special_tokens=False) + [HY_ASSISTANT_ID]
        t_ids = tokenizer.encode(tgt, add_special_tokens=False) + [HY_EOS_ID]
        seq_len = len(p_ids) + len(t_ids)
        if seq_len > 1024 or len(t_ids) < 2:
            return None
        existing_nks.add(nk)
        new_skel_counts[sk] += 1
        return {
            "module": module,
            "src": src,
            "target": tgt,
            "target_lang": tl,
            "glossary": [list(x) for x in gl],
            "prompt": prompt,
            "sample_weight": 1.0,
            "is_multiline": "\n" in src,
            "source": source,
            "generator_model": gen_model,
            "prompt_version": m2.PROMPT_VERSION,
            "seed_cell": m2.assign_seed_cell(
                module=module, src=src, target_lang=tl, channel=channel, has_floor=False, has_glossary=bool(gl)
            ),
            "filter_trace": ftrace,
            "created_at": utc_now,
            "seq_len_tokens": seq_len,
        }

    # Assemble A1 (~320) with balanced sub-quotas
    a1_sub_quotas = {
        "kvart_i_zh": 60,
        "vigesimal_20_99_and_hundreds": 140,
        "week_num": 45,
        "half_hour": 50,
        "currency": 25,
    }
    a1_sub_counts: Counter[str] = Counter()
    added_a1: List[Dict[str, Any]] = []
    for it in a1_cands:
        sc = it["sub_cat"]
        if a1_sub_counts[sc] >= a1_sub_quotas[sc]:
            continue
        tl = it["target_lang"]
        tgt = (qwen_out if tl == "中文" else gemma_out).get(it["_cache_key"], "")
        if not p19c.verify_num_clock_translation(it["src"], tgt, tl, category=it["category"]):
            continue
        gm = QWEN_MODEL_ID if tl == "中文" else GEMMA_MODEL_ID
        rec = _finalize_rec(
            module="D1_clean_flores_multidir", src=it["src"], tgt=tgt, tl=tl, gl=[],
            source="p19_4_survival_num_clock", gen_model=gm, channel="clean",
            ftrace="a1_m24+verify_num_clock_fixed+p19_rule_pass+decontam",
        )
        if rec is not None:
            added_a1.append(rec)
            a1_sub_counts[sc] += 1

    # Assemble A2 (~220): place <= 60 (all routed to B_glossary_aligned) + general >= 160
    added_a2_place: List[Dict[str, Any]] = []
    added_a2_general: List[Dict[str, Any]] = []
    for it in a2_place_cands:
        if len(added_a2_place) >= 60:
            break
        tl = it["target_lang"]
        tgt = (qwen_out if tl == "中文" else gemma_out).get(it["_cache_key"], "")
        if not tgt or _ANTI_SEK_NOK_RE.search(tgt):
            continue
        eff_gl: List[List[str]] = list(it.get("_eff_gl") or [])
        if not eff_gl or not all(x[1] in tgt for x in eff_gl):
            continue
        rec = _finalize_rec(
            module="B_glossary_aligned", src=it["src"], tgt=tgt, tl=tl, gl=eff_gl,
            source="p19_4_survival_menu_place", gen_model=QWEN_MODEL_ID, channel="clean",
            ftrace="a2_place_le60+exonym_hit+anti_sek_nok+p19_rule_pass",
        )
        if rec is not None:
            added_a2_place.append(rec)

    for it in a2_general_cands:
        if len(added_a2_place) + len(added_a2_general) >= 225:
            break
        tl = it["target_lang"]
        tgt = (qwen_out if tl == "中文" else gemma_out).get(it["_cache_key"], "")
        if not tgt or _ANTI_SEK_NOK_RE.search(tgt):
            continue
        eff_gl = list(it.get("_eff_gl") or [])
        if tl == "中文" and eff_gl and not all(x[1] in tgt for x in eff_gl):
            continue
        mod_name = "C_multiline_clean" if "\n" in it["src"] else "D1_clean_flores_multidir"
        gm = QWEN_MODEL_ID if tl == "中文" else GEMMA_MODEL_ID
        rec = _finalize_rec(
            module=mod_name, src=it["src"], tgt=tgt, tl=tl, gl=eff_gl,
            source="p19_4_survival_menu_retail", gen_model=gm, channel="clean",
            ftrace="a2_general_ge160+anti_sek_nok+p19_rule_pass",
        )
        if rec is not None:
            added_a2_general.append(rec)

    added_a2 = added_a2_place + added_a2_general

    # Assemble A3 (~140)
    added_a3: List[Dict[str, Any]] = []
    for idx, src in enumerate(a3_cands):
        if len(added_a3) >= 140:
            break
        ck = f"m24_a3_da_{m2.norm_key(src)[:40]}_{idx}"
        tgt = gemma_out.get(ck, "")
        if not _DA_SCRIPT_RE.search(tgt) or len(_CJK_RE.findall(tgt)) > 0:
            continue
        rec = _finalize_rec(
            module="D1_clean_flores_multidir", src=src, tgt=tgt, tl="丹麦语", gl=[],
            source="p19_4_survival_zh2da", gen_model=GEMMA_MODEL_ID, channel="clean",
            ftrace="a3_m24_clean+da_script+p19_rule_pass+decontam",
        )
        if rec is not None:
            added_a3.append(rec)

    # Assemble optional light forward DA->EN (<= 180)
    added_b_da2en: List[Dict[str, Any]] = []
    for idx, s in enumerate(b_da2en_cands):
        if len(added_b_da2en) >= fleurs_cand_limit:
            break
        ck = f"m24_b_da2en_{idx}_{m2.norm_key(s)[:32]}"
        tgt = gemma_out.get(ck, "")
        rec = _finalize_rec(
            module="D1_clean_flores_multidir", src=s, tgt=tgt, tl="英语", gl=[],
            source="p19_4_fleurs_gemma_da2en", gen_model=GEMMA_MODEL_ID, channel="clean",
            ftrace="forward_da2en_gemma+p19_rule_pass_pct+decontam",
        )
        if rec is not None:
            added_b_da2en.append(rec)

    rows = base_rows + added_a1 + added_a2 + added_a3 + added_b_da2en

    # Hard assertions
    n_tot = len(rows)
    mod_counts = Counter(r["module"] for r in rows)
    ml_cnt = sum(1 for r in rows if r.get("is_multiline"))
    ml_ratio = ml_cnt / float(n_tot)
    a_ratio = mod_counts["A_lexicon_bilingual"] / float(n_tot)
    b_ratio = mod_counts["B_glossary_aligned"] / float(n_tot)
    c_ocr_ratio = mod_counts["C_real_ocr_onpolicy"] / float(n_tot)
    max_new_skel = max(new_skel_counts.values()) if new_skel_counts else 0

    assert 12850 <= n_tot <= 13150, f"Total rows {n_tot} outside [12850, 13150]"
    assert a_ratio <= 0.40, f"A_lexicon_bilingual {a_ratio:.4f} > 0.40"
    assert b_ratio >= 0.145, f"B_glossary_aligned {b_ratio:.4f} < 0.145"
    assert c_ocr_ratio >= 0.16, f"C_real_ocr_onpolicy {c_ocr_ratio:.4f} < 0.16"
    assert 0.28 <= ml_ratio <= 0.34, f"Multiline ratio {ml_ratio:.4f} outside [0.28, 0.34]"
    assert max_new_skel <= 5, f"Max single-template skeleton {max_new_skel} > 5"
    assert len(added_a2_place) <= 60 and len(added_a2_general) >= 160, (
        f"A2 place={len(added_a2_place)} (>60?) or general={len(added_a2_general)} (<160?)"
    )
    assert len(added_b_da2en) <= 200, f"Forward DA->EN {len(added_b_da2en)} > 200"
    assert all(float(r.get("sample_weight", 1.0)) == 1.0 for r in added_a1), "A1 sample_weight must be 1.0"
    assert max(int(r["seq_len_tokens"]) for r in rows) <= 1024, "seq_len_tokens > 1024"

    leaks = sum(1 for r in rows if decontam.has_text_leak(str(r["src"])) or decontam.has_text_leak(str(r["target"])))
    assert leaks == 0, f"Found {leaks} leaks!"
    assert not any("clean_opus_" in str(r.get("source") or "") for r in rows), "Forbidden clean_opus_ source!"
    assert not any("flores_human" in str(r.get("source") or "") for r in rows), "Forbidden reverse FLORES human source!"
    for r in rows:
        for fld in m2.REQUIRED_PROVENANCE_FIELDS:
            assert r.get(fld), f"Missing provenance {fld}"
        gm = str(r["generator_model"]).lower()
        assert "gemini" not in gm and "hy-mt" not in gm and "mbr" not in gm, f"Forbidden generator_model {gm}"

    train_sha = m2.atomic_write_jsonl(train_mix_path, rows, write_sha256=True)

    # Stratified random sample for human audit 50 (NO [:10] slicing)
    rng_audit = random.Random(20261309)
    buckets_50 = [
        ("A1", added_a1, 12),
        ("A2", added_a2, 12),
        ("A3", added_a3, 10),
        ("B_DA2EN", added_b_da2en, 6),
        ("C_OCR", [r for r in rows if r["module"] == "C_real_ocr_onpolicy"], 10),
    ]
    audit_50: List[Dict[str, Any]] = []
    for _, pool, k in buckets_50:
        if len(pool) <= k:
            audit_50.extend(pool)
        else:
            audit_50.extend(rng_audit.sample(pool, k))
    audit50_sha = m2.atomic_write_jsonl(p19_dir / "p19_m2_4_human_audit_50.jsonl", audit_50[:50], write_sha256=True)

    audit = {
        "base_m2_2b_sha256": m22b_sha,
        "total_train_rows": n_tot,
        "p19_train_mix_sha256": train_sha,
        "p19_m2_4_human_audit_50_sha256": audit50_sha,
        "module_counts": dict(mod_counts),
        "module_shares": {k: round(v / float(n_tot), 4) for k, v in mod_counts.items()},
        "multiline_rows": ml_cnt,
        "multiline_share": round(ml_ratio, 4),
        "max_new_template_skeleton_count": max_new_skel,
        "added_counts": {
            "A1_num_clock": len(added_a1),
            "A1_sub_counts": dict(a1_sub_counts),
            "A1_reused_from_c23_verified": reused_a1_c23,
            "A2_menu_retail_total": len(added_a2),
            "A2_place_routed_to_B": len(added_a2_place),
            "A2_general_non_place": len(added_a2_general),
            "A3_zh2da": len(added_a3),
            "B_forward_gemma_da2en": len(added_b_da2en),
            "reverse_flores_da2en": 0,
            "reverse_flores_da2zh": 0,
        },
        "zero_eval_leakage_verified": True,
        "zero_opus_gemini_hymt_mbr_verified": True,
        "seed_grid_4d_summary": m2.build_seed_grid_summary(rows),
    }
    m2.atomic_write_json(p19_dir / "p19_m2_4_retention_and_grid_audit.json", audit, write_sha256=True)
    md = [
        "# DKApp P19.3 M2.4 减法剔毒数据审计报告\n",
        f"- **基线底座**：`M2.2b` (`{m22b_sha[:12]}`, 12,080 条)",
        f"- **总训练样本数**：`{n_tot}` | **SHA-256**：`{train_sha}`",
        f"- **模块占比**：`A={a_ratio*100:.2f}%` (`<=40%`), `B={b_ratio*100:.2f}%` (`>=14.5%`), `C_ocr={c_ocr_ratio*100:.2f}%` (`>=16%`)",
        f"- **多行占比**：`{ml_cnt} / {n_tot} ({ml_ratio*100:.2f}%)` (`[28%, 34%]`) | **单模板骨架上限**：`{max_new_skel}` (`<=5`)",
        f"- **新增明细**：`A1={len(added_a1)}` ({dict(a1_sub_counts)}), `A2={len(added_a2)}` (place=`{len(added_a2_place)}`, general=`{len(added_a2_general)}`), `A3={len(added_a3)}`, `B_forward_da2en={len(added_b_da2en)}`, **逆向 FLORES=`0`**\n",
    ]
    m2.atomic_write_bytes(p19_dir / "p19_m2_4_retention_and_grid_audit.md", ("\n".join(md) + "\n").encode("utf-8"), write_sha256=True)
    print(f"[M2.4 DONE] total={n_tot} sha={train_sha}", flush=True)
    return audit


def main(argv: Optional[Sequence[str]] = None) -> int:
    ap = argparse.ArgumentParser(description="P19.3 M2.4 Subtractive Detox Clean Mix")
    ap.add_argument("--repo-root", default="/content/DKApp")
    ap.add_argument("--p19-dir", default="/content/drive/MyDrive/dkapp_p19_surgical")
    ap.add_argument("--p16-dir", default="/content/drive/MyDrive/dkapp_p16_ocr_real")
    ap.add_argument("--p18-dir", default="/content/drive/MyDrive/dkapp_p18_surgical")
    ap.add_argument("--p82-dir", default="/content/drive/MyDrive/dkapp_p8_2_surgical")
    ap.add_argument("--p15-dir", default="/content/drive/MyDrive/dkapp_p14_p15_sync")
    ap.add_argument("--work-dir", default="/content/p19_work")
    ap.add_argument("--forward-da2en-limit", type=int, default=180)
    args = ap.parse_args(argv)
    build_m24_pruned_clean_mix(args)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
