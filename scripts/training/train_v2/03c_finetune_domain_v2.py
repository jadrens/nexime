#!/usr/bin/env python3
"""Phase 4 Vertical Domain Lexicon & Long Proper-Noun Continual SFT for Qwen3-0.6B-Pinyin v2.

Continues from the Phase 3 checkpoint (`v2_final_model_p3`) to master vertical domain
vocabulary and long 4-12 char proper nouns (medical/pharma/HRT, STEM/chemistry,
tech/AI/CS, finance/law, Wikipedia proper nouns, ACG/Moegirl, geography/hotwords,
idioms, humanities, modern composite compounds) across all 4 input schemes
(Quanpin, Xiaohe, Ziranma, Microsoft) with 5% keystroke-level typo augmentation,
while preserving daily chat, cold-start first words, single chars, poetry, and typos
via 450k uniform replay.

Dataset mix (1,600,000 samples):
  1. 600k Standalone Domain Proper Nouns & Long Compounds (`ctx=""`, weight=2.4):
     Medical 24%, STEM 15%, Tech/Industry 12%, Finance/Law 8%, Wiki 12%,
     ACG 7%, Geo/Hot 7%, Idiom 6%, Humanities 4%, Composite/Daily 5%,
     with priority & 4-12 char length boost.
  2. 400k Contextualized Domain Prompts (`ctx!=""`, weight=2.2):
     Realistic domain-matched Chinese context prefixes + exact lexicon pinyin.
  3. 150k Compositional Sub-Compound Pairs (`ctx=<prefix_half>`, `target=<suffix_half>`, weight=2.0):
     Teaches compositional continuation on 6-14 char compounds (e.g., `左炔诺孕酮` + `ci'mi'pian` -> `雌醚片`).
  4. 450k Anti-Forgetting Uniform Replay (`weight=1.0`):
     Uniform replay from Phase 2 (`v2_dataset_shards`) + Phase 3 (`v2_p3_firstword_shards` if present).

Zero-leakage eval:
  Reserves 800 stratified held-out domain targets (`domain_med_stem_eval.jsonl`:
  240 medical, 140 STEM, 100 tech_industry, 80 finance_law, 80 wiki, 60 acg,
  50 geo_hot, 50 idiom) hashed by target text BEFORE constructing any training pool.

Usage (Colab A100-40GB, ~50 min):
    python3 03c_finetune_domain_v2.py \
        --base_model /content/work/v2_final_model_p3 \
        --out_dir /content/work/v2_final_model_p4 \
        --micro_bs 64 --grad_accum 4 \
        --max_lr 1.5e-5 --min_lr 1.5e-6

Build shards & eval only (no GPU required):
    python3 03c_finetune_domain_v2.py --build_only --base_model /content/work/v2_final_model_p3

Local offline dry-run (no PyTorch/PyArrow/pypinyin required):
    python3 03c_finetune_domain_v2.py --dry_run --dry_run_samples 12000
"""

from __future__ import annotations

import argparse
import glob
import gzip
import hashlib
import importlib.util
import json
import math
import os
import random
import signal
import sys
import time
import types
from collections import Counter, defaultdict
from dataclasses import dataclass
from typing import Any

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if SCRIPT_DIR not in sys.path:
    sys.path.insert(0, SCRIPT_DIR)


def _import_pinyin_utils():
    """Import pinyin_v2_utils, allowing offline --dry_run even if pypinyin is absent."""
    try:
        import pinyin_v2_utils as pvu  # type: ignore

        return pvu
    except ModuleNotFoundError as exc:
        if exc.name != "pypinyin":
            raise
        # Minimal stub only for offline --dry_run where lexicon already has exact pinyin
        stub = types.ModuleType("pypinyin")
        stub.Style = types.SimpleNamespace(NORMAL=0)
        stub.pinyin = lambda *a, **kw: []
        stub.lazy_pinyin = lambda *a, **kw: []
        stub_pd = types.ModuleType("pypinyin.pinyin_dict")
        stub_pd.pinyin_dict = {}
        sys.modules["pypinyin"] = stub
        sys.modules["pypinyin.pinyin_dict"] = stub_pd
        import pinyin_v2_utils as pvu  # type: ignore

        return pvu


PVU = _import_pinyin_utils()

LOCAL_SHARDS_DIR_DEFAULT = "/content/work/v2_dataset_shards"
LOCAL_P3_SHARDS_DEFAULT = "/content/work/v2_p3_firstword_shards"
LOCAL_EVAL_DIR_DEFAULT = "/content/work/v2_eval"
LOCAL_P4_DATA = "/content/work/v2_p4_domain_shards"
LOCAL_P4_LOG = "/content/work/logs/train_v2_p4_domain.log"
LOCAL_P4_METRICS = "/content/work/logs/metrics_v2_p4_domain.jsonl"
LOCAL_P4_REPORT = "/content/work/logs/phase4_domain_report.json"

SCHEME_WEIGHTS: tuple[tuple[str, float], ...] = (
    ("quanpin", 0.28),
    ("xiaohe", 0.24),
    ("ziranma", 0.24),
    ("microsoft", 0.24),
)

DOMAIN_SAMPLE_WEIGHTS: tuple[tuple[str, float], ...] = (
    ("medical", 0.24),
    ("stem", 0.15),
    ("tech_industry", 0.12),
    ("finance_law", 0.08),
    ("wiki", 0.12),
    ("acg", 0.07),
    ("geo_hot", 0.07),
    ("idiom", 0.06),
    ("humanities", 0.04),
    ("composite_daily", 0.05),
)

COMPOSITIONAL_DOMAIN_WEIGHTS: tuple[tuple[str, float], ...] = (
    ("medical", 0.32),
    ("stem", 0.18),
    ("tech_industry", 0.12),
    ("finance_law", 0.07),
    ("wiki", 0.12),
    ("acg", 0.06),
    ("geo_hot", 0.05),
    ("humanities", 0.04),
    ("composite_daily", 0.04),
)

PRIORITY_MULTIPLIER: dict[int, float] = {
    5: 14.0,
    4: 3.5,
    3: 2.2,
    2: 1.5,
    1: 1.0,
}

DOMAIN_CTX_PREFIXES: dict[str, tuple[str, ...]] = {
    "medical": (
        "医生开了",
        "每天吃一颗",
        "副作用包括",
        "关于",
        "查一下",
        "买一盒",
        "说明书写着",
        "换成",
        "配药需要",
        "今天吃了",
        "长期服用",
        "处方上是",
        "复查项目有",
        "药店有卖",
        "禁忌症包括",
        "过敏史包括",
        "推荐剂量是",
        "配合使用",
    ),
    "stem": (
        "化学式是",
        "反应生成",
        "根据",
        "计算",
        "实验测得",
        "公式推导涉及",
        "溶剂选用",
        "催化剂是",
        "论文提到了",
        "原理基于",
        "物理量是",
        "结构属于",
    ),
    "tech_industry": (
        "部署了",
        "接口出现",
        "优化",
        "这个模型用了",
        "排查",
        "重构了",
        "性能瓶颈在",
        "架构采用",
        "线上触发了",
        "训练时开启",
        "代码实现了",
        "支持了",
    ),
    "geo_hot": (
        "出差去",
        "导航到",
        "火车到",
        "高铁直达",
        "旅游去了",
        "位置在",
        "地图搜索",
        "地址写着",
        "天气预报说",
        "听说最近",
    ),
    "idiom": (
        "真是",
        "可谓",
        "形容这种现象用",
        "成语叫做",
        "千万不要",
        "做到",
        "让人觉得",
        "简直是",
    ),
    "humanities": (
        "历史上",
        "典故出自",
        "书中提到",
        "研究过",
        "文献记载",
        "出自",
        "关于",
    ),
    "finance_law": (
        "根据",
        "涉嫌",
        "涉及",
        "财报显示",
        "合同约定",
        "法院判决",
        "市场关注",
        "监管要求",
        "投资组合包括",
        "条款规定",
        "按照",
        "关于",
    ),
    "wiki": (
        "听说过",
        "百科词条",
        "关于",
        "查一下",
        "了解一下",
        "历史上著名的",
        "资料提到",
        "出自",
        "位于",
        "属于",
    ),
    "acg": (
        "最近在玩",
        "入坑了",
        "最喜欢的角色是",
        "番剧叫",
        "游戏里的",
        "抽到了",
        "联名了",
        "二创作品",
        "弹幕都在刷",
        "推荐看看",
    ),
    "composite_daily": (
        "今天想吃",
        "点了一份",
        "特别喜欢",
        "经常遇到",
        "感觉",
        "大家都说",
        "比赛项目是",
        "生活里",
        "其实",
        "关于",
    ),
    "general_domain": (
        "比赛项目是",
        "这种动物叫",
        "喜欢看",
        "保护区有",
        "夺冠的是",
        "关于",
    ),
}


@dataclass(frozen=True)
class LexiconEntry:
    word: str
    pinyin: str
    syllables: tuple[str, ...]
    domain: str
    priority: int


def _load_train_v2_module():
    path = os.path.join(SCRIPT_DIR, "03_train_v2.py")
    spec = importlib.util.spec_from_file_location("train_v2_mod", path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"Failed to load 03_train_v2.py from {path}")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def _resolve_lexicon_path(cli_path: str | None) -> str:
    candidates = []
    if cli_path:
        candidates.append(cli_path)
    candidates.extend(
        [
            os.path.join(SCRIPT_DIR, "domain_lexicon_v4.tsv.gz"),
            "/content/work/domain_lexicon_v4.tsv.gz",
            "/content/drive/MyDrive/pinyin_llm/domain_lexicon_v4.tsv.gz",
        ]
    )
    for p in candidates:
        if p and os.path.isfile(p):
            return p
    raise FileNotFoundError(
        f"domain_lexicon_v4.tsv.gz not found. Checked: {candidates}. "
        "Run `python3 scripts/training/train_v2/build_domain_lexicon_v4.py` first."
    )


def load_domain_lexicon(path: str) -> list[LexiconEntry]:
    """Load validated entries from domain_lexicon_v4.tsv.gz."""
    entries: list[LexiconEntry] = []
    opener = gzip.open if path.endswith(".gz") else open
    with opener(path, "rt", encoding="utf-8") as f:
        header = f.readline()
        if not header:
            raise ValueError(f"Empty lexicon file: {path}")
        for line in f:
            s = line.strip()
            if not s:
                continue
            parts = s.split("\t")
            if len(parts) < 4:
                continue
            word, py_str, domain, prio_s = parts[0], parts[1], parts[2], parts[3]
            syls = tuple(py_str.split())
            if len(syls) != len(word):
                continue
            try:
                prio = int(prio_s)
            except ValueError:
                prio = 1
            entries.append(
                LexiconEntry(
                    word=word,
                    pinyin=py_str,
                    syllables=syls,
                    domain=domain,
                    priority=prio,
                )
            )
    return entries


def _target_hash(text: str) -> str:
    return hashlib.sha256(text.strip().encode("utf-8")).hexdigest()[:16]


def _pick_weighted(rng: random.Random, table: tuple[tuple[Any, float], ...]) -> Any:
    r = rng.random()
    acc = 0.0
    for val, w in table:
        acc += w
        if r < acc:
            return val
    return table[-1][0]


def _length_boost(n_chars: int) -> float:
    if n_chars <= 3:
        return 1.0
    if n_chars <= 5:
        return 1.8
    if n_chars <= 8:
        return 2.6
    if n_chars <= 12:
        return 2.2
    return 1.3


def _entry_sampling_weight(entry: LexiconEntry) -> float:
    return PRIORITY_MULTIPLIER.get(entry.priority, 1.0) * _length_boost(len(entry.word))


def _load_existing_holdouts(eval_dir: str, exclude_fname: str | None = None) -> set[str]:
    holdouts: set[str] = set()
    if not eval_dir or not os.path.isdir(eval_dir):
        return holdouts
    for jf in sorted(glob.glob(os.path.join(eval_dir, "*.jsonl"))):
        if exclude_fname and os.path.basename(jf) == exclude_fname:
            continue
        with open(jf, "r", encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if not line:
                    continue
                try:
                    rec = json.loads(line)
                    out = str(rec.get("out", "")).strip()
                    if out:
                        holdouts.add(_target_hash(out))
                except Exception:
                    continue
    return holdouts


def _entry_to_items(syls: tuple[str, ...]) -> list[tuple[bool, str]]:
    return [(True, s) for s in syls]


def build_zero_leakage_domain_eval(
    entries: list[LexiconEntry],
    existing_holdouts: set[str],
    rng: random.Random,
    typo_rate: float = 0.05,
) -> tuple[list[dict[str, Any]], set[str]]:
    """Reserve 800 stratified held-out domain test items BEFORE building training pools.

    Breakdown (800 total):
      - 240 medical (150 5-10 char compounds, 65 2-4 char, 25 11-14 char)
      - 140 stem (80 5-10 char, 50 2-4 char, 10 11-14 char)
      - 100 tech_industry (60 4-10 char, 40 2-3 char)
      - 80 finance_law (50 4-10 char, 30 2-3 char)
      - 80 wiki (55 4-10 char, 25 2-3 char)
      - 60 acg (40 4-10 char, 20 2-3 char)
      - 50 geo_hot (25 4-10 char, 25 2-3 char)
      - 50 idiom (45 4-10 char, 5 2-3 char)

    Curated priority=5 entries are kept in training (not withheld) so the model learns
    must-know modern drug/STEM/CS/finance-law compounds while eval measures true
    out-of-sample domain generalization across open-source and Rime entries.
    """
    by_dom: dict[str, list[LexiconEntry]] = defaultdict(list)
    for e in entries:
        if e.priority >= 5:
            continue
        if _target_hash(e.word) in existing_holdouts:
            continue
        by_dom[e.domain].append(e)

    global_used: set[str] = set()

    def pick_stratified(
        pool: list[LexiconEntry], quotas: list[tuple[int, int, int]]
    ) -> list[LexiconEntry]:
        picked: list[LexiconEntry] = []
        for lo, hi, count in quotas:
            bucket = [e for e in pool if lo <= len(e.word) <= hi and e.word not in global_used]
            rng.shuffle(bucket)
            for e in bucket:
                if len(picked) >= sum(q[2] for q in quotas):
                    break
                if e.word in global_used:
                    continue
                picked.append(e)
                global_used.add(e.word)
                if len([x for x in picked if lo <= len(x.word) <= hi]) >= count:
                    break
        # Top-up from remaining pool if any length bucket had fewer items than requested
        target_total = sum(q[2] for q in quotas)
        if len(picked) < target_total:
            rem = [e for e in pool if e.word not in global_used]
            rng.shuffle(rem)
            for e in rem:
                if len(picked) >= target_total:
                    break
                if e.word in global_used:
                    continue
                picked.append(e)
                global_used.add(e.word)
        return picked[:target_total]

    chosen: list[LexiconEntry] = []
    chosen.extend(pick_stratified(by_dom["medical"], [(5, 10, 150), (2, 4, 65), (11, 14, 25)]))
    chosen.extend(pick_stratified(by_dom["stem"], [(5, 10, 80), (2, 4, 50), (11, 14, 10)]))
    chosen.extend(pick_stratified(by_dom["tech_industry"], [(4, 10, 60), (2, 3, 40)]))
    chosen.extend(pick_stratified(by_dom["finance_law"], [(4, 10, 50), (2, 3, 30)]))
    chosen.extend(pick_stratified(by_dom["wiki"], [(4, 10, 55), (2, 3, 25)]))
    chosen.extend(pick_stratified(by_dom["acg"], [(4, 10, 40), (2, 3, 20)]))
    chosen.extend(pick_stratified(by_dom["geo_hot"], [(4, 10, 25), (2, 3, 25)]))
    chosen.extend(pick_stratified(by_dom["idiom"], [(4, 10, 45), (2, 3, 5)]))

    rng.shuffle(chosen)

    eval_records: list[dict[str, Any]] = []
    holdout_hashes: set[str] = set(existing_holdouts)
    for e in chosen:
        sc = _pick_weighted(rng, SCHEME_WEIGHTS)
        ctx = ""
        if rng.random() < 0.35:
            ctx = rng.choice(DOMAIN_CTX_PREFIXES.get(e.domain, ("关于",)))
        items = _entry_to_items(e.syllables)
        py_str, has_typo, _ = PVU.simulate_scheme_input(
            items,
            sc,
            rng,
            typo_rate=typo_rate,
            allow_shorthand=(len(e.word) <= 4),
        )
        eval_records.append(
            {
                "ctx": ctx,
                "py_raw": py_str,
                "out": e.word,
                "scheme": sc,
                "domain": e.domain,
                "has_typo": has_typo,
                "source": "domain_med_stem",
            }
        )
        holdout_hashes.add(_target_hash(e.word))

    return eval_records, holdout_hashes


def generate_domain_samples(
    entries: list[LexiconEntry],
    holdout_hashes: set[str],
    n_standalone: int,
    n_contextual: int,
    n_compositional: int,
    typo_rate: float,
    rng: random.Random,
) -> list[tuple[str, str, str, str, float, str]]:
    """Generate raw (ctx, py_raw, target, scheme, weight, source) Phase 4 domain samples.

    Enforces strict zero-leakage against `holdout_hashes` on every target and suffix.
    """
    train_by_dom: dict[str, list[LexiconEntry]] = defaultdict(list)
    comp_by_dom: dict[str, list[LexiconEntry]] = defaultdict(list)
    curated_entries: list[LexiconEntry] = []

    for e in entries:
        if _target_hash(e.word) in holdout_hashes:
            continue
        train_by_dom[e.domain].append(e)
        if len(e.word) >= 6:
            comp_by_dom[e.domain].append(e)
        if e.priority >= 5:
            curated_entries.append(e)

    # Precompute sampling weights per domain
    dom_weights: dict[str, list[float]] = {
        d: [_entry_sampling_weight(e) for e in lst] for d, lst in train_by_dom.items()
    }
    comp_weights: dict[str, list[float]] = {
        d: [_entry_sampling_weight(e) for e in lst] for d, lst in comp_by_dom.items()
    }

    samples: list[tuple[str, str, str, str, float, str]] = []

    def _emit_entry(
        e: LexiconEntry,
        ctx: str,
        scheme: str,
        weight: float,
        source: str,
        tr: float,
        allow_shorthand: bool,
    ) -> None:
        items = _entry_to_items(e.syllables)
        py_str, _, _ = PVU.simulate_scheme_input(
            items, scheme, rng, typo_rate=tr, allow_shorthand=allow_shorthand
        )
        if py_str:
            samples.append((ctx, py_str, e.word, scheme, weight, source))

    # ------------------------------------------------------------------
    # 1. Standalone Domain Proper Nouns & Long Compounds (weight = 2.4)
    # ------------------------------------------------------------------
    standalone_added = 0
    # Deterministic guaranteed multi-scheme coverage for all curated priority=5 compounds
    if n_standalone >= len(curated_entries) * 12:
        for e in curated_entries:
            for sc in PVU.SCHEMES:
                # 1 clean + 2 noisy (2.5% typo) per scheme = 12 exposures per curated term
                _emit_entry(e, "", sc, 2.4, f"p4_standalone_{e.domain}", 0.0, False)
                _emit_entry(e, "", sc, 2.4, f"p4_standalone_{e.domain}", typo_rate, len(e.word) <= 4)
                _emit_entry(e, "", sc, 2.4, f"p4_standalone_{e.domain}", typo_rate, False)
                standalone_added += 3

    rem_standalone = max(0, n_standalone - standalone_added)
    for dom, frac in DOMAIN_SAMPLE_WEIGHTS:
        pool = train_by_dom.get(dom)
        if not pool:
            continue
        quota = int(round(rem_standalone * frac))
        if quota <= 0:
            continue
        picked = rng.choices(pool, weights=dom_weights[dom], k=quota)
        for e in picked:
            sc = _pick_weighted(rng, SCHEME_WEIGHTS)
            _emit_entry(
                e,
                "",
                sc,
                2.4,
                f"p4_standalone_{dom}",
                typo_rate,
                allow_shorthand=(len(e.word) <= 4),
            )
            standalone_added += 1

    # Top-up rounding remainder if any
    while standalone_added < n_standalone:
        dom = _pick_weighted(rng, DOMAIN_SAMPLE_WEIGHTS)
        pool = train_by_dom.get(dom)
        if not pool:
            continue
        e = rng.choices(pool, weights=dom_weights[dom], k=1)[0]
        sc = _pick_weighted(rng, SCHEME_WEIGHTS)
        _emit_entry(e, "", sc, 2.4, f"p4_standalone_{dom}", typo_rate, len(e.word) <= 4)
        standalone_added += 1

    # ------------------------------------------------------------------
    # 2. Contextualized Domain Prompts (weight = 2.2)
    # ------------------------------------------------------------------
    contextual_added = 0
    if n_contextual >= len(curated_entries) * 8:
        for e in curated_entries:
            prefixes = DOMAIN_CTX_PREFIXES.get(e.domain, ("关于",))
            for sc in PVU.SCHEMES:
                _emit_entry(
                    e, rng.choice(prefixes), sc, 2.2, f"p4_ctx_{e.domain}", 0.0, False
                )
                _emit_entry(
                    e, rng.choice(prefixes), sc, 2.2, f"p4_ctx_{e.domain}", typo_rate, len(e.word) <= 4
                )
                contextual_added += 2

    rem_contextual = max(0, n_contextual - contextual_added)
    for dom, frac in DOMAIN_SAMPLE_WEIGHTS:
        pool = train_by_dom.get(dom)
        if not pool:
            continue
        quota = int(round(rem_contextual * frac))
        if quota <= 0:
            continue
        prefixes = DOMAIN_CTX_PREFIXES.get(dom, ("关于",))
        picked = rng.choices(pool, weights=dom_weights[dom], k=quota)
        for e in picked:
            sc = _pick_weighted(rng, SCHEME_WEIGHTS)
            _emit_entry(
                e,
                rng.choice(prefixes),
                sc,
                2.2,
                f"p4_ctx_{dom}",
                typo_rate,
                allow_shorthand=(len(e.word) <= 4),
            )
            contextual_added += 1

    while contextual_added < n_contextual:
        dom = _pick_weighted(rng, DOMAIN_SAMPLE_WEIGHTS)
        pool = train_by_dom.get(dom)
        if not pool:
            continue
        e = rng.choices(pool, weights=dom_weights[dom], k=1)[0]
        sc = _pick_weighted(rng, SCHEME_WEIGHTS)
        prefixes = DOMAIN_CTX_PREFIXES.get(dom, ("关于",))
        _emit_entry(e, rng.choice(prefixes), sc, 2.2, f"p4_ctx_{dom}", typo_rate, len(e.word) <= 4)
        contextual_added += 1

    # ------------------------------------------------------------------
    # 3. Compositional Sub-Compound Pairs (weight = 2.0)
    # ------------------------------------------------------------------
    def _make_compositional(e: LexiconEntry, scheme: str, tr: float) -> bool:
        L = len(e.word)
        if L < 5:
            return False
        if L == 5:
            k = rng.choice((2, 3))
        else:
            lo = max(2, L // 2 - 1)
            hi = min(L - 2, L // 2 + 1)
            k = rng.randint(lo, hi)
        prefix_txt = e.word[:k]
        suffix_txt = e.word[k:]
        if _target_hash(suffix_txt) in holdout_hashes:
            return False
        if rng.random() < 0.30:
            ctx_txt = rng.choice(DOMAIN_CTX_PREFIXES.get(e.domain, ("关于",))) + prefix_txt
        else:
            ctx_txt = prefix_txt
        items = _entry_to_items(e.syllables[k:])
        py_str, _, _ = PVU.simulate_scheme_input(
            items, scheme, rng, typo_rate=tr, allow_shorthand=False
        )
        if not py_str:
            return False
        samples.append((ctx_txt, py_str, suffix_txt, scheme, 2.0, f"p4_comp_{e.domain}"))
        return True

    comp_added = 0
    long_curated = [e for e in curated_entries if len(e.word) >= 5]
    if n_compositional >= len(long_curated) * 8:
        for e in long_curated:
            for sc in PVU.SCHEMES:
                if _make_compositional(e, sc, 0.0):
                    comp_added += 1
                if _make_compositional(e, sc, typo_rate):
                    comp_added += 1

    rem_comp = max(0, n_compositional - comp_added)
    for dom, frac in COMPOSITIONAL_DOMAIN_WEIGHTS:
        pool = comp_by_dom.get(dom)
        if not pool:
            continue
        quota = int(round(rem_comp * frac))
        if quota <= 0:
            continue
        picked = rng.choices(pool, weights=comp_weights[dom], k=int(quota * 1.05) + 8)
        dom_added = 0
        for e in picked:
            if dom_added >= quota:
                break
            sc = _pick_weighted(rng, SCHEME_WEIGHTS)
            if _make_compositional(e, sc, typo_rate):
                dom_added += 1
                comp_added += 1

    guard = 0
    while comp_added < n_compositional and guard < n_compositional * 4 + 1000:
        guard += 1
        dom = _pick_weighted(rng, COMPOSITIONAL_DOMAIN_WEIGHTS)
        pool = comp_by_dom.get(dom)
        if not pool:
            continue
        e = rng.choices(pool, weights=comp_weights[dom], k=1)[0]
        sc = _pick_weighted(rng, SCHEME_WEIGHTS)
        if _make_compositional(e, sc, typo_rate):
            comp_added += 1

    return samples


def run_offline_dry_run(args: argparse.Namespace) -> None:
    """Offline self-test requiring zero GPU/PyTorch/PyArrow/pypinyin."""
    lex_path = _resolve_lexicon_path(args.lexicon_path)
    t0 = time.time()
    entries = load_domain_lexicon(lex_path)
    print(f"[P4-DRYRUN] Loaded {len(entries):,} entries from {lex_path} in {time.time() - t0:.2f}s")

    # 1. Exact Xiaohe encoding verification for `左炔诺孕酮雌醚片`
    entry_map = {e.word: e for e in entries}
    target_drug = "左炔诺孕酮雌醚片"
    assert target_drug in entry_map, f"Missing curated drug: {target_drug}"
    drug_entry = entry_map[target_drug]
    assert drug_entry.priority == 5 and drug_entry.domain == "medical", drug_entry
    rng_det = random.Random(42)
    xiaohe_pairs = [
        PVU.encode_syllable_shuangpin(s, "xiaohe", rng_det) for s in drug_entry.syllables
    ]
    xiaohe_str = " ".join(p or "?" for p in xiaohe_pairs)
    expected_xiaohe = "zo qt no yy ts ci mi pm"
    assert xiaohe_str == expected_xiaohe, f"Expected {expected_xiaohe!r}, got {xiaohe_str!r}"
    expanded = "'".join(PVU.expand_shuangpin_chunk("".join(xiaohe_pairs), "xiaohe"))
    expected_expanded = "zuo'que'nuo'yun'tong'ci'mi'pian"
    assert expanded == expected_expanded, f"Expected {expected_expanded!r}, got {expanded!r}"
    print(f"[P4-DRYRUN] Verified {target_drug}:")
    print(f"    pinyin          = {drug_entry.pinyin}")
    print(f"    xiaohe keys     = {xiaohe_str}  (EXACT MATCH)")
    print(f"    xiaohe expanded = {expanded}  (EXACT MATCH)")

    # 2. Verify zero-leakage 800-item stratified domain eval generation
    rng = random.Random(args.seed)
    eval_records, holdout_hashes = build_zero_leakage_domain_eval(
        entries, existing_holdouts=set(), rng=rng, typo_rate=args.typo_rate
    )
    assert len(eval_records) == 800, f"Expected 800 eval records, got {len(eval_records)}"
    eval_dom_counts = Counter(r["domain"] for r in eval_records)
    eval_med_long = sum(
        1 for r in eval_records if r["domain"] == "medical" and 5 <= len(r["out"]) <= 10
    )
    eval_scheme_counts = Counter(r["scheme"] for r in eval_records)
    print(
        f"[P4-DRYRUN] Built 800-item zero-leakage eval preview: "
        f"domains={dict(eval_dom_counts)} med_5_10char={eval_med_long} "
        f"schemes={dict(eval_scheme_counts)}"
    )

    # 3. Generate N dry-run training samples across standalone/contextual/compositional
    n_total = max(24, args.dry_run_samples)
    n_st = int(round(n_total * 0.52))
    n_ctx = int(round(n_total * 0.35))
    n_comp = max(1, n_total - n_st - n_ctx)
    samples = generate_domain_samples(
        entries=entries,
        holdout_hashes=holdout_hashes,
        n_standalone=n_st,
        n_contextual=n_ctx,
        n_compositional=n_comp,
        typo_rate=args.typo_rate,
        rng=rng,
    )

    # Verify ZERO leakage
    leaked = [s[2] for s in samples if _target_hash(s[2]) in holdout_hashes]
    assert not leaked, f"DATA LEAKAGE DETECTED: {leaked[:5]}"

    scheme_dist = Counter(s[3] for s in samples)
    src_bucket = Counter(s[5].split("_")[1] for s in samples)
    dom_dist = Counter(s[5].split("_", 2)[2] for s in samples)
    print(
        f"[P4-DRYRUN] Generated {len(samples):,} dry-run samples with ZERO leakage: "
        f"buckets={dict(src_bucket)} schemes={dict(scheme_dist)}"
    )
    print(f"[P4-DRYRUN] Domain sample distribution: {dict(dom_dist.most_common())}")
    print("[P4-DRYRUN] Sample preview (standalone / contextual / compositional):")
    shown_types: Counter[str] = Counter()
    for ctx, py_raw, tgt, sc, wt, src in samples:
        b = src.split("_")[1]
        if shown_types[b] < 3:
            shown_types[b] += 1
            print(f"    [{src:22s} | {sc:9s} | w={wt:.1f}] ctx={ctx!r} | py={py_raw!r} -> {tgt!r}")
    print("[P4-DRYRUN] ALL CHECKS PASSED!")


def _sample_replay_rows(
    shards_dir: str,
    p3_shards_dir: str,
    n_replay: int,
    rng: random.Random,
) -> list[tuple[list[int], int, int, float, str, str]]:
    """Sample uniform anti-forgetting replay rows from Phase 2 (+ Phase 3 if present)."""
    import pyarrow.parquet as pq

    p2_shards = sorted(glob.glob(os.path.join(shards_dir, "shard_*.parquet")))
    p3_shards = (
        sorted(glob.glob(os.path.join(p3_shards_dir, "p3_shard_*.parquet")))
        if p3_shards_dir and os.path.isdir(p3_shards_dir)
        else []
    )
    if not p2_shards and not p3_shards:
        raise FileNotFoundError(
            f"No replay shards found in {shards_dir} or {p3_shards_dir}."
        )

    if p2_shards and p3_shards:
        n_p3 = int(round(n_replay * 0.25))
        n_p2 = n_replay - n_p3
    elif p2_shards:
        n_p2, n_p3 = n_replay, 0
    else:
        n_p2, n_p3 = 0, n_replay

    rows: list[tuple[list[int], int, int, float, str, str]] = []

    def _draw_from(shard_list: list[str], target_n: int, tag: str) -> int:
        if not shard_list or target_n <= 0:
            return 0
        per_shard = math.ceil(target_n / len(shard_list))
        added = 0
        for s_idx, spath in enumerate(shard_list):
            schema_names = set(pq.read_schema(spath).names)
            cols = ["input_ids", "out_start", "seq_len"]
            if "source" in schema_names:
                cols.append("source")
            if "scheme" in schema_names:
                cols.append("scheme")
            tbl = pq.read_table(spath, columns=cols)
            ids_col = tbl["input_ids"].to_pylist()
            out_col = tbl["out_start"].to_pylist()
            len_col = tbl["seq_len"].to_pylist()
            src_col = tbl["source"].to_pylist() if "source" in schema_names else [tag] * len(ids_col)
            sc_col = tbl["scheme"].to_pylist() if "scheme" in schema_names else ["quanpin"] * len(ids_col)
            n_rows = len(ids_col)
            if n_rows == 0:
                continue
            k = min(n_rows, per_shard)
            for ri in rng.sample(range(n_rows), k):
                rows.append(
                    (
                        ids_col[ri],
                        int(out_col[ri]),
                        int(len_col[ri]),
                        1.0,
                        str(src_col[ri]),
                        str(sc_col[ri]),
                    )
                )
                added += 1
            if (s_idx + 1) % 25 == 0 or (s_idx + 1) == len(shard_list):
                print(
                    f"[P4-DATA] Replay({tag}): scanned {s_idx + 1}/{len(shard_list)} shards -> {added:,} rows",
                    flush=True,
                )
        return added

    c_p2 = _draw_from(p2_shards, n_p2, "replay_p2")
    c_p3 = _draw_from(p3_shards, n_p3, "replay_p3")
    rng.shuffle(rows)
    print(f"[P4-DATA] Replay summary: p2={c_p2:,}, p3={c_p3:,}, kept={min(len(rows), n_replay):,}", flush=True)
    return rows[:n_replay]


def build_phase4_dataset(
    args: argparse.Namespace,
    tokenizer,
    meta: dict[str, Any],
    T2,
) -> tuple[list[str], list[dict[str, Any]]]:
    """Build Phase 4 Zstd Parquet shards + zero-leakage `domain_med_stem_eval.jsonl`."""
    import pyarrow as pa
    import pyarrow.parquet as pq

    os.makedirs(args.p4_data_dir, exist_ok=True)
    os.makedirs(args.eval_dir, exist_ok=True)

    done_marker = os.path.join(args.p4_data_dir, "P4_DATA_DONE.json")
    eval_dom_path = os.path.join(args.eval_dir, "domain_med_stem_eval.jsonl")

    if (
        not args.rebuild_data
        and os.path.exists(done_marker)
        and os.path.exists(eval_dom_path)
    ):
        existing_shards = sorted(glob.glob(os.path.join(args.p4_data_dir, "p4_shard_*.parquet")))
        if existing_shards:
            print(f"[P4-DATA] Reusing {len(existing_shards)} existing Phase 4 shards.", flush=True)
            with open(eval_dom_path, "r", encoding="utf-8") as f:
                dom_eval = [json.loads(line) for line in f if line.strip()]
            return existing_shards, dom_eval

    t0 = time.time()
    rng = random.Random(args.seed)
    PVU.load_pinyin_dicts()
    syl_set, _, _ = PVU.get_pinyin_vocab()

    lex_path = _resolve_lexicon_path(args.lexicon_path)
    entries = load_domain_lexicon(lex_path)
    print(f"[P4-DATA] Loaded {len(entries):,} lexicon entries from {lex_path}", flush=True)

    # Step 1: Reserve 600 stratified held-out domain eval targets BEFORE generating training data
    existing_holdouts = _load_existing_holdouts(args.eval_dir, exclude_fname="domain_med_stem_eval.jsonl")
    eval_records, holdout_hashes = build_zero_leakage_domain_eval(
        entries=entries,
        existing_holdouts=existing_holdouts,
        rng=rng,
        typo_rate=args.typo_rate,
    )
    with open(eval_dom_path, "w", encoding="utf-8") as f:
        for rec in eval_records:
            f.write(json.dumps(rec, ensure_ascii=False) + "\n")
    T2.rclone_copy_file_blocking(eval_dom_path, "v2_eval/domain_med_stem_eval.jsonl")
    print(
        f"[P4-DATA] Wrote {len(eval_records)} zero-leakage domain eval items to {eval_dom_path} "
        f"(total holdout hashes={len(holdout_hashes):,})",
        flush=True,
    )

    # Step 2: Generate 840k domain samples (420k standalone + 300k contextual + 120k compositional)
    raw_domain_samples = generate_domain_samples(
        entries=entries,
        holdout_hashes=holdout_hashes,
        n_standalone=args.n_standalone,
        n_contextual=args.n_contextual,
        n_compositional=args.n_compositional,
        typo_rate=args.typo_rate,
        rng=rng,
    )
    print(f"[P4-DATA] Encoding {len(raw_domain_samples):,} domain samples...", flush=True)

    encoded_rows: list[tuple[list[int], int, int, float, str, str]] = []
    source_counts: Counter[str] = Counter()
    scheme_counts: Counter[str] = Counter()
    dropped = 0
    for idx, (ctx, py_raw, target, sc, wt, src) in enumerate(raw_domain_samples):
        enc = PVU.encode_v2_sample(
            ctx, py_raw, target, sc, tokenizer, meta, syl_set, max_len=args.max_len
        )
        if enc is None:
            dropped += 1
            continue
        ids, out_start = enc
        encoded_rows.append((ids, out_start, len(ids), wt, src, sc))
        source_counts[src.split("_")[1]] += 1
        scheme_counts[sc] += 1
        if (idx + 1) % 200000 == 0:
            print(f"[P4-DATA] Encoded {idx + 1:,}/{len(raw_domain_samples):,} domain samples...", flush=True)

    # Step 3: Uniform anti-forgetting replay (360k from Phase 2 + Phase 3 if present)
    if args.n_replay > 0:
        replay_rows = _sample_replay_rows(
            args.shards_dir, args.p3_shards_dir, args.n_replay, rng
        )
        encoded_rows.extend(replay_rows)
        source_counts["replay"] += len(replay_rows)

    rng.shuffle(encoded_rows)

    # Step 4: Write Zstd Parquet shards (~200k rows each -> 6 shards for 1.2M rows)
    shard_size = 200000
    out_paths: list[str] = []
    schema = pa.schema(
        [
            ("input_ids", pa.list_(pa.int32())),
            ("out_start", pa.int32()),
            ("seq_len", pa.int32()),
            ("weight", pa.float32()),
            ("source", pa.string()),
            ("scheme", pa.string()),
        ]
    )
    for idx, start in enumerate(range(0, len(encoded_rows), shard_size)):
        chunk = encoded_rows[start : start + shard_size]
        out_p = os.path.join(args.p4_data_dir, f"p4_shard_{idx:04d}.parquet")
        tmp_p = out_p + ".tmp"
        table = pa.table(
            {
                "input_ids": [r[0] for r in chunk],
                "out_start": [r[1] for r in chunk],
                "seq_len": [r[2] for r in chunk],
                "weight": [r[3] for r in chunk],
                "source": [r[4] for r in chunk],
                "scheme": [r[5] for r in chunk],
            },
            schema=schema,
        )
        pq.write_table(table, tmp_p, compression="zstd")
        os.replace(tmp_p, out_p)
        out_paths.append(out_p)

    summary = {
        "total_rows": len(encoded_rows),
        "dropped_over_max_len": dropped,
        "source_buckets": dict(source_counts),
        "domain_schemes": dict(scheme_counts),
        "eval_domain_count": len(eval_records),
        "num_shards": len(out_paths),
        "build_sec": round(time.time() - t0, 1),
    }
    with open(done_marker, "w", encoding="utf-8") as f:
        json.dump(summary, f, ensure_ascii=False, indent=2)

    print(f"[P4-DATA] Done in {summary['build_sec']}s: {summary}", flush=True)
    return out_paths, eval_records


def load_p4_eval_slices(
    tokenizer,
    meta: dict[str, Any],
    eval_dir: str,
    per_slice: int,
    max_len: int,
    T2,
) -> dict[str, list[dict[str, Any]]]:
    """Load Phase 2 (6 slices) + Phase 3 (2 slices if present) + Phase 4 domain_med_stem slice."""
    slices = T2.prepare_eval_slices(tokenizer, meta, per_slice=per_slice, max_len=max_len)
    PVU.load_pinyin_dicts()
    syl_set, _, _ = PVU.get_pinyin_vocab()
    sp = meta["special_token_ids"]
    ctx_id, py_id, out_id, eos_id = sp["ctx"], sp["py"], sp["out"], sp["eos"]
    py_tok_to_id = meta["py_token_to_id"]

    eval_root = eval_dir if os.path.isdir(eval_dir) else (
        T2.LOCAL_EVAL_DIR if os.path.isdir(T2.LOCAL_EVAL_DIR) else T2.DRIVE_EVAL_DIR
    )
    extra_files = [
        ("firstword", "val_firstword_empty.jsonl", per_slice),
        ("singlechar_ctx", "val_singlechar_ctx.jsonl", per_slice),
        ("domain_med_stem", "domain_med_stem_eval.jsonl", max(per_slice, 240)),
    ]
    for name, fname, limit in extra_files:
        fpath = os.path.join(eval_root, fname)
        if not os.path.exists(fpath):
            continue
        with open(fpath, "r", encoding="utf-8") as f:
            rows = [json.loads(line) for line in f if line.strip()]
        rng = random.Random(12345)
        rng.shuffle(rows)
        rows = rows[:limit]
        samples = []
        for r in rows:
            sc = r.get("scheme", "quanpin")
            sc_id = sp.get(f"scheme_{sc}", sp["scheme_quanpin"])
            ctx_ids = tokenizer.encode(r.get("ctx", ""), add_special_tokens=False) if r.get("ctx") else []
            py_ids = T2.build_pinyin_token_ids(
                r["py_raw"], py_tok_to_id, tokenizer, syllable_set=syl_set
            )
            out_ids = tokenizer.encode(r["out"], add_special_tokens=False)
            if not py_ids or not out_ids:
                continue
            overhead = 5 + len(py_ids) + len(out_ids)
            if overhead > max_len:
                continue
            ctx_budget = max(0, max_len - overhead)
            if len(ctx_ids) > ctx_budget:
                ctx_ids = ctx_ids[-ctx_budget:] if ctx_budget > 0 else []
            prompt_ids = [ctx_id] + ctx_ids + [sc_id, py_id] + py_ids + [out_id]
            full_ids = prompt_ids + out_ids + [eos_id]
            samples.append(
                {
                    "prompt_ids": prompt_ids,
                    "full_ids": full_ids,
                    "out_start": len(prompt_ids),
                    "target": r["out"],
                    "scheme": sc,
                }
            )
        if samples:
            slices[name] = samples
    return slices


def parse_args() -> argparse.Namespace:
    p = argparse.ArgumentParser(
        description="Phase 4 Vertical Domain Lexicon & Long Proper-Noun Continual SFT (v2)"
    )
    p.add_argument("--base_model", type=str, default="/content/work/v2_final_model_p3")
    p.add_argument("--out_dir", type=str, default="/content/work/v2_final_model_p4")
    p.add_argument("--remote_rel", type=str, default="v2_final_model_p4")
    p.add_argument("--lexicon_path", type=str, default=os.path.join(SCRIPT_DIR, "domain_lexicon_v4.tsv.gz"))
    p.add_argument("--shards_dir", type=str, default=LOCAL_SHARDS_DIR_DEFAULT)
    p.add_argument("--p3_shards_dir", type=str, default=LOCAL_P3_SHARDS_DEFAULT)
    p.add_argument("--p4_data_dir", type=str, default=LOCAL_P4_DATA)
    p.add_argument("--eval_dir", type=str, default=LOCAL_EVAL_DIR_DEFAULT)
    p.add_argument("--n_standalone", type=int, default=600000)
    p.add_argument("--n_contextual", "--n_ctx", dest="n_contextual", type=int, default=400000)
    p.add_argument("--n_compositional", "--n_sub", dest="n_compositional", type=int, default=150000)
    p.add_argument("--n_replay", type=int, default=450000)
    p.add_argument("--typo_rate", type=float, default=0.05)
    p.add_argument("--micro_bs", type=int, default=64)
    p.add_argument("--grad_accum", type=int, default=4)
    p.add_argument("--max_lr", type=float, default=1.5e-5)
    p.add_argument("--min_lr", type=float, default=1.5e-6)
    p.add_argument("--weight_decay", type=float, default=0.01)
    p.add_argument("--warmup_steps", type=int, default=180)
    p.add_argument("--max_len", type=int, default=256)
    p.add_argument("--log_every", type=int, default=50)
    p.add_argument("--val_per_slice", type=int, default=160)
    p.add_argument("--seed", type=int, default=202604)
    p.add_argument("--rebuild_data", action="store_true")
    p.add_argument(
        "--build_only",
        action="store_true",
        help="Only build domain_med_stem_eval.jsonl + Phase 4 Parquet shards, then exit without training.",
    )
    p.add_argument(
        "--dry_run",
        action="store_true",
        help="Offline verification of lexicon loader, zero-leakage eval, and 4-scheme sample generator (no GPU/PyTorch needed).",
    )
    p.add_argument("--dry_run_samples", type=int, default=200)
    return p.parse_args()


def main() -> None:
    args = parse_args()

    if args.dry_run:
        run_offline_dry_run(args)
        return

    import pyarrow.parquet as pq
    import torch
    from transformers import AutoModelForCausalLM, AutoTokenizer

    T2 = _load_train_v2_module()
    meta = T2.load_meta()
    eos_id = meta["special_token_ids"]["eos"]

    print(f"[P4] Loading tokenizer from {args.base_model}...", flush=True)
    tokenizer = AutoTokenizer.from_pretrained(args.base_model, trust_remote_code=True)
    pad_id = tokenizer.pad_token_id if tokenizer.pad_token_id is not None else eos_id

    # Step 1: Build Phase 4 shards + zero-leakage domain_med_stem_eval.jsonl
    shard_paths, _ = build_phase4_dataset(args, tokenizer, meta, T2)
    if args.build_only:
        print(f"[P4] --build_only complete. Built {len(shard_paths)} shards in {args.p4_data_dir}.", flush=True)
        return

    os.makedirs(os.path.dirname(LOCAL_P4_LOG), exist_ok=True)
    os.makedirs(args.out_dir, exist_ok=True)

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    torch.backends.cuda.matmul.allow_tf32 = True
    torch.backends.cudnn.allow_tf32 = True
    torch.manual_seed(args.seed)

    print(f"[P4] Loading Phase 3 model from {args.base_model}...", flush=True)
    model = AutoModelForCausalLM.from_pretrained(
        args.base_model,
        dtype=torch.bfloat16,
        trust_remote_code=True,
    ).to(device)
    model.config.use_cache = False

    eval_slices = load_p4_eval_slices(
        tokenizer, meta, args.eval_dir, args.val_per_slice, args.max_len, T2
    )
    print(f"[P4] Loaded {len(eval_slices)} eval slices: {list(eval_slices.keys())}", flush=True)

    # Step 2: Baseline evaluation BEFORE Phase 4 domain fine-tuning
    pre_metrics = T2.run_validation(model, tokenizer, eval_slices, pad_id, eos_id, device)
    print(f"[P4 PRE-FINETUNE EVAL] {pre_metrics}", flush=True)

    total_rows = sum(pq.read_metadata(p).num_rows for p in shard_paths)
    eff_bs = args.micro_bs * args.grad_accum
    est_total_steps = max(1, total_rows // eff_bs)
    print(
        f"[P4] Starting Phase 4 Vertical Domain Continual SFT: "
        f"rows={total_rows:,}, eff_bs={eff_bs}, est_steps={est_total_steps:,}, "
        f"lr={args.max_lr:.1e}->{args.min_lr:.1e}",
        flush=True,
    )

    for p in model.parameters():
        p.requires_grad = True
    optimizer = torch.optim.AdamW(
        model.parameters(),
        lr=args.max_lr,
        betas=(0.9, 0.95),
        weight_decay=args.weight_decay,
        fused=torch.cuda.is_available(),
    )

    stop_requested = False

    def _on_sigterm(_signum, _frame):
        nonlocal stop_requested
        stop_requested = True
        print("[P4] SIGTERM received — will save cleanly after current step.", flush=True)

    signal.signal(signal.SIGTERM, _on_sigterm)

    model.train()
    step = 0
    seen_tokens = 0
    accum_w_loss = 0.0
    accum_uw_loss = 0.0
    accum_micro = 0
    window_tokens = 0
    window_t0 = time.time()
    last_log_sync = time.time()

    with open(LOCAL_P4_METRICS, "a", encoding="utf-8") as mf:
        mf.write(json.dumps({"ts": time.time(), "event": "p4_pre_eval", **pre_metrics}) + "\n")
        mf.flush()

        for s_idx, spath in enumerate(shard_paths):
            if stop_requested:
                break
            tbl = pq.read_table(spath, columns=["input_ids", "out_start", "seq_len", "weight"])
            ids_col = tbl["input_ids"].to_pylist()
            out_col = tbl["out_start"].to_pylist()
            len_col = tbl["seq_len"].to_pylist()
            wt_col = tbl["weight"].to_pylist()

            # Length-grouped dynamic padding within mega-batches
            rng = random.Random(args.seed + 2000 + s_idx)
            indices = list(range(len(ids_col)))
            rng.shuffle(indices)
            batches: list[list[tuple[list[int], int, float]]] = []
            for mstart in range(0, len(indices), 4096):
                mega = indices[mstart : mstart + 4096]
                mega.sort(key=lambda idx: len_col[idx])
                for bstart in range(0, len(mega), args.micro_bs):
                    sub = mega[bstart : bstart + args.micro_bs]
                    batches.append([(ids_col[i], int(out_col[i]), float(wt_col[i])) for i in sub])
            rng.shuffle(batches)

            print(
                f"[P4] Consuming {os.path.basename(spath)} ({len(ids_col):,} rows, {len(batches)} micro-batches)",
                flush=True,
            )

            for batch in batches:
                input_ids, attn_mask, labels, weights, non_pad = T2.collate_batch(batch, pad_id, device)
                with torch.amp.autocast("cuda", dtype=torch.bfloat16):
                    base_out = model.model(
                        input_ids=input_ids,
                        attention_mask=attn_mask,
                        use_cache=False,
                    )
                    w_loss, uw_loss = T2.compute_weighted_loss_from_hidden(
                        model, base_out.last_hidden_state, labels, weights
                    )
                    loss_scaled = w_loss / args.grad_accum

                loss_scaled.backward()
                accum_w_loss += float(w_loss.item())
                accum_uw_loss += uw_loss
                accum_micro += 1
                seen_tokens += non_pad
                window_tokens += non_pad

                if accum_micro >= args.grad_accum:
                    lr_now = T2.cosine_lr(
                        step, args.warmup_steps, est_total_steps, args.max_lr, args.min_lr
                    )
                    for pg in optimizer.param_groups:
                        pg["lr"] = lr_now
                    torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
                    optimizer.step()
                    optimizer.zero_grad(set_to_none=True)

                    step += 1
                    step_w = accum_w_loss / accum_micro
                    step_uw = accum_uw_loss / accum_micro
                    accum_w_loss = 0.0
                    accum_uw_loss = 0.0
                    accum_micro = 0

                    if step == 1 or step % args.log_every == 0 or stop_requested:
                        dt = max(1e-3, time.time() - window_t0)
                        tps = window_tokens / dt
                        vram_gb = (
                            torch.cuda.max_memory_allocated() / (1024**3)
                            if torch.cuda.is_available()
                            else 0.0
                        )
                        pct = 100.0 * step / max(1, est_total_steps)
                        print(
                            f"[P4 step {step:04d}/{est_total_steps} ({pct:.1f}%)] "
                            f"loss={step_w:.4f} (uw={step_uw:.4f}) lr={lr_now:.2e} "
                            f"tok/s={tps:,.0f} vram={vram_gb:.1f}GB seen={seen_tokens/1e6:.2f}M",
                            flush=True,
                        )
                        mf.write(
                            json.dumps(
                                {
                                    "ts": time.time(),
                                    "phase": 4,
                                    "step": step,
                                    "est_total_steps": est_total_steps,
                                    "train_loss": round(step_w, 4),
                                    "train_loss_uw": round(step_uw, 4),
                                    "lr": lr_now,
                                    "tok_per_sec": round(tps, 1),
                                    "seen_tokens": seen_tokens,
                                }
                            )
                            + "\n"
                        )
                        mf.flush()
                        window_tokens = 0
                        window_t0 = time.time()
                        if time.time() - last_log_sync >= 300:
                            T2.rclone_copy_file_blocking(
                                LOCAL_P4_METRICS, "v2_logs/metrics_v2_p4_domain.jsonl"
                            )
                            last_log_sync = time.time()

                    if stop_requested:
                        break

        # Step 3: Post-finetune full multi-slice evaluation (Phase 2 + Phase 3 + Phase 4 domain_med_stem)
        post_metrics = T2.run_validation(model, tokenizer, eval_slices, pad_id, eos_id, device)
        print(f"[P4 POST-FINETUNE EVAL] {post_metrics}", flush=True)
        mf.write(json.dumps({"ts": time.time(), "event": "p4_post_eval", **post_metrics}) + "\n")
        mf.flush()

    # Step 4: Save locally + synchronous verified rclone upload to Drive
    print(f"[P4] Saving Phase 4 final model to {args.out_dir}...", flush=True)
    model.save_pretrained(args.out_dir, safe_serialization=True)
    tokenizer.save_pretrained(args.out_dir)
    report = {
        "base_model": args.base_model,
        "out_dir": args.out_dir,
        "steps_completed": step,
        "seen_tokens": seen_tokens,
        "pre_eval": pre_metrics,
        "post_eval": post_metrics,
        "delta": {
            k: round(post_metrics[k] - pre_metrics[k], 4)
            for k in post_metrics
            if k in pre_metrics and isinstance(post_metrics[k], (int, float))
        },
    }
    with open(os.path.join(args.out_dir, "phase4_domain_report.json"), "w", encoding="utf-8") as f:
        json.dump(report, f, ensure_ascii=False, indent=2)
    with open(LOCAL_P4_REPORT, "w", encoding="utf-8") as f:
        json.dump(report, f, ensure_ascii=False, indent=2)

    dst = T2.rclone_sync_dir_blocking(
        args.out_dir,
        args.remote_rel,
        verify_file="model.safetensors",
        exclude_patterns=["optimizer.pt"],
    )
    T2.rclone_copy_file_blocking(LOCAL_P4_METRICS, "v2_logs/metrics_v2_p4_domain.jsonl")
    T2.rclone_copy_file_blocking(LOCAL_P4_REPORT, "v2_logs/phase4_domain_report.json")
    print(f"[P4] Verified synced to Drive: {dst}", flush=True)
    print(f"[P4] Delta summary: {report['delta']}", flush=True)


if __name__ == "__main__":
    main()
