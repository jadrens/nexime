#!/usr/bin/env python3
"""Polite public-API & RSS/XML 2026 Chinese corpus crawler for NexIME v4.

Modes:
  --mode twpq1 : V2EX public JSON API (topics + replies), NodeSeek RSS, Ruanyf Atom, Solidot RSS
  --mode shal1 : Bilibili popular/ranking + deflate XML danmaku, SSPAI article API, ITHome RSS

Strictly adheres to public endpoints only; stops gracefully on HTTP 403/429 without any bypass.
"""

from __future__ import annotations

import argparse
import html
import json
import os
from pathlib import Path
import sys
import time
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET
import zlib

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, SCRIPT_DIR)

from common_clean import PackWriter, clean_text_block, extract_pairs_from_text

UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"


def fetch_bytes(url: str, timeout: int = 15, retries: int = 2) -> tuple[int, bytes]:
    last_code = 0
    for attempt in range(retries + 1):
        req = urllib.request.Request(url, headers={"User-Agent": UA, "Accept-Encoding": "identity"})
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                return resp.status, resp.read()
        except urllib.error.HTTPError as e:
            last_code = e.code
            if e.code in (403, 404, 410, 429):
                return e.code, b""
            time.sleep(1.0 + attempt)
        except Exception:
            time.sleep(0.8 + attempt)
    return last_code, b""


def parse_rss_or_atom(writer: PackWriter, url: str, domain: str, subsource: str, max_chars: int = 800) -> int:
    code, raw = fetch_bytes(url, timeout=20)
    if code != 200 or not raw:
        print(f"  [RSS] {subsource} ({url}) -> HTTP {code}, skipped", flush=True)
        return 0
    added = 0
    try:
        root = ET.fromstring(raw)
        # Support both RSS <item> and Atom <entry>
        items = root.findall(".//item")
        if not items:
            items = root.findall(".//{http://www.w3.org/2005/Atom}entry")
        for it in items:
            title_el = it.find("title")
            if title_el is None:
                title_el = it.find("{http://www.w3.org/2005/Atom}title")
            desc_el = (
                it.find("description")
                or it.find("{http://purl.org/rss/1.0/modules/content/}encoded")
                or it.find("{http://www.w3.org/2005/Atom}content")
                or it.find("{http://www.w3.org/2005/Atom}summary")
            )
            title = clean_text_block(html.unescape(title_el.text or "") if title_el is not None else "", max_chars=120)
            body = clean_text_block(html.unescape(desc_el.text or "") if desc_el is not None else "", max_chars=max_chars)
            if title:
                added += writer.write_many(extract_pairs_from_text("", title, domain, subsource, max_pairs=4))
            if body:
                added += writer.write_many(extract_pairs_from_text(title, body, domain, subsource, max_pairs=10))
    except Exception as exc:
        print(f"  [RSS] {subsource} parse error: {exc}", flush=True)
    print(f"  [RSS] {subsource:<16} -> +{added:,} pairs", flush=True)
    return added


def crawl_twpq1(writer: PackWriter, max_v2ex_topics: int, delay: float) -> None:
    print("[LIVE twpq1] Starting V2EX + NodeSeek/Ruanyf/Solidot RSS crawl...", flush=True)
    parse_rss_or_atom(writer, "https://rss.nodeseek.com/", "live_tech", "nodeseek_rss", max_chars=900)
    parse_rss_or_atom(writer, "https://www.ruanyifeng.com/blog/atom.xml", "live_tech", "ruanyf_atom", max_chars=1000)
    parse_rss_or_atom(writer, "https://www.solidot.org/index.rss", "live_tech", "solidot_rss", max_chars=800)

    nodes = [
        "python", "linux", "programmer", "apple", "macos", "android", "share", "create",
        "qna", "jobs", "hardware", "ai", "cloud", "bb", "life", "design", "fe", "go",
        "rust", "career", "invest", "travel", "games", "movie", "music", "dev", "server",
        "internet", "nodejs", "database",
    ]
    topics_by_id: dict[int, dict] = {}
    endpoints = [
        "https://www.v2ex.com/api/topics/latest.json",
        "https://www.v2ex.com/api/topics/hot.json",
    ] + [f"https://www.v2ex.com/api/topics/show.json?node_name={n}" for n in nodes]

    rate_limited = False
    for ep in endpoints:
        if writer.full():
            break
        code, raw = fetch_bytes(ep, timeout=15)
        time.sleep(delay)
        if code in (403, 429):
            print(f"  [V2EX] Hit HTTP {code} on {ep}; stopping topic discovery gracefully.", flush=True)
            rate_limited = True
            break
        if code != 200 or not raw:
            continue
        try:
            arr = json.loads(raw)
            if isinstance(arr, list):
                for t in arr:
                    tid = t.get("id")
                    if isinstance(tid, int) and tid not in topics_by_id:
                        topics_by_id[tid] = t
        except Exception:
            continue

    print(f"  [V2EX] Collected {len(topics_by_id)} unique topics.", flush=True)
    v2ex_added = 0
    topic_list = sorted(topics_by_id.values(), key=lambda x: -int(x.get("replies", 0)))
    for idx, t in enumerate(topic_list):
        if writer.full():
            break
        title = clean_text_block(t.get("title", ""), max_chars=120)
        body = clean_text_block(t.get("content", ""), max_chars=800)
        if title:
            v2ex_added += writer.write_many(extract_pairs_from_text("", title, "live_tech", "v2ex_topic", max_pairs=4))
        if body:
            v2ex_added += writer.write_many(extract_pairs_from_text(title, body, "live_tech", "v2ex_topic", max_pairs=10))

        if not rate_limited and idx < max_v2ex_topics and int(t.get("replies", 0)) > 0:
            tid = t["id"]
            code, raw = fetch_bytes(f"https://www.v2ex.com/api/replies/show.json?topic_id={tid}", timeout=15)
            time.sleep(delay)
            if code in (403, 429):
                print(f"  [V2EX] Hit HTTP {code} on replies at topic #{idx}; stopping reply fetches gracefully.", flush=True)
                rate_limited = True
                continue
            if code == 200 and raw:
                try:
                    replies = json.loads(raw)
                    prev_ctx = title or body[:128]
                    if isinstance(replies, list):
                        for rep in replies[:80]:
                            rtxt = clean_text_block(rep.get("content", ""), max_chars=360)
                            if not rtxt:
                                continue
                            v2ex_added += writer.write_many(
                                extract_pairs_from_text(prev_ctx, rtxt, "live_tech", "v2ex_reply", max_pairs=6)
                            )
                            prev_ctx = rtxt[-128:]
                except Exception:
                    pass
    print(f"  [V2EX DONE] +{v2ex_added:,} pairs", flush=True)


def crawl_shal1(writer: PackWriter, max_cids: int, sspai_pages: int, delay: float) -> None:
    print("[LIVE shal1] Starting ITHome RSS + SSPAI + Bilibili Popular/Ranking/Danmaku crawl...", flush=True)
    parse_rss_or_atom(writer, "https://www.ithome.com/rss/", "live_tech", "ithome_rss", max_chars=800)

    # 1. SSPAI articles
    sspai_added = 0
    for page in range(sspai_pages):
        if writer.full():
            break
        offset = page * 20
        url = f"https://sspai.com/api/v1/article/index/page/get?limit=20&offset={offset}"
        code, raw = fetch_bytes(url, timeout=15)
        time.sleep(delay)
        if code in (403, 429):
            print(f"  [SSPAI] HTTP {code} at offset={offset}; stopping gracefully.", flush=True)
            break
        if code != 200 or not raw:
            continue
        try:
            obj = json.loads(raw)
            rows = obj.get("data") or []
            if not rows:
                break
            for item in rows:
                title = clean_text_block(item.get("title", ""), max_chars=120)
                summary = clean_text_block(item.get("summary", ""), max_chars=600)
                if title:
                    sspai_added += writer.write_many(extract_pairs_from_text("", title, "live_tech", "sspai", max_pairs=4))
                if summary:
                    sspai_added += writer.write_many(extract_pairs_from_text(title, summary, "live_tech", "sspai", max_pairs=8))
        except Exception:
            continue
    print(f"  [SSPAI DONE] +{sspai_added:,} pairs", flush=True)

    # 2. Bilibili popular + category rankings + deflate XML danmaku
    videos_by_cid: dict[int, tuple[str, str]] = {}
    bili_urls = [f"https://api.bilibili.com/x/web-interface/popular?ps=50&pn={pn}" for pn in range(1, 21)]
    rids = [0, 1, 3, 4, 5, 36, 119, 129, 155, 160, 167, 181, 188, 211, 217, 223, 234]
    bili_urls += [f"https://api.bilibili.com/x/web-interface/ranking/v2?rid={rid}&type=all" for rid in rids]

    for url in bili_urls:
        code, raw = fetch_bytes(url, timeout=15)
        time.sleep(delay)
        if code in (403, 429):
            print(f"  [BILI] HTTP {code} on {url}; stopping discovery gracefully.", flush=True)
            break
        if code != 200 or not raw:
            continue
        try:
            obj = json.loads(raw)
            if obj.get("code") != 0:
                continue
            vlist = (obj.get("data") or {}).get("list") or []
            for v in vlist:
                cid = v.get("cid")
                if not isinstance(cid, int) or cid <= 0 or cid in videos_by_cid:
                    continue
                title = clean_text_block(v.get("title", ""), max_chars=120)
                desc = clean_text_block(v.get("desc", ""), max_chars=360)
                videos_by_cid[cid] = (title, desc)
        except Exception:
            continue

    print(f"  [BILI] Discovered {len(videos_by_cid)} unique video CIDs (fetching up to {max_cids})...", flush=True)
    bili_meta_added = 0
    bili_dm_added = 0
    for idx, (cid, (title, desc)) in enumerate(list(videos_by_cid.items())[:max_cids]):
        if writer.full():
            break
        if title:
            bili_meta_added += writer.write_many(extract_pairs_from_text("", title, "bili_meta", "bili_video", max_pairs=4))
        if desc:
            bili_meta_added += writer.write_many(extract_pairs_from_text(title, desc, "bili_meta", "bili_video", max_pairs=6))

        code, raw = fetch_bytes(f"https://comment.bilibili.com/{cid}.xml", timeout=15)
        time.sleep(delay)
        if code in (403, 429):
            print(f"  [BILI DM] HTTP {code} at cid #{idx}; stopping danmaku fetches gracefully.", flush=True)
            break
        if code != 200 or not raw:
            continue
        try:
            xml_bytes = zlib.decompress(raw, -zlib.MAX_WBITS) if not raw.lstrip().startswith(b"<") else raw
            root = ET.fromstring(xml_bytes)
            dm_items: list[tuple[float, str]] = []
            for d_el in root.findall("d"):
                p_attr = d_el.attrib.get("p", "")
                txt = clean_text_block(d_el.text or "", max_chars=80)
                if not txt:
                    continue
                try:
                    play_ts = float(p_attr.split(",", 1)[0])
                except Exception:
                    play_ts = 0.0
                dm_items.append((play_ts, txt))
            dm_items.sort(key=lambda x: x[0])

            prev_ts = -999.0
            prev_dm = ""
            for play_ts, dm_txt in dm_items:
                if writer.full():
                    break
                ctx = prev_dm if (prev_dm and 0.0 <= (play_ts - prev_ts) <= 3.0) else title
                bili_dm_added += writer.write_many(
                    extract_pairs_from_text(ctx, dm_txt, "bili_danmaku", "bili_danmaku", max_pairs=2)
                )
                prev_ts = play_ts
                prev_dm = dm_txt
        except Exception:
            continue

        if (idx + 1) % 100 == 0:
            print(f"  [BILI DM] {idx + 1}/{min(len(videos_by_cid), max_cids)} CIDs | meta=+{bili_meta_added:,} dm=+{bili_dm_added:,}", flush=True)
    print(f"  [BILI DONE] meta=+{bili_meta_added:,} dm=+{bili_dm_added:,}", flush=True)


def main() -> None:
    ap = argparse.ArgumentParser(description="Polite live 2026 Chinese corpus crawler.")
    ap.add_argument("--mode", choices=["twpq1", "shal1"], required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--max-rows", type=int, default=600_000)
    ap.add_argument("--max-v2ex-topics", type=int, default=350)
    ap.add_argument("--max-cids", type=int, default=800)
    ap.add_argument("--sspai-pages", type=int, default=120)
    ap.add_argument("--delay", type=float, default=0.30)
    args = ap.parse_args()

    t0 = time.time()
    writer = PackWriter(args.out, f"live_2026_{args.mode}", "Public RSS/API 2026", max_rows=args.max_rows)
    if args.mode == "twpq1":
        crawl_twpq1(writer, max_v2ex_topics=args.max_v2ex_topics, delay=args.delay)
    else:
        crawl_shal1(writer, max_cids=args.max_cids, sspai_pages=args.sspai_pages, delay=args.delay)
    stats = writer.close()
    stats["elapsed_sec"] = round(time.time() - t0, 1)
    print(f"[LIVE {args.mode} DONE] {json.dumps(stats, ensure_ascii=False, indent=2)}", flush=True)


if __name__ == "__main__":
    main()
