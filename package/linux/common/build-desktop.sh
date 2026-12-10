#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/../../.." && pwd)
build=$(realpath -m "${1:?Usage: build-desktop.sh BUILD_DIR LLAMA_SOURCE}")
llama_src=$(realpath "${2:?Pass the llama.cpp source directory}")
jobs=${NEXIME_JOBS:-$(($(nproc) * 8 / 10))}
(( jobs > 0 )) || jobs=1

configure() {
  local source=$1 target=$2
  shift 2
  cmake -S "$source" -B "$build/$target" -G Ninja -DCMAKE_BUILD_TYPE=Release "$@"
}

compile() {
  local target=$1
  shift
  cmake --build "$build/$target" --parallel "$jobs" "$@"
}

configure "$root/desktop/linux/fcitx5-bridge" bridge
compile bridge
configure "$root/desktop/linux/wayland-overlay" overlay -DCMAKE_PREFIX_PATH="${NEXIME_LAYER_PREFIX:-}"
compile overlay
configure "$llama_src" llama -DBUILD_SHARED_LIBS=OFF -DGGML_NATIVE=OFF \
  -DGGML_AVX=OFF -DGGML_AVX2=OFF -DGGML_BMI2=OFF -DGGML_FMA=OFF -DGGML_F16C=OFF \
  -DGGML_OPENMP=OFF -DGGML_BLAS=OFF -DLLAMA_BUILD_COMMON=OFF -DLLAMA_BUILD_TESTS=OFF \
  -DLLAMA_BUILD_EXAMPLES=OFF -DLLAMA_BUILD_TOOLS=OFF -DLLAMA_BUILD_SERVER=OFF \
  -DLLAMA_BUILD_APP=OFF -DLLAMA_OPENSSL=OFF -DCMAKE_INSTALL_LIBDIR=lib \
  -DCMAKE_INSTALL_PREFIX="$build/llama-prefix"
compile llama
mkdir -p "$build/llama-prefix/bin"
cmake --install "$build/llama"
configure "$root/desktop/linux/daemon/cpp" daemon -DLLAMA_CPP_DIR= -DCMAKE_PREFIX_PATH="$build/llama-prefix"
compile daemon

cd "$root"
bun run build:ui
