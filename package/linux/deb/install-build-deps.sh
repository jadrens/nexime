#!/usr/bin/env bash
set -euo pipefail

. /etc/os-release
if [[ ${VERSION_CODENAME:-} == noble ]]; then
  layer_deps=(extra-cmake-modules libxkbcommon-dev patchelf qt6-base-private-dev
              qt6-declarative-dev qt6-wayland qt6-wayland-dev qt6-wayland-dev-tools qt6-wayland-private-dev)
else
  layer_deps=(liblayershellqtinterface-dev)
fi

apt-get update
apt-get install -y --no-install-recommends \
  build-essential ca-certificates cmake curl dpkg-dev fcitx5-modules-dev \
  libfcitx5core-dev libfcitx5utils-dev libsqlite3-dev libwayland-dev ninja-build \
  nlohmann-json3-dev pkg-config qt6-base-dev qt6-webengine-dev wayland-protocols \
  "${layer_deps[@]}"
