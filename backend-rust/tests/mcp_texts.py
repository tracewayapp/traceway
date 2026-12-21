"""Compare every text the Go and Rust MCP servers serve: instructions, tools, skills, resources and prompts.

Usage: python3 tests/mcp_texts.py REFERENCE_DIR RELEASE_DIR. Stdio runs both editions against a self-hosted
and a Cloud URL. When REFERENCE_DIR/server exists, /mcp and /mcp/write of both servers are compared too.
"""
import json
from pathlib import Path
import secrets
import sys
import tempfile

from mcp import Stdio, init
from server import serve

LISTS = ["tools/list", "skills/list", "prompts/list", "resources/list", "resources/templates/list"]


def texts(call):
    out = {"initialize": call("initialize", init())}
    for method in LISTS:
        out[method] = call(method, {})
    for resource in out["resources/list"]["resources"]:
        out["read " + resource["uri"]] = call("resources/read", dict(uri=resource["uri"]))
    for skill in out["skills/list"]["skills"]:
        for resource in [skill, *skill.get("resources", [])]:
            out["read " + resource["uri"]] = call("resources/read", dict(uri=resource["uri"]))
    for prompt in out["prompts/list"]["prompts"]:
        args = {a["name"]: "checkout 500s" for a in prompt.get("arguments", [])}
        out["prompt " + prompt["name"]] = call("prompts/get", dict(name=prompt["name"], arguments=args))
    return out


def stdio(binary, url):
    rpc = Stdio(str(binary), url, "twp_unused", "")
    try:
        return texts(lambda method, params: rpc.call(method, **params))
    finally:
        rpc.close()


def http(binary, directory):
    found = {}
    with serve(str(binary), Path(directory), secrets.token_hex(32),
               settings=dict(APP_BASE_URL="https://traceway.example")) as c:
        c.register()
        write = c.call("POST", "personal-access-tokens", dict(name="Agent", scope="write", expiresInDays=1),
                       status=201)["token"]
        for path, token in [("/mcp", c.token), ("/mcp/write", write)]:
            session = {}

            def call(method, params):
                headers = {"Authorization": "Bearer " + token, "Content-Type": "application/json",
                           "Accept": "application/json, text/event-stream", **session}
                c.conn.request("POST", path, json.dumps(dict(jsonrpc="2.0", method=method, id=1, params=params)),
                               headers)
                res = c.conn.getresponse()
                raw = res.read().decode()
                assert res.status == 200, (path, method, res.status, raw[:200])
                if res.getheader("Mcp-Session-Id"):
                    session["Mcp-Session-Id"] = res.getheader("Mcp-Session-Id")
                if "text/event-stream" in res.getheader("Content-Type", ""):
                    raw = next(s[5:] for s in raw.splitlines() if s.startswith("data:"))
                reply = json.loads(raw)
                return reply.get("result", reply)
            found[path] = texts(call)
    return found


def compare(reference, release):
    differences = []
    count = 0

    def check(label, go, rust):
        nonlocal count
        for key in sorted(set(go) | set(rust)):
            count += 1
            a, b = (json.dumps(side.get(key), ensure_ascii=False, sort_keys=True) for side in (go, rust))
            if a != b:
                at = next((i for i, pair in enumerate(zip(a, b)) if pair[0] != pair[1]), min(len(a), len(b)))
                differences.append((label, key, a[max(at - 60, 0):at + 60], b[max(at - 60, 0):at + 60]))
    for name in ["traceway", "traceway-write"]:
        for url in ["http://traceway.invalid", "https://cloud.tracewayapp.com"]:
            check(f"{name} {url}", stdio(reference / name, url), stdio(release / name, url))
    if (reference / "server").exists():
        with tempfile.TemporaryDirectory() as a, tempfile.TemporaryDirectory() as b:
            go, rust = http(reference / "server", a), http(release / "traceway-rust", b)
        for path in go:
            check(path, go[path], rust[path])
    print(f"{count} texts, {len(differences)} differences")
    for diff in differences[:20]:
        print(*diff, sep=" | ")
    if differences:
        raise SystemExit(1)


if __name__ == "__main__":
    compare(*(Path(s).resolve() for s in sys.argv[1:]))
