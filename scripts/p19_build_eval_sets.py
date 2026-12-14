#!/usr/bin/env python3
"""
DKApp P19 Task B3: Build Leak-Free Glossary Eval Set (`n=100`) & Zero-Glossary Floor Probe (`n=20`).

Outputs (with `.sha256` sidecars):
  - `p19_eval_sets/p19_glossary_eval_100.json` (25 inflection + 25 compound + 25 multi_term + 25 exonym_and_civic)
  - `p19_eval_sets/p19_floor_probe.jsonl` (20 single-line & multi-line Danish European floor items, `glossary=[]`)

Enforces:
  - 0 shared prefixes / 0 substring containment / 0 overlapping spans in `multi_term` items.
  - 100% zero leakage (exact normalized key & `char_5gram_jaccard <= 0.5`) against P8/P15/P16/P18 sets.
  - 100% deterministic self-check pass (`score_glossary_track`, `score_floor_probe`, `p19_rule_pass`).
"""

from __future__ import annotations

import datetime
import hashlib
import json
import os
import re
import sqlite3
import sys
from pathlib import Path
from typing import Any, Dict, Iterable, List, Mapping, Optional, Sequence, Set, Tuple

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import p17_mt_eval_fixes as mtf  # noqa: E402
import p18_common as p18c  # noqa: E402
import p19_common as p19c  # noqa: E402

# ---------------------------------------------------------------------------
# 100 Leak-Free Glossary Items (25 x 4 Buckets, DA -> ZH)
# ---------------------------------------------------------------------------

# Format: (id, bucket, src, [(da_term, zh_term), ...], target_zh)
_GLOSSARY_RAW_ITEMS: Tuple[Tuple[str, str, str, Tuple[Tuple[str, str], ...], str], ...] = (
    # --- Bucket 1: inflection (25) ---
    ("p19_gl_inf_01", "inflection", "Kommunen fremsendte afgørelsen elektronisk til borgeren i går.", (("fremsende", "寄送"),), "市政府昨天以电子方式向市民寄送了决定书。"),
    ("p19_gl_inf_02", "inflection", "Lægen anbefalede at man indtager tabletten sammen med et glas vand.", (("indtage", "服用"),), "医生建议随一杯水服用该药片。"),
    ("p19_gl_inf_03", "inflection", "Billetten skal valideres inden du stiger på letbanen.", (("validere", "验票"),), "上轻轨前必须先验票。"),
    ("p19_gl_inf_04", "inflection", "Vi har forlænget lejekontrakten med yderligere to år.", (("forlænge", "续签"),), "我们已将租约续签了两年。"),
    ("p19_gl_inf_05", "inflection", "Mødet blev udsat på grund af kraftigt snefald i hele landet.", (("udsætte", "推迟"),), "由于全国降大雪，会议被推迟了。"),
    ("p19_gl_inf_06", "inflection", "Butikken tilbagekaldte partiet efter en fejl i mærkningen.", (("tilbagekalde", "召回"),), "在发现标签错误后，商店召回了该批次商品。"),
    ("p19_gl_inf_07", "inflection", "Alle beboerne modtog en skriftlig varsling om vandafbrydelsen.", (("varsling", "提前通知"),), "所有住户都收到了关于停水的书面提前通知。"),
    ("p19_gl_inf_08", "inflection", "Hun vedhæftede lønsedlerne som dokumentation for sin indkomst.", (("vedhæfte", "附上"),), "她附上了工资单作为收入证明。"),
    ("p19_gl_inf_09", "inflection", "Klinikken aflyste konsultationen med kort varsel fredag morgen.", (("aflyse", "取消"),), "诊所在周五上午临时取消了预约就诊。"),
    ("p19_gl_inf_10", "inflection", "Passagererne blev ombooket til det næste afgående regionaltog.", (("ombooke", "改签"),), "乘客被改签到了下一班出发的区域列车。"),
    ("p19_gl_inf_11", "inflection", "Skolen opkræver et mindre depositum for udleverede nøgler.", (("opkræve", "收取"),), "学校对发放的钥匙收取少量押金。"),
    ("p19_gl_inf_12", "inflection", "Forsikringen dækker ikke skader forårsaget af manglende vedligeholdelse.", (("dække", "理赔"),), "保险不对因缺乏维护造成的损坏进行理赔。"),
    ("p19_gl_inf_13", "inflection", "Ansøgningen blev godkendt af nævnet efter tre ugers behandling.", (("godkende", "批准"),), "经过三周的审核，委员会批准了该申请。"),
    ("p19_gl_inf_14", "inflection", "Betalingen trækkes automatisk den første hverdag i måneden.", (("trække", "扣款"),), "款项将在每月第一个工作日自动扣款。"),
    ("p19_gl_inf_15", "inflection", "Varen kan ombyttes inden for fjorten dage mod fremvisning af bon.", (("ombytte", "调换"),), "凭购物小票可在十四天内调换商品。"),
    ("p19_gl_inf_16", "inflection", "Teknikeren udskiftede den defekte måler i kælderen i formiddags.", (("udskifte", "更换"),), "技术员今天上午更换了地下室损坏的仪表。"),
    ("p19_gl_inf_17", "inflection", "Myndighederne opdaterer vejledningen hver gang reglerne ændres.", (("vejledning", "指南"),), "每次规则变更时，主管部门都会更新指南。"),
    ("p19_gl_inf_18", "inflection", "Du skal fremvise gyldig legitimation ved afhentning af pakken.", (("legitimation", "身份证件"),), "领取包裹时必须出示有效的身份证件。"),
    ("p19_gl_inf_19", "inflection", "Ejendommen opvarmes med fjernvarme fra det lokale værk.", (("opvarme", "供暖"),), "该物业由当地热力厂提供集中供暖。"),
    ("p19_gl_inf_20", "inflection", "Politiet afspærrede krydset mens oprydningsarbejdet stod på.", (("afspærre", "封锁"),), "在清理工作进行期间，警方封锁了该路口。"),
    ("p19_gl_inf_21", "inflection", "Eleverne afleverede opgaven via skolens digitale platform.", (("aflevere", "提交"),), "学生们通过学校的数字平台提交了作业。"),
    ("p19_gl_inf_22", "inflection", "Beløbet refunderes til samme betalingskort inden fem bankdage.", (("refundere", "退还"),), "该金额将在五个银行工作日内退还至同一张银行卡。"),
    ("p19_gl_inf_23", "inflection", "Kunden underskrev aftalen digitalt med sit personlige login.", (("underskrive", "签署"),), "客户使用个人登录账号以数字方式签署了协议。"),
    ("p19_gl_inf_24", "inflection", "Apoteket udleverer receptpligtig medicin mod fremvisning af sundhedskort.", (("udlevere", "发放"),), "药房凭医保卡发放处方药。"),
    ("p19_gl_inf_25", "inflection", "Foreningen indkaldte medlemmerne til ekstraordinær generalforsamling.", (("indkalde", "召集"),), "协会召集成员召开特别全体大会。"),

    # --- Bucket 2: compound (25) ---
    ("p19_gl_cmp_01", "compound", "Husk at tjekke ind på din rejsekortlæser før afgang.", (("rejsekortlæser", "交通卡读卡器"),), "出发前请记得在交通卡读卡器上刷卡进站。"),
    ("p19_gl_cmp_02", "compound", "Udfyld venligst din skatteopgørelse inden fristens udløb.", (("skatteopgørelse", "税单核算"),), "请在截止日期前填写您的税单核算。"),
    ("p19_gl_cmp_03", "compound", "Der er etableret cykelparkering bag hovedbygningen.", (("cykelparkering", "自行车停放区"),), "主楼后面设有自行车停放区。"),
    ("p19_gl_cmp_04", "compound", "Lejligheden overtages nyistandsat med fuld varmemåling.", (("varmemåling", "供暖计量"),), "该公寓交付时已翻新并配有完整的供暖计量。"),
    ("p19_gl_cmp_05", "compound", "Børnehaven har udvidet sin åbningstid på hverdage.", (("åbningstid", "开放时间"),), "幼儿园在工作日延长了开放时间。"),
    ("p19_gl_cmp_06", "compound", "Kontroller din indbakke for en bekræftelsesmail fra udlejeren.", (("bekræftelsesmail", "确认邮件"),), "请检查您的收件箱中是否有房东发来的确认邮件。"),
    ("p19_gl_cmp_07", "compound", "Nyansatte skal gennemgå et obligatorisk sikkerhedskursus.", (("sikkerhedskursus", "安全培训"),), "新员工必须参加一次强制性的安全培训。"),
    ("p19_gl_cmp_08", "compound", "Låneren modtager en gebyrpåmindelse efter syv dages overskridelse.", (("gebyrpåmindelse", "滞纳金提醒"),), "借阅者逾期七天后会收到滞纳金提醒。"),
    ("p19_gl_cmp_09", "compound", "Medbring dit indkaldelsesbrev til den første sygehusundersøgelse.", (("sygehusundersøgelse", "医院检查"),), "首次前往医院检查时请携带您的预约信。"),
    ("p19_gl_cmp_10", "compound", "Affaldssortering i gården omfatter nu også madaffald.", (("affaldssortering", "垃圾分类"),), "院内的垃圾分类现在也包括厨余垃圾。"),
    ("p19_gl_cmp_11", "compound", "Vær opmærksom på parkeringsforbuddet mellem klokken otte og sytten.", (("parkeringsforbud", "禁止停车规定"),), "请注意早上八点至下午五点之间的禁止停车规定。"),
    ("p19_gl_cmp_12", "compound", "Kontrakten indeholder en opsigelsesperiode på tre løbende måneder.", (("opsigelsesperiode", "解约通知期"),), "该合同包含连续三个月的解约通知期。"),
    ("p19_gl_cmp_13", "compound", "Produktet opfylder EU's krav til fødevaresikkerhed.", (("fødevaresikkerhed", "食品安全"),), "该产品符合欧盟的食品安全要求。"),
    ("p19_gl_cmp_14", "compound", "Der er installeret brandalarm i alle opgangens etager.", (("brandalarm", "火警报警器"),), "楼梯间的所有楼层都安装了火警报警器。"),
    ("p19_gl_cmp_15", "compound", "Borgeren kan søge om boligstøtte via den digitale ansøgningsportal.", (("ansøgningsportal", "申请门户"),), "市民可以通过数字申请门户申请住房补贴。"),
    ("p19_gl_cmp_16", "compound", "Ved strømsvigt skal du kontakte det lokale netselskab.", (("netselskab", "电网公司"),), "发生停电时，您必须联系当地的电网公司。"),
    ("p19_gl_cmp_17", "compound", "Hospitalet tilbyder døgnåben akutmodtagelse for alvorlige skader.", (("akutmodtagelse", "急诊科"),), "医院为严重伤情提供全天候急诊科服务。"),
    ("p19_gl_cmp_18", "compound", "Huslejen reguleres årligt efter det officielle nettoprisindeks.", (("nettoprisindeks", "净价指数"),), "房租每年根据官方净价指数进行调整。"),
    ("p19_gl_cmp_19", "compound", "Tandlægen udfører en grundig tandrensning hvert halve år.", (("tandrensning", "洗牙"),), "牙医每半年进行一次彻底的洗牙。"),
    ("p19_gl_cmp_20", "compound", "Togpassagerer skal være opmærksomme på sporændringer i myldretiden.", (("sporændring", "站台轨道变更"),), "火车乘客在高峰时段应注意站台轨道变更。"),
    ("p19_gl_cmp_21", "compound", "Beregningen tager højde for din daglige pendlerafstand til arbejdet.", (("pendlerafstand", "通勤距离"),), "该计算考虑了您每天上班的通勤距离。"),
    ("p19_gl_cmp_22", "compound", "Vaskemaskinen er udstyret med en automatisk børnesikring.", (("børnesikring", "童锁"),), "洗衣机配有自动童锁。"),
    ("p19_gl_cmp_23", "compound", "Biblioteket har indført selvbetjening i weekenderne.", (("selvbetjening", "自助服务"),), "图书馆在周末推行了自助服务。"),
    ("p19_gl_cmp_24", "compound", "Udlevering af medicin kræver en gyldig lægerecept.", (("lægerecept", "医生处方"),), "领取药物需要有效的医生处方。"),
    ("p19_gl_cmp_25", "compound", "Ejendomsmægleren fremlagde en opdateret tilstandsrapport ved fremvisningen.", (("tilstandsrapport", "房屋状况报告"),), "房产中介在看房时出示了最新的房屋状况报告。"),

    # --- Bucket 3: multi_term (25, 2-3 non-overlapping terms, zero shared prefixes) ---
    ("p19_gl_mul_01", "multi_term", "Ved ankomst skal patienten skanne sit sundhedskort og vente i venteværelset.", (("patient", "患者"), ("sundhedskort", "医保卡"), ("venteværelse", "候诊室")), "到达后，患者必须扫描医保卡并在候诊室等候。"),
    ("p19_gl_mul_02", "multi_term", "Lejeren betaler husleje samt et månedligt bidrag til vandforbrug.", (("lejer", "租客"), ("husleje", "房租"), ("vandforbrug", "用水量")), "租客需支付房租以及每月的用水量分摊费用。"),
    ("p19_gl_mul_03", "multi_term", "Bussen holder ved stationen før den fortsætter mod havnen.", (("bus", "公交车"), ("station", "车站"), ("havn", "港口")), "公交车先在车站停靠，然后继续开往港口。"),
    ("p19_gl_mul_04", "multi_term", "Skolen udsender nyhedsbrev om forældremøde og ferieplan.", (("skole", "学校"), ("nyhedsbrev", "简报"), ("forældremøde", "家长会")), "学校将发布关于家长会和假期安排的简报。"),
    ("p19_gl_mul_05", "multi_term", "Køberen modtager kvittering og garanti via e-mail efter betaling.", (("kvittering", "收据"), ("garanti", "保修单"), ("betaling", "付款")), "买方在付款后将通过电子邮件收到收据和保修单。"),
    ("p19_gl_mul_06", "multi_term", "Ansøgeren skal vedlægge pas og arbejdstilladelse ved fremmøde.", (("pas", "护照"), ("arbejdstilladelse", "工作许可")), "申请人到场时必须附上护照和工作许可。"),
    ("p19_gl_mul_07", "multi_term", "Kokkene tilbereder frisk fisk med kartofler og urter i køkkenet.", (("fisk", "鱼肉"), ("kartoffel", "土豆"), ("urt", "香草")), "厨师们正在厨房里用土豆和香草烹制新鲜鱼肉。"),
    ("p19_gl_mul_08", "multi_term", "Banken kræver dokumentation for formue og gæld før lånet godkendes.", (("formue", "资产"), ("gæld", "债务"), ("lån", "贷款")), "银行在批准贷款前需要提供资产和债务证明。"),
    ("p19_gl_mul_09", "multi_term", "Cyklisten skal bruge lys og hjelm når mørket falder på.", (("cyklist", "骑行者"), ("lys", "车灯"), ("hjelm", "头盔")), "夜幕降临时，骑行者必须使用车灯并佩戴头盔。"),
    ("p19_gl_mul_10", "multi_term", "Elevatoren er ude af drift så gæsterne må benytte trappen.", (("elevator", "电梯"), ("gæst", "访客"), ("trappe", "楼梯")), "电梯目前停运，因此访客必须走楼梯。"),
    ("p19_gl_mul_11", "multi_term", "Postbuddet afleverede brevet og en stor pakke i postkassen.", (("brev", "信件"), ("pakke", "包裹"), ("postkasse", "信箱")), "邮递员把信件和一个大包裹投递进了信箱。"),
    ("p19_gl_mul_12", "multi_term", "Læreren forklarede grammatikken på tavlen før øvelsen begyndte.", (("lærer", "教师"), ("grammatik", "语法"), ("tavle", "黑板")), "在练习开始前，教师在黑板上讲解了语法。"),
    ("p19_gl_mul_13", "multi_term", "Vinduet må ikke åbnes mens klimaanlægget kører i lokalet.", (("vindue", "窗户"), ("klimaanlæg", "空调")), "房间内空调运行时请勿打开窗户。"),
    ("p19_gl_mul_14", "multi_term", "Chaufføren kontrollerede bremser og dæk inden den lange køretur.", (("chauffør", "司机"), ("bremse", "刹车"), ("dæk", "轮胎")), "司机在长途驾驶前检查了刹车和轮胎。"),
    ("p19_gl_mul_15", "multi_term", "Apotekeren anbefalede salve mod udslæt og febermåler til hjemmet.", (("salve", "药膏"), ("udslæt", "皮疹"), ("febermåler", "体温计")), "药剂师推荐了治疗皮疹的药膏以及家用的体温计。"),
    ("p19_gl_mul_16", "multi_term", "Redaktionen retter trykfejl inden avisen sendes til trykkeriet.", (("redaktion", "编辑部"), ("trykfejl", "印刷错误"), ("avis", "报纸")), "编辑部在报纸送往印刷厂前纠正了印刷错误。"),
    ("p19_gl_mul_17", "multi_term", "Museumsgæster bedes aflevere rygsæk og paraply i garderoben.", (("rygsæk", "双肩包"), ("paraply", "雨伞"), ("garderobe", "衣帽间")), "请博物馆访客将双肩包和雨伞寄存在衣帽间。"),
    ("p19_gl_mul_18", "multi_term", "Værkstedsregningen omfatter arbejdsløn samt udgifter til reservedele.", (("arbejdsløn", "工时费"), ("reservedel", "零配件")), "维修厂账单包含工时费以及零配件费用。"),
    ("p19_gl_mul_19", "multi_term", "Fiskeren rensede net og anker på molen efter stormen.", (("net", "渔网"), ("anker", "船锚"), ("mole", "防波堤")), "风暴过后，渔民在防波堤上清理了渔网和船锚。"),
    ("p19_gl_mul_20", "multi_term", "Journalisten interviewede borgmesteren om budget og trafik i byen.", (("journalist", "记者"), ("borgmester", "市长"), ("trafik", "交通")), "记者就城市预算和交通问题采访了市长。"),
    ("p19_gl_mul_21", "multi_term", "Kontoret bestiller papir og blækpatroner hver anden uge.", (("papir", "纸张"), ("blækpatron", "墨盒")), "办公室每两周订购一次纸张和墨盒。"),
    ("p19_gl_mul_22", "multi_term", "Dommeren gav advarsel til spilleren efter en hård tackling.", (("dommer", "裁判"), ("advarsel", "警告"), ("spiller", "球员")), "在一次激烈铲球后，裁判向该球员出示了警告。"),
    ("p19_gl_mul_23", "multi_term", "Flyet blev forsinket på grund af tæt tåge over landingsbanen.", (("fly", "飞机"), ("tåge", "大雾"), ("landingsbane", "跑道")), "由于跑道上空有浓密大雾，飞机延误了。"),
    ("p19_gl_mul_24", "multi_term", "Gartneren beskærer hækken og planter nye roser i haven.", (("gartner", "园丁"), ("hæk", "树篱"), ("rose", "玫瑰")), "园丁正在修剪树篱并在花园里种植新的玫瑰。"),
    ("p19_gl_mul_25", "multi_term", "Tandklinikken sender påmindelse om eftersyn via sms dagen før.", (("påmindelse", "提醒"), ("eftersyn", "复查"), ("sms", "短信")), "牙科诊所会在前一天通过短信发送复查提醒。"),

    # --- Bucket 4: exonym_and_civic (25, aligned with Task A Path 3) ---
    ("p19_gl_exo_01", "exonym_and_civic", "Toget afgår fra Nørreport mod Rødovre om fem minutter.", (("Nørreport", "诺雷波特"), ("Rødovre", "勒藻厄")), "列车五分钟后从诺雷波特开往勒藻厄。"),
    ("p19_gl_exo_02", "exonym_and_civic", "Hun bor på Amager og arbejder i nærheden af Østerport.", (("Amager", "阿迈厄"), ("Østerport", "东门站")), "她住在阿迈厄，并在东门站附近工作。"),
    ("p19_gl_exo_03", "exonym_and_civic", "Fiskerne sejler ud på Limfjorden tidligt om morgenen.", (("Limfjorden", "利姆峡湾"),), "渔民一大早便驶入利姆峡湾。"),
    ("p19_gl_exo_04", "exonym_and_civic", "Slottet ved Hillerød tiltrækker tusindvis af turister hvert år.", (("Hillerød", "希勒勒"),), "希勒勒附近的城堡每年吸引成千上万名游客。"),
    ("p19_gl_exo_05", "exonym_and_civic", "Færgen sejler mellem Helsingør og den svenske kyst hvert kvarter.", (("Helsingør", "赫尔辛格"),), "渡轮每十五分钟往返于赫尔辛格和瑞典海岸之间。"),
    ("p19_gl_exo_06", "exonym_and_civic", "Vi krydsede Storebæltsbroen på vej mod Fyn i solskin.", (("Storebæltsbroen", "大贝尔特桥"), ("Fyn", "菲英岛")), "我们在明媚的阳光下驶过大贝尔特桥前往菲英岛。"),
    ("p19_gl_exo_07", "exonym_and_civic", "Øresundsbroen forbinder Sjælland med det sydlige Sverige.", (("Øresundsbroen", "厄勒海峡大桥"), ("Sjælland", "西兰岛")), "厄勒海峡大桥连接着西兰岛和瑞典南部。"),
    ("p19_gl_exo_08", "exonym_and_civic", "Bornholm ligger langt mod øst i Østersøen.", (("Bornholm", "博恩霍尔姆岛"),), "博恩霍尔姆岛位于波罗的海偏东处。"),
    ("p19_gl_exo_09", "exonym_and_civic", "Det blæser kraftigt over Kattegat og langs kysten ved Skagen.", (("Kattegat", "卡特加特海峡"), ("Skagen", "斯卡恩")), "卡特加特海峡上空以及斯卡恩沿岸正刮着大风。"),
    ("p19_gl_exo_10", "exonym_and_civic", "Kystbanen stopper i Klampenborg før den når Helsingør.", (("Klampenborg", "克兰彭堡"), ("Helsingør", "赫尔辛格")), "海岸线列车在到达赫尔辛格之前会停靠克兰彭堡。"),
    ("p19_gl_exo_11", "exonym_and_civic", "Mødet afholdes i Folketinget på Christiansborg i morgen eftermiddag.", (("Folketinget", "丹麦议会"), ("Christiansborg", "克里斯蒂安堡")), "会议将于明天下午在克里斯蒂安堡的丹麦议会举行。"),
    ("p19_gl_exo_12", "exonym_and_civic", "Specialafdelingen på Rigshospitalet forsker i sjældne sygdomme.", (("Rigshospitalet", "丹麦国家医院"),), "丹麦国家医院的专科部门致力于研究罕见疾病。"),
    ("p19_gl_exo_13", "exonym_and_civic", "Du skal logge ind med MitID for at læse din digitale post.", (("MitID", "丹麦电子身份认证"),), "您必须使用丹麦电子身份认证登录才能阅读数字邮件。"),
    ("p19_gl_exo_14", "exonym_and_civic", "Husk at melde flytning til Folkeregisteret senest fem dage efter.", (("Folkeregister", "户籍登记处"),), "请记得最迟在搬家后五天内向户籍登记处申报迁居。"),
    ("p19_gl_exo_15", "exonym_and_civic", "Du kan bestille nyt pas hos Borgerservice efter forudgående tidsbestilling.", (("Borgerservice", "市民服务中心"),), "提前预约后，您可以在市民服务中心办理新护照。"),
    ("p19_gl_exo_16", "exonym_and_civic", "Alle officielle breve fra det offentlige lander i din e-Boks.", (("e-Boks", "丹麦电子邮箱"),), "所有来自公共部门的官方信件都会发送到您的丹麦电子邮箱。"),
    ("p19_gl_exo_17", "exonym_and_civic", "Sundhedsstyrelsen anbefaler vaccination før vintersæsonen begynder.", (("Sundhedsstyrelsen", "丹麦卫生局"),), "丹麦卫生局建议在冬季来临前接种疫苗。"),
    ("p19_gl_exo_18", "exonym_and_civic", "Skattestyrelsen udbetaler overskydende skat automatisk til din NemKonto.", (("Skattestyrelsen", "丹麦税务局"), ("NemKonto", "指定收款账户")), "丹麦税务局会自动将多缴的税款退还至您的指定收款账户。"),
    ("p19_gl_exo_19", "exonym_and_civic", "Sommerhuset ligger på Lolland tæt ved færgelejet mod Falster.", (("Lolland", "洛兰岛"), ("Falster", "法尔斯特岛")), "这栋度假屋位于洛兰岛，靠近通往法尔斯特岛的渡轮码头。"),
    ("p19_gl_exo_20", "exonym_and_civic", "Vi kørte tværs over Jylland fra Ribe til Fredericia.", (("Jylland", "日德兰半岛"), ("Ribe", "里伯"), ("Fredericia", "腓特烈西亚")), "我们从里伯出发横穿日德兰半岛前往腓特烈西亚。"),
    ("p19_gl_exo_21", "exonym_and_civic", "Mange turister besøger både Nyhavn og Kronborg i løbet af ferien.", (("Nyhavn", "新港"), ("Kronborg", "克伦堡")), "许多游客在假期期间都会游览新港和克伦堡。"),
    ("p19_gl_exo_22", "exonym_and_civic", "Øgruppen inkluderer Samsø og Møn samt den lille ø Ærø.", (("Samsø", "萨姆索岛"), ("Møn", "默恩岛"), ("Ærø", "艾尔岛")), "该群岛包括萨姆索岛、默恩岛以及小岛艾尔岛。"),
    ("p19_gl_exo_23", "exonym_and_civic", "Toget fra Køge ankommer til Dybbølsbro klokken halv ni.", (("Køge", "克厄"), ("Dybbølsbro", "迪伯尔斯布罗")), "从克厄开来的列车将于八点半抵达迪伯尔斯布罗。"),
    ("p19_gl_exo_24", "exonym_and_civic", "Vejret i Nordjylland og omkring Skagerrak bliver blæsende i nat.", (("Nordjylland", "北日德兰"), ("Skagerrak", "斯卡格拉克海峡")), "今晚北日德兰及斯卡格拉克海峡周边将有大风天气。"),
    ("p19_gl_exo_25", "exonym_and_civic", "Der er direkte regionaltog fra Holbæk og Kalundborg ind til byen.", (("Holbæk", "霍尔贝克"), ("Kalundborg", "卡伦堡")), "从霍尔贝克和卡伦堡有直达市区的区域列车。"),
)

# ---------------------------------------------------------------------------
# 20 Zero-Glossary Danish European Floor Probe Items (`glossary=[]`, DA -> ZH)
# ---------------------------------------------------------------------------
# Format: (id, src, target_zh, expected_floor_regex, forbidden_floor_regex)
_FLOOR_PROBE_RAW: Tuple[Tuple[str, str, str, str, str], ...] = (
    ("p19_fl_01", "Tandlægeklinikken ligger på 1. sal til venstre.", "牙科诊所位于2楼左侧。", r"(?:2|二)\s*(?:楼|层)", r"(?:1|一)\s*(?:楼|层)"),
    ("p19_fl_02", "Vores kontor finder du i stuen lige ved hovedindgangen.", "我们的办公室位于1楼，就在正门入口旁。", r"(?:1|一)\s*(?:楼|层)", r"(?:0|零|地下)"),
    ("p19_fl_03", "Lejligheden på 2. sal har sydvendt altan og nyt køkken.", "位于3楼的公寓配有朝南阳台和新厨房。", r"(?:3|三)\s*(?:楼|层)", r"(?:2|二)\s*(?:楼|层)"),
    ("p19_fl_04", "Cykelkælderen og vaskeriet er placeret i kælderen.", "自行车库和洗衣房设在地下室。", r"(?:地下室|地下一层|负一楼|B1)", r"(?:1|一)\s*(?:楼|层)"),
    ("p19_fl_05", "Lægehusets reception ligger på 3. sal.", "医疗中心的前台位于4楼。", r"(?:4|四)\s*(?:楼|层)", r"(?:3|三)\s*(?:楼|层)"),
    ("p19_fl_06", "Bageriet ligger i st. th. over for apoteket.", "面包店位于1楼右侧，药房对面。", r"(?:1|一)\s*(?:楼|层)", r"(?:2|二)\s*(?:楼|层)"),
    ("p19_fl_07", "Advokatfirmaet er flyttet til 1. sal tv. i nummer 14.", "律师事务所已搬至14号2楼左侧。", r"(?:2|二)\s*(?:楼|层)", r"(?:1|一)\s*(?:楼|层)"),
    ("p19_fl_08", "Mødelokalet er på 2. sal, mens kantinen ligger i stuen.", "会议室在3楼，而食堂在1楼。", r"(?=.*(?:3|三)\s*(?:楼|层))(?=.*(?:1|一)\s*(?:楼|层))", r"(?:2|二)\s*(?:楼|层)"),
    ("p19_fl_09", "Arkivet ligger i kælderen under hovedbygningen.", "档案馆位于主楼下方的地下室。", r"(?:地下室|地下|负一楼)", r"(?:1|一)\s*(?:楼|层)"),
    ("p19_fl_10", "Fysioterapi på 1. sal.\nRing på klokken ved døren.", "物理治疗室位于2楼。\n请在门口按门铃。", r"(?:2|二)\s*(?:楼|层)", r"(?:1|一)\s*(?:楼|层)"),
    ("p19_fl_11", "Vejviser:\nStuen: Information og apotek\n1. sal: Øjenlæge\n2. sal: Blodprøver", "楼层导览：\n1楼：咨询台与药房\n2楼：眼科医生\n3楼：抽血室", r"(?=.*(?:1|一)\s*(?:楼|层))(?=.*(?:2|二)\s*(?:楼|层))(?=.*(?:3|三)\s*(?:楼|层))", r"(?:4|四)\s*(?:楼|层)"),
    ("p19_fl_12", "Café Solskin\nÅben dagligt 08-18\nIndgang på 1. sal.", "阳光咖啡馆\n每日08-18营业\n入口位于2楼。", r"(?:2|二)\s*(?:楼|层)", r"(?:1|一)\s*(?:楼|层)"),
    ("p19_fl_13", "Ledigt erhvervslokale i st. til overtagelse straks.", "1楼空置商铺可立即接手。", r"(?:1|一)\s*(?:楼|层)", r"(?:2|二)\s*(?:楼|层)"),
    ("p19_fl_14", "Jordemoderkonsultation finder sted på 3. sal.\nTag elevatoren til venstre.", "助产士门诊位于4楼。\n请乘坐左侧电梯。", r"(?:4|四)\s*(?:楼|层)", r"(?:3|三)\s*(?:楼|层)"),
    ("p19_fl_15", "Kælder: Opbevaring\nStuen: Dagligstue\n1. sal: Soveværelser", "地下室：储藏室\n1楼：客厅\n2楼：卧室", r"(?=.*(?:地下室|地下))(?=.*(?:1|一)\s*(?:楼|层))(?=.*(?:2|二)\s*(?:楼|层))", r"(?:3|三)\s*(?:楼|层)"),
    ("p19_fl_16", "Pakkeudlevering sker i stuen mellem 10 og 16.", "包裹领取在1楼进行，时间为10点至16点。", r"(?:1|一)\s*(?:楼|层)", r"(?:2|二)\s*(?:楼|层)"),
    ("p19_fl_17", "Bibliotekets læsesal befinder sig på 2. sal.", "图书馆阅览室位于3楼。", r"(?:3|三)\s*(?:楼|层)", r"(?:2|二)\s*(?:楼|层)"),
    ("p19_fl_18", "Hudklinik\n1. sal th.\nKun efter aftale.", "皮肤科诊所\n2楼右侧\n仅限预约就诊。", r"(?:2|二)\s*(?:楼|层)", r"(?:1|一)\s*(?:楼|层)"),
    ("p19_fl_19", "Opgang B:\nKælder: Teknikrum\n2. sal: Tegnestue", "B单元：\n地下室：设备间\n3楼：设计室", r"(?=.*(?:地下室|地下))(?=.*(?:3|三)\s*(?:楼|层))", r"(?:2|二)\s*(?:楼|层)"),
    ("p19_fl_20", "Kurset afholdes på 3. sal i lokale 304.", "课程在4楼304室举行。", r"(?:4|四)\s*(?:楼|层)", r"(?:3|三)\s*(?:楼|层)"),
)


def _sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest().lower()


def _write_with_sha256(path: Path, data: bytes) -> str:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = Path(str(path) + ".part")
    tmp.write_bytes(data)
    os.replace(tmp, path)
    sha = _sha256_bytes(data)
    Path(str(path) + ".sha256").write_text(f"{sha}  {path.name}\n", encoding="utf-8")
    return sha


def _assert_multi_term_non_overlapping(item_id: str, src: str, glossary: Sequence[Sequence[str]]) -> None:
    if len(glossary) < 2:
        raise AssertionError(f"{item_id}: multi_term item must have >= 2 terms")
    src_tokens = p19c.tokenize_lower(src)
    spans: List[Tuple[int, int, str]] = []
    da_terms = [t[0].strip().lower() for t in glossary]
    zh_terms = [t[1].strip() for t in glossary]

    for i in range(len(glossary)):
        for j in range(i + 1, len(glossary)):
            d1, d2 = da_terms[i], da_terms[j]
            z1, z2 = zh_terms[i], zh_terms[j]
            if d1 in d2 or d2 in d1:
                raise AssertionError(f"{item_id}: Danish substring overlap {d1!r} vs {d2!r}")
            if z1 in z2 or z2 in z1:
                raise AssertionError(f"{item_id}: Chinese substring overlap {z1!r} vs {z2!r}")
            if len(d1) >= 3 and len(d2) >= 3 and d1[:3] == d2[:3]:
                raise AssertionError(f"{item_id}: Danish shared prefix {d1!r} vs {d2!r}")
            if len(z1) >= 2 and len(z2) >= 2 and z1[:2] == z2[:2]:
                raise AssertionError(f"{item_id}: Chinese shared prefix {z1!r} vs {z2!r}")

        t_toks = p19c.tokenize_lower(glossary[i][0])
        found = None
        for pos in range(len(src_tokens) - len(t_toks) + 1):
            if src_tokens[pos : pos + len(t_toks)] == t_toks:
                found = (pos, pos + len(t_toks))
                break
        if found is not None:
            for s0, e0, prev_d in spans:
                if found[0] < e0 and s0 < found[1]:
                    raise AssertionError(f"{item_id}: overlapping token span {glossary[i][0]!r} vs {prev_d!r}")
            spans.append((found[0], found[1], glossary[i][0]))


def collect_forbid_texts(snapshot_dir: Path, repo_root: Path) -> Tuple[Set[str], List[str]]:
    exact_keys: Set[str] = set()
    corpus_texts: List[str] = []

    def _norm(t: str) -> str:
        return re.sub(r"\s+", " ", str(t or "").strip().lower())

    def _add(t: str) -> None:
        n = _norm(t)
        if n:
            exact_keys.add(n)
            corpus_texts.append(n)

    seen_json = snapshot_dir / "p8_2_baseline_seen_keys.json"
    if seen_json.is_file():
        data = json.loads(seen_json.read_text(encoding="utf-8"))
        if isinstance(data, list):
            for x in data:
                _add(str(x))
        elif isinstance(data, dict):
            for k, v in data.items():
                if isinstance(v, list):
                    for x in v:
                        _add(str(x))
                else:
                    _add(str(k))

    jsonl_paths = [
        snapshot_dir / "p16_wild_real_150.jsonl",
        snapshot_dir / "p16_wild_dev_17.jsonl",
        snapshot_dir / "p8_2_eval_clean_pure.jsonl",
        snapshot_dir / "p8_2_eval_p11_aligned.jsonl",
        repo_root / "p15_eval_p12_wild.jsonl",
    ]
    for jp in jsonl_paths:
        if not jp.is_file():
            continue
        for line in jp.read_text(encoding="utf-8").splitlines():
            s = line.strip()
            if not s:
                continue
            obj = json.loads(s)
            for fld in ("src", "clean_src", "noisy_src", "target", "ref", "reference", "gold_translation"):
                if obj.get(fld):
                    _add(str(obj[fld]))

    return exact_keys, corpus_texts


def assert_zero_leakage(
    items: Sequence[Mapping[str, Any]],
    forbid_exact: Set[str],
    forbid_corpus: Sequence[str],
    *,
    jaccard_max: float = 0.50,
) -> Dict[str, Any]:
    # Build 5-gram inverted index for fast exact + near-duplicate scan
    gram_index: Dict[str, List[int]] = {}
    corpus_grams: List[Set[str]] = []
    for idx, txt in enumerate(forbid_corpus):
        gs = {txt[i : i + 5] for i in range(max(1, len(txt) - 4))}
        corpus_grams.append(gs)
        for g in gs:
            gram_index.setdefault(g, []).append(idx)

    exact_hits = 0
    near_hits = 0
    for it in items:
        for fld in ("src", "target"):
            val = re.sub(r"\s+", " ", str(it.get(fld) or "").strip().lower())
            if not val:
                continue
            if val in forbid_exact:
                exact_hits += 1
                raise RuntimeError(f"Exact leakage detected on {it.get('id')}:{fld} -> {val[:80]!r}")
            vg = {val[i : i + 5] for i in range(max(1, len(val) - 4))}
            cand_indices: Set[int] = set()
            for g in vg:
                cand_indices.update(gram_index.get(g, ()))
            for ci in cand_indices:
                cg = corpus_grams[ci]
                jacc = len(vg & cg) / float(max(1, len(vg | cg)))
                if jacc > jaccard_max:
                    near_hits += 1
                    raise RuntimeError(
                        f"Near-duplicate leakage ({jacc:.3f} > {jaccard_max}) on {it.get('id')}:{fld} "
                        f"vs corpus[{ci}]={forbid_corpus[ci][:80]!r}"
                    )
    return {"checked_items": len(items), "forbid_corpus_size": len(forbid_corpus), "exact_hits": exact_hits, "near_hits": near_hits}


def build_eval_sets(
    *,
    out_dir: Path,
    snapshot_dir: Path,
    repo_root: Path,
    lexicon_db: Optional[Path] = None,
    core_db: Optional[Path] = None,
) -> Dict[str, Any]:
    created_at = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    lex_path = lexicon_db or (repo_root / "dkapp_p6_lexicon" / "dk_lexicon_full_p14.db")
    core_path = core_db or (repo_root / "dkapp_p6_lexicon" / "dk_proper_nouns_core.db")
    if not lex_path.is_file():
        raise FileNotFoundError(f"Missing lexicon DB: {lex_path}")
    if not core_path.is_file():
        raise FileNotFoundError(f"Missing proper nouns core DB: {core_path}")

    gl_items: List[Dict[str, Any]] = []
    floor_items: List[Dict[str, Any]] = []

    lex_conn = sqlite3.connect(f"file:{lex_path.resolve()}?mode=ro", uri=True)
    try:
        with p19c.open_sqlite_exonym_lookup(core_path) as exo_lookup:
            for gid, bucket, src, gl_pairs, tgt in _GLOSSARY_RAW_ITEMS:
                gl_list = [[d, z] for d, z in gl_pairs]
                if bucket == "multi_term":
                    _assert_multi_term_non_overlapping(gid, src, gl_list)
                lemma_map = p19c.load_sqlite_lemma_map(lex_conn, p19c.tokenize_lower(src))
                effective = p19c.select_glossary_and_exonyms(
                    src,
                    gl_pairs,
                    "中文",
                    lemma_map=lemma_map,
                    exonym_lookup_fn=exo_lookup,
                )
                eff_list = [list(x) for x in effective]
                if eff_list != gl_list:
                    raise AssertionError(
                        f"{gid}: runtime GlossaryHitFilter mismatch! expected={gl_list!r}, actual={eff_list!r}"
                    )
                must_contain = [z for _, z in gl_pairs]
                prompt = mtf.build_hymt3_prompt(src, "中文", eff_list)
                gl_items.append(
                    {
                        "id": gid,
                        "track": "glossary",
                        "bucket": bucket,
                        "target_lang": "中文",
                        "src": src,
                        "glossary": gl_list,
                        "must_contain": must_contain,
                        "prompt": prompt,
                        "target": tgt,
                        "source": "p19_curated_offline",
                        "generator_model": "p19_offline_curated_v1",
                        "created_at": created_at,
                    }
                )

            assert len(gl_items) == 100

            for fid, src, tgt, exp_re, forb_re in _FLOOR_PROBE_RAW:
                eff_floor = p19c.select_glossary_and_exonyms(
                    src,
                    [],
                    "中文",
                    exonym_lookup_fn=exo_lookup,
                )
                if eff_floor:
                    raise AssertionError(f"{fid}: unexpected runtime exonym injection on floor probe: {eff_floor!r}")
                floor_items.append(
                    {
                        "id": fid,
                        "track": "floor_probe",
                        "target_lang": "中文",
                        "src": src,
                        "glossary": [],
                        "prompt": mtf.build_hymt3_prompt(src, "中文", []),
                        "target": tgt,
                        "expected_floor_regex": exp_re,
                        "forbidden_floor_regex": forb_re,
                        "source": "p19_curated_offline",
                        "generator_model": "p19_offline_curated_v1",
                        "created_at": created_at,
                    }
                )

            assert len(floor_items) == 20
    finally:
        lex_conn.close()

    # Self-checks
    def _basic_val(s: str, h: str, tl: str) -> bool:
        return bool(str(h or "").strip())

    targets_gl = [it["target"] for it in gl_items]
    gl_gold_res = mtf.score_glossary_track(gl_items, targets_gl, gate_threshold=0.95)
    assert gl_gold_res["strict_hits"] == 100 and gl_gold_res["lenient_hits"] == 100

    stripped_gl = []
    for it in gl_items:
        t = it["target"]
        for mc in it["must_contain"]:
            t = t.replace(mc, "")
        stripped_gl.append(t)
    gl_neg_res = mtf.score_glossary_track(gl_items, stripped_gl, gate_threshold=0.95)
    assert gl_neg_res["strict_hits"] == 0 and gl_neg_res["lenient_hits"] == 0

    for it in gl_items + floor_items:
        assert p18c.p19_rule_pass(_basic_val, it["src"], it["target"], "中文"), f"p19_rule_pass failed on {it['id']}"

    floor_gold = p19c.score_floor_probe(floor_items, [it["target"] for it in floor_items])
    assert floor_gold["hits"] == 20

    # Zero-leakage check
    forbid_exact, forbid_corpus = collect_forbid_texts(snapshot_dir, repo_root)
    leak_res = assert_zero_leakage(gl_items + floor_items, forbid_exact, forbid_corpus)

    gl_out = out_dir / "p19_glossary_eval_100.json"
    gl_sha = _write_with_sha256(gl_out, (json.dumps(gl_items, ensure_ascii=False, indent=2) + "\n").encode("utf-8"))

    fl_out = out_dir / "p19_floor_probe.jsonl"
    fl_bytes = ("\n".join(json.dumps(r, ensure_ascii=False) for r in floor_items) + "\n").encode("utf-8")
    fl_sha = _write_with_sha256(fl_out, fl_bytes)

    return {
        "glossary_eval_path": str(gl_out),
        "glossary_eval_sha256": gl_sha,
        "glossary_count": len(gl_items),
        "glossary_gold_strict": gl_gold_res["strict_hits"],
        "glossary_neg_strict": gl_neg_res["strict_hits"],
        "floor_probe_path": str(fl_out),
        "floor_probe_sha256": fl_sha,
        "floor_count": len(floor_items),
        "floor_gold_hits": floor_gold["hits"],
        "leakage_scan": leak_res,
    }


def main() -> int:
    res = build_eval_sets(
        out_dir=REPO_ROOT / "p19_eval_sets",
        snapshot_dir=REPO_ROOT / "local_readonly_cache" / "p18_p8_snapshot",
        repo_root=REPO_ROOT,
    )
    print(json.dumps(res, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
