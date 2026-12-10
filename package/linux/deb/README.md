# Build the Debian package

Build on the target distro (Ubuntu 24.04 or 26.04, or Debian 13) so the
package links to matching system libraries. Install [Bun](https://bun.sh/docs/installation),
then run these commands from the repository root:

```bash
sudo bash package/linux/deb/install-build-deps.sh
cores=$(nproc)
systemd-run --user --scope -p "CPUQuota=$((cores * 80))%" \
  -p MemoryHigh=75% -p MemoryMax=80% bash package/linux/deb/build-deb.sh
```

The package and its SHA-256 checksum are written to `dist/`. Pass a different
output directory as the first argument or set `NEXIME_VERSION` to override
the project version.

Ubuntu 24.04 includes Qt 6.4 but only a Qt 5 layer-shell-qt package.
NexIME builds and ships a private Qt 6 library/plugin from the upstream
[layer-shell-qt 5.27.11 source](https://github.com/KDE/layer-shell-qt/tree/v5.27.11)
in that package. The other distros use their system Qt 6 layer-shell-qt.
The daemon statically links a pinned CPU build of
[llama.cpp](https://github.com/ggml-org/llama.cpp/tree/a9760f8203f648e68aa1abcbcad3529857278070);
neither distribution packages GGUF weights.
