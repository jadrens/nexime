"""Train Qwen3-0.6B-Base for Plan A Pinyin-to-Hanzi prediction (Native PyTorch).

Supports:
- Incremental shard discovery (starts Phase 1/2 immediately on fast shards while
  02_build_dataset.py --stage rest emits remaining shards).
- Two-phase schedule:
    Phase 1: Freeze all parameters except new rows [orig_vocab_len:] of embed_tokens
             via backward gradient hook. Train for phase1_steps (default 1500).
    Phase 2: Unfreeze all parameters, full fine-tuning across 1 complete epoch of all shards.
- Length-grouped dynamic padding within mega-batches for high L4 throughput.
- Atomic checkpointing + validation + Google Drive sync every save_every steps.
- Clean resume via `--resume_from_checkpoint auto`.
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

INIT_MODEL_DIR = "/content/work/init_model"
DRIVE_INIT_DIR = "/content/drive/MyDrive/pinyin_llm/init_model"
LOCAL_SHARDS_DIR = "/content/work/dataset_shards"
DRIVE_SHARDS_DIR = "/content/drive/MyDrive/pinyin_llm/dataset_shards"
EVAL_SET_PATH = "/content/drive/MyDrive/pinyin_llm/eval_set.jsonl"
LOCAL_CKPT_DIR = "/content/work/checkpoints"
DRIVE_CKPT_DIR = "/content/drive/MyDrive/pinyin_llm/checkpoints"
LOCAL_LOG_PATH = "/content/work/logs/train.log"
DRIVE_LOG_DIR = "/content/drive/MyDrive/pinyin_llm/logs"


def parse_args() -> argparse.Namespace:
    p = argparse.ArgumentParser()
    p.add_argument("--micro_bs", type=int, default=64)
    p.add_argument("--grad_accum", type=int, default=4)
    p.add_argument("--phase1_steps", type=int, default=1500)
    p.add_argument("--phase1_lr", type=float, default=1e-3)
    p.add_argument("--phase2_max_lr", type=float, default=8e-5)
    p.add_argument("--phase2_min_lr", type=float, default=8e-6)
    p.add_argument("--est_phase2_samples", type=int, default=8800000)
    p.add_argument("--save_every", type=int, default=1500)
    p.add_argument("--log_every", type=int, default=50)
    p.add_argument("--val_samples", type=int, default=400)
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


def list_ready_shards() -> list[str]:
    """Return sorted list of finalized shard filenames present locally (syncing missing shards from Drive)."""
    os.makedirs(LOCAL_SHARDS_DIR, exist_ok=True)
    local_set = {
        os.path.basename(p)
        for p in glob.glob(os.path.join(LOCAL_SHARDS_DIR, "shard_*.parquet"))
        if not p.endswith(".tmp") and ".tmp" not in os.path.basename(p)
    }
    if os.path.isdir(DRIVE_SHARDS_DIR):
        drive_names = sorted(
            os.path.basename(p)
            for p in glob.glob(os.path.join(DRIVE_SHARDS_DIR, "shard_*.parquet"))
            if not p.endswith(".tmp") and ".tmp" not in os.path.basename(p)
        )
        for name in drive_names:
            if name not in local_set:
                src = os.path.join(DRIVE_SHARDS_DIR, name)
                if os.path.exists(src + ".tmp"):
                    continue
                dst = os.path.join(LOCAL_SHARDS_DIR, name)
                tmp = dst + ".tmp"
                shutil.copy2(src, tmp)
                os.replace(tmp, dst)
                local_set.add(name)
    return sorted(local_set)


def read_manifest() -> dict[str, Any] | None:
    for d in (LOCAL_SHARDS_DIR, DRIVE_SHARDS_DIR):
        p = os.path.join(d, "MANIFEST_DONE.json")
        if os.path.exists(p):
            try:
                with open(p, "r", encoding="utf-8") as f:
                    return json.load(f)
            except Exception:
                return None
    return None


def load_shard_batches(
    shard_name: str,
    micro_bs: int,
    seed: int,
    mega_batch_rows: int = 4096,
) -> tuple[list[list[tuple[list[int], int]]], int]:
    """Load a parquet shard and build length-grouped, shuffled micro-batches."""
    path = os.path.join(LOCAL_SHARDS_DIR, shard_name)
    if not os.path.exists(path):
        drive_path = os.path.join(DRIVE_SHARDS_DIR, shard_name)
        tmp = path + ".tmp"
        shutil.copy2(drive_path, tmp)
        os.replace(tmp, path)

    table = pq.read_table(path, columns=["input_ids", "out_start", "seq_len"])
    ids_col = table["input_ids"].to_pylist()
    out_col = table["out_start"].to_pylist()
    len_col = table["seq_len"].to_pylist()
    n_rows = len(ids_col)

    rng = random.Random(seed)
    indices = list(range(n_rows))
    rng.shuffle(indices)

    micro_batches: list[list[tuple[list[int], int]]] = []
    for start in range(0, n_rows, mega_batch_rows):
        chunk_idx = indices[start : start + mega_batch_rows]
        chunk_idx.sort(key=lambda i: len_col[i])
        for b_start in range(0, len(chunk_idx), micro_bs):
            b_idx = chunk_idx[b_start : b_start + micro_bs]
            micro_batches.append([(ids_col[i], int(out_col[i])) for i in b_idx])

    rng.shuffle(micro_batches)
    return micro_batches, n_rows


def collate_batch(
    batch: list[tuple[list[int], int]], pad_id: int, device: torch.device
) -> tuple[torch.Tensor, torch.Tensor, torch.Tensor, int]:
    max_seq = max(len(x[0]) for x in batch)
    pad_to = ((max_seq + 7) // 8) * 8
    bs = len(batch)

    input_ids = torch.full((bs, pad_to), pad_id, dtype=torch.long)
    attention_mask = torch.zeros((bs, pad_to), dtype=torch.long)
    labels = torch.full((bs, pad_to), -100, dtype=torch.long)

    non_pad_tokens = 0
    for i, (seq, out_start) in enumerate(batch):
        L = len(seq)
        non_pad_tokens += L
        t = torch.tensor(seq, dtype=torch.long)
        input_ids[i, :L] = t
        attention_mask[i, :L] = 1
        labels[i, out_start:L] = t[out_start:L]

    return (
        input_ids.to(device, non_blocking=True),
        attention_mask.to(device, non_blocking=True),
        labels.to(device, non_blocking=True),
        non_pad_tokens,
    )


def compute_masked_loss(
    model,
    input_ids: torch.Tensor,
    attn_mask: torch.Tensor,
    labels: torch.Tensor,
    reduction: str = "mean",
) -> torch.Tensor:
    """Compute causal LM cross-entropy solely on shift_labels != -100 tokens."""
    hidden = model.model(input_ids=input_ids, attention_mask=attn_mask).last_hidden_state
    shift_hidden = hidden[:, :-1, :]
    shift_labels = labels[:, 1:]
    valid = shift_labels != -100
    v_targets = shift_labels[valid]
    if v_targets.numel() == 0:
        return hidden.sum() * 0.0
    logits = model.lm_head(shift_hidden[valid])
    return F.cross_entropy(logits.float(), v_targets, reduction=reduction)


def backward_microbatch(
    model,
    input_ids: torch.Tensor,
    attn_mask: torch.Tensor,
    labels: torch.Tensor,
    grad_accum: int,
    max_chunk_tokens: int = 4096,
) -> float:
    """Run forward/backward on a micro-batch, splitting along batch dim if bs*L > max_chunk_tokens."""
    bs, seq_len = input_ids.shape
    chunk_bs = max(1, max_chunk_tokens // max(1, seq_len))
    if chunk_bs >= bs:
        with torch.amp.autocast("cuda", dtype=torch.bfloat16):
            loss = compute_masked_loss(model, input_ids, attn_mask, labels, reduction="mean")
            scaled = loss / grad_accum
        scaled.backward()
        return float(loss.item())

    total_valid = max(1, int((labels[:, 1:] != -100).sum().item()))
    loss_sum = 0.0
    for start in range(0, bs, chunk_bs):
        end = min(bs, start + chunk_bs)
        with torch.amp.autocast("cuda", dtype=torch.bfloat16):
            c_sum = compute_masked_loss(
                model, input_ids[start:end], attn_mask[start:end], labels[start:end], reduction="sum"
            )
            scaled = c_sum / (total_valid * grad_accum)
        scaled.backward()
        loss_sum += float(c_sum.item())
    return loss_sum / total_valid


def prepare_eval_samples(
    tokenizer, meta: dict[str, Any], limit: int, max_len: int
) -> list[dict[str, Any]]:
    load_pinyin_dicts()
    syl_set, _, _ = get_pinyin_vocab()
    ctx_id = meta["special_token_ids"]["ctx"]
    py_id = meta["special_token_ids"]["py"]
    out_id = meta["special_token_ids"]["out"]
    eos_id = meta["special_token_ids"]["eos"]
    py_tok_to_id = meta["py_token_to_id"]

    samples = []
    if not os.path.exists(EVAL_SET_PATH):
        return samples

    with open(EVAL_SET_PATH, "r", encoding="utf-8") as f:
        rows = [json.loads(line) for line in f if line.strip()]

    # Deterministic stratified selection across sources
    rng = random.Random(12345)
    rng.shuffle(rows)
    rows = rows[:limit]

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
) -> dict[str, float]:
    if not eval_samples:
        return {"val_loss": 0.0, "val_top1": 0.0}

    model.eval()
    total_loss = 0.0
    total_tokens = 0
    bs = 32
    for i in range(0, len(eval_samples), bs):
        chunk = eval_samples[i : i + bs]
        batch = [(s["full_ids"], s["out_start"]) for s in chunk]
        input_ids, attn_mask, labels, _ = collate_batch(batch, pad_id, device)
        with torch.amp.autocast("cuda", dtype=torch.bfloat16):
            val_loss_t = compute_masked_loss(
                model, input_ids, attn_mask, labels, reduction="mean"
            )
        valid = int((labels[:, 1:] != -100).sum().item())
        total_loss += val_loss_t.item() * max(1, valid)
        total_tokens += valid

    # Fast greedy exact-match Top-1 on first 160 samples using left-padded batch
    gen_subset = eval_samples[:160]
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

    # Prune older step_* checkpoints beyond keep_last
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
        shutil.copy2(LOCAL_LOG_PATH, os.path.join(DRIVE_LOG_DIR, "train.log"))


def log_metrics(entry: dict[str, Any]) -> None:
    os.makedirs(DRIVE_LOG_DIR, exist_ok=True)
    p = os.path.join(DRIVE_LOG_DIR, "metrics.jsonl")
    with open(p, "a", encoding="utf-8") as f:
        f.write(json.dumps(entry, ensure_ascii=False) + "\n")
    sync_logs_to_drive()


def main() -> None:
    args = parse_args()
    torch.manual_seed(args.seed)
    torch.backends.cuda.matmul.allow_tf32 = True
    torch.backends.cudnn.allow_tf32 = True

    device = torch.device("cuda")
    meta = load_meta()
    orig_vocab_len = int(meta["orig_vocab_len"])
    eos_id = int(meta["special_token_ids"]["eos"])

    os.makedirs(LOCAL_CKPT_DIR, exist_ok=True)
    os.makedirs(DRIVE_CKPT_DIR, exist_ok=True)
    os.makedirs(DRIVE_LOG_DIR, exist_ok=True)

    resume_dir = None if args.smoke_test else find_latest_checkpoint(args.resume_from_checkpoint)
    model_src = resume_dir if resume_dir else (
        INIT_MODEL_DIR if os.path.isdir(INIT_MODEL_DIR) else DRIVE_INIT_DIR
    )
    print(f"[INIT] Loading model & tokenizer from: {model_src}", flush=True)

    tokenizer = AutoTokenizer.from_pretrained(model_src)
    pad_id = tokenizer.pad_token_id if tokenizer.pad_token_id is not None else eos_id
    model = AutoModelForCausalLM.from_pretrained(
        model_src,
        dtype=torch.bfloat16,
        attn_implementation="sdpa",
    ).to(device)
    model.config.use_cache = False
    if args.grad_ckpt:
        model.gradient_checkpointing_enable()

    state: dict[str, Any] = {
        "phase": 1,
        "phase1_step": 0,
        "phase2_step": 0,
        "global_step": 0,
        "consumed_shards": [],
        "current_shard": None,
        "current_batch_idx": 0,
        "best_val_loss": 1e9,
        "seen_tokens": 0,
        "phase1_shard_idx": 0,
        "phase1_batch_idx": 0,
    }
    resumed_opt_path = None
    if resume_dir:
        with open(os.path.join(resume_dir, "trainer_state.json"), "r", encoding="utf-8") as f:
            state.update(json.load(f))
        saved_mbs = int(state.get("micro_bs", 32))
        if saved_mbs != args.micro_bs:
            if int(state.get("current_batch_idx", 0)) > 0:
                old_b = int(state["current_batch_idx"])
                state["current_batch_idx"] = (old_b * saved_mbs) // args.micro_bs
                print(
                    f"[RESUME] Scaled current_batch_idx {old_b} -> {state['current_batch_idx']} "
                    f"(micro_bs {saved_mbs} -> {args.micro_bs})",
                    flush=True,
                )
            if int(state.get("phase1_batch_idx", 0)) > 0 and state.get("phase", 1) == 1:
                old_p1_b = int(state["phase1_batch_idx"])
                state["phase1_batch_idx"] = (old_p1_b * saved_mbs) // args.micro_bs
        resumed_opt_path = os.path.join(resume_dir, "optimizer.pt")
        print(f"[RESUME] Restored state at global_step={state['global_step']}, phase={state['phase']}", flush=True)
    state["micro_bs"] = args.micro_bs

    eval_samples = prepare_eval_samples(tokenizer, meta, args.val_samples, args.max_len)
    print(f"[INIT] Loaded {len(eval_samples)} validation samples.", flush=True)

    eff_bs = args.micro_bs * args.grad_accum
    p1_target_steps = 50 if args.smoke_test else args.phase1_steps

    # Graceful SIGTERM handler to save latest state on exit request
    stop_requested = False

    def handle_sig(signum, frame):
        nonlocal stop_requested
        print(f"[SIGNAL] Received signal {signum}; will checkpoint after current step.", flush=True)
        stop_requested = True

    signal.signal(signal.SIGTERM, handle_sig)

    # ---------------- PHASE 1: New-Token Alignment Warmup ----------------
    if state["phase"] == 1 and state["phase1_step"] < p1_target_steps:
        print(
            f"[PHASE 1] Starting new-token alignment warmup for {p1_target_steps} steps "
            f"(only rows >= {orig_vocab_len} of embed_tokens train).",
            flush=True,
        )
        for name, param in model.named_parameters():
            param.requires_grad = False
        emb_weight = model.get_input_embeddings().weight
        emb_weight.requires_grad = True

        def zero_old_grad(grad: torch.Tensor) -> torch.Tensor:
            g = grad.clone()
            g[:orig_vocab_len].zero_()
            return g

        hook_handle = emb_weight.register_hook(zero_old_grad)
        optimizer = torch.optim.AdamW([emb_weight], lr=args.phase1_lr, fused=True)
        if resumed_opt_path and os.path.exists(resumed_opt_path):
            optimizer.load_state_dict(torch.load(resumed_opt_path, map_location=device))
            resumed_opt_path = None

        model.train()
        running_loss = 0.0
        running_tokens = 0
        t_window = time.time()
        accum_count = 0
        micro_loss_sum = 0.0
        micro_tokens = 0
        optimizer.zero_grad(set_to_none=True)

        p1_shards = list_ready_shards()
        while not p1_shards:
            print("[PHASE 1] Waiting for initial shards...", flush=True)
            time.sleep(5)
            p1_shards = list_ready_shards()

        shard_cursor = int(state.get("phase1_shard_idx", 0))
        batch_cursor = int(state.get("phase1_batch_idx", 0))

        while state["phase1_step"] < p1_target_steps and not stop_requested:
            p1_shards = list_ready_shards()
            shard_name = p1_shards[shard_cursor % len(p1_shards)]
            batches, _ = load_shard_batches(
                shard_name, args.micro_bs, seed=args.seed + 100 + shard_cursor
            )
            for b_idx in range(batch_cursor, len(batches)):
                input_ids, attn_mask, labels, n_tok = collate_batch(
                    batches[b_idx], pad_id, device
                )
                micro_loss = backward_microbatch(
                    model, input_ids, attn_mask, labels, args.grad_accum
                )
                micro_loss_sum += micro_loss
                micro_tokens += n_tok
                accum_count += 1

                if accum_count >= args.grad_accum:
                    lr = cosine_lr(
                        state["phase1_step"],
                        min(100, p1_target_steps // 4),
                        p1_target_steps,
                        args.phase1_lr,
                        args.phase1_lr * 0.2,
                    )
                    for pg in optimizer.param_groups:
                        pg["lr"] = lr
                    torch.nn.utils.clip_grad_norm_([emb_weight], 1.0)
                    optimizer.step()
                    optimizer.zero_grad(set_to_none=True)

                    step_loss = micro_loss_sum / accum_count
                    assert not math.isnan(step_loss) and not math.isinf(step_loss), f"Invalid Phase 1 loss: {step_loss}"
                    running_loss += step_loss
                    running_tokens += micro_tokens
                    state["seen_tokens"] += micro_tokens
                    state["phase1_step"] += 1
                    state["global_step"] += 1
                    state["phase1_shard_idx"] = shard_cursor
                    state["phase1_batch_idx"] = b_idx + 1
                    accum_count = 0
                    micro_loss_sum = 0.0
                    micro_tokens = 0

                    if (
                        state["phase1_step"] % args.log_every == 0
                        or state["phase1_step"] == p1_target_steps
                        or (args.smoke_test and state["phase1_step"] % 10 == 0)
                    ):
                        dt = max(1e-3, time.time() - t_window)
                        tps = running_tokens / dt
                        avg_l = running_loss / max(1, (args.log_every if not args.smoke_test else 10))
                        if state["phase1_step"] % args.log_every != 0 and not args.smoke_test:
                            avg_l = step_loss
                        msg = (
                            f"[P1 step {state['phase1_step']}/{p1_target_steps} | "
                            f"global {state['global_step']}] loss={step_loss:.4f} "
                            f"lr={lr:.2e} tok/s={tps:.0f}"
                        )
                        print(msg, flush=True)
                        running_loss = 0.0
                        running_tokens = 0
                        t_window = time.time()

                    if (not args.smoke_test) and (state["global_step"] % args.save_every == 0):
                        val = run_validation(model, tokenizer, eval_samples, pad_id, eos_id, device)
                        is_best = val["val_loss"] < state["best_val_loss"]
                        if is_best:
                            state["best_val_loss"] = val["val_loss"]
                        ckpt_dir = save_checkpoint(model, tokenizer, optimizer, state, is_best)
                        rec = {
                            "ts": time.time(),
                            "phase": 1,
                            "global_step": state["global_step"],
                            "train_loss": step_loss,
                            "lr": lr,
                            **val,
                            "ckpt": ckpt_dir,
                        }
                        log_metrics(rec)
                        print(f"[VAL P1 step {state['global_step']}] {val} -> saved {ckpt_dir}", flush=True)

                    if state["phase1_step"] >= p1_target_steps or stop_requested:
                        break
            shard_cursor += 1
            batch_cursor = 0

        hook_handle.remove()
        del optimizer
        torch.cuda.empty_cache()

        if stop_requested:
            return

        # Transition cleanly to Phase 2
        state["phase"] = 2
        if not args.smoke_test:
            val = run_validation(model, tokenizer, eval_samples, pad_id, eos_id, device)
            is_best = val["val_loss"] < state["best_val_loss"]
            if is_best:
                state["best_val_loss"] = val["val_loss"]
            ckpt_dir = save_checkpoint(
                model,
                tokenizer,
                torch.optim.AdamW(model.parameters(), lr=args.phase2_max_lr, fused=True),
                state,
                is_best,
            )
            log_metrics(
                {
                    "ts": time.time(),
                    "phase": 1,
                    "event": "phase1_complete",
                    "global_step": state["global_step"],
                    **val,
                    "ckpt": ckpt_dir,
                }
            )
            print(f"[PHASE 1 DONE] Validation: {val}", flush=True)

    # ---------------- PHASE 2: Full Fine-Tuning (1 Full Epoch) ----------------
    print("[PHASE 2] Starting full fine-tuning across all shards...", flush=True)
    for param in model.parameters():
        param.requires_grad = True

    optimizer = torch.optim.AdamW(
        model.parameters(),
        lr=args.phase2_max_lr,
        betas=(0.9, 0.95),
        weight_decay=0.01,
        fused=True,
    )
    if resumed_opt_path and os.path.exists(resumed_opt_path):
        optimizer.load_state_dict(torch.load(resumed_opt_path, map_location=device))
        resumed_opt_path = None
        print("[PHASE 2] Restored optimizer state.", flush=True)

    model.train()
    running_loss = 0.0
    running_tokens = 0
    running_steps = 0
    t_window = time.time()
    accum_count = 0
    micro_loss_sum = 0.0
    micro_tokens = 0
    optimizer.zero_grad(set_to_none=True)

    p2_smoke_target = state["phase2_step"] + 50
    consumed = set(state.get("consumed_shards", []))
    wait_start = None

    while not stop_requested:
        if args.smoke_test and state["phase2_step"] >= p2_smoke_target:
            break

        ready = list_ready_shards()
        manifest = read_manifest()

        # Pick resume shard first if mid-shard, else next unconsumed shard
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
                    print("[PHASE 2] Manifest present and all shards consumed!", flush=True)
                    break
            if wait_start is None:
                wait_start = time.time()
                print("[PHASE 2] Waiting for next preprocessed shard...", flush=True)
            if time.time() - wait_start > 1800:
                raise TimeoutError("Timed out waiting >30 min for next shard.")
            time.sleep(10)
            continue

        wait_start = None
        batches, n_rows = load_shard_batches(
            next_shard, args.micro_bs, seed=args.seed + 1000 + len(consumed)
        )
        start_b = int(state.get("current_batch_idx", 0))
        print(
            f"[PHASE 2] Processing {next_shard} ({n_rows} rows, {len(batches)} micro-batches, start_b={start_b})",
            flush=True,
        )

        for b_idx in range(start_b, len(batches)):
            input_ids, attn_mask, labels, n_tok = collate_batch(
                batches[b_idx], pad_id, device
            )
            micro_loss = backward_microbatch(
                model, input_ids, attn_mask, labels, args.grad_accum
            )
            micro_loss_sum += micro_loss
            micro_tokens += n_tok
            accum_count += 1

            if accum_count >= args.grad_accum:
                manifest_now = read_manifest()
                est_samples = (
                    int(manifest_now["total_samples"])
                    if manifest_now and "total_samples" in manifest_now
                    else args.est_phase2_samples
                )
                total_p2_steps = (
                    p2_smoke_target
                    if args.smoke_test
                    else max(state["phase2_step"] + 50, est_samples // eff_bs)
                )
                warmup_p2 = 10 if args.smoke_test else max(200, int(0.03 * total_p2_steps))
                lr = cosine_lr(
                    state["phase2_step"],
                    warmup_p2,
                    total_p2_steps,
                    args.phase2_max_lr,
                    args.phase2_min_lr,
                )
                for pg in optimizer.param_groups:
                    pg["lr"] = lr
                torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
                optimizer.step()
                optimizer.zero_grad(set_to_none=True)

                step_loss = micro_loss_sum / accum_count
                assert not math.isnan(step_loss) and not math.isinf(step_loss), f"Invalid Phase 2 loss: {step_loss}"
                running_loss += step_loss
                running_tokens += micro_tokens
                running_steps += 1
                state["seen_tokens"] += micro_tokens
                state["phase2_step"] += 1
                state["global_step"] += 1
                state["current_batch_idx"] = b_idx + 1
                accum_count = 0
                micro_loss_sum = 0.0
                micro_tokens = 0

                if (
                    state["phase2_step"] % args.log_every == 0
                    or (args.smoke_test and state["phase2_step"] % 10 == 0)
                ):
                    dt = max(1e-3, time.time() - t_window)
                    tps = running_tokens / dt
                    avg_l = running_loss / max(1, running_steps)
                    pct = 100.0 * state["phase2_step"] / max(1, total_p2_steps)
                    rem_steps = max(0, total_p2_steps - state["phase2_step"])
                    sps = running_steps / dt
                    eta_h = (rem_steps / max(1e-4, sps)) / 3600.0
                    vram_gb = torch.cuda.max_memory_allocated() / (1024**3)
                    print(
                        f"[P2 step {state['phase2_step']}/{total_p2_steps} ({pct:.1f}%) | "
                        f"global {state['global_step']}] loss={avg_l:.4f} lr={lr:.2e} "
                        f"tok/s={tps:.0f} vram={vram_gb:.1f}GB eta={eta_h:.2f}h",
                        flush=True,
                    )
                    running_loss = 0.0
                    running_tokens = 0
                    running_steps = 0
                    t_window = time.time()

                if (not args.smoke_test) and (state["global_step"] % args.save_every == 0):
                    val = run_validation(
                        model, tokenizer, eval_samples, pad_id, eos_id, device
                    )
                    is_best = val["val_loss"] < state["best_val_loss"]
                    if is_best:
                        state["best_val_loss"] = val["val_loss"]
                    ckpt_dir = save_checkpoint(model, tokenizer, optimizer, state, is_best)
                    rec = {
                        "ts": time.time(),
                        "phase": 2,
                        "phase2_step": state["phase2_step"],
                        "global_step": state["global_step"],
                        "train_loss": step_loss,
                        "lr": lr,
                        "seen_tokens": state["seen_tokens"],
                        **val,
                        "ckpt": ckpt_dir,
                    }
                    log_metrics(rec)
                    print(
                        f"[VAL P2 global {state['global_step']}] {val} -> saved {ckpt_dir}",
                        flush=True,
                    )

                if args.smoke_test and state["phase2_step"] >= p2_smoke_target:
                    break
                if stop_requested:
                    break

        if args.smoke_test and state["phase2_step"] >= p2_smoke_target:
            break

        if not stop_requested:
            consumed.add(next_shard)
            state["consumed_shards"] = sorted(consumed)
            state["current_shard"] = None
            state["current_batch_idx"] = 0

    # Final validation & checkpoint
    val = run_validation(model, tokenizer, eval_samples, pad_id, eos_id, device)
    is_best = val["val_loss"] < state["best_val_loss"]
    if is_best:
        state["best_val_loss"] = val["val_loss"]

    if args.smoke_test:
        ckpt_dir = save_checkpoint(model, tokenizer, optimizer, state, is_best=True)
        # Verify checkpoint reload works cleanly
        reloaded = AutoModelForCausalLM.from_pretrained(ckpt_dir, dtype=torch.bfloat16)
        del reloaded
        shutil.rmtree(ckpt_dir, ignore_errors=True)
        shutil.rmtree(os.path.join(LOCAL_CKPT_DIR, f"step_{state['global_step']:06d}"), ignore_errors=True)
        shutil.rmtree(os.path.join(LOCAL_CKPT_DIR, "best_model"), ignore_errors=True)
        shutil.rmtree(os.path.join(DRIVE_CKPT_DIR, "best_model"), ignore_errors=True)
        vram_gb = torch.cuda.max_memory_allocated() / (1024**3)
        print(
            f"[SMOKE TEST PASSED] global_step={state['global_step']}, peak_vram={vram_gb:.2f}GB, val={val}",
            flush=True,
        )
        return

    ckpt_dir = save_checkpoint(model, tokenizer, optimizer, state, is_best=is_best)
    log_metrics(
        {
            "ts": time.time(),
            "phase": 2,
            "event": "training_complete" if not stop_requested else "sigterm_checkpoint",
            "global_step": state["global_step"],
            "seen_tokens": state["seen_tokens"],
            **val,
            "ckpt": ckpt_dir,
        }
    )
    if not stop_requested:
        # Copy final weights to /content/drive/MyDrive/pinyin_llm/final_model
        final_dir = "/content/drive/MyDrive/pinyin_llm/final_model"
        best_drive = os.path.join(DRIVE_CKPT_DIR, "best_model")
        # Save final checkpoint weights (also keep best_model separate in checkpoints/)
        tmp_final = final_dir + ".tmp"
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
        if os.path.exists(final_dir):
            shutil.rmtree(final_dir)
        os.replace(tmp_final, final_dir)
        print(
            f"[TRAINING COMPLETE] final_model saved to {final_dir}, best_model at {best_drive}, final val={val}",
            flush=True,
        )
    sync_logs_to_drive()


if __name__ == "__main__":
    main()
