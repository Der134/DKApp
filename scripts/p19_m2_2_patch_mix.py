#!/usr/bin/env python3
"""
DKApp P19 M2.2 — Pure-Python Incremental Patcher for `p19_train_mix.jsonl` (No vLLM / Qwen-27B):
  1. Verifies pinned assets and idempotently archives M2.1 `p19_train_mix.jsonl` before patching.
  2. Builds zero-leak `DecontaminationIndex` including `val_asr_zh` `clean_src` (via stage_c1 cross-ref).
  3. Drops any leaked rows and repetitive `p19_euro_floor_curated_v2` ("og laboratoriet på 3. sal.") rows.
  4. Generates ~160 deterministic `floor_v3` pairs across 10 categories with 0 exonyms,
     0 `p19_floor_probe.jsonl` 5-gram overlap, 100% `p19_rule_pass`, and `seq_len_tokens <= 1024`.
  5. Rebalances `A_lexicon_bilingual` single-line unweighted rows if needed, runs hard assertions,
     and atomically writes `p19_train_mix.jsonl`, `p19_m2_retention_and_grid_audit.{json,md}`,
     and `p19_m2_human_audit_50.jsonl` (+ `.sha256` sidecars). Never touches validation JSONLs.
"""

from __future__ import annotations

import argparse
import datetime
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
import p19_m2_common as m2  # noqa: E402

HY_BOS_ID = 120000
HY_USER_ID = 120006
HY_ASSISTANT_ID = 120007
HY_EOS_ID = 120020

EXPECTED_M2_1_SHA256 = "758519215c711490897a91e0d43dc017375ef0b0acaed4e46cd393745de2bffe"
_WORD_TOK_RE = re.compile(r"[0-9a-zæøåäöü]+", re.IGNORECASE)


def _word_5grams_and_keys(text: str) -> Tuple[Set[Tuple[str, ...]], Optional[Tuple[str, ...]]]:
    toks = [t.lower() for t in _WORD_TOK_RE.findall(str(text or ""))]
    if len(toks) < 5:
        return set(), tuple(toks) if toks else None
    grams = {tuple(toks[i : i + 5]) for i in range(len(toks) - 4)}
    return grams, None


def generate_deterministic_floor_v3_pairs(
    decontam: m2.DecontaminationIndex,
    floor_probe_rows: Sequence[Mapping[str, Any]],
    *,
    limit: int = 160,
) -> List[Dict[str, Any]]:
    """Generate ~160 deterministic DA->ZH floor pairs across 10 categories with 0 probe overlap."""
    probe_5grams: Set[Tuple[str, ...]] = set()
    probe_short_keys: Set[Tuple[str, ...]] = set()
    for row in floor_probe_rows:
        g, sk = _word_5grams_and_keys(str(row.get("src") or ""))
        probe_5grams.update(g)
        if sk is not None:
            probe_short_keys.add(sk)

    # 10 categories x 16 pairs = 160 pairs (102 single-line + 58 multiline).
    # Only generic Danish street names (Birkevej, Skovvej, Møllevej, Parkvej, Lindevej, Søvej, Engvej, Bakkevej)
    # or no street names are used so zero exonyms match.
    raw_specs: List[Tuple[str, str, str, str, str]] = [
        # --- 1. bare_1_sal (12 single + 4 multi = 16) ---
        ("bare_1_sal", "Optikeren ligger på 1. sal.", "眼镜店位于2楼。", r"2\s*(?:楼|层)", r"1\s*(?:楼|层)"),
        ("bare_1_sal", "Klinikken på Birkevej 12 ligger på 1. sal.", "桦树路12号的诊所位于2楼。", r"2\s*(?:楼|层)", r"1\s*(?:楼|层)"),
        ("bare_1_sal", "Venteværelset finder du på 1. sal.", "候诊室在2楼。", r"2\s*(?:楼|层)", r"1\s*(?:楼|层)"),
        ("bare_1_sal", "Bogholderiet er flyttet op på 1. sal.", "财务部已搬到2楼。", r"2\s*(?:楼|层)", r"1\s*(?:楼|层)"),
        ("bare_1_sal", "Du kan aflevere nøglerne på 1. sal.", "您可以在2楼归还钥匙。", r"2\s*(?:楼|层)", r"1\s*(?:楼|层)"),
        ("bare_1_sal", "Gæstetoilettet ligger lige til højre på 1. sal.", "客用洗手间就在2楼右侧。", r"2\s*(?:楼|层)", r"1\s*(?:楼|层)"),
        ("bare_1_sal", "Tegnestuen på Skovvej 8 holder til på 1. sal.", "森林路8号的设计室设在2楼。", r"2\s*(?:楼|层)", r"1\s*(?:楼|层)"),
        ("bare_1_sal", "Udstillingen om lokalhistorie vises på 1. sal.", "地方历史展览在2楼展出。", r"2\s*(?:楼|层)", r"1\s*(?:楼|层)"),
        ("bare_1_sal", "Musiklokalet befinder sig på 1. sal.", "音乐教室位于2楼。", r"2\s*(?:楼|层)", r"1\s*(?:楼|层)"),
        ("bare_1_sal", "Receptionen for kursister ligger på 1. sal.", "学员接待处位于2楼。", r"2\s*(?:楼|层)", r"1\s*(?:楼|层)"),
        ("bare_1_sal", "Den ledige lejlighed på Møllevej 4 ligger på 1. sal.", "磨坊路4号的空置公寓位于2楼。", r"2\s*(?:楼|层)", r"1\s*(?:楼|层)"),
        ("bare_1_sal", "Patientregistreringen sker på 1. sal.", "患者登记在2楼办理。", r"2\s*(?:楼|层)", r"1\s*(?:楼|层)"),
        ("bare_1_sal", "Kørelærerens kontor\nAdresse: Parkvej 16\nBeliggende på 1. sal.", "驾校教练办公室\n地址：公园路16号\n位于2楼。", r"2\s*(?:楼|层)", r"1\s*(?:楼|层)"),
        ("bare_1_sal", "Sprogcentret\nUndervisning foregår på 1. sal.\nHusk studiekort.", "语言中心\n课程在2楼进行。\n请携带学生证。", r"2\s*(?:楼|层)", r"1\s*(?:楼|层)"),
        ("bare_1_sal", "Læsekredsen mødes på 1. sal.\nAlle er velkomne.", "读书会在2楼聚会。\n欢迎所有人参加。", r"2\s*(?:楼|层)", r"1\s*(?:楼|层)"),
        ("bare_1_sal", "Tandplejen\nIndgang via gården\nBehandling på 1. sal.", "口腔护理中心\n从庭院进入\n诊疗室在2楼。", r"2\s*(?:楼|层)", r"1\s*(?:楼|层)"),

        # --- 2. sal_st_dir (10 single + 6 multi = 16) ---
        ("sal_st_dir", "Massøren har lokale på 1. sal tv.", "按摩师的工作室在2楼左侧。", r"2\s*(?:楼|层).*左侧", r"1\s*(?:楼|层)|右侧|中间"),
        ("sal_st_dir", "Revisorfirmaet ligger på 1. sal th.", "会计师事务所位于2楼右侧。", r"2\s*(?:楼|层).*右侧", r"1\s*(?:楼|层)|左侧|中间"),
        ("sal_st_dir", "Boligen på 1. sal mf. har nyere bad.", "2楼中间的住宅配有较新的浴室。", r"2\s*(?:楼|层).*中间", r"1\s*(?:楼|层)|左侧|右侧"),
        ("sal_st_dir", "Frisørsalonen åbner på st. tv. på mandag.", "美发沙龙周一在1楼左侧开业。", r"1\s*(?:楼|层).*左侧", r"2\s*(?:楼|层)|右侧|中间"),
        ("sal_st_dir", "Du finder viceværten i st. th.", "您可以在1楼右侧找到物业管理员。", r"1\s*(?:楼|层).*右侧", r"2\s*(?:楼|层)|左侧|中间"),
        ("sal_st_dir", "Postkassen til st. mf. sidder ved porten.", "1楼中间住户的信箱在大门旁。", r"1\s*(?:楼|层).*中间", r"2\s*(?:楼|层)|左侧|右侧"),
        ("sal_st_dir", "Familien bor på Lindevej 18, 1. sal tv.", "这家人住在菩提树路18号2楼左侧。", r"2\s*(?:楼|层).*左侧", r"1\s*(?:楼|层)|右侧"),
        ("sal_st_dir", "Klinikken på Søvej 22, 1. sal th. har åbent til 17.", "湖畔路22号2楼右侧的诊所营业至17点。", r"2\s*(?:楼|层).*右侧", r"1\s*(?:楼|层)|左侧"),
        ("sal_st_dir", "Lejligheden på Engvej 10, st. tv. er nymalet.", "草地路10号1楼左侧的公寓刚粉刷一新。", r"1\s*(?:楼|层).*左侧", r"2\s*(?:楼|层)|右侧"),
        ("sal_st_dir", "Kontoret på Bakkevej 6, st. mf. modtager pakker.", "山坡路6号1楼中间的办公室代收包裹。", r"1\s*(?:楼|层).*中间", r"2\s*(?:楼|层)|左侧|右侧"),
        ("sal_st_dir", "Fodterapi\n1. sal tv.\nRing venligst på klokken.", "足部治疗室\n2楼左侧\n请按门铃。", r"2\s*(?:楼|层).*左侧", r"1\s*(?:楼|层)|右侧"),
        ("sal_st_dir", "Psykologpraksis\n1. sal th.\nTag plads i gangen.", "心理咨询室\n2楼右侧\n请在走廊就座。", r"2\s*(?:楼|层).*右侧", r"1\s*(?:楼|层)|左侧"),
        ("sal_st_dir", "Sygeplejeklinik\n1. sal mf.\nÅben efter aftale.", "护理诊所\n2楼中间\n需预约就诊。", r"2\s*(?:楼|层).*中间", r"1\s*(?:楼|层)|左侧|右侧"),
        ("sal_st_dir", "Blomsterværksted\nst. tv.\nÅbent tirsdag til lørdag.", "花艺工坊\n1楼左侧\n周二至周六营业。", r"1\s*(?:楼|层).*左侧", r"2\s*(?:楼|层)|右侧"),
        ("sal_st_dir", "Skrædderi\nst. th.\nIndlevering hele dagen.", "裁缝店\n1楼右侧\n全天收件。", r"1\s*(?:楼|层).*右侧", r"2\s*(?:楼|层)|左侧"),
        ("sal_st_dir", "Nøgleservice\nst. mf.\nHurtig betjening.", "配钥匙服务\n1楼中间\n快速办理。", r"1\s*(?:楼|层).*中间", r"2\s*(?:楼|层)|左侧|右侧"),

        # --- 3. bare_2_sal (12 single + 4 multi = 16) ---
        ("bare_2_sal", "Direktørens kontor ligger på 2. sal.", "经理办公室位于3楼。", r"3\s*(?:楼|层)", r"2\s*(?:楼|层)"),
        ("bare_2_sal", "Lejligheden på Birkevej 20 ligger på 2. sal.", "桦树路20号的公寓位于3楼。", r"3\s*(?:楼|层)", r"2\s*(?:楼|层)"),
        ("bare_2_sal", "Laboratoriet for vandprøver er på 2. sal.", "水样实验室在3楼。", r"3\s*(?:楼|层)", r"2\s*(?:楼|层)"),
        ("bare_2_sal", "Du skal op på 2. sal for at hente blanketter.", "您需要上到3楼领取表格。", r"3\s*(?:楼|层)", r"2\s*(?:楼|层)"),
        ("bare_2_sal", "Stillezonen med arbejdspladser er på 2. sal.", "设有工作区的静音区在3楼。", r"3\s*(?:楼|层)", r"2\s*(?:楼|层)"),
        ("bare_2_sal", "Frokoststuen på Skovvej 14 ligger på 2. sal.", "森林路14号的午休室位于3楼。", r"3\s*(?:楼|层)", r"2\s*(?:楼|层)"),
        ("bare_2_sal", "Høreapparatafdelingen er placeret på 2. sal.", "助听器部门设在3楼。", r"3\s*(?:楼|层)", r"2\s*(?:楼|层)"),
        ("bare_2_sal", "Der er adgang til tagterrassen fra 2. sal.", "可以从3楼通往屋顶露台。", r"3\s*(?:楼|层)", r"2\s*(?:楼|层)"),
        ("bare_2_sal", "Kopirummet på 2. sal er åbent for alle.", "3楼的复印室向所有人开放。", r"3\s*(?:楼|层)", r"2\s*(?:楼|层)"),
        ("bare_2_sal", "Boligen på Møllevej 9 på 2. sal har højt til loftet.", "磨坊路9号3楼的住宅挑高很高。", r"3\s*(?:楼|层)", r"2\s*(?:楼|层)"),
        ("bare_2_sal", "It-supporten holder til på 2. sal.", "IT支持部门设在3楼。", r"3\s*(?:楼|层)", r"2\s*(?:楼|层)"),
        ("bare_2_sal", "Personalets omklædning findes på 2. sal.", "员工更衣室位于3楼。", r"3\s*(?:楼|层)", r"2\s*(?:楼|层)"),
        ("bare_2_sal", "Studievejledning\nSamtaler holdes på 2. sal.\nMeld din ankomst ved skranken.", "学业指导\n面谈在3楼进行。\n请在前台登记到达。", r"3\s*(?:楼|层)", r"2\s*(?:楼|层)"),
        ("bare_2_sal", "Foreningslokale\nBeliggende på 2. sal.\nElevator findes ved indgangen.", "协会活动室\n位于3楼。\n入口处设有电梯。", r"3\s*(?:楼|层)", r"2\s*(?:楼|层)"),
        ("bare_2_sal", "Kundeservice\nAdresse: Parkvej 25\nFind os på 2. sal.", "客户服务\n地址：公园路25号\n我们在3楼。", r"3\s*(?:楼|层)", r"2\s*(?:楼|层)"),
        ("bare_2_sal", "Arkitektfirma\nKontor på 2. sal.\nLukket om fredagen.", "建筑师事务所\n办公室在3楼。\n周五休息。", r"3\s*(?:楼|层)", r"2\s*(?:楼|层)"),

        # --- 4. bare_3_sal (12 single + 4 multi = 16) ---
        ("bare_3_sal", "Mødet starter klokken ni i lokale 312 på 3. sal.", "会议九点在4楼312室开始。", r"4\s*(?:楼|层).*312", r"3\s*(?:楼|层)"),
        ("bare_3_sal", "Ørelægen har klinik på 3. sal.", "耳科医生在4楼设有诊所。", r"4\s*(?:楼|层)", r"3\s*(?:楼|层)"),
        ("bare_3_sal", "Prøven afholdes i lokale 308 på 3. sal.", "考试在4楼308室举行。", r"4\s*(?:楼|层).*308", r"3\s*(?:楼|层)"),
        ("bare_3_sal", "Udsigten fra altanen på 3. sal er rigtig flot.", "从4楼阳台看到的风景非常美。", r"4\s*(?:楼|层)", r"3\s*(?:楼|层)"),
        ("bare_3_sal", "Tandreguleringen på Lindevej 30 ligger på 3. sal.", "菩提树路30号的正畸科位于4楼。", r"4\s*(?:楼|层)", r"3\s*(?:楼|层)"),
        ("bare_3_sal", "Der er stille på gangen på 3. sal.", "4楼的走廊很安静。", r"4\s*(?:楼|层)", r"3\s*(?:楼|层)"),
        ("bare_3_sal", "Foredraget holdes i lokale 315 på 3. sal.", "讲座在4楼315室举办。", r"4\s*(?:楼|层).*315", r"3\s*(?:楼|层)"),
        ("bare_3_sal", "Lejligheden på Søvej 11 ligger på 3. sal.", "湖畔路11号的公寓位于4楼。", r"4\s*(?:楼|层)", r"3\s*(?:楼|层)"),
        ("bare_3_sal", "Regnskabsafdelingen på Engvej 7 ligger på 3. sal.", "草地路7号的会计部位于4楼。", r"4\s*(?:楼|层)", r"3\s*(?:楼|层)"),
        ("bare_3_sal", "Du kan låne en bærbar computer på 3. sal.", "您可以在4楼借用笔记本电脑。", r"4\s*(?:楼|层)", r"3\s*(?:楼|层)"),
        ("bare_3_sal", "Værkstedet for grafikere ligger på 3. sal.", "平面设计师工作室位于4楼。", r"4\s*(?:楼|层)", r"3\s*(?:楼|层)"),
        ("bare_3_sal", "Samtalelokale 302 ligger på 3. sal.", "302谈话室位于4楼。", r"(?=.*4\s*(?:楼|层))(?=.*302)", r"3\s*(?:楼|层)"),
        ("bare_3_sal", "Røntgenafdeling\nDu finder os på 3. sal.\nBenyt venligst hovedtrappen.", "放射科\n我们在4楼。\n请使用主楼梯。", r"4\s*(?:楼|层)", r"3\s*(?:楼|层)"),
        ("bare_3_sal", "Kursuscenter\nLokale 310 på 3. sal.\nKaffe serveres i pausen.", "培训中心\n4楼310室。\n休息时间提供咖啡。", r"4\s*(?:楼|层).*310", r"3\s*(?:楼|层)"),
        ("bare_3_sal", "Læsesal\nÅben 08-20 på 3. sal.\nSluk venligst telefonen.", "阅览室\n4楼08-20开放。\n请关闭手机。", r"4\s*(?:楼|层)", r"3\s*(?:楼|层)"),
        ("bare_3_sal", "Kontorhotel\nLedige pladser på 3. sal.\nKontakt receptionen.", "共享办公中心\n4楼有空余工位。\n请联系前台。", r"4\s*(?:楼|层)", r"3\s*(?:楼|层)"),

        # --- 5. bare_4_sal (12 single + 4 multi = 16) ---
        ("bare_4_sal", "Taglejligheden på 4. sal har synlige bjælker.", "5楼的顶层公寓带有外露横梁。", r"5\s*(?:楼|层)", r"4\s*(?:楼|层)"),
        ("bare_4_sal", "Konferencesalen på Bakkevej 19 ligger på 4. sal.", "山坡路19号的会议厅位于5楼。", r"5\s*(?:楼|层)", r"4\s*(?:楼|层)"),
        ("bare_4_sal", "Træningssalen på 4. sal er nyrenoveret.", "5楼的训练室刚翻新过。", r"5\s*(?:楼|层)", r"4\s*(?:楼|层)"),
        ("bare_4_sal", "Elevatoren kører helt op til 4. sal.", "电梯直达5楼。", r"5\s*(?:楼|层)", r"4\s*(?:楼|层)"),
        ("bare_4_sal", "Atelieret på Birkevej 32 ligger på 4. sal.", "桦树路32号的画室位于5楼。", r"5\s*(?:楼|层)", r"4\s*(?:楼|层)"),
        ("bare_4_sal", "Bestyrelseslokalet befinder sig på 4. sal.", "董事会会议室位于5楼。", r"5\s*(?:楼|层)", r"4\s*(?:楼|层)"),
        ("bare_4_sal", "Der er lyst og luftigt på 4. sal.", "5楼明亮又通风。", r"5\s*(?:楼|层)", r"4\s*(?:楼|层)"),
        ("bare_4_sal", "Køkkenet til fællesspisning ligger på 4. sal.", "集体用餐的厨房位于5楼。", r"5\s*(?:楼|层)", r"4\s*(?:楼|层)"),
        ("bare_4_sal", "Gæsteværelserne på Skovvej 40 er på 4. sal.", "森林路40号的客房在5楼。", r"5\s*(?:楼|层)", r"4\s*(?:楼|层)"),
        ("bare_4_sal", "Fotostudiet holder til på 4. sal.", "摄影棚设在5楼。", r"5\s*(?:楼|层)", r"4\s*(?:楼|层)"),
        ("bare_4_sal", "Vinduerne på 4. sal skal pudses i morgen.", "5楼的窗户明天要擦洗。", r"5\s*(?:楼|层)", r"4\s*(?:楼|层)"),
        ("bare_4_sal", "Lydstudiet på Møllevej 28 ligger på 4. sal.", "磨坊路28号的录音棚位于5楼。", r"5\s*(?:楼|层)", r"4\s*(?:楼|层)"),
        ("bare_4_sal", "Taghave\nAdgang via trappen til 4. sal.\nVis hensyn til naboerne.", "屋顶花园\n经楼梯上至5楼即可进入。\n请体谅邻居。", r"5\s*(?:楼|层)", r"4\s*(?:楼|层)"),
        ("bare_4_sal", "Yoga og afspænding\nHoldet træner på 4. sal.\nMedbring egen måtte.", "瑜伽与放松课程\n本班在5楼训练。\n请自备瑜伽垫。", r"5\s*(?:楼|层)", r"4\s*(?:楼|层)"),
        ("bare_4_sal", "Udsigtsstue\nÅben for beboere på 4. sal.\nLuk døren efter dig.", "观景厅\n5楼住户可使用。\n请随手关门。", r"5\s*(?:楼|层)", r"4\s*(?:楼|层)"),
        ("bare_4_sal", "Arkiv og lager\nKun for personale på 4. sal.\nBrug adgangskort.", "档案与仓库\n仅限5楼员工进入。\n请刷门禁卡。", r"5\s*(?:楼|层)", r"4\s*(?:楼|层)"),

        # --- 6. standalone_i_st (12 single + 4 multi = 16) ---
        ("standalone_i_st", "Apoteket ligger i st. lige ved hjørnet.", "药房位于1楼，就在拐角处。", r"1\s*(?:楼|层)", r"2\s*(?:楼|层)|左侧|右侧"),
        ("standalone_i_st", "Der er et lille galleri i st. på Parkvej 3.", "公园路3号1楼有一个小画廊。", r"1\s*(?:楼|层)", r"2\s*(?:楼|层)|左侧|右侧"),
        ("standalone_i_st", "Kiosken i st. sælger både aviser og kaffe.", "1楼的小卖部既卖报纸也卖咖啡。", r"1\s*(?:楼|层)", r"2\s*(?:楼|层)|左侧|右侧"),
        ("standalone_i_st", "Butikslokalet i st. har store udstillingsvinduer.", "1楼的商铺拥有大橱窗。", r"1\s*(?:楼|层)", r"2\s*(?:楼|层)|左侧|右侧"),
        ("standalone_i_st", "Beboerlokalet i st. kan lejes til fødselsdage.", "1楼的住户活动室可租用来办生日聚会。", r"1\s*(?:楼|层)", r"2\s*(?:楼|层)|左侧|右侧"),
        ("standalone_i_st", "Der er niveaufri adgang til klinikken i st.", "1楼诊所设有无障碍通道。", r"1\s*(?:楼|层)", r"2\s*(?:楼|层)|左侧|右侧"),
        ("standalone_i_st", "Postkontoret på Lindevej 5 ligger i st.", "菩提树路5号的邮局位于1楼。", r"1\s*(?:楼|层)", r"2\s*(?:楼|层)|左侧|右侧"),
        ("standalone_i_st", "Vaskerummet for ældre ligger i st.", "供老年人使用的洗衣房位于1楼。", r"1\s*(?:楼|层)", r"2\s*(?:楼|层)|左侧|右侧"),
        ("standalone_i_st", "Boghandlen i st. holder lagersalg i weekenden.", "1楼的书店周末举行清仓特卖。", r"1\s*(?:楼|层)", r"2\s*(?:楼|层)|左侧|右侧"),
        ("standalone_i_st", "Cykelforretningen på Søvej 1 ligger i st.", "湖畔路1号的自行车店位于1楼。", r"1\s*(?:楼|层)", r"2\s*(?:楼|层)|左侧|右侧"),
        ("standalone_i_st", "Garderoben til gæster findes i st.", "宾客衣帽间位于1楼。", r"1\s*(?:楼|层)", r"2\s*(?:楼|层)|左侧|右侧"),
        ("standalone_i_st", "Pizzariaet i st. leverer mad hver aften.", "1楼的披萨店每天晚上都送餐。", r"1\s*(?:楼|层)", r"2\s*(?:楼|层)|左侧|右侧"),
        ("standalone_i_st", "Information og billetsalg\nFindes i st. ved hoveddøren.\nÅbent dagligt 09-17.", "咨询与售票处\n位于1楼大门旁。\n每日09-17开放。", r"1\s*(?:楼|层)", r"2\s*(?:楼|层)|左侧|右侧"),
        ("standalone_i_st", "Hittegodskontor\nHenvendelse i st.\nHusk legitimation.", "失物招领处\n请到1楼办理。\n请携带证件。", r"1\s*(?:楼|层)", r"2\s*(?:楼|层)|左侧|右侧"),
        ("standalone_i_st", "Kaffebar\nServering i st.\nTag en kop med på farten.", "咖啡吧\n在1楼提供服务。\n欢迎外带一杯。", r"1\s*(?:楼|层)", r"2\s*(?:楼|层)|左侧|右侧"),
        ("standalone_i_st", "Ejendomskontor\nTræffetid i st. mellem 10 og 12.", "物业办公室\n1楼接待时间为10点至12点。", r"1\s*(?:楼|层)", r"2\s*(?:楼|层)|左侧|右侧"),

        # --- 7. standalone_i_stuen (12 single + 4 multi = 16) ---
        ("standalone_i_stuen", "Receptionen befinder sig i stuen til venstre.", "前台位于1楼左侧。", r"1\s*(?:楼|层)", r"客厅|0\s*(?:楼|层)|地下"),
        ("standalone_i_stuen", "Daginstitutionen på Engvej 12 ligger i stuen.", "草地路12号的托儿所位于1楼。", r"1\s*(?:楼|层)", r"客厅|0\s*(?:楼|层)|地下"),
        ("standalone_i_stuen", "Prøvetagningen foregår i stuen.", "采样在1楼进行。", r"1\s*(?:楼|层)", r"客厅|0\s*(?:楼|层)|地下"),
        ("standalone_i_stuen", "Der er direkte udgang til haven fra boligen i stuen.", "1楼的住宅可直接通往花园。", r"1\s*(?:楼|层)", r"客厅|0\s*(?:楼|层)|地下"),
        ("standalone_i_stuen", "Lægevagten har indgang i stuen.", "急诊门诊入口在1楼。", r"1\s*(?:楼|层)", r"客厅|0\s*(?:楼|层)|地下"),
        ("standalone_i_stuen", "Kundecentret på Bakkevej 2 ligger i stuen.", "山坡路2号的客服中心位于1楼。", r"1\s*(?:楼|层)", r"客厅|0\s*(?:楼|层)|地下"),
        ("standalone_i_stuen", "Morgenmaden serveres i stuen fra klokken syv.", "早餐从七点起在1楼供应。", r"1\s*(?:楼|层)", r"客厅|0\s*(?:楼|层)|地下"),
        ("standalone_i_stuen", "Handicaptoilettet er placeret i stuen.", "无障碍洗手间设在1楼。", r"1\s*(?:楼|层)", r"客厅|0\s*(?:楼|层)|地下"),
        ("standalone_i_stuen", "Udlevering af medicin sker i stuen.", "药品发放于1楼进行。", r"1\s*(?:楼|层)", r"客厅|0\s*(?:楼|层)|地下"),
        ("standalone_i_stuen", "Cafeteriet på Birkevej 7 ligger i stuen.", "桦树路7号的自助餐厅位于1楼。", r"1\s*(?:楼|层)", r"客厅|0\s*(?:楼|层)|地下"),
        ("standalone_i_stuen", "Udstillingen af malerier hænger i stuen.", "绘画展品挂在1楼。", r"1\s*(?:楼|层)", r"客厅|0\s*(?:楼|层)|地下"),
        ("standalone_i_stuen", "Barnevogne kan stilles i stuen under trappen.", "婴儿车可以停放在1楼楼梯下方。", r"1\s*(?:楼|层)", r"客厅|0\s*(?:楼|层)|地下"),
        ("standalone_i_stuen", "Velkommen til borgerservice\nSkranken ligger i stuen.\nTræk venligst et nummer.", "欢迎来到市民服务中心\n柜台位于1楼。\n请取号排队。", r"1\s*(?:楼|层)", r"客厅|0\s*(?:楼|层)|地下"),
        ("standalone_i_stuen", "Akutmodtagelse\nHenvendelse i stuen.\nFølg de grønne pile.", "急诊接待处\n请到1楼登记。\n请沿绿色箭头前往。", r"1\s*(?:楼|层)", r"客厅|0\s*(?:楼|层)|地下"),
        ("standalone_i_stuen", "Seniorclub\nVi mødes i stuen hver onsdag.\nKaffe er gratis.", "老年俱乐部\n我们每周三在1楼聚会。\n免费提供咖啡。", r"1\s*(?:楼|层)", r"客厅|0\s*(?:楼|层)|地下"),
        ("standalone_i_stuen", "Børnebibliotek\nBilledbøger står i stuen.\nHusk at aflevere til tiden.", "儿童图书馆\n绘本放在1楼。\n请记得按时归还。", r"1\s*(?:楼|层)", r"客厅|0\s*(?:楼|层)|地下"),

        # --- 8. basement_kaelder (12 single + 4 multi = 16) ---
        ("basement_kaelder", "Depotrummet til lejligheden ligger i kælderen.", "该公寓的储藏室位于地下室。", r"地下室", r"1\s*(?:楼|层)"),
        ("basement_kaelder", "Varmecentralen er installeret i kælderen.", "供暖中心安装在地下室。", r"地下室", r"1\s*(?:楼|层)"),
        ("basement_kaelder", "Der er et øvelokale for bands i kælderen.", "地下室设有乐队排练室。", r"地下室", r"1\s*(?:楼|层)"),
        ("basement_kaelder", "Skilte og værktøj opbevares i kælderen.", "标牌和工具存放在地下室。", r"地下室", r"1\s*(?:楼|层)"),
        ("basement_kaelder", "Tørrerummet i kælderen må bruges hele døgnet.", "地下室的烘干室全天均可使用。", r"地下室", r"1\s*(?:楼|层)"),
        ("basement_kaelder", "Gamle journaler ligger på hylderne i kælderen.", "旧病历放在地下室的架子上。", r"地下室", r"1\s*(?:楼|层)"),
        ("basement_kaelder", "Bordtennisbordet står i kælderen.", "乒乓球台放在地下室。", r"地下室", r"1\s*(?:楼|层)"),
        ("basement_kaelder", "Indgangen til garagen går gennem kælderen.", "通往车库的入口经过地下室。", r"地下室", r"1\s*(?:楼|层)"),
        ("basement_kaelder", "Vinreolen er bygget i kælderen på Skovvej 15.", "森林路15号的酒架建在地下室里。", r"地下室", r"1\s*(?:楼|层)"),
        ("basement_kaelder", "Der er installeret affugter i kælderen.", "地下室安装了除湿机。", r"地下室", r"1\s*(?:楼|层)"),
        ("basement_kaelder", "Træværkstedet for beboere ligger i kælderen.", "住户木工坊位于地下室。", r"地下室", r"1\s*(?:楼|层)"),
        ("basement_kaelder", "El-målerne sidder på væggen i kælderen.", "电表安装在地下室的墙上。", r"地下室", r"1\s*(?:楼|层)"),
        ("basement_kaelder", "Kælder: Cykelparkering og depot\nBrug bagtrappen.\nLås døren efter brug.", "地下室：自行车停放处与储藏室\n请使用后楼梯。\n用后请锁门。", r"地下室", r"1\s*(?:楼|层)"),
        ("basement_kaelder", "Kælder: Fællesvaskeri\nReserver tid på tavlen.\nRens filteret efter tørring.", "地下室：公共洗衣房\n请在布告板上预约时间。\n烘干后请清理滤网。", r"地下室", r"1\s*(?:楼|层)"),
        ("basement_kaelder", "Kælder: Varmerum\nIngen adgang for uvedkommende.\nKontakt viceværten.", "地下室：锅炉房\n闲人免入。\n请联系物业管理员。", r"地下室", r"1\s*(?:楼|层)"),
        ("basement_kaelder", "Kælder: Fitnessrum\nÅbent 06-22.\nHusk rene indendørssko.", "地下室：健身房\n06-22开放。\n请穿干净的室内运动鞋。", r"地下室", r"1\s*(?:楼|层)"),

        # --- 9. line_initial_dir (0 single + 16 multi = 16) ---
        ("line_initial_dir", "Oversigt:\nStuen: Reception\n1. sal: Tandlæge\n2. sal: Kontor", "导览：\n1楼：前台\n2楼：牙科诊所\n3楼：办公室", r"(?=.*1楼：)(?=.*2楼：)(?=.*3楼：)", r"客厅|4\s*(?:楼|层)"),
        ("line_initial_dir", "Opgang A:\nKælder: Depot\nStuen: Kantine\n1. sal: Mødelokaler", "A单元：\n地下室：储藏室\n1楼：食堂\n2楼：会议室", r"(?=.*地下室：)(?=.*1楼：)(?=.*2楼：)", r"客厅|3\s*(?:楼|层)"),
        ("line_initial_dir", "Opgang B:\nStuen: Apotek\n1. sal: Øjenklinik\n3. sal: Laboratorium", "B单元：\n1楼：药房\n2楼：眼科诊所\n4楼：实验室", r"(?=.*1楼：)(?=.*2楼：)(?=.*4楼：)", r"客厅|3\s*(?:楼|层)"),
        ("line_initial_dir", "Opgang C:\n1. sal: Bogholderi\n2. sal: Tegnestue\n3. sal: Arkiv", "C单元：\n2楼：财务室\n3楼：设计室\n4楼：档案馆", r"(?=.*2楼：)(?=.*3楼：)(?=.*4楼：)", r"1\s*(?:楼|层)|5\s*(?:楼|层)"),
        ("line_initial_dir", "Opgang D:\nKælder: Vaskeri\nStuen: Postrum\n2. sal: Fællesrum", "D单元：\n地下室：洗衣房\n1楼：邮件室\n3楼：公共活动室", r"(?=.*地下室：)(?=.*1楼：)(?=.*3楼：)", r"客厅|2\s*(?:楼|层)"),
        ("line_initial_dir", "Oversigt:\nStuen: Information\n1. sal: Lægeklinik\n2. sal: Fysioterapi\n3. sal: Psykolog", "导览：\n1楼：咨询台\n2楼：全科诊所\n3楼：物理治疗室\n4楼：心理科", r"(?=.*1楼：)(?=.*2楼：)(?=.*3楼：)(?=.*4楼：)", r"客厅|5\s*(?:楼|层)"),
        ("line_initial_dir", "Kælder: Arkiv\nStuen: Bibliotek\n1. sal: Læsesal", "地下室：档案馆\n1楼：图书馆\n2楼：阅览室", r"(?=.*地下室：)(?=.*1楼：)(?=.*2楼：)", r"客厅|3\s*(?:楼|层)"),
        ("line_initial_dir", "Stuen: Børnehave\n1. sal: Administration\n2. sal: Personalestue", "1楼：幼儿园\n2楼：行政办公室\n3楼：员工休息室", r"(?=.*1楼：)(?=.*2楼：)(?=.*3楼：)", r"客厅|4\s*(?:楼|层)"),
        ("line_initial_dir", "Opgang A:\nStuen: Café\n1. sal: Galleri\n2. sal: Koncertsal\n4. sal: Tagterrasse", "A单元：\n1楼：咖啡馆\n2楼：画廊\n3楼：音乐厅\n5楼：屋顶露台", r"(?=.*1楼：)(?=.*2楼：)(?=.*3楼：)(?=.*5楼：)", r"客厅|4\s*(?:楼|层)"),
        ("line_initial_dir", "Oversigt:\nKælder: Cykler\nStuen: Skranke\n3. sal: Røntgen", "导览：\n地下室：自行车库\n1楼：服务台\n4楼：放射科", r"(?=.*地下室：)(?=.*1楼：)(?=.*4楼：)", r"客厅|3\s*(?:楼|层)"),
        ("line_initial_dir", "Opgang B:\n1. sal: Prøvetagning\n2. sal: Vaccination\n3. sal: Konsultation", "B单元：\n2楼：采样室\n3楼：疫苗接种室\n4楼：门诊室", r"(?=.*2楼：)(?=.*3楼：)(?=.*4楼：)", r"1\s*(?:楼|层)|5\s*(?:楼|层)"),
        ("line_initial_dir", "Stuen: Venteværelse\n1. sal: Hudlæge\n2. sal: Ørelæge", "1楼：候诊室\n2楼：皮肤科医生\n3楼：耳科医生", r"(?=.*1楼：)(?=.*2楼：)(?=.*3楼：)", r"客厅|4\s*(?:楼|层)"),
        ("line_initial_dir", "Opgang C:\nKælder: Teknik\nStuen: Garderobe\n1. sal: Festsal", "C单元：\n地下室：设备间\n1楼：衣帽间\n2楼：宴会厅", r"(?=.*地下室：)(?=.*1楼：)(?=.*2楼：)", r"客厅|3\s*(?:楼|层)"),
        ("line_initial_dir", "Oversigt:\nStuen: Bageri\n1. sal: Kontor\n4. sal: Atelier", "导览：\n1楼：面包店\n2楼：办公室\n5楼：画室", r"(?=.*1楼：)(?=.*2楼：)(?=.*5楼：)", r"客厅|4\s*(?:楼|层)"),
        ("line_initial_dir", "Opgang D:\nStuen: Kiosk\n2. sal: Mødesal\n3. sal: Kantine", "D单元：\n1楼：小卖部\n3楼：会议厅\n4楼：食堂", r"(?=.*1楼：)(?=.*3楼：)(?=.*4楼：)", r"客厅|2\s*(?:楼|层)"),
        ("line_initial_dir", "Kælder: Lager\nStuen: Butik\n1. sal: Værksted\n2. sal: Showroom", "地下室：仓库\n1楼：商店\n2楼：工坊\n3楼：展厅", r"(?=.*地下室：)(?=.*1楼：)(?=.*2楼：)(?=.*3楼：)", r"客厅|4\s*(?:楼|层)"),

        # --- 10. multi_floor_contrast (8 single + 8 multi = 16) ---
        ("multi_floor_contrast", "Klinikken ligger på 2. sal, mens apoteket ligger i stuen.", "诊所位于3楼，而药房位于1楼。", r"(?=.*3\s*(?:楼|层))(?=.*1\s*(?:楼|层))", r"客厅|2\s*(?:楼|层)"),
        ("multi_floor_contrast", "Vaskeriet er i kælderen, og tørreloftet er på 3. sal.", "洗衣房在地下室，晾衣阁楼在4楼。", r"(?=.*地下室)(?=.*4\s*(?:楼|层))", r"3\s*(?:楼|层)"),
        ("multi_floor_contrast", "Du skal aflevere prøver på 1. sal og betale i stuen.", "您需要在2楼提交样本并在1楼付款。", r"(?=.*2\s*(?:楼|层))(?=.*1\s*(?:楼|层))", r"客厅"),
        ("multi_floor_contrast", "Kontoret på 3. sal samarbejder med afdelingen på 1. sal.", "4楼的办公室与2楼的部门合作。", r"(?=.*4\s*(?:楼|层))(?=.*2\s*(?:楼|层))", r"3\s*(?:楼|层)|1\s*(?:楼|层)"),
        ("multi_floor_contrast", "Bageren bor i st. tv., og tandlægen arbejder på 1. sal th.", "面包师住在1楼左侧，牙医在2楼右侧工作。", r"(?=.*1\s*(?:楼|层).*左侧)(?=.*2\s*(?:楼|层).*右侧)", r"客厅"),
        ("multi_floor_contrast", "Cyklerne står i kælderen, mens barnevognene står i stuen.", "自行车停在地下室，而婴儿车停在1楼。", r"(?=.*地下室)(?=.*1\s*(?:楼|层))", r"客厅|2\s*(?:楼|层)"),
        ("multi_floor_contrast", "Undervisningen foregår på 2. sal, men frokosten serveres på 4. sal.", "课程在3楼进行，但午餐在5楼供应。", r"(?=.*3\s*(?:楼|层))(?=.*5\s*(?:楼|层))", r"2\s*(?:楼|层)|4\s*(?:楼|层)"),
        ("multi_floor_contrast", "Arkivet i kælderen skal flyttes op på 1. sal.", "地下室的档案将搬到2楼。", r"(?=.*地下室)(?=.*2\s*(?:楼|层))", r"1\s*(?:楼|层)"),
        ("multi_floor_contrast", "Husets indretning:\nButikken ligger i stuen.\nKontoret ligger på 2. sal.", "大楼布局：\n商店位于1楼。\n办公室位于3楼。", r"(?=.*1\s*(?:楼|层))(?=.*3\s*(?:楼|层))", r"客厅|2\s*(?:楼|层)"),
        ("multi_floor_contrast", "Vejledning for patienter:\nBlodprøver tages i kælderen.\nSamtaler holdes på 1. sal.", "患者指南：\n抽血在地下室进行。\n面谈在2楼举行。", r"(?=.*地下室)(?=.*2\s*(?:楼|层))", r"1\s*(?:楼|层)"),
        ("multi_floor_contrast", "Flytning af afdelinger:\nØjenklinikken flytter fra 1. sal til 3. sal.", "科室搬迁：\n眼科诊所从2楼搬至4楼。", r"(?=.*2\s*(?:楼|层))(?=.*4\s*(?:楼|层))", r"1\s*(?:楼|层)|3\s*(?:楼|层)"),
        ("multi_floor_contrast", "Dørskilte i opgangen:\nst. tv. er optaget.\n1. sal th. er ledig.", "单元门牌：\n1楼左侧已占用。\n2楼右侧空置。", r"(?=.*1\s*(?:楼|层).*左侧)(?=.*2\s*(?:楼|层).*右侧)", r"客厅"),
        ("multi_floor_contrast", "Praktisk info:\nGæster registreres i stuen.\nMødet holdes på 3. sal.", "实用信息：\n访客在1楼登记。\n会议在4楼举行。", r"(?=.*1\s*(?:楼|层))(?=.*4\s*(?:楼|层))", r"客厅|3\s*(?:楼|层)"),
        ("multi_floor_contrast", "Bygningsoversigt:\nTeknikrummet ligger i kælderen.\nKantinen ligger på 2. sal.", "建筑概览：\n设备间位于地下室。\n食堂位于3楼。", r"(?=.*地下室)(?=.*3\s*(?:楼|层))", r"2\s*(?:楼|层)"),
        ("multi_floor_contrast", "Adgangsforhold:\nReceptionen er i st.\nKursuslokalet er på 4. sal.", "通行说明：\n前台在1楼。\n培训室在5楼。", r"(?=.*1\s*(?:楼|层))(?=.*5\s*(?:楼|层))", r"4\s*(?:楼|层)"),
        ("multi_floor_contrast", "Rengøringsplan:\nMandag gøres der rent i stuen.\nTirsdag på 1. sal.", "保洁计划：\n周一打扫1楼。\n周二打扫2楼。", r"(?=.*1\s*(?:楼|层))(?=.*2\s*(?:楼|层))", r"客厅"),
    ]

    out: List[Dict[str, Any]] = []
    seen_nk: Set[str] = set()
    for cat, src, tgt, exp_re, forb_re in raw_specs:
        nk = m2.norm_key(src)
        if nk in seen_nk:
            continue
        if decontam.has_text_leak(src) or decontam.has_text_leak(tgt):
            raise RuntimeError(f"Decontam leak in floor_v3 candidate: {src!r}")
        grams, sk = _word_5grams_and_keys(src)
        if grams & probe_5grams:
            raise RuntimeError(f"5-gram overlap with p19_floor_probe.jsonl: {src!r}")
        if sk is not None and sk in probe_short_keys:
            raise RuntimeError(f"Short key overlap with p19_floor_probe.jsonl: {src!r}")
        if not p18c.p19_rule_pass(m2.val_rules_basic, src, tgt, "中文"):
            raise RuntimeError(f"p19_rule_pass failed on floor_v3: {src!r} -> {tgt!r}")
        if not re.search(exp_re, tgt, re.DOTALL):
            raise RuntimeError(f"expected regex {exp_re!r} failed on {tgt!r}")
        if re.search(forb_re, tgt, re.DOTALL):
            raise RuntimeError(f"forbidden regex {forb_re!r} matched {tgt!r}")
        seen_nk.add(nk)
        out.append({
            "category": cat,
            "src": src,
            "target": tgt,
            "exp_re": exp_re,
            "forb_re": forb_re,
        })
        if len(out) >= limit:
            break
    return out


def _build_full_decontam(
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
    val_ml_rows: List[Dict[str, Any]] = []
    for fname in (
        "p19_internal_val_multiline.jsonl",
        "p19_eval_zh2da_flores.jsonl",
        "p19_internal_val_clean_50.jsonl",
    ):
        fpath = p19_dir / fname
        if not fpath.is_file():
            continue
        rows = m2.load_jsonl_safe(fpath)
        if fname == "p19_internal_val_multiline.jsonl":
            val_ml_rows = rows
        for r in rows:
            for k in ("noisy_src", "clean_src", "src", "gold_translation"):
                v = str(r.get(k) or "").strip()
                if v:
                    decontam.add_text(v)

    val_ml_sids = {str(r.get("sample_id") or "").strip() for r in val_ml_rows if r.get("sample_id")}
    if val_ml_sids:
        for cand_name in ("c1_asr_onpolicy_candidates.jsonl", "c1_ocr_onpolicy_candidates.jsonl"):
            cpath = p19_dir / "stage_c1" / cand_name
            if not cpath.is_file():
                continue
            for r in m2.load_jsonl_safe(cpath):
                sid = str(r.get("sample_id") or "").strip()
                if sid in val_ml_sids:
                    for k in ("clean_src", "noisy_src"):
                        v = str(r.get(k) or "").strip()
                        if v:
                            decontam.add_text(v)
    return decontam


def _resolve_core_db(repo_root: Path, p19_dir: Path) -> Path:
    c1 = p19_dir / "sidecar_dbs" / "dk_proper_nouns_core.db"
    if c1.is_file():
        return c1
    c2 = repo_root / "dkapp_p6_lexicon" / "dk_proper_nouns_core.db"
    if c2.is_file():
        return c2
    raise FileNotFoundError(f"Missing dk_proper_nouns_core.db in {c1} or {c2}")


def _resolve_tokenizer(work_dir: Path) -> Any:
    from transformers import AutoTokenizer

    tok_dir = work_dir / "hy_mt3_1p8b_base"
    if not tok_dir.is_dir():
        tok_dir = Path("/content/dkapp_p18_work/hy_mt3_1p8b_base")
    return AutoTokenizer.from_pretrained(str(tok_dir))


def patch_train_mix(args: argparse.Namespace) -> Dict[str, Any]:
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
    core_db = _resolve_core_db(repo_root, p19_dir)

    m2.verify_p19_m2_pinned_assets(
        repo_root=repo_root,
        sidecar_dir=sidecar_dir,
        lexicon_db=lexicon_db,
        ocr_aux_db=ocr_aux_db,
    )

    train_mix_path = p19_dir / "p19_train_mix.jsonl"
    archive_dir = p19_dir / "stage_c2" / "archive_m2_1"
    archive_path = archive_dir / "p19_train_mix.m2_1.jsonl"
    if not archive_path.is_file():
        if not train_mix_path.is_file():
            raise FileNotFoundError(f"Missing train mix: {train_mix_path}")
        archive_dir.mkdir(parents=True, exist_ok=True)
        shutil.copy2(train_mix_path, archive_path)
        arch_sha = m2.write_sha256_sidecar(archive_path)
        print(
            f"[PATCH] Archived M2.1 train_mix -> {archive_path} (sha256={arch_sha}, "
            f"expected={EXPECTED_M2_1_SHA256}, match={arch_sha == EXPECTED_M2_1_SHA256})",
            flush=True,
        )
    else:
        if not m2.verify_sha256_sidecar(archive_path):
            raise RuntimeError(f"Corrupt archive sidecar: {archive_path}")
        arch_sha = m2.compute_sha256(archive_path)
        print(f"[PATCH] Reading idempotent M2.1 archive: {archive_path} (sha256={arch_sha})", flush=True)

    raw_rows = m2.load_jsonl_safe(archive_path)
    decontam = _build_full_decontam(
        repo_root=repo_root,
        p19_dir=p19_dir,
        p18_dir=p18_dir,
        p16_dir=p16_dir,
        p82_dir=p82_dir,
        p15_dir=p15_dir,
    )

    # Pass 1: identify leaked rows & repetitive floor_v2 rows
    dropped_leak: List[Dict[str, Any]] = []
    rep_floor_srcs: Set[str] = set()
    rep_floor_tgts: Set[str] = set()
    for r in raw_rows:
        if r.get("source") == "p19_euro_floor_curated_v2" and "og laboratoriet på 3. sal." in str(r.get("src") or ""):
            rep_floor_srcs.add(str(r["src"]))
            rep_floor_tgts.add(str(r["target"]))

    kept_rows: List[Dict[str, Any]] = []
    dropped_rep_floor_n = 0
    for idx0, r in enumerate(raw_rows):
        src_s = str(r.get("src") or "")
        tgt_s = str(r.get("target") or "")
        leak_src = decontam.has_text_leak(src_s)
        leak_tgt = decontam.has_text_leak(tgt_s)
        if leak_src or leak_tgt:
            reason = leak_src or leak_tgt
            dropped_leak.append({
                "idx_0based": idx0,
                "idx_1based": idx0 + 1,
                "module": r.get("module"),
                "reason": reason,
            })
            print(
                f"[PATCH DROP LEAK] row #{idx0 + 1} (0-based={idx0}) module={r.get('module')} reason={reason}",
                flush=True,
            )
            continue
        if (
            (r.get("source") == "p19_euro_floor_curated_v2" and "og laboratoriet på 3. sal." in src_s)
            or (src_s in rep_floor_tgts or tgt_s in rep_floor_srcs)
        ):
            dropped_rep_floor_n += 1
            continue
        kept_rows.append(dict(r))

    print(
        f"[PATCH] Input={len(raw_rows)} | dropped_leak={len(dropped_leak)} | "
        f"dropped_rep_floor_v2={dropped_rep_floor_n} | kept={len(kept_rows)}",
        flush=True,
    )

    # Generate deterministic floor_v3 pairs
    floor_probe_rows = m2.load_jsonl_safe(repo_root / "p19_eval_sets" / "p19_floor_probe.jsonl")
    floor_v3_pairs = generate_deterministic_floor_v3_pairs(decontam, floor_probe_rows, limit=160)

    tokenizer = _resolve_tokenizer(work_dir)
    utc_now = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

    floor_v3_records: List[Dict[str, Any]] = []
    lex_conn = sqlite3.connect(f"file:{lexicon_db.resolve()}?mode=ro", uri=True)
    try:
        with p19c.open_sqlite_exonym_lookup(core_db) as exo_lookup:
            for item in floor_v3_pairs:
                src_s = item["src"]
                tgt_s = item["target"]
                lm = p19c.load_sqlite_lemma_map(lex_conn, p19c.tokenize_lower(src_s))
                eff = p19c.select_glossary_and_exonyms(
                    src_s, [], "中文", lemma_map=lm, exonym_lookup_fn=exo_lookup
                )
                assert eff == [], f"floor_v3 row unexpectedly triggered exonym/glossary {eff!r}: {src_s!r}"

                prompt = mtf.build_hymt3_prompt(src_s, "中文", [])
                p_ids = [HY_BOS_ID, HY_USER_ID] + tokenizer.encode(prompt, add_special_tokens=False) + [HY_ASSISTANT_ID]
                t_ids = tokenizer.encode(tgt_s, add_special_tokens=False) + [HY_EOS_ID]
                seq_len = len(p_ids) + len(t_ids)
                assert seq_len <= 1024, f"floor_v3 seq_len {seq_len} > 1024: {src_s!r}"

                cell = m2.assign_seed_cell(
                    module="C_multiline_clean",
                    src=src_s,
                    target_lang="中文",
                    channel="clean",
                    has_floor=True,
                    has_glossary=False,
                )
                floor_v3_records.append({
                    "module": "C_multiline_clean",
                    "src": src_s,
                    "target": tgt_s,
                    "target_lang": "中文",
                    "glossary": [],
                    "prompt": prompt,
                    "sample_weight": 1.0,
                    "is_multiline": "\n" in src_s,
                    "source": "p19_euro_floor_deterministic_v3",
                    "generator_model": "p19_deterministic_floor_v3",
                    "prompt_version": m2.PROMPT_VERSION,
                    "seed_cell": cell,
                    "filter_trace": "deterministic_floor_v3+p19_rule_pass+floor_regex+exonym_zero+decontam",
                    "created_at": utc_now,
                    "seq_len_tokens": seq_len,
                })
    finally:
        lex_conn.close()

    rows = kept_rows + floor_v3_records

    # Rebalance A_lexicon_bilingual single-line unweighted rows if B_ratio < 0.1500 or len(rows) > 12190
    b_cnt = sum(1 for r in rows if r["module"] == "B_glossary_aligned")
    trimmed_a_n = 0
    if (b_cnt / float(len(rows)) < 0.1500) or (len(rows) > 12190):
        max_n_for_b = int(b_cnt / 0.1500)
        target_n = min(12190, max_n_for_b)
        to_trim = max(0, len(rows) - target_n)
        if to_trim > 0:
            a_single_idxs = [
                i
                for i, r in enumerate(rows)
                if r["module"] == "A_lexicon_bilingual"
                and not r.get("is_multiline")
                and float(r.get("sample_weight", 1.0)) <= 1.0
            ]
            rng_trim = random.Random(20261228)
            rng_trim.shuffle(a_single_idxs)
            drop_idxs = set(a_single_idxs[:to_trim])
            if len(drop_idxs) < to_trim:
                raise RuntimeError(
                    f"Not enough A_lexicon_bilingual single-line unweighted rows ({len(a_single_idxs)}) to trim {to_trim}"
                )
            rows = [r for i, r in enumerate(rows) if i not in drop_idxs]
            trimmed_a_n = len(drop_idxs)

    # Hard assertions on final dataset
    n_tot = len(rows)
    mod_counts = Counter(r["module"] for r in rows)
    ml_cnt = sum(1 for r in rows if r.get("is_multiline"))
    ml_ratio = ml_cnt / float(max(1, n_tot))
    a_ratio = mod_counts["A_lexicon_bilingual"] / float(max(1, n_tot))
    b_ratio = mod_counts["B_glossary_aligned"] / float(max(1, n_tot))
    c_ocr_ratio = mod_counts["C_real_ocr_onpolicy"] / float(max(1, n_tot))
    b_ml_rows = sum(1 for r in rows if r["module"] == "B_glossary_aligned" and r.get("is_multiline"))
    b_ml_ratio = b_ml_rows / float(max(1, mod_counts["B_glossary_aligned"]))

    assert n_tot >= 12000, f"Total rows {n_tot} < 12000"
    assert 0.25 <= ml_ratio <= 0.35, f"Multiline ratio {ml_ratio:.4f} outside [0.25, 0.35]"
    assert a_ratio <= 0.40, f"A_lexicon_bilingual ratio {a_ratio:.4f} > 0.40"
    assert 0.15 <= b_ratio <= 0.20, f"B_glossary_aligned ratio {b_ratio:.4f} outside [0.15, 0.20]"
    assert 0.15 <= c_ocr_ratio <= 0.20, f"C_real_ocr_onpolicy ratio {c_ocr_ratio:.4f} outside [0.15, 0.20]"
    assert max(int(r["seq_len_tokens"]) for r in rows) <= 1024, "seq_len_tokens > 1024 detected"

    leaks = sum(
        1 for r in rows if decontam.has_text_leak(str(r["src"])) or decontam.has_text_leak(str(r["target"]))
    )
    assert leaks == 0, f"Found {leaks} eval/val leaks in patched train mix!"

    non_rev = [r for r in rows if not (r["target_lang"] == "丹麦语" and "euro_floor" in str(r["seed_cell"]))]
    rule_ok_n = sum(
        1 for r in non_rev if p18c.p19_rule_pass(m2.val_rules_basic, str(r["src"]), str(r["target"]), str(r["target_lang"]))
    )
    assert rule_ok_n == len(non_rev), f"p19_rule_pass failed on {len(non_rev) - rule_ok_n} rows!"

    for r in rows:
        for fld in m2.REQUIRED_PROVENANCE_FIELDS:
            assert r.get(fld), f"Missing provenance field {fld}"
        gm = str(r["generator_model"]).lower()
        assert "gemini" not in gm, f"Forbidden generator_model: {gm}"
        assert "hy-mt" not in gm, f"Forbidden generator_model: {gm}"

    # Write patched p19_train_mix.jsonl (+ .sha256)
    train_sha = m2.atomic_write_jsonl(train_mix_path, rows, write_sha256=True)

    # Build stratified 50-sample human audit pack (ensuring >= 2 floor_v3 in C_multiline_clean)
    audit_50: List[Dict[str, Any]] = []
    for m_name, k_take in (
        ("A_lexicon_bilingual", 8),
        ("B_glossary_aligned", 10),
        ("C_real_ocr_onpolicy", 12),
        ("C_multiline_clean", 8),
        ("D1_clean_flores_multidir", 6),
        ("D2_real_asr_onpolicy", 6),
    ):
        sub = [r for r in rows if r["module"] == m_name]
        if m_name in ("C_real_ocr_onpolicy", "D2_real_asr_onpolicy"):
            w_sub = [r for r in sub if float(r.get("sample_weight", 1.0)) > 1.0]
            u_sub = [r for r in sub if float(r.get("sample_weight", 1.0)) <= 1.0]
            half = w_sub[: k_take // 2]
            audit_50.extend(half + u_sub[: k_take - len(half)])
        elif m_name == "C_multiline_clean":
            fv3 = [r for r in sub if r.get("generator_model") == "p19_deterministic_floor_v3"]
            other = [r for r in sub if r.get("generator_model") != "p19_deterministic_floor_v3"]
            take_fv3 = fv3[: max(2, min(len(fv3), 3))]
            audit_50.extend(take_fv3 + other[: k_take - len(take_fv3)])
        else:
            audit_50.extend(sub[:k_take])
    audit50_sha = m2.atomic_write_jsonl(p19_dir / "p19_m2_human_audit_50.jsonl", audit_50[:50], write_sha256=True)

    # Preserve existing retention_by_module & val metadata if audit json exists
    audit_json_path = p19_dir / "p19_m2_retention_and_grid_audit.json"
    prev_audit: Dict[str, Any] = {}
    if audit_json_path.is_file():
        prev_audit = json.loads(audit_json_path.read_text(encoding="utf-8"))

    grid_summary = m2.build_seed_grid_summary(rows)
    lang_counts = Counter(r["target_lang"] for r in rows)
    weighted_cnt = sum(1 for r in rows if float(r.get("sample_weight", 1.0)) > 1.0)
    patch_summary = {
        "archive_m2_1_sha256": arch_sha,
        "dropped_leak_rows": dropped_leak,
        "dropped_leak_count": len(dropped_leak),
        "dropped_repetitive_floor_v2_rows": dropped_rep_floor_n,
        "added_floor_v3_rows": len(floor_v3_records),
        "trimmed_a_lexicon_rows": trimmed_a_n,
        "patched_at": utc_now,
    }
    audit_report = {
        **prev_audit,
        "total_train_rows": n_tot,
        "p19_train_mix_sha256": train_sha,
        "p19_m2_human_audit_50_sha256": audit50_sha,
        "module_counts": dict(mod_counts),
        "module_shares": {k: round(v / float(n_tot), 4) for k, v in mod_counts.items()},
        "target_lang_counts": dict(lang_counts),
        "multiline_rows": ml_cnt,
        "multiline_share": round(ml_ratio, 4),
        "b_glossary_multiline_rows": b_ml_rows,
        "b_glossary_multiline_share": round(b_ml_ratio, 4),
        "onpolicy_weighted_rows": weighted_cnt,
        "seed_grid_4d_summary": grid_summary,
        "zero_eval_leakage_verified": True,
        "zero_gemini_or_hymt3_verified": True,
        "non_rev_floor_p19_rule_pass_rate": 1.0,
        "non_rev_floor_p19_rule_pass_counts": f"{rule_ok_n}/{len(non_rev)}",
        "m2_2_patch_summary": patch_summary,
    }
    m2.atomic_write_json(audit_json_path, audit_report, write_sha256=True)

    md_lines = [
        "# DKApp P19 M2.2 数据补丁与四维种子网格审计报告\n",
        f"- **总训练样本数**：`{n_tot}`（`max_seq_len=1024` 分词过滤后，零物理复制）",
        f"- **`p19_train_mix.jsonl` SHA-256**：`{train_sha}`",
        f"- **多行样本占比**：`{ml_cnt} / {n_tot} ({ml_ratio*100:.2f}%)`（硬门禁 `25%–35%`）",
        f"- **B_glossary 占比**：`{mod_counts['B_glossary_aligned']} / {n_tot} ({b_ratio*100:.2f}%)`（硬门禁 `15%–20%`）",
        f"- **A_lexicon 占比**：`{mod_counts['A_lexicon_bilingual']} / {n_tot} ({a_ratio*100:.2f}%)`（硬上限 `<= 40%`）",
        f"- **C_real_ocr 占比**：`{mod_counts['C_real_ocr_onpolicy']} / {n_tot} ({c_ocr_ratio*100:.2f}%)`（硬门禁 `15%–20%`）",
        f"- **全库非反向楼层 `p19_rule_pass`**：`{rule_ok_n}/{len(non_rev)} (100.00%)`；零泄漏验证=`True`\n",
        "## M2.2 增量补丁摘要",
        f"- 剔除泄漏样本数：`{len(dropped_leak)}`",
        f"- 剔除重复 `floor_v2` 样本数：`{dropped_rep_floor_n}`",
        f"- 新增确定性 `floor_v3` 样本数：`{len(floor_v3_records)}`",
        f"- 平衡裁剪 `A_lexicon_bilingual` 单行非加权样本数：`{trimmed_a_n}`\n",
        "## 各模块最终配比",
        "| 模块 | 最终入库 | 占比 |",
        "|---|---:|---:|",
    ]
    for m_name, cnt in sorted(mod_counts.items()):
        md_lines.append(f"| `{m_name}` | {cnt} | {cnt/n_tot*100:.2f}% |")
    m2.atomic_write_bytes(
        p19_dir / "p19_m2_retention_and_grid_audit.md",
        ("\n".join(md_lines) + "\n").encode("utf-8"),
        write_sha256=True,
    )
    print(f"[PATCH DONE] n={n_tot} sha256={train_sha}", flush=True)
    return audit_report


def main(argv: Optional[Sequence[str]] = None) -> int:
    ap = argparse.ArgumentParser(description="P19 M2.2 Incremental Patcher for p19_train_mix.jsonl")
    ap.add_argument("--repo-root", default="/content/DKApp")
    ap.add_argument("--p19-dir", default="/content/drive/MyDrive/dkapp_p19_surgical")
    ap.add_argument("--p16-dir", default="/content/drive/MyDrive/dkapp_p16_ocr_real")
    ap.add_argument("--p18-dir", default="/content/drive/MyDrive/dkapp_p18_surgical")
    ap.add_argument("--p82-dir", default="/content/drive/MyDrive/dkapp_p8_2_surgical")
    ap.add_argument("--p15-dir", default="/content/drive/MyDrive/dkapp_p14_p15_sync")
    ap.add_argument("--work-dir", default="/content/p19_work")
    args = ap.parse_args(argv)
    patch_train_mix(args)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
