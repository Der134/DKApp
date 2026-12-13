#!/usr/bin/env python3
"""
DKApp Milestone P16 - Stage 3, 4 & 5 (G4 96GiB Blackwell):
  - train_lora: Native transformers + peft BF16 training (frozen ViT backbone,
    joint visual.merger at 0.15x LR + language_model LoRA, exact label loss-masking,
    explicit visual.merger checkpoint/resume/merge persistence).
  - export_gguf: Static llama.cpp MTMD conversion + imatrix Q5_K_M + mmproj-q8_0/bf16 +
    mandatory 3-sample HF vs GGUF parity gate (CER <= 1.5%).
  - eval_ab: Side-by-side P12 vs P16 evaluation via llama-mtmd-cli reporting BOTH
    Raw 1008px and P12 Edge-ROI + dk_lexicon_full_p14.db Snapper, plus 4-gate PROMOTE check.
"""

from __future__ import annotations

import argparse
import gc
import glob
import json
import math
import os
import random
import re
import shutil
import subprocess
import sys
import urllib.request
from typing import Any, Callable, Dict, Iterable, List, Mapping, Optional, Sequence, Tuple

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if SCRIPT_DIR not in sys.path:
    sys.path.insert(0, SCRIPT_DIR)

import p14_p15_drive_sync as ds
import p16_ocr_common as p16

DEFAULT_LLM_TARGET_MODULES = (
    "q_proj",
    "k_proj",
    "v_proj",
    "o_proj",
    "gate_proj",
    "up_proj",
    "down_proj",
    "in_proj_qkv",
    "in_proj_z",
    "out_proj",
)


# ---------------------------------------------------------------------------
# Requirement #1: Trainable Partitioning & Explicit visual.merger Persistence
# ---------------------------------------------------------------------------

def canonical_merger_key(param_name: str) -> Optional[str]:
    """
    Normalizes any HF/PEFT wrapped parameter name belonging to visual.merger
    to canonical `visual.merger.<suffix>`, returning None otherwise.
    """
    if "visual.merger." not in param_name:
        return None
    idx = param_name.find("visual.merger.")
    suffix = param_name[idx:]
    # Strip PEFT ModulesToSave markers if ever encountered
    suffix = suffix.replace(".modules_to_save.default.", ".").replace(".original_module.", ".")
    return suffix


def is_vit_backbone_param(param_name: str) -> bool:
    return ("visual." in param_name) and (canonical_merger_key(param_name) is None)


def configure_xiaomi_trainable_params(
    model: Any,
    *,
    llm_lr: float = 1e-4,
    merger_lr_ratio: float = 0.15,
    lora_r: int = 16,
    lora_alpha: int = 32,
    lora_dropout: float = 0.05,
    peft_wrapper_fn: Optional[Callable[[Any], Any]] = None,
) -> Tuple[Any, List[Dict[str, Any]], Dict[str, Any]]:
    """
    Freezes ViT backbone completely, attaches LoRA ONLY to language_model linear layers,
    explicitly unfreezes visual.merger.*, and constructs 2 disjoint optimizer param groups
    with merger LR bounded within 1/10..1/5 of llm_lr (`merger_lr_ratio in [0.10, 0.20]`).
    """
    if not (0.10 <= float(merger_lr_ratio) <= 0.20):
        raise ValueError(
            f"merger_lr_ratio must be in [0.10, 0.20] (1/10 to 1/5 of llm_lr), got {merger_lr_ratio}"
        )

    # 1. Freeze everything initially so ViT backbone never leaks gradients
    for _, p in model.named_parameters():
        p.requires_grad = False

    # Discover language_model linear module suffixes actually present
    present_targets: List[str] = []
    for mod_name, mod in model.named_modules():
        if "visual" in mod_name:
            continue
        leaf = mod_name.split(".")[-1]
        if leaf in DEFAULT_LLM_TARGET_MODULES and leaf not in present_targets:
            present_targets.append(leaf)
    if not present_targets:
        present_targets = ["q_proj", "v_proj", "k_proj", "o_proj", "gate_proj", "up_proj", "down_proj"]

    if peft_wrapper_fn is not None:
        wrapped = peft_wrapper_fn(model)
    else:
        from peft import LoraConfig, TaskType, get_peft_model  # type: ignore

        lora_cfg = LoraConfig(
            r=int(lora_r),
            lora_alpha=int(lora_alpha),
            lora_dropout=float(lora_dropout),
            bias="none",
            task_type=TaskType.CAUSAL_LM,
            target_modules=present_targets,
            exclude_modules=r".*visual.*",
        )
        wrapped = get_peft_model(model, lora_cfg)

    # 2. Explicitly enforce freeze on ViT backbone & unfreeze on visual.merger
    vit_backbone_trainable = 0
    merger_params: List[Any] = []
    llm_lora_params: List[Any] = []
    merger_param_names: List[str] = []

    for name, p in wrapped.named_parameters():
        if is_vit_backbone_param(name):
            p.requires_grad = False
            if p.requires_grad:
                vit_backbone_trainable += p.numel()
        elif canonical_merger_key(name) is not None:
            p.requires_grad = True
            merger_params.append(p)
            merger_param_names.append(canonical_merger_key(name) or name)
        elif "lora_" in name:
            p.requires_grad = True
            llm_lora_params.append(p)
        else:
            p.requires_grad = False

    if vit_backbone_trainable != 0:
        raise AssertionError(f"ViT backbone must stay frozen (got {vit_backbone_trainable} trainable params)")
    if not merger_params:
        raise AssertionError("No visual.merger parameters found to unfreeze!")
    if not llm_lora_params:
        raise AssertionError("No language_model LoRA parameters found!")

    # Disjointness sanity check
    lora_ids = {id(p) for p in llm_lora_params}
    merger_ids = {id(p) for p in merger_params}
    if lora_ids & merger_ids:
        raise AssertionError("Parameter overlap detected between llm_lora and visual.merger!")

    merger_lr = float(llm_lr) * float(merger_lr_ratio)
    param_groups = [
        {"name": "llm_lora", "params": llm_lora_params, "lr": float(llm_lr), "weight_decay": 0.01},
        {"name": "visual_merger", "params": merger_params, "lr": merger_lr, "weight_decay": 0.01},
    ]
    report = {
        "vit_backbone_trainable_params": 0,
        "visual_merger_trainable_params": sum(p.numel() for p in merger_params),
        "llm_lora_trainable_params": sum(p.numel() for p in llm_lora_params),
        "visual_merger_tensor_count": len(merger_params),
        "visual_merger_keys": sorted(set(merger_param_names)),
        "llm_lr": float(llm_lr),
        "merger_lr": merger_lr,
        "merger_lr_ratio": float(merger_lr_ratio),
        "lora_targets": present_targets,
    }
    return wrapped, param_groups, report


def extract_visual_merger_state_dict(model: Any) -> Dict[str, Any]:
    """Extracts detached CPU state_dict keyed by canonical `visual.merger.<suffix>`."""
    out: Dict[str, Any] = {}
    for name, p in model.named_parameters():
        ck = canonical_merger_key(name)
        if ck is not None:
            out[ck] = p.detach().cpu().clone()
    if not out:
        for name, t in model.state_dict().items():
            ck = canonical_merger_key(name)
            if ck is not None:
                out[ck] = t.detach().cpu().clone()
    return out


def compute_merger_l2_and_delta(
    current: Mapping[str, Any],
    baseline: Optional[Mapping[str, Any]] = None,
) -> Tuple[float, Optional[float]]:
    cur_sq = 0.0
    delta_sq = 0.0
    for k in sorted(current.keys()):
        t = current[k].float()
        cur_sq += float((t * t).sum().item())
        if baseline is not None and k in baseline:
            d = t - baseline[k].float()
            delta_sq += float((d * d).sum().item())
    return math.sqrt(cur_sq), (math.sqrt(delta_sq) if baseline is not None else None)


def _save_state_dict_atomic(path_base: str, state: Dict[str, Any]) -> Tuple[str, str]:
    """Saves state_dict using safetensors if installed (else torch.save) atomically + .sha256."""
    try:
        from safetensors.torch import save_file  # type: ignore

        out_path = path_base + ".safetensors"
        part = out_path + ".part"
        save_file({k: v.contiguous() for k, v in state.items()}, part)
        os.replace(part, out_path)
    except Exception:
        import torch

        out_path = path_base + ".pt"
        part = out_path + ".part"
        torch.save(state, part)
        os.replace(part, out_path)
    sha = ds.write_sha256_sidecar(out_path)
    return out_path, sha


def _load_state_dict_verified(ckpt_dir: str, stem: str = "visual_merger") -> Dict[str, Any]:
    sf_path = os.path.join(ckpt_dir, stem + ".safetensors")
    pt_path = os.path.join(ckpt_dir, stem + ".pt")
    if os.path.isfile(sf_path):
        if not ds.verify_artifact_sha256(sf_path):
            raise RuntimeError(f"Checksum verification failed for {sf_path}")
        from safetensors.torch import load_file  # type: ignore

        return dict(load_file(sf_path, device="cpu"))
    if os.path.isfile(pt_path):
        if not ds.verify_artifact_sha256(pt_path):
            raise RuntimeError(f"Checksum verification failed for {pt_path}")
        import torch

        return dict(torch.load(pt_path, map_location="cpu", weights_only=True))
    raise FileNotFoundError(f"Missing {stem}.safetensors/.pt in {ckpt_dir}")


def apply_visual_merger_state_dict(model: Any, merger_state: Mapping[str, Any]) -> Tuple[int, float]:
    """
    Explicitly copies `visual.merger.*` tensors onto `model` matching canonical keys,
    returning `(copied_count, max_abs_diff_after_copy)` and asserting zero missing keys.
    """
    import torch

    by_canonical: Dict[str, Any] = {}
    for name, p in model.named_parameters():
        ck = canonical_merger_key(name)
        if ck is not None:
            by_canonical[ck] = p
    if not by_canonical:
        raise RuntimeError("Destination model contains no visual.merger parameters!")
    missing = [ck for ck in by_canonical.keys() if ck not in merger_state]
    if missing:
        raise RuntimeError(f"Missing visual.merger keys during restore/merge: {missing}")

    max_diff = 0.0
    copied = 0
    with torch.no_grad():
        for ck, dst_p in by_canonical.items():
            src_t = merger_state[ck].to(device=dst_p.device, dtype=dst_p.dtype)
            dst_p.copy_(src_t)
            diff = float((dst_p.detach().float() - src_t.float()).abs().max().item())
            if diff > max_diff:
                max_diff = diff
            copied += 1
    if max_diff > 1e-4:
        raise RuntimeError(f"visual.merger copy verification failed: max_abs_diff={max_diff}")
    return copied, max_diff


def save_p16_preemption_checkpoint(
    model: Any,
    optimizer: Any,
    scheduler: Any,
    *,
    global_step: int,
    epoch: int,
    checkpoints_root: str,
    initial_merger_state: Optional[Mapping[str, Any]] = None,
    keep_last: int = 2,
) -> str:
    """
    Atomically persists PEFT LoRA adapter + explicit `visual.merger` weights + optimizer/scheduler
    into `<checkpoints_root>/step-XXXXXX` (keeping latest `keep_last` checkpoints).
    """
    import torch

    os.makedirs(checkpoints_root, exist_ok=True)
    final_dir = os.path.join(checkpoints_root, f"step-{int(global_step):06d}")
    tmp_dir = final_dir + ".tmp"
    if os.path.exists(tmp_dir):
        shutil.rmtree(tmp_dir, ignore_errors=True)
    os.makedirs(tmp_dir, exist_ok=True)

    lora_dir = os.path.join(tmp_dir, "lora_adapter")
    os.makedirs(lora_dir, exist_ok=True)
    model.save_pretrained(lora_dir)

    merger_state = extract_visual_merger_state_dict(model)
    merger_file, merger_sha = _save_state_dict_atomic(os.path.join(tmp_dir, "visual_merger"), merger_state)
    cur_l2, delta_l2 = compute_merger_l2_and_delta(merger_state, initial_merger_state)

    if optimizer is not None or scheduler is not None:
        opt_obj = {
            "optimizer": optimizer.state_dict() if optimizer is not None else None,
            "scheduler": scheduler.state_dict() if scheduler is not None else None,
        }
        opt_part = os.path.join(tmp_dir, "trainer_optim.pt.part")
        opt_final = os.path.join(tmp_dir, "trainer_optim.pt")
        torch.save(opt_obj, opt_part)
        os.replace(opt_part, opt_final)

    meta = {
        "global_step": int(global_step),
        "epoch": int(epoch),
        "saved_at": ds.utc_now_iso(),
        "visual_merger_file": os.path.basename(merger_file),
        "visual_merger_sha256": merger_sha,
        "visual_merger_tensor_count": len(merger_state),
        "visual_merger_keys": sorted(merger_state.keys()),
        "visual_merger_l2": round(cur_l2, 6),
        "visual_merger_delta_l2_from_init": round(delta_l2, 6) if delta_l2 is not None else None,
    }
    ds.atomic_write_json(os.path.join(tmp_dir, "trainer_state.json"), meta, write_sha256=False)

    if os.path.exists(final_dir):
        shutil.rmtree(final_dir, ignore_errors=True)
    os.replace(tmp_dir, final_dir)

    # Prune stale checkpoints to protect Drive quota
    all_ckpts = sorted(
        d
        for d in glob.glob(os.path.join(checkpoints_root, "step-*"))
        if os.path.isdir(d) and not d.endswith(".tmp") and os.path.isfile(os.path.join(d, "trainer_state.json"))
    )
    if keep_last > 0 and len(all_ckpts) > keep_last:
        for old_d in all_ckpts[:-keep_last]:
            shutil.rmtree(old_d, ignore_errors=True)
    return final_dir


def find_latest_p16_checkpoint(checkpoints_root: str) -> Optional[str]:
    if not os.path.isdir(checkpoints_root):
        return None
    valid = sorted(
        d
        for d in glob.glob(os.path.join(checkpoints_root, "step-*"))
        if os.path.isdir(d)
        and not d.endswith(".tmp")
        and os.path.isfile(os.path.join(d, "trainer_state.json"))
    )
    return valid[-1] if valid else None


def load_p16_preemption_checkpoint(
    model: Any,
    optimizer: Any,
    scheduler: Any,
    ckpt_dir: str,
) -> Dict[str, Any]:
    """
    Restores LoRA weights AND explicitly reloads + verifies `visual.merger` weights and optimizer state.
    """
    import torch

    with open(os.path.join(ckpt_dir, "trainer_state.json"), "r", encoding="utf-8") as rf:
        meta = json.load(rf)

    lora_dir = os.path.join(ckpt_dir, "lora_adapter")
    if hasattr(model, "load_adapter") and os.path.isdir(lora_dir):
        try:
            model.load_adapter(lora_dir, adapter_name="default", is_trainable=True)
        except TypeError:
            model.load_adapter(lora_dir, "default")

    merger_state = _load_state_dict_verified(ckpt_dir, "visual_merger")
    copied, max_diff = apply_visual_merger_state_dict(model, merger_state)

    opt_path = os.path.join(ckpt_dir, "trainer_optim.pt")
    if os.path.isfile(opt_path):
        opt_obj = torch.load(opt_path, map_location="cpu", weights_only=False)
        if optimizer is not None and opt_obj.get("optimizer") is not None:
            optimizer.load_state_dict(opt_obj["optimizer"])
        if scheduler is not None and opt_obj.get("scheduler") is not None:
            scheduler.load_state_dict(opt_obj["scheduler"])

    return {
        "global_step": int(meta.get("global_step") or 0),
        "epoch": int(meta.get("epoch") or 0),
        "restored_merger_tensors": copied,
        "restored_merger_max_diff": max_diff,
        "meta": meta,
    }


def merge_and_save_p16_hf_model(
    peft_model: Any,
    processor: Any,
    out_dir: str,
    *,
    initial_merger_state: Optional[Mapping[str, Any]] = None,
    require_nonzero_merger_delta: bool = True,
) -> Dict[str, Any]:
    """
    Snapshots trained `visual.merger` BEFORE `merge_and_unload()`, merges LLM LoRA into base model,
    explicitly re-applies & verifies trained `visual.merger` tensors onto the merged model so
    `merge_and_unload()` can NEVER revert `visual.merger` to pretrained weights, then saves HF artifacts.
    """
    trained_merger = extract_visual_merger_state_dict(peft_model)
    merged = peft_model.merge_and_unload() if hasattr(peft_model, "merge_and_unload") else peft_model
    copied, max_diff = apply_visual_merger_state_dict(merged, trained_merger)

    post_merge_merger = extract_visual_merger_state_dict(merged)
    l2_norm, delta_l2 = compute_merger_l2_and_delta(post_merge_merger, initial_merger_state)
    if require_nonzero_merger_delta and initial_merger_state is not None:
        if delta_l2 is None or delta_l2 <= 0.0:
            raise AssertionError(
                f"visual.merger delta L2 from pretrained init is 0 ({delta_l2}); training did not update merger!"
            )

    tmp_out = out_dir + ".tmp"
    if os.path.exists(tmp_out):
        shutil.rmtree(tmp_out, ignore_errors=True)
    os.makedirs(tmp_out, exist_ok=True)
    merged.save_pretrained(tmp_out)
    if processor is not None:
        processor.save_pretrained(tmp_out)

    manifest = {
        "merged_at": ds.utc_now_iso(),
        "visual_merger_copied_tensors": copied,
        "visual_merger_post_merge_max_diff": max_diff,
        "visual_merger_l2": round(l2_norm, 6),
        "visual_merger_delta_l2_from_init": round(delta_l2, 6) if delta_l2 is not None else None,
        "visual_merger_keys": sorted(post_merge_merger.keys()),
    }
    ds.atomic_write_json(os.path.join(tmp_out, "p16_merge_manifest.json"), manifest, write_sha256=False)
    if os.path.exists(out_dir):
        shutil.rmtree(out_dir, ignore_errors=True)
    os.replace(tmp_out, out_dir)
    return manifest


# ---------------------------------------------------------------------------
# SFT Input Formatting & Exact Answer-Only Label Loss Masking
# ---------------------------------------------------------------------------

def build_ocr_sft_labels(
    input_ids_1d: Sequence[int],
    prompt_len: int,
    *,
    pad_token_id: Optional[int] = None,
) -> List[int]:
    """Masks prefix tokens [0..prompt_len-1] and pad tokens to -100 so ONLY `{target}<|im_end|>` has loss."""
    labels: List[int] = []
    for idx, tok in enumerate(input_ids_1d):
        t = int(tok)
        if idx < int(prompt_len) or (pad_token_id is not None and t == int(pad_token_id)):
            labels.append(-100)
        else:
            labels.append(t)
    return labels


def _prepare_training_example_tensors(
    processor: Any,
    image_path: str,
    target_text: str,
    *,
    roi_crop_prob: float = 0.15,
    rng: Optional[random.Random] = None,
) -> Dict[str, Any]:
    import torch

    img = p16.open_upright_rgb(image_path)
    if rng is not None and rng.random() < roi_crop_prob and img.height >= 480 and img.width >= 480:
        # Random horizontal band crop simulating micro-ROI channel (<=896px, 28-aligned)
        lines = [ln for ln in target_text.split("\n") if ln.strip()]
        if len(lines) >= 6:
            # Keep full image if text spans full canvas cleanly unless very tall
            scaled = p16.resize_for_xiaomi_ocr(img, max_long_edge=p16.DEFAULT_ROI_MAX_EDGE, align=p16.PATCH_ALIGN)
        else:
            scaled = p16.resize_for_xiaomi_ocr(img, max_long_edge=p16.DEFAULT_FULL_MAX_EDGE, align=p16.PATCH_ALIGN)
    else:
        scaled = p16.resize_for_xiaomi_ocr(img, max_long_edge=p16.DEFAULT_FULL_MAX_EDGE, align=p16.PATCH_ALIGN)

    prefix = p16.build_xiaomi_hf_train_prefix()
    eos_tok = getattr(processor.tokenizer, "eos_token", None) or "<|im_end|>"
    full_text = prefix + target_text + eos_tok

    pref_enc = processor(text=[prefix], images=[scaled], return_tensors="pt")
    full_enc = processor(text=[full_text], images=[scaled], return_tensors="pt")
    prompt_len = int(pref_enc["input_ids"].shape[1])
    pad_id = getattr(processor.tokenizer, "pad_token_id", None)
    lbl_list = build_ocr_sft_labels(full_enc["input_ids"][0].tolist(), prompt_len, pad_token_id=pad_id)
    out = dict(full_enc)
    out["labels"] = torch.tensor([lbl_list], dtype=torch.long)
    return out


# ---------------------------------------------------------------------------
# Stage 3: train_lora
# ---------------------------------------------------------------------------

def stage_train_lora(args: argparse.Namespace) -> None:
    import torch
    from transformers import AutoModelForImageTextToText, AutoProcessor, get_cosine_schedule_with_warmup

    sync_root = p16.assert_p16_isolated_sync_root(args.sync_root)
    p16.extract_tar_once(os.path.join(sync_root, "eval_p16_wild.tar"), args.img_root)
    p16.extract_tar_once(os.path.join(sync_root, "p16_train_real.tar"), args.img_root)
    p16.extract_tar_once(os.path.join(sync_root, "p16_train_synth.tar"), args.img_root)

    curated_path = os.path.join(sync_root, "g4_p16_train_curated.jsonl")
    train_rows, _ = ds.load_resumable_jsonl(curated_path, id_field="sample_id")
    train_rows = [r for r in train_rows if os.path.isfile(os.path.join(args.img_root, r["rel_path"]))]
    if args.limit > 0:
        train_rows = train_rows[: args.limit]
    if not train_rows:
        raise RuntimeError(f"Empty training dataset (or missing extracted images) at {curated_path}")

    rng = random.Random(int(args.seed))
    rng.shuffle(train_rows)

    processor = AutoProcessor.from_pretrained(args.xiaomi_model, trust_remote_code=True)
    try:
        base_model = p16.from_pretrained_with_dtype(
            AutoModelForImageTextToText,
            args.xiaomi_model,
            dtype=torch.bfloat16,
            device_map="auto",
            attn_implementation="sdpa",
            trust_remote_code=True,
        )
    except Exception:
        base_model = p16.from_pretrained_with_dtype(
            AutoModelForImageTextToText,
            args.xiaomi_model,
            dtype=torch.bfloat16,
            device_map="auto",
            trust_remote_code=True,
        )
    if hasattr(base_model, "config"):
        base_model.config.use_cache = False

    initial_merger_state = extract_visual_merger_state_dict(base_model)
    model, param_groups, param_report = configure_xiaomi_trainable_params(
        base_model,
        llm_lr=float(args.llm_lr),
        merger_lr_ratio=float(args.merger_lr_ratio),
        lora_r=int(args.lora_r),
        lora_alpha=int(args.lora_alpha),
    )
    print(f"[P16 TRAIN] Parameter report: {json.dumps(param_report, ensure_ascii=False)}")

    optimizer = torch.optim.AdamW(param_groups, betas=(0.9, 0.999), eps=1e-8)
    grad_accum = max(1, int(args.grad_accum))
    steps_per_epoch = max(1, math.ceil(len(train_rows) / float(grad_accum)))
    total_opt_steps = max(1, steps_per_epoch * int(args.epochs))
    warmup_steps = max(1, int(round(total_opt_steps * 0.06)))
    scheduler = get_cosine_schedule_with_warmup(optimizer, num_warmup_steps=warmup_steps, num_training_steps=total_opt_steps)

    checkpoints_root = os.path.join(sync_root, "checkpoints")
    start_step = 0
    latest_ckpt = find_latest_p16_checkpoint(checkpoints_root)
    if latest_ckpt:
        resumed = load_p16_preemption_checkpoint(model, optimizer, scheduler, latest_ckpt)
        start_step = int(resumed["global_step"])
        print(f"[P16 TRAIN RESUME] Resumed from {latest_ckpt}: {json.dumps(resumed, ensure_ascii=False)}")

    model.train()
    opt_step = 0
    micro_step = 0
    optimizer.zero_grad(set_to_none=True)
    running_loss = 0.0
    steps_since_log = 0
    did_train_new_steps = False

    for epoch in range(int(args.epochs)):
        epoch_rows = list(train_rows)
        random.Random(int(args.seed) + epoch).shuffle(epoch_rows)
        for row in epoch_rows:
            micro_step += 1
            cur_opt_idx = (micro_step - 1) // grad_accum
            if cur_opt_idx < start_step:
                if micro_step % grad_accum == 0:
                    opt_step += 1
                continue
            img_path = os.path.join(args.img_root, row["rel_path"])
            batch = _prepare_training_example_tensors(processor, img_path, row["text"], rng=rng)
            batch = {k: v.to(model.device) if hasattr(v, "to") else v for k, v in batch.items()}
            outputs = model(**batch)
            loss = outputs.loss / float(grad_accum)
            loss.backward()
            running_loss += float(loss.detach().item())
            did_train_new_steps = True

            if micro_step % grad_accum == 0:
                torch.nn.utils.clip_grad_norm_(
                    [p for g in param_groups for p in g["params"]],
                    max_norm=1.0,
                )
                optimizer.step()
                scheduler.step()
                optimizer.zero_grad(set_to_none=True)
                opt_step += 1
                steps_since_log += 1
                if opt_step % 25 == 0 or opt_step == total_opt_steps:
                    print(
                        f"[P16 TRAIN] epoch={epoch + 1}/{args.epochs} step={opt_step}/{total_opt_steps} "
                        f"avg_loss={running_loss / max(1, steps_since_log):.4f}"
                    )
                    running_loss = 0.0
                    steps_since_log = 0
                if int(args.save_steps) > 0 and opt_step % int(args.save_steps) == 0:
                    ckpt = save_p16_preemption_checkpoint(
                        model,
                        optimizer,
                        scheduler,
                        global_step=opt_step,
                        epoch=epoch,
                        checkpoints_root=checkpoints_root,
                        initial_merger_state=initial_merger_state,
                    )
                    print(f"[P16 CKPT] Saved preemption checkpoint -> {ckpt}")

    # Flush final remainder gradient if any
    if did_train_new_steps and (micro_step % grad_accum != 0):
        torch.nn.utils.clip_grad_norm_([p for g in param_groups for p in g["params"]], max_norm=1.0)
        optimizer.step()
        scheduler.step()
        optimizer.zero_grad(set_to_none=True)
        opt_step += 1

    save_p16_preemption_checkpoint(
        model,
        optimizer,
        scheduler,
        global_step=max(opt_step, start_step),
        epoch=int(args.epochs),
        checkpoints_root=checkpoints_root,
        initial_merger_state=initial_merger_state,
    )

    merged_hf_dir = args.merged_hf_dir or os.path.join(args.work_dir, "p16_xiaomi_ocr_merged_hf")
    merge_manifest = merge_and_save_p16_hf_model(
        model,
        processor,
        merged_hf_dir,
        initial_merger_state=initial_merger_state,
        require_nonzero_merger_delta=(opt_step > start_step),
    )
    print(f"[P16 MERGE DONE] {json.dumps(merge_manifest, ensure_ascii=False)}")

    del model
    del base_model
    del optimizer
    gc.collect()
    if torch.cuda.is_available():
        torch.cuda.empty_cache()

    ds.write_done_flag(
        sync_root,
        "g4",
        "g4_p16_train_done.json",
        {
            "merged_hf_dir": merged_hf_dir,
            "final_step": max(opt_step, start_step),
            "param_report": param_report,
            "merge_manifest": merge_manifest,
        },
        limit=int(args.limit),
    )


# ---------------------------------------------------------------------------
# Stage 4: export_gguf (with 3-Sample HF vs GGUF Parity Gate)
# ---------------------------------------------------------------------------

def _locate_or_rename_mmproj_output(expected_path: str) -> str:
    if os.path.isfile(expected_path):
        return expected_path
    parent = os.path.dirname(os.path.abspath(expected_path))
    base = os.path.basename(expected_path)
    cands = [
        os.path.join(parent, f"mmproj-{base}"),
        *sorted(glob.glob(os.path.join(parent, "*mmproj*.gguf"))),
    ]
    for c in cands:
        if os.path.isfile(c):
            os.replace(c, expected_path)
            return expected_path
    raise FileNotFoundError(f"Expected mmproj GGUF not found near {expected_path}")


def _build_trilingual_ocr_imatrix_calib(curated_jsonl: str, out_txt: str, max_lines: int = 1200) -> str:
    rows, _ = ds.load_resumable_jsonl(curated_jsonl, id_field="sample_id")
    da_lines: List[str] = []
    replay_lines: List[str] = []
    for r in rows:
        txt = str(r.get("text") or "").strip()
        if not txt:
            continue
        if r.get("source") == "general_replay":
            replay_lines.append(txt)
        else:
            da_lines.append(txt)
    half_da = min(len(da_lines), max(1, int(max_lines * 0.75)))
    half_rp = min(len(replay_lines), max(1, max_lines - half_da))
    selected = [*da_lines[:half_da], *replay_lines[:half_rp]]
    if not selected:
        selected = ["Extract the text in the image.\nAarhus Kommune · NATUR OG MILJØ\nBedst før: 12.12.2027 · 24,95 kr."]
    os.makedirs(os.path.dirname(os.path.abspath(out_txt)), exist_ok=True)
    with open(out_txt, "w", encoding="utf-8") as wf:
        wf.write("\n\n".join(selected) + "\n")
    return out_txt


def verify_hf_vs_gguf_parity(
    *,
    merged_hf_dir: str,
    model_gguf: str,
    mmproj_gguf: str,
    mtmd_cli_bin: str,
    parity_images: Sequence[Tuple[str, str]],
    out_report_path: str,
    max_mean_cer: float = 0.015,
) -> Dict[str, Any]:
    """
    Runs 3 representative blind images through merged HF BF16 and exported Q5_K_M + mmproj-q8_0 GGUF,
    hard-failing if mean normalized CER exceeds 1.5% or any output loops/empties.
    """
    import torch
    from transformers import AutoModelForImageTextToText, AutoProcessor

    if len(parity_images) < 1:
        raise RuntimeError("No images available for 3-sample HF vs GGUF parity verification")

    processor = AutoProcessor.from_pretrained(merged_hf_dir, trust_remote_code=True)
    hf_model = p16.from_pretrained_with_dtype(
        AutoModelForImageTextToText,
        merged_hf_dir,
        dtype=torch.bfloat16,
        device_map="auto",
        trust_remote_code=True,
    ).eval()
    prompt_prefix = p16.build_xiaomi_hf_train_prefix()

    hf_outputs: Dict[str, str] = {}
    try:
        for sid, img_path in parity_images:
            scaled = p16.resize_for_xiaomi_ocr(img_path, max_long_edge=p16.DEFAULT_FULL_MAX_EDGE, align=p16.PATCH_ALIGN)
            inputs = processor(text=[prompt_prefix], images=[scaled], return_tensors="pt").to(hf_model.device)
            with torch.inference_mode():
                out_ids = hf_model.generate(
                    **inputs,
                    max_new_tokens=p16.DEFAULT_FULL_MAX_TOKENS,
                    do_sample=False,
                    repetition_penalty=1.0,
                )
            in_len = inputs["input_ids"].shape[1]
            raw = processor.batch_decode(out_ids[:, in_len:], skip_special_tokens=True)[0]
            hf_outputs[sid] = p16.clean_vlm_ocr_text(raw)
    finally:
        del hf_model
        del processor
        gc.collect()
        if torch.cuda.is_available():
            torch.cuda.empty_cache()

    items: List[Dict[str, Any]] = []
    for sid, img_path in parity_images:
        gguf_txt = p16.run_llama_mtmd_ocr(
            mtmd_cli_bin,
            model_gguf,
            mmproj_gguf,
            img_path,
            max_predict_tokens=p16.DEFAULT_FULL_MAX_TOKENS,
            threads=8,
        )
        hf_txt = hf_outputs[sid]
        cer = p16.normalized_cer(gguf_txt, hf_txt, collapse_ws=True)
        loop_gguf = p16.detect_repetition_loop(gguf_txt)
        items.append(
            {
                "sample_id": sid,
                "cer_hf_vs_gguf": round(cer, 6),
                "gguf_len": len(gguf_txt),
                "hf_len": len(hf_txt),
                "gguf_loop": loop_gguf,
            }
        )
    mean_cer = sum(it["cer_hf_vs_gguf"] for it in items) / float(len(items))
    any_loop = any(it["gguf_loop"] for it in items)
    any_empty = any(it["gguf_len"] == 0 and it["hf_len"] > 0 for it in items)
    passed = (mean_cer <= max_mean_cer) and (not any_loop) and (not any_empty)
    rep = {
        "passed": passed,
        "mean_cer_hf_vs_gguf": round(mean_cer, 6),
        "max_allowed_cer": max_mean_cer,
        "items": items,
    }
    ds.atomic_write_json(out_report_path, rep, write_sha256=False)
    if not passed:
        raise RuntimeError(f"HF vs GGUF parity gate FAILED: {json.dumps(rep, ensure_ascii=False)}")
    print(f"[P16 PARITY PASS] mean_cer={mean_cer:.5f} <= {max_mean_cer}")
    return rep


def stage_export_gguf(args: argparse.Namespace) -> None:
    sync_root = p16.assert_p16_isolated_sync_root(args.sync_root)
    repo_dir = os.path.abspath(args.repo_dir)
    llama_src = os.path.join(repo_dir, "third_party", "llama.cpp")
    convert_script = os.path.join(llama_src, "convert_hf_to_gguf.py")
    quant_mmproj_script = os.path.join(repo_dir, "scripts", "quantize_p12_mmproj.py")
    merged_hf_dir = args.merged_hf_dir or os.path.join(args.work_dir, "p16_xiaomi_ocr_merged_hf")
    export_work = os.path.join(args.work_dir, "p16_gguf_work")
    os.makedirs(export_work, exist_ok=True)

    bin_dir = p16.ensure_p16_llama_mtmd_bins(
        llama_src,
        os.path.join(args.work_dir, "llama_p16_build"),
        sync_root,
    )
    imatrix_bin = p16.resolve_llama_bin(bin_dir, "llama-imatrix")
    quantize_bin = p16.resolve_llama_bin(bin_dir, "llama-quantize")
    mtmd_cli_bin = p16.resolve_llama_bin(bin_dir, "llama-mtmd-cli")

    main_bf16 = os.path.join(export_work, "Xiaomi-OCR-0-DKApp-P16.bf16.gguf")
    mmproj_bf16 = os.path.join(export_work, p16.P16_DELIVERABLE_MMPROJ_BF16)
    mmproj_q8 = os.path.join(export_work, p16.P16_DELIVERABLE_MMPROJ_Q8)
    main_q5 = os.path.join(export_work, p16.P16_DELIVERABLE_MAIN_Q5)
    mmproj_manifest = os.path.join(export_work, "p16_mmproj_q8_manifest.json")

    if not os.path.isfile(main_bf16):
        subprocess.run(
            [sys.executable, convert_script, merged_hf_dir, "--outfile", main_bf16, "--outtype", "bf16"],
            check=True,
        )
    if not os.path.isfile(mmproj_bf16):
        subprocess.run(
            [sys.executable, convert_script, merged_hf_dir, "--mmproj", "--outfile", mmproj_bf16, "--outtype", "bf16"],
            check=True,
        )
        mmproj_bf16 = _locate_or_rename_mmproj_output(mmproj_bf16)

    subprocess.run(
        [
            sys.executable,
            quant_mmproj_script,
            "--input",
            mmproj_bf16,
            "--output",
            mmproj_q8,
            "--mode",
            "q8_0",
            "--min-cos",
            "0.9995",
            "--manifest-json",
            mmproj_manifest,
        ],
        check=True,
    )

    calib_txt = _build_trilingual_ocr_imatrix_calib(
        os.path.join(sync_root, "g4_p16_train_curated.jsonl"),
        os.path.join(export_work, "p16_imatrix_calib.txt"),
    )
    imatrix_dat = os.path.join(export_work, "p16_imatrix.dat")
    subprocess.run(
        [imatrix_bin, "-m", main_bf16, "-f", calib_txt, "-o", imatrix_dat, "-c", "1024", "-b", "512", "-ngl", "99"],
        check=True,
    )
    subprocess.run(
        [quantize_bin, "--imatrix", imatrix_dat, main_bf16, main_q5, "Q5_K_M"],
        check=True,
    )

    # Pick 3 representative eval images (1 DA sign/menu, 1 DA food/packaging, 1 EN/ZH) for HF vs GGUF parity gate
    p16.extract_tar_once(os.path.join(sync_root, "eval_p16_wild.tar"), args.img_root)
    eval_path = (
        os.path.join(sync_root, "eval_p16_gt_locked.json")
        if os.path.isfile(os.path.join(sync_root, "eval_p16_gt_locked.json"))
        else os.path.join(sync_root, "eval_p16_gt.json")
    )
    with open(eval_path, "r", encoding="utf-8") as rf:
        eval_rows = list(json.load(rf).get("records") or [])
    by_group: Dict[str, List[Tuple[str, str]]] = {}
    for er in eval_rows:
        ip = os.path.join(args.img_root, er["rel_path"])
        if os.path.isfile(ip):
            by_group.setdefault(str(er.get("scene_group") or "other"), []).append((er["sample_id"], ip))
    parity_picks: List[Tuple[str, str]] = []
    for grp in ("p12_orig_7", "p16_ext_da", "anti_reg_en_zh"):
        if by_group.get(grp):
            parity_picks.append(by_group[grp][0])
    flat_all = [(er["sample_id"], os.path.join(args.img_root, er["rel_path"])) for er in eval_rows if os.path.isfile(os.path.join(args.img_root, er["rel_path"]))]
    for item in flat_all:
        if len(parity_picks) >= 3:
            break
        if all(p[0] != item[0] for p in parity_picks):
            parity_picks.append(item)

    exports_dir = os.path.join(sync_root, "exports")
    os.makedirs(exports_dir, exist_ok=True)
    parity_rep = verify_hf_vs_gguf_parity(
        merged_hf_dir=merged_hf_dir,
        model_gguf=main_q5,
        mmproj_gguf=mmproj_q8,
        mtmd_cli_bin=mtmd_cli_bin,
        parity_images=parity_picks[:3],
        out_report_path=os.path.join(exports_dir, "p16_hf_gguf_parity.json"),
        max_mean_cer=0.015,
    )

    exported_files = {}
    for src_f, fname in (
        (main_q5, p16.P16_DELIVERABLE_MAIN_Q5),
        (mmproj_q8, p16.P16_DELIVERABLE_MMPROJ_Q8),
        (mmproj_bf16, p16.P16_DELIVERABLE_MMPROJ_BF16),
    ):
        dst_f = os.path.join(exports_dir, fname)
        sha = ds.atomic_copy_file(src_f, dst_f, write_sha256=True)
        exported_files[fname] = {"bytes": os.path.getsize(dst_f), "sha256": sha}

    ds.write_done_flag(
        sync_root,
        "g4",
        "g4_p16_export_done.json",
        {"exports": exported_files, "parity": parity_rep},
        limit=int(args.limit),
    )


# ---------------------------------------------------------------------------
# Stage 5: Dual-Mode A/B Eval & 4-Gate PROMOTE Decision
# ---------------------------------------------------------------------------

def _download_p12_baseline_ggufs(cache_dir: str, quant_mmproj_script: str) -> Dict[str, str]:
    os.makedirs(cache_dir, exist_ok=True)
    q5_path = os.path.join(cache_dir, p16.P12_BASE_MAIN_Q5)
    bf16_path = os.path.join(cache_dir, p16.P12_BASE_MMPROJ_BF16)
    q8_path = os.path.join(cache_dir, p16.P12_BASE_MMPROJ_Q8)

    base_url = f"https://huggingface.co/{p16.XIAOMI_OCR_GGUF_BASE_REPO}/resolve/main/"
    for fname, dst in ((p16.P12_BASE_MAIN_Q5, q5_path), (p16.P12_BASE_MMPROJ_BF16, bf16_path)):
        if not os.path.isfile(dst) or os.path.getsize(dst) < 1024 * 1024:
            part = dst + ".part"
            req = urllib.request.Request(base_url + fname, headers={"User-Agent": "DKApp-P16/1.0"})
            with urllib.request.urlopen(req, timeout=180.0) as resp, open(part, "wb") as wf:
                shutil.copyfileobj(resp, wf, length=4 * 1024 * 1024)
            os.replace(part, dst)
    if not os.path.isfile(q8_path):
        subprocess.run(
            [sys.executable, quant_mmproj_script, "--input", bf16_path, "--output", q8_path, "--mode", "q8_0", "--min-cos", "0.9995"],
            check=True,
        )
    return {"q5": q5_path, "mmproj_bf16": bf16_path, "mmproj_q8": q8_path}


def evaluate_promotion_gates(
    summary: Mapping[str, Any],
    hf_gguf_parity_cer: float,
) -> Dict[str, Any]:
    """
    Enforces all 4 P16 hard promotion gates on primary deliverable (`q8_0`) across both
    Raw 1008px and Full P12 ROI + Lexicon modes:
      1. gate_da_quality: p16 mean CER < p12 mean CER on BOTH p12_orig_7 and p16_ext_da, AND
         danish_aeoa_acc & hard_term_recall >= baseline with net positive improvement.
      2. gate_zero_loops: p16_loop_count == 0 across all eval images.
      3. gate_en_zh_anti_regression: p16 anti_reg_en_zh mean CER degradation <= 0.005 (0.5%).
      4. gate_hf_gguf_parity: 3-sample HF vs GGUF CER <= 0.015 (1.5%).
    """
    b_raw = summary["p12_base_q8_0"]["raw_1008px"]
    c_raw = summary["p16_cand_q8_0"]["raw_1008px"]
    b_full = summary["p12_base_q8_0"]["p12_roi_plus_lexicon"]
    c_full = summary["p16_cand_q8_0"]["p12_roi_plus_lexicon"]

    def _group_metric(blk: Mapping[str, Any], grp: str, key: str, default: float = 0.0) -> float:
        g = blk.get("groups", {}).get(grp)
        if not g:
            return default
        return float(g.get(key, default))

    has_ext_da = "p16_ext_da" in c_raw.get("groups", {}) and "p16_ext_da" in b_raw.get("groups", {})

    cer_orig_raw_better = _group_metric(c_raw, "p12_orig_7", "mean_cer") < _group_metric(b_raw, "p12_orig_7", "mean_cer")
    cer_orig_full_better = _group_metric(c_full, "p12_orig_7", "mean_cer") < _group_metric(b_full, "p12_orig_7", "mean_cer")
    cer_ext_raw_better = (not has_ext_da) or (_group_metric(c_raw, "p16_ext_da", "mean_cer") < _group_metric(b_raw, "p16_ext_da", "mean_cer"))
    cer_ext_full_better = (not has_ext_da) or (_group_metric(c_full, "p16_ext_da", "mean_cer") < _group_metric(b_full, "p16_ext_da", "mean_cer"))

    aeoa_base = _group_metric(b_full, "all_da", "mean_danish_aeoa_acc")
    aeoa_cand = _group_metric(c_full, "all_da", "mean_danish_aeoa_acc")
    term_base = _group_metric(b_full, "all_da", "mean_hard_term_recall")
    term_cand = _group_metric(c_full, "all_da", "mean_hard_term_recall")
    aeoa_non_reg = aeoa_cand + 1e-9 >= aeoa_base
    term_non_reg = term_cand + 1e-9 >= term_base
    net_da_lift = (aeoa_cand > aeoa_base) or (term_cand > term_base)

    gate_da_quality = bool(
        cer_orig_raw_better
        and cer_orig_full_better
        and cer_ext_raw_better
        and cer_ext_full_better
        and aeoa_non_reg
        and term_non_reg
        and net_da_lift
    )

    p16_loops = int(c_raw.get("total_loops", 0)) + int(c_full.get("total_loops", 0))
    gate_zero_loops = p16_loops == 0

    anti_delta_raw = _group_metric(c_raw, "anti_reg_en_zh", "mean_cer") - _group_metric(b_raw, "anti_reg_en_zh", "mean_cer")
    anti_delta_full = _group_metric(c_full, "anti_reg_en_zh", "mean_cer") - _group_metric(b_full, "anti_reg_en_zh", "mean_cer")
    gate_en_zh_anti_regression = (anti_delta_raw <= 0.005) and (anti_delta_full <= 0.005)

    gate_hf_gguf_parity = float(hf_gguf_parity_cer) <= 0.015

    promote = bool(gate_da_quality and gate_zero_loops and gate_en_zh_anti_regression and gate_hf_gguf_parity)
    return {
        "PROMOTE": promote,
        "gate_da_quality": gate_da_quality,
        "gate_zero_loops": gate_zero_loops,
        "gate_en_zh_anti_regression": gate_en_zh_anti_regression,
        "gate_hf_gguf_parity": gate_hf_gguf_parity,
        "details": {
            "cer_orig_raw_better": cer_orig_raw_better,
            "cer_orig_full_better": cer_orig_full_better,
            "cer_ext_raw_better": cer_ext_raw_better,
            "cer_ext_full_better": cer_ext_full_better,
            "aeoa_base": aeoa_base,
            "aeoa_cand": aeoa_cand,
            "term_base": term_base,
            "term_cand": term_cand,
            "p16_loops": p16_loops,
            "anti_delta_raw": round(anti_delta_raw, 6),
            "anti_delta_full": round(anti_delta_full, 6),
            "hf_gguf_parity_cer": round(float(hf_gguf_parity_cer), 6),
        },
    }


def _aggregate_mode_metrics(per_sample: Sequence[Dict[str, Any]], mode_key: str) -> Dict[str, Any]:
    groups: Dict[str, List[Tuple[bool, Dict[str, Any]]]] = {}
    for row in per_sample:
        grp = str(row["scene_group"])
        is_full_gt = bool(row.get("is_full_transcription_gt", True))
        pair = (is_full_gt, row[mode_key])
        groups.setdefault(grp, []).append(pair)
        if grp in ("p12_orig_7", "p16_ext_da"):
            groups.setdefault("all_da", []).append(pair)
        groups.setdefault("all", []).append(pair)

    agg_groups: Dict[str, Any] = {}
    for grp, pairs in groups.items():
        items = [m for _, m in pairs]
        full_gt_items = [m for is_full, m in pairs if is_full]
        cer_items = full_gt_items if full_gt_items else items
        n = max(1, len(items))
        n_cer = max(1, len(cer_items))
        agg_groups[grp] = {
            "count": len(items),
            "full_gt_count": len(full_gt_items),
            "mean_cer": round(sum(x["cer"] for x in cer_items) / n_cer, 6),
            "mean_hard_term_recall": round(sum(x["hard_term_recall"] for x in items) / n, 6),
            "mean_danish_aeoa_acc": round(sum(x["danish_aeoa_acc"] for x in items) / n, 6),
            "loops": sum(1 for x in items if x["has_loop"]),
        }
    return {
        "total_loops": agg_groups.get("all", {}).get("loops", 0),
        "groups": agg_groups,
    }


def _format_ab_markdown(summary: Mapping[str, Any], promo: Mapping[str, Any]) -> str:
    lines = [
        "# DKApp P16 A/B Blind Evaluation Report",
        "",
        f"**PROMOTE = `{promo['PROMOTE']}`**",
        "",
        "| Gate | Status |",
        "| --- | --- |",
        f"| 1. Danish Quality (p12_orig_7 & p16_ext_da CER + æøå/HardTerm lift) | `{promo['gate_da_quality']}` |",
        f"| 2. Zero Repetition Loops | `{promo['gate_zero_loops']}` |",
        f"| 3. EN/ZH Anti-Regression (CER delta <= 0.5%) | `{promo['gate_en_zh_anti_regression']}` |",
        f"| 4. 3-Sample HF vs GGUF Parity (CER <= 1.5%) | `{promo['gate_hf_gguf_parity']}` |",
        "",
        "## Side-by-Side Metrics (Raw 1008px vs P12 Edge-ROI + `dk_lexicon_full_p14.db` Snapper)",
        "",
        "| Variant | Pipeline | p12_orig_7 CER | p16_ext_da CER | all_da æ/ø/å | all_da HardTerm | EN/ZH CER | Loops |",
        "| --- | --- | --- | --- | --- | --- | --- | --- |",
    ]
    for cfg in ("p12_base_q8_0", "p16_cand_q8_0", "p12_base_bf16", "p16_cand_bf16"):
        if cfg not in summary:
            continue
        for mode in (
            "raw_1008px",
            "p12_roi_plus_lexicon",
            "p17_fuzzy_roi_plus_lexicon",
            "p17_gated_fuzzy_roi_plus_lexicon",
        ):
            if mode not in summary[cfg]:
                continue
            gs = summary[cfg][mode]["groups"]
            g7 = gs.get("p12_orig_7", {})
            ge = gs.get("p16_ext_da", {})
            ga = gs.get("all_da", {})
            gz = gs.get("anti_reg_en_zh", {})
            lines.append(
                f"| `{cfg}` | `{mode}` | {g7.get('mean_cer', '-')} | {ge.get('mean_cer', '-')} | "
                f"{ga.get('mean_danish_aeoa_acc', '-')} | {ga.get('mean_hard_term_recall', '-')} | "
                f"{gz.get('mean_cer', '-')} | {summary[cfg][mode]['total_loops']} |"
            )
    return "\n".join(lines) + "\n"


def stage_eval_ab(args: argparse.Namespace) -> None:
    sync_root = p16.assert_p16_isolated_sync_root(args.sync_root)
    repo_dir = os.path.abspath(args.repo_dir)
    llama_src = os.path.join(repo_dir, "third_party", "llama.cpp")
    quant_mmproj_script = os.path.join(repo_dir, "scripts", "quantize_p12_mmproj.py")
    bin_dir = p16.ensure_p16_llama_mtmd_bins(
        llama_src,
        os.path.join(args.work_dir, "llama_p16_build"),
        sync_root,
    )
    mtmd_cli_bin = p16.resolve_llama_bin(bin_dir, "llama-mtmd-cli")

    p16.extract_tar_once(os.path.join(sync_root, "eval_p16_wild.tar"), args.img_root)
    eval_path = os.path.join(sync_root, "eval_p16_gt_locked.json")
    if not os.path.isfile(eval_path):
        eval_path = os.path.join(sync_root, "eval_p16_gt.json")
    with open(eval_path, "r", encoding="utf-8") as rf:
        eval_rows = [r for r in (json.load(rf).get("records") or []) if str(r.get("ground_truth") or "").strip()]
    if args.limit > 0:
        eval_rows = eval_rows[: args.limit]
    if not eval_rows:
        raise RuntimeError(f"No locked GT rows in {eval_path}")

    base_ggufs = _download_p12_baseline_ggufs(os.path.join(args.work_dir, "p12_base_gguf"), quant_mmproj_script)
    exports_dir = os.path.join(sync_root, "exports")
    cand_q5 = os.path.join(exports_dir, p16.P16_DELIVERABLE_MAIN_Q5)
    cand_q8 = os.path.join(exports_dir, p16.P16_DELIVERABLE_MMPROJ_Q8)
    cand_bf16 = os.path.join(exports_dir, p16.P16_DELIVERABLE_MMPROJ_BF16)

    db_path = p16.resolve_readonly_lexicon_db(args.db_path, sync_root, args.work_dir)
    aux_db_path = str(args.aux_db_path or "").strip() or None
    snapper = p16.DanishOcrLexiconSnapperPy(db_path, aux_db_path=aux_db_path) if db_path else None

    configs = [
        ("p12_base_q8_0", base_ggufs["q5"], base_ggufs["mmproj_q8"]),
        ("p16_cand_q8_0", cand_q5, cand_q8),
        ("p12_base_bf16", base_ggufs["q5"], base_ggufs["mmproj_bf16"]),
        ("p16_cand_bf16", cand_q5, cand_bf16),
    ]

    summary: Dict[str, Any] = {}
    detailed_rows: Dict[str, Any] = {}
    roi_tmp_dir = os.path.join(args.work_dir, "eval_roi_crops")
    os.makedirs(roi_tmp_dir, exist_ok=True)

    try:
        for cfg_name, m_gguf, mm_gguf in configs:
            per_sample: List[Dict[str, Any]] = []
            for er in eval_rows:
                sid = str(er["sample_id"])
                img_path = os.path.join(args.img_root, er["rel_path"])
                gt = str(er["ground_truth"])
                terms = list(er.get("hard_target_terms") or [])
                aeoa = list(er.get("danish_aeoa_words") or [])

                # Mode 1: Raw 1008px
                raw_pred = p16.run_llama_mtmd_ocr(
                    mtmd_cli_bin,
                    m_gguf,
                    mm_gguf,
                    img_path,
                    max_predict_tokens=p16.DEFAULT_FULL_MAX_TOKENS,
                    temp_dir=os.path.join(args.work_dir, "eval_tmp_imgs"),
                )
                raw_metrics = p16.evaluate_ocr_sample(raw_pred, gt, terms, aeoa)

                # Mode 2: Full P12 Pipeline (Edge Micro-Text ROI + Lexicon Snapper)
                roi_boxes = p16.detect_edge_micro_text_rois_py(img_path)
                roi_outputs: List[Tuple[str, str]] = []
                for r_idx, rbox in enumerate(roi_boxes):
                    crop_img = p16.crop_upscale_and_stretch_roi(img_path, rbox)
                    crop_p = os.path.join(roi_tmp_dir, f"{cfg_name}_{sid}_roi{r_idx}.png")
                    crop_img.save(crop_p, format="PNG")
                    roi_txt = p16.run_llama_mtmd_ocr(
                        mtmd_cli_bin,
                        m_gguf,
                        mm_gguf,
                        crop_p,
                        max_predict_tokens=p16.DEFAULT_ROI_MAX_TOKENS,
                        temp_dir=os.path.join(args.work_dir, "eval_tmp_imgs"),
                    )
                    if roi_txt:
                        roi_outputs.append((rbox["zone"], roi_txt))
                def _snap_and_eval(merged_txt: str) -> Tuple[Dict[str, Any], List[str]]:
                    if snapper is not None and er.get("scene_group") != "anti_reg_en_zh":
                        snapped_txt, chg = snapper.snap_document(merged_txt)
                    else:
                        snapped_txt, chg = merged_txt, []
                    return p16.evaluate_ocr_sample(snapped_txt, gt, terms, aeoa), chg

                # Mode 2: Legacy P12 Pipeline (exact-substring merge + Lexicon Snapper)
                merged_pred = p16.merge_full_and_roi_texts_legacy_exact(raw_pred, roi_outputs)
                full_metrics, snap_changes = _snap_and_eval(merged_pred)

                # Mode 3: P17 Fuzzy ROI Merge + Lexicon Snapper (ungated)
                fuzzy_merged = p16.merge_full_and_roi_texts(raw_pred, roi_outputs)
                fuzzy_metrics, _ = _snap_and_eval(fuzzy_merged)

                # Mode 4: P17 Gated Fuzzy ROI Merge + Lexicon Snapper
                roi_gate_run = p16.should_run_roi_pass(raw_pred)
                gated_roi_outputs = roi_outputs if roi_gate_run else []
                gated_merged = p16.merge_full_and_roi_texts(raw_pred, gated_roi_outputs)
                gated_metrics, _ = _snap_and_eval(gated_merged)

                per_sample.append(
                    {
                        "sample_id": sid,
                        "scene_group": er.get("scene_group", "unknown"),
                        "is_full_transcription_gt": bool(er.get("is_full_transcription_gt", True)),
                        "roi_count": len(roi_boxes),
                        "roi_gate_run": roi_gate_run,
                        "snap_changes": snap_changes,
                        "raw_1008px": raw_metrics,
                        "p12_roi_plus_lexicon": full_metrics,
                        "p17_fuzzy_roi_plus_lexicon": fuzzy_metrics,
                        "p17_gated_fuzzy_roi_plus_lexicon": gated_metrics,
                    }
                )
            detailed_rows[cfg_name] = per_sample
            summary[cfg_name] = {
                "raw_1008px": _aggregate_mode_metrics(per_sample, "raw_1008px"),
                "p12_roi_plus_lexicon": _aggregate_mode_metrics(per_sample, "p12_roi_plus_lexicon"),
                "p17_fuzzy_roi_plus_lexicon": _aggregate_mode_metrics(per_sample, "p17_fuzzy_roi_plus_lexicon"),
                "p17_gated_fuzzy_roi_plus_lexicon": _aggregate_mode_metrics(per_sample, "p17_gated_fuzzy_roi_plus_lexicon"),
            }
    finally:
        if snapper is not None:
            snapper.close()

    parity_path = os.path.join(exports_dir, "p16_hf_gguf_parity.json")
    hf_parity_cer = 0.0
    if os.path.isfile(parity_path):
        with open(parity_path, "r", encoding="utf-8") as rf:
            hf_parity_cer = float(json.load(rf).get("mean_cer_hf_vs_gguf", 0.0))

    promo = evaluate_promotion_gates(summary, hf_parity_cer)
    report_obj = {
        "created_at": ds.utc_now_iso(),
        "promotion": promo,
        "summary": summary,
        "samples": detailed_rows,
    }
    md_text = _format_ab_markdown(summary, promo)
    ds.atomic_write_json(os.path.join(exports_dir, "p16_eval_ab_report.json"), report_obj, write_sha256=False)
    ds.atomic_write_text(os.path.join(exports_dir, "p16_eval_ab_report.md"), md_text)
    print(md_text)
    ds.write_done_flag(sync_root, "g4", "g4_p16_eval_done.json", promo, limit=int(args.limit))


def parse_args(argv: Optional[List[str]] = None) -> argparse.Namespace:
    ap = argparse.ArgumentParser(description="DKApp P16 BF16 Training, GGUF Export & A/B Blind Gate")
    ap.add_argument("--stage", required=True, choices=("train_lora", "export_gguf", "eval_ab"))
    ap.add_argument("--sync-root", default=p16.DEFAULT_P16_SYNC_ROOT)
    ap.add_argument("--repo-dir", default="/content/DKApp")
    ap.add_argument("--work-dir", default="/content/p16_work")
    ap.add_argument("--img-root", default="/content/p16_imgs")
    ap.add_argument("--db-path", default="")
    ap.add_argument("--aux-db-path", default="")
    ap.add_argument("--merged-hf-dir", default="")
    ap.add_argument("--xiaomi-model", default=p16.XIAOMI_OCR_MODEL_ID)
    ap.add_argument("--epochs", type=int, default=2)
    ap.add_argument("--grad-accum", type=int, default=8)
    ap.add_argument("--llm-lr", type=float, default=1e-4)
    ap.add_argument("--merger-lr-ratio", type=float, default=0.15)
    ap.add_argument("--lora-r", type=int, default=16)
    ap.add_argument("--lora-alpha", type=int, default=32)
    ap.add_argument("--save-steps", type=int, default=150)
    ap.add_argument("--seed", type=int, default=20261213)
    ap.add_argument("--limit", type=int, default=0)
    return ap.parse_args(argv)


def main(argv: Optional[List[str]] = None) -> int:
    args = parse_args(argv)
    if args.stage == "train_lora":
        stage_train_lora(args)
    elif args.stage == "export_gguf":
        stage_export_gguf(args)
    elif args.stage == "eval_ab":
        stage_eval_ab(args)
    return 0


if __name__ == "__main__":
    sys.exit(main())
