import { section } from "@/components/on-call/on-call-content";
import { Bullets, DarkPanel, DarkShot, Title } from "@/components/on-call/on-call-parts";

// A wide strip: the pages queue is a wide list. It has no light capture, so it sits on black.
export function OnCallPages() {
  const s = section("pages");
  return (
    <section id={s.id} className="scroll-mt-24 pt-20 pb-16 md:pt-28 md:pb-20">
      <div className="wrap">
        <div className="grid items-end gap-8 lg:grid-cols-[minmax(0,1fr)_minmax(0,1fr)] lg:gap-16">
          <div className="min-w-0">
            <h2 className="max-w-[18ch]">
              <Title t={s.title} />
            </h2>
            <p className="mt-5 max-w-[520px] text-[17px] text-fg-1">{s.description}</p>
          </div>
          <Bullets items={s.bullets} className="lg:mb-1" />
        </div>
        {s.image ? (
          <DarkPanel className="mt-12 sm:p-6">
            <DarkShot img={s.image} />
          </DarkPanel>
        ) : null}
      </div>
    </section>
  );
}
