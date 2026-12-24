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
	emptyValue: '0',
	inSearch: true,
	options: [
		{ value: '13', label: 'WARN+' },
		{ value: '17', label: 'ERROR+' }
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

it('shows a pill per applied filter, a default pill, and keeps the search bar with Go', () => {
	setup();
	expect(screen.getByRole('button', { name: 'Edit filter Kind = Server' })).toBeTruthy();
	expect(screen.getByRole('button', { name: 'Edit filter http.route = /a' })).toBeTruthy();
	expect(screen.getByRole('button', { name: 'Edit filter Status = Active' })).toBeTruthy();
	expect(screen.queryByRole('button', { name: /Remove Status/ })).toBeNull();
	expect(screen.queryByRole('button', { name: /Trace ID/ })).toBeNull();
	expect(screen.queryByRole('button', { name: 'Suggestion settings' })).toBeNull();
	expect(screen.getByRole('button', { name: 'Go' })).toBeTruthy();
	expect(screen.getByRole('button', { name: 'Clear all' })).toBeTruthy();
});

it('runs the search from Go and Enter with the filters already applied', async () => {
	const { onApply } = setup({ search: '' });
	const box = screen.getByPlaceholderText('Search spans...');
	await fireEvent.input(box, { target: { value: ' payments ' } });
	await fireEvent.click(screen.getByRole('button', { name: 'Go' }));
	expect(onApply).toHaveBeenLastCalledWith({
		search: 'payments',
		values: { kind: '2', trace: '', status: 'active' },
		attributes: [route]
	});
	await fireEvent.keyDown(box, { key: 'Enter' });
	expect(onApply).toHaveBeenCalledTimes(2);
});

it('removes only the selected chip and clears search together with all filters', async () => {
	const { onApply } = setup();
	await fireEvent.click(screen.getByRole('button', { name: 'Remove Kind filter' }));
	expect(onApply).toHaveBeenLastCalledWith({
		search: 'checkout',
		values: { kind: '', trace: '', status: 'active' },
		attributes: [route]
	});
	await fireEvent.click(screen.getByRole('button', { name: 'Clear all' }));
	expect(onApply).toHaveBeenLastCalledWith({
		search: '',
		values: { kind: '', trace: '', status: 'active' },
		attributes: []
	});
});

it('applies multiple conditions in one text submission and rejects a bad trace ID', async () => {
	const { onApply } = setup();
	await fireEvent.click(screen.getByRole('button', { name: 'Edit query as text' }));
	const input = screen.getByRole('textbox', { name: 'Edit query as text' });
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
	await fireEvent.keyDown(input, { key: 'Enter' });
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
	const input = await screen.findByRole('combobox', { name: 'user.id' });
	expect((input as HTMLInputElement).value).toBe('u_1');
	expect(screen.queryByRole('dialog')).toBeNull();
	await fireEvent.keyDown(input, { key: 'Escape' });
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

it('omits a hidden field and its values from suggestions but keeps restored chips editable', async () => {
	const { onApply, rerender } = setup({
		fields: [{ ...level, hideFromSuggestions: true }, fields[0]],
		values: { level: '0', kind: '' },
		attributes: undefined,
		search: ''
	});
	const input = screen.getByRole('combobox');
	await fireEvent.click(input);
	expect(screen.getByRole('option', { name: /^Kind/ })).toBeTruthy();
	for (const value of ['', 'level', 'WARN', '13']) {
		await fireEvent.input(input, { target: { value } });
		expect(screen.queryByRole('option', { name: /^Level/ })).toBeNull();
	}
	await fireEvent.keyDown(input, { key: 'Escape' });
	await rerender({ search: 'payments', values: { level: '13', kind: '' } });
	await fireEvent.click(screen.getByRole('button', { name: 'Go' }));
	expect(onApply.mock.lastCall?.[0].values.level).toBe('13');
	await fireEvent.click(screen.getByRole('button', { name: 'Edit filter Level = WARN+' }));
	expect(screen.getByRole('option', { name: /ERROR/ })).toBeTruthy();
	await fireEvent.keyDown(screen.getByRole('combobox'), { key: 'Escape' });
	await fireEvent.click(screen.getByRole('button', { name: 'Remove Level filter' }));
	expect(onApply.mock.lastCall?.[0]).toMatchObject({ search: 'payments', values: { level: '0' } });
});

it('edits a quick field inline by ID', async () => {
	const { onApply } = setup({
		fields: [level, fields[0]],
		values: { level: '13', kind: '' },
		attributes: undefined,
		search: ''
	});
	await fireEvent.click(screen.getByRole('button', { name: 'Edit filter Level = WARN+' }));
	const box = screen.getByRole('combobox');
	await fireEvent.input(box, { target: { value: '17' } });
	expect(onApply).not.toHaveBeenCalled();
	await fireEvent.click(screen.getByRole('option', { name: /ERROR/ }));
	expect(onApply.mock.lastCall?.[0].values).toEqual({ level: '17', kind: '' });
	expect(screen.queryByRole('button', { name: 'Add filter' })).toBeNull();
});

it('clears the quick fields as well', async () => {
	const { onApply } = setup({
		fields: [level, ...fields],
		values: { level: '13', kind: '2', trace: traceId, status: 'active' },
		attributes: undefined
	});
	await fireEvent.click(screen.getByRole('button', { name: 'Clear all' }));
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
	await fireEvent.click(screen.getByRole('button', { name: 'Edit filter http.route = /a' }));
	const input = screen.getByRole('combobox');
	await fireEvent.input(input, { target: { value: '' } });
	await fireEvent.keyDown(input, { key: 'Enter' });
	expect(screen.getByRole('alert').textContent).toMatch(/value/);
	await fireEvent.click(screen.getByRole('button', { name: 'Edit filter user.id = u_1' }));
	expect(screen.getByDisplayValue('u_1')).toBeTruthy();
	expect(screen.queryByRole('alert')).toBeNull();
});

it('runs no search while a request is out, then runs again once it answered', async () => {
	const { onApply, rerender } = setup({ disabled: true });
	const button = (name: string) => screen.getByRole('button', { name }) as HTMLButtonElement;
	for (const name of ['Go', 'Remove Kind filter', 'Remove filter http.route', 'Clear all']) {
		expect(button(name).disabled, name).toBe(true);
	}
	await fireEvent.keyDown(screen.getByPlaceholderText('Search spans...'), { key: 'Enter' });

	expect(onApply).not.toHaveBeenCalled();
	await rerender({ disabled: false });
	await fireEvent.click(button('Go'));
	expect(onApply).toHaveBeenCalledTimes(1);
});

it('keeps plain Enter distinct from a selected suggestion and allows only one search chip', async () => {
	const { onApply, rerender } = setup({ values: {}, attributes: undefined, search: '' });
	const input = screen.getByRole('combobox');
	await fireEvent.input(input, { target: { value: 'Server' } });
	expect(screen.getByRole('option', { name: /Kind.*Server/ })).toBeTruthy();
	await fireEvent.keyDown(input, { key: 'Enter' });
	expect(onApply.mock.lastCall?.[0].search).toBe('Server');
	await rerender({ search: 'Server' });
	await fireEvent.input(input, { target: { value: 'second' } });
	await fireEvent.keyDown(input, { key: 'Enter' });
	expect(onApply).toHaveBeenCalledTimes(1);
	expect(screen.getByRole('alert')).toBeTruthy();
});

it('offers the next field after a click or Enter without another focus event', async () => {
	const { onApply, rerender } = setup({
		fields: [fields[0], level, fields[1]],
		values: {},
		attributes: undefined,
		search: ''
	});
	await fireEvent.click(screen.getByRole('combobox'));
	await fireEvent.click(screen.getByRole('option', { name: /^Kind/ }));
	await fireEvent.click(screen.getByRole('option', { name: /Server/ }));
	await rerender({ values: onApply.mock.lastCall?.[0].values });
	const box = screen.getByRole('combobox');
	expect(document.activeElement).toBe(box);
	expect(box.getAttribute('aria-expanded')).toBe('true');
	expect(screen.queryByRole('option', { name: /^Kind/ })).toBeNull();
	expect(screen.getByRole('option', { name: /^Level/ })).toBeTruthy();
	await fireEvent.keyDown(box, { key: 'ArrowDown' });
	await fireEvent.keyDown(box, { key: 'Enter' });
	await fireEvent.keyDown(screen.getByRole('combobox'), { key: 'ArrowDown' });
	await fireEvent.keyDown(screen.getByRole('combobox'), { key: 'Enter' });
	expect(onApply.mock.lastCall?.[0].values).toMatchObject({ kind: '2', level: '13' });
	await rerender({ values: onApply.mock.lastCall?.[0].values });
	expect(screen.getByRole('option', { name: /^Trace ID/ })).toBeTruthy();
	await fireEvent.keyDown(screen.getByRole('combobox'), { key: 'Escape' });
	expect(screen.queryByRole('listbox')).toBeNull();
});

it('refreshes suggestions with the new search chip after the page finishes loading', async () => {
	const suggest = vi.fn().mockResolvedValue(['user.id']);
	const { rerender } = setup({ search: '', suggest });
	const box = screen.getByRole('combobox');
	box.focus();
	await fireEvent.input(box, { target: { value: 'payments' } });
	await fireEvent.keyDown(box, { key: 'Enter' });
	await rerender({ search: 'payments', disabled: true });
	await rerender({ disabled: false });
	expect(await screen.findByRole('option', { name: 'user.id' })).toBeTruthy();
	expect(suggest.mock.lastCall?.[0].search).toBe('payments');
	expect(suggest.mock.lastCall?.[1].search).toBe('');
	await fireEvent.pointerDown(document.body);
	expect(screen.queryByRole('listbox')).toBeNull();
});

it('queries only the portion before an edited attribute and cancels superseded hints', async () => {
	const user = { key: 'user.level', value: '16', ...operatorFlags('=') };
	const later = { key: 'city', value: 'Kazan', ...operatorFlags('=') };
	const suggest = vi.fn().mockResolvedValue(['17']);
	const { onApply } = setup({
		search: '',
		attributes: attributeConfig([route, user, later], { operators: keyOperatorOptions }),
		suggest
	});
	await fireEvent.click(screen.getByRole('button', { name: 'Edit filter user.level = 16' }));
	await waitFor(() => expect(suggest).toHaveBeenCalled());
	const [prefix, target, signal] = suggest.mock.calls[0];
	expect(prefix.attributes).toEqual([route]);
	expect(prefix.values.kind).toBe('2');
	expect(target.key).toBe('user.level');
	await fireEvent.input(screen.getByRole('combobox'), { target: { value: '1' } });
	expect(signal.aborted).toBe(true);
	await fireEvent.click(await screen.findByRole('option', { name: /17/ }));
	expect(onApply.mock.lastCall?.[0].attributes).toEqual([route, { ...user, value: '17' }]);
});
it('keeps Visitor Paths suggestions scoped to earlier chips and supports two-step deletion', async () => {
	const suggest = vi.fn().mockResolvedValue(['b']);
	const user = { key: 'user.id', value: '16', ...operatorFlags('=') };
	const { onApply } = setup({
		fields: [],
		showSearch: false,
		search: '',
		values: {},
		attributes: { ...attributeConfig([route, user], { operators: keyOperatorOptions }), suggest }
	});
	await fireEvent.click(screen.getByRole('button', { name: 'Edit filter http.route = /a' }));
	await waitFor(() => expect(suggest).toHaveBeenCalled());
	expect(suggest.mock.calls[0][0]).toEqual([]);
	const input = screen.getByRole('combobox');
	await fireEvent.input(input, { target: { value: '' } });
	await fireEvent.keyDown(input, { key: 'Backspace' });
	expect(onApply).not.toHaveBeenCalled();
	await fireEvent.keyDown(input, { key: 'Backspace' });
	expect(onApply.mock.lastCall?.[0].attributes).toEqual([user]);
});
it('selects by keyboard, retains the suffix for unchanged input and drops it on replacement', async () => {
	const { onApply } = setup();
	const button = screen.getByRole('button', { name: 'Edit filter Kind = Server' });
	await fireEvent.click(button);
	await fireEvent.keyDown(screen.getByRole('combobox'), { key: 'Enter' });
	expect(onApply).not.toHaveBeenCalled();
	await fireEvent.click(screen.getByRole('button', { name: 'Edit filter Kind = Server' }));
	const box = screen.getByRole('combobox');
	await fireEvent.input(box, { target: { value: 'Cli' } });
	await fireEvent.keyDown(box, { key: 'ArrowDown' });
	await fireEvent.keyDown(box, { key: 'Enter' });
	expect(onApply.mock.lastCall?.[0]).toMatchObject({
		values: { kind: '3' },
		attributes: [],
		search: ''
	});
});

it.each(keyOperatorOptions)('keeps $value when pasting an attribute expression', async (op) => {
	const { onApply } = setup({ search: '', values: {} });
	const input = screen.getByRole('combobox');
	const flags = operatorFlags(op.value);
	const value = flags.exists ? '' : 'guest';
	await fireEvent.input(input, { target: { value: `user.id${op.value}${value}` } });
	expect(screen.getByRole('button', { name: op.label }).getAttribute('aria-pressed')).toBe('true');
	await fireEvent.keyDown(screen.getByRole('combobox'), { key: 'Enter' });
	expect(onApply.mock.lastCall?.[0].attributes).toEqual([
		route,
		{ key: 'user.id', value, ...flags }
	]);
	expect(screen.getByRole('option', { name: /^Kind/ })).toBeTruthy();
});

it('does not open an empty menu after the last available field is applied', async () => {
	const { onApply, rerender } = setup({
		fields: [level],
		values: {},
		attributes: undefined,
		search: '',
		showSearch: false
	});
	await fireEvent.click(screen.getByRole('combobox'));
	await fireEvent.click(screen.getByRole('option', { name: /^Level/ }));
	await fireEvent.click(screen.getByRole('option', { name: /ERROR/ }));
	await rerender({ values: onApply.mock.lastCall?.[0].values });
	expect(screen.queryByRole('listbox')).toBeNull();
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
	const suggest = vi.fn().mockResolvedValueOnce(['api', 'payments']).mockResolvedValue(['changed']);
	const { onApply, rerender } = setup({
		search: '',
		values: {},
		fields: [service, level],
		suggest
	});
	await fireEvent.input(screen.getByRole('combobox'), { target: { value: 'service:' } });
	const input = screen.getByRole('combobox');
	const option = await screen.findByRole('option', { name: /payments/ });
	await fireEvent.keyDown(input, { key: 'ArrowDown' });
	await fireEvent.keyDown(input, { key: 'ArrowDown' });
	await fireEvent.keyDown(input, { key: 'ArrowRight' });
	expect(screen.getByRole('button', { name: 'Not equals' }).getAttribute('aria-pressed')).toBe(
		'true'
	);
	expect(option.getAttribute('aria-selected')).toBe('true');
	expect(suggest.mock.calls[0][2].aborted).toBe(false);
	expect(screen.getByRole('option', { name: /payments/ })).toBe(option);
	await fireEvent.keyDown(input, { key: 'Enter' });
	const values = onApply.mock.lastCall?.[0].values;
	expect(values).toMatchObject({ serviceName: 'payments', serviceOp: '!=' });
	expect(onApply.mock.lastCall?.[0].attributes).toEqual([route]);
	await rerender({ values });
	await waitFor(() =>
		expect(suggest.mock.lastCall?.[0].values).toMatchObject({
			serviceName: 'payments',
			serviceOp: '!='
		})
	);
	await fireEvent.click(screen.getByRole('button', { name: 'Edit filter Service != payments' }));
	await fireEvent.keyDown(screen.getByRole('combobox'), { key: 'ArrowLeft', altKey: true });
	await fireEvent.keyDown(screen.getByRole('combobox'), { key: 'Enter' });
	expect(onApply.mock.lastCall?.[0].values).toMatchObject({
		serviceName: 'payments',
		serviceOp: ''
	});
});

it('keeps the same attribute values and pending request across operator changes', async () => {
	const suggest = vi.fn().mockResolvedValue(['Berlin', 'Kazan']);
	setup({ search: '', suggest });
	await fireEvent.input(screen.getByRole('combobox'), { target: { value: 'log.city:' } });
	const first = await screen.findByRole('option', { name: /Berlin/ });
	await fireEvent.click(screen.getByRole('button', { name: 'Not equals' }));
	expect(screen.getByRole('option', { name: /Berlin/ })).toBe(first);
	await fireEvent.click(screen.getByRole('button', { name: 'Key exists' }));
	expect(screen.queryByRole('option', { name: /Berlin/ })).toBeNull();
	await fireEvent.click(screen.getByRole('button', { name: 'Not contains' }));
	expect(screen.getAllByRole('option').map((o) => o.textContent?.trim())).toEqual([
		expect.stringContaining('Berlin'),
		expect.stringContaining('Kazan')
	]);
	expect(suggest.mock.calls[0][2].aborted).toBe(false);
	expect(suggest).toHaveBeenCalledTimes(1);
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

it('applies and clears the comparison from the chip', async () => {
	const { onApply } = setup({
		search: '',
		fields: [service],
		values: { serviceName: 'api', serviceOp: '!=' }
	});
	await fireEvent.click(screen.getByRole('button', { name: 'Edit filter Service != api' }));
	await fireEvent.click(screen.getByRole('button', { name: 'Not contains' }));
	await fireEvent.keyDown(screen.getByRole('combobox'), { key: 'Enter' });
	expect(onApply.mock.lastCall?.[0].values).toEqual({ serviceName: 'api', serviceOp: '!~=' });
	await fireEvent.click(screen.getByRole('button', { name: 'Remove Service filter' }));
	expect(onApply.mock.lastCall?.[0].values).toEqual({ serviceName: '', serviceOp: '' });
});

it('does not turn unsupported field operators into text searches', async () => {
	const { onApply } = setup({ search: '', fields: [service], values: {} });
	const box = screen.getByRole('combobox');
	await fireEvent.input(box, { target: { value: 'service?=' } });
	await fireEvent.keyDown(box, { key: 'Enter' });
	expect(screen.getByRole('alert')).toBeTruthy();
	expect(onApply).not.toHaveBeenCalled();
});

async function changeMode(source: string, name: string) {
	await fireEvent.click(screen.getByRole('button', { name: 'Suggestion settings' }));
	const menu = await screen.findByRole('dialog');
	expect(within(menu).queryByRole('button', { name: /Apply/ })).toBeNull();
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
	const input = screen.getByRole('combobox');
	await fireEvent.input(input, { target: { value: traceId } });
	await fireEvent.keyDown(input, { key: 'Enter' });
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
	const input = screen.getByRole('combobox');
	expect(screen.getByText(/Type at least 3/)).toBeTruthy();
	await new Promise((resolve) => setTimeout(resolve, 190));
	expect(suggest).not.toHaveBeenCalled();
	await fireEvent.input(input, { target: { value: 'Ber' } });
	await screen.findByRole('option', { name: /Berlin/ });
	await fireEvent.input(input, { target: { value: 'Be' } });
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
	await fireEvent.click(screen.getByRole('button', { name: /Edit filter Exact message/ }));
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
	await fireEvent.click(screen.getByRole('button', { name: 'Suggestion settings' }));
	const menu = within(await screen.findByRole('dialog'));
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
	const input = () => screen.getByRole('combobox');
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

it('leaves a chip whose value contains quotes alone when it is confirmed unchanged', async () => {
	const { onApply } = setup({
		search: '"exact phrase"',
		values: { kind: '2', trace: '', status: 'active' },
		attributes: undefined
	});
	await fireEvent.click(screen.getByRole('button', { name: /Edit filter Search/ }));
	await fireEvent.keyDown(screen.getByRole('combobox'), { key: 'Enter' });
	const last = onApply.mock.lastCall?.[0];
	expect(last?.search ?? '"exact phrase"').toBe('"exact phrase"');
	expect(last?.values.kind ?? '2').toBe('2');
	expect(screen.getByRole('button', { name: 'Edit filter Search = "exact phrase"' })).toBeTruthy();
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
