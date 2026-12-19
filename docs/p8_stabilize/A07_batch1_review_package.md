# A07：P8 稳定化「第一批（阶段 0 → 阶段 3）」第四轮专项补修复审交审包

> **强制暂停声明**：针对第四轮复核提出的 **T01–T03** 三项专项风险已完成独立核查（全部确认成立）、专项补修、全量本机验证与文档更新。按授权边界规定，**本包提交后立即暂停，未连接或操作目标真机、未升级双机正式应用、未清空或降级用户数据库、未启动第二批（阶段 4A / 5A）或 4B / 5B、未安排 120 分钟测试、未训练或更换模型、未晋级 P19.3 v4、未访问新盲测集、未执行 `git push`**，等待总管与项目组书面复审。  
> **基线核验说明**：启动时当前分支即位于 `codex/p8-stabilize`，`HEAD = 4d1c0797a0312de773501f44caaab504b80ecf95`（19 个既有本地提交，未切换或改写历史）；`AGENTS.md` 不存在。`PROJECT_MEMORY.md`（`168,052 B` / `190e6d9b...`）与 `docs/p19_data_curation_spec.md`（`15,524 B` / `1799f117...`）逐字节保持未改未暂存。

---

## 1. Git 与只读资产指纹

- **当前分支**：`codex/p8-stabilize`（原地创建于基线 `codex/projectplan` = `2e0a93e21ec6dce6eb2d87e636317deb915fa4c9`；**零历史改写**，未执行 `rebase`/`amend`/`reset`/`git push`）
- **子模块 `third_party/llama.cpp`**：`7258196bf3df9cd7d78e8a00111f5412cf8c55da`（干净，未执行 `git submodule update --force`）
- **Room Schema 保护**：`git diff --stat 31d7757 -- core-data/schemas/` 为空（历史 v4 与当前 v5 结构零修改）
- **上游评测与 C++ 保护**：`git diff --stat scripts/p18_common.py` 为空；`git diff --stat scripts/p19_common_v13.py` 为空；`git diff --stat 322c283 -- core-mt/src/main/cpp/` 为空
- **本批完整提交序列**（`codex/projectplan..HEAD`，共 **24** 个提交）：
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
  24. *本提交* — `docs(p8): refresh A02 and A07 after Round 4 final race audit` *(第四轮复核加修)*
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

## 2. 第四轮专项复核表（T01–T03）

> 本轮未在 T01–T03 之外发现新的导致用户数据丢失、错误覆盖、隐私泄漏或正式录音失效的严重问题。前三轮 R01–R06 与 S01–S04 修复成果均完整保留。

| 编号 | 风险成立或不成立的证据 | 实际生产调用链 | 修复前行为 | 修复后行为 | 新增测试名称 | 资源及并发验证结果 | 尚未完成的真机项 | 对应提交 |
|---|---|---|---|---|---|---|---|---|
| **T01** | **成立**：`PendingAudioCatchUpProcessor.kt:211`（未知语向 `RECOVERY_UNVERIFIED` VAD 筛查）与 `L293`（识别路径）在按 `15 s` 分块前调用整段 `loader.loadRangeAudio(sessionId, range)`；`PendingAudioRangeLoader.kt:49` 无 `Long` 溢出及单窗上限；`WavAudioLoader.kt:255-263` `.wav` 分支整文件 `readBytes()`；M4A 循环缺稀疏同步点早期 pre-roll 丢弃守卫 | `CatchUpScheduler.consumeLoop` → `DailySessionCoordinator.runCatchUpRequest` → `PendingAudioCatchUpProcessor.processSession` → `PendingAudioRangeLoader.loadRangeAudio` → `WavAudioLoader.decodeFileSampleWindowTo16kMono` → `AudioWindowSlicer.sliceHalfOpen` | 15/30/60/120 分钟待处理区间先整段分配约 `57.6/115.2/230.4/460.8 MB` 浮点 PCM 数组（不含拼接副本与模型内存）再分块；整文件读取 WAV；超界 `Long` 可能溢出或 OOM | 改按既有 `maxChunkSamples`（`15 s` 工程实现参数）逐窗读取/VAD 筛查/解码/增量持久化/即时释放；已 `COMMITTED` 块在加载前跳过；未知语向长区间命中首段语音立即短路；`PendingAudioRangeLoader` 增加 `30 s` 单窗上限与 `Long` 防溢出；WAV 改 `RandomAccessFile` 精确窗口读取（修复 `bbHdr.getInt(4)`）；M4A 丢弃过早 pre-roll 帧；`AudioWindowSlicer` 增加 `Long > Int.MAX_VALUE` 守卫 | `decodes exact bounded WAV windows via RandomAccessFile and guards Long overflow`、`rejects oversized single-window load requests without decoding and bounds 120m logical scan`、`T01 bounded window loading handles short exact multi tail boundary-speech and boundary-gap`、`T01 logical 15 30 60 120 minute bounded reads never hold full PCM or exceed chunk window`、`T01 unknown-lang 60m VAD screening is bounded and short-circuits on first speech chunk`（并增强既有 `chunk retry` 验证第 0 块不重读音频） | **逻辑测试**（复用单个 15 s `FloatArray`，未分配 460 MB）：15/30/60/120 分钟 `maxReqSamples = 240,000`（15 s）、`maxConcurrentChunks = 1`、总覆盖与块数 `60/120/240/480` 精确一致；60 分钟静音全扫 240 窗、第 101 窗有语音即短路；120 分钟逻辑分段表拒绝整段直调且单段解码 `<= 32,000` 样本。**不代表真实设备内存峰值或 120 分钟长会表现** | 真机长区间补识别实际 RSS/PSS 内存峰值、真实 `MediaCodec` 窗口寻道/重解码开销、120 分钟真实会议验证（4B 后置） | `c5a387a` |
| **T02** | **成立**：`EngineExclusiveArbiter.kt` 原仅含 `NONE / LIVE_SESSION / REFINE_7B / BENCHMARK`；`DailySessionCoordinator.kt:359-363, 3973` 仅做一次性 `!isExclusiveNonLiveActive()` 读取，无租约持有；`BenchmarkLabController.kt:107`（7 入口）与 `MeetingStressTestService.kt:193` 不取消补处理；`SessionRefiner.kt:184` 与补处理无仲裁器互斥；停录释放 `LIVE_SESSION` 未保护 detached 原生退出期 | `CatchUpScheduler.consumeLoop` ↔ `EngineExclusiveArbiter` ↔ `DailySessionCoordinator.startSessionInternal / drainAndFinalizePipelineLocked / applyTrilingualEngineStateLocked`、`OfflineSessionRefiner.refineSession`、`BenchmarkLabController`、`MeetingStressTestService` | 补处理可在通过检查后加载/预热 `1.8B` 期间被 7B 精校或 Benchmark 并发抢占并卸载/替换共享模型；7B/Benchmark 结束后不自动唤醒队列；停录时若有 detached 原生补处理，租约释放后可被抢占 | 复用既有 `EngineExclusiveArbiter` 新增 `EngineOwner.CATCH_UP`、`LiveReservation`、`tryAcquireOrReserveLive()`、`claimReservedLive()`、`cancelLiveReservation()`、`tryTransferToCatchUp()`、`isHeldBy()` 与锁外 `addOnAvailableListener()`（保持 `isExclusiveNonLiveActive()` 仅含 `REFINE_7B || BENCHMARK`，保留 `PriorityEngineGate` 提词插队语义）；`CatchUpScheduler` 锁外取放租约并在全部租约释放后才唤醒 `awaitAllDetached()`；开录优先预订不阻塞采集；停录遇 detached 原子转移 `CATCH_UP`；Benchmark 全入口补充 `invokeOnCompletion` 幂等释放 | `T02 CATCH_UP exclusivity, live reservation preemption, atomic transfer and listener notifications`、`T02 TOCTOU barrier blocks catch-up when 7B acquires after eligibility check and auto-resumes on release`、`T02 catch-up holds arbiter across load and translate, excludes Benchmark and 7B, and handles exceptions`、`T02 live reservation, detached transfer, stale release and live same-session catch-up stay exclusive`、`T02 awaitAllDetached waits until transferred lease release callback finishes outside lock`、`T02 kickIfEligible during Busy return window retries without stranding queued request` | 采用 `CompletableDeferred` / `CountDownLatch` 确定性屏障（零随机 `sleep`）：验证 TOCTOU 阻断与自动恢复、`Busy` 窗口重入无滞留、锁外 `releaseLease` 期间 `awaitAllDetached()` 保持阻塞、模型身份 `1.8B` 一致、同时竞争 `maxConcurrentOwners = 1`、异常无泄漏、live reservation 阻断 7B/Benchmark、原子转移后旧令牌释放无效、同会话补处理无自死锁 | 真机 7B 精校/Benchmark/后台补识别/实时开录并发切换、真实原生推理阻塞耗时与自动开录 `<= 1.0 s` 实测、双机 `PriorityEngineGate` 提词插队实测 | `3daf638`、`0a471c5` |
| **T03** | **成立**：溯源确认 `200 ms`（`3_200` 样本）源自 `31d7757` 的 `finalDurationMs > coveredEndMs + 200L` 毫秒取整容差，并于 `1c8f301` 沿用至 `RecordingSegmentAuditor.computeUnreconciledSpans`（`SessionStorageGuard.kt:246, 1102`），会静默丢弃全部 `< 200 ms` 未对账短区间（低于 200 ms 仍可能含 `ja`/`nej`/`ok` 等短语音，`SileroVadEngine` `minSpeechDuration` 为 150 ms） | `SessionStorageCoordinator.recoverSingleSessionLocked` → `RecordingSegmentAuditor.computeUnreconciledSpans` / `classifyUnreconciledSpan` → `PendingAudioCatchUpProcessor.processSession` → `ShortIntervalContextPlanner.computeSafeWindow` | `< 200 ms` 未对账区间直接被 `.filter { len >= 3_200L }` 静默过滤且无任何对账记录 | 零 Room schema 变更：新增 `PendingAudioReasons.RECOVERY_SHORT_UNVERIFIED`（不纳入 `LOSS_GAP_REASONS`）；`minSpanSamples` 默认改 `1L` 并三分留痕（`< 1 ms` `SUB_MS_TIMESTAMP_ROUNDING` 记 `BLANK_OR_FAILED` 不虚增待处理；`[1 ms, 200 ms)` 记 `PENDING_AUDIO` / `RECOVERY_SHORT_NEEDS_VAD_SCREEN`；`>= 200 ms` 维持 `RECOVERY_UNVERIFIED`）；`ShortIntervalContextPlanner` 仅在同语种、非丢失缺口、非未知语向边界内扩窗最多 `250 ms`（工程实现参数）；`< 512` 样本无法 VAD 判定的记 `SHORT_TOO_SHORT_FOR_STANDALONE_ASR`；同文重叠相邻字幕去重（`SHORT_DUPLICATE_ADJACENT_UTTERANCE`） | `T03 short unreconciled spans below 200ms are classified, preserved, and idempotent across cold-start recovery`、`T03 ShortIntervalContextPlanner clamps at language and loss gap boundaries and short ranges stay traceable` | 覆盖 `< 1 ms`、`[1 ms, 200 ms)`、`== 200 ms`、`> 200 ms`、首尾、双句之间、短促语音、纯静音、紧邻 `DA`/`EN` 边界与紧邻 `ENCODE_QUEUE_DROP` 缺口；重复冷启动恢复零新增行、连续样本合并为单行、未知语向保持 `null` | 真机 `SileroVadEngine` 对短区间（`< 200 ms`）的实际检出率与误判率、真实历史崩溃库冷启动恢复分布 | `c5a387a` |

---

## 3. G01–G18 第四轮独立判定表

> 严格采用五档允许状态：`已通过` / `本机通过，真机待验证` / `部分通过，仍需补修` / `待项目组确认` / `未通过`。

| 编号 | 检查项 | 阻断范围 | 状态 | 对应提交 | 验证命令与原始输出摘要 | 产物 / 证据路径 |
|---|---|---|---|---|---|---|
| G01 | 基线与完整资产冻结 | 4A | **本机通过，真机待验证** | `322c283`、`7fad602` | 本地清单 385 条及脚本核验匹配；待第一批连机补证旧包备份、可读 DB 与旧版基线 | `A01`、`assets_manifest_v13.json` |
| G02 | 暂停与切源（`DK-V2-03/05`） | 4A | **本机通过，真机待验证** | `31d7757`、`a69af85` | `SessionReliabilityTest` 通过（D05 不自动切麦）；真机 `MediaProjection` 拒绝/撤销待验证 | `SessionReliabilityTest.kt`、`A02` |
| G03 | 外放静音恢复（`DK-V2-01`） | 4A | **本机通过，真机待验证** | `31d7757` | `PlaybackMuteAndEncoderTest` 通过；真机外放取消/蓝牙切换待验证 | `PlaybackMuteAndEncoderTest.kt`、`A02` |
| G04 | 静音期字幕时间轴同步与窗口裁切 | 4A | **本机通过，真机待验证** | `31d7757`、`a69af85`、`7392101`、`873061d`、`1c8f301`、`c5a387a` | `AudioWindowSlicerTest` (7)（含 `RandomAccessFile` 有界 WAV、pre-roll 守卫与 `Long` 防溢出）+ 300 段漂移通过；真实 AAC 累计误差待真机验证 | `AudioWindowSlicer.kt`、`WavAudioLoader.kt` |
| G05 | 停录排空、编码上限、合并完整性与理论预算 | 4A | **本机通过，真机待验证** | `31d7757`、`51c3e07`、`a69af85`、`7392101`、`873061d`、`1c8f301`、`d7fb742` | R01/R05/S01 单测全绿（`4,024 ms` 仍仅作理论预算）；最坏丢音 `< 5 s` 与真实落盘延迟待真机实测 | `SessionStorageGuard.kt`、`PendingRangePersister.kt` |
| G06 | 异常恢复、中间/短未对账区间、有界补识别与清理 | 4A | **本机通过，真机待验证** | `31d7757`、`51c3e07`、`a69af85`、`7392101`、`873061d`、`1c8f301`、`d7fb742`、`c5a387a` | `SessionStorageAndRecoveryTest` (14) + `PendingAudioRangeLoaderTest` (14) + `PendingAudioCatchUpProcessorTest` (14) 全绿（含 T01 有界读与 T03 `< 200 ms` 三分留痕）；真机强杀/断电回放与真实 VAD 筛查待验证 | `SessionStorageGuard.kt`、`PendingAudioRangeLoader.kt`、`PendingAudioCatchUpProcessor.kt` |
| G07 | Room `v4→v5` 迁移（`DK-V4-02`） | 4A | **本机通过，真机待验证** | `d2434da`、`31d7757` | `git diff --stat 31d7757 -- core-data/schemas/` 为空；`sqlite-jdbc` 迁移通过；`core-data-debug-androidTest.apk` = **`74,149,218 B`**；隔离包设备迁移归入**第一批连机补证** | `core-data/schemas/.../{4,5}.json` |
| G08 | 引擎互斥、优先级门控、取消超时与全局租约 | 4A | **本机通过，真机待验证** | `31d7757`、`d7fb742`、`9d22cf5`、`3daf638`、`0a471c5` | `EngineArbiterAndGateTest` + `CatchUpSchedulerTest` (13) 通过（`CATCH_UP` 租约、`LiveReservation`、原子转移、TOCTOU 屏障、`Busy` 唤醒重入、锁外释放排空、`PriorityEngineGate` 保持不变）；真实原生阻塞与自动开录 `<= 1.0 s` 待真机实测 | `EngineExclusiveArbiter.kt`、`CatchUpScheduler.kt` |
| G09 | 英语 TTS 离线 fail-closed | 4A | **本机通过，真机待验证** | `322c283` | `OfflineEnglishTtsPolicyTest` 通过；双机离线包与飞行模式实播待验证 | `OfflineEnglishTtsPlayer.kt` |
| G10 | 两入口与三层口径自检（阶段 1D，`v13.2`） | 新版数字成绩及 5B（不阻断 4A） | **待项目组确认** | `d524b10`、`7fad602`、`7bab556` | `test_p19_common_v13.py` **`11/11 OK`**；`discover test_p19_*.py` **`39 ran OK (skipped=1)`**；`test_p18_common.py` **`39 ran OK (skipped=1)`**。核心 **`8/8`**、金标 **`40/40`**、等价 **`40/40`**、原始 80 错答双模式 **`0/80`**（旧版 `51/80`）、完整过滤入口 **`7/8`**（未放宽 `target_script_failed`） | `A04`、`a04_rescore_diff.json` |
| G11 | `llama_jni`/KV 失步与 NDK 构建（`DK-V3-03/04`） | 4A | **本机通过，真机待验证** | `322c283` | 新鲜 `app-release.apk` 提取 `libllama_jni.so`，`llvm-nm.exe`：**`TOTAL_JAVA=14`、`LLAMA_BRIDGE=6`、`LEAKED_UTF8=0`**；`core-mt/src/main/cpp/` 零 diff；运行期 UTF-8/异常待真机验证 | `jni_utf8_utils.h`、`llama_jni.cpp` |
| G12 | SAF 路径穿越与词库并发（`DK-V4-03`、`DK-V5-01`） | 4A | **已通过** | `322c283` | `ModelRegistrySecurityAndSelectionTest` + `LexiconConcurrencyTest` 通过 | `ModelRegistry.kt`、`core-dictionary` |
| G13 | 长会 `O(n²)` 与语义缓存碰撞（`DK-V2-08`） | 4A | **已通过** | `31d7757`、`322c283` | `UtteranceEntityCache` + `distinctUntilChanged` + `"v2|"` hash 通过 | `SessionSemanticSearchManager.kt` |
| G14 | 清单/推机脚本与选模排序统一 | 4A | **本机通过，真机待验证** | `322c283`、`7fad602` | `assets_manifest_v13.json`、`push_p14_lexicon_trio.ps1` 与跨目录选模单测通过；升级前实际模型路径与 SHA 归入**第一批连机补证** | `A01`、`scripts/push_*.ps1` |
| G15 | 逐段语言归属、跨会话隔离与 7B 精校（D04） | 4A | **本机通过，真机待验证** | `677dbcd`、`a69af85`、`873061d`、`d7fb742`、`c5a387a` | `LanguageBoundaryTest`、`SessionRefinerLanguageIsolationTest`、`ShortIntervalContextPlanner`（不跨语向/未知语向/缺口边界）与 `CatchUpSchedulerTest` 通过；真机多语混说与 7B 精校待验证 | `A03`、`PendingAudioCatchUpProcessor.kt` |
| G16 | 丹麦语预处理隔离与跨端对齐 | 4A | **已通过** | `677dbcd`、`d524b10`、`7fad602` | 9 处旧入口、3 处 raw prompt、14 处 `.translate(` 核对完毕，两份夹具 `100%` 对齐 | `A03` |
| G17 | 过热保护状态机、有界补处理、队列防饿与互斥（Q3） | 4A | **本机通过，真机待验证** | `270f9c3`、`a69af85`、`873061d`、`d7fb742`、`9d22cf5`、`c5a387a`、`3daf638`、`0a471c5` | `SessionPowerThermalPolicyTest`、`CatchUpSchedulerTest` (13)、`PendingAudioCatchUpProcessorTest` (14) 全绿（有界 15 s 窗、逻辑 15/30/60/120 分钟测试、全局 `CATCH_UP` 租约与防饿/唤醒竞态修复、`isCalibrated=false`）；双机真机内存峰值/温控组合与阈值标定待验证 | `SessionPowerThermalPolicy.kt`、`CatchUpScheduler.kt`、`PendingAudioCatchUpProcessor.kt` |
| G18 | APK 构建与离线权限 | 4A | **已通过** | 全部 | 新鲜 `app-release.apk` = **`24,745,190 B`（`23.60 MiB < 60 MiB`）**，`sha256=7f07a84a6955bb889bca3f46fec91c67ff514416aae23046d7b5eff4257be9a4`；`BAD_PERMS_AAPT2=0`、`BAD_PERMS_MERGED=0`、`BAD_RELEASE_DEPS=0`、`BAD_DEBUG_DEPS=0` | `app/build/outputs/apk/release/app-release.apk` |

### 汇总统计
- **全仓 Gradle JUnit**：**`tests=267, failures=0, errors=0, skipped=0`**（较第三轮 `254` 新增 `13` 项确定性测试）
  - `app=10` · `core-asr=11` · `core-audio=25` · `core-danish-nlp=10` · `core-data=42` · `core-dictionary=36` · `core-mt=34` · `core-ui=12` · `feature-benchmark=2` · `feature-dictionary=2` · `feature-overlay=8` · `feature-review=8` · `feature-session=67`
- **Python 回归**（Python 文件零 diff，沿用本轮实测结果）：`test_p19_common_v13.py` **`11/11 OK` (`1.326s`)** · `discover test_p19_*.py` **`39 ran OK (skipped=1, 40.182s)`** · `test_p18_common.py` **`39 ran OK (skipped=1, 5.036s)`**
- **G01–G18 状态分布**：**`已通过` `4` 项**（G12、G13、G16、G18） · **`本机通过，真机待验证` `13` 项**（G01–G09、G11、G14、G15、G17） · **`待项目组确认` `1` 项**（G10） · **`部分通过，仍需补修` `0` 项** · **`未通过` `0` 项**

### 最新构建产物指纹

| 产物 | 字节数 | SHA-256 |
|---|---:|---|
| `app/build/outputs/apk/release/app-release.apk` | `24,745,190`（`23.60 MiB`） | `7f07a84a6955bb889bca3f46fec91c67ff514416aae23046d7b5eff4257be9a4` |
| `app/build/outputs/apk/debug/app-debug.apk` | `40,779,150`（`38.89 MiB`） | `0940e1a335fa6b51bc4bf270892a496cf17de77a011bebb8bd72930e2de5a486` |
| `core-data/build/outputs/apk/androidTest/debug/core-data-debug-androidTest.apk` | `74,149,218`（`70.71 MiB`） | `0c9124465932a6d41b82f69380efb233e36c6119cb640773456d57a457769e61` |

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
   - 已授权代码补修（R01–R06、S01–S04、T01–T03）、JVM 单测（`267/267`）、故障注入与确定性并发屏障测试、全仓编译与 APK 构建、静态权限/依赖/JNI 符号检查、SQLite 历史结构迁移测试（`sqlite-jdbc`）及 Python 评测回归。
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

**本第四轮专项补修复审包提交完毕，立即停止并等待总管与项目组复审及明确书面指示。**
