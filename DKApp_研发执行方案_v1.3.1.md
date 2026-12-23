# DKApp 研发执行方案 v1.3.1（提交原项目组评审）

> **评审状态**　v1.3.1 在 v1.3 基础上修订，保留此前各版本。以下分批安排已确认，本次仅保存文档，尚未授权实施。历史版本仅作追溯。

## v1.3.1 修订决定

### 已确认的下放范围与暂停点

| 批次 | 获授权后可执行的工作 | 结束条件 |
|---|---|---|
| 第一批 | 阶段 0 至阶段 3，含双机双档旧版短测、15 分钟压测基线和隔离环境中的迁移验证。保留双机正式安装和真实用户数据库，不在目标设备上升级正式应用。 | **阶段 3 完成后必须暂停交审。** 提交第十一章证据和未决项，即使全部通过也不得自动进入 4A。 |
| 第二批 | 交审通过且另获明确放行后，按 4A 完成双机升级与回归，按 5A 签收候选稳定版。 | 报告标明 120 分钟真实会议尚未验收。 |
| 后续单独安排 | 待定三确认并另行安排后，开展 4B，满足全部条件后再签收 5B。 | 四组长会均须通过。5B 前不得宣称长会问题已解决。 |

维持 v1.3 分阶段比较。3.5 GB 与 Q4_K_M 首字 150 ms 按原规格单列，允许退化幅度仍待确认。阶段 0 至 5A 均不要求补跑旧版或修复版 120 分钟会议，也不要求预先验证长会独立复现环境。数据保护与短测基线要求见 §5.3。

### 第 2.2 节八项决策

| 编号 | 本版决定 |
|---|---|
| Q1 | 批准仅供测试的 room-testing:2.8.5 和 androidx.test:runner 依赖，均限 androidTestImplementation。先在现有 v4 代码导出并保存 v4 结构，再修改至 v5 并导出 v5。设备迁移测试配置 androidTestImplementation、测试运行器及 schema 资源，保留现有本地 SQLite 测试，并使用历史数据库副本验证数据完整性。 |
| Q2 | 实施获明确授权后使用独立分支 codex/p8-stabilize。执行者实施，方案负责人审核，独立评审关键修复。确保未跟踪方案、研究报告和本地模型在工作目录中可访问。 |
| Q3 | 按现行 SPEC 将 LIGHT 和 MODERATE 均纳入 L2。先取得双机对照，再讨论调整。 |
| Q4 | OCR 投影以已有 Q8_0 为基线，BF16 留作对照和恢复资产。双机实际安装和加载版本待核对。 |
| Q5 | 原文未指定时段时接受 4:30、04:30、四点半、4点30分，拒绝擅加凌晨、早上、上午、下午或晚上。原文明确时段时验证该时段得到保留。时间格式的受控消融继续保留。 |
| Q6 | DK-V4-04 的录音相关部分纳入本轮，保护未结束及恢复中的会话，文件删除失败时保留路径，核验删除与恢复的竞争。钉选及单词本事务可延后。 |
| Q7 | G10 与端侧稳定性回归并行。G10 未过可签收明确标注数字质量未验收的 5A，但新版数字质量成绩和 5B 完整交付必须等 G10 通过。 |
| Q8 | 实施获授权后逐条核实并纠正 PROJECT_MEMORY.md，保留此前未提交改动。第三章 E10 的“中”是修复成本，并非风险等级冲突。 |

### 已确认的丹麦语识别性能

丹麦语指定 5 秒样本保留原验收要求，识别耗时严格小于 300 ms 且 RTF 小于 0.06。这是本轮验收要求。该要求同时列于第 13.1 节。
## 需项目组共同确认的三类事项（均未决定）

| 编号 | 共同确认内容 | 评审所需依据与影响 |
|---|---|---|
| 待定一 | 丹麦语指定 5 秒样本及重复测试判定 | 确认样本来源、精确起止采样点、校验值、线程数、冷暖状态、计时范围、重复次数和汇总判定方法。可讨论选用独立样本或从已有录音确定完整语段。性能双门槛不变。未确认前不能用历史音频签收。 |
| 待定二 | 待定指标的签收阶段、阈值及判定方法 | 逐项审议 §13.4，依据旧版配对数据、测量波动和人工复核结果确定。未决定前不得自行豁免或判定达标。 |
| 待定三 | 120 分钟会议计时、现场验证及旧版对照 | 共同确认旧版基线取得方式、同机同档可比性、缺失时的处理与判定规则。 确认按会话经过时间或有效录音时长计时、合法暂停与授权失效的扣时和补时、故障注入是否另场、现场抽检时长及双机双档覆盖方式、抽检失败对 5B 的影响。回放与现场证据分开，未确认前不得签收 4B。 |

共同确认记录应列明适用设备、档位、测试版本、判定规则、依据和确认日期，随 A01、A07 留存。三类事项之外的既定要求继续有效。

### 阶段依赖和两级签收

阶段 1A 的可恢复音频区间和阶段 1C 的逐段语言归属均是阶段 2 完整高温纯录的前置条件，流程图须同时理解为 S1A → S2 和 S1C → S2。

G10 未通过时允许执行端侧稳定性回归。5A 可以附带未完成状态的 A04，并醒目标注数字质量及 120 分钟真实会议未验收。A08 在记忆回写尚未执行时记录状态。5B 必须通过 G10、补齐数字成绩与适用交付物，并通过四组 120 分钟会议验收。

### 数据安全和录音时间预算

自动清理排除未结束、待恢复和恢复中的会话。文件删除失败时不得清空数据库录音路径。文件操作和数据库更新中断后须能够追踪、重试并恢复，须测试删除与恢复竞争。

采集到异常重启后可解码恢复的完整窗口必须严格小于 5 秒，计入采集队列、编码、分段封装及持久化确认。现有 512 帧、每帧 512 采样点、16 kHz 的队列理论容量为 16.384 秒。2 秒分段只是待验证参数，不能单凭其宣称达标。

### 资产身份

本地 Q8_0 投影文件大小为 115,923,904 字节，SHA-256 为 `5bb1667416f8e8dd7d32cd07fa3b63c055cf66765f1aaca767e907477f3274f0`。BF16 文件大小为 207,346,624 字节，SHA-256 为 `634d6bc95781ebf4a3f06570a59859fa5082d488db540fd474bc6b4061aec90e`。

阶段 0 补充 CAM++、X-ASR、SenseVoice、Piper 及实际使用的 GTCRN 的路径、版本、字节数和校验值。本地存在字节数相同但校验值不同的 P11 文件，须核实实际加载路径与每件文件的校验值。设备现有模型不得因清单整理而自动删除，选模存在歧义时停止签收并修复选模规则。

### 语言与原生推理

逐条检查九处预处理入口。普通翻译入口集中处理，SessionRefiner 使用 translateWithRawPrompt，须在构造提示词前仅处理当前源句一次。背景、术语及界面原文保持原样。

JNI 字符安全覆盖流式输出及完整译文。回调异常须保留并传播或明确报告，不能清除异常后当作成功。验证四字节字符、回调抛错、前缀失效后重试及失败结果不被写入。

### 勘误与证据

七份 nc_17 原始预测文件的校验值均匹配。原始输入 0/7 输出“凌晨”，预处理后 7/7 输出“凌晨”。原始输入另有三份擅加“下午”，两份小时错误。该结果不证明前导零是唯一原因，时间格式消融须固定模型、模板和解码条件。

第三章 E3 记录 IQ4_NL 在中→丹改善最明显，其他测试集有升有降。E10 记录修复成本与风险等级的不同含义。九份 Markdown 校验值不一致的具体原因待核实，不归因于 Jupytext。

### 性能门槛与测试耗时

原 SPEC 的内存和 Q4 首字目标继续记录。5A 的同机同档比较是分阶段验收提案，不能据此宣称满足原规格。首字延迟、内存增长、真实会议准确率、严重错误及积压的允许退化幅度待确认。各阶段分别先固定对应的旧版同机同档样本及冷暖条件，按来源配对并测量波动，在查看修复版正式结果之前确认可接受范围。缺阈值不得标记达标。

本地授权会议回放可用于同源质量和持续运行对照。麦克风现场采集、真实声学环境及多人距离变化须另行现场验证。以下仅为后续 4B 排期估计。双机双档仅测修复版的并行理论最短时间约 4 小时。若缺旧版四组完整基线，新旧对照理论最短约 8 小时，降温、故障注入和现场测试另计。

---

> [!NOTE]
> **文档状态**：v1.3.1 评审稿，尚未批准实施  
> **适用仓库**：`F:\workspace\DKApp`  
> **代码基线**：分支 `codex/projectplan` · `HEAD 2e0a93e21ec6dce6eb2d87e636317deb915fa4c9`  
> **子模块索引**　third_party/llama.cpp@7258196bf3df9cd7d78e8a00111f5412cf8c55da。审查时子模块状态带负号，目录实际 HEAD 与索引一致，构建前按 §5.1 复核。  
> **模型基线**：P8（`Hy-MT3-1.8B-DKApp`）+ P11（`pianissimo-da` INT8）+ P14 词库三件套 + P17 OCR 辅库 + M1 双专名库  
> **修订底稿**　[完整 v1.3](DKApp_研发执行方案_v1.3.md) · [v1.2](DKApp_研发执行方案_v1.2.md) · [v1.1](DKApp_研发执行方案_v1.1.md) · [v1.0](DKApp_研发执行方案_v1.0.md)  
> **研究与审计依据**：[DKApp_Research_20261218.pdf](file:///F:/workspace/DKApp/DKApp_Research_20261218.pdf)、[DKApp_14_Papers.pdf](file:///F:/workspace/DKApp/DKApp_14_Papers.pdf)、[FINDINGS.md](file:///D:/workspace/DKApp_code_review/03_findings/FINDINGS.md)、[SPEC.md](file:///F:/workspace/DKApp/SPEC.md)、[PROJECT_MEMORY.md](file:///F:/workspace/DKApp/PROJECT_MEMORY.md) 及 2026-12-19 源码零信任复核

### 证据与决策标记约定

| 标记 | 含义 |
|---|---|
| 「用户已拍板」 | D01–D08 为已确认的原方案决策，Q1–Q8 为本轮用户采纳的审查建议。D10、D12、D13 按文首决定执行，D09、D11 送项目组复核 |
| 「待讨论确认」 | 留待本轮跨方讨论或最终签发前拍板，执行者不得擅自决定 |
| 「已验证事实」 | 已由仓库源码、原始输出、校验值或原始预测文件直接证实 |
| 「研究建议」 | 源自研究报告或审计的技术方案，效果须由测试验证 |
| 「待验证假设」 | 尚无充分实测证据，须由受控实验确认 |

---

## 一、v1.0 至 v1.3.1 核心修订摘要

| 序号 | 修订类别 | v1.0 原状 | v1.3.1 修订 | 依据 |
|---|---|---|---|---|
| C01 | 补齐高危漏项 | 仅覆盖录音、语言、评分器、温控；漏掉离线 TTS、JNI/KV、字幕漂移等 | 新增 **阶段 1B**，纳入英语 TTS 离线防泄漏、`llama_jni`/KV 失步、SAF 路径穿越、词库并发、长会 `O(n²)`、语义搜索缓存碰撞、清单/推机脚本统一；在 **阶段 1A** 补入静音期字幕漂移与 M4A 编码器无超时自旋 | D09 · 主报告 §4.4–4.6 |
| C02 | 丹麦语规则口径 | 未列全 9 处重复调用；漏 `i nitten 183`、`U+00A0`、`uge` 年份/小数；`hundrede og en halv` 未分层 | 列全 9 处 `normalizeClockTrapsForMt` 重复入口；明确 Kotlin `IGNORE_CASE` 已支持 Unicode、`U+00A0` 才是跨端差异；拆分实体解析器（`100.5`）与 MT 预处理（保留原串）职责 | 源码复核 · 主报告 §4.1 |
| C03 | 分轨性能门禁 | §11.1 将 `≤3.5 GB` 与 `Q4_K_M <150 ms` 设为硬门槛（与不换 P8/P11 现实冲突） | 改为 **分轨卡门禁**：`3.5 GB`（不含独占 7B）与 `150 ms` 保留为 SPEC 长期目标记录；分阶段记录原规格与同机同档比较，允许退化幅度待确认，5B 验证两小时无持续爬坡及无 OOM | D10 · 历史实测 |
| C04 | 唯一资产清单 | 未明确是否含 P14/P17/M1；未处理两份推机脚本锁旧 P6/P7 与 `manifest.json` 630 MB 旧项 | 锁定 **完整现役套**（P8 + P11 + P14 三件套 + P17 `dk_ocr_aux.db` + M1 `core` + `off_aux`）64 位十六进制 SHA-256；要求统一清单/脚本并淘汰 P6/P7 旧锁 | D11 · 磁盘实算 |
| C05 | 验收阶段拆分 | 阶段 4 捆绑要求 R1–R4 全跑 4×120 分钟（8 小时）真实会议 | 拆为 **阶段 4A**（本轮可执行：短测 + 异常恢复 + 15 分钟压测 + 安装/视觉）与 **阶段 4B**（R1–R4 120 分钟真实会议，标为**暂未验收**），对应两级签收（5A/5B） | D12 |
| C06 | 评分器独立签收 | 数字自检曾阻断双机回归 | 1D 并行，G10 阻断新版数字成绩与 5B，5A 例外见 §13.3 | Q7 |
| C07 | Room 迁移与测试 | 历史结构与测试配置未列全 | 已批准仅测试用 androidTestImplementation 的 androidx.room:room-testing:2.8.5 和 androidx.test:runner，按 §6.5 先导出 v4 再导出 v5 | Q1 |
| C08 | 勘误与格式修复 | 未附旧记忆勘误；存在多处残留反引号（如 `4.2–4.4`） | 新增 **第三章（旧记忆与文档勘误表）** 与 **第十四章（延后项总表）**；修复全部 Markdown 链接与反引号格式 | 源码 + 原始预测复核 |

---

## 二、研发目标、已锁定决策与待讨论项

本轮目标是在**维持 P8 翻译模型与 P11 丹麦语语音识别底座不变**的前提下，先彻底解决 DKApp 在 OPPO Find X9 Ultra 与 Xiaomi Pad 7S Pro 12.5 上的**录音可靠性、离线合规、底层推理安全、长会稳定性、语言处理正确性、资产一致性与数字评测可信度**，产出可独立复核的候选稳定版，并为后续执行的 120 分钟真实会议验收保存现有材料并登记缺口。

### 2.1 决策与方案要求（D01–D08、D10、D12、D13 已确认，D09、D11 待项目组复核）

| 编号 | 决策 | 执行要求 |
|---|---|---|
| D01 | 保留 P8 | 作为现役翻译模型、质量对照和恢复资产 |
| D02 | 暂停 P19.3 v4 晋级 | 不训练、不导出、不部署、不解封新盲集 |
| D03 | 优先保障录音 | 实时计算能力不足时，优先保存原始录音和待处理内容 |
| D04 | 同一会议允许切换语言 | 保持同一会话，每个片段独立保存语言归属 |
| D05 | 内录授权失效后暂停 | 明确提示用户选择音源，禁止自动切换麦克风 |
| D06 | 双机双档验收 | 手机（OPPO）和平板（Pad）分别验收 `Q8_0`、`Q4_K_M`（R1–R4） |
| D07 | 评分器先行 | 数字评分器通过自检后，才能使用新版成绩进行质量判定 |
| D08 | 真实会议独立验收 | 中英文短句、丹麦语固定样本、会议长句分别评测 |
| D09 | 补齐高危漏项 + 清单清理 | 按本版阶段 1A/1B/1C 补齐主报告查出的高危漏项并统一资产清单与推机脚本；其余低危项与 D2–D4 离线脚本登记延后（见第十四章） |
| D10 | 性能门禁分轨判定 | `SPEC` 的 `≤3.5 GB`（不含独占 7B）与 `Q4_K_M <150 ms` 保留作长期目标记录；分阶段记录原规格及同机同档结果，允许退化幅度待确认，5B 验证持续运行无持续内存爬坡及无 OOM |
| D11 | 锁定完整现役资产套 | 统一锁定并部署 `P8 + P11 + P14 词库三件套 + P17 dk_ocr_aux.db + M1 双专名库（core + off_aux）`；淘汰旧 P6/P7 锁；7B 仅测独占互斥与逐段语向；UI 暂不新增 `IQ4_NL` 选项 |
| D12 | 长会验收后置标注 | 保留 R1–R4 完整 120 分钟真实会议规范，明确标为「**暂未验收**」；旧版长会数据缺失不阻断升级、4A 或 5A，按 §5.3 登记，4B 完成前标注未验收 |
| D13 | 先出方案、暂停改动 | 本次仅保存 v1.3.1 评审稿；在讨论确认并获明确授权前，不改代码、不改分支、不改记忆文档、不触碰设备 |

### 2.2 修订决定

详见文首“v1.3.1 修订决定”。Q1–Q8 已按本轮审查意见修订，提交原项目组评审。

### 2.3 本轮明确排除的工作

- P19.3 v4 晋级、导出、部署或解封任何新盲测集（`p16_wild_real_150` 等）。
- P19.4 训练、新一轮模型微调、新翻译底座或新 ASR 底座替换。
- 动态 LoRA、复杂量化（含 `IQ4_NL` UI 开关与 `IQ4_NL` 上机验收）及新训练算法研究。
- D2–D4 离线训练/评测脚本修复（主报告 §4.2 项，留待下一轮模型周期前统一处理）。
- 与本轮目标无关的 UI 重构、功能扩展及未经批准的新增运行时第三方依赖。
- 将真实用户会议录音或私密数据上传至任何云端服务。
- 在目标真机执行 `adb uninstall` 或 `pm clear`（必须保留用户历史与数 GB 模型资产）。

---

## 三、当前证据基线与历史记录勘误表

### 3.1 模型选优与评分器基线（「已验证事实」）

- **P19.3 v4 选优**（[m3_d2_v4_checkpoint_selection.json](file:///F:/workspace/DKApp/local_readonly_cache/p19_m3_3_review/m3_d2_v4/m3_d2_v4_checkpoint_selection.json)）：
  - `clean_pure`（`n=109`，越低越好）：`P8 Q8_0 = 0.7112`；v4 六个正式候选为 `0.7786–0.8268`（`0/6` 通过，六组配对 CI 均跨零；诊断点 `ep1p0_a128 = 0.8003`）。
  - `p19_num_clock_probe`（旧评分器，加既有预处理 E2E）：`4/6` 正式候选达到 `0.925`（`37/40`：`ep1p5_a96/a80`、`ep2p0_a96/a80`）；`ep1p5_a128`、`ep2p0_a128`、`ep1p0_a128` 为 `0.900`（`36/40`）。
  - 修复评分器**不得**自动触发 v4 晋级。
- **旧数字评分器误放行**（[probe_nc.out](file:///F:/workspace/DKApp_research_1218/probe_nc.out)，对应 `p19_num_clock_probe.jsonl` `d2a79e23...` 与 `p19_common.py` `1e597837...`）：
  - 原始金标 `40/40`、最短数字 `40/40`、数字前加 `6` 放行 `27/40`、数字后加 `6` 放行 `24/40`，构造错答合计 **`51/80`** 放行。
  - `nc_17`：`商店今天4点30分关门。` → `0`（拒），`凌晨04:30` / `14:30` / `4:300` → `1`（放）。
  - `verify_num_clock_translation`：`120,50 kr. → 120.99丹麦克朗` `False`；`120 kr. → 120.99丹麦克朗` `True`；`3.500 kr. → 3500丹麦克朗` `False`；`fem i halv fem → 4:30` `True`；`hundrede og en halv krone → 101克朗` `True` / `100.5克朗` `False`；`halv 4 → 3:30` `False`；`halv fem og halv seks → 4:30和5:30` `False`。

### 3.2 历史记录与报告勘误表（7+1 处旧记录 + 2 处外部文档瑕疵，「已验证事实」）

> 本表供讨论会核对，执行阶段获批后按 Q8 同步回写 [PROJECT_MEMORY.md](file:///F:/workspace/DKApp/PROJECT_MEMORY.md)。

| # | 原文档 / 旧说法 | 实核修正结论 |
|---|---|---|
| E1 | 旧评审称 Kotlin `RegexOption.IGNORE_CASE` 不支持 Unicode 大写，建议加 `(?u)` | Kotlin `IGNORE_CASE` 已支持 Unicode 大小写；Android 明确忽略内联 `(?u)`。主报告 91 条跨端实测中**唯一真实差异是不换行空格 `U+00A0`**（JVM 保留原样，Python 改写为 `kl. 07:30`）。 |
| E2 | 旧评审称 `verify_num_clock_translation` 放行 `120,50 -> 120.99` | 完整调用经前置规则会**拒绝** `120,50 -> 120.99`；真正放行的是整数 `120 -> 120.99`（见 [probe_nc.out](file:///F:/workspace/DKApp_research_1218/probe_nc.out)）。 |
| E3 | 旧记忆概括 `IQ4_NL` 整体优于 `IQ4_XS` | M3.1 中 `IQ4_NL` 在中→丹改善最明显 `-0.7191`，OCR 清洗后也改善 `-0.0817`（7.0424 对 7.1241，主报告第 297–303 行），在 `clean_pure`（`+0.0405`）与 `p11_aligned`（`+0.0735`）均略退，且大 `47,185,920 B`（`45 MiB`），不支持无条件全面替换。 |
| E4 | `M2.4` `human_audit_50` 的 `6–8/50` 易被误读为全库错误率 | 50 条中有 **`40/50`** 抽自 `865` 条新增行（仅占全库 `12,945` 行的 `6.68%`），不可直接外推为全库错误率。 |
| E5 | 旧记忆/台账简写用普通 `Mutex` 替换 `PriorityEngineGate` | 普通 `Mutex` 为 FIFO，会破坏 `SPEC` 第 91 行提词插队优先级；须保留**高/低优先级双队列门控**并仅修复授予/取消竞态。 |
| E6 | 旧记忆将 `DK-V4-03`、`DK-V5-01`、`DK-V1-01` 并入高危桶 | [FINDINGS.md](file:///D:/workspace/DKApp_code_review/03_findings/FINDINGS.md) 实际 7 高危为 `DK-V2-01/02/03`、`DK-V3-01/02`、`DK-V4-01/02`；上述 3 项均为**中危**。 |
| E7 | 主报告因缺少原始逐句文件，将 `nc_17` 是否全员输出“凌晨”标为未知 | 直接核查本地归档 `scratch/m3_3_audit/preds_bf16_*.json` 全部 7 份文件确认：E2E 预处理后 **`7/7`** 在 `nc_17` 输出「凌晨4点30分」（裸模 **`0/7`**）；`half_hour` 分数从 `12→10` 下降仅 `ep1p5_a128`（`ep2p0_a128` 持平 `10→10`，其余 5 个由 `4..9→10`）。 |
| E8 | [PROJECT_MEMORY.md](file:///F:/workspace/DKApp/PROJECT_MEMORY.md#L130) §6 标题仍写 `version = 2` | [DkAppDatabase.kt](file:///F:/workspace/DKApp/core-data/src/main/kotlin/com/dkapp/data/db/DkAppDatabase.kt#L22) 实际已是 `version = 4`。 |
| E9 | 外部原件小瑕疵 1：[FINDINGS.md](file:///D:/workspace/DKApp_code_review/03_findings/FINDINGS.md) | 标题写 `低危（7）`，实际列了 **8** 条（总数 `7+9+8 = 24`）。 |
| E10 | 成本与严重度澄清：主报告正文 `DK-V3-02` | 主报告“中”指修复成本，风险等级仍为高危；[FINDINGS.md](file:///D:/workspace/DKApp_code_review/03_findings/FINDINGS.md) 原件也将其定为 **`高危`**。 |

> 另注：主报告已如实披露 14 篇指定文献中 `S02`、`S03`、`S11` 检索片段为 `0`（分别改用补读章节/出版商摘要/MIT Press 书目信息）；`local_readonly_cache` 中 `37` 份校验旁车有 `9` 份旧 Markdown 与本地字节不符（不一致原因待核实，本次核对的结构化 JSON 校验旁车一致）。

---

## 四、总体阶段与依赖关系

```mermaid
flowchart TD
    S0["阶段 0: 固定基线、资产清单与恢复材料"]
    S1A["阶段 1A: 录音可靠性与数据完整"]
    S1B["阶段 1B: 离线合规、推理安全与长会稳定性"]
    S1C["阶段 1C: 语言分离与丹麦语规则"]
    S1D["阶段 1D: 数字评测器修复 (并行)"]
    S2["阶段 2: 完整过热保护"]
    S3["阶段 3: 本地修复逐项签收 (G01-G18)"]
    S4A["阶段 4A: 双机双档短测/恢复/15m压测 (R1-R4)"]
    S5A["阶段 5A: 候选稳定版签收"]
    S4B["阶段 4B: 120m 真实会议 (暂未验收)"]
    S5B["阶段 5B: 最终完整交付签收"]

    S0 --> S1A
    S0 --> S1B
    S0 --> S1C
    S0 --> S1D
    S1A --> S2
    S1C --> S2
    S1B --> S3
    S1C --> S3
    S2 --> S3
    %% 1D 并行，G10 不阻断 4A 或附条件的 5A
    S3 --> Review["强制暂停交审，未放行不得升级"]
    Review -->|通过并明确放行第二批| S4A
    S4A --> S5A
    S5A -->|待定三确认并另行安排| S4B
    S4B --> S5B
    S1D --> S5B
```

---

## 五、阶段 0：固定基线、唯一资产清单与恢复材料

### 5.1 仓库与未提交工作保护

- 记录 `git rev-parse HEAD`、`git branch --show-current`、`git submodule status`、`git status --short`。
- **必须保留**工作区现有未提交改动（`M PROJECT_MEMORY.md`、`M docs/p19_data_curation_spec.md`）及既有未跟踪文件/目录，严禁 `git add -A` 或自动清理。
- 仅在获实施授权后原地建立 codex/p8-stabilize 分支，保留当前未跟踪材料。不得自动另建工作目录、隐藏未跟踪文件或清理工作区。
- 若需编译 `libllama_jni.so`（因阶段 1B 修改 `llama_jni.cpp`），须先确认 `third_party/llama.cpp@7258196bf3df9cd7d78e8a00111f5412cf8c55da` 已在本地正确初始化/检出。
- 比对主仓库索引、子目录实际 HEAD、未提交改动和所需源码。不得只凭状态前缀强制更新或覆盖目录。

### 5.2 已核验资产与阶段 0 补全要求（D11）

> 下表所有 64 位十六进制 SHA-256 均已核自本地磁盘实算或 [push_p8_p9_assets.ps1](file:///F:/workspace/DKApp/scripts/push_p8_p9_assets.ps1#L20-L40) / [push_all_assets_to_device.ps1](file:///F:/workspace/DKApp/scripts/push_all_assets_to_device.ps1#L117-L131) / [push_p14_lexicon_trio.ps1](file:///F:/workspace/DKApp/push/push_p14_lexicon_trio.ps1#L38-L63)。

> 此表为已核验部分。阶段 0 按文首要求补齐 CAM++、X-ASR、SenseVoice、Piper、实际使用的 GTCRN 和 P11 各文件的身份与实际路径，区分安装包内置、外置、对照及恢复资产。记录每组应加载项和实际加载项。补齐后的 A01 是 §7.5、G01、G14 和 4A 共用清单。同名同大小不能代替校验，恢复资产无需强制加载。

| 槽位（`files/models/`） | 端侧文件名 | 来源 / 用途 | 字节数 | SHA-256 |
|---|---|---|---:|---|
| `mt_hymt3_1.8b` | `Hy-MT3-1.8B-DKApp-Q8_0.gguf` | P8 MT 主力档（R1/R3） | `1,908,529,824` | `733c30887d6d71105b934626d52a0842b785f81e01b52a319248da1937a9d822` |
| `mt_hymt3_1.8b` | `Hy-MT3-1.8B-DKApp-Q4_K_M.gguf` | P8 MT 均衡档（R2/R4） | `1,133,082,048` | `f040a4646a2810347625e55d818716c4a3f373fd5d3e0a30b439041a237e1696` |
| `asr_pianissimo_da_int8` | `encoder.int8.onnx` | P11 丹麦语 ASR 编码器 | `880,169,218` | `a4049f39323e16636d0204ef9c6e5ccb535ad7bebb5d399045d4dfae935ab6b6` |
| `asr_pianissimo_da_int8` | `decoder.int8.onnx` | P11 丹麦语 ASR 解码器 | `11,845,274` | `0949d1753e9d945a82f67b6a98fec0ff84acb3a641556b1c1e1acb70bf681af6` |
| `asr_pianissimo_da_int8` | `joiner.int8.onnx` | P11 丹麦语 ASR 联合网络 | `6,355,277` | `c0143316840cee98c5e0a94369580d062057e88d81d46687ad17a05f60336849` |
| `asr_pianissimo_da_int8` | `tokens.txt` | P11 丹麦语 ASR 词表 | `93,939` | `d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d` |
| `mt_hymt3_7b` | `Hy-MT3-7B-Q4_K_M.gguf` | 会后 7B 精校（仅测互斥与语向） | `5,145,531,232` | `e08a5098918c6615e1a84fbe714637237bfdc832e17761bdde4bb65878eb17c9` |
| `dict_da_en_zh` | `dk_lexicon_full.db` | P14 词库（源 `dk_lexicon_full_p14.db`） | `198,922,240` | `c6f234ad67452ca8a70aa77a759f32ba7a1a3b84e333e900917e3077c9d6023c` |
| `dict_da_en_zh` | `dk_lexicon_da_256d.emb` | P14 256d 向量（源 `a100_..._v2_b2.emb`） | `6,658,924` | `b38866a6ff2bb17a07631027236172d0ae2409e3cd5f1612bff0fb64ccc30372` |
| `embed_gemma2_270m` | `embeddinggemma-2-Q8_0.gguf` | P14-B2 向量模型（源 `a100_...P14-B2...`） | `309,855,008` | `04969e373439d2f42a8bc24c9c2645e2bb2899ee5ea29f97aeb914dd5cafa9a8` |
| `dict_da_en_zh` | `dk_ocr_aux.db` | P17 OCR 辅库（只读边车） | `671,744` | `c0b205321d5cc234cacefddcbd294921f10417ac616278d06484b06e8e761da9` |
| `dict_da_en_zh` | `dk_proper_nouns_core.db` | M1.1 专名主库（CC0/CC BY 4.0） | `1,314,816` | `403ac966fdd6fdd6163af8434d82c47a65ddd315657ae20beb92f8c658476209` |
| `dict_da_en_zh` | `dk_proper_nouns_off_aux.db` | M1.1 商超品牌辅库（ODbL-1.0，物理隔离） | `131,072` | `208c68bfdfebf4a73677b87985ba895b42517cef1f33907e9e72093a2249116a` |
| `ocr_xiaomi_0.8b` | `Xiaomi-OCR-0.Q5_K_M.gguf` | 离线视觉 OCR 主模型 | `577,999,104` | `941843ae6fd31dc62eff7619eede813e6b3df664a6eb6a25bb8406fc65641e94` |
| `ocr_xiaomi_0.8b` | `Xiaomi-OCR-0.mmproj-*.gguf` | OCR 视觉投影（Q8_0 基线，BF16 对照） | `207,346,624` (bf16) / `115,923,904` (q8_0) | `bf16`: `634d6bc95781ebf4a3f06570a59859fa5082d488db540fd474bc6b4061aec90e`；`q8_0`: `5bb1667416f8e8dd7d32cd07fa3b63c055cf66765f1aaca767e907477f3274f0` |

> [!WARNING]
> **旧版只读指纹**　阶段 0 逐项核验，失配即停止相关流程。以下原件保持只读。  
> - `scripts/p17_mt_eval_fixes.py`：`9,313 B` · `8b2535d97e86df10b62b0e9aece99dd78d4b521f8378a74ea5bc9a665eea69ee`  
> - `p19_eval_sets/p19_num_clock_probe.jsonl`（旧题集冻结）：`23,361 B` · `d2a79e23b53d82595f6b44764db1eb4d102becebeab9882e09cccfac5315075d`  
> - `scripts/p19_common.py`（修订前快照）：`38,766 B` · `1e59783737f4357c594700af9a0add606f09bb13279c3a2f6ad67f6ba8e5dc56`

### 5.3 恢复材料留存与分阶段基线验收

- 备份旧版签名 APK（版本号、签名摘要、SHA-256）、双机现有 `dkapp_offline.db`（含 `-wal`/`-shm` 或经安全 checkpoint 后导出副本）与会话录音副本、旧版逐句成绩与测试音频/文本/图片编号清单。
- 核对实际加载模型路径与 P8 校验值。存在同档文件导致选模歧义时停止签收并修复选模规则，不自动删除设备现有模型。
- **升级前必备**　验证旧版 APK、双机 v4 数据库及录音副本完整可读。第一批按 R1–R4 逐组完成旧版短测和 15 分钟并发压测，同条件既有数据经核验可复用，缺项升级前补采。登记签名、系统、实际模型、线程、解码、术语、缓存、样本编号与校验值、电量、初温、热等级、亮灭屏和冷暖条件。按 §12.1 对齐输入与记录项目。待定一未确认时先保存历史样本和复现条件，确认后在升级前补齐所需旧版配对，不能据历史样本判定指定样本通过。
- **长会后置**　A01 逐组登记已有旧版 120 分钟材料、可比性和缺口。缺失记为待补，不要求本批采集或预先验证独立长会环境，不阻断阶段 0–3、升级、4A 或 5A。备份本身不能证明日后可取得同机同档对照。进入 4B 前按待定三共同确认，禁止为补测直接降级、清空或覆盖真实用户数据库。
- **报告边界**　A06 和 A07 在 5A 标注长会尚未验收。短测、15 分钟压测和历史记录均不得替代四组连续 120 分钟运行。未通过 4B 不得签收 5B。
- 保留原 scripts/p19_common.py 及旧版依赖快照。1C、1D 共用独立修订文件 scripts/p19_common_v13.py，登记版本、导入路径与校验值，旧成绩和题集不覆盖。变更后重验受影响的 G10、G16，并标明成绩所用版本。

---

## 六、阶段 1A：录音可靠性与数据完整（最高优先级）

### 6.1 暂停、外放与音源切换（`DK-V2-01`、`DK-V2-03`、`DK-V2-05`）

- **涉及文件**：`MicAudioCapturer.kt`、`PlaybackAudioCapturer.kt`、`AudioRoutePlaybackManager.kt`、[DailySessionCoordinator.kt](file:///F:/workspace/DKApp/feature-session/src/main/kotlin/com/dkapp/session/DailySessionCoordinator.kt)。
- **要求**：
  1. 暂停态切换音源或新采集器启动时，严禁把 `isPaused` 重置为 `false`；暂停期间收到的迟到授权回调不得改变录音状态。
  2. 外放取消或异常时，`finally` 内必须通过 `NonCancellable`（或等效非可取消清理）确保解除 ASR 静音保护。
  3. 内录首次/二次授权被拒或系统撤销时，明确**暂停并提示用户选择音源**，严禁自动切回麦克风（D05）。
  4. 界面状态、前台服务状态与实际采集器状态保持单一真源一致。

### 6.2 静音期字幕时间轴漂移修复（新增，补齐 v1.0 遗漏）

- **「已验证事实」**：[DailySessionCoordinator.kt](file:///F:/workspace/DKApp/feature-session/src/main/kotlin/com/dkapp/session/DailySessionCoordinator.kt#L1703-L1744) 在 `frame.inputMuted` 期间向 `m4aEncoder` 写入了等长静音并推进 `sessionAudioSamplesWritten`，但**跳过未写入** `archiveRingBuffer`；随后 `startMs` 却直接按 `archiveRingBuffer` 的 `paddedStart` 计算，导致每次外放静音后字幕时间戳永久提前，与 M4A 回听错位。
- **要求**：统一 M4A 与 `startMs`/`endMs` 的采样时间基（例如记录静音累计偏移量 `mutedSamplesOffset` 并在换算 `startMs`/`endMs` 与待补区间时计入，或令 `archiveRingBuffer` 同步写入等长静音但仅跳过 VAD 输入）；新增单测验证「多次插入外放静音后，新片段 `startMs`/`endMs` 与 `sessionAudioSamplesWritten` 换算值误差 `≤ 1` 帧」。

### 6.3 停录排空、尾句保护与编码解耦（`DK-V2-02`、`DK-V2-04`、`DK-V2-06`）

- **「已验证事实」**：[DailySessionCoordinator.kt](file:///F:/workspace/DKApp/feature-session/src/main/kotlin/com/dkapp/session/DailySessionCoordinator.kt#L653-L654) 中 `frameCh` 容量为 `512`（`trySend`）、`commitCh` 为 `UNLIMITED`（`trySend`）；`currentUtteranceSeq` 为非原子 `@Volatile var`；[M4aMediaCodecEncoder.kt](file:///F:/workspace/DKApp/core-audio/src/main/kotlin/com/dkapp/audio/M4aMediaCodecEncoder.kt#L61-L82) 的 `while (offset < pcmBytes.size)` 在 `dequeueInputBuffer(10_000L) < 0` 时无超时/重试上限。
- **要求**：
  1. 停录顺序固定：`停止采集 → 排空已接收帧 → flush VAD 尾段 → 关闭新增片段入口 → 持久化已识别内容与未完成音频区间 → 完成录音封装 → 结束会话`。
  2. `currentUtteranceSeq` 改为 `AtomicInteger` 或严格单线程分配。
  3. 区分 VAD 异常、编码器异常、队列发送失败与协程取消；VAD 失败时保录并登记待补区间；`M4aMediaCodecEncoder.writePcm16Bytes` 增加明确的重试/超时上限，失败时报错封盘而不死循环；不因字幕数为 0 删除有效录音；记录 `frameCh` 丢帧计数与背压告警。
  4. **丢音预算约束**：编码落盘路径不得卡在过长未持久化缓冲后面，确保端到端未落盘窗口严格满足 `< 5 秒` 恢复预算。
   5. 每个已接收片段按会话和序号对账，结果互斥且完整。三态为已提交、明确记录为空白或失败、已持久保存待处理。失败记录须有原因，未识别的有效语音仍须可重建。覆盖尾句未停顿即停止、积压、引擎未就绪、连续暂停恢复、存储不足和零字幕。正常录音不得借用异常退出的丢音预算。

### 6.4 异常退出与录音恢复（`DK-V4-01`）

- **涉及文件**：[M4aMediaCodecEncoder.kt](file:///F:/workspace/DKApp/core-audio/src/main/kotlin/com/dkapp/audio/M4aMediaCodecEncoder.kt)、`DkAppEntities.kt`、[DailySessionCoordinator.kt](file:///F:/workspace/DKApp/feature-session/src/main/kotlin/com/dkapp/session/DailySessionCoordinator.kt)。
- **「研究建议」**：优先验证连续编码 + 独立分段安全封装（首次试验 2 秒分段，实测定稿）+ 冷启动恢复重封装（或 fMP4），复用现有 AAC/M4A 技术栈；启用 `sessions.isRecovered` 与 `endedAt IS NULL` 孤儿会话扫描。
- **要求**：冷启动先做恢复再做历史清理；恢复后校验文件可解码、可定位、可导出；仅在恢复提交成功后删除临时分段；恢复流程必须幂等（重复触发不产生重复音频/字幕）；断电模拟最坏丢音严格 **`< 5 秒`**（[SPEC.md](file:///F:/workspace/DKApp/SPEC.md#L236)、[第 326 行](file:///F:/workspace/DKApp/SPEC.md#L326)）。
- **五类断点**　分别在分段写入中、分段完成但记录未提交、记录刚提交、正在停录、正在恢复历史会话时中断。按已知时间标记、解码波形和数据库记录核算每次损失，取最坏值。计算采集至最后可恢复音频之间的未持久化音频时长，重启等待时间另记。已确认片段及字幕不得丢失。
- **清理与恢复（DK-V4-04）**　核查 SessionRepository.kt 的 cleanupExpiredDailyAudio。用副本分别验证未结束、待恢复及恢复中会话均不被清理，删除失败保留路径，删文件与更新数据库之间中断可追踪重试，删除与恢复并发及重复执行不误删、不重复、不遗留无法解释的路径。失败时停止自动清理，保留可恢复材料，阻断 G06。
- **手动删除**　同样覆盖 SessionRepository.kt 第 354–362 行 deleteSession()。活动、待恢复和恢复中的会话禁止删除。用副本验证文件或目录删除失败、部分删除后中断、数据库提交失败、重复删除及删除与恢复竞争。失败不得清除追踪依据或报告成功，重试后核对文件、目录、会话行及关联记录。

### 6.5 数据库迁移与引擎互斥（`DK-V4-02`、`DK-V3-01`、`DK-V3-02`、`DK-V1-01`）

- **数据库迁移**（[DkAppDatabase.kt](file:///F:/workspace/DKApp/core-data/src/main/kotlin/com/dkapp/data/db/DkAppDatabase.kt#L22-L23)、[第 150 行](file:///F:/workspace/DKApp/core-data/src/main/kotlin/com/dkapp/data/db/DkAppDatabase.kt#L150)）：
  - 移除 `.fallbackToDestructiveMigration(dropAllTables = true)`，防止缺失迁移路径时静默清空全部用户数据。
  - 为逐段语言归属（`sourceLang`、`targetLang`、`asrEngine`、`processingState` 等）与恢复分段元数据设计 `MIGRATION_4_5`（严格遵循本仓库 `MIGRATION_2_3`/`MIGRATION_3_4` 约定，核对 SQL `DEFAULT` 与 Kotlin `@Entity` / `@ColumnInfo` 一致性）。
  - 先在 v4 代码开启并导出数据库结构，留存 v4 结构后再实施 v5 并导出 v5。设备迁移测试配置 `androidTestImplementation` 的 `androidx.room:room-testing:2.8.5`、测试运行器和 schema 资源。保留现有 `sqlite-jdbc` 本地测试，使用历史 v4 副本验证数据与结构。
  - core-data 设置 testInstrumentationRunner 为 androidx.test.runner.AndroidJUnitRunner，配置 KSP 结构导出目录和设备测试资源。已批准 androidx.test:runner，仅作 androidTestImplementation，记录兼容版本和依赖清单，核验两项测试依赖均未进入正式包。第一批仅在隔离测试环境使用历史副本迁移。
- **引擎互斥与优先级门控**：
  - `DK-V3-01`：建立 7B 精校全局独占门控，精校期间拦截词典、语义索引、OCR、Piper 重载共享引擎，禁止词典翻译复用 7B 句柄。
  - `DK-V3-02`（[HyMt3Engine.kt](file:///F:/workspace/DKApp/core-mt/src/main/kotlin/com/dkapp/mt/HyMt3Engine.kt#L335-L360)）：修复 `PriorityEngineGate` 授予与取消之间的竞态（避免 `busy=true` 永久泄漏）。**严禁直接替换为普通 FIFO `Mutex`**（会破坏提词插队优先级），须保持 `highQueue` / `normalQueue` 双队列语义并在单测中覆盖等待期/授予瞬间/执行期取消。
  - `DK-V1-01`：Benchmark/压测入口不得在正式录音活跃期间卸载或抢占共享引擎单例。

---

## 七、阶段 1B：离线合规、推理安全与长会稳定性（新增章节，补齐 v1.0 遗漏）

### 7.1 英语 TTS 离线防泄漏

- **「已验证事实」**：[OfflineEnglishTtsPlayer.kt](file:///F:/workspace/DKApp/core-dictionary/src/main/kotlin/com/dkapp/dictionary/OfflineEnglishTtsPlayer.kt#L171)、[第 186–198 行](file:///F:/workspace/DKApp/core-dictionary/src/main/kotlin/com/dkapp/dictionary/OfflineEnglishTtsPlayer.kt#L186-L198)、[第 220–228 行](file:///F:/workspace/DKApp/core-dictionary/src/main/kotlin/com/dkapp/dictionary/OfflineEnglishTtsPlayer.kt#L220-L228) 在无离线英语语音包时会回退选择 `anyEnMatch`（忽略 `isNetworkConnectionRequired`），`engine.voice` 为空/抛错时默认 `usedOfflineVoice = true`，且 `speak()` 未用 `usedOfflineVoice` 拦截播放；[第 312 行](file:///F:/workspace/DKApp/core-dictionary/src/main/kotlin/com/dkapp/dictionary/OfflineEnglishTtsPlayer.kt#L312) 超时仍返回 `Played`。
- **要求**：严禁选择 `isNetworkConnectionRequired == true` 的语音；无法确认离线（如 `voices` 为空、`engine.voice` 为 `null` 或 `setVoice` 失败）时必须 fail-closed 返回 `MissingVoicePack`（引导用户下载系统离线英语包）；超时分支返回 `Error("TTS timeout")` 而非 `Played`。

### 7.2 `llama_jni.cpp` 与 `HyMt3Engine` KV 缓存同步（含 `DK-V3-03`、`DK-V3-04`）

- **「已验证事实」**：
  - [llama_jni.cpp](file:///F:/workspace/DKApp/core-mt/src/main/cpp/llama_jni.cpp#L407-L411)：`std::max(16, std::min(max_tokens, remaining))` 导致 `max_predict <= 0` 永远不可达。
  - [llama_jni.cpp](file:///F:/workspace/DKApp/core-mt/src/main/cpp/llama_jni.cpp#L470-L472)、[第 482–493 行](file:///F:/workspace/DKApp/core-mt/src/main/cpp/llama_jni.cpp#L470-L493)：`llama_process(...) != 0` 直接 `break` 并以空错误串 `""` 调用 `report_metrics`（静默截断报成功）。
  - [llama_jni.cpp](file:///F:/workspace/DKApp/core-mt/src/main/cpp/llama_jni.cpp#L387-L391) + [HyMt3Engine.kt](file:///F:/workspace/DKApp/core-mt/src/main/kotlin/com/dkapp/mt/HyMt3Engine.kt#L224-L226)：KV 裁剪失败清零 `s->prefix_tokens = 0` 后，Kotlin 侧在 `applyPrefixCache == true` 且 `nativeErr != null` 时未清空 `warmedPrefix`，导致下次同语向请求裸传 `mtSource`（丢失翻译指令前缀）。
  - [llama_jni.cpp](file:///F:/workspace/DKApp/core-mt/src/main/cpp/llama_jni.cpp#L455-L460)：`NewStringUTF`（Modified UTF-8，遇到 4 字节 UTF-8 或半截多字节 token 有风险）且 `CallVoidMethod` 后未做 `env->ExceptionCheck()`。
- **要求**：
  1. 先计算 `remaining = s->n_ctx - start_pos - prompt_token_count - 2`，若 `remaining <= 0` 立即报错返回，否则 `max_predict = std::min(static_cast<int32_t>(max_tokens), remaining)`。
  2. `llama_process != 0` 时记录非空错误码/信息并上报，禁止空错误串报成功。
   3. HyMt3Engine.kt 普通翻译与 translateWithRawPrompt 的原生调用均用 try/finally 确保异常清理。普通翻译仅成功复用有效前缀时可保留 warmedPrefix，未复用、原生失败、回调抛错或取消时清空。完整提示词路径始终清空。验证失败后同语向重试含完整前缀，失败结果不写入。
  4. `onToken` 流式输出按 UTF-8 完整字节边界缓冲并通过字节数组/安全 UTF-8 转换构造 `jstring`，每次 `CallVoidMethod` 后执行 `env->ExceptionCheck()`（遇异常须保留并传播原始异常，或在清除后明确向调用方报告失败，同时中止解码并释放 `smpl`）。
      同时核查 llama_jni.cpp 的前缀与正文输入（第 325、366 行）、report_metrics 完整译文和错误消息（第 190–203 行）以及指标回调异常。可提取 llama_mtmd_jni.cpp 匿名命名空间内的转换逻辑供共用，保留流式字节缓冲。验证四字节字符往返、跨片段多字节字符及两类回调抛错。
  5. 修改后必须完成 `:core-mt` Android NDK `arm64-v8a` 编译核验（确保 APK 内 `libllama_jni.so` 同步更新，且不破坏 Commit `#14` 的 BOS `[120000, 120006]` 与 6 符号导出约束）。

### 7.3 SAF 导入边界（`DK-V4-03`）与只读词库并发（`DK-V5-01`）

- **`DK-V4-03`**（[ModelRegistry.kt](file:///F:/workspace/DKApp/core-data/src/main/kotlin/com/dkapp/data/model/ModelRegistry.kt#L383-L475)）：对 SAF 外部 `DISPLAY_NAME` 与子目录名做严格白名单/字符净化，校验 `canonicalFile` 严格位于目标槽位目录下（防 `../` 路径穿越）；写入采用同文件系统 `.tmp` 暂存 + `computeSha256`（对清单内资产校验）+ 原子重命名；导入计数严格绑定实际落盘成功数。
- **`DK-V5-01`**：为只读 SQLite 词库与边车（`SqliteLexiconEngine`、`DanishOcrAuxLexicon`、`DanishProperNounSidecar`）的 `query` 与 `reload()/close()` 增加读写锁或引用计数保护，防止查询线程持有旧句柄时被并发关闭；补齐 `mmap` 索引释放路径。

### 7.4 长会 `O(n²)` 实体重算（`DK-V2-08`）与语义搜索缓存碰撞

- **`DK-V2-08`**：将长会话期间“每新增一句即对全部历史语句重算 `extractEntities`”改为**增量提取 + 按句缓存**，并为 `overlayState` 增加 `distinctUntilChanged`，避免 120 分钟会议后期 UI 卡顿与耗电爬坡。
- **语义搜索缓存**（[SessionSemanticSearchManager.kt](file:///F:/workspace/DKApp/feature-review/src/main/kotlin/com/dkapp/review/SessionSemanticSearchManager.kt#L86-L88)、[第 211–215 行](file:///F:/workspace/DKApp/feature-review/src/main/kotlin/com/dkapp/review/SessionSemanticSearchManager.kt#L211-L215)）：将 `computeTextHash` 载荷扩展为包含 **会话标题 `title` + 当前向量模型身份（文件名/SHA-256 摘要或维度+版本前缀）**，避免改标题或 P7→P14-B2 升级后静默混用旧 256d 向量。

### 7.5 资产清单、推机脚本与选模排序统一

- 更新 [manifest.json](file:///F:/workspace/DKApp/models_staging/models/manifest.json)：清除旧 `630,314,307 B` 编码器与 Windows 反斜杠路径，全部对齐 §5.2 补齐后的 A01。
- 统一 [push_p8_p9_assets.ps1](file:///F:/workspace/DKApp/scripts/push_p8_p9_assets.ps1)、[push_all_assets_to_device.ps1](file:///F:/workspace/DKApp/scripts/push_all_assets_to_device.ps1) 与 [push_p14_lexicon_trio.ps1](file:///F:/workspace/DKApp/push/push_p14_lexicon_trio.ps1)：移除旧 P6/P7 词库（`198,836,224 B`）硬锁与排除 `p14` 的逻辑；纳入 `dk_ocr_aux.db`、`dk_proper_nouns_core.db`、`dk_proper_nouns_off_aux.db`；按 Q4 锁定 `Xiaomi-OCR-0.mmproj-*.gguf` 的非空 SHA-256。
- 在 [ModelRegistry.kt](file:///F:/workspace/DKApp/core-data/src/main/kotlin/com/dkapp/data/model/ModelRegistry.kt#L488-L500) 明确同档存在多个 `DKApp` 文件时的显式优先级/告警规则（阶段 0 核对实际路径和校验值，不自动删除设备文件）。
- OCR 投影按实际文件名完整区分 Q8_0、F16 和 BF16。ModelRegistry.kt 第 299–307、325–337 行先查外部目录，且 f16 子串也匹配 bf16。测试外部 BF16 与内部 Q8_0 并存、同目录 F16 与 BF16、同档多文件及校验不符。基线须实际加载冻结的 Q8_0，歧义或校验失败停止签收，保留现有文件。

---

## 八、阶段 1C：语言分离与丹麦语规则

### 8.1 逐段独立语言归属（D04）

- **「已验证事实」**：[CommittedAudioSegment](file:///F:/workspace/DKApp/feature-session/src/main/kotlin/com/dkapp/session/DailySessionCoordinator.kt#L210-L217) 无语向字段；消费循环（[第 1928–1936 行](file:///F:/workspace/DKApp/feature-session/src/main/kotlin/com/dkapp/session/DailySessionCoordinator.kt#L1928-L1936)）直接读取最新 `_uiState.value`；[SessionRefiner.kt](file:///F:/workspace/DKApp/feature-review/src/main/kotlin/com/dkapp/review/SessionRefiner.kt#L149-L150) 按整场 `session.sourceLang/targetLang` 精校。
- **要求**：
  1. 每个分片/落库语句至少记录：`sessionId`、`seqIndex`、`startMs`、`endMs`、`sourceLang`、`targetLang`、`asrEngine`、`processingState`。
  2. 定稿、补译与 7B 会后精校均读取该片段自身语言归属；历史旧记录缺可靠语向时保留未知状态，不猜测补填（注意 [TrilingualRouter.kt](file:///F:/workspace/DKApp/core-mt/src/main/kotlin/com/dkapp/mt/TrilingualRouter.kt#L22-L25) `fromCode` 默认回落 `DA`、`detectDominantLanguage` 在 `DA` 配置下纯拉丁字母返回 `DA`，不得当作开放语种识别器）。
  3. 同一会议中途切换语言时保持 `sessionId` 不变、录音不断流，已入队旧片段仍按旧语向/旧 ASR 引擎处理。 以切换事件对应的音频采样位置划界，跨界片段分段保存，重开历史会话核查边界前后无漏段、重复或串语。

### 8.2 丹麦语预处理隔离与重复调用消除

- **「已验证事实」**：全仓当前存在 **9 处** `normalizeClockTrapsForMt` 外部调用（[SingleModelBenchmarkSuite.kt](file:///F:/workspace/DKApp/feature-benchmark/src/main/kotlin/com/dkapp/benchmark/SingleModelBenchmarkSuite.kt#L217) 含 L217/853/1135/1223 四处、[DailySessionCoordinator.kt](file:///F:/workspace/DKApp/feature-session/src/main/kotlin/com/dkapp/session/DailySessionCoordinator.kt#L1612) 含 L1612/1884/2074/2456 四处、[SessionRefiner.kt](file:///F:/workspace/DKApp/feature-review/src/main/kotlin/com/dkapp/review/SessionRefiner.kt#L231) 一处），且进入 [HyMt3Engine.kt](file:///F:/workspace/DKApp/core-mt/src/main/kotlin/com/dkapp/mt/HyMt3Engine.kt#L174) 后会再次无条件调用 `DanishMtPreNormalizer.normalizeForMt`（忽略源语言）。
- **要求**：
  1. 在 [HyMt3Engine.kt](file:///F:/workspace/DKApp/core-mt/src/main/kotlin/com/dkapp/mt/HyMt3Engine.kt#L143) 增加显式可空参数 `sourceLang: SpokenLanguage?`，**仅当明确为 `DA` 且目标为中文/英文**时，对送模副本执行唯一一次 `DanishMtPreNormalizer.normalizeForMt`；未知/混合/未标语种 OCR 文本保持原样。
  2. 逐条检查上述 9 处调用。普通翻译入口统一处理，SessionRefiner 使用 translateWithRawPrompt，在构建提示词前仅处理当前源句一次，不改动 UI 原文、术语槽与上下文。
      另按调用方核对 translateWithRawPrompt，以下检查与九处入口有重叠，不重复计数。完整提示词本身不得整体改写。
      - SessionRefiner.kt 第 231、247 行按片段语向使用统一预处理，覆盖时钟、二十进制和百位数词，替代单独时钟处理。
      - DictionaryAiHelper.kt 第 83 行默认保留原文与背景，仅在可靠确认符合第 1 条时处理当前源句。
      - SingleModelBenchmarkSuite.kt 第 935 行保留 7B 固定提示词复现历史成绩，变体单独标记并分开统计。
  3. 同步修补 Kotlin（[DanishMtPreNormalizer.kt](file:///F:/workspace/DKApp/core-danish-nlp/src/main/kotlin/com/dkapp/nlp/DanishMtPreNormalizer.kt)、[DanishEntityEngine.kt](file:///F:/workspace/DKApp/core-danish-nlp/src/main/kotlin/com/dkapp/nlp/DanishEntityEngine.kt)、`DanishNumberParser.kt`）与 Python（仅修改 §5.3 独立修订版，旧版定位见 [p19_common.py](file:///F:/workspace/DKApp/scripts/p19_common.py#L900)）的确定性边界：
     - **空白与跨行**：将 `\s` 替换为显式水平空白（含普通空格与 `U+00A0` / 制表符 `[ \t\u00A0]`），禁止跨 `\n` 合并多行 OCR 文本，并消除 `U+00A0` 的 JVM/Python 差异（**不**盲目添加 `(?u)`）。
     - **年份截断**：[DanishMtPreNormalizer.kt](file:///F:/workspace/DKApp/core-danish-nlp/src/main/kotlin/com/dkapp/nlp/DanishMtPreNormalizer.kt#L21-L24) 不得把 `i nitten hundrede og treogfirs` 切成 `i nitten 183`（前置负向后行排除 `11–19` 等十位乘数，或完整支持年份 `1100–1999` 解析）。
     - **`hundrede og en halv` 双层职责**：`DanishNumberParser` 将 `en halv` / `et halvt` 作为 `0.5` 消费，使 `hundrede og en halv` 实体解析为 **`100.5`**（而非 `101.5`）；`DanishMtPreNormalizer` **保持原串不改写**。
     - **非时间负例**：`Douglas firs`、`en halv tre-værelses lejlighed`、`halv fem procent`、`halv to liter`、`halv 1/2 liter`、`halv 1 og halv 2`、`Cykl halv otte`、`en kvart i fem` 等不得误改或残留孤立冠词。
     - **周数与年份**（[DanishEntityEngine.kt](file:///F:/workspace/DKApp/core-danish-nlp/src/main/kotlin/com/dkapp/nlp/DanishEntityEngine.kt#L159-L177)、[第 488–507 行](file:///F:/workspace/DKApp/core-danish-nlp/src/main/kotlin/com/dkapp/nlp/DanishEntityEngine.kt#L488-L507)）：拒绝非整数小数直接截断（`uge halvanden` 不得误判为第 1 周）；支持显式年份（如 `uge 53 i 2026`），并在无合法 ISO 53 周候选时返回 `null`/不附错误日期区间，而非回落为 `referenceDate..referenceDate+6`。
  4. 保持原有“不改写 `stuen` / `st.` / `1. sal` 楼层”规则不变。
  5. **时钟改写受控消融（「待验证假设」）**：固定 P8、模板与解码条件，对比 `原串` / `kl. 04:30` / `kl. 4:30` / `kl. 4.30`；若改写仍引入额外错误（如凭空添加「凌晨」），默认保留原串或择优锁定。

---

## 九、阶段 1D：数字评测器修复（并行推进，D07）

- **解耦口径（见 Q7）**：与阶段 1A–1C 并行在本地 Python 完成；G10 阻断新版数字成绩签收和 5B 最终完整交付，不阻断阶段 4A 端侧稳定性/录音回归及标注数字质量未验收的 5A。
- **双入口独立验证**：按 §5.3 在独立修订版分别实现，以下链接仅定位旧版入口  [score_num_clock_probe](file:///F:/workspace/DKApp/scripts/p19_common.py#L612)（专项评测）与 [verify_num_clock_translation](file:///F:/workspace/DKApp/scripts/p19_common.py#L426)（训练过滤），保留旧题集、旧脚本与旧成绩原样不变。
- **判分规则**：检查完整数值（严禁子串误匹配，须带数字边界）、数字类型、单位/币种、时段（按 Q5 已采纳口径）、事件对应、重复次数及增漏数字；不可可靠解析项标记 `MANUAL_REVIEW`。
- **关键验收案例**（覆盖 [probe_nc.out](file:///F:/workspace/DKApp_research_1218/probe_nc.out) 全部缺陷）：`四点半 → 4点30分 / 04:30`（接受）；`四点半 → 14:30 / 4:300`（拒）；`未指定时段四点半 → 凌晨四点半`（拒）；`450 → 1450`（拒）；`120 → 120.99`（拒）；`120,50 → 120.5`（受）；`3.500 → 3500`（受）；`100.5 → 101`（拒）；`hundrede og en halv → 100.5`（受）/ `101`（拒）；`fem i halv fem → 4:30`（拒）；`halv 4 → 3:30`（受）；双事件时间互换（拒）。
- **G10 自检通过线**：原始金标 `40/40` · 无歧义等价表达 `40/40` · 已知 80 条构造错答 **`0/80` 放行** · 新增关键反例逐条符合预期。自检通过后对同批非盲材料重算 P8 并保存新旧逐题差异。
- 两入口各自留存用例、期望、实际输出及失败原因。专项评分按上述三组固定样本及新增反例判定，训练过滤逐条验证适用的正反例，含双事件正确对应应接受、互换应拒绝。补测 nc_20 明示早晨的保留与遗漏。冻结等价表达清单并区分仅有数字的历史探针与需保留单位、时段的完整译句。
- MANUAL_REVIEW 单列数量、原文、译文、理由及人工结论，不得自动算对、移出分母或用来绕过已知反例。自检中预期明确的用例必须直接命中预期。自检通过后冻结评分版本，再重算并提交 A04。历史 37/40 仅供比较，模型数字质量按待定二另判。

---

## 十、阶段 2：完整过热保护

- **「已验证事实」**：[SessionPowerThermalPolicy.kt](file:///F:/workspace/DKApp/feature-session/src/main/kotlin/com/dkapp/session/SessionPowerThermalPolicy.kt#L24-L25) 硬编码 `MODERATE = 3, SEVERE = 4`（较 Android `PowerManager` SDK `MODERATE=2, SEVERE=3, CRITICAL=4` 错位一档）；[第 45 行](file:///F:/workspace/DKApp/feature-session/src/main/kotlin/com/dkapp/session/SessionPowerThermalPolicy.kt#L45) `allowLivePreview = !isScreenOff && !severe` 在 L2 `MODERATE` 时未关闭预览；且缺少电池温度输入与 L3 暂停实时 ASR 逻辑。
- **要求**：
  1. 改用 Android `PowerManager.THERMAL_STATUS_*` 常量（单测改用数值字面量/系统常量，不再复用自身常量）。
  2. 接入 `BatteryManager.EXTRA_TEMPERATURE`（0.1°C），系统热等级与电池温度同时存在时取**更严格**档位：
     - **L0 正常亮屏**：系统正常且 `< 39°C` → 正常配置。
     - **L1 正常息屏**：息屏且未达 L2/L3 → 关闭 1.5s 预览，降低 MT 线程。
     - **L2 轻中度保护**：`≥ 39°C` 或 `LIGHT (1)` / `MODERATE (2)`→ **关闭 1.5s 预览**，限制 MT 线程，暂缓声纹。
     - **L3 严重保护**：`≥ 43°C` 或 `SEVERE (3)` 及以上 → 暂停实时 ASR、MT 与声纹，**100% 持续 M4A 录音**并落盘带逐段语言归属的待处理音频区间，UI 与通知栏明确提示「温控纯录保底中」。
  3. 仅在阶段 1A 音频恢复区间与 1C 逐段语言归属就绪后，方可启用 L3 停 ASR 纯录模式。
  4. 降温恢复温度、驻留防抖时长与补处理速率上限由双机实测标定。
5. **优先级**　用户暂停、结束或授权失效优先于持续纯录。暂停进入 L3、L3 中暂停均不得采集。授权失效保持暂停并提示选择，降温不得自动切麦或恢复采集。仅在仍有有效授权且处于录制状态时要求连续纯录。
6. **组合验证**　双机分别覆盖亮灭屏、两种热信号冲突、等级 2→3→4→2、运行中与排队任务、高温切语、降温补处理、补处理再次过热、纯录停会后重启。再次过热时限制计算并保存进度。界面、通知、波形和任务记录一致，补齐结果不重不漏、不串语。标定与正式验收分开留证。

---

## 十一、阶段 3：本地修复逐项签收（G01–G18）

**第一批交审要求**　逐项提交 G01–G18 结论、版本、原始证据位置、失败现场、未决项和复测安排。A01–A04 按实际进度提交，A07 记录交审状态。G10 按 Q7 独立判定。任何阻断 4A 的项目未通过均须列出，交审不等于签收。阶段 3 完成后暂停，等待评审结论及第二批明确授权。未获放行不得升级目标设备或启动 4A。

| 编号 | 检查项 | 阻断范围 | 核心证据 |
|---|---|---|---|
| G01 | 基线与完整资产冻结 | 4A | A01 完整资产、版本、子模块、旧版可读副本及四组短测和 15 分钟压测对照。长会仅登记，不因缺失阻断 |
| G02 | 暂停与切源（`DK-V2-03/05`） | 4A | 状态机与无误录/不自动切麦测试日志 |
| G03 | 外放静音恢复（`DK-V2-01`） | 4A | 取消外放后解除静音单测与波形 |
| G04 | 静音期字幕时间轴同步 | 4A | 多次插入静音后 `startMs`/`endMs` 对齐单测 |
| G05 | 停录排空与编码上限（DK-V2-02/04/06） | 4A | §6.3 三态对账、原子或单线程分配序号、编码超时和尾句保护 |
| G06 | 异常恢复与清理（DK-V4-01/04） | 4A | §6.4 五类断点、最坏丢音 < 5 秒、解码与幂等、自动清理与手动删除保护、删除失败与中断重试、并发恢复证据 |
| G07 | Room `v4→v5` 迁移（`DK-V4-02`） | 4A | 移除 destructive migration、v4/v5 结构、隔离副本迁移通过、测试依赖未进入正式包 |
| G08 | 引擎互斥与优先级门控（`DK-V3-01/02`、`DK-V1-01`） | 4A | 7B 独占、双队列取消不死锁、压测不抢占单测 |
| G09 | 英语 TTS 离线 fail-closed | 4A | 无离线包/未知状态拒播 + 超时不返回 `Played` 单测 |
| G10 | 两入口自检（1D） | 新版数字成绩及 5B | 第九章两入口独立报告、40/40、40/40、0/80 放行及新增用例。通过后提交新旧差异 |
| G11 | `llama_jni`/KV 失步与 NDK 构建（`DK-V3-03/04`） | 4A | `:core-mt` `arm64-v8a` 编译通过、BOS/符号核验、字符往返、流式及完整回调异常、两路径前缀失效重试 |
| G12 | SAF 路径穿越与词库并发（`DK-V4-03`、`DK-V5-01`） | 4A | `../` 拦截、原子 `.tmp` 写、读写并发压测 |
| G13 | 长会 `O(n²)` 与语义缓存碰撞（`DK-V2-08`） | 4A | 增量实体单测、`title`+模型版本变更触发重算 |
| G14 | 清单/推机脚本与选模排序统一 | 4A | 补齐后的 A01、 `manifest.json`、3 份 `.ps1` 对齐、同档选模及 §7.5 跨目录和投影匹配测试 |
| G15 | 逐段语言归属与 7B 精校（D04） | 4A | 积压切换、补译、7B 精校零错配 |
| G16 | 丹麦语预处理隔离与跨端对齐 | 4A | 9 处入口逐一核对、三处完整提示词调用方分别核验、六方向、`U+00A0`/1983/`uge` 反例全绿 |
| G17 | 过热保护状态机 | 4A | 系统等级 0–6、38.9/39/42.9/43°C、纯录补齐、第十章优先级与组合测试。双机正式验证另入 A05 |
| G18 | APK 构建与离线权限 | 4A | 体积 `< 60 MB`、合并清单零 `INTERNET`/`ACCESS_NETWORK_STATE` |

---

## 十二、阶段 4A / 4B：双机双档 P8 回归（D06、D08、D12）

**四组独立对照**：`R1`（OPPO `3B1647011PA00000` · `Q8_0`）、`R2`（OPPO · `Q4_K_M`）、`R3`（Pad `02888C1205441540` · `Q8_0`）、`R4`（Pad · `Q4_K_M`），各组独立验收。4A 均采用「**同机同档旧 P8 → 修复后 P8**」配对对照，**不得互代**。
4B 旧版对照按待定三确认，四组修复版长会仍须分别完成。

### 12.1 阶段 4A：本轮可执行验收（产出候选稳定版）

1. **安装与资产核验**　原签名升级，禁止卸载或清数据。按补齐后的 A01 核验端侧文件校验值与各组实际加载路径。模型就绪后记录冷启动到开始实际录音的耗时，按 §13.1 判定。
2. **短测与基础质量**：中英文短句、丹麦语固定短样本、丹麦语自然长句、数字/时钟（含第 42 周、94 克朗）、积压切语与 7B 精校（仅互斥与逐段语向）、专名/术语、OCR 译文隔离；按 v1.0 §10.4 剔除空识别/备用句伪成功。G10 未通过时保留数字输出和人工检查证据，数字质量标为未验收。
3. **端到端延迟分解**：记录断句等待、队列等待、ASR、MT 首字、MT 全句、首个稳定字幕、完整译文（中位数与 P95）。
4. **独立异常恢复测试**：强杀进程、分段/封装/恢复中断、内录授权撤销、存储不足、旧数据库升级重启。 包括受控断电模拟和 §6.4 全部用例，使用独立会话与安全副本。
5. **15 分钟自动化并发压测**：每 60 秒采样 ASR/MT、PSS/VmRSS、电池温度、热等级、丢帧与积压（不替代 4B 真实会议质量验收）。 另在正式会话逐项验证第十章组合情形与温控优先级。
6. **真机视觉截屏**：存入 `verification_screenshots/`（手机大字号/小屏、平板横屏/分屏、中英界面、软键盘焦点、悬浮窗一致状态）。
7. **丹麦语识别单项**　按待定一确认的条件对 R1–R4 分别核验。16 kHz 下精确 5 秒为 80,000 个采样点。仓库 feature-benchmark/src/main/assets/benchmark/sample_da_speech.wav 实有 85,756 个采样点（5.35975 秒），完整文件仅供历史复现，不自行截取。依据 SingleModelBenchmarkSuite.kt 第 76–79、125–150 行和 SherpaEngines.kt 第 325–334 行，复核实际输入、转写及原始耗时与实时率，加载时间单列。界面显示通过不能替代核验。空识别、备用句、模型不符及样本无法配对均不得签收。指定 5 秒样本须同时满足识别耗时严格小于 300 ms 且 RTF 小于 0.06。

### 12.2 阶段 4B：120 分钟真实会议验收（**状态：暂未验收**，D12）

> [!IMPORTANT]
> 本阶段**暂不阻断阶段 5A 候选稳定版签收**，但任何报告中均须醒目标注「**120 分钟真实会议尚未验收**」，严禁以 15 分钟压测、历史记录或论文替代。

- **范围**：R1–R4 四组各自完成连续 120 分钟运行。
- **开测前**　复核 A01 中各组旧版材料，按待定三记录取得方式、可比性、缺口处理和判定规则。缺口未作共同确认时不得自行替代对照或判定达标。
- **验证方式**　授权会议连续回放或内录可用于同源对照和持续运行。另行现场验证麦克风、多人距离变化和混合语种。现场范围与计时见待定三。分别记录会话总时长、有效录音时长、合法暂停、切源、授权失效及故障事件时间，不自行抵扣或补时。
- **场景与判定**　仅继承 v1.0 §10.7 的场景与核查项目。覆盖自然长短句、多人重叠、数字、否定、时间、亮灭屏、切语、切源与授权失效、慢放、提词、外放恢复、过热纯录与补齐、停录复盘。四组各自连续运行 120 分钟，无崩溃、异常后台终止、内存不足退出、持续内存爬坡、任务永久等待、误录或无提示丢录。音频、字幕、待处理片段完整对账。性能与质量按本版第十三章及共同确认记录判定。持续运行、同源质量、现场声学和独立异常恢复分别出具证据，不得互代。

---

## 十三、统一验收标准（分轨门禁）与两级交付判定

### 13.1 统一指标表（D10）

| 验收项目 | 本轮阻断线（阶段 5A/5B） | SPEC / 长期目标（如实记录，不因旧模型固有局限误杀） | 依据 |
|---|---|---|---|
| APK 体积 | **`< 60 MB`** | `< 60 MB` | [SPEC.md](file:///F:/workspace/DKApp/SPEC.md#L17) |
| 离线合规 | **合并清单零 `INTERNET`/`ACCESS_NETWORK_STATE` + 英语 TTS 零联网回退** | 物理级零联网 | [SPEC.md](file:///F:/workspace/DKApp/SPEC.md#L16) · §7.1 |
| 自动开录 | 模型就绪后冷启动至开录相对同机同档旧版不退化且 ≤ 1.0 秒 | SPEC 第 100 行目标 ≤ 1.0 秒，第 324 行严格目标 < 1.0 秒单列。恰好 1 秒未达严格目标 | SPEC.md 第 100、324 行 |
| 实时常驻峰值内存 | **不含独占 7B**；相对同机同档旧 P8 的允许上涨幅度待确认，压测/长会无持续爬坡、无 OOM | `≤ 3.5 GB`（注：旧 OPPO `P9+P8 Q8` 已实测 `3735.5 MB`） | [SPEC.md](file:///F:/workspace/DKApp/SPEC.md#L18) · [PROJECT_MEMORY.md](file:///F:/workspace/DKApp/PROJECT_MEMORY.md#L255) |
| `Q4_K_M` 单体首字 | 相对同机同档旧 P8 的允许退化幅度待确认 | `< 150 ms`（注：旧平板 6 核已实测 `262.0 ms`） | [SPEC.md](file:///F:/workspace/DKApp/SPEC.md#L323) · [PROJECT_MEMORY.md](file:///F:/workspace/DKApp/PROJECT_MEMORY.md#L179) |
| 丹麦语 5 秒样本 ASR | 指定 5 秒样本 `< 300 ms` 且 `RTF < 0.06` | `< 300 ms`、`RTF < 0.06` | [SPEC.md](file:///F:/workspace/DKApp/SPEC.md#L323) |
| 异常恢复丢音 | **严格 `< 5 秒`** | `< 5 秒` | [SPEC.md](file:///F:/workspace/DKApp/SPEC.md#L326) |
| 温控触发 | L2/L3 边界 100% 准确且 L3 持续纯录 | `39°C` / `43°C` | [SPEC.md](file:///F:/workspace/DKApp/SPEC.md#L244-L245) |
| 数字评分器自检 | **`40/40`、`40/40`、`0/80`**（阻断数字成绩签收和 5B） | 同左 | 主报告 §4.1.4 |
| 持续运行 120 分钟 | **5A 标为「暂未验收」；5B 为硬门禁** | 120 分钟 | [SPEC.md](file:///F:/workspace/DKApp/SPEC.md#L326) · D12 |

### 13.2 零容忍项（任一发生即失败）

暂停误录 · 未经用户选择自动切麦 · 英语 TTS 联网回退 · 无提示丢录 · 已确认片段或字幕丢失 · 跨会话写入 · 逐段语言归属错误 · 数据库升级破坏用户数据 · 恢复造成重复记录 · `llama_jni` 静默截断报成功或 KV 丢前缀 · 使用备用文本冒充识别结果。

### 13.3 两级交付判定与交付物（A01–A08）

- **阶段 5A（候选稳定版签收）**：G01–G18 除可暂未通过的 G10 外均通过，阶段 4A 的稳定性、录音、安全和设备检查通过。依赖新版评分器的数字质量项可标为未验收。A04 可记录失败与待完成，A08 在尚未回写时记录待完成，结论在 G10 未通过时显式标注数字质量未验收，并标注「**4B（120 分钟真实会议）暂未验收**」。 R1–R4 各自提交 §12.1 证据，满足适用的 §13.1、§13.2 和已确认的 §13.4 要求。A01–A07 均须有记录，A06 先交异常恢复部分。
- **阶段 5B（最终完整签收）**：5A 基础上补齐 G10、新版数字成绩、A04、适用的 A08，以及阶段 4B（R1–R4 四组 120 分钟）全部通过。 评分器自检与 P8 数字质量分别判定，须按共同确认的标准通过数字质量验收，补齐 A06、A07 并核验全部适用条款。
- **交付物**：`A01` 基线与资产清单 · `A02` 运行时与推理安全修复报告（覆盖 1A+1B）· `A03` 语言分离与丹麦语规则报告 · `A04` 数字评测器与新旧差异报告 · `A05` 双机四组 4A 回归报告 · `A06` 异常恢复与 4B 长会报告（4B 待补）· `A07` 阶段性/最终交付判定报告 · `A08` 勘误回写记录（实施获授权后执行，5A 可记录待完成，5B 须补齐适用记录）。

### 13.4 待定指标登记表（对应待定二）

下表各项的适用签收阶段、阈值与统计方法均待项目组共同确认。测量场景仅说明证据来源。不得据此推定某阶段豁免或新增阻断条件。

| 待确认指标 | 需提供的依据 |
|---|---|
| 同机同档内存允许上涨幅度、持续爬坡判据 | 分别列出 PSS、VmRSS 的峰值和时间序列，明确判定采用的指标、观察窗口和波动处理 |
| Q4_K_M 单体首字允许退化幅度 | 两台设备各自配对的冷暖记录及波动 |
| 首个稳定字幕与完整译文等待时间 | 按语言、句长和来源分组的逐句计时、中位数与 P95 |
| 丹麦语会议识别准确率、长句漏词与重复 | 同源人工转写、对齐记录和错误分类 |
| 严重错译及否定、事件对应错误 | 独立人工复核、分母和逐句依据 |
| 温升、降温恢复、防抖和补处理负载 | 双机热状态与负载时间序列，保留既定升档边界 |
| 积压及补齐能力 | 短测与长会分别记录待处理数量、积压时长及消化速度 |
| 新版 P8 数字质量 | G10 通过后的逐题新旧差异、人工复核及四组结果。Q7 规定的 5A 例外和 5B 必验要求保持有效 |

分别在查看 4A、4B 对应修复版正式成绩前（长会旧版对照缺失按待定三处理），以同机同档旧版多轮数据确定可比条件与波动，记录共同确认的统计量、分母、允许范围及适用阶段。未确认时可测量并注明待确认，不得用历史成绩代替。A07 逐组逐项列出通过、失败、待确认或未验收及证据位置，禁止用平均结果掩盖单组失败。

---

## 十四、明确延后 / 不纳入本轮项总表

> 以下条目经核查真实存在，其中非录音部分按方案范围登记延后，避免在讨论或验收时被误判为“遗漏”。

| 类别 | 编号 / 项 | 原严重度 / 性质 | 延后原因与后续触发点 |
|---|---|---|---|
| P20 审计 | `DK-V4-04` 多步持久化写缺事务 | 中危 | 录音清理、恢复及删除竞争纳入本轮。钉选和单词本事务可延后 |
| P20 审计 | `DK-V1-02` 主线程/组合期同步扫模型目录 | 中危 | 默认延后。若 4A 自动开录超过 1.0 秒，先采集启动耗时证据，确认扫描导致超时后提请纳入修复并复测，未达标不得签收 |
| P20 审计 | `DK-V1-03` QS Tile 模型未就绪遗留 FGS + WakeLock | 低危 | 入下一批 |
| P20 审计 | `DK-V2-07` `commitLoop` `runCatching` 吞 `CancellationException` | 低危 | 若 1A 停录改造顺手消除则一并记录，否则入下一批 |
| P20 审计 | `DK-V4-05` 导出文件名秒级碰撞 / 非原子写 | 低危 | 入下一批 |
| P20 审计 | `DK-V5-02` OCR ROI 不可变 Bitmap 对比度拉伸无效 | 低危 | 入下一批 OCR 专项 |
| P20 审计 | `DK-V6-01` 语义索引与删会话外键竞态 | 低危 | 入下一批 |
| P20 审计 | `DK-V8-01` Benchmark 回调同步 `sampleMemory()` | 低危 | 入下一批（4A 压测期注意扣除或注明） |
| 离线管线 | D2–D4 训练/评测脚本缺陷（主报告 §4.2，含 D12 复用忽略 `seed` 等） | 管线缺陷 | 本轮不训新模型；下一轮模型研发前必先修复 |
| 量化 UI | [SettingsAndOnboardingScreens.kt](file:///F:/workspace/DKApp/feature-session/src/main/kotlin/com/dkapp/session/SettingsAndOnboardingScreens.kt#L407-L411) 缺 `IQ4_NL` 选项 | 功能项 | D11 本轮仅验收 `Q8_0`/`Q4_K_M`，且 `IQ4_NL` 存在权衡（E3） |
| 声纹与音频 | 声纹阈值（`0.56` vs `0.72`）、HAC 长会耗时、`estimateConfidence`（`0.88` 为离散启发值非准确率）、`SPEC §3.3` 导入接线 | 调优/说明 | 入后续会议/声纹专项 |
| 许可与校验 | `third_party/piper-phonemize` AAR（eSpeak NG / GPL 义务）与本地 `CAM++` SHA（`231fe146` vs 上游 `1068e4ac`） | 合规提示 | 仅限个人离线自用无直接阻塞；**若未来对外分发前必先处理** |

---

## 十五、失败处理与后续模型研发启动边界

- **失败回退原则**：任一阶段失败须保留失败现场日志、原始音频、数据库副本与逐句输出；回退必须先在副本验证；未经用户明确授权，不得自动回滚代码、清空数据库或覆盖真实用户数据。
- **下一轮模型研发准入**　仅在 5A 完成、获得可信的真实错误分布、修复 D2–D4 离线管线缺陷并完成语料人工审计后，方可另行申请启动训练或微调。
- 申请与实施分别授权。未通过 5B 前不得宣称长会问题已经解决。
