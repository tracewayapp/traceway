import type { ReactNode } from "react";

const ID_COLORS: Record<string, string> = {
  traceId: "var(--tw-id-trace)",
  spanId: "var(--tw-id-span)",
  parentSpanId: "var(--tw-id-parent)",
};

// Pretty-printed OTLP spends five lines on every attribute; keep each on one.
export function compactJson(json: string): string {
  return json
    .replace(
      /\{\s*"key": ("[^"]*"),\s*"value": \{\s*("\w+"): ([^\n]*?)\s*\}\s*\}/g,
      '{ "key": $1, "value": { $2: $3 } }',
    )
    .replace(/\{\s*("(?:name|code)": [^\n]*?)\s*\}/g, "{ $1 }")
    .replace(
      /"status": \{\s*"code": (\d),\s*("message": "[^"]*")\s*\}/g,
      '"status": { "code": $1, $2 }',
    );
}

// A small JSON highlighter: the three id fields keep one color each, so the
// shared trace id and the parent links stand out across both batches.
export function highlightJson(json: string): ReactNode[] {
  const out: ReactNode[] = [];
  const re = /("(?:[^"\\]|\\.)*")(\s*:)?|(-?\d+(?:\.\d+)?)|([{}[\],])/g;
  let last = 0;
  let key = "";
  let m: RegExpExecArray | null;
  let i = 0;
  while ((m = re.exec(json))) {
    if (m.index > last) out.push(json.slice(last, m.index));
    if (m[1] && m[2]) {
      key = m[1].slice(1, -1);
      out.push(
        <span key={i++} style={{ color: ID_COLORS[key] ?? "var(--tw-fg-2)" }}>
          {m[1]}
        </span>,
        m[2],
      );
    } else if (m[1]) {
      const id = key in ID_COLORS;
      out.push(
        <span
          key={i++}
          style={{
            color: ID_COLORS[key] ?? "var(--tw-json-string)",
            fontWeight: id ? 600 : 400,
          }}
        >
          {m[1]}
        </span>,
      );
      key = "";
    } else if (m[3]) {
      out.push(
        <span key={i++} style={{ color: "var(--tw-fg-0)" }}>
          {m[3]}
        </span>,
      );
      key = "";
    } else {
      out.push(
        <span key={i++} style={{ color: "var(--tw-fg-3)" }}>
          {m[4]}
        </span>,
      );
    }
    last = re.lastIndex;
  }
  out.push(json.slice(last));
  return out;
}
