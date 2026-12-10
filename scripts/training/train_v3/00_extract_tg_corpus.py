#!/usr/bin/env python3
"""Extract & sanitize conversational Chinese/ZH-EN IME corpus from a public-channel SQLite archive.

Designed to run read-only (`?mode=ro`) against an offline SQLite message archive (`chats`, `users`, `messages`)
without locking any live collector process.

Strict Privacy & Quality Rules:
1. NEVER reads `kind == 'group'` (personal/private groups) or direct messages; restricts queries strictly to
   public `supergroup` and `channel` tables (`id < -1000000000000`), optionally filtered by `--allowlist-file`
   and `--denylist-file`.
2. Excludes automated bot accounts (`username LIKE '%bot'`), with optional `<chat_id>:<bot_sender_id>` overrides
   via `--bridge-bot` to strip `<nick>: ` prefixes on IRC/Matrix community bridge bots.
3. Scrubs URLs, @mentions, HTML tags, slash commands, emails, phone numbers, hex hashes, API keys, and wallet addresses.
4. Reconstructs multi-turn conversational context (`ctx` up to 128 chars -> `target`):
   - Explicit `reply_to` chains (up to 2 turns of reply history)
   - Same-sender consecutive message bursts (<= 90s apart, modeling multi-Enter chat typing)
   - Active room rolling context (<= 60s apart)
   - Both whole-sentence utterances (for Chiboard whole-sentence mode) and natural clause pairs (for 4-scheme & Chiboard).

Example Usage:
  python3 scripts/training/train_v3/00_extract_tg_corpus.py \\
    --db-path ./public_archive.sqlite3 \\
    --allowlist-file ./allowed_public_chats.txt \\
    --denylist-file ./excluded_chats.txt \\
    --out ./tg_corpus_raw.jsonl.gz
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
import time

CJK_RE = re.compile(r"[\u4e00-\u9fff]")
BRIDGE_PREFIX_RE = re.compile(r"^[^:\n]{1,28}:\s+")
FORUM_FEED_HEADER_RE = re.compile(r"^[^\n]{1,60}?\s+在\s+([^\n]{2,100}?)\s+中发帖\s*\n+")
HTML_TAG_RE = re.compile(r"<[^>]{1,120}>")
MD_LINK_RE = re.compile(r"\[([^\[\]]{1,60})\]\(https?://[^\s)]+\)")
URL_RE = re.compile(r"(?:https?://|tg://|t\.me/)\S+", re.IGNORECASE)
MENTION_RE = re.compile(r"@[A-Za-z0-9_]{3,32}")
IMAGE_PLACEHOLDER_RE = re.compile(r"\[(?:image|图片|贴纸|动画表情|photo|sticker|video)\]", re.IGNORECASE)

# PII / Secret / Token rejection patterns
SECRET_OR_PII_RE = re.compile(
    r"(?:"
    r"(?<!\d)1[3-9]\d{9}(?!\d)"  # CN mobile phone
    r"|[\w.+-]+@[\w-]+\.[\w.-]+"  # Email
    r"|\bsk-[A-Za-z0-9_-]{16,}\b"  # API key
    r"|\bgh[pousr]_[A-Za-z0-9]{20,}\b"  # GitHub token
    r"|\beyJ[A-Za-z0-9_-]{20,}\.[A-Za-z0-9_-]{10,}"  # JWT
    r"|\b0x[0-9a-fA-F]{32,}\b"  # EVM address/hash
    r"|\b[0-9a-fA-F]{32,64}\b"  # MD5/SHA/invite hex
    r"|\bT[1-9A-HJ-NP-Za-km-z]{33}\b"  # TRON address
    r")"
)

SPAM_PHRASE_RE = re.compile(
    r"(?:今日人品|签到成功|抽奖活动|点击领|邀请码|车找人|合租车位|出账号|收账号|带价私|私聊交易|"
    r"免费领|福利羊毛|返利机器人|置顶消息|禁言处罚|自动回复|验证通过|欢迎新成员|加入本群|"
    r"USDT|TRC20|ERC20|合约带单|百倍币|空投福利|点击下方按钮)",
    re.IGNORECASE,
)

# Keep CJK, ASCII letters/digits, and clean Chinese/English sentence punctuation
ALLOWED_CHARS_RE = re.compile(
    r"[^\u4e00-\u9fffA-Za-z0-9，。！？、；：（）《》“”‘’—…,.!?;:()\-+/#'\"%\s]"
)
MULTI_PUNCT_RE = re.compile(r"([，。！？、,.!?])\1{2,}")
TRAILING_HALF_PAREN_RE = re.compile(r"[（(]+$")

TECH_KEYWORDS: tuple[str, ...] = (
    "linux",
    "arch",
    "nixos",
    "debian",
    "ubuntu",
    "fedora",
    "kernel",
    "wayland",
    "android",
    "kotlin",
    "rust",
    "python",
    "typescript",
    "golang",
    "cpp",
    "cmake",
    "docker",
    "kubernetes",
    "github",
    "open source",
    "ai",
    "llm",
    "model",
    "dev",
    "coding",
    "tech",
    "开源",
    "技术",
    "开发",
    "编程",
    "算法",
    "数码",
    "极客",
    "科技",
)

ACG_KEYWORDS: tuple[str, ...] = (
    "acg",
    "anime",
    "manga",
    "comic",
    "galgame",
    "visual novel",
    "vtuber",
    "vocaloid",
    "cosplay",
    "game",
    "gaming",
    "二次元",
    "动漫",
    "番剧",
    "漫画",
    "轻小说",
    "游戏",
)


def load_chat_id_set(path_str: str | None) -> set[int]:
    """Load integer chat IDs from a text file (one per line, `#` comments supported) or JSON array."""
    if not path_str:
        return set()
    p = Path(path_str).expanduser()
    text = p.read_text(encoding="utf-8").strip()
    if not text:
        return set()
    if text.startswith("["):
        data = json.loads(text)
        return {int(item) for item in data}
    ids: set[int] = set()
    for raw_line in text.splitlines():
        line = raw_line.split("#", 1)[0].strip()
        if not line:
            continue
        ids.add(int(line))
    return ids


def parse_bridge_bots(specs: list[str]) -> dict[int, set[int]]:
    """Parse `<chat_id>:<bot_sender_id>` bridge bot specifications."""
    mapping: dict[int, set[int]] = {}
    for spec in specs:
        for item in spec.split(","):
            part = item.strip()
            if not part:
                continue
            if ":" not in part:
                raise ValueError(f"Invalid --bridge-bot entry {part!r}; expected <chat_id>:<bot_sender_id>")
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
) -> str:
    if not raw or len(raw) < 2 or len(raw) > 600:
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

    # Normalize newlines inside a single message into natural sentence/clause breaks
    lines = [ln.strip() for ln in s.splitlines() if ln.strip()]
    if not lines or len(lines) > 6:
        return ""
    # Skip numbered news digests ("1. ...", "2. ...")
    if sum(1 for ln in lines if re.match(r"^[1-9][\.\)、\ufe0f\u20e3]", ln)) >= 2:
        return ""

    joined_parts: list[str] = []
    for ln in lines:
        ln = ALLOWED_CHARS_RE.sub("", ln).strip()
        ln = TRAILING_HALF_PAREN_RE.sub("", ln).strip()
        if not ln:
            continue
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
    # Remove spaces between adjacent CJK characters while keeping spaces around English words
    out = re.sub(r"(?<=[\u4e00-\u9fff])\s+(?=[\u4e00-\u9fff])", "", out)
    out = out.strip(" ，,、；;：:")

    cjk_cnt = len(CJK_RE.findall(out))
    if cjk_cnt < 2 or len(out) > 140:
        return ""
    if cjk_cnt / max(1, len(out)) < 0.45:
        return ""
    # Reject repetitive character spam ("哈哈哈哈哈哈哈哈")
    if len(set(out)) <= 2 and len(out) >= 6:
        return ""
    return out


def extract_pairs_from_message(
    dialog_ctx: str,
    msg: str,
    domain: str,
) -> list[tuple[str, str, str, str]]:
    """Return list of (ctx, target, domain, kind) where kind in ('chat_turn', 'sentence', 'clause')."""
    results: list[tuple[str, str, str, str]] = []
    d_ctx = dialog_ctx[-128:].strip()

    # 1. Direct message / whole-sentence turn (up to 44 chars — ideal for both Chiboard & 4-scheme)
    if 2 <= len(msg) <= 44:
        results.append((d_ctx, msg, domain, "chat_turn" if d_ctx else "sentence"))

    # 2. If multi-clause or longer message, also slice into natural clauses with progressive left context
    if len(msg) >= 10:
        sentences = [x.strip() for x in re.split(r"(?<=[。！？!?])", msg) if x.strip()]
        running_ctx = d_ctx
        for sent in sentences:
            sent_clean = sent.strip()
            if 6 <= len(sent_clean) <= 44 and sent_clean != msg and len(CJK_RE.findall(sent_clean)) >= 4:
                results.append((running_ctx[-128:], sent_clean, domain, "sentence"))

            # Split sentence into comma clauses (stripping trailing comma for 4-scheme clause typing)
            clauses = [c.strip() for c in re.split(r"[，,；;：:]", sent_clean) if c.strip()]
            if len(clauses) >= 2:
                local_ctx = running_ctx
                for cl in clauses:
                    cl_core = cl.rstrip("。！？!?")
                    cjk_n = len(CJK_RE.findall(cl_core))
                    if 2 <= len(cl_core) <= 22 and cjk_n >= 2 and cjk_n / len(cl_core) >= 0.5:
                        results.append((local_ctx[-128:], cl_core, domain, "clause"))
                    sep = "，" if (local_ctx and local_ctx[-1] not in "，。！？；：,.!?;:") else ""
                    local_ctx = (local_ctx + sep + cl)[-128:]
            sep_s = "。" if (running_ctx and running_ctx[-1] not in "，。！？；：,.!?;:") else ""
            running_ctx = (running_ctx + sep_s + sent_clean)[-128:]

    return results


def main() -> None:
    ap = argparse.ArgumentParser(
        description="Extract & PII-scrub conversational Chinese/ZH-EN IME pairs from a public-channel SQLite archive."
    )
    ap.add_argument(
        "--db-path",
        "--db",
        dest="db_path",
        default=os.environ.get("NEXIME_TG_ARCHIVE_DB", "archive.sqlite3"),
        help="Path to SQLite archive database (opened read-only via ?mode=ro).",
    )
    ap.add_argument(
        "--out",
        default="/tmp/tg_corpus_raw.jsonl.gz",
        help="Output gzipped JSONL path.",
    )
    ap.add_argument(
        "--allowlist-file",
        default=os.environ.get("NEXIME_TG_ALLOWLIST_FILE"),
        help="Optional text/JSON file of allowed public supergroup/channel IDs.",
    )
    ap.add_argument(
        "--denylist-file",
        default=os.environ.get("NEXIME_TG_DENYLIST_FILE"),
        help="Optional text/JSON file of excluded supergroup/channel IDs.",
    )
    ap.add_argument(
        "--bridge-bot",
        action="append",
        default=[],
        help="Optional <chat_id>:<bot_sender_id> pair for IRC/Matrix bridge bots whose '<nick>: ' prefix is stripped.",
    )
    ap.add_argument(
        "--forum-feed-chat",
        action="append",
        default=[],
        help="Optional <chat_id> (or comma-separated list) of forum feed channels to normalize.",
    )
    ap.add_argument("--max-per-chat", "--max_per_chat", dest="max_per_chat", type=int, default=450000)
    ap.add_argument("--max-total-pairs", "--max_total_pairs", dest="max_total_pairs", type=int, default=3200000)
    args = ap.parse_args()

    allow_chat_ids = load_chat_id_set(args.allowlist_file)
    deny_chat_ids = load_chat_id_set(args.denylist_file)
    bridge_bots = parse_bridge_bots(args.bridge_bot)
    forum_feed_chats = parse_int_csv(args.forum_feed_chat)

    t0 = time.time()
    db_resolved = os.path.expanduser(args.db_path)
    uri = f"file:{db_resolved}?mode=ro"
    conn = sqlite3.connect(uri, uri=True)
    cur = conn.cursor()

    bot_ids: set[int] = {
        int(r[0])
        for r in cur.execute(
            "SELECT id FROM users WHERE lower(coalesce(username, '')) LIKE '%bot'"
        )
    }
    print(f"[TG] Loaded {len(bot_ids)} bot user IDs to exclude.", flush=True)

    chats = cur.execute(
        """
        SELECT id, kind, coalesce(title, ''), coalesce(username, '')
        FROM chats
        WHERE kind IN ('supergroup', 'channel') AND id < -1000000000000
        ORDER BY id ASC
        """
    ).fetchall()

    allowed_chats = [
        c
        for c in chats
        if int(c[0]) not in deny_chat_ids and (not allow_chat_ids or int(c[0]) in allow_chat_ids)
    ]
    print(f"[TG] Scanning {len(allowed_chats)}/{len(chats)} allowed supergroups/channels...", flush=True)

    seen_pair_hashes: set[bytes] = set()
    domain_counts: Counter[str] = Counter()
    kind_counts: Counter[str] = Counter()
    chat_pair_counts: Counter[str] = Counter()
    total_written = 0

    tmp_out = args.out + ".tmp"
    with gzip.open(tmp_out, "wt", encoding="utf-8", compresslevel=5) as gz:
        for chat_idx, (chat_id, chat_kind, title, username) in enumerate(allowed_chats, start=1):
            chat_id = int(chat_id)
            domain = categorize_chat(title, username)
            chat_bridge_senders = bridge_bots.get(chat_id, set())

            # Fetch latest `max_per_chat` non-deleted messages in chronological order
            rows = cur.execute(
                """
                SELECT message_id, sender_id, date, reply_to, text
                FROM (
                    SELECT rowid, message_id, sender_id, date, reply_to, text
                    FROM messages
                    WHERE chat_id = ? AND deleted = 0 AND length(text) BETWEEN 2 AND 600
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
                )
                if not cleaned:
                    continue

                ts = parse_iso_ts(date_s)
                dialog_ctx = ""

                if chat_kind == "supergroup":
                    # Priority 1: Explicit reply_to chain (up to 2 ancestor turns)
                    if reply_to is not None and int(reply_to) in msg_cache:
                        p_txt, p_rep = msg_cache[int(reply_to)]
                        if p_rep is not None and int(p_rep) in msg_cache:
                            gp_txt, _ = msg_cache[int(p_rep)]
                            dialog_ctx = f"{gp_txt}。{p_txt}"
                        else:
                            dialog_ctx = p_txt
                    # Priority 2: Consecutive burst by same human sender within 90s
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
                    # Priority 3: Active room turn within 60s
                    elif recent_turns and 0 <= (ts - recent_turns[-1][0]) <= 60.0:
                        dialog_ctx = recent_turns[-1][2]

                msg_cache[int(msg_id)] = (cleaned, int(reply_to) if reply_to is not None else None)
                if len(msg_cache) > 6000:
                    msg_cache.popitem(last=False)
                recent_turns.append((ts, sender_id, cleaned))

                for ctx_s, tgt_s, dom, knd in extract_pairs_from_message(dialog_ctx, cleaned, domain):
                    # Deduplicate exact (ctx_tail, target) so repetitive memes don't flood
                    h = hashlib.blake2b(
                        f"{ctx_s[-32:]}\t{tgt_s}".encode("utf-8"), digest_size=8
                    ).digest()
                    if h in seen_pair_hashes:
                        continue
                    seen_pair_hashes.add(h)

                    rec = {"ctx": ctx_s, "out": tgt_s, "domain": dom, "kind": knd}
                    gz.write(json.dumps(rec, ensure_ascii=False) + "\n")
                    domain_counts[dom] += 1
                    kind_counts[knd] += 1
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
    sz_mb = os.path.getsize(args.out) / (1024 * 1024)
    summary = {
        "total_pairs": total_written,
        "size_mb": round(sz_mb, 2),
        "elapsed_sec": round(time.time() - t0, 1),
        "domains": dict(domain_counts),
        "kinds": dict(kind_counts),
        "top_chats": dict(chat_pair_counts.most_common(20)),
    }
    print(f"[TG DONE] {json.dumps(summary, ensure_ascii=False, indent=2)}", flush=True)


if __name__ == "__main__":
    main()
