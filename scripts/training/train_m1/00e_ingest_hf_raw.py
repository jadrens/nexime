#!/usr/bin/env python3
"""Ingest newly added `corpus/hf_raw/` datasets (`T2Ranking`, `RiSAWOZ`, `CrossWOZ`, `LCCC`).

Produces two cleaned packs under `corpus/`:
  1. `hf_t2ranking_queries.jsonl.gz` (up to 300k clean search queries)
  2. `hf_lccc_woz_dialogs.jsonl.gz` (up to 3.0M multi-turn task/social dialogue turns)
"""

from __future__ import annotations

import argparse
import gzip
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import zipfile

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if SCRIPT_DIR not in sys.path:
    sys.path.insert(0, SCRIPT_DIR)

from common_clean import CJK_RE, PackWriter, clean_text_block, extract_pairs_from_text

CJK_SPACE_STRIP_RE = re.compile(
    r"(?<=[\u4e00-\u9fff，。！？、；：（）《》“”‘’])\s+|\s+(?=[\u4e00-\u9fff，。！？、；：（）《》“”‘’])"
)


def strip_cjk_spaces(s: str) -> str:
    return CJK_SPACE_STRIP_RE.sub("", s).strip()


def ingest_t2ranking(raw_dir: Path, out_path: Path, rclone_dst: str) -> dict[str, object]:
    tsv_path = raw_dir / "T2Ranking" / "queries.train.tsv"
    writer = PackWriter(out_path, pack_name="hf_t2ranking_queries", license_info="Apache-2.0 (THUIR/T2Ranking)", max_rows=300_000)
    if not tsv_path.is_file():
        raise FileNotFoundError(tsv_path)
    with open(tsv_path, "r", encoding="utf-8", errors="ignore") as f:
        header = f.readline()
        for ln in f:
            parts = ln.rstrip("\r\n").split("\t", 1)
            if len(parts) < 2:
                continue
            cleaned = clean_text_block(strip_cjk_spaces(parts[1]), max_chars=80, use_opencc=True)
            if not cleaned or not (2 <= len(cleaned) <= 44):
                continue
            if len(CJK_RE.findall(cleaned)) < 2:
                continue
            writer.write_record(
                {
                    "ctx": "",
                    "out": cleaned,
                    "domain": "search_query",
                    "kind": "query",
                    "subsource": "t2ranking_queries",
                }
            )
            if writer.full():
                break
    stats = writer.close()
    print(
        f"[HF_RAW:T2Ranking] {out_path.name}: rows={stats['rows']:,} avg_chars={stats['avg_out_chars']} size={stats['size_mb']} MB",
        flush=True,
    )
    if rclone_dst:
        for p in (out_path, Path(str(out_path) + ".stats.json")):
            subprocess.run(["rclone", "copyto", str(p), f"{rclone_dst.rstrip('/')}/{p.name}", "--retries=5"], check=True)
    return stats


def _emit_turn_sequence(turns: list[str], writer: PackWriter, domain: str, subsource: str, cap: int) -> int:
    prev_ctx = ""
    added = 0
    for utt in turns:
        if writer.full() or added >= cap:
            break
        cleaned = clean_text_block(strip_cjk_spaces(utt), max_chars=240, use_opencc=True)
        if not cleaned:
            continue
        added += writer.write_many(
            extract_pairs_from_text(prev_ctx, cleaned, domain=domain, subsource=subsource, max_pairs=6)
        )
        sep = "。" if (prev_ctx and prev_ctx[-1] not in "，。！？；：,.!?;:") else ""
        prev_ctx = (prev_ctx + sep + cleaned)[-128:]
    return added


def ingest_lccc_woz(raw_dir: Path, out_path: Path, rclone_dst: str) -> dict[str, object]:
    writer = PackWriter(
        out_path,
        pack_name="hf_lccc_woz_dialogs",
        license_info="Apache-2.0 / MIT (RiSAWOZ + CrossWOZ + LCCC)",
        max_rows=3_000_000,
    )

    # 1. RiSAWOZ train.json
    risa_path = raw_dir / "RiSAWOZ" / "train.json"
    risa_added = 0
    if risa_path.is_file():
        data = json.loads(risa_path.read_text(encoding="utf-8"))
        for dlg in data:
            turns: list[str] = []
            for t in dlg.get("dialogue", []):
                if t.get("user_utterance"):
                    turns.append(str(t["user_utterance"]))
                if t.get("system_utterance"):
                    turns.append(str(t["system_utterance"]))
            risa_added += _emit_turn_sequence(turns, writer, domain="task_dialog", subsource="risawoz", cap=300_000 - risa_added)
            if risa_added >= 300_000 or writer.full():
                break
    print(f"  [HF_RAW:RiSAWOZ]  +{risa_added:,} pairs", flush=True)

    # 2. CrossWOZ data.zip (train + val; skip test)
    cw_path = raw_dir / "CrossWOZ" / "data.zip"
    cw_added = 0
    if cw_path.is_file():
        with zipfile.ZipFile(cw_path) as zf:
            for member in ("train.json", "val.json"):
                if member not in zf.namelist():
                    continue
                d = json.loads(zf.read(member).decode("utf-8"))
                for dlg in d.values():
                    turns = [str(m.get("content", "")) for m in dlg.get("messages", []) if m.get("content")]
                    cw_added += _emit_turn_sequence(turns, writer, domain="task_dialog", subsource="crosswoz", cap=250_000 - cw_added)
                    if cw_added >= 250_000 or writer.full():
                        break
    print(f"  [HF_RAW:CrossWOZ] +{cw_added:,} pairs", flush=True)

    # 3. LCCC base train (~1.4M) + LCCC large (fill remaining up to 3.0M)
    lccc_base = raw_dir / "lccc" / "lccc_base_train.jsonl.gz"
    lb_added = 0
    if lccc_base.is_file():
        with gzip.open(lccc_base, "rt", encoding="utf-8", errors="ignore") as f:
            for ln in f:
                if lb_added >= 1_400_000 or writer.full():
                    break
                ln = ln.strip()
                if not ln:
                    continue
                try:
                    turns = json.loads(ln)
                except Exception:
                    continue
                if isinstance(turns, list):
                    lb_added += _emit_turn_sequence([str(x) for x in turns], writer, domain="lccc_chat", subsource="lccc_base", cap=1_400_000 - lb_added)
    print(f"  [HF_RAW:LCCC_base] +{lb_added:,} pairs", flush=True)

    lccc_large = raw_dir / "lccc" / "lccc_large.jsonl.gz"
    ll_added = 0
    if lccc_large.is_file() and not writer.full():
        with gzip.open(lccc_large, "rt", encoding="utf-8", errors="ignore") as f:
            for ln in f:
                if writer.full():
                    break
                ln = ln.strip()
                if not ln:
                    continue
                try:
                    turns = json.loads(ln)
                except Exception:
                    continue
                if isinstance(turns, list):
                    ll_added += _emit_turn_sequence([str(x) for x in turns], writer, domain="lccc_chat", subsource="lccc_large", cap=writer.max_rows - writer.total_rows)
    print(f"  [HF_RAW:LCCC_large] +{ll_added:,} pairs", flush=True)

    stats = writer.close()
    print(
        f"[HF_RAW:LCCC_WOZ] {out_path.name}: rows={stats['rows']:,} ctx_ratio={stats['ctx_ratio']} "
        f"avg_chars={stats['avg_out_chars']} size={stats['size_mb']} MB",
        flush=True,
    )
    if rclone_dst:
        for p in (out_path, Path(str(out_path) + ".stats.json")):
            subprocess.run(["rclone", "copyto", str(p), f"{rclone_dst.rstrip('/')}/{p.name}", "--retries=5"], check=True)
    return stats


def main() -> None:
    ap = argparse.ArgumentParser(description="Ingest `corpus/hf_raw/` datasets into v4/M1 corpus packs.")
    ap.add_argument("--corpus_dir", default=str(Path(__file__).resolve().parents[3] / "corpus"))
    ap.add_argument("--rclone_dst", default="")
    args = ap.parse_args()

    cdir = Path(args.corpus_dir)
    raw_dir = cdir / "hf_raw"
    ingest_t2ranking(raw_dir, cdir / "hf_t2ranking_queries.jsonl.gz", args.rclone_dst)
    ingest_lccc_woz(raw_dir, cdir / "hf_lccc_woz_dialogs.jsonl.gz", args.rclone_dst)


if __name__ == "__main__":
    main()
