import { browser } from '$app/environment';
import { api } from '$lib/api';
import { authState } from '$lib/state/auth.svelte';
import { projectsState } from '$lib/state/projects.svelte';
import { isOrganizationList, isProjectList } from '$lib/utils/dashboard-cache';
import { embedPage } from '$lib/utils/dashboard-embed';
import { isPublicPath } from './public-paths';
import type { LayoutLoad } from './$types';

export const ssr = false;
export const prerender = true;

export const load: LayoutLoad = async ({ url }) => {
	if (!browser || url.pathname === embedPage) return {};
	const projectId = url.searchParams.get('projectId');
	if (projectId) projectsState.selectProject(projectId);

	const token = authState.token;
	if (!token) return {};
	if (isPublicPath(url.pathname) && !['/register', '/finish-setup'].includes(url.pathname)) {
		return {};
	}

	// Entering setup can mint a token. Only a successful server response confirms zero projects.
	const hasProjects = projectsState.projects.length > 0;
	if (hasProjects && authState.organizations.length > 0) return {};
	if (!hasProjects && projectsState.loaded && !projectsState.error) return {};

	try {
		const bundle = await api.get('/me/login-bundle');
		if (authState.token !== token) return {};
		const organizations = bundle.organizations === null ? [] : bundle.organizations;
		if (!isProjectList(bundle.projects) || !isOrganizationList(organizations)) {
			return { accountUnavailable: true };
		}
		authState.setUser(bundle.user);
		authState.setOrganizations(organizations);
		projectsState.setProjects(bundle.projects);
		return { accountRecovered: true };
	} catch {
		return { accountUnavailable: authState.token === token };
	}
};
