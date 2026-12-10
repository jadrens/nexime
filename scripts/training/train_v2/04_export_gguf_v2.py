"""Post-training GGUF export + 4-scheme imatrix quantization for Qwen3-0.6B-Pinyin v2.

Usage (on Colab after training completes):
    python3 04_export_gguf_v2.py \
        --model_dir /content/drive/MyDrive/pinyin_llm/v2_final_model \
        --out_dir /content/drive/MyDrive/pinyin_llm/v2_gguf \
        --quants Q4_K_M Q5_K_M Q8_0
"""

from __future__ import annotations

import argparse
import json
import os
import shutil
import subprocess
import sys
from pathlib import Path

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, SCRIPT_DIR)

from pinyin_v2_utils import (
    CTX_TOKEN,
    EOS_TOKEN,
    OUT_TOKEN,
    PY_TOKEN,
    SCHEMES,
    SCHEME_TOKENS,
    get_pinyin_vocab,
    load_pinyin_dicts,
    segment_pinyin,
    simulate_scheme_input,
    text_to_pinyin_items,
)


def run(cmd: list[str], cwd: str | None = None) -> None:
    print(f"[CMD] {' '.join(cmd)}", flush=True)
    subprocess.run(cmd, cwd=cwd, check=True)


def ensure_llama_cpp(llama_dir: Path, use_cuda: bool = False) -> None:
    if not llama_dir.exists():
        run(["git", "clone", "--depth", "1", "https://github.com/ggml-org/llama.cpp.git", str(llama_dir)])
    build_dir = llama_dir / "build"
    quant_bin = build_dir / "bin" / "llama-quantize"
    imatrix_bin = build_dir / "bin" / "llama-imatrix"
    comp_bin = build_dir / "bin" / "llama-completion"
    if not (quant_bin.exists() and imatrix_bin.exists() and comp_bin.exists()):
        cmake_cmd = [
            "cmake",
            "-B",
            str(build_dir),
            f"-DGGML_CUDA={'ON' if use_cuda else 'OFF'}",
            "-DLLAMA_BUILD_TESTS=OFF",
            "-DLLAMA_BUILD_EXAMPLES=OFF",
        ]
        run(cmake_cmd, cwd=str(llama_dir))
        nproc = str(max(1, (os.cpu_count() or 4) - 1))
        run(
            [
                "cmake",
                "--build",
                str(build_dir),
                "--target",
                "llama-quantize",
                "llama-imatrix",
                "llama-completion",
                "-j",
                nproc,
            ],
            cwd=str(llama_dir),
        )


def build_imatrix_calibration(eval_dir: Path, out_txt: Path, max_samples: int = 1200) -> Path:
    """Build domain-balanced calibration corpus covering all 4 schemes, proper nouns, idioms, poetry, tech."""
    import random

    load_pinyin_dicts()
    syl_set, _, _ = get_pinyin_vocab()
    rng = random.Random(2026)

    lines: list[str] = []
    if eval_dir.is_dir():
        for jf in sorted(eval_dir.glob("*.jsonl")):
            with open(jf, "r", encoding="utf-8") as f:
                for raw in f:
                    raw = raw.strip()
                    if not raw:
                        continue
                    try:
                        rec = json.loads(raw)
                    except Exception:
                        continue
                    sc = rec.get("scheme", "quanpin")
                    sc_tok = SCHEME_TOKENS.get(sc, SCHEME_TOKENS["quanpin"])
                    ctx = rec.get("ctx", "")
                    py_raw = rec.get("py_raw", "")
                    target = rec.get("out", "")
                    if not py_raw or not target:
                        continue
                    py_toks = "".join(segment_pinyin(py_raw, syl_set))
                    lines.append(f"{CTX_TOKEN}{ctx}{sc_tok}{PY_TOKEN}{py_toks}{OUT_TOKEN}{target}{EOS_TOKEN}")

    # Built-in domain anchors (always preserved in imatrix calibration across all 4 schemes)
    # Format: (ctx, target, explicit_pinyin_or_None)
    anchors: list[tuple[str, str, str | None]] = [
        ("", "黎曼猜想", "li man cai xiang"),
        ("数学界著名难题", "黎曼猜想", "li man cai xiang"),
        ("", "香风智乃", "xiang feng zhi nai"),
        ("", "画蛇添足", "hua she tian zu"),
        ("", "卧薪尝胆", "wo xin chang dan"),
        ("床前明月光，", "疑是地上霜", "yi shi di shang shuang"),
        ("春眠不觉晓，", "处处闻啼鸟", "chu chu wen ti niao"),
        ("部署在集群上的", "容器镜像拉取超时", None),
        ("这个接口出现了", "内存泄漏和死锁问题", None),
        # Phase 4 medical / pharma / HRT / STEM / AI anchors (exact verified pinyin)
        ("", "左炔诺孕酮雌醚片", "zuo que nuo yun tong ci mi pian"),
        ("医生开了", "左炔诺孕酮雌醚片", "zuo que nuo yun tong ci mi pian"),
        ("左炔诺孕酮", "雌醚片", "ci mi pian"),
        ("", "戊酸雌二醇片", "wu suan ci er chun pian"),
        ("每天吃一颗", "戊酸雌二醇片", "wu suan ci er chun pian"),
        ("", "醋酸环丙孕酮", "cu suan huan bing yun tong"),
        ("", "司美格鲁肽", "si mei ge lu tai"),
        ("", "对乙酰氨基酚", "dui yi xian an ji fen"),
        ("化学式是", "对乙酰氨基酚", "dui yi xian an ji fen"),
        ("", "梯度下降算法", "ti du xia jiang suan fa"),
        ("这个模型用了", "梯度下降算法", "ti du xia jiang suan fa"),
    ]
    anchor_lines: list[str] = []
    for ctx, target, explicit_py in anchors:
        if explicit_py:
            items = [(True, syl) for syl in explicit_py.split()]
        else:
            items = text_to_pinyin_items(target)
        for sc in SCHEMES:
            py_s, _, _ = simulate_scheme_input(items, sc, rng, typo_rate=0.05, allow_shorthand=False)
            py_toks = "".join(segment_pinyin(py_s, syl_set))
            anchor_lines.append(f"{CTX_TOKEN}{ctx}{SCHEME_TOKENS[sc]}{PY_TOKEN}{py_toks}{OUT_TOKEN}{target}{EOS_TOKEN}")

    rng.shuffle(lines)
    eval_budget = max(0, max_samples - len(anchor_lines))
    selected = anchor_lines + lines[:eval_budget]
    rng.shuffle(selected)
    out_txt.write_text("\n".join(selected) + "\n", encoding="utf-8")
    print(f"[IMATRIX] Wrote {len(selected)} calibration prompts ({len(anchor_lines)} domain anchors) to {out_txt}", flush=True)
    return out_txt


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--model_dir", type=str, default="/content/drive/MyDrive/pinyin_llm/v2_final_model")
    p.add_argument("--eval_dir", type=str, default="/content/drive/MyDrive/pinyin_llm/v2_eval")
    p.add_argument("--work_dir", type=str, default="/content/work/v2_gguf")
    p.add_argument("--out_dir", type=str, default="/content/drive/MyDrive/pinyin_llm/v2_gguf")
    p.add_argument("--llama_dir", type=str, default="/content/work/llama.cpp")
    p.add_argument("--quants", nargs="+", default=["Q4_K_M", "Q5_K_M", "Q8_0"])
    p.add_argument("--cuda", action="store_true", help="Enable GGML_CUDA build (default: fast CPU build)")
    args = p.parse_args()

    work_dir = Path(args.work_dir)
    out_dir = Path(args.out_dir)
    llama_dir = Path(args.llama_dir)
    work_dir.mkdir(parents=True, exist_ok=True)
    out_dir.mkdir(parents=True, exist_ok=True)

    ensure_llama_cpp(llama_dir, use_cuda=args.cuda)

    f16_path = work_dir / "qwen3-0.6b-pinyin-v2-f16.gguf"
    if not f16_path.exists():
        run(
            [
                sys.executable,
                str(llama_dir / "convert_hf_to_gguf.py"),
                args.model_dir,
                "--outfile",
                str(f16_path),
                "--outtype",
                "f16",
            ]
        )

    calib_txt = build_imatrix_calibration(Path(args.eval_dir), work_dir / "imatrix_calib_v2.txt")
    imatrix_path = work_dir / "imatrix_v2.dat"
    n_threads = str(min(32, max(1, (os.cpu_count() or 4) - 2)))
    run(
        [
            str(llama_dir / "build" / "bin" / "llama-imatrix"),
            "-m",
            str(f16_path),
            "-f",
            str(calib_txt),
            "-o",
            str(imatrix_path),
            "-ngl",
            "99" if args.cuda else "0",
            "-t",
            n_threads,
            "-c",
            "256",
            "--chunks",
            "128",
        ]
    )

    quant_bin = str(llama_dir / "build" / "bin" / "llama-quantize")
    report = {"model_dir": args.model_dir, "outputs": {}}
    for q in args.quants:
        q_lower = q.lower()
        q_local = work_dir / f"qwen3-0.6b-pinyin-v2-{q_lower}.gguf"
        run([quant_bin, "--imatrix", str(imatrix_path), str(f16_path), str(q_local), q])
        q_drive = out_dir / q_local.name
        shutil.copy2(q_local, q_drive)
        size_mb = q_local.stat().st_size / (1024 * 1024)
        report["outputs"][q] = {"path": str(q_drive), "size_mb": round(size_mb, 2)}
        print(f"[EXPORT] Synced {q} ({size_mb:.1f} MB) -> {q_drive}", flush=True)

    shutil.copy2(imatrix_path, out_dir / imatrix_path.name)
    with open(out_dir / "quant_report_v2.json", "w", encoding="utf-8") as f:
        json.dump(report, f, ensure_ascii=False, indent=2)
    print(f"[DONE] Export report written to {out_dir / 'quant_report_v2.json'}", flush=True)


if __name__ == "__main__":
    main()
