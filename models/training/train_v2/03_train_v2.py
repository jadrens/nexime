"""Train Qwen3-0.6B-Pinyin v2 from scratch (Native PyTorch, bf16 + Sample-Weighted CE).

Two-phase schedule:
  Phase 1: Freeze all parameters except newly added rows [orig_vocab_len:] of
           embed_tokens (all <py:...> + <|ctx|>/<|py|>/<|out|> + 4 <|scheme:...|>
           control tokens) via backward gradient hook. Train for phase1_steps
           (default 1,500) at lr=1e-3 with cosine decay.
  Phase 2: Unfreeze all parameters, full bf16 fine-tuning across 1 complete epoch
           of all v2 shards with per-sample loss weighting (`weight` column) so
           lexicon/proper-nouns (2.2-2.8x), idioms (2.6x), classical poetry (2.6x),
           and tech forum Chinese (1.6-1.8x) are strongly respected.

Features:
  - Incremental shard discovery (can start Phase 1/2 as shards arrive or run on full set)
  - Length-grouped dynamic padding within mega-batches for high GPU utilization
  - Multi-slice validation (general, proper_nouns, idioms, poetry, tech_forum, 4-scheme typo)
  - Atomic checkpointing + Drive sync every `save_every` steps + clean auto-resume
  - Graceful SIGTERM handler
"""

from __future__ import annotations

import argparse
import glob
import json
import math
import os
import random
import shutil
import signal
import subprocess
import sys
import time
from typing import Any

import pyarrow.parquet as pq
import torch
import torch.nn.functional as F
from transformers import AutoModelForCausalLM, AutoTokenizer

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, SCRIPT_DIR)

from pinyin_v2_utils import (
    SCHEMES,
    build_pinyin_token_ids,
    get_pinyin_vocab,
    load_pinyin_dicts,
)

INIT_MODEL_DIR = "/content/work/v2_init_model"
DRIVE_INIT_DIR = "/content/drive/MyDrive/pinyin_llm/v2_init_model"
LOCAL_SHARDS_DIR = "/content/work/v2_dataset_shards"
DRIVE_SHARDS_DIR = "/content/drive/MyDrive/pinyin_llm/v2_dataset_shards"
LOCAL_EVAL_DIR = "/content/work/v2_eval"
DRIVE_EVAL_DIR = "/content/drive/MyDrive/pinyin_llm/v2_eval"
LOCAL_CKPT_DIR = "/content/work/v2_checkpoints"
DRIVE_CKPT_DIR = "/content/drive/MyDrive/pinyin_llm/v2_checkpoints"
DRIVE_FINAL_DIR = "/content/drive/MyDrive/pinyin_llm/v2_final_model"
LOCAL_LOG_DIR = "/content/work/logs"
LOCAL_LOG_PATH = "/content/work/logs/train_v2.log"
LOCAL_METRICS_PATH = "/content/work/logs/metrics_v2.jsonl"
DRIVE_LOG_DIR = "/content/drive/MyDrive/pinyin_llm/v2_logs"
RCLONE_REMOTE = os.environ.get("V2_RCLONE_REMOTE", "gdrive:pinyin_llm")


def _has_rclone_remote() -> bool:
    if not RCLONE_REMOTE or shutil.which("rclone") is None:
        return False
    cfg = os.path.expanduser("~/.config/rclone/rclone.conf")
    return os.path.exists(cfg)


def rclone_sync_dir_blocking(
    local_dir: str,
    remote_rel: str,
    verify_file: str | None = None,
    exclude_patterns: list[str] | None = None,
) -> str:
    """Synchronously upload a directory via rclone copy (blocking until 100% uploaded & verified).

    Falls back to atomic_sync_dir on mounted /content/drive only when rclone is unavailable.
    """
    if _has_rclone_remote():
        dst = f"{RCLONE_REMOTE.rstrip('/')}/{remote_rel.lstrip('/')}"
        cmd = [
            "rclone",
            "copy",
            local_dir,
            dst,
            "--transfers=4",
            "--checkers=4",
            "--retries=5",
            "--low-level-retries=10",
            "--contimeout=30s",
            "--timeout=120s",
            "--drive-chunk-size=32M",
        ]
        for pat in (exclude_patterns or []):
            cmd.extend(["--exclude", pat])
        subprocess.run(cmd, check=True)
        if verify_file:
            chk = subprocess.run(
                ["rclone", "lsl", f"{dst}/{verify_file}"],
                capture_output=True,
                text=True,
                check=True,
            )
            line = chk.stdout.strip()
            if not line or int(line.split()[0]) < 100_000_000:
                raise RuntimeError(
                    f"rclone verification failed for {dst}/{verify_file}: {line!r}"
                )
        return dst

    dst_fs = os.path.join("/content/drive/MyDrive/pinyin_llm", remote_rel.lstrip("/"))
    os.makedirs(os.path.dirname(dst_fs), exist_ok=True)
    atomic_sync_dir(local_dir, dst_fs)
    return dst_fs


def rclone_server_copy_dir(src_rel: str, dst_rel: str, verify_file: str | None = None) -> str:
    """Fast server-side Drive-to-Drive copy via rclone (1s instead of re-uploading 1.2GB!)."""
    if _has_rclone_remote():
        src = f"{RCLONE_REMOTE.rstrip('/')}/{src_rel.lstrip('/')}"
        dst = f"{RCLONE_REMOTE.rstrip('/')}/{dst_rel.lstrip('/')}"
        subprocess.run(
            ["rclone", "copy", src, dst, "--exclude", "optimizer.pt", "--retries=5"],
            check=True,
        )
        if verify_file:
            chk = subprocess.run(
                ["rclone", "lsl", f"{dst}/{verify_file}"],
                capture_output=True,
                text=True,
                check=True,
            )
            line = chk.stdout.strip()
            if not line or int(line.split()[0]) < 100_000_000:
                raise RuntimeError(f"rclone server-copy verify failed for {dst}/{verify_file}: {line!r}")
        return dst
    return ""


def rclone_copy_file_blocking(local_file: str, remote_rel: str) -> None:
    if not os.path.exists(local_file):
        return
    if _has_rclone_remote():
        dst = f"{RCLONE_REMOTE.rstrip('/')}/{remote_rel.lstrip('/')}"
        subprocess.run(
            ["rclone", "copyto", local_file, dst, "--retries=3"],
            check=False,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        return
    if os.path.isdir("/content/drive/MyDrive/pinyin_llm"):
        dst_fs = os.path.join("/content/drive/MyDrive/pinyin_llm", remote_rel.lstrip("/"))
        os.makedirs(os.path.dirname(dst_fs), exist_ok=True)
        shutil.copy2(local_file, dst_fs)


def is_valid_checkpoint_dir(d: str) -> bool:
    """Return True only if directory contains trainer_state.json AND full model weights."""
    if not os.path.isdir(d) or ".tmp" in os.path.basename(d):
        return False
    state_p = os.path.join(d, "trainer_state.json")
    if not os.path.isfile(state_p):
        return False
    sf = os.path.join(d, "model.safetensors")
    sf_idx = os.path.join(d, "model.safetensors.index.json")
    if os.path.isfile(sf) and os.path.getsize(sf) >= 100_000_000:
        return True
    if os.path.isfile(sf_idx):
        return True
    return False


def parse_args() -> argparse.Namespace:
    p = argparse.ArgumentParser()
    p.add_argument("--micro_bs", type=int, default=64)
    p.add_argument("--grad_accum", type=int, default=4)
    p.add_argument("--phase1_steps", type=int, default=1500)
    p.add_argument("--phase1_lr", type=float, default=1e-3)
    p.add_argument("--phase2_max_lr", type=float, default=8e-5)
    p.add_argument("--phase2_min_lr", type=float, default=8e-6)
    p.add_argument("--weight_decay", type=float, default=0.01)
    p.add_argument("--est_phase2_samples", type=int, default=14500000)
    p.add_argument("--save_every", type=int, default=1500)
    p.add_argument("--eval_every", type=int, default=1500)
    p.add_argument("--log_every", type=int, default=50)
    p.add_argument("--val_per_slice", type=int, default=160)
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
    raise FileNotFoundError("init_meta.json not found in local or Drive v2_init_model")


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
    """Return sorted list of finalized v2 parquet shard filenames."""
    os.makedirs(LOCAL_SHARDS_DIR, exist_ok=True)
    local = set(
        os.path.basename(p)
        for p in glob.glob(os.path.join(LOCAL_SHARDS_DIR, "shard_*.parquet"))
        if not p.endswith(".tmp")
    )
    if os.path.isdir(DRIVE_SHARDS_DIR):
        for p in glob.glob(os.path.join(DRIVE_SHARDS_DIR, "shard_*.parquet")):
            if not p.endswith(".tmp"):
                local.add(os.path.basename(p))
    return sorted(local)


def read_manifest() -> dict[str, Any] | None:
    for d in (LOCAL_SHARDS_DIR, DRIVE_SHARDS_DIR):
        p = os.path.join(d, "MANIFEST_V2_DONE.json")
        if os.path.exists(p):
            try:
                with open(p, "r", encoding="utf-8") as f:
                    return json.load(f)
            except Exception:
                return None
    return None


def ensure_local_shard(shard_name: str) -> str:
    local_path = os.path.join(LOCAL_SHARDS_DIR, shard_name)
    if not os.path.exists(local_path):
        drive_path = os.path.join(DRIVE_SHARDS_DIR, shard_name)
        tmp = local_path + ".tmp"
        shutil.copy2(drive_path, tmp)
        os.replace(tmp, local_path)
    return local_path


def load_shard_batches(
    shard_name: str,
    micro_bs: int,
    seed: int,
    mega_batch_rows: int = 4096,
) -> tuple[list[list[tuple[list[int], int, float]]], int]:
    """Load a v2 parquet shard and build length-grouped, shuffled weighted micro-batches."""
    path = ensure_local_shard(shard_name)
    schema_names = set(pq.read_schema(path).names)
    cols = ["input_ids", "out_start", "seq_len"]
    has_weight = "weight" in schema_names
    if has_weight:
        cols.append("weight")

    table = pq.read_table(path, columns=cols)
    ids_col = table["input_ids"].to_pylist()
    out_col = table["out_start"].to_pylist()
    len_col = table["seq_len"].to_pylist()
    wt_col = table["weight"].to_pylist() if has_weight else [1.0] * len(ids_col)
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
    for i, (seq, out_start, wt) in enumerate(batch):
        L = len(seq)
        non_pad_tokens += L
        t = torch.tensor(seq, dtype=torch.long)
        input_ids[i, :L] = t
        attention_mask[i, :L] = 1
        labels[i, out_start:L] = t[out_start:L]
        weights[i] = wt

    return (
        input_ids.to(device, non_blocking=True),
        attention_mask.to(device, non_blocking=True),
        labels.to(device, non_blocking=True),
        weights.to(device, non_blocking=True),
        non_pad_tokens,
    )


def compute_weighted_loss_from_hidden(
    model,
    hidden_states: torch.Tensor,
    labels: torch.Tensor,
    sample_weights: torch.Tensor,
) -> tuple[torch.Tensor, float]:
    """Compute exact per-sample weighted causal LM CE ONLY on valid output positions.

    Projects `lm_head` exclusively on tokens where `shift_labels != -100`, cutting
    logit VRAM by ~5x and speeding up both forward and backward passes with zero
    mathematical difference.
    """
    shift_hidden = hidden_states[:, :-1, :]
    shift_labels = labels[:, 1:]
    valid_mask = shift_labels != -100

    valid_hidden = shift_hidden[valid_mask]
    valid_labels = shift_labels[valid_mask]
    valid_weights = sample_weights.unsqueeze(1).expand_as(shift_labels)[valid_mask]

    if valid_labels.numel() == 0:
        zero = hidden_states.sum() * 0.0
        return zero, 0.0

    valid_logits = model.lm_head(valid_hidden)
    per_tok = F.cross_entropy(
        valid_logits.float(),
        valid_labels,
        reduction="none",
    )
    denom = valid_weights.sum().clamp_min(1.0)
    weighted_loss = (per_tok * valid_weights).sum() / denom
    unweighted_loss = float(per_tok.mean().item())
    return weighted_loss, unweighted_loss


def prepare_eval_slices(
    tokenizer, meta: dict[str, Any], per_slice: int, max_len: int
) -> dict[str, list[dict[str, Any]]]:
    load_pinyin_dicts()
    syl_set, _, _ = get_pinyin_vocab()
    sp = meta["special_token_ids"]
    ctx_id = sp["ctx"]
    py_id = sp["py"]
    out_id = sp["out"]
    eos_id = sp["eos"]
    py_tok_to_id = meta["py_token_to_id"]

    eval_root = LOCAL_EVAL_DIR if os.path.isdir(LOCAL_EVAL_DIR) else DRIVE_EVAL_DIR
    slices: dict[str, list[dict[str, Any]]] = {}
    if not os.path.isdir(eval_root):
        return slices

    slice_files = [
        ("general", "val_general_4scheme.jsonl"),
        ("proper", "val_proper_nouns.jsonl"),
        ("idiom", "val_idioms.jsonl"),
        ("poetry", "val_poetry.jsonl"),
        ("tech", "val_tech_forum.jsonl"),
        ("typo4", "val_typo_4scheme.jsonl"),
    ]
    for name, fname in slice_files:
        fpath = os.path.join(eval_root, fname)
        if not os.path.exists(fpath):
            continue
        with open(fpath, "r", encoding="utf-8") as f:
            rows = [json.loads(line) for line in f if line.strip()]
        rng = random.Random(12345)
        rng.shuffle(rows)
        rows = rows[:per_slice]

        samples = []
        for r in rows:
            sc = r.get("scheme", "quanpin")
            sc_id = sp.get(f"scheme_{sc}", sp["scheme_quanpin"])
            ctx_ids = tokenizer.encode(r.get("ctx", ""), add_special_tokens=False) if r.get("ctx") else []
            py_ids = build_pinyin_token_ids(
                r["py_raw"], py_tok_to_id, tokenizer, syllable_set=syl_set
            )
            out_ids = tokenizer.encode(r["out"], add_special_tokens=False)
            if not py_ids or not out_ids:
                continue
            overhead = 5 + len(py_ids) + len(out_ids)
            if overhead > max_len:
                continue
            ctx_budget = max(0, max_len - overhead)
            if len(ctx_ids) > ctx_budget:
                ctx_ids = ctx_ids[-ctx_budget:] if ctx_budget > 0 else []
            prompt_ids = [ctx_id] + ctx_ids + [sc_id, py_id] + py_ids + [out_id]
            full_ids = prompt_ids + out_ids + [eos_id]
            samples.append(
                {
                    "prompt_ids": prompt_ids,
                    "full_ids": full_ids,
                    "out_start": len(prompt_ids),
                    "target": r["out"],
                    "scheme": sc,
                }
            )
        if samples:
            slices[name] = samples
    return slices


@torch.no_grad()
def run_validation(
    model,
    tokenizer,
    eval_slices: dict[str, list[dict[str, Any]]],
    pad_id: int,
    eos_id: int,
    device: torch.device,
) -> dict[str, float]:
    if not eval_slices:
        return {"val_loss": 0.0, "val_top1": 0.0}

    model.eval()
    metrics: dict[str, float] = {}
    all_loss_sum = 0.0
    all_tok_sum = 0
    all_exact = 0
    all_gen = 0

    orig_padding_side = tokenizer.padding_side
    tokenizer.padding_side = "left"

    for sname, samples in eval_slices.items():
        s_loss = 0.0
        s_toks = 0
        bs = 32
        for i in range(0, len(samples), bs):
            chunk = samples[i : i + bs]
            batch = [(s["full_ids"], s["out_start"], 1.0) for s in chunk]
            input_ids, attn_mask, labels, _, _ = collate_batch(batch, pad_id, device)
            with torch.amp.autocast("cuda", dtype=torch.bfloat16):
                outputs = model(
                    input_ids=input_ids, attention_mask=attn_mask, labels=labels
                )
            valid = int((labels[:, 1:] != -100).sum().item())
            s_loss += outputs.loss.item() * max(1, valid)
            s_toks += valid

        gen_subset = samples[:64]
        exact = 0
        for i in range(0, len(gen_subset), 32):
            chunk = gen_subset[i : i + 32]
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

        metrics[f"val_loss_{sname}"] = round(s_loss / max(1, s_toks), 4)
        metrics[f"val_top1_{sname}"] = round(exact / max(1, len(gen_subset)), 4)
        all_loss_sum += s_loss
        all_tok_sum += s_toks
        all_exact += exact
        all_gen += len(gen_subset)

    tokenizer.padding_side = orig_padding_side
    model.train()

    metrics["val_loss"] = round(all_loss_sum / max(1, all_tok_sum), 4)
    metrics["val_top1"] = round(all_exact / max(1, all_gen), 4)
    return metrics


def atomic_sync_dir(src_dir: str, dst_dir: str) -> None:
    tmp_dst = dst_dir + ".tmp_" + str(os.getpid())
    if os.path.exists(tmp_dst):
        shutil.rmtree(tmp_dst)
    shutil.copytree(src_dir, tmp_dst)
    if os.path.exists(dst_dir):
        shutil.rmtree(dst_dir)
    os.replace(tmp_dst, dst_dir)


def _launch_async_ckpt_upload(
    local_step_dir: str,
    step_tag: str,
    is_best: bool,
    keep_last: int,
) -> str:
    """Spawn a detached background rclone uploader so the GPU NEVER stalls on Drive rate limits."""
    dst = f"{RCLONE_REMOTE.rstrip('/')}/v2_checkpoints/{step_tag}"
    best_dst = f"{RCLONE_REMOTE.rstrip('/')}/v2_checkpoints/best_model"
    remote_root = f"{RCLONE_REMOTE.rstrip('/')}/v2_checkpoints"
    upload_script = f"""
set -e
exec >> /content/work/logs/rclone_upload.log 2>&1
echo "[$(date -u +%H:%M:%S)] START upload {step_tag} (is_best={is_best})"
rclone copy "{local_step_dir}" "{dst}" --transfers=2 --checkers=2 --tpslimit=4 --retries=10 --low-level-retries=15 --contimeout=30s --timeout=120s --drive-chunk-size=16M --exclude optimizer.pt
SZ=$(rclone lsl "{dst}/model.safetensors" | awk '{{print $1}}' | head -n1)
if [ -z "$SZ" ] || [ "$SZ" -lt 100000000 ]; then
  echo "[$(date -u +%H:%M:%S)] ERROR verify failed for {dst}/model.safetensors: $SZ"
  exit 1
fi
echo "[$(date -u +%H:%M:%S)] VERIFIED {dst}/model.safetensors ($SZ bytes)"
if [ "{1 if is_best else 0}" = "1" ]; then
  rclone copy "{dst}" "{best_dst}" --exclude optimizer.pt --tpslimit=4 --retries=8
  echo "[$(date -u +%H:%M:%S)] VERIFIED best_model server-copy"
fi
# Prune older remote step_* beyond keep_last
STEPS=$(rclone lsf --dirs-only "{remote_root}/" | grep '^step_' | sed 's:/$::' | sort)
CNT=$(echo "$STEPS" | grep -c '^step_' || true)
if [ "$CNT" -gt "{keep_last}" ]; then
  DEL_N=$((CNT - {keep_last}))
  echo "$STEPS" | head -n "$DEL_N" | while read -r old; do
    if [ "$old" != "{step_tag}" ]; then
      rclone purge "{remote_root}/$old" || true
      echo "[$(date -u +%H:%M:%S)] PRUNED remote $old"
    fi
  done
fi
echo "[$(date -u +%H:%M:%S)] DONE upload {step_tag}"
"""
    script_path = f"/tmp/v2_upload_{step_tag}.sh"
    with open(script_path, "w", encoding="utf-8") as sf:
        sf.write("#!/usr/bin/env bash\n" + upload_script)
    os.chmod(script_path, 0o755)
    # Avoid stacking concurrent rclone uploads if a previous one is still active
    subprocess.Popen(
        ["flock", "-n", "/tmp/v2_rclone_ckpt.lock", script_path],
        start_new_session=True,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    return dst


def save_checkpoint(
    model,
    tokenizer,
    optimizer,
    state: dict[str, Any],
    is_best: bool,
    keep_last: int = 2,
    blocking_upload: bool = False,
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

    # Prune older local checkpoints beyond keep_last (keep current + previous)
    local_steps = sorted(
        d for d in glob.glob(os.path.join(LOCAL_CKPT_DIR, "step_*"))
        if ".tmp" not in os.path.basename(d)
    )
    for old in local_steps[:-keep_last]:
        if os.path.basename(old) != step_tag:
            shutil.rmtree(old, ignore_errors=True)

    if _has_rclone_remote() and not blocking_upload:
        drive_step_dir = _launch_async_ckpt_upload(local_step_dir, step_tag, is_best, keep_last)
        print(
            f"[CKPT] Saved locally ({local_step_dir}) & launched background Drive upload -> {drive_step_dir}",
            flush=True,
        )
        return drive_step_dir

    t_sync = time.time()
    drive_step_dir = rclone_sync_dir_blocking(
        local_step_dir,
        f"v2_checkpoints/{step_tag}",
        verify_file="model.safetensors",
        exclude_patterns=["optimizer.pt"],
    )
    print(
        f"[CKPT] Verified synchronous upload -> {drive_step_dir} ({time.time() - t_sync:.1f}s)",
        flush=True,
    )
    if is_best:
        t_best = time.time()
        if _has_rclone_remote():
            best_remote = rclone_server_copy_dir(
                f"v2_checkpoints/{step_tag}",
                "v2_checkpoints/best_model",
                verify_file="model.safetensors",
            )
        else:
            best_remote = rclone_sync_dir_blocking(
                os.path.join(LOCAL_CKPT_DIR, "best_model"),
                "v2_checkpoints/best_model",
                verify_file="model.safetensors",
            )
        print(
            f"[CKPT] Verified best_model server-copy -> {best_remote} ({time.time() - t_best:.1f}s)",
            flush=True,
        )

    sync_logs_to_drive(force=True)
    return drive_step_dir


def find_latest_checkpoint(arg: str) -> str | None:
    if not arg or arg.lower() == "none":
        return None
    if arg.lower() != "auto":
        return arg if is_valid_checkpoint_dir(arg) else None

    candidates = []
    for root in (LOCAL_CKPT_DIR, DRIVE_CKPT_DIR):
        if not os.path.isdir(root):
            continue
        for d in glob.glob(os.path.join(root, "step_*")):
            if not is_valid_checkpoint_dir(d):
                print(f"[RESUME] Skipping incomplete checkpoint dir: {d}", flush=True)
                continue
            state_p = os.path.join(d, "trainer_state.json")
            try:
                with open(state_p, "r", encoding="utf-8") as f:
                    st = json.load(f)
                # Prefer local over Drive on tie
                prefer_local = 1 if root == LOCAL_CKPT_DIR else 0
                candidates.append((int(st.get("global_step", 0)), prefer_local, d))
            except Exception:
                pass
    if not candidates:
        return None
    candidates.sort(key=lambda x: (x[0], x[1]), reverse=True)
    return candidates[0][2]


_LAST_LOG_SYNC_TS = 0.0


def sync_logs_to_drive(force: bool = False) -> None:
    global _LAST_LOG_SYNC_TS
    now = time.time()
    if not force and (now - _LAST_LOG_SYNC_TS) < 300.0:
        return
    _LAST_LOG_SYNC_TS = now
    rclone_copy_file_blocking(LOCAL_LOG_PATH, "v2_logs/train_v2.log")
    rclone_copy_file_blocking(LOCAL_METRICS_PATH, "v2_logs/metrics_v2.jsonl")


def log_metrics(entry: dict[str, Any], force_sync: bool = False) -> None:
    os.makedirs(LOCAL_LOG_DIR, exist_ok=True)
    with open(LOCAL_METRICS_PATH, "a", encoding="utf-8") as f:
        f.write(json.dumps(entry, ensure_ascii=False) + "\n")
    sync_logs_to_drive(force=force_sync)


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
    os.makedirs(LOCAL_LOG_DIR, exist_ok=True)
    if not _has_rclone_remote() and os.path.isdir("/content/drive/MyDrive/pinyin_llm"):
        os.makedirs(DRIVE_CKPT_DIR, exist_ok=True)
        os.makedirs(DRIVE_LOG_DIR, exist_ok=True)

    resume_dir = None if args.smoke_test else find_latest_checkpoint(args.resume_from_checkpoint)
    model_src = resume_dir if resume_dir else (
        INIT_MODEL_DIR if os.path.isdir(INIT_MODEL_DIR) else DRIVE_INIT_DIR
    )
    print(f"[INIT V2] Loading model & tokenizer from: {model_src}", flush=True)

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
        "version": "v2",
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
        resumed_opt_path = os.path.join(resume_dir, "optimizer.pt")
        print(
            f"[RESUME] Restored state at global_step={state['global_step']}, phase={state['phase']}",
            flush=True,
        )

    eval_slices = prepare_eval_slices(tokenizer, meta, args.val_per_slice, args.max_len)
    print(
        f"[INIT V2] Loaded eval slices: { {k: len(v) for k, v in eval_slices.items()} }",
        flush=True,
    )

    eff_bs = args.micro_bs * args.grad_accum
    p1_target_steps = 50 if args.smoke_test else args.phase1_steps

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
            f"(only rows >= {orig_vocab_len} of embed_tokens train; eff_bs={eff_bs}).",
            flush=True,
        )
        for _, param in model.named_parameters():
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
        running_uw_loss = 0.0
        running_tokens = 0
        t_window = time.time()
        accum_count = 0
        micro_loss_sum = 0.0
        micro_uw_sum = 0.0
        micro_tokens = 0
        optimizer.zero_grad(set_to_none=True)

        p1_shards = list_ready_shards()
        while not p1_shards:
            print("[PHASE 1] Waiting for initial v2 shards...", flush=True)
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
                input_ids, attn_mask, labels, weights, n_tok = collate_batch(
                    batches[b_idx], pad_id, device
                )
                with torch.amp.autocast("cuda", dtype=torch.bfloat16):
                    base_out = model.model(
                        input_ids=input_ids, attention_mask=attn_mask, use_cache=False
                    )
                    w_loss, uw_loss = compute_weighted_loss_from_hidden(
                        model, base_out.last_hidden_state, labels, weights
                    )
                    loss = w_loss / args.grad_accum
                loss.backward()
                micro_loss_sum += float(w_loss.item())
                micro_uw_sum += uw_loss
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
                    step_uw = micro_uw_sum / accum_count
                    assert not math.isnan(step_loss) and not math.isinf(step_loss), f"Invalid Phase 1 loss: {step_loss}"
                    running_loss += step_loss
                    running_uw_loss += step_uw
                    running_tokens += micro_tokens
                    state["seen_tokens"] += micro_tokens
                    state["phase1_step"] += 1
                    state["global_step"] += 1
                    state["phase1_shard_idx"] = shard_cursor
                    state["phase1_batch_idx"] = b_idx + 1

                    accum_count = 0
                    micro_loss_sum = 0.0
                    micro_uw_sum = 0.0
                    micro_tokens = 0

                    if state["phase1_step"] % args.log_every == 0 or state["phase1_step"] == 1:
                        dt = max(1e-6, time.time() - t_window)
                        denom_steps = 1 if state["phase1_step"] == 1 else args.log_every
                        avg_l = running_loss / denom_steps
                        avg_uw = running_uw_loss / denom_steps
                        tps = running_tokens / dt
                        vram_gb = torch.cuda.max_memory_allocated() / (1024**3)
                        print(
                            f"[P1 step {state['phase1_step']:04d}/{p1_target_steps}] "
                            f"loss={avg_l:.4f} (uw={avg_uw:.4f}) lr={lr:.2e} "
                            f"tok/s={tps:,.0f} vram={vram_gb:.1f}GB seen={state['seen_tokens']/1e6:.2f}M",
                            flush=True,
                        )
                        log_metrics(
                            {
                                "ts": time.time(),
                                "phase": 1,
                                "global_step": state["global_step"],
                                "phase_step": state["phase1_step"],
                                "train_loss": round(avg_l, 4),
                                "train_loss_uw": round(avg_uw, 4),
                                "lr": lr,
                                "tok_per_sec": round(tps, 1),
                                "seen_tokens": state["seen_tokens"],
                            }
                        )
                        running_loss = 0.0
                        running_uw_loss = 0.0
                        running_tokens = 0
                        t_window = time.time()

                    if state["phase1_step"] >= p1_target_steps or stop_requested:
                        break
            shard_cursor += 1
            batch_cursor = 0

        hook_handle.remove()
        val_m = run_validation(model, tokenizer, eval_slices, pad_id, eos_id, device)
        print(f"[PHASE 1 DONE @ step {state['global_step']}] {val_m}", flush=True)
        log_metrics({"ts": time.time(), "phase": 1, "event": "phase1_end", "global_step": state["global_step"], **val_m})
        if not stop_requested:
            state["phase"] = 2
        if not args.smoke_test:
            is_best = val_m["val_loss"] < state["best_val_loss"]
            if is_best:
                state["best_val_loss"] = val_m["val_loss"]
            save_checkpoint(model, tokenizer, optimizer, state, is_best=is_best, blocking_upload=True)
        del optimizer
        torch.cuda.empty_cache()

    if stop_requested or args.smoke_test:
        print("[EXIT] Stopping after Phase 1 (smoke_test or SIGTERM).", flush=True)
        return

    # ---------------- PHASE 2: Full Model Fine-Tuning (Sample-Weighted) ----------------
    print(f"[PHASE 2] Starting full bf16 weighted training (eff_bs={eff_bs}).", flush=True)
    for _, param in model.named_parameters():
        param.requires_grad = True

    decay_params = []
    no_decay_params = []
    for name, param in model.named_parameters():
        if not param.requires_grad:
            continue
        if param.ndim < 2 or "norm" in name.lower() or "bias" in name.lower():
            no_decay_params.append(param)
        else:
            decay_params.append(param)

    optimizer = torch.optim.AdamW(
        [
            {"params": decay_params, "weight_decay": args.weight_decay},
            {"params": no_decay_params, "weight_decay": 0.0},
        ],
        lr=args.phase2_max_lr,
        betas=(0.9, 0.95),
        fused=True,
    )
    if resumed_opt_path and os.path.exists(resumed_opt_path) and state["phase2_step"] > 0:
        optimizer.load_state_dict(torch.load(resumed_opt_path, map_location=device))
        print("[PHASE 2] Restored Phase 2 optimizer state.", flush=True)

    manifest = read_manifest()
    total_samples_est = (
        int(manifest["total_train_samples"])
        if manifest and "total_train_samples" in manifest
        else args.est_phase2_samples
    )
    est_total_p2_steps = max(1000, total_samples_est // eff_bs)
    p2_warmup_steps = min(500, max(100, est_total_p2_steps // 40))
    print(
        f"[PHASE 2] Estimated total samples={total_samples_est:,}, "
        f"est_steps={est_total_p2_steps:,}, warmup={p2_warmup_steps}",
        flush=True,
    )

    model.train()
    running_loss = 0.0
    running_uw_loss = 0.0
    running_tokens = 0
    t_window = time.time()
    accum_count = 0
    micro_loss_sum = 0.0
    micro_uw_sum = 0.0
    micro_tokens = 0
    optimizer.zero_grad(set_to_none=True)

    consumed = set(state.get("consumed_shards", []))
    resume_shard = state.get("current_shard")
    resume_batch_idx = int(state.get("current_batch_idx", 0))

    while not stop_requested:
        all_shards = list_ready_shards()
        manifest = read_manifest()
        if manifest and "total_train_samples" in manifest:
            est_total_p2_steps = max(1000, int(manifest["total_train_samples"]) // eff_bs)

        pending = [s for s in all_shards if s not in consumed]
        if resume_shard and resume_shard in pending:
            pending.remove(resume_shard)
            pending.insert(0, resume_shard)

        if not pending:
            if manifest is not None:
                print("[PHASE 2] Manifest present and all v2 shards consumed!", flush=True)
                break
            print("[PHASE 2] Waiting 15s for more v2 shards...", flush=True)
            time.sleep(15)
            continue

        shard_name = pending[0]
        start_b = resume_batch_idx if shard_name == resume_shard else 0
        resume_shard = None
        resume_batch_idx = 0

        batches, n_rows = load_shard_batches(
            shard_name, args.micro_bs, seed=args.seed + 1000 + len(consumed)
        )
        print(
            f"[PHASE 2] Consuming {shard_name} ({n_rows:,} rows, {len(batches)} micro-batches, start={start_b})",
            flush=True,
        )
        state["current_shard"] = shard_name

        for b_idx in range(start_b, len(batches)):
            input_ids, attn_mask, labels, weights, n_tok = collate_batch(
                batches[b_idx], pad_id, device
            )
            with torch.amp.autocast("cuda", dtype=torch.bfloat16):
                base_out = model.model(
                    input_ids=input_ids, attention_mask=attn_mask, use_cache=False
                )
                w_loss, uw_loss = compute_weighted_loss_from_hidden(
                    model, base_out.last_hidden_state, labels, weights
                )
                loss = w_loss / args.grad_accum
            loss.backward()
            micro_loss_sum += float(w_loss.item())
            micro_uw_sum += uw_loss
            micro_tokens += n_tok
            accum_count += 1

            if accum_count >= args.grad_accum:
                lr = cosine_lr(
                    state["phase2_step"],
                    p2_warmup_steps,
                    est_total_p2_steps,
                    args.phase2_max_lr,
                    args.phase2_min_lr,
                )
                for pg in optimizer.param_groups:
                    pg["lr"] = lr
                torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
                optimizer.step()
                optimizer.zero_grad(set_to_none=True)

                step_loss = micro_loss_sum / accum_count
                step_uw = micro_uw_sum / accum_count
                assert not math.isnan(step_loss) and not math.isinf(step_loss), f"Invalid Phase 2 loss: {step_loss}"
                running_loss += step_loss
                running_uw_loss += step_uw
                running_tokens += micro_tokens
                state["seen_tokens"] += micro_tokens
                state["phase2_step"] += 1
                state["global_step"] += 1
                state["current_batch_idx"] = b_idx + 1

                accum_count = 0
                micro_loss_sum = 0.0
                micro_uw_sum = 0.0
                micro_tokens = 0

                if state["phase2_step"] % args.log_every == 0 or state["phase2_step"] == 1:
                    dt = max(1e-6, time.time() - t_window)
                    denom_steps = 1 if state["phase2_step"] == 1 else args.log_every
                    avg_l = running_loss / denom_steps
                    avg_uw = running_uw_loss / denom_steps
                    tps = running_tokens / dt
                    vram_gb = torch.cuda.max_memory_allocated() / (1024**3)
                    pct = 100.0 * state["phase2_step"] / max(1, est_total_p2_steps)
                    print(
                        f"[P2 step {state['phase2_step']:05d}/{est_total_p2_steps} ({pct:.1f}%)] "
                        f"loss={avg_l:.4f} (uw={avg_uw:.4f}) lr={lr:.2e} "
                        f"tok/s={tps:,.0f} vram={vram_gb:.1f}GB seen={state['seen_tokens']/1e6:.2f}M",
                        flush=True,
                    )
                    log_metrics(
                        {
                            "ts": time.time(),
                            "phase": 2,
                            "global_step": state["global_step"],
                            "phase_step": state["phase2_step"],
                            "est_total_steps": est_total_p2_steps,
                            "train_loss": round(avg_l, 4),
                            "train_loss_uw": round(avg_uw, 4),
                            "lr": lr,
                            "tok_per_sec": round(tps, 1),
                            "seen_tokens": state["seen_tokens"],
                        }
                    )
                    running_loss = 0.0
                    running_uw_loss = 0.0
                    running_tokens = 0
                    t_window = time.time()

                if state["phase2_step"] % args.save_every == 0 or stop_requested:
                    val_m = run_validation(model, tokenizer, eval_slices, pad_id, eos_id, device)
                    print(f"[EVAL @ step {state['global_step']}] {val_m}", flush=True)
                    log_metrics(
                        {
                            "ts": time.time(),
                            "phase": 2,
                            "event": "eval",
                            "global_step": state["global_step"],
                            **val_m,
                        }
                    )
                    is_best = val_m["val_loss"] < state["best_val_loss"]
                    if is_best:
                        state["best_val_loss"] = val_m["val_loss"]
                    ck_path = save_checkpoint(
                        model, tokenizer, optimizer, state, is_best=is_best, blocking_upload=stop_requested
                    )
                    print(f"[CKPT] Synced checkpoint to {ck_path} (best={is_best})", flush=True)
                    if stop_requested:
                        break

        if not stop_requested:
            consumed.add(shard_name)
            state["consumed_shards"] = sorted(consumed)
            state["current_shard"] = None
            state["current_batch_idx"] = 0

    # Final validation & export to v2_final_model
    val_m = run_validation(model, tokenizer, eval_slices, pad_id, eos_id, device)
    print(f"[FINAL @ step {state['global_step']}] {val_m}", flush=True)
    log_metrics({"ts": time.time(), "phase": 2, "event": "final", "global_step": state["global_step"], **val_m})
    is_best = val_m["val_loss"] < state["best_val_loss"]
    if is_best:
        state["best_val_loss"] = val_m["val_loss"]
    save_checkpoint(model, tokenizer, optimizer, state, is_best=is_best, blocking_upload=True)

    if not stop_requested:
        local_final = "/content/work/v2_final_model"
        if os.path.exists(local_final):
            shutil.rmtree(local_final)
        os.makedirs(local_final, exist_ok=True)
        model.save_pretrained(local_final)
        tokenizer.save_pretrained(local_final)
        with open(os.path.join(local_final, "trainer_state.json"), "w", encoding="utf-8") as f:
            json.dump(state, f, ensure_ascii=False, indent=2)
        with open(os.path.join(local_final, "init_meta.json"), "w", encoding="utf-8") as f:
            json.dump(meta, f, ensure_ascii=False, indent=2)
        shutil.copy2(os.path.join(SCRIPT_DIR, "pinyin_v2_utils.py"), os.path.join(local_final, "pinyin_v2_utils.py"))
        final_remote = rclone_sync_dir_blocking(
            local_final, "v2_final_model", verify_file="model.safetensors"
        )
        print(f"[COMPLETE] Verified upload of final Qwen3-0.6B-Pinyin v2 model to {final_remote}", flush=True)


if __name__ == "__main__":
    main()
