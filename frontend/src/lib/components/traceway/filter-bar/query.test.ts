// Check that queries survive round trips through chips, raw text, page state and browser storage.
import { it, expect, afterEach } from 'vitest';
import { keyOperatorOptions, operatorFlags } from '$lib/utils/attribute-filters';
import { comparison } from './fields';
import { attributeConfig } from './attributes';
import { asQuery, rawQuery, parseRaw, ordered, type Chip, type Schema } from './query';
import { canRestore, queryKey, readChips, rememberChips } from './query-memory';
const schema: Schema = {
	showSearch: true,
	fields: [
		{
			kind: 'select',
			key: 'status',
			label: 'Status',
			options: [{ label: 'In progress', value: '16' }]
		},
		{
			kind: 'range',
			key: 'duration',
			label: 'Duration',
			minKey: 'minMs',
			maxKey: 'maxMs',
			unit: 'ms'
		}
	],
	attributes: attributeConfig([], { operators: keyOperatorOptions, value: 'as-typed' })
};
afterEach(() => localStorage.clear());
it('round trips a quoted query and preserves the actual order and IDs', () => {
	const chips: Chip[] = [
		{ kind: 'attr', key: 'user.id', op: '!=', value: 'x "y"' },
		{ kind: 'text', key: 'text', value: 'one two' },
		{ kind: 'attr', key: 'foo=bar', op: '~=', value: '\ntext\\' },
		{ kind: 'field', key: 'status', value: '16' },
		{ kind: 'field', key: 'duration', value: '200..450' }
	];
	expect(parseRaw(rawQuery(chips), schema)).toEqual(chips);
	const result = asQuery(chips, schema);
	if (typeof result === 'string') throw new Error(result);
	expect(result.values).toEqual({ status: '16', minMs: '200', maxMs: '450' });
	expect(result.attributes[0]).toMatchObject(operatorFlags('!='));
	expect(ordered(result, schema.fields, chips)).toEqual(chips);
	expect(typeof asQuery([...chips, chips[1]], schema)).toBe('string');
	expect(typeof asQuery([{ kind: 'field', key: 'duration', value: '200..5' }], schema)).toBe(
		'string'
	);
	expect(typeof parseRaw('text:"invalid', schema)).toBe('string');
});
it('uses a distinct key per account, project, section, route and honors explicit links', () => {
	const url = new URL('https://example.test/logs?projectId=a');
	const key = queryKey(url, 1, 'a', '');
	expect(canRestore(url)).toBe(true);
	expect(queryKey(url, undefined, 'a', '')).toBeNull();
	expect(queryKey(url, 2, 'a', '')).not.toBe(key);
	expect(queryKey(url, 1, 'a', 'incidents')).not.toBe(key);
	expect(queryKey(new URL('/spans', url), 1, 'a', '')).not.toBe(key);
	url.searchParams.set('projectId', 'b');
	expect(queryKey(url, 1, 'b', '')).not.toBe(key);
	url.searchParams.set('attr', 'foo=bar');
	expect(canRestore(url)).toBe(false);
	const chips: Chip[] = [{ kind: 'text', key: 'text', value: 'timeout' }];
	rememberChips(key, chips);
	expect(readChips(key)).toEqual(chips);
	localStorage.setItem(key!, '{');
	expect(readChips(key)).toEqual([]);
	rememberChips(key, []);
	expect(localStorage.getItem(key!)).toBeNull();
});

it('round trips a field exclusion alongside an attribute with the same name', () => {
	const config: Schema = {
		...schema,
		fields: [
			...schema.fields,
			{
				kind: 'text',
				key: 'serviceName',
				alias: 'service',
				label: '服务',
				comparison: comparison('serviceOp', true)
			}
		]
	};
	const chips = parseRaw('service!="checkout api" @service=other', config);
	if (typeof chips === 'string') throw new Error(chips);
	expect(rawQuery(chips)).toBe('serviceName!="checkout api" @service=other');
	const applied = asQuery(chips, config);
	if (typeof applied === 'string') throw new Error(applied);
	expect(applied.values).toMatchObject({ serviceOp: '!=', serviceName: 'checkout api' });
	expect(ordered(applied, config.fields, chips)).toEqual(chips);
	expect(typeof parseRaw('service?=', config)).toBe('string');
	expect(typeof parseRaw('duration!=1', config)).toBe('string');
});
