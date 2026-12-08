import { FeatureRow } from "@/components/feature-row";
import { MONITORS_SECTIONS } from "@/components/monitors/monitors-content";
import { Crop, MONITORS_CROP, MonitorsTitle } from "@/components/monitors/monitors-parts";

const s = MONITORS_SECTIONS.postmortem;

// The Shoply post-mortem in its editor, cropped to the document, its tags and the linked incident.
export function MonitorsPostmortem() {
  return (
    <section className="wrap">
      <FeatureRow reverse title={<MonitorsTitle t={s.title} />} description={s.description} bullets={s.bullets}>
        <div className="p-5 md:p-8">
          <Crop crop={MONITORS_CROP.postMortemEditor} />
        </div>
      </FeatureRow>
    </section>
  );
}
