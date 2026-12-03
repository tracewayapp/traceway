import type { Span } from '$lib/types/spans';
import { buildSpanTree, type SpanTree } from './span-tree';
import { preciseTimeMs } from './formatters';
import { spanDisplayName } from './span-display';
import { isErrorSpan } from './span-fields';

export type SpanType =
	| 'server'
	| 'http'
	| 'db'
	| 'cache'
	| 'queue'
	| 'internal'
	| 'agent'
	| 'llm'
	| 'tool'
	| 'embed'
	| 'guard';

export const SPAN_TYPE_LABEL: Record<SpanType, string> = {
	server: 'Request',
	http: 'HTTP call',
	db: 'Database',
	cache: 'Cache',
	queue: 'Queue',
	internal: 'App code',
	agent: 'Agent',
	llm: 'Model',
	tool: 'Tool',
	embed: 'Embeddings',
	guard: 'Guardrail'
};

const SPAN_TYPE_ORDER: SpanType[] = [
	'server',
	'agent',
	'llm',
	'tool',
	'embed',
	'guard',
	'http',
	'db',
	'cache',
	'queue',
	'internal'
];

export type SpanNode = {
	key: string;
	span: Span;
	depth: number;
	parent: SpanNode | null;
	children: SpanNode[];
	startMs: number;
	durMs: number;
	endMs: number;
	type: SpanType;
	error: boolean;
	label: string;
	// HTTP response status, when the span carries one.
	status: string;
	service: string;
	// -1 for a span that names no service: it takes no service's color.
	serviceIndex: number;
	// The first span of a service below a span of another one.
	serviceHop: boolean;
	selfMs: number;
	selfSegments: [number, number][];
	missingParent: boolean;
	descendants: number;
	errorBelow: boolean;
};

export type SpanTick = { ms: number; label: string };

export type SpanModel = {
	tree: SpanTree;
	nodes: SpanNode[];
	byKey: Map<string, SpanNode>;
	roots: SpanNode[];
	totalMs: number;
	major: SpanTick[];
	minor: number[];
	services: string[];
	byType: { type: SpanType; selfMs: number; count: number }[];
	byService: { service: string; index: number; selfMs: number; count: number }[];
	selfMs: number;
};

const STORE_NAME = /vector|sql|query|search_index/i;

// A whole trace arrives without attributes, so the name, the kind, the scope and the statement preview have to be
// enough to tell most types apart. Attributes, once a span has them, settle the rest.
export function spanType(span: Span): SpanType {
	const attrs = span.attributes ?? {};
	const name = span.name;
	const scope = (span.scopeName ?? '').toLowerCase();
	const operation = attrs['gen_ai.operation.name'];
	if (operation === 'invoke_agent' || /^invoke_agent\b/.test(name)) return 'agent';
	if (operation === 'execute_tool' || /^execute_tool\b/.test(name)) return 'tool';
	if (operation === 'embeddings' || /^embeddings?\b/.test(name)) return 'embed';
	if (operation === 'chat' || /^(chat|text_completion|generate_content)\b/.test(name)) return 'llm';
	if (
		attrs['guardrail.name'] ||
		attrs['openinference.span.kind'] === 'GUARDRAIL' ||
		/guardrail|^(input|output)_guard/i.test(name)
	) {
		return 'guard';
	}
	if (span.spanKind === 4 || span.spanKind === 5 || attrs['messaging.system']) return 'queue';
	const system = attrs['db.system.name'] ?? attrs['db.system'] ?? '';
	const statement = attrs['db.query.text'] || attrs['db.statement'] || span.dbStatement;
	if (system === 'redis' || system === 'memcached' || /redis|memcache/.test(scope)) return 'cache';
	if (system || statement || scope.includes('sql')) return 'db';
	if (span.spanKind === 2) return 'server';
	// A name alone says database only when nothing says HTTP: `POST /query` is a call, not a statement.
	const http =
		attrs['http.request.method'] ??
		attrs['http.method'] ??
		attrs['url.full'] ??
		attrs['http.response.status_code'] ??
		attrs['http.status_code'] ??
		span.httpStatus;
	if (!http && STORE_NAME.test(name)) return 'db';
	if (span.spanKind === 3) return 'http';
	return 'internal';
}

// The icon already says what kind of span it is, so the operation prefix of an AI span is left off its label.
function spanLabel(span: Span, type: SpanType): string {
	const name = spanDisplayName(span);
	if (type === 'agent') return name.replace(/^invoke_agent\s+/, '');
	if (type === 'tool') return name.replace(/^execute_tool\s+/, '');
	if (type === 'llm') return name.replace(/^(chat|text_completion|generate_content)\s+/, '');
	if (type === 'embed') return name.replace(/^embeddings?\s+/, '');
	return name;
}

export function formatSpanMs(ms: number): string {
	if (ms <= 0) return '0ms';
	if (ms < 1) return `${Math.round(ms * 1000)}µs`;
	if (ms < 1000) return `${Math.round(ms)}ms`;
	return `${(ms / 1000).toFixed(ms < 10_000 ? 2 : 1)}s`;
}

function tickLabel(ms: number, step: number): string {
	if (ms === 0) return '0';
	if (step >= 1000) return `${+(ms / 1000).toFixed(2)}s`;
	if (step >= 0.01) return ms >= 1000 ? `${+(ms / 1000).toFixed(2)}s` : `${+ms.toFixed(2)}ms`;
	return `${+(ms * 1000).toFixed(2)}µs`;
}

// About five labelled lines across the trace on a 1, 2 or 5 step, with unlabelled lines between them.
export function spanTicks(totalMs: number): { major: SpanTick[]; minor: number[] } {
	const raw = totalMs / 5;
	const power = Math.pow(10, Math.floor(Math.log10(raw)));
	const lead = raw / power;
	const digit = lead < 1.5 ? 1 : lead < 3.5 ? 2 : lead < 7.5 ? 5 : 10;
	const step = digit * power;
	const divisions = digit === 5 ? 5 : 2;
	const major: SpanTick[] = [];
	const minor: number[] = [];
	const limit = totalMs * (1 + 1e-9);
	for (let i = 0; i * step <= limit; i++) {
		const ms = +(i * step).toPrecision(12);
		major.push({ ms, label: tickLabel(ms, step) });
	}
	const part = step / divisions;
	for (let i = 1; i * part <= limit; i++) {
		if (i % divisions !== 0) minor.push(i * part);
	}
	return { major, minor };
}

// The width of one character of the 11px monospace labels on the chart, near enough to place them.
export const SPAN_LABEL_CHAR_PX = 6.7;

// A tick label is centred on its line, except at the two ends of the track, where it stays inside.
export function spanTickShift(ms: number, totalMs: number): number {
	return ms === 0 ? 0 : ms / totalMs > 0.94 ? -1 : -0.5;
}

// The tick labels that fit a track this wide: every one, every second one and so on, until none runs into the next.
// The last line keeps its label, at the cost of the one before it. Every line is still drawn.
export function fittingTicks(major: SpanTick[], totalMs: number, width: number): SpanTick[] {
	if (width <= 0) return major;
	const clear = (tick: SpanTick, next: SpanTick) => {
		const edge = (of: SpanTick, side: 0 | 1) =>
			(of.ms / totalMs) * width +
			(spanTickShift(of.ms, totalMs) + side) * of.label.length * SPAN_LABEL_CHAR_PX;
		return edge(tick, 1) + 4 <= edge(next, 0);
	};
	let stride = 1;
	const fits = () =>
		major.every((tick, i) => i % stride || !major[i + stride] || clear(tick, major[i + stride]));
	while (stride < major.length && !fits()) stride++;
	const kept = major.filter((_, i) => i % stride === 0);
	const last = major[major.length - 1];
	if (kept[kept.length - 1] !== last) {
		while (kept.length > 1 && !clear(kept[kept.length - 1], last)) kept.pop();
		kept.push(last);
	}
	return kept;
}

// What is left of a span once the time its children cover is taken out.
function selfTime(node: SpanNode): { ms: number; segments: [number, number][] } {
	if (!node.children.length) {
		return { ms: node.durMs, segments: node.durMs > 0 ? [[node.startMs, node.endMs]] : [] };
	}
	const covered = node.children
		.map((child): [number, number] => [
			Math.max(node.startMs, child.startMs),
			Math.min(node.endMs, child.endMs)
		])
		.filter(([from, to]) => to > from)
		.sort((a, b) => a[0] - b[0]);
	const segments: [number, number][] = [];
	let cursor = node.startMs;
	let ms = 0;
	for (const [from, to] of covered) {
		if (from > cursor) {
			segments.push([cursor, from]);
			ms += from - cursor;
		}
		cursor = Math.max(cursor, to);
	}
	if (cursor < node.endMs) {
		segments.push([cursor, node.endMs]);
		ms += node.endMs - cursor;
	}
	return { ms, segments };
}

export type SpanModelOptions = {
	rootSpanId?: string;
	acrossProjects?: boolean;
	// The entity the spans hang under (an endpoint, a task) is not among them, yet the timeline covers all of it.
	traceStartTime?: string;
	traceDuration?: number;
};

export function buildSpanModel(spans: Span[], options: SpanModelOptions = {}): SpanModel {
	const tree = buildSpanTree(spans, options.rootSpanId, !!options.acrossProjects);
	const services = [...new Set(spans.map((span) => span.serviceName ?? '').filter(Boolean))].sort(
		(a, b) => a.localeCompare(b)
	);
	const serviceIndex = new Map(services.map((service, index) => [service, index]));

	const startOf = new Map<string, number>();
	let origin = options.traceStartTime ? preciseTimeMs(options.traceStartTime) : Infinity;
	for (const [key, span] of tree.byId) {
		const start = preciseTimeMs(span.startTime);
		startOf.set(key, start);
		if (start < origin) origin = start;
	}
	if (!Number.isFinite(origin)) origin = 0;

	const nodes: SpanNode[] = [];
	const byKey = new Map<string, SpanNode>();
	const roots: SpanNode[] = [];
	// Without recursion: a trace can be thousands of spans deep.
	const pending: { key: string; parent: SpanNode | null }[] = [];
	for (let i = tree.roots.length - 1; i >= 0; i--)
		pending.push({ key: tree.roots[i], parent: null });
	while (pending.length) {
		const { key, parent } = pending.pop()!;
		const span = tree.byId.get(key)!;
		const startMs = startOf.get(key)! - origin;
		const durMs = span.duration / 1_000_000;
		const type = spanType(span);
		const service = span.serviceName ?? '';
		const attrs = span.attributes ?? {};
		const node: SpanNode = {
			key,
			span,
			depth: parent ? parent.depth + 1 : 0,
			parent,
			children: [],
			startMs,
			durMs,
			endMs: startMs + durMs,
			type,
			error: isErrorSpan(span),
			label: spanLabel(span, type),
			status:
				attrs['http.response.status_code'] ?? attrs['http.status_code'] ?? span.httpStatus ?? '',
			service,
			serviceIndex: serviceIndex.get(service) ?? -1,
			serviceHop: !!service && (!parent || parent.service !== service),
			selfMs: 0,
			selfSegments: [],
			missingParent: tree.missing.has(key),
			descendants: tree.descendants.get(key) ?? 0,
			errorBelow: tree.errorBelow.has(key)
		};
		nodes.push(node);
		byKey.set(key, node);
		if (parent) parent.children.push(node);
		else roots.push(node);
		const children = tree.childrenById.get(key) ?? [];
		for (let i = children.length - 1; i >= 0; i--) pending.push({ key: children[i], parent: node });
	}

	let totalMs = (options.traceDuration ?? 0) / 1_000_000;
	if (options.traceStartTime) totalMs += preciseTimeMs(options.traceStartTime) - origin;
	for (const node of nodes) if (node.endMs > totalMs) totalMs = node.endMs;
	totalMs = Math.max(totalMs, 1e-3);

	const typeTotals = new Map<SpanType, { selfMs: number; count: number }>();
	const serviceTotals = new Map<string, { selfMs: number; count: number }>();
	let selfMs = 0;
	for (const node of nodes) {
		const self = selfTime(node);
		node.selfMs = self.ms;
		node.selfSegments = self.segments;
		selfMs += self.ms;
		const type = typeTotals.get(node.type) ?? { selfMs: 0, count: 0 };
		type.selfMs += self.ms;
		type.count++;
		typeTotals.set(node.type, type);
		const service = serviceTotals.get(node.service) ?? { selfMs: 0, count: 0 };
		service.selfMs += self.ms;
		service.count++;
		serviceTotals.set(node.service, service);
	}

	return {
		tree,
		nodes,
		byKey,
		roots,
		totalMs,
		...spanTicks(totalMs),
		services,
		byType: SPAN_TYPE_ORDER.filter((type) => typeTotals.has(type)).map((type) => ({
			type,
			...typeTotals.get(type)!
		})),
		byService: services.map((service, index) => ({
			service,
			index,
			...(serviceTotals.get(service) ?? { selfMs: 0, count: 0 })
		})),
		selfMs
	};
}

export type SpanTreeLine = {
	node: SpanNode;
	// For every ancestor level, whether its connector line continues below this row.
	guides: boolean[];
	last: boolean;
	folded: boolean;
};

// Deeper levels stop indenting, or a deep trace would push every name out of its column.
export const MAX_SPAN_INDENT = 12;

export function spanTreeLines(model: SpanModel, collapsed: Set<string>): SpanTreeLine[] {
	const lines: SpanTreeLine[] = [];
	const pending: { node: SpanNode; guides: boolean[]; last: boolean }[] = [];
	for (let i = model.roots.length - 1; i >= 0; i--) {
		pending.push({ node: model.roots[i], guides: [], last: i === model.roots.length - 1 });
	}
	while (pending.length) {
		const { node, guides, last } = pending.pop()!;
		const folded = node.children.length > 0 && collapsed.has(node.key);
		lines.push({ node, guides, last, folded });
		if (folded) continue;
		const below =
			node.depth === 0 ? [] : guides.length >= MAX_SPAN_INDENT - 1 ? guides : [...guides, !last];
		for (let i = node.children.length - 1; i >= 0; i--) {
			pending.push({
				node: node.children[i],
				guides: below,
				last: i === node.children.length - 1
			});
		}
	}
	return lines;
}

// Flame layout: a span sits one lane below its parent, lower still when a sibling running at the same time is already
// there. Each lane keeps its spans sorted by start, so placing one is a binary search.
export function packSpanLanes(nodes: SpanNode[]): Map<string, number> {
	const lanes: { starts: number[]; ends: number[] }[] = [];
	const laneOf = new Map<string, number>();
	for (const node of nodes) {
		const from = node.startMs;
		const to = Math.max(node.endMs, from + 1e-6);
		let lane = node.parent ? (laneOf.get(node.parent.key) ?? -1) + 1 : 0;
		for (; ; lane++) {
			const taken = (lanes[lane] ??= { starts: [], ends: [] });
			let low = 0;
			let high = taken.starts.length;
			while (low < high) {
				const middle = (low + high) >> 1;
				if (taken.starts[middle] < from) low = middle + 1;
				else high = middle;
			}
			const clearBefore = low === 0 || taken.ends[low - 1] <= from;
			const clearAfter = low === taken.starts.length || taken.starts[low] >= to;
			if (clearBefore && clearAfter) {
				taken.starts.splice(low, 0, from);
				taken.ends.splice(low, 0, to);
				break;
			}
		}
		laneOf.set(node.key, lane);
	}
	return laneOf;
}

// What a flame draws of a trace too large to draw whole: its longest spans, with the marked ones. Lanes are packed for
// those and their ancestors, so a block still sits below its parent, and the cost follows what is on screen.
export function flameBlocks(
	model: SpanModel,
	marked: SpanNode[],
	limit: number
): { drawn: SpanNode[]; lanes: Map<string, number> } {
	if (model.nodes.length <= limit) return { drawn: model.nodes, lanes: packSpanLanes(model.nodes) };
	const shown = new Set([...model.nodes].sort((a, b) => b.durMs - a.durMs).slice(0, limit));
	for (const node of marked) shown.add(node);
	const placed = new Set(shown);
	for (const node of shown) {
		for (let parent = node.parent; parent && !placed.has(parent); parent = parent.parent) {
			placed.add(parent);
		}
	}
	return {
		drawn: model.nodes.filter((node) => shown.has(node)),
		lanes: packSpanLanes(model.nodes.filter((node) => placed.has(node)))
	};
}
