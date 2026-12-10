"""Shared Pinyin vocabulary, segmentation, and conversion utilities (Plan A).

Used identically during model initialization, dataset generation, training,
evaluation, and inference to guarantee strict train-inference consistency.
"""

from __future__ import annotations

import random
import re
from typing import Sequence

import pypinyin
from pypinyin import Style
from pypinyin.pinyin_dict import pinyin_dict

CTX_TOKEN = "<|ctx|>"
PY_TOKEN = "<|py|>"
OUT_TOKEN = "<|out|>"
EOS_TOKEN = "<|endoftext|>"
SPECIAL_TOKENS = [CTX_TOKEN, PY_TOKEN, OUT_TOKEN]

_DICTS_LOADED = False
_CACHED_VOCAB: tuple[set[str], list[str], list[str]] | None = None


def load_pinyin_dicts() -> None:
    """Load phrase pinyin dictionaries for polyphone disambiguation (idempotent)."""
    global _DICTS_LOADED
    if _DICTS_LOADED:
        return
    try:
        from pypinyin_dict.phrase_pinyin_data import cc_cedict, large_pinyin

        large_pinyin.load()
        cc_cedict.load()
    except Exception as exc:
        print(f"[WARN] Failed to load pypinyin_dict phrase data: {exc}")
    _DICTS_LOADED = True


def _normalize_syl(s: str) -> str:
    return re.sub(r"[^a-z]", "", s.replace("ü", "v").lower())


def get_pinyin_vocab() -> tuple[set[str], list[str], list[str]]:
    """Return (syllable_set_2plus, py_tokens, special_tokens).

    syllable_set_2plus contains all valid Mandarin Pinyin syllables of length 2..6
    normalized to ASCII with 'v' for 'ü'.
    py_tokens contains <py:{syl}> for every syllable in syllable_set_2plus plus
    the 26 single-letter fallback/Jianpin tokens <py:a>..<py:z>.
    """
    global _CACHED_VOCAB
    if _CACHED_VOCAB is not None:
        return _CACHED_VOCAB

    syls_2plus: set[str] = set()
    for cp in pinyin_dict.keys():
        for lst in pypinyin.pinyin(
            chr(cp), style=Style.NORMAL, heteronym=True, v_to_u=False
        ):
            for s in lst:
                norm = _normalize_syl(s)
                if len(norm) >= 2:
                    syls_2plus.add(norm)

    sorted_2plus = sorted(syls_2plus)
    single_letters = [chr(c) for c in range(ord("a"), ord("z") + 1)]
    py_tokens = [f"<py:{s}>" for s in sorted_2plus] + [
        f"<py:{ch}>" for ch in single_letters
    ]
    _CACHED_VOCAB = (syls_2plus, py_tokens, list(SPECIAL_TOKENS))
    return _CACHED_VOCAB


def segment_pinyin(
    raw_str: str, syllable_set: set[str] | None = None
) -> list[str]:
    """Segment raw pinyin/mixed ASCII into Plan A token strings.

    Uses greedy Maximum Forward Matching (length 6 down to 2) over [a-z]+ runs,
    falling back to single-letter <py:{ch}> tokens. Whitespace and apostrophes
    act as explicit syllable boundaries without emitting separator tokens.
    Other characters (e.g. digits) are returned verbatim as raw strings.
    """
    if syllable_set is None:
        syllable_set, _, _ = get_pinyin_vocab()

    s = raw_str.replace("ü", "v").lower()
    tokens: list[str] = []
    for match in re.finditer(r"[a-z]+|[^a-z\s']+", s):
        chunk = match.group(0)
        if "a" <= chunk[0] <= "z":
            i = 0
            n = len(chunk)
            while i < n:
                matched = None
                max_w = min(6, n - i)
                for w in range(max_w, 1, -1):
                    cand = chunk[i : i + w]
                    if cand in syllable_set:
                        matched = cand
                        break
                if matched is not None:
                    tokens.append(f"<py:{matched}>")
                    i += len(matched)
                else:
                    tokens.append(f"<py:{chunk[i]}>")
                    i += 1
        else:
            tokens.append(chunk)
    return tokens


def _jianpin_abbrev(syl: str, rng: random.Random) -> str:
    if len(syl) >= 2 and syl[:2] in ("zh", "ch", "sh") and rng.random() < 0.15:
        return syl[:2]
    return syl[:1]


def text_to_pinyin_str(
    text: str, mode: str = "full", rng: random.Random | None = None
) -> str:
    """Convert Chinese (or mixed Chinese+ASCII/digit) text to a continuous IME input string.

    mode: 'full' (no-space full pinyin), 'jianpin' (initial letters), or 'mixed'.
    """
    load_pinyin_dicts()
    if rng is None:
        rng = random.Random()

    raw_items = pypinyin.lazy_pinyin(
        text,
        style=Style.NORMAL,
        v_to_u=False,
        errors=lambda x: ["\x00" + x],
    )

    items: list[tuple[bool, str]] = []
    for item in raw_items:
        if item.startswith("\x00"):
            raw = re.sub(r"\s+", "", item[1:].replace("ü", "v").lower())
            if raw:
                items.append((False, raw))
        else:
            norm = _normalize_syl(item)
            if norm:
                items.append((True, norm))

    if mode == "full":
        return "".join(val for _, val in items)

    if mode == "jianpin":
        out = []
        for is_hanzi, val in items:
            if is_hanzi:
                out.append(_jianpin_abbrev(val, rng))
            else:
                out.append(val)
        return "".join(out)

    if mode == "mixed":
        hanzi_indices = [idx for idx, (is_h, _) in enumerate(items) if is_h]
        if len(hanzi_indices) < 2:
            return "".join(val for _, val in items)

        flags = [rng.random() < 0.5 for _ in hanzi_indices]
        if all(flags):
            flags[rng.randrange(len(flags))] = False
        elif not any(flags):
            flags[rng.randrange(len(flags))] = True

        flag_map = dict(zip(hanzi_indices, flags))
        out = []
        for idx, (is_hanzi, val) in enumerate(items):
            if is_hanzi and flag_map[idx]:
                out.append(_jianpin_abbrev(val, rng))
            else:
                out.append(val)
        return "".join(out)

    raise ValueError(f"Unsupported pinyin mode: {mode}")


def build_pinyin_token_ids(
    raw_py: str,
    py_token_to_id: dict[str, int],
    tokenizer,
    syllable_set: set[str] | None = None,
) -> list[int]:
    """Encode raw pinyin input string into token IDs using Plan A segmentation."""
    seg_tokens = segment_pinyin(raw_py, syllable_set=syllable_set)
    ids: list[int] = []
    for tok in seg_tokens:
        tid = py_token_to_id.get(tok)
        if tid is not None:
            ids.append(tid)
        else:
            ids.extend(tokenizer.encode(tok, add_special_tokens=False))
    return ids


def clean_lccc_text(s: str) -> str:
    """Strip word-segmentation spaces adjacent to non-ASCII characters or CJK punctuation."""
    s = re.sub(r"(?<![A-Za-z0-9])\s+|\s+(?![A-Za-z0-9])", "", s)
    s = re.sub(r"\s+", " ", s)
    return s.strip()


if __name__ == "__main__":
    load_pinyin_dicts()
    syl_set, py_toks, sp_toks = get_pinyin_vocab()
    print(f"Syllables (>=2): {len(syl_set)}, Total py_tokens: {len(py_toks)}, Special: {sp_toks}")

    assert segment_pinyin("fangan", syl_set) == ["<py:fang>", "<py:an>"]
    assert segment_pinyin("fan gan", syl_set) == ["<py:fan>", "<py:gan>"]
    assert segment_pinyin("xian", syl_set) == ["<py:xian>"]
    assert segment_pinyin("xi'an", syl_set) == ["<py:xi>", "<py:an>"]
    assert segment_pinyin("jttqzh", syl_set) == [
        "<py:j>", "<py:t>", "<py:t>", "<py:q>", "<py:z>", "<py:h>"
    ]
    assert segment_pinyin("2026nian", syl_set) == ["2026", "<py:nian>"]

    rng = random.Random(42)
    assert text_to_pinyin_str("绿女", "full", rng) == "lvnv"
    assert text_to_pinyin_str("银行", "full", rng) == "yinhang"
    assert text_to_pinyin_str("长大", "full", rng) == "zhangda"
    assert text_to_pinyin_str("2026年", "full", rng) == "2026nian"
    assert text_to_pinyin_str("我用Python写代码", "full", rng) == "woyongpythonxiedaima"
    jp = text_to_pinyin_str("今天天气真好", "jianpin", rng)
    mx = text_to_pinyin_str("今天天气真好", "mixed", rng)
    lccc = clean_lccc_text("你 去 那儿 竟然 不喊 我 生气 了 ， 快点 给 我 道歉")
    print("jianpin sample:", jp, "mixed sample:", mx)
    print("clean_lccc:", lccc)
    assert lccc == "你去那儿竟然不喊我生气了，快点给我道歉"
    print("ALL SELF-TESTS PASSED!")
