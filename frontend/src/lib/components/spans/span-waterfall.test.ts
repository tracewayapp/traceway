import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, waitFor, within } from '@testing-library/svelte';
vi.mock('$lib/state/timezone.svelte', () => ({ getTimezone: () => 'UTC' }));
const api = vi.hoisted(() => ({ get: vi.fn(), put: vi.fn() }));
vi.mock('$lib/api', () => ({ api }));
import SpanWaterfall from './span-waterfall.svelte';
import { SPAN_VIEWER_DEFAULTS, spanViewerConfig } from '$lib/state/span-viewer.svelte';
import type { Span } from '$lib/types/spans';

beforeEach(() => {
	vi.stubGlobal(
		'ResizeObserver',
		class {
			observe() {}
			unobserve() {}
			disconnect() {}
		}
	);
	api.get.mockReset();
	api.put.mockReset().mockResolvedValue({});
});
afterEach(() => {
	cleanup();
	vi.unstubAllGlobals();
	Object.assign(spanViewerConfig, SPAN_VIEWER_DEFAULTS);
});

const T0 = Date.parse('2026-09-17T00:00:00Z');

function makeSpan(id: string, overrides: Partial<Span> & { at?: number; ms?: number } = {}): Span {
	const { at = 0, ms = 1, ...rest } = overrides;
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

const window5ms = { traceStartTime: '2026-09-17T00:00:00Z', traceDuration: 5_000_000 };

it('collapses descendants and keeps siblings visible, then restores the subtree', async () => {
	const { getAllByRole, getByRole, queryByText, getByText } = render(SpanWaterfall, {
		spans: [
			makeSpan('01'),
			makeSpan('02', { parentSpanId: '01' }),
			makeSpan('03', { parentSpanId: '02' }),
			makeSpan('04')
		],
		...window5ms
	});
	expect(getAllByRole('button', { name: 'Collapse children' })).toHaveLength(2);
	await fireEvent.click(getAllByRole('button', { name: 'Collapse children' })[0]);
	expect(queryByText('span 02')).toBeNull();
	expect(queryByText('span 03')).toBeNull();
	expect(getByText('span 04')).toBeTruthy();
	const expand = getByRole('button', { name: 'Expand children' });
	expect(expand.getAttribute('aria-expanded')).toBe('false');
	await fireEvent.click(expand);
	expect(getByText('span 02')).toBeTruthy();
	expect(getByText('span 03')).toBeTruthy();
	expect(getAllByRole('button', { name: 'Collapse children' })).toHaveLength(2);
});

it('marks errors, missing parents, the selected span, and bands the services once there are several', async () => {
	const { getAllByLabelText, getAllByText, getByLabelText, container } = render(SpanWaterfall, {
		spans: [
			makeSpan('01', { serviceName: 'web', statusCode: 2 }),
			makeSpan('02', { serviceName: 'api', parentSpanId: '99' })
		],
		...window5ms,
		selectedSpanId: '02'
	});
	expect(getAllByText('Error:')).toHaveLength(1);
	expect(getAllByLabelText('Parent span is unavailable')).toHaveLength(1);
	expect(getAllByText('web').length).toBeGreaterThan(0);
	expect(getAllByText('api').length).toBeGreaterThan(0);
	const selected = container.querySelectorAll('[aria-current="true"]');
	expect(selected).toHaveLength(1);
	expect(selected[0].textContent).toContain('span 02');
	// The span a link points at opens with its details.
	await waitFor(() =>
		expect(getByLabelText('Span details').textContent).toContain('Parent span is unavailable.')
	);
});

it('leaves the service name out when the whole trace is one service', () => {
	const { queryByText } = render(SpanWaterfall, {
		spans: [makeSpan('01', { name: 'only span', serviceName: 'web' })],
		...window5ms
	});
	expect(queryByText('web')).toBeNull();
});

it('pages a very large trace and links to the whole trace', async () => {
	const spans: Span[] = Array.from({ length: 620 }, (_, i) =>
		makeSpan(i.toString(16).padStart(16, '0'), { traceId: 'abc', name: `span ${i}` })
	);
	const { getByRole, queryByText, getByText } = render(SpanWaterfall, { spans, ...window5ms });
	expect(queryByText('span 619')).toBeNull();
	await fireEvent.click(getByRole('button', { name: /Show 120 more/ }));
	expect(getByText('span 619')).toBeTruthy();
	expect(getByRole('link', { name: 'Open the whole trace' }).getAttribute('href')).toContain(
		'/spans/abc?at='
	);
}, 30_000);

it('links the whole trace by the trace id and start time of the page it sits on', () => {
	const { getByRole } = render(SpanWaterfall, {
		spans: [makeSpan('02', { parentSpanId: '01', traceId: 'abc', name: 'child', at: 250 })],
		traceId: 'abc',
		rootSpanId: '01',
		...window5ms
	});
	expect(getByRole('link', { name: 'Open the whole trace' }).getAttribute('href')).toBe(
		'/spans/abc?at=2026-09-17T00%3A00%3A00Z'
	);
});

it('has no whole-trace link inside the trace view itself', async () => {
	const { queryByRole, getByText, getByLabelText } = render(SpanWaterfall, {
		spans: [makeSpan('01', { traceId: 'abc', name: 'only span' })],
		...window5ms,
		linkTraces: false
	});
	expect(queryByRole('link', { name: 'Open the whole trace' })).toBeNull();
	await fireEvent.click(getByText('only span'));
	expect(within(getByLabelText('Span details')).queryByRole('link')).toBeNull();
});

function wideTrace(): Span[] {
	const id = (n: number) => n.toString(16).padStart(16, '0');
	const make = (n: number, parent?: number, statusCode?: number): Span =>
		makeSpan(id(n), {
			traceId: 'abc',
			name: `span ${n}`,
			parentSpanId: parent === undefined ? undefined : id(parent),
			statusCode
		});
	return [
		make(1),
		make(2, 1),
		make(3, 1),
		...Array.from({ length: 600 }, (_, i) => make(i + 100, 2, i === 7 ? 2 : 0))
	];
}

it('opens a large trace with its widest node folded into a pill that flags the error inside', async () => {
	const { getByRole, getByText, queryByText, getAllByLabelText } = render(SpanWaterfall, {
		spans: wideTrace(),
		...window5ms
	});
	expect(getByText('span 3')).toBeTruthy();
	expect(queryByText('span 100')).toBeNull();
	const pill = getByRole('button', { name: 'Show 600 hidden spans' });
	expect(pill.textContent).toContain('+600');
	expect(getAllByLabelText('Error in the hidden spans')).toHaveLength(1);
	await fireEvent.click(pill);
	expect(getByText('span 100')).toBeTruthy();
});

it('collapses and expands everything from the toolbar', async () => {
	const { getByRole, getByText, queryByText } = render(SpanWaterfall, {
		spans: wideTrace(),
		...window5ms
	});
	await fireEvent.click(getByRole('button', { name: 'Collapse all' }));
	expect(getByText('span 1')).toBeTruthy();
	expect(queryByText('span 2')).toBeNull();
	expect(getByRole('button', { name: 'Show 602 hidden spans' })).toBeTruthy();
	await fireEvent.click(getByRole('button', { name: 'Expand all' }));
	expect(getByText('span 2')).toBeTruthy();
	expect(getByText('span 100')).toBeTruthy();
});

it('reveals a selected span inside a folded subtree beyond the first page', async () => {
	const { findAllByText, container, rerender } = render(SpanWaterfall, {
		spans: wideTrace(),
		...window5ms
	});
	await rerender({ selectedSpanId: (699).toString(16).padStart(16, '0') });
	expect((await findAllByText('span 699')).length).toBeGreaterThan(0);
	expect(container.querySelector('[aria-current="true"]')?.textContent).toContain('span 699');
}, 30_000);

it('jumps to a span deep in a large trace without drawing every row above it', async () => {
	const id = (n: number) => n.toString(16).padStart(16, '0');
	const spans: Span[] = [
		makeSpan(id(1), { traceId: 'abc', name: 'span 1' }),
		...Array.from({ length: 3000 }, (_, i) =>
			makeSpan(id(i + 100), { traceId: 'abc', name: `span ${i + 100}`, parentSpanId: id(1) })
		)
	];
	const { findAllByText, getByRole, queryByText, container, rerender } = render(SpanWaterfall, {
		spans,
		...window5ms
	});
	await rerender({ selectedSpanId: id(2900) });
	expect((await findAllByText('span 2900')).length).toBeGreaterThan(0);
	expect(container.querySelectorAll('[data-span-key]').length).toBeLessThanOrEqual(500);
	expect(queryByText('span 100')).toBeNull();

	await fireEvent.click(getByRole('button', { name: /^Show 500 earlier of 2501 spans above$/ }));
	expect(container.querySelectorAll('[data-span-key]').length).toBe(1000);
	expect(getByRole('button', { name: /^Show 500 earlier of 2001 spans above$/ })).toBeTruthy();
}, 60_000);

it('takes a keyboard user to the details beside the chart and back to the row', async () => {
	const { getByRole, getByLabelText, queryByLabelText } = render(SpanWaterfall, {
		spans: [makeSpan('01', { name: 'GET /orders', spanKind: 2, ms: 4 })],
		...window5ms
	});
	const row = getByRole('button', { name: 'GET /orders' });

	await fireEvent.click(row, { detail: 1 });
	expect(document.activeElement).not.toBe(getByLabelText('Span details'));
	await fireEvent.click(row, { detail: 1 });
	expect(queryByLabelText('Span details')).toBeNull();

	row.focus();
	await fireEvent.click(row);
	await waitFor(() => expect(document.activeElement).toBe(getByLabelText('Span details')));
	await fireEvent.keyDown(window, { key: 'Escape' });
	expect(queryByLabelText('Span details')).toBeNull();
	expect(document.activeElement).toBe(row);
});

it('opens a span beside the chart with its fields, and closes it again', async () => {
	const { getByText, getByLabelText, queryByLabelText, getByRole } = render(SpanWaterfall, {
		spans: [
			makeSpan('01', {
				name: 'GET /orders',
				spanKind: 2,
				serviceName: 'web',
				scopeName: 'otelgin',
				ms: 4,
				attributes: { 'http.response.status_code': '200', 'http.route': '/orders' }
			}),
			makeSpan('02', { parentSpanId: '01', name: 'SELECT orders', at: 1, ms: 2, dbStatement: 'x' })
		],
		projectNames: { project: 'Backend API' },
		...window5ms
	});
	expect(queryByLabelText('Span details')).toBeNull();
	await fireEvent.click(getByText('GET /orders'));
	const details = within(getByLabelText('Span details'));
	expect(details.getByText(/^Request/).textContent).toContain('200');
	expect(details.getByText('Backend API')).toBeTruthy();
	expect(details.getByText('otelgin')).toBeTruthy();
	expect(details.getByText('Server')).toBeTruthy();
	expect(details.getByText('http.route')).toBeTruthy();
	expect(details.getByText('1 child')).toBeTruthy();
	// 4ms long with a 2ms child inside it.
	expect(details.getByText('Self time').nextElementSibling?.textContent).toBe('2ms');

	await fireEvent.click(details.getByRole('button', { name: 'Close span details' }));
	expect(queryByLabelText('Span details')).toBeNull();

	await fireEvent.click(getByText('GET /orders'));
	expect(getByLabelText('Span details')).toBeTruthy();
	// An Escape that a menu took for itself closes the menu alone.
	const taken = new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true });
	taken.preventDefault();
	await fireEvent(window, taken);
	expect(getByLabelText('Span details')).toBeTruthy();
	await fireEvent.keyDown(window, { key: 'Escape' });
	expect(queryByLabelText('Span details')).toBeNull();

	await fireEvent.click(getByText('GET /orders'));
	await fireEvent.click(getByRole('button', { name: 'GET /orders' }));
	expect(queryByLabelText('Span details')).toBeNull();
});

it('walks to a child and back to the parent from the details, unfolding what hides them', async () => {
	const { getByText, getByLabelText, getByRole, queryByText } = render(SpanWaterfall, {
		spans: [
			makeSpan('01', { name: 'parent', ms: 4 }),
			makeSpan('02', { parentSpanId: '01', name: 'child', ms: 2 })
		],
		...window5ms
	});
	await fireEvent.click(getByText('parent'));
	await fireEvent.click(getByRole('button', { name: 'Collapse children' }));
	expect(queryByText('child', { selector: '.wf-row button' })).toBeNull();
	await fireEvent.click(within(getByLabelText('Span details')).getByText('child'));
	expect(getByText('child', { selector: '.wf-row button' })).toBeTruthy();
	expect(
		within(getByLabelText('Span details')).getByText('This span has no attributes.')
	).toBeTruthy();
	await fireEvent.click(
		within(getByLabelText('Span details')).getByRole('button', {
			name: 'Open the parent span, parent'
		})
	);
	expect(within(getByLabelText('Span details')).getByText('1 child')).toBeTruthy();
});

it('reloads lazy attributes after a new version of the same span arrives', async () => {
	const loadAttributes = vi
		.fn()
		.mockResolvedValueOnce({ attributes: { version: 'before' } })
		.mockResolvedValueOnce({ attributes: { version: 'after' } });
	const span = makeSpan('01', { traceId: 'abc', name: 'refreshed span' });
	const { getByText, findByText, queryByText, rerender } = render(SpanWaterfall, {
		spans: [span],
		traceStartTime: span.startTime,
		traceDuration: 5_000_000,
		loadAttributes
	});
	await fireEvent.click(getByText('refreshed span'));
	expect(await findByText('before')).toBeTruthy();
	await rerender({ spans: [{ ...span, duration: 2_000_000 }] });
	expect(await findByText('after')).toBeTruthy();
	expect(queryByText('before')).toBeNull();
	expect(loadAttributes).toHaveBeenCalledTimes(2);
});

it("asks for a span's attributes once, when it is first opened", async () => {
	const loadAttributes = vi.fn(async () => ({ attributes: { 'url.path': '/checkout' } }));
	const { getByRole, findByText, queryByLabelText } = render(SpanWaterfall, {
		spans: [makeSpan('01', { traceId: 'abc', name: 'lazy span' })],
		...window5ms,
		loadAttributes
	});
	expect(loadAttributes).not.toHaveBeenCalled();
	const row = getByRole('button', { name: 'lazy span' });
	await fireEvent.click(row);
	expect(await findByText('/checkout')).toBeTruthy();
	await fireEvent.click(row);
	expect(queryByLabelText('Span details')).toBeNull();
	await fireEvent.click(row);
	expect(await findByText('/checkout')).toBeTruthy();
	expect(loadAttributes).toHaveBeenCalledTimes(1);
});

it('refines a span from the attributes it loads: the status beside the name, the type', async () => {
	const loadAttributes = vi.fn(async () => ({
		attributes: { 'http.response.status_code': '503', 'db.system.name': 'redis' }
	}));
	const { getByRole, getByLabelText, getByTitle, findByText } = render(SpanWaterfall, {
		spans: [makeSpan('01', { name: 'GET', spanKind: 3 })],
		...window5ms,
		loadAttributes
	});
	expect(getByTitle('HTTP call')).toBeTruthy();
	await fireEvent.click(getByRole('button', { name: 'GET' }));
	expect(await findByText('db.system.name')).toBeTruthy();
	expect(getByTitle('Cache')).toBeTruthy();
	expect(within(getByLabelText('Span details')).getByText(/^Cache/).textContent).toContain('503');
	expect(document.querySelector('.wf-row')?.textContent).toContain('503');
});

it('says so when the attributes of a span cannot be loaded, and does not ask in a loop', async () => {
	const error = vi.spyOn(console, 'error').mockImplementation(() => {});
	const loadAttributes = vi.fn().mockRejectedValue(new Error('boom'));
	const { getByText, findByText } = render(SpanWaterfall, {
		spans: [makeSpan('01', { name: 'broken span' })],
		...window5ms,
		loadAttributes
	});
	await fireEvent.click(getByText('broken span'));
	expect(await findByText('Attributes could not be loaded for this span.')).toBeTruthy();
	expect(loadAttributes).toHaveBeenCalledTimes(1);
	error.mockRestore();
});

it('shows where the time went in place of the legend when the breakdown is on', () => {
	spanViewerConfig.breakdown = true;
	const { getByText, container } = render(SpanWaterfall, {
		spans: [
			makeSpan('01', { name: 'GET /orders', spanKind: 2, ms: 4 }),
			makeSpan('02', { parentSpanId: '01', name: 'SELECT orders', ms: 3, dbStatement: 'x' })
		],
		...window5ms
	});
	expect(getByText('Where the time went')).toBeTruthy();
	expect(getByText('self time, 4ms of work in 5ms')).toBeTruthy();
	expect(container.textContent).toContain('25% · 1ms');
	expect(container.textContent).toContain('75% · 3ms');
});

it('draws the flame layout, where a block opens the same details', async () => {
	spanViewerConfig.layout = 'flame';
	const { getByRole, getByLabelText, queryByRole } = render(SpanWaterfall, {
		spans: [
			makeSpan('01', { name: 'GET /orders', spanKind: 2, ms: 4, statusCode: 2 }),
			makeSpan('02', { parentSpanId: '01', name: 'SELECT orders', ms: 3, dbStatement: 'x' })
		],
		...window5ms,
		selectedSpanId: '02'
	});
	expect(queryByRole('button', { name: 'Collapse all' })).toBeNull();
	expect(getByRole('button', { name: 'Error: GET /orders, 4ms' })).toBeTruthy();
	const child = getByRole('button', { name: 'x, 3ms' });
	expect(child.getAttribute('aria-current')).toBe('true');
	expect(getByLabelText('Span details').textContent).toContain('SELECT orders');
	await fireEvent.click(getByRole('button', { name: 'Error: GET /orders, 4ms' }));
	expect(getByLabelText('Span details').textContent).toMatch(/1\s+child/);
});

it('applies the view settings from the cog and saves them for the user', async () => {
	const { getByRole, queryByRole, findByRole, getByText, queryByText } = render(SpanWaterfall, {
		spans: [makeSpan('01', { name: 'GET /orders', spanKind: 2, ms: 4 })],
		...window5ms
	});
	await fireEvent.click(getByRole('button', { name: 'View settings' }));
	const apply = await findByRole('button', { name: 'Apply' });
	expect(getByRole('switch', { name: 'Self time' })).toBeTruthy();
	expect(getByRole('switch', { name: 'Parent box' })).toBeTruthy();

	await fireEvent.click(getByRole('switch', { name: 'Time breakdown' }));
	await fireEvent.click(getByRole('button', { name: 'Flame' }));
	// Options that do nothing on the flame layout are left out, not greyed.
	expect(queryByRole('switch', { name: 'Self time' })).toBeNull();
	expect(queryByRole('switch', { name: 'Parent box' })).toBeNull();
	expect(getByRole('switch', { name: 'Time breakdown' })).toBeTruthy();
	// Nothing changes until Apply.
	expect(queryByText('Where the time went')).toBeNull();
	expect(api.put).not.toHaveBeenCalled();

	await fireEvent.click(apply);
	expect(api.put).toHaveBeenCalledWith('/me/preferences/span-viewer', {
		layout: 'flame',
		selfTime: false,
		breakdown: true,
		parentBox: false
	});
	expect(getByText('Where the time went')).toBeTruthy();
	expect(getByRole('button', { name: 'GET /orders, 4ms' })).toBeTruthy();
	await waitFor(() => expect(queryByRole('button', { name: 'Apply' })).toBeNull());
});

it('draws self time and parent boxes when they are on', () => {
	Object.assign(spanViewerConfig, { selfTime: true, parentBox: true });
	const { container, getByText } = render(SpanWaterfall, {
		spans: [
			makeSpan('01', { name: 'GET /orders', spanKind: 2, ms: 4 }),
			makeSpan('02', { parentSpanId: '01', name: 'SELECT orders', at: 1, ms: 2, dbStatement: 'x' })
		],
		...window5ms
	});
	expect(getByText('· 2ms self')).toBeTruthy();
	expect(container.querySelectorAll('.wf-track > .rounded-\\[3px\\]')).toHaveLength(1);
});
