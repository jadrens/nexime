#!/usr/bin/env python3
"""Build the Android offline handwriting templates and their license notices."""

from __future__ import annotations

import argparse
import gzip
import io
import itertools
import json
import math
import re
import struct
import urllib.request
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

ASSETS = Path(__file__).resolve().parents[2] / "android/app/src/main/assets"
RAW = "https://raw.githubusercontent.com"
HANZI = f"{RAW}/skishore/makemeahanzi/bddc96d41bef78427ed0e034e9f7e31d71fd1b92"
KANJIVG_REV = "9b39713b8901dbd8ac7fc69d27935168e3e44553"
KANJIVG = f"{RAW}/KanjiVG/kanjivg/{KANJIVG_REV}"
KANJI_DATA = f"{RAW}/davidluzgouveia/kanji-data/00fd7079c3890f430759536f91aa5e854ec0ca4f"
ZH_REQUIRED = set("中国人大口小日月水火木山天我你好的今一二三十")
ZH_LIMIT = 6500
SAMPLES = 5
PATH_TOKEN = re.compile(r"[A-Za-z]|[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?")
Point = tuple[float, float]
Glyph = list[list[Point]]


def fetch(url: str) -> bytes:
    request = urllib.request.Request(url, headers={"User-Agent": "NexIME-HandwritingBuilder/1.0"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read()


def resample(stroke: list[Point]) -> list[Point]:
    lengths = [0.0]
    for a, b in zip(stroke, stroke[1:]):
        lengths.append(lengths[-1] + math.dist(a, b))
    if lengths[-1] == 0:
        return [stroke[0]] * SAMPLES
    result = [stroke[0]]
    segment = 1
    for i in range(1, SAMPLES - 1):
        along = lengths[-1] * i / (SAMPLES - 1)
        while lengths[segment] < along:
            segment += 1
        t = (along - lengths[segment - 1]) / (lengths[segment] - lengths[segment - 1])
        ax, ay = stroke[segment - 1]
        bx, by = stroke[segment]
        result.append((ax + (bx - ax) * t, ay + (by - ay) * t))
    return [*result, stroke[-1]]


def normalize(glyph: Glyph) -> bytes:
    xs, ys = zip(*(point for stroke in glyph for point in stroke))
    span = max(max(xs) - min(xs), max(ys) - min(ys))
    if span < 1e-4:
        return bytes([128]) * (len(glyph) * SAMPLES * 2)
    mid_x, mid_y = (max(xs) + min(xs)) / 2, (max(ys) + min(ys)) / 2
    return bytes(
        min(255, max(0, int((value - mid) / span * 255 + 128)))
        for stroke in glyph for x, y in resample(stroke)
        for value, mid in ((x, mid_x), (y, mid_y))
    )


def chinese() -> list[tuple[str, int, Glyph]]:
    graphics = {}
    for line in fetch(f"{HANZI}/graphics.txt").splitlines():
        row = json.loads(line)
        graphics[row["character"]] = [[(x, -y) for x, y in stroke] for stroke in row["medians"]]
    frequencies = {}
    path = ASSETS / "dict/single_chars.json.gz"
    if path.is_file():
        with gzip.open(path, "rt", encoding="utf-8") as source:
            for rows in json.load(source).values():
                for char, frequency, *_ in rows:
                    frequencies[char] = max(frequencies.get(char, 0), frequency)
    ranked = sorted(graphics, key=lambda char: (-frequencies.get(char, 0), char))
    if not ZH_REQUIRED <= graphics.keys():
        raise ValueError("MakeMeAHanzi is missing required Chinese characters")
    top = itertools.islice((char for char in ranked if char not in ZH_REQUIRED), ZH_LIMIT - len(ZH_REQUIRED))
    selected = ZH_REQUIRED | set(top)
    return [(char, rank, graphics[char])
            for rank, char in enumerate(char for char in ranked if char in selected)]


def svg_stroke(path: str) -> list[Point]:
    tokens = PATH_TOKEN.findall(path)
    current = (0.0, 0.0)
    previous_control = None
    points = []
    cursor = 0
    command = ""
    while cursor < len(tokens):
        if tokens[cursor].isalpha():
            command = tokens[cursor]
            cursor += 1
        kind = command.upper()
        count = {"M": 2, "L": 2, "C": 6, "S": 4}[kind]
        coordinates = [float(token) for token in tokens[cursor:cursor + count]]
        cursor += count
        origin = current if command.islower() else (0.0, 0.0)
        controls = [(x + origin[0], y + origin[1]) for x, y in zip(coordinates[::2], coordinates[1::2])]
        end = controls[-1]
        if kind in {"M", "L"}:
            points.append(end)
            previous_control = None
            if kind == "M":
                command = "l" if command.islower() else "L"
        else:
            if kind == "S":
                reflected = current if previous_control is None else tuple(
                    2 * value - control for value, control in zip(current, previous_control)
                )
                controls.insert(0, reflected)
            a, b, _ = controls
            for step in range(1, 17):
                t = step / 16
                u = 1 - t
                weights = (u ** 3, 3 * u * u * t, 3 * u * t * t, t ** 3)
                points.append(tuple(sum(weight * v for weight, v in zip(weights, axis))
                                    for axis in zip(current, a, b, end)))
            previous_control = b
        current = end
    return points


def japanese_template_source() -> str:
    notices = (ASSETS / "dict" / "SOURCES.md").read_text(encoding="utf-8")
    source = re.search(r"^\[japanese-template-source\]: https://github\.com/([^\s]+)$", notices, re.MULTILINE)
    if source is None:
        raise ValueError("Missing Japanese handwriting template source in dict/SOURCES.md")
    return f"{RAW}/{source[1].replace('/tree/', '/', 1)}"


def japanese(template_assets: Path | None) -> list[tuple[str, int, Glyph]]:
    templates = {}
    template_source = japanese_template_source() if template_assets is None else None
    kana = {chr(cp) for cp in (*range(0x3041, 0x3097), *range(0x30A1, 0x30FB), 0x30FC)}
    for name in ("kana_default_strokes.json", "japanese_kanji_strokes.json"):
        raw = ((template_assets / name).read_bytes() if template_assets is not None
               else fetch(f"{template_source}/{name}"))
        templates.update(json.loads(raw)["chars"])
    grades = json.loads(fetch(f"{KANJI_DATA}/kanji.json"))
    joyo = {char for char, entry in grades.items() if entry["grade"] in (1, 2, 3, 4, 5, 6, 8)}
    if len(joyo) != 2136:
        raise ValueError(f"Expected 2136 Joyo kanji, got {len(joyo)}")
    archive = fetch(f"https://codeload.github.com/KanjiVG/kanjivg/zip/{KANJIVG_REV}")
    with zipfile.ZipFile(io.BytesIO(archive)) as source:
        for char in (joyo | kana) - templates.keys():
            svg = ET.fromstring(source.read(f"kanjivg-{KANJIVG_REV}/kanji/{ord(char):05x}.svg"))
            templates[char] = [[svg_stroke(path.attrib["d"]) for path in svg.iter("{http://www.w3.org/2000/svg}path")]]
    return [(char, 0 if char in kana else 1000, glyph)
            for char, variants in sorted(templates.items()) for glyph in variants]


def write_templates(name: str, entries: list[tuple[str, int, Glyph]], notice: str = "") -> None:
    data = io.BytesIO()
    data.write(struct.pack(">4sBI", b"NXHW", 1, len(entries)))
    for char, rank, glyph in entries:
        encoded = char.encode("utf-8")
        data.write(struct.pack(f">B{len(encoded)}sHB", len(encoded), encoded, rank, len(glyph)))
        data.write(normalize(glyph))
    output = io.BytesIO()
    with gzip.GzipFile(fileobj=output, mode="wb", mtime=0) as stream:
        stream.write(data.getvalue())
    compressed = output.getvalue()
    if notice:
        compressed = compressed[:3] + b"\x10" + compressed[4:10] + notice.encode("ascii") + b"\x00" + compressed[10:]
    path = ASSETS / "handwriting" / f"{name}_handwriting.bin.gz"
    path.write_bytes(compressed)
    print(f"[handwriting] {path.name}: {len(entries)} templates / {len({c for c, _, _ in entries})} characters, {path.stat().st_size:,} bytes")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--japanese-template-assets", type=Path, help="local Japanese handwriting assets from the pinned upstream revision")
    args = parser.parse_args()
    zh, ja = chinese(), japanese(args.japanese_template_assets)
    (ASSETS / "handwriting").mkdir(exist_ok=True)
    write_templates("zh", zh, "NexIME, 2026-12-10: selected, flipped, normalized and resampled MakeMeAHanzi medians; see dict/licenses/ARPHICPL.TXT.")
    write_templates("ja", ja)
    for name, url in (
        ("ARPHICPL.TXT", f"{HANZI}/APL/english/ARPHICPL.TXT"),
        ("KanjiVG-CC-BY-SA-3.0.txt", f"{KANJIVG}/COPYING"),
        ("kanji-data-MIT.txt", f"{KANJI_DATA}/LICENSE"),
    ):
        (ASSETS / "dict/licenses" / name).write_bytes(fetch(url))


if __name__ == "__main__":
    main()
