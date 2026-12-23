# A04 评测器 v13.4 回归记录

2026-12-23。在仓库根目录运行 `python -m unittest discover -s scripts -p "test_p19_common_v13*.py"`，原有 11 项和新增 10 项均通过。[v13.2 历史报告](A04_numeric_evaluator_report.md) 保留原结果。

按 `test_nonblind_verifier_and_floor_fields` 的分流规则独立复算。楼层题调用 `score_floor_probe`，其余调用 `verify_num_clock_translation`，取得结果后再比对标签。405 条已知材料中，234 条应放行的均放行，171 条应拦下的均未放行。待人工核对计入未放行，不能一律解释为译错。该结果只检验评测器对已知样例的判定，不估算模型精度或独立盲测表现。

## 文件指纹

按 Git 中保存的原始字节计算。对受本机换行转换影响的脚本，可用 `git show HEAD:路径` 以二进制方式读取。

| 路径 | SHA-256 |
| --- | --- |
| `scripts/fixtures/p19_nonblind_405.jsonl` | `c13fb297e7dbf1d6d1f71cf2fd46c646b5b470ff6cd8ca51693e8c1c6553c314` |
| `scripts/p19_common_v13.py` | `0218cf3d20d0acc689177bdf53708655540811dfb9f6c240c213098e2d6a206c` |
| `scripts/p19_semantic_relations.py` | `84aa76e9c224d8e5e6672aaf0b2a5bb5649cb8ced0be950fda13909075c37bd0` |
| `scripts/p19_semantic_roles.py` | `3fae55cd9a9a176fac1f75d152e0db027ca838000e161c045e0447d7b9832252` |
| `scripts/test_p19_common_v13.py` | `b2e872a1195e507129a1323ef56f25b014599a7494548ee2e4db916e2b7c6fe1` |
| `scripts/test_p19_common_v13_fixes.py` | `fdbc32f9167f80c7af87d34c6613e2d7bedf60476e21e4570c1831754a0f41ac` |
