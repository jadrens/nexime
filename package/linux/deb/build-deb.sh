#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/../../.." && pwd)
out=$(realpath -m "${1:-$root/dist}")
version=${NEXIME_VERSION:-$(bun -p 'require(process.argv[1]).version' "$root/package.json")}
dpkg --validate-version "$version"
arch=$(dpkg --print-architecture)
multiarch=$(dpkg-architecture -qDEB_HOST_MULTIARCH)
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
stage="$work/stage"
build="$work/build"
jobs=${NEXIME_JOBS:-$(($(nproc) * 8 / 10))}
(( jobs > 0 )) || jobs=1

download_source() {
  local url=$1 checksum=$2
  curl --fail --silent --show-error --location --retry 3 --output "$work/source.tar.gz" "$url"
  printf '%s  %s\n' "$checksum" "$work/source.tar.gz" | sha256sum --check
  tar -xzf "$work/source.tar.gz" -C "$work"
}

mkdir -p "$work/source"
tar -C "$root" --exclude=node_modules --exclude=desktop/panel-ui/dist --exclude=build \
  -cf - package.json bun.lock LICENSE core desktop/panel-ui desktop/linux package/dicts package/sdk package/linux/common |
  tar -C "$work/source" -xf -

layer_dep=layer-shell-qt
. /etc/os-release
if [[ ${VERSION_CODENAME:-} == noble ]]; then
  layer_version=5.27.11
  download_source "https://codeload.github.com/KDE/layer-shell-qt/tar.gz/refs/tags/v$layer_version" \
    8ff8006c50206eb1096d87deb041ab9c98cb6e0deb96b86e67f7ff5a2cff53b0
  layer_source="$work/layer-shell-qt-$layer_version"
  export NEXIME_LAYER_PREFIX="$work/layer-prefix"
  cmake -S "$layer_source" -B "$build/layer" -G Ninja -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_INSTALL_PREFIX="$NEXIME_LAYER_PREFIX" -DCMAKE_INSTALL_LIBDIR=lib \
    -DQT_MAJOR_VERSION=6 -DBUILD_TESTING=OFF
  cmake --build "$build/layer" --parallel "$jobs"
  cmake --install "$build/layer"
  layer_dep=
fi

llama_rev=a9760f8203f648e68aa1abcbcad3529857278070
download_source "https://codeload.github.com/ggml-org/llama.cpp/tar.gz/$llama_rev" \
  a939d23042e68687c3aac8af2ba6067acb8e55c2293d1204ec50c898f3a71892
llama_source="$work/llama.cpp-$llama_rev"
bash "$work/source/package/linux/common/build-desktop.sh" "$build" "$llama_source"
ctest --test-dir "$build/daemon" --output-on-failure

addon_dir=$(pkg-config --variable=addondir Fcitx5Core || true)
addon_dir=${addon_dir:-/usr/lib/$multiarch/fcitx5}
bash "$work/source/package/linux/common/stage-desktop.sh" "$stage" "$build" "$addon_dir"
install -Dm644 "$root/LICENSE" "$stage/usr/share/doc/nexime/copyright"
install -Dm644 "$llama_source/LICENSE" "$stage/usr/share/doc/nexime/llama.cpp-LICENSE"

elfs=("$stage$addon_dir/libnexime.so" "$stage/usr/bin/nexime-overlay" "$stage/usr/bin/qwen-pinyin-daemon")
private_libs=()
private_opts=()
if [[ -z $layer_dep ]]; then
  private_dir="$stage/usr/lib/nexime/layer"
  install -d "$private_dir"
  cp -a "$NEXIME_LAYER_PREFIX/lib/libLayerShellQtInterface.so."* "$private_dir/"
  plugin=$(find "$NEXIME_LAYER_PREFIX" -name liblayer-shell.so -print -quit)
  plugin_dir="$stage/usr/lib/nexime/qt-plugins/wayland-shell-integration"
  install -Dm755 "$plugin" "$plugin_dir/liblayer-shell.so"
  patchelf --set-rpath '$ORIGIN/../lib/nexime/layer' "$stage/usr/bin/nexime-overlay"
  patchelf --set-rpath '$ORIGIN/../../layer' "$plugin_dir/liblayer-shell.so"
  patchelf --remove-rpath "$private_dir/libLayerShellQtInterface.so.$layer_version"
  sed -i '/^Environment="QT_QPA_PLATFORM=/a Environment="QT_PLUGIN_PATH=/usr/lib/nexime/qt-plugins"' \
    "$stage/usr/lib/systemd/user/nexime-overlay.service"
  install -Dm644 "$layer_source/LICENSES/LGPL-3.0-or-later.txt" \
    "$stage/usr/share/doc/nexime/layer-shell-qt-LICENSE"
  elfs+=("$plugin_dir/liblayer-shell.so" "$private_dir/libLayerShellQtInterface.so.$layer_version")
  private_libs=("-l$private_dir")
  private_opts=(--ignore-missing-info)
fi

mkdir -p "$work/debian" "$stage/DEBIAN" "$out"
printf 'Source: nexime\n\nPackage: nexime\nArchitecture: any\n' > "$work/debian/control"
depends=$(cd "$work" && dpkg-shlibdeps -O "${private_opts[@]}" "${private_libs[@]}" "${elfs[@]}")
qt_dep=qt6-wayland
if [[ -z $layer_dep ]]; then
  qt_version=$(dpkg-query -W -f='${Version}' libqt6waylandclient6)
  qt_abi=${qt_version%-*}
  qt_next_patch="${qt_abi%.*}.$((${qt_abi##*.} + 1))"
  qt_dep+=", libqt6waylandclient6 (>= $qt_abi), libqt6waylandclient6 (<< $qt_next_patch~)"
fi
cat > "$stage/DEBIAN/control" <<EOF
Package: nexime
Version: $version
Section: utils
Priority: optional
Architecture: $arch
Maintainer: NexIME contributors <jadrens@users.noreply.github.com>
Homepage: https://github.com/jadrens/nexime
Installed-Size: $(du -sk "$stage/usr" | cut -f1)
Depends: bash, fcitx5, fcitx5-modules, systemd, $qt_dep${layer_dep:+, $layer_dep}, ${depends#shlibs:Depends=}
Recommends: fcitx5-config-qt
Suggests: curl, ca-certificates
Description: NexIME Fcitx5 input method for Wayland
 Extensible input-method core, rich candidate overlay, and local Qwen Pinyin
 daemon. Install Bun separately; optional GGUF weights are not included.
EOF
install -m755 "$root/package/linux/deb/postinst" "$root/package/linux/deb/prerm" "$stage/DEBIAN/"

name="nexime_${version#*:}_${arch}.deb"
dpkg-deb --root-owner-group --threads-max="$jobs" --build "$stage" "$out/$name"
(cd "$out" && sha256sum "$name" > "$name.sha256")
