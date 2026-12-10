#!/usr/bin/env python3
"""Full Evaluation (v3 + v4 slices + per-scheme breakdown) + CUDA `llama-imatrix` GGUF Quantization for v4.

Also supports `--eval_only_out <path>` to evaluate an existing HF model (e.g., v3 baseline checkpoint)
without running GGUF quantization, enabling exact apples-to-apples v3 vs v4 comparison across all slices.
"""

from __future__ import annotations

import argparse
from collections import defaultdict
import hashlib
import json
import os
from pathlib import Path
import random
import shutil
import subprocess
import sys
import time
from typing import Any

import torch
from transformers import AutoModelForCausalLM, AutoTokenizer

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
V3_DIR = os.path.abspath(os.path.join(SCRIPT_DIR, "..", "train_v3"))
for p in (SCRIPT_DIR, V3_DIR):
    if p not in sys.path:
        sys.path.insert(0, p)

from pinyin_v3_utils import (
    CTX_TOKEN,
    EOS_TOKEN,
    OUT_TOKEN,
    PY_TOKEN,
    SCHEMES_4,
    SCHEME_TOKENS,
    build_pinyin_token_ids,
    get_pinyin_vocab,
    load_pinyin_dicts,
    segment_chiboard_keys,
    segment_pinyin,
    simulate_chiboard_input,
    simulate_scheme_input,
    text_to_pinyin_items,
)


def edit_distance(a: str, b: str) -> int:
    if a == b:
        return 0
    if not a:
        return len(b)
    if not b:
        return len(a)
    prev = list(range(len(b) + 1))
    for i, ca in enumerate(a, 1):
        curr = [i]
        for j, cb in enumerate(b, 1):
            cost = 0 if ca == cb else 1
            curr.append(min(curr[-1] + 1, prev[j] + 1, prev[j - 1] + cost))
        prev = curr
    return prev[-1]


def sha256_file(p: Path) -> str:
    h = hashlib.sha256()
    with open(p, "rb") as f:
        while True:
            b = f.read(8 * 1024 * 1024)
            if not b:
                break
            h.update(b)
    return h.hexdigest()


@torch.no_grad()
def run_full_benchmark(
    model_dir: str,
    eval_dir: str,
    track: str,
    variant_id: str,
    per_slice: int = 240,
) -> dict[str, Any]:
    load_pinyin_dicts()
    syl_set, _, _ = get_pinyin_vocab()
    with open(os.path.join(model_dir, "init_meta.json"), "r", encoding="utf-8") as f:
        meta = json.load(f)
    sp = meta["special_token_ids"]
    ctx_id = sp["ctx"]
    py_id = sp["py"]
    out_id = sp["out"]
    eos_id = sp["eos"]
    py_tok_to_id = meta["py_token_to_id"]

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    use_bf16 = device.type == "cuda" and torch.cuda.get_device_capability(device)[0] >= 8
    load_dtype = torch.bfloat16 if use_bf16 else torch.float32
    amp_dtype = torch.bfloat16 if use_bf16 else torch.float16
    tokenizer = AutoTokenizer.from_pretrained(model_dir)
    tokenizer.padding_side = "left"
    pad_id = tokenizer.pad_token_id if tokenizer.pad_token_id is not None else eos_id
    model = AutoModelForCausalLM.from_pretrained(
        model_dir, dtype=load_dtype, attn_implementation="sdpa"
    ).to(device)
    model.eval()

    if track == "chiboard":
        slice_specs = [
            ("tg_clean", "val_tg_chiboard_clean.jsonl"),
            ("tg_5pct", "val_tg_chiboard_5pct.jsonl"),
            ("tg_20pct", "val_tg_chiboard_20pct.jsonl"),
            ("overall_clean", "val_overall_chiboard_clean.jsonl"),
            ("overall_5pct", "val_overall_chiboard_5pct.jsonl"),
            ("overall_20pct", "val_overall_chiboard_20pct.jsonl"),
            ("streaming_5pct", "val_chiboard_streaming_5pct.jsonl"),
            ("streaming_20pct", "val_chiboard_streaming_20pct.jsonl"),
            ("domain_clean", "val_domain_chiboard_clean.jsonl"),
            ("domain_5pct", "val_domain_chiboard_5pct.jsonl"),
            ("domain_20pct", "val_domain_chiboard_20pct.jsonl"),
            ("m1_live_tech_clean", "val_m1_live_tech_chiboard_clean.jsonl"),
            ("m1_live_tech_5pct", "val_m1_live_tech_chiboard_5pct.jsonl"),
            ("m1_live_tech_20pct", "val_m1_live_tech_chiboard_20pct.jsonl"),
            ("m1_bili_dm_clean", "val_m1_bili_danmaku_chiboard_clean.jsonl"),
            ("m1_bili_dm_5pct", "val_m1_bili_danmaku_chiboard_5pct.jsonl"),
            ("m1_bili_dm_20pct", "val_m1_bili_danmaku_chiboard_20pct.jsonl"),
            ("m1_medical_clean", "val_m1_medical_dialog_chiboard_clean.jsonl"),
            ("m1_medical_5pct", "val_m1_medical_dialog_chiboard_5pct.jsonl"),
            ("m1_medical_20pct", "val_m1_medical_dialog_chiboard_20pct.jsonl"),
            ("m1_legal_news_clean", "val_m1_legal_news_chiboard_clean.jsonl"),
            ("m1_legal_news_5pct", "val_m1_legal_news_chiboard_5pct.jsonl"),
            ("m1_legal_news_20pct", "val_m1_legal_news_chiboard_20pct.jsonl"),
            ("m1_novel_lit_clean", "val_m1_novel_lit_chiboard_clean.jsonl"),
            ("m1_novel_lit_5pct", "val_m1_novel_lit_chiboard_5pct.jsonl"),
            ("m1_novel_lit_20pct", "val_m1_novel_lit_chiboard_20pct.jsonl"),
            ("m1_spoken_sub_clean", "val_m1_spoken_sub_chiboard_clean.jsonl"),
            ("m1_spoken_sub_5pct", "val_m1_spoken_sub_chiboard_5pct.jsonl"),
            ("m1_spoken_sub_20pct", "val_m1_spoken_sub_chiboard_20pct.jsonl"),
            ("m1_zhihu_baike_clean", "val_m1_zhihu_baike_chiboard_clean.jsonl"),
            ("m1_zhihu_baike_5pct", "val_m1_zhihu_baike_chiboard_5pct.jsonl"),
            ("m1_zhihu_baike_20pct", "val_m1_zhihu_baike_chiboard_20pct.jsonl"),
            ("m1_industry_clean", "val_m1_industry_stem_chiboard_clean.jsonl"),
            ("m1_industry_5pct", "val_m1_industry_stem_chiboard_5pct.jsonl"),
            ("m1_industry_20pct", "val_m1_industry_stem_chiboard_20pct.jsonl"),
            ("m1_wikipedia_zh_clean", "val_m1_wikipedia_zh_chiboard_clean.jsonl"),
            ("m1_wikipedia_zh_5pct", "val_m1_wikipedia_zh_chiboard_5pct.jsonl"),
            ("m1_wikipedia_zh_20pct", "val_m1_wikipedia_zh_chiboard_20pct.jsonl"),
            ("m1_galgame_clean", "val_m1_galgame_chiboard_clean.jsonl"),
            ("m1_galgame_5pct", "val_m1_galgame_chiboard_5pct.jsonl"),
            ("m1_galgame_20pct", "val_m1_galgame_chiboard_20pct.jsonl"),
            ("m1_search_query_clean", "val_m1_search_query_chiboard_clean.jsonl"),
            ("m1_search_query_5pct", "val_m1_search_query_chiboard_5pct.jsonl"),
            ("m1_search_query_20pct", "val_m1_search_query_chiboard_20pct.jsonl"),
            ("m1_lccc_woz_clean", "val_m1_lccc_woz_chiboard_clean.jsonl"),
            ("m1_lccc_woz_5pct", "val_m1_lccc_woz_chiboard_5pct.jsonl"),
            ("m1_lccc_woz_20pct", "val_m1_lccc_woz_chiboard_20pct.jsonl"),
            ("m1_mega_lexicon_clean", "val_m1_mega_lexicon_chiboard_clean.jsonl"),
            ("m1_mega_lexicon_5pct", "val_m1_mega_lexicon_chiboard_5pct.jsonl"),
            ("m1_mega_lexicon_20pct", "val_m1_mega_lexicon_chiboard_20pct.jsonl"),
        ]
        max_new = 56
        mode = "chiboard"
    else:
        slice_specs = [
            ("tg_clean", "val_tg_4scheme_clean.jsonl"),
            ("tg_5pct", "val_tg_4scheme_5pct.jsonl"),
            ("tg_20pct", "val_tg_4scheme_20pct.jsonl"),
            ("overall_clean", "val_overall_4scheme_clean.jsonl"),
            ("overall_5pct", "val_overall_4scheme_5pct.jsonl"),
            ("overall_20pct", "val_overall_4scheme_20pct.jsonl"),
            ("domain_clean", "val_domain_4scheme_clean.jsonl"),
            ("domain_5pct", "val_domain_4scheme_5pct.jsonl"),
            ("domain_20pct", "val_domain_4scheme_20pct.jsonl"),
            ("m1_live_tech_clean", "val_m1_live_tech_4scheme_clean.jsonl"),
            ("m1_live_tech_5pct", "val_m1_live_tech_4scheme_5pct.jsonl"),
            ("m1_live_tech_20pct", "val_m1_live_tech_4scheme_20pct.jsonl"),
            ("m1_bili_dm_clean", "val_m1_bili_danmaku_4scheme_clean.jsonl"),
            ("m1_bili_dm_5pct", "val_m1_bili_danmaku_4scheme_5pct.jsonl"),
            ("m1_bili_dm_20pct", "val_m1_bili_danmaku_4scheme_20pct.jsonl"),
            ("m1_medical_clean", "val_m1_medical_dialog_4scheme_clean.jsonl"),
            ("m1_medical_5pct", "val_m1_medical_dialog_4scheme_5pct.jsonl"),
            ("m1_medical_20pct", "val_m1_medical_dialog_4scheme_20pct.jsonl"),
            ("m1_legal_news_clean", "val_m1_legal_news_4scheme_clean.jsonl"),
            ("m1_legal_news_5pct", "val_m1_legal_news_4scheme_5pct.jsonl"),
            ("m1_legal_news_20pct", "val_m1_legal_news_4scheme_20pct.jsonl"),
            ("m1_novel_lit_clean", "val_m1_novel_lit_4scheme_clean.jsonl"),
            ("m1_novel_lit_5pct", "val_m1_novel_lit_4scheme_5pct.jsonl"),
            ("m1_novel_lit_20pct", "val_m1_novel_lit_4scheme_20pct.jsonl"),
            ("m1_spoken_sub_clean", "val_m1_spoken_sub_4scheme_clean.jsonl"),
            ("m1_spoken_sub_5pct", "val_m1_spoken_sub_4scheme_5pct.jsonl"),
            ("m1_spoken_sub_20pct", "val_m1_spoken_sub_4scheme_20pct.jsonl"),
            ("m1_zhihu_baike_clean", "val_m1_zhihu_baike_4scheme_clean.jsonl"),
            ("m1_zhihu_baike_5pct", "val_m1_zhihu_baike_4scheme_5pct.jsonl"),
            ("m1_zhihu_baike_20pct", "val_m1_zhihu_baike_4scheme_20pct.jsonl"),
            ("m1_industry_clean", "val_m1_industry_stem_4scheme_clean.jsonl"),
            ("m1_industry_5pct", "val_m1_industry_stem_4scheme_5pct.jsonl"),
            ("m1_industry_20pct", "val_m1_industry_stem_4scheme_20pct.jsonl"),
            ("m1_wikipedia_zh_clean", "val_m1_wikipedia_zh_4scheme_clean.jsonl"),
            ("m1_wikipedia_zh_5pct", "val_m1_wikipedia_zh_4scheme_5pct.jsonl"),
            ("m1_wikipedia_zh_20pct", "val_m1_wikipedia_zh_4scheme_20pct.jsonl"),
            ("m1_galgame_clean", "val_m1_galgame_4scheme_clean.jsonl"),
            ("m1_galgame_5pct", "val_m1_galgame_4scheme_5pct.jsonl"),
            ("m1_galgame_20pct", "val_m1_galgame_4scheme_20pct.jsonl"),
            ("m1_search_query_clean", "val_m1_search_query_4scheme_clean.jsonl"),
            ("m1_search_query_5pct", "val_m1_search_query_4scheme_5pct.jsonl"),
            ("m1_search_query_20pct", "val_m1_search_query_4scheme_20pct.jsonl"),
            ("m1_lccc_woz_clean", "val_m1_lccc_woz_4scheme_clean.jsonl"),
            ("m1_lccc_woz_5pct", "val_m1_lccc_woz_4scheme_5pct.jsonl"),
            ("m1_lccc_woz_20pct", "val_m1_lccc_woz_4scheme_20pct.jsonl"),
            ("m1_mega_lexicon_clean", "val_m1_mega_lexicon_4scheme_clean.jsonl"),
            ("m1_mega_lexicon_5pct", "val_m1_mega_lexicon_4scheme_5pct.jsonl"),
            ("m1_mega_lexicon_20pct", "val_m1_mega_lexicon_4scheme_20pct.jsonl"),
        ]
        max_new = 36
        mode = "4scheme"

    results: dict[str, Any] = {"variant_id": variant_id, "track": track, "slices": {}, "scheme_summary": {}, "qualitative": []}
    scheme_agg: dict[str, dict[str, int]] = defaultdict(lambda: {"n": 0, "exact": 0, "ed": 0, "chars": 0})

    for sname, fname in slice_specs:
        fpath = os.path.join(eval_dir, fname)
        if not os.path.isfile(fpath):
            continue
        with open(fpath, "r", encoding="utf-8") as f:
            rows = [json.loads(ln) for ln in f if ln.strip()][:per_slice]
        if not rows:
            continue

        prompts = []
        targets = []
        row_schemes = []
        for r in rows:
            sc = r.get("scheme", "chiboard" if track == "chiboard" else "quanpin")
            sc_id = sp.get(f"scheme_{sc}", sp["scheme_quanpin"])
            ctx_s = r.get("ctx", "")[-140:]
            ctx_ids = tokenizer.encode(ctx_s, add_special_tokens=False) if ctx_s else []
            py_ids = build_pinyin_token_ids(r["py_raw"], py_tok_to_id, tokenizer, syllable_set=syl_set, mode=mode)
            if not py_ids:
                continue
            if len(ctx_ids) > 128:
                ctx_ids = ctx_ids[-128:]
            prompts.append([ctx_id] + ctx_ids + [sc_id, py_id] + py_ids + [out_id])
            targets.append(r["out"].strip())
            row_schemes.append(sc)

        exact = 0
        ed_sum = 0
        char_total = 0
        per_sc_local: dict[str, dict[str, int]] = defaultdict(lambda: {"n": 0, "exact": 0})
        for i in range(0, len(prompts), 32):
            sub_p = prompts[i : i + 32]
            sub_t = targets[i : i + 32]
            sub_sc = row_schemes[i : i + 32]
            max_p = max(len(p) for p in sub_p)
            inp = torch.full((len(sub_p), max_p), pad_id, dtype=torch.long, device=device)
            mask = torch.zeros((len(sub_p), max_p), dtype=torch.long, device=device)
            for j, p in enumerate(sub_p):
                inp[j, max_p - len(p) :] = torch.tensor(p, dtype=torch.long, device=device)
                mask[j, max_p - len(p) :] = 1
            with torch.amp.autocast("cuda", dtype=amp_dtype, enabled=(device.type == "cuda")):
                out_gen = model.generate(
                    input_ids=inp,
                    attention_mask=mask,
                    max_new_tokens=max_new,
                    do_sample=False,
                    pad_token_id=pad_id,
                    eos_token_id=eos_id,
                )
            for j, tgt in enumerate(sub_t):
                pred_ids = out_gen[j, max_p:].tolist()
                if eos_id in pred_ids:
                    pred_ids = pred_ids[: pred_ids.index(eos_id)]
                pred = tokenizer.decode(pred_ids, skip_special_tokens=True).strip()
                is_ex = 1 if pred == tgt else 0
                ed = edit_distance(pred, tgt)
                c_len = max(1, len(tgt))
                exact += is_ex
                ed_sum += ed
                char_total += c_len
                sc = sub_sc[j]
                per_sc_local[sc]["n"] += 1
                per_sc_local[sc]["exact"] += is_ex
                if sname.endswith("_5pct") or sname.endswith("_clean") or sname.endswith("_20pct"):
                    scheme_agg[sc]["n"] += 1
                    scheme_agg[sc]["exact"] += is_ex
                    scheme_agg[sc]["ed"] += ed
                    scheme_agg[sc]["chars"] += c_len

        top1 = round(100.0 * exact / max(1, len(targets)), 2)
        char_acc = round(100.0 * max(0.0, 1.0 - ed_sum / max(1, char_total)), 2)
        sc_top1 = {sc: round(100.0 * v["exact"] / max(1, v["n"]), 2) for sc, v in sorted(per_sc_local.items())}
        results["slices"][sname] = {
            "n": len(targets),
            "exact_top1_pct": top1,
            "char_acc_pct": char_acc,
            "by_scheme_top1_pct": sc_top1,
        }
        print(f"  [BENCH:{variant_id}] {sname:<22} n={len(targets):3d} | Top1={top1:6.2f}% | CharAcc={char_acc:6.2f}%", flush=True)

    for sc, v in sorted(scheme_agg.items()):
        results["scheme_summary"][sc] = {
            "n": v["n"],
            "exact_top1_pct": round(100.0 * v["exact"] / max(1, v["n"]), 2),
            "char_acc_pct": round(100.0 * max(0.0, 1.0 - v["ed"] / max(1, v["chars"])), 2),
        }

    demo_cases = (
        [
            ("怎么微信qq都不能锁版本的", "chiboard", "nandaozhinengbachengxuduanshezhichengzhiduma"),
            ("今天下午3点开会，", "chiboard", "womenxianbaapidebingfawentixiufuyixia,ranhoubushudaodocker."),
            ("", "chiboard", "yishengkailezuoquenuoyuntongcimipian."),
            ("我们正在讨论新的", "chiboard", "fanganhejine"),
            ("V2EX今天讨论最多的是", "chiboard", "shiyongrustchongxiesuoyouhouduanfuwu"),
        ]
        if track == "chiboard"
        else [
            ("怎么微信qq都不能锁版本的", "quanpin", "nandaozhinengbachengxuduan"),
            ("医生开了", "quanpin", "zuoquenuoyuntongcimipian"),
            ("医生开了", "xiaohe", "zo'qt'no'yy'ts'ci'mi'pm"),
            ("床前明月光，", "ziranma", "yi'ui'di'uh'ud"),
            ("水一贴，搞的谷歌账号。设置语言中文", "microsoft", "di'qu'jq'bm'vs'go'le"),
            ("患者主诉持续性头晕伴恶心，", "quanpin", "jianyijianyachaxuechanggui"),
            ("今天V2EX上大家都在聊", "quanpin", "zhegekaifakuangjiahenhaoyong"),
        ]
    )
    for ctx_s, sc, raw_py in demo_cases:
        sc_id = sp.get(f"scheme_{sc}", sp["scheme_quanpin"])
        ctx_ids = tokenizer.encode(ctx_s, add_special_tokens=False) if ctx_s else []
        py_ids = build_pinyin_token_ids(raw_py, py_tok_to_id, tokenizer, syllable_set=syl_set, mode=mode)
        p_ids = [ctx_id] + ctx_ids + [sc_id, py_id] + py_ids + [out_id]
        inp = torch.tensor([p_ids], dtype=torch.long, device=device)
        out_g = model.generate(inp, max_new_tokens=max_new, do_sample=False, pad_token_id=pad_id, eos_token_id=eos_id)
        pred_ids = out_g[0, len(p_ids) :].tolist()
        if eos_id in pred_ids:
            pred_ids = pred_ids[: pred_ids.index(eos_id)]
        pred = tokenizer.decode(pred_ids, skip_special_tokens=True).strip()
        results["qualitative"].append({"ctx": ctx_s, "scheme": sc, "py": raw_py, "pred": pred})

    del model
    if torch.cuda.is_available():
        torch.cuda.empty_cache()
    return results


def ensure_llama_cpp(llama_dir: Path) -> None:
    if not llama_dir.exists():
        subprocess.run(
            ["git", "clone", "--depth", "1", "https://github.com/ggml-org/llama.cpp.git", str(llama_dir)],
            check=True,
        )
    build_dir = llama_dir / "build"
    quant_bin = build_dir / "bin" / "llama-quantize"
    imatrix_bin = build_dir / "bin" / "llama-imatrix"
    if not (quant_bin.exists() and imatrix_bin.exists()):
        use_cuda = torch.cuda.is_available()
        cmake_cmd = [
            "cmake", "-B", str(build_dir),
            f"-DGGML_CUDA={'ON' if use_cuda else 'OFF'}",
            "-DGGML_CUDA_FA=OFF",
            "-DLLAMA_BUILD_TESTS=OFF", "-DLLAMA_BUILD_EXAMPLES=OFF", "-DLLAMA_BUILD_SERVER=OFF",
        ]
        if use_cuda:
            maj, min_v = torch.cuda.get_device_capability(0)
            cmake_cmd.append(f"-DCMAKE_CUDA_ARCHITECTURES={maj}{min_v}")
        subprocess.run(cmake_cmd, cwd=str(llama_dir), check=True)
        nproc = str(max(2, min(8, (os.cpu_count() or 4))))
        subprocess.run(
            ["cmake", "--build", str(build_dir), "--target", "llama-quantize", "llama-imatrix", "-j", nproc],
            cwd=str(llama_dir),
            check=True,
        )


def build_imatrix_calib(eval_dir: Path, track: str, typo_rate: float, out_txt: Path, max_lines: int = 1200) -> Path:
    load_pinyin_dicts()
    syl_set, _, _ = get_pinyin_vocab()
    rng = random.Random(20261209)
    lines: list[str] = []

    pattern = "*chiboard*.jsonl" if track == "chiboard" else "*4scheme*.jsonl"
    for jf in sorted(eval_dir.glob(pattern)):
        with open(jf, "r", encoding="utf-8") as f:
            for raw in f:
                if not raw.strip():
                    continue
                rec = json.loads(raw)
                sc = rec.get("scheme", "chiboard" if track == "chiboard" else "quanpin")
                sc_tok = SCHEME_TOKENS.get(sc, SCHEME_TOKENS["quanpin"])
                ctx = rec.get("ctx", "")
                py_raw = rec.get("py_raw", "")
                tgt = rec.get("out", "")
                if not py_raw or not tgt:
                    continue
                py_toks = "".join(segment_chiboard_keys(py_raw)) if track == "chiboard" else "".join(segment_pinyin(py_raw, syl_set))
                lines.append(f"{CTX_TOKEN}{ctx}{sc_tok}{PY_TOKEN}{py_toks}{OUT_TOKEN}{tgt}{EOS_TOKEN}")

    anchors = [
        ("", "左炔诺孕酮雌醚片"),
        ("医生开了", "戊酸雌二醇片"),
        ("", "司美格鲁肽"),
        ("", "梯度下降算法"),
        ("床前明月光，", "疑是地上霜"),
        ("怎么微信qq都不能锁版本的", "难道只能把程序端设置成只读吗"),
        ("我们正在讨论新的", "方案和名额"),
    ]
    anchor_lines = []
    for ctx, tgt in anchors:
        if track == "chiboard":
            rk, eff_t, _, _ = simulate_chiboard_input(tgt, rng, typo_rate=typo_rate, allow_progressive_prefix=False)
            py_toks = "".join(segment_chiboard_keys(rk))
            anchor_lines.append(f"{CTX_TOKEN}{ctx}{SCHEME_TOKENS['chiboard']}{PY_TOKEN}{py_toks}{OUT_TOKEN}{eff_t}{EOS_TOKEN}")
        else:
            items = text_to_pinyin_items(tgt)
            for sc in SCHEMES_4:
                ps, _, _ = simulate_scheme_input(items, sc, rng, typo_rate=typo_rate, allow_shorthand=False)
                py_toks = "".join(segment_pinyin(ps, syl_set))
                anchor_lines.append(f"{CTX_TOKEN}{ctx}{SCHEME_TOKENS[sc]}{PY_TOKEN}{py_toks}{OUT_TOKEN}{tgt}{EOS_TOKEN}")

    rng.shuffle(lines)
    chosen = anchor_lines + lines[: max(0, max_lines - len(anchor_lines))]
    rng.shuffle(chosen)
    out_txt.write_text("\n".join(chosen) + "\n", encoding="utf-8")
    return out_txt


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--variant_id", required=True)
    ap.add_argument("--track", choices=["4scheme", "chiboard"], required=True)
    ap.add_argument("--typo_rate", type=float, default=0.05)
    ap.add_argument("--model_dir", default="/content/work/m1_final_model")
    ap.add_argument("--eval_dir", default="/content/work/M1_eval")
    ap.add_argument("--out_dir", default="/content/work/m1_gguf")
    ap.add_argument("--llama_dir", default="/content/work/llama.cpp")
    ap.add_argument("--rclone_root", default="")
    ap.add_argument("--quants", nargs="+", default=["Q4_K_M", "Q5_K_M", "Q8_0"])
    ap.add_argument("--per_slice", type=int, default=240)
    ap.add_argument("--eval_only_out", default="", help="If set, run eval only and write JSON to this path")
    args = ap.parse_args()

    t0 = time.time()
    bench_report = run_full_benchmark(args.model_dir, args.eval_dir, args.track, args.variant_id, per_slice=args.per_slice)
    if args.eval_only_out:
        out_p = Path(args.eval_only_out)
        out_p.parent.mkdir(parents=True, exist_ok=True)
        out_p.write_text(json.dumps(bench_report, ensure_ascii=False, indent=2), encoding="utf-8")
        print(f"[EVAL ONLY DONE] Wrote -> {out_p}", flush=True)
        return

    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    llama_dir = Path(args.llama_dir)
    ensure_llama_cpp(llama_dir)

    slug = args.variant_id.replace("_", "-")
    f16_gguf = out_dir / f"qwen3-0.6b-{slug}-f16.gguf"
    if not f16_gguf.exists():
        subprocess.run(
            [
                sys.executable,
                str(llama_dir / "convert_hf_to_gguf.py"),
                args.model_dir,
                "--outfile", str(f16_gguf),
                "--outtype", "f16",
            ],
            check=True,
        )

    calib_txt = build_imatrix_calib(Path(args.eval_dir), args.track, args.typo_rate, out_dir / f"calib_{args.variant_id}.txt")
    imatrix_dat = out_dir / f"imatrix_{args.variant_id}.dat"
    ngl = "99" if torch.cuda.is_available() else "0"
    n_threads = str(max(2, (os.cpu_count() or 8) - 1))
    subprocess.run(
        [
            str(llama_dir / "build" / "bin" / "llama-imatrix"),
            "-m", str(f16_gguf),
            "-f", str(calib_txt),
            "-o", str(imatrix_dat),
            "-ngl", ngl,
            "-t", n_threads,
            "-c", "320",
            "--chunks", "128",
            "--parse-special",
        ],
        check=True,
    )

    quant_bin = str(llama_dir / "build" / "bin" / "llama-quantize")
    exported_files: dict[str, Any] = {}
    sha_lines: list[str] = []
    for q in args.quants:
        q_path = out_dir / f"qwen3-0.6b-{slug}-{q.lower()}.gguf"
        subprocess.run([quant_bin, "--imatrix", str(imatrix_dat), str(f16_gguf), str(q_path), q], check=True)
        digest = sha256_file(q_path)
        sz_mb = round(q_path.stat().st_size / (1024 * 1024), 2)
        exported_files[q] = {"filename": q_path.name, "size_mb": sz_mb, "sha256": digest}
        sha_lines.append(f"{digest}  {q_path.name}")
        print(f"  [GGUF:{args.variant_id}] {q_path.name} ({sz_mb} MB) sha256={digest[:16]}...", flush=True)

    f16_gguf.unlink(missing_ok=True)
    bench_report["gguf_outputs"] = exported_files
    bench_report["export_elapsed_sec"] = round(time.time() - t0, 1)
    report_path = out_dir / f"eval_report_{args.variant_id}.json"
    report_path.write_text(json.dumps(bench_report, ensure_ascii=False, indent=2), encoding="utf-8")
    (out_dir / "SHA256SUMS.txt").write_text("\n".join(sha_lines) + "\n", encoding="utf-8")

    if args.rclone_root and shutil.which("rclone"):
        dst = f"{args.rclone_root.rstrip('/')}/M1_models/{args.variant_id}/gguf"
        subprocess.run(
            ["timeout", "600", "rclone", "copy", str(out_dir), dst, "--transfers=3", "--tpslimit=4", "--drive-chunk-size=32M", "--retries=5"],
            check=False,
        )
        print(f"[EXPORT DONE:{args.variant_id}] GGUFs & eval report ready in {out_dir} (synced -> {dst})", flush=True)


if __name__ == "__main__":
    main()
