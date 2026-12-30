import { Fragment } from "react";
import Link from "next/link";
import { ArrowRight, ArrowUpRight } from "lucide-react";

import {
  CLOUD,
  REPLACES,
  REPLACED_COUNT,
} from "@/components/home-variants/kit";

const RECEIPT_CSS = `
.cloud-receipt { position: relative; background: var(--ink-1); }
.cloud-receipt::before,
.cloud-receipt::after {
  content: "";
  position: absolute;
  left: 0;
  right: 0;
  height: 8px;
  background-repeat: repeat-x;
  background-size: 16px 8px;
}
.cloud-receipt::before {
  bottom: 100%;
  background-image: conic-gradient(from 135deg at top, var(--ink-1) 90deg, transparent 0);
}
.cloud-receipt::after {
  top: 100%;
  background-image: conic-gradient(from -45deg at bottom, var(--ink-1) 90deg, transparent 0);
}
.cloud-rule { border-top: 1px dashed var(--hair-2); }
.cloud-rows > li + li { border-top: 1px dashed var(--hair-2); }
.cloud-struck { text-decoration: line-through; text-decoration-thickness: 1.5px; text-decoration-color: var(--fg-2); }
`;

// L01 for /cloud: the receipt of the 24 tools Traceway replaces, totalled against Traceway Cloud.
export function CancelReceipt() {
  return (
    <section
      className="py-20 md:py-28"
      data-proposal="cloud-receipt"
      data-code="L01"
      data-title="Here is what you cancel"
    >
      <style>{RECEIPT_CSS}</style>
      <div className="wrap">
        <div className="grid grid-cols-[minmax(0,1fr)] items-start gap-14 lg:grid-cols-[5fr_7fr] lg:gap-20">
          <div className="lg:sticky lg:top-28">
            <h2>
              Here is <em>what you cancel.</em>
            </h2>
            <p className="muted mt-5 max-w-[420px] text-pretty">
              Each line opens the part of Traceway that takes its place.
            </p>
            <div className="mt-8 flex flex-wrap gap-3">
              <Link href={CLOUD.register} className="btn btn-accent">
                Get started <ArrowRight className="h-4 w-4" />
              </Link>
              <Link href="/self-hosted" className="btn btn-ghost">
                Self-host under MIT
              </Link>
            </div>
          </div>

          <div
            className="mx-auto w-full max-w-[680px]"
            style={{
              filter: "drop-shadow(0 18px 40px rgba(15, 23, 42, 0.14))",
            }}
          >
            <div className="cloud-receipt mt-2 px-5 py-9 sm:px-10 sm:py-11">
              <div className="text-center font-mono">
                <p className="text-[15px] font-semibold tracking-[0.24em] text-fg-0">
                  TRACEWAY
                </p>
                <p className="mt-1 text-[12px] text-fg-3">
                  one product · MIT license · nothing held back
                </p>
              </div>

              <div className="cloud-rule mt-7" />

              <ul className="cloud-rows mt-2">
                {REPLACES.map((row) => {
                  const external = row.href.startsWith("http");
                  return (
                    <li key={row.what}>
                      <Link
                        href={row.href}
                        {...(external
                          ? { target: "_blank", rel: "noopener noreferrer" }
                          : {})}
                        className="group grid grid-cols-[minmax(0,1fr)] gap-1 py-3.5 sm:grid-cols-[minmax(0,1fr)_minmax(0,1.25fr)] sm:items-baseline sm:gap-6"
                      >
                        <span className="flex items-center gap-1.5 text-[15px] font-medium text-fg-0">
                          {row.what}
                          <ArrowUpRight
                            className="h-3.5 w-3.5 shrink-0 text-fg-3 opacity-0 transition group-hover:opacity-100"
                            aria-hidden
                          />
                        </span>
                        <span className="min-w-0 break-words font-mono text-[13px] text-fg-3 sm:text-right">
                          {row.tools.map((tool, i) => (
                            <Fragment key={tool}>
                              {i > 0 && " "}
                              <span className="whitespace-nowrap">
                                <s className="cloud-struck">{tool}</s>
                                {i < row.tools.length - 1 && (
                                  <span className="pl-1.5">·</span>
                                )}
                              </span>
                            </Fragment>
                          ))}
                        </span>
                      </Link>
                    </li>
                  );
                })}
              </ul>

              <div className="cloud-rule" />

              <dl className="mt-5 space-y-2.5 font-mono text-[13px]">
                <div className="flex items-baseline justify-between gap-4">
                  <dt className="text-fg-2">Tools cancelled</dt>
                  <dd className="text-[15px] font-semibold text-fg-0">
                    {REPLACED_COUNT}
                  </dd>
                </div>
                <div className="flex items-baseline justify-between gap-4">
                  <dt className="text-fg-2">Traceway Cloud</dt>
                  <dd className="text-right font-semibold text-fg-0">
                    {CLOUD.free.price}, or {CLOUD.premium.price}{" "}
                    {CLOUD.premium.per}
                  </dd>
                </div>
              </dl>

              <div className="cloud-rule mt-6" />

              <p className="mt-5 text-center font-mono text-[12px] text-fg-3">
                Billed on exceptions and GB ingested, never on hosts or seats.
              </p>
            </div>
          </div>
        </div>
      </div>
    </section>
  );
}
