# DKApp P3 高端典雅科技感 UI 重构方案（唯一归档目录）

> **目录唯一性约束（见 [`.agents/rules/project_rules.md`](../.agents/rules/project_rules.md) 第 6.5 节）**：
> 以后所有与本 UI 重构方案相关的交互样机（HTML）、视觉规范、设计令牌表、对比评审记录与分步改造文档，**统一且仅允许存放在本项目根目录 `ui_redesign/` 文件夹内**，严禁散落到仓库根目录、各功能模块目录、桌面或其他临时位置。

---

## 1. 目录文件清单

| 文件 | 定位与说明 |
| --- | --- |
| [`dkapp_p6_dict_neon_prototype.html`](./dkapp_p6_dict_neon_prototype.html) | **P6 丹英中完整离线词典工作台、SRS 原声闪卡与拍图 OCR 框选查词交互样机**（基于 Commit `e6c0f13` 的 `core-ui` 三主题与零重启 CN/EN 体系）。零外部 CDN 与零外链图片，覆盖：① 双层超薄顶栏（`听译 \| 词典 \| 历史` + 右侧单图标 `🔍`/`⚙` + 后台收音暖点计时）与听译字幕点击短语自动吸附；② 词典工作台首页与 4 维智搜（`gik→gå` 变位、无重音 `smorrebrod`、CJK `三明治` 双向召回、`lufthavnsbus`/`laktosefri` 复合词与词缀拆解、未导入 `.db/.db.gz` 引导）；③ 词条百科详情（`en` 冷钛青/`et` 暖琥珀双色徽章、COR 变位矩阵、双速发音+听筒防回录微提示、`Hy-MT3` 译例句缓存）；④ SRS 3D 翻转闪卡（原声切片 vs Piper 对比 + Again/Hard/Good）与生词本导出/术语同步；⑤ 餐厅黑板 & 超市过敏原 OCR 框选与整行放大词块条；⑥ `ACTION_PROCESS_TEXT` 全局划词透明窗。 |
| [`dkapp_p6_dict_opus_prototype.html`](./dkapp_p6_dict_opus_prototype.html) | **P6 离线丹英中词典工作台样机（opus 版 · B&O 声学仪器克制感 × 丹麦经典红词典编辑排版；基线 `e6c0f13`）**。含 5 大视图（`Live 协同`、`词典工作台`、`闪卡 & 生词本`、`OCR & 全局划词`、`工程落地`）与 4 组压力测试开关（三套主题、CN/EN、1.0×/1.15×/1.3× 字号、后台录音 `● 02:18`），支持 URL Hash 直达任意状态；与同需求并行产出的 `neon` 版并存，待用户择一。 |
| [`dkapp_p3_full_prototype.html`](./dkapp_p3_full_prototype.html) | **最新 P3 全场景高保真交互样机**（基于 `0bee6cd` 代码与真机截图），完整覆盖「日常/会议统一主舞台」「原生悬浮窗展开卡」「原生悬浮窗 4 行穿透条」「会后复盘（Hy-MT3-7B 精校流光进度 + 7B/1.8B 对照 + 白板原图图廊）」「设置（5 秒本人声纹声波卡）」，支持 3 套视觉气质一键切换与 OPPO Find X9 Ultra 大字号模拟测试。 |
| [`dkapp_ui_preview.html`](./dkapp_ui_preview.html) | **初版三主题与底部流光按钮对比预览台**，聚焦日常双语听译页与大字提词页对比，以及底部主控流光渐变按钮三态动效打样。 |
| [`dkapp_p4_ui_refresh.html`](./dkapp_p4_ui_refresh.html) | **P4 声学仪器级 UI 焕新方案（B&O 精密声学 + 编辑式双语排版）**。基于 `0bee6cd` 代码审阅与 `verification_screenshots/p3_*.png`，含主听译（单行顶栏 + ⋯ 控制抽屉 + 三语方向面板 + 丝光主键三态 + 8″ 慢放 / 随语种变化的大字提词入口）、复盘（7B 精校 / 1.8B 初译双层 + 白板胶片条）、5 秒声纹环、原生悬浮窗（统一底色 / TT 面板 / 同语去重 / 穿透字幕居中继承卡片 Y）与「工程落地」页（file:line 审阅发现、零分配 SilkOrb 代码、验收清单）；支持冷钛 / 暖金切换与 1.0/1.15/1.3× 系统字号模拟。 |
| [`concept_v1_silk_orb_themes.html`](./concept_v1_silk_orb_themes.html) | P4 早期概念稿，包含丝光主键「静默呼吸 / 收音流动 / 按压回弹」与暗金曜石、北极冷钛、深海微光三色温打样，作为方案演进记录。 |
| [`README.md`](./README.md) | 本方案总纲、文件索引、5 大真机截图痛点根因与零内存膨胀性能红线说明。 |

---

## 2. 三套视觉气质方向（跨栈共享同一套色板与曲率）

1. **北欧曜石极光黑（Obsidian Aurora）**：极深曜石底色（`#07090E`）搭配极光青绿（`#2DD4BF`）与冰川蓝（`#38BDF8`）1.5dp 流光描边，兼顾 OLED 夜间/会议室专注与低视觉干扰。
2. **深空钛金冷灰（Titanium Slate）**：阳极石墨（`#111214`）与拉丝钛面（`#1F2126`）搭配香槟钛金（`#E2C290`），商务会谈沉稳内敛。
3. **昼夜自适应流体极简（Fluid Alabaster / Fluid Midnight）**：日间白瓷画布（`#F5F7FB`）配流体钴蓝（`#2563EB`），夜间自动转为深峡湾蓝（`#0A0F1C`）配冰蓝流光（`#60A5FA`）。

---

## 3. 真机截图 5 大痛点根因与改造目标

| 痛点 | 现网代码根因 | 重构目标与涉及文件 |
| --- | --- | --- |
| **① 顶栏 9 胶囊拥挤折行** | `DailySessionScreen.kt` `DailyTopBar` 将「麦克风·日常、语言对、悬浮窗、转为会议、抗噪、星标、结束、历史、设置」全部平铺在 `FlowRow`，在 Find X9 Ultra 大字号下挤成两排。 | 精简为**单行 4 元主顶栏**（音源/模式胶囊、三语胶囊、浮窗直达、收敛抽屉），抗噪/星标/转为会议/历史/设置/结束收拢进精致抽屉，大字号下零截断（[`DailySessionScreen.kt`](../feature-session/src/main/kotlin/com/dkapp/session/DailySessionScreen.kt)）。 |
| **② 底部暂停钮红底紫字低对比** | `DailyBottomDock` 中央按钮仅设 `containerColor = Color(0xFFDC2626)` 而未同步覆盖高对比 `contentColor`，导致文字承袭默认深色产生低对比度。 | 升级为三态流光渐变主按钮：**待机微呼吸**、**收音流光态**、**暂停高对比清晰态**（深酒红玻璃 + 纯白文字满足 WCAG AA/AAA），配套待机/收音/按压回弹弹簧动效（[`DailySessionScreen.kt`](../feature-session/src/main/kotlin/com/dkapp/session/DailySessionScreen.kt)）。 |
| **③ 提词按钮三语未全链路联动** | `DailyBottomDock` 右下角按钮在部分组合或未同步目标语时仍倾向展示固定文案，未完整覆盖丹/英/中英双向提词场景。 | 严格跟随当前三语路由动态切换文案（「说丹麦语」「说英语」「双向提词」）（[`DailySessionScreen.kt`](../feature-session/src/main/kotlin/com/dkapp/session/DailySessionScreen.kt)）。 |
| **④ 悬浮窗 `SAME_LANG` 同语重复两行** | `OverlayStreamFormatter.kt` `buildExpandedContent` 对 `line.isSameLang` 生成 `"[同语] ${line.sourceText}"`，导致原文区与译文区同时出现同一句话。 | 改为单行干净呈现稳态原文，配极微弱「同语」角标，避免双倍占位（[`OverlayStreamFormatter.kt`](../feature-overlay/src/main/kotlin/com/dkapp/overlay/OverlayStreamFormatter.kt)、[`OverlaySubtitleService.kt`](../feature-overlay/src/main/kotlin/com/dkapp/overlay/OverlaySubtitleService.kt)）。 |
| **⑤ 4 行穿透条贴死屏幕左上角** | `OverlaySubtitleService.kt` `buildMinimalStripWindow` 将 `minimalLp.y` 写死为 `getStatusBarHeight() + dp(8)`，且 `RowPillTextView.kt` 使用 `paddingLeft` 左对齐绘制。 | 切换至穿透态时继承展开卡拖拽后的垂直高度（`expandedLp.y`），并在 `RowPillTextView` 水平居中绘制紧贴字宽的圆角胶囊（[`OverlaySubtitleService.kt`](../feature-overlay/src/main/kotlin/com/dkapp/overlay/OverlaySubtitleService.kt)、[`RowPillTextView.kt`](../feature-overlay/src/main/kotlin/com/dkapp/overlay/RowPillTextView.kt)）。 |

---

## 4. 全场景覆盖与零内存膨胀红线

- **覆盖场景**：日常/会议统一主舞台（三语胶囊、三路音源、冻结数字/时钟/周数胶囊、白字稳定前缀+灰字尾段、底部流光三键）、纯原生 `:feature-overlay` 展开控制卡与 4 行穿透条、会后复盘页（[`SessionReviewScreen.kt`](../feature-review/src/main/kotlin/com/dkapp/review/SessionReviewScreen.kt)：`Hy-MT3-7B` 精校流光进度 + `[7B精校 / 1.8B初译]` 对照 + 白板原图缩略图廊）、设置页（[`SettingsAndOnboardingScreens.kt`](../feature-session/src/main/kotlin/com/dkapp/session/SettingsAndOnboardingScreens.kt)：5 秒本人声纹录入声波卡）。
- **零内存膨胀与零破坏红线**：
  1. 严禁触碰已通过 40 项单测的底层 JNI（`:core-mt`）、ASR 互斥（`:core-asr`）、音频路由与动态 FGS 时序（`:core-audio` / `AudioSessionService`）及 Room v2 Schema（`:core-data`）。
  2. `:feature-overlay` 保持零 Compose 依赖与零 `RenderEffect` 模糊。
  3. 严禁引入 Lottie 与位图纹理；Compose 渐变流光按钮必须使用 `Modifier.drawWithCache`（复用单一 `Shader` + `Matrix` 变换）或 Android 13+ AGSL `RuntimeShader` 在 Draw 阶段零分配实现（`Recomposition = 0`），且在 `isScreenOff == true` 或后台态自动挂起全部无限动画协程。

---

## P4 焕新方案补充（2026-12-07）

### 1. 审阅发现摘要（基于 `commit 0bee6cd`）

- `DailySessionScreen.kt:97`：根节点收集整颗 `uiState`，`waveformRms` 每帧、`elapsedMs` 每 250ms 更新，导致整页重组。
- `DailySessionScreen.kt:426-549`：`FlowRow` 9 胶囊 + 固定 `height(30.dp)`，大字号折两行。
- `DailySessionScreen.kt:1184-1263`：底栏固定 `54.dp` + 纯色大块按钮。
- `DailySessionScreen.kt:944-949`、`SessionReviewScreen.kt:1107-1111`：实体胶囊 6 种饱和色。
- `MainActivity.kt:111`：使用默认 `darkColorScheme()`。
- `OverlayStreamFormatter.kt:157-163`：`SAME_LANG` 同语上下重复两行。
- `RowPillTextView.kt:197` 穿透条贴左绘制，`OverlaySubtitleService.kt:731` 固定 Y 为状态栏 + `8.dp`。
- `OverlaySubtitleService.kt:1113`：TT 面板选中项为纯白实底黑字。
- `DailySessionCoordinator.kt:152`：`isScreenOff` 已在状态中维护，但 UI 动画未使用。

### 2. 待用户确认 3 项决策

1. **「结束本场」移入 ⋯ 抽屉**：改为底部低饱和暖色按钮，防止误触，但停止需多点一次。
2. **拉丁衬线字体**：使用系统自带 `Noto Serif`（零 APK 增量），还是打包自定义字体（约 300KB）。
3. **Coordinator 状态暴露**：是否允许 Coordinator 额外暴露 `rms: StateFlow<Float>`（仅 UI 暴露层，不碰音频逻辑），还是坚持纯 UI 侧切片。

### 3. 落地验收清单

- APK 体积 `< 60 MB`，40+ 项单测全绿并新增同语去重单测，Merged Manifest 保持零 `INTERNET` / `ACCESS_NETWORK_STATE`。
- 开启 `font_scale = 1.3` 在 OPPO Find X9 Ultra（`1440×3168`）逐屏截屏落盘 `verification_screenshots/` 读图验收。
- 计划截图清单：`p4_main_idle`、`p4_main_listening`、`p4_main_font130`、`p4_drawer`、`p4_lang_sheet`、`p4_review_refined`、`p4_settings_voiceprint`、`p4_overlay_card`、`p4_overlay_tt`、`p4_overlay_strip_centered`、`p4_overlay_samelang`。

### 4. 验证截图索引

- 真机验证截图按规则 6.2 仅落盘根目录 [`verification_screenshots/`](../verification_screenshots/README.md)（`p4_` 前缀），已在 OPPO Find X9 Ultra (`3B1647011PA00000`) 逐张截屏并调用 `read_file` 读图核验：
  - [p4_main_listening.png](../verification_screenshots/p4_main_listening.png)：主舞台聆听态（单行 4 元顶栏 + 编辑式 Serif/Sans 字幕流 + 零分配 `SilkOrb` 声波球心）
  - [p4_main_paused.png](../verification_screenshots/p4_main_paused.png)：主舞台暂停态（暖金双竖线 `||` + 计时旁「结束本场」低饱和胶囊）
  - [p4_main_font130.png](../verification_screenshots/p4_main_font130.png)：`font_scale = 1.3` 系统大字号验证（顶栏严守单行、底栏无裁切，测后已恢复 `1.0`）
  - [p4_drawer.png](../verification_screenshots/p4_drawer.png)：`⋯` 控制抽屉（三路音源分段切换器、本场开关、前往导航与底部「结束本场」）
  - [p4_lang_sheet.png](../verification_screenshots/p4_lang_sheet.png)：三语听译方向底抽屉（严格绑定 `SpokenLanguage` 枚举与同语跳过逻辑）
  - [p4_settings_voiceprint.png](../verification_screenshots/p4_settings_voiceprint.png)：设置页 3 主题切换芯片 + 72 刻线零分配 `VoiceprintCalibrationRing`
  - [p4_review_progress.png](../verification_screenshots/p4_review_progress.png)：复盘页 `Hy-MT3-7B` 离线精校流光进度条
  - [p4_review_refined.png](../verification_screenshots/p4_review_refined.png)：复盘页 `[7B 精校 / 1.8B 初译]` 双层对照 + 自适应倍速分段胶囊 (`0.75× / 1.0× / 1.25×`)
  - [p4_overlay_card.png](../verification_screenshots/p4_overlay_card.png)：原生 `:feature-overlay` 展开操控卡（暗色 Token 底色、`Activities: 0`、`ViewRootImpl: 3`）
  - [p4_overlay_tt.png](../verification_screenshots/p4_overlay_tt.png)：悬浮窗 TT 内联设置（半透明选中态、自定义细滑块与三音源切换）
  - [p4_overlay_strip_centered.png](../verification_screenshots/p4_overlay_strip_centered.png)：4 行穿透条（垂直拖拽继承 `expandedLp.y = 488` + `RowPillTextView` 水平居中紧贴胶囊 + `NOT_FOCUSABLE | NOT_TOUCHABLE`）

> **浏览说明**：`dkapp_p6_dict_neon_prototype.html` 为 100% 离线自包含单文件 HTML（零 CDN、零外链图片/字体），任意浏览器或离线环境均可完整渲染；早期样机及 `dkapp_p6_dict_opus_prototype.html` 外框布局依赖 Tailwind CDN，手机原型内部样式均为自带 CSS，不受离线影响。

---

## P6 词典工作台样机补充（2026-12-08 · opus 版）

- **视图清单（5 页）**：`Live 协同`（双层超薄顶栏 + 字幕点词短语吸附 + Spotlight）、`词典工作台`（首页 5 实战场景 / T0–T5 多级召回 / COR 变位详情 / `.db.gz` 流式导入态 + `历史` 分段）、`闪卡 & 生词本`（3D 弹簧翻转 + 原声 M4A 切片 vs Piper `1.0×/0.72×` 互斥对比）、`OCR & 全局划词`（菜单/配料单归一化框选 + 放大单行词块轨道 + `ACTION_PROCESS_TEXT` 透明速查卡）、`工程落地`（模块映射表与 4 段 Compose 零分配源码）。
- **共性 `en` / 中性 `et` 徽章三主题色值**：
  - 北极冷钛（`#050607`）：`en #8FB8C8` / `et #D2A06A`
  - 曜石暖金（`#060504`）：`en #96BAC4` / `et #D6A468`
  - 户外日光（`#F5F7FB`）：`en #0E6E85`（~5.8:1）/ `et #9A5B12`（~5.5:1），`inkMuted 0.64 α`（~5.2:1 ≥ 4.5:1）
- **T0–T5 演示词**：`T0` (`i stedet for` / `forsinket`)、`T1` (`mødtes→mødes` / `gik→gå` / `Øresundsbroen`)、`T2` (`smorrebrod`)、`T3` (`smoerrebroed`)、`T4` (`三明治` / `火车`)、`T5` (`lufthavnsbus` / `uafhængighed`)。
- **`Hy-MT3` 边界与悬浮窗红线**：严格限定 ① 原版例句/英文原义中译缓存、② 结合原句语境词义直译、③ 整句兜底（官方中文指令模板），严禁开放式聊天造句；`:feature-overlay` 保持零改动。
- **自检结果**：`node --check` 语法检查通过（exit 0）；Edge headless 9 组哈希状态截图并经 `read_file` 逐张读图核验通过（含 `1.3×` 英文紧凑顶栏降级、`en` 界面无中文 UI 残留、闪卡背面无镜像、OCR 行框对齐）。
- **待用户确认决策**：SRS 复习间隔——`dkapp_p6_dict_opus_prototype.html` 按交互需求展示 **`重记 10m / 模糊 1d / 掌握 4d`**，而 `p6_dictionary_plan.md` 第 1 节记录为 **`1 / 3 / 7 / 21 天`**，需在编码 `:core-dictionary` SRS 调度器前统一口径。
