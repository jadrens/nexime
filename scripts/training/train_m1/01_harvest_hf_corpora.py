#!/usr/bin/env python3
"""High-throughput permissive HuggingFace Chinese corpus harvester for NexIME v4.

Designed to run on a Colab High-RAM VM (fast multi-Gbps download, zero local disk bloat):
- Streams/downloads verified permissive datasets (`Apache-2.0`, `MIT`, `CC0`, `CC-BY`, `ODC-By`, `MPL-2.0`),
- Normalizes Traditional->Simplified via OpenCC `t2s`, scrubs PII/secrets/spam,
- Slices into 8 modular `.jsonl.gz` packs under `--out_dir` (resumable per-pack),
- Deletes raw HF temporary downloads immediately after each pack finishes,
- Writes `corpus_inventory.json` with exact row counts, licenses, SHA-256s, and subsource stats.
"""

from __future__ import annotations

import argparse
from concurrent.futures import ProcessPoolExecutor
import csv
import fcntl
import gzip
import io
import json
import os
from pathlib import Path
import random
import re
import shutil
import subprocess
import sys
import time
import urllib.request
from typing import Any, Iterator

import pyarrow.parquet as pq
import zstandard as zstd
from huggingface_hub import HfApi, hf_hub_download

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, SCRIPT_DIR)

from common_clean import CJK_RE, PackWriter, clean_text_block, extract_pairs_from_text

csv.field_size_limit(10 * 1024 * 1024)

SRT_IDX_RE = re.compile(r"^\d+$")
SRT_TS_RE = re.compile(r"\d{2}:\d{2}:\d{2}[,\.]\d{2,3}\s*-->\s*\d{2}:\d{2}:\d{2}")
ASS_TAG_RE = re.compile(r"\{[^}]*\}")


def parse_subtitle_lines(raw_text: str) -> list[str]:
    """Extract clean Chinese spoken lines from `.srt` or `.ass`/`.ssa` subtitle file payloads."""
    if not raw_text:
        return []
    lines_out: list[str] = []
    for raw_ln in raw_text.replace("\r", "").splitlines():
        ln = raw_ln.strip()
        if not ln or SRT_IDX_RE.match(ln) or SRT_TS_RE.search(ln):
            continue
        if ln.startswith(("[", "Format:", "Style:", "Comment:", "Title:", "ScriptType:")):
            continue
        if ln.startswith("Dialogue:"):
            parts = ln.split(",", 9)
            if len(parts) < 10:
                continue
            ln = parts[9]
        ln = ASS_TAG_RE.sub("", ln).replace("\\N", " ").replace("\\n", " ").strip()
        if not CJK_RE.search(ln):
            continue
        cl = clean_text_block(ln, max_chars=120)
        if cl and (not lines_out or cl != lines_out[-1]):
            lines_out.append(cl)
    return lines_out


def list_repo_files_safe(api: HfApi, repo_id: str) -> list[str]:
    try:
        return api.list_repo_files(repo_id=repo_id, repo_type="dataset")
    except Exception as exc:
        print(f"  [HF WARN] list_repo_files failed for {repo_id}: {exc}", flush=True)
        return []


def iter_parquet_rows(path: str, batch_size: int = 8192) -> Iterator[dict[str, Any]]:
    pf = pq.ParquetFile(path)
    for batch in pf.iter_batches(batch_size=batch_size):
        for row in batch.to_pylist():
            yield row


def iter_jsonl_any(path: str) -> Iterator[dict[str, Any]]:
    if path.endswith(".zst"):
        with open(path, "rb") as fh:
            dctx = zstd.ZstdDecompressor()
            with dctx.stream_reader(fh) as reader:
                text_stream = io.TextIOWrapper(reader, encoding="utf-8", errors="replace")
                for ln in text_stream:
                    ln = ln.strip()
                    if ln:
                        try:
                            yield json.loads(ln)
                        except Exception:
                            continue
    elif path.endswith(".gz"):
        with gzip.open(path, "rt", encoding="utf-8", errors="replace") as f:
            for ln in f:
                ln = ln.strip()
                if ln:
                    try:
                        yield json.loads(ln)
                    except Exception:
                        continue
    else:
        with open(path, "r", encoding="utf-8", errors="replace") as f:
            first = f.read(2)
            f.seek(0)
            if first.startswith("["):
                try:
                    data = json.load(f)
                    if isinstance(data, list):
                        for item in data:
                            if isinstance(item, dict):
                                yield item
                        return
                except Exception:
                    f.seek(0)
            for ln in f:
                ln = ln.strip()
                if ln:
                    try:
                        yield json.loads(ln)
                    except Exception:
                        continue


def dl_hf_file(repo_id: str, filename: str, tmp_dir: Path) -> str | None:
    try:
        return hf_hub_download(
            repo_id=repo_id,
            filename=filename,
            repo_type="dataset",
            local_dir=str(tmp_dir),
        )
    except Exception as exc:
        print(f"  [HF WARN] download failed {repo_id}/{filename}: {exc}", flush=True)
        return None


def clear_dir(d: Path) -> None:
    if d.exists():
        shutil.rmtree(d, ignore_errors=True)
    d.mkdir(parents=True, exist_ok=True)


def extract_text_field(row: dict[str, Any], keys: tuple[str, ...]) -> str:
    for k in keys:
        v = row.get(k)
        if isinstance(v, str) and v.strip():
            return v
    return ""


def pack_already_done(out_path: Path) -> dict[str, Any] | None:
    stats_path = Path(str(out_path) + ".stats.json")
    if out_path.is_file() and out_path.stat().st_size > 1000 and stats_path.is_file():
        try:
            return json.loads(stats_path.read_text(encoding="utf-8"))
        except Exception:
            return None
    return None


# ---------------------------------------------------------------------------
# Pack 1: BAAI IndustryCorpus2 (Apache-2.0, 12 curated high-value domains)
# ---------------------------------------------------------------------------
def build_pack_baai_industry2(api: HfApi, out_dir: Path, tmp_dir: Path, rng: random.Random, max_rows: int) -> dict[str, Any]:
    out_path = out_dir / "hf_baai_industry2.jsonl.gz"
    done = pack_already_done(out_path)
    if done:
        print(f"[SKIP] {out_path.name} already done ({done['rows']:,} rows)", flush=True)
        return done

    repos = [
        ("BAAI/IndustryCorpus2_medicine_health_psychology_traditional_chinese_medicine", "medical", 320_000, 3),
        ("BAAI/IndustryCorpus2_computer_communication", "tech_cs", 300_000, 3),
        ("BAAI/IndustryCorpus2_artificial_intelligence_machine_learning", "tech_ai", 280_000, 3),
        ("BAAI/IndustryCorpus2_computer_programming_code", "tech_code", 250_000, 3),
        ("BAAI/IndustryCorpus2_finance_economics", "finance", 280_000, 3),
        ("BAAI/IndustryCorpus2_law_judiciary", "law", 260_000, 3),
        ("BAAI/IndustryCorpus2_news_media", "news", 260_000, 2),
        ("BAAI/IndustryCorpus2_subject_education_education", "education", 260_000, 2),
        ("BAAI/IndustryCorpus2_tourism_geography", "geo", 240_000, 2),
        ("BAAI/IndustryCorpus2_literature_emotion", "literature", 240_000, 2),
        ("BAAI/IndustryCorpus2_technology_scientific_research", "stem", 220_000, 3),
        ("BAAI/IndustryCorpus2_film_entertainment", "entertainment", 200_000, 2),
    ]
    writer = PackWriter(out_path, "hf_baai_industry2", "Apache-2.0", max_rows=max_rows)
    for repo_id, dom, quota, n_shards in repos:
        if writer.full():
            break
        clear_dir(tmp_dir)
        files = [f for f in list_repo_files_safe(api, repo_id) if f.startswith("chinese/high/") and f.endswith(".parquet")]
        if not files:
            files = [f for f in list_repo_files_safe(api, repo_id) if f.startswith("chinese/") and f.endswith(".parquet")]
        if not files:
            continue
        rng.shuffle(files)
        picked = files[:n_shards]
        repo_added = 0
        for fn in picked:
            if repo_added >= quota or writer.full():
                break
            lp = dl_hf_file(repo_id, fn, tmp_dir)
            if not lp:
                continue
            try:
                for row in iter_parquet_rows(lp):
                    txt = extract_text_field(row, ("text", "content", "document"))
                    cleaned = clean_text_block(txt, max_chars=900)
                    if not cleaned:
                        continue
                    pairs = extract_pairs_from_text("", cleaned, f"industry_{dom}", repo_id.split("/")[-1], max_pairs=8)
                    repo_added += writer.write_many(pairs)
                    if repo_added >= quota or writer.full():
                        break
            except Exception as exc:
                print(f"  [WARN] {repo_id}/{fn}: {exc}", flush=True)
            finally:
                Path(lp).unlink(missing_ok=True)
        print(f"  [BAAI] {dom:<14} -> +{repo_added:,} (total={writer.total_rows:,})", flush=True)
    clear_dir(tmp_dir)
    return writer.close()


# ---------------------------------------------------------------------------
# Pack 2: Open Web & Educational Knowledge (Apache-2.0)
# ---------------------------------------------------------------------------
def build_pack_web_knowledge(api: HfApi, out_dir: Path, tmp_dir: Path, rng: random.Random, max_rows: int) -> dict[str, Any]:
    out_path = out_dir / "hf_web_knowledge.jsonl.gz"
    done = pack_already_done(out_path)
    if done:
        print(f"[SKIP] {out_path.name} already done ({done['rows']:,} rows)", flush=True)
        return done

    writer = PackWriter(out_path, "hf_web_knowledge", "Apache-2.0", max_rows=max_rows)
    specs = [
        ("opencsg/Fineweb-Edu-Chinese-V2.1", "web_edu", 950_000, 4),
        ("Morton-Li/ChineseWebText2.0-HighQuality", "web_hq", 950_000, 6),
    ]
    for repo_id, dom, quota, n_shards in specs:
        clear_dir(tmp_dir)
        files = [f for f in list_repo_files_safe(api, repo_id) if f.endswith(".parquet")]
        if not files:
            continue
        rng.shuffle(files)
        added = 0
        for fn in files[:n_shards]:
            if added >= quota or writer.full():
                break
            lp = dl_hf_file(repo_id, fn, tmp_dir)
            if not lp:
                continue
            try:
                for row in iter_parquet_rows(lp):
                    txt = extract_text_field(row, ("text", "content", "document"))
                    cleaned = clean_text_block(txt, max_chars=900)
                    if not cleaned:
                        continue
                    added += writer.write_many(extract_pairs_from_text("", cleaned, dom, repo_id, max_pairs=8))
                    if added >= quota or writer.full():
                        break
            except Exception as exc:
                print(f"  [WARN] {repo_id}/{fn}: {exc}", flush=True)
            finally:
                Path(lp).unlink(missing_ok=True)
        print(f"  [WEB] {repo_id} -> +{added:,}", flush=True)
    clear_dir(tmp_dir)
    return writer.close()


# ---------------------------------------------------------------------------
# Pack 3: Zhihu QA + Baike QA + Baidu Baike (ODC-By / Apache-2.0 / MIT)
# ---------------------------------------------------------------------------
def build_pack_qa_baike(api: HfApi, out_dir: Path, tmp_dir: Path, rng: random.Random, max_rows: int) -> dict[str, Any]:
    out_path = out_dir / "hf_qa_baike.jsonl.gz"
    done = pack_already_done(out_path)
    if done:
        print(f"[SKIP] {out_path.name} already done ({done['rows']:,} rows)", flush=True)
        return done

    writer = PackWriter(out_path, "hf_qa_baike", "ODC-By + Apache-2.0 + MIT", max_rows=max_rows)

    # 3a. fasffaff/baike_qa (Apache-2.0)
    clear_dir(tmp_dir)
    lp = dl_hf_file("fasffaff/baike_qa", "baike_qa_train.json", tmp_dir)
    if lp:
        added = 0
        for row in iter_jsonl_any(lp):
            q = clean_text_block(extract_text_field(row, ("title", "question", "desc")), max_chars=128)
            a = clean_text_block(extract_text_field(row, ("answer", "reply", "output")), max_chars=600)
            if q and a:
                added += writer.write_many(extract_pairs_from_text(q, a, "qa_baike", "baike_qa", max_pairs=6))
            if added >= 600_000 or writer.full():
                break
        print(f"  [QA] baike_qa -> +{added:,}", flush=True)

    # 3b. mohamedah/baidu_baike (MIT)
    clear_dir(tmp_dir)
    lp = dl_hf_file("mohamedah/baidu_baike", "baike.csv", tmp_dir)
    if lp and not writer.full():
        added = 0
        try:
            with open(lp, "r", encoding="utf-8", errors="replace") as f:
                reader = csv.DictReader(f)
                for row in reader:
                    title = clean_text_block(extract_text_field(row, ("title", "name", "word", "entry")), max_chars=80)
                    body = clean_text_block(extract_text_field(row, ("summary", "content", "desc", "text", "value")), max_chars=700)
                    if body:
                        added += writer.write_many(extract_pairs_from_text(title, body, "baike", "baidu_baike", max_pairs=6))
                    if added >= 600_000 or writer.full():
                        break
        except Exception as exc:
            print(f"  [WARN] baidu_baike: {exc}", flush=True)
        print(f"  [QA] baidu_baike -> +{added:,}", flush=True)

    # 3c. KrisTHL181/zhihu-qa (ODC-By) - pick data/answer files
    if not writer.full():
        clear_dir(tmp_dir)
        files = list_repo_files_safe(api, "KrisTHL181/zhihu-qa")
        data_files = [f for f in files if f.endswith((".jsonl.zst", ".jsonl.gz", ".jsonl", ".parquet")) and "meta/" not in f]
        rng.shuffle(data_files)
        added = 0
        for fn in data_files[:8]:
            if added >= 700_000 or writer.full():
                break
            lp = dl_hf_file("KrisTHL181/zhihu-qa", fn, tmp_dir)
            if not lp:
                continue
            try:
                it = iter_parquet_rows(lp) if lp.endswith(".parquet") else iter_jsonl_any(lp)
                for row in it:
                    q = clean_text_block(extract_text_field(row, ("title", "question", "question_title")), max_chars=128)
                    a = clean_text_block(extract_text_field(row, ("content", "answer", "text", "excerpt")), max_chars=800)
                    if a:
                        added += writer.write_many(extract_pairs_from_text(q, a, "zhihu_qa", "kristhl_zhihu", max_pairs=8))
                    if added >= 700_000 or writer.full():
                        break
            except Exception as exc:
                print(f"  [WARN] zhihu-qa/{fn}: {exc}", flush=True)
            finally:
                Path(lp).unlink(missing_ok=True)
        print(f"  [QA] zhihu-qa -> +{added:,}", flush=True)

    clear_dir(tmp_dir)
    return writer.close()


# ---------------------------------------------------------------------------
# Pack 4: Medical Dialogue (Apache-2.0)
# ---------------------------------------------------------------------------
def build_pack_medical(api: HfApi, out_dir: Path, tmp_dir: Path, max_rows: int) -> dict[str, Any]:
    out_path = out_dir / "hf_medical_dialogue.jsonl.gz"
    done = pack_already_done(out_path)
    if done:
        print(f"[SKIP] {out_path.name} already done ({done['rows']:,} rows)", flush=True)
        return done

    writer = PackWriter(out_path, "hf_medical_dialogue", "Apache-2.0", max_rows=max_rows)
    clear_dir(tmp_dir)
    files = [f for f in list_repo_files_safe(api, "ticoAg/Chinese-medical-dialogue") if f.endswith((".json", ".jsonl", ".parquet"))]
    for fn in files:
        if writer.full():
            break
        lp = dl_hf_file("ticoAg/Chinese-medical-dialogue", fn, tmp_dir)
        if not lp:
            continue
        try:
            it = iter_parquet_rows(lp) if lp.endswith(".parquet") else iter_jsonl_any(lp)
            for row in it:
                q = clean_text_block(extract_text_field(row, ("input", "instruction", "question", "query", "title")), max_chars=128)
                a = clean_text_block(extract_text_field(row, ("output", "answer", "response", "text")), max_chars=700)
                if a:
                    writer.write_many(extract_pairs_from_text(q, a, "medical_dialog", "chinese_medical_dialogue", max_pairs=8))
                if writer.full():
                    break
        except Exception as exc:
            print(f"  [WARN] medical/{fn}: {exc}", flush=True)
        finally:
            Path(lp).unlink(missing_ok=True)
    print(f"  [MEDICAL] -> {writer.total_rows:,} pairs", flush=True)
    clear_dir(tmp_dir)
    return writer.close()


# ---------------------------------------------------------------------------
# Pack 5: News + Law + Judgments (Apache-2.0 + MIT)
# ---------------------------------------------------------------------------
def build_pack_news_law(api: HfApi, out_dir: Path, tmp_dir: Path, rng: random.Random, max_rows: int) -> dict[str, Any]:
    out_path = out_dir / "hf_news_law.jsonl.gz"
    done = pack_already_done(out_path)
    if done:
        print(f"[SKIP] {out_path.name} already done ({done['rows']:,} rows)", flush=True)
        return done

    writer = PackWriter(out_path, "hf_news_law", "Apache-2.0 + MIT", max_rows=max_rows)

    # 5a. Tongjilibo/THUCNews (Apache-2.0, all 14 categories)
    clear_dir(tmp_dir)
    thuc_files = [f for f in list_repo_files_safe(api, "Tongjilibo/THUCNews") if f.endswith(".jsonl")]
    per_cat = max(30_000, 650_000 // max(1, len(thuc_files)))
    for fn in thuc_files:
        if writer.full():
            break
        lp = dl_hf_file("Tongjilibo/THUCNews", fn, tmp_dir)
        if not lp:
            continue
        added = 0
        try:
            for row in iter_jsonl_any(lp):
                title = clean_text_block(extract_text_field(row, ("title", "headline")), max_chars=80)
                body = clean_text_block(extract_text_field(row, ("content", "text", "body")), max_chars=800)
                if title:
                    added += writer.write_many(extract_pairs_from_text("", title, "news", f"thucnews_{fn}", max_pairs=2))
                if body:
                    added += writer.write_many(extract_pairs_from_text(title, body, "news", f"thucnews_{fn}", max_pairs=6))
                if added >= per_cat or writer.full():
                    break
        except Exception as exc:
            print(f"  [WARN] THUCNews/{fn}: {exc}", flush=True)
        finally:
            Path(lp).unlink(missing_ok=True)
    print(f"  [NEWS_LAW] After THUCNews -> {writer.total_rows:,}", flush=True)

    # 5b. twang2218/chinese-law-and-regulations (Apache-2.0)
    clear_dir(tmp_dir)
    law_files = [f for f in list_repo_files_safe(api, "twang2218/chinese-law-and-regulations") if f.startswith("data/") and f.endswith(".parquet")]
    for fn in law_files:
        if writer.full():
            break
        lp = dl_hf_file("twang2218/chinese-law-and-regulations", fn, tmp_dir)
        if not lp:
            continue
        try:
            for row in iter_parquet_rows(lp):
                title = clean_text_block(extract_text_field(row, ("title", "name", "law_name")), max_chars=80)
                body = clean_text_block(extract_text_field(row, ("content", "text", "body")), max_chars=800)
                if body:
                    writer.write_many(extract_pairs_from_text(title, body, "law", "cn_law_regs", max_pairs=8))
                if writer.total_rows >= 900_000 or writer.full():
                    break
        except Exception as exc:
            print(f"  [WARN] law/{fn}: {exc}", flush=True)
        finally:
            Path(lp).unlink(missing_ok=True)

    # 5c. wormtooth/MNBVC-judgment (MIT)
    clear_dir(tmp_dir)
    jm_files = [f for f in list_repo_files_safe(api, "wormtooth/MNBVC-judgment") if f.endswith(".jsonl.gz")]
    rng.shuffle(jm_files)
    for fn in jm_files[:12]:
        if writer.full():
            break
        lp = dl_hf_file("wormtooth/MNBVC-judgment", fn, tmp_dir)
        if not lp:
            continue
        try:
            for row in iter_jsonl_any(lp):
                paras = row.get("段落")
                if isinstance(paras, list):
                    txt = "。".join(str(p.get("内容", "")) for p in paras[:8] if isinstance(p, dict))
                else:
                    txt = extract_text_field(row, ("text", "content", "段落", "全文"))
                cleaned = clean_text_block(txt, max_chars=800)
                if cleaned:
                    writer.write_many(extract_pairs_from_text("", cleaned, "law", "mnbvc_judgment", max_pairs=6))
                if writer.full():
                    break
        except Exception as exc:
            print(f"  [WARN] judgment/{fn}: {exc}", flush=True)
        finally:
            Path(lp).unlink(missing_ok=True)

    clear_dir(tmp_dir)
    return writer.close()


# ---------------------------------------------------------------------------
# Pack 6: Novels, Literature & Tech Blogs (Apache-2.0 + CC0 + MIT)
# ---------------------------------------------------------------------------
def build_pack_novels_lit(api: HfApi, out_dir: Path, tmp_dir: Path, rng: random.Random, max_rows: int) -> dict[str, Any]:
    out_path = out_dir / "hf_novels_lit.jsonl.gz"
    done = pack_already_done(out_path)
    if done:
        print(f"[SKIP] {out_path.name} already done ({done['rows']:,} rows)", flush=True)
        return done

    writer = PackWriter(out_path, "hf_novels_lit", "Apache-2.0 + CC0-1.0 + MIT", max_rows=max_rows)

    # 6a. wdndev/webnovel-chinese (Apache-2.0)
    clear_dir(tmp_dir)
    wn_files = [f for f in list_repo_files_safe(api, "wdndev/webnovel-chinese") if f.endswith(".jsonl")]
    rng.shuffle(wn_files)
    added = 0
    for fn in wn_files[:4]:
        if added >= 650_000 or writer.full():
            break
        lp = dl_hf_file("wdndev/webnovel-chinese", fn, tmp_dir)
        if not lp:
            continue
        try:
            for row in iter_jsonl_any(lp):
                txt = extract_text_field(row, ("text", "content", "body"))
                cleaned = clean_text_block(txt, max_chars=900)
                if cleaned:
                    added += writer.write_many(extract_pairs_from_text("", cleaned, "novel", "webnovel_cn", max_pairs=8))
                if added >= 650_000 or writer.full():
                    break
        except Exception as exc:
            print(f"  [WARN] webnovel/{fn}: {exc}", flush=True)
        finally:
            Path(lp).unlink(missing_ok=True)
    print(f"  [NOVEL] webnovel -> +{added:,}", flush=True)

    # 6b. qhchina/100_top_chinese_novels (Apache-2.0)
    clear_dir(tmp_dir)
    top_files = [f for f in list_repo_files_safe(api, "qhchina/100_top_chinese_novels") if f.endswith(".txt")]
    rng.shuffle(top_files)
    added = 0
    for fn in top_files[:25]:
        if added >= 550_000 or writer.full():
            break
        lp = dl_hf_file("qhchina/100_top_chinese_novels", fn, tmp_dir)
        if not lp:
            continue
        try:
            with open(lp, "r", encoding="utf-8", errors="replace") as f:
                buf = []
                for ln in f:
                    ln = ln.strip()
                    if not ln:
                        continue
                    buf.append(ln)
                    if sum(len(x) for x in buf) >= 400:
                        cleaned = clean_text_block(" ".join(buf), max_chars=800)
                        buf.clear()
                        if cleaned:
                            added += writer.write_many(extract_pairs_from_text("", cleaned, "literature", "top100_novels", max_pairs=8))
                        if added >= 550_000 or writer.full():
                            break
        except Exception as exc:
            print(f"  [WARN] top100/{fn}: {exc}", flush=True)
        finally:
            Path(lp).unlink(missing_ok=True)
    print(f"  [NOVEL] top100 -> +{added:,}", flush=True)

    # 6c. wormtooth/MNBVC-epubs (MIT, prioritize tech blogs like 52pojie / ai-blogs-2022 / epubs)
    clear_dir(tmp_dir)
    ep_files = [f for f in list_repo_files_safe(api, "wormtooth/MNBVC-epubs") if f.endswith(".jsonl.gz")]
    priority_ep = [f for f in ep_files if any(k in f for k in ("52pojie", "ai-blogs", "it-", "aliyun", "csdn", "ruanyf"))]
    other_ep = [f for f in ep_files if f not in priority_ep]
    rng.shuffle(priority_ep)
    rng.shuffle(other_ep)
    for fn in (priority_ep[:20] + other_ep[:10]):
        if writer.full():
            break
        lp = dl_hf_file("wormtooth/MNBVC-epubs", fn, tmp_dir)
        if not lp:
            continue
        try:
            for row in iter_jsonl_any(lp):
                paras = row.get("段落")
                if isinstance(paras, list):
                    txt = "。".join(str(p.get("内容", "")) for p in paras[:8] if isinstance(p, dict))
                else:
                    txt = extract_text_field(row, ("text", "content", "title"))
                cleaned = clean_text_block(txt, max_chars=800)
                if cleaned:
                    dom = "tech_blog" if fn in priority_ep else "literature"
                    writer.write_many(extract_pairs_from_text("", cleaned, dom, "mnbvc_epubs", max_pairs=8))
                if writer.full():
                    break
        except Exception as exc:
            print(f"  [WARN] mnbvc-epubs/{fn}: {exc}", flush=True)
        finally:
            Path(lp).unlink(missing_ok=True)

    clear_dir(tmp_dir)
    return writer.close()


# ---------------------------------------------------------------------------
# Pack 7: Spoken Subtitles + V2EX + Tieba + Weibo (CC / MIT / CC-BY / Apache-2.0)
# ---------------------------------------------------------------------------
def build_pack_subtitles_social(api: HfApi, out_dir: Path, tmp_dir: Path, rng: random.Random, max_rows: int) -> dict[str, Any]:
    out_path = out_dir / "hf_subtitles_social.jsonl.gz"
    done = pack_already_done(out_path)
    if done:
        print(f"[SKIP] {out_path.name} already done ({done['rows']:,} rows)", flush=True)
        return done

    writer = PackWriter(out_path, "hf_subtitles_social", "MIT + CC-BY-4.0 + Apache-2.0", max_rows=max_rows)

    # 7a. chenrm/yyets-subtitles (spoken conversational Chinese from .srt/.ass files!)
    clear_dir(tmp_dir)
    sub_files = [f for f in list_repo_files_safe(api, "chenrm/yyets-subtitles") if f.endswith(".parquet")]
    rng.shuffle(sub_files)
    added = 0
    for fn in sub_files[:8]:
        if added >= 600_000 or writer.full():
            break
        lp = dl_hf_file("chenrm/yyets-subtitles", fn, tmp_dir)
        if not lp:
            continue
        try:
            for row in iter_parquet_rows(lp):
                raw_sub = extract_text_field(row, ("data", "zh", "chinese", "text", "content", "subtitle"))
                spoken = parse_subtitle_lines(raw_sub)
                prev_line = ""
                for cl in spoken:
                    added += writer.write_many(extract_pairs_from_text(prev_line, cl, "spoken_sub", "yyets_subtitles", max_pairs=3))
                    prev_line = cl[-128:]
                    if added >= 600_000 or writer.full():
                        break
                if added >= 600_000 or writer.full():
                    break
        except Exception as exc:
            print(f"  [WARN] yyets/{fn}: {exc}", flush=True)
        finally:
            Path(lp).unlink(missing_ok=True)
    print(f"  [SOCIAL] yyets-subtitles -> +{added:,}", flush=True)

    # 7b. Dialogue-Model-Research-Group/v2ex
    clear_dir(tmp_dir)
    for fn in ("v2ex_context_response.jsonl.gz", "v2ex_conversation.jsonl.gz"):
        if writer.full():
            break
        lp = dl_hf_file("Dialogue-Model-Research-Group/v2ex", fn, tmp_dir)
        if not lp:
            continue
        added = 0
        try:
            for row in iter_jsonl_any(lp):
                conv = row.get("conversation") or row.get("history")
                if isinstance(conv, list) and len(conv) >= 2:
                    prev = ""
                    for turn in conv[:8]:
                        t_s = turn.get("text") or turn.get("content") or str(turn) if isinstance(turn, dict) else str(turn)
                        cl = clean_text_block(t_s, max_chars=300)
                        if cl:
                            added += writer.write_many(extract_pairs_from_text(prev, cl, "tech_forum", "hf_v2ex", max_pairs=4))
                            prev = cl[-128:]
                else:
                    ctx = clean_text_block(extract_text_field(row, ("context", "prompt", "ctx", "input")), max_chars=128)
                    resp = clean_text_block(extract_text_field(row, ("response", "reply", "output", "text")), max_chars=360)
                    if resp:
                        added += writer.write_many(extract_pairs_from_text(ctx, resp, "tech_forum", "hf_v2ex", max_pairs=6))
                if added >= 250_000 or writer.full():
                    break
        except Exception as exc:
            print(f"  [WARN] v2ex/{fn}: {exc}", flush=True)
        finally:
            Path(lp).unlink(missing_ok=True)
        print(f"  [SOCIAL] {fn} -> +{added:,}", flush=True)

    # 7c. Tieba + Weibo
    clear_dir(tmp_dir)
    tb1_files = [f for f in list_repo_files_safe(api, "Orphanage/Baidu_Tieba_KangYaBeiGuo") if f.endswith(".json")]
    rng.shuffle(tb1_files)
    added = 0
    for fn in tb1_files[:40]:
        if added >= 250_000 or writer.full():
            break
        lp = dl_hf_file("Orphanage/Baidu_Tieba_KangYaBeiGuo", fn, tmp_dir)
        if not lp:
            continue
        try:
            for row in iter_jsonl_any(lp):
                title = clean_text_block(extract_text_field(row, ("title", "thread_title")), max_chars=100)
                body = clean_text_block(extract_text_field(row, ("content", "text", "comment")), max_chars=320)
                if body:
                    added += writer.write_many(extract_pairs_from_text(title, body, "tieba", "tieba_kybg", max_pairs=4))
                if added >= 250_000 or writer.full():
                    break
        except Exception:
            pass
        finally:
            Path(lp).unlink(missing_ok=True)
    print(f"  [SOCIAL] tieba_kybg -> +{added:,}", flush=True)

    clear_dir(tmp_dir)
    for fn in ("No_train_validation_split.jsonl",):
        lp = dl_hf_file("Orphanage/Baidu_Tieba_SunXiaochuan", fn, tmp_dir)
        if lp:
            added = 0
            try:
                for row in iter_jsonl_any(lp):
                    txt = clean_text_block(extract_text_field(row, ("text", "content", "title")), max_chars=240)
                    if txt:
                        added += writer.write_many(extract_pairs_from_text("", txt, "tieba", "tieba_sxc", max_pairs=4))
                    if added >= 200_000 or writer.full():
                        break
            except Exception:
                pass
            finally:
                Path(lp).unlink(missing_ok=True)
            print(f"  [SOCIAL] tieba_sxc -> +{added:,}", flush=True)

    clear_dir(tmp_dir)
    wb_files = [f for f in list_repo_files_safe(api, "kuroneko5943/weibo16") if f.endswith(".txt")]
    added = 0
    for fn in wb_files:
        if added >= 200_000 or writer.full():
            break
        lp = dl_hf_file("kuroneko5943/weibo16", fn, tmp_dir)
        if not lp:
            continue
        try:
            with open(lp, "r", encoding="utf-8", errors="replace") as f:
                for ln in f:
                    cl = clean_text_block(ln, max_chars=240)
                    if cl:
                        added += writer.write_many(extract_pairs_from_text("", cl, "weibo", "weibo16", max_pairs=4))
                    if added >= 200_000 or writer.full():
                        break
        except Exception:
            pass
        finally:
            Path(lp).unlink(missing_ok=True)
    print(f"  [SOCIAL] weibo16 -> +{added:,}", flush=True)

    clear_dir(tmp_dir)
    return writer.close()


# ---------------------------------------------------------------------------
# Pack 8: Poetry & Idioms (MIT + MPL-2.0 + GitHub chinese-xinhua/chinese-poetry)
# ---------------------------------------------------------------------------
def build_pack_poetry_idioms(api: HfApi, out_dir: Path, tmp_dir: Path, max_rows: int) -> dict[str, Any]:
    out_path = out_dir / "hf_poetry_idioms.jsonl.gz"
    done = pack_already_done(out_path)
    if done:
        print(f"[SKIP] {out_path.name} already done ({done['rows']:,} rows)", flush=True)
        return done

    writer = PackWriter(out_path, "hf_poetry_idioms", "MIT + MPL-2.0", max_rows=max_rows)
    clear_dir(tmp_dir)

    # 8a. chinese-xinhua idioms + chinese-poetry
    urls = [
        ("idiom", "https://raw.githubusercontent.com/pwxcoo/chinese-xinhua/master/data/idiom.json"),
        ("poem", "https://raw.githubusercontent.com/chinese-poetry/chinese-poetry/master/%E5%85%A8%E5%94%90%E8%AF%97/%E5%94%90%E8%AF%97%E4%B8%89%E7%99%BE%E9%A6%96.json"),
        ("poem", "https://raw.githubusercontent.com/chinese-poetry/chinese-poetry/master/%E5%AE%8B%E8%AF%8D/%E5%AE%8B%E8%AF%8D%E4%B8%89%E7%99%BE%E9%A6%96.json"),
        ("poem", "https://raw.githubusercontent.com/chinese-poetry/chinese-poetry/master/%E8%AF%97%E7%BB%8F/shijing.json"),
        ("poem", "https://raw.githubusercontent.com/chinese-poetry/chinese-poetry/master/%E6%A5%9A%E8%BE%9E/chuci.json"),
        ("poem", "https://raw.githubusercontent.com/chinese-poetry/chinese-poetry/master/%E5%85%A8%E5%94%90%E8%AF%97/poet.tang.0.json"),
        ("poem", "https://raw.githubusercontent.com/chinese-poetry/chinese-poetry/master/%E5%85%A8%E5%94%90%E8%AF%97/poet.song.0.json"),
    ]
    for kind, u in urls:
        if writer.full():
            break
        try:
            req = urllib.request.Request(u, headers={"User-Agent": "NexIME-V4/1.0"})
            with urllib.request.urlopen(req, timeout=30) as r:
                data = json.loads(r.read().decode("utf-8"))
            if kind == "idiom":
                for row in data:
                    w = clean_text_block(str(row.get("word", "")), max_chars=24)
                    if w and 4 <= len(w) <= 8:
                        writer.write_record({"ctx": "", "out": w, "domain": "idiom", "kind": "idiom", "subsource": "xinhua_idiom"})
                        ex = clean_text_block(str(row.get("example", "")), max_chars=200)
                        if ex and w in ex:
                            idx = ex.find(w)
                            ctx = ex[max(0, idx - 40) : idx].strip()
                            if len(ctx) >= 2:
                                writer.write_record({"ctx": ctx, "out": w, "domain": "idiom", "kind": "idiom", "subsource": "xinhua_idiom"})
            else:
                for row in data:
                    paras = row.get("paragraphs") or row.get("content") or []
                    if isinstance(paras, str):
                        paras = [paras]
                    txt = clean_text_block("。".join(str(x) for x in paras), max_chars=400)
                    if txt:
                        writer.write_many(extract_pairs_from_text("", txt, "poetry", "chinese_poetry", max_pairs=8))
        except Exception as exc:
            print(f"  [WARN] poetry url {u}: {exc}", flush=True)

    # 8b. Iess/chinese_modern_poetry (MIT)
    for fn in ("chinese_poems.jsonl",):
        lp = dl_hf_file("Iess/chinese_modern_poetry", fn, tmp_dir)
        if lp:
            try:
                for row in iter_jsonl_any(lp):
                    txt = clean_text_block(extract_text_field(row, ("content", "text", "poem")), max_chars=400)
                    if txt:
                        writer.write_many(extract_pairs_from_text("", txt, "poetry", "modern_poetry", max_pairs=6))
                    if writer.full():
                        break
            except Exception:
                pass
            finally:
                Path(lp).unlink(missing_ok=True)

    # 8c. byj233/ChinesePoetryLibrary (MPL-2.0)
    lib_files = [f for f in list_repo_files_safe(api, "byj233/ChinesePoetryLibrary") if f.endswith(".json") and "author" not in f]
    for fn in lib_files[:4]:
        if writer.full():
            break
        lp = dl_hf_file("byj233/ChinesePoetryLibrary", fn, tmp_dir)
        if not lp:
            continue
        try:
            for row in iter_jsonl_any(lp):
                txt = clean_text_block(extract_text_field(row, ("content", "paragraphs", "text")), max_chars=400)
                if txt:
                    writer.write_many(extract_pairs_from_text("", txt, "poetry", "poetry_lib", max_pairs=6))
                if writer.full():
                    break
        except Exception:
            pass
        finally:
            Path(lp).unlink(missing_ok=True)

    clear_dir(tmp_dir)
    return writer.close()


def build_pack_yyets_subtitles(api: HfApi, out_dir: Path, tmp_dir: Path, rng: random.Random, max_rows: int) -> dict[str, Any]:
    out_path = out_dir / "hf_yyets_subtitles.jsonl.gz"
    done = pack_already_done(out_path)
    if done:
        print(f"[SKIP] {out_path.name} already done ({done['rows']:,} rows)", flush=True)
        return done

    writer = PackWriter(out_path, "hf_yyets_subtitles", "Community Subtitles (YYeTs)", max_rows=max_rows)
    clear_dir(tmp_dir)
    sub_files = [f for f in list_repo_files_safe(api, "chenrm/yyets-subtitles") if f.endswith(".parquet")]
    rng.shuffle(sub_files)
    for fn in sub_files[:10]:
        if writer.full():
            break
        lp = dl_hf_file("chenrm/yyets-subtitles", fn, tmp_dir)
        if not lp:
            continue
        try:
            for row in iter_parquet_rows(lp):
                raw_sub = extract_text_field(row, ("data", "zh", "chinese", "text", "content", "subtitle"))
                spoken = parse_subtitle_lines(raw_sub)
                prev_line = ""
                for cl in spoken:
                    writer.write_many(extract_pairs_from_text(prev_line, cl, "spoken_sub", "yyets_subtitles", max_pairs=3))
                    prev_line = cl[-128:]
                    if writer.full():
                        break
                if writer.full():
                    break
        except Exception as exc:
            print(f"  [WARN] yyets_only/{fn}: {exc}", flush=True)
        finally:
            Path(lp).unlink(missing_ok=True)
    print(f"  [YYETS] -> {writer.total_rows:,} pairs", flush=True)
    clear_dir(tmp_dir)
    return writer.close()


WIKI_META_RE = re.compile(r"(列表|消歧义|模板|分类|维基百科)$")


def build_pack_wikipedia_zh(api: HfApi, out_dir: Path, tmp_dir: Path, max_rows: int) -> dict[str, Any]:
    """Harvest `fjcanyue/wikipedia-zh-cn` (`wikipedia-zh-cn-20260501.json`) into clean encyclopedic pairs."""
    out_path = out_dir / "hf_wikipedia_zh.jsonl.gz"
    done = pack_already_done(out_path)
    if done:
        print(f"[SKIP] {out_path.name} already done ({done['rows']:,} rows)", flush=True)
        return done

    writer = PackWriter(out_path, "hf_wikipedia_zh", "CC-BY-SA-4.0 (Wikipedia ZH)", max_rows=max_rows)
    clear_dir(tmp_dir)
    lp = dl_hf_file("fjcanyue/wikipedia-zh-cn", "wikipedia-zh-cn-20260501.json", tmp_dir)
    if lp:
        try:
            for row in iter_jsonl_any(lp):
                title = clean_text_block(extract_text_field(row, ("title", "name")), max_chars=80)
                if title and WIKI_META_RE.search(title):
                    continue
                body_raw = extract_text_field(row, ("text", "content", "completion"))
                cleaned = clean_text_block(body_raw, max_chars=1200)
                if not cleaned:
                    continue
                writer.write_many(
                    extract_pairs_from_text(title, cleaned, "wikipedia_zh", "fjcanyue_wikipedia_zh_cn", max_pairs=10)
                )
                if writer.full():
                    break
        except Exception as exc:
            print(f"  [WARN] wikipedia-zh-cn: {exc}", flush=True)
        finally:
            Path(lp).unlink(missing_ok=True)
    print(f"  [WIKIPEDIA_ZH] -> {writer.total_rows:,} pairs", flush=True)
    clear_dir(tmp_dir)
    return writer.close()


def _run_pack_worker(name: str, out_dir_s: str, tmp_root_s: str, seed: int) -> dict[str, Any]:
    out_dir = Path(out_dir_s)
    tmp_dir = Path(tmp_root_s) / name
    tmp_dir.mkdir(parents=True, exist_ok=True)
    rng = random.Random(seed)
    api = HfApi()

    lock_path = out_dir / f".{name}.lock"
    with open(lock_path, "w") as lf:
        fcntl.flock(lf, fcntl.LOCK_EX)
        print(f"\n=== [HARVEST PACK: {name}] ===", flush=True)
        if name == "baai_industry2":
            st = build_pack_baai_industry2(api, out_dir, tmp_dir, rng, max_rows=3_000_000)
        elif name == "web_knowledge":
            st = build_pack_web_knowledge(api, out_dir, tmp_dir, rng, max_rows=1_800_000)
        elif name == "qa_baike":
            st = build_pack_qa_baike(api, out_dir, tmp_dir, rng, max_rows=1_800_000)
        elif name == "medical_dialogue":
            st = build_pack_medical(api, out_dir, tmp_dir, max_rows=600_000)
        elif name == "news_law":
            st = build_pack_news_law(api, out_dir, tmp_dir, rng, max_rows=1_200_000)
        elif name == "novels_lit":
            st = build_pack_novels_lit(api, out_dir, tmp_dir, rng, max_rows=1_800_000)
        elif name == "subtitles_social":
            st = build_pack_subtitles_social(api, out_dir, tmp_dir, rng, max_rows=1_400_000)
        elif name == "yyets_subtitles":
            st = build_pack_yyets_subtitles(api, out_dir, tmp_dir, rng, max_rows=800_000)
        elif name == "wikipedia_zh":
            st = build_pack_wikipedia_zh(api, out_dir, tmp_dir, max_rows=2_500_000)
        elif name == "poetry_idioms":
            st = build_pack_poetry_idioms(api, out_dir, tmp_dir, max_rows=400_000)
        else:
            raise ValueError(f"Unknown pack: {name}")
        print(f"[PACK DONE] {st['filename']}: {st['rows']:,} rows, {st['size_mb']} MB, sha256={st['sha256'][:16]}...", flush=True)
        return st


def main() -> None:
    ap = argparse.ArgumentParser(description="Harvest permissive HuggingFace Chinese corpora into modular .jsonl.gz packs.")
    ap.add_argument("--out_dir", default="/content/work/v4_corpora")
    ap.add_argument("--tmp_dir", default="/content/work/hf_tmp")
    ap.add_argument("--seed", type=int, default=20261209)
    ap.add_argument("--packs", default="all", help="Comma-separated pack names or 'all'")
    ap.add_argument("--workers", type=int, default=6)
    ap.add_argument("--rclone_dst", default="")
    args = ap.parse_args()

    out_dir = Path(args.out_dir)
    tmp_dir = Path(args.tmp_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    tmp_dir.mkdir(parents=True, exist_ok=True)
    t0 = time.time()

    all_packs = [
        "baai_industry2",
        "web_knowledge",
        "qa_baike",
        "medical_dialogue",
        "news_law",
        "novels_lit",
        "subtitles_social",
        "yyets_subtitles",
        "wikipedia_zh",
        "poetry_idioms",
    ]
    chosen_packs = all_packs if args.packs == "all" else [p.strip() for p in args.packs.split(",") if p.strip()]

    inventory: list[dict[str, Any]] = []
    max_w = max(1, min(args.workers, len(chosen_packs)))
    if max_w == 1:
        for i, name in enumerate(chosen_packs):
            try:
                inventory.append(_run_pack_worker(name, str(out_dir), str(tmp_dir), args.seed + i))
            except Exception as exc:
                print(f"[PACK ERROR] {name} failed: {exc}", flush=True)
    else:
        with ProcessPoolExecutor(max_workers=max_w) as ex:
            futs = {
                name: ex.submit(_run_pack_worker, name, str(out_dir), str(tmp_dir), args.seed + i)
                for i, name in enumerate(chosen_packs)
            }
            for name, fut in futs.items():
                try:
                    inventory.append(fut.result())
                except Exception as exc:
                    print(f"[PACK ERROR] {name} failed: {exc}", flush=True)

    # Refresh full inventory across all .stats.json present in out_dir
    all_stats = []
    for sp in sorted(out_dir.glob("hf_*.jsonl.gz.stats.json")):
        try:
            all_stats.append(json.loads(sp.read_text(encoding="utf-8")))
        except Exception:
            pass
    inv_obj = {
        "version": "v4",
        "elapsed_sec": round(time.time() - t0, 1),
        "total_rows": sum(int(x.get("rows", 0)) for x in all_stats),
        "total_size_mb": round(sum(float(x.get("size_mb", 0.0)) for x in all_stats), 2),
        "packs": all_stats,
    }
    inv_path = out_dir / "hf_corpus_inventory.json"
    inv_path.write_text(json.dumps(inv_obj, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"\n[HF HARVEST COMPLETE] Total rows={inv_obj['total_rows']:,}, size={inv_obj['total_size_mb']} MB", flush=True)

    if args.rclone_dst and shutil.which("rclone") and os.path.exists(os.path.expanduser("~/.config/rclone/rclone.conf")):
        print(f"[SYNC] Uploading {out_dir} -> {args.rclone_dst}...", flush=True)
        subprocess.run(
            ["rclone", "copy", str(out_dir), args.rclone_dst, "--transfers=4", "--checkers=4", "--retries=5"],
            timeout=600,
            check=True,
        )


if __name__ == "__main__":
    main()
