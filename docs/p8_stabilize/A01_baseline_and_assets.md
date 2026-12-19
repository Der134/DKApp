# A01：基线与完整资产清单（阶段 0）

> 生成时间：2026-12-19（本地时间） · 适用分支：`codex/p8-stabilize` · 权威依据：`DKApp_研发执行方案_v1.3.1.md`（`71,621 B` / `e175b998ed65f5d0bc5bbe4a0685f2c59772d9426dd2fdfe93cb81afe96299cd`）

## 1. Git 与子模块基线

- **工作目录**：`F:\workspace\DKApp`（原地建分支，未使用 `git worktree` / `git stash` / `git clean`）
- **基线提交**：`2e0a93e21ec6dce6eb2d87e636317deb915fa4c9`（备注：启动时工作区检出在 `main`，但 `main`、`origin/main` 与 `codex/projectplan` 均指向同一提交 `2e0a93e21ec6dce6eb2d87e636317deb915fa4c9`；已执行 `git switch -c codex/p8-stabilize codex/projectplan`）
- **子模块 `third_party/llama.cpp`**：`git submodule status` 显示 `-7258196bf3df9cd7d78e8a00111f5412cf8c55da`（超仓库未初始化 `-` 前缀），但本地目录已存在 60 项且 `git -C third_party/llama.cpp rev-parse HEAD` = `7258196bf3df9cd7d78e8a00111f5412cf8c55da`、`status --short` 为空；严格未执行 `git submodule update --force`。
- **启动前已有未提交改动（完整保留）**：
  - `M PROJECT_MEMORY.md`（`+110/-1`，已备份快照至 scratch）
  - `M docs/p19_data_curation_spec.md`（`+17/-8`，原样保留不触碰）
- **只读不可变原件核验**：

| 文件 | 字节数 | SHA-256 | 核验 |
|---|---:|---|---|
| `DKApp_研发执行方案_v1.3.1.md` | `71,621` | `e175b998ed65f5d0bc5bbe4a0685f2c59772d9426dd2fdfe93cb81afe96299cd` | 匹配 |
| `scripts/p17_mt_eval_fixes.py` | `9,313` | `8b2535d97e86df10b62b0e9aece99dd78d4b521f8378a74ea5bc9a665eea69ee` | 匹配 |
| `p19_eval_sets/p19_num_clock_probe.jsonl` | `23,361` | `d2a79e23b53d82595f6b44764db1eb4d102becebeab9882e09cccfac5315075d` | 匹配 |
| `scripts/p19_common.py` | `38,766` | `1e59783737f4357c594700af9a0add606f09bb13279c3a2f6ad67f6ba8e5dc56` | 匹配 |

- **`local_readonly_cache` 旁车校验**：`28/37` 匹配，结构化 JSON/JSONL 全部匹配；`9/37` 份历史 `.md` 旁车不匹配（具体原因待核实，不归因于 Jupytext）。

## 2. 完整资产清单（按路径与 SHA-256 区分）

### 2.1 现役外置资产（`External-Active`，v1.3.1 §5.2 + 运行时必配）

| 槽位（`files/models/`） | 端侧文件名 | 本地源路径 | 字节数 | SHA-256 | 用途 |
|---|---|---|---:|---|---|
| `mt_hymt3_1.8b` | `Hy-MT3-1.8B-DKApp-Q8_0.gguf` | `models_staging/Hy-MT3-1.8B-DKApp-Q8_0.gguf` | `1,908,529,824` | `733c30887d6d71105b934626d52a0842b785f81e01b52a319248da1937a9d822` | P8 MT 主力档（R1/R3） |
| `mt_hymt3_1.8b` | `Hy-MT3-1.8B-DKApp-Q4_K_M.gguf` | `models_staging/Hy-MT3-1.8B-DKApp-Q4_K_M.gguf` | `1,133,082,048` | `f040a4646a2810347625e55d818716c4a3f373fd5d3e0a30b439041a237e1696` | P8 MT 均衡档（R2/R4） |
| `asr_pianissimo_da_int8` | `encoder.int8.onnx` | `models_staging/asr_pianissimo_da_int8/encoder.int8.onnx` | `880,169,218` | `a4049f39323e16636d0204ef9c6e5ccb535ad7bebb5d399045d4dfae935ab6b6` | P11 丹麦语 ASR 编码器 |
| `asr_pianissimo_da_int8` | `decoder.int8.onnx` | `models_staging/asr_pianissimo_da_int8/decoder.int8.onnx` | `11,845,274` | `0949d1753e9d945a82f67b6a98fec0ff84acb3a641556b1c1e1acb70bf681af6` | P11 丹麦语 ASR 解码器 |
| `asr_pianissimo_da_int8` | `joiner.int8.onnx` | `models_staging/asr_pianissimo_da_int8/joiner.int8.onnx` | `6,355,277` | `c0143316840cee98c5e0a94369580d062057e88d81d46687ad17a05f60336849` | P11 丹麦语 ASR 联合网络 |
| `asr_pianissimo_da_int8` | `tokens.txt` | `models_staging/asr_pianissimo_da_int8/tokens.txt` | `93,939` | `d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d` | P11 丹麦语 ASR 词表 |
| `mt_hymt3_7b` | `Hy-MT3-7B-Q4_K_M.gguf` | `models_staging/models/mt_hymt3_7b/Hy-MT3-7B-Q4_K_M.gguf` | `5,145,531,232` | `e08a5098918c6615e1a84fbe714637237bfdc832e17761bdde4bb65878eb17c9` | 会后 7B 精校（仅测互斥与语向） |
| `dict_da_en_zh` | `dk_lexicon_full.db` | `push/dk_lexicon_full_p14.db` | `198,922,240` | `c6f234ad67452ca8a70aa77a759f32ba7a1a3b84e333e900917e3077c9d6023c` | P14 词库 |
| `dict_da_en_zh` | `dk_lexicon_da_256d.emb` | `push/a100_dk_lexicon_da_256d_v2_b2.emb` | `6,658,924` | `b38866a6ff2bb17a07631027236172d0ae2409e3cd5f1612bff0fb64ccc30372` | P14-B2 256d 向量索引 |
| `embed_gemma2_270m` | `embeddinggemma-2-Q8_0.gguf` | `push/a100_embeddinggemma-2-DKApp-P14-B2-Q8_0.gguf` | `309,855,008` | `04969e373439d2f42a8bc24c9c2645e2bb2899ee5ea29f97aeb914dd5cafa9a8` | P14-B2 语义向量模型 |
| `dict_da_en_zh` | `dk_ocr_aux.db` | `dkapp_p6_lexicon/dk_ocr_aux.db` | `671,744` | `c0b205321d5cc234cacefddcbd294921f10417ac616278d06484b06e8e761da9` | P17 OCR 辅库（只读边车） |
| `dict_da_en_zh` | `dk_proper_nouns_core.db` | `dkapp_p6_lexicon/dk_proper_nouns_core.db` | `1,314,816` | `403ac966fdd6fdd6163af8434d82c47a65ddd315657ae20beb92f8c658476209` | M1.1 专名主库（CC0/CC BY 4.0） |
| `dict_da_en_zh` | `dk_proper_nouns_off_aux.db` | `dkapp_p6_lexicon/dk_proper_nouns_off_aux.db` | `131,072` | `208c68bfdfebf4a73677b87985ba895b42517cef1f33907e9e72093a2249116a` | M1.1 商超品牌辅库（ODbL-1.0，物理隔离） |
| `ocr_xiaomi_0.8b` | `Xiaomi-OCR-0.Q5_K_M.gguf` | `models_staging/ocr_xiaomi_0.8b/Xiaomi-OCR-0.Q5_K_M.gguf` | `577,999,104` | `941843ae6fd31dc62eff7619eede813e6b3df664a6eb6a25bb8406fc65641e94` | 离线视觉 OCR 主模型 |
| `ocr_xiaomi_0.8b` | `Xiaomi-OCR-0.mmproj-q8_0.gguf` | `models_staging/ocr_xiaomi_0.8b/Xiaomi-OCR-0.mmproj-q8_0.gguf` | `115,923,904` | `5bb1667416f8e8dd7d32cd07fa3b63c055cf66765f1aaca767e907477f3274f0` | OCR 视觉投影基线（Q4） |
| `speaker_campp_int8` | `wespeaker_en_voxceleb_CAM++_LM.onnx` | `models_staging/models/speaker_campp_int8/wespeaker_en_voxceleb_CAM++_LM.onnx` | `29,281,639` | `231fe146b6ee64ffc39042e9953a1640fa3bd28c043ff3fcf0ea619e3aacb7ae` | CAM++ 声纹模型（与上游 `1068e4ac` 差异已在 v1.3.1 第十四章登记，个人离线自用） |

### 2.2 可选外置引擎资产（`External-Optional`，补全项）

| 槽位 | 文件 | 本地源路径 | 字节数 | SHA-256 | 说明 |
|---|---|---|---:|---|---|
| `asr_xasr_zh_en_int8` | `encoder.int8.onnx` | `models_staging/models/asr_xasr_zh_en_int8/encoder.int8.onnx` | `155,278,641` | `908596dcc137a73b95be908ca55e88caa1b3dbbe8027c171615f4b0609c5eb1e` | X-ASR 480ms 流式编码器 |
| `asr_xasr_zh_en_int8` | `decoder.onnx` | `models_staging/models/asr_xasr_zh_en_int8/decoder.onnx` | `11,309,084` | `a1cbc9eac2d5e3fb6617a218c67ad6daaa7f4e0fd225f08b2c22ab0413c8c257` | X-ASR 解码器（FP32，非 int8） |
| `asr_xasr_zh_en_int8` | `joiner.int8.onnx` | `models_staging/models/asr_xasr_zh_en_int8/joiner.int8.onnx` | `2,581,422` | `aedb7fa697b2ab43f20499826fff7c997eea7d67db77be97769aeeeb726e63b3` | X-ASR 联合网络 |
| `asr_xasr_zh_en_int8` | `tokens.txt` | `models_staging/models/asr_xasr_zh_en_int8/tokens.txt` | `58,806` | `b818a60878b9aae978cbb8ad594acbd403d76d1af2e31ef4197c84e2dbdba27c` | X-ASR 词表 |
| `asr_xasr_zh_en_int8` | `bpe.model` | `models_staging/models/asr_xasr_zh_en_int8/bpe.model` | `119,265` | `f87a38025a5fdd1e4e9591f6a44bb81295097ce0b80df6f4ab9f44e52c64ca5f` | X-ASR BPE（运行时未读取） |
| `asr_sensevoice_int8` | `model.int8.onnx` | `models_staging/models/asr_sensevoice_int8/model.int8.onnx` | `239,233,841` | `c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51` | SenseVoice INT8 |
| `asr_sensevoice_int8` | `tokens.txt` | `models_staging/models/asr_sensevoice_int8/tokens.txt` | `315,894` | `f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc` | SenseVoice 词表 |
| `tts_piper_da` | `da_DK-talesyntese-medium.onnx` | `models_staging/models/tts_piper_da/da_DK-talesyntese-medium.onnx` | `63,149,190` | `33a51b3246c74cfe7530388117189e7d414ea1159f2e14996dab0ee810a273f1` | Piper DA TTS 懒加载模型 |
| `tts_piper_da` | `da_DK-talesyntese-medium.onnx.json` | `models_staging/models/tts_piper_da/da_DK-talesyntese-medium.onnx.json` | `4,878` | `89fe13bd251406cc0088570d103ea7ac35823211d8466faf913268ab8506f41b` | Piper DA TTS 配置 |
| `tts_piper_da` | `MODEL_CARD` | `models_staging/models/tts_piper_da/MODEL_CARD` | `308` | `b5b7a51d4d815a307594619a519eb389b2e17839b30c0eb69a39d3ade5b1ed65` | Piper 模型卡 |
| `tts_piper_da` | `tokens.txt` | `models_staging/models/tts_piper_da/tokens.txt` | `921` | `87c8ef66eae5473ed0cc0366b3964c736ca6c5f676c979522ea31234e47430b9` | Piper 词表 |
| `tts_piper_da` | `espeak-ng-data/` | `models_staging/models/tts_piper_da/espeak-ng-data/` | `17,991,651`（355 文件） | 聚合 SHA-256 `3fd10d9a84d76cf78e8e68f79861b998f2c1af94dd5993d11b24fbdbdd76243a` | 与旧 `manifest.json` 逐文件比对 `0` 差异 |
| `gtcrn`（非 `ModelSlot`） | `*.onnx` | **本地缺失** | — | — | `ModelRegistry.resolveGtcrnModelFile()` 扫 `ext/gtcrn`、`int/gtcrn`；未部署时优雅回退至 80 Hz 高通滤波 |

### 2.3 安装包内置资产（`Built-in`）

| 路径 | 字节数 | SHA-256 | 说明 |
|---|---:|---|---|
| `core-asr/src/main/assets/models/silero_vad.onnx` | `643,854` | `9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6` | Silero VAD（APK 内置） |
| `core-dictionary/src/main/assets/dictionary/dk_starter_95.json` | `28,897` | `cbb4709de50790e96f4716cf6e6e710052c2d6f482e24770c496867c7a036489` | 引导词库 |
| `feature-benchmark/src/main/assets/benchmark/sample_da_speech.wav` | `171,556` | `7b8071112c62aecbf3d62d5c5412c4d6483c7cea41c2816cd0bef0c720c77f96` | 16 kHz / 1ch / 16-bit / **`85,756` 帧 = `5.35975 s`**（未截取，待定一确认前保留原件） |
| `feature-benchmark/src/main/assets/benchmark/sample_da_slide.png` | `29,981` | `bfb8bfbee26786b8a545a3688a0c70c90c6662ecc11cd3984ff23d5c8c76f496` | OCR 基准图 |
| `feature-benchmark/src/main/assets/benchmark/sample_r2t2_zh_en.m4a` | `20,551` | `c138334bf7ef254744afd1c500bad475e159fb0bbc3048c30ed9d1ab45232d11` | 中英基准音频 |
| `third_party/sherpa-onnx/sherpa-onnx-2.0.3.aar` | `52,411,426` | `4c766e2e74c9d33d595338c21fe3b305c73ba45d47e96a235675c33142a2ec50` | sherpa-onnx AAR |
| `third_party/piper-phonemize/piper-phonemize-1.6.1-slim.aar` | `963,536` | `296bd2aadb4bddddf57c912ecd8d3907213b4c1a0e26934c51c498a36db0df7a` | piper-phonemize AAR（GPL 义务提示见 v1.3.1 第十四章） |
| Gradle `com.google.mlkit:text-recognition:16.0.1` | 依赖内置 | — | 离线拉丁文字识别 |

### 2.4 对照 / 恢复资产（`Control-Recovery`）

| 本地路径 | 字节数 | SHA-256 | 说明 |
|---|---:|---|---|
| `models_staging/ocr_xiaomi_0.8b/Xiaomi-OCR-0.mmproj-bf16.gguf` | `207,346,624` | `634d6bc95781ebf4a3f06570a59859fa5082d488db540fd474bc6b4061aec90e` | OCR mmproj BF16 对照/恢复（Q4） |
| `models_staging/Hy-MT3-1.8B-DKApp-IQ4_XS.gguf` | `1,033,860,544` | `efca89dd1e79419f3a143bdf46050d42bbad788ea9e3372f38b241f8df29499e` | P8 IQ4_XS（不在 R1–R4） |
| `models_staging/models/mt_hymt3_7b/Hy-MT3-7B-Q8_0.gguf` | `8,725,748,608` | `f116ef733c802630375183ba5f6c8f92506f2d354ed708f5b2b9efb7cf621849` | 7B Q8_0（仅显式 `-Include7bQ8`） |
| `push/dk_lexicon_full_p14.db.gz` | `62,766,294` | `94421c5733c790129cfc2cc359be7ede4e8b6cda85e7ac92ff28fc4224126e00` | P14 词库压缩归档 |
| `asr_pianissimo_da_int8-20261212T041846Z-1-001.zip` | `707,098,437` | `c7c26410c09d2cdc5ade5b4b29d4c30dbe419eef5ca63504d60abe84e636cb5b` | P11 原始 zip 归档 |

### 2.5 旧版 / 淘汰资产（`Legacy-Stale`，严禁误推！）

> **⚠️ 同字节不同 SHA 警示**：`models_staging/asr_pianissimo_da_int8/`（P11 现役）与 `models_staging/models/asr_pianissimo_da_int8/`（旧版）以及 `models_staging/pianissimo_da_verified/` 存在**完全相同字节数**但**不同 SHA-256** 的 `decoder.int8.onnx` 与 `joiner.int8.onnx`，必须按完整路径与 SHA-256 区分！

| 本地路径 | 字节数 | SHA-256 | 问题说明 |
|---|---:|---|---|
| `models_staging/models/asr_pianissimo_da_int8/encoder.int8.onnx` | `630,314,307` | `df9893a2e485ca9f7e3fb1b4f7d5381c78b9a17243de338dfae3742b156e4edc` | 旧版 630 MB（pre-P9/P11） |
| `models_staging/models/asr_pianissimo_da_int8/decoder.int8.onnx` | `11,845,274` | `507ce7b04ed30d308dd8ec9a1b511491ec4048d1b112dd9ae72c4674a79c6fdd` | **同字节不同 SHA**（现役 P11 为 `0949d175...`） |
| `models_staging/models/asr_pianissimo_da_int8/joiner.int8.onnx` | `6,355,277` | `e7dc33e06ef3733368db8ec8ea63cf1a76a34361b4ffaf14073fdbdd6c61e537` | **同字节不同 SHA**（现役 P11 为 `c0143316...`） |
| `models_staging/models/asr_pianissimo_da_int8/tokens.txt` | `93,939` | `d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d` | 与 P11 相同 |
| `models_staging/pianissimo_da_verified/{encoder,decoder,joiner}.int8.onnx` | 同上 | 同 `models/asr_pianissimo_da_int8/` | 旧版副本 |
| `models_staging/models/mt_hymt3_1.8b/Hy-MT3-1.8B-Q8_0.gguf` | `1,908,528,448` | `03e246991a57d31fe01ac203331e032eabd327ffd0098e570411b811f6119af8` | 上游非 DKApp |
| `models_staging/models/mt_hymt3_1.8b/Hy-MT3-1.8B-Q4_K_M.gguf` | `1,348,432,160` | `bae6e591103654ff43ef0de7d1492f6e6df1f955505f6bb2cc52e86fc399a942` | 上游非 DKApp |
| `models_staging/dict_da_en_zh/dk_lexicon_da_256d.emb` | `6,651,648` | `63234eed346e8ce8d50d97daba43da94edd32691ac981c77c5ba4882a72aa611` | 旧 P7 向量索引 |
| `models_staging/embed_gemma2_270m/embeddinggemma-2-Q8_0.gguf` | `309,855,456` | `2188ac1deca4b77dffefd603c2776a9d76d9d74ec01841392982ebb840b09135` | 旧 P7 向量模型 |
| `dkapp_p6_lexicon/dk_lexicon_full.db` | `198,836,224` | `dcd742e1115dbbaa1c065384a9539202941ec479fa95e0e5f0a368de396f2c3c` | 旧 P6 词库 |

## 3. 真机连接状态、备份可行性与旧版基线缺口登记

- **`adb devices -l` 状态**：`0` 台设备在线（OPPO Find X9 Ultra `3B1647011PA00000` 与 Xiaomi Pad 7S Pro 12.5 `02888C1205441540` 均未连接）。
- **关键风险提示（`release` 包备份可行性）**：
  - `app/src/main/AndroidManifest.xml:27` 明确设置了 `android:allowBackup="false"`；
  - `app/build.gradle.kts` `release` 构建非 `debuggable`（开启 R8/ShrinkResources + V2/V3 签名）；
  - 因此在未 root 的真机正式 `release` 安装上，`adb shell run-as com.dkapp`、`adb backup` 与直接 `adb pull /data/data/com.dkapp/...` **预计均会被系统拒绝**；当前应用仅提供单会话 `SessionExporter`（`.md/.txt/.srt/.zip` via `FileProvider` + `ACTION_SEND`）与 `WordbookExporter`，**无原始 `dkapp_offline.db` 整库导出通道**。连机后须先验证 `run-as` 是否可用；若不可用，立即停顿报备，严禁尝试绕过权限或跳过备份。
- **旧版基线与长会缺口登记**：

| 组别 | 旧版短测（P11+P8+P14） | 旧版 15 分钟并发压测 | 旧版 120 分钟真实会议（D12 登记） |
|---|---|---|---|
| R1（OPPO · `Q8_0`） | **缺口**（仅有 `PROJECT_MEMORY.md` §7.2 pre-Commit-#14/pre-P14 单项汇总，无原始 `benchmark_*.{json,md}`） | **缺口**（无落盘报告） | **待补 / 暂未验收**（无 120m 原始记录） |
| R2（OPPO · `Q4_K_M`） | **缺口**（仅 6T `32.5 tok/s`，无 4T/TTFT/PSS/E2E） | **缺口** | **待补 / 暂未验收** |
| R3（Pad · `Q8_0`） | **缺口**（仅 P17 Phase 1 pre-P14 5 句矩阵） | **缺口** | **待补 / 暂未验收** |
| R4（Pad · `Q4_K_M`） | **缺口**（仅 P17 Phase 1 pre-P14 5 句矩阵） | **缺口** | **待补 / 暂未验收** |

## 4. 第一批新增 / 同步更新的清单、评测集与脚本指纹（复审补修后）

| 文件 | 字节数 | SHA-256 | Git 状态说明 |
|---|---:|---|---|
| `models_staging/models/manifest.json` | `74,576` | `11e58ab1bd41aeef7294db02c75d0d4a9c11039bd482132597b95ae9e05e5527` | `.gitignore` 忽略（385 条，POSIX `/` 路径，已清除旧 630 MB 编码器） |
| `docs/p8_stabilize/assets_manifest_v13.json` | `74,576` | `11e58ab1bd41aeef7294db02c75d0d4a9c11039bd482132597b95ae9e05e5527` | **已跟踪**（`7fad602`），与本地 `manifest.json` 逐字节一致，附 `.sha256` 旁车 |
| `scripts/rebuild_models_manifest.py` | `6,426` | `565632fac998301332b2640a167f31f2f31db3beedb8b9735de8221f2b56a594` | **已跟踪**（`7fad602`），支持 `--output` 与 `--verify-snapshot` |
| `scripts/p19_common_v13.py` | `54,218` | `5a06e3a0444a9a5c33d919da63e26c2cda9e395875c6661da4ae7c830ab15c47` | **已跟踪**（`7fad602`，升级至 `p19_common_v13.2`） |
| `scripts/gen_p19_v13_eval_sets.py` | `4,998` | `192a64815de6cb70757430568f333f35ee4f2b8da699fd6e136fa5b78804b425` | **已跟踪**（`7fad602`，相对仓库根可复现生成） |
| `p19_eval_sets/p19_num_clock_probe_v13.jsonl` | `16,290` | `2d2ebc9919aae47a34953a30ee0296bae1188570889130c45b220f251cbf63c1` | **已跟踪**（`git add -f` @ `7fad602`，含 `number_units` 与定点数字字符串，附 `.sha256`） |
| `p19_eval_sets/p19_num_clock_equiv_40_v13.jsonl` | `6,999` | `3e03c6414b0c7a5c085d9f1c9a836a7b853c9b432a32d2087b42b7e533003d8c` | **已跟踪**（`git add -f` @ `7fad602`，附 `.sha256`） |
| `scripts/push_p8_p9_assets.ps1` | — | 对齐 A01（P14-B2 纯本地查找 + `mmproj-q8_0` 锁定 + 原子替换） | 已提交于 `322c283` |
| `scripts/push_all_assets_to_device.ps1` | — | 对齐 A01（P14 + 三边车，移除 `excludeSubstr="p14"` + 原子替换） | 已提交于 `322c283` |
| `scripts/push_p14_lexicon_trio.ps1` | `14,660` | `3277f599672ae34247cc9e05403dc3c4c75ae0e683bb8d963d7d6f19ee09e39a` | **已跟踪**（`7fad602`，自 `push/` 迁入并校验 PowerShell 语法 `0` 错误） |

> 备注：`push/` 原始目录因含大体积二进制仍保持未跟踪且未暂存；`scripts/push_p14_lexicon_trio.ps1` 为可复现交付副本。  
> 再次确认：`feature-benchmark/src/main/assets/benchmark/sample_da_speech.wav` 保持原件（`85,756` 帧 = `5.35975 s`），未做截取。

## 5. 第二轮补修说明（`7392101`–`7bab556`）

- 按第二轮执行边界，**未连接、未操作、未升级目标真机**；`assets_manifest_v13.json`（`74,576 B` / `11e58ab1...`）与本地 `models_staging/models/manifest.json` 保持未改。
- 旧版签名 APK、可读 `dkapp_offline.db` 备份可行性与 R1–R4 旧版短测/15 分钟压测基线缺口维持 §3 登记不变；`sample_da_speech.wav` 维持 `85,756` 帧原件未截取。
- 本轮新增提交 `7bab556` 仅更新 `scripts/test_p19_common_v13.py` 与 `scripts/rescore_a04_v13.py`，未改动任何不可变原件或 `scripts/p18_common.py`。
