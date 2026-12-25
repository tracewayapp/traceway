import * as m from '$lib/paraglide/messages';

export type FilterOperator = '=' | '!=' | '~=' | '!~=' | '?=' | '!?=';

export type OperatorFlags = { exclude: boolean; contains: boolean; exists: boolean };

export type OperatorOption = {
	value: FilterOperator;
	symbol: string;
	label: string;
	// The operator as a pill reads it: "Service is not payments".
	pill: string;
};

const equalityOperators: readonly OperatorOption[] = [
	{
		value: '=',
		symbol: '=',
		get label() {
			return m.attr_op_equals();
		},
		get pill() {
			return m.attr_op_equals_pill();
		}
	},
	{
		value: '!=',
		symbol: '≠',
		get label() {
			return m.attr_op_not_equals();
		},
		get pill() {
			return m.attr_op_not_equals_pill();
		}
	},
	{
		value: '~=',
		symbol: '~',
		get label() {
			return m.attr_op_contains();
		},
		get pill() {
			return m.attr_op_contains_pill();
		}
	},
	{
		value: '!~=',
		symbol: '!~',
		get label() {
			return m.attr_op_not_contains();
		},
		get pill() {
			return m.attr_op_not_contains_pill();
		}
	}
];

const existenceOperators: readonly OperatorOption[] = [
	{
		value: '?=',
		symbol: '∃',
		get label() {
			return m.attr_op_exists();
		},
		get pill() {
			return m.attr_op_exists_pill();
		}
	},
	{
		value: '!?=',
		symbol: '∄',
		get label() {
			return m.attr_op_not_exists();
		},
		get pill() {
			return m.attr_op_not_exists_pill();
		}
	}
];

export const exactOperatorOptions = equalityOperators.filter(
	(o) => o.value === '=' || o.value === '!='
);

export function readFieldOperator(raw: string | null | undefined, contains = false) {
	const operators = contains ? equalityOperators : exactOperatorOptions;
	return operators.find((o) => o.value !== '=' && o.value === raw)?.value;
}

// Sessions and endpoint traces match on values only.
export const operatorOptions: readonly OperatorOption[] = equalityOperators;

// Logs and spans can also be filtered on whether a key is there at all.
export const keyOperatorOptions: readonly OperatorOption[] = [
	...equalityOperators,
	...existenceOperators
];

export function operatorOption(operator: FilterOperator): OperatorOption {
	return keyOperatorOptions.find((o) => o.value === operator) ?? keyOperatorOptions[0];
}

export function isExistenceOperator(operator: FilterOperator): boolean {
	return operator === '?=' || operator === '!?=';
}

export function filterOperator(flags: OperatorFlags): FilterOperator {
	if (flags.exists) return flags.exclude ? '!?=' : '?=';
	if (flags.contains) return flags.exclude ? '!~=' : '~=';
	return flags.exclude ? '!=' : '=';
}

export function operatorFlags(operator: FilterOperator): OperatorFlags {
	return {
		exclude: operator.startsWith('!'),
		contains: operator.includes('~'),
		exists: isExistenceOperator(operator)
	};
}

export type AttributeFilter = OperatorFlags & { key: string; value: string };

const attributeFilterPattern = /^(.+?)(!~=|!\?=|~=|\?=|!=|=)(.*)$/s;

const keyEscapes: Record<string, string> = {
	'%': '%25',
	'=': '%3D',
	'!': '%21',
	'~': '%7E',
	'?': '%3F'
};

// The key of `key<op>value` ends at the first operator, so a key holding `=`,
// or ending in `!`, `~` or `?`, would be split in the wrong place. Those
// characters are percent-escaped in the key (and `%` itself, so decoding is
// unambiguous); every other key reads as it is, old links included.
export function escapeFilterKey(key: string): string {
	const escaped = key.replace(/[%=]/g, (c) => keyEscapes[c]);
	const tail = escaped.match(/[!~?]+$/);
	if (!tail) return escaped;
	return escaped.slice(0, tail.index) + tail[0].replace(/[!~?]/g, (c) => keyEscapes[c]);
}

export function unescapeFilterKey(key: string): string {
	return key.replace(/%(25|3D|21|7E|3F)/gi, (_, hex: string) =>
		String.fromCharCode(parseInt(hex, 16))
	);
}

// `key<op>value` as it appears in `attr=` URL params. The key ends at the
// first operator, so values may contain `=` and newlines. An existence
// filter (`key?=`, `key!?=`) has no value.
export function parseAttributeFilter(input: string): AttributeFilter | null {
	const match = input.match(attributeFilterPattern);
	if (!match || !match[1].trim()) return null;
	const flags = operatorFlags(match[2] as FilterOperator);
	return {
		key: unescapeFilterKey(match[1].trim()),
		value: flags.exists ? '' : match[3],
		...flags
	};
}

export function formatAttributeFilter(f: AttributeFilter): string {
	return `${escapeFilterKey(f.key)}${filterOperator(f)}${f.exists ? '' : f.value}`;
}

export function attributeFiltersEqual(a: AttributeFilter, b: AttributeFilter): boolean {
	return (
		a.key === b.key &&
		filterOperator(a) === filterOperator(b) &&
		(a.exists ? true : a.value === b.value)
	);
}
