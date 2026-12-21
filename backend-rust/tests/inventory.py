"""Measure breadth of the port separately from per-scenario assertions."""
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile


def routes():
    source = (Path(__file__).resolve().parents[2] / "backend/app/controllers/routes.go").read_text()
    groups = {"router": ""}
    for name, prefix in re.findall(r'(\w+) := router.Group\("([^"]+)"', source):
        groups[name] = prefix
    found = set()
    for line in source.splitlines():
        match = re.match(r'\s*(\w+)\.(GET|POST|DELETE|PUT|PATCH|Match|Handle)\([^"]*"([^"]+)"', line)
        if not match:
            continue
        group, method, path = match.groups()
        if method == "Handle":
            methods = ["GET", "POST"]
        elif method == "Match":
            assert "postPreflight" in line
            methods = ["POST"]
        else:
            methods = [method]
        for verb in methods:
            found.add(f"{verb} {groups[group]}{path}")
    return found


def hits(filename, all_routes):
    def specificity(route):
        return route.count(":")
    patterns = [(route, re.compile(re.sub(r":\w+", "[^/]+", route)))
                for route in sorted(all_routes, key=specificity)]
    result = set()
    for request in set(Path(filename).read_text().splitlines()):
        route = next((name for name, pattern in patterns if pattern.fullmatch(request)), None)
        if route is None:
            raise ValueError(f"No matching Go route for {request}")
        result.add(route)
    return result


def commands(binary, home, path=()):
    output = subprocess.check_output([binary, *path, "--help"], cwd=home, text=True,
                                     env={"HOME":home, "PATH":os.environ["PATH"]})
    section = re.search(r"(?m)^(?:Available )?Commands:\n((?: +[^\n]+\n)+)", output)
    children = set()
    if section:
        children = set(re.findall(r"(?m)^  ([\w-]+)(?=\s|$)", section.group(1)))
        children -= {"help", "completion"}
    if not children:
        return {" ".join(path)}
    return set().union(*(commands(binary, home, (*path, child)) for child in children))


def report(reference, release):
    all_routes = routes()
    source = Path(__file__).resolve().parents[1] / "src"
    manifest = {line for name in ("routes.txt", "loki.txt") for line in (source / name).read_text().splitlines()}
    if manifest != all_routes:
        raise SystemExit("The Rust router manifest differs from the Go route list.")
    covered = hits(reference / "go.requests", all_routes) & hits(reference / "rust.requests", all_routes)
    print(f"Direct HTTP tests reached {len(covered)} of {len(all_routes)} controller routes on both servers.")
    gaps = {"HTTP calls without a shared success": sorted(all_routes - covered)}
    if "--missing" in sys.argv:
        print(*sorted(all_routes - covered), sep="\n")
    with tempfile.TemporaryDirectory() as home:
        for name in ("traceway", "traceway-write"):
            go = commands(reference / name, home)
            rust = commands(release / name, home)
            print(f"{name} advertises {len(go & rust)} of {len(go)} Go leaf commands.")
            gaps[f"{name} commands missing from Rust help"] = sorted(go - rust)
            if "--missing" in sys.argv:
                print(*sorted(go - rust), sep="\n")

    if "--report" in sys.argv:
        lines = [
            "# Controller and CLI coverage",
            "",
            "Run `./check.sh --report` in the Rust workspace to regenerate this file. The reference is the Go checkout in the same worktree. The separate LogQL branch is outside this inventory.",
            "",
            "The lists below report any missing successful controller calls or command names. The controller checks use direct calls to the two SQLite servers. The CLI inventory compares visible leaf commands. The separate cli_positive.py suite requires a successful workflow for each command in both editions. These inventories do not enumerate all payloads, permissions, side effects or error cases. Root handlers, workers and embedded APIs need separate coverage.",
        ]
        for group, items in gaps.items():
            lines.extend(["", f"## {group} ({len(items)})", ""])
            lines.extend([f"- `{item}`" for item in items] or ["None."])
        target = Path(__file__).resolve().parents[1] / "PARITY.md"
        target.write_text("\n".join(lines)+"\n")
    if "--require-coverage" in sys.argv and any(gaps.values()):
        raise SystemExit("The Go controller and CLI inventories still contain uncovered entries.")


if __name__ == "__main__":
    report(Path(sys.argv[1]).resolve(), Path(sys.argv[2]).resolve())
