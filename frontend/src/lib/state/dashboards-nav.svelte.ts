import { api } from '$lib/api';

export interface NavDashboard {
	id: number;
	name: string;
}

// The project's dashboards as the sidebar lists them. The Metrics page writes its own list here, so a
// rename or a new dashboard shows without another request.
class DashboardsNavState {
	byProject = $state.raw<Record<string, NavDashboard[]>>({});
	activeId = $state('');
	private requested = new Set<string>();

	set(projectId: string, dashboards: NavDashboard[]) {
		this.requested.add(projectId);
		this.byProject = {
			...this.byProject,
			[projectId]: dashboards.map(({ id, name }) => ({ id, name }))
		};
	}

	async load(projectId: string) {
		if (this.requested.has(projectId)) return;
		this.requested.add(projectId);
		try {
			const response = await api.get('/dashboards', { projectId });
			this.set(projectId, response.dashboards || []);
		} catch {
			this.requested.delete(projectId);
		}
	}
}

export const dashboardsNav = new DashboardsNavState();
