"""Phase 3 Weighted Fine-Tuning for ACG & Proper-Noun Recall (Native PyTorch).

Loads Phase 2 final_model (/content/drive/MyDrive/pinyin_llm/final_model),
trains 1 full epoch over /content/work/phase3_shards/ with per-sample
loss_weight weighting, evaluates every save_every steps on BOTH eval_set.jsonl
and eval_set_acg_proper.jsonl, checkpoints to checkpoints_phase3/, and exports
/content/drive/MyDrive/pinyin_llm/final_model_v2_acg/ without modifying final_model/.
"""

from __future__ import annotations

import argparse
import glob
import hashlib
import json
import math
import os
import random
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

BASE_MODEL_DIR = "/content/drive/MyDrive/pinyin_llm/final_model"
INIT_MODEL_DIR = "/content/work/init_model"
DRIVE_INIT_DIR = "/content/drive/MyDrive/pinyin_llm/init_model"

LOCAL_SHARDS_DIR = "/content/work/phase3_shards"
DRIVE_SHARDS_DIR = "/content/drive/MyDrive/pinyin_llm/phase3_shards"

EVAL_CORE_PATH = "/content/drive/MyDrive/pinyin_llm/eval_set.jsonl"
EVAL_ACG_PATH = "/content/drive/MyDrive/pinyin_llm/eval_set_acg_proper.jsonl"

LOCAL_CKPT_DIR = "/content/work/checkpoints_phase3"
DRIVE_CKPT_DIR = "/content/drive/MyDrive/pinyin_llm/checkpoints_phase3"
FINAL_V2_DIR = "/content/drive/MyDrive/pinyin_llm/final_model_v2_acg"

LOCAL_LOG_PATH = "/content/work/logs/train_phase3.log"
DRIVE_LOG_DIR = "/content/drive/MyDrive/pinyin_llm/logs"


def parse_args() -> argparse.Namespace:
    p = argparse.ArgumentParser()
    p.add_argument("--base_model_dir", type=str, default=BASE_MODEL_DIR)
    p.add_argument("--local_shards_dir", type=str, default=LOCAL_SHARDS_DIR)
    p.add_argument("--drive_shards_dir", type=str, default=DRIVE_SHARDS_DIR)
    p.add_argument("--micro_bs", type=int, default=128)
    p.add_argument("--grad_accum", type=int, default=2)
    p.add_argument("--max_lr", type=float, default=2.0e-5)
    p.add_argument("--min_lr", type=float, default=2.0e-6)
    p.add_argument("--warmup_ratio", type=float, default=0.05)
    p.add_argument("--weight_decay", type=float, default=0.01)
    p.add_argument("--weight_norm", type=float, default=1.5)
    p.add_argument("--est_samples", type=int, default=2200000)
    p.add_argument("--save_every", type=int, default=1000)
    p.add_argument("--log_every", type=int, default=50)
    p.add_argument("--val_samples", type=int, default=400)
    p.add_argument("--val_acg_samples", type=int, default=600)
    p.add_argument("--max_len", type=int, default=256)
    p.add_argument("--seed", type=int, default=42)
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


def list_ready_shards(local_dir: str, drive_dir: str) -> list[str]:
    os.makedirs(local_dir, exist_ok=True)
    local_set = {
        os.path.basename(p)
        for p in glob.glob(os.path.join(local_dir, "phase3_shard_*.parquet"))
        if not p.endswith(".tmp") and ".tmp" not in os.path.basename(p)
    }
    if os.path.isdir(drive_dir):
        drive_names = sorted(
            os.path.basename(p)
            for p in glob.glob(os.path.join(drive_dir, "phase3_shard_*.parquet"))
            if not p.endswith(".tmp") and ".tmp" not in os.path.basename(p)
        )
        for name in drive_names:
            if name not in local_set:
                src = os.path.join(drive_dir, name)
                if os.path.exists(src + ".tmp"):
                    continue
                dst = os.path.join(local_dir, name)
                tmp = dst + ".tmp"
                shutil.copy2(src, tmp)
                os.replace(tmp, dst)
                local_set.add(name)
    return sorted(local_set)


def read_manifest(local_dir: str, drive_dir: str) -> dict[str, Any] | None:
    for d in (local_dir, drive_dir):
        p = os.path.join(d, "MANIFEST_PHASE3.json")
        if os.path.exists(p):
            try:
                with open(p, "r", encoding="utf-8") as f:
                    return json.load(f)
            except Exception:
                return None
    return None


def load_shard_batches(
    shard_name: str,
    local_dir: str,
    drive_dir: str,
    micro_bs: int,
    seed: int,
    mega_batch_rows: int = 4096,
) -> tuple[list[list[tuple[list[int], int, float]]], int]:
    """Load a Phase 3 parquet shard and build length-grouped, shuffled micro-batches."""
    path = os.path.join(local_dir, shard_name)
    if not os.path.exists(path):
        drive_path = os.path.join(drive_dir, shard_name)
        tmp = path + ".tmp"
        shutil.copy2(drive_path, tmp)
        os.replace(tmp, path)

    table = pq.read_table(path, columns=["input_ids", "out_start", "seq_len", "loss_weight"])
    ids_col = table["input_ids"].to_pylist()
    out_col = table["out_start"].to_pylist()
    len_col = table["seq_len"].to_pylist()
    wt_col = table["loss_weight"].to_pylist()
    n_rows = len(ids_col)

    rng = random.Random(seed)
    indices = list(range(n_rows))
    rng.shuffle(indices)

    micro_batches: list[list[tuple[list[int], int, float]]] = []
    for start in range(0, n_rows, mega_batch_rows):
        chunk_idx = indices[start : start + mega_batch_rows]
        chunk_idx.sort(key=lambda i: len_col[i])
        for b_start in range(0, len(chunk_idx), micro_bs):
            b_idx = chunk_idx[b_start : b_start + micro_bs]
            micro_batches.append(
                [(ids_col[i], int(out_col[i]), float(wt_col[i])) for i in b_idx]
            )

    rng.shuffle(micro_batches)
    return micro_batches, n_rows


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
    """Compute weighted cross-entropy sum and active token count on shift_labels != -100."""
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
    weighted_sum = (tok_losses * tok_weights).sum()
    return weighted_sum, n_valid


def compute_unweighted_masked_loss(
    model,
    input_ids: torch.Tensor,
    attn_mask: torch.Tensor,
    labels: torch.Tensor,
) -> tuple[torch.Tensor, int]:
    """Compute unweighted masked cross-entropy mean and token count for validation."""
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
    weight_norm: float = 1.5,
    max_chunk_tokens: int = 4096,
) -> float:
    """Weighted forward/backward across microbatch, chunking along batch dim if needed."""
    bs, seq_len = input_ids.shape
    total_valid = int((labels[:, 1:] != -100).sum().item())
    if total_valid == 0:
        return 0.0

    denom = float(total_valid) * max(1e-6, float(weight_norm))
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
        shutil.copy2(LOCAL_LOG_PATH, os.path.join(DRIVE_LOG_DIR, "train_phase3.log"))


def log_metrics(entry: dict[str, Any]) -> None:
    os.makedirs(DRIVE_LOG_DIR, exist_ok=True)
    p = os.path.join(DRIVE_LOG_DIR, "metrics_phase3.jsonl")
    with open(p, "a", encoding="utf-8") as f:
        f.write(json.dumps(entry, ensure_ascii=False) + "\n")
    sync_logs_to_drive()


def evaluate_both(
    model,
    tokenizer,
    core_samples: list[dict[str, Any]],
    acg_samples: list[dict[str, Any]],
    pad_id: int,
    eos_id: int,
    device: torch.device,
) -> dict[str, float]:
    val_core = run_validation(
        model, tokenizer, core_samples, pad_id, eos_id, device, gen_limit=160
    )
    val_acg = run_validation(
        model, tokenizer, acg_samples, pad_id, eos_id, device, gen_limit=len(acg_samples)
    )
    combined = (
        0.5 * val_core["val_loss"] + 0.5 * val_acg["val_loss"]
        if acg_samples
        else val_core["val_loss"]
    )
    return {
        "val_loss_core": val_core["val_loss"],
        "val_top1_core": val_core["val_top1"],
        "val_loss_acg": val_acg["val_loss"],
        "val_top1_acg": val_acg["val_top1"],
        "val_loss_combined": combined,
    }


def main() -> None:
    args = parse_args()
    torch.manual_seed(args.seed)
    if torch.cuda.is_available():
        torch.backends.cuda.matmul.allow_tf32 = True
        torch.backends.cudnn.allow_tf32 = True

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    meta = load_meta()
    eos_id = int(meta["special_token_ids"]["eos"])

    os.makedirs(LOCAL_CKPT_DIR, exist_ok=True)
    os.makedirs(DRIVE_CKPT_DIR, exist_ok=True)
    os.makedirs(DRIVE_LOG_DIR, exist_ok=True)

    resume_dir = None if args.smoke_test else find_latest_checkpoint(args.resume_from_checkpoint)
    model_src = resume_dir if resume_dir else args.base_model_dir
    if not os.path.isdir(model_src):
        raise FileNotFoundError(f"Model directory not found: {model_src}")
    print(f"[PHASE 3 INIT] Loading model & tokenizer from: {model_src} (device={device})", flush=True)

    tokenizer = AutoTokenizer.from_pretrained(model_src)
    pad_id = tokenizer.pad_token_id if tokenizer.pad_token_id is not None else eos_id
    model = AutoModelForCausalLM.from_pretrained(
        model_src,
        dtype=torch.bfloat16 if device.type == "cuda" else torch.float32,
        attn_implementation="sdpa",
    ).to(device)
    model.config.use_cache = False
    if args.grad_ckpt:
        model.gradient_checkpointing_enable()

    state: dict[str, Any] = {
        "phase": 3,
        "phase3_step": 0,
        "global_step": 0,
        "consumed_shards": [],
        "current_shard": None,
        "current_batch_idx": 0,
        "best_val_loss": 1e9,
        "seen_tokens": 0,
    }
    resumed_opt_path = None
    if resume_dir:
        with open(os.path.join(resume_dir, "trainer_state.json"), "r", encoding="utf-8") as f:
            state.update(json.load(f))
        saved_mbs = int(state.get("micro_bs", args.micro_bs))
        if saved_mbs != args.micro_bs and int(state.get("current_batch_idx", 0)) > 0:
            old_b = int(state["current_batch_idx"])
            state["current_batch_idx"] = (old_b * saved_mbs) // args.micro_bs
        resumed_opt_path = os.path.join(resume_dir, "optimizer.pt")
        print(f"[PHASE 3 RESUME] Restored state at global_step={state['global_step']}", flush=True)
    state["micro_bs"] = args.micro_bs

    core_eval = prepare_eval_samples(
        EVAL_CORE_PATH, tokenizer, meta, args.val_samples, args.max_len, shuffle_seed=12345
    )
    acg_eval = prepare_eval_samples(
        EVAL_ACG_PATH, tokenizer, meta, args.val_acg_samples, args.max_len, shuffle_seed=54321
    )
    print(f"[PHASE 3 INIT] Eval loaded: core={len(core_eval)}, acg_proper={len(acg_eval)}", flush=True)

    stop_requested = False

    def handle_sig(signum, frame):
        nonlocal stop_requested
        print(f"[SIGNAL] Received signal {signum}; will checkpoint after current step.", flush=True)
        stop_requested = True

    signal.signal(signal.SIGTERM, handle_sig)

    for param in model.parameters():
        param.requires_grad = True

    optimizer = torch.optim.AdamW(
        model.parameters(),
        lr=args.max_lr,
        betas=(0.9, 0.95),
        weight_decay=args.weight_decay,
        fused=(device.type == "cuda"),
    )
    if resumed_opt_path and os.path.exists(resumed_opt_path):
        optimizer.load_state_dict(torch.load(resumed_opt_path, map_location=device))
        resumed_opt_path = None
        print("[PHASE 3] Restored optimizer state.", flush=True)

    # Initial baseline eval before step 0 (if starting fresh)
    if state["global_step"] == 0 and not args.smoke_test:
        init_val = evaluate_both(model, tokenizer, core_eval, acg_eval, pad_id, eos_id, device)
        print(f"[PHASE 3 STEP 0 BASELINE] {init_val}", flush=True)
        log_metrics({"ts": time.time(), "phase": 3, "event": "baseline", "global_step": 0, **init_val})

    eff_bs = args.micro_bs * args.grad_accum
    smoke_target = state["phase3_step"] + 20
    consumed = set(state.get("consumed_shards", []))

    model.train()
    running_loss = 0.0
    running_tokens = 0
    running_steps = 0
    t_window = time.time()
    accum_count = 0
    micro_loss_sum = 0.0
    micro_tokens = 0
    optimizer.zero_grad(set_to_none=True)

    wait_start = None
    while not stop_requested:
        if args.smoke_test and state["phase3_step"] >= smoke_target:
            break

        ready = list_ready_shards(args.local_shards_dir, args.drive_shards_dir)
        manifest = read_manifest(args.local_shards_dir, args.drive_shards_dir)

        next_shard = None
        if state.get("current_shard") and state["current_shard"] not in consumed:
            if state["current_shard"] in ready:
                next_shard = state["current_shard"]
        if next_shard is None:
            remaining = [s for s in ready if s not in consumed]
            if remaining:
                next_shard = sorted(
                    remaining, key=lambda s: hashlib.md5(s.encode()).hexdigest()
                )[0]
                state["current_shard"] = next_shard
                state["current_batch_idx"] = 0

        if next_shard is None:
            if manifest is not None:
                expected = set(manifest.get("shards", []))
                if expected.issubset(consumed):
                    print("[PHASE 3] Manifest present and all shards consumed!", flush=True)
                    break
            elif ready and set(ready).issubset(consumed):
                print("[PHASE 3] All ready shards consumed!", flush=True)
                break
            if wait_start is None:
                wait_start = time.time()
                print("[PHASE 3] Waiting for phase3_shard_*.parquet...", flush=True)
            if time.time() - wait_start > 600:
                raise TimeoutError("Timed out waiting >10 min for phase3 shards.")
            time.sleep(5)
            continue

        wait_start = None
        batches, n_rows = load_shard_batches(
            next_shard,
            args.local_shards_dir,
            args.drive_shards_dir,
            args.micro_bs,
            seed=args.seed + 3000 + len(consumed),
        )
        start_b = int(state.get("current_batch_idx", 0))
        print(
            f"[PHASE 3] Processing {next_shard} ({n_rows} rows, {len(batches)} micro-batches, start_b={start_b})",
            flush=True,
        )

        for b_idx in range(start_b, len(batches)):
            input_ids, attn_mask, labels, weights, n_tok = collate_batch(
                batches[b_idx], pad_id, device
            )
            micro_loss = backward_microbatch(
                model,
                input_ids,
                attn_mask,
                labels,
                weights,
                args.grad_accum,
                weight_norm=args.weight_norm,
            )
            micro_loss_sum += micro_loss
            micro_tokens += n_tok
            accum_count += 1

            if accum_count >= args.grad_accum:
                manifest_now = read_manifest(args.local_shards_dir, args.drive_shards_dir)
                est_samples = (
                    int(manifest_now["total_samples"])
                    if manifest_now and "total_samples" in manifest_now
                    else args.est_samples
                )
                total_steps = (
                    smoke_target
                    if args.smoke_test
                    else max(state["phase3_step"] + 10, math.ceil(est_samples / eff_bs))
                )
                warmup_steps = 5 if args.smoke_test else max(20, int(args.warmup_ratio * total_steps))
                lr = cosine_lr(
                    state["phase3_step"],
                    warmup_steps,
                    total_steps,
                    args.max_lr,
                    args.min_lr,
                )
                for pg in optimizer.param_groups:
                    pg["lr"] = lr
                torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
                optimizer.step()
                optimizer.zero_grad(set_to_none=True)

                step_loss = micro_loss_sum / accum_count
                assert not math.isnan(step_loss) and not math.isinf(step_loss), f"Invalid Phase 3 loss: {step_loss}"
                running_loss += step_loss
                running_tokens += micro_tokens
                running_steps += 1
                state["seen_tokens"] += micro_tokens
                state["phase3_step"] += 1
                state["global_step"] += 1
                state["current_batch_idx"] = b_idx + 1
                accum_count = 0
                micro_loss_sum = 0.0
                micro_tokens = 0

                if (
                    state["phase3_step"] % args.log_every == 0
                    or (args.smoke_test and state["phase3_step"] % 5 == 0)
                ):
                    dt = max(1e-3, time.time() - t_window)
                    tps = running_tokens / dt
                    avg_l = running_loss / max(1, running_steps)
                    pct = 100.0 * state["phase3_step"] / max(1, total_steps)
                    vram_gb = (
                        torch.cuda.max_memory_allocated() / (1024**3)
                        if device.type == "cuda"
                        else 0.0
                    )
                    print(
                        f"[P3 step {state['phase3_step']}/{total_steps} ({pct:.1f}%)] "
                        f"loss={avg_l:.4f} lr={lr:.2e} tok/s={tps:.0f} vram={vram_gb:.1f}GB",
                        flush=True,
                    )
                    running_loss = 0.0
                    running_tokens = 0
                    running_steps = 0
                    t_window = time.time()

                if (not args.smoke_test) and (state["global_step"] % args.save_every == 0):
                    val = evaluate_both(
                        model, tokenizer, core_eval, acg_eval, pad_id, eos_id, device
                    )
                    is_best = val["val_loss_combined"] < state["best_val_loss"]
                    if is_best:
                        state["best_val_loss"] = val["val_loss_combined"]
                    ckpt_dir = save_checkpoint(model, tokenizer, optimizer, state, is_best)
                    rec = {
                        "ts": time.time(),
                        "phase": 3,
                        "global_step": state["global_step"],
                        "train_loss": step_loss,
                        "lr": lr,
                        "seen_tokens": state["seen_tokens"],
                        **val,
                        "ckpt": ckpt_dir,
                    }
                    log_metrics(rec)
                    print(f"[VAL P3 step {state['global_step']}] {val} -> {ckpt_dir}", flush=True)

                if args.smoke_test and state["phase3_step"] >= smoke_target:
                    break
                if stop_requested:
                    break

        if args.smoke_test and state["phase3_step"] >= smoke_target:
            break

        if not stop_requested:
            consumed.add(next_shard)
            state["consumed_shards"] = sorted(consumed)
            state["current_shard"] = None
            state["current_batch_idx"] = 0

    # Flush remaining accumulated gradients if any partial grad_accum at end of epoch
    if accum_count > 0 and not stop_requested:
        torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
        optimizer.step()
        optimizer.zero_grad(set_to_none=True)
        state["phase3_step"] += 1
        state["global_step"] += 1
        state["seen_tokens"] += micro_tokens

    val = evaluate_both(model, tokenizer, core_eval, acg_eval, pad_id, eos_id, device)
    is_best = val["val_loss_combined"] < state["best_val_loss"]
    if is_best:
        state["best_val_loss"] = val["val_loss_combined"]

    if args.smoke_test:
        print(f"[PHASE 3 SMOKE TEST PASSED] step={state['global_step']}, val={val}", flush=True)
        return

    ckpt_dir = save_checkpoint(model, tokenizer, optimizer, state, is_best=is_best)
    log_metrics(
        {
            "ts": time.time(),
            "phase": 3,
            "event": "training_complete" if not stop_requested else "sigterm_checkpoint",
            "global_step": state["global_step"],
            "seen_tokens": state["seen_tokens"],
            **val,
            "ckpt": ckpt_dir,
        }
    )

    if not stop_requested:
        tmp_final = FINAL_V2_DIR + ".tmp"
        if os.path.exists(tmp_final):
            shutil.rmtree(tmp_final)
        os.makedirs(tmp_final, exist_ok=True)
        model.save_pretrained(tmp_final)
        tokenizer.save_pretrained(tmp_final)
        shutil.copy2(
            os.path.join(SCRIPT_DIR, "pinyin_utils.py"),
            os.path.join(tmp_final, "pinyin_utils.py"),
        )
        shutil.copy2(
            os.path.join(SCRIPT_DIR, "05_infer.py"),
            os.path.join(tmp_final, "05_infer.py"),
        )
        with open(os.path.join(tmp_final, "trainer_state.json"), "w", encoding="utf-8") as f:
            json.dump(state, f, ensure_ascii=False, indent=2)
        if os.path.exists(FINAL_V2_DIR):
            shutil.rmtree(FINAL_V2_DIR)
        os.replace(tmp_final, FINAL_V2_DIR)
        print(
            f"[PHASE 3 COMPLETE] final_model_v2_acg saved to {FINAL_V2_DIR}, final val={val}",
            flush=True,
        )
    sync_logs_to_drive()


if __name__ == "__main__":
    main()
