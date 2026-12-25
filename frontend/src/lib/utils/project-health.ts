import * as m from '$lib/paraglide/messages';
import { isFrontendFramework, type Project } from '$lib/state/projects.svelte';

export type HealthLevel = 'down' | 'warn' | 'ok';
export type HealthReasonKind = 'monitor' | 'page' | 'slo' | 'server';

export interface HealthReasonItem {
	key: string;
	kind: HealthReasonKind;
	level: Exclude<HealthLevel, 'ok'>;
	title: string;
	detail: string;
	since: string | null;
	href: string;
}

export interface HealthServer {
	serverName: string;
	cpuPct: number | null;
	memoryPct: number | null;
	diskPct: number | null;
	lastReportedAt: string;
	level: HealthLevel;
}

export interface TrendPoint {
	timestamp: Date;
	value: number;
}

export interface ProjectHealth {
	project: Project;
	client: boolean;
	level: HealthLevel;
	reasons: HealthReasonItem[];
	errors: number;
	errorTrend: TrendPoint[];
	traffic: number | null;
	trafficTrend: TrendPoint[];
	successPct: number | null;
	speedMs: number | null;
	monitorsUp: number;
	monitorsTotal: number;
	servers: HealthServer[];
}

export interface OrgServer extends Omit<HealthServer, 'level'> {
	projectId: string;
	dashboardId: number | null;
}
export interface OrgCheck {
	id: number;
	projectId: string;
	name: string;
	enabled: boolean;
	currentStatus: string;
	lastStateChangeAt: string | null;
}
export interface OrgPage {
	id: number;
	projectId: string;
	subject: string;
	url: string;
	status: string;
	createdAt: string;
}
export interface OrgIssue {
	projectId: string;
	count: number;
	hourlyTrend: { timestamp: string; count: number }[];
}
export interface SloRow {
	id: number;
	name: string;
	enabled: boolean;
	status: string;
}
export interface TrafficPreview {
	good: number;
	total: number;
	sli: number;
	hourly?: { bucket: string; total: number }[];
}

const HOUR_MS = 60 * 60 * 1000;
const DAY_MS = 24 * HOUR_MS;
const STALE_MS = 3 * 60 * 1000;
const LEVEL_RANK: Record<HealthLevel, number> = { down: 0, warn: 1, ok: 2 };

function serverProblem(server: OrgServer, now: number): string | null {
	const name = server.serverName;
	if (now - new Date(server.lastReportedAt).getTime() > STALE_MS) {
		return m.org_home_reason_stale({ name });
	}
	if ((server.diskPct ?? 0) >= 90) {
		return m.org_home_reason_disk({ name, value: Math.round(server.diskPct!) });
	}
	if ((server.memoryPct ?? 0) >= 95) {
		return m.org_home_reason_memory({ name, value: Math.round(server.memoryPct!) });
	}
	if ((server.cpuPct ?? 0) >= 95) {
		return m.org_home_reason_cpu({ name, value: Math.round(server.cpuPct!) });
	}
	return null;
}

function byHour(points: { timestamp: string; count: number }[], now: number): TrendPoint[] {
	const start = Math.floor(now / HOUR_MS) * HOUR_MS - 23 * HOUR_MS;
	const buckets = Array.from({ length: 24 }, () => 0);
	for (const point of points) {
		const index = Math.floor((new Date(point.timestamp).getTime() - start) / HOUR_MS);
		if (index >= 0 && index < 24) buckets[index] += point.count;
	}
	return buckets.map((value, i) => ({ timestamp: new Date(start + i * HOUR_MS), value }));
}

export function projectHref(project: Project): string {
	return `/?projectId=${project.id}`;
}

export function lastDay(now: number) {
	return {
		fromDate: new Date(now - DAY_MS).toISOString(),
		toDate: new Date(now).toISOString()
	};
}

export function sortByHealth(items: ProjectHealth[]): ProjectHealth[] {
	return [...items].sort(
		(a, b) =>
			LEVEL_RANK[a.level] - LEVEL_RANK[b.level] ||
			b.reasons.length - a.reasons.length ||
			a.project.name.localeCompare(b.project.name)
	);
}

export interface ProjectHealthInput {
	projects: Project[];
	now: number;
	servers: OrgServer[];
	checks: OrgCheck[];
	pages: OrgPage[];
	issues: OrgIssue[];
	perProject: { slos: SloRow[]; traffic: TrafficPreview | null; speedMs?: number | null }[];
}

export function trafficStats(
	traffic: TrafficPreview | null,
	now: number
): Pick<ProjectHealth, 'traffic' | 'trafficTrend' | 'successPct'> {
	return {
		traffic: traffic?.total ?? null,
		trafficTrend: byHour(
			(traffic?.hourly ?? []).map(({ bucket, total }) => ({ timestamp: bucket, count: total })),
			now
		),
		successPct: traffic && traffic.total > 0 ? traffic.sli : null
	};
}

export function buildProjectHealth({
	projects,
	now,
	servers,
	checks: allChecks,
	pages,
	issues,
	perProject
}: ProjectHealthInput): Record<string, ProjectHealth> {
	const next: Record<string, ProjectHealth> = {};
	projects.forEach((project, index) => {
		const { slos, traffic, speedMs = null } = perProject[index];
		const own = <T extends { projectId: string }>(rows: T[]) =>
			rows.filter((row) => row.projectId === project.id);
		const link = (path: string) =>
			`${path}${path.includes('?') ? '&' : '?'}projectId=${project.id}`;
		const checks = own(allChecks).filter((check) => check.enabled);
		const projectPages = own(pages);
		const reasons: HealthReasonItem[] = [];

		for (const check of checks.filter((c) => c.currentStatus === 'down')) {
			const path = `/monitors/${check.id}`;
			const paged = projectPages.some((p) => p.url === path);
			reasons.push({
				key: `monitor-${check.id}`,
				kind: 'monitor',
				level: 'down',
				title: m.org_home_reason_monitor({ name: check.name }),
				detail: paged ? m.org_home_reason_monitor_paged() : m.org_home_reason_monitor_detail(),
				since: check.lastStateChangeAt,
				href: link(path)
			});
		}
		const downPaths = new Set(
			checks.filter((c) => c.currentStatus === 'down').map((c) => `/monitors/${c.id}`)
		);
		for (const page of projectPages.filter((p) => !downPaths.has(p.url))) {
			const open = page.status === 'open';
			reasons.push({
				key: `page-${page.id}`,
				kind: 'page',
				level: open ? 'down' : 'warn',
				title: page.subject.replace(`[${project.name}] `, ''),
				detail: open ? m.org_home_reason_page_open() : m.org_home_reason_page_acked(),
				since: page.createdAt,
				href: link('/on-call')
			});
		}
		for (const slo of slos.filter((s) => s.enabled && s.status === 'breached')) {
			reasons.push({
				key: `slo-${slo.id}`,
				kind: 'slo',
				level: 'warn',
				title: m.org_home_reason_slo({ name: slo.name }),
				detail: m.org_home_reason_slo_detail(),
				since: null,
				href: link(`/slos/${slo.id}`)
			});
		}
		const projectServers = own(servers)
			.sort((a, b) => a.serverName.localeCompare(b.serverName))
			.map((server) => {
				const problem = serverProblem(server, now);
				if (problem) {
					const dashboard = server.dashboardId ? `&dashboard=${server.dashboardId}` : '';
					reasons.push({
						key: `server-${server.serverName}`,
						kind: 'server',
						level: 'warn',
						title: problem,
						detail: m.org_home_reason_server_detail(),
						since: null,
						href: link(
							`/dashboards?server=${encodeURIComponent(server.serverName)}&preset=30m${dashboard}`
						)
					});
				}
				return { ...server, level: problem ? ('warn' as const) : ('ok' as const) };
			});

		const projectIssues = own(issues);
		next[project.id] = {
			project,
			client: isFrontendFramework(project.framework),
			level: reasons.some((r) => r.level === 'down') ? 'down' : reasons.length ? 'warn' : 'ok',
			reasons,
			errors: projectIssues.reduce((sum, issue) => sum + issue.count, 0),
			errorTrend: byHour(
				projectIssues.flatMap((issue) => issue.hourlyTrend),
				now
			),
			...trafficStats(traffic, now),
			speedMs,
			monitorsUp: checks.filter((c) => c.currentStatus === 'up').length,
			monitorsTotal: checks.length,
			servers: projectServers
		};
	});
	return next;
}
