#!/usr/bin/env bash
# 从 libghostty-vt 的头文件生成 Rust 绑定 native/crates/ghostty-vt-sys/src/bindings.rs，结果提交进仓库，
# 日常编译不需要 libclang。换 libghostty-vt 版本后运行一次，再跑 cargo test（绑定里带结构体布局检查）。
#
# 需要：bindgen（cargo install bindgen-cli）、libclang（找不到时设 LIBCLANG_PATH），
# 以及先跑过 tools/terminal/build-libghostty.sh host。
#
# 枚举用 newtype（GhosttyResult(c_int) 加关联常量），不用 Rust enum：
# 库升级后可能返回我们不认识的值，Rust enum 收到未知值是未定义行为。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
INC="${1:-$ROOT/build/terminal/libghostty-vt/host/include}"
OUT="$ROOT/native/crates/ghostty-vt-sys/src/bindings.rs"
VERSION="$(awk '$1=="libghostty-vt"{print $2; exit}' "$ROOT/tools/terminal/libghostty.lock")"

[ -f "$INC/ghostty/vt.h" ] || { echo "找不到 $INC/ghostty/vt.h，先运行 tools/terminal/build-libghostty.sh host" >&2; exit 2; }
if [ -z "${LIBCLANG_PATH:-}" ]; then
	for d in /usr/lib/llvm-*/lib; do [ -d "$d" ] && export LIBCLANG_PATH="$d"; done
fi

tmp="$(mktemp)"
trap 'rm -f "$tmp"' EXIT
bindgen "$INC/ghostty/vt.h" \
	--allowlist-function 'ghostty_.*' \
	--allowlist-type 'Ghostty.*' \
	--allowlist-var 'GHOSTTY_.*' \
	--default-enum-style=newtype \
	--use-core \
	--no-doc-comments \
	--raw-line "// 由 tools/terminal/gen-bindings.sh 从 libghostty-vt $VERSION 的头文件生成，不要手改。" \
	-o "$tmp" \
	-- -std=c23 -DGHOSTTY_STATIC -I"$INC"
mv "$tmp" "$OUT"
trap - EXIT
echo "已生成 $OUT（$(grep -c 'pub fn ghostty_' "$OUT") 个函数）"
