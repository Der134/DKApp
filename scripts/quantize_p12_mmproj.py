#!/usr/bin/env python3
"""
Deterministic offline GGUF v3 visual projector (mmproj) quantizer for DKApp Milestone P12.

Reads Xiaomi-OCR-0.mmproj-bf16.gguf using pure Python + NumPy (zero external gguf pip package),
keeps 1D norms/biases, positional embeddings, and 4D conv/patch_embd kernels in F16/F32
(required by ggml_conv_2d in llama.cpp/tools/mtmd/mtmd-graph.cpp), and quantizes eligible
2D Linear matrices (ne[0] % 32 == 0) to GGML Q8_0 (or F16) with per-tensor cosine self-check.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import struct
import sys
from typing import Any, BinaryIO, List, Tuple

import numpy as np

GGUF_MAGIC = b"GGUF"
GGUF_VERSION = 3
DEFAULT_ALIGNMENT = 32

GGML_TYPE_F32 = 0
GGML_TYPE_F16 = 1
GGML_TYPE_Q8_0 = 8
GGML_TYPE_BF16 = 30

GGUF_TYPE_UINT8 = 0
GGUF_TYPE_INT8 = 1
GGUF_TYPE_UINT16 = 2
GGUF_TYPE_INT16 = 3
GGUF_TYPE_UINT32 = 4
GGUF_TYPE_INT32 = 5
GGUF_TYPE_FLOAT32 = 6
GGUF_TYPE_BOOL = 7
GGUF_TYPE_STRING = 8
GGUF_TYPE_ARRAY = 9
GGUF_TYPE_UINT64 = 10
GGUF_TYPE_INT64 = 11
GGUF_TYPE_FLOAT64 = 12

SCALAR_FMT = {
    GGUF_TYPE_UINT8: "<B",
    GGUF_TYPE_INT8: "<b",
    GGUF_TYPE_UINT16: "<H",
    GGUF_TYPE_INT16: "<h",
    GGUF_TYPE_UINT32: "<I",
    GGUF_TYPE_INT32: "<i",
    GGUF_TYPE_FLOAT32: "<f",
    GGUF_TYPE_BOOL: "<?",
    GGUF_TYPE_UINT64: "<Q",
    GGUF_TYPE_INT64: "<q",
    GGUF_TYPE_FLOAT64: "<d",
}

KEEP_HIGH_PREC_SUBSTRINGS = (
    "patch_embd",
    "conv",
    "position_embd",
    "pos_embd",
    "norm",
    "bias",
    "class_embd",
)


def align_up(offset: int, alignment: int) -> int:
    rem = offset % alignment
    return offset if rem == 0 else offset + (alignment - rem)


def read_gguf_str(f: BinaryIO) -> bytes:
    (length,) = struct.unpack("<Q", f.read(8))
    return f.read(length)


def write_gguf_str(out: BinaryIO, s_bytes: bytes) -> None:
    out.write(struct.pack("<Q", len(s_bytes)))
    out.write(s_bytes)


def read_kv_value(f: BinaryIO, vtype: int) -> Any:
    if vtype == GGUF_TYPE_STRING:
        return read_gguf_str(f)
    if vtype == GGUF_TYPE_ARRAY:
        elem_type, count = struct.unpack("<IQ", f.read(12))
        return [read_kv_value(f, elem_type) for _ in range(count)]
    fmt = SCALAR_FMT.get(vtype)
    if fmt is None:
        raise ValueError(f"Unsupported GGUF metadata type: {vtype}")
    sz = struct.calcsize(fmt)
    return struct.unpack(fmt, f.read(sz))[0]


def bf16_bytes_to_f32(raw: bytes, n_elem: int) -> np.ndarray:
    u16 = np.frombuffer(raw, dtype="<u2", count=n_elem)
    u32 = u16.astype(np.uint32) << 16
    return u32.view(np.float32)


def decode_to_f32(raw: bytes, ggml_type: int, n_elem: int) -> np.ndarray:
    if ggml_type == GGML_TYPE_F32:
        return np.frombuffer(raw, dtype="<f4", count=n_elem).astype(np.float32, copy=False)
    if ggml_type == GGML_TYPE_F16:
        return np.frombuffer(raw, dtype="<f2", count=n_elem).astype(np.float32)
    if ggml_type == GGML_TYPE_BF16:
        return bf16_bytes_to_f32(raw, n_elem)
    raise ValueError(f"Unsupported input tensor type {ggml_type} (expected F32/F16/BF16)")


def quantize_q8_0(f32: np.ndarray) -> Tuple[bytes, float]:
    n_elem = int(f32.size)
    assert n_elem % 32 == 0
    blocks = f32.reshape(-1, 32).astype(np.float32, copy=False)
    max_abs = np.max(np.abs(blocks), axis=1)
    scales_f32 = max_abs / 127.0
    scales_f16 = scales_f32.astype("<f2")
    scales_f32_q = scales_f16.astype(np.float32)

    inv = np.where(scales_f32_q > 0.0, 1.0 / scales_f32_q, 0.0)[:, None]
    qs = np.rint(blocks * inv).clip(-127, 127).astype(np.int8)

    # Pack [float16 d (2B) + int8[32] qs (32B)] per block = 34 bytes
    n_blocks = blocks.shape[0]
    packed = np.empty((n_blocks, 34), dtype=np.uint8)
    packed[:, 0:2] = scales_f16.view(np.uint8).reshape(n_blocks, 2)
    packed[:, 2:34] = qs.view(np.uint8)

    # Cosine similarity verification against dequantized blocks
    deq = qs.astype(np.float32) * scales_f32_q[:, None]
    dot = float(np.sum(blocks.astype(np.float64) * deq.astype(np.float64)))
    norm_src = math.sqrt(float(np.sum(blocks.astype(np.float64) ** 2)))
    norm_deq = math.sqrt(float(np.sum(deq.astype(np.float64) ** 2)))
    if norm_src == 0.0 and norm_deq == 0.0:
        cos_sim = 1.0
    elif norm_src == 0.0 or norm_deq == 0.0:
        cos_sim = 0.0
    else:
        cos_sim = dot / (norm_src * norm_deq)

    return packed.tobytes(), cos_sim


def should_quantize_q8(name: str, dims: List[int], src_type: int, mode: str) -> bool:
    if mode != "q8_0":
        return False
    if src_type not in (GGML_TYPE_BF16, GGML_TYPE_F16, GGML_TYPE_F32):
        return False
    if len(dims) != 2 or dims[0] % 32 != 0:
        return False
    low = name.lower()
    if any(k in low for k in KEEP_HIGH_PREC_SUBSTRINGS):
        return False
    return True


def tensor_byte_size(ggml_type: int, n_elem: int) -> int:
    if ggml_type == GGML_TYPE_F32:
        return n_elem * 4
    if ggml_type in (GGML_TYPE_F16, GGML_TYPE_BF16):
        return n_elem * 2
    if ggml_type == GGML_TYPE_Q8_0:
        return (n_elem // 32) * 34
    raise ValueError(f"Unsupported ggml_type={ggml_type}")


def quantize_mmproj(input_path: str, output_path: str, mode: str, min_cos: float, manifest_json: str | None) -> dict:
    with open(input_path, "rb") as f:
        magic = f.read(4)
        if magic != GGUF_MAGIC:
            raise ValueError(f"Invalid GGUF magic in {input_path}: {magic!r}")
        version, tensor_count, kv_count = struct.unpack("<IQQ", f.read(20))
        if version != GGUF_VERSION:
            raise ValueError(f"Unsupported GGUF version {version} (expected 3)")

        kv_start = f.tell()
        alignment = DEFAULT_ALIGNMENT
        for _ in range(kv_count):
            key = read_gguf_str(f).decode("utf-8", errors="replace")
            (vtype,) = struct.unpack("<I", f.read(4))
            val = read_kv_value(f, vtype)
            if key == "general.alignment" and isinstance(val, int) and val > 0:
                alignment = val
        kv_end = f.tell()

        f.seek(kv_start)
        raw_kv_bytes = f.read(kv_end - kv_start)

        tensors = []
        for _ in range(tensor_count):
            name_bytes = read_gguf_str(f)
            name = name_bytes.decode("utf-8", errors="replace")
            (n_dims,) = struct.unpack("<I", f.read(4))
            dims = list(struct.unpack(f"<{n_dims}Q", f.read(8 * n_dims)))
            ggml_type, rel_offset = struct.unpack("<IQ", f.read(12))
            tensors.append({
                "name_bytes": name_bytes,
                "name": name,
                "n_dims": n_dims,
                "dims": dims,
                "src_type": ggml_type,
                "src_offset": rel_offset,
            })

        data_start = align_up(f.tell(), alignment)

        out_tensors = []
        cur_out_offset = 0
        q8_count = 0
        f16_count = 0
        f32_count = 0
        fallback_count = 0
        min_observed_cos = 1.0

        for t in tensors:
            n_elem = 1
            for d in t["dims"]:
                n_elem *= int(d)
            src_type = t["src_type"]
            src_bytes_len = tensor_byte_size(src_type, n_elem)
            f.seek(data_start + t["src_offset"])
            raw = f.read(src_bytes_len)
            if len(raw) != src_bytes_len:
                raise EOFError(f"Short read on tensor {t['name']}: got {len(raw)} < {src_bytes_len}")

            if should_quantize_q8(t["name"], t["dims"], src_type, mode):
                f32_arr = decode_to_f32(raw, src_type, n_elem)
                qbytes, cos_sim = quantize_q8_0(f32_arr)
                if cos_sim >= min_cos:
                    dst_type = GGML_TYPE_Q8_0
                    dst_bytes = qbytes
                    q8_count += 1
                    min_observed_cos = min(min_observed_cos, cos_sim)
                else:
                    dst_type = GGML_TYPE_F16
                    dst_bytes = f32_arr.astype("<f2").tobytes()
                    f16_count += 1
                    fallback_count += 1
            elif src_type == GGML_TYPE_BF16:
                f32_arr = bf16_bytes_to_f32(raw, n_elem)
                low_name = t["name"].lower()
                keep_f32_substrings = ("norm", "position_embd", "pos_embd", "class_embd", "bias")
                if t["n_dims"] == 1 or any(k in low_name for k in keep_f32_substrings):
                    dst_type = GGML_TYPE_F32
                    dst_bytes = f32_arr.astype("<f4").tobytes()
                    f32_count += 1
                else:
                    dst_type = GGML_TYPE_F16
                    dst_bytes = f32_arr.astype("<f2").tobytes()
                    f16_count += 1
            else:
                dst_type = src_type
                dst_bytes = raw
                if dst_type == GGML_TYPE_F32:
                    f32_count += 1
                elif dst_type == GGML_TYPE_F16:
                    f16_count += 1

            out_tensors.append({
                "name_bytes": t["name_bytes"],
                "n_dims": t["n_dims"],
                "dims": t["dims"],
                "dst_type": dst_type,
                "dst_offset": cur_out_offset,
                "dst_bytes": dst_bytes,
            })
            cur_out_offset = align_up(cur_out_offset + len(dst_bytes), alignment)

    os.makedirs(os.path.dirname(os.path.abspath(output_path)), exist_ok=True)
    tmp_path = output_path + ".tmp"
    if os.path.exists(tmp_path):
        os.remove(tmp_path)

    with open(tmp_path, "wb") as out:
        out.write(GGUF_MAGIC)
        out.write(struct.pack("<IQQ", GGUF_VERSION, tensor_count, kv_count))
        out.write(raw_kv_bytes)
        for ot in out_tensors:
            write_gguf_str(out, ot["name_bytes"])
            out.write(struct.pack("<I", ot["n_dims"]))
            out.write(struct.pack(f"<{ot['n_dims']}Q", *ot["dims"]))
            out.write(struct.pack("<IQ", ot["dst_type"], ot["dst_offset"]))

        hdr_end = out.tell()
        pad = align_up(hdr_end, alignment) - hdr_end
        if pad > 0:
            out.write(b"\x00" * pad)

        out_data_start = out.tell()
        for ot in out_tensors:
            expected_pos = out_data_start + ot["dst_offset"]
            cur_pos = out.tell()
            if expected_pos > cur_pos:
                out.write(b"\x00" * (expected_pos - cur_pos))
            out.write(ot["dst_bytes"])
        final_pad = align_up(out.tell(), alignment) - out.tell()
        if final_pad > 0:
            out.write(b"\x00" * final_pad)

    os.replace(tmp_path, output_path)

    h = hashlib.sha256()
    with open(output_path, "rb") as rf:
        while True:
            chunk = rf.read(1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    sha256_hex = h.hexdigest()
    size_bytes = os.path.getsize(output_path)

    report = {
        "input_path": input_path,
        "output_path": output_path,
        "mode": mode,
        "size_bytes": size_bytes,
        "size_mib": round(size_bytes / (1024 * 1024), 2),
        "sha256": sha256_hex,
        "tensor_count": tensor_count,
        "q8_0_tensors": q8_count,
        "f16_tensors": f16_count,
        "f32_tensors": f32_count,
        "cosine_fallbacks": fallback_count,
        "min_q8_cosine": round(min_observed_cos, 6),
    }
    if manifest_json:
        with open(manifest_json, "w", encoding="utf-8") as mf:
            json.dump(report, mf, indent=2, ensure_ascii=False)
    return report


def main() -> int:
    parser = argparse.ArgumentParser(description="Quantize Xiaomi-OCR-0 mmproj GGUF offline.")
    parser.add_argument("--input", required=True, help="Path to Xiaomi-OCR-0.mmproj-bf16.gguf")
    parser.add_argument("--output", required=True, help="Output quantized GGUF path")
    parser.add_argument("--mode", choices=("q8_0", "f16"), default="q8_0")
    parser.add_argument("--min-cos", type=float, default=0.9995)
    parser.add_argument("--manifest-json", default=None)
    args = parser.parse_args()

    rep = quantize_mmproj(args.input, args.output, args.mode, args.min_cos, args.manifest_json)
    print(json.dumps(rep, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())
