"""An OTLP/HTTP receiver that records what a self-monitored server exports, decoded from protobuf or JSON."""
import gzip
import json
import struct
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

KV = {1: ("key", "str"), 2: ("value", "AnyValue")}
SCHEMA = {
    "AnyValue": {1: ("stringValue", "str"), 2: ("boolValue", "bool"), 3: ("intValue", "int"),
                 4: ("doubleValue", "double"), 5: ("arrayValue", "ArrayValue"), 6: ("kvlistValue", "KvList"),
                 7: ("bytesValue", "bytes")},
    "ArrayValue": {1: ("values", "AnyValue*")},
    "KvList": {1: ("values", "KeyValue*")},
    "KeyValue": KV,
    "Resource": {1: ("attributes", "KeyValue*")},
    "Scope": {1: ("name", "str"), 2: ("version", "str"), 3: ("attributes", "KeyValue*")},
    "traces": {1: ("resourceSpans", "ResourceSpans*")},
    "ResourceSpans": {1: ("resource", "Resource"), 2: ("scopeSpans", "ScopeSpans*"), 3: ("schemaUrl", "str")},
    "ScopeSpans": {1: ("scope", "Scope"), 2: ("spans", "Span*"), 3: ("schemaUrl", "str")},
    "Span": {1: ("traceId", "hex"), 2: ("spanId", "hex"), 3: ("traceState", "str"), 4: ("parentSpanId", "hex"),
             5: ("name", "str"), 6: ("kind", "int"), 7: ("startTimeUnixNano", "fixed64"),
             8: ("endTimeUnixNano", "fixed64"), 9: ("attributes", "KeyValue*"), 11: ("events", "Event*"),
             13: ("links", "Link*"), 15: ("status", "Status"), 16: ("flags", "fixed32")},
    "Event": {1: ("timeUnixNano", "fixed64"), 2: ("name", "str"), 3: ("attributes", "KeyValue*")},
    "Link": {1: ("traceId", "hex"), 2: ("spanId", "hex"), 4: ("attributes", "KeyValue*")},
    "Status": {2: ("message", "str"), 3: ("code", "int")},
    "logs": {1: ("resourceLogs", "ResourceLogs*")},
    "ResourceLogs": {1: ("resource", "Resource"), 2: ("scopeLogs", "ScopeLogs*"), 3: ("schemaUrl", "str")},
    "ScopeLogs": {1: ("scope", "Scope"), 2: ("logRecords", "LogRecord*"), 3: ("schemaUrl", "str")},
    "LogRecord": {1: ("timeUnixNano", "fixed64"), 2: ("severityNumber", "int"), 3: ("severityText", "str"),
                  5: ("body", "AnyValue"), 6: ("attributes", "KeyValue*"), 8: ("flags", "fixed32"),
                  9: ("traceId", "hex"), 10: ("spanId", "hex"), 11: ("observedTimeUnixNano", "fixed64"),
                  12: ("eventName", "str")},
    "metrics": {1: ("resourceMetrics", "ResourceMetrics*")},
    "ResourceMetrics": {1: ("resource", "Resource"), 2: ("scopeMetrics", "ScopeMetrics*"), 3: ("schemaUrl", "str")},
    "ScopeMetrics": {1: ("scope", "Scope"), 2: ("metrics", "Metric*"), 3: ("schemaUrl", "str")},
    "Metric": {1: ("name", "str"), 2: ("description", "str"), 3: ("unit", "str"), 5: ("gauge", "Gauge"),
               7: ("sum", "Sum"), 9: ("histogram", "Histogram"), 10: ("exponentialHistogram", "Histogram"),
               11: ("summary", "Gauge")},
    "Gauge": {1: ("dataPoints", "NumberDataPoint*")},
    "Sum": {1: ("dataPoints", "NumberDataPoint*"), 2: ("aggregationTemporality", "int"), 3: ("isMonotonic", "bool")},
    "Histogram": {1: ("dataPoints", "HistogramDataPoint*"), 2: ("aggregationTemporality", "int")},
    "NumberDataPoint": {2: ("startTimeUnixNano", "fixed64"), 3: ("timeUnixNano", "fixed64"), 4: ("asDouble", "double"),
                        6: ("asInt", "sfixed64"), 7: ("attributes", "KeyValue*")},
    "HistogramDataPoint": {2: ("startTimeUnixNano", "fixed64"), 3: ("timeUnixNano", "fixed64"), 4: ("count", "fixed64"),
                           5: ("sum", "double"), 9: ("attributes", "KeyValue*")},
}


def _varint(b, i):
    n = shift = 0
    while True:
        c = b[i]
        i += 1
        n |= (c & 0x7F) << shift
        shift += 7
        if c < 0x80:
            return n, i


def decode(b, kind):
    out, i, schema = {}, 0, SCHEMA[kind]
    while i < len(b):
        tag, i = _varint(b, i)
        field, wire = tag >> 3, tag & 7
        if wire == 0:
            raw, i = _varint(b, i)
        elif wire == 1:
            raw, i = b[i:i + 8], i + 8
        elif wire == 5:
            raw, i = b[i:i + 4], i + 4
        elif wire == 2:
            n, i = _varint(b, i)
            raw, i = b[i:i + n], i + n
        else:
            raise ValueError(f"wire type {wire}")
        if field not in schema:
            continue
        name, typ = schema[field]
        many = typ.endswith("*")
        typ = typ.rstrip("*")
        if typ == "str":
            v = raw.decode()
        elif typ == "bool":
            v = bool(raw)
        elif typ == "int":
            v = raw - (1 << 64) if raw >= 1 << 63 else raw
        elif typ == "double":
            v = struct.unpack("<d", raw)[0]
        elif typ == "fixed64":
            v = struct.unpack("<Q", raw)[0]
        elif typ == "sfixed64":
            v = struct.unpack("<q", raw)[0]
        elif typ == "fixed32":
            v = struct.unpack("<I", raw)[0]
        elif typ == "hex":
            v = raw.hex()
        elif typ == "bytes":
            v = raw
        else:
            v = decode(raw, typ)
        if many:
            out.setdefault(name, []).append(v)
        else:
            out[name] = v
    return out


def value(v):
    if v is None:
        return None
    for k, x in v.items():
        if k == "intValue":
            return int(x)
        if k == "arrayValue":
            return [value(e) for e in x.get("values", [])]
        return x
    return None


def attrs(items):
    return {a["key"]: value(a.get("value")) for a in items or []}


class Sink:
    """Records each export as (signal, headers, resource, scope, item) rows."""

    def __init__(self):
        self.lock = threading.Lock()
        self.requests = []
        # How many exports to answer with a 503 first.
        self.refuse = 0
        self.spans, self.logs, self.metrics = [], [], []
        sink = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def do_POST(self):
                if self.headers.get("Transfer-Encoding", "").lower() == "chunked":
                    body = b""
                    while size := int(self.rfile.readline().split(b";")[0], 16):
                        body += self.rfile.read(size)
                        self.rfile.readline()
                    while self.rfile.readline() not in (b"\r\n", b"\n", b""):
                        pass
                else:
                    body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
                if sink.refuse > 0:
                    sink.refuse -= 1
                    self.send_response(503)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                signal = self.path.rstrip("/").rsplit("/", 1)[-1]
                headers = {k.lower(): v for k, v in self.headers.items()}
                if headers.get("content-encoding") == "gzip":
                    body = gzip.decompress(body)
                if "json" in headers.get("content-type", ""):
                    message = json.loads(body)
                else:
                    message = decode(body, signal)
                sink.add(self.path, signal, headers, message)
                self.send_response(200)
                self.send_header("Content-Type", headers.get("content-type", "application/x-protobuf"))
                self.send_header("Content-Length", "0")
                self.end_headers()

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.server.server_address[1]
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()

    def add(self, path, signal, headers, message):
        with self.lock:
            self.requests.append((path, signal, headers))
            key = {"traces": ("resourceSpans", "scopeSpans", "spans", self.spans),
                   "logs": ("resourceLogs", "scopeLogs", "logRecords", self.logs),
                   "metrics": ("resourceMetrics", "scopeMetrics", "metrics", self.metrics)}.get(signal)
            if not key:
                return
            outer, middle, inner, rows = key
            for r in message.get(outer, []):
                resource = attrs(r.get("resource", {}).get("attributes"))
                for s in r.get(middle, []):
                    scope = s.get("scope", {})
                    for item in s.get(inner, []):
                        rows.append((resource, scope, item))
