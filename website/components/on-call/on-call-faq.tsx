import { FaqList } from "@/components/faq-list";
import { ON_CALL_FAQ_TITLE } from "@/components/on-call/on-call-content";
import { FAQ_ITEMS } from "@/components/on-call/on-call-parts";

// The questions beside their title, split like the rest of the page.
export function OnCallFaq() {
  return (
    <section className="wrap pt-16 pb-24 md:pt-20">
      <div className="grid gap-8 md:grid-cols-[minmax(0,4fr)_minmax(0,7fr)] md:gap-16">
        <h2 className="max-w-[14ch]">{ON_CALL_FAQ_TITLE}</h2>
        <FaqList items={FAQ_ITEMS} />
      </div>
    </section>
  );
}
