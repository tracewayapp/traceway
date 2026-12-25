import "./why-error-is-17.css";

const SANS = "Inter Variable, Inter, system-ui, sans-serif";
const MONO = "JetBrains Mono Variable, IBM Plex Mono, ui-monospace, monospace";

type Lane = {
  service: string;
  wrote: string;
  sender: string;
  note: string;
  number: number;
  text: string;
};

const LANES: Lane[] = [
  {
    service: "payments",
    wrote: 'logger.severe("Card authorization…")',
    sender: "Java agent",
    note: "adds the number",
    number: 17,
    text: "SEVERE",
  },
  {
    service: "backup-cron",
    wrote: 'emit({ severityText: "WARNING" })',
    sender: "its own script",
    note: "left the number out",
    number: 0,
    text: "WARNING",
  },
  {
    service: "mailer",
    wrote: 'write("ERROR Could not send…")',
    sender: "file reader",
    note: "sees only plain text",
    number: 0,
    text: "",
  },
];

const HEADS = [
  { x: 40, label: "the code wrote" },
  { x: 540, label: "sent on by" },
  { x: 870, label: "arrives as" },
];

const delay = (seconds: number) => ({ animationDelay: `${seconds}s` });

function Result({ lane, x, y, size, base }: { lane: Lane; x: number; y: number; size: number; base: number }) {
  const adds = lane.number > 0;
  const pill = size * 3;
  return (
    <g>
      <rect x={x} y={y} width={pill} height={size * 1.9} rx={8} fill={adds ? "#3d1322" : "#1c2130"} />
      <rect
        className="sev-fx-flash"
        style={delay(base + 2.1)}
        x={x}
        y={y}
        width={pill}
        height={size * 1.9}
        rx={8}
        fill={adds ? "#ff7d9c" : "#aab2c3"}
        fillOpacity="0.35"
      />
      <text
        x={x + pill / 2}
        y={y + size * 1.3}
        textAnchor="middle"
        fontFamily={MONO}
        fontSize={size}
        fontWeight="600"
        fill={adds ? "#ff7d9c" : "#8a93a5"}
      >
        {lane.number}
      </text>
      <text
        x={x + pill + 18}
        y={y + size * 1.3}
        fontFamily={MONO}
        fontSize={size}
        fontStyle={lane.text ? "normal" : "italic"}
        fill={lane.text ? "#e3e7ef" : "#7f8899"}
      >
        {lane.text || "(none)"}
      </text>
    </g>
  );
}

function Sender({ lane, x, y, w, h, size, at }: { lane: Lane; x: number; y: number; w: number; h: number; size: number; at: number }) {
  const adds = lane.number > 0;
  return (
    <>
      <rect
        x={x}
        y={y}
        width={w}
        height={h}
        rx={12}
        fill={adds ? "#0b2a22" : "#12161f"}
        stroke={adds ? "#2fe0a0" : "#4b5563"}
        strokeWidth="2.5"
      />
      <rect
        className="sev-fx-flash"
        style={delay(at)}
        x={x}
        y={y}
        width={w}
        height={h}
        rx={12}
        fill={adds ? "#2fe0a0" : "#9aa3b5"}
        fillOpacity="0.3"
      />
      <text
        x={x + w / 2}
        y={y + h / 2 + size * 0.36}
        textAnchor="middle"
        fontFamily={SANS}
        fontSize={size}
        fontWeight="700"
        fill="#ffffff"
      >
        {lane.sender}
      </text>
      <text x={x + w / 2} y={y + h + size * 1.15} textAnchor="middle" fontFamily={MONO} fontSize={size * 0.8} fill="#aab2c3">
        {lane.note}
      </text>
    </>
  );
}

function Wrote({ lane, x, y, w, h, size, base }: { lane: Lane; x: number; y: number; w: number; h: number; size: number; base: number }) {
  return (
    <>
      <text x={x} y={y - 10} fontFamily={MONO} fontSize={size * 0.88} fill="#9aa3b5">
        {lane.service}
      </text>
      <rect x={x} y={y} width={w} height={h} rx={12} fill="#0b0e16" stroke="#2a3145" strokeWidth="2" />
      <rect className="sev-fx-flash" style={delay(base)} x={x} y={y} width={w} height={h} rx={12} fill="#ffffff" fillOpacity="0.1" />
      <text x={x + 18} y={y + h / 2 + size * 0.36} fontFamily={MONO} fontSize={size} fill="#d5dbe6">
        {lane.wrote}
      </text>
    </>
  );
}

function Arrow({ x1, x2, y }: { x1: number; x2: number; y: number }) {
  return (
    <>
      <line x1={x1} y1={y} x2={x2 - 10} y2={y} stroke="#4b5563" strokeWidth="2" />
      <path d={`M${x2} ${y} l-11 -6.5 v13 Z`} fill="#4b5563" />
    </>
  );
}

export function LineJourney() {
  return (
    <figure
      className="sev-figure"
      role="img"
      aria-label="Three log lines on their way from the code to the log tool. The payment service's SEVERE line passes through the OpenTelemetry Java agent, which adds the number 17. The backup job's script built its own record with the text WARNING and left the number out, so it arrives at 0. The mailer wrote a plain line to a file, and the program that reads the file sees only plain text, so the line arrives with no level and the number 0."
    >
      <svg className="sev-wide" aria-hidden="true" focusable="false" viewBox="0 0 1070 420" xmlns="http://www.w3.org/2000/svg">
        <rect width="1070" height="420" fill="#000" />
        {HEADS.map((h) => (
          <text key={h.label} x={h.x} y={36} fontFamily={MONO} fontSize="14" letterSpacing="1.5" fill="#7f8899">
            {h.label.toUpperCase()}
          </text>
        ))}
        {LANES.map((lane, i) => {
          const top = 78 + i * 118;
          const mid = top + 28;
          const base = i * 0.45;
          return (
            <g key={lane.service}>
              <Wrote lane={lane} x={40} y={top} w={430} h={56} size={17} base={base} />
              <Arrow x1={470} x2={540} y={mid} />
              <Arrow x1={800} x2={870} y={mid} />
              <circle className="sev-fx-dot" style={delay(base + 0.35)} cx={462} cy={mid} r={6} fill="#ffffff" />
              <Sender lane={lane} x={540} y={top} w={260} h={56} size={19} at={base + 0.75} />
              <Result lane={lane} x={870} y={top + 10} size={19} base={base} />
            </g>
          );
        })}
      </svg>
      <svg className="sev-narrow" aria-hidden="true" focusable="false" viewBox="0 0 520 536" xmlns="http://www.w3.org/2000/svg">
        <rect width="520" height="536" fill="#000" />
        {LANES.map((lane, i) => {
          const top = 44 + i * 172;
          const base = i * 0.45;
          return (
            <g key={lane.service}>
              <Wrote lane={lane} x={20} y={top} w={480} h={50} size={17} base={base} />
              <line x1={64} y1={top + 50} x2={64} y2={top + 64} stroke="#4b5563" strokeWidth="2" />
              <Arrow x1={230} x2={272} y={top + 87} />
              <Sender lane={lane} x={20} y={top + 64} w={210} h={46} size={17} at={base + 0.75} />
              <Result lane={lane} x={272} y={top + 70} size={18} base={base} />
            </g>
          );
        })}
      </svg>
    </figure>
  );
}
