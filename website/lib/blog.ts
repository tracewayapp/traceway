import fs from "node:fs";
import path from "node:path";
import matter from "gray-matter";
import type { Metadata } from "next";

import { SITE_OPEN_GRAPH } from "@/lib/share";

const BLOG_DIR = path.join(process.cwd(), "content", "blog");
export const SITE_URL = "https://tracewayapp.com";

export const BLOG_SECTIONS = {
  engineering: {
    path: "/blog",
    title: "Traceway Engineering Blog",
    description:
      "Deep dives, storage benchmarks, OpenTelemetry architecture guides, and practical tutorials from the Traceway engineering team.",
  },
  release: {
    path: "/releases",
    title: "Traceway Releases",
    description: "Release notes and updates from the Traceway team.",
  },
};

export type BlogCategory = keyof typeof BLOG_SECTIONS;

export const FEED_TYPES = { rss: "application/rss+xml", atom: "application/atom+xml" };
export type FeedFormat = keyof typeof FEED_TYPES;

export function feedPath(category: BlogCategory, format: FeedFormat) {
  return `${BLOG_SECTIONS[category].path}/${format}.xml`;
}

export function blogAlternates(category: BlogCategory, path = BLOG_SECTIONS[category].path) {
  const { title } = BLOG_SECTIONS[category];
  return {
    canonical: `${SITE_URL}${path}`,
    types: {
      [FEED_TYPES.rss]: [{ url: feedPath(category, "rss"), title: `${title} (RSS)` }],
      [FEED_TYPES.atom]: [{ url: feedPath(category, "atom"), title: `${title} (Atom)` }],
    },
  };
}

export const BLOG_TOPICS = [
  "OpenTelemetry",
  "AI & Agents",
  "Frontend & Mobile",
  "Storage & Benchmarks",
  "Operations & Cost",
] as const;

export type BlogTopic = (typeof BLOG_TOPICS)[number];

export type BlogPostMeta = {
  slug: string;
  title: string;
  date: string;
  version?: string;
  category: BlogCategory;
  topic: BlogTopic;
  description?: string;
  author?: string;
  image?: string;
  cover?: string;
  readingMinutes: number;
};

export type BlogPost = BlogPostMeta & {
  content: string;
};

export type BlogProductCta = {
  heading: string;
  body: string;
  primaryLabel: string;
  primaryHref: string;
  secondaryLabel: string;
  secondaryHref: string;
};

function inferTopic(slug: string, title: string, explicit?: unknown): BlogTopic {
  const topic = BLOG_TOPICS.find((name) => name === explicit);
  if (topic) return topic;
  const text = `${slug} ${title}`.toLowerCase();
  if (/(ai-sre|auto-fix|mcp|llm|claude|cursor|agent)/.test(text)) {
    return "AI & Agents";
  }
  if (/(replay|web-vitals|frontend|sourcemap|symbolicat|flutter|react-native|android)/.test(text)) {
    return "Frontend & Mobile";
  }
  if (/(sqlite|duckdb|java|benchmark|panic|go-recover|coffee|grinch)/.test(text)) {
    return "Storage & Benchmarks";
  }
  if (/(datadog|sentry|opsgenie|oncall|on-call|bill|pricing|self-hosting|promql|logql|slo)/.test(text)) {
    return "Operations & Cost";
  }
  return "OpenTelemetry";
}

function readPostFile(filename: string) {
  const slug = filename.replace(/\.mdx$/, "");
  const raw = fs.readFileSync(path.join(BLOG_DIR, filename), "utf8");
  const { data, content } = matter(raw);
  const title = typeof data.title === "string" ? data.title : slug;
  const date =
    typeof data.date === "string"
      ? data.date.trim()
      : data.date instanceof Date && !Number.isNaN(data.date.getTime())
        ? data.date.toISOString().slice(0, 10)
        : "";
  const version = typeof data.version === "string" ? data.version : undefined;
  const category: BlogCategory =
    data.category === "engineering" ? "engineering" : "release";
  const description =
    typeof data.description === "string" ? data.description : undefined;
  const author = typeof data.author === "string" ? data.author : undefined;
  const image = typeof data.image === "string" ? data.image : undefined;
  const cover = typeof data.cover === "string" ? data.cover : undefined;
  const topic = inferTopic(slug, title, data.topic);
  const meta: BlogPostMeta = {
    slug,
    title,
    date,
    version,
    category,
    topic,
    description,
    author,
    image,
    cover,
    readingMinutes: readingMinutes(content),
  };
  return { meta, content };
}

const WORDS_PER_MINUTE = 220;

function readingMinutes(content: string): number {
  const words = content.split(/\s+/).filter(Boolean).length;
  return Math.max(1, Math.round(words / WORDS_PER_MINUTE));
}

export function formatPostDate(isoDate: string): string {
  if (!isoDate) return "";
  const d = new Date(isoDate + "T00:00:00Z");
  if (Number.isNaN(d.getTime())) return isoDate;
  return d.toLocaleDateString("en-US", {
    year: "numeric",
    month: "long",
    day: "numeric",
    timeZone: "UTC",
  });
}

function compareVersions(a = "", b = ""): number {
  const pa = a.split(".").map(Number);
  const pb = b.split(".").map(Number);
  for (let i = 0; i < Math.max(pa.length, pb.length); i++) {
    const d = (pa[i] || 0) - (pb[i] || 0);
    if (d !== 0) return d;
  }
  return 0;
}

// Several releases often ship on one day, so the date alone leaves them in
// directory order (v2.1.5 above v2.1.16); the newer version goes first.
// Engineering posts sharing a date fall back to a deterministic slug order.
function newestFirst(a: BlogPostMeta, b: BlogPostMeta): number {
  if (a.date !== b.date) return a.date < b.date ? 1 : -1;
  const versionDiff = compareVersions(b.version, a.version);
  if (versionDiff !== 0) return versionDiff;
  return a.slug.localeCompare(b.slug);
}

export function getPostFiles(category: BlogCategory) {
  if (!fs.existsSync(BLOG_DIR)) return [];
  return fs
    .readdirSync(BLOG_DIR)
    .filter((filename) => filename.endsWith(".mdx"))
    .map(readPostFile)
    .filter(({ meta }) => meta.category === category)
    .sort((a, b) => newestFirst(a.meta, b.meta));
}

export function getPostsByCategory(category: BlogCategory): BlogPostMeta[] {
  return getPostFiles(category).map(({ meta }) => meta);
}

export function getPostsBySlugs(slugs: string[]): BlogPostMeta[] {
  const all = new Map(getPostsByCategory("engineering").map((p) => [p.slug, p]));
  return slugs
    .map((slug) => all.get(slug))
    .filter((p): p is BlogPostMeta => Boolean(p));
}

export function getRelatedPosts(post: BlogPostMeta, limit = 3): BlogPostMeta[] {
  const all = getPostsByCategory("engineering").filter((p) => p.slug !== post.slug);
  const sameTopic = all.filter((p) => p.topic === post.topic);
  const others = all.filter((p) => p.topic !== post.topic);
  return [...sameTopic, ...others].slice(0, limit);
}

export function getProductCtaForPost(post: BlogPostMeta): BlogProductCta {
  const text = `${post.slug} ${post.title}`.toLowerCase();
  if (/(llm|genai|langfuse)/.test(text)) {
    return {
      heading: "Trace LLM calls beside your backend spans and logs.",
      body: "Traceway ingests OpenTelemetry GenAI and OpenInference spans alongside HTTP traces, SQL queries, and cost outlier alerts in one MIT-licensed deployment.",
      primaryLabel: "Explore AI Tracing",
      primaryHref: "/product/ai-tracing",
      secondaryLabel: "Self-Host Under MIT",
      secondaryHref: "/self-hosted",
    };
  }
  if (/(mcp|claude|cursor|codex)/.test(text)) {
    return {
      heading: "Give your coding agent live production context.",
      body: "Connect Claude Code, Cursor, or Codex to Traceway over read-only MCP or audited write access, with built-in agent skills and CLI workflows.",
      primaryLabel: "Explore Traceway MCP",
      primaryHref: "/product/mcp",
      secondaryLabel: "See AI SRE Bench",
      secondaryHref: "/benchmarks",
    };
  }
  if (/(ai-sre|auto-fix)/.test(text)) {
    return {
      heading: "See how frontier models score on real production incidents.",
      body: "AI SRE Bench runs open-source incident cases against real telemetry and scores both root cause accuracy and tested fixes.",
      primaryLabel: "View AI SRE Bench",
      primaryHref: "/benchmarks",
      secondaryLabel: "Explore AI Agents",
      secondaryHref: "/product/agents",
    };
  }
  if (/(flutter)/.test(text)) {
    return {
      heading: "Watch the Flutter session beside the symbolicated stack trace.",
      body: "Traceway captures wireframe or MP4 replay on mobile, resolves Dart DWARF symbols, and groups ANRs and crashes in one issues list.",
      primaryLabel: "Flutter Session Replay",
      primaryHref: "/product/flutter-session-replay",
      secondaryLabel: "Stack Trace Symbolication",
      secondaryHref: "/product/symbolication",
    };
  }
  if (/(session-replay)/.test(text)) {
    return {
      heading: "Record the sessions that broke, mask inputs by default.",
      body: "Traceway ships web, Flutter, iOS, and Android session replay with remote trigger rules and full trace correlation under the MIT license.",
      primaryLabel: "Explore Session Replay",
      primaryHref: "/product/session-replay",
      secondaryLabel: "Explore Real User Monitoring",
      secondaryHref: "/product/rum",
    };
  }
  if (/(sourcemap|symbolicat)/.test(text)) {
    return {
      heading: "Symbolicate JS, Flutter, iOS, and Android crashes in one pipeline.",
      body: "Upload source maps, dSYMs, R8 mappings, and Dart symbols from CI and jump from every stack frame straight into the linked trace and session.",
      primaryLabel: "Explore Symbolication",
      primaryHref: "/product/symbolication",
      secondaryLabel: "Errors & Stack Traces",
      secondaryHref: "/product/stack-traces",
    };
  }
  if (/(web-vitals|frontend)/.test(text)) {
    return {
      heading: "Track Core Web Vitals by release and catch regressions early.",
      body: "Traceway combines Real User Monitoring, release regression alerts, Visitor Paths, and triggered session replay in one OpenTelemetry platform.",
      primaryLabel: "Explore Real User Monitoring",
      primaryHref: "/product/rum",
      secondaryLabel: "Explore Session Replay",
      secondaryHref: "/product/session-replay",
    };
  }
  if (/(opsgenie|oncall|on-call)/.test(text)) {
    return {
      heading: "Run schedules, escalations, and status pages without per-seat fees.",
      body: "Traceway includes rotating on-call schedules, SMS paging, uptime monitors, and public status pages in the same MIT repo as your alerts.",
      primaryLabel: "Explore On-Call",
      primaryHref: "/product/on-call",
      secondaryLabel: "Monitors & Status Pages",
      secondaryHref: "/product/monitors",
    };
  }
  if (/(datadog|bill)/.test(text)) {
    return {
      heading: "Estimate what your current stack costs against Traceway.",
      body: "Traceway Cloud charges only for exceptions and GB ingested, with no per-host or per-seat multipliers. Self-hosting is MIT and free.",
      primaryLabel: "View Traceway Cloud",
      primaryHref: "/cloud",
      secondaryLabel: "Self-Host Under MIT",
      secondaryHref: "/self-hosted",
    };
  }
  if (/(sentry|sqlite|duckdb|self-hosting)/.test(text)) {
    return {
      heading: "Start full OpenTelemetry observability in one Docker container.",
      body: "Run Traceway locally with DuckDB or SQLite in 90 seconds, then move to ClickHouse and PostgreSQL when volume asks for it.",
      primaryLabel: "Explore Self-Hosting",
      primaryHref: "/self-hosted",
      secondaryLabel: "Errors & Stack Traces",
      secondaryHref: "/product/stack-traces",
    };
  }
  if (/(promql|logql|slo)/.test(text)) {
    return {
      heading: "Query OpenTelemetry metrics with PromQL and logs with LogQL.",
      body: "Import existing Grafana dashboards, define rolling 7, 30, or 90 day SLOs, and connect Grafana directly to your Traceway projects.",
      primaryLabel: "Explore Dashboards",
      primaryHref: "/product/dashboards",
      secondaryLabel: "Explore SLOs",
      secondaryHref: "/product/slos",
    };
  }
  return {
    heading: "Send OpenTelemetry logs, traces, and metrics to one endpoint.",
    body: "Point any standard OTLP/HTTP exporter straight at Traceway with no Collector required. Self-host under MIT or run on Traceway Cloud.",
    primaryLabel: "Explore Observability",
    primaryHref: "/product/observability",
    secondaryLabel: "Self-Host in 90 Seconds",
    secondaryHref: "/self-hosted",
  };
}

export function getPostBySlug(slug: string): BlogPost | null {
  const filename = `${slug}.mdx`;
  const filepath = path.join(BLOG_DIR, filename);
  if (!fs.existsSync(filepath)) return null;
  const { meta, content } = readPostFile(filename);
  return { ...meta, content };
}

export function postHref(p: { slug: string; category: BlogCategory }): string {
  return `${BLOG_SECTIONS[p.category].path}/${p.slug}`;
}

export function postMetadata(post: BlogPost): Metadata {
  const title = `${post.title} · Traceway`;
  const description =
    post.description ??
    (post.category === "engineering"
      ? `${post.title}, from the Traceway engineering blog.`
      : `Release notes for Traceway ${post.title}.`);
  const canonicalPath = postHref(post);
  const ogImage = post.image
    ? [{ url: post.image, width: 1200, height: 630, alt: post.title }]
    : SITE_OPEN_GRAPH.images;
  const twitterImages = post.image
    ? [post.image]
    : SITE_OPEN_GRAPH.images.map((image) => image.url);

  return {
    title,
    description,
    alternates: blogAlternates(post.category, canonicalPath),
    openGraph: {
      ...SITE_OPEN_GRAPH,
      url: `${SITE_URL}${canonicalPath}`,
      title,
      description,
      type: "article",
      ...(post.date ? { publishedTime: `${post.date}T00:00:00Z` } : {}),
      images: ogImage,
    },
    twitter: {
      card: "summary_large_image",
      title,
      description,
      images: twitterImages,
    },
  };
}
