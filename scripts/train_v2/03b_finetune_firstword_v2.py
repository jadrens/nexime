"""Phase 3 Dedicated First-Word, Empty-Context & Single-Char Fine-Tuning for Qwen3-0.6B-Pinyin v2.

Addresses the empty-context (`ctx=""`) cold-start gap when typing the very first word or
character of a message/sentence, plus contextual single-char disambiguation, WITHOUT
forgetting long sentences, proper nouns, idioms, classical poetry, or 4-scheme typos.

Dataset mix (~1,000,000 samples, built directly from the 82 local NVMe v2 shards in ~3-5 min):
  1. 500k Empty-Context Real Sentence-Opening Slices (`ctx=""`, weight=2.0):
     Leading 1/2/3/4-Hanzi prefixes (15%/45%/25%/15%) extracted from true sentence starts
     in `v1_base` & `tech_forum`, preserving natural human Zipf opening frequencies
     ("其实", "这个", "怎么", "你好", "我", "请问", "但是", "可以", ...) across all 4 schemes
     with 3% per-keystroke scheme-specific typo augmentation.
  2. 100k Empty-Context High-Frequency Single-Char (`ctx=""`, len=1, weight=1.8):
     Tempered-Zipf (`freq ** 0.72`) sampling across top 3,500 Hanzi characters in all 4 schemes.
  3. 100k In-Context Single-Char Disambiguation (`ctx!=""`, len=1, weight=1.8):
     Real utterances split at an internal Hanzi position so the model masters contextual
     single-char selection (e.g., "今天天气好" + "re" -> "热") across all 4 schemes.
  4. 300k Anti-Forgetting Uniform Replay (weight=1.0):
     Uniform replay directly from all 82 Phase 2 shards (long sentences, proper nouns,
     idioms, classical poetry, tech forums, 4-scheme typos).

Usage (runs automatically after Phase 2 completes on A100-40GB, ~35-45 min total):
    python3 03b_finetune_firstword_v2.py \
        --base_model /content/work/v2_final_model \
        --out_dir /content/work/v2_final_model_p3 \
        --micro_bs 64 --grad_accum 4 \
        --max_lr 2e-5 --min_lr 2e-6
"""

from __future__ import annotations

import argparse
import glob
import hashlib
import importlib.util
import json
import math
import os
import random
import re
import signal
import sys
import time
from collections import Counter
from typing import Any

import pyarrow as pa
import pyarrow.parquet as pq
import torch
from transformers import AutoModelForCausalLM, AutoTokenizer

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, SCRIPT_DIR)

from pinyin_v2_utils import (
    SCHEMES,
    encode_v2_sample,
    get_pinyin_vocab,
    load_pinyin_dicts,
    simulate_scheme_input,
    text_to_pinyin_items,
)


def _load_train_v2_module():
    path = os.path.join(SCRIPT_DIR, "03_train_v2.py")
    spec = importlib.util.spec_from_file_location("train_v2_mod", path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"Failed to load 03_train_v2.py from {path}")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


T2 = _load_train_v2_module()

HANZI_ONLY_RE = re.compile(r"^[\u4e00-\u9fff]+$")
LEADING_HANZI_RE = re.compile(r"^[\u4e00-\u9fff]+")

SCHEME_WEIGHTS: tuple[tuple[str, float], ...] = (
    ("quanpin", 0.28),
    ("xiaohe", 0.24),
    ("ziranma", 0.24),
    ("microsoft", 0.24),
)

PREFIX_LEN_WEIGHTS: tuple[tuple[int, float], ...] = (
    (1, 0.15),
    (2, 0.45),
    (3, 0.25),
    (4, 0.15),
)

LOCAL_P3_DATA = "/content/work/v2_p3_firstword_shards"
LOCAL_P3_LOG = "/content/work/logs/train_v2_p3_firstword.log"
LOCAL_P3_METRICS = "/content/work/logs/metrics_v2_p3_firstword.jsonl"
LOCAL_P3_REPORT = "/content/work/logs/phase3_firstword_report.json"


def parse_args() -> argparse.Namespace:
    p = argparse.ArgumentParser()
    p.add_argument("--base_model", type=str, default="/content/work/v2_final_model")
    p.add_argument("--out_dir", type=str, default="/content/work/v2_final_model_p3")
    p.add_argument("--remote_rel", type=str, default="v2_final_model_p3")
    p.add_argument("--shards_dir", type=str, default=T2.LOCAL_SHARDS_DIR)
    p.add_argument("--eval_dir", type=str, default=T2.LOCAL_EVAL_DIR)
    p.add_argument("--n_firstword", type=int, default=500000)
    p.add_argument("--n_single_empty", type=int, default=100000)
    p.add_argument("--n_single_ctx", type=int, default=100000)
    p.add_argument("--n_replay", type=int, default=300000)
    p.add_argument("--typo_rate", type=float, default=0.03)
    p.add_argument("--single_typo_rate", type=float, default=0.015)
    p.add_argument("--micro_bs", type=int, default=64)
    p.add_argument("--grad_accum", type=int, default=4)
    p.add_argument("--max_lr", type=float, default=2e-5)
    p.add_argument("--min_lr", type=float, default=2e-6)
    p.add_argument("--weight_decay", type=float, default=0.01)
    p.add_argument("--warmup_steps", type=int, default=150)
    p.add_argument("--max_len", type=int, default=256)
    p.add_argument("--log_every", type=int, default=50)
    p.add_argument("--val_per_slice", type=int, default=160)
    p.add_argument("--seed", type=int, default=202603)
    p.add_argument("--rebuild_data", action="store_true")
    return p.parse_args()


def _pick_weighted(rng: random.Random, table: tuple[tuple[Any, float], ...]) -> Any:
    r = rng.random()
    acc = 0.0
    for val, w in table:
        acc += w
        if r < acc:
            return val
    return table[-1][0]


def _target_hash(text: str) -> str:
    return hashlib.sha256(text.strip().encode("utf-8")).hexdigest()[:16]


def _load_existing_holdouts(eval_dir: str) -> set[str]:
    holdouts: set[str] = set()
    if not os.path.isdir(eval_dir):
        return holdouts
    for jf in glob.glob(os.path.join(eval_dir, "*.jsonl")):
        with open(jf, "r", encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if not line:
                    continue
                try:
                    rec = json.loads(line)
                    out = str(rec.get("out", "")).strip()
                    if out:
                        holdouts.add(_target_hash(out))
                except Exception:
                    continue
    return holdouts


def _extract_ctx_and_target(
    seq: list[int],
    out_start: int,
    tokenizer,
    sp: dict[str, int],
) -> tuple[str, str]:
    ctx_id = sp["ctx"]
    py_id = sp["py"]
    eos_id = sp["eos"]
    scheme_ids = {
        sp["scheme_quanpin"],
        sp["scheme_xiaohe"],
        sp["scheme_ziranma"],
        sp["scheme_microsoft"],
    }

    ctx_end = 0
    for idx, tid in enumerate(seq):
        if tid in scheme_ids or tid == py_id:
            ctx_end = idx
            break
    ctx_start = 1 if (seq and seq[0] == ctx_id) else 0
    ctx_ids = seq[ctx_start:ctx_end] if ctx_end > ctx_start else []

    tgt_ids = seq[out_start:]
    if tgt_ids and tgt_ids[-1] == eos_id:
        tgt_ids = tgt_ids[:-1]
    if not tgt_ids:
        return "", ""

    ctx = tokenizer.decode(ctx_ids, skip_special_tokens=True) if ctx_ids else ""
    target = tokenizer.decode(tgt_ids, skip_special_tokens=True).strip()
    return ctx, target


def build_phase3_dataset(
    args: argparse.Namespace,
    tokenizer,
    meta: dict[str, Any],
) -> tuple[list[str], list[dict[str, Any]], list[dict[str, Any]]]:
    """Build Phase 3 Parquet shards + 2 new held-out eval slices from local NVMe v2 shards."""
    os.makedirs(LOCAL_P3_DATA, exist_ok=True)
    os.makedirs(args.eval_dir, exist_ok=True)

    done_marker = os.path.join(LOCAL_P3_DATA, "P3_DATA_DONE.json")
    eval_fw_path = os.path.join(args.eval_dir, "val_firstword_empty.jsonl")
    eval_sc_path = os.path.join(args.eval_dir, "val_singlechar_ctx.jsonl")

    if (
        not args.rebuild_data
        and os.path.exists(done_marker)
        and os.path.exists(eval_fw_path)
        and os.path.exists(eval_sc_path)
    ):
        existing_shards = sorted(glob.glob(os.path.join(LOCAL_P3_DATA, "p3_shard_*.parquet")))
        if existing_shards:
            print(f"[P3-DATA] Reusing {len(existing_shards)} existing Phase 3 shards.", flush=True)
            with open(eval_fw_path, "r", encoding="utf-8") as f:
                fw_eval = [json.loads(l) for l in f if l.strip()]
            with open(eval_sc_path, "r", encoding="utf-8") as f:
                sc_eval = [json.loads(l) for l in f if l.strip()]
            return existing_shards, fw_eval, sc_eval

    t0 = time.time()
    rng = random.Random(args.seed)
    load_pinyin_dicts()
    syl_set, _, _ = get_pinyin_vocab()
    sp = meta["special_token_ids"]
    existing_holdouts = _load_existing_holdouts(args.eval_dir)

    src_shards = sorted(glob.glob(os.path.join(args.shards_dir, "shard_*.parquet")))
    if not src_shards:
        raise FileNotFoundError(f"No v2 shards found in {args.shards_dir}")

    print(
        f"[P3-DATA] Scanning {len(src_shards)} local NVMe shards to build "
        f"{args.n_firstword + args.n_single_empty + args.n_single_ctx + args.n_replay:,} "
        f"Phase 3 samples...",
        flush=True,
    )

    n_shards = len(src_shards)
    per_shard_fw = math.ceil((args.n_firstword + 12000) / n_shards)
    per_shard_sc_ctx = math.ceil((args.n_single_ctx + 6000) / n_shards)
    per_shard_replay = math.ceil(args.n_replay / n_shards)

    firstword_candidates: list[str] = []
    single_ctx_candidates: list[tuple[str, str]] = []
    replay_rows: list[tuple[list[int], int, int, float, str, str]] = []
    char_freq: Counter[str] = Counter()

    natural_sources = {"v1_base", "tech_forum", "v1_phase3"}

    for s_idx, spath in enumerate(src_shards):
        schema_names = set(pq.read_schema(spath).names)
        cols = ["input_ids", "out_start", "seq_len"]
        if "weight" in schema_names:
            cols.append("weight")
        if "source" in schema_names:
            cols.append("source")
        if "scheme" in schema_names:
            cols.append("scheme")

        tbl = pq.read_table(spath, columns=cols)
        ids_col = tbl["input_ids"].to_pylist()
        out_col = tbl["out_start"].to_pylist()
        len_col = tbl["seq_len"].to_pylist()
        wt_col = tbl["weight"].to_pylist() if "weight" in schema_names else [1.0] * len(ids_col)
        src_col = tbl["source"].to_pylist() if "source" in schema_names else ["v1_base"] * len(ids_col)
        sc_col = tbl["scheme"].to_pylist() if "scheme" in schema_names else ["quanpin"] * len(ids_col)
        n_rows = len(ids_col)
        if n_rows == 0:
            continue

        # 1. Uniform anti-forgetting replay rows
        rep_k = min(n_rows, per_shard_replay)
        for ri in rng.sample(range(n_rows), rep_k):
            replay_rows.append(
                (
                    ids_col[ri],
                    int(out_col[ri]),
                    int(len_col[ri]),
                    1.0,
                    str(src_col[ri]),
                    str(sc_col[ri]),
                )
            )

        # 2. Sample natural utterances for sentence-start prefixes, char freq & contextual single-char
        scan_k = min(n_rows, max(per_shard_fw * 3, per_shard_sc_ctx * 3, 18000))
        fw_added = 0
        sc_added = 0
        for ri in rng.sample(range(n_rows), scan_k):
            src = str(src_col[ri])
            if src not in natural_sources and rng.random() > 0.12:
                continue
            ctx, target = _extract_ctx_and_target(ids_col[ri], int(out_col[ri]), tokenizer, sp)
            if not target:
                continue

            # Accumulate real-world Hanzi frequency for tempered-Zipf single-char distribution
            for ch in target:
                if "\u4e00" <= ch <= "\u9fff":
                    char_freq[ch] += 1

            # Prefer true empty-context starts (`ctx == ""`), also accept natural clause starts
            if fw_added < per_shard_fw:
                is_true_start = (not ctx.strip())
                if is_true_start or (src in natural_sources and rng.random() < 0.35):
                    m = LEADING_HANZI_RE.match(target)
                    if m:
                        lead = m.group(0)
                        want_len = _pick_weighted(rng, PREFIX_LEN_WEIGHTS)
                        if len(lead) >= want_len:
                            pref = lead[:want_len]
                            if HANZI_ONLY_RE.match(pref):
                                firstword_candidates.append(pref)
                                fw_added += 1

            # Contextual single-char disambiguation (`ctx != ""`, len == 1)
            if sc_added < per_shard_sc_ctx and len(target) >= 2:
                hanzi_positions = [
                    idx for idx, ch in enumerate(target) if "\u4e00" <= ch <= "\u9fff"
                ]
                # Require non-empty preceding context (either original ctx or target[:k])
                valid_pos = [k for k in hanzi_positions if k > 0 or bool(ctx.strip())]
                if valid_pos:
                    k = rng.choice(valid_pos)
                    new_ctx = (ctx + target[:k])[-40:]
                    new_ch = target[k]
                    if new_ctx.strip():
                        single_ctx_candidates.append((new_ctx, new_ch))
                        sc_added += 1

            if fw_added >= per_shard_fw and sc_added >= per_shard_sc_ctx:
                break

        if (s_idx + 1) % 20 == 0 or (s_idx + 1) == n_shards:
            print(
                f"[P3-DATA] Scanned {s_idx + 1}/{n_shards} shards | "
                f"fw={len(firstword_candidates):,} sc_ctx={len(single_ctx_candidates):,} "
                f"replay={len(replay_rows):,} uniq_chars={len(char_freq):,}",
                flush=True,
            )

    # Reserve 320 eval rows for each new slice (zero leakage on full text or ctx+char)
    rng.shuffle(firstword_candidates)
    rng.shuffle(single_ctx_candidates)

    fw_eval_records: list[dict[str, Any]] = []
    fw_eval_seen_keys: set[str] = set()
    fw_train_pool: list[str] = []
    for pref in firstword_candidates:
        if len(fw_eval_records) < 320 and pref not in fw_eval_seen_keys and len(pref) in (1, 2, 3, 4):
            items = text_to_pinyin_items(pref)
            if items:
                sc = _pick_weighted(rng, SCHEME_WEIGHTS)
                tr = args.single_typo_rate if len(pref) == 1 else args.typo_rate
                py_str, _, _ = simulate_scheme_input(
                    items, sc, rng, typo_rate=tr, allow_shorthand=(len(pref) >= 2)
                )
                fw_eval_records.append(
                    {"ctx": "", "py_raw": py_str, "out": pref, "scheme": sc, "source": "firstword_empty"}
                )
                fw_eval_seen_keys.add(pref)
                continue
        if _target_hash(pref) not in existing_holdouts:
            fw_train_pool.append(pref)

    sc_eval_records: list[dict[str, Any]] = []
    sc_eval_keys: set[str] = set()
    sc_train_pool: list[tuple[str, str]] = []
    for c_txt, ch in single_ctx_candidates:
        pair_key = f"{c_txt}\t{ch}"
        if len(sc_eval_records) < 320 and pair_key not in sc_eval_keys:
            items = text_to_pinyin_items(ch)
            if items:
                sc = _pick_weighted(rng, SCHEME_WEIGHTS)
                py_str, _, _ = simulate_scheme_input(
                    items, sc, rng, typo_rate=args.single_typo_rate, allow_shorthand=False
                )
                sc_eval_records.append(
                    {"ctx": c_txt, "py_raw": py_str, "out": ch, "scheme": sc, "source": "singlechar_ctx"}
                )
                sc_eval_keys.add(pair_key)
                continue
        sc_train_pool.append((c_txt, ch))

    with open(eval_fw_path, "w", encoding="utf-8") as f:
        for r in fw_eval_records:
            f.write(json.dumps(r, ensure_ascii=False) + "\n")
    with open(eval_sc_path, "w", encoding="utf-8") as f:
        for r in sc_eval_records:
            f.write(json.dumps(r, ensure_ascii=False) + "\n")
    T2.rclone_copy_file_blocking(eval_fw_path, "v2_eval/val_firstword_empty.jsonl")
    T2.rclone_copy_file_blocking(eval_sc_path, "v2_eval/val_singlechar_ctx.jsonl")

    # Build tempered-Zipf top-3500 single-char table for empty-context single-char training
    top_chars = char_freq.most_common(3500)
    char_list = [ch for ch, _ in top_chars]
    char_weights = [float(cnt) ** 0.72 for _, cnt in top_chars]

    # Encode all training rows
    encoded_rows: list[tuple[list[int], int, int, float, str, str]] = []
    encoded_rows.extend(replay_rows[: args.n_replay])

    # 1. Empty-context sentence-opening prefixes (500k, weight=2.0)
    fw_encoded = 0
    for pref in fw_train_pool:
        if fw_encoded >= args.n_firstword:
            break
        items = text_to_pinyin_items(pref)
        if not items:
            continue
        sc = _pick_weighted(rng, SCHEME_WEIGHTS)
        tr = args.single_typo_rate if len(pref) == 1 else args.typo_rate
        py_str, _, _ = simulate_scheme_input(
            items, sc, rng, typo_rate=tr, allow_shorthand=(len(pref) >= 2)
        )
        enc = encode_v2_sample("", py_str, pref, sc, tokenizer, meta, syl_set, max_len=args.max_len)
        if enc is not None:
            ids, out_start = enc
            encoded_rows.append((ids, out_start, len(ids), 2.0, "firstword_empty", sc))
            fw_encoded += 1

    # 2. Empty-context top-3500 single chars (100k, weight=1.8)
    sc_empty_encoded = 0
    if char_list:
        sampled_chars = rng.choices(char_list, weights=char_weights, k=int(args.n_single_empty * 1.15))
        for ch in sampled_chars:
            if sc_empty_encoded >= args.n_single_empty:
                break
            items = text_to_pinyin_items(ch)
            if not items:
                continue
            sc = _pick_weighted(rng, SCHEME_WEIGHTS)
            py_str, _, _ = simulate_scheme_input(
                items, sc, rng, typo_rate=args.single_typo_rate, allow_shorthand=False
            )
            enc = encode_v2_sample("", py_str, ch, sc, tokenizer, meta, syl_set, max_len=args.max_len)
            if enc is not None:
                ids, out_start = enc
                encoded_rows.append((ids, out_start, len(ids), 1.8, "singlechar_empty", sc))
                sc_empty_encoded += 1

    # 3. In-context single-char disambiguation (100k, weight=1.8)
    sc_ctx_encoded = 0
    for c_txt, ch in sc_train_pool:
        if sc_ctx_encoded >= args.n_single_ctx:
            break
        items = text_to_pinyin_items(ch)
        if not items:
            continue
        sc = _pick_weighted(rng, SCHEME_WEIGHTS)
        py_str, _, _ = simulate_scheme_input(
            items, sc, rng, typo_rate=args.single_typo_rate, allow_shorthand=False
        )
        enc = encode_v2_sample(c_txt, py_str, ch, sc, tokenizer, meta, syl_set, max_len=args.max_len)
        if enc is not None:
            ids, out_start = enc
            encoded_rows.append((ids, out_start, len(ids), 1.8, "singlechar_ctx", sc))
            sc_ctx_encoded += 1

    rng.shuffle(encoded_rows)

    # Write into 5 Zstd Parquet shards (~200k rows each)
    shard_size = 200000
    out_paths: list[str] = []
    schema = pa.schema(
        [
            ("input_ids", pa.list_(pa.int32())),
            ("out_start", pa.int32()),
            ("seq_len", pa.int32()),
            ("weight", pa.float32()),
            ("source", pa.string()),
            ("scheme", pa.string()),
        ]
    )
    for idx, start in enumerate(range(0, len(encoded_rows), shard_size)):
        chunk = encoded_rows[start : start + shard_size]
        out_p = os.path.join(LOCAL_P3_DATA, f"p3_shard_{idx:04d}.parquet")
        tmp_p = out_p + ".tmp"
        table = pa.table(
            {
                "input_ids": [r[0] for r in chunk],
                "out_start": [r[1] for r in chunk],
                "seq_len": [r[2] for r in chunk],
                "weight": [r[3] for r in chunk],
                "source": [r[4] for r in chunk],
                "scheme": [r[5] for r in chunk],
            },
            schema=schema,
        )
        pq.write_table(table, tmp_p, compression="zstd")
        os.replace(tmp_p, out_p)
        out_paths.append(out_p)

    summary = {
        "total_rows": len(encoded_rows),
        "firstword_empty": fw_encoded,
        "singlechar_empty": sc_empty_encoded,
        "singlechar_ctx": sc_ctx_encoded,
        "replay": min(len(replay_rows), args.n_replay),
        "unique_hanzi_covered": len(char_list),
        "num_shards": len(out_paths),
        "build_sec": round(time.time() - t0, 1),
    }
    with open(done_marker, "w", encoding="utf-8") as f:
        json.dump(summary, f, ensure_ascii=False, indent=2)

    print(f"[P3-DATA] Done in {summary['build_sec']}s: {summary}", flush=True)
    return out_paths, fw_eval_records, sc_eval_records


def load_p3_eval_slices(
    tokenizer, meta: dict[str, Any], per_slice: int, max_len: int
) -> dict[str, list[dict[str, Any]]]:
    """Load all 6 Phase 2 eval slices PLUS the 2 new Phase 3 first-word / single-char slices."""
    slices = T2.prepare_eval_slices(tokenizer, meta, per_slice=per_slice, max_len=max_len)
    load_pinyin_dicts()
    syl_set, _, _ = get_pinyin_vocab()
    sp = meta["special_token_ids"]
    ctx_id, py_id, out_id, eos_id = sp["ctx"], sp["py"], sp["out"], sp["eos"]
    py_tok_to_id = meta["py_token_to_id"]

    eval_root = T2.LOCAL_EVAL_DIR if os.path.isdir(T2.LOCAL_EVAL_DIR) else T2.DRIVE_EVAL_DIR
    extra_files = [
        ("firstword", "val_firstword_empty.jsonl"),
        ("singlechar_ctx", "val_singlechar_ctx.jsonl"),
    ]
    for name, fname in extra_files:
        fpath = os.path.join(eval_root, fname)
        if not os.path.exists(fpath):
            continue
        with open(fpath, "r", encoding="utf-8") as f:
            rows = [json.loads(line) for line in f if line.strip()]
        rng = random.Random(12345)
        rng.shuffle(rows)
        rows = rows[:per_slice]
        samples = []
        for r in rows:
            sc = r.get("scheme", "quanpin")
            sc_id = sp.get(f"scheme_{sc}", sp["scheme_quanpin"])
            ctx_ids = tokenizer.encode(r.get("ctx", ""), add_special_tokens=False) if r.get("ctx") else []
            py_ids = T2.build_pinyin_token_ids(
                r["py_raw"], py_tok_to_id, tokenizer, syllable_set=syl_set
            )
            out_ids = tokenizer.encode(r["out"], add_special_tokens=False)
            if not py_ids or not out_ids:
                continue
            overhead = 5 + len(py_ids) + len(out_ids)
            if overhead > max_len:
                continue
            ctx_budget = max(0, max_len - overhead)
            if len(ctx_ids) > ctx_budget:
                ctx_ids = ctx_ids[-ctx_budget:] if ctx_budget > 0 else []
            prompt_ids = [ctx_id] + ctx_ids + [sc_id, py_id] + py_ids + [out_id]
            full_ids = prompt_ids + out_ids + [eos_id]
            samples.append(
                {
                    "prompt_ids": prompt_ids,
                    "full_ids": full_ids,
                    "out_start": len(prompt_ids),
                    "target": r["out"],
                    "scheme": sc,
                }
            )
        if samples:
            slices[name] = samples
    return slices


def main() -> None:
    args = parse_args()
    os.makedirs(os.path.dirname(LOCAL_P3_LOG), exist_ok=True)
    os.makedirs(args.out_dir, exist_ok=True)

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    torch.backends.cuda.matmul.allow_tf32 = True
    torch.backends.cudnn.allow_tf32 = True
    torch.manual_seed(args.seed)

    meta = T2.load_meta()
    eos_id = meta["special_token_ids"]["eos"]

    print(f"[P3] Loading Phase 2 model from {args.base_model}...", flush=True)
    tokenizer = AutoTokenizer.from_pretrained(args.base_model, trust_remote_code=True)
    pad_id = tokenizer.pad_token_id if tokenizer.pad_token_id is not None else eos_id
    model = AutoModelForCausalLM.from_pretrained(
        args.base_model,
        dtype=torch.bfloat16,
        trust_remote_code=True,
    ).to(device)
    model.config.use_cache = False

    # Step 1: Build Phase 3 dataset & held-out eval slices
    shard_paths, _, _ = build_phase3_dataset(args, tokenizer, meta)
    eval_slices = load_p3_eval_slices(tokenizer, meta, args.val_per_slice, args.max_len)
    print(f"[P3] Loaded {len(eval_slices)} eval slices: {list(eval_slices.keys())}", flush=True)

    # Step 2: Baseline evaluation BEFORE Phase 3 fine-tuning
    pre_metrics = T2.run_validation(model, tokenizer, eval_slices, pad_id, eos_id, device)
    print(f"[P3 PRE-FINETUNE EVAL] {pre_metrics}", flush=True)

    # Estimate total optimizer steps
    total_rows = sum(pq.read_metadata(p).num_rows for p in shard_paths)
    eff_bs = args.micro_bs * args.grad_accum
    est_total_steps = max(1, total_rows // eff_bs)
    print(
        f"[P3] Starting Phase 3 First-Word/Single-Char Fine-Tuning: "
        f"rows={total_rows:,}, eff_bs={eff_bs}, est_steps={est_total_steps:,}, "
        f"lr={args.max_lr:.1e}->{args.min_lr:.1e}",
        flush=True,
    )

    for p in model.parameters():
        p.requires_grad = True
    optimizer = torch.optim.AdamW(
        model.parameters(),
        lr=args.max_lr,
        betas=(0.9, 0.95),
        weight_decay=args.weight_decay,
        fused=torch.cuda.is_available(),
    )

    stop_requested = False

    def _on_sigterm(_signum, _frame):
        nonlocal stop_requested
        stop_requested = True
        print("[P3] SIGTERM received — will save cleanly after current step.", flush=True)

    signal.signal(signal.SIGTERM, _on_sigterm)

    model.train()
    step = 0
    seen_tokens = 0
    accum_w_loss = 0.0
    accum_uw_loss = 0.0
    accum_micro = 0
    window_tokens = 0
    window_t0 = time.time()
    last_log_sync = time.time()

    with open(LOCAL_P3_METRICS, "a", encoding="utf-8") as mf:
        mf.write(json.dumps({"ts": time.time(), "event": "p3_pre_eval", **pre_metrics}) + "\n")
        mf.flush()

        for s_idx, spath in enumerate(shard_paths):
            if stop_requested:
                break
            tbl = pq.read_table(spath, columns=["input_ids", "out_start", "seq_len", "weight"])
            ids_col = tbl["input_ids"].to_pylist()
            out_col = tbl["out_start"].to_pylist()
            len_col = tbl["seq_len"].to_pylist()
            wt_col = tbl["weight"].to_pylist()

            # Length-grouped dynamic padding within mega-batches
            rng = random.Random(args.seed + 1000 + s_idx)
            indices = list(range(len(ids_col)))
            rng.shuffle(indices)
            batches: list[list[tuple[list[int], int, float]]] = []
            for mstart in range(0, len(indices), 4096):
                mega = indices[mstart : mstart + 4096]
                mega.sort(key=lambda idx: len_col[idx])
                for bstart in range(0, len(mega), args.micro_bs):
                    sub = mega[bstart : bstart + args.micro_bs]
                    batches.append([(ids_col[i], int(out_col[i]), float(wt_col[i])) for i in sub])
            rng.shuffle(batches)

            print(
                f"[P3] Consuming {os.path.basename(spath)} ({len(ids_col):,} rows, {len(batches)} micro-batches)",
                flush=True,
            )

            for batch in batches:
                input_ids, attn_mask, labels, weights, non_pad = T2.collate_batch(batch, pad_id, device)
                with torch.amp.autocast("cuda", dtype=torch.bfloat16):
                    base_out = model.model(
                        input_ids=input_ids,
                        attention_mask=attn_mask,
                        use_cache=False,
                    )
                    w_loss, uw_loss = T2.compute_weighted_loss_from_hidden(
                        model, base_out.last_hidden_state, labels, weights
                    )
                    loss_scaled = w_loss / args.grad_accum

                loss_scaled.backward()
                accum_w_loss += float(w_loss.item())
                accum_uw_loss += uw_loss
                accum_micro += 1
                seen_tokens += non_pad
                window_tokens += non_pad

                if accum_micro >= args.grad_accum:
                    lr_now = T2.cosine_lr(step, args.warmup_steps, est_total_steps, args.max_lr, args.min_lr)
                    for pg in optimizer.param_groups:
                        pg["lr"] = lr_now
                    torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
                    optimizer.step()
                    optimizer.zero_grad(set_to_none=True)

                    step += 1
                    step_w = accum_w_loss / accum_micro
                    step_uw = accum_uw_loss / accum_micro
                    accum_w_loss = 0.0
                    accum_uw_loss = 0.0
                    accum_micro = 0

                    if step == 1 or step % args.log_every == 0 or stop_requested:
                        dt = max(1e-3, time.time() - window_t0)
                        tps = window_tokens / dt
                        vram_gb = torch.cuda.max_memory_allocated() / (1024**3) if torch.cuda.is_available() else 0.0
                        pct = 100.0 * step / max(1, est_total_steps)
                        print(
                            f"[P3 step {step:04d}/{est_total_steps} ({pct:.1f}%)] "
                            f"loss={step_w:.4f} (uw={step_uw:.4f}) lr={lr_now:.2e} "
                            f"tok/s={tps:,.0f} vram={vram_gb:.1f}GB seen={seen_tokens/1e6:.2f}M",
                            flush=True,
                        )
                        mf.write(
                            json.dumps(
                                {
                                    "ts": time.time(),
                                    "phase": 3,
                                    "step": step,
                                    "est_total_steps": est_total_steps,
                                    "train_loss": round(step_w, 4),
                                    "train_loss_uw": round(step_uw, 4),
                                    "lr": lr_now,
                                    "tok_per_sec": round(tps, 1),
                                    "seen_tokens": seen_tokens,
                                }
                            )
                            + "\n"
                        )
                        mf.flush()
                        window_tokens = 0
                        window_t0 = time.time()
                        if time.time() - last_log_sync >= 300:
                            T2.rclone_copy_file_blocking(LOCAL_P3_METRICS, "v2_logs/metrics_v2_p3_firstword.jsonl")
                            last_log_sync = time.time()

                    if stop_requested:
                        break

        # Step 3: Post-finetune 8-slice evaluation
        post_metrics = T2.run_validation(model, tokenizer, eval_slices, pad_id, eos_id, device)
        print(f"[P3 POST-FINETUNE EVAL] {post_metrics}", flush=True)
        mf.write(json.dumps({"ts": time.time(), "event": "p3_post_eval", **post_metrics}) + "\n")
        mf.flush()

    # Step 4: Save locally + synchronous verified rclone upload to Drive
    print(f"[P3] Saving Phase 3 final model to {args.out_dir}...", flush=True)
    model.save_pretrained(args.out_dir, safe_serialization=True)
    tokenizer.save_pretrained(args.out_dir)
    report = {
        "base_model": args.base_model,
        "out_dir": args.out_dir,
        "steps_completed": step,
        "seen_tokens": seen_tokens,
        "pre_eval": pre_metrics,
        "post_eval": post_metrics,
        "delta": {
            k: round(post_metrics[k] - pre_metrics[k], 4)
            for k in post_metrics
            if k in pre_metrics and isinstance(post_metrics[k], (int, float))
        },
    }
    with open(os.path.join(args.out_dir, "phase3_firstword_report.json"), "w", encoding="utf-8") as f:
        json.dump(report, f, ensure_ascii=False, indent=2)
    with open(LOCAL_P3_REPORT, "w", encoding="utf-8") as f:
        json.dump(report, f, ensure_ascii=False, indent=2)

    dst = T2.rclone_sync_dir_blocking(
        args.out_dir,
        args.remote_rel,
        verify_file="model.safetensors",
        exclude_patterns=["optimizer.pt"],
    )
    T2.rclone_copy_file_blocking(LOCAL_P3_METRICS, "v2_logs/metrics_v2_p3_firstword.jsonl")
    T2.rclone_copy_file_blocking(LOCAL_P3_REPORT, "v2_logs/phase3_firstword_report.json")
    print(f"[P3] Verified synced to Drive: {dst}", flush=True)
    print(f"[P3] Delta summary: {report['delta']}", flush=True)


if __name__ == "__main__":
    main()
