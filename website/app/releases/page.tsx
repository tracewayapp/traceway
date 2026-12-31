import type { Metadata } from "next";
import Link from "next/link";
import { ArrowLeft } from "lucide-react";
import { Eyebrow } from "@/components/eyebrow";
import { BlogFeedLinks } from "@/components/blog-feed-links";
import { BlogPostList } from "@/components/blog-post-list";
import { Holiday } from "@/components/holiday";
import { BLOG_SECTIONS, blogAlternates, getPostsByCategory } from "@/lib/blog";

export const metadata: Metadata = {
  alternates: blogAlternates("release"),
  title: "Releases · Traceway",
  description: BLOG_SECTIONS.release.description,
};

export default function ReleasesIndex() {
  const posts = getPostsByCategory("release");

  return (
    <main className="relative blog-scope">
      <section className="wrap pt-6 pb-24">
        <div className="relative hidden max-w-[960px] md:block">
          <Holiday
            src="/holiday/sled-of-gifts.svg"
            width={100}
            height={100}
            className="absolute right-0 top-0 size-24"
          />
        </div>
        <div className="prose max-w-[960px]">
          <div className="flex items-center gap-4">
            <Eyebrow>Releases</Eyebrow>
            <BlogFeedLinks category="release" />
          </div>
          <h1 className="mt-4 mb-3">Releases & updates</h1>
          <div className="mb-12 flex flex-wrap items-center justify-between gap-4">
            <p style={{ color: "var(--fg-2)", margin: 0 }}>
              What we shipped, and when.
            </p>
            <Link
              href="/blog"
              className="not-prose inline-flex items-center gap-1.5 font-mono text-[13px] no-underline transition-colors hover:text-[color:var(--fg-0)]"
              style={{ color: "var(--fg-2)" }}
            >
              <ArrowLeft className="h-3.5 w-3.5" aria-hidden="true" /> Engineering blog
            </Link>
          </div>

          <BlogPostList posts={posts} />
        </div>
      </section>
    </main>
  );
}
