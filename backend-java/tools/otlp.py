"""Encodes OTLP requests, written as their JSON form, to protobuf. Standard library only."""
import struct

ANY = {}
KEY_VALUE = dict(key=(1, "string"), value=(2, ANY))
ANY.update(stringValue=(1, "string"), boolValue=(2, "bool"), intValue=(3, "varint"), doubleValue=(4, "double"),
           arrayValue=(5, dict(values=(1, [ANY]))), kvlistValue=(6, dict(values=(1, [KEY_VALUE]))), bytesValue=(7, "base64"))
RESOURCE = dict(attributes=(1, [KEY_VALUE]), droppedAttributesCount=(2, "varint"))
SCOPE = dict(name=(1, "string"), version=(2, "string"), attributes=(3, [KEY_VALUE]), droppedAttributesCount=(4, "varint"))
EVENT = dict(timeUnixNano=(1, "fixed64"), name=(2, "string"), attributes=(3, [KEY_VALUE]), droppedAttributesCount=(4, "varint"))
LINK = dict(traceId=(1, "hex"), spanId=(2, "hex"), traceState=(3, "string"), attributes=(4, [KEY_VALUE]),
            droppedAttributesCount=(5, "varint"), flags=(6, "fixed32"))
SPAN = dict(traceId=(1, "hex"), spanId=(2, "hex"), traceState=(3, "string"), parentSpanId=(4, "hex"), name=(5, "string"),
            kind=(6, "varint"), startTimeUnixNano=(7, "fixed64"), endTimeUnixNano=(8, "fixed64"), attributes=(9, [KEY_VALUE]),
            droppedAttributesCount=(10, "varint"), events=(11, [EVENT]), droppedEventsCount=(12, "varint"), links=(13, [LINK]),
            droppedLinksCount=(14, "varint"), status=(15, dict(message=(2, "string"), code=(3, "varint"))), flags=(16, "fixed32"))
LOG = dict(timeUnixNano=(1, "fixed64"), severityNumber=(2, "varint"), severityText=(3, "string"), body=(5, ANY),
           attributes=(6, [KEY_VALUE]), droppedAttributesCount=(7, "varint"), flags=(8, "fixed32"), traceId=(9, "hex"),
           spanId=(10, "hex"), observedTimeUnixNano=(11, "fixed64"), eventName=(12, "string"))
EXEMPLAR = dict(timeUnixNano=(2, "fixed64"), asDouble=(3, "double"), spanId=(4, "hex64"), traceId=(5, "hex64"),
                asInt=(6, "sfixed64"), filteredAttributes=(7, [KEY_VALUE]))
NUMBER = dict(startTimeUnixNano=(2, "fixed64"), timeUnixNano=(3, "fixed64"), asDouble=(4, "double"), exemplars=(5, [EXEMPLAR]),
              asInt=(6, "sfixed64"), attributes=(7, [KEY_VALUE]), flags=(8, "varint"))
HISTOGRAM = dict(startTimeUnixNano=(2, "fixed64"), timeUnixNano=(3, "fixed64"), count=(4, "fixed64"), sum=(5, "double"),
                 bucketCounts=(6, ["fixed64"]), explicitBounds=(7, ["double"]), exemplars=(8, [EXEMPLAR]),
                 attributes=(9, [KEY_VALUE]), flags=(10, "varint"), min=(11, "double"), max=(12, "double"))
BUCKETS = dict(offset=(1, "zigzag"), bucketCounts=(2, ["varint"]))
EXPONENTIAL = dict(attributes=(1, [KEY_VALUE]), startTimeUnixNano=(2, "fixed64"), timeUnixNano=(3, "fixed64"),
                   count=(4, "fixed64"), sum=(5, "double"), scale=(6, "zigzag"), zeroCount=(7, "fixed64"), positive=(8, BUCKETS),
                   negative=(9, BUCKETS), flags=(10, "varint"), exemplars=(11, [EXEMPLAR]), min=(12, "double"),
                   max=(13, "double"), zeroThreshold=(14, "double"))
QUANTILE = dict(quantile=(1, "double"), value=(2, "double"))
SUMMARY = dict(startTimeUnixNano=(2, "fixed64"), timeUnixNano=(3, "fixed64"), count=(4, "fixed64"), sum=(5, "double"),
               quantileValues=(6, [QUANTILE]), attributes=(7, [KEY_VALUE]), flags=(8, "varint"))
METRIC = dict(name=(1, "string"), description=(2, "string"), unit=(3, "string"), gauge=(5, dict(dataPoints=(1, [NUMBER]))),
              sum=(7, dict(dataPoints=(1, [NUMBER]), aggregationTemporality=(2, "varint"), isMonotonic=(3, "bool"))),
              histogram=(9, dict(dataPoints=(1, [HISTOGRAM]), aggregationTemporality=(2, "varint"))),
              exponentialHistogram=(10, dict(dataPoints=(1, [EXPONENTIAL]), aggregationTemporality=(2, "varint"))),
              summary=(11, dict(dataPoints=(1, [SUMMARY]))), metadata=(12, [KEY_VALUE]))


def _request(items, scoped, scoped_name, entry):
    scope = {"scope": (1, SCOPE), scoped_name: (2, [entry]), "schemaUrl": (3, "string")}
    return {items: (1, [{"resource": (1, RESOURCE), scoped: (2, [scope]), "schemaUrl": (3, "string")}])}


REQUESTS = dict(traces=_request("resourceSpans", "scopeSpans", "spans", SPAN),
                logs=_request("resourceLogs", "scopeLogs", "logRecords", LOG),
                metrics=_request("resourceMetrics", "scopeMetrics", "metrics", METRIC))


def _varint(n):
    n &= (1 << 64) - 1
    out = bytearray()
    while n > 127:
        out.append(n & 127 | 128)
        n >>= 7
    out.append(n)
    return bytes(out)


def _sized(raw):
    return 2, _varint(len(raw)) + raw


def _value(kind, value):
    """The wire type and bytes of one value."""
    if isinstance(kind, dict):
        return _sized(encode(kind, value))
    if kind == "string":
        return _sized(value.encode())
    if kind in ("hex", "hex64", "base64"):
        import base64
        return _sized(base64.b64decode(value) if kind != "hex" else bytes.fromhex(value))
    if kind == "bool":
        return 0, _varint(int(value))
    if kind == "zigzag":
        return 0, _varint(int(value) * 2 if int(value) >= 0 else -int(value) * 2 - 1)
    if kind == "varint":
        return 0, _varint(int(value))
    if kind == "double":
        return 1, struct.pack("<d", float(value))
    if kind == "fixed32":
        return 5, struct.pack("<I", int(value))
    return 1, struct.pack("<Q", int(value) & (1 << 64) - 1)


def encode(schema, message):
    out = b""
    for name, value in message.items():
        number, kind = schema[name]
        if not isinstance(kind, list):
            wire, raw = _value(kind, value)
            out += _varint(number << 3 | wire) + raw
        elif isinstance(kind[0], dict):
            for item in value:
                wire, raw = _value(kind[0], item)
                out += _varint(number << 3 | wire) + raw
        elif value:
            packed = b"".join(_value(kind[0], item)[1] for item in value)
            out += _varint(number << 3 | 2) + _varint(len(packed)) + packed
    return out
