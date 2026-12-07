#!/usr/bin/env python3
"""
DKApp P6 本地 10 秒无损原地清洗脚本（无需重跑 Colab A100）
严格落实 5 项数据与索引精修：
1. 严格仅依据 inflections_json 中单数定指（COR "单数定指 (-en)/(-et)" 优先，其次 "definite, singular" 且 form != lemma_lower）后缀修复 en/et；
2. 切分去重复读义项（保留前 5 项、规整 "・" -> "·"），拦截含 "原子序数"/"是一种化学元素"/俄日字符的幻觉义项并优先回填同库 ECDICT；
3. 滤除 inflection-template / class / table-tags 噪声，并将 inflections(WITHOUT ROWID) 主键调整为 PRIMARY KEY (form_lower, lang, entry_id)；
4. 补齐五大丹麦场景缺失的 13 词凑满 92/92（精确标注 metro=en, rejsekort=et, udsalg=et, oplæg=et, lægevagten=en, reception=en, skattefri=adj 等）并同步 entries_fts；
5. 执行 PRAGMA quick_check + VACUUM，重压 dk_lexicon_full.db.gz 并刷新 dk_lexicon_manifest.json。
"""

import argparse
import datetime
import gzip
import hashlib
import json
import os
import re
import shutil
import sqlite3
from typing import Dict, List, Optional, Tuple


DEFAULT_DB_PATH = os.path.join(
    os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
    "dkapp_p6_lexicon",
    "dk_lexicon_full.db",
)

BAD_SCRIPT_RE = re.compile(r"[\u0400-\u04FF\u3040-\u30FA\u30FC-\u30FF]")
CYRILLIC_SPAN_RE = re.compile(r"[\u0400-\u04FF][\u0400-\u04FF\u0300-\u036f\u0027\u2019-]*")
KANA_SPAN_RE = re.compile(r"[\u3040-\u30FA\u30FC-\u30FFー・]+")
CJK_RE = re.compile(r"[\u4e00-\u9fff]+")

# 当且仅当同库 ECDICT 未收录超重/稀土元素时兜底（不含“原子序数”与“是一种化学元素”）
ELEMENT_FALLBACK_ZH: Dict[str, str] = {
    "californium": "锎（元素 Cf）",
    "copernicium": "鎶（元素 Cn）",
    "darmstadtium": "𫟼（元素 Ds）",
    "dubnium": "𨧀（元素 Db）",
    "fermium": "镄（元素 Fm）",
    "flerovium": "𫓧（元素 Fl）",
    "hassium": "𬭶（元素 Hs）",
    "holmium": "钬（元素 Ho）",
    "lutetium": "镥（元素 Lu）",
    "meitnerium": "鿏（元素 Mt）",
    "nihonium": "鿭（元素 Nh）",
    "nobelium": "锘（元素 No）",
    "platinum": "铂；白金（元素 Pt）",
    "rutherfordium": "𬬻（元素 Rf）",
    "seaborgium": "𬭳（元素 Sg）",
    "tennessine": "鿬（元素 Ts）",
    "tennessin": "鿬（元素 Ts）",
    "ununquadium": "𫓧（元素 Fl，旧称 Uuq）",
    "ununseptium": "鿬（元素 Ts，旧称 Uus）",
    "ununtrium": "鿭（元素 Nh，旧称 Uut）",
}

NOISE_FORM_TAGS = ("inflection-template", "table-tags", "class")
NOISE_FORMS = {"", "-", "da-decl", "da-noun-infl", "da-verb-infl", "da-adj-infl"}


def fold_ascii_btree(s: str) -> str:
    return (
        s.lower()
        .replace("æ", "a")
        .replace("ø", "o")
        .replace("å", "a")
        .replace("é", "e")
        .replace("ä", "a")
        .replace("ö", "o")
        .replace("ü", "u")
    )


def fold_ascii_fts(s: str) -> str:
    s_low = s.lower()
    b1 = fold_ascii_btree(s_low)
    b2 = (
        s_low.replace("æ", "ae")
        .replace("ø", "oe")
        .replace("å", "aa")
        .replace("é", "e")
    )
    return b1 if b1 == b2 else f"{b1} {b2}"


def cjk_index_tokens(text: str) -> str:
    if not text:
        return ""
    out: List[str] = []
    for run in CJK_RE.findall(text):
        for ch in run:
            out.append(ch)
        for i in range(len(run) - 1):
            out.append(run[i : i + 2])
    return " ".join(dict.fromkeys(out))


def normalize_middot(text: str) -> Tuple[str, bool]:
    if not text:
        return text, False
    fixed = text.replace("・", "·")
    return fixed, (fixed != text)


def dedup_clauses(text: str, max_items: int = 5) -> str:
    """切分去重复读释义，规范间隔号，最多保留 max_items 个唯一义项。"""
    if not text:
        return ""
    norm = text.replace("・", "·").strip()
    semi_parts = [p.strip(" ；;、，\t\r\n") for p in re.split(r"[；;]+", norm)]
    semi_parts = [p for p in semi_parts if p]
    if not semi_parts:
        return ""

    # 若单段较长却内含 >=5 个逗号/顿号分句，内部也做一次去重
    expanded: List[str] = []
    for p in semi_parts:
        sub = [x.strip(" 、，") for x in re.split(r"[、，]+", p) if x.strip(" 、，")]
        if len(sub) >= 5 and len(set(sub)) < len(sub):
            seen_sub = list(dict.fromkeys(sub))[:max_items]
            expanded.append("、".join(seen_sub))
        else:
            expanded.append(p)

    # 先按精确串去重
    unique: List[str] = []
    seen_exact = set()
    for item in expanded:
        k = item.strip()
        if not k or k in seen_exact:
            continue
        seen_exact.add(k)
        unique.append(k)
        if len(unique) >= max_items:
            break
    return "；".join(unique)


def strip_bad_scripts(text: str, en_gloss: str = "") -> str:
    """移除残留俄文西里尔字母与日语假名并整理括号与标点。"""
    out = text.replace("・", "·")
    # 特例："将某物 окру住" -> "围绕/框住"（若句中恰好包含该片段）
    out = re.sub(r"[\u0400-\u04FF]+住", "围住", out)
    out = CYRILLIC_SPAN_RE.sub("", out)
    out = KANA_SPAN_RE.sub("", out)
    # 清理移除后残留的空括号/空引号/多余标点
    for pat in [
        r"（\s*[,，、/·]*\s*）",
        r"\(\s*[,，、/·]*\s*\)",
        r"“\s*”",
        r'"\s*"',
        r"\s+([，。；：、）\)])",
        r"的\s*(?=[（\(]|$)",
    ]:
        out = re.sub(pat, lambda m: m.group(1) if m.lastindex else "", out)
    out = re.sub(r"^[，、；：\s]+", "", out)
    out = re.sub(r"\s{2,}", " ", out).strip()
    if not out and en_gloss:
        return en_gloss
    return out


def extract_ecdict_backfill(
    en_map: Dict[str, str], en_gloss: str, lemma_lower: str
) -> Optional[str]:
    candidates: List[str] = []
    eg = (en_gloss or "").strip().lower()
    if eg:
        candidates.append(eg)
        no_paren = re.sub(r"\([^)]*\)", "", eg).strip(" .,;:")
        if no_paren:
            candidates.append(no_paren)
            no_article = re.sub(r"^(?:to|a|an|the)\s+", "", no_paren).strip()
            if no_article:
                candidates.append(no_article)
            first_word = no_article.split(",")[0].split(";")[0].strip()
            if first_word:
                candidates.append(first_word)
    if lemma_lower:
        candidates.append(lemma_lower)

    for key in dict.fromkeys(candidates):
        raw = en_map.get(key)
        if raw:
            first_seg = re.split(r"[\r\n；;]+", raw.strip())[0]
            cleaned = re.sub(r"^(?:[a-z]+\.\s*)+", "", first_seg, flags=re.IGNORECASE)
            cleaned = dedup_clauses(cleaned, max_items=5)
            if (
                cleaned
                and "原子序数" not in cleaned
                and "是一种化学元素" not in cleaned
                and not BAD_SCRIPT_RE.search(cleaned)
            ):
                return cleaned
    return None


def infer_gender_from_inflections_only(
    lemma_lower: str, forms: List[dict]
) -> Optional[str]:
    """
    严格仅依据 inflections_json 中的单数定指变位后缀判别 en/et，绝不用原词头后缀判别！
    Priority 1: COR 标签 "单数定指 (-en)" / "单数定指 (-et)"
    Priority 2: Kaikki 标签含 "definite" 且含 "singular"，且不含 indefinite/genitive/plural/噪声，且 form != lemma_lower
    """
    cor_en = False
    cor_et = False
    kaikki_en = False
    kaikki_et = False

    for item in forms:
        form_raw = (item.get("form") or "").strip()
        tag_raw = (item.get("tag") or "").strip()
        if not form_raw or form_raw == "-":
            continue
        if "'" in form_raw and "'" not in lemma_lower:
            continue
        form_low = form_raw.lower()
        tag_low = tag_raw.lower()
        if any(noise in tag_low for noise in NOISE_FORM_TAGS):
            continue
        if form_low in NOISE_FORMS:
            continue

        # Priority 1: COR explicit definite singular tag
        if "单数定指 (-en)" in tag_raw:
            if len(form_low) > len(lemma_lower) and form_low.endswith("en"):
                cor_en = True
            continue
        if "单数定指 (-et)" in tag_raw:
            if len(form_low) > len(lemma_lower) and form_low.endswith("et"):
                cor_et = True
            continue

        # Priority 2: Kaikki definite singular (must exclude "indefinite", "genitive", "plural")
        if (
            "definite" in tag_low
            and "singular" in tag_low
            and "indefinite" not in tag_low
            and "genitive" not in tag_low
            and "plural" not in tag_low
            and form_low != lemma_lower
            and len(form_low) > len(lemma_lower)
        ):
            if form_low.endswith("en") and not form_low.endswith("et"):
                kaikki_en = True
            elif form_low.endswith("et") and not form_low.endswith("en"):
                kaikki_et = True

    if cor_en and cor_et:
        return "en/et"
    if cor_en and not cor_et:
        return "en"
    if cor_et and not cor_en:
        return "et"

    if kaikki_en and kaikki_et:
        return "en/et"
    if kaikki_en and not kaikki_et:
        return "en"
    if kaikki_et and not kaikki_en:
        return "et"
    return None


def is_noise_inflection_item(form: str, tag: str) -> bool:
    f_low = (form or "").strip().lower()
    t_low = (tag or "").strip().lower()
    if f_low in NOISE_FORMS:
        return True
    return any(n in t_low for n in NOISE_FORM_TAGS)


def tag_priority(gram_tag: Optional[str]) -> Tuple[int, int]:
    """合并主键 (form_lower, lang, entry_id) 时保留最具可读性的 gram_tag（数值越小越优先）。"""
    t = (gram_tag or "").strip()
    tl = t.lower()
    if not t or tl == "inflected":
        return (4, len(t))
    if "form-of" in tl:
        return (3, len(t))
    if tl.startswith(("sb.", "vb.", "adj.", "adv.", "pron.", "præp.")):
        return (2, len(t))
    return (1, len(t))


# Step D: 补齐的 11 个独立词条 + 2 个复数挂靠词条 -> 13 条凑满 92/92
STANDALONE_TOPIC_ENTRIES = [
    {
        "topic_key": "TRANSIT",
        "lemma": "metro",
        "pos": "noun",
        "gender": "en",
        "ipa": "/ˈmeːtʁo/",
        "zh_summary": "哥本哈根无人驾驶地铁；地铁",
        "en_summary": "metro, underground railway, subway",
        "scene_note_zh": "哥本哈根无人驾驶地铁",
        "scene_note_en": "Copenhagen Metro",
        "senses": [
            {
                "pos": "noun",
                "zh": "地铁；城市地下铁（丹麦哥本哈根 24 小时无人驾驶地铁）",
                "en": "metro, subway, underground railway",
                "examples": [
                    {
                        "src": "Vi tager metroen til lufthavnen.",
                        "tr": "我们坐地铁去机场。",
                    }
                ],
            }
        ],
        "forms": [
            {"form": "metroen", "tag": "单数定指 (-en)"},
            {"form": "metroer", "tag": "复数不定指"},
            {"form": "metroerne", "tag": "复数定指"},
        ],
    },
    {
        "topic_key": "TRANSIT",
        "lemma": "rejsekort",
        "pos": "noun",
        "gender": "et",
        "ipa": "/ˈʁɑjsəˌkɒːd/",
        "zh_summary": "丹麦全国交通卡（上下车需刷卡 Check ind/ud）",
        "en_summary": "Danish national electronic transit smartcard",
        "scene_note_zh": "丹麦全国交通卡（上下车必刷 Check ind/ud）",
        "scene_note_en": "Danish transit smartcard",
        "senses": [
            {
                "pos": "noun",
                "zh": "丹麦全国通用交通智能卡（乘火车、地铁、公交上车刷 Check ind、下车必刷 Check ud）",
                "en": "Rejsekort, the Danish nationwide public transport smartcard",
                "examples": [
                    {
                        "src": "Husk at checke ud med dit rejsekort.",
                        "tr": "记得用你的交通卡刷卡出站。",
                    }
                ],
            }
        ],
        "forms": [
            {"form": "rejsekortet", "tag": "单数定指 (-et)"},
            {"form": "rejsekort", "tag": "复数不定指"},
            {"form": "rejsekortene", "tag": "复数定指"},
        ],
    },
    {
        "topic_key": "TRANSIT",
        "lemma": "forsinket",
        "pos": "adj",
        "gender": None,
        "ipa": "/fɒˈseŋɡəð/",
        "zh_summary": "晚点的；延误的；迟到的",
        "en_summary": "delayed, late, overdue",
        "scene_note_zh": "晚点 / 延误",
        "scene_note_en": "Delayed",
        "senses": [
            {
                "pos": "adj",
                "zh": "晚点的；延误的（车站屏幕常见广播词）",
                "en": "delayed, late",
                "examples": [
                    {
                        "src": "Toget til Aarhus er ti minutter forsinket.",
                        "tr": "开往奥胡斯的火车晚点十分钟。",
                    }
                ],
            }
        ],
        "forms": [
            {"form": "forsinkede", "tag": "复数/定指 (-e)"},
        ],
    },
    {
        "topic_key": "TRANSIT",
        "lemma": "aflyst",
        "pos": "adj",
        "gender": None,
        "ipa": "/ˈɑwˌlyːˀsd/",
        "zh_summary": "已取消的（班次、航班或会议）",
        "en_summary": "cancelled, called off",
        "scene_note_zh": "班次取消",
        "scene_note_en": "Cancelled",
        "senses": [
            {
                "pos": "adj",
                "zh": "已取消的（列车/航班/日程安排）",
                "en": "cancelled, called off",
                "examples": [
                    {
                        "src": "Afgangen klokken 14:10 er desværre aflyst.",
                        "tr": "14:10 发车的班次很遗憾已取消。",
                    }
                ],
            }
        ],
        "forms": [
            {"form": "aflyste", "tag": "复数/定指 (-e)"},
        ],
    },
    {
        "topic_key": "SHOPPING",
        "lemma": "udsalg",
        "pos": "noun",
        "gender": "et",
        "ipa": "/ˈuðˌsalˀ/",
        "zh_summary": "季末大减价；清仓特卖",
        "en_summary": "sale, clearance sale",
        "scene_note_zh": "季末大减价 / 折扣季",
        "scene_note_en": "Clearance sale",
        "senses": [
            {
                "pos": "noun",
                "zh": "大减价；清仓特卖（商店橱窗常见标志）",
                "en": "sale, clearance sale in a shop",
                "examples": [
                    {
                        "src": "Der er stort udsalg i butikken hele ugen.",
                        "tr": "这家店整周都在搞大减价。",
                    }
                ],
            }
        ],
        "forms": [
            {"form": "udsalget", "tag": "单数定指 (-et)"},
            {"form": "udsalg", "tag": "复数不定指"},
            {"form": "udsalgene", "tag": "复数定指"},
        ],
    },
    {
        "topic_key": "SHOPPING",
        "lemma": "skattefri",
        "pos": "adj",
        "gender": None,
        "ipa": "/ˈsɡadəˌfʁiːˀ/",
        "zh_summary": "免税的；退税的（Tax Free）",
        "en_summary": "tax-free, duty-free",
        "scene_note_zh": "免税 / 退税（Tax Free）",
        "scene_note_en": "Tax-free",
        "senses": [
            {
                "pos": "adj",
                "zh": "免税的；可办退税的（机场及商场退税）",
                "en": "tax-free, exempt from tax or duty",
                "examples": [
                    {
                        "src": "Kan jeg få en skattefri kvittering til lufthavnen?",
                        "tr": "请问可以给我开一张去机场办退税的凭单吗？",
                    }
                ],
            }
        ],
        "forms": [
            {"form": "skattefrit", "tag": "原级 (中性 -t)"},
            {"form": "skattefrie", "tag": "复数/定指 (-e)"},
        ],
    },
    {
        "topic_key": "ACADEMIC",
        "lemma": "oplæg",
        "pos": "noun",
        "gender": "et",
        "ipa": "/ˈɒbˌlɛɡ/",
        "zh_summary": "演讲报告；会议发言；草案提案",
        "en_summary": "presentation, talk, proposal, outline",
        "scene_note_zh": "演讲报告 / Presentation",
        "scene_note_en": "Presentation / talk",
        "senses": [
            {
                "pos": "noun",
                "zh": "报告；口头演讲（学术/项目会议发言）；讨论草案",
                "en": "presentation, talk, discussion paper",
                "examples": [
                    {
                        "src": "Tak for et rigtig spændende oplæg.",
                        "tr": "非常感谢这场精彩的报告。",
                    }
                ],
            }
        ],
        "forms": [
            {"form": "oplægget", "tag": "单数定指 (-et)"},
            {"form": "oplæg", "tag": "复数不定指"},
            {"form": "oplæggene", "tag": "复数定指"},
        ],
    },
    {
        "topic_key": "ACADEMIC",
        "lemma": "godkendt",
        "pos": "adj",
        "gender": None,
        "ipa": "/ˈɡoðˌkɛnˀd/",
        "zh_summary": "已批准的；审核通过的；合格的",
        "en_summary": "approved, passed, accepted",
        "scene_note_zh": "已批准 / 通过",
        "scene_note_en": "Approved / passed",
        "senses": [
            {
                "pos": "adj",
                "zh": "已批准的；经核准的；考试或审批通过的",
                "en": "approved, certified, passed",
                "examples": [
                    {
                        "src": "Projektet er nu godkendt af vejlederen.",
                        "tr": "该项目现已获导师批准。",
                    }
                ],
            }
        ],
        "forms": [
            {"form": "godkendte", "tag": "复数/定指 (-e)"},
        ],
    },
    {
        "topic_key": "EMERGENCY",
        "lemma": "lægevagten",
        "pos": "noun",
        "gender": "en",
        "ipa": "/ˈlɛːəˌvɑɡdn̩/",
        "zh_summary": "丹麦非工作时间急诊医疗热线（1813 / 70113131）",
        "en_summary": "Danish out-of-hours medical on-call service",
        "scene_note_zh": "丹麦非工作时间急诊医疗热线 (1813 / 70113131)",
        "scene_note_en": "Out-of-hours medical service",
        "senses": [
            {
                "pos": "noun",
                "zh": "丹麦夜间及周末值班急诊医生电话服务（首都大区拨 1813，其他大区拨地区值班热线）",
                "en": "the Danish out-of-hours emergency GP telephone service",
                "examples": [
                    {
                        "src": "Ring til lægevagten, før du tager på skadestuen.",
                        "tr": "去医院急诊室前请先致电值班医生热线。",
                    }
                ],
            }
        ],
        "forms": [
            {"form": "lægevagt", "tag": "单数不定指 (en)"},
        ],
    },
    {
        "topic_key": "EMERGENCY",
        "lemma": "mistet",
        "pos": "adj",
        "gender": None,
        "ipa": "/ˈmesdəð/",
        "zh_summary": "丢失的；遗失的",
        "en_summary": "lost, missing",
        "scene_note_zh": "丢失 / 遗失",
        "scene_note_en": "Lost",
        "senses": [
            {
                "pos": "adj",
                "zh": "丢失的；遗失的（护照/财物失窃求助常用词）",
                "en": "lost, missing",
                "examples": [
                    {
                        "src": "Jeg har mistet mit pas på hovedbanegården.",
                        "tr": "我在中央火车站把护照弄丢了。",
                    }
                ],
            }
        ],
        "forms": [
            {"form": "mistede", "tag": "复数/定指 (-e)"},
        ],
    },
    {
        "topic_key": "EMERGENCY",
        "lemma": "reception",
        "pos": "noun",
        "gender": "en",
        "ipa": "/ʁesɛbˈɕoːˀn/",
        "zh_summary": "酒店前台；接待处；服务台",
        "en_summary": "reception, front desk",
        "scene_note_zh": "酒店前台",
        "scene_note_en": "Hotel reception",
        "senses": [
            {
                "pos": "noun",
                "zh": "接待处；酒店或医院前台服务台",
                "en": "reception desk, front desk",
                "examples": [
                    {
                        "src": "Du kan hente nøglekortet i receptionen.",
                        "tr": "你可以在前台领取房卡。",
                    }
                ],
            }
        ],
        "forms": [
            {"form": "receptionen", "tag": "单数定指 (-en)"},
            {"form": "receptioner", "tag": "复数不定指"},
            {"form": "receptionerne", "tag": "复数定指"},
        ],
    },
]

PLURAL_LINKED_TOPICS = [
    {
        "topic_key": "DINING",
        "base_lemma": "frikadelle",
        "scene_note_zh": "丹麦传统香煎肉丸（frikadeller）",
        "scene_note_en": "Danish meatballs (frikadeller)",
    },
    {
        "topic_key": "SHOPPING",
        "base_lemma": "krone",
        "scene_note_zh": "丹麦克朗 DKK（kroner）",
        "scene_note_en": "Danish kroner (kroner)",
    },
]


def polish_database(db_path: str) -> None:
    if not os.path.exists(db_path):
        raise FileNotFoundError(f"数据库不存在: {db_path}")

    db_dir = os.path.dirname(os.path.abspath(db_path))
    gz_path = db_path + ".gz"
    manifest_path = os.path.join(db_dir, "dk_lexicon_manifest.json")

    conn = sqlite3.connect(db_path)
    cur = conn.cursor()

    cur.execute("PRAGMA temp_store = MEMORY")
    cur.execute("PRAGMA cache_size = -65536")

    # 预加载同库 ECDICT 英汉索引用于拦截回填
    en_ecdict_map: Dict[str, str] = {}
    for lemma_low, zh_sum in cur.execute(
        "SELECT lemma_lower, zh_summary FROM entries WHERE lang = 'en' ORDER BY freq_rank ASC"
    ):
        if lemma_low and zh_sum and lemma_low not in en_ecdict_map:
            en_ecdict_map[lemma_low] = zh_sum

    gender_fixed = 0
    deduped_entries = 0
    intercepted_senses = 0
    ecdict_backfilled = 0
    fallback_element_fixed = 0
    middot_fixed_entries = 0
    cleaned_infl_json_entries = 0
    fts_dirty_ids: List[int] = []

    rows = cur.execute(
        """
        SELECT id, lemma, lemma_lower, pos, gender, zh_summary, en_summary, senses_json, inflections_json
        FROM entries WHERE lang = 'da'
        """
    ).fetchall()

    entry_updates = []
    for eid, lemma, lemma_lower, pos, gender, zh_sum, en_sum, senses_raw, infl_raw in rows:
        new_gender = gender
        new_infl_raw = infl_raw
        parsed_forms: List[dict] = []

        if infl_raw:
            try:
                parsed_forms = json.loads(infl_raw)
            except Exception:
                parsed_forms = []

        # Step A: 严格仅按单数定指变位后缀纠偏名词 en/et（若 Kaikki 明确为双性 en/et 且推不出新双性则予以保留）
        if pos == "noun" and parsed_forms:
            inferred = infer_gender_from_inflections_only(lemma_lower, parsed_forms)
            if inferred is not None and inferred != gender:
                if gender != "en/et":
                    new_gender = inferred

        # Step C (part 1): 滤除 inflections_json 中 inflection-template / table-tags / class 噪声
        if parsed_forms:
            cleaned_forms: List[dict] = []
            seen_form_pairs = set()
            had_noise = False
            for fm in parsed_forms:
                f_val = (fm.get("form") or "").strip()
                t_val = (fm.get("tag") or "").strip()
                if is_noise_inflection_item(f_val, t_val):
                    had_noise = True
                    continue
                pair_k = (f_val.lower(), t_val)
                if pair_k not in seen_form_pairs:
                    seen_form_pairs.add(pair_k)
                    cleaned_forms.append({"form": f_val, "tag": t_val})
            if had_noise or len(cleaned_forms) != len(parsed_forms):
                cleaned_infl_json_entries += 1
                new_infl_raw = (
                    json.dumps(cleaned_forms, ensure_ascii=False)
                    if cleaned_forms
                    else None
                )

        # Step B: 去重复读义项 + 规整 "・"->"·" + 拦截化学幻觉/俄日字符并回填 ECDICT
        try:
            senses = json.loads(senses_raw) if senses_raw else []
        except Exception:
            senses = []

        senses_changed = False
        entry_had_interception = False
        entry_had_dedup = False
        entry_had_middot = False

        for s in senses:
            zh_orig = (s.get("zh") or "").strip()
            en_g = (s.get("en") or "").strip()
            zh_work = zh_orig

            zh_work, mid1 = normalize_middot(zh_work)
            if mid1:
                entry_had_middot = True

            is_bad_chem = (
                "是一种化学元素" in zh_work
                or ("原子序数" in zh_work and en_g.lower() != "atomic number")
            )
            is_bad_script = bool(BAD_SCRIPT_RE.search(zh_work))

            if is_bad_chem or is_bad_script:
                intercepted_senses += 1
                entry_had_interception = True
                backfill = extract_ecdict_backfill(en_ecdict_map, en_g, lemma_lower)
                if backfill:
                    zh_work = backfill
                    ecdict_backfilled += 1
                elif is_bad_chem or lemma_lower in ELEMENT_FALLBACK_ZH or en_g.lower() in ELEMENT_FALLBACK_ZH:
                    elem_zh = (
                        ELEMENT_FALLBACK_ZH.get(en_g.lower())
                        or ELEMENT_FALLBACK_ZH.get(lemma_lower)
                    )
                    if elem_zh:
                        zh_work = elem_zh
                        fallback_element_fixed += 1
                    else:
                        zh_work = re.sub(r"（[^）]*(?:原子序数|化学元素)[^）]*）", "", zh_work)
                        zh_work = strip_bad_scripts(zh_work, en_g)
                else:
                    zh_work = strip_bad_scripts(zh_work, en_g)

            deduped_zh = dedup_clauses(zh_work, max_items=5)
            if deduped_zh != zh_orig:
                if not entry_had_interception and deduped_zh != zh_work:
                    entry_had_dedup = True
                # 检测原本是否含重复分句
                orig_parts = [
                    p.strip()
                    for p in re.split(r"[；;]+", zh_orig.replace("・", "·"))
                    if p.strip()
                ]
                if len(orig_parts) > 5 or len(set(orig_parts)) < len(orig_parts):
                    entry_had_dedup = True
                s["zh"] = deduped_zh
                senses_changed = True

            for ex in s.get("examples", []):
                tr_orig = ex.get("tr") or ""
                tr_norm, mid_ex = normalize_middot(tr_orig)
                if mid_ex:
                    entry_had_middot = True
                    senses_changed = True
                if BAD_SCRIPT_RE.search(tr_norm):
                    tr_norm = strip_bad_scripts(tr_norm, "")
                    senses_changed = True
                ex["tr"] = tr_norm

        new_senses_raw = (
            json.dumps(senses, ensure_ascii=False) if senses_changed else senses_raw
        )

        # 同步清理 zh_summary
        zh_sum_orig = zh_sum or ""
        zh_sum_norm, mid_sum = normalize_middot(zh_sum_orig)
        if mid_sum:
            entry_had_middot = True

        if lemma_lower == "havn" and "polyhedr" not in (en_sum or "").lower():
            zh_sum_norm = re.sub(r"^多面体[；;\s]*", "", zh_sum_norm)

        sum_is_dirty = (
            entry_had_interception
            or "是一种化学元素" in zh_sum_norm
            or ("原子序数" in zh_sum_norm and lemma_lower != "atomnummer")
            or bool(BAD_SCRIPT_RE.search(zh_sum_norm))
        )
        if sum_is_dirty:
            sense_zhs = [s.get("zh", "").strip() for s in senses if s.get("zh", "").strip()]
            new_zh_sum = dedup_clauses("；".join(sense_zhs), max_items=5)[:180]
        else:
            orig_sum_parts = [
                p.strip() for p in re.split(r"[；;]+", zh_sum_norm) if p.strip()
            ]
            if len(orig_sum_parts) > 5 or len(set(orig_sum_parts)) < len(orig_sum_parts):
                entry_had_dedup = True
            candidate_sum = dedup_clauses("；".join(orig_sum_parts), max_items=5)
            # 若原 summary 是长串重复被 180 字符硬截断，确保末尾不留半截残句
            if len(zh_sum_orig) >= 175 and len(orig_sum_parts) <= 5:
                sense_zhs = [s.get("zh", "").strip() for s in senses if s.get("zh", "").strip()]
                if sense_zhs:
                    candidate_sum = dedup_clauses("；".join(sense_zhs), max_items=5)
            new_zh_sum = candidate_sum[:180]

        if new_gender != gender:
            gender_fixed += 1
        if entry_had_dedup:
            deduped_entries += 1
        if entry_had_middot:
            middot_fixed_entries += 1

        if (
            new_gender != gender
            or new_zh_sum != zh_sum_orig
            or new_senses_raw != senses_raw
            or new_infl_raw != infl_raw
        ):
            entry_updates.append(
                (new_gender, new_zh_sum, new_senses_raw, new_infl_raw, eid)
            )
            if new_zh_sum != zh_sum_orig:
                fts_dirty_ids.append(eid)

    if entry_updates:
        cur.executemany(
            """
            UPDATE entries
            SET gender = ?, zh_summary = ?, senses_json = ?, inflections_json = ?
            WHERE id = ?
            """,
            entry_updates,
        )

    # 同步将在 Step D 之后统一以 Android 原生 FTS4 (unicode61) 全量重建并 optimize entries_fts
    _ = fts_dirty_ids

    # Step C (part 2): 重建 inflections (WITHOUT ROWID) 表，滤除噪声并改主键为 (form_lower, lang, entry_id)
    dedup_infl: Dict[Tuple[str, str, int], Tuple[str, str]] = {}
    infl_noise_removed = 0
    for f_low, f_ascii, lang, eid, gtag in cur.execute(
        "SELECT form_lower, form_ascii, lang, entry_id, gram_tag FROM inflections"
    ):
        if is_noise_inflection_item(f_low, gtag or ""):
            infl_noise_removed += 1
            continue
        k = (f_low, lang, eid)
        cur_best = dedup_infl.get(k)
        new_tag = (gtag or "").strip()
        if cur_best is None or tag_priority(new_tag) < tag_priority(cur_best[1]):
            dedup_infl[k] = (f_ascii or fold_ascii_btree(f_low), new_tag)

    cur.executescript(
        """
        DROP INDEX IF EXISTS idx_inflections_ascii;
        DROP TABLE IF EXISTS inflections_new;
        CREATE TABLE inflections_new (
            form_lower TEXT NOT NULL,
            form_ascii TEXT NOT NULL,
            lang TEXT NOT NULL,
            entry_id INTEGER NOT NULL,
            gram_tag TEXT,
            PRIMARY KEY (form_lower, lang, entry_id)
        ) WITHOUT ROWID;
        """
    )
    cur.executemany(
        "INSERT INTO inflections_new(form_lower, form_ascii, lang, entry_id, gram_tag) VALUES (?,?,?,?,?)",
        [
            (f_low, f_ascii, lang, eid, gtag)
            for (f_low, lang, eid), (f_ascii, gtag) in dedup_infl.items()
        ],
    )
    cur.executescript(
        """
        DROP TABLE inflections;
        ALTER TABLE inflections_new RENAME TO inflections;
        CREATE INDEX idx_inflections_ascii ON inflections(form_ascii);
        """
    )

    # Step D: 补齐五大场景缺失的 13 词凑满 92/92（11 独立词条 + 2 复数挂靠），同步写入 entries_fts
    max_eid = cur.execute("SELECT COALESCE(MAX(id), 0) FROM entries").fetchone()[0]
    topic_added = 0
    entries_added = 0

    def ensure_topic_item(
        topic_key: str, entry_id_val: int, note_zh: str, note_en: str
    ) -> None:
        nonlocal topic_added
        exists = cur.execute(
            "SELECT 1 FROM topic_items WHERE topic_key = ? AND entry_id = ? AND scene_note_en = ?",
            (topic_key, entry_id_val, note_en),
        ).fetchone()
        if exists:
            return
        # 同时检查同一 (topic_key, entry_id) 避免重复挂同一词条
        exists_eid = cur.execute(
            "SELECT 1 FROM topic_items WHERE topic_key = ? AND entry_id = ?",
            (topic_key, entry_id_val),
        ).fetchone()
        if exists_eid:
            return
        next_ord = (
            cur.execute(
                "SELECT COALESCE(MAX(sort_order), 0) + 1 FROM topic_items WHERE topic_key = ?",
                (topic_key,),
            ).fetchone()[0]
        )
        cur.execute(
            "INSERT INTO topic_items(topic_key, sort_order, entry_id, scene_note_zh, scene_note_en) VALUES (?,?,?,?,?)",
            (topic_key, next_ord, entry_id_val, note_zh, note_en),
        )
        topic_added += 1

    for spec in STANDALONE_TOPIC_ENTRIES:
        lemma = spec["lemma"]
        lemma_low = lemma.lower()
        pos = spec["pos"]
        existing = cur.execute(
            "SELECT id FROM entries WHERE lang = 'da' AND lemma_lower = ? AND pos = ?",
            (lemma_low, pos),
        ).fetchone()
        if existing:
            eid_target = existing[0]
        else:
            max_eid += 1
            eid_target = max_eid
            entries_added += 1
            ascii_b = fold_ascii_btree(lemma)
            ascii_f = fold_ascii_fts(lemma)
            zh_s = spec["zh_summary"]
            en_s = spec["en_summary"]
            cur.execute(
                "INSERT INTO entries VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                (
                    eid_target,
                    "da",
                    lemma,
                    lemma_low,
                    ascii_b,
                    pos,
                    spec["gender"],
                    spec["ipa"],
                    55,
                    "DKApp-Curated,Survival",
                    zh_s,
                    en_s,
                    json.dumps(spec["senses"], ensure_ascii=False),
                    json.dumps(spec["forms"], ensure_ascii=False),
                    None,
                    None,
                ),
            )
            cur.execute(
                "INSERT INTO entries_fts(rowid, lemma, search_ascii, zh_tokens, en_summary) VALUES (?,?,?,?,?)",
                (eid_target, lemma, ascii_f, cjk_index_tokens(zh_s), en_s),
            )
            for fm in spec["forms"]:
                fl = fm["form"].lower()
                if fl != lemma_low:
                    cur.execute(
                        "INSERT OR IGNORE INTO inflections(form_lower, form_ascii, lang, entry_id, gram_tag) VALUES (?,?,?,?,?)",
                        (fl, fold_ascii_btree(fl), "da", eid_target, fm["tag"]),
                    )
        ensure_topic_item(
            spec["topic_key"], eid_target, spec["scene_note_zh"], spec["scene_note_en"]
        )

    for link in PLURAL_LINKED_TOPICS:
        row = cur.execute(
            "SELECT id FROM entries WHERE lang = 'da' AND lemma_lower = ? AND pos = 'noun' LIMIT 1",
            (link["base_lemma"].lower(),),
        ).fetchone()
        if row:
            ensure_topic_item(
                link["topic_key"],
                row[0],
                link["scene_note_zh"],
                link["scene_note_en"],
            )

    # Step D2: 统一将 entries_fts 重建为 Android SQLite 原生支持的 FTS4 (tokenize=unicode61) 并优化倒排索引
    cur.execute("DROP TABLE IF EXISTS entries_fts")
    cur.execute(
        """
        CREATE VIRTUAL TABLE entries_fts USING fts4(
            lemma,
            search_ascii,
            zh_tokens,
            en_summary,
            tokenize=unicode61
        )
        """
    )
    fts_rows_rebuild = []
    for eid_val, lm_val, zs_val, es_val in cur.execute(
        "SELECT id, lemma, zh_summary, en_summary FROM entries ORDER BY id"
    ):
        fts_rows_rebuild.append(
            (
                eid_val,
                lm_val,
                fold_ascii_fts(lm_val),
                cjk_index_tokens(zs_val or ""),
                es_val or "",
            )
        )
    cur.executemany(
        "INSERT INTO entries_fts(docid, lemma, search_ascii, zh_tokens, en_summary) VALUES (?,?,?,?,?)",
        fts_rows_rebuild,
    )
    cur.execute("INSERT INTO entries_fts(entries_fts) VALUES('optimize')")

    # 更新 meta 表
    now_iso = datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds")
    cur.execute(
        "INSERT OR REPLACE INTO meta(key, value) VALUES ('schema_version', '2')"
    )
    cur.execute(
        "INSERT OR REPLACE INTO meta(key, value) VALUES ('fts_engine', 'fts4_unicode61')"
    )
    cur.execute(
        "INSERT OR REPLACE INTO meta(key, value) VALUES ('builder', 'DKApp-P6-Colab-A100-SeedX-PPO-7B-v2-polished')"
    )
    cur.execute(
        "INSERT OR REPLACE INTO meta(key, value) VALUES ('polished_at', ?)",
        (now_iso,),
    )

    conn.commit()
    cur.execute("VACUUM")
    qc = cur.execute("PRAGMA quick_check").fetchall()
    conn.close()

    if qc != [("ok",)]:
        raise RuntimeError(f"PRAGMA quick_check 失败: {qc}")

    # Step E: 重压 .db.gz 并刷新 dk_lexicon_manifest.json
    with open(db_path, "rb") as f_in, gzip.open(gz_path + ".tmp", "wb", compresslevel=6) as f_out:
        shutil.copyfileobj(f_in, f_out)
    os.replace(gz_path + ".tmp", gz_path)

    h = hashlib.sha256()
    with open(db_path, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    sha_hex = h.hexdigest()
    size_bytes = os.path.getsize(db_path)
    gz_bytes = os.path.getsize(gz_path)

    with open(manifest_path, "w", encoding="utf-8") as mf:
        json.dump(
            {
                "file": os.path.basename(db_path),
                "size_bytes": size_bytes,
                "sha256": sha_hex,
                "gz_size_bytes": gz_bytes,
                "schema_version": 2,
                "polished_at": now_iso,
            },
            mf,
            indent=2,
            ensure_ascii=False,
        )

    print("=== POLISH COMPLETE ===")
    print(f"  1) en/et gender fixed rows         : {gender_fixed:,}")
    print(f"  2) repetition-deduped da entries    : {deduped_entries:,}")
    print(f"     intercepted chem/script senses   : {intercepted_senses:,} (ECDICT={ecdict_backfilled:,}, elem_fallback={fallback_element_fixed:,})")
    print(f"     middot (・ -> ·) fixed entries   : {middot_fixed_entries:,}")
    print(f"     FTS5 zh_tokens synced entries    : {len(fts_dirty_ids):,}")
    print(f"  3) inflections_json noise cleaned   : {cleaned_infl_json_entries:,}")
    print(f"     inflections rows noise removed   : {infl_noise_removed:,}")
    print(f"     inflections PK=(form_lower,lang,entry_id) rows: {len(dedup_infl):,}")
    print(f"  4) survival entries/topics added    : +{entries_added} entries, +{topic_added} topic_items")
    print(f"  5) quick_check={qc[0][0]} | db={size_bytes/1024/1024:.2f} MB ({size_bytes:,} B)")
    print(f"     gz={gz_bytes/1024/1024:.2f} MB ({gz_bytes:,} B) | sha256={sha_hex}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="DKApp P6 本地无损词库清洗与索引精修")
    parser.add_argument("--db", default=DEFAULT_DB_PATH, help="目标 dk_lexicon_full.db 路径")
    args = parser.parse_args()
    polish_database(args.db)
