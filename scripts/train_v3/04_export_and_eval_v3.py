#!/usr/bin/env python3
"""Full Evaluation + CUDA-Accelerated `llama-imatrix` GGUF Quantization for NexIME Pinyin v3.

Runs immediately after `03_train_v3.py` on each Colab GPU VM:
  1. Comprehensive multi-slice evaluation across Clean (0%), Desktop (5%), and Mobile (20%)
     on MCP Telegram Chat, 10-Corpus Overall, Domain Proper Nouns, and Chiboard Streaming,
     reporting Exact Match Top-1 AND Character-Level Accuracy (`1 - CER`).
  2. Converts `v3_final_model` -> FP16 GGUF -> CUDA `llama-imatrix` -> quantized GGUFs
     (`Q4_K_M` + `Q8_0` for Desktop 5% models; `Q4_K_M` + `Q5_K_M` for Mobile 20% models).
  3. Uploads GGUFs + `eval_report.json` + `SHA256SUMS.txt` to `gdrive:pinyin_llm/v3_models/{variant_id}/gguf/`.
"""

from __future__ import annotations

import argparse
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
sys.path.insert(0, SCRIPT_DIR)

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
        ]
        max_new = 36
        mode = "4scheme"

    results: dict[str, Any] = {"variant_id": variant_id, "track": track, "slices": {}, "qualitative": []}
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

        exact = 0
        ed_sum = 0
        char_total = 0
        for i in range(0, len(prompts), 32):
            sub_p = prompts[i : i + 32]
            sub_t = targets[i : i + 32]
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
                if pred == tgt:
                    exact += 1
                ed_sum += edit_distance(pred, tgt)
                char_total += max(1, len(tgt))

        top1 = round(100.0 * exact / max(1, len(targets)), 2)
        char_acc = round(100.0 * max(0.0, 1.0 - ed_sum / max(1, char_total)), 2)
        results["slices"][sname] = {"n": len(targets), "exact_top1_pct": top1, "char_acc_pct": char_acc}
        print(f"  [BENCH:{variant_id}] {sname:<16} n={len(targets):3d} | Top1={top1:6.2f}% | CharAcc={char_acc:6.2f}%", flush=True)

    # Qualitative live test cases
    demo_cases = (
        [
            ("怎么微信qq都不能锁版本的", "chiboard", "nandaozhinengbachengxuduanshezhichengzhiduma"),
            ("今天下午3点开会，", "chiboard", "womenxianbaapidebingfawentixiufuyixia,ranhoubushudaodocker."),
            ("", "chiboard", "yishengkailezuoquenuoyuntongcimipian."),
            ("我们正在讨论新的", "chiboard", "fanganhejine"),
            ("", "chiboard", "woxiangchif"),
        ]
        if track == "chiboard"
        else [
            ("怎么微信qq都不能锁版本的", "quanpin", "nandaozhinengbachengxuduan"),
            ("医生开了", "quanpin", "zuoquenuoyuntongcimipian"),
            ("医生开了", "xiaohe", "zo'qt'no'yy'ts'ci'mi'pm"),
            ("床前明月光，", "ziranma", "yi'ui'di'uh'ud"),
            ("水一贴，搞的谷歌账号。设置语言中文", "microsoft", "di'qu'jq'bm'vs'go'le"),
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
        subprocess.run(
            cmake_cmd,
            cwd=str(llama_dir),
            check=True,
        )
        nproc = str(max(2, min(6, (os.cpu_count() or 4))))
        subprocess.run(
            ["cmake", "--build", str(build_dir), "--target", "llama-quantize", "llama-imatrix", "-j", nproc],
            cwd=str(llama_dir),
            check=True,
        )


def build_imatrix_calib(eval_dir: Path, track: str, typo_rate: float, out_txt: Path, max_lines: int = 1000) -> Path:
    load_pinyin_dicts()
    syl_set, _, _ = get_pinyin_vocab()
    rng = random.Random(202612)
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
                if track == "chiboard":
                    py_toks = "".join(segment_chiboard_keys(py_raw))
                else:
                    py_toks = "".join(segment_pinyin(py_raw, syl_set))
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
    ap.add_argument("--typo_rate", type=float, required=True)
    ap.add_argument("--model_dir", default="/content/work/v3_final_model")
    ap.add_argument("--eval_dir", default="/content/work/v3_eval")
    ap.add_argument("--out_dir", default="/content/work/v3_gguf")
    ap.add_argument("--llama_dir", default="/content/work/llama.cpp")
    ap.add_argument("--rclone_root", default="gdrive:pinyin_llm")
    ap.add_argument("--quants", nargs="+", default=None)
    args = ap.parse_args()

    quants = args.quants
    if not quants:
        # Desktop 5% -> Q4_K_M + Q8_0; Mobile 20% -> Q4_K_M + Q5_K_M
        quants = ["Q4_K_M", "Q8_0"] if args.typo_rate <= 0.08 else ["Q4_K_M", "Q5_K_M"]

    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    llama_dir = Path(args.llama_dir)

    t0 = time.time()
    bench_report = run_full_benchmark(args.model_dir, args.eval_dir, args.track, args.variant_id)

    ensure_llama_cpp(llama_dir)
    slug = args.variant_id.replace("_", "-")
    f16_gguf = out_dir / f"qwen3-0.6b-v3-{slug}-f16.gguf"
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
    for q in quants:
        q_path = out_dir / f"qwen3-0.6b-v3-{slug}-{q.lower()}.gguf"
        subprocess.run([quant_bin, "--imatrix", str(imatrix_dat), str(f16_gguf), str(q_path), q], check=True)
        digest = sha256_file(q_path)
        sz_mb = round(q_path.stat().st_size / (1024 * 1024), 2)
        exported_files[q] = {"filename": q_path.name, "size_mb": sz_mb, "sha256": digest}
        sha_lines.append(f"{digest}  {q_path.name}")
        print(f"  [GGUF:{args.variant_id}] {q_path.name} ({sz_mb} MB) sha256={digest[:16]}...", flush=True)

    # Remove bulky intermediate f16.gguf before uploading out_dir
    f16_gguf.unlink(missing_ok=True)

    bench_report["gguf_outputs"] = exported_files
    bench_report["export_elapsed_sec"] = round(time.time() - t0, 1)
    report_path = out_dir / f"eval_report_{args.variant_id}.json"
    report_path.write_text(json.dumps(bench_report, ensure_ascii=False, indent=2), encoding="utf-8")
    (out_dir / "SHA256SUMS.txt").write_text("\n".join(sha_lines) + "\n", encoding="utf-8")

    if args.rclone_root and shutil.which("rclone"):
        dst = f"{args.rclone_root.rstrip('/')}/v3_models/{args.variant_id}/gguf"
        subprocess.run(
            [
                "rclone", "copy", str(out_dir), dst,
                "--transfers=3", "--tpslimit=4", "--drive-chunk-size=32M", "--retries=8",
            ],
            check=True,
        )
        print(f"[EXPORT DONE:{args.variant_id}] Synced GGUFs & eval report -> {dst}", flush=True)


if __name__ == "__main__":
    main()
