from __future__ import annotations

import re

__all__ = ["check_relations"]


def _c(p: str) -> re.Pattern[str]:
    return re.compile(p, re.I)


_CN_DIG = {"零": 0, "一": 1, "二": 2, "两": 2, "三": 3, "四": 4, "五": 5, "六": 6, "七": 7, "八": 8, "九": 9}
_SEP_RE = _c(
    r"(?<!\d)(?<!\b(?:kl|pr|st|th|tv|kr|wk|no|ca))(?<!\b(?:min|max))(?<!\b(?:maks|inkl))(?<!\bekskl)\.(?!\d|\s*\d)"
    r"|(?<!\d)[,:]|[,:](?!\d)|[?!;，。？！；：\n]+"
    r"|\b(?:men|mens|selvom|selv\s+om|fordi|hvis|dog|but|however|although|though|while|whereas|because|if|instead)\b"
    r"|但是|(?<!不)但|可是|不过|然而|虽然|尽管|即使|即便|因为|由于|如果|假如|要是|(?<!然)而(?=是|不是|并非|未|没|在|不(?!仅|光|但|只))"
    r"|(?=undtagen\b|bortset\s+fra\b|except\b|excluding\b|除(?:了)?\s*第)"
)
_NEUT_DA = _c(
    r"\b(?:ikke\s+(?:(?:aflyst|forbudt|ugyldig)|kun|blot|alene|bare|mindst|sandt|noget\s+problem|problem|mere\s+end|flere\s+end|mindre\s+end|færre\s+end|over|under|før|efter|tidligere\s+end|senere\s+end)"
    r"|for\s+ikke\s+at|eller\s+ej|medmindre|uanset|ingen\s+(?:tvivl|problem)|intet\s+problem|uden\s+(?:tvivl|problem|ekstra\s+(?:omkostninger|gebyr)))\b"
)
_NEUT_HYP = _c(
    r"\b(?:not\s+(?:until|closed|cancell?ed|forbidden|invalid|only|just|merely|least|more\s+than|less\s+than|fewer\s+than|over|under|above|below|before|after|earlier\s+than|later\s+than)"
    r"|no\s+(?:matter|doubt|problem|later\s+than|earlier\s+than|more\s+than|less\s+than|fewer\s+than|extra\s+(?:cost|charge|fee))"
    r"|free\s+of\s+charge|without\s+(?:extra\s+)?(?:cost|charge|fee|doubt|problem)|or\s+not|if\s+not|never\s+mind|don't\s+hesitate|cannot\s+wait)\b"
    r"|并未取消|没有取消|未取消|未关闭|不仅|不光|不止|不但|不只|不管|不论|无论|不得不|不错|不同|不少|不小|不远|不久|不断|不时|不妨|不过|不然|不客气|不要紧|不好意思"
    r"|没关系|没(?:有)?问题|没什么|没错|没准|是否|是不是|对不对|能不能|好不好|要不要|有无|未来|无线|免(?:费|收)|不(?:收|需要?)(?:任何)?(?:额外)?费(?:用)?"
    r"|无(?:需(?:任何)?(?:额外)?费(?:用)?|疑|误|碍|妨|限|数|偿|条件|论|管)|不超过|不多于|不大于|不高于|不少于|不低于|不小于|不早于|不晚于|不迟于|而已|不已|不得已"
)
_CORR_DA = _c(r"\bhverken\b[^.;\n]{0,60}\beller\b")
_CORR_HYP = _c(r"\bneither\b[^.;\n]{0,60}\bnor\b|既不[^。；\n]{0,20}也不|不是[^。；\n]{0,16}也不是|(?<![仅光])不[^。；\n]{0,16}也不")
_NEG_DA = _c(r"\b(?:ikke|ej|aldrig|ingen|intet|ingenting|aflyst(?:e)?|aflyses|forbudt|lukket|ugyldig|ekskl\.?|eksklusive|undtagen|bortset\s+fra)\b")
_NEG_HYP = _c(
    r"\b(?:not|no(?!\.)|never|none|nothing|nobody|nowhere|cannot|can't|won't|don't|doesn't|didn't|isn't|aren't|wasn't|weren't|haven't|hasn't|hadn't|mustn't|shouldn't|couldn't|wouldn't|non-(?=[a-z])|cancell?ed|forbidden|prohibited|banned|unavailable|closed|invalid|excl\.?|excluding|excluded|except)\b"
    r"|不再|不是|并非|不会|不能|不可|不得|不要|不营业|不开门|不开放|不含|不包括|不包含|不|没有|没|尚未|还未|还没|未|无法|无需|无|禁止|请勿|切勿|取消|停办|停开|歇业|无效|非法|非正式|除外|(?<=周)以外|除(?=了?\s*第)"
)
_BEF_DA = _c(r"(?:^|[\s,;(])(?:ikke|ej|aldrig|ingen|intet|hverken|uden)\s+(?:\w+\s+)?$")
_BEF_HYP = _c(r"(?:(?:^|[\s,;(])(?:not|no(?!\.)|never|neither|nor|without|cannot|can't|won't|don't|doesn't|didn't|isn't|aren't|wasn't|weren't|haven't|hasn't|hadn't|mustn't|shouldn't|couldn't|wouldn't|n't)\s+(?:\w+\s+)?|(?:并不|并非|不是|不会|不能|不可|不得|不要|不|没|没有|未|尚未|还未|还没|无|非)\s{0,2})$")
_UNCERTAIN = _c(
    r"\b(?:men|mens|selvom|selv\s+om|fordi|hvis|medmindre|uanset|måske|muligvis|ikke\s+sikkert|ved\s+ikke|tror\s+ikke|tvivl|ellers|omend|for\s+ikke\s+at"
    r"|but|however|although|though|even\s+though|if|unless|because|while|whereas|otherwise|maybe|perhaps|might|uncertain|not\s+sure|not\s+certain|don't\s+know|doubt|instead|rather|whether)\b"
    r"|虽然|尽管|即使|即便|如果|假如|要是|因为|由于|但是|(?<!不)但|可是|不过|然而|而是|否则|除非|也许|可能|不一定|未必|不知道|不确定|怀疑|以免"
)
_CLOSE_DA, _CLOSE_HYP = _c(r"\b(?:lukket|ikke\s+åbent?)\b"), _c(r"\bclosed\b|关门|关闭|停业|暂停营业|休息(?![室区])|店休|休市|休馆|闭馆|打烊")
_FREE_NEG, _PAID = _c(r"\b(?:ikke\s+gratis|not\s+free)\b|不免费"), _c(r"\b(?:betalingspligtig|paid|payable)\b|收费|付费")
_NUM_RE, _RANGE_RE = re.compile(r"\d+(?:[.,]\d+)*"), _c(r"\b(?:mellem|between)\b|\d\s*[-–~至到]\s*\d")
_DA_NW = r"(?:\d|to\b|tre\b|fire\b|fem\b|seks\b|syv\b|otte\b|ni\b|ti\b|elleve\b|tolv\b|tyve\b|tredive\b|fyrre\b|halvtreds\b|tres\b|halvfjerds\b|firs\b|halvfems\b|hundrede\b|tusind\b)"
_EN_NW = r"(?:\d|one\b|two\b|three\b|four\b|five\b|six\b|seven\b|eight\b|nine\b|ten\b|eleven\b|twelve\b|twenty\b|thirty\b|forty\b|fifty\b|sixty\b|seventy\b|eighty\b|ninety\b|hundred\b|thousand\b)"
_QTY_DA = (
    (_c(r"\b(?:mindst|minimum)\b|\bmin\.(?=\s*\d)"), "L", "d", 0), (_c(r"\b(?:højst|maksimalt|op\s+til|maks|max)\b|\b(?:maks|max)\.(?=\s|\d|$)"), "U", "d", 0),
    (_c(r"\b(?:mere\s+end|flere\s+end|større\s+end|højere\s+end)\b"), "L", "f", 0), (_c(r"\b(?:mindre\s+end|færre\s+end|lavere\s+end)\b"), "U", "f", 0),
    (_c(rf"(?<!kvart\s)\bover\b(?!\s+for\b)(?=\s+(?:ca\.?|cirka|omkring|godt|knap)?\s*{_DA_NW})"), "L", "f", 0),
    (_c(rf"\bunder\b(?=\s+(?:ca\.?|cirka|omkring|godt|knap)?\s*{_DA_NW})"), "U", "f", 0),
)
_QTY_HYP = (
    (_c(r"\b(?:at\s+least|minimum)\b|\bmin\.(?=\s*\d)|至少|起码|最低|最少"), "L", "d", 0), (_c(r"\b(?:at\s+most|max(?:imum)?|up\s+to)\b|\bmax\.(?=\s|\d|$)|最多|至多|最高"), "U", "d", 0),
    (_c(rf"(?:\b(?:more|greater|higher)\s+than\b|\bexceeds?\b)(?=\s+\S{{0,18}}\d|\s+(?:about|approx\.?\s*)?{_EN_NW})|超过|多于|大于|高于"), "L", "f", 0),
    (_c(rf"\b(?:less|fewer|lower)\s+than\b(?=\s+\S{{0,18}}\d|\s+(?:about|approx\.?\s*)?{_EN_NW})|少于|低于|小于"), "U", "f", 0),
    (_c(rf"\b(?:over|above)\b(?=\s+(?:about|approx(?:imately)?\.?|nearly)?\s*{_EN_NW})"), "L", "f", 0), (_c(rf"\b(?:under|below)\b(?=\s+(?:about|approx(?:imately)?\.?|nearly)?\s*{_EN_NW})"), "U", "f", 0),
    (_c(r"(?<=[\d%])(?:(?!的)[\u4e00-\u9fff]){0,4}(?:及以上|以上)|\bor\s+more\b"), "L", "d", 1), (_c(r"(?<=[\d%])(?:(?!的)[\u4e00-\u9fff]){0,4}(?:及以下|以下)|\bor\s+(?:less|fewer)\b"), "U", "d", 1),
)
_AXES = (
    ("temporal_direction_conflict",
     ((_c(r"\bsenest\b"), "B", "d", 0), (_c(r"\btidligst\b"), "A", "d", 0), (_c(r"\b(?:før|inden|forud\s+for|tidligere\s+end)\b"), "B", "f", 0), (_c(r"\b(?:efter(?!\s+(?:aftale|behov|ønske|tur)\b)|senere\s+end|bagefter)\b"), "A", "f", 0)),
     ((_c(r"\bat\s+the\s+latest\b|最迟|最晚"), "B", "d", 0), (_c(r"\b(?:earliest|at\s+the\s+earliest|not\s+until)\b|最早"), "A", "d", 0), (_c(r"\b(?:before|prior\s+to|earlier\s+than|ahead\s+of)\b|之前|以前|早于|先于"), "B", "f", 0), (_c(r"\b(?:after|later\s+than|subsequent\s+to)\b|之后|以后|晚于|迟于"), "A", "f", 0))),
    ("event_tense_conflict",
     ((_c(r"\b(?:har|havde)\s+(?:allerede\s+)?(?:modtaget|sendt|betalt|aflyst|flyttet|leveret|afleveret|ændret|godkendt|bestilt|fået|været|gjort|haft|købt|solgt|fundet|skrevet|læst|hørt|set|åbnet|lukket|startet|begyndt|sluttet|afsluttet|udskudt|fremrykket|gennemført|udført|registreret|bekræftet|taget|givet|kommet|gået|blevet)\b|\ballerede\b|\bi\s+(?:går|forgårs)\b|\bsidste\s+(?:uge|måned|år)\b|\bfor\s+\d+\s+(?:minut|time|dag|uge|måned|år)(?:er|e)?\s+siden\b|\bblev\s+(?:afholdt|flyttet|sendt|betalt|leveret|afleveret|ændret|åbnet|godkendt)\b|\ber\s+(?:allerede\s+)?(?:flyttet|afleveret|betalt|sendt|modtaget|afholdt|gennemført|sluttet|afsluttet|udført)\b"), "P", "d", 0),
      (_c(r"\b(?:i\s+(?:morgen|overmorgen)|næste\s+(?:uge|måned|år)|planlagt|forventes|kommer\s+til\s+at|om\s+\d+\s+(?:minut|time|dag|uge|måned|år)(?:er|e)?)\b|\b(?:skal|vil)\s+(?!gerne\b|hellere\b|sige\b|du\b|man\b|vi\b|jeg\b)\w+"), "F", "d", 0)),
     ((_c(r"\b(?:already|yesterday|last\s+(?:week|month|year)|\d+\s+(?:minute|hour|day|week|month|year)s?\s+ago|(?:has|have|had)\s+(?:already\s+)?(?:been\s+)?(?:received|sent|paid|moved|submitted|delivered|completed|finished|changed|approved|ordered|done))\b|已经|(?<![而不得])已(?![知经是])|昨天|昨日|前天|上周|上(?:个)?月|去年|此前|刚才|刚刚|\d+\s*(?:分钟|小时|天|周|个月|年)前"), "P", "d", 0),
      (_c(r"\b(?:will|shall|going\s+to|planned|scheduled|expected\s+to|tomorrow|next\s+(?:week|month|year)|in\s+\d+\s+(?:minute|hour|day|week|month|year)s?|must\s+be)\b|将于|将在|将会|将要|即将|计划|预计|安排在|打算|准备(?![好着])|明天|明日|后天|下周|下(?:个)?月|明年|明早|明晚|须在|必须|\d+\s*(?:分钟|小时|天|周|个月|年)后"), "F", "d", 0))),
    ("total_vs_per_unit_conflict",
     ((_c(r"\b(?:tilsammen|i\s+alt|samlet|alt\s+i\s+alt|total(?:t|pris|beløb)?)\b"), "T", "d", 0),
      (_c(r"\b(?:per|pr\.?)\s+(?:person|pers\.?|stk\.?|styk|billet|deltager|gæst|elev|studerende|enhed|dag|nat|måned|år|time|uge|m2|m²|kg|liter|barn|voksen|medlem|husstand|værelse)\b|\bhver\s+(?:person|deltager|gæst|billet|enhed|dag|nat|måned|år|uge)\b|\b(?:enkeltvis|stykvis|fordelt\s+på|delt\s+(?:på|mellem|ligeligt))\b"), "U", "d", 0)),
     ((_c(r"\b(?:in\s+total|altogether|total|combined|grand\s+total)\b|总共|合计|总计|一共|共计|总额|总价|总费用"), "T", "d", 0),
      (_c(r"\b(?:per\s+(?:person|ticket|participant|guest|student|unit|item|piece|day|night|month|year|hour|week|adult|child|member|room|household|sq\.?\s*m|kg|liter)|each|apiece|individually|split\s+(?:between|among|evenly|equally)|divided\s+(?:between|among|by)|allocated\s+(?:to|across|per))\b|每人|每位|每张|每个|每份|每间|每晚|每天|每日|每周|每月|每年|每小时|每单位|每名|每套|每件|单价|各(?=\s*\d)|每(?:袋|箱|盒|包|瓶|辆|次|米|升|双|杯)|各自|分别|平均分摊|平分|均摊|分摊|按人(?:头)?|人均|每平(?:方米)?|每公斤"), "U", "d", 0))),
    ("schedule_boundary_conflict",
     ((_c(r"\b(?:starter?|begynder?|åbner?|åbning(?:stid)?|afgår|afgang|træder\s+i\s+kraft|fra\s+og\s+med)\b"), "S", "d", 0),
      (_c(r"\b(?:slutter?|slutning|ender?|afslutt(?:es|er|et)|lukker?|lukning|ankommer|ankomst|udløber|udløb|frist|deadline|indtil|til\s+og\s+med|afslutning)\b"), "E", "d", 0)),
     ((_c(r"\b(?:starts?|starting|begins?|beginning|opens?|opening|departs?|departure|leaves?|leaving|effective\s+from|commences?)\b|开始|开启|启动|开幕|开课|开演|开场|开售|开门|开馆|开诊|发车|出发|起飞|起售|生效|自(?!己|然|由|我)[^，。；\n]{1,10}起"), "S", "d", 0),
      (_c(r"\b(?:ends?|ending|finish(?:es|ed|ing)?|closes?|closing|arrives?|arrival|expires?|expiry|deadline|until|till)\b|结束|终止|截止|截至|到期|停售|关门|关闭|闭馆|闭幕|放学|下课|散场|散会|抵达|到达|停业|停运|完结|至[^，。；\n]{1,10}止"), "E", "d", 0))),
    ("schedule_change_conflict",
     ((_c(r"\b(?:udskudt|udskydes|udsættes|udsætt(?:else|er)|udsat(?!\s+for\b)|forsinket|forsinkelse|forlænget|forlænges|forlængelse|rykket\s+senere)\b"), "D", "d", 0),
      (_c(r"\b(?:fremrykket|fremrykkes|fremrykning|rykket\s+frem|fremskyndet|fremskyndes|forkortet|forkortes|forkortelse|afkortet)\b"), "V", "d", 0),
      (_c(r"\b(?:aflyst(?:e)?|aflyses|aflysning|aflyse|annulleret|annulleres|indstillet|nedlagt)\b"), "C", "d", 0)),
     ((_c(r"\b(?:postponed?|delayed?|delay|pushed\s+back|extended?|deferred?|defer)\b|推迟|延期|延后|延迟|晚点|顺延|延误|延长|展期"), "D", "d", 0),
      (_c(r"\b(?:brought\s+forward|moved\s+(?:up|earlier)|rescheduled\s+earlier|expedited?|shortened?|cut\s+short)\b|提前|提早|缩短"), "V", "d", 0),
      (_c(r"\b(?:cancell?ed|cancell?ation|cancell?s?|called\s+off|scrapped|aborted|annulled)\b|取消|作废|撤销|停办|停开|停止举办|中止"), "C", "d", 0))),
)
_WEEK_DA = _c(r"\buge\s*(\d{1,2})(?:\s*(?:-|–|til|og)\s*(\d{1,2}))?\b")
_WEEK_HYP = _c(r"第\s*(\d{1,2}|[一二三四五六七八九十]{1,3})(?:\s*(?:[-–~至到、和与及])\s*(\d{1,2}|[一二三四五六七八九十]{1,3}))?\s*周|\b(?:week|wk\.?)\s*(\d{1,2})(?:\s*(?:-|–|to|and)\s*(\d{1,2}))?\b")
_FLIP = {"L": "U", "U": "L", "B": "A", "A": "B"}


def _parse_int(s: str) -> int | None:
    if s.isdigit():
        return int(s)
    if "十" in s:
        a, b = s.split("十", 1)
        if (a and a not in _CN_DIG) or (b and b not in _CN_DIG):
            return None
        return (_CN_DIG[a] if a else 1) * 10 + (_CN_DIG[b] if b else 0)
    return _CN_DIG.get(s)


def _neutralize(text: str, is_da: bool) -> str:
    return (_NEUT_DA if is_da else _NEUT_HYP).sub(lambda m: " " * (m.end() - m.start()), text)


def _clause_pol(clause: str, is_da: bool) -> int | None:
    t = _neutralize(clause, is_da)
    if not is_da:
        # One Chinese exception can be expressed with two enclosing markers.
        t = re.sub(r"(除(?:了)?\s*第[^，。；\n]*?周)以外", r"\1", t)
    corr = _CORR_DA if is_da else _CORR_HYP
    neg = len(corr.findall(t))
    t = corr.sub(lambda m: " " * (m.end() - m.start()), t)
    neg += len((_NEG_DA if is_da else _NEG_HYP).findall(t))
    return 1 if neg == 0 else (-1 if neg == 1 else None)


def _extract_poles(text: str, specs: tuple[tuple[re.Pattern[str], str, str, int], ...], is_da: bool) -> tuple[set[str], dict[str, set[str]]]:
    all_p, by_num = set(), {}
    bef = _BEF_DA if is_da else _BEF_HYP
    for pat, pole, mode, back in specs:
        for m in pat.finditer(text):
            neg = bool(bef.search(text[max(0, m.start() - 24):m.start()]))
            if neg and mode != "f":
                continue
            p = _FLIP[pole] if neg else pole
            all_p.add(p)
            seg = text[max(0, m.start() - 10):m.start()] if back else text[m.end():m.end() + 24]
            nums = list(_NUM_RE.finditer(seg))
            if nums:
                key = re.sub(r"[.,](?=\d{3}(?!\d))", "", (nums[-1] if back else nums[0]).group(0)).replace(",", ".")
                by_num.setdefault(key, set()).add(p)
    return all_p, by_num


def _polar_conflict(src: str, hyp: str) -> bool:
    if _UNCERTAIN.search(src) or _UNCERTAIN.search(hyp):
        return False
    # A sentence-level negation count cannot align independently negated clauses.
    if re.search(r"(?<!\d),|,(?!\d)|[;，；]|\b(?:og|eller|and|or)\b", src + " " + hyp, re.I):
        return False
    sp, hp = _clause_pol(src, True), _clause_pol(hyp, False)
    if sp is None or hp is None or sp == hp or (
        sp == -1 and _CLOSE_DA.search(_neutralize(src, True)) and _CLOSE_HYP.search(_neutralize(hyp, False))
    ):
        return False
    return not ((_FREE_NEG.search(src) and _PAID.search(hyp)) or (_FREE_NEG.search(hyp) and _PAID.search(src)))


def _week_map(text: str, is_da: bool) -> dict[int, set[int]]:
    out, pat = {}, _WEEK_DA if is_da else _WEEK_HYP
    # A fronted time adjunct belongs to its following predicate, not to a second week.
    clauses = [part.strip() for part in _SEP_RE.split(text) if part.strip()]
    for i, cl in enumerate(clauses):
        if i + 1 < len(clauses) and pat.search(cl) and not pat.search(clauses[i + 1]):
            remainder = pat.sub("", cl).strip().casefold()
            joined = re.escape(cl) + r"\s*[,，:：]\s*" + re.escape(clauses[i + 1])
            if (remainder in {"", "i", "in", "during", "在", "于", "时", "在时", "期间", "在期间"}
                    and re.search(joined, text)):
                cl += " " + clauses[i + 1]
        pol = _clause_pol(cl, is_da)
        if pol is None:
            continue
        if not is_da and pol == 1 and _CLOSE_HYP.search(_neutralize(cl, False)):
            pol = -1
        for m in pat.finditer(cl):
            for g in m.groups():
                w = _parse_int(g) if g else None
                if w and 1 <= w <= 53:
                    out.setdefault(w, set()).add(pol)
    return out



# Require explicit markers on both sides. A mere absence is not a contradiction.
_CONTRASTS = (
    ("interval_direction",
     _c(r"\bom\s+[\w.,]+\s+(?:sekund|minut|time|dag|uge|måned|år)\w*\b"),
     _c(r"\bfor\s+[\w.,]+\s+\w+\s+siden\b"),
     _c(r"(?:秒|分钟|小时|天|周|星期|个月|年)半?(?:以|之)?后|\bin\s+\w+\s+(?:days?|weeks?|months?|years?)\b"),
     _c(r"(?:秒|分钟|小时|天|周|星期|个月|年)半?(?:以|之)?前|\bago\b")),
    ("route_direction",
     _c(r"\b(?:mod|i retning af|på vej til)\s+(?-i:[A-ZÆØÅ])"),
     _c(r"\b(?:afgår fra|rejser fra|forlader)\b"),
     _c(r"前往|开往|驶向|\b(?:towards?|bound for)\b"),
     _c(r"离开|从.+出发|\b(?:leaving|departing from)\b")),
    ("relative_position",
     _c(r"\b(?:under|nedenunder|neden for)\b"),
     _c(r"\b(?:ved siden af|op ad)\b"),
     _c(r"下方|底下|\b(?:below|underneath|beneath)\b"),
     _c(r"旁边|旁侧|紧邻|\b(?:next to|beside|adjacent to)\b")),
)


def _timing_hints(src: str, hyp: str) -> list[str]:
    hints = []
    if _UNCERTAIN.search(src) or _UNCERTAIN.search(hyp):
        return hints
    for code, sa, sb, ha, hb in _CONTRASTS:
        left = bool(sa.search(src)) - bool(sb.search(src))
        right = bool(ha.search(hyp)) - bool(hb.search(hyp))
        if left * right < 0:
            hints.append(code)
    if (_c(r"\b(?:i|til|på)\s+uge\s+\w+").search(src)
            and not _c(r"\b(?:før|inden|efter|senest|tidligst|fra|indtil)\b").search(src)
            and _c(r"第\s*[一二三四五六七八九十零\d]+\s*周(?:之|以)?[前后]|\b(?:before|after)\s+week\b").search(hyp)):
        hints.append("week_boundary_added")
    if (_c(r"\b(?:flyttet|rykket|ændret|udsat|omlagt)\b.*\bfra\b.+\btil\b").search(src)
            and _c(r"(?:改[到成为至]|调[到至]|推迟到|提前到|\b(?:moved|changed|rescheduled) to\b).+"
                   r"(?:原定|原来|原先|之前是|\b(?:originally|previously)\b)").search(hyp)):
        # Full mode already requires clocks in source order. A reversed role order is suspect.
        hints.append("reschedule_roles")
    return hints


def check_relations(src: str, hyp: str) -> list[str]:
    if not src or not hyp or not src.strip() or not hyp.strip():
        return []
    reasons = _timing_hints(src, hyp)
    sl, hl = [x.strip() for x in src.splitlines() if x.strip()], [x.strip() for x in hyp.splitlines() if x.strip()]
    if (len(sl) == len(hl) and any(_polar_conflict(a, b) for a, b in zip(sl, hl))) or (len(sl) != len(hl) and _polar_conflict(src, hyp)):
        reasons.append("polarity_inversion")
    sa, sn = _extract_poles(src, _QTY_DA, True)
    ha, hn = _extract_poles(hyp, _QTY_HYP, False)
    shared = set(sn) & set(hn)
    if any(len(sn[k]) == 1 and len(hn[k]) == 1 and sn[k] != hn[k] for k in shared) or (
        not shared and (not sn or not hn) and len(sa) == 1 and len(ha) == 1 and sa != ha and not _RANGE_RE.search(src) and not _RANGE_RE.search(hyp)
    ):
        reasons.append("quantity_bound_conflict")
    for code, da_spec, hyp_spec in _AXES:
        sp, source_anchors = _extract_poles(src, da_spec, True)
        hp, target_anchors = _extract_poles(hyp, hyp_spec, False)
        if source_anchors and target_anchors and source_anchors.keys().isdisjoint(target_anchors):
            continue
        if len(sp) == 1 and len(hp) == 1 and sp != hp:
            reasons.append(code)
    sw, hw = _week_map(src, True), _week_map(hyp, False)
    if any(len(sw[w]) == 1 and len(hw[w]) == 1 and sw[w] != hw[w] for w in set(sw) & set(hw)):
        reasons.append("week_negation_conflict")
    return reasons
