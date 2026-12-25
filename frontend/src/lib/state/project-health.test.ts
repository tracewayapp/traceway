import { afterEach, beforeEach, expect, it, vi } from 'vitest';

const api = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn() }));
vi.mock('$lib/api', () => ({ api }));

import { ProjectHealthState } from './project-health.svelte';
import type { Project } from './projects.svelte';

const projects = Array.from({ length: 6 }, (_, i) => ({
	id: `p${i}`,
	name: `Project ${i}`,
	framework: 'opentelemetry'
})) as Project[];

let running = 0;
let mostAtOnce = 0;
let previews: string[] = [];
let failing = new Set<string>();
let release: (() => void) | null = null;

beforeEach(() => {
	vi.useFakeTimers({ toFake: ['Date'] });
	vi.setSystemTime(new Date('2026-12-25T12:00:00Z'));
	running = mostAtOnce = 0;
	previews = [];
	failing = new Set();
	release = null;
	api.get.mockReset().mockResolvedValue({});
	api.post.mockReset().mockImplementation(async (path: string, _body, options) => {
		if (path !== '/slos/preview') return { data: [] };
		previews.push(options.projectId);
		mostAtOnce = Math.max(mostAtOnce, ++running);
		if (release) await new Promise<void>((resolve) => (release = resolve));
		else await Promise.resolve();
		running--;
		if (failing.has(options.projectId)) throw new Error('timeout');
		return { good: 9, total: 10, sli: 90 };
	});
});

afterEach(() => {
	vi.useRealTimers();
});

it('counts the traffic of two projects at a time', async () => {
	const health = new ProjectHealthState();
	await health.load(1, projects);

	expect(previews).toHaveLength(6);
	expect(mostAtOnce).toBe(2);
	expect(health.byProject.p5).toMatchObject({ traffic: 10, successPct: 90 });
});

it('shows the cards before the traffic is counted', async () => {
	release = () => {};
	const health = new ProjectHealthState();
	void health.load(1, projects.slice(0, 1));

	await vi.waitFor(() => expect(previews).toHaveLength(1));
	expect(health.loading).toBe(false);
	expect(health.byProject.p0).toMatchObject({ level: 'ok', traffic: null });
});

it('keeps the traffic for five minutes while the health refreshes', async () => {
	const health = new ProjectHealthState();
	await health.load(1, projects);
	vi.advanceTimersByTime(60_000);
	await health.load(1, projects);

	expect(previews).toHaveLength(6);
	expect(api.get.mock.calls.filter(([path]) => path === '/slos')).toHaveLength(12);
	expect(health.byProject.p0.traffic).toBe(10);

	vi.advanceTimersByTime(4 * 60_000);
	await health.load(1, projects);
	expect(previews).toHaveLength(12);
});

it('reports a failed count and tries it again on the next refresh', async () => {
	failing.add('p1');
	const health = new ProjectHealthState();
	await health.load(1, projects);
	expect(health.partial).toBe(true);
	expect(health.byProject.p1.traffic).toBeNull();

	failing.clear();
	previews = [];
	await health.load(1, projects);
	expect(previews).toEqual(['p1']);
	expect(health.partial).toBe(false);
	expect(health.byProject.p1.traffic).toBe(10);
});

it('stops counting when the page is left', async () => {
	release = () => {};
	const health = new ProjectHealthState();
	const loading = health.load(1, projects);
	await vi.waitFor(() => expect(previews).toHaveLength(2));

	health.stop();
	api.post.mockClear();
	running = 0;
	const finish = release;
	release = null;
	finish();
	void loading;
	await Promise.resolve();
	expect(api.post).not.toHaveBeenCalled();
});
