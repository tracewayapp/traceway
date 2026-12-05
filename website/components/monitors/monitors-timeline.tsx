import { MONITORS_SECTIONS } from "@/components/monitors/monitors-content";
import {
  MONITORS_CROP,
  MONITORS_IMG,
  MonitorsBullets,
  MonitorsTitle,
  PaddedCrop,
  Shot,
} from "@/components/monitors/monitors-parts";

const s = MONITORS_SECTIONS.timeline;

// The page's one collage: the public updates behind, the Record Incident dialog in front, and the
// monitor's own incidents card as the strip that ties them together. The words keep the left column.
export function MonitorsTimeline() {
  return (
    <section className="wrap py-[60px] min-[1081px]:py-20">
      <div className="grid items-center gap-10 lg:grid-cols-[minmax(0,4fr)_minmax(0,7fr)] lg:gap-14">
        <div className="feat-copy">
          <h2>
            <MonitorsTitle t={s.title} />
          </h2>
          <p>{s.description}</p>
          <MonitorsBullets items={s.bullets} />
        </div>
        <div className="min-w-0">
          <div className="md:flex md:items-start">
            <div className="relative z-0 md:mt-20 md:w-[58%]">
              <PaddedCrop crop={MONITORS_CROP.pastTop} />
            </div>
            <div className="relative z-10 mt-5 md:-ml-[12%] md:mt-0 md:w-[54%]">
              <Shot img={MONITORS_IMG.recordIncident} />
            </div>
          </div>
          <div className="relative z-20 mt-5 md:mx-auto md:-mt-10 md:w-[86%]">
            <Shot img={MONITORS_IMG.incidentsCard} />
          </div>
        </div>
      </div>
    </section>
  );
}
