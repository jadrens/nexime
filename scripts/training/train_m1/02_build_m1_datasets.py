#!/usr/bin/env python3
"""Build NexIME Qwen3-0.6B-Pinyin v4 Zero-Leakage Eval Suite & 10M-Scale Training Shards.

Fixes the v3 `v1_general` 3-digit shard filename bug (`shard_*.parquet` instead of `shard_{idx:04d}.parquet`),
preserves all `v3_eval/` slices untouched for apples-to-apples comparison, adds 8 new `v4_eval/`
per-domain diagnostic slices, and builds 40 i.i.d. Parquet shards across 14 corpus pillars.
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict, deque
from concurrent.futures import ProcessPoolExecutor
from dataclasses import dataclass
import glob
import gzip
import hashlib
import json
import math
import os
from pathlib import Path
import pickle
import random
import re
import shutil
import subprocess
import sys
import time
from typing import Any

import pyarrow as pa
import pyarrow.parquet as pq
from transformers import AutoTokenizer

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
V3_DIR = os.path.abspath(os.path.join(SCRIPT_DIR, "..", "train_v3"))
for p in (SCRIPT_DIR, V3_DIR):
    if p not in sys.path:
        sys.path.insert(0, p)

from pinyin_v3_utils import (
    SCHEMES_4,
    VOWEL_START_CHARS,
    encode_v3_sample,
    get_pinyin_vocab,
    load_pinyin_dicts,
    simulate_chiboard_input,
    simulate_scheme_input,
    text_to_pinyin_items,
)

CJK_RE = re.compile(r"[\u4e00-\u9fff]")
LEADING_HANZI_RE = re.compile(r"^[\u4e00-\u9fff]+")

SCHEME_WEIGHTS_4: tuple[tuple[str, float], ...] = (
    ("quanpin", 0.28),
    ("xiaohe", 0.24),
    ("ziranma", 0.24),
    ("microsoft", 0.24),
)

DOMAIN_SAMPLE_WEIGHTS: tuple[tuple[str, float], ...] = (
    ("medical", 0.21),
    ("stem", 0.13),
    ("tech_industry", 0.12),
    ("finance_law", 0.08),
    ("wiki", 0.10),
    ("acg", 0.07),
    ("geo_hot", 0.07),
    ("person_brand", 0.06),
    ("idiom_xiehouyu", 0.05),
    ("humanities", 0.04),
    ("modern_slang", 0.03),
    ("composite_daily", 0.04),
)

DOMAIN_SOURCE_GROUP: dict[str, str] = {
    "medical": "lex_medical",
    "stem": "lex_stem_tech",
    "tech_industry": "lex_stem_tech",
    "finance_law": "lex_finance_wiki",
    "wiki": "lex_finance_wiki",
    "acg": "lex_acg_slang",
    "modern_slang": "lex_acg_slang",
    "geo_hot": "lex_geo_person",
    "person_brand": "lex_geo_person",
    "idiom": "lex_idiom_humanities",
    "idiom_xiehouyu": "lex_idiom_humanities",
    "humanities": "lex_idiom_humanities",
    "composite_daily": "lex_daily",
}

PRIORITY_MULTIPLIER: dict[int, float] = {5: 14.0, 4: 3.5, 3: 2.2, 2: 1.5, 1: 1.0}

DOMAIN_CTX_PREFIXES: dict[str, tuple[str, ...]] = {
    "medical": ("医生开了", "每天吃一颗", "副作用包括", "查一下", "买一盒", "说明书写着", "处方上是", "复查项目有", "推荐剂量是"),
    "stem": ("化学式是", "反应生成", "根据", "实验测得", "公式推导涉及", "论文提到了", "原理基于", "结构属于"),
    "tech_industry": ("部署了", "接口出现", "这个模型用了", "性能瓶颈在", "架构采用", "线上触发了", "代码实现了"),
    "geo_hot": ("出差去", "导航到", "高铁直达", "旅游去了", "位置在", "地图搜索", "听说最近"),
    "person_brand": ("我认识", "提到了", "联系一下", "创始人是", "代言人是", "查一下", "主理人"),
    "idiom": ("真是", "可谓", "形容这种现象用", "千万不要", "让人觉得", "简直是"),
    "idiom_xiehouyu": ("真是", "可谓", "形容这种现象用", "千万不要", "俗话说", "简直是"),
    "humanities": ("历史上", "典故出自", "书中提到", "文献记载", "关于"),
    "finance_law": ("财报显示", "合同约定", "法院判决", "监管要求", "投资组合包括", "条款规定"),
    "wiki": ("听说过", "百科词条", "了解一下", "历史上著名的", "资料提到", "属于"),
    "acg": ("最近在玩", "入坑了", "最喜欢的角色是", "番剧叫", "抽到了", "弹幕都在刷"),
    "modern_slang": ("最近大家都在说", "网上流行", "热搜词是", "感觉有点", "确实挺"),
    "composite_daily": ("今天想吃", "点了一份", "特别喜欢", "经常遇到", "大家都说", "其实"),
}

PARQUET_SCHEMA = pa.schema(
    [
        ("input_ids", pa.list_(pa.int32())),
        ("out_start", pa.int16()),
        ("seq_len", pa.int16()),
        ("weight", pa.float32()),
        ("source", pa.string()),
        ("scheme", pa.string()),
    ]
)


@dataclass(frozen=True)
class LexiconEntry:
    word: str
    pinyin: str
    syllables: tuple[str, ...]
    domain: str
    priority: int


def norm_key(text: str) -> str:
    return re.sub(r"\s+", "", text.strip().lower())


def target_hash(text: str) -> str:
    return hashlib.sha256(norm_key(text).encode("utf-8")).hexdigest()[:16]


def pick_weighted(rng: random.Random, table: tuple[tuple[Any, float], ...]) -> Any:
    r = rng.random()
    acc = 0.0
    for val, w in table:
        acc += w
        if r < acc:
            return val
    return table[-1][0]


def rclone_pull(remote_rel: str, local_dst: str, rclone_root: str, is_dir: bool = False, includes: list[str] | None = None) -> bool:
    if not rclone_root or not shutil.which("rclone"):
        return os.path.exists(local_dst)
    if not is_dir and os.path.isfile(local_dst) and os.path.getsize(local_dst) > 100:
        return True
    if is_dir and os.path.isdir(local_dst) and os.listdir(local_dst) and not includes:
        return True
    os.makedirs(local_dst if is_dir else os.path.dirname(os.path.abspath(local_dst)), exist_ok=True)
    src = f"{rclone_root.rstrip('/')}/{remote_rel.lstrip('/')}"
    cmd = ["rclone", "copy" if is_dir else "copyto", src, local_dst, "--transfers=6", "--checkers=6", "--retries=5"]
    if includes:
        for pat in includes:
            cmd.extend(["--include", pat])
    return subprocess.run(cmd).returncode == 0


def load_domain_lexicon(path: str) -> list[LexiconEntry]:
    entries: list[LexiconEntry] = []
    opener = gzip.open if path.endswith(".gz") else open
    with opener(path, "rt", encoding="utf-8") as f:
        _ = f.readline()
        for line in f:
            parts = line.strip().split("\t")
            if len(parts) < 4:
                continue
            word, py_str, domain, prio_s = parts[0], parts[1], parts[2], parts[3]
            syls = tuple(py_str.split())
            if len(syls) != len(word):
                continue
            try:
                prio = int(prio_s)
            except ValueError:
                prio = 1
            entries.append(LexiconEntry(word, py_str, syls, domain, prio))
    return entries


def sample_jsonl_gz(
    path: str,
    quota: int,
    rng: random.Random,
    holdout_set: set[str],
    filter_fn=None,
    min_len: int = 2,
    max_len: int = 44,
) -> list[dict[str, str]]:
    """Reservoir-sample up to `quota` records from a gzipped JSONL corpus pack cleanly in one streaming pass."""
    if not os.path.isfile(path) or quota <= 0:
        return []
    reservoir: list[dict[str, str]] = []
    seen_eligible = 0
    with gzip.open(path, "rt", encoding="utf-8", errors="replace") as f:
        for ln in f:
            ln = ln.strip()
            if not ln:
                continue
            try:
                rec = json.loads(ln)
            except Exception:
                continue
            out_t = rec.get("out", "")
            if not (min_len <= len(out_t) <= max_len):
                continue
            if filter_fn and not filter_fn(rec):
                continue
            if target_hash(out_t) in holdout_set:
                continue
            seen_eligible += 1
            if len(reservoir) < quota:
                reservoir.append(rec)
            else:
                j = rng.randrange(seen_eligible)
                if j < quota:
                    reservoir[j] = rec
    rng.shuffle(reservoir)
    return reservoir


# ---------------------------------------------------------------------------
# Eval Suite Builder (`--mode eval_only`)
# ---------------------------------------------------------------------------
def build_v4_eval_suite(
    eval_dir: str,
    corpora_dir: str,
    lex_path: str,
    v4_lex_fallback_path: str,
    rclone_root: str,
    seed: int = 20261209,
) -> set[str]:
    load_pinyin_dicts()
    os.makedirs(eval_dir, exist_ok=True)
    # 1. Preserve all existing v3_eval files + holdout hashes untouched
    rclone_pull("v3_eval", eval_dir, rclone_root, is_dir=True)
    holdout_file = os.path.join(eval_dir, "holdout_hashes.json")
    holdout_hashes: set[str] = set()
    if os.path.isfile(holdout_file):
        holdout_hashes = set(json.loads(Path(holdout_file).read_text(encoding="utf-8")))
    print(f"[EVAL V4] Loaded {len(holdout_hashes):,} existing v3 holdout hashes.", flush=True)

    rng = random.Random(seed)

    def write_jsonl(fname: str, rows: list[dict[str, Any]]) -> None:
        p = os.path.join(eval_dir, fname)
        with open(p, "w", encoding="utf-8") as f:
            for r in rows:
                f.write(json.dumps(r, ensure_ascii=False) + "\n")
        print(f"  [EVAL V4] Wrote {len(rows):4d} -> {fname}", flush=True)

    # 2. Hold out 8 new v4 diagnostic eval slices (300 items each)
    cdir = Path(corpora_dir)
    slice_defs = [
        ("live_tech", str(cdir / "live_2026_crawl.jsonl.gz"), lambda r: r.get("domain") == "live_tech"),
        ("bili_danmaku", str(cdir / "live_2026_crawl.jsonl.gz"), lambda r: r.get("domain") in ("bili_danmaku", "bili_meta")),
        ("medical_dialog", str(cdir / "hf_medical_dialogue.jsonl.gz"), None),
        ("legal_news", str(cdir / "hf_news_law.jsonl.gz"), None),
        ("novel_lit", str(cdir / "hf_novels_lit.jsonl.gz"), None),
        ("spoken_sub", str(cdir / "hf_yyets_subtitles.jsonl.gz") if (cdir / "hf_yyets_subtitles.jsonl.gz").is_file() else str(cdir / "hf_subtitles_social.jsonl.gz"), lambda r: r.get("domain") == "spoken_sub"),
        ("zhihu_baike", str(cdir / "hf_qa_baike.jsonl.gz"), None),
        ("industry_stem", str(cdir / "hf_baai_industry2.jsonl.gz"), None),
        ("wikipedia_zh", str(cdir / "hf_wikipedia_zh.jsonl.gz"), None),
        ("galgame", str(cdir / "galgame_corpus.jsonl.gz"), None),
        ("search_query", str(cdir / "hf_t2ranking_queries.jsonl.gz"), None),
        ("lccc_woz", str(cdir / "hf_lccc_woz_dialogs.jsonl.gz"), None),
    ]

    for sname, pack_path, flt in slice_defs:
        if not os.path.isfile(pack_path):
            print(f"  [EVAL V4 WARN] Missing {pack_path} for slice {sname}", flush=True)
            continue
        raw_recs = sample_jsonl_gz(
            pack_path, quota=320, rng=rng, holdout_set=holdout_hashes, filter_fn=flt, min_len=4, max_len=30
        )
        if sname == "galgame" and len(raw_recs) < 280:
            print(f"  [EVAL V4 SKIP] {sname} has <280 holdout candidates; keeping all for training", flush=True)
            continue
        # Ensure unique target hashes in slice
        picked: list[dict[str, str]] = []
        for r in raw_recs:
            th = target_hash(r["out"])
            if th in holdout_hashes:
                continue
            holdout_hashes.add(th)
            picked.append(r)
            if len(picked) >= 280:
                break

        for label, tr in (("clean", 0.0), ("5pct", 0.05), ("20pct", 0.20)):
            rows_4s = []
            rows_cb = []
            for idx, rec in enumerate(picked):
                ctx, tgt = rec.get("ctx", ""), rec["out"]
                items = text_to_pinyin_items(tgt)
                if items and len(tgt) <= 24:
                    sc = SCHEMES_4[idx % 4]
                    py_s, _, _ = simulate_scheme_input(
                        items, sc, rng, typo_rate=tr, allow_shorthand=False, exact_rate=True
                    )
                    rows_4s.append({"ctx": ctx, "py_raw": py_s, "out": tgt, "scheme": sc, "corpus": sname})
                cb_keys, cb_tgt, _, _ = simulate_chiboard_input(
                    tgt, rng, typo_rate=tr, allow_progressive_prefix=False, exact_rate=True
                )
                if cb_keys and cb_tgt:
                    rows_cb.append({"ctx": ctx, "py_raw": cb_keys, "out": cb_tgt, "scheme": "chiboard", "corpus": sname})
            write_jsonl(f"val_m1_{sname}_4scheme_{label}.jsonl", rows_4s)
            write_jsonl(f"val_m1_{sname}_chiboard_{label}.jsonl", rows_cb)

    # 3. Hold out 9th diagnostic slice: NEW terms introduced in domain_lexicon_v5 (absent from v4)
    if os.path.isfile(lex_path):
        v4_words: set[str] = set()
        if os.path.isfile(v4_lex_fallback_path):
            for e in load_domain_lexicon(v4_lex_fallback_path):
                v4_words.add(e.word)
        v5_new = [
            e for e in load_domain_lexicon(lex_path)
            if 3 <= len(e.word) <= 10 and e.word not in v4_words and target_hash(e.word) not in holdout_hashes
        ]
        rng.shuffle(v5_new)
        picked_lex: list[LexiconEntry] = []
        for e in v5_new:
            th = target_hash(e.word)
            if th in holdout_hashes:
                continue
            holdout_hashes.add(th)
            picked_lex.append(e)
            if len(picked_lex) >= 280:
                break
        for label, tr in (("clean", 0.0), ("5pct", 0.05), ("20pct", 0.20)):
            rows_4s, rows_cb = [], []
            for idx, e in enumerate(picked_lex):
                prefixes = DOMAIN_CTX_PREFIXES.get(e.domain, ("关于",))
                ctx = "" if idx % 2 == 0 else rng.choice(prefixes)
                items = [(True, s) for s in e.syllables]
                sc = SCHEMES_4[idx % 4]
                py_s, _, _ = simulate_scheme_input(items, sc, rng, typo_rate=tr, allow_shorthand=False, exact_rate=True)
                rows_4s.append({"ctx": ctx, "py_raw": py_s, "out": e.word, "scheme": sc, "corpus": "mega_lexicon"})
                full_tgt = f"{ctx}{e.word}" if ctx else e.word
                cb_keys, cb_tgt, _, _ = simulate_chiboard_input(full_tgt, rng, typo_rate=tr, allow_progressive_prefix=False, exact_rate=True)
                if cb_keys and cb_tgt:
                    rows_cb.append({"ctx": "", "py_raw": cb_keys, "out": cb_tgt, "scheme": "chiboard", "corpus": "mega_lexicon"})
            write_jsonl(f"val_m1_mega_lexicon_4scheme_{label}.jsonl", rows_4s)
            write_jsonl(f"val_m1_mega_lexicon_chiboard_{label}.jsonl", rows_cb)

    with open(holdout_file, "w", encoding="utf-8") as f:
        json.dump(sorted(holdout_hashes), f)
    print(f"[EVAL V4 DONE] Total zero-leakage holdout target hashes: {len(holdout_hashes):,}", flush=True)

    if rclone_root and shutil.which("rclone"):
        dst = f"{rclone_root.rstrip('/')}/M1_eval"
        subprocess.run(["rclone", "copy", eval_dir, dst, "--transfers=6", "--retries=5"], check=True)
        print(f"[EVAL M1 SYNC] Uploaded M1_eval -> {dst}", flush=True)
    return holdout_hashes


# ---------------------------------------------------------------------------
# Parallel Worker Encoding
# ---------------------------------------------------------------------------
_W_TOK = None
_W_V1_TOK = None
_W_META = None
_W_SYL_SET = None
_W_HOLDOUTS: set[str] = set()
_W_V1_IDS: dict[str, int] = {}


def _init_enc_worker(init_model_dir: str, v1_tok_dir: str | None, holdout_list: list[str]) -> None:
    global _W_TOK, _W_V1_TOK, _W_META, _W_SYL_SET, _W_HOLDOUTS, _W_V1_IDS
    load_pinyin_dicts()
    _W_SYL_SET, _, _ = get_pinyin_vocab()
    _W_TOK = AutoTokenizer.from_pretrained(init_model_dir)
    with open(os.path.join(init_model_dir, "init_meta.json"), "r", encoding="utf-8") as f:
        _W_META = json.load(f)
    _W_HOLDOUTS = set(holdout_list)
    if v1_tok_dir and os.path.isdir(v1_tok_dir):
        _W_V1_TOK = AutoTokenizer.from_pretrained(v1_tok_dir)
        _W_V1_IDS = {
            "ctx": _W_V1_TOK.convert_tokens_to_ids("<|ctx|>"),
            "py": _W_V1_TOK.convert_tokens_to_ids("<|py|>"),
            "eos": _W_V1_TOK.convert_tokens_to_ids("<|endoftext|>"),
        }


def _encode_batch_worker(
    records: list[tuple[str, str, float, str, str]],
    track: str,
    typo_rate: float,
    max_len: int,
    seed: int,
) -> list[tuple[list[int], int, int, float, str, str]]:
    rng = random.Random(seed)
    out_rows: list[tuple[list[int], int, int, float, str, str]] = []
    prog_sources = ("tg_chat", "v1_general", "vowel_boundary", "moegirl_acg", "live_2026_crawl", "hf_subtitles_social")

    for ctx, target, weight, source, explicit_py in records:
        if not target or target_hash(target) in _W_HOLDOUTS:
            continue

        if track == "chiboard":
            allow_prog = source in prog_sources
            raw_keys, eff_tgt, _, _ = simulate_chiboard_input(
                target, rng, typo_rate=typo_rate, allow_progressive_prefix=allow_prog
            )
            if not raw_keys or not eff_tgt or target_hash(eff_tgt) in _W_HOLDOUTS:
                continue
            enc = encode_v3_sample(
                ctx, raw_keys, eff_tgt, "chiboard", _W_TOK, _W_META, _W_SYL_SET, max_len=max_len
            )
            if enc is not None:
                ids, out_start = enc
                out_rows.append((ids, out_start, len(ids), float(weight), source, "chiboard"))
        else:
            if explicit_py:
                items = [(True, s) for s in explicit_py.split()]
            else:
                items = text_to_pinyin_items(target)
            if not items:
                continue
            scheme = pick_weighted(rng, SCHEME_WEIGHTS_4)
            allow_short = source in ("tg_chat", "v1_general", "moegirl_acg", "live_2026_crawl", "hf_subtitles_social")
            eff_tr = typo_rate * 0.5 if len(target) == 1 else typo_rate
            py_str, _, _ = simulate_scheme_input(
                items, scheme, rng, typo_rate=eff_tr, allow_shorthand=allow_short
            )
            enc = encode_v3_sample(
                ctx, py_str, target, scheme, _W_TOK, _W_META, _W_SYL_SET, max_len=max_len
            )
            if enc is not None:
                ids, out_start = enc
                out_rows.append((ids, out_start, len(ids), float(weight), source, scheme))
    return out_rows


def _decode_and_encode_v1_shard_worker(
    shard_path: str,
    default_source: str,
    default_weight: float,
    track: str,
    typo_rate: float,
    max_len: int,
    max_rows_from_shard: int,
    seed: int,
) -> list[tuple[list[int], int, int, float, str, str]]:
    rng = random.Random(seed)
    table = pq.read_table(shard_path, columns=["input_ids", "out_start"])
    ids_col = table["input_ids"].to_pylist()
    out_col = table["out_start"].to_pylist()

    indices = list(range(len(ids_col)))
    if max_rows_from_shard > 0 and len(indices) > max_rows_from_shard:
        rng.shuffle(indices)
        indices = indices[:max_rows_from_shard]

    ctx_tid = _W_V1_IDS["ctx"]
    py_tid = _W_V1_IDS["py"]
    eos_tid = _W_V1_IDS["eos"]

    records: list[tuple[str, str, float, str, str]] = []
    for i in indices:
        seq = ids_col[i]
        out_start = int(out_col[i])
        try:
            py_pos = seq.index(py_tid)
        except ValueError:
            continue
        ctx_start = 1 if (seq and seq[0] == ctx_tid) else 0
        ctx_ids = seq[ctx_start:py_pos]
        tgt_ids = seq[out_start:]
        if tgt_ids and tgt_ids[-1] == eos_tid:
            tgt_ids = tgt_ids[:-1]
        if not tgt_ids:
            continue

        target = _W_V1_TOK.decode(tgt_ids, skip_special_tokens=True).strip()
        if not target or target_hash(target) in _W_HOLDOUTS:
            continue
        ctx = _W_V1_TOK.decode(ctx_ids, skip_special_tokens=True) if ctx_ids else ""

        if track == "chiboard" and ctx and len(target) <= 18 and rng.random() < 0.38:
            parts = re.split(r"(?<=[。！？\n])", ctx)
            tail_clause = parts[-1].strip() if parts else ""
            prev_ctx = "".join(parts[:-1]).strip() if len(parts) > 1 else ""
            if 4 <= len(tail_clause) <= 22 and len(tail_clause) + len(target) <= 40:
                sep = "" if tail_clause[-1] in "，,、；： " else "，"
                records.append((prev_ctx, f"{tail_clause}{sep}{target}。", default_weight, default_source, ""))
                continue

        records.append((ctx, target, default_weight, default_source, ""))

    return _encode_batch_worker(records, track, typo_rate, max_len, seed + 17)


def build_variant_shards(args: argparse.Namespace) -> None:
    t0 = time.time()
    os.makedirs(args.shards_dir, exist_ok=True)
    manifest_p = os.path.join(args.shards_dir, "MANIFEST_M1_DONE.json")
    if os.path.isfile(manifest_p) and not args.force_rebuild:
        print(f"[BUILD M1] Found existing {manifest_p}; skipping rebuild.", flush=True)
        return

    with open(os.path.join(args.eval_dir, "holdout_hashes.json"), "r", encoding="utf-8") as f:
        holdouts_list: list[str] = json.load(f)
    holdout_set = set(holdouts_list)
    target_total = int(args.target_samples)
    print(f"[BUILD V4] Track={args.track} typo_rate={args.typo_rate:.2f} target_samples={target_total:,} | Holdouts={len(holdout_set):,}", flush=True)

    rng = random.Random(args.seed + (101 if args.track == "chiboard" else 0) + int(args.typo_rate * 1000))
    n_buckets = args.num_shards
    bucket_dir = os.path.join(args.work_dir, f"buckets_m1_{args.track}_{int(args.typo_rate*100):02d}")
    if os.path.exists(bucket_dir):
        shutil.rmtree(bucket_dir)
    os.makedirs(bucket_dir, exist_ok=True)
    bucket_files = [open(os.path.join(bucket_dir, f"b_{i:03d}.pkl"), "wb") for i in range(n_buckets)]
    bucket_counts = [0] * n_buckets
    source_counter: Counter[str] = Counter()
    scheme_counter: Counter[str] = Counter()

    def scatter_rows(rows: list[tuple[list[int], int, int, float, str, str]]) -> None:
        if not rows:
            return
        per_b: list[list[tuple[list[int], int, int, float, str, str]]] = [[] for _ in range(n_buckets)]
        start_b = rng.randrange(n_buckets)
        for idx, r in enumerate(rows):
            b = (start_b + idx) % n_buckets
            per_b[b].append(r)
            source_counter[r[4]] += 1
            scheme_counter[r[5]] += 1
        for b in range(n_buckets):
            if per_b[b]:
                pickle.dump(per_b[b], bucket_files[b], protocol=pickle.HIGHEST_PROTOCOL)
                bucket_counts[b] += len(per_b[b])

    char_freq: Counter[str] = Counter()
    firstword_pool: list[str] = []
    single_ctx_pool: list[tuple[str, str]] = []
    vowel_boundary_pool: list[tuple[str, str]] = []

    def update_aux_pools(ctx: str, out_t: str) -> None:
        if len(char_freq) < 6500 or rng.random() < 0.08:
            for ch in out_t:
                if "\u4e00" <= ch <= "\u9fff":
                    char_freq[ch] += 1
        if len(firstword_pool) < 400000 and rng.random() < 0.18:
            m_fw = LEADING_HANZI_RE.match(out_t)
            if m_fw and len(m_fw.group(0)) >= 2:
                plen = pick_weighted(rng, ((1, 0.15), (2, 0.48), (3, 0.24), (4, 0.13)))
                fw = m_fw.group(0)[:plen]
                if target_hash(fw) not in holdout_set:
                    firstword_pool.append(fw)
        if len(single_ctx_pool) < 180000 and len(out_t) >= 5 and rng.random() < 0.08:
            pos = rng.randint(2, len(out_t) - 1)
            ch = out_t[pos]
            if "\u4e00" <= ch <= "\u9fff" and target_hash(ch) not in holdout_set:
                single_ctx_pool.append(((ctx + "，" + out_t[:pos]).strip("，")[-96:], ch))
        if args.track == "chiboard" and len(vowel_boundary_pool) < 250000 and len(out_t) >= 4 and rng.random() < 0.12:
            if any(vc in out_t for vc in "安案额恶爱奥欧恩儿昂阿俄偶按暗岸饿傲"):
                vowel_boundary_pool.append((ctx, out_t))

    def build_lex_records(e: LexiconEntry, idx: int) -> list[tuple[str, str, float, str, str]]:
        dom_norm = "idiom_xiehouyu" if e.domain == "idiom" else e.domain
        prefixes = DOMAIN_CTX_PREFIXES.get(dom_norm, ("关于",))
        src_tag = DOMAIN_SOURCE_GROUP.get(dom_norm, "lex_daily")
        out_recs: list[tuple[str, str, float, str, str]] = []
        if args.track == "chiboard":
            if idx % 5 < 3:
                pfx = rng.choice(prefixes)
                sfx = rng.choice(("。", "，效果不错。", "，需要重点关注。", ""))
                full_s = f"{pfx}{e.word}{sfx}"
                if target_hash(full_s) not in holdout_set:
                    out_recs.append(("", full_s, 2.15, src_tag, ""))
            else:
                out_recs.append(("", e.word, 2.20, src_tag, e.pinyin))
        else:
            if idx % 10 < 5:
                out_recs.append(("", e.word, 2.20, src_tag, e.pinyin))
            elif idx % 10 < 9:
                out_recs.append((rng.choice(prefixes), e.word, 2.15, src_tag, e.pinyin))
            elif len(e.word) >= 6:
                cut = len(e.word) // 2
                suf = e.word[cut:]
                if target_hash(suf) not in holdout_set:
                    out_recs.append((e.word[:cut], suf, 2.05, src_tag, " ".join(e.syllables[cut:])))
            else:
                out_recs.append(("", e.word, 2.20, src_tag, e.pinyin))
        return out_recs

    def generate_coldstart(cs_quota: int) -> list[tuple[str, str, float, str, str]]:
        cs_recs: list[tuple[str, str, float, str, str]] = []
        if args.track == "4scheme":
            fw_n = int(cs_quota * 0.56)
            sc_empty_n = int(cs_quota * 0.22)
            sc_ctx_n = int(cs_quota * 0.22)
            if firstword_pool:
                for _ in range(fw_n):
                    cs_recs.append(("", rng.choice(firstword_pool), 1.90, "coldstart_firstword", ""))
            top_chars = [c for c, _ in char_freq.most_common(3500) if target_hash(c) not in holdout_set]
            top_wts = [(char_freq[c] ** 0.72) for c in top_chars]
            if top_chars:
                for ch in rng.choices(top_chars, weights=top_wts, k=sc_empty_n):
                    cs_recs.append(("", ch, 1.85, "coldstart_singlechar", ""))
            if single_ctx_pool:
                for _ in range(sc_ctx_n):
                    c_ctx, c_ch = rng.choice(single_ctx_pool)
                    cs_recs.append((c_ctx, c_ch, 1.85, "coldstart_singlechar", ""))
        else:
            vb_n = int(cs_quota * 0.65)
            fw_n = int(cs_quota * 0.35)
            if vowel_boundary_pool:
                for _ in range(vb_n):
                    c_ctx, c_tgt = rng.choice(vowel_boundary_pool)
                    if target_hash(c_tgt) not in holdout_set:
                        cs_recs.append((c_ctx, c_tgt, 2.00, "vowel_boundary", ""))
            if firstword_pool:
                for _ in range(fw_n):
                    cs_recs.append(("", rng.choice(firstword_pool), 1.85, "coldstart_firstword", ""))
        return cs_recs

    cdir = Path(args.corpora_dir)
    v1_shards = sorted(glob.glob(os.path.join(args.v1_shards_dir, "shard_*.parquet")))
    p3_shards = sorted(glob.glob(os.path.join(args.p3_shards_dir, "*.parquet")))
    eff_lex_path = args.lex_path if os.path.isfile(args.lex_path) else args.lex_v4_fallback
    chunk_sz = 30000

    all_pack_specs = [
        ("tg_corpus_v4.jsonl.gz", "tg_chat", 0.155, 1.70 if args.track == "chiboard" else 1.65),
        ("live_2026_crawl.jsonl.gz", "live_2026_crawl", 0.035, 1.80),
        ("galgame_corpus.jsonl.gz", "galgame_corpus", 0.040, 1.75),
        ("hf_lccc_woz_dialogs.jsonl.gz", "hf_lccc_woz_dialogs", 0.070, 1.70),
        ("hf_t2ranking_queries.jsonl.gz", "hf_t2ranking_queries", 0.025, 1.95),
        ("hf_baai_industry2.jsonl.gz", "hf_baai_industry2", 0.085, 1.45),
        ("hf_wikipedia_zh.jsonl.gz", "hf_wikipedia_zh", 0.070, 1.35),
        ("hf_qa_baike.jsonl.gz", "hf_qa_baike", 0.055, 1.30),
        ("hf_web_knowledge.jsonl.gz", "hf_web_knowledge", 0.050, 1.15),
        ("hf_subtitles_social.jsonl.gz", "hf_subtitles_social", 0.035, 1.55),
        ("hf_yyets_subtitles.jsonl.gz", "hf_yyets_subtitles", 0.035, 1.65),
        ("hf_novels_lit.jsonl.gz", "hf_novels_lit", 0.045, 1.20),
        ("hf_news_law.jsonl.gz", "hf_news_law", 0.030, 1.25),
        ("hf_medical_dialogue.jsonl.gz", "hf_medical_dialogue", 0.025, 1.70),
        ("hf_poetry_idioms.jsonl.gz", "poetry_idioms", 0.018, 2.10),
    ]

    if args.full_epoch:
        print(
            f"[BUILD M1 FULL-EPOCH] Track={args.track} typo_rate={args.typo_rate:.2f} "
            f"shards={n_buckets} | Holdouts={len(holdout_set):,}",
            flush=True,
        )
        print(f"[SHARDS] Found {len(v1_shards)} v1_general shards and {len(p3_shards)} phase3 Moegirl shards.", flush=True)
        with ProcessPoolExecutor(
            max_workers=args.workers,
            initializer=_init_enc_worker,
            initargs=(args.init_model_dir, args.v1_tok_dir, holdouts_list),
        ) as ex:
            in_flight: deque[Any] = deque()
            max_in_flight = max(8, args.workers * 3)
            job_idx = 0
            done_cnt = 0
            batch: list[tuple[str, str, float, str, str]] = []

            def flush_batch(force: bool = False) -> None:
                nonlocal batch, job_idx, done_cnt
                if not batch or (not force and len(batch) < chunk_sz):
                    return
                rng.shuffle(batch)
                in_flight.append(
                    ex.submit(_encode_batch_worker, batch, args.track, args.typo_rate, args.max_len, args.seed + job_idx)
                )
                job_idx += 1
                batch = []
                while len(in_flight) >= max_in_flight:
                    rows = in_flight.popleft().result()
                    scatter_rows(rows)
                    done_cnt += 1
                    if done_cnt % 60 == 0:
                        print(f"  [STREAM] {done_cnt} chunks | total_rows={sum(bucket_counts):,}", flush=True)

            # 1. Stream 100% of ALL 15 cleaned packs
            for fname, src_name, _, wt in all_pack_specs:
                fpath = str(cdir / fname)
                if not os.path.isfile(fpath):
                    print(f"  [SRC WARN] Missing {fpath}", flush=True)
                    continue
                cnt = 0
                with gzip.open(fpath, "rt", encoding="utf-8", errors="replace") as f:
                    for ln in f:
                        ln = ln.strip()
                        if not ln:
                            continue
                        try:
                            rec = json.loads(ln)
                        except Exception:
                            continue
                        out_t = rec.get("out", "")
                        if not (2 <= len(out_t) <= 44) or target_hash(out_t) in holdout_set:
                            continue
                        ctx = rec.get("ctx", "")
                        batch.append((ctx, out_t, wt, src_name, ""))
                        cnt += 1
                        if src_name == "tg_chat":
                            update_aux_pools(ctx, out_t)
                        if len(batch) >= chunk_sz:
                            flush_batch()
                print(f"  [FULL SRC] {src_name:<22} -> {cnt:,}", flush=True)

            # 2. Stream 100% of Mega Domain Lexicon v5 (priority-5 repeated 5x, all other entries 1x)
            if os.path.isfile(eff_lex_path):
                dom_added = 0
                idx_lex = 0
                with gzip.open(eff_lex_path, "rt", encoding="utf-8") as f:
                    _ = f.readline()
                    for line in f:
                        parts = line.strip().split("\t")
                        if len(parts) < 4:
                            continue
                        word, py_str, domain, prio_s = parts[0], parts[1], parts[2], parts[3]
                        syls = tuple(py_str.split())
                        if len(syls) != len(word) or target_hash(word) in holdout_set:
                            continue
                        try:
                            prio = int(prio_s)
                        except ValueError:
                            prio = 1
                        entry = LexiconEntry(word, py_str, syls, domain, prio)
                        reps = 5 if prio >= 5 else 1
                        for r_i in range(reps):
                            idx_lex += 1
                            recs = build_lex_records(entry, idx_lex + r_i)
                            for r in recs:
                                batch.append(r)
                                dom_added += 1
                            if len(batch) >= chunk_sz:
                                flush_batch()
                print(f"  [FULL SRC] mega_lexicon ({os.path.basename(eff_lex_path)}) -> {dom_added:,}", flush=True)

            # 3. Cold-start / vowel-boundary mastery (~1,000,000 records)
            for r in generate_coldstart(1_000_000):
                batch.append(r)
                if len(batch) >= chunk_sz:
                    flush_batch()
            flush_batch(force=True)

            # 4. 100% of ALL 60 v1_general shards + ALL 11 phase3 Moegirl shards
            for s_i, sp in enumerate(v1_shards):
                in_flight.append(
                    ex.submit(
                        _decode_and_encode_v1_shard_worker,
                        sp, "v1_general", 1.20, args.track, args.typo_rate, args.max_len, 0, args.seed + 5000 + s_i,
                    )
                )
                while len(in_flight) >= max_in_flight:
                    rows = in_flight.popleft().result()
                    scatter_rows(rows)
                    done_cnt += 1
            for s_i, sp in enumerate(p3_shards):
                in_flight.append(
                    ex.submit(
                        _decode_and_encode_v1_shard_worker,
                        sp, "moegirl_acg", 1.50, args.track, args.typo_rate, args.max_len, 0, args.seed + 8000 + s_i,
                    )
                )
                while len(in_flight) >= max_in_flight:
                    rows = in_flight.popleft().result()
                    scatter_rows(rows)
                    done_cnt += 1

            while in_flight:
                rows = in_flight.popleft().result()
                scatter_rows(rows)
                done_cnt += 1
                if done_cnt % 60 == 0 or not in_flight:
                    print(f"  [STREAM] {done_cnt} chunks | total_rows={sum(bucket_counts):,}", flush=True)
    else:
        text_records: list[tuple[str, str, float, str, str]] = []
        for fname, src_name, ratio, wt in all_pack_specs:
            fpath = str(cdir / fname)
            if not os.path.isfile(fpath):
                print(f"  [SRC WARN] Missing {fpath}", flush=True)
                continue
            q = int(target_total * ratio)
            recs = sample_jsonl_gz(fpath, quota=q, rng=rng, holdout_set=holdout_set)
            for rec in recs:
                ctx, out_t = rec.get("ctx", ""), rec["out"]
                text_records.append((ctx, out_t, wt, src_name, ""))
                if src_name == "tg_chat":
                    update_aux_pools(ctx, out_t)
            print(f"  [SRC] {src_name:<22} -> {len(recs):,}", flush=True)

        if os.path.isfile(eff_lex_path):
            lex_entries = [e for e in load_domain_lexicon(eff_lex_path) if target_hash(e.word) not in holdout_set]
            by_dom: dict[str, list[LexiconEntry]] = defaultdict(list)
            by_dom_weights: dict[str, list[float]] = defaultdict(list)
            for e in lex_entries:
                dom_norm = "idiom_xiehouyu" if e.domain == "idiom" else e.domain
                by_dom[dom_norm].append(e)
                lb = 2.4 if 4 <= len(e.word) <= 10 else 1.2
                by_dom_weights[dom_norm].append(PRIORITY_MULTIPLIER.get(e.priority, 1.0) * lb)
                if args.track == "chiboard" and len(e.syllables) >= 2:
                    if any(s[0] in VOWEL_START_CHARS for s in e.syllables[1:]):
                        vowel_boundary_pool.append(("", e.word))

            dom_target = int(target_total * 0.125)
            avail_doms = [(d, w) for d, w in DOMAIN_SAMPLE_WEIGHTS if by_dom.get(d)]
            w_sum = sum(w for _, w in avail_doms) or 1.0
            dom_added = 0
            for d, w in avail_doms:
                quota = int(dom_target * (w / w_sum))
                chosen = rng.choices(by_dom[d], weights=by_dom_weights[d], k=quota)
                for idx, e in enumerate(chosen):
                    for r in build_lex_records(e, idx):
                        text_records.append(r)
                        dom_added += 1
            print(f"  [SRC] mega_lexicon ({os.path.basename(eff_lex_path)}) -> {dom_added:,}", flush=True)

        text_records.extend(generate_coldstart(int(target_total * 0.045)))
        rng.shuffle(text_records)
        print(f"[ENCODE M1] Encoding {len(text_records):,} text records across {args.workers} workers...", flush=True)
        print(f"[SHARDS] Found {len(v1_shards)} v1_general shards and {len(p3_shards)} phase3 Moegirl shards.", flush=True)

        with ProcessPoolExecutor(
            max_workers=args.workers,
            initializer=_init_enc_worker,
            initargs=(args.init_model_dir, args.v1_tok_dir, holdouts_list),
        ) as ex:
            futs = []
            for idx, start in enumerate(range(0, len(text_records), chunk_sz)):
                sub = text_records[start : start + chunk_sz]
                futs.append(ex.submit(_encode_batch_worker, sub, args.track, args.typo_rate, args.max_len, args.seed + idx))
            if v1_shards and args.v1_tok_dir:
                v1_quota = int(target_total * 0.15)
                per_v1 = max(5000, math.ceil(v1_quota / len(v1_shards)))
                for s_i, sp in enumerate(v1_shards):
                    futs.append(
                        ex.submit(
                            _decode_and_encode_v1_shard_worker,
                            sp, "v1_general", 1.20, args.track, args.typo_rate, args.max_len, per_v1, args.seed + 5000 + s_i,
                        )
                    )
            if p3_shards and args.v1_tok_dir:
                p3_quota = int(target_total * 0.02)
                per_p3 = max(3000, math.ceil(p3_quota / len(p3_shards)))
                for s_i, sp in enumerate(p3_shards):
                    futs.append(
                        ex.submit(
                            _decode_and_encode_v1_shard_worker,
                            sp, "moegirl_acg", 1.50, args.track, args.typo_rate, args.max_len, per_p3, args.seed + 8000 + s_i,
                        )
                    )
            del text_records
            done_cnt = 0
            total_futs = len(futs)
            for fut in futs:
                rows = fut.result()
                scatter_rows(rows)
                done_cnt += 1
                if done_cnt % 30 == 0 or done_cnt == total_futs:
                    print(f"  [SCATTER] {done_cnt}/{total_futs} jobs | total_rows={sum(bucket_counts):,}", flush=True)

    for bf in bucket_files:
        bf.close()

    total_written = 0
    for b in range(n_buckets):
        bp = os.path.join(bucket_dir, f"b_{b:03d}.pkl")
        b_rows: list[tuple[list[int], int, int, float, str, str]] = []
        with open(bp, "rb") as f:
            while True:
                try:
                    b_rows.extend(pickle.load(f))
                except EOFError:
                    break
        os.remove(bp)
        if not b_rows:
            continue
        rng.shuffle(b_rows)
        table = pa.Table.from_pydict(
            {
                "input_ids": [r[0] for r in b_rows],
                "out_start": [r[1] for r in b_rows],
                "seq_len": [r[2] for r in b_rows],
                "weight": [r[3] for r in b_rows],
                "source": [r[4] for r in b_rows],
                "scheme": [r[5] for r in b_rows],
            },
            schema=PARQUET_SCHEMA,
        )
        out_pq = os.path.join(args.shards_dir, f"shard_{b:04d}.parquet")
        tmp_pq = out_pq + ".tmp"
        pq.write_table(table, tmp_pq, compression="zstd")
        os.replace(tmp_pq, out_pq)
        total_written += len(b_rows)
        if (b + 1) % 10 == 0 or b == n_buckets - 1:
            print(f"  [PARQUET] Wrote shard_{b:04d}.parquet (cum_rows={total_written:,})", flush=True)

    shutil.rmtree(bucket_dir, ignore_errors=True)
    manifest = {
        "version": "M1",
        "codename": "M1",
        "full_epoch": bool(args.full_epoch),
        "track": args.track,
        "typo_rate": args.typo_rate,
        "target_samples": total_written if args.full_epoch else target_total,
        "num_shards": n_buckets,
        "total_samples": total_written,
        "sources": dict(source_counter.most_common()),
        "schemes": dict(scheme_counter.most_common()),
        "elapsed_sec": round(time.time() - t0, 1),
    }
    with open(manifest_p, "w", encoding="utf-8") as f:
        json.dump(manifest, f, ensure_ascii=False, indent=2)
    print(f"[BUILD V4 DONE] {json.dumps(manifest, ensure_ascii=False, indent=2)}", flush=True)


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--mode", choices=["eval_only", "build_variant"], required=True)
    ap.add_argument("--track", choices=["4scheme", "chiboard"], default="4scheme")
    ap.add_argument("--typo_rate", type=float, default=0.05)
    ap.add_argument("--target_samples", type=int, default=10_000_000)
    ap.add_argument("--work_dir", default="/content/work")
    ap.add_argument("--corpora_dir", default="/content/work/v4_corpora")
    ap.add_argument("--init_model_dir", default="/content/work/v3_init_model")
    ap.add_argument("--eval_dir", default="/content/work/M1_eval")
    ap.add_argument("--shards_dir", default="/content/work/m1_shards")
    ap.add_argument("--lex_path", default="/content/work/v4_corpora/domain_lexicon_v5.tsv.gz")
    ap.add_argument("--lex_v4_fallback", default="/content/work/v3_raw/domain_lexicon_v4.tsv.gz")
    ap.add_argument("--v1_shards_dir", default="/content/work/v1_shards")
    ap.add_argument("--p3_shards_dir", default="/content/work/p3_shards")
    ap.add_argument("--v1_tok_dir", default="/content/work/v1_tok")
    ap.add_argument("--rclone_root", default="")
    ap.add_argument("--num_shards", type=int, default=40)
    ap.add_argument("--max_len", type=int, default=320)
    ap.add_argument("--workers", type=int, default=max(2, min(8, (os.cpu_count() or 4) - 1)))
    ap.add_argument("--seed", type=int, default=20261209)
    ap.add_argument("--full_epoch", action="store_true", help="Stream 100%% of all 15 packs, 5.48M lexicon, v1_general & phase3")
    ap.add_argument("--force_rebuild", action="store_true")
    args = ap.parse_args()

    rclone_pull("v4_corpora", args.corpora_dir, args.rclone_root, is_dir=True)
    rclone_pull("v3_raw/domain_lexicon_v4.tsv.gz", args.lex_v4_fallback, args.rclone_root)
    if args.mode == "eval_only":
        eff_lex = args.lex_path if os.path.isfile(args.lex_path) else args.lex_v4_fallback
        build_v4_eval_suite(args.eval_dir, args.corpora_dir, eff_lex, args.lex_v4_fallback, args.rclone_root, seed=args.seed)
        return

    rclone_pull("M1_eval", args.eval_dir, args.rclone_root, is_dir=True)

    if not os.path.isfile(os.path.join(args.init_model_dir, "model.safetensors")):
        init_script = os.path.join(V3_DIR if os.path.isdir(V3_DIR) else SCRIPT_DIR, "01_init_v3_model.py")
        subprocess.run([sys.executable, init_script, "--out_dir", args.init_model_dir, "--rclone_remote", ""], check=True)

    if not os.path.isdir(args.v1_tok_dir) or not os.listdir(args.v1_tok_dir):
        os.makedirs(args.v1_tok_dir, exist_ok=True)
        subprocess.run(
            [
                "rclone", "copy", f"{args.rclone_root.rstrip('/')}/final_model_v2_acg", args.v1_tok_dir,
                "--exclude", "*.safetensors*", "--exclude", "*.bin", "--exclude", "*.pt", "--retries=5",
            ],
            check=False,
        )

    # Pull the 3-digit dataset shards from the configured remote.
    if not os.path.isdir(args.v1_shards_dir) or len(glob.glob(os.path.join(args.v1_shards_dir, "shard_*.parquet"))) < 50:
        rclone_pull("dataset_shards", args.v1_shards_dir, args.rclone_root, is_dir=True, includes=["shard_*.parquet"])

    rclone_pull("phase3_shards", args.p3_shards_dir, args.rclone_root, is_dir=True)

    build_variant_shards(args)


if __name__ == "__main__":
    main()
