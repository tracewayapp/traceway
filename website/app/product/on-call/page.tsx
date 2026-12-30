import type { Metadata } from "next";

import { CobaltCall } from "@/components/cobalt-call";
import { RelatedReading } from "@/components/related-reading";
import { FaqStructuredData } from "@/components/faq-structured-data";
import { OnCallHero } from "@/components/on-call/on-call-hero";
import { OnCallPages } from "@/components/on-call/on-call-pages";
import { OnCallRotations } from "@/components/on-call/on-call-rotations";
import { OnCallEscalationNudge } from "@/components/on-call/on-call-escalation-nudge";
import { OnCallAcknowledge } from "@/components/on-call/on-call-acknowledge";
import { OnCallRules } from "@/components/on-call/on-call-rules";
import { OnCallWho } from "@/components/on-call/on-call-who";
import { OnCallRecord } from "@/components/on-call/on-call-record";
import { OnCallFaq } from "@/components/on-call/on-call-faq";
import { ON_CALL_CALL } from "@/components/on-call/on-call-content";
import { FAQ_TEXT } from "@/components/on-call/on-call-parts";
import { SITE_OPEN_GRAPH } from "@/lib/share";

const TITLE = "On-Call · Traceway";
const DESCRIPTION =
  "On-Call replaces PagerDuty inside Traceway: the alert rules you already have page whoever is on call, through rotating schedules, escalation policies, per-responder notification rules and an acknowledge link that needs no login.";

export const metadata: Metadata = {
  title: TITLE,
  description: DESCRIPTION,
  alternates: { canonical: "/product/on-call" },
  openGraph: { ...SITE_OPEN_GRAPH, url: "/product/on-call", title: TITLE, description: DESCRIPTION },
  twitter: {
    card: "summary_large_image",
    title: TITLE,
    description: DESCRIPTION,
    images: SITE_OPEN_GRAPH.images.map((image) => image.url),
  },
};

export default function OnCallPage() {
  return (
    <main className="relative">
      <OnCallHero />

      <div className="band-light">
        <OnCallPages />
        <OnCallRotations />
        <OnCallEscalationNudge />
        <OnCallAcknowledge />
        <OnCallRules />
        <OnCallWho />
        <OnCallRecord />
      </div>

      <RelatedReading slugs={["auto-fix-loop", "reliable-apps-crash-so-why-does-go-recover-panics", "why-error-is-17"]} />

      <CobaltCall title={ON_CALL_CALL.title} description={ON_CALL_CALL.description} docsHref={ON_CALL_CALL.docsHref} />

      <OnCallFaq />
      <FaqStructuredData items={FAQ_TEXT} />
    </main>
  );
}
