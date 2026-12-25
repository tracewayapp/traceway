import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { keyOperatorOptions, operatorFlags } from '$lib/utils/attribute-filters';
import FilterBar from './filter-bar.svelte';
import { attributeConfig } from './attributes';
import { traceIdField } from './presets';
import { comparison, type FilterField } from './fields';
import { page } from '../../../../test/mocks/page-url.svelte';
import { queryKey, readChips, rememberChips } from './query-memory';
import { authState } from '$lib/state/auth.svelte';
import { projectsState } from '$lib/state/projects.svelte';

vi.mock('$app/state', () => import('../../../../test/mocks/page-url.svelte'));

const scrollIntoView = Object.getOwnPropertyDescriptor(HTMLElement.prototype, 'scrollIntoView');
beforeEach(() => {
	Object.defineProperty(HTMLElement.prototype, 'scrollIntoView', {
		configurable: true,
		value: vi.fn()
	});
});
afterEach(async () => {
	cleanup();
	// bits-ui releases the body scroll lock on a timer after a dialog closes.
	await new Promise((resolve) => setTimeout(resolve, 50));
	if (scrollIntoView)
		Object.defineProperty(HTMLElement.prototype, 'scrollIntoView', scrollIntoView);
	else Reflect.deleteProperty(HTMLElement.prototype, 'scrollIntoView');
});

const fields: FilterField[] = [
	{
		kind: 'select',
		key: 'kind',
		label: 'Kind',
		anyLabel: 'All kinds',
		options: [
			{ value: '2', label: 'Server' },
			{ value: '3', label: 'Client' }
		]
	},
	traceIdField('trace', 'Every span of one trace.'),
	{
		kind: 'select',
		key: 'status',
		label: 'Status',
		anyLabel: 'Active',
		emptyValue: 'active',
		narrowsByDefault: true,
		options: [{ value: 'resolved', label: 'Resolved' }]
	}
];
const route = { key: 'http.route', value: '/a', ...operatorFlags('=') };
const level: FilterField = {
	kind: 'select',
	key: 'level',
	label: 'Level',
	operatorWord: 'is at least',
	emptyValue: '0',
	inSearch: true,
	options: [
		{ value: '13', label: 'WARN' },
		{ value: '17', label: 'ERROR' }
	]
};
const traceId = '4bf92f3577b34da6a3ce929d0e0e4736';

function setup(overrides: Record<string, unknown> = {}) {
	const onApply = vi.fn();
	const result = render(FilterBar, {
		props: {
			search: 'checkout',
			searchPlaceholder: 'Search spans...',
			fields,
			values: { kind: '2', trace: '', status: 'active' },
			attributes: attributeConfig([route], { operators: keyOperatorOptions, requireValue: true }),
			onApply,
			noun: 'spans',
			rangeLabel: 'last 1h',
			...overrides
		}
	});
	return { onApply, ...result };
}

const input = () => screen.getByRole('combobox');
const type = (value: string) => fireEvent.input(input(), { target: { value } });
const key = (name: string, init = {}) => fireEvent.keyDown(input(), { key: name, ...init });
const option = (name: RegExp | string) => screen.getByRole('option', { name });
const options = () => screen.getAllByRole('option').map((o) => o.textContent?.trim());
const part = (pill: string, name: 'field' | 'comparison' | 'value') =>
	within(screen.getByTitle(pill)).getByRole('button', { name: new RegExp('^Change ' + name) });

it('shows a pill per applied filter in words, and default filters without a remove button', () => {
	setup();
	expect(screen.getByTitle('Text contains checkout')).toBeTruthy();
	expect(screen.getByTitle('Kind is Server')).toBeTruthy();
	expect(screen.getByTitle('http.route is /a')).toBeTruthy();
	expect(screen.getByRole('button', { name: 'Status is Active' })).toBeTruthy();
	expect(screen.queryByRole('button', { name: /Remove Status/ })).toBeNull();
	expect(screen.queryByTitle(/Trace ID/)).toBeNull();
	expect(screen.getByRole('button', { name: 'Clear' })).toBeTruthy();
});

it('searches the text on Enter and runs the same search again on an empty Enter', async () => {
	const { onApply, rerender } = setup({ search: '' });
	await type(' payments ');
	await key('Enter');
	expect(onApply).toHaveBeenLastCalledWith({
		search: 'payments',
		values: { kind: '2', trace: '', status: 'active' },
		attributes: [route]
	});
	await rerender({ search: 'payments' });
	await key('Enter');
	expect(onApply).toHaveBeenCalledTimes(2);
	expect(onApply.mock.lastCall?.[0].search).toBe('payments');
});

it('removes only the selected pill, clears them all, and brings them back on Undo', async () => {
	const { onApply, rerender } = setup();
	await fireEvent.click(screen.getByRole('button', { name: 'Remove Kind filter' }));
	expect(onApply).toHaveBeenLastCalledWith({
		search: 'checkout',
		values: { kind: '', trace: '', status: 'active' },
		attributes: [route]
	});
	await fireEvent.click(screen.getByRole('button', { name: 'Clear' }));
	expect(onApply).toHaveBeenLastCalledWith({
		search: '',
		values: { kind: '', trace: '', status: 'active' },
		attributes: []
	});
	await rerender({
		search: '',
		values: { kind: '', trace: '', status: 'active' },
		attributes: attributeConfig([], { operators: keyOperatorOptions, requireValue: true })
	});
	await fireEvent.click(screen.getByRole('button', { name: 'Undo' }));
	expect(onApply).toHaveBeenLastCalledWith({
		search: 'checkout',
		values: { kind: '2', trace: '', status: 'active' },
		attributes: [route]
	});
});

it('applies multiple conditions in one text submission and rejects a bad trace ID', async () => {
	const { onApply } = setup();
	await openMenu();
	await fireEvent.click(screen.getByRole('button', { name: 'Edit as text' }));
	const input = await screen.findByRole('textbox', { name: 'Edit as text' });
	expect(input.getAttribute('aria-describedby')).toBe(
		screen.getByText('Applied to spans in the last 1h').id
	);
	await fireEvent.input(input, { target: { value: 'trace:123' } });
	await fireEvent.keyDown(input, { key: 'Enter' });
	expect(screen.getByRole('alert').textContent).toMatch(/32 hexadecimal/);
	expect(onApply).not.toHaveBeenCalled();
	await fireEvent.input(input, {
		target: { value: 'kind:Server trace:' + traceId + ' @http.route=/a text:checkout' }
	});
	await fireEvent.click(screen.getByRole('button', { name: 'Apply' }));
	expect(onApply).toHaveBeenCalledTimes(1);
	expect(onApply).toHaveBeenCalledWith({
		search: 'checkout',
		values: { kind: '2', trace: traceId, status: 'active' },
		attributes: [route]
	});
});

it('stages an attribute from results in the bar and lets Escape discard the edit', async () => {
	const { onApply, component } = setup();
	component.openAttribute({ key: 'user.id', value: 'u_1', ...operatorFlags('=') });
	const box = await screen.findByRole('combobox', { name: 'user.id' });
	expect((box as HTMLInputElement).value).toBe('u_1');
	await key('Escape');
	expect(screen.queryByDisplayValue('u_1')).toBeNull();
	expect(onApply).not.toHaveBeenCalled();
	component.openAttribute(route);
	await fireEvent.keyDown(await screen.findByDisplayValue('/a'), { key: 'Enter' });
	expect(onApply).not.toHaveBeenCalled();
});

it('refreshes dynamic options on reopen and permits manual input with suggestions off', async () => {
	const loadOptions = vi.fn().mockResolvedValue([{ value: 'web-1', label: 'web-1' }]);
	const { onApply } = setup({
		fields: [{ kind: 'select', key: 'server', label: 'Instance', options: [], loadOptions }],
		values: { server: '' },
		attributes: undefined,
		search: ''
	});
	const input = screen.getByRole('combobox');
	await fireEvent.click(input);
	await waitFor(() => expect(loadOptions).toHaveBeenCalledTimes(1));
	await fireEvent.keyDown(input, { key: 'Escape' });
	await fireEvent.click(input);
	await waitFor(() => expect(loadOptions).toHaveBeenCalledTimes(2));
	await changeMode('Instance', 'Off');
	await fireEvent.input(input, { target: { value: 'server:web-2' } });
	await fireEvent.keyDown(screen.getByRole('combobox'), { key: 'Enter' });
	expect(onApply.mock.lastCall?.[0].values).toEqual({ server: 'web-2' });
	expect(loadOptions).toHaveBeenCalledTimes(2);
});

it('omits a hidden field and its values from suggestions but keeps restored pills editable', async () => {
	const { onApply, rerender } = setup({
		fields: [{ ...level, hideFromSuggestions: true }, fields[0]],
		values: { level: '0', kind: '' },
		attributes: undefined,
		search: ''
	});
	await fireEvent.click(input());
	expect(option(/^Kind/)).toBeTruthy();
	for (const value of ['', 'level', 'WARN', '13']) {
		await type(value);
		expect(screen.queryByRole('option', { name: /^Level/ })).toBeNull();
	}
	await key('Escape');
	await rerender({ search: 'payments', values: { level: '13', kind: '' } });
	await fireEvent.click(part('Level is at least WARN', 'value'));
	expect(option('ERROR')).toBeTruthy();
	await key('Escape');
	await fireEvent.click(screen.getByRole('button', { name: 'Remove Level filter' }));
	expect(onApply.mock.lastCall?.[0]).toMatchObject({ search: 'payments', values: { level: '0' } });
});

it.each(['17', 'ERROR+', 'err'])('changes a level in place by typing %s', async (typed) => {
	const { onApply } = setup({
		fields: [level, fields[0]],
		values: { level: '13', kind: '' },
		attributes: undefined,
		search: ''
	});
	await fireEvent.click(part('Level is at least WARN', 'value'));
	await type(typed);
	expect(onApply).not.toHaveBeenCalled();
	await key('Enter');
	expect(onApply.mock.lastCall?.[0].values).toEqual({ level: '17', kind: '' });
});

it('clears the quick fields as well', async () => {
	const { onApply } = setup({
		fields: [level, ...fields],
		values: { level: '13', kind: '2', trace: traceId, status: 'active' },
		attributes: undefined
	});
	await fireEvent.click(screen.getByRole('button', { name: 'Clear' }));
	expect(onApply).toHaveBeenLastCalledWith({
		search: '',
		values: { level: '0', kind: '', trace: '', status: 'active' },
		attributes: []
	});
});

it('drops an editor error when another attribute is picked for editing', async () => {
	const user = { key: 'user.id', value: 'u_1', ...operatorFlags('=') };
	setup({
		attributes: attributeConfig([route, user], {
			operators: keyOperatorOptions,
			requireValue: true
		})
	});
	await fireEvent.click(part('http.route is /a', 'value'));
	await type('');
	await key('Enter');
	expect(screen.getByRole('alert').textContent).toMatch(/value/);
	await fireEvent.click(part('user.id is u_1', 'value'));
	expect(screen.getByDisplayValue('u_1')).toBeTruthy();
	expect(screen.queryByRole('alert')).toBeNull();
});

it('keeps a change made while a request is out and runs it once that answered', async () => {
	const { onApply, rerender } = setup({ disabled: true });
	await fireEvent.click(screen.getByRole('button', { name: 'Remove Kind filter' }));
	expect(onApply).not.toHaveBeenCalled();
	await rerender({ disabled: false });
	expect(onApply).toHaveBeenCalledTimes(1);
	expect(onApply.mock.lastCall?.[0].values.kind).toBe('');
});

it('searches typed text on Enter, offers matching values below it, and replaces the text', async () => {
	const { onApply, rerender } = setup({ values: {}, attributes: undefined, search: '' });
	await type('Server');
	expect(options()).toEqual([
		expect.stringMatching(/Text contains\s+Server/),
		expect.stringMatching(/Kind\s*is\s*Server/)
	]);
	await key('Enter');
	expect(onApply.mock.lastCall?.[0].search).toBe('Server');
	await rerender({ search: 'Server' });
	await type('second');
	expect(option(/Replaces Server/)).toBeTruthy();
	await key('Enter');
	expect(onApply.mock.lastCall?.[0].search).toBe('second');
});

it('closes the menu after a filter and offers the next field from the arrow keys', async () => {
	const { onApply, rerender } = setup({
		fields: [fields[0], level, fields[1]],
		values: {},
		attributes: undefined,
		search: ''
	});
	await fireEvent.click(input());
	await fireEvent.click(option('Kind'));
	await fireEvent.click(option('Server'));
	await rerender({ values: onApply.mock.lastCall?.[0].values });
	await waitFor(() => expect(document.activeElement).toBe(input()));
	expect(screen.queryByRole('listbox')).toBeNull();
	await key('ArrowDown');
	expect(options()).toEqual(['Kind', 'Level', 'Trace ID']);
	await key('ArrowDown');
	await key('Enter');
	await key('Enter');
	expect(onApply.mock.lastCall?.[0].values).toMatchObject({ kind: '2', level: '13' });
});

it('suggests against the new search once the page finished loading', async () => {
	const suggest = vi.fn().mockResolvedValue(['user.id']);
	const { rerender } = setup({ search: '', suggest });
	await type('payments');
	await key('Enter');
	await rerender({ search: 'payments', disabled: true });
	await rerender({ disabled: false });
	await fireEvent.click(input());
	expect(await screen.findByRole('option', { name: 'user.id' })).toBeTruthy();
	expect(suggest.mock.lastCall?.[0].search).toBe('payments');
	expect(suggest.mock.lastCall?.[1].search).toBe('');
	await fireEvent.pointerDown(document.body);
	expect(screen.queryByRole('listbox')).toBeNull();
});

it('changes a value in place, suggesting against the filters on both sides of it', async () => {
	const user = { key: 'user.level', value: '16', ...operatorFlags('=') };
	const later = { key: 'city', value: 'Kazan', ...operatorFlags('=') };
	const suggest = vi.fn().mockResolvedValue(['17']);
	const { onApply } = setup({
		search: '',
		attributes: attributeConfig([route, user, later], { operators: keyOperatorOptions }),
		suggest
	});
	await fireEvent.click(part('user.level is 16', 'value'));
	await waitFor(() => expect(suggest).toHaveBeenCalled());
	const [others, target, signal] = suggest.mock.calls[0];
	expect(others.attributes).toEqual([route, later]);
	expect(others.values.kind).toBe('2');
	expect(target.key).toBe('user.level');
	await type('1');
	expect(signal.aborted).toBe(true);
	await fireEvent.click(await screen.findByRole('option', { name: '17' }));
	expect(onApply.mock.lastCall?.[0].attributes).toEqual([route, { ...user, value: '17' }, later]);
});

it('waits for the suggestions on Enter and takes the best match', async () => {
	let answer!: (values: string[]) => void;
	const suggest = vi.fn(() => new Promise<string[]>((resolve) => (answer = resolve)));
	const { onApply } = setup({ search: '', values: {}, fields: [service], suggest });
	await type('service is pay');
	await waitFor(() => expect(suggest).toHaveBeenCalled());
	await key('Enter');
	expect(onApply).not.toHaveBeenCalled();
	answer(['repay', 'payments']);
	await waitFor(() => expect(onApply).toHaveBeenCalled());
	expect(onApply.mock.lastCall?.[0].values.serviceName).toBe('payments');
});
it('steps back through a pill with Backspace and only then removes it', async () => {
	const suggest = vi.fn().mockResolvedValue(['b']);
	const user = { key: 'user.id', value: '16', ...operatorFlags('=') };
	const { onApply } = setup({
		fields: [],
		showSearch: false,
		search: '',
		values: {},
		attributes: { ...attributeConfig([route, user], { operators: keyOperatorOptions }), suggest }
	});
	await key('Backspace');
	expect(input().getAttribute('aria-label')).toBe('user.id');
	await waitFor(() => expect(suggest).toHaveBeenCalled());
	expect(suggest.mock.calls[0][0]).toEqual([route]);
	await key('Backspace');
	expect(input().getAttribute('aria-label')).toBe('Comparison');
	await key('Backspace');
	expect(input().getAttribute('aria-label')).toBe('Field');
	expect(onApply).not.toHaveBeenCalled();
	await key('Backspace');
	expect(onApply.mock.lastCall?.[0].attributes).toEqual([route]);
});
it('leaves an unchanged pill alone and keeps the other filters when one changes', async () => {
	const { onApply } = setup();
	await fireEvent.click(part('Kind is Server', 'value'));
	await key('Enter');
	expect(onApply).not.toHaveBeenCalled();
	await fireEvent.click(part('Kind is Server', 'value'));
	await type('Cli');
	await key('Enter');
	expect(onApply.mock.lastCall?.[0]).toMatchObject({
		values: { kind: '3' },
		attributes: [route],
		search: 'checkout'
	});
});

it.each(keyOperatorOptions)('reads user.id$value typed into the search box', async (op) => {
	const { onApply } = setup({ search: '', values: {} });
	const flags = operatorFlags(op.value);
	const value = flags.exists ? '' : 'guest';
	await type(`user.id${op.value}${value}`);
	if (!flags.exists) await key('Enter');
	expect(onApply.mock.lastCall?.[0].attributes).toEqual([
		route,
		{ key: 'user.id', value, ...flags }
	]);
});

it.each([
	['service is not payments', '!='],
	["Service doesn't contain payments", '!~='],
	['service contains payments', '~=']
])('reads "%s" typed as a sentence', async (sentence, op) => {
	const { onApply } = setup({ search: '', values: {}, fields: [service] });
	await type(sentence);
	await key('Enter');
	expect(onApply.mock.lastCall?.[0].values).toEqual({ serviceName: 'payments', serviceOp: op });
});

it('offers an existence filter for "user.id exists"', async () => {
	const { onApply } = setup({ search: '', values: {} });
	await type('user.id exists');
	await key('Enter');
	expect(onApply.mock.lastCall?.[0].attributes).toEqual([
		route,
		{ key: 'user.id', value: '', ...operatorFlags('?=') }
	]);
});

it('takes several filters on one field and says when no result can match them', async () => {
	const { onApply, rerender } = setup({
		search: '',
		fields: [service],
		values: { serviceName: 'payments', serviceOp: '!=' },
		attributes: undefined
	});
	await type('service != inventory');
	await key('Enter');
	expect(onApply.mock.lastCall?.[0]).toEqual({
		search: '',
		values: { serviceName: 'payments', serviceOp: '!=' },
		attributes: [],
		fieldFilters: [{ key: 'serviceName', op: '!=', value: 'inventory' }]
	});
	await rerender({ fieldFilters: onApply.mock.lastCall?.[0].fieldFilters });
	expect(screen.getByTitle('Service is not inventory')).toBeTruthy();
	expect(screen.queryByRole('status')).toBeNull();
	await rerender({
		values: { serviceName: 'payments', serviceOp: '' },
		fieldFilters: [{ key: 'serviceName', value: 'inventory' }]
	});
	expect(screen.getByRole('status').textContent).toContain(
		"Service can't be payments and inventory at the same time"
	);
	await fireEvent.click(screen.getAllByRole('button', { name: 'Remove Service filter' })[0]);
	expect(onApply.mock.lastCall?.[0]).toEqual({
		search: '',
		values: { serviceName: 'inventory', serviceOp: '' },
		attributes: []
	});
});

it('suggests service values for plain text before a field is chosen', async () => {
	const suggest = vi.fn(async (_: unknown, { field }: { field?: string }) =>
		field === 'serviceName' ? ['payments'] : []
	);
	const { onApply } = setup({
		search: '',
		values: {},
		fields: [{ ...service, suggestInSearch: true }],
		suggest
	});
	await type('pay');
	await fireEvent.click(await screen.findByRole('option', { name: /Service.*payments/ }));
	expect(onApply.mock.lastCall?.[0].values.serviceName).toBe('payments');
});

it('turns pasted filters into pills and leaves other text alone', async () => {
	const { onApply } = setup({ search: '', values: { kind: '2' }, fields: [fields[0], service] });
	const paste = (text: string) =>
		fireEvent.paste(input(), { clipboardData: { getData: () => text } });
	await paste('gateway timeout');
	expect(onApply).not.toHaveBeenCalled();
	await paste('kind:Client serviceName!=api');
	expect(onApply.mock.lastCall?.[0]).toMatchObject({
		values: { kind: '3', serviceName: 'api', serviceOp: '!=' },
		attributes: [route]
	});
});

it('changes a comparison without asking for the value again', async () => {
	const { onApply } = setup({
		search: '',
		fields: [service],
		values: { serviceName: 'api', serviceOp: '!=' }
	});
	await fireEvent.click(part('Service is not api', 'comparison'));
	expect(options()).toHaveLength(4);
	await fireEvent.click(option(/doesn't contain/));
	expect(onApply.mock.lastCall?.[0].values).toEqual({ serviceName: 'api', serviceOp: '!~=' });
	await fireEvent.click(screen.getByRole('button', { name: 'Remove Service filter' }));
	expect(onApply.mock.lastCall?.[0].values).toEqual({ serviceName: '', serviceOp: '' });
});

const service: FilterField = {
	kind: 'text',
	label: 'Service',
	alias: 'service',
	key: 'serviceName',
	remote: true,
	comparison: comparison('serviceOp', true)
};

it('switches comparisons from the keyboard without resetting the suggestion or reloading it', async () => {
	const suggest = vi.fn().mockResolvedValue(['api', 'payments']);
	const { onApply } = setup({ search: '', values: {}, fields: [service, level], suggest });
	await type('service:');
	const payments = await screen.findByRole('option', { name: 'payments' });
	await key('ArrowDown');
	await key('ArrowRight');
	expect(screen.getByRole('button', { name: 'is not' })).toBeTruthy();
	expect(payments.getAttribute('aria-selected')).toBe('true');
	expect(option('payments')).toBe(payments);
	expect(suggest).toHaveBeenCalledTimes(1);
	expect(suggest.mock.calls[0][2].aborted).toBe(false);
	await key('Enter');
	expect(onApply.mock.lastCall?.[0]).toMatchObject({
		values: { serviceName: 'payments', serviceOp: '!=' },
		attributes: [route]
	});
});

it.each(['=', '!=', '~=', '!~='])(
	'treats service%s as a field even with attributes enabled',
	async (op) => {
		const { onApply } = setup({ search: '', values: {}, fields: [service] });
		await fireEvent.input(screen.getByRole('combobox'), {
			target: { value: 'service' + op + 'payments' }
		});
		await fireEvent.keyDown(screen.getByRole('combobox'), { key: 'Enter' });
		expect(onApply.mock.lastCall?.[0]).toEqual({
			search: '',
			values: { serviceName: 'payments', serviceOp: op === '=' ? '' : op },
			attributes: [route]
		});
	}
);

it('does not turn unsupported field operators into text searches', async () => {
	const { onApply } = setup({ search: '', fields: [service], values: {} });
	await type('service?=');
	await key('Enter');
	expect(screen.getByRole('alert')).toBeTruthy();
	expect(onApply).not.toHaveBeenCalled();
});

async function openMenu() {
	await fireEvent.click(screen.getByRole('button', { name: 'More options' }));
	return screen.findByRole('dialog');
}
async function changeMode(source: string, name: string) {
	const menu = await openMenu();
	const group = within(menu).getByRole('radiogroup', { name: source });
	const option = within(group).getByRole('radio', { name });
	await fireEvent.click(option);
	expect((option as HTMLInputElement).checked).toBe(true);
	await fireEvent.keyDown(option, { key: 'Escape' });
	await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
}

it('keeps ID lookups opt-in and permits a manual ID in Off mode', async () => {
	const suggest = vi.fn().mockResolvedValue([traceId]);
	const { onApply } = setup({
		suggest,
		fields: [{ ...traceIdField('traceId', ''), remote: true }],
		attributes: undefined,
		values: {},
		search: ''
	});
	await fireEvent.input(screen.getByRole('combobox'), { target: { value: 'traceId:' } });
	await new Promise((resolve) => setTimeout(resolve, 200));
	expect(suggest).not.toHaveBeenCalled();
	await changeMode('Trace ID', 'Always');
	await fireEvent.click(screen.getByRole('combobox'));
	await screen.findByRole('option', { name: new RegExp(traceId) });
	expect(suggest.mock.lastCall?.[1].field).toBe('traceId');
	await changeMode('Trace ID', 'Off');
	expect(suggest.mock.lastCall?.[2].aborted).toBe(true);
	await type(traceId);
	await key('Enter');
	expect(onApply.mock.lastCall?.[0].values.traceId).toBe(traceId);
	await new Promise((resolve) => setTimeout(resolve, 210));
	expect(suggest).toHaveBeenCalledTimes(1);
});

it('waits for three characters, aborts on backspace, and preserves local choices and the active chip', async () => {
	const suggest = vi.fn().mockResolvedValue(['Berlin']);
	const { onApply } = setup({ suggest, fields: [service, level], values: {}, search: '' });
	await changeMode('Service', 'After 3 characters');
	await fireEvent.click(screen.getByRole('combobox'));
	expect(screen.getByRole('option', { name: /^Level/ })).toBeTruthy();
	await fireEvent.input(screen.getByRole('combobox'), { target: { value: 'service:Be' } });
	expect(screen.getByText(/Type at least 3/)).toBeTruthy();
	await new Promise((resolve) => setTimeout(resolve, 190));
	expect(suggest).not.toHaveBeenCalled();
	await type('Ber');
	await screen.findByRole('option', { name: /Berlin/ });
	await type('Be');
	expect(suggest.mock.lastCall?.[2].aborted).toBe(true);
	expect(screen.queryByRole('option', { name: /Berlin/ })).toBeNull();
	await changeMode('Service', 'Always');
	expect(screen.getByDisplayValue('Be')).toBeTruthy();
	expect(onApply).not.toHaveBeenCalled();
});

it('keeps newlines in an exact log message when entering and editing the chip', async () => {
	const { onApply, rerender } = setup({
		fields: [{ kind: 'text', key: 'body', label: 'Exact message', multiline: true }],
		values: {},
		search: '',
		attributes: undefined
	});
	await fireEvent.input(screen.getByRole('combobox'), { target: { value: 'body:' } });
	const input = screen.getByRole('textbox', { name: 'Exact message' });
	await fireEvent.keyDown(input, { key: 'Enter', shiftKey: true });
	expect(onApply).not.toHaveBeenCalled();
	const body = 'error\nstack frame';
	await fireEvent.input(input, { target: { value: body } });
	await fireEvent.keyDown(input, { key: 'Enter' });
	expect(onApply.mock.lastCall?.[0].values.body).toBe(body);
	await rerender({ values: { body } });
	await fireEvent.click(screen.getByRole('button', { name: /^Change value, error/ }));
	expect(
		(screen.getByRole('textbox', { name: 'Exact message' }) as HTMLTextAreaElement).value
	).toBe(body);
});

it('keeps individual settings independent and resets them without updating the filters', async () => {
	const suggest = vi.fn().mockResolvedValue(['Berlin']);
	const { onApply } = setup({
		suggest,
		search: '',
		values: {},
		fields: [
			service,
			{ kind: 'text', key: 'scopeName', alias: 'scope', label: 'Scope', remote: true },
			{ ...traceIdField('traceId', ''), remote: true },
			{ kind: 'text', key: 'spanId', label: 'Span ID', remote: true },
			level
		]
	});
	const menu = within(await openMenu());
	expect(menu.getAllByRole('radiogroup')).toHaveLength(5);
	const option = (source: string, name: string) =>
		within(menu.getByRole('radiogroup', { name: source })).getByRole('radio', {
			name
		}) as HTMLInputElement;
	expect(option('Trace ID', 'Off').checked).toBe(true);
	expect(option('Span ID', 'Off').checked).toBe(true);
	await fireEvent.click(option('Service', 'Off'));
	await fireEvent.click(option('Custom attributes', 'After 3 characters'));
	await fireEvent.click(option('Trace ID', 'Always'));
	expect(option('Service', 'Off').checked).toBe(true);
	expect(option('Scope', 'Always').checked).toBe(true);
	expect(option('Custom attributes', 'After 3 characters').checked).toBe(true);
	expect(option('Span ID', 'Off').checked).toBe(true);
	await fireEvent.click(menu.getByRole('button', { name: 'Reset to defaults' }));
	expect(option('Service', 'Always').checked).toBe(true);
	expect(option('Trace ID', 'Off').checked).toBe(true);
	expect(option('Custom attributes', 'Always').checked).toBe(true);
	expect(onApply).not.toHaveBeenCalled();
	expect(suggest).not.toHaveBeenCalled();
});

it('applies the same preference to all attribute keys and values, including custom IDs', async () => {
	const suggest = vi.fn().mockResolvedValue(['abc']);
	setup({ fields: [service], search: '', values: {}, suggest });
	await changeMode('Custom attributes', 'After 3 characters');
	await fireEvent.click(input());
	await new Promise((resolve) => setTimeout(resolve, 200));
	expect(suggest).not.toHaveBeenCalled();
	await fireEvent.input(input(), { target: { value: 'log.trace_id:ab' } });
	expect(screen.getByText(/Type at least 3/)).toBeTruthy();
	await fireEvent.input(input(), { target: { value: 'abc' } });
	await waitFor(() =>
		expect(suggest.mock.lastCall?.[1]).toMatchObject({ key: 'log.trace_id', search: 'abc' })
	);
	await fireEvent.keyDown(input(), { key: 'Escape' });
	await fireEvent.input(input(), { target: { value: 'service:' } });
	await waitFor(() =>
		expect(suggest.mock.lastCall?.[1]).toMatchObject({ field: 'serviceName', search: '' })
	);
});

it('loads dashboard lists independently and fetches each list once per edit', async () => {
	const country = vi.fn().mockResolvedValue([]);
	const os = vi.fn().mockResolvedValue([]);
	setup({
		fields: [
			{ kind: 'select', key: 'country', label: 'Country', options: [], loadOptions: country },
			{ kind: 'select', key: 'os', label: 'OS', options: [], loadOptions: os }
		],
		attributes: undefined,
		values: {},
		search: ''
	});
	await changeMode('OS', 'After 3 characters');
	const input = screen.getByRole('combobox');
	await fireEvent.click(input);
	expect(country).toHaveBeenCalledTimes(1);
	expect(os).not.toHaveBeenCalled();
	await fireEvent.input(input, { target: { value: 'win' } });
	await fireEvent.input(input, { target: { value: 'wind' } });
	expect(country).toHaveBeenCalledTimes(1);
	expect(os).toHaveBeenCalledTimes(1);
});

it('leaves a pill whose value contains quotes alone when it is confirmed unchanged', async () => {
	const { onApply } = setup({
		search: '"exact phrase"',
		values: { kind: '2', trace: '', status: 'active' },
		attributes: undefined
	});
	await fireEvent.click(part('Text contains "exact phrase"', 'value'));
	await key('Enter');
	expect(onApply).not.toHaveBeenCalled();
	expect(screen.getByTitle('Text contains "exact phrase"')).toBeTruthy();
});

it('lets a searchable select take a value its options do not list', async () => {
	const { onApply } = setup({
		search: '',
		values: {},
		attributes: undefined,
		fields: [{ kind: 'select', key: 'model', label: 'Model', searchable: true, options: [] }, level]
	});
	const input = screen.getByRole('combobox');
	await fireEvent.input(input, { target: { value: 'model:old-model' } });
	await fireEvent.keyDown(screen.getByRole('combobox'), { key: 'Enter' });
	expect(onApply.mock.lastCall?.[0].values.model).toBe('old-model');
});

it('remembers filters per endpoint when the bar stays mounted across a navigation', async () => {
	const original = page.url;
	authState.token = `x.${btoa(JSON.stringify({ userId: 1, email: 'a@acme.test' }))}.x`;
	const at = (name: string) => new URL(`/endpoints/${name}?projectId=p1`, original);
	const keyOf = (name: string) => queryKey(at(name), 1, projectsState.currentProjectId, '');
	try {
		page.url = at('a');
		const { onApply, rerender } = setup({ search: 'first', values: {}, attributes: undefined });
		await rerender({ search: 'first edited' });
		rememberChips(keyOf('b'), [{ kind: 'text', key: 'text', value: 'second' }]);
		page.url = at('b');
		await rerender({ search: '' });
		await waitFor(() => expect(onApply.mock.lastCall?.[0].search).toBe('second'));
		expect(readChips(keyOf('a')).map((c) => c.value)).toEqual(['first edited']);
		expect(readChips(keyOf('b')).map((c) => c.value)).toEqual(['second']);
	} finally {
		page.url = original;
		authState.token = null;
		localStorage.clear();
	}
});

it('keeps the trailing space of a suggested attribute value', async () => {
	const { onApply } = setup({
		search: '',
		values: {},
		fields: [],
		attributes: attributeConfig([], { operators: keyOperatorOptions, value: 'trim-end' }),
		suggest: async () => ['two words ']
	});
	await fireEvent.input(screen.getByRole('combobox'), { target: { value: 'note=' } });
	await fireEvent.click(await screen.findByRole('option', { name: /two words/ }));
	expect(onApply.mock.lastCall?.[0].attributes[0].value).toBe('two words ');
});

it('offers the last filters again, without the steps they were built in', async () => {
	const original = page.url;
	authState.token = `x.${btoa(JSON.stringify({ userId: 1, email: 'a@acme.test' }))}.x`;
	page.url = new URL('/spans?projectId=p1', original);
	try {
		const { onApply, rerender } = setup({ search: '', values: {}, attributes: undefined });
		const applyKind = async (kind: string, search: string) => {
			await rerender({ search, values: { kind } });
		};
		await applyKind('2', '');
		await applyKind('2', 'checkout');
		await applyKind('', '');
		await fireEvent.click(input());
		const recent = screen.getAllByRole('option').filter((o) => /Kind.*Server/.test(o.textContent!));
		expect(recent).toHaveLength(1);
		await fireEvent.click(recent[0]);
		expect(onApply.mock.lastCall?.[0]).toMatchObject({ search: 'checkout', values: { kind: '2' } });
	} finally {
		page.url = original;
		authState.token = null;
		localStorage.clear();
	}
});
