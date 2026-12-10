#!/usr/bin/env bash
set -euo pipefail

BASE="$(cd "$(dirname "$0")/../.." && pwd)"
BUN_BIN="$(command -v bun || echo /usr/bin/bun)"

BRIDGE_SO="${BASE}/desktop/linux/fcitx5-bridge/build/libnexime.so"
ADDON_CONF="${BASE}/desktop/linux/fcitx5-bridge/data/nexime-addon.conf"
IM_CONF="${BASE}/desktop/linux/fcitx5-bridge/data/nexime-im.conf"
OVERLAY_BIN="${BASE}/desktop/linux/wayland-overlay/build/nexime-overlay"
DAEMON_BIN="${BASE}/desktop/linux/daemon/cpp/build/qwen-pinyin-daemon"
CORE_ENTRY="${BASE}/core/runtime/src/main.ts"

for f in "$BRIDGE_SO" "$ADDON_CONF" "$IM_CONF" "$OVERLAY_BIN" "$CORE_ENTRY"; do
  if [ ! -e "$f" ]; then
    echo "[ERROR] Missing required build artifact: $f" >&2
    exit 1
  fi
done

DATA_HOME="${XDG_DATA_HOME:-${HOME}/.local/share}"
CONFIG_HOME="${XDG_CONFIG_HOME:-${HOME}/.config}"
BACKUP_DIR="${DATA_HOME}/nexime/backups"

mkdir -p "$BACKUP_DIR"
if [ -f "${CONFIG_HOME}/fcitx5/profile" ] && [ ! -f "${BACKUP_DIR}/fcitx5-profile.bak" ]; then
  cp -a "${CONFIG_HOME}/fcitx5/profile" "${BACKUP_DIR}/fcitx5-profile.bak"
fi

render_unit() {
  local src="$1"
  local dst="$2"
  sed \
    -e "s|@NEXIME_ROOT@|${BASE}|g" \
    -e "s|@BUN_BIN@|${BUN_BIN}|g" \
    "$src" > "$dst"
}

SYSTEMD_USER_DIR="${CONFIG_HOME}/systemd/user"
mkdir -p "$SYSTEMD_USER_DIR"

render_unit "${BASE}/desktop/linux/systemd/nexime-core.service.in" "${SYSTEMD_USER_DIR}/nexime-core.service"
render_unit "${BASE}/desktop/linux/systemd/nexime-overlay.service.in" "${SYSTEMD_USER_DIR}/nexime-overlay.service"

if [ -x "$DAEMON_BIN" ]; then
  render_unit "${BASE}/desktop/linux/systemd/qwen-pinyin-daemon.service.in" "${SYSTEMD_USER_DIR}/qwen-pinyin-daemon.service"
fi

systemctl --user daemon-reload
systemctl --user enable --now qwen-pinyin-daemon.service 2>/dev/null || systemctl --user start qwen-pinyin-daemon.service || true
systemctl --user enable --now nexime-core.service
systemctl --user enable --now nexime-overlay.service

# Remove legacy prototype qwenpinyin frontend descriptors if present
sudo rm -f /usr/lib/fcitx5/libqwenpinyin.so \
           /usr/share/fcitx5/addon/qwenpinyin.conf \
           /usr/share/fcitx5/inputmethod/qwenpinyin.conf

# Install fcitx5 thin bridge addon
sudo install -m 755 "$BRIDGE_SO" /usr/lib/fcitx5/libnexime.so
sudo install -m 644 "$ADDON_CONF" /usr/share/fcitx5/addon/nexime.conf
sudo install -m 644 "$IM_CONF" /usr/share/fcitx5/inputmethod/nexime.conf

# Register nexime in fcitx5 Default group while preserving DefaultIM=rime
busctl --user call org.fcitx.Fcitx5 /controller org.fcitx.Fcitx.Controller1 CheckUpdate >/dev/null 2>&1 || true
busctl --user call org.fcitx.Fcitx5 /controller org.fcitx.Fcitx.Controller1 Refresh >/dev/null 2>&1 || true
busctl --user call org.fcitx.Fcitx5 /controller org.fcitx.Fcitx.Controller1 \
  SetInputMethodGroupInfo ssa\(ss\) "Default" "us" 4 "keyboard-us" "" "mozc" "" "rime" "" "nexime" "" >/dev/null 2>&1 || true
busctl --user call org.fcitx.Fcitx5 /controller org.fcitx.Fcitx.Controller1 Save >/dev/null 2>&1 || true

echo "Installed nexime-core.service, nexime-overlay.service, and /usr/lib/fcitx5/libnexime.so"
