"""Phase 4 Valid-Syllable Typo-Robust Fine-Tuning (Native PyTorch).

Loads Phase 3 final_model_v2_acg (/content/drive/MyDrive/pinyin_llm/final_model_v2_acg),
trains 1 epoch over a balanced 12-shard subset (~2.3M samples: 4 core + 5 community + 3 phase3)
with online 3% syllable-level valid-syllable QWERTY/edit/slip perturbations,
evaluates on clean Core, clean ACG/Proper, and held-out Valid-Syllable Typo sets,
checkpoints to checkpoints_phase4_typo/, and exports final_model_v3_typo/.
"""

from __future__ import annotations

import argparse
import glob
import hashlib
import json
import math
import os
import random
import re
import shutil
import signal
import sys
import time
from typing import Any

import pyarrow.parquet as pq
import torch
import torch.nn.functional as F
from transformers import AutoModelForCausalLM, AutoTokenizer

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, SCRIPT_DIR)

from pinyin_utils import (
    CTX_TOKEN,
    EOS_TOKEN,
    OUT_TOKEN,
    PY_TOKEN,
    build_pinyin_token_ids,
    get_pinyin_vocab,
    load_pinyin_dicts,
)
from typo_graph import build_valid_typo_graph, perturb_token_sequence

BASE_MODEL_DIR = "/content/drive/MyDrive/pinyin_llm/final_model_v2_acg"
LOCAL_BASE_MODEL_DIR = "/content/work/final_model_v2_acg"
INIT_MODEL_DIR = "/content/work/init_model"
DRIVE_INIT_DIR = "/content/drive/MyDrive/pinyin_llm/init_model"

LOCAL_P2_DIR = "/content/work/dataset_shards"
DRIVE_P2_DIR = "/content/drive/MyDrive/pinyin_llm/dataset_shards"
LOCAL_P3_DIR = "/content/work/phase3_shards"
DRIVE_P3_DIR = "/content/drive/MyDrive/pinyin_llm/phase3_shards"

EVAL_CORE_PATH = "/content/drive/MyDrive/pinyin_llm/eval_set.jsonl"
EVAL_COMM_PATH = "/content/drive/MyDrive/pinyin_llm/eval_set_community.jsonl"
EVAL_ACG_PATH = "/content/drive/MyDrive/pinyin_llm/eval_set_acg_proper.jsonl"

LOCAL_CKPT_DIR = "/content/work/checkpoints_phase4_typo"
DRIVE_CKPT_DIR = "/content/drive/MyDrive/pinyin_llm/checkpoints_phase4_typo"
FINAL_V3_DIR = "/content/drive/MyDrive/pinyin_llm/final_model_v3_typo"

LOCAL_LOG_PATH = "/content/work/logs/train_phase4_typo.log"
DRIVE_LOG_DIR = "/content/drive/MyDrive/pinyin_llm/logs"


def parse_args() -> argparse.Namespace:
    p = argparse.ArgumentParser()
    p.add_argument("--base_model_dir", type=str, default="auto")
    p.add_argument("--micro_bs", type=int, default=0, help="0 = auto by VRAM (128 on >=30GB, 64 otherwise)")
    p.add_argument("--grad_accum", type=int, default=0, help="0 = auto to keep eff_bs=256")
    p.add_argument("--max_lr", type=float, default=1.5e-5)
    p.add_argument("--min_lr", type=float, default=1.5e-6)
    p.add_argument("--warmup_ratio", type=float, default=0.05)
    p.add_argument("--weight_decay", type=float, default=0.01)
    p.add_argument("--p_syl", type=float, default=0.03)
    p.add_argument("--max_typos", type=int, default=2)
    p.add_argument("--n_core_shards", type=int, default=4)
    p.add_argument("--n_comm_shards", type=int, default=5)
    p.add_argument("--n_p3_shards", type=int, default=3)
    p.add_argument("--save_every", type=int, default=1500)
    p.add_argument("--log_every", type=int, default=50)
    p.add_argument("--val_samples", type=int, default=400)
    p.add_argument("--max_len", type=int, default=256)
    p.add_argument("--seed", type=int, default=2026)
    p.add_argument("--resume_from_checkpoint", type=str, default="auto")
    p.add_argument("--smoke_test", action="store_true")
    p.add_argument("--grad_ckpt", action="store_true")
    return p.parse_args()


def load_meta() -> dict[str, Any]:
    for base in (INIT_MODEL_DIR, DRIVE_INIT_DIR):
        meta_path = os.path.join(base, "init_meta.json")
        if os.path.exists(meta_path):
            with open(meta_path, "r", encoding="utf-8") as f:
                return json.load(f)
    raise FileNotFoundError("init_meta.json not found in local or Drive init_model")


def cosine_lr(
    step: int, warmup_steps: int, total_steps: int, max_lr: float, min_lr: float
) -> float:
    if total_steps <= 1:
        return max_lr
    if step < warmup_steps:
        return max_lr * max(1, step + 1) / max(1, warmup_steps)
    progress = min(
        1.0, max(0.0, (step - warmup_steps) / max(1, total_steps - warmup_steps))
    )
    return min_lr + 0.5 * (max_lr - min_lr) * (1.0 + math.cos(math.pi * progress))


def _evenly_spaced(items: list[str], k: int) -> list[str]:
    if k <= 0 or not items:
        return []
    if k >= len(items):
        return list(items)
    if k == 1:
        return [items[len(items) // 2]]
    out = []
    used = set()
    for i in range(k):
        idx = int(round(i * (len(items) - 1) / (k - 1)))
        while idx in used and idx + 1 < len(items):
            idx += 1
        used.add(idx)
        out.append(items[idx])
    return out


def select_training_shards(
    n_core: int, n_comm: int, n_p3: int
) -> list[dict[str, str]]:
    """Discover and pick balanced core + community + phase3 shards."""
    p2_names = set()
    for d in (LOCAL_P2_DIR, DRIVE_P2_DIR):
        if os.path.isdir(d):
            for p in glob.glob(os.path.join(d, "shard_*.parquet")):
                bn = os.path.basename(p)
                if ".tmp" not in bn:
                    p2_names.add(bn)

    core_all = []
    comm_all = []
    for bn in sorted(p2_names):
        m = re.search(r"shard_(\d+)\.parquet$", bn)
        if not m:
            continue
        num = int(m.group(1))
        if num < 100:
            core_all.append(bn)
        else:
            comm_all.append(bn)

    p3_names = set()
    for d in (LOCAL_P3_DIR, DRIVE_P3_DIR):
        if os.path.isdir(d):
            for p in glob.glob(os.path.join(d, "phase3_shard_*.parquet")):
                bn = os.path.basename(p)
                if ".tmp" not in bn:
                    p3_names.add(bn)
    p3_all = sorted(p3_names)

    chosen: list[dict[str, str]] = []
    for bn in _evenly_spaced(core_all, n_core):
        chosen.append({"pool": "core", "name": bn, "local_dir": LOCAL_P2_DIR, "drive_dir": DRIVE_P2_DIR})
    for bn in _evenly_spaced(comm_all, n_comm):
        chosen.append({"pool": "community", "name": bn, "local_dir": LOCAL_P2_DIR, "drive_dir": DRIVE_P2_DIR})
    for bn in _evenly_spaced(p3_all, n_p3):
        chosen.append({"pool": "phase3", "name": bn, "local_dir": LOCAL_P3_DIR, "drive_dir": DRIVE_P3_DIR})
    return chosen


def ensure_local_shard(spec: dict[str, str]) -> tuple[str, int]:
    os.makedirs(spec["local_dir"], exist_ok=True)
    local_path = os.path.join(spec["local_dir"], spec["name"])
    if not os.path.exists(local_path):
        drive_path = os.path.join(spec["drive_dir"], spec["name"])
        if not os.path.exists(drive_path):
            raise FileNotFoundError(f"Shard missing on Drive: {drive_path}")
        tmp = local_path + ".tmp"
        shutil.copy2(drive_path, tmp)
        os.replace(tmp, local_path)
    pf = pq.ParquetFile(local_path)
    return local_path, int(pf.metadata.num_rows)


def load_shard_batches(
    spec: dict[str, str],
    micro_bs: int,
    seed: int,
    py_id: int,
    out_id: int,
    id_to_py_syl: dict[int, str],
    id_to_any_py_tok: dict[int, str],
    py_tok_to_id: dict[str, int],
    syl_set: set[str],
    tokenizer: Any,
    forward_map: dict[str, Any],
    p_syl: float,
    max_typos: int,
    max_len: int,
    mega_batch_rows: int = 4096,
) -> tuple[list[list[tuple[list[int], int, float]]], int, dict[str, int]]:
    local_path, _ = ensure_local_shard(spec)
    schema_names = set(pq.read_schema(local_path).names)
    cols = ["input_ids", "out_start", "seq_len"]
    has_weight = "loss_weight" in schema_names
    if has_weight:
        cols.append("loss_weight")

    table = pq.read_table(local_path, columns=cols)
    ids_col = table["input_ids"].to_pylist()
    out_col = table["out_start"].to_pylist()
    len_col = table["seq_len"].to_pylist()
    wt_col = table["loss_weight"].to_pylist() if has_weight else None
    n_rows = len(ids_col)

    rng = random.Random(seed)
    perturbed_seqs: list[list[int]] = []
    perturbed_outs: list[int] = []
    perturbed_lens: list[int] = []
    perturbed_wts: list[float] = []

    n_perturbed_rows = 0
    total_typos = 0
    total_eligible_syls = 0

    for i in range(n_rows):
        seq = ids_col[i]
        os_idx = int(out_col[i])
        # Count eligible 2+ syllable tokens for exact rate logging
        try:
            p_pos = seq.index(py_id)
            if p_pos + 1 < os_idx - 1:
                total_eligible_syls += sum(
                    1 for tid in seq[p_pos + 1 : os_idx - 1] if tid in id_to_py_syl
                )
        except ValueError:
            pass

        new_seq, new_os, nt = perturb_token_sequence(
            seq=seq,
            out_start=os_idx,
            py_id=py_id,
            out_id=out_id,
            id_to_py_syl=id_to_py_syl,
            id_to_any_py_tok=id_to_any_py_tok,
            py_tok_to_id=py_tok_to_id,
            syl_set=syl_set,
            tokenizer=tokenizer,
            forward_map=forward_map,
            rng=rng,
            p_syl=p_syl,
            max_typos=max_typos,
            max_len=max_len,
        )
        if nt > 0:
            n_perturbed_rows += 1
            total_typos += nt
        w = min(float(wt_col[i]), 1.3) if wt_col is not None else 1.0
        perturbed_seqs.append(new_seq)
        perturbed_outs.append(new_os)
        perturbed_lens.append(len(new_seq))
        perturbed_wts.append(w)

    indices = list(range(n_rows))
    rng.shuffle(indices)

    micro_batches: list[list[tuple[list[int], int, float]]] = []
    for start in range(0, n_rows, mega_batch_rows):
        chunk_idx = indices[start : start + mega_batch_rows]
        chunk_idx.sort(key=lambda i: perturbed_lens[i])
        for b_start in range(0, len(chunk_idx), micro_bs):
            b_idx = chunk_idx[b_start : b_start + micro_bs]
            micro_batches.append(
                [(perturbed_seqs[i], perturbed_outs[i], perturbed_wts[i]) for i in b_idx]
            )

    rng.shuffle(micro_batches)
    stats = {
        "rows": n_rows,
        "perturbed_rows": n_perturbed_rows,
        "total_typos": total_typos,
        "eligible_syls": total_eligible_syls,
    }
    return micro_batches, n_rows, stats


def collate_batch(
    batch: list[tuple[list[int], int, float]], pad_id: int, device: torch.device
) -> tuple[torch.Tensor, torch.Tensor, torch.Tensor, torch.Tensor, int]:
    max_seq = max(len(x[0]) for x in batch)
    pad_to = ((max_seq + 7) // 8) * 8
    bs = len(batch)

    input_ids = torch.full((bs, pad_to), pad_id, dtype=torch.long)
    attention_mask = torch.zeros((bs, pad_to), dtype=torch.long)
    labels = torch.full((bs, pad_to), -100, dtype=torch.long)
    weights = torch.ones((bs,), dtype=torch.float32)

    non_pad_tokens = 0
    for i, (seq, out_start, w) in enumerate(batch):
        L = len(seq)
        non_pad_tokens += L
        t = torch.tensor(seq, dtype=torch.long)
        input_ids[i, :L] = t
        attention_mask[i, :L] = 1
        labels[i, out_start:L] = t[out_start:L]
        weights[i] = float(w)

    nb = device.type == "cuda"
    return (
        input_ids.to(device, non_blocking=nb),
        attention_mask.to(device, non_blocking=nb),
        labels.to(device, non_blocking=nb),
        weights.to(device, non_blocking=nb),
        non_pad_tokens,
    )


def compute_weighted_masked_loss(
    model,
    input_ids: torch.Tensor,
    attn_mask: torch.Tensor,
    labels: torch.Tensor,
    sample_weights: torch.Tensor,
) -> tuple[torch.Tensor, int]:
    hidden = model.model(input_ids=input_ids, attention_mask=attn_mask).last_hidden_state
    shift_hidden = hidden[:, :-1, :]
    shift_labels = labels[:, 1:]
    valid = shift_labels != -100
    v_targets = shift_labels[valid]
    n_valid = int(v_targets.numel())
    if n_valid == 0:
        return hidden.sum() * 0.0, 0
    logits = model.lm_head(shift_hidden[valid])
    tok_losses = F.cross_entropy(logits.float(), v_targets, reduction="none")
    tok_weights = sample_weights[:, None].expand_as(shift_labels)[valid].float()
    return (tok_losses * tok_weights).sum(), n_valid


def compute_unweighted_masked_loss(
    model,
    input_ids: torch.Tensor,
    attn_mask: torch.Tensor,
    labels: torch.Tensor,
) -> tuple[torch.Tensor, int]:
    hidden = model.model(input_ids=input_ids, attention_mask=attn_mask).last_hidden_state
    shift_hidden = hidden[:, :-1, :]
    shift_labels = labels[:, 1:]
    valid = shift_labels != -100
    v_targets = shift_labels[valid]
    n_valid = int(v_targets.numel())
    if n_valid == 0:
        return hidden.sum() * 0.0, 0
    logits = model.lm_head(shift_hidden[valid])
    return F.cross_entropy(logits.float(), v_targets, reduction="mean"), n_valid


def backward_microbatch(
    model,
    input_ids: torch.Tensor,
    attn_mask: torch.Tensor,
    labels: torch.Tensor,
    sample_weights: torch.Tensor,
    grad_accum: int,
    max_chunk_tokens: int = 4096,
) -> float:
    bs, seq_len = input_ids.shape
    total_valid = int((labels[:, 1:] != -100).sum().item())
    if total_valid == 0:
        return 0.0

    denom = float(total_valid)
    chunk_bs = max(1, max_chunk_tokens // max(1, seq_len))
    use_cuda = input_ids.device.type == "cuda"

    loss_sum = 0.0
    for start in range(0, bs, chunk_bs):
        end = min(bs, start + chunk_bs)
        with torch.amp.autocast("cuda", dtype=torch.bfloat16, enabled=use_cuda):
            w_sum, n_tok = compute_weighted_masked_loss(
                model,
                input_ids[start:end],
                attn_mask[start:end],
                labels[start:end],
                sample_weights[start:end],
            )
            if n_tok == 0:
                continue
            scaled = w_sum / (denom * grad_accum)
        scaled.backward()
        loss_sum += float(w_sum.item())
    return loss_sum / denom


def prepare_eval_samples(
    eval_path: str,
    tokenizer,
    meta: dict[str, Any],
    limit: int,
    max_len: int,
    shuffle_seed: int = 12345,
) -> list[dict[str, Any]]:
    load_pinyin_dicts()
    syl_set, _, _ = get_pinyin_vocab()
    ctx_id = int(meta["special_token_ids"]["ctx"])
    py_id = int(meta["special_token_ids"]["py"])
    out_id = int(meta["special_token_ids"]["out"])
    eos_id = int(meta["special_token_ids"]["eos"])
    py_tok_to_id = meta["py_token_to_id"]

    if not os.path.exists(eval_path):
        return []

    with open(eval_path, "r", encoding="utf-8") as f:
        rows = [json.loads(line) for line in f if line.strip()]

    if limit > 0 and len(rows) > limit:
        rng = random.Random(shuffle_seed)
        rng.shuffle(rows)
        rows = rows[:limit]

    samples = []
    for r in rows:
        ctx_ids = tokenizer.encode(r["ctx"], add_special_tokens=False) if r["ctx"] else []
        py_ids = build_pinyin_token_ids(
            r["py_raw"], py_tok_to_id, tokenizer, syllable_set=syl_set
        )
        out_ids = tokenizer.encode(r["out"], add_special_tokens=False)
        overhead = 4 + len(py_ids) + len(out_ids)
        ctx_budget = max(0, max_len - overhead)
        if len(ctx_ids) > ctx_budget:
            ctx_ids = ctx_ids[-ctx_budget:] if ctx_budget > 0 else []
        prompt_ids = [ctx_id] + ctx_ids + [py_id] + py_ids + [out_id]
        full_ids = prompt_ids + out_ids + [eos_id]
        samples.append(
            {
                "prompt_ids": prompt_ids,
                "full_ids": full_ids,
                "out_start": len(prompt_ids),
                "target": r["out"],
            }
        )
    return samples


def prepare_typo_eval_samples(
    tokenizer,
    meta: dict[str, Any],
    id_to_py_syl: dict[int, str],
    id_to_any_py_tok: dict[int, str],
    syl_set: set[str],
    forward_map: dict[str, Any],
    limit: int = 400,
    max_len: int = 256,
) -> list[dict[str, Any]]:
    """Build deterministic held-out valid-syllable typo validation set (1 typo/sample)."""
    ctx_id = int(meta["special_token_ids"]["ctx"])
    py_id = int(meta["special_token_ids"]["py"])
    out_id = int(meta["special_token_ids"]["out"])
    eos_id = int(meta["special_token_ids"]["eos"])
    py_tok_to_id = meta["py_token_to_id"]

    rows: list[dict[str, Any]] = []
    for p in (EVAL_COMM_PATH, EVAL_CORE_PATH):
        if os.path.exists(p):
            with open(p, "r", encoding="utf-8") as f:
                for line in f:
                    if line.strip():
                        rows.append(json.loads(line))

    rng = random.Random(77889)
    rng.shuffle(rows)

    samples: list[dict[str, Any]] = []
    for r in rows:
        if r.get("mode") == "jianpin":
            continue
        ctx_ids = tokenizer.encode(r["ctx"], add_special_tokens=False) if r["ctx"] else []
        py_ids = build_pinyin_token_ids(
            r["py_raw"], py_tok_to_id, tokenizer, syllable_set=syl_set
        )
        out_ids = tokenizer.encode(r["out"], add_special_tokens=False)
        overhead = 4 + len(py_ids) + len(out_ids)
        ctx_budget = max(0, max_len - overhead)
        if len(ctx_ids) > ctx_budget:
            ctx_ids = ctx_ids[-ctx_budget:] if ctx_budget > 0 else []
        prompt_ids = [ctx_id] + ctx_ids + [py_id] + py_ids + [out_id]
        full_ids = prompt_ids + out_ids + [eos_id]

        # Force exactly 1 typo if sample has >= 2 eligible 2+ letter syllables
        valid_pos = [tid for tid in py_ids if tid in id_to_py_syl and forward_map.get(id_to_py_syl[tid])]
        if len(valid_pos) < 2:
            continue

        new_seq, new_os, nt = perturb_token_sequence(
            seq=full_ids,
            out_start=len(prompt_ids),
            py_id=py_id,
            out_id=out_id,
            id_to_py_syl=id_to_py_syl,
            id_to_any_py_tok=id_to_any_py_tok,
            py_tok_to_id=py_tok_to_id,
            syl_set=syl_set,
            tokenizer=tokenizer,
            forward_map=forward_map,
            rng=rng,
            p_syl=1.0,
            max_typos=1,
            max_len=max_len,
        )
        if nt >= 1:
            samples.append(
                {
                    "prompt_ids": new_seq[:new_os],
                    "full_ids": new_seq,
                    "out_start": new_os,
                    "target": r["out"],
                }
            )
            if len(samples) >= limit:
                break
    return samples


@torch.no_grad()
def run_validation(
    model,
    tokenizer,
    eval_samples: list[dict[str, Any]],
    pad_id: int,
    eos_id: int,
    device: torch.device,
    gen_limit: int = 160,
) -> dict[str, float]:
    if not eval_samples:
        return {"val_loss": 0.0, "val_top1": 0.0}

    model.eval()
    total_loss = 0.0
    total_tokens = 0
    bs = 32
    use_cuda = device.type == "cuda"

    for i in range(0, len(eval_samples), bs):
        chunk = eval_samples[i : i + bs]
        batch = [(s["full_ids"], s["out_start"], 1.0) for s in chunk]
        input_ids, attn_mask, labels, _, _ = collate_batch(batch, pad_id, device)
        with torch.amp.autocast("cuda", dtype=torch.bfloat16, enabled=use_cuda):
            val_loss_t, valid = compute_unweighted_masked_loss(
                model, input_ids, attn_mask, labels
            )
        if valid > 0:
            total_loss += float(val_loss_t.item()) * valid
            total_tokens += valid

    gen_subset = eval_samples[:gen_limit] if gen_limit > 0 else eval_samples
    exact = 0
    orig_padding_side = tokenizer.padding_side
    tokenizer.padding_side = "left"
    gen_bs = 32
    for i in range(0, len(gen_subset), gen_bs):
        chunk = gen_subset[i : i + gen_bs]
        max_p = max(len(s["prompt_ids"]) for s in chunk)
        inp = torch.full((len(chunk), max_p), pad_id, dtype=torch.long, device=device)
        mask = torch.zeros((len(chunk), max_p), dtype=torch.long, device=device)
        for j, s in enumerate(chunk):
            p = s["prompt_ids"]
            inp[j, max_p - len(p) :] = torch.tensor(p, dtype=torch.long, device=device)
            mask[j, max_p - len(p) :] = 1
        gen_out = model.generate(
            input_ids=inp,
            attention_mask=mask,
            max_new_tokens=36,
            do_sample=False,
            pad_token_id=pad_id,
            eos_token_id=eos_id,
        )
        for j, s in enumerate(chunk):
            pred_ids = gen_out[j, max_p:].tolist()
            if eos_id in pred_ids:
                pred_ids = pred_ids[: pred_ids.index(eos_id)]
            pred_txt = tokenizer.decode(pred_ids, skip_special_tokens=True).strip()
            if pred_txt == s["target"].strip():
                exact += 1
    tokenizer.padding_side = orig_padding_side
    model.train()

    return {
        "val_loss": total_loss / max(1, total_tokens),
        "val_top1": exact / max(1, len(gen_subset)),
    }


def atomic_sync_dir(src_dir: str, dst_dir: str) -> None:
    tmp_dst = dst_dir + ".tmp_" + str(os.getpid())
    if os.path.exists(tmp_dst):
        shutil.rmtree(tmp_dst)
    shutil.copytree(src_dir, tmp_dst)
    if os.path.exists(dst_dir):
        shutil.rmtree(dst_dir)
    os.replace(tmp_dst, dst_dir)


def save_checkpoint(
    model,
    tokenizer,
    optimizer,
    state: dict[str, Any],
    is_best: bool,
    keep_last: int = 2,
) -> str:
    step_tag = f"step_{state['global_step']:06d}"
    local_step_dir = os.path.join(LOCAL_CKPT_DIR, step_tag)
    local_tmp = local_step_dir + ".tmp"
    if os.path.exists(local_tmp):
        shutil.rmtree(local_tmp)
    os.makedirs(local_tmp, exist_ok=True)

    model.save_pretrained(local_tmp)
    tokenizer.save_pretrained(local_tmp)
    torch.save(optimizer.state_dict(), os.path.join(local_tmp, "optimizer.pt"))
    with open(os.path.join(local_tmp, "trainer_state.json"), "w", encoding="utf-8") as f:
        json.dump(state, f, ensure_ascii=False, indent=2)

    if os.path.exists(local_step_dir):
        shutil.rmtree(local_step_dir)
    os.replace(local_tmp, local_step_dir)

    os.makedirs(DRIVE_CKPT_DIR, exist_ok=True)
    drive_step_dir = os.path.join(DRIVE_CKPT_DIR, step_tag)
    atomic_sync_dir(local_step_dir, drive_step_dir)

    if is_best:
        best_local = os.path.join(LOCAL_CKPT_DIR, "best_model")
        best_tmp = best_local + ".tmp"
        if os.path.exists(best_tmp):
            shutil.rmtree(best_tmp)
        os.makedirs(best_tmp, exist_ok=True)
        model.save_pretrained(best_tmp)
        tokenizer.save_pretrained(best_tmp)
        with open(os.path.join(best_tmp, "trainer_state.json"), "w", encoding="utf-8") as f:
            json.dump(state, f, ensure_ascii=False, indent=2)
        if os.path.exists(best_local):
            shutil.rmtree(best_local)
        os.replace(best_tmp, best_local)
        atomic_sync_dir(best_local, os.path.join(DRIVE_CKPT_DIR, "best_model"))

    for ckpt_root in (LOCAL_CKPT_DIR, DRIVE_CKPT_DIR):
        step_dirs = sorted(glob.glob(os.path.join(ckpt_root, "step_*")))
        step_dirs = [d for d in step_dirs if not d.endswith(".tmp") and ".tmp_" not in d]
        for old in step_dirs[:-keep_last]:
            shutil.rmtree(old, ignore_errors=True)

    return drive_step_dir


def find_latest_checkpoint(arg: str) -> str | None:
    if not arg or arg.lower() == "none":
        return None
    if arg.lower() != "auto":
        return arg if os.path.isdir(arg) else None

    candidates = []
    for root in (LOCAL_CKPT_DIR, DRIVE_CKPT_DIR):
        for d in glob.glob(os.path.join(root, "step_*")):
            if ".tmp" in d:
                continue
            state_p = os.path.join(d, "trainer_state.json")
            if os.path.exists(state_p):
                try:
                    with open(state_p, "r", encoding="utf-8") as f:
                        st = json.load(f)
                    candidates.append((int(st.get("global_step", 0)), d))
                except Exception:
                    pass
    if not candidates:
        return None
    candidates.sort(key=lambda x: x[0], reverse=True)
    return candidates[0][1]


def sync_logs_to_drive() -> None:
    os.makedirs(DRIVE_LOG_DIR, exist_ok=True)
    if os.path.exists(LOCAL_LOG_PATH):
        shutil.copy2(LOCAL_LOG_PATH, os.path.join(DRIVE_LOG_DIR, "train_phase4_typo.log"))


def log_metrics(entry: dict[str, Any]) -> None:
    os.makedirs(DRIVE_LOG_DIR, exist_ok=True)
    p = os.path.join(DRIVE_LOG_DIR, "metrics_phase4_typo.jsonl")
    with open(p, "a", encoding="utf-8") as f:
        f.write(json.dumps(entry, ensure_ascii=False) + "\n")
    sync_logs_to_drive()


def evaluate_all(
    model,
    tokenizer,
    core_samples: list[dict[str, Any]],
    acg_samples: list[dict[str, Any]],
    typo_samples: list[dict[str, Any]],
    pad_id: int,
    eos_id: int,
    device: torch.device,
) -> dict[str, float]:
    vc = run_validation(model, tokenizer, core_samples, pad_id, eos_id, device, gen_limit=160)
    va = run_validation(model, tokenizer, acg_samples, pad_id, eos_id, device, gen_limit=160)
    vt = run_validation(model, tokenizer, typo_samples, pad_id, eos_id, device, gen_limit=160)
    combined = 0.4 * vc["val_loss"] + 0.3 * va["val_loss"] + 0.3 * vt["val_loss"]
    return {
        "val_loss_core": round(vc["val_loss"], 4),
        "val_top1_core": round(vc["val_top1"], 4),
        "val_loss_acg": round(va["val_loss"], 4),
        "val_top1_acg": round(va["val_top1"], 4),
        "val_loss_typo": round(vt["val_loss"], 4),
        "val_top1_typo": round(vt["val_top1"], 4),
        "val_loss_combined": round(combined, 4),
    }


def main() -> None:
    args = parse_args()
    torch.manual_seed(args.seed)
    if torch.cuda.is_available():
        torch.backends.cuda.matmul.allow_tf32 = True
        torch.backends.cudnn.allow_tf32 = True

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    if args.micro_bs <= 0:
        vram_gb = (
            torch.cuda.get_device_properties(0).total_memory / (1024**3)
            if device.type == "cuda"
            else 0.0
        )
        args.micro_bs = 128 if vram_gb >= 30.0 else 64
    if args.grad_accum <= 0:
        args.grad_accum = max(1, 256 // args.micro_bs)

    meta = load_meta()
    py_id = int(meta["special_token_ids"]["py"])
    out_id = int(meta["special_token_ids"]["out"])
    eos_id = int(meta["special_token_ids"]["eos"])
    py_tok_to_id = meta["py_token_to_id"]

    load_pinyin_dicts()
    syl_set, _, _ = get_pinyin_vocab()
    forward_map, _, _ = build_valid_typo_graph(syl_set)

    id_to_any_py_tok = {int(tid): tok for tok, tid in py_tok_to_id.items()}
    id_to_py_syl = {
        int(tid): tok[4:-1]
        for tok, tid in py_tok_to_id.items()
        if len(tok) > 6 and tok.startswith("<py:") and tok.endswith(">")
    }

    os.makedirs(LOCAL_CKPT_DIR, exist_ok=True)
    os.makedirs(DRIVE_CKPT_DIR, exist_ok=True)
    os.makedirs(DRIVE_LOG_DIR, exist_ok=True)

    resume_dir = None if args.smoke_test else find_latest_checkpoint(args.resume_from_checkpoint)
    if resume_dir:
        model_src = resume_dir
    elif args.base_model_dir != "auto":
        model_src = args.base_model_dir
    elif os.path.isdir(LOCAL_BASE_MODEL_DIR):
        model_src = LOCAL_BASE_MODEL_DIR
    else:
        model_src = BASE_MODEL_DIR

    if not os.path.isdir(model_src):
        raise FileNotFoundError(f"Base model directory not found: {model_src}")

    print(
        f"[PHASE 4 INIT] model={model_src}, device={device}, micro_bs={args.micro_bs}, "
        f"grad_accum={args.grad_accum}, p_syl={args.p_syl}, max_typos={args.max_typos}",
        flush=True,
    )

    tokenizer = AutoTokenizer.from_pretrained(model_src)
    pad_id = tokenizer.pad_token_id if tokenizer.pad_token_id is not None else eos_id
    dtype = torch.bfloat16 if (device.type == "cuda" and torch.cuda.is_bf16_supported()) else (
        torch.float16 if device.type == "cuda" else torch.float32
    )
    model = AutoModelForCausalLM.from_pretrained(
        model_src,
        dtype=dtype,
        attn_implementation="sdpa",
    ).to(device)
    model.config.use_cache = False
    if args.grad_ckpt:
        model.gradient_checkpointing_enable()

    shard_specs = select_training_shards(args.n_core_shards, args.n_comm_shards, args.n_p3_shards)
    if not shard_specs:
        raise RuntimeError("No training shards discovered on local or Drive!")
    if args.smoke_test:
        shard_specs = [shard_specs[0]]

    print(
        f"[PHASE 4 SHARDS] Selected {len(shard_specs)} shards: "
        + ", ".join(f"{s['pool']}:{s['name']}" for s in shard_specs),
        flush=True,
    )

    total_est_rows = 0
    for sp in shard_specs:
        _, nrows = ensure_local_shard(sp)
        total_est_rows += nrows
    print(f"[PHASE 4 SHARDS] Staged locally, total rows={total_est_rows:,}", flush=True)

    state: dict[str, Any] = {
        "phase": 4,
        "phase4_step": 0,
        "global_step": 0,
        "consumed_shards": [],
        "current_shard": None,
        "current_batch_idx": 0,
        "best_val_loss": 1e9,
        "seen_tokens": 0,
        "p_syl": args.p_syl,
        "max_typos": args.max_typos,
    }
    resumed_opt_path = None
    if resume_dir:
        with open(os.path.join(resume_dir, "trainer_state.json"), "r", encoding="utf-8") as f:
            state.update(json.load(f))
        saved_mbs = int(state.get("micro_bs", args.micro_bs))
        if saved_mbs != args.micro_bs and int(state.get("current_batch_idx", 0)) > 0:
            state["current_batch_idx"] = (int(state["current_batch_idx"]) * saved_mbs) // args.micro_bs
        resumed_opt_path = os.path.join(resume_dir, "optimizer.pt")
        print(f"[PHASE 4 RESUME] Restored state at global_step={state['global_step']}", flush=True)
    state["micro_bs"] = args.micro_bs

    core_eval = prepare_eval_samples(EVAL_CORE_PATH, tokenizer, meta, args.val_samples, args.max_len, shuffle_seed=12345)
    acg_eval = prepare_eval_samples(EVAL_ACG_PATH, tokenizer, meta, args.val_samples, args.max_len, shuffle_seed=54321)
    typo_eval = prepare_typo_eval_samples(
        tokenizer, meta, id_to_py_syl, id_to_any_py_tok, syl_set, forward_map,
        limit=args.val_samples, max_len=args.max_len,
    )
    print(
        f"[PHASE 4 EVAL] Loaded core={len(core_eval)}, acg={len(acg_eval)}, typo={len(typo_eval)}",
        flush=True,
    )

    optimizer = torch.optim.AdamW(
        model.parameters(),
        lr=args.max_lr,
        betas=(0.9, 0.95),
        weight_decay=args.weight_decay,
    )
    if resumed_opt_path and os.path.exists(resumed_opt_path):
        optimizer.load_state_dict(torch.load(resumed_opt_path, map_location=device))
        print("[PHASE 4 RESUME] Optimizer state loaded.", flush=True)

    stop_requested = False

    def _sig_handler(signum, _frame):
        nonlocal stop_requested
        stop_requested = True
        print(f"\n[SIGNAL {signum}] Graceful checkpoint requested...", flush=True)

    signal.signal(signal.SIGTERM, _sig_handler)
    signal.signal(signal.SIGINT, _sig_handler)

    if state["global_step"] == 0 and not args.smoke_test:
        init_val = evaluate_all(model, tokenizer, core_eval, acg_eval, typo_eval, pad_id, eos_id, device)
        print(f"[PHASE 4 BASELINE (v2_acg)] {init_val}", flush=True)
        log_metrics({"ts": time.time(), "phase": 4, "event": "baseline", "global_step": 0, **init_val})

    model.train()
    optimizer.zero_grad(set_to_none=True)

    eff_bs = args.micro_bs * args.grad_accum
    smoke_target = 20
    total_steps = smoke_target if args.smoke_test else max(10, math.ceil(total_est_rows / eff_bs))
    warmup_steps = 4 if args.smoke_test else max(20, int(args.warmup_ratio * total_steps))

    accum_count = 0
    micro_loss_sum = 0.0
    micro_tokens = 0
    running_loss = 0.0
    running_tokens = 0
    running_steps = 0
    t_window = time.time()

    consumed = set(state.get("consumed_shards", []))
    spec_by_key = {f"{s['pool']}:{s['name']}": s for s in shard_specs}
    # deterministic interleaved order across pools
    ordered_keys = list(spec_by_key.keys())
    random.Random(args.seed + 99).shuffle(ordered_keys)

    for key in ordered_keys:
        if stop_requested or (args.smoke_test and state["phase4_step"] >= smoke_target):
            break
        if key in consumed:
            continue
        if state["current_shard"] is not None and state["current_shard"] != key:
            continue

        state["current_shard"] = key
        spec = spec_by_key[key]
        shard_seed = args.seed + int(hashlib.md5(key.encode()).hexdigest()[:8], 16) % 100000
        batches, n_rows, pstats = load_shard_batches(
            spec=spec,
            micro_bs=args.micro_bs,
            seed=shard_seed,
            py_id=py_id,
            out_id=out_id,
            id_to_py_syl=id_to_py_syl,
            id_to_any_py_tok=id_to_any_py_tok,
            py_tok_to_id=py_tok_to_id,
            syl_set=syl_set,
            tokenizer=tokenizer,
            forward_map=forward_map,
            p_syl=args.p_syl,
            max_typos=args.max_typos,
            max_len=args.max_len,
        )
        start_b = int(state.get("current_batch_idx", 0))
        syl_rate = 100.0 * pstats["total_typos"] / max(1, pstats["eligible_syls"])
        row_rate = 100.0 * pstats["perturbed_rows"] / max(1, n_rows)
        print(
            f"[PHASE 4] Shard {key}: rows={n_rows:,}, perturbed_rows={pstats['perturbed_rows']:,} "
            f"({row_rate:.2f}%), typos={pstats['total_typos']:,}/{pstats['eligible_syls']:,} "
            f"({syl_rate:.2f}%), batches={len(batches)}, start_b={start_b}",
            flush=True,
        )

        for b_idx in range(start_b, len(batches)):
            input_ids, attn_mask, labels, weights, n_tok = collate_batch(
                batches[b_idx], pad_id, device
            )
            micro_loss = backward_microbatch(
                model, input_ids, attn_mask, labels, weights, args.grad_accum
            )
            micro_loss_sum += micro_loss
            micro_tokens += n_tok
            accum_count += 1

            if accum_count >= args.grad_accum:
                lr = cosine_lr(
                    state["phase4_step"], warmup_steps, total_steps, args.max_lr, args.min_lr
                )
                for pg in optimizer.param_groups:
                    pg["lr"] = lr
                torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
                optimizer.step()
                optimizer.zero_grad(set_to_none=True)

                step_loss = micro_loss_sum / accum_count
                assert not math.isnan(step_loss) and not math.isinf(step_loss), f"Invalid Phase 4 loss: {step_loss}"
                running_loss += step_loss
                running_tokens += micro_tokens
                running_steps += 1
                state["seen_tokens"] += micro_tokens
                state["phase4_step"] += 1
                state["global_step"] += 1
                state["current_batch_idx"] = b_idx + 1
                accum_count = 0
                micro_loss_sum = 0.0
                micro_tokens = 0

                if (
                    state["phase4_step"] % args.log_every == 0
                    or (args.smoke_test and state["phase4_step"] % 5 == 0)
                ):
                    dt = max(1e-3, time.time() - t_window)
                    tps = running_tokens / dt
                    avg_l = running_loss / max(1, running_steps)
                    pct = 100.0 * state["phase4_step"] / max(1, total_steps)
                    vram_gb = (
                        torch.cuda.max_memory_allocated() / (1024**3)
                        if device.type == "cuda"
                        else 0.0
                    )
                    eta_min = ((total_steps - state["phase4_step"]) * (dt / max(1, running_steps))) / 60.0
                    print(
                        f"[P4 step {state['phase4_step']}/{total_steps} ({pct:.1f}%)] "
                        f"loss={avg_l:.4f} lr={lr:.2e} tok/s={tps:.0f} vram={vram_gb:.1f}GB eta={eta_min:.1f}m",
                        flush=True,
                    )
                    sync_logs_to_drive()
                    running_loss = 0.0
                    running_tokens = 0
                    running_steps = 0
                    t_window = time.time()

                if (not args.smoke_test) and (state["global_step"] % args.save_every == 0):
                    val = evaluate_all(
                        model, tokenizer, core_eval, acg_eval, typo_eval, pad_id, eos_id, device
                    )
                    is_best = val["val_loss_combined"] < state["best_val_loss"]
                    if is_best:
                        state["best_val_loss"] = val["val_loss_combined"]
                    ckpt_dir = save_checkpoint(model, tokenizer, optimizer, state, is_best)
                    rec = {
                        "ts": time.time(),
                        "phase": 4,
                        "global_step": state["global_step"],
                        "train_loss": round(step_loss, 4),
                        "lr": lr,
                        "seen_tokens": state["seen_tokens"],
                        **val,
                        "ckpt": ckpt_dir,
                    }
                    log_metrics(rec)
                    print(f"[VAL P4 step {state['global_step']}] {val} -> {ckpt_dir}", flush=True)

                if args.smoke_test and state["phase4_step"] >= smoke_target:
                    break
                if stop_requested:
                    break

        if not stop_requested and not (args.smoke_test and state["phase4_step"] >= smoke_target):
            consumed.add(key)
            state["consumed_shards"] = sorted(consumed)
            state["current_shard"] = None
            state["current_batch_idx"] = 0

    if accum_count > 0 and not stop_requested and not args.smoke_test:
        torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
        optimizer.step()
        optimizer.zero_grad(set_to_none=True)
        state["phase4_step"] += 1
        state["global_step"] += 1
        state["seen_tokens"] += micro_tokens

    val = evaluate_all(model, tokenizer, core_eval, acg_eval, typo_eval, pad_id, eos_id, device)
    is_best = val["val_loss_combined"] < state["best_val_loss"]
    if is_best:
        state["best_val_loss"] = val["val_loss_combined"]

    if args.smoke_test:
        print(f"[PHASE 4 SMOKE TEST PASSED] step={state['global_step']}, val={val}", flush=True)
        return

    ckpt_dir = save_checkpoint(model, tokenizer, optimizer, state, is_best=is_best)
    log_metrics(
        {
            "ts": time.time(),
            "phase": 4,
            "event": "training_complete" if not stop_requested else "sigterm_checkpoint",
            "global_step": state["global_step"],
            "seen_tokens": state["seen_tokens"],
            **val,
            "ckpt": ckpt_dir,
        }
    )

    if not stop_requested:
        tmp_final = FINAL_V3_DIR + ".tmp"
        if os.path.exists(tmp_final):
            shutil.rmtree(tmp_final)
        os.makedirs(tmp_final, exist_ok=True)
        model.save_pretrained(tmp_final)
        tokenizer.save_pretrained(tmp_final)
        for script_fn in ("pinyin_utils.py", "typo_graph.py", "05_infer.py"):
            shutil.copy2(
                os.path.join(SCRIPT_DIR, script_fn),
                os.path.join(tmp_final, script_fn),
            )
        with open(os.path.join(tmp_final, "trainer_state.json"), "w", encoding="utf-8") as f:
            json.dump(state, f, ensure_ascii=False, indent=2)
        if os.path.exists(FINAL_V3_DIR):
            shutil.rmtree(FINAL_V3_DIR)
        os.replace(tmp_final, FINAL_V3_DIR)
        print(
            f"[PHASE 4 COMPLETE] final_model_v3_typo saved to {FINAL_V3_DIR}, final val={val}",
            flush=True,
        )
    sync_logs_to_drive()


if __name__ == "__main__":
    main()
