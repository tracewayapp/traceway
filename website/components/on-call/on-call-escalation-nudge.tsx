import { section } from "@/components/on-call/on-call-content";
import { CHAIN, Collage, CONTACT_NOTE, NOTIFICATION_RULES, SectionCopy } from "@/components/on-call/on-call-parts";

// Two adjacent sections in one block. Each keeps its heading and words; the collage under them
// holds the policy's escalation chain (behind) and the responder's own chain (in front), with the
// fallback note across both.
export function OnCallEscalationNudge() {
  return (
    <section className="py-20 md:py-28">
      <div className="wrap">
        <div className="grid gap-14 md:grid-cols-2 md:gap-16">
          <div id="escalation" className="min-w-0 scroll-mt-24">
            <SectionCopy s={section("escalation")} size="small" />
          </div>
          <div id="nudge" className="min-w-0 scroll-mt-24">
            <SectionCopy s={section("nudge")} size="small" />
          </div>
        </div>
        <Collage
          back={CHAIN}
          front={NOTIFICATION_RULES}
          strip={CONTACT_NOTE}
          className="mx-auto mt-16 max-w-5xl"
        />
      </div>
    </section>
  );
}
