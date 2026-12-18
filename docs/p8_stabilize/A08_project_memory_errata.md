# A08：`PROJECT_MEMORY.md` 勘误回写记录（Q8 / E1–E10）

> **状态**：已完成本地回写并保留**未暂存 / 未提交**（`M PROJECT_MEMORY.md`），完整保留原有 `+110/-1` 未提交改动及纯 **LF** 换行符（`CRLF = 0`）。

## 1. E1–E10 逐条核实与回写状态

| 编号 | 行号 | 核实结论 | 状态 |
|---|---|---|---|
| E1 | L324 | Kotlin `RegexOption.IGNORE_CASE` 已支持 Unicode；Android 忽略内联 `(?u)`；跨端唯一真实差异是 `U+00A0` NBSP | 已回写 |
| E2 | L332 | 完整 `verify_num_clock_translation` 会拒绝 `120,50->120.99`；真正漏放行的是整数 `120->120.99` | 已回写 |
| E3 | L356 | `IQ4_NL` 在 `ZH→DA` `-0.7191`、OCR 清洗后 `-0.0817`（`7.0424` vs `7.1241`，`DKApp_Research_20261218.md:297-303`），但在 `clean_pure` (`+0.0405`)、`p11_aligned` (`+0.0735`) 略退且大 `+45 MiB`，不支持无条件全面替换 | 已回写 |
| E4 | L337 | `human_audit_50` 有 `40/50` 抽自 `865` 条新增行（占全库 `12,945` 行的 `6.68%`），不可直接外推为全库错误率 | 已回写 |
| E5 | L340 | `PriorityEngineGate` 保留高/低优先级双队列仅修竞态，禁止替换为普通 FIFO `Mutex` | 已回写 |
| E6 | L340 | 实际 7 高危为 `DK-V2-01/02/03`、`DK-V3-01/02`、`DK-V4-01/02`；`DK-V4-03`/`DK-V5-01`/`DK-V1-01` 均为中危 | 已回写 |
| E7 | L323 | `nc_17` E2E 预处理后 `7/7` 输出「凌晨4点30分」（裸模 `0/7`）；`half_hour` `12→10` 仅 `ep1p5_a128`；前导零尚未证实为唯一原因 | 已回写 |
| E8 | L130 | 基线 `codex/projectplan` 实为 `version = 4`（本分支 `codex/p8-stabilize` 升至 `version = 5`） | 已回写 |
| E9 | L340 | 附注 `FINDINGS.md` 标题写 `低危（7）` 实列 8 条（总数 `7+9+8 = 24`） | 已回写 |
| E10 | L340 | 附注 `DK-V3-02` 主报告「中」指修复成本，风险等级仍为高危 | 已回写 |

## 2. 换行符核验

- 回写前：`166879 B, CRLF=0`
- 回写后：`168052 B, CRLF=0`（纯 LF，零换行符污染）

## 3. 相对回写前快照（`PROJECT_MEMORY.md.pre`）的精确统一差异

```diff
--- PROJECT_MEMORY.md.pre
+++ PROJECT_MEMORY.md
@@ -129,3 +129,3 @@
 
-## 6. Room 数据库 Schema（`version = 2`）与导出逻辑
+## 6. Room 数据库 Schema（基线 `version = 4`，`codex/p8-stabilize` 升至 `version = 5`）与导出逻辑
 
@@ -322,4 +322,4 @@
 2. **`HyMt3Engine.translate` 缺失 `sourceLang` 隔离**：[HyMt3Engine.kt](core-mt/src/main/kotlin/com/dkapp/mt/HyMt3Engine.kt#L174) 未传 `sourceLang`，无条件对 `targetLang in {"中文","英语"}` 执行丹麦语预归一化，导致 [DictionaryAiHelper.kt](core-dictionary/src/main/kotlin/com/dkapp/dictionary/DictionaryAiHelper.kt#L49-L63) 等英→中/中→英路径把英文 `"Douglas firs"` 误改为 `"Douglas 80"`、西语 `"tres"` 误改为 `"60"`；且 `DailySessionCoordinator` 重复调用 `normalizeClockTrapsForMt`、`SessionRefiner` 绕过二十进制预归一化。
-3. **补零 24h 时钟格式诱发“凌晨”幻觉**：`_normalize_clock_traps_for_mt` / `normalizeClockTrapsForMt` 输出 `kl. 04:30`、`kl. 03:30`，导致 **D2-v4 全部 7 候选** 在 `nc_17`（`"Butikken lukker klokken halv fem i dag."`）集体幻觉出 **`"这家商店今天凌晨4点30分关门。"`**（裸模能正确译出 `"四点半"`），令 `half_hour` 从裸模 `12/12` 反跌至 E2E `10/12`。
-4. **Kotlin JVM 正则缺少 `(?u)`（`UNICODE_CASE`）**：[DanishMtPreNormalizer.kt](core-danish-nlp/src/main/kotlin/com/dkapp/nlp/DanishMtPreNormalizer.kt#L21-L29) 全大写 OCR 场景（`"TRESÅRSFØDSELSDAGEN"`、`"HALV ÉT"`）端云行为分叉；另 `alreadyHasKlPrefix` 缺词边界（`"Cykl halv otte"`）、`hundredeOgRegex` 漏防 `halvt/halve` 与 `hundred`。
+3. **补零 24h 时钟格式诱发“凌晨”幻觉（E7 勘误）**：直接核查 `scratch/m3_3_audit/preds_bf16_*.json` 全部 7 份文件确认：E2E 预处理后 **`7/7`** 在 `nc_17` 输出 `"凌晨4点30分"`（裸模 **`0/7`**；裸模另有 3 份擅加「下午」、2 份小时错误）；`half_hour` 分数从 `12→10` 下降仅 `ep1p5_a128`（`ep2p0_a128` 持平 `10→10`，其余 5 个由 `4..9→10`）。前导零**尚未证实为唯一原因**，时间格式消融须固定模型、模板与解码条件。
+4. **正则大小写与跨端差异（E1 勘误）**：Kotlin `RegexOption.IGNORE_CASE` **已支持** Unicode 大小写，且 Android 明确忽略内联 `(?u)`；主报告 91 条跨端实测中**唯一真实差异是不换行空格 `U+00A0`**（JVM 旧版 `\s` 保留原样，Python 改写为 `kl. 07:30`）。另 `alreadyHasKlPrefix` 缺词边界（`"Cykl halv otte"`）、`hundredeOgRegex` 漏防 `halvt/halve` 与 `hundred`。
 
@@ -331,3 +331,3 @@
 9. **D4 `ci95_hi <= +0.05` 统计效力陷阱**：`clean_pure (n=109)` 与 `p11_aligned (n=75)` CI 半宽固有约 `±0.15..±0.20`，原阈值实质要求显著优于 P8 而非非劣（须在 D1-v5 前**预先注册**校准后的点估计上限 + 合理 CI95 上界）。
-10. **评测集与 Verifier 缺陷**：[p19_num_clock_probe.jsonl](p19_eval_sets/p19_num_clock_probe.jsonl) 拒收合法 `"X点30分"`、`nc_06..nc_30` 边界防护不全；[p19_common.py](scripts/p19_common.py#L457-L609) `verify_num_clock_translation` 含 `_MIN_AROUND_HALV_RE` 死代码、`L550` 重复分支、`hundrede og en halv` 误算 `101`、千分位 `3.500` 误拒而 `120,50->120.99` 漏过 4 处漏洞。
+10. **评测集与 Verifier 缺陷（E2 勘误）**：[p19_num_clock_probe.jsonl](p19_eval_sets/p19_num_clock_probe.jsonl) 拒收合法 `"X点30分"`、`nc_06..nc_30` 边界防护不全；[p19_common.py](scripts/p19_common.py#L457-L609) `verify_num_clock_translation` 含 `_MIN_AROUND_HALV_RE` 死代码、`L550` 重复分支、`hundrede og en halv` 误算 `101`、千分位 `3.500` 误拒；**完整调用经前置规则会拒绝 `120,50->120.99`，真正漏放行的是整数 `120->120.99`**。
 
@@ -336,6 +336,6 @@
 12. **KL 锚点稀释与自抵消**：[p19_m2_common.py](scripts/p19_m2_common.py#L552-L568) 用全微批 `valid_batch_toks` 稀释 KL 5–10×，且锚点行仍计算 `weight=1.0` CE 对冲 KL（2-seed `clean_pure Δ=-0.0073, p=0.74` 无效），`ref` 前向也在 `model.train()` 下运行。
-13. **`M2.4` 数据毒性残留**：[p19_m2_4_human_audit_50.jsonl](local_readonly_cache/p19_m3_3_review/p19_m2_4_human_audit_50.jsonl#L13-L50) 实查出 6–8 处缺陷（12%–16%）：`L48`（`weight=1.75`）为截断德语、`L22` `UD AF HUSET -> 屋内`、`L45`（`weight=1.75`）`ødestoffer -> 稳定剂` + `...”` 乱码、`L42`（`weight=1.75`）源文含汉字乱码 `略` 与漏译 `SOJALECITHIN`、`L15` `Stjerneskud -> 星陨`、`L21/24` `rødspættefilet -> 红鱼柳`。
+13. **`M2.4` 数据毒性残留（E4 勘误）**：[p19_m2_4_human_audit_50.jsonl](local_readonly_cache/p19_m3_3_review/p19_m2_4_human_audit_50.jsonl#L13-L50) 50 条样本中有 **`40/50` 抽自 `865` 条新增行（仅占全库 `12,945` 行的 `6.68%`），`6–8/50` 不可直接外推为全库错误率**；具体样本缺陷包括：`L48`（`weight=1.75`）为截断德语、`L22` `UD AF HUSET -> 屋内`、`L45`（`weight=1.75`）`ødestoffer -> 稳定剂` + `...”` 乱码、`L42`（`weight=1.75`）源文含汉字乱码 `略` 与漏译 `SOJALECITHIN`、`L15` `Stjerneskud -> 星陨`、`L21/24` `rødspættefilet -> 红鱼柳`。
 
 #### D. P2 & P3 — P20 端侧运行时加固（24 项）与真机发版尾项
-14. **P20 Android 非 UI 运行时安全与数据完整性（7 高危 P0 + 9 中危 + 8 低危，详见 [FINDINGS.md](file:///D:/workspace/DKApp_code_review/03_findings/FINDINGS.md)）**：`DK-V2-01`（恢复 ASR 静音缺 `NonCancellable` 致 M4A 全零）、`DK-V3-02`（`PriorityEngineGate` 竞态）、`DK-V3-01` & `DK-V1-01`（7B 精校缺统一 `EngineArbiter` 独占租约）、`DK-V2-02/03`（停录未排空 + 内录拒权未恢复麦）、`DK-V4-01`（`sessions.isRecovered` 死字段 + 无 `endedAt IS NULL` 崩溃恢复 + 长录强杀丢 `moov`）、`DK-V4-02`（`fallbackToDestructiveMigration` 危险清库）、`DK-V4-03`（SAF 路径穿越 + 非原子写入）、`DK-V5-01`（只读 SQLite 句柄缺引用计数）。
+14. **P20 Android 非 UI 运行时安全与数据完整性（7 高危 P0 + 9 中危 + 8 低危，详见 [FINDINGS.md](file:///D:/workspace/DKApp_code_review/03_findings/FINDINGS.md)；E5/E6/E9/E10 勘误）**：实际 7 高危为 **`DK-V2-01/02/03`、`DK-V3-01/02`、`DK-V4-01/02`**；`DK-V4-03`、`DK-V5-01`、`DK-V1-01` 均为**中危**（`FINDINGS.md` 标题写 `低危（7）` 实列 8 条，总数 `7+9+8 = 24`）；`DK-V3-02`（`PriorityEngineGate` 授予/取消竞态，主报告“中”指修复成本、风险仍为高危）须保留高/低优先级双队列并仅修竞态，**禁止替换为普通 FIFO `Mutex`**。其余：`DK-V2-01`（恢复 ASR 静音缺 `NonCancellable` 致 M4A 全零）、`DK-V3-01` & `DK-V1-01`（7B 精校缺统一 `EngineArbiter` 独占租约）、`DK-V2-02/03`（停录未排空 + 内录拒权须暂停提示、D05 禁止自动切麦）、`DK-V4-01`（`sessions.isRecovered` 死字段 + 无 `endedAt IS NULL` 崩溃恢复 + 长录强杀丢 `moov`）、`DK-V4-02`（`fallbackToDestructiveMigration` 危险清库）、`DK-V4-03`（中危：SAF 路径穿越 + 非原子写入）、`DK-V5-01`（中危：只读 SQLite 句柄缺引用计数）。
 15. **发版与设备尾项**：OPPO Find X9 Ultra (`<600dp`) P17 Phase 2 抽检待补；P17 Phase 4 (`dk_ocr_aux.db`) + P19 M1 双专名库 + 最终 MT GGUF + P20 APK 尚未统一推机增量验收；`docs/p19_data_curation_spec.md` 与 `PROJECT_MEMORY.md` 待统一收口提交；后续若继续 P19.4 云端实验需重新调用 `create_colab_runtime` 申请 A100 High-RAM。
@@ -355,3 +355,3 @@
 | **多进程并行 `strict_bs1` 推理（5 进程共享 A100）** | `P19.3 Step 4b` | ✅ **效率路线成立**。5 进程约 `25/80 GB` VRAM，零精度漂移，推理从 `~2.5h` 缩至 `~40min`（建议写入脚本 `--only-tags`/`--select-only` 一等支持）。 |
-| **`IQ4_NL` vs `IQ4_XS` 量化对照 + FP32→F16 直出** | `M3.1` / `M3.2` | ✅ **`IQ4_NL` 整体优于 `IQ4_XS`**，端侧已支持；FP32→F16 直出已入代码待验证（`imatrix` 需补第 6 桶 `clean_zh2da`）。 |
+| **`IQ4_NL` vs `IQ4_XS` 量化对照 + FP32→F16 直出（E3 勘误）** | `M3.1` / `M3.2` | ⚠️ **不支持无条件全面替换**：M3.1 中 `IQ4_NL` 在 `ZH→DA` 改善最明显 `-0.7191`，OCR 清洗后改善 `-0.0817`（`7.0424` 对 `7.1241`，`DKApp_Research_20261218.md:297-303`），但 `clean_pure`（`+0.0405`）与 `p11_aligned`（`+0.0735`）均略退，且体积大 `+47,185,920 B`（`45 MiB`）；FP32→F16 直出已入代码待验证（`imatrix` 需补第 6 桶 `clean_zh2da`）。 |
 | **`DKAPP_ENABLE_KLEIDIAI=ON` vs `OFF`** | `P9` | ❌ **`ON` 致 PSS 翻倍（`5.3->8.8 GB`）且 7B 降速**，永久锁定 `OFF`。 |
```
