import Link from "next/link";
import { compileMDX } from "next-mdx-remote/rsc";
import remarkGfm from "remark-gfm";
import rehypePrettyCode, {
  type Options as RehypePrettyCodeOptions,
} from "rehype-pretty-code";
import { ArrowLeft, ArrowRight } from "lucide-react";
import { Eyebrow } from "@/components/eyebrow";
import { BlogByline, blogAuthor } from "@/components/blog-byline";
import { BlogCover } from "@/components/blog-cover";
import { BlogImage } from "@/components/blog-image";
import { TraceExplorer } from "@/components/blog/traces-vs-spans/trace-explorer";
import { InpDiagram } from "@/components/blog/core-web-vitals/diagrams";
import { P75Bars } from "@/components/blog/core-web-vitals/p75-bars";
import { ShopPlayground } from "@/components/blog/core-web-vitals/shop-playground";
import {
  BackendThroughput,
  BenchmarkHeadline,
  JavaHeap,
  JavaWarmup,
} from "@/components/blog/rewrite-everything-in-java/charts";
import { ProjectCode } from "@/components/blog/rewrite-everything-in-java/project-code";
import { LineJourney } from "@/components/blog/why-error-is-17/line-journey";
import { SeverityFilter } from "@/components/blog/why-error-is-17/severity-filter";
import { BlogPostCard } from "@/components/blog-post-card";
import { BlogSubscribe } from "@/components/blog-subscribe";
import { BlogToc } from "@/components/blog-toc";
import {
  formatPostDate,
  getProductCtaForPost,
  postHref,
  type BlogPost,
  type BlogPostMeta,
} from "@/lib/blog";
import { getPublicImageDimensions } from "@/lib/image-dimensions";
import { rehypeBlogHeadings, type BlogHeading } from "@/lib/blog-headings";
import { tracewayShiki } from "@/lib/shiki-theme";

const SITE_URL = "https://tracewayapp.com";
const MIN_TOC_HEADINGS = 3;

export async function BlogArticle({
  post,
  backHref,
  eyebrow,
  showSubscribe,
  longForm = false,
  morePosts = [],
  codeTheme = tracewayShiki,
}: {
  post: BlogPost;
  backHref: string;
  eyebrow: string;
  showSubscribe: boolean;
  longForm?: boolean;
  morePosts?: BlogPostMeta[];
  codeTheme?: RehypePrettyCodeOptions["theme"];
}) {
  const prettyCodeOptions: RehypePrettyCodeOptions = {
    theme: codeTheme,
    keepBackground: false,
    defaultLang: "plaintext",
  };

  const SizedBlogImage = ({ src, alt }: { src?: string; alt?: string }) => {
    const dims = src ? getPublicImageDimensions(src) : null;
    return <BlogImage src={src} alt={alt} width={dims?.width} height={dims?.height} />;
  };

  const headings: BlogHeading[] = [];
  const { content } = await compileMDX({
    source: post.content,
    components: {
      img: SizedBlogImage,
      TraceExplorer,
      InpDiagram,
      P75Bars,
      ShopPlayground,
      JavaWarmup,
      BackendThroughput,
      BenchmarkHeadline,
      JavaHeap,
      ProjectCode,
      LineJourney,
      SeverityFilter,
    },
    options: {
      mdxOptions: {
        remarkPlugins: [remarkGfm],
        rehypePlugins: [
          rehypeBlogHeadings((heading) => headings.push(heading)),
          [rehypePrettyCode, prettyCodeOptions],
        ],
      },
    },
  });
  const tocHeadings =
    longForm && headings.length >= MIN_TOC_HEADINGS ? headings : [];

  const canonicalUrl = `${SITE_URL}${postHref(post)}`;
  const authorRecord = blogAuthor(post.author);
  const imageUrl = post.image ? `${SITE_URL}${post.image}` : `${SITE_URL}/og.png`;
  const wordCount = post.content.split(/\s+/).filter(Boolean).length;
  const cta = longForm ? getProductCtaForPost(post) : null;

  const structuredData =
    post.category === "engineering"
      ? {
          "@context": "https://schema.org",
          "@graph": [
            {
              "@type": "BlogPosting",
              headline: post.title,
              description:
                post.description ??
                `${post.title}, from the Traceway engineering blog.`,
              url: canonicalUrl,
              mainEntityOfPage: { "@type": "WebPage", "@id": canonicalUrl },
              image: [imageUrl],
              ...(post.date ? { datePublished: `${post.date}T00:00:00Z` } : {}),
              ...(post.date ? { dateModified: `${post.date}T00:00:00Z` } : {}),
              wordCount,
              articleSection: post.topic,
              author: {
                "@type": "Person",
                name: authorRecord.name,
                ...(authorRecord.url ? { url: authorRecord.url } : {}),
              },
              publisher: {
                "@type": "Organization",
                "@id": `${SITE_URL}/#organization`,
                name: "Traceway",
                url: `${SITE_URL}/`,
                logo: {
                  "@type": "ImageObject",
                  url: `${SITE_URL}/icon-512.png`,
                },
              },
            },
            {
              "@type": "BreadcrumbList",
              itemListElement: [
                {
                  "@type": "ListItem",
                  position: 1,
                  name: "Home",
                  item: `${SITE_URL}/`,
                },
                {
                  "@type": "ListItem",
                  position: 2,
                  name: "Blog",
                  item: `${SITE_URL}/blog`,
                },
                {
                  "@type": "ListItem",
                  position: 3,
                  name: post.title,
                  item: canonicalUrl,
                },
              ],
            },
          ],
        }
      : null;

  return (
    <main className="relative blog-scope">
      {structuredData && (
        <script
          type="application/ld+json"
          dangerouslySetInnerHTML={{
            __html: JSON.stringify(structuredData).replace(/</g, "\\u003c"),
          }}
        />
      )}
      <section className="blog-wrap pt-12 pb-24">
        <div className="blog-top" data-category={post.category}>
          <Link href={backHref} className="blog-back">
            <span className="blog-back-icon">
              <ArrowLeft className="h-3.5 w-3.5" aria-hidden="true" />
            </span>
            All posts
          </Link>

          <header className="blog-header">
            <Eyebrow>{longForm ? `${eyebrow} · ${post.topic}` : eyebrow}</Eyebrow>
            <h1 className="blog-title">{post.title}</h1>
            {post.description && (
              <p className="blog-lead">{post.description}</p>
            )}
            <BlogByline
              date={formatPostDate(post.date)}
              author={post.author}
              readingMinutes={longForm ? post.readingMinutes : undefined}
            />
          </header>
        </div>

        {longForm && post.cover?.startsWith("/") && (
          <BlogCover slug={post.slug} cover={post.cover} className="blog-hero" priority />
        )}

        <div className="blog-layout">
          <BlogToc headings={tocHeadings} />
          <article className="blog-body prose">{content}</article>

          {(cta || showSubscribe) && (
            <div className="blog-after">
              {cta && (
                <div
                  className="mt-14 rounded-[14px] p-6 md:p-8"
                  style={{
                    background: "var(--ink-1)",
                    border: "1px solid var(--hair-2)",
                  }}
                >
                  <Eyebrow>Try it in Traceway</Eyebrow>
                  <h2
                    className="mt-3 text-[20px] font-medium leading-snug tracking-[-0.015em]"
                    style={{ fontFamily: "var(--font-body)", color: "var(--fg-0)" }}
                  >
                    {cta.heading}
                  </h2>
                  <p className="mt-2 text-[14.5px] leading-relaxed text-fg-2">
                    {cta.body}
                  </p>
                  <div className="mt-5 flex flex-wrap items-center gap-3">
                    <Link href={cta.primaryHref} className="btn btn-accent">
                      {cta.primaryLabel} <ArrowRight className="h-4 w-4" />
                    </Link>
                    <Link href={cta.secondaryHref} className="btn btn-ghost">
                      {cta.secondaryLabel}
                    </Link>
                  </div>
                </div>
              )}

              {showSubscribe && (
                <div
                  className={`scroll-mt-24${cta ? " [&>div]:mt-6" : ""}`}
                  id="newsletter"
                >
                  <BlogSubscribe />
                </div>
              )}
            </div>
          )}
        </div>

        {morePosts.length > 0 && (
          <div className="blog-wide blog-more">
            <div className="blog-more-head">
              <h2>Keep reading</h2>
              <Link href={backHref} className="blog-back">
                All posts
              </Link>
            </div>
            <div className="blog-grid">
              {morePosts.map((more) => (
                <BlogPostCard key={more.slug} post={more} />
              ))}
            </div>
          </div>
        )}
      </section>
    </main>
  );
}
