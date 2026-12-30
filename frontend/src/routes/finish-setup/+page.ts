import { redirect } from '@sveltejs/kit';
import { authState } from '$lib/state/auth.svelte';
import { projectsState } from '$lib/state/projects.svelte';
import type { PageLoad } from './$types';

export const ssr = false;

export const load: PageLoad = async ({ parent }) => {
	if ((await parent()).accountUnavailable || !authState.isAuthenticated) return {};
	if (authState.organizations.length === 0) return {};
	throw redirect(302, projectsState.projects.length === 0 ? '/setup' : '/');
};
