# A03：语言分离与丹麦语规则修复报告（阶段 1C / G15–G16）

> 对应提交：`677dbcd`（`fix(nlp,mt,session,review,dictionary,benchmark): implement Stage 1C language separation and Danish rule fixes`）

---

## 1. 逐段独立语言归属（D04 / G15）

1. **`SpokenLanguage.fromCodeOrNull`**（`core-mt/src/main/kotlin/com/dkapp/mt/TrilingualRouter.kt`）：
   - 新增严格解析接口，缺失/空白/未知语种返回 **`null`**，杜绝旧记录被臆断为 `DA`。
   - `fromCode` 委托 `fromCodeOrNull(code) ?: fallback` 保持向后兼容。
2. **采集与入队时间轴**（`DailySessionCoordinator.kt` / `SessionReliabilityHelpers.kt`）：
   - `CommittedAudioSegment` 与 Room v5 `UtteranceEntity` 均携带 `sourceLang`、`targetLang`、`asrEngine`、`processingState`。
   - 会中切换语向保持 `sessionId` 不变、录音不断流，以 `LanguageTimelineRegistry.recordSwitch(switchSample, ...)` 精确划界。
3. **定稿 / 重解 / 补译 / 7B 精校全链路按段归属**：
   - `commitCh` 消费循环读取冻结字段 `seg.sourceLang` / `seg.targetLang` / `seg.asrEngine`。
   - `redecodeUtterance()` 与 `launchPendingCatchUp()` 改读 `SpokenLanguage.fromCodeOrNull(u.sourceLang)` 与 `u.targetLang`；历史旧记录为 `null` 时**不执行**丹麦语纠错、实体提取与 MT 预归一化，也不调用 `detectDominantLanguage` 猜测为 `DA`。
   - `SessionRefiner.kt` 按每句 `u.sourceLang` / `u.targetLang` 独立路由与预处理；仅 `segSrc == SpokenLanguage.DA` 且目标为 `ZH`/`EN` 时调用 `RefinementContextBuilder.prepareSourceForRefinement`（内部调用 `DanishMtPreNormalizer.normalizeForMt`），背景窗口、术语表与 UI 原文完全不变。

---

## 2. 9 处原 `normalizeClockTrapsForMt` 外部调用逐项核对

| # | 原位置 | 处理方式 | 现状态 |
|---|---|---|---|
| 1 | `DailySessionCoordinator.kt`（`redecodeUtterance`, 原 L1916） | 移除重复调用，改为传递 `sourceLang = segSrc` 由 `HyMt3Engine.translate` 统一处理 | 已移除 |
| 2 | `DailySessionCoordinator.kt`（`launchConflatedPreview`, 原 L2259） | 移除重复调用，改为传递 `sourceLang = srcLang` | 已移除 |
| 3 | `DailySessionCoordinator.kt`（`commitCh` 消费循环, 原 L2513） | 移除重复调用，改为传递冻结 `sourceLang = srcLang` | 已移除 |
| 4 | `DailySessionCoordinator.kt`（`launchPendingCatchUp`, 原 L2928） | 移除重复调用，改为传递逐句 `sourceLang = segSrc` | 已移除 |
| 5 | `SingleModelBenchmarkSuite.kt`（L217 → 现 L218） | 仅用于评测卡片展示预归一化效果，不进入 `mtEngine.translate` | 保留展示 |
| 6 | `SingleModelBenchmarkSuite.kt`（`benchmarkSingleGguf`, 原 L853） | 移除重复调用，`coldRes`/`warmRes` 传 `sourceLang = DA`，`zhToDa` 传 `sourceLang = ZH` | 已移除 |
| 7 | `SingleModelBenchmarkSuite.kt`（P9+P8 串联, 原 L1139） | 移除重复调用，改为传递 `sourceLang = SpokenLanguage.DA` | 已移除 |
| 8 | `SingleModelBenchmarkSuite.kt`（`benchmarkMtMatrixRow`, 原 L1229） | 移除重复调用，改为传递 `sourceLang = SpokenLanguage.DA` | 已移除 |
| 9 | `SessionRefiner.kt`（原 L250） | 升级为 `RefinementContextBuilder.prepareSourceForRefinement`（覆盖时钟、二十进制、百位，仅处理 `DA → ZH/EN` 当前源句一次） | 已升级 |

> 全仓 `git grep -n "normalizeClockTrapsForMt" -- "*.kt"` 仅余定义处（`DanishEntityEngine.kt:476`）、`DanishMtPreNormalizer.kt:46` 内部调用、单测 `DanishEntityEngineTest.kt:107/113/117` 及上述 #5 展示行 `SingleModelBenchmarkSuite.kt:218`。

---

## 3. 3 处 `translateWithRawPrompt` 调用方核对

| # | 位置 | 处理与隔离策略 |
|---|---|---|
| 1 | `SessionRefiner.kt:297` | 构造提示词前按 `u.sourceLang` 仅对当前源句副本调用一次 `DanishMtPreNormalizer.normalizeForMt`（仅 `DA → ZH/EN`）；背景窗口 `bgWindow`、术语表及 UI 原文原样保留。 |
| 2 | `DictionaryAiHelper.kt:111` | 新增可选 `sourceLang: SpokenLanguage? = null`，默认保留原文与背景；仅 `sourceLang == DA` 时通过 `HyMt3Engine.prepareMtSource` 处理 `cleanWord` 并用 `GlossaryHitFilter.select` 过滤术语，绝不改动 `cleanCtx`。 |
| 3 | `SingleModelBenchmarkSuite.kt:938` | 保留 7B 固定上下文提示词原样，用于复现历史成绩。 |

---

## 4. 全仓 14 处生产 `.translate(` 调用核对

`HyMt3Engine.translate(...)` 已新增必填可空参数 `sourceLang: SpokenLanguage?`；仅 `sourceLang == SpokenLanguage.DA` 时启用 `DanishMtPreNormalizer`（且仅目标 `中文`/`英语`）、`glossaryLemmaResolver` 与 `exonymLookup`。

| # | 文件与行号 | `sourceLang` 传入 |
|---|---|---|
| 1 | `DictionaryAiHelper.kt:63` | 可选参数 `sourceLang`（默认 `null`） |
| 2 | `DictionaryAiHelper.kt:138` | 可选参数 `sourceLang`（默认 `null`） |
| 3 | `DictionaryAiHelper.kt:187` | 可选参数 `sourceLang`（默认 `null`） |
| 4 | `MeetingStressTestService.kt:435` | 中英混说按 `hasCjk` 传 `ZH`/`EN`，否则 `DA` |
| 5 | `SingleModelBenchmarkSuite.kt:857` | `SpokenLanguage.DA`（冷启） |
| 6 | `SingleModelBenchmarkSuite.kt:867` | `SpokenLanguage.DA`（预热） |
| 7 | `SingleModelBenchmarkSuite.kt:876` | `SpokenLanguage.ZH`（中→丹） |
| 8 | `SingleModelBenchmarkSuite.kt:1144` | `SpokenLanguage.DA` |
| 9 | `SingleModelBenchmarkSuite.kt:1231` | `SpokenLanguage.DA` |
| 10 | `DailySessionCoordinator.kt:1716` | `SpokenLanguage.ZH`（中→丹提词） |
| 11 | `DailySessionCoordinator.kt:1933` | `segSrc`（`fromCodeOrNull`，旧记录 `null`） |
| 12 | `DailySessionCoordinator.kt:2271` | `srcLang`（实时灰字预览） |
| 13 | `DailySessionCoordinator.kt:2525` | `srcLang`（`seg.sourceLang` 冻结归属） |
| 14 | `DailySessionCoordinator.kt:2944` | `segSrc`（补译逐句 `fromCodeOrNull`） |

---

## 5. 丹麦语规则边界修复与跨端对齐

- **水平空白 `HWS = "[ \t\u00A0]"`**：消除 `U+00A0` NBSP 在 JVM 与 Python 间的唯一差异；禁止跨 `\n` 合并多行 OCR（不盲加内联 `(?u)`）。
- **年份防截断**：`i nitten hundrede og treogfirs` 前置 `teen` 乘数与 `<teen> hundrede og` 保护，避免变为 `i nitten 183` 或 `i nitten hundrede og 83`。
- **`hundrede og en halv` 双层职责**：`DanishNumberParser.parsePhrase` 将 `en halv` / `et halvt` 作为单一 `0.5` 消费 → **`100.5`**；`DanishMtPreNormalizer` 保持原串不改写。
- **非时间负例与词边界**：
  - `Douglas firs`、`en halv tre-værelses lejlighed`、`halv fem procent`、`halv to liter`、`halv 1/2 liter`、`halv 1 og halv 2`、`halv\notte` 全部原样保留。
  - `Cykl halv otte` → `Cykl kl. 07:30`（修复 `endsWith("kl")` 误判）。
  - `en kvart i fem` → `kl. 04:45`（消除孤立 `en` 残留）。
  - `\nkl. halv otte` → `\nkl. 07:30`（边界兼容换行符）。
  - 保留 `stuen` / `st.` / `1. sal` 原样不动。
- **ISO 周数与年份**：拒绝 `uge halvanden` 小数截断；支持显式年份（`uge 53 i 2026` 合法返回 `2026-12-28..2027-01-03`；`uge 53 i 2025` / `2027` 及无合法候选年份返回 `null`，不再回落为 `referenceDate..referenceDate+6`）。
- **跨端夹具与新增单测**：
  - 原 `core-mt/src/test/resources/p19_danish_mt_prenorm_cases.json` 保持未改；
  - 新增 `core-mt/src/test/resources/p19_danish_mt_prenorm_cases_v13.json`（16 项边界用例）；
  - 与 `scripts/p19_common_v13.py`（`v13.2`）双向逐项 `100%` 一致；
  - 新增 `LanguageBoundaryTest.kt`、`SessionRefinerLanguageIsolationTest.kt` 并扩充 `HyMt3EngineTest.kt` 与 `DanishEntityEngineTest.kt`。
- **复审补修联动（`a69af85`）**：
  - `PendingAudioCatchUpProcessor` 严格按 `SpokenLanguage.fromCodeOrNull(range.sourceLang)` 路由；缺失语向的待处理区间保留 `PENDING_AUDIO` + `UNKNOWN_SOURCE_LANG_REQUIRES_USER`，仅用户显式指定语向后方可补识别；仅 `DA` 区间执行丹麦语纠错与实体抽取。
  - `LanguageTimelineRegistry` 新增零拷贝 `sliceRanges` 与迟到边界有序插入，供 `FRAME_QUEUE_DROP`、`SEGMENT_ABORT` 与 `THERMAL_L3` 按采样点精准切分语向；`ThermalL3RangeTracker` 保证 L3 纯录期间切语不重叠、不漏段。
  - 注：真机端到端多语混说切换与 7B 精校按段隔离回放仍列为 G15 待连机验证项。
- **第二轮补修联动（R03/R04，`7392101`、`873061d`）**：
  - `PendingAudioCatchUpProcessor` 严格保持既有可靠语向优先（`overrideSourceLang` / `overrideTargetLang` / `explicitRangeOverrides` **绝不**覆盖已确认的 `DA`/`EN`/`ZH` 片段，仅对缺失语向生效）。
  - `AudioWindowSlicer` / `WavAudioLoader.decodeFileSampleWindowTo16kMono` 采用统一左闭右开 `[startSample, endSample)` 精确裁切，防止跨帧整块多读导致的丹麦语与英语紧邻片段串语。
  - `PendingAudioRangeDao.assignLanguageIfUnknown` + `SessionReviewScreen`（已由 `MainActivity` 两处调用点接线）提供复盘内联的未知语向手动指定与重试入口；`DailySessionCoordinator.assignPendingRangeLanguageAndRetry` 仅修改目标未知区间。
  - `UtteranceDao`、`SessionExporter`、`SessionRefiner` 全部统一为 `(seqIndex, startMs, id)` 确定性决胜排序，保证多识别块显示、导出、检索与 7B 精校顺序一致。
- **第三轮补修联动（S02/S03/S04，`1c8f301`、`d7fb742`、`9d22cf5`）**：
  - `CatchUpRequest` 按请求携带独立 `overrideSourceLang` / `overrideTargetLang`（仅在区间自身语向缺失时生效，不串扰其他会话）。
  - 补处理非活跃历史会话时，改用纯 Kotlin `parseGlossarySnapshotForCatchUp(session.glossarySnapshotJson)`（无 `org.json` 依赖）与会话自身 `targetLang` 作为 `fallbackTarget`，严禁借用当前活跃会话的术语表或目标语向。
  - 冷启动恢复按集合差生成的中间未对账区间（`RECOVERY_UNVERIFIED`）绝不跨已确认语向或语言边界合并，且 `sourceLang` / `targetLang` / `asrEngine` 一律保持 `null`；空闲 VAD 筛查判定纯静音时直接标 `SILENCE_NO_SPEECH`，有语音仍保留待人工指定语向。
- **第四轮补修联动（T01/T03，`c5a387a`）**：
  - 有界 15 s 窗口补识别保持每窗独立 `[winStart, winEnd)` 左闭右开语义与原区间语言归属（不跨区间拼接或篡改已确认语向）；未知语向长区间 VAD 筛查命中首段语音即短路，仍保持 `sourceLang = null` / `UNKNOWN_SOURCE_LANG_REQUIRES_USER`。
  - 短未对账区间（`RECOVERY_SHORT_UNVERIFIED`，`< 200 ms` 历史工程参考分界）在冷启动恢复中一律保留 `sourceLang = null`（第四轮曾尝试用 `ShortIntervalContextPlanner` 扩窗与相邻同文去重，已于第五轮修正收敛，详见下文）。
- **第五轮限定补修联动（U01/U02，`07d5742`）**：
  - `ShortIntervalContextPlanner.computeSafeWindow` 改为严格正白名单：仅向直接邻接且连续的可靠已提交（`COMMITTED`）同语向记录计算参考上下文；覆盖全部处理态的未知语向、异语向、真实丢音缺口及部分重叠边界；人工为短区间指定语言绝不推断相邻无归属区间语向。
  - 因 `PendingDecodeOutput` 不含词级对齐时间戳，`ShortContextWindow` 在 `expanded == true` 时强制 `autoCommitAllowed = false`（`NO_WORD_ALIGNMENT_IN_DECODE_OUTPUT`）；`PendingAudioCatchUpProcessor` 禁用扩窗识别结果自动提交，仅解码精确原始目标区间 `[winStart, winEnd)` 并移除原相邻同文去重与 `SHORT_DUPLICATE_ADJACENT_UTTERANCE` 常量，防止邻句部分/混合文本泄漏，同时保留真实重复发言与用户人工修订。
  - 短未对账区间在未知语向且 VAD 检测条件不足时停泊于 `PENDING_AUDIO` / `VAD_INSUFFICIENT_CONDITION:*`（`sourceLang` 保持 `null`），不误标 `SILENCE_NO_SPEECH` 亦不猜测语向；检测异常（`VAD_ERROR:*`）与不可用（`VAD_UNAVAILABLE:*`）独立留痕并可重试。
