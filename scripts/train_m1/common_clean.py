#!/usr/bin/env python3
"""Shared cleaning, PII/secret scrubbing, OpenCC t2s, and clause slicing for NexIME v4 corpora.

All harvested corpora (Telegram, live 2026 crawls, HuggingFace datasets) pass through these
uniform sanitizers so every output `.jsonl.gz` satisfies strict privacy, quality, and format rules:
  Record format: {"ctx": str, "out": str, "domain": str, "kind": str, "subsource": str}
"""

from __future__ import annotations

import gzip
import hashlib
import json
import os
from pathlib import Path
import re
from typing import Iterable, Iterator

CJK_RE = re.compile(r"[\u4e00-\u9fff]")
HANZI_ONLY_RE = re.compile(r"^[\u4e00-\u9fff]+$")
HTML_TAG_RE = re.compile(r"<[^>]{1,160}>")
CODE_FENCE_RE = re.compile(r"```[\s\S]*?```|~~~[\s\S]*?~~~")
MD_IMG_RE = re.compile(r"!\[[^\]]{0,120}\]\([^)]{1,300}\)")
MD_LINK_RE = re.compile(r"\[([^\[\]]{1,80})\]\((?:https?://|/)[^\s)]+\)")
URL_RE = re.compile(r"(?:https?://|tg://|t\.me/|www\.)\S+", re.IGNORECASE)
MENTION_RE = re.compile(r"@[A-Za-z0-9_\-\u4e00-\u9fff]{2,32}")
IMAGE_PLACEHOLDER_RE = re.compile(
    r"\[(?:image|图片|贴纸|动画表情|photo|sticker|video|语音|文件|表情|转发)\]",
    re.IGNORECASE,
)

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
    r"|\b\d{17}[\dXx]\b"  # CN ID card number
    r")"
)

SPAM_PHRASE_RE = re.compile(
    r"(?:今日人品|签到成功|抽奖活动|点击领|邀请码|车找人|合租车位|出账号|收账号|带价私|私聊交易|"
    r"免费领|福利羊毛|返利机器人|置顶消息|禁言处罚|自动回复|验证通过|欢迎新成员|加入本群|"
    r"USDT|TRC20|ERC20|合约带单|百倍币|空投福利|点击下方按钮|优惠礼包|购物礼金|转发抽奖|"
    r"扩关.*超话|互关互赞|兼职刷单|加微.*领|vx[:：]|微信同号|扫二维码)",
    re.IGNORECASE,
)

ALLOWED_CHARS_RE = re.compile(
    r"[^\u4e00-\u9fffA-Za-z0-9，。！？、；：（）《》“”‘’—…,.!?;:()\-+/#'\"%\s]"
)
MULTI_PUNCT_RE = re.compile(r"([，。！？、,.!?])\1{2,}")
TRAILING_HALF_PAREN_RE = re.compile(r"[（(]+$")

FULLWIDTH_ASCII = str.maketrans(
    "ＡＢＣＤＥＦＧＨＩＪＫＬＭＮＯＰＱＲＳＴＵＶＷＸＹＺ"
    "ａｂｃｄｅｆｇｈｉｊｋｌｍｎｏｐｑｒｓｔｕｖｗｘｙｚ"
    "０１２３４５６７８９",
    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789",
)

_T2S_CONVERTER = None
_T2S_TRIED = False


def get_t2s():
    """Return a cached OpenCC t2s converter if available, else None."""
    global _T2S_CONVERTER, _T2S_TRIED
    if not _T2S_TRIED:
        _T2S_TRIED = True
        try:
            from opencc import OpenCC
            _T2S_CONVERTER = OpenCC("t2s")
        except Exception:
            _T2S_CONVERTER = None
    return _T2S_CONVERTER


def to_simplified(text: str, use_opencc: bool = True) -> str:
    if not text:
        return ""
    if use_opencc:
        cc = get_t2s()
        if cc is not None:
            return cc.convert(text)
    return text


def clean_text_block(raw: str, max_chars: int = 800, use_opencc: bool = True) -> str:
    """Clean a raw text paragraph/post into clean Simplified Chinese + optional inline ASCII."""
    if not raw or len(raw) < 2:
        return ""
    s = raw.strip().translate(FULLWIDTH_ASCII)
    if s.startswith("/") or s.startswith("!"):
        return ""

    s = CODE_FENCE_RE.sub(" ", s)
    s = s.replace("`", "")
    s = HTML_TAG_RE.sub(" ", s)
    s = MD_IMG_RE.sub(" ", s)
    s = MD_LINK_RE.sub(r"\1", s)
    s = IMAGE_PLACEHOLDER_RE.sub(" ", s)
    s = URL_RE.sub(" ", s)
    s = MENTION_RE.sub(" ", s)

    if SECRET_OR_PII_RE.search(s) or SPAM_PHRASE_RE.search(s):
        return ""

    s = to_simplified(s, use_opencc=use_opencc)

    lines = [ln.strip() for ln in s.splitlines() if ln.strip()]
    if not lines:
        return ""

    cleaned_lines: list[str] = []
    for ln in lines:
        ln = ALLOWED_CHARS_RE.sub("", ln).strip()
        ln = TRAILING_HALF_PAREN_RE.sub("", ln).strip()
        if ln:
            cleaned_lines.append(ln)
    if not cleaned_lines:
        return ""

    out = ""
    for pt in cleaned_lines:
        if not out:
            out = pt
        elif out[-1] in "，。！？；：,.!?;:":
            out += pt
        else:
            out += "，" + pt
        if len(out) >= max_chars:
            break

    out = out[:max_chars]
    out = MULTI_PUNCT_RE.sub(r"\1", out)
    out = re.sub(r"[ \t]{2,}", " ", out)
    out = re.sub(r"(?<=[\u4e00-\u9fff])\s+(?=[\u4e00-\u9fff])", "", out)
    out = out.strip(" ，,、；;：:")

    cjk_cnt = len(CJK_RE.findall(out))
    if cjk_cnt < 2:
        return ""
    if cjk_cnt / max(1, len(out)) < 0.45:
        return ""
    if len(set(out)) <= 2 and len(out) >= 6:
        return ""
    return out


def extract_pairs_from_text(
    dialog_ctx: str,
    text: str,
    domain: str,
    subsource: str = "",
    max_pairs: int = 12,
) -> list[dict[str, str]]:
    """Slice a cleaned utterance/document into `(ctx, out, domain, kind, subsource)` training pairs."""
    results: list[dict[str, str]] = []
    d_ctx = dialog_ctx[-128:].strip()

    def _emit(c: str, t: str, k: str) -> None:
        if len(results) >= max_pairs:
            return
        t = t.strip(" ，,、；;：:")
        if not (2 <= len(t) <= 44):
            return
        cjk_n = len(CJK_RE.findall(t))
        if cjk_n < 2 or cjk_n / len(t) < 0.45:
            return
        if len(set(t)) <= 2 and len(t) >= 6:
            return
        results.append(
            {
                "ctx": c[-128:].strip(),
                "out": t,
                "domain": domain,
                "kind": k,
                "subsource": subsource,
            }
        )

    if 2 <= len(text) <= 44:
        _emit(d_ctx, text, "chat_turn" if d_ctx else "sentence")

    if len(text) >= 10:
        sentences = [x.strip() for x in re.split(r"(?<=[。！？!?])", text) if x.strip()]
        running_ctx = d_ctx
        for sent in sentences:
            if len(results) >= max_pairs:
                break
            sent_clean = sent.strip()
            if 6 <= len(sent_clean) <= 44 and sent_clean != text and len(CJK_RE.findall(sent_clean)) >= 4:
                _emit(running_ctx, sent_clean, "sentence")

            clauses = [c.strip() for c in re.split(r"[，,；;：:]", sent_clean) if c.strip()]
            if len(clauses) >= 2:
                local_ctx = running_ctx
                for cl in clauses:
                    if len(results) >= max_pairs:
                        break
                    cl_core = cl.rstrip("。！？!?")
                    cjk_n = len(CJK_RE.findall(cl_core))
                    if 2 <= len(cl_core) <= 24 and cjk_n >= 2 and cjk_n / len(cl_core) >= 0.5:
                        _emit(local_ctx, cl_core, "clause")
                    sep = "，" if (local_ctx and local_ctx[-1] not in "，。！？；：,.!?;:") else ""
                    local_ctx = (local_ctx + sep + cl)[-128:]
            sep_s = "。" if (running_ctx and running_ctx[-1] not in "，。！？；：,.!?;:") else ""
            running_ctx = (running_ctx + sep_s + sent_clean)[-128:]

    return results


def pair_hash(ctx: str, out: str) -> bytes:
    return hashlib.blake2b(f"{ctx[-32:]}\t{out}".encode("utf-8"), digest_size=8).digest()


def sha256_file(path: str | Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            chunk = f.read(8 * 1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


class PackWriter:
    """Streaming deduplicated gzipped JSONL writer with per-subsource & kind telemetry."""

    def __init__(
        self,
        out_path: str | Path,
        pack_name: str,
        license_info: str,
        max_rows: int = 3_000_000,
    ) -> None:
        self.out_path = Path(out_path)
        self.out_path.parent.mkdir(parents=True, exist_ok=True)
        self.tmp_path = Path(str(self.out_path) + ".tmp")
        self.pack_name = pack_name
        self.license_info = license_info
        self.max_rows = max_rows
        self._gz = gzip.open(self.tmp_path, "wt", encoding="utf-8", compresslevel=5)
        self._seen: set[bytes] = set()
        self.total_rows = 0
        self.ctx_rows = 0
        self.char_sum = 0
        self.subsource_counts: dict[str, int] = {}
        self.domain_counts: dict[str, int] = {}
        self.kind_counts: dict[str, int] = {}

    def full(self) -> bool:
        return self.total_rows >= self.max_rows

    def write_record(self, rec: dict[str, str]) -> bool:
        if self.total_rows >= self.max_rows:
            return False
        ctx = rec.get("ctx", "")
        out = rec.get("out", "")
        if not out:
            return False
        h = pair_hash(ctx, out)
        if h in self._seen:
            return False
        self._seen.add(h)
        self._gz.write(json.dumps(rec, ensure_ascii=False) + "\n")
        self.total_rows += 1
        if ctx:
            self.ctx_rows += 1
        self.char_sum += len(out)
        sub = rec.get("subsource", "") or self.pack_name
        dom = rec.get("domain", "")
        knd = rec.get("kind", "")
        self.subsource_counts[sub] = self.subsource_counts.get(sub, 0) + 1
        self.domain_counts[dom] = self.domain_counts.get(dom, 0) + 1
        self.kind_counts[knd] = self.kind_counts.get(knd, 0) + 1
        return True

    def write_many(self, recs: Iterable[dict[str, str]]) -> int:
        added = 0
        for r in recs:
            if self.write_record(r):
                added += 1
            if self.full():
                break
        return added

    def close(self) -> dict[str, object]:
        self._gz.close()
        os.replace(self.tmp_path, self.out_path)
        size_mb = round(self.out_path.stat().st_size / (1024 * 1024), 2)
        digest = sha256_file(self.out_path)
        stats = {
            "pack_name": self.pack_name,
            "filename": self.out_path.name,
            "license": self.license_info,
            "rows": self.total_rows,
            "ctx_ratio": round(self.ctx_rows / max(1, self.total_rows), 4),
            "avg_out_chars": round(self.char_sum / max(1, self.total_rows), 2),
            "size_mb": size_mb,
            "sha256": digest,
            "subsources": self.subsource_counts,
            "domains": self.domain_counts,
            "kinds": self.kind_counts,
        }
        stats_path = Path(str(self.out_path) + ".stats.json")
        stats_path.write_text(json.dumps(stats, ensure_ascii=False, indent=2), encoding="utf-8")
        return stats
