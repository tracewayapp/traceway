export type ServiceMapNode = {
	id: string;
	kind: 'service' | 'database' | 'queue' | 'host';
	projectId?: string;
	name: string;
	system?: string;
	calls: number;
	errors: number;
	roots: number;
	p95Ms: number;
};

export type ServiceMapEdge = {
	from: string;
	to: string;
	calls: number;
	errors: number;
	avgMs: number;
	spanId?: string;
};

export type ServiceMap = {
	nodes: ServiceMapNode[];
	edges: ServiceMapEdge[];
	sampledShare: number;
	truncated: boolean;
};

// Lines meet a box in the middle of its top `body` pixels: all of a card, the square of a tile above its name.
export type PlacedNode = {
	id: string;
	x: number;
	y: number;
	width: number;
	height: number;
	body: number;
};
// Start, two control points, end.
export type Curve = readonly [Point, Point, Point, Point];
export type PlacedEdge = {
	key: string;
	from: string;
	to: string;
	curves: Curve[];
	path: string;
	label: Point;
};
export type ServiceMapLayout = {
	nodes: Map<string, PlacedNode>;
	edges: PlacedEdge[];
	width: number;
	height: number;
};

export type Point = { x: number; y: number };

export const NODE_WIDTH = 196;
export const SERVICE_HEIGHT = 80;
export const DEPENDENCY_HEIGHT = 52;
export const TILE_SIZE = 64;
export const TILE_NAME_WIDTH = 140;
const TILE_NAME_HEIGHT = 26;
const BEND_HEIGHT = 14;
const PADDING = 16;
const BACK_DEPTH = 32;
const PORT_GAP = 7;
const PORT_MARGIN = 7;
// At this share of failed calls a service or a connection is marked as failing, at the second one a tile turns red.
export const FAILING_SHARE = 0.015;
export const BADLY_FAILING_SHARE = 0.05;

export type ServiceMapStyle = 'cards' | 'tiles';
type Shape = {
	width: number;
	height: (kind: ServiceMapNode['kind']) => number;
	// What sticks out below and beside the part that lines connect to.
	below: number;
	beside: number;
	rowGap: number;
	columnGap: { min: number; labelled: number; max: number };
};
const SHAPES: Record<ServiceMapStyle, Shape> = {
	cards: {
		width: NODE_WIDTH,
		height: (kind) => (kind === 'service' ? SERVICE_HEIGHT : DEPENDENCY_HEIGHT),
		below: 0,
		beside: 0,
		rowGap: 16,
		columnGap: { min: 64, labelled: 92, max: 190 }
	},
	tiles: {
		width: TILE_SIZE,
		height: () => TILE_SIZE + TILE_NAME_HEIGHT,
		below: TILE_NAME_HEIGHT,
		beside: (TILE_NAME_WIDTH - TILE_SIZE) / 2,
		rowGap: 12,
		columnGap: { min: 112, labelled: 132, max: 260 }
	}
};
const ORDER_SWEEPS = 6;
const ALIGN_SWEEPS = 6;

export function edgeKey(edge: { from: string; to: string }): string {
	return `${edge.from}\n${edge.to}`;
}

export function failedShare(counts: { calls: number; errors: number }): number {
	return counts.calls > 0 ? counts.errors / counts.calls : 0;
}

// A tenth of a percent matters next to 0%, so a small share is never rounded away.
export function formatFailedShare(counts: { calls: number; errors: number }): string {
	const percent = failedShare(counts) * 100;
	if (percent > 0 && percent < 0.1) return '<0.1%';
	if (percent < 100 && percent > 99.9) return '>99.9%';
	return `${percent.toFixed(percent > 0 && percent < 10 ? 1 : 0)}%`;
}

// Services that call each other in a circle have no first one, so the connection that closes a circle is left out of
// the columns: it still gets drawn, pointing back.
function forwardEdges(nodes: ServiceMapNode[], edges: ServiceMapEdge[]): ServiceMapEdge[] {
	const outgoing = new Map<string, ServiceMapEdge[]>(nodes.map((node) => [node.id, []]));
	for (const edge of edges) outgoing.get(edge.from)?.push(edge);
	const called = new Set(edges.map((edge) => edge.to));
	const starts = [...nodes].sort(
		(a, b) =>
			Number(called.has(a.id)) - Number(called.has(b.id)) || b.roots - a.roots || b.calls - a.calls
	);
	const state = new Map<string, 'open' | 'done'>();
	const forward: ServiceMapEdge[] = [];
	for (const start of starts) {
		if (state.has(start.id)) continue;
		state.set(start.id, 'open');
		const stack = [{ id: start.id, next: 0 }];
		while (stack.length) {
			const top = stack[stack.length - 1];
			const edge = outgoing.get(top.id)![top.next++];
			if (!edge) {
				state.set(top.id, 'done');
				stack.pop();
				continue;
			}
			if (state.get(edge.to) === 'open') continue;
			forward.push(edge);
			if (!state.has(edge.to)) {
				state.set(edge.to, 'open');
				stack.push({ id: edge.to, next: 0 });
			}
		}
	}
	return forward;
}

function assignColumns(nodes: ServiceMapNode[], forward: ServiceMapEdge[]): Map<string, number> {
	const column = new Map(nodes.map((node) => [node.id, 0]));
	const waiting = new Map(nodes.map((node) => [node.id, 0]));
	for (const edge of forward) waiting.set(edge.to, waiting.get(edge.to)! + 1);
	const outgoing = new Map<string, string[]>(nodes.map((node) => [node.id, []]));
	for (const edge of forward) outgoing.get(edge.from)!.push(edge.to);
	const ready = nodes.filter((node) => waiting.get(node.id) === 0).map((node) => node.id);
	for (let i = 0; i < ready.length; i++) {
		for (const to of outgoing.get(ready[i])!) {
			column.set(to, Math.max(column.get(to)!, column.get(ready[i])! + 1));
			waiting.set(to, waiting.get(to)! - 1);
			if (waiting.get(to) === 0) ready.push(to);
		}
	}
	return column;
}

type Slot = {
	id: string;
	height: number;
	body: number;
	before: Slot[];
	after: Slot[];
	y: number;
};

const middle = (slot: Slot) => slot.y + slot.body / 2;
const mean = (values: number[]) => values.reduce((sum, value) => sum + value, 0) / values.length;

function orderColumns(columns: Slot[][]) {
	for (let sweep = 0; sweep < ORDER_SWEEPS; sweep++) {
		const rightwards = sweep % 2 === 0;
		const walk = rightwards ? columns.slice(1) : columns.slice(0, -1).reverse();
		for (const slots of walk) {
			const neighbours = rightwards
				? columns[columns.indexOf(slots) - 1]
				: columns[columns.indexOf(slots) + 1];
			const rank = new Map(neighbours.map((slot, index) => [slot, index]));
			const weight = new Map(
				slots.map((slot, index) => {
					const linked = rightwards ? slot.before : slot.after;
					return [slot, linked.length ? mean(linked.map((other) => rank.get(other)!)) : index];
				})
			);
			slots.sort((a, b) => weight.get(a)! - weight.get(b)!);
		}
	}
}

function stack(slots: Slot[], rowGap: number, wanted: (slot: Slot) => number) {
	const targets = slots.map((slot) => wanted(slot) - slot.body / 2);
	let bottom = -Infinity;
	slots.forEach((slot, index) => {
		slot.y = Math.max(targets[index], bottom);
		bottom = slot.y + slot.height + rowGap;
	});
	const drift = mean(slots.map((slot, index) => slot.y - targets[index]));
	for (const slot of slots) slot.y -= drift;
}

function curvesThrough(points: Point[]): Curve[] {
	return points.slice(1).map((to, index) => {
		const from = points[index];
		const reach = (to.x - from.x) / 2;
		return [from, { x: from.x + reach, y: from.y }, { x: to.x - reach, y: to.y }, to];
	});
}

function pathOf(curves: Curve[]): string {
	const [start] = curves[0];
	return `M${start.x} ${start.y}${curves.map(([, a, b, to]) => ` C${a.x} ${a.y} ${b.x} ${b.y} ${to.x} ${to.y}`).join('')}`;
}

type Route = { from: string; to: string; points: Point[] };

// Lines leave and reach a box side by side, in the order of the boxes at their other ends, so each can be followed.
function spreadEnds(routes: Route[], nodes: Map<string, PlacedNode>) {
	for (const side of ['from', 'to'] as const) {
		const other = side === 'from' ? 'to' : 'from';
		const byNode = new Map<string, Route[]>();
		for (const route of routes) {
			byNode.set(route[side], [...(byNode.get(route[side]) ?? []), route]);
		}
		for (const [id, group] of byNode) {
			const next = ({ points }: Route) => (side === 'from' ? points[1] : points[points.length - 2]);
			group.sort(
				(a, b) => next(a).y - next(b).y || nodes.get(a[other])!.y - nodes.get(b[other])!.y
			);
			const { body } = nodes.get(id)!;
			const gap = Math.min(PORT_GAP, (body - PORT_MARGIN * 2) / Math.max(1, group.length - 1));
			group.forEach((route, index) => {
				const end = side === 'from' ? 0 : route.points.length - 1;
				const point = route.points[end];
				route.points[end] = { x: point.x, y: point.y + (index - (group.length - 1) / 2) * gap };
			});
		}
	}
}

// Boxes in columns, callers to the left of what they call. The columns spread out to fill `available` and keep at
// least the shape's gap between them, so a long chain gets wider than the page instead of unreadable.
export function layoutServiceMap(
	map: Pick<ServiceMap, 'nodes' | 'edges'>,
	available: number,
	{ style = 'cards', labelled = false }: { style?: ServiceMapStyle; labelled?: boolean } = {}
): ServiceMapLayout {
	const shape = SHAPES[style];
	const minGap = labelled ? shape.columnGap.labelled : shape.columnGap.min;
	const side = PADDING + shape.beside;
	const known = new Set(map.nodes.map((node) => node.id));
	const edges = map.edges.filter(
		(edge) => edge.from !== edge.to && known.has(edge.from) && known.has(edge.to)
	);
	if (!map.nodes.length) return { nodes: new Map(), edges: [], width: 0, height: 0 };

	const forward = forwardEdges(map.nodes, edges);
	const column = assignColumns(map.nodes, forward);
	const columnCount = Math.max(...column.values()) + 1;
	const columns: Slot[][] = Array.from({ length: columnCount }, () => []);
	const slots = new Map<string, Slot>();
	for (const node of map.nodes) {
		const height = shape.height(node.kind);
		const body = height - shape.below;
		const slot: Slot = { id: node.id, height, body, before: [], after: [], y: 0 };
		slots.set(node.id, slot);
		columns[column.get(node.id)!].push(slot);
	}

	// A connection that skips a column gets a slot of its own in it, which keeps its line from crossing the boxes there.
	const bends = new Map<string, Slot[]>();
	const link = (a: Slot, b: Slot) => {
		a.after.push(b);
		b.before.push(a);
	};
	for (const edge of forward) {
		let previous = slots.get(edge.from)!;
		const passed: Slot[] = [];
		for (let i = column.get(edge.from)! + 1; i < column.get(edge.to)!; i++) {
			const bend: Slot = {
				id: '',
				height: BEND_HEIGHT,
				body: BEND_HEIGHT,
				before: [],
				after: [],
				y: 0
			};
			columns[i].push(bend);
			link(previous, bend);
			passed.push(bend);
			previous = bend;
		}
		link(previous, slots.get(edge.to)!);
		bends.set(edgeKey(edge), passed);
	}

	orderColumns(columns);
	for (const slotsOfColumn of columns) stack(slotsOfColumn, shape.rowGap, () => 0);
	for (let sweep = 0; sweep < ALIGN_SWEEPS; sweep++) {
		for (const slotsOfColumn of sweep % 2 ? [...columns].reverse() : columns) {
			stack(slotsOfColumn, shape.rowGap, (slot) => {
				const linked = [...slot.before, ...slot.after];
				return linked.length ? mean(linked.map(middle)) : middle(slot);
			});
		}
	}

	const every = columns.flat();
	const top = Math.min(...every.map((slot) => slot.y));
	const height = Math.max(...every.map((slot) => slot.y + slot.height)) - top + PADDING * 2;
	for (const slot of every) slot.y = Math.round(slot.y - top + PADDING);

	const room = available - side * 2 - columnCount * shape.width;
	const gap =
		columnCount > 1
			? Math.max(minGap, Math.min(shape.columnGap.max, Math.floor(room / (columnCount - 1))))
			: 0;
	const content = columnCount * shape.width + (columnCount - 1) * gap;
	const width = Math.max(available, content + side * 2);
	const left = Math.round((width - content) / 2);
	const columnX = (index: number) => left + index * (shape.width + gap);

	const nodes = new Map<string, PlacedNode>();
	for (const [id, slot] of slots) {
		const x = columnX(column.get(id)!);
		nodes.set(id, {
			id,
			x,
			y: slot.y,
			width: shape.width,
			height: slot.height,
			body: slot.body
		});
	}

	const routes = new Map<string, Route>();
	for (const edge of forward) {
		const from = nodes.get(edge.from)!;
		const to = nodes.get(edge.to)!;
		const points = [{ x: from.x + from.width, y: from.y + from.body / 2 }];
		bends.get(edgeKey(edge))!.forEach((bend, index) => {
			const x = columnX(column.get(edge.from)! + 1 + index);
			points.push({ x, y: middle(bend) }, { x: x + shape.width, y: middle(bend) });
		});
		points.push({ x: to.x, y: to.y + to.body / 2 });
		routes.set(edgeKey(edge), { from: edge.from, to: edge.to, points });
	}
	spreadEnds([...routes.values()], nodes);

	const placed = edges.map((edge): PlacedEdge => {
		const key = edgeKey(edge);
		const points = routes.get(key)?.points;
		let curves: Curve[];
		let label: Point;
		if (points) {
			curves = curvesThrough(points);
			label = { x: (points[0].x + points[1].x) / 2, y: (points[0].y + points[1].y) / 2 };
		} else {
			// Pointing back: out of the caller's bottom edge and up into the bottom of what it calls.
			const from = nodes.get(edge.from)!;
			const to = nodes.get(edge.to)!;
			const a = { x: from.x + from.width / 2, y: from.y + from.height };
			const b = { x: to.x + to.width / 2, y: to.y + to.height };
			const low = Math.min(Math.max(a.y, b.y) + BACK_DEPTH, height - 2);
			curves = [[a, { x: a.x, y: low }, { x: b.x, y: low }, b]];
			label = { x: (a.x + b.x) / 2, y: (a.y + b.y + low * 6) / 8 };
		}
		return { key, from: edge.from, to: edge.to, curves, path: pathOf(curves), label };
	});
	return { nodes, edges: placed, width, height };
}

// The keys of a chosen node or edge and of what it is connected with: its direct connections, or with `whole` every
// one that leads to it or that it leads to. Null when the map does not have it.
export function connectedTo(
	map: Pick<ServiceMap, 'nodes' | 'edges'>,
	key: string,
	whole = false
): Set<string> | null {
	const chosen = map.edges.find((edge) => edgeKey(edge) === key);
	if (!chosen && !map.nodes.some((node) => node.id === key)) return null;
	const keys = new Set([key]);
	if (chosen) keys.add(chosen.from).add(chosen.to);
	if (chosen && !whole) return keys;
	const walk = (start: string, from: 'from' | 'to', to: 'from' | 'to') => {
		const seen = new Set([start]);
		for (const id of seen) {
			for (const edge of map.edges) {
				if (edge[from] !== id) continue;
				keys.add(edgeKey(edge)).add(edge[to]);
				if (whole) seen.add(edge[to]);
			}
		}
	};
	walk(chosen?.from ?? key, 'to', 'from');
	walk(chosen?.to ?? key, 'from', 'to');
	return keys;
}
