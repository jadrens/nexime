"""Initialize fresh Qwen3-0.6B-Base for Pinyin v2 with:
- Plan A Mandarin <py:...> syllable + 26 single-letter tokens
- 3 structural tokens (<|ctx|>, <|py|>, <|out|>)
- 4 NEW scheme control tokens (<|scheme:quanpin|>, <|scheme:xiaohe|>,
  <|scheme:ziranma|>, <|scheme:microsoft|>)
- Smart Hanzi-mean embedding initialization for <py:...> tokens and
  distinct global-mean + noise initialization for structural/scheme tokens.

Prompt format:
    <|ctx|>{ctx}<|scheme:{scheme}|><|py|>{py_tokens}<|out|>{target}<|endoftext|>
"""

from __future__ import annotations

import json
import os
import shutil
import sys
from collections import defaultdict

import pypinyin
from pypinyin import Style
from pypinyin.pinyin_dict import pinyin_dict
import torch
from transformers import AddedToken, AutoModelForCausalLM, AutoTokenizer

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, SCRIPT_DIR)

from pinyin_v2_utils import (
    CTX_TOKEN,
    EOS_TOKEN,
    OUT_TOKEN,
    PY_TOKEN,
    SCHEMES,
    SCHEME_TOKENS,
    SPECIAL_TOKENS,
    get_pinyin_vocab,
    load_pinyin_dicts,
    normalize_pinyin_syllable,
)

MODEL_ID = "Qwen/Qwen3-0.6B-Base"
LOCAL_OUT_DIR = "/content/work/v2_init_model"
DRIVE_OUT_DIR = "/content/drive/MyDrive/pinyin_llm/v2_init_model"


def build_syllable_to_common_hanzi(orig_tokenizer) -> dict[str, list[int]]:
    """Map normalized Mandarin syllables to single-token CJK IDs (prefer common chars)."""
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
    load_pinyin_dicts()
    # for extra uncommon vocab
    syl_set, py_tokens, special_tokens = get_pinyin_vocab()

    print(f"[INIT V2] Loading fresh base tokenizer and model: {MODEL_ID}", flush=True)
    tokenizer = AutoTokenizer.from_pretrained(MODEL_ID)
    orig_vocab_len = len(tokenizer)
    print(f"Original tokenizer length: {orig_vocab_len}", flush=True)

    syl_to_hanzi_ids = build_syllable_to_common_hanzi(tokenizer)
    print(f"Syllables mapped to single-token CJK Hanzi: {len(syl_to_hanzi_ids)}", flush=True)

    model = AutoModelForCausalLM.from_pretrained(
        MODEL_ID,
        dtype=torch.bfloat16,
    )
    orig_embed_rows = model.get_input_embeddings().weight.shape[0]
    print(f"Original model embedding rows: {orig_embed_rows}", flush=True)

    # Add 7 special tokens (3 structural + 4 scheme control) and all <py:...> tokens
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
        f"Added {num_special} special tokens ({special_tokens}) + {num_py} pinyin tokens -> "
        f"tokenizer len: {new_vocab_len}",
        flush=True,
    )
    assert num_special == len(special_tokens), f"Expected {len(special_tokens)}, got {num_special}"
    assert num_py == len(py_tokens), f"Expected {len(py_tokens)}, got {num_py}"

    # Verify exact round-trip tokenization across ALL 4 schemes
    ctx_id = tokenizer.convert_tokens_to_ids(CTX_TOKEN)
    py_id = tokenizer.convert_tokens_to_ids(PY_TOKEN)
    out_id = tokenizer.convert_tokens_to_ids(OUT_TOKEN)
    eos_id = tokenizer.convert_tokens_to_ids(EOS_TOKEN)
    scheme_ids = {
        sc: tokenizer.convert_tokens_to_ids(SCHEME_TOKENS[sc]) for sc in SCHEMES
    }
    ni_id = tokenizer.convert_tokens_to_ids("<py:ni>")
    hao_id = tokenizer.convert_tokens_to_ids("<py:hao>")

    for sc in SCHEMES:
        sc_tok = SCHEME_TOKENS[sc]
        sc_id = scheme_ids[sc]
        sample_str = f"{CTX_TOKEN}上文{sc_tok}{PY_TOKEN}<py:ni><py:hao>{OUT_TOKEN}你好{EOS_TOKEN}"
        encoded = tokenizer.encode(sample_str, add_special_tokens=False)
        manual = (
            [ctx_id]
            + tokenizer.encode("上文", add_special_tokens=False)
            + [sc_id, py_id, ni_id, hao_id, out_id]
            + tokenizer.encode("你好", add_special_tokens=False)
            + [eos_id]
        )
        assert encoded == manual, f"Round-trip mismatch for {sc}!\nencoded={encoded}\nmanual={manual}"
    print(f"Round-trip tokenization verification PASSED for all 4 schemes: {scheme_ids}", flush=True)

    # Resize model embeddings (pad to multiple of 64 for tensor core efficiency)
    model.resize_token_embeddings(new_vocab_len, pad_to_multiple_of=64)
    padded_vocab_size = model.get_input_embeddings().weight.shape[0]
    print(
        f"Resized model embedding rows to: {padded_vocab_size} "
        f"(tie_word_embeddings={model.config.tie_word_embeddings})",
        flush=True,
    )

    if model.config.tie_word_embeddings:
        in_ptr = model.get_input_embeddings().weight.data_ptr()
        out_ptr = model.get_output_embeddings().weight.data_ptr()
        if in_ptr != out_ptr:
            print("Re-tying word embeddings after resize...", flush=True)
            model.tie_weights()
            assert (
                model.get_input_embeddings().weight.data_ptr()
                == model.get_output_embeddings().weight.data_ptr()
            ), "Failed to tie input and output embeddings!"
        print("Verified input & output embeddings share identical data_ptr.", flush=True)

    # Smart Hanzi-mean initialization for new tokens
    with torch.no_grad():
        emb_weight = model.get_input_embeddings().weight
        orig_slice = emb_weight[:orig_vocab_len].float()
        global_mean = orig_slice.mean(dim=0)
        orig_norm = orig_slice.norm(dim=-1).mean().item()

        py_token_to_id: dict[str, int] = {}
        new_token_ids: list[int] = []

        # 1. Initialize multi-char syllables + 1-char syllables present in pinyin_dict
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

        # 2. Rare 2+ syllables missing single-token Hanzi -> mean of initial-matched syllables
        for tok, tid, syl in fallback_syls:
            matches = [v for k, v in syl_vecs.items() if k.startswith(syl[0])]
            vec = torch.stack(matches).mean(dim=0) if matches else global_mean
            emb_weight[tid] = vec.to(emb_weight.dtype)
            syl_vecs[syl] = vec
            print(f"  [fallback 2+] {tok} initialized via initial '{syl[0]}'", flush=True)

        # 3. Remaining single-letter tokens (b, c, d, f, ...) -> mean of syllables starting with that letter
        for tok in py_tokens:
            syl = tok[4:-1]
            if len(syl) == 1 and syl not in syl_to_hanzi_ids:
                tid = py_token_to_id[tok]
                matches = [v for k, v in syl_vecs.items() if len(k) >= 2 and k[0] == syl]
                vec = torch.stack(matches).mean(dim=0) if matches else global_mean
                emb_weight[tid] = vec.to(emb_weight.dtype)

        # 4. Structural + 4 scheme tokens -> global_mean + distinct small noise (std 0.01)
        gen = torch.Generator().manual_seed(2026)
        for sp_tok in special_tokens:
            tid = tokenizer.convert_tokens_to_ids(sp_tok)
            new_token_ids.append(tid)
            noise = torch.randn(global_mean.shape, generator=gen, dtype=torch.float32) * 0.01
            emb_weight[tid] = (global_mean + noise).to(emb_weight.dtype)

        assert not torch.isnan(emb_weight).any(), "NaN found in embeddings!"
        assert not torch.isinf(emb_weight).any(), "Inf found in embeddings!"
        new_norm = emb_weight[new_token_ids].float().norm(dim=-1).mean().item()
        print(
            f"Embedding norms -> original mean: {orig_norm:.4f}, "
            f"newly initialized ({len(new_token_ids)} tokens) mean: {new_norm:.4f}",
            flush=True,
        )

    # Save locally and sync to Drive
    if os.path.exists(LOCAL_OUT_DIR):
        shutil.rmtree(LOCAL_OUT_DIR)
    os.makedirs(LOCAL_OUT_DIR, exist_ok=True)
    model.save_pretrained(LOCAL_OUT_DIR)
    tokenizer.save_pretrained(LOCAL_OUT_DIR)

    special_token_ids = {
        "ctx": ctx_id,
        "py": py_id,
        "out": out_id,
        "eos": eos_id,
        "scheme_quanpin": scheme_ids["quanpin"],
        "scheme_xiaohe": scheme_ids["xiaohe"],
        "scheme_ziranma": scheme_ids["ziranma"],
        "scheme_microsoft": scheme_ids["microsoft"],
    }
    meta = {
        "version": "v2",
        "base_model": MODEL_ID,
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
    with open(os.path.join(LOCAL_OUT_DIR, "init_meta.json"), "w", encoding="utf-8") as f:
        json.dump(meta, f, ensure_ascii=False, indent=2)

    if os.path.isdir("/content/drive/MyDrive/pinyin_llm"):
        tmp_drive = DRIVE_OUT_DIR + ".tmp"
        if os.path.exists(tmp_drive):
            shutil.rmtree(tmp_drive)
        shutil.copytree(LOCAL_OUT_DIR, tmp_drive)
        if os.path.exists(DRIVE_OUT_DIR):
            shutil.rmtree(DRIVE_OUT_DIR)
        os.replace(tmp_drive, DRIVE_OUT_DIR)
        print(f"Saved v2_init_model to {LOCAL_OUT_DIR} and synced to {DRIVE_OUT_DIR}", flush=True)
    else:
        print(f"Saved v2_init_model to {LOCAL_OUT_DIR} (Drive not mounted)", flush=True)


if __name__ == "__main__":
    main()
