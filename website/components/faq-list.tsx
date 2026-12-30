import { isValidElement, type ReactNode } from "react";
import { cn } from "@/lib/utils";
import { FaqStructuredData } from "@/components/faq-structured-data";

export type FaqItem = {
  q: string;
  a: ReactNode;
};

const BLOCK_TAGS = new Set(["p", "br", "li", "ul", "ol", "div", "pre", "blockquote"]);

function nodeToPlainText(node: ReactNode): string {
  if (typeof node === "string" || typeof node === "number") return String(node);
  if (Array.isArray(node)) return node.map(nodeToPlainText).join("");
  if (isValidElement<{ children?: ReactNode }>(node)) {
    const text = nodeToPlainText(node.props.children);
    return typeof node.type === "string" && BLOCK_TAGS.has(node.type)
      ? ` ${text} `
      : text;
  }
  return "";
}

export function FaqList({
  items,
  className,
  structuredData = false,
}: {
  items: FaqItem[];
  className?: string;
  structuredData?: boolean;
}) {
  return (
    <>
      <div className={cn("faq-list", className)}>
        {items.map((it, i) => (
          <details className="faq-q" key={i}>
            <summary>
              <span>{it.q}</span>
              <span className="plus" aria-hidden>
                +
              </span>
            </summary>
            <div className="faq-a">
              {typeof it.a === "string" ? <p>{it.a}</p> : it.a}
            </div>
          </details>
        ))}
      </div>
      {structuredData && (
        <FaqStructuredData
          items={items.map((it) => ({
            q: it.q,
            a: nodeToPlainText(it.a).replace(/\s+/g, " ").trim(),
          }))}
        />
      )}
    </>
  );
}
