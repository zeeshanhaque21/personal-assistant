#!/usr/bin/env python3
"""Download files through the local Motrix aria2 JSON-RPC and block until done.

Usage: tools/aria2_get.py <dest_dir> <url> [<url> ...]

Reuses a completed file of the same name already in <dest_dir> (aria2 --continue),
resumes partials, and exits non-zero if any download errors.
"""
import json
import os
import sys
import time
import urllib.request

RPC = "http://127.0.0.1:16800/jsonrpc"


def call(method, *params):
    body = json.dumps({"jsonrpc": "2.0", "id": "g", "method": method, "params": list(params)}).encode()
    req = urllib.request.Request(RPC, body, {"Content-Type": "application/json"})
    resp = json.load(urllib.request.urlopen(req, timeout=15))
    if "error" in resp:
        raise RuntimeError(f"{method}: {resp['error']}")
    return resp["result"]


def main():
    if len(sys.argv) < 3:
        sys.exit(__doc__)
    dest = os.path.abspath(sys.argv[1])
    os.makedirs(dest, exist_ok=True)
    gids = {}
    for url in sys.argv[2:]:
        name = url.split("?")[0].rstrip("/").split("/")[-1]
        path = os.path.join(dest, name)
        if os.path.exists(path) and not os.path.exists(path + ".aria2"):
            print(f"reuse {path} ({os.path.getsize(path)} bytes)")
            continue
        # Motrix launches aria2 with --pause=true, so new tasks must opt out explicitly.
        gid = call("aria2.addUri", [url], {"dir": dest, "out": name, "pause": "false", "continue": "true", "allow-overwrite": "false", "auto-file-renaming": "false"})
        gids[gid] = path
    failed = []
    last = 0.0
    while gids:
        for gid, path in list(gids.items()):
            st = call("aria2.tellStatus", gid, ["status", "completedLength", "totalLength", "errorMessage"])
            if st["status"] == "complete":
                print(f"done  {path} ({st['totalLength']} bytes)")
                del gids[gid]
            elif st["status"] in ("error", "removed"):
                print(f"FAIL  {path}: {st.get('errorMessage')}")
                failed.append(path)
                del gids[gid]
            elif time.time() - last > 30:
                total = int(st["totalLength"]) or 1
                print(f"...   {os.path.basename(path)} {int(st['completedLength']) * 100 // total}%")
        if time.time() - last > 30:
            last = time.time()
        time.sleep(2)
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
