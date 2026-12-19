#!/usr/bin/env python3
# 生成并签名发行版目录（architecture.md 1.5「目录」）。
#
#   build-catalog.py pin [ID...]   下载锁里的文件，把 size / sha256 写回 catalog.lock.json（官方校验和要人核对，见 "official"）
#   build-catalog.py bump          catalog.lock.json 的 serial 加一（目录内容每次变都要先 bump）
#   build-catalog.py build [--key KEY.pem]
#                                  下载（有缓存）、核对锁里的 size / sha256、写 distros.json（serial、nextKey 取自锁）、签名，
#                                  再复制一份到 app/src/main/assets/catalog/（App 取不到网上那份时用的内置签名副本）
#   build-catalog.py verify [--key KEY.pem]   用签名钥的公钥验 distros.json（tools/minisign-verify.py）
#
# serial 是手动递增的整数（App 在验过的副本里取 serial 大的，防回滚），不再用构建时间。
# build 拒绝：serial 比已有 distros.json 的小；serial 相同但内容变了（忘了 bump）。
# 私钥在仓库外：~/.config/antty-signing/antty-catalog.key.pem（minisign.py init 生成），绝不入库。换钥见 README.md。
# 发布：把 tools/distros/distros.json 和 distros.json.minisig 作为文件传到 GitHub Release（见 README.md）。
import hashlib
import json
import os
import shutil
import subprocess
import sys
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
LOCK = os.path.join(HERE, "catalog.lock.json")
CACHE = os.path.join(ROOT, "build", "distros-cache")
OUT = os.path.join(HERE, "distros.json")
ASSETS = os.path.join(ROOT, "app", "src", "main", "assets", "catalog")
KEY = os.path.expanduser("~/.config/antty-signing/antty-catalog.key.pem")


def download(entry):
    os.makedirs(CACHE, exist_ok=True)
    path = os.path.join(CACHE, os.path.basename(entry["url"]))
    if not os.path.exists(path):
        print("下载", entry["url"], file=sys.stderr)
        req = urllib.request.Request(entry["url"], headers={"User-Agent": "antty-catalog-build"})
        with urllib.request.urlopen(req, timeout=120) as r, open(path + ".part", "wb") as f:
            shutil.copyfileobj(r, f)
        os.replace(path + ".part", path)
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return os.path.getsize(path), h.hexdigest()


def load():
    with open(LOCK, encoding="utf-8") as f:
        return json.load(f)


def cmd_pin(ids):
    lock = load()
    for e in lock["entries"]:
        if ids and e["id"] not in ids:
            continue
        size, sha = download(e)
        e["size"], e["sha256"] = size, sha
        print(f"{e['id']}: {size} {sha}")
    save(lock)


def save(lock):
    with open(LOCK, "w", encoding="utf-8") as f:
        json.dump(lock, f, indent=2, ensure_ascii=False)
        f.write("\n")


def serial_of(lock):
    serial = lock.get("serial")
    if not isinstance(serial, int) or isinstance(serial, bool) or serial < 1:
        sys.exit("catalog.lock.json 的 serial 要是正整数（build-catalog.py bump）")
    return serial


def cmd_bump():
    lock = load()
    lock["serial"] = serial_of(lock) + 1
    save(lock)
    print("serial:", lock["serial"])


def cmd_build(key):
    lock = load()
    serial = serial_of(lock)
    next_key = lock.get("nextKey")
    if next_key is not None and (not isinstance(next_key, str) or not next_key.startswith("RW") or len(next_key) != 56):
        sys.exit("nextKey 要是 minisign 公钥（RW 开头，56 个字符；minisign.py pubkey 的第一行）")
    distros = []
    for e in lock["entries"]:
        if not e["sha256"] or not e["size"]:
            sys.exit(f"{e['id']} 还没钉（先 build-catalog.py pin {e['id']}）")
        size, sha = download(e)
        if (size, sha) != (e["size"], e["sha256"]):
            sys.exit(f"{e['id']}: 下载的文件和锁不一致（{size} {sha}）。官方换了文件？核对后重新 pin。")
        distros.append({k: e[k] for k in ("id", "name", "os", "version", "url", "size", "sha256", "format", "strip", "packageManager")})
    doc = {"version": 1, "serial": serial}
    if next_key:
        doc["nextKey"] = next_key
    doc["distros"] = distros
    if os.path.exists(OUT):
        with open(OUT, encoding="utf-8") as f:
            old = json.load(f)
        if old.get("serial", 0) > serial:
            sys.exit(f"serial {serial} 比已有 distros.json 的 {old['serial']} 小（回滚）。用 bump 往上加。")
        if old.get("serial") == serial and old != doc:
            sys.exit(f"目录内容变了但 serial 还是 {serial}：先 build-catalog.py bump")
    with open(OUT, "w", encoding="utf-8") as f:
        json.dump(doc, f, indent=2, ensure_ascii=False)
        f.write("\n")
    subprocess.run([sys.executable, os.path.join(HERE, "minisign.py"), "sign", OUT, key,
                    "--comment", f"antty distros serial:{serial}"], check=True)
    os.makedirs(ASSETS, exist_ok=True)
    shutil.copy(OUT, os.path.join(ASSETS, "distros.json"))
    shutil.copy(OUT + ".minisig", os.path.join(ASSETS, "distros.json.minisig"))
    cmd_verify(key)


def cmd_verify(key):
    pub = subprocess.run([sys.executable, os.path.join(HERE, "minisign.py"), "pubkey", key], check=True, capture_output=True, text=True).stdout.splitlines()[0]
    subprocess.run([sys.executable, os.path.join(ROOT, "tools", "minisign-verify.py"), pub, OUT], check=True)


def usage():
    # 用法写在文件头的注释里
    with open(os.path.abspath(__file__), encoding="utf-8") as f:
        lines = [l[2:].rstrip() for l in f.readlines()[1:] if l.startswith("#")]
    print("\n".join(lines), file=sys.stderr)


def key_arg(rest):
    if not rest:
        return KEY
    if len(rest) == 2 and rest[0] == "--key":
        return os.path.expanduser(rest[1])
    usage()
    sys.exit(2)


if __name__ == "__main__":
    a = sys.argv[1:]
    if a[:1] == ["pin"]:
        cmd_pin(a[1:])
    elif a == ["bump"]:
        cmd_bump()
    elif a[:1] == ["build"]:
        cmd_build(key_arg(a[1:]))
    elif a[:1] == ["verify"]:
        cmd_verify(key_arg(a[1:]))
    else:
        usage()
        sys.exit(2)
