#!/usr/bin/env python3
"""Build NexIME v5 Mega Vertical Domain Lexicon (`domain_lexicon_v5.tsv.gz`).

Expands v4 (2.93M entries) to 5M+ deduplicated, validated `(word, pinyin, domain, priority)` entries
across 12 domains by unlocking full local Rime `base`/`ext`/`tencent`/`composite`/`name2`/`wanxiang jichu`
plus fresh permissive GitHub IME lexicons (`zhwikisource`, `fcitx5-pinyin-sougou-dict`, `rime-ice`,
`rime-frost`, `rime-cloverpinyin`, `CustomPinyinDictionary`, `chinese-xinhua`, `CC-CEDICT`).
"""

from __future__ import annotations

import argparse
from collections import Counter
import glob
import gzip
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tarfile
import time
import urllib.request
import zipfile

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
V2_DIR = os.path.abspath(os.path.join(SCRIPT_DIR, "..", "train_v2"))
for p in (SCRIPT_DIR, V2_DIR):
    if p not in sys.path:
        sys.path.insert(0, p)

import build_domain_lexicon_v4 as v4lex

DOMAIN_RANK_V5: dict[str, int] = {
    "medical": 12,
    "stem": 11,
    "tech_industry": 10,
    "finance_law": 9,
    "wiki": 8,
    "acg": 7,
    "geo_hot": 6,
    "person_brand": 5,
    "idiom_xiehouyu": 4,
    "humanities": 3,
    "modern_slang": 2,
    "composite_daily": 1,
}

# Patch v4lex.DOMAIN_RANK so helper functions map cleanly
v4lex.DOMAIN_RANK.update(DOMAIN_RANK_V5)

V5_RIME_EXTRA_SPECS: tuple[v4lex.DictSpec, ...] = (
    # Core & modern large local Rime dicts previously skipped or tightly capped
    v4lex.DictSpec("rime", "cn_dicts/base.dict.yaml", "composite_daily"),
    v4lex.DictSpec("rime", "cn_dicts/ext.dict.yaml", "composite_daily"),
    v4lex.DictSpec("rime", "cn_dicts_common/tencent.dict.yaml", "modern_slang", fmt="word_only_yaml"),
    v4lex.DictSpec("rime", "cn_dicts_cell/composite.dict.yaml", "composite_daily", min_weight=1, min_len=2, max_len=12, max_entries=1_200_000),
    v4lex.DictSpec("rime", "cn_dicts_cell/game.dict.yaml", "acg", min_len=2, max_len=12, max_entries=400_000, prefer_mid_len=True),
    v4lex.DictSpec("rime", "cn_dicts_cell/food.dict.yaml", "composite_daily", min_len=2, max_len=12, max_entries=250_000, prefer_mid_len=True),
    v4lex.DictSpec("rime", "cn_dicts_cell/name2.dict.yaml", "person_brand", fixed_priority=2),
    v4lex.DictSpec("rime", "cn_dicts_cell/name.dict.yaml", "person_brand", fixed_priority=2),
    v4lex.DictSpec("rime", "cn_dicts_cell/luna_pinyin.*.dict.yaml", "composite_daily"),
    # Unlock Wanxiang jichu.dict.yaml (49 MB!)
    v4lex.DictSpec("open", "wanxiang/extracted/dicts/jichu.dict.yaml", "composite_daily"),
)


def map_v4_domain(dom: str) -> str:
    return "idiom_xiehouyu" if dom == "idiom" else dom


def download_cached(url: str, dest: Path, timeout: int = 120) -> bool:
    if dest.is_file() and dest.stat().st_size > 1000:
        return True
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_suffix(dest.suffix + ".tmp")
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "NexIME-Lexicon-V5/1.0"})
        with urllib.request.urlopen(req, timeout=timeout) as resp, open(tmp, "wb") as f:
            shutil.copyfileobj(resp, f, length=1024 * 1024)
        os.replace(tmp, dest)
        return True
    except Exception as exc:
        print(f"  [DL WARN] {url} -> {exc}", flush=True)
        tmp.unlink(missing_ok=True)
        return False


def get_t2s():
    try:
        from opencc import OpenCC
        return OpenCC("t2s")
    except Exception:
        return None


def infer_sogou_domain(fname: str) -> str:
    fn = fname.lower()
    if any(k in fn for k in ("医", "药", "病", "健康", "临床", "解剖", "med")):
        return "medical"
    if any(k in fn for k in ("化学", "物理", "数学", "生物", "天文", "地质", "理工", "工程", "科学")):
        return "stem"
    if any(k in fn for k in ("计算机", "编程", "软件", "网络", "互联网", "开发", "ai", "数码", "电子", "硬件")):
        return "tech_industry"
    if any(k in fn for k in ("财经", "金融", "股票", "法律", "经济", "税务", "会计", "证券")):
        return "finance_law"
    if any(k in fn for k in ("游戏", "动漫", "二次元", "小说", "漫画", "原神", "魔兽", "英雄")):
        return "acg"
    if any(k in fn for k in ("地名", "旅游", "地理", "城市", "交通")):
        return "geo_hot"
    if any(k in fn for k in ("人名", "姓", "名人", "品牌", "明星", "歌手")):
        return "person_brand"
    if any(k in fn for k in ("成语", "谚语", "歇后语")):
        return "idiom_xiehouyu"
    if any(k in fn for k in ("历史", "诗词", "文学", "古文", "哲学", "宗教", "文化")):
        return "humanities"
    if any(k in fn for k in ("流行", "网络用语", "热词")):
        return "modern_slang"
    return "composite_daily"


def iter_yaml_file_streaming(
    path: Path,
    cc,
    min_len: int = 2,
    max_len: int = 12,
    strip_wiki_meta: bool = True,
    max_entries: int | None = None,
    fixed_prio: int | None = None,
):
    in_body = False
    yielded = 0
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
            if cc is not None:
                word = cc.convert(word)
            wl = len(word)
            if not (min_len <= wl <= max_len):
                continue
            if not v4lex.CJK_ONLY_RE.match(word):
                continue
            if strip_wiki_meta and v4lex.WIKI_META_NOISE_RE.search(word):
                continue
            py_col = parts[1].strip()
            raw_tokens = [tok.split(";")[0].strip() for tok in py_col.split() if tok.strip()]
            norm_py = v4lex.validate_entry(word, raw_tokens, min_len=min_len, max_len=max_len)
            if norm_py is None:
                continue
            wt = v4lex._parse_int(parts[2], 0) if len(parts) >= 3 else 0
            prio = fixed_prio if fixed_prio is not None else v4lex.rime_weight_to_priority(wt)
            yield word, norm_py, prio
            yielded += 1
            if max_entries is not None and yielded >= max_entries:
                break


def parse_libime_txt(path: Path, cc, fixed_prio: int = 2, max_entries: int | None = None):
    """Parse output of `libime_pinyindict -d` (lines: `word py1'py2... freq`)."""
    yielded = 0
    with open(path, "r", encoding="utf-8", errors="replace") as f:
        for line in f:
            s = line.strip()
            if not s or s.startswith("#"):
                continue
            parts = s.split()
            if len(parts) < 2:
                continue
            word = cc.convert(parts[0].strip()) if cc is not None else parts[0].strip()
            if not (2 <= len(word) <= 12) or not v4lex.CJK_ONLY_RE.match(word):
                continue
            raw_tokens = parts[1].replace("'", " ").split()
            norm_py = v4lex.validate_entry(word, raw_tokens, min_len=2, max_len=12)
            if norm_py is None:
                continue
            yield word, norm_py, fixed_prio
            yielded += 1
            if max_entries is not None and yielded >= max_entries:
                break


def parse_cedict_gz(path: Path, cc):
    """Parse CC-CEDICT (`trad simp [pin1 yin1] /gloss/`)."""
    line_re = re.compile(r"^(\S+)\s+(\S+)\s+\[([^\]]+)\]\s+/")
    with gzip.open(path, "rt", encoding="utf-8", errors="replace") as f:
        for line in f:
            if not line or line.startswith("#"):
                continue
            m = line_re.match(line)
            if not m:
                continue
            simp = cc.convert(m.group(2)) if cc is not None else m.group(2)
            if not (2 <= len(simp) <= 12) or not v4lex.CJK_ONLY_RE.match(simp):
                continue
            raw_tokens = m.group(3).replace("u:", "v").replace("U:", "v").split()
            norm_py = v4lex.validate_entry(simp, raw_tokens, min_len=2, max_len=12)
            if norm_py is not None:
                yield simp, norm_py, 3


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            b = f.read(8 * 1024 * 1024)
            if not b:
                break
            h.update(b)
    return h.hexdigest()


def build_mega_lexicon_v5(
    rime_dir: str,
    open_cache_dir: str,
    v5_cache_dir: str,
    out_path: str,
    sqlite_path: str | None = None,
) -> None:
    t0 = time.time()
    cc = get_t2s()
    rime_root = v4lex._resolve_rime_root(rime_dir)
    v5_cache = Path(v5_cache_dir)
    v5_cache.mkdir(parents=True, exist_ok=True)

    lexicon: dict[tuple[str, str], tuple[str, int]] = {}
    known_word_pinyin: dict[str, tuple[str, int, int]] = {}
    source_counts: list[tuple[str, str, int]] = []

    def _merge(word: str, norm_py: str, domain: str, prio: int, record_known: bool) -> None:
        domain = map_v4_domain(domain)
        key = (word, norm_py)
        prev = lexicon.get(key)
        if prev is None:
            lexicon[key] = (domain, prio)
        else:
            prev_dom, prev_prio = prev
            best_dom = domain if DOMAIN_RANK_V5[domain] > DOMAIN_RANK_V5[prev_dom] else prev_dom
            lexicon[key] = (best_dom, max(prev_prio, prio))
        if record_known:
            dr = DOMAIN_RANK_V5[domain]
            kp = known_word_pinyin.get(word)
            if kp is None or (prio, dr) > (kp[2], kp[1]):
                known_word_pinyin[word] = (norm_py, dr, prio)

    # 1. Local Rime + existing open_dicts_cache + unlocked v5 specs
    all_pinyin_specs = (*v4lex.LOCAL_RIME_SPECS, *v4lex.OPEN_CACHE_PINYIN_SPECS, *V5_RIME_EXTRA_SPECS)
    for spec in all_pinyin_specs:
        try:
            paths = v4lex._resolve_spec_paths(spec, rime_root, open_cache_dir)
        except FileNotFoundError as exc:
            print(f"  [WARN] {exc}", flush=True)
            continue
        for fpath in paths:
            if spec.fmt == "word_only_yaml":
                continue
            parsed = v4lex.parse_rime_yaml(fpath, spec)
            dom = map_v4_domain(spec.domain)
            rel_base = rime_root if spec.source_root == "rime" else os.path.abspath(os.path.expanduser(open_cache_dir))
            tag = f"{spec.source_root}:{os.path.relpath(fpath, rel_base)}"
            cnt = 0
            for word, norm_py, prio in parsed:
                w_s = cc.convert(word) if cc is not None else word
                if not v4lex.CJK_ONLY_RE.match(w_s):
                    continue
                _merge(w_s, norm_py, dom, prio, record_known=True)
                cnt += 1
            source_counts.append((tag, dom, cnt))
            print(f"  [LOCAL/OPEN] {tag:<46} -> {dom:<14} +{cnt:,}", flush=True)

    # 2. Fresh GitHub open-source pinyin-bearing dictionaries
    # 2a. zhwikisource-20261018.dict.yaml (186 MB classical/encyclopedic)
    ws_p = v5_cache / "zhwikisource-20261018.dict.yaml"
    if download_cached("https://github.com/felixonmars/fcitx5-pinyin-zhwiki/releases/download/0.3.1/zhwikisource-20261018.dict.yaml", ws_p, timeout=240):
        cnt = 0
        for w, py, prio in iter_yaml_file_streaming(ws_p, cc, min_len=2, max_len=12, max_entries=800_000, fixed_prio=1):
            _merge(w, py, "humanities", prio, record_known=True)
            cnt += 1
        source_counts.append(("gh:zhwikisource-20261018", "humanities", cnt))
        print(f"  [GH] zhwikisource-20261018 -> +{cnt:,}", flush=True)
        ws_p.unlink(missing_ok=True)

    # 2b. rime-ice & rime-frost latest cn_dicts
    gh_yaml_urls = [
        ("gh:rime-ice/base", "https://raw.githubusercontent.com/iDvel/rime-ice/main/cn_dicts/base.dict.yaml", "composite_daily"),
        ("gh:rime-ice/ext", "https://raw.githubusercontent.com/iDvel/rime-ice/main/cn_dicts/ext.dict.yaml", "composite_daily"),
        ("gh:rime-frost/base", "https://raw.githubusercontent.com/gaboolic/rime-frost/main/cn_dicts/base.dict.yaml", "composite_daily"),
        ("gh:rime-frost/ext", "https://raw.githubusercontent.com/gaboolic/rime-frost/main/cn_dicts/ext.dict.yaml", "composite_daily"),
        ("gh:rime-frost/name", "https://raw.githubusercontent.com/gaboolic/rime-frost/main/cn_dicts_cell/name.dict.yaml", "person_brand"),
        ("gh:rime-frost/name2", "https://raw.githubusercontent.com/gaboolic/rime-frost/main/cn_dicts_cell/name2.dict.yaml", "person_brand"),
        ("gh:rime-frost/medication", "https://raw.githubusercontent.com/gaboolic/rime-frost/main/cn_dicts_cell/medication.dict.yaml", "medical"),
        ("gh:rime-frost/game", "https://raw.githubusercontent.com/gaboolic/rime-frost/main/cn_dicts_cell/game.dict.yaml", "acg"),
    ]
    for tag, url, dom in gh_yaml_urls:
        dest = v5_cache / f"{tag.replace('/', '_').replace(':', '_')}.dict.yaml"
        if download_cached(url, dest):
            cnt = 0
            for w, py, prio in iter_yaml_file_streaming(dest, cc, min_len=2, max_len=12):
                _merge(w, py, dom, prio, record_known=True)
                cnt += 1
            source_counts.append((tag, dom, cnt))
            print(f"  [GH] {tag:<28} -> +{cnt:,}", flush=True)
            dest.unlink(missing_ok=True)

    # 2c. rime-cloverpinyin 1.1.4
    clover_zip = v5_cache / "clover.schema-1.1.4.zip"
    if download_cached("https://github.com/fkxxyz/rime-cloverpinyin/releases/download/1.1.4/clover.schema-1.1.4.zip", clover_zip, timeout=180):
        clover_dir = v5_cache / "clover"
        clover_dir.mkdir(exist_ok=True)
        try:
            with zipfile.ZipFile(clover_zip) as zf:
                zf.extractall(clover_dir)
            cnt = 0
            for yp in sorted(clover_dir.rglob("*.dict.yaml")):
                for w, py, prio in iter_yaml_file_streaming(yp, cc, min_len=2, max_len=12):
                    _merge(w, py, "composite_daily", prio, record_known=True)
                    cnt += 1
            source_counts.append(("gh:rime-cloverpinyin", "composite_daily", cnt))
            print(f"  [GH] rime-cloverpinyin -> +{cnt:,}", flush=True)
        except Exception as exc:
            print(f"  [WARN] clover: {exc}", flush=True)
        shutil.rmtree(clover_dir, ignore_errors=True)
        clover_zip.unlink(missing_ok=True)

    # 2d. CC-CEDICT (CC-BY-SA-4.0)
    cedict_p = v5_cache / "cedict.txt.gz"
    if download_cached("https://www.mdbg.net/chinese/export/cedict/cedict_1_0_ts_utf-8_mdbg.txt.gz", cedict_p):
        cnt = 0
        for w, py, prio in parse_cedict_gz(cedict_p, cc):
            _merge(w, py, "composite_daily", prio, record_known=True)
            cnt += 1
        source_counts.append(("cc-cedict", "composite_daily", cnt))
        print(f"  [GH] CC-CEDICT -> +{cnt:,}", flush=True)
        cedict_p.unlink(missing_ok=True)

    # 2e. blackteahamburger/fcitx5-pinyin-sougou-dict (`Unlicense`, sougou_dict.tar.gz 188 MB)
    libime_bin = shutil.which("libime_pinyindict")
    sg_tar = v5_cache / "sougou_dict.tar.gz"
    if libime_bin and download_cached("https://github.com/blackteahamburger/fcitx5-pinyin-sougou-dict/releases/download/20261120/sougou_dict.tar.gz", sg_tar, timeout=300):
        sg_dir = v5_cache / "sougou_extracted"
        sg_dir.mkdir(exist_ok=True)
        try:
            with tarfile.open(sg_tar, "r:gz") as tf:
                tf.extractall(sg_dir)
            cnt = 0
            for df in sorted(sg_dir.rglob("*.dict")):
                txt_p = df.with_suffix(".txt")
                res = subprocess.run([libime_bin, "-d", str(df), str(txt_p)], capture_output=True)
                if res.returncode == 0 and txt_p.is_file():
                    dom = infer_sogou_domain(df.name)
                    for w, py, prio in parse_libime_txt(txt_p, cc, fixed_prio=2):
                        _merge(w, py, dom, prio, record_known=True)
                        cnt += 1
                df.unlink(missing_ok=True)
                txt_p.unlink(missing_ok=True)
            source_counts.append(("gh:fcitx5-pinyin-sougou-dict", "multi_domain", cnt))
            print(f"  [GH] sougou_dict.tar.gz -> +{cnt:,}", flush=True)
        except Exception as exc:
            print(f"  [WARN] sougou_dict: {exc}", flush=True)
        shutil.rmtree(sg_dir, ignore_errors=True)
        sg_tar.unlink(missing_ok=True)
    else:
        # Fallback to sougou.dict.yaml (432 MB) if libime_pinyindict unavailable
        sg_yaml = v5_cache / "sougou.dict.yaml"
        if download_cached("https://github.com/blackteahamburger/fcitx5-pinyin-sougou-dict/releases/download/20261120/sougou.dict.yaml", sg_yaml, timeout=400):
            cnt = 0
            for w, py, prio in iter_yaml_file_streaming(sg_yaml, cc, min_len=2, max_len=10, max_entries=2_200_000, fixed_prio=2):
                _merge(w, py, "composite_daily", prio, record_known=True)
                cnt += 1
            source_counts.append(("gh:sougou.dict.yaml", "composite_daily", cnt))
            print(f"  [GH] sougou.dict.yaml -> +{cnt:,}", flush=True)
            sg_yaml.unlink(missing_ok=True)

    # 2f. wuhgit/CustomPinyinDictionary (`CC-BY-SA-4.0`, 28.3 MB)
    cpd_dict = v5_cache / "CustomPinyinDictionary_Fcitx.dict"
    if libime_bin and download_cached("https://github.com/wuhgit/CustomPinyinDictionary/releases/download/assets/CustomPinyinDictionary_Fcitx.dict", cpd_dict, timeout=180):
        cpd_txt = v5_cache / "cpd.txt"
        if subprocess.run([libime_bin, "-d", str(cpd_dict), str(cpd_txt)], capture_output=True).returncode == 0:
            cnt = 0
            for w, py, prio in parse_libime_txt(cpd_txt, cc, fixed_prio=3):
                _merge(w, py, "modern_slang", prio, record_known=True)
                cnt += 1
            source_counts.append(("gh:CustomPinyinDictionary", "modern_slang", cnt))
            print(f"  [GH] CustomPinyinDictionary -> +{cnt:,}", flush=True)
        cpd_txt.unlink(missing_ok=True)
        cpd_dict.unlink(missing_ok=True)

    # 3. Word-only sources (THUOCL + local/GitHub tencent + chinese-xinhua ci.json/xiehouyu.json/idiom.json)
    known_map = {w: py for w, (py, _, _) in known_word_pinyin.items()}
    converter = v4lex.WordPinyinConverter(known_map, sqlite_path=sqlite_path)

    word_only_specs = list(v4lex.WORD_ONLY_SPECS) + [
        v4lex.DictSpec("rime", "cn_dicts_common/tencent.dict.yaml", "modern_slang", fmt="word_only_yaml"),
    ]
    for spec in word_only_specs:
        for fpath in v4lex._resolve_spec_paths(spec, rime_root, open_cache_dir):
            parsed = v4lex.parse_word_only_dict(fpath, spec, converter)
            dom = map_v4_domain(spec.domain)
            rel_base = rime_root if spec.source_root == "rime" else os.path.abspath(os.path.expanduser(open_cache_dir))
            tag = f"{spec.source_root}:{os.path.relpath(fpath, rel_base)}"
            cnt = 0
            for word, norm_py, prio in parsed:
                w_s = cc.convert(word) if cc is not None else word
                if v4lex.CJK_ONLY_RE.match(w_s):
                    _merge(w_s, norm_py, dom, prio, record_known=False)
                    cnt += 1
            source_counts.append((tag, dom, cnt))
            print(f"  [WORD-ONLY] {tag:<42} -> {dom:<14} +{cnt:,}", flush=True)

    # chinese-xinhua: ci.json, idiom.json, xiehouyu.json
    xh_specs = [
        ("gh:xinhua/ci.json", "https://raw.githubusercontent.com/pwxcoo/chinese-xinhua/master/data/ci.json", "composite_daily", "ci"),
        ("gh:xinhua/idiom.json", "https://raw.githubusercontent.com/pwxcoo/chinese-xinhua/master/data/idiom.json", "idiom_xiehouyu", "word"),
        ("gh:xinhua/xiehouyu.json", "https://raw.githubusercontent.com/pwxcoo/chinese-xinhua/master/data/xiehouyu.json", "idiom_xiehouyu", "riddle"),
    ]
    for tag, url, dom, field in xh_specs:
        jp = v5_cache / f"{tag.split('/')[-1]}"
        if download_cached(url, jp):
            cnt = 0
            try:
                for row in json.loads(jp.read_text(encoding="utf-8")):
                    w = str(row.get(field, "")).strip()
                    if cc is not None:
                        w = cc.convert(w)
                    if not (2 <= len(w) <= 12) or not v4lex.CJK_ONLY_RE.match(w):
                        continue
                    py = converter.convert(w, dom)
                    if py:
                        _merge(w, py, dom, 3, record_known=False)
                        cnt += 1
            except Exception as exc:
                print(f"  [WARN] {tag}: {exc}", flush=True)
            source_counts.append((tag, dom, cnt))
            print(f"  [GH] {tag:<28} -> +{cnt:,}", flush=True)
            jp.unlink(missing_ok=True)

    # 4. Inject CURATED_PRIORITY5 exclusively
    curated_words = {w for w, _, _ in v4lex.CURATED_PRIORITY5}
    for k in [k for k in lexicon if k[0] in curated_words]:
        del lexicon[k]
    for word, py_str, dom in v4lex.CURATED_PRIORITY5:
        norm_py = v4lex.validate_entry(word, py_str.split())
        if norm_py:
            lexicon[(word, norm_py)] = (map_v4_domain(dom), 5)

    # Sort & write TSV.gz
    rows = sorted(
        ((w, py, dom, prio) for (w, py), (dom, prio) in lexicon.items()),
        key=lambda x: (-DOMAIN_RANK_V5[x[2]], x[2], -x[3], x[0], x[1]),
    )
    out_p = Path(out_path)
    out_p.parent.mkdir(parents=True, exist_ok=True)
    tmp_p = Path(str(out_p) + ".tmp")
    with gzip.open(tmp_p, "wt", encoding="utf-8", compresslevel=6) as gz:
        gz.write("word\tpinyin\tdomain\tpriority\n")
        for w, py, dom, prio in rows:
            gz.write(f"{w}\t{py}\t{dom}\t{prio}\n")
    os.replace(tmp_p, out_p)

    dom_counts = Counter(r[2] for r in rows)
    prio_counts = Counter(r[3] for r in rows)
    stats = {
        "pack_name": "domain_lexicon_v5",
        "filename": out_p.name,
        "entries": len(rows),
        "unique_words": len({r[0] for r in rows}),
        "size_mb": round(out_p.stat().st_size / (1024 * 1024), 2),
        "sha256": sha256_file(out_p),
        "elapsed_sec": round(time.time() - t0, 1),
        "domains": dict(dom_counts),
        "priorities": {str(k): v for k, v in sorted(prio_counts.items(), reverse=True)},
        "sources": [{"source": t, "domain": d, "parsed": c} for t, d, c in source_counts],
    }
    Path(str(out_p) + ".stats.json").write_text(json.dumps(stats, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"\n[LEXICON-V5 DONE] {out_p}: {len(rows):,} entries ({stats['unique_words']:,} unique words), {stats['size_mb']} MB, {stats['elapsed_sec']}s", flush=True)
    for d, c in sorted(dom_counts.items(), key=lambda x: (-DOMAIN_RANK_V5[x[0]], -x[1])):
        print(f"  {d:<16}: {c:>10,} ({100*c/max(1, len(rows)):5.2f}%)", flush=True)


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--rime_dir", default=os.path.expanduser("~/.local/share/fcitx5/rime"))
    ap.add_argument("--open_cache_dir", default=os.path.join(V2_DIR, "open_dicts_cache"))
    ap.add_argument("--v5_cache_dir", default="/content/work/v5_lex_cache")
    ap.add_argument("--sqlite_path", default=os.path.expanduser("~/.local/share/nexime/rime_base_words.sqlite"))
    ap.add_argument("--out", default="/content/work/v4_corpora/domain_lexicon_v5.tsv.gz")
    args = ap.parse_args()
    build_mega_lexicon_v5(args.rime_dir, args.open_cache_dir, args.v5_cache_dir, args.out, args.sqlite_path)


if __name__ == "__main__":
    main()
