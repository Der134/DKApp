# A07：P8 稳定化「第一批（阶段 0 → 阶段 3）」复审交审包

> **强制暂停声明**：针对初审提出的 9 项补修意见已全部完成并经本机验证。按授权边界规定，**本包重新提交后立即暂停，未升级双机正式应用、未清空或降级用户数据库、未启动第二批（阶段 4A / 5A）或 4B / 5B、未安排 120 分钟测试、未训练模型、未晋级 P19.3 v4**，等待复审书面签收。  
> **设备状态**：`adb devices -l` 实测 **`0` 台设备在线**（OPPO Find X9 Ultra `3B1647011PA00000` 与 Xiaomi Pad 7S Pro 12.5 `02888C1205441540` 均未连接）；所有需真机执行或标定的项均诚实标注为「**本机通过，真机项待连机**」，严禁用历史数据或理论预算冒充真机实测。

---

## 1. Git 与只读资产指纹

- **当前分支**：`codex/p8-stabilize`（原地创建于基线 `codex/projectplan` = `2e0a93e21ec6dce6eb2d87e636317deb915fa4c9`；**零历史改写**，未执行 `rebase`/`amend`/`reset`/`git push`）
- **子模块 `third_party/llama.cpp`**：`7258196bf3df9cd7d78e8a00111f5412cf8c55da`（干净，未执行 `git submodule update --force`）
- **Room Schema v5 保护**：`git diff 31d7757 -- core-data/schemas/` 为空（`SCHEMA_DIFF_EXIT=0`）
- **本批完整提交序列**（`codex/projectplan..HEAD`，共 **11** 个提交）：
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
  11. *本提交* — `docs(p8): refresh Batch 1 review package (A01-A04, A07) after review remediation`
- **保留未提交的既有改动**：
  - `M PROJECT_MEMORY.md`（原有 `+110/-1` + 本批 Q8 E1–E10 勘误回写，纯 **LF**，未暂存）
  - `M docs/p19_data_curation_spec.md`（原有 `+17/-8`，`SPEC_DIFF_NORM=True` 与启动前快照一致，未触碰）
- **4 份不可变原件复核（全部 `MATCH=True`）**：

| 文件 | 字节数 | SHA-256 | 核验 |
|---|---:|---|---|
| `DKApp_研发执行方案_v1.3.1.md` | `71,621` | `e175b998ed65f5d0bc5bbe4a0685f2c59772d9426dd2fdfe93cb81afe96299cd` | MATCH |
| `scripts/p17_mt_eval_fixes.py` | `9,313` | `8b2535d97e86df10b62b0e9aece99dd78d4b521f8378a74ea5bc9a665eea69ee` | MATCH |
| `p19_eval_sets/p19_num_clock_probe.jsonl` | `23,361` | `d2a79e23b53d82595f6b44764db1eb4d102becebeab9882e09cccfac5315075d` | MATCH |
| `scripts/p19_common.py` | `38,766` | `1e59783737f4357c594700af9a0add606f09bb13279c3a2f6ad67f6ba8e5dc56` | MATCH |

---

## 2. 复审 9 项补修清单对照表

| # | 复审要求 | 对应提交 | 主要改动与关键保障 | 验证证据与未决说明 |
|---|---|---|---|---|
| 1 | 补齐高温、异常恢复及停录积压待处理音频实际补识别流程 | `51c3e07`、`a69af85` | 新增 `PendingAudioCatchUpProcessor.kt`（15 s 分块、确定性幂等 ID、三级加载器、`sourceLang=null` 保留 `UNKNOWN_SOURCE_LANG_REQUIRES_USER`、支持 `PendingFinalization`/`Unavailable`/空白 ASR/L3 中断）；冷启动支持多会话补处理，`startSessionInternal` 取得租约后先取消 `catchUpJob` | `PendingAudioCatchUpProcessorTest` 通过；真机 M4A 解码与长会回放待连机 |
| 2 | 修复编码器超时后静默接受无效写入 | `51c3e07` | `M4aMediaCodecEncoder.kt` 新增 `M4aEncoderStateException` 与 `EncoderInputWaitGuard`，移除 `codec == null`/已关闭静默 `return`；超时/故障熔断并删截断输出，`close()` 上报 `muxer.stop()`/`fd.sync()` 错误；`SegmentedM4aRecorder.kt` 连续失败熔断、`onSegmentAborted` 落盘 `SEGMENT_ABORT:...` | `:core-audio:testDebugUnitTest` 通过；真机 `MediaCodec` 超时待连机 |
| 3 | 修复合并失败仍结束会话及无有效音频仍报告恢复成功 | `51c3e07`、`a69af85` | `mergeFinalizedSegmentsOnStop` 返回 `MergeStopResult`；`Failed` 时保持 `endedAt = null`、标 `PENDING_RECOVERY` 并保留 `seg_*.m4a`；`stopSessionAndAwait` 返回 `null`、`stopSessionAndRefineForReview` 安全中止；`recoverSingleSessionLocked` 要求 `valid && seekable && durationMs > 0L`，否则标 `RecoveryStates.FAILED` / `recovered = false` | `SessionStorageAndRecoveryTest` 与 `:feature-session:testDebugUnitTest` 通过；真机强杀回放待连机 |
| 4 | 核查双队列丢帧、采样时间轴、积压切语及 L3 切语竞态 | `a69af85` | `AudioTimelineTracker.advanceRange` 生产者端原子戳记且不重复累加丢帧样本；队列 `gap > 0L` 等长静音填充、无条件重置 VAD 并同步 `vadEpochArchiveSample`；`archiveRingBuffer.readExactRangeByAbsoluteSamples` 避开丢帧静音填充；`overlapping` 尾段未完返回 `PendingFinalization`；`ThermalL3RangeTracker` 单锁防重叠/漏段/滞后重开；非 L3 持久化 `FRAME_QUEUE_DROP`、`commitCh` 持久化 `ENGINE_SWITCH_DEFERRED` | `SessionReliabilityTest` 通过；双机高负载丢帧与切语待连机 |
| 5 | 补齐温控恢复防抖和补处理限速逻辑（候选参数待标定） | `a69af85` | `ThermalHysteresisConfig` 显式 **`isCalibrated = false`**；`ThermalHysteresisTracker`（升档与 `L1→L0` 立即生效，退出 L2/L3 须温度死区 + `dwellMs` 驻留）；`CatchUpRateLimiter`（L0/L1 基础速率、L2 半速、L3 阻断） | `SessionPowerThermalPolicyTest` 通过；实测温度阈值与速率待双机 4A/4B 标定 |
| 6 | 将 `4,024 ms` 修正为理论预算，补封装、同步落盘和故障路径验证 | `51c3e07`、`a69af85` | `SegmentedM4aRecorder.computeTheoreticalUnpersistedBudgetMs()` 及代码/文档统一标为**理论未持久化预算**；新增 `SegmentFileOps`、`FileOps.fsync(file): Boolean` 失败阻断重命名与故障路径注入单测 | `:core-audio` + `:core-data` 单测全绿；真机落盘延迟与断电测试待连机 |
| 7 | G10 补跑原始 80 条错答，新增多事件金额、数量与单位交换反例 | `7fad602` | `p19_common_v13.py` 升至 `v13.2`（规范化单位标签含单数 `krone`、单位锚定词数、有序数列与 `unit_mismatch`）；`test_p19_common_v13.py` 复现 `probe_nc.py` 旧版 **`51/80`**（`27/40+24/40`）并验证新版 **`0/80`**（双模式）+ `40/40` `cases` + `probe_nc.out` 8 条逐字 `verify` + 中/英多事件交换反例 | `test_p19_common_v13.py` `10/10 OK`；`discover test_p19_*.py` `38 ran, OK (skipped=1)` |
| 8 | 补齐未跟踪测试材料、资产清单及推机脚本的可复现交付方式 | `7fad602` | 新增并跟踪 `scripts/gen_p19_v13_eval_sets.py`、`scripts/rebuild_models_manifest.py`、`scripts/push_p14_lexicon_trio.ps1`、`docs/p8_stabilize/assets_manifest_v13.json{,.sha256}`；`git add -f` 仅纳入 4 份轻量 `p19_eval_sets/*v13*` 文本文件（不含 `push/`、`models_staging/` 或 GB 级二进制） | `--verify-snapshot` SHA 与本地 `manifest.json` 完全一致（`11e58ab1...`）；PowerShell 解析 `0` 错误 |
| 9 | 更新 `A01–A04, A07`，按真实证据重新判定 G01–G18 | *本提交* | 按最新构建/单测/符号/权限证据全面刷新 `A01–A04, A07`，明确区分纯本机通过与真机待连机项 | 见下表：通过 `6` / 本机通过，真机项待连机 `12` / 失败 `0` |

---

## 3. G01–G18 逐项复审证据表

> 口径说明：凡依赖真机运行期、真实传感器/编码器、`androidTest` 实体机迁移、或未有 host C++ 运行时覆盖的项，一律如实标注「**本机通过，真机项待连机**」。

| 编号 | 检查项 | 阻断范围 | 状态 | 对应提交 | 验证命令与原始输出摘要 | 产物 / 证据路径 |
|---|---|---|---|---|---|---|
| G01 | 基线与完整资产冻结 | 4A | **本机通过，真机项待连机** | `322c283`、`7fad602` | 本地 §5.2 + 可选资产路径/SHA 全匹配；`assets_manifest_v13.json` 385 条已入库并与 live `manifest.json` SHA 一致；`scripts/push_p14_lexicon_trio.ps1` 已入库；**待连机**：旧 APK/可读 `dkapp_offline.db` 备份、R1–R4 旧版短测与 15m 压测基线 | `A01`、`assets_manifest_v13.json` |
| G02 | 暂停与切源（`DK-V2-03/05`） | 4A | **本机通过，真机项待连机** | `31d7757`、`a69af85` | `SessionReliabilityTest` 通过（`CaptureSourceStateMachine` 保留原签名、`requestId` 守卫、D05 不自动切麦）；**待连机**：真机 `MediaProjection` 拒绝/撤销与暂停切源验证 | `SessionReliabilityTest.kt`、`A02` |
| G03 | 外放静音恢复（`DK-V2-01`） | 4A | **本机通过，真机项待连机** | `31d7757` | `PlaybackMuteAndEncoderTest` 通过；**待连机**：真机外放中途取消/切蓝牙静音恢复验证 | `PlaybackMuteAndEncoderTest.kt`、`A02` |
| G04 | 静音期字幕时间轴同步 | 4A | **本机通过，真机项待连机** | `31d7757`、`a69af85` | `AudioTimelineTracker.advanceRange` 生产者端原子戳记、丢帧静音填充、无条件 VAD reset 与 epoch 同步；`SessionReliabilityTest` 通过；**待连机**：真机静音窗与拥塞下音字同步实测 | `DailySessionCoordinator.kt`、`A02` |
| G05 | 停录排空、编码上限与未持久化预算（`DK-V2-02/04/06`） | 4A | **本机通过，真机项待连机** | `31d7757`、`51c3e07`、`a69af85` | fail-closed 编码器/分段熔断、`fsync` 错误上抛、合并失败禁 `finishSession`；**`4,024 ms` 明确标为理论未持久化预算**；**待连机**：真机编码超时、停录排空延迟与 `< 5 s` 实测 | `M4aMediaCodecEncoder.kt`、`SegmentedM4aRecorder.kt`、`A02` |
| G06 | 异常恢复与清理（`DK-V4-01/04`） | 4A | **本机通过，真机项待连机** | `31d757`、`51c3e07`、`a69af85` | `SessionStorageAndRecoveryTest` 通过（`fsync` 校验、无有效音频返 `FAILED`/`recovered=false`、`deleteSession` 追踪与 `FAILED` 孤儿清理）；`PendingAudioCatchUpProcessorTest` 通过；**待连机**：真机强杀与断电回放 | `SessionStorageGuard.kt`、`PendingAudioCatchUpProcessorTest.kt`、`A02` |
| G07 | Room `v4→v5` 迁移（`DK-V4-02`） | 4A | **本机通过，真机项待连机** | `d2434da`、`31d7757` | `git diff 31d7757 -- core-data/schemas/` 为空；`DkAppMigration4To5Test` (`sqlite-jdbc`) 通过；`core-data-debug-androidTest.apk` = **`74,149,218 B`**；**待连机**：隔离测试包 `com.dkapp.data.test` 实体机迁移与真实 v4 DB 副本 | `core-data/schemas/.../{4,5}.json`、`core-data-debug-androidTest.apk` |
| G08 | 引擎互斥与优先级门控（`DK-V3-01/02`、`DK-V1-01`） | 4A | **通过** | `31d7757` | `EngineArbiterAndGateTest` 通过（双优先级队列、取消不死锁、7B 全局独占、压测不抢占） | `EngineExclusiveArbiter.kt`、`HyMt3Engine.kt`、`A02` |
| G09 | 英语 TTS 离线 fail-closed | 4A | **本机通过，真机项待连机** | `322c283` | `OfflineEnglishTtsPolicyTest` 通过（拒联网/未知语音返 `MissingVoicePack`，超时返 `Error`）；**待连机**：双机离线语音包清单与飞行模式实播验证 | `OfflineEnglishTtsPlayer.kt`、`A02` |
| G10 | 两入口自检（阶段 1D，`v13.2`） | 新版数字成绩及 5B | **通过** | `d524b10`、`7fad602` | `test_p19_common_v13.py` → **`Ran 10 tests in 0.180s — OK`**（金标 `40/40`、等价 `40/40`、`probe_nc.py` 复现旧版 **`51/80`** / 新版双模式 **`0/80`**、`cases` `40/40`、8 条逐字 `verify`、中/英多事件金额/数量/单位交换、Q5、`MANUAL_REVIEW` 隔离、两份夹具对齐）；`discover test_p19_*.py` → **`Ran 38 tests in 4.776s — OK (skipped=1)`** | `A04`、`a04_rescore_diff.json`、`p19_eval_sets/*v13*` |
| G11 | `llama_jni`/KV 失步与 NDK 构建（`DK-V3-03/04`） | 4A | **本机通过，真机项待连机** | `322c283` | 自新鲜 `app-release.apk` 提取 `lib/arm64-v8a/libllama_jni.so`，`llvm-nm.exe`：**`TOTAL_JAVA=14`、`LLAMA_BRIDGE=6`、`LEAKED_UTF8=0`**；Commit `#14` BOS 逻辑未改；`HyMt3EngineTest` 全绿；**待连机**：本机无 host C++ 编译器，UTF-8 边界与 JNI 回调异常运行期行为待真机验证 | `jni_utf8_utils.h`、`llama_jni.cpp`、`A02` |
| G12 | SAF 路径穿越与词库并发（`DK-V4-03`、`DK-V5-01`） | 4A | **通过** | `322c283` | `ModelRegistrySecurityAndSelectionTest` + `LexiconConcurrencyTest` 通过 | `ModelRegistry.kt`、`core-dictionary`、`A02` |
| G13 | 长会 `O(n²)` 与语义缓存碰撞（`DK-V2-08`） | 4A | **通过** | `31d7757`、`322c283` | `UtteranceEntityCache`（已恢复完整原始契约）+ `distinctUntilChanged`；`SessionSemanticRrfSearchTest` 验证 `"v2|"` hash | `SessionSemanticSearchManager.kt`、`A02` |
| G14 | 清单/推机脚本与选模排序统一 | 4A | **本机通过，真机项待连机** | `322c283`、`7fad602` | `assets_manifest_v13.json`、`rebuild_models_manifest.py`、`push_p14_lexicon_trio.ps1` 已入库并校验通过；`ModelRegistrySecurityAndSelectionTest` 覆盖跨目录 `bf16`/`f16`/`q8_0`；**待连机**：端侧文件 SHA 与实际加载路径核验 | `A01`、`scripts/push_*.ps1`、`ModelRegistry.kt` |
| G15 | 逐段语言归属与 7B 精校（D04） | 4A | **本机通过，真机项待连机** | `677dbcd`、`a69af85` | `LanguageBoundaryTest` + `SessionRefinerLanguageIsolationTest` + `PendingAudioCatchUpProcessorTest`（缺失语向停 `PENDING_AUDIO`）通过；**待连机**：真机多语混说切换与 7B 按段精校实测 | `A03`、`PendingAudioCatchUpProcessor.kt` |
| G16 | 丹麦语预处理隔离与跨端对齐 | 4A | **通过** | `677dbcd`、`d524b10`、`7fad602` | 9 处原 `normalizeClockTrapsForMt`、3 处 `translateWithRawPrompt`、14 处生产 `.translate(` 核对完毕；Kotlin 单测与 Python `p19_common_v13.py`（`v13.2`）两份夹具 `100%` 对齐 | `A03`、`p19_danish_mt_prenorm_cases_v13.json` |
| G17 | 过热保护状态机、滞回防抖与限速（Q3） | 4A | **本机通过，真机项待连机** | `270f9c3`、`a69af85` | `SessionPowerThermalPolicyTest` 覆盖原始字面量 `0..6`、`389/390/429/430`、冲突信号、`ThermalHysteresisTracker`、`isCalibrated == false`、`CatchUpRateLimiter`；**待连机**：双机组合场景与候选初值实测标定 | `SessionPowerThermalPolicy.kt`、`DailySessionCoordinator.kt`、`A02` |
| G18 | APK 构建与离线权限 | 4A | **通过** | 全部 | 新鲜 `app-release.apk` = **`24,666,178 B`（`23.52 MiB < 60 MiB`）**，`sha256=6d946ba8266a3542dc6fa149c21bd6a2d4b51275fd4c69637fcae66d30502724`；`BAD_PERMS_AAPT2=0`、`BAD_PERMS_MERGED=0`、`BAD_RELEASE_DEPS=0`、`BAD_DEBUG_DEPS=0` | `app/build/outputs/apk/release/app-release.apk` |

### 汇总统计
- **全仓 Gradle JUnit**：`tests=206, failures=0, errors=0, skipped=0`（较初审 `191` 新增 `15` 项补修单测）
- **G01–G18 状态分布**：**通过 `6` 项**（G08、G10、G12、G13、G16、G18） · **本机通过，真机项待连机 `12` 项**（G01–G07、G09、G11、G14、G15、G17） · **失败 `0` 项**

### 最新构建产物指纹

| 产物 | 字节数 | SHA-256 |
|---|---:|---|
| `app/build/outputs/apk/release/app-release.apk` | `24,666,178`（`23.52 MiB`） | `6d946ba8266a3542dc6fa149c21bd6a2d4b51275fd4c69637fcae66d30502724` |
| `app/build/outputs/apk/debug/app-debug.apk` | `39,801,140`（`37.96 MiB`） | `63c1b77963cef122f2acb56140cfa2b1d2413463d93570ff8fb6ed005975d400` |
| `core-data/build/outputs/apk/androidTest/debug/core-data-debug-androidTest.apk` | `74,149,218`（`70.71 MiB`） | `8a2df3ac7190e6710407c21d22e9822f950e70feec433a7dc44c719ba929c771` |

### G11 `libllama_jni.so` 导出符号原始输出（提取自最新 `app-release.apk`）

```text
APP_RELEASE_TOTAL_JAVA=14 APP_RELEASE_LLAMA_BRIDGE=6 APP_RELEASE_LEAKED_UTF8=0
  0000000000150290 T Java_com_dkapp_mt_LlamaBridge_nativeInit
  0000000000150780 T Java_com_dkapp_mt_LlamaBridge_nativeSetThreads
  00000000001507b4 T Java_com_dkapp_mt_LlamaBridge_nativeWarmupPrefix
  000000000015109c T Java_com_dkapp_mt_LlamaBridge_nativeTranslate
  0000000000152e0c T Java_com_dkapp_mt_LlamaBridge_nativeRelease
  0000000000152e84 T Java_com_dkapp_mt_LlamaBridge_nativeTrimMemory
```

### G18 `aapt2 dump permissions` 原始输出（最新 `app-release.apk`）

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

## 4. 待连机阻塞项与待拍板事项

- **待连机（`adb devices -l` = `0`）**：
  1. 双机旧签名 APK 与可读 `dkapp_offline.db` 副本备份可行性（正式 `release` 包设 `android:allowBackup="false"` 且非 `debuggable`，连机后先检 `run-as`，不可行须立即停顿报备）。
  2. R1–R4 旧版短测与 15 分钟并发压测基线。
  3. 隔离测试包 `com.dkapp.data.test` 设备端 Room `v4→v5` 迁移验证。
  4. 编码超时/停录排空/`< 5 s` 真实未持久化窗口实测、强杀恢复回放、双队列丢帧与 L3 切语实测、离线 TTS 实播、C++ UTF-8/异常运行期测试、端侧资产 SHA 核验、多语混说与 7B 隔离实测、以及 `ThermalHysteresisConfig` 双机标定。
- **待项目组拍板**：`待定一`（`sample_da_speech.wav` 保持 `85,756` 帧原件未截取）与 `待定二`。
- **数据缺口**：本地无 P8 `nc_40` 逐题预测与 `scratch/m3_3_audit` 目录；严格排除盲测集 `p16_wild_real_150*`。

**本复审包提交完毕，立即停止并等待总管与项目组书面复审。**
