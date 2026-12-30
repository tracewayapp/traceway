import type { UserOrganizationResponse } from '$lib/state/auth.svelte';
import type { Project } from '$lib/state/projects.svelte';
import { dashboardStorage } from './dashboard-embed';

export const PROJECTS_CACHE_KEY = 'PROJECTS_CACHE_V2';
export const ORGANIZATIONS_CACHE_KEY = 'USER_ORGANIZATIONS';

const roles = new Set(['owner', 'admin', 'user', 'readonly']);

export function isOrganizationList(value: unknown): value is UserOrganizationResponse[] {
	return (
		Array.isArray(value) &&
		value.every(
			(org) =>
				Number.isSafeInteger(org?.id) &&
				org.id > 0 &&
				typeof org.name === 'string' &&
				roles.has(org.role) &&
				typeof org.timezone === 'string'
		)
	);
}

export function isProjectList(value: unknown): value is Project[] {
	return (
		Array.isArray(value) &&
		value.every(
			(project) =>
				typeof project?.id === 'string' &&
				project.id.length > 0 &&
				typeof project.name === 'string' &&
				typeof project.framework === 'string' &&
				(project.organizationId === null ||
					(Number.isSafeInteger(project.organizationId) && project.organizationId > 0)) &&
				(project.role === undefined || roles.has(project.role))
		)
	);
}

// A partial list can change the landing page or hide a membership. Discard it as a unit.
export function readCachedList<T>(
	key: string,
	valid: (value: unknown) => value is T[]
): T[] | null {
	try {
		const raw = dashboardStorage()?.getItem(key);
		if (!raw) return null;
		const value: unknown = JSON.parse(raw);
		return valid(value) ? value : null;
	} catch {
		return null;
	}
}

export function writeCachedValue(key: string, value: string | null) {
	try {
		if (value === null) dashboardStorage()?.removeItem(key);
		else dashboardStorage()?.setItem(key, value);
	} catch {
		// The dashboard can use the account in memory even when browser storage is full.
	}
}
