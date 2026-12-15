#!/usr/bin/env bash
# 编译新终端引擎 libantty_engine.so（Rust + 静态链接的 libghostty-vt）和桥接起命令用的 libantty_host.so，放进 <输出目录>/arm64-v8a/。
# Gradle 的 buildEngine 任务调用它，输出目录在 app/build 下，并进 jniLibs，不进仓库。
#
# 用法：tools/terminal/build-engine.sh <输出目录>
# 需要：rustup（native/rust-toolchain.toml 钉了版本和安卓目标）、cargo-ndk（cargo install cargo-ndk）、NDK 28.2.13676358。
set -euo pipefail

NDK_VERSION=28.2.13676358
ANDROID_API=29

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
OUT="${1:?usage: $0 <输出目录>}"

# Gradle 守护进程不一定带着登录 shell 的 PATH
[ -d "$HOME/.cargo/bin" ] && PATH="$HOME/.cargo/bin:$PATH"
command -v cargo >/dev/null || { echo "找不到 cargo：先装 rustup（https://rustup.rs）" >&2; exit 2; }
cargo ndk --version >/dev/null 2>&1 || { echo "找不到 cargo-ndk：cargo install cargo-ndk" >&2; exit 2; }

export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/Android/Sdk}/ndk/$NDK_VERSION}"

"$ROOT/tools/terminal/build-libghostty.sh" android

mkdir -p "$OUT"
cd "$ROOT/native"
cargo ndk -t arm64-v8a -P "$ANDROID_API" -o "$OUT" build --release --locked -p antty-android -p antty-host
