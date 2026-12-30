"use client";

import Link from "next/link";
import { useState, type ReactNode } from "react";
import { ArrowRight } from "lucide-react";
import type { BlogTopic } from "@/lib/blog";

const TOPICS: ("All" | BlogTopic)[] = [
  "All",
  "OpenTelemetry",
  "AI & Agents",
  "Frontend & Mobile",
  "Storage & Benchmarks",
  "Operations & Cost",
];

export type FilterablePostItem = {
  slug: string;
  topic: BlogTopic;
  card: ReactNode;
};

export function BlogTopicFilter({
  featured,
  items,
}: {
  featured: ReactNode;
  items: FilterablePostItem[];
}) {
  const [selected, setSelected] = useState<"All" | BlogTopic>("All");
  const filtered =
    selected === "All"
      ? items.slice(1)
      : items.filter((item) => item.topic === selected);

  return (
    <div>
      <div className="mb-10 flex flex-wrap items-center justify-between gap-4">
        <div
          className="blog-tabs flex-wrap"
          role="tablist"
          aria-label="Filter engineering posts by topic"
        >
          {TOPICS.map((topic) => {
            const count =
              topic === "All"
                ? items.length
                : items.filter((item) => item.topic === topic).length;
            if (topic !== "All" && count === 0) return null;
            const active = selected === topic;
            return (
              <button
                key={topic}
                type="button"
                role="tab"
                aria-selected={active}
                onClick={() => setSelected(topic)}
                className={`blog-tab cursor-pointer${active ? " blog-tab-active" : ""}`}
              >
                <span>{topic}</span>
                <span
                  className="ml-1.5 text-[11px]"
                  style={{ opacity: active ? 0.72 : 0.55 }}
                >
                  {count}
                </span>
              </button>
            );
          })}
        </div>

        <Link
          href="/releases"
          className="inline-flex items-center gap-1.5 font-mono text-[13px] transition-colors hover:text-[color:var(--fg-0)]"
          style={{ color: "var(--fg-2)" }}
        >
          Release notes <ArrowRight className="h-3.5 w-3.5" aria-hidden="true" />
        </Link>
      </div>

      {selected === "All" && featured}
      {filtered.length === 0 ? (
        <p style={{ color: "var(--fg-3)" }}>No posts in this topic yet.</p>
      ) : (
        <div className="blog-grid">
          {filtered.map((item) => (
            <div key={item.slug} className="contents">
              {item.card}
            </div>
          ))}
        </div>
      )}
    </div>
  );
}
