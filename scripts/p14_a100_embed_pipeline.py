#!/usr/bin/env python3
"""
DKApp P14 (Track B) - Colab A100 80GB EmbeddingGemma 2 Concept & Survival Lexicon Pipeline.

Stages (with single-writer Drive isolation & preemption resilience):
  1. --stage patch_cultural_db  : Losslessly copy active FTS4 `dk_lexicon_full.db` (or auto-upgrade
                                  legacy FTS5 to Android `USING fts4(..., tokenize=unicode61)`),
                                  upsert 28 curated modern Danish survival terms across `entries`,
                                  `inflections` (PK `(form_lower, lang, entry_id)`), and `entries_fts`
                                  (`docid = entries.id`), run `VACUUM` + `PRAGMA quick_check`, and
                                  write atomic `.db`, `.db.gz`, and `.sha256`.
  2. --stage gemma4_concepts    : Run `google/gemma-4-26B-A4B-it` (A100 BF16) or `google/gemma-4-31B-it`
                                  (G4 BF16) via concurrent vLLM API (or batched HF fallback), stripping
                                  `<|channel>thought...<channel|>` -> resumable `a100_p14_da_en_concepts.jsonl`.
  3. --stage build_pairs_and_blind : Construct zero-leak `p14_blind_100.jsonl` (cultural survival +
                                  trilingual replay bound to real DB `entry_id`s), encode full Danish
                                  lexicon with `microsoft/harrier-oss-v1-27b` (MIT, BF16) into 2,000-row
                                  atomic `.npz` shards, mine hard negatives (`spare`, `gusten`, etc.),
                                  attach `Qwen/Qwen3-Reranker-8B` (Apache 2.0) soft labels, and mix with
                                  >= 40% trilingual replay -> `a100_p14_train_pairs.jsonl`.
  4. --stage build_baseline_b1  : Encode expanded Danish documents in `bfloat16`/`float32` (never
                                  `float16`) via native `llama.cpp` GGUF (`embeddinggemma-2-Q8_0.gguf`)
                                  and SentenceTransformer/HF `google/embeddinggemma-2` (strictly invoking
                                  the 512->768 `embedding_projection` Dense head before `[:256]`), assert
                                  sampled cosine >= 0.999 parity, and pack atomic `DKEM` v1 + CRC32.
  5. --stage train_lora_b2      : 256d MRL InfoNCE + MarginMSE LoRA on `google/embeddinggemma-2` text
                                  backbone ONLY (**strictly freezing `embedding_projection`**), saving
                                  100-step Drive checkpoints (`save_total_limit=2`) with auto-resume,
                                  converting merged weights -> new `Q8_0` GGUF, verifying >= 0.999 HF/GGUF
                                  parity, and re-encoding `dk_lexicon_da_256d_v2_b2.emb`.
  6. --stage eval_ab            : Native GGUF blind 100-query A/B evaluation comparing B1 vs B2 across
                                  cultural & trilingual anti-regression slices -> `PROMOTE_B2`.
"""

from __future__ import annotations

import argparse
import concurrent.futures
import datetime
import gzip
import hashlib
import json
import os
import random
import re
import shutil
import socket
import sqlite3
import struct
import subprocess
import sys
import tempfile
import time
import urllib.request
import zlib
from typing import Any, Callable, Dict, Iterable, List, Optional, Sequence, Set, Tuple

import numpy as np

try:
    from scripts.p14_p15_drive_sync import (
        DEFAULT_SYNC_ROOT,
        ResumableDriveJsonlWriter,
        atomic_copy_file,
        atomic_write_bytes,
        atomic_write_json,
        compute_sha256,
        find_latest_hf_checkpoint,
        load_resumable_jsonl,
        resolve_sync_path,
        save_npz_shard_atomic,
        strip_thinking_tags,
        verify_artifact_sha256,
        vllm_chat_completion,
        write_sha256_sidecar,
    )
except ImportError:
    from p14_p15_drive_sync import (
        DEFAULT_SYNC_ROOT,
        ResumableDriveJsonlWriter,
        atomic_copy_file,
        atomic_write_bytes,
        atomic_write_json,
        compute_sha256,
        find_latest_hf_checkpoint,
        load_resumable_jsonl,
        resolve_sync_path,
        save_npz_shard_atomic,
        strip_thinking_tags,
        verify_artifact_sha256,
        vllm_chat_completion,
        write_sha256_sidecar,
    )

DKEM_MAGIC = b"DKEM"
DKEM_VERSION = 1
DKEM_QUANT_INT8 = 1
DKEM_HEADER_SIZE = 64
DIM_256 = 256
DIM_768 = 768
MAX_CONTEXT_TOKENS = 512

CJK_RE = re.compile(r"[\u4e00-\u9fff]+")

# ---------------------------------------------------------------------------
# Hand-curated 28 modern Danish survival entries missing from v2 25,583-entry DB
# Zero overlap with dirty glossary files; exact FTS4 + inflection + gender tags.
# ---------------------------------------------------------------------------
MODERN_DANISH_SURVIVAL_ENTRIES: List[Dict[str, Any]] = [
    {
        "lemma": "sundhedskort",
        "pos": "noun",
        "gender": "et",
        "ipa": "/ˈsɔnheðsˌkɒːd/",
        "zh_summary": "看病黄卡；丹麦国民医疗保险卡（就医必带黄卡）",
        "en_summary": "yellow health card, Danish national health insurance card",
        "senses": [{"pos": "noun", "zh": "丹麦国民医疗保险卡（俗称看病黄卡，就诊与药房取药必刷）", "en": "Danish yellow national health insurance card", "examples": [{"src": "Husk dit sundhedskort, når du skal til lægen.", "tr": "去看医生时记得带上你的看病黄卡。"}]}],
        "forms": [{"form": "sundhedskortet", "tag": "单数定指 (-et)"}, {"form": "sundhedskort", "tag": "复数不定指"}, {"form": "sundhedskortene", "tag": "复数定指"}],
        "blind_queries_zh": ["看病黄卡", "丹麦医保卡去诊所"],
        "blind_queries_en": ["Danish yellow health card"],
    },
    {
        "lemma": "sygesikringskort",
        "pos": "noun",
        "gender": "et",
        "ipa": "/ˈsyːəseɡʁeŋsˌkɒːd/",
        "zh_summary": "医疗保险卡；丹麦看病黄卡（旧称，现称 sundhedskort）",
        "en_summary": "health insurance card (yellow medical card in Denmark)",
        "senses": [{"pos": "noun", "zh": "医疗保险卡（看病黄卡的传统称呼）", "en": "health insurance card", "examples": [{"src": "Det gule sygesikringskort gælder i hele Danmark.", "tr": "这张黄色医保卡在全丹麦通用。"}]}],
        "forms": [{"form": "sygesikringskortet", "tag": "单数定指 (-et)"}, {"form": "sygesikringskortene", "tag": "复数定指"}],
        "blind_queries_zh": ["黄色医保卡怎么补办"],
        "blind_queries_en": ["yellow medical insurance card"],
    },
    {
        "lemma": "MitID",
        "pos": "noun",
        "gender": "et",
        "ipa": "/miðˈiːˈdeː/",
        "zh_summary": "丹麦国家电子身份认证（登录网银、政务与电子信箱）",
        "en_summary": "MitID, Denmark's official digital identity verification app",
        "senses": [{"pos": "noun", "zh": "丹麦全国统一数字身份验证系统（取代原 NemID，办理银行与政务必需）", "en": "official Danish digital ID solution for banking and government services", "examples": [{"src": "Du skal godkende betalingen med MitID.", "tr": "你需要用 MitID 确认这笔付款。"}]}],
        "forms": [{"form": "MitID'et", "tag": "单数定指 (-et)"}],
        "blind_queries_zh": ["丹麦数字身份证网银登录应用", "激活电子身份验证"],
        "blind_queries_en": ["Danish national digital ID app"],
    },
    {
        "lemma": "Ungdomskort",
        "pos": "noun",
        "gender": "et",
        "ipa": "/ˈɔŋdɔmsˌkɒːd/",
        "zh_summary": "丹麦青年学生优惠交通月卡（高校生与青年通勤票）",
        "en_summary": "Ungdomskort, Danish youth and student discounted transit pass",
        "senses": [{"pos": "noun", "zh": "丹麦高校在读生及青年专享的优惠公共交通月卡", "en": "discounted Danish public transit pass for students and youth", "examples": [{"src": "Som studerende kan du søge om Ungdomskort.", "tr": "作为在校生可以申请学生优惠交通月卡。"}]}],
        "forms": [{"form": "Ungdomskortet", "tag": "单数定指 (-et)"}],
        "blind_queries_zh": ["丹麦学生交通优惠月卡", "大学生通勤折扣票"],
        "blind_queries_en": ["Danish student discount transit pass"],
    },
    {
        "lemma": "CPR-nummer",
        "pos": "noun",
        "gender": "et",
        "ipa": "/seːpeːˈæʁˌnɔmˀɐ/",
        "zh_summary": "丹麦十位公民个人身份证号（社会保障与纳税号码）",
        "en_summary": "Danish 10-digit Civil Registration (social security) number",
        "senses": [{"pos": "noun", "zh": "丹麦个人中心登记号（含六位出生日期+四位识别码，开户/看病/纳税必填）", "en": "Danish Civil Registration number", "examples": [{"src": "Oplys dit CPR-nummer ved skranken.", "tr": "请在柜台告知您的丹麦个人身份证号。"}]}],
        "forms": [{"form": "CPR-nummeret", "tag": "单数定指 (-et)"}, {"form": "CPR-numre", "tag": "复数不定指"}],
        "blind_queries_zh": ["丹麦社保号十位数字", "办理银行卡要的个人注册号"],
        "blind_queries_en": ["Danish social security number"],
    },
    {
        "lemma": "e-Boks",
        "pos": "noun",
        "gender": "en",
        "ipa": "/ˈiːbɔɡs/",
        "zh_summary": "丹麦官方加密电子信箱（接收政府、税务、银行与医院信函）",
        "en_summary": "e-Boks, Danish secure digital mailbox for official letters",
        "senses": [{"pos": "noun", "zh": "丹麦官方及银行加密电子信箱", "en": "secure digital postbox used by authorities and banks", "examples": [{"src": "Brevet fra kommunen ligger i din e-Boks.", "tr": "市政厅寄来的信已经发到你的官方电子信箱里。"}]}],
        "forms": [{"form": "e-Boksen", "tag": "单数定指 (-en)"}],
        "blind_queries_zh": ["收政府税务医院信件的电子邮箱", "官方加密邮筒"],
        "blind_queries_en": ["Danish official encrypted mailbox"],
    },
    {
        "lemma": "Digital Post",
        "pos": "noun",
        "gender": "en",
        "ipa": "/diɡiˈtæːl ˈpʌsd/",
        "zh_summary": "丹麦公共部门官方电子政务信件",
        "en_summary": "Digital Post, official electronic mail from Danish public authorities",
        "senses": [{"pos": "noun", "zh": "丹麦政府、医院与法院发送的强制官方电子信函", "en": "official electronic correspondence from Danish public authorities", "examples": [{"src": "Tjek Digital Post på borger.dk hver uge.", "tr": "每周去 borger.dk 查看官方电子政务信件。"}]}],
        "forms": [{"form": "Digital Post", "tag": "专有短语"}],
        "blind_queries_zh": ["公共部门官方电子政务邮件"],
        "blind_queries_en": ["official government digital post"],
    },
    {
        "lemma": "NemKonto",
        "pos": "noun",
        "gender": "en",
        "ipa": "/ˈnɛmˌkʌnto/",
        "zh_summary": "丹麦默认收款银行账户（退税、工资、助学金与补贴自动入账卡）",
        "en_summary": "NemKonto, designated Danish bank account for public payouts and tax refunds",
        "senses": [{"pos": "noun", "zh": "与丹麦银行卡绑定的政府默认收款账户（退税与公共补贴直接打入）", "en": "designated personal bank account for tax refunds and public benefits", "examples": [{"src": "Skattepengene bliver udbetalt til din NemKonto.", "tr": "退税款会直接打进你的默认收款账户。"}]}],
        "forms": [{"form": "NemKontoen", "tag": "单数定指 (-en)"}],
        "blind_queries_zh": ["退税补贴默认收款银行账户", "绑定政府打款卡"],
        "blind_queries_en": ["default account for Danish tax refunds"],
    },
    {
        "lemma": "MobilePay",
        "pos": "noun",
        "gender": "en",
        "ipa": "/ˈmoːbilˌpɛj/",
        "zh_summary": "丹麦手机即时扫码/手机号转账支付软件（类似微信支付宝）",
        "en_summary": "MobilePay, ubiquitous Danish peer-to-peer mobile payment app",
        "senses": [{"pos": "noun", "zh": "丹麦最普及的手机扫码与手机号即时付款软件", "en": "widely used Danish mobile payment and peer transfer app", "examples": [{"src": "Kan jeg betale med MobilePay ved kassen?", "tr": "结账时我可以刷 MobilePay 手机付款吗？"}]}],
        "forms": [{"form": "MobilePay", "tag": "专有名词"}],
        "blind_queries_zh": ["丹麦手机扫码即时转账软件", "AA 分账手机支付"],
        "blind_queries_en": ["Danish mobile payment app"],
    },
    {
        "lemma": "borgerservice",
        "pos": "noun",
        "gender": "en",
        "ipa": "/ˈbɒːwɐˌsøːvis/",
        "zh_summary": "市政市民服务中心（办理落户登记、护照、黄卡与驾照的窗口）",
        "en_summary": "Danish municipal citizen service center",
        "senses": [{"pos": "noun", "zh": "市政厅市民综合服务大厅", "en": "municipal office handling registration, passports, and health cards", "examples": [{"src": "Bestil tid hos borgerservice i Aarhus.", "tr": "请先预约奥胡斯市民服务中心的柜台号。"}]}],
        "forms": [{"form": "borgerservicen", "tag": "单数定指 (-en)"}],
        "blind_queries_zh": ["市政厅市民服务中心窗口", "办理黄卡预约的政务大厅"],
        "blind_queries_en": ["municipal citizen service office"],
    },
    {
        "lemma": "feriepenge",
        "pos": "noun",
        "gender": "pl",
        "ipa": "/ˈfeːʁiəˌpɛŋə/",
        "zh_summary": "带薪年假度假金（雇主每月按工资 12.5% 计提的年假补贴）",
        "en_summary": "holiday pay allowance earned during employment in Denmark",
        "senses": [{"pos": "noun", "zh": "丹麦带薪年假度假补贴金（离职或休假前经 FerieKonto 申请领取）", "en": "accrued holiday pay managed via FerieKonto", "examples": [{"src": "Du kan ansøge om dine feriepenge før ferien.", "tr": "你可以在休假前申请发放你的度假金。"}]}],
        "forms": [{"form": "feriepengene", "tag": "复数定指"}],
        "blind_queries_zh": ["带薪年假假期工资补贴", "FerieKonto 领取度假钱"],
        "blind_queries_en": ["Danish accrued holiday allowance"],
    },
    {
        "lemma": "boligstøtte",
        "pos": "noun",
        "gender": "en",
        "ipa": "/ˈboːliˌsdødə/",
        "zh_summary": "丹麦政府租房住房补贴（按房租与收入核发的租客补助）",
        "en_summary": "Danish housing benefit for tenants",
        "senses": [{"pos": "noun", "zh": "面向符合条件租客的丹麦政府月度房租补助金", "en": "monthly rent subsidy for eligible tenants in Denmark", "examples": [{"src": "Husk at melde indkomstændring til boligstøtte.", "tr": "收入变化时记得更新住房补贴申报。"}]}],
        "forms": [{"form": "boligstøtten", "tag": "单数定指 (-en)"}],
        "blind_queries_zh": ["丹麦租房房租补贴", "向 Udbetaling Danmark 申请房补"],
        "blind_queries_en": ["Danish tenant housing subsidy"],
    },
    {
        "lemma": "SU",
        "pos": "noun",
        "gender": "en",
        "ipa": "/ɛsˈuːˀ/",
        "zh_summary": "丹麦国家助学金（Statens Uddannelsesstøtte，高等教育生活补助）",
        "en_summary": "SU (Statens Uddannelsesstøtte), Danish state education grant",
        "senses": [{"pos": "noun", "zh": "丹麦政府向全日制高校及职教学生发放的助学金", "en": "Danish State Educational Grant and Loan Scheme", "examples": [{"src": "Man skal opfylde fribeløbet for at beholde SU.", "tr": "需要控制在免税收入额度内才能保住 SU 助学金。"}]}],
        "forms": [{"form": "SU'en", "tag": "单数定指 (-en)"}],
        "blind_queries_zh": ["丹麦国家大学生生活助学金"],
        "blind_queries_en": ["Danish state student grant"],
    },
    {
        "lemma": "årsopgørelse",
        "pos": "noun",
        "gender": "en",
        "ipa": "/ˈɒːsʌbˌɡøːˀɐlsə/",
        "zh_summary": "年度个人所得税清算单（Skattestyrelsen 每年三月公布退税或补税结果）",
        "en_summary": "annual Danish tax assessment notice",
        "senses": [{"pos": "noun", "zh": "丹麦税务局年度个税总结算单（核算全年实缴与应退/应补税额）", "en": "annual final tax assessment issued by the Danish Tax Agency", "examples": [{"src": "Min årsopgørelse viser, at jeg får penge tilbage i skat.", "tr": "我的年度税单显示今年可以拿到退税。"}]}],
        "forms": [{"form": "årsopgørelsen", "tag": "单数定指 (-en)"}, {"form": "årsopgørelser", "tag": "复数不定指"}],
        "blind_queries_zh": ["年度个税清算看退税还是补税", "三月税务局出的年度税单"],
        "blind_queries_en": ["annual final tax return summary"],
    },
    {
        "lemma": "forskudsopgørelse",
        "pos": "noun",
        "gender": "en",
        "ipa": "/ˈfɒːsɡuðsˌʌbɡøːˀɐlsə/",
        "zh_summary": "年度预估收入税务申报表（每年十一月更新次年税卡扣税基数）",
        "en_summary": "preliminary Danish annual income tax assessment",
        "senses": [{"pos": "noun", "zh": "用于设定次年每月税率及免税抵扣额的预估报税单", "en": "preliminary tax assessment controlling monthly withholding", "examples": [{"src": "Ret din forskudsopgørelse, når du får nyt job.", "tr": "换新工作时记得修改预估报税表以免多扣税。"}]}],
        "forms": [{"form": "forskudsopgørelsen", "tag": "单数定指 (-en)"}],
        "blind_queries_zh": ["预估收入报税修改次年税率"],
        "blind_queries_en": ["preliminary tax assessment form"],
    },
    {
        "lemma": "egen læge",
        "pos": "noun",
        "gender": "en",
        "ipa": "/ˈɑjən ˈlɛːjə/",
        "zh_summary": "家庭全科医生（看病黄卡上绑定的指定诊所主治医师）",
        "en_summary": "assigned general practitioner (GP) listed on one's health card",
        "senses": [{"pos": "noun", "zh": "丹麦初级医疗体系中的指定家庭医生（需经其转诊才能看专科）", "en": "assigned GP / family doctor in Denmark", "examples": [{"src": "Kontakt din egen læge om morgenen for en akut tid.", "tr": "早上给你的指定家庭医生打电话预约当天急号。"}]}],
        "forms": [{"form": "egen læge", "tag": "固定词组"}],
        "blind_queries_zh": ["黄卡上的家庭全科医生", "普通生病先找的指定诊所"],
        "blind_queries_en": ["assigned family GP doctor"],
    },
    {
        "lemma": "p-skive",
        "pos": "noun",
        "gender": "en",
        "ipa": "/ˈpeːˌsɡiːvə/",
        "zh_summary": "限时停车计时圆盘（贴在前挡风玻璃上调校到达时间）",
        "en_summary": "parking disc placed inside the windshield in time-limited zones",
        "senses": [{"pos": "noun", "zh": "在丹麦免费限时停车场使用的挡风玻璃指针/电子停车盘", "en": "windshield parking clock disc", "examples": [{"src": "Glem ikke at stille din p-skive på supermarkedets plads.", "tr": "在超市停车场别忘了调好停车计时圆盘以免吃罚单。"}]}],
        "forms": [{"form": "p-skiven", "tag": "单数定指 (-en)"}, {"form": "p-skiver", "tag": "复数不定指"}],
        "blind_queries_zh": ["挡风玻璃上的限时停车计时盘", "超市停车场防罚单时钟盘"],
        "blind_queries_en": ["car windshield parking timer disc"],
    },
    {
        "lemma": "dankort",
        "pos": "noun",
        "gender": "et",
        "ipa": "/ˈdænˌkɒːd/",
        "zh_summary": "丹麦国民本土借记银行卡（全丹麦商户手续费最低）",
        "en_summary": "Dankort, Denmark's national domestic debit card",
        "senses": [{"pos": "noun", "zh": "丹麦本地发行的标准借记支付卡", "en": "national debit card of Denmark", "examples": [{"src": "Her i boden tager vi kun imod dankort og MobilePay.", "tr": "我们这小摊只收丹麦本土借记卡和 MobilePay。"}]}],
        "forms": [{"form": "dankortet", "tag": "单数定指 (-et)"}],
        "blind_queries_zh": ["丹麦本土借记卡"],
        "blind_queries_en": ["Danish domestic debit card"],
    },
    {
        "lemma": "pendlerkort",
        "pos": "noun",
        "gender": "et",
        "ipa": "/ˈpɛnlɐˌkɒːd/",
        "zh_summary": "跨区通勤定期月票（固定区段无限次乘车交通卡）",
        "en_summary": "commuter season ticket for fixed public transit zones",
        "senses": [{"pos": "noun", "zh": "适合每天往返跨城市上班上学的区间定期交通卡", "en": "commuter pass valid between selected fare zones", "examples": [{"src": "Et pendlerkort er billigere, når man kører mellem Aarhus og Skanderborg.", "tr": "每天往返奥胡斯和斯坎讷堡办通勤月票更划算。"}]}],
        "forms": [{"form": "pendlerkortet", "tag": "单数定指 (-et)"}],
        "blind_queries_zh": ["跨区上班族通勤交通月票"],
        "blind_queries_en": ["zone commuter transit pass"],
    },
    {
        "lemma": "Rejseplanen",
        "pos": "noun",
        "gender": "en",
        "ipa": "/ˈʁɑjsəˌplæːˀnən/",
        "zh_summary": "丹麦全国公共交通实时路线查询网与手机应用",
        "en_summary": "Rejseplanen, official nationwide Danish transit journey planner",
        "senses": [{"pos": "noun", "zh": "查询火车、轻轨、公交实时时刻与换乘的官方出行工具", "en": "official nationwide Danish public transport journey planner", "examples": [{"src": "Slå næste afgang op på Rejseplanen.", "tr": "去 Rejseplanen 上查一下下一班发车时间。"}]}],
        "forms": [{"form": "Rejseplanen", "tag": "专有名词"}],
        "blind_queries_zh": ["查丹麦公交火车实时换乘的官方软件"],
        "blind_queries_en": ["Danish public transport route planner"],
    },
    {
        "lemma": "studiekort",
        "pos": "noun",
        "gender": "et",
        "ipa": "/ˈsduːdiəˌkɒːd/",
        "zh_summary": "大学校园学生证（门禁、考试核验、食堂与博物馆学生折扣卡）",
        "en_summary": "university student ID card",
        "senses": [{"pos": "noun", "zh": "高校在校学生身份识别卡", "en": "official student identification card", "examples": [{"src": "Vis dit studiekort for at få rabat på museet.", "tr": "出示学生证在博物馆享受学生优惠价。"}]}],
        "forms": [{"form": "studiekortet", "tag": "单数定指 (-et)"}],
        "blind_queries_zh": ["大学校园学生证考试门禁卡"],
        "blind_queries_en": ["university student identification card"],
    },
    {
        "lemma": "folkeregister",
        "pos": "noun",
        "gender": "et",
        "ipa": "/ˈfʌlkəʁeˌɡisdɐ/",
        "zh_summary": "丹麦全国户籍与常住地址登记处（搬家后 5 天内须变更住址）",
        "en_summary": "Danish civil population and residential address register",
        "senses": [{"pos": "noun", "zh": "掌管居民落户住址变更的丹麦民事户籍登记系统", "en": "civil population and address registry", "examples": [{"src": "Du skal anmelde flytning til folkeregistret senest fem dage efter flytningen.", "tr": "搬家后最晚五天内必须向户籍登记处申报新住址。"}]}],
        "forms": [{"form": "folkeregistret", "tag": "单数定指 (-et)"}, {"form": "folkeregistre", "tag": "复数不定指"}],
        "blind_queries_zh": ["搬家五天内申报新住址的户籍系统"],
        "blind_queries_en": ["population address registry"],
    },
    {
        "lemma": "akuttelefon",
        "pos": "noun",
        "gender": "en",
        "ipa": "/aˈkudteleˌfoːˀn/",
        "zh_summary": "急诊分诊热线（如首都大区 1813 非危及生命夜间就医热线）",
        "en_summary": "non-life-threatening emergency medical triage hotline (e.g. 1813)",
        "senses": [{"pos": "noun", "zh": "首都大区等地的 24 小时医疗急诊分诊电话热线", "en": "medical triage helpline for acute illness outside GP hours", "examples": [{"src": "Ring til akuttelefonen på 1813, før du tager på skadestuen.", "tr": "去急诊室前请先拨打 1813 分诊热线。"}]}],
        "forms": [{"form": "akuttelefonen", "tag": "单数定指 (-en)"}],
        "blind_queries_zh": ["去医院急诊室前打的1813医疗热线"],
        "blind_queries_en": ["1813 emergency medical helpline"],
    },
    {
        "lemma": "vagtlæge",
        "pos": "noun",
        "gender": "en",
        "ipa": "/ˈvɑɡdˌlɛːjə/",
        "zh_summary": "夜间/周末值班急诊医生（中日德兰大区等诊所闭门后轮值医师）",
        "en_summary": "on-call out-of-hours doctor",
        "senses": [{"pos": "noun", "zh": "下班后及节假日接诊突发疾病的值班医生", "en": "out-of-hours medical duty doctor", "examples": [{"src": "Efter klokken 16 skal du ringe til vagtlægen.", "tr": "下午四点过后需要拨打值班医生电话就诊。"}]}],
        "forms": [{"form": "vagtlægen", "tag": "单数定指 (-en)"}, {"form": "vagtlæger", "tag": "复数不定指"}],
        "blind_queries_zh": ["周末夜间诊所关门后联系的值班医生"],
        "blind_queries_en": ["out-of-hours duty physician"],
    },
    {
        "lemma": "kontanthjælp",
        "pos": "noun",
        "gender": "en",
        "ipa": "/kʌnˈtænˀdˌjɛlˀb/",
        "zh_summary": "市政最低生活现金救济金（低保社会保障补助）",
        "en_summary": "municipal cash welfare / social assistance benefit",
        "senses": [{"pos": "noun", "zh": "无其他生活来源时向市政申请的现金社会救济补助", "en": "social security cash assistance benefit", "examples": [{"src": "Jobcentret vurderer ansøgninger om kontanthjælp.", "tr": "就业中心负责审核市政低保救助金的申请。"}]}],
        "forms": [{"form": "kontanthjælpen", "tag": "单数定指 (-en)"}],
        "blind_queries_zh": ["丹麦市政低保现金救济金"],
        "blind_queries_en": ["Danish municipal welfare cash assistance"],
    },
    {
        "lemma": "børnepenge",
        "pos": "noun",
        "gender": "pl",
        "ipa": "/ˈbɶɐ̯nəˌpɛŋə/",
        "zh_summary": "丹麦儿童成长补贴（俗称奶粉钱 / Børne- og ungeydelse）",
        "en_summary": "child and youth family benefit allowance in Denmark",
        "senses": [{"pos": "noun", "zh": "按季度发放给未成年子女家庭的丹麦国家育儿补贴", "en": "quarterly state child benefit", "examples": [{"src": "Børnepenge udbetales hvert kvartal.", "tr": "儿童育儿补贴按季度打款发放。"}]}],
        "forms": [{"form": "børnepengene", "tag": "复数定指"}],
        "blind_queries_zh": ["按季度发的丹麦育儿奶粉钱补贴"],
        "blind_queries_en": ["quarterly Danish child benefit"],
    },
    {
        "lemma": "pantautomat",
        "pos": "noun",
        "gender": "en",
        "ipa": "/ˈpænˀdɑwtoˌmæːˀd/",
        "zh_summary": "空瓶退押金自助回收机（超市内扫条码吐退瓶小票）",
        "en_summary": "reverse vending machine for refundable drink bottles and cans",
        "senses": [{"pos": "noun", "zh": "超市入口处用于投入空饮料瓶并领取押金抵扣小票的回收机器", "en": "supermarket reverse vending machine returning bottle deposit vouchers", "examples": [{"src": "Put de tomme flasker i pantautomaten i Føtex.", "tr": "把空饮料瓶放进 Føtex 超市的退瓶回收机。"}]}],
        "forms": [{"form": "pantautomaten", "tag": "单数定指 (-en)"}, {"form": "pantautomater", "tag": "复数不定指"}],
        "blind_queries_zh": ["超市空瓶退押金机器", "退瓶子押金吐小票回收机"],
        "blind_queries_en": ["bottle deposit reverse vending machine"],
    },
    {
        "lemma": "sygedagpenge",
        "pos": "noun",
        "gender": "pl",
        "ipa": "/ˈsyːəˌdɑwˌpɛŋə/",
        "zh_summary": "丹麦病假津贴（因病无法工作期间的法定病假工资补助）",
        "en_summary": "Danish statutory sickness benefit allowance",
        "senses": [{"pos": "noun", "zh": "因生病停工超过规定天数时由雇主或市政发放的病假津贴", "en": "sickness cash benefit paid during certified illness leave", "examples": [{"src": "Kommunen udbetaler sygedagpenge under længere sygdom.", "tr": "长期患病期间由市政当局发放法定病假津贴。"}]}],
        "forms": [{"form": "sygedagpengene", "tag": "复数定指"}],
        "blind_queries_zh": ["生病长期停工发放的病假工资津贴"],
        "blind_queries_en": ["statutory sickness cash allowance"],
    },
]

# Extra existing DB lemmas to include in cultural blind queries (zero-leak split vs train pairs)
EXTRA_CULTURAL_DB_BLIND_SEEDS: List[Tuple[str, str, str, bool]] = [
    ("pant", "退空瓶饮料押金多少钱", "bottle return deposit refund", True),
    ("skattekort", "雇主扣税看的电子税卡", "tax deduction rate card", True),
    ("rejsekort", "丹麦坐车上下车都要刷的公交卡", "check in check out transit smartcard", True),
    ("lægevagten", "深夜突发急病打的丹麦急诊热线", "Danish out-of-hours urgent doctor line", True),
    ("dagpenge", "加入工会失业后领的失业救济保险金", "A-kasse unemployment insurance payout", True),
    ("a-kasse", "在丹麦参加的失业保险基金会", "Danish unemployment insurance fund", True),
    ("opholdstilladelse", "留学生来丹麦办的居留许可卡", "Danish residence permit", True),
    ("recept", "去药房凭医生开的电子处方取药", "doctor prescription medicine", True),
    ("apotek", "在丹麦买处方药的药店", "pharmacy in Denmark", True),
    ("hygge", "和朋友在家点蜡烛聊天的温馨舒适感", "cosy warm togetherness", True),
    ("udsalg", "商场换季打折清仓大减价", "seasonal shop clearance sale", True),
    ("skattefri", "去机场离境可以办理退税免税购物", "airport duty free tax refund", True),
    ("forsinket", "丹麦火车站屏幕显示班次晚点延误", "delayed train departure notice", True),
    ("aflyst", "列车或航班临时宣布取消停运", "cancelled train departure", True),
    ("rabat", "出示会员可以打折减价优惠", "discount price reduction", True),
    ("aftale", "和学校导师或牙医约好见面时间", "scheduled appointment meeting", True),
    ("rugbrød", "丹麦传统午餐必吃的深色黑麦面包", "traditional Danish dark rye bread", True),
    ("wienerbrød", "面包店卖的丹麦酥皮甜点", "Danish flaky pastry", True),
]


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
    b2 = s_low.replace("æ", "ae").replace("ø", "oe").replace("å", "aa").replace("é", "e")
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


def strip_gemma4_thought(text: str) -> str:
    return strip_thinking_tags(text)


def l2_normalize_fp64(vecs: np.ndarray) -> np.ndarray:
    arr = np.asarray(vecs, dtype=np.float64)
    if arr.ndim == 1:
        norm = float(np.linalg.norm(arr))
        return (arr / norm if norm > 1e-12 else arr * 0.0).astype(np.float32)
    norms = np.linalg.norm(arr, axis=1, keepdims=True)
    inv = np.where(norms > 1e-12, 1.0 / np.maximum(norms, 1e-12), 0.0)
    return (arr * inv).astype(np.float32)


def pack_dkem_v1(
    entry_ids: List[int],
    vecs_256: np.ndarray,
    output_path: str,
    model_tag: str = "emb-gemma2-270m-p14",
) -> dict:
    assert len(entry_ids) == vecs_256.shape[0]
    assert vecs_256.shape[1] == DIM_256
    count = len(entry_ids)

    unit = l2_normalize_fp64(vecs_256)
    q_int8 = np.rint(unit * 127.0).clip(-127, 127).astype(np.int8)

    ids_arr = np.asarray(entry_ids, dtype="<i4")
    payload = ids_arr.tobytes() + q_int8.tobytes()
    payload_crc32_u32 = zlib.crc32(payload) & 0xFFFFFFFF
    payload_crc32_i32 = struct.unpack("<i", struct.pack("<I", payload_crc32_u32))[0]

    ids_offset = DKEM_HEADER_SIZE
    vecs_offset = ids_offset + count * 4
    tag_bytes = model_tag.encode("utf-8")[:32].ljust(32, b"\x00")
    header = struct.pack(
        "<4sIIIIII32si",
        DKEM_MAGIC,
        DKEM_VERSION,
        count,
        DIM_256,
        DKEM_QUANT_INT8,
        ids_offset,
        vecs_offset,
        tag_bytes,
        payload_crc32_i32,
    )
    assert len(header) == DKEM_HEADER_SIZE

    sha256_hex = atomic_write_bytes(output_path, header + payload, write_sha256=True)
    return {
        "path": output_path,
        "count": count,
        "dim": DIM_256,
        "size_bytes": os.path.getsize(output_path),
        "crc32_hex": f"0x{payload_crc32_u32:08x}",
        "sha256": sha256_hex,
    }


def read_dkem_v1(path: str, verify_crc32: bool = True) -> Tuple[np.ndarray, np.ndarray]:
    with open(path, "rb") as rf:
        hdr = rf.read(DKEM_HEADER_SIZE)
        magic, ver, count, dim, qtype, ids_off, vecs_off, _tag, expected_crc_i32 = struct.unpack(
            "<4sIIIIII32si", hdr
        )
        assert magic == DKEM_MAGIC and ver == DKEM_VERSION and qtype == DKEM_QUANT_INT8
        if verify_crc32:
            rf.seek(ids_off)
            full_payload = rf.read()
            actual_u32 = zlib.crc32(full_payload) & 0xFFFFFFFF
            actual_i32 = struct.unpack("<i", struct.pack("<I", actual_u32))[0]
            if actual_i32 != expected_crc_i32:
                raise ValueError(
                    f"DKEM CRC32 mismatch: expected={expected_crc_i32}, actual={actual_i32}"
                )
        rf.seek(ids_off)
        ids = np.frombuffer(rf.read(count * 4), dtype="<i4").copy()
        rf.seek(vecs_off)
        vecs = np.frombuffer(rf.read(count * dim), dtype=np.int8).reshape(count, dim).astype(np.float32)
        return ids, l2_normalize_fp64(vecs)


def load_jsonl_map(path: Optional[str]) -> Dict[int, Dict[str, Any]]:
    records, _ = load_resumable_jsonl(
        path or "",
        key_fn=lambda obj: int(obj["entry_id"]) if isinstance(obj.get("entry_id"), int) else None,
        repair_primary=False,
    )
    return {int(r["entry_id"]): r for r in records}


def build_concept_document_text(
    lemma: str,
    pos: str,
    zh_summary: str,
    en_summary: str,
    g4_rec: Dict[str, Any] | None,
    a100_rec: Dict[str, Any] | None,
) -> str:
    parts = [f"{lemma} ({pos})", zh_summary or "", en_summary or ""]
    if g4_rec:
        parts.extend(g4_rec.get("zh_colloquial", []))
        parts.extend(g4_rec.get("scenarios", []))
        parts.extend(g4_rec.get("en_aliases", []))
    if a100_rec:
        parts.extend(a100_rec.get("da_cultural", []))
        parts.extend(a100_rec.get("en_colloquial", []))
    dedup: List[str] = []
    seen: Set[str] = set()
    for p in parts:
        clean = str(p).strip()
        if clean and clean not in seen:
            seen.add(clean)
            dedup.append(clean)
    return " | ".join(dedup)


def format_gemma_doc(lemma: str, doc_body: str) -> str:
    title = (lemma or "").strip() or "none"
    return f"title: {title} | text: {(doc_body or '').strip()}"


def format_gemma_query(query: str) -> str:
    return f"task: search result | query: {(query or '').strip()}"


# ---------------------------------------------------------------------------
# Stage 1: patch_cultural_db (Non-destructive copy + FTS4 parity)
# ---------------------------------------------------------------------------
def stage_patch_cultural_db(args: argparse.Namespace) -> Dict[str, Any]:
    src_db = os.path.abspath(args.db_path)
    dst_db = os.path.abspath(args.patched_db_path)
    if not os.path.exists(src_db):
        raise FileNotFoundError(f"Source lexicon DB not found: {src_db}")
    if os.path.normcase(src_db) == os.path.normcase(dst_db):
        raise ValueError("--patched-db-path must be distinct from --db-path to avoid mutating active DB")

    src_size = os.path.getsize(src_db)
    src_sha = compute_sha256(src_db)
    atomic_copy_file(src_db, dst_db, write_sha256=False)

    con = sqlite3.connect(dst_db)
    cur = con.cursor()

    fts_row = cur.execute(
        "SELECT sql FROM sqlite_master WHERE type='table' AND name='entries_fts'"
    ).fetchone()
    fts_sql = (fts_row[0] or "").lower() if fts_row else ""
    meta_map = dict(cur.execute("SELECT key, value FROM meta").fetchall())
    needs_full_fts4_rebuild = (
        ("fts4" not in fts_sql)
        or ("fts5" in fts_sql)
        or (meta_map.get("fts_engine") != "fts4_unicode61")
    )

    max_eid = int(cur.execute("SELECT COALESCE(MAX(id), 0) FROM entries").fetchone()[0])
    entries_added = 0
    entries_updated = 0
    inflections_added = 0
    touched_ids: List[int] = []

    for spec in MODERN_DANISH_SURVIVAL_ENTRIES:
        lemma = spec["lemma"]
        lemma_low = lemma.lower()
        pos = spec["pos"]
        gender = spec["gender"]
        ipa = spec["ipa"]
        zh_s = spec["zh_summary"]
        en_s = spec["en_summary"]
        senses_raw = json.dumps(spec["senses"], ensure_ascii=False)
        forms_list = spec["forms"]
        forms_raw = json.dumps(forms_list, ensure_ascii=False)
        ascii_b = fold_ascii_btree(lemma)

        existing = cur.execute(
            "SELECT id FROM entries WHERE lang='da' AND lemma_lower=? AND pos=?",
            (lemma_low, pos),
        ).fetchone()
        if existing:
            eid = int(existing[0])
            cur.execute(
                """
                UPDATE entries
                SET lemma=?, lemma_lower=?, search_ascii=?, gender=?, ipa=?,
                    freq_rank=50, tags='DKApp-P14-Survival', zh_summary=?, en_summary=?,
                    senses_json=?, inflections_json=?
                WHERE id=?
                """,
                (lemma, lemma_low, ascii_b, gender, ipa, zh_s, en_s, senses_raw, forms_raw, eid),
            )
            entries_updated += 1
        else:
            max_eid += 1
            eid = max_eid
            cur.execute(
                """
                INSERT INTO entries(
                    id, lang, lemma, lemma_lower, search_ascii, pos, gender, ipa,
                    freq_rank, tags, zh_summary, en_summary, senses_json, inflections_json,
                    etymology, related_json
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,
                (
                    eid,
                    "da",
                    lemma,
                    lemma_low,
                    ascii_b,
                    pos,
                    gender,
                    ipa,
                    50,
                    "DKApp-P14-Survival",
                    zh_s,
                    en_s,
                    senses_raw,
                    forms_raw,
                    None,
                    None,
                ),
            )
            entries_added += 1

        touched_ids.append(eid)
        for fm in forms_list:
            fl = (fm.get("form") or "").strip().lower()
            gtag = (fm.get("tag") or "").strip()
            if fl and fl != lemma_low:
                cur.execute(
                    """
                    INSERT OR IGNORE INTO inflections(form_lower, form_ascii, lang, entry_id, gram_tag)
                    VALUES (?,?,?,?,?)
                    """,
                    (fl, fold_ascii_btree(fl), "da", eid, gtag),
                )
                inflections_added += cur.rowcount

    if needs_full_fts4_rebuild:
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
        fts_rows = [
            (
                int(eid_v),
                lm_v or "",
                fold_ascii_fts(lm_v or ""),
                cjk_index_tokens(zs_v or ""),
                es_v or "",
            )
            for eid_v, lm_v, zs_v, es_v in cur.execute(
                "SELECT id, lemma, zh_summary, en_summary FROM entries ORDER BY id"
            )
        ]
        cur.executemany(
            "INSERT INTO entries_fts(docid, lemma, search_ascii, zh_tokens, en_summary) VALUES (?,?,?,?,?)",
            fts_rows,
        )
    else:
        for eid in touched_ids:
            row = cur.execute(
                "SELECT lemma, zh_summary, en_summary FROM entries WHERE id=?", (eid,)
            ).fetchone()
            cur.execute("DELETE FROM entries_fts WHERE docid=?", (eid,))
            cur.execute(
                "INSERT INTO entries_fts(docid, lemma, search_ascii, zh_tokens, en_summary) VALUES (?,?,?,?,?)",
                (eid, row[0] or "", fold_ascii_fts(row[0] or ""), cjk_index_tokens(row[1] or ""), row[2] or ""),
            )

    cur.execute("INSERT INTO entries_fts(entries_fts) VALUES('optimize')")

    now_iso = datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds")
    cur.execute("INSERT OR REPLACE INTO meta(key, value) VALUES ('schema_version', '2')")
    cur.execute("INSERT OR REPLACE INTO meta(key, value) VALUES ('fts_engine', 'fts4_unicode61')")
    cur.execute("INSERT OR REPLACE INTO meta(key, value) VALUES ('p14_patched_at', ?)", (now_iso,))
    cur.execute(
        "INSERT OR REPLACE INTO meta(key, value) VALUES ('p14_cultural_entries_added', ?)",
        (str(entries_added),),
    )
    con.commit()
    cur.execute("VACUUM")
    qc = cur.execute("PRAGMA quick_check").fetchall()
    if qc != [("ok",)]:
        con.close()
        raise RuntimeError(f"PRAGMA quick_check failed on patched DB: {qc}")

    da_count = int(cur.execute("SELECT COUNT(*) FROM entries WHERE lang='da'").fetchone()[0])
    total_count = int(cur.execute("SELECT COUNT(*) FROM entries").fetchone()[0])
    fts_hits = cur.execute(
        """
        SELECT e.lemma
        FROM entries_fts f
        JOIN entries e ON e.id = f.docid
        WHERE f.entries_fts MATCH 'zh_tokens:看 zh_tokens:病 zh_tokens:黄'
        LIMIT 5
        """
    ).fetchall()
    infl_hit = cur.execute(
        "SELECT entry_id FROM inflections WHERE form_lower='sundhedskortet' AND lang='da'"
    ).fetchone()
    con.close()

    if not any("sundhedskort" in r[0].lower() for r in fts_hits) or not infl_hit:
        raise RuntimeError(
            f"Sanity verification failed: fts_hits={fts_hits}, infl_hit={infl_hit}"
        )

    dst_sha = write_sha256_sidecar(dst_db)
    dst_size = os.path.getsize(dst_db)

    gz_path = f"{dst_db}.gz"
    gz_size = 0
    gz_sha = ""
    if args.write_gz:
        part_gz = f"{gz_path}.part"
        with open(dst_db, "rb") as rf, open(part_gz, "wb") as wf:
            with gzip.GzipFile(fileobj=wf, mode="wb", compresslevel=6) as gz:
                shutil.copyfileobj(rf, gz)
            wf.flush()
            os.fsync(wf.fileno())
        os.replace(part_gz, gz_path)
        gz_sha = write_sha256_sidecar(gz_path)
        gz_size = os.path.getsize(gz_path)

    report = {
        "source_db": src_db,
        "source_size_bytes": src_size,
        "source_sha256": src_sha,
        "patched_db": dst_db,
        "patched_size_bytes": dst_size,
        "patched_sha256": dst_sha,
        "patched_gz": gz_path if args.write_gz else "",
        "patched_gz_size_bytes": gz_size,
        "patched_gz_sha256": gz_sha,
        "entries_added": entries_added,
        "entries_updated": entries_updated,
        "inflections_added": inflections_added,
        "da_count": da_count,
        "total_count": total_count,
        "fts_engine": "fts4_unicode61",
        "rebuilt_fts_from_legacy": needs_full_fts4_rebuild,
        "quick_check": "ok",
    }
    print("[P14 patch_cultural_db]", json.dumps(report, ensure_ascii=False))
    return report


# ---------------------------------------------------------------------------
# Stage 2: gemma4_concepts (Concurrent vLLM default + batched HF fallback)
# ---------------------------------------------------------------------------
def _parse_gemma4_concept_json(raw: str, eid: int, lemma: str, model_name: str) -> Optional[Dict[str, Any]]:
    cleaned = strip_gemma4_thought(raw)
    cleaned = re.sub(r"^```(?:json)?\s*|\s*```$", "", cleaned, flags=re.I | re.S).strip()
    m = re.search(r"\{.*\}", cleaned, flags=re.S)
    if not m:
        return None
    try:
        obj = json.loads(m.group(0))
        obj["entry_id"] = eid
        obj["lemma"] = lemma
        obj["teacher_model"] = model_name
        for key in ("zh_colloquial", "da_cultural", "en_colloquial"):
            val = obj.get(key)
            obj[key] = [str(x).strip() for x in val if str(x).strip()][:8] if isinstance(val, list) else []
        return obj
    except Exception:
        return None


def stage_gemma4_concepts(args: argparse.Namespace) -> Dict[str, Any]:
    out_jsonl = resolve_sync_path(
        args.sync_root,
        args.a100_concepts_jsonl,
        args.writer_id,
        "p14_da_en_concepts.jsonl",
        enforce_isolation=not args.allow_cross_writer_takeover,
    )
    heartbeat_path = os.path.join(
        os.path.dirname(os.path.abspath(out_jsonl)), f"{args.writer_id}_heartbeat.json"
    )
    extra = [p for p in (args.extra_done_jsonl or []) if p]
    _existing, done_ids = load_resumable_jsonl(
        [out_jsonl] + extra,
        key_fn=lambda o: int(o["entry_id"]) if isinstance(o.get("entry_id"), int) else None,
        repair_primary=True,
    )

    con = sqlite3.connect(f"file:{args.db_path}?mode=ro", uri=True)
    con.row_factory = sqlite3.Row
    rows = con.execute(
        "SELECT id, lemma, pos, zh_summary, en_summary FROM entries WHERE lang='da' ORDER BY COALESCE(freq_rank,999999), id"
    ).fetchall()
    con.close()

    pending = [dict(r) for r in rows if int(r["id"]) not in done_ids]
    if args.limit > 0:
        pending = pending[: args.limit]
    print(
        f"[P14 gemma4_concepts] backend={args.concept_backend} model={args.teacher_model} "
        f"done={len(done_ids)} pending={len(pending)} out={out_jsonl}"
    )
    if not pending:
        return {"already_done": len(done_ids), "ok": 0, "err": 0, "output_jsonl": out_jsonl}

    def build_prompt(row: Dict[str, Any]) -> str:
        eid = int(row["id"])
        return (
            f"Danish headword: {row['lemma']} ({row['pos']})\n"
            f"Chinese summary: {row['zh_summary'] or ''}\n"
            f"English summary: {row['en_summary'] or ''}\n"
            "Return strict single-line JSON with everyday Nordic cultural & colloquial search keywords "
            f'(no markdown, no explanation): {{"entry_id": {eid}, "da_cultural": [str], "en_colloquial": [str]}}'
        )

    ok = 0
    err = 0
    with ResumableDriveJsonlWriter(
        out_jsonl,
        writer_id=args.writer_id if not args.allow_cross_writer_takeover else None,
        flush_every_rows=args.flush_every_rows,
        flush_every_sec=args.flush_every_sec,
        heartbeat_path=heartbeat_path,
        stage_name="p14_gemma4_concepts",
        initial_done_count=len(done_ids),
    ) as writer:
        if args.concept_backend == "vllm":
            with concurrent.futures.ThreadPoolExecutor(max_workers=max(1, args.workers)) as ex:
                futs = {
                    ex.submit(
                        vllm_chat_completion,
                        args.vllm_endpoint,
                        args.teacher_model,
                        [{"role": "user", "content": build_prompt(r)}],
                        temperature=0.2,
                        max_tokens=200,
                        enable_thinking=None,
                        timeout_sec=60.0,
                        retries=3,
                    ): r
                    for r in pending
                }
                for fut in concurrent.futures.as_completed(futs):
                    row = futs[fut]
                    try:
                        raw = fut.result()
                        parsed = _parse_gemma4_concept_json(
                            raw, int(row["id"]), row["lemma"], args.teacher_model
                        )
                        if parsed is not None:
                            writer.write_record(parsed)
                            ok += 1
                        else:
                            err += 1
                    except Exception:
                        err += 1
        else:
            import torch
            from transformers import AutoModelForCausalLM, AutoTokenizer

            tok = AutoTokenizer.from_pretrained(args.teacher_model)
            if tok.pad_token_id is None:
                tok.pad_token = tok.eos_token
            tok.padding_side = "left"
            model = AutoModelForCausalLM.from_pretrained(
                args.teacher_model, torch_dtype=torch.bfloat16, device_map="auto"
            )
            model.eval()
            bs = max(1, min(args.workers, 16))
            for i in range(0, len(pending), bs):
                chunk = pending[i : i + bs]
                prompts = [
                    tok.apply_chat_template(
                        [{"role": "user", "content": build_prompt(r)}],
                        tokenize=False,
                        add_generation_prompt=True,
                    )
                    for r in chunk
                ]
                enc = tok(prompts, return_tensors="pt", padding=True, truncation=True, max_length=512).to(
                    model.device
                )
                with torch.inference_mode():
                    outs = model.generate(**enc, max_new_tokens=180, do_sample=False)
                in_len = enc["input_ids"].shape[1]
                for row, out_ids in zip(chunk, outs):
                    raw = tok.decode(out_ids[in_len:], skip_special_tokens=True)
                    parsed = _parse_gemma4_concept_json(
                        raw, int(row["id"]), row["lemma"], args.teacher_model
                    )
                    if parsed is not None:
                        writer.write_record(parsed)
                        ok += 1
                    else:
                        err += 1

    print(f"[P14 gemma4_concepts DONE] ok={ok} err={err} -> {out_jsonl}")
    return {"already_done": len(done_ids), "ok": ok, "err": err, "output_jsonl": out_jsonl}


# ---------------------------------------------------------------------------
# EmbeddingGemma 2 Native Llama.cpp + HF Dense Projection Parity Helpers
# ---------------------------------------------------------------------------
def assert_valid_embed_dtype(dtype_name: str) -> str:
    low = (dtype_name or "").strip().lower()
    if low == "float16" or low == "fp16":
        raise ValueError("float16 is strictly forbidden for EmbeddingGemma 2 (causes NaN); use bfloat16 or float32.")
    if low not in ("bfloat16", "float32"):
        raise ValueError(f"Unsupported dtype={dtype_name!r}; expected bfloat16 or float32.")
    return low


def _find_free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


def encode_texts_llamacpp_gguf(
    texts: Sequence[str],
    gguf_path: str,
    llama_cpp_bin_dir: str,
    *,
    target_dim: int = DIM_256,
    batch_size: int = 128,
    threads: int = 8,
    ngl: int = 99,
    mode: str = "server",
    expected_gguf_sha256: Optional[str] = None,
) -> np.ndarray:
    """
    Encodes texts through native `llama.cpp` (`llama-server --embedding` or `llama-embedding`)
    using mean pooling + non-causal attention + `[:256]` truncation + FP64 L2 normalization,
    mirroring Android `llama_embed_jni.cpp`.
    """
    if not texts:
        return np.zeros((0, target_dim), dtype=np.float32)
    if not os.path.isfile(gguf_path):
        raise FileNotFoundError(f"GGUF file not found: {gguf_path}")
    if expected_gguf_sha256:
        actual = compute_sha256(gguf_path)
        exp = expected_gguf_sha256.lower()
        if not (actual == exp or actual.startswith(exp)):
            raise ValueError(f"GGUF sha256 mismatch: expected {exp}, got {actual}")

    if mode == "server":
        server_bin = os.path.join(llama_cpp_bin_dir, "llama-server")
        if not os.path.exists(server_bin) and os.path.exists(server_bin + ".exe"):
            server_bin += ".exe"
        port = _find_free_port()
        cmd = [
            server_bin,
            "-m",
            gguf_path,
            "--embedding",
            "--pooling",
            "mean",
            "-c",
            "8192",
            "-ub",
            "8192",
            "-b",
            "8192",
            "-ngl",
            str(ngl),
            "-t",
            str(threads),
            "--host",
            "127.0.0.1",
            "--port",
            str(port),
        ]
        tmp_log = tempfile.NamedTemporaryFile(prefix="llama_emb_", suffix=".log", delete=False)
        err_log_path = tmp_log.name
        tmp_log.close()
        err_writer = open(err_log_path, "wb")
        proc = subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=err_writer)
        try:
            health_url = f"http://127.0.0.1:{port}/health"
            deadline = time.time() + 120.0
            while time.time() < deadline:
                if proc.poll() is not None:
                    err_writer.flush()
                    try:
                        with open(err_log_path, "rb") as rf:
                            err_txt = rf.read().decode("utf-8", errors="ignore")
                    except OSError:
                        err_txt = ""
                    raise RuntimeError(f"llama-server exited early ({proc.returncode}): {err_txt[:600]}")
                try:
                    with urllib.request.urlopen(health_url, timeout=2.0) as r:
                        if r.status == 200:
                            break
                except Exception:
                    time.sleep(0.5)
            else:
                raise TimeoutError("Timed out waiting for llama-server --embedding /health")

            out_rows: List[np.ndarray] = []
            embed_url = f"http://127.0.0.1:{port}/embedding"
            sub_batch = min(max(1, int(batch_size)), 16)
            for i in range(0, len(texts), sub_batch):
                chunk = list(texts[i : i + sub_batch])
                req = urllib.request.Request(
                    embed_url,
                    data=json.dumps({"content": chunk}).encode("utf-8"),
                    headers={"Content-Type": "application/json"},
                    method="POST",
                )
                with urllib.request.urlopen(req, timeout=120.0) as resp:
                    body = json.loads(resp.read().decode("utf-8"))
                # llama-server returns either list of {index, embedding} or dict {embedding: ...}
                items = body if isinstance(body, list) else body.get("data", [body])
                if isinstance(items, list) and any(isinstance(it, dict) and "index" in it for it in items):
                    items = sorted(items, key=lambda it: int(it.get("index", 0)) if isinstance(it, dict) else 0)
                for item in items:
                    emb = item["embedding"]
                    if isinstance(emb[0], list):
                        emb = emb[0]
                    arr = np.asarray(emb[:target_dim], dtype=np.float64)
                    out_rows.append(l2_normalize_fp64(arr))
            return np.vstack(out_rows).astype(np.float32)
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=10)
            except Exception:
                proc.kill()
                try:
                    proc.wait(timeout=5)
                except Exception:
                    pass
            try:
                err_writer.close()
            except OSError:
                pass
            try:
                os.remove(err_log_path)
            except OSError:
                pass
    else:
        emb_bin = os.path.join(llama_cpp_bin_dir, "llama-embedding")
        if not os.path.exists(emb_bin) and os.path.exists(emb_bin + ".exe"):
            emb_bin += ".exe"
        out_rows = []
        for t in texts:
            out = subprocess.check_output(
                [
                    emb_bin,
                    "-m",
                    gguf_path,
                    "--pooling",
                    "mean",
                    "-c",
                    str(MAX_CONTEXT_TOKENS),
                    "-ub",
                    str(MAX_CONTEXT_TOKENS),
                    "-b",
                    str(MAX_CONTEXT_TOKENS),
                    "-ngl",
                    str(ngl),
                    "--embd-normalize",
                    "-1",
                    "--embd-output-format",
                    "json",
                    "-p",
                    t,
                ],
                text=True,
            )
            parsed = json.loads(out)
            vec = parsed["data"][0]["embedding"]
            out_rows.append(l2_normalize_fp64(np.asarray(vec[:target_dim], dtype=np.float64)))
        return np.vstack(out_rows).astype(np.float32)


def _find_embedding_projection_module(
    model: Any,
    in_dim: int,
    out_dim: int = DIM_768,
) -> Any:
    """Locates the Linear(512 -> 768) projection module across EmbeddingGemma2/PEFT/nested containers."""

    def _matches(mod: Any) -> bool:
        if mod is None or not callable(mod):
            return False
        w = getattr(mod, "weight", None)
        shape = getattr(w, "shape", None)
        if shape is not None and len(shape) == 2:
            return int(shape[0]) == int(out_dim) and int(shape[1]) == int(in_dim)
        return True

    containers: List[Any] = [model]
    base_m = getattr(model, "base_model", None)
    if base_m is not None:
        containers.append(base_m)
        if getattr(base_m, "model", None) is not None:
            containers.append(base_m.model)
    for owner in list(containers):
        for nested_attr in ("language_model", "text_model", "model"):
            sub = getattr(owner, nested_attr, None)
            if sub is not None and sub not in containers:
                containers.append(sub)

    for owner in containers:
        for attr in ("embedding_projection", "dense"):
            cand = getattr(owner, attr, None)
            if _matches(cand):
                return cand

    named_fn = getattr(model, "named_modules", None)
    if callable(named_fn):
        for name, mod in named_fn():
            if name == "embedding_projection" or name.endswith(".embedding_projection") or name == "dense" or name.endswith(".dense"):
                if _matches(mod):
                    return mod
    return None


def _extract_embeddinggemma2_projected_768(
    model: Any,
    input_ids: Any,
    attention_mask: Any,
) -> Any:
    """
    Runs EmbeddingGemma 2 text backbone -> mean pool -> 768d output.
    Handles:
      - SentenceTransformer/wrapper `.sentence_embedding` (768d)
      - Native `EmbeddingGemma2Model` where `forward()` already applies 512->768 `embedding_projection` per token
      - Unprojected sub-backbones (512d) by explicitly locating and applying `embedding_projection` (512->768).
    Explicitly fails if 512d hidden states lack the projection head so raw 512d slicing never happens.
    """
    out = model(input_ids=input_ids, attention_mask=attention_mask, return_dict=True)
    if hasattr(out, "sentence_embedding") and out.sentence_embedding is not None:
        emb_768 = out.sentence_embedding.float()
    else:
        hidden = out.last_hidden_state.float()
        mask = attention_mask.unsqueeze(-1).float()
        pooled = (hidden * mask).sum(dim=1) / mask.sum(dim=1).clamp(min=1e-6)
        pooled_dim = int(pooled.shape[-1])
        if pooled_dim == DIM_768:
            emb_768 = pooled
        else:
            proj = _find_embedding_projection_module(model, in_dim=pooled_dim, out_dim=DIM_768)
            if proj is None:
                raise RuntimeError(
                    f"Missing {pooled_dim}->{DIM_768} `embedding_projection` head on EmbeddingGemma2 model; "
                    "refusing to slice unprojected last_hidden_state!"
                )
            w_dtype = getattr(getattr(proj, "weight", None), "dtype", pooled.dtype)
            emb_768 = proj(pooled.to(w_dtype)).float()

    if int(emb_768.shape[-1]) != DIM_768:
        raise RuntimeError(
            f"Expected projected dimension {DIM_768} before 256d MRL truncation, got {emb_768.shape[-1]}"
        )
    return emb_768


def encode_texts_hf_embeddinggemma2(
    texts: Sequence[str],
    model_name_or_dir: str,
    *,
    dtype_name: str = "bfloat16",
    batch_size: int = 128,
    target_dim: int = DIM_256,
) -> np.ndarray:
    assert_valid_embed_dtype(dtype_name)
    if not texts:
        return np.zeros((0, target_dim), dtype=np.float32)
    import torch

    torch_dtype = torch.bfloat16 if dtype_name == "bfloat16" else torch.float32
    device = "cuda" if torch.cuda.is_available() else "cpu"

    # Prefer SentenceTransformer when available because Google distributes EmbeddingGemma 2
    # Dense projection/pooling modules in `modules.json` (`sentence-transformers>=6.1.0`).
    try:
        from sentence_transformers import SentenceTransformer

        try:
            st = SentenceTransformer(
                model_name_or_dir,
                device=device,
                trust_remote_code=True,
                model_kwargs={"dtype": torch_dtype},
            )
        except TypeError:
            st = SentenceTransformer(
                model_name_or_dir,
                device=device,
                trust_remote_code=True,
                model_kwargs={"torch_dtype": torch_dtype},
            )
        vecs_768 = st.encode(
            list(texts),
            batch_size=batch_size,
            normalize_embeddings=False,
            convert_to_numpy=True,
            show_progress_bar=False,
        )
        if vecs_768.shape[1] != DIM_768:
            raise RuntimeError(f"Expected 768d from SentenceTransformer Dense head, got {vecs_768.shape}")
        return l2_normalize_fp64(vecs_768[:, :target_dim])
    except (ImportError, OSError) as exc:
        print(
            f"[P14 EMBED WARN] SentenceTransformer load failed ({exc}); "
            "falling back to pure-text AutoModel + 768d projection"
        )
        from transformers import AutoModel, AutoTokenizer

        tok = AutoTokenizer.from_pretrained(model_name_or_dir, trust_remote_code=True)
        try:
            model = AutoModel.from_pretrained(
                model_name_or_dir, dtype=torch_dtype, trust_remote_code=True
            ).to(device)
        except TypeError:
            model = AutoModel.from_pretrained(
                model_name_or_dir, torch_dtype=torch_dtype, trust_remote_code=True
            ).to(device)
        model.eval()
        chunks: List[np.ndarray] = []
        for i in range(0, len(texts), batch_size):
            enc = tok(
                list(texts[i : i + batch_size]),
                padding=True,
                truncation=True,
                max_length=MAX_CONTEXT_TOKENS,
                return_tensors="pt",
            ).to(device)
            with torch.inference_mode():
                emb_768 = _extract_embeddinggemma2_projected_768(
                    model, enc["input_ids"], enc["attention_mask"]
                )
                sliced = l2_normalize_fp64(emb_768[:, :target_dim].cpu().numpy())
                chunks.append(sliced)
        return np.vstack(chunks).astype(np.float32)


def verify_python_gguf_parity(
    py_vecs: np.ndarray,
    gguf_vecs: np.ndarray,
    *,
    min_cosine: float = 0.999,
    label: str = "Python-vs-GGUF",
) -> Dict[str, float]:
    if py_vecs.shape != gguf_vecs.shape or py_vecs.shape[0] == 0:
        raise ValueError(f"{label} shape mismatch: py={py_vecs.shape} gguf={gguf_vecs.shape}")
    p = l2_normalize_fp64(py_vecs)
    g = l2_normalize_fp64(gguf_vecs)
    cosines = np.sum(p.astype(np.float64) * g.astype(np.float64), axis=1)
    min_cos = float(np.min(cosines))
    mean_cos = float(np.mean(cosines))
    stats = {"min_cosine": round(min_cos, 6), "mean_cosine": round(mean_cos, 6), "n": int(len(cosines))}
    if min_cos < min_cosine:
        raise RuntimeError(
            f"{label} parity gate FAILED: min_cosine={min_cos:.6f} < {min_cosine:.6f} (stats={stats})"
        )
    print(f"[P14 PARITY PASS] {label}: {json.dumps(stats)}")
    return stats


# ---------------------------------------------------------------------------
# Stage 3: build_pairs_and_blind (Harrier-27B Shards + Qwen3-Reranker-8B + Zero-Leak Blind)
# ---------------------------------------------------------------------------
def _default_harrier_encode_docs(
    texts: Sequence[str],
    model_name: str,
    batch_size: int = 64,
) -> np.ndarray:
    import torch
    from transformers import AutoModel, AutoTokenizer

    tok = AutoTokenizer.from_pretrained(model_name, trust_remote_code=True)
    if tok.pad_token_id is None:
        tok.pad_token = tok.eos_token
    model = AutoModel.from_pretrained(
        model_name, torch_dtype=torch.bfloat16, device_map="auto", trust_remote_code=True
    )
    model.eval()
    rows: List[np.ndarray] = []
    for i in range(0, len(texts), max(1, batch_size)):
        batch = list(texts[i : i + max(1, batch_size)])
        enc = tok(batch, padding=True, truncation=True, max_length=512, return_tensors="pt").to(model.device)
        with torch.inference_mode():
            out = model(**enc)
            mask = enc["attention_mask"].unsqueeze(-1).float()
            pooled = (out.last_hidden_state.float() * mask).sum(dim=1) / mask.sum(dim=1).clamp(min=1e-6)
            rows.append(l2_normalize_fp64(pooled.cpu().numpy()))
    return np.vstack(rows).astype(np.float32)


def _default_reranker_score(
    pairs: Sequence[Tuple[str, str]],
    model_name: str,
    batch_size: int = 32,
) -> List[float]:
    import torch
    from transformers import AutoModelForCausalLM, AutoModelForSequenceClassification, AutoTokenizer

    tok = AutoTokenizer.from_pretrained(model_name, trust_remote_code=True)
    if tok.pad_token_id is None:
        tok.pad_token = tok.eos_token

    # Qwen3-Reranker-8B uses yes/no causal scoring prompt; also handle seq-cls seamlessly
    try:
        model = AutoModelForCausalLM.from_pretrained(
            model_name, torch_dtype=torch.bfloat16, device_map="auto", trust_remote_code=True
        )
        model.eval()
        yes_id = tok.convert_tokens_to_ids("yes")
        no_id = tok.convert_tokens_to_ids("no")
        scores: List[float] = []
        for i in range(0, len(pairs), max(1, batch_size)):
            prompts = [
                f"<|im_start|>system\nJudge relevance of the Document to the Query. Answer only yes or no.<|im_end|>\n"
                f"<|im_start|>user\nQuery: {q}\nDocument: {d}<|im_end|>\n<|im_start|>assistant\n"
                for q, d in pairs[i : i + max(1, batch_size)]
            ]
            enc = tok(prompts, padding=True, truncation=True, max_length=512, return_tensors="pt").to(model.device)
            with torch.inference_mode():
                logits = model(**enc).logits[:, -1, :]
                probs = torch.softmax(torch.stack([logits[:, no_id], logits[:, yes_id]], dim=-1).float(), dim=-1)
                scores.extend(probs[:, 1].cpu().tolist())
        return scores
    except Exception:
        model = AutoModelForSequenceClassification.from_pretrained(
            model_name, torch_dtype=torch.bfloat16, device_map="auto", trust_remote_code=True
        )
        model.eval()
        scores = []
        for i in range(0, len(pairs), max(1, batch_size)):
            chunk = pairs[i : i + max(1, batch_size)]
            enc = tok(
                [q for q, _ in chunk],
                [d for _, d in chunk],
                padding=True,
                truncation=True,
                max_length=512,
                return_tensors="pt",
            ).to(model.device)
            with torch.inference_mode():
                logits = model(**enc).logits.squeeze(-1).float()
                scores.extend(torch.sigmoid(logits).cpu().tolist())
        return scores


def encode_harrier_corpus_sharded(
    entry_ids: Sequence[int],
    doc_texts: Sequence[str],
    shard_dir: str,
    model_name: str,
    *,
    shard_size: int = 2000,
    encoder_fn: Optional[Callable[[Sequence[str], str], np.ndarray]] = None,
) -> Tuple[np.ndarray, np.ndarray]:
    """
    Encodes full Danish corpus using `microsoft/harrier-oss-v1-27b` into Drive-resilient atomic
    `shard_XXXX.npz` files (`shard_size=2000` rows each with `.sha256` sidecars). Resumes cleanly
    by skipping verified shards.
    """
    os.makedirs(shard_dir, exist_ok=True)
    total = len(entry_ids)
    fn = encoder_fn or (lambda txts, m: _default_harrier_encode_docs(txts, m))
    all_ids: List[np.ndarray] = []
    all_vecs: List[np.ndarray] = []

    num_shards = (total + shard_size - 1) // shard_size
    for s_idx in range(num_shards):
        start = s_idx * shard_size
        end = min(total, start + shard_size)
        shard_path = os.path.join(shard_dir, f"shard_{s_idx:04d}.npz")
        expected_ids = np.asarray(entry_ids[start:end], dtype=np.int64)

        loaded = False
        if verify_artifact_sha256(shard_path):
            with np.load(shard_path) as data:
                if "entry_ids" in data and "embeddings" in data and np.array_equal(data["entry_ids"], expected_ids):
                    all_ids.append(data["entry_ids"].copy())
                    all_vecs.append(data["embeddings"].astype(np.float32))
                    loaded = True

        if not loaded:
            vecs = fn(doc_texts[start:end], model_name).astype(np.float32)
            save_npz_shard_atomic(shard_path, entry_ids=expected_ids, embeddings=vecs)
            all_ids.append(expected_ids)
            all_vecs.append(vecs)
            print(f"[P14 Harrier Shard] Saved shard_{s_idx:04d}.npz rows={len(expected_ids)}")

    return np.concatenate(all_ids, axis=0), np.vstack(all_vecs)


def _resolve_a100_concepts_read_path(args: argparse.Namespace) -> str:
    if getattr(args, "a100_concepts_jsonl", None):
        return args.a100_concepts_jsonl
    candidate = os.path.join(args.sync_root or ".", "a100_p14_da_en_concepts.jsonl")
    return candidate if os.path.exists(candidate) else ""


def stage_build_pairs_and_blind(
    args: argparse.Namespace,
    *,
    harrier_encoder_fn: Optional[Callable[[Sequence[str], str], np.ndarray]] = None,
    reranker_fn: Optional[Callable[[Sequence[Tuple[str, str]], str], List[float]]] = None,
) -> Dict[str, Any]:
    replay_ratio = float(args.replay_ratio)
    if replay_ratio < 0.40:
        raise ValueError(f"Trilingual replay_ratio must be >= 0.40, got {replay_ratio}")

    g4_map = load_jsonl_map(args.g4_concepts_jsonl)
    a100_map = load_jsonl_map(_resolve_a100_concepts_read_path(args))

    con = sqlite3.connect(f"file:{args.db_path}?mode=ro", uri=True)
    con.row_factory = sqlite3.Row
    rows = [
        dict(r)
        for r in con.execute(
            "SELECT id, lemma, pos, gender, zh_summary, en_summary, freq_rank FROM entries WHERE lang='da' ORDER BY id ASC"
        ).fetchall()
    ]
    con.close()
    if not rows:
        raise RuntimeError(f"No Danish entries found in {args.db_path}")

    by_lemma: Dict[str, List[Dict[str, Any]]] = {}
    by_id: Dict[int, Dict[str, Any]] = {}
    doc_texts: List[str] = []
    entry_ids: List[int] = []
    for r in rows:
        eid = int(r["id"])
        by_id[eid] = r
        by_lemma.setdefault((r["lemma"] or "").lower(), []).append(r)
        entry_ids.append(eid)
        doc_texts.append(
            build_concept_document_text(
                r["lemma"],
                r["pos"] or "",
                r["zh_summary"] or "",
                r["en_summary"] or "",
                g4_map.get(eid),
                a100_map.get(eid),
            )
        )

    id_to_idx = {eid: idx for idx, eid in enumerate(entry_ids)}

    # 1. Build deterministic blind evaluation set (strict zero-leak vs train pairs)
    blind_items: List[Dict[str, Any]] = []
    blind_query_norms: Set[str] = set()
    rng = random.Random(args.seed)

    def try_add_blind(query: str, expected_ids: List[int], slice_kind: str) -> None:
        qn = query.strip().lower()
        if not qn or qn in blind_query_norms or not expected_ids:
            return
        if len(blind_items) >= args.blind_size:
            return
        blind_query_norms.add(qn)
        blind_items.append(
            {
                "query_id": f"b_{len(blind_items):03d}",
                "query": query.strip(),
                "expected_entry_ids": expected_ids,
                "slice": slice_kind,
            }
        )

    # First prioritize survival cultural items (sundhedskort, MitID, Ungdomskort, etc.)
    for spec in MODERN_DANISH_SURVIVAL_ENTRIES:
        matches = by_lemma.get(spec["lemma"].lower(), [])
        if not matches:
            continue
        eids = [int(m["id"]) for m in matches]
        q_list = spec.get("blind_queries_zh", []) + spec.get("blind_queries_en", [])
        if q_list:
            try_add_blind(q_list[0], eids, "cultural")

    for lm, zh_q, en_q, _is_cult in EXTRA_CULTURAL_DB_BLIND_SEEDS:
        matches = by_lemma.get(lm.lower(), [])
        if matches:
            eids = [int(m["id"]) for m in matches]
            try_add_blind(zh_q, eids, "cultural")
            if len(blind_items) < int(args.blind_size * 0.65):
                try_add_blind(en_q, eids, "cultural")

    # Fill remaining blind slots (~40%) with general ZH/EN/DA retrieval queries from high-freq rows
    # reserving secondary synonymous phrases away from training set.
    sorted_by_freq = sorted(rows, key=lambda r: (int(r["freq_rank"] or 999999), int(r["id"])))
    for r in sorted_by_freq:
        if len(blind_items) >= args.blind_size:
            break
        eid = int(r["id"])
        # Use exact English summary or first ZH clause with context tag for blind trilingual eval
        en_s = (r["en_summary"] or "").split(";")[0].strip()
        zh_s = (r["zh_summary"] or "").split("；")[0].strip()
        if zh_s and f"丹麦语 {zh_s} 怎么说".lower() not in blind_query_norms:
            try_add_blind(f"丹麦语 {zh_s} 怎么说", [eid], "general_replay")
        if len(blind_items) < args.blind_size and en_s:
            try_add_blind(f"Danish word for {en_s}", [eid], "general_replay")

    blind_out = args.blind_eval_jsonl
    os.makedirs(os.path.dirname(os.path.abspath(blind_out)), exist_ok=True)
    atomic_write_bytes(
        blind_out,
        ("".join(json.dumps(x, ensure_ascii=False) + "\n" for x in blind_items)).encode("utf-8"),
        write_sha256=True,
    )

    # 2. Construct candidate positive training queries strictly outside blind_query_norms
    raw_pos_candidates: List[Dict[str, Any]] = []
    for r in rows:
        eid = int(r["id"])
        lemma = r["lemma"]
        g4_r = g4_map.get(eid) or {}
        a100_r = a100_map.get(eid) or {}
        idx = id_to_idx[eid]
        pos_doc = doc_texts[idx]

        # Colloquial / scenario queries (track cultural)
        cultural_qs: List[str] = []
        cultural_qs.extend(g4_r.get("zh_colloquial", []))
        cultural_qs.extend(g4_r.get("scenarios", []))
        cultural_qs.extend(a100_r.get("en_colloquial", []))
        cultural_qs.extend(a100_r.get("da_cultural", []))
        # General replay queries (ZH gloss clauses, EN gloss clauses, Danish headword)
        replay_qs: List[str] = []
        for cl in re.split(r"[；;]+", r["zh_summary"] or ""):
            if cl.strip():
                replay_qs.append(cl.strip())
        for cl in re.split(r"[;,]+", r["en_summary"] or ""):
            if cl.strip():
                replay_qs.append(cl.strip())
        replay_qs.append(lemma)

        for q in cultural_qs:
            qn = q.strip().lower()
            if qn and qn not in blind_query_norms:
                raw_pos_candidates.append(
                    {"entry_id": eid, "lemma": lemma, "query": q.strip(), "positive_doc": pos_doc, "is_replay": False}
                )
        for q in replay_qs[:2]:
            qn = q.strip().lower()
            if qn and qn not in blind_query_norms:
                raw_pos_candidates.append(
                    {"entry_id": eid, "lemma": lemma, "query": q.strip(), "positive_doc": pos_doc, "is_replay": True}
                )

    cultural_pool = [c for c in raw_pos_candidates if not c["is_replay"]]
    replay_pool = [c for c in raw_pos_candidates if c["is_replay"]]
    if not replay_pool:
        raise RuntimeError("No general trilingual replay candidates available")

    # Enforce >= replay_ratio general trilingual replay in final mix
    if cultural_pool:
        max_cultural = min(len(cultural_pool), args.max_train_pairs)
        target_replay = max(
            int(np.ceil(max_cultural * replay_ratio / max(1e-6, 1.0 - replay_ratio))),
            1,
        )
        if target_replay > len(replay_pool):
            # Cap cultural count so true replay ratio stays strictly >= replay_ratio without heavy dupes
            max_cultural = int(len(replay_pool) * (1.0 - replay_ratio) / replay_ratio)
            cultural_pool = cultural_pool[: max(1, max_cultural)]
            target_replay = len(replay_pool)
        selected_pairs = cultural_pool + rng.sample(replay_pool, min(target_replay, len(replay_pool)))
    else:
        selected_pairs = replay_pool[: args.max_train_pairs]

    if args.max_train_pairs > 0 and len(selected_pairs) > args.max_train_pairs:
        n_rep = int(np.ceil(args.max_train_pairs * replay_ratio))
        n_cult = args.max_train_pairs - n_rep
        c_sel = rng.sample(cultural_pool, min(n_cult, len(cultural_pool)))
        r_sel = rng.sample(replay_pool, min(args.max_train_pairs - len(c_sel), len(replay_pool)))
        selected_pairs = c_sel + r_sel

    rng.shuffle(selected_pairs)

    # 3. Sharded Harrier-27B corpus encoding + hard-negative mining
    train_pairs_target = resolve_sync_path(
        args.sync_root,
        args.train_pairs_jsonl,
        args.writer_id,
        "p14_train_pairs.jsonl",
        enforce_isolation=not args.allow_cross_writer_takeover,
    )
    shard_dir = args.harrier_shard_dir or os.path.join(
        os.path.dirname(os.path.abspath(train_pairs_target)), "a100_p14_harrier_shards"
    )
    corpus_ids, corpus_vecs = encode_harrier_corpus_sharded(
        entry_ids,
        doc_texts,
        shard_dir,
        args.harrier_model,
        shard_size=args.harrier_shard_size,
        encoder_fn=harrier_encoder_fn,
    )

    h_fn = harrier_encoder_fn or (lambda txts, m: _default_harrier_encode_docs(txts, m))
    r_fn = reranker_fn or (lambda pairs, m: _default_reranker_score(pairs, m))

    unique_queries = list(dict.fromkeys(p["query"] for p in selected_pairs))
    q_vecs = h_fn([f"Instruct: Retrieve relevant Danish dictionary entries\nQuery: {q}" for q in unique_queries], args.harrier_model)
    q_vec_map = {q: q_vecs[i] for i, q in enumerate(unique_queries)}

    top_k_neg = max(1, args.hard_neg_k)
    rerank_inputs: List[Tuple[str, str]] = []
    mined_records: List[Dict[str, Any]] = []

    for item in selected_pairs:
        eid = item["entry_id"]
        q = item["query"]
        qv = q_vec_map[q]
        sims = corpus_vecs @ qv
        # Exclude positive entry_id
        sims[id_to_idx[eid]] = -1e9
        neg_idxs = np.argsort(-sims)[:top_k_neg]
        hard_neg_docs = [doc_texts[int(ni)] for ni in neg_idxs]
        hard_neg_lemmas = [rows[int(ni)]["lemma"] for ni in neg_idxs]
        hard_neg_ids = [int(corpus_ids[int(ni)]) for ni in neg_idxs]

        # Queue (q, pos_doc) + (q, primary_hard_neg_doc) for Qwen3-Reranker-8B soft scores
        rerank_inputs.append((q, item["positive_doc"]))
        rerank_inputs.append((q, hard_neg_docs[0]))

        mined_records.append(
            {
                "entry_id": eid,
                "lemma": item["lemma"],
                "query": q,
                "positive_doc": item["positive_doc"],
                "hard_neg_lemma": hard_neg_lemmas[0],
                "hard_negative_doc": hard_neg_docs[0],
                "hard_neg_entry_ids": hard_neg_ids,
                "hard_negative_docs": hard_neg_docs,
                "is_replay": item["is_replay"],
            }
        )

    rerank_scores = r_fn(rerank_inputs, args.reranker_model) if rerank_inputs else []
    out_pairs_path = train_pairs_target
    os.makedirs(os.path.dirname(os.path.abspath(out_pairs_path)), exist_ok=True)
    # Remove any prior train pairs before atomic regeneration (deterministic artifact)
    buf_lines: List[str] = []
    for idx, rec in enumerate(mined_records):
        pos_score = float(rerank_scores[2 * idx]) if 2 * idx < len(rerank_scores) else 0.9
        neg_score = float(rerank_scores[2 * idx + 1]) if (2 * idx + 1) < len(rerank_scores) else 0.2
        rec["teacher_pos_score"] = round(pos_score, 6)
        rec["teacher_neg_score"] = round(neg_score, 6)
        rec["teacher_margin"] = round(pos_score - neg_score, 6)
        # Double-check zero blind leakage
        assert rec["query"].strip().lower() not in blind_query_norms
        buf_lines.append(json.dumps(rec, ensure_ascii=False) + "\n")

    atomic_write_bytes(out_pairs_path, ("".join(buf_lines)).encode("utf-8"), write_sha256=True)
    actual_replay_ratio = sum(1 for r in mined_records if r["is_replay"]) / max(1, len(mined_records))
    summary = {
        "blind_count": len(blind_items),
        "train_pairs": len(mined_records),
        "actual_replay_ratio": round(actual_replay_ratio, 4),
        "blind_eval_jsonl": blind_out,
        "train_pairs_jsonl": out_pairs_path,
        "harrier_shards_dir": shard_dir,
    }
    print("[P14 build_pairs_and_blind]", json.dumps(summary, ensure_ascii=False))
    return summary


# ---------------------------------------------------------------------------
# Stage 4: build_baseline_b1 (Native GGUF + HF Projection Parity >= 0.999 + DKEM)
# ---------------------------------------------------------------------------
def stage_build_baseline_b1(
    args: argparse.Namespace,
    *,
    gguf_encoder_fn: Optional[Callable[[Sequence[str], str], np.ndarray]] = None,
    py_encoder_fn: Optional[Callable[[Sequence[str], str], np.ndarray]] = None,
) -> Dict[str, Any]:
    assert_valid_embed_dtype(args.dtype)

    if not args.force and verify_artifact_sha256(args.output_emb):
        ids_check, _ = read_dkem_v1(args.output_emb, verify_crc32=True)
        print(f"[P14 B1 SKIP] Verified existing {args.output_emb} count={len(ids_check)}")
        return {"skipped": True, "path": args.output_emb, "count": int(len(ids_check))}

    g4_map = load_jsonl_map(args.g4_concepts_jsonl)
    a100_map = load_jsonl_map(_resolve_a100_concepts_read_path(args))

    con = sqlite3.connect(f"file:{args.db_path}?mode=ro", uri=True)
    con.row_factory = sqlite3.Row
    rows = con.execute(
        "SELECT id, lemma, pos, zh_summary, en_summary FROM entries WHERE lang='da' ORDER BY id ASC"
    ).fetchall()
    con.close()

    entry_ids = [int(r["id"]) for r in rows]
    docs = [
        format_gemma_doc(
            r["lemma"],
            build_concept_document_text(
                r["lemma"],
                r["pos"] or "",
                r["zh_summary"] or "",
                r["en_summary"] or "",
                g4_map.get(int(r["id"])),
                a100_map.get(int(r["id"])),
            ),
        )
        for r in rows
    ]

    use_gguf = bool(args.gguf_path or gguf_encoder_fn is not None)
    use_py = bool(args.embed_model and (not args.skip_py_parity or not use_gguf or py_encoder_fn is not None))

    def run_gguf(txts: Sequence[str]) -> np.ndarray:
        if gguf_encoder_fn is not None:
            return gguf_encoder_fn(txts, args.gguf_path or "")
        return encode_texts_llamacpp_gguf(
            txts,
            args.gguf_path,
            args.llama_cpp_bin_dir,
            batch_size=args.batch_size,
            mode=args.llamacpp_mode,
            expected_gguf_sha256=args.expected_gguf_sha256 or None,
        )

    def run_py(txts: Sequence[str]) -> np.ndarray:
        if py_encoder_fn is not None:
            return py_encoder_fn(txts, args.embed_model)
        return encode_texts_hf_embeddinggemma2(
            txts, args.embed_model, dtype_name=args.dtype, batch_size=args.batch_size
        )

    parity_stats: Optional[Dict[str, float]] = None
    if use_gguf and (not args.skip_py_parity or py_encoder_fn is not None):
        n_sample = min(len(docs), max(1, args.parity_sample_size))
        sample_docs = docs[:n_sample]
        py_sample = run_py(sample_docs)
        gguf_sample = run_gguf(sample_docs)
        parity_stats = verify_python_gguf_parity(
            py_sample,
            gguf_sample,
            min_cosine=args.min_parity_cosine,
            label="B1_HF_vs_GGUF",
        )

    if use_gguf:
        mat = run_gguf(docs)
    else:
        mat = run_py(docs)

    assert len(entry_ids) == mat.shape[0], "Mismatch between DB entry_ids and encoded matrix rows"
    meta = pack_dkem_v1(entry_ids, mat, args.output_emb, model_tag=args.model_tag)
    if parity_stats:
        meta["parity"] = parity_stats
    print("[P14 B1 BASELINE DKEM]", json.dumps(meta, ensure_ascii=False))
    return meta


# ---------------------------------------------------------------------------
# Stage 5: train_lora_b2 (Frozen `embedding_projection` + MarginMSE + 100-Step Drive Ckpt + GGUF Export)
# ---------------------------------------------------------------------------
def compute_mrl_infonce_and_margin_mse_numpy(
    q_256: np.ndarray,
    p_256: np.ndarray,
    n_256: np.ndarray,
    teacher_margins: np.ndarray,
    *,
    temperature: float = 0.05,
    lambda_margin: float = 1.0,
) -> Dict[str, float]:
    """Pure NumPy reference computation of 256d InfoNCE + MarginMSE loss for CPU verification."""
    qn = l2_normalize_fp64(q_256).astype(np.float64)
    pn = l2_normalize_fp64(p_256).astype(np.float64)
    nn_ = l2_normalize_fp64(n_256).astype(np.float64)
    cands = np.concatenate([pn, nn_], axis=0)
    logits = (qn @ cands.T) / temperature
    logits -= np.max(logits, axis=1, keepdims=True)
    log_probs = logits - np.log(np.sum(np.exp(logits), axis=1, keepdims=True))
    infonce = float(-np.mean([log_probs[i, i] for i in range(len(qn))]))
    pos_cos = np.sum(qn * pn, axis=1)
    neg_cos = np.sum(qn * nn_, axis=1)
    margin_mse = float(np.mean(((pos_cos - neg_cos) - teacher_margins.astype(np.float64)) ** 2))
    return {
        "infonce_256": infonce,
        "margin_mse": margin_mse,
        "total_loss": infonce + lambda_margin * margin_mse,
    }


def _export_and_quantize_b2_gguf(
    merged_dir: str,
    gguf_out_path: str,
    llama_cpp_bin_dir: str,
    *,
    force: bool = False,
) -> str:
    if not force and verify_artifact_sha256(gguf_out_path):
        print(f"[P14 B2 GGUF SKIP] Verified existing {gguf_out_path}")
        return gguf_out_path

    os.makedirs(os.path.dirname(os.path.abspath(gguf_out_path)), exist_ok=True)
    convert_script = os.path.join(llama_cpp_bin_dir, "convert_hf_to_gguf.py")
    if not os.path.exists(convert_script):
        convert_script = os.path.join(os.path.dirname(os.path.dirname(llama_cpp_bin_dir)), "convert_hf_to_gguf.py")
    quant_bin = os.path.join(llama_cpp_bin_dir, "llama-quantize")
    if not os.path.exists(quant_bin) and os.path.exists(quant_bin + ".exe"):
        quant_bin += ".exe"

    f16_tmp = gguf_out_path + ".f16.part"
    q8_part = gguf_out_path + ".part"
    subprocess.run(
        [sys.executable, convert_script, merged_dir, "--outfile", f16_tmp, "--outtype", "f16"],
        check=True,
    )
    subprocess.run([quant_bin, f16_tmp, q8_part, "Q8_0"], check=True)
    if os.path.exists(f16_tmp):
        os.remove(f16_tmp)
    with open(q8_part, "r+b") as rwf:
        rwf.flush()
        os.fsync(rwf.fileno())
    os.replace(q8_part, gguf_out_path)
    write_sha256_sidecar(gguf_out_path)
    return gguf_out_path


def _copy_or_write_st_pooling_metadata(source_model_or_dir: str, out_dir: str) -> None:
    """
    Ensures merged B2 HF output directory preserves/writes SentenceTransformer `modules.json` and
    `1_Pooling/config.json` (`pooling_mode_mean_tokens=true`) so `convert_hf_to_gguf.py` records
    MEAN pooling in the exported GGUF metadata.
    """
    os.makedirs(out_dir, exist_ok=True)
    src_dir: Optional[str] = (
        source_model_or_dir if source_model_or_dir and os.path.isdir(source_model_or_dir) else None
    )
    if src_dir is None and source_model_or_dir:
        try:
            from huggingface_hub import snapshot_download  # type: ignore

            cand_dir = snapshot_download(source_model_or_dir, local_files_only=True)
            if cand_dir and os.path.isdir(cand_dir):
                src_dir = cand_dir
        except Exception:
            src_dir = None

    if src_dir:
        weight_suffixes = (
            ".safetensors",
            ".bin",
            ".pt",
            ".pth",
            ".ckpt",
            ".gguf",
            ".onnx",
            ".msgpack",
            ".h5",
            ".ot",
            ".tar",
            ".gz",
            ".zip",
            ".index.json",
        )
        allowed_meta_suffixes = (
            ".json",
            ".jinja",
            ".txt",
            ".model",
            ".vocab",
            ".bpe",
            ".tiktoken",
            ".py",
        )
        for fname in sorted(os.listdir(src_dir)):
            sf = os.path.join(src_dir, fname)
            if not os.path.isfile(sf):
                continue
            lower = fname.lower()
            if fname.startswith(".") or lower.endswith(".md") or lower in {"license", "license.txt", "notice"}:
                continue
            if lower.endswith(weight_suffixes) or "safetensors" in lower:
                continue
            if not lower.endswith(allowed_meta_suffixes):
                continue
            dst = os.path.join(out_dir, fname)
            if not os.path.exists(dst):
                shutil.copy2(sf, dst)

    if src_dir and os.path.isfile(os.path.join(src_dir, "modules.json")):
        for fname in ("modules.json", "config_sentence_transformers.json", "sentence_bert_config.json"):
            sf = os.path.join(src_dir, fname)
            if os.path.isfile(sf):
                shutil.copy2(sf, os.path.join(out_dir, fname))
        try:
            with open(os.path.join(src_dir, "modules.json"), "r", encoding="utf-8") as rf:
                mods = json.load(rf)
            if isinstance(mods, list):
                for mod in mods:
                    if not isinstance(mod, dict):
                        continue
                    rel = str(mod.get("path") or "").strip().strip("/\\")
                    if not rel or os.path.isabs(rel) or ".." in rel.split("/") or ".." in rel.split("\\"):
                        continue
                    sub_src = os.path.join(src_dir, rel)
                    sub_dst = os.path.join(out_dir, rel)
                    if os.path.isdir(sub_src):
                        shutil.copytree(sub_src, sub_dst, dirs_exist_ok=True)
        except Exception:
            pass

    if not os.path.isfile(os.path.join(out_dir, "modules.json")):
        modules_payload = [
            {"idx": 0, "name": "0", "path": "", "type": "sentence_transformers.models.Transformer"},
            {"idx": 1, "name": "1", "path": "1_Pooling", "type": "sentence_transformers.models.Pooling"},
        ]
        atomic_write_json(os.path.join(out_dir, "modules.json"), modules_payload, write_sha256=False)
        pooling_dir = os.path.join(out_dir, "1_Pooling")
        os.makedirs(pooling_dir, exist_ok=True)
        atomic_write_json(
            os.path.join(pooling_dir, "config.json"),
            {
                "word_embedding_dimension": DIM_768,
                "pooling_mode_cls_token": False,
                "pooling_mode_mean_tokens": True,
                "pooling_mode_max_tokens": False,
                "pooling_mode_mean_sqrt_len_tokens": False,
            },
            write_sha256=False,
        )


def stage_train_lora_b2(
    args: argparse.Namespace,
    *,
    b2_trainer_fn: Optional[Callable[[argparse.Namespace, List[Dict[str, Any]], Optional[str]], Dict[str, Any]]] = None,
    gguf_exporter_fn: Optional[Callable[[str, str], str]] = None,
    py_encoder_fn: Optional[Callable[[Sequence[str], str], np.ndarray]] = None,
    gguf_encoder_fn: Optional[Callable[[Sequence[str], str], np.ndarray]] = None,
) -> Dict[str, Any]:
    assert_valid_embed_dtype(args.dtype)
    if float(args.replay_ratio) < 0.40:
        raise ValueError(f"General trilingual replay_ratio must be >= 0.40, got {args.replay_ratio}")

    b2_gguf_path = args.candidate_gguf or os.path.join(
        os.path.dirname(os.path.abspath(args.candidate_emb)), "embeddinggemma-2-DKApp-P14-B2-Q8_0.gguf"
    )
    if not args.force and verify_artifact_sha256(args.candidate_emb) and verify_artifact_sha256(b2_gguf_path):
        ids_check, _ = read_dkem_v1(args.candidate_emb, verify_crc32=True)
        print(f"[P14 B2 SKIP] Verified existing B2 GGUF & DKEM ({len(ids_check)} rows) -> {args.candidate_emb}")
        return {
            "skipped": True,
            "b2_gguf": b2_gguf_path,
            "candidate_emb": {"path": args.candidate_emb, "count": int(len(ids_check))},
        }

    train_pairs_path = resolve_sync_path(
        args.sync_root,
        args.train_pairs_jsonl,
        args.writer_id,
        "p14_train_pairs.jsonl",
        enforce_isolation=not args.allow_cross_writer_takeover,
    )
    pairs, _ = load_resumable_jsonl(train_pairs_path, repair_primary=False)
    if not pairs:
        raise ValueError(f"Empty training pairs: {train_pairs_path}")

    # Verify dataset respects replay_ratio floor when `is_replay` flag is present
    if any("is_replay" in p for p in pairs):
        actual_replay = sum(1 for p in pairs if p.get("is_replay")) / len(pairs)
        if actual_replay + 1e-6 < float(args.replay_ratio):
            raise ValueError(
                f"Training pairs actual replay={actual_replay:.3f} < required replay_ratio={args.replay_ratio:.3f}"
            )

    ckpt_dir = args.checkpoint_dir or os.path.join(args.lora_out_dir, "checkpoints")
    os.makedirs(ckpt_dir, exist_ok=True)
    resume_ckpt = find_latest_hf_checkpoint(ckpt_dir)

    has_merged_hf = (
        os.path.isdir(args.lora_out_dir)
        and os.path.isfile(os.path.join(args.lora_out_dir, "config.json"))
        and any(fn.endswith((".safetensors", ".bin")) for fn in os.listdir(args.lora_out_dir))
    )

    if b2_trainer_fn is not None:
        train_stats = b2_trainer_fn(args, pairs, resume_ckpt)
    elif not args.force and verify_artifact_sha256(b2_gguf_path) and has_merged_hf:
        _copy_or_write_st_pooling_metadata(args.embed_model, args.lora_out_dir)
        print(
            "[P14 B2 RESUME-POSTMERGE] Verified B2 GGUF & merged HF dir exist; "
            "backfilled metadata and resuming parity/DKEM export."
        )
        train_stats = {"skipped_trainer": True, "resumed_from_verified_gguf": True}
    else:
        import torch
        from peft import LoraConfig, PeftModel, TaskType, get_peft_model
        from transformers import AutoModel, AutoTokenizer

        torch_dtype = torch.bfloat16 if args.dtype == "bfloat16" else torch.float32
        tok = AutoTokenizer.from_pretrained(args.embed_model, trust_remote_code=True)
        try:
            base = AutoModel.from_pretrained(
                args.embed_model, dtype=torch_dtype, device_map="cuda", trust_remote_code=True
            )
        except TypeError:
            base = AutoModel.from_pretrained(
                args.embed_model, torch_dtype=torch_dtype, device_map="cuda", trust_remote_code=True
            )

        # Strictly freeze Dense `embedding_projection` head and vision/audio towers
        freeze_tokens = (
            "embedding_projection",
            "dense",
            "vision_tower",
            "audio_tower",
            "embed_vision",
            "embed_audio",
            "multi_modal_projector",
        )
        frozen_proj_params = 0
        for name, param in base.named_parameters():
            nl = name.lower()
            if any(ft in nl for ft in freeze_tokens):
                param.requires_grad = False
                if "embedding_projection" in nl or "dense" in nl:
                    frozen_proj_params += param.numel()
        if frozen_proj_params == 0 and hasattr(base, "embedding_projection"):
            for param in base.embedding_projection.parameters():
                param.requires_grad = False
                frozen_proj_params += param.numel()

        if resume_ckpt and os.path.exists(os.path.join(resume_ckpt, "adapter_config.json")):
            model = PeftModel.from_pretrained(base, resume_ckpt, is_trainable=True)
        else:
            lora_kw: Dict[str, Any] = dict(
                task_type=TaskType.FEATURE_EXTRACTION,
                r=16,
                lora_alpha=32,
                lora_dropout=0.05,
                target_modules=["q_proj", "k_proj", "v_proj", "o_proj"],
            )
            exclude_pat = (
                r".*(vision_tower|audio_tower|embed_vision|embed_audio|"
                r"multi_modal_projector|embedding_projection).*"
            )
            try:
                lora_cfg = LoraConfig(**lora_kw, exclude_modules=exclude_pat)
            except TypeError:
                lora_cfg = LoraConfig(**lora_kw)
            model = get_peft_model(base, lora_cfg)

        for name, param in model.named_parameters():
            nl = name.lower()
            if any(ft in nl for ft in freeze_tokens) and param.requires_grad:
                raise AssertionError(f"Frozen projection/multimodal parameter MUST stay frozen, found trainable: {name}")

        trainable_params = [p for p in model.parameters() if p.requires_grad]
        opt = torch.optim.AdamW(trainable_params, lr=args.lr, weight_decay=0.01)

        start_step = 0
        if resume_ckpt and os.path.exists(os.path.join(resume_ckpt, "trainer_state.json")):
            with open(os.path.join(resume_ckpt, "trainer_state.json"), "r", encoding="utf-8") as rf:
                start_step = int(json.load(rf).get("global_step", 0))
            opt_pt = os.path.join(resume_ckpt, "optimizer.pt")
            if os.path.exists(opt_pt):
                opt.load_state_dict(torch.load(opt_pt, map_location="cuda"))
            print(f"[P14 B2 RESUME] Resumed from {resume_ckpt} at global_step={start_step}")

        def encode_768_and_256(texts: List[str]) -> Tuple[torch.Tensor, torch.Tensor]:
            enc = tok(
                texts, padding=True, truncation=True, max_length=MAX_CONTEXT_TOKENS, return_tensors="pt"
            ).to("cuda")
            emb_768 = _extract_embeddinggemma2_projected_768(
                model, enc["input_ids"], enc["attention_mask"]
            )
            v768 = torch.nn.functional.normalize(emb_768, p=2, dim=1)
            v256 = torch.nn.functional.normalize(emb_768[:, :DIM_256], p=2, dim=1)
            return v256, v768

        def save_step_checkpoint(g_step: int) -> None:
            tmp_dir = os.path.join(ckpt_dir, f"checkpoint-{g_step}.part")
            final_dir = os.path.join(ckpt_dir, f"checkpoint-{g_step}")
            if os.path.exists(tmp_dir):
                shutil.rmtree(tmp_dir, ignore_errors=True)
            os.makedirs(tmp_dir, exist_ok=True)
            model.save_pretrained(tmp_dir)
            torch.save(opt.state_dict(), os.path.join(tmp_dir, "optimizer.pt"))
            atomic_write_json(
                os.path.join(tmp_dir, "trainer_state.json"),
                {"global_step": g_step, "epochs": args.epochs},
            )
            if os.path.exists(final_dir):
                shutil.rmtree(final_dir, ignore_errors=True)
            os.replace(tmp_dir, final_dir)
            # Enforce save_total_limit (keep newest N checkpoints)
            ckpts = sorted(
                [
                    (int(m.group(1)), os.path.join(ckpt_dir, name))
                    for name in os.listdir(ckpt_dir)
                    for m in [re.fullmatch(r"checkpoint-(\d+)", name)]
                    if m
                ],
                key=lambda x: x[0],
            )
            for _step, old_path in ckpts[: max(0, len(ckpts) - max(1, args.save_total_limit))]:
                shutil.rmtree(old_path, ignore_errors=True)

        model.train()
        temp = 0.05
        step = 0
        last_loss = 0.0
        for epoch in range(args.epochs):
            for i in range(0, len(pairs), args.train_batch_size):
                step += 1
                if step <= start_step:
                    continue
                batch = pairs[i : i + args.train_batch_size]
                qs = [format_gemma_query(x["query"]) for x in batch]
                ps = [format_gemma_doc(x["lemma"], x["positive_doc"]) for x in batch]
                ns = [
                    format_gemma_doc(x.get("hard_neg_lemma", ""), x.get("hard_negative_doc", ""))
                    for x in batch
                    if x.get("hard_negative_doc")
                ]

                qv_256, qv_768 = encode_768_and_256(qs)
                pv_256, pv_768 = encode_768_and_256(ps)
                if ns:
                    nv_256, nv_768 = encode_768_and_256(ns)
                    cand_256 = torch.cat([pv_256, nv_256], dim=0)
                    cand_768 = torch.cat([pv_768, nv_768], dim=0)
                else:
                    cand_256, cand_768 = pv_256, pv_768

                labels = torch.arange(len(batch), device=qv_256.device)
                loss_256 = torch.nn.functional.cross_entropy((qv_256 @ cand_256.T) / temp, labels)
                loss_768 = torch.nn.functional.cross_entropy((qv_768 @ cand_768.T) / temp, labels)

                # MarginMSE soft-label distillation against Harrier/Qwen3-Reranker margins
                loss_margin = torch.tensor(0.0, device=qv_256.device)
                margin_pairs = [idx for idx, x in enumerate(batch) if x.get("hard_negative_doc") and "teacher_margin" in x]
                if margin_pairs and ns:
                    q_m = qv_256[margin_pairs]
                    p_m = pv_256[margin_pairs]
                    # Map each batch element with hard_negative_doc to its slice in nv_256
                    neg_row_map: Dict[int, int] = {}
                    n_cursor = 0
                    for idx, x in enumerate(batch):
                        if x.get("hard_negative_doc"):
                            neg_row_map[idx] = n_cursor
                            n_cursor += 1
                    n_m = torch.stack([nv_256[neg_row_map[idx]] for idx in margin_pairs], dim=0)
                    pred_margin = (q_m * p_m).sum(dim=-1) - (q_m * n_m).sum(dim=-1)
                    tgt_margin = torch.tensor(
                        [float(batch[idx]["teacher_margin"]) for idx in margin_pairs],
                        dtype=torch.float32,
                        device=qv_256.device,
                    )
                    loss_margin = torch.nn.functional.mse_loss(pred_margin, tgt_margin)

                loss = loss_256 + 0.25 * loss_768 + float(args.lambda_margin) * loss_margin
                opt.zero_grad()
                loss.backward()
                torch.nn.utils.clip_grad_norm_(trainable_params, 1.0)
                opt.step()
                last_loss = float(loss.item())

                if step % args.save_steps == 0:
                    save_step_checkpoint(step)
                    print(f"[P14 B2 CKPT] Saved checkpoint-{step} (loss={last_loss:.4f})")

        os.makedirs(args.lora_out_dir, exist_ok=True)
        merged = model.merge_and_unload()
        merged.save_pretrained(args.lora_out_dir)
        tok.save_pretrained(args.lora_out_dir)
        _copy_or_write_st_pooling_metadata(args.embed_model, args.lora_out_dir)
        train_stats = {"final_step": step, "last_loss": last_loss, "frozen_proj_params": frozen_proj_params}

    # Post-training full closed loop: Export B2 GGUF Q8_0 -> Parity >= 0.999 -> Re-encode candidate `.emb`
    if gguf_exporter_fn is not None:
        gguf_exporter_fn(args.lora_out_dir, b2_gguf_path)
    elif args.llama_cpp_bin_dir:
        _export_and_quantize_b2_gguf(
            args.lora_out_dir, b2_gguf_path, args.llama_cpp_bin_dir, force=args.force
        )

    g4_map = load_jsonl_map(args.g4_concepts_jsonl)
    a100_map = load_jsonl_map(_resolve_a100_concepts_read_path(args))
    con = sqlite3.connect(f"file:{args.db_path}?mode=ro", uri=True)
    con.row_factory = sqlite3.Row
    rows = con.execute(
        "SELECT id, lemma, pos, zh_summary, en_summary FROM entries WHERE lang='da' ORDER BY id ASC"
    ).fetchall()
    con.close()
    entry_ids = [int(r["id"]) for r in rows]
    docs = [
        format_gemma_doc(
            r["lemma"],
            build_concept_document_text(
                r["lemma"],
                r["pos"] or "",
                r["zh_summary"] or "",
                r["en_summary"] or "",
                g4_map.get(int(r["id"])),
                a100_map.get(int(r["id"])),
            ),
        )
        for r in rows
    ]

    def run_b2_py(txts: Sequence[str]) -> np.ndarray:
        if py_encoder_fn is not None:
            return py_encoder_fn(txts, args.lora_out_dir)
        return encode_texts_hf_embeddinggemma2(
            txts, args.lora_out_dir, dtype_name=args.dtype, batch_size=args.batch_size
        )

    def run_b2_gguf(txts: Sequence[str]) -> np.ndarray:
        if gguf_encoder_fn is not None:
            return gguf_encoder_fn(txts, b2_gguf_path)
        return encode_texts_llamacpp_gguf(
            txts,
            b2_gguf_path,
            args.llama_cpp_bin_dir,
            batch_size=args.batch_size,
            mode=args.llamacpp_mode,
        )

    parity_stats = None
    if os.path.exists(b2_gguf_path) or gguf_encoder_fn is not None:
        if not args.skip_py_parity or (py_encoder_fn is not None and gguf_encoder_fn is not None):
            n_sample = min(len(docs), max(1, args.parity_sample_size))
            parity_stats = verify_python_gguf_parity(
                run_b2_py(docs[:n_sample]),
                run_b2_gguf(docs[:n_sample]),
                min_cosine=args.min_parity_cosine,
                label="B2_MergedHF_vs_GGUF",
            )
        b2_mat = run_b2_gguf(docs)
    else:
        b2_mat = run_b2_py(docs)

    emb_meta = pack_dkem_v1(entry_ids, b2_mat, args.candidate_emb, model_tag="emb-gemma2-270m-p14-b2")
    out_summary = {
        "train": train_stats,
        "b2_gguf": b2_gguf_path,
        "parity": parity_stats,
        "candidate_emb": emb_meta,
    }
    print("[P14 B2 COMPLETE]", json.dumps(out_summary, ensure_ascii=False))
    return out_summary


# ---------------------------------------------------------------------------
# Stage 6: eval_ab (Native GGUF Blind 100-Query A/B Gate)
# ---------------------------------------------------------------------------
def stage_eval_ab(
    args: argparse.Namespace,
    *,
    gguf_encoder_fn: Optional[Callable[[Sequence[str], str], np.ndarray]] = None,
) -> Dict[str, Any]:
    blind_items, _ = load_resumable_jsonl(args.blind_eval_jsonl, repair_primary=False)
    if not blind_items:
        raise ValueError(f"Empty blind eval file: {args.blind_eval_jsonl}")

    ids_b1, mat_b1 = read_dkem_v1(args.baseline_emb, verify_crc32=True)
    ids_b2, mat_b2 = read_dkem_v1(args.candidate_emb, verify_crc32=True)

    queries = [format_gemma_query(it["query"]) for it in blind_items]

    def run_q_encoder(gguf_or_dir: str) -> np.ndarray:
        if gguf_encoder_fn is not None:
            return gguf_encoder_fn(queries, gguf_or_dir)
        if os.path.isfile(gguf_or_dir) and args.llama_cpp_bin_dir:
            return encode_texts_llamacpp_gguf(
                queries,
                gguf_or_dir,
                args.llama_cpp_bin_dir,
                batch_size=args.batch_size,
                mode=args.llamacpp_mode,
            )
        return encode_texts_hf_embeddinggemma2(
            queries, gguf_or_dir, dtype_name=args.dtype, batch_size=args.batch_size
        )

    def eval_one(model_ref: str, ids: np.ndarray, mat: np.ndarray, tag: str) -> Dict[str, Any]:
        q_vecs = run_q_encoder(model_ref)
        slices: Dict[str, Dict[str, float]] = {}

        def init_bucket() -> Dict[str, float]:
            return {"n": 0.0, "r1": 0.0, "r5": 0.0, "mrr10": 0.0}

        overall = init_bucket()
        for qi, item in enumerate(blind_items):
            sl = item.get("slice", "overall")
            slices.setdefault(sl, init_bucket())
            scores = mat @ q_vecs[qi]
            top10 = np.argsort(-scores)[:10]
            top_eids = [int(ids[r]) for r in top10]
            gold = set(int(x) for x in item["expected_entry_ids"])

            hit1 = 1.0 if top_eids[:1] and top_eids[0] in gold else 0.0
            hit5 = 1.0 if any(e in gold for e in top_eids[:5]) else 0.0
            rr = 0.0
            for rank, eid in enumerate(top_eids, start=1):
                if eid in gold:
                    rr = 1.0 / rank
                    break
            for b in (overall, slices[sl]):
                b["n"] += 1.0
                b["r1"] += hit1
                b["r5"] += hit5
                b["mrr10"] += rr

        def finalize(b: Dict[str, float]) -> Dict[str, float]:
            n = max(1.0, b["n"])
            return {
                "n": int(b["n"]),
                "R@1": round(b["r1"] / n, 4),
                "R@5": round(b["r5"] / n, 4),
                "MRR@10": round(b["mrr10"] / n, 4),
            }

        res = {
            "tag": tag,
            "rows": int(len(ids)),
            "overall": finalize(overall),
            "slices": {k: finalize(v) for k, v in slices.items()},
        }
        print("[P14 EVAL]", json.dumps(res, ensure_ascii=False))
        return res

    b1_ref = args.baseline_gguf or args.baseline_model_dir
    b2_ref = args.candidate_gguf or args.candidate_model_dir
    r_b1 = eval_one(b1_ref, ids_b1, mat_b1, "B1_baseline_gguf")
    r_b2 = eval_one(b2_ref, ids_b2, mat_b2, "B2_lora_gguf")

    b1_cult_mrr = r_b1["slices"].get("cultural", r_b1["overall"])["MRR@10"]
    b2_cult_mrr = r_b2["slices"].get("cultural", r_b2["overall"])["MRR@10"]
    b1_gen_mrr = r_b1["slices"].get("general_replay", r_b1["overall"])["MRR@10"]
    b2_gen_mrr = r_b2["slices"].get("general_replay", r_b2["overall"])["MRR@10"]

    promote_b2 = (
        b2_cult_mrr > b1_cult_mrr
        and r_b2["overall"]["R@5"] >= r_b1["overall"]["R@5"]
        and b2_gen_mrr >= (b1_gen_mrr - 0.01)
    )
    report = {"B1": r_b1, "B2": r_b2, "PROMOTE_B2": promote_b2}
    report_path = args.eval_report_json or os.path.join(
        os.path.dirname(os.path.abspath(args.candidate_emb)), "a100_p14_eval_ab_report.json"
    )
    atomic_write_json(report_path, report, write_sha256=True)
    print(f"[P14 GATE DECISION] PROMOTE_B2={promote_b2} -> {report_path}")
    return report


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="DKApp P14 A100 EmbeddingGemma 2 pipeline.")
    parser.add_argument(
        "--stage",
        required=True,
        choices=[
            "patch_cultural_db",
            "gemma4_concepts",
            "build_pairs_and_blind",
            "build_baseline_b1",
            "train_lora_b2",
            "eval_ab",
        ],
    )
    parser.add_argument("--sync-root", default=DEFAULT_SYNC_ROOT)
    parser.add_argument("--writer-id", default="a100")
    parser.add_argument("--allow-cross-writer-takeover", action="store_true")
    parser.add_argument("--extra-done-jsonl", action="append", default=[])
    parser.add_argument("--flush-every-rows", type=int, default=50)
    parser.add_argument("--flush-every-sec", type=float, default=30.0)
    parser.add_argument("--force", action="store_true")

    # DB paths
    parser.add_argument("--db-path", default="dkapp_p6_lexicon/dk_lexicon_full.db")
    parser.add_argument("--patched-db-path", default="dkapp_p6_lexicon/dk_lexicon_full_p14.db")
    parser.add_argument("--write-gz", action="store_true", default=True)
    parser.add_argument("--no-write-gz", dest="write_gz", action="store_false")

    # Teacher / reranker models
    parser.add_argument("--teacher-model", default="google/gemma-4-26B-A4B-it")
    parser.add_argument("--concept-backend", choices=["vllm", "transformers"], default="vllm")
    parser.add_argument("--vllm-endpoint", default="http://127.0.0.1:8001")
    parser.add_argument("--workers", type=int, default=16)
    parser.add_argument("--limit", type=int, default=0)

    # EmbeddingGemma 2 & llama.cpp
    parser.add_argument("--embed-model", default="google/embeddinggemma-2")
    parser.add_argument("--dtype", default="bfloat16")
    parser.add_argument("--gguf-path", default="")
    parser.add_argument("--expected-gguf-sha256", default="", help="Optional expected SHA-256 prefix/hex (e.g. 2188ac1d for stock P7 GGUF)")
    parser.add_argument("--llama-cpp-bin-dir", default="")
    parser.add_argument("--llamacpp-mode", choices=["server", "cli"], default="server")
    parser.add_argument("--parity-sample-size", type=int, default=32)
    parser.add_argument("--min-parity-cosine", type=float, default=0.999)
    parser.add_argument("--skip-py-parity", action="store_true")

    # Concept & pair mining
    parser.add_argument("--g4-concepts-jsonl", default="g4_p14_zh_concepts.jsonl")
    parser.add_argument("--a100-concepts-jsonl", default=None)
    parser.add_argument("--harrier-model", default="microsoft/harrier-oss-v1-27b")
    parser.add_argument("--reranker-model", default="Qwen/Qwen3-Reranker-8B")
    parser.add_argument("--harrier-shard-dir", default="")
    parser.add_argument("--harrier-shard-size", type=int, default=2000)
    parser.add_argument("--hard-neg-k", type=int, default=4)
    parser.add_argument("--max-train-pairs", type=int, default=80000)
    parser.add_argument("--blind-size", type=int, default=100)
    parser.add_argument("--seed", type=int, default=42)

    # Output .emb / B2 / Eval
    parser.add_argument("--output-emb", default="dk_lexicon_da_256d_v2_baseline.emb")
    parser.add_argument("--model-tag", default="emb-gemma2-270m-p14-b1")
    parser.add_argument("--batch-size", type=int, default=128)
    parser.add_argument("--train-pairs-jsonl", default=None)
    parser.add_argument("--replay-ratio", type=float, default=0.40)
    parser.add_argument("--lambda-margin", type=float, default=1.0)
    parser.add_argument("--epochs", type=int, default=2)
    parser.add_argument("--train-batch-size", type=int, default=64)
    parser.add_argument("--lr", type=float, default=2e-5)
    parser.add_argument("--save-steps", type=int, default=100)
    parser.add_argument("--save-total-limit", type=int, default=2)
    parser.add_argument("--checkpoint-dir", default="")
    parser.add_argument("--lora-out-dir", default="p14_b2_merged_hf")
    parser.add_argument("--blind-eval-jsonl", default="p14_blind_100.jsonl")
    parser.add_argument("--baseline-emb", default="dk_lexicon_da_256d_v2_baseline.emb")
    parser.add_argument("--candidate-emb", default="dk_lexicon_da_256d_v2_b2.emb")
    parser.add_argument("--baseline-gguf", default="")
    parser.add_argument("--candidate-gguf", default="")
    parser.add_argument("--baseline-model-dir", default="google/embeddinggemma-2")
    parser.add_argument("--candidate-model-dir", default="p14_b2_merged_hf")
    parser.add_argument("--eval-report-json", default="")
    return parser


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(argv)
    if args.train_pairs_jsonl is None:
        args.train_pairs_jsonl = resolve_sync_path(
            args.sync_root, None, args.writer_id, "p14_train_pairs.jsonl"
        )
    dispatch = {
        "patch_cultural_db": stage_patch_cultural_db,
        "gemma4_concepts": stage_gemma4_concepts,
        "build_pairs_and_blind": stage_build_pairs_and_blind,
        "build_baseline_b1": stage_build_baseline_b1,
        "train_lora_b2": stage_train_lora_b2,
        "eval_ab": stage_eval_ab,
    }
    dispatch[args.stage](args)
    return 0


if __name__ == "__main__":
    sys.exit(main())
