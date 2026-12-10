#!/usr/bin/env python3
"""Initialize fresh Apache-2.0 `Qwen/Qwen3-0.6B-Base` for NexIME Pinyin v3.

Unified v3 Vocabulary (shared identically by all 4 v3 models so `LlamaPinyinEngine`
loads any Desktop 5%, Mobile 20%, 4-Scheme, or Chiboard GGUF seamlessly):
  - 3 structural tokens: `<|ctx|>`, `<|py|>`, `<|out|>` (+ native `<|endoftext|>`)
  - 5 mode/scheme control tokens:
      `<|scheme:quanpin|>`, `<|scheme:xiaohe|>`, `<|scheme:ziranma|>`,
      `<|scheme:microsoft|>`, `<|scheme:chiboard|>`
  - Plan A Mandarin `<py:...>` 2+ char syllables + 26 `<py:a>..<py:z>` letter tokens
    initialized via common single-token CJK Hanzi mean embeddings.
"""

from __future__ import annotations

import argparse
from collections import defaultdict
import json
import os
import shutil
import subprocess
import sys

import pypinyin
from pypinyin import Style
from pypinyin.pinyin_dict import pinyin_dict
import torch
from transformers import AddedToken, AutoModelForCausalLM, AutoTokenizer

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, SCRIPT_DIR)

from pinyin_v3_utils import (
    ALL_MODES,
    CTX_TOKEN,
    EOS_TOKEN,
    OUT_TOKEN,
    PY_TOKEN,
    SCHEME_TOKENS,
    SPECIAL_TOKENS,
    get_pinyin_vocab,
    load_pinyin_dicts,
    normalize_pinyin_syllable,
)

MODEL_ID = "Qwen/Qwen3-0.6B-Base"


def build_syllable_to_common_hanzi(orig_tokenizer) -> dict[str, list[int]]:
    syl_to_candidates: dict[str, list[tuple[int, str]]] = defaultdict(list)
    for cp in pinyin_dict.keys():
        if not (0x4E00 <= cp <= 0x9FFF):
            continue
        ch = chr(cp)
        tok_ids = orig_tokenizer.encode(ch, add_special_tokens=False)
        if len(tok_ids) != 1:
            continue
        tid = tok_ids[0]
        for lst in pypinyin.pinyin(
            ch, style=Style.NORMAL, heteronym=True, v_to_u=False
        ):
            for s in lst:
                norm = normalize_pinyin_syllable(s)
                if norm:
                    syl_to_candidates[norm].append((tid, ch))

    syl_to_hanzi_ids: dict[str, list[int]] = {}
    for syl, pairs in syl_to_candidates.items():
        seen = set()
        ordered_ids = []
        for tid, _ in sorted(pairs, key=lambda x: x[0]):
            if tid not in seen:
                seen.add(tid)
                ordered_ids.append(tid)
            if len(ordered_ids) >= 15:
                break
        if ordered_ids:
            syl_to_hanzi_ids[syl] = ordered_ids
    return syl_to_hanzi_ids


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--out_dir", default="/content/work/v3_init_model")
    ap.add_argument("--rclone_remote", default="gdrive:pinyin_llm/v3_init_model")
    args = ap.parse_args()

    load_pinyin_dicts()
    syl_set, py_tokens, special_tokens = get_pinyin_vocab()

    print(f"[INIT V3] Loading fresh Apache-2.0 base model & tokenizer: {MODEL_ID}", flush=True)
    tokenizer = AutoTokenizer.from_pretrained(MODEL_ID)
    orig_vocab_len = len(tokenizer)
    print(f"Original tokenizer length: {orig_vocab_len}", flush=True)

    syl_to_hanzi_ids = build_syllable_to_common_hanzi(tokenizer)
    print(f"Syllables mapped to single-token CJK Hanzi: {len(syl_to_hanzi_ids)}", flush=True)

    model = AutoModelForCausalLM.from_pretrained(MODEL_ID, dtype=torch.bfloat16)

    num_special = tokenizer.add_special_tokens(
        {"additional_special_tokens": special_tokens}
    )
    added_py_objs = [
        AddedToken(tok, special=False, normalized=False, lstrip=False, rstrip=False)
        for tok in py_tokens
    ]
    num_py = tokenizer.add_tokens(added_py_objs)
    new_vocab_len = len(tokenizer)
    print(
        f"Added {num_special} special tokens ({special_tokens}) + {num_py} <py:...> tokens -> {new_vocab_len}",
        flush=True,
    )
    assert num_special == len(special_tokens)
    assert num_py == len(py_tokens)

    ctx_id = tokenizer.convert_tokens_to_ids(CTX_TOKEN)
    py_id = tokenizer.convert_tokens_to_ids(PY_TOKEN)
    out_id = tokenizer.convert_tokens_to_ids(OUT_TOKEN)
    eos_id = tokenizer.convert_tokens_to_ids(EOS_TOKEN)
    scheme_ids = {
        sc: tokenizer.convert_tokens_to_ids(SCHEME_TOKENS[sc]) for sc in ALL_MODES
    }

    # Verify round-trip tokenization for both 4scheme AND chiboard!
    ni_id = tokenizer.convert_tokens_to_ids("<py:ni>")
    hao_id = tokenizer.convert_tokens_to_ids("<py:hao>")
    n_id = tokenizer.convert_tokens_to_ids("<py:n>")
    i_id = tokenizer.convert_tokens_to_ids("<py:i>")
    for sc in ALL_MODES:
        sc_tok = SCHEME_TOKENS[sc]
        sc_id = scheme_ids[sc]
        if sc == "chiboard":
            sample_str = f"{CTX_TOKEN}上文{sc_tok}{PY_TOKEN}<py:n><py:i>{OUT_TOKEN}你{EOS_TOKEN}"
            manual = (
                [ctx_id]
                + tokenizer.encode("上文", add_special_tokens=False)
                + [sc_id, py_id, n_id, i_id, out_id]
                + tokenizer.encode("你", add_special_tokens=False)
                + [eos_id]
            )
        else:
            sample_str = f"{CTX_TOKEN}上文{sc_tok}{PY_TOKEN}<py:ni><py:hao>{OUT_TOKEN}你好{EOS_TOKEN}"
            manual = (
                [ctx_id]
                + tokenizer.encode("上文", add_special_tokens=False)
                + [sc_id, py_id, ni_id, hao_id, out_id]
                + tokenizer.encode("你好", add_special_tokens=False)
                + [eos_id]
            )
        encoded = tokenizer.encode(sample_str, add_special_tokens=False)
        assert encoded == manual, f"Round-trip mismatch for {sc}: {encoded} != {manual}"
    print(f"Round-trip verification PASSED for all 5 modes: {scheme_ids}", flush=True)

    model.resize_token_embeddings(new_vocab_len, pad_to_multiple_of=64)
    padded_vocab_size = model.get_input_embeddings().weight.shape[0]
    if model.config.tie_word_embeddings:
        model.tie_weights()
        assert (
            model.get_input_embeddings().weight.data_ptr()
            == model.get_output_embeddings().weight.data_ptr()
        )

    with torch.no_grad():
        emb_weight = model.get_input_embeddings().weight
        orig_slice = emb_weight[:orig_vocab_len].float()
        global_mean = orig_slice.mean(dim=0)
        orig_norm = orig_slice.norm(dim=-1).mean().item()

        py_token_to_id: dict[str, int] = {}
        new_token_ids: list[int] = []
        syl_vecs: dict[str, torch.Tensor] = {}
        fallback_syls = []

        for tok in py_tokens:
            tid = tokenizer.convert_tokens_to_ids(tok)
            py_token_to_id[tok] = tid
            new_token_ids.append(tid)
            syl = tok[4:-1]
            if syl in syl_to_hanzi_ids:
                vec = emb_weight[syl_to_hanzi_ids[syl]].float().mean(dim=0)
                emb_weight[tid] = vec.to(emb_weight.dtype)
                syl_vecs[syl] = vec
            elif len(syl) >= 2:
                fallback_syls.append((tok, tid, syl))

        for tok, tid, syl in fallback_syls:
            matches = [v for k, v in syl_vecs.items() if k.startswith(syl[0])]
            vec = torch.stack(matches).mean(dim=0) if matches else global_mean
            emb_weight[tid] = vec.to(emb_weight.dtype)
            syl_vecs[syl] = vec

        # Single-letter `<py:a>..<py:z>`: blend Latin lowercase letter embedding (40%) + Mandarin initial syllables mean (60%)
        # so Chiboard letter tokens understand BOTH Mandarin phonetics AND inline English words!
        for tok in py_tokens:
            syl = tok[4:-1]
            if len(syl) == 1:
                tid = py_token_to_id[tok]
                latin_ids = tokenizer.encode(syl, add_special_tokens=False)
                latin_vec = (
                    emb_weight[latin_ids[0]].float()
                    if len(latin_ids) == 1 and latin_ids[0] < orig_vocab_len
                    else global_mean
                )
                matches = [v for k, v in syl_vecs.items() if len(k) >= 2 and k[0] == syl]
                mandarin_vec = (
                    emb_weight[syl_to_hanzi_ids[syl]].float().mean(dim=0)
                    if syl in syl_to_hanzi_ids
                    else (torch.stack(matches).mean(dim=0) if matches else global_mean)
                )
                vec = 0.60 * mandarin_vec + 0.40 * latin_vec
                emb_weight[tid] = vec.to(emb_weight.dtype)

        gen = torch.Generator().manual_seed(202612)
        for sp_tok in special_tokens:
            tid = tokenizer.convert_tokens_to_ids(sp_tok)
            new_token_ids.append(tid)
            noise = torch.randn(global_mean.shape, generator=gen, dtype=torch.float32) * 0.01
            emb_weight[tid] = (global_mean + noise).to(emb_weight.dtype)

        assert not torch.isnan(emb_weight).any()
        assert not torch.isinf(emb_weight).any()
        new_norm = emb_weight[new_token_ids].float().norm(dim=-1).mean().item()
        print(f"Embedding norms -> orig: {orig_norm:.4f}, new ({len(new_token_ids)}): {new_norm:.4f}", flush=True)

    if os.path.exists(args.out_dir):
        shutil.rmtree(args.out_dir)
    os.makedirs(args.out_dir, exist_ok=True)
    model.save_pretrained(args.out_dir)
    tokenizer.save_pretrained(args.out_dir)

    special_token_ids = {
        "ctx": ctx_id,
        "py": py_id,
        "out": out_id,
        "eos": eos_id,
        "scheme_quanpin": scheme_ids["quanpin"],
        "scheme_xiaohe": scheme_ids["xiaohe"],
        "scheme_ziranma": scheme_ids["ziranma"],
        "scheme_microsoft": scheme_ids["microsoft"],
        "scheme_chiboard": scheme_ids["chiboard"],
    }
    meta = {
        "version": "v3",
        "base_model": MODEL_ID,
        "license": "Apache-2.0 (100% clean-room from Qwen/Qwen3-0.6B-Base)",
        "orig_vocab_len": orig_vocab_len,
        "new_vocab_len": new_vocab_len,
        "padded_vocab_size": padded_vocab_size,
        "num_special_added": num_special,
        "num_py_added": num_py,
        "total_added": num_special + num_py,
        "special_tokens": special_tokens,
        "scheme_tokens": SCHEME_TOKENS,
        "special_token_ids": special_token_ids,
        "new_token_ids": sorted(new_token_ids),
        "py_token_to_id": py_token_to_id,
        "syllables_2plus_count": len(syl_set),
    }
    with open(os.path.join(args.out_dir, "init_meta.json"), "w", encoding="utf-8") as f:
        json.dump(meta, f, ensure_ascii=False, indent=2)

    if args.rclone_remote and shutil.which("rclone") and os.path.exists(os.path.expanduser("~/.config/rclone/rclone.conf")):
        print(f"[INIT V3] Uploading to {args.rclone_remote}...", flush=True)
        subprocess.run(
            [
                "rclone", "copy", args.out_dir, args.rclone_remote,
                "--transfers=4", "--checkers=4", "--drive-chunk-size=32M", "--retries=5",
            ],
            check=True,
        )
        print(f"[INIT V3] Uploaded & verified {args.rclone_remote}", flush=True)


if __name__ == "__main__":
    main()
