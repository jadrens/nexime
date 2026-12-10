"""Shared Pinyin v3 vocabulary, 4-scheme Shuangpin codec, Chiboard continuous Quanpin2Hanzi codec,
and Dual Error-Profile Simulator (5% Desktop Physical Keyboard vs. 20% Mobile Touchscreen).

100% Clean-Room implementation built for Apache-2.0 `Qwen/Qwen3-0.6B-Base` and `LlamaPinyinEngine`.

Supported v3 Model Tracks:
1. Track A (`4scheme`): `v3-4scheme-5pct` (Desktop) & `v3-4scheme-20pct` (Mobile)
   Prompt: `<|ctx|>{ctx}<|scheme:{quanpin|xiaohe|ziranma|microsoft}|><|py|>{segmented_py_tokens}<|out|>{target}<|endoftext|>`
2. Track B (`chiboard` / 全拼音2汉字): `v3-chiboard-5pct` (Desktop) & `v3-chiboard-20pct` (Mobile)
   Prompt: `<|ctx|>{ctx}<|scheme:chiboard|><|py|>{raw_letter_and_symbol_tokens}<|out|>{converted_sentence}<|endoftext|>`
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

SCHEMES_4: tuple[str, ...] = ("quanpin", "xiaohe", "ziranma", "microsoft")
ALL_MODES: tuple[str, ...] = ("quanpin", "xiaohe", "ziranma", "microsoft", "chiboard")

SCHEME_TOKENS: dict[str, str] = {
    "quanpin": "<|scheme:quanpin|>",
    "xiaohe": "<|scheme:xiaohe|>",
    "ziranma": "<|scheme:ziranma|>",
    "microsoft": "<|scheme:microsoft|>",
    "chiboard": "<|scheme:chiboard|>",
}

SPECIAL_TOKENS: list[str] = [
    CTX_TOKEN,
    PY_TOKEN,
    OUT_TOKEN,
    SCHEME_TOKENS["quanpin"],
    SCHEME_TOKENS["xiaohe"],
    SCHEME_TOKENS["ziranma"],
    SCHEME_TOKENS["microsoft"],
    SCHEME_TOKENS["chiboard"],
]

# Canonical Mandarin syllables aligned 100% with packages/core/src/schemas.ts & core/native/pinyin_segment.cpp
BASE_SYLLABLES: tuple[str, ...] = (
    "a", "ai", "an", "ang", "ao",
    "ba", "bai", "ban", "bang", "bao", "bei", "ben", "beng", "bi", "bian", "biao", "bie", "bin", "bing", "bo", "bu",
    "ca", "cai", "can", "cang", "cao", "ce", "cen", "ceng", "cha", "chai", "chan", "chang", "chao", "che", "chen", "cheng", "chi", "chong", "chou", "chu", "chua", "chuai", "chuan", "chuang", "chui", "chun", "chuo", "ci", "cong", "cou", "cu", "cuan", "cui", "cun", "cuo",
    "da", "dai", "dan", "dang", "dao", "de", "dei", "den", "deng", "di", "dia", "dian", "diao", "die", "ding", "diu", "dong", "dou", "du", "duan", "dui", "dun", "duo",
    "e", "ei", "en", "eng", "er",
    "fa", "fan", "fang", "fei", "fen", "feng", "fiao", "fo", "fou", "fu",
    "ga", "gai", "gan", "gang", "gao", "ge", "gei", "gen", "geng", "gong", "gou", "gu", "gua", "guai", "guan", "guang", "gui", "gun", "guo",
    "ha", "hai", "han", "hang", "hao", "he", "hei", "hen", "heng", "hong", "hou", "hu", "hua", "huai", "huan", "huang", "hui", "hun", "huo",
    "ji", "jia", "jian", "jiang", "jiao", "jie", "jin", "jing", "jiong", "jiu", "ju", "juan", "jue", "jun",
    "ka", "kai", "kan", "kang", "kao", "ke", "kei", "ken", "keng", "kong", "kou", "ku", "kua", "kuai", "kuan", "kuang", "kui", "kun", "kuo",
    "la", "lai", "lan", "lang", "lao", "le", "lei", "leng", "li", "lia", "lian", "liang", "liao", "lie", "lin", "ling", "liu", "lo", "long", "lou", "lu", "luan", "lun", "luo", "lv", "lve",
    "m", "ma", "mai", "man", "mang", "mao", "me", "mei", "men", "meng", "mi", "mian", "miao", "mie", "min", "ming", "miu", "mo", "mou", "mu",
    "n", "na", "nai", "nan", "nang", "nao", "ne", "nei", "nen", "neng", "ng", "ni", "nia", "nian", "niang", "niao", "nie", "nin", "ning", "niu", "nong", "nou", "nu", "nuan", "nun", "nuo", "nv", "nve",
    "o", "ou",
    "pa", "pai", "pan", "pang", "pao", "pei", "pen", "peng", "pi", "pian", "piao", "pie", "pin", "ping", "po", "pou", "pu",
    "qi", "qia", "qian", "qiang", "qiao", "qie", "qin", "qing", "qiong", "qiu", "qu", "quan", "que", "qun",
    "ran", "rang", "rao", "re", "ren", "reng", "ri", "rong", "rou", "ru", "rua", "ruan", "rui", "run", "ruo",
    "sa", "sai", "san", "sang", "sao", "se", "sen", "seng", "sha", "shai", "shan", "shang", "shao", "she", "shei", "shen", "sheng", "shi", "shou", "shu", "shua", "shuai", "shuan", "shuang", "shui", "shun", "shuo", "si", "song", "sou", "su", "suan", "sui", "sun", "suo",
    "ta", "tai", "tan", "tang", "tao", "te", "tei", "teng", "ti", "tian", "tiao", "tie", "ting", "tong", "tou", "tu", "tuan", "tui", "tun", "tuo",
    "wa", "wai", "wan", "wang", "wei", "wen", "weng", "wo", "wu",
    "xi", "xia", "xian", "xiang", "xiao", "xie", "xin", "xing", "xiong", "xiu", "xu", "xuan", "xue", "xun",
    "ya", "yan", "yang", "yao", "ye", "yi", "yin", "ying", "yo", "yong", "you", "yu", "yuan", "yue", "yun",
    "za", "zai", "zan", "zang", "zao", "ze", "zei", "zen", "zeng", "zha", "zhai", "zhan", "zhang", "zhao", "zhe", "zhei", "zhen", "zheng", "zhi", "zhong", "zhou", "zhu", "zhua", "zhuai", "zhuan", "zhuang", "zhui", "zhun", "zhuo", "zi", "zong", "zou", "zu", "zuan", "zui", "zun", "zuo",
)
VALID_SYLLABLE_SET: frozenset[str] = frozenset(BASE_SYLLABLES)
VOWEL_START_CHARS: frozenset[str] = frozenset(("a", "o", "e"))

# ---------------------------------------------------------------------------
# Shuangpin tables — 100% aligned with packages/core/src/schemas.ts
# ---------------------------------------------------------------------------
SHUANGPIN_INITIALS: dict[str, str] = {
    "b": "b", "p": "p", "m": "m", "f": "f",
    "d": "d", "t": "t", "n": "n", "l": "l",
    "g": "g", "k": "k", "h": "h",
    "j": "j", "q": "q", "x": "x",
    "r": "r", "z": "z", "c": "c", "s": "s",
    "y": "y", "w": "w",
    "v": "zh", "i": "ch", "u": "sh",
}
INITIAL_TO_SP_KEY: dict[str, str] = {v: k for k, v in SHUANGPIN_INITIALS.items()}

MICROSOFT_FINALS: dict[str, tuple[str, ...]] = {
    "a": ("a",), "b": ("ou",), "c": ("iao",), "d": ("iang", "uang"),
    "e": ("e",), "f": ("en",), "g": ("eng",), "h": ("ang",),
    "i": ("i",), "j": ("an",), "k": ("ao",), "l": ("ai",),
    "m": ("ian",), "n": ("in",), "o": ("uo", "o"), "p": ("un",),
    "q": ("iu",), "r": ("uan", "er"), "s": ("iong", "ong"), "t": ("ve", "ue"),
    "u": ("u",), "v": ("ui", "ve", "ue"), "w": ("ia", "ua"), "x": ("ie",),
    "y": ("v", "uai"), "z": ("ei",), ";": ("ing",),
}
MICROSOFT_ZERO_INITIALS: dict[str, str] = {
    "oa": "a", "aa": "a",
    "ol": "ai", "al": "ai", "ai": "ai",
    "oj": "an", "aj": "an", "an": "an",
    "oh": "ang", "ah": "ang",
    "ok": "ao", "ak": "ao", "ao": "ao",
    "oe": "e", "ee": "e",
    "oz": "ei", "ez": "ei", "ei": "ei",
    "of": "en", "ef": "en", "en": "en",
    "og": "eng", "eg": "eng",
    "or": "er", "er": "er",
    "oo": "o",
    "ob": "ou", "ou": "ou",
}
MICROSOFT_ZERO_ENCODE: dict[str, tuple[str, ...]] = {
    "a": ("oa", "aa"), "ai": ("ol", "al"), "an": ("oj", "aj"), "ang": ("oh", "ah"),
    "ao": ("ok", "ak"), "e": ("oe", "ee"), "ei": ("oz", "ez"), "en": ("of", "ef"),
    "eng": ("og", "eg"), "er": ("or", "er"), "o": ("oo",), "ou": ("ob", "ou"),
}

XIAOHE_FINALS: dict[str, tuple[str, ...]] = {
    "a": ("a",), "b": ("in",), "c": ("ao",), "d": ("ai",),
    "e": ("e",), "f": ("en",), "g": ("eng",), "h": ("ang",),
    "i": ("i",), "j": ("an",), "k": ("ing", "uai"), "l": ("iang", "uang"),
    "m": ("ian",), "n": ("iao",), "o": ("uo", "o"), "p": ("ie",),
    "q": ("iu",), "r": ("uan",), "s": ("iong", "ong"), "t": ("ve", "ue"),
    "u": ("u",), "v": ("v", "ui"), "w": ("ei",), "x": ("ia", "ua"),
    "y": ("un",), "z": ("ou",),
}
XIAOHE_ZERO_INITIALS: dict[str, str] = {
    "aa": "a", "oa": "a", "ah": "ang", "oh": "ang", "ai": "ai", "od": "ai",
    "an": "an", "oj": "an", "ao": "ao", "oc": "ao", "ee": "e", "oe": "e",
    "eg": "eng", "og": "eng", "ei": "ei", "ow": "ei", "en": "en", "of": "en",
    "er": "er", "or": "er", "oo": "o", "ou": "ou", "oz": "ou",
}
XIAOHE_ZERO_ENCODE: dict[str, tuple[str, ...]] = {
    "a": ("aa",), "ang": ("ah",), "ai": ("ai",), "an": ("an",), "ao": ("ao",),
    "e": ("ee",), "eng": ("eg",), "ei": ("ei",), "en": ("en",), "er": ("er",),
    "o": ("oo",), "ou": ("ou",),
}
XIAOHE_UNUSED_PAIR_FALLBACK: dict[str, str] = {"jh": "jiang", "qh": "qiang", "xh": "xiang"}

ZIRANMA_FINALS: dict[str, tuple[str, ...]] = {
    "a": ("a",), "b": ("ou",), "c": ("iao",), "d": ("iang", "uang"),
    "e": ("e",), "f": ("en",), "g": ("eng",), "h": ("ang",),
    "i": ("i",), "j": ("an",), "k": ("ao",), "l": ("ai",),
    "m": ("ian",), "n": ("in",), "o": ("uo", "o"), "p": ("un",),
    "q": ("iu",), "r": ("uan", "er"), "s": ("iong", "ong"), "t": ("ve", "ue"),
    "u": ("u",), "v": ("v", "ui"), "w": ("ia", "ua"), "x": ("ie",),
    "y": ("ing", "uai"), "z": ("ei",),
}
ZIRANMA_ZERO_INITIALS: dict[str, str] = {
    "aa": "a", "oa": "a", "ah": "ang", "oh": "ang", "ai": "ai", "ol": "ai",
    "an": "an", "oj": "an", "ao": "ao", "ok": "ao", "ee": "e", "oe": "e",
    "eg": "eng", "og": "eng", "ei": "ei", "oz": "ei", "en": "en", "of": "en",
    "er": "er", "or": "er", "oo": "o", "ou": "ou", "ob": "ou",
}
ZIRANMA_ZERO_ENCODE: dict[str, tuple[str, ...]] = {
    "a": ("aa", "oa"), "ang": ("ah", "oh"), "ai": ("ai", "ol"), "an": ("an", "oj"),
    "ao": ("ao", "ok"), "e": ("ee", "oe"), "eng": ("eg", "og"), "ei": ("ei", "oz"),
    "en": ("en", "of"), "er": ("er", "or"), "o": ("oo",), "ou": ("ou", "ob"),
}

_SP_ENCODE_TABLES: dict[str, dict[str, list[str]]] = {}


def _build_sp_encode_tables() -> None:
    if _SP_ENCODE_TABLES:
        return
    configs = {
        "microsoft": (MICROSOFT_FINALS, MICROSOFT_ZERO_ENCODE),
        "xiaohe": (XIAOHE_FINALS, XIAOHE_ZERO_ENCODE),
        "ziranma": (ZIRANMA_FINALS, ZIRANMA_ZERO_ENCODE),
    }
    for scheme, (finals_map, zero_enc) in configs.items():
        enc: dict[str, list[str]] = {}
        for syl, pairs in zero_enc.items():
            enc[syl] = list(pairs)
        final_to_keys: dict[str, list[str]] = {}
        for k, fins in finals_map.items():
            for f in fins:
                final_to_keys.setdefault(f, []).append(k)
        for syl in BASE_SYLLABLES:
            if syl in enc:
                continue
            if syl.startswith(("zh", "ch", "sh")):
                init, fin = syl[:2], syl[2:]
            elif syl[0] in INITIAL_TO_SP_KEY and len(syl) > 1:
                init, fin = syl[0], syl[1:]
            else:
                continue
            init_key = INITIAL_TO_SP_KEY.get(init)
            if not init_key:
                continue
            pairs: list[str] = []
            if init in ("j", "q", "x", "y") and fin == "u":
                pairs = [f"{init_key}u", f"{init_key}y"] if scheme == "microsoft" else [f"{init_key}u", f"{init_key}v"]
            elif fin in final_to_keys:
                for fk in final_to_keys[fin]:
                    pair = f"{init_key}{fk}"
                    dec_syl, ok = decode_shuangpin_pair(pair, scheme)
                    if ok and dec_syl == syl:
                        pairs.append(pair)
            if pairs:
                enc[syl] = pairs
        _SP_ENCODE_TABLES[scheme] = enc


def _get_sp_tables(scheme: str):
    if scheme == "microsoft":
        return MICROSOFT_ZERO_INITIALS, MICROSOFT_FINALS
    if scheme == "ziranma":
        return ZIRANMA_ZERO_INITIALS, ZIRANMA_FINALS
    return XIAOHE_ZERO_INITIALS, XIAOHE_FINALS


def decode_shuangpin_pair(pair: str, scheme: str) -> tuple[str, bool]:
    zero_map, finals_map = _get_sp_tables(scheme)
    if pair in zero_map:
        return zero_map[pair], True
    c1, c2 = pair[0], pair[1]
    initial = SHUANGPIN_INITIALS.get(c1)
    is_jqxy = c1 in ("j", "q", "x", "y")
    if is_jqxy and c2 == "y" and scheme == "microsoft":
        return f"{c1}u", True
    if is_jqxy and c2 == "v" and scheme != "microsoft":
        return f"{c1}u", True
    finals = finals_map.get(c2)
    if initial and finals:
        for fin in finals:
            cand = initial + fin
            if cand in VALID_SYLLABLE_SET:
                return cand, True
    if scheme == "xiaohe" and pair in XIAOHE_UNUSED_PAIR_FALLBACK:
        return XIAOHE_UNUSED_PAIR_FALLBACK[pair], True
    return pair.replace(";", "ing"), False


def expand_shuangpin_chunk(chunk: str, scheme: str) -> list[str]:
    s = chunk.lower()
    if not s:
        return []
    out: list[str] = []
    i = 0
    n = len(s)
    while i + 1 < n:
        pair = s[i : i + 2]
        syl, _ = decode_shuangpin_pair(pair, scheme)
        out.append(syl)
        i += 2
    if i < n:
        tail = s[i]
        if tail != ";":
            out.append(SHUANGPIN_INITIALS.get(tail, tail))
    return out


def encode_syllable_shuangpin(syl: str, scheme: str, rng: random.Random) -> str | None:
    _build_sp_encode_tables()
    norm = normalize_pinyin_syllable(syl)
    pairs = _SP_ENCODE_TABLES[scheme].get(norm)
    if not pairs:
        return None
    if len(pairs) == 1:
        return pairs[0]
    return pairs[0] if rng.random() < 0.75 else rng.choice(pairs[1:])


# ---------------------------------------------------------------------------
# Desktop Physical Keyboard (5%) vs Mobile Touchscreen (20%) QWERTY Typo Models
# ---------------------------------------------------------------------------
DESKTOP_QWERTY_ADJ: dict[str, str] = {
    "q": "wa", "w": "qesa", "e": "wrds", "r": "etfd", "t": "rygf",
    "y": "tuhg", "u": "yijh", "i": "uokj", "o": "iplk", "p": "ol",
    "a": "qwsz", "s": "awedxz", "d": "serfcx", "f": "drtgvc", "g": "ftyhbv",
    "h": "gyujnb", "j": "huikmn", "k": "jiolm", "l": "kop",
    "z": "asx", "x": "zsdc", "c": "xdfv", "v": "cfgb", "b": "vghn",
    "n": "bhjm", "m": "njk",
}

DESKTOP_QWERTY_ADJ_MS: dict[str, str] = {
    **DESKTOP_QWERTY_ADJ,
    "p": "ol;", "l": "kop;", "o": "iplk;", ";": "lpo",
}

# Compact 1080p smartphone touchscreen thumb hit-zones (horizontal weighted 2x + vertical row neighbors)
MOBILE_QWERTY_ADJ: dict[str, str] = {
    "q": "wwas", "w": "qqeeasd", "e": "wwrrsdf", "r": "eettdfg", "t": "rryyfgh",
    "y": "ttuughj", "u": "yyiihjk", "i": "uuoojkl", "o": "iipplk", "p": "ool",
    "a": "qqwsszx", "s": "aaweedxzc", "d": "ssffercxv", "f": "ddggrtcvb", "g": "ffhhtyvbn",
    "h": "ggjjyubnm", "j": "hhkkuinm", "k": "jjllioim", "l": "kkop",
    "z": "assxx", "x": "zzccsd", "c": "xxvvdf", "v": "ccbbgf", "b": "vvnnjh",
    "n": "bbmmhj", "m": "nnjk",
}

MOBILE_QWERTY_ADJ_MS: dict[str, str] = {
    **MOBILE_QWERTY_ADJ,
    "p": "ool;", "l": "kkop;;", "o": "iipplk;", ";": "llpo",
}


def _apply_fuzzy_syllable(syl: str, rng: random.Random, mobile: bool = False) -> str:
    cands: list[str] = []
    if syl.startswith(("zh", "ch", "sh")):
        c = syl[0] + syl[2:]
        if c in VALID_SYLLABLE_SET:
            cands.append(c)
    elif syl.startswith(("z", "c", "s")) and len(syl) >= 2:
        c = syl[0] + "h" + syl[1:]
        if c in VALID_SYLLABLE_SET:
            cands.append(c)
    if syl.startswith("l") and ("n" + syl[1:]) in VALID_SYLLABLE_SET:
        cands.append("n" + syl[1:])
    elif syl.startswith("n") and ("l" + syl[1:]) in VALID_SYLLABLE_SET:
        cands.append("l" + syl[1:])
    if mobile:
        if syl.startswith("f") and ("h" + syl[1:]) in VALID_SYLLABLE_SET:
            cands.append("h" + syl[1:])
        elif syl.startswith("h") and ("f" + syl[1:]) in VALID_SYLLABLE_SET:
            cands.append("f" + syl[1:])
    if syl.endswith(("ang", "eng", "ing")):
        c = syl[:-1]
        if c in VALID_SYLLABLE_SET:
            cands.append(c)
    elif syl.endswith(("an", "en", "in")):
        c = syl + "g"
        if c in VALID_SYLLABLE_SET:
            cands.append(c)
    return rng.choice(cands) if cands else syl


def sample_effective_typo_rate(target_typo_rate: float, rng: random.Random) -> float:
    """Preserve a clean-anchor floor so 5% and especially 20% models stay razor-sharp on clean input too."""
    if target_typo_rate <= 0.0:
        return 0.0
    if target_typo_rate <= 0.08:
        # 5% Desktop profile: 20% guaranteed 0-typo anchor, 80% around 5.5%
        if rng.random() < 0.20:
            return 0.0
        return target_typo_rate * 1.12
    # 20% Mobile profile: 22% guaranteed 0-typo anchor, 18% moderate 10%, 60% heavy 23% thumb noise
    r = rng.random()
    if r < 0.22:
        return 0.0
    if r < 0.40:
        return target_typo_rate * 0.50
    return min(0.30, target_typo_rate * 1.18)


def inject_keystroke_typos(
    keys: str,
    rng: random.Random,
    typo_rate: float = 0.05,
    allow_semicolon: bool = False,
    mobile_profile: bool = False,
) -> tuple[str, int]:
    """Inject realistic Desktop (physical keyboard) or Mobile (touchscreen thumb) QWERTY typos."""
    if not keys or typo_rate <= 0.0:
        return keys, 0

    if mobile_profile:
        adj_map = MOBILE_QWERTY_ADJ_MS if allow_semicolon else MOBILE_QWERTY_ADJ
    else:
        adj_map = DESKTOP_QWERTY_ADJ_MS if allow_semicolon else DESKTOP_QWERTY_ADJ

    chars = list(keys)
    n = len(chars)
    out: list[str] = []
    i = 0
    num_typos = 0

    while i < n:
        ch = chars[i]
        if ch not in adj_map or rng.random() >= typo_rate:
            out.append(ch)
            i += 1
            continue

        num_typos += 1
        r = rng.random()
        if r < (0.54 if mobile_profile else 0.58):
            # Fat-finger / adjacent key substitution
            out.append(rng.choice(adj_map[ch]))
            i += 1
        elif r < 0.78 and i + 1 < n and chars[i + 1] in adj_map and chars[i + 1] != ch:
            # Adjacent or two-thumb race transposition
            out.append(chars[i + 1])
            out.append(ch)
            i += 2
        elif mobile_profile and r < 0.82 and i + 2 < n and chars[i + 2] in adj_map:
            # Two-thumb skip-one race on glass (e.g. `xian` -> `xain` or `xiang` -> `xigang` race)
            out.append(chars[i + 2])
            out.append(chars[i + 1])
            out.append(ch)
            i += 3
        elif r < 0.92 and len(keys) >= 3:
            # Key omission (missed press / glass tap)
            i += 1
        else:
            # Accidental extra neighbor / double-tap
            out.append(ch)
            neighbors = adj_map[ch]
            out.append(ch if rng.random() < 0.40 else rng.choice(neighbors))
            i += 1

    res = "".join(out)
    if not res:
        return keys, 0
    return res, num_typos


# ---------------------------------------------------------------------------
# Vocabulary & Segmentation
# ---------------------------------------------------------------------------
_DICTS_LOADED = False
_CACHED_VOCAB: tuple[set[str], list[str], list[str]] | None = None


def load_pinyin_dicts() -> None:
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


def normalize_pinyin_syllable(syl: str) -> str:
    s = _normalize_syl(syl)
    if s in ("lue", "nue"):
        return s[0] + "ve"
    if len(s) >= 2 and s[0] in ("j", "q", "x", "y") and s[1] == "v":
        return s[0] + "u" + s[2:]
    return s


def get_pinyin_vocab() -> tuple[set[str], list[str], list[str]]:
    """Return (syllable_set_2plus, py_tokens, special_tokens)."""
    global _CACHED_VOCAB
    if _CACHED_VOCAB is not None:
        return _CACHED_VOCAB

    syls_2plus: set[str] = set()
    for cp in pinyin_dict.keys():
        for lst in pypinyin.pinyin(
            chr(cp), style=Style.NORMAL, heteronym=True, v_to_u=False
        ):
            for s in lst:
                norm = normalize_pinyin_syllable(s)
                if len(norm) >= 2:
                    syls_2plus.add(norm)
    for s in BASE_SYLLABLES:
        if len(s) >= 2:
            syls_2plus.add(s)

    sorted_2plus = sorted(syls_2plus)
    single_letters = [chr(c) for c in range(ord("a"), ord("z") + 1)]
    py_tokens = [f"<py:{s}>" for s in sorted_2plus] + [
        f"<py:{ch}>" for ch in single_letters
    ]
    _CACHED_VOCAB = (syls_2plus, py_tokens, list(SPECIAL_TOKENS))
    return _CACHED_VOCAB


def segment_pinyin(raw_str: str, syllable_set: set[str] | None = None) -> list[str]:
    """Exact Python mirror of `segment_pinyin` in core/native/pinyin_segment.cpp."""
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


def segment_chiboard_keys(raw_str: str) -> list[str]:
    """Lossless letter-level keystroke tokenizer for Chiboard (`全拼音2汉字`) mode.

    - Every `a..z` keystroke maps to `<py:a>..<py:z>` (zero greedy syllable-boundary lock-in,
      O(1) KV-cache prefix reuse per keystroke in `LlamaPinyinEngine`, and lossless inline English!).
    - Single spaces and punctuation/digits are emitted as clean symbol chunks.
    """
    s = raw_str.replace("ü", "v").lower()
    s = re.sub(r"[ \t]+", " ", s).strip()
    tokens: list[str] = []
    i = 0
    n = len(s)
    while i < n:
        ch = s[i]
        if "a" <= ch <= "z":
            tokens.append(f"<py:{ch}>")
            i += 1
        elif ch == " ":
            tokens.append(" ")
            i += 1
        else:
            j = i + 1
            while j < n and not ("a" <= s[j] <= "z") and s[j] != " ":
                j += 1
            tokens.append(s[i:j])
            i = j
    return tokens


def text_to_pinyin_items(text: str) -> list[tuple[bool, str]]:
    """Convert text to [(is_hanzi_syllable, normalized_str), ...]."""
    load_pinyin_dicts()
    raw_items = pypinyin.lazy_pinyin(
        text,
        style=Style.NORMAL,
        v_to_u=False,
        errors=lambda x: ["\x00" + x],
    )
    items: list[tuple[bool, str]] = []
    for item in raw_items:
        if item.startswith("\x00"):
            raw = item[1:]
            if raw:
                items.append((False, raw))
        else:
            norm = normalize_pinyin_syllable(item)
            if norm:
                items.append((True, norm))
    return items


def text_to_char_aligned_pinyin(text: str) -> list[tuple[str, bool, str]]:
    """Return per-character aligned `[(orig_char_or_chunk, is_hanzi, py_or_raw), ...]` for Chiboard prefix slicing."""
    load_pinyin_dicts()
    raw_syls = pypinyin.pinyin(
        text,
        style=Style.NORMAL,
        heteronym=False,
        v_to_u=False,
        errors=lambda s: [[ch] for ch in s],
    )
    if len(raw_syls) != len(text):
        # Fallback character-by-character if grouped
        out: list[tuple[str, bool, str]] = []
        for ch in text:
            if "\u4e00" <= ch <= "\u9fff":
                p = pypinyin.lazy_pinyin(ch, style=Style.NORMAL, v_to_u=False)
                norm = normalize_pinyin_syllable(p[0]) if p else ""
                if norm:
                    out.append((ch, True, norm))
                    continue
            out.append((ch, False, ch))
        return out

    out = []
    for ch, syl_list in zip(text, raw_syls):
        s0 = syl_list[0] if syl_list else ch
        if "\u4e00" <= ch <= "\u9fff":
            norm = normalize_pinyin_syllable(s0)
            if norm:
                out.append((ch, True, norm))
                continue
        out.append((ch, False, ch))
    return out


def _jianpin_abbrev(syl: str, rng: random.Random) -> str:
    if len(syl) >= 2 and syl[:2] in ("zh", "ch", "sh") and rng.random() < 0.15:
        return syl[:2]
    return syl[:1]


def simulate_scheme_input(
    items: Sequence[tuple[bool, str]],
    scheme: str,
    rng: random.Random,
    typo_rate: float = 0.05,
    allow_shorthand: bool = True,
    exact_rate: bool = False,
) -> tuple[str, bool, str]:
    """Generate realistic scheme-specific expanded pinyin input for Track A (`4scheme`)."""
    mobile = typo_rate >= 0.12
    eff_rate = typo_rate if exact_rate else sample_effective_typo_rate(typo_rate, rng)

    # Normalize non-hanzi items for 4-scheme (strip spaces, lowercase)
    norm_items: list[tuple[bool, str]] = []
    for is_h, val in items:
        if is_h:
            norm_items.append((True, val))
        else:
            cleaned = re.sub(r"\s+", "", val.replace("ü", "v").lower())
            if cleaned:
                norm_items.append((False, cleaned))
    items = norm_items

    if scheme == "quanpin":
        mode = "full"
        if allow_shorthand:
            r = rng.random()
            if r < 0.10:
                mode = "jianpin"
            elif r < 0.22:
                mode = "mixed"

        if mode == "jianpin":
            out = [_jianpin_abbrev(val, rng) if is_h else val for is_h, val in items]
            raw = "".join(out)
            if len(raw) >= 4 and eff_rate > 0:
                noisy, nt = inject_keystroke_typos(
                    raw, rng, typo_rate=eff_rate * 0.30, mobile_profile=mobile
                )
                return noisy, nt > 0, "jianpin"
            return raw, False, "jianpin"

        if mode == "mixed":
            hanzi_idx = [i for i, (is_h, _) in enumerate(items) if is_h]
            if len(hanzi_idx) >= 2:
                flags = [rng.random() < 0.5 for _ in hanzi_idx]
                if all(flags):
                    flags[rng.randrange(len(flags))] = False
                elif not any(flags):
                    flags[rng.randrange(len(flags))] = True
                flag_map = dict(zip(hanzi_idx, flags))
                parts = []
                total_typos = 0
                for idx, (is_h, val) in enumerate(items):
                    if is_h and flag_map[idx]:
                        parts.append(_jianpin_abbrev(val, rng))
                    elif is_h:
                        noisy, nt = inject_keystroke_typos(
                            val, rng, typo_rate=eff_rate, mobile_profile=mobile
                        )
                        parts.append(noisy)
                        total_typos += nt
                    else:
                        parts.append(val)
                return "".join(parts), total_typos > 0, "mixed"

        parts_f: list[str] = []
        total_typos = 0
        for is_h, val in items:
            if not is_h:
                parts_f.append(val)
                continue
            if eff_rate > 0 and rng.random() < eff_rate * 0.20:
                fuzzed = _apply_fuzzy_syllable(val, rng, mobile=mobile)
                if fuzzed != val:
                    parts_f.append(fuzzed)
                    total_typos += 1
                    continue
            parts_f.append(val)
        joined = "".join(parts_f)
        if eff_rate > 0:
            rem_rate = eff_rate if total_typos == 0 else eff_rate * 0.65
            noisy, nt = inject_keystroke_typos(
                joined, rng, typo_rate=rem_rate, mobile_profile=mobile
            )
            return noisy, (total_typos + nt) > 0, "full"
        return joined, False, "full"

    # Shuangpin: xiaohe / ziranma / microsoft
    allow_semi = scheme == "microsoft"
    expanded_parts: list[str] = []
    total_typos = 0
    run_keys: list[str] = []

    def flush_run() -> None:
        nonlocal total_typos
        if not run_keys:
            return
        sp_raw = "".join(run_keys)
        run_keys.clear()
        sp_noisy, nt = inject_keystroke_typos(
            sp_raw,
            rng,
            typo_rate=eff_rate,
            allow_semicolon=allow_semi,
            mobile_profile=mobile,
        )
        total_typos += nt
        decoded = expand_shuangpin_chunk(sp_noisy, scheme)
        expanded_parts.extend(decoded)

    for is_h, val in items:
        if is_h:
            if eff_rate > 0 and rng.random() < eff_rate * 0.15:
                val = _apply_fuzzy_syllable(val, rng, mobile=mobile)
            pair = encode_syllable_shuangpin(val, scheme, rng)
            if pair is not None:
                run_keys.append(pair)
            else:
                flush_run()
                expanded_parts.append(val)
        else:
            flush_run()
            expanded_parts.append(val)
    flush_run()

    return "'".join(expanded_parts), total_typos > 0, "shuangpin"


# Mapping Chinese punctuation -> realistic keyboard keystrokes typed in continuous Chiboard mode
_CN_PUNCT_TO_ASCII: dict[str, tuple[str, ...]] = {
    "，": (",", " ", ","),
    "。": (".", "."),
    "？": ("?", "?"),
    "！": ("!", "!"),
    "；": (";",),
    "：": (":",),
    "、": (",", "/"),
    "（": ("(",),
    "）": (")",),
}


def simulate_chiboard_input(
    target_text: str,
    rng: random.Random,
    typo_rate: float = 0.05,
    allow_progressive_prefix: bool = True,
    exact_rate: bool = False,
) -> tuple[str, str, bool, str]:
    """Generate realistic Chiboard (`全拼音2汉字`) continuous Quanpin keystrokes & target output.

    Covers 4 natural continuous-typing behaviors:
      1. Full continuous Quanpin sentence/phrase + inline ASCII punctuation/English/numbers -> Chinese sentence
      2. Unpunctuated / space-separated continuous Quanpin -> punctuated Chinese sentence (smart punctuation!)
      3. Progressive mid-typing streaming prefix (complete chars[:k] + 1..3 leading letters of char[k] -> chars[:k+1])
      4. Vowel-initial apostrophe or unseparated boundary (`fangan` & `fang'an` -> `方案`)

    Returns:
      (raw_chiboard_keys, effective_target_text, has_typo, submode_tag)
    """
    aligned = text_to_char_aligned_pinyin(target_text)
    if not aligned:
        return "", "", False, "empty"

    mobile = typo_rate >= 0.12
    eff_rate = typo_rate if exact_rate else sample_effective_typo_rate(typo_rate, rng)

    hanzi_indices = [i for i, (_, is_h, _) in enumerate(aligned) if is_h]
    if not hanzi_indices:
        return "", "", False, "empty"

    # Decide if this sample is a progressive mid-typing streaming prefix (~24% when >=3 Hanzi)
    submode = "full_sentence"
    partial_tail_letters = 0
    if allow_progressive_prefix and len(hanzi_indices) >= 3 and rng.random() < 0.24:
        submode = "streaming_prefix"
        # Pick a Hanzi position k >= 1 to cut mid-syllable or right at syllable boundary
        cut_h_pos = rng.choice(hanzi_indices[1:])
        aligned = aligned[: cut_h_pos + 1]
        last_ch, _, last_syl = aligned[-1]
        if len(last_syl) >= 2 and rng.random() < 0.78:
            partial_tail_letters = rng.randint(1, len(last_syl) - 1)
        effective_target = "".join(ch for ch, _, _ in aligned)
    else:
        effective_target = target_text

    # Decide punctuation typing style on full sentences:
    # 65%: user types ASCII `, . ? !` inline; 25%: user types space `' '` for commas & omits final `。`; 10%: pure continuous letters
    punct_style = rng.random()
    use_apostrophe_on_vowel = rng.random() < 0.18  # 82% pure unseparated (`fangan`), 18% with `'` (`fang'an`)
    space_around_ascii_word = rng.random() < 0.45

    key_parts: list[str] = []
    total_typos = 0
    prev_was_hanzi = False
    prev_was_ascii_alpha = False

    n_items = len(aligned)
    for idx, (orig_ch, is_h, val) in enumerate(aligned):
        is_last = idx == n_items - 1
        if is_h:
            syl = val
            if is_last and partial_tail_letters > 0:
                # Mid-syllable progressive typing state: keep prefix letters clean or lightly noisy
                syl_part = syl[:partial_tail_letters]
                if prev_was_ascii_alpha and space_around_ascii_word:
                    key_parts.append(" ")
                key_parts.append(syl_part)
            else:
                if eff_rate > 0 and rng.random() < eff_rate * 0.20:
                    fuzzed = _apply_fuzzy_syllable(syl, rng, mobile=mobile)
                    if fuzzed != syl:
                        syl = fuzzed
                        total_typos += 1
                if prev_was_hanzi and syl[0] in VOWEL_START_CHARS and use_apostrophe_on_vowel:
                    key_parts.append("'")
                elif prev_was_ascii_alpha and space_around_ascii_word:
                    key_parts.append(" ")
                key_parts.append(syl)
            prev_was_hanzi = True
            prev_was_ascii_alpha = False
        else:
            if orig_ch in _CN_PUNCT_TO_ASCII:
                if punct_style < 0.65:
                    key_parts.append(rng.choice(_CN_PUNCT_TO_ASCII[orig_ch]))
                elif punct_style < 0.90:
                    if orig_ch in ("，", "、", "；") and not is_last:
                        key_parts.append(" ")
                    elif orig_ch in ("？", "！"):
                        key_parts.append("?" if orig_ch == "？" else "!")
                    # Trailing `。` omitted in casual chat typing -> model learns smart completion or clean clause
                    elif orig_ch == "。" and is_last and rng.random() < 0.65:
                        effective_target = effective_target[:-1]
                    elif orig_ch == "。":
                        key_parts.append(".")
                else:
                    # Pure letter stream (strip trailing period if omitted)
                    if orig_ch in ("。", "，") and is_last:
                        effective_target = effective_target[:-1]
                prev_was_hanzi = False
                prev_was_ascii_alpha = False
            elif orig_ch.isascii() and orig_ch.isalpha():
                if prev_was_hanzi and space_around_ascii_word:
                    key_parts.append(" ")
                key_parts.append(orig_ch.lower())
                prev_was_hanzi = False
                prev_was_ascii_alpha = True
            elif orig_ch == " ":
                key_parts.append(" ")
                prev_was_hanzi = False
                prev_was_ascii_alpha = False
            else:
                key_parts.append(orig_ch)
                prev_was_hanzi = False
                prev_was_ascii_alpha = False

    raw_keys = "".join(key_parts).strip()
    if not raw_keys or not effective_target:
        return "", "", False, "empty"

    # Inject continuous QWERTY keystroke typos across alphabetical runs (preserving spaces & punctuation,
    # and protecting single-letter partial tail from vanishing)
    if eff_rate > 0:
        protected_tail = ""
        body_keys = raw_keys
        if partial_tail_letters > 0:
            protected_tail = raw_keys[-partial_tail_letters:]
            body_keys = raw_keys[:-partial_tail_letters]
        if body_keys:
            rem_rate = eff_rate if total_typos == 0 else eff_rate * 0.68
            noisy_body, nt = inject_keystroke_typos(
                body_keys, rng, typo_rate=rem_rate, mobile_profile=mobile
            )
            total_typos += nt
            raw_keys = noisy_body + protected_tail

    raw_keys = re.sub(r"[ \t]{2,}", " ", raw_keys).strip()
    return raw_keys, effective_target, total_typos > 0, submode


def build_pinyin_token_ids(
    raw_py: str,
    py_token_to_id: dict[str, int],
    tokenizer,
    syllable_set: set[str] | None = None,
    mode: str = "4scheme",
) -> list[int]:
    """Encode `<|py|>` payload into token IDs for either `4scheme` or `chiboard` mode."""
    if mode == "chiboard":
        seg_tokens = segment_chiboard_keys(raw_py)
    else:
        seg_tokens = segment_pinyin(raw_py, syllable_set=syllable_set)
    ids: list[int] = []
    for tok in seg_tokens:
        tid = py_token_to_id.get(tok)
        if tid is not None:
            ids.append(tid)
        else:
            ids.extend(tokenizer.encode(tok, add_special_tokens=False))
    return ids


def encode_v3_sample(
    ctx: str,
    raw_py: str,
    target: str,
    scheme: str,
    tokenizer,
    meta: dict,
    syllable_set: set[str],
    max_len: int = 320,
    max_ctx_chars: int = 140,
) -> tuple[list[int], int] | None:
    """Build exact v3 training sequence:
    `<|ctx|>{ctx}<|scheme:{scheme}|><|py|>{py_tokens}<|out|>{target}<|endoftext|>`
    """
    sp = meta["special_token_ids"]
    ctx_id = sp["ctx"]
    scheme_id = sp[f"scheme_{scheme}"]
    py_id = sp["py"]
    out_id = sp["out"]
    eos_id = sp["eos"]
    py_tok_to_id = meta["py_token_to_id"]

    mode = "chiboard" if scheme == "chiboard" else "4scheme"
    py_ids = build_pinyin_token_ids(
        raw_py, py_tok_to_id, tokenizer, syllable_set=syllable_set, mode=mode
    )
    out_ids = tokenizer.encode(target, add_special_tokens=False)
    if not py_ids or not out_ids:
        return None

    overhead = 5 + len(py_ids) + len(out_ids)
    if overhead > max_len:
        return None

    if ctx and len(ctx) > max_ctx_chars:
        ctx = ctx[-max_ctx_chars:]
    ctx_ids = tokenizer.encode(ctx, add_special_tokens=False) if ctx else []
    ctx_budget = min(128, max_len - overhead)
    if len(ctx_ids) > ctx_budget:
        ctx_ids = ctx_ids[-ctx_budget:] if ctx_budget > 0 else []

    prompt_ids = [ctx_id] + ctx_ids + [scheme_id, py_id] + py_ids + [out_id]
    full_ids = prompt_ids + out_ids + [eos_id]
    return full_ids, len(prompt_ids)


if __name__ == "__main__":
    load_pinyin_dicts()
    _build_sp_encode_tables()
    syl_set, py_toks, sp_toks = get_pinyin_vocab()
    print(f"[v3 Vocab] Syllables>=2: {len(syl_set)}, py_tokens: {len(py_toks)}, special_tokens ({len(sp_toks)}): {sp_toks}")
    rng = random.Random(2026)
    test_sent = "今天下午我们用flatpak测试一下新方案，看看有没有内存泄漏。"
    for tr in (0.05, 0.20):
        for _ in range(3):
            rk, tgt, ht, sm = simulate_chiboard_input(test_sent, rng, typo_rate=tr)
            toks = segment_chiboard_keys(rk)
            print(f"  [chiboard tr={tr:.0%} {sm} typo={ht}] keys={rk!r} ({len(toks)} toks) -> {tgt!r}")
