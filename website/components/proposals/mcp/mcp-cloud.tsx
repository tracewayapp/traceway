import Image from "next/image";
import Link from "next/link";
import { ArrowRight } from "lucide-react";

import { CLOUD } from "@/components/home-variants/kit";

// K01 (k01-let-us-run-it.tsx): the hosted MCP address on Traceway Cloud.
export function McpCloud() {
  return (
    <section
      data-proposal="mcp-cloud"
      data-code="K01"
      data-title="We run the MCP server"
      className="py-20 md:py-24"
    >
      <div className="wrap grid items-center gap-14 md:grid-cols-[9fr_11fr] lg:gap-16">
        <div>
          <h2 className="max-w-[17ch]">
            Traceway Cloud runs the MCP server{" "}
            <em>so your agent only needs the address.</em>
          </h2>
          <p className="muted mt-4 max-w-[420px] text-pretty">
            Add cloud.tracewayapp.com/mcp to your client, sign in once in the
            browser, and every project you can see is one tool call away.
          </p>
          <div className="mt-8 flex flex-wrap items-center gap-x-5 gap-y-3">
            <Link href={CLOUD.register} className="btn btn-accent">
              Get started <ArrowRight className="h-4 w-4" />
            </Link>
            <Link
              href="/cloud"
              className="font-mono text-[13px] text-fg-2 underline-offset-4 hover:text-fg-0 hover:underline"
            >
              See pricing
            </Link>
          </div>
        </div>

        <div className="relative min-w-0 pb-10 md:pb-0">
          <div className="dark-tile rounded-2xl p-1.5 sm:p-2">
            <Image
              src="/images/home-hero-issues.png"
              alt="Traceway Cloud's Issues page with exception groups, trends, event counts and last seen times"
              width={2760}
              height={1810}
              sizes="(min-width: 768px) 55vw, 100vw"
              className="block h-auto w-full rounded-[10px]"
            />
          </div>

          <div
            className="absolute bottom-0 left-3 max-w-[calc(100%-24px)] rounded-xl border border-hair-2 bg-ink-0 px-4 py-3.5 sm:left-5 md:-bottom-8 md:-left-8"
            style={{ boxShadow: "0 22px 44px -18px rgba(10, 14, 24, 0.35)" }}
          >
            <div className="font-mono text-[12.5px] text-fg-0">
              <span className="block truncate">cloud.tracewayapp.com/mcp</span>
            </div>
            <p className="mt-1.5 text-[13.5px] leading-[1.45] text-fg-1">
              Sign in with your Traceway account, no token to paste
            </p>
          </div>
        </div>
      </div>
    </section>
  );
}
