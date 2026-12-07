#!/usr/bin/env python3
"""Build Phase 3 ACG & Proper-Noun weighted shards + held-out eval_set_acg_proper.jsonl.

Strictly CPU-only (`CUDA_VISIBLE_DEVICES=""`) and worker-capped (`<= 4`) so
concurrent GPU training on pinyin-gpu experiences zero contention.
"""

from __future__ import annotations

import os

os.environ["CUDA_VISIBLE_DEVICES"] = ""
os.environ.setdefault("TOKENIZERS_PARALLELISM", "false")
os.environ.setdefault("HF_HUB_DISABLE_IMPLICIT_TOKEN", "1")

import argparse
import glob
import html
import json
import math
import multiprocessing as mp
import random
import re
import shutil
import sys
import time
from collections import Counter, defaultdict
from pathlib import Path
from typing import Any

import opencc
import pyarrow as pa
import pyarrow.parquet as pq
import pypinyin
from datasets import load_dataset
from pypinyin import Style
from transformers import AutoTokenizer

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, SCRIPT_DIR)

from pinyin_utils import (
    _jianpin_abbrev,
    build_pinyin_token_ids,
    get_pinyin_vocab,
    load_pinyin_dicts,
    text_to_pinyin_str,
)

RAW_LEX_DIR = Path("/content/work/lexicon_raw")
LOCAL_INIT_DIR = "/content/work/init_model"
DRIVE_INIT_DIR = "/content/drive/MyDrive/pinyin_llm/init_model"
CORE_SHARDS_DIR = "/content/work/dataset_shards"

LOCAL_PHASE3_DIR = "/content/work/phase3_shards"
DRIVE_PHASE3_DIR = "/content/drive/MyDrive/pinyin_llm/phase3_shards"
EVAL_ACG_PATH = "/content/drive/MyDrive/pinyin_llm/eval_set_acg_proper.jsonl"
EVAL_CORE_PATH = "/content/drive/MyDrive/pinyin_llm/eval_set.jsonl"
EVAL_COMM_PATH = "/content/drive/MyDrive/pinyin_llm/eval_set_community.jsonl"

PARQUET_SCHEMA = pa.schema(
    [
        ("input_ids", pa.list_(pa.int32())),
        ("out_start", pa.int16()),
        ("seq_len", pa.int16()),
        ("loss_weight", pa.float32()),
    ]
)

# ---------------- Regexes & Constants ----------------

RE_COMMENT = re.compile(r"<!--[\s\S]*?-->")
RE_REF_FULL = re.compile(r"<ref\b[^>]*>[\s\S]*?</ref>", re.I)
RE_REF_SELF = re.compile(r"<ref\b[^>]*/\s*>", re.I)
RE_STYLE_SCRIPT = re.compile(
    r"<(?:style|script|gallery|poem|pre|code|syntaxhighlight)\b[^>]*>[\s\S]*?</(?:style|script|gallery|poem|pre|code|syntaxhighlight)>",
    re.I,
)
RE_BR = re.compile(r"<br\s*/?>", re.I)
RE_HTML_TAG = re.compile(r"</?[a-zA-Z][^>]{0,200}>")
RE_KANA = re.compile(r"[\u3040-\u309f\u30a0-\u30ff]")
RE_HANZI = re.compile(r"[\u4e00-\u9fff]")
RE_PURE_HANZI = re.compile(r"^[\u4e00-\u9fff]+$")
RE_VALID_RUN = re.compile(r"[\u4e00-\u9fffA-Za-z0-9]+")
RE_VALID_OUT = re.compile(r"^[\u4e00-\u9fffA-Za-z0-9]+$")
RE_LONG_ASCII_OR_DIGITS = re.compile(r"[A-Za-z]{8,}|[0-9]{6,}")
RE_VALID_PY = re.compile(r"^[a-z0-9]+$")
RE_SYL = re.compile(r"^[a-z]{1,6}$")
RE_ZHWIKI_NOISY = re.compile(
    r"^(?:第[一二三四五六七八九十百千万零两]+|[零一二三四五六七八九十]+年|[一二三四五六七八九十]+月|[一二三四五六七八九十]+日|"
    r"[的了着在把被从向往跟和与及])"
)
RE_BAD_FRAG_PREFIX = re.compile(r"^[的了着地得]")

TEXT_WRAPPER_TPLS = {
    "黑幕", "heimu", "jk", "del", "blur", "mask", "h", "w", "s", "u", "b", "i",
    "big", "small", "sup", "sub", "em", "strong", "吐槽", "tsukkomi", "note", "注",
    "cquote", "quote", "rquote", "zh", "nowiki", "str", "dead",
}
RUBY_TPLS = {"ruby", "rubyh", "phototrans", "rubyn"}
COLOR_TPLS = {"color", "colour", "bg-color", "background", "bg", "font"}
SKIP_TPLS = {
    "cj", "lyrics", "lyricskai", "bilibilivideo", "acfunvideo", "neteasemusic",
    "不完整", "到维基百科", "到伪基百科", "急需改进", "施工中", "求翻译", "隐藏目录",
    "消歧义", "disambig", "标题替换", "长期关注及更新", "剧透提醒", "剧透", "clear",
    "暂定标题", "经典人物列表提醒", "小写标题", "图片外链", "info", "main",
}
BAD_NS_PREFIXES = (
    "分类:", "category:", "file:", "image:", "图像:", "文件:", "media:", "媒体:",
    "special:", "user:", "template:", "help:", "wikipedia:", "维基百科:", "萌娘百科:",
    "module:", "模块:", "talk:", "讨论:",
)
STOP_SECTIONS = re.compile(
    r"^={2,}\s*(?:外部链接|参考资料|参考文献|注释与外部链接|注释及外部链接|注释与参考资料|注释|参见|相关链接|外部连接|导航|相关条目)\s*={2,}\s*$"
)
SPAN_TOKEN_CHOICES = (1, 1, 2, 2, 2, 3, 3, 4, 5, 6)


# ---------------- MediaWiki Cleaner for Moegirlpedia ----------------


def strip_wiki_tables(s: str) -> str:
    out = []
    i = 0
    n = len(s)
    depth = 0
    while i < n:
        if s[i : i + 2] == "{|":
            depth += 1
            i += 2
        elif s[i : i + 2] == "|}" and depth > 0:
            depth -= 1
            i += 2
        else:
            if depth == 0:
                out.append(s[i])
            i += 1
    return "".join(out)


def split_top_level_pipes(inner: str) -> list[str]:
    parts = []
    cur = []
    sq = 0
    i = 0
    n = len(inner)
    while i < n:
        ch = inner[i]
        if inner[i : i + 2] == "[[":
            sq += 1
            cur.append("[[")
            i += 2
            continue
        if inner[i : i + 2] == "]]" and sq > 0:
            sq -= 1
            cur.append("]]")
            i += 2
            continue
        if ch == "|" and sq == 0:
            parts.append("".join(cur))
            cur = []
        else:
            cur.append(ch)
        i += 1
    parts.append("".join(cur))
    return parts


def _resolve_template(inner: str, title: str) -> str:
    parts = split_top_level_pipes(inner)
    name = parts[0].strip().lower()
    if not name or name.startswith("#"):
        return ""
    if name in ("pagename", "fullpagename", "basepagename"):
        return title
    if name in ("!", "-", "·", "•", "0"):
        return "|" if name == "!" else ""
    if (
        name in SKIP_TPLS
        or "infobox" in name
        or "信息" in name
        or "songbox" in name
        or "导航" in name
    ):
        return ""

    pos_args: list[str] = []
    kw_args: dict[str, str] = {}
    for p in parts[1:]:
        eq_idx = -1
        sq = 0
        for idx_c, ch in enumerate(p):
            if p[idx_c : idx_c + 2] == "[[":
                sq += 1
            elif p[idx_c : idx_c + 2] == "]]" and sq > 0:
                sq -= 1
            elif ch == "=" and sq == 0:
                eq_idx = idx_c
                break
        if eq_idx != -1:
            k = p[:eq_idx].strip().lower()
            v = p[eq_idx + 1 :].strip()
            kw_args[k] = v
        else:
            pos_args.append(p.strip())

    if "\n" in inner and len(kw_args) >= 2 and name not in ("hide", "折叠", "cquote", "quote", "rquote"):
        return ""

    if name in RUBY_TPLS:
        p1 = pos_args[0] if len(pos_args) >= 1 else ""
        p2 = pos_args[1] if len(pos_args) >= 2 else ""
        if p1 and RE_KANA.search(p1) and p2 and RE_HANZI.search(p2) and not RE_KANA.search(p2):
            return p2
        return p1

    if name in TEXT_WRAPPER_TPLS:
        for k in ("text", "内容", "1"):
            if k in kw_args and kw_args[k]:
                return kw_args[k]
        return pos_args[0] if pos_args else ""

    if name in COLOR_TPLS:
        if len(pos_args) >= 2:
            return pos_args[1]
        for k in ("text", "内容", "2"):
            if k in kw_args and kw_args[k]:
                return kw_args[k]
        return ""

    if name in ("coloredlink", "cl"):
        if len(pos_args) >= 3:
            page, disp = pos_args[1], pos_args[2]
            if RE_KANA.search(disp) and RE_HANZI.search(page) and not RE_KANA.search(page):
                return page
            return disp or page
        if len(pos_args) >= 2:
            return pos_args[1]
        return ""

    if name in ("hide", "折叠"):
        if "内容" in kw_args:
            return kw_args["内容"]
        if "content" in kw_args:
            return kw_args["content"]
        if len(pos_args) >= 2:
            return pos_args[1]
        return pos_args[0] if pos_args else ""

    if name in ("lang", "lang-ja", "lang-en", "lang-zh", "lj", "ja", "jpn", "en"):
        if name == "lang":
            return pos_args[1] if len(pos_args) >= 2 else (pos_args[0] if pos_args else "")
        return pos_args[0] if pos_args else ""

    return ""


def resolve_templates(s: str, title: str) -> str:
    pat = re.compile(r"\{\{([^{}]*)\}\}")
    for _ in range(10):
        new_s, cnt = pat.subn(lambda m: _resolve_template(m.group(1), title), s)
        s = new_s
        if cnt == 0:
            break
    s = re.sub(r"\{\{[\s\S]*?\}\}", "", s)
    return s


def _resolve_link(inner: str) -> str:
    low = inner.lstrip(":").strip().lower()
    for pref in BAD_NS_PREFIXES:
        if low.startswith(pref):
            return ""
    if "|" in inner:
        target, disp = inner.split("|", 1)
        target = target.lstrip(":").strip()
        disp = disp.strip()
        if RE_KANA.search(disp) and RE_HANZI.search(target) and not RE_KANA.search(target):
            return target
        return disp or target
    return inner.lstrip(":").strip()


def resolve_links(s: str) -> str:
    pat = re.compile(r"\[\[([^\[\]]*)\]\]")
    for _ in range(6):
        new_s, cnt = pat.subn(lambda m: _resolve_link(m.group(1)), s)
        s = new_s
        if cnt == 0:
            break
    return s


def clean_moegirl_article(title: str, raw_text: str, cc: opencc.OpenCC) -> tuple[str, str]:
    if not raw_text:
        return "", ""
    s = html.unescape(raw_text)
    s = cc.convert(s)
    title_s = cc.convert(title or "").strip()
    s = RE_COMMENT.sub("", s)
    s = RE_REF_FULL.sub("", s)
    s = RE_REF_SELF.sub("", s)
    s = RE_STYLE_SCRIPT.sub("", s)
    s = strip_wiki_tables(s)
    s = RE_BR.sub("\n", s)
    s = resolve_templates(s, title_s)
    s = resolve_links(s)
    s = re.sub(r"\[https?://\S+\s+([^\]]+)\]", r"\1", s)
    s = re.sub(r"\[https?://\S+\]", "", s)
    s = re.sub(r"https?://\S+|www\.\S+", "", s)
    s = RE_HTML_TAG.sub("", s)
    s = s.replace("'''", "").replace("''", "")
    s = re.sub(r"[（(][^()（）\n]*[\u3040-\u30ff]+[^()（）\n]*[)）]", "", s)
    s = re.sub(r"[（(]\s*[，,、；;：:\s]*[)）]", "", s)

    kept_lines: list[str] = []
    for ln in s.splitlines():
        ln = ln.strip()
        if not ln:
            continue
        if STOP_SECTIONS.match(ln):
            break
        m_hd = re.match(r"^={2,}\s*(.*?)\s*={2,}$", ln)
        if m_hd:
            hd = m_hd.group(1).strip()
            if hd and not RE_KANA.search(hd):
                kept_lines.append(hd)
            continue
        ln = re.sub(r"^\s*[*#:;]+\s*", "", ln).strip()
        if not ln or RE_KANA.search(ln):
            continue
        ln = re.sub(r"[ \t\u3000]+", " ", ln).strip()
        if len(RE_HANZI.findall(ln)) >= 2:
            kept_lines.append(ln)
    return title_s, "\n".join(kept_lines)


# ---------------- Pinyin & Encoding Helpers ----------------


def norm_syl(s: str) -> str:
    return re.sub(r"[^a-z0-9]", "", s.replace("ü", "v").lower())


def parse_dict_yaml(path: Path) -> list[tuple[str, str, int]]:
    entries: list[tuple[str, str, int]] = []
    in_body = False
    with open(path, "r", encoding="utf-8", errors="replace") as f:
        for line in f:
            s = line.rstrip("\r\n")
            if not in_body:
                if s == "...":
                    in_body = True
                continue
            if not s or s.startswith("#"):
                continue
            parts = s.split("\t")
            word = parts[0].strip()
            if not word:
                continue
            syl_raw = ""
            weight = 0
            if len(parts) >= 2:
                p1 = parts[1].strip()
                if p1.isdigit():
                    weight = int(p1)
                else:
                    syl_raw = p1
            if len(parts) >= 3:
                p2 = parts[2].strip()
                if p2.isdigit():
                    weight = int(p2)
            entries.append((word, syl_raw, weight))
    return entries


def align_word_syls(
    word: str, syl_raw: str, valid_syls: set[str]
) -> tuple[str, ...] | None:
    if not syl_raw:
        return None
    parts = [norm_syl(p) for p in syl_raw.split() if norm_syl(p)]
    if len(parts) != len(word):
        return None
    out = []
    for ch, sy in zip(word, parts):
        if "\u4e00" <= ch <= "\u9fff":
            if not RE_SYL.match(sy):
                return None
            if len(sy) >= 2 and sy not in valid_syls and sy not in ("lue", "nue"):
                if sy not in ("er", "ng", "hm", "hng", "m", "n"):
                    return None
            out.append(sy)
        elif ch.isascii() and ch.isalnum():
            out.append(ch.lower())
        else:
            return None
    return tuple(out)


def pypinyin_word_syls(word: str) -> tuple[str, ...] | None:
    items = pypinyin.lazy_pinyin(
        word, style=Style.NORMAL, v_to_u=False, errors=lambda x: ["\x00" + x]
    )
    if len(items) == len(word) and not any(it.startswith("\x00") for it in items):
        res = []
        for it in items:
            ns = norm_syl(it)
            if not ns:
                return None
            res.append(ns)
        return tuple(res)
    res = []
    for ch in word:
        if "\u4e00" <= ch <= "\u9fff":
            py = pypinyin.lazy_pinyin(ch, style=Style.NORMAL, v_to_u=False)
            ns = norm_syl(py[0]) if py else ""
            if not ns or not RE_SYL.match(ns):
                return None
            res.append(ns)
        elif ch.isascii() and ch.isalnum():
            res.append(ch.lower())
        else:
            return None
    return tuple(res)


def lexicon_entry_to_py_str(
    word: str, syls: tuple[str, ...], mode: str, rng: random.Random
) -> str:
    if mode == "full":
        return "".join(syls)
    if mode == "jianpin":
        out = []
        for ch, sy in zip(word, syls):
            if "\u4e00" <= ch <= "\u9fff":
                out.append(_jianpin_abbrev(sy, rng))
            else:
                out.append(sy)
        return "".join(out)
    if mode == "mixed":
        hz_indices = [i for i, ch in enumerate(word) if "\u4e00" <= ch <= "\u9fff"]
        if len(hz_indices) < 2:
            return "".join(syls)
        flags = [rng.random() < 0.5 for _ in hz_indices]
        if all(flags):
            flags[rng.randrange(len(flags))] = False
        elif not any(flags):
            flags[rng.randrange(len(flags))] = True
        flag_map = dict(zip(hz_indices, flags))
        out = []
        for i, (ch, sy) in enumerate(zip(word, syls)):
            if "\u4e00" <= ch <= "\u9fff" and flag_map[i]:
                out.append(_jianpin_abbrev(sy, rng))
            else:
                out.append(sy)
        return "".join(out)
    raise ValueError(f"Unsupported mode: {mode}")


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


def build_ctx(
    ctx_raw: str, out_s: str, rng: random.Random, p_empty: float
) -> str | None:
    if len(out_s) == 1:
        if not ctx_raw or len(ctx_raw) < 4:
            return None
        ctx = ctx_raw[-96:].lstrip()
        return ctx if len(ctx) >= 4 else None
    if not ctx_raw or len(ctx_raw) < 4 or rng.random() < p_empty:
        return ""
    ctx = ctx_raw[-96:].lstrip()
    return ctx if len(ctx) >= 4 else ""


def pick_mode_ctx(out_s: str, rng: random.Random) -> str:
    hz_cnt = len(RE_HANZI.findall(out_s))
    if hz_cnt < 2:
        return "jianpin" if rng.random() < 0.125 else "full"
    r = rng.random()
    if r < 0.125:
        return "jianpin"
    if r < 0.25:
        return "mixed"
    return "full"


def pick_mode_lex(out_s: str, rng: random.Random) -> str:
    hz_cnt = len(RE_HANZI.findall(out_s))
    if hz_cnt < 2:
        return "jianpin" if rng.random() < 0.12 else "full"
    r = rng.random()
    if r < 0.12:
        return "jianpin"
    if r < 0.20:
        return "mixed"
    return "full"


def pick_eval_mode(out_s: str, k: int) -> str:
    slot = k % 8
    if slot == 6:
        return "jianpin"
    if slot == 7 and len(RE_HANZI.findall(out_s)) >= 2:
        return "mixed"
    return "full"


# ---------------- Tokenizer Encoding ----------------


class _BackendTokAdapter:
    def __init__(self, backend_tok: Any) -> None:
        self._bt = backend_tok

    def encode(self, s: str, add_special_tokens: bool = False) -> list[int]:
        return self._bt.encode(s, add_special_tokens=add_special_tokens).ids


class _WorkerCtx:
    cc: opencc.OpenCC
    tokenizer: Any
    backend_tok: Any
    tok_adapter: _BackendTokAdapter
    syl_set: set[str]
    py_tok_to_id: dict[str, int]
    ctx_id: int
    py_id: int
    out_id: int
    eos_id: int
    max_len: int
    moegirl_terms: set[str]
    prefix2_lens: dict[str, tuple[int, ...]]
    lex_target_set: set[str]
    eval_out_set: set[str]
    eval_pairs_set: set[tuple[str, str]]
    seed: int


_W = _WorkerCtx()


def init_tok_ctx(init_dir: str, max_len: int) -> _WorkerCtx:
    load_pinyin_dicts()
    syl_set, _, _ = get_pinyin_vocab()
    with open(os.path.join(init_dir, "init_meta.json"), "r", encoding="utf-8") as f:
        meta = json.load(f)
    tokenizer = AutoTokenizer.from_pretrained(init_dir)
    ctx = _WorkerCtx()
    ctx.cc = opencc.OpenCC("t2s")
    ctx.tokenizer = tokenizer
    ctx.backend_tok = tokenizer._tokenizer
    ctx.tok_adapter = _BackendTokAdapter(ctx.backend_tok)
    ctx.syl_set = syl_set
    ctx.py_tok_to_id = meta["py_token_to_id"]
    ctx.ctx_id = int(meta["special_token_ids"]["ctx"])
    ctx.py_id = int(meta["special_token_ids"]["py"])
    ctx.out_id = int(meta["special_token_ids"]["out"])
    ctx.eos_id = int(meta["special_token_ids"]["eos"])
    ctx.max_len = max_len
    return ctx


def encode_sequence(
    wctx: _WorkerCtx,
    ctx_str: str,
    out_str: str,
    py_raw: str,
    loss_weight: float,
) -> tuple[list[int], int, int, float] | None:
    if not py_raw or not RE_VALID_PY.match(py_raw):
        return None
    py_ids = build_pinyin_token_ids(
        py_raw, wctx.py_tok_to_id, wctx.tok_adapter, syllable_set=wctx.syl_set
    )
    out_ids = wctx.backend_tok.encode(out_str, add_special_tokens=False).ids
    if not py_ids or not out_ids:
        return None
    overhead = 4 + len(py_ids) + len(out_ids)
    if overhead > wctx.max_len:
        return None
    ctx_ids = wctx.backend_tok.encode(ctx_str, add_special_tokens=False).ids if ctx_str else []
    ctx_budget = wctx.max_len - overhead
    if len(ctx_ids) > ctx_budget:
        ctx_ids = ctx_ids[-ctx_budget:] if ctx_budget > 0 else []
    input_ids = (
        [wctx.ctx_id]
        + ctx_ids
        + [wctx.py_id]
        + py_ids
        + [wctx.out_id]
        + out_ids
        + [wctx.eos_id]
    )
    out_start = 1 + len(ctx_ids) + 1 + len(py_ids) + 1
    return (input_ids, out_start, len(input_ids), float(loss_weight))


# ---------------- Fast Prefix Scanner for Context Mining ----------------


def build_prefix_scanner(words: set[str]) -> dict[str, tuple[int, ...]]:
    tmp: dict[str, set[int]] = defaultdict(set)
    for w in words:
        if 2 <= len(w) <= 12:
            tmp[w[:2]].add(len(w))
    return {p: tuple(sorted(ls, reverse=True)) for p, ls in tmp.items()}


def scan_doc_for_terms(
    doc: str,
    prefix2_lens: dict[str, tuple[int, ...]],
    term_set: set[str],
    max_hits_per_doc: int = 8,
    min_ctx_chars: int = 6,
) -> list[tuple[str, str]]:
    hits: list[tuple[str, str]] = []
    n = len(doc)
    seen_w: set[str] = set()
    i = min_ctx_chars
    while i < n - 1:
        lens = prefix2_lens.get(doc[i : i + 2])
        if lens:
            matched_len = 0
            for L in lens:
                if i + L <= n:
                    cand = doc[i : i + L]
                    if cand in term_set and cand not in seen_w:
                        if cand[0].isascii() and i > 0 and doc[i - 1].isascii():
                            continue
                        if cand[-1].isascii() and i + L < n and doc[i + L].isascii():
                            continue
                        ctx_raw = doc[max(0, i - 96) : i].lstrip()
                        if len(ctx_raw) >= 4:
                            hits.append((cand, ctx_raw))
                            seen_w.add(cand)
                            matched_len = L
                            break
            if len(hits) >= max_hits_per_doc:
                break
            if matched_len:
                i += matched_len
                continue
        i += 1
    return hits


def slice_run_candidate(
    doc: str,
    st: int,
    ed: int,
    run_s: str,
    rng: random.Random,
    backend_tok: Any,
    mix_keep_prob: float = 0.75,
) -> tuple[int, str] | None:
    if len(run_s) <= 24 and rng.random() < 0.42:
        t_st, t_ed = st, ed
        allow_1char = False
    else:
        offs = backend_tok.encode(run_s, add_special_tokens=False).offsets
        if not offs:
            return None
        k0 = rng.randrange(len(offs))
        tok_start, tok_end = offs[k0]
        if tok_start > 0 and run_s[tok_start].isascii() and run_s[tok_start - 1].isascii():
            return None
        if (st + tok_start) >= 4 and rng.random() < 0.04:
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


def extract_moegirl_pairs(
    title_s: str,
    body: str,
    rng: random.Random,
    backend_tok: Any,
    moegirl_terms: set[str],
    moegirl_prefix2: dict[str, tuple[int, ...]],
    n_target: int,
) -> list[tuple[str, str, float]]:
    pairs: list[tuple[str, str, float]] = []
    seen_out: set[str] = set()

    def contains_moegirl_entity(s: str) -> bool:
        if s in moegirl_terms:
            return True
        n = len(s)
        for i in range(n - 1):
            lens = moegirl_prefix2.get(s[i : i + 2])
            if lens:
                for L in lens:
                    if i + L <= n and s[i : i + L] in moegirl_terms:
                        return True
        return False

    ok_t, _ = is_good_out(title_s)
    if ok_t and len(RE_HANZI.findall(title_s)) >= 2:
        pos = body.find(title_s, 6)
        if pos >= 6:
            ctx = build_ctx(body[:pos], title_s, rng, p_empty=0.05)
            if ctx is not None:
                w = 2.0 if contains_moegirl_entity(title_s) else 1.5
                pairs.append((ctx, title_s, w))
                seen_out.add(title_s)

    ent_hits = scan_doc_for_terms(body, moegirl_prefix2, moegirl_terms, max_hits_per_doc=6, min_ctx_chars=6)
    rng.shuffle(ent_hits)
    for ent, ctx_raw in ent_hits[:5]:
        if len(pairs) >= n_target:
            break
        if ent in seen_out:
            continue
        ok, _ = is_good_out(ent)
        if not ok:
            continue
        ctx = build_ctx(ctx_raw, ent, rng, p_empty=0.05)
        if ctx is not None:
            pairs.append((ctx, ent, 2.0))
            seen_out.add(ent)

    runs = [
        (m.start(), m.end(), m.group(0))
        for m in RE_VALID_RUN.finditer(body)
        if len(m.group(0)) >= 2
    ]
    rng.shuffle(runs)
    for st, ed, run_s in runs:
        if len(pairs) >= n_target:
            break
        res = slice_run_candidate(body, st, ed, run_s, rng, backend_tok, mix_keep_prob=0.75)
        if res is None:
            continue
        t_st, out_s = res
        if out_s in seen_out:
            continue
        ctx = build_ctx(body[:t_st], out_s, rng, p_empty=0.05)
        if ctx is None:
            continue
        w = 2.0 if contains_moegirl_entity(out_s) else 1.5
        pairs.append((ctx, out_s, w))
        seen_out.add(out_s)

    return pairs


# ---------------- Lexicon Loading ----------------


def load_all_lexicons(
    valid_syls: set[str], cc: opencc.OpenCC
) -> dict[str, list[tuple[str, tuple[str, ...], str]]]:
    known_syls: dict[str, tuple[str, ...]] = {}
    buckets: dict[str, list[tuple[str, tuple[str, ...], str]]] = {
        "moegirl": [],
        "web_slang": [],
        "thuocl": [],
        "rime_ice": [],
        "zhwiki": [],
    }

    seen_rime: set[str] = set()
    base_entries: list[tuple[str, tuple[str, ...], int]] = []
    for w, syl_raw, weight in parse_dict_yaml(RAW_LEX_DIR / "rime-ice/cn_dicts/base.dict.yaml"):
        w_s = cc.convert(w)
        if not (2 <= len(w_s) <= 8) or not RE_PURE_HANZI.match(w_s) or RE_BAD_FRAG_PREFIX.match(w_s):
            continue
        syls = align_word_syls(w_s, syl_raw, valid_syls)
        if not syls:
            continue
        known_syls.setdefault(w_s, syls)
        if w_s not in seen_rime and weight >= 80:
            seen_rime.add(w_s)
            base_entries.append((w_s, syls, weight))
    base_entries.sort(key=lambda x: x[2], reverse=True)
    for w_s, syls, _ in base_entries[:180000]:
        buckets["rime_ice"].append((w_s, syls, "base"))

    for w, syl_raw, _ in parse_dict_yaml(RAW_LEX_DIR / "rime-ice/cn_dicts/ext.dict.yaml"):
        w_s = cc.convert(w)
        if not (3 <= len(w_s) <= 7) or not RE_PURE_HANZI.match(w_s) or RE_BAD_FRAG_PREFIX.match(w_s):
            continue
        syls = align_word_syls(w_s, syl_raw, valid_syls)
        if not syls:
            continue
        known_syls.setdefault(w_s, syls)
        if w_s not in seen_rime:
            seen_rime.add(w_s)
            buckets["rime_ice"].append((w_s, syls, "ext"))

    seen_moe: set[str] = set()
    for w, syl_raw, _ in parse_dict_yaml(RAW_LEX_DIR / "moegirl.dict.yaml"):
        w_s = cc.convert(w)
        if not (2 <= len(w_s) <= 16) or not RE_VALID_OUT.match(w_s):
            continue
        hz = len(RE_HANZI.findall(w_s))
        if hz < 1 or (hz / len(w_s)) < 0.70:
            continue
        syls = align_word_syls(w_s, syl_raw, valid_syls)
        if not syls:
            continue
        known_syls.setdefault(w_s, syls)
        if w_s not in seen_moe:
            seen_moe.add(w_s)
            buckets["moegirl"].append((w_s, syls, "moegirl"))

    seen_ws: set[str] = set()
    for w, syl_raw, _ in parse_dict_yaml(RAW_LEX_DIR / "web-slang-20261018.dict.yaml"):
        w_s = cc.convert(w)
        if not (2 <= len(w_s) <= 16) or not RE_VALID_OUT.match(w_s) or not RE_HANZI.search(w_s):
            continue
        syls = align_word_syls(w_s, syl_raw, valid_syls)
        if not syls:
            continue
        known_syls.setdefault(w_s, syls)
        if w_s not in seen_ws:
            seen_ws.add(w_s)
            buckets["web_slang"].append((w_s, syls, "web_slang"))

    seen_zhw: set[str] = set()
    for w, syl_raw, _ in parse_dict_yaml(RAW_LEX_DIR / "zhwiki-20261018.dict.yaml"):
        w_s = cc.convert(w)
        if not (2 <= len(w_s) <= 8) or not RE_PURE_HANZI.match(w_s):
            continue
        if RE_ZHWIKI_NOISY.match(w_s):
            continue
        syls = align_word_syls(w_s, syl_raw, valid_syls)
        if not syls:
            continue
        known_syls.setdefault(w_s, syls)
        if w_s not in seen_zhw:
            seen_zhw.add(w_s)
            buckets["zhwiki"].append((w_s, syls, "zhwiki"))

    seen_th: set[str] = set()
    for txt_path in sorted(glob.glob(str(RAW_LEX_DIR / "THUOCL/data/THUOCL_*.txt"))):
        dom = Path(txt_path).stem.replace("THUOCL_", "")
        with open(txt_path, "r", encoding="utf-8", errors="replace") as f:
            for line in f:
                s = line.strip()
                if not s:
                    continue
                parts = s.split()
                w_s = cc.convert(parts[0].strip())
                if not (2 <= len(w_s) <= 10) or not RE_PURE_HANZI.match(w_s):
                    continue
                if w_s in seen_th:
                    continue
                syls = known_syls.get(w_s) or pypinyin_word_syls(w_s)
                if not syls:
                    continue
                seen_th.add(w_s)
                buckets["thuocl"].append((w_s, syls, dom))

    return buckets


# ---------------- Worker Processing ----------------


def _init_moe_worker(
    init_dir: str,
    max_len: int,
    seed: int,
    moegirl_terms: set[str],
    mine_terms: set[str],
    eval_out_set: set[str],
    eval_pairs_set: set[tuple[str, str]],
) -> None:
    global _W
    _W = init_tok_ctx(init_dir, max_len)
    _W.seed = seed
    _W.moegirl_terms = moegirl_terms
    _W.lex_target_set = mine_terms
    _W.prefix2_lens = build_prefix_scanner(moegirl_terms | mine_terms)
    _W.eval_out_set = eval_out_set
    _W.eval_pairs_set = eval_pairs_set


def _process_moegirl_batch(
    items: list[tuple[int, str, str]],
) -> tuple[list[tuple[list[int], int, int, float]], dict[str, list[str]]]:
    moegirl_prefix2 = build_prefix_scanner(_W.moegirl_terms)
    mine_prefix2 = _W.prefix2_lens
    rows: list[tuple[list[int], int, int, float]] = []
    mined_ctxs: dict[str, list[str]] = defaultdict(list)

    for idx, title_raw, text_raw in items:
        rng = random.Random(_W.seed ^ (idx * 1000003 + 77))
        title_s, body = clean_moegirl_article(title_raw, text_raw, _W.cc)
        if len(body) < 15:
            continue

        L = len(body)
        n_target = 6 if L < 300 else (10 if L < 1000 else (15 if L < 2500 else 20))
        pairs = extract_moegirl_pairs(
            title_s, body, rng, _W.backend_tok, _W.moegirl_terms, moegirl_prefix2, n_target
        )
        for ctx_s, out_s, lw in pairs:
            if out_s in _W.eval_out_set or (ctx_s, out_s) in _W.eval_pairs_set:
                continue
            mode = pick_mode_ctx(out_s, rng)
            py_raw = text_to_pinyin_str(out_s, mode=mode, rng=rng)
            enc = encode_sequence(_W, ctx_s, out_s, py_raw, lw)
            if enc is not None:
                rows.append(enc)

        for ent, ctx_raw in scan_doc_for_terms(body, mine_prefix2, _W.lex_target_set, max_hits_per_doc=8):
            if ent in _W.eval_out_set or (ctx_raw, ent) in _W.eval_pairs_set:
                continue
            lst = mined_ctxs[ent]
            if len(lst) < 3:
                lst.append(ctx_raw)

    return rows, dict(mined_ctxs)


def _init_shard_mine_worker(
    init_dir: str,
    mine_terms: set[str],
    eval_out_set: set[str],
    eval_pairs_set: set[tuple[str, str]],
) -> None:
    global _W
    _W = init_tok_ctx(init_dir, 256)
    _W.lex_target_set = mine_terms
    _W.prefix2_lens = build_prefix_scanner(mine_terms)
    _W.eval_out_set = eval_out_set
    _W.eval_pairs_set = eval_pairs_set


def _mine_shard_file(shard_path: str) -> dict[str, list[str]]:
    tbl = pq.read_table(shard_path, columns=["input_ids", "out_start"])
    ids_col = tbl["input_ids"].to_pylist()
    out_col = tbl["out_start"].to_pylist()
    py_id = _W.py_id
    seqs_ctx = []
    seqs_out = []
    for seq, os_pos in zip(ids_col, out_col):
        try:
            p_idx = seq.index(py_id)
        except ValueError:
            continue
        seqs_ctx.append(seq[1:p_idx])
        seqs_out.append(seq[os_pos:-1])

    ctxs_dec = _W.tokenizer.batch_decode(seqs_ctx, skip_special_tokens=True)
    outs_dec = _W.tokenizer.batch_decode(seqs_out, skip_special_tokens=True)

    mined: dict[str, list[str]] = defaultdict(list)
    for c_txt, o_txt in zip(ctxs_dec, outs_dec):
        o_txt = o_txt.strip()
        c_clean = c_txt.strip()
        if o_txt in _W.lex_target_set and len(c_clean) >= 4:
            if o_txt not in _W.eval_out_set and (c_clean, o_txt) not in _W.eval_pairs_set:
                lst = mined[o_txt]
                if len(lst) < 3:
                    lst.append(c_clean[-96:].lstrip())
        full = (c_txt + o_txt).strip()
        if len(full) >= 10:
            for ent, ctx_raw in scan_doc_for_terms(full, _W.prefix2_lens, _W.lex_target_set, max_hits_per_doc=3):
                if ent not in _W.eval_out_set and (ctx_raw, ent) not in _W.eval_pairs_set:
                    lst = mined[ent]
                    if len(lst) < 3:
                        lst.append(ctx_raw)
    return dict(mined)


# ---------------- Held-Out Eval Set Construction ----------------


def build_eval_set_acg_proper(
    wctx: _WorkerCtx,
    ds: Any,
    lex_buckets: dict[str, list[tuple[str, tuple[str, ...], str]]],
    moegirl_terms: set[str],
    existing_eval_outs: set[str],
    eval_out_path: str,
    seed: int = 2026,
    smoke: bool = False,
) -> tuple[list[dict[str, str]], set[str], set[tuple[str, str]]]:
    rng = random.Random(seed)
    moegirl_prefix2 = build_prefix_scanner(moegirl_terms)

    held_docs: list[tuple[str, str]] = []
    for idx, row in enumerate(ds):
        if idx % 25 == 0:
            t_s, b_s = clean_moegirl_article(row["title"], row["text"], wctx.cc)
            if len(b_s) >= 40:
                held_docs.append((t_s, b_s))
        if smoke and len(held_docs) >= 300:
            break

    held_mine_terms = set()
    for b_name in ("moegirl", "web_slang", "thuocl", "rime_ice", "zhwiki"):
        for w, _, _ in lex_buckets[b_name]:
            held_mine_terms.add(w)
    held_prefix2 = build_prefix_scanner(held_mine_terms)
    eval_mined_ctxs: dict[str, list[str]] = defaultdict(list)

    for _, b_s in held_docs:
        for ent, ctx_raw in scan_doc_for_terms(b_s, held_prefix2, held_mine_terms, max_hits_per_doc=8):
            if len(eval_mined_ctxs[ent]) < 2:
                eval_mined_ctxs[ent].append(ctx_raw)

    for sp_name in ("shard_044.parquet", "shard_114.parquet"):
        sp = os.path.join(CORE_SHARDS_DIR, sp_name)
        if not os.path.exists(sp):
            continue
        tbl = pq.read_table(sp, columns=["input_ids", "out_start"])
        ids_col = tbl["input_ids"].to_pylist()
        out_col = tbl["out_start"].to_pylist()
        limit_r = 25000 if smoke else 100000
        seqs_c, seqs_o = [], []
        for seq, os_pos in zip(ids_col[:limit_r], out_col[:limit_r]):
            try:
                p_idx = seq.index(wctx.py_id)
            except ValueError:
                continue
            seqs_c.append(seq[1:p_idx])
            seqs_o.append(seq[os_pos:-1])
        c_decs = wctx.tokenizer.batch_decode(seqs_c, skip_special_tokens=True)
        o_decs = wctx.tokenizer.batch_decode(seqs_o, skip_special_tokens=True)
        for c_t, o_t in zip(c_decs, o_decs):
            full = (c_t + o_t).strip()
            for ent, ctx_raw in scan_doc_for_terms(full, held_prefix2, held_mine_terms, max_hits_per_doc=3):
                if len(eval_mined_ctxs[ent]) < 2:
                    eval_mined_ctxs[ent].append(ctx_raw)

    eval_rows: list[dict[str, str]] = []
    used_outs: set[str] = set(existing_eval_outs)

    scale = 1 if not smoke else 0.1
    n_moe_ctx = int(180 * scale)
    n_moe_dict = int(120 * scale)
    n_zhwiki = int(90 * scale)
    n_thuocl = int(110 * scale)
    n_rime = int(60 * scale)
    n_slang = int(40 * scale)

    rng.shuffle(held_docs)
    k = 0
    for t_s, b_s in held_docs:
        if k >= n_moe_ctx:
            break
        pairs = extract_moegirl_pairs(t_s, b_s, rng, wctx.backend_tok, moegirl_terms, moegirl_prefix2, n_target=3)
        for ctx_s, out_s, _ in pairs:
            if out_s in used_outs or len(out_s) < 2:
                continue
            mode = pick_eval_mode(out_s, k)
            py_raw = text_to_pinyin_str(out_s, mode=mode, rng=rng)
            if not py_raw or not RE_VALID_PY.match(py_raw):
                continue
            eval_rows.append({"source": "moegirl_ctx", "mode": mode, "ctx": ctx_s, "py_raw": py_raw, "out": out_s})
            used_outs.add(out_s)
            k += 1
            break

    def sample_lex_eval(
        source_name: str,
        items: list[tuple[str, tuple[str, ...], str]],
        target_n: int,
        prefer_ctx_ratio: float = 0.40,
    ) -> None:
        pool = list(items)
        rng.shuffle(pool)
        with_ctx = [it for it in pool if it[0] in eval_mined_ctxs and it[0] not in used_outs]
        no_ctx = [it for it in pool if it[0] not in used_outs]

        n_ctx_goal = int(round(target_n * prefer_ctx_ratio))
        chosen: list[tuple[str, tuple[str, ...], str]] = []

        k_c = 0
        for w_s, syls, dom in with_ctx:
            if k_c >= n_ctx_goal:
                break
            if w_s in used_outs:
                continue
            ctx_s = rng.choice(eval_mined_ctxs[w_s])
            mode = pick_eval_mode(w_s, len(chosen))
            py_raw = lexicon_entry_to_py_str(w_s, syls, mode, rng)
            if not py_raw or not RE_VALID_PY.match(py_raw):
                continue
            eval_rows.append({"source": source_name, "mode": mode, "ctx": ctx_s, "py_raw": py_raw, "out": w_s})
            used_outs.add(w_s)
            chosen.append((w_s, syls, dom))
            k_c += 1

        for w_s, syls, dom in no_ctx:
            if len(chosen) >= target_n:
                break
            if w_s in used_outs:
                continue
            mode = pick_eval_mode(w_s, len(chosen))
            py_raw = lexicon_entry_to_py_str(w_s, syls, mode, rng)
            if not py_raw or not RE_VALID_PY.match(py_raw):
                continue
            eval_rows.append({"source": source_name, "mode": mode, "ctx": "", "py_raw": py_raw, "out": w_s})
            used_outs.add(w_s)
            chosen.append((w_s, syls, dom))

    thuocl_by_dom: dict[str, list[tuple[str, tuple[str, ...], str]]] = defaultdict(list)
    for it in lex_buckets["thuocl"]:
        thuocl_by_dom[it[2]].append(it)
    thuocl_interleaved: list[tuple[str, tuple[str, ...], str]] = []
    doms = sorted(thuocl_by_dom.keys())
    for d in doms:
        rng.shuffle(thuocl_by_dom[d])
    max_d_len = max(len(v) for v in thuocl_by_dom.values())
    for i in range(max_d_len):
        for d in doms:
            if i < len(thuocl_by_dom[d]):
                thuocl_interleaved.append(thuocl_by_dom[d][i])

    sample_lex_eval("moegirl_dict", lex_buckets["moegirl"], n_moe_dict, 0.40)
    sample_lex_eval("zhwiki", lex_buckets["zhwiki"], n_zhwiki, 0.40)
    th_with_ctx = [it for it in thuocl_interleaved if it[0] in eval_mined_ctxs][: n_thuocl * 2]
    th_no_ctx = [it for it in thuocl_interleaved[: n_thuocl * 4]]
    sample_lex_eval("thuocl", th_with_ctx + th_no_ctx, n_thuocl, 0.40)
    sample_lex_eval("rime_ice", lex_buckets["rime_ice"], n_rime, 0.40)
    sample_lex_eval("web_slang", lex_buckets["web_slang"], n_slang, 0.40)

    rng.shuffle(eval_rows)
    os.makedirs(os.path.dirname(eval_out_path), exist_ok=True)
    tmp_p = eval_out_path + ".tmp"
    with open(tmp_p, "w", encoding="utf-8") as f:
        for r in eval_rows:
            f.write(json.dumps(r, ensure_ascii=False) + "\n")
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp_p, eval_out_path)

    eval_out_set = {r["out"] for r in eval_rows}
    eval_pairs_set = {(r["ctx"], r["out"]) for r in eval_rows}
    src_cnt = Counter(r["source"] for r in eval_rows)
    mode_cnt = Counter(r["mode"] for r in eval_rows)
    empty_cnt = sum(1 for r in eval_rows if not r["ctx"])
    print(
        f"[EVAL ACG/PROPER] Written {eval_out_path}: total={len(eval_rows)}, "
        f"sources={dict(src_cnt)}, modes={dict(mode_cnt)}, empty_ctx={empty_cnt}",
        flush=True,
    )
    return eval_rows, eval_out_set, eval_pairs_set


# ---------------- Main Phase 3 Builder ----------------


def write_phase3_shard(
    rows: list[tuple[list[int], int, int, float]],
    shard_idx: int,
    rng: random.Random,
    local_dir: str,
    drive_dir: str | None,
) -> tuple[str, int, int]:
    rng.shuffle(rows)
    shard_name = f"phase3_shard_{shard_idx:03d}.parquet"
    local_dst = os.path.join(local_dir, shard_name)
    local_tmp = local_dst + ".tmp"

    table = pa.table(
        {
            "input_ids": pa.array([r[0] for r in rows], type=pa.list_(pa.int32())),
            "out_start": pa.array([r[1] for r in rows], type=pa.int16()),
            "seq_len": pa.array([r[2] for r in rows], type=pa.int16()),
            "loss_weight": pa.array([r[3] for r in rows], type=pa.float32()),
        },
        schema=PARQUET_SCHEMA,
    )
    os.makedirs(local_dir, exist_ok=True)
    pq.write_table(table, local_tmp, compression="zstd")
    os.replace(local_tmp, local_dst)

    if drive_dir:
        os.makedirs(drive_dir, exist_ok=True)
        drive_dst = os.path.join(drive_dir, shard_name)
        drive_tmp = drive_dst + ".tmp"
        shutil.copy2(local_dst, drive_tmp)
        os.replace(drive_tmp, drive_dst)

    tok_sum = sum(r[2] for r in rows)
    return shard_name, len(rows), tok_sum


def verify_phase3_shards(init_dir: str, local_dir: str, shard_names: list[str], eval_out_set: set[str]) -> None:
    with open(os.path.join(init_dir, "init_meta.json"), "r", encoding="utf-8") as f:
        meta = json.load(f)
    out_id = int(meta["special_token_ids"]["out"])
    eos_id = int(meta["special_token_ids"]["eos"])
    tokenizer = AutoTokenizer.from_pretrained(init_dir)

    rng = random.Random(2027)
    check_list = shard_names if len(shard_names) <= 4 else [shard_names[0], shard_names[len(shard_names)//2], shard_names[-1]]
    for name in check_list:
        p = os.path.join(local_dir, name)
        t = pq.read_table(p, columns=["input_ids", "out_start", "seq_len", "loss_weight"])
        ids_col = t["input_ids"].to_pylist()
        out_col = t["out_start"].to_pylist()
        len_col = t["seq_len"].to_pylist()
        wt_col = t["loss_weight"].to_pylist()
        for si in rng.sample(range(len(ids_col)), min(150, len(ids_col))):
            seq = ids_col[si]
            os_pos = int(out_col[si])
            sl = int(len_col[si])
            lw = float(wt_col[si])
            assert len(seq) == sl <= 256
            assert seq[os_pos - 1] == out_id
            assert seq[-1] == eos_id
            assert 0.99 <= lw <= 2.25
            out_txt = tokenizer.decode(seq[os_pos:-1], skip_special_tokens=True).strip()
            assert len(out_txt) >= 1
            assert out_txt not in eval_out_set, f"Leakage detected for {out_txt!r}!"
        if name == check_list[0]:
            for si in rng.sample(range(len(ids_col)), min(5, len(ids_col))):
                seq = ids_col[si]
                os_pos = int(out_col[si])
                print(
                    f"  [VERIFY {name}] w={wt_col[si]:.2f} | "
                    f"full={tokenizer.decode(seq, skip_special_tokens=False)!r} | "
                    f"out={tokenizer.decode(seq[os_pos:-1], skip_special_tokens=True)!r}",
                    flush=True,
                )


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--workers", type=int, default=4)
    parser.add_argument("--shard_size", type=int, default=200000)
    parser.add_argument("--total_target", type=int, default=2200000)
    parser.add_argument("--max_len", type=int, default=256)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--smoke_test", action="store_true")
    args = parser.parse_args()

    workers = max(1, min(4, int(args.workers)))
    init_dir = LOCAL_INIT_DIR if os.path.isdir(LOCAL_INIT_DIR) else DRIVE_INIT_DIR

    if args.smoke_test:
        local_dir = "/tmp/smoke_phase3/shards"
        drive_dir = None
        eval_out_path = "/tmp/smoke_phase3/eval_set_acg_proper.jsonl"
        shutil.rmtree("/tmp/smoke_phase3", ignore_errors=True)
        total_target = 10000
        shard_size = 5000
    else:
        local_dir = LOCAL_PHASE3_DIR
        drive_dir = DRIVE_PHASE3_DIR
        eval_out_path = EVAL_ACG_PATH
        total_target = args.total_target
        shard_size = args.shard_size
        os.makedirs(local_dir, exist_ok=True)
        os.makedirs(drive_dir, exist_ok=True)
        for d in (local_dir, drive_dir):
            for p in glob.glob(os.path.join(d, "phase3_shard_*.parquet*")):
                os.remove(p)
            mp_p = os.path.join(d, "MANIFEST_PHASE3.json")
            if os.path.exists(mp_p):
                os.remove(mp_p)

    t0 = time.time()
    wctx = init_tok_ctx(init_dir, args.max_len)
    lex_buckets = load_all_lexicons(wctx.syl_set, wctx.cc)
    print(
        "[LEX LOADED] " + ", ".join(f"{k}={len(v)}" for k, v in lex_buckets.items()),
        flush=True,
    )

    moegirl_terms = {w for w, _, _ in lex_buckets["moegirl"]}
    existing_eval_outs: set[str] = set()
    for ep in (EVAL_CORE_PATH, EVAL_COMM_PATH):
        if os.path.exists(ep):
            with open(ep, "r", encoding="utf-8") as f:
                for ln in f:
                    if ln.strip():
                        existing_eval_outs.add(json.loads(ln)["out"].strip())

    print("[HF] Loading mrzjy/chinese_moegirl_wiki_corpus_raw...", flush=True)
    ds = load_dataset("mrzjy/chinese_moegirl_wiki_corpus_raw", split="train", token=False)

    _, eval_out_set, eval_pairs_set = build_eval_set_acg_proper(
        wctx,
        ds,
        lex_buckets,
        moegirl_terms,
        existing_eval_outs,
        eval_out_path,
        seed=args.seed + 2000,
        smoke=args.smoke_test,
    )
    all_forbidden_outs = eval_out_set | existing_eval_outs

    rng = random.Random(args.seed)
    mine_terms: set[str] = set()
    for b_name in ("moegirl", "web_slang", "thuocl", "rime_ice"):
        for w, _, _ in lex_buckets[b_name]:
            if w not in all_forbidden_outs:
                mine_terms.add(w)
    zhw_pool = [w for w, _, _ in lex_buckets["zhwiki"] if w not in all_forbidden_outs]
    rng.shuffle(zhw_pool)
    mine_terms.update(zhw_pool[:250000])

    n_target_ctx = int(round(total_target * 0.35))
    n_target_lex = int(round(total_target * 0.30))
    n_target_rep = total_target - n_target_ctx - n_target_lex

    print(f"[STEP 2] Processing Moegirlpedia train articles with {workers} workers...", flush=True)
    train_items: list[tuple[int, str, str]] = []
    for idx, row in enumerate(ds):
        if idx % 25 != 0:
            train_items.append((idx, row["title"], row["text"]))
        if args.smoke_test and len(train_items) >= 1200:
            break

    batch_sz = 1500
    moe_batches = [train_items[i : i + batch_sz] for i in range(0, len(train_items), batch_sz)]
    moegirl_ctx_rows: list[tuple[list[int], int, int, float]] = []
    mined_ctxs: dict[str, list[str]] = defaultdict(list)

    ctx_mp = mp.get_context("spawn")
    with ctx_mp.Pool(
        processes=workers,
        initializer=_init_moe_worker,
        initargs=(init_dir, args.max_len, args.seed, moegirl_terms, mine_terms, all_forbidden_outs, eval_pairs_set),
    ) as pool:
        for b_rows, b_mined in pool.imap_unordered(_process_moegirl_batch, moe_batches, chunksize=1):
            moegirl_ctx_rows.extend(b_rows)
            for k_w, c_list in b_mined.items():
                dst_l = mined_ctxs[k_w]
                if len(dst_l) < 4:
                    for c_item in c_list:
                        if c_item not in dst_l:
                            dst_l.append(c_item)
                            if len(dst_l) >= 4:
                                break

    print(
        f"[STEP 2 DONE] moegirl_ctx_rows={len(moegirl_ctx_rows)}, "
        f"mined_terms_from_moegirl={len(mined_ctxs)} in {time.time()-t0:.1f}s",
        flush=True,
    )
    rng.shuffle(moegirl_ctx_rows)
    if len(moegirl_ctx_rows) > n_target_ctx:
        moegirl_ctx_rows = moegirl_ctx_rows[:n_target_ctx]

    shard_files = sorted(glob.glob(os.path.join(CORE_SHARDS_DIR, "shard_*.parquet")))
    mine_shards = [
        p for p in shard_files
        if os.path.basename(p) not in ("shard_043.parquet", "shard_044.parquet", "shard_114.parquet")
    ]
    mine_pick = (
        mine_shards[:1] if args.smoke_test else (mine_shards[:12] + [p for p in mine_shards if "shard_10" in p][:6])
    )
    print(f"[STEP 3] Mining real contexts across {len(mine_pick)} shards with {workers} workers...", flush=True)
    with ctx_mp.Pool(
        processes=workers,
        initializer=_init_shard_mine_worker,
        initargs=(init_dir, mine_terms, all_forbidden_outs, eval_pairs_set),
    ) as pool:
        for b_mined in pool.imap_unordered(_mine_shard_file, mine_pick, chunksize=1):
            for k_w, c_list in b_mined.items():
                dst_l = mined_ctxs[k_w]
                if len(dst_l) < 4:
                    for c_item in c_list:
                        if c_item not in dst_l:
                            dst_l.append(c_item)
                            if len(dst_l) >= 4:
                                break

    print(f"[STEP 3 DONE] Total terms with real mined context: {len(mined_ctxs)} in {time.time()-t0:.1f}s", flush=True)

    n_lex_moe = int(round(n_target_lex * 0.3788))
    n_lex_th_ws = int(round(n_target_lex * 0.2424))
    n_lex_rz = n_target_lex - n_lex_moe - n_lex_th_ws

    n_ws = min(int(round(n_lex_th_ws * 0.0625)), max(100, len(lex_buckets["web_slang"]) * 25))
    n_th = n_lex_th_ws - n_ws
    n_rime = int(round(n_lex_rz * 0.46))
    n_zhw = n_lex_rz - n_rime

    def filter_entries(lst: list[tuple[str, tuple[str, ...], str]]) -> list[tuple[str, tuple[str, ...], str]]:
        return [it for it in lst if it[0] not in all_forbidden_outs]

    moe_pool = filter_entries(lex_buckets["moegirl"])
    ws_pool = filter_entries(lex_buckets["web_slang"])
    th_pool = filter_entries(lex_buckets["thuocl"])
    rime_pool = filter_entries(lex_buckets["rime_ice"])
    zhw_pool_items = filter_entries(lex_buckets["zhwiki"])

    def build_lex_bucket_samples(
        pool: list[tuple[str, tuple[str, ...], str]],
        count_target: int,
        loss_weight: float,
        ctx_ratio: float = 0.40,
    ) -> list[tuple[list[int], int, int, float]]:
        if not pool or count_target <= 0:
            return []
        rng.shuffle(pool)
        n_ctx_goal = int(round(count_target * ctx_ratio))

        with_ctx_pool = [it for it in pool if it[0] in mined_ctxs]
        out_samples: list[tuple[list[int], int, int, float]] = []

        ctx_pairs: list[tuple[str, tuple[str, ...], str]] = []
        if with_ctx_pool:
            for round_idx in range(3):
                for w_s, syls, _ in with_ctx_pool:
                    c_list = mined_ctxs[w_s]
                    if round_idx < len(c_list):
                        ctx_pairs.append((w_s, syls, c_list[round_idx]))
            rng.shuffle(ctx_pairs)
            idx_c = 0
            while len(out_samples) < n_ctx_goal and ctx_pairs:
                w_s, syls, ctx_s = ctx_pairs[idx_c % len(ctx_pairs)]
                idx_c += 1
                mode = pick_mode_lex(w_s, rng)
                py_raw = lexicon_entry_to_py_str(w_s, syls, mode, rng)
                enc = encode_sequence(wctx, ctx_s, w_s, py_raw, loss_weight)
                if enc is not None:
                    out_samples.append(enc)
                if idx_c > n_ctx_goal * 3:
                    break

        rem = count_target - len(out_samples)
        idx_e = 0
        attempts = 0
        while len(out_samples) < count_target and attempts < rem * 3:
            w_s, syls, _ = pool[idx_e % len(pool)]
            idx_e += 1
            attempts += 1
            mode = pick_mode_lex(w_s, rng)
            py_raw = lexicon_entry_to_py_str(w_s, syls, mode, rng)
            enc = encode_sequence(wctx, "", w_s, py_raw, loss_weight)
            if enc is not None:
                out_samples.append(enc)
        return out_samples

    print("[STEP 4] Encoding weighted Proper-Noun Lexicon samples...", flush=True)
    lex_rows: list[tuple[list[int], int, int, float]] = []
    lex_moe_rows = build_lex_bucket_samples(moe_pool, n_lex_moe, 2.2, ctx_ratio=0.40)
    lex_ws_rows = build_lex_bucket_samples(ws_pool, n_ws, 2.0, ctx_ratio=0.40)
    lex_th_rows = build_lex_bucket_samples(th_pool, n_th, 2.0, ctx_ratio=0.40)
    lex_rime_rows = build_lex_bucket_samples(rime_pool, n_rime, 1.6, ctx_ratio=0.40)
    lex_zhw_rows = build_lex_bucket_samples(zhw_pool_items, n_zhw, 1.6, ctx_ratio=0.40)

    lex_rows.extend(lex_moe_rows)
    lex_rows.extend(lex_ws_rows)
    lex_rows.extend(lex_th_rows)
    lex_rows.extend(lex_rime_rows)
    lex_rows.extend(lex_zhw_rows)
    print(
        f"[STEP 4 DONE] lex_rows={len(lex_rows)} "
        f"(moe={len(lex_moe_rows)}, ws={len(lex_ws_rows)}, th={len(lex_th_rows)}, "
        f"rime={len(lex_rime_rows)}, zhw={len(lex_zhw_rows)}) in {time.time()-t0:.1f}s",
        flush=True,
    )

    print(f"[STEP 5] Sampling {n_target_rep} replay rows across {len(shard_files)} shards...", flush=True)
    replay_rows: list[tuple[list[int], int, int, float]] = []
    per_shard = math.ceil(n_target_rep / max(1, len(shard_files))) + 150
    pa.set_cpu_count(2)
    pa.set_io_thread_count(2)
    for sp in shard_files:
        tbl = pq.read_table(sp, columns=["input_ids", "out_start", "seq_len"])
        n_s = tbl.num_rows
        take_n = min(n_s, per_shard)
        picked = rng.sample(range(n_s), take_n)
        sub = tbl.take(picked)
        ids_col = sub["input_ids"].to_pylist()
        out_col = sub["out_start"].to_pylist()
        len_col = sub["seq_len"].to_pylist()
        out_tok_seqs = [seq[os_p:-1] for seq, os_p in zip(ids_col, out_col)]
        out_decs = wctx.tokenizer.batch_decode(out_tok_seqs, skip_special_tokens=True)
        for seq, os_p, sl, dec_o in zip(ids_col, out_col, len_col, out_decs):
            if dec_o.strip() in all_forbidden_outs:
                continue
            replay_rows.append((seq, int(os_p), int(sl), 1.0))

    rng.shuffle(replay_rows)
    replay_rows = replay_rows[:n_target_rep]
    print(f"[STEP 5 DONE] replay_rows={len(replay_rows)} in {time.time()-t0:.1f}s", flush=True)

    all_rows = moegirl_ctx_rows + lex_rows + replay_rows
    del moegirl_ctx_rows, lex_rows, replay_rows
    rng.shuffle(all_rows)
    total_rows = len(all_rows)

    shard_names: list[str] = []
    total_tokens = 0
    num_shards = math.ceil(total_rows / shard_size)
    for si in range(num_shards):
        chunk = all_rows[si * shard_size : (si + 1) * shard_size]
        s_name, n_r, n_t = write_phase3_shard(chunk, si, rng, local_dir, drive_dir)
        shard_names.append(s_name)
        total_tokens += n_t
        print(f"[SHARD] Wrote {s_name} ({n_r} rows, {n_t} tokens)", flush=True)

    verify_phase3_shards(init_dir, local_dir, shard_names, eval_out_set)

    manifest = {
        "shards": shard_names,
        "total_samples": total_rows,
        "total_tokens": total_tokens,
        "breakdown": {
            "moegirl_ctx_actual": min(n_target_ctx, total_rows - len(lex_moe_rows) - len(lex_ws_rows) - len(lex_th_rows) - len(lex_rime_rows) - len(lex_zhw_rows) - n_target_rep),
            "lexicon_moegirl": len(lex_moe_rows),
            "lexicon_web_slang": len(lex_ws_rows),
            "lexicon_thuocl": len(lex_th_rows),
            "lexicon_rime_ice": len(lex_rime_rows),
            "lexicon_zhwiki": len(lex_zhw_rows),
            "replay": n_target_rep,
        },
        "eval_path": eval_out_path,
        "elapsed_s": round(time.time() - t0, 1),
    }
    man_local = os.path.join(local_dir, "MANIFEST_PHASE3.json")
    with open(man_local + ".tmp", "w", encoding="utf-8") as f:
        json.dump(manifest, f, ensure_ascii=False, indent=2)
    os.replace(man_local + ".tmp", man_local)

    if drive_dir:
        man_drive = os.path.join(drive_dir, "MANIFEST_PHASE3.json")
        shutil.copy2(man_local, man_drive + ".tmp")
        os.replace(man_drive + ".tmp", man_drive)

    print(f"[PHASE 3 SHARDS DONE] {manifest}", flush=True)


if __name__ == "__main__":
    main()
