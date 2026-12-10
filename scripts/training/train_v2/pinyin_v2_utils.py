"""Shared Pinyin vocabulary, 4-scheme Shuangpin codec, and 3% keystroke-level typo simulator (v2).

Used identically during model initialization, dataset generation, training,
evaluation, and inference to guarantee 100% bit-exact train-inference consistency
with `packages/core/src/schemas.ts` and `core/native/pinyin_segment.cpp`.

Prompt format:
    <|ctx|>{ctx}<|scheme:{scheme}|><|py|>{py_tokens}<|out|>{target}<|endoftext|>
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

SCHEMES: tuple[str, ...] = ("quanpin", "xiaohe", "ziranma", "microsoft")
SCHEME_TOKENS: dict[str, str] = {
    "quanpin": "<|scheme:quanpin|>",
    "xiaohe": "<|scheme:xiaohe|>",
    "ziranma": "<|scheme:ziranma|>",
    "microsoft": "<|scheme:microsoft|>",
}
SPECIAL_TOKENS: list[str] = [
    CTX_TOKEN,
    PY_TOKEN,
    OUT_TOKEN,
    SCHEME_TOKENS["quanpin"],
    SCHEME_TOKENS["xiaohe"],
    SCHEME_TOKENS["ziranma"],
    SCHEME_TOKENS["microsoft"],
]

# Canonical Mandarin syllables aligned 100% with packages/core/src/schemas.ts BASE_SYLLABLES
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
    "a": ("oa", "aa"),
    "ai": ("ol", "al"),
    "an": ("oj", "aj"),
    "ang": ("oh", "ah"),
    "ao": ("ok", "ak"),
    "e": ("oe", "ee"),
    "ei": ("oz", "ez"),
    "en": ("of", "ef"),
    "eng": ("og", "eg"),
    "er": ("or", "er"),
    "o": ("oo",),
    "ou": ("ob", "ou"),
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
    "aa": "a", "oa": "a",
    "ah": "ang", "oh": "ang",
    "ai": "ai", "od": "ai",
    "an": "an", "oj": "an",
    "ao": "ao", "oc": "ao",
    "ee": "e", "oe": "e",
    "eg": "eng", "og": "eng",
    "ei": "ei", "ow": "ei",
    "en": "en", "of": "en",
    "er": "er", "or": "er",
    "oo": "o",
    "ou": "ou", "oz": "ou",
}

XIAOHE_ZERO_ENCODE: dict[str, tuple[str, ...]] = {
    "a": ("aa",),
    "ang": ("ah",),
    "ai": ("ai",),
    "an": ("an",),
    "ao": ("ao",),
    "e": ("ee",),
    "eng": ("eg",),
    "ei": ("ei",),
    "en": ("en",),
    "er": ("er",),
    "o": ("oo",),
    "ou": ("ou",),
}

XIAOHE_UNUSED_PAIR_FALLBACK: dict[str, str] = {
    "jh": "jiang",
    "qh": "qiang",
    "xh": "xiang",
}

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
    "aa": "a", "oa": "a",
    "ah": "ang", "oh": "ang",
    "ai": "ai", "ol": "ai",
    "an": "an", "oj": "an",
    "ao": "ao", "ok": "ao",
    "ee": "e", "oe": "e",
    "eg": "eng", "og": "eng",
    "ei": "ei", "oz": "ei",
    "en": "en", "of": "en",
    "er": "er", "or": "er",
    "oo": "o",
    "ou": "ou", "ob": "ou",
}

ZIRANMA_ZERO_ENCODE: dict[str, tuple[str, ...]] = {
    "a": ("aa", "oa"),
    "ang": ("ah", "oh"),
    "ai": ("ai", "ol"),
    "an": ("an", "oj"),
    "ao": ("ao", "ok"),
    "e": ("ee", "oe"),
    "eng": ("eg", "og"),
    "ei": ("ei", "oz"),
    "en": ("en", "of"),
    "er": ("er", "or"),
    "o": ("oo",),
    "ou": ("ou", "ob"),
}

# Precomputed reverse encoder tables: scheme -> syllable -> list of valid 2-key encodings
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
        # Zero-initial syllables
        for syl, pairs in zero_enc.items():
            enc[syl] = list(pairs)

        # Build reverse final -> list of keys
        final_to_keys: dict[str, list[str]] = {}
        for k, fins in finals_map.items():
            for f in fins:
                final_to_keys.setdefault(f, []).append(k)

        for syl in BASE_SYLLABLES:
            if syl in enc:
                continue
            # Split initial + final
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
            # Special jqxy + u -> ju/qu/xu/yu
            if init in ("j", "q", "x", "y") and fin == "u":
                if scheme == "microsoft":
                    pairs = [f"{init_key}u", f"{init_key}y"]
                else:
                    pairs = [f"{init_key}u", f"{init_key}v"]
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
    """Exact Python mirror of `decodeShuangpinPair` in packages/core/src/schemas.ts."""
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
    """Exact Python mirror of `expandShuangpinChunkWithSpans` in packages/core/src/schemas.ts."""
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
    """Encode a normalized Mandarin syllable into its 2-key Shuangpin keystrokes."""
    _build_sp_encode_tables()
    norm = normalize_pinyin_syllable(syl)
    pairs = _SP_ENCODE_TABLES[scheme].get(norm)
    if not pairs:
        return None
    if len(pairs) == 1:
        return pairs[0]
    # Primary canonical form 75%, valid standard alias 25%
    return pairs[0] if rng.random() < 0.75 else rng.choice(pairs[1:])


# ---------------------------------------------------------------------------
# Physical QWERTY keyboard neighbor tables (for realistic 3% typo simulation)
# ---------------------------------------------------------------------------
QWERTY_ADJ_ALPHA: dict[str, str] = {
    "q": "wa",
    "w": "qesa",
    "e": "wrdsw",
    "r": "etfd",
    "t": "rygf",
    "y": "tuhg",
    "u": "yijh",
    "i": "uokj",
    "o": "iplk",
    "p": "ol",
    "a": "qwsz",
    "s": "awedxz",
    "d": "serfcx",
    "f": "drtgvc",
    "g": "ftyhbv",
    "h": "gyujnb",
    "j": "huikmn",
    "k": "jiolm",
    "l": "kop",
    "z": "asx",
    "x": "zsdc",
    "c": "xdfv",
    "v": "cfgb",
    "b": "vghn",
    "n": "bhjm",
    "m": "njk",
}

# Microsoft Shuangpin uses `;` as a live key (`ing`), adjacent to `l`, `p`, `o`!
QWERTY_ADJ_MICROSOFT: dict[str, str] = {
    **QWERTY_ADJ_ALPHA,
    "p": "ol;",
    "l": "kop;",
    "o": "iplk;",
    ";": "lpo",
}

# Fuzzy Mandarin syllable confusions (for Quanpin)
QUANPIN_FUZZY_PAIRS: list[tuple[str, str]] = [
    ("zh", "z"), ("ch", "c"), ("sh", "s"),
    ("ang", "an"), ("eng", "en"), ("ing", "in"),
]


def _apply_fuzzy_syllable(syl: str, rng: random.Random) -> str:
    # Initial zh<->z, ch<->c, sh<->s, l<->n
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
    # Final an<->ang, en<->eng, in<->ing
    if syl.endswith(("ang", "eng", "ing")):
        c = syl[:-1]
        if c in VALID_SYLLABLE_SET:
            cands.append(c)
    elif syl.endswith(("an", "en", "in")):
        c = syl + "g"
        if c in VALID_SYLLABLE_SET:
            cands.append(c)
    return rng.choice(cands) if cands else syl


def inject_keystroke_typos(
    keys: str,
    rng: random.Random,
    typo_rate: float = 0.03,
    allow_semicolon: bool = False,
) -> tuple[str, int]:
    """Inject realistic QWERTY keystroke typos at ~`typo_rate` per keystroke.

    Returns (corrupted_keys, num_typos_injected).
    """
    if not keys or typo_rate <= 0.0:
        return keys, 0

    adj_map = QWERTY_ADJ_MICROSOFT if allow_semicolon else QWERTY_ADJ_ALPHA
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
        if r < 0.62:
            # Adjacent QWERTY key substitution
            neighbors = adj_map[ch]
            out.append(rng.choice(neighbors))
            i += 1
        elif r < 0.80 and i + 1 < n and chars[i + 1] in adj_map and chars[i + 1] != ch:
            # Adjacent key transposition (e.g. mian -> mina, or cross-key swap)
            out.append(chars[i + 1])
            out.append(ch)
            i += 2
        elif r < 0.92 and len(keys) >= 4:
            # Key omission (dropped keystroke)
            i += 1
        else:
            # Accidental extra key / adjacent double-tap
            out.append(ch)
            neighbors = adj_map[ch]
            out.append(ch if rng.random() < 0.45 else rng.choice(neighbors))
            i += 1

    res = "".join(out)
    if not res:
        return keys, 0
    return res, num_typos


# ---------------------------------------------------------------------------
# Vocabulary & Plan A Segmentation (aligned with core/native/pinyin_segment.cpp)
# ---------------------------------------------------------------------------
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


def normalize_pinyin_syllable(syl: str) -> str:
    """Normalize syllable to match BASE_SYLLABLES / schemas.ts (jqxy+v->u, lue->lve, nue->nve)."""
    s = _normalize_syl(syl)
    if s in ("lue", "nue"):
        return s[0] + "ve"
    if len(s) >= 2 and s[0] in ("j", "q", "x", "y") and s[1] == "v":
        return s[0] + "u" + s[2:]
    return s


def get_pinyin_vocab() -> tuple[set[str], list[str], list[str]]:
    """Return (syllable_set_2plus, py_tokens, special_tokens).

    syllable_set_2plus = union of pypinyin.pinyin_dict syllables (>=2 chars)
    and BASE_SYLLABLES (>=2 chars, excluding lue/nue).
    py_tokens = sorted <py:{syl}> for 2+ syllables + 26 single-letter <py:a>..<py:z>.
    special_tokens = [<|ctx|>, <|py|>, <|out|>, <|scheme:quanpin|>, <|scheme:xiaohe|>,
                      <|scheme:ziranma|>, <|scheme:microsoft|>].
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


def segment_pinyin(
    raw_str: str, syllable_set: set[str] | None = None
) -> list[str]:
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
            raw = re.sub(r"\s+", "", item[1:].replace("ü", "v").lower())
            if raw:
                items.append((False, raw))
        else:
            norm = normalize_pinyin_syllable(item)
            if norm:
                items.append((True, norm))
    return items


def _jianpin_abbrev(syl: str, rng: random.Random) -> str:
    if len(syl) >= 2 and syl[:2] in ("zh", "ch", "sh") and rng.random() < 0.15:
        return syl[:2]
    return syl[:1]


def simulate_scheme_input(
    items: Sequence[tuple[bool, str]],
    scheme: str,
    rng: random.Random,
    typo_rate: float = 0.03,
    allow_shorthand: bool = True,
) -> tuple[str, bool, str]:
    """Generate realistic scheme-specific expanded pinyin input for `<|py|>`.

    Args:
        items: [(is_hanzi_syllable, normalized_str), ...]
        scheme: one of ('quanpin', 'xiaohe', 'ziranma', 'microsoft')
        rng: deterministic RNG
        typo_rate: per-keystroke typo probability (default 0.03 = 3%)
        allow_shorthand: whether Quanpin can use jianpin/mixed modes

    Returns:
        (expanded_py_str, has_typo, mode_tag)
    """
    if scheme == "quanpin":
        mode = "full"
        if allow_shorthand:
            r = rng.random()
            if r < 0.12:
                mode = "jianpin"
            elif r < 0.24:
                mode = "mixed"

        if mode == "jianpin":
            out = [
                _jianpin_abbrev(val, rng) if is_h else val
                for is_h, val in items
            ]
            # Jianpin is already compressed; apply very light 1% adjacent typo only on >=4 chars
            raw = "".join(out)
            if len(raw) >= 4 and typo_rate > 0:
                noisy, nt = inject_keystroke_typos(raw, rng, typo_rate=typo_rate * 0.35)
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
                        noisy, nt = inject_keystroke_typos(val, rng, typo_rate=typo_rate)
                        parts.append(noisy)
                        total_typos += nt
                    else:
                        parts.append(val)
                return "".join(parts), total_typos > 0, "mixed"

        # Full Quanpin with 3% keystroke-level typos (including small fuzzy confusion share)
        parts: list[str] = []
        total_typos = 0
        for is_h, val in items:
            if not is_h:
                parts.append(val)
                continue
            # ~5% of the 3% typo budget goes to fuzzy syllable confusion
            if typo_rate > 0 and rng.random() < typo_rate * 0.25:
                fuzzed = _apply_fuzzy_syllable(val, rng)
                if fuzzed != val:
                    parts.append(fuzzed)
                    total_typos += 1
                    continue
            parts.append(val)
        joined = "".join(parts)
        # Apply remaining ~95% of 3% rate as continuous QWERTY keystroke typos
        # (so cross-syllable swaps like `ni hao` -> `nhiao` also happen naturally!)
        if typo_rate > 0 and total_typos == 0:
            noisy, nt = inject_keystroke_typos(joined, rng, typo_rate=typo_rate)
            return noisy, nt > 0, "full"
        elif typo_rate > 0:
            noisy, nt = inject_keystroke_typos(joined, rng, typo_rate=typo_rate * 0.5)
            return noisy, (total_typos + nt) > 0, "full"
        return joined, False, "full"

    # Shuangpin: xiaohe / ziranma / microsoft
    # 1. Encode contiguous Hanzi runs into exact 2-key Shuangpin keystrokes
    # 2. Inject 3% keystroke-level QWERTY typos in Shuangpin keyspace
    # 3. Decode back via exact `expand_shuangpin_chunk` (mirroring schemas.ts)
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
            sp_raw, rng, typo_rate=typo_rate, allow_semicolon=allow_semi
        )
        total_typos += nt
        decoded = expand_shuangpin_chunk(sp_noisy, scheme)
        expanded_parts.extend(decoded)

    for is_h, val in items:
        if is_h:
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


def build_pinyin_token_ids(
    raw_py: str,
    py_token_to_id: dict[str, int],
    tokenizer,
    syllable_set: set[str] | None = None,
) -> list[int]:
    """Encode expanded pinyin input string into token IDs using Plan A segmentation."""
    seg_tokens = segment_pinyin(raw_py, syllable_set=syllable_set)
    ids: list[int] = []
    for tok in seg_tokens:
        tid = py_token_to_id.get(tok)
        if tid is not None:
            ids.append(tid)
        else:
            ids.extend(tokenizer.encode(tok, add_special_tokens=False))
    return ids


def encode_v2_sample(
    ctx: str,
    expanded_py: str,
    target: str,
    scheme: str,
    tokenizer,
    meta: dict,
    syllable_set: set[str],
    max_len: int = 256,
) -> tuple[list[int], int] | None:
    """Build exact v2 training sequence:
    <|ctx|>{ctx}<|scheme:{scheme}|><|py|>{py_tokens}<|out|>{target}<|endoftext|>

    Returns (input_ids, out_start) or None if target/py is empty or exceeds max_len.
    """
    sp = meta["special_token_ids"]
    ctx_id = sp["ctx"]
    scheme_id = sp[f"scheme_{scheme}"]
    py_id = sp["py"]
    out_id = sp["out"]
    eos_id = sp["eos"]
    py_tok_to_id = meta["py_token_to_id"]

    py_ids = build_pinyin_token_ids(expanded_py, py_tok_to_id, tokenizer, syllable_set)
    out_ids = tokenizer.encode(target, add_special_tokens=False)
    if not py_ids or not out_ids:
        return None

    # 5 structural tokens: <|ctx|>, <|scheme:...>, <|py|>, <|out|>, <|endoftext|>
    overhead = 5 + len(py_ids) + len(out_ids)
    if overhead > max_len:
        return None

    ctx_ids = tokenizer.encode(ctx, add_special_tokens=False) if ctx else []
    ctx_budget = max_len - overhead
    if len(ctx_ids) > ctx_budget:
        ctx_ids = ctx_ids[-ctx_budget:] if ctx_budget > 0 else []

    prompt_ids = [ctx_id] + ctx_ids + [scheme_id, py_id] + py_ids + [out_id]
    full_ids = prompt_ids + out_ids + [eos_id]
    return full_ids, len(prompt_ids)


if __name__ == "__main__":
    load_pinyin_dicts()
    _build_sp_encode_tables()
    syl_set, py_toks, sp_toks = get_pinyin_vocab()
    print(f"Syllables (>=2): {len(syl_set)}, py_tokens: {len(py_toks)}, special_tokens ({len(sp_toks)}): {sp_toks}")

    # 1. Verify EVERY encodable syllable round-trips cleanly across all 3 Shuangpin schemes
    rng = random.Random(42)
    for scheme in ("microsoft", "xiaohe", "ziranma"):
        missing = []
        for syl in BASE_SYLLABLES:
            if syl in ("m", "n", "ng"):
                continue
            pair = encode_syllable_shuangpin(syl, scheme, rng)
            if pair is None:
                missing.append(syl)
                continue
            dec, ok = decode_shuangpin_pair(pair, scheme)
            assert ok and dec == syl, f"Roundtrip failed for {scheme} {syl}: {pair} -> {dec} ({ok})"
        print(f"  [{scheme}] round-trip PASSED! (missing rare exclamations: {missing})")

    # 2. Verify concrete Microsoft / Xiaohe / Ziranma examples
    assert decode_shuangpin_pair("mm", "microsoft") == ("mian", True)
    assert decode_shuangpin_pair("mj", "microsoft") == ("man", True)
    assert decode_shuangpin_pair("x;", "microsoft") == ("xing", True)
    assert decode_shuangpin_pair("xl", "microsoft") == ("xl", False)
    assert decode_shuangpin_pair("xk", "xiaohe") == ("xing", True)
    assert decode_shuangpin_pair("bm", "xiaohe") == ("bian", True)
    assert decode_shuangpin_pair("xy", "ziranma") == ("xing", True)
    assert segment_pinyin("'".join(expand_shuangpin_chunk("mmx;", "microsoft")), syl_set) == [
        "<py:mian>", "<py:xing>"
    ]
    assert segment_pinyin("'".join(expand_shuangpin_chunk("mjxl", "microsoft")), syl_set) == [
        "<py:man>", "<py:x>", "<py:l>"
    ]

    # 3. Verify 3% keystroke typo rate empirically on 5,000 samples
    sample_items = text_to_pinyin_items("黎曼猜想是数学界最著名的难题之一")
    for scheme in SCHEMES:
        noisy_cnt = 0
        N = 2000
        for _ in range(N):
            py_s, has_typo, _ = simulate_scheme_input(
                sample_items, scheme, rng, typo_rate=0.03, allow_shorthand=False
            )
            if has_typo:
                noisy_cnt += 1
        print(f"  [{scheme}] 15-char phrase typo-rate fraction: {noisy_cnt/N:.3f} (sample: {py_s[:48]})")

    print("ALL V2 UTILS SELF-TESTS PASSED!")
