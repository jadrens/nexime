"""Build Qwen3-0.6B-Pinyin v2 training shards and multi-slice zero-leakage eval sets.

Combines:
  1. Existing v1/v3 corpus shards from Google Drive:
     - /content/drive/MyDrive/pinyin_llm/dataset_shards/ (60 shards: Wiki, LCCC, Zhihu,
       Bili, Rednote, Tieba, Weibo, Douban, Tech forums)
     - /content/drive/MyDrive/pinyin_llm/phase3_shards/ (11 shards: Moegirl context & proper nouns)
     Decoded cleanly back to (ctx, target) and re-encoded into v2 4-scheme format
     with 3% per-keystroke scheme-specific typo augmentation.
  2. Upweighted Lexicon / Dictionary & Proper-Noun Training (from pinyin_lexicon.pkl):
     - zhwiki, moegirl, thuocl, web_slang (weight=2.8), rime_ice (weight=2.2)
     - Covers both direct zero-context proper nouns (e.g. 黎曼猜想) and domain-prompted context
     - All 4 schemes with 3% scheme-specific error rate.
  3. Chinese Idioms (成语) — weight=2.6:
     - chinese-xinhua idiom.json (~30.8k canonical idioms + example/derivation sentences)
       + 4-char idioms mined from lexicon as supplement
     - Both standalone and context-conditioned idiom typing across all 4 schemes @ 3% error rate.
  4. Popular Classical Poetry (热门古诗) — weight=2.6:
     - chinese-poetry (唐诗三百首, 宋词三百首, 经典名句, 全唐诗精选, 诗经, 楚辞)
     - Previous-line context (<|ctx|>床前明月光，<|scheme:...><|py|>...<|out|>疑是地上霜)
       + standalone famous lines across all 4 schemes @ 3% error rate.
  5. Chinese Tech Forum Corpus (技术论坛中文语料) — weight=1.8:
     - HuggingFace open Chinese tech/dev/QA corpora (COIG-CQIA segmentfault/zhihu/ruozhiba,
       Belle/Chinese-tech/dev discussions) + boosted tech community slices from v1
     - All 4 schemes @ 3% error rate.

Strict zero-leakage holdout:
  - Target normalization hash (`sha256`) reserves eval targets BEFORE any training shard
    is written, guaranteeing zero overlap between `v2_eval/*.jsonl` and `v2_dataset_shards/`.

Supports two-stage resumable build:
  --stage fast : builds full v2_eval/* + first batch of balanced shards (fast start for GPU)
  --stage rest : builds remaining balanced shards + writes MANIFEST_V2_DONE.json
  --stage all  : runs both in one pass
"""

from __future__ import annotations

import argparse
import glob
import hashlib
import json
import os
import pickle
import random
import re
import shutil
import sys
import time
import urllib.request
from collections import Counter
from concurrent.futures import ProcessPoolExecutor, as_completed
from pathlib import Path
from typing import Any

import pyarrow as pa
import pyarrow.parquet as pq
from transformers import AutoTokenizer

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

DRIVE_ROOT = "/content/drive/MyDrive/pinyin_llm"
V1_DATASET_SHARDS_DIR = f"{DRIVE_ROOT}/dataset_shards"
V1_PHASE3_SHARDS_DIR = f"{DRIVE_ROOT}/phase3_shards"
V1_TOKENIZER_CANDIDATES = [
    f"{DRIVE_ROOT}/final_model_v2_acg",
    f"{DRIVE_ROOT}/final_model",
    f"{DRIVE_ROOT}/init_model",
]
LEXICON_PKL_PATH = f"{DRIVE_ROOT}/lexicon/pinyin_lexicon.pkl"

V2_INIT_LOCAL = "/content/work/v2_init_model"
V2_INIT_DRIVE = f"{DRIVE_ROOT}/v2_init_model"

LOCAL_SHARDS_DIR = "/content/work/v2_dataset_shards"
DRIVE_SHARDS_DIR = f"{DRIVE_ROOT}/v2_dataset_shards"
LOCAL_EVAL_DIR = "/content/work/v2_eval"
DRIVE_EVAL_DIR = f"{DRIVE_ROOT}/v2_eval"
CACHE_DIR = "/content/work/v2_raw_cache"

# Balanced 4-scheme sampling distribution (sums to 1.0)
SCHEME_WEIGHTS: tuple[tuple[str, float], ...] = (
    ("quanpin", 0.28),
    ("xiaohe", 0.24),
    ("ziranma", 0.24),
    ("microsoft", 0.24),
)

# Per-source loss weights (honored by 03_train_v2.py weighted CE)
SOURCE_LOSS_WEIGHT: dict[str, float] = {
    "v1_base": 1.0,
    "v1_phase3": 1.6,
    "lexicon_proper": 2.8,   # zhwiki / moegirl / thuocl / web_slang
    "lexicon_rime": 2.2,     # rime_ice common dictionary words
    "idiom": 2.6,            # 成语
    "poetry": 2.6,           # 热门古诗
    "tech_forum": 1.8,       # 技术论坛中文语料
}

CJK_RE = re.compile(r"[\u4e00-\u9fff]")
CLEAN_TEXT_RE = re.compile(r"[^\u4e00-\u9fffA-Za-z0-9，。！？、；：（）《》“”‘’—…·\-_./+#@ ]+")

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

# Worker process globals (initialized once per worker)
_W_V2_TOK = None
_W_V1_TOK = None
_W_META = None
_W_SYL_SET = None
_W_V1_IDS: dict[str, int] = {}
_W_HOLDOUT_SET: set[str] = set()


def parse_args() -> argparse.Namespace:
    p = argparse.ArgumentParser()
    p.add_argument("--stage", choices=["fast", "rest", "all"], default="all")
    p.add_argument("--workers", type=int, default=max(2, min(8, (os.cpu_count() or 4) - 1)))
    p.add_argument("--shard_size", type=int, default=200000)
    p.add_argument("--typo_rate", type=float, default=0.03)
    p.add_argument("--max_len", type=int, default=256)
    p.add_argument("--seed", type=int, default=2026)
    p.add_argument("--lexicon_samples", type=int, default=1200000)
    p.add_argument("--idiom_samples", type=int, default=350000)
    p.add_argument("--poetry_samples", type=int, default=350000)
    p.add_argument("--tech_samples", type=int, default=600000)
    p.add_argument("--fast_v1_shards", type=int, default=8)
    p.add_argument("--max_v1_shards", type=int, default=60)
    return p.parse_args()


def norm_key(text: str) -> str:
    return re.sub(r"\s+", "", text.strip().lower())


def target_hash(text: str) -> str:
    return hashlib.sha256(norm_key(text).encode("utf-8")).hexdigest()[:16]


def pick_scheme(rng: random.Random) -> str:
    r = rng.random()
    acc = 0.0
    for sc, w in SCHEME_WEIGHTS:
        acc += w
        if r < acc:
            return sc
    return SCHEME_WEIGHTS[-1][0]


def fetch_url_cached(url: str, dest: Path, timeout: int = 45) -> bool:
    if dest.exists() and dest.stat().st_size > 100:
        return True
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_suffix(dest.suffix + ".tmp")
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "NexIME-v2-Builder/1.0"})
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            data = resp.read()
        tmp.write_bytes(data)
        os.replace(tmp, dest)
        return True
    except Exception as exc:
        print(f"[WARN] Download failed for {url}: {exc}", flush=True)
        if tmp.exists():
            tmp.unlink()
        return False


# ---------------------------------------------------------------------------
# 1. Load Lexicon / Proper Nouns from Drive pinyin_lexicon.pkl
# ---------------------------------------------------------------------------
def load_lexicon_entries() -> list[tuple[str, str, float]]:
    """Return list of (word, src, boost) from pinyin_lexicon.pkl."""
    if not os.path.exists(LEXICON_PKL_PATH):
        print(f"[WARN] Lexicon not found at {LEXICON_PKL_PATH}", flush=True)
        return []
    t0 = time.time()
    print(f"[LEXICON] Loading {LEXICON_PKL_PATH}...", flush=True)
    with open(LEXICON_PKL_PATH, "rb") as f:
        lex = pickle.load(f)

    entries: dict[str, tuple[str, float]] = {}
    # Inspect structure flexibly (dict with exact_map / exact_entries / etc.)
    exact_map = None
    if isinstance(lex, dict):
        for k in ("exact", "exact_map", "exact_entries", "py_to_words"):
            if k in lex and isinstance(lex[k], dict):
                exact_map = lex[k]
                break
        if exact_map is None:
            # Maybe lex itself maps py -> list
            sample_v = next(iter(lex.values()), None)
            if isinstance(sample_v, (list, tuple)):
                exact_map = lex
    elif hasattr(lex, "exact"):
        exact_map = lex.exact

    if exact_map is None:
        print(f"[WARN] Unknown lexicon pickle structure: {type(lex)} keys={list(lex.keys())[:10] if isinstance(lex, dict) else 'N/A'}", flush=True)
        return []

    for _, items in exact_map.items():
        if not isinstance(items, (list, tuple)):
            continue
        for it in items:
            word = None
            src = "rime_ice"
            boost = 1.0
            if isinstance(it, dict):
                word = it.get("word") or it.get("w")
                src = str(it.get("src") or it.get("source") or "rime_ice")
                boost = float(it.get("boost") or it.get("score") or 1.0)
            elif isinstance(it, (list, tuple)) and len(it) >= 1:
                word = str(it[0])
                if len(it) >= 2 and isinstance(it[1], (int, float)):
                    boost = float(it[1])
                if len(it) >= 3 and isinstance(it[2], str):
                    src = it[2]
                elif len(it) >= 4 and isinstance(it[3], str):
                    src = it[3]
            if not word or not (2 <= len(word) <= 14):
                continue
            if not CJK_RE.search(word):
                continue
            # Keep highest-priority entry per word (prefer proper-noun sources)
            prev = entries.get(word)
            if prev is None or (prev[0] == "rime_ice" and src != "rime_ice") or boost > prev[1]:
                entries[word] = (src, boost)

    result = [(w, s, b) for w, (s, b) in entries.items()]
    src_counts = Counter(s for _, s, _ in result)
    print(f"[LEXICON] Extracted {len(result):,} unique words in {time.time()-t0:.1f}s: {dict(src_counts)}", flush=True)
    return result


# ---------------------------------------------------------------------------
# 2. Load Chinese Idioms (成语)
# ---------------------------------------------------------------------------
def load_idiom_records(lexicon_entries: list[tuple[str, str, float]]) -> list[tuple[str, str]]:
    """Return list of (ctx, idiom_or_sentence) pairs for Chinese idioms."""
    cache = Path(CACHE_DIR) / "idioms"
    idiom_json = cache / "idiom.json"
    urls = [
        "https://raw.githubusercontent.com/pwxcoo/chinese-xinhua/master/data/idiom.json",
        "https://cdn.jsdelivr.net/gh/pwxcoo/chinese-xinhua@master/data/idiom.json",
    ]
    downloaded = False
    for u in urls:
        if fetch_url_cached(u, idiom_json):
            downloaded = True
            break

    pairs: list[tuple[str, str]] = []
    seen_idioms: set[str] = set()

    if downloaded:
        try:
            data = json.loads(idiom_json.read_text(encoding="utf-8"))
            for row in data:
                word = str(row.get("word", "")).strip()
                if not word or not (4 <= len(word) <= 8) or not all("\u4e00" <= c <= "\u9fff" for c in word):
                    continue
                seen_idioms.add(word)
                # Direct idiom typing
                pairs.append(("", word))
                # Context-conditioned typing from example / explanation
                example = str(row.get("example", "")).strip()
                if example and word in example and example != "无":
                    idx = example.find(word)
                    ctx = example[max(0, idx - 32) : idx].strip()
                    if len(ctx) >= 2:
                        pairs.append((ctx, word))
                expl = str(row.get("explanation", "")).strip()
                if expl and 4 <= len(expl) <= 40 and word not in expl:
                    pairs.append((expl[:24], word))
            print(f"[IDIOMS] Loaded {len(seen_idioms):,} idioms ({len(pairs):,} ctx+direct pairs) from chinese-xinhua", flush=True)
        except Exception as exc:
            print(f"[WARN] Failed parsing idiom.json: {exc}", flush=True)

    # Supplement from HuggingFace seeyounexttime/chinese-idioms if available
    try:
        from datasets import load_dataset
        ds_id = load_dataset("seeyounexttime/chinese-idioms", split="train", streaming=True)
        added_hf = 0
        for row in ds_id:
            word = str(row.get("word") or row.get("idiom") or "").strip()
            if not word or not (4 <= len(word) <= 8) or not all("\u4e00" <= c <= "\u9fff" for c in word):
                continue
            if word not in seen_idioms:
                seen_idioms.add(word)
                pairs.append(("", word))
                added_hf += 1
            ex = str(row.get("example") or "").strip()
            if ex and word in ex:
                idx = ex.find(word)
                ctx = ex[max(0, idx - 32) : idx].strip()
                if len(ctx) >= 2:
                    pairs.append((ctx, word))
        print(f"[IDIOMS] HuggingFace seeyounexttime/chinese-idioms: +{added_hf:,} new idioms", flush=True)
    except Exception as exc:
        print(f"[INFO] Optional HF idioms skipped: {exc}", flush=True)

    # Supplement with 4-char CJK idioms from lexicon if needed
    added_lex = 0
    for word, src, _ in lexicon_entries:
        if len(word) == 4 and all("\u4e00" <= c <= "\u9fff" for c in word) and word not in seen_idioms:
            if src in ("rime_ice", "thuocl"):
                seen_idioms.add(word)
                pairs.append(("", word))
                added_lex += 1
                if added_lex >= 25000:
                    break
    print(f"[IDIOMS] Total idiom base records (incl. {added_lex:,} lexicon 4-char): {len(pairs):,}", flush=True)
    return pairs


# ---------------------------------------------------------------------------
# 3. Load Popular Classical Poetry (热门古诗)
# ---------------------------------------------------------------------------
def _extract_poem_pairs(title: str, author: str, paragraphs: list[str]) -> list[tuple[str, str]]:
    out: list[tuple[str, str]] = []
    clauses: list[str] = []
    for para in paragraphs:
        if not isinstance(para, str):
            continue
        # Split on Chinese sentence/clause punctuation while keeping natural poetic units
        parts = re.split(r"[，。！？；、\s]+", para.strip())
        for pt in parts:
            pt = pt.strip()
            if 4 <= len(pt) <= 16 and all("\u4e00" <= c <= "\u9fff" for c in pt):
                clauses.append(pt)
    if not clauses:
        return out

    header = f"{author}《{title}》" if author and title else (title or "")
    for i, line in enumerate(clauses):
        # Standalone popular line
        out.append(("", line))
        # Title/author context for opening line
        if i == 0 and header:
            out.append((header, line))
        # Previous line as context (classic couplet continuation!)
        if i > 0:
            prev = clauses[i - 1]
            out.append((prev + "，", line))
            if i >= 2:
                out.append((clauses[i - 2] + "，" + prev + "，", line))
        # Full couplet (2 consecutive clauses typed together)
        if i % 2 == 0 and i + 1 < len(clauses) and len(line) + len(clauses[i + 1]) <= 16:
            out.append(("", line + clauses[i + 1]))
    return out


def load_poetry_records() -> list[tuple[str, str]]:
    """Download Tang 300, Song Ci 300, Shijing, Chuci, and Tang/Song highlights from chinese-poetry."""
    cache = Path(CACHE_DIR) / "poetry"
    sources = [
        ("tang300.json", [
            "https://raw.githubusercontent.com/chinese-poetry/chinese-poetry/master/%E5%85%A8%E5%94%90%E8%AF%97/%E5%94%90%E8%AF%97%E4%B8%89%E7%99%BE%E9%A6%96.json",
            "https://cdn.jsdelivr.net/gh/chinese-poetry/chinese-poetry@master/%E5%85%A8%E5%94%90%E8%AF%97/%E5%94%90%E8%AF%97%E4%B8%89%E7%99%BE%E9%A6%96.json",
        ], 8),  # repeat priority weight for popular Tang 300
        ("songci300.json", [
            "https://raw.githubusercontent.com/chinese-poetry/chinese-poetry/master/%E5%AE%8B%E8%AF%8D/%E5%AE%8B%E8%AF%8D%E4%B8%89%E7%99%BE%E9%A6%96.json",
            "https://cdn.jsdelivr.net/gh/chinese-poetry/chinese-poetry@master/%E5%AE%8B%E8%AF%8D/%E5%AE%8B%E8%AF%8D%E4%B8%89%E7%99%BE%E9%A6%96.json",
        ], 6),
        ("shijing.json", [
            "https://raw.githubusercontent.com/chinese-poetry/chinese-poetry/master/%E8%AF%97%E7%BB%8F/shijing.json",
            "https://cdn.jsdelivr.net/gh/chinese-poetry/chinese-poetry@master/%E8%AF%97%E7%BB%8F/shijing.json",
        ], 3),
        ("chuci.json", [
            "https://raw.githubusercontent.com/chinese-poetry/chinese-poetry/master/%E6%A5%9A%E8%BE%9E/chuci.json",
            "https://cdn.jsdelivr.net/gh/chinese-poetry/chinese-poetry@master/%E6%A5%9A%E8%BE%9E/chuci.json",
        ], 2),
        ("tang_0.json", [
            "https://raw.githubusercontent.com/chinese-poetry/chinese-poetry/master/%E5%85%A8%E5%94%90%E8%AF%97/poet.tang.0.json",
            "https://cdn.jsdelivr.net/gh/chinese-poetry/chinese-poetry@master/%E5%85%A8%E5%94%90%E8%AF%97/poet.tang.0.json",
        ], 1),
        ("tang_1000.json", [
            "https://raw.githubusercontent.com/chinese-poetry/chinese-poetry/master/%E5%85%A8%E5%94%90%E8%AF%97/poet.tang.1000.json",
            "https://cdn.jsdelivr.net/gh/chinese-poetry/chinese-poetry@master/%E5%85%A8%E5%94%90%E8%AF%97/poet.tang.1000.json",
        ], 1),
        ("song_0.json", [
            "https://raw.githubusercontent.com/chinese-poetry/chinese-poetry/master/%E5%85%A8%E5%94%90%E8%AF%97/poet.song.0.json",
            "https://cdn.jsdelivr.net/gh/chinese-poetry/chinese-poetry@master/%E5%85%A8%E5%94%90%E8%AF%97/poet.song.0.json",
        ], 1),
        ("ci_song_0.json", [
            "https://raw.githubusercontent.com/chinese-poetry/chinese-poetry/master/%E5%AE%8B%E8%AF%8D/ci.song.0.json",
            "https://cdn.jsdelivr.net/gh/chinese-poetry/chinese-poetry@master/%E5%AE%8B%E8%AF%8D/ci.song.0.json",
        ], 1),
        ("nalan.json", [
            "https://raw.githubusercontent.com/chinese-poetry/chinese-poetry/master/%E7%BA%B3%E5%85%B0%E6%80%A7%E5%BE%B7/nalanshici.json",
            "https://cdn.jsdelivr.net/gh/chinese-poetry/chinese-poetry@master/%E7%BA%B3%E5%85%B0%E6%80%A7%E5%BE%B7/nalanshici.json",
        ], 2),
        ("caocao.json", [
            "https://raw.githubusercontent.com/chinese-poetry/chinese-poetry/master/%E6%9B%B9%E6%93%8D%E8%AF%97%E9%9B%86/caocao.json",
            "https://cdn.jsdelivr.net/gh/chinese-poetry/chinese-poetry@master/%E6%9B%B9%E6%93%8D%E8%AF%97%E9%9B%86/caocao.json",
        ], 3),
    ]

    # Try converting traditional Chinese to simplified if opencc is available
    t2s = None
    try:
        from opencc import OpenCC
        t2s = OpenCC("t2s")
    except Exception:
        pass

    def to_simp(s: str) -> str:
        return t2s.convert(s) if t2s is not None else s

    pairs: list[tuple[str, str]] = []
    for fname, urls, repeat_w in sources:
        dest = cache / fname
        ok = False
        for u in urls:
            if fetch_url_cached(u, dest):
                ok = True
                break
        if not ok:
            continue
        try:
            data = json.loads(dest.read_text(encoding="utf-8"))
            file_pairs: list[tuple[str, str]] = []
            for row in data:
                title = to_simp(str(row.get("title") or row.get("rhythmic") or ""))
                author = to_simp(str(row.get("author") or ""))
                paras = row.get("paragraphs") or row.get("content") or []
                if isinstance(paras, str):
                    paras = [paras]
                paras = [to_simp(str(p)) for p in paras]
                file_pairs.extend(_extract_poem_pairs(title, author, paras))
            for _ in range(repeat_w):
                pairs.extend(file_pairs)
            print(f"[POETRY] {fname}: {len(file_pairs):,} pairs x{repeat_w}", flush=True)
        except Exception as exc:
            print(f"[WARN] Failed parsing {fname}: {exc}", flush=True)

    # Try HuggingFace Chinese classical poetry datasets (ZoneTwelve / Lifan-Z / larryvrh)
    from datasets import load_dataset
    for hf_repo in ("ZoneTwelve/chinese-poetry", "Lifan-Z/Chinese-poetries-txt", "larryvrh/Chinese-Poems"):
        try:
            ds = load_dataset(hf_repo, split="train", streaming=True)
            hf_pairs: list[tuple[str, str]] = []
            for idx, row in enumerate(ds):
                if idx >= 12000:
                    break
                title = to_simp(str(row.get("title") or row.get("name") or ""))
                author = to_simp(str(row.get("author") or ""))
                content = row.get("paragraphs") or row.get("content") or row.get("text") or ""
                if isinstance(content, list):
                    paras = [to_simp(str(x)) for x in content]
                else:
                    paras = [to_simp(x) for x in str(content).split("\n")]
                hf_pairs.extend(_extract_poem_pairs(title, author, paras))
            if hf_pairs:
                pairs.extend(hf_pairs)
                print(f"[POETRY] HuggingFace {hf_repo}: +{len(hf_pairs):,} pairs", flush=True)
                if len(pairs) >= 400000:
                    break
        except Exception as exc:
            print(f"[INFO] Optional HF poetry {hf_repo} skipped: {exc}", flush=True)

    print(f"[POETRY] Total weighted poetry records: {len(pairs):,}", flush=True)
    return pairs


# ---------------------------------------------------------------------------
# 4. Load Chinese Tech Forum Corpus (技术论坛中文语料)
# ---------------------------------------------------------------------------
def _slice_chinese_utterances(text: str, rng: random.Random) -> list[tuple[str, str]]:
    """Slice a tech forum post/article/answer into realistic IME (ctx, target) typing segments."""
    text = re.sub(r"```[\s\S]*?```", " ", text)  # strip fenced code blocks
    text = re.sub(r"`[^`]{1,40}`", lambda m: m.group(0)[1:-1], text)
    text = re.sub(r"https?://\S+", " ", text)
    text = re.sub(r"\s+", " ", text).strip()
    if len(CJK_RE.findall(text)) < 6:
        return []

    # Split into sentences first, then clauses (do NOT discard long sentences before comma-splitting!)
    segs = [s.strip() for s in re.split(r"[。！？\n]+", text) if s.strip()]
    out: list[tuple[str, str]] = []
    ctx_buf = ""
    for seg in segs:
        seg = re.sub(r"[*#<>|\[\]{}]", "", seg).strip()
        if len(CJK_RE.findall(seg)) < 3:
            continue
        sub_clauses = [c.strip() for c in re.split(r"[，,；;：:、]", seg) if c.strip()]
        local_ctx = ctx_buf[-40:]
        for sc in sub_clauses:
            sc_cjk = len(CJK_RE.findall(sc))
            if 3 <= len(sc) <= 22 and sc_cjk >= 2 and sc_cjk / max(1, len(sc)) >= 0.45:
                out.append((local_ctx, sc))
                if rng.random() < 0.30:
                    out.append(("", sc))
            elif len(sc) > 22 and sc_cjk >= 8:
                # Extract 1 natural sub-window from longer continuous clauses
                chunk = sc[:18].strip()
                if len(CJK_RE.findall(chunk)) >= 4:
                    out.append((local_ctx, chunk))
            local_ctx = (local_ctx + "，" + sc)[-40:]
        ctx_buf = (ctx_buf + "。" + seg)[-60:]
    return out


def _load_v2ex_direct(cap: int, rng: random.Random) -> list[tuple[str, str]]:
    """Download raw V2EX .jsonl.gz directly from Dialogue-Model-Research-Group/v2ex via hf_hub_download."""
    import gzip
    from huggingface_hub import hf_hub_download

    records: list[tuple[str, str]] = []
    files = ["v2ex_topic.jsonl.gz", "v2ex_conversation.jsonl.gz", "v2ex_replies.jsonl.gz"]
    for fname in files:
        if len(records) >= cap:
            break
        try:
            local_f = hf_hub_download(
                repo_id="Dialogue-Model-Research-Group/v2ex",
                filename=fname,
                repo_type="dataset",
                local_dir=str(Path(CACHE_DIR) / "v2ex"),
            )
            added = 0
            with gzip.open(local_f, "rt", encoding="utf-8", errors="ignore") as f:
                for line_i, line in enumerate(f):
                    if line_i > 120000 or len(records) >= cap:
                        break
                    line = line.strip()
                    if not line:
                        continue
                    try:
                        obj = json.loads(line)
                    except Exception:
                        continue
                    texts: list[str] = []
                    if isinstance(obj, dict):
                        for k in ("title", "content", "reply", "context", "response", "text"):
                            v = obj.get(k)
                            if isinstance(v, str) and v.strip():
                                texts.append(v)
                            elif isinstance(v, list):
                                for x in v:
                                    if isinstance(x, str) and x.strip():
                                        texts.append(x)
                                    elif isinstance(x, dict):
                                        for mk in ("content", "text", "reply"):
                                            if isinstance(x.get(mk), str):
                                                texts.append(x[mk])
                        conv = obj.get("conversation") or obj.get("utterances")
                        if isinstance(conv, list):
                            for x in conv:
                                if isinstance(x, str):
                                    texts.append(x)
                                elif isinstance(x, dict) and isinstance(x.get("content"), str):
                                    texts.append(x["content"])
                    for t in texts:
                        for pair in _slice_chinese_utterances(t, rng):
                            records.append(pair)
                            added += 1
                            if len(records) >= cap:
                                break
                        if len(records) >= cap:
                            break
            print(f"[TECH] V2EX {fname}: +{added:,} pairs (total_v2ex={len(records):,})", flush=True)
        except Exception as exc:
            print(f"[WARN] V2EX {fname} failed: {exc}", flush=True)
    return records


def load_tech_forum_records(target_count: int, seed: int) -> list[tuple[str, str]]:
    """Load Chinese developer/tech forum & top-tier curated Chinese web corpora."""
    from datasets import load_dataset

    rng = random.Random(seed + 77)
    records: list[tuple[str, str]] = []

    # 1. Direct V2EX Chinese tech forum corpus (up to 250k pairs!)
    v2ex_cap = min(250000, target_count)
    records.extend(_load_v2ex_direct(v2ex_cap, rng))

    # 2. Top-tier public HF tech / community / Chinese-Fineweb-Edu datasets
    hf_specs = [
        ("m-a-p/COIG-CQIA", "segmentfault", "train", ["instruction", "output"], False, 60000),
        ("m-a-p/COIG-CQIA", "zhihu", "train", ["instruction", "output"], True, 80000),
        ("m-a-p/COIG-CQIA", "xhs", "train", ["instruction", "output"], False, 40000),
        ("m-a-p/COIG-CQIA", "douban", "train", ["instruction", "output"], True, 40000),
        ("m-a-p/COIG-CQIA", "ruozhiba", "train", ["instruction", "output"], False, 20000),
        # High-quality Chinese FineWeb-Edu (tech/science/computer filtered + general edu)
        ("opencsg/chinese-fineweb-edu", None, "train", ["text"], True, 150000),
        ("Mxode/Chinese-Instruct", None, "train", ["prompt", "response"], True, 80000),
        ("shibing624/alpaca-zh", None, "train", ["instruction", "output"], True, 60000),
    ]

    TECH_KEYWORDS = (
        "代码", "接口", "服务器", "数据库", "部署", "内核", "编译", "线程", "内存",
        "网络", "端口", "镜像", "容器", "报错", "日志", "性能", "优化", "算法",
        "框架", "前端", "后端", "缓存", "代理", "域名", "证书", "架构", "版本",
        "开源", "仓库", "显卡", "驱动", "系统", "配置", "脚本", "命令", "函数",
        "模型", "量化", "推理", "训练", "协议", "加密", "并发", "异步", "索引",
        "Linux", "Docker", "Python", "Rust", "Git", "SQL", "HTTP", "SSH", "GPU", "API",
    )

    for repo, cfg, split, cols, require_kw, per_repo_cap in hf_specs:
        if len(records) >= target_count:
            break
        try:
            print(f"[TECH] Streaming {repo} (config={cfg})...", flush=True)
            ds = (
                load_dataset(repo, cfg, split=split, streaming=True)
                if cfg
                else load_dataset(repo, split=split, streaming=True)
            )
            added = 0
            scanned = 0
            max_scan = 80000
            for row in ds:
                scanned += 1
                if scanned > max_scan or added >= per_repo_cap or len(records) >= target_count:
                    break
                texts: list[str] = []
                for c in cols:
                    v = row.get(c)
                    if isinstance(v, str) and v.strip():
                        texts.append(v)
                    elif isinstance(v, list):
                        for msg in v:
                            if isinstance(msg, str) and msg.strip():
                                texts.append(msg)
                            elif isinstance(msg, dict):
                                for mk in ("value", "content", "text", "reply"):
                                    if isinstance(msg.get(mk), str):
                                        texts.append(msg[mk])
                full_t = "\n".join(texts)
                if not full_t:
                    continue
                if require_kw and not any(kw in full_t for kw in TECH_KEYWORDS):
                    continue
                for pair in _slice_chinese_utterances(full_t, rng):
                    records.append(pair)
                    added += 1
                    if added >= per_repo_cap or len(records) >= target_count:
                        break
            print(f"[TECH] {repo}/{cfg}: scanned={scanned:,}, added={added:,} (total={len(records):,})", flush=True)
        except Exception as exc:
            print(f"[WARN] HF tech dataset {repo}/{cfg} unavailable: {exc}", flush=True)

    return records


# ---------------------------------------------------------------------------
# Worker helpers for parallel encoding & v1 shard conversion
# ---------------------------------------------------------------------------
def _init_worker(v2_model_dir: str, v1_tok_dir: str | None, holdout_list: list[str]) -> None:
    global _W_V2_TOK, _W_V1_TOK, _W_META, _W_SYL_SET, _W_V1_IDS, _W_HOLDOUT_SET
    load_pinyin_dicts()
    _W_SYL_SET, _, _ = get_pinyin_vocab()
    _W_V2_TOK = AutoTokenizer.from_pretrained(v2_model_dir)
    with open(os.path.join(v2_model_dir, "init_meta.json"), "r", encoding="utf-8") as f:
        _W_META = json.load(f)
    _W_HOLDOUT_SET = set(holdout_list)
    if v1_tok_dir and os.path.isdir(v1_tok_dir):
        _W_V1_TOK = AutoTokenizer.from_pretrained(v1_tok_dir)
        _W_V1_IDS = {
            "ctx": _W_V1_TOK.convert_tokens_to_ids("<|ctx|>"),
            "py": _W_V1_TOK.convert_tokens_to_ids("<|py|>"),
            "out": _W_V1_TOK.convert_tokens_to_ids("<|out|>"),
            "eos": _W_V1_TOK.convert_tokens_to_ids("<|endoftext|>"),
        }


def _encode_text_records_chunk(
    chunk: list[tuple[str, str, float, str]],
    typo_rate: float,
    max_len: int,
    seed: int,
    allow_shorthand_sources: tuple[str, ...] = ("v1_base", "v1_phase3", "tech_forum"),
) -> list[tuple[list[int], int, int, float, str, str]]:
    rng = random.Random(seed)
    out_rows: list[tuple[list[int], int, int, float, str, str]] = []
    for ctx, target, weight, source in chunk:
        if not target or target_hash(target) in _W_HOLDOUT_SET:
            continue
        items = text_to_pinyin_items(target)
        if not items:
            continue
        scheme = pick_scheme(rng)
        allow_short = source in allow_shorthand_sources
        py_str, _, _ = simulate_scheme_input(
            items, scheme, rng, typo_rate=typo_rate, allow_shorthand=allow_short
        )
        enc = encode_v2_sample(
            ctx, py_str, target, scheme, _W_V2_TOK, _W_META, _W_SYL_SET, max_len=max_len
        )
        if enc is not None:
            ids, out_start = enc
            out_rows.append((ids, out_start, len(ids), float(weight), source, scheme))
    return out_rows


def _convert_v1_shard_worker(
    shard_path: str,
    default_source: str,
    default_weight: float,
    typo_rate: float,
    max_len: int,
    seed: int,
) -> list[tuple[list[int], int, int, float, str, str]]:
    rng = random.Random(seed)
    schema_names = set(pq.read_schema(shard_path).names)
    cols = ["input_ids", "out_start"]
    wt_col_name = "loss_weight" if "loss_weight" in schema_names else ("weight" if "weight" in schema_names else None)
    has_src = "source" in schema_names
    if wt_col_name:
        cols.append(wt_col_name)
    if has_src:
        cols.append("source")

    table = pq.read_table(shard_path, columns=cols)
    ids_col = table["input_ids"].to_pylist()
    out_col = table["out_start"].to_pylist()
    wt_col = table[wt_col_name].to_pylist() if wt_col_name else None
    src_col = table["source"].to_pylist() if has_src else None

    ctx_tid = _W_V1_IDS["ctx"]
    py_tid = _W_V1_IDS["py"]
    eos_tid = _W_V1_IDS["eos"]

    out_rows: list[tuple[list[int], int, int, float, str, str]] = []
    for i, seq in enumerate(ids_col):
        out_start = int(out_col[i])
        # Extract ctx_ids between <|ctx|> and <|py|>
        try:
            py_pos = seq.index(py_tid)
        except ValueError:
            continue
        ctx_start = 1 if (seq and seq[0] == ctx_tid) else 0
        ctx_ids = seq[ctx_start:py_pos]

        # Extract target_ids from out_start up to <|endoftext|>
        tgt_ids = seq[out_start:]
        if tgt_ids and tgt_ids[-1] == eos_tid:
            tgt_ids = tgt_ids[:-1]
        if not tgt_ids:
            continue

        target = _W_V1_TOK.decode(tgt_ids, skip_special_tokens=True).strip()
        if not target or target_hash(target) in _W_HOLDOUT_SET:
            continue
        ctx = _W_V1_TOK.decode(ctx_ids, skip_special_tokens=True) if ctx_ids else ""

        src = str(src_col[i]) if src_col is not None else default_source
        wt = float(wt_col[i]) if wt_col is not None else default_weight
        # Boost tech forum samples found inside v1 community shards
        if "tech" in src.lower() or "v2ex" in src.lower() or "linux" in src.lower():
            wt = max(wt, SOURCE_LOSS_WEIGHT["tech_forum"])
            src = "tech_forum"
        else:
            src = default_source

        items = text_to_pinyin_items(target)
        if not items:
            continue
        scheme = pick_scheme(rng)
        py_str, _, _ = simulate_scheme_input(
            items, scheme, rng, typo_rate=typo_rate, allow_shorthand=True
        )
        enc = encode_v2_sample(
            ctx, py_str, target, scheme, _W_V2_TOK, _W_META, _W_SYL_SET, max_len=max_len
        )
        if enc is not None:
            v2_ids, v2_out_start = enc
            out_rows.append((v2_ids, v2_out_start, len(v2_ids), wt, src, scheme))
    return out_rows


def write_parquet_shard(
    rows: list[tuple[list[int], int, int, float, str, str]],
    shard_idx: int,
    sync_drive: bool = True,
) -> tuple[str, int]:
    os.makedirs(LOCAL_SHARDS_DIR, exist_ok=True)
    name = f"shard_{shard_idx:04d}.parquet"
    local_p = os.path.join(LOCAL_SHARDS_DIR, name)
    tmp_p = local_p + ".tmp"

    table = pa.Table.from_arrays(
        [
            pa.array([r[0] for r in rows], type=pa.list_(pa.int32())),
            pa.array([r[1] for r in rows], type=pa.int16()),
            pa.array([r[2] for r in rows], type=pa.int16()),
            pa.array([r[3] for r in rows], type=pa.float32()),
            pa.array([r[4] for r in rows], type=pa.string()),
            pa.array([r[5] for r in rows], type=pa.string()),
        ],
        schema=PARQUET_SCHEMA,
    )
    pq.write_table(table, tmp_p, compression="zstd")
    os.replace(tmp_p, local_p)

    if sync_drive and os.path.isdir(DRIVE_ROOT):
        os.makedirs(DRIVE_SHARDS_DIR, exist_ok=True)
        d_p = os.path.join(DRIVE_SHARDS_DIR, name)
        d_tmp = d_p + ".tmp"
        shutil.copy2(local_p, d_tmp)
        os.replace(d_tmp, d_p)

    toks = sum(r[2] for r in rows)
    return name, toks


def build_eval_sets(
    lexicon_entries: list[tuple[str, str, float]],
    idiom_pairs: list[tuple[str, str]],
    poetry_pairs: list[tuple[str, str]],
    tech_pairs: list[tuple[str, str]],
    seed: int,
    typo_rate: float,
) -> set[str]:
    """Create strict zero-leakage multi-slice eval JSONL files and return reserved target hashes."""
    os.makedirs(LOCAL_EVAL_DIR, exist_ok=True)
    holdout_path = os.path.join(LOCAL_EVAL_DIR, "holdout_hashes.json")
    if os.path.exists(holdout_path):
        with open(holdout_path, "r", encoding="utf-8") as f:
            return set(json.load(f))

    load_pinyin_dicts()
    rng = random.Random(seed + 999)
    holdout: set[str] = set()

    def make_eval_rows(
        src_pairs: list[tuple[str, str]],
        limit: int,
        force_typo: bool = False,
        tag: str = "",
    ) -> list[dict[str, Any]]:
        seen_local: set[str] = set()
        pool = list(src_pairs)
        rng.shuffle(pool)
        out: list[dict[str, Any]] = []
        for ctx, target in pool:
            h = target_hash(target)
            if h in seen_local:
                continue
            items = text_to_pinyin_items(target)
            if not items:
                continue
            sc = SCHEMES[len(out) % len(SCHEMES)]
            rate = 0.08 if force_typo else typo_rate
            py_str, has_typo, mode = simulate_scheme_input(
                items, sc, rng, typo_rate=rate, allow_shorthand=(tag == "general")
            )
            if force_typo and not has_typo:
                # Guarantee at least 1 realistic scheme-specific typo for typo stress eval
                for _ in range(8):
                    py_str, has_typo, mode = simulate_scheme_input(
                        items, sc, rng, typo_rate=0.12, allow_shorthand=False
                    )
                    if has_typo:
                        break
                if not has_typo:
                    continue
            seen_local.add(h)
            holdout.add(h)
            out.append(
                {
                    "ctx": ctx,
                    "py_raw": py_str,
                    "out": target,
                    "scheme": sc,
                    "has_typo": has_typo,
                    "mode": mode,
                    "source": tag,
                }
            )
            if len(out) >= limit:
                break
        return out

    # 1. General 4-scheme eval from v1 eval_set.jsonl (if present)
    gen_pairs: list[tuple[str, str]] = []
    for ef in ("eval_set.jsonl", "eval_set_community.jsonl"):
        ep = os.path.join(DRIVE_ROOT, ef)
        if os.path.exists(ep):
            with open(ep, "r", encoding="utf-8") as f:
                for line in f:
                    if line.strip():
                        r = json.loads(line)
                        gen_pairs.append((r.get("ctx", ""), r["out"]))
    val_general = make_eval_rows(gen_pairs, 400, force_typo=False, tag="general")

    # 2. Proper nouns eval (ensure key proper nouns + sampled lexicon proper nouns)
    proper_pool = [
        ("", w)
        for w, s, _ in lexicon_entries
        if s in ("zhwiki", "moegirl", "thuocl", "web_slang") and 3 <= len(w) <= 8
    ]
    anchor_proper = [
        ("", "黎曼猜想"),
        ("数学难题", "黎曼猜想"),
        ("", "费马大定理"),
        ("", "哥德巴赫猜想"),
        ("", "薛定谔方程"),
        ("芳文社", "香风智乃"),
        ("", "托莫西汀"),
        ("", "量子纠缠"),
    ]
    val_proper = make_eval_rows(anchor_proper + proper_pool, 320, force_typo=False, tag="proper")

    # 3. Idioms eval
    val_idioms = make_eval_rows(idiom_pairs, 320, force_typo=False, tag="idiom")

    # 4. Poetry eval
    val_poetry = make_eval_rows(poetry_pairs, 320, force_typo=False, tag="poetry")

    # 5. Tech forum eval
    val_tech = make_eval_rows(tech_pairs, 320, force_typo=False, tag="tech")

    # 6. Dedicated 4-scheme 100%-typo stress eval (80 per scheme = 320 total)
    typo_pool = gen_pairs[:1200] + tech_pairs[:600] + idiom_pairs[:400] + poetry_pairs[:400]
    val_typo4 = make_eval_rows(typo_pool, 320, force_typo=True, tag="typo4")

    files = {
        "val_general_4scheme.jsonl": val_general,
        "val_proper_nouns.jsonl": val_proper,
        "val_idioms.jsonl": val_idioms,
        "val_poetry.jsonl": val_poetry,
        "val_tech_forum.jsonl": val_tech,
        "val_typo_4scheme.jsonl": val_typo4,
    }
    for fname, rows in files.items():
        p = os.path.join(LOCAL_EVAL_DIR, fname)
        with open(p, "w", encoding="utf-8") as f:
            for r in rows:
                f.write(json.dumps(r, ensure_ascii=False) + "\n")
        print(f"[EVAL] Wrote {fname}: {len(rows)} samples", flush=True)

    with open(holdout_path, "w", encoding="utf-8") as f:
        json.dump(sorted(holdout), f)

    if os.path.isdir(DRIVE_ROOT):
        if os.path.exists(DRIVE_EVAL_DIR):
            shutil.rmtree(DRIVE_EVAL_DIR)
        shutil.copytree(LOCAL_EVAL_DIR, DRIVE_EVAL_DIR)
        print(f"[EVAL] Synced v2_eval ({len(holdout)} holdout hashes) to {DRIVE_EVAL_DIR}", flush=True)
    return holdout


def sample_with_replacement(
    items: list[tuple[str, str, float, str]], count: int, rng: random.Random
) -> list[tuple[str, str, float, str]]:
    if not items or count <= 0:
        return []
    out: list[tuple[str, str, float, str]] = []
    full_passes = count // len(items)
    rem = count % len(items)
    for _ in range(full_passes):
        copy = list(items)
        rng.shuffle(copy)
        out.extend(copy)
    if rem > 0:
        out.extend(rng.sample(items, rem))
    return out


def main() -> None:
    args = parse_args()
    t_start = time.time()
    rng = random.Random(args.seed)

    v2_model_dir = V2_INIT_LOCAL if os.path.isdir(V2_INIT_LOCAL) else V2_INIT_DRIVE
    assert os.path.isdir(v2_model_dir), f"v2_init_model not found! Run 01_init_v2_model.py first."

    v1_tok_dir = next((p for p in V1_TOKENIZER_CANDIDATES if os.path.isdir(p)), None)
    print(f"[BUILD V2] stage={args.stage}, workers={args.workers}, v2_model={v2_model_dir}, v1_tok={v1_tok_dir}", flush=True)

    # Load all high-value auxiliary corpora (reusing local prefetched cache if present)
    lexicon_entries = load_lexicon_entries()
    prefetch_p = Path(CACHE_DIR) / "prefetched_aux.pkl"
    if prefetch_p.exists():
        print(f"[CACHE] Loading prefetched idioms/poetry/tech from {prefetch_p}...", flush=True)
        with open(prefetch_p, "rb") as f:
            cached = pickle.load(f)
        idiom_pairs = list(cached.get("idioms", []))
        # Supplement lexicon 4-char idioms on top of cached idioms
        seen_id = {w for _, w in idiom_pairs}
        added_lex = 0
        for word, src, _ in lexicon_entries:
            if len(word) == 4 and all("\u4e00" <= c <= "\u9fff" for c in word) and word not in seen_id:
                if src in ("rime_ice", "thuocl"):
                    seen_id.add(word)
                    idiom_pairs.append(("", word))
                    added_lex += 1
                    if added_lex >= 25000:
                        break
        poetry_pairs = list(cached.get("poetry", []))
        tech_pairs = list(cached.get("tech", []))
        print(
            f"[CACHE] Loaded idioms={len(idiom_pairs):,} (+{added_lex:,} lex), "
            f"poetry={len(poetry_pairs):,}, tech={len(tech_pairs):,}",
            flush=True,
        )
    else:
        idiom_pairs = load_idiom_records(lexicon_entries)
        poetry_pairs = load_poetry_records()
        tech_pairs = load_tech_forum_records(args.tech_samples, args.seed)

    # Build strict zero-leakage eval sets FIRST
    holdout_set = build_eval_sets(
        lexicon_entries, idiom_pairs, poetry_pairs, tech_pairs, args.seed, args.typo_rate
    )

    # Build weighted pool of NEW high-value training records: (ctx, target, weight, source)
    # 1. Lexicon / Proper Nouns (65% proper nouns @ 2.8x, 35% rime_ice @ 2.2x)
    proper_items = [
        ("", w, SOURCE_LOSS_WEIGHT["lexicon_proper"], "lexicon_proper")
        for w, s, _ in lexicon_entries
        if s in ("zhwiki", "moegirl", "thuocl", "web_slang")
    ]
    # Add light domain-prompted variants for top proper nouns
    domain_prompts = {
        "zhwiki": ("百科词条", "专有名词", ""),
        "moegirl": ("二次元", "动漫角色", ""),
        "thuocl": ("专业术语", "学术名词", ""),
        "web_slang": ("网络用语", "", ""),
    }
    for w, s, _ in lexicon_entries:
        if s in domain_prompts and len(w) >= 3 and rng.random() < 0.25:
            p_ctx = rng.choice(domain_prompts[s])
            proper_items.append((p_ctx, w, SOURCE_LOSS_WEIGHT["lexicon_proper"], "lexicon_proper"))
    # Explicitly guarantee iconic proper nouns appear across all 4 schemes
    for anchor in ("黎曼猜想", "费马大定理", "哥德巴赫猜想", "拉格朗日", "傅里叶变换", "香风智乃", "托莫西汀", "卷积神经网络", "注意力机制"):
        for _ in range(16):
            proper_items.append(("", anchor, SOURCE_LOSS_WEIGHT["lexicon_proper"], "lexicon_proper"))

    rime_items = [
        ("", w, SOURCE_LOSS_WEIGHT["lexicon_rime"], "lexicon_rime")
        for w, s, _ in lexicon_entries
        if s == "rime_ice"
    ]

    n_proper = int(args.lexicon_samples * 0.65)
    n_rime = args.lexicon_samples - n_proper
    aux_records: list[tuple[str, str, float, str]] = []
    aux_records.extend(sample_with_replacement(proper_items, n_proper, rng))
    aux_records.extend(sample_with_replacement(rime_items, n_rime, rng))

    idiom_weighted = [
        (ctx, tgt, SOURCE_LOSS_WEIGHT["idiom"], "idiom") for ctx, tgt in idiom_pairs
    ]
    aux_records.extend(sample_with_replacement(idiom_weighted, args.idiom_samples, rng))

    poetry_weighted = [
        (ctx, tgt, SOURCE_LOSS_WEIGHT["poetry"], "poetry") for ctx, tgt in poetry_pairs
    ]
    aux_records.extend(sample_with_replacement(poetry_weighted, args.poetry_samples, rng))

    tech_weighted = [
        (ctx, tgt, SOURCE_LOSS_WEIGHT["tech_forum"], "tech_forum") for ctx, tgt in tech_pairs
    ]
    aux_records.extend(sample_with_replacement(tech_weighted, args.tech_samples, rng))

    rng.shuffle(aux_records)
    print(f"[AUX POOL] Total new/upweighted records queued: {len(aux_records):,}", flush=True)

    # Discover existing v1 + phase3 shards on Drive (deterministic shuffle so fast stage covers all sources incl. tech forums!)
    v1_base_shards = sorted(glob.glob(os.path.join(V1_DATASET_SHARDS_DIR, "*.parquet")))[: args.max_v1_shards]
    v1_p3_shards = sorted(glob.glob(os.path.join(V1_PHASE3_SHARDS_DIR, "*.parquet")))
    rng_shuf = random.Random(args.seed + 31415)
    rng_shuf.shuffle(v1_base_shards)
    rng_shuf.shuffle(v1_p3_shards)
    print(f"[V1 CORPUS] Found {len(v1_base_shards)} base shards + {len(v1_p3_shards)} phase3 shards on Drive.", flush=True)

    # Partition work into fast stage (first ~20% of everything, balanced!) vs rest stage
    fast_aux_cut = min(len(aux_records), max(250000, len(aux_records) // 4))
    fast_v1_base = v1_base_shards[: args.fast_v1_shards]
    rest_v1_base = v1_base_shards[args.fast_v1_shards :]
    fast_v1_p3 = v1_p3_shards[:2]
    rest_v1_p3 = v1_p3_shards[2:]

    if args.stage == "fast":
        active_aux = aux_records[:fast_aux_cut]
        active_v1 = [(p, "v1_base", SOURCE_LOSS_WEIGHT["v1_base"]) for p in fast_v1_base] + [
            (p, "v1_phase3", SOURCE_LOSS_WEIGHT["v1_phase3"]) for p in fast_v1_p3
        ]
    elif args.stage == "rest":
        active_aux = aux_records[fast_aux_cut:]
        active_v1 = [(p, "v1_base", SOURCE_LOSS_WEIGHT["v1_base"]) for p in rest_v1_base] + [
            (p, "v1_phase3", SOURCE_LOSS_WEIGHT["v1_phase3"]) for p in rest_v1_p3
        ]
    else:
        active_aux = aux_records
        active_v1 = [(p, "v1_base", SOURCE_LOSS_WEIGHT["v1_base"]) for p in v1_base_shards] + [
            (p, "v1_phase3", SOURCE_LOSS_WEIGHT["v1_phase3"]) for p in v1_p3_shards
        ]

    # Resume shard index from any already written shards
    os.makedirs(LOCAL_SHARDS_DIR, exist_ok=True)
    existing_shards = sorted(
        p for p in glob.glob(os.path.join(LOCAL_SHARDS_DIR, "shard_*.parquet")) if not p.endswith(".tmp")
    )
    shard_idx = len(existing_shards)

    buffer: list[tuple[list[int], int, int, float, str, str]] = []
    source_counts: Counter = Counter()
    scheme_counts: Counter = Counter()
    total_samples = 0
    total_tokens = 0

    def flush_shards(force: bool = False) -> None:
        nonlocal shard_idx, buffer, total_samples, total_tokens
        while len(buffer) >= args.shard_size or (force and buffer):
            take = min(len(buffer), args.shard_size)
            chunk = buffer[:take]
            buffer = buffer[take:]
            rng.shuffle(chunk)
            sname, stoks = write_parquet_shard(chunk, shard_idx, sync_drive=True)
            total_samples += len(chunk)
            total_tokens += stoks
            for r in chunk:
                source_counts[r[4]] += 1
                scheme_counts[r[5]] += 1
            print(
                f"[SHARD] Wrote {sname}: {len(chunk):,} rows, {stoks/1e6:.2f}M tok "
                f"(stage_cum={total_samples:,}, elapsed={time.time()-t_start:.0f}s)",
                flush=True,
            )
            shard_idx += 1

    # Interleave aux chunks and v1 shards so EVERY output shard is well-mixed across all domains!
    aux_chunk_size = 50000
    aux_chunks = [active_aux[i : i + aux_chunk_size] for i in range(0, len(active_aux), aux_chunk_size)]

    with ProcessPoolExecutor(
        max_workers=args.workers,
        initializer=_init_worker,
        initargs=(v2_model_dir, v1_tok_dir, list(holdout_set)),
    ) as pool:
        # Submit in balanced waves so buffer stays mixed and bounded in RAM
        aux_i = 0
        v1_i = 0
        wave = 0
        while aux_i < len(aux_chunks) or v1_i < len(active_v1):
            wave += 1
            futures = []
            # Each wave: up to 2 aux chunks + up to 4 v1 shards
            for _ in range(2):
                if aux_i < len(aux_chunks):
                    futures.append(
                        pool.submit(
                            _encode_text_records_chunk,
                            aux_chunks[aux_i],
                            args.typo_rate,
                            args.max_len,
                            args.seed + 10000 + aux_i,
                        )
                    )
                    aux_i += 1
            for _ in range(4):
                if v1_i < len(active_v1):
                    sp, src_tag, wt_val = active_v1[v1_i]
                    futures.append(
                        pool.submit(
                            _convert_v1_shard_worker,
                            sp,
                            src_tag,
                            wt_val,
                            args.typo_rate,
                            args.max_len,
                            args.seed + 50000 + v1_i,
                        )
                    )
                    v1_i += 1

            for fut in as_completed(futures):
                rows = fut.result()
                buffer.extend(rows)
            rng.shuffle(buffer)
            flush_shards(force=False)

        flush_shards(force=True)

    stage_summary = {
        "stage": args.stage,
        "stage_samples": total_samples,
        "stage_tokens": total_tokens,
        "total_shards_so_far": shard_idx,
        "source_counts": dict(source_counts),
        "scheme_counts": dict(scheme_counts),
        "source_loss_weights": SOURCE_LOSS_WEIGHT,
        "typo_rate": args.typo_rate,
        "elapsed_sec": round(time.time() - t_start, 1),
    }
    print(f"[STAGE {args.stage} SUMMARY] {json.dumps(stage_summary, ensure_ascii=False)}", flush=True)

    # Save per-stage stats and write MANIFEST_V2_DONE.json when finished
    stats_path = os.path.join(LOCAL_SHARDS_DIR, f"stats_{args.stage}.json")
    with open(stats_path, "w", encoding="utf-8") as f:
        json.dump(stage_summary, f, ensure_ascii=False, indent=2)
    if os.path.isdir(DRIVE_SHARDS_DIR):
        shutil.copy2(stats_path, os.path.join(DRIVE_SHARDS_DIR, f"stats_{args.stage}.json"))

    if args.stage in ("all", "rest"):
        # Aggregate full manifest across all finalized shards
        all_shards = sorted(
            p for p in glob.glob(os.path.join(LOCAL_SHARDS_DIR, "shard_*.parquet")) if not p.endswith(".tmp")
        )
        tot_rows = 0
        tot_toks = 0
        agg_src: Counter = Counter()
        agg_sc: Counter = Counter()
        for sp in all_shards:
            t = pq.read_table(sp, columns=["seq_len", "source", "scheme"])
            tot_rows += t.num_rows
            tot_toks += sum(t["seq_len"].to_pylist())
            agg_src.update(t["source"].to_pylist())
            agg_sc.update(t["scheme"].to_pylist())

        manifest = {
            "version": "v2",
            "num_shards": len(all_shards),
            "total_train_samples": tot_rows,
            "total_train_tokens": tot_toks,
            "source_counts": dict(agg_src),
            "scheme_counts": dict(agg_sc),
            "source_loss_weights": SOURCE_LOSS_WEIGHT,
            "typo_rate": args.typo_rate,
            "eval_holdout_hashes": len(holdout_set),
            "completed_at": time.strftime("%Y-%m-%d %H:%M:%S"),
        }
        m_local = os.path.join(LOCAL_SHARDS_DIR, "MANIFEST_V2_DONE.json")
        with open(m_local, "w", encoding="utf-8") as f:
            json.dump(manifest, f, ensure_ascii=False, indent=2)
        if os.path.isdir(DRIVE_SHARDS_DIR):
            shutil.copy2(m_local, os.path.join(DRIVE_SHARDS_DIR, "MANIFEST_V2_DONE.json"))
        print(f"[MANIFEST] Wrote MANIFEST_V2_DONE.json: {json.dumps(manifest, ensure_ascii=False)}", flush=True)


if __name__ == "__main__":
    main()
