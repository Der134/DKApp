# DKApp 项目活记忆文档（`PROJECT_MEMORY.md`）

> **强制规则**：根据 [project_rules.md](.agents/rules/project_rules.md) 第 6.3 节，本文档为 DKApp 唯一权威实时项目记忆库。**每完成任意执行步骤**，必须同步更新本文档相关章节并在第 10 节「步进执行与验证流水日志」追加记录，严禁跳过或延后补记。  
> **最后更新时间**：2026-12-08 04:06 (+08:00)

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
   - **6.5 UI 重构方案唯一落盘目录 `ui_redesign/`**：所有 P3 UI 改版方案相关文件（交互样机 HTML、视觉规范、设计令牌、对比文档与重构计划）**只能统一存放在根目录 [`ui_redesign/`](ui_redesign/README.md)**，严禁散落到其他路径。

---

## 3. Gradle 模块架构与全量源码/脚本索引

[settings.gradle.kts](settings.gradle.kts) 共包含 **12 个子工程**（10 个源码模块 + 2 个本地 AAR 封装模块）：

| 模块 | 目录与关键文件 | 核心职责 |
| --- | --- | --- |
| `:app` | [AppContainer.kt](app/src/main/kotlin/com/dkapp/AppContainer.kt), [AppIconManager.kt](app/src/main/kotlin/com/dkapp/AppIconManager.kt), [DkAppApplication.kt](app/src/main/kotlin/com/dkapp/DkAppApplication.kt), [MainActivity.kt](app/src/main/kotlin/com/dkapp/MainActivity.kt), [AndroidManifest.xml](app/src/main/AndroidManifest.xml), [proguard-rules.pro](app/proguard-rules.pro) | 单例容器、7 款丹麦风 `activity-alias` 无空窗动态图标切换（附 [AppIconCatalogTest.kt](app/src/test/kotlin/com/dkapp/AppIconCatalogTest.kt)）、Release R8 + V3 签名配置与三语 `CompositionLocal` 宿主 |
| `:core-ui` | [DkTheme.kt](core-ui/src/main/kotlin/com/dkapp/ui/DkTheme.kt), [DkStrings.kt](core-ui/src/main/kotlin/com/dkapp/ui/DkStrings.kt), [AppIconPreview.kt](core-ui/src/main/kotlin/com/dkapp/ui/AppIconPreview.kt), [SilkOrb.kt](core-ui/src/main/kotlin/com/dkapp/ui/SilkOrb.kt), [DkComponents.kt](core-ui/src/main/kotlin/com/dkapp/ui/DkComponents.kt) | P4/P5 零位图设计系统与零重启 CN/EN 双语 `@Immutable interface DkStrings` 单例词典（附 [DkStringsTest.kt](core-ui/src/test/kotlin/com/dkapp/ui/DkStringsTest.kt)）、零分配 Shader 矩阵滑移流光与羽化声压线 |
| `:core-audio` | [AudioCaptureSource.kt](core-audio/src/main/kotlin/com/dkapp/audio/AudioCaptureSource.kt), [MicAudioCapturer.kt](core-audio/src/main/kotlin/com/dkapp/audio/MicAudioCapturer.kt), [PlaybackAudioCapturer.kt](core-audio/src/main/kotlin/com/dkapp/audio/PlaybackAudioCapturer.kt), [HighPassFilter80Hz.kt](core-audio/src/main/kotlin/com/dkapp/audio/HighPassFilter80Hz.kt), [PcmRingBuffer.kt](core-audio/src/main/kotlin/com/dkapp/audio/PcmRingBuffer.kt), [M4aMediaCodecEncoder.kt](core-audio/src/main/kotlin/com/dkapp/audio/M4aMediaCodecEncoder.kt), [AudioRoutePlaybackManager.kt](core-audio/src/main/kotlin/com/dkapp/audio/AudioRoutePlaybackManager.kt), [SessionAudioPlayer.kt](core-audio/src/main/kotlin/com/dkapp/audio/SessionAudioPlayer.kt), [WavAudioLoader.kt](core-audio/src/main/kotlin/com/dkapp/audio/WavAudioLoader.kt) | 16kHz 统一三路音源采集（MIC / CALL_SPEAKER 免提 / PLAYBACK MediaProjection 内录）、80Hz 高通滤波、15s 慢放环缓、AAC-LC M4A 硬件编码与 WAV 解码（含 4 项单测 [PcmRingBufferTest.kt](core-audio/src/test/kotlin/com/dkapp/audio/PcmRingBufferTest.kt)） |
| `:core-asr` | [SherpaEngines.kt](core-asr/src/main/kotlin/com/dkapp/asr/SherpaEngines.kt), [ZhEnAsrEngines.kt](core-asr/src/main/kotlin/com/dkapp/asr/ZhEnAsrEngines.kt), [SpeakerClusteringEngine.kt](core-asr/src/main/kotlin/com/dkapp/asr/SpeakerClusteringEngine.kt) | `SileroVadEngine`、`PianissimoAsrEngine`（`nemo_transducer`）、`XAsrStreamingEngine`（`OnlineRecognizer` + 稳定/临时切分 + 独立定稿 `decodeUtterance`）、`SenseVoiceAsrEngine`、`CamppSpeakerEngine` 与声纹在线/重聚引擎、`PiperTtsEngine`（含 8 项单测） |
| `:core-mt` | [CMakeLists.txt](core-mt/src/main/cpp/CMakeLists.txt), [llama_jni.cpp](core-mt/src/main/cpp/llama_jni.cpp), [HyMt3Engine.kt](core-mt/src/main/kotlin/com/dkapp/mt/HyMt3Engine.kt), [HyMt3PromptBuilder.kt](core-mt/src/main/kotlin/com/dkapp/mt/HyMt3PromptBuilder.kt), [TrilingualRouter.kt](core-mt/src/main/kotlin/com/dkapp/mt/TrilingualRouter.kt) | `llama.cpp` JNI 桥接（仅编译 `llama_jni.cpp` 为 `libllama_jni.so`）、双优先级互斥门、KV 前缀缓存、原始上下文 Prompt 直推、三语路由 `TrilingualLanguageRouter`（含 4 项单测） |
| `:core-danish-nlp` | [DanishEntityEngine.kt](core-danish-nlp/src/main/kotlin/com/dkapp/nlp/DanishEntityEngine.kt), [DanishNumberParser.kt](core-danish-nlp/src/main/kotlin/com/dkapp/nlp/DanishNumberParser.kt), [GlossaryFuzzyCorrector.kt](core-danish-nlp/src/main/kotlin/com/dkapp/nlp/GlossaryFuzzyCorrector.kt), [KeywordAlertMatcher.kt](core-danish-nlp/src/main/kotlin/com/dkapp/nlp/KeywordAlertMatcher.kt) | 丹麦语二十进制数字、`halv` 时钟、`uge` ISO 周、DKK 汇率折算、术语模糊纠错与双脉冲关键词告警（含 8 项单测） |
| `:core-data` | [ModelRegistry.kt](core-data/src/main/kotlin/com/dkapp/data/model/ModelRegistry.kt), [AppPreferences.kt](core-data/src/main/kotlin/com/dkapp/data/prefs/AppPreferences.kt), [DkAppEntities.kt](core-data/src/main/kotlin/com/dkapp/data/db/DkAppEntities.kt), [DkAppDao.kt](core-data/src/main/kotlin/com/dkapp/data/db/DkAppDao.kt), [DkAppDatabase.kt](core-data/src/main/kotlin/com/dkapp/data/db/DkAppDatabase.kt), [SessionRepository.kt](core-data/src/main/kotlin/com/dkapp/data/repo/SessionRepository.kt), [SessionExporter.kt](core-data/src/main/kotlin/com/dkapp/data/export/SessionExporter.kt), [OfflineGlossaryOcr.kt](core-data/src/main/kotlin/com/dkapp/data/ocr/OfflineGlossaryOcr.kt), [BenchmarkReportModels.kt](core-data/src/main/kotlin/com/dkapp/data/export/BenchmarkReportModels.kt), [BenchmarkReportExporter.kt](core-data/src/main/kotlin/com/dkapp/data/export/BenchmarkReportExporter.kt) | 模型目录发现/SAF 导入/SHA-256 校验、SharedPreferences 偏好、Room v2 数据库与 `MIGRATION_1_2`、会话导出（Markdown/TXT/JSON）、ML Kit 离线 OCR 与压测报告导出（含 4 项单测） |
| `:feature-benchmark` | [SingleModelBenchmarkSuite.kt](feature-benchmark/src/main/kotlin/com/dkapp/benchmark/SingleModelBenchmarkSuite.kt), [BenchmarkLabController.kt](feature-benchmark/src/main/kotlin/com/dkapp/benchmark/BenchmarkLabController.kt), [BenchmarkLabScreen.kt](feature-benchmark/src/main/kotlin/com/dkapp/benchmark/BenchmarkLabScreen.kt), [MeetingStressTestService.kt](feature-benchmark/src/main/kotlin/com/dkapp/benchmark/MeetingStressTestService.kt), [SystemTelemetryCollector.kt](feature-benchmark/src/main/kotlin/com/dkapp/benchmark/SystemTelemetryCollector.kt), [OcrBenchmarkRunner.kt](feature-benchmark/src/main/kotlin/com/dkapp/benchmark/OcrBenchmarkRunner.kt), [AudioPreviewPlayer.kt](feature-benchmark/src/main/kotlin/com/dkapp/benchmark/AudioPreviewPlayer.kt) | 全模型单体体检（VAD/丹麦 ASR/CAM++/1.8B MT/Piper/OCR/X-ASR/SenseVoice/7B 精校）、Q4 vs Q8 对比、X-ASR vs SenseVoice 对比、15 分钟温控并发压测与系统内存/温度遥测 |
| `:feature-session` | [DailySessionCoordinator.kt](feature-session/src/main/kotlin/com/dkapp/session/DailySessionCoordinator.kt), [AudioSessionService.kt](feature-session/src/main/kotlin/com/dkapp/session/AudioSessionService.kt), [DailySessionScreen.kt](feature-session/src/main/kotlin/com/dkapp/session/DailySessionScreen.kt), [PreMeetingScreen.kt](feature-session/src/main/kotlin/com/dkapp/session/PreMeetingScreen.kt), [PromptSpeakSheet.kt](feature-session/src/main/kotlin/com/dkapp/session/PromptSpeakSheet.kt), [GlossaryOcrSheet.kt](feature-session/src/main/kotlin/com/dkapp/session/GlossaryOcrSheet.kt), [SlowReplaySheet.kt](feature-session/src/main/kotlin/com/dkapp/session/SlowReplaySheet.kt), [SettingsAndOnboardingScreens.kt](feature-session/src/main/kotlin/com/dkapp/session/SettingsAndOnboardingScreens.kt), [SessionDependencies.kt](feature-session/src/main/kotlin/com/dkapp/session/SessionDependencies.kt) | 前台服务托管、三语实时路由与流式状态机、P4 零高频重组主界面（Flow 切片、`SilkOrb` 底栏、`⋯` 三路音源抽屉、单行 4 元顶栏、编辑式字幕流）、设置三主题/声纹环（含 6 项单测 [SessionPowerThermalPolicyTest.kt](feature-session/src/test/kotlin/com/dkapp/session/SessionPowerThermalPolicyTest.kt)、[PromptDockRoutingTest.kt](feature-session/src/test/kotlin/com/dkapp/session/PromptDockRoutingTest.kt)） |
| `:feature-review` | [SessionRefiner.kt](feature-review/src/main/kotlin/com/dkapp/review/SessionRefiner.kt), [SessionReviewScreen.kt](feature-review/src/main/kotlin/com/dkapp/review/SessionReviewScreen.kt), [SessionHistoryScreen.kt](feature-review/src/main/kotlin/com/dkapp/review/SessionHistoryScreen.kt) | 会话历史管理、`OfflineSessionRefiner`（`Hy-MT3-7B` 上下文滑窗精校、温控/取消保护）、P4 编辑式 `7B/1.8B` 双层对照与白板胶片条灯箱、流光精校进度、声纹重聚与导出（含 4 项单测 [RefinementContextBuilderTest.kt](feature-review/src/test/kotlin/com/dkapp/review/RefinementContextBuilderTest.kt)） |
| `:feature-overlay` | [OverlaySubtitleService.kt](feature-overlay/src/main/kotlin/com/dkapp/overlay/OverlaySubtitleService.kt), [OverlayStreamFormatter.kt](feature-overlay/src/main/kotlin/com/dkapp/overlay/OverlayStreamFormatter.kt), [RowPillTextView.kt](feature-overlay/src/main/kotlin/com/dkapp/overlay/RowPillTextView.kt), [DkOverlayTileService.kt](feature-overlay/src/main/kotlin/com/dkapp/overlay/DkOverlayTileService.kt) | P3/P4 纯原生双态半透明悬浮字幕窗（无 Compose / 无 RenderEffect 模糊）：暗色 Token 展开操控卡 + TT 内联面板 + 自定义细滑块 + 同语单行去重 + `RowPillTextView` 水平居中 4 行穿透条（继承 `expandedLp.y`）+ `QuickSettingsTileService`（`PendingIntent` + FGS 异常保护），含 4 项单测 [OverlayStreamFormatterTest.kt](feature-overlay/src/test/kotlin/com/dkapp/overlay/OverlayStreamFormatterTest.kt) |
| `:sherpa-onnx-aar` / `:piper-phonemize-aar` | [third_party/sherpa-onnx](third_party/sherpa-onnx/), [third_party/piper-phonemize](third_party/piper-phonemize/) | `sherpa-onnx` 与 `piper-phonemize` 原生 AAR 本地包装模块 |

### `scripts/` 辅助工具脚本
- [download_and_push_models.ps1](scripts/download_and_push_models.ps1)：拉取基础模型（CAM++、Hy-MT3-1.8B 等）并推送设备。
- [export_pianissimo_da_sherpa.py](scripts/export_pianissimo_da_sherpa.py) & [push_pianissimo_da_int8.ps1](scripts/push_pianissimo_da_int8.ps1)（含 Colab 导出笔记本）：导出/推送 `pianissimo-da INT8`。
- [download_and_push_zh_en_asr.ps1](scripts/download_and_push_zh_en_asr.ps1)：拉取并推送 `X-ASR 480ms INT8` 与 `SenseVoice INT8`（已设 `chmod -R 777`）。
- [download_and_push_hymt3_7b.ps1](scripts/download_and_push_hymt3_7b.ps1)：从 Hugging Face `tencent/Hy-MT3-7B-GGUF` 拉取 `Q4_K_M`（默认 5.15 GB）/ `IQ2` / `Q8_0`（优先 `hf download`，异常自动回退 Python 断点续传，写入 `manifest.json` SHA-256 并以 `chmod -R 777` 推送至 `mt_hymt3_7b/`）。

### 根目录方案资产目录
- [`ui_redesign/`](ui_redesign/README.md)：高端典雅科技感 UI 重构方案**唯一归档目录**，包含 P6 离线词典/闪卡/OCR 交互样机 [dkapp_p6_dict_neon_prototype.html](ui_redesign/dkapp_p6_dict_neon_prototype.html)、全场景高保真交互样机 [dkapp_p3_full_prototype.html](ui_redesign/dkapp_p3_full_prototype.html)、初版对比预览台 [dkapp_ui_preview.html](ui_redesign/dkapp_ui_preview.html)、P4 声学仪器级焕新方案 [dkapp_p4_ui_refresh.html](ui_redesign/dkapp_p4_ui_refresh.html)、P4 概念稿 [concept_v1_silk_orb_themes.html](ui_redesign/concept_v1_silk_orb_themes.html) 与方案总纲 [README.md](ui_redesign/README.md)。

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

### 7.1 构建与原生门禁（2026-12-07 P5 最新 Release & Debug）
- **全量单元测试**：`.\gradlew.bat test assembleDebug assembleRelease --console=plain` 通过（`0` 退出码）；**14 个测试套件共 50 项单测全部 PASS**（0 failures, 0 errors, 0 skipped）：
  - `:app`: `AppIconCatalogTest` (3)
  - `:core-asr`: `SpeakerClusteringEngineTest` (4), `ZhEnAsrEnginesTest` (4)
  - `:core-audio`: `PcmRingBufferTest` (4)
  - `:core-danish-nlp`: `DanishEntityEngineTest` (8)
  - `:core-data`: `CoreDataModelsTest` (1), `BenchmarkReportExporterTest` (1), `SessionExporterTest` (3)
  - `:core-mt`: `HyMt3PromptBuilderTest` (4)
  - `:core-ui`: `DkStringsTest` (3)
  - `:feature-overlay`: `OverlayStreamFormatterTest` (5)
  - `:feature-review`: `RefinementContextBuilderTest` (4)
  - `:feature-session`: `SessionPowerThermalPolicyTest` (4), `PromptDockRoutingTest` (2)
- **APK 体积对比（`arm64-v8a` · `useLegacyPackaging=true`）**：
  - `app-debug.apk`：`60,748,354` 字节（**`57.93 MB`**）
  - 已签名 `app-release.apk`（R8 + ShrinkResources + `localeFilters=[zh,en,da]`）：`26,075,076` 字节（**`24.87 MB`**，较 Debug 缩减 **`33.07 MB` / `57.1%`**）
- **签名与原生门禁**：`apksigner verify` V3 签名通过（CN=DKApp, 2048-bit RSA）；Release 包全部 9 个 `.so` `LOAD` 段均为 `2**14` (`16KB`) 对齐；`libllama_jni.so` 严格仅导出 6 个 `Java_com_dkapp_mt_LlamaBridge_*` JNI 符号。
- **Merged Manifest & 渲染/Prompt 红线**：Release Merged Manifest 中 `INTERNET = False`、`ACCESS_NETWORK_STATE = False`，精准包含 7 个 `.icon.Icon*Alias`；`:feature-overlay` 零 `androidx.compose` 依赖；全仓零 `RenderEffect`；[HyMt3PromptBuilder.kt](core-mt/src/main/kotlin/com/dkapp/mt/HyMt3PromptBuilder.kt) 零改动。

### 7.2 OPPO Find X9 Ultra (`3B1647011PA00000`) 真机实测记录

| 模型 / 场景 | 加载耗时 | 推理 / 速度指标 | 物理内存峰值 & 卸载回落 | 输出与温控实测 |
| --- | --- | --- | --- | --- |
| **X-ASR 480ms INT8** (160ms/块, 4核) | `4219 ms` | 对比跑分 **RTF `0.0688`**（单次 `0.0580`），分块 P50/P95 `0.3 / 32.5 ms` | `VmRSS +269.3 MB` · 卸载回落 `268.1 MB` | 转写 `"之前有顾客自己带酒水， 也没加收钱或者不让喝"`；`36.5°C NONE` |
| **SenseVoice INT8** (`auto`, 4核) | `1298 ms` | **RTF `0.0289`**，总推理 `196.4 ms` | `VmRSS +602.3 MB` · 卸载回落 `601.0 MB` | 转写 `"之前有顾客自己带酒水，也没加收钱或者不让喝。"`；`36.5°C NONE` |
| **中/英→中 日常实时听译** (`X-ASR + Hy-MT3-1.8B-Q8_0`) | — | 顶栏胶囊无缝切换 `丹→中` ↔ `中/英→中` | `PSS 2392 MB · VmRSS 2545 MB` | 温度 `35.4°C NONE`，`logcat` 0 崩溃 |
| **Hy-MT3-7B-Q4_K_M** (3核, `tmpl_kind=2`, 上下文精校) | `7005.0 ms` | 推理 `8024.6 ms` · TTFT `4896 ms` · **`6.7 tok/s`** | `VmRSS +5179.6 MB` · 峰值 `5510 MB` · 卸载回落 **`5214.4 MB`** | 回归至 **`PSS 170 MB · VmRSS 296 MB · 31.4°C NONE`**；译文 `"我们将厄勒海峡大桥处的交付时间推迟到第43周，这样预算就能得到控制。"` |
| **Hy-MT3-1.8B Q4/Q8 回归** (`tmpl_kind=1`) | — | Q4 vs Q8 对比完成，KV 复用正常 | — | `logcat` `DKAppLlamaJNI` 正常加载释放，0 崩溃/ANR |
| **pianissimo-da INT8 ASR（A1 实机复验）** | `2057.4 ms` | 推理 `290.5 ms` · **RTF `0.0542`**（4 核，音频 `5359 ms`） | `PSS +858.2 MB · 峰值 VmRSS 3370 MB`；套件结束回落至 `PSS 286 MB` | `PASSED`（置信度 `0.88`）：准确识别 **`Øresundsbroen`** 及 `uge 42` / `94 kr`（`27.4°C NONE`） |
| **CAM++ + Hy-MT3-1.8B Q8_0（A1 套件联动）** | `503.5 ms` / KV `0 ms` | CAM++ `60.3 ms` (`dim=512`) · MT `28.0 tok/s` (复用 TTFT `249 ms`) | 全量 8 模块结束后回落 `PSS 286 MB · VmRSS 440 MB` | 输出厄勒海峡大桥中文译文 + 哥本哈根中心站中→丹提词 |
| **P3 原生双态悬浮窗（展开卡 / TT / 4 行穿透 + `finish()`）** | 零 Compose | `3 ViewRootImpl / 92 Views`、`Activities: 0` | `MainActivity.finish()` 释放 2K Compose/HWUI 缓冲，会话引擎热驻 | 4 行穿透条验证 `NOT_FOCUSABLE \| NOT_TOUCHABLE`；`EdgeHandleView` 唤起与「打开主界面」无缝接管同一会话；`logcat` 0 崩溃 |
| **P5 Release 换签实机全场景 + R8 端侧压测** | 冷/零重启切换 | 7 图标网格 + 桌面实切 `VIKING` & `NYHAVN` + 24dp 皇冠声波磁贴 + 全英文 UI (`1.0×` & `1.3×`) + 原生悬浮窗展开卡 & TT | 8.8 GB 模型 `mv` 原地保模换签 `24.87 MB` Release 版；Live `07:30` 与 8 模块体检（`VAD`/`pianissimo-da` RTF `0.0447`/`CAM++`/`Hy-MT3` 28.2 tok/s KV `244.4ms`/`Piper` RTF `0.046`/`OCR` `æøå=true`）全部 **`PASSED`** | **13 张 [verification_screenshots/p5_*.png](verification_screenshots/)** 读图全过；`logcat` 0 `com.dkapp` 异常/R8 崩溃；测毕已恢复中文/`MERMAID`/`font_scale=1.0`，手机 0 残留 |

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
- **P3（已完成并真机验证）**：后台双态半透明悬浮字幕框（[feature-overlay](feature-overlay/)，纯原生 `View` + 纯 Alpha 深色圆角渲染，严禁 ComposeView 与 `RenderEffect` 模糊）：
  1. **展开控制卡片态**：左上收起钮 / `TT` 内联面板（字号小中大 / 双语或仅译文 / 透明度 / 穿透把手开关 / 三音源切换 / 重开主界面）/ 拖拽横条 / 右上三语胶囊；中部白字定稿 + 灰字流式尾段；底部复制、重点星标、动态移除 `FLAG_NOT_FOCUSABLE` 的轻量提词输入框、纯白圆形停止主钮；点卡片外自动收起。
  2. **4 行极简条带穿透态**：`RowPillTextView` 紧贴字符宽独立深色圆角条（最多 2 行源文 + 2 行译文）+ `FLAG_NOT_TOUCHABLE` 100% 物理穿透；双通道唤醒（右侧 `EdgeHandleView` + `setSystemGestureExclusionRects` + 通知栏按钮与 `DkOverlayTileService` 快捷磁贴）。
  3. **多音源、本人声纹与后台省内存**：补齐 `MicAudioCapturer` 免提模式、`PlaybackAudioCapturer` 系统内录（Android 14–16 动态 FGS `MICROPHONE \| MEDIA_PROJECTION` + 一次性令牌 `stop()` 销毁）、Settings 5 秒本人声纹录入与免提 `>= 0.72` 弱化自声；切至后台悬浮窗时通过 `MainActivity.finish()` 释放 2K 图形缓冲并保留任务卡片与无缝会话接管。
- **P4（已完成并真机验证）**：声学仪器级 UI 焕新与零重组性能优化（[:core-ui](core-ui/)、[`DailySessionScreen.kt`](feature-session/src/main/kotlin/com/dkapp/session/DailySessionScreen.kt)、[`SessionReviewScreen.kt`](feature-review/src/main/kotlin/com/dkapp/review/SessionReviewScreen.kt)、[`SettingsAndOnboardingScreens.kt`](feature-session/src/main/kotlin/com/dkapp/session/SettingsAndOnboardingScreens.kt)、[:feature-overlay](feature-overlay/)）：三套零位图主题（北极冷钛 / 曜石暖金 / 户外日光）、UI Flow 状态切片与息屏帧冻结、单行 4 元顶栏、`⋯` 三路音源抽屉、无卡片编辑式排版、复盘 `7B/1.8B` 双层对照与白板胶片条、72 刻线零分配 `VoiceprintCalibrationRing` 及原生悬浮窗居中与同语去重。
- **P5（已完成并真机 Release 换签验证）**：7 款丹麦风 `activity-alias` 动态桌面图标（31 精准矢量 XML）+ 24dp 皇冠声波快捷磁贴、两处 `LinearGradient + Matrix` 零分配修复、全栈零重启 CN/EN 双语热切（含 `AudioSessionService` 与纯原生悬浮窗）、PKCS12 本地 Release V3 签名 + R8/资源深度瘦身（`57.93 MB` → **`24.87 MB`**）及 8.8 GB 模型无损换签真机全绿验证。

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
| 2026-12-06 22:36 | **Step 1：漏点 A1/A3 + 手机清理** | 1. 清理 `3B1647011PA00000` `/sdcard/window_dump.xml` 等临时文件并校验 0 残留；<br>2. 将 [colab_export_pianissimo_da_int8.ipynb](scripts/colab_export_pianissimo_da_int8.ipynb) 与 [export_pianissimo_da_sherpa.py](scripts/export_pianissimo_da_sherpa.py) 同步补齐 `att_context_size`、`vocab` 校验与 `from_pretrained` 回退，`git rm` 删除过期 `result1/result2` 副本；<br>3. 在 [SessionRefiner.kt](feature-review/src/main/kotlin/com/dkapp/review/SessionRefiner.kt) 放开多语术语表注入限制并补充 [RefinementContextBuilderTest.kt](feature-review/src/test/kotlin/com/dkapp/review/RefinementContextBuilderTest.kt) 单测。 | JSON 校验 `IPYNB_JSON_OK`，手机残留已清零，待 Step 2 完成后统一运行 Gradle 全量单测。 |
| 2026-12-06 22:40 | **Step 2：漏点 A2/A4 闭环修复** | 1. 新增 [SessionPowerThermalPolicy.kt](feature-session/src/main/kotlin/com/dkapp/session/SessionPowerThermalPolicy.kt) 及单测；在 [DailySessionCoordinator.kt](feature-session/src/main/kotlin/com/dkapp/session/DailySessionCoordinator.kt) 接入 `VibrationAttributes.USAGE_NOTIFICATION`、`ACTION_SCREEN_OFF/ON` 停预览降 2 核、`OnThermalStatusChangedListener` `SEVERE` 停 MT 保底 M4A 与降温自动补译，并放宽实时 `→ZH` 术语注入；<br>2. 在 [SessionRepository.kt](core-data/src/main/kotlin/com/dkapp/data/repo/SessionRepository.kt)、[GlossaryOcrSheet.kt](feature-session/src/main/kotlin/com/dkapp/session/GlossaryOcrSheet.kt)、[PreMeetingScreen.kt](feature-session/src/main/kotlin/com/dkapp/session/PreMeetingScreen.kt)、[SessionReviewScreen.kt](feature-review/src/main/kotlin/com/dkapp/review/SessionReviewScreen.kt) 与 [SessionExporter.kt](core-data/src/main/kotlin/com/dkapp/data/export/SessionExporter.kt)（含纯 Kotlin JSON 修复与 ZIP 单测）打通拍照原图归档、复盘原图浏览与 ZIP `attachments/` 打包。 | `.\gradlew.bat test` 全部 PASS（含新增 6 项策略/术语/附件 ZIP 单测，0 失败）。 |
| 2026-12-06 22:48 | **Step 3：P3 三路音源、动态 FGS 与本人声纹** | 1. 新增 [AudioCaptureSource.kt](core-audio/src/main/kotlin/com/dkapp/audio/AudioCaptureSource.kt)、[PlaybackAudioCapturer.kt](core-audio/src/main/kotlin/com/dkapp/audio/PlaybackAudioCapturer.kt) 并扩展 [MicAudioCapturer.kt](core-audio/src/main/kotlin/com/dkapp/audio/MicAudioCapturer.kt)（遵循 `MediaProjection` 一次性令牌 `stop()` 销毁不复用）；<br>2. 在 [AudioSessionService.kt](feature-session/src/main/kotlin/com/dkapp/session/AudioSessionService.kt) 与 [MediaProjectionConsentActivity.kt](feature-session/src/main/kotlin/com/dkapp/session/MediaProjectionConsentActivity.kt) 实现 Android 14–16 动态 `MICROPHONE \| MEDIA_PROJECTION` 升级与通知「展开悬浮窗」动作；<br>3. 在 [AppPreferences.kt](core-data/src/main/kotlin/com/dkapp/data/prefs/AppPreferences.kt)、[OverlayBridge.kt](feature-session/src/main/kotlin/com/dkapp/session/OverlayBridge.kt)、[DailySessionCoordinator.kt](feature-session/src/main/kotlin/com/dkapp/session/DailySessionCoordinator.kt) 与 [SettingsAndOnboardingScreens.kt](feature-session/src/main/kotlin/com/dkapp/session/SettingsAndOnboardingScreens.kt) 打通三音源热切、5 秒本人声纹录入、免提弱化自声与 `overlayState` 精简投影。 | 代码落盘就绪，即将继续 Step 4 构建 `:feature-overlay`。 |
| 2026-12-06 22:55 | **Step 4：P3 `:feature-overlay` 模块与双态悬浮窗** | 1. 新建纯原生 [feature-overlay](feature-overlay/)（无 Compose、无 `RenderEffect`），注册 `:feature-overlay` 依赖与 `SYSTEM_ALERT_WINDOW`；<br>2. 实现 [OverlaySubtitleService.kt](feature-overlay/src/main/kotlin/com/dkapp/overlay/OverlaySubtitleService.kt)（展开操控卡 + `TT` 内联设置 + 动态焦点提词栏 + `RowPillTextView` 4 行穿透条 + `EdgeHandleView` 侧边唤醒把手）、[OverlayStreamFormatter.kt](feature-overlay/src/main/kotlin/com/dkapp/overlay/OverlayStreamFormatter.kt) 与 3 项格式化单测；<br>3. 实现 [DkOverlayTileService.kt](feature-overlay/src/main/kotlin/com/dkapp/overlay/DkOverlayTileService.kt)（`startActivityAndCollapse(PendingIntent)` 与同步 FGS 异常回退），并在 [DailySessionScreen.kt](feature-session/src/main/kotlin/com/dkapp/session/DailySessionScreen.kt) 与 [MainActivity.kt](app/src/main/kotlin/com/dkapp/MainActivity.kt) 打通「悬浮窗」入口与 `finish()` 释放 2K 图形缓冲重进无缝接管。 | Step 1–4 编码与防崩细节收尾完成，进入 Step 5 全量构建单测与二进制门禁验收。 |
| 2026-12-06 23:02 | **Step 5：全量单测、构建与原生/权限门禁** | 修复 `OverlaySubtitleService.kt` Lambda 语法与 `OverlayStreamFormatter.kt` 英文词尾空格裁剪；执行 `.\gradlew.bat test --rerun-tasks assembleDebug` 并用 NDK `llvm-objdump`/`llvm-nm` 与 Manifest 检查全量门禁。 | **40/40 单测（11 套件）全部 PASS**；APK `57.75 MB` (`arm64-v8a`)；9 `.so` 16KB 对齐；`libllama_jni.so` 仅导出 6 个 `LlamaBridge` JNI 符号；`INTERNET/ACCESS_NETWORK_STATE = False`；`:feature-overlay` 零 Compose / 零 `RenderEffect`；已安装至 `3B1647011PA00000` 开启 Step 6 真机验证。 |
| 2026-12-06 23:06 | **Step 6：Find X9 Ultra 真机全流程截屏读图核验与 UI 微调** | 1. 实机首次截屏发现 OPPO 大字号下 [DailySessionScreen.kt](feature-session/src/main/kotlin/com/dkapp/session/DailySessionScreen.kt) `DailyTopBar` 横向滚动裁切「悬浮窗」按钮，立即重构为 `FlowRow` 并在 [SettingsAndOnboardingScreens.kt](feature-session/src/main/kotlin/com/dkapp/session/SettingsAndOnboardingScreens.kt) 声纹卡补充实时听译禁用说明，重测 40/40 PASS + 重装验证；<br>2. 在 `3B1647011PA00000` 完成 A1 丹麦语 `Øresundsbroen` 复验、`SYSTEM_ALERT_WINDOW` 授权、悬浮窗展开卡 / `TT` 内联设置 / 4 行极简穿透态 / `EdgeHandleView` 唤醒 /「打开主界面」热接管与 `finish()` `Activities: 0` 验证。 | 全部 7 张真机截图落盘 [verification_screenshots/](verification_screenshots/) 并完成 `read_file` 读图核验（[p3_main_topbar_flowrow.png](verification_screenshots/p3_main_topbar_flowrow.png)、[p3_a1_danish_asr_verify.png](verification_screenshots/p3_a1_danish_asr_verify.png)、[p3_settings_voiceprint_ready.png](verification_screenshots/p3_settings_voiceprint_ready.png)、[p3_overlay_expanded_card.png](verification_screenshots/p3_overlay_expanded_card.png)、[p3_overlay_tt_panel.png](verification_screenshots/p3_overlay_tt_panel.png)、[p3_overlay_minimal_4line.png](verification_screenshots/p3_overlay_minimal_4line.png)、[p3_reopen_takeover.png](verification_screenshots/p3_reopen_takeover.png)）；`logcat` 零崩溃/ANR；手机 `/sdcard/window_dump.xml` 零残留。 |
| 2026-12-07 00:08 | **UI 重构方案集中归档与目录铁律建档** | 1. 新建根目录唯一归档文件夹 [`ui_redesign/`](ui_redesign/README.md)，归档全场景高保真交互样机 [dkapp_p3_full_prototype.html](ui_redesign/dkapp_p3_full_prototype.html)、初版三主题动效预览台 [dkapp_ui_preview.html](ui_redesign/dkapp_ui_preview.html) 及方案总纲 [README.md](ui_redesign/README.md)；<br>2. 在 [.agents/rules/project_rules.md](.agents/rules/project_rules.md) 新增第 6.5 节「UI 重构方案文件唯一归档目录铁律」，限定以后相关方案文件只能放入 `ui_redesign/`；<br>3. 同步更新 `PROJECT_MEMORY.md` 并提交推送至 GitHub `origin/main`。 | **已核验**：`ui_redesign/` 含 3 个方案文件，规则与记忆文档已落盘并完成远端 `main` 推送。 |
| 2026-12-07 00:15 | **P4 焕新方案并入 ui_redesign/** | 1. 将 [dkapp_p4_ui_refresh.html](ui_redesign/dkapp_p4_ui_refresh.html) 与 [concept_v1_silk_orb_themes.html](ui_redesign/concept_v1_silk_orb_themes.html) 归档至唯一目录 `ui_redesign/` 并更新 [README.md](ui_redesign/README.md)（审阅发现、待确认决策、验收清单、截图索引）；<br>2. 规则 6.5 补充「真机截图仍按 6.2 落盘 verification_screenshots/」例外。 | 纯文档交付，未改动任何源码，未运行 Gradle；与 00:08 归档一并提交推送（短哈希见本次提交）。 |
| 2026-12-07 00:50 | **P4 UI 焕新 & 零重组全栈交付** | 1. 新建 [core-ui](core-ui/)（[DkTheme.kt](core-ui/src/main/kotlin/com/dkapp/ui/DkTheme.kt)、[SilkOrb.kt](core-ui/src/main/kotlin/com/dkapp/ui/SilkOrb.kt)、[DkComponents.kt](core-ui/src/main/kotlin/com/dkapp/ui/DkComponents.kt)）与 [AppPreferences.kt](core-data/src/main/kotlin/com/dkapp/data/prefs/AppPreferences.kt) 主题持久化，并在 [MainActivity.kt](app/src/main/kotlin/com/dkapp/MainActivity.kt) 动态驱动系统栏明暗图标；<br>2. 重构 [DailySessionScreen.kt](feature-session/src/main/kotlin/com/dkapp/session/DailySessionScreen.kt)（状态切片剥离 RMS/Elapsed、单行 4 元顶栏、`⋯` 三路音源抽屉、编辑式字幕流、三档单色实体胶囊、`SilkOrb` + 动态提词翼与暂停「结束本场」，附 [PromptDockRoutingTest.kt](feature-session/src/test/kotlin/com/dkapp/session/PromptDockRoutingTest.kt)）；<br>3. 重构 [SessionReviewScreen.kt](feature-review/src/main/kotlin/com/dkapp/review/SessionReviewScreen.kt)（7B 流光进度、`7B/1.8B` 双层对照、胶片条灯箱、自适应 `FlowRow` 倍速胶囊）、[SessionHistoryScreen.kt](feature-review/src/main/kotlin/com/dkapp/review/SessionHistoryScreen.kt) 与 [SettingsAndOnboardingScreens.kt](feature-session/src/main/kotlin/com/dkapp/session/SettingsAndOnboardingScreens.kt)（三主题切换 + `VoiceprintCalibrationRing`）；<br>4. 统一纯原生 [feature-overlay](feature-overlay/)：[OverlayStreamFormatter.kt](feature-overlay/src/main/kotlin/com/dkapp/overlay/OverlayStreamFormatter.kt) 同语单行去重（附单测）、[RowPillTextView.kt](feature-overlay/src/main/kotlin/com/dkapp/overlay/RowPillTextView.kt) 胶囊居中、`expandedLp.y` 继承、暗色主题底色、半透明 TT 选中态与自定义细滑块。 | **43/43 单测（12 套件）全部 PASS**；APK `58.36 MB` (`arm64-v8a`)；9 `.so` 16KB 对齐；6 符号 JNI；零网络权限；零 RenderEffect / Compose 混入；Find X9 Ultra 完成 `1.0×` 与 `1.3×` 大字号共 11 张 [verification_screenshots/p4_*.png](verification_screenshots/) 截屏与 `read_file` 读图核验（含 `7B` 单句精校流光进度、悬浮窗拖拽继承 `y=488`、测试后恢复 `font_scale=1.0`），`logcat` 0 崩溃，手机 0 残留；同步更新 [ui_redesign/README.md](ui_redesign/README.md)。 |
| 2026-12-07 02:25 | **P5 Steps 1–5：31 XML 图标、Shader Matrix、全栈双语与 R8 Release 构建** | 1. 逐字落盘全部 31 个纯矢量图标与 `ic_qs_dk_tile`，配置 [AndroidManifest.xml](app/src/main/AndroidManifest.xml) 7 个 `<activity-alias>` 与 [AppIconManager.kt](app/src/main/kotlin/com/dkapp/AppIconManager.kt)（先启用目标再禁用其余 6 个 + `DONT_KILL_APP`）；<br>2. 修复 [DkComponents.kt](core-ui/src/main/kotlin/com/dkapp/ui/DkComponents.kt) 与 [SilkOrb.kt](core-ui/src/main/kotlin/com/dkapp/ui/SilkOrb.kt) `LinearGradient + Matrix` 零分配位移/缩放；<br>3. 新建零构造参数 `@Immutable interface DkStrings` + `DkStringsZh/En` 并接管全栈 Compose 页面、原生 [OverlaySubtitleService.kt](feature-overlay/src/main/kotlin/com/dkapp/overlay/OverlaySubtitleService.kt) / [DkOverlayTileService.kt](feature-overlay/src/main/kotlin/com/dkapp/overlay/DkOverlayTileService.kt) 与 [AudioSessionService.kt](feature-session/src/main/kotlin/com/dkapp/session/AudioSessionService.kt) 前台通知，Settings 新增语言卡与 7 款图标矢量网格；<br>4. 生成本地 PKCS12 密钥 `keystore/dkapp-release.jks`（已写入 `.gitignore` & `local.properties`）、编写 [proguard-rules.pro](app/proguard-rules.pro) 并开启 R8 + `isShrinkResources = true`。 | **50/50 单测（14 套件）全部 PASS**；Debug `57.93 MB` vs Release **`24.87 MB`**（缩减 `57.1%`）；9 `.so` 16KB 对齐；6 JNI 符号完整；V3 签名通过；零联网、零 RenderEffect、`HyMt3PromptBuilder.kt` 零改动；即将进入 Step 6 真机保模型换签验收。 |
| 2026-12-07 02:39 | **P5 Step 6–7：OPPO Find X9 Ultra 8.8 GB 保模型 Release 换签实机验收与推送** | 1. 卸载 Debug 前通过 `adb shell mv` 将 8.8 GB 7 个模型目录+`manifest.json` 暂存 `/sdcard/Download/dkapp_models_keep_tmp`，安装 `24.87 MB` 签名 Release APK 后秒级原地迁回 `/sdcard/Android/data/com.dkapp/files/models/`；<br>2. 完成设置页 7 款丹麦图标预览、ColorOS 桌面实切 **维京声浪红帆 (`VIKING`)** 与 **新港彩色运河 (`NYHAVN`)**、控制中心 **24dp 皇冠声波 `DK Subtitles` 磁贴**、零重启切换全英文界面（`1.0×` 与 `font_scale 1.3` 大字号主舞台、`⋯` 抽屉、复盘详情页、原生悬浮窗展开卡 & `TT` 内联面板）；<br>3. Release 包真机连续听译 (`07:30`) 与 `Run All 8 Modules` 体检验证 R8 零反射/JNI 崩溃（`VAD` / `pianissimo-da` RTF `0.0447` / `CAM++` / `Hy-MT3-1.8B` 28.2 tok/s / `Piper` RTF `0.046` / `ML Kit OCR` `æøå=true` 全 `PASSED`）；<br>4. 测毕恢复默认中文、`MERMAID` 图标、`font_scale = 1.0` 并清空手机残留，更新本文件与 `walkthrough.md` 后提交推送 `origin/main`。 | **13 张 [verification_screenshots/p5_*.png](verification_screenshots/)** 全部 `read_file` 读图核验通过（`p5_01_settings_icons_grid`、`p5_02_launcher_viking`、`p5_03_launcher_nyhavn`、`p5_04_qs_tile_crown_wave`、`p5_05_settings_en`、`p5_05_main_en_1x`、`p5_06_drawer_en`、`p5_07_review_en`、`p5_08_main_en_1_3x`、`p5_09_overlay_en_card`、`p5_10_overlay_en_tt`、`p5_11_release_r8_bench`、`p5_11b_release_r8_bench_mt`）；`logcat` 0 `com.dkapp` 运行异常；手机 `/sdcard/window_dump.xml` 与临时目录 0 残留。 |
| 2026-12-08 04:00 | **P6 Step 0：离线词库 A100 蒸馏产物的本地 10 秒无损清洗与 `.gitignore` 隔离** | 1. 在 `.gitignore` 新增 `dkapp_p6_lexicon/`、`*.db`、`*.db.gz`、`*.jsonl*` 防误传超限大文件；<br>2. 新增并执行 [scripts/polish_lexicon_db.py](scripts/polish_lexicon_db.py) 原地精修 `dk_lexicon_full.db`：① 严格仅按单数定指变位后缀（COR 优先、过滤带撇号字母名 `'et` 并要求 `len(form) > len(lemma)`）纠偏丹麦名词 `en/et`（修正 `5,070` 条，含 `hygge`/`ø`/`å`/`aftale`/`størrelse`/`billet`/`frikadelle`/`krone`→`en`，`møde`/`hus`→`et`）；② 去重复读义项至 ≤5 项并规整 `・`→`·`，拦截 25 条化学幻觉/俄日文义项（回填同库 ECDICT 或标准元素简译，完整保留 `atomnummer`=`原子序数`）并同步 `entries_fts.zh_tokens`；③ 清除 `18,259` 词条与 `18,287` 变位行内的模板噪声，将 `inflections(WITHOUT ROWID)` 主键重建为 `PRIMARY KEY (form_lower, lang, entry_id)`；④ 补齐 11 个独立场景词（`metro=en`、`rejsekort=et`、`udsalg=et`、`oplæg=et`、`lægevagten=en`、`reception=en`、`skattefri`/`forsinket`/`aflyst`/`godkendt`/`mistet`）与 `frikadeller`/`kroner` 挂靠凑满 `92/92` 五大场景词单；⑤ `VACUUM` + 重压 `dk_lexicon_full.db.gz` 并更新 `dk_lexicon_manifest.json`。 | `PRAGMA quick_check = ok`；`entries == entries_fts == 285,583`（DA `25,583` + EN `260,000`）；`inflections = 190,411`（DA `138,618` + EN `51,793`，PK 查 `broen` 无 `lang` `0.07 ms`、带 `lang` `0.09 ms`）；`topic_items = 92/92`；重复/化学幻觉/俄日字符/噪声=0；最终 `.db` `187.84 MB` (`196,968,448 B`)、`.db.gz` `60.45 MB` (`63,385,094 B`)、`sha256=163c6a2bb017bf7e5aca782bcef46f17e8e9dd19d6c511b8f6270f554dd5d03c` 100% 校验一致（暂未编码 Kotlin 业务模块，等待下一步开工指令）。 |
| 2026-12-08 04:06 | **P6 UI 原型设计：离线词典、SRS 原声闪卡与 OCR 框选查词高保真样机落盘** | 1. 基于 `e6c0f13` 的 `core-ui`（`DkTheme.kt`/`SilkOrb.kt`/`DkComponents.kt`/`DkStrings.kt`），严守规则 6.5 在 `ui_redesign/` 新增自包含单文件交互样机 [dkapp_p6_dict_neon_prototype.html](ui_redesign/dkapp_p6_dict_neon_prototype.html)（零外部 CDN/图片死链、三主题切换、零重启 CN/EN、`1.0×/1.15×/1.3×` 字体压测、后台收音计时与息屏冻帧，完整覆盖 6 大 P6 场景）；<br>2. 更新 [ui_redesign/README.md](ui_redesign/README.md) 索引与本文件日志，零改动 `.kt` 业务代码。 | 静态校验零 `http://`/`https://` 死链、JS 语法检查零错误、`git diff` 零 `.kt` 变更，精准暂存 3 文件提交并推送至 `origin/main`。 |
| 2026-12-08 04:14 | **P6 UI 样机（opus 版）：词典工作台 / SRS 原声闪卡 / 拍图与全局查词** | 1. 在唯一目录 `ui_redesign/` 新增 [dkapp_p6_dict_opus_prototype.html](ui_redesign/dkapp_p6_dict_opus_prototype.html)（与 `ae653ec` neon 版并存，基于 `e6c0f13`：Live 字幕点词短语吸附 + 双层顶栏录音秒表、词典首页 / T0–T5 召回 / 复合词与词缀拆解 / COR 变位矩阵、3D 翻转 SRS 原声 vs Piper 闪卡、OCR 归一化框选 + 放大行轨道、`ACTION_PROCESS_TEXT` 速查卡、工程落地 4 段 Compose 代码）；<br>2. 更新 [ui_redesign/README.md](ui_redesign/README.md) 索引与补充规范。 | 纯 UI 样机与工程方案，未修改 `.kt`；`node --check` 通过；Edge headless 9 状态截图自检经 `read_file` 读图通过（截图存对话 `scratch/`，不入库）。 |
