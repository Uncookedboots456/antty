#!/usr/bin/env bash
# 对着本机临时起的 sshd 跑 antty-ssh 的连接测试（不用 sudo）：
# openssh-server 用 apt download 拿到 build/ssh-test，非 root 跑在 127.0.0.1:22222（ANTTY_SSH_TEST_PORT 可改），只开公钥登录。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
W="$ROOT/build/ssh-test"
mkdir -p "$W"
cd "$W"
if [ ! -x root/usr/sbin/sshd ]; then
    apt download openssh-server libwtmpdb0 >/dev/null
    for f in openssh-server_*.deb libwtmpdb0_*.deb; do dpkg-deb -x "$f" root; done
fi
T="$W/t"
rm -rf "$T"
mkdir -p "$T"
ssh-keygen -q -t ed25519 -N "" -f "$T/host"
ssh-keygen -q -t ed25519 -N "" -f "$T/user"
cp "$T/user.pub" "$T/authorized_keys"
chmod 600 "$T/authorized_keys"
PORT="${ANTTY_SSH_TEST_PORT:-22222}"
cat > "$T/sshd_config" <<CFG
Port $PORT
ListenAddress 127.0.0.1
HostKey $T/host
AuthorizedKeysFile $T/authorized_keys
PidFile none
UsePAM no
StrictModes no
PasswordAuthentication no
KbdInteractiveAuthentication no
SshdSessionPath $W/root/usr/lib/openssh/sshd-session
SshdAuthPath $W/root/usr/lib/openssh/sshd-auth
CFG
export LD_LIBRARY_PATH="$W/root/usr/lib/x86_64-linux-gnu"
"$W/root/usr/sbin/sshd" -D -e -f "$T/sshd_config" 2>"$T/log" &
SSHD=$!
trap 'kill $SSHD 2>/dev/null || true' EXIT
sleep 0.5
unset LD_LIBRARY_PATH
cd "$ROOT/native"
ANTTY_SSH_TEST_PORT=$PORT ANTTY_SSH_TEST_DIR="$T" cargo test -p antty-ssh -- --include-ignored "$@"
