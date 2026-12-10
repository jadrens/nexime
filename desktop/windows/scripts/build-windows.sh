#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
WIN_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
REPO_ROOT="$(cd "${WIN_DIR}/../.." && pwd)"

WITH_LLAMA="ON"
TSF_ONLY="OFF"
CLEAN="OFF"
STAGE_DATA_DIR=""
OUT_DIR="${REPO_ROOT}/dist/windows"

usage() {
    cat <<'EOF'
Usage: build-windows.sh [options]
  --no-llama             Build NeximeServer.exe without embedded llama.cpp Qwen3 inference
  --tsf-only             Only build NeximeTSF.dll (x64) and NeximeTSF32.dll (x86)
  --clean                Remove existing build-win64 / build-win32 directories before building
  --stage-data <dir>     Copy dictionary/model assets from <dir> into dist/windows/data
  --out-dir <dir>        Output staging directory (default: <repo>/dist/windows)
  -h, --help             Show this help message
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --no-llama)
            WITH_LLAMA="OFF"
            shift
            ;;
        --tsf-only)
            TSF_ONLY="ON"
            WITH_LLAMA="OFF"
            shift
            ;;
        --clean)
            CLEAN="ON"
            shift
            ;;
        --stage-data)
            STAGE_DATA_DIR="${2:?missing directory after --stage-data}"
            shift 2
            ;;
        --out-dir)
            OUT_DIR="${2:?missing directory after --out-dir}"
            shift 2
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            echo "Unknown option: $1" >&2
            usage >&2
            exit 2
            ;;
    esac
done

# Mandatory cgroup v2 resource governance: 80% host CPU & 80% host RAM
NPROC="$(nproc)"
CPU_QUOTA="$((NPROC * 80))%"
JOBS="$((NPROC * 80 / 100))"
if (( JOBS < 1 )); then
    JOBS=1
fi

run_scoped() {
    systemd-run --user --scope \
        -p "CPUQuota=${CPU_QUOTA}" \
        -p "MemoryHigh=75%" \
        -p "MemoryMax=80%" \
        "$@"
}

BUILD_WIN64="${WIN_DIR}/build-win64"
BUILD_WIN32="${WIN_DIR}/build-win32"

if [[ "${CLEAN}" == "ON" ]]; then
    rm -rf "${BUILD_WIN64}" "${BUILD_WIN32}"
fi

BUILD_SERVER="ON"
if [[ "${TSF_ONLY}" == "ON" ]]; then
    BUILD_SERVER="OFF"
fi

echo "==> Host threads: ${NPROC} | cgroup cap: CPUQuota=${CPU_QUOTA}, -j ${JOBS}, MemoryHigh=75%, MemoryMax=80%"
echo "==> Configuring Windows x64 (Server=${BUILD_SERVER}, Llama=${WITH_LLAMA}, TSF=ON)..."
cmake -S "${WIN_DIR}" -B "${BUILD_WIN64}" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="${WIN_DIR}/cmake/mingw-w64-x86_64.cmake" \
    -DCMAKE_BUILD_TYPE=Release \
    -DNEXIME_BUILD_SERVER="${BUILD_SERVER}" \
    -DNEXIME_BUILD_TSF=ON \
    -DNEXIME_WITH_LLAMA="${WITH_LLAMA}" \
    -DNEXIME_BUILD_TESTS=OFF

echo "==> Building Windows x64..."
run_scoped cmake --build "${BUILD_WIN64}" -j "${JOBS}"

echo "==> Configuring Windows x86 (32-bit WOW64 TSF DLL)..."
cmake -S "${WIN_DIR}" -B "${BUILD_WIN32}" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="${WIN_DIR}/cmake/mingw-w64-i686.cmake" \
    -DCMAKE_BUILD_TYPE=Release \
    -DNEXIME_BUILD_SERVER=OFF \
    -DNEXIME_BUILD_TSF=ON \
    -DNEXIME_WITH_LLAMA=OFF \
    -DNEXIME_BUILD_TESTS=OFF

echo "==> Building Windows x86..."
run_scoped cmake --build "${BUILD_WIN32}" -j "${JOBS}"

verify_no_mingw_dlls() {
    local objdump_bin="$1"
    local binary_path="$2"
    local bad_deps
    bad_deps="$("${objdump_bin}" -p "${binary_path}" | grep -iE "DLL Name:.*(libstdc\+\+|libgcc|libwinpthread|vcruntime|msvcp)" || true)"
    if [[ -n "${bad_deps}" ]]; then
        echo "ERROR: ${binary_path} has forbidden runtime DLL dependencies:" >&2
        echo "${bad_deps}" >&2
        exit 1
    fi
}

verify_tsf_exports() {
    local objdump_bin="$1"
    local dll_path="$2"
    local exports
    exports="$("${objdump_bin}" -p "${dll_path}" | sed -n '/\[Ordinal\/Name Pointer\] Table/,/^$/p')"
    for sym in DllCanUnloadNow DllGetClassObject DllRegisterServer DllUnregisterServer; do
        if ! grep -qw "${sym}" <<< "${exports}"; then
            echo "ERROR: ${dll_path} is missing required COM export: ${sym}" >&2
            exit 1
        fi
    done
}

echo "==> Verifying binary imports & COM exports..."
verify_no_mingw_dlls x86_64-w64-mingw32-objdump "${BUILD_WIN64}/NeximeTSF.dll"
verify_tsf_exports   x86_64-w64-mingw32-objdump "${BUILD_WIN64}/NeximeTSF.dll"
verify_no_mingw_dlls i686-w64-mingw32-objdump   "${BUILD_WIN32}/NeximeTSF32.dll"
verify_tsf_exports   i686-w64-mingw32-objdump   "${BUILD_WIN32}/NeximeTSF32.dll"

if [[ "${BUILD_SERVER}" == "ON" ]]; then
    verify_no_mingw_dlls x86_64-w64-mingw32-objdump "${BUILD_WIN64}/NeximeServer.exe"
fi

echo "==> Staging artifacts into ${OUT_DIR}..."
mkdir -p "${OUT_DIR}"
cp -f "${BUILD_WIN64}/NeximeTSF.dll"   "${OUT_DIR}/NeximeTSF.dll"
cp -f "${BUILD_WIN32}/NeximeTSF32.dll" "${OUT_DIR}/NeximeTSF32.dll"
if [[ "${BUILD_SERVER}" == "ON" ]]; then
    cp -f "${BUILD_WIN64}/NeximeServer.exe" "${OUT_DIR}/NeximeServer.exe"
fi
cp -f "${SCRIPT_DIR}/install.ps1"   "${OUT_DIR}/install.ps1"
cp -f "${SCRIPT_DIR}/uninstall.ps1" "${OUT_DIR}/uninstall.ps1"

if [[ -n "${STAGE_DATA_DIR}" && -d "${STAGE_DATA_DIR}" ]]; then
    mkdir -p "${OUT_DIR}/data"
    for f in rime_base_words.sqlite pinyin_lexicon.sqlite single_chars.json custom_phrases.json typo_graph.json; do
        if [[ -f "${STAGE_DATA_DIR}/${f}" ]]; then
            cp -f "${STAGE_DATA_DIR}/${f}" "${OUT_DIR}/data/${f}"
        fi
    done
fi

echo "==> Windows build complete! Staged artifacts:"
ls -lh "${OUT_DIR}"
