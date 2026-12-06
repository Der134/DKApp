# DKApp 真机验证截图目录 (`verification_screenshots/`)

根据 [.agents/rules/project_rules.md](../.agents/rules/project_rules.md) 第 6 节强制规范：

1. **唯一存放目录**：所有真机验证、UI 视觉检查、悬浮窗验证与跑分实测截图**必须且只能**保存在本目录（`F:\workspace\DKApp\verification_screenshots\`），严禁保存在手机（`/sdcard/`、`/data/local/tmp/` 等）或任何其他本地/临时目录。
2. **命名规范**：`<阶段>_<场景>_<YYYYMMDD>.png`（如 `p2_benchmark_lab_20261206.png`、`p3_overlay_expanded_20261206.png`）。
3. **直落本机与读图闭环**：
   - 使用 `adb exec-out screencap -p`（经由二进制安全工具如 Python `subprocess.check_output(...).write_bytes(...)`）直接写入本目录，禁止先在手机生成再忘记清理。
   - 每张截图生成后，验证者必须使用 `read_file` 实际读取截图像素画面，核验渲染、文字、对齐与真实状态后再得出验证结论。
