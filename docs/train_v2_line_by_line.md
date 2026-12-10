# `03_train_v2.py` 逐行解析

源文件：[03_train_v2.py](../scripts/training/train_v2/03_train_v2.py)（共 1,172 行）

该脚本是 **Qwen3-0.6B-Pinyin v2** 的核心训练脚本，采用**原生 PyTorch + bf16 混合精度 + 样本加权交叉熵**，执行两阶段训练：
- **Phase 1（新词元对齐预热）**：冻结除新扩充词表行（`embed_tokens[orig_vocab_len:]`）外的所有参数，以较高学习率（`1e-3`）快速对齐 `<py:...>` 拼音 token 和控制 token。
- **Phase 2（全参带权微调）**：解冻全部参数，按样本权重（词库/专名、成语、古诗、技术论坛加权）完整遍历 1 个 epoch 的全部数据分片。

---

## 整体执行流程

```mermaid
flowchart TD
    A["L717-L792 初始化: 参数/TF32/元信息/模型/断点续训/验证集/SIGTERM"] --> B{"L794 Phase 1 是否未完成?"}
    B -- 是 --> C["L800-L815 冻结全参, 仅开放 embed_tokens 并挂梯度清零 Hook"]
    C --> D["L836-L925 Phase 1 训练循环: 动态发现分片 -> 长度分组批 -> 稀疏 lm_head 加权 Loss -> 梯度累积"]
    D --> E["L927-L939 卸载 Hook -> 多切片验证 -> 切换 phase=2 -> 同步上传 Checkpoint"]
    E --> F{"L941 smoke_test 或 SIGTERM?"}
    F -- 是 --> Z["提前退出"]
    F -- 否 --> G["L946-L985 Phase 2 初始化: 全参解冻, decay/no_decay 分组, 估算总步数"]
    B -- 否 --> G
    G --> H["L1002-L1142 Phase 2 训练循环: 增量消费未读分片 -> 稀疏 lm_head 加权 Loss -> 定期验证与异步上传"]
    H --> I["L1145-L1168 最终验证 -> 阻塞保存最终 Checkpoint -> 打包并校验上传 v2_final_model"]
```

---

## 1. 模块文档、导入与路径常量（L1–L65）

- **[L1–L19](../scripts/training/train_v2/03_train_v2.py#L1-L19)**：模块 Docstring，概述两阶段训练策略（Phase 1 冻结旧参数、Phase 2 全参带权微调）以及增量分片发现、长度分组动态 padding、多切片验证、原子 checkpoint、优雅退出等特性。
- **[L21](../scripts/training/train_v2/03_train_v2.py#L21)**：`from __future__ import annotations`，延迟类型注解求值，支持 `str | None` 等现代写法。
- **[L23–L34](../scripts/training/train_v2/03_train_v2.py#L23-L34)**：标准库导入（命令行解析 `argparse`、文件通配 `glob`、序列化 `json`、数学 `math`、系统 `os`/`sys`/`shutil`/`subprocess`、信号 `signal`、随机 `random`、计时 `time`）。
- **[L36–L39](../scripts/training/train_v2/03_train_v2.py#L36-L39)**：第三方依赖：`pyarrow.parquet` 读取 parquet 分片，`torch`/`F` 做原生训练与 Loss 计算，`transformers` 加载 Qwen3 模型与分词器。
- **[L41–L49](../scripts/training/train_v2/03_train_v2.py#L41-L49)**：将当前脚本目录加入 `sys.path`，导入同目录公共工具 [pinyin_v2_utils.py](../scripts/training/train_v2/pinyin_v2_utils.py) 中的 `SCHEMES`（本文件未直接使用）、`build_pinyin_token_ids`、`get_pinyin_vocab`、`load_pinyin_dicts`。
- **[L51–L64](../scripts/training/train_v2/03_train_v2.py#L51-L64)**：Colab 本地 NVMe（`/content/work/...`）与 Google Drive（`/content/drive/MyDrive/pinyin_llm/...`）双路径配置：
  - `INIT_MODEL_DIR` / `DRIVE_INIT_DIR`：阶段 01 生成的初始化模型目录。
  - `LOCAL_SHARDS_DIR` / `DRIVE_SHARDS_DIR`：训练分片（`shard_*.parquet`）目录。
  - `LOCAL_EVAL_DIR` / `DRIVE_EVAL_DIR`：多切片验证集 JSONL 目录。
  - `LOCAL_CKPT_DIR` / `DRIVE_CKPT_DIR` / `DRIVE_FINAL_DIR`：检查点与最终模型导出目录。
  - `LOCAL_LOG_DIR` / `LOCAL_LOG_PATH` / `LOCAL_METRICS_PATH` / `DRIVE_LOG_DIR`：日志与 JSONL 指标路径。
  - `RCLONE_REMOTE`（L64）：从环境变量 `V2_RCLONE_REMOTE` 读取 rclone 远端前缀，默认 `gdrive:pinyin_llm`。

---

## 2. rclone 远端同步与 Checkpoint 校验工具（L67–L177）

### `_has_rclone_remote()`（[L67–L71](../scripts/training/train_v2/03_train_v2.py#L67-L71)）
- **L68–L71**：同时满足三个条件才启用 rclone：`RCLONE_REMOTE` 非空、`PATH` 中存在 `rclone` 可执行文件、`~/.config/rclone/rclone.conf` 配置文件存在。否则退回到 Drive FUSE 挂载拷贝。

### `rclone_sync_dir_blocking(...)`（[L74–L119](../scripts/training/train_v2/03_train_v2.py#L74-L119)）
- **L84–L101**：若 rclone 可用，构造 `rclone copy` 命令（4 并发传输/校验、5 次重试、10 次底层重试、30s 连接超时、120s 读写超时、32MB Drive 分片大小），附加 `--exclude` 忽略模式后**阻塞执行**（`check=True`）。
- **L102–L114**：若指定了 `verify_file`（通常是 `model.safetensors`），执行 `rclone lsl` 检查远端文件大小；若输出为空或字节数 `< 100,000,000`（100MB），抛出 `RuntimeError` 防止静默上传残缺权重。
- **L116–L119**：无 rclone 时回退到挂载目录 `/content/drive/MyDrive/pinyin_llm/...`，调用 `atomic_sync_dir` 拷贝。

### `rclone_server_copy_dir(...)`（[L122–L142](../scripts/training/train_v2/03_train_v2.py#L122-L142)）
- **L124–L130**：利用 Google Drive 服务端直接拷贝（`rclone copy src dst`，跳过 `optimizer.pt`），将已上传的 `step_XXXXXX` 秒级复制到 `best_model`，避免重复上传约 1.2GB 权重。
- **L131–L141**：同样用 `rclone lsl` 校验目标文件 `>= 100MB`。

### `rclone_copy_file_blocking(...)`（[L145–L160](../scripts/training/train_v2/03_train_v2.py#L145-L160)）
- **L146–L156**：单文件同步（供日志与指标使用）。用 `rclone copyto`，设 `check=False` 并静默输出，避免日志同步失败中断训练。
- **L157–L160**：无 rclone 且 Drive 已挂载时，使用 `shutil.copy2` 复制。

### `is_valid_checkpoint_dir(d)`（[L163–L176](../scripts/training/train_v2/03_train_v2.py#L163-L176)）
- **L165–L169**：排除非目录和含 `.tmp` 的临时目录，要求必须存在 `trainer_state.json`。
- **L170–L176**：要求必须存在完整的权重文件：单个 `model.safetensors`（大小 `>= 100MB`）或分片索引 `model.safetensors.index.json`。

---

## 3. 命令行参数、元信息与学习率调度（L179–L221）

### `parse_args()`（[L179–L198](../scripts/training/train_v2/03_train_v2.py#L179-L198)）
| 行号 | 参数 | 默认值 | 含义 |
|---|---|---|---|
| L181 | `--micro_bs` | `64` | 单次前向微批大小 |
| L182 | `--grad_accum` | `4` | 梯度累积步数（等效批大小 `eff_bs = 64 * 4 = 256`） |
| L183 | `--phase1_steps` | `1500` | Phase 1 优化步数 |
| L184 | `--phase1_lr` | `1e-3` | Phase 1 峰值学习率 |
| L185 | `--phase2_max_lr` | `8e-5` | Phase 2 峰值学习率 |
| L186 | `--phase2_min_lr` | `8e-6` | Phase 2 余弦退火终值学习率 |
| L187 | `--weight_decay` | `0.01` | Phase 2 AdamW 权重衰减系数 |
| L188 | `--est_phase2_samples` | `14500000` | `MANIFEST_V2_DONE.json` 尚未生成时的总样本数预估 |
| L189 | `--save_every` | `1500` | Phase 2 每隔多少步执行验证并保存 Checkpoint |
| L190 | `--eval_every` | `1500` | 定义了参数但当前主循环中由 `save_every` 统一触发验证 |
| L191 | `--log_every` | `50` | 每隔多少步打印训练日志并写入 `metrics_v2.jsonl` |
| L192 | `--val_per_slice` | `160` | 每个验证切片最多抽取的样本数 |
| L193 | `--max_len` | `256` | 验证集样本构造时的最大序列长度 |
| L194 | `--seed` | `2026` | 全局随机种子 |
| L195 | `--resume_from_checkpoint` | `"auto"` | `"auto"` 自动找最新有效断点、`"none"` 禁用、或指定路径 |
| L196 | `--smoke_test` | `False` | 冒烟测试模式：仅跑 50 步 Phase 1，不续训、不上传断点 |
| L197 | `--grad_ckpt` | `False` | 是否开启梯度检查点（以算力换显存） |

### `load_meta()`（[L201–L207](../scripts/training/train_v2/03_train_v2.py#L201-L207)）
- **L202–L207**：优先从本地 `INIT_MODEL_DIR`，其次从 `DRIVE_INIT_DIR` 读取 `init_meta.json`（含 `orig_vocab_len`、`special_token_ids`、`py_token_to_id`）。找不到直接抛 `FileNotFoundError`。

### `cosine_lr(...)`（[L210–L220](../scripts/training/train_v2/03_train_v2.py#L210-L220)）
- **L213–L214**：`total_steps <= 1` 时直接返回 `max_lr`。
- **L215–L216**：线性 Warmup 阶段（`step < warmup_steps`），学习率从 `max_lr / warmup_steps` 线性增至 `max_lr`。
- **L217–L220**：余弦退火阶段，进度 `progress` 截断在 `[0, 1]`，按 `min_lr + 0.5 * (max_lr - min_lr) * (1 + cos(pi * progress))` 平滑衰减。

---

## 4. 分片发现、长度分组批处理与高效加权 Loss（L223–L364）

### `list_ready_shards()` / `read_manifest()` / `ensure_local_shard()`（[L223–L257](../scripts/training/train_v2/03_train_v2.py#L223-L257)）
- **L223–L235**：扫描本地与 Drive 目录中所有 `shard_*.parquet`（排除写入中的 `.tmp` 文件），取文件名并集后排序返回。支持边生成分片边训练。
- **L238–L247**：尝试读取 `MANIFEST_V2_DONE.json`；该文件由 `02_build_v2_dataset.py` 在全部分片完成后写入，用来告知训练脚本“没有更多新分片了”以及精确的 `total_train_samples`。
- **L250–L257**：确保分片已落到本地 NVMe：若本地不存在，则先从 Drive 复制到 `.tmp` 再 `os.replace` 原子重命名。

### `load_shard_batches(...)`（[L260–L296](../scripts/training/train_v2/03_train_v2.py#L260-L296)）
- **L267–L279**：读取 parquet 的 `input_ids`、`out_start`、`seq_len` 列；若存在 `weight` 列则一起读出，否则全部填充 `1.0`。转为 Python list 以便快速索引。
- **L281–L283**：使用固定 `seed` 创建独立 `random.Random` 并打乱全部行索引，保证断点续训时同一分片的批次顺序可复现。
- **L285–L293**：**长度分组动态 Padding（Mega-batch Bucketing）**：每 `4096` 条样本组成一个 mega-batch，内部按 `seq_len` 排序，再切成大小为 `micro_bs` 的微批。这样同一微批内的序列长度非常接近，极大减少 padding 浪费。
- **L295–L296**：最后将所有微批的顺序再打乱一次，防止模型连续多步只看到极短或极长样本导致梯度分布偏移。

### `collate_batch(...)`（[L299–L327](../scripts/training/train_v2/03_train_v2.py#L299-L327)）
- **L302–L304**：取批内最大长度 `max_seq`，向上对齐到 **8 的倍数** `pad_to = ((max_seq + 7) // 8) * 8`，最大化 GPU Tensor Core 矩阵运算效率。
- **L306–L309**：预分配 4 个张量：
  - `input_ids`：全填 `pad_id`
  - `attention_mask`：全填 `0`
  - `labels`：全填 `-100`（PyTorch CrossEntropy 忽略掩码）
  - `weights`：每条样本的权重（`float32`）
- **L311–L319**：遍历微批内每条样本：拷贝 token ID 到 `input_ids[i, :L]`，有效区 `attention_mask` 置 `1`，**仅将输出段 `out_start:L` 填入 `labels`**（这意味着 `<|ctx|>...<|scheme:...><|py|>...<|out|>` 提示词部分和尾部 padding 均不计算 Loss）。同时累加真实非填充 token 数 `non_pad_tokens` 用于吞吐统计。
- **L321–L327**：使用 `non_blocking=True` 搬运至 GPU 并返回。

### `compute_weighted_loss_from_hidden(...)`（[L330–L363](../scripts/training/train_v2/03_train_v2.py#L330-L363)）
> [!TIP]
> 这是全脚本最关键的性能与显存优化之一：避免对整条序列做词表维度的 `lm_head` 投影。

- **L342–L344**：因果语言模型错位对齐：`shift_hidden = hidden_states[:, :-1, :]`（位置 `t` 的隐状态）去预测 `shift_labels = labels[:, 1:]`（位置 `t+1` 的真实 token）。构建布尔掩码 `valid_mask = shift_labels != -100`。
- **L346–L348**：用 `valid_mask` 将隐状态、标签以及广播后的样本权重全部压缩成仅包含有效输出位置的 1D/2D 紧凑张量。
- **L350–L352**：边界防御：若整个微批无有效标签，返回挂在计算图上的 `hidden_states.sum() * 0.0`（避免 `.backward()` 报错）。
- **L354**：**只对有效输出 token 调用 `model.lm_head(valid_hidden)`**。由于输出汉字 token 数远少于上下文+拼音+padding，而 Qwen3 词表高达 15 万+，这一步在数学上完全等价，却可削减约 5 倍的 logits 显存并大幅加速前/反向传播。
- **L355–L359**：转成 `float32` 计算逐 token 交叉熵（`reduction="none"`），避免 `bf16` 下 softmax 精度损失。
- **L360–L363**：计算样本加权平均 Loss `(per_tok * valid_weights).sum() / denom`（用于反向传播）以及未加权平均 Loss `unweighted_loss`（用于日志监控真实拟合趋势）。

---

## 5. 多切片验证逻辑（L366–L512）

### `prepare_eval_slices(...)`（[L366–L431](../scripts/training/train_v2/03_train_v2.py#L366-L431)）
- **L369–L376**：加载拼音词典与音节集合 `syl_set`，从 `meta` 提取控制符 ID（`ctx`、`py`、`out`、`eos`）和拼音 token 映射表 `py_token_to_id`。
- **L378–L390**：定位验证集根目录（本地优先，其次 Drive），定义 6 个验证切片：
  - `general`（4 方案通用）、`proper`（专有名词）、`idiom`（成语）、`poetry`（古诗）、`tech`（技术论坛）、`typo4`（4 方案 3% 误触）。
- **L391–L399**：逐个读取 JSONL，用固定种子 `12345` 打乱后截取前 `per_slice`（默认 160）条。
- **L401–L428**：逐条拼装模型输入序列：
  - L403–L409：取出方案 ID `sc_id`，编码上下文 `ctx_ids`、拼音序列 `py_ids`（调用 `build_pinyin_token_ids` 保证与训练/推理完全一致）、目标汉字 `out_ids`。
  - L410–L417：跳过空样本或仅控制符+拼音+输出就超 `max_len` 的样本；若 `ctx_ids` 过长，从左侧截断保留最近上下文（`ctx_ids[-ctx_budget:]`）。
  - L418–L428：拼出 `prompt_ids = [<|ctx|>] + ctx + [<|scheme:...>, <|py|>] + py + [<|out|>]` 与 `full_ids = prompt_ids + out + [<|endoftext|>]`，记录 `out_start = len(prompt_ids)`。

### `run_validation(...)`（[L434–L511](../scripts/training/train_v2/03_train_v2.py#L434-L511)）
- **L434 / L446 / L453–L454**：关闭梯度（`@torch.no_grad()`），切换 `model.eval()`，并临时将 `tokenizer.padding_side` 设为 `"left"`（供生成阶段批量对齐）。
- **L456–L470（Loss 评估）**：对每个切片按 `bs=32` 分批调用 `collate_batch` 和完整 `model(..., labels=labels)`（`bf16` autocast），用有效标签数 `valid` 做加权累加，得到精确的 token 级平均交叉熵。
- **L472–L497（Top-1 精确匹配率评估）**：取每个切片前 64 条样本，按 `bs=32` 手动**左填充** `prompt_ids`，使用贪婪解码（`do_sample=False`, `max_new_tokens=36`）生成预测；截取首个 `eos_id` 之前的 token 解码为文本，与 `s["target"].strip()` 做严格全等比较统计 `exact`。
- **L499–L511**：汇总各切片指标 `val_loss_{sname}` / `val_top1_{sname}` 与全局汇总 `val_loss` / `val_top1`，恢复 `padding_side` 和 `model.train()` 后返回。

---

## 6. 原子保存、异步上传与断点恢复（L514–L715）

### `atomic_sync_dir(...)`（[L514–L521](../scripts/training/train_v2/03_train_v2.py#L514-L521)）
- **L515–L521**：先复制目录到带进程号的临时路径 `.tmp_<pid>`，删除旧目标目录后用 `os.replace` 替换。

### `_launch_async_ckpt_upload(...)`（[L524–L574](../scripts/training/train_v2/03_train_v2.py#L524-L574)）
- **L531–L562**：动态生成一段独立的 Bash 上传脚本，日志追加到 `/content/work/logs/rclone_upload.log`：
  1. `rclone copy` 上传当前 `step_XXXXXX`（限速 `--tpslimit=4`、排除体积巨大的 `optimizer.pt`）。
  2. `rclone lsl` + `awk` 校验远端 `model.safetensors >= 100MB`。
  3. 若 `is_best=True`，执行服务端拷贝同步至 `best_model`。
  4. 列出远端所有 `step_*` 目录，按字典序删除超出 `keep_last` 数量的旧检查点（跳过当前 `step_tag`）。
- **L563–L574**：写入 `/tmp/v2_upload_{step_tag}.sh` 并赋执行权限，通过 `flock -n /tmp/v2_rclone_ckpt.lock` + `subprocess.Popen(..., start_new_session=True)` 在独立会话后台启动——**保证 GPU 训练零等待，且同一时刻最多只运行一个 rclone 上传任务**（若上次未结束，非阻塞锁直接跳过，不堆积并发）。

### `save_checkpoint(...)`（[L577–L665](../scripts/training/train_v2/03_train_v2.py#L577-L665)）
- **L586–L601**：先将 `model`、`tokenizer`、`optimizer.pt`、`trainer_state.json` 写入本地 `step_XXXXXX.tmp`，全部落盘后再替换成正式目录 `step_XXXXXX`（本地原子提交）。
- **L603–L615**：若为当前最佳模型（`is_best`），同步更新本地 `best_model`（不含 `optimizer.pt`）。
- **L618–L624**：清理本地超出 `keep_last`（默认 2）的旧 `step_*` 目录，节省 NVMe 空间。
- **L626–L632**：若配置了 rclone 且非阻塞模式（常规训练中），调用 `_launch_async_ckpt_upload` 后立刻返回。
- **L634–L665**：否则（Phase 1 结束、SIGTERM、最终保存或无 rclone 时）执行同步阻塞上传并校验；若 `is_best` 则触发服务端复制 `best_model`；最后强制同步日志（`sync_logs_to_drive(force=True)`）。

### `find_latest_checkpoint(arg)`（[L668–L694](../scripts/training/train_v2/03_train_v2.py#L668-L694)）
- **L669–L672**：`none` 返回 `None`；指定具体目录时经 `is_valid_checkpoint_dir` 检验后返回。
- **L674–L694**：`auto` 模式下同时扫描本地与 Drive 的 `step_*`，跳过残缺目录，读取各目录 `trainer_state.json` 中的 `global_step`，按 `(global_step, prefer_local)` 降序选出步数最大且本地优先的最新断点。

### `sync_logs_to_drive(...)` & `log_metrics(...)`（[L697–L714](../scripts/training/train_v2/03_train_v2.py#L697-L714)）
- **L697–L707**：用模块级时间戳 `_LAST_LOG_SYNC_TS` 做 300 秒节流（`force=True` 可绕过），将 `train_v2.log` 与 `metrics_v2.jsonl` 同步到 Drive。
- **L710–L714**：向本地 `metrics_v2.jsonl` 追加一行 JSON 记录，并触发节流同步。

---

## 7. 主流程 `main()` 初始化与信号处理（L717–L792）

- **L718–L721**：解析命令行参数，设定 PyTorch 随机种子，开启 `matmul` 与 `cudnn` 的 **TF32** 加速（Ampere/A100 标配）。
- **L723–L726**：绑定 CUDA 设备，读取 `init_meta.json` 获取 `orig_vocab_len`（原始词表大小，Phase 1 梯度掩码边界）和 `eos_id`。
- **L728–L732**：创建本地 checkpoint/log 目录；无 rclone 且 Drive 已挂载时同步创建远端目录。
- **L734–L738**：确定模型加载来源 `model_src`：若存在有效续训断点（且非 `smoke_test`）则从断点加载，否则从本地或 Drive 的 `v2_init_model` 加载。
- **L740–L749**：加载分词器（无 `pad_token_id` 时回退为 `eos_id`）和 `bfloat16` 模型，指定 `attn_implementation="sdpa"` 启用 PyTorch 原生 Flash/Memory-Efficient Attention；关闭 `use_cache`（训练不需要 KV cache）；若开启 `--grad_ckpt` 则启用梯度检查点。
- **L751–L773**：初始化断点状态字典 `state`（记录版本、阶段、各阶段步数、全局步数、已消费分片列表、当前分片与批游标、历史最优 `best_val_loss`、累计 token 数等）。若处于断点恢复模式，加载 `trainer_state.json` 覆盖字段并记录 `optimizer.pt` 路径。
- **L775–L779**：构建 6 切片验证集并打印各切片样本数。
- **L781–L782**：计算等效批大小 `eff_bs`，若为 `smoke_test` 将 Phase 1 目标步数缩减为 50。
- **L784–L791**：注册 `SIGTERM` 信号处理函数 `handle_sig`，收到终止信号（如 Colab/容器抢占前通知）时仅置 `stop_requested = True`，让当前优化步完成后优雅保存断点再退出。

---

## 8. Phase 1：新 Token Embedding 对齐预热（L793–L943）

- **L794–L799**：仅当 `state["phase"] == 1` 且尚未达到 `p1_target_steps` 时进入 Phase 1。
- **L800–L810（核心冻结技巧）**：
  - L800–L803：先冻结模型全部参数，再单独解冻输入词嵌入矩阵 `emb_weight = model.get_input_embeddings().weight`。
  - L805–L810：给 `emb_weight` 注册反向传播 Hook `zero_old_grad`——在梯度产生后克隆并将旧词表区间 `[:orig_vocab_len]` 的梯度全部清零，仅保留新加入的 `<py:...>`、`<|ctx|>`、`<|py|>`、`<|out|>`、`<|scheme:...>` 等行的梯度。
- **L811–L814**：仅针对 `[emb_weight]` 创建 CUDA 融合版 `AdamW(fused=True)`；若在 Phase 1 中途断点恢复且本地有 `optimizer.pt`，则恢复优化器动量。
- **L816–L825**：切到 `model.train()`，初始化统计窗口与梯度累积器，清空梯度（`set_to_none=True` 更省显存）。
- **L827–L834**：轮询等待至少出现 1 个训练分片，并恢复 Phase 1 的分片游标 `shard_cursor` 和批游标 `batch_cursor`。
- **L836–L859（前向与反向累积）**：
  - L837–L841：循环轮转读取可用分片（`shard_cursor % len(p1_shards)`），调用 `load_shard_batches` 构造长度分组微批。
  - L842–L854：逐微批搬到 GPU，在 `bf16` autocast 下**直接调用骨干网络 `model.model(...)`**（跳过全序列 `lm_head`），再通过 `compute_weighted_loss_from_hidden` 计算稀疏输出位置的加权 Loss，除以 `args.grad_accum` 后反向传播累积梯度。
  - L855–L858：累加当前大步的加权 Loss、未加权 Loss、有效 token 数和微批计数 `accum_count`。
- **L860–L890（优化器步进）**：当累积满 `args.grad_accum` 个微批时：
  - L861–L869：按余弦曲线更新学习率（warmup 取 `min(100, p1_target_steps // 4)`，终值为 `0.2 * phase1_lr`）。
  - L870–L872：对 `emb_weight` 做 1.0 梯度范数裁剪，执行 `optimizer.step()` 并清空梯度。
  - L874–L889：计算步均值 Loss 并做 `NaN/Inf` 断言防御；更新 `seen_tokens`、`phase1_step`、`global_step` 和精确批游标 `phase1_batch_idx = b_idx + 1`，重置微批累加器。
- **L891–L925**：每隔 `log_every` 步（及第 1 步）打印吞吐（`tok/s`）、显存峰值（`vram`）并写入 JSONL；达目标步数或收到 `SIGTERM` 即跳出循环；分片读完则推进 `shard_cursor` 并重置 `batch_cursor`。
- **L927–L939（Phase 1 收尾）**：
  - L927：**务必卸载 `hook_handle.remove()`**，否则会干扰 Phase 2 全参更新！
  - L928–L937：运行完整多切片验证并记入指标；非 `SIGTERM` 中断时将 `state["phase"] = 2`；非冒烟测试时更新 `best_val_loss` 并执行**阻塞同步保存** Checkpoint。
  - L938–L939：释放 Phase 1 优化器并清理 CUDA 缓存。
- **L941–L943**：若为 `smoke_test` 或收到 `SIGTERM`，在此退出。

---

## 9. Phase 2：全参样本加权微调（L945–L1143）

- **L946–L959**：解冻模型全部参数；将参数按规范拆分为两组：
  - `no_decay_params`：维度 `< 2`（一维向量）、名称含 `norm` 或 `bias` 的参数，权重衰减为 `0.0`。
  - `decay_params`：其余二维权重矩阵，权重衰减为 `args.weight_decay`（`0.01`）。
- **L960–L971**：创建全参融合 `AdamW`，设置 LLM 常用动量 `betas=(0.9, 0.95)`；若是从 Phase 2 中途续训（`state["phase2_step"] > 0`）且本地存在 `optimizer.pt`，则恢复优化器状态。
- **L973–L985**：读取 `MANIFEST_V2_DONE.json`（若已就绪）或使用 `--est_phase2_samples` 估算总步数 `est_total_p2_steps = max(1000, total_samples_est // eff_bs)` 以及 warmup 步数（总步数的 2.5%，截断在 `[100, 500]`）。
- **L987–L1000**：切换训练模式，初始化指标统计器与梯度累积器，恢复已消费分片集合 `consumed`、当前续训分片 `resume_shard` 及批偏移 `resume_batch_idx`。
- **L1002–L1024（增量分片调度）**：
  - L1003–L1006：每消费完一个分片重新扫描分片列表与 manifest；一旦 manifest 出现，自动将 `est_total_p2_steps` 修正为精确总步数。
  - L1008–L1011：过滤出尚未消费的分片 `pending`；若有未跑完的 `resume_shard`，将其置顶优先继续消费。
  - L1013–L1019：若当前无待消费分片：manifest 已存在则说明全部训练数据已消费完毕，跳出 Phase 2 循环；否则休眠 15 秒等待数据生成脚本产出新分片。
  - L1021–L1024：取出下一个分片 `shard_name`，设置起始批号 `start_b` 并清空一次性续训游标。
- **L1026–L1052**：加载分片微批（种子 `args.seed + 1000 + len(consumed)`），记录 `state["current_shard"]`，执行与 Phase 1 相同的 `model.model` + `compute_weighted_loss_from_hidden` + 梯度累积。
- **L1053–L1081**：达到 `grad_accum` 时，按 Phase 2 余弦调度（`phase2_max_lr` -> `phase2_min_lr`）更新所有参数组学习率，执行全模型梯度裁剪 `1.0`、优化器步进、`NaN/Inf` 校验与状态更新。
- **L1083–L1114**：每 `log_every` 步（及第 1 步）打印进度百分比、加权/未加权 Loss、学习率、吞吐、显存并记录指标。
- **L1116–L1136（定期验证与保存）**：每 `save_every` 步或收到 `SIGTERM` 时：
  - 执行 `run_validation` 并写入 `event="eval"` 指标；
  - 判断并刷新 `best_val_loss`；
  - 调用 `save_checkpoint`（平时异步上传，收到 `SIGTERM` 时改为 `blocking_upload=True` 确保退出前传完）；若是 `SIGTERM` 则立即 `break`。
- **L1138–L1142**：分片正常跑完后，将其加入 `consumed_shards` 并清空 `current_shard` / `current_batch_idx`。

---

## 10. 最终验证与模型成品导出（L1144–L1172）

- **L1145–L1151**：跳出 Phase 2 循环后（无论正常完成还是 `SIGTERM`），均做一次最终验证，写入 `event="final"` 指标，并**阻塞同步**保存最终 Checkpoint。
- **L1153–L1168**：仅当**正常跑完全部数据**（`not stop_requested`）时，构建干净的最终交付目录 `/content/work/v2_final_model`：
  - 保存模型权重与分词器（L1158–L1159）；
  - 写入 `trainer_state.json` 与 `init_meta.json`（L1160–L1163）；
  - 附带一份 [pinyin_v2_utils.py](../scripts/training/train_v2/pinyin_v2_utils.py) 副本保证推理端编码逻辑自包含（L1164）；
  - 阻塞上传并校验至远端 `v2_final_model`（L1165–L1168）。
- **L1171–L1172**：标准 Python 入口保护，调用 `main()`。

---

## 值得注意的工程细节与潜在小坑

> [!NOTE]
> 阅读源码时可以特别关注以下 5 个实现细节，方便后续调优或排查：

1. **Phase 1 旧词表行存在轻微 Weight Decay（[L811](../scripts/training/train_v2/03_train_v2.py#L811)）**：`torch.optim.AdamW([emb_weight], lr=args.phase1_lr, fused=True)` 使用了默认 `weight_decay=0.01`。因为 AdamW 的权重衰减是解耦直接作用在参数上的，即便 Hook 把 `grad[:orig_vocab_len]` 清零了，旧词表 embedding 仍会在 1500 步内按 `1 - lr * 0.01` 轻微衰减（总量约 ~1% 左右）。若希望旧词表在 Phase 1 做到**绝对零变动**，应显式传入 `weight_decay=0.0`。
2. **`--eval_every` 参数未单独生效（[L190](../scripts/training/train_v2/03_train_v2.py#L190)、[L1116](../scripts/training/train_v2/03_train_v2.py#L1116)）**：`parse_args()` 定义了 `--eval_every`，但 Phase 2 主循环里验证与保存统一由 `args.save_every` 触发，单独修改 `--eval_every` 不会改变验证频率。
3. **远端 Checkpoint 不含 `optimizer.pt`（[L538](../scripts/training/train_v2/03_train_v2.py#L538)、[L639](../scripts/training/train_v2/03_train_v2.py#L639)）**：上传 Drive 时有意排除了 `optimizer.pt` 以节省带宽与容量。本地重启能完整恢复优化器状态；跨机器/新 Colab 实例仅从 Drive 恢复时，会保留模型权重与步数/分片游标，但 AdamW 一二阶矩会重新热身。
4. **跨分片尾数梯度累积延续（[L1035–L1053](../scripts/training/train_v2/03_train_v2.py#L1035-L1053)）**：若某个分片的微批总数不是 `grad_accum` 的整数倍，尾部未满一步的梯度会自然延续并和下一个分片开头的微批合并成一步，不会丢弃样本。
5. **稀疏 `lm_head` 投影与 `run_validation` 的差异（[L354](../scripts/training/train_v2/03_train_v2.py#L354) vs [L465](../scripts/training/train_v2/03_train_v2.py#L465)）**：训练时通过 `model.model(...)` + `compute_weighted_loss_from_hidden` 仅投影有效输出 token，省 ~5x 显存；验证计算 Loss 时直接调用了完整 `model(..., labels=labels)`（在 `no_grad` 且 `bs=32` 下显存通常足够）。
