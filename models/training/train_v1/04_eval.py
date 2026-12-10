"""Comprehensive Hybrid/Pure Beam Evaluation & Hard IME Showcase for Pinyin LLM."""

from __future__ import annotations

import argparse
import importlib
import json
import os
import sys
from collections import defaultdict

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, SCRIPT_DIR)

infer_mod = importlib.import_module("05_infer")
PinyinPredictor = infer_mod.PinyinPredictor

DEFAULT_MODEL = "/content/drive/MyDrive/pinyin_llm/final_model"
EVAL_SET_PATH = "/content/drive/MyDrive/pinyin_llm/eval_set.jsonl"
REPORT_DIR = "/content/drive/MyDrive/pinyin_llm/logs"


HARD_CASES = [
    # Continuous pinyin disambiguation
    ("disambig", "这个设计", "fangan", "方案"),
    ("disambig", "我对他非常", "fangan", "反感"),
    ("disambig", "暑假打算去", "xian", "西安"),
    ("disambig", "你", "xian", "先"),
    ("disambig", "十三朝古都", "changan", "长安"),
    ("disambig", "为了表示", "jinian", "纪念"),
    ("disambig", "已经过去", "jinian", "几年"),
    ("disambig", "我最近很", "xiangnian", "想念"),
    ("disambig", "大家一起去", "kanhua", "看花"),
    # Polyphones
    ("polyphone", "我去", "yinhang", "银行"),
    ("polyphone", "在马路上", "xingzou", "行走"),
    ("polyphone", "孩子慢慢", "zhangda", "长大"),
    ("polyphone", "测量一下", "changduan", "长短"),
    ("polyphone", "我很喜欢听", "yinyue", "音乐"),
    ("polyphone", "祝你天天", "kuaile", "快乐"),
    ("polyphone", "这件事非常", "zhongyao", "重要"),
    ("polyphone", "我们决定", "chongxin", "重新"),
    ("polyphone", "不要总想着", "pianyi", "便宜"),
    # Jianpin & mixed
    ("jianpin", "", "jttqzh", "今天天气真好"),
    ("jianpin", "好饿啊", "wxqchg", "我想去吃火锅"),
    ("jianpin", "这件事我真的", "bzd", "不知道"),
    ("jianpin", "这么晚了", "nizaigsm", "你在干什么"),
    ("jianpin", "我来自", "zg", "中国"),
    ("mixed", "周末一起去", "chihg", "吃火锅"),
    ("mixed", "我每天都在", "nuli", "努力"),
    ("mixed", "下午两点准时", "kaih", "开会"),
    ("mixed", "", "woxiepython", "我写Python"),
    # Internet slang & community terms
    ("slang", "真诚向大家", "anli", "安利"),
    ("slang", "看到这段真的", "pofang", "破防"),
    ("slang", "这家店的味道简直", "juejuezi", "绝绝子"),
    ("slang", "当场尴尬到", "shesi", "社死"),
    ("slang", "嘴上说不要身体很诚实真是", "zhenxiang", "真香"),
    ("slang", "早起挤地铁的", "dagongren", "打工人"),
    ("slang", "现在各行各业都太", "neijuan", "内卷"),
    ("slang", "累了一天只想回家", "tangping", "躺平"),
    ("slang", "我每天都在刷", "bzhan", "B站"),
    ("slang", "我很喜欢这个", "upzhu", "UP主"),
    ("slang", "用", "xiaohongshu", "小红书"),
    # Wiki / proper nouns & encyclopedic
    ("wiki", "深度学习属于", "rengongzhineng", "人工智能"),
    ("wiki", "普朗克奠定了", "liangzilixue", "量子力学"),
    ("wiki", "他考上了", "beijingdaxue", "北京大学"),
    ("wiki", "英国著名剧作家", "shashibiya", "莎士比亚"),
    ("wiki", "地球围绕", "taiyangxi", "太阳系"),
    ("wiki", "第一台电子", "jisuanji", "计算机"),
    ("wiki", "中国四大名著之", "hongloumeng", "红楼梦"),
    # ACG & Proper Nouns / Fuzzy / Disambiguation
    ("acg_proper", "芳文社", "xiangfengzhinai", "香风智乃"),
    ("acg_proper", "点兔", "baodengxinai", "保登心爱"),
    ("acg_proper", "", "xiangfengzhinai", "香风智乃"),
    ("acg_proper", "药品", "tuomoxiting", "托莫西汀"),
    ("acg_proper", "", "xijinping", "习近平"),
    ("acg_proper", "变形", "jinganl", "金刚"),
    ("acg_proper", "变形", "jingang", "金刚"),
    ("acg_proper", "让人非常", "fangan", "反感"),
    ("acg_proper", "深度学习", "moxing", "模型"),
]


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


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--model_dir", type=str, default=DEFAULT_MODEL)
    parser.add_argument("--eval_file", type=str, default=EVAL_SET_PATH)
    parser.add_argument("--num_beams", type=int, default=5)
    parser.add_argument("--limit", type=int, default=0)
    parser.add_argument("--no_hybrid", action="store_true")
    parser.add_argument("--lexicon_path", type=str, default=None)
    parser.add_argument("--tag", type=str, default="")
    args = parser.parse_args()

    predictor = PinyinPredictor(
        model_dir=args.model_dir,
        use_hybrid=not args.no_hybrid,
        lexicon_path=args.lexicon_path,
    )

    with open(args.eval_file, "r", encoding="utf-8") as f:
        eval_rows = [json.loads(line) for line in f if line.strip()]
    if args.limit > 0:
        eval_rows = eval_rows[: args.limit]

    # Warmup GPU once
    if eval_rows:
        predictor.predict(eval_rows[0]["ctx"], eval_rows[0]["py_raw"], top_k=args.num_beams)

    stats = defaultdict(lambda: {"n": 0, "top1": 0, "top5": 0, "ed": 0, "chars": 0, "ms": 0.0})

    for idx, row in enumerate(eval_rows):
        cands, _, ms = predictor.predict(row["ctx"], row["py_raw"], top_k=args.num_beams)
        target = row["out"].strip()
        top1 = cands[0] if cands else ""
        hit1 = int(top1 == target)
        hit5 = int(target in cands[:5])
        ed = levenshtein(top1, target)
        ch_len = max(1, len(target))

        for key in ("overall", f"source:{row['source']}", f"mode:{row['mode']}"):
            st = stats[key]
            st["n"] += 1
            st["top1"] += hit1
            st["top5"] += hit5
            st["ed"] += ed
            st["chars"] += ch_len
            st["ms"] += ms

        if (idx + 1) % 200 == 0:
            ov = stats["overall"]
            print(
                f"[EVAL {idx+1}/{len(eval_rows)}] Top1={ov['top1']/ov['n']:.3f} "
                f"Top5={ov['top5']/ov['n']:.3f} CER={ov['ed']/ov['chars']:.4f} "
                f"AvgLat={ov['ms']/ov['n']:.1f}ms",
                flush=True,
            )

    summary = {}
    for k, st in stats.items():
        n = max(1, st["n"])
        summary[k] = {
            "count": st["n"],
            "top1_acc": st["top1"] / n,
            "top5_acc": st["top5"] / n,
            "cer": st["ed"] / max(1, st["chars"]),
            "avg_latency_ms": st["ms"] / n,
        }

    showcase_results = []
    for cat, ctx, py_raw, expected in HARD_CASES:
        cands, _, ms = predictor.predict(ctx, py_raw, top_k=args.num_beams)
        showcase_results.append(
            {
                "category": cat,
                "ctx": ctx,
                "py_raw": py_raw,
                "expected": expected,
                "top1": cands[0] if cands else "",
                "candidates": cands[:5],
                "hit1": (cands[0] == expected) if cands else False,
                "hit5": expected in cands[:5],
                "latency_ms": round(ms, 1),
            }
        )

    suffix = f"_{args.tag}" if args.tag else ""
    report_json = os.path.join(REPORT_DIR, f"eval_report{suffix}.json")
    report_md = os.path.join(REPORT_DIR, f"eval_report{suffix}.md")

    os.makedirs(REPORT_DIR, exist_ok=True)
    with open(report_json, "w", encoding="utf-8") as f:
        json.dump(
            {
                "model_dir": args.model_dir,
                "eval_file": args.eval_file,
                "hybrid": not args.no_hybrid,
                "summary": summary,
                "showcase": showcase_results,
            },
            f,
            ensure_ascii=False,
            indent=2,
        )

    lines = [
        "# Qwen3-0.6B Pinyin LLM Evaluation Report",
        "",
        f"Model: `{args.model_dir}` | Hybrid: `{not args.no_hybrid}` | Beam/TopK: `{args.num_beams}` | Eval file: `{args.eval_file}` ({len(eval_rows)} samples)",
        "",
        "## 1. Held-Out Evaluation Breakdown",
        "",
        "| Bucket | Count | Top-1 Acc | Top-5 Acc | CER | Avg Latency (ms) |",
        "| :--- | ---: | ---: | ---: | ---: | ---: |",
    ]
    ordered_keys = ["overall"] + sorted(k for k in summary if k != "overall")
    for k in ordered_keys:
        v = summary[k]
        lines.append(
            f"| `{k}` | {v['count']} | {v['top1_acc']*100:.2f}% | {v['top5_acc']*100:.2f}% | {v['cer']:.4f} | {v['avg_latency_ms']:.1f} |"
        )

    hard_top1 = sum(1 for r in showcase_results if r["hit1"]) / max(1, len(showcase_results))
    hard_top5 = sum(1 for r in showcase_results if r["hit5"]) / max(1, len(showcase_results))
    lines.extend(
        [
            "",
            f"## 2. Hard IME Showcase ({len(showcase_results)} cases: Top-1={hard_top1*100:.1f}%, Top-5={hard_top5*100:.1f}%)",
            "",
            "| Category | Context | Pinyin | Expected | Top-1 | Top-5 Candidates | Hit |",
            "| :--- | :--- | :--- | :--- | :--- | :--- | :--- |",
        ]
    )
    for r in showcase_results:
        hit_s = "Top1" if r["hit1"] else ("Top5" if r["hit5"] else "Miss")
        cands_s = " / ".join(r["candidates"][:4])
        lines.append(
            f"| {r['category']} | {r['ctx']} | `{r['py_raw']}` | {r['expected']} | {r['top1']} | {cands_s} | {hit_s} |"
        )

    with open(report_md, "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
    print(f"Saved report to {report_md} and {report_json}", flush=True)


if __name__ == "__main__":
    main()
