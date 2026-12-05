import { STACK_SYMBOLICATION } from "@/components/stack-traces/stack-traces-content";
import { Partial, STACK_IMG, TextLink, TwoTone } from "@/components/stack-traces/stack-traces-parts";

// Split section: the heading left, the words, link and a deobfuscated Android stack trace right.
export function StackTracesSymbolication() {
  return (
    <section id={STACK_SYMBOLICATION.id} className="wrap border-t border-hair py-16 md:py-20">
      <div className="grid items-start gap-8 md:grid-cols-2 md:gap-16">
        <h2>
          <TwoTone t={STACK_SYMBOLICATION.title} />
        </h2>
        <div>
          <p className="leading-relaxed text-fg-2">{STACK_SYMBOLICATION.description}</p>
          <TextLink href={STACK_SYMBOLICATION.link.href} label={STACK_SYMBOLICATION.link.label} className="mt-6" />
          <div className="feat-visual mt-10 p-4 sm:p-7">
            <Partial img={STACK_IMG.android} max={560} />
          </div>
        </div>
      </div>
    </section>
  );
}
