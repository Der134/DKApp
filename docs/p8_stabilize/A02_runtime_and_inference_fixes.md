# A02：运行时可靠性、推理安全与过热保护修复报告（阶段 1A + 1B + 2）

> 对应提交：`d2434da`（Room v4 schema 与 `androidTest` 依赖）、`31d7757`（阶段 1A）、`322c283`（阶段 1B）、`270f9c3`（阶段 2）、`51c3e07`（第一轮补修 1：编码器/分段/恢复/fsync fail-closed）、`a69af85`（第一轮补修 2：待处理音频补识别闭环、采样戳记时间轴、L3 切语追踪、温控滞回与限速）、`7392101`（第二轮补修 1：R01/R05 合并完整性、部分恢复、`SegmentTimelinePlanner`、`PendingRangePersister` 与 DAO 排序）、`873061d`（第二轮补修 2：R02/R03/R04 精确采样窗口裁切、完整覆盖校验加载器、补处理排队与代际守卫）、`1c8f301`（第三轮补修 1：S01 时间轴/静音推进、S04 集合差冷启动恢复与复盘缺口过滤）、`d7fb742`（第三轮补修 2：S01 缺口扣除加载器、S02/S03 `CatchUpScheduler` 与原生取消守卫）、`9d22cf5`（第三轮补修 3：同 ASR 切换等待、detached `mtReady` 守卫与合并失败调度）、`c5a387a`（第四轮补修 1：T01 有界窗口补识别与 T03 `< 200 ms` 短区间留痕）、`3daf638`（第四轮补修 2：T02 `EngineOwner.CATCH_UP` 全局租约与实时预订）、`0a471c5`（第四轮补修 3：`CatchUpScheduler` 锁外释放排空与 Busy 唤醒竞态修复）。

---

## 1. 阶段 1A：录音可靠性与数据完整（`d2434da`、`31d7757`）

### 1.1 暂停、外放静音恢复与音源切换（`DK-V2-01/03/05`）
- `AudioRoutePlaybackManager.kt` 引入 `PlaybackMuteGuard`，取消外放或异常退出均在 `NonCancellable` 上下文中恢复采集静音状态。
- `SessionAudioPlayer.kt` 使用静音代数令牌防止异步恢复与二次播放竞态。
- `DailySessionCoordinator.kt` 实现 `CaptureSourceStateMachine`：内录授权被拒或系统撤销时，调用 `pauseAndPromptSourceSelection` **明确暂停并提示用户选源**，严禁自动切回麦克风（D05）。

### 1.2 静音期字幕时间轴同步（G04）
- 修复 `frame.inputMuted` 分支跳过 `archiveRingBuffer` 引起的累计提前漂移：统一写入等长静音帧并由 `AudioTimelineTracker` 维护统一采样时间基；仅在 `resetStreaming()` 后重置 `vadEpochArchiveSample`，否则增量推进避免双重计数。

### 1.3 停录排空、编码上限与 `4,024 ms` 理论未持久化预算（`DK-V2-02/04/06`）
- `M4aMediaCodecEncoder.kt`（`51c3e07`）：新增 `M4aEncoderStateException` 与内部 `EncoderInputWaitGuard`；移除 `codec == null`/已关闭时静默 `return`；超时/故障时熔断并删除截断输出；`close()` 上报 `muxer.stop()` 与 `fd.sync()` 错误。
- `SegmentedM4aRecorder.kt`（`51c3e07`）：注入 `SegmentFileOps`、`SegmentAbortInfo`、`maxConsecutiveFailures = 3`、`isFaulted()` / `lastFaultReason()`；分段中止回滚 `totalSamplesWritten` 并删除 `.part`；`close()`/`syncFile()`/`moveAtomic()` 异常上抛（严禁静默吞错）。
- **`4,024 ms` 口径修正**：`SegmentedM4aRecorder.computeTheoreticalUnpersistedBudgetMs()` 明确将 `4,024 ms` 标注为**理论未持久化预算**（非真机实测），真实端到端停顿、ENC/MUX 与 `fsync` 延迟待双机连机实测标定。
- `currentUtteranceSeq` 改用 `AtomicInteger`；`stopMutex` 串行化 §6.3 停录排空与 `SegmentReconciler` 三态互斥对账。
- **合并失败禁收尾（`a69af85`）**：`mergeFinalizedSegmentsOnStop` 返回 `MergeStopResult`（`Merged` / `NoAudioRecorded` / `Failed`）；`Failed` 时保持 `endedAt = null`、写入 `RecoveryStates.PENDING_RECOVERY` 并保留全部已定稿 `seg_*.m4a`；`stopSessionAndAwait` 返回 `null` 并提示错误；`stopSessionAndRefineForReview` 在 `stoppedId == null` 时安全中止。

### 1.4 异常恢复与 `DK-V4-04` 清理 / 删除保护（G06）
- 启用 `sessions.isRecovered`、`recoveryState`、`deleteState` 与 `endedAt IS NULL` 冷启动恢复扫描；严格「先恢复、后清理」。
- `SessionStorageGuard.kt`（`51c3e07`）：新增 `FileOps.fsync(file): Boolean` 并在原子重命名前校验成功；`recoverSingleSessionLocked` 要求 `existingProbe.valid && existingProbe.seekable && existingProbe.durationMs > 0L`，无有效可定位音频时返回 **`RecoveryStates.FAILED` / `recovered = false`**（保留既有语句）；`deleteSession` 允许安全清理 `FAILED` 孤儿会话，但仍拦截活动/待恢复/恢复中会话并追踪 `PendingFileDeletionEntity`。
- `SessionRepository.kt`：`cleanupExpiredDailyAudio` 及 `findExpiredUnstarredDailySessions` 排除未结束、待恢复与恢复中会话；删除文件失败时**保留 `audioPath`**；新增只读 `listPendingSessionIds()` / `listPendingAudioSessionIds()` 与 `updateRecoveryState()`（零 schema 变更）。
- 钉选实体与单词本事务按 Q6 登记延后。

### 1.7 待处理音频实际补识别闭环、双队列时间轴与 L3 切语追踪（`a69af85`）
- **`PendingAudioCatchUpProcessor.kt`**：统一处理 `THERMAL_L3`、`RECOVERY`、`STOP_BACKLOG`、`FRAME_QUEUE_DROP`、`ENGINE_SWITCH_DEFERRED`；按 15 s 分块、确定性幂等 ID（`utt_rng_${range.id}_$chunkIdx`）；缺失语向（`sourceLang = null`）保持 `PENDING_AUDIO` + `UNKNOWN_SOURCE_LANG_REQUIRES_USER` 直到用户显式指定；支持 `PendingFinalization`、`Unavailable`、空白 ASR、L3 中途打断及重算真实 `pendingCatchUpCount`。
- **三级音频加载器与安全护栏**：`archiveRingBuffer.readExactRangeByAbsoluteSamples`（仅活跃会话且非 `FRAME_QUEUE_DROP`/未发生丢帧静音填充的 `THERMAL_L3`）→ 主 M4A 时间窗解码 → 重叠 `seg_*.m4a`（尾段未完成返回 `PendingFinalization`，窗口严格钳制到 `seg.endMs`）。
- **生产者端采样戳记与防双计**：`dispatchCapturedAudioFrame` 原子复制 `floats.copyOf()` 并调用 `AudioTimelineTracker.advanceRange(pcm.size)`，仅在生产者端累加丢帧样本；编码与 VAD 队列检测 `gap > 0L` 时填补等长静音保持时间轴零漂移；VAD 在丢帧时无条件 `resetStreaming()` 并同步 `vadEpochArchiveSample`；非 L3 期间持久化 `FRAME_QUEUE_DROP`，`commitCh` 遇引擎切换持久化 `ENGINE_SWITCH_DEFERRED`。
- **L3 切语追踪（`ThermalL3RangeTracker`）**：单锁维护 `activeStartSample` 与单调水位线 `highWaterSample`，在 `setLanguagePair` / `setPreferredZhEnAsr` / `applyPowerThermalPolicy` / `togglePause` / `pauseAndPromptSourceSelection` / 停录同步刷盘全路径杜绝重叠、漏段及滞后帧重开；冷启动支持多会话补处理且 `startSessionInternal` 取得租约后先取消 `catchUpJob`。
- **保留原有辅助契约**：恢复并保留 `UtteranceEntityCache`（`Double.toBits()`、`sourceLang != "da"`、`retainOnly`）与 `CaptureSourceStateMachine`（`requestId` 守卫、`onExplicitSourceSelected`）原始签名与行为。

### 1.5 Room `v4 → v5` 迁移（`DK-V4-02` / G07）
- 严格先在未改动实体的 v4 基线上导出 `core-data/schemas/com.dkapp.data.db.DkAppDatabase/4.json`（`25,676 B`，提交 `d2434da`），再升至 v5 并导出 `5.json`（`36,044 B`，提交 `31d7757`）。
- 移除 `.fallbackToDestructiveMigration(dropAllTables = true)`，编写 `MIGRATION_4_5` 并校验 SQL `DEFAULT` 与 Kotlin `@ColumnInfo` 一致性。
- Q1 依赖（`androidx.room:room-testing:2.8.5`、`androidx.test:runner:1.6.2`、`androidx.test.ext:junit:1.2.1`）仅置于 `core-data/build.gradle.kts` 的 `androidTestImplementation`。本地 `sqlite-jdbc` 迁移单测通过；设备端 `androidTest` 因 `adb` 0 设备暂列**待连机**。

### 1.6 引擎互斥与优先级门控（`DK-V3-01/02`、`DK-V1-01` / G08）
- 新增 `EngineExclusiveArbiter.kt` 实现 7B 精校、实时录音与压测的全局独占租约，禁止词典翻译复用 7B 句柄或压测抢占活跃录音。
- `HyMt3Engine.kt` `PriorityEngineGate` 保留 `highQueue` / `normalQueue` 双优先级队列（保障提词插队，**未**替换为普通 FIFO `Mutex`），使用 `tryResume` + `completeResume` + `onCancellation` 修复授予/取消竞态。

---

## 2. 阶段 1B：离线合规、推理安全与长会稳定性（`322c283`）

- **英语 TTS 离线 fail-closed（G09）**：`OfflineEnglishTtsPlayer.kt` 拒绝 `isNetworkConnectionRequired == true` 及无法确认离线的语音（返回 `MissingVoicePack`）；超时返回 `Error("TTS timeout")` 而非 `Played`。
- **`llama_jni.cpp` 与 KV 缓存同步（`DK-V3-03/04` / G11）**：
  - 抽取 `core-mt/src/main/cpp/jni_utf8_utils.h`（纯内部 `static`/`inline`，使用 `#if defined(JNI_VERSION_1_2)`），复用 UTF-8↔UTF-16 转换与完整 UTF-8 边界缓冲 `pop_complete_utf8_prefix`。
  - 修复 `remaining = s->n_ctx - start_pos - prompt_token_count - 2 <= 0` 先判负值（移除 `std::max(16, ...)`）；`llama_process != 0` 必报非空错误。
  - `onToken` 与 `onMetrics` 的 `CallVoidMethod` 后均检查 `env->ExceptionCheck()`，异常时清理 `s->prefix_tokens = 0`、释放 `smpl` 并向上传播。
  - `HyMt3Engine.kt` `translate` 与 `translateWithRawPrompt` 均用 `try/finally` 包裹 `bridge.nativeTranslate(...)` 确保异常/取消下 `warmedPrefix` 安全清空。
  - 保持 Commit `#14` BOS `[120000, 120006]` / 模板逻辑 0 diff；`libllama_jni.so` 导出符号核验见 A07 G11。
- **SAF 边界 & 词库并发（`DK-V4-03`、`DK-V5-01` / G12）**：
  - `ModelRegistry.kt` 新增 `sanitizeAndResolveChild`（`canonicalFile` 防 `../` 穿越）、`atomicWriteStream`（`.tmp` + SHA-256 + 原子重命名）与真实成功计数。
  - `SqliteLexiconEngine`、`DanishOcrAuxLexicon`、`DanishProperNounSidecar` 加 `ReentrantReadWriteLock`；`DkemMappedVectorIndex` 补幂等 `close()` 与 `Unsafe.invokeCleaner` 释放；`LexiconImporter` 改用原子 `Files.move`。
- **长会 `O(n²)` & 语义搜索缓存（`DK-V2-08` / G13）**：增量实体提取与按句缓存（`UtteranceEntityCache`）+ `overlayState` `distinctUntilChanged`；`SessionSemanticSearchManager.computeTextHash` 升级为 `"v2|"` 前缀并纳入 `sessionTitle` 与 `modelIdentity`。
- **清单、推机脚本与选模修复（G14）**：
  - 重建 `models_staging/models/manifest.json`（385 条，POSIX `/` 路径，移除 630 MB 旧编码器）；对齐 `push_p8_p9_assets.ps1`、`push_all_assets_to_device.ps1`、`push/push_p14_lexicon_trio.ps1` 至 A01（纳入 P14 + 三边车、锁定 `mmproj-q8_0` SHA）。
  - `ModelRegistry.kt` 修复 `f16` 误匹配 `bf16`、跨目录 `selectOcrMmproj` 与 `detectGgufAmbiguities` 同档多文件歧义规则（不自动删除设备文件）。

---

## 3. 阶段 2：完整过热保护（Q3 / G17，`270f9c3`）

- 改用 Android `PowerManager.THERMAL_STATUS_*` 常量（修复原 `MODERATE=3, SEVERE=4` 错位一档缺陷），接入 `BatteryManager.EXTRA_TEMPERATURE`（0.1°C）并与系统热等级取更严格档位：

| 档位 | 触发条件（取更严格） | 1.5s 预览 | MT 线程上限 | 声纹 CAM++ | 实时 ASR | M4A 录音 |
|---|---|---|---|---|---|---|
| `L0_NORMAL` | 亮屏、`NONE(0)` 且 `< 39.0°C` | 允许 | 配置值 | 允许 | 允许 | 持续 |
| `L1_SCREEN_OFF` | 息屏且未达 L2/L3 | 关闭 | `screenOffLiveCap` (2) | 允许 | 允许 | 持续 |
| `L2_LIGHT_MODERATE` | **`LIGHT(1)` / `MODERATE(2)`** 或 `>= 39.0°C`（Q3） | **关闭** | `moderateLiveCap`（息屏取更小） | **暂缓** | 允许 | 持续 |
| `L3_SEVERE` | `SEVERE(3)+` 或 `>= 43.0°C` | 关闭 | `severeCap` (2) | 暂缓 | **暂停** | **持续纯录 + 落盘 `THERMAL_L3` 区间** |

- **优先级守卫（`ThermalPureRecordGuard`）**：用户暂停、结束会话与内录授权失效（`needsAudioSourceSelection`）严格优先于 L3 持续纯录；`flushOpenThermalL3RangeSync` 在停录收尾时同步落盘确保不丢待处理区间；`setLanguagePair` / `togglePause` / `pauseAndPromptSourceSelection` 均即时分段刷盘；降温后**绝不**自动切回麦克风或自动恢复暂停采集。
- **降温滞回防抖与补处理限速（`a69af85`）**：
  - `ThermalHysteresisConfig` 显式携带 **`isCalibrated: Boolean = false`**，默认初值（`l2Exit=37.5°C`、`l3Exit=41.0°C`、`dwellMs=15,000 ms`、`maxCatchUpItemsPerMinute=30`）均为**未标定候选安全初值**，待双机 4A/4B 实测标定后方可冻结。
  - `ThermalHysteresisTracker`：升温（风险升高）与 `L1→L0` 亮屏唤醒立即生效；退出 L2/L3 必须满足滞回温度死区且连续驻留满 `dwellMs`，温度回弹立即重置计时。
  - `CatchUpRateLimiter`：L0/L1 按基础速率、L2 半速（`15/min`）、L3 禁止派发（`Long.MAX_VALUE`）。
- **单测**：`SessionPowerThermalPolicyTest.kt`、`SessionReliabilityTest.kt`、`PendingAudioCatchUpProcessorTest.kt`、`PendingAudioRangeLoaderTest.kt`、`CatchUpSchedulerTest.kt`、`EngineArbiterAndGateTest.kt`、`AudioWindowSlicerTest.kt`、`PendingRangePersisterTest.kt` 与 `core-audio` / `core-data` 故障注入单测全部通过（全仓 JUnit `273 tests, 0 failures, 0 errors, 0 skipped`）。
- **编译与 runtime 边界**：本机无 host C++ 编译器，`llama_jni.cpp` 仅完成 NDK `arm64-v8a` 编译与符号检查，UTF-8 边界与 JNI 回调异常的运行期验证归入 G11 真机待连机项。

---

## 4. 第二轮补修补充（R01–R05，`7392101`、`873061d`）

- **R01 录音合并与部分恢复完整性（`7392101`、`873061d`）**：
  - `M4aMediaCodecEncoder.close()` 在 `totalSamplesWritten > 0L && !muxerStarted` 时抛 `IOException` 并删除空/无效输出；`SegmentedM4aRecorder` 跟踪 `abortedSegments` 与单调 `timelineCursorSample`，防止中止分段 `startSample` 复用。
  - `SessionStorageGuard` 新增 `SampleSpan`、`M4aMergeSegment`、`RecoveryStatus`、`SegmentTimelinePlanner`、`RecordingSegmentAuditor`、`recoverSession(sessionId)`：按采样范围核对首段/中间/尾段缺失、损坏、重复、重叠、编码器熔断与末段封口失败；严格区分 `COMPLETE`、`PARTIAL`（写 `RecoveryStates.RECOVERED_PARTIAL` 保留可播音频与缺口记录）、`PENDING_RECOVERY`、`NO_AUDIO` 与 `FAILED`；仅 `COMPLETE` 才清理分段文件。
  - `MergeStopResult` 升级为 4 态（`Complete` / `Partial` / `PendingRecovery` / `NoAudio`），`DailySessionCoordinator` 捕获并处理 `withTimeoutOrNull` 停录等待超时、末尾队列丢帧与编码器熔断联动（同步停止采集、前台服务与 UI 状态）。
  - `cleanupExpiredDailyAudio` 与 `findExpiredUnstarredDailySessions` 排除 `RECOVERED_PARTIAL`、`FAILED` 及仍存待处理区间的会话；`4,024 ms` 继续明确仅作为**理论未持久化预算**，最坏丢音 `< 5 s` 仍待真机实测。
- **R02 待处理音频完整覆盖校验（`873061d`）**：
  - 新增 `PendingAudioRangeLoader.kt`，对环形缓冲、主 M4A 与分段拼接三源均验证目标 `[startSample, endSample)` 首部/中间/尾部完整覆盖，绝不跨缺失缺口拼接；区分 `PendingFinalization`、`RetryableError`、`Unavailable` 与 `Partial`（拆分可用/缺失子区间，父区间绝不误标 `COMMITTED`）；接入 `SessionRepository.withSessionMergeLock` / `isSessionMerging` 避免合并期间读竞态。
- **R03 精确左闭右开裁切与 AAC-LC 累计偏移修复（`7392101`、`873061d`）**：
  - 新增 `AudioWindowSlicer.kt` 与 `WavAudioLoader.decodeFileSampleWindowTo16kMono`（`try/finally` 资源释放 + 空转守卫），按左闭右开 `[startSample, endSample)` 精确裁切跨界帧、重采样、多声道混缩与文件尾部。
  - `AndroidM4aProbeAndMuxer.mergeSegmentsTimeline` 改用 `SegmentTimelinePlanner`，修正 2 秒独立 AAC-LC 分段编码填充（`32,000` vs `32,768` 采样点 = 每段 `+48 ms`，300 段累计 `+14.4 s`）引起的持续时间漂移；真实 `MediaCodec` 行为与累计误差仍待真机验证。
- **R04 补处理排队、幂等与语向隔离（`873061d`）**：
  - 新增 `CatchUpRequestQueue` 避免 `catchUpJob?.isActive` 时静默丢失新增 A/B 会话或同会话请求；`startSessionInternal` 切换新正式录音前执行 `cancelAndJoin`；`overrideSourceLang`/`overrideTargetLang` 不再覆盖已可靠保存的语向。
  - 补处理分块改用零填充确定性 ID（`utt_rng_${range.id}_%04d`），重试时跳过 `COMMITTED` 块且绝不覆盖用户修订；全路径重抛 `CancellationException` 并追踪 `failedTranslations`；`SessionReviewScreen` 与 `MainActivity` 接通最小化未知语向手动指定与重试入口；`UtteranceDao`、`SessionExporter`、`SessionRefiner` 统一 `(seqIndex, startMs, id)` 决胜排序。
- **R05 待处理区间持久化安全（`7392101`、`873061d`）**：
  - 新增 `PendingRangePersister.kt` 返回显式 `PendingRangePersistResult`（`Inserted` / `AlreadyExistsIdentical` / `Conflict` / `RetryableFailure` / `FatalFailure`），区分计数同步失败（`countSynced`）；`DailySessionCoordinator` 引入 `SessionGenerationGuard` 与 `pendingMetadataJobs` 并在停录前等待落盘。
  - 复核时同步移除 `persistClosedL3Range` 外层 `runCatching`（避免吞掉 `CancellationException`），并将 `splitAndFlushThermalL3Range` 升级为代际守卫、同步快照语向/序号且受 `pendingMetadataJobs` 跟踪的协程任务。
  - **补处理 L3 暂停边界**：`PendingAudioCatchUpProcessor` 保持循环头部 L3 检查，解码已完成块时允许先安全落盘当前块，随后在下一轮循环立即暂停（`remainingPending` 准确反映未完区间 + 已落盘待译语句，且零重解码丢失）。

---

## 5. 第三轮专项补修（S01–S04，`1c8f301`、`d7fb742`、`9d22cf5`）

- **S01 已知丢失区间与补识别覆盖一致性（`1c8f301`、`d7fb742`）**：
  - `PcmRingBuffer.advanceSilence(count)` 与 `SegmentedM4aRecorder.advanceTimelineTo(targetStartSample)`：支持任意超长（`> 60 s`）丢帧缺口，零分配推进环缓并按真实采样游标推进下一分段起点，消除 60 秒静音截断引起的累计时间轴前移。
  - `DailySessionCoordinator` 在 `startEncodeLoop` 与停录末尾丢帧处即时调用 `persistRecordingLossGapAsync` 持久化 `ENCODE_QUEUE_DROP` 缺口；在 `startAudioFrameLoop` 先登记 `vadLossGaps` 再推进环缓静音；`listRecordedLossGaps` 对活跃会话同时合并 DB 缺口、`encodeLossGaps` 与 `segmentedRecorder.getAbortedSegments()`。
  - `PendingAudioRangeLoader` 在主 M4A 与分段路径均显式通过 `SampleSpanOps.subtract` 扣除已知真实丢失区间（即使补静音后长度与采样数完整也绝不返 `Ready`）；环缓读取前后二次校验 `isRingBufferCleanForRange`，允许用可靠原始环缓补识别且不抹除磁盘丢音记录；明确区分正常环境静音与 `PLAYBACK_MUTE_SILENCE`（均非损失）。
  - `PendingAudioCatchUpProcessor.persistPartialSplit` 强制子区间严格小于父区间并设 `MAX_PARTIAL_SPLIT_DEPTH = 16`，无进展时以 `PARTIAL_NO_PROGRESS` 终止，杜绝无限递归拆分；`SessionReviewScreen` 的 `gapItems` 仅统计 `RecordingSegmentAuditor.isLossGapReason(it.reason)`。
- **S02 补处理队列退出竞态与任务饥饿（`d7fb742`、`9d22cf5`）**：
  - 新增纯 Kotlin `CatchUpScheduler.kt`：单锁串行化入队、启动与退出检查（杜绝退出窗口丢任务与双消费者竞态）；通过 `pollNextEligible` 跳过暂不可运行的历史会话 `B`，避免队后可运行的活跃会话 `A` 饥饿；异常/取消后自动重入队且按 `skippedThisPass` 防忙循环；停录收尾（含合并失败分支）、恢复采集与温控降温后均按条件重新调度；`4,024 ms` 仍明确仅作理论预算。
- **S03 正式录音启动与补处理取消超时（`d7fb742`、`9d22cf5`）**：
  - **底层并发核查**：`PianissimoAsrEngine`、`XAsrStreamingEngine`、`SenseVoiceAsrEngine` 各自持独立 `Dispatchers.Default.limitedParallelism(1)`，`HyMt3Engine` 持 `PriorityEngineGate` + `limitedParallelism(1)`，但跨引擎 `release()`/`load()` 及 `XAsr` 两步 `load`+`decodeUtterance` 无跨协程互斥保护。
  - `CatchUpScheduler` 显式区分 `IDLE` / `RUNNING` / `CANCEL_REQUESTED` / `DETACHED_NATIVE_BUSY`：开录 `startSessionInternal` 仅等待 `150 ms`（保障 `<= 1.0 s` 自动开录不阻塞采集），超时转入 `detachedJobs` 持续追踪并立即置 `asrReady = false`、`mtReady = false`；`applyTrilingualEngineStateLocked` 无论 `forceReloadAsr` 真假只要存在 `hasDetachedBusy()` 均先 `awaitAllDetached()` 再执行 `release()`/`load()`/`warmup`；`ensureMtEngineLoaded` 仅在 `updateUiState == true` 时置位 `mtReady = true`；detached token 迟到回调禁止更新新会话 UI；发动机仍忙时 `startCommitPipelineLoop` 将 ASR 等待上限缩短为 `1.5 s`，优先保存录音并登记 `ENGINE_NOT_READY`。
- **S04 冷启动恢复中的中间未处理区间（`1c8f301`、`d7fb742`）**：
  - `SessionStorageGuard.recoverSingleSessionLocked` 废除仅靠 `max(endMs)` 推断尾部的旧逻辑，改用 `SampleSpanOps` + `RecordingSegmentAuditor.computeUnreconciledSpans` 按真实集合差 `可恢复有效区间 \ 已知丢失区间 \ (已提交/明确空白或失败字幕 ∪ 已有待处理区间)` 计算全部中间未对账区间，登记为 `PendingAudioReasons.RECOVERY_UNVERIFIED`（`failureReason = "RECOVERY_NEEDS_VAD_SCREEN"`，`sourceLang = null`）并按时间锚定 `seqIndex`。
  - 同步修复测试捕获的真实缺陷：当会话无 `audio_segments` 行但主 M4A 可播可定位且完整覆盖时长（无已知丢音）时，不再误报 `[0, end)` 假缺口。
  - `PendingAudioCatchUpProcessor` 在空闲期对 `RECOVERY_UNVERIFIED` 调用 `SileroVadEngine.detectSegments` 筛查：确认纯静音置 `BLANK_OR_FAILED`（`SILENCE_NO_SPEECH`，不生成字幕、不调 ASR）；有语音且语向未知则保留 `PENDING_AUDIO`（`UNKNOWN_SOURCE_LANG_REQUIRES_USER`）。
  - **结构限制留痕**：Room v5 当前不含持久化 VAD 活动或语向切换时间线表，故历史中间未对账区间无法仅凭 DB 证明纯静音或语向纯净，必须保留 `RECOVERY_UNVERIFIED` / `RECOVERY_SHORT_UNVERIFIED` 经空闲 VAD 筛查与人工指定语向处理。

---

## 6. 第四轮专项补修（T01–T03，`c5a387a`、`3daf638`）

- **T01 长时间待处理音频的有界内存补识别（`c5a387a`）**：
  - `PendingAudioCatchUpProcessor.processSession` 废除整段 `loadRangeAudio(sessionId, range)` 预加载，改为按现有 `maxChunkSamples`（默认 `16_000 * 15` = 15 s，工程实现参数，非新增产品阈值）逐窗读取、解码、识别、增量持久化并即时释放临时样本；已 `COMMITTED` 块在调用 `loader.loadRangeAudio` **前**跳过。
  - 未知语向 `RECOVERY_UNVERIFIED` / `RECOVERY_SHORT_UNVERIFIED` 的空闲 VAD 筛查同样按 15 s 有界窗口推进，命中首段语音立即短路返回 `UNKNOWN_SOURCE_LANG_REQUIRES_USER`，仅全窗均为 `false` 且无缺失/异常时才置 `SILENCE_NO_SPEECH`。
  - `PendingAudioRangeLoader` 新增 `maxWindowSamples` 保护（默认 `30 s` = `480_000` 样本，工程实现参数）与 `Long` 溢出检查，拒绝超界单次请求且零解码分配。
  - `WavAudioLoader.decodeFileSampleWindowTo16kMono` 的 `.wav` 分支改用 `RandomAccessFile` 精确字节偏移读取窗口（消除整文件 `readBytes()`），并修复 `bbHdr.getInt(4)` 块长度解析；M4A `MediaCodec` 循环增加稀疏同步点早期 pre-roll 帧丢弃守卫；`AudioWindowSlicer` 增加 `Long > Int.MAX_VALUE` 防溢出检查。
  - **测试边界声明**：`15 / 30 / 60 / 120` 分钟逻辑长度测试通过复用单个 15 s `FloatArray` 验证每次请求上限、并发持有块数（`= 1`）与覆盖进度，**不代表真实设备内存峰值或 120 分钟真机长会表现**；`4,024 ms` 仍仅作理论未持久化预算，真实异常恢复丢音严格 `< 5 s` 仍待真机实测。
- **T02 补处理与 7B 精校、Benchmark 全局互斥（`3daf638`、`0a471c5`）**：
  - 复用既有 `EngineExclusiveArbiter`（零新建冲突仲裁器），新增 `EngineOwner.CATCH_UP`、`LiveReservation`、`tryAcquireOrReserveLive()`、`claimReservedLive()`、`cancelLiveReservation()`、`tryTransferToCatchUp()`、`isHeldBy()` 与锁外 `addOnAvailableListener()`；保持 `isExclusiveNonLiveActive()` 语义仅含 `REFINE_7B || BENCHMARK`（不破坏 `PriorityEngineGate` 与提词插队语义）。
  - `CatchUpScheduler` 在锁外通过 `acquireLease` / `releaseLease` 为每次补处理任务持租约（覆盖加载/预热/ASR/MT/detached 退出），通过 `releasingLeasesCount` 追踪锁外 `releaseLeaseTracked` 并在全部租约真正释放后才唤醒 `awaitAllDetached()`；通过 `kickRequested` 修复 `acquireLease()` 返回 `Busy` 后、重入锁前收到 `kickIfEligible()` 导致的滞留竞态；新增 `attachLeaseToDetachedOrKeep()` 衔接停录时原子转移的 `CATCH_UP` 租约。
  - `DailySessionCoordinator`：实时开录使用 `tryAcquireOrReserveLive()`（不阻塞采集；`liveReservation` 阻断 7B/Benchmark 抢占）；停录收尾若仍有 detached 原生任务则原子转移至 `CATCH_UP`；监听 `addOnAvailableListener` 在 7B/Benchmark 释放后自动唤醒队列；`ensureCamppLoadedAsync` / `applyTrilingualEngineStateLocked` 均校验 `isHeldBy(activeEngineLease)`。
  - `BenchmarkLabController`（全部 7 处入口）与 `MeetingStressTestService` 补充 `invokeOnCompletion` 幂等释放租约兜底，并更新拒绝提示涵盖「后台补识别」。
- **T03 未对账短区间（`< 200 ms`）可追踪性（`c5a387a`）**：
  - 溯源确认 `200 ms`（`3_200` 样本）源自 `31d7757` 的 `finalDurationMs > coveredEndMs + 200L` 毫秒取整容差，并于 `1c8f301` 沿用至 `computeUnreconciledSpans`；**并非** `v1.3.1` 产品阈值，不再用于静默丢弃。
  - 零 Room schema 变更：在 `PendingAudioReasons` 新增 `RECOVERY_SHORT_UNVERIFIED`（不纳入 `LOSS_GAP_REASONS`，不误报为录音丢失）；`RecordingSegmentAuditor.computeUnreconciledSpans` 默认 `minSpanSamples = 1L`，并经 `classifyUnreconciledSpan` 三分留痕：
    - `< 1 ms`（`SUB_MS_ROUNDING`）：`BLANK_OR_FAILED` / `SUB_MS_TIMESTAMP_ROUNDING`（不虚增 `PENDING_AUDIO` 计数）；
    - `[1 ms, 200 ms)`（`SHORT_NEEDS_SCREEN`）：`PENDING_AUDIO` / `RECOVERY_SHORT_NEEDS_VAD_SCREEN`（`sourceLang = null`）；
    - `>= 200 ms`（`STANDARD_NEEDS_SCREEN`）：`RECOVERY_UNVERIFIED` / `RECOVERY_NEEDS_VAD_SCREEN`（`sourceLang = null`）。
  - 第四轮曾引入 `ShortIntervalContextPlanner`（`250 ms` 工程实现参数）尝试扩窗与相邻同文去重（`SHORT_DUPLICATE_ADJACENT_UTTERANCE`），第五轮复核确认存在正白名单缺失、全态未知/重叠边界遗漏及无词级对齐自动提交风险，已于 **§7（`07d5742`、`1ca1a3c`）** 收敛修复并移除 `SHORT_DUPLICATE_ADJACENT_UTTERANCE`；`< 512` 样本区间在未知语向时停泊于 `PENDING_AUDIO` / `VAD_INSUFFICIENT_CONDITION:BELOW_FRAME_SIZE` 保留人工指定入口，**仅人工指定语向后**若仍不足独立识别才转记 `BLANK_OR_FAILED` / `SHORT_TOO_SHORT_FOR_STANDALONE_ASR`（不冒充纯静音或 `COMMITTED`）。

---

## 7. 第五轮限定专项补修与本机收尾纠正（U01–U02、`07d5742`、`1ca1a3c`）

- **U01 / U01-A 短音频类型化 VAD 筛查与可恢复性（`07d5742`、`1ca1a3c`）**：
  - 未修改任何全局 ASR/VAD 参数（维持 `threshold=0.35f` / 室外 `0.58f`、`minSilenceDuration=0.70f`、`maxSpeechDuration=8.0f`、`minSpeechDuration=0.15f`、`windowSize=512`、`sampleRate=16_000`）。在 `core-asr/src/main/kotlin/com/dkapp/asr/SherpaEngines.kt` 新增 `SileroVadConfigSnapshot` 与只读 `currentConfigSnapshot()` 及 `DEFAULT_*` 常量（`release()` 时重置快照）。
  - 在 `PendingAudioCatchUpProcessor.kt` 新增 `SpeechScreenResult`（`SpeechDetected` / `ConfirmedSilence` / `InsufficientCondition` / `Unavailable` / `Error`）及纯 Kotlin `ShortVadScreeningPolicy`：
    - `samples.size < 512`（`windowSize`）→ `InsufficientCondition("BELOW_FRAME_SIZE")`；
    - 检出语音段 → `SpeechDetected`；
    - 数学全零数字静音（`samples.all { it == 0f }`，未新增 RMS 阈值）→ `ConfirmedSilence`；
    - `samples.size < minSpeechFullFrameSamples`（由既有 `0.15f` 与 `512` 帧推导：`ceil(0.15 * 16000 / 512) * 512 = 2,560` 样本 = `160 ms`）→ `InsufficientCondition("BELOW_MIN_SPEECH_DURATION")`；
    - `activeThreshold > defaultThreshold`（如室外降噪 `0.58f`）→ `InsufficientCondition("ELEVATED_THRESHOLD")`，可随阈值恢复重试；
    - `samples.size < minReliableSilenceSamples`（由既有 `0.15f + 0.70f` 推导：`27 * 512 = 13,824` 样本 = `864 ms`）→ `InsufficientCondition("SHORT_WINDOW_INCONCLUSIVE")`；
    - 仅满足上述条件且空检出才判 `ConfirmedSilence` → `BLANK_OR_FAILED` / `SILENCE_NO_SPEECH`。
  - **`U01-A` 收尾纠正（`1ca1a3c`）**：移除 `segSrc == null` 分支对 `BELOW_FRAME_SIZE` 的 `sawTooShortForVad` 提前终止，统一复用既有 `InsufficientCondition` 停泊路径（`PENDING_AUDIO` / `VAD_INSUFFICIENT_CONDITION:BELOW_FRAME_SIZE`、`sourceLang = null`），确保 `DkAppDao.listPendingBySession` 与 `SessionReviewScreen` 仍可发现该区间并供人工指定语向；`isDurationInsufficientFailureReason` 已包含 `BELOW_FRAME_SIZE`，无人工操作时重复恢复不重加载/重筛查；`< 1 ms` 的 `SUB_MS_TIMESTAMP_ROUNDING` 维持原处理。
  - **四态明确区分**：
    1. **未知语向且检测条件不足**：`PENDING_AUDIO` + `VAD_INSUFFICIENT_CONDITION:{BELOW_FRAME_SIZE|BELOW_MIN_SPEECH_DURATION|SHORT_WINDOW_INCONCLUSIVE|ELEVATED_THRESHOLD}`（`sourceLang = null`，保留原始音频与复盘人工指定入口；前三类防轮询，高阈值恢复可重试）；
    2. **人工指定后仍无法独立识别**：`< 512` 样本不强行调 ASR / 不扩窗，转记 `BLANK_OR_FAILED` / `SHORT_TOO_SHORT_FOR_STANDALONE_ASR`；`>= 512` 样本独立 ASR 返空记 `BLANK_OR_FAILED` / `SHORT_BELOW_STANDALONE_ASR_BLANK`（均不冒充 `COMMITTED` 或 `SILENCE_NO_SPEECH`）；
    3. **真实纯静音**：仅在满足条件空检出或数学全零（`>= 512`）时记 `BLANK_OR_FAILED` / `SILENCE_NO_SPEECH`；
    4. **检测器异常或不可用**：`PENDING_AUDIO` + `VAD_ERROR:*` / `VAD_UNAVAILABLE:*`，独立留痕且可重试，`CancellationException` 继续上抛。
  - `DailySessionCoordinator.kt` 实现 `screenSpeech`（保留 `containsSpeech` 兼容桥），不再将活跃录音/已分离令牌/短帧/检测器异常统一折叠为 `null`。
  - **证据边界声明**：
    - `864 ms`（`13,824` 样本）来自既有 `minSpeechDuration=0.15f + minSilenceDuration=0.70f` 与 `windowSize=512` 的工程推导判断，**尚未证明真实 Android 原生 `SileroVadEngine` 在该时长下的静音判断准确率，也不构成新增产品阈值**；
    - 本机 JVM 使用 `sample_da_speech.wav`（`171,556 B` / `85,756` 帧，只读切片，未改动原件）验证策略分类与状态机流转，并附 Python `onnxruntime` 对 `core-asr/src/main/assets/models/silero_vad.onnx`（`643,854 B`）的原始帧概率探针（`80/120/150/199/200 ms` 强语音切片在冷启动下均不足 5 连续帧 `>= 0.35`）；**`third_party/sherpa-onnx/sherpa-onnx-2.0.3.aar` 仅含 Android 端原生实现，真实 Android `SileroVadEngine` 仍待真机验证，模拟分支不代表真实模型准确率**。
- **U02 短区间辅助扩窗正白名单与禁用无对齐自动提交（`07d5742`）**：
  - `ShortIntervalContextPlanner.computeSafeWindow` 重写为严格正白名单（仅向直接邻接且连续的 `COMMITTED` 同语向记录计算参考上下文；覆盖全部处理态的未知/异语向、丢音缺口及部分重叠边界），并因 `PendingDecodeOutput` 不含词级时间戳，凡 `expanded == true` 一律 `autoCommitAllowed = false`（`NO_WORD_ALIGNMENT_IN_DECODE_OUTPUT`）。
  - **`ShortIntervalContextPlanner` 当前仅保留为辅助计算及单元测试对象，正式识别路径 `PendingAudioCatchUpProcessor.processSession` 只加载并解码精确原始目标区间 `[winStart, winEnd)`，不得将辅助计算器测试表述为实际生产扩窗识别成功**；已移除原相邻同文精确去重分支及 `SHORT_DUPLICATE_ADJACENT_UTTERANCE` 常量。
