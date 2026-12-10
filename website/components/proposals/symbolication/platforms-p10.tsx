import Link from "next/link";
import { ArrowRight } from "lucide-react";

import { ReplacesLine, Shot } from "@/components/home-variants/kit";
import { SYMBOLICATOR_DOCS } from "@/components/proposals/symbolication/symbolication-hero";

const ITEMS = [
  {
    title: "JavaScript source maps",
    line: "Matched by ECMA-426 debug ID, else by file name.",
    href: `${SYMBOLICATOR_DOCS}/javascript`,
  },
  {
    title: "Android R8 and ProGuard",
    line: "mapping.txt retraces classes, methods and inlined calls.",
    href: `${SYMBOLICATOR_DOCS}/android`,
  },
  {
    title: "iOS dSYM",
    line: "Swift and Objective-C addresses back to source.",
    href: `${SYMBOLICATOR_DOCS}/ios`,
  },
  {
    title: "Flutter .symbols",
    line: "Obfuscated Dart frames from --split-debug-info builds.",
    href: `${SYMBOLICATOR_DOCS}/dart`,
  },
  {
    title: "React Native",
    line: "Hermes bundles resolve through their source maps.",
    href: "https://docs.tracewayapp.com/client/react-native",
  },
];

// P10 (V22 rhythm): one stack trace on the left, one headed item per platform on the right.
export function PlatformsP10() {
  return (
    <section
      className="pb-12 pt-20 md:pt-28"
      data-proposal="symbolication-platforms"
      data-code="P10"
      data-title="One engine, five platforms"
    >
      <div className="wrap">
        <h2
          className="max-w-[24ch]"
          style={{ fontSize: "clamp(26px, 2.6vw, 38px)" }}
        >
          An obfuscated Android release crash{" "}
          <em>opens on CardTokenizer.kt, line 33.</em>
        </h2>
        <p className="muted mt-4 max-w-[560px] text-pretty">
          The same engine reads the debug files of every platform you ship and
          resolves them at ingest.
        </p>
        <div className="mt-10 grid items-start gap-10 md:grid-cols-[7fr_3fr] md:gap-12">
          <Shot
            src="/images/stack-traces/stack-traces-android-deobfuscated.webp"
            alt="An Android TokenizeException retraced to CardTokenizer.kt line 33, PaymentSheet.kt line 93 and CheckoutActivity.kt line 149, with 5 system frames folded"
            width={1564}
            height={684}
          />
          <div className="flex flex-col">
            <ul className="space-y-6">
              {ITEMS.map((it) => (
                <li key={it.title}>
                  <h3 className="text-[15px] font-semibold leading-snug tracking-normal text-fg-0">
                    <Link href={it.href} className="hover:underline">
                      {it.title}
                    </Link>
                  </h3>
                  <p className="mt-1 text-[14px] leading-normal text-fg-2">
                    {it.line}
                  </p>
                </li>
              ))}
            </ul>
            <div className="mt-8">
              <Link href={SYMBOLICATOR_DOCS} className="btn btn-ghost btn-sm">
                How the symbolicator works
                <ArrowRight className="h-3.5 w-3.5" />
              </Link>
            </div>
            <ReplacesLine className="mt-5" tools={["Sentry"]} />
          </div>
        </div>
      </div>
    </section>
  );
}
