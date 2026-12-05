"use client";

import Image from "next/image";
import { useState } from "react";
import { Film, MousePointer2, SlidersHorizontal, TextCursorInput } from "lucide-react";

const frames = [
  { label: "Opened form", file: "form-open", icon: MousePointer2, alt: "The Flutter form opens with an empty name field and an unchecked terms box." },
  { label: "Filled in form", file: "form-filled", icon: TextCursorInput, alt: "The name is replaced by asterisks, the password is hidden, and the terms box is checked." },
  { label: "Moved slider", file: "form-slider", icon: SlidersHorizontal, alt: "The slider has moved to the right. The name and password are still masked." },
];

export function ExampleReplay() {
  const [selected, setSelected] = useState(1);
  const frame = frames[selected];

  return (
    <figure className="overflow-hidden rounded-[14px] border border-white/15 bg-[#111722] shadow-2xl">
      <figcaption className="flex items-center justify-between gap-3 border-b border-white/10 px-5 py-3 text-sm text-fg-0">
        <span className="inline-flex items-center gap-2 font-semibold"><Film size={16} aria-hidden /> Example replay</span>
        <span className="font-mono text-xs text-fg-2">Flutter · Wireframe</span>
      </figcaption>
      <div className="grid sm:grid-cols-[1.2fr_1fr]">
        <div
          className="grid place-items-center px-6 py-6 sm:py-8"
          style={{ background: "radial-gradient(ellipse at 50% 70%, #34466d, #1a2539 80%)" }}
        >
          <div className="aspect-[400/506] w-full max-w-[248px] overflow-hidden rounded-lg border border-white/15 bg-[#faf8ff] shadow-xl">
            <Image src={`/images/flutter-replay/${frame.file}.png`} alt={frame.alt} width={400} height={680} priority className="block h-auto w-full" />
          </div>
        </div>
        <div className="self-center px-4 py-4 sm:px-5">
          <p className="mb-2 text-sm font-medium text-fg-1">Recorded actions</p>
          <div role="group" aria-label="Show a recorded Flutter frame" className="grid gap-1">
            {frames.map(({ label, icon: Icon }, index) => (
              <button
                key={label}
                type="button"
                aria-pressed={selected === index}
                onClick={() => setSelected(index)}
                className="flex min-h-10 items-center gap-3 rounded-md border border-transparent px-3 text-left text-sm text-fg-2 hover:bg-white/5 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-[#92aeff] aria-pressed:border-[#6688ff]/40 aria-pressed:bg-[#5579fa]/15 aria-pressed:text-[#b6c7ff]"
              >
                <Icon size={15} aria-hidden /> {label}
              </button>
            ))}
          </div>
        </div>
      </div>
    </figure>
  );
}
