# DKApp 产品与端侧移动端技术规格说明书（SPEC.md）

> **版本**：v1.0（需求访谈定稿）  
> **目标形态**：纯离线双模式丹麦语实时听译与复盘原生 Android App  
> **目标旗舰设备**：OPPO Find X9 Ultra（第五代骁龙 8 至尊版 / 16GB RAM / ColorOS / Android 16）  
> **核心技术栈**：Kotlin + Jetpack Compose (Material 3) + Room (SQLite WAL) + CameraX + ML Kit Latin Offline + `sherpa-onnx` (JNI) + `llama.cpp` (JNI)

---

## 1. 产品定位、硬件预算与硬约束

### 1.1 产品定位
面向丹麦语「**日常聊天 / 生活出行**」与「**1–2 小时长时间会议**」两大核心场景，基于**同一套纯离线端侧引擎**提供高准确率的丹麦语听写、中文转译与会后高效复盘。所有模式下均保留**自动滚动的双语对照字幕流**作为视觉主舞台，拒绝为精简而隐藏字幕。

### 1.2 硬性工程约束
1. **物理级零联网隐私**：`AndroidManifest.xml` **严禁声明 `android.permission.INTERNET` 权限**。所有语音识别、机器翻译、OCR 提词、声纹区分、丹麦语朗读与实况解析 100% 本地闭环完成。
2. **精简安装包 + 外部模型管理**：APK 体积控制在 **< 60 MB**（仅内置 Silero VAD、GTCRN 轻量降噪与 ML Kit Latin 离线包）；约 **2.3–2.8 GB** 的核心推理模型通过 `adb push` 或系统文件选择器（SAF）导入并经 SHA-256 校验后加载。
3. **16GB 内存与 2 小时低温预算**：常驻峰值内存严格控制在 **≤ 3.5 GB**（留足余量避免 ColorOS LMKD 查杀），连续运行 2 小时会议机身温控稳定且绝不丢录音。

### 1.3 端侧模型清单与资源预算

| 模块 | 模型 / 引擎 | 量化与格式 | 体积 / 常驻 RAM | 加载生命周期 |
| :--- | :--- | :--- | :--- | :--- |
| **VAD 语音检测** | Silero VAD v5 (`sherpa-onnx`) | ONNX FP32/INT8 | ~2 MB / ~15 MB | App 内置，录音常驻 |
| **户外降噪（可选）** | GTCRN (`sherpa-onnx`) | ONNX | ~0.5 MB / ~10 MB | 仅开启「户外抗噪」时挂载 |
| **丹麦语 ASR** | `KlangAI/pianissimo-da` (Parakeet v3 FastConformer-TDT) | `sherpa-onnx` INT8 (`nemo_transducer`) | ~0.6 GB / ~0.9 GB | 核心常驻（会话期） |
| **丹↔中翻译 MT** | `tencent/Hy-MT3-1.8B` | `llama.cpp` GGUF (`Q4_K_M` 默认 / `Q8_0` 可选) | ~1.2–1.9 GB / ~1.5–2.2 GB | 核心常驻（会话期） |
| **声纹向量提取** | `CAM++` / `3D-Speaker` (`sherpa-onnx`) | ONNX INT8 | ~30 MB / ~60 MB | 会议模式 / 通话自声区分 / 导入转写时加载 |
| **丹麦语 TTS** | `vits-piper-da_DK-talesyntese-medium` (`sherpa-onnx`) | ONNX | ~60 MB / ~120 MB | **按需懒加载**（提词播放时加载，空闲 5 分钟释放） |
| **拍照提词 OCR** | Google ML Kit Text Recognition v2 (Latin) | Bundled Offline | ~4 MB / 按需 | 仅会前拍照提取术语时瞬时调用 |

---

## 2. 系统总体架构

### 2.1 模块分层与数据流

```mermaid
flowchart TB
    subgraph AudioSources["三路音频源与导入层"]
        S1["本地麦克风 AudioRecord (VOICE_RECOGNITION)"]
        S2["系统内录 AudioPlaybackCapture (MediaProjection)"]
        S3["蜂窝通话免提收音 (Speakerphone + 悬浮窗)"]
        S4["本地音频/通话录音文件导入 (SAF 解码)"]
    end

    subgraph CoreEngine["统一会话引擎 AudioSessionEngine (ForegroundService)"]
        DSP["前置预处理: 80Hz高通 / 可选GTCRN抗噪"]
        RING["15秒无锁 16kHz PCM 内存环形缓冲"]
        MUX["硬件 MediaCodec 实时编码 M4A (AAC-LC 32kbps)"]
        VAD["Silero VAD 分段状态机"]
        ASR["sherpa-onnx: KlangAI/pianissimo-da INT8"]
        SPK["sherpa-onnx: CAM++ 声纹提取与在线聚类"]
        FIX["丹麦语专名模糊纠偏 + 确定性实体引擎 (<1ms)"]
        MT["llama.cpp: Hy-MT3-1.8B GGUF (KV前缀术语注入)"]
        ALERT["点名/关键词匹配 -> O-Haptics 轻震"]
        GOV["温控 & 息屏调度器 (Thermal/Screen Governor)"]
    end

    subgraph UILayer["双模式 UI 与悬浮窗表现层"]
        U1["日常聊天/出行全屏界面 (即开即录 + 8秒慢放 + 提词)"]
        U2["长时间会议全屏界面 (顶部数字钉选栏 + 声纹气泡)"]
        U3["系统悬浮字幕条 (FLAG_NOT_FOCUSABLE + 可展开提词)"]
        U4["会后复盘详情页 (点句回听 + 重聚类 + 多格式导出)"]
    end

    subgraph Storage["本地持久化层 (纯离线)"]
        DB["Room SQLite (WAL 逐句实时落盘)"]
        FS["App 私有存储: M4A 录音 / 术语库 / 外部模型目录"]
    end

    S1 & S2 & S3 --> DSP
    DSP --> RING
    DSP --> MUX --> FS
    DSP --> VAD
    S4 --> VAD
    VAD --> ASR
    VAD --> SPK
    ASR --> FIX
    FIX --> MT
    FIX & MT --> ALERT
    FIX & MT & SPK --> DB
    DB --> U1 & U2 & U3 & U4
    RING --> U1
    GOV -. 线程/频率动态控制 .-> ASR & MT & SPK
```

### 2.2 线程与调度隔离原则
- **音频采集线程（`THREAD_PRIORITY_URGENT_AUDIO`）**：仅执行 PCM 读取、写入无锁 15 秒 RingBuffer、投喂 `MediaCodec` 队列与 VAD 环形队列，严禁任何锁竞争或 JNI 长耗时阻塞，确保 0 丢帧。
- **ASR 推理调度器（单线程串行 `Dispatchers.Default` 绑定中大核）**：执行 `pianissimo-da` 解码，按「定稿句优先、预览句可丢弃（conflated）」策略消费，防止队列积压。
- **MT 推理调度器（单线程串行 `llama.cpp`）**：亮屏态 4 线程性能平衡运行；息屏态或温控降级时动态切至 2 线程能效核；**双向提词（中→丹）享有最高插队优先级**，暂停当前背景会议句后优先响应用户发言。
- **IO 与落盘调度器（`Dispatchers.IO`）**：Room WAL 逐句提交、M4A 分片落盘与导出打包。

---

## 3. 双模式交互与三路音频源设计

### 3.1 启动与双模式无缝切换
1. **冷启动秒进日常模式**：
   - 若核心模型已校验就绪，冷启动直接进入**「日常聊天 / 出行模式」并自动开始麦克风收音**（目标冷启动到开始录写 ≤ 1.0 秒）。
   - 若首次安装未导入模型，直达「本地模型引导与校验页」。
2. **录音中途无损升级为会议模式**：
   - 日常界面顶部模式胶囊点击**「转为会议」**，底层 `AudioSessionEngine` **不停止、不丢音、保留同一个 `sessionId`**：
     - 立即挂载 `CAM++` 声纹模块（并对当前会话已有分段异步补齐声纹标签）；
     - 展开顶部「关键数字/日期钉选栏」并回填已识别的关键实体；
     - 激活会议级 `PARTIAL_WAKE_LOCK` 与温控/息屏长时调度策略。
3. **「新建正式会议」独立入口**：
   - 顶栏右侧提供独立入口，点击进入**会前准备页（Pre-Meeting Sheet）**：
     - 拍照/选图提取丹麦语专有名词术语表；
     - 勾选要启用的**常驻个人/团队术语库**；
     - 设置/核对本场**点名与关键词轻震列表**；
     - 查看 ColorOS 后台保活与当前电量/机身温度状态，一键开始会议。

### 3.2 界面信息架构（双模式共享“自动滚动双语字幕流”）

#### A. 日常聊天 / 出行模式
- **顶部栏（单行紧凑）**：
  - 左侧：音源切换胶囊（`麦克风` / `系统内录` / `通话免提`）+ 模式升级按钮（`转为会议`）；
  - 右侧：`户外抗噪` 开关、`新建会议` 入口、历史/设置入口。
- **主内容区（占屏 ≥ 75%）**：
  - **自动滚动双语对照气泡流**：上方丹麦语原文（实时进行中的句子以浅灰色动态预览，断句后锁定深色），下方高对比度中文译文；数字/时钟/`uge` 周数/DKK 金额（附离线人民币参考）以可点击高亮胶囊内嵌展示；低置信度吞音句带淡琥珀虚线下划线。
  - 用户向上手动翻阅历史时自动暂停吸底滚动，右下角浮现「回到底部（有 N 条新内容）」按钮。
- **底部操控 Dock**：
  - 左：**「8秒慢放救急」**按钮（支持盲操大热区，按下呼出精简慢放控制条）；
  - 中：录制/暂停主控键（带实时声波音量条与录制时长）；
  - 右：**「说丹麦语 / 大字提词」**手动触发按钮。

#### B. 长时间会议模式
- **顶部控制与辅助区**：
  - 状态条：录制时长、当前温度/功耗绿灯、声纹状态、`户外抗噪` 开关、`停止并复盘` 按钮；
  - **顶部「关键数字 / 日期钉选栏」（高约 40dp，可折叠）**：单行横向滚动胶囊，自动去重收录时间、`uge` 周数、金额、百分比与带单位大数（如 `uge 42 · 10/12周`、`120.000 kr`、`15:30`）。**单击胶囊瞬间滚动定位并高亮对应字幕气泡（可直接点句回听），长按可移除误钉条目**。
- **主内容区**：
  - **带声纹头像的自动滚动双语字幕流**：每条气泡左上角展示带颜色编码的声纹标签（`说话人 A` / `B` / `C`），**会中随时可点标签改真名**（如 `Lars`、`法务`、`我`），并同步更新该会话所有同簇气泡；
  - 命中点名/关键词的气泡左侧带高对比警示竖条。
- **底部精简条**：暂停/继续、快速补拍新幻灯片提词、快捷打书签、音频源切换（支持切入线上会议悬浮窗）。

### 3.3 三路音频源与悬浮窗工程规范
1. **唤起入口**：
   - App 内顶部音源栏一键切换；
   - **ColorOS 下拉控制中心快捷磁贴（`TileService`）**：接听丹麦语电话或看丹麦语视频时，下拉点按直接拉起对应悬浮窗。
2. **场景 ② 系统内录（`AudioPlaybackCapture`）**：
   - 通过 `MediaProjection` 申请系统内部音频捕获（`USAGE_MEDIA`、`USAGE_GAME`、`USAGE_UNKNOWN`），实时抓取视频/播客/线上会议的丹麦语音频流，搭配悬浮窗自动滚动双语字幕。
3. **场景 ③ 蜂窝通话快捷模式 + 通话录音导入**：
   - **免提悬浮字幕模式**：拉起通话悬浮窗，引导/切换免提外放，以 `VOICE_RECOGNITION` 采集通话声音；支持在设置中预录 **10 秒个人声纹**，通话中自动将用户本人发言缩灰靠右对齐，突出左侧丹麦来电方字幕；
   - **本地音频/通话录音导入**：在首页与历史页提供「导入音频转译」，通过 SAF 选择本机 `.m4a / .amr / .mp3 / .wav / .ogg`（附快捷路径提示至 OPPO 录音目录 `/Music/Recordings/Call Recordings/`），后台以多倍速离线跑完 VAD → `pianissimo-da` → 声纹聚类 → `Hy-MT3-1.8B` → 实体提取，生成可点句回听的完整复盘记录。
4. **悬浮窗（`SYSTEM_ALERT_WINDOW`）交互与焦点严格约束**：
   - **默认态**：`WindowManager.LayoutParams` 必须携带 **`FLAG_NOT_FOCUSABLE`**，绝不抢占宿主 App（视频播放器/拨号界面）的焦点、返回键和音量键。
   - **视图能力**：支持自由拖拽位置、底部手柄调节高度（紧凑 2–3 句 / 展开 5 句）、调节透明度、顶部附带最新关键数字小标签、一键切换**点击穿透锁（`FLAG_NOT_TOUCHABLE`）**（通过常驻通知或屏幕边缘微缩悬浮球解锁）、一键收折为边缘悬浮球。
   - **悬浮内嵌提词框的动态焦点切换**：日常与通话悬浮条角落常驻一个可收起的「提词」小图标；**仅当用户主动点击展开中文输入框时**，调用 `WindowManager.updateViewLayout` 临时清除 `FLAG_NOT_FOCUSABLE` 并请求软键盘弹出；生成提词卡、收起或点击外部区域关闭输入后，**立即恢复 `FLAG_NOT_FOCUSABLE`** 归还系统焦点。

---

## 4. 核心 AI 推理与丹麦语专项管线

### 4.1 `KlangAI/pianissimo-da` 自适应双态出字状态机
因 `pianissimo-da`（FastConformer-TDT）在 `sherpa-onnx` 中为高速分段离线识别架构（`OfflineRecognizer`），实时出字由 **Silero VAD + 滑动时间窗** 驱动：
1. **语音进行态（`SPEAKING`）**：
   - VAD 触发人声起点后开始累积 PCM；
   - 每经过 **~1.5 秒**，截取当前活跃句音频送 `pianissimo-da` 解码，更新当前气泡的**灰色丹麦语实时预览**；
   - **分模式长句中译补丁**：
     - *日常 / 视频 / 通话悬浮窗*：若对方连续不断气说话超过 **4.0 秒**，对当前丹麦语预览触发一次临时灰色中文译文，避免长独白干等；
     - *长时间会议*：说话中途不跑临时中译，降低 `Hy-MT3` 负载与句末 `ikke` 反转跳变。
2. **断句定稿态（`COMMIT`）**：
   - 满足以下任一条件立即切分定稿：① VAD 检测到自然停顿（默认 `500ms`，户外抗噪模式下收紧/自适应）；② 单句连续时长触及上限（日常 `6.5s` / 会议 `8.0s`，尽量在低能量谷值处切分避免拦腰切断单词）。
   - 对完整定稿音频执行最终一次 `pianissimo-da` 解码 → 写入精确 `[startMs, endMs]` 时间戳 → 执行术语模糊纠偏 + 丹麦语实体解析 → 推入 `Hy-MT3-1.8B` 流式输出正式白色中文译文 → 落盘 Room WAL。
3. **吞音低置信度检测与扩窗重译**：
   - 计算定稿段平均 Token 置信度及音字密度比（如 3 秒人声仅产出零散单字）；
   - 低于阈值时标记 `isLowConfidence = true`，气泡渲染淡琥珀虚线下划线；用户点击「重新精解」时，自动从 M4A/环形缓冲切取 **`[startMs - 2000ms, endMs + 2000ms]`** 扩窗重跑 ASR + MT，给 FastConformer-TDT 补全上下文声学线索。

### 4.2 `tencent/Hy-MT3-1.8B` 推理与术语干预设计
- **量化默认**：默认推荐 **`Q4_K_M`（~1.2GB）** 兼顾 2 小时低温与高吞吐；模型管理页允许用户切换为 **`Q8_0`（~1.9GB）** 追求极致翻译细腻度。
- **KV-Cache 系统前缀复用**：每场会话初始化一次静态 Prompt 前缀（包含翻译方向指令 + 本场激活的丹麦语专名术语表 + 领域风格约束），通过 `llama.cpp` 保留该段 KV-Cache；单句翻译仅评估新增源句 + 前 1–2 句短上下文（提供代词连贯性），单句首字延迟（TTFT）控制在 **< 150ms**。
- **双语方向复用**：
  - 听译方向：`Danish -> Simplified Chinese`（绑定术语表，要求保留原数字并输出自然口语中文）；
  - 手动提词方向：`Simplified Chinese -> Danish`（独立轻量 Slot / 临时清空会话上下文，输出自然地道、简明易读的丹麦语表达）。

### 4.3 确定性丹麦语实体解析引擎（Kotlin，`< 1ms`，零幻觉）
独立于 LLM，在 Kotlin 层直接对定稿丹麦语文本（并交叉校验中文数字）执行规则解析，强制绑定原句 Token 位置：
1. **二十进制与倒装数词**：完整解析 `halvtreds (50)`、`tres (60)`、`halvfjerds (70)`、`firs (80)`、`halvfems (90)`、`fireoghalvfems (94)`、`halvanden (1.5)`、`en kvart (0.25)` 及复合千百万数词。
2. **丹麦语时钟陷阱修正**：专门识别 `halv <N>` → `(N-1):30`（如 `halv fire` 显式标注 `03:30`）、`kvart i <N>` → `(N-1):45`、`kvart over <N>` → `N:15`、`fem i halv <N>` → `(N-1):25`，杜绝直译误会。
3. **ISO 周数（`uge`）自动日历换算**：正则与词法捕捉 `uge <1..53>`（含口语数词如 `uge toogfyrre`），利用 `java.time.temporal.WeekFields.ISO` 按当前日期智能推算最近对应的具体周一至周日区间，展示为 **`uge 42 (10/12–10/18)`**。
4. **货币与参考汇率**：捕捉 `kr / kroner / DKK / øre` 金额；在日常/出行模式下，按设置页用户手动维护的**离线固定汇率**（如默认 `1 DKK ≈ 1.05 CNY`）附带折合人民币胶囊。
5. **会议顶部钉选过滤规则**：自动过滤孤立无量纲小数字（`1–9`），仅将**日期、`uge` 周数、具体时刻、金额、百分比、≥100 或带明确单位（天/周/月/小时/人/公斤/公里等）的数值**去重推送至顶部钉选栏。

---

## 5. 关键功能闭环细节

### 5.1 「8 秒慢放救急」防串扰声学设计
- **数据源**：直接读取内存中 15 秒无锁 16kHz PCM RingBuffer 的末尾 8 秒（零磁盘寻道，点击 < 50ms 出声）。
- **变速不变调**：使用 `AudioTrack.setPlaybackParams(PlaybackParams().setSpeed(0.78f))`（或内置 Sonic DSP 兜底）实现 0.75x–0.80x 清晰慢放，同时弹出底部紧凑对照卡片，展示这 8 秒的丹麦语原文与中文译文（支持滑块在 0.65x / 0.78x / 1.0x 切换及再听一遍）。
- **防麦克风重复自录（核心细节）**：
  - 检测到已连接**蓝牙/有线耳机** → 声音直接路由至耳机播放，**前台收音与实时字幕完全不中断**；
  - **未连接耳机** → 默认走**听筒（Earpiece）贴耳低声播放**，避免外放串入麦克风；卡片上提供「切外放」按钮，一旦切至扬声器外放，立即置位 `asrInputMuted = true` 门控静音实时转写，播放完毕自动恢复收音，彻底杜绝重复识别。

### 5.2 手动「中译丹麦语大字提词」
- **触发**：日常底部按钮 / 悬浮窗提词图标手动呼出（不做自动话轮检测）。
- **输入**：系统输入法（打字/系统语音） + 自定义**离线常用快捷短语库**（支持按出行/餐饮/就医/会议分组，一键点击即出丹麦语）。
- **展示与发声**：
  - 超大字号高对比丹麦语卡片（下方保留原中文确认意思）；
  - **一键 180° 上下翻转**：方便面对面递给丹麦店员、司机或办事员直接阅读；
  - **一键离线丹麦语发音**：按需懒加载 `vits-piper-da_DK-talesyntese-medium` 合成播放（支持「耳听跟读」走听筒/耳机与「放给对方听」走外放，外放期间同样自动静音实时 ASR 门控防自录）。

### 5.3 会前拍照术语表 & 常驻术语库
- **拍照提取**：CameraX 拍摄（支持调用 Find X9 Ultra 长焦平滑变焦拍摄远处投影/白板）或从相册选图 → ML Kit Latin 离线 OCR（< 200ms）→ 规则启发式筛选专有名词（大写专名、缩略词、含 `æ/ø/å` 低频专词、产品代号、人名）展示为可多选编辑的标签页。
- **双层复用体系**：
  - **单次会议临时术语**：仅作用于本场会议；
  - **常驻个人/团队术语库**：跨会议持久保存（可按项目/分组勾选启用，每条支持「丹麦语词条 + 可选指定中文译名 + 常见近音错写别名」）。
- **双层注入落地**：
  1. ASR 输出后置保守模糊纠偏（基于 Levenshtein / 丹麦语近音规则，仅在高于严格阈值时修正专名拼写）；
  2. `Hy-MT3-1.8B` 系统前缀术语表注入（KV-Cache 复用）。

### 5.4 声纹区分、点名轻震与会后复盘导出
- **声纹策略**：会中对 `≥ 1.2s` 定稿语音提取 `CAM++` 向量做在线余弦聚类（新声纹动态分配 `说话人 A/B/C...`，可随时点击改真名）；点击结束会议后，后台利用已缓存的段落向量在 **< 0.5 秒内执行一次全局层次聚类（HAC）精修**，自动合并会中因离麦远近分裂的同一人（**严格锁定并保留用户手动改过名的段落**）。
- **点名/关键词轻震**：支持配置本人称呼（中/英/丹）及关注业务词，对实时丹麦语预览、定稿丹麦语、定稿中文做大小写无关与轻度模糊匹配；命中即触发 **OPPO 线性马达双击清脆轻震**（`VibrationEffect.createWaveform`）+ 顶部柔和提示条（息屏同样生效，设置冷却防抖 8 秒防连震）。
- **会后点句回听与音频留存**：
  - 硬件 `MediaCodec` 同步录制 **M4A (AAC-LC 32kbps 单声道，约 14MB/小时)**；会议模式与导入录音永久留存，日常模式音频默认留存 **7 天自动滚动清理（点星收藏免清理）**，文本全部永久保留。
  - 复盘页支持**点任意句子毫秒级定位播放原声**（0.75x / 1.0x / 1.25x）、按说话人筛选只看某人发言、点击顶部数字胶囊快速定位争议数据。
- **多格式导出（通过系统 `FileProvider` 分享面板）**：
  - **Markdown (`.md`)**：含会议信息、顶部关键数字/周数汇总表、带时间戳与说话人的双语对照正文；
  - **纯文本 (`.txt`)**：简洁双语纪要；
  - **双语字幕 (`.srt`)**：适配导入的丹麦语视频/音频；
  - **完整归档包 (`.zip`)**：打包 `transcript.md` + `audio.m4a` + `entities.json`。

---

## 6. 极端场景与 ColorOS 工程韧性规范

### 6.1 户外噪音与丹麦语吞音保护
- **室内/会议默认**：使用 `AudioSource.VOICE_RECOGNITION`，禁用激进系统降噪，避免丹麦语特有的喉塞音（*Stød*）与软 `d` 被当噪声截断。
- **「户外抗噪」一键模式**：针对丹麦大风、火车、咖啡馆，开启 **80Hz 高通防风滤波 + `sherpa-onnx` GTCRN 轻量神经降噪（~500KB）+ 提高 Silero VAD 语音门限**。

### 6.2 ColorOS 后台保活与崩溃无损续接
1. **标准前台服务**：`ForegroundService` 声明 `foregroundServiceType="microphone|mediaProjection"`，配合常驻实况通知（展示录制计时、最新一句中文译文、暂停/停止快捷按钮）。
2. **ColorOS 防杀体检引导**：首次开启会议模式时展示一键自检卡，检测 `PowerManager.isIgnoringBatteryOptimizations`，并引导跳转 ColorOS 电池策略设置（允许完全后台行为 + 最近任务加锁提示）。
3. **崩溃零丢数据**：每条定稿字幕即时提交 Room SQLite（WAL 模式）；M4A 编码采用定期分片刷新/可恢复容器写入（或 fMP4 / 分段安全封装），即便遭遇极端进程查杀，重启后自动弹出「发现未正常结束的会议，已找回全部已录内容」并支持合并导出。

### 6.3 息屏智能降频与三级温控降级状态机

| 运行状态 | 触发条件 | ASR 策略 | Hy-MT3 翻译策略 | 声纹 & 轻震 | 录音保底 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **L0 正常亮屏** | 亮屏且电池 `< 39°C` (`THERMAL_STATUS_NONE`) | 1.5s 灰字预览 + 断句定稿 | 4 线程性能平衡，实时流式输出 | 全开 | 100% M4A 无损 |
| **L1 息屏智能降频** | 收到 `ACTION_SCREEN_OFF`（会议模式） | 关闭 1.5s 预览，**保留断句定稿 ASR** | 降至 2 线程能效核低速队列补译；**亮屏瞬间切回全速追平** | **保留点名轻震**，声纹向量仅缓存 | 100% M4A 无损 |
| **L2 轻中度温控** | 电池 `39–43°C` 或 `LIGHT / MODERATE` | 关闭 1.5s 预览，保留断句定稿 | 限制 2–3 线程，拉大翻译队列间隔 | 保留轻震，声纹暂缓至会后重聚 | 100% M4A 无损 |
| **L3 高温保底** | 电池 `≥ 43°C` 或 `SEVERE` | 暂停实时 ASR（仅保留 VAD 切片索引） | 暂停实时翻译，通知栏提示「温控纯录保底中」 | 暂停 | **100% 无损 M4A 录音**（降温或会后一键补齐转译） |

---

## 7. 数据持久化 Schema 与离线模型目录规范

### 7.1 Room SQLite 核心表结构
- **`sessions`**：`id`, `mode (DAILY|MEETING|IMPORTED)`, `audioSource (MIC|PLAYBACK|CALL_SPEAKER|FILE)`, `title`, `createdAt`, `endedAt`, `durationMs`, `audioPath`, `isStarred`, `isRecovered`, `glossarySnapshotJson`, `pendingCatchUpCount`
- **`utterances`**：`id`, `sessionId`, `seqIndex`, `startMs`, `endMs`, `speakerClusterId`, `danishRaw`, `danishCorrected`, `chineseTranslation`, `translationState (DRAFT|PENDING|DONE|FAILED)`, `avgConfidence`, `isLowConfidence`, `isKeywordAlerted`, `embeddingBlob (FloatArray 192/256d)`
- **`speakers`**：`sessionId`, `clusterId`, `displayName`, `colorHex`, `isUserLocked`, `isSelfVoice`
- **`pinned_entities`**：`id`, `sessionId`, `utteranceId`, `entityType (WEEK_UGE|TIME|DATE|AMOUNT|PERCENT|NUMBER_UNIT)`, `rawDanish`, `normalizedDisplay`, `cnyApprox`, `isDismissed`
- **`glossary_terms`**：`id`, `groupName`, `danishTerm`, `preferredChinese`, `aliasesJson`, `isPersistent`, `enabledByDefault`
- **`quick_phrases`**：`id`, `category`, `chineseText`, `cachedDanishText`, `sortOrder`

### 7.2 外部离线模型目录约定（支持 ADB / SAF 导入）
模型统一存放于应用私有目录 `filesDir/models/`（同时支持从 `Android/data/<pkg>/files/models/` 或 SAF 所选目录一键导入并校验）：

```text
models/
├── manifest.json                         # 版本、文件列表与 SHA-256 校验清单
├── asr_pianissimo_da_int8/
│   ├── encoder.int8.onnx
│   ├── decoder.int8.onnx
│   ├── joiner.int8.onnx
│   └── tokens.txt
├── mt_hymt3_1.8b/
│   └── hy-mt3-1.8b-q4_k_m.gguf           # 支持用户放置 q8_0.gguf 在设置页切换
├── speaker_campp_int8/
│   └── wespeaker_campp_int8.onnx
└── tts_piper_da/                         # 可选（未放时提词页隐藏朗读按钮）
    ├── da_DK-talesyntese-medium.onnx
    ├── tokens.txt
    └── espeak-ng-data/
```

---

## 8. 工程模块化划分与实施路线图

### 8.1 Android 多模块项目结构（`F:\workspace\DKApp`）
```text
DKApp/
├── app/                   # Application、Navigation、Theme、QuickSettingsTile、DI(Hilt)
├── core-audio/            # AudioRecord/PlaybackCapture/RingBuffer/M4A MediaCodec/8s慢放/音频导入解码
├── core-asr/              # sherpa-onnx JNI 封装 (Silero VAD / GTCRN / pianissimo-da / CAM++ / Piper TTS)
├── core-mt/               # llama.cpp CMake & JNI 封装 (Hy-MT3-1.8B KV前缀缓存、线程与温控动态调节)
├── core-danish-nlp/       # 纯 Kotlin 丹麦语确定性实体引擎 (uge/halv时钟/二十进制/汇率) + 术语模糊纠偏
├── core-data/             # Room DB (WAL)、Repository、模型校验管理器、MD/TXT/SRT/ZIP 导出器
├── feature-session/       # 日常/会议双模式 Compose UI、自动滚动双语流、顶部钉选栏、提词卡、拍照OCR
├── feature-overlay/       # WindowManager 悬浮窗服务 (FLAG_NOT_FOCUSABLE 动态焦点、穿透锁、内嵌提词)
├── feature-review/        # 历史会话列表、会后复盘页（点句回听、声纹改名与重聚类、导出分享）
└── feature-benchmark/     # M1 真机模型跑分与并发压测页（Benchmark Lab，后续保留在设置->性能体检入口）
```

### 8.2 M1 专属交付：真机模型跑分与并发压测页（Benchmark Lab）
在进入 M2 复杂业务 UI 开发之前，优先在 OPPO Find X9 Ultra 真机上跑完真实推理与温控摸底，用实测数据反推 M2–M4 的默认线程数、量化版本选择与三级温控阈值。

#### 一、全模型单体体检（Single-Model Health & Benchmark Suite）
- **测试素材**：内置最小标准丹麦语测试套件（16kHz WAV 含数字/`uge`/连读吞音 + 丹麦语 PPT 样本图），同时支持通过 SAF 一键导入用户的真实丹麦语音频或照片进行实测。
- **一键串行实测全部 6 个模块**（每项采集加载耗时、推理耗时、Native 内存增量 `nativePss` / `VmRSS` 及真实输出文本供目测校验）：
  1. **Silero VAD**：加载耗时、流式逐帧 RTF、切分出的语音区间起止点与 Native 内存增量。
  2. **`KlangAI/pianissimo-da` INT8**：加载耗时、推理耗时与 **ASR 实时率（RTF = 解码耗时 / 音频时长）**、Native 内存增量、实际转写丹麦语文本与平均置信度。
  3. **`CAM++` 声纹**：加载耗时、单段 embedding 提取耗时、同人/异人样本余弦相似度得分与 Native 内存增量。
  4. **`tencent/Hy-MT3-1.8B` GGUF（含 Q4_K_M ↔ Q8_0 一键对比）**：加载耗时、**首字延迟（TTFT, ms）**、**生成速率（tokens/s）**、启用术语前缀 KV-Cache 复用前后的耗时对比、Native 内存增量及丹→中/中→丹实际输出；支持**一键切换 `Q4_K_M` 与 `Q8_0` 并在同屏并排对比速度、内存与译文质量**。
  5. **`Piper` 丹麦语 TTS（懒加载与卸载专项验证）**：冷加载耗时、单句合成耗时与 RTF、加载峰值内存、**主动触发卸载后的 Native 内存回落值（验证 JNI 彻底释放无泄漏）**，支持点击试听。
  6. **ML Kit Latin 离线 OCR**：初始化与识别耗时、内存增量、完整识别文本（校验 `æ/ø/å`）及启发式筛出的专有名词候选列表。

#### 二、15 分钟模拟会议并发与温控压测
- **动态核数调节面板**：在界面上实时调节 **ASR（`sherpa-onnx`）线程数（1–6 核）** 与 **`llama.cpp`（`Hy-MT3-1.8B`）线程数（1–6 核）**，并支持勾选是否叠加 `CAM++` 声纹、1.5 秒预览重解与并行 M4A 编码，方便快速找出第五代骁龙 8 至尊版上的最佳能效甜点配比。
- **循环并发引擎**：通过前台服务与 `PARTIAL_WAKE_LOCK` 驱动「**15 分钟模拟会议循环压测**」，按真实会议发言节奏持续循环灌入测试音频，完整串联 `VAD → ASR → CAM++ → Hy-MT3 → M4A编码`。
- **分钟级实时遥测与导出**：
  - 每 60 秒记录并刷新 UI：ASR 延迟（P50/P95/RTF）波动、MT 延迟（TTFT & tokens/s）波动、进程内存 PSS / Native RSS 峰值（排查 15 分钟内存爬坡）、电池温度（`BatteryManager.EXTRA_TEMPERATURE`，精确至 0.1°C）与 `PowerManager.currentThermalStatus`；
  - 压测结束（或手动提前停止）后支持一键导出 **`benchmark_<timestamp>.json`**（完整分钟级时序数据）与 **`benchmark_<timestamp>.md`**（设备/模型/线程配置、6 模型体检表、Q4 vs Q8 对比、15 分钟温升与延迟曲线摘要），通过系统分享面板导出留档。

### 8.3 分阶段研发里程碑与真机验收指标（Find X9 Ultra）

| 阶段 | 核心交付 | 真机验收门禁（KPI） |
| :--- | :--- | :--- |
| **M1：端侧推理基座与 Benchmark Lab 摸底** | `core-asr` + `core-mt` + `core-danish-nlp` + 外部模型校验导入页 + **`feature-benchmark`（全模型体检 + Q4/Q8 对比 + 15 分钟并发温控压测与报告导出）** | 6 大模型真机单体体检全部通过且无 JNI 泄漏（Piper 卸载内存正常回落）；5 秒丹麦语片段 ASR `< 300ms`（RTF < 0.06）；`Hy-MT3-1.8B Q4_K_M` 首字 `< 150ms`；15 分钟并发压测产出 JSON/MD 报告并标定出最优线程数与温控曲线；丹麦语实体单测 100%；Manifest 零 `INTERNET` 权限 |
| **M2：日常模式闭环** | 冷启动即录、双态自动滚动双语流、8 秒慢放防串扰路由、手动提词+180°翻转+Piper TTS | 冷启动到开录 `< 1.0s`；无耳机听筒慢放及切外放均 0 重复自录；双模式切换音频零断档 |
| **M3：会议模式与复盘** | 顶部数字钉选栏、CAM++ 实时+会后重聚、ML Kit 离线拍照提词+常驻库、点名轻震、点句回听与全格式导出 | 会议结束 `< 1s` 完成声纹精修；术语注入译名一致率 ≥ 95%；点击顶部胶囊与气泡毫秒级跳转回听 |
| **M4：三路音源、悬浮窗与 2 小时烤机** | `AudioPlaybackCapture` 内录、快捷磁贴、通话免提悬浮窗（动态焦点提词）、本地通话录音导入、息屏降频与三级温控 | 连续 2 小时会议录写电池温升平稳、无 OOM/ColorOS 杀后台、断电模拟重启恢复丢音 `< 5s`；悬浮窗常态不拦截系统返回键 |
