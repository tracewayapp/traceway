import { FeatureRow } from "@/components/feature-row";
import { MONITORS_SECTIONS } from "@/components/monitors/monitors-content";
import { CenteredShot, MONITORS_IMG, MonitorsTitle } from "@/components/monitors/monitors-parts";

const s = MONITORS_SECTIONS.probes;

// The words on the left, the New Monitor sheet with its expected results on the right.
export function MonitorsProbes() {
  return (
    <section className="wrap">
      <FeatureRow title={<MonitorsTitle t={s.title} />} description={s.description} bullets={s.bullets}>
        <CenteredShot img={MONITORS_IMG.newMonitorSheet} max={560} pad="p-5 md:p-10" />
      </FeatureRow>
    </section>
  );
}
