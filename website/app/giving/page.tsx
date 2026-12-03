import type { Metadata } from "next";
import Link from "next/link";

import { Holiday } from "@/components/holiday";
import { SnowGarland } from "@/components/giving-garland";
import { TestimonialForm } from "@/components/giving-forms";
import { GIVING_ENDS } from "@/lib/giving";

const title = "Your next coffee is on us · Traceway";
const description =
  "Tell us how Traceway is working for you, the good parts and the rough edges, and we'll buy your next coffee.";

export const metadata: Metadata = {
  title,
  description,
  alternates: { canonical: "/giving" },
  openGraph: {
    title,
    description,
    url: "/giving",
    siteName: "Traceway",
    type: "website",
  },
};

export default function GivingPage() {
  return (
    <main className="relative">
      <section className="hero relative overflow-hidden pt-20 pb-10">
        <SnowGarland className="holiday absolute inset-x-0 top-0 h-[72px]" />
        <div className="wrap relative z-10 max-w-2xl mx-auto text-center">
          <Holiday
            src="/holiday/peppermint-cocoa.svg"
            width={100}
            height={100}
            className="mx-auto mb-3 size-20"
          />
          <h1>
            Your next coffee <em>is on us.</em>
          </h1>
          <p
            className="mt-5 text-[17px] max-w-[560px] mx-auto leading-relaxed"
            style={{ color: "var(--fg-2)" }}
          >
            We&apos;re a small team, and hearing how Traceway works for you, and
            where it gets in your way, shapes what we build next. Share your
            experience and we&apos;ll send you a coffee to say thanks.
          </p>
        </div>
      </section>

      <section className="wrap pb-24">
        <div className="max-w-xl mx-auto">
          <TestimonialForm />
          <p
            className="mt-6 text-[13px] leading-relaxed"
            style={{ color: "var(--fg-3)" }}
          >
            Kind words and hard truths get the same coffee; we read every note
            and only skip spam. We publish yours only if you say we may, and
            then we mention that we bought you a coffee. The coffee comes as a
            $5 gift card by email from Tremendous, one per person, through{" "}
            {GIVING_ENDS}. We use your email only for this, as our{" "}
            <Link
              href="/privacy-policy#reviews"
              className="underline underline-offset-4"
            >
              Privacy Policy
            </Link>{" "}
            describes.
          </p>
        </div>
      </section>
    </main>
  );
}
