# A07：P8 稳定化「第一批（阶段 0 → 阶段 3）」第二轮补修复审交审包

> **强制暂停声明**：针对第二轮复核确认的 **R01–R06** 全部 6 项问题已完成针对性补修、本机验证与文档更新。按授权边界规定，**本包提交后立即暂停，未连接或操作目标真机、未升级双机正式应用、未清空或降级用户数据库、未启动第二批（阶段 4A / 5A）或 4B / 5B、未安排 120 分钟测试、未训练或更换模型、未晋级 P19.3 v4、未执行 `git push`**，等待总管与项目组书面复审放行。  
> **设备与真机验证说明**：按第二轮边界要求本轮未连接/操作真机（此前基线实测 `adb devices -l` = `0` 台在线）；所有依赖真机运行期、真实 `MediaCodec` / `fsync` / 断电恢复 / 温控标定 / 实体机 Room 迁移的验收项均如实标注为 **`本机通过，真机待验证`**，未用理论预算或单测冒充真机实测。

---

## 1. Git 与只读资产指纹

- **当前分支**：`codex/p8-stabilize`（原地创建于基线 `codex/projectplan` = `2e0a93e21ec6dce6eb2d87e636317deb915fa4c9`；**零历史改写**，未执行 `rebase`/`amend`/`reset`/`git push`）
- **子模块 `third_party/llama.cpp`**：`7258196bf3df9cd7d78e8a00111f5412cf8c55da`（干净，未执行 `git submodule update --force`）
- **Room Schema 保护**：`git diff 31d7757 -- core-data/schemas/` 为空（`SCHEMA_DIFF_EXIT=0`，v4/v5 结构零修改）
- **上游评测与 C++ 保护**：`git diff scripts/p18_common.py` 为空；`git diff 322c283 -- core-mt/src/main/cpp/` 为空
- **本批完整提交序列**（`codex/projectplan..HEAD`，共 **15** 个提交）：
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
  15. *本提交* — `docs(p8): refresh Batch 1 review package after Round 2 remediation (R01-R06)` *(第二轮)*
- **保留未提交的既有改动**：
  - `M PROJECT_MEMORY.md`（未暂存，保留用户原有改动与 Q8 勘误）
  - `M docs/p19_data_curation_spec.md`（`SPEC_DIFF_NORM=True`，未触碰）
  - `push/` 及既有未跟踪研究报告、历史方案与本地模型均保持原状未暂存
- **4 份不可变原件复核（全部 `MATCH=True`）**：

| 文件 | 字节数 | SHA-256 | 核验 |
|---|---:|---|---|
| `DKApp_研发执行方案_v1.3.1.md` | `71,621` | `e175b998ed65f5d0bc5bbe4a0685f2c59772d9426dd2fdfe93cb81afe96299cd` | MATCH |
| `scripts/p17_mt_eval_fixes.py` | `9,313` | `8b2535d97e86df10b62b0e9aece99dd78d4b521f8378a74ea5bc9a665eea69ee` | MATCH |
| `p19_eval_sets/p19_num_clock_probe.jsonl` | `23,361` | `d2a79e23b53d82595f6b44764db1eb4d102becebeab9882e09cccfac5315075d` | MATCH |
| `scripts/p19_common.py` | `38,766` | `1e59783737f4357c594700af9a0add606f09bb13279c3a2f6ad67f6ba8e5dc56` | MATCH |

---

## 2. 第二轮补修复核表（R01–R06）

| 编号 | 原风险是否成立 | 修复位置 | 对应提交 | 新增测试名称 | 修复前后结果 | 尚未验证的风险 |
|---|---|---|---|---|---|---|
| **R01** | **成立**（停录合并静默过滤缺失分段、仅在 `segFiles.isEmpty()` 检查故障标记、忽略 `withTimeoutOrNull` 返回、编码器熔断仅退出循环未联动停录/前台服务/UI、漏报末尾丢帧、在 `finishSession` 前删分段；恢复逻辑重排未追踪 `seg_*.m4a`、仅按有效段总和校验 `existingProbe`、有缺口仍标 `RECOVERED`；`SegmentedM4aRecorder` 回滚 `totalSamplesWritten` 致 `startSample` 复用；`M4aMediaCodecEncoder.close()` 漏检 `!muxerStarted`） | `M4aMediaCodecEncoder.kt`、`SegmentedM4aRecorder.kt`、`DkAppEntities.kt`、`DkAppDao.kt`、`SessionStorageGuard.kt`、`SessionRepository.kt`、`SessionReliabilityHelpers.kt`、`DailySessionCoordinator.kt` | `7392101`、`873061d` | `RecordingSegmentAuditor covers complete missing head middle tail corrupt and fault anomalies`；`recoverAll handles partial recovery db failure repeat recovery and incomplete main file`；`cleanupExpiredDailyAudio skips RECOVERED_PARTIAL and sessions with persisted pending ranges`；`SegmentedM4aRecorder aborts failing segment rolls back samples recovers once and trips fuse on persistent failure`；`SegmentedM4aRecorder propagates close fsync and atomic rename failures` | **修前**：缺失/损坏/熔断/超时仍可能报完整成功且提前删除唯一分段。<br>**修后**：严格区分 `Complete` / `Partial`（`RECOVERED_PARTIAL` 保留缺口与可播音频） / `PendingRecovery` / `NoAudio` / `FAILED`；仅 `COMPLETE` 清理分段；停录超时与编码故障联动停采与告警；`4,024 ms` 继续仅作理论预算 | 真实 `MediaCodec` 熔断、断电/强杀中断、端侧 `fsync` 失败与 `< 5 s` 最坏丢音待真机实测 |
| **R02** | **成立**（`loadRangeAudio` 对缺失分段直接 `continue`，解码异常转为空数组，只要拼接非空即返 `Ready`，无合并锁/覆盖验证/可重试错误区分） | `PendingAudioRangeLoader.kt`、`PendingAudioCatchUpProcessor.kt`、`SessionRepository.kt`（`withSessionMergeLock` / `isSessionMerging`）、`DailySessionCoordinator.kt` | `7392101`、`873061d` | `returns Partial and never stitches across missing 4-6s gap`；`returns Partial when only head and tail segments exist`；`returns Partial when main audio file exists but duration is short`；`returns Unavailable when decode returns empty array`；`detects sample gap even when segmentIndex is consecutive`；`deduplicates duplicate and overlapping segments cleanly into Ready`；`returns PendingFinalization while active tail unfinalized or merge in progress`；`returns RetryableError on transient IOException`；`splits Partial range into available and missing children without marking parent committed` | **修前**：缺失 4–6 s 时仍把前后拼接返回 `Ready`。<br>**修后**：三源均校验 `[startSample, endSample)` 首/中/尾完整覆盖；严禁跨缺口拼接；区分 `PendingFinalization` / `RetryableError` / `Unavailable` / `Partial`；父区间不误标 `COMMITTED` | 真机 M4A 解码返回空/异常、大文件并发合并期间读取时序待真机验证 |
| **R03** | **成立**（`WavAudioLoader.kt` 整块按 `presentationTimeUs` 门控导致帧内最多 64 ms 少读/多读、`setDataSource` 异常泄漏 `MediaExtractor`、缺空转守卫；`AndroidM4aProbeAndMuxer.kt` 累加 AAC-LC 填充帧时长 `32,768` vs `32,000` 采样点 = 每段 `+48 ms`，300 段累计漂移 `+14.4 s`） | `AudioWindowSlicer.kt`、`WavAudioLoader.kt`（`decodeFileSampleWindowTo16kMono`）、`AndroidM4aProbeAndMuxer.kt`、`SessionStorageGuard.kt`（`SegmentTimelinePlanner`） | `7392101`、`873061d` | `slices accurately when start and end fall inside decoded AAC frames`；`adjacent half-open windows have zero overlap and zero gap`；`resamples 48kHz stereo downmix accurately via decodeFileSampleWindowTo16kMono`；`handles very short window and exact language switch boundary without bleed`；`handles silence padding boundaries and EOF truncation`；`handles interior frame gap without faking completeness`；`SegmentTimelinePlanner prevents cumulative AAC-LC padding drift over 300 segments` | **修前**：跨界整帧误差与 300 段累计 `+14.4 s` 漂移风险。<br>**修后**：统一左闭右开 `[startSample, endSample)` 精确裁切与重采样混缩；`SegmentTimelinePlanner` 按采样边界消除累计 AAC-LC 填充偏移 | 真实 Android `MediaCodec` AAC 编解码延迟、seek 同步点与多分段累计误差须在真机复测 |
| **R04** | **成立**（`catchUpJob?.isActive` 直接 `return` 丢弃新请求；`overrideSourceLang`/`overrideTargetLang` 覆盖已确认语向；UI 缺未知语向指定与重试入口；共享 `seqIndex` 缺决胜排序；`runCatching` 吞掉 `CancellationException`；重跑无条件覆写块；`startSessionInternal` 取消未 `join`） | `PendingAudioCatchUpProcessor.kt`（`CatchUpRequestQueue`、`%04d` ID）、`DailySessionCoordinator.kt`、`DkAppDao.kt`、`SessionExporter.kt`、`SessionRefiner.kt`、`SessionReviewScreen.kt`、`MainActivity.kt` | `7392101`、`873061d` | `CatchUpRequestQueue preserves concurrent A and B session requests and merges overrides`；`explicitRangeOverrides never overwrites confirmed DA EN ZH segments`；`chunk retry skips already committed utterances and rethrows CancellationException`；`mid-range L3 interruption pauses safely and rate limiter delays on L2`；`unknown sourceLang remains pending until user explicitly overrides it` | **修前**：并发任务易丢、已确认语向可被覆盖、重试缺幂等、无复盘指定入口。<br>**修后**：请求排队合并、新录音先 `cancelAndJoin`、已确认语向零覆盖、已提交块跳过且不吞取消异常、复盘内联指定未知语向并重试、全链 `(seqIndex, startMs, id)` 排序；L3 在当前解码块安全落盘后于下一轮立即暂停 | 多会话并发冷启、真机复盘 UI 交互、多语混说与再进 L3 的端到端表现待真机验证 |
| **R05** | **成立**（`persistPendingAudioRange` 吞掉数据库异常，调用方盲标 `PENDING_AUDIO`；缺同 ID 内容一致性/冲突检查；`onSegmentFinalized`/`onSegmentAborted` 与 `splitAndFlushThermalL3Range` 存在异步读可变状态及 `runCatching` 吞取消风险；计数同步失败与行写入失败混同） | `PendingRangePersister.kt`、`SessionRepository.kt`、`SessionReliabilityHelpers.kt`（`SessionGenerationGuard`）、`DailySessionCoordinator.kt`（同步快照 + `pendingMetadataJobs` + 移除 `persistClosedL3Range` 外层 `runCatching`） | `7392101`、`873061d` | `inserts new row and syncs pendingCatchUpCount`；`returns AlreadyExistsIdentical when same id has identical payload`；`returns Conflict when same id has divergent content`；`distinguishes retryable IO error, fatal error, and rethrows CancellationException`；`reports countSynced false when row inserted but pendingCatchUpCount update fails`；`SessionGenerationGuard invalidates delayed callbacks from previous session` | **修前**：DB 异常仅存内存成功标记，异步回调可能污染下一会话。<br>**修后**：显式返回 5 态 `PendingRangePersistResult` 与 `countSynced`，失败计数阻断误标完成；回调同步快照语向/序号、受代际守卫与 `pendingMetadataJobs` 停录等待约束 | 真实 SQLite 磁盘满/进程被杀事务中断与重启后三态对账待真机验证 |
| **R06** | **成立**（`Vi ses halv 4.` → `3:30见。` 在 `_evaluate_core` 返回 `True`，但在完整入口 `verify_num_clock_translation` 因 `scripts/p18_common.py:1018-1027` 的 `target_script_ok`（`src_lat=9 >= 6` 且 `cjk=1 < 2`）返回 `False`） | `scripts/test_p19_common_v13.py`、`scripts/rescore_a04_v13.py`、`docs/p8_stabilize/a04_rescore_diff.json`、`docs/p8_stabilize/A04_numeric_evaluator_report.md`（**未**修改 `scripts/p18_common.py`） | `7bab556`、*本提交* | `test_04b_exact_probe_nc_verify_core_8_of_8`；`test_04c_exact_probe_nc_verify_full_entrypoint`；`test_04d_multi_event_amount_quantity_unit_swaps` | **修前**：报告未严格区分核心与完整入口口径。<br>**修后**：三层独立汇报（核心 `8/8`、探针 `40/40` / `40/40` / 错答 `0/80`、完整入口 `7/8`），完整披露规则差异；G10 诚实标为 **`待项目组确认`**（按 Q7 不阻断 4A） | 需项目组拍板超短句 `target_script_ok` 口径；P8 `nc_40` 逐题预测缺失仍待后续采集 |

---

## 3. 第一轮 9 项补修对照表（留痕）

| # | 第一轮要求 | 对应提交 | 状态说明 |
|---|---|---|---|
| 1 | 补齐待处理音频实际补识别流程 | `51c3e07`、`a69af85`、`873061d` | 第二轮 R02/R04 已进一步加固覆盖校验与调度幂等 |
| 2 | 修复编码器超时后静默接受无效写入 | `51c3e07`、`7392101` | 第二轮 R01 已补 `close()` `!muxerStarted` 失败检查与熔断联动 |
| 3 | 修复合并失败仍结束会话及无有效音频仍报恢复成功 | `51c3e07`、`a69af85`、`7392101`、`873061d` | 第二轮 R01 已升级 4 态 `MergeStopResult` 与部分恢复 |
| 4 | 核查双队列丢帧、采样时间轴、积压切语及 L3 切语竞态 | `a69af85`、`873061d` | 第二轮 R01/R03/R05 已补末尾丢帧、代际守卫与精确裁切 |
| 5 | 补齐温控恢复防抖和补处理限速（候选参数待标定） | `a69af85` | `isCalibrated = false` 维持未标定初值 |
| 6 | 将 `4,024 ms` 修正为理论预算，补封装/落盘/故障验证 | `51c3e07`、`a69af85`、`7392101` | 仍明确仅作理论预算 |
| 7 | G10 补跑原始 80 条错答及多事件金额/数量/单位交换反例 | `7fad602`、`7bab556` | 第二轮 R06 已拆分为三层独立口径 |
| 8 | 补齐未跟踪测试材料、资产清单及推机脚本可复现交付 | `7fad602` | `assets_manifest_v13.json`、`gen_p19_v13_eval_sets.py`、`push_p14_lexicon_trio.ps1` 已入库 |
| 9 | 刷新 `A01–A04, A07` 并按真实证据重判 G01–G18 | `fc63f89`、*本提交* | 已按第二轮证据独立重判 |

---

## 4. G01–G18 第二轮独立判定表

> 本表严格采用五档允许状态：`已通过` / `本机通过，真机待验证` / `部分通过，仍需补修` / `待项目组确认` / `未通过`。

| 编号 | 检查项 | 阻断范围 | 状态 | 对应提交 | 验证命令与原始输出摘要 | 产物 / 证据路径 |
|---|---|---|---|---|---|---|
| G01 | 基线与完整资产冻结 | 4A | **本机通过，真机待验证** | `322c283`、`7fad602` | 本地资产/清单 385 条及 `push_p14_lexicon_trio.ps1` 核验匹配；升级前缺旧签名 APK、可读 `dkapp_offline.db` 与旧版基线 | `A01`、`assets_manifest_v13.json` |
| G02 | 暂停与切源（`DK-V2-03/05`） | 4A | **本机通过，真机待验证** | `31d7757`、`a69af85` | `SessionReliabilityTest` 通过（D05 不自动切麦、`requestId` 守卫）；真机 `MediaProjection` 拒绝/撤销待验证 | `SessionReliabilityTest.kt`、`A02` |
| G03 | 外放静音恢复（`DK-V2-01`） | 4A | **本机通过，真机待验证** | `31d7757` | `PlaybackMuteAndEncoderTest` 通过；真机外放取消/蓝牙切换待验证 | `PlaybackMuteAndEncoderTest.kt`、`A02` |
| G04 | 静音期字幕时间轴同步与窗口裁切 | 4A | **本机通过，真机待验证** | `31d7757`、`a69af85`、`7392101`、`873061d` | `SessionReliabilityTest` + `AudioWindowSlicerTest` (6) + 300 段 AAC-LC 漂移单测通过；真实 `MediaCodec` AAC 累计误差与音字同步待真机验证 | `AudioWindowSlicer.kt`、`SegmentTimelinePlanner`、`A02` |
| G05 | 停录排空、编码上限、合并完整性与未持久化预算 | 4A | **本机通过，真机待验证** | `31d7757`、`51c3e07`、`a69af85`、`7392101`、`873061d` | R01/R05 补修与单测全绿（4 态 `MergeStopResult`、停录超时/熔断联动、显式 `PendingRangePersistResult`、`4,024 ms` 理论预算）；最坏丢音 `< 5 s` 与真实落盘延迟待真机实测 | `SessionStorageGuard.kt`、`PendingRangePersister.kt`、`A02` |
| G06 | 异常恢复、部分保留与清理（`DK-V4-01/04`） | 4A | **本机通过，真机待验证** | `31d7757`、`51c3e07`、`a69af85`、`7392101`、`873061d` | `SessionStorageAndRecoveryTest` (10) + `PendingAudioRangeLoaderTest` (8) + `PendingAudioCatchUpProcessorTest` (8) + `PendingRangePersisterTest` (5) 全绿；真机强杀/断电回放待验证 | `SessionStorageGuard.kt`、`PendingAudioRangeLoader.kt`、`A02` |
| G07 | Room `v4→v5` 迁移（`DK-V4-02`） | 4A | **本机通过，真机待验证** | `d2434da`、`31d7757` | `git diff 31d7757 -- core-data/schemas/` 为空；`DkAppMigration4To5Test` (`sqlite-jdbc`) 通过；`core-data-debug-androidTest.apk` = **`74,149,218 B`**；隔离包 `com.dkapp.data.test` 设备迁移与真实 v4 DB 副本待验证 | `core-data/schemas/.../{4,5}.json` |
| G08 | 引擎互斥与优先级门控（`DK-V3-01/02`、`DK-V1-01`） | 4A | **已通过** | `31d7757` | `EngineArbiterAndGateTest` 通过（双优先级队列、取消不死锁、7B 全局独占、压测不抢占） | `EngineExclusiveArbiter.kt`、`HyMt3Engine.kt` |
| G09 | 英语 TTS 离线 fail-closed | 4A | **本机通过，真机待验证** | `322c283` | `OfflineEnglishTtsPolicyTest` 通过；双机离线语音包清单与飞行模式实播待验证 | `OfflineEnglishTtsPlayer.kt`、`A02` |
| G10 | 两入口与三层口径自检（阶段 1D，`v13.2`） | 新版数字成绩及 5B（不阻断 4A） | **待项目组确认** | `d524b10`、`7fad602`、`7bab556` | `test_p19_common_v13.py` **`11/11 OK`**；`discover test_p19_*.py` **`39 ran OK (skipped=1)`**；`test_p18_common.py` **`39 ran OK (skipped=1)`**。核心 `8/8`、探针 `40/40` / `40/40` / 错答双模式 `0/80`（旧版 `51/80`）；完整入口 **`7/8`**（`"Vi ses halv 4." -> "3:30见。"` 命中 `p18_common.py:1018-1027` `target_script_failed`，未擅改 `p18_common.py`） | `A04`、`a04_rescore_diff.json` |
| G11 | `llama_jni`/KV 失步与 NDK 构建（`DK-V3-03/04`） | 4A | **本机通过，真机待验证** | `322c283` | 新鲜 `app-release.apk` 提取 `libllama_jni.so`，`llvm-nm.exe`：**`TOTAL_JAVA=14`、`LLAMA_BRIDGE=6`、`LEAKED_UTF8=0`**；`core-mt/src/main/cpp/` 零新增 diff；UTF-8 边界与 JNI 异常运行期待真机验证 | `jni_utf8_utils.h`、`llama_jni.cpp` |
| G12 | SAF 路径穿越与词库并发（`DK-V4-03`、`DK-V5-01`） | 4A | **已通过** | `322c283` | `ModelRegistrySecurityAndSelectionTest` + `LexiconConcurrencyTest` 通过 | `ModelRegistry.kt`、`core-dictionary` |
| G13 | 长会 `O(n²)` 与语义缓存碰撞（`DK-V2-08`） | 4A | **已通过** | `31d7757`、`322c283` | `UtteranceEntityCache` + `distinctUntilChanged` + `"v2|"` hash 单测通过 | `SessionSemanticSearchManager.kt` |
| G14 | 清单/推机脚本与选模排序统一 | 4A | **本机通过，真机待验证** | `322c283`、`7fad602` | `assets_manifest_v13.json`、`rebuild_models_manifest.py`、`push_p14_lexicon_trio.ps1` 与跨目录选模单测通过；端侧文件 SHA 与加载路径待真机核验 | `A01`、`scripts/push_*.ps1` |
| G15 | 逐段语言归属、语向隔离与 7B 精校（D04） | 4A | **本机通过，真机待验证** | `677dbcd`、`a69af85`、`873061d` | `LanguageBoundaryTest`、`SessionRefinerLanguageIsolationTest`、`PendingAudioCatchUpProcessorTest`（`override` 不覆盖已确认语向、复盘未知语向指定入口已接线）通过；真机多语混说与 7B 精校待验证 | `A03`、`SessionReviewScreen.kt` |
| G16 | 丹麦语预处理隔离与跨端对齐 | 4A | **已通过** | `677dbcd`、`d524b10`、`7fad602` | 9 处原 `normalizeClockTrapsForMt`、3 处 `translateWithRawPrompt`、14 处 `.translate(` 核对完毕；两份夹具 `100%` 对齐 | `A03`、`p19_danish_mt_prenorm_cases_v13.json` |
| G17 | 过热保护状态机、防抖、限速与补处理调度（Q3） | 4A | **本机通过，真机待验证** | `270f9c3`、`a69af85`、`873061d` | `SessionPowerThermalPolicyTest`、`PendingAudioCatchUpProcessorTest`（L3 中断先落盘已解码块再暂停、并发队列不丢任务、`cancelAndJoin`、`isCalibrated=false`）通过；双机组合场景与阈值标定待真机验证 | `SessionPowerThermalPolicy.kt`、`DailySessionCoordinator.kt` |
| G18 | APK 构建与离线权限 | 4A | **已通过** | 全部 | 新鲜 `app-release.apk` = **`24,698,650 B`（`23.55 MiB < 60 MiB`）**，`sha256=e699343c44a664b2fbe6e4c78ac37dda09668c84619751b52208c2fda34ee08c`；`BAD_PERMS_AAPT2=0`、`BAD_PERMS_MERGED=0`、`BAD_RELEASE_DEPS=0`、`BAD_DEBUG_DEPS=0` | `app/build/outputs/apk/release/app-release.apk` |

### 汇总统计
- **全仓 Gradle JUnit**：**`tests=234, failures=0, errors=0, skipped=0`**（较第一轮 `206` 新增 `28` 项测试）
  - `app`: `10` · `core-asr`: `11` · `core-audio`: `22` · `core-danish-nlp`: `10` · `core-data`: `38` · `core-dictionary`: `36` · `core-mt`: `33` · `core-ui`: `12` · `feature-benchmark`: `2` · `feature-dictionary`: `2` · `feature-overlay`: `8` · `feature-review`: `8` · `feature-session`: `42`
- **Python 测试**：`test_p19_common_v13.py` **`11/11 OK` (`0.444s`)** · `discover test_p19_*.py` **`39 ran OK (skipped=1, 15.204s)`** · `test_p18_common.py` **`39 ran OK (skipped=1, 4.105s)`**
- **G01–G18 状态分布**：**`已通过` `5` 项**（G08、G12、G13、G16、G18） · **`本机通过，真机待验证` `12` 项**（G01–G07、G09、G11、G14、G15、G17） · **`待项目组确认` `1` 项**（G10） · **`部分通过，仍需补修` `0` 项** · **`未通过` `0` 项**

### 最新构建产物指纹

| 产物 | 字节数 | SHA-256 |
|---|---:|---|
| `app/build/outputs/apk/release/app-release.apk` | `24,698,650`（`23.55 MiB`） | `e699343c44a664b2fbe6e4c78ac37dda09668c84619751b52208c2fda34ee08c` |
| `app/build/outputs/apk/debug/app-debug.apk` | `39,904,778`（`38.06 MiB`） | `8b173807d2129f3f03fef5d041286de315a08c3f9d159073c35f55388cc4682a` |
| `core-data/build/outputs/apk/androidTest/debug/core-data-debug-androidTest.apk` | `74,149,218`（`70.71 MiB`） | `af0d624b942acd09cf77abbb4a7420291a87e25a7b6a1440a4b660d10916eefc` |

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

## 5. 四类验收阶段严格分层（§九 #5）

1. **升级前必须补齐的旧版备份与旧版基线**：
   - 双机旧版签名 APK 备份、`dkapp_offline.db`（及 `-wal`/`-shm`）可读副本备份可行性确认（`android:allowBackup="false"` 且 `release` 非 `debuggable`，若 `run-as` 不可用须立即停顿报备）。
   - R1–R4 旧版短测与 15 分钟并发压测基线。
2. **第一批可完成的本机和隔离验证（本轮已完成）**：
   - 代码补修（R01–R06）、Room v4/v5 schema 冻结校验、`sqlite-jdbc` 本地迁移单测、全仓 JUnit `234/234`、Python `p19`/`p18` 回归与三层口径拆分、`:core-mt` NDK `arm64-v8a` 编译与符号检查、`app-release.apk`/`app-debug.apk`/`core-data-debug-androidTest.apk` 构建与权限/依赖核验。
3. **第二批正式升级后才能完成的真机验证**：
   - 隔离测试包 `com.dkapp.data.test` 设备端 Room `v4→v5` 迁移验证（可在升级前先行于隔离包完成，但须连机）；
   - 真实 `MediaCodec` AAC 编解码延迟/帧填充累计误差、编码超时熔断、停录排空与 **`< 5 s` 最坏丢音实测**（`4,024 ms` 仅理论预算）；
   - 强杀/断电恢复与磁盘 `fsync` 故障回放、双队列丢帧与 L3 切语实测、复盘内联指定未知语向交互、离线 TTS 飞行模式实播、C++ UTF-8 边界与 JNI 异常运行期、端侧资产 SHA 核验、多语混说与 7B 精校隔离、`ThermalHysteresisConfig` 双机标定（当前 `isCalibrated = false`）。
4. **4B 后置的 120 分钟真实会议验收**：
   - R1–R4 组别 120 分钟真实会议压测、长会温升/续航/内存与端到端音字同步验收（本批严禁启动）。

---

## 6. 需项目组共同决定的问题

1. **G10 超短句过滤规则口径（`Vi ses halv 4.` → `3:30见。`）**：是否保持 `scripts/p18_common.py:1018-1027` 上游 `target_script_ok`（`src_lat >= 6` 须 `cjk >= 2`）不变（允许训练过滤入口更严格，将数字核心 `8/8` 与完整入口 `7/8` 分列汇报），或另行拍板制定新版短句豁免规则。
2. **P8 `nc_40` 逐题预测补采安排**：本地无 P8 `nc_40` 逐题预测（且不得以 P19.2 / P19.3 替代），待决定采集时机与是否纳入 5B 前置。
3. **`待定一`（`sample_da_speech.wav` 是否截取）与 `待定二`**：当前保持 `85,756` 帧原件未改动。
4. **`release` 包备份方案**：若双机连机后 `run-as com.dkapp` 不可用，需项目组确认是否允许通过受控备份通道或暂缓升级。

**本第二轮补修复审包提交完毕，立即停止并等待总管与项目组书面复审及放行指示。**
