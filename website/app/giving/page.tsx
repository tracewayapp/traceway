import type { Metadata } from "next";

import { Holiday } from "@/components/holiday";
import { SnowGarland } from "@/components/giving-garland";
import { GivingReviews } from "@/components/giving-forms";

const title = "Your next coffee is on us · Traceway";
const description =
  "Reviews are now by invitation. Email dusan@tracewayapp.com for an invite and get a $5 gift card for sharing your experience with Traceway.";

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
        </div>
      </section>
      <section className="wrap pb-24">
        <div className="max-w-xl mx-auto">
          <GivingReviews />
        </div>
      </section>
    </main>
  );
}
