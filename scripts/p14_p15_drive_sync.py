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

import base64
import datetime
import gzip
import hashlib
import importlib
import importlib.metadata
import importlib.util
import json
import os
import re
import shutil
import signal
import subprocess
import sys
import tarfile
import tempfile
import threading
import time
import urllib.error
import urllib.request
from collections import deque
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
    id_field: Optional[str] = None,
    repair_primary: bool = True,
) -> Tuple[List[Dict[str, Any]], Set[Any]]:
    """
    Loads valid JSON objects across one or more JSONL paths, repairing a truncated tail on the
    primary path if `repair_primary=True` and never crashing on corrupt trailing fragments.
    """
    if key_fn is None and id_field:
        field_name = str(id_field)
        key_fn = lambda obj: obj.get(field_name)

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
        fsync_every_lines: Optional[int] = None,
        flush_every_sec: float = 30.0,
        heartbeat_path: Optional[str] = None,
        stage_name: str = "",
        initial_done_count: int = 0,
    ) -> None:
        if writer_id:
            assert_single_writer_path(path, writer_id)
        if fsync_every_lines is not None:
            flush_every_rows = fsync_every_lines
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
    if "</think>" in cleaned and "<think>" not in cleaned:
        cleaned = cleaned.split("</think>", 1)[1]
    if "<channel|>" in cleaned and "<|channel>thought" not in cleaned:
        cleaned = cleaned.split("<channel|>", 1)[1]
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
        payload["chat_template_kwargs"] = {"enable_thinking": False}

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


def build_llama_cpp_cmake_args(
    llama_src_dir: str,
    build_dir: str,
    arch_tag: str,
) -> List[str]:
    args = [
        "cmake",
        "-S",
        llama_src_dir,
        "-B",
        build_dir,
        "-DCMAKE_BUILD_TYPE=Release",
        "-DBUILD_SHARED_LIBS=OFF",
        "-DLLAMA_BUILD_TESTS=OFF",
        "-DLLAMA_OPENSSL=OFF",
        "-DLLAMA_BUILD_SERVER=ON",
    ]
    if arch_tag.startswith("sm"):
        args.extend(["-DGGML_CUDA=ON", f"-DCMAKE_CUDA_ARCHITECTURES={arch_tag[2:]}"])
    return args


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
    runner_fn: Optional[Callable[[List[str]], Any]] = None,
) -> str:
    """
    Returns path to directory containing compiled static `llama.cpp` CLI binaries.
    Checks `<cache_dir>/llama_bins_<arch>.tar.gz` + `.sha256` first; extracts in seconds on hit
    with `chmod +x`, otherwise compiles static targets and caches the tarball atomically to Drive.
    """
    tag = arch_tag or detect_gpu_arch_tag()
    bin_dir = os.path.join(build_dir, "bin")
    os.makedirs(bin_dir, exist_ok=True)
    os.makedirs(cache_dir, exist_ok=True)

    def _chmod_execs() -> None:
        if os.name != "nt":
            for fname in os.listdir(bin_dir):
                fpath = os.path.join(bin_dir, fname)
                if os.path.isfile(fpath):
                    try:
                        os.chmod(fpath, 0o755)
                    except OSError:
                        pass

    tar_path = os.path.join(cache_dir, f"llama_bins_{tag}.tar.gz")
    if verify_artifact_sha256(tar_path):
        with tarfile.open(tar_path, "r:gz") as tf:
            tf.extractall(bin_dir, filter="data")
        _chmod_execs()
        return bin_dir

    exec_fn = runner_fn or (lambda cmd: subprocess.run(cmd, check=True))
    all_present = all(
        os.path.exists(os.path.join(bin_dir, t)) or os.path.exists(os.path.join(bin_dir, t + ".exe"))
        for t in targets
    )
    if not all_present:
        cmake_args = build_llama_cpp_cmake_args(llama_src_dir, build_dir, tag)
        exec_fn(cmake_args)
        exec_fn(
            ["cmake", "--build", build_dir, "--config", "Release", "-j", str(os.cpu_count() or 8), "--target", *targets]
        )

    target_set = set(targets)
    part_tar = f"{tar_path}.part"
    with open(part_tar, "wb") as wf:
        with tarfile.open(fileobj=wf, mode="w:gz") as tf:
            for fname in sorted(os.listdir(bin_dir)):
                fpath = os.path.join(bin_dir, fname)
                if not os.path.isfile(fpath):
                    continue
                stem = fname[:-4] if fname.endswith(".exe") else fname
                if stem in target_set or ".so" in fname or fname.endswith(".dll"):
                    tf.add(fpath, arcname=fname)
        wf.flush()
        os.fsync(wf.fileno())
    os.replace(part_tar, tar_path)
    write_sha256_sidecar(tar_path)
    return bin_dir


def verify_exact_file(path: str, expected_bytes: int, expected_sha256: str) -> bool:
    return (
        os.path.isfile(path)
        and os.path.getsize(path) == expected_bytes
        and compute_sha256(path) == expected_sha256.lower()
    )


def print_disk_usage(tag: str = "DISK", path: str = "/content") -> None:
    target = path if os.path.exists(path) else os.getcwd()
    try:
        du = shutil.disk_usage(target)
        print(
            f"[{tag}] {target}: free={du.free / (1024**3):.1f} GiB / total={du.total / (1024**3):.1f} GiB "
            f"(used={du.used / (1024**3):.1f} GiB)"
        )
    except OSError:
        pass


class LoggedCalledProcessError(subprocess.CalledProcessError):
    """CalledProcessError whose string representation includes captured tail output."""

    def __str__(self) -> str:
        base = super().__str__()
        if self.output:
            return f"{base}\n--- Subprocess output tail (last 60 lines) ---\n{str(self.output).rstrip()}"
        return base


def run_logged_subprocess(
    cmd: Sequence[str],
    *,
    env: Optional[Dict[str, str]] = None,
    cwd: Optional[str] = None,
) -> int:
    """
    Runs a child process while streaming merged stdout/stderr line-by-line with flush=True,
    injecting PYTHONUNBUFFERED=1, and attaching the last 60 lines to CalledProcessError on failure.
    """
    child_env = dict(os.environ if env is None else env)
    child_env["PYTHONUNBUFFERED"] = "1"
    tail_lines: deque[str] = deque(maxlen=60)
    with subprocess.Popen(
        cmd,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
        bufsize=1,
        env=child_env,
        cwd=cwd,
    ) as proc:
        assert proc.stdout is not None
        for line in proc.stdout:
            print(line, end="", flush=True)
            tail_lines.append(line)
        rc = proc.wait()
    if rc != 0:
        raise LoggedCalledProcessError(rc, list(cmd), output="".join(tail_lines))
    return 0


def evict_hf_model_cache(model_id: str, hf_home: Optional[str] = None) -> int:
    """
    Deletes a HuggingFace model snapshot cache (`<root>/hub/models--org--repo` or flat
    `<root>/models--org--repo`) across all common HF cache roots to keep Colab local SSD
    well below ENOSPC.
    """
    if not model_id or "/" not in model_id:
        return 0
    raw_roots = [
        hf_home,
        os.environ.get("HF_HUB_CACHE"),
        os.environ.get("HUGGINGFACE_HUB_CACHE"),
        os.environ.get("HF_HOME"),
        "/content/hf_cache",
        os.path.expanduser("~/.cache/huggingface"),
    ]
    roots: List[str] = []
    seen_roots: Set[str] = set()
    for r in raw_roots:
        rs = (r or "").strip()
        if not rs:
            continue
        abs_r = os.path.abspath(rs)
        norm_r = os.path.normcase(abs_r)
        if norm_r not in seen_roots:
            seen_roots.add(norm_r)
            roots.append(abs_r)

    container_dirs: List[str] = []
    seen_containers: Set[str] = set()
    for root in roots:
        for cand_container in (os.path.join(root, "hub"), root):
            abs_c = os.path.abspath(cand_container)
            norm_c = os.path.normcase(abs_c)
            if norm_c not in seen_containers:
                seen_containers.add(norm_c)
                container_dirs.append(abs_c)

    target_lower = ("models--" + model_id.replace("/", "--")).lower()
    matched_dirs: List[str] = []
    seen_targets: Set[str] = set()
    for cdir in container_dirs:
        if not os.path.isdir(cdir):
            continue
        try:
            entries = sorted(os.listdir(cdir))
        except OSError:
            continue
        for name in entries:
            if name.lower() != target_lower:
                continue
            sub = os.path.join(cdir, name)
            if not os.path.isdir(sub):
                continue
            abs_sub = os.path.abspath(sub)
            norm_sub = os.path.normcase(abs_sub)
            if norm_sub not in seen_targets:
                seen_targets.add(norm_sub)
                matched_dirs.append(abs_sub)

    freed = 0
    for target_dir in matched_dirs:
        dir_freed = 0
        for dirpath, _dnames, fnames in os.walk(target_dir, followlinks=False):
            for fn in fnames:
                fp = os.path.join(dirpath, fn)
                if not os.path.islink(fp):
                    try:
                        dir_freed += os.path.getsize(fp)
                    except OSError:
                        pass
        shutil.rmtree(target_dir, ignore_errors=True)
        freed += dir_freed
        print(f"[CACHE EVICT] Removed {target_dir} (~{dir_freed / (1024**3):.2f} GiB)")
    print_disk_usage("DISK AFTER EVICT")
    return freed


def evict_local_path(path: str, label: str = "TMP") -> None:
    if os.path.isdir(path):
        shutil.rmtree(path, ignore_errors=True)
        print(f"[CLEANUP {label}] Removed directory {path}")
    elif os.path.isfile(path):
        try:
            os.remove(path)
            print(f"[CLEANUP {label}] Removed file {path}")
        except OSError:
            pass
    print_disk_usage("DISK AFTER CLEANUP")


def write_done_flag(
    sync_root: str,
    writer_id: str,
    flag_name: str,
    payload: Dict[str, Any],
    *,
    limit: int = 0,
    err_count: int = 0,
) -> bool:
    """
    Writes single-writer isolated `<writer_id>_*.json` completion marker ONLY on full clean runs
    (`limit == 0` and `err_count == 0`) so `--limit` smoke tests never poison Drive state.
    """
    assert_single_writer_path(os.path.join(sync_root, flag_name), writer_id)
    if limit > 0 or err_count > 0:
        print(f"[FLAG SKIP] {flag_name} not written (limit={limit}, err_count={err_count})")
        return False
    data = dict(payload)
    data.setdefault("updated_at", utc_now_iso())
    atomic_write_json(os.path.join(sync_root, flag_name), data, write_sha256=False)
    print(f"[FLAG WRITTEN] {flag_name}")
    return True


def wait_for_peer_file(path: str, desc: str, poll_sec: float = 20.0) -> None:
    if os.path.exists(path):
        return
    print(f"[PEER WAIT] Waiting for peer artifact {desc}: {path} ...")
    while not os.path.exists(path):
        time.sleep(poll_sec)
    print(f"[PEER WAIT] Detected {path}!")


def stage_verified_db_from_sync(
    sync_root: str,
    local_db: str,
    *,
    expected_bytes: int,
    expected_sha256: str,
    expected_gz_sha256: str,
) -> str:
    if verify_exact_file(local_db, expected_bytes, expected_sha256):
        return local_db
    drive_db = os.path.join(sync_root, os.path.basename(local_db))
    drive_gz = os.path.join(sync_root, os.path.basename(local_db) + ".gz")
    if os.path.isfile(drive_db) and os.path.getsize(drive_db) == expected_bytes:
        atomic_copy_file(drive_db, local_db, write_sha256=False)
    elif os.path.isfile(drive_gz):
        gz_sha = compute_sha256(drive_gz)
        if gz_sha != expected_gz_sha256:
            raise RuntimeError(
                f"{os.path.basename(drive_gz)} SHA-256 mismatch: expected {expected_gz_sha256}, got {gz_sha}"
            )
        part_db = local_db + ".part"
        print(f"[DB STAGE] Decompressing verified {drive_gz} -> {local_db} ...")
        with gzip.open(drive_gz, "rb") as rf, open(part_db, "wb") as wf:
            shutil.copyfileobj(rf, wf, length=4 * 1024 * 1024)
            wf.flush()
            os.fsync(wf.fileno())
        os.replace(part_db, local_db)
    else:
        raise FileNotFoundError(
            f"未在 {sync_root} 找到 {os.path.basename(local_db)}(.gz) (gz_sha256={expected_gz_sha256[:12]}...)！"
        )
    if not verify_exact_file(local_db, expected_bytes, expected_sha256):
        raise RuntimeError(f"Staged DB failed SHA-256 check: expected {expected_sha256}")
    print(f"[DB STAGE] Verified {local_db} ({expected_bytes:,} B, sha256={expected_sha256[:12]}...)")
    return local_db


class VllmServerGuard:
    """Manages local vLLM OpenAI server process lifecycle with tail-log diagnostics on failure."""

    _PTX_MISMATCH_MARKERS = (
        "cudaErrorUnsupportedPtxVersion",
        "unsupported toolchain",
        "_vllm_fa2_C",
        "no kernel image is available",
    )

    def __init__(
        self,
        model: str,
        *,
        port: int = 8000,
        log_prefix: str = "vllm",
        extra_args: Optional[List[str]] = None,
        gpu_memory_utilization: float = 0.90,
        max_model_len: int = 4096,
        max_num_seqs: int = 128,
        log_dir: str = "/content",
        popen_fn: Optional[Callable[..., Any]] = None,
        health_check_fn: Optional[Callable[[], bool]] = None,
        poll_interval: float = 3.0,
    ) -> None:
        self.model = model
        self.port = port
        self.log_prefix = log_prefix
        self.extra_args = list(extra_args or [])
        self.gpu_memory_utilization = gpu_memory_utilization
        self.max_model_len = max_model_len
        self.max_num_seqs = max_num_seqs
        self.log_dir = log_dir
        self.popen_fn = popen_fn
        self.health_check_fn = health_check_fn
        self.poll_interval = poll_interval
        self.proc: Optional[Any] = None
        self.log_fp = None
        self.last_log_tail: str = ""
        self.active_extra_args: List[str] = list(self.extra_args)

    def _tail_log(self, log_path: str, lines: int = 120) -> str:
        try:
            max_bytes = 256 * 1024
            with open(log_path, "rb") as rf:
                rf.seek(0, os.SEEK_END)
                size = rf.tell()
                if size > max_bytes:
                    rf.seek(size - max_bytes, os.SEEK_SET)
                else:
                    rf.seek(0, os.SEEK_SET)
                full_text = rf.read().decode("utf-8", errors="replace")
            self.last_log_tail = full_text
            if full_text:
                if "Process manager" in full_text:
                    pre, post = full_text.split("Process manager", 1)
                    pre_lines = pre.splitlines()[-80:]
                    post_lines = ("Process manager" + post).splitlines()[-15:]
                    snippet = "\n".join([*pre_lines, "--- ... ---", *post_lines])
                else:
                    snippet = "\n".join(full_text.splitlines()[-lines:])
                if snippet:
                    print(f"[vLLM LOG TAIL {log_path}]\n{snippet}")
            return full_text
        except OSError:
            self.last_log_tail = ""
            return ""

    def _default_health_check(self) -> bool:
        health = f"http://127.0.0.1:{self.port}/health"
        try:
            with urllib.request.urlopen(health, timeout=3.0) as r:
                return r.status == 200
        except Exception:
            return False

    @staticmethod
    def _strip_arg_with_value(args: Sequence[str], flag: str) -> List[str]:
        out: List[str] = []
        skip_next = False
        for a in args:
            if skip_next:
                skip_next = False
                continue
            if a == flag:
                skip_next = True
                continue
            if a.startswith(flag + "="):
                continue
            out.append(a)
        return out

    def _start_once(self, run_extra_args: List[str], log_path: str, timeout_sec: float) -> Tuple[bool, str]:
        os.makedirs(os.path.dirname(os.path.abspath(log_path)), exist_ok=True)
        self.log_fp = open(log_path, "w", encoding="utf-8")
        self.active_extra_args = list(run_extra_args)
        cmd = [
            sys.executable,
            "-m",
            "vllm.entrypoints.openai.api_server",
            "--model",
            self.model,
            "--host",
            "127.0.0.1",
            "--port",
            str(self.port),
            "--dtype",
            "bfloat16",
            "--max-model-len",
            str(self.max_model_len),
            "--gpu-memory-utilization",
            str(self.gpu_memory_utilization),
            "--trust-remote-code",
        ]
        if not any(a == "--max-num-seqs" or a.startswith("--max-num-seqs=") for a in run_extra_args):
            cmd.extend(["--max-num-seqs", str(self.max_num_seqs)])
        cmd.extend(run_extra_args)
        print(f"[vLLM] Launching {self.model} on 127.0.0.1:{self.port} (args={run_extra_args}, log={log_path}) ...")
        spawn = self.popen_fn or subprocess.Popen
        self.proc = spawn(cmd, stdout=self.log_fp, stderr=subprocess.STDOUT)
        check_health = self.health_check_fn or self._default_health_check
        t0 = time.time()
        while time.time() - t0 < timeout_sec:
            if self.proc.poll() is not None:
                rc = self.proc.returncode
                self.stop()
                print(f"[vLLM WARN] {self.model} exited early (rc={rc}).")
                tail = self._tail_log(log_path, lines=120)
                return False, tail
            if check_health():
                print(f"[vLLM] Ready: {self.model} on 127.0.0.1:{self.port}")
                return True, ""
            if self.poll_interval > 0:
                time.sleep(self.poll_interval)
        print(f"[vLLM WARN] Timed out after {timeout_sec}s starting {self.model}")
        self.stop()
        tail = self._tail_log(log_path, lines=120)
        return False, tail

    def start(self, timeout_sec: float = 900.0) -> bool:
        cur_args = list(self.extra_args)
        log_path = os.path.join(self.log_dir, f"{self.log_prefix}_{self.port}.log")
        ok, tail = self._start_once(cur_args, log_path, timeout_sec)
        if ok:
            return True

        if (
            "--language-model-only" in cur_args
            and "unrecognized arguments" in tail
            and "--language-model-only" in tail
        ):
            cur_args = [a for a in cur_args if a != "--language-model-only"]
            print("[vLLM RETRY] Stripping unsupported --language-model-only and retrying ...")
            ok, tail = self._start_once(
                cur_args,
                os.path.join(self.log_dir, f"{self.log_prefix}_{self.port}_nolmo.log"),
                timeout_sec,
            )
            if ok:
                return True

        m_seqs = re.search(r"lower max_num_seqs to at most\s+(\d+)", tail)
        if m_seqs:
            safe_seqs = max(16, min(64, int(m_seqs.group(1))))
            cur_args = [*self._strip_arg_with_value(cur_args, "--max-num-seqs"), "--max-num-seqs", str(safe_seqs)]
            print(f"[vLLM RETRY] Clamping --max-num-seqs -> {safe_seqs} ...")
            ok, tail = self._start_once(
                cur_args,
                os.path.join(self.log_dir, f"{self.log_prefix}_{self.port}_seqs{safe_seqs}.log"),
                timeout_sec,
            )
            if ok:
                return True

        if "--attention-backend" not in cur_args and any(m in tail for m in self._PTX_MISMATCH_MARKERS):
            for backend in ("TRITON_ATTN", "FLASHINFER"):
                print(
                    f"[vLLM RETRY] Detected CUDA PTX / FA2 driver mismatch; retrying with --attention-backend {backend} ..."
                )
                ok, tail = self._start_once(
                    [*cur_args, "--attention-backend", backend],
                    os.path.join(self.log_dir, f"{self.log_prefix}_{self.port}_{backend.lower()}.log"),
                    timeout_sec,
                )
                if ok:
                    return True

        return False

    def stop(self) -> None:
        if self.proc is not None and self.proc.poll() is None:
            print(f"[vLLM] Stopping {self.model} ...")
            self.proc.terminate()
            try:
                self.proc.wait(timeout=20)
            except Exception:
                self.proc.kill()
        self.proc = None
        if self.log_fp is not None:
            try:
                self.log_fp.flush()
            except OSError:
                pass
            try:
                self.log_fp.close()
            except OSError:
                pass
            self.log_fp = None
        if self.poll_interval > 0:
            time.sleep(min(1.5, self.poll_interval))


def get_colab_secret_or_env(names: Sequence[str]) -> str:
    for n in names:
        val = (os.environ.get(n) or "").strip()
        if val:
            return val
    try:
        from google.colab import userdata  # type: ignore

        for n in names:
            try:
                val = (userdata.get(n) or "").strip()
                if val:
                    return val
            except Exception:
                continue
    except ImportError:
        pass
    return ""


def ensure_drive_mounted(sync_root: str) -> None:
    raw_norm = (sync_root or "").strip().replace("\\", "/")
    norm = os.path.abspath(sync_root).replace("\\", "/")
    is_drive_path = (
        raw_norm == "/content/drive"
        or raw_norm.startswith("/content/drive/")
        or norm == "/content/drive"
        or norm.startswith("/content/drive/")
    )
    if is_drive_path:
        if not os.path.ismount("/content/drive"):
            try:
                from google.colab import drive  # type: ignore

                drive.mount("/content/drive")
            except ImportError:
                pass
        if not os.path.ismount("/content/drive"):
            raise RuntimeError(
                f"Google Drive is NOT mounted at /content/drive (sync_root={sync_root}). "
                "Refusing to write checkpoints into ephemeral container storage!"
            )


def ensure_hf_token(allow_missing: bool = False) -> str:
    tok = get_colab_secret_or_env(("HF_TOKEN", "HUGGING_FACE_HUB_TOKEN", "HF_API_TOKEN"))
    if tok:
        os.environ["HF_TOKEN"] = tok
        os.environ["HUGGING_FACE_HUB_TOKEN"] = tok
        return tok
    if not allow_missing:
        raise RuntimeError(
            "Missing HF_TOKEN (required for gated google/embeddinggemma-2, google/gemma-4-*, "
            "and openlanguagedata/flores_plus). Configure Colab Secret 'HF_TOKEN' or export HF_TOKEN."
        )
    return ""


def git_auth_prefix_args(token: Optional[str] = None) -> List[str]:
    tok = token if token is not None else get_colab_secret_or_env(("GITHUB_TOKEN", "GH_TOKEN"))
    if not tok:
        return ["git"]
    b64 = base64.b64encode(f"x-access-token:{tok}".encode("ascii")).decode("ascii")
    return ["git", "-c", f"http.https://github.com/.extraheader=AUTHORIZATION: basic {b64}"]


def sync_github_repo(
    repo_url: str,
    repo_dir: str,
    *,
    with_submodules: bool = False,
    token: Optional[str] = None,
) -> str:
    git_cmd = git_auth_prefix_args(token=token)
    if not os.path.isdir(os.path.join(repo_dir, ".git")):
        print(f"[GIT] Cloning {repo_url} (submodules={with_submodules}) -> {repo_dir}")
        clone_args = [*git_cmd, "clone", "--depth", "1"]
        if with_submodules:
            try:
                subprocess.run([*clone_args, "--recurse-submodules", "--shallow-submodules", repo_url, repo_dir], check=True)
            except subprocess.CalledProcessError:
                print("[GIT WARN] Shallow submodule clone failed; retrying standard clone + submodule init...")
                if os.path.isdir(repo_dir):
                    shutil.rmtree(repo_dir, ignore_errors=True)
                subprocess.run([*clone_args, repo_url, repo_dir], check=True)
                subprocess.run(["git", "-C", repo_dir, "submodule", "update", "--init", "--recursive"], check=True)
        else:
            subprocess.run([*clone_args, repo_url, repo_dir], check=True)
    else:
        print(f"[GIT] Fetching latest origin/main in {repo_dir}")
        subprocess.run([*git_cmd, "-C", repo_dir, "fetch", "origin", "main", "--depth", "1"], check=True)
        subprocess.run(["git", "-C", repo_dir, "checkout", "-f", "FETCH_HEAD"], check=True)
        if with_submodules:
            try:
                subprocess.run(["git", "-C", repo_dir, "submodule", "update", "--init", "--recursive", "--depth", "1"], check=True)
            except subprocess.CalledProcessError:
                subprocess.run(["git", "-C", repo_dir, "submodule", "update", "--init", "--recursive"], check=True)

    head = subprocess.check_output(["git", "-C", repo_dir, "rev-parse", "--short", "HEAD"], text=True).strip()
    print(f"[GIT] Active commit: {head}")
    return head


def inspect_torch_cuda_environment(torch_mod: Any = None) -> Dict[str, Any]:
    info: Dict[str, Any] = {
        "installed": False,
        "torch_version": None,
        "cuda_version": None,
        "capability": None,
        "arch_list": [],
        "supports_device_arch": False,
        "pinned_packages": {},
    }
    try:
        if torch_mod is None:
            import torch as torch_mod  # type: ignore

        info["installed"] = True
        info["torch_version"] = str(getattr(torch_mod, "__version__", ""))
        ver_obj = getattr(torch_mod, "version", None)
        info["cuda_version"] = getattr(ver_obj, "cuda", None) if ver_obj is not None else None
        for pkg_name in ("torch", "torchvision", "torchaudio"):
            try:
                info["pinned_packages"][pkg_name] = importlib.metadata.version(pkg_name)
            except importlib.metadata.PackageNotFoundError:
                pass
        if info["torch_version"] and "torch" not in info["pinned_packages"]:
            info["pinned_packages"]["torch"] = info["torch_version"]

        cuda_obj = getattr(torch_mod, "cuda", None)
        if cuda_obj is not None and cuda_obj.is_available():
            cap = cuda_obj.get_device_capability(0)
            arch = f"sm_{cap[0]}{cap[1]}"
            arch_list = list(cuda_obj.get_arch_list()) if hasattr(cuda_obj, "get_arch_list") else []
            info["capability"] = arch
            info["arch_list"] = arch_list
            info["supports_device_arch"] = (not arch_list) or any(arch in a for a in arch_list)
        elif info["cuda_version"]:
            info["supports_device_arch"] = True
    except ImportError:
        pass
    return info


_TORCH_SUBPROCESS_PROBE = """
import importlib.metadata, json
info = {
    "installed": False,
    "torch_version": None,
    "cuda_version": None,
    "capability": None,
    "arch_list": [],
    "supports_device_arch": False,
    "pinned_packages": {},
}
try:
    import torch
    info["installed"] = True
    info["torch_version"] = str(getattr(torch, "__version__", ""))
    ver_obj = getattr(torch, "version", None)
    info["cuda_version"] = getattr(ver_obj, "cuda", None) if ver_obj is not None else None
    for pkg_name in ("torch", "torchvision", "torchaudio"):
        try:
            info["pinned_packages"][pkg_name] = importlib.metadata.version(pkg_name)
        except importlib.metadata.PackageNotFoundError:
            pass
    if info["torch_version"] and "torch" not in info["pinned_packages"]:
        info["pinned_packages"]["torch"] = info["torch_version"]
    cuda_obj = getattr(torch, "cuda", None)
    if cuda_obj is not None and cuda_obj.is_available():
        cap = cuda_obj.get_device_capability(0)
        arch = f"sm_{cap[0]}{cap[1]}"
        arch_list = list(cuda_obj.get_arch_list()) if hasattr(cuda_obj, "get_arch_list") else []
        info["capability"] = arch
        info["arch_list"] = arch_list
        info["supports_device_arch"] = (not arch_list) or any(arch in a for a in arch_list)
    elif info["cuda_version"]:
        info["supports_device_arch"] = True
except ImportError:
    pass
print(json.dumps(info))
""".strip()


def inspect_torch_cuda_subprocess(python_exe: str = sys.executable) -> Dict[str, Any]:
    """Inspects on-disk PyTorch/CUDA in a clean child interpreter (avoids stale sys.modules cache)."""
    out = subprocess.check_output([python_exe, "-c", _TORCH_SUBPROCESS_PROBE], text=True)
    return json.loads(out.strip().splitlines()[-1])


def resolve_transformers_install_spec(
    min_transformers: str = "5.6.0",
    *,
    vllm_requires: Optional[Sequence[str]] = None,
    trl_requires: Optional[Sequence[str]] = None,
) -> str:
    """Computes a transformers install spec respecting installed vllm/trl upper/exclusion caps."""
    importlib.invalidate_caches()
    req_lists: List[Sequence[str]] = []
    for pkg_name, provided in (("vllm", vllm_requires), ("trl", trl_requires)):
        if provided is not None:
            req_lists.append(provided)
        else:
            try:
                req_lists.append(importlib.metadata.requires(pkg_name) or [])
            except importlib.metadata.PackageNotFoundError:
                pass

    caps: List[str] = []
    for reqs in req_lists:
        for req in reqs:
            req_s = str(req).strip()
            if "extra ==" in req_s or "extra==" in req_s:
                continue
            head = req_s.split(";", 1)[0].strip()
            m = re.match(r"^transformers(?:\[[^\]]+\])?\s*(.*)$", head, re.IGNORECASE)
            if not m:
                continue
            spec_body = m.group(1).strip()
            if not spec_body:
                continue
            for part in spec_body.split(","):
                p = part.strip()
                if p and p.startswith(("<", "<=", "!=", "==", "~=")) and p not in caps:
                    caps.append(p)

    specifiers = [f">={min_transformers}", *caps]
    return "transformers" + ",".join(specifiers)


def write_torch_constraints_file(
    out_path: Optional[str] = None,
    *,
    env_info: Optional[Dict[str, Any]] = None,
) -> Optional[str]:
    info = env_info if env_info is not None else inspect_torch_cuda_environment()
    if not info.get("installed") or not info.get("supports_device_arch"):
        return None
    pins = info.get("pinned_packages") or {}
    if not pins:
        return None
    target = out_path or os.path.join(tempfile.gettempdir(), "dkapp_torch_constraints.txt")
    lines = [f"{k}=={v}" for k, v in sorted(pins.items()) if v]
    if not lines:
        return None
    atomic_write_text(target, "\n".join(lines) + "\n", write_sha256=False)
    print(
        f"[TORCH GUARD] Pinned {', '.join(lines)} (cuda={info.get('cuda_version')}, "
        f"cap={info.get('capability')}) -> {target}"
    )
    return target


def ensure_pip_packages(
    module_to_pkg: Dict[str, str],
    *,
    min_transformers: str = "5.6.0",
    runner_fn: Optional[Callable[[List[str]], Any]] = None,
    inspect_fn: Optional[Callable[[], Dict[str, Any]]] = None,
    find_spec_fn: Optional[Callable[[str], Any]] = None,
    dist_version_fn: Optional[Callable[[str], Optional[str]]] = None,
    constraint_path: Optional[str] = None,
) -> Dict[str, Any]:
    os.environ.setdefault("HF_HOME", "/content/hf_cache")
    os.makedirs(os.environ["HF_HOME"], exist_ok=True)
    importlib.invalidate_caches()

    run_cmd = runner_fn or (lambda cmd: subprocess.run(cmd, check=True))
    inspect = inspect_fn or inspect_torch_cuda_subprocess

    def _default_find_spec(mod_name: str) -> Any:
        try:
            return importlib.util.find_spec(mod_name)
        except (ImportError, ModuleNotFoundError, ValueError):
            return None

    def _default_dist_version(pkg_name: str) -> Optional[str]:
        importlib.invalidate_caches()
        try:
            return importlib.metadata.version(pkg_name)
        except importlib.metadata.PackageNotFoundError:
            return None

    find_spec = find_spec_fn or _default_find_spec
    dist_version = dist_version_fn or _default_dist_version

    pre_info = inspect()
    missing: List[str] = []
    for mod, pkg in module_to_pkg.items():
        if find_spec(mod) is None and pkg not in missing:
            missing.append(pkg)

    vllm_pkgs = [p for p in missing if re.match(r"^vllm([<>=!~\[; ].*)?$", p.strip(), re.I)]
    other_pkgs = [p for p in missing if p not in vllm_pkgs]

    if vllm_pkgs:
        print(
            "[SETUP] Phase 1: Installing vLLM with prebuilt binary wheels "
            f"(allowing torch patch alignment): {vllm_pkgs}"
        )
        run_cmd(
            [
                sys.executable,
                "-m",
                "pip",
                "install",
                "--disable-pip-version-check",
                "--progress-bar=off",
                "--prefer-binary",
                "--only-binary=vllm,numba,llvmlite",
                "--upgrade-strategy",
                "only-if-needed",
                *vllm_pkgs,
            ]
        )
        active_info = inspect()
        if pre_info.get("installed") and pre_info.get("supports_device_arch"):
            ok_cuda = (not pre_info.get("cuda_version")) or bool(active_info.get("cuda_version"))
            ok_arch = (not pre_info.get("capability")) or bool(active_info.get("supports_device_arch"))
            if not active_info.get("installed") or not ok_cuda or not ok_arch:
                raise RuntimeError(
                    f"CRITICAL: vLLM install broke CUDA/GPU arch compatibility! before={pre_info}, after={active_info}"
                )
    else:
        active_info = pre_info

    constraint_file = write_torch_constraints_file(out_path=constraint_path, env_info=active_info)
    pip_base = [
        sys.executable,
        "-m",
        "pip",
        "install",
        "--disable-pip-version-check",
        "--progress-bar=off",
        "--prefer-binary",
        "--upgrade-strategy",
        "only-if-needed",
    ]
    if constraint_file:
        pip_base.extend(["-c", constraint_file])

    if other_pkgs:
        print(f"[SETUP] Phase 2: Installing remaining packages (torch-protected={bool(constraint_file)}): {other_pkgs}")
        run_cmd([*pip_base, *other_pkgs])

    need_transformers_upgrade = False
    tf_ver = dist_version("transformers")
    if not tf_ver:
        need_transformers_upgrade = True
    else:
        cur = tuple(int(x) for x in re.findall(r"\d+", tf_ver)[:2])
        req = tuple(int(x) for x in re.findall(r"\d+", min_transformers)[:2])
        if cur < req:
            need_transformers_upgrade = True

    if need_transformers_upgrade:
        tf_spec = resolve_transformers_install_spec(min_transformers)
        print(f"[SETUP] Upgrading {tf_spec} (torch-protected={bool(constraint_file)}) ...")
        run_cmd([*pip_base, "-U", tf_spec])

    did_extra_upgrade = False
    if "datasets" in module_to_pkg or "datasets" in module_to_pkg.values():
        hf_hub_ver = dist_version("huggingface-hub")
        ds_ver = dist_version("datasets")
        if hf_hub_ver:
            hf_tup = tuple(int(x) for x in re.findall(r"\d+", hf_hub_ver)[:2])
            ds_tup = tuple(int(x) for x in re.findall(r"\d+", ds_ver)[:2]) if ds_ver else (0, 0)
            if hf_tup >= (2, 0) and ds_tup < (5, 2):
                print(
                    f"[SETUP] Upgrading datasets>=5.2.0 for huggingface-hub>={hf_hub_ver} compatibility "
                    f"(torch-protected={bool(constraint_file)}) ..."
                )
                run_cmd([*pip_base, "-U", "datasets>=5.2.0"])
                did_extra_upgrade = True

    if "sentence_transformers" in module_to_pkg or any(
        str(v).lower().startswith("sentence-transformers") for v in module_to_pkg.values()
    ):
        st_ver = dist_version("sentence-transformers")
        st_tup = tuple(int(x) for x in re.findall(r"\d+", st_ver)[:2]) if st_ver else (0, 0)
        if st_tup < (6, 1):
            print(
                f"[SETUP] Upgrading sentence-transformers>=6.1.0 (current={st_ver or 'missing'}) "
                f"for google/embeddinggemma-2 compatibility (torch-protected={bool(constraint_file)}) ..."
            )
            run_cmd([*pip_base, "-U", "sentence-transformers>=6.1.0"])
            did_extra_upgrade = True

    if pre_info.get("installed") and pre_info.get("supports_device_arch"):
        post_info = inspect() if (other_pkgs or need_transformers_upgrade or did_extra_upgrade) else active_info
        ok_cuda = (not pre_info.get("cuda_version")) or bool(post_info.get("cuda_version"))
        ok_arch = (not pre_info.get("capability")) or bool(post_info.get("supports_device_arch"))
        if (
            not post_info.get("installed")
            or not ok_cuda
            or not ok_arch
            or post_info.get("torch_version") != active_info.get("torch_version")
        ):
            raise RuntimeError(
                "CRITICAL: PyTorch wheel changed or lost CUDA compatibility during pip install! "
                f"before={active_info}, after={post_info}"
            )
        return post_info

    return inspect() if (other_pkgs or need_transformers_upgrade or did_extra_upgrade) else active_info
