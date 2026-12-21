// The demo shop's confirmation-email trace from /images/tracing/trace-waterfall.png.
// The trace id, the recommendations.fetch span id, names and durations are the
// screenshot's; the other span ids and the sub-millisecond offsets are filled in.

export const TRACE_ID = "64134453c19a6da0661990588aab9d5b";
const TRACE_START_NS = BigInt("1796239568000000000");

export type Service = "shop-worker" | "shop-backend";
export type Kind = "SERVER" | "CLIENT" | "INTERNAL" | "CONSUMER";

export type DemoSpan = {
  spanId: string;
  parentSpanId: string;
  name: string;
  // What Traceway shows in the waterfall, when it differs from the span name.
  label?: string;
  service: Service;
  kind: Kind;
  startMs: number;
  durationMs: number;
  error?: string;
  attributes?: Record<string, string | number>;
};

export const SPANS: DemoSpan[] = [
  {
    spanId: "a1f03c9e7b2d4415",
    parentSpanId: "",
    name: "orders.send_confirmation_email",
    service: "shop-worker",
    kind: "CONSUMER",
    startMs: 0,
    durationMs: 1940,
    error: "451 4.7.1 mail provider rate limit exceeded, try again later",
    attributes: {
      "messaging.system": "redis",
      "messaging.destination.name": "mailers",
      "messaging.operation.type": "process",
    },
  },
  {
    spanId: "5c2e8b71d09a3f62",
    parentSpanId: "a1f03c9e7b2d4415",
    name: "GET /api/products/:id",
    service: "shop-worker",
    kind: "CLIENT",
    startMs: 1,
    durationMs: 1598,
    attributes: {
      "http.request.method": "GET",
      "url.full": "http://shop.shoply.localhost:8090/api/products/7",
      "http.response.status_code": 200,
    },
  },
  {
    spanId: "e7d41a0c92b65f38",
    parentSpanId: "5c2e8b71d09a3f62",
    name: "GET /api/products/:id",
    service: "shop-backend",
    kind: "SERVER",
    startMs: 2,
    durationMs: 1594,
    attributes: {
      "http.request.method": "GET",
      "http.route": "/api/products/:id",
      "http.response.status_code": 200,
    },
  },
  {
    spanId: "3f9a2c6e81d70b54",
    parentSpanId: "e7d41a0c92b65f38",
    name: "db.query",
    label:
      "SELECT id, name, description, price_cents, image_url, stock, category_id FROM products WHERE id = ?",
    service: "shop-backend",
    kind: "INTERNAL",
    startMs: 3,
    durationMs: 0.062,
    attributes: { "db.system": "sqlite" },
  },
  {
    spanId: "0b84d5f2a63c9e17",
    parentSpanId: "e7d41a0c92b65f38",
    name: "db.query",
    label: "SELECT name FROM categories WHERE id = ?",
    service: "shop-backend",
    kind: "INTERNAL",
    startMs: 4,
    durationMs: 0.013,
    attributes: { "db.system": "sqlite" },
  },
  {
    spanId: "9d2f60e3b4a8c751",
    parentSpanId: "e7d41a0c92b65f38",
    name: "load_reviews",
    service: "shop-backend",
    kind: "INTERNAL",
    startMs: 5,
    durationMs: 931,
  },
  {
    spanId: "74c1e9a2f05b3d86",
    parentSpanId: "9d2f60e3b4a8c751",
    name: "db.query",
    label: "SELECT id FROM reviews WHERE product_id = ?",
    service: "shop-backend",
    kind: "INTERNAL",
    startMs: 6,
    durationMs: 0.013,
    attributes: { "db.system": "sqlite" },
  },
  {
    spanId: "c63b0f8d4e2a1975",
    parentSpanId: "9d2f60e3b4a8c751",
    name: "db.query",
    label: "SELECT id, product_id, rating, body FROM reviews WHERE id = ?",
    service: "shop-backend",
    kind: "INTERNAL",
    startMs: 300,
    durationMs: 0.301,
    attributes: { "db.system": "sqlite" },
  },
  {
    spanId: "2e95a7c3d1f0b648",
    parentSpanId: "9d2f60e3b4a8c751",
    name: "db.query",
    label: "SELECT id, product_id, rating, body FROM reviews WHERE id = ?",
    service: "shop-backend",
    kind: "INTERNAL",
    startMs: 520,
    durationMs: 0.122,
    attributes: { "db.system": "sqlite" },
  },
  {
    spanId: "f1087b4e6c9d2a35",
    parentSpanId: "9d2f60e3b4a8c751",
    name: "db.query",
    label: "SELECT id, product_id, rating, body FROM reviews WHERE id = ?",
    service: "shop-backend",
    kind: "INTERNAL",
    startMs: 740,
    durationMs: 0.066,
    attributes: { "db.system": "sqlite" },
  },
  {
    spanId: "6a4d3e0f8b1c7592",
    parentSpanId: "9d2f60e3b4a8c751",
    name: "db.query",
    label: "SELECT id, product_id, rating, body FROM reviews WHERE id = ?",
    service: "shop-backend",
    kind: "INTERNAL",
    startMs: 930,
    durationMs: 0.086,
    attributes: { "db.system": "sqlite" },
  },
  {
    spanId: "8d74f28e65014445",
    parentSpanId: "e7d41a0c92b65f38",
    name: "recommendations.fetch",
    service: "shop-backend",
    kind: "INTERNAL",
    startMs: 931,
    durationMs: 663,
  },
  {
    spanId: "d5b6a8f1c3e09274",
    parentSpanId: "a1f03c9e7b2d4415",
    name: "template.render order_confirmation",
    service: "shop-worker",
    kind: "INTERNAL",
    startMs: 1600,
    durationMs: 16,
    attributes: { "template.name": "order_confirmation" },
  },
  {
    spanId: "47e0c2b9a5d8f136",
    parentSpanId: "a1f03c9e7b2d4415",
    name: "smtp.send",
    service: "shop-worker",
    kind: "CLIENT",
    startMs: 1617,
    durationMs: 323,
    error: "451 4.7.1 mail provider rate limit exceeded, try again later",
    attributes: {
      "server.address": "smtp.mailprovider.example",
      "messaging.system": "smtp",
    },
  },
];

const KIND_NUMBER: Record<Kind, number> = {
  INTERNAL: 1,
  SERVER: 2,
  CLIENT: 3,
  CONSUMER: 5,
};

function nanos(ms: number): string {
  return (TRACE_START_NS + BigInt(Math.round(ms * 1_000_000))).toString();
}

function otlpValue(v: string | number) {
  return typeof v === "number" ? { intValue: String(v) } : { stringValue: v };
}

export function attributesOf(s: DemoSpan) {
  const attrs: Record<string, string | number> = { ...s.attributes };
  if (s.name === "db.query" && s.label) attrs["db.query.text"] = s.label;
  return Object.entries(attrs).map(([key, v]) => ({
    key,
    value: otlpValue(v),
  }));
}

export const displayName = (s: DemoSpan) => s.label ?? s.name;

function otlpSpan(s: DemoSpan) {
  return {
    traceId: TRACE_ID,
    spanId: s.spanId,
    ...(s.parentSpanId ? { parentSpanId: s.parentSpanId } : {}),
    name: s.name,
    kind: KIND_NUMBER[s.kind],
    startTimeUnixNano: nanos(s.startMs),
    endTimeUnixNano: nanos(s.startMs + s.durationMs),
    ...(attributesOf(s).length ? { attributes: attributesOf(s) } : {}),
    ...(s.error ? { status: { code: 2, message: s.error } } : {}),
  };
}

// One resourceSpans entry per service, the way each SDK exports its own batch.
export function otlpRequest(
  services: Service[] = ["shop-worker", "shop-backend"],
) {
  return {
    resourceSpans: services.map((service) => ({
      resource: {
        attributes: [{ key: "service.name", value: { stringValue: service } }],
      },
      scopeSpans: [
        {
          scope: { name: service },
          spans: SPANS.filter((s) => s.service === service).map(otlpSpan),
        },
      ],
    })),
  };
}
