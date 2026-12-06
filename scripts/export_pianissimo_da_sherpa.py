#!/usr/bin/env python3
"""
将 KlangAI/pianissimo-da (.nemo) 导出并 INT8 量化为 sherpa-onnx `nemo_transducer` 四件套：
  - encoder.int8.onnx
  - decoder.int8.onnx
  - joiner.int8.onnx
  - tokens.txt

关键说明:
  1. `KlangAI/pianissimo-da` 默认使用 `rel_pos_local_attn`（256 帧局部注意力），直接导出会生成
     大量 `NonZero` 算子并导致 ONNX Runtime 短音频注意力掩码异常（识别为空串）。
     导出前需切换为全局 `rel_pos`（共享同一套权重，在 1-20s 断句内数学等价且零 `NonZero`）。
  2. `sherpa-onnx` C++ (`offline-transducer-nemo-model.cc`) 依赖 `encoder.int8.onnx` 元数据中的
     `is_tdt = "1"` 或 `url` 包含 `"tdt"` 来识别 TDT 架构。
  3. 为防止免费版 Google Colab (12.7 GB RAM) OOM，推荐 `--stage export_fp32` 与 `--stage quantize_int8`
     分两段独立子进程运行。
"""

import argparse
import gc
import json
import os
import shutil
import subprocess
import sys
from pathlib import Path
from typing import Dict, Optional


def add_meta_data(
    filename: Path,
    meta_data: Dict[str, str],
    external_weights_name: Optional[str] = None,
) -> None:
    import onnx

    prev_cwd = os.getcwd()
    try:
        os.chdir(str(filename.parent))
        model = onnx.load(str(filename.name))
        while len(model.metadata_props):
            model.metadata_props.pop()
        for k, v in meta_data.items():
            meta = model.metadata_props.add()
            meta.key = k
            meta.value = str(v)
        if external_weights_name:
            onnx.save(
                model,
                str(filename.name),
                save_as_external_data=True,
                all_tensors_to_one_file=True,
                location=external_weights_name,
            )
        else:
            onnx.save(model, str(filename.name))
    finally:
        os.chdir(prev_cwd)


def count_nonzero_nodes(onnx_path: Path) -> int:
    import onnx

    model = onnx.load(str(onnx_path), load_external_data=False)
    return sum(1 for n in model.graph.node if n.op_type == "NonZero")


def stage_export_fp32(nemo_path: Path, out_dir: Path) -> None:
    import nemo.collections.asr as nemo_asr
    import torch

    out_dir = out_dir.resolve()
    out_dir.mkdir(parents=True, exist_ok=True)
    fp32_dir = out_dir / "_fp32_tmp"
    fp32_dir.mkdir(parents=True, exist_ok=True)

    with torch.no_grad():
        if nemo_path.is_file():
            print(f"[FP32] Loading local NeMo checkpoint: {nemo_path}")
            asr_model = nemo_asr.models.ASRModel.restore_from(
                restore_path=str(nemo_path.resolve()),
                map_location=torch.device("cpu"),
            )
        else:
            print("[FP32] Downloading KlangAI/pianissimo-da from Hugging Face...")
            asr_model = nemo_asr.models.ASRModel.from_pretrained(
                model_name="KlangAI/pianissimo-da",
                map_location=torch.device("cpu"),
            )
        asr_model.eval()

        orig_attn = str(getattr(asr_model.cfg.encoder, "self_attention_model", ""))
        orig_ctx = getattr(asr_model.cfg.encoder, "att_context_size", None)
        normalize_type = str(getattr(asr_model.cfg.preprocessor, "normalize", "") or "")
        if normalize_type == "NA":
            normalize_type = ""
        feat_dim = int(getattr(asr_model.cfg.preprocessor, "features", 128))
        print(
            f"[FP32] Model info: self_attention_model={orig_attn}, "
            f"att_context_size={orig_ctx}, normalize={normalize_type!r}, feat_dim={feat_dim}"
        )

        # 关键修复：将 rel_pos_local_attn 切换为标准 rel_pos，彻底消除 ONNX 中的 NonZero 掩码缺陷
        if orig_attn != "rel_pos":
            print(f"[FP32] Switching attention {orig_attn} -> rel_pos (same weights, zero NonZero ops)...")
            asr_model.change_attention_model(self_attention_model="rel_pos")

        vocab = list(asr_model.joint.vocabulary)
        decoder_vocab_size = int(asr_model.decoder.vocab_size)
        if len(vocab) != decoder_vocab_size:
            print(f"[WARN] joint.vocabulary ({len(vocab)}) != decoder.vocab_size ({decoder_vocab_size})")

        tokens_path = out_dir / "tokens.txt"
        with open(tokens_path, "w", encoding="utf-8") as f:
            last_i = -1
            for i, s in enumerate(vocab):
                f.write(f"{s} {i}\n")
                last_i = i
            f.write(f"<blk> {last_i + 1}\n")
        print(f"[FP32] Saved {tokens_path} ({last_i + 2} lines)")

        subsampling = int(getattr(asr_model.cfg.encoder, "subsampling_factor", 8))

        meta_data = {
            "vocab_size": str(decoder_vocab_size),
            "normalize_type": normalize_type,
            "pred_rnn_layers": str(int(asr_model.decoder.pred_rnn_layers)),
            "pred_hidden": str(int(asr_model.decoder.pred_hidden)),
            "subsampling_factor": str(subsampling),
            "model_type": "EncDecRNNTBPEModel",
            "version": "2",
            "is_tdt": "1",
            "model_author": "KlangAI",
            "url": "https://huggingface.co/KlangAI/pianissimo-da (parakeet-tdt-0.6b-v3)",
            "comment": "KlangAI pianissimo-da TDT exported for sherpa-onnx (rel_pos)",
            "feat_dim": str(feat_dim),
        }
        (fp32_dir / "meta.json").write_text(
            json.dumps(meta_data, ensure_ascii=False, indent=2),
            encoding="utf-8",
        )

        prev_cwd = os.getcwd()
        try:
            os.chdir(str(fp32_dir))
            print("[FP32] Exporting encoder.onnx ...")
            asr_model.encoder.export("encoder.onnx")
            print("[FP32] Exporting decoder.onnx ...")
            asr_model.decoder.export("decoder.onnx")
            print("[FP32] Exporting joiner.onnx ...")
            asr_model.joint.export("joiner.onnx")
        finally:
            os.chdir(prev_cwd)

        nz = count_nonzero_nodes(fp32_dir / "encoder.onnx")
        print(f"[FP32] encoder.onnx NonZero node count = {nz}")
        if nz > 0:
            raise RuntimeError(f"encoder.onnx 仍包含 {nz} 个 NonZero 节点，请检查 rel_pos 切换！")

        add_meta_data(fp32_dir / "encoder.onnx", meta_data, external_weights_name="encoder.weights")

        del asr_model
        gc.collect()
        print(f"[FP32] Complete. Temp FP32 artifacts in {fp32_dir}")


def stage_quantize_int8(out_dir: Path, keep_fp32: bool = True) -> None:
    from onnxruntime.quantization import QuantType, quantize_dynamic

    out_dir = out_dir.resolve()
    fp32_dir = out_dir / "_fp32_tmp"
    meta_file = fp32_dir / "meta.json"
    if not meta_file.is_file():
        raise FileNotFoundError(f"未找到 FP32 元数据文件: {meta_file}（请先运行 --stage export_fp32）")
    meta_data: Dict[str, str] = json.loads(meta_file.read_text(encoding="utf-8"))

    prev_cwd = os.getcwd()
    try:
        os.chdir(str(fp32_dir))
        for name, qtype in [
            ("encoder", QuantType.QUInt8),
            ("decoder", QuantType.QInt8),
            ("joiner", QuantType.QInt8),
        ]:
            src = fp32_dir / f"{name}.onnx"
            dst = out_dir / f"{name}.int8.onnx"
            if not src.is_file():
                raise FileNotFoundError(f"缺少 FP32 模型: {src}")
            if dst.exists():
                dst.unlink()
            print(f"[INT8] Quantizing {src.name} -> {dst.name} ({qtype}) ...")
            quantize_dynamic(
                model_input=str(src.name),
                model_output=str(dst),
                weight_type=qtype,
                op_types_to_quantize=["MatMul"] if name == "encoder" else None,
                use_external_data_format=False,
            )
            gc.collect()
    finally:
        os.chdir(prev_cwd)

    enc_int8 = out_dir / "encoder.int8.onnx"
    add_meta_data(enc_int8, meta_data)

    enc_size = enc_int8.stat().st_size
    if enc_size < 350_000_000:
        raise RuntimeError(
            f"encoder.int8.onnx 体积异常偏小 ({enc_size} bytes)，可能丢失了外部权重，请检查导出日志！"
        )

    if not keep_fp32 and fp32_dir.exists():
        shutil.rmtree(fp32_dir, ignore_errors=True)
        print("[INT8] Cleaned temporary _fp32_tmp directory.")

    print("[INT8] Output files ready:")
    for fname in ["encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt"]:
        p = out_dir / fname
        if not p.is_file():
            raise FileNotFoundError(f"缺少目标产物: {p}")
        print(f"  - {fname}: {p.stat().st_size / (1024 * 1024):.2f} MB")


def verify_with_sherpa(out_dir: Path, wav_path: Optional[Path] = None) -> None:
    import numpy as np
    import sherpa_onnx

    out_dir = out_dir.resolve()
    enc = out_dir / "encoder.int8.onnx"
    dec = out_dir / "decoder.int8.onnx"
    jn = out_dir / "joiner.int8.onnx"
    tok = out_dir / "tokens.txt"

    recognizer = sherpa_onnx.OfflineRecognizer.from_transducer(
        encoder=str(enc),
        decoder=str(dec),
        joiner=str(jn),
        tokens=str(tok),
        num_threads=2,
        sample_rate=16_000,
        feature_dim=128,
        decoding_method="greedy_search",
        model_type="nemo_transducer",
        debug=False,
    )
    print("[VERIFY] sherpa-onnx OfflineRecognizer (nemo_transducer + is_tdt) loaded cleanly!")

    stream = recognizer.create_stream()
    if wav_path is not None and wav_path.is_file():
        import soundfile as sf

        samples, sr = sf.read(str(wav_path), dtype="float32")
        if samples.ndim > 1:
            samples = samples[:, 0]
        stream.accept_waveform(sr, samples)
    else:
        stream.accept_waveform(16_000, np.zeros(32_000, dtype=np.float32))
    recognizer.decode_stream(stream)
    print(f"[VERIFY] Decode OK. Result text = {stream.result.text!r}")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--stage",
        choices=["all", "export_fp32", "quantize_int8"],
        default="all",
        help="建议在 Colab 免费内存下使用 export_fp32 + quantize_int8 两步独立子进程防 OOM",
    )
    parser.add_argument("--nemo", type=Path, default=Path("./pianissimo-da.nemo"), help="pianissimo-da.nemo 路径")
    parser.add_argument("--out", type=Path, required=True, help="导出四件套目标目录")
    parser.add_argument("--keep-fp32", action="store_true", help="是否保留 _fp32_tmp 中间文件（默认 all 时清理）")
    parser.add_argument("--verify-sherpa", action="store_true", help="完成后用 sherpa-onnx 验证加载与解码")
    parser.add_argument("--wav", type=Path, default=None, help="可选丹麦语测试 wav 路径")
    args = parser.parse_args()

    if args.stage == "all":
        base_cmd = [sys.executable, str(Path(__file__).resolve()), "--out", str(args.out)]
        subprocess.run(base_cmd + ["--stage", "export_fp32", "--nemo", str(args.nemo)], check=True)
        q_cmd = base_cmd + ["--stage", "quantize_int8"]
        if args.keep_fp32:
            q_cmd.append("--keep-fp32")
        subprocess.run(q_cmd, check=True)
        if args.verify_sherpa:
            verify_with_sherpa(args.out, wav_path=args.wav)
    elif args.stage == "export_fp32":
        stage_export_fp32(args.nemo, args.out)
    elif args.stage == "quantize_int8":
        stage_quantize_int8(args.out, keep_fp32=args.keep_fp32)
        if args.verify_sherpa:
            verify_with_sherpa(args.out, wav_path=args.wav)


if __name__ == "__main__":
    main()
