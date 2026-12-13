"""Probe the Go authorization matrix against an isolated instance of either server."""
import base64
import collections
import json
import os
import re
import subprocess
import sqlite3
from contextlib import closing
from route_catalog import entries, ROOT, LOKI
from server import fresh, AT, REGISTRATION, iso

ABSENT = "00000000-0000-4000-8000-000000000001"
DENIED = "This endpoint is not available to personal access tokens, the CLI, or MCP clients. Use the Traceway dashboard."
SCOPE = "This credential is read-only. Writes need a write token: create one in the dashboard, or log in with traceway-write."
DISABLED = "Agent write access is turned off for this organization. An organization admin can turn it on in Settings > Agent Access."


def permissions():
    path = "backend/app/middleware/agent_routes.go"
    pattern = r'"([^"]+)":\s+agent(Read|Write),'
    routes = dict(re.findall(pattern,(ROOT/path).read_text()))
    if os.getenv("LOKI"):
        extra = subprocess.check_output(["git","show",LOKI+":"+path],cwd=ROOT,text=True)
        routes.update((k,v) for k,v in re.findall(pattern,extra) if "/api/loki/" in k)
    return routes


def policies():
    policy=permissions()
    for route,_,chain in sorted(entries()):
        if "UseAppAuth" not in chain or ("/loki/" in route and not os.getenv("LOKI")):
            continue
        role=next((k for k in ("Admin","Organization","Write","Project") if "Require"+k+"Access" in chain),"User")
        yield f"{policy.get(route,'Dashboard')}/{role} {route}"


def exercise():
    policy = permissions()
    actual=(ROOT/"backend-rust/src/app_routes.txt").read_text().splitlines()
    assert list(policies())==[r for r in actual if os.getenv("LOKI") or "/loki/" not in r]
    failures = collections.defaultdict(list)
    calls = collections.Counter()
    with fresh() as c:
        org = c.register()["organizations"][0]["id"]
        with closing(sqlite3.connect(c.directory / "traceway.db")) as db,db:
            db.execute("INSERT INTO users(name,email,password,created_at) SELECT 'Other',?,password,? FROM users WHERE id=1",
                       ("reader@example.com",iso(AT)))
            db.execute("INSERT INTO organization_users(organization_id,user_id,role,created_at) VALUES(?,2,'readonly',?)",(org,iso(AT)))
        reader = c.call("POST","login",dict(REGISTRATION,email="reader@example.com"))["token"]
        tokens = [c.call("POST","personal-access-tokens",dict(name=scope, scope=scope,
            expiresInDays=1),status=201)["token"] for scope in ("read","write")]
        def check(case, auth, status, message=None, project=c.project, challenge=None, organization=org):
            calls[case] += 1
            url = re.sub(r":\w+",lambda m:{":organizationId":str(organization),":projectId":project}.get(m[0],ABSENT),path)
            c.conn.request(method,url+"?projectId="+project,b'{}',{"Authorization":auth,"Content-Type":"application/json"})
            res = c.conn.getresponse()
            raw = res.read()
            value = json.loads(raw) if raw and "application/json" in res.getheader("content-type","") else raw.decode()
            expected = {"error":message} if message else ""
            if "/prometheus/" in path:
                expected = dict(status="error",errorType={401:"unauthorized",403:"forbidden"}[status],error=message or "Unauthorized")
            if "/loki/" in path:
                expected = message or "Unauthorized"
            if res.status != status or value != expected or res.getheader("www-authenticate") != challenge:
                failures[case,res.status,str(value)[:150],res.getheader("www-authenticate")].append(route)
        for route,_,chain in entries():
            method,path = route.split()
            if "UseAppAuth" not in chain or ("/loki/" in path and not os.getenv("LOKI")):
                continue
            check("anonymous","",401)
            check("invalid","Bearer invalid",401)
            if route not in policy:
                check("dashboard","Bearer "+tokens[0],403,DENIED)
            elif policy[route]=="Write":
                check("read","Bearer "+tokens[0],403,SCOPE, challenge='Bearer error="insufficient_scope", scope="traceway:write"')
                check("opt-in","Bearer "+tokens[1],403,DISABLED)
                check("foreign write","Bearer "+tokens[1],403,"You do not have access to this project",project=ABSENT)
            if "RequireWriteAccess" in chain:
                check("readonly","Bearer "+reader,403,"Your role in this project is read-only, so write operations are not permitted. An organization owner or admin can change it in Settings > Team Members.")
            if "RequireAdminAccess" in chain:
                check("admin","Bearer "+reader,403,"Admin or owner access required")
            if "RequireOrganizationAccess" in chain:
                check("membership","Bearer "+reader,403,"Organization membership required",organization=1234567)
            if "RequireProjectAccess" in chain:
                check("foreign","Bearer "+c.token,403,"Access denied",project=ABSENT)
            if "PrometheusErrors" in chain or "LokiErrors" in chain:
                basic=base64.b64encode(("user:"+tokens[0]).encode()).decode()
                check("basic","bAsIc "+basic,403,"Access denied",project=ABSENT)
    print(dict(calls))
    for k,v in failures.items():
        print(len(v),k,v[:3])
    if failures:
        raise SystemExit(1)


if __name__=="__main__":
    exercise()
