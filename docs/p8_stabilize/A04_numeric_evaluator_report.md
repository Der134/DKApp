# A04：数字与时钟评测器 v1.3.2 自检及新旧重算报告（阶段 1D / G10）

> **状态**：G10 双入口本地自检 **通过**（原件 `scripts/p19_common.py` 及 14 个历史引用方、`scripts/p17_mt_eval_fixes.py`、`p19_eval_sets/p19_num_clock_probe.jsonl` 均保持只读未改）。  
> **数据缺口声明**：本地仓库与 `local_readonly_cache/` 中**不存在** P8（`Q8_0`/`Q4_K_M`）的 `p19_num_clock_probe`（`nc_40`）逐题预测文件，亦**不存在** `scratch/m3_3_audit` 归档目录。本报告仅对本地实存的非盲预测材料重算，**严格排除盲测集 `p16_wild_real_150*`**。  
> **可复现交付**：`p19_eval_sets/p19_num_clock_{probe,equiv_40}_v13.jsonl` 及 `.sha256` 旁车已通过 `git add -f` 纳入 Git 跟踪（提交 `7fad602`），并附独立相对路径生成脚本 `scripts/gen_p19_v13_eval_sets.py`。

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
| `docs/p8_stabilize/a04_rescore_diff.json` | 逐题新旧差异原始 JSON | `8,727` | 见仓库文件 |

### v13.2 复审补修要点
- **规范化单位标签（`number_units`）**：`DKK`（含丹麦语单数 `krone` 与复数 `kroner`）、`PERCENT`、`KG`、`G`（不与 `克朗`/`千克` 混淆）、`L`、`ML`、`KM`、`M`、`CM`、`MM`、`M2`、`MIN`、`HOUR`、`DAY`、`WEEK`、`MONTH`、`YEAR`、`DEG_C`、`KMH`、`PCS`、`NONE`。
- **锚定单位的单位数词提取**：在丹麦语源句与中/英译文中提取紧接测量/货币/计数单位的单个词数（如 `to kg` / `fem liter`、`两公斤` / `五升`、`two kg` / `five liters`）。
- **有序数列与单位对齐**：改 `Counter` 为严格有序 `hf["numbers"] != exp_numbers`，并在 `mode="full"` 对 `eu != "NONE"` 逐位校验 `unit_mismatch`，拦住多事件金额、数量与单位交换错答。
- **定点数字序列化**：`gen_p19_v13_eval_sets.py` 使用 `format(n, "f")` 写入 JSONL（`"50"` 而非 `"5E+1"`）。

---

## 2. G10 双入口独立自检结果

运行命令：

```powershell
python -m unittest -v scripts/test_p19_common_v13.py
python -m unittest discover -s scripts -p "test_p19_*.py"
```

实测输出：
- `scripts/test_p19_common_v13.py`：**`Ran 10 tests in 0.180s — OK`**
- `discover -s scripts -p "test_p19_*.py"`：**`Ran 38 tests in 4.776s — OK (skipped=1)`**

| 验收项 | 期望 | 实测 | 结论 |
|---|---:|---:|---|
| 原始金标（`score_num_clock_probe(..., mode="full")`） | `40/40` | `40/40`（`manual_review=0`） | 通过 |
| 无歧义等价表达（`p19_num_clock_equiv_40_v13.jsonl`） | `40/40` | `40/40`（`manual_review=0`） | 通过 |
| 原始 `probe_nc.py` 40 条极简 `cases` | `numeric_probe` `40/40` | `40/40` | 通过 |
| 原始 `probe_nc.py` 80 条构造错答（前置 `6` × 40 + 后置 `6` × 40） | 旧版复现 `51/80`；新版 `0/80` | 旧版 `27/40 + 24/40 = 51/80`；新版 `numeric_probe` 与 `full` 双模式均 **`0/80`** | 通过 |
| 原始 `probe_nc.out` 8 条 `verify` 逐字用例 | 核心判定一致 | 下表 8/8 `_evaluate_core` 一致；超短串 `"3:30见。"` 仅被 `p18_common` `target_script_failed` 拦截 | 通过 |
| 多事件金额/数量/单位交换反例（中/英，含单数 `krone`） | 正例全过、交换全拒 | 全部命中（`test_04c`） | 通过 |
| `nc_17` / `nc_20` Q5 时段规则 | 全命中 | 全部命中 | 通过 |
| `MANUAL_REVIEW` 隔离（`halv 1 og halv 2`） | 不算对、留分母 | `total=2, hits=1, manual_review_count=1` | 通过 |
| 跨端 `normalize_danish_for_mt` 对齐（两份 JSON 夹具） | 100% 一致 | `25/25 + 16/16` 全一致 | 通过 |
| 4 份只读原件 SHA-256 校验 | 未改动 | 全部匹配 | 通过 |

### 2.1 `probe_nc.out` 8 条逐字 `verify` 核对明细

| `src` | `hyp` | `_evaluate_core` | `verify_num_clock_translation` | `reasons` |
|---|---|---|---|---|
| `120,50 kr.` | `120.99丹麦克朗` | `False` | `False` | `number_mismatch:expected=['120.5'],got=['120.99']` |
| `120 kr.` | `120.99丹麦克朗` | `False` | `False` | `number_mismatch:expected=['1.2E+2'],got=['120.99']` |
| `3.500 kr.` | `3500丹麦克朗` | `True` | `True` | `[]` |
| `Mød mig klokken fem i halv fem.` | `请在4:30见我。` | `False` | `False` | `clock_mismatch:expected=[(4, 25)],got=[(4, 30)]` |
| `hundrede og en halv krone` | `101克朗` | `False` | `False` | `number_mismatch:expected=['100.5'],got=['101']` |
| `hundrede og en halv krone` | `100.5克朗` | `True` | `True` | `[]` |
| `Vi ses halv 4.` | `3:30见。` | `True` | `False` | `['target_script_failed']`（仅 `p18_common` 单汉字脚本校验，非数字/时钟错误；配 `"我们3:30见。"` 返回 `True`） |
| `Mød mig halv fem og halv seks.` | `4:30和5:30见。` | `True` | `True` | `[]` |

---

## 3. 非盲历史材料新旧重算差异

> 原始逐题输出见 [a04_rescore_diff.json](file:///F:/workspace/DKApp/docs/p8_stabilize/a04_rescore_diff.json)。

### 3.1 P19.2 v3 BF16 裸模 `nc_40` 预测（本地唯一含 `nc_40` 逐题输出）

| 模型标签 | 源文件 SHA-256 前缀 | 旧版 `p19_common` | 新版 `v13.2`（`full`） | 新版 `v13.2`（`numeric_probe`） | `MANUAL_REVIEW` | 差异题数 |
|---|---|---:|---:|---:|---:|---:|
| `ep1p5_a128` | `cedbf4a6...` | `34/40` (`0.850`) | `31/40` (`0.775`) | `34/40` (`0.850`) | `0` | `3` |
| `ep2p0_a128` | `7f73e16f...` | `34/40` (`0.850`) | `30/40` (`0.750`) | `34/40` (`0.850`) | `0` | `4` |

差异原因全部为 **Q5 擅加未指定时段「下午」**（数值本身正确，故 `numeric_probe` 仍为 `34/40`）：
- `ep1p5_a128`：`nc_15`（`下午两点半`）、`nc_16`（`下午三点半`）、`nc_17`（`下午四点半`）
- `ep2p0_a128`：`nc_14`（`下午一点半`）、`nc_15`（`下午两点半`）、`nc_16`（`下午三点半`）、`nc_17`（`下午四点半`）

### 3.2 P8 非盲集盘点（`m3_per_item_preds_and_scores.json`）

- 已核实 `p8_Q8_0`、`p8_Q4_K_M`、`p8_IQ4_XS` 均含非盲集 `clean_pure` (`109`)、`p11_aligned` (`75`)、`p16_wild_dev_17` (`17`)，均**不含** `p19_num_clock_probe`。
- 已严格排除盲测集：`p16_wild_real_150`、`p16_wild_real_150_otsl_clean`。
- **待补**：P8 的 `nc_40` 逐题预测待连机/后续评测采集后，直接复用冻结版 `p19_common_v13.py` 与 `p19_num_clock_probe_v13.jsonl` 评分；历史 `37/40`（P19.3 v4）仅供参考，**本报告不触发任何 v4 晋级**。
