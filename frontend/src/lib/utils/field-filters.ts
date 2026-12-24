import {
	filterOperator,
	formatAttributeFilter,
	operatorFlags,
	parseAttributeFilter,
	readFieldOperator,
	type FilterOperator
} from './attribute-filters';

// One more condition on a built-in field that already has one. `op` is left out for "is".
export type FieldFilter = { key: string; op?: FilterOperator; value: string };

export const FIELD_FILTER_PARAM = 'field';

// The server takes at most this many in one search.
const MAX_FIELD_FILTERS = 20;

// `keys` names the fields a page can repeat, and whether each takes "contains".
export function readFieldFilters(
	params: URLSearchParams,
	keys: Readonly<Record<string, boolean>>
): FieldFilter[] {
	return params
		.getAll(FIELD_FILTER_PARAM)
		.flatMap((raw): FieldFilter[] => {
			const parsed = parseAttributeFilter(raw);
			if (!parsed?.value || !Object.hasOwn(keys, parsed.key)) return [];
			const written = filterOperator(parsed);
			const op = readFieldOperator(written, keys[parsed.key]);
			if (!op && written !== '=') return [];
			return [{ key: parsed.key, value: parsed.value, ...(op && { op }) }];
		})
		.slice(0, MAX_FIELD_FILTERS);
}

export function fieldFilterParams(filters: readonly FieldFilter[]): string[] {
	return filters.map(({ key, op, value }) =>
		formatAttributeFilter({ key, value, ...operatorFlags(op ?? '=') })
	);
}

// `names` maps a field's key in the bar to its name in the request, where they differ.
export function fieldFilterBody(
	filters: readonly FieldFilter[],
	names: Readonly<Record<string, string>> = {}
) {
	return filters.map(({ key, op, value }) => ({ field: names[key] ?? key, op: op ?? '=', value }));
}
