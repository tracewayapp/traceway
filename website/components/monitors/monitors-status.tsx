import { FeatureRow } from "@/components/feature-row";
import { MONITORS_SECTIONS } from "@/components/monitors/monitors-content";
import { Crop, MONITORS_CROP, MonitorsTitle } from "@/components/monitors/monitors-parts";

const s = MONITORS_SECTIONS.status;

// The public Shoply Status page, cropped to its banner and 90-day bars.
export function MonitorsStatus() {
  return (
    <section className="wrap">
      <FeatureRow reverse title={<MonitorsTitle t={s.title} />} description={s.description} bullets={s.bullets}>
        <div className="p-5 md:p-8">
          <Crop crop={MONITORS_CROP.statusTop} />
        </div>
      </FeatureRow>
    </section>
  );
}
