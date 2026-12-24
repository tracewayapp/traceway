// Remember only the last applied query for each user, project and page.
import type { Chip } from './query';

export function queryKey(
	url: URL,
	user: number | undefined,
	project: string | null,
	section: string
) {
	const org = url.pathname.startsWith('/organization');
	const scope = org
		? url.searchParams.get('organizationId')
		: project || url.searchParams.get('projectId');
	return user && scope
		? 'traceway:filters:v1:' + JSON.stringify([user, scope, url.pathname, section])
		: null;
}

export function canRestore(url: URL) {
	const view = [
		'projectId',
		'organizationId',
		'tab',
		'preset',
		'from',
		'to',
		'depth',
		'dashboardId'
	];
	// A service's profile page always names its profile type. Elsewhere `type` is a filter.
	if (url.pathname.startsWith('/profiles/')) view.push('type');
	return [...url.searchParams.keys()].every((k) => view.includes(k));
}

export function readChips(key: string | null): Chip[] {
	if (!key) return [];
	try {
		const chips: unknown = JSON.parse(localStorage.getItem(key) ?? '[]');
		if (
			Array.isArray(chips) &&
			chips.every(
				(c) =>
					c &&
					['text', 'field', 'attr'].includes(c.kind) &&
					typeof c.key === 'string' &&
					typeof c.value === 'string' &&
					(c.kind !== 'attr' || typeof c.op === 'string')
			)
		)
			return chips;
	} catch {
		/* Storage may be disabled in an embedded or private window. */
	}
	return [];
}
export function rememberChips(key: string | null, chips: Chip[]) {
	if (!key) return;
	try {
		if (chips.length) localStorage.setItem(key, JSON.stringify(chips));
		else localStorage.removeItem(key);
	} catch {
		/* A full store must not prevent a search. */
	}
}
