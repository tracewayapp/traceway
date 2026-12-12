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
            assert group == "prometheus"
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
    covered = hits(reference / "go.requests", all_routes) & hits(reference / "rust.requests", all_routes)
    print(f"Direct HTTP tests reached {len(covered)} of {len(all_routes)} controller routes on both servers.")
    if "--missing" in sys.argv:
        print(*sorted(all_routes - covered), sep="\n")
    with tempfile.TemporaryDirectory() as home:
        for name in ("traceway", "traceway-write"):
            go = commands(reference / name, home)
            rust = commands(release / name, home)
            print(f"{name} advertises {len(go & rust)} of {len(go)} Go leaf commands.")
            if "--missing" in sys.argv:
                print(*sorted(go - rust), sep="\n")


if __name__ == "__main__":
    report(Path(sys.argv[1]).resolve(), Path(sys.argv[2]).resolve())
