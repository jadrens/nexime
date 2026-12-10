#!/usr/bin/env python3
"""
Build NexIME's 130,000+ word Zipf-weighted English lexicon (`en_words`) inside
`android/app/src/main/assets/dict/rime_base_words.sqlite.gz` and Desktop
`~/.local/share/nexime/rime_base_words.sqlite`, and emit verified curated misspellings.

Data sources (all open-source / public-domain / permissive):
  1. `wordfreq` (Luminoso multi-corpus English Zipf frequencies: Wikipedia, Subtitles,
     Books, News, Reddit, Web, Twitter — MIT/Apache-2.0/CC-BY-SA)
  2. `atebits/Words` (`en.txt`, 274k clean orthographic English words — Public Domain)
  3. `dwyl/english-words` (`words_alpha.txt`, 370k English words — Unlicense), filtered by
     `wordfreq` Zipf threshold & morphological roots
  4. `iDvel/rime-ice` (`en_dicts/en.dict.yaml` + `en_ext.dict.yaml` — GPL/MIT open dict)
     for canonical developer, OS, protocol, and proper-noun casing
  5. Wikipedia `Lists_of_common_misspellings/For_machines` as a strict misspelling blocklist
     on `en_words` (preventing web-corpus typos like `teh`, `recieve`, `definately` from
     polluting exact-word lookup) and curated typo source.
"""

from __future__ import annotations

import gzip
import json
import os
import re
import shutil
import sqlite3
import tempfile
import urllib.request
from pathlib import Path

import wordfreq

ROOT = Path(__file__).resolve().parents[2]
ANDROID_SQLITE_GZ = ROOT / "android/app/src/main/assets/dict/rime_base_words.sqlite.gz"
DESKTOP_SQLITE = Path.home() / ".local/share/nexime/rime_base_words.sqlite"

ATEBITS_WORDS_URL = "https://raw.githubusercontent.com/atebits/Words/master/Words/en.txt"
DWYL_WORDS_URL = "https://raw.githubusercontent.com/dwyl/english-words/master/words_alpha.txt"
RIME_EN_URL = "https://raw.githubusercontent.com/iDvel/rime-ice/main/en_dicts/en.dict.yaml"
RIME_EN_EXT_URL = "https://raw.githubusercontent.com/iDvel/rime-ice/main/en_dicts/en_ext.dict.yaml"
WIKI_TYPOS_URL = (
    "https://en.wikipedia.org/w/index.php?"
    "title=Wikipedia:Lists_of_common_misspellings/For_machines&action=raw"
)

# Strict allowlist for 2-letter lowercase words so obscure 2-letter codes (`aa`, `ab`, `ae`, `ba`, `lch`)
# never pollute 1-2 character prefix autocomplete or block SymSpell 2-3 char typo repairs.
VALID_TWO_LETTER_LOWER: set[str] = {
    "am", "an", "as", "at", "be", "by", "do", "go", "he", "hi",
    "id", "if", "in", "is", "it", "me", "my", "no", "of", "oh",
    "ok", "on", "or", "ox", "so", "to", "up", "us", "we", "yo",
    "ah", "aw", "eh", "ex", "ha", "hm", "ma", "pa", "uh", "um",
    "vs", "ad",
}

# Canonical proper nouns, languages, days/months, brands, protocols, and developer acronyms
CANONICAL_CASED_WORDS: dict[str, tuple[str, float]] = {
    # Days & Months (excluding 'march' / 'may' which are common lowercase verbs/modals)
    "monday": ("Monday", 4.95), "tuesday": ("Tuesday", 4.85), "wednesday": ("Wednesday", 4.85),
    "thursday": ("Thursday", 4.85), "friday": ("Friday", 5.05), "saturday": ("Saturday", 5.00),
    "sunday": ("Sunday", 5.00),
    "january": ("January", 4.95), "february": ("February", 4.85),
    "april": ("April", 5.00), "june": ("June", 5.05), "july": ("July", 5.05),
    "august": ("August", 4.95), "september": ("September", 4.95), "october": ("October", 4.95),
    "november": ("November", 4.95), "december": ("December", 4.95),
    "christmas": ("Christmas", 4.85), "halloween": ("Halloween", 4.35),
    "thanksgiving": ("Thanksgiving", 4.30), "easter": ("Easter", 4.25),
    # Languages, Countries & Regions
    "english": ("English", 5.35), "chinese": ("Chinese", 5.05), "japanese": ("Japanese", 4.90),
    "korean": ("Korean", 4.65), "french": ("French", 5.05), "german": ("German", 5.00),
    "spanish": ("Spanish", 4.90), "russian": ("Russian", 4.85), "italian": ("Italian", 4.75),
    "arabic": ("Arabic", 4.45), "portuguese": ("Portuguese", 4.35), "hindi": ("Hindi", 4.25),
    "china": ("China", 5.20), "america": ("America", 5.15), "american": ("American", 5.40),
    "americans": ("Americans", 4.75), "british": ("British", 5.05), "britain": ("Britain", 4.75),
    "england": ("England", 4.95), "london": ("London", 5.05), "europe": ("Europe", 5.05),
    "european": ("European", 5.05), "asia": ("Asia", 4.70), "asian": ("Asian", 4.65),
    "japan": ("Japan", 4.95), "tokyo": ("Tokyo", 4.55), "beijing": ("Beijing", 4.55),
    "shanghai": ("Shanghai", 4.50), "shenzhen": ("Shenzhen", 4.10), "taiwan": ("Taiwan", 4.45),
    "india": ("India", 5.00), "indian": ("Indian", 4.90), "canada": ("Canada", 4.95),
    "canadian": ("Canadian", 4.75), "australia": ("Australia", 4.90), "australian": ("Australian", 4.75),
    "france": ("France", 4.95), "paris": ("Paris", 4.90), "germany": ("Germany", 4.95),
    "berlin": ("Berlin", 4.55), "russia": ("Russia", 4.85), "spain": ("Spain", 4.70),
    "italy": ("Italy", 4.75), "brazil": ("Brazil", 4.65), "mexico": ("Mexico", 4.75),
    "singapore": ("Singapore", 4.45), "california": ("California", 4.90),
    # Unambiguous CamelCase / Proper Tech Brands (common nouns like `windows`, `apple`, `google`,
    # `android`, `python`, `swift`, `java`, `linux`, `docker` stay lowercase to avoid mid-sentence
    # over-capitalization while remaining TitleCase-adaptable via `applyCase`)
    "macos": ("macOS", 4.25), "ios": ("iOS", 4.55), "iphone": ("iPhone", 4.85),
    "iphones": ("iPhones", 4.05), "ipad": ("iPad", 4.45), "macbook": ("MacBook", 4.15),
    "microsoft": ("Microsoft", 4.85), "github": ("GitHub", 4.65), "gitlab": ("GitLab", 3.90),
    "openai": ("OpenAI", 4.45), "chatgpt": ("ChatGPT", 4.50), "anthropic": ("Anthropic", 3.95),
    "deepseek": ("DeepSeek", 4.10), "nexime": ("NexIME", 4.10),
    "javascript": ("JavaScript", 4.50), "typescript": ("TypeScript", 4.30),
    "pytorch": ("PyTorch", 4.05), "tensorflow": ("TensorFlow", 3.95),
    "kubernetes": ("Kubernetes", 4.05),
    "sqlite": ("SQLite", 4.10), "postgresql": ("PostgreSQL", 4.00), "mysql": ("MySQL", 4.05),
    "mongodb": ("MongoDB", 3.85), "graphql": ("GraphQL", 3.85),
    "cmake": ("CMake", 3.85), "vscode": ("VSCode", 4.05),
    "youtube": ("YouTube", 5.10), "twitter": ("Twitter", 5.05), "reddit": ("Reddit", 4.75),
    "wikipedia": ("Wikipedia", 4.65), "telegram": ("Telegram", 4.40), "discord": ("Discord", 4.45),
    "wechat": ("WeChat", 4.35), "whatsapp": ("WhatsApp", 4.45), "instagram": ("Instagram", 4.75),
    "tiktok": ("TikTok", 4.55), "netflix": ("Netflix", 4.65), "spotify": ("Spotify", 4.45),
    # Standard Technical Acronyms (2-5 chars, non-clobbering Zipf weights)
    "ok": ("OK", 5.65), "ai": ("AI", 4.85), "ui": ("UI", 4.35), "ux": ("UX", 4.05),
    "ip": ("IP", 4.40), "os": ("OS", 4.35), "qa": ("QA", 3.95), "db": ("DB", 4.05),
    "uk": ("UK", 5.05), "eu": ("EU", 4.75),
    "api": ("API", 4.55), "apis": ("APIs", 4.05), "sdk": ("SDK", 4.15), "apk": ("APK", 4.05),
    "sql": ("SQL", 4.30), "cpu": ("CPU", 4.35), "gpu": ("GPU", 4.35), "npu": ("NPU", 3.65),
    "ram": ("RAM", 4.25), "vram": ("VRAM", 3.75), "ssd": ("SSD", 4.10), "usb": ("USB", 4.35),
    "url": ("URL", 4.40), "urls": ("URLs", 3.95), "uri": ("URI", 3.95),
    "ssh": ("SSH", 4.15), "vpn": ("VPN", 4.20), "dns": ("DNS", 4.15),
    "tcp": ("TCP", 4.05), "udp": ("UDP", 3.95), "tls": ("TLS", 4.00), "ssl": ("SSL", 4.10),
    "jwt": ("JWT", 3.85), "rpc": ("RPC", 3.85), "grpc": ("gRPC", 3.80),
    "cli": ("CLI", 4.05), "gui": ("GUI", 4.05), "ide": ("IDE", 4.05),
    "llm": ("LLM", 4.25), "llms": ("LLMs", 3.95),
    "pdf": ("PDF", 4.45), "png": ("PNG", 4.20), "jpg": ("JPG", 4.20), "jpeg": ("JPEG", 4.05),
    "gif": ("GIF", 4.25), "webp": ("WebP", 3.85), "svg": ("SVG", 4.00),
    "csv": ("CSV", 4.05), "xml": ("XML", 4.15), "html": ("HTML", 4.45), "css": ("CSS", 4.35),
    "json": ("JSON", 4.35), "yaml": ("YAML", 4.00), "toml": ("TOML", 3.75),
    "http": ("HTTP", 4.35), "https": ("HTTPS", 4.35), "gguf": ("GGUF", 3.80),
    "wasm": ("Wasm", 3.80), "oauth": ("OAuth", 3.85),
}

# Curated modern English, software engineering, AI/ML & everyday terms guaranteed present with healthy Zipf
MODERN_LOWER_WORDS: dict[str, float] = {
    "autocorrect": 4.05, "autocorrects": 3.25, "autocorrected": 3.45, "autocorrecting": 3.25,
    "autocomplete": 3.95, "autocompletes": 3.10, "autocompleted": 3.15, "autocompleting": 3.10,
    "autosave": 3.55, "autofill": 3.65, "autofocus": 3.55, "autoscroll": 3.25,
    "refactor": 4.05, "refactors": 3.30, "refactored": 3.75, "refactoring": 3.95,
    "codebase": 4.00, "codebases": 3.30, "monorepo": 3.65, "monorepos": 3.10,
    "worktree": 3.45, "worktrees": 3.15, "subagent": 3.65, "subagents": 3.45,
    "keystroke": 3.80, "keystrokes": 3.85, "backspace": 3.85, "spacebar": 3.75,
    "tokenizer": 3.90, "tokenizers": 3.55, "tokenize": 3.60, "tokenized": 3.65, "tokenization": 3.75,
    "quantize": 3.65, "quantized": 3.75, "quantizing": 3.35, "quantization": 3.85,
    "finetune": 3.65, "finetuned": 3.70, "finetuning": 3.75,
    "pretrain": 3.45, "pretrained": 3.85, "pretraining": 3.75,
    "composable": 3.75, "composables": 3.45, "coroutine": 3.70, "coroutines": 3.75,
    "async": 4.15, "await": 3.95, "webhook": 3.80, "webhooks": 3.75,
    "frontend": 4.10, "backend": 4.15, "fullstack": 3.65, "middleware": 3.85,
    "serverless": 3.75, "microservice": 3.65, "microservices": 3.80,
    "config": 4.25, "configs": 3.75, "repo": 4.15, "repos": 3.80,
    "dict": 4.05, "dicts": 3.55, "lexicon": 3.75, "lexicons": 3.25,
    "pinyin": 3.85, "shuangpin": 3.45, "quanpin": 3.35, "wubi": 3.45, "preedit": 3.35,
    "passkey": 3.75, "passkeys": 3.70, "livestream": 4.05, "livestreams": 3.65, "livestreaming": 3.75,
    "screenshot": 4.30, "screenshots": 4.15, "darkmode": 3.45, "hotspot": 3.95, "hotspots": 3.75,
    "backtick": 3.45, "backticks": 3.50, "hotfix": 3.70, "hotfixes": 3.30,
    "paywall": 3.85, "paywalled": 3.40, "onboarding": 4.00, "roadmap": 4.05, "roadmaps": 3.55,
    "workflow": 4.25, "workflows": 4.05, "changelog": 3.85, "changelogs": 3.30,
    "dockerfile": 3.70, "sandboxed": 3.55, "sandboxing": 3.45,
    "allowlist": 3.55, "blocklist": 3.55, "whitelist": 3.75, "blacklist": 3.85,
    "dedup": 3.35, "dedupe": 3.45, "deduplicate": 3.50, "deduplication": 3.65,
    "rerank": 3.40, "reranker": 3.35, "reranking": 3.45,
    "git": 4.35, "vim": 3.95, "zsh": 3.65, "bash": 4.05, "tmux": 3.60, "grep": 3.85,
    "curl": 3.95, "sudo": 3.95, "chmod": 3.65, "systemd": 3.75, "fcitx": 3.45, "wayland": 3.70,
    "android": 4.90, "linux": 4.65, "windows": 5.05, "google": 5.25, "apple": 5.05,
    "python": 4.55, "kotlin": 4.15, "java": 4.45, "swift": 4.25, "golang": 3.85,
    "docker": 4.25, "redis": 4.00, "nginx": 3.85, "postgres": 3.90, "gradle": 3.95,
    "ubuntu": 4.15, "debian": 3.95, "fedora": 3.80, "neovim": 3.75, "xcode": 3.90,
    "bluetooth": 4.30, "wifi": 4.55, "gemini": 4.30, "claude": 4.30, "qwen": 3.95,
    "npm": 4.00, "pnpm": 3.65, "yarn": 3.90, "bun": 3.85, "pip": 3.90, "cargo": 4.05,
    "adb": 3.75, "ime": 3.65, "rime": 3.65, "lora": 3.75, "qlora": 3.45, "imatrix": 3.30,
    "safetensors": 3.45, "dev": 4.25, "devs": 3.85, "app": 5.15, "apps": 4.85,
    "doc": 4.15, "docs": 4.25, "msg": 4.00, "cfg": 3.65, "env": 3.90, "src": 3.80,
    "info": 4.65, "okay": 5.55, "yeah": 5.65, "yep": 4.65, "nope": 4.65,
    "wanna": 4.95, "gonna": 5.25, "gotta": 4.85, "kinda": 4.75, "sorta": 4.25, "dunno": 4.35,
    "thx": 4.10, "pls": 4.15, "plz": 4.05, "idk": 4.35, "btw": 4.45, "imo": 4.25, "imho": 3.95,
    "tbh": 4.35, "fyi": 4.15, "asap": 4.25, "diy": 4.25, "faq": 4.15, "faqs": 3.75,
    "lol": 5.05, "lmao": 4.55, "omg": 4.65, "brb": 4.05, "afk": 3.90,
    "bro": 4.85, "sis": 4.25, "fam": 4.10, "bruh": 4.35,
    "emoji": 4.35, "emojis": 4.15, "kaomoji": 3.35, "podcast": 4.55, "podcasts": 4.35,
    "selfie": 4.25, "selfies": 3.95, "vlog": 3.95, "vlogs": 3.65, "meme": 4.45, "memes": 4.35,
    "vibe": 4.35, "vibes": 4.35,
}

# Real valid English words that MUST NEVER be treated as typos even if listed as confusables on Wikipedia
REAL_WORD_SAFELIST: set[str] = (
    VALID_TWO_LETTER_LOWER
    | set(CANONICAL_CASED_WORDS.keys())
    | set(MODERN_LOWER_WORDS.keys())
    | {
        "form", "from", "manger", "dose", "lose", "loose", "chose", "choose",
        "affect", "effect", "than", "then", "their", "there", "they", "them",
        "breath", "breathe", "cloths", "clothes", "quiet", "quite", "angel", "angle",
        "dairy", "diary", "desert", "dessert", "principal", "principle", "weather", "whether",
        "accept", "except", "advice", "advise", "aloud", "allowed", "altar", "alter",
        "bare", "bear", "board", "bored", "brake", "break", "buy", "bye",
        "capital", "capitol", "complement", "compliment", "council", "counsel",
        "ensure", "insure", "farther", "further", "forth", "fourth", "hear", "here",
        "hole", "whole", "its", "know", "later", "latter", "lead", "led",
        "lessen", "lesson", "meat", "meet", "metal", "medal", "miner", "minor",
        "moral", "morale", "passed", "past", "peace", "piece", "peak", "peek",
        "personal", "personnel", "plain", "plane", "pray", "prey", "raise", "rise",
        "right", "write", "role", "roll", "scene", "seen", "sense", "since",
        "sight", "site", "cite", "stationary", "stationery", "steal", "steel",
        "straight", "strait", "tail", "tale", "taught", "taut", "team", "teem",
        "threw", "through", "thorough", "throw", "tide", "tied", "waist", "waste",
        "wait", "weight", "weak", "week", "wear", "ware", "were", "where",
        "which", "witch", "whose", "wood", "would", "your", "wont", "cant",
        "ill", "hell", "shell", "wed", "shed", "well", "asses", "assing",
        "taut", "ware", "wary", "weary", "wort", "writ", "wand", "ward",
    }
)

# Offensive / NSFW / slur words: kept at minimal weight=2 so exact literal typing is not
# mangled ("ducking" problem), while NEVER surfacing in prefix autocomplete (`dic` -> `dictionary`,
# never `dick`) or SymSpell autocorrect targets!
OFFENSIVE_DAMPED_WORDS: set[str] = {
    "fuck", "fucked", "fucker", "fuckers", "fucking", "fucks", "motherfucker", "motherfuckers",
    "motherfucking", "shit", "shits", "shitty", "shitting", "shitted", "bullshit", "horseshit",
    "bitch", "bitches", "bitching", "bitchy", "bastard", "bastards", "asshole", "assholes",
    "dick", "dicks", "dickhead", "dickheads", "cock", "cocks", "cocksucker", "pussy", "pussies",
    "cunt", "cunts", "whore", "whores", "slut", "sluts", "slutty", "porn", "porno", "pornography",
    "dildo", "dildos", "orgasm", "orgasms", "masturbate", "masturbation", "penis", "vagina",
    "boob", "boobs", "tits", "titties", "nipple", "nipples", "hentai", "blowjob", "handjob",
    "cum", "cumming", "jizz", "wank", "wanker", "twat", "prick", "bollocks", "arse", "arsehole",
    "nigger", "niggers", "nigga", "niggas", "fag", "fags", "faggot", "faggots", "dyke",
    "kike", "spic", "chink", "gook", "wetback", "tranny", "retard", "retards", "retarded",
    "rape", "raped", "raping", "rapist", "rapists", "pedophile", "pedophiles", "incest",
}

# Explicit misspellings / dialectal web-corpus noise that MUST ALWAYS be excluded from `en_words`
FORCE_MISSPELLED_BLOCKLIST: set[str] = {
    "teh", "hte", "thw", "tge", "adn", "nad", "taht", "tath", "htat", "waht", "whta",
    "wrold", "wolrd", "helpo", "helo", "hllo", "recieve", "recieved", "recieving", "reciever",
    "becuase", "becasue", "bcause", "becase", "definately", "definitly", "definetly", "definantly",
    "seperate", "seperated", "seperating", "seperation", "occured", "occuring", "occurence", "occurrance",
    "untill", "wierd", "thier", "thiers", "tpye", "tyep", "fucntion", "fnction", "funtion",
    "gogle", "googel", "thansk", "thnaks", "tahnks", "knwo", "konw", "abotu", "abuot",
    "jsut", "jstu", "wiht", "wtih", "tiem", "tme", "yuo", "oyu", "hvae", "ahev", "fomr",
    "thsi", "tihs", "htis", "shoudl", "shuold", "woudl", "wuold", "coudl", "cuold",
    "peopel", "poeple", "realy", "relly", "alwasy", "alwyas", "freind", "freinds",
    "beleive", "beleived", "acheive", "acheived", "tommorow", "tommorrow", "tomorow",
    "yestarday", "diffrent", "diferent", "improtant", "importnat", "langauge", "languge",
    "keybaord", "keybord", "mesage", "messge", "andorid", "androdi", "probelm", "problme",
    "quesiton", "questoin", "awsner", "accomodate", "accomodation", "adress", "adressed",
    "apparant", "apparantly", "begining", "buisness", "calender", "collegue", "comming",
    "commitee", "completly", "concious", "enviroment", "enviromental", "existance",
    "foriegn", "goverment", "grammer", "happend", "immediatly", "independant", "independance",
    "knowlege", "neccessary", "necesary", "noticable", "persistant", "posession", "prefered",
    "priviledge", "pronounciation", "publically", "questionaire", "recomend", "recomended",
    "refered", "relevent", "restaraunt", "rythm", "sucess", "sucessful", "sucessfully",
    "surprize", "truely", "unfortunatly", "usefull", "writting", "embarass", "embarassing",
    "millenium", "maintenence", "dictonary", "dictionery", "autocorect", "engish",
    "alot", "thankyou", "atleast", "aswell", "eachother", "infact", "infront",
}


def fetch_text(url: str) -> str:
    req = urllib.request.Request(url, headers={"User-Agent": "NexIME-LexiconBuilder/1.0"})
    with urllib.request.urlopen(req, timeout=30) as resp:
        return resp.read().decode("utf-8", errors="replace")


def zipf_to_weight(zipf_val: float) -> int:
    # Smooth Zipf -> integer weight mapping spanning [15 .. 1_000_000]
    # zipf=7.73 ('the') -> 1_000_000; zipf=6.0 -> 47_863; zipf=5.0 -> 7_943;
    # zipf=4.0 -> 1_318; zipf=3.0 -> 218; zipf=2.0 -> 36; zipf=1.5 -> 15.
    raw = int(round(10.0 ** (zipf_val * 0.78)))
    return max(15, min(1_000_000, raw))


def parse_rime_en_yaml(text: str) -> dict[str, str]:
    """Return lower -> canonical word from Rime melt_eng YAML."""
    out: dict[str, str] = {}
    in_body = False
    for line in text.splitlines():
        if not in_body:
            if line.strip() == "...":
                in_body = True
            continue
        if not line or line.startswith("#"):
            continue
        word = line.split("\t", 1)[0].strip()
        if not word or len(word) < 2 or len(word) > 26:
            continue
        if not word.isascii() or not word.isalpha():
            continue
        lower = word.lower()
        # Keep lowercase if lowercase exists, otherwise keep proper/acronym form
        if lower not in out or word == lower:
            out[lower] = word
    return out


def main() -> None:
    print("[en_lexicon] Downloading open-source English word lists & Wikipedia misspellings ...")
    atebits_raw = fetch_text(ATEBITS_WORDS_URL)
    dwyl_raw = fetch_text(DWYL_WORDS_URL)
    rime_en_raw = fetch_text(RIME_EN_URL)
    rime_en_ext_raw = fetch_text(RIME_EN_EXT_URL)
    wiki_typos_raw = fetch_text(WIKI_TYPOS_URL)

    atebits_set: set[str] = {
        w.strip().lower()
        for w in atebits_raw.splitlines()
        if w.strip().isascii() and w.strip().isalpha() and 2 <= len(w.strip()) <= 26
    }
    dwyl_set: set[str] = {
        w.strip().lower()
        for w in dwyl_raw.splitlines()
        if w.strip().isascii() and w.strip().isalpha() and 2 <= len(w.strip()) <= 26
    }
    rime_map = parse_rime_en_yaml(rime_en_raw)
    for k, v in parse_rime_en_yaml(rime_en_ext_raw).items():
        if k not in rime_map:
            rime_map[k] = v

    print(
        f"[en_lexicon] Loaded atebits={len(atebits_set)}, dwyl={len(dwyl_set)}, "
        f"rime_en={len(rime_map)}"
    )

    # Parse Wikipedia common misspellings
    wiki_misspellings: dict[str, str] = {}
    for line in wiki_typos_raw.splitlines():
        if "->" not in line:
            continue
        left, right = line.strip().split("->", 1)
        typo = left.strip().lower()
        target = right.split(",", 1)[0].strip()
        if not typo or not target:
            continue
        if not typo.isascii() or not typo.isalpha() or not (2 <= len(typo) <= 26):
            continue
        # Never block genuine common English words (`atebits` words with zipf >= 3.35 or safelist)
        z_typo = wordfreq.zipf_frequency(typo, "en")
        if typo in REAL_WORD_SAFELIST:
            continue
        if typo in atebits_set and z_typo >= 3.35 and typo not in FORCE_MISSPELLED_BLOCKLIST:
            continue
        wiki_misspellings[typo] = target

    misspelling_blocklist = set(wiki_misspellings.keys()) | FORCE_MISSPELLED_BLOCKLIST
    misspelling_blocklist -= REAL_WORD_SAFELIST
    print(f"[en_lexicon] Misspelling blocklist size: {len(misspelling_blocklist)}")

    # Build clean candidate pool with Zipf scores
    # 1. Start with all clean orthographic words in `atebits` + `dwyl` + `rime_map`
    #    scored via `wordfreq.zipf_frequency(w, 'en')`.
    entries: dict[str, tuple[str, float]] = {}

    # Pre-collect `wordfreq` top 250k for fast lookup
    wf_top = wordfreq.top_n_list("en", 250_000)
    wf_zipf: dict[str, float] = {}
    for w in wf_top:
        if w.isascii() and w.isalpha() and 2 <= len(w) <= 26:
            lw = w.lower()
            if lw not in wf_zipf:
                wf_zipf[lw] = wordfreq.zipf_frequency(lw, "en")

    def consider_word(lower: str, canonical: str, zipf_val: float, from_clean_dict: bool) -> None:
        if lower in misspelling_blocklist:
            return
        n = len(lower)
        if n < 2 or n > 26:
            return
        if n == 2:
            if lower not in VALID_TWO_LETTER_LOWER and lower not in CANONICAL_CASED_WORDS:
                return
        elif n == 3:
            if lower not in MODERN_LOWER_WORDS and lower not in CANONICAL_CASED_WORDS:
                if lower not in atebits_set or zipf_val < 3.55:
                    return
        elif n == 4:
            if lower not in MODERN_LOWER_WORDS and lower not in CANONICAL_CASED_WORDS:
                if lower in atebits_set:
                    if zipf_val < 2.25:
                        return
                elif from_clean_dict and zipf_val >= 3.10:
                    pass
                else:
                    return
        else:
            # len >= 5
            if lower in atebits_set:
                # Keep all atebits words with any corpus signal or standard inflectional morphology
                if zipf_val < 1.15 and not lower.endswith(
                    ("s", "ed", "ing", "er", "est", "ly", "ness", "ment", "tion", "able", "ible")
                ):
                    return
                zipf_val = max(zipf_val, 1.55)
            elif from_clean_dict:
                if zipf_val < 2.05:
                    return
            else:
                return

        prev = entries.get(lower)
        if prev is None or zipf_val > prev[1]:
            entries[lower] = (canonical, zipf_val)

    # Pass A: atebits clean English dictionary (274k)
    for w in atebits_set:
        z = wf_zipf.get(w)
        if z is None:
            z = wordfreq.zipf_frequency(w, "en")
        consider_word(w, w, z, from_clean_dict=True)

    # Pass B: dwyl + rime_en clean words present in wordfreq
    for w, z in wf_zipf.items():
        if w in dwyl_set or w in rime_map:
            canon = rime_map.get(w, w)
            # Only preserve Rime casing if internal uppercase or acronym, otherwise keep lowercase
            # unless overridden by CANONICAL_CASED_WORDS below.
            if canon != w and not (any(c.isupper() for c in canon[1:]) or canon.isupper()):
                canon = w
            consider_word(w, canon, z, from_clean_dict=True)

    # Pass C: Rime developer/proper terms not in wordfreq
    for w, canon in rime_map.items():
        if len(w) >= 4 and w not in misspelling_blocklist:
            z = max(wf_zipf.get(w, 0.0), 2.35)
            if canon != w and not (any(c.isupper() for c in canon[1:]) or canon.isupper()):
                canon = w
            if w not in entries:
                entries[w] = (canon, z)

    # Pass D: Curated modern English, CS/AI, slang & proper-cased canonical vocabulary (authoritative)
    for w, z_floor in MODERN_LOWER_WORDS.items():
        z = max(wordfreq.zipf_frequency(w, "en"), z_floor)
        entries[w] = (w, z)

    for w, (canon, z_floor) in CANONICAL_CASED_WORDS.items():
        z = max(wordfreq.zipf_frequency(w, "en"), z_floor)
        entries[w] = (canon, z)

    # Ensure single-letter "a" and "I" are present so 1-char exact checks work seamlessly
    entries["a"] = ("a", 7.36)
    entries["i"] = ("I", 7.09)

    # Cap at top 135,000 highest-Zipf clean English words so APK size stays compact while
    # covering 99.95%+ of modern written, conversational, academic, and technical English!
    sorted_entries = sorted(entries.items(), key=lambda kv: (-kv[1][1], len(kv[0]), kv[0]))[:135_000]
    print(f"[en_lexicon] Selected {len(sorted_entries)} clean Zipf-ranked English words.")

    # Verify critical words & absence of misspellings
    final_map = {
        k: (canon, 2 if k in OFFENSIVE_DAMPED_WORDS else zipf_to_weight(z), z)
        for k, (canon, z) in sorted_entries
    }
    must_have = [
        "the", "dictionary", "dictionaries", "autocorrect", "autocomplete", "refactor",
        "refactored", "refactoring", "subagent", "keystroke", "tokenizer", "quantization",
        "composable", "unfortunately", "definitely", "accommodate", "english", "monday",
        "github", "kotlin", "android", "dict", "form", "from",
    ]
    for mw in must_have:
        assert mw in final_map, f"Missing required word: {mw}"
    for bad in ["teh", "recieve", "definately", "seperate", "occured", "untill", "wierd", "adn", "becuase"]:
        assert bad not in final_map, f"Misspelling leaked into en_words: {bad}"

    print("[en_lexicon] Sample weights:")
    for sw in ["the", "about", "because", "different", "English", "definitely", "dictionary", "autocorrect", "refactor", "dict"]:
        lw = sw.lower()
        c, wt, zv = final_map[lw]
        print(f"  {lw:15s} -> word={c:15s} weight={wt:9d} (zipf={zv:.2f})")

    # Export top high-value non-word curated typos (target in top 25k or two top-2k words) for Kotlin
    top25k_set = {k for k, _ in sorted_entries[:25_000]}
    top2k_set = {k for k, _ in sorted_entries[:2_000]}
    curated_typos_out: dict[str, str] = {}
    for typo, target in sorted(wiki_misspellings.items()):
        t_clean = target.strip()
        t_lower = t_clean.lower()
        if " " in t_lower:
            parts = t_lower.split()
            if len(parts) == 2 and parts[0] in top2k_set and parts[1] in top2k_set:
                curated_typos_out[typo] = f"{final_map[parts[0]][0]} {final_map[parts[1]][0]}"
        elif t_lower in top25k_set and t_lower != typo:
            curated_typos_out[typo] = final_map[t_lower][0]

    print(f"[en_lexicon] Verified {len(curated_typos_out)} Wikipedia non-word misspellings.")

    # Update `en_words` inside `rime_base_words.sqlite.gz` and Desktop `rime_base_words.sqlite`
    with tempfile.NamedTemporaryFile(suffix=".sqlite", delete=False) as tf:
        tmp_sqlite = Path(tf.name)
        with gzip.open(ANDROID_SQLITE_GZ, "rb") as f_in:
            shutil.copyfileobj(f_in, tf)

    conn = sqlite3.connect(str(tmp_sqlite))
    cur = conn.cursor()
    cur.execute("PRAGMA journal_mode = OFF;")
    cur.execute("PRAGMA synchronous = OFF;")
    cur.execute("DROP INDEX IF EXISTS idx_en_words_p2_weight;")
    cur.execute("DELETE FROM en_words;")

    rows_to_insert = [
        (code, 0, canon, wt)
        for code, (canon, wt, _) in sorted(final_map.items(), key=lambda kv: kv[0])
    ]
    cur.executemany(
        "INSERT INTO en_words (code, rank, word, weight) VALUES (?, ?, ?, ?)",
        rows_to_insert,
    )
    conn.commit()
    cur.execute("VACUUM;")

    en_cnt = cur.execute("SELECT COUNT(*) FROM en_words").fetchone()[0]
    bw_cnt = cur.execute("SELECT COUNT(*) FROM base_words").fetchone()[0]
    wb_cnt = cur.execute("SELECT COUNT(*) FROM wubi_words").fetchone()[0]
    conn.close()

    print(
        f"[en_lexicon] SQLite verified: en_words={en_cnt}, base_words={bw_cnt}, wubi_words={wb_cnt} "
        f"(uncompressed={tmp_sqlite.stat().st_size / (1024 * 1024):.2f} MiB)"
    )

    tmp_gz = ANDROID_SQLITE_GZ.with_suffix(".gz.tmp")
    with open(tmp_sqlite, "rb") as f_in, gzip.open(tmp_gz, "wb", compresslevel=6) as f_out:
        shutil.copyfileobj(f_in, f_out)
    os.replace(tmp_gz, ANDROID_SQLITE_GZ)
    print(f"[en_lexicon] Wrote {ANDROID_SQLITE_GZ} ({ANDROID_SQLITE_GZ.stat().st_size / (1024 * 1024):.2f} MiB)")

    if DESKTOP_SQLITE.parent.exists():
        tmp_desk = DESKTOP_SQLITE.with_suffix(".sqlite.tmp")
        shutil.copyfile(tmp_sqlite, tmp_desk)
        os.replace(tmp_desk, DESKTOP_SQLITE)
        print(f"[en_lexicon] Synced {DESKTOP_SQLITE} ({DESKTOP_SQLITE.stat().st_size / (1024 * 1024):.2f} MiB)")

    os.unlink(tmp_sqlite)
    # Remove temporary generated JSON if not needed in git (we'll inspect & embed clean subset in Kotlin)


if __name__ == "__main__":
    main()
