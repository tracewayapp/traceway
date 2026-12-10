import Image from "next/image";

type Source = { name: string; src: string; w: number; h: number; hue: string };

// Each line takes its hue from its logo, darkened where the logo colour is too pale for white.
const SOURCES: Source[] = [
  {
    name: "Browser",
    src: "/images/frameworks/javascript.png",
    w: 45,
    h: 45,
    hue: "#e0b000",
  },
  {
    name: "Node.js",
    src: "/images/frameworks/node.png",
    w: 256,
    h: 256,
    hue: "#5fa04e",
  },
  {
    name: "React",
    src: "/images/frameworks/react.png",
    w: 45,
    h: 40,
    hue: "#149eca",
  },
  {
    name: "Next.js",
    src: "/images/frameworks/nextjs.png",
    w: 45,
    h: 45,
    hue: "#4b5563",
  },
  {
    name: "Svelte",
    src: "/images/frameworks/svelte.png",
    w: 45,
    h: 45,
    hue: "#ff3e00",
  },
  {
    name: "jQuery",
    src: "/images/frameworks/jquery.png",
    w: 45,
    h: 45,
    hue: "#0769ad",
  },
  {
    name: "Flutter",
    src: "/images/frameworks/flutter.png",
    w: 52,
    h: 64,
    hue: "#2b9be8",
  },
  {
    name: "iOS",
    src: "/images/frameworks/swift.png",
    w: 200,
    h: 171,
    hue: "#f05138",
  },
  {
    name: "Android",
    src: "/images/frameworks/android.png",
    w: 45,
    h: 36,
    hue: "#2fbf71",
  },
];

// What every resolved frame gets back.
const PRODUCTS = [
  { name: "File" },
  { name: "Line" },
  { name: "Column" },
  { name: "Function" },
  { name: "Inlined calls" },
];

const ROW = 52;
const H = Math.max(SOURCES.length, PRODUCTS.length) * ROW;
const CY = H / 2;
const COBALT = "var(--cobalt)";
const TILE_SHADOW = "0 12px 26px -16px rgba(10, 14, 24, 0.32)";

// Lines arrive at the hub side by side, like strands of one cable.
const arrive = (i: number, n: number, gap: number) =>
  CY + (i - (n - 1) / 2) * gap;
const rowY = (i: number, n: number) => ((i + 0.5) * H) / n;

function LogoTile({ s, size }: { s: Source; size: number }) {
  return (
    <span
      className="grid shrink-0 place-items-center rounded-xl border border-hair-2 bg-ink-0"
      style={{ width: size, height: size, boxShadow: TILE_SHADOW }}
    >
      <Image
        src={s.src}
        alt=""
        width={s.w}
        height={s.h}
        className="h-[52%] w-auto object-contain"
      />
    </span>
  );
}

function OtelTile({ size }: { size: number }) {
  return (
    <span
      className="grid shrink-0 place-items-center rounded-[22px] border border-hair-2 bg-ink-0"
      style={{
        width: size,
        height: size,
        boxShadow: "0 22px 44px -22px rgba(10, 14, 24, 0.45)",
      }}
    >
      <Image
        src="/images/frameworks/otel.png"
        alt="OpenTelemetry"
        width={250}
        height={250}
        className="h-auto w-[60%]"
      />
    </span>
  );
}

function TracewayTile() {
  return (
    <span
      className="grid shrink-0 place-items-center rounded-2xl px-5 py-4"
      style={{
        background: "#0b0e16",
        boxShadow: "0 22px 44px -20px rgba(10, 14, 24, 0.55)",
      }}
    >
      <Image
        src="/images/logo.png"
        alt="Traceway"
        width={249}
        height={62}
        className="h-7 w-auto"
        style={{ filter: "invert(1) brightness(1.1)" }}
      />
    </span>
  );
}

function ProductChip({ p }: { p: (typeof PRODUCTS)[number] }) {
  return (
    <span
      className="inline-flex items-center gap-2 rounded-full border border-hair-2 bg-ink-0 px-3.5 py-1.5 font-mono text-[13px] font-medium text-fg-0"
      style={{ boxShadow: "0 8px 20px -14px rgba(10, 14, 24, 0.3)" }}
    >
      <span
        aria-hidden
        className="size-1.5 rounded-full"
        style={{ background: COBALT }}
      />
      {p.name}
    </span>
  );
}

const label = "font-mono text-[11px] tracking-[0.08em] text-fg-3";

function Desktop() {
  return (
    <div
      className="hidden lg:grid"
      style={{
        gridTemplateColumns: "170px minmax(0,1fr) auto minmax(0,0.8fr) 150px",
        height: H,
      }}
    >
      <ul
        className="grid"
        style={{ gridTemplateRows: `repeat(${SOURCES.length}, 1fr)` }}
      >
        {SOURCES.map((s) => (
          <li key={s.name} className="flex items-center justify-end gap-3">
            <span className="text-[14px] text-fg-1">{s.name}</span>
            <LogoTile s={s} size={42} />
          </li>
        ))}
      </ul>

      <svg
        aria-hidden
        className="h-full w-full"
        viewBox={`0 0 100 ${H}`}
        preserveAspectRatio="none"
        fill="none"
      >
        {SOURCES.map((s, i) => {
          const y0 = rowY(i, SOURCES.length);
          const y1 = arrive(i, SOURCES.length, 5);
          return (
            <path
              key={s.name}
              d={`M0 ${y0} C 55 ${y0}, 45 ${y1}, 100 ${y1}`}
              stroke={s.hue}
              strokeWidth={2.25}
              strokeLinecap="round"
              vectorEffect="non-scaling-stroke"
            />
          );
        })}
      </svg>

      <div className="flex items-center">
        <span className="relative">
          <OtelTile size={108} />
          <span
            className={`${label} absolute left-1/2 top-full mt-3 -translate-x-1/2 whitespace-nowrap`}
          >
            OpenTelemetry
          </span>
        </span>
        <span className="relative mx-1 flex w-16 items-center">
          <span
            className="h-[3px] w-full rounded-full"
            style={{ background: COBALT }}
          />
          <span
            className={`${label} absolute bottom-full left-1/2 mb-2 -translate-x-1/2 whitespace-nowrap`}
          >
            OTLP
          </span>
        </span>
        <TracewayTile />
      </div>

      <svg
        aria-hidden
        className="h-full w-full"
        viewBox={`0 0 100 ${H}`}
        preserveAspectRatio="none"
        fill="none"
      >
        {PRODUCTS.map((p, i) => {
          const y0 = arrive(i, PRODUCTS.length, 3);
          const y1 = rowY(i, PRODUCTS.length);
          return (
            <path
              key={p.name}
              d={`M0 ${y0} C 50 ${y0}, 45 ${y1}, 100 ${y1}`}
              stroke={COBALT}
              strokeOpacity={0.7}
              strokeWidth={1.75}
              strokeLinecap="round"
              vectorEffect="non-scaling-stroke"
            />
          );
        })}
      </svg>

      <ul
        className="grid"
        style={{ gridTemplateRows: `repeat(${PRODUCTS.length}, 1fr)` }}
      >
        {PRODUCTS.map((p) => (
          <li key={p.name} className="flex items-center pl-2">
            <ProductChip p={p} />
          </li>
        ))}
      </ul>
    </div>
  );
}

function Stacked() {
  const n = SOURCES.length;
  return (
    <div className="flex flex-col items-center lg:hidden">
      <ul className="grid w-full max-w-[380px] grid-cols-3 gap-x-3 gap-y-4">
        {SOURCES.map((s) => (
          <li key={s.name} className="flex flex-col items-center gap-1.5">
            <LogoTile s={s} size={48} />
            <span className="text-[12px] text-fg-2">{s.name}</span>
          </li>
        ))}
      </ul>

      <svg
        aria-hidden
        className="mt-3 h-16 w-full max-w-[380px]"
        viewBox="0 0 100 64"
        preserveAspectRatio="none"
        fill="none"
      >
        {SOURCES.map((s, i) => {
          // Three lines leave from under each column of the 3 x 3 grid.
          const x0 =
            ((i % 3) + 0.5) * (100 / 3) + (Math.floor(i / 3) - 1) * 2.5;
          const x1 = 50 + (i - (n - 1) / 2) * 1.6;
          return (
            <path
              key={s.name}
              d={`M${x0} 0 C ${x0} 34, ${x1} 30, ${x1} 64`}
              stroke={s.hue}
              strokeWidth={2}
              strokeLinecap="round"
              vectorEffect="non-scaling-stroke"
            />
          );
        })}
      </svg>

      <OtelTile size={96} />
      <span className={`${label} mt-2`}>OpenTelemetry</span>

      <span
        className="my-3 h-10 w-[3px] rounded-full"
        style={{ background: COBALT }}
      />

      <TracewayTile />

      <svg
        aria-hidden
        className="mt-2 h-12 w-full max-w-[380px]"
        viewBox="0 0 100 48"
        preserveAspectRatio="none"
        fill="none"
      >
        {[10, 30, 50, 70, 90].map((x) => (
          <path
            key={x}
            d={`M50 0 C 50 26, ${x} 22, ${x} 48`}
            stroke={COBALT}
            strokeOpacity={0.7}
            strokeWidth={1.75}
            strokeLinecap="round"
            vectorEffect="non-scaling-stroke"
          />
        ))}
      </svg>

      <ul className="mt-2 flex max-w-[420px] flex-wrap justify-center gap-2">
        {PRODUCTS.map((p) => (
          <li key={p.name}>
            <ProductChip p={p} />
          </li>
        ))}
      </ul>
    </div>
  );
}

// T02 (copied from components/home-variants/t02-otel-pipe.tsx): every SDK whose traces get symbolicated, through
// OpenTelemetry into Traceway, out to what each resolved frame carries.
export function SymbolicationOtelPipe() {
  return (
    <section
      className="overflow-hidden border-t border-hair py-20 md:py-24"
      data-proposal="symbolication-otel-pipe"
      data-code="T02"
      data-title="Symbolicated on OTLP ingest"
    >
      <div className="wrap">
        <div className="mx-auto max-w-[860px] text-center">
          <h2>
            Stack traces that arrive over OpenTelemetry{" "}
            <em>are symbolicated before Traceway stores them.</em>
          </h2>
          <p className="muted mx-auto mt-4 max-w-[540px] text-pretty">
            The resolved trace is the one that gets grouped and stored, so
            nothing is re-resolved when you open an issue.
          </p>
        </div>

        <div className="mx-auto mt-14 max-w-[1080px]">
          <Desktop />
          <Stacked />
        </div>
      </div>
    </section>
  );
}
