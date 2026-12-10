import { cn } from "@/lib/utils";
import { SectionShareLink } from "@/components/section-share-link";

// D06 (home-variants v20): a huge one-word heading, one sentence, then the big media.
// Chapters alternate white (band-light) and black.
const CHAPTER_TITLE: React.CSSProperties = {
  fontSize: "clamp(56px, 10vw, 136px)",
  lineHeight: 0.95,
  letterSpacing: "-0.05em",
  fontWeight: 650,
};

export function Chapter({
  id,
  proposal,
  dataTitle,
  title,
  line,
  dark,
  caption,
  children,
}: {
  id: string;
  proposal: string;
  dataTitle: string;
  title: string;
  line: React.ReactNode;
  dark: boolean;
  caption?: React.ReactNode;
  children: React.ReactNode;
}) {
  return (
    <section
      id={id}
      data-proposal={proposal}
      data-code="D06"
      data-title={dataTitle}
      className={cn(
        "scroll-mt-20",
        dark ? "border-t border-hair" : "band-light",
      )}
      style={dark ? { background: "var(--ink-0)" } : undefined}
    >
      <div className="wrap py-24 md:py-32">
        <div className="flex flex-wrap items-end justify-between gap-x-6 gap-y-4">
          <h2 style={CHAPTER_TITLE}>{title}</h2>
          <SectionShareLink id={id} className="mb-2" />
        </div>
        <p className="mt-6 max-w-[620px] text-pretty text-[19px] leading-[1.5] text-fg-1 md:text-[21px]">
          {line}
        </p>
        <div className="mt-12 min-w-0 md:mt-16">{children}</div>
        {caption ? (
          <p className="mt-8 font-mono text-[13px] leading-[1.8] text-fg-2">
            {caption}
          </p>
        ) : null}
      </div>
    </section>
  );
}
