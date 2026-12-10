# Experimental Rust daemon

The workspace is additive. It does not replace the C++ daemon, change any platform clients, or load GGUF models. The command line uses a different default Unix socket so it can run alongside the existing daemon. An explicit `--socket` path must be free; the Rust daemon does not unlink a pre-existing socket.

The Rust binary uses lexicon-only prediction for hybrid requests. The `Inference` trait exposes lifecycle, beam recall, and batch scoring for a future llama.cpp bridge. With the stub, `warmup`, Chiboard prediction, and model-only prediction return `Failed to wake model`; Chiboard key segmentation itself is implemented. Model-specific flags and the model benchmark are not implemented.

```bash
cargo run --locked --manifest-path Cargo.toml -- \
  --lexicon /path/to/pinyin_lexicon.sqlite --typo-graph /path/to/typo_graph.json \
  --oneshot --py "bei'jing"
```

Omit `--oneshot` to serve the daemon's newline-delimited JSON operations. As in C++, the assets can also be supplied via `NEXIME_LEXICON_PATH`, `NEXIME_TYPO_GRAPH_PATH`, or the NexIME/XDG data directories.

`cargo test --locked --manifest-path Cargo.toml` runs the fixture and IPC tests. `bash desktop/linux/daemon/rust/parity.sh` also builds and tests the unchanged model-free C++ core, then compares both implementations on the same SQLite and typo-graph fixtures. It checks segmentation, recall metadata, sub-span boosts, phonetic matches, and typo handling. For long fuzzy queries it compares the C++ winner's metadata, not its position: the C++ DAG moves its text before indexing the deduplication map, while Rust retains up to six distinct paths as intended. Candidate ties are deterministic by text in Rust where C++ hash-map traversal does not define a tie order. This is not a model-output parity check.
