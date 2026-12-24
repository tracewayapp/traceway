import { page } from '$app/state';
import { api } from '$lib/api';
import { authState } from './auth.svelte';
import { isBackendFramework, projectsState, type Project } from './projects.svelte';

export function isOrganizationPath(pathname: string): boolean {
	return pathname === '/organization' || pathname.startsWith('/organization/');
}

// Account pages belong to the user and settings to the organization, not to a project: opened from the
// organization level, they stay there instead of falling into a project.
export function isOrganizationUrl(url: URL): boolean {
	if (isOrganizationPath(url.pathname)) return true;
	const shared =
		url.pathname === '/settings' ||
		url.pathname === '/account' ||
		url.pathname.startsWith('/account/');
	return shared && url.searchParams.has('organizationId') && !url.searchParams.has('projectId');
}

export function organizationHref(path: string, organizationId: number): string {
	return `${path}?organizationId=${organizationId}`;
}

// An organization with one project has no organization level, so its settings open beside that project.
export function organizationSettingsHref(organizationId: number): string {
	const projects = projectsState.projects.filter((p) => p.organizationId === organizationId);
	return projects.length === 1
		? `/settings?projectId=${projects[0].id}`
		: organizationHref('/settings', organizationId);
}

class OrganizationContext {
	active = $derived(isOrganizationUrl(page.url));

	organizationId = $derived.by(() => {
		if (!this.active) return null;
		const value = Number(page.url.searchParams.get('organizationId'));
		if (
			Number.isInteger(value) &&
			authState.organizations.some((organization) => organization.id === value)
		) {
			return value;
		}
		return authState.organizations[0]?.id ?? null;
	});

	organization = $derived(
		authState.organizations.find((organization) => organization.id === this.organizationId) ?? null
	);

	projects = $derived<Project[]>(
		this.organizationId === null
			? []
			: projectsState.projects.filter((project) => project.organizationId === this.organizationId)
	);

	hasBackendProjects = $derived(
		this.projects.some((project) => isBackendFramework(project.framework))
	);

	canManage = $derived(
		this.organizationId !== null && authState.canManageOrganization(this.organizationId)
	);

	openPagesCount = $state(0);
	downMonitorsCount = $state(0);

	async refreshCounts(organizationId: number) {
		try {
			const response = await api.get(`/organizations/${organizationId}/overview/counts`);
			if (this.organizationId !== organizationId) return;
			this.openPagesCount = response.openPagesCount ?? 0;
			this.downMonitorsCount = response.downMonitorsCount ?? 0;
		} catch {
			return;
		}
	}
}

export const organizationContext = new OrganizationContext();
