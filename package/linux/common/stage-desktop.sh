#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/../../.." && pwd)
dest=${1:?Usage: stage-desktop.sh DESTDIR BUILD_DIR FCITX_ADDON_DIR}
build=${2:?Pass the build directory}
addon_dir=${3:?Pass the Fcitx addon directory}
app="$dest/usr/lib/nexime"
units="$dest/usr/lib/systemd/user"

install -Dm755 "$build/bridge/libnexime.so" "$dest$addon_dir/libnexime.so"
install -Dm755 "$build/overlay/nexime-overlay" "$dest/usr/bin/nexime-overlay"
install -Dm755 "$build/daemon/qwen-pinyin-daemon" "$dest/usr/bin/qwen-pinyin-daemon"
install -Dm755 "$root/package/linux/common/nexime-cli" "$dest/usr/bin/nexime-cli"
install -Dm755 "$root/package/linux/common/nexime-download-model" "$dest/usr/bin/nexime-download-model"
install -Dm644 "$root/desktop/linux/fcitx5-bridge/data/nexime-addon.conf" "$dest/usr/share/fcitx5/addon/nexime.conf"
install -Dm644 "$root/desktop/linux/fcitx5-bridge/data/nexime-im.conf" "$dest/usr/share/fcitx5/inputmethod/nexime.conf"

install -Dm644 "$root/package.json" "$app/package.json"
install -Dm644 "$root/desktop/linux/nexime-cli.ts" "$app/desktop/linux/nexime-cli.ts"
install -Dm644 "$root/package/dicts/build_dicts.ts" "$app/package/dicts/build_dicts.ts"
install -d "$app/scripts" "$app/packages"
ln -s ../desktop/linux/nexime-cli.ts "$app/scripts/nexime-cli.ts"
ln -s ../package/dicts "$app/scripts/dicts"
for workspace in core/runtime package/sdk; do
  install -Dm644 "$root/$workspace/package.json" "$app/$workspace/package.json"
  cp -R "$root/$workspace/src" "$app/$workspace/"
done
ln -s ../core/runtime "$app/packages/core"
ln -s ../package/sdk "$app/packages/sdk"
install -Dm644 "$root/core/runtime/data/ja_kanji_dict.tsv" "$app/core/runtime/data/ja_kanji_dict.tsv"
install -d "$app/node_modules/@nexime" "$app/desktop/panel-ui" "$units"
ln -s ../../package/sdk "$app/node_modules/@nexime/sdk"
cp -R "$root/desktop/panel-ui/dist" "$app/desktop/panel-ui/"
ln -s desktop/panel-ui "$app/panel-ui"

for unit in nexime-core nexime-overlay qwen-pinyin-daemon; do
  sed -e 's|@NEXIME_ROOT@/desktop/linux/wayland-overlay/build/|/usr/bin/|g' \
    -e 's|@NEXIME_ROOT@/desktop/linux/daemon/cpp/build/|/usr/bin/|g' \
    -e 's|@NEXIME_ROOT@|/usr/lib/nexime|g' \
    -e 's|@BUN_BIN@|/usr/bin/env bun|g' \
    "$root/desktop/linux/systemd/$unit.service.in" > "$units/$unit.service"
done

if [[ -n $(find "$dest" -iname '*.gguf' -print -quit) ]]; then
  echo "Refusing to package GGUF weights" >&2
  exit 1
fi
