"""Build Plan A Pinyin-to-Hanzi dataset shards and held-out eval set.

Supports two stages with strict deterministic zero-leakage partitioning:
  --stage fast : Builds eval_set.jsonl (2,000 samples) + fast 5% train shards
                 (~450K-550K samples), copies to Drive, writes FAST_READY.
  --stage rest : Processes all remaining 95% records across Wiki, Zhihu, LCCC,
                 Bilibili, and Rednote, appends non-colliding shards after
                 FAST_READY, verifies integrity, and writes CORE_DONE.json.
"""

from __future__ import annotations

import argparse
import csv
import glob
import html
import json
import multiprocessing as mp
import os
import random
import re
import shutil
import sys
import time
from collections import Counter
from typing import Any, Iterator

import opencc
import pyarrow as pa
import pyarrow.parquet as pq
from transformers import AutoTokenizer

os.environ.setdefault("TOKENIZERS_PARALLELISM", "false")

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, SCRIPT_DIR)

from pinyin_utils import (
    build_pinyin_token_ids,
    clean_lccc_text,
    get_pinyin_vocab,
    load_pinyin_dicts,
    text_to_pinyin_str,
)

RAW_DIR = "/content/work/raw"
WIKI_PATH = os.path.join(
    RAW_DIR, "fjcanyue__wikipedia-zh-cn/wikipedia-zh-cn-20260501.json"
)
ZHIHU_GLOB = os.path.join(RAW_DIR, "wangrui6__Zhihu-KOL/data/*.parquet")
LCCC_PATH = os.path.join(RAW_DIR, "hysi-lab__lccc_large/lccc_large.jsonl")
BILI_PATH = os.path.join(
    RAW_DIR, "theblackcat102__bilibili_comments_sharegpt/train.jsonl"
)
REDNOTE_PATH = os.path.join(
    RAW_DIR, "FreshCrawl__rednote-xiaohongshu-notes/rednote_notes.csv"
)

LOCAL_INIT_DIR = "/content/work/init_model"
DRIVE_INIT_DIR = "/content/drive/MyDrive/pinyin_llm/init_model"
LOCAL_SHARDS_DIR = "/content/work/dataset_shards"
DRIVE_SHARDS_DIR = "/content/drive/MyDrive/pinyin_llm/dataset_shards"
EVAL_SET_PATH = "/content/drive/MyDrive/pinyin_llm/eval_set.jsonl"
FAST_READY_PATH = os.path.join(LOCAL_SHARDS_DIR, "FAST_READY")
FAST_STATS_PATH = "/content/work/logs/fast_stats.json"
CORE_DONE_LOCAL = os.path.join(LOCAL_SHARDS_DIR, "CORE_DONE.json")
CORE_DONE_DRIVE = os.path.join(DRIVE_SHARDS_DIR, "CORE_DONE.json")

PARQUET_SCHEMA = pa.schema(
    [
        ("input_ids", pa.list_(pa.int32())),
        ("out_start", pa.int16()),
        ("seq_len", pa.int16()),
    ]
)

RE_ZW = re.compile(r"[\u200b\u200c\u200d\ufeff\u00ad\u200e\u200f]")
RE_HTML = re.compile(r"<[^>]{1,120}>")
RE_MD_LINK = re.compile(r"\[([^\]]{1,80})\]\([^)]{1,200}\)")
RE_URL = re.compile(r"https?://\S+|www\.\S+")
RE_BRACKET_SPAM = re.compile(r"\[[^\]]{1,16}\]")
RE_HASHTAG = re.compile(r"#[^#\n]{1,40}#?")
RE_EMOJI = re.compile(r"[\U00010000-\U0010ffff\u2600-\u27bf\ufe0f]+")
RE_MULTI_WS = re.compile(r"[ \t\u3000]+")
RE_MD_MARK = re.compile(r"\*{1,3}|^#{1,6}\s*", flags=re.M)
RE_TITLE_PAREN = re.compile(r"\s*[（(][^()（）]{1,30}[)）]\s*$")
RE_HANZI = re.compile(r"[\u4e00-\u9fff]")
RE_VALID_RUN = re.compile(r"[\u4e00-\u9fffA-Za-z0-9]+")
RE_VALID_OUT = re.compile(r"^[\u4e00-\u9fffA-Za-z0-9]+$")
RE_PURE_HANZI = re.compile(r"^[\u4e00-\u9fff]+$")
RE_LONG_ASCII_OR_DIGITS = re.compile(r"[A-Za-z]{8,}|[0-9]{6,}")
RE_VALID_PY = re.compile(r"^[a-z0-9]+$")

SPAN_TOKEN_CHOICES = (1, 1, 2, 2, 2, 3, 3, 4, 5, 6, 8)


# ---------------- Partitioning (Zero Leakage) ----------------


def is_eval_idx(source_sub: str, idx: int) -> bool:
    """Deterministic hold-out indices, disjoint from idx % 20 == 1."""
    if source_sub in ("wiki", "zhihu", "lccc"):
        return (idx % 1000) == 0
    if source_sub == "bili":
        return (idx % 50) == 0
    if source_sub == "rednote":
        return (idx % 30) == 0
    raise ValueError(f"Unknown source_sub: {source_sub}")


def is_selected_for_stage(source_sub: str, idx: int, stage: str) -> bool:
    """Return True iff (source_sub, idx) belongs to train split for `stage`."""
    if is_eval_idx(source_sub, idx):
        return False
    if source_sub == "lccc" and ((idx // 20) % 16) not in (0, 1, 2):
        return False
    is_fast = (idx % 20) == 1
    return is_fast if stage == "fast" else (not is_fast)


# ---------------- Worker Context ----------------


class _WorkerCtx:
    cc: opencc.OpenCC
    tokenizer: Any
    backend_tok: Any
    tok_adapter: Any
    syl_set: set[str]
    py_tok_to_id: dict[str, int]
    ctx_id: int
    py_id: int
    out_id: int
    eos_id: int
    max_len: int
    seed: int


class _BackendTokAdapter:
    def __init__(self, backend_tok: Any) -> None:
        self._bt = backend_tok

    def encode(self, s: str, add_special_tokens: bool = False) -> list[int]:
        return self._bt.encode(s, add_special_tokens=add_special_tokens).ids


_W = _WorkerCtx()


def _init_worker(init_dir: str, max_len: int, seed: int) -> None:
    os.environ["TOKENIZERS_PARALLELISM"] = "false"
    load_pinyin_dicts()
    syl_set, _, _ = get_pinyin_vocab()
    with open(os.path.join(init_dir, "init_meta.json"), "r", encoding="utf-8") as f:
        meta = json.load(f)
    tokenizer = AutoTokenizer.from_pretrained(init_dir)
    _W.cc = opencc.OpenCC("t2s")
    _W.tokenizer = tokenizer
    _W.backend_tok = tokenizer._tokenizer
    _W.tok_adapter = _BackendTokAdapter(_W.backend_tok)
    _W.syl_set = syl_set
    _W.py_tok_to_id = meta["py_token_to_id"]
    _W.ctx_id = int(meta["special_token_ids"]["ctx"])
    _W.py_id = int(meta["special_token_ids"]["py"])
    _W.out_id = int(meta["special_token_ids"]["out"])
    _W.eos_id = int(meta["special_token_ids"]["eos"])
    _W.max_len = max_len
    _W.seed = seed


# ---------------- Text Cleaning & Validation ----------------


def clean_text(
    s: str, cc: opencc.OpenCC, is_rednote: bool = False, is_bili: bool = False
) -> str:
    if not s:
        return ""
    s = html.unescape(s)
    s = cc.convert(s)
    s = RE_ZW.sub("", s).replace("\xa0", " ")
    s = RE_HTML.sub(" ", s)
    s = RE_MD_LINK.sub(r"\1", s)
    s = RE_URL.sub("", s)
    if is_rednote:
        s = RE_HASHTAG.sub(" ", s)
        s = re.sub(r"#\S*$", "", s)
        s = re.sub(r"\[[^\]]*$", "", s)
    s = RE_BRACKET_SPAM.sub("", s)
    s = RE_EMOJI.sub("", s)
    if is_bili:
        s = s.strip()
        if len(s) >= 2 and s[0] == '"' and s[-1] == '"':
            s = s[1:-1].strip()
    s = RE_MD_MARK.sub("", s)
    s = RE_MULTI_WS.sub(" ", s)
    s = re.sub(r"\n{2,}", "\n", s)
    return s.strip()


def is_good_out(s: str, allow_1char: bool = False) -> tuple[bool, bool]:
    """Validate target string and return (is_valid, is_pure_hanzi)."""
    n = len(s)
    if allow_1char:
        ok = n == 1 and bool(RE_PURE_HANZI.match(s))
        return ok, ok
    if n < 2 or n > 24 or not RE_VALID_OUT.match(s):
        return False, False
    hz = len(RE_HANZI.findall(s))
    if hz < 1 or (hz / n) < 0.70:
        return False, False
    is_pure = hz == n
    if not is_pure:
        if (n - hz) > 7 or RE_LONG_ASCII_OR_DIGITS.search(s):
            return False, False
    return True, is_pure


def pick_mode(out_s: str, rng: random.Random) -> str:
    """Sample augmentation mode matching 75% full / 12.5% jianpin / 12.5% mixed."""
    hz_cnt = len(RE_HANZI.findall(out_s))
    if hz_cnt < 2:
        return "jianpin" if rng.random() < 0.125 else "full"
    r = rng.random()
    if r < 0.125:
        return "jianpin"
    if r < 0.259:
        return "mixed"
    return "full"


def build_ctx(
    ctx_raw: str, out_s: str, rng: random.Random, p_empty: float
) -> str | None:
    """Format context (empty or 4-96 chars). Returns None if 1-char lacks ctx."""
    if len(out_s) == 1:
        if not ctx_raw or len(ctx_raw) < 4:
            return None
        ctx = ctx_raw[-96:].lstrip()
        return ctx if len(ctx) >= 4 else None
    if not ctx_raw or len(ctx_raw) < 4 or rng.random() < p_empty:
        return ""
    ctx = ctx_raw[-96:].lstrip()
    return ctx if len(ctx) >= 4 else ""


def encode_sample(
    source_group: str,
    ctx: str,
    out_s: str,
    rng: random.Random,
    forced_mode: str | None = None,
) -> tuple[str, str, list[int], int, int, str] | None:
    """Convert (ctx, out_s) into Plan A tokenized sequence + metadata."""
    mode = forced_mode if forced_mode else pick_mode(out_s, rng)
    if mode == "mixed" and len(RE_HANZI.findall(out_s)) < 2:
        mode = "full"

    py_raw = text_to_pinyin_str(out_s, mode=mode, rng=rng)
    if not py_raw or not RE_VALID_PY.match(py_raw):
        return None

    py_ids = build_pinyin_token_ids(
        py_raw, _W.py_tok_to_id, _W.tok_adapter, syllable_set=_W.syl_set
    )
    out_ids = _W.backend_tok.encode(out_s, add_special_tokens=False).ids
    if not py_ids or not out_ids:
        return None

    overhead = 4 + len(py_ids) + len(out_ids)
    if overhead > _W.max_len:
        return None

    ctx_ids = (
        _W.backend_tok.encode(ctx, add_special_tokens=False).ids if ctx else []
    )
    ctx_budget = _W.max_len - overhead
    if len(ctx_ids) > ctx_budget:
        ctx_ids = ctx_ids[-ctx_budget:] if ctx_budget > 0 else []

    input_ids = (
        [_W.ctx_id]
        + ctx_ids
        + [_W.py_id]
        + py_ids
        + [_W.out_id]
        + out_ids
        + [_W.eos_id]
    )
    out_start = 1 + len(ctx_ids) + 1 + len(py_ids) + 1
    seq_len = len(input_ids)
    return (source_group, mode, input_ids, out_start, seq_len, py_raw)


def slice_run_candidate(
    doc: str,
    st: int,
    ed: int,
    run_s: str,
    rng: random.Random,
    prefix_offset: int,
    mix_keep_prob: float,
) -> tuple[int, str] | None:
    """Extract a clean whole clause, token-aligned phrase, or 1-char target."""
    if len(run_s) <= 24 and rng.random() < 0.40:
        t_st, t_ed = st, ed
        allow_1char = False
    else:
        offs = _W.backend_tok.encode(run_s, add_special_tokens=False).offsets
        if not offs:
            return None
        k0 = rng.randrange(len(offs))
        tok_start, tok_end = offs[k0]
        # Avoid cutting in the middle of an ASCII/digit run
        if tok_start > 0 and run_s[tok_start].isascii() and run_s[tok_start - 1].isascii():
            return None
        if (prefix_offset + st + tok_start) >= 4 and rng.random() < 0.055:
            t_st = st + tok_start
            t_ed = t_st + 1
            allow_1char = True
        elif len(offs) == 1 and len(run_s) >= 4 and RE_PURE_HANZI.match(run_s) and rng.random() < 0.50:
            mid = len(run_s) // 2
            if rng.random() < 0.5:
                t_st, t_ed = st, st + mid
            else:
                t_st, t_ed = st + mid, ed
            allow_1char = False
        elif (tok_end - tok_start) >= 4 and RE_PURE_HANZI.match(run_s[tok_start:tok_end]) and rng.random() < 0.25:
            mid = tok_start + (tok_end - tok_start) // 2
            if rng.random() < 0.5:
                t_st, t_ed = st + tok_start, st + mid
            else:
                t_st, t_ed = st + mid, st + tok_end
            allow_1char = False
        else:
            span_toks = rng.choice(SPAN_TOKEN_CHOICES)
            k1 = min(len(offs) - 1, k0 + span_toks - 1)
            while k1 > k0 and (offs[k1][1] - tok_start) > 24:
                k1 -= 1
            local_end = offs[k1][1]
            # Avoid cutting inside an ASCII/digit run at the right edge
            if local_end < len(run_s) and run_s[local_end - 1].isascii() and run_s[local_end].isascii():
                while k1 + 1 < len(offs) and (offs[k1 + 1][1] - tok_start) <= 24:
                    k1 += 1
                    local_end = offs[k1][1]
                    if local_end >= len(run_s) or not run_s[local_end].isascii():
                        break
                if local_end < len(run_s) and run_s[local_end - 1].isascii() and run_s[local_end].isascii():
                    return None
            t_st = st + tok_start
            t_ed = st + local_end
            allow_1char = False

    out_s = doc[t_st:t_ed]
    ok, is_pure = is_good_out(out_s, allow_1char=allow_1char)
    if not ok:
        return None
    if not is_pure and rng.random() >= mix_keep_prob:
        return None
    return t_st, out_s


def extract_doc_pairs(
    doc: str,
    n_target: int,
    rng: random.Random,
    p_empty_ctx: float,
    mix_keep_prob: float,
    allow_reuse: bool = False,
) -> list[tuple[str, str]]:
    """Extract up to `n_target` (ctx, out) pairs from cleaned text `doc`."""
    runs = [
        (m.start(), m.end(), m.group(0))
        for m in RE_VALID_RUN.finditer(doc)
        if len(m.group(0)) >= 2
    ]
    if not runs:
        return []

    pairs: list[tuple[str, str]] = []
    if allow_reuse:
        candidates = list(runs)
        rng.shuffle(candidates)
        attempts = max(n_target * 2, len(candidates))
        for a in range(attempts):
            if len(pairs) >= n_target:
                break
            st, ed, run_s = candidates[a % len(candidates)]
            res = slice_run_candidate(doc, st, ed, run_s, rng, 0, mix_keep_prob)
            if res is None:
                continue
            t_st, out_s = res
            ctx = build_ctx(doc[:t_st], out_s, rng, p_empty_ctx)
            if ctx is not None:
                pairs.append((ctx, out_s))
    else:
        rng.shuffle(runs)
        for st, ed, run_s in runs:
            if len(pairs) >= n_target:
                break
            res = slice_run_candidate(doc, st, ed, run_s, rng, 0, mix_keep_prob)
            if res is None:
                continue
            t_st, out_s = res
            ctx = build_ctx(doc[:t_st], out_s, rng, p_empty_ctx)
            if ctx is not None:
                pairs.append((ctx, out_s))
    return pairs


# ---------------- Source Record Processors ----------------


def process_wiki_record(
    idx: int, raw_line: str, rng: random.Random, for_eval: bool = False
) -> list[tuple[str, str]]:
    try:
        obj = json.loads(raw_line)
    except Exception:
        return []
    title_raw = clean_text(obj.get("title") or "", _W.cc)
    title = RE_TITLE_PAREN.sub("", title_raw).strip()
    text = clean_text(obj.get("text") or "", _W.cc)
    if len(text) < 10:
        return []

    pairs: list[tuple[str, str]] = []
    ok_t, is_pure_t = is_good_out(title)
    if ok_t and len(RE_HANZI.findall(title)) >= 2:
        if is_pure_t or rng.random() < 0.70:
            pos = text.find(title, 6)
            if pos >= 6 and rng.random() < 0.85:
                ctx = build_ctx(text[:pos], title, rng, p_empty=0.0)
            else:
                ctx = ""
            if ctx is not None:
                pairs.append((ctx, title))

    if for_eval and pairs and rng.random() < 0.25:
        return pairs[:1]

    L = len(text)
    if for_eval:
        n_body = 1
    elif L < 180:
        n_body = 1
    elif L < 520:
        n_body = 2
    elif L < 1400:
        n_body = 3
    elif L < 3500:
        n_body = 4
    else:
        n_body = 5

    body_pairs = extract_doc_pairs(
        text,
        n_target=n_body,
        rng=rng,
        p_empty_ctx=0.05 if for_eval else 0.0,
        mix_keep_prob=0.60,
        allow_reuse=False,
    )
    if for_eval:
        all_p = body_pairs if body_pairs else pairs
        return all_p[:1]
    pairs.extend(body_pairs)
    return pairs


def process_zhihu_record(
    idx: int, row: tuple[str, str], rng: random.Random, for_eval: bool = False
) -> list[tuple[str, str]]:
    instr, resp = row
    q = clean_text(instr or "", _W.cc)
    a = clean_text(resp or "", _W.cc)
    if len(a) < 8:
        return []
    full = f"{q}\n{a}".strip() if q else a
    L = len(a)
    if for_eval:
        n_target = 1
    elif L < 120:
        n_target = 1
    elif L < 420:
        n_target = 2
    elif L < 1300:
        n_target = 3
    else:
        n_target = 4

    return extract_doc_pairs(
        full,
        n_target=n_target,
        rng=rng,
        p_empty_ctx=0.15,
        mix_keep_prob=0.75,
        allow_reuse=False,
    )


def process_lccc_record(
    idx: int, raw_line: str, rng: random.Random, for_eval: bool = False
) -> list[tuple[str, str]]:
    try:
        turns = json.loads(raw_line)
    except Exception:
        return []
    if not isinstance(turns, list) or not turns:
        return []
    cleaned: list[str] = []
    for t in turns:
        if not isinstance(t, str):
            continue
        s = clean_lccc_text(_W.cc.convert(t))
        s = RE_BRACKET_SPAM.sub("", s)
        s = RE_EMOJI.sub("", s)
        s = RE_MULTI_WS.sub(" ", s).strip()
        if s:
            cleaned.append(s)
    if not cleaned:
        return []

    turn_indices = list(range(len(cleaned)))
    if len(cleaned) > 1 and rng.random() < 0.85:
        later = turn_indices[1:]
        rng.shuffle(later)
        ordered = later + [0]
    else:
        rng.shuffle(turn_indices)
        ordered = turn_indices

    for k in ordered:
        cur = cleaned[k]
        runs = [
            (m.start(), m.end(), m.group(0))
            for m in RE_VALID_RUN.finditer(cur)
            if len(m.group(0)) >= 2
        ]
        if not runs:
            continue
        rng.shuffle(runs)
        prev_ctx = "\n".join(cleaned[:k])
        prefix_off = len(prev_ctx) + (1 if prev_ctx else 0)
        for st, ed, run_s in runs:
            res = slice_run_candidate(cur, st, ed, run_s, rng, prefix_off, 1.0)
            if res is None:
                continue
            t_st, out_s = res
            raw_ctx = (
                f"{prev_ctx}\n{cur[:t_st]}" if prev_ctx else cur[:t_st]
            ).lstrip("\n")
            ctx = build_ctx(raw_ctx, out_s, rng, p_empty=0.15)
            if ctx is not None:
                return [(ctx, out_s)]
    return []


def process_bili_record(
    idx: int, raw_line: str, rng: random.Random, for_eval: bool = False
) -> list[tuple[str, str]]:
    try:
        obj = json.loads(raw_line)
    except Exception:
        return []
    convs = obj.get("conversations") or []
    turns: list[str] = []
    for c in convs:
        if c.get("from") == "system":
            continue
        txt = clean_text(c.get("value") or "", _W.cc, is_bili=True)
        if len(RE_HANZI.findall(txt)) >= 2:
            turns.append(txt)
    if not turns:
        return []

    doc = "\n".join(turns)
    runs_cnt = sum(1 for m in RE_VALID_RUN.finditer(doc) if len(m.group(0)) >= 2)
    if runs_cnt == 0:
        return []
    n_target = 1 if for_eval else min(18, max(2, runs_cnt * 2))
    return extract_doc_pairs(
        doc,
        n_target=n_target,
        rng=rng,
        p_empty_ctx=0.15,
        mix_keep_prob=1.0,
        allow_reuse=not for_eval,
    )


def process_rednote_record(
    idx: int, row: tuple[str, str], rng: random.Random, for_eval: bool = False
) -> list[tuple[str, str]]:
    title_raw, post_raw = row
    t = clean_text(title_raw or "", _W.cc, is_rednote=True)
    p = clean_text(post_raw or "", _W.cc, is_rednote=True)
    if t and p:
        prefix = t[: min(8, len(t))]
        doc = p if prefix and p.startswith(prefix) else f"{t}\n{p}"
    else:
        doc = t or p
    if len(RE_HANZI.findall(doc)) < 4:
        return []
    runs_cnt = sum(1 for m in RE_VALID_RUN.finditer(doc) if len(m.group(0)) >= 2)
    if runs_cnt == 0:
        return []
    n_target = 1 if for_eval else min(24, max(2, runs_cnt * 3))
    return extract_doc_pairs(
        doc,
        n_target=n_target,
        rng=rng,
        p_empty_ctx=0.15,
        mix_keep_prob=1.0,
        allow_reuse=not for_eval,
    )


def _process_chunk(
    chunk: tuple[str, list[tuple[int, Any]]],
) -> list[tuple[str, str, list[int], int, int]]:
    source_sub, items = chunk
    source_group = "bili_rednote" if source_sub in ("bili", "rednote") else source_sub
    out_rows: list[tuple[str, str, list[int], int, int]] = []

    sub_salt = {"wiki": 1, "zhihu": 2, "lccc": 3, "bili": 4, "rednote": 5}[source_sub]
    for idx, payload in items:
        rng = random.Random(_W.seed ^ (idx * 1000003 + sub_salt * 97))
        if source_sub == "wiki":
            pairs = process_wiki_record(idx, payload, rng, for_eval=False)
        elif source_sub == "zhihu":
            pairs = process_zhihu_record(idx, payload, rng, for_eval=False)
        elif source_sub == "lccc":
            pairs = process_lccc_record(idx, payload, rng, for_eval=False)
        elif source_sub == "bili":
            pairs = process_bili_record(idx, payload, rng, for_eval=False)
        elif source_sub == "rednote":
            pairs = process_rednote_record(idx, payload, rng, for_eval=False)
        else:
            pairs = []

        for ctx, out_s in pairs:
            enc = encode_sample(source_group, ctx, out_s, rng)
            if enc is not None:
                sg, mode, input_ids, out_start, seq_len, _ = enc
                out_rows.append((sg, mode, input_ids, out_start, seq_len))
    return out_rows


# ---------------- Raw Iterators ----------------


def iter_wiki_batches(
    stage: str, batch_size: int
) -> Iterator[tuple[str, list[tuple[int, str]]]]:
    batch: list[tuple[int, str]] = []
    with open(WIKI_PATH, "r", encoding="utf-8") as f:
        for idx, line in enumerate(f):
            if is_selected_for_stage("wiki", idx, stage):
                batch.append((idx, line))
                if len(batch) >= batch_size:
                    yield ("wiki", batch)
                    batch = []
    if batch:
        yield ("wiki", batch)


def iter_zhihu_batches(
    stage: str, batch_size: int
) -> Iterator[tuple[str, list[tuple[int, tuple[str, str]]]]]:
    batch: list[tuple[int, tuple[str, str]]] = []
    idx = 0
    for p in sorted(glob.glob(ZHIHU_GLOB)):
        pf = pq.ParquetFile(p)
        for rg_idx in range(pf.num_row_groups):
            tbl = pf.read_row_group(rg_idx, columns=["INSTRUCTION", "RESPONSE"])
            inst_col = tbl["INSTRUCTION"].to_pylist()
            resp_col = tbl["RESPONSE"].to_pylist()
            for q, a in zip(inst_col, resp_col):
                if is_selected_for_stage("zhihu", idx, stage):
                    batch.append((idx, (q or "", a or "")))
                    if len(batch) >= batch_size:
                        yield ("zhihu", batch)
                        batch = []
                idx += 1
    if batch:
        yield ("zhihu", batch)


def iter_lccc_batches(
    stage: str, batch_size: int
) -> Iterator[tuple[str, list[tuple[int, str]]]]:
    batch: list[tuple[int, str]] = []
    with open(LCCC_PATH, "r", encoding="utf-8") as f:
        for idx, line in enumerate(f):
            if is_selected_for_stage("lccc", idx, stage):
                batch.append((idx, line))
                if len(batch) >= batch_size:
                    yield ("lccc", batch)
                    batch = []
    if batch:
        yield ("lccc", batch)


def iter_bili_batches(
    stage: str, batch_size: int
) -> Iterator[tuple[str, list[tuple[int, str]]]]:
    batch: list[tuple[int, str]] = []
    with open(BILI_PATH, "r", encoding="utf-8") as f:
        for idx, line in enumerate(f):
            if is_selected_for_stage("bili", idx, stage):
                batch.append((idx, line))
                if len(batch) >= batch_size:
                    yield ("bili", batch)
                    batch = []
    if batch:
        yield ("bili", batch)


def iter_rednote_batches(
    stage: str, batch_size: int
) -> Iterator[tuple[str, list[tuple[int, tuple[str, str]]]]]:
    batch: list[tuple[int, tuple[str, str]]] = []
    with open(REDNOTE_PATH, "r", encoding="utf-8", errors="replace") as f:
        for idx, row in enumerate(csv.DictReader(f)):
            if is_selected_for_stage("rednote", idx, stage):
                batch.append((idx, (row.get("title") or "", row.get("post_text") or "")))
                if len(batch) >= batch_size:
                    yield ("rednote", batch)
                    batch = []
    if batch:
        yield ("rednote", batch)


def interleaved_chunks(stage: str) -> Iterator[tuple[str, list[tuple[int, Any]]]]:
    """Interleave raw batches proportionally so every shard is well mixed."""
    if stage == "fast":
        streams = [
            ("wiki", iter_wiki_batches(stage, 600), 1),
            ("zhihu", iter_zhihu_batches(stage, 400), 1),
            ("lccc", iter_lccc_batches(stage, 900), 1),
            ("bili", iter_bili_batches(stage, 12), 1),
            ("rednote", iter_rednote_batches(stage, 6), 1),
        ]
    else:
        streams = [
            ("wiki", iter_wiki_batches(stage, 2500), 1),
            ("zhihu", iter_zhihu_batches(stage, 1700), 1),
            ("lccc", iter_lccc_batches(stage, 3800), 1),
            ("bili", iter_bili_batches(stage, 40), 1),
            ("rednote", iter_rednote_batches(stage, 22), 1),
        ]

    active = [[name, it, weight] for name, it, weight in streams]
    while active:
        next_active = []
        for entry in active:
            name, it, weight = entry
            exhausted = False
            for _ in range(weight):
                try:
                    yield next(it)
                except StopIteration:
                    exhausted = True
                    break
            if not exhausted:
                next_active.append(entry)
        active = next_active


# ---------------- Eval Set Generation ----------------


def _build_eval_worker(init_dir: str, max_len: int, seed: int) -> dict[str, Any]:
    """Build deterministic 2,000-sample eval_set.jsonl (500 per source group)."""
    _init_worker(init_dir, max_len, seed)
    rng = random.Random(seed + 999)

    def pick_eval_mode(out_s: str, k: int) -> str:
        slot = k % 8
        if slot == 6:
            return "jianpin"
        if slot == 7 and len(RE_HANZI.findall(out_s)) >= 2:
            return "mixed"
        return "full"

    eval_rows: list[dict[str, str]] = []
    source_counts: Counter[str] = Counter()
    mode_counts: Counter[str] = Counter()

    def try_collect(
        source_group: str, pairs: list[tuple[str, str]], k: int
    ) -> bool:
        for ctx, out_s in pairs:
            mode = pick_eval_mode(out_s, k)
            enc = encode_sample(source_group, ctx, out_s, rng, forced_mode=mode)
            if enc is not None:
                _, final_mode, _, _, _, py_raw = enc
                eval_rows.append(
                    {
                        "source": source_group,
                        "mode": final_mode,
                        "ctx": ctx,
                        "py_raw": py_raw,
                        "out": out_s,
                    }
                )
                source_counts[source_group] += 1
                mode_counts[final_mode] += 1
                return True
        return False

    # 1. Wiki (500)
    k = 0
    with open(WIKI_PATH, "r", encoding="utf-8") as f:
        for idx, line in enumerate(f):
            if not is_eval_idx("wiki", idx):
                continue
            pairs = process_wiki_record(idx, line, rng, for_eval=True)
            if try_collect("wiki", pairs, k):
                k += 1
                if k >= 500:
                    break

    # 2. Zhihu (500)
    k = 0
    z_idx = 0
    for p in sorted(glob.glob(ZHIHU_GLOB)):
        if k >= 500:
            break
        pf = pq.ParquetFile(p)
        for rg_idx in range(pf.num_row_groups):
            if k >= 500:
                break
            tbl = pf.read_row_group(rg_idx, columns=["INSTRUCTION", "RESPONSE"])
            for q, a in zip(tbl["INSTRUCTION"].to_pylist(), tbl["RESPONSE"].to_pylist()):
                if is_eval_idx("zhihu", z_idx):
                    pairs = process_zhihu_record(
                        z_idx, (q or "", a or ""), rng, for_eval=True
                    )
                    if try_collect("zhihu", pairs, k):
                        k += 1
                        if k >= 500:
                            break
                z_idx += 1

    # 3. LCCC (500)
    k = 0
    with open(LCCC_PATH, "r", encoding="utf-8") as f:
        for idx, line in enumerate(f):
            if not is_eval_idx("lccc", idx):
                continue
            pairs = process_lccc_record(idx, line, rng, for_eval=True)
            if try_collect("lccc", pairs, k):
                k += 1
                if k >= 500:
                    break

    # 4. Bilibili (250) + Rednote (250) -> bili_rednote (500)
    kb = 0
    with open(BILI_PATH, "r", encoding="utf-8") as f:
        for idx, line in enumerate(f):
            if not is_eval_idx("bili", idx):
                continue
            pairs = process_bili_record(idx, line, rng, for_eval=True)
            if try_collect("bili_rednote", pairs, kb):
                kb += 1
                if kb >= 250:
                    break

    kr = 0
    with open(REDNOTE_PATH, "r", encoding="utf-8", errors="replace") as f:
        for idx, row in enumerate(csv.DictReader(f)):
            if not is_eval_idx("rednote", idx):
                continue
            pairs = process_rednote_record(
                idx,
                (row.get("title") or "", row.get("post_text") or ""),
                rng,
                for_eval=True,
            )
            if try_collect("bili_rednote", pairs, kr):
                kr += 1
                if kr >= 250:
                    break

    assert len(eval_rows) == 2000, (
        f"Expected 2000 eval rows, got {len(eval_rows)}: {source_counts}"
    )
    rng.shuffle(eval_rows)

    os.makedirs(os.path.dirname(EVAL_SET_PATH), exist_ok=True)
    tmp_eval = EVAL_SET_PATH + ".tmp"
    with open(tmp_eval, "w", encoding="utf-8") as f:
        for r in eval_rows:
            f.write(json.dumps(r, ensure_ascii=False) + "\n")
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp_eval, EVAL_SET_PATH)

    summary = {
        "total": len(eval_rows),
        "source_counts": dict(source_counts),
        "mode_counts": dict(mode_counts),
        "empty_ctx": sum(1 for r in eval_rows if not r["ctx"]),
    }
    print(f"[EVAL SET] Written {EVAL_SET_PATH}: {summary}", flush=True)
    return summary


def build_eval_set(init_dir: str, max_len: int, seed: int) -> dict[str, Any]:
    ctx_spawn = mp.get_context("spawn")
    with ctx_spawn.Pool(processes=1) as p:
        return p.apply(_build_eval_worker, (init_dir, max_len, seed))


# ---------------- Atomic Shard Writing & Verification ----------------


def write_shard_atomic(
    rows: list[tuple[str, str, list[int], int, int]],
    shard_idx: int,
    rng: random.Random,
) -> tuple[str, int, int, Counter[str], Counter[str]]:
    """Shuffle rows and write shard_XXX.parquet atomically locally & to Drive."""
    rng.shuffle(rows)
    shard_name = f"shard_{shard_idx:03d}.parquet"
    local_dst = os.path.join(LOCAL_SHARDS_DIR, shard_name)
    local_tmp = local_dst + ".tmp"
    drive_dst = os.path.join(DRIVE_SHARDS_DIR, shard_name)
    drive_tmp = drive_dst + ".tmp"

    input_ids_col = [r[2] for r in rows]
    out_start_col = [r[3] for r in rows]
    seq_len_col = [r[4] for r in rows]

    table = pa.table(
        {
            "input_ids": pa.array(input_ids_col, type=pa.list_(pa.int32())),
            "out_start": pa.array(out_start_col, type=pa.int16()),
            "seq_len": pa.array(seq_len_col, type=pa.int16()),
        },
        schema=PARQUET_SCHEMA,
    )

    os.makedirs(LOCAL_SHARDS_DIR, exist_ok=True)
    pq.write_table(table, local_tmp, compression="zstd")
    os.replace(local_tmp, local_dst)

    os.makedirs(DRIVE_SHARDS_DIR, exist_ok=True)
    shutil.copy2(local_dst, drive_tmp)
    os.replace(drive_tmp, drive_dst)

    src_cnt: Counter[str] = Counter()
    mode_cnt: Counter[str] = Counter()
    tok_sum = 0
    for sg, mode, _, _, seq_len in rows:
        src_cnt[sg] += 1
        mode_cnt[mode] += 1
        tok_sum += seq_len

    return shard_name, len(rows), tok_sum, src_cnt, mode_cnt


def verify_shards(init_dir: str, shard_names: list[str]) -> None:
    """Spot-check invariants and decode sample rows across written shards."""
    with open(os.path.join(init_dir, "init_meta.json"), "r", encoding="utf-8") as f:
        meta = json.load(f)
    out_id = int(meta["special_token_ids"]["out"])
    eos_id = int(meta["special_token_ids"]["eos"])
    tokenizer = AutoTokenizer.from_pretrained(init_dir)

    rng = random.Random(777)
    check_shards = (
        shard_names
        if len(shard_names) <= 4
        else [shard_names[0], shard_names[len(shard_names) // 2], shard_names[-1]]
    )
    for name in check_shards:
        p = os.path.join(LOCAL_SHARDS_DIR, name)
        t = pq.read_table(p, columns=["input_ids", "out_start", "seq_len"])
        ids_col = t["input_ids"].to_pylist()
        out_col = t["out_start"].to_pylist()
        len_col = t["seq_len"].to_pylist()
        sample_indices = rng.sample(range(len(ids_col)), min(100, len(ids_col)))
        for si in sample_indices:
            seq = ids_col[si]
            os_pos = int(out_col[si])
            sl = int(len_col[si])
            assert len(seq) == sl <= 256, f"Bad seq_len in {name}: {len(seq)} vs {sl}"
            assert seq[os_pos - 1] == out_id, f"Missing out_id at {os_pos-1} in {name}"
            assert seq[-1] == eos_id, f"Missing eos_id at end in {name}"
            target_txt = tokenizer.decode(seq[os_pos:-1], skip_special_tokens=True)
            assert len(target_txt.strip()) >= 1, f"Empty target decoded in {name}"
        if name == check_shards[0]:
            for si in sample_indices[:5]:
                seq = ids_col[si]
                os_pos = int(out_col[si])
                print(
                    f"  [VERIFY {name}] full={tokenizer.decode(seq, skip_special_tokens=False)!r} | "
                    f"out={tokenizer.decode(seq[os_pos:-1], skip_special_tokens=True)!r}",
                    flush=True,
                )


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--stage", required=True, choices=["fast", "rest"])
    parser.add_argument("--workers", type=int, default=0)
    parser.add_argument("--shard_size", type=int, default=200000)
    parser.add_argument("--max_len", type=int, default=256)
    parser.add_argument("--seed", type=int, default=42)
    args = parser.parse_args()

    init_dir = LOCAL_INIT_DIR if os.path.isdir(LOCAL_INIT_DIR) else DRIVE_INIT_DIR
    workers = args.workers or (10 if args.stage == "fast" else 6)
    os.makedirs(LOCAL_SHARDS_DIR, exist_ok=True)
    os.makedirs(DRIVE_SHARDS_DIR, exist_ok=True)
    os.makedirs(os.path.dirname(FAST_STATS_PATH), exist_ok=True)

    t0 = time.time()
    if args.stage == "fast":
        eval_summary = build_eval_set(init_dir, args.max_len, args.seed)
        next_shard_idx = 0
        for d in (LOCAL_SHARDS_DIR, DRIVE_SHARDS_DIR):
            for old in glob.glob(os.path.join(d, "shard_*.parquet*")):
                os.remove(old)
        for p in (FAST_READY_PATH, CORE_DONE_LOCAL, CORE_DONE_DRIVE):
            if os.path.exists(p):
                os.remove(p)
    else:
        if not os.path.exists(FAST_READY_PATH):
            raise FileNotFoundError(
                f"{FAST_READY_PATH} not found! Run --stage fast first."
            )
        with open(FAST_READY_PATH, "r", encoding="utf-8") as f:
            next_shard_idx = int(f.read().strip())
        eval_summary = None

    print(
        f"[BUILD stage={args.stage}] Starting with {workers} spawn workers, "
        f"shard_size={args.shard_size}, start_shard_idx={next_shard_idx}",
        flush=True,
    )

    shard_rng = random.Random(args.seed + (0 if args.stage == "fast" else 10000))
    buffer: list[tuple[str, str, list[int], int, int]] = []
    stage_shards: list[str] = []
    stage_samples = 0
    stage_tokens = 0
    stage_sources: Counter[str] = Counter()
    stage_modes: Counter[str] = Counter()

    ctx_mp = mp.get_context("spawn")
    with ctx_mp.Pool(
        processes=workers,
        initializer=_init_worker,
        initargs=(init_dir, args.max_len, args.seed),
    ) as pool:
        for res_rows in pool.imap_unordered(
            _process_chunk, interleaved_chunks(args.stage), chunksize=1
        ):
            if res_rows:
                buffer.extend(res_rows)

            while len(buffer) >= args.shard_size + (
                args.shard_size // 2 if args.stage == "rest" else 0
            ):
                shard_rng.shuffle(buffer)
                to_write = buffer[: args.shard_size]
                buffer = buffer[args.shard_size :]
                s_name, n_rows, n_tok, s_cnt, m_cnt = write_shard_atomic(
                    to_write, next_shard_idx, shard_rng
                )
                next_shard_idx += 1
                stage_shards.append(s_name)
                stage_samples += n_rows
                stage_tokens += n_tok
                stage_sources.update(s_cnt)
                stage_modes.update(m_cnt)
                dt = time.time() - t0
                print(
                    f"[{args.stage.upper()}] Wrote {s_name} ({n_rows} rows) | "
                    f"cum_samples={stage_samples} elapsed={dt:.1f}s sources={dict(stage_sources)}",
                    flush=True,
                )

    while buffer:
        take = min(args.shard_size, len(buffer))
        if len(buffer) > args.shard_size:
            shard_rng.shuffle(buffer)
        to_write = buffer[:take]
        buffer = buffer[take:]
        s_name, n_rows, n_tok, s_cnt, m_cnt = write_shard_atomic(
            to_write, next_shard_idx, shard_rng
        )
        next_shard_idx += 1
        stage_shards.append(s_name)
        stage_samples += n_rows
        stage_tokens += n_tok
        stage_sources.update(s_cnt)
        stage_modes.update(m_cnt)
        dt = time.time() - t0
        print(
            f"[{args.stage.upper()}] Flushed {s_name} ({n_rows} rows) | "
            f"cum_samples={stage_samples} elapsed={dt:.1f}s",
            flush=True,
        )

    verify_shards(init_dir, stage_shards)

    if args.stage == "fast":
        fast_stats = {
            "shards": stage_shards,
            "next_shard_idx": next_shard_idx,
            "total_samples": stage_samples,
            "total_tokens": stage_tokens,
            "source_counts": dict(stage_sources),
            "mode_counts": dict(stage_modes),
            "eval_summary": eval_summary,
        }
        tmp_stats = FAST_STATS_PATH + ".tmp"
        with open(tmp_stats, "w", encoding="utf-8") as f:
            json.dump(fast_stats, f, ensure_ascii=False, indent=2)
        os.replace(tmp_stats, FAST_STATS_PATH)

        tmp_ready = FAST_READY_PATH + ".tmp"
        with open(tmp_ready, "w", encoding="utf-8") as f:
            f.write(f"{next_shard_idx}\n")
        os.replace(tmp_ready, FAST_READY_PATH)
        print(
            f"[FAST READY] Wrote {FAST_READY_PATH} (next={next_shard_idx}) | "
            f"shards={len(stage_shards)} samples={stage_samples} "
            f"sources={dict(stage_sources)} modes={dict(stage_modes)} "
            f"elapsed={time.time()-t0:.1f}s",
            flush=True,
        )
    else:
        with open(FAST_STATS_PATH, "r", encoding="utf-8") as f:
            fast_stats = json.load(f)

        core_shards = sorted(set(fast_stats["shards"]) | set(stage_shards))
        total_sources = Counter(fast_stats["source_counts"]) + stage_sources
        total_modes = Counter(fast_stats["mode_counts"]) + stage_modes
        core_done = {
            "shards": core_shards,
            "total_samples": int(fast_stats["total_samples"]) + stage_samples,
            "total_tokens": int(fast_stats["total_tokens"]) + stage_tokens,
            "source_counts": dict(total_sources),
            "mode_counts": dict(total_modes),
        }
        tmp_man = CORE_DONE_LOCAL + ".tmp"
        with open(tmp_man, "w", encoding="utf-8") as f:
            json.dump(core_done, f, ensure_ascii=False, indent=2)
        os.replace(tmp_man, CORE_DONE_LOCAL)

        tmp_drive_man = CORE_DONE_DRIVE + ".tmp"
        shutil.copy2(CORE_DONE_LOCAL, tmp_drive_man)
        os.replace(tmp_drive_man, CORE_DONE_DRIVE)

        print(
            f"[CORE DONE] shards={len(core_shards)} total_samples={core_done['total_samples']} "
            f"total_tokens={core_done['total_tokens']} sources={core_done['source_counts']} "
            f"modes={core_done['mode_counts']} elapsed={time.time()-t0:.1f}s",
            flush=True,
        )


if __name__ == "__main__":
    main()
