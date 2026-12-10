#!/usr/bin/env bash
set -euo pipefail

deb=$(realpath "${1:?Usage: verify-deb.sh INSTALLED_DEB}")
entries=$(dpkg-deb --contents "$deb")
if grep -qi '\.gguf$' <<< "$entries"; then
  echo "Package contains GGUF weights" >&2
  exit 1
fi
(cd "$(dirname "$deb")" && sha256sum --check "$(basename "$deb").sha256")

addon=$(dpkg-query -L nexime | awk '/\/fcitx5\/libnexime\.so$/ {print}')
test -n "$addon"
elfs=("$addon" /usr/bin/nexime-overlay /usr/bin/qwen-pinyin-daemon)
private_plugin=/usr/lib/nexime/qt-plugins/wayland-shell-integration/liblayer-shell.so
if [[ -e $private_plugin ]]; then
  elfs+=("$private_plugin")
fi
for elf in "${elfs[@]}"; do
  deps=$(ldd "$elf")
  printf '%s\n%s\n' "$elf" "$deps"
  if [[ $deps == *'not found'* ]]; then
    exit 1
  fi
done

for path in /usr/share/fcitx5/{addon,inputmethod}/nexime.conf \
    /usr/lib/systemd/user/{nexime-core,nexime-overlay,qwen-pinyin-daemon}.service \
    /usr/lib/nexime/panel-ui/dist/panel.html; do
  test -s "$path"
  printf 'Installed: %s\n' "$path"
done
nexime-cli --help
doctor=$(nexime-cli doctor)
grep -F "[ OK ] fcitx5 Bridge Addon" <<< "$doctor"
if output=$(qwen-pinyin-daemon --help 2>&1) || [[ $output != 'Unknown flag: --help' ]]; then
  printf 'Unexpected Qwen daemon response: %s\n' "$output" >&2
  exit 1
fi
echo "Installed Qwen daemon reached argument parsing"
nexime-download-model --help

work=$(mktemp -d)
trap 'if [[ -n ${core_pid:-} ]]; then kill "$core_pid" 2>/dev/null || true; wait "$core_pid" || true; fi; rm -rf -- "$work"' EXIT
export HOME="$work" XDG_RUNTIME_DIR="$work" XDG_CONFIG_HOME="$work/config" XDG_DATA_HOME="$work/data"
bun run /usr/lib/nexime/packages/core/src/main.ts --socket "$work/core.sock" --port 18990 > "$work/core.log" 2>&1 &
core_pid=$!
for ((attempt=0; attempt<30; ++attempt)); do
  if [[ -S $work/core.sock ]] && curl --silent --fail http://127.0.0.1:18990/panel -o "$work/panel.html"; then
    cmp /usr/lib/nexime/panel-ui/dist/panel.html "$work/panel.html"
    echo "Installed Bun core served the packaged panel"
    exit 0
  fi
  if ! kill -0 "$core_pid" 2>/dev/null; then
    break
  fi
  sleep 1
done
cat "$work/core.log" >&2
exit 1
