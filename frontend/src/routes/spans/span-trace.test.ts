import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render } from '@testing-library/svelte';

const { get } = vi.hoisted(() => ({ get: vi.fn() }));
vi.mock('$lib/api', () => ({ api: { get } }));
vi.mock('$lib/state/projects.svelte', () => ({
	projectsState: { currentProjectId: 'project', currentProject: null, projects: [] },
	isFrontendFramework: () => false
}));
vi.mock('$lib/state/timezone.svelte', () => ({ getTimezone: () => 'UTC' }));

import SpanTracePage from '../../test/span-trace-page.svelte';

beforeEach(() => {
	vi.stubGlobal(
		'ResizeObserver',
		class {
			observe() {}
			unobserve() {}
			disconnect() {}
		}
	);
});

afterEach(() => {
	cleanup();
	vi.clearAllMocks();
	vi.unstubAllGlobals();
});

const recordedAt = '2026-09-20T12:34:56Z';
const at = 'at=2026-09-20T12%3A34%3A56Z';
const span = (spanId: string, name: string, serviceName: string, startTime = recordedAt) => ({
	projectId: 'project',
	traceId: 'abc',
	spanId,
	name,
	serviceName,
	startTime,
	recordedAt,
	duration: 1_000_000
});

function answer(paths: Record<string, unknown>) {
	get.mockImplementation(async (path: string) => {
		const body = paths[path.split('?')[0]];
		if (body instanceof Error) throw body;
		return body;
	});
}
const openPage = () =>
	render(SpanTracePage, { data: { traceId: 'abc', at: recordedAt, spanId: null } });

it.each(['1970-01-01T00:00:00Z', '2554-07-21T23:34:33.709551615Z'])(
	'loads attributes using the stored time when the source start is %s',
	async (startTime) => {
		answer({
			'/spans/traces/abc': { spans: [span('01', 'fallback span', '', startTime)] },
			'/spans/traces/abc/service-map': { nodes: [], edges: [] },
			'/spans/traces/abc/spans/01/attributes': { attributes: { 'test.case': 'reopened' } }
		});
		const { findByText, queryByTestId } = openPage();
		await fireEvent.click(await findByText('fallback span'));
		expect(await findByText('reopened')).toBeTruthy();
		for (const path of [
			`/spans/traces/abc?${at}`,
			`/spans/traces/abc/service-map?${at}`,
			`/spans/traces/abc/spans/01/attributes?${at}`
		])
			expect(get).toHaveBeenCalledWith(path, { projectId: 'project' });
		expect(queryByTestId('service-map')).toBeNull();
	}
);

const twoServices = { spans: [span('01', 'the call', 'web'), span('02', 'the answer', 'api')] };

it('opens the first span of a service chosen on the map', async () => {
	const node = (name: string) => ({
		id: name,
		kind: 'service',
		projectId: 'project',
		name,
		calls: 1,
		errors: 0,
		roots: name === 'web' ? 1 : 0,
		p95Ms: 1
	});
	answer({
		'/spans/traces/abc': twoServices,
		'/spans/traces/abc/service-map': {
			nodes: [node('web'), node('api')],
			edges: [{ from: 'web', to: 'api', calls: 1, errors: 0, avgMs: 1, spanId: '02' }]
		},
		'/spans/traces/abc/spans/02/attributes': { attributes: { 'test.case': 'from the map' } }
	});
	// Nothing has a size here, and the map waits for its width before it lays itself out.
	const width = vi.spyOn(HTMLElement.prototype, 'clientWidth', 'get').mockReturnValue(1000);
	const { findByTestId, findByText } = openPage();
	const map = await findByTestId('service-map');
	await fireEvent.click(map.querySelector('[data-node="api"]')!);
	expect(await findByText('from the map')).toBeTruthy();
	width.mockRestore();
});

it('keeps the spans when the map cannot be loaded', async () => {
	const report = vi.spyOn(console, 'error').mockImplementation(() => {});
	answer({
		'/spans/traces/abc': twoServices,
		'/spans/traces/abc/service-map': new Error('no map')
	});
	const { findByText } = openPage();
	expect(await findByText('the answer')).toBeTruthy();
	expect(await findByText('The service map could not be loaded.')).toBeTruthy();
	report.mockRestore();
});
