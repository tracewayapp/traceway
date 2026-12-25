import { api } from '$lib/api';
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
import { isFrontendFramework, type Project } from './projects.svelte';

// Counting a day of traffic scans the project's raw spans, so it runs less often than the health
// checks and a few projects at a time. An embedded database has four connections, shared with ingest.
const TRAFFIC_MAX_AGE_MS = 5 * 60 * 1000;
const TRAFFIC_CONCURRENCY = 2;

export class ProjectHealthState {
	byProject = $state.raw<Record<string, ProjectHealth>>({});
	loading = $state(true);
	partial = $state(false);
	refreshedAt = $state<string | null>(null);
	private generation = 0;
	private traffic: Record<string, { value: TrafficPreview; loadedAt: number } | undefined> = {};

	stop() {
		this.generation++;
	}

	list(projects: Project[]): ProjectHealth[] {
		return sortByHealth(projects.map((project) => this.byProject[project.id]).filter(Boolean));
	}

	async load(organizationId: number, projects: Project[]) {
		const generation = ++this.generation;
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
			attempt<{ servers: OrgServer[] }>(api.get(`${base}/servers`), { servers: [] }),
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
						traffic: this.traffic[project.id]?.value ?? null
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
			(project) => now - (this.traffic[project.id]?.loadedAt ?? 0) >= TRAFFIC_MAX_AGE_MS
		);
		const loadNext = async () => {
			for (let project = due.shift(); project; project = due.shift()) {
				const traffic = await attempt(this.loadTraffic(project), null);
				if (generation !== this.generation) return;
				if (!traffic) continue;
				this.traffic[project.id] = { value: traffic, loadedAt: now };
				this.byProject = {
					...this.byProject,
					[project.id]: { ...this.byProject[project.id], ...trafficStats(traffic) }
				};
			}
		};
		await Promise.all(Array.from({ length: TRAFFIC_CONCURRENCY }, loadNext));
		if (generation === this.generation) this.partial = failed;
	}

	private loadTraffic(project: Project): Promise<TrafficPreview | null> {
		const client = isFrontendFramework(project.framework);
		return api.post(
			'/slos/preview',
			{
				sliKind: client ? 'session' : 'span',
				sliConfig: client ? {} : { kind: 2, good: 'availability' },
				bucketMinutes: 1
			},
			{ projectId: project.id }
		);
	}
}
