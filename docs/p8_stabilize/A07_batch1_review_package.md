# A07：P8 稳定化「第一批（阶段 0 → 阶段 3）」本机收尾纠正交审包（U01-A）

> **强制暂停声明**：针对第五轮复审唯一授权的 **`U01-A`** 边界遗漏（未知语向且不足单个 VAD 帧 `< 512` 样本的短区间停泊可恢复性）已完成独立核查（确认成立）、最小化代码补修、全量 Gradle 本机验证与文档纠正。按授权边界规定，**本包提交后立即暂停，未连接或操作目标真机、未升级双机正式应用、未清空或降级用户数据库、未启动第一批连机补证、未启动第二批（阶段 4A / 5A）或 4B / 5B、未安排 120 分钟测试、未训练或更换模型、未晋级 P19.3 v4、未访问新盲测集、未执行 `git push`**，等待总管复审。  
> **基线核验说明**：启动时当前分支即位于 `codex/p8-stabilize`，`HEAD = 39d2bc9f376e27269c3c30df467ec1847ac502e8`（26 个既有本地提交，未切换或改写历史）。`PROJECT_MEMORY.md`（`168,052 B` / `190e6d9b...`）、`docs/p19_data_curation_spec.md`（`15,524 B` / `1799f117...`）与 `sample_da_speech.wav`（`171,556 B` / `85,756` 帧 / `7b807111...`）逐字节保持未改未暂存。

---

## 1. Git 与只读资产指纹

- **当前分支**：`codex/p8-stabilize`（原地创建于基线 `codex/projectplan` = `2e0a93e21ec6dce6eb2d87e636317deb915fa4c9`；**零历史改写**，未执行 `rebase`/`amend`/`reset`/`git push`）
- **子模块 `third_party/llama.cpp`**：`7258196bf3df9cd7d78e8a00111f5412cf8c55da`（干净，未执行 `git submodule update --force`）
- **Room Schema 保护**：`git diff --stat 31d7757 -- core-data/schemas/` 为空（历史 v4 与当前 v5 结构零修改）
- **上游评测、冻结代码与 C++ 保护**：`git diff --stat 39d2bc9 -- "*.py"`、`core-data/schemas/`（vs `31d7757`）、`core-mt/src/main/cpp/`（vs `322c283`）、`*build.gradle.kts`（vs `39d2bc9`）、`SherpaEngines.kt`（vs `39d2bc9`）、`DailySessionCoordinator.kt`（vs `39d2bc9`）、`SessionStorageGuard.kt`（vs `39d2bc9`）、`CatchUpScheduler.kt`（vs `39d2bc9`）、`EngineExclusiveArbiter.kt`（vs `39d2bc9`）均为空
- **本批完整提交序列**（`codex/projectplan..HEAD`，共 **28** 个提交）：
  1. `d2434da` — `chore(data): export Room v4 schema and configure androidTest migration deps`
  2. `31d7757` — `fix(session,data,audio,mt): implement Stage 1A reliability, Room v4->v5 migration, and engine arbiter`
  3. `322c283` — `fix(mt,data,dictionary,review): implement Stage 1B safety, JNI/KV sync, and asset alignment`
  4. `677dbcd` — `fix(nlp,mt,session,review,dictionary,benchmark): implement Stage 1C language separation and Danish rule fixes`
  5. `d524b10` — `feat(eval): add p19_common_v13 numeric/clock evaluator, v13 fixtures, and A04 rescore script`
  6. `270f9c3` — `fix(session): implement Stage 2 thermal protection (Q3 LIGHT/MODERATE->L2, battery temp, L3 pure-record)`
  7. `b455cee` — `docs(p8): add Batch 1 Stage 3 review package (A01-A04, A07-A08)`
  8. `51c3e07` — `fix(audio,data): fail-closed encoder/segment fault paths, fsync checks, and empty recovery guard`
  9. `7fad602` — `feat(eval,ops): verify exact probe_nc 80 wrong cases, add multi-event unit/amount swaps, and track reproducible artifacts`
  10. `a69af85` — `fix(session): add pending-audio catch-up, capture-stamped timeline, L3 switch tracker, hysteresis & rate limit`
  11. `fc63f89` — `docs(p8): refresh Batch 1 review package (A01-A04, A07) after review remediation`
  12. `7392101` — `fix(audio,data): enforce recording merge completeness, partial recovery, and exact persistence safety` *(第二轮)*
  13. `873061d` — `fix(audio,session,review): exact sample window slicing, verified coverage loader, and catch-up scheduling` *(第二轮)*
  14. `7bab556` — `test(eval): split G10 3-layer entrypoint reporting and verbatim verify checks` *(第二轮)*
  15. `83ed13d` — `docs(p8): refresh Batch 1 review package after Round 2 remediation (R01-R06)` *(第二轮)*
  16. `1c8f301` — `fix(audio,data,review): enforce known loss gap timeline and exact unreconciled cold-start recovery` *(第三轮)*
  17. `d7fb742` — `fix(session): subtract known loss gaps, eliminate catch-up queue races, and guard detached native cancellation` *(第三轮)*
  18. `9d22cf5` — `fix(session): guard detached-wait on same-ASR switch, mtReady flag, and merge-failure catch-up kick` *(第三轮)*
  19. `4d1c079` — `docs(p8): refresh A02, A03, A07 for Batch 1 Round 3 remediation (S01-S04)` *(第三轮)*
  20. `c5a387a` — `fix(audio,data,session): bound catch-up memory to chunk windows and preserve short unreconciled spans` *(第四轮)*
  21. `3daf638` — `fix(mt,session,review,benchmark): enforce EngineExclusiveArbiter lease for catch-up with live reservation` *(第四轮)*
  22. `db6bc44` — `docs(p8): refresh A02, A03, A07 for Batch 1 Round 4 remediation (T01-T03)` *(第四轮)*
  23. `0a471c5` — `fix(session): guard detached lease-release drain and Busy-branch kick race` *(第四轮复核加修)*
  24. `a0d91ea` — `docs(p8): refresh A02 and A07 after Round 4 final race audit` *(第四轮复核加修)*
  25. `07d5742` — `fix(asr,session): enforce typed short-audio VAD screening and allowlist-only context without unaligned auto-commit` *(第五轮限定补修)*
  26. `39d2bc9` — `docs(p8): refresh A02, A03, A07 for Batch 1 Round 5 remediation (U01-U02)` *(第五轮限定补修)*
  27. `1ca1a3c` — `fix(session): park unknown-lang below-frame short ranges in PENDING_AUDIO for manual review (U01-A)` *(本机收尾纠正)*
  28. *本提交* — `docs(p8): refresh A02, A03, A07 for U01-A final local correction` *(本机收尾纠正)*
- **保留未提交的既有改动**：
  - `M PROJECT_MEMORY.md`（`168,052 B` / `190e6d9b5638e281a344561e6a9c6689956b74e02d285bce50699a7fcc92c34d`，未暂存）
  - `M docs/p19_data_curation_spec.md`（`15,524 B` / `1799f1179296a002cf04c2be08a6016318e56071420dfcceaa764723e1e792f5`，未暂存）
  - `push/` 及既有未跟踪研究报告、历史方案与本地模型均保持原状未暂存
- **4 份不可变原件复核（全部 `MATCH=True`）**：

| 文件 | 字节数 | SHA-256 | 核验 |
|---|---:|---|---|
| `DKApp_研发执行方案_v1.3.1.md` | `71,621` | `e175b998ed65f5d0bc5bbe4a0685f2c59772d9426dd2fdfe93cb81afe96299cd` | MATCH |
| `scripts/p17_mt_eval_fixes.py` | `9,313` | `8b2535d97e86df10b62b0e9aece99dd78d4b521f8378a74ea5bc9a665eea69ee` | MATCH |
| `p19_eval_sets/p19_num_clock_probe.jsonl` | `23,361` | `d2a79e23b53d82595f6b44764db1eb4d102becebeab9882e09cccfac5315075d` | MATCH |
| `scripts/p19_common.py` | `38,766` | `1e59783737f4357c594700af9a0add606f09bb13279c3a2f6ad67f6ba8e5dc56` | MATCH |

---

## 2. 第一批本机收尾纠正复核表（U01-A）

> 第五轮复审结论：**T01 有界内存补识别通过、T02 全局引擎互斥通过、U02 禁止无对齐扩窗自动提交通过、G15 本机部分允许关闭**；本轮仅授权修复 `U01` 遗留的 **`U01-A`** 边界并纠正文档表述，未触及任何其他生产模块。

| 项 | 结论与证据 |
|---|---|
| **原风险是否成立** | **成立**：`PendingAudioCatchUpProcessor.kt:470, 612-615, 645-652` 在 `segSrc == null` 分支将 `RECOVERY_SHORT_UNVERIFIED` 且不足 `512` 样本（`BELOW_FRAME_SIZE`）的未知语向区间直接转为 `BLANK_OR_FAILED` / `SHORT_TOO_SHORT_FOR_STANDALONE_ASR`，导致仅查询 `PENDING_AUDIO` 的 `DkAppDao.listPendingBySession`（`DkAppDao.kt:357-361`）与 `SessionReviewScreen.kt:526, 581` 无法发现该区间以供人工指定语向。 |
| **最小修复方式** | 仅移除 `segSrc == null` 分支的 `sawTooShortForVad` 提前终止（保留 `segSrc != null` 分支不变），复用既有 `InsufficientCondition` 停泊路径（`PENDING_AUDIO` / `VAD_INSUFFICIENT_CONDITION:BELOW_FRAME_SIZE`、`sourceLang = null`）与既有 `ShortVadScreeningPolicy.isDurationInsufficientFailureReason` 防轮询机制。`< 1 ms` 的 `SUB_MS_TIMESTAMP_ROUNDING` 维持原处理。 |
| **四态严格区分** | 1. **未知语向且检测条件不足**：`PENDING_AUDIO` + `VAD_INSUFFICIENT_CONDITION:*`（`sourceLang = null`，复盘可发现并指定，无人工操作不重加载/重筛查；高阈值恢复可重试）；2. **人工指定后仍无法独立识别**：`< 512` 不调 ASR / 不扩窗，转记 `BLANK_OR_FAILED` / `SHORT_TOO_SHORT_FOR_STANDALONE_ASR`（`>= 512` 独立 ASR 返空记 `SHORT_BELOW_STANDALONE_ASR_BLANK`）；3. **真实纯静音**：`BLANK_OR_FAILED` / `SILENCE_NO_SPEECH`；4. **检测器异常或不可用**：`PENDING_AUDIO` + `VAD_ERROR:*` / `VAD_UNAVAILABLE:*`（独立留痕可重试，`CancellationException` 上抛）。 |
| **证据边界声明** | 1. `864 ms`（`13,824` 样本）来自既有 `minSpeechDuration=0.15f + minSilenceDuration=0.70f` 与 `windowSize=512` 的工程推导判断，**尚未证明真实 Android 原生 `SileroVadEngine` 在该时长下的静音判断准确率，不构成新增产品阈值**；2. `ShortIntervalContextPlanner` **当前仅保留用于辅助计算与单元测试，正式识别路径 `PendingAudioCatchUpProcessor.processSession` 只使用精确原始目标区间 `[winStart, winEnd)`，不得将辅助计算器测试表述为实际生产扩窗识别成功**；3. 真实音频切片取自只读 `sample_da_speech.wav`（`171,556 B` / `85,756` 帧），JVM 中 `hasSegments` 与 ASR 返回值为确定性模拟分支。 |
| **测试预期更新理由** | 测试总数维持 **`273/273`**（零新增重复测试框架），仅更新 2 处既有断言以对齐 `U01-A` 新契约：<br>1. `T03`（`r_tiny` `160` 样本）：原 Pass 1 断言直接退出为 `SHORT_TOO_SHORT_FOR_STANDALONE_ASR`（与可恢复性矛盾）→ 改为 Pass 1 断言 `PENDING_AUDIO` / `VAD_INSUFFICIENT_CONDITION:BELOW_FRAME_SIZE` / `sourceLang = null`，并在 Pass 2 人工指定 `DA` 后断言转记 `BLANK_OR_FAILED` / `SHORT_TOO_SHORT_FOR_STANDALONE_ASR` 且零 ASR 调用。<br>2. `U01`（补入 `160` 样本并更新 `511` 样本）：原 `L1205-1208` 断言 `r_511` 立即退出待处理列表 → 改为 Pass 1 断言 `r_160`/`r_511` 均 `PENDING_AUDIO` 且可通过与 `DkAppDao.listPendingBySession` + `SessionReviewScreen` 一致的过滤条件发现（`discoverableIds` 含全部 5 段）；Pass 2 验证零重加载/重筛查；Pass 3 人工指定 `DA` 后 `<512` 不进 `decoder.decode` 并以 `SHORT_TOO_SHORT_FOR_STANDALONE_ASR` 结束；Pass 4 幂等且既有人工修订 `u_keep`（`en`）不变；同时断言 `< 1 ms` 维持 `SUB_MS_ROUNDING`。 |
| **对应提交 SHA** | `1ca1a3c`（代码与测试） |
| **一般性后续观察** | （未修改）`SessionReviewScreen.kt:588` 当前展示 `unknownLangItems.take(5)`，后续 UI 迭代可按需增加展开/分页以处理单会话超过 5 段未知语向区间的情况。 |

---

## 2b. 第五轮限定专项复核表（U01–U02，归档，其中 `<512` 已由 §2 `U01-A` 纠正）

> 本轮仅处理第四轮复审遗留的 **U01、U02**，未改动已通过的 T01/T02（`CatchUpScheduler.kt`、`EngineExclusiveArbiter.kt`）、Room v4/v5 结构、评测器、C++ 或任何全局 ASR/VAD 参数。未在 U01/U02 之外发现新的严重数据丢失、错误覆盖、隐私泄漏或正式录音失效问题。

| 编号与原风险是否成立 | 原始代码位置及生产调用链 | 可复现反例 | 实际修复方式 | 对应测试名称 | 修复前后结果 | 真实音频与模拟分支证据的区别 | 仍需真机验证的项目 | 对应提交 SHA |
|---|---|---|---|---|---|---|---|---|
| **U01：成立** | `SileroVadEngine`（`SherpaEngines.kt:86-128, 185-226`：`minSpeechDuration=0.15f`、`minSilenceDuration=0.70f`、`threshold=0.35f`/室外 `0.58f`、`windowSize=512`，`detectSegments` 冷启动 `reset()` 并复用上次加载配置）→ `DailySessionCoordinator.kt:4187-4200`（原将活跃会话、分离令牌、短帧与异常均折叠为 `null`）→ `PendingAudioCatchUpProcessor.kt:437-460, 698-718` | 只读切片 `sample_da_speech.wav`（`171,556 B` / `85,756` 帧 / `sha256=7b807111...`）经本机 Python `onnxruntime` 探测 `silero_vad.onnx`（`643,854 B` / `sha256=9e2449e1...`）：强语音切片 `512` 样本（`32 ms`）、`80 ms`（`1,280`）、`120 ms`（`1,920`）、`150 ms`（`2,400`）均 `run>=0.35 = 0`；`199 ms`（`3,184`）与 `200 ms`（`3,200`）均 `run>=0.35 = 1`；中段 `199 ms` `[19200..22384)` 尾补零后仅 `run>=0.35 = 3`（均不足 `ceil(0.15*16000/512)=5` 连续帧）。旧实现在未知语向或已指定语向短窗上收到空检出即永久标 `SILENCE_NO_SPEECH` | 不改全局 VAD 参数：`SileroVadEngine` 新增只读 `SileroVadConfigSnapshot` / `currentConfigSnapshot()` 与 `DEFAULT_*` 常量（`release()` 重置）；`PendingAudioCatchUpProcessor` 新增 `SpeechScreenResult`（`SpeechDetected`/`ConfirmedSilence`/`InsufficientCondition`/`Unavailable`/`Error`）与 `ShortVadScreeningPolicy`（`<512` 判 `BELOW_FRAME_SIZE`；数学全零判 `ConfirmedSilence`；`<2,560` 判 `BELOW_MIN_SPEECH_DURATION`；`activeThreshold>defaultThreshold` 判 `ELEVATED_THRESHOLD`；`<13,824` 判 `SHORT_WINDOW_INCONCLUSIVE`）；未知语向条件不足停泊 `PENDING_AUDIO` / `VAD_INSUFFICIENT_CONDITION:*`（不重复加载/筛查，避免无限重试），异常与不可用独立留痕 `VAD_ERROR:*` / `VAD_UNAVAILABLE:*` 且可重试（`CancellationException` 继续上抛）；人工指定语向后若仅条件不足则对原始目标区间做独立 ASR，空结果记 `SHORT_BELOW_STANDALONE_ASR_BLANK` | `U01 ShortVadScreeningPolicy distinguishes below-frame min-speech short-window elevated-threshold silence and speech on real WAV slices`、`U01 short real-speech range with empty VAD stays PENDING_AUDIO until user assigns lang and never misclassifies as silence`、`U01 VAD detector error unavailable and cancellation stay distinct and retryable for unknown and assigned langs`、`U01 elevated outdoor threshold retries when default returns and explicit digital silence stays silent idempotently`、`T03 short unreconciled spans below 200ms are classified, preserved, and idempotent across cold-start recovery`（增强重复恢复断言） | **修复前**：非零短语音切片收到空检出被永久误标 `SILENCE_NO_SPEECH`，检测器异常/不可用/活跃录音混同为 `null`。**修复后**：精确区分五类结果；`<512` 记 `SHORT_TOO_SHORT_FOR_STANDALONE_ASR`，`80/120/150/199/200 ms` 未知语向停泊 `PENDING_AUDIO` 且零重复轮询，人工指定后可独立识别或记 `SHORT_BELOW_STANDALONE_ASR_BLANK`，不生成伪造字幕，不猜测语向，异常/高阈值恢复后可重试 | **真实音频材料**：`sample_da_speech.wav` 只读窗口切片（`160/511/512/513/1280/1920/2400/2560/3184/3200/3216/16000` 及安静尾段 `2400`）+ 本机 Python `onnxruntime` 原始 ONNX 帧概率探针（未运行 `sherpa-onnx` C++ 状态机）。**模拟分支**：JVM 中 `hasSegments`、`Unavailable`/`Error` 与 ASR 返回文本为确定性模拟，**不代表 Android 真实 `SileroVadEngine` 准确率或检出率** | Android `sherpa-onnx-2.0.3.aar` 真实 `SileroVadEngine` 在双机上对短语音、室外高阈值 `0.58f` 与冷启动 `detectSegments` 的实际检出/误判率 | `07d5742` |
| **U02：成立** | `ShortIntervalContextPlanner.computeSafeWindow`（`PendingAudioCatchUpProcessor.kt:173-224`）→ `PendingAudioCatchUpProcessor.processSession`（`L733-833`）→ `PendingDecodeOutput(text, confidence)`（`L36-39`，无词级对齐时间戳） | 1. 乐观黑名单先向外扩窗 `±250 ms`，周边无任何已确认语向记录时仍扩入无归属音频；2. 仅阻断 `PENDING_AUDIO && sourceLang==null`，漏掉 `BLANK_OR_FAILED`/`COMMITTED` 等缺语向记录；3. 忽略与 `[targetStart, targetEnd)` 部分重叠的禁止边界，及 `selfRangeId==null` 时的同位丢音缺口；4. 将扩窗识别全文直接写入原始短区间时间范围，导致仅含邻句文本（`"god morgen"`）或混合文本（`"god morgen tak"`）泄漏；5. 相邻同文精确去重会误删真实重复发言（`"ja"` 后真说 `"ja"`） | 将 `ShortIntervalContextPlanner.computeSafeWindow` 重写为严格正白名单（仅向直接邻接且连续的 `COMMITTED` 同语向记录计算参考窗；将全部处理态的未知/异语向记录、全部真实丢音缺口及部分重叠边界纳入禁止集合）；`ShortContextWindow` 在 `expanded==true` 时强制 `autoCommitAllowed=false`（`NO_WORD_ALIGNMENT_IN_DECODE_OUTPUT`）并提供 `canAutoCommit()`；`PendingAudioCatchUpProcessor` **禁用扩窗识别结果自动提交**，仅加载并解码精确原始目标区间 `[winStart, winEnd)`；移除原相邻同文去重及 `SHORT_DUPLICATE_ADJACENT_UTTERANCE` 常量，保留真实重复短语、相邻字幕与人工修订 | `U02 ShortIntervalContextPlanner enforces strict allowlist across all states loss gaps and partial overlaps`、`U02 processor disables expanded-context auto-commit blocks neighbor leakage preserves genuine repeats edits and idempotency`；更新既有 `T03 ShortIntervalContextPlanner enforces allowlist without unaligned auto-commit and short ranges stay traceable` | **修复前**：无邻接正证据仍扩窗，扩窗全文错位写入短区间，真实重复短语被误删。**修复后**：12 项 U02 必测场景全绿——无正证据零扩窗；未知语向（全态）/异语向/缺口/部分重叠全阻断；仅邻句或混合文本均拦截；真实重复 `"ja"` 完整保留；人工修订邻句完好无损；指定目标语向不推断邻段；重复恢复幂等 | **真实音频材料**：`sample_da_speech.wav` `[1440, 3840)` `2,400` 样本仅作非零输入载体。**模拟分支**：扩窗/目标区间返回文本（`"god morgen"` / `"god morgen tak"` / `"tak"` / `"ja"`）为确定性模拟，用于验证拦截、归属、去重移除与幂等逻辑，**不代表真实 ASR 解码质量** | 真机多语混说紧邻切换时原始短区间单独送入真实 `Pianissimo`/`X-ASR`/`SenseVoice` 的实际输出表现与人工复核体验 | `07d5742` |

> **既有 `T03` 测试两处预期更新说明（严格遵循 §五要求）**：  
> `PendingAudioCatchUpProcessorTest` 中原 `T03 ShortIntervalContextPlanner clamps at language and loss gap boundaries and short ranges stay traceable` 已更名并修正两处被 U02 证伪的旧预期：  
> 1. **原 `L976-978`**：原断言 `[2050, 2180 ms)` 在两侧存在 `[2000, 2050)` 与 `[2180, 2250)` 未归属空白音频时仍扩展为 `[2000, 2250 ms)`；**不成立依据**：违反 U02「无可靠同语向覆盖证据不得扩窗」；**修改后**：断言保持原区间 `[2050, 2180 ms)` 且 `expanded == false`。  
> 2. **原 `L1029-1030`**：原断言 `r_sh_dup`（`[3000, 3150 ms)`）应扩窗读取 `u_adj`（`"ja"`）后按 `SHORT_DUPLICATE_ADJACENT_UTTERANCE` 丢弃；**不成立依据**：违反 U02「禁用无对齐扩窗自动提交、不得按相邻同文误删真实重复」；**修改后**：断言仅解码原始 `2,400` 样本（`"nej"`）并提交至 `[3000, 3150 ms)`，`u_adj` 保持不变，`store.utterances.size == 2`。其余 `r_tiny`、`r_sh_sil`、`r_sh_spk` 断言均完整保留。

---

## 2c. 第四轮专项复核表（T01–T03，保留归档）

> 本轮未在 T01–T03 之外发现新的导致用户数据丢失、错误覆盖、隐私泄漏或正式录音失效的严重问题。前三轮 R01–R06 与 S01–S04 修复成果均完整保留。

| 编号 | 风险成立或不成立的证据 | 实际生产调用链 | 修复前行为 | 修复后行为 | 新增测试名称 | 资源及并发验证结果 | 尚未完成的真机项 | 对应提交 |
|---|---|---|---|---|---|---|---|---|
| **T01** | **成立**：`PendingAudioCatchUpProcessor.kt:211`（未知语向 `RECOVERY_UNVERIFIED` VAD 筛查）与 `L293`（识别路径）在按 `15 s` 分块前调用整段 `loader.loadRangeAudio(sessionId, range)`；`PendingAudioRangeLoader.kt:49` 无 `Long` 溢出及单窗上限；`WavAudioLoader.kt:255-263` `.wav` 分支整文件 `readBytes()`；M4A 循环缺稀疏同步点早期 pre-roll 丢弃守卫 | `CatchUpScheduler.consumeLoop` → `DailySessionCoordinator.runCatchUpRequest` → `PendingAudioCatchUpProcessor.processSession` → `PendingAudioRangeLoader.loadRangeAudio` → `WavAudioLoader.decodeFileSampleWindowTo16kMono` → `AudioWindowSlicer.sliceHalfOpen` | 15/30/60/120 分钟待处理区间先整段分配约 `57.6/115.2/230.4/460.8 MB` 浮点 PCM 数组（不含拼接副本与模型内存）再分块；整文件读取 WAV；超界 `Long` 可能溢出或 OOM | 改按既有 `maxChunkSamples`（`15 s` 工程实现参数）逐窗读取/VAD 筛查/解码/增量持久化/即时释放；已 `COMMITTED` 块在加载前跳过；未知语向长区间命中首段语音立即短路；`PendingAudioRangeLoader` 增加 `30 s` 单窗上限与 `Long` 防溢出；WAV 改 `RandomAccessFile` 精确窗口读取（修复 `bbHdr.getInt(4)`）；M4A 丢弃过早 pre-roll 帧；`AudioWindowSlicer` 增加 `Long > Int.MAX_VALUE` 守卫 | `decodes exact bounded WAV windows via RandomAccessFile and guards Long overflow`、`rejects oversized single-window load requests without decoding and bounds 120m logical scan`、`T01 bounded window loading handles short exact multi tail boundary-speech and boundary-gap`、`T01 logical 15 30 60 120 minute bounded reads never hold full PCM or exceed chunk window`、`T01 unknown-lang 60m VAD screening is bounded and short-circuits on first speech chunk`（并增强既有 `chunk retry` 验证第 0 块不重读音频） | **逻辑测试**（复用单个 15 s `FloatArray`，未分配 460 MB）：15/30/60/120 分钟 `maxReqSamples = 240,000`（15 s）、`maxConcurrentChunks = 1`、总覆盖与块数 `60/120/240/480` 精确一致；60 分钟静音全扫 240 窗、第 101 窗有语音即短路；120 分钟逻辑分段表拒绝整段直调且单段解码 `<= 32,000` 样本。**不代表真实设备内存峰值或 120 分钟长会表现** | 真机长区间补识别实际 RSS/PSS 内存峰值、真实 `MediaCodec` 窗口寻道/重解码开销、120 分钟真实会议验证（4B 后置） | `c5a387a` |
| **T02** | **成立**：`EngineExclusiveArbiter.kt` 原仅含 `NONE / LIVE_SESSION / REFINE_7B / BENCHMARK`；`DailySessionCoordinator.kt:359-363, 3973` 仅做一次性 `!isExclusiveNonLiveActive()` 读取，无租约持有；`BenchmarkLabController.kt:107`（7 入口）与 `MeetingStressTestService.kt:193` 不取消补处理；`SessionRefiner.kt:184` 与补处理无仲裁器互斥；停录释放 `LIVE_SESSION` 未保护 detached 原生退出期 | `CatchUpScheduler.consumeLoop` ↔ `EngineExclusiveArbiter` ↔ `DailySessionCoordinator.startSessionInternal / drainAndFinalizePipelineLocked / applyTrilingualEngineStateLocked`、`OfflineSessionRefiner.refineSession`、`BenchmarkLabController`、`MeetingStressTestService` | 补处理可在通过检查后加载/预热 `1.8B` 期间被 7B 精校或 Benchmark 并发抢占并卸载/替换共享模型；7B/Benchmark 结束后不自动唤醒队列；停录时若有 detached 原生补处理，租约释放后可被抢占 | 复用既有 `EngineExclusiveArbiter` 新增 `EngineOwner.CATCH_UP`、`LiveReservation`、`tryAcquireOrReserveLive()`、`claimReservedLive()`、`cancelLiveReservation()`、`tryTransferToCatchUp()`、`isHeldBy()` 与锁外 `addOnAvailableListener()`（保持 `isExclusiveNonLiveActive()` 仅含 `REFINE_7B || BENCHMARK`，保留 `PriorityEngineGate` 提词插队语义）；`CatchUpScheduler` 锁外取放租约并在全部租约释放后才唤醒 `awaitAllDetached()`；开录优先预订不阻塞采集；停录遇 detached 原子转移 `CATCH_UP`；Benchmark 全入口补充 `invokeOnCompletion` 幂等释放 | `T02 CATCH_UP exclusivity, live reservation preemption, atomic transfer and listener notifications`、`T02 TOCTOU barrier blocks catch-up when 7B acquires after eligibility check and auto-resumes on release`、`T02 catch-up holds arbiter across load and translate, excludes Benchmark and 7B, and handles exceptions`、`T02 live reservation, detached transfer, stale release and live same-session catch-up stay exclusive`、`T02 awaitAllDetached waits until transferred lease release callback finishes outside lock`、`T02 kickIfEligible during Busy return window retries without stranding queued request` | 采用 `CompletableDeferred` / `CountDownLatch` 确定性屏障（零随机 `sleep`）：验证 TOCTOU 阻断与自动恢复、`Busy` 窗口重入无滞留、锁外 `releaseLease` 期间 `awaitAllDetached()` 保持阻塞、模型身份 `1.8B` 一致、同时竞争 `maxConcurrentOwners = 1`、异常无泄漏、live reservation 阻断 7B/Benchmark、原子转移后旧令牌释放无效、同会话补处理无自死锁 | 真机 7B 精校/Benchmark/后台补识别/实时开录并发切换、真实原生推理阻塞耗时与自动开录 `<= 1.0 s` 实测、双机 `PriorityEngineGate` 提词插队实测 | `3daf638`、`0a471c5` |
| **T03** | **成立**：溯源确认 `200 ms`（`3_200` 样本）源自 `31d7757` 的 `finalDurationMs > coveredEndMs + 200L` 毫秒取整容差，并于 `1c8f301` 沿用至 `RecordingSegmentAuditor.computeUnreconciledSpans`（`SessionStorageGuard.kt:246, 1102`），会静默丢弃全部 `< 200 ms` 未对账短区间（低于 200 ms 仍可能含 `ja`/`nej`/`ok` 等短语音，`SileroVadEngine` `minSpeechDuration` 为 150 ms） | `SessionStorageCoordinator.recoverSingleSessionLocked` → `RecordingSegmentAuditor.computeUnreconciledSpans` / `classifyUnreconciledSpan` → `PendingAudioCatchUpProcessor.processSession` → `ShortIntervalContextPlanner.computeSafeWindow` | `< 200 ms` 未对账区间直接被 `.filter { len >= 3_200L }` 静默过滤且无任何对账记录 | 零 Room schema 变更：新增 `PendingAudioReasons.RECOVERY_SHORT_UNVERIFIED`（不纳入 `LOSS_GAP_REASONS`）；`minSpanSamples` 默认改 `1L` 并三分留痕（`< 1 ms` `SUB_MS_TIMESTAMP_ROUNDING` 记 `BLANK_OR_FAILED` 不虚增待处理；`[1 ms, 200 ms)` 记 `PENDING_AUDIO` / `RECOVERY_SHORT_NEEDS_VAD_SCREEN`；`>= 200 ms` 维持 `RECOVERY_UNVERIFIED`）；`ShortIntervalContextPlanner` 仅在同语种、非丢失缺口、非未知语向边界内扩窗最多 `250 ms`（工程实现参数）；`< 512` 样本无法 VAD 判定的记 `SHORT_TOO_SHORT_FOR_STANDALONE_ASR`；同文重叠相邻字幕去重（`SHORT_DUPLICATE_ADJACENT_UTTERANCE`） | `T03 short unreconciled spans below 200ms are classified, preserved, and idempotent across cold-start recovery`、`T03 ShortIntervalContextPlanner clamps at language and loss gap boundaries and short ranges stay traceable` | 覆盖 `< 1 ms`、`[1 ms, 200 ms)`、`== 200 ms`、`> 200 ms`、首尾、双句之间、短促语音、纯静音、紧邻 `DA`/`EN` 边界与紧邻 `ENCODE_QUEUE_DROP` 缺口；重复冷启动恢复零新增行、连续样本合并为单行、未知语向保持 `null` | 真机 `SileroVadEngine` 对短区间（`< 200 ms`）的实际检出率与误判率、真实历史崩溃库冷启动恢复分布 | `c5a387a` |

---

## 3. G01–G18 最新独立判定表（含 U01-A 收尾纠正）

> 严格采用五档允许状态：`已通过` / `本机通过，真机待验证` / `部分通过，仍需补修` / `待项目组确认` / `未通过`。  
> **`G06` 与 `G15` 本机状态**：第五轮复审已确认 `G15` 本机部分允许关闭；随 `U01-A` 在 `1ca1a3c` 修复并通过全仓 `273/273` 单测与静态检查，**`G06` 亦已具备本机关闭条件**；因真实 Android `SileroVadEngine`、强杀/断电回放、真实多语混说与 7B 精校尚未连机验证，两项均保持为 **`本机通过，真机待验证`**。

| 编号 | 检查项 | 阻断范围 | 状态 | 对应提交 | 验证命令与原始输出摘要 | 产物 / 证据路径 |
|---|---|---|---|---|---|---|
| G01 | 基线与完整资产冻结 | 4A | **本机通过，真机待验证** | `322c283`、`7fad602` | 本地清单 385 条及脚本核验匹配；待第一批连机补证旧包备份、可读 DB 与旧版基线 | `A01`、`assets_manifest_v13.json` |
| G02 | 暂停与切源（`DK-V2-03/05`） | 4A | **本机通过，真机待验证** | `31d7757`、`a69af85` | `SessionReliabilityTest` 通过（D05 不自动切麦）；真机 `MediaProjection` 拒绝/撤销待验证 | `SessionReliabilityTest.kt`、`A02` |
| G03 | 外放静音恢复（`DK-V2-01`） | 4A | **本机通过，真机待验证** | `31d7757` | `PlaybackMuteAndEncoderTest` 通过；真机外放取消/蓝牙切换待验证 | `PlaybackMuteAndEncoderTest.kt`、`A02` |
| G04 | 静音期字幕时间轴同步与窗口裁切 | 4A | **本机通过，真机待验证** | `31d7757`、`a69af85`、`7392101`、`873061d`、`1c8f301`、`c5a387a` | `AudioWindowSlicerTest` (7)（含 `RandomAccessFile` 有界 WAV、pre-roll 守卫与 `Long` 防溢出）+ 300 段漂移通过；真实 AAC 累计误差待真机验证 | `AudioWindowSlicer.kt`、`WavAudioLoader.kt` |
| G05 | 停录排空、编码上限、合并完整性与理论预算 | 4A | **本机通过，真机待验证** | `31d7757`、`51c3e07`、`a69af85`、`7392101`、`873061d`、`1c8f301`、`d7fb742` | R01/R05/S01 单测全绿（`4,024 ms` 仍仅作理论预算）；最坏丢音 `< 5 s` 与真实落盘延迟待真机实测 | `SessionStorageGuard.kt`、`PendingRangePersister.kt` |
| G06 | 异常恢复、中间/短未对账区间、有界补识别与清理 | 4A | **本机通过，真机待验证** | `31d7757`、`51c3e07`、`a69af85`、`7392101`、`873061d`、`1c8f301`、`d7fb742`、`c5a387a`、`07d5742`、`1ca1a3c` | **具备本机关闭条件**：`SessionStorageAndRecoveryTest` (14) + `PendingAudioRangeLoaderTest` (14) + `PendingAudioCatchUpProcessorTest` (20) 全绿（含 T01 有界读、T03 `< 200 ms` 三分留痕、U01/U01-A 五态类型化 VAD 筛查、`< 512` 未知语向停泊可发现可指定、防轮询与修订保护）；真实 `SileroVadEngine` 与强杀/断电回放待真机验证 | `SessionStorageGuard.kt`、`PendingAudioRangeLoader.kt`、`PendingAudioCatchUpProcessor.kt` |
| G07 | Room `v4→v5` 迁移（`DK-V4-02`） | 4A | **本机通过，真机待验证** | `d2434da`、`31d7757` | `git diff --stat 31d7757 -- core-data/schemas/` 为空；`sqlite-jdbc` 迁移通过；`core-data-debug-androidTest.apk` = **`74,149,218 B`**；隔离包设备迁移归入**第一批连机补证** | `core-data/schemas/.../{4,5}.json` |
| G08 | 引擎互斥、优先级门控、取消超时与全局租约 | 4A | **本机通过，真机待验证** | `31d7757`、`d7fb742`、`9d22cf5`、`3daf638`、`0a471c5` | `EngineArbiterAndGateTest` + `CatchUpSchedulerTest` (13) 通过（T02 复审已通过；`CATCH_UP` 租约、`LiveReservation`、原子转移、TOCTOU 屏障、`Busy` 唤醒重入、锁外释放排空、`PriorityEngineGate` 保持不变）；真实原生阻塞与自动开录 `<= 1.0 s` 待真机实测 | `EngineExclusiveArbiter.kt`、`CatchUpScheduler.kt` |
| G09 | 英语 TTS 离线 fail-closed | 4A | **本机通过，真机待验证** | `322c283` | `OfflineEnglishTtsPolicyTest` 通过；双机离线包与飞行模式实播待验证 | `OfflineEnglishTtsPlayer.kt` |
| G10 | 两入口与三层口径自检（阶段 1D，`v13.2`） | 新版数字成绩及 5B（不阻断 4A） | **待项目组确认** | `d524b10`、`7fad602`、`7bab556` | **复用第五轮 `39d2bc9` 实测证据**（`git diff --stat 39d2bc9 -- "*.py"` 为空）：`test_p19_common_v13.py` **`11/11 OK`**、`discover test_p19_*.py` **`39 ran OK (skipped=1)`**、`test_p18_common.py` **`39 ran OK (skipped=1)`**。核心 **`8/8`**、金标 **`40/40`**、等价 **`40/40`**、原始 80 错答双模式 **`0/80`**（旧版 `51/80`）、完整过滤入口 **`7/8`**（未放宽 `target_script_failed`） | `A04`、`a04_rescore_diff.json` |
| G11 | `llama_jni`/KV 失步与 NDK 构建（`DK-V3-03/04`） | 4A | **本机通过，真机待验证** | `322c283` | 新鲜 `app-release.apk` 提取 `libllama_jni.so`，`llvm-nm.exe`：**`TOTAL_JAVA=14`、`LLAMA_BRIDGE=6`、`LEAKED_UTF8=0`**；`core-mt/src/main/cpp/` 零 diff；运行期 UTF-8/异常待真机验证 | `jni_utf8_utils.h`、`llama_jni.cpp` |
| G12 | SAF 路径穿越与词库并发（`DK-V4-03`、`DK-V5-01`） | 4A | **已通过** | `322c283` | `ModelRegistrySecurityAndSelectionTest` + `LexiconConcurrencyTest` 通过 | `ModelRegistry.kt`、`core-dictionary` |
| G13 | 长会 `O(n²)` 与语义缓存碰撞（`DK-V2-08`） | 4A | **已通过** | `31d7757`、`322c283` | `UtteranceEntityCache` + `distinctUntilChanged` + `"v2|"` hash 通过 | `SessionSemanticSearchManager.kt` |
| G14 | 清单/推机脚本与选模排序统一 | 4A | **本机通过，真机待验证** | `322c283`、`7fad602` | `assets_manifest_v13.json`、`push_p14_lexicon_trio.ps1` 与跨目录选模单测通过；升级前实际模型路径与 SHA 归入**第一批连机补证** | `A01`、`scripts/push_*.ps1` |
| G15 | 逐段语言归属、跨会话隔离与 7B 精校（D04） | 4A | **本机通过，真机待验证** | `677dbcd`、`a69af85`、`873061d`、`d7fb742`、`c5a387a`、`07d5742` | **本机部分复审允许关闭**：`LanguageBoundaryTest`、`SessionRefinerLanguageIsolationTest`、U02 禁用无对齐扩窗自动提交（正式路径仅解码原始目标区间，`ShortIntervalContextPlanner` 仅作辅助计算与测试）与 `CatchUpSchedulerTest` 通过；真机多语混说与 7B 精校待验证 | `A03`、`PendingAudioCatchUpProcessor.kt` |
| G16 | 丹麦语预处理隔离与跨端对齐 | 4A | **已通过** | `677dbcd`、`d524b10`、`7fad602` | 9 处旧入口、3 处 raw prompt、14 处 `.translate(` 核对完毕，两份夹具 `100%` 对齐 | `A03` |
| G17 | 过热保护状态机、有界补处理、队列防饿与互斥（Q3） | 4A | **本机通过，真机待验证** | `270f9c3`、`a69af85`、`873061d`、`d7fb742`、`9d22cf5`、`c5a387a`、`3daf638`、`0a471c5`、`07d5742`、`1ca1a3c` | `SessionPowerThermalPolicyTest`、`CatchUpSchedulerTest` (13)、`PendingAudioCatchUpProcessorTest` (20) 全绿（T01/T02 复审已通过；有界 15 s 窗、全局 `CATCH_UP` 租约与防饿/唤醒竞态修复、`isCalibrated=false`、U01/U01-A 防无谓重试轮询）；双机真机内存峰值/温控组合与阈值标定待验证 | `SessionPowerThermalPolicy.kt`、`CatchUpScheduler.kt`、`PendingAudioCatchUpProcessor.kt` |
| G18 | APK 构建与离线权限 | 4A | **已通过** | 全部 | 新鲜 `app-release.apk` = **`24,746,106 B`（`23.60 MiB < 60 MiB`）**，`sha256=812222a99c76bf0b19ade59c736917ae29282a1c37aad2267e5710d8b45c5858`；`BAD_PERMS_AAPT2=0`、`BAD_PERMS_MERGED=0`、`BAD_RELEASE_DEPS=0`、`BAD_DEBUG_DEPS=0` | `app/build/outputs/apk/release/app-release.apk` |

### 汇总统计
- **全仓 Gradle JUnit**：**`tests=273, failures=0, errors=0, skipped=0`**（保持基线 `273` 项，更新强化既有 `T03` 与 `U01` 测试，无删除或放宽断言）
  - `app=10` · `core-asr=11` · `core-audio=25` · `core-danish-nlp=10` · `core-data=42` · `core-dictionary=36` · `core-mt=34` · `core-ui=12` · `feature-benchmark=2` · `feature-dictionary=2` · `feature-overlay=8` · `feature-review=8` · `feature-session=73`
- **Python 回归（复用第五轮 `39d2bc9` 实测证据，`*.py` 零改动）**：`test_p19_common_v13.py` **`11/11 OK` (`0.874s`)** · `discover test_p19_*.py` **`39 ran OK (skipped=1, 7.042s)`** · `test_p18_common.py` **`39 ran OK (skipped=1, 1.540s)`**
- **G01–G18 状态分布**：**`已通过` `4` 项**（G12、G13、G16、G18） · **`本机通过，真机待验证` `13` 项**（G01–G09、G11、G14、G15、G17） · **`待项目组确认` `1` 项**（G10） · **`部分通过，仍需补修` `0` 项** · **`未通过` `0` 项**

### 最新构建产物指纹

| 产物 | 字节数 | SHA-256 |
|---|---:|---|
| `app/build/outputs/apk/release/app-release.apk` | `24,746,106`（`23.60 MiB`） | `812222a99c76bf0b19ade59c736917ae29282a1c37aad2267e5710d8b45c5858` |
| `app/build/outputs/apk/debug/app-debug.apk` | `40,077,041`（`38.22 MiB`） | `2879231fa5d400dd880fe334669554d7a32aa93b9e2964fb511a1a6f31ca366a` |
| `core-data/build/outputs/apk/androidTest/debug/core-data-debug-androidTest.apk` | `74,149,218`（`70.71 MiB`） | `753eb75403feb68e669f2923c554c507fa2d36a303eba2e0e99df96f3cd634bb` |

### G11 `libllama_jni.so` 导出符号原始输出（提取自最新 `app-release.apk`）

```text
JNI lib/arm64-v8a/libllama_jni.so: TOTAL_JAVA=14 LLAMA_BRIDGE=6 LEAKED_UTF8=0
  0000000000150290 T Java_com_dkapp_mt_LlamaBridge_nativeInit
  0000000000152e0c T Java_com_dkapp_mt_LlamaBridge_nativeRelease
  0000000000150780 T Java_com_dkapp_mt_LlamaBridge_nativeSetThreads
  000000000015109c T Java_com_dkapp_mt_LlamaBridge_nativeTranslate
  0000000000152e84 T Java_com_dkapp_mt_LlamaBridge_nativeTrimMemory
  00000000001507b4 T Java_com_dkapp_mt_LlamaBridge_nativeWarmupPrefix
```

### G18 权限与依赖校验原始输出（最新 `app-release.apk`）

```text
package: com.dkapp
uses-permission: name='android.permission.RECORD_AUDIO'
uses-permission: name='android.permission.FOREGROUND_SERVICE'
uses-permission: name='android.permission.FOREGROUND_SERVICE_MICROPHONE'
uses-permission: name='android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION'
uses-permission: name='android.permission.WAKE_LOCK'
uses-permission: name='android.permission.POST_NOTIFICATIONS'
uses-permission: name='android.permission.VIBRATE'
uses-permission: name='android.permission.SYSTEM_ALERT_WINDOW'
permission: com.dkapp.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION
uses-permission: name='com.dkapp.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION'
BAD_PERMS_AAPT2=0
MERGED_MANIFEST_EXISTS=True BAD_PERMS_MERGED=0
BAD_RELEASE_DEPS=0 BAD_DEBUG_DEPS=0
```

---

## 4. 验证阶段归属表（维持不变）

> **重要说明**：`com.dkapp.data.test` 隔离测试包设备迁移与安全历史数据库副本迁移**均属第一批连机补证，不需要先升级正式应用 `com.dkapp`**。

1. **第一批本机验证（本轮已完成）**：
   - 已授权代码补修（R01–R06、S01–S04、T01–T03、U01–U02）、JVM 单测（`273/273`）、故障注入与确定性并发屏障测试、全仓编译与 APK 构建、静态权限/依赖/JNI 符号检查、SQLite 历史结构迁移测试（`sqlite-jdbc`）及 Python 评测回归。
2. **第一批连机补证（当前不执行）**：
   - 双机旧版签名 APK 及可读数据副本备份可行性（若 `run-as com.dkapp` 不可用须立即停顿报备）。
   - R1–R4 旧版短测与 15 分钟并发压测基线。
   - 升级前双机实际模型路径与 SHA-256 核验。
   - **`com.dkapp.data.test` 隔离测试包的设备端 Room `v4→v5` 迁移验证**。
   - **可获得的安全历史数据库副本迁移验证**。
3. **第二批正式升级后验证（待放行后执行）**：
   - 修复版正式应用双机双档升级。
   - 实际录音、真实 `MediaCodec` AAC 编解码延迟及累计时间轴、自动开录 `<= 1.0 s` 实测。
   - 正式应用强杀、冷启动恢复、断电模拟、`fsync` 故障及异常恢复最坏丢音 **`< 5 s`** 实测。
   - 双机温控（`ThermalHysteresisConfig` 标定，`isCalibrated = false`）、切语与 7B 精校隔离、权限、外放静音恢复、离线 TTS 实播及引擎互斥/原生取消阻塞实测。
   - 正式 4A 与 5A 判定。
4. **后续 4B（本批严禁启动）**：
   - 120 分钟真实会议压测及现场声学验证。
   - 5B 完整签收。

---

## 5. 已确认口径、性能指标与待项目组决定事项

- **维持不变的性能与指标口径（§五冻结）**：
  - 丹麦语指定 5 秒样本：`decodeMs < 300 ms` 且 `RTF < 0.06` 要求不变；
  - 内存 `3.5 GB` 与 `Q4_K_M` 首字 `150 ms` 维持 `v1.3.1` 分阶段比较决定；
  - `4,024 ms` 仍为**理论未持久化预算**，异常恢复最坏丢音严格 `< 5 s` 仍待真机实测；
  - G10 维持三层独立报告（核心 `8/8`、金标 `40/40`、等价 `40/40`、80 条错答双模式 `0/80` 放行、完整入口 `7/8`），未放宽 `target_script_failed`，**不以 P19.2 / P19.3 历史成绩代替 P8 数字质量**，本次未补采 P8 新预测。
- **需项目组共同决定**：
  1. G10 超短句过滤口径（`Vi ses halv 4.` → `3:30见。` 命中 `scripts/p18_common.py:1018-1027` `target_script_ok`）。
  2. P8 `nc_40` 逐题预测后续补采时机。
  3. 三类待定事项保持未决（含 `sample_da_speech.wav` 维持 `85,756` 帧原件未截取、`待定二` 及 `release` 包备份方案）。

**本 `U01-A` 本机收尾纠正交审包提交完毕，立即停止并等待总管复审及明确书面指示。**
