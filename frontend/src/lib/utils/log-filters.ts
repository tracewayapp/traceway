import * as m from '$lib/paraglide/messages';
import {
	attributeFiltersEqual,
	formatAttributeFilter,
	keyOperatorOptions,
	parseAttributeFilter,
	readFieldOperator,
	type AttributeFilter
} from './attribute-filters';
import { readFieldFilters } from './field-filters';
import type { FilterApply } from '$lib/components/traceway/filter-bar/fields';
import type { AttributeRules } from '$lib/components/traceway/filter-bar/attributes';

export type LogAttributeScope = 'resource' | 'scope' | 'log';

export type LogAttributeFilter = AttributeFilter & { scope: LogAttributeScope };

export type LogAttributeTarget = { scope: LogAttributeScope; key: string };

// Parse `resource.service.name=backend-service` or `log.method!=Enter`
// (scope.*/log.* likewise; `~=` / `!~=` for substring match, `?=` / `!?=`
// for whether the key is there) into a structured filter. Returns null if
// the input doesn't match the shape. The value is kept verbatim: a filter
// made from a tile whose value ends in whitespace or a newline must still
// match it after a reload.
export function parseLogAttributeFilter(input: string): LogAttributeFilter | null {
	// The layer prefix is taken first, so a key that itself starts with an
	// operator character (`log.~=1` is key `~`) is not split at `log.`.
	const m = input.trimStart().match(/^(resource|scope|log)\.(.+)$/s);
	const filter = m && parseAttributeFilter(m[2]);
	if (!filter) return null;
	return { ...filter, scope: m[1] as LogAttributeScope };
}

export function formatLogAttributeFilter(f: LogAttributeFilter): string {
	return `${f.scope}.${formatAttributeFilter(f)}`;
}

export function formatLogAttributeTarget(t: LogAttributeTarget): string {
	return `${t.scope}.${t.key}`;
}

export function parseLogAttributeTarget(input: string): LogAttributeTarget | null {
	const m = input.match(/^(resource|scope|log)\.(.+)$/s);
	return m ? { scope: m[1] as LogAttributeScope, key: m[2] } : null;
}

export type LogAttributeEntries = {
	// Display key -> value, for the attributes grid.
	attributes: Record<string, string>;
	// Display key -> the attribute it shows, for filters and charts.
	targets: Map<string, LogAttributeTarget>;
};

type LogAttributeLayers = {
	resourceAttributes?: Record<string, string> | null;
	scopeAttributes?: Record<string, string> | null;
	logAttributes?: Record<string, string> | null;
};

// Resource and scope attributes are shown prefixed `resource.` / `scope.`,
// log attributes as they are. A log attribute whose own key starts with
// `resource.` or `scope.` is shown as `log.<key>`, so it can neither be
// mistaken for nor collide with an attribute of the other layers.
export function logAttributeEntries(log: LogAttributeLayers): LogAttributeEntries {
	const attributes: Record<string, string> = {};
	const targets = new Map<string, LogAttributeTarget>();
	const push = (
		m: Record<string, string> | null | undefined,
		scope: LogAttributeScope,
		display: (key: string) => string
	) => {
		if (!m) return;
		for (const [key, value] of Object.entries(m)) {
			const shown = display(key);
			attributes[shown] = value;
			targets.set(shown, { scope, key });
		}
	};
	push(log.resourceAttributes, 'resource', (k) => `resource.${k}`);
	push(log.scopeAttributes, 'scope', (k) => `scope.${k}`);
	push(log.logAttributes, 'log', (k) =>
		k.startsWith('resource.') || k.startsWith('scope.') ? `log.${k}` : k
	);
	return { attributes, targets };
}

export function sameFilterTarget(
	a: Pick<LogAttributeFilter, 'scope' | 'key' | 'value'>,
	b: Pick<LogAttributeFilter, 'scope' | 'key' | 'value'>
): boolean {
	return a.scope === b.scope && a.key === b.key && a.value === b.value;
}

export function filtersEqual(a: LogAttributeFilter, b: LogAttributeFilter): boolean {
	return a.scope === b.scope && attributeFiltersEqual(a, b);
}

// The filter bar edits flat keys (`resource.service.name`); the logs page keeps the scope apart.
export function toFlatLogFilter(f: LogAttributeFilter): AttributeFilter {
	return {
		key: formatLogAttributeTarget(f),
		value: f.value,
		exclude: f.exclude,
		contains: f.contains,
		exists: f.exists
	};
}

export function fromFlatLogFilter(f: AttributeFilter): LogAttributeFilter[] {
	const target = parseLogAttributeTarget(f.key);
	return target ? [{ ...f, ...target }] : [];
}

// The fields a log search can filter more than once, and whether each takes "contains".
const LOG_REPEATED_FIELDS = {
	serviceName: true,
	scopeName: true,
	traceId: false,
	spanId: false,
	body: false
};

function readOperators(params: URLSearchParams) {
	return {
		serviceOp: (params.get('service') && readFieldOperator(params.get('serviceOp'), true)) || '',
		scopeOp: (params.get('scopeName') && readFieldOperator(params.get('scopeOp'), true)) || '',
		traceIdOp: (params.get('traceId') && readFieldOperator(params.get('traceIdOp'))) || '',
		spanIdOp: (params.get('spanId') && readFieldOperator(params.get('spanIdOp'))) || '',
		bodyOp: (params.get('body') && readFieldOperator(params.get('bodyOp'))) || ''
	};
}

export function readLogSearchFilters(params: URLSearchParams) {
	const minSev = Number(params.get('minSeverity') || '0');
	const attrs: LogAttributeFilter[] = [];
	for (const raw of params.getAll('attr')) {
		const parsed = parseLogAttributeFilter(raw);
		if (parsed) attrs.push(parsed);
	}
	return {
		search: params.get('search') || '',
		searchType: params.get('searchType') || 'body',
		minSeverity: Number.isFinite(minSev) ? minSev : 0,
		serviceName: params.get('service') || '',
		operators: readOperators(params),
		traceId: params.get('traceId') || '',
		spanId: params.get('spanId') || '',
		scopeName: params.get('scopeName') || '',
		body: params.get('body') || '',
		fieldFilters: readFieldFilters(params, LOG_REPEATED_FIELDS),
		attributeFilters: attrs
	};
}

export function logFilterState(filters: ReturnType<typeof readLogSearchFilters>): FilterApply {
	const { search, operators, attributeFilters, fieldFilters, minSeverity, ...values } = filters;
	return {
		search,
		fieldFilters,
		values: { ...values, ...operators, minSeverity: String(minSeverity) },
		attributes: attributeFilters.map(toFlatLogFilter)
	};
}

export const LOG_ATTRIBUTE_RULES: AttributeRules = {
	operators: keyOperatorOptions,
	get hint() {
		return m.log_filter_attr_hint();
	},
	keyPlaceholder: 'resource.service.name',
	valuePlaceholder: 'backend-service',
	value: 'trim-end',
	key: (key) => {
		const target = parseLogAttributeTarget(key);
		return target && target.key.trim()
			? formatLogAttributeTarget(target)
			: { error: m.log_filter_attr_key_prefix_required() };
	}
};
