import { FLEET_SECTIONS, firstSentence, type FleetSection, type Img } from "@/components/fleet/fleet-content";
import { FLEET_IMG, FleetTerminal } from "@/components/fleet/fleet-parts";
import { FleetShowcaseClient, type ShowcaseSlide } from "@/components/fleet/fleet-showcase-client";

// The showcase on black: one tab per section of the page, labelled with its own heading,
// each showing that section's capture (the terminal for Kubernetes) and its first sentence.
const SLIDE_IMAGES: Record<FleetSection["key"], Img | null> = {
  servers: FLEET_IMG.serversWindow,
  kubernetes: null,
  monitors: FLEET_IMG.monitorsWindow,
  switcher: FLEET_IMG.switcher,
  "click-through": FLEET_IMG.issuesWindow,
};

export function FleetShowcase() {
  const slides: ShowcaseSlide[] = FLEET_SECTIONS.map((s) => ({
    key: s.key,
    grey: s.title.grey,
    ink: s.title.ink,
    line: firstSentence(s.body),
    image: SLIDE_IMAGES[s.key],
  }));
  return (
    <section className="pb-24 pt-4 md:pb-28" aria-label="The organization overview, section by section">
      <div className="wrap">
        <FleetShowcaseClient slides={slides} terminal={<FleetTerminal className="w-full max-w-[720px]" />} />
      </div>
    </section>
  );
}
