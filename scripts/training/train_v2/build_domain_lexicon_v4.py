#!/usr/bin/env python3
"""Build Phase 4 Mega Vertical Domain Lexicon (`domain_lexicon_v4.tsv.gz`) for Qwen3-0.6B-Pinyin v2.

Harvests, validates, and deduplicates `(word, pinyin, domain, priority)` entries from:
  1. Local Rime dictionaries (`~/.local/share/fcitx5/rime/cn_dicts_cell/` & `cn_dicts_common/`):
     - Medical, STEM, Computer/Industry, Idiom, History, Literature, Place/Geo, Exthot, Sport, Animal
     - Composite compounds (`composite.dict.yaml`, weight>=3, 3-10 chars, top 250k)
     - Culinary (`food.dict.yaml`, top 50k), Gaming (`game.dict.yaml`, top 60k), Luna (`luna.dict.yaml`)
     - Supplemental `luna_pinyin.*.dict.yaml` & `tencent_core.dict.yaml` (29.6k Tencent modern words)
  2. Open-source community dictionaries cached in `scripts/training/train_v2/open_dicts_cache/`:
     - `felixonmars/fcitx5-pinyin-zhwiki` (`zhwiki-*.dict.yaml`, `zhwiktionary-*.dict.yaml`, `web-slang-*.dict.yaml`)
     - `outloudvi/mw2fcitx` (`moegirl.dict.yaml`)
     - `thunlp/THUOCL` (all 11 domain lexicons: medical, IT, caijing, law, chengyu, diming, lishimingren, animal, food, car, poem)
     - `amzxyz/rime-wanxiang-data` (`yaopin`, `yixue`, `huaxue`, `wuzhong`, `diming`, `mingren`, `yiren`, `shici`, `duoyin`, `taifeng`, `fangyan`)
     - `gaboolic/rime-frost` (`ext.dict.yaml`) & `iDvel/rime-ice` (`ext.dict.yaml`)
  3. Curated `priority=5` modern medical/pharma/HRT/endocrine, STEM, AI/CS, and finance/law compounds.

Deduplicates by `(word, pinyin)` keeping `max(priority)` and the most specific domain tag:
    medical > stem > tech_industry > finance_law > wiki > acg > geo_hot > idiom > humanities > composite_daily

Word-only sources (THUOCL, `tencent_core.dict.yaml`) are converted to validated space-separated
pinyin using:
    1) Curated polyphone / place-name overrides
    2) Human-curated pinyin already parsed from Rime / Wanxiang / zhwiki dicts
    3) Exact word lookup in `rime_base_words.sqlite` (if present)
    4) `pypinyin` + `pypinyin_dict` (`large_pinyin` + `cc_cedict`) if available
    5) Fallback to `rime_base_words.sqlite` `char_pinyin` table if `pypinyin` is absent

Usage:
    uv run --with pypinyin --with pypinyin-dict python3 scripts/training/train_v2/build_domain_lexicon_v4.py
    python3 scripts/training/train_v2/build_domain_lexicon_v4.py \
        --rime_dir ~/.local/share/fcitx5/rime \
        --open_cache_dir scripts/training/train_v2/open_dicts_cache \
        --out scripts/training/train_v2/domain_lexicon_v4.tsv.gz
"""

from __future__ import annotations

import argparse
import glob
import gzip
import os
import re
import sqlite3
import sys
import time
import unicodedata
from collections import Counter
from dataclasses import dataclass

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
DEFAULT_RIME_DIR = os.path.expanduser("~/.local/share/fcitx5/rime")
DEFAULT_OPEN_CACHE_DIR = os.path.join(SCRIPT_DIR, "open_dicts_cache")
DEFAULT_SQLITE_PATH = os.path.expanduser("~/.local/share/nexime/rime_base_words.sqlite")
DEFAULT_OUT_PATH = os.path.join(SCRIPT_DIR, "domain_lexicon_v4.tsv.gz")

CJK_ONLY_RE = re.compile(r"^[\u4e00-\u9fff]+$")
ALPHA_ONLY_RE = re.compile(r"^[a-z]+$")
WIKI_META_NOISE_RE = re.compile(r"(列表|消歧义|模板|分类|维基百科|萌娘百科)$")

# Canonical Mandarin syllables aligned 100% with pinyin_v2_utils.py / packages/core/src/schemas.ts
BASE_SYLLABLES: frozenset[str] = frozenset((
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
))

# Strict domain specificity hierarchy (higher number = more specific, always preserved on merge)
DOMAIN_RANK: dict[str, int] = {
    "medical": 10,
    "stem": 9,
    "tech_industry": 8,
    "finance_law": 7,
    "wiki": 6,
    "acg": 5,
    "geo_hot": 4,
    "idiom": 3,
    "humanities": 2,
    "composite_daily": 1,
}


@dataclass(frozen=True)
class DictSpec:
    source_root: str  # "rime" or "open"
    rel_pattern: str  # relative path or glob pattern
    domain: str
    fmt: str = "rime_yaml"  # "rime_yaml", "word_only_yaml", "thuocl_txt"
    min_weight: int = 0
    min_len: int = 2
    max_len: int = 14
    max_entries: int | None = None
    fixed_priority: int | None = None  # override weight-based priority (e.g. for constant-weight dicts)
    prefer_mid_len: bool = False  # when capping max_entries, prefer 3-8 char words on weight tie
    strip_wiki_meta: bool = False
    required: bool = False


# Pinyin-bearing sources are parsed FIRST so their verified readings populate `known_word_pinyin`
# before word-only sources (THUOCL, tencent_core) are converted.
LOCAL_RIME_SPECS: tuple[DictSpec, ...] = (
    # --- Existing core Rime cell dicts ---
    DictSpec("rime", "cn_dicts_cell/medication.dict.yaml", "medical", required=True),
    DictSpec("rime", "cn_dicts_cell/shulihua.dict.yaml", "stem", required=True),
    DictSpec("rime", "cn_dicts_cell/animal.dict.yaml", "stem"),
    DictSpec("rime", "cn_dicts_cell/computer.dict.yaml", "tech_industry", required=True),
    DictSpec("rime", "cn_dicts_cell/industry_product.dict.yaml", "tech_industry", required=True),
    DictSpec("rime", "cn_dicts_cell/inputmethod.dict.yaml", "tech_industry"),
    DictSpec("rime", "cn_dicts_cell/idiom.dict.yaml", "idiom", required=True),
    DictSpec("rime", "cn_dicts_cell/history.dict.yaml", "humanities", required=True),
    DictSpec("rime", "cn_dicts_cell/literature.dict.yaml", "humanities", required=True),
    DictSpec("rime", "cn_dicts_cell/place.dict.yaml", "geo_hot", required=True),
    DictSpec("rime", "cn_dicts_cell/geography.dict.yaml", "geo_hot", required=True),
    DictSpec("rime", "cn_dicts_cell/exthot.dict.yaml", "geo_hot", required=True),
    DictSpec("rime", "cn_dicts_cell/sport.dict.yaml", "composite_daily"),
    # --- High-value expanded local Rime cell dicts ---
    DictSpec(
        "rime",
        "cn_dicts_cell/composite.dict.yaml",
        "composite_daily",
        min_weight=3,
        min_len=3,
        max_len=10,
        max_entries=250_000,
    ),
    DictSpec(
        "rime",
        "cn_dicts_cell/food.dict.yaml",
        "composite_daily",
        min_len=2,
        max_len=10,
        max_entries=50_000,
        prefer_mid_len=True,
    ),
    DictSpec(
        "rime",
        "cn_dicts_cell/game.dict.yaml",
        "acg",
        min_len=2,
        max_len=10,
        max_entries=60_000,
        prefer_mid_len=True,
    ),
    DictSpec("rime", "cn_dicts_cell/luna.dict.yaml", "composite_daily", fixed_priority=1),
)

OPEN_CACHE_PINYIN_SPECS: tuple[DictSpec, ...] = (
    # --- amzxyz/rime-wanxiang-data categorized high-quality dicts (tone-marked pinyin) ---
    DictSpec("open", "wanxiang/extracted/dicts/yaopin.dict.yaml", "medical"),
    DictSpec("open", "wanxiang/extracted/dicts/yixue.dict.yaml", "medical"),
    DictSpec("open", "wanxiang/extracted/dicts/huaxue.dict.yaml", "stem"),
    DictSpec("open", "wanxiang/extracted/dicts/wuzhong.dict.yaml", "stem", min_weight=3),
    DictSpec("open", "wanxiang/extracted/dicts/diming.dict.yaml", "geo_hot"),
    DictSpec("open", "wanxiang/extracted/dicts/taifeng.dict.yaml", "geo_hot", fixed_priority=2),
    DictSpec("open", "wanxiang/extracted/dicts/fangyan.dict.yaml", "geo_hot", fixed_priority=2),
    DictSpec("open", "wanxiang/extracted/dicts/mingren.dict.yaml", "humanities"),
    DictSpec("open", "wanxiang/extracted/dicts/yiren.dict.yaml", "humanities"),
    DictSpec("open", "wanxiang/extracted/dicts/shici.dict.yaml", "humanities", min_weight=16),
    DictSpec("open", "wanxiang/extracted/dicts/duoyin.dict.yaml", "composite_daily"),
    # --- felixonmars/fcitx5-pinyin-zhwiki ---
    DictSpec(
        "open",
        "zhwiki/zhwiki-*.dict.yaml",
        "wiki",
        fixed_priority=None,  # handled via wiki length-aware priority (2 for 3-10 chars, 1 otherwise)
        strip_wiki_meta=True,
    ),
    DictSpec(
        "open",
        "zhwiki/zhwiktionary-*.dict.yaml",
        "wiki",
        fixed_priority=1,
        strip_wiki_meta=True,
    ),
    DictSpec("open", "zhwiki/web-slang-*.dict.yaml", "acg", fixed_priority=3),
    # --- outloudvi/mw2fcitx (Moegirlpedia) ---
    DictSpec(
        "open",
        "moegirl/moegirl.dict.yaml",
        "acg",
        fixed_priority=2,
        strip_wiki_meta=True,
    ),
    # --- gaboolic/rime-frost & iDvel/rime-ice modern extended dictionaries ---
    DictSpec("open", "rime_frost/ext.dict.yaml", "composite_daily", min_weight=3),
    DictSpec("open", "rime_ice/ext.dict.yaml", "composite_daily", fixed_priority=2),
)

WORD_ONLY_SPECS: tuple[DictSpec, ...] = (
    # --- Local Tencent core (29.6k high-frequency modern words) ---
    DictSpec("rime", "cn_dicts_common/tencent_core.dict.yaml", "composite_daily", fmt="word_only_yaml"),
    # --- thunlp/THUOCL (all 11 domains) ---
    DictSpec("open", "thuocl/THUOCL_medical.txt", "medical", fmt="thuocl_txt"),
    DictSpec("open", "thuocl/THUOCL_animal.txt", "stem", fmt="thuocl_txt"),
    DictSpec("open", "thuocl/THUOCL_IT.txt", "tech_industry", fmt="thuocl_txt"),
    DictSpec("open", "thuocl/THUOCL_car.txt", "tech_industry", fmt="thuocl_txt"),
    DictSpec("open", "thuocl/THUOCL_caijing.txt", "finance_law", fmt="thuocl_txt"),
    DictSpec("open", "thuocl/THUOCL_law.txt", "finance_law", fmt="thuocl_txt"),
    DictSpec("open", "thuocl/THUOCL_diming.txt", "geo_hot", fmt="thuocl_txt"),
    DictSpec("open", "thuocl/THUOCL_chengyu.txt", "idiom", fmt="thuocl_txt"),
    DictSpec("open", "thuocl/THUOCL_lishimingren.txt", "humanities", fmt="thuocl_txt"),
    DictSpec("open", "thuocl/THUOCL_poem.txt", "humanities", fmt="thuocl_txt"),
    DictSpec("open", "thuocl/THUOCL_food.txt", "composite_daily", fmt="thuocl_txt"),
)

# Polyphone & Chinese administrative place-name overrides (aligned with enrich_places_and_hotwords.py)
WORD_PINYIN_OVERRIDES: dict[str, str] = {
    "重庆": "chong qing", "重庆市": "chong qing shi",
    "厦门": "xia men", "厦门市": "xia men shi",
    "长沙": "chang sha", "长沙市": "chang sha shi",
    "长春": "chang chun", "长春市": "chang chun shi",
    "长治": "chang zhi", "长治市": "chang zhi shi",
    "朝阳": "chao yang", "朝阳市": "chao yang shi", "朝阳区": "chao yang qu",
    "西藏": "xi zang", "西藏自治区": "xi zang zi zhi qu", "藏族": "zang zu",
    "香港": "xiang gang", "澳门": "ao men", "台湾": "tai wan",
    "六安": "lu an", "六安市": "lu an shi",
    "六合": "lu he", "六合区": "lu he qu",
    "蚌埠": "beng bu", "蚌埠市": "beng bu shi",
    "亳州": "bo zhou", "亳州市": "bo zhou shi",
    "歙县": "she xian", "黟县": "yi xian", "蔚县": "yu xian", "单县": "shan xian",
    "任丘": "ren qiu", "任丘市": "ren qiu shi", "任县": "ren xian",
    "乐清": "yue qing", "乐清市": "yue qing shi",
    "乐山": "le shan", "乐山市": "le shan shi",
    "乐陵": "la ling", "乐陵市": "la ling shi",
    "乐亭": "lao ting", "乐亭县": "lao ting xian",
    "丽水": "li shui", "丽水市": "li shui shi",
    "丽江": "li jiang", "丽江市": "li jiang shi",
    "台州": "tai zhou", "台州市": "tai zhou shi",
    "天台": "tian tai", "天台县": "tian tai xian",
    "番禺": "pan yu", "番禺区": "pan yu qu",
    "东莞": "dong guan", "东莞市": "dong guan shi",
    "佛山": "fo shan", "佛山市": "fo shan shi",
    "禅城": "chan cheng", "禅城区": "chan cheng qu",
    "大埔": "da bu", "大埔县": "da bu xian", "澄海": "cheng hai",
    "百色": "bai se", "百色市": "bai se shi",
    "儋州": "dan zhou", "儋州市": "dan zhou shi",
    "涪陵": "fu ling", "涪陵区": "fu ling qu",
    "洪洞": "hong tong", "洪洞县": "hong tong xian",
    "繁峙": "fan shi", "繁峙县": "fan shi xian",
    "隰县": "xi xian", "解州": "hai zhou",
    "铅山": "yan shan", "铅山县": "yan shan xian",
    "余干": "yu gan", "余干县": "yu gan xian",
    "鄱阳": "po yang", "鄱阳县": "po yang xian",
    "盱眙": "xu yi", "盱眙县": "xu yi xian",
    "句容": "ju rong", "句容市": "ju rong shi",
    "银行": "yin hang", "央行": "yang hang", "会计": "kuai ji",
    "角色": "jue se", "主角": "zhu jue", "配角": "pei jue",
    "说服": "shuo fu", "下载": "xia zai", "加载": "jia zai",
    "处理": "chu li", "处置": "chu zhi", "处分": "chu fen",
    "调解": "tiao jie", "调研": "diao yan", "调查": "diao cha",
    "债券": "zhai quan", "证券": "zheng quan", "股票": "gu piao",
}

GEO_CHAR_READING_OVERRIDE: dict[str, str] = {
    "区": "qu", "县": "xian", "市": "shi", "省": "sheng", "镇": "zhen",
    "乡": "xiang", "村": "cun", "路": "lu", "街": "jie", "道": "dao",
    "河": "he", "江": "jiang", "湖": "hu", "山": "shan", "岛": "dao",
    "港": "gang", "湾": "wan", "城": "cheng", "州": "zhou", "藏": "zang",
}

PHARMA_CHAR_OVERRIDE: dict[str, str] = {
    "炔": "que",
    "羟": "qiang",
    "啶": "ding",
    "嘧": "mi",
    "唑": "zuo",
    "喹": "kui",
    "啉": "lin",
    "酞": "tai",
    "肽": "tai",
    "胍": "gua",
    "甾": "zai",
    "巯": "qiu",
    "酯": "zhi",
    "醚": "mi",
    "酮": "tong",
    "胺": "an",
    "氨": "an",
    "酰": "xian",
    "吡": "bi",
    "哌": "pai",
    "呋": "fu",
    "喃": "nan",
    "噻": "sai",
    "嗪": "qin",
    "泮": "pan",
    "氯": "lv",
    "溴": "xiu",
    "氟": "fu",
    "碘": "dian",
}

# Curated high-priority (priority=5) modern medical, pharma, HRT, endocrine,
# chemistry/STEM, AI/CS/systems engineering, and finance/law compounds with verified pinyin.
CURATED_PRIORITY5: tuple[tuple[str, str, str], ...] = (
    # --- HRT / Endocrine / Gynecology / Steroid Pharmacology ---
    ("左炔诺孕酮雌醚片", "zuo que nuo yun tong ci mi pian", "medical"),
    ("左炔诺孕酮炔雌醚片", "zuo que nuo yun tong que ci mi pian", "medical"),
    ("左炔诺孕酮", "zuo que nuo yun tong", "medical"),
    ("左炔诺孕酮片", "zuo que nuo yun tong pian", "medical"),
    ("雌醚片", "ci mi pian", "medical"),
    ("炔雌醚", "que ci mi", "medical"),
    ("炔雌醇", "que ci chun", "medical"),
    ("戊酸雌二醇", "wu suan ci er chun", "medical"),
    ("戊酸雌二醇片", "wu suan ci er chun pian", "medical"),
    ("补佳乐", "bu jia le", "medical"),
    ("苯甲酸雌二醇", "ben jia suan ci er chun", "medical"),
    ("苯甲酸雌二醇凝胶", "ben jia suan ci er chun ning jiao", "medical"),
    ("半水合雌二醇贴片", "ban shui he ci er chun tie pian", "medical"),
    ("雌二醇凝胶", "ci er chun ning jiao", "medical"),
    ("雌二醇", "ci er chun", "medical"),
    ("庚酸雌二醇", "geng suan ci er chun", "medical"),
    ("环戊丙酸雌二醇", "huan wu bing suan ci er chun", "medical"),
    ("醋酸环丙孕酮", "cu suan huan bing yun tong", "medical"),
    ("醋酸环丙孕酮片", "cu suan huan bing yun tong pian", "medical"),
    ("色普龙", "se pu long", "medical"),
    ("炔雌醇环丙孕酮片", "que ci chun huan bing yun tong pian", "medical"),
    ("屈螺酮炔雌醇片", "qu luo tong que ci chun pian", "medical"),
    ("优思明", "you si ming", "medical"),
    ("优思悦", "you si yue", "medical"),
    ("螺内酯", "luo nei zhi", "medical"),
    ("螺内酯片", "luo nei zhi pian", "medical"),
    ("比卡鲁胺", "bi ka lu an", "medical"),
    ("比卡鲁胺片", "bi ka lu an pian", "medical"),
    ("非那雄胺", "fei na xiong an", "medical"),
    ("非那雄胺片", "fei na xiong an pian", "medical"),
    ("度他雄胺", "du ta xiong an", "medical"),
    ("度他雄胺软胶囊", "du ta xiong an ruan jiao nang", "medical"),
    ("醋酸戈舍瑞林", "cu suan ge she rui lin", "medical"),
    ("亮丙瑞林", "liang bing rui lin", "medical"),
    ("曲普瑞林", "qu pu rui lin", "medical"),
    ("十一酸睾酮", "shi yi suan gao tong", "medical"),
    ("地屈孕酮", "di qu yun tong", "medical"),
    ("地屈孕酮片", "di qu yun tong pian", "medical"),
    ("微粒化黄体酮", "wei li hua huang ti tong", "medical"),
    ("黄体酮软胶囊", "huang ti tong ruan jiao nang", "medical"),
    ("醋酸甲羟孕酮", "cu suan jia qiang yun tong", "medical"),
    ("醋酸诺美孕酮", "cu suan nuo mei yun tong", "medical"),
    ("激素替代疗法", "ji su ti dai liao fa", "medical"),
    ("抗雄激素", "kang xiong ji su", "medical"),
    ("性激素六项", "xing ji su liu xiang", "medical"),
    ("药代动力学", "yao dai dong li xue", "medical"),
    ("药效动力学", "yao xiao dong li xue", "medical"),
    ("游离睾酮", "you li gao tong", "medical"),
    ("双氢睾酮", "shuang qing gao tong", "medical"),
    ("泌乳素", "mi ru su", "medical"),
    ("促黄体生成素", "cu huang ti sheng cheng su", "medical"),
    ("促卵泡生成素", "cu luan pao sheng cheng su", "medical"),
    ("促甲状腺激素", "cu jia zhuang xian ji su", "medical"),
    ("左甲状腺素钠片", "zuo jia zhuang xian su na pian", "medical"),
    ("优甲乐", "you jia le", "medical"),
    ("甲巯咪唑", "jia qiu mi zuo", "medical"),
    ("丙硫氧嘧啶", "bing liu yang mi ding", "medical"),
    ("多囊卵巢综合征", "duo nang luan chao zong he zheng", "medical"),
    ("甲状腺功能减退", "jia zhuang xian gong neng jian tui", "medical"),
    ("胰岛素抵抗", "yi dao su di kang", "medical"),

    # --- GLP-1 / Metabolic / Cardiovascular ---
    ("司美格鲁肽", "si mei ge lu tai", "medical"),
    ("替尔泊肽", "ti er bo tai", "medical"),
    ("利拉鲁肽", "li la lu tai", "medical"),
    ("度拉糖肽", "du la tang tai", "medical"),
    ("二甲双胍", "er jia shuang gua", "medical"),
    ("达格列净", "da ge lie jing", "medical"),
    ("恩格列净", "en ge lie jing", "medical"),
    ("西格列汀", "xi ge lie ting", "medical"),
    ("阿卡波糖", "a ka bo tang", "medical"),
    ("阿托伐他汀", "a tuo fa ta ting", "medical"),
    ("瑞舒伐他汀", "rui shu fa ta ting", "medical"),
    ("匹伐他汀", "pi fa ta ting", "medical"),
    ("依折麦布", "yi zhe mai bu", "medical"),
    ("氨氯地平", "an lv di ping", "medical"),
    ("硝苯地平控释片", "xiao ben di ping kong shi pian", "medical"),
    ("氯沙坦", "lv sha tan", "medical"),
    ("厄贝沙坦", "e bei sha tan", "medical"),
    ("缬沙坦", "xie sha tan", "medical"),
    ("替米沙坦", "ti mi sha tan", "medical"),
    ("沙库巴曲缬沙坦", "sha ku ba qu xie sha tan", "medical"),
    ("美托洛尔", "mei tuo luo er", "medical"),
    ("比索洛尔", "bi suo luo er", "medical"),
    ("普萘洛尔", "pu nai luo er", "medical"),
    ("阿司匹林肠溶片", "a si pi lin chang rong pian", "medical"),
    ("氯吡格雷", "lv bi ge lei", "medical"),
    ("利伐沙班", "li fa sha ban", "medical"),

    # --- Antiviral / Antibiotic / Anti-inflammatory / GI / Allergy ---
    ("奥司他韦", "ao si ta wei", "medical"),
    ("玛巴洛沙韦", "ma ba luo sha wei", "medical"),
    ("奈玛特韦", "nai ma te wei", "medical"),
    ("利托那韦", "li tuo na wei", "medical"),
    ("阿昔洛韦", "a xi luo wei", "medical"),
    ("伐昔洛韦", "fa xi luo wei", "medical"),
    ("阿莫西林", "a mo xi lin", "medical"),
    ("阿莫西林克拉维酸钾", "a mo xi lin ke la wei suan jia", "medical"),
    ("头孢克肟", "tou bao ke wo", "medical"),
    ("头孢呋辛", "tou bao fu xin", "medical"),
    ("头孢地尼", "tou bao di ni", "medical"),
    ("阿奇霉素", "a qi mei su", "medical"),
    ("克拉霉素", "ke la mei su", "medical"),
    ("左氧氟沙星", "zuo yang fu sha xing", "medical"),
    ("莫西沙星", "mo xi sha xing", "medical"),
    ("多西环素", "duo xi huan su", "medical"),
    ("米诺环素", "mi nuo huan su", "medical"),
    ("甲硝唑", "jia xiao zuo", "medical"),
    ("氟康唑", "fu kang zuo", "medical"),
    ("伊曲康唑", "yi qu kang zuo", "medical"),
    ("布洛芬", "bu luo fen", "medical"),
    ("布洛芬缓释胶囊", "bu luo fen huan shi jiao nang", "medical"),
    ("对乙酰氨基酚", "dui yi xian an ji fen", "medical"),
    ("洛索洛芬钠", "luo suo luo fen na", "medical"),
    ("塞来昔布", "sai lai xi bu", "medical"),
    ("双氯芬酸钠", "shuang lv fen suan na", "medical"),
    ("依托考昔", "yi tuo kao xi", "medical"),
    ("奥美拉唑", "ao mei la zuo", "medical"),
    ("艾司奥美拉唑", "ai si ao mei la zuo", "medical"),
    ("雷贝拉唑", "lei bei la zuo", "medical"),
    ("泮托拉唑", "pan tuo la zuo", "medical"),
    ("法莫替丁", "fa mo ti ding", "medical"),
    ("铝碳酸镁", "lv tan suan mei", "medical"),
    ("莫沙必利", "mo sha bi li", "medical"),
    ("多潘立酮", "duo pan li tong", "medical"),
    ("蒙脱石散", "meng tuo shi san", "medical"),
    ("甲钴胺", "jia gu an", "medical"),
    ("氯雷他定", "lv lei ta ding", "medical"),
    ("地氯雷他定", "di lv lei ta ding", "medical"),
    ("西替利嗪", "xi ti li qin", "medical"),
    ("非索非那定", "fei suo fei na ding", "medical"),
    ("孟鲁司特钠", "meng lu si te na", "medical"),
    ("布地奈德", "bu di nai de", "medical"),
    ("氟替卡松", "fu ti ka song", "medical"),
    ("沙丁胺醇", "sha ding an chun", "medical"),
    ("氨溴索", "an xiu suo", "medical"),
    ("乙酰半胱氨酸", "yi xian ban guang an suan", "medical"),
    ("右美沙芬", "you mei sha fen", "medical"),

    # --- Psychiatry / Neurology / Sleep / Dermatology / Clinical Labs ---
    ("帕罗西汀", "pa luo xi ting", "medical"),
    ("舍曲林", "she qu lin", "medical"),
    ("艾司西酞普兰", "ai si xi tai pu lan", "medical"),
    ("氟西汀", "fu xi ting", "medical"),
    ("氟伏沙明", "fu fu sha ming", "medical"),
    ("文拉法辛", "wen la fa xin", "medical"),
    ("度洛西汀", "du luo xi ting", "medical"),
    ("米氮平", "mi dan ping", "medical"),
    ("安非他酮", "an fei ta tong", "medical"),
    ("伏硫西汀", "fu liu xi ting", "medical"),
    ("曲唑酮", "qu zuo tong", "medical"),
    ("喹硫平", "kui liu ping", "medical"),
    ("奥氮平", "ao dan ping", "medical"),
    ("阿立哌唑", "a li pai zuo", "medical"),
    ("利培酮", "li pei tong", "medical"),
    ("丙戊酸钠", "bing wu suan na", "medical"),
    ("拉莫三嗪", "la mo san qin", "medical"),
    ("奥卡西平", "ao ka xi ping", "medical"),
    ("左乙拉西坦", "zuo yi la xi tan", "medical"),
    ("碳酸锂", "tan suan li", "medical"),
    ("右佐匹克隆", "you zuo pi ke long", "medical"),
    ("唑吡坦", "zuo bi tan", "medical"),
    ("阿普唑仑", "a pu zuo lun", "medical"),
    ("艾司唑仑", "ai si zuo lun", "medical"),
    ("氯硝西泮", "lv xiao xi pan", "medical"),
    ("劳拉西泮", "lao la xi pan", "medical"),
    ("哌甲酯", "pai jia zhi", "medical"),
    ("托莫西汀", "tuo mo xi ting", "medical"),
    ("加巴喷丁", "jia ba pen ding", "medical"),
    ("普瑞巴林", "pu rui ba lin", "medical"),
    ("异维甲酸", "yi wei jia suan", "medical"),
    ("阿达帕林", "a da pa lin", "medical"),
    ("米诺地尔", "mi nuo di er", "medical"),
    ("骨化三醇", "gu hua san chun", "medical"),
    ("单克隆抗体", "dan ke long kang ti", "medical"),
    ("双特异性抗体", "shuang te yi xing kang ti", "medical"),
    ("血脑屏障", "xue nao ping zhang", "medical"),
    ("首过效应", "shou guo xiao ying", "medical"),
    ("生物利用度", "sheng wu li yong du", "medical"),
    ("血药浓度", "xue yao nong du", "medical"),
    ("糖化血红蛋白", "tang hua xue hong dan bai", "medical"),
    ("谷丙转氨酶", "gu bing zhuan an mei", "medical"),
    ("谷草转氨酶", "gu cao zhuan an mei", "medical"),
    ("低密度脂蛋白", "di mi du zhi dan bai", "medical"),
    ("去甲肾上腺素", "qu jia shen shang xian su", "medical"),
    ("五羟色胺", "wu qiang se an", "medical"),
    ("乙酰胆碱", "yi xian dan jian", "medical"),

    # --- STEM / Chemistry / Physics / Mathematics ---
    ("四氢呋喃", "si qing fu nan", "stem"),
    ("二甲基亚砜", "er jia ji ya feng", "stem"),
    ("二氯甲烷", "er lv jia wan", "stem"),
    ("乙酸乙酯", "yi suan yi zhi", "stem"),
    ("过氧化氢", "guo yang hua qing", "stem"),
    ("高锰酸钾", "gao meng suan jia", "stem"),
    ("重铬酸钾", "zhong ge suan jia", "stem"),
    ("次氯酸钠", "ci lv suan na", "stem"),
    ("碳酸氢钠", "tan suan qing na", "stem"),
    ("氢氧化钠", "qing yang hua na", "stem"),
    ("聚四氟乙烯", "ju si fu yi xi", "stem"),
    ("聚碳酸酯", "ju tan suan zhi", "stem"),
    ("聚苯乙烯", "ju ben yi xi", "stem"),
    ("石墨烯", "shi mo xi", "stem"),
    ("碳纳米管", "tan na mi guan", "stem"),
    ("钙钛矿", "gai tai kuang", "stem"),
    ("拓扑绝缘体", "tuo pu jue yuan ti", "stem"),
    ("量子纠缠", "liang zi jiu chan", "stem"),
    ("量子隧穿", "liang zi sui chuan", "stem"),
    ("波函数坍缩", "bo han shu tan suo", "stem"),
    ("薛定谔方程", "xue ding e fang cheng", "stem"),
    ("麦克斯韦方程组", "mai ke si wei fang cheng zu", "stem"),
    ("纳维斯托克斯方程", "na wei si tuo ke si fang cheng", "stem"),
    ("傅里叶变换", "fu li ye bian huan", "stem"),
    ("拉普拉斯变换", "la pu la si bian huan", "stem"),
    ("主成分分析", "zhu cheng fen fen xi", "stem"),
    ("奇异值分解", "qi yi zhi fen jie", "stem"),
    ("特征值分解", "te zheng zhi fen jie", "stem"),
    ("贝叶斯定理", "bei ye si ding li", "stem"),
    ("马尔可夫链", "ma er ke fu lian", "stem"),
    ("蒙特卡洛模拟", "meng te ka luo mo ni", "stem"),
    ("拉格朗日乘数法", "la ge lang ri cheng shu fa", "stem"),
    ("黎曼猜想", "li man cai xiang", "stem"),
    ("哥德巴赫猜想", "ge de ba he cai xiang", "stem"),
    ("费马大定理", "fei ma da ding li", "stem"),
    ("亲核取代", "qin he qu dai", "stem"),
    ("亲电加成", "qin dian jia cheng", "stem"),
    ("催化加氢", "cui hua jia qing", "stem"),
    ("氧化还原反应", "yang hua huan yuan fan ying", "stem"),

    # --- AI / ML / Systems CS / Software Engineering ---
    ("梯度下降", "ti du xia jiang", "tech_industry"),
    ("梯度下降算法", "ti du xia jiang suan fa", "tech_industry"),
    ("随机梯度下降", "sui ji ti du xia jiang", "tech_industry"),
    ("反向传播", "fan xiang chuan bo", "tech_industry"),
    ("注意力机制", "zhu yi li ji zhi", "tech_industry"),
    ("多头注意力", "duo tou zhu yi li", "tech_industry"),
    ("分组查询注意力", "fen zu cha xun zhu yi li", "tech_industry"),
    ("旋转位置编码", "xuan zhuan wei zhi bian ma", "tech_industry"),
    ("量化感知训练", "liang hua gan zhi xun lian", "tech_industry"),
    ("后训练量化", "hou xun lian liang hua", "tech_industry"),
    ("重要性矩阵", "zhong yao xing ju zhen", "tech_industry"),
    ("混合专家模型", "hun he zhuan jia mo xing", "tech_industry"),
    ("低秩微调", "di zhi wei tiao", "tech_industry"),
    ("监督微调", "jian du wei tiao", "tech_industry"),
    ("持续预训练", "chi xu yu xun lian", "tech_industry"),
    ("直接偏好优化", "zhi jie pian hao you hua", "tech_industry"),
    ("近端策略优化", "jin duan ce lve you hua", "tech_industry"),
    ("强化学习", "qiang hua xue xi", "tech_industry"),
    ("知识蒸馏", "zhi shi zheng liu", "tech_industry"),
    ("交叉熵损失", "jiao cha shang sun shi", "tech_industry"),
    ("余弦退火", "yu xian tui huo", "tech_industry"),
    ("层归一化", "ceng gui yi hua", "tech_industry"),
    ("残差连接", "can cha lian jie", "tech_industry"),
    ("键值缓存", "jian zhi huan cun", "tech_industry"),
    ("推测解码", "tui ce jie ma", "tech_industry"),
    ("束搜索", "shu sou suo", "tech_industry"),
    ("核采样", "he cai yang", "tech_industry"),
    ("大语言模型", "da yu yan mo xing", "tech_industry"),
    ("多模态大模型", "duo mo tai da mo xing", "tech_industry"),
    ("检索增强生成", "jian suo zeng qiang sheng cheng", "tech_industry"),
    ("向量数据库", "xiang liang shu ju ku", "tech_industry"),
    ("上下文窗口", "shang xia wen chuang kou", "tech_industry"),
    ("词元化", "ci yuan hua", "tech_industry"),
    ("字节对编码", "zi jie dui bian ma", "tech_industry"),
    ("算子融合", "suan zi rong he", "tech_industry"),
    ("连续批处理", "lian xu pi chu li", "tech_industry"),
    ("分页注意力", "fen ye zhu yi li", "tech_industry"),
    ("混合精度训练", "hun he jing du xun lian", "tech_industry"),
    ("梯度累积", "ti du lei ji", "tech_industry"),
    ("张量并行", "zhang liang bing xing", "tech_industry"),
    ("流水线并行", "liu shui xian bing xing", "tech_industry"),
    ("零拷贝", "ling kao bei", "tech_industry"),
    ("无锁队列", "wu suo dui lie", "tech_industry"),
    ("内存泄漏", "nei cun xie lou", "tech_industry"),
    ("内存对齐", "nei cun dui qi", "tech_industry"),
    ("伪共享", "wei gong xiang", "tech_industry"),
    ("原子操作", "yuan zi cao zuo", "tech_industry"),
    ("读写锁", "du xie suo", "tech_industry"),
    ("竞态条件", "jing tai tiao jian", "tech_industry"),
    ("死锁检测", "si suo jian ce", "tech_industry"),
    ("缓冲区溢出", "huan chong qu yi chu", "tech_industry"),
    ("空指针解引用", "kong zhi zhen jie yin yong", "tech_industry"),
    ("悬空指针", "xuan kong zhi zhen", "tech_industry"),
    ("引用计数", "yin yong ji shu", "tech_industry"),
    ("垃圾回收", "la ji hui shou", "tech_industry"),
    ("协程调度", "xie cheng diao du", "tech_industry"),
    ("事件循环", "shi jian xun huan", "tech_industry"),
    ("多路复用", "duo lu fu yong", "tech_industry"),
    ("反向代理", "fan xiang dai li", "tech_industry"),
    ("负载均衡", "fu zai jun heng", "tech_industry"),
    ("熔断降级", "rong duan jiang ji", "tech_industry"),
    ("一致性哈希", "yi zhi xing ha xi", "tech_industry"),
    ("分布式锁", "fen bu shi suo", "tech_industry"),
    ("最终一致性", "zui zhong yi zhi xing", "tech_industry"),
    ("两阶段提交", "liang jie duan ti jiao", "tech_industry"),
    ("消息队列", "xiao xi dui lie", "tech_industry"),
    ("微服务架构", "wei fu wu jia gou", "tech_industry"),
    ("容器编排", "rong qi bian pai", "tech_industry"),
    ("灰度发布", "hui du fa bu", "tech_industry"),
    ("可观测性", "ke guan ce xing", "tech_industry"),
    ("链路追踪", "lian lu zhui zong", "tech_industry"),
    ("端到端加密", "duan dao duan jia mi", "tech_industry"),
    ("非对称加密", "fei dui cheng jia mi", "tech_industry"),
    ("零知识证明", "ling zhi shi zheng ming", "tech_industry"),
    ("同态加密", "tong tai jia mi", "tech_industry"),
    ("虚拟内存", "xu ni nei cun", "tech_industry"),
    ("系统调用", "xi tong diao yong", "tech_industry"),
    ("上下文切换", "shang xia wen qie huan", "tech_industry"),
    ("输入法引擎", "shu ru fa yin qing", "tech_industry"),
    ("小鹤双拼", "xiao he shuang pin", "tech_industry"),
    ("微软双拼", "wei ruan shuang pin", "tech_industry"),
    ("自然码", "zi ran ma", "tech_industry"),

    # --- Finance / Economics / Corporate & Civil/Criminal Law ---
    ("量化宽松", "liang hua kuan song", "finance_law"),
    ("融资融券", "rong zi rong quan", "finance_law"),
    ("资产负债表", "zi chan fu zhai biao", "finance_law"),
    ("现金流量表", "xian jin liu liang biao", "finance_law"),
    ("利润分配表", "li run fen pei biao", "finance_law"),
    ("市盈率", "shi ying lv", "finance_law"),
    ("市净率", "shi jing lv", "finance_law"),
    ("净资产收益率", "jing zi chan shou yi lv", "finance_law"),
    ("可转换债券", "ke zhuan huan zhai quan", "finance_law"),
    ("交易型开放式指数基金", "jiao yi xing kai fang shi zhi shu ji jin", "finance_law"),
    ("公募基金", "gong mu ji jin", "finance_law"),
    ("私募股权基金", "si mu gu quan ji jin", "finance_law"),
    ("风险投资", "feng xian tou zi", "finance_law"),
    ("股权质押", "gu quan zhi ya", "finance_law"),
    ("股权激励计划", "gu quan ji li ji hua", "finance_law"),
    ("首次公开募股", "shou ci gong kai mu gu", "finance_law"),
    ("存款准备金率", "cun kuan zhun bei jin lv", "finance_law"),
    ("公开市场操作", "gong kai shi chang cao zuo", "finance_law"),
    ("美联储加息", "mei lian chu jia xi", "finance_law"),
    ("收益率曲线", "shou yi lv qu xian", "finance_law"),
    ("信用违约互换", "xin yong wei yue hu huan", "finance_law"),
    ("资产证券化", "zi chan zheng quan hua", "finance_law"),
    ("做空机制", "zuo kong ji zhi", "finance_law"),
    ("熔断机制", "rong duan ji zhi", "finance_law"),
    ("通胀预期", "tong zhang yu qi", "finance_law"),
    ("跨境支付", "kua jing zhi fu", "finance_law"),
    ("数字人民币", "shu zi ren min bi", "finance_law"),
    ("反洗钱合规", "fan xi qian he gui", "finance_law"),
    ("内幕交易罪", "nei mu jiao yi zui", "finance_law"),
    ("反垄断法", "fan long duan fa", "finance_law"),
    ("中华人民共和国民法典", "zhong hua ren min gong he guo min fa dian", "finance_law"),
    ("知识产权保护", "zhi shi chan quan bao hu", "finance_law"),
    ("不可抗力条款", "bu ke kang li tiao kuan", "finance_law"),
    ("连带赔偿责任", "lian dai pei chang ze ren", "finance_law"),
    ("诉讼时效", "su song shi xiao", "finance_law"),
    ("行政复议", "xing zheng fu yi", "finance_law"),
    ("行政诉讼", "xing zheng su song", "finance_law"),
    ("取保候审", "qu bao hou shen", "finance_law"),
    ("正当防卫", "zheng dang fang wei", "finance_law"),
    ("无罪推定", "wu zui tui ding", "finance_law"),
    ("举证责任倒置", "ju zheng ze ren dao zhi", "finance_law"),
    ("强制执行", "qiang zhi zhi xing", "finance_law"),
    ("劳动仲裁", "lao dong zhong cai", "finance_law"),
    ("竞业限制协议", "jing ye xian zhi xie yi", "finance_law"),
    ("商业秘密侵权", "shang ye mi mi qin quan", "finance_law"),
    ("反不正当竞争法", "fan bu zheng dang jing zheng fa", "finance_law"),
    ("个人信息保护法", "ge ren xin xi bao hu fa", "finance_law"),
    ("数据安全法", "shu ju an quan fa", "finance_law"),
    ("网络安全法", "wang luo an quan fa", "finance_law"),
)

_U_UMLAUT_MAP = str.maketrans({
    "ü": "v",
    "ǖ": "v",
    "ǘ": "v",
    "ǚ": "v",
    "ǜ": "v",
    "Ü": "v",
    "Ǖ": "v",
    "Ǘ": "v",
    "Ǚ": "v",
    "Ǜ": "v",
})


def normalize_syllable(raw: str) -> str:
    """Normalize a single Rime/Wanxiang/toned pinyin syllable to match BASE_SYLLABLES."""
    s = raw.strip().translate(_U_UMLAUT_MAP).lower()
    if not s:
        return ""
    if not s.isascii():
        # Decompose accented vowels (ā -> a + combining macron, etc.), preserve u + diaeresis -> v
        nfd = unicodedata.normalize("NFD", s).replace("u\u0308", "v")
        s = "".join(ch for ch in nfd if unicodedata.category(ch) != "Mn")
    s = re.sub(r"[^a-z]", "", s)
    if s in ("lue", "nue"):
        return s[0] + "ve"
    if len(s) >= 2 and s[0] in ("j", "q", "x", "y") and s[1] == "v":
        return s[0] + "u" + s[2:]
    return s


def validate_entry(
    word: str,
    pinyin_tokens: list[str],
    min_len: int = 2,
    max_len: int = 14,
) -> str | None:
    """Validate pure CJK word (min_len..max_len) & syllable list; return space-sep pinyin or None."""
    wl = len(word)
    if not (min_len <= wl <= max_len):
        return None
    if not CJK_ONLY_RE.match(word):
        return None
    if len(pinyin_tokens) != wl:
        return None
    norm_tokens: list[str] = []
    for tok in pinyin_tokens:
        syl = normalize_syllable(tok)
        if not syl or not ALPHA_ONLY_RE.match(syl) or syl not in BASE_SYLLABLES:
            return None
        norm_tokens.append(syl)
    return " ".join(norm_tokens)


def rime_weight_to_priority(wt: int) -> int:
    if wt >= 100:
        return 4
    if wt >= 10:
        return 3
    if wt >= 1:
        return 2
    return 1


def thuocl_freq_to_priority(freq: int) -> int:
    if freq >= 10_000:
        return 4
    if freq >= 1_000:
        return 3
    if freq >= 100:
        return 2
    return 1


def _parse_int(raw: str, default: int = 0) -> int:
    try:
        return int(raw.strip())
    except (ValueError, AttributeError):
        return default


def _resolve_rime_root(rime_dir: str) -> str:
    """Allow passing either `~/.local/share/fcitx5/rime` or `.../cn_dicts_cell`."""
    d = os.path.abspath(os.path.expanduser(rime_dir))
    if os.path.basename(d) == "cn_dicts_cell":
        return os.path.dirname(d)
    return d


def _resolve_spec_paths(spec: DictSpec, rime_root: str, open_cache_dir: str) -> list[str]:
    base = rime_root if spec.source_root == "rime" else os.path.abspath(os.path.expanduser(open_cache_dir))
    pat = os.path.join(base, spec.rel_pattern)
    if any(ch in spec.rel_pattern for ch in "*?[]"):
        matches = sorted(p for p in glob.glob(pat) if os.path.isfile(p))
        return matches
    if os.path.isfile(pat):
        return [pat]
    # Legacy fallback: if user passed a flat cell dir containing just the filename
    flat = os.path.join(base, os.path.basename(spec.rel_pattern))
    if os.path.isfile(flat):
        return [flat]
    if spec.required:
        raise FileNotFoundError(f"Required dictionary not found: {pat}")
    return []


def parse_rime_yaml(path: str, spec: DictSpec) -> list[tuple[str, str, int]]:
    """Parse a pinyin-bearing Rime `.dict.yaml` into validated `(word, norm_py, priority)` tuples."""
    raw_rows: list[tuple[str, str, int, int]] = []  # (word, norm_py, weight, priority)
    is_zhwiki = os.path.basename(path).startswith("zhwiki-")
    in_body = False

    with open(path, "r", encoding="utf-8", errors="replace") as f:
        for line in f:
            s = line.strip()
            if not in_body:
                if s == "...":
                    in_body = True
                continue
            if not s or s.startswith("#"):
                continue
            parts = s.split("\t")
            if len(parts) < 2:
                continue
            word = parts[0].strip()
            wl = len(word)
            if not (spec.min_len <= wl <= spec.max_len):
                continue
            if not CJK_ONLY_RE.match(word):
                continue
            if spec.strip_wiki_meta and WIKI_META_NOISE_RE.search(word):
                continue

            wt = _parse_int(parts[2], 0) if len(parts) >= 3 else 0
            if wt < spec.min_weight:
                continue

            py_col = parts[1].strip()
            raw_tokens = [tok.split(";")[0].strip() for tok in py_col.split() if tok.strip()]
            norm_py = validate_entry(word, raw_tokens, min_len=spec.min_len, max_len=spec.max_len)
            if norm_py is None:
                continue

            if spec.fixed_priority is not None:
                prio = spec.fixed_priority
            elif is_zhwiki:
                prio = 2 if 3 <= wl <= 10 else 1
            else:
                prio = rime_weight_to_priority(wt)

            raw_rows.append((word, norm_py, wt, prio))

    if spec.max_entries is not None and len(raw_rows) > spec.max_entries:
        if spec.prefer_mid_len:
            raw_rows.sort(
                key=lambda r: (
                    -r[2],
                    0 if 3 <= len(r[0]) <= 8 else 1,
                    len(r[0]),
                    r[0],
                )
            )
        else:
            raw_rows.sort(key=lambda r: (-r[2], r[0]))
        raw_rows = raw_rows[: spec.max_entries]

    return [(w, py, prio) for w, py, _, prio in raw_rows]


class WordPinyinConverter:
    """High-accuracy Chinese word -> space-separated Mandarin pinyin converter."""

    def __init__(
        self,
        known_word_pinyin: dict[str, str],
        sqlite_path: str | None = None,
    ) -> None:
        self.known_word_pinyin = known_word_pinyin
        self.sqlite_words: dict[str, str] = {}
        self.sqlite_char_py: dict[str, str] = {}
        self._pypinyin = None
        self._pypinyin_style_normal = None

        # Try pypinyin + pypinyin_dict (best phrase-level polyphone accuracy)
        try:
            import pypinyin
            from pypinyin import Style

            self._pypinyin = pypinyin
            self._pypinyin_style_normal = Style.NORMAL
            try:
                from pypinyin_dict.phrase_pinyin_data import cc_cedict, large_pinyin

                large_pinyin.load()
                cc_cedict.load()
                print("[LEXICON-V4] Word-only converter: loaded pypinyin + large_pinyin + cc_cedict", flush=True)
            except Exception as exc:
                print(f"[LEXICON-V4] Word-only converter: pypinyin loaded (phrase dicts unavailable: {exc})", flush=True)
        except ImportError:
            print("[LEXICON-V4] Word-only converter: pypinyin not installed; using Rime/SQLite fallback", flush=True)

        # Load SQLite lookup tables as verified dictionary & char fallback
        if sqlite_path and os.path.isfile(sqlite_path):
            try:
                con = sqlite3.connect(f"file:{sqlite_path}?mode=ro", uri=True)
                for word, syls in con.execute(
                    "SELECT word, syls FROM base_words WHERE length(word) >= 2 ORDER BY weight DESC"
                ):
                    if word not in self.sqlite_words and word not in self.known_word_pinyin:
                        self.sqlite_words[word] = syls
                for ch, readings in con.execute("SELECT ch, readings FROM char_pinyin"):
                    if ch and readings:
                        first = readings.split(",")[0].strip()
                        norm = normalize_syllable(first)
                        if norm in BASE_SYLLABLES:
                            self.sqlite_char_py[ch] = norm
                con.close()
                print(
                    f"[LEXICON-V4] Loaded SQLite fallback: {len(self.sqlite_words):,} extra words, "
                    f"{len(self.sqlite_char_py):,} char readings",
                    flush=True,
                )
            except Exception as exc:
                print(f"[LEXICON-V4] SQLite fallback skipped ({exc})", flush=True)

    def convert(self, word: str, domain: str) -> str | None:
        # 1. Explicit curated polyphone / place-name overrides
        ov = WORD_PINYIN_OVERRIDES.get(word)
        if ov is not None:
            return validate_entry(word, ov.split())

        # 2. Verified human-curated Rime / Wanxiang / zhwiki pinyin
        known = self.known_word_pinyin.get(word)
        if known is not None:
            return known

        # 3. Exact word in NexIME rime_base_words.sqlite
        sq_syls = self.sqlite_words.get(word)
        if sq_syls is not None:
            v = validate_entry(word, sq_syls.split())
            if v is not None:
                return v

        # 4. pypinyin (+ large_pinyin + cc_cedict) with domain-aware char overrides
        if self._pypinyin is not None:
            raw_syls = self._pypinyin.lazy_pinyin(
                word,
                style=self._pypinyin_style_normal,
                v_to_u=False,
                errors=lambda _: [""],
            )
            if len(raw_syls) == len(word):
                tokens: list[str] = []
                for ch, syl in zip(word, raw_syls):
                    if domain in ("medical", "stem") and ch in PHARMA_CHAR_OVERRIDE:
                        tokens.append(PHARMA_CHAR_OVERRIDE[ch])
                    elif domain == "geo_hot" and ch in GEO_CHAR_READING_OVERRIDE:
                        tokens.append(GEO_CHAR_READING_OVERRIDE[ch])
                    else:
                        tokens.append(syl)
                v = validate_entry(word, tokens)
                if v is not None:
                    return v

        # 5. Offline char-by-char fallback from SQLite char_pinyin
        if self.sqlite_char_py:
            tokens = []
            for ch in word:
                if domain in ("medical", "stem") and ch in PHARMA_CHAR_OVERRIDE:
                    tokens.append(PHARMA_CHAR_OVERRIDE[ch])
                elif domain == "geo_hot" and ch in GEO_CHAR_READING_OVERRIDE:
                    tokens.append(GEO_CHAR_READING_OVERRIDE[ch])
                else:
                    py = self.sqlite_char_py.get(ch)
                    if not py:
                        return None
                    tokens.append(py)
            return validate_entry(word, tokens)

        return None


def parse_word_only_dict(
    path: str,
    spec: DictSpec,
    converter: WordPinyinConverter,
) -> list[tuple[str, str, int]]:
    """Parse THUOCL `.txt` or word-only Rime `.dict.yaml` (e.g. `tencent_core.dict.yaml`)."""
    entries: list[tuple[str, str, int]] = []
    is_yaml = spec.fmt == "word_only_yaml"
    in_body = not is_yaml

    with open(path, "r", encoding="utf-8", errors="replace") as f:
        for line in f:
            s = line.strip()
            if not in_body:
                if s == "...":
                    in_body = True
                continue
            if not s or s.startswith("#"):
                continue
            parts = s.split("\t") if "\t" in s else s.split()
            if not parts:
                continue
            word = parts[0].strip()
            wl = len(word)
            if not (spec.min_len <= wl <= spec.max_len):
                continue
            if not CJK_ONLY_RE.match(word):
                continue

            wt = _parse_int(parts[1], 0) if len(parts) >= 2 else 0
            if wt < spec.min_weight:
                continue

            norm_py = converter.convert(word, spec.domain)
            if norm_py is None:
                continue

            if spec.fixed_priority is not None:
                prio = spec.fixed_priority
            elif spec.fmt == "thuocl_txt":
                prio = thuocl_freq_to_priority(wt)
            else:
                prio = rime_weight_to_priority(wt)

            entries.append((word, norm_py, prio))

    return entries


def build_lexicon(
    rime_dir: str,
    open_cache_dir: str,
    out_path: str,
    sqlite_path: str | None = DEFAULT_SQLITE_PATH,
) -> dict[str, int]:
    """Build deduplicated mega domain lexicon TSV.gz and return per-domain counts."""
    t0 = time.time()
    rime_root = _resolve_rime_root(rime_dir)

    # (word, norm_py) -> (domain, priority)
    lexicon: dict[tuple[str, str], tuple[str, int]] = {}
    # Best known human-curated pinyin per word (prefers higher domain rank & higher priority)
    known_word_pinyin: dict[str, tuple[str, int, int]] = {}  # word -> (norm_py, domain_rank, prio)
    source_counts: list[tuple[str, str, int]] = []  # (label, domain, parsed_count)

    def _merge(word: str, norm_py: str, domain: str, prio: int, record_known: bool) -> None:
        key = (word, norm_py)
        prev = lexicon.get(key)
        if prev is None:
            lexicon[key] = (domain, prio)
        else:
            prev_dom, prev_prio = prev
            best_dom = domain if DOMAIN_RANK[domain] > DOMAIN_RANK[prev_dom] else prev_dom
            best_prio = max(prev_prio, prio)
            lexicon[key] = (best_dom, best_prio)

        if record_known:
            dr = DOMAIN_RANK[domain]
            kp = known_word_pinyin.get(word)
            if kp is None or (prio, dr) > (kp[2], kp[1]):
                known_word_pinyin[word] = (norm_py, dr, prio)

    # Pass 1: Ingest ALL pinyin-bearing dicts (local Rime + open_dicts_cache)
    for spec in (*LOCAL_RIME_SPECS, *OPEN_CACHE_PINYIN_SPECS):
        paths = _resolve_spec_paths(spec, rime_root, open_cache_dir)
        for fpath in paths:
            parsed = parse_rime_yaml(fpath, spec)
            rel_base = rime_root if spec.source_root == "rime" else os.path.abspath(os.path.expanduser(open_cache_dir))
            tag = f"{spec.source_root}:{os.path.relpath(fpath, rel_base)}"
            source_counts.append((tag, spec.domain, len(parsed)))
            for word, norm_py, prio in parsed:
                _merge(word, norm_py, spec.domain, prio, record_known=True)

    # Pass 2: Ingest word-only dicts (THUOCL 11 domains + tencent_core) using verified lookup + pypinyin
    known_map = {w: py for w, (py, _, _) in known_word_pinyin.items()}
    converter = WordPinyinConverter(known_map, sqlite_path=sqlite_path)
    for spec in WORD_ONLY_SPECS:
        paths = _resolve_spec_paths(spec, rime_root, open_cache_dir)
        for fpath in paths:
            parsed = parse_word_only_dict(fpath, spec, converter)
            rel_base = rime_root if spec.source_root == "rime" else os.path.abspath(os.path.expanduser(open_cache_dir))
            tag = f"{spec.source_root}:{os.path.relpath(fpath, rel_base)}"
            source_counts.append((tag, spec.domain, len(parsed)))
            for word, norm_py, prio in parsed:
                _merge(word, norm_py, spec.domain, prio, record_known=False)

    # Pass 3: Inject curated priority=5 compounds (always wins exclusively for each curated word)
    curated_words = {w for w, _, _ in CURATED_PRIORITY5}
    for k in [k for k in lexicon if k[0] in curated_words]:
        del lexicon[k]

    curated_added = 0
    for word, py_str, domain in CURATED_PRIORITY5:
        norm_py = validate_entry(word, py_str.split())
        if norm_py is None:
            raise ValueError(f"Invalid curated entry: word={word!r}, py={py_str!r}")
        if domain not in DOMAIN_RANK:
            raise ValueError(f"Unknown curated domain: {domain!r}")
        lexicon[(word, norm_py)] = (domain, 5)
        curated_added += 1

    # Deterministic sort: domain specificity desc, domain name, priority desc, word, pinyin
    rows = sorted(
        ((w, py, dom, prio) for (w, py), (dom, prio) in lexicon.items()),
        key=lambda x: (-DOMAIN_RANK[x[2]], x[2], -x[3], x[0], x[1]),
    )

    os.makedirs(os.path.dirname(os.path.abspath(out_path)), exist_ok=True)
    tmp_path = out_path + ".tmp"
    with gzip.open(tmp_path, "wt", encoding="utf-8", compresslevel=9) as gz:
        gz.write("word\tpinyin\tdomain\tpriority\n")
        for word, py, dom, prio in rows:
            gz.write(f"{word}\t{py}\t{dom}\t{prio}\n")
    os.replace(tmp_path, out_path)

    domain_counts = Counter(r[2] for r in rows)
    prio_counts = Counter(r[3] for r in rows)
    len_buckets = Counter()
    unique_words = len({r[0] for r in rows})
    for w, _, _, _ in rows:
        n = len(w)
        if n <= 3:
            len_buckets["2-3"] += 1
        elif n <= 5:
            len_buckets["4-5"] += 1
        elif n <= 8:
            len_buckets["6-8"] += 1
        else:
            len_buckets["9-14"] += 1

    size_bytes = os.path.getsize(out_path)
    elapsed = time.time() - t0
    print(f"\n[LEXICON-V4] Built {out_path} ({size_bytes / (1024 * 1024):.2f} MB, {size_bytes:,} bytes) in {elapsed:.1f}s")
    print(
        f"[LEXICON-V4] Total unique validated (word, pinyin) entries: {len(rows):,} "
        f"(unique words: {unique_words:,}, curated priority=5: {curated_added:,})"
    )
    print(f"[LEXICON-V4] Source files parsed ({len(source_counts)} files):")
    for tag, dom, cnt in source_counts:
        print(f"    {tag:42s} -> {dom:16s}: {cnt:9,}")
    print("[LEXICON-V4] Final deduplicated domain breakdown:")
    for dom, cnt in sorted(domain_counts.items(), key=lambda x: (-DOMAIN_RANK[x[0]], -x[1])):
        pct = 100.0 * cnt / max(1, len(rows))
        print(f"    {dom:16s}: {cnt:9,} ({pct:5.2f}%)")
    print("[LEXICON-V4] Length distribution:")
    for bucket in ("2-3", "4-5", "6-8", "9-14"):
        cnt = len_buckets[bucket]
        print(f"    len {bucket:4s}: {cnt:9,} ({100.0 * cnt / max(1, len(rows)):5.2f}%)")
    print("[LEXICON-V4] Priority breakdown:")
    for prio in sorted(prio_counts.keys(), reverse=True):
        print(f"    priority={prio}: {prio_counts[prio]:9,}")

    return dict(domain_counts)


def main() -> None:
    p = argparse.ArgumentParser(description="Build Phase 4 mega vertical domain lexicon TSV.gz")
    p.add_argument("--rime_dir", type=str, default=DEFAULT_RIME_DIR)
    p.add_argument("--open_cache_dir", type=str, default=DEFAULT_OPEN_CACHE_DIR)
    p.add_argument("--sqlite_path", type=str, default=DEFAULT_SQLITE_PATH)
    p.add_argument("--out", type=str, default=DEFAULT_OUT_PATH)
    args = p.parse_args()
    build_lexicon(args.rime_dir, args.open_cache_dir, args.out, args.sqlite_path)


if __name__ == "__main__":
    main()
