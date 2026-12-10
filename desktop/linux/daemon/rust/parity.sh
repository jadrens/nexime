#!/usr/bin/env bash
set -euo pipefail

root="$(realpath "$(dirname "${BASH_SOURCE[0]}")/../../../..")"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

cmake -S "$root/desktop/linux/daemon/cpp" -B "$work/cpp" -DNEXIME_DAEMON_BUILD_ENGINE=OFF
cmake --build "$work/cpp" -j "${CARGO_BUILD_JOBS:-2}"
ctest --test-dir "$work/cpp" --output-on-failure
"${CXX:-c++}" -std=c++20 -I "$root/core/native" "$root/desktop/linux/daemon/rust/tests/parity.cpp" \
    "$work/cpp/libqwen_pinyin_core.a" -lsqlite3 -pthread -o "$work/parity"

NEXIME_CPP_PARITY="$work/parity" cargo test --locked --manifest-path "$root/Cargo.toml" \
    --test core matches_cpp_reference -- --ignored
