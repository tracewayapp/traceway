import { describe, expect, it } from 'vitest';
import type { Curve, ServiceMapEdge } from './service-map';
import {
	formatRate,
	packetGap,
	packetsAt,
	packetSpeed,
	packetTrack,
	rateUnit
} from './service-map-packets';

const edge = (more: Partial<ServiceMapEdge> = {}): ServiceMapEdge => ({
	from: 'a',
	to: 'b',
	calls: 1000,
	errors: 0,
	avgMs: 100,
	...more
});
const straight: Curve[] = [
	[
		{ x: 0, y: 10 },
		{ x: 200, y: 10 },
		{ x: 200, y: 10 },
		{ x: 400, y: 10 }
	]
];
const failedShareOver = (more: Partial<ServiceMapEdge>, single = false) => {
	const track = packetTrack(edge(more), straight, 1000, single);
	const seen = Array.from({ length: 400 }, (_, i) => packetsAt(track, i * 5)).flat();
	return seen.filter((packet) => packet.failed).length / seen.length;
};

describe('packets', () => {
	it('come closer together with more calls and faster with quicker answers', () => {
		expect(packetGap(10_000_000, 10_000_000)).toBe(packetGap(10, 10));
		expect(packetGap(10, 10_000)).toBeGreaterThan(packetGap(1000, 10_000));
		expect(packetGap(0, 10_000)).toBeLessThan(Infinity);
		expect(packetSpeed(5)).toBeGreaterThan(packetSpeed(500));
		expect(packetSpeed(0)).toBeLessThanOrEqual(packetSpeed(1));
		expect(packetSpeed(1e9)).toBeGreaterThan(0);
	});

	it('stay on the line and move towards what is called', () => {
		const track = packetTrack(edge(), straight, 1000);
		expect(track.length).toBeCloseTo(400);
		const now = packetsAt(track, 1000);
		const later = packetsAt(track, 1000.01);
		expect(now.length).toBeGreaterThan(5);
		for (const packet of now) {
			expect(packet.y).toBeCloseTo(10);
			expect(packet.x).toBeGreaterThanOrEqual(0);
			expect(packet.x).toBeLessThanOrEqual(400);
		}
		const middle = now.find((packet) => packet.x > 100 && packet.x < 300)!;
		const moved = later.map((packet) => packet.x - middle.x).filter((step) => step > 0);
		expect(Math.min(...moved)).toBeCloseTo(track.speed * 0.01, 1);
	});

	it('are red only where the map calls a connection failing, and then often enough to be seen', () => {
		expect(failedShareOver({ errors: 10 })).toBe(0);
		expect(failedShareOver({ errors: 20 })).toBeGreaterThan(0.1);
		expect(failedShareOver({ errors: 500 })).toBeGreaterThan(0.4);
		expect(failedShareOver({ errors: 1000 })).toBe(1);
		expect(failedShareOver({ errors: 1 }, true)).toBeGreaterThan(0.1);
	});
});

describe('rates', () => {
	it('use minutes once the busiest box gets a call a second', () => {
		expect(rateUnit(3600, 3600)).toBe('minute');
		expect(rateUnit(3599, 3600)).toBe('hour');
	});

	it('keep a small rate visible and shorten a large one', () => {
		expect(formatRate(0, 3600, 'minute')).toBe('0');
		expect(formatRate(1, 86400, 'hour')).toBe('<0.1');
		expect(formatRate(4, 86400, 'hour')).toBe('0.2');
		expect(formatRate(11531, 86400, 'hour')).toBe('480');
		expect(formatRate(12_345_678, 3600, 'minute')).toBe('205.8K');
	});
});
