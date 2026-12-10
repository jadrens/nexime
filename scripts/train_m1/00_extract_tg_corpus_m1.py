#!/usr/bin/env python3
"""Extract & sanitize conversational Chinese/ZH-EN IME corpus (v4) from a public-channel SQLite archive.

Read-only (`?mode=ro`), strictly restricted to public `supergroup` and `channel` rows
(`id < -1000000000000`). NEVER reads private groups or direct messages.
"""

from __future__ import annotations

import argparse
from collections import Counter, OrderedDict, deque
from datetime import datetime
import gzip
import hashlib
import json
import os
from pathlib import Path
import re
import sqlite3
import sys
import time

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, SCRIPT_DIR)

from common_clean import (
    ALLOWED_CHARS_RE,
    CJK_RE,
    HTML_TAG_RE,
    IMAGE_PLACEHOLDER_RE,
    MD_LINK_RE,
    MENTION_RE,
    MULTI_PUNCT_RE,
    SECRET_OR_PII_RE,
    SPAM_PHRASE_RE,
    TRAILING_HALF_PAREN_RE,
    URL_RE,
    extract_pairs_from_text,
    sha256_file,
    to_simplified,
)

BRIDGE_PREFIX_RE = re.compile(r"^[^:\n]{1,28}:\s+")
FORUM_FEED_HEADER_RE = re.compile(r"^[^\n]{1,60}?\s+在\s+([^\n]{2,100}?)\s+中发帖\s*\n+")

DEFAULT_EXCLUDE_TITLE_REGEX = (
    r"(?:交易所|空投|合约带单|返佣|撸毛|签到|抽奖|发卡|广告|代充|搬运bot|频道通知|币圈|炒币|博彩|彩票)"
)

TECH_KEYWORDS: tuple[str, ...] = (
    "linux", "arch", "nixos", "debian", "ubuntu", "fedora", "kernel", "wayland",
    "android", "kotlin", "rust", "python", "typescript", "golang", "cpp", "cmake",
    "docker", "kubernetes", "github", "open source", "ai", "llm", "model", "dev",
    "coding", "tech", "nodeseek", "v2ex", "开源", "技术", "开发", "编程", "算法",
    "数码", "极客", "科技",
)

ACG_KEYWORDS: tuple[str, ...] = (
    "acg", "anime", "manga", "comic", "galgame", "visual novel", "vtuber",
    "vocaloid", "cosplay", "game", "gaming", "二次元", "动漫", "番剧", "漫画",
    "轻小说", "游戏",
)


def load_chat_id_set(path_str: str | None) -> set[int]:
    if not path_str:
        return set()
    p = Path(path_str).expanduser()
    text = p.read_text(encoding="utf-8").strip()
    if not text:
        return set()
    if text.startswith("["):
        return {int(item) for item in json.loads(text)}
    ids: set[int] = set()
    for raw_line in text.splitlines():
        line = raw_line.split("#", 1)[0].strip()
        if line:
            ids.add(int(line))
    return ids


def parse_bridge_bots(specs: list[str]) -> dict[int, set[int]]:
    mapping: dict[int, set[int]] = {}
    for spec in specs:
        for item in spec.split(","):
            part = item.strip()
            if not part:
                continue
            chat_s, bot_s = part.split(":", 1)
            mapping.setdefault(int(chat_s.strip()), set()).add(int(bot_s.strip()))
    return mapping


def parse_int_csv(specs: list[str]) -> set[int]:
    out: set[int] = set()
    for spec in specs:
        for item in spec.split(","):
            part = item.strip()
            if part:
                out.add(int(part))
    return out


def categorize_chat(title: str, username: str) -> str:
    t = f"{title} {username}".lower()
    if any(k in t for k in TECH_KEYWORDS):
        return "tg_tech"
    if any(k in t for k in ACG_KEYWORDS):
        return "tg_acg"
    return "tg_daily"


def parse_iso_ts(s: str) -> float:
    try:
        return datetime.fromisoformat(s).timestamp()
    except Exception:
        return 0.0


def clean_tg_message(
    raw: str,
    chat_id: int,
    sender_id: int | None,
    bridge_bots: dict[int, set[int]],
    forum_feed_chats: set[int],
    use_opencc: bool = False,
) -> str:
    if not raw or len(raw) < 2 or len(raw) > 650:
        return ""
    s = raw.strip()
    if s.startswith("/") or s.startswith("!") or s.startswith("```"):
        return ""

    if sender_id is not None and int(sender_id) in bridge_bots.get(chat_id, set()):
        m = BRIDGE_PREFIX_RE.match(s)
        if not m:
            return ""
        s = s[m.end() :].strip()
        if s.startswith("* ") or s.startswith("/"):
            return ""

    if chat_id in forum_feed_chats:
        m = FORUM_FEED_HEADER_RE.match(s)
        if m:
            title = m.group(1).strip()
            body = s[m.end() :].strip()
            body = re.sub(r"^(?:From|从)\s+<span.*?\n+", "", body, flags=re.DOTALL).strip()
            s = f"{title}。{body}" if body else title

    if "`" in s and "```" in s:
        return ""
    s = s.replace("`", "")
    s = HTML_TAG_RE.sub(" ", s)
    s = MD_LINK_RE.sub(r"\1", s)
    s = IMAGE_PLACEHOLDER_RE.sub(" ", s)
    s = URL_RE.sub(" ", s)
    s = MENTION_RE.sub(" ", s)

    if SECRET_OR_PII_RE.search(s) or SPAM_PHRASE_RE.search(s):
        return ""

    if use_opencc:
        s = to_simplified(s, use_opencc=True)

    lines = [ln.strip() for ln in s.splitlines() if ln.strip()]
    if not lines or len(lines) > 6:
        return ""
    if sum(1 for ln in lines if re.match(r"^[1-9][\.\)、\ufe0f\u20e3]", ln)) >= 2:
        return ""

    joined_parts: list[str] = []
    for ln in lines:
        ln = ALLOWED_CHARS_RE.sub("", ln).strip()
        ln = TRAILING_HALF_PAREN_RE.sub("", ln).strip()
        if ln:
            joined_parts.append(ln)
    if not joined_parts:
        return ""

    out = ""
    for pt in joined_parts:
        if not out:
            out = pt
        elif out[-1] in "，。！？；：,.!?;:":
            out += pt
        else:
            out += "，" + pt

    out = MULTI_PUNCT_RE.sub(r"\1", out)
    out = re.sub(r"[ \t]{2,}", " ", out)
    out = re.sub(r"(?<=[\u4e00-\u9fff])\s+(?=[\u4e00-\u9fff])", "", out)
    out = out.strip(" ，,、；;：:")

    cjk_cnt = len(CJK_RE.findall(out))
    if cjk_cnt < 2 or len(out) > 160:
        return ""
    if cjk_cnt / max(1, len(out)) < 0.45:
        return ""
    if len(set(out)) <= 2 and len(out) >= 6:
        return ""
    return out


def main() -> None:
    ap = argparse.ArgumentParser(description="Extract v4 conversational Chinese corpus from public-channel SQLite archive.")
    ap.add_argument("--db-path", "--db", dest="db_path", default=os.environ.get("NEXIME_TG_ARCHIVE_DB", "archive.sqlite3"))
    ap.add_argument("--out", default="/tmp/tg_corpus_v4_raw.jsonl.gz")
    ap.add_argument("--allowlist-file", default=os.environ.get("NEXIME_TG_ALLOWLIST_FILE"))
    ap.add_argument("--denylist-file", default=os.environ.get("NEXIME_TG_DENYLIST_FILE"))
    ap.add_argument("--exclude-title-regex", default=DEFAULT_EXCLUDE_TITLE_REGEX)
    ap.add_argument("--bridge-bot", action="append", default=[])
    ap.add_argument("--forum-feed-chat", action="append", default=[])
    ap.add_argument("--max-per-chat", type=int, default=1_000_000)
    ap.add_argument("--max-total-pairs", type=int, default=7_500_000)
    ap.add_argument("--t2s", action="store_true", help="Run OpenCC t2s inline if available")
    args = ap.parse_args()

    allow_chat_ids = load_chat_id_set(args.allowlist_file)
    deny_chat_ids = load_chat_id_set(args.denylist_file)
    title_exclude_re = re.compile(args.exclude_title_regex, re.IGNORECASE) if args.exclude_title_regex else None
    bridge_bots = parse_bridge_bots(args.bridge_bot)
    forum_feed_chats = parse_int_csv(args.forum_feed_chat)

    t0 = time.time()
    db_resolved = os.path.expanduser(args.db_path)
    conn = sqlite3.connect(f"file:{db_resolved}?mode=ro", uri=True)
    cur = conn.cursor()

    bot_ids: set[int] = {
        int(r[0])
        for r in cur.execute("SELECT id FROM users WHERE lower(coalesce(username, '')) LIKE '%bot'")
    }
    print(f"[TG v4] Loaded {len(bot_ids)} bot user IDs to exclude.", flush=True)

    chats = cur.execute(
        """
        SELECT id, kind, coalesce(title, ''), coalesce(username, '')
        FROM chats
        WHERE kind IN ('supergroup', 'channel') AND id < -1000000000000
        ORDER BY id ASC
        """
    ).fetchall()

    allowed_chats = []
    skipped_title = 0
    for c in chats:
        cid, _, title, username = int(c[0]), c[1], c[2], c[3]
        if cid in deny_chat_ids or (allow_chat_ids and cid not in allow_chat_ids):
            continue
        if title_exclude_re and title_exclude_re.search(f"{title} {username}"):
            skipped_title += 1
            continue
        allowed_chats.append((cid, c[1], title, username))

    print(
        f"[TG v4] Scanning {len(allowed_chats)}/{len(chats)} allowed public supergroups/channels "
        f"(excluded by title regex: {skipped_title})...",
        flush=True,
    )

    seen_pair_hashes: set[bytes] = set()
    domain_counts: Counter[str] = Counter()
    kind_counts: Counter[str] = Counter()
    chat_pair_counts: Counter[str] = Counter()
    total_written = 0
    ctx_written = 0

    tmp_out = args.out + ".tmp"
    os.makedirs(os.path.dirname(os.path.abspath(tmp_out)), exist_ok=True)
    with gzip.open(tmp_out, "wt", encoding="utf-8", compresslevel=5) as gz:
        for chat_idx, (chat_id, chat_kind, title, username) in enumerate(allowed_chats, start=1):
            domain = categorize_chat(title, username)
            chat_bridge_senders = bridge_bots.get(chat_id, set())

            rows = cur.execute(
                """
                SELECT message_id, sender_id, date, reply_to, text
                FROM (
                    SELECT message_id, sender_id, date, reply_to, text
                    FROM messages
                    WHERE chat_id = ? AND deleted = 0 AND length(text) BETWEEN 2 AND 650
                    ORDER BY message_id DESC
                    LIMIT ?
                )
                ORDER BY message_id ASC
                """,
                (chat_id, args.max_per_chat),
            ).fetchall()
            if not rows:
                continue

            msg_cache: OrderedDict[int, tuple[str, int | None]] = OrderedDict()
            recent_turns: deque[tuple[float, int | None, str]] = deque(maxlen=4)
            chat_added = 0

            for msg_id, sender_id, date_s, reply_to, raw_text in rows:
                if sender_id is not None and int(sender_id) in bot_ids:
                    if int(sender_id) not in chat_bridge_senders:
                        continue

                cleaned = clean_tg_message(
                    raw_text,
                    chat_id,
                    sender_id,
                    bridge_bots=bridge_bots,
                    forum_feed_chats=forum_feed_chats,
                    use_opencc=args.t2s,
                )
                if not cleaned:
                    continue

                ts = parse_iso_ts(date_s)
                dialog_ctx = ""

                if chat_kind == "supergroup":
                    if reply_to is not None and int(reply_to) in msg_cache:
                        p_txt, p_rep = msg_cache[int(reply_to)]
                        if p_rep is not None and int(p_rep) in msg_cache:
                            gp_txt, _ = msg_cache[int(p_rep)]
                            dialog_ctx = f"{gp_txt}。{p_txt}"
                        else:
                            dialog_ctx = p_txt
                    elif (
                        recent_turns
                        and sender_id is not None
                        and recent_turns[-1][1] == sender_id
                        and int(sender_id) not in chat_bridge_senders
                        and 0 <= (ts - recent_turns[-1][0]) <= 90.0
                    ):
                        same_parts = [
                            t_txt
                            for t_ts, t_sid, t_txt in recent_turns
                            if t_sid == sender_id and 0 <= (ts - t_ts) <= 90.0
                        ]
                        dialog_ctx = "，".join(same_parts[-2:])
                    elif recent_turns and 0 <= (ts - recent_turns[-1][0]) <= 60.0:
                        dialog_ctx = recent_turns[-1][2]

                msg_cache[int(msg_id)] = (cleaned, int(reply_to) if reply_to is not None else None)
                if len(msg_cache) > 6000:
                    msg_cache.popitem(last=False)
                recent_turns.append((ts, sender_id, cleaned))

                for rec in extract_pairs_from_text(dialog_ctx, cleaned, domain, subsource=domain):
                    h = hashlib.blake2b(
                        f"{rec['ctx'][-32:]}\t{rec['out']}".encode("utf-8"), digest_size=8
                    ).digest()
                    if h in seen_pair_hashes:
                        continue
                    seen_pair_hashes.add(h)
                    gz.write(json.dumps(rec, ensure_ascii=False) + "\n")
                    domain_counts[domain] += 1
                    kind_counts[rec["kind"]] += 1
                    if rec["ctx"]:
                        ctx_written += 1
                    chat_added += 1
                    total_written += 1
                    if total_written >= args.max_total_pairs:
                        break
                if total_written >= args.max_total_pairs:
                    break

            if chat_added > 0:
                anon_label = f"chat_{chat_idx:03d}({domain})"
                chat_pair_counts[anon_label] = chat_added
                print(
                    f"  [CHAT] {anon_label:<28} -> +{chat_added:,} pairs (total={total_written:,})",
                    flush=True,
                )
            if total_written >= args.max_total_pairs:
                break

    os.replace(tmp_out, args.out)
    summary = {
        "total_pairs": total_written,
        "ctx_ratio": round(ctx_written / max(1, total_written), 4),
        "size_mb": round(os.path.getsize(args.out) / (1024 * 1024), 2),
        "sha256": sha256_file(args.out),
        "elapsed_sec": round(time.time() - t0, 1),
        "domains": dict(domain_counts),
        "kinds": dict(kind_counts),
        "top_chats": dict(chat_pair_counts.most_common(20)),
    }
    print(f"[TG v4 DONE] {json.dumps(summary, ensure_ascii=False, indent=2)}", flush=True)


if __name__ == "__main__":
    main()
