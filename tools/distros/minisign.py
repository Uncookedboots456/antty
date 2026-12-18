#!/usr/bin/env python3
# 发行版目录的 minisign 签名工具（不依赖 minisign 程序，只要 python3 和 openssl 3）。
# 私钥是 openssl 的 Ed25519 PEM（默认 ~/.config/antty-signing/antty-catalog.key.pem，绝不入库）；
# 输出的 .minisig 是标准 minisign 格式（预先哈希的 "ED" 算法，带可信注释），用 minisign 程序、
# tools/minisign-verify.py、App 里的 Rust 验证都能验。
#
# 用法：
#   minisign.py init [KEY.pem]      生成密钥对（已存在则不覆盖）
#   minisign.py pubkey [KEY.pem]    打印 minisign 格式的公钥（RW…）、key id 和指纹
#   minisign.py sign FILE [KEY.pem] [--comment 文字] [--legacy]  写 FILE.minisig（可信注释默认带时间戳和文件名；--legacy 用不预哈希的 "Ed"，只给测试向量用）
import base64
import hashlib
import os
import subprocess
import sys
import time

DEFAULT_KEY = os.path.expanduser("~/.config/antty-signing/antty-catalog.key.pem")


def openssl(*args, data=None):
    return subprocess.run(["openssl", *args], input=data, check=True, capture_output=True).stdout


def public_key(pem):
    der = openssl("pkey", "-in", pem, "-pubout", "-outform", "DER")
    return der[-32:]


def key_id(pub):
    # key id 从公钥推出来，不用另外存
    return hashlib.sha256(b"antty-minisign-keyid" + pub).digest()[:8]


def sign_raw(pem, msg):
    # openssl 的 -rawin 直接签原始字节（Ed25519 自带哈希）
    tmp = pem + ".msg.tmp"
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(msg)
        return openssl("pkeyutl", "-sign", "-rawin", "-inkey", pem, "-in", tmp)
    finally:
        os.unlink(tmp)


def pubkey_text(pem):
    pub = public_key(pem)
    return base64.b64encode(b"Ed" + key_id(pub) + pub).decode()


def cmd_init(pem):
    if os.path.exists(pem):
        print(f"已存在：{pem}")
        return
    os.makedirs(os.path.dirname(pem), mode=0o700, exist_ok=True)
    old = os.umask(0o077)
    try:
        openssl("genpkey", "-algorithm", "ed25519", "-out", pem)
    finally:
        os.umask(old)
    os.chmod(pem, 0o600)


def cmd_pubkey(pem):
    pub = public_key(pem)
    print(pubkey_text(pem))
    print("key id:", key_id(pub)[::-1].hex().upper())
    print("SHA-256 指纹:", hashlib.sha256(pub).hexdigest())


def cmd_sign(path, pem, comment, legacy=False):
    with open(path, "rb") as f:
        data = f.read()
    pub = public_key(pem)
    kid = key_id(pub)
    sig = sign_raw(pem, data if legacy else hashlib.blake2b(data, digest_size=64).digest())
    trusted = comment or f"timestamp:{int(time.time())}\tfile:{os.path.basename(path)}"
    global_sig = sign_raw(pem, sig + trusted.encode())
    text = (
        f"untrusted comment: signature from antty catalog key {kid[::-1].hex().upper()}\n"
        f"{base64.b64encode((b'Ed' if legacy else b'ED') + kid + sig).decode()}\n"
        f"trusted comment: {trusted}\n"
        f"{base64.b64encode(global_sig).decode()}\n"
    )
    with open(path + ".minisig", "w", encoding="utf-8") as f:
        f.write(text)
    print(f"已签名：{path}.minisig")


def main(argv):
    if not argv:
        print(__doc__, file=sys.stderr)
        return 2
    cmd, rest = argv[0], argv[1:]
    comment = None
    if "--comment" in rest:
        i = rest.index("--comment")
        comment = rest[i + 1]
        rest = rest[:i] + rest[i + 2:]
    legacy = "--legacy" in rest
    rest = [a for a in rest if a != "--legacy"]
    if cmd == "init":
        cmd_init(rest[0] if rest else DEFAULT_KEY)
    elif cmd == "pubkey":
        cmd_pubkey(rest[0] if rest else DEFAULT_KEY)
    elif cmd == "sign" and rest:
        cmd_sign(rest[0], rest[1] if len(rest) > 1 else DEFAULT_KEY, comment, legacy)
    else:
        print(__doc__, file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
