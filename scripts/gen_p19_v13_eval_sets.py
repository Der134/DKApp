#!/usr/bin/env python3
"""Generate reproducible v1.3.2 numeric/clock probe & 40-item unambiguous equivalent fixtures + SHA-256 sidecars."""
from __future__ import annotations

import hashlib
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "scripts"))
import p19_common_v13 as v13  # noqa: E402

EVAL_DIR = ROOT / "p19_eval_sets"
OLD_PROBE = EVAL_DIR / "p19_num_clock_probe.jsonl"
NEW_PROBE = EVAL_DIR / "p19_num_clock_probe_v13.jsonl"
NEW_EQUIV = EVAL_DIR / "p19_num_clock_equiv_40_v13.jsonl"

EQUIV_MAP = {
    "nc_01": "我奶奶周日就50岁了。",
    "nc_02": "夜里每班公交车间隔六十分钟。",
    "nc_03": "大厅里可以容纳70位客人。",
    "nc_04": "乡间公路的限速是每小时八十公里。",
    "nc_05": "我们收到了90份课程报名。",
    "nc_06": "这套公寓面积为五十一平方米。",
    "nc_07": "学生宿舍里住着六十三名学生。",
    "nc_08": "乘火车大约需要七十五分钟。",
    "nc_09": "这本书在书店里售价八十八丹麦克朗。",
    "nc_10": "The school has 99 students in eighth grade.",
    "nc_11": "We drove 270 kilometers yesterday.",
    "nc_12": "There are 84 pages in the new manual.",
    "nc_13": "午餐在12:30供应。",
    "nc_14": "我们01:30在入口处集合。",
    "nc_15": "牙医预约时间是2点30分。",
    "nc_16": "周五学校03:30放学。",
    "nc_17": "商店今天4点30分关门。",
    "nc_18": "晚饭05:30准备好。",
    "nc_19": "电影6点30分开始。",
    "nc_20": "火车明天早上07:30发车。",
    "nc_21": "会议8点30分开始。",
    "nc_22": "The alarm clock rings at half past nine.",
    "nc_23": "We leave home at half past ten.",
    "nc_24": "The doctor has a break at 11:30.",
    "nc_25": "公交车07:45来。",
    "nc_26": "我们九点一刻在车站见面。",
    "nc_27": "办公室09:45开门。",
    "nc_28": "讲座两点一刻开始。",
    "nc_29": "The train leaves at quarter to five.",
    "nc_30": "We have lunch at quarter past twelve.",
    "nc_31": "寒假在第七周。",
    "nc_32": "交货计划安排在第十四周。",
    "nc_33": "该课程在第二十三周举办。",
    "nc_34": "我们在第三十八周放秋假。",
    "nc_35": "The final report is submitted in week 49.",
    "nc_36": "月票价格为450克朗。",
    "nc_37": "押金为3,500丹麦克朗。",
    "nc_38": "120 DKK 的费用须在抵达时支付。",
    "nc_39": "咖啡和面包总共48克朗。",
    "nc_40": "The tickets cost 295 Danish kroner per person.",
}


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def main() -> None:
    old_items = [json.loads(line) for line in OLD_PROBE.read_text(encoding="utf-8").splitlines() if line.strip()]
    assert len(old_items) == 40, f"expected 40 items, got {len(old_items)}"

    probe_lines = []
    equiv_lines = []
    for it in old_items:
        sf = v13._extract_source_facts(it["src"])
        assert not sf["ambiguous"], f"unexpected ambiguous source in {it['id']}: {sf}"
        period = sf["periods"][0] if sf["periods"] else "unknown"
        if it["id"] == "nc_20":
            assert period == "morning", f"nc_20 must carry period='morning', got {period!r}"
        expected = {
            "clocks": [list(c) for c in sf["clocks"]],
            "weeks": sf["weeks"],
            "numbers": [format(n, "f") for n in sf["numbers"]],
            "number_units": list(sf["number_units"]),
            "has_currency": sf["has_currency"],
            "period": period,
        }
        rec = {
            "id": it["id"],
            "track": "num_clock_probe_v13",
            "category": it["category"],
            "target_lang": it["target_lang"],
            "src": it["src"],
            "gold_translation": it["gold_translation"],
            "expected": expected,
            "derived_from": "p19_num_clock_probe.jsonl",
            "schema_version": "v1.3.2",
        }
        probe_lines.append(json.dumps(rec, ensure_ascii=False))
        eq_rec = {
            "id": it["id"],
            "category": it["category"],
            "target_lang": it["target_lang"],
            "src": it["src"],
            "equiv_translation": EQUIV_MAP[it["id"]],
        }
        equiv_lines.append(json.dumps(eq_rec, ensure_ascii=False))

    NEW_PROBE.write_text("\n".join(probe_lines) + "\n", encoding="utf-8", newline="\n")
    NEW_EQUIV.write_text("\n".join(equiv_lines) + "\n", encoding="utf-8", newline="\n")

    for p in (NEW_PROBE, NEW_EQUIV):
        digest = sha256_file(p)
        sidecar = p.with_name(p.name + ".sha256")
        sidecar.write_text(f"{digest}  {p.name}\n", encoding="utf-8", newline="\n")
        print(f"WROTE {p.name} ({p.stat().st_size} B) sha256={digest}")


if __name__ == "__main__":
    main()
