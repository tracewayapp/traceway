import Link from "next/link";

import { ReplacesLine, Shot } from "@/components/home-variants/kit";

const CHAPTER_TITLE: React.CSSProperties = {
  fontSize: "clamp(56px, 10vw, 136px)",
  lineHeight: 0.95,
  letterSpacing: "-0.05em",
  fontWeight: 650,
};

const PRODUCTS = [
  { label: "Errors", href: "/product/stack-traces" },
  { label: "Session replay", href: "/product/session-replay" },
  { label: "Real user monitoring", href: "/product/rum" },
  { label: "Traces", href: "/product/traces" },
  { label: "Logs", href: "/product/logs" },
];

// D06: a chapter with one huge word, one sentence and one big screenshot.
export function ReadableChapter() {
  return (
    <section
      className="border-t border-hair"
      data-proposal="symbolication-readable"
      data-code="D06"
      data-title="Every platform, one issue list"
    >
      <div className="wrap py-24 md:py-32">
        <h2 style={CHAPTER_TITLE}>Everywhere</h2>
        <p className="mt-6 max-w-[620px] text-pretty text-[19px] leading-[1.5] text-fg-1 md:text-[21px]">
          Browser errors, Android crashes and iOS hangs from every project of
          your organization land in one issue list.
        </p>
        <div className="mt-14 md:mt-16">
          <Shot
            src="/images/stack-traces/stack-traces-every-platform.webp"
            alt="Organization issues: a browser TypeError, an Android TokenizeException, ANR and native crash, and an iOS app hang and watchdog termination, each with its project, trend and event count"
            width={2764}
            height={908}
          />
        </div>
        <div className="mt-10">
          <p className="font-mono text-[13px] leading-[2] text-fg-1">
            {PRODUCTS.map((p, i) => (
              <span key={p.href}>
                {i > 0 ? <span className="text-fg-3"> · </span> : null}
                <Link
                  href={p.href}
                  className="text-a2 underline-offset-4 hover:underline"
                >
                  {p.label}
                </Link>
              </span>
            ))}
          </p>
          <ReplacesLine tools={["Sentry"]} className="mt-2" />
        </div>
      </div>
    </section>
  );
}
