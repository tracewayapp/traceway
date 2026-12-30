import Link from "next/link";
import { ArrowRight } from "lucide-react";
import { formatPostDate, getPostsBySlugs, postHref } from "@/lib/blog";

export function RelatedReading({
  slugs,
  heading = "From the engineering blog",
  tone = "dark",
}: {
  slugs: string[];
  heading?: string;
  tone?: "dark" | "light";
}) {
  const posts = getPostsBySlugs(slugs);
  if (posts.length === 0) return null;

  return (
    <section
      className={tone === "light" ? "wrap py-16 md:py-20" : "wrap py-16 md:py-20"}
      aria-label={heading}
    >
      <div className="flex flex-wrap items-baseline justify-between gap-4">
        <h2 className="text-[24px] md:text-[28px]">{heading}</h2>
        <Link
          href="/blog"
          className="inline-flex items-center gap-1.5 font-mono text-[13px] text-[color:var(--a2)] hover:underline"
        >
          All engineering posts <ArrowRight className="h-3.5 w-3.5" />
        </Link>
      </div>

      <div className="mt-8 grid gap-5 md:grid-cols-3">
        {posts.map((post) => (
          <Link
            key={post.slug}
            href={postHref(post)}
            className="group flex flex-col justify-between rounded-[14px] p-5 transition-colors"
            style={{
              background: "var(--ink-1)",
              border: "1px solid var(--hair)",
            }}
          >
            <div>
              <p className="font-mono text-[11.5px] text-fg-3">
                {post.topic} · {post.readingMinutes} min read
              </p>
              <h3 className="mt-2.5 text-[17px] font-semibold leading-snug tracking-[-0.01em] text-fg-0 group-hover:underline">
                {post.title}
              </h3>
              {post.description && (
                <p className="mt-2 text-[13.5px] leading-relaxed text-fg-2 line-clamp-3">
                  {post.description}
                </p>
              )}
            </div>
            <p className="mt-4 font-mono text-[11.5px] text-fg-3">
              {formatPostDate(post.date)}
            </p>
          </Link>
        ))}
      </div>
    </section>
  );
}
