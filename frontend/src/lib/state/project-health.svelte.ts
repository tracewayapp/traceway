import { api } from '$lib/api';
import {
	buildProjectHealth,
	lastDay,
	sortByHealth,
	type OrgCheck,
	type OrgIssue,
	type OrgPage,
	type OrgServer,
	type ProjectHealth,
	type SloRow,
	type TrafficPreview
} from '$lib/utils/project-health';
import { isFrontendFramework, type Project } from './projects.svelte';

export class ProjectHealthState {
	byProject = $state.raw<Record<string, ProjectHealth>>({});
	loading = $state(true);
	partial = $state(false);
	refreshedAt = $state<string | null>(null);
	private generation = 0;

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
					const client = isFrontendFramework(project.framework);
					const options = { projectId: project.id };
					const [slos, traffic] = await Promise.all([
						attempt<SloRow[] | { data?: SloRow[]; slos?: SloRow[] }>(api.get('/slos', options), []),
						attempt<TrafficPreview | null>(
							api.post(
								'/slos/preview',
								{
									sliKind: client ? 'session' : 'span',
									sliConfig: client ? {} : { kind: 2, good: 'availability' },
									bucketMinutes: 1
								},
								options
							),
							null
						)
					]);
					return { slos: Array.isArray(slos) ? slos : (slos.data ?? slos.slos ?? []), traffic };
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
		this.partial = failed;
		this.loading = false;
		this.refreshedAt = range.toDate;
	}
}
