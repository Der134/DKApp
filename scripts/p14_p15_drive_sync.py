#!/usr/bin/env python3
"""
DKApp P14 / P15 Colab Dual-VM (G4 + A100) & Google Drive FUSE Resilience Utilities.

Key guarantees:
  1. Single-writer prefix isolation (`g4_*` vs `a100_*`) so parallel VMs never collide on
     Google Drive FUSE (`"(1).jsonl"` conflict copies).
  2. `ResumableDriveJsonlWriter`: always opens append-only (`"a"`), truncates any corrupt/partial
     trailing line before resuming, micro-batch `flush() + os.fsync()` every N rows or T seconds,
     updates atomic writer heartbeat JSON, and installs SIGTERM/SIGINT handlers to flush on preemption.
  3. Atomic large-artifact transfer (`.part -> fsync -> os.replace` + `.sha256` sidecar) and verified
     skip-if-complete checks.
  4. Architecture-tagged `llama.cpp` native binary tarball caching (`llama_bins_<arch>.tar.gz`).
  5. Thread-safe OpenAI-compatible vLLM chat client with backoff retries and thinking-tag stripping,
     plus HuggingFace 100-step LoRA checkpoint auto-discovery.
"""

from __future__ import annotations

import datetime
import hashlib
import json
import os
import re
import shutil
import signal
import subprocess
import tarfile
import threading
import time
import urllib.error
import urllib.request
from typing import Any, Callable, Dict, Iterable, List, Optional, Sequence, Set, Tuple

DEFAULT_SYNC_ROOT = "/content/drive/MyDrive/dkapp_p14_p15_sync"

KNOWN_WRITER_PREFIXES = ("g4", "a100")


def utc_now_iso() -> str:
    return datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds")


def validate_writer_id(writer_id: str) -> str:
    cleaned = re.sub(r"[^a-zA-Z0-9_-]", "", (writer_id or "").strip().lower())
    if not cleaned:
        raise ValueError("writer_id must be non-empty")
    return cleaned


def assert_single_writer_path(path: str, writer_id: str) -> str:
    """
    Ensures an instance with `writer_id` (`g4` or `a100`) does not write into a file owned
    by another primary writer prefix (`a100_*` vs `g4_*`), eliminating Drive FUSE split-brain.
    """
    wid = validate_writer_id(writer_id)
    base = os.path.basename(path)
    for other in KNOWN_WRITER_PREFIXES:
        if wid.startswith(other):
            continue
        if base.startswith(other + "_"):
            raise ValueError(
                f"Single-writer isolation violation: writer_id={wid!r} cannot write to peer file {base!r}"
            )
    return path


def resolve_sync_path(
    sync_root: Optional[str],
    explicit_path: Optional[str],
    writer_id: str,
    stem: str,
    *,
    enforce_isolation: bool = True,
) -> str:
    wid = validate_writer_id(writer_id)
    if explicit_path:
        if enforce_isolation:
            assert_single_writer_path(explicit_path, wid)
        return explicit_path
    root = sync_root or "."
    filename = stem if stem.startswith(f"{wid}_") else f"{wid}_{stem}"
    return os.path.join(root, filename)


def compute_sha256(path: str, chunk_size: int = 4 * 1024 * 1024) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as rf:
        for chunk in iter(lambda: rf.read(chunk_size), b""):
            h.update(chunk)
    return h.hexdigest()


def sha256_sidecar_path(path: str) -> str:
    return f"{path}.sha256"


def read_sha256_sidecar(path: str) -> Optional[str]:
    sc = sha256_sidecar_path(path)
    if not os.path.exists(sc):
        return None
    try:
        with open(sc, "r", encoding="utf-8") as rf:
            first = rf.read().strip().split()
        if first and re.fullmatch(r"[0-9a-fA-F]{64}", first[0]):
            return first[0].lower()
    except OSError:
        return None
    return None


def _atomic_write_raw_bytes(target_path: str, data: bytes) -> None:
    parent = os.path.dirname(os.path.abspath(target_path))
    if parent:
        os.makedirs(parent, exist_ok=True)
    part_path = f"{target_path}.part"
    with open(part_path, "wb") as wf:
        wf.write(data)
        wf.flush()
        os.fsync(wf.fileno())
    os.replace(part_path, target_path)


def write_sha256_sidecar(path: str, digest: Optional[str] = None) -> str:
    resolved_digest = (digest or compute_sha256(path)).lower()
    line = f"{resolved_digest}  {os.path.basename(path)}\n".encode("utf-8")
    _atomic_write_raw_bytes(sha256_sidecar_path(path), line)
    return resolved_digest


def verify_artifact_sha256(path: str, expected_sha256: Optional[str] = None) -> bool:
    if not path or not os.path.isfile(path):
        return False
    sidecar_hex = read_sha256_sidecar(path)
    if expected_sha256 is None and sidecar_hex is None:
        return False
    actual_hex = compute_sha256(path)
    if expected_sha256 and actual_hex != expected_sha256.lower():
        return False
    if sidecar_hex and actual_hex != sidecar_hex:
        return False
    return True


def atomic_write_bytes(path: str, data: bytes, *, write_sha256: bool = True) -> str:
    _atomic_write_raw_bytes(path, data)
    if write_sha256:
        return write_sha256_sidecar(path, hashlib.sha256(data).hexdigest())
    return hashlib.sha256(data).hexdigest()


def atomic_write_text(path: str, text: str, *, write_sha256: bool = False) -> str:
    return atomic_write_bytes(path, text.encode("utf-8"), write_sha256=write_sha256)


def atomic_write_json(path: str, obj: Any, *, write_sha256: bool = False, indent: int = 2) -> str:
    payload = json.dumps(obj, ensure_ascii=False, indent=indent) + "\n"
    return atomic_write_text(path, payload, write_sha256=write_sha256)


def atomic_copy_file(
    src: str,
    dst: str,
    *,
    write_sha256: bool = True,
    chunk_size: int = 4 * 1024 * 1024,
) -> str:
    parent = os.path.dirname(os.path.abspath(dst))
    if parent:
        os.makedirs(parent, exist_ok=True)
    part_path = f"{dst}.part"
    h = hashlib.sha256()
    with open(src, "rb") as rf, open(part_path, "wb") as wf:
        while True:
            buf = rf.read(chunk_size)
            if not buf:
                break
            wf.write(buf)
            h.update(buf)
        wf.flush()
        os.fsync(wf.fileno())
    os.replace(part_path, dst)
    digest = h.hexdigest()
    if write_sha256:
        write_sha256_sidecar(dst, digest)
    return digest


def save_npz_shard_atomic(path: str, *, compressed: bool = False, **arrays: Any) -> str:
    """
    Writes a numpy `.npz` shard via open `.part` file handle + fsync + os.replace + `.sha256`,
    avoiding `np.savez` auto-appending `.npz` to `.part`.
    """
    import numpy as np

    parent = os.path.dirname(os.path.abspath(path))
    if parent:
        os.makedirs(parent, exist_ok=True)
    part_path = f"{path}.part"
    saver = np.savez_compressed if compressed else np.savez
    with open(part_path, "wb") as wf:
        saver(wf, **arrays)
        wf.flush()
        os.fsync(wf.fileno())
    os.replace(part_path, path)
    return write_sha256_sidecar(path)


def write_heartbeat(path: str, payload: Dict[str, Any]) -> None:
    data = dict(payload)
    data.setdefault("updated_at", utc_now_iso())
    atomic_write_json(path, data, write_sha256=False, indent=2)


def repair_truncated_tail(path: str) -> int:
    """
    Inspects a JSONL file from disk in binary mode. If preemption left an incomplete UTF-8/JSON
    trailing fragment (or a non-newline-terminated broken tail), truncates back to the end of the
    last valid JSON record and fsyncs. Returns number of trimmed trailing bytes.
    """
    if not os.path.exists(path):
        return 0
    file_size = os.path.getsize(path)
    if file_size == 0:
        return 0

    last_good_end = 0
    need_newline = False
    with open(path, "rb") as rf:
        offset = 0
        while True:
            raw_line = rf.readline()
            if not raw_line:
                break
            next_offset = offset + len(raw_line)
            stripped = raw_line.strip()
            if not stripped:
                offset = next_offset
                last_good_end = offset
                continue
            try:
                text = stripped.decode("utf-8")
                obj = json.loads(text)
                if not isinstance(obj, dict):
                    raise ValueError("JSONL line must decode to dict")
                last_good_end = next_offset
                if not raw_line.endswith(b"\n"):
                    need_newline = True
                else:
                    need_newline = False
            except (UnicodeDecodeError, json.JSONDecodeError, ValueError):
                # Corrupt/truncated line (likely crashed tail); stop advancing last_good_end.
                break
            offset = next_offset

    trimmed_bytes = file_size - last_good_end
    if trimmed_bytes > 0 or need_newline:
        with open(path, "r+b") as rwf:
            rwf.truncate(last_good_end)
            if need_newline:
                rwf.seek(last_good_end)
                rwf.write(b"\n")
            rwf.flush()
            os.fsync(rwf.fileno())
    return trimmed_bytes


def load_resumable_jsonl(
    paths: str | Sequence[str],
    *,
    key_fn: Optional[Callable[[Dict[str, Any]], Any]] = None,
    repair_primary: bool = True,
) -> Tuple[List[Dict[str, Any]], Set[Any]]:
    """
    Loads valid JSON objects across one or more JSONL paths, repairing a truncated tail on the
    primary path if `repair_primary=True` and never crashing on corrupt trailing fragments.
    """
    path_list = [paths] if isinstance(paths, str) else [p for p in paths if p]
    if repair_primary and path_list:
        repair_truncated_tail(path_list[0])

    records_by_key: Dict[Any, Dict[str, Any]] = {}
    ordered_records: List[Dict[str, Any]] = []
    done_keys: Set[Any] = set()

    for p in path_list:
        if not os.path.exists(p):
            continue
        with open(p, "rb") as rf:
            for raw_line in rf:
                stripped = raw_line.strip()
                if not stripped:
                    continue
                try:
                    obj = json.loads(stripped.decode("utf-8"))
                except (UnicodeDecodeError, json.JSONDecodeError):
                    continue
                if not isinstance(obj, dict):
                    continue
                if key_fn is not None:
                    k = key_fn(obj)
                    if k is not None:
                        if k not in records_by_key:
                            done_keys.add(k)
                        records_by_key[k] = obj
                else:
                    ordered_records.append(obj)

    if key_fn is not None:
        return list(records_by_key.values()), done_keys
    return ordered_records, done_keys


class ResumableDriveJsonlWriter:
    """
    Append-only JSONL writer built for Colab + Google Drive FUSE preemption resilience:
      - Repairs truncated tail lines on entry before opening with mode="a" (NEVER "w").
      - Calls flush() + os.fsync() every `flush_every_rows` records OR `flush_every_sec` seconds.
      - Registers SIGTERM / SIGINT handlers (when constructed on the main thread) to flush + fsync
        and update `heartbeat_path` immediately upon preemption.
    """

    def __init__(
        self,
        path: str,
        *,
        writer_id: Optional[str] = None,
        flush_every_rows: int = 50,
        flush_every_sec: float = 30.0,
        heartbeat_path: Optional[str] = None,
        stage_name: str = "",
        initial_done_count: int = 0,
    ) -> None:
        if writer_id:
            assert_single_writer_path(path, writer_id)
        self.path = path
        self.writer_id = writer_id or ""
        self.flush_every_rows = max(1, int(flush_every_rows))
        self.flush_every_sec = max(0.5, float(flush_every_sec))
        self.heartbeat_path = heartbeat_path
        self.stage_name = stage_name
        self.initial_done_count = int(initial_done_count)

        self._fp = None
        self._lock = threading.Lock()
        self._pending_rows = 0
        self._written_this_run = 0
        self._sync_count = 0
        self._last_sync_mono = 0.0
        self._repaired_tail_bytes = 0
        self._prev_sigterm = None
        self._prev_sigint = None
        self._signals_installed = False

    @property
    def repaired_tail_bytes(self) -> int:
        return self._repaired_tail_bytes

    @property
    def written_this_run(self) -> int:
        return self._written_this_run

    @property
    def sync_count(self) -> int:
        return self._sync_count

    def __enter__(self) -> "ResumableDriveJsonlWriter":
        parent = os.path.dirname(os.path.abspath(self.path))
        if parent:
            os.makedirs(parent, exist_ok=True)
        self._repaired_tail_bytes = repair_truncated_tail(self.path)
        self._fp = open(self.path, "a", encoding="utf-8", buffering=1)
        self._last_sync_mono = time.monotonic()
        self._install_signal_handlers()
        self._emit_heartbeat("running")
        return self

    def _install_signal_handlers(self) -> None:
        if threading.current_thread() is not threading.main_thread():
            return
        try:
            self._prev_sigterm = signal.getsignal(signal.SIGTERM)
            self._prev_sigint = signal.getsignal(signal.SIGINT)
            signal.signal(signal.SIGTERM, self._handle_signal)
            signal.signal(signal.SIGINT, self._handle_signal)
            self._signals_installed = True
        except Exception:
            self._signals_installed = False

    def _restore_signal_handlers(self) -> None:
        if not self._signals_installed:
            return
        try:
            if self._prev_sigterm is not None:
                signal.signal(signal.SIGTERM, self._prev_sigterm)
            if self._prev_sigint is not None:
                signal.signal(signal.SIGINT, self._prev_sigint)
        except Exception:
            pass
        self._signals_installed = False

    def _handle_signal(self, signum: int, _frame: Any) -> None:
        try:
            self.sync(status=f"preempted_sig_{signum}")
        except Exception:
            pass
        self._restore_signal_handlers()
        if signum == signal.SIGINT:
            raise KeyboardInterrupt
        raise SystemExit(128 + signum)

    def _emit_heartbeat(self, status: str) -> None:
        if not self.heartbeat_path:
            return
        try:
            write_heartbeat(
                self.heartbeat_path,
                {
                    "writer_id": self.writer_id,
                    "stage": self.stage_name,
                    "status": status,
                    "output_jsonl": self.path,
                    "total_done": self.initial_done_count + self._written_this_run,
                    "written_this_run": self._written_this_run,
                    "repaired_tail_bytes": self._repaired_tail_bytes,
                    "sync_count": self._sync_count,
                },
            )
        except OSError:
            pass

    def write_record(self, obj: Dict[str, Any]) -> None:
        line = json.dumps(obj, ensure_ascii=False) + "\n"
        with self._lock:
            if self._fp is None:
                raise RuntimeError("Writer is not open")
            self._fp.write(line)
            self._pending_rows += 1
            self._written_this_run += 1
            now = time.monotonic()
            if (
                self._pending_rows >= self.flush_every_rows
                or (now - self._last_sync_mono) >= self.flush_every_sec
            ):
                self._sync_locked("running")

    def _sync_locked(self, status: str) -> None:
        if self._fp is not None:
            self._fp.flush()
            try:
                os.fsync(self._fp.fileno())
            except OSError:
                pass
            self._pending_rows = 0
            self._last_sync_mono = time.monotonic()
            self._sync_count += 1
        self._emit_heartbeat(status)

    def sync(self, status: str = "running") -> None:
        with self._lock:
            self._sync_locked(status)

    def __exit__(self, exc_type: Any, _exc_val: Any, _exc_tb: Any) -> None:
        try:
            final_status = "completed" if exc_type is None else f"interrupted:{getattr(exc_type, '__name__', 'err')}"
            with self._lock:
                self._sync_locked(final_status)
                if self._fp is not None:
                    self._fp.close()
                    self._fp = None
        finally:
            self._restore_signal_handlers()


def strip_thinking_tags(text: str) -> str:
    cleaned = re.sub(r"<think>.*?</think>", "", text or "", flags=re.S)
    cleaned = re.sub(r"<\|channel>thought.*?<channel\|>", "", cleaned, flags=re.S)
    return cleaned.strip()


def vllm_chat_completion(
    endpoint: str,
    model_name: str,
    messages: List[Dict[str, str]],
    *,
    temperature: float = 0.2,
    max_tokens: int = 256,
    enable_thinking: Optional[bool] = False,
    timeout_sec: float = 60.0,
    retries: int = 3,
    api_key: Optional[str] = None,
) -> str:
    """
    Concurrent OpenAI-compatible vLLM chat client with automatic exponential backoff retries and
    thinking-tag stripping.
    """
    payload: Dict[str, Any] = {
        "model": model_name,
        "messages": messages,
        "temperature": temperature,
        "max_tokens": max_tokens,
    }
    if enable_thinking is False:
        payload["extra_body"] = {"chat_template_kwargs": {"enable_thinking": False}}

    headers = {"Content-Type": "application/json"}
    if api_key:
        headers["Authorization"] = f"Bearer {api_key}"

    url = endpoint.rstrip("/") + "/v1/chat/completions"
    body_bytes = json.dumps(payload).encode("utf-8")

    last_err: Optional[Exception] = None
    for attempt in range(max(1, retries)):
        try:
            req = urllib.request.Request(url, data=body_bytes, headers=headers, method="POST")
            with urllib.request.urlopen(req, timeout=timeout_sec) as resp:
                resp_obj = json.loads(resp.read().decode("utf-8"))
            raw = resp_obj["choices"][0]["message"]["content"]
            return strip_thinking_tags(raw)
        except (urllib.error.URLError, TimeoutError, json.JSONDecodeError, KeyError, OSError) as exc:
            last_err = exc
            if attempt + 1 < retries:
                time.sleep(min(4.0, 0.5 * (2**attempt)))
    raise RuntimeError(f"vLLM request to {url} failed after {retries} attempts: {last_err}") from last_err


def find_latest_hf_checkpoint(checkpoint_dir: str) -> Optional[str]:
    """
    Finds the highest-step valid HuggingFace `checkpoint-<step>` directory on Drive for
    seamless auto-resume after Colab VM preemption.
    """
    if not checkpoint_dir or not os.path.isdir(checkpoint_dir):
        return None
    best_step = -1
    best_path: Optional[str] = None
    for entry in os.listdir(checkpoint_dir):
        m = re.fullmatch(r"checkpoint-(\d+)", entry)
        if not m:
            continue
        full = os.path.join(checkpoint_dir, entry)
        if not os.path.isdir(full):
            continue
        has_marker = any(
            os.path.exists(os.path.join(full, marker))
            for marker in ("trainer_state.json", "adapter_config.json", "adapter_model.safetensors", "optimizer.pt")
        )
        if not has_marker:
            continue
        step = int(m.group(1))
        if step > best_step:
            best_step = step
            best_path = full
    return best_path


def detect_gpu_arch_tag() -> str:
    """
    Detects local CUDA compute capability (e.g. `sm80`, `sm120`) for arch-keyed `llama.cpp`
    binary tarball caching on Google Drive.
    """
    try:
        out = subprocess.check_output(
            ["nvidia-smi", "--query-gpu=compute_cap", "--format=csv,noheader"],
            stderr=subprocess.DEVNULL,
            text=True,
            timeout=5,
        ).strip()
        if out:
            first = out.splitlines()[0].strip().replace(".", "")
            if first.isdigit():
                return f"sm{first}"
    except Exception:
        pass
    try:
        import torch

        if torch.cuda.is_available():
            major, minor = torch.cuda.get_device_capability(0)
            return f"sm{major}{minor}"
    except Exception:
        pass
    return "cpu"


def ensure_llama_cpp_bins(
    llama_src_dir: str,
    build_dir: str,
    cache_dir: str,
    *,
    arch_tag: Optional[str] = None,
    targets: Sequence[str] = (
        "llama-embedding",
        "llama-server",
        "llama-completion",
        "llama-imatrix",
        "llama-quantize",
    ),
) -> str:
    """
    Returns path to directory containing compiled `llama.cpp` CLI binaries.
    Checks `<cache_dir>/llama_bins_<arch>.tar.gz` + `.sha256` first; extracts in seconds on hit,
    otherwise compiles requested CMake targets and caches the tarball atomically to Drive.
    """
    tag = arch_tag or detect_gpu_arch_tag()
    bin_dir = os.path.join(build_dir, "bin")
    os.makedirs(bin_dir, exist_ok=True)
    os.makedirs(cache_dir, exist_ok=True)

    tar_path = os.path.join(cache_dir, f"llama_bins_{tag}.tar.gz")
    if verify_artifact_sha256(tar_path):
        with tarfile.open(tar_path, "r:gz") as tf:
            tf.extractall(bin_dir, filter="data")
        return bin_dir

    # Check if already built locally
    all_present = all(
        os.path.exists(os.path.join(bin_dir, t)) or os.path.exists(os.path.join(bin_dir, t + ".exe"))
        for t in targets
    )
    if not all_present:
        cmake_args = [
            "cmake",
            "-S",
            llama_src_dir,
            "-B",
            build_dir,
            "-DCMAKE_BUILD_TYPE=Release",
            "-DLLAMA_BUILD_SERVER=ON",
        ]
        if tag.startswith("sm"):
            cmake_args.extend(["-DGGML_CUDA=ON", f"-DCMAKE_CUDA_ARCHITECTURES={tag[2:]}"])
        subprocess.run(cmake_args, check=True)
        subprocess.run(
            ["cmake", "--build", build_dir, "--config", "Release", "-j", str(os.cpu_count() or 8), "--target", *targets],
            check=True,
        )

    part_tar = f"{tar_path}.part"
    with open(part_tar, "wb") as wf:
        with tarfile.open(fileobj=wf, mode="w:gz") as tf:
            for fname in sorted(os.listdir(bin_dir)):
                fpath = os.path.join(bin_dir, fname)
                if os.path.isfile(fpath):
                    tf.add(fpath, arcname=fname)
        wf.flush()
        os.fsync(wf.fileno())
    os.replace(part_tar, tar_path)
    write_sha256_sidecar(tar_path)
    return bin_dir
