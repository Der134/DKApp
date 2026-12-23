"""Conservative Danish-to-ZH/EN semantic role conflict and entity-swap review checks."""
from __future__ import annotations

import re

__all__ = ["check_roles"]
_NEG_DA = re.compile(r"\b(?:ikke|ingen|intet|uden|aldrig|ej|undtagen|snarere|i\s+stedet\s+for|fri\s+for)\b", re.I)
_NEG_ZH = re.compile(r"而不是|并非|不是|而非|没有|没|不含|不包括|不提供|不限|不|无(?!线|障碍|需|论)|非(?!常)|未|除了")
_NEG_EN = re.compile(r"\b(?:not|no(?!\.)|never|without|except|instead\s+of|rather\s+than)\b|n't\b|\bnon-", re.I)
_CLAUSE_RE = re.compile(r"(?<!\d),|,(?!\d)|[，;；!！?？。、]|\b(?:mens|whereas|while)\b|[而但]|(?<!\bst)(?<!\bpr)(?<!\bkl)(?<!\bca)(?<!\bkr)\.(?!\d)(?!\s*(?:sal|t[hv])\b)(?=\s|$)|(?<=\bkr)\.(?=\s+(?-i:[A-ZÆØÅ]))", re.I)
_COLON_RE = re.compile(r"(?<!\d):(?!\d)|：")
_SUBSPLIT_RE = re.compile(r"\s+(?:og|and)\s+|以及|及|和|与", re.I)
_LANDMARK_RE = re.compile(r"\b(?:over\s+for|ved\s+siden\s+af|modsat|tæt\s+på|opposite|across\s+from|next\s+to|near)\b|对面|旁边|附近", re.I)
_TOTAL_RE = re.compile(r"\b(?:tilsammen|i\s+alt|samlet|altogether|combined|in\s+total)\b|总共|合计|总计|一共", re.I)
_RANGE_RE = re.compile(r"\d\s*[-–—~到至]\s*$")
_ZH_DIG = {"一": 1, "二": 2, "三": 3, "四": 4, "五": 5, "六": 6, "七": 7, "八": 8, "九": 9}
_ORD_DA, _ORD_EN = {"første": 1, "anden": 2, "tredje": 3, "fjerde": 4, "femte": 5}, {"first": 1, "second": 2, "third": 3, "fourth": 4, "fifth": 5, "sixth": 6, "seventh": 7, "eighth": 8, "ninth": 9, "tenth": 10}
_FLOOR_DA_RE = re.compile(r"(?P<b_da>\bkælder(?:en|e)?\b)|(?P<g_da>\b(?:i\s+)?stuen\b|\bstueetage(?:n)?\b|\bi\s+st\.?(?=$|[\s,;:!?)]|t[hv]\b)|^\s*st\.?\s*$)|\b(?P<n_da>\d+)\.\s*sal\b|\b(?P<o_da>første|anden|tredje|fjerde|femte)\s+sal\b", re.I)
_FLOOR_HYP_RE = re.compile(r"(?P<b_zh>地下(?:室|层(?![高数]))|负\s*(?:[一二三四五]|[1-9])\s*[楼层]|地下\s*(?:[一二三四五]|[1-9])\s*层)|(?P<b_en>(?<![a-z])(?:basement|b[1-9])(?![a-z\d]))|(?P<g_h>(?:地面|首)层|(?<![a-z])ground\s+floor(?![a-z]))|(?<![下负\d])(?P<znum>[1-9]\d?|[一二三四五六七八九十]+)\s*(?:楼|层(?!楼))|(?<![a-z\d])(?P<enum>\d+)(?:st|nd|rd|th)\s+floor(?![a-z])|(?<![a-z])(?P<eword>first|second|third|fourth|fifth|sixth|seventh|eighth|ninth|tenth)\s+floor(?![a-z])", re.I)
_CUR_PRE, _NUM = r"(?:kr\.?|dkk|eur|€|usd|\$|gbp|£|cny|rmb|¥|￥|人民币)", r"(?:\d{1,3}(?:[., \u00a0]\d{3})+(?:[.,]\d{1,2})?|\d+(?:[.,]\d{1,2})?)"
_CUR_SUF = r"(?:kr\.?|kroner?|dkk|丹麦克朗|克朗|eur|euros?|€|欧元|usd|dollars?|\$|美元|美金|gbp|pounds?|£|英镑|cny|rmb|yuan|人民币|(?<![单公多欧美元日韩港加澳])元(?![旦素气件宵老]))"
_PRICE_RE = re.compile(rf"(?:(?<![a-z]){_CUR_PRE}\s*(?P<p1>{_NUM})(?!\d|[.,]\d)|(?<![\d.,])(?P<p2>{_NUM})\s*{_CUR_SUF}(?![a-z]))", re.I)
_TABLE = (
    ("commercial_terms", (
        ("availability", r"ledig(?:t|e)?|til rådighed|tilgængelig\w*|på lager|til leje", r"空置|空闲|有空房|可供|有货|\b(?:vacant|available|in stock)\b"),
        ("no_charge", r"gratis|uden beregning|omkostningsfri\w*|vederlagsfri\w*|gebyrfri\w*", r"免费|免租|不收费|零费用|\b(?:free of charge|for free|at no cost|rent[- ]free|complimentary)\b"),
    )),
    ("transaction_basis", (
        ("asking_price", r"koster|salgspris\w*|udsalgspris\w*|til salg|sælges", r"售价|零售价|标价|出售|\b(?:costs?|selling price|retail price|for sale)\b"),
        ("buyback", r"opkøb\w*|tilbagekøb\w*|indkøbspris\w*|købes tilbage", r"收购|回购|收购价|进货价|\b(?:buyback|buys? back|procurement price|repurchase)\b"),
    )),
    ("activity_state", (
        ("active", r"serveres|ringer|kører|fungerer|har pause|holder pause|er i gang", r"(?<!停止)供应|正在运行|响铃|\b(?:rings?|goes off|takes? a break|has a break|in progress)\b"),
        ("inactive", r"slukket|standset|ophørt|afsluttet|stoppet", r"停止|中止|终止|结束|\b(?:ends?|stops?|shut down|switched off|turned off)\b"),
    )),
    ("service", (
        ("appointment", r"(?:\w*læge|konsultations)tid(?:en|er)?|tidsbestilling\w*|aftalt tid|reservation\w*", r"预约|预订|\b(?:appointment|reservation)s?\b"),
        ("business_hours", r"åbningstid\w*|åbner", r"营业|开诊|\b(?:opening|business|operating) hours\b"),
    )),
    ("readiness", (
        ("preparing", r"forberede[rs]?|klargør\w*|under forberedelse", r"正在准备|开始准备|筹备中|\b(?:preparing|in preparation)\b"),
        ("ready", r"parat|færdig\w*|klar(?! over)", r"就绪|已备好|准备好|\bready\b"),
    )),
    ("journey", (
        ("arrive", r"ankom(?:st|mer|me|met)|kommer hjem|indtjekning", r"到达|抵达|到站|入境|入住|\b(?:arriv(?:al|es?|ed)|get home|check in)\b"),
        ("depart", r"afgang\w*|afgå(?:r|et)|afrejse\w*|hjemmefra|udtjekning", r"出发|离开|离境|退房|\b(?:departure|leav(?:es?|ing)|check out)\b"),
    )),
    ("meal", (
        ("breakfast", r"morgenmad\w*", r"早餐|早饭|\bbreakfast\b"),
        ("lunch", r"frokost\w*", r"午餐|午饭|\blunch\b"),
        ("dinner", r"aftensmad\w*|aftensmåltid\w*", r"晚餐|晚饭|\bdinner\b"),
    )),
    ("terminal", (
        ("station", r"(?:tog|bus|metro)?station(?:en|er)?|banegård\w*", r"车站|火车站|地铁站|\b(?:station|bus stop)\b"),
        ("airport", r"lufthavn\w*|flyveplads\w*", r"机场|航站楼|\bairport\b"),
        ("port", r"(?:færge)?havn(?:en|e|ene)?", r"港口|码头|\b(?:port|harbou?r)\b"),
    )),
    ("price_direction", (
        ("lower", r"rabat\w*|prisfald\w*|nedsat", r"折扣|降价|优惠|\b(?:discount|price cut)\b"),
        ("higher", r"prisstigning\w*|forhøjet|gebyrforhøjelse", r"涨价|加价|提价|\bprice (?:increase|hike)\b"),
    )),
    ("rate_basis", (
        ("volume", r"(?:pr\.?|per) liter", r"每升|按升|\bper lit(?:er|re)\b"),
        ("container", r"(?:pr\.?|per) flaske", r"每瓶|按瓶|\bper bottle\b"),
        ("weight", r"(?:pr\.?|per) (?:kg|kilo)", r"每公斤|每千克|\bper (?:kilo|kg)\b"),
        ("piece", r"(?:pr\.?|per) (?:stk|styk)", r"每件|按件|\bper (?:piece|item)\b"),
    )),
    ("version", (
        ("new", r"ny(?:t|e)?|seneste", r"新(?:的|版|款)|最新|\b(?:new|latest)\b"),
        ("old", r"gammel(?:t)?|gamle|forældet", r"旧(?:的|版|款)|过时|\b(?:old|outdated)\b"),
    )),
    ("decision", (
        ("accepted", r"modtaget|accepteret|godkendt|bevilget", r"接收|收到|接受|批准|\b(?:received|approved|accepted)\b"),
        ("rejected", r"afvist|afslået|nægtet|forkastet", r"拒绝|驳回|否决|\b(?:rejected|denied|refused)\b"),
    )),
    ("occupational_role", (
        ("midwife", r"jordem(?:oder|ødre)\w*", r"助产(?:士|师)|接生员|\bmidwi(?:fe|ves)\b"),
        ("therapist", r"(?:fod|fysio|ergo)terapeut\w*", r"治疗师|理疗师|足疗师|\b(?:therapist|podiatrist)s?\b"),
        ("dentist", r"tandlæge(?:n|r|rne)?", r"牙医|牙科医生|\bdentists?\b"),
    )),
    ("service_counter", (
        ("reception", r"reception(?:en)?|skranke(?:n)?", r"接待处|前台|\breception\b"),
        ("pharmacy", r"apotek(?:et|er)?", r"药房|药店|\bpharmacy\b"),
        ("reading", r"læsesal(?:en)?", r"阅览室|阅读室|\breading room\b"),
        ("cafe", r"caf[ée](?:en)?|kaffebar\w*", r"咖啡厅|咖啡馆|\bcaf[ée]\b"),
    )),
    ("location_venue", (("bakery", r"bageri(?:et|er)?s?", r"面包店|烘焙店|糕点店|\bbaker(?:y|ies)\b"), ("pharmacy", r"apotek(?:et|er)?s?", r"药房|药店|\bpharmac(?:y|ies)\b|\bchemist(?:'s)?\b"))),
    ("location_venue", (("bookstore", r"boghand(?:el|len|ler|lerne)", r"书店|\bbook(?:shop|store)s?\b"), ("library", r"bibliotek(?:et|er)?s?", r"图书馆|\blibrar(?:y|ies)\b"))),
    ("location_venue", (("hospital", r"hospital(?:et|er)?s?|sygehus(?:et|e)?s?", r"医院|\bhospitals?\b"), ("school", r"skole(?:n|r|rne)?s?", r"学校|\bschools?\b"))),
    ("location_venue", (("canteen", r"kantine(?:n|r)?s?", r"食堂|\bcanteens?\b|\bcafeterias?\b"), ("office", r"kontor(?:et|er)?s?", r"办公室|(?<!post\s)(?<!ticket\s)(?<!box\s)\boffices?\b"))),
    ("location_room", (("kitchen", r"køkken(?:et|er)?s?", r"厨房|\bkitchens?\b"), ("bedroom", r"soveværelse(?:t|r)?", r"卧室|睡房|\bbedrooms?\b"))),
    ("location_room", (("living_room", r"dagligstue(?:n|r)?", r"客厅|起居室|\bliving\s+rooms?\b"), ("bathroom", r"badeværelse(?:t|r)?|toilet(?:tet|ter)?", r"浴室|卫生间|洗手间|厕所|\b(?:bath|rest)rooms?\b|\btoilets?\b"))),
    ("location_room", (("laundry", r"vaskeri(?:et|er)?", r"洗衣房|\blaundry(?:\s+rooms?)?\b"), ("bike_cellar", r"cykelkælder(?:en|e)?", r"(?:自行车|单车)(?:库|棚|室|地下室)|\b(?:bi)?cycle\s+(?:cellar|room|storage|parking)\b"))),
    ("location_room", (("meeting_room", r"mødelokale(?:t|r)?", r"会议室|\b(?:meeting|conference)\s+rooms?\b"), ("storage", r"opbevaring(?:en)?|depot(?:et)?", r"储物(?:间|室)?|储藏室|仓库|贮藏室|\bstorage(?:\s+rooms?)?\b|\bstorerooms?\b"))),
    ("transport_mode", (("train", r"tog(?:et|ene)|(?:med|et|fra) tog|tog(?=\s+\d)", r"(?:火车|列车)(?!站)|高铁|\btrains?\b(?!\s+station)"), ("bus", r"bus(?:sen|ser|serne)?", r"(?:公交车?|巴士|大巴)(?!站)|\bbus(?:es)?\b(?!\s+(?:stop|station))"))),
    ("transport_mode", (("bike", r"cyk(?:el|len|ler|lerne)", r"(?:自行车|单车)(?![库棚室])|骑行|\b(?:bi)?cycles?\b(?!\s+(?:cellar|room|storage|parking))|\bbikes?\b"), ("car", r"bil(?:en|er|erne)?", r"(?<!公共)(?<!出租)(?<!公交)汽车(?!站)|轿车|驾驶汽车|\bcars?\b"))),
    ("transport_mode", (("ferry", r"færge(?:n|r|rne)?", r"轮渡|渡轮|渡船|\bferr(?:y|ies)\b"), ("plane", r"fly(?:et|ene)?", r"飞机(?!场)|航班|\b(?:air)?planes?\b|\bflights?\b"))),
    ("ticket_period", (("single", r"enkelt(?:billet|tur)(?:ten|ter|terne)?", r"单程(?:票)?|单次票|\bsingle\s+(?:ticket|trip|ride|fare)\b|\bone-?way\b"), ("return", r"retur(?:billet|tur)(?:ten|ter|terne)?|tur-?retur", r"往返(?:票)?|来回(?:票)?|\breturn\s+(?:ticket|trip|journey|fare)\b|\bround-?trip\b"))),
    ("ticket_period", (("day_pass", r"(?:dags|døgn)(?:kort|billet)(?:et|ten)?", r"日票|一日票|单日票|全天票|\bday\s+(?:pass|ticket)\b"), ("week_pass", r"uge(?:kort|billet)(?:et|ten)?", r"周票|七日票|一周票|\bweek(?:ly)?\s+(?:pass|ticket)\b"))),
    ("ticket_period", (("month_pass", r"måneds(?:kort|billet)(?:et|ten)?", r"月票|月卡|\bmonth(?:ly)?\s+(?:pass|ticket)\b"), ("year_pass", r"års(?:kort|billet)(?:et|ten)?", r"年票|年卡|\b(?:annual|year(?:ly)?)\s+(?:pass|ticket)\b"))),
    ("person_age", (("adult", r"voksen\w*|voksne", r"成人|成年人?|\badults?\b"), ("child", r"barn(?:et|s)?|børn(?:ene|e\w*)?", r"儿童|小孩|少儿|孩子|\bchild(?:ren)?\b|\bkids?\b"), ("senior", r"pensionist\w*|senior\w*", r"老年(?:人|票|卡)?|长者|退休(?:人员)?|\b(?:seniors?|pensioners?|elderly)\b"))),
    ("family_role", (("grandmother", r"bedstemor|mormor|farmor", r"奶奶|外婆|祖母|外祖母|\bgrand(?:mother|ma)\b"), ("grandfather", r"bedstefar|morfar|farfar", r"爷爷|外公|祖父|外祖父|\bgrand(?:father|pa)\b"))),
    ("family_role", (("mother", r"mor|moder|mødre", r"妈妈|母亲|\b(?:mother|mom|mum)\b"), ("father", r"far|fader|fædre", r"爸爸|父亲|\b(?:father|dad)\b"))),
    ("medical_role", (("doctor", r"læge(?:n|r|rne)?s?", r"(?<![牙眼皮肤兽妇儿心骨外科内])医生|医师|(?<!eye\s)(?<!dental\s)(?<!animal\s)\bdoctors?\b|\bphysicians?\b"), ("nurse", r"sygeplejerske(?:n|r|rne)?", r"护士|\bnurses?\b"), ("patient", r"patient(?:en|er|erne)?", r"患者|病人|(?<!be\s)(?<!so\s)\bpatients?\b"))),
    ("medical_specialty", (("dentist", r"tandlæge\w*", r"牙医|牙科(?:医生|诊所)?|\bdentist(?:ry)?\b|\bdental(?:\s+clinic)?\b"), ("ophthalmologist", r"øjenlæge\w*", r"眼科(?:医生|诊所)?|\bophthalmologists?\b|\beye\s+doctors?\b"), ("dermatologist", r"hud(?:læge|klinik)\w*", r"皮肤科(?:医生|诊所)?|\bdermatologists?\b|\bdermatology(?:\s+clinic)?\b"))),
    ("guest_staff", (("guest", r"gæst(?:en|er|erne)?|kund(?:e|en|er|erne)", r"客人|顾客|访客|来宾|客户|\b(?:guests?|customers?|clients?)\b"), ("staff", r"medarbejder(?:e|en|ne)?|ansat(?:te)?|personale(?:t)?", r"员工|职员|工作人员|店员|\bstaff\b|\b(?:employees?|workers?)\b"))),
    ("academic_role", (("teacher", r"lærer(?:e|en|ne)|underviser(?:e|en|ne)", r"老师|教师|讲师|教员|\b(?:teachers?|instructors?)\b"), ("student", r"elev(?:en|er|erne)?|studerende", r"学生(?!宿舍|公寓|会|证|卡|票)|学员|\b(?:students?|pupils?)\b"))),
    ("transit_role", (("driver", r"chauffør(?:en|er)?|bilist(?:en|er)?", r"司机|驾驶员|\bdrivers?\b"), ("passenger", r"passager(?:en|er)?", r"乘客|旅客|\bpassengers?\b"))),
    ("lease_role", (("landlord", r"udlejer(?:en|e)?", r"房东|出租方|\blandlords?\b"), ("tenant", r"lejer(?:en|e)?", r"租客|房客|承租方|\btenants?\b"))),
    ("transit_board_alight", (("board", r"påstigning\w*|stiger\s+på|gå\s+ombord", r"上车|登机|登船|\bboard(?:ing|ed)\b|\bget(?:s|ting)?\s+on\b(?!\s+(?:with|well|along))"), ("alight", r"afstigning\w*|stiger\s+af|gå\s+i\s+land", r"下车|下机|下船|\b(?:alight(?:s|ed|ing)?|disembark(?:s|ed|ing)?)\b|\bget(?:s|ting)?\s+off\b(?!\s+(?:work|duty))"))),
    ("transit_bound", (("outbound", r"udgående|udrejs\w*", r"出城|出站|去程|\b(?:outbound|outward)\b"), ("inbound", r"indgående|hjemrejs\w*", r"进城|进站|返程|回程|\b(?:inbound|inward)\b"))),
    ("entry_exit", (("entrance", r"(?:hoved)?indgang(?:en|e)?", r"入口|正门|大门|进口|\b(?:entrances?|entryways?)\b"), ("exit", r"(?:nød)?udgang(?:en|e)?", r"出口|安全门|\bexits?\b"))),
    ("fee_kind", (("deposit", r"depositum(?:met)?", r"押金|保证金|\bdeposits?\b"), ("rent", r"(?:hus)?leje(?:n)?", r"租金|房租|\brent\b"), ("fine", r"bøde(?:n|r)?|kontrolafgift(?:en)?|straffegebyr", r"罚款|罚金|\b(?:pay|paid|paying)\s+(?:a|the)\s+fines?\b|\b(?:parking|traffic|late|speeding)\s+fines?\b|\bfine\s+(?:of|for)\b|\bfines\b|\bpenalt(?:y|ies)\b"))),
    ("fee_kind", (("refund", r"refusion(?:en)?|tilbagebetaling(?:en)?", r"退款|退费|\brefunds?\b"), ("discount", r"rabat(?:ten|ter)?", r"折扣|优惠|减免|\bdiscounts?\b"))),
    ("currency", (("dkk", r"(?<!svenske\s)(?<!norske\s)(?:kr\.?|krone(?:r)?|dkk)", r"(?<!瑞典)(?<!挪威)(?<!冰岛)(?:丹麦)?克朗|(?<!swedish\s)(?<!norwegian\s)(?<![a-z])(?:dkk|kroner?|kr\.?)(?![a-z])"), ("eur", r"euro(?:s)?|eur", r"欧元|€|(?<![a-z])(?:euros?|eur)(?![a-z])"))),
    ("currency", (("usd", r"dollars?|usd", r"美元|美金|\$|(?<![a-z])(?:dollars?|usd)(?![a-z])"), ("cny", r"yuan|cny|rmb", r"人民币|(?<![单公多欧美元日韩港加澳])元(?![旦素气件宵老])|(?<![a-z])(?:yuan|cny|rmb)(?![a-z])"))),
    ("season", (("spring", r"forår(?:et|s\w*)?", r"春[季天假]|\bspringtime\b|(?<!hot\s)(?<!bed\s)\bspring\b(?!\s+(?:water|up|back|out|from|into|mattress))"), ("summer", r"sommer(?:en|e|ferie\w*|tid\w*|halvår\w*|sæson\w*)?", r"夏[季天假令日]|暑假|\bsummer(?:time)?\b"))),
    ("season", (("autumn", r"efterår(?:et|s\w*)?", r"秋[季天假令日]|\bautumn\b|\bfall\s+(?:break|holiday|vacation|semester|term|season)\b|\b(?:in|during|this|next|last|every)\s+(?:the\s+)?fall\b"), ("winter", r"vinter(?:en|e|ferie\w*|tid\w*|halvår\w*|sæson\w*)?", r"冬[季天假令日]|寒假|\bwinter(?:time)?\b"))),
    ("compass_ns", (("north", r"nord(?:(?:øst|vest)(?:vendt\w*|lig\w*)?|vendt\w*|lig\w*|siden?|re)?", r"(?:朝|向|往|偏)北|北(?:侧|边|面|端|口|门|翼|楼|向|部|方|风|墙|窗|阳台|方向|站台|入口|出口|角|行|驶|转|拐)|(?:东|西)北|\bnorth(?:east|west|ern|ward|bound|[\s-]?facing)?\b"), ("south", r"syd(?:(?:øst|vest)(?:vendt\w*|lig\w*)?|vendt\w*|lig\w*|siden?)?|søndre", r"(?:朝|向|往|偏)南|南(?:侧|边|面|端|口|门|翼|楼|向|部|方|风|墙|窗|阳台|方向|站台|入口|出口|角|行|驶|转|拐)|(?:东|西)南|\bsouth(?:east|west|ern|ward|bound|[\s-]?facing)?\b"))),
    ("compass_ew", (("east", r"(?:syd|nord)?øst(?:vendt\w*|lig\w*|siden?|re)?", r"(?:朝|向|往|偏)东|东(?:侧|边|面|端|口|门|翼|楼|向|部|方|风|墙|窗|阳台|方向|站台|入口|出口|角|行|驶|转|拐)|东(?:南|北)|\b(?:north|south)?east(?:ern|ward|bound|[\s-]?facing)?\b"), ("west", r"(?:syd|nord)?vest(?:vendt\w*|lig\w*|siden?|re)?", r"(?:朝|向|往|偏)西|西(?:侧|边|面|端|口|门|翼|楼|向|部|方|风|墙|窗|阳台|方向|站台|入口|出口|角|行|驶|转|拐)|西(?:南|北)|\b(?:north|south)?west(?:ern|ward|bound|[\s-]?facing)?\b"))),
    ("front_back", (("front", r"hoved(?:indgang|dør)(?:en)?|foran|forside(?:n)?|forrest(?:e)?", r"正门|大门|主入口|前面|前方|前侧|前边|前门|前排|正面|\bin\s+front(?:\s+of)?\b|\bfront\s+(?:side|door|entrance|row)\b"), ("back", r"bagved|bagside(?:n)?|bagerst(?:e)?|bag(?:indgang|dør)(?:en)?", r"后面|后方|后侧|后边|后门|后排|背面|\bbehind\b|\bback\s+(?:side|door|entrance|row)\b|\brear\b"))),
    ("inside_outside", (("inside", r"indendørs|indenfor|indvendig\w*", r"室内|内部|里面|屋内|\b(?:indoors?|inside|interior)\b"), ("outside", r"udendørs|udenfor|udvendig\w*", r"室外|户外|外部|外面|屋外|\b(?:outdoors?|outside|exterior)\b"))),
    ("facility", (("elevator", r"elevator(?:en|er)?|lift(?:en)?", r"电梯|升降梯|\b(?:elevators?|lifts?)\b"), ("stairs", r"trappe(?:n|r|opgang\w*)?", r"楼梯|台阶|\b(?:stairs|staircase|stairwell|stairway)\b"), ("balcony", r"altan(?:en|er)?|balkon(?:en|er)?", r"阳台|露台|\bbalcon(?:y|ies)\b"))),
    ("facility", (("parking", r"parkering(?:en)?|p(?:arkerings)?-?plads(?:en|er)?", r"(?<!自行车)(?<!单车)(?<![行单])(?:停车场|停车位|车位)|\bparking(?:\s+(?:lot|space|spot|garage))?\b"), ("wifi", r"wi-?fi|trådløst\s+internet", r"无线网络?|\bwi-?fi\b|\bwireless\s+internet\b"))),
)


def _comp(d: str, h: str):
    return (re.compile(rf"(?<![a-zæøåé])(?:{d})(?![a-zæøåé])", re.I), re.compile(h, re.I))
_GROUPS: dict[str, list[tuple[str, re.Pattern[str], re.Pattern[str]]]] = {}
for _g, _items in _TABLE:
    _GROUPS.setdefault(_g, []).extend((t, *_comp(d, h)) for t, d, h in _items)
_EXTRA_F = [(t, *_comp(d, h)) for t, d, h in (("reception", r"reception(?:en)?", r"前台|接待处|\breception\b"), ("info", r"information(?:en)?", r"咨询台|问讯处|服务台|\binformation(?:\s+desk)?\b"))]
_EXTRA_P = [(t, *_comp(d, h)) for t, d, h in (("coffee", r"kaffe(?:n)?", r"咖啡(?![馆店厅])|\bcoffee\b(?!\s+shop)"), ("bun", r"bolle(?:n|r)?", r"面包|圆面包|\bbuns?\b|\brolls?\b"), ("book", r"bog(?:en|s)?|bøger(?:ne)?", r"(?<![图秘证明])书(?![店馆房包架桌])|\bbooks?\b"), ("ticket", r"billet(?:ten|ter|terne)?", r"(?<![单往来回日周月季年次学生儿成老])票|\btickets?\b"))]
_FLOOR_ENTS = [e for g in ("location_venue", "location_room", "medical_specialty") for e in _GROUPS[g]] + _EXTRA_F
_PRICE_ENTS = [e for g in ("ticket_period", "person_age", "fee_kind", "transport_mode") for e in _GROUPS[g]] + _EXTRA_P


def _is_negated(text: str, pos: int) -> bool:
    start = max(0, pos - 24)
    cut = start
    for m in _CLAUSE_RE.finditer(text, start):
        if m.end() > pos:
            break
        cut = m.end()
    win = text[cut:pos]
    return bool(_NEG_DA.search(win) or _NEG_ZH.search(win) or _NEG_EN.search(win))


def _zh_int(s: str) -> int | None:
    if s.isdigit():
        return int(s)
    if s == "十":
        return 10
    if "十" in s:
        a, b = s.split("十", 1)
        va, vb = (_ZH_DIG.get(a) if a else 1), (_ZH_DIG.get(b) if b else 0)
        return va * 10 + vb if va is not None and vb is not None else None
    return _ZH_DIG.get(s)


def _parse_floor_da(m: re.Match[str], _s: str) -> tuple[int, bool]:
    if m.group("b_da") or m.group("g_da"):
        return (-1 if m.group("b_da") else 0, False)
    return (int(m.group("n_da")) if m.group("n_da") else _ORD_DA[m.group("o_da").lower()], False)


def _parse_floor_hyp(m: re.Match[str], _s: str) -> tuple[int, bool] | None:
    if (b := m.group("b_zh")):
        d = re.search(r"[一二三四五1-9]", b)
        return (-(_zh_int(d.group(0)) or 1) if d else -1, False)
    if b := m.group("b_en"):
        return (-1 if b.lower() == "basement" else -int(b[1:]), False)
    if m.group("g_h"):
        return (0, False)
    if z := m.group("znum"):
        n = _zh_int(z)
        return (n - 1, False) if n else None
    return (int(m.group("enum")) if m.group("enum") else _ORD_EN[m.group("eword").lower()], True)


def _parse_price(m: re.Match[str], s: str) -> int | None:
    if _RANGE_RE.search(s[:m.start()]):
        return None
    raw = (m.group("p1") or m.group("p2")).replace(" ", "").replace("\u00a0", "")
    if "." in raw and "," in raw:
        dec = "." if raw.rfind(".") > raw.rfind(",") else ","
        raw = raw.replace("," if dec == "." else ".", "").replace(dec, ".")
    elif "." in raw or "," in raw:
        sep = "." if "." in raw else ","
        raw = raw.replace(sep, "") if raw.count(sep) > 1 or len(raw.rsplit(sep, 1)[1]) == 3 else raw.replace(sep, ".")
    w, f = raw.split(".", 1) if "." in raw else (raw, "")
    return int(w) * 100 + int((f + "00")[:2])


def _record(out: dict[str, object], ents: list[tuple[str, int]], val: tuple[object, int], vt: str, et: str) -> None:
    if _is_negated(vt, val[1]) or any(_is_negated(et, p) for _, p in ents):
        return
    for tag, _ in ents:
        out[tag] = val[0] if tag not in out or out[tag] == val[0] else None


def _extract_bindings(text: str, val_re: re.Pattern[str], val_fn, ents, is_src: bool, skip_re: re.Pattern[str] | None) -> dict[str, object]:
    out: dict[str, object] = {}

    def fv(s: str) -> list[tuple[object, int]]:
        ms = list(val_re.finditer(s))
        vals = [(v, m.start()) for m in ms if (v := val_fn(m, s)) is not None]
        return vals if len(vals) == len(ms) else []

    def fe(s: str) -> list[tuple[str, int]]:
        return [(t, m.start()) for t, dp, hp in ents if (m := (dp if is_src else hp).search(s))]

    def bind(seg: str) -> None:
        if _LANDMARK_RE.search(seg) or (skip_re and skip_re.search(seg)): return
        if len(vs := fv(seg)) == 1 and (es := fe(seg)):
            _record(out, es, vs[0], seg, seg)

    for line in text.splitlines():
        if not (line := line.strip()):
            continue
        cols = _COLON_RE.split(line)
        if len(cols) == 2 and not _LANDMARK_RE.search(line) and not (skip_re and skip_re.search(line)):
            lv, rv, le, re_ = fv(cols[0]), fv(cols[1]), fe(cols[0]), fe(cols[1])
            if len(lv) == 1 and not le and not rv and re_:
                _record(out, re_, lv[0], cols[0], cols[1])
                continue
            if len(rv) == 1 and not re_ and not lv and le:
                _record(out, le, rv[0], cols[1], cols[0])
                continue
        for seg in _CLAUSE_RE.split(line):
            if not (seg := seg.strip()):
                continue
            parts = _SUBSPLIT_RE.split(seg)
            for p in (parts if len(parts) > 1 and all(fv(p) for p in parts) else (seg,)):
                bind(p)
    return out


def _check_swaps(src: str, hyp: str, floor_mode: bool) -> bool:
    ents, skip = (_FLOOR_ENTS, None) if floor_mode else (_PRICE_ENTS, _TOTAL_RE)
    sm = _extract_bindings(src, _FLOOR_DA_RE if floor_mode else _PRICE_RE, _parse_floor_da if floor_mode else _parse_price, ents, True, skip)
    hm = _extract_bindings(hyp, _FLOOR_HYP_RE if floor_mode else _PRICE_RE, _parse_floor_hyp if floor_mode else _parse_price, ents, False, skip)
    shared = sorted(k for k in sm if k in hm and sm[k] is not None and hm[k] is not None)
    for i, e1 in enumerate(shared):
        for e2 in shared[i + 1:]:
            if not floor_mode:
                if sm[e1] != sm[e2] and sm[e1] == hm[e2] and sm[e2] == hm[e1]:
                    return True
                continue
            (sv1, _), (sv2, _), (hv1, hf1), (hv2, hf2) = sm[e1], sm[e2], hm[e1], hm[e2]
            offsets = (0, 1) if hf1 or hf2 else (0,)
            for k in offsets:
                reverse = (sv2 + k if sv2 >= 0 else sv2, sv1 + k if sv1 >= 0 else sv1)
                if sv1 != sv2 and hv1 != hv2 and (hv1, hv2) == reverse:
                    return True
    return False


def check_roles(src: str, hyp: str) -> list[str]:
    """Only a paired change within a role family merits review."""
    codes = []
    for name, items in _GROUPS.items():
        source = {t for t, dp, _ in items if dp.search(src)}
        if not source:
            continue
        target = {t for t, _, hp in items if hp.search(hyp)}
        missing, added = source - target, target - source
        if len(missing) != 1 or len(added) != 1:
            continue
        if any(_is_negated(src, m.start()) for _, dp, _ in items for m in dp.finditer(src)):
            continue
        if any(_is_negated(hyp, m.start()) for _, _, hp in items for m in hp.finditer(hyp)):
            continue
        codes.append(f"role_conflict:{name}:{missing.pop()}_vs_{added.pop()}")
    if _check_swaps(src, hyp, True):
        codes.append("role_swap:floor_entity")
    if _check_swaps(src, hyp, False):
        codes.append("role_swap:price_entity")
    return codes
