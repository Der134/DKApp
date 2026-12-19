# A02：运行时可靠性、推理安全与过热保护修复报告（阶段 1A + 1B + 2）

> 对应提交：`d2434da`（Room v4 schema 与 `androidTest` 依赖）、`31d7757`（阶段 1A）、`322c283`（阶段 1B）、`270f9c3`（阶段 2）、`51c3e07`（第一轮补修 1：编码器/分段/恢复/fsync fail-closed）、`a69af85`（第一轮补修 2：待处理音频补识别闭环、采样戳记时间轴、L3 切语追踪、温控滞回与限速）、`7392101`（第二轮补修 1：R01/R05 合并完整性、部分恢复、`SegmentTimelinePlanner`、`PendingRangePersister` 与 DAO 排序）、`873061d`（第二轮补修 2：R02/R03/R04 精确采样窗口裁切、完整覆盖校验加载器、补处理排队与代际守卫）。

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
- **单测**：`SessionPowerThermalPolicyTest.kt`、`SessionReliabilityTest.kt`、`PendingAudioCatchUpProcessorTest.kt`、`PendingAudioRangeLoaderTest.kt`、`AudioWindowSlicerTest.kt`、`PendingRangePersisterTest.kt` 与 `core-audio` / `core-data` 故障注入单测全部通过（全仓 JUnit `234 tests, 0 failures, 0 errors, 0 skipped`）。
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
