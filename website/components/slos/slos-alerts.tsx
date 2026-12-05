import { SLOS_SECTIONS } from "@/components/slos/slos-content";
import { AlertCollage, Bullets, Two } from "@/components/slos/slos-parts";

const s = SLOS_SECTIONS.alerts;

// The page's one collage: the burn rate rule on Platform pager at the back, the SLO's two alert rules
// (one pages, one goes to a chat channel) in front, and the three presets tying them together.
export function SlosAlerts() {
  return (
    <section id={s.id} className="py-16 md:py-24">
      <div className="wrap grid items-center gap-12 lg:grid-cols-[minmax(0,4fr)_minmax(0,7fr)] lg:gap-16">
        <div className="min-w-0">
          <h2>
            <Two t={s.title} />
          </h2>
          <p className="mt-5 max-w-[460px] text-[16px] text-pretty">{s.description}</p>
          <Bullets items={s.bullets} className="max-w-[460px]" />
        </div>
        <div className="min-w-0">
          <AlertCollage />
        </div>
      </div>
    </section>
  );
}
