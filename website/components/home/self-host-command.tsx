import { Fragment } from "react";

// The self-host command split into rows joined with backslashes.
const ROW_1 = ["docker", "run", "-d", "-p", "80:80", "-v", "traceway-data:/data"];
const ROW_2 = ["-e", "JWT_SECRET=$(openssl rand -hex 32)", "ghcr.io/tracewayapp/traceway:duckdb"];

// Wide boxes: two rows, the font sized so the longer one fits. Narrow boxes (phones): three rows, the
// image name on its own continuation line, and a smaller floor so the first row still fits.
const CSS = `
.self-host-cmd { font-size: clamp(11px, calc(100cqi / 46), var(--cmd-max)); }
.self-host-cmd-break { display: none; }
@container (max-width: 500px) {
  .self-host-cmd { font-size: clamp(9.5px, calc(100cqi / 31), var(--cmd-max)); }
  .self-host-cmd-break { display: inline; }
  .self-host-cmd-image { display: block; }
}`;

function tone(word: string, first: boolean) {
  if (first) return "text-fg-0";
  if (word.startsWith("ghcr.io")) return "text-a2";
  if (word.startsWith("-")) return "text-fg-3";
  return "text-fg-1";
}

function Words({ words, lead }: { words: string[]; lead: boolean }) {
  return (
    <>
      {words.map((w, i) => (
        <Fragment key={i}>
          <span className={`whitespace-nowrap ${tone(w, lead && i < 2)}`}>{w}</span>
          {i < words.length - 1 ? " " : null}
        </Fragment>
      ))}
    </>
  );
}

export function SelfHostCommand({
  max = 14,
  prompt = true,
  promptClassName = "text-a2",
  className = "",
}: {
  /** Largest font size in px, used when the box is wide enough. */
  max?: number;
  prompt?: boolean;
  promptClassName?: string;
  className?: string;
}) {
  return (
    <span className={`block min-w-0 ${className}`} style={{ containerType: "inline-size" }}>
      <style>{CSS}</style>
      <span className="self-host-cmd block font-mono leading-[1.65]" style={{ ["--cmd-max" as string]: `${max}px` }}>
        <span className="block">
          {prompt ? (
            <span className={`select-none ${promptClassName}`} aria-hidden>
              ${" "}
            </span>
          ) : null}
          <Words words={ROW_1} lead />{" "}
          <span className="text-fg-3">\</span>
        </span>
        <span className="block pl-[2ch]">
          <Words words={ROW_2.slice(0, 2)} lead={false} />
          <span className="self-host-cmd-break">
            {" "}
            <span className="text-fg-3">\</span>
          </span>{" "}
          <span className="self-host-cmd-image">
            <Words words={ROW_2.slice(2)} lead={false} />
          </span>
        </span>
      </span>
    </span>
  );
}
