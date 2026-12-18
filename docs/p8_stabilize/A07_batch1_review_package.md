# A07：P8 稳定化「第一批（阶段 0 → 阶段 3）」交审停顿包

> **强制暂停声明**：第一批全部**纯本机工作**已完成并经本地验证。按授权边界规定，**本包提交后立即暂停，未升级双机、未启动第二批（阶段 4A / 5A）或 4B / 5B**，等待总管与项目组书面放行。  
> **设备状态**：`adb devices -l` 实测 **`0` 台设备在线**（OPPO Find X9 Ultra `3B1647011PA00000` 与 Xiaomi Pad 7S Pro 12.5 `02888C1205441540` 均未连接）；所有涉及真机的项目均诚实标记为「**待连机**」，严禁用历史数据冒充。

---

## 1. Git 与只读资产指纹

- **当前分支**：`codex/p8-stabilize`（原地创建于基线 `codex/projectplan` = `2e0a93e21ec6dce6eb2d87e636317deb915fa4c9`；**未**执行 `git push`）
- **子模块 `third_party/llama.cpp`**：`7258196bf3df9cd7d78e8a00111f5412cf8c55da`（干净，未执行 `git submodule update --force`）
- **本批提交序列**（`codex/projectplan..HEAD`）：
  1. `d2434da` — `chore(data): export Room v4 schema and configure androidTest migration deps`
  2. `31d7757` — `fix(session,data,audio,mt): implement Stage 1A reliability, Room v4->v5 migration, and engine arbiter`
  3. `322c283` — `fix(mt,data,dictionary,review): implement Stage 1B safety, JNI/KV sync, and asset alignment`
  4. `677dbcd` — `fix(nlp,mt,session,review,dictionary,benchmark): implement Stage 1C language separation and Danish rule fixes`
  5. `d524b10` — `feat(eval): add p19_common_v13 numeric/clock evaluator, v13 fixtures, and A04 rescore script`
  6. `270f9c3` — `fix(session): implement Stage 2 thermal protection (Q3 LIGHT/MODERATE->L2, battery temp, L3 pure-record)`
  7. *本提交* — `docs(p8): add Batch 1 Stage 3 review package (A01-A04, A07-A08)`
- **保留未提交的既有改动**：
  - `M PROJECT_MEMORY.md`（原有 `+110/-1` + 本批 Q8 E1–E10 勘误回写，纯 **LF** 换行，未暂存）
  - `M docs/p19_data_curation_spec.md`（原有 `+17/-8`，`SPEC_DIFF_NORM=True` 与启动前快照一致，未触碰）
- **4 份不可变原件复核（全部 `MATCH=True`）**：

| 文件 | 字节数 | SHA-256 | 核验 |
|---|---:|---|---|
| `DKApp_研发执行方案_v1.3.1.md` | `71,621` | `e175b998ed65f5d0bc5bbe4a0685f2c59772d9426dd2fdfe93cb81afe96299cd` | MATCH |
| `scripts/p17_mt_eval_fixes.py` | `9,313` | `8b2535d97e86df10b62b0e9aece99dd78d4b521f8378a74ea5bc9a665eea69ee` | MATCH |
| `p19_eval_sets/p19_num_clock_probe.jsonl` | `23,361` | `d2a79e23b53d82595f6b44764db1eb4d102becebeab9882e09cccfac5315075d` | MATCH |
| `scripts/p19_common.py` | `38,766` | `1e59783737f4357c594700af9a0add606f09bb13279c3a2f6ad67f6ba8e5dc56` | MATCH |

---

## 2. G01–G18 逐项证据表

> 注：本表禁止以平均值掩盖单项失败；凡包含真机步骤而 `adb` 在线为 `0` 台的条目，均显式标注「本机通过，真机项待连机」。

| 编号 | 检查项 | 阻断范围 | 状态 | 对应提交 | 验证命令与原始输出摘要 | 产物 / 证据路径 |
|---|---|---|---|---|---|---|
| G01 | 基线与完整资产冻结 | 4A | **本机通过，真机项待连机** | `322c283`、`d524b10` | 本地 §5.2 + CAM++/X-ASR/SenseVoice/Piper 路径与 SHA 全匹配；P11 同字节不同 SHA 已区分；长会缺口已登记；**待连机**：旧 APK/可读 `dkapp_offline.db` 备份、R1–R4 旧版短测与 15m 压测基线 | `docs/p8_stabilize/A01_baseline_and_assets.md` |
| G02 | 暂停与切源（`DK-V2-03/05`） | 4A | **通过**（本机单测） | `31d7757` | `.\gradlew.bat testDebugUnitTest` → `SessionReliabilityTest` 等全绿（全仓 `191 tests, 0 failures, 0 errors, 0 skipped`） | `feature-session/src/test/kotlin/com/dkapp/session/SessionReliabilityTest.kt`、`A02` |
| G03 | 外放静音恢复（`DK-V2-01`） | 4A | **通过**（本机单测） | `31d7757` | `.\gradlew.bat testDebugUnitTest` → `PlaybackMuteAndEncoderTest` 通过 | `feature-session/src/test/kotlin/com/dkapp/session/PlaybackMuteAndEncoderTest.kt`、`A02` |
| G04 | 静音期字幕时间轴同步 | 4A | **通过**（本机单测） | `31d7757` | `AudioTimelineTracker` 统一时间基与静音填充；`SessionReliabilityTest` 通过 | `DailySessionCoordinator.kt`、`A02` |
| G05 | 停录排空与编码上限（`DK-V2-02/04/06`） | 4A | **通过**（本机单测） | `31d7757` | `AtomicInteger` 序号、`stopMutex` §6.3 三态对账、`M4aMediaCodecEncoder` 超时上限、`4,024 ms < 5,000 ms` 窗口；`PlaybackMuteAndEncoderTest` + `SessionReliabilityTest` 通过 | `A02_runtime_and_inference_fixes.md` |
| G06 | 异常恢复与清理（`DK-V4-01/04`） | 4A | **本机通过，真机项待连机** | `31d7757` | 本地 `SessionStorageAndRecoveryTest` 通过（5 类断点、清理排除未结束/恢复中、删失败留路径、`deleteSession` 原子追踪）；**待连机**：真机强杀进程与断电模拟回放 | `core-data/src/test/kotlin/com/dkapp/data/repo/SessionStorageAndRecoveryTest.kt`、`A02` |
| G07 | Room `v4→v5` 迁移（`DK-V4-02`） | 4A | **本机通过，真机项待连机** | `d2434da`、`31d7757` | 已先导出 `4.json` (`25,676 B`) 再升 v5 导出 `5.json` (`36,044 B`)；移除 destructive migration；`DkAppMigration4To5Test` (`sqlite-jdbc`) 通过；`:core-data:assembleDebugAndroidTest` 产出 `74,149,218 B`；`release/debugRuntimeClasspath` 测试依赖 = **`0`**；**待连机**：隔离测试包 `com.dkapp.data.test` 设备迁移与真实 v4 DB 副本 | `core-data/schemas/.../{4,5}.json`、`core-data-debug-androidTest.apk` |
| G08 | 引擎互斥与优先级门控（`DK-V3-01/02`、`DK-V1-01`） | 4A | **通过**（本机单测） | `31d7757` | `EngineArbiterAndGateTest` 通过（保留双优先级队列、取消不死锁、7B 全局独占、压测不抢占） | `EngineExclusiveArbiter.kt`、`HyMt3Engine.kt`、`A02` |
| G09 | 英语 TTS 离线 fail-closed | 4A | **通过**（本机单测） | `322c283` | `OfflineEnglishTtsPolicyTest` 通过（拒联网/未知语音返回 `MissingVoicePack`，超时返回 `Error`） | `OfflineEnglishTtsPlayer.kt`、`A02` |
| G10 | 两入口自检（阶段 1D） | 新版数字成绩及 5B | **通过** | `d524b10` | `python -m unittest -v scripts/test_p19_common_v13.py` → **`Ran 8 tests in 0.300s — OK`**（金标 `40/40`、等价 `40/40`、错答 **`0/80`** 放行、`nc_17`/`nc_20` Q5、`MANUAL_REVIEW` 隔离、双事件互换拒、两份预归一化夹具对齐）；`discover test_p19_*.py` → **`Ran 36 tests in 9.415s — OK (skipped=1)`** | `docs/p8_stabilize/A04_numeric_evaluator_report.md`、`a04_rescore_diff.json` |
| G11 | `llama_jni`/KV 失步与 NDK 构建（`DK-V3-03/04`） | 4A | **通过** | `322c283` | 从 `app-release.apk` 提取 `lib/arm64-v8a/libllama_jni.so`，`llvm-nm.exe -D --defined-only`：**`APP_RELEASE_TOTAL_JAVA=14`、`APP_RELEASE_LLAMA_BRIDGE=6`、`APP_RELEASE_LEAKED_UTF8=0`**；Commit `#14` BOS/模板逻辑（L25–155, L353, L419）**`0 diff`**；`HyMt3EngineTest` 与 `test_p18_common.py` (`39 tests OK, skipped=1`) 全绿 | `core-mt/src/main/cpp/jni_utf8_utils.h`、`llama_jni.cpp`、`A02` |
| G12 | SAF 路径穿越与词库并发（`DK-V4-03`、`DK-V5-01`） | 4A | **通过**（本机单测） | `322c283` | `ModelRegistrySecurityAndSelectionTest` + `LexiconConcurrencyTest` 通过（`../` 拦截、`.tmp`+SHA 原子写、`ReentrantReadWriteLock`、`mmap` 释放） | `ModelRegistry.kt`、`core-dictionary`、`A02` |
| G13 | 长会 `O(n²)` 与语义缓存碰撞（`DK-V2-08`） | 4A | **通过**（本机单测） | `31d7757`、`322c283` | `UtteranceEntityCache` + `distinctUntilChanged`；`SessionSemanticRrfSearchTest` 验证 `"v2|"` hash 纳入 `sessionTitle` 与 `modelIdentity` | `SessionSemanticSearchManager.kt`、`A02` |
| G14 | 清单/推机脚本与选模排序统一 | 4A | **本机通过，真机项待连机** | `322c283` | `manifest.json` 385 条（`/` 路径，清 630 MB 旧项）、3 份 `.ps1` 解析 `0` 错误且对齐 A01；`ModelRegistrySecurityAndSelectionTest` 覆盖跨目录 `bf16`/`f16`/`q8_0` 与同档多文件歧义；**待连机**：端侧文件 SHA 与实际加载路径核验 | `A01`、`ModelRegistry.kt`、`scripts/push_*.ps1` |
| G15 | 逐段语言归属与 7B 精校（D04） | 4A | **通过**（本机单测） | `677dbcd` | `LanguageBoundaryTest` + `SessionRefinerLanguageIsolationTest` 通过；`fromCodeOrNull` 缺失/未知返回 `null` | `docs/p8_stabilize/A03_language_and_danish_rules.md` |
| G16 | 丹麦语预处理隔离与跨端对齐 | 4A | **通过** | `677dbcd`、`d524b10` | 9 处原 `normalizeClockTrapsForMt`、3 处 `translateWithRawPrompt`、14 处生产 `.translate(` 逐条核对完毕；`DanishEntityEngineTest` + `DanishMtPreNormalizerTest`（两份 JSON 夹具）+ `HyMt3EngineTest` + Python `p19_common_v13.py` 全绿 | `docs/p8_stabilize/A03_language_and_danish_rules.md` |
| G17 | 过热保护状态机（Q3） | 4A | **本机通过，真机项待连机** | `270f9c3` | `SessionPowerThermalPolicyTest` 原始字面量 `0..6`、`389/390/429/430`、冲突信号、`2→3→4→2`、Q3 `LIGHT`/`MODERATE→L2` 与 `ThermalPureRecordGuard` 优先级全绿；**待连机**：双机组合场景与 `ThermalHysteresisConfig` 实测标定 | `SessionPowerThermalPolicy.kt`、`DailySessionCoordinator.kt`、`A02` |
| G18 | APK 构建与离线权限 | 4A | **通过** | 全部 | `app-release.apk` = **`24,638,746 B`（`23.5 MiB` / `24.64 MB < 60 MiB`）**，`sha256=237460bd55e553fa98e46d7943e2662c78f75fde14589ebb40f15da1547d0d20`；`aapt2 dump permissions` **`BAD_PERMS_AAPT2=0`**；合并清单 **`BAD_PERMS_MERGED=0`**；`releaseRuntimeClasspath` **`BAD_RELEASE_DEPS=0`**；`debugRuntimeClasspath` **`BAD_DEBUG_DEPS=0`** | `app/build/outputs/apk/release/app-release.apk` |

### G11 `libllama_jni.so` 导出符号原始输出（提取自 `app-release.apk`）

```text
APP_RELEASE_TOTAL_JAVA=14
APP_RELEASE_LLAMA_BRIDGE=6
APP_RELEASE_LEAKED_UTF8=0
0000000000150290 T Java_com_dkapp_mt_LlamaBridge_nativeInit
0000000000152e0c T Java_com_dkapp_mt_LlamaBridge_nativeRelease
0000000000150780 T Java_com_dkapp_mt_LlamaBridge_nativeSetThreads
000000000015109c T Java_com_dkapp_mt_LlamaBridge_nativeTranslate
0000000000152e84 T Java_com_dkapp_mt_LlamaBridge_nativeTrimMemory
00000000001507b4 T Java_com_dkapp_mt_LlamaBridge_nativeWarmupPrefix
```

### G18 `aapt2 dump permissions` 原始输出（`app-release.apk`）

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
```

- `app-debug.apk`：`39,124,880 B`（`37.31 MiB` / `39.12 MB`），`sha256=77c101b429e0b0504212d9e838bec04ae9b1cfa02df94dce4c9d9d9ead14b4da`
- `core-data-debug-androidTest.apk`：`74,149,218 B`（`70.71 MiB` / `74.15 MB`），`sha256=f29090c96badf7a2f3a7d163c68ba95611c4f02222098d02ce001bb04296a270`

---

## 3. 交付物索引

- [A01_baseline_and_assets.md](file:///F:/workspace/DKApp/docs/p8_stabilize/A01_baseline_and_assets.md) — 完整资产清单、P11 同字节不同 SHA 区分、长会缺口登记、`manifest.json` 与脚本指纹
- [A02_runtime_and_inference_fixes.md](file:///F:/workspace/DKApp/docs/p8_stabilize/A02_runtime_and_inference_fixes.md) — 阶段 1A + 1B + 2 修复与 `4,024 ms` 窗口 / Q3 温控表
- [A03_language_and_danish_rules.md](file:///F:/workspace/DKApp/docs/p8_stabilize/A03_language_and_danish_rules.md) — 阶段 1C 语言分离、9 处原预处理入口、3 处 raw prompt、14 处 `.translate(` 核对与丹麦语规则边界
- [A04_numeric_evaluator_report.md](file:///F:/workspace/DKApp/docs/p8_stabilize/A04_numeric_evaluator_report.md) & [a04_rescore_diff.json](file:///F:/workspace/DKApp/docs/p8_stabilize/a04_rescore_diff.json) — G10 双入口自检与 P19.2 v3 非盲新旧差异
- [A07_batch1_review_package.md](file:///F:/workspace/DKApp/docs/p8_stabilize/A07_batch1_review_package.md) — 本交审包
- [A08_project_memory_errata.md](file:///F:/workspace/DKApp/docs/p8_stabilize/A08_project_memory_errata.md) — Q8 E1–E10 勘误核实、LF 检查与统一 diff

---

## 4. 未决项、待连机阻塞清单与建议

### 4.1 阻断放行第二批的待连机项
1. **`adb` 0 台设备在线**：需连接 OPPO Find X9 Ultra（`3B1647011PA00000`）与 Xiaomi Pad 7S Pro 12.5（`02888C1205441540`）后依次完成：
   - 备份双机旧签名 APK 与可读 `dkapp_offline.db`（及录音副本）；
   - 采集 R1–R4 旧版短测与 15 分钟并发压测基线；
   - 在隔离测试包 `com.dkapp.data.test` 上运行 `:core-data:connectedDebugAndroidTest`（测完卸载 `com.dkapp.data.test`，不碰触 `com.dkapp`）；
   - 核验端侧各模型实际加载路径与 SHA-256（尤其区分 P11 同字节不同 SHA 文件与 OCR `mmproj-q8_0`）；
   - 双机强杀/断电恢复验证及温控组合场景与 `ThermalHysteresisConfig` 标定。
2. **正式 `release` 包备份可行性风险**：`app/src/main/AndroidManifest.xml:27` 为 `android:allowBackup="false"` 且 `release` 构建非 `debuggable`。未 root 真机上 `adb shell run-as com.dkapp` 与 `adb backup` 预计均不可用，且当前 App 无整库 `dkapp_offline.db` 导出通道。连机后若无法合法取得可读副本，须立即停顿报备决策，严禁绕过权限或跳过备份。
3. **本地缺失材料登记**：
   - 本地无 P8（`Q8_0`/`Q4_K_M`）的 `nc_40` 逐题预测与 `scratch/m3_3_audit` 归档（已如实登记于 A04）。
   - 本地无 `gtcrn` `.onnx` 模型文件（运行时已优雅回退至 80 Hz 高通滤波）。
   - `120 分钟真实会议`（4B）在 A01 登记缺口，不阻断 4A/5A。

### 4.2 对 `待定一 / 待定二` 的建议（供项目组放行前拍板）
- **`待定一`（丹麦语指定 5 秒样本与重复测试判定）**：仓库 `sample_da_speech.wav` 实为 `85,756` 帧（`5.35975 s`），当前原样保留。建议在以下二者选一并在 4A 开测前书面冻结：① 另录/指定精确 `80,000` 采样点独立样本（固定 SHA-256、4 线程、1 次冷启 + 5 次热跑取中位与 P95、纯 `decodeMs` 不含模型加载）；② 明确授权从 `sample_da_speech.wav` 截取 `[0, 80000)` 帧并重新登记 SHA-256。双门槛维持 `< 300 ms` 且 `RTF < 0.06`。
- **`待定二`（§13.4 待定指标阈值与统计口径）**：建议在查看修复版 4A 正式成绩前，基于连机补采的 R1–R4 旧版短测与 15 分钟压测配对波动，按「同机同档」共同书面锁定：① PSS 与 VmRSS 相对旧版允许浮动范围（及 15m/120m 持续爬坡斜率判据）；② `Q4_K_M` 冷暖首字允许波动范围（同时如实保留 SPEC `≤ 3.5 GB` 与 `< 150 ms` 长期目标列）；③ 首字幕/完整译文等待、人工复核分母、积压消化速度及 G10 通过后的新版 P8 数字质量验收线。
