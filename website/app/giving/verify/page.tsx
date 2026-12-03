import type { Metadata } from "next";

import { GivingVerify } from "@/components/giving-verify";

export const metadata: Metadata = {
  title: "Confirm your email · Traceway",
  robots: { index: false, follow: false },
};

export default function GivingVerifyPage() {
  return (
    <main className="relative">
      <section className="hero relative overflow-hidden pt-20 pb-24">
        <div className="wrap relative z-10 max-w-2xl mx-auto">
          <GivingVerify />
        </div>
      </section>
    </main>
  );
}
