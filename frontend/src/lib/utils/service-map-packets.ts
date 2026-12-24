import {
	edgeKey,
	FAILING_SHARE,
	failedShare,
	type Curve,
	type Point,
	type ServiceMapEdge
} from './service-map';

// Dots moving along the connections. Closer together means more calls, faster means quicker answers. They show the
// pace of a connection next to the others on the map, not one dot per call.

const SAMPLES_PER_CURVE = 32;
const CLOSEST_GAP = 26;
const CLOSEST_GAP_SINGLE = 60;
const WIDEST_GAP = 320;
const SLOWEST = 20;
const FASTEST = 105;
// Failing connections have calls that fail seldom enough to never be seen, so at least this many dots are red.
const LEAST_FAILED_DOTS = 1 / 6;

export type PacketTrack = {
	key: string;
	points: Point[];
	// How far along the line each point is.
	distances: number[];
	length: number;
	gap: number;
	speed: number;
	failedDots: number;
	seed: number;
};
export type Packet = { x: number; y: number; failed: boolean; opacity: number };

function random(seed: number): number {
	const x = Math.sin(seed * 127.1) * 43758.5453;
	return x - Math.floor(x);
}

// Both are on a log scale: the quietest and the busiest connection can be a factor of a million apart.
export function packetGap(calls: number, busiest: number, single = false): number {
	const share = Math.log1p(calls) / Math.log1p(Math.max(1, busiest));
	return Math.min(WIDEST_GAP, (single ? CLOSEST_GAP_SINGLE : CLOSEST_GAP) / share ** 1.6);
}

export function packetSpeed(avgMs: number): number {
	return Math.max(SLOWEST, Math.min(FASTEST, 130 - 28 * Math.log10(Math.max(1, avgMs))));
}

export function packetTrack(
	edge: ServiceMapEdge,
	curves: readonly Curve[],
	busiest: number,
	single = false
): PacketTrack {
	const points: Point[] = [curves[0][0]];
	const distances = [0];
	for (const [from, a, b, to] of curves) {
		for (let i = 1; i <= SAMPLES_PER_CURVE; i++) {
			const t = i / SAMPLES_PER_CURVE;
			const u = 1 - t;
			const along = (axis: 'x' | 'y') =>
				u ** 3 * from[axis] + 3 * u * u * t * a[axis] + 3 * u * t * t * b[axis] + t ** 3 * to[axis];
			const point = { x: along('x'), y: along('y') };
			const last = points[points.length - 1];
			distances.push(
				distances[distances.length - 1] + Math.hypot(point.x - last.x, point.y - last.y)
			);
			points.push(point);
		}
	}
	const share = failedShare(edge);
	const failing = single ? edge.errors > 0 : share >= FAILING_SHARE;
	const key = edgeKey(edge);
	return {
		key,
		points,
		distances,
		length: distances[distances.length - 1],
		gap: packetGap(edge.calls, busiest, single),
		speed: packetSpeed(edge.avgMs),
		failedDots: failing ? Math.max(LEAST_FAILED_DOTS, share) : 0,
		seed: [...key].reduce((sum, letter) => (sum * 31 + letter.charCodeAt(0)) % 9973, 7)
	};
}

function pointAt(track: PacketTrack, distance: number): Point {
	const { points, distances } = track;
	let low = 0;
	let high = distances.length - 1;
	while (high - low > 1) {
		const mid = (low + high) >> 1;
		if (distances[mid] <= distance) low = mid;
		else high = mid;
	}
	const step = distances[high] - distances[low];
	const part = step > 0 ? (distance - distances[low]) / step : 0;
	return {
		x: points[low].x + (points[high].x - points[low].x) * part,
		y: points[low].y + (points[high].y - points[low].y) * part
	};
}

// Where the dots of a connection are, a pure function of the time, so a map drawn anew carries on where it was.
export function packetsAt(track: PacketTrack, seconds: number): Packet[] {
	const { gap, length, seed } = track;
	const head = seconds * track.speed + seed;
	const packets: Packet[] = [];
	for (let k = Math.ceil((head - length) / gap) - 1; k <= head / gap + 1; k++) {
		// Uneven distances, so it looks like traffic and not like a conveyor belt.
		const distance = head - k * gap + (random(k + seed) - 0.5) * gap * 0.45;
		if (distance <= 0 || distance >= length) continue;
		packets.push({
			...pointAt(track, distance),
			failed: random(k * 3.7 + seed) < track.failedDots,
			opacity: Math.min(1, distance / 10, (length - distance) / 10)
		});
	}
	return packets;
}

const RATE_UNITS = [
	{ unit: 'minute', seconds: 60 },
	{ unit: 'hour', seconds: 3600 }
] as const;
export type RateUnit = (typeof RATE_UNITS)[number]['unit'];

// One unit for the whole map, so its numbers can be compared. Per minute only on a busy map: on a quiet one most boxes
// would say next to nothing.
export function rateUnit(busiestCalls: number, rangeSeconds: number): RateUnit {
	return busiestCalls >= rangeSeconds ? 'minute' : 'hour';
}

export function formatRate(calls: number, rangeSeconds: number, unit: RateUnit): string {
	const { seconds } = RATE_UNITS.find((candidate) => candidate.unit === unit)!;
	const rate = (calls * seconds) / Math.max(1, rangeSeconds);
	if (rate > 0 && rate < 0.1) return '<0.1';
	return rate.toLocaleString(undefined, {
		notation: 'compact',
		maximumFractionDigits: rate < 10 || rate >= 1000 ? 1 : 0
	});
}
