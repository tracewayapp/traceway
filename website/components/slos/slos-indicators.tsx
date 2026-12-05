import { SLOS_SECTIONS } from "@/components/slos/slos-content";
import { Crop, Two } from "@/components/slos/slos-parts";

const s = SLOS_SECTIONS.indicators;

// The list is wide, so the heading and paragraph sit over its five bullets and two wide strips: the
// endpoint and monitor objectives of checkout-api, and every objective of the Shoply Storefront.
export function SlosIndicators() {
  return (
    <section id={s.id} className="py-16 md:py-24">
      <div className="wrap">
        <div className="grid gap-6 lg:grid-cols-[minmax(0,5fr)_minmax(0,6fr)] lg:gap-16">
          <h2 className="max-w-[18ch]">
            <Two t={s.title} />
          </h2>
          <p className="text-[16px] text-pretty lg:pt-2">{s.description}</p>
        </div>
        <ul className="feat-bullets mt-10 sm:grid-cols-2 lg:grid-cols-5 lg:gap-6">
          {s.bullets.map((b) => (
            <li key={b}>{b}</li>
          ))}
        </ul>
        <div className="mt-12 grid gap-5">
          <Crop crop="checkoutApiRowsWide" phone="checkoutApiRows" frame="light" />
          <Crop crop="storefrontTable" frame="light" />
        </div>
      </div>
    </section>
  );
}
