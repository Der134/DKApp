#!/usr/bin/env python3
"""
DKApp P19.2 — M2.3 Danish Survival + EN Patch (Incremental on M2.2b `p19_train_mix.jsonl`):
  - Archives M2.2b `p19_train_mix.jsonl` idempotently to `stage_c2/archive_m2_2b/p19_train_mix.m2_2b.jsonl`.
  - Serial native `transformers` BF16 batch inference (no vLLM) with persistent JSONL caches in `stage_c2_3/`:
      1) `Qwen/Qwen3.8-27B` (`DA->ZH`) -> evict HF cache
      2) `google/gemma-4-31B-it` (`DA->EN` + `ZH->DA`) -> evict HF cache
  - Adds:
      - A1 (~500: 380 DA->ZH + 120 DA->EN): vigesimals, half-hours, quarters, uge 1..52, DKK
        verified by `p19c.verify_num_clock_translation`.
      - A2 (~300: 220 DA->ZH + 80 DA->EN, ~35% multiline): Danish menus/supermarket/discount/VAT/pant
        with ~200 routed to `B_glossary_aligned` via `select_glossary_and_exonyms`.
      - A3 (~450 ZH->DA): polite daily/transit/hospital/pharmacy/museum queries with Danish places.
      - B (~850 DA->EN): official human FLORES `dan_Latn <-> eng_Latn` via `flores200_dataset.tar.gz` /
        `flores101_dataset.tar.gz` (pure Python `tarfile`, zero `datasets` script issues, zero OPUS/MBR),
        topped up from decontaminated FLEURS DA via Gemma-4-31B-it if needed.
  - Enforces hard assertions (`14000 <= n <= 14500`, `A <= 0.40`, `B >= 0.14`, `0.26 <= ml <= 0.35`,
    `da2en >= 0.185`, `max_seq_len <= 1024`, `leaks == 0`, 0 OPUS/Gemini/Hy-MT3/MBR) and atomically writes
    `p19_train_mix.jsonl`, `p19_m2_3_retention_and_grid_audit.{json,md}`, `p19_m2_3_human_audit_50.jsonl`.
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
import tarfile
import urllib.request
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
import p19_m2_common as m2  # noqa: E402

HY_BOS_ID = 120000
HY_USER_ID = 120006
HY_ASSISTANT_ID = 120007
HY_EOS_ID = 120020

QWEN_MODEL_ID = "Qwen/Qwen3.8-27B"
GEMMA_MODEL_ID = "google/gemma-4-31B-it"
FLORES200_TAR_URL = "https://dl.fbaipublicfiles.com/nllb/flores200_dataset.tar.gz"
FLORES101_TAR_URL = "https://dl.fbaipublicfiles.com/flores101/dataset/flores101_dataset.tar.gz"

_THINK_RE = re.compile(r"<think>.*?</think>", re.DOTALL | re.IGNORECASE)
_ANTI_SEK_NOK_RE = re.compile(r"(?:瑞典克朗|挪威克朗|\bSEK\b|\bNOK\b)")
_DA_SCRIPT_RE = re.compile(r"[a-zA-ZæøåÆØÅ]{3,}")
_CJK_RE = re.compile(r"[\u4e00-\u9fff]")

_DA_ONES = ("", "en", "to", "tre", "fire", "fem", "seks", "syv", "otte", "ni")
_DA_TENS = {50: "halvtreds", 60: "tres", 70: "halvfjerds", 80: "firs", 90: "halvfems"}
_DA_HALF_HOURS = (
    "halv et", "halv to", "halv tre", "halv fire", "halv fem", "halv seks",
    "halv syv", "halv otte", "halv ni", "halv ti", "halv elleve", "halv tolv",
)
_DA_HOURS = ("et", "to", "tre", "fire", "fem", "seks", "syv", "otte", "ni", "ti", "elleve", "tolv")


def _da_vigesimal(n: int) -> str:
    t, o = (n // 10) * 10, n % 10
    base = _DA_TENS[t]
    return base if o == 0 else f"{_DA_ONES[o]}og{base}"


def _build_a1_hint(cat: str, src: str, tl: str) -> str:
    s_low = src.lower()
    if cat == "half_hour":
        for hw, hr in p19c.DANISH_WORD_TO_NUM.items():
            if hw.startswith("halv ") and re.search(rf"\b{re.escape(hw)}\b", s_low):
                bad = 1 if hr == 12 else hr + 1
                if tl == "中文":
                    return f"klokken {hw} = {hr}:30 / {hr}点半（不是{bad}点半）"
                return f"klokken {hw} = {hr}:30 (NOT {bad}:30)"
    hm = p19c._HUNDREDE_OG_RE.search(s_low)
    if hm:
        h_val = p19c._DA_HUNDRED_MAP.get(hm.group(1).lower(), 0)
        v_val = p19c.DANISH_WORD_TO_NUM.get(hm.group(2).lower(), 0)
        if h_val and v_val:
            tot = h_val * 100 + v_val
            return f"{hm.group(0)} = {tot}（保留精确数字 {tot}）"
    for vw, nv in p19c.DANISH_WORD_TO_NUM.items():
        if not vw.startswith("halv ") and re.search(rf"\b{re.escape(vw)}\b", s_low):
            return f"{vw} = {nv}（保留精确数字 {nv}）"
    qm = p19c._KVART_RE.search(s_low)
    if qm:
        q_dir, hr_tok = qm.group(1).lower(), qm.group(2).lower()
        hr = int(hr_tok) if hr_tok.isdigit() else p19c._DA_HOUR_WORD_TO_INT.get(hr_tok, 0)
        if hr:
            prev_h = 12 if hr == 1 else hr - 1
            if q_dir == "i":
                return f"kvart i {hr_tok} = {prev_h}:45（{prev_h}点45分 / 差一刻{hr}点，不是{hr}:15或{hr}:45）"
            return f"kvart over {hr_tok} = {hr}:15（{hr}点15分 / {hr}点一刻）"
    wm = p19c._UGE_SRC_RE.search(s_low)
    if wm:
        wk = wm.group(1)
        return f"uge {wk} = 第{wk}周 / Week {wk}"
    return "保留所有阿拉伯数字与丹麦克朗/DKK（勿译为瑞典或挪威克朗）"


def build_a1_num_clock_sources(decontam: m2.DecontaminationIndex) -> List[Dict[str, str]]:
    """Generate ~665 candidate A1 Danish survival sources (first 505 order/tl preserved for cache hit)."""
    rng = random.Random(20261231)
    cands: List[Tuple[str, str]] = []

    vig_templates = [
        ("vigesimal", "Der er {w} deltagere tilmeldt mødet i morgen."),
        ("vigesimal", "Prisen for billetten er {w} kroner ved indgangen."),
        ("vigesimal", "Min nabo fylder {w} år i næste uge."),
        ("vigesimal", "Turen fra stationen tager cirka {w} minutter."),
        ("vigesimal", "Der ligger {w} bøger på bordet i læsesalen."),
        ("vigesimal", "Vi har ventet i næsten {w} minutter på bussen."),
        ("vigesimal", "Huset har et areal på {w} kvadratmeter."),
        ("vigesimal", "Der er {w} pladser tilbage i salen."),
    ]
    for idx, n in enumerate(range(50, 100)):
        w = _da_vigesimal(n)
        for j in range(4):
            cat, tmpl = vig_templates[(idx + j) % len(vig_templates)]
            cands.append((cat, tmpl.format(w=w)))

    # Hundreds + vigesimal
    for h_da, tens_n in [("et hundrede", 54), ("to hundrede", 68), ("tre hundrede", 75), ("fire hundrede", 82), ("fem hundrede", 96)]:
        cands.append(("vigesimal", f"Afstanden mellem byerne er {h_da} og {_da_vigesimal(tens_n)} kilometer."))
        cands.append(("vigesimal", f"Der kom {h_da} og {_da_vigesimal(tens_n)} gæster til festen."))

    # All 12 half-hours
    hh_templates = [
        "Toget afgår klokken {hh} fra spor tre.",
        "Vi spiser middag klokken {hh} i kantinen.",
        "Klinikken åbner klokken {hh} på hverdage.",
        "Mødet begynder klokken {hh} i lokale tolv.",
        "Bussen kører mod centrum klokken {hh}.",
        "Husk at komme senest klokken {hh} i morgen.",
        "Færgen sejler klokken {hh} fra havnen.",
        "Biblioteket lukker klokken {hh} om fredagen.",
    ]
    for hh in _DA_HALF_HOURS:
        for tmpl in hh_templates:
            cands.append(("half_hour", tmpl.format(hh=hh)))

    # Quarter hours
    for hr in _DA_HOURS:
        cands.append(("quarter_hour", f"Vi ses kvart i {hr} foran hovedindgangen."))
        cands.append(("quarter_hour", f"Undervisningen starter kvart over {hr}."))
        cands.append(("quarter_hour", f"Apoteket lukker kvart i {hr} på lørdag."))
        cands.append(("quarter_hour", f"Bussen holder ved stoppestedet kvart over {hr}."))

    # Week numbers uge 1..52
    for wk in range(1, 53):
        if wk in (7, 14, 23, 38, 49):
            continue
        cands.append(("week_num", f"Projektet afsluttes i uge {wk} efter planen."))
        if wk % 2 == 0:
            cands.append(("week_num", f"Kontoret har ændrede åbningstider i uge {wk}."))

    # Currency kr. / kroner / DKK
    for amt in (25, 39, 45, 58, 65, 79, 85, 95, 110, 125, 149, 175, 199, 240, 290, 320, 395, 480, 550, 620, 750, 890, 995, 1250, 1495, 1800, 2200, 2750, 3200, 4500):
        cands.append(("currency", f"Regningen lyder på {amt} kr. inklusive moms."))
        cands.append(("currency", f"Det samlede beløb er {amt} kroner."))
        if amt >= 100:
            cands.append(("currency", f"Gebyr for levering udgør {amt} DKK."))

    rng.shuffle(cands)
    out: List[Dict[str, str]] = []
    seen: Set[str] = set()
    for i, (cat, src) in enumerate(cands):
        nk = m2.norm_key(src)
        if nk in seen or decontam.has_text_leak(src):
            continue
        seen.add(nk)
        tl = "英语" if (i % 4 == 0) else "中文"
        out.append({"category": cat, "src": src, "target_lang": tl, "hint": _build_a1_hint(cat, src, tl)})

    # Extra ~160 diverse candidates appended AFTER the first 505 so existing cache keys stay 100% intact
    extra_cands: List[Tuple[str, str]] = []
    for n in range(50, 100, 2):
        w = _da_vigesimal(n)
        extra_cands.append(("vigesimal", f"Der blev solgt {w} billetter til koncerten i går."))
        extra_cands.append(("vigesimal", f"Løbet er på {w} kilometer gennem skoven."))
    for hh in _DA_HALF_HOURS:
        extra_cands.append(("half_hour", f"Flyet lander klokken {hh} i terminal tre."))
        extra_cands.append(("half_hour", f"Vi lukker dørene klokken {hh} præcis."))
    for hr in _DA_HOURS[:8]:
        extra_cands.append(("quarter_hour", f"Foredraget begynder kvart i {hr} i store sal."))
        extra_cands.append(("quarter_hour", f"Lægen ringer tilbage kvart over {hr}."))
    for wk in range(3, 51, 3):
        if wk not in (7, 14, 23, 38, 49):
            extra_cands.append(("week_num", f"Vi planlægger eftersyn i uge {wk}."))
    for amt in (35, 68, 92, 135, 215, 360, 495, 680, 920, 1350, 2400, 3900):
        extra_cands.append(("currency", f"Abonnementet koster {amt} kr. om måneden."))
        extra_cands.append(("currency", f"Depositum udgør {amt} DKK ved indflytning."))

    rng_ext = random.Random(20261233)
    rng_ext.shuffle(extra_cands)
    for j, (cat, src) in enumerate(extra_cands[:165]):
        nk = m2.norm_key(src)
        if nk in seen or decontam.has_text_leak(src):
            continue
        seen.add(nk)
        tl = "英语" if (j % 4 == 0) else "中文"
        out.append({"category": cat, "src": src, "target_lang": tl, "hint": _build_a1_hint(cat, src, tl)})
    return out


def build_a2_menu_retail_sources(decontam: m2.DecontaminationIndex) -> List[Dict[str, str]]:
    """Generate ~400 Danish menu/supermarket/discount/VAT/pant sources (~35% multiline, 45 verified places)."""
    rng = random.Random(20261232)
    places_45 = [
        "Billund", "Bornholm", "Christianshavn", "Christiansborg", "Dragør",
        "Ebeltoft", "Faaborg", "Fanø", "Amagerbro", "Albertslund",
        "Ballerup", "Birkerød", "Bispebjerg", "Aabenraa", "Assens",
        "Brønshøj", "Rødovre", "Helsingør", "Køge", "Næstved",
        "Viborg", "Skagen", "Kolding", "Vejle", "Esbjerg",
        "Silkeborg", "Frederikshavn", "Herning", "Randers", "Nyhavn",
        "Dybbølsbro", "Kalundborg", "Holbæk", "Slagelse", "Korsør",
        "Ringsted", "Taastrup", "Tårnby", "Nørreport", "Kongens Nytorv",
        "Rådhuspladsen", "Middelfart", "Christiania", "Frederikssund", "Hillerød",
    ]
    place_zh_cands: List[str] = []
    place_en_cands: List[str] = []
    for idx, pl in enumerate(places_45):
        t6 = [
            f"Gårdbutik i {pl}\nFriske grøntsager og honning\nTilbud: 2 glas for 75 kr. inkl. moms.",
            f"Café ved {pl}\nDagens frokostplatte: 135 kr.\nKaffe ad libitum: 35 kr.\nPant tillægges drikkevarer.",
            f"Lokal markedshal i {pl}: Frisk fisk og skaldyr hver fredag fra 45 kr.",
            f"Bageriet nær {pl} giver 20% rabat på morgenbrød mellem 07 og 09.",
            f"Apoteket på {pl} har åbent til klokken 18:00 på hverdage.",
            f"Supermarkedet ved {pl} tilbyder gratis pantaflevering og 25% moms inkluderet i alle priser.",
        ]
        for j, s in enumerate(t6):
            if (idx * 6 + j) % 6 == 0:
                place_en_cands.append(s)
            else:
                place_zh_cands.append(s)

    general_cands: List[str] = [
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
    ]
    groceries = [
        ("rugbrød", "800 g", 18), ("havregryn", "1 kg", 14), ("skummetmælk", "1 liter", 12),
        ("piskefløde", "500 ml", 22), ("æblejuice", "1 liter", 19), ("olivenolie", "750 ml", 55),
        ("tomatsuppe", "400 g", 17), ("laksefilet", "300 g", 48), ("kyllingelår", "600 g", 39),
        ("kartofler", "2 kg", 20), ("gulerødder", "1 kg", 13), ("æbler", "1,5 kg", 24),
        ("chokolade", "200 g", 26), ("tebreve", "50 stk.", 29), ("kaffebønner", "500 g", 64),
        ("yoghurt", "1 liter", 21), ("smørbar", "250 g", 16), ("osteskiver", "300 g", 31),
        ("frikadeller", "400 g", 34), ("leverpostej", "350 g", 23),
    ]
    for prod, wt, pr in groceries:
        general_cands.append(f"Tilbud i denne uge: Dansk {prod} ({wt}) til kun {pr} kr. inkl. moms.")
        general_cands.append(f"Spar 20% på {prod} ({wt}) ved køb af mindst to pakker.")
        general_cands.append(f"Nettovægt: {wt} {prod}. Opbevares tørt og køligt.")

    dishes = [
        ("Stjerneskud", 145), ("Pariserbøf", 139), ("Hakkebøf med bløde løg", 125),
        ("Karbonader med stuvede ærter", 119), ("Tarteletter med høns i asparges", 98),
        ("Fiskefrikadeller med remoulade", 109), ("Æggekage med bacon og purløg", 115),
        ("Boller i karry med ris", 105), ("Mørbradgryde med kartoffelmos", 132),
        ("Koldskål med kammerjunkere", 55), ("Æblekage med flødeskum", 59),
        ("Kanelsnegl og filterkaffe", 45),
    ]
    for dish, pr in dishes:
        general_cands.append(f"Dagens menu: {dish} serveres fra kl. 12 til {pr} kr.")
        general_cands.append(f"Takeaway: {dish} pakket klar til afhentning, {pr} kr. inkl. emballage.")

    # Extra multiline general blocks (~18) to keep overall pool ~35% multiline
    for idx_m, (dish, pr) in enumerate(dishes):
        general_cands.append(f"DAGENS TILBUD\n{dish}: {pr} kr.\nInkl. 25% moms og emballage.")

    rng.shuffle(place_zh_cands)
    rng.shuffle(place_en_cands)
    rng.shuffle(general_cands)

    # Order place-containing DA->ZH BEFORE general DA->ZH so ~200 B_glossary_aligned rows are selected first
    ordered: List[Tuple[str, str]] = []
    for s in place_zh_cands:
        ordered.append((s, "中文"))
    for s in place_en_cands:
        ordered.append((s, "英语"))
    for i, s in enumerate(general_cands):
        ordered.append((s, "英语" if (i % 3 == 0) else "中文"))

    out: List[Dict[str, str]] = []
    seen: Set[str] = set()
    for src, tl in ordered:
        nk = m2.norm_key(src)
        if nk in seen or decontam.has_text_leak(src):
            continue
        seen.add(nk)
        out.append({"src": src, "target_lang": tl})
    return out


def build_a3_zh2da_survival_sources(decontam: m2.DecontaminationIndex) -> List[str]:
    """Generate ~520 polite Chinese->Danish daily/transit/hospital/pharmacy/museum queries with Danish places."""
    places = [
        "Aarhus Hovedbanegård", "Københavns Lufthavn", "Den Gamle By", "Rigshospitalet",
        "Nyhavn", "Christiansborg", "Odense Banegård", "Aalborg Sygehus",
        "Roskilde Domkirke", "Kronborg Slot", "Amalienborg", "Tivoli",
        "Nørreport Station", "Vesterport Station", "Valby Station", "Lyngby Storcenter",
        "Rødovre Centrum", "Frederiksberg Have", "Kastrup", "Helsingør Havn",
    ]
    templates = [
        "请问去{pl}怎么走？",
        "请问从这里到{pl}坐几路公交车？",
        "我想买一张去{pl}的单程火车票。",
        "请问下一班开往{pl}的列车几点发车？",
        "打扰一下，{pl}今天几点关门？",
        "请问{pl}的入口在哪里？",
        "请问在{pl}附近有药店吗？",
        "可以帮我叫一辆去{pl}的出租车吗？",
        "请问去{pl}需要换乘吗？",
        "我想预约明天去{pl}参观的门票。",
        "请问{pl}的急诊室在几楼？",
        "请问这里离{pl}走路大概需要多少分钟？",
        "我在{pl}丢了背包，请问失物招领处在哪里？",
        "请问{pl}里面可以刷信用卡付款吗？",
        "请问去{pl}的机场大巴在哪里乘车？",
    ]
    general_queries = [
        "请问洗手间在哪里？",
        "请给我一杯温水，谢谢。",
        "请问这趟火车到中央车站吗？",
        "我对花生和海鲜过敏。",
        "请问可以开一张带税号的发票吗？",
        "请问这个药品一天吃几次，每次几片？",
        "我发烧并且咳嗽两天了，想看医生。",
        "请问这里可以用现金支付吗？",
        "请帮我把这些打包带走，谢谢。",
        "请问超市的退瓶机在哪里？",
        "请问明天上午九点有空余的预约时间吗？",
        "我想办理一张交通卡，请问怎么充值？",
        "请问这个博物馆有中文语音导览吗？",
        "请说慢一点，我不太明白丹麦语。",
        "请问行李寄存处最晚营业到几点？",
        "我想退掉这件商品，这是我的小票。",
        "请问这道菜里面有猪肉或牛肉吗？",
        "请问哪里可以买到电话卡？",
        "我的手机没电了，请问这里可以充电吗？",
        "谢谢您的帮助，祝您今天愉快！",
    ]
    # Add numbered/varied polite queries so we easily have >= 500 unique Chinese queries
    cands: List[str] = list(general_queries)
    for pl in places:
        for t in templates:
            cands.append(t.format(pl=pl))
    for i in range(1, 360):
        pl = places[i % len(places)]
        hr = 7 + (i % 13)
        day = ("今天", "明天", "后天", "周六", "周日", "周一", "周三")[i % 7]
        act = (
            f"请问{day}上午{hr}点半从{pl}出发的班车还有空座吗？",
            f"我想查询{day}{hr}点整在{pl}举行的导览活动。",
            f"请问{pl}附近有没有{day}营业到{hr + 8}点的超市？",
            f"麻烦问一下，{day}在{pl}挂号看病需要提前预约吗？",
            f"请问去{pl}的地铁{i % 4 + 1}号线{day}正常运行吗？",
            f"我在{pl}买了{i % 9 + 2}张票，请问{day}{hr}点能退改吗？",
            f"请问{day}去{pl}的渡轮{hr}点{10 + (i % 40)}分准时开船吗？",
        )[i % 7]
        cands.append(act)

    out: List[str] = []
    seen: Set[str] = set()
    for s in cands:
        nk = m2.norm_key(s)
        if nk in seen or decontam.has_text_leak(s):
            continue
        seen.add(nk)
        out.append(s)
    return out


def extract_flores_da_en_from_tar(
    tar_path: Path,
    decontam: m2.DecontaminationIndex,
) -> List[Tuple[str, str]]:
    """Extract line-aligned DA<->EN human pairs from flores200_dataset.tar.gz or flores101_dataset.tar.gz."""
    by_name: Dict[str, List[str]] = {}
    with tarfile.open(str(tar_path), "r:gz") as tf:
        for mem in tf.getmembers():
            if not mem.isfile():
                continue
            bname = Path(mem.name).name
            if bname in ("dan_Latn.dev", "eng_Latn.dev", "dan_Latn.devtest", "eng_Latn.devtest",
                         "dan.dev", "eng.dev", "dan.devtest", "eng.devtest"):
                fobj = tf.extractfile(mem)
                if fobj is not None:
                    by_name[bname] = [ln.strip() for ln in fobj.read().decode("utf-8").splitlines()]

    pairs: List[Tuple[str, str]] = []
    for da_k, en_k in (
        ("dan_Latn.dev", "eng_Latn.dev"),
        ("dan_Latn.devtest", "eng_Latn.devtest"),
        ("dan.dev", "eng.dev"),
        ("dan.devtest", "eng.devtest"),
    ):
        if da_k in by_name and en_k in by_name:
            da_lines, en_lines = by_name[da_k], by_name[en_k]
            for da_s, en_s in zip(da_lines, en_lines):
                if not da_s or not en_s:
                    continue
                if decontam.has_text_leak(da_s) or decontam.has_text_leak(en_s):
                    continue
                pairs.append((da_s, en_s))
    return pairs


def _download_flores_da_en(work_dir: Path, decontam: m2.DecontaminationIndex) -> List[Tuple[str, str]]:
    flores_dir = work_dir / "flores_human"
    flores_dir.mkdir(parents=True, exist_ok=True)
    for url, fname in (
        (FLORES200_TAR_URL, "flores200_dataset.tar.gz"),
        (FLORES101_TAR_URL, "flores101_dataset.tar.gz"),
    ):
        tar_p = flores_dir / fname
        try:
            if not tar_p.is_file() or tar_p.stat().st_size < 1_000_000:
                print(f"[M2.3 FLORES] Downloading {url} ...", flush=True)
                tmp_p = tar_p.with_suffix(".gz.tmp")
                urllib.request.urlretrieve(url, str(tmp_p))
                tmp_p.replace(tar_p)
            pairs = extract_flores_da_en_from_tar(tar_p, decontam)
            if pairs:
                print(f"[M2.3 FLORES] Extracted {len(pairs)} clean human DA->EN pairs from {fname}", flush=True)
                return pairs
        except Exception as exc:
            print(f"[M2.3 FLORES WARN] Failed {fname}: {exc}", flush=True)
    return []


def _evict_hf_cache_dir(model_id: str) -> None:
    slug = "models--" + model_id.replace("/", "--")
    hub_dir = Path.home() / ".cache" / "huggingface" / "hub" / slug
    if hub_dir.is_dir():
        shutil.rmtree(hub_dir, ignore_errors=True)
        print(f"[M2.3 EVICT] Removed HF cache: {hub_dir}", flush=True)


def _serial_transformers_translate(
    *,
    model_id: str,
    items: Sequence[Dict[str, Any]],
    cache_path: Path,
    batch_size: int = 16,
    max_new_tokens: int = 384,
) -> Dict[str, str]:
    """Serial native `transformers` BF16 batch inference with persistent JSONL cache."""
    cached: Dict[str, str] = {}
    if cache_path.is_file():
        for r in m2.load_jsonl_safe(cache_path):
            cached[str(r["cache_key"])] = str(r["output"])

    todo = [it for it in items if str(it["cache_key"]) not in cached]
    if not todo:
        print(f"[M2.3 CACHE HIT] All {len(items)} items cached in {cache_path.name}", flush=True)
        return cached

    import torch
    from transformers import AutoModelForCausalLM, AutoTokenizer

    print(f"[M2.3 TEACHER] Loading {model_id} for {len(todo)} items...", flush=True)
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

        # Periodic incremental flush
        if len(new_rows) >= 64 or (b0 + batch_size) >= len(todo):
            all_rows = [{"cache_key": k, "output": v} for k, v in cached.items()]
            m2.atomic_write_jsonl(cache_path, all_rows, write_sha256=True)
            new_rows.clear()

    del model, tokenizer
    gc.collect()
    torch.cuda.empty_cache()
    _evict_hf_cache_dir(model_id)
    return cached


def _build_comprehensive_decontam(
    *,
    repo_root: Path,
    p19_dir: Path,
    p18_dir: Path,
    p16_dir: Path,
    p82_dir: Path,
    p15_dir: Path,
) -> m2.DecontaminationIndex:
    decontam = m2.load_all_eval_decontam_index(
        repo_root=repo_root,
        p18_dir=p18_dir,
        p16_dir=p16_dir,
        p82_dir=p82_dir,
        p15_dir=p15_dir,
    )
    extra_files = [
        p82_dir / "p8_2_holdout_160.json",
        p82_dir / "p8_2_eval_clean_pure.jsonl",
        p82_dir / "p8_2_eval_p11_aligned.jsonl",
        p15_dir / "a100_p15_eval_p12_wild.jsonl",
        p18_dir / "p16_wild_real_150.jsonl",
        p18_dir / "p16_wild_dev_17.jsonl",
        repo_root / "p19_eval_sets" / "p19_num_clock_probe.jsonl",
        repo_root / "p19_eval_sets" / "p19_floor_probe.jsonl",
        repo_root / "p19_eval_sets" / "p19_glossary_eval_100.json",
        p19_dir / "p19_internal_val_multiline.jsonl",
        p19_dir / "p19_eval_zh2da_flores.jsonl",
        p19_dir / "p19_internal_val_clean_50.jsonl",
    ]
    for fp in extra_files:
        if not fp.is_file():
            continue
        rows = json.loads(fp.read_text(encoding="utf-8")) if fp.suffix == ".json" else m2.load_jsonl_safe(fp)
        for r in rows:
            if isinstance(r, Mapping):
                for k in ("noisy_src", "clean_src", "src", "gold_translation", "target", "ref"):
                    v = str(r.get(k) or "").strip()
                    if v:
                        decontam.add_text(v)

    seen_p = p82_dir / "p8_2_baseline_seen_keys.json"
    if seen_p.is_file():
        sk = json.loads(seen_p.read_text(encoding="utf-8"))
        for k in (sk.keys() if isinstance(sk, Mapping) else sk):
            decontam.add_text(str(k))

    # Cross-reference stage_c1 clean_src for val_ml sample_ids
    val_ml_p = p19_dir / "p19_internal_val_multiline.jsonl"
    if val_ml_p.is_file():
        sids = {str(r.get("sample_id") or "") for r in m2.load_jsonl_safe(val_ml_p) if r.get("sample_id")}
        for cname in ("c1_asr_onpolicy_candidates.jsonl", "c1_ocr_onpolicy_candidates.jsonl"):
            cp = p19_dir / "stage_c1" / cname
            if cp.is_file():
                for r in m2.load_jsonl_safe(cp):
                    if str(r.get("sample_id") or "") in sids:
                        for k in ("clean_src", "noisy_src"):
                            v = str(r.get(k) or "").strip()
                            if v:
                                decontam.add_text(v)
    return decontam


def patch_danish_survival_and_en(args: argparse.Namespace) -> Dict[str, Any]:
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

    train_mix_path = p19_dir / "p19_train_mix.jsonl"
    arch_dir = p19_dir / "stage_c2" / "archive_m2_2b"
    arch_path = arch_dir / "p19_train_mix.m2_2b.jsonl"
    if not arch_path.is_file():
        arch_dir.mkdir(parents=True, exist_ok=True)
        shutil.copy2(train_mix_path, arch_path)
        m2.write_sha256_sidecar(arch_path)
    else:
        if not m2.verify_sha256_sidecar(arch_path):
            raise RuntimeError(f"Corrupt archive sidecar: {arch_path}")

    base_rows = m2.load_jsonl_safe(arch_path)
    decontam = _build_comprehensive_decontam(
        repo_root=repo_root, p19_dir=p19_dir, p18_dir=p18_dir, p16_dir=p16_dir, p82_dir=p82_dir, p15_dir=p15_dir
    )
    existing_nks = {(m2.norm_key(str(r["src"])), str(r["target_lang"])) for r in base_rows}

    a1_cands = build_a1_num_clock_sources(decontam)
    a2_cands = build_a2_menu_retail_sources(decontam)
    a3_cands = build_a3_zh2da_survival_sources(decontam)
    flores_pairs = _download_flores_da_en(work_dir, decontam)

    def _val_basic(s: str, h: str, tl: str) -> bool:
        return bool(str(h or "").strip()) and not m2.has_degenerate_repetition(h)

    c23_dir = p19_dir / "stage_c2_3"
    c23_dir.mkdir(parents=True, exist_ok=True)
    qwen_cache_path = c23_dir / "qwen_da2zh_cache.jsonl"
    gemma_cache_path = c23_dir / "gemma_en_zh2da_cache.jsonl"
    pre_qwen = {str(r["cache_key"]): str(r["output"]) for r in m2.load_jsonl_safe(qwen_cache_path)} if qwen_cache_path.is_file() else {}
    pre_gemma = {str(r["cache_key"]): str(r["output"]) for r in m2.load_jsonl_safe(gemma_cache_path)} if gemma_cache_path.is_file() else {}

    # Prepare teacher jobs (reusing valid A1 cache & pre-computing A2 exonyms)
    qwen_jobs: List[Dict[str, Any]] = []
    gemma_jobs: List[Dict[str, Any]] = []
    a1_cache_reused = 0
    a1_cal_retried = 0

    for idx, it in enumerate(a1_cands):
        tl = it["target_lang"]
        orig_ck = f"a1_{tl}_{m2.norm_key(it['src'])[:40]}_{idx}"
        pre_map = pre_qwen if tl == "中文" else pre_gemma
        cached_tgt = pre_map.get(orig_ck, "")
        if cached_tgt and _val_basic(it["src"], cached_tgt, tl) and p19c.verify_num_clock_translation(it["src"], cached_tgt, tl, category=it["category"]):
            it["_resolved_ck"] = orig_ck
            a1_cache_reused += 1
        else:
            cal_ck = f"a1_cal_{tl}_{m2.norm_key(it['src'])[:40]}_{idx}"
            it["_resolved_ck"] = cal_ck
            a1_cal_retried += 1
            tp = mtf.build_hymt3_prompt(it["src"], tl, []) + f"\n\n[校准提示：{it['hint']}。只输出最终译文，保留准确数值/时间，不要解释。]"
            job = {"cache_key": cal_ck, "teacher_prompt": tp, **it}
            if tl == "中文":
                qwen_jobs.append(job)
            else:
                gemma_jobs.append(job)

    lex_conn_pre = sqlite3.connect(f"file:{lexicon_db.resolve()}?mode=ro", uri=True)
    try:
        with p19c.open_sqlite_exonym_lookup(core_db) as exo_lookup:
            for idx, it in enumerate(a2_cands):
                tl = it["target_lang"]
                ck = f"a2_v2_{tl}_{m2.norm_key(it['src'])[:40]}_{idx}"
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
        ck = f"a3_da_{m2.norm_key(src)[:40]}_{idx}"
        tp = f"Translate the following Chinese sentence into natural, polite Danish. Output ONLY the Danish translation:\n\n{src}"
        gemma_jobs.append({"cache_key": ck, "teacher_prompt": tp, "src": src, "target_lang": "丹麦语"})

    # Top up B (DA->EN) from decontaminated a100_p15_noisy_sources.jsonl if human FLORES < 880
    fleurs_topup_cands: List[str] = []
    if len(flores_pairs) < 880:
        p11_eval = m2.load_jsonl_safe(p15_dir / "a100_p15_eval_p11_coral.jsonl")
        max_fl = max(
            int(m.group(1))
            for r in p11_eval
            for m in [re.match(r"speech_(\d+)_", str(r.get("sample_id") or ""))]
            if m and "fleurs" in str(r.get("source") or "").lower()
        )
        seen_topup: Set[str] = set()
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
            if nk_s in seen_topup or decontam.has_text_leak(s) or (nk_s, "英语") in existing_nks:
                continue
            seen_topup.add(nk_s)
            fleurs_topup_cands.append(s)
            if len(fleurs_topup_cands) >= (980 - len(flores_pairs)):
                break
        for idx, s in enumerate(fleurs_topup_cands):
            ck = f"b_fleurs_{idx}_{m2.norm_key(s)[:32]}"
            tp = mtf.build_hymt3_prompt(s, "英语", [])
            gemma_jobs.append({"cache_key": ck, "teacher_prompt": tp, "src": s, "target_lang": "英语"})

    qwen_out = _serial_transformers_translate(
        model_id=QWEN_MODEL_ID, items=qwen_jobs, cache_path=qwen_cache_path
    )
    gemma_out = _serial_transformers_translate(
        model_id=GEMMA_MODEL_ID, items=gemma_jobs, cache_path=gemma_cache_path
    )

    tok_dir = work_dir / "hy_mt3_1p8b_base"
    if not tok_dir.is_dir():
        tok_dir = Path("/content/dkapp_p18_work/hy_mt3_1p8b_base")
    tokenizer = AutoTokenizer.from_pretrained(str(tok_dir))
    utc_now = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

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
        prompt = mtf.build_hymt3_prompt(src, tl, [list(x) for x in gl])
        p_ids = [HY_BOS_ID, HY_USER_ID] + tokenizer.encode(prompt, add_special_tokens=False) + [HY_ASSISTANT_ID]
        t_ids = tokenizer.encode(tgt, add_special_tokens=False) + [HY_EOS_ID]
        seq_len = len(p_ids) + len(t_ids)
        if seq_len > 1024 or len(t_ids) < 2:
            return None
        existing_nks.add(nk)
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

    added_a1: List[Dict[str, Any]] = []
    a1_zh_cnt, a1_en_cnt = 0, 0
    for idx, it in enumerate(a1_cands):
        tl = it["target_lang"]
        if tl == "中文" and a1_zh_cnt >= 380:
            continue
        if tl == "英语" and a1_en_cnt >= 120:
            continue
        ck = it["_resolved_ck"]
        tgt = (qwen_out if tl == "中文" else gemma_out).get(ck, "")
        if not p19c.verify_num_clock_translation(it["src"], tgt, tl, category=it["category"]):
            continue
        gm = QWEN_MODEL_ID if tl == "中文" else GEMMA_MODEL_ID
        rec = _finalize_rec(
            module="D1_clean_flores_multidir", src=it["src"], tgt=tgt, tl=tl, gl=[],
            source="p19_2_survival_num_clock", gen_model=gm, channel="clean",
            ftrace="a1_num_clock+verify_num_clock+p19_rule_pass+decontam",
        )
        if rec is not None:
            added_a1.append(rec)
            if tl == "中文":
                a1_zh_cnt += 1
            else:
                a1_en_cnt += 1

    added_a2: List[Dict[str, Any]] = []
    a2_zh_cnt, a2_en_cnt, b_gl_cnt = 0, 0, 0
    for idx, it in enumerate(a2_cands):
        tl = it["target_lang"]
        if tl == "中文" and a2_zh_cnt >= 220:
            continue
        if tl == "英语" and a2_en_cnt >= 80:
            continue
        ck = it["_cache_key"]
        tgt = (qwen_out if tl == "中文" else gemma_out).get(ck, "")
        if not tgt or _ANTI_SEK_NOK_RE.search(tgt):
            continue
        eff_gl: List[List[str]] = list(it.get("_eff_gl") or [])
        mod_name = "C_multiline_clean" if "\n" in it["src"] else "D1_clean_flores_multidir"
        if tl == "中文" and eff_gl:
            if not all(x[1] in tgt for x in eff_gl):
                continue
            if b_gl_cnt < 215:
                mod_name = "B_glossary_aligned"
        gm = QWEN_MODEL_ID if tl == "中文" else GEMMA_MODEL_ID
        rec = _finalize_rec(
            module=mod_name, src=it["src"], tgt=tgt, tl=tl, gl=eff_gl,
            source="p19_2_survival_menu_retail", gen_model=gm, channel="clean",
            ftrace="a2_menu_retail+anti_sek_nok+p19_rule_pass+decontam",
        )
        if rec is not None:
            added_a2.append(rec)
            if mod_name == "B_glossary_aligned":
                b_gl_cnt += 1
            if tl == "中文":
                a2_zh_cnt += 1
            else:
                a2_en_cnt += 1

    added_a3: List[Dict[str, Any]] = []
    for idx, src in enumerate(a3_cands):
        if len(added_a3) >= 450:
            break
        ck = f"a3_da_{m2.norm_key(src)[:40]}_{idx}"
        tgt = gemma_out.get(ck, "")
        if not _DA_SCRIPT_RE.search(tgt) or len(_CJK_RE.findall(tgt)) > 0:
            continue
        rec = _finalize_rec(
            module="D1_clean_flores_multidir", src=src, tgt=tgt, tl="丹麦语", gl=[],
            source="p19_2_survival_zh2da", gen_model=GEMMA_MODEL_ID, channel="clean",
            ftrace="a3_zh2da+da_script+p19_rule_pass+decontam",
        )
        if rec is not None:
            added_a3.append(rec)

    added_b: List[Dict[str, Any]] = []
    for da_s, en_s in flores_pairs:
        if len(added_b) >= 880:
            break
        rec = _finalize_rec(
            module="D1_clean_flores_multidir", src=da_s, tgt=en_s, tl="英语", gl=[],
            source="p19_2_flores_human_da2en", gen_model="human_flores", channel="clean",
            ftrace="flores_human+p19_rule_pass+decontam",
        )
        if rec is not None:
            added_b.append(rec)
    if len(added_b) < 880:
        for idx, s in enumerate(fleurs_topup_cands):
            if len(added_b) >= 880:
                break
            ck = f"b_fleurs_{idx}_{m2.norm_key(s)[:32]}"
            tgt = gemma_out.get(ck, "")
            rec = _finalize_rec(
                module="D1_clean_flores_multidir", src=s, tgt=tgt, tl="英语", gl=[],
                source="p19_2_fleurs_gemma_da2en", gen_model=GEMMA_MODEL_ID, channel="clean",
                ftrace="fleurs_gemma_topup+p19_rule_pass+decontam",
            )
            if rec is not None:
                added_b.append(rec)

    rows = base_rows + added_a1 + added_a2 + added_a3 + added_b

    # Hard assertions
    n_tot = len(rows)
    mod_counts = Counter(r["module"] for r in rows)
    ml_cnt = sum(1 for r in rows if r.get("is_multiline"))
    ml_ratio = ml_cnt / float(n_tot)
    a_ratio = mod_counts["A_lexicon_bilingual"] / float(n_tot)
    b_ratio = mod_counts["B_glossary_aligned"] / float(n_tot)
    da2en_cnt = sum(1 for r in rows if r.get("target_lang") in ("English", "英语"))
    da2en_share = da2en_cnt / float(n_tot)

    assert 14000 <= n_tot <= 14500, f"Total rows {n_tot} outside [14000, 14500]"
    assert a_ratio <= 0.40, f"A_lexicon_bilingual {a_ratio:.4f} > 0.40"
    assert b_ratio >= 0.14, f"B_glossary_aligned {b_ratio:.4f} < 0.14"
    c_ocr_ratio = mod_counts["C_real_ocr_onpolicy"] / float(n_tot)
    assert 0.15 <= c_ocr_ratio <= 0.20, f"C_real_ocr_onpolicy {c_ocr_ratio:.4f} outside [0.15, 0.20]"
    assert 0.26 <= ml_ratio <= 0.35, f"Multiline ratio {ml_ratio:.4f} outside [0.26, 0.35]"
    assert da2en_share >= 0.185, f"da2en_share {da2en_share:.4f} < 0.185"
    assert max(int(r["seq_len_tokens"]) for r in rows) <= 1024, "seq_len_tokens > 1024"

    leaks = sum(1 for r in rows if decontam.has_text_leak(str(r["src"])) or decontam.has_text_leak(str(r["target"])))
    assert leaks == 0, f"Found {leaks} leaks!"
    assert not any("clean_opus_" in str(r.get("source") or "") for r in rows), "Forbidden clean_opus_ source!"
    for r in rows:
        for fld in m2.REQUIRED_PROVENANCE_FIELDS:
            assert r.get(fld), f"Missing provenance {fld}"
        gm = str(r["generator_model"]).lower()
        assert "gemini" not in gm and "hy-mt" not in gm and "mbr" not in gm, f"Forbidden generator_model {gm}"

    train_sha = m2.atomic_write_jsonl(train_mix_path, rows, write_sha256=True)

    # Human audit 50
    audit_50 = (
        added_a1[:10] + added_a2[:10] + added_a3[:10] + added_b[:10]
        + [r for r in rows if r["module"] == "C_real_ocr_onpolicy"][:10]
    )
    audit50_sha = m2.atomic_write_jsonl(p19_dir / "p19_m2_3_human_audit_50.jsonl", audit_50[:50], write_sha256=True)

    audit = {
        "total_train_rows": n_tot,
        "p19_train_mix_sha256": train_sha,
        "p19_m2_3_human_audit_50_sha256": audit50_sha,
        "module_counts": dict(mod_counts),
        "module_shares": {k: round(v / float(n_tot), 4) for k, v in mod_counts.items()},
        "multiline_rows": ml_cnt,
        "multiline_share": round(ml_ratio, 4),
        "da2en_rows": da2en_cnt,
        "da2en_share": round(da2en_share, 4),
        "added_counts": {
            "A1_num_clock": len(added_a1),
            "A2_menu_retail": len(added_a2),
            "A3_zh2da": len(added_a3),
            "B_flores_da2en": len(added_b),
        },
        "a1_breakdown": {
            "zh": a1_zh_cnt,
            "en": a1_en_cnt,
            "cache_reused": a1_cache_reused,
            "cal_retried": a1_cal_retried,
        },
        "b_gl_added": b_gl_cnt,
        "zero_eval_leakage_verified": True,
        "zero_opus_gemini_hymt_mbr_verified": True,
        "seed_grid_4d_summary": m2.build_seed_grid_summary(rows),
    }
    m2.atomic_write_json(p19_dir / "p19_m2_3_retention_and_grid_audit.json", audit, write_sha256=True)
    md = [
        "# DKApp P19.2 M2.3 丹麦生存 + 英文补丁审计报告\n",
        f"- **总训练样本数**：`{n_tot}` | **SHA-256**：`{train_sha}`",
        f"- **DA->EN 占比**：`{da2en_cnt} / {n_tot} ({da2en_share*100:.2f}%)`",
        f"- **多行占比**：`{ml_cnt} / {n_tot} ({ml_ratio*100:.2f}%)` | **B_glossary 占比**：`{b_ratio*100:.2f}%`",
        f"- **新增明细**：A1=`{len(added_a1)}`, A2=`{len(added_a2)}`, A3=`{len(added_a3)}`, B=`{len(added_b)}`\n",
    ]
    m2.atomic_write_bytes(p19_dir / "p19_m2_3_retention_and_grid_audit.md", ("\n".join(md)).encode("utf-8"), write_sha256=True)
    print(f"[M2.3 DONE] total={n_tot} sha={train_sha}", flush=True)
    return audit


def main(argv: Optional[Sequence[str]] = None) -> int:
    ap = argparse.ArgumentParser(description="P19.2 M2.3 Danish Survival & EN Patch")
    ap.add_argument("--repo-root", default="/content/DKApp")
    ap.add_argument("--p19-dir", default="/content/drive/MyDrive/dkapp_p19_surgical")
    ap.add_argument("--p16-dir", default="/content/drive/MyDrive/dkapp_p16_ocr_real")
    ap.add_argument("--p18-dir", default="/content/drive/MyDrive/dkapp_p18_surgical")
    ap.add_argument("--p82-dir", default="/content/drive/MyDrive/dkapp_p8_2_surgical")
    ap.add_argument("--p15-dir", default="/content/drive/MyDrive/dkapp_p14_p15_sync")
    ap.add_argument("--work-dir", default="/content/p19_work")
    args = ap.parse_args(argv)
    patch_danish_survival_and_en(args)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
