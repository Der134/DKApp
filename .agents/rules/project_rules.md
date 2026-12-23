# Antigravity 项目级强制规则（`.agents/rules/project-rules.md` — 双模式 + M1 跑分门禁终版）

> **优先级约定**：产品功能边界、模块划分（如 `feature-benchmark/`）、数据库字段与模型目录命名以根目录最新 `SPEC.md` 为准；以下 **安全、权限、JNI 原生内存测量、并发防崩与 M1 真机验收门禁** 具有最高强制约束力，任何里程碑代码均不得违反。

## 1. 架构、编译与物理零联网红线

- **纯原生技术栈与 ABI 锁定**：仅使用 **Kotlin + Jetpack Compose（Material 3）+ Coroutines/Flow + Room + CMake JNI**（支持按 `SPEC.md` 拆分为清晰的 Gradle 模块，如 `feature-benchmark/`）。所有含原生代码的模块 `ndk.abiFilters` 必须严格锁定为 `listOf("arm64-v8a")`。
- **物理级零联网权限**：所有模块的 `AndroidManifest.xml` 中**严禁声明 `android.permission.INTERNET` 和 `ACCESS_NETWORK_STATE`**，且构建后需检查合并清单（Merged Manifest）确保第三方依赖未偷偷混入联网权限。
- **OCR 必须使用内置（Bundled）依赖**：离线拍照提词必须引入内置模型版依赖 `com.google.mlkit:text-recognition:16.0.1`（自带约 4MB 拉丁语系模型，支持丹麦语 `æ/ø/å` 纯离线开箱即用）；**严禁引入** `com.google.android.gms:play-services-mlkit-text-recognition`（非内置版首次运行需联网向 GMS 拉取模型，在无网络权限下会初始化失败）。

## 2. 模型分层存储与按需加载红线

- **精简 APK 边界（`< 60 MB`）**：仅允许将超轻量的 `silero_vad.onnx`、内置版 ML Kit OCR 及 `feature-benchmark` 极短内置测试样本随 APK 打包；其余大型权重（`pianissimo-da` INT8、`Hy-MT3-1.8B` GGUF、`CAM++` 声纹、`Piper` 丹麦语 TTS）**严禁放入 `assets/` 或 `res/raw/`**，统一通过应用专属外部目录或 SAF 本地导入加载并校验。
- **核心模型参数与格式锁死**：
  - **丹麦语 ASR**：必须使用 `sherpa-onnx` 的 `OfflineRecognizer` + `OfflineTransducerModelConfig`，显式指定 `modelType = "nemo_transducer"`（适配 `KlangAI/pianissimo-da` INT8 导出的 `encoder`/`decoder`/`joiner`/`tokens.txt`）。
  - **离线中译（`Hy-MT3-1.8B`）**：支持扫描并排切换目录中的 `Q4_K_M` 与 `Q8_0` `.gguf` 文件，严格使用官方中文指令格式：
    `将以下文本翻译为中文，注意只需要输出翻译后的结果，不要额外解释：\n\n{source_text}`（有激活术语时前置拼接 `参考下面的翻译：\n{da} 翻译成 {zh}`），严禁改为英文 System Prompt 或要求 JSON 输出。
  - **丹麦语 Piper TTS 懒加载与显式销毁**：离线丹麦语 TTS（`sherpa-onnx` `OfflineTts`）**严禁随 App 冷启动常驻**；必须提供显式 `release()` / 销毁接口以释放底层 C++ 内存，并在 `feature-benchmark` 中验证卸载后 Native 内存能够正常回落。
- **确定性丹麦语实体引擎**：二十进制数字、`halv fire -> 3:30` 时钟规则、`uge N` ISO 周起止日期换算及 `DKK -> CNY` 离线汇率换算，必须用纯 Kotlin 确定性规则引擎 + JUnit 单元测试实现（`< 1ms`），**严禁依赖端侧小模型自由生成换算数字**。

## 3. 多音源采集、悬浮窗焦点与防串扰红线（极易崩溃区）

- **Android 14/15 前台服务动态 Type 红线**：
  - `AndroidManifest.xml` 中为录音服务声明 `android:foregroundServiceType="microphone|mediaProjection"` 及对应权限。
  - **防 `SecurityException` 铁律**：在 Kotlin 中调用 `ServiceCompat.startForeground()` 时，当处于「麦克风 / 通话免提 / M1 并发压测」模式，**只能传入 `FOREGROUND_SERVICE_TYPE_MICROPHONE`**；仅在用户已通过 `MediaProjectionManager.createScreenCaptureIntent()` 弹窗授权并拿到有效 `resultData` Intent 之后，才能升级或传入 `FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION`。
- **悬浮窗（Overlay）防抢焦点红线**：
  - 系统级双语滚动悬浮窗（`TYPE_APPLICATION_OVERLAY`）默认必须携带 `WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE`，确保不拦截系统返回键、电话挂断键与底层视频点击。
  - **仅当用户主动点击悬浮窗上的「中译丹麦语提词输入框」时**，才动态移除 `FLAG_NOT_FOCUSABLE` 以唤起软键盘；输入框收起或发送后必须立即恢复 `FLAG_NOT_FOCUSABLE`。
- **8 秒 `0.85x` 慢放救急与防回录**：
  - 内存维护原始 `16 kHz` PCM 环形缓冲供即时变速回放；落盘音频使用硬件 `MediaCodec` 异步编码为单声道 `M4A (AAC-LC 32kbps)`。
  - 未连接耳机时，慢放音频默认路由至**手机听筒**；若用户手动切换为扬声器外放，外放期间必须自动静音 ASR 输入门控，播完恢复收音，严禁将外放回声重复识别上屏。

## 4. 骁龙 8 至尊版并发、跑分采集与温控红线

- **C++ 引擎隔离与 `libc++_shared.so` 防冲突**：`sherpa-onnx` 与 `llama.cpp` 均由独立单并发调度器（`limitedParallelism(1)`）管理，禁止在主线程或 `AudioRecord` 循环内调用 JNI；Gradle `packaging` 中必须配置 `pickFirsts += "**/libc++_shared.so"` 避免双原生库打包冲突。
- **可调线程接口与默认基准配比（禁止无脑拉满全核）**：
  - 引擎初始化接口必须支持动态传入线程数（`1..6` 核），供 `feature-benchmark` 扫参压测。
  - 在 M1 真机报告标定前，初始默认值设为：亮屏态 ASR `numThreads = 4`、CAM++ 声纹 `numThreads = 2`、`Hy-MT3` 翻译 `n_threads = 3`；会议息屏态（`ACTION_SCREEN_OFF`）暂停 `1.5s` 灰字预览并将 `Hy-MT3` 降级为 `n_threads = 2` 低频补译。
- **真实 C++ 内存与温度采样红线（防假跑分）**：
  - 在 `feature-benchmark` 采集内存增量、峰值与 TTS 卸载回落时，**严禁仅使用 `Runtime.getRuntime().totalMemory()`**（仅统计 JVM 堆，完全无法反映 ONNX Runtime 与 `llama.cpp` 的 C++ 内存）；必须通过 `Debug.getMemoryInfo()`（读取 `totalPss` / `nativePss`）或 `/proc/self/status`（`VmRSS`）采集真实物理内存。
  - 温度与热状态必须同时记录 `BatteryManager.EXTRA_TEMPERATURE`（除以 `10.0` 转为 `°C`）与 `PowerManager.getCurrentThermalStatus()`。
- **声纹输入裁剪与三级温控兜底**：`< 0.8s` 极短断句跳过声纹提取沿用上一说话人，`> 8.0s` 长句仅取中间有效语音窗提取特征；当触发 `THERMAL_STATUS_SEVERE` 及以上时，自动暂停实时翻译（标记待补译），100% 保底 M4A 录音落盘不断流。

## 5. M1 真机跑分硬门禁与开发节奏

- **M1 → M2 硬前置门禁**：M1 阶段必须优先交付可独立编译运行的工程骨架、双 JNI 桥接与 `feature-benchmark/` 页面（随后保存在「设置 → 性能体检」）。在 M1 通过 `./gradlew assembleDebug` 且用户在 OPPO Find X9 Ultra 真机完成 6 模型体检与 15 分钟压测确认前，**严禁提前编写 M2–M4 的悬浮窗或复杂会议业务 UI 代码**。
- **编译闭环与中文沟通**：每次阶段性代码改动后必须执行 `./gradlew assembleDebug` 自检修完所有构建错误（同时检查 Merged Manifest 确认无 `INTERNET` 权限混入）；所有架构说明、代码注释与执行摘要统一使用清晰准确的中文。

## 6. 真机视觉截图闭环验证、记忆文档与 GitHub 交付同步强制规范（最高执行纪律）

- **6.1 验证者必截图 + 必读图核验红线**：
  - 凡涉及 UI 展示、交互状态、大字号排版、悬浮窗层叠/半透明渲染、弹窗或跑分结果的真机验证（无论主 Agent 还是任何验证子 Agent / verifier），**严禁仅凭 `uiautomator dump` XML 或 `logcat` 文本宣告通过**。
  - 每个关键验证节点必须截取真机屏幕 PNG，并立即调用 `read_file`（或图像分析工具）打开读取截图像素画面，直接核验文字完整性、按钮可见性/无裁切溢出、视觉层叠效果、状态文案与跑分指标，然后再下结论。
- **6.2 截图唯一落盘目录与手机零残留铁律**：
  - 所有验证截图必须统一保存在项目根目录的 **`verification_screenshots/`** 目录（`F:\workspace\DKApp\verification_screenshots\`），按 `<阶段>_<日期或序号>_<场景>.png` 命名，**严禁**保存在手机（`/sdcard/`、`/sdcard/Pictures/`、`/data/local/tmp/` 等）、系统临时目录、Desktop 或 `.gemini/` 等任何其他位置。
  - 截屏必须通过二进制流直落本机（如 Python `subprocess.check_output(["adb", "-s", "<serial>", "exec-out", "screencap", "-p"])` 写入 `verification_screenshots/<name>.png`，**严禁**在 PowerShell 中用 `>` 重定向二进制流以免损坏 PNG 文件头）。
  - 若验证过程中辅助操作在手机端生成了任何临时文件（例如 `/sdcard/window_dump.xml` 等），必须在当步结束前立即执行 `adb shell rm -f` 删除并确认手机端零残留。
- **6.3 项目记忆文档每步必更新铁律**：
  - 项目根目录维护唯一权威活记忆文档 **`PROJECT_MEMORY.md`**（`F:\workspace\DKApp\PROJECT_MEMORY.md`），完整记录架构、模块、模型资产、C++/数据库契约、门禁/真机实测数据、避坑结论与演进计划。
  - **每完成一个执行步骤**（代码修改、脚本变更、规则更新、模型推送、构建门禁、真机验证、排障修复、阶段切换），必须同步更新 `PROJECT_MEMORY.md` 对应章节并在底部「步进执行与验证流水日志」追加本步记录、改动文件与关联截图路径，严禁跳过或延后补记。
- **6.4 每轮对话交付必提交并推送 GitHub 铁律**：
  - 远端仓库：`https://github.com/Der134/DKApp`（推送前核实可见性，禁止提交账号、凭据及私人材料，主分支 `main`）。
  - 凡本轮对话产生有效工作区文件交付（代码、脚本、规则、文档、验证截图等改动），在向用户最终汇报前**必须**依次完成：
    1. 按 6.3 节同步更新 `PROJECT_MEMORY.md`；
    2. 检查 `git status` 与暂存文件体积，确保未混入密钥、`local.properties`、`models_staging/` 或 `> 60 MB` 大型外部权重；
    3. 执行清晰的 `git add` + `git commit` + `git push origin main`；
    4. 在回复中向用户回报本次提交的短哈希（short SHA）与推送状态。
  - 若某轮对话仅做纯只读问答、未产生任何工作区文件改动，则无需空提交。
- **6.5 UI 重构方案文件唯一归档目录铁律**：
  - 本次及后续所有与「高端典雅科技感 UI 重构方案」相关的文件（交互样机 HTML、视觉设计规范、设计令牌表、对比评审文档、分步重构计划等），**只能统一存放在项目根目录 `ui_redesign/`**（`F:\workspace\DKApp\ui_redesign\`），严禁散落到仓库根目录、子模块目录、Desktop 或其他临时路径。
  - 若通过 `/generative_ui` 在对话 Artifact 目录生成新版交互样机或对比预览，在交付落盘仓库时必须同步整理归档至 `ui_redesign/` 并维护 `ui_redesign/README.md` 索引。
  - 例外：真机验证截图仍按 6.2 只落盘 `verification_screenshots/`（P4 用 `p4_` 前缀），并在 `ui_redesign/README.md` 中建立索引链接。