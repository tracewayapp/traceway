import Link from "next/link";
import Image from "next/image";
import { ArrowRight, Check } from "lucide-react";

import { Terminal } from "@/components/terminal";

// P12 (v13-s05): the --no-browser login from docs/pages/learn/ai-agents.mdx, with the consent page
// (docs/public/mcp/mcp-consent.png) pinned to the terminal.
const FACTS = [
  "Approve from your phone",
  "Works over SSH and in containers",
  "The page names account and organizations",
  "One-time code, expires in 5 minutes",
];

export function RemoteLogin() {
  return (
    <section
      data-proposal="mcp-remote-login"
      data-code="P12"
      data-title="Log in from any device"
      className="py-20 md:py-24"
    >
      <div className="wrap grid items-center gap-14 md:grid-cols-[9fr_11fr] lg:gap-16">
        <div>
          <h2>
            Approve the login on your phone{" "}
            <em>while the agent runs on a server.</em>
          </h2>
          <p className="muted mt-4 max-w-[440px] text-pretty">
            Open the printed link anywhere, check who you approve as, and paste
            the redirect URL back.
          </p>
          <ul className="mt-6 space-y-2">
            {FACTS.map((f) => (
              <li
                key={f}
                className="flex items-center gap-2 text-[14px] text-fg-1"
              >
                <Check
                  className="size-4 shrink-0 text-ok"
                  strokeWidth={2.5}
                  aria-hidden
                />
                {f}
              </li>
            ))}
          </ul>
          <Link
            href="https://docs.tracewayapp.com/learn/ai-agents#step-2-approve-the-connection"
            className="mt-7 inline-flex items-center gap-2 font-mono text-[13px] text-a2 hover:underline"
          >
            How the approval works
            <ArrowRight className="size-4" />
          </Link>
        </div>

        <div className="relative min-w-0">
          <Terminal
            title="ssh · build-box"
            className="[overflow-wrap:anywhere]"
            lines={[
              {
                type: "cmd",
                content:
                  "$ claude mcp add --transport http --scope user traceway https://cloud.tracewayapp.com/mcp",
              },
              {
                type: "cmd",
                content: "$ claude mcp login traceway --no-browser",
              },
              {
                type: "mute",
                content: "# open the printed link on any device and approve",
              },
              {
                type: "tx",
                content:
                  "https://cloud.tracewayapp.com/oauth/authorize?client_id=…",
              },
              { type: "tx", content: "Or paste the redirect URL here:" },
              {
                type: "cmd",
                content:
                  "http://localhost:59117/callback?code=twa_0JCKD8NnDPuj…&state=Vq3sJ0aZ",
              },
              {
                type: "mute",
                content:
                  "# logged in, read-only, to the organizations the page listed",
              },
            ]}
          />
          <div
            className="relative z-10 mx-auto mt-6 w-full max-w-[300px] overflow-hidden rounded-[12px] bg-white md:-mt-10 md:mr-6 md:ml-auto md:w-[44%] md:max-w-[260px]"
            style={{
              border: "1px solid var(--hair)",
              boxShadow: "0 16px 48px rgba(15, 23, 42, 0.22)",
            }}
          >
            <Image
              src="/images/mcp/mcp-consent.png"
              alt="The consent page: Claude Code (traceway) wants read-only access, signed in as Alex Morgan, alex@acme.com, reaching every project of Acme and Globex, with Approve and Deny"
              width={856}
              height={968}
              className="block h-auto w-full"
            />
          </div>
        </div>
      </div>
    </section>
  );
}
