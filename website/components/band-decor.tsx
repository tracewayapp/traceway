import { Holiday } from "@/components/holiday";

/** The hanging ornaments the white band opens with (holiday season only, like every Holiday image). */
export function BandOrnaments() {
  return (
    <div className="wrap relative hidden md:block" aria-hidden>
      <Holiday src="/holiday/ornament-fringe.svg" width={256} height={68} className="absolute right-7 -top-[3px] w-[224px]" />
    </div>
  );
}

/** A soft shade along the top edge of a section, as if the block above casts a shadow onto it. */
export function TopShade() {
  return (
    <div
      aria-hidden
      className="pointer-events-none absolute inset-x-0 top-0 z-[1] h-11"
      style={{
        background: "linear-gradient(to bottom, rgba(15, 23, 42, 0.11), rgba(15, 23, 42, 0))",
        WebkitMaskImage: "linear-gradient(to right, transparent 3%, #000 16%, #000 84%, transparent 97%)",
        maskImage: "linear-gradient(to right, transparent 3%, #000 16%, #000 84%, transparent 97%)",
      }}
    />
  );
}
