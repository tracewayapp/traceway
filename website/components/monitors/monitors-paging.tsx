import { FeatureRow } from "@/components/feature-row";
import { MONITORS_SECTIONS } from "@/components/monitors/monitors-content";
import { Crop, MONITORS_CROP, MonitorsTitle } from "@/components/monitors/monitors-parts";

const s = MONITORS_SECTIONS.paging;

// The on-call queue, cropped to the page a down monitor opened.
export function MonitorsPaging() {
  return (
    <section className="wrap">
      <FeatureRow title={<MonitorsTitle t={s.title} />} description={s.description} bullets={s.bullets}>
        <div className="flex justify-center p-5 md:p-10">
          <Crop crop={MONITORS_CROP.pageSheet} className="w-full max-w-[460px]" />
        </div>
      </FeatureRow>
    </section>
  );
}
