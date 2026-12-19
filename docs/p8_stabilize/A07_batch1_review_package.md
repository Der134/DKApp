# A07：P8 稳定化「第一批（阶段 0 → 阶段 3）」第三轮专项补修复审交审包

> **强制暂停声明**：针对第三轮复核提出的 **S01–S04** 四项生产调用链风险已完成独立核查（全部确认成立）、专项补修、评审边界加固、全量本机验证与文档更新。按授权边界规定，**本包提交后立即暂停，未连接或操作目标真机、未升级双机正式应用、未清空或降级用户数据库、未启动第二批（阶段 4A / 5A）或 4B / 5B、未安排 120 分钟测试、未训练或更换模型、未晋级 P19.3 v4、未访问新盲测集、未执行 `git push`**，等待总管与项目组书面复审。  
> **分支基线恢复说明**：本轮启动时工作区检出位于 `main`（`2e0a93e`，reflog 显示外部切换），而 `codex/p8-stabilize` 完整保留于 `83ed13d`（15 个提交）。已执行非强制 `git switch codex/p8-stabilize` 恢复，并核验 `PROJECT_MEMORY.md`（`168,052 B` / `190e6d9b...`）与 `docs/p19_data_curation_spec.md`（`15,524 B` / `1799f117...`）逐字节一致。

---

## 1. Git 与只读资产指纹

- **当前分支**：`codex/p8-stabilize`（原地创建于基线 `codex/projectplan` = `2e0a93e21ec6dce6eb2d87e636317deb915fa4c9`；**零历史改写**，未执行 `rebase`/`amend`/`reset`/`git push`）
- **子模块 `third_party/llama.cpp`**：`7258196bf3df9cd7d78e8a00111f5412cf8c55da`（干净，未执行 `git submodule update --force`）
- **Room Schema 保护**：`git diff 31d7757 -- core-data/schemas/` 为空（`SCHEMA_DIFF_EXIT=0`，历史 v4 与当前 v5 结构零修改）
- **上游评测与 C++ 保护**：`git diff scripts/p18_common.py` 为空；`git diff 322c283 -- core-mt/src/main/cpp/` 为空
- **本批完整提交序列**（`codex/projectplan..HEAD`，共 **19** 个提交）：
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
  19. *本提交* — `docs(p8): refresh A02, A03, A07 for Batch 1 Round 3 remediation (S01-S04)` *(第三轮)*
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

## 2. 第三轮专项补修表（S01–S04）

| 编号 | 是否成立及源码依据 | 修复前行为 | 修复后行为 | 测试名称及结果 | 对应本地提交 | 未完成的真机验证 | 剩余已知限制 |
|---|---|---|---|---|---|---|---|
| **S01** | **成立**（`DailySessionCoordinator.kt:2461-2477` 仅内存记录 `encodeLossGaps` 未持久化且 `minOf(gap, 60s)` 截断时间轴；`PendingAudioRangeLoader.kt:67-75` 读取 `recordedLossGaps` 后未在主 M4A/分段解码路径实际扣除；`PendingAudioCatchUpProcessor.kt` 对 `Partial` 缺严格缩小与深度终止保护；`SessionReviewScreen.kt:526` 将所有 `BLANK_OR_FAILED` 计入缺口） | 补静音后长度/采样数完整的主 M4A 或分段仍可能返 `Ready`；超 60 s 缺口前移采样时间轴；异常 `Partial` 切片存在递归风险；`PLAYBACK_MUTE_SILENCE` / `SPLIT_PARTIAL_COVERAGE` 易混淆为丢音 | 新增 `PcmRingBuffer.advanceSilence` 与 `SegmentedM4aRecorder.advanceTimelineTo` 保持 `>60 s` 真实时间轴；编码/停录末尾丢帧即时调用 `persistRecordingLossGapAsync`；`PendingAudioRangeLoader` 通过 `SampleSpanOps.subtract` 扣除真实丢失区间并二次校验 `isRingBufferCleanForRange`（环缓可靠时可恢复补识别且不抹除磁盘丢音记录）；`PLAYBACK_MUTE_SILENCE` 不视为损失；`Partial` 强制严格缩小且限深 16 层（`PARTIAL_NO_PROGRESS`）；复盘页仅统计 `isLossGapReason` | `SegmentedM4aRecorder advanceTimelineTo preserves true cursor over gap exceeding 60s`、`PcmRingBuffer advanceSilence keeps exact sample alignment under and over capacity`、`subtracts known ENCODE_QUEUE_DROP loss gap even when main M4A and segments are full length`、`handles head middle tail placeholder silence, overlapping gaps, and cross-segment boundary gap`、`ring buffer recovers raw audio when disk has loss gap but rejects dirty ring buffer`、`normal ambient silence and PLAYBACK_MUTE_SILENCE are not treated as recording loss`、`cold start RECOVERED_PARTIAL with main M4A only subtracts persisted loss gap`、`Partial split guard prevents infinite recursion when loader returns non-shrinking slice`（**全部通过**） | `1c8f301`、`d7fb742` | 真实 `MediaCodec` 合成静音与硬件编码队列拥塞、超长缺口实际分段文件合并耗时及最坏丢音 `< 5 s` 实测 | 若进程在 `persistRecordingLossGapAsync` 入库前被强杀，内存瞬态缺口仍需靠冷启动分段审计兜底；`4,024 ms` 仍仅是理论预算 |
| **S02** | **成立**（`DailySessionCoordinator.kt:3769-3830` 无单锁串行化入队/退出，`pollNext()` 空后退出前新入队会滞留；队首历史会话 `B` 遇活跃会话 `A` 会直接 `break` 导致 `A` 饥饿；异常/取消无统一重入队与恢复调度） | 退出窗口并发入队丢失消费；队首 `B` 阻塞队后 `A`；异常吞失或跨会话误用当前活跃会话 `activeGlossaryEntries` / `targetLang` | 新增纯 Kotlin `CatchUpScheduler`（单锁串行化入队/启动/退出、`pollNextEligible` 防 `A` 被 `B` 饥饿、异常/取消自动重入队、`skippedThisPass` 防忙循环）；补处理非活跃历史会话改用纯 Kotlin `parseGlossarySnapshotForCatchUp` 与会话自身 `targetLang`；停录收尾（含合并失败分支）、恢复采集与降温均重新触发调度 | `exit check race barrier never strands concurrently enqueued request`、`concurrent multi-caller enqueue never launches duplicate consumers`、`same and different session enqueues while running are preserved without drops`、`historical session B ahead of active session A never starves A and runs once A ends`、`mid-run exception re-enqueues failed session and continues remaining sessions without busy loop`、`L3 pause and resume stops without busy loop and per-session glossary parser isolates sessions`、`chunk retry skips already committed utterances and rethrows CancellationException`（**全部通过**） | `d7fb742`、`9d22cf5` | 双机高负载下真实后台补处理与录音切换、多会话冷启动持续调度延迟 | 纯 Kotlin `parseGlossarySnapshotForCatchUp` 仅解析 `[{"da":"...","zh":"..."}]` 扁平对象数组（与 `serializeGlossarySnapshot` 写入格式一致） |
| **S03** | **成立**（`DailySessionCoordinator.kt:699-704` 对 `prevCatchUp.cancelAndJoin()` 的 3 s 超时返回值未处理且清空引用；底层虽各有 `limitedParallelism(1)`，但跨引擎 `release()`/`load()` 与 `XAsr` 两步 `load`+`decodeUtterance` 无跨协程保护；同 ASR 切语未等待 detached 退出；非活跃 `ensureMtEngineLoaded` 误置 `mtReady=true`） | 超时后默认旧任务已退出，可能无保护并发操作共享引擎或让新会话卡顿等待旧推理 | `CatchUpScheduler` 明确区分 `IDLE`/`RUNNING`/`CANCEL_REQUESTED`/`DETACHED_NATIVE_BUSY`；`startSessionInternal` 仅等 `150 ms`（超时立即转入 `detachedJobs` 并置 `asrReady=false`/`mtReady=false`，不阻塞开录）；`applyTrilingualEngineStateLocked` 无论 `forceReloadAsr` 真假只要存在 `hasDetachedBusy()` 均先 `awaitAllDetached()` 再 `release()`/`load()`/`warmup`；`ensureMtEngineLoaded` 仅 `updateUiState=true` 时置位 `mtReady=true`；detached token 迟到回调禁改新会话 UI；引擎忙时 `startCommitPipelineLoop` 缩短 ASR 等待至 `1.5 s` 优先登记 `ENGINE_NOT_READY` | `cancel before timeout completes cleanly and preserves request in queue`、`S03 non-cancellable native inference times out as detached busy, blocks unsafe reload, and ignores late callback`（**全部通过**） | `d7fb742`、`9d22cf5` | 真实 JNI/ONNX 原生推理取消阻塞耗时、双机自动开录 `<= 1.0 s` 实测与不同 ASR 引擎真机切换延迟 | 若原生库本身发生永久死锁（永不返回），实时采集录音仍可继续并持久化待处理，但实时 ASR/MT 会保持等待直至进程重启 |
| **S04** | **成立**（`SessionStorageGuard.kt:961-1018` 仅用 `max(endMs)` 计算 `coveredEndMs`，中间未登记有效音频如 `20–40 s` 在后有 `40–60 s` 记录时被漏掉；且复核发现无 `audio_segments` 行但主 M4A 完整时会产生假 `[0, end)` 缺口） | 仅检查尾部，漏掉全部中间未对账有效区间；无分段行完整主 M4A 被误判 `PARTIAL` | 改用 `SampleSpanOps` + `RecordingSegmentAuditor.computeUnreconciledSpans` 按集合差计算全部未对账区间，登记为 `RECOVERY_UNVERIFIED`（`RECOVERY_NEEDS_VAD_SCREEN`，`sourceLang=null`，按时间锚定 `seqIndex`）；修复无分段行但主 M4A 完整无已知丢音时正确判定 `COMPLETE`；空闲期由 `SileroVadEngine.detectSegments` 筛查纯静音（标 `SILENCE_NO_SPEECH`，不生成字幕、不调 ASR）与有语音（保留 `UNKNOWN_SOURCE_LANG_REQUIRES_USER`） | `SampleSpanOps handles overlap, adjacency, clamping and subtraction accurately`、`recoverAll detects middle unreconciled audio before later pending or committed records`、`recoverAll excludes known loss gaps, handles partial overlap, interrupted retry, and unknown-lang full audio`、`RECOVERY_UNVERIFIED screens pure silence without creating subtitles and holds speech with unknown lang`（**全部通过**） | `1c8f301`、`d7fb742` | 真机 `SileroVadEngine` 对恢复音频的实测筛查精度与静音误判率、真实历史崩溃库冷启动恢复 | **Room v5 当前不含 VAD 活动或语向切换时间线表**：数据库单独无法证明历史中间区间是纯静音或属于单一语向，须依赖 `RECOVERY_UNVERIFIED` 经空闲 VAD 筛查与人工指定语向处理 |

---

## 3. G01–G18 第三轮独立判定表

> 严格采用五档允许状态：`已通过` / `本机通过，真机待验证` / `部分通过，仍需补修` / `待项目组确认` / `未通过`。  
> **透明说明**：**G08** 本轮由 `已通过` **收紧**为 **`本机通过，真机待验证`**（因 S03 真实原生推理阻塞耗时与自动开录 `<= 1.0 s` SLA 须在真机实测确认）。

| 编号 | 检查项 | 阻断范围 | 状态 | 对应提交 | 验证命令与原始输出摘要 | 产物 / 证据路径 |
|---|---|---|---|---|---|---|
| G01 | 基线与完整资产冻结 | 4A | **本机通过，真机待验证** | `322c283`、`7fad602` | 本地清单 385 条及脚本核验匹配；待第一批连机补证旧包备份、可读 DB 与旧版基线 | `A01`、`assets_manifest_v13.json` |
| G02 | 暂停与切源（`DK-V2-03/05`） | 4A | **本机通过，真机待验证** | `31d7757`、`a69af85` | `SessionReliabilityTest` 通过（D05 不自动切麦）；真机 `MediaProjection` 拒绝/撤销待验证 | `SessionReliabilityTest.kt`、`A02` |
| G03 | 外放静音恢复（`DK-V2-01`） | 4A | **本机通过，真机待验证** | `31d7757` | `PlaybackMuteAndEncoderTest` 通过；真机外放取消/蓝牙切换待验证 | `PlaybackMuteAndEncoderTest.kt`、`A02` |
| G04 | 静音期字幕时间轴同步与窗口裁切 | 4A | **本机通过，真机待验证** | `31d7757`、`a69af85`、`7392101`、`873061d`、`1c8f301` | `AudioWindowSlicerTest` (6) + 300 段 AAC-LC 漂移 + `>60 s` 游标/环缓静音推进通过；真实 AAC 累计误差待真机验证 | `AudioWindowSlicer.kt`、`SegmentedM4aRecorder.kt` |
| G05 | 停录排空、编码上限、合并完整性与理论预算 | 4A | **本机通过，真机待验证** | `31d7757`、`51c3e07`、`a69af85`、`7392101`、`873061d`、`1c8f301`、`d7fb742` | R01/R05/S01 单测全绿（`4,024 ms` 仍仅作理论预算）；最坏丢音 `< 5 s` 与真实落盘延迟待真机实测 | `SessionStorageGuard.kt`、`PendingRangePersister.kt` |
| G06 | 异常恢复、中间未对账区间、缺口扣除与清理 | 4A | **本机通过，真机待验证** | `31d7757`、`51c3e07`、`a69af85`、`7392101`、`873061d`、`1c8f301`、`d7fb742` | `SessionStorageAndRecoveryTest` (13) + `PendingAudioRangeLoaderTest` (13) + `PendingAudioCatchUpProcessorTest` (10) 全绿；真机强杀/断电回放与真实 VAD 筛查待验证 | `SessionStorageGuard.kt`、`PendingAudioRangeLoader.kt` |
| G07 | Room `v4→v5` 迁移（`DK-V4-02`） | 4A | **本机通过，真机待验证** | `d2434da`、`31d7757` | `git diff 31d7757 -- core-data/schemas/` 为空；`sqlite-jdbc` 迁移通过；`core-data-debug-androidTest.apk` = **`74,149,218 B`**；隔离包设备迁移归入**第一批连机补证** | `core-data/schemas/.../{4,5}.json` |
| G08 | 引擎互斥、优先级门控与取消超时安全 | 4A | **本机通过，真机待验证** | `31d7757`、`d7fb742`、`9d22cf5` | `EngineArbiterAndGateTest` + `CatchUpSchedulerTest` (8) 通过（`DETACHED_NATIVE_BUSY`、同/异引擎切换先 `awaitAllDetached()`、detached `mtReady` 守卫）；真实原生阻塞与自动开录 `<= 1.0 s` 待真机实测 | `EngineExclusiveArbiter.kt`、`CatchUpScheduler.kt` |
| G09 | 英语 TTS 离线 fail-closed | 4A | **本机通过，真机待验证** | `322c283` | `OfflineEnglishTtsPolicyTest` 通过；双机离线包与飞行模式实播待验证 | `OfflineEnglishTtsPlayer.kt` |
| G10 | 两入口与三层口径自检（阶段 1D，`v13.2`） | 新版数字成绩及 5B（不阻断 4A） | **待项目组确认** | `d524b10`、`7fad602`、`7bab556` | `test_p19_common_v13.py` **`11/11 OK`**；`discover test_p19_*.py` **`39 ran OK (skipped=1)`**；`test_p18_common.py` **`39 ran OK (skipped=1)`**。核心 **`8/8`**、金标 **`40/40`**、等价 **`40/40`**、原始 80 错答双模式 **`0/80`**（旧版 `51/80`）、完整过滤入口 **`7/8`**（未放宽 `target_script_failed`） | `A04`、`a04_rescore_diff.json` |
| G11 | `llama_jni`/KV 失步与 NDK 构建（`DK-V3-03/04`） | 4A | **本机通过，真机待验证** | `322c283` | 新鲜 `app-release.apk` 提取 `libllama_jni.so`，`llvm-nm.exe`：**`TOTAL_JAVA=14`、`LLAMA_BRIDGE=6`、`LEAKED_UTF8=0`**；`core-mt/src/main/cpp/` 零 diff；运行期 UTF-8/异常待真机验证 | `jni_utf8_utils.h`、`llama_jni.cpp` |
| G12 | SAF 路径穿越与词库并发（`DK-V4-03`、`DK-V5-01`） | 4A | **已通过** | `322c283` | `ModelRegistrySecurityAndSelectionTest` + `LexiconConcurrencyTest` 通过 | `ModelRegistry.kt`、`core-dictionary` |
| G13 | 长会 `O(n²)` 与语义缓存碰撞（`DK-V2-08`） | 4A | **已通过** | `31d7757`、`322c283` | `UtteranceEntityCache` + `distinctUntilChanged` + `"v2|"` hash 通过 | `SessionSemanticSearchManager.kt` |
| G14 | 清单/推机脚本与选模排序统一 | 4A | **本机通过，真机待验证** | `322c283`、`7fad602` | `assets_manifest_v13.json`、`push_p14_lexicon_trio.ps1` 与跨目录选模单测通过；升级前实际模型路径与 SHA 归入**第一批连机补证** | `A01`、`scripts/push_*.ps1` |
| G15 | 逐段语言归属、跨会话隔离与 7B 精校（D04） | 4A | **本机通过，真机待验证** | `677dbcd`、`a69af85`、`873061d`、`d7fb742` | `LanguageBoundaryTest`、`SessionRefinerLanguageIsolationTest`、`CatchUpSchedulerTest`（`parseGlossarySnapshotForCatchUp` 跨会话隔离、`override` 按请求携带）通过；真机多语混说与 7B 精校待验证 | `A03`、`CatchUpScheduler.kt` |
| G16 | 丹麦语预处理隔离与跨端对齐 | 4A | **已通过** | `677dbcd`、`d524b10`、`7fad602` | 9 处旧入口、3 处 raw prompt、14 处 `.translate(` 核对完毕，两份夹具 `100%` 对齐 | `A03` |
| G17 | 过热保护状态机、队列防饿、防抖限速（Q3） | 4A | **本机通过，真机待验证** | `270f9c3`、`a69af85`、`873061d`、`d7fb742`、`9d22cf5` | `SessionPowerThermalPolicyTest`、`CatchUpSchedulerTest` (8)（退出竞态屏障、防饥饿、L3 停启无忙循环、`isCalibrated=false`）通过；双机组合场景与阈值标定待真机验证 | `SessionPowerThermalPolicy.kt`、`CatchUpScheduler.kt` |
| G18 | APK 构建与离线权限 | 4A | **已通过** | 全部 | 新鲜 `app-release.apk` = **`24,716,730 B`（`23.57 MiB < 60 MiB`）**，`sha256=a395366d34a320c68ca62d031a53b2a144e51632986bc12cbebd775298a447ee`；`BAD_PERMS_AAPT2=0`、`BAD_PERMS_MERGED=0`、`BAD_RELEASE_DEPS=0`、`BAD_DEBUG_DEPS=0` | `app/build/outputs/apk/release/app-release.apk` |

### 汇总统计
- **全仓 Gradle JUnit**：**`tests=254, failures=0, errors=0, skipped=0`**（较第二轮 `234` 新增 `20` 项确定性测试）
  - `app=10` · `core-asr=11` · `core-audio=24` · `core-danish-nlp=10` · `core-data=41` · `core-dictionary=36` · `core-mt=33` · `core-ui=12` · `feature-benchmark=2` · `feature-dictionary=2` · `feature-overlay=8` · `feature-review=8` · `feature-session=57`
- **Python 回归**：`test_p19_common_v13.py` **`11/11 OK` (`1.148s`)** · `discover test_p19_*.py` **`39 ran OK (skipped=1, 8.442s)`** · `test_p18_common.py` **`39 ran OK (skipped=1, 1.528s)`**
- **G01–G18 状态分布**：**`已通过` `4` 项**（G12、G13、G16、G18） · **`本机通过，真机待验证` `13` 项**（G01–G09、G11、G14、G15、G17） · **`待项目组确认` `1` 项**（G10） · **`部分通过，仍需补修` `0` 项** · **`未通过` `0` 项**

### 最新构建产物指纹

| 产物 | 字节数 | SHA-256 |
|---|---:|---|
| `app/build/outputs/apk/release/app-release.apk` | `24,716,730`（`23.57 MiB`） | `a395366d34a320c68ca62d031a53b2a144e51632986bc12cbebd775298a447ee` |
| `app/build/outputs/apk/debug/app-debug.apk` | `40,706,732`（`38.82 MiB`） | `b7a186fb31d290f1f0e21be7f6900f7e3fbc9cfe1811e9d31d003506674b6277` |
| `core-data/build/outputs/apk/androidTest/debug/core-data-debug-androidTest.apk` | `74,149,218`（`70.71 MiB`） | `2513f6eaa6d7985b54b858465086a0098a916f1c9c02e1ecf3fb3aeaf33971dc` |

### G11 `libllama_jni.so` 导出符号原始输出（提取自最新 `app-release.apk`）

```text
APP_RELEASE_TOTAL_JAVA=14 APP_RELEASE_LLAMA_BRIDGE=6 APP_RELEASE_LEAKED_UTF8=0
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

## 4. 验证阶段归属表（§七纠正）

> **重要纠正**：`com.dkapp.data.test` 隔离测试包设备迁移与安全历史数据库副本迁移**均属第一批连机补证，不需要先升级正式应用 `com.dkapp`**。

1. **第一批本机验证（本轮已完成）**：
   - 已授权代码补修（R01–R06、S01–S04）、JVM 单测（`254/254`）、故障注入与确定性并发屏障测试、全仓编译与 APK 构建、静态权限/依赖/JNI 符号检查、SQLite 历史结构迁移测试（`sqlite-jdbc`）及 Python 评测回归。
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

- **维持不变的性能与指标口径（§六）**：
  - 丹麦语指定 5 秒样本：`decodeMs < 300 ms` 且 `RTF < 0.06` 要求不变；
  - 内存 `3.5 GB` 与 `Q4_K_M` 首字 `150 ms` 维持 `v1.3.1` 分阶段比较决定；
  - `4,024 ms` 仍为**理论未持久化预算**，异常恢复最坏丢音严格 `< 5 s` 仍待真机实测；
  - G10 维持三层独立报告（核心 `8/8`、金标 `40/40`、等价 `40/40`、80 条错答双模式 `0/80` 放行、完整入口 `7/8`），未放宽 `target_script_failed`，**不以 P19.2 / P19.3 历史成绩代替 P8 数字质量**，本次未补采 P8 新预测。
- **需项目组共同决定**：
  1. G10 超短句过滤口径（`Vi ses halv 4.` → `3:30见。` 命中 `scripts/p18_common.py:1018-1027` `target_script_ok`）。
  2. P8 `nc_40` 逐题预测后续补采时机。
  3. 三类待定事项保持未决（含 `sample_da_speech.wav` 维持 `85,756` 帧原件未截取、`待定二` 及 `release` 包备份方案）。

**本第三轮专项补修复审包提交完毕，立即停止并等待总管与项目组复审及明确书面指示。**
