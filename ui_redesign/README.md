# DKApp P3 高端典雅科技感 UI 重构方案（唯一归档目录）

> **目录唯一性约束（见 [`.agents/rules/project_rules.md`](../.agents/rules/project_rules.md) 第 6.5 节）**：
> 以后所有与本 UI 重构方案相关的交互样机（HTML）、视觉规范、设计令牌表、对比评审记录与分步改造文档，**统一且仅允许存放在本项目根目录 `ui_redesign/` 文件夹内**，严禁散落到仓库根目录、各功能模块目录、桌面或其他临时位置。

---

## 1. 目录文件清单

| 文件 | 定位与说明 |
| --- | --- |
| [`dkapp_p3_full_prototype.html`](./dkapp_p3_full_prototype.html) | **最新 P3 全场景高保真交互样机**（基于 `0bee6cd` 代码与真机截图），完整覆盖「日常/会议统一主舞台」「原生悬浮窗展开卡」「原生悬浮窗 4 行穿透条」「会后复盘（Hy-MT3-7B 精校流光进度 + 7B/1.8B 对照 + 白板原图图廊）」「设置（5 秒本人声纹声波卡）」，支持 3 套视觉气质一键切换与 OPPO Find X9 Ultra 大字号模拟测试。 |
| [`dkapp_ui_preview.html`](./dkapp_ui_preview.html) | **初版三主题与底部流光按钮对比预览台**，聚焦日常双语听译页与大字提词页对比，以及底部主控流光渐变按钮三态动效打样。 |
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
