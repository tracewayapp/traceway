// The season's snowflake garland: a string that sags between four tie points,
// with snowflakes and stars hanging from it. The Cloud dashboard card and the
// docs banner draw the same garland.

const SNOW = "#f4f8fb";
const ICE = "#bfe0f2";
const GOLD = "#e9ae51";

const STRING_TOP = 4;
const STRING_DEPTH = 12;
const SEGMENTS = 4;

type Piece = {
  x: number;
  kind: "flake" | "star";
  color: string;
  drop: number;
  scale?: number;
};

const PIECES: Piece[] = [
  { x: 6, kind: "flake", color: SNOW, drop: 6 },
  { x: 13, kind: "star", color: GOLD, drop: 12, scale: 0.8 },
  { x: 20, kind: "flake", color: ICE, drop: 4, scale: 0.8 },
  { x: 31, kind: "flake", color: SNOW, drop: 10 },
  { x: 38, kind: "star", color: GOLD, drop: 6, scale: 0.8 },
  { x: 45, kind: "flake", color: ICE, drop: 4, scale: 0.8 },
  { x: 56, kind: "flake", color: SNOW, drop: 6 },
  { x: 63, kind: "star", color: GOLD, drop: 12, scale: 0.8 },
  { x: 70, kind: "flake", color: ICE, drop: 4, scale: 0.8 },
  { x: 81, kind: "flake", color: SNOW, drop: 10 },
  { x: 88, kind: "star", color: GOLD, drop: 6, scale: 0.8 },
  { x: 95, kind: "flake", color: ICE, drop: 4, scale: 0.8 },
];

const PIECE_SIZE = 28;

// Height of the string at x percent across the card.
function sag(x: number): number {
  const span = 100 / SEGMENTS;
  const f = (((x % span) + span) % span) / span;
  return STRING_TOP + STRING_DEPTH * Math.sin(Math.PI * f);
}

const STRING_HEIGHT = STRING_TOP + STRING_DEPTH + 4;
const STRING_POINTS = Array.from({ length: 201 }, (_, i) => {
  const x = i / 2;
  return `${(x * 10).toFixed(1)} ${sag(x).toFixed(2)}`;
}).join(" ");

function Symbols() {
  return (
    <svg
      width="0"
      height="0"
      className="absolute"
      aria-hidden
      focusable="false"
    >
      <defs>
        <symbol id="giving-flake" viewBox="0 0 40 40">
          <g
            fill="none"
            stroke="currentColor"
            strokeWidth="2.4"
            strokeLinecap="round"
            transform="translate(20 20)"
          >
            <path d="M0 -17V17M-14.7 -8.5L14.7 8.5M-14.7 8.5L14.7 -8.5" />
            <path d="M-4 -13L0 -9L4 -13M-4 13L0 9L4 13" />
            <path
              d="M-4 -13L0 -9L4 -13M-4 13L0 9L4 13"
              transform="rotate(60)"
            />
            <path
              d="M-4 -13L0 -9L4 -13M-4 13L0 9L4 13"
              transform="rotate(120)"
            />
          </g>
        </symbol>
        <symbol id="giving-star" viewBox="0 0 40 40">
          <path
            d="M20 2 L25 14 L38 15 L28 24 L31 37 L20 30 L9 37 L12 24 L2 15 L15 14 Z"
            fill="currentColor"
          />
          <path
            d="M20 9 L22.5 15"
            stroke="#fff"
            strokeOpacity=".45"
            strokeWidth="2"
            strokeLinecap="round"
          />
        </symbol>
      </defs>
    </svg>
  );
}

export function SnowGarland({ className = "" }: { className?: string }) {
  return (
    <div
      aria-hidden
      className={`pointer-events-none overflow-hidden ${className}`}
    >
      <Symbols />
      <svg
        className="absolute left-0 top-0 w-full"
        style={{ height: STRING_HEIGHT }}
        viewBox={`0 0 1000 ${STRING_HEIGHT}`}
        preserveAspectRatio="none"
      >
        <polyline
          points={STRING_POINTS}
          fill="none"
          stroke={SNOW}
          strokeWidth="1.5"
          vectorEffect="non-scaling-stroke"
          strokeLinecap="round"
        />
      </svg>
      {PIECES.map((piece, index) => {
        const size = PIECE_SIZE * (piece.scale ?? 1);
        return (
          <span
            key={piece.x}
            // On a phone every other piece is left out so the garland does not clump.
            className={`giving-swing absolute flex flex-col items-center ${index % 2 ? "max-md:hidden" : ""}`}
            style={{
              left: `calc(${piece.x}% - ${size / 2}px)`,
              top: sag(piece.x),
              animationDelay: `${(-(piece.x % 9) * 0.45).toFixed(2)}s`,
            }}
          >
            <span
              className="block w-[1.5px]"
              style={{ height: piece.drop, background: SNOW }}
            />
            <svg width={size} height={size} style={{ color: piece.color }}>
              <use href={`#giving-${piece.kind}`} />
            </svg>
          </span>
        );
      })}
    </div>
  );
}
