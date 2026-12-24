// Use the table endpoint and project scope so suggestions follow the same access rules as rows.
import { api } from '$lib/api';
import { projectsState } from '$lib/state/projects.svelte';
import type { Suggestions } from './query';
export async function fetchSuggestions(
	path: string,
	filters: object,
	suggest: Parameters<Suggestions>[1],
	signal: AbortSignal
) {
	const projectId = projectsState.currentProjectId;
	if (!projectId) return [];
	return postSuggestions(path, filters, suggest, { projectId, signal });
}

// Organization pages read every project their endpoint gives the caller access to.
export function fetchOrganizationSuggestions(
	path: string,
	filters: object,
	suggest: Parameters<Suggestions>[1],
	signal: AbortSignal
) {
	return postSuggestions(path, filters, suggest, { signal });
}

async function postSuggestions(
	path: string,
	filters: object,
	suggest: Parameters<Suggestions>[1],
	options: { projectId?: string; signal: AbortSignal }
) {
	const response = await api.post(
		path,
		{ ...filters, suggest, pagination: { page: 1, pageSize: 1 } },
		options
	);
	if (!Array.isArray(response.suggestions)) throw new Error('Invalid suggestions response');
	return response.suggestions as string[];
}
