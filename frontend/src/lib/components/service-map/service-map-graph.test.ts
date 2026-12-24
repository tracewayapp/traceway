import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render } from '@testing-library/svelte';

vi.mock('$lib/state/projects.svelte', () => ({ projectsState: { projects: [] } }));

import { serviceMapView } from '$lib/state/service-map-view.svelte';
import ServiceMapControls from './service-map-controls.svelte';
import ServiceMapGraph from './service-map-graph.svelte';

const node = (id: string, calls: number, errors: number) => ({
	id,
	kind: 'host' as const,
	name: id,
	calls,
	errors,
	roots: 0,
	p95Ms: 1
});
const map = {
	nodes: [node('fine', 7200, 72), node('failing', 100, 2), node('failed', 100, 5)],
	edges: [{ from: 'fine', to: 'failed', calls: 100, errors: 5, avgMs: 10 }]
};

beforeEach(() => {
	vi.stubGlobal(
		'ResizeObserver',
		class {
			observe() {}
			unobserve() {}
			disconnect() {}
		}
	);
	vi.spyOn(HTMLElement.prototype, 'clientWidth', 'get').mockReturnValue(1000);
	HTMLElement.prototype.scrollTo = () => {};
	serviceMapView.style = 'cards';
});

afterEach(() => {
	cleanup();
	vi.restoreAllMocks();
	vi.unstubAllGlobals();
	localStorage.clear();
});

it('switches to tiles that show the rate and how much fails', async () => {
	const { container } = render(ServiceMapGraph, { map, onSelect: () => {}, rangeSeconds: 3600 });
	const box = (id: string) => container.querySelector(`[data-node="${id}"]`)!;
	expect(box('failed').textContent).toContain('100 calls');
	expect(box('failed').textContent).toContain('5.0% failed');

	const { getByRole } = render(ServiceMapControls);
	await fireEvent.click(getByRole('button', { name: 'Tiles' }));
	expect(['fine', 'failing', 'failed'].map((id) => box(id).getAttribute('data-tone'))).toEqual([
		'ok',
		'failing',
		'failed'
	]);
	expect(box('fine').textContent).toContain('120/min');
	expect(box('failed').getAttribute('aria-label')).toBe('failed · 100 calls · 5.0% failed');
	expect(JSON.parse(localStorage.getItem('traceway_service_map_view')!).style).toBe('tiles');
});

it('says with red lines and arrowheads what the dots say while they are paused', async () => {
	serviceMapView.moving = false;
	const { container, queryByTestId } = render(ServiceMapGraph, { map, onSelect: () => {} });
	const line = () => container.querySelector('svg path[marker-end]');
	expect(queryByTestId('service-map-packets')).toBeNull();
	expect(line()?.getAttribute('class')).toContain('stroke-red-600');
});
