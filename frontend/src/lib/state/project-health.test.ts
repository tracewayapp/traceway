import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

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

describe('without servers', () => {
	const calls = (path: string) => api.post.mock.calls.filter(([called]) => called === path);
	const respond = (hadServers: boolean) => {
		api.get.mockImplementation(async (path: string) =>
			path.endsWith('/servers') ? { servers: [], hadServers } : {}
		);
		const preview = api.post.getMockImplementation()!;
		api.post.mockImplementation(async (path: string, body, options) => {
			if (path === '/spans/distribution') {
				if (failing.has(`${options.projectId} speed`)) throw new Error('timeout');
				return { numeric: 10, p95: 142 };
			}
			if (path === '/metrics/query') {
				return { results: [{ series: { __all__: [{ timestamp: '', value: 1100 }] } }] };
			}
			return preview(path, body, options);
		});
	};

	it('reads how fast each project is, by what the project measures', async () => {
		respond(false);
		const health = new ProjectHealthState();
		await health.load(1, [
			projects[0],
			{ ...projects[1], framework: 'svelte' },
			{ ...projects[2], framework: 'flutter' }
		]);

		expect(health.hasServers).toBe(false);
		expect(health.byProject.p0.speedMs).toBe(142);
		expect(health.byProject.p1.speedMs).toBe(1100);
		expect(calls('/metrics/query').map(([, body]) => body.queries[0].name)).toEqual([
			'browser.web_vital.lcp',
			'app.start.duration'
		]);
	});

	it('keeps the servers of an organization whose servers went quiet, and reads no speed', async () => {
		respond(true);
		const health = new ProjectHealthState();
		await health.load(1, projects);

		expect(health.hasServers).toBe(true);
		expect(calls('/spans/distribution')).toHaveLength(0);
	});

	it('keeps the layout when the servers cannot be read', async () => {
		respond(false);
		const health = new ProjectHealthState();
		await health.load(1, projects);
		api.get.mockRejectedValue(new Error('timeout'));
		await health.load(1, projects);
		expect(health.hasServers).toBe(false);

		await health.load(2, projects);
		expect(health.hasServers).toBe(true);
	});

	it('has no servers when every project is an app or a website', async () => {
		respond(true);
		const health = new ProjectHealthState();
		await health.load(1, [{ ...projects[0], framework: 'flutter' }]);
		expect(health.hasServers).toBe(false);
	});

	it('tries a failed speed again on the next refresh and keeps the traffic', async () => {
		respond(false);
		failing.add('p1 speed');
		const health = new ProjectHealthState();
		await health.load(1, projects);
		expect(health.partial).toBe(true);
		expect(health.byProject.p1).toMatchObject({ traffic: 10, speedMs: null });

		failing.clear();
		previews = [];
		await health.load(1, projects);
		expect(previews).toEqual(['p1']);
		expect(health.byProject.p1.speedMs).toBe(142);
		expect(health.partial).toBe(false);
	});

	it('counts again when asked to, before five minutes have passed', async () => {
		respond(false);
		const health = new ProjectHealthState();
		await health.load(1, projects);
		await health.load(1, projects, { recount: true });
		expect(previews).toHaveLength(12);
	});
});
