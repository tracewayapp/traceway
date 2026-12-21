"""Join the Go route inventory with matched integration cases and per-request SQL traces."""
from collections import defaultdict
from pathlib import Path
import re
import subprocess
import sys
from route_catalog import ROOT, entries

RUST = ROOT / "backend-rust"
GROUPS = {
    "native": "Client Recordings", "profiles/mod": "ProfileIngest", "profiles/read": "Profile",
    "ingest": "Otel", "sdk/wire": "Opamp", "account": "Project UserPreference",
    "overview": "HealthDeep MetricRecord Dashboard Metrics OrganizationOverview",
    "metrics": "MetricQuery", "query/mod": "PrometheusAPI", "query/loki": "LokiAPI",
    "dashboards/mod": "Dashboards DashboardTemplate",
    "details": "Endpoint EndpointDetail Task TaskDetail DistributedTrace",
    "sessions/visitor": "getVisitorPaths", "sessions/mod": "Session SessionDetail",
    "sessions/timeline": "SessionTimeline", "ai/mod": "AiTrace", "spans": "GetOtelSpan SpanExplorer",
    "logs": "Log", "issues": "ExceptionStackTrace", "auth": "Auth", "recovery": "Invitation PasswordReset",
    "sso": "OAuth", "device": "DeviceAuth", "oauth": "OauthAuthorize", "tokens": "PAT AgentConnection",
    "setup": "SetupToken Setup", "members": "Organization Member", "symbols": "SourceMap Symbols",
    "monitor/mod": "NotificationChannel NotificationRule NotificationHistory SyntheticCheck",
    "slo/mod": "SLO", "monitor/runner": "SyntheticRunner", "monitor/status": "StatusPage Incident",
    "documents": "PostMortem", "sdk/mod": "SdkConfig", "filters": "SavedFilter",
    "monitor/paging/mod": "Team EscalationPolicy", "monitor/paging/schedules": "Oncall",
    "monitor/paging/pages": "Page Ack", "monitor/paging/contacts": "ContactMethod UserNotificationRule",
    "monitor/mail": "EmailPreview",
}
FILES = {name: file for file, names in GROUPS.items() for name in names.split()}
SPECIAL = {
    "projects/batch": "setup", "projects/source-map-token": "main", "has-organizations": "main",
    "me/login-bundle": "account", "organizations": "sso", "otel/v1development/profiles": "profiles/mod",
    "auth/token": "auth", "auth/device/token": "auth", "auth/logout": "auth",
    "synthetics/screenshot": "monitor/runner", "synthetics/output": "monitor/runner",
    "endpoints/grouped": "groups", "tasks/grouped": "groups", "endpoints/slow": "account",
    "oncall/current": "monitor/paging/mod", "organizations/:organizationId/oncall/now": "monitor/paging/mod",
}


def module(route, handler):
    method, path = route.split()
    if method == "OPTIONS":
        return "routes"
    if not path.startswith("/api/"):
        if path.startswith(("/mcp","/.well-known")):
            return "mcp"
        return "main" if path in ("/health","/version") else "frontend"
    key = path[5:]
    if key in SPECIAL:
        return SPECIAL[key]
    if "embed" in key:
        return "dashboards/embed"
    if "widgets" in key:
        return "dashboards/widgets"
    parts = handler.split(".")
    controller = parts[-2] if len(parts)>1 else parts[0]
    return FILES[controller.removesuffix("Controller")]


def read(directory, kind, schema):
    traces = defaultdict(lambda: defaultdict(set))
    tests = defaultdict(set)
    for line in (directory/(kind+".sql")).read_text().splitlines():
        method, path, status, *names = line.split()
        traces[method+" "+path][status] |= schema.intersection(names)
    for line in (directory/(kind+".evidence")).read_text().splitlines():
        method, path, status, test = line.split()
        assert (RUST/"tests"/test).is_file(), test
        tests[method+" "+path].add((status,test))
    return traces, tests


def controller(route):
    return " /api/" in route and not route.startswith("OPTIONS ")


# Runtime evidence covers the same externally visible effect through a different SQL path.
REVIEWED = {
    "DELETE /api/dashboards/:id": {
        "project_dashboards", "starred_dashboard_widgets",
    },
    "DELETE /api/synthetics/checks/:id": {"notification_channels"},
    "POST /api/post-mortems": {"synthetic_checks"},
}
ACCESS = {"users","projects","organizations","organization_users","project_user_roles",
          "personal_access_tokens","agent_write_events"}


PRIMARY = {
    "POST /api/report":"native.py", "POST /api/recordings":"symbols.py",
    "POST /api/otel/v1/traces":"traces.py", "POST /api/otel/v1/metrics":"contract.py",
    "POST /api/otel/v1/logs":"contract.py", "POST /api/metrics/query":"queries.py",
    "GET /api/health/deep":"gates.py", "POST /api/runners/results/:runId":"runner.py",
    "DELETE /api/projects":"cancellation.py", "POST /api/logs":"contract.py",
    "POST /api/register":"contract.py", "POST /api/login":"contract.py",
    "GET /api/projects":"contract.py", "GET /api/has-organizations":"contract.py",
    "POST /api/personal-access-tokens":"tokens.py",
}
NON_SQL = {
    "GET /api/auth/providers", "GET /api/email-preview", "GET /api/email-preview/:template",
    "POST /api/recordings", "POST /api/sourcemaps/upload", "POST /api/symbols/upload",
}


def generate(directory, output=RUST/"ENDPOINTS.md"):
    schema = set()
    for db in ["sqlite","sqlite_telemetry"]:
        for file in (ROOT/"backend/app/migrations"/db).glob("*.sql"):
            schema.update(re.findall(r'(?i)CREATE TABLE\s+(?:IF NOT EXISTS )?[`"]?(\w+)',file.read_text()))
    go, a = read(directory,"go",schema)
    rust, b = read(directory,"rust",schema)
    routes = list(entries())
    keys = {k for k, _, _ in routes}
    assert len(keys) == len(routes), "Duplicate Go route"
    registered = set()
    for file in ["routes.txt","loki.txt"]:
        for line in (RUST/"src"/file).read_text().splitlines():
            method, path = line.split()
            registered.add(method+" /api"+path)
    expected = {k for k in keys if controller(k)}
    assert registered == expected, registered ^ expected
    auth = {row.split(" ",1)[1] for row in (RUST/"src/app_routes.txt").read_text().splitlines()}
    assert auth == {k for k,_,chain in routes if "UseAppAuth" in chain}
    pending = []
    lines = []
    section = None
    for route, handler, chain in routes:
        group = "Origin and fallback" if " /api/" not in route else "Go API and preflights"
        if group != section:
            lines.extend(["","## "+group,""])
            section = group
        file = "src/"+module(route, handler)+".rs"
        assert (RUST/file).is_file(), file
        matched = a[route] & b[route]
        info = []
        if controller(route):
            matched = {(s,t) for s,t in matched if s in go[route] and s in rust[route]}
            statuses = {s for s,_ in matched}
            g, r = (set().union(*(source[route][s] for s in statuses)) for source in [go,rust])
            if not ((g | r) - ACCESS):
                common = g & r
            else:
                common = (g & r) - ACCESS
            missing = g - r - ACCESS
            extra = r - g - ACCESS
            for label, tables in (("Both",common), ("Go only",missing), ("Rust only",extra)):
                if tables:
                    info.append(label+" "+", ".join(sorted(tables)))
            if not info:
                info.append("No shared domain SQL observed")
                if route not in NON_SQL:
                    pending.append(route)
            if missing - REVIEWED.get(route,set()):
                pending.append(route)
        if not matched:
            pending.append(route)
        state = " " if route in pending else "x"
        primary = PRIMARY.get(route, file.split("/")[-1].replace(".rs",".py"))
        cases = sorted({t for _,t in matched},
                       key=lambda t:(t != primary, t in ("middleware.py","cli_positive.py","contract.py"),t))
        tests = " ".join(f"[{t}](tests/{t})" for t in cases[:3])
        codes = ", ".join(sorted({s for s,_ in matched}))
        lines.append(f"- [{state}] `{route}` · `{handler}` → [{file}]({file}) · {codes} {tests}".rstrip())
        if chain:
            lines.append("  <br>Guards · "+" → ".join(f"`{x}`" for x in chain))
        if info:
            lines.append("  <br>SQL · "+" · ".join(info))
    pending = set(pending)
    title = f"# Endpoint audit\n\n{len(routes)-len(pending)} of {len(routes)} entries checked. "
    kinds = [r.split()[0] == "OPTIONS" and "preflight" or r.split()[1].startswith("/api/") and "api"
             or r.startswith("* ") and "fallback" or "origin" for r, *_ in routes]
    go = subprocess.run(["git", "log", "-1", "--format=%h", "--", "backend", "cli"], cwd=ROOT,
                        capture_output=True, text=True).stdout.strip()
    intro = f"""The inventory includes {kinds.count("api")} API handlers of the Go source at `{go}`, {kinds.count("preflight")} API preflights, {kinds.count("origin")} origin routes and the fallback. See [middleware](MIDDLEWARE.md) for the global and per-route checks.

A check means both servers passed a common test with the same expected status. API handlers also need an entry in the Rust router, the Go app-auth classification and matching successful runtime dispatch traces. The links show the Go handler name, the principal Rust module and up to three shared test drivers. A test may exercise a route while setting up another operation. The checks cover those scenarios only. They do not prove every branch, response field, transaction or query equivalent.

Run `./audit.sh` to regenerate this file. The SQLite probes collect table names from synchronous statements in successful requests, grouped by method, route and matched status. Both, Go only and Rust only describe observed sets. Common identity and permission lookups are suppressed when showing domain data. SQL text, parameter values, user data and tokens are never written to the report. SQL tracing cannot see work on independent background threads, cache hits, all statements inside triggers, or every cascade. For example, Go flushes promoted spans in workers. The [trace tests](tests/traces.py) check their persisted results separately.

The six entries without shared SQL cover provider configuration, two email previews and three file upload paths. [Replay](tests/symbols.py), [storage queue](tests/upload_queue.py) and [symbolication](tests/dwarf.py) tests check downstream effects outside the synchronous SQL trace.

The following differences in direct SQL were reviewed.

- Dashboard deletion uses foreign-key cascades for assignments and stars in Rust. See SQLite migrations 0026 and 0028.
- Check deletion resolves pages by project, rule type and deduplication key directly. The Go rule lookup also joins channels. [Runner tests](tests/runner.py) verify that active pages close.
- Post-mortem creation checks incident project ownership directly and joins status pages for manual incidents. Go also looks up the synthetic check. See [document tests](tests/documents.py) and [runner tests](tests/runner.py).
- Additional Rust reads and inline writes appear under Rust only. They can affect latency. The [storage suites](tests/pgch.sh) and [DuckDB tests](tests/duckdb.sh) exercise selected paths on the other stores.

Static asset tests include the missing-file fallback for `/assets/*filepath`. There are no files in that subtree of the reference bundle. The fallback test includes the API-only 404. See [the validation limits](README.md#what-the-tests-cover) before using this as release evidence.
"""
    output.write_text(title+intro+"\n".join(lines)+"\n")
    print(title.strip())
    if pending:
        raise SystemExit("Unverified routes\n"+"\n".join(sorted(pending)))


if __name__ == "__main__":
    generate(Path(sys.argv[1]))
