import { Rss } from "lucide-react";
import { BLOG_SECTIONS, FEED_TYPES, feedPath, type BlogCategory } from "@/lib/blog";

const linkClass =
  "inline-flex min-h-8 items-center gap-1.5 text-fg-2 no-underline underline-offset-4 transition-colors hover:text-fg-0 hover:underline";

export function BlogFeedLinks({ category }: { category: BlogCategory }) {
  const { title } = BLOG_SECTIONS[category];
  return (
    <span className="inline-flex items-center gap-2 font-mono text-[13px] leading-none">
      <span className="mr-2 h-4 border-l border-hair-2" aria-hidden="true" />
      <a
        href={feedPath(category, "rss")}
        type={FEED_TYPES.rss}
        aria-label={`${title} RSS feed`}
        className={linkClass}
      >
        <Rss className="size-3.5 text-blue-bright" aria-hidden="true" /> RSS
      </a>
      <span className="text-fg-3" aria-hidden="true">·</span>
      <a
        href={feedPath(category, "atom")}
        type={FEED_TYPES.atom}
        aria-label={`${title} Atom feed`}
        className={linkClass}
      >
        Atom
      </a>
    </span>
  );
}
