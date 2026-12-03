import { describe, expect, it } from 'vitest';
import type { Span } from '$lib/types/spans';
import {
	buildSpanModel,
	fittingTicks,
	flameBlocks,
	formatSpanMs,
	packSpanLanes,
	spanTicks,
	spanTreeLines,
	spanType,
	MAX_SPAN_INDENT
} from './span-model';

const T0 = Date.parse('2026-09-17T00:00:00Z');

function span(id: string, overrides: Partial<Span> & { at?: number; ms?: number } = {}): Span {
	const { at = 0, ms = 10, ...rest } = overrides;
	return {
		spanId: id,
		traceId: 'trace',
		projectId: 'project',
		name: `span ${id}`,
		startTime: new Date(T0 + at).toISOString(),
		recordedAt: '',
		duration: ms * 1_000_000,
		...rest
	};
}

describe('spanType', () => {
	it('tells the types apart from attributes', () => {
		const typed = (attributes: Record<string, string>, rest: Partial<Span> = {}) =>
			spanType(span('01', { attributes, ...rest }));
		expect(typed({ 'gen_ai.operation.name': 'invoke_agent' })).toBe('agent');
		expect(typed({ 'gen_ai.operation.name': 'execute_tool' })).toBe('tool');
		expect(typed({ 'gen_ai.operation.name': 'embeddings' })).toBe('embed');
		expect(typed({ 'gen_ai.operation.name': 'chat' })).toBe('llm');
		expect(typed({ 'guardrail.name': 'pii' })).toBe('guard');
		expect(typed({ 'messaging.system': 'kafka' })).toBe('queue');
		expect(typed({ 'db.system.name': 'redis' }, { spanKind: 3 })).toBe('cache');
		expect(typed({ 'db.system': 'postgresql' }, { spanKind: 3 })).toBe('db');
		expect(typed({ 'db.query.text': 'SELECT 1' })).toBe('db');
	});

	it('still tells them apart when a whole trace arrives without attributes', () => {
		expect(spanType(span('01', { name: 'invoke_agent Support' }))).toBe('agent');
		expect(spanType(span('01', { name: 'execute_tool lookup_order' }))).toBe('tool');
		expect(spanType(span('01', { name: 'chat gpt-5' }))).toBe('llm');
		expect(spanType(span('01', { name: 'embeddings text-embedding-3' }))).toBe('embed');
		expect(spanType(span('01', { name: 'input_guard' }))).toBe('guard');
		expect(spanType(span('01', { name: 'orders publish', spanKind: 4 }))).toBe('queue');
		expect(spanType(span('01', { name: 'orders process', spanKind: 5 }))).toBe('queue');
		expect(spanType(span('01', { name: 'SELECT orders', dbStatement: 'SELECT 1' }))).toBe('db');
		expect(
			spanType(span('01', { name: 'GET', spanKind: 3, scopeName: 'github.com/redis/go-redis' }))
		).toBe('cache');
		expect(spanType(span('01', { name: 'GET /orders', spanKind: 2 }))).toBe('server');
		expect(spanType(span('01', { name: 'GET', spanKind: 3 }))).toBe('http');
		expect(spanType(span('01', { name: 'AuthGuard.canActivate', spanKind: 1 }))).toBe('internal');
		expect(spanType(span('01'))).toBe('internal');
	});

	it('takes a name for a database only when nothing says HTTP', () => {
		expect(spanType(span('01', { name: 'vector_search', spanKind: 1 }))).toBe('db');
		expect(spanType(span('01', { name: 'POST /query', spanKind: 2 }))).toBe('server');
		expect(spanType(span('01', { name: 'POST /query', spanKind: 3, httpStatus: '200' }))).toBe(
			'http'
		);
		expect(
			spanType(
				span('01', { name: 'search_index', spanKind: 3, attributes: { 'http.method': 'GET' } })
			)
		).toBe('http');
		expect(
			spanType(
				span('01', {
					name: 'POST /query',
					spanKind: 3,
					attributes: { 'http.response.status_code': '200' }
				})
			)
		).toBe('http');
	});
});

describe('buildSpanModel', () => {
	it('lays spans out in tree order with offsets from the earliest start', () => {
		const model = buildSpanModel([
			span('02', { parentSpanId: '01', at: 20, ms: 30 }),
			span('01', { at: 10, ms: 100 }),
			span('03', { parentSpanId: '01', at: 60, ms: 20 })
		]);
		expect(model.nodes.map((node) => node.span.spanId)).toEqual(['01', '02', '03']);
		expect(model.nodes.map((node) => node.depth)).toEqual([0, 1, 1]);
		expect(model.nodes.map((node) => node.startMs)).toEqual([0, 10, 50]);
		expect(model.totalMs).toBe(100);
		expect(model.roots).toHaveLength(1);
		expect(model.nodes[1].parent).toBe(model.nodes[0]);
		expect(model.byKey.get(model.nodes[2].key)).toBe(model.nodes[2]);
	});

	it('covers the whole endpoint or task the spans hang under, which is not among them', () => {
		const model = buildSpanModel([span('02', { parentSpanId: '01', at: 40, ms: 20 })], {
			rootSpanId: '01',
			traceStartTime: new Date(T0).toISOString(),
			traceDuration: 200 * 1_000_000
		});
		expect(model.nodes[0].startMs).toBe(40);
		expect(model.nodes[0].missingParent).toBe(false);
		expect(model.totalMs).toBe(200);
	});

	it('stretches the timeline to a span that outlives the stated duration', () => {
		const model = buildSpanModel([span('01', { at: 0, ms: 300 })], {
			traceStartTime: new Date(T0).toISOString(),
			traceDuration: 100 * 1_000_000
		});
		expect(model.totalMs).toBe(300);
	});

	it('takes the time children cover out of the self time, counting overlaps once', () => {
		const model = buildSpanModel([
			span('01', { at: 0, ms: 100 }),
			span('02', { parentSpanId: '01', at: 10, ms: 30 }),
			span('03', { parentSpanId: '01', at: 30, ms: 30 }),
			span('04', { parentSpanId: '01', at: 90, ms: 50 })
		]);
		const root = model.nodes[0];
		expect(root.selfSegments).toEqual([
			[0, 10],
			[60, 90]
		]);
		expect(root.selfMs).toBe(40);
		expect(model.nodes[1].selfMs).toBe(30);
		expect(model.selfMs).toBe(40 + 30 + 30 + 50);
	});

	it('totals self time and counts by type and by service', () => {
		const model = buildSpanModel([
			span('01', { at: 0, ms: 100, spanKind: 2, serviceName: 'web' }),
			span('02', {
				parentSpanId: '01',
				at: 0,
				ms: 40,
				dbStatement: 'SELECT 1',
				serviceName: 'web'
			}),
			span('03', { parentSpanId: '01', at: 40, ms: 20, spanKind: 3, serviceName: 'web' }),
			span('04', { parentSpanId: '03', at: 45, ms: 10, spanKind: 2, serviceName: 'api' })
		]);
		expect(model.byType).toEqual([
			{ type: 'server', selfMs: 50, count: 2 },
			{ type: 'http', selfMs: 10, count: 1 },
			{ type: 'db', selfMs: 40, count: 1 }
		]);
		expect(model.services).toEqual(['api', 'web']);
		expect(model.byService).toEqual([
			{ service: 'api', index: 0, selfMs: 10, count: 1 },
			{ service: 'web', index: 1, selfMs: 90, count: 3 }
		]);
		expect(model.nodes.map((node) => node.serviceHop)).toEqual([true, false, false, true]);
	});

	it('gives a span without a service name no service of its own', () => {
		const model = buildSpanModel([
			span('01', { at: 0, ms: 100, serviceName: 'web' }),
			span('02', { parentSpanId: '01', at: 10, ms: 20, serviceName: 'api' }),
			span('03', { parentSpanId: '01', at: 40, ms: 20 })
		]);
		expect(model.services).toEqual(['api', 'web']);
		expect(model.nodes.map((node) => node.serviceIndex)).toEqual([1, 0, -1]);
		expect(model.nodes[2].serviceHop).toBe(false);
	});

	it('reads the response status, flags errors and shortens AI span names', () => {
		const model = buildSpanModel([
			span('01', {
				name: 'GET /orders',
				spanKind: 2,
				statusCode: 2,
				attributes: { 'http.response.status_code': '503' }
			}),
			span('02', { parentSpanId: '01', name: 'execute_tool lookup_order' }),
			span('03', { parentSpanId: '99' })
		]);
		expect(model.nodes[0]).toMatchObject({ status: '503', error: true, label: 'GET /orders' });
		expect(model.nodes[1]).toMatchObject({ type: 'tool', label: 'lookup_order', error: false });
		expect(model.nodes[2].missingParent).toBe(true);
		expect(model.nodes[0].errorBelow).toBe(false);
	});

	it('takes the status a whole trace sends in place of the attributes', () => {
		const model = buildSpanModel([span('01', { name: 'GET /orders', httpStatus: '404' })]);
		expect(model.nodes[0].status).toBe('404');
	});

	it('builds a trace thousands of spans deep without recursion', () => {
		const chain = Array.from({ length: 6000 }, (_, i) =>
			span(String(i).padStart(4, '0'), {
				parentSpanId: i ? String(i - 1).padStart(4, '0') : undefined,
				at: 0,
				ms: 6000 - i
			})
		);
		const model = buildSpanModel(chain);
		expect(model.nodes).toHaveLength(6000);
		expect(model.nodes[5999].depth).toBe(5999);
		const lines = spanTreeLines(model, new Set());
		expect(lines).toHaveLength(6000);
		expect(lines[5999].guides.length).toBeLessThan(MAX_SPAN_INDENT);
		expect(packSpanLanes(model.nodes).get(model.nodes[5999].key)).toBe(5999);
	});

	it('survives an empty trace', () => {
		const model = buildSpanModel([]);
		expect(model.nodes).toEqual([]);
		expect(model.totalMs).toBeGreaterThan(0);
		expect(spanTreeLines(model, new Set())).toEqual([]);
	});
});

describe('spanTreeLines', () => {
	const spans = [
		span('01', { at: 0, ms: 100 }),
		span('02', { parentSpanId: '01', at: 0, ms: 50 }),
		span('03', { parentSpanId: '02', at: 0, ms: 10 }),
		span('04', { parentSpanId: '02', at: 20, ms: 10 }),
		span('05', { parentSpanId: '01', at: 60, ms: 10 })
	];

	it('says, per ancestor level, whether its connector continues below the row', () => {
		const model = buildSpanModel(spans);
		const lines = spanTreeLines(model, new Set());
		expect(lines.map((line) => [line.node.span.spanId, line.guides, line.last])).toEqual([
			['01', [], true],
			['02', [], false],
			['03', [true], false],
			['04', [true], true],
			['05', [], true]
		]);
	});

	it('leaves out everything below a folded span', () => {
		const model = buildSpanModel(spans);
		const lines = spanTreeLines(model, new Set([model.nodes[1].key]));
		expect(lines.map((line) => [line.node.span.spanId, line.folded])).toEqual([
			['01', false],
			['02', true],
			['05', false]
		]);
	});
});

describe('packSpanLanes', () => {
	it('puts a child below its parent and a span that overlaps a sibling lower still', () => {
		const model = buildSpanModel([
			span('01', { at: 0, ms: 100 }),
			span('02', { parentSpanId: '01', at: 0, ms: 60 }),
			span('03', { parentSpanId: '01', at: 30, ms: 60 }),
			span('04', { parentSpanId: '01', at: 60, ms: 20 }),
			span('05', { parentSpanId: '02', at: 5, ms: 10 })
		]);
		const lanes = packSpanLanes(model.nodes);
		const lane = (id: string) =>
			lanes.get(model.nodes.find((node) => node.span.spanId === id)!.key);
		expect(lane('01')).toBe(0);
		expect(lane('02')).toBe(1);
		expect(lane('05')).toBe(2);
		expect(lane('03')).toBe(2);
		expect(lane('04')).toBe(1);
	});
});

describe('flameBlocks', () => {
	const model = buildSpanModel([
		span('01', { ms: 100 }),
		span('02', { parentSpanId: '01', at: 0, ms: 50 }),
		span('03', { parentSpanId: '01', at: 50, ms: 1 }),
		span('04', { parentSpanId: '03', at: 50, ms: 0.5 }),
		span('05', { parentSpanId: '01', at: 60, ms: 40 })
	]);
	const ids = (nodes: { span: Span }[]) => nodes.map((node) => node.span.spanId);

	it('draws everything while the trace is within the limit', () => {
		expect(ids(flameBlocks(model, [], 5).drawn)).toEqual(['01', '02', '03', '04', '05']);
	});

	it('draws the longest spans and the marked one, which stays below its undrawn parent', () => {
		const sliver = model.nodes.find((node) => node.span.spanId === '04')!;
		const { drawn, lanes } = flameBlocks(model, [sliver], 3);
		expect(ids(drawn)).toEqual(['01', '02', '04', '05']);
		expect(lanes.get(sliver.key)).toBe(2);
		expect(ids(flameBlocks(model, [], 3).drawn)).toEqual(['01', '02', '05']);
	});
});

describe('spanTicks', () => {
	it('labels about five lines on a 1, 2 or 5 step', () => {
		expect(spanTicks(1000).major.map((tick) => tick.label)).toEqual([
			'0',
			'200ms',
			'400ms',
			'600ms',
			'800ms',
			'1s'
		]);
		expect(spanTicks(9500).major.map((tick) => tick.label)).toEqual(['0', '2s', '4s', '6s', '8s']);
		expect(spanTicks(42).major.map((tick) => tick.label)).toEqual([
			'0',
			'10ms',
			'20ms',
			'30ms',
			'40ms'
		]);
		expect(spanTicks(0.02).major.map((tick) => tick.label)).toEqual([
			'0',
			'5µs',
			'10µs',
			'15µs',
			'20µs'
		]);
	});

	it('puts unlabelled lines between the labelled ones', () => {
		expect(spanTicks(1000).minor).toEqual([100, 300, 500, 700, 900]);
		expect(spanTicks(2600).minor).toEqual(
			Array.from({ length: 26 }, (_, i) => (i + 1) * 100).filter((ms) => ms % 500 !== 0)
		);
	});
});

describe('fittingTicks', () => {
	const labels = (width: number) =>
		fittingTicks(spanTicks(600).major, 600, width).map((tick) => tick.label);

	it('keeps every label on a wide track and before the track is measured', () => {
		const all = ['0', '100ms', '200ms', '300ms', '400ms', '500ms', '600ms'];
		expect(labels(900)).toEqual(all);
		expect(labels(0)).toEqual(all);
	});

	it('thins evenly once two labels would run into each other, as on a phone', () => {
		expect(labels(270)).toEqual(['0', '200ms', '400ms', '600ms']);
		expect(labels(120)).toEqual(['0', '300ms', '600ms']);
	});

	it('names the last line even when the stride misses it', () => {
		const major = spanTicks(500).major;
		expect(fittingTicks(major, 500, 180).map((tick) => tick.label)).toEqual([
			'0',
			'200ms',
			'500ms'
		]);
	});
});

describe('formatSpanMs', () => {
	it('picks the unit from the size', () => {
		expect(formatSpanMs(0.25)).toBe('250µs');
		expect(formatSpanMs(42.4)).toBe('42ms');
		expect(formatSpanMs(1250)).toBe('1.25s');
		expect(formatSpanMs(12_500)).toBe('12.5s');
	});
});
