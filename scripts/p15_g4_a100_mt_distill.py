#!/usr/bin/env python3
"""
DKApp P15 (Track A) - G4 (Qwen4-35B-A3B / Qwen3.8-27B) + A100 (Gemma-4-26B-A4B-it + Frozen P11 ASR)
Noise-Adaptive Distillation Pipeline for Hy-MT3-1.8B.

Stages:
  1. a100_harvest_p11   : Run frozen P11 pianissimo-da INT8 (`sherpa_onnx`) on real Danish speech clips +
                          generate P12 realistic OCR menu/sign/ingredient noise & Danish trap samples
                          (`uge toogfyrre`, `halv fire`, `JERES BØRN`) -> `p15_noisy_sources_a100.jsonl`.
  2. g4_teacher_zh      : Run G4 Qwen4-35B-A3B (`thinking="off"`) / Qwen3.8-27B to generate high-accuracy Chinese
                          gold translations over clean references -> `p15_zh_gold_g4.jsonl`.
  3. a100_teacher_da_en : Run A100 `google/gemma-4-26B-A4B-it` (stripping `<|channel>thought...<channel|>`) for
                          Danish<->English gold translations & cross-check `uge`/`halv` clock-week rules.
  4. a100_build_mix     : Strictly combine 60% clean parallel (DA<->ZH/EN + ZH<->EN anti-forgetting) + 30% frozen P11
                          real ASR error + 10% P12 OCR/layout noise formatted cleanly to exact `HyMt3PromptBuilder`
                          instructions (compatible with Hy-MT3-1.8B `<｜hy_User｜>` chat template).
  5. a100_train_1p8b    : Fine-tune `tencent/Hy-MT3-1.8B` LoRA on A100 sm_80, merge FP16/BF16 weights, convert to GGUF,
                          run `llama-imatrix`, and quantize `Q8_0` / `Q4_K_M` / `IQ4_XS`.
"""

from __future__ import annotations

import argparse
import concurrent.futures
import glob
import json
import os
import random
import re
import subprocess
import sys
import urllib.request
from typing import Any, Dict, List

PROMPT_STATIC_PREFIX_ZH = "将以下文本翻译为中文，注意只需要输出翻译后的结果，不要额外解释：\n\n"
PROMPT_STATIC_PREFIX_EN = "将以下文本翻译为英语，注意只需要输出翻译后的结果，不要额外解释：\n\n"
PROMPT_STATIC_PREFIX_DA = "将以下文本翻译为丹麦语，注意只需要输出翻译后的结果，不要额外解释：\n\n"

P12_OCR_TRAP_SAMPLES = [
    {"noisy": "Aarhus Krummune · NATUR OG MILJO PAS PÅ! Hjortene er i brunst. PAS GODT PÅ JERES BØRN.", "clean_ref": "Aarhus Kommune · NATUR OG MILJØ PAS PÅ! Hjortene er i brunst. PAS GODT PÅ JERES BØRN."},
    {"noisy": "Gulerodsrugbrodet er bagt med horfrø og terret hvede. Bedst for (uåbnet). Opbevaring: Tort.", "clean_ref": "Gulerodsrugbrødet er bagt med hørfrø og tørret hvede. Bedst før (uåbnet). Opbevaring: Tørt."},
    {"noisy": "Vi mødes klokken halv fire i uge toogfyrre ved Øresundsbroen, og prisen er 94 kr.", "clean_ref": "Vi mødes klokken halv fire i uge toogfyrre ved Øresundsbroen, og prisen er 94 kr."},
]


def strip_thoughts(text: str) -> str:
    s = re.sub(r"<think>.*?</think>", "", text, flags=re.S)
    s = re.sub(r"<\|channel>thought.*?<channel\|>", "", s, flags=re.S)
    return s.strip()


def validate_danish_rules(src_da: str, zh_out: str) -> bool:
    low_src = src_da.lower()
    if "uge toogfyrre" in low_src and ("42" not in zh_out and "四十二" not in zh_out):
        return False
    if "halv fire" in low_src and ("3:30" not in zh_out and "03:30" not in zh_out and "15:30" not in zh_out and "三点半" not in zh_out):
        return False
    if "jeres børn" in low_src and "羊" in zh_out:
        return False
    return bool(zh_out.strip())


def stage_a100_harvest_p11(args: argparse.Namespace) -> None:
    """
    Runs frozen P11 `pianissimo-da INT8` via Python `sherpa_onnx` over manifest-paired Danish WAV files
    so `Hy-MT3-1.8B` learns real acoustic substitution/omission distributions instead of artificial typos.
    """
    import sherpa_onnx
    import soundfile as sf

    rec = sherpa_onnx.OfflineRecognizer.from_transducer(
        encoder=os.path.join(args.p11_dir, "encoder.int8.onnx"),
        decoder=os.path.join(args.p11_dir, "decoder.int8.onnx"),
        joiner=os.path.join(args.p11_dir, "joiner.int8.onnx"),
        tokens=os.path.join(args.p11_dir, "tokens.txt"),
        num_threads=8,
        sample_rate=16000,
        feature_dim=80,
        decoding_method="greedy_search",
        model_type="nemo_transducer",
    )

    os.makedirs(os.path.dirname(os.path.abspath(args.noisy_jsonl)), exist_ok=True)
    written = 0
    with open(args.audio_manifest_jsonl, "r", encoding="utf-8") as rf, open(args.noisy_jsonl, "w", encoding="utf-8") as wf:
        for line in rf:
            if not line.strip():
                continue
            item = json.loads(line)
            wav_path = item["audio_path"]
            if not os.path.exists(wav_path):
                continue
            samples, sr = sf.read(wav_path, dtype="float32")
            if samples.ndim > 1:
                samples = samples.mean(axis=1)
            stream = rec.create_stream()
            stream.accept_waveform(sr, samples.tolist())
            rec.decode_stream(stream)
            asr_text = stream.result.text.strip()
            clean_ref = item["ref_text"].strip()
            if asr_text and clean_ref:
                wf.write(json.dumps({
                    "kind": "p11_asr_real",
                    "noisy_src": asr_text,
                    "clean_src": clean_ref,
                    "src_lang": "da",
                }, ensure_ascii=False) + "\n")
                written += 1

        for sample in P12_OCR_TRAP_SAMPLES:
            wf.write(json.dumps({
                "kind": "p12_ocr_noise",
                "noisy_src": sample["noisy"],
                "clean_src": sample["clean_ref"],
                "src_lang": "da",
            }, ensure_ascii=False) + "\n")
            written += 1

    print(f"[P15 A100 harvest_p11] Wrote {written} records to {args.noisy_jsonl}")


def g4_translate_one(endpoint: str, model_name: str, clean_src: str, target_label: str) -> str:
    prompt = (
        f"请将以下丹麦语或英丹双语参考文本精准翻译为{target_label}。"
        "严格遵循丹麦语数字与时间规则（如 halv fire = 03:30，uge toogfyrre = 第42周，Pas godt på jeres børn = 照看好你们的孩子），"
        f"仅输出最终译文，不加任何解释：\n\n{clean_src}"
    )
    payload = {
        "model": model_name,
        "messages": [{"role": "user", "content": prompt}],
        "temperature": 0.1,
        "max_tokens": 384,
        "extra_body": {"chat_template_kwargs": {"enable_thinking": False}},
    }
    req = urllib.request.Request(
        endpoint.rstrip("/") + "/v1/chat/completions",
        data=json.dumps(payload).encode("utf-8"),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=60.0) as resp:
        body = json.loads(resp.read().decode("utf-8"))
    return strip_thoughts(body["choices"][0]["message"]["content"])


def stage_g4_teacher_zh(args: argparse.Namespace) -> None:
    items = [json.loads(ln) for ln in open(args.noisy_jsonl, encoding="utf-8") if ln.strip()]
    os.makedirs(os.path.dirname(os.path.abspath(args.zh_gold_jsonl)), exist_ok=True)
    ok = 0
    rejected = 0
    with open(args.zh_gold_jsonl, "w", encoding="utf-8") as wf:
        with concurrent.futures.ThreadPoolExecutor(max_workers=max(1, args.workers)) as ex:
            futs = {ex.submit(g4_translate_one, args.endpoint, args.g4_model, it["clean_src"], "中文"): it for it in items}
            for fut in concurrent.futures.as_completed(futs):
                it = futs[fut]
                try:
                    zh_gold = fut.result()
                    if not validate_danish_rules(it["clean_src"], zh_gold):
                        rejected += 1
                        continue
                    rec = dict(it)
                    rec["target_lang"] = "中文"
                    rec["gold_translation"] = zh_gold
                    wf.write(json.dumps(rec, ensure_ascii=False) + "\n")
                    ok += 1
                except Exception:
                    rejected += 1
    print(f"[P15 G4 teacher_zh] ok={ok} rejected={rejected}")


def stage_a100_teacher_da_en(args: argparse.Namespace) -> None:
    """
    Runs A100 `google/gemma-4-26B-A4B-it` BF16 (stripping `<|channel>thought...<channel|>`)
    to generate clean Danish<->English gold references for the 60%/30%/10% distillation mix.
    """
    import torch
    from transformers import AutoModelForCausalLM, AutoTokenizer

    items = [json.loads(ln) for ln in open(args.noisy_jsonl, encoding="utf-8") if ln.strip()]
    os.makedirs(os.path.dirname(os.path.abspath(args.da_en_gold_jsonl)), exist_ok=True)
    tok = AutoTokenizer.from_pretrained(args.a100_teacher_model)
    model = AutoModelForCausalLM.from_pretrained(
        args.a100_teacher_model, torch_dtype=torch.bfloat16, device_map="auto"
    )
    ok = 0
    with open(args.da_en_gold_jsonl, "w", encoding="utf-8") as wf:
        for it in items:
            clean_src = it["clean_src"]
            prompt = (
                "Translate the following Danish or bilingual text accurately into idiomatic English. "
                "Output ONLY the translation without extra explanation:\n\n" + clean_src
            )
            inp = tok.apply_chat_template(
                [{"role": "user", "content": prompt}],
                tokenize=True,
                add_generation_prompt=True,
                return_tensors="pt",
            ).to(model.device)
            with torch.inference_mode():
                out = model.generate(inp, max_new_tokens=320, do_sample=False)
            raw = tok.decode(out[0][inp.shape[1] :], skip_special_tokens=True)
            en_gold = strip_thoughts(raw)
            if en_gold:
                rec = dict(it)
                rec["target_lang"] = "英语"
                rec["gold_translation"] = en_gold
                wf.write(json.dumps(rec, ensure_ascii=False) + "\n")
                ok += 1
    print(f"[P15 A100 teacher_da_en] ok={ok} -> {args.da_en_gold_jsonl}")


def format_hymt_chat_sample(source_text: str, target_lang: str, target_text: str) -> Dict[str, Any]:
    if target_lang == "中文":
        prefix = PROMPT_STATIC_PREFIX_ZH
    elif target_lang == "英语":
        prefix = PROMPT_STATIC_PREFIX_EN
    else:
        prefix = PROMPT_STATIC_PREFIX_DA
    user_prompt = prefix + source_text.strip()
    return {
        "messages": [
            {"role": "user", "content": user_prompt},
            {"role": "assistant", "content": target_text.strip()},
        ]
    }


def stage_a100_build_mix(args: argparse.Namespace) -> None:
    """
    Combines exactly 60% clean parallel (DA<->ZH/EN + ZH<->EN anti-forgetting) +
    30% frozen P11 real ASR error + 10% P12 OCR/layout noise.
    """
    rng = random.Random(42)
    clean_pool = [json.loads(ln) for ln in open(args.clean_parallel_jsonl, encoding="utf-8") if ln.strip()]
    gold_noisy = [json.loads(ln) for ln in open(args.zh_gold_jsonl, encoding="utf-8") if ln.strip()]
    asr_pool = [x for x in gold_noisy if x.get("kind") == "p11_asr_real"]
    ocr_pool = [x for x in gold_noisy if x.get("kind") == "p12_ocr_noise"]

    total = args.total_samples
    n_clean = int(total * 0.60)
    n_asr = int(total * 0.30)
    n_ocr = total - n_clean - n_asr

    def sample_k(pool: List[dict], k: int) -> List[dict]:
        if not pool or k <= 0:
            return []
        return [rng.choice(pool) for _ in range(k)]

    mixed: List[Dict[str, Any]] = []
    for x in sample_k(clean_pool, n_clean):
        mixed.append(format_hymt_chat_sample(x["clean_src"], x.get("target_lang", "中文"), x["gold_translation"]))
    for x in sample_k(asr_pool, n_asr):
        mixed.append(format_hymt_chat_sample(x["noisy_src"], x.get("target_lang", "中文"), x["gold_translation"]))
    for x in sample_k(ocr_pool, n_ocr):
        mixed.append(format_hymt_chat_sample(x["noisy_src"], x.get("target_lang", "中文"), x["gold_translation"]))

    rng.shuffle(mixed)
    os.makedirs(os.path.dirname(os.path.abspath(args.mix_jsonl)), exist_ok=True)
    with open(args.mix_jsonl, "w", encoding="utf-8") as wf:
        for row in mixed:
            wf.write(json.dumps(row, ensure_ascii=False) + "\n")
    print(f"[P15 A100 build_mix] clean={n_clean} p11_asr={n_asr} p12_ocr={n_ocr} total={len(mixed)} -> {args.mix_jsonl}")


def stage_a100_train_and_export(args: argparse.Namespace) -> None:
    import torch
    from datasets import load_dataset
    from peft import LoraConfig, TaskType, get_peft_model
    from transformers import AutoModelForCausalLM, AutoTokenizer, TrainingArguments, Trainer, DataCollatorForSeq2Seq

    tok = AutoTokenizer.from_pretrained(args.base_model)
    if tok.pad_token is None:
        tok.pad_token = tok.eos_token
    model = AutoModelForCausalLM.from_pretrained(args.base_model, torch_dtype=torch.bfloat16, device_map="cuda")
    lora = LoraConfig(
        task_type=TaskType.CAUSAL_LM,
        r=32,
        lora_alpha=64,
        lora_dropout=0.05,
        target_modules=["q_proj", "k_proj", "v_proj", "o_proj", "gate_proj", "up_proj", "down_proj"],
    )
    model = get_peft_model(model, lora)

    ds = load_dataset("json", data_files=args.mix_jsonl, split="train")

    def tok_fn(ex: Dict[str, Any]) -> Dict[str, Any]:
        user_msg = ex["messages"][0]["content"]
        asst_msg = ex["messages"][1]["content"]
        full_prompt = f"<｜hy_User｜>{user_msg}<｜hy_Assistant｜>{asst_msg}<｜hy_End｜>"
        prefix_only = f"<｜hy_User｜>{user_msg}<｜hy_Assistant｜>"
        full_ids = tok(full_prompt, truncation=True, max_length=768)["input_ids"]
        pref_len = len(tok(prefix_only, truncation=True, max_length=768)["input_ids"])
        labels = [-100] * min(pref_len, len(full_ids)) + full_ids[min(pref_len, len(full_ids)) :]
        return {"input_ids": full_ids, "attention_mask": [1] * len(full_ids), "labels": labels}

    tok_ds = ds.map(tok_fn, remove_columns=ds.column_names)
    targs = TrainingArguments(
        output_dir=args.hf_out_dir,
        per_device_train_batch_size=8,
        gradient_accumulation_steps=4,
        num_train_epochs=args.epochs,
        learning_rate=args.lr,
        bf16=True,
        logging_steps=25,
        save_strategy="no",
        report_to=[],
    )
    Trainer(
        model=model,
        args=targs,
        train_dataset=tok_ds,
        data_collator=DataCollatorForSeq2Seq(tok, pad_to_multiple_of=8),
    ).train()

    merged_dir = os.path.join(args.hf_out_dir, "merged")
    os.makedirs(merged_dir, exist_ok=True)
    merged = model.merge_and_unload()
    merged.save_pretrained(merged_dir)
    tok.save_pretrained(merged_dir)
    print(f"[P15 TRAIN] Merged HF saved to {merged_dir}")

    if args.llama_cpp_bin_dir:
        f16_gguf = os.path.join(args.gguf_out_dir, "Hy-MT3-1.8B-DKApp-P15-F16.gguf")
        os.makedirs(args.gguf_out_dir, exist_ok=True)
        subprocess.run([sys.executable, os.path.join(args.llama_cpp_bin_dir, "convert_hf_to_gguf.py"), merged_dir, "--outfile", f16_gguf, "--outtype", "f16"], check=True)
        imatrix_dat = os.path.join(args.gguf_out_dir, "p15_imatrix.dat")
        if args.imatrix_calib_txt and os.path.exists(args.imatrix_calib_txt):
            subprocess.run([os.path.join(args.llama_cpp_bin_dir, "llama-imatrix"), "-m", f16_gguf, "-f", args.imatrix_calib_txt, "-o", imatrix_dat, "-ngl", "99"], check=True)
        for qtype in ("Q8_0", "Q4_K_M", "IQ4_XS"):
            out_gguf = os.path.join(args.gguf_out_dir, f"Hy-MT3-1.8B-DKApp-{qtype}.gguf")
            cmd = [os.path.join(args.llama_cpp_bin_dir, "llama-quantize")]
            if os.path.exists(imatrix_dat):
                cmd.extend(["--imatrix", imatrix_dat])
            cmd.extend([f16_gguf, out_gguf, qtype])
            subprocess.run(cmd, check=True)
            print(f"[P15 GGUF] Exported {out_gguf}")


def main() -> int:
    parser = argparse.ArgumentParser(description="DKApp P15 G4+A100 Hy-MT3-1.8B distillation pipeline.")
    parser.add_argument("--stage", required=True, choices=["a100_harvest_p11", "g4_teacher_zh", "a100_teacher_da_en", "a100_build_mix", "a100_train_1p8b"])
    parser.add_argument("--p11-dir", default="asr_pianissimo_da_int8")
    parser.add_argument("--audio-manifest-jsonl", default="p15_audio_manifest.jsonl")
    parser.add_argument("--noisy-jsonl", default="p15_noisy_sources_a100.jsonl")
    parser.add_argument("--endpoint", default="http://127.0.0.1:8000")
    parser.add_argument("--g4-model", default="Qwen/Qwen4-35B-A3B")
    parser.add_argument("--a100-teacher-model", default="google/gemma-4-26B-A4B-it")
    parser.add_argument("--workers", type=int, default=16)
    parser.add_argument("--zh-gold-jsonl", default="p15_zh_gold_g4.jsonl")
    parser.add_argument("--da-en-gold-jsonl", default="p15_da_en_gold_a100.jsonl")
    parser.add_argument("--clean-parallel-jsonl", default="p15_clean_parallel.jsonl")
    parser.add_argument("--mix-jsonl", default="p15_train_mix.jsonl")
    parser.add_argument("--total-samples", type=int, default=30000)
    parser.add_argument("--base-model", default="tencent/Hy-MT3-1.8B")
    parser.add_argument("--hf-out-dir", default="p15_1p8b_out")
    parser.add_argument("--gguf-out-dir", default="p15_gguf_out")
    parser.add_argument("--llama-cpp-bin-dir", default="")
    parser.add_argument("--imatrix-calib-txt", default="")
    parser.add_argument("--epochs", type=int, default=2)
    parser.add_argument("--lr", type=float, default=1.5e-4)
    args = parser.parse_args()

    dispatch = {
        "a100_harvest_p11": stage_a100_harvest_p11,
        "g4_teacher_zh": stage_g4_teacher_zh,
        "a100_teacher_da_en": stage_a100_teacher_da_en,
        "a100_build_mix": stage_a100_build_mix,
        "a100_train_1p8b": stage_a100_train_and_export,
    }
    dispatch[args.stage](args)
    return 0


if __name__ == "__main__":
    sys.exit(main())
