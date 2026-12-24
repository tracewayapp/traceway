import * as m from '$lib/paraglide/messages';
import type { FilterField } from '$lib/components/traceway/filter-bar/fields';
import { chipValue, ordered } from '$lib/components/traceway/filter-bar/query';
import {
	describeChip,
	describeChips,
	readFilterOrder
} from '$lib/components/traceway/filter-bar/saved-chips';
import { describeTimeRange } from '$lib/components/traceway/filter-bar/presets';
import { logFilterState, readLogSearchFilters } from './log-filters';
import { spanFilterState, readSpanSearchFilters } from './span-explorer';

export const chipFilterPages = [
	'ai-traces',
	'ai-conversations',
	'ai-users',
	'dashboards',
	'endpoints',
	'endpoint-traces',
	'issues',
	'monitors',
	'monitor-results',
	'post-mortems',
	'notification-history',
	'on-call-pages',
	'profiles',
	'profile-labels',
	'sessions',
	'slos',
	'tasks',
	'visitor-paths'
] as const;

export type ChipFilterPage = (typeof chipFilterPages)[number];
export type ExplorerPage = 'logs' | 'spans';
export type SavedFilterPage = ExplorerPage | ChipFilterPage;

export type SavedFilter = {
	id: number;
	projectId: string;
	ownerId: number | null;
	page: SavedFilterPage;
	name: string;
	query: string;
	createdBy: number | null;
	createdByName: string | null;
	createdAt: string;
	updatedAt: string;
};

export const TIME_PARAMS = ['preset', 'from', 'to'] as const;

// The URL params of each page a saved filter keeps; the backend keeps the same
// lists (savedFilterPageParams in saved_filter.controller.go).
export const SAVED_FILTER_PARAMS: Record<ExplorerPage, readonly string[]> = {
	logs: [
		...TIME_PARAMS,
		'filterOrder',
		'search',
		'searchType',
		'minSeverity',
		'serviceOp',
		'scopeOp',
		'traceIdOp',
		'spanIdOp',
		'bodyOp',
		'service',
		'traceId',
		'spanId',
		'scopeName',
		'body',
		'field',
		'attr',
		'chart',
		'chartView',
		'chartAgg'
	],
	spans: [
		...TIME_PARAMS,
		'filterOrder',
		'name',
		'serviceOp',
		'kindOp',
		'statusOp',
		'traceIdOp',
		'service',
		'kind',
		'status',
		'minMs',
		'maxMs',
		'trace',
		'field',
		'attr',
		'chart',
		'chartView',
		'chartAgg'
	]
};

export function hasTimeRange(query: string): boolean {
	const params = new URLSearchParams(query);
	return TIME_PARAMS.some((p) => params.has(p));
}

// The page's own params in a fixed order (keys sorted, repeated values kept
// in order), so two queries compare equal whatever encoded them.
export function normalizeQuery(
	query: string | URLSearchParams,
	page: SavedFilterPage,
	withTime = true
): string {
	const params = typeof query === 'string' ? new URLSearchParams(query) : query;
	const out = new URLSearchParams();
	const allowed = page === 'logs' || page === 'spans' ? SAVED_FILTER_PARAMS[page] : ['chip'];
	const keys = [...allowed]
		.filter((k) => withTime || !(TIME_PARAMS as readonly string[]).includes(k))
		.sort();
	for (const key of keys) {
		for (const value of params.getAll(key)) {
			if (value === '') continue;
			if (key === 'chip') {
				// Go escapes HTML characters in JSON, browsers do not.
				try {
					out.append(key, JSON.stringify(JSON.parse(value)));
				} catch {
					out.append(key, value);
				}
			} else out.append(key, value);
		}
	}
	return out.toString();
}

// Normalize the saved list once per refresh. For identical queries prefer
// the last explicit selection, even across personal and shared groups.
export function savedFilterMatcher(page: SavedFilterPage, filters: readonly SavedFilter[]) {
	const indexed = filters.map((filter) => ({
		filter,
		query: normalizeQuery(filter.query, page),
		withTime: hasTimeRange(filter.query)
	}));
	const hasTimed = indexed.some((entry) => entry.withTime);
	return (current: string, selectedId?: number | null) => {
		if (!indexed.length) return null;
		const plain = normalizeQuery(current, page, false);
		const timed = hasTimed ? normalizeQuery(current, page) : plain;
		let first: SavedFilter | null = null;
		for (const { filter, query, withTime } of indexed) {
			if (query !== (withTime ? timed : plain)) continue;
			if (filter.id === selectedId) return filter;
			first ??= filter;
		}
		return first;
	};
}

// Preview the saved snapshot using the page's own parser and chip labels.
export function describeSavedFilter(
	query: string,
	page: SavedFilterPage,
	fields: readonly FilterField[],
	searchLabel?: string
): string[] {
	if (page !== 'logs' && page !== 'spans') return describeChips(query, fields, searchLabel);
	const params = new URLSearchParams(query);
	const state =
		page === 'logs'
			? logFilterState(readLogSearchFilters(params))
			: spanFilterState(readSpanSearchFilters(params));
	const chips = readFilterOrder(ordered(state, fields), params.get('filterOrder'));
	const scope =
		page === 'logs' && state.search
			? chips.find((c) => c.kind === 'field' && c.key === 'searchType')
			: undefined;
	const parts: string[] = [];
	for (const chip of chips) {
		if (scope && chip === scope) {
			parts.push(
				m.shell_saved_filters_search_in({ field: chipValue(scope, fields), value: state.search })
			);
		} else if (!scope || chip.kind !== 'text') {
			parts.push(describeChip(chip, fields, searchLabel));
		}
	}

	const chart = params.get('chart');
	const distribution = params.get('chartView') === 'distribution';
	if (page === 'spans' && chart === 'none') parts.push(m.shell_saved_filters_no_chart());
	else if (chart || (page === 'spans' && (distribution || params.has('chartAgg')))) {
		const key =
			page === 'logs' && chart
				? chart
				: chart?.startsWith('attr.')
					? chart.slice(5)
					: m.spans_col_duration();
		parts.push(
			distribution
				? m.shell_saved_filters_distribution({ key })
				: m.shell_saved_filters_chart({ key })
		);
	}
	const preset = params.get('preset');
	if (preset) parts.push(describeTimeRange(preset));
	else if (params.get('from') && params.get('to')) parts.push(m.shell_saved_filters_fixed_range());
	return parts;
}

// A param object as updateUrl takes it, as a query string.
export function toQueryString(
	params: Record<string, string | string[] | null | undefined>
): string {
	const query = new URLSearchParams();
	for (const [key, value] of Object.entries(params)) {
		if (Array.isArray(value)) value.forEach((v) => query.append(key, v));
		else if (value) query.set(key, value);
	}
	return query.toString();
}

// The params to apply a saved filter with: a filter saved without a time
// range keeps the range that is selected.
export function paramsToApply(
	filter: SavedFilter,
	selected: { preset: string | null; from: string; to: string }
): URLSearchParams {
	const params = new URLSearchParams(filter.query);
	if (!hasTimeRange(filter.query)) {
		if (selected.preset) {
			params.set('preset', selected.preset);
		} else {
			params.set('from', selected.from);
			params.set('to', selected.to);
		}
	}
	return params;
}
