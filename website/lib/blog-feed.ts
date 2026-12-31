import { createProcessor } from "@mdx-js/mdx";
import { escapeText, escapeUTF8 } from "entities/escape";
import { toHtml } from "hast-util-to-html";
import { defaultHandlers, toHast } from "mdast-util-to-hast";
import remarkGfm from "remark-gfm";
import { visit } from "unist-util-visit";

import { blogAuthor } from "@/components/blog-byline";
import { createHeadingIdGenerator, textOf } from "@/lib/blog-headings";
import {
  BLOG_SECTIONS,
  FEED_TYPES,
  SITE_URL,
  feedPath,
  getPostFiles,
  postHref,
  type BlogCategory,
  type BlogPostMeta,
  type FeedFormat,
} from "@/lib/blog";

const mdx = createProcessor({ remarkPlugins: [remarkGfm] });

function renderContent(source: string, link: string) {
  const headingId = createHeadingIdGenerator();
  let section = link;
  // Readers can't run React. Keep the Markdown inside components (e.g. code
  // samples), and link to the original for widgets with no static content.
  const tree = toHast(mdx.parse(source), {
    handlers: {
      heading(state, node) {
        const element = defaultHandlers.heading(state, node);
        if (node.depth === 2 || node.depth === 3) {
          section = `${link}#${headingId(textOf(element))}`;
        }
        return element;
      },
    },
    unknownHandler(state, node) {
      if (node.type !== "mdxJsxFlowElement" && node.type !== "mdxJsxTextElement") return;
      if (node.name === "img") {
        const properties: Record<string, string> = {};
        for (const { name, value } of node.attributes) {
          if ((name === "src" || name === "alt") && typeof value === "string") {
            properties[name] = value;
          }
        }
        return { type: "element", tagName: "img", properties, children: [] };
      }
      if (node.name === "mark" || node.name === "summary") {
        return { type: "element", tagName: "strong", properties: {}, children: state.all(node) };
      }
      if (node.children.length) return state.all(node);
      return {
        type: "element",
        tagName: "a",
        properties: { href: section },
        children: [{ type: "text", value: "View this example in the article" }],
      };
    },
  });

  let lead = "";
  visit(tree, "element", (node) => {
    if (!lead && (node.tagName === "p" || node.tagName === "li")) lead = textOf(node).trim();
    const { properties } = node;
    for (const key of ["href", "src"]) {
      const value = properties[key];
      if (typeof value !== "string") continue;
      const url = URL.parse(value, link);
      if (url && ["https:", "http:", "mailto:"].includes(url.protocol)) properties[key] = url.href;
      else delete properties[key];
    }
  });
  return { html: toHtml(tree), lead };
}

function xml(value: string) {
  // Code samples may include control characters that XML 1.0 cannot represent.
  const valid = value.replace(/[^\t\n\r\u0020-\uD7FF\uE000-\uFFFD\u{10000}-\u{10FFFF}]/gu, "\uFFFD");
  return escapeUTF8(valid);
}

function renderEntry(meta: BlogPostMeta, content: string, date: Date, format: FeedFormat) {
  const url = new URL(postHref(meta), SITE_URL).href;
  const { html, lead } = renderContent(content, url);
  const summary = meta.description || lead || meta.title;
  const author = blogAuthor(meta.author);
  if (format === "rss") {
    // Readers interpret RSS descriptions as HTML after decoding the XML.
    return `    <item>
      <title>${xml(meta.title)}</title>
      <link>${xml(url)}</link>
      <guid isPermaLink="true">${xml(url)}</guid>
      <pubDate>${date.toUTCString()}</pubDate>
      <dc:creator>${xml(author.name)}</dc:creator>
      <description>${xml(escapeText(summary))}</description>
      <content:encoded>${xml(html)}</content:encoded>
    </item>`;
  }
  return `  <entry>
    <title>${xml(meta.title)}</title>
    <id>${xml(url)}</id>
    <link href="${xml(url)}"/>
    <published>${date.toISOString()}</published>
    <updated>${date.toISOString()}</updated>
    <author><name>${xml(author.name)}</name></author>
    <summary>${xml(summary)}</summary>
    <content type="html">${xml(html)}</content>
  </entry>`;
}

export function blogFeed(category: BlogCategory, format: FeedFormat) {
  const { path, title, description } = BLOG_SECTIONS[category];
  const link = SITE_URL + path;
  const self = SITE_URL + feedPath(category, format);
  const posts = getPostFiles(category)
    .map(({ meta, content }) => ({ meta, content, date: new Date(`${meta.date}T00:00:00Z`) }))
    .filter(({ date }) => Number.isFinite(date.getTime()));
  const updated = posts[0]?.date ?? new Date();
  const entries = posts
    .map(({ meta, content, date }) => renderEntry(meta, content, date, format))
    .join("\n");

  const body = format === "rss"
    ? `<rss version="2.0" xmlns:atom="http://www.w3.org/2005/Atom"
     xmlns:dc="http://purl.org/dc/elements/1.1/"
     xmlns:content="http://purl.org/rss/1.0/modules/content/">
  <channel>
    <title>${xml(title)}</title>
    <link>${xml(link)}</link>
    <atom:link rel="self" href="${xml(self)}" type="${FEED_TYPES.rss}"/>
    <description>${xml(description)}</description>
    <language>en</language>
    <lastBuildDate>${updated.toUTCString()}</lastBuildDate>
${entries}
  </channel>
</rss>`
    : `<feed xmlns="http://www.w3.org/2005/Atom" xml:lang="en">
  <title>${xml(title)}</title>
  <id>${xml(link)}</id>
  <link rel="alternate" href="${xml(link)}"/>
  <link rel="self" href="${xml(self)}" type="${FEED_TYPES.atom}"/>
  <subtitle>${xml(description)}</subtitle>
  <updated>${updated.toISOString()}</updated>
  <author><name>Traceway</name></author>
${entries}
</feed>`;

  return new Response(`<?xml version="1.0" encoding="UTF-8"?>\n${body}\n`, {
    headers: { "Content-Type": `${FEED_TYPES[format]}; charset=utf-8` },
  });
}
