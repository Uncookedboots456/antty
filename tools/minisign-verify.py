#!/usr/bin/env python3
# 校验 minisign 签名（纯 Python，不依赖第三方库）。
# 用法：minisign-verify.py <公钥 RW...> <文件> [<签名文件>，默认 <文件>.minisig]
# 成功打印可信注释并退出 0；失败退出 1。
#
# Ed25519 验证照 RFC 8032 第 6 节的参考实现写成，只做验证（不碰私钥），速度够校验几个文件。
import base64
import hashlib
import sys

P = 2**255 - 19
L = 2**252 + 27742317777372353535851937790883648493
D = -121665 * pow(121666, P - 2, P) % P
SQRT_M1 = pow(2, (P - 1) // 4, P)


def _add(a, b):
    x1, y1, z1, t1 = a
    x2, y2, z2, t2 = b
    A = (y1 - x1) * (y2 - x2) % P
    B = (y1 + x1) * (y2 + x2) % P
    C = t1 * 2 * D * t2 % P
    Dd = z1 * 2 * z2 % P
    E, F, G, H = B - A, Dd - C, Dd + C, B + A
    return (E * F % P, G * H % P, F * G % P, E * H % P)


def _mul(s, p):
    q = (0, 1, 1, 0)
    while s > 0:
        if s & 1:
            q = _add(q, p)
        p = _add(p, p)
        s >>= 1
    return q


def _equal(a, b):
    x1, y1, z1, _ = a
    x2, y2, z2, _ = b
    return (x1 * z2 - x2 * z1) % P == 0 and (y1 * z2 - y2 * z1) % P == 0


def _recover_x(y, sign):
    if y >= P:
        return None
    x2 = (y * y - 1) * pow(D * y * y + 1, P - 2, P)
    if x2 == 0:
        return None if sign else 0
    x = pow(x2, (P + 3) // 8, P)
    if (x * x - x2) % P != 0:
        x = x * SQRT_M1 % P
    if (x * x - x2) % P != 0:
        return None
    if (x & 1) != sign:
        x = P - x
    return x


def _decompress(s):
    if len(s) != 32:
        return None
    y = int.from_bytes(s, "little")
    sign = y >> 255
    y &= (1 << 255) - 1
    x = _recover_x(y, sign)
    if x is None:
        return None
    return (x, y, 1, x * y % P)


G = (lambda y: (_recover_x(y, 0), y, 1, _recover_x(y, 0) * y % P))(4 * pow(5, P - 2, P) % P)


def ed25519_verify(public, msg, sig):
    if len(public) != 32 or len(sig) != 64:
        return False
    A = _decompress(public)
    R = _decompress(sig[:32])
    if A is None or R is None:
        return False
    s = int.from_bytes(sig[32:], "little")
    if s >= L:
        return False
    h = int.from_bytes(hashlib.sha512(sig[:32] + public + msg).digest(), "little") % L
    return _equal(_mul(s, G), _add(R, _mul(h, A)))


def verify(pubkey_b64, data, sig_text):
    pk = base64.b64decode(pubkey_b64)
    if len(pk) != 42 or pk[:2] != b"Ed":
        raise ValueError("公钥格式不对")
    key_id, public = pk[2:10], pk[10:]
    lines = sig_text.splitlines()
    if len(lines) < 4 or not lines[2].startswith("trusted comment: "):
        raise ValueError("签名文件格式不对")
    sig = base64.b64decode(lines[1])
    if len(sig) != 74:
        raise ValueError("签名长度不对")
    alg, sig_key_id, signature = sig[:2], sig[2:10], sig[10:]
    if sig_key_id != key_id:
        raise ValueError("签名不是这把公钥签的")
    if alg == b"ED":  # 预先哈希（BLAKE2b-512）
        msg = hashlib.blake2b(data, digest_size=64).digest()
    elif alg == b"Ed":
        msg = data
    else:
        raise ValueError("不认识的签名算法")
    if not ed25519_verify(public, msg, signature):
        raise ValueError("文件签名无效")
    trusted = lines[2][len("trusted comment: "):]
    global_sig = base64.b64decode(lines[3])
    if not ed25519_verify(public, signature + trusted.encode(), global_sig):
        raise ValueError("可信注释的签名无效")
    return trusted


def main():
    if len(sys.argv) not in (3, 4):
        print(__doc__ or "usage: minisign-verify.py PUBKEY FILE [SIGFILE]", file=sys.stderr)
        return 2
    pub, path = sys.argv[1], sys.argv[2]
    sig_path = sys.argv[3] if len(sys.argv) == 4 else path + ".minisig"
    with open(path, "rb") as f:
        data = f.read()
    with open(sig_path, encoding="utf-8") as f:
        sig_text = f.read()
    try:
        trusted = verify(pub, data, sig_text)
    except ValueError as e:
        print(f"{path}: {e}", file=sys.stderr)
        return 1
    print(f"{path}: 签名有效（{trusted}）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
