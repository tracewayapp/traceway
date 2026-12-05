import { FeatureRow } from "@/components/feature-row";
import { MONITORS_SECTIONS } from "@/components/monitors/monitors-content";
import { Crop, MONITORS_CROP, MonitorsTitle } from "@/components/monitors/monitors-parts";

const s = MONITORS_SECTIONS.evidence;

// The down monitor's page, cropped to its availability and to the probes with their error.
export function MonitorsEvidence() {
  return (
    <section className="wrap">
      <FeatureRow title={<MonitorsTitle t={s.title} />} description={s.description} bullets={s.bullets}>
        <div className="grid gap-5 p-5 md:p-8">
          <Crop crop={MONITORS_CROP.detailTop} />
          <Crop crop={MONITORS_CROP.runsErrors} className="md:ml-[14%]" />
        </div>
      </FeatureRow>
    </section>
  );
}
