#!/usr/bin/env python3
"""
Rebuild NexIME's rime_base_words.sqlite.gz (`.dict_bundle_v8`) and Desktop rime_base_words.sqlite with:
  1. True original Rime base.dict.yaml weights restored (ZERO demotion of everyday words like
     爸妈/还行/输了/激动/报警/零食/白色/每周/形态/详细/进化/信仰!).
  2. Complete official China administrative divisions (34 provinces/SARs, 342+ cities,
     3,056+ counties/districts) with conservative non-clobbering tier weights + curated high
     weights strictly for Tier-1/New-Tier-1/provincial capitals & iconic landmarks
     (北京 > 背景, 苏州 > 宿州, 西湖 > 溪湖, 泰山 > 台山, 成都 > 程度, 原神 > 猿神).
  3. Local Rime place.dict.yaml (metro/roads), geography.dict.yaml, exthot.dict.yaml,
     filtered ext.dict.yaml landmarks, curated airports/rail/world cities & 2024-2026 hot words
     (including 高德, 哪吒, 黑神话悟空, 深度求索, etc.).
  4. Professional Rime domain cell dictionaries (medication, shulihua, computer, industry_product,
     idiom, history, literature, sport, animal) + tencent_core at strict non-clobbering low weights
     (`allow_boost=False`) plus curated unambiguous >=3-char medical/pharma/HRT/STEM/CS compounds.
  5. Offline Sogou-grade tables:
     - `char_strokes(ch PRIMARY KEY, strokes, stroke_count)` + index on `strokes` (from stroke.dict.yaml)
     - `char_tones(ch PRIMARY KEY, tone_readings)` (from terra_pinyin.dict.yaml, e.g. "yi1,yi2,yi4")
     - `radical_chaizi(code, rank, ch, weight)` (Quanpin component-split codes converted from radical_flypy.dict.yaml)
  6. Enriched `next_words` with geographic & 2+2 idiom/proverb/xiehouyu completions.

Use --input and --output to add Rime Pinyin Simp phrases to an existing gzip bundle instead.
"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import json
import os
import re
import shutil
import sqlite3
import tempfile
import unicodedata
import urllib.request
from collections import defaultdict
from contextlib import closing
from collections.abc import Iterable
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
ANDROID_SQLITE_GZ = ROOT / "android/app/src/main/assets/dict/rime_base_words.sqlite.gz"
SINGLE_CHARS_GZ = ROOT / "android/app/src/main/assets/dict/single_chars.json.gz"
DESKTOP_SQLITE = Path.home() / ".local/share/nexime/rime_base_words.sqlite"
RIME_DIR = Path.home() / ".local/share/fcitx5/rime"
RIME_SYSTEM_DIR = Path("/usr/share/rime-data")

PCA_URL = "https://raw.githubusercontent.com/modood/Administrative-divisions-of-China/master/dist/pca.json"
PINYIN_SIMP_URL = (
    "https://raw.githubusercontent.com/rime/rime-pinyin-simp/"
    "0c6861ef7420ee780270ca6d993d18d4101049d0/pinyin_simp.dict.yaml"
)
PINYIN_SIMP_SHA256 = "e341598343a0f0f2035bb1aafc34a7f3bb7887deeecb3f60796262aaa2983e6b"
PHRASE_PINYIN_URL = (
    "https://raw.githubusercontent.com/mozillazg/phrase-pinyin-data/"
    "99b9fa87503f6598c94dd7c083c170b71675410b/pinyin.txt"
)
PHRASE_PINYIN_SHA256 = "8dc18f4d07772759d8a96ca3a0882d5aa8b5db012fe654c71ed5e48a6a457aa8"
MAX_PER_PY = 34

# Xiaohe / Flypy 2-letter scheme decoding for converting radical_flypy.dict.yaml -> Quanpin component splits
FLYPY_INITIALS = {"u": "sh", "i": "ch", "v": "zh"}
FLYPY_FINALS: dict[str, list[str]] = {
    "q": ["iu"],
    "w": ["ei"],
    "e": ["e"],
    "r": ["uan"],
    "t": ["ue", "ve"],
    "y": ["un"],
    "u": ["u"],
    "i": ["i"],
    "o": ["uo", "o"],
    "p": ["ie"],
    "a": ["a"],
    "s": ["ong", "iong"],
    "d": ["ai"],
    "f": ["en"],
    "g": ["eng"],
    "h": ["ang"],
    "j": ["an"],
    "k": ["uai", "ing"],
    "l": ["uang", "iang"],
    "z": ["ou"],
    "x": ["ia", "ua"],
    "c": ["ao"],
    "v": ["ui", "v"],
    "b": ["in"],
    "n": ["iao"],
    "m": ["ian"],
}
FLYPY_ZERO_INITIALS = {
    "aa": "a", "ai": "ai", "an": "an", "ah": "ang", "ao": "ao",
    "ee": "e", "ei": "ei", "en": "en", "eg": "eng", "er": "er",
    "oo": "o", "ou": "ou",
}

PLACE_WORD_OVERRIDES: dict[str, str] = {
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
    "闵行": "min hang", "闵行区": "min hang qu",
    "莘庄": "xin zhuang", "莘县": "shen xian",
    "中牟": "zhong mu", "中牟县": "zhong mu xian",
    "荥阳": "xing yang", "荥阳市": "xing yang shi",
    "长垣": "chang yuan", "长垣市": "chang yuan shi",
    "浚县": "xun xian", "泌阳": "bi yang", "泌阳县": "bi yang xian",
    "渑池": "mian chi", "渑池县": "mian chi xian",
    "涡阳": "guo yang", "涡阳县": "guo yang xian",
    "枞阳": "zong yang", "枞阳县": "zong yang xian",
    "东阿": "dong e", "东阿县": "dong e xian",
    "茌平": "chi ping", "茌平区": "chi ping qu",
    "芝罘": "zhi fu", "芝罘区": "zhi fu qu",
    "即墨": "ji mo", "即墨区": "ji mo qu",
    "牟平": "mu ping", "牟平区": "mu ping qu",
    "莒县": "ju xian", "莒南": "ju nan", "郯城": "tan cheng", "费县": "fei xian",
    "嵊州": "sheng zhou", "嵊州市": "sheng zhou shi", "嵊泗": "sheng si",
    "鄞州": "yin zhou", "鄞州区": "yin zhou qu",
    "阿坝": "a ba", "阆中": "lang zhong", "阆中市": "lang zhong shi",
    "犍为": "qian wei", "犍为县": "qian wei xian",
    "邛崃": "qiong lai", "邛崃市": "qiong lai shi",
    "郫都": "pi du", "郫都区": "pi du qu",
    "筠连": "jun lian", "都江堰": "du jiang yan", "都江堰市": "du jiang yan shi",
    "那曲": "na qu", "那曲市": "na qu shi",
    "日喀则": "ri ka ze", "日喀则市": "ri ka ze shi",
    "林芝": "lin zhi", "林芝市": "lin zhi shi",
    "喀什": "ka shi", "喀什市": "ka shi shi", "喀什地区": "ka shi di qu",
    "阿勒泰": "a le tai", "吐鲁番": "tu lu fan", "库尔勒": "ku er le",
    "克拉玛依": "ke la ma yi", "乌鲁木齐": "wu lu mu qi",
    "呼和浩特": "hu he hao te", "鄂尔多斯": "e er duo si",
    "齐齐哈尔": "qi qi ha er", "石家庄": "shi jia zhuang",
    "西双版纳": "xi shuang ban na", "长乐": "chang le", "长宁": "chang ning",
    "长子": "zhang zi", "长子县": "zhang zi xian", "尉犁": "yu li", "尉犁县": "yu li xian",
    "荥经": "ying jing", "荥经县": "ying jing xian",
    "曾厝垵": "zeng cuo an", "氹仔": "dang zai", "尖沙咀": "jian sha zui",
    "铜锣湾": "tong luo wan", "荃湾": "quan wan",
    "地窝堡机场": "di wo pu ji chang", "茶卡盐湖": "cha ka yan hu",
}

GEO_CHAR_READING_OVERRIDE: dict[str, str] = {
    "区": "qu", "县": "xian", "市": "shi", "省": "sheng", "镇": "zhen",
    "乡": "xiang", "村": "cun", "州": "zhou", "盟": "meng", "旗": "qi",
    "路": "lu", "街": "jie", "道": "dao", "桥": "qiao", "门": "men",
    "山": "shan", "河": "he", "湖": "hu", "海": "hai", "江": "jiang",
    "湾": "wan", "岛": "dao", "港": "gang", "站": "zhan", "城": "cheng",
    "长": "chang", "重": "chong", "藏": "zang", "厦": "xia", "阿": "a",
    "喀": "ka", "都": "du", "朝": "chao", "乐": "le", "堡": "bu", "铺": "pu",
    "莘": "shen", "莒": "ju", "郯": "tan", "济": "ji", "菏": "he", "鄄": "juan",
    "郓": "yun", "茌": "chi", "滕": "teng", "峄": "yi", "淄": "zi", "潍": "wei",
    "崂": "lao", "罘": "fu", "嵊": "sheng", "鄞": "yin", "缙": "jin", "衢": "qu",
    "婺": "wu", "瓯": "ou", "浔": "xun", "濂": "lian", "鄱": "po", "弋": "yi",
    "赣": "gan", "闽": "min", "芗": "xiang", "柘": "zhe", "诏": "zhao",
    "亳": "bo", "谯": "qiao", "砀": "dang", "濉": "sui", "颍": "ying",
    "枞": "zong", "歙": "she", "黟": "yi", "泾": "jing", "旌": "jing",
    "盱": "xu", "眙": "yi", "邗": "han", "闵": "min", "荥": "xing", "牟": "mu",
    "郸": "dan", "郏": "jia", "鄢": "yan", "垣": "yuan", "睢": "sui",
    "漯": "luo", "濮": "pu", "浚": "xun", "泌": "bi", "渑": "mian", "淅": "xi",
    "郧": "yun", "秭": "zi", "蕲": "qi", "浠": "xi", "监": "jian", "澧": "li",
    "浏": "liu", "醴": "li", "耒": "lei", "郴": "chen", "溆": "xu", "泸": "lu",
    "邛": "qiong", "崃": "lai", "郫": "pi", "犍": "qian", "阆": "lang",
    "筠": "jun", "涪": "fu", "綦": "qi", "潼": "tong", "璧": "bi", "酉": "you",
    "黔": "qian", "湄": "mei", "儋": "dan", "琼": "qiong", "邕": "yong",
    "莞": "guan", "禅": "chan", "禺": "yu", "埔": "bu", "珲": "hun", "桦": "hua",
    "讷": "ne", "隰": "xi", "岚": "lan", "稷": "ji", "芮": "rui", "蔚": "yu",
    "藁": "gao", "栾": "luan", "蠡": "li", "涿": "zhuo", "涞": "lai", "鄠": "hu",
}

# Strictly curated Tier-1 / New-Tier-1 / Provincial Capitals / Iconic Landmarks & Hot Words
# Guaranteed to outrank homophone collisions (北京 > 背景, 苏州 > 宿州, 西湖 > 溪湖, 泰山 > 台山, 成都 > 程度, 原神 > 猿神)
ICONIC_CURATED_WEIGHTS: list[tuple[str, str, int]] = [
    # Tier-1 & New-Tier-1 & Provincial Capitals (carefully calibrated above homophones)
    ("北京", "bei jing", 42000), ("北京市", "bei jing shi", 32000),
    ("上海", "shang hai", 42000), ("上海市", "shang hai shi", 32000),
    ("广州", "guang zhou", 36000), ("广州市", "guang zhou shi", 26000),
    ("深圳", "shen zhen", 38000), ("深圳市", "shen zhen shi", 28000),
    ("杭州", "hang zhou", 36000), ("杭州市", "hang zhou shi", 25000),
    ("成都", "cheng du", 36000), ("成都市", "cheng du shi", 25000),
    ("重庆", "chong qing", 35000), ("重庆市", "chong qing shi", 25000),
    ("苏州", "su zhou", 34000), ("苏州市", "su zhou shi", 24000),
    ("武汉", "wu han", 34000), ("南京", "nan jing", 34000),
    ("西安", "xi an", 34000), ("天津", "tian jin", 34000),
    ("长沙", "chang sha", 32000), ("郑州", "zheng zhou", 32000),
    ("青岛", "qing dao", 30000), ("厦门", "xia men", 30000),
    ("宁波", "ning bo", 26000), ("无锡", "wu xi", 26000),
    ("东莞", "dong guan", 26000), ("佛山", "fo shan", 26000),
    ("合肥", "he fei", 26000), ("福州", "fu zhou", 26000),
    ("济南", "ji nan", 26000), ("沈阳", "shen yang", 26000),
    ("大连", "da lian", 26000), ("哈尔滨", "ha er bin", 26000),
    ("长春", "chang chun", 24000), ("昆明", "kun ming", 26000),
    ("贵阳", "gui yang", 24000), ("南宁", "nan ning", 24000),
    ("南昌", "nan chang", 24000), ("太原", "tai yuan", 24000),
    ("石家庄", "shi jia zhuang", 24000), ("兰州", "lan zhou", 24000),
    ("乌鲁木齐", "wu lu mu qi", 24000), ("呼和浩特", "hu he hao te", 24000),
    ("银川", "yin chuan", 22000), ("西宁", "xi ning", 22000),
    ("拉萨", "la sa", 22000), ("海口", "hai kou", 22000), ("三亚", "san ya", 24000),
    ("香港", "xiang gang", 38000), ("澳门", "ao men", 32000), ("台北", "tai bei", 28000),
    # Iconic landmarks outranking rare homophone counties
    ("西湖", "xi hu", 22000), ("泰山", "tai shan", 22000), ("黄山", "huang shan", 22000),
    ("外滩", "wai tan", 20000), ("陆家嘴", "lu jia zui", 20000),
    ("中关村", "zhong guan cun", 20000), ("三里屯", "san li tun", 20000),
    ("五道口", "wu dao kou", 16000), ("望京", "wang jing", 16000),
    ("西二旗", "xi er qi", 16000), ("后厂村", "hou chang cun", 14000),
    ("徐家汇", "xu jia hui", 20000), ("静安寺", "jing an si", 16000),
    ("新天地", "xin tian di", 16000), ("张江", "zhang jiang", 16000),
    ("华强北", "hua qiang bei", 20000), ("前海", "qian hai", 16000),
    ("珠江新城", "zhu jiang xin cheng", 16000), ("广州塔", "guang zhou ta", 16000),
    ("横琴", "heng qin", 15000), ("雄安新区", "xiong an xin qu", 18000),
    ("未来科技城", "wei lai ke ji cheng", 14000), ("钱江新城", "qian jiang xin cheng", 14000),
    ("春熙路", "chun xi lu", 18000), ("太古里", "tai gu li", 18000),
    ("宽窄巷子", "kuan zhai xiang zi", 16000), ("洪崖洞", "hong ya dong", 18000),
    ("解放碑", "jie fang bei", 18000), ("观音桥", "guan yin qiao", 16000),
    ("夫子庙", "fu zi miao", 18000), ("新街口", "xin jie kou", 16000),
    ("观前街", "guan qian jie", 16000), ("平江路", "ping jiang lu", 14000),
    ("光谷", "guang gu", 16000), ("楚河汉街", "chu he han jie", 14000),
    ("黄鹤楼", "huang he lou", 18000), ("五一广场", "wu yi guang chang", 16000),
    ("橘子洲", "ju zi zhou", 16000), ("岳麓山", "yue lu shan", 16000),
    ("大唐不夜城", "da tang bu ye cheng", 16000), ("回民街", "hui min jie", 15000),
    ("大雁塔", "da yan ta", 16000), ("兵马俑", "bing ma yong", 18000),
    ("鼓浪屿", "gu lang yu", 18000), ("曾厝垵", "zeng cuo an", 14000),
    ("稻城亚丁", "dao cheng ya ding", 16000), ("九寨沟", "jiu zhai gou", 18000),
    ("三星堆", "san xing dui", 18000), ("喀纳斯", "ka na si", 15000),
    ("赛里木湖", "sai li mu hu", 15000), ("独库公路", "du ku gong lu", 15000),
    ("茶卡盐湖", "cha ka yan hu", 15000), ("莫高窟", "mo gao ku", 16000),
    ("布达拉宫", "bu da la gong", 18000), ("纳木错", "na mu cuo", 15000),
    ("羊卓雍措", "yang zhuo yong cuo", 14000), ("丽江古城", "li jiang gu cheng", 16000),
    ("大理古城", "da li gu cheng", 16000), ("玉龙雪山", "yu long xue shan", 16000),
    ("香格里拉", "xiang ge li la", 16000), ("西双版纳", "xi shuang ban na", 16000),
    ("凤凰古城", "feng huang gu cheng", 16000), ("千户苗寨", "qian hu miao zhai", 14000),
    ("长白山", "chang bai shan", 16000), ("呼伦贝尔", "hu lun bei er", 16000),
    ("乌镇", "wu zhen", 16000), ("西塘", "xi tang", 14000), ("周庄", "zhou zhuang", 14000),
    ("宏村", "hong cun", 14000), ("婺源", "wu yuan", 1000),
    ("普陀山", "pu tuo shan", 16000), ("千岛湖", "qian dao hu", 16000),
    ("莫干山", "mo gan shan", 15000), ("武夷山", "wu yi shan", 16000),
    ("环球影城", "huan qiu ying cheng", 16000), ("粤港澳大湾区", "yue gang ao da wan qu", 15000),
    # Major Chinese Airports & High-Speed Rail Hubs
    ("大兴机场", "da xing ji chang", 18000), ("北京大兴国际机场", "bei jing da xing guo ji ji chang", 12000),
    ("首都机场", "shou du ji chang", 18000), ("首都国际机场", "shou du guo ji ji chang", 12000),
    ("浦东机场", "pu dong ji chang", 18000), ("浦东国际机场", "pu dong guo ji ji chang", 12000),
    ("虹桥机场", "hong qiao ji chang", 18000), ("白云机场", "bai yun ji chang", 18000),
    ("宝安机场", "bao an ji chang", 16000), ("天府机场", "tian fu ji chang", 16000),
    ("双流机场", "shuang liu ji chang", 16000), ("萧山机场", "xiao shan ji chang", 16000),
    ("禄口机场", "lu kou ji chang", 15000), ("咸阳机场", "xian yang ji chang", 15000),
    ("江北机场", "jiang bei ji chang", 15000), ("天河机场", "tian he ji chang", 15000),
    ("黄花机场", "huang hua ji chang", 15000), ("长水机场", "chang shui ji chang", 15000),
    ("胶东机场", "jiao dong ji chang", 14000), ("美兰机场", "mei lan ji chang", 14000),
    ("凤凰机场", "feng huang ji chang", 14000), ("桃仙机场", "tao xian ji chang", 14000),
    ("太平机场", "tai ping ji chang", 14000), ("周水子机场", "zhou shui zi ji chang", 13000),
    ("遥墙机场", "yao qiang ji chang", 13000), ("新郑机场", "xin zheng ji chang", 14000),
    ("高崎机场", "gao qi ji chang", 14000), ("长乐机场", "chang le ji chang", 13000),
    ("龙洞堡机场", "long dong bao ji chang", 13000), ("吴圩机场", "wu xu ji chang", 12000),
    ("地窝堡机场", "di wo pu ji chang", 12000), ("中川机场", "zhong chuan ji chang", 12000),
    ("虹桥火车站", "hong qiao huo che zhan", 18000), ("上海虹桥站", "shang hai hong qiao zhan", 16000),
    ("北京南站", "bei jing nan zhan", 18000), ("北京西站", "bei jing xi zhan", 18000),
    ("北京北站", "bei jing bei zhan", 14000), ("北京朝阳站", "bei jing chao yang zhan", 14000),
    ("北京丰台站", "bei jing feng tai zhan", 14000), ("广州南站", "guang zhou nan zhan", 18000),
    ("广州东站", "guang zhou dong zhan", 14000), ("深圳北站", "shen zhen bei zhan", 18000),
    ("杭州东站", "hang zhou dong zhan", 18000), ("杭州西站", "hang zhou xi zhan", 16000),
    ("南京南站", "nan jing nan zhan", 17000), ("成都东站", "cheng du dong zhan", 17000),
    ("重庆北站", "chong qing bei zhan", 16000), ("重庆西站", "chong qing xi zhan", 16000),
    ("武汉站", "wu han zhan", 16000), ("汉口站", "han kou zhan", 16000),
    ("西安北站", "xi an bei zhan", 16000), ("郑州东站", "zheng zhou dong zhan", 16000),
    ("长沙南站", "chang sha nan zhan", 16000), ("合肥南站", "he fei nan zhan", 15000),
    ("苏州北站", "su zhou bei zhan", 15000), ("天津西站", "tian jin xi zhan", 15000),
    ("西九龙站", "xi jiu long zhan", 14000),
    # HK / MO / TW
    ("铜锣湾", "tong luo wan", 16000), ("尖沙咀", "jian sha zui", 16000),
    ("旺角", "wang jiao", 15000), ("中环", "zhong huan", 15000),
    ("荃湾", "quan wan", 12000), ("氹仔", "dang zai", 480), ("路环", "lu huan", 11000),
    # World Cities
    ("纽约", "niu yue", 25000), ("旧金山", "jiu jin shan", 22000),
    ("洛杉矶", "luo shan ji", 22000), ("西雅图", "xi ya tu", 20000),
    ("波士顿", "bo shi dun", 20000), ("芝加哥", "zhi jia ge", 20000),
    ("华盛顿", "hua sheng dun", 22000), ("硅谷", "gui gu", 20000),
    ("加利福尼亚", "jia li fu ni ya", 18000), ("马萨诸塞", "ma sa zhu sai", 16000),
    ("多伦多", "duo lun duo", 20000), ("温哥华", "wen ge hua", 20000),
    ("伦敦", "lun dun", 24000), ("巴黎", "ba li", 24000),
    ("柏林", "bo lin", 22000), ("慕尼黑", "mu ni hei", 20000),
    ("法兰克福", "fa lan ke fu", 20000), ("苏黎世", "su li shi", 20000),
    ("日内瓦", "ri nei wa", 18000), ("阿姆斯特丹", "a mu si te dan", 20000),
    ("巴塞罗那", "ba sai luo na", 20000), ("马德里", "ma de li", 20000),
    ("罗马", "luo ma", 22000), ("米兰", "mi lan", 20000),
    ("威尼斯", "wei ni si", 19000), ("维也纳", "wei ye na", 20000),
    ("布拉格", "bu la ge", 18000), ("斯德哥尔摩", "si de ge er mo", 18000),
    ("雷克雅未克", "lei ke ya wei ke", 17000), ("伊斯坦布尔", "yi si tan bu er", 20000),
    ("莫斯科", "mo si ke", 22000), ("圣彼得堡", "sheng bi de bao", 20000),
    ("迪拜", "di bai", 22000), ("东京", "dong jing", 25000),
    ("大阪", "da ban", 22000), ("京都", "jing du", 22000),
    ("北海道", "bei hai dao", 20000), ("首尔", "shou er", 22000),
    ("新加坡", "xin jia po", 24000), ("吉隆坡", "ji long po", 20000),
    ("曼谷", "man gu", 21000), ("巴厘岛", "ba li dao", 18000),
    ("悉尼", "xi ni", 22000), ("墨尔本", "mo er ben", 21000),
    ("奥克兰", "ao ke lan", 18000), ("布宜诺斯艾利斯", "bu yi nuo si ai li si", 18000),
    ("乌兰巴托", "wu lan ba tuo", 17000),
    # Iconic Modern Tech / Culture / Pop-Culture Hot Words (fixing 原神/高德/哪吒 too!)
    ("原神", "yuan shen", 20000),
    ("高德", "gao de", 6800),
    ("高德地图", "gao de di tu", 16000),
    ("哪吒", "na zha", 18000),
    ("哪吒", "ne zha", 18000),
    ("黑神话悟空", "hei shen hua wu kong", 20000),
    ("黑神话", "hei shen hua", 18000),
    ("深度求索", "shen du qiu suo", 16000),
    ("鸿蒙智行", "hong meng zhi xing", 15000),
    ("小米汽车", "xiao mi qi che", 18000),
    ("理想汽车", "li xiang qi che", 16000),
    ("蔚来汽车", "wei lai qi che", 15000),
    ("小鹏汽车", "xiao peng qi che", 15000),
    ("极氪", "ji ke", 14000),
    ("问界", "wen jie", 14000),
    ("智界", "zhi jie", 12000),
    ("享界", "xiang jie", 1100),
    ("宁德时代", "ning de shi dai", 18000),
    ("具身智能", "ju shen zhi neng", 16000),
    ("多模态", "duo mo tai", 16000),
    ("智能体", "zhi neng ti", 16000),
    ("大模型", "da mo xing", 22000),
    ("云原生", "yun yuan sheng", 15000),
    ("低空经济", "di kong jing ji", 15000),
    ("新质生产力", "xin zhi sheng chan li", 16000),
    ("情绪价值", "qing xu jia zhi", 18000),
    ("松弛感", "song chi gan", 18000),
    ("特种兵旅游", "te zhong bing lv you", 14000),
    ("显眼包", "xian yan bao", 16000),
    ("电子榨菜", "dian zi zha cai", 15000),
    ("精神内耗", "jing shen nei hao", 16000),
    ("双向奔赴", "shuang xiang ben fu", 18000),
    ("遥遥领先", "yao yao ling xian", 18000),
    ("草台班子", "cao tai ban zi", 15000),
    ("脆皮大学生", "cui pi da xue sheng", 14000),
    ("水灵灵", "shui ling ling", 14000),
    ("班味", "ban wei", 14000),
    ("硬控", "ying kong", 14000),
    ("红温", "hong wen", 14000),
    ("已老实", "yi lao shi", 14000),
    ("搭子", "da zi", 2200),
]

# Unambiguous >=3-char modern medical, pharma, HRT, chemistry, and CS/AI domain compounds.
# Every entry has >=3 CJK characters and zero everyday homophones.
CURATED_DOMAIN_MEDICAL_TECH_TERMS: list[tuple[str, str, int]] = [
    ("左炔诺孕酮雌醚片", "zuo que nuo yun tong ci mi pian", 1200),
    ("左炔诺孕酮炔雌醚片", "zuo que nuo yun tong que ci mi pian", 1200),
    ("左炔诺孕酮", "zuo que nuo yun tong", 1200),
    ("雌醚片", "ci mi pian", 900),
    ("炔雌醚", "que ci mi", 900),
    ("炔雌醚片", "que ci mi pian", 900),
    ("戊酸雌二醇", "wu suan ci er chun", 1200),
    ("戊酸雌二醇片", "wu suan ci er chun pian", 1200),
    ("雌二醇", "ci er chun", 1200),
    ("雌二醇凝胶", "ci er chun ning jiao", 1000),
    ("雌二醇贴片", "ci er chun tie pian", 1000),
    ("庚酸雌二醇", "geng suan ci er chun", 1000),
    ("环戊丙酸雌二醇", "huan wu bing suan ci er chun", 1000),
    ("苯甲酸雌二醇", "ben jia suan ci er chun", 1000),
    ("补佳乐", "bu jia le", 1200),
    ("醋酸环丙孕酮", "cu suan huan bing yun tong", 1200),
    ("醋酸环丙孕酮片", "cu suan huan bing yun tong pian", 1200),
    ("环丙孕酮", "huan bing yun tong", 1200),
    ("螺内酯", "luo nei zhi", 1200),
    ("螺内酯片", "luo nei zhi pian", 1200),
    ("比卡鲁胺", "bi ka lu an", 1200),
    ("比卡鲁胺片", "bi ka lu an pian", 1200),
    ("非那雄胺", "fei na xiong an", 1200),
    ("度他雄胺", "du ta xiong an", 1200),
    ("醋酸戈舍瑞林", "cu suan ge she rui lin", 1200),
    ("亮丙瑞林", "liang bing rui lin", 1200),
    ("曲普瑞林", "qu pu rui lin", 1200),
    ("十一酸睾酮", "shi yi suan gao tong", 1200),
    ("地屈孕酮", "di qu yun tong", 1200),
    ("地屈孕酮片", "di qu yun tong pian", 1200),
    ("黄体酮", "huang ti tong", 1200),
    ("微粒化黄体酮", "wei li hua huang ti tong", 1000),
    ("炔雌醇环丙孕酮片", "que ci chun huan bing yun tong pian", 1200),
    ("优思明", "you si ming", 900),
    ("优思悦", "you si yue", 900),
    ("妈富隆", "ma fu long", 900),
    ("司美格鲁肽", "si mei ge lu tai", 1400),
    ("替尔泊肽", "ti er bo tai", 1400),
    ("利拉鲁肽", "li la lu tai", 1200),
    ("奥司他韦", "ao si ta wei", 1400),
    ("玛巴洛沙韦", "ma ba luo sha wei", 1400),
    ("帕罗西汀", "pa luo xi ting", 1200),
    ("舍曲林", "she qu lin", 1200),
    ("艾司西酞普兰", "ai si xi tai pu lan", 1200),
    ("氟西汀", "fu xi ting", 1200),
    ("文拉法辛", "wen la fa xin", 1200),
    ("度洛西汀", "du luo xi ting", 1200),
    ("喹硫平", "kui liu ping", 1200),
    ("阿立哌唑", "a li pai zuo", 1200),
    ("丙戊酸钠", "bing wu suan na", 1200),
    ("拉莫三嗪", "la mo san qin", 1200),
    ("右佐匹克隆", "you zuo pi ke long", 1200),
    ("唑吡坦", "zuo bi tan", 1200),
    ("阿莫西林", "a mo xi lin", 1400),
    ("头孢克肟", "tou bao ke wo", 1400),
    ("阿奇霉素", "a qi mei su", 1400),
    ("左氧氟沙星", "zuo yang fu sha xing", 1400),
    ("布洛芬", "bu luo fen", 1600),
    ("对乙酰氨基酚", "dui yi xian an ji fen", 1400),
    ("奥美拉唑", "ao mei la zuo", 1400),
    ("雷贝拉唑", "lei bei la zuo", 1200),
    ("二甲双胍", "er jia shuang gua", 1400),
    ("阿托伐他汀", "a tuo fa ta ting", 1400),
    ("氨氯地平", "an lv di ping", 1400),
    ("氯沙坦", "lv sha tan", 1200),
    ("厄贝沙坦", "e bei sha tan", 1200),
    ("甲钴胺", "jia gu an", 1400),
    ("氯雷他定", "lv lei ta ding", 1400),
    ("西替利嗪", "xi ti li qin", 1400),
    ("蒙脱石散", "meng tuo shi san", 1400),
    ("跨性别", "kua xing bie", 1400),
    ("激素替代疗法", "ji su ti dai liao fa", 1200),
    ("抗雄激素", "kang xiong ji su", 1200),
    ("雌激素", "ci ji su", 1600),
    ("孕激素", "yun ji su", 1400),
    ("性激素六项", "xing ji su liu xiang", 1200),
    ("内分泌科", "nei fen mi ke", 1400),
    ("药代动力学", "yao dai dong li xue", 1200),
    ("梯度下降", "ti du xia jiang", 1400),
    ("反向传播", "fan xiang chuan bo", 1400),
    ("注意力机制", "zhu yi li ji zhi", 1400),
    ("量化感知训练", "liang hua gan zhi xun lian", 1200),
    ("混合专家模型", "hun he zhuan jia mo xing", 1200),
    ("低秩微调", "di zhi wei tiao", 1200),
    ("强化学习", "qiang hua xue xi", 1600),
    ("微服务架构", "wei fu wu jia gou", 1200),
    ("容器编排", "rong qi bian pai", 1200),
    ("零拷贝", "ling kao bei", 1200),
    ("无锁队列", "wu suo dui lie", 1200),
    ("内存泄漏", "nei cun xie lou", 1400),
    ("死锁检测", "si suo jian ce", 1200),
]

GEO_AND_IDIOM_NEXT_WORDS: dict[str, list[tuple[str, int]]] = {
    # Geographic associations
    "北京": [("市", 9000), ("天气", 8500), ("时间", 8200), ("大学", 8000), ("南站", 7800), ("西站", 7600), ("大兴机场", 7500), ("首都机场", 7400), ("环球影城", 7300), ("朝阳", 7000), ("海淀", 6900), ("中关村", 6800)],
    "上海": [("市", 9000), ("天气", 8500), ("虹桥", 8200), ("浦东", 8000), ("陆家嘴", 7800), ("迪士尼", 7600), ("徐家汇", 7400), ("交通大学", 7200), ("外滩", 7100), ("静安", 6900)],
    "广州": [("市", 9000), ("天气", 8400), ("南站", 8100), ("白云机场", 7900), ("天河", 7700), ("珠江新城", 7500), ("塔", 7300), ("番禺", 7000)],
    "深圳": [("市", 9000), ("天气", 8400), ("北站", 8100), ("南山", 7900), ("福田", 7700), ("宝安", 7500), ("华强北", 7400), ("前海", 7200), ("大学", 7000)],
    "杭州": [("市", 9000), ("天气", 8400), ("西湖", 8200), ("东站", 8000), ("西站", 7800), ("余杭", 7600), ("滨江", 7500), ("萧山机场", 7300), ("未来科技城", 7000)],
    "成都": [("市", 9000), ("天气", 8400), ("东站", 8100), ("春熙路", 7900), ("太古里", 7800), ("天府机场", 7600), ("双流机场", 7400), ("宽窄巷子", 7200)],
    "重庆": [("市", 9000), ("天气", 8400), ("洪崖洞", 8200), ("解放碑", 8000), ("北站", 7800), ("西站", 7600), ("江北机场", 7400), ("火锅", 7300)],
    "南京": [("市", 9000), ("天气", 8400), ("南站", 8100), ("夫子庙", 7900), ("新街口", 7700), ("大学", 7600), ("禄口机场", 7300), ("江宁", 7100)],
    "武汉": [("市", 9000), ("天气", 8400), ("大学", 8200), ("光谷", 8000), ("汉口站", 7700), ("黄鹤楼", 7500), ("天河机场", 7300), ("江汉路", 7100)],
    "西安": [("市", 9000), ("天气", 8400), ("北站", 8100), ("兵马俑", 8000), ("大唐不夜城", 7800), ("回民街", 7600), ("交通大学", 7500), ("咸阳机场", 7300)],
    "苏州": [("市", 9000), ("天气", 8400), ("工业园区", 8000), ("观前街", 7800), ("平江路", 7600), ("昆山", 7500), ("北站", 7300), ("大学", 7200)],
    "天津": [("市", 9000), ("天气", 8400), ("西站", 8000), ("南站", 7800), ("滨海新区", 7600), ("大学", 7500)],
    "长沙": [("市", 9000), ("天气", 8400), ("南站", 8100), ("五一广场", 7900), ("橘子洲", 7700), ("岳麓山", 7500), ("黄花机场", 7300)],
    "郑州": [("市", 9000), ("天气", 8400), ("东站", 8100), ("新郑机场", 7800), ("大学", 7600)],
    "青岛": [("市", 9000), ("天气", 8400), ("北站", 8000), ("胶东机场", 7800), ("栈桥", 7600), ("崂山", 7400)],
    "厦门": [("市", 9000), ("天气", 8400), ("鼓浪屿", 8200), ("大学", 8000), ("北站", 7800), ("曾厝垵", 7600), ("高崎机场", 7300)],
    "香港": [("特别行政区", 8200), ("天气", 8000), ("迪士尼", 7900), ("铜锣湾", 7700), ("尖沙咀", 7600), ("大学", 7500), ("西九龙站", 7400)],
    "大兴": [("机场", 9000), ("国际机场", 8500), ("区", 8200)],
    "虹桥": [("火车站", 9000), ("机场", 8800), ("站", 8400)],
    "浦东": [("新区", 9000), ("机场", 8800), ("陆家嘴", 7800)],
    "黑神话": [("悟空", 9500), ("攻略", 8000), ("取景地", 7600)],
    "高德": [("地图", 9500), ("打车", 8400), ("导航", 8200)],
    "小米": [("汽车", 8800), ("手机", 8500), ("之家", 7800), ("澎湃", 7600)],
    "人工": [("智能", 9500), ("客服", 8200), ("成本", 7800)],
    "深度": [("学习", 9000), ("求索", 8600), ("思考", 8400), ("合作", 8000)],
    # 2+2 Idioms, Proverbs & Xiehouyu completions
    "一帆": [("风顺", 9500)],
    "画蛇": [("添足", 9500)],
    "班门": [("弄斧", 9500)],
    "心想": [("事成", 9500)],
    "万事": [("如意", 9500), ("大吉", 8600), ("俱备", 8200)],
    "财源": [("广进", 9500), ("滚滚", 8800)],
    "步步": [("高升", 9500), ("为营", 8500), ("紧逼", 8200)],
    "马到": [("成功", 9500)],
    "恭喜": [("发财", 9500)],
    "新年": [("快乐", 9600), ("大吉", 8600), ("好", 8400)],
    "生日": [("快乐", 9600), ("礼物", 8400), ("蛋糕", 8200)],
    "身体": [("健康", 9500)],
    "塞翁失马": [("焉知非福", 9600)],
    "八仙过海": [("各显神通", 9600)],
    "近朱者赤": [("近墨者黑", 9600)],
    "既来之": [("则安之", 9600)],
    "一言既出": [("驷马难追", 9600)],
    "不入虎穴": [("焉得虎子", 9600)],
    "千里之行": [("始于足下", 9600)],
    "知己知彼": [("百战不殆", 9600)],
    "机不可失": [("时不再来", 9600)],
    "路遥知马力": [("日久见人心", 9600)],
    "读万卷书": [("行万里路", 9600)],
    "己所不欲": [("勿施于人", 9600)],
    "水能载舟": [("亦能覆舟", 9600)],
    "工欲善其事": [("必先利其器", 9600)],
    "螳螂捕蝉": [("黄雀在后", 9600)],
    "山重水复疑无路": [("柳暗花明又一村", 9600)],
    "欲穷千里目": [("更上一层楼", 9600)],
    "海内存知己": [("天涯若比邻", 9600)],
    "落霞与孤鹜齐飞": [("秋水共长天一色", 9600)],
    "长风破浪会有时": [("直挂云帆济沧海", 9600)],
    "天生我材必有用": [("千金散尽还复来", 9600)],
    "三人行": [("必有我师焉", 9600)],
    "青出于蓝": [("而胜于蓝", 9600)],
    "仁者见仁": [("智者见智", 9600)],
    "事实胜于": [("雄辩", 9500)],
    "精诚所至": [("金石为开", 9600)],
    "有志者": [("事竟成", 9600)],
    "失之毫厘": [("谬以千里", 9600)],
    "百尺竿头": [("更进一步", 9600)],
    "前事不忘": [("后事之师", 9600)],
    "姜太公钓鱼": [("愿者上钩", 9600)],
    "泥菩萨过江": [("自身难保", 9600)],
    "竹篮打水": [("一场空", 9600)],
    "肉包子打狗": [("有去无回", 9600)],
    "芝麻开花": [("节节高", 9600)],
    "外甥打灯笼": [("照旧", 9600)],
    "哑巴吃黄连": [("有苦说不出", 9600)],
    "小葱拌豆腐": [("一清二白", 9600)],
    "画龙": [("点睛", 9500)],
    "雪中": [("送炭", 9500)],
    "锦上": [("添花", 9500)],
    "守株": [("待兔", 9500)],
    "掩耳": [("盗铃", 9500)],
    "井底": [("之蛙", 9500)],
    "刻舟": [("求剑", 9500)],
    "杯弓": [("蛇影", 9500)],
    "破釜": [("沉舟", 9500)],
    "卧薪": [("尝胆", 9500)],
    "望梅": [("止渴", 9500)],
    "纸上": [("谈兵", 9500)],
    "胸有": [("成竹", 9500)],
    "水落": [("石出", 9500)],
    "水到": [("渠成", 9500)],
    "相辅": [("相成", 9500)],
    "循序": [("渐进", 9500)],
    "实事": [("求是", 9500)],
    "与时": [("俱进", 9500)],
    "精益": [("求精", 9500)],
}

GEO_EXT_SUFFIXES = (
    "省", "市", "区", "县", "镇", "乡", "村", "州", "盟", "旗",
    "路", "街", "道", "巷", "桥", "门", "广场", "公园", "大厦",
    "机场", "火车站", "高铁站", "地铁站", "南站", "北站", "东站", "西站",
    "大学", "学院", "医院", "古城", "古镇", "景区", "新区", "开发区", "高新区",
    "山", "河", "湖", "海", "江", "湾", "岛", "港", "峡", "谷", "岭", "峰", "瀑布", "草原", "沙漠",
)


def normalize_syl(raw: str) -> str:
    s = raw.strip().lower().replace("ü", "v")
    if s == "lue":
        return "lve"
    if s == "nue":
        return "nve"
    return s


def load_valid_syllables() -> set[str]:
    valid: set[str] = set()
    if SINGLE_CHARS_GZ.exists():
        with gzip.open(SINGLE_CHARS_GZ, "rt", encoding="utf-8") as f:
            sc = json.load(f)
        for py in sc.keys():
            valid.add(normalize_syl(py))
    return valid


def decode_flypy_pair(pair: str, valid_syls: set[str]) -> str | None:
    if len(pair) != 2:
        return None
    if pair in FLYPY_ZERO_INITIALS:
        return FLYPY_ZERO_INITIALS[pair]
    init = FLYPY_INITIALS.get(pair[0], pair[0])
    finals = FLYPY_FINALS.get(pair[1], [])
    for fin in finals:
        cand = init + fin
        if cand in valid_syls:
            return cand
        if cand == "jue" or cand == "que" or cand == "xue" or cand == "yue":
            return cand
    if finals:
        return init + finals[0]
    return None


def load_char_pinyin(conn: sqlite3.Connection) -> tuple[dict[str, str], dict[str, int]]:
    char_best: dict[str, str] = {}
    char_freq: dict[str, int] = {}
    if SINGLE_CHARS_GZ.exists():
        with gzip.open(SINGLE_CHARS_GZ, "rt", encoding="utf-8") as f:
            sc = json.load(f)
        best_w: dict[str, float] = {}
        for py, rows in sc.items():
            norm_py = normalize_syl(py)
            if not re.fullmatch(r"[a-z]+", norm_py):
                continue
            for row in rows:
                ch = row[0]
                w = float(row[1]) if len(row) > 1 else 1.0
                if ch not in best_w or w > best_w[ch]:
                    best_w[ch] = w
                    char_best[ch] = norm_py
                char_freq[ch] = max(char_freq.get(ch, 0), int(w))
    for ch, readings in conn.execute("SELECT ch, readings FROM char_pinyin"):
        if ch not in char_best and readings:
            first = normalize_syl(readings.split(",")[0])
            if re.fullmatch(r"[a-z]+", first):
                char_best[ch] = first
    char_best.update(GEO_CHAR_READING_OVERRIDE)
    return char_best, char_freq


def word_to_syls(word: str, char_best: dict[str, str], existing_word_syls: dict[str, str]) -> str | None:
    if word in PLACE_WORD_OVERRIDES:
        return PLACE_WORD_OVERRIDES[word]
    if word in existing_word_syls:
        return existing_word_syls[word]
    for pref_len in range(min(len(word), 6), 1, -1):
        pref = word[:pref_len]
        if pref in PLACE_WORD_OVERRIDES:
            rest = word[pref_len:]
            if not rest:
                return PLACE_WORD_OVERRIDES[pref]
            rest_syls = word_to_syls(rest, char_best, existing_word_syls)
            if rest_syls:
                return f"{PLACE_WORD_OVERRIDES[pref]} {rest_syls}"
    out: list[str] = []
    for ch in word:
        py = char_best.get(ch)
        if not py:
            return None
        out.append(py)
    return " ".join(out)


def parse_rime_yaml(path: Path) -> list[tuple[str, str, int]]:
    if not path.exists():
        return []
    rows: list[tuple[str, str, int]] = []
    text = path.read_text(encoding="utf-8", errors="ignore")
    in_body = "\n...\n" not in text and "\r\n...\r\n" not in text
    for line in text.splitlines():
        if not in_body:
            if line.strip() == "...":
                in_body = True
            continue
        if not line or line.startswith("#"):
            continue
        cols = line.split("\t")
        if len(cols) < 2:
            continue
        word = cols[0].strip()
        code_col = cols[1].strip()
        if not word or not code_col or len(word) < 2 or len(word) > 12:
            continue
        if not all("\u4e00" <= ch <= "\u9fff" for ch in word):
            continue
        tokens = code_col.split()
        if len(tokens) != len(word):
            continue
        syls: list[str] = []
        valid = True
        for tok in tokens:
            s = normalize_syl(tok.split(";")[0])
            if not s or not re.fullmatch(r"[a-z]+", s):
                valid = False
                break
            syls.append(s)
        if not valid:
            continue
        w = 1
        if len(cols) >= 3 and cols[2].strip():
            try:
                w = max(1, int(float(cols[2].strip())))
            except ValueError:
                w = 1
        rows.append((word, " ".join(syls), w))
    return rows


def parse_rime_text_weight_yaml(
    path: Path,
    char_best: dict[str, str],
    existing_word_syls: dict[str, str],
    min_weight: int = 10,
    max_len: int = 8,
) -> list[tuple[str, str, int]]:
    """Parse text+weight-only Rime YAML (e.g. tencent_core.dict.yaml) and synthesize Pinyin."""
    if not path.exists():
        return []
    rows: list[tuple[str, str, int]] = []
    text = path.read_text(encoding="utf-8", errors="ignore")
    in_body = "\n...\n" not in text and "\r\n...\r\n" not in text
    for line in text.splitlines():
        if not in_body:
            if line.strip() == "...":
                in_body = True
            continue
        if not line or line.startswith("#"):
            continue
        cols = line.split("\t")
        if len(cols) < 2:
            continue
        word = cols[0].strip()
        if not word or len(word) < 2 or len(word) > max_len:
            continue
        if not all("\u4e00" <= ch <= "\u9fff" for ch in word):
            continue
        try:
            w = int(float(cols[1].strip()))
        except ValueError:
            continue
        if w < min_weight:
            continue
        syls = word_to_syls(word, char_best, existing_word_syls)
        if not syls:
            continue
        rows.append((word, syls, w))
    return rows


def strip_admin_suffix(name: str) -> list[str]:
    shorts: list[str] = []
    for suf in (
        "特别行政区", "维吾尔自治区", "回族自治区", "壮族自治区", "自治区",
        "自治州", "自治县", "自治旗", "林区", "特区", "地区", "新区", "矿区",
        "市辖区", "省", "市", "区", "县", "盟", "旗",
    ):
        if name.endswith(suf) and len(name) - len(suf) >= 2:
            short = name[:-len(suf)]
            if short not in ("市辖", "县", "直辖", "省直辖", "自治区直辖"):
                shorts.append(short)
            break
    m = re.match(r"^([\u4e00-\u9fff]{2,4}?)(?:[\u4e00-\u9fff]{1,3}族)+(?:自治州|自治县|自治旗)?$", name)
    if m and len(m.group(1)) >= 2:
        shorts.append(m.group(1))
    return list(dict.fromkeys(shorts))


def build_char_strokes(conn: sqlite3.Connection, known_chars: set[str]) -> int:
    stroke_file = RIME_SYSTEM_DIR / "stroke.dict.yaml"
    if not stroke_file.exists():
        print("[enrich] WARN: stroke.dict.yaml not found, skipping char_strokes.")
        return 0
    best_stroke: dict[str, str] = {}
    text = stroke_file.read_text(encoding="utf-8", errors="ignore")
    in_body = False
    for line in text.splitlines():
        if not in_body:
            if line.strip() == "...":
                in_body = True
            continue
        if not line or line.startswith("#"):
            continue
        cols = line.split("\t")
        if len(cols) < 2:
            continue
        ch = cols[0].strip()
        code = cols[1].strip().lower()
        if len(ch) != 1 or not code or not re.fullmatch(r"[hspnz]+", code):
            continue
        # Include all BMP CJK unified ideographs + any char in our 41,923 char_pinyin table
        cp = ord(ch)
        if not (0x4E00 <= cp <= 0x9FFF or ch in known_chars):
            continue
        if ch not in best_stroke or len(code) < len(best_stroke[ch]):
            best_stroke[ch] = code

    conn.execute("DROP TABLE IF EXISTS char_strokes;")
    conn.execute(
        """
        CREATE TABLE char_strokes (
            ch TEXT PRIMARY KEY,
            strokes TEXT NOT NULL,
            stroke_count INTEGER NOT NULL
        ) WITHOUT ROWID;
        """
    )
    rows = [(ch, code, len(code)) for ch, code in sorted(best_stroke.items())]
    conn.executemany("INSERT INTO char_strokes (ch, strokes, stroke_count) VALUES (?, ?, ?)", rows)
    conn.execute("CREATE INDEX idx_char_strokes_prefix ON char_strokes (strokes, stroke_count);")
    print(f"[enrich] Built char_strokes table: {len(rows)} characters.")
    return len(rows)


def build_char_tones(conn: sqlite3.Connection, known_chars: set[str]) -> int:
    terra_file = RIME_SYSTEM_DIR / "terra_pinyin.dict.yaml"
    if not terra_file.exists():
        print("[enrich] WARN: terra_pinyin.dict.yaml not found, skipping char_tones.")
        return 0
    by_char: dict[str, list[tuple[str, float]]] = defaultdict(list)
    text = terra_file.read_text(encoding="utf-8", errors="ignore")
    in_body = False
    for line in text.splitlines():
        if not in_body:
            if line.strip() == "...":
                in_body = True
            continue
        if not line or line.startswith("#"):
            continue
        cols = line.split("\t")
        if len(cols) < 2:
            continue
        ch = cols[0].strip()
        if len(ch) != 1:
            continue
        cp = ord(ch)
        if not (0x4E00 <= cp <= 0x9FFF or ch in known_chars):
            continue
        py_tone = cols[1].strip().lower().replace("ü", "v")
        m = re.fullmatch(r"([a-z]+)([1-5])?", py_tone)
        if not m:
            continue
        norm_syl = normalize_syl(m.group(1))
        tone = m.group(2) if m.group(2) else "5"
        tag = f"{norm_syl}{tone}"
        pct = 50.0
        if len(cols) >= 3 and cols[2].strip().endswith("%"):
            try:
                pct = float(cols[2].strip()[:-1])
            except ValueError:
                pct = 50.0
        by_char[ch].append((tag, pct))

    # Explicitly backfill high-frequency neutral-tone / modal particles so Top-1000 chars
    # always have complete tone coverage (including tone 5 neutral + secondary tones).
    neutral_backfill: dict[str, list[tuple[str, float]]] = {
        "吗": [("ma5", 95.0), ("ma3", 3.0), ("ma2", 2.0)],
        "们": [("men5", 98.0), ("men2", 2.0)],
        "呗": [("bei5", 100.0)],
        "呢": [("ne5", 95.0), ("ni2", 5.0)],
        "吧": [("ba5", 95.0), ("ba1", 5.0)],
        "呀": [("ya5", 90.0), ("ya1", 10.0)],
        "啦": [("la5", 95.0), ("la1", 5.0)],
        "哦": [("o5", 60.0), ("o2", 25.0), ("o4", 15.0)],
        "嘛": [("ma5", 100.0)],
        "咧": [("lie5", 70.0), ("lie3", 20.0), ("lie1", 10.0)],
        "喽": [("lou5", 80.0), ("lou2", 20.0)],
        "咯": [("lo5", 70.0), ("ge1", 20.0), ("ka3", 10.0)],
        "么": [("me5", 95.0), ("mo2", 5.0)],
        "啊": [("a5", 60.0), ("a1", 25.0), ("a2", 10.0), ("a4", 5.0)],
        "的": [("de5", 92.0), ("di4", 5.0), ("di2", 3.0)],
        "了": [("le5", 90.0), ("liao3", 10.0)],
        "着": [("zhe5", 85.0), ("zhao2", 10.0), ("zhuo2", 5.0)],
        "过": [("guo4", 80.0), ("guo5", 20.0)],
        "得": [("de2", 60.0), ("de5", 30.0), ("dei3", 10.0)],
        "地": [("di4", 75.0), ("de5", 25.0)],
    }
    for ch, entries in neutral_backfill.items():
        existing_tags = {tag for tag, _ in by_char[ch]}
        for tag, pct in entries:
            if tag not in existing_tags:
                by_char[ch].append((tag, pct))

    conn.execute("DROP TABLE IF EXISTS char_tones;")
    conn.execute(
        """
        CREATE TABLE char_tones (
            ch TEXT PRIMARY KEY,
            tone_readings TEXT NOT NULL
        ) WITHOUT ROWID;
        """
    )
    rows: list[tuple[str, str]] = []
    for ch, items in sorted(by_char.items()):
        items.sort(key=lambda kv: -kv[1])
        deduped = list(dict.fromkeys(tag for tag, _ in items))
        rows.append((ch, ",".join(deduped)))
    conn.executemany("INSERT INTO char_tones (ch, tone_readings) VALUES (?, ?)", rows)
    print(f"[enrich] Built char_tones table: {len(rows)} characters.")
    return len(rows)


def build_radical_chaizi(
    conn: sqlite3.Connection,
    valid_syls: set[str],
    char_freq: dict[str, int],
) -> int:
    rad_file = RIME_DIR / "radical_flypy.dict.yaml"
    by_code: dict[str, dict[str, int]] = defaultdict(dict)

    if rad_file.exists():
        text = rad_file.read_text(encoding="utf-8", errors="ignore")
        in_body = False
        for line in text.splitlines():
            if not in_body:
                if line.strip() == "...":
                    in_body = True
                continue
            if not line or line.startswith("#"):
                continue
            cols = line.split("\t")
            if len(cols) < 2:
                continue
            ch = cols[0].strip()
            flypy_code = cols[1].strip().lower()
            if len(ch) != 1 or not flypy_code or len(flypy_code) % 2 != 0:
                continue
            if not re.fullmatch(r"[a-z]+", flypy_code):
                continue
            parts: list[str] = []
            ok = True
            for i in range(0, len(flypy_code), 2):
                syl = decode_flypy_pair(flypy_code[i : i + 2], valid_syls)
                if not syl:
                    ok = False
                    break
                parts.append(syl)
            if not ok or len(parts) < 2:
                continue
            qp_code = "".join(parts)
            w = max(1, char_freq.get(ch, 1))
            if ch not in by_code[qp_code] or w > by_code[qp_code][ch]:
                by_code[qp_code][ch] = w

    # Ensure iconic Sogou u-mode component decompositions are always top-ranked
    curated_chaizi = [
        ("huohuo", "炎", 99999), ("huohuohuo", "焱", 99999), ("huohuohuohuo", "燚", 99999),
        ("mumu", "林", 99999), ("mumumu", "森", 99999),
        ("shuishui", "沝", 99999), ("shuishuishui", "淼", 99999), ("shuishuishuishui", "㵘", 99999),
        ("jinjin", "鍂", 99999), ("jinjinjin", "鑫", 99999),
        ("tututu", "垚", 99999), ("shishishi", "磊", 99999),
        ("koukou", "吕", 99999), ("koukoukou", "品", 99999), ("koukoukoukou", "㗊", 99999),
        ("ririri", "晶", 99999), ("riyue", "明", 99999), ("yueyue", "朋", 99999), ("yueyueyue", "朤", 99999),
        ("nvzi", "好", 99999), ("nvnvnv", "姦", 99999), ("renren", "从", 99999), ("renrenren", "众", 99999),
        ("longlong", "龖", 99999), ("longlonglong", "龘", 99999),
        ("niuniuniu", "犇", 99999), ("mamama", "骉", 99999), ("yangyangyang", "羴", 99999),
        ("yuyuyu", "鱻", 99999), ("lululu", "麤", 99999), ("quanquantquan", "猋", 99999),
        ("quanquanquan", "猋", 99999), ("chongchongchong", "蟲", 99999), ("beibeibei", "贔", 99999),
        ("checheche", "轟", 99999), ("zhizhizhi", "矗", 99999), ("youyouyou", "叒", 99999),
        ("youyouyouyou", "叕", 99999), ("baibaibai", "皛", 99999), ("moumoumou", "厽", 99999),
        ("shoushou", "抙", 99999), ("erduo", "聆", 99999), ("wangbai", "皇", 99999),
        ("wangbaishi", "碧", 99999), ("tianli", "男", 99999), ("xiaoer", "尘", 99999),
        ("xiaoda", "尖", 99999), ("xiaotu", "尘", 99999), ("bugao", "歪", 99999),
        ("buzheng", "歪", 99999), ("shangkou", "忐", 99999), ("shangxin", "忐", 99999),
        ("xiaxin", "忑", 99999), ("renmu", "休", 99999), ("renyan", "信", 99999),
        ("shanchuan", "仙", 99999), ("renshan", "仙", 99999), ("yutian", "雷", 99999),
        ("yulu", "露", 99999), ("caozao", "草", 99999), ("zhumaogao", "簙", 99999),
        ("wenwu", "斌", 99999), ("wenbei", "赟", 99999), ("wangwang", "珏", 99999),
        ("qingshan", "静", 99999), ("baishui", "泉", 99999), ("tianxin", "思", 99999),
        ("menkou", "问", 99999), ("mener", "闻", 99999), ("menri", "间", 99999),
        ("menmu", "闲", 99999), ("menren", "闪", 99999), ("menxin", "闷", 99999),
    ]
    for code, ch, w in curated_chaizi:
        by_code[code][ch] = max(by_code[code].get(ch, 0), w)

    conn.execute("DROP TABLE IF EXISTS radical_chaizi;")
    conn.execute(
        """
        CREATE TABLE radical_chaizi (
            code TEXT NOT NULL,
            rank INTEGER NOT NULL,
            ch TEXT NOT NULL,
            weight INTEGER NOT NULL,
            PRIMARY KEY (code, rank)
        ) WITHOUT ROWID;
        """
    )
    batch: list[tuple[str, int, str, int]] = []
    total = 0
    for code in sorted(by_code.keys()):
        items = sorted(by_code[code].items(), key=lambda kv: (-kv[1], kv[0]))[:16]
        for rank, (ch, w) in enumerate(items):
            batch.append((code, rank, ch, w))
            total += 1
    conn.executemany(
        "INSERT INTO radical_chaizi (code, rank, ch, weight) VALUES (?, ?, ?, ?)",
        batch,
    )
    print(f"[enrich] Built radical_chaizi table: {total} entries across {len(by_code)} codes.")
    return total


def append_pinyin_simp(conn: sqlite3.Connection, source: Path) -> int:
    return append_pinyin_rows(conn, parse_rime_yaml(source))


def parse_phrase_pinyin(source: str) -> Iterable[tuple[str, str, int]]:
    from opencc import OpenCC

    to_simplified = OpenCC("t2s")
    valid_syllables = load_valid_syllables()
    tone_marks = str.maketrans("", "", "\u0304\u0301\u030c\u0300")
    for line in source.splitlines():
        word, sep, reading = line.partition(": ")
        if not sep or not re.fullmatch(r"[\u4e00-\u9fff]{2,12}", word):
            continue
        if to_simplified.convert(word) != word:
            continue
        reading = unicodedata.normalize("NFC", unicodedata.normalize("NFD", reading).translate(tone_marks))
        syllables = [normalize_syl(syllable) for syllable in reading.split()]
        if len(syllables) == len(word) and all(syllable in valid_syllables for syllable in syllables):
            yield word, " ".join(syllables), 1


def append_pinyin_rows(conn: sqlite3.Connection, rows: Iterable[tuple[str, str, int]]) -> int:
    by_py: dict[str, dict[tuple[str, str], int]] = defaultdict(dict)
    for word, syls, weight in rows:
        bucket = by_py[syls.replace(" ", "")]
        pair = (word, syls)
        bucket[pair] = max(bucket.get(pair, 0), weight)

    added = 0
    for py, bucket in sorted(by_py.items()):
        existing = conn.execute(
            "SELECT rank, word, syls, weight FROM base_words WHERE py = ?", (py,),
        ).fetchall()
        rank = max((row[0] for row in existing), default=-1) + 1
        if rank >= MAX_PER_PY:
            continue
        seen = {(word, syls) for _, word, syls, _ in existing}
        weight_ceiling = min((row[3] for row in existing), default=None)
        batch = []
        for (word, syls), weight in sorted(bucket.items(), key=lambda item: (-item[1], item[0])):
            if (word, syls) in seen:
                continue
            if weight_ceiling is not None:
                weight = min(weight, weight_ceiling)
            batch.append((py, rank, word, weight, syls))
            rank += 1
            if rank >= MAX_PER_PY:
                break
        conn.executemany(
            "INSERT INTO base_words (py, rank, word, weight, syls) VALUES (?, ?, ?, ?, ?)",
            batch,
        )
        added += len(batch)
    return added


def enrich_bundle(input_path: Path, output_path: Path, phrase_pinyin: bool = False) -> None:
    if input_path.resolve() == output_path.resolve():
        raise ValueError("--input and --output must be different paths")

    with tempfile.TemporaryDirectory(dir=output_path.parent) as work_dir:
        work = Path(work_dir)
        db_path = work / "base.sqlite"
        with gzip.open(input_path, "rb") as source, db_path.open("wb") as dest:
            shutil.copyfileobj(source, dest)

        with urllib.request.urlopen(PINYIN_SIMP_URL, timeout=30) as response:
            source_bytes = response.read()
        if hashlib.sha256(source_bytes).hexdigest() != PINYIN_SIMP_SHA256:
            raise ValueError("Rime Pinyin Simp source SHA-256 mismatch")
        source_path = work / "pinyin_simp.dict.yaml"
        source_path.write_bytes(source_bytes)

        with closing(sqlite3.connect(db_path)) as conn, conn:
            before = conn.execute("SELECT count(*) FROM base_words").fetchone()[0]
            added = append_pinyin_simp(conn, source_path)
            if phrase_pinyin:
                with urllib.request.urlopen(PHRASE_PINYIN_URL, timeout=30) as response:
                    phrase_bytes = response.read()
                if hashlib.sha256(phrase_bytes).hexdigest() != PHRASE_PINYIN_SHA256:
                    raise ValueError("phrase-pinyin-data source SHA-256 mismatch")
                phrase_added = append_pinyin_rows(conn, parse_phrase_pinyin(phrase_bytes.decode("utf-8")))
                print(f"[enrich] phrase-pinyin-data (MIT): +{phrase_added:,} entries")
            else:
                phrase_added = 0

        output_tmp = work / "enriched.sqlite.gz"
        with db_path.open("rb") as source, output_tmp.open("wb") as dest:
            with gzip.GzipFile(filename="", mode="wb", fileobj=dest, compresslevel=6, mtime=0) as gz:
                shutil.copyfileobj(source, gz)
        os.replace(output_tmp, output_path)

    print(f"[enrich] Rime Pinyin Simp (Apache-2.0): +{added:,} entries")
    print(f"[enrich] base_words: {before:,} -> {before + added + phrase_added:,} entries")


def rebuild_local_assets() -> None:
    print(f"[enrich] Decompressing {ANDROID_SQLITE_GZ} ...")
    with tempfile.NamedTemporaryFile(suffix=".sqlite", delete=False) as tmp:
        tmp_path = Path(tmp.name)
        with gzip.open(ANDROID_SQLITE_GZ, "rb") as f_in:
            shutil.copyfileobj(f_in, tmp)

    conn = sqlite3.connect(str(tmp_path))
    cur = conn.cursor()

    valid_syls = load_valid_syllables()
    char_best, char_freq = load_char_pinyin(conn)
    known_chars = set(char_best.keys()) | set(char_freq.keys())
    print(f"[enrich] Loaded {len(char_best)} single-char readings, {len(valid_syls)} valid syllables.")

    # CRITICAL FIX (Sogou J4 P0-1): Load pristine pre-v5 503,627-row baseline (preserving all
    # idioms & extended words AND exact Rime weights without any v5 flat-weight pollution!).
    by_py: dict[str, dict[str, tuple[int, str]]] = defaultdict(dict)
    existing_word_syls: dict[str, str] = {}

    import subprocess
    git_blob = subprocess.run(
        ["git", "-C", str(ROOT), "show", "HEAD:android/app/src/main/assets/dict/rime_base_words.sqlite.gz"],
        capture_output=True,
    )
    if git_blob.returncode == 0 and len(git_blob.stdout) > 1_000_000:
        print("[enrich] Loading pristine 503k baseline from git HEAD ...")
        with tempfile.NamedTemporaryFile(suffix=".sqlite", delete=False) as htmp:
            htmp.write(gzip.decompress(git_blob.stdout))
            head_path = Path(htmp.name)
        hconn = sqlite3.connect(str(head_path))
        orig_rows = 0
        for py, word, weight, syls in hconn.execute("SELECT py, word, weight, syls FROM base_words"):
            orig_rows += 1
            by_py[py][word] = (weight, syls)
            if word not in existing_word_syls:
                existing_word_syls[word] = syls
        hconn.close()
        os.unlink(head_path)
        print(f"[enrich] Loaded {orig_rows} pristine HEAD base_words rows across {len(by_py)} keys.")
    else:
        for rel in ("cn_dicts/base.dict.yaml", "cn_dicts/ext.dict.yaml"):
            for word, syls, w in parse_rime_yaml(RIME_DIR / rel):
                py = syls.replace(" ", "")
                prev = by_py[py].get(word)
                if prev is None or w > prev[0]:
                    by_py[py][word] = (w, syls)
                if word not in existing_word_syls:
                    existing_word_syls[word] = syls

    added_new = 0
    boosted_existing = 0

    def upsert(word: str, syls: str, weight: int, allow_boost: bool = False) -> None:
        """
        Insert missing word at `weight`. Only boost an existing Rime word when `allow_boost=True`
        (strictly reserved for curated Tier-1/New-Tier-1/capitals/iconic landmarks!).
        """
        nonlocal added_new, boosted_existing
        if not word or len(word) < 2 or len(word) > 12:
            return
        if not all("\u4e00" <= ch <= "\u9fff" for ch in word):
            return
        syl_parts = syls.split()
        if len(syl_parts) != len(word):
            return
        py = "".join(syl_parts)
        prev = by_py[py].get(word)
        if prev is None:
            by_py[py][word] = (weight, syls)
            added_new += 1
        elif allow_boost and weight > prev[0]:
            by_py[py][word] = (weight, syls)
            boosted_existing += 1

    # 1. Official China administrative divisions (pca.json) with CONSERVATIVE non-clobbering weights
    print(f"[enrich] Downloading official China administrative divisions ({PCA_URL}) ...")
    req = urllib.request.Request(PCA_URL, headers={"User-Agent": "Mozilla/5.0"})
    with urllib.request.urlopen(req, timeout=15) as resp:
        pca = json.loads(resp.read().decode("utf-8"))

    admin_entries = 0
    for prov, cities in pca.items():
        if all("\u4e00" <= ch <= "\u9fff" for ch in prov):
            syls = word_to_syls(prov, char_best, existing_word_syls)
            if syls:
                upsert(prov, syls, 6000, allow_boost=False)
                admin_entries += 1
            for short in strip_admin_suffix(prov):
                ss = word_to_syls(short, char_best, existing_word_syls)
                if ss:
                    upsert(short, ss, 6000, allow_boost=False)
                    admin_entries += 1
        for city, areas in cities.items():
            if city not in ("市辖区", "县", "省直辖县级行政区划", "自治区直辖县级行政区划"):
                syls = word_to_syls(city, char_best, existing_word_syls)
                if syls:
                    upsert(city, syls, 1800, allow_boost=False)
                    admin_entries += 1
                for short in strip_admin_suffix(city):
                    ss = word_to_syls(short, char_best, existing_word_syls)
                    if ss:
                        # Conservative 480 -> NEVER beats 信誉(1151), 抚养(874), 杆子(861), 雇员(851), 本息(563)!
                        upsert(short, ss, 480, allow_boost=False)
                        admin_entries += 1
            for area in areas:
                if area in ("市辖区", "县"):
                    continue
                syls = word_to_syls(area, char_best, existing_word_syls)
                if syls:
                    upsert(area, syls, 450, allow_boost=False)
                    admin_entries += 1
                for short in strip_admin_suffix(area):
                    ss = word_to_syls(short, char_best, existing_word_syls)
                    if ss:
                        # Conservative 180 -> NEVER beats 爸妈(5387), 还行(5715), 输了(5293), 激动(5260), 零食(4660)!
                        upsert(short, ss, 180, allow_boost=False)
                        admin_entries += 1
    print(f"[enrich] Processed {admin_entries} official China admin entries (non-clobbering).")

    # 2. Local Rime place/geography/exthot/ext (conservative non-clobbering insert-only weights!)
    for rel, floor_w, cap_w in [
        ("cn_dicts_cell/place.dict.yaml", 220, 1500),
        ("cn_dicts_cell/geography.dict.yaml", 120, 800),
        ("cn_dicts_cell/exthot.dict.yaml", 350, 1800),
    ]:
        rows = parse_rime_yaml(RIME_DIR / rel)
        for word, syls, w in rows:
            eff_w = min(cap_w, max(w, floor_w))
            upsert(word, syls, eff_w, allow_boost=False)
        print(f"[enrich] Ingested {len(rows)} rows from {rel}.")

    ext_rows = parse_rime_yaml(RIME_DIR / "cn_dicts/ext.dict.yaml")
    ext_geo_count = 0
    for word, syls, w in ext_rows:
        if w >= 5 and word.endswith(GEO_EXT_SUFFIXES):
            upsert(word, syls, min(1500, max(w * 10, 260)), allow_boost=False)
            ext_geo_count += 1
    print(f"[enrich] Ingested {ext_geo_count} geographic/landmark rows from ext.dict.yaml.")

    # 2b. Local Rime professional domain cell dictionaries (STRICT non-clobbering low weights!)
    for rel, floor_w, cap_w in [
        ("cn_dicts_cell/medication.dict.yaml", 55, 130),
        ("cn_dicts_cell/shulihua.dict.yaml", 55, 130),
        ("cn_dicts_cell/computer.dict.yaml", 70, 150),
        ("cn_dicts_cell/industry_product.dict.yaml", 55, 120),
        ("cn_dicts_cell/idiom.dict.yaml", 50, 115),
        ("cn_dicts_cell/history.dict.yaml", 45, 100),
        ("cn_dicts_cell/literature.dict.yaml", 45, 100),
        ("cn_dicts_cell/sport.dict.yaml", 45, 100),
        ("cn_dicts_cell/animal.dict.yaml", 45, 100),
    ]:
        rows = parse_rime_yaml(RIME_DIR / rel)
        for word, syls, w in rows:
            eff_w = min(cap_w, max(w, floor_w))
            upsert(word, syls, eff_w, allow_boost=False)
        print(f"[enrich] Ingested {len(rows)} domain rows from {rel} (non-clobbering {floor_w}-{cap_w}).")

    tencent_rows = parse_rime_text_weight_yaml(
        RIME_DIR / "cn_dicts_common/tencent_core.dict.yaml",
        char_best,
        existing_word_syls,
        min_weight=10,
        max_len=8,
    )
    for word, syls, w in tencent_rows:
        eff_w = min(120, max(35, w))
        upsert(word, syls, eff_w, allow_boost=False)
    print(f"[enrich] Ingested {len(tencent_rows)} rows from cn_dicts_common/tencent_core.dict.yaml (non-clobbering 35-120).")

    # 2c. Curated unambiguous >=3-char medical/pharma/HRT/STEM/CS compounds
    for word, syls, w in CURATED_DOMAIN_MEDICAL_TECH_TERMS:
        upsert(word, syls, w, allow_boost=(len(word) >= 3))
    print(f"[enrich] Ingested {len(CURATED_DOMAIN_MEDICAL_TECH_TERMS)} curated medical/STEM domain entries.")

    # 3. Curated Tier-1/New-Tier-1/Capitals, Iconic Landmarks, Airports, Rail Hubs, World Cities & Hot Words
    #    ONLY this explicit curated list gets `allow_boost=True`!
    for word, syls, w in ICONIC_CURATED_WEIGHTS:
        upsert(word, syls, w, allow_boost=True)
    print(f"[enrich] Ingested {len(ICONIC_CURATED_WEIGHTS)} curated iconic entries (boost-enabled).")
    print(f"[enrich] base_words delta: +{added_new} new, {boosted_existing} curated boosts.")

    # Write base_words
    cur.execute("PRAGMA journal_mode = OFF;")
    cur.execute("PRAGMA synchronous = OFF;")
    cur.execute("DELETE FROM base_words;")

    total_rows = 0
    batch: list[tuple[str, int, str, int, str]] = []
    for py in sorted(by_py.keys()):
        items = sorted(by_py[py].items(), key=lambda kv: (-kv[1][0], kv[0]))[:MAX_PER_PY]
        for rank, (word, (weight, syls)) in enumerate(items):
            batch.append((py, rank, word, weight, syls))
            total_rows += 1
            if len(batch) >= 20000:
                cur.executemany(
                    "INSERT INTO base_words (py, rank, word, weight, syls) VALUES (?, ?, ?, ?, ?)",
                    batch,
                )
                batch.clear()
    if batch:
        cur.executemany(
            "INSERT INTO base_words (py, rank, word, weight, syls) VALUES (?, ?, ?, ?, ?)",
            batch,
        )
        batch.clear()

    # 4. Enrich next_words with geographic & idiom/proverb/xiehouyu completions
    nw_existing: dict[str, dict[str, int]] = defaultdict(dict)
    for prev_w, word, weight in cur.execute("SELECT prev, word, weight FROM next_words"):
        if word not in nw_existing[prev_w] or weight > nw_existing[prev_w][word]:
            nw_existing[prev_w][word] = weight

    nw_added = 0
    for prev_w, follows in GEO_AND_IDIOM_NEXT_WORDS.items():
        for word, weight in follows:
            if word not in nw_existing[prev_w] or weight > nw_existing[prev_w][word]:
                if word not in nw_existing[prev_w]:
                    nw_added += 1
                nw_existing[prev_w][word] = weight

    cur.execute("DELETE FROM next_words;")
    nw_batch: list[tuple[str, int, str, int]] = []
    for prev_w in sorted(nw_existing.keys()):
        items = sorted(nw_existing[prev_w].items(), key=lambda kv: (-kv[1], kv[0]))[:24]
        for rank, (word, weight) in enumerate(items):
            nw_batch.append((prev_w, rank, word, weight))
    cur.executemany("INSERT INTO next_words (prev, rank, word, weight) VALUES (?, ?, ?, ?)", nw_batch)

    # 5. Build Sogou-grade char_strokes, char_tones, and radical_chaizi tables!
    build_char_strokes(conn, known_chars)
    build_char_tones(conn, known_chars)
    build_radical_chaizi(conn, valid_syls, char_freq)

    conn.commit()
    cur.execute("VACUUM;")
    conn.close()

    print(f"[enrich] Final base_words: {total_rows} rows; next_words: {len(nw_batch)} rows (+{nw_added}).")

    tmp_gz = ANDROID_SQLITE_GZ.with_suffix(".gz.tmp")
    with open(tmp_path, "rb") as f_in, gzip.open(tmp_gz, "wb", compresslevel=6) as f_out:
        shutil.copyfileobj(f_in, f_out)
    os.replace(tmp_gz, ANDROID_SQLITE_GZ)
    print(f"[enrich] Updated {ANDROID_SQLITE_GZ} ({ANDROID_SQLITE_GZ.stat().st_size / (1024*1024):.2f} MiB)")

    if DESKTOP_SQLITE.parent.exists():
        tmp_desk = DESKTOP_SQLITE.with_suffix(".sqlite.tmp")
        shutil.copyfile(tmp_path, tmp_desk)
        os.replace(tmp_desk, DESKTOP_SQLITE)
        print(f"[enrich] Synced Desktop {DESKTOP_SQLITE} ({DESKTOP_SQLITE.stat().st_size / (1024*1024):.2f} MiB)")

    os.unlink(tmp_path)


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description="Enrich the NexIME SQLite dictionary.")
    parser.add_argument("--input", type=Path, help="existing rime_base_words.sqlite.gz bundle")
    parser.add_argument("--output", type=Path, help="path for the enriched SQLite gzip bundle")
    parser.add_argument("--phrase-pinyin", action="store_true", help="also add simplified phrase-pinyin-data entries")
    args = parser.parse_args(argv)
    if (args.input is None) != (args.output is None):
        parser.error("--input and --output must be supplied together")
    if args.input is None:
        if args.phrase_pinyin:
            parser.error("--phrase-pinyin requires --input and --output")
        rebuild_local_assets()
    else:
        try:
            enrich_bundle(args.input, args.output, args.phrase_pinyin)
        except (OSError, EOFError, ImportError, ValueError, sqlite3.Error) as exc:
            parser.error(str(exc))


if __name__ == "__main__":
    main()
