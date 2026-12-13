"""Enumerate the standalone Go server, including preflights and origin-level routes."""
from pathlib import Path
import re
import subprocess

ROOT = Path(__file__).resolve().parents[2]
LOKI = "c0f5c3392"


def reference(source):
    result = subprocess.run(["git","show",LOKI+":"+source],cwd=ROOT,text=True,capture_output=True)
    if result.returncode:
        return Path(__file__).with_name("loki_go.txt").read_text()
    return result.stdout


def arguments(raw):
    return [s.strip() for s in re.split(r",\s*(?![^()]*\))", raw)]


def controllers(source):
    groups = {"router": ("/api", [])}
    for line in source.splitlines():
        if m := re.match(r'\s*(\w+) := router.Group\("([^"]+)"(.*)\)', line):
            groups[m[1]] = ("/api"+m[2], arguments(m[3].lstrip(", ")) if m[3] else [])
        m = re.match(r'\s*(\w+)\.(GET|HEAD|POST|OPTIONS|PUT|DELETE|PATCH|Match|Handle)\((?:\w+, )?"([^"]+)", (.*)\)$', line)
        if not m:
            continue
        name, verb, path, tail = m.groups()
        prefix, inherited = groups[name]
        chain = inherited + arguments(tail)
        for method in {"Handle": ["GET","POST"], "Match":["POST","OPTIONS"]}.get(verb,[verb]):
            middleware = [s.removeprefix("middleware.") for s in chain[:-1]]
            if method == "OPTIONS":
                yield (method+" "+prefix+path, chain[0].removeprefix("middleware."), [])
            else:
                yield (method+" "+prefix+path, chain[-1], middleware)


def entries():
    source = "backend/app/controllers/routes.go"
    yield from controllers((ROOT/source).read_text())
    extra = reference(source)
    for route in controllers(extra):
        if " /api/loki/" in route[0]:
            yield route
    run = (ROOT/"backend/cmd/run.go").read_text()
    for path in ["/health", "/version"]:
        assert f'router.GET("{path}"' in run
        yield "GET "+path, "cmd/run.go", []
    for path in ["/.well-known/oauth-authorization-server", "/.well-known/oauth-protected-resource",
                 "/.well-known/oauth-protected-resource/mcp", "/.well-known/oauth-protected-resource/mcp/write"]:
        yield "GET "+path, "WellKnownController", ["WellKnownCors"]
        yield "OPTIONS "+path, "WellKnownCors", []
    for path in ["/mcp", "/mcp/", "/mcp/write", "/mcp/write/"]:
        for verb in ["GET","POST","DELETE"]:
            yield verb+" "+path, "mcpmount.GinHandler", ["MCPCors"]
        yield "OPTIONS "+path, "MCPCors", []
    for path in ["/assets/*filepath", "/_app/*filepath", "/favicon.ico", "/robots.txt"]:
        for verb in (["GET","HEAD"] if "*" in path else ["GET"]):
            yield verb+" "+path, "cmd/run.go", []
    yield "* NoRoute", "createSPAHandler / API_ONLY", []


if __name__=="__main__":
    for route,handler,chain in entries():
        print((f'- [ ] `{route}` · {handler} · {", ".join(chain)}').rstrip(" ·"))
