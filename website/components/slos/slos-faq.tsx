import { FaqList } from "@/components/faq-list";
import { SLOS_FAQ, SLOS_FAQ_TITLE } from "@/components/slos/slos-content";

// The heading on the left, the questions on the right.
export function SlosFaq() {
  return (
    <section className="wrap pt-20 pb-24 md:pt-24">
      <div className="grid gap-8 md:grid-cols-[minmax(0,4fr)_minmax(0,7fr)] md:gap-16">
        <h2 className="max-w-[12ch]">{SLOS_FAQ_TITLE}</h2>
        <FaqList items={SLOS_FAQ} />
      </div>
    </section>
  );
}
