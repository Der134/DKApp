#!/usr/bin/env python3
"""
DKApp P17 Cloud MT Evaluation Fixes (for `dkapp_p8_2_g4_surgical.py` & `p8_2_holdout_160.json`).

Note: `dkapp_p8_2_g4_surgical.py` and `p8_2_holdout_160.json` reside on Colab/Drive and are not
checked into this local repo. Wire this helper into `dkapp_p8_2_g4_surgical.py` as follows:

1) Stage 2 HF `model.generate(...)` repetition-penalty alignment with `llama.cpp` (`last_n=64, 1.05`):
   Replace `repetition_penalty=1.05` on `model.generate(...)` with:
   ```python
   from transformers import LogitsProcessorList
   from p17_mt_eval_fixes import LlamaCppRepeatPenaltyProcessor

   prompt_len = int(enc["input_ids"].shape[1])
   outs = model.generate(
       **enc,
       do_sample=False,
       max_new_tokens=128,
       repetition_penalty=1.0,
       logits_processor=LogitsProcessorList([
           LlamaCppRepeatPenaltyProcessor(prompt_len=prompt_len, last_n=64, penalty=1.05)
       ]),
   )
   ```

2) `holdout_160` glossary track repair & dual-metric scoring (`strict >= 0.95` gate + lenient ref):
   ```python
   from p17_mt_eval_fixes import fix_holdout_glossary_track, score_glossary_track, dump_per_item_jsonl

   holdout_items = fix_holdout_glossary_track(holdout_items)
   glossary_items = [it for it in holdout_items if it.get("glossary")]
   glossary_res = score_glossary_track(glossary_items, glossary_preds)
   dump_per_item_jsonl(glossary_res, os.path.join(out_dir, "holdout_glossary_per_item.jsonl"))
   ```
"""

from __future__ import annotations

import copy
import json
import os
from typing import Any, Dict, Iterable, List, Mapping, Sequence

try:
    from transformers import LogitsProcessor as _HfLogitsProcessor  # type: ignore
except Exception:
    class _HfLogitsProcessor:  # type: ignore[no-redef]
        pass


DEFAULT_LENIENT_SYNONYMS: Dict[str, List[str]] = {
    "一点儿也不": ["一点儿也不", "一点也不"],
    "切腹自杀": ["切腹自杀", "切腹"],
    "因此": ["因此", "所以"],
    "强迫性思维": ["强迫性思维", "强迫思维", "强迫观念"],
    "通用语": ["通用语", "通用语言"],
    "否认": ["否认"],
}

_REPLACEMENT_SRC = "Toget til Aarhus var forsinket i morges, og mange pendlere kom for sent på arbejde."
_REPLACEMENT_GLOSSARY = [["forsinke", "晚点"]]
_REPLACEMENT_MUST_CONTAIN = ["晚点"]
_REPLACEMENT_TARGET = "今天早上开往奥胡斯的列车晚点了，许多通勤者上班迟到了。"


def build_hymt3_prompt(
    source: str,
    target_lang: str = "中文",
    glossary: Sequence[Sequence[str]] | None = None,
) -> str:
    """1:1 Python mirror of `HyMt3PromptBuilder.buildFullPrompt`."""
    parts: List[str] = []
    valid_pairs = [
        (str(p[0]).strip(), str(p[1]).strip())
        for p in (glossary or ())
        if len(p) >= 2 and str(p[0]).strip() and str(p[1]).strip()
    ]
    if valid_pairs:
        parts.append("参考下面的翻译：\n")
        for src_t, tgt_t in valid_pairs:
            parts.append(f"{src_t} 翻译成 {tgt_t}\n")
    parts.append(f"将以下文本翻译为{target_lang}，注意只需要输出翻译后的结果，不要额外解释：\n\n")
    parts.append(str(source or "").strip())
    return "".join(parts)


class LlamaCppRepeatPenaltyProcessor(_HfLogitsProcessor):
    """
    Matches llama.cpp `llama_sampler_init_penalties(n_vocab, last_n=64, repeat_penalty=1.05, 0, 0)`:
    only penalizes unique tokens inside the last `last_n` *generated* tokens (never prompt tokens).
    """

    def __init__(self, prompt_len: int, last_n: int = 64, penalty: float = 1.05) -> None:
        if prompt_len < 0:
            raise ValueError(f"prompt_len must be >= 0, got {prompt_len}")
        if last_n < 0:
            raise ValueError(f"last_n must be >= 0, got {last_n}")
        if penalty <= 0.0:
            raise ValueError(f"penalty must be > 0, got {penalty}")
        self.prompt_len = int(prompt_len)
        self.last_n = int(last_n)
        self.penalty = float(penalty)

    def __call__(self, input_ids: Any, scores: Any) -> Any:
        if self.penalty == 1.0 or self.last_n == 0:
            return scores
        total_len = int(input_ids.shape[1])
        if total_len <= self.prompt_len:
            return scores

        batch_size = int(input_ids.shape[0])
        gen_start = self.prompt_len
        win_start = max(gen_start, total_len - self.last_n)
        for b in range(batch_size):
            window_tokens = input_ids[b, win_start:total_len].tolist()
            for tok_id in set(int(t) for t in window_tokens):
                val = scores[b, tok_id]
                if val > 0:
                    scores[b, tok_id] = val / self.penalty
                else:
                    scores[b, tok_id] = val * self.penalty
        return scores


def _is_glossary_track_item(item: Mapping[str, Any]) -> bool:
    if item.get("track") == "glossary" or item.get("category") == "glossary":
        return True
    gl = item.get("glossary")
    return isinstance(gl, list) and len(gl) > 0


def _is_dirty_onym_item(item: Mapping[str, Any]) -> bool:
    src = str(item.get("src") or "")
    if "akro- + -onym" in src:
        return True
    gl = item.get("glossary")
    if isinstance(gl, list) and gl == [["-onym", "-onym"]]:
        return True
    return False


def fix_holdout_glossary_track(items: Sequence[Mapping[str, Any]]) -> List[Dict[str, Any]]:
    """
    Removes the residual `-onym` morphology formula item from `p8_2_holdout_160.json`
    and replaces it in-place with a clean inflected Danish glossary item so n remains 40.
    """
    out: List[Dict[str, Any]] = []
    replaced = 0
    for raw in items:
        item = copy.deepcopy(dict(raw))
        if _is_dirty_onym_item(item):
            item["src"] = _REPLACEMENT_SRC
            item["glossary"] = copy.deepcopy(_REPLACEMENT_GLOSSARY)
            item["must_contain"] = list(_REPLACEMENT_MUST_CONTAIN)
            item["prompt"] = build_hymt3_prompt(_REPLACEMENT_SRC, "中文", _REPLACEMENT_GLOSSARY)
            item["target"] = _REPLACEMENT_TARGET
            for alt_key in ("ref", "reference", "tgt"):
                if alt_key in item:
                    item[alt_key] = _REPLACEMENT_TARGET
            item.pop("must_contain_any", None)
            if "id" in item and str(item["id"]).strip():
                item["id"] = f"{item['id']}_p17_replace"
            else:
                item["id"] = "glossary_p17_replace"
            replaced += 1
        out.append(item)

    if replaced != 1:
        raise ValueError(f"Expected exactly 1 dirty `-onym` glossary item to replace, found {replaced}")

    glossary_count = sum(1 for it in out if _is_glossary_track_item(it))
    if glossary_count != 40:
        raise ValueError(f"Glossary track count must remain n=40 after repair, got {glossary_count}")
    return out


def _matches_lenient(item: Mapping[str, Any], pred: str, must_contain: Sequence[str]) -> bool:
    mca = item.get("must_contain_any")
    if isinstance(mca, list) and len(mca) > 0:
        if all(isinstance(v, str) for v in mca):
            return any(v in pred for v in mca)
        if all(isinstance(grp, list) for grp in mca):
            return all(any(str(v) in pred for v in grp) for grp in mca)
    for mc in must_contain:
        variants = DEFAULT_LENIENT_SYNONYMS.get(mc, [mc])
        if not any(v in pred for v in variants):
            return False
    return True


def score_glossary_track(
    items: Sequence[Mapping[str, Any]],
    preds: Sequence[str],
    gate_threshold: float = 0.95,
) -> Dict[str, Any]:
    if len(items) != len(preds):
        raise ValueError(f"items ({len(items)}) and preds ({len(preds)}) length mismatch")
    n = len(items)
    if n == 0:
        raise ValueError("items must be non-empty")

    strict_hits = 0
    lenient_hits = 0
    per_item: List[Dict[str, Any]] = []

    for idx, (item, pred_raw) in enumerate(zip(items, preds)):
        pred = str(pred_raw or "")
        mc = [str(x) for x in (item.get("must_contain") or [])]
        strict_ok = all(term in pred for term in mc)
        lenient_ok = _matches_lenient(item, pred, mc)
        if strict_ok:
            strict_hits += 1
        if lenient_ok:
            lenient_hits += 1
        per_item.append(
            {
                "id": item.get("id", f"item_{idx}"),
                "src": str(item.get("src") or ""),
                "glossary": item.get("glossary") or [],
                "must_contain": mc,
                "pred": pred,
                "strict": strict_ok,
                "lenient": lenient_ok,
            }
        )

    strict_rate = round(strict_hits / float(n), 6)
    lenient_rate = round(lenient_hits / float(n), 6)
    return {
        "n": n,
        "strict_hits": strict_hits,
        "strict_rate": strict_rate,
        "lenient_hits": lenient_hits,
        "lenient_rate": lenient_rate,
        "gate_pass": strict_rate >= gate_threshold,
        "per_item": per_item,
    }


def dump_per_item_jsonl(result: Mapping[str, Any], path: str) -> str:
    parent = os.path.dirname(os.path.abspath(path))
    if parent:
        os.makedirs(parent, exist_ok=True)
    with open(path, "w", encoding="utf-8") as wf:
        for row in result.get("per_item") or []:
            wf.write(json.dumps(row, ensure_ascii=False) + "\n")
    return path
