// Lists without a URL codec share ordered chips. Persist only stable keys,
// operators and values. Opening a saved filter must never navigate to a
// different project, dashboard, service or endpoint.
import * as m from '$lib/paraglide/messages';
import { isExistenceOperator, operatorOption } from '$lib/utils/attribute-filters';
import type { FilterField } from './fields';
import {
	asQuery,
	chipLabel,
	chipValue,
	inPreviousOrder,
	ordered,
	sameChip,
	type Chip,
	type Schema
} from './query';

export function savedChipQuery(chips: readonly Chip[]) {
	const params = new URLSearchParams();
	for (const { kind, key, value, op } of chips)
		params.append('chip', JSON.stringify({ kind, key, value, op }));
	return params.toString();
}

function readSavedChips(query: string): Chip[] {
	try {
		const chips = new URLSearchParams(query).getAll('chip').map((raw) => JSON.parse(raw));
		if (
			chips.every(
				(c) =>
					c &&
					['text', 'field', 'attr'].includes(c.kind) &&
					typeof c.key === 'string' &&
					typeof c.value === 'string' &&
					(c.op === undefined || typeof c.op === 'string')
			)
		)
			return chips;
	} catch {
		/* Treat corrupt entries as unavailable, never as a request to clear the bar. */
	}
	return [];
}

export function restoreSavedChips(query: string, schema: Schema) {
	const chips = readSavedChips(query);
	if (!chips.length) return m.shell_saved_filters_incompatible();
	const result = asQuery(chips, schema, {}, true);
	if (typeof result === 'string') return result;
	// A renamed option could now match a different ID. Reject a lossy restore.
	const actual = ordered(result, schema.fields, chips);
	if (actual.length !== chips.length || actual.some((c, i) => !sameChip(c, chips[i])))
		return m.shell_saved_filters_incompatible();
	return { result, chips };
}

// Logs and Spans already store the values in their URLs. Index repeated
// attributes by their URL position so identical keys can occur more than once.
function orderKeys(chips: readonly Chip[]) {
	let attr = 0;
	return chips.map((chip) => (chip.kind === 'attr' ? 'attr' + attr++ : chip.key));
}

// A row action can add or remove a condition outside the editor. Resolve
// the order against the current query before encoding its positions.
export function resolveFilterOrder(defaults: Chip[], previous: readonly Chip[]) {
	const chips = inPreviousOrder(defaults, previous);
	if (chips.every((c, i) => c === defaults[i])) return { chips, filterOrder: null };
	const keys = orderKeys(defaults);
	const byChip = new Map(defaults.map((chip, i) => [chip, keys[i]]));
	return { chips, filterOrder: chips.map((chip) => byChip.get(chip)).join(',') };
}

export function readFilterOrder(defaults: Chip[], value: string | null) {
	if (!value) return defaults;
	const keys = orderKeys(defaults);
	const requested = value.split(',');
	if (requested.length !== keys.length || new Set(requested).size !== keys.length) return defaults;
	const byKey = new Map(keys.map((key, i) => [key, defaults[i]]));
	if (!requested.every((key) => byKey.has(key))) return defaults;
	return requested.map((key) => byKey.get(key)!);
}

export function describeChip(c: Chip, fields: readonly FilterField[]) {
	const name = chipLabel(c, fields);
	const value = chipValue(c, fields);
	if (!c.op || c.op === '=') return name + ': ' + value;
	return name + ' ' + operatorOption(c.op).pill + (isExistenceOperator(c.op) ? '' : ' ' + value);
}

export function describeChips(query: string, fields: readonly FilterField[]) {
	return readSavedChips(query).map((chip) => describeChip(chip, fields));
}
