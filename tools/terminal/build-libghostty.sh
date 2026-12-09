#!/usr/bin/env bash
# 编译新终端引擎的内核 libghostty-vt（MIT），产物放在 build/terminal/libghostty-vt/<目标>/（lib/ 和 include/），不进仓库。
# 按 tools/terminal/libghostty.lock 下载 Zig 和源码包，核对 SHA-256 和 minisign 签名，全程离线编译（--system 指向官方的依赖包）。
# 已经编过、锁文件也没变时直接跳过。
#
# 用法：tools/terminal/build-libghostty.sh [android] [host]   （默认两个都编）
#   android  aarch64-linux-android，API 29（和 minSdk 一致），16 KB 页对齐由 libghostty 的构建自己处理
#   host     本机 x86_64-linux-gnu，给桌面沙盒和 cargo test 用
#
# 需要：Linux x86_64 主机、curl、sha256sum、python3；编 android 还要 ANDROID_NDK_HOME（或 ANDROID_HOME 下的 ndk/28.2.13676358）。
set -euo pipefail

NDK_VERSION=28.2.13676358
ANDROID_API=29

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
LOCK="$ROOT/tools/terminal/libghostty.lock"
WORK="$ROOT/build/terminal"
VERIFY="$ROOT/tools/minisign-verify.py"

[ "$(uname -s)-$(uname -m)" = "Linux-x86_64" ] || { echo "只支持 Linux x86_64 主机（锁文件里钉的是这个平台的 Zig）" >&2; exit 2; }

targets=("$@")
[ ${#targets[@]} -gt 0 ] || targets=(android host)
for t in "${targets[@]}"; do
	case "$t" in android|host) ;; *) echo "usage: $0 [android] [host]" >&2; exit 2 ;; esac
done

lock_field() { awk -v n="$1" -v f="$2" '$1==n{print $f; exit}' "$LOCK"; }
lock_key() { awk -v n="$1" '$1=="key" && $2==n{print $4; exit}' "$LOCK"; }

# 下载一个锁文件条目，核对 SHA-256 和签名，输出本地路径
fetch() {
	local name="$1" url sum key file
	url="$(lock_field "$name" 3)"; sum="$(lock_field "$name" 4)"; key="$(lock_key "$name")"
	[ -n "$url" ] && [ -n "$sum" ] && [ -n "$key" ] || { echo "锁文件里缺 $name" >&2; exit 1; }
	case "$url" in https://*) ;; *) echo "只允许 https：$url" >&2; exit 1 ;; esac
	file="$WORK/dl/$(basename "$url")"
	mkdir -p "$WORK/dl"
	if [ ! -f "$file" ] || [ "$(sha256sum "$file" | cut -d' ' -f1)" != "$sum" ]; then
		echo "下载 $url" >&2
		curl -fsSL --proto '=https' --proto-redir '=https' -o "$file.tmp" "$url"
		curl -fsSL --proto '=https' --proto-redir '=https' -o "$file.minisig" "$url.minisig"
		# 签名只在下载时多一道保险；之后以锁文件里的 SHA-256 为准
		if [ "$(sha256sum "$file.tmp" | cut -d' ' -f1)" != "$sum" ] \
			|| ! python3 -I "$VERIFY" "$key" "$file.tmp" "$file.minisig" >&2; then
			echo "校验失败：$url" >&2; rm -f "$file.tmp" "$file.minisig"; exit 1
		fi
		mv "$file.tmp" "$file"
	fi
	if [ "$(sha256sum "$file" | cut -d' ' -f1)" != "$sum" ]; then
		echo "SHA-256 不符：$file" >&2; rm -f "$file"; exit 1
	fi
	echo "$file"
}

ZIG_VERSION="$(lock_field zig 2)"
LIB_VERSION="$(lock_field libghostty-vt 2)"
LOCK_SUM="$(sha256sum "$LOCK" | cut -d' ' -f1)"

zig_tar="$(fetch zig)"
src_tar="$(fetch libghostty-vt)"
deps_tar="$(fetch libghostty-vt-deps)"

ZIG_DIR="$WORK/zig-$ZIG_VERSION"
if [ ! -x "$ZIG_DIR/zig" ]; then
	rm -rf "$ZIG_DIR.tmp"; mkdir -p "$ZIG_DIR.tmp"
	tar -xJf "$zig_tar" -C "$ZIG_DIR.tmp" --strip-components=1
	rm -rf "$ZIG_DIR"; mv "$ZIG_DIR.tmp" "$ZIG_DIR"
fi
[ "$("$ZIG_DIR/zig" version)" = "$ZIG_VERSION" ] || { echo "Zig 版本不对" >&2; exit 1; }

SRC="$WORK/src"
if [ ! -f "$SRC/stamp" ] || [ "$(cat "$SRC/stamp")" != "$LOCK_SUM" ]; then
	rm -rf "$SRC"; mkdir -p "$SRC"
	tar -xzf "$src_tar" -C "$SRC"
	tar -xzf "$deps_tar" -C "$SRC"
	echo "$LOCK_SUM" > "$SRC/stamp"
fi
SRC_DIR="$SRC/libghostty-vt-$LIB_VERSION"
DEPS_DIR="$SRC/libghostty-vt-$LIB_VERSION-deps"

for t in "${targets[@]}"; do
	case "$t" in
		android) zt="aarch64-linux-android.$ANDROID_API" ;;
		host) zt="x86_64-linux-gnu" ;;
	esac
	out="$WORK/libghostty-vt/$t"
	if [ -f "$out/stamp" ] && [ "$(cat "$out/stamp")" = "$LOCK_SUM $zt" ]; then
		echo "libghostty-vt $LIB_VERSION ($t) 已是最新：$out" >&2
		continue
	fi
	if [ "$t" = android ]; then
		export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/Android/Sdk}/ndk/$NDK_VERSION}"
		rev="$(awk -F' *= *' '$1=="Pkg.Revision"{print $2}' "$ANDROID_NDK_HOME/source.properties" 2>/dev/null || true)"
		[ "$rev" = "$NDK_VERSION" ] || { echo "需要 NDK $NDK_VERSION：$ANDROID_NDK_HOME 是 '${rev:-没有}'" >&2; exit 2; }
	fi
	echo "编译 libghostty-vt $LIB_VERSION → $zt" >&2
	rm -rf "$out" "$WORK/zig-cache-$t"
	# 官方要求：编译时的 ZIG_GLOBAL_CACHE_DIR 必须是全新的空目录
	(cd "$SRC_DIR" && ZIG_GLOBAL_CACHE_DIR="$WORK/zig-cache-$t" "$ZIG_DIR/zig" build \
		--prefix "$out" --system "$DEPS_DIR" \
		-Doptimize=ReleaseFast -Dcpu=baseline -Dtarget="$zt" -Dstrip=true)
	rm -rf "$WORK/zig-cache-$t" "$SRC_DIR/.zig-cache"
	[ -f "$out/lib/libghostty-vt.a" ] || { echo "没有产出 libghostty-vt.a" >&2; exit 1; }
	echo "$LOCK_SUM $zt" > "$out/stamp"
done
