import * as m from '$lib/paraglide/messages';
import {
	exactOperatorOptions,
	operatorOptions,
	type AttributeFilter,
	type FilterOperator,
	type OperatorOption
} from '$lib/utils/attribute-filters';
import type { FieldFilter } from '$lib/utils/field-filters';

export type FilterOption = {
	value: string;
	label: string;
	count?: number;
	// A dot in this colour beside the label (log levels).
	color?: string;
	// Classes for the option's label wherever it is shown (HTTP method colours).
	class?: string;
};

type FieldBase = {
	// Values narrowed by the preceding chips, loaded through the page’s suggestion callback.
	remote?: boolean;
	alias?: string;
	// Keep existing chips editable without suggesting the field or its values for new chips.
	hideFromSuggestions?: boolean;
	// A field with operators can be filtered more than once ("is not a", "is not b"). The first
	// filter is kept in the page's values, the others in `FilterApply.fieldFilters`.
	comparison?: { key: string; operators: readonly OperatorOption[] };
	// How a field with one fixed comparison reads in a pill, "is" when left out.
	operatorWord?: string;
	// Suggest this field's values while no field is chosen yet, so typing "pay" offers a service.
	suggestInSearch?: boolean;
	key: string;
	label: string;
	// Help text shown while entering a value.
	hint?: string;
	mono?: boolean;
};

export type SelectField = FieldBase & {
	kind: 'select';
	options: readonly FilterOption[];
	// The value that means "no filter". Pages that keep `all` in the URL pass it here.
	emptyValue?: string;
	// What the field reads as while unset, such as "All services".
	anyLabel?: string;
	// Compatibility hint for the original quick-select controls.
	inSearch?: boolean;
	// The unset value still narrows the list (On-call shows active pages), so a pill names it.
	narrowsByDefault?: boolean;
	// Options scoped to the current time range, such as dashboard releases and instances.
	loadOptions?: () => Promise<FilterOption[]>;
	// Allow a query to specify a value missing from the current options.
	searchable?: boolean;
};

export function valueOptions(values: readonly string[]): FilterOption[] {
	return values.map((value) => ({ value, label: value }));
}

export type RangeField = FieldBase & {
	kind: 'range';
	minKey: string;
	maxKey: string;
	unit: string;
};

export type TextField = FieldBase & {
	kind: 'text';
	examples?: readonly string[];
	placeholder?: string;
	// For values that hold newlines (a whole log message), which a one-line input drops.
	multiline?: boolean;
	// An error message for a value the backend would refuse, shown once, under the field.
	validate?: (value: string) => string | null;
};

export type FilterField = SelectField | RangeField | TextField;

export type FilterValues = Record<string, string>;

export function comparison(key: string, contains = false) {
	return { key, operators: contains ? operatorOptions : exactOperatorOptions };
}

export function fieldOperator(field: FilterField, values: FilterValues) {
	const config = field.comparison;
	if (!config) return undefined;
	return config.operators.find((o) => o.value === values[config.key] && o.value !== '=')?.value;
}

export type AttributeSuggestions = (
	filters: readonly AttributeFilter[],
	key: string,
	search: string,
	signal: AbortSignal
) => Promise<string[]>;

export type AttributeConfig = {
	filters: readonly AttributeFilter[];
	operators: readonly OperatorOption[];
	// Explain how this page interprets attributes.
	hint?: string;
	keyPlaceholder?: string;
	valuePlaceholder?: string;
	// Suggestions for the key box, and for the value box once a key is typed.
	keys?: readonly string[];
	loadValues?: (key: string) => Promise<string[]>;
	suggest?: AttributeSuggestions;
	// One result can carry several values of a key (a session holds many events), so two
	// different values do not contradict each other.
	severalValues?: boolean;
	// Returns the filter to keep, or the error to show in the editor.
	parse: (
		key: string,
		value: string,
		operator: FilterOperator,
		existing: AttributeFilter[],
		editIndex: number | null
	) => AttributeFilter | string;
};

export type FilterApply = {
	search: string;
	values: FilterValues;
	attributes: AttributeFilter[];
	fieldFilters?: FieldFilter[];
};

const empty = (field: SelectField) => field.emptyValue ?? '';

// A label as it reads inside a sentence: "Service" becomes "service", but an acronym keeps
// its capitals ("OS", "SLI kind", "Trace ID" as "trace ID").
export function labelInSentence(label: string): string {
	return /^[A-Z]{2}/.test(label) ? label : label.charAt(0).toLowerCase() + label.slice(1);
}

export function anyLabelOf(field: FilterField): string {
	return (
		(field.kind === 'select' && field.anyLabel) ||
		m.shell_filter_any_label({ label: labelInSentence(field.label) })
	);
}

export function isFieldSet(field: FilterField, values: FilterValues): boolean {
	if (field.kind === 'range') {
		return !!values[field.minKey]?.trim() || !!values[field.maxKey]?.trim();
	}
	if (field.kind === 'select') {
		const v = values[field.key] ?? '';
		return v !== '' && v !== empty(field);
	}
	return !!values[field.key]?.trim();
}

export function fieldValueLabel(field: FilterField, values: FilterValues): string {
	if (!isFieldSet(field, values)) return '';
	if (field.kind === 'select') {
		const v = values[field.key];
		return field.options.find((o) => o.value === v)?.label ?? v;
	}
	if (field.kind === 'range') {
		const min = values[field.minKey]?.trim();
		const max = values[field.maxKey]?.trim();
		return `${min && max ? `${min}–${max}` : min || max} ${field.unit}`;
	}
	return values[field.key].trim();
}

export function namedDefault(field: FilterField): string | null {
	return field.kind === 'select' && field.narrowsByDefault ? (field.anyLabel ?? null) : null;
}

export function isSearchField(field: FilterField): boolean {
	return field.kind === 'select' && !!field.inSearch;
}

export function clearedField(field: FilterField, values: FilterValues): FilterValues {
	if (field.comparison) values = { ...values, [field.comparison.key]: '' };
	if (field.kind === 'range') return { ...values, [field.minKey]: '', [field.maxKey]: '' };
	if (field.kind === 'select') return { ...values, [field.key]: empty(field) };
	return { ...values, [field.key]: '' };
}

export function clearedValues(fields: readonly FilterField[], values: FilterValues): FilterValues {
	return fields.reduce((acc, field) => clearedField(field, acc), { ...values });
}

function fieldKeys(field: FilterField): string[] {
	if (field.comparison) return [field.key, field.comparison.key];
	return field.kind === 'range' ? [field.minKey, field.maxKey] : [field.key];
}

export function valuesEqual(
	fields: readonly FilterField[],
	a: FilterValues,
	b: FilterValues
): boolean {
	return fields.every((field) =>
		fieldKeys(field).every((k) => (a[k] ?? '').trim() === (b[k] ?? '').trim())
	);
}

export function activeCount(
	fields: readonly FilterField[],
	values: FilterValues,
	attributes: readonly AttributeFilter[] = []
): number {
	return fields.filter((f) => isFieldSet(f, values)).length + attributes.length;
}

export function fieldError(field: FilterField, values: FilterValues): string | null {
	if (field.kind !== 'text' || !field.validate) return null;
	const v = values[field.key]?.trim() ?? '';
	return v ? field.validate(v) : null;
}
