#!/usr/bin/env python3
"""
DKApp P19 Task A1: Build License-Isolated Danish Proper Noun Sidecar Databases.

Outputs (to `dkapp_p6_lexicon/`, gitignored):
  1. `dk_proper_nouns_core.db` (+ `.sha256`) — CC0 (Wikidata) + CC BY 4.0 (GeoNames DK / optional DAR), <= 25 MB.
     Contains `use_in_mt_glossary = 1` curated drift-prone exonym subset (300..1500 entries, excluding head cities).
  2. `dk_proper_nouns_off_aux.db` (+ `.sha256`) — ODbL-1.0 (OpenFoodFacts DK brands), physically isolated.
     Strictly hard-locked `use_in_mt_glossary = 0`.

NEVER modifies `dk_lexicon_full_p14.db`, `dk_lexicon_da_256d.emb`, or `dk_ocr_aux.db`.
NEVER mixes OSM (ODbL) into `dk_proper_nouns_core.db`.
"""

from __future__ import annotations

import argparse
import datetime
import hashlib
import io
import json
import os
import re
import sqlite3
import sys
import time
import urllib.parse
import urllib.request
import zipfile
from pathlib import Path
from typing import Any, Dict, Iterable, List, Mapping, Optional, Sequence, Set, Tuple

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent

SCHEMA_VERSION = "dkapp_proper_nouns_v1"

# Exact 10 canonical categories aligned with P18 `p18_ref_annotations.json` v2
CANONICAL_CATEGORIES: Tuple[Tuple[int, str, str], ...] = (
    (1, "brand", "品牌"),
    (2, "sub_brand_or_product_line", "子品牌/产品线"),
    (3, "business_or_venue", "商户/餐厅/场所"),
    (4, "company", "公司/企业"),
    (5, "place_or_geography", "地名/街道/地理实体"),
    (6, "transit_line_or_station", "交通线路/站点"),
    (7, "person", "人名"),
    (8, "organization_or_event", "机构/赛事/项目"),
    (9, "scientific_name_or_cultivar", "生物拉丁学名/农作物品种"),
    (10, "url_or_code", "网址/代码/制度标识"),
)

CAT_EN_TO_ID = {en: cid for cid, en, _ in CANONICAL_CATEGORIES}

# Head countries & major cities reliably translated zero-shot by Hy-MT3 (Patch #3b: NEVER in MT glossary)
HEAD_CITIES_AND_COUNTRIES_EXCLUDED_FROM_MT: frozenset[str] = frozenset({
    "danmark", "danmarks", "københavn", "københavns", "copenhagen",
    "aarhus", "århus", "odense", "roskilde", "aalborg", "ålborg", "esbjerg",
    "frederiksberg", "vejle", "kolding", "randers", "horsens",
    "sverige", "norge", "tyskland", "europa", "grønland", "færøerne",
    "eu", "usa", "kina", "frankrig", "italien", "spanien", "holland", "polen",
})

# Curated fallback / seed drift-prone Danish exonyms (all verified non-literal Chinese exonyms, no head cities/brands)
CURATED_DRIFT_EXONYMS: Dict[str, Tuple[str, int, str]] = {
    "rødovre": ("Rødovre", 5, "勒藻厄"),
    "limfjorden": ("Limfjorden", 5, "利姆峡湾"),
    "hillerød": ("Hillerød", 5, "希勒勒"),
    "helsingør": ("Helsingør", 5, "赫尔辛格"),
    "køge": ("Køge", 5, "克厄"),
    "sønderborg": ("Sønderborg", 5, "森讷堡"),
    "næstved": ("Næstved", 5, "奈斯特韦兹"),
    "hørsholm": ("Hørsholm", 5, "赫斯霍尔姆"),
    "lyngby": ("Lyngby", 5, "灵比"),
    "frederikssund": ("Frederikssund", 5, "腓特烈松"),
    "christiansborg": ("Christiansborg", 5, "克里斯蒂安堡"),
    "øresund": ("Øresund", 5, "厄勒海峡"),
    "øresundsbroen": ("Øresundsbroen", 5, "厄勒海峡大桥"),
    "storebælt": ("Storebælt", 5, "大贝尔特海峡"),
    "storebæltsbroen": ("Storebæltsbroen", 5, "大贝尔特桥"),
    "lillebælt": ("Lillebælt", 5, "小贝尔特海峡"),
    "kattegat": ("Kattegat", 5, "卡特加特海峡"),
    "skagerrak": ("Skagerrak", 5, "斯卡格拉克海峡"),
    "bornholm": ("Bornholm", 5, "博恩霍尔姆岛"),
    "lolland": ("Lolland", 5, "洛兰岛"),
    "falster": ("Falster", 5, "法尔斯特岛"),
    "sjælland": ("Sjælland", 5, "西兰岛"),
    "jylland": ("Jylland", 5, "日德兰半岛"),
    "fyn": ("Fyn", 5, "菲英岛"),
    "langeland": ("Langeland", 5, "朗厄兰岛"),
    "samsø": ("Samsø", 5, "萨姆索岛"),
    "ærø": ("Ærø", 5, "艾尔岛"),
    "fanø": ("Fanø", 5, "凡岛"),
    "rømø": ("Rømø", 5, "勒姆岛"),
    "læsø": ("Læsø", 5, "莱斯岛"),
    "anholt": ("Anholt", 5, "安霍尔特岛"),
    "christianshavn": ("Christianshavn", 5, "克里斯蒂安港"),
    "nørrebro": ("Nørrebro", 5, "诺雷布罗"),
    "vesterbro": ("Vesterbro", 5, "韦斯特布罗"),
    "østerbro": ("Østerbro", 5, "厄斯特布罗"),
    "valby": ("Valby", 5, "瓦尔比"),
    "vanløse": ("Vanløse", 5, "万洛瑟"),
    "brønshøj": ("Brønshøj", 5, "布伦斯霍伊"),
    "tårnby": ("Tårnby", 5, "托恩比"),
    "dragør": ("Dragør", 5, "德拉厄"),
    "glostrup": ("Glostrup", 5, "格洛斯楚普"),
    "ballerup": ("Ballerup", 5, "巴勒鲁普"),
    "herlev": ("Herlev", 5, "海莱乌"),
    "gentofte": ("Gentofte", 5, "根措夫特"),
    "gladsaxe": ("Gladsaxe", 5, "格拉德萨克瑟"),
    "albertslund": ("Albertslund", 5, "阿尔贝茨隆"),
    "taastrup": ("Taastrup", 5, "托斯楚普"),
    "ishøj": ("Ishøj", 5, "伊斯霍伊"),
    "solrød": ("Solrød", 5, "索尔勒"),
    "korsør": ("Korsør", 5, "科瑟"),
    "slagelse": ("Slagelse", 5, "斯拉厄尔瑟"),
    "kalundborg": ("Kalundborg", 5, "卡伦堡"),
    "holbæk": ("Holbæk", 5, "霍尔贝克"),
    "ringsted": ("Ringsted", 5, "灵斯泰兹"),
    "sorø": ("Sorø", 5, "索勒"),
    "vordingborg": ("Vordingborg", 5, "沃丁堡"),
    "nyborg": ("Nyborg", 5, "尼堡"),
    "svendborg": ("Svendborg", 5, "斯文堡"),
    "middelfart": ("Middelfart", 5, "米泽尔法特"),
    "nyhavn": ("Nyhavn", 5, "新港"),
    "rådhuspladsen": ("Rådhuspladsen", 5, "市政厅广场"),
    "vestamager": ("Vestamager", 5, "西阿迈厄"),
    "birkerød": ("Birkerød", 5, "比克勒"),
    "humlebæk": ("Humlebæk", 5, "胡姆勒拜克"),
    "grindsted": ("Grindsted", 5, "格林斯泰兹"),
    "kastrup": ("Kastrup", 5, "凯斯楚普"),
    "klampenborg": ("Klampenborg", 5, "克兰彭堡"),
    "fredensborg": ("Fredensborg", 5, "弗雷登斯堡"),
    "fredensborg slot": ("Fredensborg Slot", 5, "和平宫"),
    "kronborg": ("Kronborg", 5, "克伦堡"),
    "hjørring": ("Hjørring", 5, "约灵"),
    "frederikshavn": ("Frederikshavn", 5, "腓特烈港"),
    "thisted": ("Thisted", 5, "齐斯泰兹"),
    "viborg": ("Viborg", 5, "维堡"),
    "silkeborg": ("Silkeborg", 5, "锡尔克堡"),
    "herning": ("Herning", 5, "海宁"),
    "holstebro": ("Holstebro", 5, "霍尔斯特布罗"),
    "ringkøbing": ("Ringkøbing", 5, "灵克宾"),
    "ribe": ("Ribe", 5, "里伯"),
    "haderslev": ("Haderslev", 5, "哈泽斯莱乌"),
    "aabenraa": ("Aabenraa", 5, "奥本罗"),
    "billund": ("Billund", 5, "比隆"),
    "fredericia": ("Fredericia", 5, "腓特烈西亚"),
    "nordjylland": ("Nordjylland", 5, "北日德兰"),
    "midtjylland": ("Midtjylland", 5, "中日德兰"),
    "syddanmark": ("Syddanmark", 5, "南丹麦"),
    "region hovedstaden": ("Region Hovedstaden", 5, "首都大区"),
    "nørreport": ("Nørreport", 6, "诺雷波特"),
    "københavn h": ("København H", 6, "哥本哈根中央车站"),
    "københavns lufthavn": ("Københavns Lufthavn", 6, "哥本哈根机场"),
    "kongens nytorv": ("Kongens Nytorv", 6, "国王新广场"),
    "østerport": ("Østerport", 6, "东门站"),
    "vesterport": ("Vesterport", 6, "西门站"),
    "dybbølsbro": ("Dybbølsbro", 6, "迪伯尔斯布罗"),
    "ny ellebjerg": ("Ny Ellebjerg", 6, "新埃勒比约"),
    "flintholm": ("Flintholm", 6, "弗林特霍尔姆"),
    "sundhedsstyrelsen": ("Sundhedsstyrelsen", 8, "丹麦卫生局"),
    "skattestyrelsen": ("Skattestyrelsen", 8, "丹麦税务局"),
    "rigshospitalet": ("Rigshospitalet", 8, "丹麦国家医院"),
}

EXCLUDED_BAD_ENTITIES: frozenset[str] = frozenset({
    "horserød fængsel",
    "horserød lejr",
    "haderlev",
})

LANDMARK_STREET_WHITELIST: frozenset[str] = frozenset({
    "nyhavn",
    "kongens nytorv",
    "rådhuspladsen",
    "kongens nytorv station",
    "rådhuspladsen station",
})

BANNED_CALQUE_EXONYM_KEYS: frozenset[str] = frozenset({
    "brødeskov station",
    "svanemøllen station",
    "lergravsparken station",
    "mørdrup station",
    "åmarken station",
    "ryparken",
    "fasanvej station",
    "kildebakke station",
    "kildedal station",
    "kratbjerg station",
    "skovbrynet station",
    "stengården station",
    "hareskov station",
    "gammel strand",
    "gammel strand station",
    "forum station",
    "frihavnens station",
    "friheden station",
    "station hof",
    "trianglen station",
    "langgade station",
    "skjolds plads station",
    "vibenshus runddel station",
    "aksel møllers have",
    "aksel møllers have station",
    "festivalpladsen trinbræt",
    "indre østerbro",
    "elleore",
    "skagensmalerne",
    "rødding",
    "horns rev",
    "bjørnø",
})

_STREET_OR_SQUARE_RE = re.compile(
    r"(?:gade|vej|all[eé]|stræde|plads|torv|torvet|runddel|boulevard|voldgade|landevejen?)$",
    re.IGNORECASE,
)

# Curated Danish supermarket & food packaging brands for `dk_proper_nouns_off_aux.db` (ODbL-1.0)
CURATED_OFF_DK_BRANDS: Tuple[Tuple[str, int], ...] = (
    ("REMA 1000", 1), ("ØGO", 2), ("Arla", 1), ("Lurpak", 1), ("Salling", 1),
    ("Rynkeby", 1), ("TØRST", 2), ("Kohberg", 1), ("Irma", 1),
    ("Føtex", 1), ("Bilka", 1), ("Fakta", 1), ("365discount", 1), ("Meny", 1),
    ("Kvickly", 1), ("SuperBrugsen", 1), ("Dagli'Brugsen", 1), ("Coop", 1),
    ("Änglamark", 1), ("Castello", 1), ("Toms", 1), ("Haribo", 1), ("Carlsberg", 1),
    ("Tuborg", 1), ("Faxe Kondi", 2), ("KiMs", 1), ("Taffel", 1), ("Bähncke", 1),
    ("Beauvais", 1), ("Stryhns", 1), ("Løgismose", 1), ("Thise", 1),
    ("Naturmælk", 1), ("Urtekram", 1), ("Schulstad", 1), ("Pågen", 1),
    ("Wasa", 1), ("Karolines Køkken", 2), ("Cheasy", 2), ("Yoggy", 2),
    ("Cocio", 1), ("Matilde", 2), ("Kærgården", 1), ("Bakkedal", 1),
    ("Becel", 1), ("Merrild", 1), ("Gevalia", 1), ("Bki", 1), ("Peter Larsen", 1),
    ("Odense Marcipan", 1), ("Anthon Berg", 1), ("Galle & Jessen", 1),
    ("Kims", 1), ("Tulip", 1), ("Gøl", 1), ("Steff Houlberg", 1), ("Aalbæk", 1),
    ("Hanegal", 1), ("Den Grønne Slagter", 1), ("Graasten", 1), ("K-Salat", 1),
    ("Amanda Seafoods", 1), ("Glyngøre", 1), ("Royal Greenland", 1),
    ("Dr. Oetker", 1), ("Knorr", 1), ("Santa Maria", 1), ("Barilla", 1),
    ("De Cecco", 1), ("Mutti", 1), ("Heinz", 1), ("Hellmann's", 1),
    ("Riberhus", 1), ("Danbo", 2), ("Havarti", 2), ("Buko", 1),
    ("Philadelphia", 1), ("Kerrygold", 1), ("Oatly", 1), ("Alpro", 1),
    ("Naturli'", 1), ("Valsemøllen", 1), ("Amo", 1), ("Finax", 1),
    ("Ota Solgryn", 2), ("Havrefras", 2), ("Rynkeby 100%", 2), ("God Morgen", 1),
    ("Innocent", 1), ("Nikoline", 1), ("Jolly Cola", 2), ("Royal Unibrew", 4),
    ("Albani", 1), ("Mikkeller", 1), ("To Øl", 1),
    ("Jacobsen", 2), ("Somersby", 1), ("Cult", 1), ("Booster", 2),
    ("Faxe", 1), ("Egekilde", 1), ("Kildevæld", 1), ("Ramlösa", 1),
    ("Premieur", 2), ("Princip", 2), ("Budget", 2), ("X-tra", 2),
    ("Vores", 2), ("Levevis", 2), ("Smag Forskellen", 2), ("Gestus", 2),
    ("First Price", 2), ("Skarø", 1), ("Hansens Is", 1), ("Premier Is", 1),
    ("Frisko", 1), ("Magnum", 2), ("Cornetto", 2), ("Lakrids by Bülow", 1),
    ("Summerbird", 1), ("Sv. Michelsen", 1), ("Spangsberg", 1),
    ("Karen Volf", 1), ("Bisca", 1), ("Kelsen", 1), ("Royal Dansk", 1),
)

_CJK_CHARS_RE = re.compile(r"[\u4e00-\u9fff]")
_LATIN_CHARS_RE = re.compile(r"[A-Za-zÆØÅæøå]")
_PARENS_SUFFIX_RE = re.compile(r"\s*[\(（][^\)）]*[\)）]\s*$")
_MULTI_WS_RE = re.compile(r"\s+")
_VALID_KEY_RE = re.compile(r"^[a-z0-9æøåäöüéèêëàáâîïôóòûúùüýÿçñß\s\-'&./]+$")

_TRAD_TO_SIMP: Dict[str, str] = {
    "奧": "奥", "羅": "罗", "爾": "尔", "車": "车", "島": "岛", "東": "东", "門": "门", "馬": "马",
    "亞": "亚", "約": "约", "歐": "欧", "維": "维", "訥": "讷", "魯": "鲁", "茲": "兹", "國": "国",
    "學": "学", "館": "馆", "場": "场", "區": "区", "橋": "桥", "線": "线", "鐵": "铁", "鎮": "镇",
    "園": "园", "宮": "宫", "濱": "滨", "廣": "广", "漢": "汉", "蘭": "兰", "麥": "麦", "萊": "莱",
    "韋": "韦", "貝": "贝", "達": "达", "凱": "凯", "費": "费", "薩": "萨", "倫": "伦", "華": "华",
    "麗": "丽", "發": "发", "電": "电", "機": "机", "灣": "湾", "臺": "台", "長": "长", "開": "开",
    "關": "关", "邊": "边", "運": "运", "動": "动", "會": "会", "協": "协", "總": "总", "廳": "厅",
    "衛": "卫", "稅": "税", "議": "议", "療": "疗", "護": "护", "醫": "医", "經": "经", "濟": "济",
    "業": "业", "廠": "厂", "網": "网", "號": "号", "碼": "码", "標": "标", "誌": "志", "風": "风",
    "飛": "飞", "魚": "鱼", "鳥": "鸟", "龍": "龙", "萬": "万", "億": "亿", "雙": "双", "聖": "圣",
    "瑪": "玛", "喬": "乔", "蘇": "苏", "盧": "卢", "諾": "诺", "庫": "库", "圖": "图", "書": "书",
    "報": "报", "實": "实", "專": "专", "產": "产", "農": "农", "漁": "渔", "礦": "矿", "銀": "银",
    "銅": "铜", "鋼": "钢", "鹽": "盐", "紅": "红", "綠": "绿", "藍": "蓝", "黃": "黄", "舊": "旧",
    "嶺": "岭", "峽": "峡", "溝": "沟", "淵": "渊", "澤": "泽", "濕": "湿", "灘": "滩", "頭": "头",
    "監": "监", "獄": "狱", "劇": "剧", "點": "点", "對": "对", "時": "时", "間": "间", "與": "与",
    "為": "为", "從": "从", "進": "进", "後": "后", "裡": "里", "來": "来", "這": "这", "個": "个",
    "們": "们", "說": "说", "請": "请", "讓": "让", "給": "给", "還": "还", "過": "过", "當": "当",
    "體": "体", "無": "无", "見": "见", "現": "现", "結": "结", "設": "设", "計": "计", "條": "条",
    "問": "问", "題": "题", "應": "应", "該": "该", "將": "将", "並": "并", "於": "于", "稱": "称",
    "種": "种", "類": "类", "級": "级", "別": "别", "數": "数", "價": "价", "錢": "钱", "幣": "币",
    "歷": "历", "紀": "纪", "榮": "荣", "譽": "誉", "獎": "奖", "賽": "赛", "隊": "队", "團": "团",
    "黨": "党", "軍": "军", "艦": "舰", "塢": "坞", "倉": "仓", "閣": "阁", "樓": "楼", "牆": "墙",
    "壇": "坛", "廟": "庙", "觀": "观", "遺": "遗", "跡": "迹", "勝": "胜", "遊": "游", "樂": "乐",
    "鋪": "铺", "莊": "庄", "鄉": "乡", "縣": "县", "領": "领", "屬": "属", "聯": "联", "嶼": "屿",
    "溪": "溪", "環": "环", "內": "内", "陽": "阳", "陰": "阴", "愛": "爱", "寧": "宁", "慶": "庆",
    "賀": "贺", "願": "愿", "輝": "辉", "靜": "静", "潔": "洁", "淨": "净", "鳳": "凤", "鶴": "鹤",
    "鷹": "鹰", "鴉": "鸦", "鷗": "鸥", "鴻": "鸿", "獅": "狮", "蟻": "蚁", "蟲": "虫", "樹": "树",
    "楊": "杨", "樺": "桦", "棗": "枣", "穀": "谷", "麵": "面", "餅": "饼", "飯": "饭", "湯": "汤",
    "鐘": "钟", "錶": "表", "鑰": "钥", "鎖": "锁", "鏈": "链", "繩": "绳", "兩": "两", "噸": "吨",
    "歲": "岁", "圓": "圆", "單": "单", "複": "复", "邊": "边", "頂": "顶", "彎": "弯", "順": "顺",
    "啟": "启", "閉": "闭", "寫": "写", "畫": "画", "繪": "绘", "攝": "摄", "視": "视", "聽": "听",
    "聞": "闻", "覽": "览", "閱": "阅", "讀": "读", "唸": "念", "誦": "诵", "歌": "歌", "彈": "弹",
    "擊": "击", "躍": "跃", "滾": "滚", "斷": "断", "壞": "坏", "毀": "毁", "滅": "灭", "傷": "伤",
    "殘": "残", "廢": "废", "癒": "愈", "復": "复", "壯": "壮", "強": "强", "興": "兴", "敗": "败",
    "沒": "没", "灑": "洒", "潑": "泼", "澆": "浇", "洗": "洗", "沖": "冲", "乾": "干", "烤": "烤",
    "燉": "炖", "燜": "焖", "燒": "烧", "調": "调", "鹹": "咸", "鮮": "鲜", "濃": "浓", "輕": "轻",
    "細": "细", "軟": "軟".replace("軟", "软"), "鬆": "松", "緊": "紧", "澀": "涩", "濁": "浊", "暖": "暖",
    "熱": "热", "涼": "凉", "溫": "温", "凍": "冻", "霧": "雾", "煙": "烟", "塵": "尘", "礫": "砾",
    "氣": "气", "聲": "声", "紋": "纹", "飾": "饰", "裝": "装", "備": "备", "儀": "仪", "構": "构",
    "貨": "货", "資": "资", "質": "质", "狀": "状", "態": "态", "勢": "势", "徵": "征", "記": "记",
    "稱": "称", "詞": "词", "語": "语", "話": "话", "節": "节", "冊": "册", "頁": "页", "欄": "栏",
    "譜": "谱", "籍": "籍", "論": "论", "評": "评", "辯": "辩", "談": "谈", "講": "讲", "紙": "纸",
    "筆": "笔", "詩": "诗", "藝": "艺", "術": "术", "教": "教", "訓": "训", "練": "练", "習": "习",
    "試": "试", "測": "测", "驗": "验", "審": "审", "檢": "检", "督": "督", "理": "理", "控": "控",
    "變": "变", "擴": "扩", "縮": "缩", "減": "减", "穩": "稳", "維": "维", "修": "修", "製": "制",
    "供": "供", "應": "应", "需": "需", "處": "处", "界": "界", "眾": "众", "政": "政", "規": "规",
    "則": "则", "權": "权", "義": "义", "務": "务", "責": "责", "職": "职", "勞": "劳", "險": "险",
    "訊": "讯", "統": "统", "檔": "档", "盤": "盘", "幕": "幕", "鏡": "镜", "燈": "灯", "纜": "缆",
    "儲": "储", "買": "买", "賣": "卖", "購": "购", "銷": "销", "貸": "贷", "賬": "账", "據": "据",
    "證": "证", "簽": "签", "約": "约", "戰": "战", "鬥": "斗", "爭": "争", "奪": "夺", "搶": "抢",
    "禦": "御", "輸": "输", "郵": "邮", "絡": "络", "國": "国", "區": "区", "門": "门", "橋": "桥",
    "聖": "圣", "瑪": "玛", "利": "利", "亞": "亚", "斯": "斯", "特": "特", "克": "克", "弗": "弗",
    "萊": "莱", "德": "德", "森": "森", "貝": "贝", "格": "格", "蘭": "兰", "堡": "堡", "港": "港",
    "頓": "顿", "洛": "洛", "姆": "姆", "夫": "夫", "霍": "霍", "爾": "尔", "韋": "韦", "比": "比",
    "納": "纳", "賴": "赖", "烏": "乌", "靈": "灵", "傑": "杰", "呂": "吕", "賓": "宾", "紐": "纽",
    "錫": "锡", "聰": "聪",
}
_TRAD_TRANSLATE_TABLE = str.maketrans(_TRAD_TO_SIMP)


def _sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as rf:
        while True:
            blk = rf.read(4 * 1024 * 1024)
            if not blk:
                break
            h.update(blk)
    return h.hexdigest().lower()


def _write_sha256_sidecar(path: Path) -> str:
    sha = _sha256_file(path)
    sidecar = Path(str(path) + ".sha256")
    sidecar.write_text(f"{sha}  {path.name}\n", encoding="utf-8")
    return sha


def _fold_danish_ascii(word: str) -> str:
    return (
        word.lower()
        .replace("æ", "ae")
        .replace("ø", "o")
        .replace("å", "a")
        .replace("ä", "a")
        .replace("ö", "o")
        .replace("ü", "u")
        .replace("é", "e")
    )


def _normalize_key(name: str) -> str:
    return _MULTI_WS_RE.sub(" ", str(name or "").strip()).lower()


def _clean_zh_exonym(raw_zh: str) -> Optional[str]:
    s = _PARENS_SUFFIX_RE.sub("", str(raw_zh or "").strip()).strip()
    if not s:
        return None
    if not _CJK_CHARS_RE.search(s):
        return None
    if _LATIN_CHARS_RE.search(s):
        return None
    s = s.translate(_TRAD_TRANSLATE_TABLE)
    if len(s) < 2 or len(s) > 16:
        return None
    for ch in _CJK_CHARS_RE.findall(s):
        try:
            ch.encode("gb2312")
        except UnicodeEncodeError:
            print(f"[WARN] Dropping non-GB2312 exonym {s!r} (char {ch!r})", file=sys.stderr)
            return None
    return s


def load_lexicon_and_aux_guards(
    lexicon_db: Path,
    aux_db: Path,
) -> Tuple[Set[str], Set[str], Set[str]]:
    """
    Read-only load of:
      1. `da_common_words`: Danish common-word lemmas + inflections (excluding `pos = 'name'`) in `dk_lexicon_full_p14.db`
      2. `high_freq_folded_aeoa`: ASCII-folded forms of high-freq (`form_zipf >= 4.0`) Danish `æ/ø/å` words
      3. `en_guard_words`: English guard words from `dk_ocr_aux.db`
    """
    da_common: Set[str] = set()
    con = sqlite3.connect(f"file:{lexicon_db.resolve()}?mode=ro", uri=True)
    try:
        for (w,) in con.execute(
            "SELECT lemma_lower FROM entries WHERE lang = 'da' AND LOWER(COALESCE(pos, '')) != 'name' AND lemma_lower IS NOT NULL"
        ):
            s = str(w).strip().lower()
            if s:
                da_common.add(s)
        for (w,) in con.execute(
            "SELECT i.form_lower FROM inflections i JOIN entries e ON i.entry_id = e.id "
            "WHERE e.lang = 'da' AND LOWER(COALESCE(e.pos, '')) != 'name' AND i.form_lower IS NOT NULL"
        ):
            s = str(w).strip().lower()
            if s:
                da_common.add(s)
        en_lex_guard: Set[str] = set()
        for (w,) in con.execute(
            "SELECT lemma_lower FROM entries WHERE lang = 'en' AND LOWER(COALESCE(pos, '')) != 'name' AND lemma_lower IS NOT NULL"
        ):
            s = str(w).strip().lower()
            if s:
                en_lex_guard.add(s)
    finally:
        con.close()

    high_freq_folded_aeoa: Set[str] = set()
    en_guard: Set[str] = set(en_lex_guard)
    con_aux = sqlite3.connect(f"file:{aux_db.resolve()}?mode=ro", uri=True)
    try:
        for (w, zipf) in con_aux.execute("SELECT form, zipf FROM form_zipf WHERE zipf >= 4.0"):
            wl = str(w).strip().lower()
            if any(ch in "æøå" for ch in wl):
                folded = _fold_danish_ascii(wl)
                if folded != wl:
                    high_freq_folded_aeoa.add(folded)
                # Also fold ø->e/o and å->aa
                high_freq_folded_aeoa.add(wl.replace("æ", "e").replace("ø", "e").replace("å", "aa"))
        for (w,) in con_aux.execute("SELECT word FROM en_guard"):
            wl = str(w).strip().lower()
            if wl:
                en_guard.add(wl)
    finally:
        con_aux.close()

    return da_common, high_freq_folded_aeoa, en_guard


def _download_cached(url: str, dest: Path, *, user_agent: str = "DKApp-P19-Builder/1.0") -> Path:
    dest.parent.mkdir(parents=True, exist_ok=True)
    if dest.is_file() and dest.stat().st_size > 0:
        return dest
    req = urllib.request.Request(url, headers={"User-Agent": user_agent})
    with urllib.request.urlopen(req, timeout=60) as resp:
        data = resp.read()
    tmp = Path(str(dest) + ".part")
    tmp.write_bytes(data)
    os.replace(tmp, dest)
    return dest


def parse_geonames_dk(zip_path: Path) -> List[Tuple[str, int, str]]:
    """
    Parse GeoNames DK.zip (`CC BY 4.0`) into `(display_name, category_id, source_license)` tuples.
    """
    out: List[Tuple[str, int, str]] = []
    with zipfile.ZipFile(zip_path, "r") as zf:
        txt_names = [n for n in zf.namelist() if n.endswith(".txt") and "readme" not in n.lower()]
        if not txt_names:
            raise RuntimeError(f"No data .txt found in {zip_path}")
        with zf.open(txt_names[0], "r") as raw_f:
            for raw_line in io.TextIOWrapper(raw_f, encoding="utf-8", errors="replace"):
                parts = raw_line.rstrip("\n").split("\t")
                if len(parts) < 8:
                    continue
                name = parts[1].strip()
                fclass = parts[6].strip()
                fcode = parts[7].strip()
                if not name or len(name) < 2 or len(name) > 80:
                    continue
                if fclass == "S" and (
                    fcode.startswith("RSTN") or fcode.startswith("MTRO")
                    or fcode.startswith("AIRP") or fcode.startswith("BUST")
                    or fcode.startswith("FERRY") or fcode == "PRT"
                ):
                    cat_id = 6
                elif fclass in ("A", "P", "H", "T", "L", "R", "V", "U"):
                    cat_id = 5
                elif fclass == "S":
                    cat_id = 5
                else:
                    continue
                out.append((name, cat_id, "GeoNames·CC BY 4.0"))
    return out


def _sparql_query(query: str, cache_path: Path) -> List[Dict[str, Any]]:
    if cache_path.is_file() and cache_path.stat().st_size > 10:
        try:
            return json.loads(cache_path.read_text(encoding="utf-8"), strict=False).get("results", {}).get("bindings", [])
        except json.JSONDecodeError:
            cache_path.unlink(missing_ok=True)
    url = "https://query.wikidata.org/sparql?" + urllib.parse.urlencode({"query": query, "format": "json"})
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": "DKApp-P19-Builder/1.0 (https://github.com/Der134/DKApp)",
            "Accept": "application/sparql-results+json",
        },
    )
    last_err: Optional[Exception] = None
    for attempt in range(3):
        try:
            with urllib.request.urlopen(req, timeout=60) as resp:
                raw = resp.read().decode("utf-8")
            cache_path.parent.mkdir(parents=True, exist_ok=True)
            cache_path.write_text(raw, encoding="utf-8")
            return json.loads(raw, strict=False).get("results", {}).get("bindings", [])
        except Exception as exc:  # noqa: BLE001
            last_err = exc
            time.sleep(2 * (attempt + 1))
    print(f"[WARN] Wikidata SPARQL failed ({cache_path.name}): {last_err}", file=sys.stderr)
    return []


def fetch_wikidata_danish_entities(cache_dir: Path) -> List[Tuple[str, int, Optional[str], str]]:
    """
    Fetch Wikidata CC0 Danish entities across geography, stations, companies/brands, persons,
    organizations, and scientific Latin names, returning `(display_name, category_id, zh_exonym, license)`.
    """
    queries: Tuple[Tuple[str, int, str, bool], ...] = (
        # (filename, category_id, sparql, allow_zh_exonym)
        (
            "wd_dk_places_v2.json",
            5,
            """SELECT DISTINCT ?label ?zh WHERE {
              ?item wdt:P17 wd:Q35 ;
                    wdt:P31/wdt:P279* wd:Q486972 .
              ?item rdfs:label ?label . FILTER(LANG(?label) = "da")
              OPTIONAL { ?item rdfs:label ?zh_hans . FILTER(LANG(?zh_hans) = "zh-hans") }
              OPTIONAL { ?item rdfs:label ?zh_cn . FILTER(LANG(?zh_cn) = "zh-cn") }
              OPTIONAL { ?item rdfs:label ?zh_any . FILTER(LANG(?zh_any) = "zh") }
              BIND(COALESCE(?zh_hans, ?zh_cn, ?zh_any) AS ?zh)
            } LIMIT 4000""",
            True,
        ),
        (
            "wd_dk_geo_features_v2.json",
            5,
            """SELECT DISTINCT ?label ?zh WHERE {
              ?item wdt:P17 wd:Q35 ;
                    wdt:P31/wdt:P279* wd:Q23442 .
              ?item rdfs:label ?label . FILTER(LANG(?label) = "da")
              OPTIONAL { ?item rdfs:label ?zh_hans . FILTER(LANG(?zh_hans) = "zh-hans") }
              OPTIONAL { ?item rdfs:label ?zh_cn . FILTER(LANG(?zh_cn) = "zh-cn") }
              OPTIONAL { ?item rdfs:label ?zh_any . FILTER(LANG(?zh_any) = "zh") }
              BIND(COALESCE(?zh_hans, ?zh_cn, ?zh_any) AS ?zh)
            } LIMIT 2000""",
            True,
        ),
        (
            "wd_dk_streets_admin.json",
            5,
            """SELECT DISTINCT ?label ?zh WHERE {
              ?item wdt:P17 wd:Q35 ;
                    wdt:P31 wd:Q79007 .
              ?item rdfs:label ?label . FILTER(LANG(?label) = "da")
              OPTIONAL { ?item rdfs:label ?zh . FILTER(LANG(?zh) IN ("zh-hans", "zh")) }
            } LIMIT 4000""",
            False,
        ),
        (
            "wd_dk_stations_v2.json",
            6,
            """SELECT DISTINCT ?label ?zh WHERE {
              ?item wdt:P17 wd:Q35 ;
                    wdt:P31/wdt:P279* wd:Q55488 .
              ?item rdfs:label ?label . FILTER(LANG(?label) = "da")
              OPTIONAL { ?item rdfs:label ?zh_hans . FILTER(LANG(?zh_hans) = "zh-hans") }
              OPTIONAL { ?item rdfs:label ?zh_cn . FILTER(LANG(?zh_cn) = "zh-cn") }
              OPTIONAL { ?item rdfs:label ?zh_any . FILTER(LANG(?zh_any) = "zh") }
              BIND(COALESCE(?zh_hans, ?zh_cn, ?zh_any) AS ?zh)
            } LIMIT 2500""",
            True,
        ),
        (
            "wd_dk_companies.json",
            4,
            """SELECT DISTINCT ?label ?zh WHERE {
              ?item wdt:P17 wd:Q35 ;
                    wdt:P31/wdt:P279* wd:Q4830453 .
              ?item rdfs:label ?label . FILTER(LANG(?label) = "da")
              OPTIONAL { ?item rdfs:label ?zh . FILTER(LANG(?zh) IN ("zh-hans", "zh")) }
            } LIMIT 3000""",
            False,
        ),
        (
            "wd_dk_orgs_v2.json",
            8,
            """SELECT DISTINCT ?label ?zh WHERE {
              ?item wdt:P17 wd:Q35 ;
                    wdt:P31 wd:Q327333 .
              ?item rdfs:label ?label . FILTER(LANG(?label) = "da")
              OPTIONAL { ?item rdfs:label ?zh_hans . FILTER(LANG(?zh_hans) = "zh-hans") }
              OPTIONAL { ?item rdfs:label ?zh_cn . FILTER(LANG(?zh_cn) = "zh-cn") }
              OPTIONAL { ?item rdfs:label ?zh_any . FILTER(LANG(?zh_any) = "zh") }
              BIND(COALESCE(?zh_hans, ?zh_cn, ?zh_any) AS ?zh)
            } LIMIT 1500""",
            True,
        ),
        (
            "wd_dk_persons.json",
            7,
            """SELECT DISTINCT ?label ?zh WHERE {
              ?item wdt:P27 wd:Q35 ;
                    wdt:P31 wd:Q5 ;
                    wikibase:sitelinks ?sl . FILTER(?sl >= 8)
              ?item rdfs:label ?label . FILTER(LANG(?label) = "da")
            } LIMIT 3000""",
            False,
        ),
        (
            "wd_scientific_plants.json",
            9,
            """SELECT DISTINCT ?label WHERE {
              ?item wdt:P31 wd:Q16521 ;
                    wdt:P105 wd:Q7432 ;
                    wdt:P225 ?label ;
                    wikibase:sitelinks ?sl . FILTER(?sl >= 15)
            } LIMIT 2000""",
            False,
        ),
    )

    out: List[Tuple[str, int, Optional[str], str]] = []
    for fname, cat_id, sparql, allow_zh in queries:
        bindings = _sparql_query(sparql, cache_dir / fname)
        for b in bindings:
            lbl = (b.get("label") or {}).get("value", "").strip()
            if not lbl or len(lbl) < 2 or len(lbl) > 80:
                continue
            zh_raw = (b.get("zh") or {}).get("value", "") if allow_zh else ""
            zh_clean = _clean_zh_exonym(zh_raw) if allow_zh else None
            out.append((lbl, cat_id, zh_clean, "Wikidata·CC0"))
    return out


_KNOWN_HYPHEN_BRANDS: frozenset[str] = frozenset({
    "7-eleven", "7-11", "k-salat", "x-tra", "coca-cola", "3-stjernet", "3-stjerner",
})


def _clean_off_brand_display(raw_name: str, known: int) -> Optional[str]:
    s = _MULTI_WS_RE.sub(" ", str(raw_name or "").strip())
    if not s or ":" in s or "http" in s.lower() or "www." in s.lower() or "@" in s:
        return None
    if not _LATIN_CHARS_RE.search(s):
        return None
    # Convert lowercase hyphenated OFF slugs (e.g. "danish-crown") into clean Title Case
    if known == 0 and s == s.lower() and "-" in s and " " not in s and s not in _KNOWN_HYPHEN_BRANDS:
        parts = [p for p in s.split("-") if p]
        if not parts:
            return None
        s = " ".join(p.capitalize() for p in parts)
    return s


def fetch_off_dk_brands(cache_dir: Path) -> Tuple[List[Tuple[str, int]], Dict[str, Any]]:
    """
    Fetch OpenFoodFacts Denmark paginated brands (`ODbL-1.0`):
      1. Try `https://dk.openfoodfacts.org/brands.json?page={p}&page_size=1000`
      2. If `.org` is unavailable (e.g. 503), explicitly disclose and use official mirror
         `https://dk.openfoodfacts.net/brands.json?page={p}&page_size=1000`
      3. Only if both paginated endpoints fail, disclose fallback to `brands.json` taxonomy.
    """
    out: List[Tuple[str, int]] = list(CURATED_OFF_DK_BRANDS)
    endpoints = (
        ("dk.openfoodfacts.org", "https://dk.openfoodfacts.org/brands.json?page={page}&page_size=1000"),
        ("dk.openfoodfacts.net", "https://dk.openfoodfacts.net/brands.json?page={page}&page_size=1000"),
    )
    errors: List[str] = []
    for host, tmpl in endpoints:
        all_tags: List[Dict[str, Any]] = []
        ok_host = True
        for page in range(1, 6):
            url = tmpl.format(page=page)
            cache_file = cache_dir / f"off_{host.replace('.', '_')}_brands_p{page}.json"
            try:
                dest = _download_cached(url, cache_file)
                payload = json.loads(dest.read_text(encoding="utf-8"))
                tags = payload.get("tags") or []
                if not isinstance(tags, list):
                    raise ValueError("Missing tags list in OFF response")
                all_tags.extend(tags)
                if len(tags) < 1000:
                    break
            except Exception as exc:  # noqa: BLE001
                if cache_file.exists() and cache_file.stat().st_size == 0:
                    cache_file.unlink(missing_ok=True)
                err_msg = f"{host} page {page}: {exc}"
                errors.append(err_msg)
                print(f"[WARN] OFF endpoint failed ({err_msg})", file=sys.stderr)
                ok_host = False
                break
        if ok_host and all_tags:
            all_tags.sort(key=lambda t: (int(t.get("known") or 0), int(t.get("products") or 0)), reverse=True)
            for tag in all_tags:
                if int(tag.get("products") or 0) < 1:
                    continue
                cleaned = _clean_off_brand_display(str(tag.get("name") or ""), int(tag.get("known") or 0))
                if cleaned:
                    out.append((cleaned, 1))
            meta_info = {
                "source_endpoint": f"https://{host}/brands.json",
                "source_status": "primary" if host == "dk.openfoodfacts.org" else f"mirror_fallback ({'; '.join(errors)})",
                "raw_tags": len(all_tags),
            }
            return out, meta_info

    # Last-resort taxonomy fallback (never silent)
    print(f"[WARN] All OFF Denmark paginated endpoints failed ({'; '.join(errors)}); falling back to static taxonomy.", file=sys.stderr)
    url = "https://static.openfoodfacts.org/data/taxonomies/brands.json"
    dest = _download_cached(url, cache_dir / "off_brands_taxonomy.json")
    raw = json.loads(dest.read_text(encoding="utf-8"))
    for _, meta in raw.items():
        if not isinstance(meta, dict):
            continue
        countries = meta.get("country") or meta.get("countries") or {}
        c_str = json.dumps(countries).lower() if countries else ""
        names = meta.get("name") or {}
        da_name = names.get("da") or names.get("en") or names.get("xx") or ""
        if not da_name:
            continue
        if "en:denmark" in c_str or "da" in names:
            out.append((str(da_name).strip(), 1))
    return out, {
        "source_endpoint": url,
        "source_status": f"taxonomy_fallback ({'; '.join(errors)})",
        "raw_tags": len(out),
    }


def _init_db_schema(conn: sqlite3.Connection, meta_items: Sequence[Tuple[str, str]]) -> None:
    conn.executescript(
        """
        CREATE TABLE meta (
            key TEXT PRIMARY KEY,
            value TEXT NOT NULL
        ) WITHOUT ROWID;

        CREATE TABLE categories (
            category_id INTEGER PRIMARY KEY,
            category_en TEXT NOT NULL UNIQUE,
            category_zh TEXT NOT NULL UNIQUE
        ) WITHOUT ROWID;

        CREATE TABLE proper_nouns (
            key_lower TEXT PRIMARY KEY,
            display_name TEXT NOT NULL,
            category_id INTEGER NOT NULL,
            zh_exonym TEXT,
            source_license TEXT NOT NULL,
            use_in_mt_glossary INTEGER NOT NULL DEFAULT 0,
            token_count INTEGER NOT NULL DEFAULT 1
        ) WITHOUT ROWID;

        CREATE INDEX idx_pn_mt_exonym ON proper_nouns(key_lower) WHERE use_in_mt_glossary = 1;
        """
    )
    conn.executemany("INSERT INTO meta (key, value) VALUES (?, ?)", meta_items)
    conn.executemany(
        "INSERT INTO categories (category_id, category_en, category_zh) VALUES (?, ?, ?)",
        CANONICAL_CATEGORIES,
    )


def _should_drop_single_word(
    key_lower: str,
    token_count: int,
    high_freq_folded_aeoa: Set[str],
) -> bool:
    if token_count != 1:
        return False
    if key_lower in high_freq_folded_aeoa and not any(c in "æøå" for c in key_lower):
        return True
    return False


def build_core_and_off_dbs(
    *,
    lexicon_db: Path,
    aux_db: Path,
    out_dir: Path,
    cache_dir: Path,
    audit_tsv_path: Optional[Path] = None,
    dar_file: Optional[Path] = None,
) -> Dict[str, Any]:
    da_common, high_freq_folded_aeoa, en_guard = load_lexicon_and_aux_guards(lexicon_db, aux_db)
    lex_sha = _sha256_file(lexicon_db)

    # 1. Collect Core entries (CC0 + CC BY 4.0)
    # key_lower -> (display_name, category_id, zh_exonym, source_license, use_in_mt_glossary)
    core_map: Dict[str, Tuple[str, int, Optional[str], str, int]] = {}

    def _is_demoted_street_or_calque(key: str) -> bool:
        if key in BANNED_CALQUE_EXONYM_KEYS:
            return True
        if key in LANDMARK_STREET_WHITELIST:
            return False
        if _STREET_OR_SQUARE_RE.search(key):
            return True
        if key.endswith(" station") and _STREET_OR_SQUARE_RE.search(key[:-8].strip()):
            return True
        return False

    def _add_core(
        display: str,
        cat_id: int,
        zh_exonym: Optional[str],
        src_lic: str,
        use_mt: int,
        *,
        force_keep: bool = False,
    ) -> None:
        key = _normalize_key(display)
        if not key or len(key) < 2 or len(key) > 80:
            return
        if key in EXCLUDED_BAD_ENTITIES:
            return
        if not _VALID_KEY_RE.match(key):
            return
        toks = key.split()
        t_cnt = len(toks)
        if not force_keep and _should_drop_single_word(key, t_cnt, high_freq_folded_aeoa):
            return
        if key in BANNED_CALQUE_EXONYM_KEYS:
            zh_exonym = None
            use_mt = 0
        elif _is_demoted_street_or_calque(key):
            use_mt = 0
        if use_mt == 1:
            if (
                key in HEAD_CITIES_AND_COUNTRIES_EXCLUDED_FROM_MT
                or (t_cnt == 1 and (key in da_common or key in en_guard))
                or not zh_exonym
            ):
                use_mt = 0
        existing = core_map.get(key)
        if existing is None:
            core_map[key] = (display.strip(), cat_id, zh_exonym, src_lic, use_mt)
        else:
            ex_disp, ex_cat, ex_zh, ex_lic, ex_mt = existing
            merged_disp = display.strip() if force_keep else ex_disp
            merged_cat = cat_id if force_keep else ex_cat
            merged_zh = None if key in BANNED_CALQUE_EXONYM_KEYS else (zh_exonym if force_keep and zh_exonym else (ex_zh or zh_exonym))
            merged_mt = 1 if (use_mt == 1 or ex_mt == 1) else 0
            if (
                key in HEAD_CITIES_AND_COUNTRIES_EXCLUDED_FROM_MT
                or (t_cnt == 1 and (key in da_common or key in en_guard))
                or _is_demoted_street_or_calque(key)
                or not merged_zh
            ):
                merged_mt = 0
            core_map[key] = (merged_disp, merged_cat, merged_zh, ex_lic, merged_mt)

    # Curated non-OFF venue(s) belonging in core.db (category 3, use_in_mt_glossary = 0)
    _add_core("Vindskud", 3, None, "Curated·CC0", 0, force_keep=True)

    # Tier 1 optional DAR static dump if provided
    dar_count = 0
    if dar_file is not None and dar_file.is_file():
        for line in dar_file.read_text(encoding="utf-8").splitlines():
            name = line.strip()
            if name:
                _add_core(name, 5, None, "DAR·CC BY 4.0", 0)
                dar_count += 1

    # Tier 2: GeoNames DK (CC BY 4.0) + Wikidata (CC0)
    dk_zip = _download_cached("https://download.geonames.org/export/dump/DK.zip", cache_dir / "DK.zip")
    geonames_rows = parse_geonames_dk(dk_zip)
    for disp, cid, lic in geonames_rows:
        _add_core(disp, cid, None, lic, 0)

    wd_rows = fetch_wikidata_danish_entities(cache_dir)
    for disp, cid, zh_exo, lic in wd_rows:
        # Only geographic/station/org entities with clean non-literal zh_exonym enter MT candidate pool
        allow_mt = 1 if (zh_exo is not None and cid in (5, 6, 8)) else 0
        _add_core(disp, cid, zh_exo, lic, allow_mt)

    # Curated drift-prone exonyms + civic terms (always merged, excluding head cities & single-word common collisions)
    for _, (disp, cid, zh_exo) in CURATED_DRIFT_EXONYMS.items():
        _add_core(disp, cid, zh_exo, "Wikidata·CC0", 1, force_keep=True)

    # Unify `<town> station` exonyms to inherit canonical `<town>` transliteration + "站"
    canonical_town_zh: Dict[str, str] = {
        "københavn": "哥本哈根",
        "aarhus": "奥胡斯",
        "odense": "欧登塞",
        "roskilde": "罗斯基勒",
        "aalborg": "奥尔堡",
        "esbjerg": "埃斯比约",
        "vejle": "瓦埃勒",
        "kolding": "科灵",
        "horsens": "霍尔森斯",
        "frederiksberg": "腓特烈斯贝",
    }
    for k, (_, _, zh_exo, _, _) in core_map.items():
        if zh_exo and not k.endswith(" station") and k not in BANNED_CALQUE_EXONYM_KEYS:
            canonical_town_zh.setdefault(k, zh_exo[:-1] if zh_exo.endswith("镇") and len(zh_exo) >= 3 else zh_exo)
    for ck, (_, _, czh) in CURATED_DRIFT_EXONYMS.items():
        if not ck.endswith(" station"):
            canonical_town_zh[ck] = czh[:-1] if czh.endswith("镇") and len(czh) >= 3 else czh

    dir_suffix_zh = {"øst": "东", "vest": "西", "nord": "北", "syd": "南"}
    for k in list(core_map.keys()):
        disp, cid, zh_exo, lic, use_mt = core_map[k]
        if k == "høje taastrup station" and use_mt == 1:
            core_map[k] = (disp, cid, "霍耶-托斯楚普站", lic, use_mt)
            continue
        if k == "københavns lufthavn":
            core_map[k] = ("Københavns Lufthavn", 6, "哥本哈根机场", lic, use_mt)
            continue
        if not k.endswith(" station") or use_mt != 1:
            continue
        base = k[: -len(" station")].strip()
        if base in canonical_town_zh:
            bzh = canonical_town_zh[base]
            unified = bzh if bzh.endswith("站") else (bzh + "站")
            core_map[k] = (disp, cid, unified, lic, use_mt)
        else:
            for d_da, d_zh in dir_suffix_zh.items():
                suf = " " + d_da
                if base.endswith(suf):
                    town = base[: -len(suf)].strip()
                    if town in canonical_town_zh:
                        bzh = canonical_town_zh[town].rstrip("站")
                        core_map[k] = (disp, cid, f"{bzh}{d_zh}站", lic, use_mt)
                    break

    # Ensure core exonym count stays within 300..1500 (trim excess Wikidata exonyms if > 1500)
    mt_keys = [k for k, v in core_map.items() if v[4] == 1]
    if len(mt_keys) > 1500:
        curated_set = set(CURATED_DRIFT_EXONYMS.keys())
        non_curated = sorted(k for k in mt_keys if k not in curated_set)
        keep_budget = max(0, 1500 - len(curated_set))
        drop_mt = set(non_curated[keep_budget:])
        for k in drop_mt:
            d, c, z, l, _ = core_map[k]
            core_map[k] = (d, c, z, l, 0)

    # 2. Write dk_proper_nouns_core.db
    out_dir.mkdir(parents=True, exist_ok=True)
    core_db_path = out_dir / "dk_proper_nouns_core.db"
    core_part = Path(str(core_db_path) + ".part")
    if core_part.exists():
        core_part.unlink()

    built_at = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    exonym_rows = [(k, v[0], v[1], v[2]) for k, v in sorted(core_map.items()) if v[4] == 1]

    con_core = sqlite3.connect(str(core_part))
    try:
        _init_db_schema(
            con_core,
            [
                ("schema", SCHEMA_VERSION),
                ("license", "CC0-1.0 + CC-BY-4.0"),
                ("allow_mt_glossary", "1"),
                ("source_lexicon_sha256", lex_sha),
                ("built_at", built_at),
                ("entry_count", str(len(core_map))),
                ("exonym_count", str(len(exonym_rows))),
            ],
        )
        con_core.executemany(
            "INSERT INTO proper_nouns "
            "(key_lower, display_name, category_id, zh_exonym, source_license, use_in_mt_glossary, token_count) "
            "VALUES (?, ?, ?, ?, ?, ?, ?)",
            [
                (k, v[0], v[1], v[2], v[3], v[4], len(k.split()))
                for k, v in sorted(core_map.items())
            ],
        )
        con_core.commit()
        con_core.execute("VACUUM")
    finally:
        con_core.close()
    os.replace(core_part, core_db_path)
    core_sha = _write_sha256_sidecar(core_db_path)
    core_bytes = core_db_path.stat().st_size

    if core_bytes > 25 * 1024 * 1024:
        raise AssertionError(f"dk_proper_nouns_core.db exceeds 25 MB limit: {core_bytes} B")

    if audit_tsv_path is not None:
        audit_tsv_path.parent.mkdir(parents=True, exist_ok=True)
        lines = ["key_lower\tdisplay_name\tcategory_id\tzh_exonym"]
        for k, disp, cid, zh in exonym_rows:
            lines.append(f"{k}\t{disp}\t{cid}\t{zh}")
        audit_tsv_path.write_text("\n".join(lines) + "\n", encoding="utf-8")

    # 3. Collect & Write dk_proper_nouns_off_aux.db (ODbL-1.0, physically isolated, use_in_mt_glossary = 0)
    off_raw, off_meta_info = fetch_off_dk_brands(cache_dir)
    off_map: Dict[str, Tuple[str, int]] = {}
    for disp, cid in off_raw:
        key = _normalize_key(disp)
        if not key or len(key) < 2 or len(key) > 60:
            continue
        if not _VALID_KEY_RE.match(key):
            continue
        if key.isdigit():
            continue
        toks = key.split()
        if len(toks) == 1:
            if len(key) < 3:
                continue
            if key in da_common or key in en_guard or _should_drop_single_word(key, 1, high_freq_folded_aeoa):
                continue
        else:
            if all(len(t) <= 1 or t.isdigit() for t in toks):
                continue
        if key not in off_map:
            off_map[key] = (disp.strip(), cid)

    off_db_path = out_dir / "dk_proper_nouns_off_aux.db"
    off_part = Path(str(off_db_path) + ".part")
    if off_part.exists():
        off_part.unlink()

    con_off = sqlite3.connect(str(off_part))
    try:
        _init_db_schema(
            con_off,
            [
                ("schema", SCHEMA_VERSION),
                ("license", "ODbL-1.0"),
                ("allow_mt_glossary", "0"),
                ("source_lexicon_sha256", lex_sha),
                ("source_endpoint", str(off_meta_info["source_endpoint"])),
                ("source_status", str(off_meta_info["source_status"])),
                ("built_at", built_at),
                ("entry_count", str(len(off_map))),
                ("exonym_count", "0"),
            ],
        )
        con_off.executemany(
            "INSERT INTO proper_nouns "
            "(key_lower, display_name, category_id, zh_exonym, source_license, use_in_mt_glossary, token_count) "
            "VALUES (?, ?, ?, NULL, 'OFF·ODbL', 0, ?)",
            [
                (k, v[0], v[1], len(k.split()))
                for k, v in sorted(off_map.items())
            ],
        )
        con_off.commit()
        con_off.execute("VACUUM")
    finally:
        con_off.close()
    os.replace(off_part, off_db_path)
    off_sha = _write_sha256_sidecar(off_db_path)
    off_bytes = off_db_path.stat().st_size

    return {
        "core_db": str(core_db_path),
        "core_bytes": core_bytes,
        "core_sha256": core_sha,
        "core_entries": len(core_map),
        "core_exonyms": len(exonym_rows),
        "dar_entries": dar_count,
        "geonames_raw": len(geonames_rows),
        "wikidata_raw": len(wd_rows),
        "off_db": str(off_db_path),
        "off_bytes": off_bytes,
        "off_sha256": off_sha,
        "off_entries": len(off_map),
        "off_source_endpoint": off_meta_info["source_endpoint"],
        "off_source_status": off_meta_info["source_status"],
    }


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description="Build DKApp P19 proper noun sidecar DBs")
    ap.add_argument("--lexicon-db", default=str(REPO_ROOT / "dkapp_p6_lexicon" / "dk_lexicon_full_p14.db"))
    ap.add_argument("--aux-db", default=str(REPO_ROOT / "dkapp_p6_lexicon" / "dk_ocr_aux.db"))
    ap.add_argument("--out-dir", default=str(REPO_ROOT / "dkapp_p6_lexicon"))
    ap.add_argument("--cache-dir", default=str(REPO_ROOT / "local_readonly_cache" / "p18_p8_snapshot" / "sources"))
    ap.add_argument("--audit-tsv", default=str(REPO_ROOT / "local_readonly_cache" / "p18_p8_snapshot" / "p19_exonym_audit_list.tsv"))
    ap.add_argument("--dar-file", default="")
    args = ap.parse_args(argv)

    res = build_core_and_off_dbs(
        lexicon_db=Path(args.lexicon_db),
        aux_db=Path(args.aux_db),
        out_dir=Path(args.out_dir),
        cache_dir=Path(args.cache_dir),
        audit_tsv_path=Path(args.audit_tsv) if args.audit_tsv else None,
        dar_file=Path(args.dar_file) if args.dar_file else None,
    )
    print(json.dumps(res, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
