#!/usr/bin/env python3
"""Train NexIME Qwen3-0.6B-Pinyin v4 (5% Typo-Rate Research Suite with Per-Source Loss Telemetry).

Upgrades over v3:
  1. Per-source CE loss tracking (`source_losses` in `metrics.jsonl`) so we measure exactly which
     corpora converge fastest and fit the model best.
  2. Zero-stall NVMe-first checkpointing (never blocks GPU on Drive rate-limits; optional async
     `timeout 240 rclone copy` via `flock -n`).
  3. Unified evaluation across both `v3_eval` slices (apples-to-apples) and all 8 new `v4_eval`
     diagnostic domain slices.
"""

from __future__ import annotations

import argparse
from collections import defaultdict
import glob
import json
import math
import os
import queue
import random
import shutil
import signal
import subprocess
import sys
import threading
import time
from typing import Any

import pyarrow.parquet as pq
import torch
import torch.nn.functional as F
from transformers import AutoModelForCausalLM, AutoTokenizer

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
V3_DIR = os.path.abspath(os.path.join(SCRIPT_DIR, "..", "train_v3"))
for p in (SCRIPT_DIR, V3_DIR):
    if p not in sys.path:
        sys.path.insert(0, p)

from pinyin_v3_utils import (
    build_pinyin_token_ids,
    get_pinyin_vocab,
    load_pinyin_dicts,
)


def parse_args() -> argparse.Namespace:
    p = argparse.ArgumentParser()
    p.add_argument("--variant_id", required=True, help="e.g. M1_4scheme_5pct, M1_chiboard_5pct")
    p.add_argument("--track", choices=["4scheme", "chiboard"], required=True)
    p.add_argument("--init_model_dir", default="/content/work/v3_init_model")
    p.add_argument("--shards_dir", default="/content/work/m1_shards")
    p.add_argument("--eval_dir", default="/content/work/M1_eval")
    p.add_argument("--ckpt_dir", default="/content/work/m1_checkpoints")
    p.add_argument("--final_dir", default="/content/work/m1_final_model")
    p.add_argument("--log_dir", default="/content/work/logs")
    p.add_argument("--rclone_root", default="")
    p.add_argument("--micro_bs", type=int, default=64)
    p.add_argument("--grad_accum", type=int, default=4)
    p.add_argument("--max_tokens_per_batch", type=int, default=-1, help="-1: auto by VRAM (14336 A100 / 6144 L4), 0: fixed micro_bs")
    p.add_argument("--target_eff_bs", type=int, default=512, help="Effective sample batch size (0 uses micro_bs * grad_accum)")
    p.add_argument("--phase1_steps", type=int, default=1200)
    p.add_argument("--phase1_lr", type=float, default=1e-3)
    p.add_argument("--phase2_max_lr", type=float, default=1.2e-4)
    p.add_argument("--phase2_min_lr", type=float, default=1.2e-5)
    p.add_argument("--weight_decay", type=float, default=0.01)
    p.add_argument("--est_phase2_samples", type=int, default=10_000_000)
    p.add_argument("--save_every", type=int, default=3000)
    p.add_argument("--log_every", type=int, default=100)
    p.add_argument("--val_per_slice", type=int, default=120)
    p.add_argument("--max_len", type=int, default=320)
    p.add_argument("--seed", type=int, default=20261209)
    p.add_argument("--resume", default="auto")
    return p.parse_args()


def has_rclone(rclone_root: str) -> bool:
    return bool(
        rclone_root
        and shutil.which("rclone")
        and os.path.exists(os.path.expanduser("~/.config/rclone/rclone.conf"))
    )


def launch_async_ckpt_upload(
    local_step_dir: str,
    step_tag: str,
    variant_id: str,
    rclone_root: str,
    log_dir: str,
    keep_last: int = 2,
) -> None:
    remote_base = f"{rclone_root.rstrip('/')}/M1_checkpoints/{variant_id}"
    dst = f"{remote_base}/{step_tag}"
    script = f"""#!/usr/bin/env bash
set -e
exec >> "{log_dir}/rclone_upload_{variant_id}.log" 2>&1
echo "[$(date -u +%H:%M:%S)] START {variant_id} {step_tag}"
timeout 900 rclone copy "{local_step_dir}" "{dst}" --transfers=2 --checkers=2 --retries=6 --low-level-retries=10 --drive-chunk-size=64M --exclude optimizer.pt
SZ=$(timeout 120 rclone lsl "{dst}/model.safetensors" | awk '{{print $1}}' | head -n1 || echo 0)
if [ -n "$SZ" ] && [ "$SZ" -ge 100000000 ]; then
  STEPS=$(timeout 120 rclone lsf --dirs-only "{remote_base}/" | grep '^step_' | sed 's:/$::' | sort || true)
  CNT=$(echo "$STEPS" | grep -c '^step_' || true)
  if [ "$CNT" -gt "{keep_last}" ]; then
    DEL_N=$((CNT - {keep_last}))
    echo "$STEPS" | head -n "$DEL_N" | while read -r old; do
      if [ "$old" != "{step_tag}" ]; then
        timeout 120 rclone purge "{remote_base}/$old" || true
      fi
    done
  fi
  echo "[$(date -u +%H:%M:%S)] DONE {variant_id} {step_tag} ($SZ bytes)"
fi
"""
    sp = f"/tmp/v4_up_{variant_id}_{step_tag}.sh"
    with open(sp, "w", encoding="utf-8") as f:
        f.write(script)
    os.chmod(sp, 0o755)
    subprocess.Popen(
        ["flock", "-n", f"/tmp/v4_rclone_{variant_id}.lock", sp],
        start_new_session=True,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )


def cosine_lr(step: int, warmup_steps: int, total_steps: int, max_lr: float, min_lr: float) -> float:
    if total_steps <= 1:
        return max_lr
    if step < warmup_steps:
        return max_lr * max(1, step + 1) / max(1, warmup_steps)
    progress = min(1.0, max(0.0, (step - warmup_steps) / max(1, total_steps - warmup_steps)))
    return min_lr + 0.5 * (max_lr - min_lr) * (1.0 + math.cos(math.pi * progress))


def is_valid_ckpt(d: str) -> bool:
    if not os.path.isdir(d) or ".tmp" in os.path.basename(d):
        return False
    sf = os.path.join(d, "model.safetensors")
    st = os.path.join(d, "trainer_state.json")
    return os.path.isfile(st) and os.path.isfile(sf) and os.path.getsize(sf) >= 100_000_000


def find_resume_ckpt(ckpt_dir: str, variant_id: str, rclone_root: str) -> str | None:
    os.makedirs(ckpt_dir, exist_ok=True)
    local_cands = []
    for d in glob.glob(os.path.join(ckpt_dir, "step_*")):
        if is_valid_ckpt(d):
            with open(os.path.join(d, "trainer_state.json"), "r", encoding="utf-8") as f:
                local_cands.append((int(json.load(f).get("global_step", 0)), d))
    if local_cands:
        local_cands.sort(reverse=True)
        return local_cands[0][1]

    if not has_rclone(rclone_root):
        return None
    remote_base = f"{rclone_root.rstrip('/')}/M1_checkpoints/{variant_id}"
    res = None
    for attempt in range(3):
        res = subprocess.run(
            ["timeout", "120", "rclone", "lsf", "--dirs-only", "--retries=5", "--low-level-retries=10", f"{remote_base}/"],
            capture_output=True,
            text=True,
        )
        if res.returncode == 0:
            break
        time.sleep(5)
    steps = sorted(s.strip("/") for s in res.stdout.splitlines() if s.startswith("step_")) if res and res.returncode == 0 else []
    print(f"[RESUME] Drive lsf {remote_base}: rc={res.returncode if res else -1} steps={steps}", flush=True)
    if not steps:
        return None
    for cand in reversed(steps):
        dst_local = os.path.join(ckpt_dir, cand)
        subprocess.run(
            [
                "timeout",
                "600",
                "rclone",
                "copy",
                f"{remote_base}/{cand}",
                dst_local,
                "--transfers=4",
                "--retries=5",
                "--low-level-retries=10",
                "--drive-chunk-size=64M",
            ],
            check=False,
        )
        ok = is_valid_ckpt(dst_local)
        print(f"[RESUME] Candidate {cand} valid={ok}", flush=True)
        if ok:
            return dst_local
        shutil.rmtree(dst_local, ignore_errors=True)
    return None


BUCKET_LENS = (48, 80, 128, 192, 320)


def bucket_bs(bucket_l: int, max_tokens_per_batch: int) -> int:
    max_b = 512 if max_tokens_per_batch >= 16384 else 256
    return max(4, min(max_b, (max_tokens_per_batch // bucket_l) // 4 * 4))


def load_shard_batches(
    shard_path: str,
    micro_bs: int,
    seed: int,
    mega_batch_rows: int = 8192,
    max_tokens_per_batch: int = 0,
) -> tuple[list[Any], int]:
    table = pq.read_table(shard_path, columns=["input_ids", "out_start", "seq_len", "weight", "source"])
    ids_col = table["input_ids"].to_pylist()
    out_col = table["out_start"].to_pylist()
    len_col = table["seq_len"].to_pylist()
    wt_col = table["weight"].to_pylist()
    src_col = table["source"].to_pylist()
    n_rows = len(ids_col)

    rng = random.Random(seed)
    micro_batches: list[Any] = []

    if max_tokens_per_batch > 0:
        buckets: dict[int, list[int]] = {b: [] for b in BUCKET_LENS}
        for i in range(n_rows):
            L = int(len_col[i])
            placed = False
            for b in BUCKET_LENS:
                if L <= b:
                    buckets[b].append(i)
                    placed = True
                    break
            if not placed:
                buckets[BUCKET_LENS[-1]].append(i)

        for b in BUCKET_LENS:
            idxs = buckets[b]
            if not idxs:
                continue
            rng.shuffle(idxs)
            fbs = bucket_bs(b, max_tokens_per_batch)
            for s in range(0, len(idxs), fbs):
                chunk = idxs[s : s + fbs]
                micro_batches.append(
                    (b, fbs, [(ids_col[k], int(out_col[k]), float(wt_col[k]), str(src_col[k])) for k in chunk])
                )
    else:
        indices = list(range(n_rows))
        rng.shuffle(indices)
        for start in range(0, n_rows, mega_batch_rows):
            chunk_idx = indices[start : start + mega_batch_rows]
            chunk_idx.sort(key=lambda i: len_col[i])
            for b_start in range(0, len(chunk_idx), micro_bs):
                b_idx = chunk_idx[b_start : b_start + micro_bs]
                micro_batches.append([(ids_col[i], int(out_col[i]), float(wt_col[i]), str(src_col[i])) for i in b_idx])

    rng.shuffle(micro_batches)
    return micro_batches, n_rows


def collate_train_batch_cpu(
    batch: Any, pad_id: int, pin_mem: bool
) -> tuple[torch.Tensor, torch.Tensor | None, torch.Tensor, torch.Tensor, list[str], int, int]:
    if isinstance(batch, tuple):
        bucket_l, fixed_b, rows_list = batch
        real_bs = len(rows_list)
        input_ids = torch.full((fixed_b, bucket_l), pad_id, dtype=torch.long)
        labels = torch.full((fixed_b, bucket_l), -100, dtype=torch.long)
        weights = torch.zeros((fixed_b,), dtype=torch.float32)
        sources: list[str] = []
        non_pad_tokens = 0
        for i, (seq, out_start, wt, src) in enumerate(rows_list):
            L = min(len(seq), bucket_l)
            non_pad_tokens += L
            t = torch.tensor(seq[:L], dtype=torch.long)
            input_ids[i, :L] = t
            if out_start < L:
                labels[i, out_start:L] = t[out_start:L]
            weights[i] = wt
            sources.append(src)
        if pin_mem:
            input_ids = input_ids.pin_memory()
            labels = labels.pin_memory()
            weights = weights.pin_memory()
        return input_ids, None, labels, weights, sources, non_pad_tokens, real_bs

    # Legacy variable-length list fallback (passes explicit 2D attention_mask)
    max_seq = max(len(x[0]) for x in batch)
    pad_to = ((max_seq + 7) // 8) * 8
    bs = len(batch)
    input_ids = torch.full((bs, pad_to), pad_id, dtype=torch.long)
    attention_mask = torch.zeros((bs, pad_to), dtype=torch.long)
    labels = torch.full((bs, pad_to), -100, dtype=torch.long)
    weights = torch.ones((bs,), dtype=torch.float32)
    sources = []
    non_pad_tokens = 0
    for i, (seq, out_start, wt, src) in enumerate(batch):
        L = len(seq)
        non_pad_tokens += L
        t = torch.tensor(seq, dtype=torch.long)
        input_ids[i, :L] = t
        attention_mask[i, :L] = 1
        labels[i, out_start:L] = t[out_start:L]
        weights[i] = wt
        sources.append(src)
    if pin_mem:
        input_ids = input_ids.pin_memory()
        attention_mask = attention_mask.pin_memory()
        labels = labels.pin_memory()
        weights = weights.pin_memory()
    return input_ids, attention_mask, labels, weights, sources, non_pad_tokens, bs


def iter_prefetched_batches(batches: list[Any], start_idx: int, pad_id: int, pin_mem: bool):
    q: queue.Queue[Any] = queue.Queue(maxsize=3)
    stop_ev = threading.Event()
    sentinel = object()

    def worker() -> None:
        try:
            for b_idx in range(start_idx, len(batches)):
                if stop_ev.is_set():
                    break
                item = (b_idx, collate_train_batch_cpu(batches[b_idx], pad_id, pin_mem))
                while not stop_ev.is_set():
                    try:
                        q.put(item, timeout=0.5)
                        break
                    except queue.Full:
                        continue
        finally:
            q.put(sentinel)

    t = threading.Thread(target=worker, daemon=True)
    t.start()
    try:
        while True:
            item = q.get()
            if item is sentinel:
                break
            yield item
    finally:
        stop_ev.set()
        t.join(timeout=2.0)


def collate_batch(
    batch: list[tuple[list[int], int, float, str]], pad_id: int, device: torch.device
) -> tuple[torch.Tensor, torch.Tensor, torch.Tensor, torch.Tensor, list[str], int]:
    max_seq = max(len(x[0]) for x in batch)
    pad_to = ((max_seq + 7) // 8) * 8
    bs = len(batch)

    input_ids = torch.full((bs, pad_to), pad_id, dtype=torch.long)
    attention_mask = torch.zeros((bs, pad_to), dtype=torch.long)
    labels = torch.full((bs, pad_to), -100, dtype=torch.long)
    weights = torch.ones((bs,), dtype=torch.float32)
    sources: list[str] = []

    non_pad_tokens = 0
    for i, (seq, out_start, wt, src) in enumerate(batch):
        L = len(seq)
        non_pad_tokens += L
        t = torch.tensor(seq, dtype=torch.long)
        input_ids[i, :L] = t
        attention_mask[i, :L] = 1
        labels[i, out_start:L] = t[out_start:L]
        weights[i] = wt
        sources.append(src)

    return (
        input_ids.to(device, non_blocking=True),
        attention_mask.to(device, non_blocking=True),
        labels.to(device, non_blocking=True),
        weights.to(device, non_blocking=True),
        sources,
        non_pad_tokens,
    )


def compute_weighted_loss_with_per_sample(
    model,
    hidden_states: torch.Tensor,
    labels: torch.Tensor,
    sample_weights: torch.Tensor,
    need_per_sample: bool = False,
    use_bf16: bool = True,
) -> tuple[torch.Tensor, torch.Tensor | None, list[float] | None]:
    shift_hidden = hidden_states[:, :-1, :]
    shift_labels = labels[:, 1:]
    valid_mask = shift_labels != -100

    valid_hidden = shift_hidden[valid_mask]
    valid_labels = shift_labels[valid_mask]
    valid_weights = sample_weights.unsqueeze(1).expand_as(shift_labels)[valid_mask]

    if valid_labels.numel() == 0:
        z = hidden_states.sum() * 0.0
        return z, (z.detach() if need_per_sample else None), ([0.0] * labels.size(0) if need_per_sample else None)

    valid_logits = model.lm_head(valid_hidden)
    ce_in = valid_logits if use_bf16 else valid_logits.float()
    per_tok = F.cross_entropy(ce_in, valid_labels, reduction="none")
    denom = valid_weights.sum().clamp_min(1.0)
    weighted_loss = (per_tok * valid_weights).sum() / denom

    if not need_per_sample:
        return weighted_loss, None, None

    # Compute per-sample unweighted CE loss only when telemetry is requested
    with torch.no_grad():
        uw_tensor = per_tok.detach().mean()
        tok_counts = valid_mask.sum(dim=1).cpu().tolist()
        per_tok_list = per_tok.detach().float().cpu().tolist()
        per_sample_losses: list[float] = []
        offset = 0
        for cnt in tok_counts:
            if cnt > 0:
                seg = per_tok_list[offset : offset + cnt]
                per_sample_losses.append(sum(seg) / cnt)
                offset += cnt
            else:
                per_sample_losses.append(0.0)

    return weighted_loss, uw_tensor, per_sample_losses


def prepare_eval_slices(
    eval_dir: str,
    track: str,
    tokenizer,
    meta: dict[str, Any],
    per_slice: int,
    max_len: int,
) -> dict[str, list[dict[str, Any]]]:
    load_pinyin_dicts()
    syl_set, _, _ = get_pinyin_vocab()
    sp = meta["special_token_ids"]
    ctx_id = sp["ctx"]
    py_id = sp["py"]
    out_id = sp["out"]
    eos_id = sp["eos"]
    py_tok_to_id = meta["py_token_to_id"]

    if track == "chiboard":
        slice_files = [
            ("tg_clean", "val_tg_chiboard_clean.jsonl"),
            ("tg_5pct", "val_tg_chiboard_5pct.jsonl"),
            ("tg_20pct", "val_tg_chiboard_20pct.jsonl"),
            ("ov_clean", "val_overall_chiboard_clean.jsonl"),
            ("ov_5pct", "val_overall_chiboard_5pct.jsonl"),
            ("ov_20pct", "val_overall_chiboard_20pct.jsonl"),
            ("stream_5pct", "val_chiboard_streaming_5pct.jsonl"),
            ("stream_20pct", "val_chiboard_streaming_20pct.jsonl"),
            ("dom_5pct", "val_domain_chiboard_5pct.jsonl"),
            ("dom_20pct", "val_domain_chiboard_20pct.jsonl"),
            ("m1_live_tech_5pct", "val_m1_live_tech_chiboard_5pct.jsonl"),
            ("m1_bili_dm_5pct", "val_m1_bili_danmaku_chiboard_5pct.jsonl"),
            ("m1_medical_5pct", "val_m1_medical_dialog_chiboard_5pct.jsonl"),
            ("m1_legal_news_5pct", "val_m1_legal_news_chiboard_5pct.jsonl"),
            ("m1_novel_lit_5pct", "val_m1_novel_lit_chiboard_5pct.jsonl"),
            ("m1_spoken_sub_5pct", "val_m1_spoken_sub_chiboard_5pct.jsonl"),
            ("m1_zhihu_baike_5pct", "val_m1_zhihu_baike_chiboard_5pct.jsonl"),
            ("m1_industry_5pct", "val_m1_industry_stem_chiboard_5pct.jsonl"),
            ("m1_wikipedia_zh_5pct", "val_m1_wikipedia_zh_chiboard_5pct.jsonl"),
            ("m1_galgame_5pct", "val_m1_galgame_chiboard_5pct.jsonl"),
            ("m1_search_query_5pct", "val_m1_search_query_chiboard_5pct.jsonl"),
            ("m1_lccc_woz_5pct", "val_m1_lccc_woz_chiboard_5pct.jsonl"),
            ("m1_mega_lexicon_5pct", "val_m1_mega_lexicon_chiboard_5pct.jsonl"),
        ]
    else:
        slice_files = [
            ("tg_clean", "val_tg_4scheme_clean.jsonl"),
            ("tg_5pct", "val_tg_4scheme_5pct.jsonl"),
            ("tg_20pct", "val_tg_4scheme_20pct.jsonl"),
            ("ov_clean", "val_overall_4scheme_clean.jsonl"),
            ("ov_5pct", "val_overall_4scheme_5pct.jsonl"),
            ("ov_20pct", "val_overall_4scheme_20pct.jsonl"),
            ("dom_clean", "val_domain_4scheme_clean.jsonl"),
            ("dom_5pct", "val_domain_4scheme_5pct.jsonl"),
            ("dom_20pct", "val_domain_4scheme_20pct.jsonl"),
            ("m1_live_tech_5pct", "val_m1_live_tech_4scheme_5pct.jsonl"),
            ("m1_bili_dm_5pct", "val_m1_bili_danmaku_4scheme_5pct.jsonl"),
            ("m1_medical_5pct", "val_m1_medical_dialog_4scheme_5pct.jsonl"),
            ("m1_legal_news_5pct", "val_m1_legal_news_4scheme_5pct.jsonl"),
            ("m1_novel_lit_5pct", "val_m1_novel_lit_4scheme_5pct.jsonl"),
            ("m1_spoken_sub_5pct", "val_m1_spoken_sub_4scheme_5pct.jsonl"),
            ("m1_zhihu_baike_5pct", "val_m1_zhihu_baike_4scheme_5pct.jsonl"),
            ("m1_industry_5pct", "val_m1_industry_stem_4scheme_5pct.jsonl"),
            ("m1_wikipedia_zh_5pct", "val_m1_wikipedia_zh_4scheme_5pct.jsonl"),
            ("m1_galgame_5pct", "val_m1_galgame_4scheme_5pct.jsonl"),
            ("m1_search_query_5pct", "val_m1_search_query_4scheme_5pct.jsonl"),
            ("m1_lccc_woz_5pct", "val_m1_lccc_woz_4scheme_5pct.jsonl"),
            ("m1_mega_lexicon_5pct", "val_m1_mega_lexicon_4scheme_5pct.jsonl"),
        ]

    slices: dict[str, list[dict[str, Any]]] = {}
    mode = "chiboard" if track == "chiboard" else "4scheme"
    for name, fname in slice_files:
        fpath = os.path.join(eval_dir, fname)
        if not os.path.isfile(fpath):
            continue
        with open(fpath, "r", encoding="utf-8") as f:
            rows = [json.loads(ln) for ln in f if ln.strip()]
        rng = random.Random(20261209)
        rng.shuffle(rows)
        rows = rows[:per_slice]

        samples = []
        for r in rows:
            sc = r.get("scheme", "chiboard" if track == "chiboard" else "quanpin")
            sc_id = sp.get(f"scheme_{sc}", sp["scheme_quanpin"])
            ctx_s = r.get("ctx", "")[-140:]
            ctx_ids = tokenizer.encode(ctx_s, add_special_tokens=False) if ctx_s else []
            py_ids = build_pinyin_token_ids(r["py_raw"], py_tok_to_id, tokenizer, syllable_set=syl_set, mode=mode)
            out_ids = tokenizer.encode(r["out"], add_special_tokens=False)
            if not py_ids or not out_ids:
                continue
            overhead = 5 + len(py_ids) + len(out_ids)
            if overhead > max_len:
                continue
            ctx_budget = min(128, max_len - overhead)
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
    max_new_tokens: int = 48,
    amp_dtype: torch.dtype = torch.bfloat16,
) -> dict[str, float]:
    if not eval_slices:
        return {"val_loss": 0.0, "val_top1": 0.0}

    model.eval()
    metrics: dict[str, float] = {}
    all_loss = 0.0
    all_toks = 0
    all_exact = 0
    all_gen = 0

    orig_pad_side = tokenizer.padding_side
    tokenizer.padding_side = "left"

    for sname, samples in eval_slices.items():
        s_loss = 0.0
        s_toks = 0
        for i in range(0, len(samples), 32):
            chunk = samples[i : i + 32]
            batch = [(s["full_ids"], s["out_start"], 1.0, "eval") for s in chunk]
            input_ids, attn_mask, labels, _, _, _ = collate_batch(batch, pad_id, device)
            with torch.amp.autocast("cuda", dtype=amp_dtype):
                base_out = model.model(input_ids=input_ids, attention_mask=attn_mask, use_cache=False)
                wl, _, _ = compute_weighted_loss_with_per_sample(
                    model, base_out.last_hidden_state, labels, torch.ones((len(chunk),), device=device)
                )
            valid = int((labels[:, 1:] != -100).sum().item())
            s_loss += float(wl.item()) * max(1, valid)
            s_toks += valid

        gen_sub = samples[:48]
        exact = 0
        for i in range(0, len(gen_sub), 24):
            chunk = gen_sub[i : i + 24]
            max_p = max(len(s["prompt_ids"]) for s in chunk)
            inp = torch.full((len(chunk), max_p), pad_id, dtype=torch.long, device=device)
            mask = torch.zeros((len(chunk), max_p), dtype=torch.long, device=device)
            for j, s in enumerate(chunk):
                p = s["prompt_ids"]
                inp[j, max_p - len(p) :] = torch.tensor(p, dtype=torch.long, device=device)
                mask[j, max_p - len(p) :] = 1
            with torch.amp.autocast("cuda", dtype=amp_dtype):
                gen_out = model.generate(
                    input_ids=inp,
                    attention_mask=mask,
                    max_new_tokens=max_new_tokens,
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

        metrics[f"loss_{sname}"] = round(s_loss / max(1, s_toks), 4)
        metrics[f"top1_{sname}"] = round(exact / max(1, len(gen_sub)), 4)
        all_loss += s_loss
        all_toks += s_toks
        all_exact += exact
        all_gen += len(gen_sub)

    tokenizer.padding_side = orig_pad_side
    model.train()
    metrics["val_loss"] = round(all_loss / max(1, all_toks), 4)
    metrics["val_top1"] = round(all_exact / max(1, all_gen), 4)
    return metrics


def save_ckpt(
    model,
    tokenizer,
    optimizer,
    state: dict[str, Any],
    ckpt_dir: str,
    variant_id: str,
    rclone_root: str,
    log_dir: str,
    async_upload: bool = True,
) -> None:
    step_tag = f"step_{state['global_step']:06d}"
    step_dir = os.path.join(ckpt_dir, step_tag)
    tmp_dir = step_dir + ".tmp"
    if os.path.exists(tmp_dir):
        shutil.rmtree(tmp_dir)
    os.makedirs(tmp_dir, exist_ok=True)

    model.save_pretrained(tmp_dir, safe_serialization=True)
    tokenizer.save_pretrained(tmp_dir)
    torch.save(optimizer.state_dict(), os.path.join(tmp_dir, "optimizer.pt"))
    with open(os.path.join(tmp_dir, "trainer_state.json"), "w", encoding="utf-8") as f:
        json.dump(state, f, ensure_ascii=False, indent=2)
    if os.path.exists(step_dir):
        shutil.rmtree(step_dir)
    os.replace(tmp_dir, step_dir)

    local_steps = sorted(d for d in glob.glob(os.path.join(ckpt_dir, "step_*")) if ".tmp" not in os.path.basename(d))
    for old in local_steps[:-2]:
        if os.path.basename(old) != step_tag:
            shutil.rmtree(old, ignore_errors=True)

    if async_upload and has_rclone(rclone_root):
        launch_async_ckpt_upload(step_dir, step_tag, variant_id, rclone_root, log_dir)


def main() -> None:
    args = parse_args()
    torch.manual_seed(args.seed)
    torch.backends.cuda.matmul.allow_tf32 = True
    torch.backends.cudnn.allow_tf32 = True
    device = torch.device("cuda")

    os.makedirs(args.ckpt_dir, exist_ok=True)
    os.makedirs(args.log_dir, exist_ok=True)
    metrics_path = os.path.join(args.log_dir, f"metrics_{args.variant_id}.jsonl")

    def append_metric(entry: dict[str, Any]) -> None:
        with open(metrics_path, "a", encoding="utf-8") as f:
            f.write(json.dumps(entry, ensure_ascii=False) + "\n")

    with open(os.path.join(args.init_model_dir, "init_meta.json"), "r", encoding="utf-8") as f:
        meta = json.load(f)
    orig_vocab_len = int(meta["orig_vocab_len"])
    eos_id = int(meta["special_token_ids"]["eos"])

    resume_dir = find_resume_ckpt(args.ckpt_dir, args.variant_id, args.rclone_root) if args.resume == "auto" else None
    model_src = resume_dir if resume_dir else args.init_model_dir
    use_bf16 = torch.cuda.get_device_capability(device)[0] >= 8
    amp_dtype = torch.bfloat16 if use_bf16 else torch.float16
    load_dtype = torch.bfloat16 if use_bf16 else torch.float32
    print(
        f"[TRAIN V4:{args.variant_id}] Loading model from {model_src} "
        f"(use_bf16={use_bf16}, load_dtype={load_dtype}, amp_dtype={amp_dtype})",
        flush=True,
    )

    tokenizer = AutoTokenizer.from_pretrained(model_src)
    pad_id = tokenizer.pad_token_id if tokenizer.pad_token_id is not None else eos_id
    model = AutoModelForCausalLM.from_pretrained(
        model_src,
        dtype=load_dtype,
        attn_implementation="sdpa",
    ).to(device)
    model.config.use_cache = False

    state: dict[str, Any] = {
        "version": "v4",
        "variant_id": args.variant_id,
        "track": args.track,
        "phase": 1,
        "phase1_step": 0,
        "phase2_step": 0,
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
        resumed_opt_path = os.path.join(resume_dir, "optimizer.pt")
        print(f"[RESUME] Restored global_step={state['global_step']} phase={state['phase']}", flush=True)

    eval_slices = prepare_eval_slices(args.eval_dir, args.track, tokenizer, meta, args.val_per_slice, args.max_len)
    print(f"[EVAL SLICES] { {k: len(v) for k, v in eval_slices.items()} }", flush=True)

    stop_requested = False

    def handle_sig(signum, _frame):
        nonlocal stop_requested
        print(f"[SIGNAL] Caught {signum}; checkpointing cleanly...", flush=True)
        stop_requested = True

    signal.signal(signal.SIGTERM, handle_sig)
    eff_bs = args.target_eff_bs if args.target_eff_bs > 0 else (args.micro_bs * args.grad_accum)
    vram_gb_total = torch.cuda.get_device_properties(device).total_memory / (1024**3)
    if args.max_tokens_per_batch < 0:
        max_toks_batch = 10240 if vram_gb_total >= 34.0 else (5120 if vram_gb_total >= 20.0 else 2560)
    else:
        max_toks_batch = args.max_tokens_per_batch
    print(f"[BATCHING:{args.variant_id}] eff_bs={eff_bs}, max_tokens_per_batch={max_toks_batch}, vram={vram_gb_total:.1f}GB", flush=True)
    val_max_new = 54 if args.track == "chiboard" else 36

    all_shards = sorted(glob.glob(os.path.join(args.shards_dir, "shard_*.parquet")))
    if not all_shards:
        raise FileNotFoundError(f"No shards found in {args.shards_dir}")

    # ---------------- PHASE 1 ----------------
    if state["phase"] == 1 and state["phase1_step"] < args.phase1_steps:
        print(f"[PHASE 1:{args.variant_id}] Warmup {args.phase1_steps} steps on new embeddings...", flush=True)
        for _, p in model.named_parameters():
            p.requires_grad = False
        emb_weight = model.get_input_embeddings().weight
        emb_weight.requires_grad = True

        def zero_old_grad(grad: torch.Tensor) -> torch.Tensor:
            g = grad.clone()
            g[:orig_vocab_len].zero_()
            return g

        hook = emb_weight.register_hook(zero_old_grad)
        opt1 = torch.optim.AdamW([emb_weight], lr=args.phase1_lr, fused=True)
        scaler1 = torch.amp.GradScaler("cuda", enabled=not use_bf16)
        if resumed_opt_path and os.path.isfile(resumed_opt_path):
            opt1.load_state_dict(torch.load(resumed_opt_path, map_location=device))
            resumed_opt_path = None

        model.train()
        opt1.zero_grad(set_to_none=True)
        accum_samples = 0
        m_loss_t = torch.zeros((), device=device, dtype=torch.float32)
        m_toks = 0
        run_loss = 0.0
        run_toks = 0
        win_steps = 0
        t_win = time.time()
        s_cur = 0

        while state["phase1_step"] < args.phase1_steps and not stop_requested:
            batches, _ = load_shard_batches(
                all_shards[s_cur % len(all_shards)], args.micro_bs, args.seed + s_cur, max_tokens_per_batch=max_toks_batch
            )
            for _b_idx, (inp_c, mask_c, lbl_c, wts_c, _, nt, real_bs) in iter_prefetched_batches(
                batches, 0, pad_id, pin_mem=True
            ):
                inp = inp_c.to(device, non_blocking=True)
                mask = mask_c.to(device, non_blocking=True) if mask_c is not None else None
                lbl = lbl_c.to(device, non_blocking=True)
                wts = wts_c.to(device, non_blocking=True)
                with torch.amp.autocast("cuda", dtype=amp_dtype):
                    kw = {"input_ids": inp, "use_cache": False}
                    if mask is not None:
                        kw["attention_mask"] = mask
                    out = model.model(**kw)
                    wl, _, _ = compute_weighted_loss_with_per_sample(
                        model, out.last_hidden_state, lbl, wts, need_per_sample=False, use_bf16=use_bf16
                    )
                    loss = wl * (real_bs / eff_bs)
                scaler1.scale(loss).backward()
                m_loss_t = m_loss_t + wl.detach().float() * real_bs
                m_toks += nt
                accum_samples += real_bs
                if accum_samples >= eff_bs:
                    lr = cosine_lr(state["phase1_step"], 150, args.phase1_steps, args.phase1_lr, args.phase1_lr * 0.2)
                    for pg in opt1.param_groups:
                        pg["lr"] = lr
                    scaler1.unscale_(opt1)
                    if accum_samples != eff_bs:
                        scale_fix = eff_bs / accum_samples
                        if emb_weight.grad is not None:
                            emb_weight.grad.mul_(scale_fix)
                    torch.nn.utils.clip_grad_norm_([emb_weight], 1.0)
                    scaler1.step(opt1)
                    scaler1.update()
                    opt1.zero_grad(set_to_none=True)

                    step_l = float((m_loss_t / max(1, accum_samples)).item())
                    run_loss += step_l
                    run_toks += m_toks
                    win_steps += 1
                    state["seen_tokens"] += m_toks
                    state["phase1_step"] += 1
                    state["global_step"] += 1
                    accum_samples = 0
                    m_loss_t.zero_()
                    m_toks = 0

                    if state["phase1_step"] % args.log_every == 0 or state["phase1_step"] == 1:
                        dt = max(1e-6, time.time() - t_win)
                        avg_l = run_loss / max(1, win_steps)
                        tps = run_toks / dt
                        print(
                            f"[{args.variant_id} P1 {state['phase1_step']:04d}/{args.phase1_steps}] "
                            f"loss={avg_l:.4f} lr={lr:.2e} tok/s={tps:,.0f}",
                            flush=True,
                        )
                        append_metric({"phase": 1, "step": state["phase1_step"], "loss": round(avg_l, 4), "tps": round(tps, 1)})
                        run_loss = 0.0
                        run_toks = 0
                        win_steps = 0
                        t_win = time.time()
                    if state["phase1_step"] >= args.phase1_steps or stop_requested:
                        break
            s_cur += 1

        hook.remove()
        val_m = run_validation(model, tokenizer, eval_slices, pad_id, eos_id, device, val_max_new, amp_dtype)
        print(f"[{args.variant_id} P1 DONE] {val_m}", flush=True)
        append_metric({"phase": 1, "event": "p1_done", "step": state["global_step"], **val_m})
        if not stop_requested:
            state["phase"] = 2
        save_ckpt(model, tokenizer, opt1, state, args.ckpt_dir, args.variant_id, args.rclone_root, args.log_dir, async_upload=True)
        del opt1
        torch.cuda.empty_cache()

    if stop_requested:
        return

    # ---------------- PHASE 2 ----------------
    for _, p in model.named_parameters():
        p.requires_grad = True
    decay_p, nodecay_p = [], []
    for n, p in model.named_parameters():
        if p.ndim < 2 or "norm" in n.lower() or "bias" in n.lower():
            nodecay_p.append(p)
        else:
            decay_p.append(p)
    param_groups = [
        {"params": decay_p, "weight_decay": args.weight_decay},
        {"params": nodecay_p, "weight_decay": 0.0},
    ]
    vram_gb_total = torch.cuda.get_device_properties(device).total_memory / (1024**3)
    if not use_bf16 and vram_gb_total < 22.0:
        import bitsandbytes as bnb
        opt2 = bnb.optim.AdamW8bit(param_groups, lr=args.phase2_max_lr, betas=(0.9, 0.95))
    else:
        opt2 = torch.optim.AdamW(param_groups, lr=args.phase2_max_lr, betas=(0.9, 0.95), fused=True)
    if resumed_opt_path and os.path.isfile(resumed_opt_path) and state["phase2_step"] > 0:
        opt2.load_state_dict(torch.load(resumed_opt_path, map_location=device))

    total_samples = args.est_phase2_samples
    for m_cand in ("MANIFEST_M1_DONE.json", "MANIFEST_V4_DONE.json"):
        manifest_p = os.path.join(args.shards_dir, m_cand)
        if os.path.isfile(manifest_p):
            with open(manifest_p, "r", encoding="utf-8") as f:
                total_samples = int(json.load(f).get("total_samples", total_samples))
            break
    est_steps = max(1000, total_samples // eff_bs)
    warmup2 = min(500, max(100, est_steps // 35))
    print(f"[PHASE 2:{args.variant_id}] samples={total_samples:,} est_steps={est_steps:,} eff_bs={eff_bs} warmup={warmup2}", flush=True)

    if use_bf16:
        torch._dynamo.config.cache_size_limit = 16
        compiled_backbone = torch.compile(model.model)
        print(f"[COMPILE:{args.variant_id}] torch.compile(model.model) enabled for 5 static buckets {BUCKET_LENS}", flush=True)
    else:
        compiled_backbone = model.model

    scaler2 = torch.amp.GradScaler("cuda", enabled=not use_bf16)
    model.train()
    opt2.zero_grad(set_to_none=True)
    accum_samples = 0
    m_loss_t = torch.zeros((), device=device, dtype=torch.float32)
    m_uw_t = torch.zeros((), device=device, dtype=torch.float32)
    m_uw_samples = 0
    m_toks = 0
    run_loss = 0.0
    run_uw = 0.0
    run_uw_cnt = 0
    run_toks = 0
    win_steps = 0
    src_loss_sum: dict[str, float] = defaultdict(float)
    src_loss_cnt: dict[str, int] = defaultdict(int)
    t_win = time.time()

    consumed = set(state.get("consumed_shards", []))
    resume_shard = state.get("current_shard")
    resume_b_idx = int(state.get("current_batch_idx", 0))

    for spath in all_shards:
        sname = os.path.basename(spath)
        if sname in consumed and sname != resume_shard:
            continue
        start_b = resume_b_idx if sname == resume_shard else 0
        resume_shard = None
        resume_b_idx = 0

        batches, n_rows = load_shard_batches(
            spath, args.micro_bs, args.seed + 1000 + len(consumed), max_tokens_per_batch=max_toks_batch
        )
        if start_b >= len(batches):
            start_b = 0
        print(f"[{args.variant_id} P2] Shard {sname} ({n_rows:,} rows, {len(batches)} batches, start={start_b})", flush=True)
        state["current_shard"] = sname

        for b_idx, (inp_c, mask_c, lbl_c, wts_c, srcs, nt, real_bs) in iter_prefetched_batches(
            batches, start_b, pad_id, pin_mem=True
        ):
            inp = inp_c.to(device, non_blocking=True)
            mask = mask_c.to(device, non_blocking=True) if mask_c is not None else None
            lbl = lbl_c.to(device, non_blocking=True)
            wts = wts_c.to(device, non_blocking=True)
            need_tele = (state["phase2_step"] % 10 == 0)
            with torch.amp.autocast("cuda", dtype=amp_dtype):
                kw = {"input_ids": inp, "use_cache": False}
                if mask is not None:
                    kw["attention_mask"] = mask
                out = compiled_backbone(**kw)
                wl, uwl_t, per_s = compute_weighted_loss_with_per_sample(
                    model, out.last_hidden_state, lbl, wts, need_per_sample=need_tele, use_bf16=use_bf16
                )
                loss = wl * (real_bs / eff_bs)
            scaler2.scale(loss).backward()
            m_loss_t = m_loss_t + wl.detach().float() * real_bs
            if uwl_t is not None and per_s is not None:
                m_uw_t = m_uw_t + uwl_t.float() * real_bs
                m_uw_samples += real_bs
                for s_name, s_loss in zip(srcs, per_s[:real_bs]):
                    if s_loss > 0.0:
                        src_loss_sum[s_name] += s_loss
                        src_loss_cnt[s_name] += 1
            m_toks += nt
            accum_samples += real_bs

            if accum_samples >= eff_bs:
                lr = cosine_lr(state["phase2_step"], warmup2, est_steps, args.phase2_max_lr, args.phase2_min_lr)
                for pg in opt2.param_groups:
                    pg["lr"] = lr
                scaler2.unscale_(opt2)
                if accum_samples != eff_bs:
                    scale_fix = eff_bs / accum_samples
                    grads = [p.grad for p in model.parameters() if p.grad is not None]
                    if grads:
                        torch._foreach_mul_(grads, scale_fix)
                torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
                scaler2.step(opt2)
                scaler2.update()
                opt2.zero_grad(set_to_none=True)

                step_l = float((m_loss_t / max(1, accum_samples)).item())
                assert not math.isnan(step_l) and not math.isinf(step_l), f"NaN/Inf loss: {step_l}"
                run_loss += step_l
                win_steps += 1
                if m_uw_samples > 0:
                    run_uw += float((m_uw_t / m_uw_samples).item())
                    run_uw_cnt += 1
                    m_uw_t.zero_()
                    m_uw_samples = 0
                run_toks += m_toks
                state["seen_tokens"] += m_toks
                state["phase2_step"] += 1
                state["global_step"] += 1
                state["current_batch_idx"] = b_idx + 1
                accum_samples = 0
                m_loss_t.zero_()
                m_toks = 0

                if state["phase2_step"] % args.log_every == 0 or state["phase2_step"] == 1:
                    dt = max(1e-6, time.time() - t_win)
                    avg_l = run_loss / max(1, win_steps)
                    avg_uw = (run_uw / run_uw_cnt) if run_uw_cnt > 0 else avg_l
                    tps = run_toks / dt
                    pct = 100.0 * state["phase2_step"] / max(1, est_steps)
                    src_means = {
                        k: round(src_loss_sum[k] / src_loss_cnt[k], 4)
                        for k in sorted(src_loss_cnt)
                        if src_loss_cnt[k] > 0
                    }
                    print(
                        f"[{args.variant_id} P2 {state['phase2_step']:05d}/{est_steps} ({pct:.1f}%)] "
                        f"loss={avg_l:.4f} (uw={avg_uw:.4f}) lr={lr:.2e} tok/s={tps:,.0f}",
                        flush=True,
                    )
                    append_metric(
                        {
                            "phase": 2,
                            "step": state["phase2_step"],
                            "est_steps": est_steps,
                            "pct": round(pct, 2),
                            "loss": round(avg_l, 4),
                            "loss_uw": round(avg_uw, 4),
                            "lr": lr,
                            "tps": round(tps, 1),
                            "source_losses": src_means,
                        }
                    )
                    run_loss = 0.0
                    run_uw = 0.0
                    run_uw_cnt = 0
                    run_toks = 0
                    win_steps = 0
                    src_loss_sum.clear()
                    src_loss_cnt.clear()
                    t_win = time.time()

                if state["phase2_step"] % args.save_every == 0 or stop_requested:
                    val_m = run_validation(model, tokenizer, eval_slices, pad_id, eos_id, device, val_max_new, amp_dtype)
                    print(f"[{args.variant_id} EVAL @ {state['global_step']}] {val_m}", flush=True)
                    append_metric({"phase": 2, "event": "eval", "step": state["global_step"], **val_m})
                    if val_m["val_loss"] < state["best_val_loss"]:
                        state["best_val_loss"] = val_m["val_loss"]
                    save_ckpt(
                        model, tokenizer, opt2, state, args.ckpt_dir, args.variant_id, args.rclone_root, args.log_dir,
                        async_upload=not stop_requested,
                    )
                    if stop_requested:
                        return

        if sname not in consumed:
            consumed.add(sname)
            state["consumed_shards"] = sorted(consumed)
        state["current_shard"] = None
        state["current_batch_idx"] = 0

    # Final validation + save
    val_m = run_validation(model, tokenizer, eval_slices, pad_id, eos_id, device, val_max_new, amp_dtype)
    print(f"[{args.variant_id} FINAL EVAL] {val_m}", flush=True)
    append_metric({"phase": 2, "event": "final_eval", "step": state["global_step"], **val_m})

    tmp_final = args.final_dir + ".tmp"
    if os.path.exists(tmp_final):
        shutil.rmtree(tmp_final)
    os.makedirs(tmp_final, exist_ok=True)
    model.save_pretrained(tmp_final, safe_serialization=True)
    tokenizer.save_pretrained(tmp_final)
    shutil.copy2(os.path.join(args.init_model_dir, "init_meta.json"), os.path.join(tmp_final, "init_meta.json"))
    with open(os.path.join(tmp_final, "trainer_state.json"), "w", encoding="utf-8") as f:
        json.dump(state, f, ensure_ascii=False, indent=2)
    if os.path.exists(args.final_dir):
        shutil.rmtree(args.final_dir)
    os.replace(tmp_final, args.final_dir)
    print(f"[TRAIN V4 DONE:{args.variant_id}] Saved final model -> {args.final_dir}", flush=True)


if __name__ == "__main__":
    main()
