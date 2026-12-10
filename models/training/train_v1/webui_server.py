#!/usr/bin/env python3
"""WebUI server for Qwen3-0.6B Fine-Tuned Pinyin IME Verification.

Serves a self-contained dark-mode IME workbench + REST API over HTTP (127.0.0.1:8765)
backed by 05_infer.py's 4-stage hybrid PinyinPredictor and LexiconMatcher.
"""

from __future__ import annotations

import argparse
import gc
import importlib
import json
import os
import sys
import threading
import time
import traceback
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any

import torch

SCRIPTS_DIR = "/content/work/scripts"
if not os.path.isdir(SCRIPTS_DIR):
    SCRIPTS_DIR = "/content/drive/MyDrive/pinyin_llm/scripts"
sys.path.insert(0, SCRIPTS_DIR)

infer_mod = importlib.import_module("05_infer")
PinyinPredictor = infer_mod.PinyinPredictor
LexiconMatcher = infer_mod.LexiconMatcher
_parse_py_input = infer_mod._parse_py_input

from pinyin_utils import build_pinyin_token_ids, segment_pinyin

MODELS: dict[str, dict[str, str]] = {
    "v2_acg": {
        "label": "Phase 3 萌娘+专名最终版 (v2_acg)",
        "short": "v2_acg · Phase 3 最终版",
        "path": "/content/work/final_model_v2_acg",
    },
    "v1_base": {
        "label": "Phase 2 通用+社区基座 (v1_base)",
        "short": "v1_base · Phase 2 基座",
        "path": "/content/work/final_model",
    },
}

DEFAULT_LEXICON_PATH = "/content/work/lexicon/pinyin_lexicon.pkl"
MAX_BODY_BYTES = 16 * 1024
MAX_CTX_LEN = 300
MAX_PY_LEN = 80
MIN_TOP_K = 1
MAX_TOP_K = 12

BENCHMARK_CASES: list[dict[str, str]] = [
    {"category": "语境消歧", "ctx": "这个设计", "py": "fangan", "expected": "方案", "note": "同音高频词消歧 A"},
    {"category": "语境消歧", "ctx": "他这种态度让人非常", "py": "fangan", "expected": "反感", "note": "同音高频词消歧 B"},
    {"category": "语境消歧", "ctx": "暑假打算去", "py": "xian", "expected": "西安", "note": "地名 vs 常用字"},
    {"category": "语境消歧", "ctx": "你", "py": "xian", "expected": "先", "note": "语境单字消歧"},
    {"category": "多音字", "ctx": "我去", "py": "yinhang", "expected": "银行", "note": "行(hang/xing)"},
    {"category": "多音字", "ctx": "在马路上", "py": "xingzou", "expected": "行走", "note": "行(xing/hang)"},
    {"category": "多音字", "ctx": "孩子慢慢", "py": "zhangda", "expected": "长大", "note": "长(zhang/chang)"},
    {"category": "多音字", "ctx": "测量一下", "py": "changduan", "expected": "长短", "note": "长(chang/zhang)"},
    {"category": "ACG专名", "ctx": "芳文社", "py": "xiangfengzhinai", "expected": "香风智乃", "note": "萌娘人物专名"},
    {"category": "ACG专名", "ctx": "点兔", "py": "baodengxinai", "expected": "保登心爱", "note": "萌娘人物专名"},
    {"category": "专有名词", "ctx": "药品", "py": "tuomoxiting", "expected": "托莫西汀", "note": "医药专业名词"},
    {"category": "专有名词", "ctx": "变形", "py": "jingang", "expected": "金刚", "note": "专名拼写"},
    {"category": "专有名词", "ctx": "", "py": "quchixing", "expected": "曲尺形", "note": "THUOCL 生僻词"},
    {"category": "长句全拼", "ctx": "", "py": "jintiantianqizhenbucuo", "expected": "今天天气真不错", "note": "无上文长句"},
    {"category": "长句全拼", "ctx": "我们正在训练一个", "py": "rengongzhinengdamoxing", "expected": "人工智能大模型", "note": "技术长句"},
    {"category": "简拼混拼", "ctx": "", "py": "zgrmghg", "expected": "中华人民共和国", "note": "纯首字母简拼"},
    {"category": "简拼混拼", "ctx": "", "py": "bjdx", "expected": "北京大学", "note": "高频四字简拼"},
    {"category": "中英分隔", "ctx": "hair", "py": "hei", "expected": "黑", "note": "英文上文跨语言语境"},
]


class EngineManager:
    """Thread-safe holder around PinyinPredictor with shared LexiconMatcher."""

    def __init__(self, initial_model: str = "v2_acg", lexicon_path: str = DEFAULT_LEXICON_PATH) -> None:
        self.lock = threading.Lock()
        self.lexicon_path = lexicon_path
        self.active_model_key = initial_model
        self.warmup_ms = 0.0

        print(f"[webui] Loading initial model '{initial_model}' and lexicon '{lexicon_path}'...", flush=True)
        t0 = time.perf_counter()
        self.predictor = self._create_predictor(MODELS[initial_model]["path"], shared_lexicon=None)
        self.shared_lexicon: LexiconMatcher = self.predictor.lexicon
        load_sec = time.perf_counter() - t0
        print(f"[webui] Model & lexicon loaded in {load_sec:.2f}s (cuda={self.predictor.device}, dtype={self._dtype_name()})", flush=True)

        self.warmup_ms = self._warmup()
        print(f"[webui] Warmup complete in {self.warmup_ms:.1f} ms", flush=True)

    def _create_predictor(
        self, model_dir: str, shared_lexicon: LexiconMatcher | None
    ) -> PinyinPredictor:
        lex_arg = "__disabled__" if shared_lexicon is not None else self.lexicon_path
        pred = PinyinPredictor(
            model_dir=model_dir,
            use_hybrid=True,
            lexicon_path=lex_arg,
        )
        if shared_lexicon is not None:
            pred.lexicon = shared_lexicon
        # Ensure float16 fallback on GPUs lacking native bf16 (e.g., T4)
        if pred.device.type == "cuda" and not torch.cuda.is_bf16_supported():
            pred.model = pred.model.to(torch.float16)
        return pred

    def _dtype_name(self) -> str:
        try:
            return str(next(self.predictor.model.parameters()).dtype).replace("torch.", "")
        except Exception:
            return "unknown"

    def _warmup(self) -> float:
        t0 = time.perf_counter()
        self.predictor.predict("芳文社", "xiangfengzhinai", top_k=5)
        if torch.cuda.is_available():
            torch.cuda.synchronize()
        return round((time.perf_counter() - t0) * 1000.0, 2)

    def health(self) -> dict[str, Any]:
        with self.lock:
            gpu_name = torch.cuda.get_device_name(0) if torch.cuda.is_available() else "CPU"
            vram_used_mb = 0.0
            vram_total_mb = 0.0
            if torch.cuda.is_available():
                free_b, total_b = torch.cuda.mem_get_info(0)
                vram_total_mb = round(total_b / (1024 * 1024), 1)
                vram_used_mb = round((total_b - free_b) / (1024 * 1024), 1)

            available = []
            for k, v in MODELS.items():
                available.append({
                    "key": k,
                    "label": v["label"],
                    "short": v["short"],
                    "exists": os.path.isdir(v["path"]),
                })

            lex = self.shared_lexicon
            return {
                "ok": True,
                "active_model": self.active_model_key,
                "active_model_label": MODELS[self.active_model_key]["label"],
                "available_models": available,
                "gpu_name": gpu_name,
                "dtype": self._dtype_name(),
                "vram_used_mb": vram_used_mb,
                "vram_total_mb": vram_total_mb,
                "lexicon_loaded": bool(lex.lexicon_loaded),
                "lexicon_exact_keys": len(lex.exact_map),
                "lexicon_jianpin_keys": len(lex.jianpin_map),
                "lexicon_fuzzy_keys": len(lex.fuzzy_map),
                "warmup_ms": self.warmup_ms,
            }

    def switch_model(self, model_key: str) -> dict[str, Any]:
        if model_key not in MODELS:
            raise ValueError(f"Unknown model_key: {model_key}")
        model_dir = MODELS[model_key]["path"]
        if not os.path.isdir(model_dir):
            raise FileNotFoundError(f"Model directory not found: {model_dir}")

        t0 = time.perf_counter()
        with self.lock:
            if model_key != self.active_model_key:
                old_pred = self.predictor
                self.predictor = None  # type: ignore[assignment]
                if old_pred is not None:
                    del old_pred.model
                    del old_pred.tokenizer
                    del old_pred
                gc.collect()
                if torch.cuda.is_available():
                    torch.cuda.empty_cache()

                self.predictor = self._create_predictor(model_dir, shared_lexicon=self.shared_lexicon)
                self.active_model_key = model_key
                self.warmup_ms = self._warmup()

        switch_ms = round((time.perf_counter() - t0) * 1000.0, 1)
        info = self.health()
        info["switch_ms"] = switch_ms
        return info

    def _run_hybrid_detailed(
        self, ctx: str, py_raw: str, top_k: int, include_debug: bool
    ) -> dict[str, Any]:
        pred = self.predictor
        if not include_debug:
            pred.use_hybrid = True
            cands, segs, ms = pred.predict(ctx, py_raw, top_k=top_k)
            return {
                "candidates": cands,
                "segments": segs,
                "latency_ms": round(ms, 2),
            }

        # Detailed 4-stage trace matching 05_infer.py PinyinPredictor.predict exactly
        seg_tokens = segment_pinyin(py_raw, syllable_set=pred.syl_set)
        ctx_ids = pred.tokenizer.encode(ctx, add_special_tokens=False) if ctx else []
        py_ids = build_pinyin_token_ids(
            py_raw, pred.py_tok_to_id, pred.tokenizer, syllable_set=pred.syl_set
        )
        ctx_budget = max(0, 200 - len(py_ids))
        if len(ctx_ids) > ctx_budget:
            ctx_ids = ctx_ids[-ctx_budget:] if ctx_budget > 0 else []

        prompt_ids = [pred.ctx_id] + ctx_ids + [pred.py_id] + py_ids + [pred.out_id]
        inp = torch.tensor([prompt_ids], dtype=torch.long, device=pred.device)

        t0 = time.perf_counter()
        num_beams = max(8, top_k + 3)
        with torch.no_grad():
            out = pred.model.generate(
                input_ids=inp,
                max_new_tokens=40,
                num_beams=num_beams,
                num_return_sequences=num_beams,
                early_stopping=True,
                do_sample=False,
                pad_token_id=pred.pad_id,
                eos_token_id=pred.eos_id,
            )

        beam_cands: list[str] = []
        seen_beam: set[str] = set()
        for seq in out:
            toks = seq[len(prompt_ids):].tolist()
            if pred.eos_id in toks:
                toks = toks[: toks.index(pred.eos_id)]
            txt = pred.tokenizer.decode(toks, skip_special_tokens=True).strip()
            if txt and txt not in seen_beam:
                seen_beam.add(txt)
                beam_cands.append(txt)

        # Stage 2: Lexicon Recall
        lex_recalls = pred.lexicon.recall(py_raw, seg_tokens=seg_tokens, max_cands=20)
        lex_map: dict[str, tuple[float, float, int, str]] = {
            w: (b, fp, na, src) for w, b, fp, na, src in lex_recalls
        }
        py_clean, _, _ = _parse_py_input(py_raw)

        # Stage 3: Phonetic Consistency Filter
        pool_meta: dict[str, tuple[float, float, float, str, str]] = {}
        dropped_beam: list[str] = []
        for c in beam_cands:
            ok, n_abbr = pred.lexicon.match_pinyin_to_hanzi(c, py_raw)
            if ok:
                exact_b, _ = pred.lexicon.lookup_exact_boost(c, py_clean)
                lex_entry = lex_map.get(c)
                lex_b = lex_entry[0] if lex_entry else exact_b
                lex_fp = lex_entry[1] if lex_entry else 0.0
                lex_src = lex_entry[3] if lex_entry else ("exact" if exact_b > 0 else "neural")
                boost = max(exact_b, lex_b if lex_fp == 0.0 else 0.0)
                origin = "both" if lex_entry else "beam"
                pool_meta[c] = (boost, 0.0, 1.2 * n_abbr, origin, lex_src)
            elif c in lex_map:
                lex_b, lex_fp, lex_na, lex_src = lex_map[c]
                pool_meta[c] = (lex_b, lex_fp, 1.2 * lex_na, "both", lex_src)
            else:
                dropped_beam.append(c)

        for w, boost, fp, na, src in lex_recalls:
            if w not in pool_meta:
                pool_meta[w] = (boost, fp, 1.2 * na, "lexicon", src)

        if not pool_meta:
            ms = (time.perf_counter() - t0) * 1000.0
            return {
                "candidates": beam_cands[:top_k],
                "segments": seg_tokens,
                "latency_ms": round(ms, 2),
                "debug": {
                    "segments": seg_tokens,
                    "beam_candidates": beam_cands,
                    "dropped_beam_candidates": dropped_beam,
                    "lexicon_hits": [],
                    "scored_candidates": [],
                    "fallback_used": True,
                },
            }

        cand_list = list(pool_meta.keys())
        if len(cand_list) > 24:
            beam_keep = [c for c in beam_cands if c in pool_meta]
            lex_extra = [c for c in cand_list if c not in set(beam_keep)]
            lex_extra.sort(key=lambda w: pool_meta[w][0] - pool_meta[w][1] - pool_meta[w][2], reverse=True)
            cand_list = (beam_keep + lex_extra)[:24]

        # Stage 4: Single Batched Forward Rerank
        lm_scores = pred._score_candidates_batched(prompt_ids, cand_list)
        scored_rows: list[dict[str, Any]] = []
        for c, lm_lp in zip(cand_list, lm_scores):
            boost, fp, ap, origin, src = pool_meta[c]
            total_s = lm_lp + boost - fp - ap
            scored_rows.append({
                "word": c,
                "lm_score": round(lm_lp, 3),
                "boost": round(boost, 3),
                "fuzzy_penalty": round(fp, 3),
                "abbrev_penalty": round(ap, 3),
                "total_score": round(total_s, 3),
                "origin": origin,
                "source": src,
            })
        scored_rows.sort(key=lambda x: x["total_score"], reverse=True)

        ms = (time.perf_counter() - t0) * 1000.0
        lex_hits = [
            {
                "word": w,
                "boost": round(b, 2),
                "fuzzy_penalty": round(fp, 2),
                "n_abbrevs": na,
                "source": src,
            }
            for w, b, fp, na, src in lex_recalls[:15]
        ]

        return {
            "candidates": [r["word"] for r in scored_rows[:top_k]],
            "segments": seg_tokens,
            "latency_ms": round(ms, 2),
            "debug": {
                "segments": seg_tokens,
                "beam_candidates": beam_cands,
                "dropped_beam_candidates": dropped_beam,
                "lexicon_hits": lex_hits,
                "scored_candidates": scored_rows,
                "fallback_used": False,
            },
        }

    def _run_neural(self, ctx: str, py_raw: str, top_k: int) -> dict[str, Any]:
        pred = self.predictor
        prev = pred.use_hybrid
        pred.use_hybrid = False
        try:
            cands, segs, ms = pred.predict(ctx, py_raw, top_k=top_k)
        finally:
            pred.use_hybrid = prev
        return {
            "candidates": cands,
            "segments": segs,
            "latency_ms": round(ms, 2),
        }

    def predict(
        self,
        ctx: str,
        py_raw: str,
        top_k: int = 5,
        mode: str = "hybrid",
        include_debug: bool = False,
    ) -> dict[str, Any]:
        with self.lock:
            if mode == "hybrid":
                res = self._run_hybrid_detailed(ctx, py_raw, top_k, include_debug)
                return {
                    "ok": True,
                    "mode": "hybrid",
                    "active_model": self.active_model_key,
                    "ctx": ctx,
                    "py": py_raw,
                    **res,
                }
            if mode == "neural":
                res = self._run_neural(ctx, py_raw, top_k)
                return {
                    "ok": True,
                    "mode": "neural",
                    "active_model": self.active_model_key,
                    "ctx": ctx,
                    "py": py_raw,
                    **res,
                }
            if mode == "compare":
                hyb = self._run_hybrid_detailed(ctx, py_raw, top_k, include_debug)
                neu = self._run_neural(ctx, py_raw, top_k)
                rank_diffs: dict[str, Any] = {}
                neu_ranks = {w: i + 1 for i, w in enumerate(neu["candidates"])}
                for idx, w in enumerate(hyb["candidates"], 1):
                    nr = neu_ranks.get(w)
                    rank_diffs[w] = {
                        "hybrid_rank": idx,
                        "neural_rank": nr,
                        "delta": (nr - idx) if nr is not None else None,
                    }
                return {
                    "ok": True,
                    "mode": "compare",
                    "active_model": self.active_model_key,
                    "ctx": ctx,
                    "py": py_raw,
                    "segments": hyb["segments"],
                    "hybrid": hyb,
                    "neural": neu,
                    "rank_diffs": rank_diffs,
                }
            raise ValueError(f"Unsupported mode: {mode}")

    def batch_eval(self, mode: str = "hybrid") -> dict[str, Any]:
        if mode not in ("hybrid", "neural"):
            raise ValueError(f"Unsupported batch_eval mode: {mode}")

        results: list[dict[str, Any]] = []
        top1_hits = 0
        top5_hits = 0
        lat_sum = 0.0
        t_start = time.perf_counter()

        with self.lock:
            for item in BENCHMARK_CASES:
                if mode == "hybrid":
                    res = self._run_hybrid_detailed(item["ctx"], item["py"], top_k=5, include_debug=False)
                else:
                    res = self._run_neural(item["ctx"], item["py"], top_k=5)

                cands = res["candidates"]
                exp = item["expected"]
                if cands and cands[0] == exp:
                    hit = "Top-1"
                    top1_hits += 1
                    top5_hits += 1
                elif exp in cands[:5]:
                    hit = "Top-5"
                    top5_hits += 1
                else:
                    hit = "Miss"

                lat_sum += res["latency_ms"]
                results.append({
                    "category": item["category"],
                    "ctx": item["ctx"],
                    "py": item["py"],
                    "expected": exp,
                    "note": item["note"],
                    "top1": cands[0] if cands else "",
                    "candidates": cands,
                    "hit": hit,
                    "latency_ms": res["latency_ms"],
                })

        total = len(BENCHMARK_CASES)
        total_ms = round((time.perf_counter() - t_start) * 1000.0, 1)
        return {
            "ok": True,
            "mode": mode,
            "active_model": self.active_model_key,
            "summary": {
                "total": total,
                "top1_hits": top1_hits,
                "top1_rate": round(100.0 * top1_hits / total, 1),
                "top5_hits": top5_hits,
                "top5_rate": round(100.0 * top5_hits / total, 1),
                "avg_latency_ms": round(lat_sum / total, 1),
                "total_ms": total_ms,
            },
            "cases": results,
        }


HTML_PAGE = r"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1" />
<title>Qwen3-0.6B 拼音输入法验证台 · WebUI</title>
<style>
  :root {
    --bg: #0b0f17;
    --panel: #121824;
    --panel2: #182132;
    --border: #263248;
    --text: #e6edf7;
    --muted: #8b9bb4;
    --accent: #4f9cf9;
    --accent-soft: rgba(79, 156, 249, 0.14);
    --green: #34d399;
    --green-soft: rgba(52, 211, 153, 0.14);
    --amber: #fbbf24;
    --amber-soft: rgba(251, 191, 36, 0.14);
    --red: #f87171;
    --red-soft: rgba(248, 113, 113, 0.14);
    --purple: #a78bfa;
  }
  * { box-sizing: border-box; }
  body {
    margin: 0;
    padding: 20px 16px 56px;
    background: radial-gradient(circle at top right, #131d31 0%, var(--bg) 55%);
    color: var(--text);
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", "PingFang SC", "Noto Sans CJK SC", "Microsoft YaHei", sans-serif;
    line-height: 1.5;
  }
  .container { max-width: 1080px; margin: 0 auto; }
  .header {
    display: flex; flex-wrap: wrap; justify-content: space-between; align-items: center;
    gap: 14px; padding: 16px 20px; background: var(--panel);
    border: 1px solid var(--border); border-radius: 14px; margin-bottom: 16px;
    box-shadow: 0 8px 28px rgba(0,0,0,0.28);
  }
  .brand { display: flex; flex-direction: column; gap: 6px; }
  .title { font-size: 19px; font-weight: 700; display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
  .pill {
    display: inline-flex; align-items: center; gap: 5px; padding: 3px 10px; border-radius: 999px;
    font-size: 12px; font-weight: 500; border: 1px solid transparent;
  }
  .pill-blue { background: var(--accent-soft); color: var(--accent); border-color: rgba(79,156,249,0.28); }
  .pill-green { background: var(--green-soft); color: var(--green); border-color: rgba(52,211,153,0.28); }
  .pill-amber { background: var(--amber-soft); color: var(--amber); border-color: rgba(251,191,36,0.28); }
  .pill-red { background: var(--red-soft); color: var(--red); border-color: rgba(248,113,113,0.28); }
  .pill-purple { background: rgba(167,139,250,0.14); color: var(--purple); border-color: rgba(167,139,250,0.28); }
  .status-meta { display: flex; flex-wrap: wrap; gap: 8px; font-size: 12px; color: var(--muted); }
  .model-switch { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
  .seg-group {
    display: inline-flex; background: var(--bg); padding: 3px; border-radius: 10px;
    border: 1px solid var(--border); gap: 3px;
  }
  .seg-btn {
    border: none; background: transparent; color: var(--muted); padding: 6px 12px;
    border-radius: 7px; font-size: 12px; font-weight: 600; cursor: pointer; transition: 0.15s;
  }
  .seg-btn:hover { color: var(--text); }
  .seg-btn.active { background: var(--accent); color: #fff; }
  .seg-btn:disabled { opacity: 0.5; cursor: not-allowed; }

  .tabs { display: flex; gap: 8px; margin-bottom: 14px; flex-wrap: wrap; }
  .tab {
    padding: 10px 18px; border-radius: 10px; background: var(--panel);
    border: 1px solid var(--border); color: var(--muted); font-size: 14px; font-weight: 600;
    cursor: pointer; transition: 0.15s;
  }
  .tab:hover { color: var(--text); border-color: #3a4c6e; }
  .tab.active { background: var(--panel2); color: #fff; border-color: var(--accent); box-shadow: 0 0 0 1px rgba(79,156,249,0.25); }

  .card {
    background: var(--panel); border: 1px solid var(--border); border-radius: 14px;
    padding: 20px; box-shadow: 0 6px 24px rgba(0,0,0,0.22);
  }
  .card + .card { margin-top: 14px; }
  .hidden { display: none !important; }

  label { display: block; font-size: 12px; color: var(--muted); margin-bottom: 6px; font-weight: 600; letter-spacing: 0.02em; }
  textarea, input[type="text"], select {
    width: 100%; background: var(--bg); color: var(--text); border: 1px solid var(--border);
    border-radius: 10px; padding: 10px 12px; font-size: 15px; font-family: inherit; outline: none;
    transition: border-color 0.15s;
  }
  textarea:focus, input[type="text"]:focus, select:focus { border-color: var(--accent); }
  button.btn {
    cursor: pointer; border: 1px solid var(--border); background: var(--panel2);
    color: var(--text); border-radius: 9px; padding: 8px 14px; font-size: 13px; font-weight: 600;
    transition: 0.15s;
  }
  button.btn:hover { border-color: var(--accent); color: #fff; }
  button.btn-primary { background: #2563eb; border-color: #3b82f6; color: #fff; }
  button.btn-primary:hover { background: #3b82f6; }
  button.btn:disabled { opacity: 0.55; cursor: not-allowed; }

  /* Live IME Sandbox */
  .ime-toolbar {
    display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 10px;
    margin-bottom: 12px;
  }
  .ime-committed {
    min-height: 112px; resize: vertical; font-size: 18px; line-height: 1.7; padding: 14px;
    border-color: #2d3b55;
  }
  .ime-input-wrap {
    margin-top: 12px; background: var(--bg); border: 1px solid var(--border); border-radius: 12px;
    padding: 12px 14px; transition: border-color 0.15s;
  }
  .ime-input-wrap:focus-within { border-color: var(--accent); box-shadow: 0 0 0 2px rgba(79,156,249,0.16); }
  .ime-py-row { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
  .ime-py-input {
    flex: 1; min-width: 220px; border: none !important; background: transparent !important;
    padding: 4px 0 !important; font-size: 20px !important; font-family: ui-monospace, SFMono-Regular, Menlo, monospace !important;
    color: #93c5fd !important; letter-spacing: 0.04em;
  }
  .ime-segs { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 8px; min-height: 24px; align-items: center; }
  .syl-chip {
    font-family: ui-monospace, monospace; font-size: 12px; padding: 2px 8px; border-radius: 6px;
    background: var(--panel2); border: 1px solid var(--border); color: #cbd5e1;
  }
  .cand-bar {
    display: flex; flex-wrap: wrap; gap: 8px; margin-top: 12px; padding-top: 12px;
    border-top: 1px dashed var(--border); min-height: 48px; align-items: center;
  }
  .cand-item {
    display: inline-flex; align-items: center; gap: 7px; padding: 7px 13px; border-radius: 10px;
    background: var(--panel2); border: 1px solid var(--border); cursor: pointer;
    font-size: 16px; color: var(--text); transition: 0.12s; user-select: none;
  }
  .cand-item:hover { border-color: var(--accent); transform: translateY(-1px); }
  .cand-item.top1 { background: rgba(37, 99, 235, 0.2); border-color: var(--accent); color: #fff; font-weight: 600; }
  .cand-num {
    display: inline-flex; align-items: center; justify-content: center; width: 20px; height: 20px;
    border-radius: 6px; font-size: 12px; font-weight: 700; background: rgba(255,255,255,0.08); color: var(--muted);
  }
  .cand-item.top1 .cand-num { background: var(--accent); color: #fff; }
  .ime-hints {
    margin-top: 12px; font-size: 12px; color: var(--muted); display: flex; flex-wrap: wrap; gap: 12px;
  }
  kbd {
    background: var(--panel2); border: 1px solid var(--border); border-radius: 5px;
    padding: 1px 6px; font-size: 11px; color: var(--text); font-family: ui-monospace, monospace;
  }

  /* Tab 2 Compare Lab */
  .row { display: flex; gap: 12px; flex-wrap: wrap; align-items: flex-end; }
  .col { flex: 1; min-width: 190px; }
  .preset-group { margin-top: 14px; display: flex; flex-direction: column; gap: 8px; }
  .preset-row { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; }
  .preset-label { font-size: 12px; color: var(--muted); min-width: 88px; font-weight: 600; }
  .chip {
    font-size: 12px; padding: 5px 10px; border-radius: 999px; cursor: pointer;
    background: rgba(139,155,180,0.1); border: 1px solid var(--border); color: var(--text); transition: 0.12s;
  }
  .chip:hover { border-color: var(--accent); background: var(--accent-soft); }

  .compare-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(300px, 1fr)); gap: 14px; margin-top: 16px; }
  .res-card {
    background: var(--bg); border: 1px solid var(--border); border-radius: 12px; padding: 16px;
  }
  .res-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 10px; }
  .res-list { display: flex; flex-direction: column; gap: 7px; }
  .res-row {
    display: flex; justify-content: space-between; align-items: center; padding: 8px 11px;
    border-radius: 8px; background: var(--panel); border: 1px solid var(--border);
  }
  .res-row.rank1 { border-color: var(--accent); background: rgba(79,156,249,0.1); }
  .res-word { font-size: 16px; font-weight: 600; display: flex; align-items: center; gap: 8px; }

  details.diag {
    margin-top: 14px; background: var(--bg); border: 1px solid var(--border); border-radius: 12px; padding: 12px 16px;
  }
  details.diag summary { cursor: pointer; font-weight: 600; font-size: 14px; color: var(--accent); }
  table { width: 100%; border-collapse: collapse; font-size: 13px; margin-top: 10px; }
  th, td { text-align: left; padding: 8px 10px; border-bottom: 1px solid var(--border); }
  th { color: var(--muted); font-weight: 600; font-size: 12px; }
  .mono { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }

  /* Tab 3 Benchmark */
  .stats-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(180px, 1fr)); gap: 12px; margin: 14px 0; }
  .stat-box {
    background: var(--bg); border: 1px solid var(--border); border-radius: 10px; padding: 12px 14px;
  }
  .stat-val { font-size: 24px; font-weight: 700; margin-top: 2px; }
  .stat-lbl { font-size: 12px; color: var(--muted); }
  .table-wrap { overflow-x: auto; }
</style>
</head>
<body>
<div class="container">
  <div class="header">
    <div class="brand">
      <div class="title">
        <span>Qwen3-0.6B 拼音输入法验证台</span>
        <span id="hdrModelBadge" class="pill pill-blue">加载中...</span>
        <span id="hdrLexBadge" class="pill pill-green">词库检测中</span>
      </div>
      <div class="status-meta" id="hdrMeta">正在连接推理服务...</div>
    </div>
    <div class="model-switch">
      <span style="font-size:12px;color:var(--muted);font-weight:600;">模型切换</span>
      <div class="seg-group" id="modelSwitcher">
        <button class="seg-btn active" data-model="v2_acg" onclick="switchModel('v2_acg')">v2_acg (Phase 3 最终版)</button>
        <button class="seg-btn" data-model="v1_base" onclick="switchModel('v1_base')">v1_base (Phase 2 基座)</button>
      </div>
    </div>
  </div>

  <div class="tabs">
    <button class="tab active" data-tab="ime" onclick="switchTab('ime')">1. 沉浸式实时输入法</button>
    <button class="tab" data-tab="lab" onclick="switchTab('lab')">2. 单句精测 &amp; 同台对比</button>
    <button class="tab" data-tab="bench" onclick="switchTab('bench')">3. 一键回归验收 (18 题)</button>
  </div>

  <!-- TAB 1: LIVE IME SANDBOX -->
  <div id="tab-ime" class="card">
    <div class="ime-toolbar">
      <div style="display:flex;align-items:center;gap:10px;flex-wrap:wrap;">
        <span style="font-size:13px;font-weight:600;color:var(--muted);">推理引擎:</span>
        <div class="seg-group">
          <button id="imeModeHybrid" class="seg-btn active" onclick="setImeMode('hybrid')">四阶混合引擎</button>
          <button id="imeModeNeural" class="seg-btn" onclick="setImeMode('neural')">纯神经网络裸跑</button>
        </div>
        <span id="imeLatency" class="pill pill-blue">就绪</span>
      </div>
      <div style="display:flex;gap:8px;flex-wrap:wrap;">
        <button class="btn" onclick="setImeSampleCtx('芳文社')">上文: 芳文社</button>
        <button class="btn" onclick="setImeSampleCtx('他这种态度让人非常')">上文: 态度反感</button>
        <button class="btn" onclick="copyCommitted()">复制文本</button>
        <button class="btn" onclick="clearIme()">清空</button>
      </div>
    </div>

    <label for="imeCommitted">已上屏中文内容（自动作为下一句的 &lt;|ctx|&gt; 上下文，可直接编辑或删改）</label>
    <textarea id="imeCommitted" class="ime-committed" placeholder="在这里会显示你敲出来的汉字；也可以先在这里输入或粘贴一段前文语境..."></textarea>

    <div class="ime-input-wrap" onclick="document.getElementById('imePyInput').focus()">
      <div class="ime-py-row">
        <span style="font-size:12px;color:var(--muted);font-weight:700;">PY &gt;</span>
        <input id="imePyInput" class="ime-py-input" type="text" autocomplete="off" autocorrect="off" autocapitalize="off" spellcheck="false"
               placeholder="请切换至英文输入法，直接键入全拼 / 简拼 / 混拼（如 xiangfengzhinai）..." />
      </div>
      <div id="imeSegs" class="ime-segs"><span style="font-size:12px;color:var(--muted);">音节切分预览将显示在此处</span></div>
      <div id="imeCandBar" class="cand-bar">
        <span style="font-size:13px;color:var(--muted);">输入拼音后实时生成 Top-9 候选词...</span>
      </div>
    </div>

    <div class="ime-hints">
      <span><kbd>Space</kbd> / <kbd>Enter</kbd> 首选上屏</span>
      <span><kbd>1</kbd>–<kbd>9</kbd> 或点击候选选词上屏</span>
      <span><kbd>, . ? ! ; :</kbd> 首选 + 中文标点上屏</span>
      <span><kbd>Backspace</kbd> 删拼音（为空时删前字）</span>
      <span><kbd>Esc</kbd> 清空当前拼音串</span>
    </div>
  </div>

  <!-- TAB 2: SINGLE QUERY & COMPARE LAB -->
  <div id="tab-lab" class="card hidden">
    <div class="row">
      <div class="col" style="flex:1.4;">
        <label for="labCtx">上文语境 &lt;|ctx|&gt;（可选）</label>
        <input id="labCtx" type="text" value="芳文社" placeholder="例如：芳文社 / 这个设计 / 他这种态度让人非常" />
      </div>
      <div class="col" style="flex:1.4;">
        <label for="labPy">输入拼音 &lt;|py|&gt;</label>
        <input id="labPy" type="text" value="xiangfengzhinai" placeholder="例如：xiangfengzhinai / fangan / zgrmghg / xi'an" />
      </div>
      <div class="col" style="max-width:110px;min-width:95px;">
        <label for="labTopK">Top-K</label>
        <select id="labTopK">
          <option value="3">3</option>
          <option value="5" selected>5</option>
          <option value="8">8</option>
          <option value="10">10</option>
        </select>
      </div>
      <div class="col" style="max-width:210px;min-width:170px;">
        <label for="labMode">推理模式</label>
        <select id="labMode">
          <option value="compare" selected>同台对比 (Hybrid vs Pure)</option>
          <option value="hybrid">仅四阶混合引擎</option>
          <option value="neural">仅纯神经网络</option>
        </select>
      </div>
      <div>
        <button id="labRunBtn" class="btn btn-primary" onclick="runLabQuery()">立即预测</button>
      </div>
    </div>

    <div class="preset-group">
      <div class="preset-row">
        <span class="preset-label">语境消歧</span>
        <button class="chip" onclick="applyPreset('这个设计','fangan')">这个设计 + fangan</button>
        <button class="chip" onclick="applyPreset('他这种态度让人非常','fangan')">态度反感 + fangan</button>
        <button class="chip" onclick="applyPreset('暑假打算去','xian')">暑假打算去 + xian</button>
        <button class="chip" onclick="applyPreset('你','xian')">你 + xian</button>
        <button class="chip" onclick="applyPreset('我去','yinhang')">我去 + yinhang</button>
        <button class="chip" onclick="applyPreset('在马路上','xingzou')">在马路上 + xingzou</button>
        <button class="chip" onclick="applyPreset('孩子慢慢','zhangda')">孩子慢慢 + zhangda</button>
        <button class="chip" onclick="applyPreset('测量一下','changduan')">测量一下 + changduan</button>
      </div>
      <div class="preset-row">
        <span class="preset-label">ACG &amp; 专名</span>
        <button class="chip" onclick="applyPreset('芳文社','xiangfengzhinai')">芳文社 + xiangfengzhinai</button>
        <button class="chip" onclick="applyPreset('点兔','baodengxinai')">点兔 + baodengxinai</button>
        <button class="chip" onclick="applyPreset('药品','tuomoxiting')">药品 + tuomoxiting</button>
        <button class="chip" onclick="applyPreset('变形','jingang')">变形 + jingang</button>
        <button class="chip" onclick="applyPreset('','quchixing')">(空) + quchixing</button>
      </div>
      <div class="preset-row">
        <span class="preset-label">长句 / 简拼</span>
        <button class="chip" onclick="applyPreset('','jintiantianqizhenbucuo')">今天天气真不错</button>
        <button class="chip" onclick="applyPreset('我们正在训练一个','rengongzhinengdamoxing')">人工智能大模型</button>
        <button class="chip" onclick="applyPreset('','zgrmghg')">zgrmghg</button>
        <button class="chip" onclick="applyPreset('','bjdx')">bjdx</button>
        <button class="chip" onclick="applyPreset('','jttqzbc')">jttqzbc</button>
        <button class="chip" onclick="applyPreset('','rengongzn')">rengongzn</button>
        <button class="chip" onclick="applyPreset('',&quot;xi'an&quot;)">xi'an</button>
        <button class="chip" onclick="applyPreset('hair','hei')">hair + hei</button>
      </div>
    </div>

    <div id="labResultArea"></div>
  </div>

  <!-- TAB 3: BENCHMARK -->
  <div id="tab-bench" class="card hidden">
    <div style="display:flex;justify-content:space-between;align-items:center;flex-wrap:wrap;gap:12px;">
      <div>
        <div style="font-size:16px;font-weight:700;">18 题代表性难例回归验收</div>
        <div style="font-size:12px;color:var(--muted);margin-top:2px;">覆盖语境消歧、多音字、二次元萌娘专名、生僻专词、长句全拼、纯简拼与跨语言上文</div>
      </div>
      <div style="display:flex;gap:8px;flex-wrap:wrap;">
        <button id="benchHybBtn" class="btn btn-primary" onclick="runBatchEval('hybrid')">运行四阶混合验收</button>
        <button id="benchNeuBtn" class="btn" onclick="runBatchEval('neural')">运行纯神经对照验收</button>
      </div>
    </div>
    <div id="benchResultArea" style="margin-top:14px;color:var(--muted);font-size:13px;">点击上方按钮开始在线 GPU 实测。</div>
  </div>
</div>

<script>
const state = {
  imeMode: 'hybrid',
  imeCands: [],
  imeAbort: null,
  imeTimer: null,
  activeModel: 'v2_acg',
  switching: false,
};

const PUNCT_MAP = {',': '，', '.': '。', '?': '？', '!': '！', ';': '；', ':': '：'};

function esc(s) {
  return String(s ?? '').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
}

async function apiJson(url, body = null, signal = null) {
  const opts = body === null
    ? { method: 'GET', signal }
    : { method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body), signal };
  const resp = await fetch(url, opts);
  const data = await resp.json();
  if (!resp.ok || data.ok === false) {
    throw new Error(data.error || ('HTTP ' + resp.status));
  }
  return data;
}

function renderHealth(h) {
  state.activeModel = h.active_model;
  document.getElementById('hdrModelBadge').textContent = h.active_model_label || h.active_model;
  const lexBadge = document.getElementById('hdrLexBadge');
  if (h.lexicon_loaded) {
    lexBadge.className = 'pill pill-green';
    lexBadge.textContent = `词库已就绪 (${(h.lexicon_exact_keys / 10000).toFixed(1)}万全拼键)`;
  } else {
    lexBadge.className = 'pill pill-amber';
    lexBadge.textContent = '未加载外挂词库';
  }
  document.getElementById('hdrMeta').textContent =
    `GPU: ${h.gpu_name} · ${h.dtype} · 显存 ${h.vram_used_mb} / ${h.vram_total_mb} MiB · 热身 ${h.warmup_ms} ms`;

  document.querySelectorAll('#modelSwitcher .seg-btn').forEach(btn => {
    btn.classList.toggle('active', btn.dataset.model === h.active_model);
    btn.disabled = state.switching;
  });
}

async function loadHealth() {
  try {
    const h = await apiJson('/api/health');
    renderHealth(h);
  } catch (err) {
    document.getElementById('hdrMeta').textContent = '连接状态异常: ' + err.message;
  }
}

async function switchModel(modelKey) {
  if (state.switching || modelKey === state.activeModel) return;
  state.switching = true;
  document.querySelectorAll('#modelSwitcher .seg-btn').forEach(b => b.disabled = true);
  document.getElementById('hdrMeta').textContent = `正在切换至 ${modelKey}，释放显存并重新加载权重...`;
  try {
    const h = await apiJson('/api/switch_model', { model_key: modelKey });
    state.switching = false;
    renderHealth(h);
    if (document.getElementById('imePyInput').value.trim()) {
      triggerImePredict();
    }
  } catch (err) {
    state.switching = false;
    alert('模型切换失败: ' + err.message);
    await loadHealth();
  }
}

function switchTab(tab) {
  document.querySelectorAll('.tab').forEach(el => el.classList.toggle('active', el.dataset.tab === tab));
  ['ime', 'lab', 'bench'].forEach(t => {
    document.getElementById('tab-' + t).classList.toggle('hidden', t !== tab);
  });
  if (tab === 'ime') {
    document.getElementById('imePyInput').focus();
  }
}

/* ---------- TAB 1: LIVE IME SANDBOX ---------- */
function setImeMode(mode) {
  state.imeMode = mode;
  document.getElementById('imeModeHybrid').classList.toggle('active', mode === 'hybrid');
  document.getElementById('imeModeNeural').classList.toggle('active', mode === 'neural');
  triggerImePredict();
}

function setImeSampleCtx(txt) {
  const el = document.getElementById('imeCommitted');
  el.value = txt;
  document.getElementById('imePyInput').focus();
  triggerImePredict();
}

function copyCommitted() {
  const txt = document.getElementById('imeCommitted').value;
  if (!txt) return;
  navigator.clipboard?.writeText(txt);
}

function clearIme() {
  document.getElementById('imeCommitted').value = '';
  document.getElementById('imePyInput').value = '';
  state.imeCands = [];
  renderImeIdle();
  document.getElementById('imePyInput').focus();
}

function renderImeIdle() {
  document.getElementById('imeSegs').innerHTML = '<span style="font-size:12px;color:var(--muted);">音节切分预览将显示在此处</span>';
  document.getElementById('imeCandBar').innerHTML = '<span style="font-size:13px;color:var(--muted);">输入拼音后实时生成 Top-9 候选词...</span>';
  document.getElementById('imeLatency').textContent = '就绪';
}

function renderImeCandidates(segs, cands, ms) {
  state.imeCands = cands;
  const segEl = document.getElementById('imeSegs');
  segEl.innerHTML = segs.length
    ? segs.map(s => `<span class="syl-chip">${esc(s.replace(/^<py:(.*)>$/, '$1'))}</span>`).join('')
    : '<span style="font-size:12px;color:var(--muted);">无音节</span>';

  const bar = document.getElementById('imeCandBar');
  if (!cands.length) {
    bar.innerHTML = '<span style="font-size:13px;color:var(--muted);">暂无匹配候选</span>';
  } else {
    bar.innerHTML = cands.map((w, idx) =>
      `<button type="button" class="cand-item ${idx === 0 ? 'top1' : ''}" onclick="commitCandidate(${idx})">` +
      `<span class="cand-num">${idx + 1}</span><span>${esc(w)}</span></button>`
    ).join('');
  }
  document.getElementById('imeLatency').textContent = `${ms} ms`;
}

function commitCandidate(idx, suffix = '') {
  const pyEl = document.getElementById('imePyInput');
  const ctxEl = document.getElementById('imeCommitted');
  const word = state.imeCands[idx] || pyEl.value.trim();
  if (word) {
    ctxEl.value += word + suffix;
  } else if (suffix) {
    ctxEl.value += suffix;
  }
  pyEl.value = '';
  state.imeCands = [];
  renderImeIdle();
  pyEl.focus();
}

async function triggerImePredict() {
  clearTimeout(state.imeTimer);
  const py = document.getElementById('imePyInput').value.trim();
  if (!py) {
    if (state.imeAbort) state.imeAbort.abort();
    state.imeCands = [];
    renderImeIdle();
    return;
  }
  state.imeTimer = setTimeout(async () => {
    if (state.imeAbort) state.imeAbort.abort();
    state.imeAbort = new AbortController();
    const ctx = document.getElementById('imeCommitted').value.slice(-160);
    document.getElementById('imeLatency').textContent = '推理中...';
    try {
      const res = await apiJson('/api/predict', {
        ctx, py, top_k: 9, mode: state.imeMode, include_debug: false
      }, state.imeAbort.signal);
      renderImeCandidates(res.segments || [], res.candidates || [], res.latency_ms);
    } catch (err) {
      if (err.name !== 'AbortError') {
        document.getElementById('imeLatency').textContent = '错误: ' + err.message;
      }
    }
  }, 150);
}

const imePyInput = document.getElementById('imePyInput');
imePyInput.addEventListener('input', triggerImePredict);
imePyInput.addEventListener('keydown', (e) => {
  if (e.isComposing) return;
  const val = imePyInput.value;
  if (e.key === ' ' || e.key === 'Enter') {
    if (val.trim()) {
      e.preventDefault();
      commitCandidate(0);
    }
    return;
  }
  if (/^[1-9]$/.test(e.key) && state.imeCands.length > 0) {
    const idx = parseInt(e.key, 10) - 1;
    if (idx < state.imeCands.length) {
      e.preventDefault();
      commitCandidate(idx);
    }
    return;
  }
  if (PUNCT_MAP[e.key]) {
    e.preventDefault();
    commitCandidate(0, PUNCT_MAP[e.key]);
    return;
  }
  if (e.key === 'Escape') {
    e.preventDefault();
    imePyInput.value = '';
    state.imeCands = [];
    renderImeIdle();
    return;
  }
  if (e.key === 'Backspace' && val.length === 0) {
    const ctxEl = document.getElementById('imeCommitted');
    if (ctxEl.value.length > 0) {
      e.preventDefault();
      ctxEl.value = Array.from(ctxEl.value).slice(0, -1).join('');
    }
  }
});

/* ---------- TAB 2: SINGLE QUERY & COMPARE LAB ---------- */
function applyPreset(ctx, py) {
  document.getElementById('labCtx').value = ctx;
  document.getElementById('labPy').value = py;
  runLabQuery();
}

function renderCandColumn(title, badgeClass, data, rankDiffs = null) {
  const cands = data.candidates || [];
  const rows = cands.map((w, i) => {
    let diffTag = '';
    if (rankDiffs && rankDiffs[w]) {
      const d = rankDiffs[w].delta;
      if (d === null) diffTag = '<span class="pill pill-purple">词库新增召回</span>';
      else if (d > 0) diffTag = `<span class="pill pill-green">↑ +${d}</span>`;
      else if (d < 0) diffTag = `<span class="pill pill-amber">↓ ${d}</span>`;
      else diffTag = '<span class="pill" style="color:var(--muted);border-color:var(--border);">持平</span>';
    }
    return `<div class="res-row ${i === 0 ? 'rank1' : ''}">` +
      `<div class="res-word"><span class="cand-num">${i + 1}</span><span>${esc(w)}</span></div>` +
      `<div>${diffTag}</div></div>`;
  }).join('') || '<div style="color:var(--muted);font-size:13px;">无候选</div>';

  return `<div class="res-card">` +
    `<div class="res-head"><span class="pill ${badgeClass}">${esc(title)}</span>` +
    `<span class="mono" style="font-size:12px;color:var(--muted);">${data.latency_ms} ms</span></div>` +
    `<div class="res-list">${rows}</div></div>`;
}

function renderDebugPanel(debug) {
  if (!debug) return '';
  const segs = (debug.segments || []).map(s => `<span class="syl-chip">${esc(s)}</span>`).join(' ');
  const beamHtml = (debug.beam_candidates || []).map(w => `<span class="syl-chip">${esc(w)}</span>`).join(' ') || '无';
  const dropHtml = (debug.dropped_beam_candidates || []).map(w => `<span class="syl-chip" style="color:var(--red);">${esc(w)}</span>`).join(' ') || '无';
  const rows = (debug.scored_candidates || []).map((r, i) => `
    <tr>
      <td>${i + 1}</td>
      <td style="font-weight:600;color:#fff;">${esc(r.word)}</td>
      <td><span class="pill ${r.origin === 'lexicon' ? 'pill-purple' : (r.origin === 'both' ? 'pill-green' : 'pill-blue')}">${esc(r.origin)}</span></td>
      <td class="mono">${esc(r.source)}</td>
      <td class="mono">${r.lm_score}</td>
      <td class="mono" style="color:var(--green);">+${r.boost}</td>
      <td class="mono" style="color:var(--amber);">-${r.fuzzy_penalty} / -${r.abbrev_penalty}</td>
      <td class="mono" style="font-weight:700;color:#93c5fd;">${r.total_score}</td>
    </tr>`).join('');

  return `<details class="diag" open>
    <summary>四阶混合透明剖析（音节切分 / Beam 召回 / 同音过滤 / 批量打分重排）</summary>
    <div style="margin-top:10px;font-size:13px;display:flex;flex-direction:column;gap:8px;">
      <div><strong style="color:var(--muted);">1. 音节 Token:</strong> ${segs}</div>
      <div><strong style="color:var(--muted);">2. LLM Beam 原始召回:</strong> ${beamHtml}</div>
      <div><strong style="color:var(--muted);">3. 同音过滤拦截:</strong> ${dropHtml}</div>
    </div>
    <div class="table-wrap">
      <table>
        <thead><tr><th>#</th><th>候选词</th><th>来源通道</th><th>词库源</th><th>LM LogProb</th><th>动态提权</th><th>模糊/简拼罚分</th><th>总分</th></tr></thead>
        <tbody>${rows}</tbody>
      </table>
    </div>
  </details>`;
}

async function runLabQuery() {
  const ctx = document.getElementById('labCtx').value;
  const py = document.getElementById('labPy').value.trim();
  const topK = parseInt(document.getElementById('labTopK').value, 10);
  const mode = document.getElementById('labMode').value;
  if (!py) { alert('请输入拼音'); return; }

  const btn = document.getElementById('labRunBtn');
  const out = document.getElementById('labResultArea');
  btn.disabled = true;
  btn.textContent = '推理中...';
  try {
    const res = await apiJson('/api/predict', { ctx, py, top_k: topK, mode, include_debug: true });
    if (mode === 'compare') {
      out.innerHTML =
        `<div class="compare-grid">` +
        renderCandColumn('四阶混合引擎 (Hybrid)', 'pill-blue', res.hybrid, res.rank_diffs) +
        renderCandColumn('纯神经网络裸跑 (Pure Neural)', 'pill-amber', res.neural, null) +
        `</div>` + renderDebugPanel(res.hybrid.debug);
    } else if (mode === 'hybrid') {
      out.innerHTML = `<div class="compare-grid">${renderCandColumn('四阶混合引擎 (Hybrid)', 'pill-blue', res)}</div>` +
        renderDebugPanel(res.debug);
    } else {
      out.innerHTML = `<div class="compare-grid">${renderCandColumn('纯神经网络裸跑 (Pure Neural)', 'pill-amber', res)}</div>`;
    }
  } catch (err) {
    out.innerHTML = `<div style="margin-top:14px;color:var(--red);">预测失败: ${esc(err.message)}</div>`;
  } finally {
    btn.disabled = false;
    btn.textContent = '立即预测';
  }
}

document.getElementById('labPy').addEventListener('keydown', e => { if (e.key === 'Enter') runLabQuery(); });
document.getElementById('labCtx').addEventListener('keydown', e => { if (e.key === 'Enter') runLabQuery(); });

/* ---------- TAB 3: BATCH BENCHMARK ---------- */
async function runBatchEval(mode) {
  const b1 = document.getElementById('benchHybBtn');
  const b2 = document.getElementById('benchNeuBtn');
  const out = document.getElementById('benchResultArea');
  b1.disabled = true;
  b2.disabled = true;
  out.innerHTML = `<div style="padding:12px 0;color:var(--accent);">正在 GPU 上执行 18 题 (${mode}) 实时评测，请稍候...</div>`;
  try {
    const res = await apiJson('/api/batch_eval', { mode });
    const s = res.summary;
    const rows = res.cases.map((c, idx) => {
      const badge = c.hit === 'Top-1' ? 'pill-green' : (c.hit === 'Top-5' ? 'pill-amber' : 'pill-red');
      return `<tr>
        <td>${idx + 1}</td>
        <td><span class="pill pill-blue">${esc(c.category)}</span></td>
        <td>${esc(c.ctx || '（空）')}</td>
        <td class="mono">${esc(c.py)}</td>
        <td style="font-weight:700;">${esc(c.expected)}</td>
        <td style="font-weight:700;color:#fff;">${esc(c.top1)}</td>
        <td>${esc(c.candidates.join(' / '))}</td>
        <td><span class="pill ${badge}">${esc(c.hit)}</span></td>
        <td class="mono">${c.latency_ms} ms</td>
      </tr>`;
    }).join('');

    out.innerHTML = `
      <div class="stats-grid">
        <div class="stat-box"><div class="stat-lbl">模型 &amp; 模式</div><div class="stat-val" style="font-size:17px;">${esc(res.active_model)} / ${esc(res.mode)}</div></div>
        <div class="stat-box"><div class="stat-lbl">Top-1 首选命中率</div><div class="stat-val" style="color:var(--green);">${s.top1_rate}% (${s.top1_hits}/${s.total})</div></div>
        <div class="stat-box"><div class="stat-lbl">Top-5 候选覆盖率</div><div class="stat-val" style="color:var(--accent);">${s.top5_rate}% (${s.top5_hits}/${s.total})</div></div>
        <div class="stat-box"><div class="stat-lbl">平均单句延迟</div><div class="stat-val">${s.avg_latency_ms} ms</div></div>
      </div>
      <div class="table-wrap">
        <table>
          <thead><tr><th>#</th><th>类别</th><th>上文</th><th>拼音</th><th>期望</th><th>Top-1</th><th>Top-5 候选</th><th>命中</th><th>耗时</th></tr></thead>
          <tbody>${rows}</tbody>
        </table>
      </div>`;
  } catch (err) {
    out.innerHTML = `<div style="color:var(--red);">评测失败: ${esc(err.message)}</div>`;
  } finally {
    b1.disabled = false;
    b2.disabled = false;
  }
}

loadHealth();
</script>
</body>
</html>
"""


def make_handler(manager: EngineManager):
    class WebUIHandler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt: str, *args: Any) -> None:
            ts = time.strftime("%H:%M:%S")
            print(f"[{ts}] {self.address_string()} - {fmt % args}", flush=True)

        def _send_bytes(self, status: int, content_type: str, body: bytes) -> None:
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)

        def _send_json(self, status: int, payload: dict[str, Any]) -> None:
            raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self._send_bytes(status, "application/json; charset=utf-8", raw)

        def _read_json_body(self) -> dict[str, Any]:
            raw_len = self.headers.get("Content-Length")
            if raw_len is None:
                raise ValueError("Missing Content-Length header")
            length = int(raw_len)
            if length <= 0 or length > MAX_BODY_BYTES:
                raise ValueError(f"Request body size {length} out of allowed bounds (1..{MAX_BODY_BYTES})")
            raw = self.rfile.read(length)
            data = json.loads(raw.decode("utf-8"))
            if not isinstance(data, dict):
                raise ValueError("JSON payload must be an object")
            return data

        def do_GET(self) -> None:
            path = self.path.split("?", 1)[0]
            if path == "/":
                self._send_bytes(HTTPStatus.OK, "text/html; charset=utf-8", HTML_PAGE.encode("utf-8"))
                return
            if path == "/api/health":
                try:
                    self._send_json(HTTPStatus.OK, manager.health())
                except Exception as exc:
                    self._send_json(HTTPStatus.INTERNAL_SERVER_ERROR, {"ok": False, "error": str(exc)})
                return
            self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Not found"})

        def do_POST(self) -> None:
            path = self.path.split("?", 1)[0]
            try:
                body = self._read_json_body()
            except Exception as exc:
                self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": f"Invalid request: {exc}"})
                return

            try:
                if path == "/api/predict":
                    ctx = body.get("ctx", "")
                    py_raw = body.get("py", "")
                    top_k = body.get("top_k", 5)
                    mode = body.get("mode", "hybrid")
                    include_debug = bool(body.get("include_debug", False))

                    if not isinstance(ctx, str) or len(ctx) > MAX_CTX_LEN:
                        raise ValueError(f"ctx must be a string with length <= {MAX_CTX_LEN}")
                    if not isinstance(py_raw, str) or not py_raw.strip() or len(py_raw) > MAX_PY_LEN:
                        raise ValueError(f"py must be a non-empty string with length <= {MAX_PY_LEN}")
                    if isinstance(top_k, bool) or not isinstance(top_k, int) or not (MIN_TOP_K <= top_k <= MAX_TOP_K):
                        raise ValueError(f"top_k must be an integer in [{MIN_TOP_K}, {MAX_TOP_K}]")
                    if mode not in ("hybrid", "neural", "compare"):
                        raise ValueError("mode must be 'hybrid', 'neural', or 'compare'")

                    res = manager.predict(
                        ctx=ctx,
                        py_raw=py_raw.strip(),
                        top_k=top_k,
                        mode=mode,
                        include_debug=include_debug,
                    )
                    self._send_json(HTTPStatus.OK, res)
                    return

                if path == "/api/switch_model":
                    model_key = body.get("model_key", "")
                    if not isinstance(model_key, str) or model_key not in MODELS:
                        raise ValueError(f"model_key must be one of {list(MODELS.keys())}")
                    res = manager.switch_model(model_key)
                    self._send_json(HTTPStatus.OK, res)
                    return

                if path == "/api/batch_eval":
                    mode = body.get("mode", "hybrid")
                    if mode not in ("hybrid", "neural"):
                        raise ValueError("mode must be 'hybrid' or 'neural'")
                    res = manager.batch_eval(mode=mode)
                    self._send_json(HTTPStatus.OK, res)
                    return

                self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Not found"})
            except ValueError as exc:
                self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": str(exc)})
            except Exception as exc:
                traceback.print_exc()
                self._send_json(HTTPStatus.INTERNAL_SERVER_ERROR, {"ok": False, "error": str(exc)})

    return WebUIHandler


def main() -> None:
    parser = argparse.ArgumentParser(description="Qwen3-0.6B Pinyin IME WebUI Server")
    parser.add_argument("--host", type=str, default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--model", type=str, default="v2_acg", choices=list(MODELS.keys()))
    parser.add_argument("--lexicon_path", type=str, default=DEFAULT_LEXICON_PATH)
    args = parser.parse_args()

    manager = EngineManager(initial_model=args.model, lexicon_path=args.lexicon_path)
    server = ThreadingHTTPServer((args.host, args.port), make_handler(manager))
    print(f"[webui] Listening on http://{args.host}:{args.port}", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
