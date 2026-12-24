// Check that queries survive round trips through chips, raw text, page state and browser storage.
import { it, expect, afterEach } from 'vitest';
import { keyOperatorOptions, operatorFlags } from '$lib/utils/attribute-filters';
import { comparison } from './fields';
import { attributeConfig } from './attributes';
import {
	describeChips,
	resolveFilterOrder,
	readFilterOrder,
	restoreSavedChips,
	savedChipQuery
} from './saved-chips';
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
	expect(canRestore(new URL('/profiles/api?projectId=a&preset=1h&type=cpu', url))).toBe(true);
	expect(canRestore(new URL('/organization/traces?type=cpu', url))).toBe(false);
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

it('saves the applied order, IDs, empty values and operators independently of the page URL', () => {
	const chips: Chip[] = [
		{ kind: 'attr', key: 'event.name', op: '!=', value: 'page_view' },
		{ kind: 'text', key: 'text', value: '"A&B" <paid> + Москва' },
		{ kind: 'attr', key: 'empty', op: '=', value: '' },
		{ kind: 'field', key: 'status', value: '16' }
	];
	const query = savedChipQuery(chips);
	const restored = restoreSavedChips(query, schema);
	if (typeof restored === 'string') throw Error(restored);
	expect(restored.chips).toEqual(chips);
	expect(restored.result.values.status).toBe('16');
	expect(describeChips(query, schema.fields)).toEqual([
		'event.name is not page_view',
		'Text contains "A&B" <paid> + Москва',
		'empty is ""',
		'Status is In progress'
	]);
	expect(savedChipQuery([])).toBe('');
});

it('keeps interleaved explorer chips including repeated attributes without duplicating values in the URL', () => {
	const defaults: Chip[] = [
		{ kind: 'field', key: 'status', value: '16' },
		{ kind: 'attr', key: 'city', op: '!=', value: 'Kazan' },
		{ kind: 'attr', key: 'city', op: '!=', value: 'Moscow' },
		{ kind: 'text', key: 'text', value: 'payment' }
	];
	const original = [defaults[1], defaults[3], defaults[0], defaults[2]];
	const { filterOrder: param } = resolveFilterOrder(defaults, structuredClone(original));
	expect(param).toBe('attr0,text,status,attr1');
	expect(readFilterOrder(defaults, param)).toEqual(original);
	expect(resolveFilterOrder(defaults, defaults).filterOrder).toBeNull();
	const afterRemoval = resolveFilterOrder(defaults.slice(1), original);
	expect(afterRemoval.filterOrder).toBe('attr0,text,attr1');
	expect(readFilterOrder(defaults.slice(1), afterRemoval.filterOrder)).toEqual([
		defaults[1],
		defaults[3],
		defaults[2]
	]);
	for (const bad of [null, '', 'status', 'text,attr0,status,text', 'attr0,attr1,status,other'])
		expect(readFilterOrder(defaults, bad)).toEqual(defaults);
});

it('rejects stale, corrupt or ambiguous saved chips before replacing a live search', () => {
	for (const query of [
		'chip={',
		'chip=null',
		'chip={}&projectId=other',
		savedChipQuery([{ kind: 'field', key: 'removed', value: '16' }]),
		savedChipQuery([{ kind: 'field', key: 'status', value: 'In progress' }]),
		savedChipQuery([
			{ kind: 'field', key: 'status', value: '16' },
			{ kind: 'field', key: 'duration', value: '2..1' }
		])
	])
		expect(typeof restoreSavedChips(query, schema)).toBe('string');
});

it('gives stored attribute values back as they were, and trims only typed ones', () => {
	const trimming: Schema = {
		...schema,
		attributes: attributeConfig([], { operators: keyOperatorOptions })
	};
	const chips: Chip[] = [{ kind: 'attr', key: 'tenant', op: '=', value: ' api ' }];
	const typed = asQuery(chips, trimming);
	const stored = asQuery(chips, trimming, {}, true);
	if (typeof typed === 'string' || typeof stored === 'string') throw Error();
	expect(typed.attributes[0].value).toBe('api');
	expect(stored.attributes[0].value).toBe(' api ');
	const saved = restoreSavedChips(savedChipQuery(chips), trimming);
	if (typeof saved === 'string') throw Error(saved);
	expect(saved.result.attributes[0].value).toBe(' api ');
});

it('accepts a value outside the known options only for a searchable select', () => {
	const chips: Chip[] = [{ kind: 'field', key: 'model', value: 'old-model' }];
	const model = {
		kind: 'select' as const,
		key: 'model',
		label: 'Model',
		options: [{ value: 'new', label: 'new' }]
	};
	expect(typeof asQuery(chips, { ...schema, fields: [model] })).toBe('string');
	const applied = asQuery(chips, { ...schema, fields: [{ ...model, searchable: true }] });
	if (typeof applied === 'string') throw Error(applied);
	expect(applied.values.model).toBe('old-model');
});
