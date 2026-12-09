#!/usr/bin/env bash
# 生成 APK 自带的 Linux 环境：app/src/main/assets/runtime/rootfs.tar.xz
#
# 环境是 Debian 13（trixie）slim，arm64，glibc。来源是 Debian 官方 Docker 镜像的构建产物
# （debuerreotype 生成，可复现）：github.com/debuerreotype/docker-debian-artifacts 的 dist-arm64v8 分支，
# 取 trixie/slim/oci 里的 OCI 镜像（index.json → image-manifest.json → rootfs.tar.gz）。
# 和之前的 Alpine 一样随 APK 离线发布，首次启动由 RootfsInstaller 解压。
#
# 用法：tools/sandbox/build-rootfs.sh [提交]
#   不带参数：按 rootfs.lock 里钉住的提交和 SHA-256 下载、校验。lock 里还没有提交时，
#            用 GitHub API 查 dist-arm64v8 当前的提交，把提交和层的摘要一起写进 rootfs.lock。
#   带提交：换到这个提交，重新钉进 rootfs.lock（用来升级 Debian 小版本）。
#   换了 rootfs 后记得改 RootfsInstaller.BUNDLED_VERSION，已安装的设备才会重新解压。
#
# 校验链：index.json 里清单的摘要 = image-manifest.json 的 SHA-256；
#        清单里唯一一层的摘要 = rootfs.tar.gz 的 SHA-256 = rootfs.lock 里钉住的值。
#
# 需要：curl、jq、tar（GNU）、gzip、xz、sha256sum。不需要 root。
set -euo pipefail

REPO="debuerreotype/docker-debian-artifacts"
BRANCH="dist-arm64v8"
SUITE_PATH="trixie/slim"

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
LOCK="$ROOT/tools/sandbox/rootfs.lock"
WORK="$ROOT/build/rootfs"
OUT="$ROOT/app/src/main/assets/runtime/rootfs.tar.xz"

die() { echo "build-rootfs: $*" >&2; exit 1; }
fetch() { curl -fsSL --proto '=https' --tlsv1.2 --retry 3 -o "$2" "$1"; }
lock_get() { awk -v k="$1" '$1==k{print $2}' "$LOCK" 2>/dev/null || true; }
sha() { sha256sum "$1" | cut -d' ' -f1; }

# ---------- 定提交 ----------
COMMIT="${1:-}"
LOCKED_COMMIT="$(lock_get commit)"
LOCKED_LAYER="$(lock_get layer)"
if [ -z "$COMMIT" ]; then
	COMMIT="$LOCKED_COMMIT"
	if [ -z "$COMMIT" ]; then
		COMMIT="$(curl -fsSL --proto '=https' "https://api.github.com/repos/$REPO/commits/$BRANCH" | jq -r .sha)"
		echo "rootfs.lock 里没有提交，用 $BRANCH 当前的提交 $COMMIT"
	fi
fi
[[ "$COMMIT" =~ ^[0-9a-f]{40}$ ]] || die "提交必须是完整的 40 位 SHA-1：$COMMIT"
# 换了提交就重新钉，不沿用旧的层摘要
[ "$COMMIT" = "$LOCKED_COMMIT" ] || LOCKED_LAYER=""

BASE="https://raw.githubusercontent.com/$REPO/$COMMIT/$SUITE_PATH"

rm -rf "$WORK" && mkdir -p "$WORK/dl"
cd "$WORK/dl"
fetch "$BASE/oci/index.json" index.json
fetch "$BASE/oci/blobs/image-manifest.json" image-manifest.json
fetch "$BASE/rootfs.debian_version" debian_version
fetch "$BASE/rootfs.debuerreotype-epoch" epoch
fetch "$BASE/oci/blobs/rootfs.tar.gz" rootfs.tar.gz

# ---------- 校验 ----------
[ "$(jq '.manifests | length' index.json)" = 1 ] || die "index.json 里应该只有一个清单"
[ "$(jq -r '.manifests[0].platform.architecture' index.json)" = arm64 ] || die "不是 arm64 镜像"
MANIFEST_DIGEST="$(jq -r '.manifests[0].digest' index.json)"
[ "sha256:$(sha image-manifest.json)" = "$MANIFEST_DIGEST" ] || die "image-manifest.json 和 index.json 里的摘要不一致"
[ "$(jq '.layers | length' image-manifest.json)" = 1 ] || die "清单里应该只有一层"
LAYER="$(jq -r '.layers[0].digest' image-manifest.json)"
[ "sha256:$(sha rootfs.tar.gz)" = "$LAYER" ] || die "rootfs.tar.gz 的 SHA-256 和清单里的层摘要不一致"
if [ -n "$LOCKED_LAYER" ]; then
	[ "$LAYER" = "$LOCKED_LAYER" ] || die "层摘要 $LAYER 和 rootfs.lock 里钉住的 $LOCKED_LAYER 不一致"
fi

DEBIAN_VERSION="$(tr -d '[:space:]' < debian_version)"
EPOCH="$(tr -d '[:space:]' < epoch)"
[[ "$DEBIAN_VERSION" =~ ^13(\.[0-9]+)?$ ]] || die "不是 Debian 13：$DEBIAN_VERSION"
[[ "$EPOCH" =~ ^[0-9]+$ ]] || die "debuerreotype-epoch 不是数字：$EPOCH"

if [ -z "$LOCKED_LAYER" ]; then
	cat > "$LOCK" <<-EOF
	# Debian 13 (trixie) slim arm64 的根文件系统，由 tools/sandbox/build-rootfs.sh 写入，请连同提交。
	# 来源：https://github.com/$REPO 分支 $BRANCH 的 $SUITE_PATH/oci
	repo $REPO
	path $SUITE_PATH
	commit $COMMIT
	layer $LAYER
	debian_version $DEBIAN_VERSION
	debuerreotype-epoch $EPOCH
	EOF
	echo "已把提交 $COMMIT 和层摘要钉进 rootfs.lock，请连同提交。"
fi

# ---------- 解压（不需要 root）----------
# 设备文件普通用户建不出来，proot 下也用不上（/dev 由 ProotCommand 按需绑进来）；属主一律不保留，
# 设备上解压出来都是 App 的 uid。权限位保留（-p），tar 会在最后才设目录权限，只读目录不碍事。
cd "$WORK"
mkdir tree
tar -xzpf dl/rootfs.tar.gz -C tree --no-same-owner --exclude='./dev/*' --exclude='dev/*'
find tree/dev -mindepth 1 -delete 2>/dev/null || true

# ---------- 检查 ----------
# 这里不改 rootfs 的内容：resolv.conf、apt 设置、su/adb 小脚本、dpkg 转移等都由 RootfsInstaller 在设备上
# 解压时写（那边有 JVM 单元测试，换 rootfs 也不会漏）。这里只检查它依赖的前提。
#
# su 必须全部经过桥接（CLAUDE.md「安全底线」2）：RootfsInstaller 把 Debian 的 /usr/bin/su 用 dpkg 本地转移
# 改名成 su.distrib，再在原处放转给 antty 的小脚本（RootfsInstaller.DIVERTED）。这里确认 su 只在这个位置，
# 出现新位置就停下，免得升级 Debian 后多出一条绕过桥接的路径。
# （只看可执行文件和符号链接；/etc/pam.d/su、补全脚本这类同名文件不算。）
SU_PATHS="$(cd tree && find . \( -name su -o -name 'su.*' -o -name sudo -o -name doas \) \( -type l -o -type f -perm /111 \) \
	| sed 's|^\./||' | sort | tr '\n' ' ')"
[ "$SU_PATHS" = "usr/bin/su " ] || die "su 的位置和 RootfsInstaller.DIVERTED 不一致：$SU_PATHS"
[ -L tree/bin ] && [ "$(readlink tree/bin)" = usr/bin ] || die "不是 merged-usr（bin 应该是指向 usr/bin 的符号链接）"
[ -x tree/bin/bash ] || die "没有 /bin/bash"

# ---------- 打包 ----------
# 时间戳统一用 debuerreotype 的 epoch，按名字排序、属主归零，同一提交每次得到同样的文件。
# xz 字典 16 MiB：设备上用 Java 解压，字典整块放在堆里，-9 的 64 MiB 在小内存手机上太大，体积只差一点。
mkdir -p "$(dirname "$OUT")"
tar --numeric-owner --owner=0 --group=0 --sort=name --mtime="@$EPOCH" --format=gnu -C tree -cf - . \
	| xz -T1 --lzma2=preset=9e,dict=16MiB > "$OUT"

echo "Debian $DEBIAN_VERSION（提交 ${COMMIT:0:12}）"
echo "生成 $OUT（$(du -h "$OUT" | cut -f1)，解开后 $(du -sh tree | cut -f1)）"
echo "BUNDLED_VERSION 应为 debian-$DEBIAN_VERSION-<修订号>，换了 rootfs 就改 RootfsInstaller.BUNDLED_VERSION"
