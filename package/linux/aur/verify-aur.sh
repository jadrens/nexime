#!/usr/bin/env bash
set -euo pipefail

package=${1:?Usage: verify-aur.sh BUILT_PACKAGE}
entries=$(bsdtar -tf "$package")
if grep -qi '\.gguf$' <<< "$entries"; then
  echo "Package contains GGUF weights" >&2
  exit 1
fi
for path in usr/lib/fcitx5/libnexime.so usr/bin/{nexime-overlay,qwen-pinyin-daemon,nexime-cli,nexime-download-model} \
    usr/share/fcitx5/{addon,inputmethod}/nexime.conf usr/lib/nexime/desktop/panel-ui/dist/panel.html \
    usr/lib/systemd/user/{nexime-core,nexime-overlay,qwen-pinyin-daemon}.service; do
  grep -Fx "$path" <<< "$entries"
done
