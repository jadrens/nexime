#!/usr/bin/env python3
"""Build `corpus/corpus_inventory.json` and run a random 500-sample PII/secret/hygiene audit."""

from __future__ import annotations

import argparse
from datetime import datetime, timezone
import gzip
import hashlib
import json
import os
from pathlib import Path
import random
import re
import subprocess
import sys

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if SCRIPT_DIR not in sys.path:
    sys.path.insert(0, SCRIPT_DIR)

from common_clean import CJK_RE, SECRET_OR_PII_RE, SPAM_PHRASE_RE, sha256_file


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--corpus_dir", default=str(Path(__file__).resolve().parents[2] / "corpus"))
    ap.add_argument("--rclone_root", default="")
    ap.add_argument("--audit_samples", type=int, default=500)
    ap.add_argument("--seed", type=int, default=20261209)
    args = ap.parse_args()

    cdir = Path(args.corpus_dir)
    packs = []
    lexicons = []
    raw_inputs = []
    local_shard_dirs = {}
    all_sample_pool: list[tuple[str, str, str]] = []

    rng = random.Random(args.seed)

    for p in sorted(cdir.iterdir()):
        if p.name in {"legacy", "v4_eval", "M1_eval", "hf_raw", "corpus_inventory.json"}:
            continue
        if p.name in {"v1_general", "phase3_shards"} and p.is_dir():
            pq_files = sorted(p.glob("*.parquet"))
            local_shard_dirs[p.name] = {
                "path": str(p),
                "parquet_files": len(pq_files),
                "total_size_mb": round(sum(f.stat().st_size for f in pq_files) / (1024 * 1024), 2),
            }
            continue
        if p.name == "archive" and p.is_dir():
            for rp in sorted(p.iterdir()):
                if rp.is_file():
                    raw_inputs.append(
                        {
                            "filename": f"archive/{rp.name}",
                            "size_bytes": rp.stat().st_size,
                            "sha256": sha256_file(rp),
                        }
                    )
            continue
        if p.is_file() and p.name.endswith(".jsonl.gz"):
            stats_p = Path(str(p) + ".stats.json")
            stats = json.loads(stats_p.read_text(encoding="utf-8")) if stats_p.is_file() else {}
            sha = stats.get("sha256") or sha256_file(p)
            rows = int(stats.get("rows", 0))
            if not rows:
                with gzip.open(p, "rt", encoding="utf-8") as f:
                    rows = sum(1 for ln in f if ln.strip())
            packs.append(
                {
                    "filename": p.name,
                    "pack_name": stats.get("pack_name", p.stem),
                    "license": stats.get("license", "unknown"),
                    "rows": rows,
                    "size_bytes": p.stat().st_size,
                    "size_mb": round(p.stat().st_size / (1024 * 1024), 2),
                    "ctx_ratio": stats.get("ctx_ratio"),
                    "avg_out_chars": stats.get("avg_out_chars"),
                    "sha256": sha,
                    "subsources": stats.get("subsources", {}),
                    "domains": stats.get("domains", {}),
                }
            )
            # Reservoir sample ~50 records per pack for PII audit
            with gzip.open(p, "rt", encoding="utf-8") as f:
                local_buf: list[tuple[str, str, str]] = []
                for idx, ln in enumerate(f):
                    if not ln.strip():
                        continue
                    try:
                        obj = json.loads(ln)
                        item = (p.name, str(obj.get("ctx", "")), str(obj.get("out", "")))
                    except Exception:
                        continue
                    if idx < 60:
                        local_buf.append(item)
                    elif rng.random() < 60 / (idx + 1):
                        local_buf[rng.randrange(60)] = item
                all_sample_pool.extend(local_buf)

        elif p.is_file() and p.name.endswith(".tsv.gz"):
            stats_p = Path(str(p) + ".stats.json")
            stats = json.loads(stats_p.read_text(encoding="utf-8")) if stats_p.is_file() else {}
            sha = stats.get("sha256") or sha256_file(p)
            lexicons.append(
                {
                    "filename": p.name,
                    "entries": stats.get("entries", 0),
                    "unique_words": stats.get("unique_words", 0),
                    "size_bytes": p.stat().st_size,
                    "size_mb": round(p.stat().st_size / (1024 * 1024), 2),
                    "sha256": sha,
                    "domains": stats.get("domains", {}),
                }
            )
        elif p.is_file() and p.name.endswith(".txt"):
            raw_inputs.append(
                {
                    "filename": p.name,
                    "size_bytes": p.stat().st_size,
                    "sha256": sha256_file(p),
                }
            )

    rng.shuffle(all_sample_pool)
    audit_batch = all_sample_pool[: args.audit_samples]
    pii_hits = []
    spam_hits = []
    low_cjk_hits = []
    for fname, ctx, out in audit_batch:
        comb = f"{ctx} {out}"
        if SECRET_OR_PII_RE.search(comb):
            pii_hits.append({"file": fname, "out": out[:60]})
        if SPAM_PHRASE_RE.search(comb):
            spam_hits.append({"file": fname, "out": out[:60]})
        if not out or len(CJK_RE.findall(out)) < 2:
            low_cjk_hits.append({"file": fname, "out": out[:60]})

    # Query Drive v1_general + phase3_shards metadata
    drive_shards = {}
    for subdir in ("dataset_shards", "phase3_shards") if args.rclone_root else ():
        remote = f"{args.rclone_root.rstrip('/')}/{subdir}"
        try:
            out_txt = subprocess.check_output(
                ["rclone", "lsjson", remote], text=True, stderr=subprocess.DEVNULL
            )
            items = json.loads(out_txt)
            pq_items = [x for x in items if x.get("Name", "").endswith(".parquet")]
            drive_shards[subdir] = {
                "remote": remote,
                "parquet_files": len(pq_items),
                "total_size_mb": round(sum(int(x.get("Size", 0)) for x in pq_items) / (1024 * 1024), 2),
            }
        except Exception as e:
            drive_shards[subdir] = {"error": str(e)}

    total_cleaned_rows = sum(int(x["rows"]) for x in packs)
    total_lex_entries = sum(int(x["entries"]) for x in lexicons)
    total_disk_mb = round(
        sum(x["size_bytes"] for x in packs) / (1024 * 1024)
        + sum(x["size_bytes"] for x in lexicons) / (1024 * 1024),
        2,
    )

    inventory = {
        "generated_utc": datetime.now(timezone.utc).isoformat(),
        "corpus_dir": str(cdir),
        "summary": {
            "cleaned_packs_count": len(packs),
            "cleaned_packs_total_rows": total_cleaned_rows,
            "lexicons_count": len(lexicons),
            "lexicon_total_entries": total_lex_entries,
            "local_compressed_mb": total_disk_mb,
            "drive_v1_general_samples_known": 11519263,
        },
        "hygiene_audit": {
            "sampled": len(audit_batch),
            "pii_or_secret_hits": len(pii_hits),
            "spam_hits": len(spam_hits),
            "low_cjk_hits": len(low_cjk_hits),
            "examples_pii": pii_hits[:5],
            "examples_spam": spam_hits[:5],
        },
        "cleaned_packs": packs,
        "lexicons": lexicons,
        "raw_user_inputs": raw_inputs,
        "local_shard_dirs": local_shard_dirs,
        "drive_base_shards": drive_shards,
    }
    inv_path = cdir / "corpus_inventory.json"
    inv_path.write_text(json.dumps(inventory, ensure_ascii=False, indent=2), encoding="utf-8")
    print(
        f"[INVENTORY DONE] packs={len(packs)} rows={total_cleaned_rows:,} | "
        f"lex={total_lex_entries:,} | size={total_disk_mb} MB | "
        f"audit({len(audit_batch)}): pii={len(pii_hits)} spam={len(spam_hits)} low_cjk={len(low_cjk_hits)}",
        flush=True,
    )


if __name__ == "__main__":
    main()
