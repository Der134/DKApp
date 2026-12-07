# DKApp P6 实施规划书（Grill-Me 终审定稿版）：丹英中离线词典工作台、五通道查词、SRS 原声闪卡与主页导航升级

> **基线版本**：Commit `e6c0f13`（Signed Release APK `24.87 MB` / Debug APK `57.93 MB`，50/50 单测 PASS，7 款丹麦图标，零重启中/英双语 UI）
> **核心红线约束**：物理级零联网权限（`INTERNET = False`、`ACCESS_NETWORK_STATE = False`）、`arm64-v8a` 16KB 页对齐、Debug APK `< 60 MB`（全量词库 100% 纯外置，仅内置 `< 30 KB` 95 词丹麦场景引导表防空屏）、纯原生 `:feature-overlay` **零改动零内存增量**、`HyMt3PromptBuilder` 官方中文翻译模板零破坏、`:core-mt` JNI / `:core-asr` 互斥锁 / `:core-audio` 动态 FGS 时序零破坏。

## 1. Grill-Me 终审定稿决策总览

| 决策域 | 已锁定方案 | 关键工程收益 |
| :--- | :--- | :--- |
| **五通道查词入口** | ① **顶部一级分段导航（`听译 \| 词典 \| 历史`）**（`SaveableStateHolder` 状态保活）<br>② **听译顶栏 `🔍` 半屏 Spotlight 速查**<br>③ **实时/复盘字幕单击即查**（丹/英源文 + 中文译文反查 + 周围 2–3 词短语自动吸附与 `[短语]/[单词]` 切换胶囊）<br>④ **拍图识词（菜单/路牌/信件 OCR）**（复用离线 ML Kit，原图叠加可点击文字框 + 底部整行切换）<br>⑤ **系统全局划词查词（`ACTION_PROCESS_TEXT`）**（独立透明半屏 `ProcessTextLookupActivity`，跨 App 弹窗速查不打断主界面与悬浮窗） | 覆盖「开会听译、日常看菜单路牌、刷 DSB/微信/PDF 查词、会后复盘巩固」全部真实在丹麦场景，底部 100% 留给 `SilkOrb` |
| **顶栏布局与大字号防拥挤** | **双层极简顶栏**：第一层固定 `听译 \| 词典 \| 历史` 分段胶囊 + **右侧单图标**（听译页为 `🔍`，词典/历史页为 `⚙`；听译页仍通过第二层 `⋯` 抽屉进设置）；后台收音时切去词典/历史页，`听译` 标签旁显示呼吸圆点 + 实时秒数 | `1.3×` 英文（`Live \| Dict \| History`）下零折行零挤压；切页查词期间后台听译 100% 不断流且各页滚动/输入状态保活 |
| **离线全量词库管线（v2）** | **Colab A100 80GB (`Seed-X-PPO-7B BF16`) 全量蒸馏**（`colab_a100_run_all.py` v2）融合 `Kaikki Danish`（过滤 `form_of` 跳转）+ `COR 1.5.1.0`（词性对齐 58 万变位 + 回填 `inflections_json`）+ `OMW` + `wikidict-zh` + `ECDICT`（26 万英汉）+ 95 词五大丹麦实战场景词单，输出只读 SQLite `dk_lexicon_full.db` / `.db.gz`（`schema_version = 2`），注册为 `ModelSlot.DICTIONARY` | 母语例句自带高质量中文译文，手机端查词 0 延迟 0 耗电；SAF 支持直选 `.db` 或**流式解压 `.db.gz`**；内置 `< 30 KB` 95 词引导表避免未导库空屏 |
| **端侧 `Hy-MT3` AI 定位** | 顺应专精翻译模型特性，100% 沿用 `HyMt3PromptBuilder` 官方模板：① 一键将未译/长尾例句与英文原义翻成地道中文并本地缓存；② 从字幕/OCR 点入多义词时结合原句上下文译出句中确切含义；③ 查无整词或整句时无缝兜底离线翻译 | 零幻觉、零提示词漂移；中译场景优先复用直播 KV 前缀不浪费算力，语境解词走 `translateWithRawPrompt` 并安全失效标记 |
| **丹麦语学习与双速防社死发音** | `en`（冷钛青）/ `et`（暖琥珀）双色词性徽章；双向最长匹配复合词拆解 + 高频前缀/后缀（`u-`/`gen-`/`-hed`/`-fri` 等）标注；丹麦语 `PiperTtsEngine` 与英语系统离线 `TextToSpeech`（支持 UK/US 切换、无离线语音包优雅降级）均支持 **`1.0×` 常规 / `0.72×` 慢速清晰**；后台开会未戴耳机时默认听筒/轻提醒防社死并置位 ASR 静音门控 | 专治丹麦语吞音、软 d 与名词阴阳性记忆痛点；杜绝会议中误外放与自录进字幕 |
| **生词本、SRS 闪卡与原声切片** | Room `MIGRATION_2_3` 新增 `wordbook_entries` + `dict_search_history`；内置轻量 **SRS 间隔重复**（`重记 / 模糊 / 掌握` → 1/3/7/21 天，`今日待复习 M 词`）；支持播放**原听译 M4A 句子级精准时间片**与 Piper 音对比；生词本 ↔ `glossary_terms` 双向联动（含 OCR 术语一键收藏）；支持导出 **Markdown / CSV / Anki `.tsv`** | 打通「听见生词 → 查义收词 → 听原声/标准音 SRS 复习 → 注入翻译术语表」完整闭环 |
| **模块拆分与红线边界** | 新建独立 `:core-dictionary` + `:feature-dictionary`；严格保持 `:feature-overlay` 零改动；`scripts/` 保留支持读取 `da_zh_a100_distilled.jsonl.gz` 或纯开源重编的本地脚本与推送校验脚本 | 逻辑解耦、单测高速可测、后台悬浮窗内存零增长 |

## 2. 离线词库只读 SQLite Schema（严格对齐 Colab v2 `schema_version = 2`）

`dk_lexicon_full.db` 落盘路径：`/sdcard/Android/data/com.dkapp/files/models/dict_da_en_zh/dk_lexicon_full.db`（或私有 `filesDir/models/dict_da_en_zh/dk_lexicon_full.db`），Android 端严格以 `SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS` 打开。

### 2.1 五张表与索引契约

```sql
CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);
-- schema_version = '2', builder = 'DKApp-P6-Colab-A100-SeedX-PPO-7B-v2'

CREATE TABLE entries (
    id INTEGER PRIMARY KEY,
    lang TEXT NOT NULL,              -- 'da' | 'en'
    lemma TEXT NOT NULL,
    lemma_lower TEXT NOT NULL,
    search_ascii TEXT NOT NULL,      -- 单一无空格规范折叠键：æ->a, ø->o, å->a, é->e, ä->a, ö->o, ü->u
    pos TEXT NOT NULL,               -- noun, verb, adj, adv, phrase ...
    gender TEXT,                     -- 'en' | 'et' | 'en/et' | NULL
    ipa TEXT,
    freq_rank INTEGER DEFAULT 999999,-- 越小越靠前（场景词/OMW/COR/义项例句综合权重）
    tags TEXT,
    zh_summary TEXT,
    en_summary TEXT,
    senses_json TEXT NOT NULL,       -- [{pos, zh, en, examples:[{src, tr}]}]
    inflections_json TEXT,           -- [{form, tag}]（已回填 COR 核心四格/五态）
    etymology TEXT,
    related_json TEXT                -- ["word1", "word2", ...]
);

CREATE TABLE inflections (
    form_lower TEXT NOT NULL,
    form_ascii TEXT NOT NULL,        -- 单一无空格规范折叠键
    lang TEXT NOT NULL,
    entry_id INTEGER NOT NULL,
    gram_tag TEXT,
    PRIMARY KEY (lang, form_lower, entry_id, gram_tag)
) WITHOUT ROWID;

CREATE VIRTUAL TABLE entries_fts USING fts5(
    lemma,
    search_ascii,                    -- 双变体折叠键：同时含 'smorrebrod' 与 'smoerrebroed'
    zh_tokens,                       -- CJK 1-gram + 连续 2-gram 空格分词（不含整句长串）
    en_summary,
    tokenize='unicode61'
);

CREATE TABLE topic_items (
    topic_key TEXT NOT NULL,         -- TRANSIT | DINING | SHOPPING | ACADEMIC | EMERGENCY (95词)
    sort_order INTEGER NOT NULL,
    entry_id INTEGER NOT NULL,
    scene_note_zh TEXT,
    scene_note_en TEXT,
    PRIMARY KEY (topic_key, sort_order)
);

CREATE INDEX idx_entries_lang_lemma ON entries(lang, lemma_lower);
CREATE INDEX idx_entries_ascii ON entries(search_ascii, freq_rank);
CREATE INDEX idx_inflections_ascii ON inflections(form_ascii);
```

### 2.2 Android 端多级召回与分词规则（`:core-dictionary`）

1. **`cjkQueryTokens(query)`**：扫描所有 `[\u4e00-\u9fff]+` 连续汉字片段——长度 `== 1` 时输出该单字；长度 `>= 2` 时**仅输出连续 2-gram**（绝不输出整串，否则包含型释义会被 FTS5 `AND` 淘汰）。查询语句严格写成：
   `SELECT ... FROM entries_fts JOIN entries e ON e.id = entries_fts.rowid WHERE entries_fts MATCH ? ORDER BY e.freq_rank ASC LIMIT ?`，参数绑定为 `"zh_tokens : ($tokens)"`（严禁对别名列写 `f.zh_tokens MATCH`）。
2. **多级召回优先级**：
   - `Tier 0`：`entries(lang, lemma_lower)` 精确匹配；
   - `Tier 1`：`inflections(lang, form_lower)` 屈折变位精确还原（顶部高亮命中格位）；
   - `Tier 2`：`entries.search_ascii` / `inflections.form_ascii` 单一规范键 B-Tree 精确与区间前缀检索（`search_ascii >= ? AND search_ascii < ?`，上界 `q + "\uffff"`）；
   - `Tier 3`：`entries_fts MATCH 'search_ascii : <q>*'` 支持 `ae/oe/aa` 双变体键盘输入（如 `smoerrebroed`、`oeresund`）；
   - `Tier 4`：CJK 走 `entries_fts MATCH 'zh_tokens : (...)'`，拉丁词义反查走 `entries_fts MATCH 'en_summary : ...'`；
   - `Tier 5`：**`DanishCompoundSplitter` + `DanishAffixAnalyzer`**（双向最长词根切分 + 连接音 `-s-`/`-e-` + 高频前后缀语义标注）与 **`PhraseSnapper`**（点词时同步探测左右 2–3 词短语）。

## 3. Room `v2 → v3` 无损升级与引擎联动

- **`DkAppDatabase` `MIGRATION_2_3`**：新增 `wordbook_entries`（含 SRS 调度字段、原声 M4A 切片定位 `sourceSessionId / sourceUtteranceId / sourceStartMs / sourceEndMs`、语境/例句缓存）与 `dict_search_history`（去重保留最近 50 条）。
- **M4A 句子级时间片精准播放**：扩展 `SessionAudioPlayer` 联合 `AudioRoutePlaybackManager`，提供 `playSegment(file, startMs, endMs, speed, ...)`（前 `-120ms` / 后 `+180ms` AAC 帧补偿 + `SEEK_CLOSEST` 回退 + `25ms` 停止轮询与超时保险 + 听筒防社死 + ASR 静音门控与 `250ms` 尾音防回录）。
- **双语双速发音**：`AudioRoutePlaybackManager.playTtsAudio` 增加 `speed: Float = 1.0f`（支持 `1.0×` / `0.72×`）供 `PiperTtsEngine` 复用；新增零权限 `OfflineEnglishTtsPlayer` 封装 `android.speech.tts.TextToSpeech`（支持 UK/US 与 `1.0×` / `0.72×` 语速，检测无离线语音包优雅提示）。
- **拍图识词 OCR**：扩展 `OfflineGlossaryOcr` 增加 `extractLayoutFromImageUri` 返回带归一化坐标框的 `OcrLineBlock` / `OcrWordBox`，供原图叠加可点选热区框与底部行切换使用。

## 4. 模块架构、Manifest 隔离与 R8 门禁

- **新增模块**：
  - `:core-dictionary`（只读 SQLite FTS5 查询器、95 词内置引导表、复合词+词缀分析器、短语吸附、SRS 调度器、Anki/MD/CSV 导出器、`.db.gz` 流式解压校验器）；
  - `:feature-dictionary`（`DictionaryScreen`、`DictionaryQuickLookupSheet`、`DictionaryEntryDetailView`、`OcrWordLookupSheet`、`WordbookAndFlashcardSheet`、`ProcessTextLookupActivity`）。
- **Manifest 互不干扰**：`MainActivity` 与 7 个 `.icon.Icon*Alias` 保持零变动；`ProcessTextLookupActivity` 作为独立透明 `exported=true`、`excludeFromRecents=true` Activity 注册 `ACTION_PROCESS_TEXT`，不调用 `OverlaySubtitleService.stop(this)`。
- **验收门禁**：详见 [implementation_plan.md](file:///C:/Users/12648/.gemini/antigravity-cli/brain/211c88cf-4511-4cf5-b40d-8596c8962ba7/implementation_plan.md)（70+ 单测全绿、Debug `< 60 MB`、Release `~25 MB`、16KB 对齐、零联网权限、OPPO Find X9 Ultra `1.0× / 1.3×` 中英双语全流程截图 `read_file` 核验、同步 `PROJECT_MEMORY.md` 并推送 GitHub）。
