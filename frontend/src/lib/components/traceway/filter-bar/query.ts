// Page-specific query parameters lose the order in which the user added filters. Keep that order separately.
import * as m from '$lib/paraglide/messages';
import { filterOperator, type FilterOperator } from '$lib/utils/attribute-filters';
import {
	clearedValues,
	fieldError,
	fieldValueLabel,
	fieldOperator,
	isFieldSet,
	type AttributeConfig,
	type FilterApply,
	type FilterField,
	type FilterOption
} from './fields';

export type Target = { kind: 'text' | 'field' | 'attr'; key: string; op?: FilterOperator };
export type Chip = Target & { value: string };
export type Schema = {
	fields: readonly FilterField[];
	attributes?: AttributeConfig;
	showSearch: boolean;
};
export type Suggestions = (
	prefix: FilterApply,
	target: { key?: string; field?: string; search: string },
	signal: AbortSignal
) => Promise<string[]>;
export const textTarget: Target = { kind: 'text', key: 'text' };
export function normalize(value: string) {
	return value.trim().toLowerCase().replace(/ё/g, 'е');
}
export function same(a: Target, b: Target) {
	return a.kind === b.kind && a.key === b.key;
}
export function sameChip(a: Chip, b: Chip) {
	return same(a, b) && a.op === b.op && a.value === b.value;
}
export function findField(fields: readonly FilterField[], name: string) {
	const key = normalize(name);
	return (
		fields.find((f) => normalize(f.key) === key || (f.alias && normalize(f.alias) === key)) ||
		fields.find((f) => normalize(f.label) === key)
	);
}
export function lookup(options: readonly FilterOption[], value: string) {
	return (
		options.find((o) => o.value === value) ??
		options.find(
			(o) => normalize(o.label) === normalize(value) || normalize(o.value) === normalize(value)
		)
	);
}
export function chipLabel(t: Target, fields: readonly FilterField[]) {
	if (t.kind === 'text') return m.shell_filter_text();
	if (t.kind === 'attr') return t.key;
	return fields.find((f) => f.key === t.key)?.label ?? t.key;
}

export function chipValue(
	chip: Chip,
	fields: readonly FilterField[],
	options: Record<string, FilterOption[]> = {}
) {
	const field = chip.kind === 'field' ? fields.find((f) => f.key === chip.key) : undefined;
	if (!field) return chip.value || '""';
	if (field.kind === 'select')
		return lookup(options[field.key] ?? field.options, chip.value)?.label ?? chip.value;
	if (field.kind === 'range') {
		const [min, max] = chip.value.split('..');
		return fieldValueLabel(field, { [field.minKey]: min, [field.maxKey]: max });
	}
	return chip.value.trim();
}

export function ordered(
	state: FilterApply,
	fields: readonly FilterField[],
	previous: readonly Chip[] = []
) {
	const all: Chip[] = [];
	for (const f of fields) {
		if (!isFieldSet(f, state.values)) continue;
		const value =
			f.kind === 'range'
				? (state.values[f.minKey] || '') + '..' + (state.values[f.maxKey] || '')
				: state.values[f.key];
		const op = fieldOperator(f, state.values);
		all.push({ kind: 'field', key: f.key, value, ...(op && { op }) });
	}
	for (const a of state.attributes)
		all.push({ kind: 'attr', key: a.key, value: a.value, op: filterOperator(a) });
	if (state.search) all.push({ ...textTarget, value: state.search });
	return inPreviousOrder(all, previous);
}

export function inPreviousOrder(chips: Chip[], previous: readonly Chip[]) {
	if (!previous.length) return chips;
	const all = [...chips];
	const result: Chip[] = [];
	for (const old of previous) {
		const i = all.findIndex((c) => (c.kind === 'attr' ? sameChip(c, old) : same(c, old)));
		if (i >= 0) result.push(...all.splice(i, 1));
	}
	return result.concat(all);
}

export function asQuery(
	chips: readonly Chip[],
	schema: Schema,
	options: Record<string, FilterOption[]> = {},
	// Stored chips were normalized when they were typed. A value taken from a row may end in a space.
	stored = false
): FilterApply | string {
	const { fields, attributes, showSearch } = schema;
	const result: FilterApply = { search: '', values: clearedValues(fields, {}), attributes: [] };
	const seen = new Set<string>();
	for (const c of chips) {
		if (c.kind === 'attr') {
			if (!c.op || !attributes || !attributes.operators.some((o) => o.value === c.op))
				return m.shell_filter_invalid();
			const parsed = attributes.parse(c.key, c.value, c.op, result.attributes, null);
			if (typeof parsed === 'string') return parsed;
			// A log row can carry meaningful trailing spaces, even when typed values are trimmed.
			const original = attributes.filters.find(
				(a) => a.key === c.key && a.value === c.value && filterOperator(a) === c.op
			);
			result.attributes.push(
				original ?? (stored && !parsed.exists ? { ...parsed, value: c.value } : parsed)
			);
			continue;
		}
		if (seen.has(c.kind + c.key)) return m.shell_filter_attr_error_duplicate();
		seen.add(c.kind + c.key);
		if (c.kind === 'text') {
			if (!showSearch || c.key !== 'text') return m.shell_filter_invalid();
			result.search = c.value.trim();
			continue;
		}
		const f = fields.find((f) => f.key === c.key);
		if (!f) return m.shell_filter_invalid();
		if (c.op && c.op !== '=') {
			if (!f.comparison?.operators.some((o) => o.value === c.op)) return m.shell_filter_invalid();
			if (!c.value.trim()) return m.shell_filter_attr_error_empty_value();
			result.values[f.comparison.key] = c.op;
		}
		if (f.kind === 'range') {
			const [min, max, ...extra] = c.value.split('..');
			if (
				extra.length ||
				(!min && !max) ||
				[min, max].some((s) => s && !/^\d+(\.\d+)?$/.test(s)) ||
				(min && max && +min > +max)
			)
				return m.shell_filter_range_hint();
			result.values[f.minKey] = min || '';
			result.values[f.maxKey] = max || '';
		} else if (f.kind === 'select') {
			const opt = lookup(options[f.key] ?? f.options, c.value);
			if (
				!opt &&
				f.options.length &&
				!f.loadOptions &&
				!f.searchable &&
				!f.remote &&
				c.value !== f.emptyValue
			)
				return m.shell_filter_invalid();
			result.values[f.key] = opt?.value ?? c.value;
		} else {
			result.values[f.key] = c.value;
			const err = fieldError(f, result.values);
			if (err) return err;
		}
	}
	return result;
}

const quote = (v: string) => (/[\s"\\]/.test(v) || !v ? JSON.stringify(v) : v);
export function rawQuery(chips: readonly Chip[]) {
	return chips
		.map((c) =>
			c.kind === 'attr'
				? '@' +
					(/[=~!?]/.test(c.key) ? JSON.stringify(c.key) : quote(c.key)) +
					c.op +
					quote(c.value)
				: c.key + (c.op ?? ':') + quote(c.value)
		)
		.join(' ');
}
export function unquote(s: string) {
	if (s.startsWith('"') && s.endsWith('"')) {
		try {
			return JSON.parse(s) as string;
		} catch {
			return s;
		}
	}
	return s;
}
export function fieldExpression(input: string) {
	const pair = input.match(/^([^:"=]+?)(:|!=|!~=|~=|!\?=|\?=|=)(.*)$/s);
	if (!pair) return;
	return {
		key: pair[1].trim(),
		op: (pair[2] === ':' ? '=' : pair[2]) as FilterOperator,
		colon: pair[2] === ':',
		value: pair[3]
	};
}
export function parseRaw(input: string, schema: Schema): Chip[] | string {
	const out: Chip[] = [];
	const parts = input.match(/(?:[^\s"]|"(?:\\.|[^"\\])*")+/g) ?? [];
	if (parts.join('').replace(/\s/g, '') !== input.replace(/\s/g, ''))
		return m.shell_filter_invalid();
	for (const p of parts) {
		const attr = p.match(/^@("(?:\\.|[^"\\])*"|.+?)(!~=|!\?=|~=|\?=|!=|=)(.*)$/s);
		if (attr) {
			out.push({
				kind: 'attr',
				key: unquote(attr[1]),
				op: attr[2] as FilterOperator,
				value: unquote(attr[3])
			});
			continue;
		}
		const pair = fieldExpression(p);
		const field = pair && findField(schema.fields, pair.key);
		if (pair && field) {
			if (pair.op !== '=' && !field.comparison?.operators.some((o) => o.value === pair.op))
				return m.shell_filter_invalid();
			out.push({
				kind: 'field',
				key: field.key,
				value: unquote(pair.value),
				...(pair.op !== '=' && { op: pair.op })
			});
		} else if (p.startsWith('text:')) out.push({ ...textTarget, value: unquote(p.slice(5)) });
		else if (out.at(-1)?.kind === 'text') out[out.length - 1].value += ' ' + unquote(p);
		else out.push({ ...textTarget, value: unquote(p) });
	}
	return out;
}
