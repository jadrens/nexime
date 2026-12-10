#!/usr/bin/env python3
"""Local Training Run Archiver for NexIME ("每次训练的时候本地都要留档").

Creates an immutable timestamped archive under `models/archives/<YYYYMMDD_HHMMSS>_<variant_id>/`,
mirrors latest variant artifacts to `models/v4/<variant_id>/`, verifies all SHA-256 checksums,
and updates `models/archives/ARCHIVE_INDEX.jsonl` and `models/archives/ARCHIVE_INDEX.md`.
"""

from __future__ import annotations

import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
from typing import Any


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            chunk = f.read(8 * 1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def verify_sha256sums(directory: Path) -> list[dict[str, Any]]:
    sha_file = directory / "SHA256SUMS.txt"
    if not sha_file.is_file():
        raise FileNotFoundError(f"Missing {sha_file}")
    verified: list[dict[str, Any]] = []
    for ln in sha_file.read_text(encoding="utf-8").splitlines():
        ln = ln.strip()
        if not ln:
            continue
        expected, fname = ln.split(None, 1)
        fname = fname.strip()
        fpath = directory / fname
        if not fpath.is_file():
            raise FileNotFoundError(f"Missing quantized model listed in SHA256SUMS.txt: {fpath}")
        actual = sha256_file(fpath)
        if actual != expected:
            raise RuntimeError(f"SHA256 mismatch for {fpath}: expected={expected}, actual={actual}")
        verified.append(
            {
                "filename": fname,
                "size_mb": round(fpath.stat().st_size / (1024 * 1024), 2),
                "sha256": actual,
            }
        )
    return verified


def git_head_sha(repo_root: Path) -> str:
    try:
        return subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=str(repo_root), text=True).strip()
    except Exception:
        return "unknown"


def main() -> None:
    ap = argparse.ArgumentParser(description="Verify & locally archive a completed NexIME training run.")
    ap.add_argument("--variant_id", required=True)
    ap.add_argument("--series", default="M1", help="Model series subdir under models/ (default: M1)")
    ap.add_argument("--staging_dir", required=True, help="Directory holding downloaded GGUFs, logs, manifests, eval_report")
    ap.add_argument("--repo_root", default=str(Path(__file__).resolve().parents[3]))
    ap.add_argument("--corpora_dir", default="")
    ap.add_argument("--eval_dir", default="")
    ap.add_argument("--gpu_name", default="unknown")
    ap.add_argument("--notes", default="")
    args = ap.parse_args()

    repo_root = Path(args.repo_root)
    staging = Path(args.staging_dir)
    corpora_dir = Path(args.corpora_dir) if args.corpora_dir else repo_root / "models" / "corpus"
    if args.eval_dir:
        eval_dir = Path(args.eval_dir)
    elif (corpora_dir / "M1_eval").is_dir():
        eval_dir = corpora_dir / "M1_eval"
    else:
        eval_dir = corpora_dir / "v4_eval"

    ts_tag = datetime.now(timezone.utc).strftime("%Y%m%d_%H%M%S")
    run_id = f"{ts_tag}_{args.variant_id}"
    archive_dir = repo_root / "models" / "archives" / run_id
    latest_dir = repo_root / "models" / args.series / args.variant_id
    archive_dir.mkdir(parents=True, exist_ok=True)
    latest_dir.mkdir(parents=True, exist_ok=True)

    # Copy all downloaded run outputs into archive_dir & latest_dir
    for item in staging.iterdir():
        dst_a = archive_dir / item.name
        dst_l = latest_dir / item.name
        if item.is_dir():
            shutil.copytree(item, dst_a, dirs_exist_ok=True)
            shutil.copytree(item, dst_l, dirs_exist_ok=True)
        else:
            shutil.copy2(item, dst_a)
            shutil.copy2(item, dst_l)

    # Snapshot training scripts
    scripts_src = repo_root / "scripts" / "training" / "train_m1"
    if scripts_src.is_dir():
        shutil.copytree(scripts_src, archive_dir / "scripts_snapshot", dirs_exist_ok=True)
    v3_utils = repo_root / "scripts" / "training" / "train_v3" / "pinyin_v3_utils.py"
    if v3_utils.is_file():
        shutil.copy2(v3_utils, archive_dir / "scripts_snapshot" / "pinyin_v3_utils.py")

    # Snapshot eval dir if present
    if eval_dir.is_dir():
        shutil.copytree(eval_dir, archive_dir / "M1_eval_snapshot", dirs_exist_ok=True)

    # Verify SHA256 checksums on archived GGUFs
    verified_ggufs = verify_sha256sums(archive_dir)
    _ = verify_sha256sums(latest_dir)

    # Read metadata if present
    dataset_manifest = {}
    for cand in ("MANIFEST_M1_DONE.json", "MANIFEST_V4_DONE.json", "dataset_manifest.json"):
        p = archive_dir / cand
        if p.is_file():
            dataset_manifest = json.loads(p.read_text(encoding="utf-8"))
            break

    eval_report = {}
    for p in archive_dir.glob("eval_report_*.json"):
        eval_report = json.loads(p.read_text(encoding="utf-8"))
        break

    inv_sha = sha256_file(corpora_dir / "corpus_inventory.json") if (corpora_dir / "corpus_inventory.json").is_file() else ""

    archive_meta = {
        "run_id": run_id,
        "variant_id": args.variant_id,
        "archived_utc": datetime.now(timezone.utc).isoformat(),
        "git_sha": git_head_sha(repo_root),
        "gpu_name": args.gpu_name,
        "corpus_inventory_sha256": inv_sha,
        "total_samples": dataset_manifest.get("total_samples", 0),
        "track": dataset_manifest.get("track", eval_report.get("track", "")),
        "typo_rate": dataset_manifest.get("typo_rate", 0.05),
        "verified_ggufs": verified_ggufs,
        "slices_summary": {
            k: {"top1": v.get("exact_top1_pct"), "char_acc": v.get("char_acc_pct")}
            for k, v in eval_report.get("slices", {}).items()
        },
        "archive_dir": str(archive_dir),
        "latest_dir": str(latest_dir),
        "notes": args.notes,
    }
    (archive_dir / "archive_manifest.json").write_text(
        json.dumps(archive_meta, ensure_ascii=False, indent=2), encoding="utf-8"
    )

    index_jsonl = repo_root / "models" / "archives" / "ARCHIVE_INDEX.jsonl"
    with open(index_jsonl, "a", encoding="utf-8") as f:
        f.write(json.dumps(archive_meta, ensure_ascii=False) + "\n")

    # Regenerate ARCHIVE_INDEX.md
    rows = [json.loads(ln) for ln in index_jsonl.read_text(encoding="utf-8").splitlines() if ln.strip()]
    md_lines = [
        "# NexIME Local Training Archive Index\n",
        "| Run ID | Variant | Samples | GPU | Key Slices (`tg_5pct` / `ov_5pct` / `dom_5pct`) | GGUFs Verified | Path |",
        "|---|---|---:|---|---|---:|---|",
    ]
    for r in rows:
        sl = r.get("slices_summary", {})
        tg5 = sl.get("tg_5pct", {}).get("top1", "-")
        ov5 = sl.get("overall_5pct", {}).get("top1", "-")
        dm5 = sl.get("domain_5pct", {}).get("top1", "-")
        md_lines.append(
            f"| `{r['run_id']}` | `{r['variant_id']}` | {r.get('total_samples', 0):,} | "
            f"{r.get('gpu_name', '')} | {tg5}% / {ov5}% / {dm5}% | {len(r.get('verified_ggufs', []))} | "
            f"`{r['archive_dir']}` |"
        )
    (repo_root / "models" / "archives" / "ARCHIVE_INDEX.md").write_text("\n".join(md_lines) + "\n", encoding="utf-8")
    print(f"[ARCHIVE DONE] Verified {len(verified_ggufs)} GGUFs -> {archive_dir} & {latest_dir}", flush=True)


if __name__ == "__main__":
    main()
