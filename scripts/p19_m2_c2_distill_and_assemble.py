#!/usr/bin/env python3
"""
DKApp P19 Milestone 2 — Stage C2:
  - Carves out `p19_internal_val_multiline.jsonl` (n=90), `p19_eval_zh2da_flores.jsonl` (n=40),
    and `p19_internal_val_clean_50.jsonl` (n=50) FIRST and seals them from training.
  - Serial open-source dual-teacher distillation via vLLM 0.35.0:
      1. `Qwen/Qwen3.8-27B` (`DA->ZH` + `DA->ZH` glossary/floor + `DA->ZH` for `ZH->DA` source) -> evict HF cache
      2. `google/gemma-4-31B-it` (`DA->EN` + `DA->EN` for `EN->DA` source) -> evict HF cache
    (ZERO Gemini API, ZERO Hy-MT3 self-distillation, ZERO MetricX/COMET MBR).
  - Deterministic `p19_rule_pass` filtering, 1:1 `p19_common.select_glossary_and_exonyms` prompt alignment,
    `max_seq_len=1024` tokenization audit (`multiline in 25%..35%`, `A_lexicon <= 40%`, `C_real_ocr in 15%..20%`),
    6 provenance fields, 4D seed-grid matrix, retention audit, and 50-sample human inspection pack.
"""

from __future__ import annotations

import argparse
import concurrent.futures
import datetime
import gc
import json
import os
import random
import re
import shutil
import sqlite3
import subprocess
import sys
import time
import urllib.request
from collections import Counter
from pathlib import Path
from typing import Any, Dict, List, Mapping, Optional, Sequence, Set, Tuple

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import p17_mt_eval_fixes as mtf  # noqa: E402
import p18_common as p18c  # noqa: E402
import p19_common as p19c  # noqa: E402
import p19_m2_common as m2  # noqa: E402

HY_BOS_ID = 120000
HY_USER_ID = 120006
HY_ASSISTANT_ID = 120007
HY_EOS_ID = 120020

QWEN_MODEL_ID = "Qwen/Qwen3.8-27B"
GEMMA_MODEL_ID = "google/gemma-4-31B-it"

_THINK_RE = re.compile(r"<think>.*?</think>", re.DOTALL | re.IGNORECASE)
_BAD_WIKT_RE = re.compile(r"(?:\b(?:19|20)\d{2}\b.*,\s*(?:19|20)\d{2}|in the expression|\bcf\.\b|->)", re.IGNORECASE)
_BAD_WIKT_V2_RE = re.compile(
    r"(?:^\s*(?:1[789]|20)\d{2}\s*,|\b(?:19|20)\d{2}\b.*,\s*(?:19|20)\d{2}|"
    r"in the expression|\bcf\.\b|->|\u2192|quoted after|broadcast from|Den Danske Ordbog|"
    r"Translated by|Publikationer|Beretning|\bISBN\b|https?://|www\.|"
    r"\s/\s|\b(?:skjønt|vaatt|skulde|Mandinde|Oljehyr|kuns|veir)\b|"
    r"\([^)]*[“\"][A-Za-z][^”\"]+[”\"][^)]*\))",
    re.IGNORECASE,
)
_HTML_RESIDUAL_RE = re.compile(
    r"</?(?:underline|b|i|u|sup|sub|strong|em)\b[^>]*>|\b(?:underline|strong|em)>",
    re.IGNORECASE,
)
_REPEAT_ZH_SLASH_RE = re.compile(r"([\u4e00-\u9fff]{2,8})(?:\s*/\s*\1){2,}")
_EXCLUDED_GENERIC_LEMMAS: Set[str] = {
    "folk", "kort", "stille", "station", "ret", "skat", "plads", "forhold",
    "komme", "vand", "blive", "tage", "give", "holde", "spille", "gøre",
    "form", "side", "plan", "måde",
}


def strip_html_residuals(text: str) -> str:
    s = _HTML_RESIDUAL_RE.sub("", str(text or ""))
    lines = [re.sub(r"[ \t]{2,}", " ", ln).strip() for ln in s.splitlines()]
    return "\n".join(ln for ln in lines if ln).strip()


def is_clean_lexicon_pair(da_s: str, zh_s: str) -> bool:
    if not da_s or not zh_s:
        return False
    if _BAD_WIKT_V2_RE.search(da_s) or _BAD_WIKT_V2_RE.search(zh_s):
        return False
    return p18c.p19_rule_pass(_val_rules_basic, da_s, zh_s, "中文")

# Explicit Danish European Floor training templates (zero overlap with p19_floor_probe.jsonl)
_FLOOR_TEMPLATES: Tuple[Tuple[str, str, str], ...] = (
    ("Klinik Nord ligger på 1. sal tv. over for receptionen.", r"(?:2|二)\s*(?:楼|层)", r"(?:1|一)\s*(?:楼|层)"),
    ("Postkasserne er placeret i stuen ved bagindgangen.", r"(?:1|一)\s*(?:楼|层)", r"(?:0|零|地下)"),
    ("Kontoret på 2. sal har åbent mandag til fredag.", r"(?:3|三)\s*(?:楼|层)", r"(?:2|二)\s*(?:楼|层)"),
    ("Cykelparkering og teknikrum findes i kælderen.", r"(?:地下室|地下|负一)", r"(?:1|一)\s*(?:楼|层)"),
    ("Afdelingen befinder sig på 3. sal til højre for elevatoren.", r"(?:4|四)\s*(?:楼|层)", r"(?:3|三)\s*(?:楼|层)"),
    ("Køkkenet ligger i st. th. i den gamle bygning.", r"(?:1|一)\s*(?:楼|层)", r"(?:2|二)\s*(?:楼|层)"),
    ("Revisionsfirmaet holder til på 4. sal i erhvervshuset.", r"(?:5|五)\s*(?:楼|层)", r"(?:4|四)\s*(?:楼|层)"),
    ("Butikken i stuen sælger frisk brød hver morgen.", r"(?:1|一)\s*(?:楼|层)", r"(?:2|二)\s*(?:楼|层)"),
    ("Mødelokale B ligger på 1. sal, og toilettet er i kælderen.", r"(?=.*(?:2|二)\s*(?:楼|层))(?=.*(?:地下室|地下))", r"(?:3|三)\s*(?:楼|层)"),
    ("Opgang C:\nStuen: Modtagelse\n1. sal: Laboratorium\n2. sal: Administration", r"(?=.*(?:1|一)\s*(?:楼|层))(?=.*(?:2|二)\s*(?:楼|层))(?=.*(?:3|三)\s*(?:楼|层))", r"(?:4|四)\s*(?:楼|层)"),
    ("Tandplejen\n2. sal th.\nHusk sundhedskort ved ankomst.", r"(?:3|三)\s*(?:楼|层)", r"(?:2|二)\s*(?:楼|层)"),
    ("Kælder: Varmecentral\nSt. tv.: Gårdbutik\n1. sal: Tegnestue", r"(?=.*(?:地下室|地下))(?=.*(?:1|一)\s*(?:楼|层))(?=.*(?:2|二)\s*(?:楼|层))", r"(?:3|三)\s*(?:楼|层)"),
)

_FLOOR_NAMES = ("Sønder Alle", "Vestergade", "Nørrebrogade", "Østerport", "Bredgade", "Algade", "Torvegade", "Slotsgade")
_FLOOR_ORGS = ("Lægehus", "Tandklinik", "Borgerservice", "Fysioterapi", "Advokatkontor", "Boghandel", "Rådgivning", "Bibliotek")


def _generate_floor_variants_v2(decontam: m2.DecontaminationIndex, limit: int = 540) -> List[Dict[str, Any]]:
    rng_f = random.Random(20261225)
    out: List[Dict[str, Any]] = []
    seen: Set[str] = set()

    base_v2: Tuple[Tuple[str, str, str], ...] = _FLOOR_TEMPLATES + (
        ("Stuen: Reception og indskrivning\n1. sal: Venteværelse\n2. sal: Røntgenafdeling", r"(?=.*1\s*(?:楼|层))(?=.*2\s*(?:楼|层))(?=.*3\s*(?:楼|层))", r"(?:客厅|4\s*(?:楼|层))"),
        ("Stuen: Borgerservice\n1. sal: Pas og kørekort\n2. sal: Skat og folkeregister\n3. sal: Ledelse", r"(?=.*1\s*(?:楼|层))(?=.*2\s*(?:楼|层))(?=.*3\s*(?:楼|层))(?=.*4\s*(?:楼|层))", r"(?:客厅|5\s*(?:楼|层))"),
        ("Kælder: Cykelparkering\nStuen: Information\n1. sal: Lægekonsultation\n2. sal: Blodprøver", r"(?=.*地下室)(?=.*1\s*(?:楼|层))(?=.*2\s*(?:楼|层))(?=.*3\s*(?:楼|层))", r"(?:客厅|4\s*(?:楼|层))"),
        ("Opgang B, i st. mf. bor familien Jensen.", r"1\s*(?:楼|层)", r"(?:2\s*(?:楼|层)|0\s*(?:楼|层)|客厅)"),
        ("Pakken skal afleveres i st. tv. ved hoveddøren.", r"1\s*(?:楼|层)", r"(?:2\s*(?:楼|层)|0\s*(?:楼|层)|客厅)"),
        ("Klinikken i st. har indgang direkte fra gården.", r"1\s*(?:楼|层)", r"(?:2\s*(?:楼|层)|0\s*(?:楼|层)|客厅)"),
        ("Lejligheden på 2. sal mf. har udsigt over parken.", r"3\s*(?:楼|层)", r"(?:2\s*(?:楼|层)|4\s*(?:楼|层))"),
        ("Laboratoriet ligger på 3. sal th. i Opgang A.", r"4\s*(?:楼|层)", r"(?:3\s*(?:楼|层)|2\s*(?:楼|层))"),
    )
    for base_src, exp_re, forb_re in base_v2:
        nk = m2.norm_key(base_src)
        if nk not in seen and not decontam.has_text_leak(base_src):
            seen.add(nk)
            out.append({"src": base_src, "exp_re": exp_re, "forb_re": forb_re, "is_floor": True})

    patterns = [
        ("Stuen: {org}\n1. sal: Venteværelse\n2. sal: Administration", r"(?=.*1\s*(?:楼|层))(?=.*2\s*(?:楼|层))(?=.*3\s*(?:楼|层))", r"(?:客厅|4\s*(?:楼|层))"),
        ("Opgang {opg}:\nStuen: {org}\n2. sal: Mødelokaler\n3. sal: Kontorer", r"(?=.*1\s*(?:楼|层))(?=.*3\s*(?:楼|层))(?=.*4\s*(?:楼|层))", r"(?:客厅|2\s*(?:楼|层))"),
        ("Kælder: Arkiv\nStuen: Modtagelse\n1. sal: {org}\n2. sal: Klinik", r"(?=.*地下室)(?=.*1\s*(?:楼|层))(?=.*2\s*(?:楼|层))(?=.*3\s*(?:楼|层))", r"(?:客厅|4\s*(?:楼|层))"),
        ("{org} på {street} {num} ligger i st. {side}.", r"1\s*(?:楼|层)", r"(?:2\s*(?:楼|层)|0\s*(?:楼|层)|客厅)"),
        ("Henvendelse i st. hos {org}, {street} {num}, Opgang {opg}.", r"1\s*(?:楼|层)", r"(?:2\s*(?:楼|层)|0\s*(?:楼|层)|客厅)"),
        ("{org} på {street} {num} findes på 2. sal {side}.", r"3\s*(?:楼|层)", r"(?:2\s*(?:楼|层)|4\s*(?:楼|层))"),
        ("Afdelingen ved {street} {num} ligger på 3. sal {side}, Opgang {opg}.", r"4\s*(?:楼|层)", r"(?:3\s*(?:楼|层)|2\s*(?:楼|层))"),
        ("{org} ({street} {num}):\nIndgang i stuen.\nAfdeling på 2. sal {side}.", r"(?=.*1\s*(?:楼|层))(?=.*3\s*(?:楼|层))", r"(?:2\s*(?:楼|层)|客厅)"),
        ("Hos {org} på {street} {num} er receptionen på 1. sal og laboratoriet på 3. sal.", r"(?=.*2\s*(?:楼|层))(?=.*4\s*(?:楼|层))", r"(?:3\s*(?:楼|层)|1\s*(?:楼|层))"),
        ("Tandpleje og {org}\n3. sal {side}, {street} {num}\nCykelkælder i kælderen.", r"(?=.*4\s*(?:楼|层))(?=.*地下室)", r"(?:3\s*(?:楼|层)|2\s*(?:楼|层))"),
    ]
    nums = [12, 18, 24, 31, 45, 52, 64, 78, 86, 94]
    sides = ["tv.", "th.", "mf."]
    opgs = ["A", "B", "C"]
    combos = [
        (o, s, n, sd, op, p, er, fr)
        for o in _FLOOR_ORGS
        for s in _FLOOR_NAMES
        for n in nums[:6]
        for sd in sides
        for op in opg_list
        for p, er, fr in patterns
    ] if False else [
        (o, s, n, sd, op, p, er, fr)
        for o in _FLOOR_ORGS
        for s in _FLOOR_NAMES
        for n in nums[:6]
        for sd in sides
        for op in opgs
        for p, er, fr in patterns
    ]
    rng_f.shuffle(combos)
    for o, s, n, sd, op, p, er, fr in combos:
        if len(out) >= limit:
            break
        txt = p.format(org=o, street=s, num=n, side=sd, opg=op)
        nk = m2.norm_key(txt)
        if nk in seen or decontam.has_text_leak(txt):
            continue
        seen.add(nk)
        out.append({"src": txt, "exp_re": er, "forb_re": fr, "is_floor": True})
    return out


def _val_rules_basic(src: str, hyp: str, tl: str) -> bool:
    return m2.val_rules_basic(src, hyp, tl)


def _clean_teacher_output(raw: str) -> str:
    s = _THINK_RE.sub("", str(raw or "")).strip()
    # Strip surrounding quotes if model wrapped single output
    if len(s) >= 4 and ((s[0] == '"' and s[-1] == '"') or (s[0] == "“" and s[-1] == "”")):
        s = s[1:-1].strip()
    return s


def _start_vllm_server(model_id: str, port: int = 8000, vllm_py: str = "/content/vllm_venv/bin/python") -> Tuple[subprocess.Popen[Any], Any]:
    log_path = Path(f"/content/p19_work/vllm_{model_id.split('/')[-1]}.log")
    log_path.parent.mkdir(parents=True, exist_ok=True)
    log_f = open(log_path, "w", encoding="utf-8")
    cmd = [
        vllm_py, "-m", "vllm.entrypoints.openai.api_server",
        "--host", "127.0.0.1",
        "--port", str(port),
        "--model", model_id,
        "--trust-remote-code",
        "--dtype", "bfloat16",
        "--max-model-len", "4096",
        "--attention-backend", "TRITON_ATTN",
        "--gpu-memory-utilization", "0.88",
        "--max-num-seqs", "64",
    ]
    print(f"[C2 VLLM] Launching {model_id} on port {port}...", flush=True)
    proc = subprocess.Popen(cmd, stdout=log_f, stderr=subprocess.STDOUT)
    deadline = time.time() + 420
    while time.time() < deadline:
        if proc.poll() is not None:
            raise RuntimeError(f"vLLM server for {model_id} exited with code {proc.returncode}; see {log_path}")
        try:
            with urllib.request.urlopen(f"http://127.0.0.1:{port}/health", timeout=3) as r:
                if r.status == 200:
                    print(f"[C2 VLLM] {model_id} healthy!", flush=True)
                    return proc, log_f
        except Exception:
            pass
        time.sleep(3.0)
    proc.terminate()
    log_f.close()
    raise TimeoutError(f"vLLM server for {model_id} timed out")


def _stop_vllm_and_evict_hf(proc: subprocess.Popen[Any], log_f: Any, model_id: str) -> None:
    if proc.poll() is None:
        proc.terminate()
        try:
            proc.wait(timeout=30)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait(timeout=10)
    log_f.close()
    gc.collect()
    hf_dir = Path.home() / ".cache" / "huggingface" / "hub" / ("models--" + model_id.replace("/", "--"))
    if hf_dir.exists():
        shutil.rmtree(hf_dir, ignore_errors=True)
        print(f"[C2 EVICT] Removed HF cache: {hf_dir}", flush=True)


def _distill_via_vllm(
    *,
    model_id: str,
    tasks: Sequence[Dict[str, Any]],
    cache_path: Path,
    workers: int = 24,
    port: int = 8000,
) -> Dict[str, str]:
    existing = {str(r["id"]): str(r["output"]) for r in m2.load_jsonl_safe(cache_path) if r.get("id") and r.get("output")}
    pending = [t for t in tasks if str(t["id"]) not in existing]
    print(f"[C2 DISTILL {model_id}] total={len(tasks)}, cached={len(existing)}, pending={len(pending)}", flush=True)
    if not pending:
        return existing

    proc, log_f = _start_vllm_server(model_id, port=port)
    is_qwen = "qwen" in model_id.lower()
    url = f"http://127.0.0.1:{port}/v1/chat/completions"

    def _call(t: Mapping[str, Any]) -> Tuple[str, str]:
        body: Dict[str, Any] = {
            "model": model_id,
            "temperature": 0.0,
            "max_tokens": 512,
            "messages": [{"role": "user", "content": t["teacher_prompt"]}],
        }
        if is_qwen:
            body["chat_template_kwargs"] = {"enable_thinking": False}
        req = urllib.request.Request(
            url,
            data=json.dumps(body).encode("utf-8"),
            headers={"Content-Type": "application/json"},
        )
        for attempt in range(3):
            try:
                with urllib.request.urlopen(req, timeout=120) as resp:
                    res = json.loads(resp.read().decode("utf-8"))
                txt = _clean_teacher_output(res["choices"][0]["message"]["content"])
                return str(t["id"]), txt
            except Exception as exc:
                if attempt == 2:
                    print(f"[C2 WARN] {t['id']} failed: {exc}", file=sys.stderr)
                    return str(t["id"]), ""
                time.sleep(1.5 * (attempt + 1))
        return str(t["id"]), ""

    try:
        cache_path.parent.mkdir(parents=True, exist_ok=True)
        with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as ex, open(cache_path, "a", encoding="utf-8") as af:
            done_n = 0
            for tid, out in ex.map(_call, pending):
                if out:
                    existing[tid] = out
                    af.write(json.dumps({"id": tid, "model": model_id, "output": out}, ensure_ascii=False) + "\n")
                done_n += 1
                if done_n % 200 == 0 or done_n == len(pending):
                    af.flush()
                    print(f"[C2 DISTILL {model_id}] progress={done_n}/{len(pending)} ok={len(existing)}", flush=True)
    finally:
        _stop_vllm_and_evict_hf(proc, log_f, model_id)
    m2.write_sha256_sidecar(cache_path)
    return existing


def _teacher_prompt(src: str, tgt_lang: str, glossary: Sequence[Sequence[str]] = (), *, is_floor: bool = False) -> str:
    extra = ""
    if is_floor:
        extra = (
            "IMPORTANT Danish European floor & apartment address conventions:\n"
            "- 'stuen' / 'st.' = 1楼; line-initial directory heading 'Stuen:' = '1楼：' (NEVER translate as '客厅').\n"
            "- '1. sal' = 2楼, '2. sal' = 3楼, '3. sal' = 4楼, '4. sal' = 5楼, 'kælder'/'kælderen' = 地下室.\n"
            "- 'tv.' (til venstre) = 左侧, 'th.' (til højre) = 右侧, 'mf.' (midt for) = 中间/中户, 'Opgang A/B/C' = A/B/C单元. "
            "NEVER translate 'tv.'/'th.'/'mf.' as a floor number!\n"
        )
    if glossary:
        gl_lines = "\n".join(f"- {d} => {z}" for d, z in glossary)
        extra += f"Required glossary translations (use exact Chinese terms):\n{gl_lines}\n"
    if tgt_lang == "中文":
        return (
            f"Translate the following Danish text into natural Simplified Chinese.\n"
            f"Preserve all line breaks, numbers, and units. Output ONLY the translation without explanation.\n"
            f"{extra}\nText:\n{src}"
        )
    if tgt_lang == "英语":
        return (
            f"Translate the following Danish text into natural English.\n"
            f"Preserve all line breaks, numbers, and units. Output ONLY the translation without explanation.\n\nText:\n{src}"
        )
    raise ValueError(f"Unsupported teacher tgt_lang: {tgt_lang}")


def _extract_lexicon_pools(
    lexicon_db: Path,
    decontam: m2.DecontaminationIndex,
    *,
    a_unique_count: int = 2100,
) -> Tuple[List[Dict[str, Any]], List[Dict[str, Any]], List[Tuple[str, str]]]:
    con = sqlite3.connect(f"file:{lexicon_db.resolve()}?mode=ro", uri=True)
    try:
        rows = con.execute(
            "SELECT lemma_lower, pos, senses_json FROM entries WHERE lang = 'da' AND senses_json IS NOT NULL"
        ).fetchall()
    finally:
        con.close()

    rng = random.Random(20261220)
    all_pairs: List[Dict[str, Any]] = []
    lemma_terms: List[Tuple[str, str]] = []
    seen_pairs: Set[str] = set()

    for lem_low, pos, sj in rows:
        try:
            senses = json.loads(sj)
        except Exception:
            continue
        if not isinstance(senses, list) or not senses:
            continue
        # Strict senses[0]-only extraction (never fall through to senses[1..N])
        s0 = senses[0]
        if isinstance(s0, dict) and pos != "name":
            ll = str(lem_low).strip().lower()
            if len(ll) >= 4 and ll not in _EXCLUDED_GENERIC_LEMMAS:
                zh_def = str(s0.get("zh") or "").split("；")[0].split(";")[0].strip()
                zh_def = re.sub(r"（.*?）|\(.*?\)", "", zh_def).strip()
                if zh_def and 2 <= len(zh_def) <= 8 and re.fullmatch(r"[\u4e00-\u9fff]+", zh_def):
                    lemma_terms.append((ll, zh_def))
        for s in senses:
            if not isinstance(s, dict):
                continue
            for ex in s.get("examples") or []:
                if not isinstance(ex, dict):
                    continue
                da_s = str(ex.get("src") or ex.get("da") or "").strip()
                zh_s = str(ex.get("tr") or ex.get("zh") or "").strip()
                if not da_s or not zh_s or len(da_s) < 10 or len(da_s) > 220 or len(zh_s) < 4:
                    continue
                if _BAD_WIKT_RE.search(da_s) or _BAD_WIKT_RE.search(zh_s):
                    continue
                if not _val_rules_basic(da_s, zh_s, "中文"):
                    continue
                nk = m2.norm_key(da_s)
                if nk in seen_pairs or decontam.has_text_leak(da_s) or decontam.has_text_leak(zh_s):
                    continue
                seen_pairs.add(nk)
                all_pairs.append({"src": da_s, "target": zh_s})

    rng.shuffle(all_pairs)
    a_lex_pairs = all_pairs[:a_unique_count]
    b_ml_lex_pairs = all_pairs[a_unique_count:]
    return a_lex_pairs, b_ml_lex_pairs, lemma_terms


def _load_pure_fleurs_clean_sentences(
    p15_dir: Path,
    decontam: m2.DecontaminationIndex,
) -> List[str]:
    p11_eval = m2.load_jsonl_safe(p15_dir / "a100_p15_eval_p11_coral.jsonl")
    max_fl = max(
        int(m.group(1))
        for r in p11_eval
        for m in [re.match(r"speech_(\d+)_", str(r.get("sample_id") or ""))]
        if m and "fleurs" in str(r.get("source") or "").lower()
    )
    out: List[str] = []
    seen: Set[str] = set()
    for r in m2.load_jsonl_safe(p15_dir / "a100_p15_noisy_sources.jsonl"):
        if r.get("kind") != "p11_asr_real":
            continue
        m = re.match(r"speech_(\d+)_", str(r.get("sample_id") or ""))
        if not m or int(m.group(1)) > max_fl:
            continue
        cs = str(r.get("clean_src") or "").strip()
        if len(cs) < 20 or len(cs) > 220:
            continue
        nk = m2.norm_key(cs)
        if nk in seen or decontam.has_text_leak(cs):
            continue
        seen.add(nk)
        out.append(cs)
    return out


def run_stage_c2(args: argparse.Namespace) -> Dict[str, Any]:
    repo_root = Path(args.repo_root).resolve()
    p19_dir = Path(args.p19_dir)
    p16_dir = Path(args.p16_dir)
    p18_dir = Path(args.p18_dir)
    p82_dir = Path(args.p82_dir)
    p15_dir = Path(args.p15_dir)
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

    stage_dir = p19_dir / "stage_c2"
    stage_dir.mkdir(parents=True, exist_ok=True)
    created_at = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    rng = random.Random(20261219)

    c1_ocr = m2.load_jsonl_safe(p19_dir / "stage_c1" / "c1_ocr_onpolicy_candidates.jsonl")
    c1_asr = m2.load_jsonl_safe(p19_dir / "stage_c1" / "c1_asr_onpolicy_candidates.jsonl")
    if not c1_ocr or not c1_asr:
        raise RuntimeError("Missing Stage C1 outputs; run p19_m2_c1_ocr_and_onpolicy.py first")

    decontam = m2.load_all_eval_decontam_index(
        repo_root=repo_root,
        p18_dir=p18_dir,
        p16_dir=p16_dir,
        p82_dir=p82_dir,
        p15_dir=p15_dir,
    )

    # 1. Carve out internal val & blind ZH->DA eval splits FIRST
    ml_ocr = [r for r in c1_ocr if r.get("is_multiline") and r.get("ocr_cer", 0) <= 0.35]
    rng.shuffle(ml_ocr)
    val_ocr_zh = ml_ocr[:55]
    val_ocr_en = ml_ocr[55:70]
    used_ocr_ids = {r["sample_id"] for r in val_ocr_zh + val_ocr_en}
    train_ocr_pool = [r for r in c1_ocr if r["sample_id"] not in used_ocr_ids]

    clean_asr = [r for r in c1_asr if r.get("asr_cer", 0) <= 0.22]
    rng.shuffle(clean_asr)
    val_asr_zh = clean_asr[:20]
    used_asr_ids = {r["sample_id"] for r in val_asr_zh}
    train_asr_pool = [r for r in c1_asr if r["sample_id"] not in used_asr_ids]

    fleurs_clean = _load_pure_fleurs_clean_sentences(p15_dir, decontam)
    rng.shuffle(fleurs_clean)
    zh2da_eval_src_da = fleurs_clean[:40]
    val_clean50_da = fleurs_clean[40:90]  # 20 DA->ZH, 15 DA->EN, 15 ZH->DA
    train_fleurs_da = fleurs_clean[90:]

    # Block all validation splits in decontam immediately (both noisy_src AND clean_src)
    for r in val_ocr_zh + val_ocr_en + val_asr_zh:
        decontam.add_text(r["noisy_src"])
        if r.get("clean_src"):
            decontam.add_text(r["clean_src"])
    for s in zh2da_eval_src_da + val_clean50_da:
        decontam.add_text(s)

    # 2. Prepare Module A, B, C_multiline_clean, D1 inputs dynamically without hardcoded out-of-bounds slices
    a_lex_pairs, b_ml_lex_pairs, lemma_terms = _extract_lexicon_pools(lexicon_db, decontam, a_unique_count=2100)
    floor_cands = _generate_floor_variants_v2(decontam, limit=540)
    lemma_lookup: Dict[str, Tuple[str, str]] = {}
    for d, z in lemma_terms:
        lemma_lookup.setdefault(d.lower(), (d, z))

    # Dynamic 4-quarter partition of train_fleurs_da (~1,530 rows -> ~380 per quarter)
    q = max(1, len(train_fleurs_da) // 4)
    d1_fl_zh = train_fleurs_da[:q]
    d1_fl_en = train_fleurs_da[q : 2 * q]
    d1_fl_en2da = train_fleurs_da[2 * q : 3 * q]
    d1_fl_zh2da = train_fleurs_da[3 * q :]

    # Group disjoint b_ml_lex_pairs + train_fleurs_da into 2-4 line blocks (<= 260 chars)
    b_ml_pairs_da2zh_blocks: List[Tuple[str, str]] = []
    i_b = 0
    while i_b + 1 < len(b_ml_lex_pairs) and len(b_ml_pairs_da2zh_blocks) < 420:
        take = 3 if i_b + 2 < len(b_ml_lex_pairs) else 2
        da_blk = "\n".join(x["src"] for x in b_ml_lex_pairs[i_b : i_b + take])
        zh_blk = "\n".join(x["target"] for x in b_ml_lex_pairs[i_b : i_b + take])
        if 35 <= len(da_blk) <= 255 and not decontam.has_text_leak(da_blk) and not decontam.has_text_leak(zh_blk):
            b_ml_pairs_da2zh_blocks.append((da_blk, zh_blk))
            i_b += take
        else:
            i_b += 1

    # Also build FLEURS multiline blocks (<= 255 chars) using 2-pass grouping (all disjoint from eval/val)
    fleurs_ml_blocks: List[str] = []
    fl_shuf = list(train_fleurs_da)
    for pass_seed in (101, 202):
        rng_blk = random.Random(pass_seed)
        rng_blk.shuffle(fl_shuf)
        idx_f = 0
        while idx_f + 1 < len(fl_shuf):
            blk = "\n".join(fl_shuf[idx_f : idx_f + 2])
            if 35 <= len(blk) <= 255 and not decontam.has_text_leak(blk):
                fleurs_ml_blocks.append(blk)
            idx_f += 2

    # Build exonym-hit sentences from core.db (use_in_mt_glossary=1)
    con_core = sqlite3.connect(f"file:{core_db.resolve()}?mode=ro", uri=True)
    try:
        exo_rows = con_core.execute(
            "SELECT key_lower, display_name, zh_exonym FROM proper_nouns WHERE use_in_mt_glossary = 1 AND zh_exonym IS NOT NULL"
        ).fetchall()
    finally:
        con_core.close()
    exo_templates = [
        "Regionaltoget fra {name} ankommer til perron 2 om ti minutter.",
        "Kommunen har åbnet et nyt borgercenter i {name} i denne uge.",
        "Vejret omkring {name} bliver blæsende med spredte byger i aften.",
        "Besøgende ved {name} bedes benytte den østlige indgang.",
    ]
    exo_synth_cands: List[Tuple[str, List[List[str]]]] = []
    for _, disp, zh in exo_rows:
        for tmpl in exo_templates[:2]:
            sent = tmpl.format(name=disp)
            if not decontam.has_text_leak(sent):
                exo_synth_cands.append((sent, [[disp, zh]]))
    rng.shuffle(exo_synth_cands)

    # 3. Collect ALL Qwen/Qwen3.8-27B (DA->ZH) and Gemma-4-31B-it (DA->EN / EN->DA) distillation tasks
    qwen_tasks: List[Dict[str, Any]] = []
    gemma_tasks: List[Dict[str, Any]] = []

    # Validation splits
    for idx, r in enumerate(val_ocr_zh):
        qwen_tasks.append({"id": f"val_ocr_zh_{idx:03d}", "teacher_prompt": _teacher_prompt(r["noisy_src"], "中文")})
    for idx, r in enumerate(val_ocr_en):
        gemma_tasks.append({"id": f"val_ocr_en_{idx:03d}", "teacher_prompt": _teacher_prompt(r["noisy_src"], "英语")})
    for idx, r in enumerate(val_asr_zh):
        qwen_tasks.append({"id": f"val_asr_zh_{idx:03d}", "teacher_prompt": _teacher_prompt(r["noisy_src"], "中文")})
    for idx, s in enumerate(zh2da_eval_src_da):
        qwen_tasks.append({"id": f"eval_zh2da_src_{idx:03d}", "teacher_prompt": _teacher_prompt(s, "中文")})
    for idx, s in enumerate(val_clean50_da[:20]):
        qwen_tasks.append({"id": f"val_clean50_zh_{idx:03d}", "teacher_prompt": _teacher_prompt(s, "中文")})
    for idx, s in enumerate(val_clean50_da[20:35]):
        gemma_tasks.append({"id": f"val_clean50_en_{idx:03d}", "teacher_prompt": _teacher_prompt(s, "英语")})
    for idx, s in enumerate(val_clean50_da[35:50]):
        qwen_tasks.append({"id": f"val_clean50_zh2da_{idx:03d}", "teacher_prompt": _teacher_prompt(s, "中文")})

    # Train OCR (80% DA->ZH, 20% DA->EN)
    n_ocr_en = max(250, int(len(train_ocr_pool) * 0.20))
    train_ocr_en = train_ocr_pool[:n_ocr_en]
    train_ocr_zh = train_ocr_pool[n_ocr_en:]
    for r in train_ocr_zh:
        qwen_tasks.append({"id": f"tr_ocr_zh::{r['sample_id']}", "teacher_prompt": _teacher_prompt(r["noisy_src"], "中文")})
    for r in train_ocr_en:
        gemma_tasks.append({"id": f"tr_ocr_en::{r['sample_id']}", "teacher_prompt": _teacher_prompt(r["noisy_src"], "英语")})

    # Train ASR (allow both DA->ZH on all + DA->EN on 420 distinct pairs)
    train_asr_zh = train_asr_pool
    train_asr_en = train_asr_pool[: min(420, len(train_asr_pool))]
    for r in train_asr_zh:
        qwen_tasks.append({"id": f"tr_asr_zh::{r['sample_id']}", "teacher_prompt": _teacher_prompt(r["noisy_src"], "中文")})
    for r in train_asr_en:
        gemma_tasks.append({"id": f"tr_asr_en::{r['sample_id']}", "teacher_prompt": _teacher_prompt(r["noisy_src"], "英语")})

    # Train C_multiline_clean: floor v2 (~540) + general multiline blocks
    for idx, f in enumerate(floor_cands):
        qwen_tasks.append({"id": f"tr_floor_v2_zh::{idx:04d}", "teacher_prompt": _teacher_prompt(f["src"], "中文", is_floor=True)})
    ml_fl_zh = fleurs_ml_blocks[:450]
    ml_fl_en = fleurs_ml_blocks[450:850]
    ml_fl_en2da = fleurs_ml_blocks[850:1050]
    for idx, blk in enumerate(ml_fl_zh):
        qwen_tasks.append({"id": f"tr_ml_zh::{idx:04d}", "teacher_prompt": _teacher_prompt(blk, "中文")})
    for idx, blk in enumerate(ml_fl_en):
        gemma_tasks.append({"id": f"tr_ml_en::{idx:04d}", "teacher_prompt": _teacher_prompt(blk, "英语")})
    for idx, blk in enumerate(ml_fl_en2da):
        gemma_tasks.append({"id": f"tr_ml_en2da::{idx:04d}", "teacher_prompt": _teacher_prompt(blk, "英语")})

    # Coherent multiline v2 blocks replacing abolished stitched dk_lexicon_multiline_blocks
    used_ml_v2_coh = {m2.norm_key(x) for x in (ml_fl_zh + ml_fl_en + ml_fl_en2da)}
    ml_v2_coh_blocks: List[str] = []
    for coh_seed in (808, 909):
        r_coh = random.Random(coh_seed)
        fl_coh = list(train_fleurs_da)
        r_coh.shuffle(fl_coh)
        i_c = 0
        while i_c + 1 < len(fl_coh) and len(ml_v2_coh_blocks) < 260:
            blk = "\n".join(fl_coh[i_c : i_c + 2])
            nk = m2.norm_key(blk)
            if 35 <= len(blk) <= 255 and nk not in used_ml_v2_coh and not decontam.has_text_leak(blk):
                used_ml_v2_coh.add(nk)
                ml_v2_coh_blocks.append(blk)
            i_c += 2
    for idx, blk in enumerate(ml_v2_coh_blocks):
        qwen_tasks.append({"id": f"tr_ml_v2_coh_zh::{idx:04d}", "teacher_prompt": _teacher_prompt(blk, "中文")})

    # Train D1_clean_flores_multidir (4 balanced directions + b_ml_lex_pairs DA->EN / EN->DA)
    for idx, s in enumerate(d1_fl_zh):
        qwen_tasks.append({"id": f"tr_d1_zh::{idx:04d}", "teacher_prompt": _teacher_prompt(s, "中文")})
    for idx, s in enumerate(d1_fl_en):
        gemma_tasks.append({"id": f"tr_d1_en::{idx:04d}", "teacher_prompt": _teacher_prompt(s, "英语")})
    for idx, s in enumerate(d1_fl_en2da):
        gemma_tasks.append({"id": f"tr_d1_en2da::{idx:04d}", "teacher_prompt": _teacher_prompt(s, "英语")})
    for idx, s in enumerate(d1_fl_zh2da):
        qwen_tasks.append({"id": f"tr_d1_zh2da::{idx:04d}", "teacher_prompt": _teacher_prompt(s, "中文")})
    d1_lex_supp = b_ml_lex_pairs[:400]
    for idx, r in enumerate(d1_lex_supp[:200]):
        gemma_tasks.append({"id": f"tr_d1_lex_en::{idx:04d}", "teacher_prompt": _teacher_prompt(r["src"], "英语")})
    for idx, r in enumerate(d1_lex_supp[200:400]):
        gemma_tasks.append({"id": f"tr_d1_lex_en2da::{idx:04d}", "teacher_prompt": _teacher_prompt(r["src"], "英语")})

    # Train B_glossary_aligned (pure Phase 2 exonyms + clean v3 senses[0]-only glossary tasks)
    for idx, (esrc, egl) in enumerate(exo_synth_cands[:420]):
        qwen_tasks.append({"id": f"tr_exo_zh::{idx:04d}", "teacher_prompt": _teacher_prompt(esrc, "中文", glossary=egl)})

    b_v3_single_cands: List[Tuple[str, List[List[str]], List[List[str]]]] = []
    b_v3_ml_cands: List[Tuple[str, List[List[str]], List[List[str]]]] = []
    b_v3_fleurs_cands: List[Tuple[str, List[List[str]], List[List[str]]]] = []
    b_v3_exo_cands: List[Tuple[str, List[List[str]], List[List[str]]]] = []

    lex_conn_pre = sqlite3.connect(f"file:{lexicon_db.resolve()}?mode=ro", uri=True)
    try:
        with p19c.open_sqlite_exonym_lookup(core_db) as exo_lookup_pre:
            exo_key_set = {str(k).lower() for k, _, _ in exo_rows}

            def _pick_verified_glossary(
                src_text: str, *, max_terms: int = 3, min_terms: int = 1
            ) -> Tuple[List[List[str]], List[List[str]]]:
                toks = p19c.tokenize_lower(src_text)
                lm = p19c.load_sqlite_lemma_map(lex_conn_pre, toks)
                raw_cands: List[Tuple[str, str]] = []
                for t in toks:
                    if t in lemma_lookup:
                        raw_cands.append(lemma_lookup[t])
                    for lem in lm.get(t, ()):
                        if lem in lemma_lookup:
                            raw_cands.append(lemma_lookup[lem])
                raw_cands.sort(key=lambda dz: (0 if len(dz[0]) >= 6 else 1, -len(dz[0]), dz[0]))
                cands: List[Tuple[str, str]] = []
                used_z: Set[str] = set()
                for d_o, z_o in raw_cands:
                    dl = d_o.lower()
                    if z_o in used_z:
                        continue
                    if any(dl in x[0].lower() or x[0].lower() in dl for x in cands):
                        continue
                    cands.append((d_o, z_o))
                    used_z.add(z_o)
                    if len(cands) >= 4:
                        break
                eff = p19c.select_glossary_and_exonyms(
                    src_text, cands, "中文", lemma_map=lm, exonym_lookup_fn=exo_lookup_pre
                )
                if min_terms <= len(eff) <= max_terms:
                    user_gl = [list(x) for x in eff if str(x[0]).lower() not in exo_key_set]
                    return [list(x) for x in eff], user_gl
                return [], []

            # 0) b_v3_single_cands (up to 380 clean single-line lexicon sentences)
            for r in b_ml_lex_pairs[400:]:
                if len(b_v3_single_cands) >= 380:
                    break
                if not is_clean_lexicon_pair(r["src"], r["target"]):
                    continue
                eff, u_gl = _pick_verified_glossary(r["src"], max_terms=3, min_terms=1)
                if eff:
                    b_v3_single_cands.append((r["src"], eff, u_gl))
            for idx, (ssrc, eff, _) in enumerate(b_v3_single_cands):
                qwen_tasks.append({"id": f"tr_bgl_v3_single::{idx:04d}", "teacher_prompt": _teacher_prompt(ssrc, "中文", glossary=eff)})

            # 1) b_v3_ml_cands (up to 560 multiline glossary blocks)
            used_ml_keys = set(used_ml_v2_coh)
            fl_v3_pool = list(train_fleurs_da)
            exo_v3_sents: List[str] = []
            for _, disp, _ in exo_rows:
                for tmpl in exo_templates[2:4]:
                    s_ex = tmpl.format(name=disp)
                    if not decontam.has_text_leak(s_ex):
                        exo_v3_sents.append(s_ex)
            random.Random(20261226).shuffle(exo_v3_sents)

            ml_v3_raw_blocks: List[str] = []
            for s_seed in (303, 404, 505, 606, 707):
                r_v3 = random.Random(s_seed)
                r_v3.shuffle(fl_v3_pool)
                i_f = 0
                while i_f + 1 < len(fl_v3_pool):
                    blk = "\n".join(fl_v3_pool[i_f : i_f + 2])
                    if 35 <= len(blk) <= 255:
                        ml_v3_raw_blocks.append(blk)
                    i_f += 2
            for idx_h, s_ex in enumerate(exo_v3_sents):
                s_fl = fl_v3_pool[idx_h % max(1, len(fl_v3_pool))]
                blk = f"{s_fl}\n{s_ex}" if idx_h % 2 == 0 else f"{s_ex}\n{s_fl}"
                if 35 <= len(blk) <= 255:
                    ml_v3_raw_blocks.append(blk)

            for blk in ml_v3_raw_blocks:
                if len(b_v3_ml_cands) >= 560:
                    break
                nk = m2.norm_key(blk)
                if nk in used_ml_keys or decontam.has_text_leak(blk):
                    continue
                eff, u_gl = _pick_verified_glossary(blk, max_terms=3, min_terms=1)
                if eff:
                    used_ml_keys.add(nk)
                    b_v3_ml_cands.append((blk, eff, u_gl))
            for idx, (msrc, eff, _) in enumerate(b_v3_ml_cands):
                qwen_tasks.append({"id": f"tr_bgl_v3_ml::{idx:04d}", "teacher_prompt": _teacher_prompt(msrc, "中文", glossary=eff)})

            # 2) b_v3_fleurs_cands (up to 750 single-line rich glossary sentences, multi-term first)
            blocked_single = {m2.norm_key(s) for s in d1_fl_zh}
            blocked_single.update(m2.norm_key(r["src"]) for r in a_lex_pairs)
            blocked_single.update(m2.norm_key(r["src"]) for r in b_ml_lex_pairs)
            fleurs_v3_single_pool = list(train_fleurs_da[q:]) + [
                str(r["clean_src"]).strip()
                for r in train_asr_pool
                if r.get("clean_src") and 20 <= len(str(r["clean_src"]).strip()) <= 220
            ]
            fleurs_v3_scored: List[Tuple[int, str, List[List[str]], List[List[str]]]] = []
            seen_v3_single: Set[str] = set()
            for s in fleurs_v3_single_pool:
                nk = m2.norm_key(s)
                if not nk or nk in blocked_single or nk in seen_v3_single or decontam.has_text_leak(s):
                    continue
                eff, u_gl = _pick_verified_glossary(s, max_terms=3, min_terms=1)
                if eff:
                    seen_v3_single.add(nk)
                    fleurs_v3_scored.append((len(eff), s, eff, u_gl))
            fleurs_v3_scored.sort(key=lambda x: (-x[0], x[1]))
            b_v3_fleurs_cands = [(s, eff, u_gl) for _, s, eff, u_gl in fleurs_v3_scored[:750]]
            for idx, (fsrc, eff, _) in enumerate(b_v3_fleurs_cands):
                qwen_tasks.append({"id": f"tr_bgl_v3_fleurs::{idx:04d}", "teacher_prompt": _teacher_prompt(fsrc, "中文", glossary=eff)})

            # 3) b_v3_exo_cands (up to 380 pure Phase 2 exonym sentences, user_gl=[] HARD-LOCKED)
            seen_v3_exo: Set[str] = set()
            for sent in exo_v3_sents:
                if len(b_v3_exo_cands) >= 380:
                    break
                nk = m2.norm_key(sent)
                if nk in seen_v3_exo or decontam.has_text_leak(sent):
                    continue
                eff_p2 = p19c.select_glossary_and_exonyms(
                    sent, [], "中文", exonym_lookup_fn=exo_lookup_pre
                )
                if eff_p2:
                    seen_v3_exo.add(nk)
                    b_v3_exo_cands.append((sent, [list(x) for x in eff_p2], []))
            for idx, (esrc, eff, _) in enumerate(b_v3_exo_cands):
                qwen_tasks.append({"id": f"tr_bgl_v3_exo::{idx:04d}", "teacher_prompt": _teacher_prompt(esrc, "中文", glossary=eff)})
    finally:
        lex_conn_pre.close()

    # 4. Run Serial Dual-Teacher Distillation (Qwen -> evict -> Gemma -> evict)
    qwen_out = _distill_via_vllm(model_id=QWEN_MODEL_ID, tasks=qwen_tasks, cache_path=stage_dir / "c2_teacher_qwen_zh.jsonl")
    gemma_out = _distill_via_vllm(model_id=GEMMA_MODEL_ID, tasks=gemma_tasks, cache_path=stage_dir / "c2_teacher_gemma_multi.jsonl")

    # 5. Materialize & Atomically Freeze Internal Val & ZH->DA Blind Eval Suites
    with p19c.open_sqlite_exonym_lookup(core_db) as exo_lookup:
        val_ml_rows: List[Dict[str, Any]] = []
        for idx, r in enumerate(val_ocr_zh):
            nsrc = strip_html_residuals(r["noisy_src"])
            tgt = strip_html_residuals(qwen_out.get(f"val_ocr_zh_{idx:03d}", ""))
            if p18c.p19_rule_pass(_val_rules_basic, nsrc, tgt, "中文"):
                eff = p19c.select_glossary_and_exonyms(nsrc, [], "中文", exonym_lookup_fn=exo_lookup)
                val_ml_rows.append({
                    "sample_id": r["sample_id"], "kind": "p19_ocr_multiline", "src_lang": "da", "target_lang": "中文",
                    "clean_src": nsrc, "noisy_src": nsrc,
                    "prompt": mtf.build_hymt3_prompt(nsrc, "中文", [list(x) for x in eff]),
                    "gold_translation": tgt, "source": r["source"], "generator_model": QWEN_MODEL_ID, "created_at": created_at,
                })
        for idx, r in enumerate(val_ocr_en):
            nsrc = strip_html_residuals(r["noisy_src"])
            tgt = strip_html_residuals(gemma_out.get(f"val_ocr_en_{idx:03d}", ""))
            if p18c.p19_rule_pass(_val_rules_basic, nsrc, tgt, "英语"):
                val_ml_rows.append({
                    "sample_id": r["sample_id"], "kind": "p19_ocr_multiline", "src_lang": "da", "target_lang": "英语",
                    "clean_src": nsrc, "noisy_src": nsrc,
                    "prompt": mtf.build_hymt3_prompt(nsrc, "英语", []),
                    "gold_translation": tgt, "source": r["source"], "generator_model": GEMMA_MODEL_ID, "created_at": created_at,
                })
        for idx, r in enumerate(val_asr_zh):
            tgt = qwen_out.get(f"val_asr_zh_{idx:03d}", "")
            if p18c.p19_rule_pass(_val_rules_basic, r["noisy_src"], tgt, "中文"):
                eff = p19c.select_glossary_and_exonyms(r["noisy_src"], [], "中文", exonym_lookup_fn=exo_lookup)
                val_ml_rows.append({
                    "sample_id": r["sample_id"], "kind": "p11_fleurs_asr", "src_lang": "da", "target_lang": "中文",
                    "clean_src": r["clean_src"], "noisy_src": r["noisy_src"],
                    "prompt": mtf.build_hymt3_prompt(r["noisy_src"], "中文", [list(x) for x in eff]),
                    "gold_translation": tgt, "source": "p11_fleurs_asr", "generator_model": QWEN_MODEL_ID, "created_at": created_at,
                })

        eval_zh2da_rows: List[Dict[str, Any]] = []
        for idx, da_gold in enumerate(zh2da_eval_src_da):
            zh_src = qwen_out.get(f"eval_zh2da_src_{idx:03d}", "")
            if p18c.p19_rule_pass(_val_rules_basic, da_gold, zh_src, "中文"):
                eval_zh2da_rows.append({
                    "sample_id": f"p19_zh2da_fl_{idx:03d}", "kind": "clean_parallel", "src_lang": "zh", "target_lang": "丹麦语",
                    "clean_src": zh_src, "prompt": mtf.build_hymt3_prompt(zh_src, "丹麦语", []),
                    "gold_translation": da_gold, "source": "google/fleurs/da_dk", "generator_model": QWEN_MODEL_ID, "created_at": created_at,
                })

        val_clean50_rows: List[Dict[str, Any]] = []
        for idx, s in enumerate(val_clean50_da[:20]):
            tgt = qwen_out.get(f"val_clean50_zh_{idx:03d}", "")
            if p18c.p19_rule_pass(_val_rules_basic, s, tgt, "中文"):
                val_clean50_rows.append({
                    "sample_id": f"val_c50_zh_{idx:03d}", "src_lang": "da", "target_lang": "中文",
                    "clean_src": s, "prompt": mtf.build_hymt3_prompt(s, "中文", []), "gold_translation": tgt,
                })
        for idx, s in enumerate(val_clean50_da[20:35]):
            tgt = gemma_out.get(f"val_clean50_en_{idx:03d}", "")
            if p18c.p19_rule_pass(_val_rules_basic, s, tgt, "英语"):
                val_clean50_rows.append({
                    "sample_id": f"val_c50_en_{idx:03d}", "src_lang": "da", "target_lang": "英语",
                    "clean_src": s, "prompt": mtf.build_hymt3_prompt(s, "英语", []), "gold_translation": tgt,
                })
        for idx, da_gold in enumerate(val_clean50_da[35:50]):
            zh_src = qwen_out.get(f"val_clean50_zh2da_{idx:03d}", "")
            if p18c.p19_rule_pass(_val_rules_basic, da_gold, zh_src, "中文"):
                val_clean50_rows.append({
                    "sample_id": f"val_c50_zh2da_{idx:03d}", "src_lang": "zh", "target_lang": "丹麦语",
                    "clean_src": zh_src, "prompt": mtf.build_hymt3_prompt(zh_src, "丹麦语", []), "gold_translation": da_gold,
                })

        # 6. Assemble All 6 Candidate Training Modules with Deterministic Filtering & Runtime Prompt Parity
        lex_conn = sqlite3.connect(f"file:{lexicon_db.resolve()}?mode=ro", uri=True)
        retention_log: Dict[str, Dict[str, int]] = {}

        def _make_record(
            *, module: str, src: str, target: str, target_lang: str, user_gl: Sequence[Sequence[str]],
            source: str, gen_model: str, channel: str, filter_trace: str,
            sample_weight: float = 1.0, has_floor: bool = False,
        ) -> Optional[Dict[str, Any]]:
            if decontam.has_text_leak(src) or decontam.has_text_leak(target):
                return None
            # Mandatory p19_rule_pass gate (only reverse ZH->DA floor rows exempt from directional number recall)
            if target_lang == "丹麦语" and has_floor:
                if not p18c.p18_rule_pass(_val_rules_basic, src, target, target_lang, check_multiline=True, check_numbers=False):
                    return None
                if not re.search(r"\b(?:stuen|st\.|kælder\w*|\d+\.\s*sal)\b", target, re.IGNORECASE):
                    return None
            else:
                if not p18c.p19_rule_pass(_val_rules_basic, src, target, target_lang):
                    return None
            eff_gl: List[List[str]] = []
            if target_lang == "中文":
                lm = p19c.load_sqlite_lemma_map(lex_conn, p19c.tokenize_lower(src))
                eff = p19c.select_glossary_and_exonyms(
                    src, [tuple(x) for x in user_gl], "中文", lemma_map=lm, exonym_lookup_fn=exo_lookup
                )
                eff_gl = [list(x) for x in eff]
                # Ensure all injected exonyms/glossary actually hold in target for Module B; for non-B, keep only if target holds
                if module == "B_glossary_aligned":
                    if user_gl:
                        kept_u = [tuple(x) for x in user_gl if str(x[1]) in target]
                        eff = p19c.select_glossary_and_exonyms(
                            src, kept_u, "中文", lemma_map=lm, exonym_lookup_fn=exo_lookup
                        )
                        eff_gl = [list(x) for x in eff]
                    if not eff_gl or not all(z in target for _, z in eff_gl):
                        return None
                elif eff_gl:
                    eff_gl = [p for p in eff_gl if p[1] in target]
            prompt = mtf.build_hymt3_prompt(src, target_lang, eff_gl)
            cell = m2.assign_seed_cell(
                module=module, src=src, target_lang=target_lang, channel=channel,
                has_floor=has_floor, has_glossary=bool(eff_gl),
            )
            return {
                "module": module,
                "src": src,
                "target": target,
                "target_lang": target_lang,
                "glossary": eff_gl,
                "prompt": prompt,
                "sample_weight": float(sample_weight),
                "is_multiline": "\n" in src,
                "source": source,
                "generator_model": gen_model,
                "prompt_version": m2.PROMPT_VERSION,
                "seed_cell": cell,
                "filter_trace": filter_trace,
                "created_at": created_at,
            }

        try:
            # Module A (clean DA->ZH + ZH->DA bilingual rows, topped up from clean tail if needed)
            a_clean_pool = [r for r in a_lex_pairs if is_clean_lexicon_pair(r["src"], r["target"])]
            if len(a_clean_pool) < 2050:
                for r_extra in b_ml_lex_pairs[400:]:
                    if len(a_clean_pool) >= 2100:
                        break
                    if is_clean_lexicon_pair(r_extra["src"], r_extra["target"]):
                        a_clean_pool.append(r_extra)
            mod_a: List[Dict[str, Any]] = []
            for idx_a, r in enumerate(a_clean_pool):
                rec = _make_record(
                    module="A_lexicon_bilingual", src=r["src"], target=r["target"], target_lang="中文",
                    user_gl=[], source="dk_lexicon_full_p14", gen_model="dk_lexicon_full_p14_curated",
                    channel="clean", filter_trace="wikt_v2_clean+p19_rule_pass+decontam",
                )
                if rec:
                    mod_a.append(rec)
                if idx_a < 1650 and len(r["src"]) <= 135 and not r["src"].endswith(":"):
                    rec_rev = _make_record(
                        module="A_lexicon_bilingual", src=r["target"], target=r["src"], target_lang="丹麦语",
                        user_gl=[], source="dk_lexicon_full_p14", gen_model="dk_lexicon_full_p14_curated",
                        channel="clean", filter_trace="wikt_v2_clean+p19_rule_pass+decontam",
                    )
                    if rec_rev:
                        mod_a.append(rec_rev)
            retention_log["A_lexicon_bilingual"] = {"raw": len(a_lex_pairs) + 1650, "kept": len(mod_a)}

            # Module B (clean verbatim + pure Phase 2 exonyms + clean v3 senses[0] tasks)
            mod_b: List[Dict[str, Any]] = []
            b_raw_cnt = 0
            for r in b_ml_lex_pairs:
                if not is_clean_lexicon_pair(r["src"], r["target"]):
                    continue
                toks = p19c.tokenize_lower(r["src"])
                cands_gl: List[List[str]] = []
                used_z: Set[str] = set()
                for t in toks:
                    if t in lemma_lookup:
                        d_o, z_o = lemma_lookup[t]
                        if z_o in r["target"] and z_o not in used_z and not any(d_o.lower() in x[0].lower() or x[0].lower() in d_o.lower() for x in cands_gl):
                            cands_gl.append([d_o, z_o])
                            used_z.add(z_o)
                            if len(cands_gl) >= 3:
                                break
                if not cands_gl:
                    continue
                b_raw_cnt += 1
                rec = _make_record(
                    module="B_glossary_aligned", src=r["src"], target=r["target"], target_lang="中文",
                    user_gl=cands_gl, source="dk_lexicon_full_p14_gl", gen_model="dk_lexicon_full_p14_curated",
                    channel="clean", filter_trace="glossary_hit_filter+verbatim+senses0+decontam",
                )
                if rec:
                    mod_b.append(rec)
            for idx, (esrc, _) in enumerate(exo_synth_cands[:420]):
                b_raw_cnt += 1
                tgt = qwen_out.get(f"tr_exo_zh::{idx:04d}", "")
                if p18c.p19_rule_pass(_val_rules_basic, esrc, tgt, "中文"):
                    rec = _make_record(
                        module="B_glossary_aligned", src=esrc, target=tgt, target_lang="中文",
                        user_gl=[], source="p19_core_exonyms", gen_model=QWEN_MODEL_ID,
                        channel="clean", filter_trace="p19_rule_pass+exonym_hit+decontam",
                    )
                    if rec:
                        mod_b.append(rec)
            for idx, (ssrc, _, u_gl) in enumerate(b_v3_single_cands):
                b_raw_cnt += 1
                tgt = qwen_out.get(f"tr_bgl_v3_single::{idx:04d}", "")
                if p18c.p19_rule_pass(_val_rules_basic, ssrc, tgt, "中文"):
                    rec = _make_record(
                        module="B_glossary_aligned", src=ssrc, target=tgt, target_lang="中文",
                        user_gl=u_gl, source="dk_lexicon_qwen_gl_v3", gen_model=QWEN_MODEL_ID,
                        channel="clean", filter_trace="p19_rule_pass+v3_single_gl+senses0+decontam",
                    )
                    if rec:
                        mod_b.append(rec)
            for idx, (msrc, _, u_gl) in enumerate(b_v3_ml_cands):
                b_raw_cnt += 1
                tgt = qwen_out.get(f"tr_bgl_v3_ml::{idx:04d}", "")
                if p18c.p19_rule_pass(_val_rules_basic, msrc, tgt, "中文"):
                    rec = _make_record(
                        module="B_glossary_aligned", src=msrc, target=tgt, target_lang="中文",
                        user_gl=u_gl, source="fleurs_v3_multiline_gl", gen_model=QWEN_MODEL_ID,
                        channel="clean", filter_trace="p19_rule_pass+v3_multiline_gl+senses0+decontam",
                    )
                    if rec:
                        mod_b.append(rec)
            for idx, (fsrc, _, u_gl) in enumerate(b_v3_fleurs_cands):
                b_raw_cnt += 1
                tgt = qwen_out.get(f"tr_bgl_v3_fleurs::{idx:04d}", "")
                if p18c.p19_rule_pass(_val_rules_basic, fsrc, tgt, "中文"):
                    rec = _make_record(
                        module="B_glossary_aligned", src=fsrc, target=tgt, target_lang="中文",
                        user_gl=u_gl, source="fleurs_v3_single_gl", gen_model=QWEN_MODEL_ID,
                        channel="clean", filter_trace="p19_rule_pass+v3_single_gl+senses0+decontam",
                    )
                    if rec:
                        mod_b.append(rec)
            for idx, (esrc, _, _) in enumerate(b_v3_exo_cands):
                b_raw_cnt += 1
                tgt = qwen_out.get(f"tr_bgl_v3_exo::{idx:04d}", "")
                if p18c.p19_rule_pass(_val_rules_basic, esrc, tgt, "中文"):
                    rec = _make_record(
                        module="B_glossary_aligned", src=esrc, target=tgt, target_lang="中文",
                        user_gl=[], source="p19_core_exonyms_v3", gen_model=QWEN_MODEL_ID,
                        channel="clean", filter_trace="p19_rule_pass+v3_exonym_only+decontam",
                    )
                    if rec:
                        mod_b.append(rec)
            retention_log["B_glossary_aligned"] = {"raw": b_raw_cnt, "kept": len(mod_b)}

            # Module C_real_ocr_onpolicy (strip pseudo-HTML, down-weight >=4 slash, drop 3x repeated zh slash)
            mod_c_ocr: List[Dict[str, Any]] = []
            for r in train_ocr_zh:
                c_src = strip_html_residuals(r["noisy_src"])
                c_tgt = strip_html_residuals(qwen_out.get(f"tr_ocr_zh::{r['sample_id']}", ""))
                if not c_src or not c_tgt or _REPEAT_ZH_SLASH_RE.search(c_tgt):
                    continue
                sw = 1.0 if c_src.count("/") >= 4 else float(r["sample_weight"])
                if p18c.p19_rule_pass(_val_rules_basic, c_src, c_tgt, "中文"):
                    rec = _make_record(
                        module="C_real_ocr_onpolicy", src=c_src, target=c_tgt, target_lang="中文",
                        user_gl=[], source=r["source"], gen_model=QWEN_MODEL_ID, channel="ocr",
                        filter_trace=f"mode4+html_clean+p19_rule_pass+{r['onpolicy_bucket']}",
                        sample_weight=sw,
                    )
                    if rec:
                        mod_c_ocr.append(rec)
            for r in train_ocr_en:
                c_src = strip_html_residuals(r["noisy_src"])
                c_tgt = strip_html_residuals(gemma_out.get(f"tr_ocr_en::{r['sample_id']}", ""))
                if not c_src or not c_tgt:
                    continue
                sw = 1.0 if c_src.count("/") >= 4 else float(r["sample_weight"])
                if p18c.p19_rule_pass(_val_rules_basic, c_src, c_tgt, "英语"):
                    rec = _make_record(
                        module="C_real_ocr_onpolicy", src=c_src, target=c_tgt, target_lang="英语",
                        user_gl=[], source=r["source"], gen_model=GEMMA_MODEL_ID, channel="ocr",
                        filter_trace=f"mode4+html_clean+p19_rule_pass+{r['onpolicy_bucket']}",
                        sample_weight=sw,
                    )
                    if rec:
                        mod_c_ocr.append(rec)
            retention_log["C_real_ocr_onpolicy"] = {"raw": len(train_ocr_pool), "kept": len(mod_c_ocr)}

            # Module C_multiline_clean (floors v2 + coherent FLEURS multiline, NO stitched dk_lexicon_multiline_blocks)
            mod_c_ml: List[Dict[str, Any]] = []
            for idx, f in enumerate(floor_cands):
                tgt = qwen_out.get(f"tr_floor_v2_zh::{idx:04d}", "")
                if (
                    p18c.p19_rule_pass(_val_rules_basic, f["src"], tgt, "中文")
                    and re.search(f["exp_re"], tgt, re.DOTALL)
                    and not re.search(f["forb_re"], tgt, re.DOTALL)
                ):
                    rec = _make_record(
                        module="C_multiline_clean", src=f["src"], target=tgt, target_lang="中文",
                        user_gl=[], source="p19_euro_floor_curated_v2", gen_model=QWEN_MODEL_ID, channel="clean",
                        filter_trace="p19_rule_pass+floor_v2_regex+decontam", has_floor=True,
                    )
                    if rec:
                        mod_c_ml.append(rec)
                    if idx < 100:
                        rec_rev = _make_record(
                            module="C_multiline_clean", src=tgt, target=f["src"], target_lang="丹麦语",
                            user_gl=[], source="p19_euro_floor_curated_v2", gen_model=QWEN_MODEL_ID, channel="clean",
                            filter_trace="p19_rule_pass+floor_v2_regex+rev_zh2da", has_floor=True,
                        )
                        if rec_rev:
                            mod_c_ml.append(rec_rev)
            for idx, blk in enumerate(ml_v2_coh_blocks):
                tgt = qwen_out.get(f"tr_ml_v2_coh_zh::{idx:04d}", "")
                if p18c.p19_rule_pass(_val_rules_basic, blk, tgt, "中文"):
                    rec = _make_record(
                        module="C_multiline_clean", src=blk, target=tgt, target_lang="中文",
                        user_gl=[], source="google/fleurs/da_dk", gen_model=QWEN_MODEL_ID, channel="clean",
                        filter_trace="chunk260+coh_v2+p19_rule_pass+decontam",
                    )
                    if rec:
                        mod_c_ml.append(rec)
            for idx, blk in enumerate(ml_fl_zh):
                tgt = qwen_out.get(f"tr_ml_zh::{idx:04d}", "")
                if p18c.p19_rule_pass(_val_rules_basic, blk, tgt, "中文"):
                    rec = _make_record(
                        module="C_multiline_clean", src=blk, target=tgt, target_lang="中文",
                        user_gl=[], source="google/fleurs/da_dk", gen_model=QWEN_MODEL_ID, channel="clean",
                        filter_trace="chunk260+p19_rule_pass+decontam",
                    )
                    if rec:
                        mod_c_ml.append(rec)
            for idx, blk in enumerate(ml_fl_en):
                tgt = gemma_out.get(f"tr_ml_en::{idx:04d}", "")
                if p18c.p19_rule_pass(_val_rules_basic, blk, tgt, "英语"):
                    rec = _make_record(
                        module="C_multiline_clean", src=blk, target=tgt, target_lang="英语",
                        user_gl=[], source="google/fleurs/da_dk", gen_model=GEMMA_MODEL_ID, channel="clean",
                        filter_trace="chunk260+p19_rule_pass+decontam",
                    )
                    if rec:
                        mod_c_ml.append(rec)
            for idx, blk in enumerate(ml_fl_en2da):
                en_s = gemma_out.get(f"tr_ml_en2da::{idx:04d}", "")
                if p18c.p19_rule_pass(_val_rules_basic, blk, en_s, "英语"):
                    rec = _make_record(
                        module="C_multiline_clean", src=en_s, target=blk, target_lang="丹麦语",
                        user_gl=[], source="google/fleurs/da_dk", gen_model=GEMMA_MODEL_ID, channel="clean",
                        filter_trace="chunk260+p19_rule_pass+decontam",
                    )
                    if rec:
                        mod_c_ml.append(rec)
            retention_log["C_multiline_clean"] = {
                "raw": len(floor_cands) + min(100, len(floor_cands)) + len(ml_v2_coh_blocks) + len(ml_fl_zh) + len(ml_fl_en) + len(ml_fl_en2da),
                "kept": len(mod_c_ml),
            }

            # Module D1_clean_flores_multidir
            mod_d1: List[Dict[str, Any]] = []
            for idx, s in enumerate(d1_fl_zh):
                tgt = qwen_out.get(f"tr_d1_zh::{idx:04d}", "")
                if p18c.p19_rule_pass(_val_rules_basic, s, tgt, "中文"):
                    rec = _make_record(
                        module="D1_clean_flores_multidir", src=s, target=tgt, target_lang="中文",
                        user_gl=[], source="google/fleurs/da_dk", gen_model=QWEN_MODEL_ID, channel="clean",
                        filter_trace="p19_rule_pass+decontam",
                    )
                    if rec:
                        mod_d1.append(rec)
            for idx, s in enumerate(d1_fl_en):
                tgt = gemma_out.get(f"tr_d1_en::{idx:04d}", "")
                if p18c.p19_rule_pass(_val_rules_basic, s, tgt, "英语"):
                    rec = _make_record(
                        module="D1_clean_flores_multidir", src=s, target=tgt, target_lang="英语",
                        user_gl=[], source="google/fleurs/da_dk", gen_model=GEMMA_MODEL_ID, channel="clean",
                        filter_trace="p19_rule_pass+decontam",
                    )
                    if rec:
                        mod_d1.append(rec)
            for idx, s in enumerate(d1_fl_en2da):
                en_s = gemma_out.get(f"tr_d1_en2da::{idx:04d}", "")
                if p18c.p19_rule_pass(_val_rules_basic, s, en_s, "英语"):
                    rec = _make_record(
                        module="D1_clean_flores_multidir", src=en_s, target=s, target_lang="丹麦语",
                        user_gl=[], source="google/fleurs/da_dk", gen_model=GEMMA_MODEL_ID, channel="clean",
                        filter_trace="p19_rule_pass+decontam",
                    )
                    if rec:
                        mod_d1.append(rec)
            for idx, s in enumerate(d1_fl_zh2da):
                zh_s = qwen_out.get(f"tr_d1_zh2da::{idx:04d}", "")
                if p18c.p19_rule_pass(_val_rules_basic, s, zh_s, "中文"):
                    rec = _make_record(
                        module="D1_clean_flores_multidir", src=zh_s, target=s, target_lang="丹麦语",
                        user_gl=[], source="google/fleurs/da_dk", gen_model=QWEN_MODEL_ID, channel="clean",
                        filter_trace="p19_rule_pass+decontam",
                    )
                    if rec:
                        mod_d1.append(rec)
            for idx, r in enumerate(d1_lex_supp[:200]):
                if not is_clean_lexicon_pair(r["src"], r["target"]):
                    continue
                tgt = gemma_out.get(f"tr_d1_lex_en::{idx:04d}", "")
                if p18c.p19_rule_pass(_val_rules_basic, r["src"], tgt, "英语"):
                    rec = _make_record(
                        module="D1_clean_flores_multidir", src=r["src"], target=tgt, target_lang="英语",
                        user_gl=[], source="dk_lexicon_clean_en", gen_model=GEMMA_MODEL_ID, channel="clean",
                        filter_trace="p19_rule_pass+decontam",
                    )
                    if rec:
                        mod_d1.append(rec)
            for idx, r in enumerate(d1_lex_supp[200:400]):
                if not is_clean_lexicon_pair(r["src"], r["target"]):
                    continue
                en_s = gemma_out.get(f"tr_d1_lex_en2da::{idx:04d}", "")
                if p18c.p19_rule_pass(_val_rules_basic, r["src"], en_s, "英语"):
                    rec = _make_record(
                        module="D1_clean_flores_multidir", src=en_s, target=r["src"], target_lang="丹麦语",
                        user_gl=[], source="dk_lexicon_clean_en2da", gen_model=GEMMA_MODEL_ID, channel="clean",
                        filter_trace="p19_rule_pass+decontam",
                    )
                    if rec:
                        mod_d1.append(rec)
            retention_log["D1_clean_flores_multidir"] = {
                "raw": len(train_fleurs_da) + len(d1_lex_supp),
                "kept": len(mod_d1),
            }

            # Module D2_real_asr_onpolicy
            mod_d2: List[Dict[str, Any]] = []
            for r in train_asr_zh:
                tgt = qwen_out.get(f"tr_asr_zh::{r['sample_id']}", "")
                if p18c.p19_rule_pass(_val_rules_basic, r["noisy_src"], tgt, "中文"):
                    rec = _make_record(
                        module="D2_real_asr_onpolicy", src=r["noisy_src"], target=tgt, target_lang="中文",
                        user_gl=[], source="p11_fleurs_asr", gen_model=QWEN_MODEL_ID, channel="asr",
                        filter_trace=f"p19_rule_pass+{r['onpolicy_bucket']}",
                        sample_weight=r["sample_weight"],
                    )
                    if rec:
                        mod_d2.append(rec)
            for r in train_asr_en:
                tgt = gemma_out.get(f"tr_asr_en::{r['sample_id']}", "")
                if p18c.p19_rule_pass(_val_rules_basic, r["noisy_src"], tgt, "英语"):
                    rec = _make_record(
                        module="D2_real_asr_onpolicy", src=r["noisy_src"], target=tgt, target_lang="英语",
                        user_gl=[], source="p11_fleurs_asr", gen_model=GEMMA_MODEL_ID, channel="asr",
                        filter_trace=f"p19_rule_pass+{r['onpolicy_bucket']}",
                        sample_weight=r["sample_weight"],
                    )
                    if rec:
                        mod_d2.append(rec)
            retention_log["D2_real_asr_onpolicy"] = {"raw": len(train_asr_zh) + len(train_asr_en), "kept": len(mod_d2)}
        finally:
            lex_conn.close()

    # 7. Tokenize with Hy-MT3-1.8B @ max_seq_len=1024 FIRST, then apply dynamic mix quotas!
    from transformers import AutoTokenizer

    tok_dir = work_dir / "hy_mt3_1p8b_base"
    if not tok_dir.is_dir():
        tok_dir = Path("/content/dkapp_p18_work/hy_mt3_1p8b_base")
    tokenizer = AutoTokenizer.from_pretrained(str(tok_dir))

    def _filter_tok_1024(rows: Sequence[Dict[str, Any]]) -> Tuple[List[Dict[str, Any]], int]:
        kept: List[Dict[str, Any]] = []
        dropped = 0
        seen_src_lang: Set[Tuple[str, str]] = set()
        for r in rows:
            nk = (m2.norm_key(r["src"]), str(r["target_lang"]))
            if nk in seen_src_lang:
                dropped += 1
                continue
            p_ids = [HY_BOS_ID, HY_USER_ID] + tokenizer.encode(r["prompt"], add_special_tokens=False) + [HY_ASSISTANT_ID]
            t_ids = tokenizer.encode(r["target"], add_special_tokens=False) + [HY_EOS_ID]
            if len(p_ids) + len(t_ids) > 1024 or len(t_ids) < 2:
                dropped += 1
                continue
            seen_src_lang.add(nk)
            r["seq_len_tokens"] = len(p_ids) + len(t_ids)
            kept.append(r)
        return kept, dropped

    pools = {
        "A_lexicon_bilingual": mod_a,
        "B_glossary_aligned": mod_b,
        "C_real_ocr_onpolicy": mod_c_ocr,
        "C_multiline_clean": mod_c_ml,
        "D1_clean_flores_multidir": mod_d1,
        "D2_real_asr_onpolicy": mod_d2,
    }
    tok_pools: Dict[str, List[Dict[str, Any]]] = {}
    for m_name, m_rows in pools.items():
        rng.shuffle(m_rows)
        kept, drp = _filter_tok_1024(m_rows)
        tok_pools[m_name] = kept
        retention_log[m_name]["post_tok_1024"] = len(kept)
        retention_log[m_name]["tok_or_dup_dropped"] = drp

    targets = m2.compute_dynamic_mix_targets(len(tok_pools["C_real_ocr_onpolicy"]))
    # Ensure multiline share lands strictly in 25%..35% after dynamic selection
    selected: List[Dict[str, Any]] = []
    # Prioritize multiline in B_glossary_aligned up to ~22% and C_real_ocr/C_multiline_clean naturally
    for m_name in (
        "C_real_ocr_onpolicy",
        "C_multiline_clean",
        "B_glossary_aligned",
        "D2_real_asr_onpolicy",
        "D1_clean_flores_multidir",
        "A_lexicon_bilingual",
    ):
        quota = targets[m_name]
        cand = tok_pools[m_name]
        if m_name == "C_real_ocr_onpolicy":
            # Prefer multiline & weighted rows first so multiline OCR is preserved
            cand = sorted(cand, key=lambda r: (0 if r["is_multiline"] else 1, -r["sample_weight"]))
        elif m_name == "B_glossary_aligned":
            b_ml = [r for r in cand if r["is_multiline"]]
            b_sl = [r for r in cand if not r["is_multiline"]]
            take_n = min(quota, len(cand))
            ml_take = min(len(b_ml), int(round(take_n * 0.21)))
            sl_take = min(len(b_sl), take_n - ml_take)
            if ml_take + sl_take < take_n:
                ml_take = min(len(b_ml), take_n - sl_take)
            cand = b_ml[:ml_take] + b_sl[:sl_take]
        selected.extend(cand[:quota])

    # Adjust single-line vs multiline balance if needed to stay strictly inside 25%..35%
    ml_cnt = sum(1 for r in selected if r["is_multiline"])
    ml_ratio = ml_cnt / float(max(1, len(selected)))
    if ml_ratio < 0.255:
        extra_ml = [r for r in tok_pools["C_multiline_clean"] if r["is_multiline"] and r not in selected]
        need = int(0.28 * len(selected)) - ml_cnt
        selected.extend(extra_ml[: max(0, need)])
    elif ml_ratio > 0.345:
        # Top up single-line D1 / A within <=40% A_lexicon cap
        need_single = int(ml_cnt / 0.32) - len(selected)
        extra_d1 = [r for r in tok_pools["D1_clean_flores_multidir"] if not r["is_multiline"] and r not in selected]
        selected.extend(extra_d1[: max(0, need_single)])

    rng.shuffle(selected)

    # Hard Post-Tokenization Assertions
    n_tot = len(selected)
    mod_counts = Counter(r["module"] for r in selected)
    final_ml_ratio = sum(1 for r in selected if r["is_multiline"]) / float(max(1, n_tot))
    a_ratio = mod_counts["A_lexicon_bilingual"] / float(max(1, n_tot))
    c_ocr_ratio = mod_counts["C_real_ocr_onpolicy"] / float(max(1, n_tot))
    b_ratio = mod_counts["B_glossary_aligned"] / float(max(1, n_tot))
    b_ml_rows = sum(1 for r in selected if r["module"] == "B_glossary_aligned" and r["is_multiline"])
    b_ml_ratio = b_ml_rows / float(max(1, mod_counts["B_glossary_aligned"]))

    assert n_tot >= 12000, f"Total rows {n_tot} < 12000"
    assert 0.25 <= final_ml_ratio <= 0.35, f"Multiline ratio {final_ml_ratio:.4f} outside [0.25, 0.35]"
    assert a_ratio <= 0.40, f"A_lexicon_bilingual ratio {a_ratio:.4f} > 0.40"
    assert 0.15 <= c_ocr_ratio <= 0.20, f"C_real_ocr_onpolicy ratio {c_ocr_ratio:.4f} outside [0.15, 0.20]"
    assert 0.145 <= b_ratio <= 0.21, f"B_glossary_aligned ratio {b_ratio:.4f} outside [0.145, 0.21]"
    assert 0.15 <= b_ml_ratio <= 0.28, f"B_glossary_aligned multiline ratio {b_ml_ratio:.4f} outside [0.15, 0.28]"

    non_rev = [r for r in selected if not (r["target_lang"] == "丹麦语" and "euro_floor" in r["seed_cell"])]
    rule_ok_n = sum(1 for r in non_rev if p18c.p19_rule_pass(_val_rules_basic, r["src"], r["target"], r["target_lang"]))
    assert rule_ok_n == len(non_rev), f"p19_rule_pass failed on {len(non_rev) - rule_ok_n} rows!"
    assert sum(1 for r in selected if r["source"] == "dk_lexicon_multiline_blocks") == 0
    assert not any(_HTML_RESIDUAL_RE.search(r["src"]) or _HTML_RESIDUAL_RE.search(r["target"]) for r in selected)
    assert not any(r["src"].count("/") >= 4 and r["sample_weight"] > 1.0 for r in selected)

    for r in selected:
        for fld in m2.REQUIRED_PROVENANCE_FIELDS:
            assert r.get(fld), f"Missing provenance field {fld}"
        assert "gemini" not in str(r["generator_model"]).lower()
        assert "hy-mt" not in str(r["generator_model"]).lower()

    # Write all frozen outputs atomically
    train_sha = m2.atomic_write_jsonl(p19_dir / "p19_train_mix.jsonl", selected, write_sha256=True)
    val_ml_sha = m2.atomic_write_jsonl(p19_dir / "p19_internal_val_multiline.jsonl", val_ml_rows, write_sha256=True)
    zh2da_sha = m2.atomic_write_jsonl(p19_dir / "p19_eval_zh2da_flores.jsonl", eval_zh2da_rows, write_sha256=True)
    val_c50_sha = m2.atomic_write_jsonl(p19_dir / "p19_internal_val_clean_50.jsonl", val_clean50_rows, write_sha256=True)

    # Stratified 50-sample human audit pack
    audit_50: List[Dict[str, Any]] = []
    for m_name, k_take in (
        ("A_lexicon_bilingual", 8),
        ("B_glossary_aligned", 10),
        ("C_real_ocr_onpolicy", 12),
        ("C_multiline_clean", 8),
        ("D1_clean_flores_multidir", 6),
        ("D2_real_asr_onpolicy", 6),
    ):
        sub = [r for r in selected if r["module"] == m_name]
        if m_name in ("C_real_ocr_onpolicy", "D2_real_asr_onpolicy"):
            w_sub = [r for r in sub if r["sample_weight"] > 1.0]
            u_sub = [r for r in sub if r["sample_weight"] <= 1.0]
            audit_50.extend(w_sub[: k_take // 2] + u_sub[: k_take - len(w_sub[: k_take // 2])])
        else:
            audit_50.extend(sub[:k_take])
    audit50_sha = m2.atomic_write_jsonl(p19_dir / "p19_m2_human_audit_50.jsonl", audit_50[:50], write_sha256=True)

    grid_summary = m2.build_seed_grid_summary(selected)
    lang_counts = Counter(r["target_lang"] for r in selected)
    weighted_cnt = sum(1 for r in selected if r["sample_weight"] > 1.0)
    audit_report = {
        "total_train_rows": n_tot,
        "p19_train_mix_sha256": train_sha,
        "p19_internal_val_multiline_n": len(val_ml_rows),
        "p19_internal_val_multiline_sha256": val_ml_sha,
        "p19_eval_zh2da_flores_n": len(eval_zh2da_rows),
        "p19_eval_zh2da_flores_sha256": zh2da_sha,
        "p19_internal_val_clean_50_n": len(val_clean50_rows),
        "p19_internal_val_clean_50_sha256": val_c50_sha,
        "p19_m2_human_audit_50_sha256": audit50_sha,
        "module_counts": dict(mod_counts),
        "module_shares": {k: round(v / float(n_tot), 4) for k, v in mod_counts.items()},
        "target_lang_counts": dict(lang_counts),
        "multiline_rows": sum(1 for r in selected if r["is_multiline"]),
        "multiline_share": round(final_ml_ratio, 4),
        "b_glossary_multiline_rows": b_ml_rows,
        "b_glossary_multiline_share": round(b_ml_ratio, 4),
        "onpolicy_weighted_rows": weighted_cnt,
        "retention_by_module": retention_log,
        "seed_grid_4d_summary": grid_summary,
        "zero_eval_leakage_verified": True,
        "zero_gemini_or_hymt3_verified": True,
        "non_rev_floor_p19_rule_pass_rate": 1.0,
        "non_rev_floor_p19_rule_pass_counts": f"{rule_ok_n}/{len(non_rev)}",
        "b_glossary_senses0_only": True,
        "dk_lexicon_multiline_blocks_count": 0,
    }
    m2.atomic_write_json(p19_dir / "p19_m2_retention_and_grid_audit.json", audit_report, write_sha256=True)

    md_lines = [
        "# DKApp P19 M2 数据留存率与四维种子网格审计报告\n",
        f"- **总训练样本数**：`{n_tot}`（`max_seq_len=1024` 分词过滤后，零物理复制）",
        f"- **多行样本占比**：`{audit_report['multiline_rows']} / {n_tot} ({final_ml_ratio*100:.2f}%)`（硬门禁 `25%–35%`）",
        f"- **B_glossary 多行占比**：`{b_ml_rows} / {mod_counts['B_glossary_aligned']} ({b_ml_ratio*100:.2f}%)`（目标 `~20%`）",
        f"- **A_lexicon 占比**：`{a_ratio*100:.2f}%`（硬上限 `<= 40%`）",
        f"- **全库非反向楼层 `p19_rule_pass`**：`{rule_ok_n}/{len(non_rev)} (100.00%)`；`senses[0]`-only=`True`；`dk_lexicon_multiline_blocks=0`",
        f"- **On-Policy 加权样本数（sample_weight=1.75）**：`{weighted_cnt}`\n",
        "## 各模块留存与最终配比",
        "| 模块 | 原始候选 | 过滤+去污染+1024分词后 | 最终入库 | 占比 |",
        "|---|---:|---:|---:|---:|",
    ]
    for m_name, cnt in mod_counts.items():
        rl = retention_log[m_name]
        md_lines.append(f"| `{m_name}` | {rl['raw']} | {rl['post_tok_1024']} | {cnt} | {cnt/n_tot*100:.2f}% |")
    md_lines.append("\n## 4D 种子网格覆盖（独立单元数：`{}`）".format(grid_summary["unique_4d_cells"]))
    md_lines.append(f"- Domain: `{json.dumps(grid_summary['by_domain'], ensure_ascii=False)}`")
    md_lines.append(f"- Phenomenon: `{json.dumps(grid_summary['by_phenomenon'], ensure_ascii=False)}`")
    md_lines.append(f"- Channel: `{json.dumps(grid_summary['by_channel'], ensure_ascii=False)}`")
    md_lines.append(f"- Direction: `{json.dumps(grid_summary['by_direction'], ensure_ascii=False)}`")
    m2.atomic_write_bytes(
        p19_dir / "p19_m2_retention_and_grid_audit.md",
        ("\n".join(md_lines) + "\n").encode("utf-8"),
        write_sha256=True,
    )
    print("[C2 DONE] Total=", n_tot, "multiline=", round(final_ml_ratio, 4), flush=True)
    return audit_report


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description="P19 M2 Stage C2: Dual-Teacher Distillation & Dataset Assembly")
    ap.add_argument("--repo-root", default="/content/DKApp")
    ap.add_argument("--p19-dir", default="/content/drive/MyDrive/dkapp_p19_surgical")
    ap.add_argument("--p16-dir", default="/content/drive/MyDrive/dkapp_p16_ocr_real")
    ap.add_argument("--p18-dir", default="/content/drive/MyDrive/dkapp_p18_surgical")
    ap.add_argument("--p82-dir", default="/content/drive/MyDrive/dkapp_p8_2_surgical")
    ap.add_argument("--p15-dir", default="/content/drive/MyDrive/dkapp_p14_p15_sync")
    ap.add_argument("--work-dir", default="/content/p19_work")
    args = ap.parse_args(argv)
    run_stage_c2(args)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
