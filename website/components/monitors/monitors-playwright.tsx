import { FeatureRow } from "@/components/feature-row";
import { MONITORS_SECTIONS } from "@/components/monitors/monitors-content";
import { MonitorsTitle, PlaywrightSpec } from "@/components/monitors/monitors-parts";

const s = MONITORS_SECTIONS.playwright;

// A @playwright/test spec, drawn dark, in the tinted panel on the left.
export function MonitorsPlaywright() {
  return (
    <section className="wrap">
      <FeatureRow reverse title={<MonitorsTitle t={s.title} />} description={s.description} bullets={s.bullets}>
        <div className="p-5 md:p-10">
          <PlaywrightSpec />
        </div>
      </FeatureRow>
    </section>
  );
}
