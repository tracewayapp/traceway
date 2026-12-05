import Image from "next/image";
import Link from "next/link";
import { ArrowRight, Plus } from "lucide-react";

import { DiscordIcon } from "@/components/discord-icon";
import { CONTRIBUTORS } from "@/lib/home-facts";
import { DISCORD_URL } from "@/lib/links";

const CONTRIBUTING_URL = "https://docs.tracewayapp.com/server/contributing";

// Alphabetical, so the wall carries no ranking: every circle is the same size.
const PEOPLE = [...CONTRIBUTORS].sort((a, b) =>
  a.login.toLowerCase().localeCompare(b.login.toLowerCase()),
);

const CELL = "size-[40px] sm:size-[48px] lg:size-[56px]";

// The people with commits on main, as equal avatars that link to their GitHub profiles.
export function ContributorWall() {
  return (
    <section className="py-20">
      <div className="wrap">
        <div className="mx-auto max-w-[760px] text-center">
          <h2>Built by the community.</h2>
          <p className="muted mx-auto mt-4 max-w-[520px] text-pretty">
            {PEOPLE.length} people have shipped code to Traceway, and every avatar links to their GitHub.
          </p>
        </div>

        <ul className="mx-auto mt-14 flex max-w-[760px] flex-wrap justify-center gap-2 sm:gap-3">
          {PEOPLE.map((p) => (
            <li key={p.login} className="group relative">
              <Link
                href={`https://github.com/${p.login}`}
                target="_blank"
                rel="noopener noreferrer"
                aria-label={`${p.login} on GitHub`}
                className={`block ${CELL} rounded-full outline-none transition duration-200 group-hover:-translate-y-1 focus-visible:ring-2 focus-visible:ring-[var(--cobalt)] focus-visible:ring-offset-2`}
              >
                <Image
                  src={`/images/community/${p.login}.webp`}
                  alt={`${p.login}'s GitHub avatar`}
                  width={96}
                  height={96}
                  className="size-full rounded-full border border-hair-2 bg-ink-2 object-cover transition-shadow duration-200 group-hover:shadow-[0_0_0_3px_var(--cobalt),0_14px_28px_-14px_rgba(10,14,24,0.45)]"
                />
              </Link>
              <span
                className="pointer-events-none absolute left-1/2 top-full hidden sm:block z-10 mt-2 -translate-x-1/2 translate-y-1 whitespace-nowrap rounded-md bg-fg-0 px-2 py-1 font-mono text-[11px] text-ink-0 opacity-0 transition duration-200 group-hover:translate-y-0 group-hover:opacity-100 group-focus-within:translate-y-0 group-focus-within:opacity-100"
                aria-hidden
              >
                @{p.login}
              </span>
            </li>
          ))}
          <li className="group relative">
            <Link
              href={CONTRIBUTING_URL}
              aria-label="Read the contributing guide"
              className={`grid ${CELL} place-items-center rounded-full border-2 border-dashed border-hair-2 text-fg-3 transition duration-200 hover:-translate-y-1 hover:border-[var(--cobalt)] hover:text-[var(--cobalt)]`}
            >
              <Plus className="size-5 sm:size-6" aria-hidden />
            </Link>
            <span
              className="pointer-events-none absolute left-1/2 top-full hidden sm:block z-10 mt-2 -translate-x-1/2 translate-y-1 whitespace-nowrap rounded-md bg-fg-0 px-2 py-1 font-mono text-[11px] text-ink-0 opacity-0 transition duration-200 group-hover:translate-y-0 group-hover:opacity-100"
              aria-hidden
            >
              you
            </span>
          </li>
        </ul>

        <div className="mt-14 flex flex-wrap justify-center gap-3">
          <Link href={CONTRIBUTING_URL} className="btn btn-accent">
            Read the contributing guide
            <ArrowRight className="h-4 w-4" />
          </Link>
          <Link href={DISCORD_URL} target="_blank" rel="noopener noreferrer" className="btn btn-ghost">
            <DiscordIcon className="h-4 w-4" />
            Join the Discord
          </Link>
        </div>
      </div>
    </section>
  );
}
