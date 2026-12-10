#!/usr/bin/env python3
"""Build Plan A community Pinyin-to-Hanzi dataset shards (shard_100+) and held-out eval set.

Covers 6 Chinese online community platforms evenly & cleanly:
  1. tieba       (KrisTHL181 Tieba threads/posts/comments, KangYaBeiGuo, ruozhiba-raw)
  2. weibo       (comap Nov-2026 hot-search, LZYFirecn hot-search, Comment-Robert, hreyulog, deepeye, m4rque2)
  3. bilibili    (2026 live sample, Midsummra comments, TSC danmaku, InstTrans-Bench, wybxc danmaku)
  4. xiaohongshu (THUIR/Qilin notes+search, RedNote-Vibe human+exploring, cucen066, coreywoo27, Veylann, COIG-xhs)
  5. douban      (dirtycomputer movie reviews, douban_dushu_1 book reviews w/ punct restore, wang-king reviews)
  6. tech_forum  (2026 V2EX/Linux.do/NodeSeek live, V2EX topics+replies, 52pojie/AI/IT/Aliyun blogs, liwu/thuhole, CSDN, SegmentFault, Ruanyf, Juejin)
"""

from __future__ import annotations

import argparse
import ast
import csv
import glob
import gzip
import hashlib
import html
import io
import json
import multiprocessing as mp
import os
import random
import re
import shutil
import sys
import time
from collections import Counter
from pathlib import Path
from typing import Any, Iterator

import opencc
import pyarrow as pa
import pyarrow.parquet as pq
import zstandard as zstd
from transformers import AutoTokenizer

os.environ.setdefault("TOKENIZERS_PARALLELISM", "false")
csv.field_size_limit(10 * 1024 * 1024)

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, SCRIPT_DIR)

from pinyin_utils import (
    build_pinyin_token_ids,
    get_pinyin_vocab,
    load_pinyin_dicts,
    text_to_pinyin_str,
)

RAW_COMM_DIR = Path("/content/work/raw_community")
LOCAL_INIT_DIR = "/content/work/init_model"
DRIVE_INIT_DIR = "/content/drive/MyDrive/pinyin_llm/init_model"
LOCAL_SHARDS_DIR = "/content/work/dataset_shards"
DRIVE_SHARDS_DIR = "/content/drive/MyDrive/pinyin_llm/dataset_shards"
EVAL_COMM_PATH = "/content/drive/MyDrive/pinyin_llm/eval_set_community.jsonl"
COMM_STATS_PATH = "/content/work/logs/community_stats.json"

PLATFORMS = ("tieba", "weibo", "bilibili", "xiaohongshu", "douban", "tech_forum")

PARQUET_SCHEMA = pa.schema(
    [
        ("input_ids", pa.list_(pa.int32())),
        ("out_start", pa.int16()),
        ("seq_len", pa.int16()),
    ]
)

# ---------------- Cleaning Regexes ----------------

RE_ZW_CTRL = re.compile(
    r"[\u200b\u200c\u200d\ufeff\u00ad\u200e\u200f\x00-\x08\x0b\x0c\x0e-\x1f\x7f\ue000-\uf8ff]"
)
RE_HTML = re.compile(r"<[^>]{1,120}>")
RE_CODE_FENCE = re.compile(r"```[\s\S]*?```|~~~[\s\S]*?~~~")
RE_MD_IMG = re.compile(r"!\[[^\]]{0,120}\]\([^)]{1,300}\)")
RE_MD_LINK = re.compile(r"\[([^\]]{1,80})\]\([^)]{1,300}\)")
RE_URL = re.compile(r"https?://\S+|www\.\S+")
RE_BRACKET_SPAM = re.compile(r"\[[^\]]{1,20}\]")
RE_HASHTAG = re.compile(r"#[^#\n]{1,45}#?")
RE_REPLY_AT_PREFIX = re.compile(r"^(?:回复\s*)?@[^\s:：]{1,36}\s*[:：]?\s*")
RE_AT_MENTION = re.compile(r"@[A-Za-z0-9_\-\u4e00-\u9fff]{1,28}")
RE_REPOST_TAIL = re.compile(r"//@[^\n]*")
RE_WEIBO_TAIL = re.compile(
    r"(?:\.{2,}\s*全文|展开全文|O网页链接|\xa0原图|\S{1,20}的微博(?:视频|直播))"
)
RE_TIEBA_CLIENT = re.compile(
    r"(?:来自[^\n]{1,20}客户端\d*|\d{4}-\d{1,2}-\d{1,2}\s+\d{1,2}:\d{2})$"
)
RE_DOUBAN_DATE = re.compile(r"^\d{4}\.\d{1,2}\.\d{1,2}[^\n|]{0,30}\|\|?\s*")
RE_VEYLANN_LIKE = re.compile(r"\(赞:\d+\)\s*$")
RE_EMOJI = re.compile(r"[\U00010000-\U0010ffff\u2600-\u27bf\ufe0f]+")
RE_MULTI_WS = re.compile(r"[ \t\u3000]+")
RE_MD_MARK = re.compile(r"\*{1,3}|`{1,3}|^#{1,6}\s*|^>\s*", flags=re.M)

RE_SPAM_RECORD = re.compile(
    r"优惠礼包800|购物礼金|京东首页|百度贴吧持续强化网络乱象治理|被楼主禁言|"
    r"变身魔法需要关注|关注我.*继续互动|速来评论吧|扩关.*超话|"
    r"免费送.*抽奖|转发抽奖|互关互赞|\*{3,}"
)
RE_BUMP_ONLY = re.compile(
    r"^[0-9a-zA-Z\s.,!?~`@#$%^&*()_+=\-]+$|^(?:dd|bd|顶+|盖楼|打卡|水经验|挽尊|转发微博)$",
    re.I,
)

RE_FW_ASCII = str.maketrans(
    "ＡＢＣＤＥＦＧＨＩＪＫＬＭＮＯＰＱＲＳＴＵＶＷＸＹＺ"
    "ａｂｃｄｅｆｇｈｉｊｋｌｍｎｏｐｑｒｓｔｕｖｗｘｙｚ"
    "０１２３４５６７８９",
    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789",
)

# Punctuation restoration for douban_dushu (half-width -> full-width in CJK context)
RE_CJK_COMMA = re.compile(r"(?<=[\u4e00-\u9fff\u3000-\u303f\uff00-\uffef]),")
RE_CJK_PERIOD = re.compile(r"(?<=[\u4e00-\u9fff\u3000-\u303f\uff00-\uffef])\.(?![0-9A-Za-z.])")
RE_CJK_QMARK = re.compile(r"(?<=[\u4e00-\u9fff\u3000-\u303f\uff00-\uffef])\?")
RE_CJK_EXCL = re.compile(r"(?<=[\u4e00-\u9fff\u3000-\u303f\uff00-\uffef])!")

RE_HANZI = re.compile(r"[\u4e00-\u9fff]")
RE_VALID_RUN = re.compile(r"[\u4e00-\u9fffA-Za-z0-9]+")
RE_VALID_OUT = re.compile(r"^[\u4e00-\u9fffA-Za-z0-9]+$")
RE_PURE_HANZI = re.compile(r"^[\u4e00-\u9fff]+$")
RE_LONG_ASCII_OR_DIGITS = re.compile(r"[A-Za-z]{8,}|[0-9]{6,}")
RE_VALID_PY = re.compile(r"^[a-z0-9]+$")
RE_CODE_LINE = re.compile(
    r"^\s*(?:#include|import |from \S+ import|def |class |function |const |let |var |SELECT |docker |kubectl |curl |\$ |>>> |Traceback )"
)

SPAN_TOKEN_CHOICES = (1, 1, 2, 2, 2, 3, 3, 4, 5, 6, 8)

MIX_KEEP_PROB = {
    "tieba": 0.90,
    "weibo": 0.85,
    "bilibili": 0.75,
    "xiaohongshu": 0.85,
    "douban": 0.90,
    "tech_forum": 0.55,
}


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


# ---------------- Cleaning & Encoding (Matching Core Pipeline) ----------------


def restore_dushu_punct(s: str) -> str:
    s = RE_CJK_COMMA.sub("，", s)
    s = RE_CJK_PERIOD.sub("。", s)
    s = RE_CJK_QMARK.sub("？", s)
    s = RE_CJK_EXCL.sub("！", s)
    return s


def clean_text(s: str, cc: opencc.OpenCC, platform: str, restore_punct: bool = False) -> str:
    if not s:
        return ""
    if RE_SPAM_RECORD.search(s):
        return ""
    s = html.unescape(s)
    s = s.translate(RE_FW_ASCII)
    s = cc.convert(s)
    if restore_punct:
        s = restore_dushu_punct(s)
    s = RE_ZW_CTRL.sub("", s).replace("\xa0", " ")
    s = RE_CODE_FENCE.sub(" ", s)
    s = RE_HTML.sub(" ", s)
    s = RE_MD_IMG.sub("", s)
    s = RE_MD_LINK.sub(r"\1", s)
    s = RE_URL.sub("", s)
    s = RE_HASHTAG.sub(" ", s)
    s = re.sub(r"#\S*$", "", s)
    s = RE_BRACKET_SPAM.sub("", s)
    s = re.sub(r"\[[^\]]*$", "", s)
    s = RE_REPLY_AT_PREFIX.sub("", s)
    s = RE_AT_MENTION.sub("", s)
    if platform == "weibo":
        s = RE_REPOST_TAIL.sub("", s)
        s = RE_WEIBO_TAIL.sub("", s)
    elif platform == "tieba":
        s = RE_TIEBA_CLIENT.sub("", s)
    elif platform == "douban":
        s = RE_DOUBAN_DATE.sub("", s)
    elif platform == "xiaohongshu":
        s = RE_VEYLANN_LIKE.sub("", s)
    elif platform == "tech_forum":
        lines = [ln for ln in s.splitlines() if not RE_CODE_LINE.match(ln)]
        s = "\n".join(lines)
    s = RE_EMOJI.sub("", s)
    s = RE_MD_MARK.sub("", s)
    s = RE_MULTI_WS.sub(" ", s)
    s = re.sub(r"\n{2,}", "\n", s)
    s = s.strip()
    if not s or RE_BUMP_ONLY.match(s):
        return ""
    if len(RE_HANZI.findall(s)) < 2:
        return ""
    return s


def is_good_out(s: str, allow_1char: bool = False) -> tuple[bool, bool]:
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
    """75% full, 12.5% jianpin, 12.5% mixed."""
    hz_cnt = len(RE_HANZI.findall(out_s))
    if hz_cnt < 2:
        return "jianpin" if rng.random() < 0.125 else "full"
    r = rng.random()
    if r < 0.125:
        return "jianpin"
    if r < 0.264:
        return "mixed"
    return "full"


def build_ctx(ctx_raw: str, out_s: str, rng: random.Random, p_empty: float = 0.15) -> str | None:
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
    platform: str,
    ctx: str,
    out_s: str,
    rng: random.Random,
    forced_mode: str | None = None,
) -> tuple[str, str, list[int], int, int, str] | None:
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

    ctx_ids = _W.backend_tok.encode(ctx, add_special_tokens=False).ids if ctx else []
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
    return (platform, mode, input_ids, out_start, seq_len, py_raw)


def slice_run_candidate(
    doc: str,
    st: int,
    ed: int,
    run_s: str,
    rng: random.Random,
    prefix_offset: int,
    mix_keep_prob: float,
) -> tuple[int, str] | None:
    if len(run_s) <= 24 and rng.random() < 0.40:
        t_st, t_ed = st, ed
        allow_1char = False
    else:
        offs = _W.backend_tok.encode(run_s, add_special_tokens=False).offsets
        if not offs:
            return None
        k0 = rng.randrange(len(offs))
        tok_start, tok_end = offs[k0]
        if tok_start > 0 and run_s[tok_start].isascii() and run_s[tok_start - 1].isascii():
            return None
        if (prefix_offset + st + tok_start) >= 4 and rng.random() < 0.055:
            t_st = st + tok_start
            t_ed = t_st + 1
            allow_1char = True
        elif len(offs) == 1 and len(run_s) >= 4 and RE_PURE_HANZI.match(run_s) and rng.random() < 0.50:
            mid = len(run_s) // 2
            t_st, t_ed = (st, st + mid) if rng.random() < 0.5 else (st + mid, ed)
            allow_1char = False
        elif (tok_end - tok_start) >= 4 and RE_PURE_HANZI.match(run_s[tok_start:tok_end]) and rng.random() < 0.25:
            mid = tok_start + (tok_end - tok_start) // 2
            t_st, t_ed = (st + tok_start, st + mid) if rng.random() < 0.5 else (st + mid, st + tok_end)
            allow_1char = False
        else:
            span_toks = rng.choice(SPAN_TOKEN_CHOICES)
            k1 = min(len(offs) - 1, k0 + span_toks - 1)
            while k1 > k0 and (offs[k1][1] - tok_start) > 24:
                k1 -= 1
            local_end = offs[k1][1]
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


def extract_pairs(
    platform: str,
    ctx_prefix: str,
    body_text: str,
    n_target: int,
    rng: random.Random,
    p_empty_ctx: float = 0.07,
    restore_punct: bool = False,
) -> list[tuple[str, str]]:
    body = clean_text(body_text, _W.cc, platform, restore_punct=restore_punct)
    if not body:
        return []
    pref = clean_text(ctx_prefix, _W.cc, platform, restore_punct=restore_punct) if ctx_prefix else ""
    if pref and body.startswith(pref[: min(12, len(pref))]):
        pref = ""
    runs = [
        (m.start(), m.end(), m.group(0))
        for m in RE_VALID_RUN.finditer(body)
        if len(m.group(0)) >= 2
    ]
    if not runs:
        return []

    mix_prob = MIX_KEEP_PROB.get(platform, 0.45)
    pref_len = len(pref) + (1 if pref else 0)
    rng.shuffle(runs)
    pairs: list[tuple[str, str]] = []
    for st, ed, run_s in runs:
        if len(pairs) >= n_target:
            break
        res = slice_run_candidate(body, st, ed, run_s, rng, pref_len, mix_prob)
        if res is None:
            continue
        t_st, out_s = res
        raw_ctx = f"{pref}\n{body[:t_st]}" if pref else body[:t_st]
        raw_ctx = raw_ctx.strip("\n")
        ctx = build_ctx(raw_ctx, out_s, rng, p_empty=p_empty_ctx)
        if ctx is not None:
            pairs.append((ctx, out_s))
    return pairs


def doc_fingerprint(text: str) -> str:
    norm = re.sub(r"\s+", "", text or "")[:80]
    return hashlib.md5(norm.encode("utf-8", errors="ignore")).hexdigest()


# ---------------- Helper Readers ----------------


def iter_zst_jsonl(path: str):
    dctx = zstd.ZstdDecompressor()
    with open(path, "rb") as fh, dctx.stream_reader(fh) as r, io.TextIOWrapper(
        r, encoding="utf-8", errors="replace"
    ) as tf:
        for line in tf:
            line = line.strip()
            if line:
                try:
                    yield json.loads(line)
                except Exception:
                    continue


def iter_json_array(path: str):
    dec = json.JSONDecoder()
    buf = ""
    eof = False
    with open(path, "r", encoding="utf-8", errors="replace") as f:
        while True:
            if not eof:
                chunk = f.read(4 * 1024 * 1024)
                if not chunk:
                    eof = True
                else:
                    buf += chunk
            pos = 0
            n = len(buf)
            while pos < n:
                while pos < n and buf[pos] in " \t\r\n,[]":
                    pos += 1
                if pos >= n:
                    break
                try:
                    obj, end = dec.raw_decode(buf, pos)
                    yield obj
                    pos = end
                except json.JSONDecodeError:
                    if eof:
                        pos = n
                    break
            buf = buf[pos:]
            if eof and not buf:
                break


def is_eval_slot(sub_name: str, idx: int) -> bool:
    if sub_name in (
        "bili_live",
        "tech_live",
        "ruanyf",
        "segmentfault",
        "coreywoo27",
        "veylann",
        "coig_xhs",
        "insttrans",
    ):
        return (idx % 50) == 0
    return (idx % 200) == 0


# ---------------- Per-Platform Sub-Source Iterators ----------------


def gen_tieba_kangyabeiguo() -> Iterator[tuple[str, int, str, str, int, bool]]:
    idx = 0
    for p in sorted(glob.glob(str(RAW_COMM_DIR / "tieba/kangyabeiguo/**/*.json"), recursive=True)):
        try:
            items = json.load(open(p, "r", encoding="utf-8", errors="replace"))
        except Exception:
            continue
        for t in items:
            title = (t.get("标题") or "").strip()
            if "网络乱象治理" in title:
                continue
            op = (t.get("楼主内容") or "").strip()
            ctx_pref = f"{title}\n{op}".strip()
            if ctx_pref:
                yield ("kangya", idx, "", ctx_pref, 2, False)
                idx += 1
            for rep in t.get("回复列表") or []:
                if isinstance(rep, str) and len(rep.strip()) >= 5:
                    yield ("kangya", idx, ctx_pref[:120], rep, 1, False)
                    idx += 1


def gen_tieba_ruozhiba(seen_tids: set[int]) -> Iterator[tuple[str, int, str, str, int, bool]]:
    p = RAW_COMM_DIR / "tieba/ruozhiba_raw/wisdomBar_raw.csv"
    with open(p, "r", encoding="utf-8", errors="replace") as f:
        for idx, row in enumerate(csv.DictReader(f)):
            href = row.get("href") or ""
            m = re.search(r"/p/(\d+)", href)
            if m and int(m.group(1)) in seen_tids:
                continue
            title = (row.get("title") or "").strip()
            det = (row.get("detail") or "").strip()
            if det in ("如题", "如题。", "RT", "rt"):
                det = ""
            body = f"{title}\n{det}".strip() if det else title
            if len(body) >= 4:
                yield ("ruozhiba_raw", idx, "", body, 2, False)


def gen_tieba_kris(
    threads_ctx: dict[int, str],
) -> Iterator[tuple[str, int, str, str, int, bool]]:
    post_files = sorted(glob.glob(str(RAW_COMM_DIR / "tieba/kris_tieba/shards/posts/part-*.jsonl.zst")))
    cmt_files = sorted(glob.glob(str(RAW_COMM_DIR / "tieba/kris_tieba/shards/comments/part-*.jsonl.zst")))
    # Interleave across all shards 0..3 concurrently so older + newer eras mix evenly
    p_iters = [("kris_post", iter_zst_jsonl(pf)) for pf in post_files]
    c_iters = [("kris_cmt", iter_zst_jsonl(cf)) for cf in cmt_files]
    active = p_iters + c_iters
    idx = 0
    while active:
        nxt = []
        for s_name, it in active:
            exhausted = False
            for _ in range(25):
                try:
                    obj = next(it)
                except StopIteration:
                    exhausted = True
                    break
                txt = (obj.get("text") or "").strip()
                fname = obj.get("fname") or ""
                ctime = int(obj.get("create_time") or 0)
                if not (fname == "弱智" and ctime < 1451606400) and len(txt) >= 6:
                    pref = threads_ctx.get(int(obj.get("tid") or 0), "")
                    n_t = 2 if (s_name == "kris_post" and len(txt) >= 24) else 1
                    yield (s_name, idx, pref, txt, n_t, False)
                    idx += 1
            if not exhausted:
                nxt.append((s_name, it))
        active = nxt


def gen_weibo_hotsearch() -> Iterator[tuple[str, int, str, str, int, bool]]:
    seen_post: set[str] = set()
    seen_cmt: set[str] = set()
    idx = 0
    files = sorted(glob.glob(str(RAW_COMM_DIR / "weibo/hotsearch/weibo/*.csv")))
    random.Random(42).shuffle(files)
    for p in files:
        try:
            with open(p, "r", encoding="utf-8-sig", errors="replace") as f:
                for row in csv.DictReader(f):
                    topic = (row.get("话题") or "").strip()
                    raw_items = row.get("内容") or ""
                    if not raw_items:
                        continue
                    try:
                        items = ast.literal_eval(raw_items)
                    except Exception:
                        continue
                    for it in items:
                        if not isinstance(it, dict):
                            continue
                        post = (it.get("content") or "").strip()
                        p_fp = post[:45]
                        if len(post) >= 8 and p_fp not in seen_post:
                            if len(seen_post) < 300000:
                                seen_post.add(p_fp)
                            yield ("wb_hot", idx, topic, post, 2, False)
                            idx += 1
                        for c in it.get("comments") or []:
                            if not isinstance(c, str):
                                continue
                            c_clean = c.lstrip("：: ").strip()
                            if len(c_clean) >= 5 and c_clean[:40] not in seen_cmt:
                                if len(seen_cmt) < 500000:
                                    seen_cmt.add(c_clean[:40])
                                pref = f"{topic}\n{post[:100]}" if post else topic
                                yield ("wb_hot", idx, pref, c_clean, 1, False)
                                idx += 1
        except Exception:
            continue


def gen_weibo_hreyulog() -> Iterator[tuple[str, int, str, str, int, bool]]:
    p = RAW_COMM_DIR / "weibo/hreyulog/weibo_dataset.jsonl"
    idx = 0
    with open(p, "r", encoding="utf-8", errors="replace") as f:
        for line in f:
            try:
                obj = json.loads(line)
            except Exception:
                continue
            post = (obj.get("content") or "").strip()
            if len(post) >= 8:
                yield ("wb_hreyu", idx, "", post, 2, False)
                idx += 1
            for c in obj.get("comments") or []:
                ctxt = (c.get("comment") or "").strip()
                if len(ctxt) >= 5:
                    yield ("wb_hreyu", idx, post[:100], ctxt, 1, False)
                    idx += 1


def gen_weibo_deepeye() -> Iterator[tuple[str, int, str, str, int, bool]]:
    p = RAW_COMM_DIR / "weibo/deepeye/details1.json"
    data = json.load(open(p, "r", encoding="utf-8", errors="replace"))
    idx = 0
    for obj in data:
        txt = (obj.get("text") or "").strip()
        if not txt or txt.lstrip().startswith("【") or ("据" in txt[:30] and "报道" in txt[:60]):
            continue
        yield ("wb_deepeye", idx, "", txt, 2, False)
        idx += 1


def gen_weibo_comap() -> Iterator[tuple[str, int, str, str, int, bool]]:
    seen_ids: set[str] = set()
    idx = 0
    files = sorted(glob.glob(str(RAW_COMM_DIR / "weibo/comap/weibo/processed/*.csv")))
    random.Random(43).shuffle(files)
    for p in files:
        try:
            with open(p, "r", encoding="utf-8-sig", errors="replace") as f:
                for row in csv.DictReader(f):
                    if (row.get("author_verified") or "").strip() == "blue_v":
                        continue
                    iid = row.get("item_id") or ""
                    if iid and iid in seen_ids:
                        continue
                    if iid and len(seen_ids) < 1500000:
                        seen_ids.add(iid)
                    txt = (row.get("text") or "").strip()
                    if len(txt) < 6 or txt.lstrip().startswith("【"):
                        continue
                    kw = (row.get("weibo_keyword") or "").strip()
                    pref = kw if (kw and kw not in txt[:25] and (idx % 3 == 0)) else ""
                    n_t = 2 if len(txt) >= 35 else 1
                    yield ("wb_comap", idx, pref, txt, n_t, False)
                    idx += 1
        except Exception:
            continue


def gen_weibo_robert(posts_map: dict[str, str]) -> Iterator[tuple[str, int, str, str, int, bool]]:
    c_path = RAW_COMM_DIR / "weibo/comment_robert/Comments.json"
    if not c_path.exists():
        return
    bot_uid = "79f6c7ffc7270a3a7d3136245ab0f8ac"
    idx = 0
    for obj in iter_json_array(str(c_path)):
        cu = obj.get("comment_user") or {}
        if cu.get("_id") == bot_uid:
            continue
        txt = (obj.get("content") or "").strip()
        if len(txt) < 5:
            continue
        p_txt = posts_map.get(obj.get("root_post_mblogid") or "", "")
        yield ("wb_robert", idx, p_txt, txt, 1, False)
        idx += 1


def gen_weibo_m4rque2() -> Iterator[tuple[str, int, str, str, int, bool]]:
    p = RAW_COMM_DIR / "weibo/m4rque2/data/train-00000-of-00001-bb259ea864c5cb15.parquet"
    pf = pq.ParquetFile(p)
    idx = 0
    for rg in range(pf.num_row_groups):
        tbl = pf.read_row_group(rg, columns=["text"])
        for txt in tbl["text"].to_pylist():
            if not txt:
                continue
            txt = txt.strip()
            if len(txt) < 8 or "转发微博" in txt or "超话" in txt or "//@" in txt or "http" in txt:
                continue
            yield ("wb_m4r", idx, "", txt, 2, False)
            idx += 1


def gen_bili_live() -> Iterator[tuple[str, int, str, str, int, bool]]:
    p = RAW_COMM_DIR / "scout_bilibili_live.jsonl"
    idx = 0
    with open(p, "r", encoding="utf-8", errors="replace") as f:
        for line in f:
            try:
                obj = json.loads(line)
            except Exception:
                continue
            txt = (obj.get("text") or "").strip()
            ctx = (obj.get("ctx") or "").strip()
            if len(txt) >= 4:
                n_t = 3 if len(txt) >= 50 else (2 if len(txt) >= 18 else 1)
                yield ("bili_live", idx, ctx, txt, n_t, False)
                idx += 1


def gen_bili_insttrans() -> Iterator[tuple[str, int, str, str, int, bool]]:
    p = RAW_COMM_DIR / "bilibili/insttrans/data/test.jsonl"
    keep_domains = {"B站动态", "ogv字幕", "弹幕", "评论", "专栏文章", "UGC字幕"}
    idx = 0
    with open(p, "r", encoding="utf-8", errors="replace") as f:
        for line in f:
            try:
                obj = json.loads(line)
            except Exception:
                continue
            if obj.get("domain") not in keep_domains:
                continue
            st = obj.get("source_text")
            if isinstance(st, str) and st.strip().startswith("{"):
                try:
                    st = json.loads(st)
                except Exception:
                    pass
            if isinstance(st, dict):
                if "title" in st or "content" in st:
                    txt = f"{st.get('title', '')}\n{st.get('content', '')}".strip()
                    yield ("insttrans", idx, "", txt, 3, False)
                    idx += 1
                else:
                    lines = [str(v).strip() for _, v in sorted(st.items(), key=lambda x: str(x[0])) if str(v).strip()]
                    prev = ""
                    for ln in lines:
                        if len(ln) >= 4:
                            yield ("insttrans", idx, prev[-120:], ln, 2, False)
                            idx += 1
                            prev = (prev + "\n" + ln).strip()
            elif isinstance(st, str) and len(st.strip()) >= 6:
                yield ("insttrans", idx, "", st.strip(), 3, False)
                idx += 1


def gen_bili_wybxc() -> Iterator[tuple[str, int, str, str, int, bool]]:
    p = RAW_COMM_DIR / "bilibili/wybxc/data/train-00000-of-00001.parquet"
    tbl = pq.read_table(p, columns=["text"])
    prev = ""
    idx = 0
    for txt in tbl["text"].to_pylist():
        if not txt:
            continue
        s = txt.strip()
        if len(s) >= 4 and len(RE_HANZI.findall(s)) >= 3:
            yield ("bili_wybxc", idx, prev[-100:], s, 1, False)
            prev = (prev + " " + s)[-140:]
            idx += 1


_TSC_BV_TITLE_CACHE: dict[str, str] | None = None


def gen_bili_tsc() -> Iterator[tuple[str, int, str, str, int, bool]]:
    global _TSC_BV_TITLE_CACHE
    base = RAW_COMM_DIR / "bilibili/tsc_extracted/Bilibili TSC Dataset"
    if _TSC_BV_TITLE_CACHE is None:
        bv_map: dict[str, str] = {}
        for csv_p in glob.glob(str(base / "video information csv/**/*.csv"), recursive=True):
            try:
                with open(csv_p, "r", encoding="utf-8-sig", errors="replace") as f:
                    for row in csv.DictReader(f):
                        url = row.get("url") or ""
                        m = re.search(r"(BV[0-9A-Za-z]+)", url)
                        title = (row.get("tittle") or row.get("title") or "").strip()
                        if m and title:
                            bv_map[m.group(1)] = title
            except Exception:
                continue
        _TSC_BV_TITLE_CACHE = bv_map
    bv_title = _TSC_BV_TITLE_CACHE

    txt_files = sorted(glob.glob(str(base / "tsc txt/**/*.txt"), recursive=True))
    random.Random(44).shuffle(txt_files)  # Interleave all 8 categories (Animation..Music)
    idx = 0
    for tf in txt_files:
        m = re.search(r"_(BV[0-9A-Za-z]+)\.txt$", tf)
        title = bv_title.get(m.group(1), "") if m else ""
        seen_dm: set[str] = set()
        emitted = 0
        prev_dm = title
        try:
            with open(tf, "r", encoding="utf-8", errors="replace") as f:
                for ln in f:
                    if "\t" not in ln:
                        continue
                    dm = ln.split("\t", 1)[1].strip()
                    if dm == "comment" or len(dm) < 4 or len(RE_HANZI.findall(dm)) < 3:
                        continue
                    if dm in seen_dm:
                        continue
                    seen_dm.add(dm)
                    yield ("bili_tsc", idx, prev_dm[-110:], dm, 1, False)
                    prev_dm = f"{title}\n{dm}" if title else dm
                    idx += 1
                    emitted += 1
                    if emitted >= 25:
                        break
        except Exception:
            continue


def gen_bili_midsummra() -> Iterator[tuple[str, int, str, str, int, bool]]:
    p = RAW_COMM_DIR / "bilibili/midsummra/bilibili.csv"
    seen_cmts: set[str] = set()
    idx = 0
    with open(p, "r", encoding="utf-8-sig", errors="replace") as f:
        for row in csv.DictReader(f):
            msg = (row.get("message") or "").strip()
            if len(msg) < 6:
                continue
            fp = msg[:40]
            if fp in seen_cmts:
                continue
            if len(seen_cmts) < 1200000:
                seen_cmts.add(fp)
            n_t = 2 if len(msg) >= 24 else 1
            yield ("bili_mid", idx, "", msg, n_t, False)
            idx += 1


def gen_xhs_small() -> Iterator[tuple[str, int, str, str, int, bool]]:
    idx = 0
    for fn in ["train.jsonl", "validation.jsonl", "test.jsonl"]:
        p = RAW_COMM_DIR / "xiaohongshu/coreywoo27" / fn
        if p.exists():
            with open(p, "r", encoding="utf-8", errors="replace") as f:
                for line in f:
                    try:
                        o = json.loads(line)
                    except Exception:
                        continue
                    inp = (o.get("input") or "").strip()
                    out = (o.get("output") or "").strip()
                    if len(out) >= 3:
                        yield ("coreywoo27", idx, inp, out, 1, False)
                        idx += 1
    seen_posts: set[str] = set()
    for p_str in [
        str(RAW_COMM_DIR / "xiaohongshu/veylann/train_pairs.json"),
        str(RAW_COMM_DIR / "xiaohongshu/veylann/train_pairs_new.jsonl"),
    ]:
        if not os.path.exists(p_str):
            continue
        if p_str.endswith(".json"):
            items = json.load(open(p_str, "r", encoding="utf-8", errors="replace"))
        else:
            items = [json.loads(ln) for ln in open(p_str, "r", encoding="utf-8", errors="replace") if ln.strip()]
        for o in items:
            convs = o.get("conversations") or []
            if len(convs) >= 2:
                h = (convs[0].get("value") or "").strip()
                g = (convs[1].get("value") or "").strip()
                if h and h[:50] not in seen_posts:
                    seen_posts.add(h[:50])
                    yield ("veylann", idx, "", h, 3, False)
                    idx += 1
                if g:
                    yield ("veylann", idx, h[:120], g, 2, False)
                    idx += 1
    p_coig = RAW_COMM_DIR / "xiaohongshu/coig_xhs/xhs/xhs.jsonl"
    if p_coig.exists():
        with open(p_coig, "r", encoding="utf-8", errors="replace") as f:
            for line in f:
                try:
                    o = json.loads(line)
                except Exception:
                    continue
                out = (o.get("output") or "").strip()
                if len(out) >= 12 and "免费送" not in out:
                    yield ("coig_xhs", idx, "", out, 4, False)
                    idx += 1


def gen_xhs_cucen() -> Iterator[tuple[str, int, str, str, int, bool]]:
    seen: set[str] = set()
    idx = 0
    for p in sorted(glob.glob(str(RAW_COMM_DIR / "xiaohongshu/cucen066/data/*/Comments-*.csv"))):
        try:
            with open(p, "r", encoding="utf-8-sig", errors="replace") as f:
                for row in csv.DictReader(f):
                    c = (row.get("content") or "").strip()
                    c = re.sub(r"(?:捂脸|偷笑|笑哭|赞|破涕为笑|皱眉){2,}", "", c).strip()
                    if len(c) < 5 or c[:40] in seen:
                        continue
                    seen.add(c[:40])
                    yield ("xhs_cucen", idx, "", c, 2 if len(c) >= 24 else 1, False)
                    idx += 1
        except Exception:
            continue


def gen_xhs_rednote_vibe() -> Iterator[tuple[str, int, str, str, int, bool]]:
    f_h = RAW_COMM_DIR / "xiaohongshu/rednote_vibe_human.jsonl"
    f_e = RAW_COMM_DIR / "xiaohongshu/rednote_vibe_exploring.jsonl"
    iters = [open(str(p), "r", encoding="utf-8", errors="replace") for p in (f_h, f_e) if p.exists()]
    idx = 0
    while iters:
        nxt = []
        for f in iters:
            try:
                line = next(f)
            except StopIteration:
                f.close()
                continue
            nxt.append(f)
            try:
                o = json.loads(line)
            except Exception:
                continue
            title = (o.get("note_title") or "").strip()
            desc = (o.get("desc") or "").strip()
            if len(desc) >= 8:
                yield ("xhs_vibe", idx, title, desc, 4, False)
                idx += 1
        iters = nxt


def gen_xhs_qilin_search() -> Iterator[tuple[str, int, str, str, int, bool]]:
    idx = 0
    seen_q: set[str] = set()
    for sp in [
        RAW_COMM_DIR / "xiaohongshu/qilin/search_train/train-00000-of-00001.parquet",
        RAW_COMM_DIR / "xiaohongshu/qilin/search_test/train-00000-of-00001.parquet",
    ]:
        if sp.exists():
            tbl = pq.read_table(sp, columns=["query"])
            for q in tbl["query"].to_pylist():
                if q and q not in seen_q and len(q) >= 3:
                    seen_q.add(q)
                    yield ("xhs_qilin_q", idx, "", q, 1, False)
                    idx += 1


def gen_xhs_qilin_notes() -> Iterator[tuple[str, int, str, str, int, bool]]:
    idx = 0
    for np_file in sorted(glob.glob(str(RAW_COMM_DIR / "xiaohongshu/qilin/notes/*.parquet"))):
        pf = pq.ParquetFile(np_file)
        for rg in range(pf.num_row_groups):
            tbl = pf.read_row_group(rg, columns=["note_title", "note_content", "commercial_flag"])
            titles = tbl["note_title"].to_pylist()
            contents = tbl["note_content"].to_pylist()
            flags = tbl["commercial_flag"].to_pylist()
            for t, c, fl in zip(titles, contents, flags):
                if fl and float(fl) > 0:
                    continue
                t_s = (t or "").strip()
                c_s = (c or "").strip()
                if len(c_s) < 8:
                    continue
                yield ("xhs_qilin", idx, t_s, c_s, 4 if len(c_s) >= 80 else 2, False)
                idx += 1


def gen_douban_wang_king() -> Iterator[tuple[str, int, str, str, int, bool]]:
    p = RAW_COMM_DIR / "douban/wang_king/chinese_movie_reviews_datasets.jsonl"
    idx = 0
    with open(p, "r", encoding="utf-8", errors="replace") as f:
        for line in f:
            try:
                o = json.loads(line)
            except Exception:
                continue
            txt = (o.get("content") or "").replace("\\/", "/").strip()
            if len(txt) >= 8:
                yield ("db_wang", idx, "", txt, 2, False)
                idx += 1


def gen_douban_dirtycomputer() -> Iterator[tuple[str, int, str, str, int, bool]]:
    p = RAW_COMM_DIR / "douban/dirtycomputer/all_movies_with_id.csv"
    seen: set[str] = set()
    idx = 0
    with open(p, "r", encoding="utf-8-sig", errors="replace") as f:
        for row in csv.DictReader(f):
            cmt = (row.get("Comment") or "").strip()
            if len(cmt) < 8:
                continue
            fp = cmt[:45]
            if fp in seen:
                continue
            if len(seen) < 1500000:
                seen.add(fp)
            mv = (row.get("Movie_Name") or "").strip()
            pref = f"《{mv}》" if (mv and (idx % 2 == 0)) else ""
            n_t = 2 if len(cmt) >= 30 else 1
            yield ("db_movie", idx, pref, cmt, n_t, False)
            idx += 1


def gen_douban_dushu() -> Iterator[tuple[str, int, str, str, int, bool]]:
    p = RAW_COMM_DIR / "douban/douban_dushu_1.csv"
    seen: set[str] = set()
    idx = 0
    with open(p, "r", encoding="utf-8", errors="replace") as f:
        _ = f.readline()
        for line in f:
            parts = line.rstrip("\r\n").split("。")
            if len(parts) != 7:
                continue
            book, cmt = parts[1].strip(), parts[4].strip()
            if len(cmt) < 8:
                continue
            fp = cmt[:45]
            if fp in seen:
                continue
            if len(seen) < 1500000:
                seen.add(fp)
            pref = f"《{book}》" if (book and (idx % 2 == 0)) else ""
            n_t = 2 if len(cmt) >= 30 else 1
            yield ("db_dushu", idx, pref, cmt, n_t, True)
            idx += 1


def gen_tech_live() -> Iterator[tuple[str, int, str, str, int, bool]]:
    p = RAW_COMM_DIR / "scout_techforums_live.jsonl"
    idx = 0
    with open(p, "r", encoding="utf-8", errors="replace") as f:
        for line in f:
            try:
                o = json.loads(line)
            except Exception:
                continue
            title = (o.get("title") or "").strip()
            ctx = (o.get("ctx") or "").strip()
            txt = (o.get("text") or "").strip()
            pref = f"{title}\n{ctx}" if title and title not in ctx else (ctx or title)
            if len(txt) >= 6:
                n_t = 4 if len(txt) >= 100 else 2
                yield ("tech_live", idx, pref[:140], txt, n_t, False)
                idx += 1


def gen_tech_ruanyf_sf() -> Iterator[tuple[str, int, str, str, int, bool]]:
    idx = 0
    p_sf = RAW_COMM_DIR / "tech_forum/segmentfault/segmentfault_upvote5_clean.jsonl"
    if p_sf.exists():
        with open(p_sf, "r", encoding="utf-8", errors="replace") as f:
            for line in f:
                try:
                    o = json.loads(line)
                except Exception:
                    continue
                q = (o.get("instruction") or "").strip()
                a = (o.get("output") or "").strip()
                if len(a) >= 10:
                    yield ("segmentfault", idx, q[:120], a, 4, False)
                    idx += 1
    for md in sorted(glob.glob(str(RAW_COMM_DIR / "tech_forum/ruanyf_weekly/docs/issue-*.md"))):
        txt = open(md, "r", encoding="utf-8", errors="replace").read()
        if len(txt) >= 100:
            yield ("ruanyf", idx, "", txt, 8, False)
            idx += 1


def gen_tech_csdn() -> Iterator[tuple[str, int, str, str, int, bool]]:
    idx = 0
    for fn in ["csdn_2020_to_2023.jsonl", "csdn_from_2013.jsonl"]:
        p = RAW_COMM_DIR / "tech_forum/csdn" / fn
        if not p.exists():
            continue
        with open(p, "r", encoding="utf-8", errors="replace") as f:
            for line in f:
                try:
                    o = json.loads(line)
                except Exception:
                    continue
                q = (o.get("question") or "").strip()
                if len(q) >= 6:
                    yield ("csdn", idx, "", q, 1, False)
                    idx += 1
                for c in o.get("comments") or []:
                    ctxt = (c.get("content") or "").strip()
                    if len(ctxt) >= 8:
                        yield ("csdn", idx, q[:110], ctxt, 2, False)
                        idx += 1


def gen_tech_juejin() -> Iterator[tuple[str, int, str, str, int, bool]]:
    seen_ids: set[str] = set()
    idx = 0
    for p in sorted(glob.glob(str(RAW_COMM_DIR / "tech_forum/juejin/extracted/data/index_*.jsonl"))):
        with open(p, "r", encoding="utf-8", errors="replace") as f:
            for line in f:
                try:
                    obj = json.loads(line)
                except Exception:
                    continue
                for it in obj.get("data") or []:
                    info = (it.get("item_info") or {}).get("article_info") or {}
                    aid = str(info.get("article_id") or "")
                    if aid and aid in seen_ids:
                        continue
                    if aid:
                        seen_ids.add(aid)
                    title = (info.get("title") or "").strip()
                    brief = (info.get("brief_content") or "").rstrip("….").strip()
                    if len(brief) >= 12:
                        yield ("juejin", idx, title, brief, 2, False)
                        idx += 1


def gen_tech_mnbvc_epubs() -> Iterator[tuple[str, int, str, str, int, bool]]:
    files = [
        RAW_COMM_DIR / "tech_forum/mnbvc_epubs/data/52pojie/000.jsonl.gz",
        RAW_COMM_DIR / "tech_forum/mnbvc_epubs/data/ai-blogs-2022/000.jsonl.gz",
        RAW_COMM_DIR / "tech_forum/mnbvc_epubs/data/it-blogs-2023/000.jsonl.gz",
        RAW_COMM_DIR / "tech_forum/mnbvc_epubs/data/aliyun-dev/000.jsonl.gz",
        RAW_COMM_DIR / "tech_forum/mnbvc_epubs/data/aliyun-dev/001.jsonl.gz",
    ]
    idx = 0
    iters = [gzip.open(str(p), "rt", encoding="utf-8", errors="replace") for p in files if p.exists()]
    while iters:
        next_iters = []
        for f in iters:
            try:
                line = next(f)
            except StopIteration:
                f.close()
                continue
            next_iters.append(f)
            try:
                o = json.loads(line)
            except Exception:
                continue
            if o.get("是否重复文件"):
                continue
            title = (o.get("文件名") or "").strip()
            paras = []
            for para in o.get("段落") or []:
                if para.get("是否重复") or para.get("是否跨文件重复"):
                    continue
                txt = (para.get("内容") or "").strip()
                if len(txt) < 10:
                    continue
                hz = len(RE_HANZI.findall(txt))
                if hz / len(txt) >= 0.55:
                    paras.append(txt)
            if paras:
                doc = "\n".join(paras[:16])
                yield ("mnbvc_epub", idx, title[:80], doc, 5, False)
                idx += 1
        iters = next_iters


def gen_tech_mnbvc_forum() -> Iterator[tuple[str, int, str, str, int, bool]]:
    files = [
        RAW_COMM_DIR / "tech_forum/mnbvc_forum/forum/20230253/thuhole.20230253.3.论坛/thuhole_0.jsonl.gz",
        RAW_COMM_DIR / "tech_forum/mnbvc_forum/forum/20230253/thuhole.20230253.3.论坛/thuhole_1.jsonl.gz",
        RAW_COMM_DIR / "tech_forum/mnbvc_forum/forum/20230253/liwu.20230253.1.论坛/liwu_253874_com.jsonl.gz",
    ]
    idx = 0
    iters = [gzip.open(str(p), "rt", encoding="utf-8", errors="replace") for p in files if p.exists()]
    while iters:
        next_iters = []
        for f in iters:
            try:
                line = next(f)
            except StopIteration:
                f.close()
                continue
            next_iters.append(f)
            try:
                o = json.loads(line)
            except Exception:
                continue
            theme = (o.get("主题") or "").strip()
            replies = o.get("回复") or []
            prev = theme
            for r in replies[:12]:
                rt = (r.get("回复") or "").strip()
                if len(rt) >= 6:
                    yield ("mnbvc_forum", idx, prev[-120:], rt, 2 if len(rt) >= 35 else 1, False)
                    prev = f"{theme}\n{rt}" if theme else rt
                    idx += 1
        iters = next_iters


def gen_tech_v2ex_topics(topics_map: dict[int, str]) -> Iterator[tuple[str, int, str, str, int, bool]]:
    idx = 0
    for _, ttxt in topics_map.items():
        if len(ttxt) >= 12:
            yield ("v2ex_topic", idx, "", ttxt, 3, False)
            idx += 1


def gen_tech_v2ex_replies(topics_map: dict[int, str]) -> Iterator[tuple[str, int, str, str, int, bool]]:
    idx = 0
    p_rep = RAW_COMM_DIR / "tech_forum/v2ex/v2ex_replies.jsonl.gz"
    with gzip.open(str(p_rep), "rt", encoding="utf-8", errors="replace") as f:
        for line in f:
            try:
                o = json.loads(line)
            except Exception:
                continue
            txt = (o.get("content") or "").strip()
            if len(txt) < 6:
                continue
            pref = topics_map.get(int(o.get("topic_id") or 0), "")
            yield ("v2ex_reply", idx, pref, txt, 2 if len(txt) >= 35 else 1, False)
            idx += 1


# ---------------- Shared Context Loading ----------------


def load_shared_maps() -> tuple[dict[int, str], set[int], dict[str, str], dict[int, str]]:
    print("[LOAD] Loading Tieba threads, Comment-Robert posts, V2EX topics...", flush=True)
    tieba_threads: dict[int, str] = {}
    tieba_tids: set[int] = set()
    p_th = RAW_COMM_DIR / "tieba/kris_tieba/shards/threads/part-00000.jsonl.zst"
    for obj in iter_zst_jsonl(str(p_th)):
        tid = int(obj.get("tid") or 0)
        tieba_tids.add(tid)
        title = (obj.get("title") or "").strip()
        txt = (obj.get("text") or "").strip()
        comb = f"{title}\n{txt}".strip() if txt and txt != "." else title
        if comb:
            tieba_threads[tid] = comb[:140]

    cr_posts: dict[str, str] = {}
    p_cr = RAW_COMM_DIR / "weibo/comment_robert/Posts.json"
    if p_cr.exists():
        for obj in iter_json_array(str(p_cr)):
            mid = obj.get("mblogid")
            c = (obj.get("content") or "").strip()
            if mid and c:
                cr_posts[mid] = c[:140]

    v2ex_topics: dict[int, str] = {}
    p_v2 = RAW_COMM_DIR / "tech_forum/v2ex/v2ex_topic.jsonl.gz"
    with gzip.open(str(p_v2), "rt", encoding="utf-8", errors="replace") as f:
        for line in f:
            try:
                o = json.loads(line)
            except Exception:
                continue
            tid = int(o.get("id") or 0)
            title = (o.get("title") or "").strip()
            content = (o.get("content") or "").strip()
            comb = f"{title}\n{content}".strip() if content else title
            if tid and comb:
                v2ex_topics[tid] = comb[:140]

    print(
        f"[LOAD DONE] tieba_threads={len(tieba_threads)}, cr_posts={len(cr_posts)}, v2ex_topics={len(v2ex_topics)}",
        flush=True,
    )
    return tieba_threads, tieba_tids, cr_posts, v2ex_topics


def build_platform_streams(
    tieba_threads: dict[int, str],
    tieba_tids: set[int],
    cr_posts: dict[str, str],
    v2ex_topics: dict[int, str],
) -> dict[str, list[tuple[str, int, Iterator]]]:
    return {
        "tieba": [
            ("kangya", 1, gen_tieba_kangyabeiguo()),
            ("ruozhiba_raw", 1, gen_tieba_ruozhiba(tieba_tids)),
            ("kris_tieba", 4, gen_tieba_kris(tieba_threads)),
        ],
        "weibo": [
            ("wb_hot", 2, gen_weibo_hotsearch()),
            ("wb_hreyu", 1, gen_weibo_hreyulog()),
            ("wb_deepeye", 1, gen_weibo_deepeye()),
            ("wb_comap", 3, gen_weibo_comap()),
            ("wb_robert", 3, gen_weibo_robert(cr_posts)),
            ("wb_m4r", 1, gen_weibo_m4rque2()),
        ],
        "bilibili": [
            ("bili_live", 1, gen_bili_live()),
            ("insttrans", 1, gen_bili_insttrans()),
            ("bili_wybxc", 1, gen_bili_wybxc()),
            ("bili_tsc", 3, gen_bili_tsc()),
            ("bili_mid", 4, gen_bili_midsummra()),
        ],
        "xiaohongshu": [
            ("xhs_small", 1, gen_xhs_small()),
            ("xhs_cucen", 1, gen_xhs_cucen()),
            ("xhs_vibe", 2, gen_xhs_rednote_vibe()),
            ("xhs_qilin_q", 1, gen_xhs_qilin_search()),
            ("xhs_qilin", 4, gen_xhs_qilin_notes()),
        ],
        "douban": [
            ("db_wang", 1, gen_douban_wang_king()),
            ("db_movie", 3, gen_douban_dirtycomputer()),
            ("db_dushu", 3, gen_douban_dushu()),
        ],
        "tech_forum": [
            ("tech_live", 1, gen_tech_live()),
            ("ruanyf_sf", 1, gen_tech_ruanyf_sf()),
            ("csdn", 1, gen_tech_csdn()),
            ("juejin", 1, gen_tech_juejin()),
            ("mnbvc_epub", 2, gen_tech_mnbvc_epubs()),
            ("mnbvc_forum", 2, gen_tech_mnbvc_forum()),
            ("v2ex_topic", 1, gen_tech_v2ex_topics(v2ex_topics)),
            ("v2ex_reply", 3, gen_tech_v2ex_replies(v2ex_topics)),
        ],
    }


def round_robin_platform(
    sub_list: list[tuple[str, int, Iterator]],
) -> Iterator[tuple[str, int, str, str, int, bool]]:
    active = [[name, w, it] for name, w, it in sub_list]
    while active:
        nxt = []
        for entry in active:
            _, w, it = entry
            exhausted = False
            for _ in range(w * 20):
                try:
                    yield next(it)
                except StopIteration:
                    exhausted = True
                    break
            if not exhausted:
                nxt.append(entry)
        active = nxt


# ---------------- Eval Set Generation ----------------


def build_eval_set_worker(
    init_dir: str,
    max_len: int,
    seed: int,
    eval_candidates: dict[str, list[tuple[str, int, str, str, bool]]],
    eval_out_path: str,
) -> dict[str, Any]:
    _init_worker(init_dir, max_len, seed)
    rng = random.Random(seed + 2026)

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
    used_fps: list[str] = []

    for plat in PLATFORMS:
        cands = eval_candidates[plat]
        rng.shuffle(cands)
        k = 0
        seen_sub_out: set[str] = set()
        for _, _, ctx_pref, body_txt, restore_p in cands:
            if k >= 100:
                break
            pairs = extract_pairs(
                plat,
                ctx_pref,
                body_txt,
                n_target=1,
                rng=rng,
                p_empty_ctx=0.07,
                restore_punct=restore_p,
            )
            for ctx, out_s in pairs:
                if out_s in seen_sub_out:
                    continue
                mode = pick_eval_mode(out_s, k)
                enc = encode_sample(plat, ctx, out_s, rng, forced_mode=mode)
                if enc is not None:
                    _, final_mode, _, _, _, py_raw = enc
                    eval_rows.append(
                        {
                            "source": plat,
                            "mode": final_mode,
                            "ctx": ctx,
                            "py_raw": py_raw,
                            "out": out_s,
                        }
                    )
                    source_counts[plat] += 1
                    mode_counts[final_mode] += 1
                    seen_sub_out.add(out_s)
                    used_fps.append(doc_fingerprint(body_txt))
                    k += 1
                    break

    assert len(eval_rows) == 600, f"Expected 600 eval rows, got {len(eval_rows)}: {source_counts}"
    rng.shuffle(eval_rows)

    os.makedirs(os.path.dirname(eval_out_path), exist_ok=True)
    tmp = eval_out_path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        for r in eval_rows:
            f.write(json.dumps(r, ensure_ascii=False) + "\n")
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, eval_out_path)

    summary = {
        "total": len(eval_rows),
        "source_counts": dict(source_counts),
        "mode_counts": dict(mode_counts),
        "empty_ctx": sum(1 for r in eval_rows if not r["ctx"]),
    }
    print(f"[EVAL COMMUNITY] Written {eval_out_path}: {summary}", flush=True)
    return {"summary": summary, "fps": used_fps}


# ---------------- Worker Chunk Processing ----------------


def _process_chunk(
    chunk: tuple[str, list[tuple[str, int, str, str, int, bool]]],
) -> tuple[str, list[tuple[str, str, list[int], int, int]]]:
    plat, items = chunk
    salt = PLATFORMS.index(plat) + 10
    out_rows: list[tuple[str, str, list[int], int, int]] = []
    for _, idx, ctx_pref, body_txt, n_target, restore_p in items:
        rng = random.Random(_W.seed ^ (idx * 1000003 + salt * 131))
        pairs = extract_pairs(
            plat,
            ctx_pref,
            body_txt,
            n_target=n_target,
            rng=rng,
            p_empty_ctx=0.07,
            restore_punct=restore_p,
        )
        for ctx, out_s in pairs:
            enc = encode_sample(plat, ctx, out_s, rng)
            if enc is not None:
                sg, mode, input_ids, out_start, seq_len, _ = enc
                out_rows.append((sg, mode, input_ids, out_start, seq_len))
    return plat, out_rows


# ---------------- Atomic Shard Writing & Verification ----------------


def write_shard_atomic(
    rows: list[tuple[str, str, list[int], int, int]],
    shard_idx: int,
    rng: random.Random,
    local_dir: str,
    drive_dir: str | None,
) -> tuple[str, int, int, Counter[str], Counter[str]]:
    rng.shuffle(rows)
    shard_name = f"shard_{shard_idx:03d}.parquet"
    local_dst = os.path.join(local_dir, shard_name)
    local_tmp = local_dst + ".tmp"

    table = pa.table(
        {
            "input_ids": pa.array([r[2] for r in rows], type=pa.list_(pa.int32())),
            "out_start": pa.array([r[3] for r in rows], type=pa.int16()),
            "seq_len": pa.array([r[4] for r in rows], type=pa.int16()),
        },
        schema=PARQUET_SCHEMA,
    )

    os.makedirs(local_dir, exist_ok=True)
    pq.write_table(table, local_tmp, compression="zstd")
    os.replace(local_tmp, local_dst)

    if drive_dir:
        drive_dst = os.path.join(drive_dir, shard_name)
        drive_tmp = drive_dst + ".tmp"
        os.makedirs(drive_dir, exist_ok=True)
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


def verify_shards(init_dir: str, shard_names: list[str], local_dir: str) -> None:
    with open(os.path.join(init_dir, "init_meta.json"), "r", encoding="utf-8") as f:
        meta = json.load(f)
    out_id = int(meta["special_token_ids"]["out"])
    eos_id = int(meta["special_token_ids"]["eos"])
    tokenizer = AutoTokenizer.from_pretrained(init_dir)

    rng = random.Random(2026)
    check_shards = (
        shard_names
        if len(shard_names) <= 4
        else [shard_names[0], shard_names[len(shard_names) // 2], shard_names[-1]]
    )
    for name in check_shards:
        p = os.path.join(local_dir, name)
        t = pq.read_table(p, columns=["input_ids", "out_start", "seq_len"])
        ids_col = t["input_ids"].to_pylist()
        out_col = t["out_start"].to_pylist()
        len_col = t["seq_len"].to_pylist()
        for si in rng.sample(range(len(ids_col)), min(100, len(ids_col))):
            seq = ids_col[si]
            os_pos = int(out_col[si])
            sl = int(len_col[si])
            assert len(seq) == sl <= 256, f"Bad seq_len in {name}: {len(seq)} vs {sl}"
            assert seq[os_pos - 1] == out_id, f"Missing out_id at {os_pos-1} in {name}"
            assert seq[-1] == eos_id, f"Missing eos_id at end in {name}"
            target_txt = tokenizer.decode(seq[os_pos:-1], skip_special_tokens=True)
            assert len(target_txt.strip()) >= 1, f"Empty target decoded in {name}"
        if name == check_shards[0]:
            for si in rng.sample(range(len(ids_col)), min(6, len(ids_col))):
                seq = ids_col[si]
                os_pos = int(out_col[si])
                print(
                    f"  [VERIFY {name}] full={tokenizer.decode(seq, skip_special_tokens=False)!r} | "
                    f"out={tokenizer.decode(seq[os_pos:-1], skip_special_tokens=True)!r}",
                    flush=True,
                )


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--workers", type=int, default=4)
    parser.add_argument("--shard_size", type=int, default=200000)
    parser.add_argument("--start_shard_idx", type=int, default=100)
    parser.add_argument("--per_platform_target", type=int, default=480000)
    parser.add_argument("--max_len", type=int, default=256)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--smoke_test", action="store_true")
    args = parser.parse_args()

    init_dir = LOCAL_INIT_DIR if os.path.isdir(LOCAL_INIT_DIR) else DRIVE_INIT_DIR
    if args.smoke_test:
        local_dir = "/tmp/smoke_comm_shards"
        drive_dir = None
        eval_out_path = "/tmp/smoke_eval_community.jsonl"
        stats_out_path = "/tmp/smoke_community_stats.json"
        shutil.rmtree(local_dir, ignore_errors=True)
        args.per_platform_target = 1000
        args.shard_size = 3000
    else:
        local_dir = LOCAL_SHARDS_DIR
        drive_dir = DRIVE_SHARDS_DIR
        eval_out_path = EVAL_COMM_PATH
        stats_out_path = COMM_STATS_PATH
        os.makedirs(local_dir, exist_ok=True)
        os.makedirs(drive_dir, exist_ok=True)
        os.makedirs(os.path.dirname(stats_out_path), exist_ok=True)
        for d in (local_dir, drive_dir):
            for p in glob.glob(os.path.join(d, "shard_*.parquet*")):
                bn = os.path.basename(p)
                m = re.match(r"shard_(\d+)\.parquet", bn)
                if m and int(m.group(1)) >= args.start_shard_idx:
                    os.remove(p)

    t0 = time.time()
    tieba_threads, tieba_tids, cr_posts, v2ex_topics = load_shared_maps()

    # Step 1: Collect stratified eval candidates first (disjoint modulo holdout)
    eval_streams = build_platform_streams(tieba_threads, tieba_tids, cr_posts, v2ex_topics)
    eval_cands: dict[str, list[tuple[str, int, str, str, bool]]] = {p: [] for p in PLATFORMS}
    for plat in PLATFORMS:
        for _, _, it in eval_streams[plat]:
            taken = 0
            for s_name, idx, ctx_pref, body_txt, _, restore_p in it:
                if is_eval_slot(s_name, idx):
                    eval_cands[plat].append((s_name, idx, ctx_pref, body_txt, restore_p))
                    taken += 1
                    if taken >= 120:
                        break
        print(f"[EVAL PRE] {plat}: {len(eval_cands[plat])} candidates", flush=True)

    ctx_mp = mp.get_context("spawn")
    with ctx_mp.Pool(processes=1) as p_eval:
        eval_res = p_eval.apply(
            build_eval_set_worker,
            (init_dir, args.max_len, args.seed, eval_cands, eval_out_path),
        )
    eval_summary = eval_res["summary"]
    eval_fps = set(eval_res["fps"])

    # Step 2: Build balanced shard_100+ from disjoint training streams with bounded in-flight tasks
    train_streams = build_platform_streams(tieba_threads, tieba_tids, cr_posts, v2ex_topics)
    plat_iters = {plat: round_robin_platform(train_streams[plat]) for plat in PLATFORMS}
    done_plats: set[str] = set()
    plat_counts: Counter[str] = Counter()

    def pull_batch(plat: str, batch_size: int = 350) -> list[tuple[str, int, str, str, int, bool]]:
        batch: list[tuple[str, int, str, str, int, bool]] = []
        it = plat_iters[plat]
        while len(batch) < batch_size:
            try:
                item = next(it)
            except StopIteration:
                done_plats.add(plat)
                break
            s_name, idx, _, body_txt, _, _ = item
            if is_eval_slot(s_name, idx):
                continue
            if doc_fingerprint(body_txt) in eval_fps:
                continue
            batch.append(item)
        return batch

    print(
        f"[BUILD COMMUNITY] workers={args.workers}, shard_size={args.shard_size}, "
        f"start_shard_idx={args.start_shard_idx}, per_platform_target={args.per_platform_target}, "
        f"smoke={args.smoke_test}",
        flush=True,
    )

    shard_rng = random.Random(args.seed + 50000)
    buffer: list[tuple[str, str, list[int], int, int]] = []
    comm_shards: list[str] = []
    comm_samples = 0
    comm_tokens = 0
    comm_sources: Counter[str] = Counter()
    comm_modes: Counter[str] = Counter()
    next_shard_idx = args.start_shard_idx

    plat_idx = 0
    max_inflight = max(4, args.workers * 2)
    inflight: list[tuple[str, Any]] = []

    with ctx_mp.Pool(
        processes=args.workers,
        initializer=_init_worker,
        initargs=(init_dir, args.max_len, args.seed),
    ) as pool:
        while len(done_plats) < len(PLATFORMS) or inflight:
            # Fill bounded in-flight queue round-robin across active platforms
            attempts = 0
            while len(inflight) < max_inflight and len(done_plats) < len(PLATFORMS) and attempts < len(PLATFORMS) * 2:
                plat = PLATFORMS[plat_idx % len(PLATFORMS)]
                plat_idx += 1
                attempts += 1
                if plat in done_plats:
                    continue
                batch = pull_batch(plat)
                if batch:
                    inflight.append((plat, pool.apply_async(_process_chunk, ((plat, batch),))))

            if not inflight:
                break

            still_pending = []
            completed_any = False
            for p_name, async_res in inflight:
                if not async_res.ready():
                    still_pending.append((p_name, async_res))
                    continue
                completed_any = True
                plat, rows = async_res.get()
                if rows and plat_counts[plat] < args.per_platform_target:
                    rem = args.per_platform_target - plat_counts[plat]
                    if len(rows) > rem:
                        rows = rows[:rem]
                    plat_counts[plat] += len(rows)
                    buffer.extend(rows)
                if plat_counts[plat] >= args.per_platform_target:
                    done_plats.add(plat)

                while len(buffer) >= args.shard_size + (args.shard_size // 2):
                    shard_rng.shuffle(buffer)
                    to_write = buffer[: args.shard_size]
                    buffer = buffer[args.shard_size :]
                    s_name, n_rows, n_tok, s_cnt, m_cnt = write_shard_atomic(
                        to_write, next_shard_idx, shard_rng, local_dir, drive_dir
                    )
                    next_shard_idx += 1
                    comm_shards.append(s_name)
                    comm_samples += n_rows
                    comm_tokens += n_tok
                    comm_sources.update(s_cnt)
                    comm_modes.update(m_cnt)
                    print(
                        f"[COMM] Wrote {s_name} ({n_rows} rows) | cum={comm_samples} "
                        f"elapsed={time.time()-t0:.1f}s sources={dict(comm_sources)}",
                        flush=True,
                    )

            inflight = still_pending
            if not completed_any:
                time.sleep(0.05)

    while buffer:
        take = min(args.shard_size, len(buffer))
        if len(buffer) > args.shard_size:
            shard_rng.shuffle(buffer)
        to_write = buffer[:take]
        buffer = buffer[take:]
        s_name, n_rows, n_tok, s_cnt, m_cnt = write_shard_atomic(
            to_write, next_shard_idx, shard_rng, local_dir, drive_dir
        )
        next_shard_idx += 1
        comm_shards.append(s_name)
        comm_samples += n_rows
        comm_tokens += n_tok
        comm_sources.update(s_cnt)
        comm_modes.update(m_cnt)
        print(
            f"[COMM] Flushed {s_name} ({n_rows} rows) | cum={comm_samples} "
            f"elapsed={time.time()-t0:.1f}s",
            flush=True,
        )

    verify_shards(init_dir, comm_shards, local_dir)

    stats = {
        "shards": comm_shards,
        "next_shard_idx": next_shard_idx,
        "total_samples": comm_samples,
        "total_tokens": comm_tokens,
        "source_counts": dict(comm_sources),
        "mode_counts": dict(comm_modes),
        "eval_summary": eval_summary,
    }
    tmp_st = stats_out_path + ".tmp"
    with open(tmp_st, "w", encoding="utf-8") as f:
        json.dump(stats, f, ensure_ascii=False, indent=2)
    os.replace(tmp_st, stats_out_path)

    print(
        f"[COMMUNITY DONE] shards={len(comm_shards)} total_samples={comm_samples} "
        f"total_tokens={comm_tokens} sources={dict(comm_sources)} "
        f"modes={dict(comm_modes)} elapsed={time.time()-t0:.1f}s",
        flush=True,
    )


if __name__ == "__main__":
    main()
