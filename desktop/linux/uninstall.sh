#!/usr/bin/env bash
set -euo pipefail

CONFIG_HOME="${XDG_CONFIG_HOME:-${HOME}/.config}"
DATA_HOME="${XDG_DATA_HOME:-${HOME}/.local/share}"

systemctl --user disable --now nexime-overlay.service 2>/dev/null || true
systemctl --user disable --now nexime-core.service 2>/dev/null || true
systemctl --user disable --now qwen-pinyin-daemon.service 2>/dev/null || true
rm -f "${CONFIG_HOME}/systemd/user/nexime-overlay.service" \
      "${CONFIG_HOME}/systemd/user/nexime-core.service" \
      "${CONFIG_HOME}/systemd/user/qwen-pinyin-daemon.service"
systemctl --user daemon-reload 2>/dev/null || true

sudo rm -f /usr/lib/fcitx5/libnexime.so \
           /usr/share/fcitx5/addon/nexime.conf \
           /usr/share/fcitx5/inputmethod/nexime.conf

if [ -f "${DATA_HOME}/nexime/backups/fcitx5-profile.bak" ]; then
  cp -a "${DATA_HOME}/nexime/backups/fcitx5-profile.bak" "${CONFIG_HOME}/fcitx5/profile"
fi

busctl --user call org.fcitx.Fcitx5 /controller org.fcitx.Fcitx.Controller1 CheckUpdate 2>/dev/null || true
busctl --user call org.fcitx.Fcitx5 /controller org.fcitx.Fcitx.Controller1 Refresh 2>/dev/null || true

echo "Uninstalled Nexime services and fcitx5 bridge."
