// Remember the last applied query, and a few before it, for each user, project and page.
import { sameChip, type Chip } from './query';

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

function isChipList(chips: unknown): chips is Chip[] {
	return (
		Array.isArray(chips) &&
		chips.every(
			(c) =>
				c &&
				['text', 'field', 'attr'].includes(c.kind) &&
				typeof c.key === 'string' &&
				typeof c.value === 'string' &&
				(c.kind !== 'attr' || typeof c.op === 'string')
		)
	);
}

export function readChips(key: string | null): Chip[] {
	if (!key) return [];
	try {
		const chips: unknown = JSON.parse(localStorage.getItem(key) ?? '[]');
		if (isChipList(chips)) return chips;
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

const RECENT_LIMIT = 5;
const recentKey = (key: string) => key.replace('traceway:filters:', 'traceway:recent-filters:');

export function readRecent(key: string | null): Chip[][] {
	if (!key) return [];
	try {
		const lists: unknown = JSON.parse(localStorage.getItem(recentKey(key)) ?? '[]');
		if (Array.isArray(lists)) return lists.filter(isChipList).filter((list) => list.length > 0);
	} catch {
		/* Storage may be disabled in an embedded or private window. */
	}
	return [];
}

const includesAll = (list: Chip[], part: Chip[]) =>
	part.every((c) => list.some((other) => sameChip(other, c)));

// A query is built one filter at a time, so keep the longest of the steps, not each of them.
export function rememberRecent(key: string | null, chips: Chip[]): Chip[][] {
	const recent = readRecent(key);
	if (!key || !chips.length || (recent.length && includesAll(recent[0], chips))) return recent;
	const next = [chips, ...recent.filter((list) => !includesAll(chips, list))].slice(
		0,
		RECENT_LIMIT
	);
	try {
		localStorage.setItem(recentKey(key), JSON.stringify(next));
	} catch {
		/* A full store must not prevent a search. */
	}
	return next;
}
