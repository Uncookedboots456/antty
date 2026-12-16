#!/usr/bin/env bash
# 生成 APK 自带的 Linux 环境：app/src/main/assets/runtime/rootfs.tar.xz
#
# 环境是 Debian 13（trixie）slim，arm64，glibc。来源是 Debian 官方 Docker 镜像的构建产物
# （debuerreotype 生成，可复现）：github.com/debuerreotype/docker-debian-artifacts 的 dist-arm64v8 分支，
# 取 trixie/slim/oci 里的 OCI 镜像（index.json → image-manifest.json → rootfs.tar.gz）。
# 和之前的 Alpine 一样随 APK 离线发布，首次启动由 RootfsInstaller 解压。
#
# antty 推荐版：在 slim 上加装 rootfs.lock 里 `packages` 列的包（ca-certificates、curl、unzip：
# Agent 的官方安装器都是 `curl … | bash`，bun 要 unzip），软件源钉到 snapshot.debian.org 上和 slim 同一时刻
# （`snapshot`，默认取 debuerreotype-epoch）。装包由 rootfs-layer.sh 在 `unshare -r` 里 chroot 进去做，
# arm64 程序经宿主 binfmt_misc 的 qemu-aarch64 跑（Debian 上装 qemu-user-binfmt；要带 F 标志）。
# 装出来的包和版本记在 rootfs.lock 的 `added` 行，再构建时核对，不一致就报错。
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
# 需要：curl、jq、tar（GNU）、gzip、xz、sha256sum、dpkg-query、unshare（util-linux）、qemu-user-binfmt。不需要 root。
set -euo pipefail
# 排序、比较一律按字节：rootfs.lock 里的顺序不随构建机的语言环境变
export LC_ALL=C

REPO="debuerreotype/docker-debian-artifacts"
BRANCH="dist-arm64v8"
SUITE_PATH="trixie/slim"

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
LOCK="$ROOT/tools/sandbox/rootfs.lock"
WORK="$ROOT/build/rootfs"
# 推荐版下载的索引和 .deb（快照不变就一直能用），放在 WORK 外面，重新构建时不清掉
APT_CACHE="$ROOT/build/rootfs-apt-cache"
OUT="$ROOT/app/src/main/assets/runtime/rootfs.tar.xz"

die() { echo "build-rootfs: $*" >&2; exit 1; }
fetch() { curl -fsSL --proto '=https' --tlsv1.2 --retry 3 -o "$2" "$1"; }
lock_get() { awk -v k="$1" '$1==k{print $2}' "$LOCK" 2>/dev/null || true; }
# 一行里 key 后面的全部内容（packages 有好几个）
lock_rest() { awk -v k="$1" '$1==k{$1=""; sub(/^ /, ""); print}' "$LOCK" 2>/dev/null || true; }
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
# 换了提交就重新钉，不沿用旧的层摘要和推荐版的快照、版本
LOCKED_SNAPSHOT="$(lock_get snapshot)"
LOCKED_ADDED="$(awk '$1=="added"{print $2, $3, $4}' "$LOCK" 2>/dev/null || true)"
PACKAGES="$(lock_rest packages)"
PACKAGES="${PACKAGES:-ca-certificates curl unzip}"
if [ "$COMMIT" != "$LOCKED_COMMIT" ]; then LOCKED_LAYER=""; LOCKED_SNAPSHOT=""; LOCKED_ADDED=""; fi

BASE="https://raw.githubusercontent.com/$REPO/$COMMIT/$SUITE_PATH"

# 上次下载的 rootfs.tar.gz 留着：摘要和这次的清单对得上就不重新下（下面照样整条链校验）
# 上次失败时树里可能留下没有写权限的目录（tar -p 原样解出的），先给自己加上权限再删
[ -d "$WORK/tree" ] && chmod -R u+rwX "$WORK/tree"
find "$WORK" -mindepth 1 -maxdepth 1 ! -name dl -exec rm -rf {} +
mkdir -p "$WORK/dl"
cd "$WORK/dl"
rm -f index.json image-manifest.json debian_version epoch
fetch "$BASE/oci/index.json" index.json
fetch "$BASE/oci/blobs/image-manifest.json" image-manifest.json
fetch "$BASE/rootfs.debian_version" debian_version
fetch "$BASE/rootfs.debuerreotype-epoch" epoch
WANT_LAYER="$(jq -r '.layers[0].digest' image-manifest.json)"
if [ ! -f rootfs.tar.gz ] || [ "sha256:$(sha rootfs.tar.gz)" != "$WANT_LAYER" ]; then
	rm -f rootfs.tar.gz
	fetch "$BASE/oci/blobs/rootfs.tar.gz" rootfs.tar.gz
fi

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


# ---------- 解压（不需要 root）----------
# 设备文件普通用户建不出来，proot 下也用不上（/dev 由 ProotCommand 按需绑进来）；属主一律不保留，
# 设备上解压出来都是 App 的 uid。权限位保留（-p），tar 会在最后才设目录权限，只读目录不碍事。
cd "$WORK"
mkdir tree
tar -xzpf dl/rootfs.tar.gz -C tree --no-same-owner --exclude='./dev/*' --exclude='dev/*'
find tree/dev -mindepth 1 -delete 2>/dev/null || true

# ---------- 检查 ----------
# 这里不改 rootfs 的内容，设备上也不改：su/adb 小脚本、profile、resolv.conf、apt 设置都由 App 生成在 /.antty 里、
# 开会话时用 proot 绑进去（AnttyOverlay）。环境里发行版自己的 su 只能切换 proot 里的假用户，碰不到宿主，
# 不需要在这里检查它的位置（安全靠桥接，不靠环境里的文件）。这里只检查运行依赖的前提。
[ -L tree/bin ] && [ "$(readlink tree/bin)" = usr/bin ] || die "不是 merged-usr（bin 应该是指向 usr/bin 的符号链接）"
[ -x tree/bin/bash ] || die "没有 /bin/bash"

# ---------- 推荐版：加装几个包 ----------
SNAPSHOT="${LOCKED_SNAPSHOT:-$(date -u -d "@$EPOCH" +%Y%m%dT%H%M%SZ)}"
BINFMT=/proc/sys/fs/binfmt_misc/qemu-aarch64
[ -r "$BINFMT" ] && grep -qx enabled "$BINFMT" && grep -q '^flags:.*F' "$BINFMT" \
	|| die "需要启用了 F 标志的 qemu-aarch64 binfmt（Debian：apt install qemu-user-binfmt）"
# 宿主的 dpkg-query 会按宿主架构给 arm64 的包名加 :arm64，所以架构单独一列，结果和在哪台机器上构建无关
dpkg-query --admindir=tree/var/lib/dpkg -W -f '${Package} ${Version} ${Architecture}\n' | sort > base-packages
unshare -r -m -p --fork bash "$ROOT/tools/sandbox/rootfs-layer.sh" "$WORK/tree" "$SNAPSHOT" "$APT_CACHE" $PACKAGES > layer.log 2>&1 \
	|| { tail -30 layer.log >&2; die "加装 $PACKAGES 失败（完整输出在 $WORK/layer.log）"; }
dpkg-query --admindir=tree/var/lib/dpkg -W -f '${Package} ${Version} ${Architecture}\n' | sort > all-packages
# 基础层的包不能被升级或删掉，只能多出来
[ -z "$(comm -23 base-packages all-packages)" ] || die "加装时改动了基础层的包：$(comm -23 base-packages all-packages | tr '\n' ' ')"
ADDED="$(comm -13 base-packages all-packages)"
if [ -n "$LOCKED_ADDED" ] && [ "$ADDED" != "$LOCKED_ADDED" ]; then
	diff <(echo "$LOCKED_ADDED") <(echo "$ADDED") >&2 || true
	die "加装的包和 rootfs.lock 里记的不一致（上面是差异）"
fi
for p in $PACKAGES; do
	grep -q "^$p " <<< "$ADDED" || die "没装上 $p"
done
[ -s tree/etc/ssl/certs/ca-certificates.crt ] || die "没有生成 /etc/ssl/certs/ca-certificates.crt"

# ---------- 打包 ----------
# 时间戳统一用 debuerreotype 的 epoch，按名字排序、属主归零，同一提交每次得到同样的文件。
# xz 字典 16 MiB：设备上用 Java 解压，字典整块放在堆里，-9 的 64 MiB 在小内存手机上太大，体积只差一点。
mkdir -p "$(dirname "$OUT")"
# 先写临时文件，成功了再换上，中途失败不会在 assets 里留下半截的包
tar --numeric-owner --owner=0 --group=0 --sort=name --mtime="@$EPOCH" --format=gnu -C tree -cf - . \
	| xz -T1 --lzma2=preset=9e,dict=16MiB > "$OUT.tmp"
mv -f "$OUT.tmp" "$OUT"

# 打包成功后才写锁文件
if [ -z "$LOCKED_LAYER" ] || [ -z "$LOCKED_SNAPSHOT" ] || [ -z "$LOCKED_ADDED" ]; then
	cat > "$LOCK" <<-EOF
	# Debian 13 (trixie) slim arm64 的根文件系统 + antty 推荐版加装的包，由 tools/sandbox/build-rootfs.sh 写入，请连同提交。
	# 来源：https://github.com/$REPO 分支 $BRANCH 的 $SUITE_PATH/oci；加装的包来自 snapshot.debian.org 的 snapshot 时刻
	repo $REPO
	path $SUITE_PATH
	commit $COMMIT
	layer $LAYER
	debian_version $DEBIAN_VERSION
	debuerreotype-epoch $EPOCH
	snapshot $SNAPSHOT
	packages $PACKAGES
	EOF
	sed 's/^/added /' <<< "$ADDED" >> "$LOCK"
	echo "已把提交、层摘要、快照和加装的包钉进 rootfs.lock，请连同提交。"
fi

echo "Debian $DEBIAN_VERSION（提交 ${COMMIT:0:12}）+ $PACKAGES（快照 $SNAPSHOT，加装 $(wc -l <<< "$ADDED") 个包）"
echo "生成 $OUT（$(du -h "$OUT" | cut -f1)，解开后 $(du -sh tree | cut -f1)）"
echo "BUNDLED_VERSION 应为 debian-$DEBIAN_VERSION-<修订号>，换了 rootfs 就改 RootfsInstaller.BUNDLED_VERSION"
