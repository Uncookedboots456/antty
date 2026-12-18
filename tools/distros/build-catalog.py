#!/usr/bin/env python3
# 生成并签名发行版目录（architecture.md 1.5「目录」）。
#
#   build-catalog.py pin [ID...]   下载锁里的文件，把 size / sha256 写回 catalog.lock.json（官方校验和要人核对，见 "official"）
#   build-catalog.py build         下载（有缓存）、核对锁里的 size / sha256、写 distros.json、签名，
#                                  再复制一份到 app/src/main/assets/catalog/（App 取不到网上那份时用的内置签名副本）
#   build-catalog.py verify        用 App 里的公钥验 distros.json（tools/minisign-verify.py）
#
# 私钥在仓库外：~/.config/antty-signing/antty-catalog.key.pem（minisign.py init 生成），绝不入库。
# 发布：把 tools/distros/distros.json 和 distros.json.minisig 作为文件传到 GitHub Release（见 README.md）。
import hashlib
import json
import os
import shutil
import subprocess
import sys
import time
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
    with open(LOCK, "w", encoding="utf-8") as f:
        json.dump(lock, f, indent=2, ensure_ascii=False)
        f.write("\n")


def cmd_build():
    lock = load()
    distros = []
    for e in lock["entries"]:
        if not e["sha256"] or not e["size"]:
            sys.exit(f"{e['id']} 还没钉（先 build-catalog.py pin {e['id']}）")
        size, sha = download(e)
        if (size, sha) != (e["size"], e["sha256"]):
            sys.exit(f"{e['id']}: 下载的文件和锁不一致（{size} {sha}）。官方换了文件？核对后重新 pin。")
        distros.append({k: e[k] for k in ("id", "name", "os", "version", "url", "size", "sha256", "format", "strip", "packageManager")})
    doc = {"version": 1, "serial": int(time.time()), "distros": distros}
    with open(OUT, "w", encoding="utf-8") as f:
        json.dump(doc, f, indent=2, ensure_ascii=False)
        f.write("\n")
    subprocess.run([sys.executable, os.path.join(HERE, "minisign.py"), "sign", OUT, KEY,
                    "--comment", f"antty distros serial:{doc['serial']}"], check=True)
    os.makedirs(ASSETS, exist_ok=True)
    shutil.copy(OUT, os.path.join(ASSETS, "distros.json"))
    shutil.copy(OUT + ".minisig", os.path.join(ASSETS, "distros.json.minisig"))
    cmd_verify()


def cmd_verify():
    pub = subprocess.run([sys.executable, os.path.join(HERE, "minisign.py"), "pubkey", KEY], check=True, capture_output=True, text=True).stdout.splitlines()[0]
    subprocess.run([sys.executable, os.path.join(ROOT, "tools", "minisign-verify.py"), pub, OUT], check=True)


if __name__ == "__main__":
    a = sys.argv[1:]
    if a[:1] == ["pin"]:
        cmd_pin(a[1:])
    elif a == ["build"]:
        cmd_build()
    elif a == ["verify"]:
        cmd_verify()
    else:
        print(__doc__, file=sys.stderr)
        sys.exit(2)
