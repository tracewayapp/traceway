import {
  REPLACES,
  REPLACED_COUNT,
  CLOUD,
} from "@/components/home-variants/kit";

const PAPER = "#f4f1e8";
const INK = "#1a1d24";
const FADED = "#8c887c";
const RULE = "rgba(26, 29, 36, 0.28)";

function Dashed() {
  return <div className="my-3" style={{ borderTop: `1px dashed ${RULE}` }} />;
}

function Total({
  label,
  value,
  strong = false,
}: {
  label: string;
  value: string;
  strong?: boolean;
}) {
  return (
    <div
      className="flex items-baseline gap-2"
      style={{ fontWeight: strong ? 700 : 500, fontSize: strong ? 15 : 13 }}
    >
      <span className="shrink-0">{label}</span>
      <span
        className="flex-1 translate-y-[-3px]"
        style={{ borderBottom: `1px dotted ${RULE}` }}
        aria-hidden
      />
      <span className="shrink-0">{value}</span>
    </div>
  );
}

/** A printed till receipt: the 24 replaced tools struck through, grouped by job. */
export function V06Receipt() {
  return (
    <div
      className="mx-auto w-full max-w-[430px]"
      style={{ filter: "drop-shadow(0 22px 34px rgba(0, 0, 0, 0.5))" }}
    >
      <div
        className="font-mono px-6 pt-7 pb-4 sm:px-7"
        style={{ background: PAPER, color: INK, borderRadius: "4px 4px 0 0" }}
      >
        <div className="text-center">
          <div className="text-[15px] font-bold tracking-[0.18em]">
            TRACEWAY
          </div>
          <div
            className="mt-1 text-[11px] tracking-[0.08em]"
            style={{ color: FADED }}
          >
            CANCELLATIONS · DEC 2026
          </div>
        </div>
        <Dashed />
        <div className="flex flex-col gap-2.5">
          {REPLACES.map((row) => (
            <div key={row.what}>
              <div
                className="text-[10px] uppercase tracking-[0.1em]"
                style={{ color: FADED }}
              >
                {row.what}
              </div>
              <div className="mt-0.5 flex flex-wrap gap-x-3 gap-y-0 text-[13px] leading-[1.5]">
                {row.tools.map((tool) => (
                  <s
                    key={tool}
                    style={{
                      textDecorationColor: INK,
                      textDecorationThickness: "1.5px",
                    }}
                  >
                    {tool}
                  </s>
                ))}
              </div>
            </div>
          ))}
        </div>
        <Dashed />
        <Total label="Tools cancelled" value={String(REPLACED_COUNT)} />
        <div className="mt-2 flex flex-col gap-1.5">
          <Total label="Traceway Cloud" value="from $0" strong />
          <Total label="Self-hosted" value="$0" strong />
        </div>
        <Dashed />
        <div
          className="text-center text-[11px] leading-[1.6]"
          style={{ color: FADED }}
        >
          Premium {CLOUD.premium.price} {CLOUD.premium.per} · MIT licensed
          <br />
          KEEP THIS RECEIPT
        </div>
      </div>
      {/* Torn edge: a row of paper teeth under the body. */}
      <div
        aria-hidden
        style={{
          height: 9,
          background: `linear-gradient(135deg, ${PAPER} 25%, transparent 25%) -9px 0 / 18px 18px repeat-x, linear-gradient(225deg, ${PAPER} 25%, transparent 25%) -9px 0 / 18px 18px repeat-x`,
        }}
      />
    </div>
  );
}
