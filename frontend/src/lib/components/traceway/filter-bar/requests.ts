// Для подсказок таблица и проект остаются теми же, меняется только проекция ответа.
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
	const response = await api.post(
		path,
		{ ...filters, suggest, pagination: { page: 1, pageSize: 1 } },
		{ projectId, signal }
	);
	if (!Array.isArray(response.suggestions)) throw new Error('Invalid suggestions response');
	return response.suggestions as string[];
}
