# DKApp 项目活记忆文档（`PROJECT_MEMORY.md`）

> **强制规则**：根据 [project_rules.md](.agents/rules/project_rules.md) 第 6.3 节，本文档为 DKApp 唯一权威实时项目记忆库。**每完成任意执行步骤**，必须同步更新本文档相关章节并在第 10 节「步进执行与验证流水日志」追加记录，严禁跳过或延后补记。  
> **最后更新时间**：2026-12-06 22:10 (+08:00)

---

## 1. 项目定位与构建/真机环境

- **产品定位**：100% 纯离线端侧多语实时听写、互译与会话复盘 Android 应用（支持 **中文 · 英语 · 丹麦语** 三语互译、丹麦语确定性数字/时钟/周数/汇率规则、声纹聚类、白板拍照提词与会后 7B 上下文精校）。
- **应用标识与 SDK 规格**（[app/build.gradle.kts](app/build.gradle.kts)）：
  - `applicationId`: `com.dkapp`
  - `compileSdk`: `36` | `minSdk`: `29` | `targetSdk`: `36`
  - `versionCode`: `3` | `versionName`: `0.3.0-m3`
  - `abiFilters`: 严格锁定 `"arm64-v8a"`
  - Java/Kotlin 兼容性：`JavaVersion.VERSION_17`
- **本地构建工具链**：
  - `JAVA_HOME`: `D:\Android\Android Studio\jbr`（Gradle 9.3.1 Daemon 运行必备）
  - NDK 工具链：`D:\Android\sdk\ndk\28.2.13676358`（含 `llvm-objdump.exe` / `llvm-nm.exe` 用于 ELF 16KB 对齐与符号隔离检查）
  - HF CLI：`F:\Program Files\Python314\Scripts\hf.exe` (`2.5.0`) + Python `urllib` 断点续传脚本
- **GitHub 远程仓库与子模块**：
  - 远端仓库：`https://github.com/Der134/DKApp`（Private 私有仓库，主分支 `main`）
  - 第三方 C++ 依赖：`third_party/llama.cpp` 通过 [.gitmodules](.gitmodules) 注册为 Git Submodule，源地址 `https://github.com/ggml-org/llama.cpp.git`（当前锁定提交 `7258196bf3df9cd7d78e8a00111f5412cf8c55da`）
- **目标真机档案**：
  - 机型：OPPO Find X9 Ultra（ADB 序列号 `3B1647011PA00000`）
  - 系统：Android 16 / ColorOS，物理内存 ~`15.44 GB`（`MemTotal: 15436704 kB`），分辨率 `1440 × 3168`，**用户开启了较大系统显示字号/缩放**（UI 必须严格使用 `FlowRow` 与 `Modifier.weight(1f)` 防截断）。

---

## 2. 最高强制执行规则总纲（详见 [.agents/rules/project_rules.md](.agents/rules/project_rules.md)）

1. **物理级零联网与纯原生架构**：所有 `AndroidManifest.xml` 严禁包含 `INTERNET` 与 `ACCESS_NETWORK_STATE`（Merged Manifest 通过 `tools:node="remove"` 强制剥离并每步验证）；仅使用 Kotlin + Jetpack Compose + Coroutines/Flow + Room + CMake JNI；OCR 仅允许内置版 `com.google.mlkit:text-recognition:16.0.1`（禁止 GMS 版）；全应用 `.so` 仅保留 `arm64-v8a` 且必须满足 16KB ELF `PT_LOAD` 页面对齐（`2**14`）；Debug APK `< 60 MB`。
2. **模型分层按需加载与互斥红线**：
   - 大型模型权重严禁打包进 APK，仅随包携带内置 `silero_vad.onnx`、ML Kit 拉丁文字库及短测试样本；其余模型统一放在 `/sdcard/Android/data/com.dkapp/files/models/` 或私有 `filesDir/models/`。
   - **三套 ASR 严格互斥**：`pianissimo-da INT8`（丹麦语）vs `X-ASR 480ms INT8`（中英流式）vs `SenseVoice INT8`（中英高精），同一时刻至多加载 1 个 ASR；切换前必须先 `release()` + `mallopt(M_PURGE_ALL, 0)`。
   - **7B 离线精校与实时引擎严格互斥**：加载 `Hy-MT3-7B` 前必须先释放全套实时常驻引擎（ASR / CAM++ / Piper / `1.8B` MT）并清理 Native 内存；`finally`（`NonCancellable`）无条件卸载 7B。
   - Piper 丹麦语 TTS 仅懒加载且支持显式销毁回落校验。
   - 丹麦语数字/`halv` 时钟/`uge` 周/DKK→CNY 换算由纯 Kotlin 确定性引擎处理，不交给端侧小模型自由生成。
3. **多音源 FGS 与悬浮窗防抢焦点红线**：
   - 麦克风 / 免提通话只能使用 `FOREGROUND_SERVICE_TYPE_MICROPHONE`；仅在持有有效 `MediaProjection` 授权 `resultData` 后才可使用 `FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION`。
   - 系统悬浮窗默认强制携带 `FLAG_NOT_FOCUSABLE`；仅点击提词输入条时短暂移除，发送或关闭后立即恢复；外放慢放期间静音 ASR 输入防回声环路。
4. **线程配比、真实内存与三级温控**：
   - JNI 调用隔离在 `limitedParallelism(1)`，禁用 `Runtime.totalMemory()` 充当 C++ 内存指标，必须使用 `Debug.getMemoryInfo()` (`totalPss`) + `/proc/self/status` (`VmRSS`) + `BatteryManager.EXTRA_TEMPERATURE` + `PowerManager.getCurrentThermalStatus()`。
   - 默认线程配比：ASR `4` 核、CAM++ `2` 核、MT `3` 核（息屏态 MT 降级为 `2` 核）；触发 `THERMAL_STATUS_SEVERE` 及以上时停止实时翻译（及 7B 精校）保底 M4A 录音。
5. **M1 先行门禁与中文闭环**：每改必跑 `assembleDebug` + Merged Manifest 检查。
6. **第 6 节新增强制纪律（2026-12-06 起生效）**：
   - **6.1 验证者必截图 + 必读图核验**：所有真机 UI、交互、悬浮窗与跑分验证严禁只看 `uiautomator dump` XML 或 `logcat` 文字，必须真机截屏并调用 `read_file` 从像素图像直接核验后再出结论。
   - **6.2 截图唯一落盘目录与手机零残留**：所有验证截图只能通过 `adb exec-out screencap -p` 二进制流直接写入根目录 [`verification_screenshots/`](verification_screenshots/README.md)（禁用 PowerShell `>` 重定向），严禁存在手机或任何其他目录；任何手机临时文件（如 `/sdcard/window_dump.xml`）用完当步立即 `rm -f` 删除。
   - **6.3 记忆文档每步必更新**：每步完成必须同步更新本文件 `PROJECT_MEMORY.md` 对应章节与第 10 节流水日志。
   - **6.4 每轮对话交付必提交并推送 GitHub**：凡本轮对话产生有效文件交付，在最终回复前必须更新 `PROJECT_MEMORY.md`、检查无敏感信息与超限二进制后提交并推送至 `https://github.com/Der134/DKApp`（`main`），并在回复汇报短哈希。

---

## 3. Gradle 模块架构与全量源码/脚本索引

[settings.gradle.kts](settings.gradle.kts) 共包含 **11 个子工程**（9 个源码模块 + 2 个本地 AAR 封装模块）：

| 模块 | 目录与关键文件 | 核心职责 |
| --- | --- | --- |
| `:app` | [AppContainer.kt](app/src/main/kotlin/com/dkapp/AppContainer.kt), [DkAppApplication.kt](app/src/main/kotlin/com/dkapp/DkAppApplication.kt), [MainActivity.kt](app/src/main/kotlin/com/dkapp/MainActivity.kt), [AndroidManifest.xml](app/src/main/AndroidManifest.xml) | 单例容器装配、冷启动进入日程/首屏、权限管理与路由聚合 |
| `:core-audio` | [MicAudioCapturer.kt](core-audio/src/main/kotlin/com/dkapp/audio/MicAudioCapturer.kt), [HighPassFilter80Hz.kt](core-audio/src/main/kotlin/com/dkapp/audio/HighPassFilter80Hz.kt), [PcmRingBuffer.kt](core-audio/src/main/kotlin/com/dkapp/audio/PcmRingBuffer.kt), [M4aMediaCodecEncoder.kt](core-audio/src/main/kotlin/com/dkapp/audio/M4aMediaCodecEncoder.kt), [AudioRoutePlaybackManager.kt](core-audio/src/main/kotlin/com/dkapp/audio/AudioRoutePlaybackManager.kt), [SessionAudioPlayer.kt](core-audio/src/main/kotlin/com/dkapp/audio/SessionAudioPlayer.kt), [WavAudioLoader.kt](core-audio/src/main/kotlin/com/dkapp/audio/WavAudioLoader.kt) | 16kHz 采集、80Hz 高通滤波、15s 慢放环缓、AAC-LC M4A 硬件编码、听筒/扬声器路由与 WAV 解码（含 4 项单测 [PcmRingBufferTest.kt](core-audio/src/test/kotlin/com/dkapp/audio/PcmRingBufferTest.kt)） |
| `:core-asr` | [SherpaEngines.kt](core-asr/src/main/kotlin/com/dkapp/asr/SherpaEngines.kt), [ZhEnAsrEngines.kt](core-asr/src/main/kotlin/com/dkapp/asr/ZhEnAsrEngines.kt), [SpeakerClusteringEngine.kt](core-asr/src/main/kotlin/com/dkapp/asr/SpeakerClusteringEngine.kt) | `SileroVadEngine`、`PianissimoAsrEngine`（`nemo_transducer`）、`XAsrStreamingEngine`（`OnlineRecognizer` + 稳定/临时切分 + 独立定稿 `decodeUtterance`）、`SenseVoiceAsrEngine`、`CamppSpeakerEngine` 与声纹在线/重聚引擎、`PiperTtsEngine`（含 8 项单测） |
| `:core-mt` | [CMakeLists.txt](core-mt/src/main/cpp/CMakeLists.txt), [llama_jni.cpp](core-mt/src/main/cpp/llama_jni.cpp), [HyMt3Engine.kt](core-mt/src/main/kotlin/com/dkapp/mt/HyMt3Engine.kt), [HyMt3PromptBuilder.kt](core-mt/src/main/kotlin/com/dkapp/mt/HyMt3PromptBuilder.kt), [TrilingualRouter.kt](core-mt/src/main/kotlin/com/dkapp/mt/TrilingualRouter.kt) | `llama.cpp` JNI 桥接（仅编译 `llama_jni.cpp` 为 `libllama_jni.so`）、双优先级互斥门、KV 前缀缓存、原始上下文 Prompt 直推、三语路由 `TrilingualLanguageRouter`（含 4 项单测） |
| `:core-danish-nlp` | [DanishEntityEngine.kt](core-danish-nlp/src/main/kotlin/com/dkapp/nlp/DanishEntityEngine.kt), [DanishNumberParser.kt](core-danish-nlp/src/main/kotlin/com/dkapp/nlp/DanishNumberParser.kt), [GlossaryFuzzyCorrector.kt](core-danish-nlp/src/main/kotlin/com/dkapp/nlp/GlossaryFuzzyCorrector.kt), [KeywordAlertMatcher.kt](core-danish-nlp/src/main/kotlin/com/dkapp/nlp/KeywordAlertMatcher.kt) | 丹麦语二十进制数字、`halv` 时钟、`uge` ISO 周、DKK 汇率折算、术语模糊纠错与双脉冲关键词告警（含 8 项单测） |
| `:core-data` | [ModelRegistry.kt](core-data/src/main/kotlin/com/dkapp/data/model/ModelRegistry.kt), [AppPreferences.kt](core-data/src/main/kotlin/com/dkapp/data/prefs/AppPreferences.kt), [DkAppEntities.kt](core-data/src/main/kotlin/com/dkapp/data/db/DkAppEntities.kt), [DkAppDao.kt](core-data/src/main/kotlin/com/dkapp/data/db/DkAppDao.kt), [DkAppDatabase.kt](core-data/src/main/kotlin/com/dkapp/data/db/DkAppDatabase.kt), [SessionRepository.kt](core-data/src/main/kotlin/com/dkapp/data/repo/SessionRepository.kt), [SessionExporter.kt](core-data/src/main/kotlin/com/dkapp/data/export/SessionExporter.kt), [OfflineGlossaryOcr.kt](core-data/src/main/kotlin/com/dkapp/data/ocr/OfflineGlossaryOcr.kt), [BenchmarkReportModels.kt](core-data/src/main/kotlin/com/dkapp/data/export/BenchmarkReportModels.kt), [BenchmarkReportExporter.kt](core-data/src/main/kotlin/com/dkapp/data/export/BenchmarkReportExporter.kt) | 模型目录发现/SAF 导入/SHA-256 校验、SharedPreferences 偏好、Room v2 数据库与 `MIGRATION_1_2`、会话导出（Markdown/TXT/JSON）、ML Kit 离线 OCR 与压测报告导出（含 4 项单测） |
| `:feature-benchmark` | [SingleModelBenchmarkSuite.kt](feature-benchmark/src/main/kotlin/com/dkapp/benchmark/SingleModelBenchmarkSuite.kt), [BenchmarkLabController.kt](feature-benchmark/src/main/kotlin/com/dkapp/benchmark/BenchmarkLabController.kt), [BenchmarkLabScreen.kt](feature-benchmark/src/main/kotlin/com/dkapp/benchmark/BenchmarkLabScreen.kt), [MeetingStressTestService.kt](feature-benchmark/src/main/kotlin/com/dkapp/benchmark/MeetingStressTestService.kt), [SystemTelemetryCollector.kt](feature-benchmark/src/main/kotlin/com/dkapp/benchmark/SystemTelemetryCollector.kt), [OcrBenchmarkRunner.kt](feature-benchmark/src/main/kotlin/com/dkapp/benchmark/OcrBenchmarkRunner.kt), [AudioPreviewPlayer.kt](feature-benchmark/src/main/kotlin/com/dkapp/benchmark/AudioPreviewPlayer.kt) | 全模型单体体检（VAD/丹麦 ASR/CAM++/1.8B MT/Piper/OCR/X-ASR/SenseVoice/7B 精校）、Q4 vs Q8 对比、X-ASR vs SenseVoice 对比、15 分钟温控并发压测与系统内存/温度遥测 |
| `:feature-session` | [DailySessionCoordinator.kt](feature-session/src/main/kotlin/com/dkapp/session/DailySessionCoordinator.kt), [AudioSessionService.kt](feature-session/src/main/kotlin/com/dkapp/session/AudioSessionService.kt), [DailySessionScreen.kt](feature-session/src/main/kotlin/com/dkapp/session/DailySessionScreen.kt), [PreMeetingScreen.kt](feature-session/src/main/kotlin/com/dkapp/session/PreMeetingScreen.kt), [PromptSpeakSheet.kt](feature-session/src/main/kotlin/com/dkapp/session/PromptSpeakSheet.kt), [GlossaryOcrSheet.kt](feature-session/src/main/kotlin/com/dkapp/session/GlossaryOcrSheet.kt), [SlowReplaySheet.kt](feature-session/src/main/kotlin/com/dkapp/session/SlowReplaySheet.kt), [SettingsAndOnboardingScreens.kt](feature-session/src/main/kotlin/com/dkapp/session/SettingsAndOnboardingScreens.kt), [SessionDependencies.kt](feature-session/src/main/kotlin/com/dkapp/session/SessionDependencies.kt) | 前台服务托管、三语实时路由与流式预览/提交状态机、顶栏语言对胶囊、会前术语备忘、提词双目标弹窗（中→丹/中→英）、8 秒慢放、设置与首屏 |
| `:feature-review` | [SessionRefiner.kt](feature-review/src/main/kotlin/com/dkapp/review/SessionRefiner.kt), [SessionReviewScreen.kt](feature-review/src/main/kotlin/com/dkapp/review/SessionReviewScreen.kt), [SessionHistoryScreen.kt](feature-review/src/main/kotlin/com/dkapp/review/SessionHistoryScreen.kt) | 会话历史管理、`OfflineSessionRefiner`（`Hy-MT3-7B` 上下文滑窗精校、温控/取消保护）、复盘筛选/单句或全量精校/声纹重聚/导出（含 3 项单测 [RefinementContextBuilderTest.kt](feature-review/src/test/kotlin/com/dkapp/review/RefinementContextBuilderTest.kt)） |
| `:sherpa-onnx-aar` / `:piper-phonemize-aar` | [third_party/sherpa-onnx](third_party/sherpa-onnx/), [third_party/piper-phonemize](third_party/piper-phonemize/) | `sherpa-onnx` 与 `piper-phonemize` 原生 AAR 本地包装模块 |

### `scripts/` 辅助工具脚本
- [download_and_push_models.ps1](scripts/download_and_push_models.ps1)：拉取基础模型（CAM++、Hy-MT3-1.8B 等）并推送设备。
- [export_pianissimo_da_sherpa.py](scripts/export_pianissimo_da_sherpa.py) & [push_pianissimo_da_int8.ps1](scripts/push_pianissimo_da_int8.ps1)（含 Colab 导出笔记本）：导出/推送 `pianissimo-da INT8`。
- [download_and_push_zh_en_asr.ps1](scripts/download_and_push_zh_en_asr.ps1)：拉取并推送 `X-ASR 480ms INT8` 与 `SenseVoice INT8`（已设 `chmod -R 777`）。
- [download_and_push_hymt3_7b.ps1](scripts/download_and_push_hymt3_7b.ps1)：从 Hugging Face `tencent/Hy-MT3-7B-GGUF` 拉取 `Q4_K_M`（默认 5.15 GB）/ `IQ2` / `Q8_0`（优先 `hf download`，异常自动回退 Python 断点续传，写入 `manifest.json` SHA-256 并以 `chmod -R 777` 推送至 `mt_hymt3_7b/`）。

---

## 4. 端侧离线模型资产与三语互斥路由矩阵

### 4.1 设备已就绪模型资产（真机 `3B1647011PA00000` `/sdcard/Android/data/com.dkapp/files/models/`）

| 槽位（`ModelSlot`） | 目录 / 位置 | 设备实测体量与内容 | 用途与生命周期 |
| --- | --- | --- | --- |
| Built-in VAD | APK `assets/models/silero_vad.onnx` | ~2 MB（随包内置） | 长驻静音切分（~15 MB 内存） |
| Built-in OCR | ML Kit Text Recognition `16.0.1` | ~4 MB（随包内置） | 离线白板/议程取词 |
| `ASR` | `asr_pianissimo_da_int8/` | 4 个文件 · `618.6 MB` | 丹麦语识别（仅 `source=DA` 加载） |
| `ASR_XASR` | `asr_xasr_zh_en_int8/` | 11 个文件 · `162.4 MB` | 中/英/中英混说默认真流式（160ms/块） |
| `ASR_SENSEVOICE` | `asr_sensevoice_int8/` | 10 个文件 · `229.4 MB` | 中/英/中英高精整段识别（可选切换） |
| `MT` | `mt_hymt3_1.8b/` | 2 个文件 · `3.03 GB`（`Q8_0` 1.91GB + `Q4_K_M` 1.35GB） | 中·英·丹实时互译（默认优先 `Q8_0`） |
| `MT_REFINE_7B` | `mt_hymt3_7b/` | 1 个文件 · `4.79 GB`（`Hy-MT3-7B-Q4_K_M.gguf` = `5,145,531,232` B，SHA-256 `e08a5098918c6615e1a84fbe714637237bfdc832e17761bdde4bb65878eb17c9`） | 会后/日常对话后上下文精校（仅精校期加载，平时释放） |
| `SPEAKER` | `speaker_campp_int8/` | 1 个文件 · `27.9 MB` | CAM++ 说话人声纹聚类（会议模式） |
| `TTS` | `tts_piper_da/` | 359 个文件 · `77.4 MB` | 丹麦语提词朗读（懒加载，可显式销毁） |

### 4.2 三语路由规则（[TrilingualRouter.kt](core-mt/src/main/kotlin/com/dkapp/mt/TrilingualRouter.kt)）
- **语种定义**：`SpokenLanguage`：`DA`（丹麦语 `da`）、`ZH`（中文 `zh`）、`EN`（英语 `en`）、`ZH_EN_AUTO`（中英混说 `zh-en`；不可作目标语）。
- **ASR 引擎映射（`engineLifecycleMutex` 保证三套严格互斥懒加载）**：
  - `source = DA` → `ActiveAsrKind.PIANISSIMO_DA`
  - `source ∈ {ZH, EN, ZH_EN_AUTO}` → 按 `AppPreferences.preferredZhEnAsr` 路由至 `ActiveAsrKind.XASR_ZH_EN`（默认）或 `SENSEVOICE_ZH_EN`；切换到新引擎前释放其余两套并清理 Native 堆。
- **翻译决策**：若检测语种与目标语种一致（如 `ZH -> 中文`、`中英混说` 句子经 `detectDominantLanguage` 判为中文且目标为中文）→ `shouldTranslate = false`，标为 `TranslationStates.SAME_LANG`，直接透传原文不占用 `Hy-MT3`。
- **丹麦语 NLP 条件触发**：仅当 `sourceLang == DA` 时执行 `DanishEntityEngine` 与丹麦语术语模糊纠错；非丹麦语直接跳过，避免误改中/英文词。

---

## 5. C++ 原生推理底座与聊天模板契约

- **共享单库构建**（[CMakeLists.txt](core-mt/src/main/cpp/CMakeLists.txt)）：编译 `llama_jni.cpp` 并链接 `third_party/llama.cpp`，产物 `libllama_jni.so` 仅导出 **6 个 JNI 符号**（`nativeInit`, `nativeRelease`, `nativeSetThreads`, `nativeTranslate`, `nativeTrimMemory`, `nativeWarmupPrefix`），0 个 `llama_*`/`ggml_*` 符号泄漏。
- **物理内存治理**（[llama_jni.cpp](core-mt/src/main/cpp/llama_jni.cpp)）：
  - 模型加载设置 `mparams.load_mode = LLAMA_LOAD_MODE_NONE`（关闭 mmap 防止与 CPU repack 产生双份物理页常驻）。
  - `nativeRelease()` 销毁 `batch`/`ctx`/`model` 后调用 `mallopt(M_PURGE_ALL, 0)`（回退 `M_PURGE`）立即向内核归还物理页。
- **多代混元翻译 GGUF 聊天模板自适应（关键）**：
  - `Hy-MT3-1.8B-GGUF`（`tmpl_kind = 1` / `HUNYUAN_USER_ASSISTANT`）：模版为 `<｜hy_User｜>{prompt}<｜hy_Assistant｜>`（`add_special = true`，EOS=`<｜hy_place▁holder▁no▁2｜>`），支持 KV 前缀缓存（`nativeWarmupPrefix` + `llama_memory_seq_rm`）。
  - `Hy-MT3-7B-GGUF`（`tmpl_kind = 2` / `HUNYUAN_EXTRA0`）：同样为 `hunyuan-dense` 架构，但官方 GGUF `chat_template` 为 `<|startoftext|>{prompt}<|extra_0|>`（BOS=`<|startoftext|>`，EOS=`<|eos|>`）；C++ 在 `add_special = false, parse_special = true` 下显式注入 `<|startoftext|>` 与 `<|extra_0|>`，杜绝与 1.8B 混用标签。
  - [HyMt3Engine.kt](core-mt/src/main/kotlin/com/dkapp/mt/HyMt3Engine.kt) `cleanOutput` 同时清理 `<｜hy_place▁holder▁no▁2｜>`、`<｜hy_Assistant｜>`、`<|eos|>`、`<|extra_0|>`、`<|startoftext|>`；`translateWithRawPrompt` 通过 `usePrefixCache = false` 执行 `【背景信息】` + `【待翻译文本】` + 可选术语表的 7B 上下文精校（窗口为前 2 句 + 后 1 句，[SessionRefiner.kt](feature-review/src/main/kotlin/com/dkapp/review/SessionRefiner.kt) 控制在 450 字符内）。

---

## 6. Room 数据库 Schema（`version = 2`）与导出逻辑

- **实体表**（[DkAppEntities.kt](core-data/src/main/kotlin/com/dkapp/data/db/DkAppEntities.kt)、[DkAppDatabase.kt](core-data/src/main/kotlin/com/dkapp/data/db/DkAppDatabase.kt)）：
  - `sessions`：含 `id`, `mode` (`DAILY`/`MEETING`/`IMPORTED`), `audioSource`, `title`, `createdAt`, `endedAt`, `durationMs`, `audioPath`, `isStarred`, `isRecovered`, `glossarySnapshotJson`, `pendingCatchUpCount`, v2 新增 `sourceLang` (`"da"`), `targetLang` (`"zh"`), `isRefinedBy7b` (`0`)。
  - `utterances`：外键级联 `sessions.id`，含 `danishRaw`（复用存放原语种初识转写）, `danishCorrected`（复用存放纠错定稿全文）, `chineseTranslation`（复用存放实时 1.8B 目标译文）, `translationState` (`DRAFT`/`PENDING`/`DONE`/`SAME_LANG`/`FAILED`), `embeddingBlob`, v2 新增 `refinedTranslation` (`""`)。
  - `speakers`、`pinned_entities`、`glossary_terms`、`quick_phrases`。
- **无损迁移**：`MIGRATION_1_2` 通过 `ALTER TABLE` 补充以上 4 列并已真机保留历史记录验证通过。
- **导出逻辑**（[SessionExporter.kt](core-data/src/main/kotlin/com/dkapp/data/export/SessionExporter.kt)）：Markdown/TXT/JSON 均优先输出 `refinedTranslation.ifBlank { chineseTranslation }`，若已精校则在文本中同时附带 `[1.8B 初译]` 对照，标注动态源/目标语种徽标及 `Hy-MT3-7B 已精校` 状态。

---

## 7. 已验证构建门禁与真机实测基线数据

### 7.1 构建与原生门禁（2026-12-06 最新代码）
- **全量单元测试**：`.\gradlew.bat test assembleDebug --console=plain` 通过（`0` 退出码）；9 个测试套件共 **31 项单测全部 PASS**（0 failures, 0 errors, 0 skipped）：
  - `:core-asr`: `SpeakerClusteringEngineTest` (4), `ZhEnAsrEnginesTest` (4)
  - `:core-audio`: `PcmRingBufferTest` (4)
  - `:core-danish-nlp`: `DanishEntityEngineTest` (8)
  - `:core-data`: `CoreDataModelsTest` (1), `BenchmarkReportExporterTest` (1), `SessionExporterTest` (2)
  - `:core-mt`: `HyMt3PromptBuilderTest` (4)
  - `:feature-review`: `RefinementContextBuilderTest` (3)
- **Debug APK**：`59.43 MB`（`62,321,623` 字节，严格 `< 60 MB`），仅含 `arm64-v8a` ABI。
- **16KB ELF 对齐**：全部 9 个 `.so`（`libandroidx.graphics.path.so`, `libc++_shared.so`, `libllama_jni.so`, `libmlkit_google_ocr_pipeline.so`, `libonnxruntime.so`, `libpiper-phonemize-jni.so`, `libsherpa-onnx-c-api.so`, `libsherpa-onnx-cxx-api.so`, `libsherpa-onnx-jni.so`）的 `LOAD` 段均为 `2**14`。
- **Merged Manifest**：`android.permission.INTERNET = False`，`android.permission.ACCESS_NETWORK_STATE = False`。
- **PS1 脚本语法**：[download_and_push_hymt3_7b.ps1](scripts/download_and_push_hymt3_7b.ps1) 解析 `0` 错误。

### 7.2 OPPO Find X9 Ultra (`3B1647011PA00000`) 真机实测记录

| 模型 / 场景 | 加载耗时 | 推理 / 速度指标 | 物理内存峰值 & 卸载回落 | 输出与温控实测 |
| --- | --- | --- | --- | --- |
| **X-ASR 480ms INT8** (160ms/块, 4核) | `4219 ms` | 对比跑分 **RTF `0.0688`**（单次 `0.0580`），分块 P50/P95 `0.3 / 32.5 ms` | `VmRSS +269.3 MB` · 卸载回落 `268.1 MB` | 转写 `"之前有顾客自己带酒水， 也没加收钱或者不让喝"`；`36.5°C NONE` |
| **SenseVoice INT8** (`auto`, 4核) | `1298 ms` | **RTF `0.0289`**，总推理 `196.4 ms` | `VmRSS +602.3 MB` · 卸载回落 `601.0 MB` | 转写 `"之前有顾客自己带酒水，也没加收钱或者不让喝。"`；`36.5°C NONE` |
| **中/英→中 日常实时听译** (`X-ASR + Hy-MT3-1.8B-Q8_0`) | — | 顶栏胶囊无缝切换 `丹→中` ↔ `中/英→中` | `PSS 2392 MB · VmRSS 2545 MB` | 温度 `35.4°C NONE`，`logcat` 0 崩溃 |
| **Hy-MT3-7B-Q4_K_M** (3核, `tmpl_kind=2`, 上下文精校) | `7005.0 ms` | 推理 `8024.6 ms` · TTFT `4896 ms` · **`6.7 tok/s`** | `VmRSS +5179.6 MB` · 峰值 `5510 MB` · 卸载回落 **`5214.4 MB`** | 回归至 **`PSS 170 MB · VmRSS 296 MB · 31.4°C NONE`**；译文 `"我们将厄勒海峡大桥处的交付时间推迟到第43周，这样预算就能得到控制。"` |
| **Hy-MT3-1.8B Q4/Q8 回归** (`tmpl_kind=1`) | — | Q4 vs Q8 对比完成，KV 复用正常 | — | `logcat` `DKAppLlamaJNI` 正常加载释放，0 崩溃/ANR |

---

## 8. 关键架构演进与踩坑避坑清单

1. **弃用 2B `Confucius4-R2T2` ASR，全面切换 `sherpa-onnx` 轻量双中英引擎**：真机实测 R2T2 在 Find X9 Ultra 上 RTF 高达 `2.5–4.3`、CPU 4/5 飙至 `99.7°C`、电池 `40.3°C`；切换为 `X-ASR 480ms INT8`（RTF `~0.06`）+ `SenseVoice INT8`（RTF `~0.03`）后实现超实时识别且温度稳在 `31–36.5°C`；所有 R2T2 C++/Kotlin 代码已彻底清理。
2. **UTF-8 / 中文字符边界回滚 Bug**（[ZhEnAsrEngines.kt](core-asr/src/main/kotlin/com/dkapp/asr/ZhEnAsrEngines.kt)）：Kotlin `Char.isLetter()` 对中文汉字也返回 `true`，导致回退到索引 `0`；词边界回滚必须严格限定拉丁字母（`'a'..'z'`, `'A'..'Z'`, `'\u00C0'..'\u024F'`）。
3. **OPPO Find X9 Ultra 大字号布局防裁切**：严禁在横排多按钮/Chip 处使用不换行 `Row` 或 `Row(horizontalScroll)`；一律改用 `FlowRow` 并在左列文字上加 `Modifier.weight(1f)`。
4. **禁止在 Benchmark 主线程或块级回调采样系统内存**：`SystemTelemetryCollector.sampleMemory()` 单次约 `65ms`，放在 `X-ASR` 44 次 `onStep` 中曾制造虚假 `RTF 0.4294`；套件方法必须包在 `withContext(Dispatchers.Default)` 内且仅在加载前/推理后采样内存。
5. **Android JVM 单测不可调用 `org.json`**：`org.json.JSONArray` 在 JVM `testDebugUnitTest` 下抛出 stub 异常，单元测试覆盖的 JSON 解析（如 `RefinementContextBuilder.parseGlossarySnapshot`）必须保持纯 Kotlin 实现。
6. **Android 16 FUSE `adb shell mkdir` 目录权限陷阱**：`adb shell mkdir -p` 创建的目录默认为 `0770 (shell:shell)`，仅 `chmod 666` 内部文件会被应用 `Permission denied`；所有 push 脚本必须执行 `chmod -R 777 <dir>`。
7. **`Hy-MT3-7B-GGUF` 与 `Hy-MT3-1.8B-GGUF` 聊天模板不通用**：两者虽同属 `hunyuan-dense`，但 7B 使用 `<|startoftext|>...<|extra_0|>` 且 BOS 已含在特殊 Token 中（分词必须传 `add_special=false`），不可回退到 1.8B 的 `<｜hy_User｜>` 模板。
8. **PowerShell 截屏禁止 `>` 重定向**：Windows PowerShell `adb exec-out screencap -p > out.png` 会把二进制流经文本编码管线破坏 PNG 魔数；必须使用 Python `subprocess.check_output(...).write_bytes(...)` 并直接落盘 [`verification_screenshots/`](verification_screenshots/README.md)。

---

## 9. 分阶段路线图与 P3 待办规划

- **M1（已完成）**：工程多模块骨架、`llama.cpp` + `sherpa-onnx` 双 JNI、确定性丹麦语引擎、Room v1、Benchmark Lab 6 模块体检 + 15 分钟压测。
- **P1（已完成并真机标定）**：`X-ASR 480ms INT8` + `SenseVoice INT8` 中英 ASR 引入、严格互斥卸载回落验证与真机跑分对比。
- **P2（已完成并真机验证）**：中·英·丹三语实时听译路由（顶栏语种切换胶囊、同语种跳过、`PromptSpeak` 中→英/中→丹）、Room v1→v2 无损迁移、`Hy-MT3-7B` 会后上下文滑窗离线精校、一键拉取脚本与真机 `Hy-MT3-7B-Q4_K_M.gguf`（`5.15 GB`）端到端实测通过。
- **P3（待用户确认启动）**：1:1 复刻截图同款后台双态半透明悬浮字幕框（`:feature-overlay`，纯原生 `View` + 纯 Alpha 深色圆角渲染，严禁 `RenderEffect` 模糊）：
  1. **展开控制卡片态**：左上收起钮 / `TT` 内联面板 / 拖拽横条 / 右上语言对胶囊；中部稳定白字 + 流式灰字渐显；底部复制、重点星标、动态移除 `FLAG_NOT_FOCUSABLE` 的轻量提词输入框、纯白圆形停止主钮；点击外部自动收起。
  2. **4 行极简条带穿透态**：隐藏外框与按钮，2 行源语言 + 2 行译文独立圆角行带 + `FLAG_NOT_TOUCHABLE` 100% 物理穿透；双通道唤醒（屏幕侧边细条把手 + 通知栏/快捷磁贴）。
  3. **多音源扩展与后台省内存**：补齐 `MediaProjection` 系统内录（获有效 `resultData` 后再动态切 FGS `MEDIA_PROJECTION`）与免提通话音源；切至后台悬浮窗时销毁 `MainActivity` 释放 Compose/HWUI 图形内存，回前台无缝接管当前 `sessionId`。

---

## 10. 步进执行与验证流水日志（每步必追加）

| 时间 | 阶段 / 步骤 | 执行摘要与改动文件 | 验证结果与关联截图 |
| --- | --- | --- | --- |
| 2026-12-06 上午 | **M1** | 搭建 DKApp 多模块基础架构、丹麦语确定性 NLP、`Hy-MT3-1.8B` JNI、Room v1 与 Benchmark Lab | 通过 `assembleDebug`、零联网检查及 OPPO Find X9 Ultra 实机基线跑分（历史规则制定前） |
| 2026-12-06 14:35–19:04 | **P1** | 移除过热的 `Confucius4-R2T2`；在 `ZhEnAsrEngines.kt` 落地 `X-ASR 480ms INT8` + `SenseVoice INT8`；修复词边界与 Benchmark 采样 | 3B1647011PA00000 实测 `X-ASR` RTF `0.0688` / `SenseVoice` RTF `0.0289`、`36.5°C NONE`（历史规则制定前） |
| 2026-12-06 19:45 | **P2** | 落地三语路由 `TrilingualRouter.kt`、Room v1→v2 (`MIGRATION_1_2`)、`SessionRefiner.kt` (`Hy-MT3-7B` 上下文精校)、`download_and_push_hymt3_7b.ps1` 及全套 UI | 全量 31 项单测通过，真机迁移与 `中/英→中` 流式跑通，0 崩溃（历史规则制定前） |
| 2026-12-06 20:07 | **P2 7B 实测与模板/权限修复** | 修复 `llama_jni.cpp` 区分 `1.8B` (`tmpl_kind=1`) 与 `7B` (`tmpl_kind=2`)、更新 `HyMt3Engine.kt` `cleanOutput`、`BenchmarkLabController/Screen` 独立 `isRefine7bRunning`；优化脚本并实际拉取推送 `Hy-MT3-7B-Q4_K_M.gguf`（`chmod -R 777` 解决 FUSE `Permission denied`） | 31/31 单测通过、APK `59.43 MB`、9 `.so` 16KB 对齐、`libllama_jni.so` 仅导出 6 符号、零联网权限；真机 7B 单测 `PASSED`（`7005ms` 加载 / `6.7 tok/s` / 回落 `5214.4 MB` 至 `PSS 170MB`）+ `1.8B Q4/Q8` 回归通过（历史规则制定前） |
| 2026-12-06 20:15 | **规则升级 & 记忆建档** | 1. 在 [.agents/rules/project_rules.md](.agents/rules/project_rules.md) 新增第 6 节（验证者必截屏并调用 `read_file` 读图核验、截图直落 [`verification_screenshots/`](verification_screenshots/README.md) 严禁手机留存、每步必同步更新 `PROJECT_MEMORY.md`）；<br>2. 新建 [`verification_screenshots/README.md`](verification_screenshots/README.md)；<br>3. 编写全量 [`PROJECT_MEMORY.md`](PROJECT_MEMORY.md)。 | **已核验**：规则、目录说明与记忆文档均落盘生效；**待补闭环**：执行清理手机旧 `/sdcard/window_dump.xml` 与截取当前真机屏图时检测 `adb devices -l` 为空（真机 `3B1647011PA00000` 当前未连接），已记录待重连后第一时间清理残留并开启严格截图+读图核验。 |
| 2026-12-06 22:10 | **Git 初始化 & 推送 GitHub** | 1. 在 [.agents/rules/project_rules.md](.agents/rules/project_rules.md) 追加 6.4 节「每轮对话交付必提交并推送 GitHub 铁律」；<br>2. 完善 [.gitignore](.gitignore) 屏蔽 `.kotlin/`、`models_staging/`、`*.zip`、`*.tar.bz2`、`*.part`、`*.log`、`*.hprof`、`__pycache__/`、`*.pyc`；<br>3. `git init -b main` 并创建 [.gitmodules](.gitmodules) 将 `third_party/llama.cpp` 锁定为 submodule（`7258196`）；<br>4. 创建私有仓库 `Der134/DKApp` 并完成首次提交与清理推送。 | **已核验**：首次提交 `2c52f7a` 已推送至 `https://github.com/Der134/DKApp`（`isPrivate: true`，`main`）；后续清理 `scripts/__pycache__` 并更新本流水日志推送至 `origin/main`。 |
