import { describe, expect, it } from 'vitest';
import type { Project } from '$lib/state/projects.svelte';
import { buildProjectHealth, sortByHealth, type ProjectHealthInput } from './project-health';

const NOW = Date.parse('2026-12-23T12:30:00Z');
const project = (id: string, framework = 'opentelemetry') =>
	({ id, name: id, framework, organizationId: 1 }) as Project;

function build(input: Partial<ProjectHealthInput>) {
	const projects = input.projects ?? [project('api')];
	return buildProjectHealth({
		projects,
		now: NOW,
		servers: [],
		checks: [],
		pages: [],
		issues: [],
		perProject: projects.map(() => ({ slos: [], traffic: null })),
		...input
	});
}

const check = { id: 3, projectId: 'api', name: 'Stripe', enabled: true, lastStateChangeAt: null };
const page = {
	id: 1,
	projectId: 'api',
	subject: '[api] Slow',
	createdAt: '2026-12-23T12:00:00Z'
};
const server = {
	projectId: 'api',
	serverName: 'api-1',
	cpuPct: 10,
	memoryPct: 10,
	diskPct: 10,
	lastReportedAt: '2026-12-23T12:29:30Z',
	dashboardId: null
};

describe('buildProjectHealth', () => {
	it('puts traffic and errors in the same 24 hours, the current one last', () => {
		const { api } = build({
			issues: [
				{
					projectId: 'api',
					count: 3,
					hourlyTrend: [
						{ timestamp: '2026-12-23T12:00:00Z', count: 1 },
						{ timestamp: '2026-12-22T13:00:00Z', count: 2 }
					]
				}
			],
			perProject: [
				{
					slos: [],
					traffic: {
						good: 9,
						total: 10,
						sli: 90,
						hourly: [
							{ bucket: '2026-12-22T12:00:00Z', total: 1 },
							{ bucket: '2026-12-22T13:00:00Z', total: 4 },
							{ bucket: '2026-12-23T12:00:00Z', total: 5 }
						]
					}
				}
			]
		});
		expect(api.traffic).toBe(10);
		expect(api.trafficTrend.map((p) => p.value)).toEqual([4, ...Array(22).fill(0), 5]);
		expect(api.errorTrend.map((p) => p.value)).toEqual([2, ...Array(22).fill(0), 1]);
		expect(api.trafficTrend.map((p) => p.timestamp)).toEqual(
			api.errorTrend.map((p) => p.timestamp)
		);
	});

	it('is healthy without problems', () => {
		const { api } = build({
			servers: [server],
			checks: [{ ...check, currentStatus: 'up' }]
		});
		expect(api).toMatchObject({ level: 'ok', reasons: [], monitorsUp: 1, monitorsTotal: 1 });
	});

	it('lists a down monitor and the page it opened once', () => {
		const { api } = build({
			checks: [{ ...check, currentStatus: 'down' }],
			pages: [{ ...page, url: '/monitors/3', status: 'open' }]
		});
		expect(api.level).toBe('down');
		expect(api.reasons.map((r) => r.key)).toEqual(['monitor-3']);
	});

	it('ignores paused monitors and disabled SLOs', () => {
		const { api } = build({
			checks: [{ ...check, enabled: false, currentStatus: 'down' }],
			perProject: [
				{ slos: [{ id: 1, name: 'x', enabled: false, status: 'breached' }], traffic: null }
			]
		});
		expect(api.level).toBe('ok');
		expect(api.monitorsTotal).toBe(0);
	});

	it('treats an acknowledged page as degraded and an open one as down', () => {
		const other = { ...page, url: '/tasks' };
		expect(build({ pages: [{ ...other, status: 'acknowledged' }] }).api.level).toBe('warn');
		expect(build({ pages: [{ ...other, status: 'open' }] }).api.level).toBe('down');
	});

	it('flags full disks and servers that stopped reporting', () => {
		const { api } = build({
			servers: [
				{ ...server, diskPct: 93 },
				{ ...server, serverName: 'api-2', lastReportedAt: '2026-12-23T12:20:00Z' }
			]
		});
		expect(api.reasons.map((r) => r.key)).toEqual(['server-api-1', 'server-api-2']);
		expect(api.level).toBe('warn');
	});

	it('buckets errors into the last 24 hours and keeps projects apart', () => {
		const { api, web } = build({
			projects: [project('api'), project('web', 'react')],
			issues: [
				{
					projectId: 'api',
					count: 5,
					hourlyTrend: [
						{ timestamp: '2026-12-23T12:00:00Z', count: 3 },
						{ timestamp: '2026-12-22T13:00:00Z', count: 2 }
					]
				}
			]
		});
		expect(api.errorTrend).toHaveLength(24);
		expect(api.errorTrend[23].value).toBe(3);
		expect(api.errorTrend[0].value).toBe(2);
		expect(web).toMatchObject({ errors: 0, client: true });
	});

	it('sorts the worst project first', () => {
		const health = build({
			projects: [project('a'), project('api')],
			checks: [{ ...check, currentStatus: 'down' }]
		});
		expect(sortByHealth(Object.values(health)).map((h) => h.project.id)).toEqual(['api', 'a']);
	});
});
