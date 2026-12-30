"use client";

import Link from "next/link";
import { useId, useState, type KeyboardEvent, type ReactNode } from "react";
import { ArrowRight } from "lucide-react";
import type { BlogTopic } from "@/lib/blog";

type FilterablePostItem = {
  slug: string;
  topic: BlogTopic;
  card: ReactNode;
};

export function BlogTopicFilter({
  topics,
  featured,
  items,
}: {
  topics: { topic: BlogTopic; count: number }[];
  featured: ReactNode;
  items: FilterablePostItem[];
}) {
  const id = useId();
  const tabs = [{ topic: "All" as const, count: items.length }, ...topics];
  const [selection, setTopic] = useState<BlogTopic | "All">("All");
  const active = Math.max(0, tabs.findIndex((tab) => tab.topic === selection));
  const selected = tabs[active].topic;
  const filtered =
    selected === "All"
      ? items.slice(1)
      : items.filter((item) => item.topic === selected);

  function navigate(event: KeyboardEvent<HTMLButtonElement>, index: number) {
    let next;
    switch (event.key) {
      case "ArrowRight":
        next = (index + 1) % tabs.length;
        break;
      case "ArrowLeft":
        next = (index + tabs.length - 1) % tabs.length;
        break;
      case "Home":
        next = 0;
        break;
      case "End":
        next = tabs.length - 1;
        break;
      default:
        return;
    }
    event.preventDefault();
    setTopic(tabs[next].topic);
    document.getElementById(`${id}-tab-${next}`)?.focus();
  }

  return (
    <div>
      <div className="mb-10 flex flex-wrap items-center justify-between gap-4">
        <div
          className="blog-tabs flex-wrap"
          role="tablist"
          aria-label="Filter engineering posts by topic"
        >
          {tabs.map(({ topic, count }, index) => {
            const current = index === active;
            return (
              <button
                key={topic}
                id={`${id}-tab-${index}`}
                type="button"
                role="tab"
                aria-selected={current}
                aria-controls={`${id}-panel`}
                tabIndex={current ? 0 : -1}
                onClick={() => setTopic(topic)}
                onKeyDown={(event) => navigate(event, index)}
                className={`blog-tab cursor-pointer${current ? " blog-tab-active" : ""}`}
              >
                <span>{topic}</span>
                <span
                  className="ml-1.5 text-[11px]"
                  style={{ opacity: current ? 0.72 : 0.55 }}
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

      <div id={`${id}-panel`} role="tabpanel" aria-labelledby={`${id}-tab-${active}`}>
        {selected === "All" && featured}
        {filtered.length > 0 && (
          <div className="blog-grid">
            {filtered.map((item) => (
              <div key={item.slug} className="contents">
                {item.card}
              </div>
            ))}
          </div>
        )}
      </div>
    </div>
  );
}
