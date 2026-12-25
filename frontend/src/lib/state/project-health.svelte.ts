import { api } from '$lib/api';
import type { MetricQueryResponse } from '$lib/types/dashboard';
import {
	buildProjectHealth,
	lastDay,
	sortByHealth,
	trafficStats,
	type OrgCheck,
	type OrgIssue,
	type OrgPage,
	type OrgServer,
	type ProjectHealth,
	type SloRow,
	type TrafficPreview
} from '$lib/utils/project-health';
import {
	isBackendFramework,
	isBrowserFramework,
	isFrontendFramework,
	type Project
} from './projects.svelte';

// Counting a day of traffic scans the project's raw spans, so it runs less often than the health
// checks and a few projects at a time. An embedded database has four connections, shared with ingest.
const TRAFFIC_MAX_AGE_MS = 5 * 60 * 1000;
const TRAFFIC_CONCURRENCY = 2;
const SERVER_SPAN = 2;

export class ProjectHealthState {
	byProject = $state.raw<Record<string, ProjectHealth>>({});
	loading = $state(true);
	partial = $state(false);
	refreshedAt = $state<string | null>(null);
	// Null until the first answer: the page shows its list of servers, or one wide row per project.
	hasServers = $state<boolean | null>(null);
	private organizationId: number | null = null;
	private generation = 0;
	private traffic: Record<
		string,
		{ value: TrafficPreview; speedMs: number | null; loadedAt: number } | undefined
	> = {};

	stop() {
		this.generation++;
	}

	list(projects: Project[]): ProjectHealth[] {
		return sortByHealth(projects.map((project) => this.byProject[project.id]).filter(Boolean));
	}

	async load(organizationId: number, projects: Project[], { recount = false } = {}) {
		const generation = ++this.generation;
		if (this.organizationId !== organizationId) {
			this.organizationId = organizationId;
			this.hasServers = null;
		}
		const backend = projects.some((project) => isBackendFramework(project.framework));
		const now = Date.now();
		const base = `/organizations/${organizationId}/overview`;
		const range = lastDay(now);
		let failed = false;
		const attempt = async <T>(request: Promise<T>, fallback: T): Promise<T> => {
			try {
				return await request;
			} catch {
				failed = true;
				return fallback;
			}
		};

		const [servers, monitors, pages, issues, perProject] = await Promise.all([
			attempt<{ servers: OrgServer[]; hadServers?: boolean }>(api.get(`${base}/servers`), {
				servers: [],
				hadServers: this.hasServers ?? true
			}).then((response) => {
				if (generation === this.generation) {
					this.hasServers = backend && (response.hadServers ?? true);
				}
				return response;
			}),
			attempt<{ checks: OrgCheck[] }>(api.get(`${base}/monitors`), { checks: [] }),
			attempt<{ data: OrgPage[] }>(
				api.post(`${base}/pages`, {
					status: 'active',
					pagination: { page: 1, pageSize: 100 }
				}),
				{ data: [] }
			),
			attempt<{ data: OrgIssue[] }>(
				api.post(`${base}/issues`, {
					...range,
					orderBy: 'count',
					pagination: { page: 1, pageSize: 100 }
				}),
				{ data: [] }
			),
			Promise.all(
				projects.map(async (project) => {
					const slos = await attempt<SloRow[] | { data?: SloRow[]; slos?: SloRow[] }>(
						api.get('/slos', { projectId: project.id }),
						[]
					);
					return {
						slos: Array.isArray(slos) ? slos : (slos.data ?? slos.slos ?? []),
						traffic: this.traffic[project.id]?.value ?? null,
						speedMs: this.traffic[project.id]?.speedMs ?? null
					};
				})
			)
		]);
		if (generation !== this.generation) return;

		const next = buildProjectHealth({
			projects,
			now,
			servers: servers.servers ?? [],
			checks: monitors.checks ?? [],
			pages: pages.data ?? [],
			issues: issues.data ?? [],
			perProject
		});
		this.byProject = { ...this.byProject, ...next };
		if (failed) this.partial = true;
		this.loading = false;
		this.refreshedAt = range.toDate;

		const due = projects.filter(
			(project) => recount || now - (this.traffic[project.id]?.loadedAt ?? 0) >= TRAFFIC_MAX_AGE_MS
		);
		const loadNext = async () => {
			for (let project = due.shift(); project; project = due.shift()) {
				const traffic = await attempt(this.loadTraffic(project), null);
				if (generation !== this.generation) return;
				if (!traffic) continue;
				const counted = { value: traffic, speedMs: null, loadedAt: now };
				this.traffic[project.id] = counted;
				this.update(project, trafficStats(traffic, now));
				if (this.hasServers || traffic.total === 0) continue;

				const speedMs = await attempt<number | null | undefined>(
					this.loadSpeed(project, range),
					undefined
				);
				if (generation !== this.generation) {
					this.traffic[project.id] = { ...counted, loadedAt: 0 };
					return;
				}
				this.traffic[project.id] =
					speedMs === undefined ? { ...counted, loadedAt: 0 } : { ...counted, speedMs };
				this.update(project, { speedMs: speedMs ?? null });
			}
		};
		await Promise.all(Array.from({ length: TRAFFIC_CONCURRENCY }, loadNext));
		if (generation === this.generation) this.partial = failed;
	}

	private update(project: Project, change: Partial<ProjectHealth>) {
		this.byProject = {
			...this.byProject,
			[project.id]: { ...this.byProject[project.id], ...change }
		};
	}

	private async loadSpeed(
		project: Project,
		{ fromDate, toDate }: ReturnType<typeof lastDay>
	): Promise<number | null> {
		const options = { projectId: project.id };
		if (!isFrontendFramework(project.framework)) {
			const stats: { numeric: number; p95: number } = await api.post(
				'/spans/distribution',
				{ fromDate, toDate, kind: SERVER_SPAN },
				options
			);
			return stats.numeric > 0 ? stats.p95 : null;
		}
		const query = isBrowserFramework(project.framework)
			? { name: 'browser.web_vital.lcp', aggregation: 'p75' }
			: { name: 'app.start.duration', aggregation: 'p75', tagFilters: { start_type: 'cold' } };
		const response: MetricQueryResponse = await api.post(
			'/metrics/query',
			{ from: fromDate, to: toDate, wholeRange: true, queries: [query] },
			options
		);
		return Object.values(response.results[0]?.series ?? {})[0]?.[0]?.value ?? null;
	}

	private loadTraffic(project: Project): Promise<TrafficPreview | null> {
		const client = isFrontendFramework(project.framework);
		return api.post(
			'/slos/preview',
			{
				sliKind: client ? 'session' : 'span',
				sliConfig: client ? {} : { kind: SERVER_SPAN, good: 'availability' },
				bucketMinutes: 1,
				hourly: true
			},
			{ projectId: project.id }
		);
	}
}
