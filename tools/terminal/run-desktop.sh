#!/usr/bin/env bash
# 运行新终端引擎的桌面沙盒（native/crates/antty-desktop）：在 WSLg / Linux 桌面开窗口跑你的 shell，
# 和 Android 用同一套内核和渲染器，用来调渲染和光标动画。快捷键和环境变量见 antty-desktop/src/main.rs 开头。
#
# 用法：tools/terminal/run-desktop.sh [传给沙盒的参数...]
#   例：ANTTY_SPRING=30,15,0.6,3.5 tools/terminal/run-desktop.sh
#
# WSL 的 Debian 默认没装 winit 走 X11 要的 libxkbcommon-x11（和它依赖的 libxcb-xkb）：
# 这里用 apt download 取到 build/desktop-libs，不装进系统、不要 sudo。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
[ -d "$HOME/.cargo/bin" ] && PATH="$HOME/.cargo/bin:$PATH"

"$ROOT/tools/terminal/build-libghostty.sh" host

if ! ldconfig -p 2>/dev/null | grep -q 'libxkbcommon-x11\.so'; then
	LIBS="$ROOT/build/desktop-libs"
	LIBDIR="$LIBS/root/usr/lib/x86_64-linux-gnu"
	if [ ! -e "$LIBDIR/libxkbcommon-x11.so" ]; then
		command -v apt >/dev/null || { echo "缺 libxkbcommon-x11，请用系统包管理器装上" >&2; exit 2; }
		mkdir -p "$LIBS/deb"
		(cd "$LIBS/deb" && apt download libxkbcommon-x11-0 libxcb-xkb1)
		for f in "$LIBS"/deb/*.deb; do dpkg -x "$f" "$LIBS/root"; done
		ln -sf libxkbcommon-x11.so.0 "$LIBDIR/libxkbcommon-x11.so"
	fi
	export LD_LIBRARY_PATH="$LIBDIR${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
fi

cd "$ROOT/native"
exec cargo run --release -p antty-desktop -- "$@"
