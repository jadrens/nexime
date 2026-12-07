#!/usr/bin/env python3
"""Build NexIME Qwen3-0.6B-Pinyin v3 Zero-Leakage Eval Suite & 4-Variant Training Shards.

Supports:
  1) `--mode eval_only`:
     Builds unified zero-leakage `v3_eval/` + `holdout_hashes.json` covering:
       - MCP Telegram (`tg`) multi-turn chat (`clean`, `5pct`, `20pct`)
       - 10-Corpus Stratified Overall (`clean`, `5pct`, `20pct`)
       - Domain Lexicon v4 Medical/STEM/Tech/Wiki/ACG (`5pct`, `20pct`)
       - Chiboard (`全拼音2汉字`) whole-sentence (`clean`, `5pct`, `20pct`) & streaming prefixes (`5pct`, `20pct`)
     and uploads `v3_eval/` to `gdrive:pinyin_llm/v3_eval`.

  2) `--mode build_variant --track {4scheme|chiboard} --typo_rate {0.05|0.20}`:
     Uses 40-way NVMe bucket scatter-shuffle so EVERY Parquet shard has an exact i.i.d. mixture of:
       - Pillar 1: MCP Telegram (`tg_daily`, `tg_tech`, `tg_acg` multi-turn chat & whole sentences)
       - Pillar 2: Multi-Domain General & ACG (`dataset_shards` Wiki/LCCC/Zhihu/Bili/XHS/Weibo/Douban/Tech + `phase3_shards` Moegirl)
       - Pillar 3: Vertical Domain Lexicon v4 (`domain_lexicon_v4.tsv.gz`: Medical/HRT, STEM, Tech, Finance, Wiki, ACG, Geo)
       - Pillar 4: Cold-Start First-Word, Single-Char Disambiguation & Vowel-Boundary Mastery (`fangan`/`xian`/`minge`)
       - Pillar 5: Chinese Idioms (`成语`) & Popular Classical Poetry (`唐诗宋词`)
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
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
import urllib.request

import pyarrow as pa
import pyarrow.parquet as pq
from transformers import AutoTokenizer

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, SCRIPT_DIR)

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
HANZI_ONLY_RE = re.compile(r"^[\u4e00-\u9fff]+$")
LEADING_HANZI_RE = re.compile(r"^[\u4e00-\u9fff]+")

SCHEME_WEIGHTS_4: tuple[tuple[str, float], ...] = (
    ("quanpin", 0.28),
    ("xiaohe", 0.24),
    ("ziranma", 0.24),
    ("microsoft", 0.24),
)

DOMAIN_SAMPLE_WEIGHTS: tuple[tuple[str, float], ...] = (
    ("medical", 0.24),
    ("stem", 0.15),
    ("tech_industry", 0.12),
    ("finance_law", 0.08),
    ("wiki", 0.12),
    ("acg", 0.07),
    ("geo_hot", 0.07),
    ("idiom", 0.06),
    ("humanities", 0.04),
    ("composite_daily", 0.05),
)

PRIORITY_MULTIPLIER: dict[int, float] = {5: 14.0, 4: 3.5, 3: 2.2, 2: 1.5, 1: 1.0}

DOMAIN_CTX_PREFIXES: dict[str, tuple[str, ...]] = {
    "medical": ("医生开了", "每天吃一颗", "副作用包括", "查一下", "买一盒", "说明书写着", "处方上是", "复查项目有", "推荐剂量是"),
    "stem": ("化学式是", "反应生成", "根据", "实验测得", "公式推导涉及", "论文提到了", "原理基于", "结构属于"),
    "tech_industry": ("部署了", "接口出现", "这个模型用了", "性能瓶颈在", "架构采用", "线上触发了", "代码实现了"),
    "geo_hot": ("出差去", "导航到", "高铁直达", "旅游去了", "位置在", "地图搜索", "听说最近"),
    "idiom": ("真是", "可谓", "形容这种现象用", "千万不要", "让人觉得", "简直是"),
    "humanities": ("历史上", "典故出自", "书中提到", "文献记载", "关于"),
    "finance_law": ("财报显示", "合同约定", "法院判决", "监管要求", "投资组合包括", "条款规定"),
    "wiki": ("听说过", "百科词条", "了解一下", "历史上著名的", "资料提到", "属于"),
    "acg": ("最近在玩", "入坑了", "最喜欢的角色是", "番剧叫", "抽到了", "弹幕都在刷"),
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


def rclone_pull(remote_rel: str, local_dst: str, rclone_root: str, is_dir: bool = False) -> bool:
    if is_dir and os.path.isdir(local_dst) and os.listdir(local_dst):
        return True
    if not is_dir and os.path.isfile(local_dst) and os.path.getsize(local_dst) > 100:
        return True
    os.makedirs(os.path.dirname(os.path.abspath(local_dst)), exist_ok=True)
    src = f"{rclone_root.rstrip('/')}/{remote_rel.lstrip('/')}"
    cmd = ["rclone", "copy" if is_dir else "copyto", src, local_dst, "--transfers=6", "--checkers=6", "--retries=5"]
    res = subprocess.run(cmd)
    return res.returncode == 0


def fetch_url_cached(url: str, dest: Path, timeout: int = 40) -> bool:
    if dest.exists() and dest.stat().st_size > 100:
        return True
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_suffix(dest.suffix + ".tmp")
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "NexIME-v3-Builder/1.0"})
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            tmp.write_bytes(resp.read())
        os.replace(tmp, dest)
        return True
    except Exception as exc:
        print(f"[WARN] URL fetch failed {url}: {exc}", flush=True)
        if tmp.exists():
            tmp.unlink()
        return False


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


def load_idiom_and_poetry_pairs(cache_dir: str) -> tuple[list[tuple[str, str]], list[tuple[str, str]]]:
    cdir = Path(cache_dir)
    idiom_pairs: list[tuple[str, str]] = []
    idiom_f = cdir / "idiom.json"
    for u in (
        "https://raw.githubusercontent.com/pwxcoo/chinese-xinhua/master/data/idiom.json",
        "https://cdn.jsdelivr.net/gh/pwxcoo/chinese-xinhua@master/data/idiom.json",
    ):
        if fetch_url_cached(u, idiom_f):
            break
    if idiom_f.exists():
        try:
            for row in json.loads(idiom_f.read_text(encoding="utf-8")):
                w = str(row.get("word", "")).strip()
                if 4 <= len(w) <= 8 and HANZI_ONLY_RE.match(w):
                    idiom_pairs.append(("", w))
                    ex = str(row.get("example", "")).strip()
                    if ex and w in ex and ex != "无":
                        idx = ex.find(w)
                        ctx = ex[max(0, idx - 40) : idx].strip()
                        if len(ctx) >= 2:
                            idiom_pairs.append((ctx, w))
        except Exception as exc:
            print(f"[WARN] idiom parse error: {exc}", flush=True)

    poetry_pairs: list[tuple[str, str]] = []
    t2s = None
    try:
        from opencc import OpenCC
        t2s = OpenCC("t2s")
    except Exception:
        pass

    def simp(s: str) -> str:
        return t2s.convert(s) if t2s else s

    poem_sources = [
        ("tang300.json", "https://raw.githubusercontent.com/chinese-poetry/chinese-poetry/master/%E5%85%A8%E5%94%90%E8%AF%97/%E5%94%90%E8%AF%97%E4%B8%89%E7%99%BE%E9%A6%96.json", 6),
        ("songci300.json", "https://raw.githubusercontent.com/chinese-poetry/chinese-poetry/master/%E5%AE%8B%E8%AF%8D/%E5%AE%8B%E8%AF%8D%E4%B8%89%E7%99%BE%E9%A6%96.json", 5),
        ("shijing.json", "https://raw.githubusercontent.com/chinese-poetry/chinese-poetry/master/%E8%AF%97%E7%BB%8F/shijing.json", 2),
        ("chuci.json", "https://raw.githubusercontent.com/chinese-poetry/chinese-poetry/master/%E6%A5%9A%E8%BE%9E/chuci.json", 2),
        ("tang_0.json", "https://raw.githubusercontent.com/chinese-poetry/chinese-poetry/master/%E5%85%A8%E5%94%90%E8%AF%97/poet.tang.0.json", 1),
        ("song_0.json", "https://raw.githubusercontent.com/chinese-poetry/chinese-poetry/master/%E5%85%A8%E5%94%90%E8%AF%97/poet.song.0.json", 1),
    ]
    for fname, url, rep in poem_sources:
        pf = cdir / fname
        if not fetch_url_cached(url, pf):
            continue
        try:
            file_p: list[tuple[str, str]] = []
            for row in json.loads(pf.read_text(encoding="utf-8")):
                paras = row.get("paragraphs") or row.get("content") or []
                if isinstance(paras, str):
                    paras = [paras]
                clauses: list[str] = []
                for pr in paras:
                    for pt in re.split(r"[，。！？；、\s]+", simp(str(pr)).strip()):
                        if 4 <= len(pt) <= 16 and HANZI_ONLY_RE.match(pt):
                            clauses.append(pt)
                for i, ln in enumerate(clauses):
                    file_p.append(("", ln))
                    if i > 0:
                        file_p.append((clauses[i - 1] + "，", ln))
                    if i % 2 == 0 and i + 1 < len(clauses) and len(ln) + len(clauses[i + 1]) <= 18:
                        file_p.append(("", f"{ln}，{clauses[i + 1]}。"))
            for _ in range(rep):
                poetry_pairs.extend(file_p)
        except Exception as exc:
            print(f"[WARN] poetry {fname} parse error: {exc}", flush=True)

    print(f"[EXTRA] Idioms={len(idiom_pairs):,}, Poetry={len(poetry_pairs):,}", flush=True)
    return idiom_pairs, poetry_pairs


# ---------------------------------------------------------------------------
# Eval Suite Builder (`--mode eval_only`)
# ---------------------------------------------------------------------------
def build_eval_suite(
    eval_dir: str,
    tg_path: str,
    lex_path: str,
    overall_eval_path: str,
    rclone_root: str,
    seed: int = 202612,
) -> set[str]:
    load_pinyin_dicts()
    os.makedirs(eval_dir, exist_ok=True)
    rng = random.Random(seed)
    holdout_hashes: set[str] = set()

    def write_jsonl(fname: str, rows: list[dict[str, Any]]) -> None:
        p = os.path.join(eval_dir, fname)
        with open(p, "w", encoding="utf-8") as f:
            for r in rows:
                f.write(json.dumps(r, ensure_ascii=False) + "\n")
        print(f"  [EVAL] Wrote {len(rows):4d} -> {fname}", flush=True)

    # 1. Stratified Overall 10-Corpus Eval (from overall_multi_corpus_eval.jsonl)
    overall_pairs: list[dict[str, Any]] = []
    if os.path.isfile(overall_eval_path):
        with open(overall_eval_path, "r", encoding="utf-8") as f:
            for ln in f:
                if ln.strip():
                    rec = json.loads(ln)
                    if rec.get("out"):
                        holdout_hashes.add(target_hash(rec["out"]))
                        overall_pairs.append(rec)
    rng.shuffle(overall_pairs)
    ov_sub = overall_pairs[:480]

    for label, tr in (("clean", 0.0), ("5pct", 0.05), ("20pct", 0.20)):
        rows_4s = []
        rows_cb = []
        for idx, rec in enumerate(ov_sub):
            ctx, tgt = rec.get("ctx", ""), rec["out"]
            items = text_to_pinyin_items(tgt)
            if items:
                sc = SCHEMES_4[idx % 4]
                py_s, _, _ = simulate_scheme_input(
                    items, sc, rng, typo_rate=tr, allow_shorthand=False, exact_rate=True
                )
                rows_4s.append(
                    {"ctx": ctx, "py_raw": py_s, "out": tgt, "scheme": sc, "corpus": rec.get("family", "general")}
                )
            cb_keys, cb_tgt, _, _ = simulate_chiboard_input(
                tgt, rng, typo_rate=tr, allow_progressive_prefix=False, exact_rate=True
            )
            if cb_keys and cb_tgt:
                rows_cb.append(
                    {"ctx": ctx, "py_raw": cb_keys, "out": cb_tgt, "scheme": "chiboard", "corpus": rec.get("family", "general")}
                )
        write_jsonl(f"val_overall_4scheme_{label}.jsonl", rows_4s)
        write_jsonl(f"val_overall_chiboard_{label}.jsonl", rows_cb)

    # 2. MCP Telegram Multi-Turn Eval (600 held-out items stratified across tg_daily / tg_tech / tg_acg)
    tg_buckets: dict[str, list[dict[str, str]]] = defaultdict(list)
    with gzip.open(tg_path, "rt", encoding="utf-8") as f:
        for i, ln in enumerate(f):
            if i % 37 != 0:  # deterministic stride across all chats
                continue
            rec = json.loads(ln)
            out_t = rec["out"]
            if 4 <= len(out_t) <= 36 and target_hash(out_t) not in holdout_hashes:
                tg_buckets[rec["domain"]].append(rec)

    tg_eval_raw: list[dict[str, str]] = []
    for dom, quota in (("tg_daily", 260), ("tg_tech", 220), ("tg_acg", 120)):
        pool = tg_buckets[dom]
        rng.shuffle(pool)
        for r in pool:
            th = target_hash(r["out"])
            if th not in holdout_hashes:
                holdout_hashes.add(th)
                tg_eval_raw.append(r)
                if sum(1 for x in tg_eval_raw if x["domain"] == dom) >= quota:
                    break
    rng.shuffle(tg_eval_raw)

    for label, tr in (("clean", 0.0), ("5pct", 0.05), ("20pct", 0.20)):
        rows_4s = []
        rows_cb = []
        for idx, rec in enumerate(tg_eval_raw[:480]):
            ctx, tgt, dom = rec["ctx"], rec["out"], rec["domain"]
            items = text_to_pinyin_items(tgt)
            if items and len(tgt) <= 24:
                sc = SCHEMES_4[idx % 4]
                py_s, _, _ = simulate_scheme_input(
                    items, sc, rng, typo_rate=tr, allow_shorthand=False, exact_rate=True
                )
                rows_4s.append({"ctx": ctx, "py_raw": py_s, "out": tgt, "scheme": sc, "corpus": dom})
            cb_keys, cb_tgt, _, _ = simulate_chiboard_input(
                tgt, rng, typo_rate=tr, allow_progressive_prefix=False, exact_rate=True
            )
            if cb_keys and cb_tgt:
                rows_cb.append({"ctx": ctx, "py_raw": cb_keys, "out": cb_tgt, "scheme": "chiboard", "corpus": dom})
        write_jsonl(f"val_tg_4scheme_{label}.jsonl", rows_4s)
        write_jsonl(f"val_tg_chiboard_{label}.jsonl", rows_cb)

    # Chiboard progressive mid-typing streaming prefix eval (`5pct` & `20pct`)
    for label, tr in (("5pct", 0.05), ("20pct", 0.20)):
        stream_rows = []
        for rec in tg_eval_raw[100:460]:
            tgt = rec["out"]
            if len(CJK_RE.findall(tgt)) < 4:
                continue
            # Force progressive prefix cut
            r_sub = random.Random(rng.randint(1, 10**9))
            # Retry up to 6 times to hit streaming_prefix submode
            for _ in range(8):
                cb_keys, cb_tgt, _, sm = simulate_chiboard_input(
                    tgt, r_sub, typo_rate=tr, allow_progressive_prefix=True, exact_rate=True
                )
                if sm == "streaming_prefix" and cb_keys and cb_tgt:
                    stream_rows.append(
                        {"ctx": rec["ctx"], "py_raw": cb_keys, "out": cb_tgt, "scheme": "chiboard", "corpus": "streaming_prefix"}
                    )
                    break
        write_jsonl(f"val_chiboard_streaming_{label}.jsonl", stream_rows[:300])

    # 3. Domain Lexicon v4 Eval (480 held-out proper nouns across medical/STEM/tech/finance/wiki/ACG)
    lex_entries = load_domain_lexicon(lex_path)
    by_dom: dict[str, list[LexiconEntry]] = defaultdict(list)
    for e in lex_entries:
        if 3 <= len(e.word) <= 12 and target_hash(e.word) not in holdout_hashes:
            by_dom[e.domain].append(e)

    dom_eval: list[LexiconEntry] = []
    for dom, quota in (
        ("medical", 140), ("stem", 90), ("tech_industry", 70), ("wiki", 60),
        ("finance_law", 45), ("acg", 40), ("geo_hot", 35),
    ):
        pool = sorted(by_dom[dom], key=lambda x: (-x.priority, x.word))
        rng.shuffle(pool[: max(quota * 8, 400)])
        cnt = 0
        for e in pool:
            th = target_hash(e.word)
            if th not in holdout_hashes:
                holdout_hashes.add(th)
                dom_eval.append(e)
                cnt += 1
                if cnt >= quota:
                    break

    for label, tr in (("clean", 0.0), ("5pct", 0.05), ("20pct", 0.20)):
        rows_4s = []
        rows_cb = []
        for idx, e in enumerate(dom_eval):
            prefixes = DOMAIN_CTX_PREFIXES.get(e.domain, ("关于",))
            ctx = "" if idx % 2 == 0 else rng.choice(prefixes)
            items = [(True, s) for s in e.syllables]
            sc = SCHEMES_4[idx % 4]
            py_s, _, _ = simulate_scheme_input(
                items, sc, rng, typo_rate=tr, allow_shorthand=False, exact_rate=True
            )
            rows_4s.append({"ctx": ctx, "py_raw": py_s, "out": e.word, "scheme": sc, "corpus": e.domain})
            full_tgt = f"{ctx}{e.word}" if ctx else e.word
            cb_keys, cb_tgt, _, _ = simulate_chiboard_input(
                full_tgt, rng, typo_rate=tr, allow_progressive_prefix=False, exact_rate=True
            )
            if cb_keys and cb_tgt:
                rows_cb.append({"ctx": "", "py_raw": cb_keys, "out": cb_tgt, "scheme": "chiboard", "corpus": e.domain})
        write_jsonl(f"val_domain_4scheme_{label}.jsonl", rows_4s)
        write_jsonl(f"val_domain_chiboard_{label}.jsonl", rows_cb)

    holdout_file = os.path.join(eval_dir, "holdout_hashes.json")
    with open(holdout_file, "w", encoding="utf-8") as f:
        json.dump(sorted(holdout_hashes), f)
    print(f"[EVAL DONE] Total zero-leakage holdout target hashes: {len(holdout_hashes):,}", flush=True)

    if rclone_root and shutil.which("rclone"):
        dst = f"{rclone_root.rstrip('/')}/v3_eval"
        subprocess.run(["rclone", "copy", eval_dir, dst, "--transfers=6", "--retries=5"], check=True)
        print(f"[EVAL SYNC] Uploaded v3_eval -> {dst}", flush=True)
    return holdout_hashes


# ---------------------------------------------------------------------------
# Parallel Worker Encoding for Variant Shard Generation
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
    """Encode `(ctx, target, weight, source, explicit_space_syls)` for `4scheme` or `chiboard`."""
    rng = random.Random(seed)
    out_rows: list[tuple[list[int], int, int, float, str, str]] = []

    for ctx, target, weight, source, explicit_py in records:
        if not target or target_hash(target) in _W_HOLDOUTS:
            continue

        if track == "chiboard":
            allow_prog = source in ("tg_chat", "v1_general", "vowel_boundary", "moegirl_acg")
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
            allow_short = source in ("tg_chat", "v1_general", "moegirl_acg")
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
    if len(indices) > max_rows_from_shard:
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

        # For Chiboard whole-sentence mode: 38% of the time stitch trailing clause of `ctx` + `target`
        # into a true multi-clause whole sentence (12..40 chars)!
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


def has_vowel_boundary(text: str) -> bool:
    items = text_to_pinyin_items(text)
    prev_h = False
    for is_h, val in items:
        if is_h and prev_h and val and val[0] in VOWEL_START_CHARS:
            return True
        prev_h = is_h
    return False


def build_variant_shards(args: argparse.Namespace) -> None:
    t0 = time.time()
    os.makedirs(args.shards_dir, exist_ok=True)
    manifest_p = os.path.join(args.shards_dir, "MANIFEST_V3_DONE.json")
    if os.path.isfile(manifest_p) and not args.force_rebuild:
        print(f"[BUILD] Found existing {manifest_p}; skipping rebuild.", flush=True)
        return

    with open(os.path.join(args.eval_dir, "holdout_hashes.json"), "r", encoding="utf-8") as f:
        holdouts_list: list[str] = json.load(f)
    holdout_set = set(holdouts_list)
    print(f"[BUILD] Track={args.track} typo_rate={args.typo_rate:.2f} | Holdouts={len(holdout_set):,}", flush=True)

    rng = random.Random(args.seed + (101 if args.track == "chiboard" else 0) + int(args.typo_rate * 1000))
    n_buckets = args.num_shards
    bucket_dir = os.path.join(args.work_dir, f"buckets_{args.track}_{int(args.typo_rate*100):02d}")
    if os.path.exists(bucket_dir):
        shutil.rmtree(bucket_dir)
    os.makedirs(bucket_dir, exist_ok=True)
    bucket_files = [open(os.path.join(bucket_dir, f"b_{i:03d}.pkl"), "wb") for i in range(n_buckets)]
    bucket_counts = [0] * n_buckets
    source_counter: Counter[str] = Counter()

    def scatter_rows(rows: list[tuple[list[int], int, int, float, str, str]]) -> None:
        if not rows:
            return
        # Group into mini-chunks per bucket for super-fast pickle I/O
        per_b: list[list[tuple[list[int], int, int, float, str, str]]] = [[] for _ in range(n_buckets)]
        start_b = rng.randrange(n_buckets)
        for idx, r in enumerate(rows):
            b = (start_b + idx) % n_buckets
            per_b[b].append(r)
            source_counter[r[4]] += 1
        for b in range(n_buckets):
            if per_b[b]:
                pickle.dump(per_b[b], bucket_files[b], protocol=pickle.HIGHEST_PROTOCOL)
                bucket_counts[b] += len(per_b[b])

    # Assemble raw text records for Pillars 1, 3, 4, 5
    text_records: list[tuple[str, str, float, str, str]] = []
    char_freq: Counter[str] = Counter()
    firstword_pool: list[str] = []
    single_ctx_pool: list[tuple[str, str]] = []
    vowel_boundary_pool: list[tuple[str, str]] = []

    # --- Pillar 1: MCP Telegram (`tg_corpus.jsonl.gz`) ---
    sc_f = max(0.05, float(args.scale))
    tg_target = int((3100000 if args.track == "chiboard" else 2800000) * sc_f)
    print(f"[PILLAR 1] Loading MCP Telegram corpus (scale={sc_f:.2f}, target={tg_target:,})...", flush=True)
    tg_candidates: list[tuple[str, str, float, str, str]] = []
    tg_keep_prob = min(1.0, (tg_target * 1.25) / 3800000.0)
    with gzip.open(args.tg_path, "rt", encoding="utf-8") as f:
        for ln in f:
            if tg_keep_prob < 1.0 and rng.random() > tg_keep_prob:
                continue
            rec = json.loads(ln)
            ctx, out_t, knd = rec["ctx"], rec["out"], rec["kind"]
            if target_hash(out_t) in holdout_set:
                continue
            # Track B (`chiboard`) favors full `chat_turn` and `sentence` while keeping `clause`s too
            if args.track == "chiboard" and knd == "clause" and len(out_t) < 5 and rng.random() < 0.45:
                continue
            wt = 1.95 if args.track == "chiboard" else 1.85
            tg_candidates.append((ctx, out_t, wt, "tg_chat", ""))

            # Harvest cold-start first words & single-char stats from natural TG messages
            if len(char_freq) < 6000 or rng.random() < 0.08:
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
                # Quick heuristic check for vowel-initial chars common in Mandarin (`安案额恶爱奥欧恩儿昂`)
                if any(vc in out_t for vc in "安案额恶爱奥欧恩儿昂阿俄偶按暗岸饿傲"):
                    vowel_boundary_pool.append((ctx, out_t))

    rng.shuffle(tg_candidates)
    text_records.extend(tg_candidates[:tg_target])
    del tg_candidates
    print(f"  [PILLAR 1] Queued {len(text_records):,} TG records.", flush=True)

    # --- Pillar 3: Domain Lexicon v4 (`domain_lexicon_v4.tsv.gz`) ---
    lex_entries = [e for e in load_domain_lexicon(args.lex_path) if target_hash(e.word) not in holdout_set]
    by_dom: dict[str, list[LexiconEntry]] = defaultdict(list)
    by_dom_weights: dict[str, list[float]] = defaultdict(list)
    for e in lex_entries:
        by_dom[e.domain].append(e)
        lb = 2.4 if 4 <= len(e.word) <= 10 else 1.2
        by_dom_weights[e.domain].append(PRIORITY_MULTIPLIER.get(e.priority, 1.0) * lb)
        if args.track == "chiboard" and len(e.syllables) >= 2:
            if any(s[0] in VOWEL_START_CHARS for s in e.syllables[1:]):
                vowel_boundary_pool.append(("", e.word))

    dom_target = int((950000 if args.track == "chiboard" else 1250000) * sc_f)
    print(f"[PILLAR 3] Sampling {dom_target:,} Domain Lexicon v4 records...", flush=True)
    avail_doms = [(d, w) for d, w in DOMAIN_SAMPLE_WEIGHTS if by_dom.get(d)]
    for d, w in avail_doms:
        quota = int(dom_target * w)
        chosen = rng.choices(by_dom[d], weights=by_dom_weights[d], k=quota)
        prefixes = DOMAIN_CTX_PREFIXES.get(d, ("关于",))
        for idx, e in enumerate(chosen):
            if args.track == "chiboard":
                # In Chiboard mode: 60% full sentence with domain prefix + optional suffix, 40% standalone
                if idx % 5 < 3:
                    pfx = rng.choice(prefixes)
                    sfx = rng.choice(("。", "，效果不错。", "，需要重点关注。", ""))
                    full_s = f"{pfx}{e.word}{sfx}"
                    if target_hash(full_s) not in holdout_set:
                        text_records.append(("", full_s, 2.25, f"domain_{d}", ""))
                else:
                    text_records.append(("", e.word, 2.30, f"domain_{d}", e.pinyin))
            else:
                if idx % 10 < 5:
                    text_records.append(("", e.word, 2.35, f"domain_{d}", e.pinyin))
                elif idx % 10 < 9:
                    text_records.append((rng.choice(prefixes), e.word, 2.25, f"domain_{d}", e.pinyin))
                elif len(e.word) >= 6:
                    cut = len(e.word) // 2
                    suf = e.word[cut:]
                    if target_hash(suf) not in holdout_set:
                        text_records.append((e.word[:cut], suf, 2.10, f"domain_{d}", " ".join(e.syllables[cut:])))

    # --- Pillar 4: Cold-Start First-Word, Single-Char & Vowel-Boundary Mastery ---
    if args.track == "4scheme":
        fw_n = int(480000 * sc_f)
        sc_empty_n = int(160000 * sc_f)
        sc_ctx_n = int(180000 * sc_f)
        for _ in range(fw_n):
            if firstword_pool:
                w = rng.choice(firstword_pool)
                text_records.append(("", w, 1.95, "firstword_empty", ""))
        top_chars = [c for c, _ in char_freq.most_common(3500) if target_hash(c) not in holdout_set]
        top_wts = [(char_freq[c] ** 0.72) for c in top_chars]
        if top_chars:
            for ch in rng.choices(top_chars, weights=top_wts, k=sc_empty_n):
                text_records.append(("", ch, 1.85, "singlechar_empty", ""))
        for _ in range(sc_ctx_n):
            if single_ctx_pool:
                c_ctx, c_ch = rng.choice(single_ctx_pool)
                text_records.append((c_ctx, c_ch, 1.85, "singlechar_ctx", ""))
    else:
        # Chiboard: Vowel-initial syllable boundary mastery (`fangan`, `xian`, `minge`, `lianai`) + short openings
        vb_target = int(450000 * sc_f)
        if vowel_boundary_pool:
            for _ in range(vb_target):
                c_ctx, c_tgt = rng.choice(vowel_boundary_pool)
                if target_hash(c_tgt) not in holdout_set:
                    text_records.append((c_ctx, c_tgt, 2.15, "vowel_boundary", ""))
        for _ in range(int(250000 * sc_f)):
            if firstword_pool:
                w = rng.choice(firstword_pool)
                text_records.append(("", w, 1.90, "firstword_empty", ""))

    # --- Pillar 5: Idioms & Classical Poetry ---
    idioms, poems = load_idiom_and_poetry_pairs(os.path.join(args.work_dir, "raw_cache"))
    if idioms:
        for _ in range(int((280000 if args.track == "4scheme" else 220000) * sc_f)):
            c_ctx, c_tgt = rng.choice(idioms)
            if target_hash(c_tgt) not in holdout_set:
                text_records.append((c_ctx, c_tgt, 2.35, "idiom", ""))
    if poems:
        for _ in range(int((300000 if args.track == "4scheme" else 260000) * sc_f)):
            c_ctx, c_tgt = rng.choice(poems)
            if target_hash(c_tgt) not in holdout_set:
                text_records.append((c_ctx, c_tgt, 2.35, "poetry", ""))

    rng.shuffle(text_records)
    print(f"[ENCODE] Encoding {len(text_records):,} Pillar 1/3/4/5 records across {args.workers} workers...", flush=True)

    v1_shards = sorted(glob.glob(os.path.join(args.v1_shards_dir, "shard_*.parquet")))
    p3_shards = sorted(glob.glob(os.path.join(args.p3_shards_dir, "*.parquet")))

    chunk_sz = 25000
    with ProcessPoolExecutor(
        max_workers=args.workers,
        initializer=_init_enc_worker,
        initargs=(args.init_model_dir, args.v1_tok_dir, holdouts_list),
    ) as ex:
        futs = []
        for idx, start in enumerate(range(0, len(text_records), chunk_sz)):
            sub = text_records[start : start + chunk_sz]
            futs.append(ex.submit(_encode_batch_worker, sub, args.track, args.typo_rate, args.max_len, args.seed + idx))

        # --- Pillar 2: Multi-Domain General (`v1_shards`) & Moegirl ACG (`p3_shards`) ---
        if v1_shards and args.v1_tok_dir:
            per_v1 = max(5000, math.ceil(int(2200000 * sc_f) / len(v1_shards)))
            for s_i, sp in enumerate(v1_shards):
                futs.append(
                    ex.submit(
                        _decode_and_encode_v1_shard_worker,
                        sp, "v1_general", 1.05, args.track, args.typo_rate, args.max_len, per_v1, args.seed + 5000 + s_i,
                    )
                )
        if p3_shards and args.v1_tok_dir:
            per_p3 = max(4000, math.ceil(int(400000 * sc_f) / len(p3_shards)))
            for s_i, sp in enumerate(p3_shards):
                futs.append(
                    ex.submit(
                        _decode_and_encode_v1_shard_worker,
                        sp, "moegirl_acg", 1.55, args.track, args.typo_rate, args.max_len, per_p3, args.seed + 8000 + s_i,
                    )
                )

        del text_records
        done_cnt = 0
        total_futs = len(futs)
        for fut in futs:
            rows = fut.result()
            scatter_rows(rows)
            done_cnt += 1
            if done_cnt % 25 == 0 or done_cnt == total_futs:
                print(
                    f"  [SCATTER] {done_cnt}/{total_futs} jobs | total_rows={sum(bucket_counts):,}",
                    flush=True,
                )

    for bf in bucket_files:
        bf.close()

    # Finalize each bucket into a shuffled Parquet shard (`shard_0000.parquet` .. `shard_{N-1:04d}.parquet`)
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
        "version": "v3",
        "track": args.track,
        "typo_rate": args.typo_rate,
        "num_shards": n_buckets,
        "total_samples": total_written,
        "sources": dict(source_counter),
        "elapsed_sec": round(time.time() - t0, 1),
    }
    with open(manifest_p, "w", encoding="utf-8") as f:
        json.dump(manifest, f, ensure_ascii=False, indent=2)
    print(f"[BUILD DONE] {json.dumps(manifest, ensure_ascii=False, indent=2)}", flush=True)


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--mode", choices=["eval_only", "build_variant"], required=True)
    ap.add_argument("--track", choices=["4scheme", "chiboard"], default="4scheme")
    ap.add_argument("--typo_rate", type=float, default=0.05)
    ap.add_argument("--work_dir", default="/content/work")
    ap.add_argument("--init_model_dir", default="/content/work/v3_init_model")
    ap.add_argument("--eval_dir", default="/content/work/v3_eval")
    ap.add_argument("--shards_dir", default="/content/work/v3_shards")
    ap.add_argument("--tg_path", default="/content/work/v3_raw/tg_corpus.jsonl.gz")
    ap.add_argument("--lex_path", default="/content/work/v3_raw/domain_lexicon_v4.tsv.gz")
    ap.add_argument("--overall_eval_path", default="/content/work/v3_raw/overall_multi_corpus_eval.jsonl")
    ap.add_argument("--v1_shards_dir", default="/content/work/v1_shards")
    ap.add_argument("--p3_shards_dir", default="/content/work/p3_shards")
    ap.add_argument("--v1_tok_dir", default="/content/work/v1_tok")
    ap.add_argument("--rclone_root", default="gdrive:pinyin_llm")
    ap.add_argument("--num_shards", type=int, default=40)
    ap.add_argument("--scale", type=float, default=1.0, help="Proportional sample scale across all 5 pillars")
    ap.add_argument("--max_len", type=int, default=320)
    ap.add_argument("--workers", type=int, default=max(2, min(6, (os.cpu_count() or 4) - 1)))
    ap.add_argument("--seed", type=int, default=202612)
    ap.add_argument("--force_rebuild", action="store_true")
    args = ap.parse_args()

    # Pull required raw files via rclone if missing locally
    rclone_pull("v3_raw/tg_corpus.jsonl.gz", args.tg_path, args.rclone_root)
    rclone_pull("v3_raw/domain_lexicon_v4.tsv.gz", args.lex_path, args.rclone_root)
    rclone_pull("v3_raw/overall_multi_corpus_eval.jsonl", args.overall_eval_path, args.rclone_root)

    if args.mode == "eval_only":
        build_eval_suite(
            args.eval_dir,
            args.tg_path,
            args.lex_path,
            args.overall_eval_path,
            args.rclone_root,
            seed=args.seed,
        )
        return

    rclone_pull("v3_eval", args.eval_dir, args.rclone_root, is_dir=True)
    if not os.path.isfile(os.path.join(args.init_model_dir, "model.safetensors")):
        subprocess.run([sys.executable, os.path.join(SCRIPT_DIR, "01_init_v3_model.py"), "--out_dir", args.init_model_dir, "--rclone_remote", ""], check=True)

    # Pull v1 tokenizer (only small json/tokenizer files, exclude model.safetensors!)
    if not os.path.isdir(args.v1_tok_dir):
        os.makedirs(args.v1_tok_dir, exist_ok=True)
        subprocess.run(
            [
                "rclone", "copy", f"{args.rclone_root.rstrip('/')}/final_model_v2_acg", args.v1_tok_dir,
                "--exclude", "*.safetensors*", "--exclude", "*.bin", "--exclude", "*.pt", "--retries=5",
            ],
            check=False,
        )
    v1_stride = 4 if args.scale < 0.5 else 2
    if not os.path.isdir(args.v1_shards_dir) or len(glob.glob(os.path.join(args.v1_shards_dir, "*.parquet"))) < 8:
        os.makedirs(args.v1_shards_dir, exist_ok=True)
        includes = []
        for idx in range(0, 60, v1_stride):
            includes.extend(["--include", f"shard_{idx:04d}.parquet"])
        subprocess.run(
            ["rclone", "copy", f"{args.rclone_root.rstrip('/')}/dataset_shards", args.v1_shards_dir, "--transfers=6", *includes],
            check=False,
        )
    rclone_pull("phase3_shards", args.p3_shards_dir, args.rclone_root, is_dir=True)

    build_variant_shards(args)


if __name__ == "__main__":
    main()
