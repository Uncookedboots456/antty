#!/usr/bin/env bash
# 在 Debian slim 根文件系统上加装几个包，做成 antty 推荐版。由 build-rootfs.sh 在
# `unshare -r -m -p --fork` 里调用（用户 + 挂载命名空间里的假 root，不需要真 root）：
#
#   rootfs-layer.sh <tree> <快照时间> <缓存目录> <包…>
#
# tree 是 arm64 的根文件系统，chroot 进去后的程序经宿主 binfmt_misc 的 qemu-aarch64 跑（要带 F 标志，
# chroot 里看不到宿主的 qemu）。软件源换成 snapshot.debian.org 上 <快照时间> 的那一刻（和 slim 基础层同一时刻，
# 装出来的版本可以复现，基础层的包也不会被升级），装完后还原 slim 原来的软件源，清掉索引、缓存和日志。
# 下载的索引和 .deb 放在 <缓存目录>（绑进 chroot），再构建时不用重新下载。
set -euo pipefail
# 维护脚本建文件时不一定给权限：固定 umask，结果不随构建机变
umask 022

T="$1"
SNAPSHOT="$2"
CACHE="$3"
shift 3
[ "$#" -gt 0 ] || { echo "rootfs-layer: no packages" >&2; exit 2; }
[[ "$SNAPSHOT" =~ ^[0-9]{8}T[0-9]{6}Z$ ]] || { echo "rootfs-layer: bad snapshot $SNAPSHOT" >&2; exit 2; }

KEEP="$(mktemp -d)"
mkdir -p "$CACHE/lists/partial" "$CACHE/archives/partial"

# ---- 准备：设备节点、软件源、DNS（都在结束时还原）----
for n in null zero random urandom; do
	touch "$T/dev/$n"
	mount --bind "/dev/$n" "$T/dev/$n"
done
mount -t proc proc "$T/proc"
mount --bind "$CACHE/lists" "$T/var/lib/apt/lists"
mkdir -p "$T/var/cache/apt/archives"
mount --bind "$CACHE/archives" "$T/var/cache/apt/archives"

cp -a "$T/etc/resolv.conf" "$KEEP/resolv.conf"
cp /etc/resolv.conf "$T/etc/resolv.conf"
mv "$T/etc/apt/sources.list.d/debian.sources" "$KEEP/debian.sources"
cat > "$T/etc/apt/sources.list.d/antty-build.sources" <<EOF
Types: deb
URIs: http://snapshot.debian.org/archive/debian/$SNAPSHOT
Suites: trixie trixie-updates
Components: main
Signed-By: /usr/share/keyrings/debian-archive-keyring.pgp

Types: deb
URIs: http://snapshot.debian.org/archive/debian-security/$SNAPSHOT
Suites: trixie-security
Components: main
Signed-By: /usr/share/keyrings/debian-archive-keyring.pgp
EOF

# 基础层的 docker-clean 会在 update 和每次 dpkg 之后删掉 /var/cache/apt/archives 里的 .deb，缓存就白下了。
# `-o 键::=` 只是往列表里加一个空项，清不掉它的钩子，所以构建期间放一个排在它后面的 #clear（结束时删掉）。
cat > "$T/etc/apt/apt.conf.d/zz-antty-build" <<'EOF2'
#clear DPkg::Post-Invoke;
#clear APT::Update::Post-Invoke;
EOF2

# ---- 装包 ----
# 快照的 Release 早就过了 Valid-Until；签名照样校验（Signed-By）。
# APT::Sandbox::User：命名空间里只映射了 root 一个 uid，切不到 _apt。
chroot "$T" /usr/bin/env -i PATH=/usr/sbin:/usr/bin:/sbin:/bin DEBIAN_FRONTEND=noninteractive LANG=C.UTF-8 \
	/usr/bin/apt-get -q -o Acquire::Check-Valid-Until=false -o APT::Sandbox::User=root update
chroot "$T" /usr/bin/env -i PATH=/usr/sbin:/usr/bin:/sbin:/bin DEBIAN_FRONTEND=noninteractive LANG=C.UTF-8 \
	/usr/bin/apt-get -q -y -o APT::Sandbox::User=root \
	--no-install-recommends install "$@"
# 装了的版本（含依赖），build-rootfs.sh 记进 rootfs.lock
chroot "$T" /usr/bin/dpkg-query -W -f '${Package} ${Version} ${Architecture}\n' > "$KEEP/installed"

# ---- 还原、清理 ----
umount "$T/var/cache/apt/archives" "$T/var/lib/apt/lists" "$T/proc"
for n in null zero random urandom; do
	umount "$T/dev/$n"
	rm -f "$T/dev/$n"
done
rm -f "$T/etc/apt/sources.list.d/antty-build.sources" "$T/etc/apt/apt.conf.d/zz-antty-build"
mv "$KEEP/debian.sources" "$T/etc/apt/sources.list.d/debian.sources"
cp -a "$KEEP/resolv.conf" "$T/etc/resolv.conf"
# 和 debuerreotype 做 slim 时一样：不留索引、缓存、日志和运行时生成的临时文件
rm -rf "$T/var/cache/apt/archives" "$T"/var/cache/apt/*.bin "$T"/var/lib/apt/lists/*
rm -rf "$T"/var/log/apt/* "$T/var/log/dpkg.log" "$T/var/log/alternatives.log"
rm -rf "$T/var/cache/debconf/tmp.ci" "$T/var/cache/ldconfig/aux-cache"

cat "$KEEP/installed"
rm -rf "$KEEP"
