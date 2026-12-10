import Image from "next/image";
import Link from "next/link";
import { ArrowRight, Database } from "lucide-react";

import { CLOUD } from "@/components/home-variants/kit";

const TILE_SHADOW = "0 14px 30px -18px rgba(10, 14, 24, 0.32)";

const SENDERS = [
  { src: "/images/frameworks/node.png", w: 256, h: 256 },
  { src: "/images/frameworks/stdlib.png", w: 45, h: 45 },
  { src: "/images/frameworks/react.png", w: 45, h: 40 },
  { src: "/images/frameworks/swift.png", w: 200, h: 171 },
  { src: "/images/frameworks/android.png", w: 45, h: 36 },
];

// ClickHouse's mark: four tall bars and a short one, yellow on black.
function ClickHouseMark() {
  return (
    <span
      className="grid size-9 shrink-0 place-items-center rounded-lg"
      style={{ background: "#0b0e16" }}
    >
      <svg viewBox="0 0 9 8" className="h-4 w-auto" aria-hidden>
        {[0, 2, 4, 6].map((x) => (
          <rect key={x} x={x} y={0} width={1} height={8} fill="#ffcc01" />
        ))}
        <rect x={8} y={3.2} width={1} height={1.6} fill="#ffcc01" />
      </svg>
    </span>
  );
}

function PostgresMark() {
  return (
    <span
      className="grid size-9 shrink-0 place-items-center rounded-lg"
      style={{ background: "#336791" }}
    >
      <Database className="size-[18px] text-white" strokeWidth={2.2} />
    </span>
  );
}

function Tile({
  children,
  className = "",
}: {
  children: React.ReactNode;
  className?: string;
}) {
  return (
    <div
      className={`rounded-xl border border-hair-2 bg-ink-0 p-3.5 sm:p-4 ${className}`}
      style={{ boxShadow: TILE_SHADOW }}
    >
      {children}
    </div>
  );
}

function Stack() {
  return (
    <div className="min-w-0 space-y-2.5">
      <div
        className="flex flex-wrap items-center gap-x-4 gap-y-1.5 rounded-xl px-4 py-4 sm:px-5"
        style={{
          background: "#0b0e16",
          boxShadow: "0 20px 40px -22px rgba(10, 14, 24, 0.55)",
        }}
      >
        <Image
          src="/images/logo.png"
          alt="Traceway"
          width={249}
          height={62}
          className="h-6 w-auto"
          style={{ filter: "invert(1) brightness(1.1)" }}
        />
        <span className="font-mono text-[12px] text-[#8a93a6]">
          the same open-source Traceway
        </span>
      </div>

      <div className="grid grid-cols-2 gap-2.5">
        <Tile className="flex flex-col gap-2.5 sm:flex-row sm:items-center sm:gap-3">
          <ClickHouseMark />
          <div className="min-w-0">
            <p className="text-[15px] font-semibold leading-tight text-fg-0">
              ClickHouse
            </p>
            <p className="mt-0.5 font-mono text-[11.5px] leading-snug text-fg-3">
              logs, traces, metrics
            </p>
          </div>
        </Tile>
        <Tile className="flex flex-col gap-2.5 sm:flex-row sm:items-center sm:gap-3">
          <PostgresMark />
          <div className="min-w-0">
            <p className="text-[15px] font-semibold leading-tight text-fg-0">
              PostgreSQL
            </p>
            <p className="mt-0.5 font-mono text-[11.5px] leading-snug text-fg-3">
              projects, users, rules
            </p>
          </div>
        </Tile>
      </div>
    </div>
  );
}

// A square bracket down the right of the stack, labelled in cobalt.
function Bracket() {
  return (
    <div className="flex h-full items-stretch">
      <span
        aria-hidden
        className="w-3 rounded-r-lg border-y-2 border-r-2 border-cobalt"
      />
      <span className="flex items-center pl-2">
        <span className="whitespace-nowrap font-mono text-[12px] font-medium tracking-[0.04em] text-cobalt [writing-mode:vertical-rl]">
          we run this
        </span>
      </span>
    </div>
  );
}

// K08 for /cloud: what Traceway Cloud operates, drawn as a stack under the one line you send OpenTelemetry to.
export function WeRunThis() {
  return (
    <section
      className="py-20"
      data-proposal="cloud-we-run"
      data-code="K08"
      data-title="What we run for you"
    >
      <div className="wrap grid items-center gap-14 lg:grid-cols-[minmax(0,0.9fr)_minmax(0,1.1fr)]">
        <div>
          <h2>
            On Traceway Cloud{" "}
            <em>we run the servers, the databases and the storage.</em>
          </h2>
          <p className="muted mt-4 max-w-[440px] text-pretty">
            Point OpenTelemetry at one address and we operate every layer under
            it.
          </p>
          <div className="mt-8 flex flex-wrap gap-3">
            <Link href={CLOUD.register} className="btn btn-accent">
              Get started <ArrowRight className="h-4 w-4" />
            </Link>
            <Link
              href="https://docs.tracewayapp.com/client/otel"
              className="btn btn-ghost"
            >
              Read the OpenTelemetry setup
            </Link>
          </div>
        </div>

        <div className="mx-auto w-full max-w-[600px]">
          <div className="flex flex-wrap items-center gap-3 rounded-xl border border-dashed border-hair-2 px-4 py-3.5 sm:px-5">
            <span
              className="grid size-10 shrink-0 place-items-center rounded-xl border border-hair-2 bg-ink-0"
              style={{ boxShadow: TILE_SHADOW }}
            >
              <Image
                src="/images/frameworks/otel.png"
                alt="OpenTelemetry"
                width={250}
                height={250}
                className="h-auto w-[62%]"
              />
            </span>
            <div className="min-w-0">
              <p className="text-[15px] font-semibold leading-tight text-fg-0">
                You send OpenTelemetry
              </p>
              <p className="mt-0.5 break-all font-mono text-[11.5px] text-fg-3">
                cloud.tracewayapp.com/api/otel
              </p>
            </div>
            <div aria-hidden className="ml-auto hidden -space-x-1.5 sm:flex">
              {SENDERS.map((s) => (
                <span
                  key={s.src}
                  className="grid size-8 place-items-center rounded-lg border border-hair-2 bg-ink-0"
                  style={{ boxShadow: TILE_SHADOW }}
                >
                  <Image
                    src={s.src}
                    alt=""
                    width={s.w}
                    height={s.h}
                    className="h-[55%] w-auto object-contain"
                  />
                </span>
              ))}
            </div>
          </div>

          <div
            aria-hidden
            className="flex items-center justify-center gap-2 py-2.5 pr-10"
          >
            <svg viewBox="0 0 16 34" className="h-[34px] w-4">
              <path
                d="M8 1 V30"
                stroke="#1f4fe0"
                strokeWidth={2}
                strokeDasharray="3 3"
              />
              <path
                d="M3 25 L8 31 L13 25"
                fill="none"
                stroke="#1f4fe0"
                strokeWidth={2}
                strokeLinecap="round"
                strokeLinejoin="round"
              />
            </svg>
            <span className="font-mono text-[11px] text-fg-3">OTLP/HTTP</span>
          </div>

          <div className="grid grid-cols-[minmax(0,1fr)_auto] gap-3">
            <Stack />
            <Bracket />
          </div>
        </div>
      </div>
    </section>
  );
}
