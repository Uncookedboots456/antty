#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""
最小的 stdio MCP 客户端，用来在环境里对着 `antty mcp` 做冒烟测试（也给 JVM 测试用：--stdio 时自己的标准输入输出就是连接）。
只用标准库。说明打到标准错误，最后一行 JSON 摘要打到标准输出。

  python3 mcp-client.py                         # 起 antty mcp，modern（2026-07-28）：discover → tools/list → bridge_info → android_shell
  python3 mcp-client.py --legacy                # 老客户端：initialize（2025-11-25）
  python3 mcp-client.py --tasks                 # 声明 tasks 扩展：tools/call 返回任务，轮询 tasks/get
  python3 mcp-client.py --shell 'id' --root     # 换命令；再跑一次 android_root
  python3 mcp-client.py --cancel                # 先发一个会等的调用，2 秒后 notifications/cancelled，再 approval_wait（请求不该被消耗）
  python3 mcp-client.py --tasks --task-cancel   # 建任务后马上 tasks/cancel（卡片应消失）
  python3 mcp-client.py --command 'antty mcp'   # 换服务器命令
  python3 mcp-client.py --stdio                 # 不起子进程，用自己的 stdin / stdout 当连接
  python3 mcp-client.py --call android_push --args '{"local_path":"~/t.bin","device_path":"/data/local/tmp/"}'
                                                # 换成调别的工具（参数是 JSON），pending 时照样 approval_wait

退出码：0 最后的工具结果是 done；1 别的结果；2 协议错误。
"""
import argparse
import json
import os
import shlex
import subprocess
import sys
import threading
import queue
import time

MODERN = "2026-07-28"
LEGACY = "2025-11-25"
TASKS = "io.modelcontextprotocol/tasks"


def log(*a):
    print("[mcp]", *a, file=sys.stderr, flush=True)


class Conn:
    def __init__(self, args):
        self.args = args
        if args.stdio:
            self.w = sys.stdout
            self.r = sys.stdin
            self.proc = None
        else:
            self.proc = subprocess.Popen(shlex.split(args.command), stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True, bufsize=1)
            self.w = self.proc.stdin
            self.r = self.proc.stdout
        self.next_id = 1
        self.inbox = queue.Queue()
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self):
        for line in self.r:
            line = line.strip()
            if not line:
                continue
            try:
                self.inbox.put(json.loads(line))
            except ValueError:
                log("not JSON from server:", line[:200])
        self.inbox.put(None)

    def meta(self, extra=None):
        if self.args.legacy:
            return dict(extra or {})
        caps = {"extensions": {TASKS: {}}} if self.args.tasks else {}
        m = {
            "io.modelcontextprotocol/protocolVersion": MODERN,
            "io.modelcontextprotocol/clientInfo": {"name": "antty-mcp-client", "version": "1"},
            "io.modelcontextprotocol/clientCapabilities": caps,
        }
        m.update(extra or {})
        return m

    def send(self, obj):
        self.w.write(json.dumps(obj) + "\n")
        self.w.flush()

    def request(self, method, params=None, meta_extra=None, wait=True, timeout=180):
        rid = self.next_id
        self.next_id += 1
        p = dict(params or {})
        m = self.meta(meta_extra)
        if m:
            p["_meta"] = m
        self.send({"jsonrpc": "2.0", "id": rid, "method": method, "params": p})
        return self.response(rid, timeout) if wait else rid

    def response(self, rid, timeout=180):
        deadline = time.time() + timeout
        while True:
            try:
                msg = self.inbox.get(timeout=max(0.1, deadline - time.time()))
            except queue.Empty:
                raise SystemExit(f"timed out waiting for response {rid}")
            if msg is None:
                raise SystemExit("server closed the connection")
            if msg.get("method") == "notifications/progress":
                log("progress:", msg["params"].get("message"))
                continue
            if msg.get("id") == rid:
                if "error" in msg:
                    log("error:", json.dumps(msg["error"]))
                return msg
            log("unexpected message:", json.dumps(msg)[:200])

    def notify(self, method, params):
        self.send({"jsonrpc": "2.0", "method": method, "params": params})

    def close(self):
        if self.proc:
            self.proc.stdin.close()
            try:
                self.proc.wait(10)
            except subprocess.TimeoutExpired:
                self.proc.kill()


def structured(resp):
    return resp.get("result", {}).get("structuredContent", {})


def call(c, name, args, **kw):
    r = c.request("tools/call", {"name": name, "arguments": args}, **kw)
    if "error" in r:
        raise SystemExit(2)
    return r["result"]


def run_tool(c, name, args, a):
    """调用一个工具，pending 时按 approval_wait 等下去（或者按任务轮询）。返回最后的 structuredContent。"""
    res = call(c, name, dict(args, wait_seconds=a.wait), meta_extra={"progressToken": f"p-{name}"})
    if res.get("resultType") == "task":
        return poll_task(c, res, a)
    s = res.get("structuredContent", {})
    log(f"{name}:", json.dumps(s)[:400])
    tries = 0
    while s.get("status") == "pending" and tries < a.tries:
        tries += 1
        log(f"request #{s['request_id']} is pending: approve it in the antty app ({s.get('expires_in_seconds')} s left)")
        s = call(c, "approval_wait", {"id": s["request_id"], "wait_seconds": a.wait}).get("structuredContent", {})
        log("approval_wait:", json.dumps(s)[:400])
    return s


def poll_task(c, created, a):
    tid = created["taskId"]
    log(f"task {tid}: {created['status']} (ttlMs {created.get('ttlMs')}); approve it in the antty app")
    if a.task_cancel:
        r = c.request("tasks/cancel", {"taskId": tid})
        log("tasks/cancel:", json.dumps(r.get("result")))
    while True:
        r = c.request("tasks/get", {"taskId": tid})
        t = r.get("result", {})
        if t.get("status") != "working":
            log("task final:", json.dumps(t)[:600])
            if t.get("status") == "completed":
                return t["result"].get("structuredContent", {})
            if t.get("status") == "failed":
                return t["error"].get("data", {"status": "failed"})
            return {"status": t.get("status")}
        time.sleep(created.get("pollIntervalMs", 2000) / 1000)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--command", default="antty mcp")
    ap.add_argument("--stdio", action="store_true")
    ap.add_argument("--legacy", action="store_true")
    ap.add_argument("--tasks", action="store_true")
    ap.add_argument("--task-cancel", action="store_true")
    ap.add_argument("--shell", default="getprop ro.product.model")
    ap.add_argument("--root", action="store_true")
    ap.add_argument("--cancel", action="store_true")
    ap.add_argument("--wait", type=int, default=45)
    ap.add_argument("--tries", type=int, default=10)
    ap.add_argument("--call", help="调这个工具代替 android_shell")
    ap.add_argument("--args", default="{}", help="--call 的参数（JSON 对象）")
    a = ap.parse_args()

    c = Conn(a)
    summary = {}
    if a.legacy:
        r = c.request("initialize", {"protocolVersion": LEGACY, "capabilities": {}, "clientInfo": {"name": "antty-mcp-client", "version": "1"}})
        if "error" in r:
            sys.exit(2)
        summary["protocolVersion"] = r["result"]["protocolVersion"]
        c.notify("notifications/initialized", {})
    else:
        r = c.request("server/discover")
        if "error" in r:
            sys.exit(2)
        summary["supportedVersions"] = r["result"]["supportedVersions"]
    tools = c.request("tools/list")["result"]["tools"]
    summary["tools"] = [t["name"] for t in tools]
    log("tools:", ", ".join(summary["tools"]))
    if "bridge_info" not in summary["tools"] and not a.call:
        # 别的 MCP 服务器（npx / uvx 起的）：只看握手和工具列表
        c.close()
        print(json.dumps(summary))
        sys.exit(0)
    info = call(c, "bridge_info", {}).get("structuredContent", {})
    log("bridge_info:", json.dumps(info))

    if a.cancel:
        rid = c.request("tools/call", {"name": "android_shell", "arguments": {"command": a.shell, "wait_seconds": 60}}, wait=False)
        time.sleep(2)
        c.notify("notifications/cancelled", {"requestId": rid, "reason": "client test"})
        log(f"cancelled call {rid}; the request should still be on the approval card (the next identical call re-attaches to it)")
    if a.call:
        final = run_tool(c, a.call, json.loads(a.args), a)
        summary[a.call] = final
    else:
        final = run_tool(c, "android_shell", {"command": a.shell}, a)
        summary["android_shell"] = final
    if a.root:
        summary["android_root"] = run_tool(c, "android_root", {"command": "id"}, a)
    c.close()
    print(json.dumps(summary))
    sys.exit(0 if final.get("status") == "done" else 1)


if __name__ == "__main__":
    main()
