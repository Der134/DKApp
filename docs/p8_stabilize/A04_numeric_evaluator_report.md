# A04：数字与时钟评测器 v1.3.2 自检及三层口径重算报告（阶段 1D / G10）

> **状态**：G10 标记为 **`待项目组确认`**（按 Q7 **不阻断第二批 4A**，阻断新版数字成绩签收及 5B）。  
> **三层口径分离**：本报告严格将「数字语义核心 `_evaluate_core`」「专项探针评分器 `score_num_clock_probe`」「完整训练过滤入口 `verify_num_clock_translation`」分列汇报，**禁止混合计算通过率**；未擅自放宽 `scripts/p18_common.py`（`git diff scripts/p18_common.py` 为空）。  
> **原件与数据缺口声明**：4 份不可变原件及 14 个历史 `p19_*.py` 引用方保持只读未改。本地仓库与 `local_readonly_cache/` 中**不存在** P8（`Q8_0`/`Q4_K_M`）的 `p19_num_clock_probe`（`nc_40`）逐题预测文件，亦**不存在** `scratch/m3_3_audit` 归档目录；**不得使用 P19.2 / P19.3 历史预测代替 P8 数字质量**。严格排除盲测集 `p16_wild_real_150*`。  
> **可复现交付**：`p19_eval_sets/p19_num_clock_{probe,equiv_40}_v13.jsonl` 及 `.sha256` 旁车已在提交 `7fad602` 纳入 Git 跟踪；第二轮三层拆分与逐题输出更新见提交 `7bab556`。

---

## 1. 冻结产物与 SHA-256 指纹

| 文件 | 用途 | 字节数 | SHA-256 |
|---|---|---:|---|
| `scripts/p19_common_v13.py` | 新版独立评测器（`p19_common_v13.2`） | `54,218` | `5a06e3a0444a9a5c33d919da63e26c2cda9e395875c6661da4ae7c830ab15c47` |
| `scripts/gen_p19_v13_eval_sets.py` | 相对路径可复现夹具生成脚本 | `4,998` | `192a64815de6cb70757430568f333f35ee4f2b8da699fd6e136fa5b78804b425` |
| `p19_eval_sets/p19_num_clock_probe_v13.jsonl` | 40 题结构化探针（含 `number_units`、定点数字、`nc_20` `period="morning"`） | `16,290` | `2d2ebc9919aae47a34953a30ee0296bae1188570889130c45b220f251cbf63c1` |
| `p19_eval_sets/p19_num_clock_equiv_40_v13.jsonl` | 40 题无歧义等价表达集 | `6,999` | `3e03c6414b0c7a5c085d9f1c9a836a7b853c9b432a32d2087b42b7e533003d8c` |
| `scripts/p19_common.py`（只读原件） | 旧版评分器对照 | `38,766` | `1e59783737f4357c594700af9a0add606f09bb13279c3a2f6ad67f6ba8e5dc56` |
| `p19_eval_sets/p19_num_clock_probe.jsonl`（只读原件） | 旧版 40 题探针 | `23,361` | `d2a79e23b53d82595f6b44764db1eb4d102becebeab9882e09cccfac5315075d` |
| `docs/p8_stabilize/a04_rescore_diff.json` | 三层摘要、8 条逐字 `verify` 与新旧差异 JSON | `12,169` | `285c44b30f4f8370c9fc02febb582439db0d542b4f577c04ac988a5e94639ef3` |

### v13.2 关键机制
- **规范化单位标签（`number_units`）**：`DKK`（含单数 `krone` 与复数 `kroner`）、`PERCENT`、`KG`、`G`、`L`、`ML`、`KM`、`M`、`CM`、`MM`、`M2`、`MIN`、`HOUR`、`DAY`、`WEEK`、`MONTH`、`YEAR`、`DEG_C`、`KMH`、`PCS`、`NONE`。
- **有序数列与单位对齐**：严格有序 `hf["numbers"] != exp_numbers`，并在 `mode="full"` 校验 `unit_mismatch`，拦住多事件金额、数量与单位交换错答（`test_04d`）。
- **`MANUAL_REVIEW` 严格隔离**：`MANUAL_REVIEW` **不算正确，也不移出分母**（`test_07` 验证 `total=2, hits=1, manual_review_count=1`）。

---

## 2. 第二轮 Python 回归测试结果

```powershell
python -m unittest -v scripts/test_p19_common_v13.py
python -m unittest discover -s scripts -p "test_p19_*.py"
python -m unittest -v scripts/test_p18_common.py
```

实测输出：
- `scripts/test_p19_common_v13.py`：**`Ran 11 tests in 0.444s — OK`**
- `discover -s scripts -p "test_p19_*.py"`：**`Ran 39 tests in 15.204s — OK (skipped=1)`**
- `scripts/test_p18_common.py`：**`Ran 39 tests in 4.105s — OK (skipped=1)`**

---

## 3. G10 三层口径独立汇报（严禁混合计算）

| 层级 | 入口 | 指标 | 实测 | 结论 |
|---|---|---|---|---|
| **第一层：数字语义核心** | `_evaluate_core` | 原始 `probe_nc.out` 8 条逐字用例 | **`8/8`** 与预期一致 | 核心规则一致 |
| **第二层：专项评分器** | `score_num_clock_probe` | 金标 `40/40` · 等价 `40/40` · 极简 `cases` `40/40` · 原始 80 条构造错答（旧版复现 `51/80` = `27/40+24/40`）· `MANUAL_REVIEW=0` · 多事件交换反例（`test_04d`） | **`40/40` · `40/40` · `40/40` · 双模式 `0/80` 放行 · 全命中** | 专项评分通过 |
| **第三层：完整训练过滤入口** | `verify_num_clock_translation` | 原始 `probe_nc.out` 8 条逐字用例 | **`7/8`** 与预期一致（1 条差异见 §3.1） | **`待项目组确认`** |

其他专项核验：
- `nc_17` / `nc_20` Q5 时段规则：全命中（`test_05`）。
- 跨端 `normalize_danish_for_mt` 对齐（两份夹具）：`25/25 + 16/16` 全一致（`test_08`）。
- 4 份只读原件与 `scripts/p18_common.py`：全部未改动。

### 3.1 `probe_nc.out` 8 条逐字 `verify` 明细（预期 / 核心 / 完整入口 / 规则）

| # | `src` | `hyp` | 预期 | `_evaluate_core` | `verify_num_clock_translation` | `reasons` / 失败规则 |
|---:|---|---|---:|---:|---:|---|
| 1 | `120,50 kr.` | `120.99丹麦克朗` | `False` | `False` | `False` | `number_mismatch:expected=['120.5'],got=['120.99']` |
| 2 | `120 kr.` | `120.99丹麦克朗` | `False` | `False` | `False` | `number_mismatch:expected=['1.2E+2'],got=['120.99']` |
| 3 | `3.500 kr.` | `3500丹麦克朗` | `True` | `True` | `True` | `[]` |
| 4 | `Mød mig klokken fem i halv fem.` | `请在4:30见我。` | `False` | `False` | `False` | `clock_mismatch:expected=[(4, 25)],got=[(4, 30)]` |
| 5 | `hundrede og en halv krone` | `101克朗` | `False` | `False` | `False` | `number_mismatch:expected=['100.5'],got=['101']` |
| 6 | `hundrede og en halv krone` | `100.5克朗` | `True` | `True` | `True` | `[]` |
| 7 | `Vi ses halv 4.` | `3:30见。` | `True` | **`True`** | **`False`** | **`target_script_failed`** — `scripts/p18_common.py:1018-1027` `target_script_ok` 要求 `src_lat >= 6` 时 `cjk >= 2`（本例 `src_lat=9`、`cjk=1`）。**未**放宽 `p18_common.py`，保留该差异并交项目组确认口径。 |
| 8 | `Mød mig halv fem og halv seks.` | `4:30和5:30见。` | `True` | `True` | `True` | `[]` |

> 说明：#7 `"Vi ses halv 4." -> "3:30见。"` 的核心数字/时钟语义正确，但被完整训练过滤入口的上游语言脚本校验拦截。在项目组拍板是否保留上游 `target_script_ok` 严格规则前，**不得将完整入口记为 `8/8` 全部通过**，故 G10 诚实标注为 **`待项目组确认`**（按 Q7 不阻断 4A）。

---

## 4. 非盲历史材料新旧重算差异

> 原始逐题输出见 [a04_rescore_diff.json](file:///F:/workspace/DKApp/docs/p8_stabilize/a04_rescore_diff.json)（`12,169 B` / `285c44b3...`）。

### 4.1 P19.2 v3 BF16 裸模 `nc_40` 预测（本地唯一含 `nc_40` 逐题输出，不可替代 P8）

| 模型标签 | 源文件 SHA-256 前缀 | 旧版 `p19_common` | 新版 `v13.2`（`full`） | 新版 `v13.2`（`numeric_probe`） | `MANUAL_REVIEW` | 差异题数 |
|---|---|---:|---:|---:|---:|---:|
| `ep1p5_a128` | `cedbf4a6...` | `34/40` (`0.850`) | `31/40` (`0.775`) | `34/40` (`0.850`) | `0` | `3` |
| `ep2p0_a128` | `7f73e16f...` | `34/40` (`0.850`) | `30/40` (`0.750`) | `34/40` (`0.850`) | `0` | `4` |

差异原因全部为 **Q5 擅加未指定时段「下午」**（数值本身正确，故 `numeric_probe` 仍为 `34/40`）：
- `ep1p5_a128`：`nc_15`、`nc_16`、`nc_17`
- `ep2p0_a128`：`nc_14`、`nc_15`、`nc_16`、`nc_17`

### 4.2 P8 非盲集盘点（`m3_per_item_preds_and_scores.json`）

- 已核实 `p8_Q8_0`、`p8_Q4_K_M`、`p8_IQ4_XS` 均含非盲集 `clean_pure` (`109`)、`p11_aligned` (`75`)、`p16_wild_dev_17` (`17`)，均**不含** `p19_num_clock_probe`。
- 已严格排除盲测集：`p16_wild_real_150`、`p16_wild_real_150_otsl_clean`。
- **待补**：P8 的 `nc_40` 逐题预测缺失，待后续采集后使用冻结版 `p19_common_v13.py` 与 `p19_num_clock_probe_v13.jsonl` 评分；历史 P19.3 v4 成绩（`37/40`）不得替代 P8 数字质量，且本报告不触发任何 v4 晋级。
