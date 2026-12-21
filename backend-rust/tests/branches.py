"""List the statuses each Go handler and its guard chain can answer with, read from the Go source."""
from functools import lru_cache
from http import HTTPStatus
import re

from route_catalog import ROOT, entries

APP = ROOT/"backend/app"
PACKAGES = {"controllers": "controllers", "clientcontrollers": "controllers/clientcontrollers",
            "otelcontrollers": "controllers/otelcontrollers",
            "opampcontrollers": "controllers/opampcontrollers", "middleware": "middleware"}
NAMES = {re.sub(r"[^A-Za-z]", "", s.phrase.title()): s.value for s in HTTPStatus}
NAMES |= {"OK": 200, "RequestEntityTooLarge": 413, "RequestURITooLong": 414, "Teapot": 418,
          "UnprocessableEntity": 422, "RequestedRangeNotSatisfiable": 416}
STATUS = r"(?:http\.Status(\w+)|(\d{3}))\b"
MESSAGE = re.compile(r"\(\s*"+STATUS+r'\s*,\s*(?:gin\.H\{\s*"(?:error|message)":\s*|[\w.]*Errorf?\(\s*)?"((?:[^"\\]|\\.)*)"')
# The body guard answers these for every route that reads a body, so they are one shared check.
SHARED = {"RejectBindError": {400}, "RejectIngestBindError": {400}}


@lru_cache(None)
def functions(package):
    found = {}
    for path in sorted((APP/PACKAGES[package]).glob("*.go")):
        if path.name.endswith("_test.go"):
            continue
        pattern = r"(?ms)^func (?:\((?:(\w+) )?\*?(\w+)(?:\[[^\]]*\])?\) )?(\w+)(?:\[[^\]]*\])?\((.*?)^}"
        for receiver, kind, name, body in re.findall(pattern, path.read_text()):
            found.setdefault(kind+"."+name if kind else name, []).append((receiver, kind, body))
        for name, body in re.findall(r"(?ms)^var (\w+) = [\w.]+\(func\((.*?)^}\)", path.read_text()):
            found.setdefault(name, []).append(("", "", body))
    return found


def code(name, digits):
    return int(digits) if digits else NAMES.get(name)


def walk(package, name, seen, found):
    if (package, name) in seen:
        return
    seen.add((package, name))
    if name in SHARED:
        for status in SHARED[name]:
            found.setdefault(status, set())
        return
    known = functions(package)
    for receiver, kind, body in known.get(name) or known.get("Init"+name, []):
        for match in re.finditer(STATUS, body):
            if (status := code(*match.groups())) and (match[1] or re.search(r"[(,]\s*$", body[:match.start()])):
                found.setdefault(status, set())
        for match in MESSAGE.finditer(body):
            if status := code(match[1], match[2]):
                found.setdefault(status, set()).add(match[3])
        for callee in set(re.findall(r"(?<![\w.])([A-Za-z_]\w*)\(", body)):
            walk(package, callee, seen, found)
        for owner, callee in set(re.findall(r"\b(\w+)\.(\w+)\(", body)):
            if owner in PACKAGES:
                walk(owner, callee, seen, found)
            elif receiver and owner == receiver:
                walk(package, kind+"."+callee, seen, found)


def resolve(expression):
    """Map a routes.go handler or guard expression to a package and function name."""
    parts = re.sub(r"\(.*", "", expression).split(".")
    package = parts.pop(0) if parts[0] in PACKAGES else "controllers"
    if len(parts) == 2:
        for name in functions(package):
            if name.lower() == ".".join(parts).lower():
                return package, name
    return package, parts[-1]


def reachable(expression):
    found = {}
    walk(*resolve(expression), set(), found)
    return found


def routes():
    """Yield (route, handler, chain, handler statuses, guard statuses) for every Go route."""
    for route, handler, chain in entries():
        if " /api/" not in route or route.startswith("OPTIONS "):
            yield route, handler, chain, {}, {}
            continue
        guards = {}
        for guard in chain:
            name = re.sub(r"\(.*", "", guard)
            guards[name] = reachable(name if "." in name else "middleware."+name)
        yield route, handler, chain, reachable(handler), guards


if __name__ == "__main__":
    total = 0
    for route, handler, chain, own, guards in routes():
        total += len(set(own)-{500})
        print(route, handler, {s: sorted(m) for s, m in sorted(own.items())},
              {g: sorted(s) for g, s in guards.items()})
    print(total)
