"""Record what each test request was answered with, so both servers' answers can be compared."""
from http.client import HTTPConnection, HTTPResponse
import json
import os
from pathlib import Path
import re
import sys

from route_catalog import entries

NOISE = [(re.compile(r"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"), "<id>"),
         (re.compile(r"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d+)?(?:Z|[+-]\d\d:\d\d)"), "<time>"),
         (re.compile(r"(?:127\.0\.0\.1|localhost|\[::1\]):\d+"), "<host>"),
         (re.compile(r"eyJ[\w-]*\.[\w-]+\.[\w-]+"), "<jwt>"),
         (re.compile(r"\b(?=[\w-]*\d)(?=[\w-]*[A-Za-z])[\w-]{20,}\b"), "<token>"),
         # A range from the epoch to now: its minutes and seconds depend on when the request ran.
         (re.compile(r"\d{5,}h\d+m\d+(?:\.\d+)?s"), "<epoch range>"),
         (re.compile(r"\d{5,}"), "<n>")]
HEADERS = ("Content-Type", "Location", "WWW-Authenticate", "Cache-Control", "Content-Disposition",
           "Content-Encoding")
written = set()
patterns = None


def template(method, path):
    global patterns
    if patterns is None:
        patterns = []
        for route, _, _ in sorted(entries(), key=lambda e: (e[0].count(":"), "*" in e[0])):
            if route != "* NoRoute":
                source = re.sub(r":\w+", "[^/]+", re.escape(route).replace(r"\:", ":"))
                patterns.append((route, re.compile(re.sub(r"\\\*\w+", ".+", source))))
    request = method+" "+path.split("?", 1)[0]
    return next((route for route, pattern in patterns if pattern.fullmatch(request)), "* NoRoute")


def normalize(text):
    text = text.replace("\u00a0", " ")
    for pattern, name in NOISE:
        text = pattern.sub(name, text)
    return text


def shape(value, path, found):
    if isinstance(value, dict):
        found.add(path+":object")
        if len(value) > 1:
            found.add(path+":keys "+",".join(normalize(key) for key in value))
        for key, item in value.items():
            shape(item, path+"."+normalize(key), found)
    elif isinstance(value, list):
        found.add(path+":list")
        for item in value:
            shape(item, path+"[]", found)
    else:
        kind = {type(None): "null", bool: "bool", int: "int", float: "float", str: "str"}[type(value)]
        found.add(path+":"+kind)


def record(filename, method, path, status, raw, headers):
    route = template(method, path)
    content = headers.get("Content-Type", "")
    found = {f"^{name}: {normalize(headers[name])}" for name in HEADERS if name in headers}
    if "Retry-After" in headers:
        found.add("^Retry-After")
    parsed = None
    if raw and "json" in content:
        try:
            parsed = json.loads(raw)
        except ValueError:
            pass
    if 200 <= status < 300:
        if parsed is None:
            found.add(":"+content.split(";")[0] if raw else ":empty")
        else:
            shape(parsed, "", found)
    elif parsed is None:
        found.add("="+normalize(raw[:300].decode(errors="replace")))
    else:
        found.add("="+normalize(json.dumps(parsed)))
    test = Path(sys.argv[0]).name
    lines = {json.dumps([route, status, test, item]) for item in found}-written
    written.update(lines)
    if lines:
        with open(filename, "a") as out:
            out.write("".join(line+"\n" for line in sorted(lines)))


def install(filename):
    """Record every response a test reads to its end, whichever helper made the request."""
    request, respond, read = HTTPConnection.putrequest, HTTPConnection.getresponse, HTTPResponse.read

    def putrequest(self, method, url, *args, **kwargs):
        self.asked = method, url
        return request(self, method, url, *args, **kwargs)

    def getresponse(self):
        response = respond(self)
        response.asked = getattr(self, "asked", None)
        return response

    def finish(self, amt=None):
        raw = read(self, amt)
        if amt is None and getattr(self, "asked", None):
            (method, url), self.asked = self.asked, None
            record(filename, method, url, self.status, raw, self.headers)
        return raw

    HTTPConnection.putrequest, HTTPConnection.getresponse, HTTPResponse.read = putrequest, getresponse, finish


if filename := os.getenv("TEST_BRANCH_FILE"):
    install(filename)
