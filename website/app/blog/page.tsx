import type { Metadata } from "next";
import Link from "next/link";
import { ArrowRight } from "lucide-react";
import { Eyebrow } from "@/components/eyebrow";
import { BlogFeedLinks } from "@/components/blog-feed-links";
import { BlogPostCard } from "@/components/blog-post-card";
import { BlogTopicFilter } from "@/components/blog-topic-filter";
import { BlogSubscribe } from "@/components/blog-subscribe";
import { Holiday } from "@/components/holiday";
import { BLOG_SECTIONS, BLOG_TOPICS, blogAlternates, getPostsByCategory } from "@/lib/blog";

export const metadata: Metadata = {
  alternates: blogAlternates("engineering"),
  title:
    "Engineering Blog · OpenTelemetry, AI SRE & Self-Hosted Observability · Traceway",
  description: BLOG_SECTIONS.engineering.description,
};

export default function BlogIndex() {
  const posts = getPostsByCategory("engineering");
  const topics = BLOG_TOPICS.map((topic) => ({
    topic,
    count: posts.filter((post) => post.topic === topic).length,
  })).filter(({ count }) => count > 0);

  return (
    <main className="relative blog-scope">
      <section className="wrap relative pt-10 pb-24">
        <div className="blog-index relative">
          <Holiday
            src="/holiday/letters-for-santa.svg"
            width={100}
            height={100}
            className="absolute right-0 top-0 hidden size-24 md:block"
          />
          <div className="flex items-center gap-4">
            <Eyebrow>Blog</Eyebrow>
            <BlogFeedLinks category="engineering" />
          </div>
          <h1 className="blog-index-title">Engineering</h1>
          <p className="blog-lead mb-10" style={{ marginTop: 0 }}>
            Deep dives, benchmarks, and practical OpenTelemetry engineering notes.
          </p>

          {posts.length > 0 ? (
            <BlogTopicFilter
              topics={topics}
              featured={<BlogPostCard post={posts[0]} featured />}
              items={posts.map((post) => ({
                slug: post.slug,
                topic: post.topic,
                card: <BlogPostCard post={post} />,
              }))}
            />
          ) : (
            <div className="mb-10 flex items-center justify-between">
              <p style={{ color: "var(--fg-3)" }}>No posts yet.</p>
              <Link
                href="/releases"
                className="inline-flex items-center gap-1.5 font-mono text-[13px] transition-colors hover:text-[color:var(--fg-0)]"
                style={{ color: "var(--fg-2)" }}
              >
                Release notes <ArrowRight className="h-3.5 w-3.5" aria-hidden="true" />
              </Link>
            </div>
          )}

          <BlogSubscribe />
        </div>
      </section>
    </main>
  );
}
