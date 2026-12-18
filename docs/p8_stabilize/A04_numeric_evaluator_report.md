# A04：数字与时钟评测器 v1.3.1 自检及新旧重算报告（阶段 1D / G10）

> **状态**：G10 双入口本地自检 **通过**（原件 `scripts/p19_common.py` 及 14 个历史引用方、`scripts/p17_mt_eval_fixes.py`、`p19_eval_sets/p19_num_clock_probe.jsonl` 均保持只读未改）。  
> **数据缺口声明**：本地仓库与 `local_readonly_cache/` 中**不存在** P8（`Q8_0`/`Q4_K_M`）的 `p19_num_clock_probe`（`nc_40`）逐题预测文件，亦**不存在** `scratch/m3_3_audit` 归档目录。本报告仅对本地实存的非盲预测材料重算，**严格排除盲测集 `p16_wild_real_150*`**。  
> **Git 说明**：`p19_eval_sets/*v13*` 受 `.gitignore` 规则忽略，已保留在磁盘并附 `.sha256` 旁车，未强制 `git add -f`。

---

## 1. 冻结产物与 SHA-256 指纹

| 文件 | 用途 | SHA-256 |
|---|---|---|
| `scripts/p19_common_v13.py` | 新版独立评测器（`p19_common_v13.1`） | `c52be266daab06b312961078e184c2cd1e39435845edfcaf44470f371c7ed1c8` |
| `p19_eval_sets/p19_num_clock_probe_v13.jsonl` | 40 题结构化探针（含 `nc_20` `period="morning"`） | `1b8ed23b5837115f4d657a8d7428dfae7d3372e7c1e1b4e3cd559842d2aadc0b` |
| `p19_eval_sets/p19_num_clock_equiv_40_v13.jsonl` | 40 题无歧义等价表达集 | `01344a4d8eab4251a10b077adda6ceaee1dd82603ed83d803941eef021d30781` |
| `scripts/p19_common.py`（只读原件） | 旧版评分器对照 | `1e59783737f4357c594700af9a0add606f09bb13279c3a2f6ad67f6ba8e5dc56` |
| `p19_eval_sets/p19_num_clock_probe.jsonl`（只读原件） | 旧版 40 题探针 | `d2a79e23b53d82595f6b44764db1eb4d102becebeab9882e09cccfac5315075d` |
| `docs/p8_stabilize/a04_rescore_diff.json` | 逐题新旧差异原始 JSON | 见仓库文件 |

---

## 2. G10 双入口独立自检结果

运行命令：

```powershell
python -m unittest -v scripts/test_p19_common_v13.py
python -m unittest discover -s scripts -p "test_p19_*.py"
```

结果：
- `scripts/test_p19_common_v13.py`：**`Ran 8 tests in 0.300s — OK`**
- `discover -s scripts -p "test_p19_*.py"`：**`Ran 36 tests in 9.415s — OK (skipped=1)`**

| 验收项 | 期望 | 实测 | 结论 |
|---|---:|---:|---|
| 原始金标（`score_num_clock_probe(..., mode="full")`） | `40/40` | `40/40`（`manual_review=0`） | 通过 |
| 无歧义等价表达（`p19_num_clock_equiv_40_v13.jsonl`） | `40/40` | `40/40`（`manual_review=0`） | 通过 |
| 80 条构造错答（前置 `6` × 40 + 后置 `6` × 40） | `0/80` 放行 | `0/80`（`numeric_probe` 与 `full` 双模式均为 `0`） | 通过 |
| `nc_17`（未指定时段：`4点30分`/`04:30`/`四点半`） | 放行 | 全部 PASS | 通过 |
| `nc_17`（错答：`14:30`/`4:300`/`凌晨四点半`/`凌晨04:30`/`下午4:30`） | 拒绝 | 全部 FAIL | 通过 |
| `nc_20`（`i morgen tidlig` 明示早晨：保留 / 遗漏 / 错时段） | 保留 PASS / 其余 FAIL | 全部命中 | 通过 |
| `verify_num_clock_translation`（`120,50->120.5`、`3.500->3500`、`hundrede og en halv->100.5`、`halv 4->3:30`、`fem i halv fem->4:25`、`halv fem og halv seks->4:30和5:30`、双事件同序） | 放行 | 全部 PASS | 通过 |
| `verify_num_clock_translation`（`450->1450`、`120->120.99`、`120,50->120.99`、`100.5->101`、`hundrede og en halv->101`、`fem i halv fem->4:30`、`halv fem->凌晨4点30分`/`14:30`/`4:300`、双事件互换） | 拒绝 | 全部 FAIL | 通过 |
| `MANUAL_REVIEW` 隔离（`halv 1 og halv 2`） | 不算对、留分母 | `total=2, hits=1, manual_review_count=1` | 通过 |
| 跨端 `normalize_danish_for_mt` 对齐（两份 JSON 夹具） | 100% 一致 | `25/25 + 16/16` 全一致 | 通过 |
| 4 份只读原件 SHA-256 校验 | 未改动 | 全部匹配 | 通过 |

---

## 3. 非盲历史材料新旧重算差异

> 原始逐题输出见 [a04_rescore_diff.json](file:///F:/workspace/DKApp/docs/p8_stabilize/a04_rescore_diff.json)。

### 3.1 P19.2 v3 BF16 裸模 `nc_40` 预测（本地唯一含 `nc_40` 逐题输出）

| 模型标签 | 源文件 SHA-256 前缀 | 旧版 `p19_common` | 新版 `v13.1`（`full`） | 新版 `v13.1`（`numeric_probe`） | `MANUAL_REVIEW` | 差异题数 |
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
