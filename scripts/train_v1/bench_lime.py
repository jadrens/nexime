"""Head-to-head benchmark on xushengfeng/lime's 4 test articles.

Evaluates both:
  Mode 1 (Word-Granularity Oracle): Comparable to LIME's top-1/top-5 character coverage.
  Mode 2 (Full-Clause One-Shot): Whole contiguous Han clause entered at once (1 - CER & exact match).
"""

from __future__ import annotations

import argparse
import importlib
import json
import os
import re
import sys
import time
from typing import Any

import jieba
import pypinyin
from pypinyin import Style
import torch
from transformers import AutoModelForCausalLM, AutoTokenizer

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, SCRIPT_DIR)

from pinyin_utils import (
    CTX_TOKEN,
    EOS_TOKEN,
    OUT_TOKEN,
    PY_TOKEN,
    _normalize_syl,
    build_pinyin_token_ids,
    get_pinyin_vocab,
    load_pinyin_dicts,
)

HAN_RUN_RE = re.compile(r"[\u4e00-\u9fff\u3400-\u4dbf\uf900-\ufaff]+")
ARTICLES = ["冰灯.txt", "孔乙己.txt", "一件小事.txt", "论语.txt"]

# Published baseline figures from https://github.com/xushengfeng/lime/blob/master/bench/results.md
LIME_PUBLISHED = {
    "冰灯.txt": {"chars": 936, "lime_top1": 69.66, "lime_top5": 96.05, "rime_top1": 59.40, "rime_top5": 88.14},
    "孔乙己.txt": {"chars": 2180, "lime_top1": 66.70, "lime_top5": 97.02, "rime_top1": 66.38, "rime_top5": 94.04},
    "一件小事.txt": {"chars": 865, "lime_top1": 61.97, "lime_top5": 96.99, "rime_top1": 67.28, "rime_top5": 91.91},
    "论语.txt": {"chars": 1410, "lime_top1": 73.33, "lime_top5": 94.96, "rime_top1": 62.27, "rime_top5": 85.53},
}


def levenshtein(a: str, b: str) -> int:
    if len(a) < len(b):
        a, b = b, a
    if not b:
        return len(a)
    prev = list(range(len(b) + 1))
    for i, ca in enumerate(a, 1):
        curr = [i]
        for j, cb in enumerate(b, 1):
            curr.append(min(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + (ca != cb)))
        prev = curr
    return prev[-1]


def han_run_syllables(text: str) -> list[str]:
    syls = pypinyin.lazy_pinyin(text, style=Style.NORMAL, v_to_u=False)
    if len(syls) == len(text):
        return [_normalize_syl(s) or s.lower() for s in syls]
    out: list[str] = []
    for ch in text:
        s = pypinyin.lazy_pinyin(ch, style=Style.NORMAL, v_to_u=False)[0]
        out.append(_normalize_syl(s) or ch.lower())
    return out


class BatchedPredictor:
    def __init__(self, model_dir: str, use_hybrid: bool = False) -> None:
        load_pinyin_dicts()
        self.syl_set, py_tokens, _ = get_pinyin_vocab()
        self.use_hybrid = use_hybrid
        self.hybrid_predictor = None

        if use_hybrid:
            try:
                infer_mod = importlib.import_module("05_infer")
                self.hybrid_predictor = infer_mod.PinyinPredictor(model_dir=model_dir, use_hybrid=True)
                self.device = self.hybrid_predictor.device
                return
            except TypeError:
                print("[WARN] 05_infer.PinyinPredictor does not support use_hybrid=True yet; falling back to batched neural beam.")
                self.use_hybrid = False

        self.device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
        dtype = torch.bfloat16 if self.device.type == "cuda" else torch.float32
        self.tokenizer = AutoTokenizer.from_pretrained(model_dir)
        self.model = AutoModelForCausalLM.from_pretrained(model_dir, dtype=dtype).to(self.device)
        self.model.eval()
        self.py_tok_to_id = {t: self.tokenizer.convert_tokens_to_ids(t) for t in py_tokens}
        self.ctx_id = self.tokenizer.convert_tokens_to_ids(CTX_TOKEN)
        self.py_id = self.tokenizer.convert_tokens_to_ids(PY_TOKEN)
        self.out_id = self.tokenizer.convert_tokens_to_ids(OUT_TOKEN)
        self.eos_id = self.tokenizer.convert_tokens_to_ids(EOS_TOKEN)
        self.pad_id = self.tokenizer.pad_token_id or self.eos_id

    def encode_prompt(self, ctx: str, py_raw: str) -> list[int]:
        py_ids = build_pinyin_token_ids(py_raw, self.py_tok_to_id, self.tokenizer, syllable_set=self.syl_set)
        ctx_budget = max(0, 200 - len(py_ids))
        ctx_tail = ctx[-400:] if len(ctx) > 400 else ctx
        ctx_ids = self.tokenizer.encode(ctx_tail, add_special_tokens=False) if ctx_tail else []
        if len(ctx_ids) > ctx_budget:
            ctx_ids = ctx_ids[-ctx_budget:] if ctx_budget > 0 else []
        return [self.ctx_id] + ctx_ids + [self.py_id] + py_ids + [self.out_id]

    @torch.no_grad()
    def predict_batch(
        self, items: list[tuple[str, str]], top_k: int = 5, batch_size: int = 16, max_new_tokens: int = 40
    ) -> list[list[str]]:
        if self.use_hybrid and self.hybrid_predictor is not None:
            results: list[list[str]] = []
            for ctx, py_raw in items:
                cands, _, _ = self.hybrid_predictor.predict(ctx, py_raw, top_k=top_k, max_new_tokens=max_new_tokens)
                results.append(cands)
            return results

        results = []
        for start in range(0, len(items), batch_size):
            chunk = items[start : start + batch_size]
            prompts = [self.encode_prompt(ctx, py) for ctx, py in chunk]
            max_len = max(len(p) for p in prompts)
            input_ids = []
            attn_mask = []
            for p in prompts:
                pad_len = max_len - len(p)
                input_ids.append([self.pad_id] * pad_len + p)
                attn_mask.append([0] * pad_len + [1] * len(p))

            inp = torch.tensor(input_ids, dtype=torch.long, device=self.device)
            mask = torch.tensor(attn_mask, dtype=torch.long, device=self.device)
            out = self.model.generate(
                input_ids=inp,
                attention_mask=mask,
                max_new_tokens=max_new_tokens,
                num_beams=top_k,
                num_return_sequences=top_k,
                early_stopping=True,
                do_sample=False,
                pad_token_id=self.pad_id,
                eos_token_id=self.eos_id,
            )
            for b in range(len(chunk)):
                cands: list[str] = []
                seen: set[str] = set()
                for k in range(top_k):
                    seq = out[b * top_k + k, max_len:].tolist()
                    if self.eos_id in seq:
                        seq = seq[: seq.index(self.eos_id)]
                    txt = self.tokenizer.decode(seq, skip_special_tokens=True).strip()
                    if txt not in seen:
                        seen.add(txt)
                        cands.append(txt)
                results.append(cands)
        return results


def eval_article(
    predictor: BatchedPredictor,
    article_text: str,
    batch_size: int = 16,
    top_k: int = 5,
) -> dict[str, Any]:
    word_items: list[tuple[str, str]] = []
    word_targets: list[str] = []
    clause_items: list[tuple[str, str]] = []
    clause_targets: list[str] = []

    total_han_chars = 0
    max_clause_len = 0
    for m in HAN_RUN_RE.finditer(article_text):
        run = m.group(0)
        run_start = m.start()
        total_han_chars += len(run)
        max_clause_len = max(max_clause_len, len(run))
        run_syls = han_run_syllables(run)

        clause_ctx = article_text[:run_start]
        clause_items.append((clause_ctx, "".join(run_syls)))
        clause_targets.append(run)

        offset = 0
        for w in jieba.cut(run):
            w_end = offset + len(w)
            w_ctx = article_text[: run_start + offset]
            w_py = "".join(run_syls[offset:w_end])
            word_items.append((w_ctx, w_py))
            word_targets.append(w)
            offset = w_end

    # Mode 1: Word-Granularity Oracle Coverage
    t0 = time.perf_counter()
    word_preds = predictor.predict_batch(word_items, top_k=top_k, batch_size=batch_size, max_new_tokens=24)
    word_sec = time.perf_counter() - t0

    w_top1_chars = 0
    w_top5_chars = 0
    w_top1_queries = 0
    w_top5_queries = 0
    w_misses: list[dict[str, Any]] = []
    for (ctx, py), target, cands in zip(word_items, word_targets, word_preds):
        n_ch = len(target)
        top1 = cands[0] if cands else ""
        if top1 == target:
            w_top1_chars += n_ch
            w_top1_queries += 1
        elif len(w_misses) < 8:
            w_misses.append({"ctx_tail": ctx[-12:], "py": py, "target": target, "cands": cands[:3]})
        if target in cands[:top_k]:
            w_top5_chars += n_ch
            w_top5_queries += 1

    # Mode 2: Full-Clause One-Shot
    t1 = time.perf_counter()
    clause_max_tok = max(40, min(96, max_clause_len + 12))
    clause_preds = predictor.predict_batch(
        clause_items, top_k=top_k, batch_size=batch_size, max_new_tokens=clause_max_tok
    )
    clause_sec = time.perf_counter() - t1

    c_top1_edit = 0
    c_top5_edit = 0
    c_top1_exact = 0
    c_top5_exact = 0
    c_top1_exact_chars = 0
    c_misses: list[dict[str, Any]] = []
    for (ctx, py), target, cands in zip(clause_items, clause_targets, clause_preds):
        top1 = cands[0] if cands else ""
        d1 = levenshtein(top1, target)
        d5 = min(levenshtein(c, target) for c in cands[:top_k]) if cands else len(target)
        c_top1_edit += d1
        c_top5_edit += d5
        if top1 == target:
            c_top1_exact += 1
            c_top1_exact_chars += len(target)
        elif len(c_misses) < 5:
            c_misses.append({"ctx_tail": ctx[-12:], "target": target, "top1": top1})
        if target in cands[:top_k]:
            c_top5_exact += 1

    return {
        "han_chars": total_han_chars,
        "word_mode": {
            "num_words": len(word_items),
            "top1_char_cov_pct": round(100.0 * w_top1_chars / max(1, total_han_chars), 2),
            "top5_char_cov_pct": round(100.0 * w_top5_chars / max(1, total_han_chars), 2),
            "top1_query_acc_pct": round(100.0 * w_top1_queries / max(1, len(word_items)), 2),
            "top5_query_acc_pct": round(100.0 * w_top5_queries / max(1, len(word_items)), 2),
            "elapsed_sec": round(word_sec, 2),
            "sample_misses": w_misses,
        },
        "clause_mode": {
            "num_clauses": len(clause_items),
            "top1_char_acc_pct": round(100.0 * (1.0 - c_top1_edit / max(1, total_han_chars)), 2),
            "top5_char_acc_pct": round(100.0 * (1.0 - c_top5_edit / max(1, total_han_chars)), 2),
            "top1_clause_exact_pct": round(100.0 * c_top1_exact / max(1, len(clause_items)), 2),
            "top5_clause_exact_pct": round(100.0 * c_top5_exact / max(1, len(clause_items)), 2),
            "top1_exact_char_cov_pct": round(100.0 * c_top1_exact_chars / max(1, total_han_chars), 2),
            "elapsed_sec": round(clause_sec, 2),
            "sample_misses": c_misses,
        },
    }


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--model_dir", type=str, default="/content/work/preview_model")
    parser.add_argument("--articles_dir", type=str, default="/content/drive/MyDrive/pinyin_llm/lime_bench_articles")
    parser.add_argument("--out_json", type=str, default="/content/drive/MyDrive/pinyin_llm/lime_bench_preview.json")
    parser.add_argument("--batch_size", type=int, default=16)
    parser.add_argument("--top_k", type=int, default=5)
    parser.add_argument("--use_hybrid", action="store_true")
    args = parser.parse_args()

    # Warm up jieba once before timing
    jieba.initialize()
    predictor = BatchedPredictor(args.model_dir, use_hybrid=args.use_hybrid)

    summary: dict[str, Any] = {
        "model_dir": args.model_dir,
        "use_hybrid": predictor.use_hybrid,
        "articles": {},
    }
    state_path = os.path.join(args.model_dir, "trainer_state.json")
    if os.path.exists(state_path):
        with open(state_path, "r", encoding="utf-8") as f:
            st = json.load(f)
        summary["trainer_meta"] = {
            "global_step": st.get("global_step"),
            "phase": st.get("phase"),
            "phase2_step": st.get("phase2_step"),
            "best_val_loss": st.get("best_val_loss"),
        }

    for name in ARTICLES:
        path = os.path.join(args.articles_dir, name)
        with open(path, "r", encoding="utf-8") as f:
            text = f.read()
        res = eval_article(predictor, text, batch_size=args.batch_size, top_k=args.top_k)
        res["lime_published"] = LIME_PUBLISHED.get(name, {})
        summary["articles"][name] = res
        w = res["word_mode"]
        c = res["clause_mode"]
        lp = res["lime_published"]
        print(
            f"[{name}] chars={res['han_chars']} | "
            f"Word Top1={w['top1_char_cov_pct']}% (Top5={w['top5_char_cov_pct']}%) vs LIME {lp.get('lime_top1')}%/{lp.get('lime_top5')}% | "
            f"Clause 1-CER={c['top1_char_acc_pct']}% (Top5={c['top5_char_acc_pct']}%, Exact={c['top1_clause_exact_pct']}%)",
            flush=True,
        )

    os.makedirs(os.path.dirname(args.out_json), exist_ok=True)
    with open(args.out_json, "w", encoding="utf-8") as f:
        json.dump(summary, f, ensure_ascii=False, indent=2)
    print(f"[SAVED] {args.out_json}", flush=True)


if __name__ == "__main__":
    main()
