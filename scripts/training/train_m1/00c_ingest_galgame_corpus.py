#!/usr/bin/env python3
"""Ingest & clean user-supplied Galgame corpora under `corpus/` into `galgame_corpus.jsonl.gz`.

Supports raw script formats such as `star_stair.txt` (`speaker: line`, `(旁白): ...`, literal `\\n`,
fullwidth `\\u3000`, inline tags like `<dash=2>`) as well as plain UTF-8 text or `.jsonl`/`.jsonl.gz`
files under `corpus/` (or `corpus/galgame/`). Preserves sequential dialogue context via `common_clean.py`.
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

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if SCRIPT_DIR not in sys.path:
    sys.path.insert(0, SCRIPT_DIR)

from common_clean import CJK_RE, PackWriter, clean_text_block, extract_pairs_from_text

# Skip known metadata/non-raw files inside `corpus/`
SKIP_NAMES = {
    "corpus_inventory.json",
    "sha256sums.txt",
    "readme.md",
}
SKIP_PREFIXES = ("val_", "holdout_")
METADATA_LINE_RE = re.compile(
    r"^(?:Arg\d+|Script|Title|Version|Lang|Language|合并的文本文件|生成时间|合并文件数量)\s*[:：]?.*$|^[;*]\s*.*",
    re.IGNORECASE,
)
SCENE_HDR_RE = re.compile(r"^(?:={2,}.*={2,}|={4,}|-{4,}|;\s*Scene\b.*|文件\s+\d+/\d+\s*[:：].*)$", re.IGNORECASE)
ARTEMIS_RUBY_RE = re.compile(r"\r?\n?[ \t]*ruby[ \t]*\r?\n[^\n]*\r?\n([^\n]+)\r?\n[ \t]*/ruby[ \t]*\r?\n?")
BRACKET_SPEAKER_RE = re.compile(r"^\[[^\]\n]{1,24}\]\s*(?:<\d+>|[:：])?\s*")
PCT_FMT_RE = re.compile(r"^(?:%[A-Za-z0-9_]+;\s*)+")
EM_DASH_RUN_RE = re.compile(r"[─―]{2,}")
SPEAKER_PREFIX_RE = re.compile(r"^(?:[(（][^()（）]{1,20}[)）]|[^:：\n]{1,24})[:：]\s*")
INLINE_TAG_RE = re.compile(r"<[^>\n]{1,40}>")
DOTS_ONLY_RE = re.compile(r"^[・…\.。、\-\s~～]+$")


def discover_raw_files(corpus_dir: Path) -> tuple[list[Path], list[Path]]:
    """Return `(all_raw_files, top_level_txt_to_archive)` avoiding duplicate names."""
    all_files: dict[str, Path] = {}
    top_txt: list[Path] = []
    archive_dir = corpus_dir / "archive"
    if archive_dir.is_dir():
        for p in sorted(archive_dir.iterdir()):
            if p.is_file() and p.suffix.lower() in {".txt", ".jsonl"}:
                all_files[p.name] = p
    for p in sorted(corpus_dir.iterdir()):
        if p.name in {"legacy", "v4_eval", "archive"}:
            continue
        if p.is_dir():
            if p.name.lower() in {"galgame", "gal", "raw"}:
                for sub in sorted(p.rglob("*")):
                    if sub.is_file() and sub.suffix.lower() in {".txt", ".jsonl", ".json", ".csv"}:
                        all_files[sub.name] = sub
            continue
        low = p.name.lower()
        if low in SKIP_NAMES or low.startswith(SKIP_PREFIXES):
            continue
        if low.endswith(".jsonl.gz") or low.endswith(".tsv.gz") or low.endswith(".stats.json") or low.endswith(".parquet"):
            continue
        if p.suffix.lower() in {".txt", ".jsonl"}:
            all_files[p.name] = p
            if p.suffix.lower() == ".txt":
                top_txt.append(p)
    return [all_files[k] for k in sorted(all_files)], top_txt


def read_full_text_auto(path: Path) -> str:
    raw_bytes = path.read_bytes()
    for enc in ("utf-8-sig", "utf-8", "gb18030", "utf-16"):
        try:
            return raw_bytes.decode(enc)
        except UnicodeDecodeError:
            continue
    return raw_bytes.decode("utf-8", errors="ignore")


def clean_galgame_line(raw_line: str) -> str:
    ln = raw_line.strip()
    if not ln or ln in {"ruby", "/ruby"} or SCENE_HDR_RE.match(ln) or METADATA_LINE_RE.match(ln):
        return ""
    ln = BRACKET_SPEAKER_RE.sub("", ln, count=1).strip()
    ln = PCT_FMT_RE.sub("", ln).strip()
    ln = EM_DASH_RUN_RE.sub("", ln).strip()
    ln = SPEAKER_PREFIX_RE.sub("", ln, count=1).strip()
    ln = ln.replace("\\r\\n", "\n").replace("\\n", "\n").replace("\u3000", " ")
    ln = INLINE_TAG_RE.sub("", ln).strip()
    if not ln or DOTS_ONLY_RE.match(ln):
        return ""
    if len(CJK_RE.findall(ln)) < 2:
        return ""
    return clean_text_block(ln, max_chars=240, use_opencc=True)


def ingest_file(path: Path, writer: PackWriter) -> tuple[int, int]:
    subsource = f"galgame_{path.stem}"
    lines_read = 0
    written_before = writer.total_rows

    if path.suffix.lower() == ".jsonl":
        for ln in read_full_text_auto(path).splitlines():
            ln = ln.strip()
            if not ln:
                continue
            lines_read += 1
            try:
                obj = json.loads(ln)
            except Exception:
                continue
            ctx = clean_text_block(str(obj.get("ctx", "")), max_chars=128)
            out = clean_galgame_line(str(obj.get("out") or obj.get("text") or obj.get("line") or ""))
            if not out:
                continue
            writer.write_many(extract_pairs_from_text(ctx, out, domain="galgame", subsource=subsource, max_pairs=8))
        return lines_read, writer.total_rows - written_before

    full_text = ARTEMIS_RUBY_RE.sub(r"\1", read_full_text_auto(path))
    prev_ctx = ""
    for raw_ln in full_text.splitlines():
        lines_read += 1
        if SCENE_HDR_RE.match(raw_ln.strip()):
            prev_ctx = ""
            continue
        cleaned = clean_galgame_line(raw_ln)
        if not cleaned:
            continue
        writer.write_many(extract_pairs_from_text(prev_ctx, cleaned, domain="galgame", subsource=subsource, max_pairs=8))
        sep = "。" if (prev_ctx and prev_ctx[-1] not in "，。！？；：,.!?;:") else ""
        prev_ctx = (prev_ctx + sep + cleaned)[-128:]
    return lines_read, writer.total_rows - written_before


def main() -> None:
    ap = argparse.ArgumentParser(description="Ingest user-dropped Galgame corpora from `corpus/`.")
    ap.add_argument("--corpus_dir", default=str(Path(__file__).resolve().parents[3] / "corpus"))
    ap.add_argument("--out", default="")
    ap.add_argument("--rclone_dst", default="")
    ap.add_argument("--no_archive_raw", action="store_true")
    args = ap.parse_args()

    corpus_dir = Path(args.corpus_dir)
    out_path = Path(args.out) if args.out else corpus_dir / "galgame_corpus.jsonl.gz"
    raw_files, top_txt = discover_raw_files(corpus_dir)
    if not raw_files:
        print(f"[GALGAME] No raw .txt/.jsonl files found in {corpus_dir}; skipping.", flush=True)
        return

    writer = PackWriter(out_path, pack_name="galgame_corpus", license_info="user_local_galgame_corpus", max_rows=2_000_000)
    for rf in raw_files:
        n_lines, n_added = ingest_file(rf, writer)
        print(f"  [GALGAME] {rf.name:<28} lines={n_lines:,} -> +{n_added:,} clean pairs", flush=True)

    stats = writer.close()
    print(
        f"[GALGAME DONE] {out_path.name}: rows={stats['rows']:,} ctx_ratio={stats['ctx_ratio']} "
        f"avg_chars={stats['avg_out_chars']} size={stats['size_mb']} MB sha256={stats['sha256'][:16]}...",
        flush=True,
    )

    if not args.no_archive_raw and top_txt:
        archive_dir = corpus_dir / "archive"
        archive_dir.mkdir(parents=True, exist_ok=True)
        for src in top_txt:
            dst = archive_dir / src.name
            src.replace(dst)
        print(f"[GALGAME ARCHIVE] Moved {len(top_txt)} raw .txt files -> {archive_dir}", flush=True)

    if args.rclone_dst:
        for p in (out_path, Path(str(out_path) + ".stats.json")):
            dst = f"{args.rclone_dst.rstrip('/')}/{p.name}"
            subprocess.run(["rclone", "copyto", str(p), dst, "--retries=5"], check=True)
        print(f"[GALGAME SYNC] Uploaded -> {args.rclone_dst}/{out_path.name}", flush=True)


if __name__ == "__main__":
    main()
