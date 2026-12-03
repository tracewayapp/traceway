// The season's review ask, shown in Nextra's top banner (theme.config.jsx
// `banner`). Nextra remembers a dismissal in localStorage under the banner's
// key. The strip only shows in season: the inline script below marks <html>
// with `giving-season` while the page is still being parsed, and only then
// does styles/custom.css show the banner, so it never flashes out of season.

const SEASON_SCRIPT =
  "(function(){var d=new Date(),m=d.getMonth(),n=d.getDate();if(m===11||(m===10&&n>=27)||(m===0&&n<=7))document.documentElement.classList.add('giving-season')})()";

const GIVING_URL = "https://tracewayapp.com/giving";

const SEGMENTS = 6;
const TOP = 2;
const DEPTH = 6;

function sag(x) {
  const span = 100 / SEGMENTS;
  const f = (((x % span) + span) % span) / span;
  return TOP + DEPTH * Math.sin(Math.PI * f);
}

const POINTS = Array.from({ length: 201 }, (_, i) => {
  const x = i / 2;
  return `${(x * 10).toFixed(1)} ${sag(x).toFixed(2)}`;
}).join(" ");

// Pieces hang only at the two ends, clear of the text in the middle. Their
// colors (tones) follow the docs theme, see styles/custom.css.
const PIECES = [
  { x: 3, kind: "flake", tone: "flake", drop: 3, size: 14 },
  { x: 8, kind: "star", tone: "star", drop: 8, size: 11 },
  { x: 13, kind: "flake", tone: "flake-2", drop: 2, size: 11 },
  { x: 18, kind: "flake", tone: "flake", drop: 7, size: 13, wide: true },
  { x: 82, kind: "flake", tone: "flake", drop: 7, size: 13, wide: true },
  { x: 87, kind: "flake", tone: "flake-2", drop: 2, size: 11 },
  { x: 92, kind: "star", tone: "star", drop: 8, size: 11 },
  { x: 97, kind: "flake", tone: "flake", drop: 3, size: 14 },
];

function Flake() {
  return (
    <g
      fill="none"
      stroke="currentColor"
      strokeWidth="2.6"
      strokeLinecap="round"
      transform="translate(20 20)"
    >
      <path d="M0 -17V17M-14.7 -8.5L14.7 8.5M-14.7 8.5L14.7 -8.5" />
      <path d="M-4 -13L0 -9L4 -13M-4 13L0 9L4 13" />
      <path d="M-4 -13L0 -9L4 -13M-4 13L0 9L4 13" transform="rotate(60)" />
      <path d="M-4 -13L0 -9L4 -13M-4 13L0 9L4 13" transform="rotate(120)" />
    </g>
  );
}

function Star() {
  return (
    <path
      d="M20 2 L25 14 L38 15 L28 24 L31 37 L20 30 L9 37 L12 24 L2 15 L15 14 Z"
      fill="currentColor"
    />
  );
}

export default function GivingStrip() {
  return (
    <>
      <script dangerouslySetInnerHTML={{ __html: SEASON_SCRIPT }} />
      <span className="giving-strip-garland" aria-hidden="true">
        <svg
          className="giving-strip-string"
          viewBox="0 0 1000 10"
          preserveAspectRatio="none"
        >
          <polyline
            points={POINTS}
            fill="none"
            strokeWidth="1.2"
            vectorEffect="non-scaling-stroke"
          />
        </svg>
        {PIECES.map((p) => (
          <span
            key={p.x}
            className={`giving-strip-piece${p.wide ? " giving-strip-wide" : ""}`}
            style={{
              left: `calc(${p.x}% - ${p.size / 2}px)`,
              top: sag(p.x),
              animationDelay: `${(-(p.x % 9) * 0.45).toFixed(2)}s`,
            }}
          >
            <span className="giving-strip-thread" style={{ height: p.drop }} />
            <svg
              width={p.size}
              height={p.size}
              viewBox="0 0 40 40"
              className={`giving-strip-${p.tone}`}
            >
              {p.kind === "flake" ? <Flake /> : <Star />}
            </svg>
          </span>
        ))}
      </span>
      <a className="giving-strip-link" href={GIVING_URL}>
        <strong>Your next coffee is on us.</strong>
        <span className="giving-strip-arrow"> →</span>{" "}
        <span className="giving-strip-long">
          Tell us how Traceway is working for you.
        </span>{" "}
        <span className="giving-strip-cta">Share your experience →</span>
      </a>
    </>
  );
}
