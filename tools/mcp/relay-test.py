#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""
在桌面上测 antty.c 的 `antty mcp` 管道（不用手机）：用 gcc 编一个宿主版 antty，起一个假的桥接（抽象 Unix 套接字），
核对握手行、两个方向搬字节、标准输入 EOF 后半关并等 App 关连接、App 直接关连接时退出码 69、--print-config。

  gcc -O2 -Wall -Wextra -Werror -o /tmp/antty-host app/src/main/cpp/antty-cli/antty.c
  python3 tools/mcp/relay-test.py /tmp/antty-host
"""
import json
import os
import socket
import subprocess
import sys
import threading
import time


def serve(name, mode, seen):
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.bind("\0" + name)
    s.listen(1)

    def run():
        c, _ = s.accept()
        f = c.makefile("rb")
        first = json.loads(f.readline())
        seen["first"] = first
        if mode == "close":
            c.close()
            return
        if mode == "close-late":
            # 令牌不对：App 不回任何东西就关连接，只是关得比客户端的 EOF 晚
            time.sleep(0.3)
            c.close()
            return
        n = 0
        for line in f:
            n += 1
            msg = json.loads(line)
            c.sendall((json.dumps({"jsonrpc": "2.0", "id": msg["id"], "result": {"echo": msg["method"]}}) + "\n").encode())
        # 客户端半关了写端：再发一条才关，确认最后的回复不会丢
        time.sleep(0.3)
        c.sendall(b'{"jsonrpc":"2.0","method":"bye"}\n')
        seen["lines"] = n
        c.close()

    t = threading.Thread(target=run, daemon=True)
    t.start()
    return t


def main():
    antty = sys.argv[1]
    ok = True

    def check(cond, what):
        nonlocal ok
        print(("ok    " if cond else "FAIL  ") + what)
        ok = ok and cond

    name = f"antty-relay-test-{os.getpid()}"
    env = dict(os.environ, ANTTY_BRIDGE=name, ANTTY_TOKEN="tok-123")
    seen = {}
    t = serve(name, "echo", seen)
    inp = '{"jsonrpc":"2.0","id":1,"method":"server/discover"}\n{"jsonrpc":"2.0","id":2,"method":"tools/list"}\n'
    p = subprocess.run([antty, "mcp"], input=inp.encode(), env=env, capture_output=True, timeout=10)
    t.join(5)
    out = [json.loads(l) for l in p.stdout.decode().splitlines()]
    check(seen.get("first") == {"v": 2, "token": "tok-123", "method": "mcp"}, "handshake line")
    check(seen.get("lines") == 2, "both requests relayed")
    check([m.get("id") for m in out] == [1, 2, None] and out[-1].get("method") == "bye", "replies relayed, including the one after stdin EOF")
    check(p.returncode == 0, f"exit 0 (got {p.returncode})")

    name2 = name + "-b"
    env2 = dict(env, ANTTY_BRIDGE=name2)
    seen2 = {}
    t2 = serve(name2, "close", seen2)
    r, w = os.pipe()  # 标准输入一直开着：App 关连接时 antty 也要退出
    p2 = subprocess.Popen([antty, "mcp"], stdin=r, env=env2, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    o2, e2 = p2.communicate(timeout=10)
    os.close(w)
    os.close(r)
    t2.join(5)
    check(p2.returncode == 69 and b"closed the connection" in e2 and o2 == b"", f"app closes at once: exit 69 and a message on stderr (got {p2.returncode})")

    name3 = name + "-c"
    env3 = dict(env, ANTTY_BRIDGE=name3)
    t3 = serve(name3, "close-late", {})
    p3 = subprocess.run([antty, "mcp"], input=inp.encode(), env=env3, capture_output=True, timeout=10)
    t3.join(5)
    check(p3.returncode == 69 and b"closed the connection" in p3.stderr and p3.stdout == b"",
          f"requests sent, stdin closed, app closes without a reply: exit 69 (got {p3.returncode})")

    p3 = subprocess.run([antty, "mcp"], env=dict(os.environ, ANTTY_BRIDGE=name), capture_output=True)
    check(p3.returncode == 69 and b"ANTTY_TOKEN" in p3.stderr, "no token: exit 69")

    for kind, needle in (("claude", b"claude mcp add antty -- /.antty/bin/antty mcp"), ("codex", b"[mcp_servers.antty]"), ("json", b'"mcpServers"')):
        p4 = subprocess.run([antty, "mcp", "--print-config", kind], capture_output=True)
        check(p4.returncode == 0 and needle in p4.stdout, f"--print-config {kind}")
    p5 = subprocess.run([antty, "mcp", "--print-config", "json"], capture_output=True)
    check(json.loads(p5.stdout)["mcpServers"]["antty"]["args"] == ["mcp"], "--print-config json is pure JSON on stdout")
    p6 = subprocess.run([antty, "mcp", "--print-config", "vim"], capture_output=True)
    check(p6.returncode == 64, "--print-config with an unknown client: 64")
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
