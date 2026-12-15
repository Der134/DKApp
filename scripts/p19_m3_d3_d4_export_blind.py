#!/usr/bin/env python3
"""
DKApp P19 Milestone 3 — Stage D3 (FP32 LoRA Merge + F16 GGUF + Stratified imatrix + 4-Tier Quantize)
                    & Stage D4 (Single-Unseal Blind Evaluation across 8 Models + Dual-Mode MetricX-24):
  - Entry gate: verifies `m3_d2/m3_d2_checkpoint_selection.json` (+ .sha256), `pre_gate_passed is True`,
    and `train_mix_sha256` matches `p19_train_mix.jsonl`.
  - D3: Verifies `third_party/llama.cpp` HEAD == `7258196bf3df9cd7d78e8a00111f5412cf8c55da`,
    merges winner LoRA in CPU FP32 (`W + (alpha/r)*(B@A)`), asserts `torch.isfinite`, exports BF16 HF,
    converts to F16 GGUF (BOS=120000, EOG=120020), builds 4-bucket stratified `p19_imatrix_calib.txt`,
    runs SM80 `llama-imatrix`, quantizes `Q8_0`, `Q4_K_M`, `IQ4_XS`, `IQ4_NL`, verifies EOG=120020,
    and atomically copies to `exports/Hy-MT3-1.8B-DKApp-P19-{tier}.gguf` (+ .sha256).
  - D4: Evaluates 8 models (`p19_bf16` + 4 `p19_*` GGUFs + 3 `p8_*` GGUFs) on all 10 suites,
    scores with untied MetricX-24 XXL (dual-calibrated Ref-mode & QE-mode), COMET, Paired Bootstrap
    (B=1000, seed=20261218), `p19_rule_pass`, `holdout_160`, `p19_glossary_eval_100`, `p19_floor_probe`,
    computes per-tier promotion & `p19_IQ4_NL vs p19_IQ4_XS`, and writes `m3_final/m3_final_eval_report.{json,md}`
    + `m3_per_item_preds_and_scores.json` (+ .sha256).
"""

from __future__ import annotations

import argparse
import gc
import json
import os
import random
import shutil
import sqlite3
import subprocess
import sys
from pathlib import Path
from typing import Any, Dict, List, Mapping, Optional, Sequence, Tuple

import numpy as np

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import p16_ocr_common as p16c  # noqa: E402
import p17_mt_eval_fixes as mtf  # noqa: E402
import p18_common as p18c  # noqa: E402
import p19_common as p19c  # noqa: E402
import p19_m2_common as m2  # noqa: E402

PINNED_LLAMA_CPP_HEAD = "7258196bf3df9cd7d78e8a00111f5412cf8c55da"
HY_BOS_ID = 120000
HY_EOG_ID = 120020
QUANT_TIERS = ("Q8_0", "Q4_K_M", "IQ4_XS", "IQ4_NL")


def format_metricx_prompt(
    source_text: str,
    hypothesis_text: str,
    reference_text: Optional[str] = None,
) -> str:
    """Format MetricX-24 prompt in Ref-mode (with reference:) or QE-mode (without reference:)."""
    s = str(source_text or "").strip()
    h = str(hypothesis_text or "").strip()
    r = str(reference_text or "").strip()
    if r:
        return f"source: {s} candidate: {h} reference: {r}"
    return f"source: {s} candidate: {h}"


def evaluate_tier_promotion(
    *,
    tier: str,
    p19_tier_summary: Mapping[str, Mapping[str, Any]],
    p8_tier_summary: Mapping[str, Mapping[str, Any]],
    p19_bf16_summary: Mapping[str, Mapping[str, Any]],
    max_quant_loss_mx: float = 0.25,
) -> Dict[str, Any]:
    """Evaluate independent tier promotion vs P8 same-tier and vs p19_bf16 quant loss."""
    cp_p19 = float(p19_tier_summary["clean_pure"]["metricx_mean"])
    cp_p8 = float(p8_tier_summary["clean_pure"]["metricx_mean"])
    cp_bf16 = float(p19_bf16_summary["clean_pure"]["metricx_mean"])

    real_p19 = float(p19_tier_summary["p16_wild_real_150"]["metricx_mean"])
    real_p8 = float(p8_tier_summary["p16_wild_real_150"]["metricx_mean"])
    real_bf16 = float(p19_bf16_summary["p16_wild_real_150"]["metricx_mean"])

    fl_p19 = float(p19_tier_summary["p19_floor_probe"]["floor_acc"])
    gl_strict = float(p19_tier_summary["p19_glossary_eval_100"]["strict_acc"])
    gl_lenient = float(p19_tier_summary["p19_glossary_eval_100"]["lenient_acc"])

    quant_loss_cp = round(cp_p19 - cp_bf16, 4)
    quant_loss_real = round(real_p19 - real_bf16, 4)
    beats_p8 = (cp_p19 <= cp_p8 + 0.05) and (real_p19 <= real_p8)
    quant_ok = (quant_loss_cp <= max_quant_loss_mx) and (quant_loss_real <= max_quant_loss_mx)
    domain_ok = (fl_p19 >= 0.85) and (gl_strict >= 0.90) and (gl_lenient >= 0.95)
    passed = bool(beats_p8 and quant_ok and domain_ok)
    return {
        "tier": tier,
        "passed": passed,
        "beats_p8_same_tier": beats_p8,
        "quant_loss_ok": quant_ok,
        "domain_gates_ok": domain_ok,
        "quant_loss_clean_pure_mx": quant_loss_cp,
        "quant_loss_wild_real_150_mx": quant_loss_real,
        "floor_acc": fl_p19,
        "glossary_strict": gl_strict,
        "glossary_lenient": gl_lenient,
    }


def _verify_gguf_bos_eog(gguf_path: Path, llama_dir: Path) -> None:
    gguf_py = llama_dir / "gguf-py"
    if str(gguf_py) not in sys.path:
        sys.path.insert(0, str(gguf_py))
    from gguf import GGUFReader  # type: ignore

    reader = GGUFReader(str(gguf_path), "r")
    bos_f = reader.fields.get("tokenizer.ggml.bos_token_id")
    eos_f = reader.fields.get("tokenizer.ggml.eos_token_id")
    bos_id = int(bos_f.parts[bos_f.data[0]]) if bos_f else -1
    eos_id = int(eos_f.parts[eos_f.data[0]]) if eos_f else -1
    if bos_id != HY_BOS_ID or eos_id != HY_EOG_ID:
        raise RuntimeError(f"GGUF {gguf_path.name} BOS/EOG mismatch: bos={bos_id} eos={eos_id}")


def _merge_lora_cpu_fp32(
    *,
    base_dir: Path,
    ckpt_path: Path,
    merged_hf_dir: Path,
) -> Path:
    marker = merged_hf_dir / ".merge_done"
    if marker.is_file() and (merged_hf_dir / "config.json").is_file():
        print(f"[D3 SKIP] Merged BF16 HF dir exists: {merged_hf_dir}", flush=True)
        return merged_hf_dir

    import torch
    from transformers import AutoModelForCausalLM, AutoTokenizer

    ckpt = torch.load(str(ckpt_path), map_location="cpu", weights_only=False)
    lora_sd: Mapping[str, Any] = ckpt["lora_state_dict"]
    cfg = ckpt.get("config", {})
    r = float(cfg.get("r", 64))
    alpha = float(cfg.get("alpha", 128.0))
    scale = alpha / r

    tokenizer = AutoTokenizer.from_pretrained(str(base_dir))
    try:
        model = AutoModelForCausalLM.from_pretrained(str(base_dir), dtype=torch.float32, device_map="cpu")
    except TypeError:
        model = AutoModelForCausalLM.from_pretrained(str(base_dir), torch_dtype=torch.float32, device_map="cpu")

    merged_cnt = 0
    for name, mod in model.named_modules():
        if isinstance(mod, torch.nn.Linear):
            ka = f"{name}.lora_A"
            kb = f"{name}.lora_B"
            if ka in lora_sd and kb in lora_sd:
                a = lora_sd[ka].to(dtype=torch.float32, device="cpu")
                b = lora_sd[kb].to(dtype=torch.float32, device="cpu")
                with torch.no_grad():
                    mod.weight.add_((b @ a) * scale)
                merged_cnt += 1
    if merged_cnt == 0:
        raise RuntimeError("Merged 0 LoRA layers!")

    for p_name, p in model.named_parameters():
        if not torch.isfinite(p).all():
            raise RuntimeError(f"Non-finite parameter after FP32 merge: {p_name}")

    model = model.to(dtype=torch.bfloat16)
    if merged_hf_dir.exists():
        shutil.rmtree(merged_hf_dir)
    merged_hf_dir.mkdir(parents=True, exist_ok=True)
    model.save_pretrained(str(merged_hf_dir))
    tokenizer.save_pretrained(str(merged_hf_dir))
    marker.write_text(f"merged_layers={merged_cnt}\n", encoding="utf-8")

    del model
    gc.collect()
    return merged_hf_dir


def _build_stratified_imatrix_calib(
    *,
    train_rows: Sequence[Mapping[str, Any]],
    decontam: m2.DecontaminationIndex,
    out_path: Path,
    target_bytes: int = 180_000,
) -> Path:
    if out_path.is_file() and out_path.stat().st_size >= 140_000:
        return out_path
    rng = random.Random(20261230)
    buckets: Dict[str, List[str]] = {
        "ml_ocr": [],
        "glossary_floor": [],
        "clean_single": [],
        "asr_zh2da": [],
    }
    for r in train_rows:
        src = str(r.get("src") or "")
        tgt = str(r.get("target") or "")
        if decontam.has_text_leak(src) or decontam.has_text_leak(tgt):
            continue
        txt = f"<｜hy_begin▁of▁sentence｜><｜hy_User｜>{r['prompt']}<｜hy_Assistant｜>{tgt}<｜hy_End｜>\n"
        mod = str(r.get("module") or "")
        if r.get("is_multiline") or mod == "C_real_ocr_onpolicy":
            buckets["ml_ocr"].append(txt)
        elif mod == "B_glossary_aligned" or "euro_floor" in str(r.get("seed_cell") or ""):
            buckets["glossary_floor"].append(txt)
        elif mod == "D2_real_asr_onpolicy" or r.get("target_lang") == "丹麦语":
            buckets["asr_zh2da"].append(txt)
        else:
            buckets["clean_single"].append(txt)

    for v in buckets.values():
        rng.shuffle(v)

    lines: List[str] = []
    cur_bytes = 0
    # Ensure >= 30% from ml_ocr
    quotas = [("ml_ocr", 0.36), ("glossary_floor", 0.24), ("clean_single", 0.24), ("asr_zh2da", 0.16)]
    for b_name, frac in quotas:
        lim = int(target_bytes * frac)
        b_bytes = 0
        for item in buckets[b_name]:
            if b_bytes >= lim:
                break
            lines.append(item)
            sz = len(item.encode("utf-8"))
            b_bytes += sz
            cur_bytes += sz
            if cur_bytes >= 200_000:
                break
    m2.atomic_write_bytes(out_path, "".join(lines).encode("utf-8"), write_sha256=True)
    return out_path


def run_stage_d3(
    *,
    repo_root: Path,
    p19_dir: Path,
    work_dir: Path,
    winner_ckpt: Path,
    train_rows: Sequence[Mapping[str, Any]],
    decontam: m2.DecontaminationIndex,
) -> Dict[str, Path]:
    llama_dir = repo_root / "third_party" / "llama.cpp"
    head = subprocess.check_output(["git", "-C", str(llama_dir), "rev-parse", "HEAD"], text=True).strip()
    if head != PINNED_LLAMA_CPP_HEAD:
        raise RuntimeError(f"third_party/llama.cpp HEAD={head} != pinned {PINNED_LLAMA_CPP_HEAD}")

    base_dir = work_dir / "hy_mt3_1p8b_base"
    if not base_dir.is_dir():
        base_dir = Path("/content/dkapp_p18_work/hy_mt3_1p8b_base")

    merged_hf = _merge_lora_cpu_fp32(
        base_dir=base_dir,
        ckpt_path=winner_ckpt,
        merged_hf_dir=work_dir / "p19_merged_hf",
    )

    f16_gguf = work_dir / "p19_merged_f16.gguf"
    if not f16_gguf.is_file():
        subprocess.run(
            [sys.executable, str(llama_dir / "convert_hf_to_gguf.py"), str(merged_hf), "--outfile", str(f16_gguf), "--outtype", "f16"],
            check=True,
        )
    _verify_gguf_bos_eog(f16_gguf, llama_dir)

    calib_txt = _build_stratified_imatrix_calib(
        train_rows=train_rows,
        decontam=decontam,
        out_path=work_dir / "p19_imatrix_calib.txt",
    )

    bins_dir = work_dir / "llama_bins_sm80"
    imatrix_bin = bins_dir / "llama-imatrix"
    quantize_bin = bins_dir / "llama-quantize"
    imatrix_dat = work_dir / "p19_imatrix.dat"
    if not imatrix_dat.is_file():
        subprocess.run(
            [
                str(imatrix_bin),
                "-m", str(f16_gguf),
                "-f", str(calib_txt),
                "--parse-special",
                "--process-output",
                "-c", "512",
                "--chunks", "80",
                "-ngl", "99",
                "-o", str(imatrix_dat),
            ],
            check=True,
        )

    exports_dir = p19_dir / "exports"
    exports_dir.mkdir(parents=True, exist_ok=True)
    exported: Dict[str, Path] = {}
    for tier in QUANT_TIERS:
        dst = exports_dir / f"Hy-MT3-1.8B-DKApp-P19-{tier}.gguf"
        if m2.verify_sha256_sidecar(dst, min_bytes=1024 * 1024):
            _verify_gguf_bos_eog(dst, llama_dir)
            exported[tier] = dst
            continue
        local_q = work_dir / f"p19_{tier}.gguf"
        if not local_q.is_file():
            cmd = [str(quantize_bin)]
            if tier != "Q8_0":
                cmd.extend(["--imatrix", str(imatrix_dat)])
            cmd.extend([str(f16_gguf), str(local_q), tier])
            subprocess.run(cmd, check=True)
        _verify_gguf_bos_eog(local_q, llama_dir)
        tmp_dst = dst.with_suffix(".gguf.tmp")
        shutil.copy2(local_q, tmp_dst)
        tmp_dst.replace(dst)
        m2.write_sha256_sidecar(dst)
        exported[tier] = dst
        print(f"[D3 EXPORT] {tier} -> {dst.name}", flush=True)
    return exported


def _run_gguf_batch_eval(
    *,
    gguf_path: Path,
    jni_bin: Path,
    eval_suites: Mapping[str, Sequence[Mapping[str, Any]]],
    work_dir: Path,
    tag: str,
) -> Dict[str, List[str]]:
    in_rows: List[Dict[str, Any]] = []
    index_map: List[Tuple[str, int]] = []
    for s_name, s_items in eval_suites.items():
        for idx, it in enumerate(s_items):
            in_rows.append({"id": f"{s_name}__{idx}", "prompt": str(it["prompt"])})
            index_map.append((s_name, idx))
    in_p = work_dir / f"d4_in_{tag}.jsonl"
    out_p = work_dir / f"d4_out_{tag}.jsonl"
    m2.atomic_write_jsonl(in_p, in_rows, write_sha256=False)
    subprocess.run(
        [
            str(jni_bin),
            "--model", str(gguf_path),
            "--in-jsonl", str(in_p),
            "--out-jsonl", str(out_p),
            "--ngl", "99",
            "--n-ctx", "2048",
            "--n-batch", "512",
            "--max-new-tokens", "384",
            "--threads", "8",
        ],
        check=True,
    )
    preds_by_suite: Dict[str, List[str]] = {s: [""] * len(items) for s, items in eval_suites.items()}
    out_rows = m2.load_jsonl_safe(out_p)
    for (s_name, idx), row in zip(index_map, out_rows):
        preds_by_suite[s_name][idx] = str(row.get("pred") or row.get("output") or "").strip()
    return preds_by_suite


def _score_metricx_dual_mode(
    eval_suites: Mapping[str, Sequence[Mapping[str, Any]]],
    run_payloads: Mapping[str, Mapping[str, Any]],
) -> Dict[str, Dict[str, List[float]]]:
    import sentencepiece as spm
    import torch
    import p19_m2_c3_ablation_2x2 as c3
    from huggingface_hub import hf_hub_download, snapshot_download
    from safetensors import safe_open
    from transformers import MT5Config, MT5ForConditionalGeneration

    sp_path = hf_hub_download(repo_id=c3.METRICX_TOKENIZER_ID, filename="spiece.model")
    sp = spm.SentencePieceProcessor(model_file=sp_path)

    class _UntiedMT5(MT5ForConditionalGeneration):
        _tied_weights_keys = []

        def tie_weights(self, *args: Any, **kwargs: Any) -> None:
            if hasattr(self, "encoder") and hasattr(self, "shared"):
                self.encoder.embed_tokens.weight = self.shared.weight
            if hasattr(self, "decoder") and hasattr(self, "shared"):
                self.decoder.embed_tokens.weight = self.shared.weight

    cfg = MT5Config.from_pretrained(c3.METRICX_MODEL_ID)
    cfg.tie_word_embeddings = False
    try:
        model = _UntiedMT5.from_pretrained(
            c3.METRICX_MODEL_ID, config=cfg, dtype=torch.bfloat16, device_map="auto", attn_implementation="eager"
        )
    except TypeError:
        model = _UntiedMT5.from_pretrained(
            c3.METRICX_MODEL_ID, config=cfg, torch_dtype=torch.bfloat16, device_map="auto"
        )

    lm_w = model.lm_head.weight
    sh_w = model.shared.weight
    if lm_w.data_ptr() == sh_w.data_ptr() or torch.equal(lm_w[c3.METRICX_SENTINEL_ID].cpu(), sh_w[c3.METRICX_SENTINEL_ID].cpu()):
        snap_dir = Path(snapshot_download(repo_id=c3.METRICX_MODEL_ID, allow_patterns=["*.safetensors", "*.json"]))
        idx_json = snap_dir / "model.safetensors.index.json"
        if idx_json.is_file():
            wmap = json.loads(idx_json.read_text(encoding="utf-8")).get("weight_map", {})
            shard_file = snap_dir / wmap["lm_head.weight"]
        else:
            shard_file = snap_dir / "model.safetensors"
        with safe_open(str(shard_file), framework="pt", device="cpu") as sf:
            raw_lm = sf.get_tensor("lm_head.weight").to(dtype=torch.bfloat16).clone()
        dev = lm_w.device
        new_head = torch.nn.Linear(cfg.d_model, cfg.vocab_size, bias=False, device=dev, dtype=torch.bfloat16)
        new_head.weight.copy_(raw_lm.to(dev))
        model.lm_head = new_head
    model.eval()
    dev = model.shared.weight.device

    def _score_prompts(prompts: Sequence[str]) -> List[float]:
        s_vals: List[float] = []
        with torch.no_grad():
            for b0 in range(0, len(prompts), 32):
                chunk = prompts[b0 : b0 + 32]
                seqs = [list(sp.encode(p, out_type=int))[:1536] for p in chunk]
                seqs = [s[:-1] if (len(s) > 1 and s[-1] == 1) else (s or [0]) for s in seqs]
                max_l = max(len(s) for s in seqs)
                padded = [s + [0] * (max_l - len(s)) for s in seqs]
                masks = [[1] * len(s) + [0] * (max_l - len(s)) for s in seqs]
                enc_ids = torch.tensor(padded, dtype=torch.long, device=dev)
                att_m = torch.tensor(masks, dtype=torch.long, device=dev)
                dec_in = torch.zeros((len(chunk), 1), dtype=torch.long, device=dev)
                out = model(input_ids=enc_ids, attention_mask=att_m, decoder_input_ids=dec_in, use_cache=False)
                vals = out.logits[:, 0, c3.METRICX_SENTINEL_ID].float().clamp(0.0, 25.0).cpu().tolist()
                s_vals.extend(round(float(v), 4) for v in vals)
        return s_vals

    # Dual calibration: Ref-mode AND QE-mode
    cal_ref = _score_prompts([
        format_metricx_prompt("Vi ses klokken halv fire i morgen.", "我们明天三点半见。", "我们明天下午三点半见。"),
        format_metricx_prompt("Vi ses klokken halv fire i morgen.", "banana toaster purple 99999", "我们明天下午三点半见。"),
    ])
    cal_qe = _score_prompts([
        format_metricx_prompt("Vi ses klokken halv fire i morgen.", "我们明天三点半见。", None),
        format_metricx_prompt("Vi ses klokken halv fire i morgen.", "banana toaster purple 99999", None),
    ])
    print(f"[D4 METRICX CALIB] ref=({cal_ref[0]:.4f}, {cal_ref[1]:.4f}) qe=({cal_qe[0]:.4f}, {cal_qe[1]:.4f})", flush=True)
    if not (cal_ref[0] < 5.0 and cal_ref[1] > 5.0 and cal_qe[0] < 5.0 and cal_qe[1] > 5.0):
        raise RuntimeError(f"MetricX dual calibration failed: ref={cal_ref}, qe={cal_qe}")

    scores: Dict[str, Dict[str, List[float]]] = {tag: {} for tag in run_payloads}
    for s_name, s_items in eval_suites.items():
        for tag, payload in run_payloads.items():
            hyps = payload["preds_by_suite"][s_name]
            prompts = [
                format_metricx_prompt(
                    str(it.get("clean_src") or it.get("noisy_src") or it.get("src") or ""),
                    str(h),
                    str(it.get("gold_translation") or it.get("ref") or it.get("target") or "") or None,
                )
                for it, h in zip(s_items, hyps)
            ]
            scores[tag][s_name] = _score_prompts(prompts)

    del model
    gc.collect()
    torch.cuda.empty_cache()
    return scores


def run_stage_d3_d4(args: argparse.Namespace) -> Dict[str, Any]:
    repo_root = Path(args.repo_root).resolve()
    p19_dir = Path(args.p19_dir)
    p18_dir = Path(args.p18_dir)
    p82_dir = Path(args.p82_dir)
    work_dir = Path(args.work_dir)
    sidecar_dir = p19_dir / "sidecar_dbs"
    lexicon_db = work_dir / "dkapp_p6_lexicon" / "dk_lexicon_full_p14.db"
    ocr_aux_db = work_dir / "dkapp_p6_lexicon" / "dk_ocr_aux.db"
    core_db = sidecar_dir / "dk_proper_nouns_core.db"

    m2.verify_p19_m2_pinned_assets(
        repo_root=repo_root,
        sidecar_dir=sidecar_dir,
        lexicon_db=lexicon_db,
        ocr_aux_db=ocr_aux_db,
    )

    sel_path = p19_dir / "m3_d2" / "m3_d2_checkpoint_selection.json"
    if not m2.verify_sha256_sidecar(sel_path):
        raise RuntimeError(f"Missing or invalid SHA-256 sidecar for {sel_path}")
    sel = json.loads(sel_path.read_text(encoding="utf-8"))
    if sel.get("pre_gate_passed") is not True:
        raise RuntimeError("D2 pre_gate_passed is not True; aborting D3/D4!")

    train_mix_path = p19_dir / "p19_train_mix.jsonl"
    if not m2.verify_sha256_sidecar(train_mix_path):
        raise RuntimeError(f"Missing or invalid SHA-256 sidecar for {train_mix_path}")
    train_mix_sha = m2.compute_sha256(train_mix_path)
    if str(sel.get("train_mix_sha256") or "") != train_mix_sha:
        raise RuntimeError("train_mix_sha256 mismatch between D2 selection and p19_train_mix.jsonl!")

    all_train = m2.load_jsonl_safe(train_mix_path)
    winner_ep = int(sel["winner_epoch"])
    winner_ckpt = Path(sel["winner_ckpt"])

    # Load all 10 suites (single unseal of p16_wild_real_150)
    lex_conn = sqlite3.connect(f"file:{lexicon_db.resolve()}?mode=ro", uri=True)
    try:
        with p19c.open_sqlite_exonym_lookup(core_db) as exo_lookup:
            def _prompt_for_eval(src: str, tl: str) -> str:
                if tl == "中文":
                    lm = p19c.load_sqlite_lemma_map(lex_conn, p19c.tokenize_lower(src))
                    eff = p19c.select_glossary_and_exonyms(src, [], "中文", lemma_map=lm, exonym_lookup_fn=exo_lookup)
                    return mtf.build_hymt3_prompt(src, "中文", [list(x) for x in eff])
                return mtf.build_hymt3_prompt(src, tl, [])

            real_150 = m2.load_jsonl_safe(p18_dir / "p16_wild_real_150.jsonl")
            real_150_otsl: List[Dict[str, Any]] = []
            for it in real_150:
                src_raw = str(it.get("noisy_src") or it.get("clean_src") or "")
                it["input_src"] = src_raw
                it["prompt"] = _prompt_for_eval(src_raw, str(it.get("target_lang") or "中文"))
                it_c = dict(it)
                src_cln = p16c.clean_vlm_ocr_text(src_raw)
                it_c["input_src"] = src_cln
                it_c["prompt"] = _prompt_for_eval(src_cln, str(it.get("target_lang") or "中文"))
                real_150_otsl.append(it_c)

            clean_pure = m2.load_jsonl_safe(p82_dir / "p8_2_eval_clean_pure.jsonl")
            for it in clean_pure:
                s = str(it.get("clean_src") or "")
                it["input_src"] = s
                it["prompt"] = _prompt_for_eval(s, str(it.get("target_lang") or "中文"))

            p11_aligned = m2.load_jsonl_safe(p82_dir / "p8_2_eval_p11_aligned.jsonl")
            for it in p11_aligned:
                s = str(it.get("noisy_src") or it.get("clean_src") or "")
                it["input_src"] = s
                it["prompt"] = _prompt_for_eval(s, str(it.get("target_lang") or "中文"))

            dev17 = m2.load_jsonl_safe(p18_dir / "p16_wild_dev_17.jsonl")
            for it in dev17:
                s = str(it.get("noisy_src") or it.get("clean_src") or "")
                it["input_src"] = s
                it["prompt"] = _prompt_for_eval(s, str(it.get("target_lang") or "中文"))

            p12_wild = m2.load_jsonl_safe(p82_dir / "p8_2_eval_p12_wild.jsonl")
            for it in p12_wild:
                s = str(it.get("noisy_src") or it.get("clean_src") or "")
                it["input_src"] = s
                it["prompt"] = _prompt_for_eval(s, str(it.get("target_lang") or "中文"))

            holdout_raw = json.loads((p82_dir / "p8_2_holdout_160.json").read_text(encoding="utf-8"))
            holdout_160 = mtf.fix_holdout_glossary_track(holdout_raw)
            for it in holdout_160:
                s = str(it.get("src") or it.get("clean_src") or "")
                it["input_src"] = s
                if not it.get("prompt"):
                    gl = it.get("glossary") or []
                    it["prompt"] = mtf.build_hymt3_prompt(s, str(it.get("target_lang") or "中文"), gl)
    finally:
        lex_conn.close()

    gl_100 = json.loads((repo_root / "p19_eval_sets" / "p19_glossary_eval_100.json").read_text(encoding="utf-8"))
    for it in gl_100:
        it["input_src"] = str(it.get("src") or "")
    floor_20 = m2.load_jsonl_safe(repo_root / "p19_eval_sets" / "p19_floor_probe.jsonl")
    for it in floor_20:
        it["input_src"] = str(it.get("src") or "")
    zh2da_40 = m2.load_jsonl_safe(p19_dir / "p19_eval_zh2da_flores.jsonl")
    for it in zh2da_40:
        it["input_src"] = str(it.get("src") or it.get("clean_src") or "")

    eval_suites: Dict[str, List[Dict[str, Any]]] = {
        "p16_wild_real_150": real_150,
        "p16_wild_real_150_otsl_clean": real_150_otsl,
        "clean_pure": clean_pure,
        "p11_aligned": p11_aligned,
        "p16_wild_dev_17": dev17,
        "p12_wild": p12_wild,
        "holdout_160": holdout_160,
        "p19_glossary_eval_100": gl_100,
        "p19_floor_probe": floor_20,
        "p19_eval_zh2da_flores": zh2da_40,
    }

    # Build strict decontam for D3 imatrix across all 9+ eval & 3 val sets
    decontam = m2.DecontaminationIndex(jaccard_max=0.50, phash_max_dist=10)
    for s_items in eval_suites.values():
        for it in s_items:
            for k in ("input_src", "clean_src", "noisy_src", "src", "gold_translation", "target"):
                v = str(it.get(k) or "").strip()
                if v:
                    decontam.add_text(v)
    for vf in ("p19_internal_val_multiline.jsonl", "p19_internal_val_clean_50.jsonl", "p19_eval_zh2da_flores.jsonl"):
        vp = p19_dir / vf
        if vp.is_file():
            for it in m2.load_jsonl_safe(vp):
                for k in ("noisy_src", "clean_src", "src", "gold_translation"):
                    v = str(it.get(k) or "").strip()
                    if v:
                        decontam.add_text(v)

    exported_ggufs = run_stage_d3(
        repo_root=repo_root,
        p19_dir=p19_dir,
        work_dir=work_dir,
        winner_ckpt=winner_ckpt,
        train_rows=all_train,
        decontam=decontam,
    )

    d4_dir = p19_dir / "m3_final"
    d4_dir.mkdir(parents=True, exist_ok=True)
    run_payloads: Dict[str, Dict[str, Any]] = {}

    # 1. p19_bf16 (reuse D2 winner preds for 5 overlapping suites)
    bf16_path = d4_dir / "preds_p19_bf16.json"
    if m2.verify_sha256_sidecar(bf16_path, min_bytes=512):
        run_payloads["p19_bf16"] = json.loads(bf16_path.read_text(encoding="utf-8"))
    else:
        import torch
        import p19_m2_c3_ablation_2x2 as c3
        import p19_m3_d1_d2_train_select as d12
        from transformers import AutoModelForCausalLM, AutoTokenizer

        d2_cached = json.loads((p19_dir / "m3_d2" / f"preds_bf16_ep{winner_ep}.json").read_text(encoding="utf-8"))
        preds_bf16: Dict[str, List[str]] = {}
        remaining_suites: Dict[str, List[Dict[str, Any]]] = {}
        for s_name, s_items in eval_suites.items():
            if s_name in d2_cached.get("preds_by_suite", {}):
                preds_bf16[s_name] = list(d2_cached["preds_by_suite"][s_name])
            else:
                remaining_suites[s_name] = s_items

        base_dir = work_dir / "hy_mt3_1p8b_base"
        if not base_dir.is_dir():
            base_dir = Path("/content/dkapp_p18_work/hy_mt3_1p8b_base")
        if remaining_suites:
            tokenizer = AutoTokenizer.from_pretrained(str(base_dir))
            try:
                model = AutoModelForCausalLM.from_pretrained(str(base_dir), dtype=torch.bfloat16, device_map="cuda")
            except TypeError:
                model = AutoModelForCausalLM.from_pretrained(str(base_dir), torch_dtype=torch.bfloat16, device_map="cuda")
            c3._inject_lora(model, r=64, alpha=128.0)
            ckpt = torch.load(str(winner_ckpt), map_location="cpu", weights_only=False)
            d12._load_lora_state_dict(model, ckpt["lora_state_dict"])
            model.eval()
            known_drift = False
            for s_name, s_items in remaining_suites.items():
                prompts = [str(it["prompt"]) for it in s_items]
                preds, lp_ok = c3._generate_bf16_with_leftpad_gate(
                    model, tokenizer, prompts, batch_size=16, max_new_tokens=384,
                    use_llamacpp_penalty=True, skip_probe_if_known_drift=known_drift,
                )
                if not lp_ok:
                    known_drift = True
                preds_bf16[s_name] = preds
            del model
            gc.collect()
            torch.cuda.empty_cache()
        run_payloads["p19_bf16"] = {"tag": "p19_bf16", "preds_by_suite": preds_bf16}
        m2.atomic_write_json(bf16_path, run_payloads["p19_bf16"], write_sha256=True)

    # 2. 7 GGUFs via p18_jni_batch_eval
    jni_bin = work_dir / "p18_jni_batch_eval_build" / "p18_jni_batch_eval"
    p8_exports_dir = Path(args.p8_exports_dir)
    gguf_models: List[Tuple[str, Path]] = [(f"p19_{t}", exported_ggufs[t]) for t in QUANT_TIERS]
    for t in ("Q8_0", "Q4_K_M", "IQ4_XS"):
        p8_cand = p8_exports_dir / f"Hy-MT3-1.8B-DKApp-P8-{t}.gguf"
        if not p8_cand.is_file():
            p8_cand = p82_dir / "exports" / f"Hy-MT3-1.8B-DKApp-P8-{t}.gguf"
        gguf_models.append((f"p8_{t}", p8_cand))

    for m_tag, m_gguf in gguf_models:
        out_p = d4_dir / f"preds_{m_tag}.json"
        if m2.verify_sha256_sidecar(out_p, min_bytes=512):
            run_payloads[m_tag] = json.loads(out_p.read_text(encoding="utf-8"))
            continue
        preds_map = _run_gguf_batch_eval(
            gguf_path=m_gguf, jni_bin=jni_bin, eval_suites=eval_suites, work_dir=work_dir, tag=m_tag
        )
        run_payloads[m_tag] = {"tag": m_tag, "gguf": str(m_gguf), "preds_by_suite": preds_map}
        m2.atomic_write_json(out_p, run_payloads[m_tag], write_sha256=True)

    import p19_m2_c3_ablation_2x2 as c3
    mx_scores = _score_metricx_dual_mode(eval_suites, run_payloads)
    # COMET only on Ref suites
    ref_suites = {
        k: v for k, v in eval_suites.items()
        if any(str(it.get("gold_translation") or it.get("ref") or it.get("target") or "").strip() for it in v)
    }
    comet_scores = c3._score_comet_all(ref_suites, run_payloads, work_dir)

    def _val_basic(s: str, h: str, tl: str) -> bool:
        return bool(str(h or "").strip()) and not m2.has_degenerate_repetition(h)

    summary_by_model: Dict[str, Dict[str, Any]] = {tag: {} for tag in run_payloads}
    for s_name, s_items in eval_suites.items():
        for tag in run_payloads:
            hyps = run_payloads[tag]["preds_by_suite"][s_name]
            mx = mx_scores[tag][s_name]
            cm = comet_scores.get(tag, {}).get(s_name, [])
            rule_ok = sum(
                1 for it, h in zip(s_items, hyps)
                if p18c.p19_rule_pass(_val_basic, str(it["input_src"]), h, str(it.get("target_lang") or "中文"))
            )
            entry: Dict[str, Any] = {
                "n": len(s_items),
                "metricx_mean": round(float(np.mean(mx)), 4),
                "comet_mean": round(float(np.mean(cm)), 4) if cm else None,
                "p19_rule_pass_rate": round(rule_ok / float(len(s_items)), 4),
            }
            if s_name in ("holdout_160", "p19_glossary_eval_100"):
                gl_res = mtf.score_glossary_track(s_items, hyps, gate_threshold=0.95)
                entry["strict_acc"] = gl_res["strict_rate"]
                entry["lenient_acc"] = gl_res["lenient_rate"]
            if s_name == "p19_floor_probe":
                fl_res = p19c.score_floor_probe(s_items, hyps)
                entry["floor_acc"] = fl_res["accuracy"]
            summary_by_model[tag][s_name] = entry

    # Paired bootstrap comparisons (B=1000, seed=20261218)
    bootstrap_vs_p8: Dict[str, Dict[str, Any]] = {}
    for tier in ("Q8_0", "Q4_K_M", "IQ4_XS"):
        bootstrap_vs_p8[tier] = {}
        for s_name in eval_suites:
            bootstrap_vs_p8[tier][s_name] = p18c.paired_bootstrap_ci(
                mx_scores[f"p19_{tier}"][s_name],
                mx_scores[f"p8_{tier}"][s_name],
                n_resamples=1000,
                seed=20261218,
                higher_is_better=False,
            )

    tier_promotions: Dict[str, Any] = {}
    for tier in ("Q8_0", "Q4_K_M", "IQ4_XS"):
        tier_promotions[tier] = evaluate_tier_promotion(
            tier=tier,
            p19_tier_summary=summary_by_model[f"p19_{tier}"],
            p8_tier_summary=summary_by_model[f"p8_{tier}"],
            p19_bf16_summary=summary_by_model["p19_bf16"],
        )
    promote_main = bool(tier_promotions["Q8_0"]["passed"] and tier_promotions["Q4_K_M"]["passed"])

    iq4_compare = {
        s_name: {
            "p19_IQ4_NL_mx": summary_by_model["p19_IQ4_NL"][s_name]["metricx_mean"],
            "p19_IQ4_XS_mx": summary_by_model["p19_IQ4_XS"][s_name]["metricx_mean"],
            "delta_NL_minus_XS": round(
                summary_by_model["p19_IQ4_NL"][s_name]["metricx_mean"]
                - summary_by_model["p19_IQ4_XS"][s_name]["metricx_mean"],
                4,
            ),
        }
        for s_name in eval_suites
    }

    report = {
        "train_mix_sha256": train_mix_sha,
        "winner_epoch": winner_ep,
        "promote_main": promote_main,
        "tier_promotions": tier_promotions,
        "iq4_nl_vs_iq4_xs": iq4_compare,
        "summary_by_model_and_suite": summary_by_model,
        "paired_bootstrap_p19_vs_p8": bootstrap_vs_p8,
    }
    m2.atomic_write_json(d4_dir / "m3_final_eval_report.json", report, write_sha256=True)
    m2.atomic_write_json(
        d4_dir / "m3_per_item_preds_and_scores.json",
        {"run_payloads": run_payloads, "metricx_scores": mx_scores, "comet_scores": comet_scores},
        write_sha256=True,
    )

    md = [
        "# DKApp P19 M3 终局盲测与四档量化验收报告\n",
        f"- **Winner Epoch**: `{winner_ep}` | **`PROMOTE_MAIN` (`Q8_0 && Q4_K_M`)**: `{promote_main}`",
        f"- **`train_mix_sha256`**: `{train_mix_sha}`\n",
        "## 各档位独立晋级判定",
        "| Tier | Passed | Beats P8 | Quant Loss OK | Domain Gates OK |",
        "|---|---|---|---|---|",
    ]
    for tier in ("Q8_0", "Q4_K_M", "IQ4_XS"):
        tp = tier_promotions[tier]
        md.append(
            f"| `{tier}` | `{tp['passed']}` | `{tp['beats_p8_same_tier']}` | "
            f"`{tp['quant_loss_ok']}` | `{tp['domain_gates_ok']}` |"
        )
    m2.atomic_write_bytes(
        d4_dir / "m3_final_eval_report.md",
        ("\n".join(md) + "\n").encode("utf-8"),
        write_sha256=True,
    )
    print(f"[D4 DONE] PROMOTE_MAIN={promote_main}", flush=True)
    return report


def main(argv: Optional[Sequence[str]] = None) -> int:
    ap = argparse.ArgumentParser(description="P19 M3 Stage D3 & D4: GGUF Export & 8-Model Blind Eval")
    ap.add_argument("--repo-root", default="/content/DKApp")
    ap.add_argument("--p19-dir", default="/content/drive/MyDrive/dkapp_p19_surgical")
    ap.add_argument("--p18-dir", default="/content/drive/MyDrive/dkapp_p18_surgical")
    ap.add_argument("--p82-dir", default="/content/drive/MyDrive/dkapp_p8_2_surgical")
    ap.add_argument("--p8-exports-dir", default="/content/drive/MyDrive/dkapp_p8_2_surgical/exports")
    ap.add_argument("--work-dir", default="/content/p19_work")
    args = ap.parse_args(argv)
    run_stage_d3_d4(args)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
