import { describe, expect, it } from 'vitest';
import {
	connectedTo,
	DEPENDENCY_HEIGHT,
	edgeKey,
	formatFailedShare,
	layoutServiceMap,
	NODE_WIDTH,
	TILE_NAME_WIDTH,
	TILE_SIZE,
	type ServiceMapEdge,
	type ServiceMapNode
} from './service-map';

const node = (id: string, more: Partial<ServiceMapNode> = {}): ServiceMapNode => ({
	id,
	kind: 'service',
	name: id,
	calls: 1,
	errors: 0,
	roots: 0,
	p95Ms: 1,
	...more
});
const edge = (from: string, to: string): ServiceMapEdge => ({
	from,
	to,
	calls: 1,
	errors: 0,
	avgMs: 1
});

function overlaps(layout: ReturnType<typeof layoutServiceMap>): string[] {
	const boxes = [...layout.nodes.values()];
	return boxes.flatMap((a, i) =>
		boxes
			.slice(i + 1)
			.filter(
				(b) =>
					a.x < b.x + b.width && b.x < a.x + a.width && a.y < b.y + b.height && b.y < a.y + a.height
			)
			.map((b) => `${a.id}/${b.id}`)
	);
}

describe('layoutServiceMap', () => {
	it('puts every caller left of what it calls', () => {
		const layout = layoutServiceMap(
			{
				nodes: [
					node('db', { kind: 'database' }),
					node('api'),
					node('web', { roots: 5 }),
					node('jobs')
				],
				edges: [edge('web', 'api'), edge('api', 'db'), edge('api', 'jobs'), edge('jobs', 'db')]
			},
			1200
		);
		const x = (id: string) => layout.nodes.get(id)!.x;
		expect(x('web')).toBeLessThan(x('api'));
		expect(x('api')).toBeLessThan(x('jobs'));
		expect(x('jobs')).toBeLessThan(x('db'));
		expect(layout.nodes.get('db')!.height).toBe(DEPENDENCY_HEIGHT);
		expect(layout.edges).toHaveLength(4);
		expect(overlaps(layout)).toEqual([]);
	});

	it('draws services that call each other in a circle, starting where requests start', () => {
		const layout = layoutServiceMap(
			{
				nodes: [node('b'), node('a', { roots: 3 }), node('c')],
				edges: [edge('a', 'b'), edge('b', 'c'), edge('c', 'a')]
			},
			900
		);
		expect(layout.nodes.get('a')!.x).toBeLessThan(layout.nodes.get('b')!.x);
		expect(layout.edges).toHaveLength(3);
		expect(layout.edges.every((e) => !e.path.includes('NaN'))).toBe(true);
	});

	it('fills the page, and grows past it rather than squeeze a long chain', () => {
		const chain = Array.from({ length: 8 }, (_, i) => node(`s${i}`));
		const edges = chain.slice(1).map((n, i) => edge(`s${i}`, n.id));
		expect(
			layoutServiceMap({ nodes: chain.slice(0, 2), edges: edges.slice(0, 1) }, 1000).width
		).toBe(1000);
		const long = layoutServiceMap({ nodes: chain, edges }, 390, { labelled: true });
		expect(long.width).toBeGreaterThanOrEqual(8 * NODE_WIDTH + 7 * 92);
	});

	it('keeps many boxes apart and inside the drawing', () => {
		const services = Array.from({ length: 30 }, (_, i) => node(`s${i}`, { roots: i % 3 ? 0 : 1 }));
		const databases = Array.from({ length: 40 }, (_, i) => node(`d${i}`, { kind: 'database' }));
		const edges = [
			...services.slice(1).map((n, i) => edge(`s${Math.floor(i / 3)}`, n.id)),
			...databases.map((n, i) => edge(`s${i % 30}`, n.id)),
			edge('s0', 'd39')
		];
		const layout = layoutServiceMap({ nodes: [...services, ...databases], edges }, 1100);
		expect(overlaps(layout)).toEqual([]);
		for (const box of layout.nodes.values()) {
			expect(box.y).toBeGreaterThanOrEqual(0);
			expect(box.y + box.height).toBeLessThanOrEqual(layout.height);
			expect(box.x + box.width).toBeLessThanOrEqual(layout.width);
		}
	});

	it('leaves room for the names of tiles, and lines meet the square above the name', () => {
		const nodes = [node('web'), node('api'), ...['a', 'b', 'c'].map((id) => node(id))];
		const edges = [edge('web', 'api'), ...['a', 'b', 'c'].map((id) => edge('api', id))];
		const layout = layoutServiceMap({ nodes, edges }, 390, { style: 'tiles' });
		const beside = (TILE_NAME_WIDTH - TILE_SIZE) / 2;
		const named = [...layout.nodes.values()].map((box) => ({
			...box,
			x: box.x - beside,
			width: TILE_NAME_WIDTH
		}));
		expect(overlaps({ ...layout, nodes: new Map(named.map((box) => [box.id, box])) })).toEqual([]);
		expect(Math.min(...named.map((box) => box.x))).toBeGreaterThanOrEqual(0);
		expect(Math.max(...named.map((box) => box.x + box.width))).toBeLessThanOrEqual(layout.width);
		for (const { from, to, curves } of layout.edges) {
			for (const [id, point] of [
				[from, curves[0][0]],
				[to, curves[curves.length - 1][3]]
			] as const) {
				const box = layout.nodes.get(id)!;
				expect(point.y).toBeGreaterThan(box.y);
				expect(point.y).toBeLessThan(box.y + TILE_SIZE);
			}
		}
	});

	it('lets lines leave a box side by side, in the order of where they go', () => {
		const targets = Array.from({ length: 12 }, (_, i) => node(`t${i}`));
		const layout = layoutServiceMap(
			{ nodes: [node('api'), ...targets], edges: targets.map((n) => edge('api', n.id)) },
			900
		);
		const api = layout.nodes.get('api')!;
		const sorted = [...layout.edges].sort(
			(a, b) => layout.nodes.get(a.to)!.y - layout.nodes.get(b.to)!.y
		);
		const starts = sorted.map((e) => e.curves[0][0].y);
		expect(new Set(starts).size).toBe(12);
		expect(starts).toEqual([...starts].sort((a, b) => a - b));
		expect(starts[0]).toBeGreaterThan(api.y);
		expect(starts[11]).toBeLessThan(api.y + api.height);
	});

	it('leaves out connections to boxes it does not have, and takes an empty map', () => {
		expect(
			layoutServiceMap({ nodes: [node('a')], edges: [edge('a', 'gone'), edge('a', 'a')] }, 500)
				.edges
		).toEqual([]);
		expect(layoutServiceMap({ nodes: [], edges: [] }, 500).height).toBe(0);
	});
});

describe('formatFailedShare', () => {
	it('never rounds a failure away', () => {
		expect(formatFailedShare({ calls: 0, errors: 0 })).toBe('0%');
		expect(formatFailedShare({ calls: 100000, errors: 1 })).toBe('<0.1%');
		expect(formatFailedShare({ calls: 1000, errors: 15 })).toBe('1.5%');
		expect(formatFailedShare({ calls: 4, errors: 1 })).toBe('25%');
		expect(formatFailedShare({ calls: 100000, errors: 99999 })).toBe('>99.9%');
		expect(formatFailedShare({ calls: 3, errors: 3 })).toBe('100%');
	});
});

describe('connectedTo', () => {
	const map = {
		nodes: ['web', 'api', 'orders', 'pg', 'cards'].map((id) => node(id)),
		edges: [edge('web', 'api'), edge('api', 'orders'), edge('orders', 'pg'), edge('api', 'cards')]
	};
	const nodesOf = (key: string, whole?: boolean) =>
		[...(connectedTo(map, key, whole) ?? [])].filter((id) => map.nodes.some((n) => n.id === id));

	it('is the neighbours of a node and the ends of a connection', () => {
		expect(nodesOf('orders').sort()).toEqual(['api', 'orders', 'pg']);
		expect(nodesOf(edgeKey(map.edges[1])).sort()).toEqual(['api', 'orders']);
	});

	it('is the whole way of a request through it, without the calls beside it', () => {
		expect(nodesOf('orders', true).sort()).toEqual(['api', 'orders', 'pg', 'web']);
		expect(nodesOf(edgeKey(map.edges[3]), true).sort()).toEqual(['api', 'cards', 'web']);
	});

	it('ends on a loop and knows what the map does not have', () => {
		const loop = { nodes: [node('a'), node('b')], edges: [edge('a', 'b'), edge('b', 'a')] };
		expect(connectedTo(loop, 'a', true)?.size).toBe(4);
		expect(connectedTo(map, 'gone')).toBeNull();
	});
});
