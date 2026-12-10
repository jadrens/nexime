"""Evaluate and compare v2_acg vs v3_typo across targeted typos, 500 typo bench, and clean regression sets."""

from __future__ import annotations

import argparse
import gc
import importlib
import json
import os
import random
import sys
import time
from typing import Any

import torch

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, SCRIPT_DIR)

infer_mod = importlib.import_module("05_infer")
PinyinPredictor = infer_mod.PinyinPredictor

from pinyin_utils import build_pinyin_token_ids, get_pinyin_vocab, load_pinyin_dicts
from typo_graph import build_valid_typo_graph, perturb_token_sequence

V2_DIR = "/content/drive/MyDrive/pinyin_llm/final_model_v2_acg"
V3_DIR = "/content/drive/MyDrive/pinyin_llm/final_model_v3_typo"
LEXICON_PATH = "/content/work/lexicon/pinyin_lexicon.pkl"

EVAL_CORE = "/content/drive/MyDrive/pinyin_llm/eval_set.jsonl"
EVAL_COMM = "/content/drive/MyDrive/pinyin_llm/eval_set_community.jsonl"
EVAL_ACG = "/content/drive/MyDrive/pinyin_llm/eval_set_acg_proper.jsonl"

REPORT_MD = "/content/drive/MyDrive/pinyin_llm/eval_report_v3_typo.md"
REPORT_JSON = "/content/drive/MyDrive/pinyin_llm/eval_report_v3_typo.json"

SHOWCASE_CASES: list[dict[str, Any]] = [
    {"ctx": "", "py": "smdingxi", "expected": ["什么东西"], "note": "混拼+邻键(dong->ding)"},
    {"ctx": "这啥", "py": "dingxi", "expected": ["东西"], "note": "上文消歧+邻键(dong->ding)"},
    {"ctx": "甘肃", "py": "dingxi", "expected": ["定西"], "note": "地名语境保持原合法词"},
    {"ctx": "他", "py": "sila", "expected": ["死了"], "note": "尾音滑键(le->la)"},
    {"ctx": "这个设计", "py": "fangna", "expected": ["方案"], "note": "换位纠错(an->na)+上文"},
    {"ctx": "东西", "py": "fangna", "expected": ["放哪"], "note": "合法原词放哪不误改"},
    {"ctx": "我想喝", "py": "shuo", "expected": ["水"], "note": "合法词误按(shui->shuo)+饮水语境"},
    {"ctx": "他刚才", "py": "shuo", "expected": ["说"], "note": "合法词说保持原词"},
    {"ctx": "", "py": "nmsl", "expected": ["你妈死了", "尼玛死了"], "note": "纯简拼防退化(允许任一常用)", "allow_any_top5": True},
    {"ctx": "", "py": "nigeshabi", "expected": ["你个傻逼", "你个沙比", "你个沙壁", "你个傻比"], "note": "正常完整拼音防退化"},
    {"ctx": "芳文社", "py": "xiangfengzhinai", "expected": ["香风智乃"], "note": "ACG专名防退化"},
    {"ctx": "他这种态度让人非常", "py": "fangan", "expected": ["反感"], "note": "核心同音消歧防退化"},
]


def build_typo_bench_500(tokenizer, syl_set, py_tok_to_id, forward_map, limit=500) -> list[dict[str, str]]:
    """Build 500 deterministic held-out valid-syllable typo pairs (raw_py string)."""
    rows: list[dict[str, Any]] = []
    for p in (EVAL_COMM, EVAL_CORE):
        if os.path.exists(p):
            with open(p, "r", encoding="utf-8") as f:
                for line in f:
                    if line.strip():
                        rows.append(json.loads(line))
    rng = random.Random(99887)
    rng.shuffle(rows)

    id_to_any_py = {int(tid): tok for tok, tid in py_tok_to_id.items()}
    id_to_2plus = {
        int(tid): tok[4:-1]
        for tok, tid in py_tok_to_id.items()
        if len(tok) > 6 and tok.startswith("<py:") and tok.endswith(">")
    }
    CTX_ID = tokenizer.convert_tokens_to_ids("<|ctx|>")
    PY_ID = tokenizer.convert_tokens_to_ids("<|py|>")
    OUT_ID = tokenizer.convert_tokens_to_ids("<|out|>")
    EOS_ID = tokenizer.convert_tokens_to_ids("<|endoftext|>")

    cases: list[dict[str, str]] = []
    for r in rows:
        if r.get("mode") == "jianpin":
            continue
        py_ids = build_pinyin_token_ids(r["py_raw"], py_tok_to_id, tokenizer, syllable_set=syl_set)
        valid_pos = [tid for tid in py_ids if tid in id_to_2plus and forward_map.get(id_to_2plus[tid])]
        if len(valid_pos) < 2:
            continue
        seq = [CTX_ID, PY_ID] + py_ids + [OUT_ID, EOS_ID]
        new_seq, new_os, nt = perturb_token_sequence(
            seq=seq,
            out_start=2 + len(py_ids) + 1,
            py_id=PY_ID,
            out_id=OUT_ID,
            id_to_py_syl=id_to_2plus,
            id_to_any_py_tok=id_to_any_py,
            py_tok_to_id=py_tok_to_id,
            syl_set=syl_set,
            tokenizer=tokenizer,
            forward_map=forward_map,
            rng=rng,
            p_syl=1.0,
            max_typos=1,
            max_len=256,
        )
        if nt >= 1:
            pert_py_slice = new_seq[2 : new_os - 1]
            raw_parts = []
            for tid in pert_py_slice:
                tok = id_to_any_py.get(tid)
                if tok:
                    raw_parts.append(tok[4:-1])
                else:
                    raw_parts.append(tokenizer.decode([tid], skip_special_tokens=False))
            cases.append({
                "ctx": r["ctx"],
                "py_clean": r["py_raw"],
                "py_typo": "".join(raw_parts),
                "out": r["out"],
                "source": r.get("source", ""),
            })
            if len(cases) >= limit:
                break
    return cases


def eval_dataset(pred: PinyinPredictor, rows: list[dict[str, str]], py_key: str) -> dict[str, Any]:
    top1 = 0
    top5 = 0
    lat_sum = 0.0
    for r in rows:
        cands, _, ms = pred.predict(r.get("ctx", ""), r[py_key], top_k=5)
        lat_sum += ms
        exp = r["out"].strip()
        if cands and cands[0] == exp:
            top1 += 1
            top5 += 1
        elif exp in cands[:5]:
            top5 += 1
    n = max(1, len(rows))
    return {
        "count": len(rows),
        "top1": round(100.0 * top1 / n, 2),
        "top5": round(100.0 * top5 / n, 2),
        "avg_ms": round(lat_sum / n, 1),
    }


def eval_showcase(pred: PinyinPredictor) -> list[dict[str, Any]]:
    out = []
    for c in SHOWCASE_CASES:
        cands, segs, ms = pred.predict(c["ctx"], c["py"], top_k=5)
        exp = c["expected"]
        hit = "Miss"
        if cands and cands[0] in exp:
            hit = "Top-1"
        elif any(x in exp for x in cands[:5]):
            hit = "Top-5"
        out.append({
            "ctx": c["ctx"],
            "py": c["py"],
            "expected": exp,
            "top1": cands[0] if cands else "",
            "cands": cands,
            "hit": hit,
            "ms": round(ms, 1),
            "note": c["note"],
        })
    return out


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--v2_dir", type=str, default=V2_DIR)
    p.add_argument("--v3_dir", type=str, default=V3_DIR)
    p.add_argument("--lexicon_path", type=str, default=LEXICON_PATH)
    p.add_argument("--clean_limit", type=int, default=500)
    args = p.parse_args()

    lex = args.lexicon_path if os.path.exists(args.lexicon_path) else None
    load_pinyin_dicts()
    syl_set, py_tokens, _ = get_pinyin_vocab()
    forward_map, _, _ = build_valid_typo_graph(syl_set)

    # Load clean sets
    core_rows = [json.loads(l) for l in open(EVAL_CORE, encoding="utf-8") if l.strip()]
    acg_rows = [json.loads(l) for l in open(EVAL_ACG, encoding="utf-8") if l.strip()]
    if args.clean_limit > 0 and len(core_rows) > args.clean_limit:
        rng = random.Random(12345)
        rng.shuffle(core_rows)
        core_rows = core_rows[: args.clean_limit]

    results: dict[str, Any] = {}

    # 1. Evaluate v2_acg (typo_tolerant=False baseline)
    print(f"[EVAL] Loading v2_acg from {args.v2_dir}...", flush=True)
    p_v2 = PinyinPredictor(args.v2_dir, use_hybrid=True, lexicon_path=lex, typo_tolerant=False)
    typo_bench = build_typo_bench_500(p_v2.tokenizer, syl_set, p_v2.py_tok_to_id, forward_map, limit=500)
    print(f"[EVAL] Built 500-case typo bench ({len(typo_bench)} rows)", flush=True)

    results["v2_acg_strict"] = {
        "showcase": eval_showcase(p_v2),
        "typo_500": eval_dataset(p_v2, typo_bench, "py_typo"),
        "core_clean": eval_dataset(p_v2, core_rows, "py_raw"),
        "acg_clean": eval_dataset(p_v2, acg_rows, "py_raw"),
    }
    del p_v2
    gc.collect()
    if torch.cuda.is_available():
        torch.cuda.empty_cache()

    # 2. Evaluate v3_typo with typo_tolerant=True AND typo_tolerant=False
    print(f"[EVAL] Loading v3_typo from {args.v3_dir}...", flush=True)
    p_v3 = PinyinPredictor(args.v3_dir, use_hybrid=True, lexicon_path=lex, typo_tolerant=True)
    results["v3_typo_tolerant_on"] = {
        "showcase": eval_showcase(p_v3),
        "typo_500": eval_dataset(p_v3, typo_bench, "py_typo"),
        "core_clean": eval_dataset(p_v3, core_rows, "py_raw"),
        "acg_clean": eval_dataset(p_v3, acg_rows, "py_raw"),
    }

    p_v3.typo_tolerant = False
    results["v3_typo_tolerant_off"] = {
        "showcase": eval_showcase(p_v3),
        "typo_500": eval_dataset(p_v3, typo_bench, "py_typo"),
        "core_clean": eval_dataset(p_v3, core_rows, "py_raw"),
        "acg_clean": eval_dataset(p_v3, acg_rows, "py_raw"),
    }

    with open(REPORT_JSON, "w", encoding="utf-8") as f:
        json.dump(results, f, ensure_ascii=False, indent=2)

    lines = [
        "# Phase 4 合法邻键错拼抗噪模型 (`final_model_v3_typo`) 对比评测报告\n",
        "## 1. 量化对比总表\n",
        "| 模型 / 推理开关 | 500题合法错拼<br>Top-1 / Top-5 | 通用干净集<br>Top-1 / Top-5 | ACG专名干净集<br>Top-1 / Top-5 | 平均耗时 |",
        "| :--- | :---: | :---: | :---: | ---: |",
    ]
    for key, label in [
        ("v2_acg_strict", "`v2_acg` (旧模型·严格过滤)"),
        ("v3_typo_tolerant_off", "`v3_typo` (新模型·容错开关 OFF)"),
        ("v3_typo_tolerant_on", "**`v3_typo` (新模型·容错开关 ON)**"),
    ]:
        r = results[key]
        lines.append(
            f"| {label} | {r['typo_500']['top1']}% / {r['typo_500']['top5']}% | "
            f"{r['core_clean']['top1']}% / {r['core_clean']['top5']}% | "
            f"{r['acg_clean']['top1']}% / {r['acg_clean']['top5']}% | "
            f"{r['typo_500']['avg_ms']} ms |"
        )

    lines.append("\n## 2. 定向 12 题实战对比\n")
    lines.append("| 上文 | 拼音 | 期望 | `v2_acg` Top-1 | **`v3_typo` (ON) Top-1 (Top-5)** | 命中 | 说明 |")
    lines.append("| :--- | :--- | :--- | :--- | :--- | :---: | :--- |")
    sc_v2 = results["v2_acg_strict"]["showcase"]
    sc_v3 = results["v3_typo_tolerant_on"]["showcase"]
    for a, b in zip(sc_v2, sc_v3):
        lines.append(
            f"| {b['ctx'] or '（空）'} | `{b['py']}` | {'/'.join(b['expected'])} | "
            f"{a['top1']} ({a['hit']}) | **{b['top1']}** ({' / '.join(b['cands'][:3])}) | **{b['hit']}** | {b['note']} |"
        )

    md_txt = "\n".join(lines) + "\n"
    with open(REPORT_MD, "w", encoding="utf-8") as f:
        f.write(md_txt)
    print(md_txt)


if __name__ == "__main__":
    main()
