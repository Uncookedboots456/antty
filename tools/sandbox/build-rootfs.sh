#!/usr/bin/env bash
# 生成 APK 自带的 Linux 环境:app/src/main/assets/runtime/rootfs.tar.xz
#
# 第一版用 Alpine 的最小根文件系统(musl,约 4 MB),和 Mika 一样随 APK 离线发布,先把地基跑通。
# 之后换 Debian(glibc)时,把这个脚本换成下载 Debian rootfs 的版本即可,App 侧代码不用大改。
#
# 用法:tools/sandbox/build-rootfs.sh [版本号]       例如 3.22.2
#   第一次运行会按官方 .sha256 校验并把结果写进 rootfs.lock;之后都按 rootfs.lock 里钉住的值校验。
#   换版本后记得改 RootfsInstaller.BUNDLED_VERSION,已安装的设备才会重新解压。
#
# 需要:curl、tar(GNU)、xz、sha256sum
set -euo pipefail

VERSION="${1:-3.22.2}"
SERIES="v${VERSION%.*}"
NAME="alpine-minirootfs-$VERSION-aarch64.tar.gz"
URL="https://dl-cdn.alpinelinux.org/alpine/$SERIES/releases/aarch64/$NAME"

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
LOCK="$ROOT/tools/sandbox/rootfs.lock"
WORK="$ROOT/build/rootfs"
OUT="$ROOT/app/src/main/assets/runtime/rootfs.tar.xz"

mkdir -p "$WORK"
cd "$WORK"

curl -fsSL --proto '=https' -o "$NAME" "$URL"

pinned="$(awk -v n="$NAME" '$1==n{print $2}' "$LOCK" 2>/dev/null || true)"
if [ -z "$pinned" ]; then
	curl -fsSL --proto '=https' -o "$NAME.sha256" "$URL.sha256"
	pinned="$(cut -d' ' -f1 "$NAME.sha256")"
	echo "$NAME $pinned" >> "$LOCK"
	echo "已把 $NAME 的 SHA-256 钉进 rootfs.lock,请连同提交。"
fi
actual="$(sha256sum "$NAME" | cut -d' ' -f1)"
[ "$actual" = "$pinned" ] || { echo "SHA-256 不一致:$actual(期望 $pinned)" >&2; exit 1; }

rm -rf tree && mkdir tree
tar -xzf "$NAME" -C tree
# 设备文件在 proot 下用不上,解压时也建不出来,先删掉
find tree/dev -mindepth 1 -delete 2>/dev/null || true

mkdir -p "$(dirname "$OUT")"
tar --numeric-owner --owner=0 --group=0 --sort=name --mtime='2026-01-01' -C tree -cf - . | xz -9e -T0 > "$OUT"
echo "生成 $OUT($(du -h "$OUT" | cut -f1))"
echo "别忘了:换了版本就改 RootfsInstaller.BUNDLED_VERSION"
