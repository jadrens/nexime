#!/usr/bin/env python3
"""Compile open-source Chinese/ACG/proper-noun lexicons into pinyin_lexicon.pkl.

Strictly CPU-only (`CUDA_VISIBLE_DEVICES=""`) so Phase 2 GPU training is unaffected.
Sources:
  - moegirl.dict.yaml
  - web-slang-20261018.dict.yaml
  - zhwiki-20261018.dict.yaml (filtered 2..7-char proper nouns)
  - rime-ice/cn_dicts/{8105,base,ext,tencent,others}.dict.yaml
  - THUOCL/data/THUOCL_*.txt
"""

from __future__ import annotations

import os

os.environ["CUDA_VISIBLE_DEVICES"] = ""
os.environ.setdefault("TOKENIZERS_PARALLELISM", "false")

import argparse
import glob
import json
import math
import pickle
import re
import shutil
import sys
import time
from collections import Counter, defaultdict
from pathlib import Path

import opencc
import pypinyin
from pypinyin import Style
from pypinyin.pinyin_dict import pinyin_dict

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, SCRIPT_DIR)

from pinyin_utils import get_pinyin_vocab, load_pinyin_dicts

RAW_LEX_DIR = Path("/content/work/lexicon_raw")
LOCAL_OUT_DIR = Path("/content/work/lexicon")
DRIVE_OUT_DIR = Path("/content/drive/MyDrive/pinyin_llm/lexicon")

RE_PURE_HANZI = re.compile(r"^[\u4e00-\u9fff]+$")
RE_VALID_OUT = re.compile(r"^[\u4e00-\u9fffA-Za-z0-9]+$")
RE_HANZI = re.compile(r"[\u4e00-\u9fff]")
RE_SYL = re.compile(r"^[a-z]{1,6}$")
RE_ZHWIKI_NOISY = re.compile(
    r"^(?:第[一二三四五六七八九十百千万零两]+|[零一二三四五六七八九十]+年|[一二三四五六七八九十]+月|[一二三四五六七八九十]+日|"
    r"[的了着在把被从向往跟和与及])"
)
RE_BAD_FRAG_PREFIX = re.compile(r"^[的了着地得]")


def norm_syl(s: str) -> str:
    return re.sub(r"[^a-z0-9]", "", s.replace("ü", "v").lower())


def fuzzy_syl(s: str) -> str:
    if not s or not s[0].isalpha():
        return s
    if s.startswith("zh"):
        s = "z" + s[2:]
    elif s.startswith("ch"):
        s = "c" + s[2:]
    elif s.startswith("sh"):
        s = "s" + s[2:]
    if s.endswith("iang"):
        s = s[:-4] + "ian"
    elif s.endswith("uang"):
        s = s[:-4] + "uan"
    elif s.endswith("iong"):
        s = s[:-4] + "ion"
    elif s.endswith("ang"):
        s = s[:-3] + "an"
    elif s.endswith("eng"):
        s = s[:-3] + "en"
    elif s.endswith("ing"):
        s = s[:-3] + "in"
    s = s.replace("lve", "lue").replace("nve", "nue")
    return s


def jianpin_key(word: str, syls: tuple[str, ...]) -> str:
    out = []
    for ch, sy in zip(word, syls):
        if "\u4e00" <= ch <= "\u9fff":
            if sy:
                out.append(sy[0])
        elif ch.isascii() and ch.isalnum():
            out.append(ch.lower())
    return "".join(out)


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
            out.append(sys.intern(sy))
        elif ch.isascii() and ch.isalnum():
            out.append(sys.intern(ch.lower()))
        else:
            return None
    return tuple(out)


def pypinyin_word_syls(word: str) -> tuple[str, ...] | None:
    items = pypinyin.lazy_pinyin(
        word, style=Style.NORMAL, v_to_u=False, errors=lambda x: ["\x00" + x]
    )
    if len(items) == len(word) and not any(it.startswith("\x00") for it in items):
        res = []
        for ch, it in zip(word, items):
            ns = norm_syl(it)
            if not ns:
                return None
            res.append(sys.intern(ns))
        return tuple(res)
    res = []
    for ch in word:
        if "\u4e00" <= ch <= "\u9fff":
            py = pypinyin.lazy_pinyin(ch, style=Style.NORMAL, v_to_u=False)
            ns = norm_syl(py[0]) if py else ""
            if not ns or not RE_SYL.match(ns):
                return None
            res.append(sys.intern(ns))
        elif ch.isascii() and ch.isalnum():
            res.append(sys.intern(ch.lower()))
        else:
            return None
    return tuple(res)


def build_char_pinyin_table(extra_pairs: list[tuple[str, tuple[str, ...]]]) -> dict[str, tuple[str, ...]]:
    char_map: dict[str, set[str]] = defaultdict(set)
    for cp in pinyin_dict.keys():
        ch = chr(cp)
        if not ("\u4e00" <= ch <= "\u9fff"):
            continue
        for lst in pypinyin.pinyin(ch, style=Style.NORMAL, heteronym=True, v_to_u=False):
            for s in lst:
                ns = norm_syl(s)
                if ns and RE_SYL.match(ns):
                    char_map[ch].add(ns)
                    if ns == "lve":
                        char_map[ch].add("lue")
                    elif ns == "nve":
                        char_map[ch].add("nue")

    for word, syls in extra_pairs:
        if len(word) != len(syls):
            continue
        for ch, sy in zip(word, syls):
            if "\u4e00" <= ch <= "\u9fff" and RE_SYL.match(sy):
                char_map[ch].add(sy)

    return {
        ch: tuple(sorted(sys.intern(s) for s in syls))
        for ch, syls in char_map.items()
    }


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--max_bucket", type=int, default=12)
    parser.add_argument("--max_jp_bucket", type=int, default=10)
    parser.add_argument("--max_fuzzy_bucket", type=int, default=6)
    args = parser.parse_args()

    t0 = time.time()
    load_pinyin_dicts()
    valid_syls, _, _ = get_pinyin_vocab()
    cc = opencc.OpenCC("t2s")

    known_word_syls: dict[str, tuple[str, ...]] = {}
    base_word_freq: dict[tuple[str, str], int] = {}
    # (boost, syls, source)
    best_entries: dict[tuple[str, str], tuple[float, tuple[str, ...], str]] = {}
    char_extra_pairs: list[tuple[str, tuple[str, ...]]] = []
    source_counts: Counter[str] = Counter()

    def register(word: str, syls: tuple[str, ...], boost: float, source: str) -> None:
        raw_py = "".join(syls)
        if not raw_py:
            return
        key = (word, raw_py)
        prev = best_entries.get(key)
        if prev is None or boost > prev[0]:
            best_entries[key] = (boost, syls, sys.intern(source))
        if word not in known_word_syls:
            known_word_syls[word] = syls
        source_counts[source] += 1

    # 1. rime-ice 8105 (single-char table)
    p_8105 = RAW_LEX_DIR / "rime-ice/cn_dicts/8105.dict.yaml"
    if p_8105.exists():
        for w, syl_raw, _ in parse_dict_yaml(p_8105):
            w_s = cc.convert(w)
            if len(w_s) == 1 and "\u4e00" <= w_s <= "\u9fff" and syl_raw:
                sy = norm_syl(syl_raw)
                if RE_SYL.match(sy):
                    char_extra_pairs.append((w_s, (sy,)))

    # 2. rime-ice base, ext, others first so base_word_freq is populated
    print("[LEX] Parsing rime-ice (base, ext, others)...", flush=True)
    for w, syl_raw, weight in parse_dict_yaml(RAW_LEX_DIR / "rime-ice/cn_dicts/base.dict.yaml"):
        w_s = cc.convert(w)
        if not (2 <= len(w_s) <= 10) or not RE_PURE_HANZI.match(w_s):
            continue
        syls = align_word_syls(w_s, syl_raw, valid_syls)
        if not syls:
            continue
        raw_py = "".join(syls)
        if weight > base_word_freq.get((w_s, raw_py), 0):
            base_word_freq[(w_s, raw_py)] = weight
        boost = 0.90 + 0.70 * min(1.0, math.log10(max(1, weight) + 1.0) / 6.0)
        register(w_s, syls, round(boost, 3), "rime_ice")
        char_extra_pairs.append((w_s, syls))

    for w, syl_raw, weight in parse_dict_yaml(RAW_LEX_DIR / "rime-ice/cn_dicts/ext.dict.yaml"):
        w_s = cc.convert(w)
        if not (2 <= len(w_s) <= 8) or not RE_PURE_HANZI.match(w_s) or RE_BAD_FRAG_PREFIX.match(w_s):
            continue
        syls = align_word_syls(w_s, syl_raw, valid_syls)
        if not syls:
            continue
        register(w_s, syls, 0.95, "rime_ice")

    for w, syl_raw, _ in parse_dict_yaml(RAW_LEX_DIR / "rime-ice/cn_dicts/others.dict.yaml"):
        w_s = cc.convert(w)
        if not (2 <= len(w_s) <= 10) or not RE_VALID_OUT.match(w_s) or not RE_HANZI.search(w_s):
            continue
        syls = align_word_syls(w_s, syl_raw, valid_syls)
        if not syls:
            continue
        register(w_s, syls, 1.15, "rime_ice")
        char_extra_pairs.append((w_s, syls))

    # 3. moegirl.dict.yaml
    print("[LEX] Parsing moegirl.dict.yaml...", flush=True)
    for w, syl_raw, _ in parse_dict_yaml(RAW_LEX_DIR / "moegirl.dict.yaml"):
        w_s = cc.convert(w)
        if not (2 <= len(w_s) <= 16) or not RE_VALID_OUT.match(w_s):
            continue
        hz = len(RE_HANZI.findall(w_s))
        if hz < 1 or (hz / len(w_s)) < 0.65:
            continue
        syls = align_word_syls(w_s, syl_raw, valid_syls)
        if not syls:
            continue
        raw_py = "".join(syls)
        freq = base_word_freq.get((w_s, raw_py), 0)
        freq_bonus = 0.12 * min(1.0, math.log10(freq + 1.0) / 5.0) if freq > 0 else 0.0
        base_b = 2.60 if len(w_s) <= 5 else (2.45 if len(w_s) <= 8 else 2.25)
        register(w_s, syls, round(base_b + freq_bonus, 3), "moegirl")
        char_extra_pairs.append((w_s, syls))

    # 4. web-slang-20261018.dict.yaml
    print("[LEX] Parsing web-slang-20261018.dict.yaml...", flush=True)
    for w, syl_raw, _ in parse_dict_yaml(RAW_LEX_DIR / "web-slang-20261018.dict.yaml"):
        w_s = cc.convert(w)
        if not (2 <= len(w_s) <= 16) or not RE_VALID_OUT.match(w_s):
            continue
        if not RE_HANZI.search(w_s):
            continue
        syls = align_word_syls(w_s, syl_raw, valid_syls)
        if not syls:
            continue
        register(w_s, syls, 2.30, "web_slang")

    # 5. zhwiki-20261018.dict.yaml (filtered 2..7-char proper nouns)
    print("[LEX] Parsing zhwiki-20261018.dict.yaml (2..7-char pure Hanzi)...", flush=True)
    for w, syl_raw, _ in parse_dict_yaml(RAW_LEX_DIR / "zhwiki-20261018.dict.yaml"):
        w_s = cc.convert(w)
        if not (2 <= len(w_s) <= 7) or not RE_PURE_HANZI.match(w_s):
            continue
        if RE_ZHWIKI_NOISY.match(w_s):
            continue
        syls = align_word_syls(w_s, syl_raw, valid_syls)
        if not syls:
            continue
        raw_py = "".join(syls)
        freq = base_word_freq.get((w_s, raw_py), 0)
        freq_bonus = 0.20 * min(1.0, math.log10(freq + 1.0) / 5.0) if freq > 0 else 0.0
        base_b = 1.80 if len(w_s) <= 4 else (1.65 if len(w_s) <= 5 else 1.50)
        register(w_s, syls, round(base_b + freq_bonus, 3), "zhwiki")

    # 6. THUOCL
    print("[LEX] Parsing THUOCL...", flush=True)
    for txt_path in sorted(glob.glob(str(RAW_LEX_DIR / "THUOCL/data/THUOCL_*.txt"))):
        with open(txt_path, "r", encoding="utf-8", errors="replace") as f:
            for line in f:
                s = line.strip()
                if not s:
                    continue
                parts = s.split()
                if not parts:
                    continue
                w_s = cc.convert(parts[0].strip())
                if not (2 <= len(w_s) <= 10) or not RE_PURE_HANZI.match(w_s):
                    continue
                freq = int(parts[1]) if len(parts) >= 2 and parts[1].isdigit() else 100
                syls = known_word_syls.get(w_s) or pypinyin_word_syls(w_s)
                if not syls:
                    continue
                boost = 2.00 + 0.25 * min(1.0, math.log10(max(1, freq) + 1.0) / 6.0)
                register(w_s, syls, round(boost, 3), "thuocl")

    # 7. rime-ice tencent.dict.yaml
    print("[LEX] Parsing rime-ice tencent.dict.yaml...", flush=True)
    for w, _, _ in parse_dict_yaml(RAW_LEX_DIR / "rime-ice/cn_dicts/tencent.dict.yaml"):
        w_s = cc.convert(w)
        if not (3 <= len(w_s) <= 6) or not RE_PURE_HANZI.match(w_s) or RE_BAD_FRAG_PREFIX.match(w_s):
            continue
        syls = known_word_syls.get(w_s) or pypinyin_word_syls(w_s)
        if not syls:
            continue
        raw_py = "".join(syls)
        if (w_s, raw_py) not in best_entries:
            register(w_s, syls, 0.85, "rime_ice")

    print(f"[LEX] Unique (word, raw_py) entries collected: {len(best_entries)} in {time.time()-t0:.1f}s", flush=True)

    exact_buckets: dict[str, list[tuple[str, float, tuple[str, ...], str]]] = defaultdict(list)
    jp_common_buckets: dict[str, list[tuple[str, float, tuple[str, ...], str, int]]] = defaultdict(list)
    jp_proper_buckets: dict[str, list[tuple[str, float, tuple[str, ...], str]]] = defaultdict(list)
    fuzzy_buckets: dict[str, list[tuple[str, float, tuple[str, ...], str]]] = defaultdict(list)

    for (word, raw_py), (boost, syls, source) in best_entries.items():
        entry = (word, boost, syls, source)
        freq = base_word_freq.get((word, raw_py), 0)
        exact_buckets[raw_py].append(entry)

        jp = jianpin_key(word, syls)
        if 2 <= len(jp) <= 10:
            if freq >= 300:
                jp_common_buckets[jp].append((word, boost, syls, source, freq))
            if len(jp) == 2:
                if source in ("moegirl", "web_slang", "thuocl") or freq >= 800:
                    jp_proper_buckets[jp].append(entry)
            else:
                if source != "rime_ice" or boost >= 1.00:
                    jp_proper_buckets[jp].append(entry)

        if source in ("moegirl", "web_slang", "thuocl") or (source == "rime_ice" and boost >= 1.05) or (source == "zhwiki" and len(word) <= 5):
            f_py = "".join(fuzzy_syl(s) for s in syls)
            if f_py and f_py != raw_py:
                fuzzy_buckets[f_py].append(entry)

    def finalize_buckets(
        buckets: dict[str, list[tuple[str, float, tuple[str, ...], str]]], cap: int
    ) -> dict[str, list[tuple[str, float, tuple[str, ...], str]]]:
        out = {}
        for k, lst in buckets.items():
            lst.sort(key=lambda x: (x[1], base_word_freq.get((x[0], "".join(x[2])), 0), -len(x[0])), reverse=True)
            seen_w = set()
            dedup = []
            for item in lst:
                if item[0] not in seen_w:
                    seen_w.add(item[0])
                    dedup.append(item)
                    if len(dedup) >= cap:
                        break
            if dedup:
                out[k] = dedup
        return out

    exact_map = finalize_buckets(exact_buckets, args.max_bucket)
    fuzzy_map = finalize_buckets(fuzzy_buckets, args.max_fuzzy_bucket)

    # Build jianpin_map: for short keys (len <= 3), reserve half slots for high-freq everyday words
    jianpin_map: dict[str, list[tuple[str, float, tuple[str, ...], str]]] = {}
    all_jp_keys = set(jp_proper_buckets.keys()) | set(jp_common_buckets.keys())
    for jp in all_jp_keys:
        prop_lst = sorted(
            jp_proper_buckets.get(jp, []),
            key=lambda x: (x[1], base_word_freq.get((x[0], "".join(x[2])), 0), -len(x[0])),
            reverse=True,
        )
        comm_lst = sorted(
            jp_common_buckets.get(jp, []),
            key=lambda x: (x[4], x[1]),
            reverse=True,
        )
        seen_w = set()
        merged: list[tuple[str, float, tuple[str, ...], str]] = []
        if len(jp) <= 3:
            # Reserve up to 5 slots for highest-freq common words, 5 slots for proper nouns
            for w, b, sy, src, _ in comm_lst:
                if w not in seen_w:
                    seen_w.add(w)
                    merged.append((w, b, sy, src))
                    if len(merged) >= args.max_jp_bucket // 2:
                        break
            for item in prop_lst:
                if item[0] not in seen_w:
                    seen_w.add(item[0])
                    merged.append(item)
                    if len(merged) >= args.max_jp_bucket:
                        break
            for w, b, sy, src, _ in comm_lst:
                if len(merged) >= args.max_jp_bucket:
                    break
                if w not in seen_w:
                    seen_w.add(w)
                    merged.append((w, b, sy, src))
        else:
            for item in prop_lst:
                if item[0] not in seen_w:
                    seen_w.add(item[0])
                    merged.append(item)
                    if len(merged) >= args.max_jp_bucket:
                        break
            for w, b, sy, src, _ in comm_lst:
                if len(merged) >= args.max_jp_bucket:
                    break
                if w not in seen_w:
                    seen_w.add(w)
                    merged.append((w, b, sy, src))
        if merged:
            jianpin_map[jp] = merged

    char_pinyin = build_char_pinyin_table(char_extra_pairs)

    payload = {
        "version": 1,
        "exact_map": exact_map,
        "jianpin_map": jianpin_map,
        "fuzzy_map": fuzzy_map,
        "char_pinyin": char_pinyin,
        "meta": {
            "exact_keys": len(exact_map),
            "exact_entries": sum(len(v) for v in exact_map.values()),
            "jianpin_keys": len(jianpin_map),
            "fuzzy_keys": len(fuzzy_map),
            "char_pinyin_count": len(char_pinyin),
            "source_raw_counts": dict(source_counts),
        },
    }

    LOCAL_OUT_DIR.mkdir(parents=True, exist_ok=True)
    DRIVE_OUT_DIR.mkdir(parents=True, exist_ok=True)
    local_pkl = LOCAL_OUT_DIR / "pinyin_lexicon.pkl"
    local_tmp = LOCAL_OUT_DIR / "pinyin_lexicon.pkl.tmp"
    with open(local_tmp, "wb") as f:
        pickle.dump(payload, f, protocol=pickle.HIGHEST_PROTOCOL)
    os.replace(local_tmp, local_pkl)

    drive_pkl = DRIVE_OUT_DIR / "pinyin_lexicon.pkl"
    drive_tmp = DRIVE_OUT_DIR / "pinyin_lexicon.pkl.tmp"
    shutil.copy2(local_pkl, drive_tmp)
    os.replace(drive_tmp, drive_pkl)

    meta_out = {**payload["meta"], "pkl_mb": round(local_pkl.stat().st_size / 1e6, 2), "elapsed_s": round(time.time() - t0, 1)}
    (LOCAL_OUT_DIR / "lexicon_meta.json").write_text(json.dumps(meta_out, ensure_ascii=False, indent=2), encoding="utf-8")
    shutil.copy2(LOCAL_OUT_DIR / "lexicon_meta.json", DRIVE_OUT_DIR / "lexicon_meta.json")
    print(f"[LEX DONE] {meta_out}", flush=True)


if __name__ == "__main__":
    main()
