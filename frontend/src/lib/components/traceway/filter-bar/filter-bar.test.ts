import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { keyOperatorOptions, operatorFlags } from '$lib/utils/attribute-filters';
import FilterBar from './filter-bar.svelte';
import { attributeConfig } from './attributes';
import { traceIdField } from './presets';
import { comparison, type FilterField } from './fields';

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
	expect(screen.getByRole('button', { name: 'Add filter' })).toBeTruthy();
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

it('opens advanced filters and applies only on Apply', async () => {
	const { onApply } = setup();
	await fireEvent.click(screen.getByRole('button', { name: 'Add filter' }));
	const drawer = await screen.findByRole('dialog');
	expect(within(drawer).getByText('Applied to spans in the last 1h')).toBeTruthy();

	await fireEvent.input(within(drawer).getByRole('textbox', { name: 'Trace ID' }), {
		target: { value: traceId }
	});
	expect(onApply).not.toHaveBeenCalled();
	await fireEvent.click(within(drawer).getByRole('button', { name: /^Apply/ }));
	expect(onApply).toHaveBeenLastCalledWith({
		search: 'checkout',
		values: { kind: '2', trace: traceId, status: 'active' },
		attributes: [route]
	});
	await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
});

it('shows a bad trace ID once and keeps Apply from running', async () => {
	const { onApply } = setup();
	await fireEvent.click(screen.getByRole('button', { name: 'Add filter' }));
	const drawer = await screen.findByRole('dialog');
	await fireEvent.input(within(drawer).getByRole('textbox', { name: 'Trace ID' }), {
		target: { value: '123' }
	});
	expect(within(drawer).getAllByText('A trace ID is 32 hexadecimal characters.')).toHaveLength(1);
	await fireEvent.click(within(drawer).getByRole('button', { name: /^Apply/ }));
	expect(onApply).not.toHaveBeenCalled();
	expect(screen.getByRole('dialog')).toBeTruthy();
});

it('drops drawer edits when the drawer closes without Apply', async () => {
	const { onApply } = setup();
	await fireEvent.click(screen.getByRole('button', { name: 'Add filter' }));
	let drawer = await screen.findByRole('dialog');
	await fireEvent.input(within(drawer).getByRole('textbox', { name: 'Trace ID' }), {
		target: { value: 'abc' }
	});
	await fireEvent.keyDown(drawer, { key: 'Escape' });
	await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
	await fireEvent.click(screen.getByRole('button', { name: 'Add filter' }));
	drawer = await screen.findByRole('dialog');
	expect(
		(within(drawer).getByRole('textbox', { name: 'Trace ID' }) as HTMLInputElement).value
	).toBe('');
	expect(onApply).not.toHaveBeenCalled();
});

it('edits an attribute pill in the drawer, and opens a new one filled in from outside', async () => {
	const { onApply, component } = setup();
	await fireEvent.click(screen.getByRole('button', { name: 'Add filter' }));
	await fireEvent.click(
		within(await screen.findByRole('dialog')).getByRole('button', {
			name: 'Edit filter http.route = /a'
		})
	);
	let drawer = await screen.findByRole('dialog');
	await fireEvent.input(within(drawer).getByDisplayValue('/a'), { target: { value: '/b' } });
	await fireEvent.click(within(drawer).getByRole('button', { name: 'Update filter' }));
	await fireEvent.click(within(drawer).getByRole('button', { name: /^Apply/ }));
	expect(onApply.mock.lastCall?.[0].attributes).toEqual([{ ...route, value: '/b' }]);
	await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());

	(component as unknown as { openAttribute: (f: typeof route) => void }).openAttribute({
		key: 'user.id',
		value: 'u_1',
		...operatorFlags('=')
	});
	drawer = await screen.findByRole('dialog');
	expect(within(drawer).getByDisplayValue('user.id')).toBeTruthy();
	expect(within(drawer).getByDisplayValue('u_1')).toBeTruthy();
	// Staged already: Apply alone runs it.
	await fireEvent.click(within(drawer).getByRole('button', { name: 'Apply 1 change' }));
	expect(onApply.mock.lastCall?.[0].attributes).toEqual([
		route,
		{ key: 'user.id', value: 'u_1', ...operatorFlags('=') }
	]);
});

it('asks fields with loaded options again each time the drawer opens', async () => {
	const loadOptions = vi.fn().mockResolvedValue([{ value: 'web-1', label: 'web-1' }]);
	setup({
		fields: [{ kind: 'select', key: 'server', label: 'Instance', options: [], loadOptions }],
		values: { server: '' },
		attributes: undefined
	});
	await fireEvent.click(screen.getByRole('button', { name: 'Add filter' }));
	await screen.findByRole('dialog');
	expect(loadOptions).toHaveBeenCalledTimes(1);
	await fireEvent.keyDown(screen.getByRole('dialog'), { key: 'Escape' });
	await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
	await fireEvent.click(screen.getByRole('button', { name: 'Add filter' }));
	await screen.findByRole('dialog');
	expect(loadOptions).toHaveBeenCalledTimes(2);
});

it('edits a quick field inline by ID and keeps the advanced controls available', async () => {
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
	await fireEvent.click(screen.getByRole('button', { name: 'Add filter' }));
	const drawer = await screen.findByRole('dialog');
	expect(within(drawer).getByRole('button', { name: /^Level/ })).toBeTruthy();
	expect(within(drawer).getByRole('button', { name: 'Kind' })).toBeTruthy();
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
	await fireEvent.click(screen.getByRole('button', { name: 'Add filter' }));
	await fireEvent.click(
		within(await screen.findByRole('dialog')).getByRole('button', {
			name: 'Edit filter http.route = /a'
		})
	);
	const drawer = await screen.findByRole('dialog');
	await fireEvent.input(within(drawer).getByDisplayValue('/a'), { target: { value: '' } });
	await fireEvent.click(within(drawer).getByRole('button', { name: 'Update filter' }));
	expect(within(drawer).getByRole('alert').textContent).toMatch(/value/);
	await fireEvent.click(within(drawer).getByRole('button', { name: 'Edit filter user.id = u_1' }));
	expect(within(drawer).getByDisplayValue('u_1')).toBeTruthy();
	expect(within(drawer).queryByRole('alert')).toBeNull();
});

it('runs no search while a request is out, then runs again once it answered', async () => {
	const { onApply, rerender } = setup({ disabled: true });
	const button = (name: string) => screen.getByRole('button', { name }) as HTMLButtonElement;
	for (const name of ['Go', 'Remove Kind filter', 'Remove filter http.route', 'Clear all']) {
		expect(button(name).disabled, name).toBe(true);
	}
	await fireEvent.keyDown(screen.getByPlaceholderText('Search spans...'), { key: 'Enter' });

	await fireEvent.click(button('Add filter'));
	const drawer = await screen.findByRole('dialog');
	expect(
		(within(drawer).getByRole('button', { name: /^Apply/ }) as HTMLButtonElement).disabled
	).toBe(true);
	await fireEvent.keyDown(within(drawer).getByRole('textbox', { name: 'Trace ID' }), {
		key: 'Enter'
	});
	// Removing a filter inside the drawer only edits the draft, so it stays available.
	expect(
		(within(drawer).getByRole('button', { name: 'Remove filter http.route' }) as HTMLButtonElement)
			.disabled
	).toBe(false);
	expect(onApply).not.toHaveBeenCalled();
	expect(screen.getByRole('dialog')).toBeTruthy();

	await rerender({ disabled: false });
	await fireEvent.click(within(drawer).getByRole('button', { name: /^Apply/ }));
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
	const user = { key: 'user.id', value: '16', ...operatorFlags('=') };
	const later = { key: 'city', value: 'Kazan', ...operatorFlags('=') };
	const suggest = vi.fn().mockResolvedValue(['17']);
	const { onApply } = setup({
		search: '',
		attributes: attributeConfig([route, user, later], { operators: keyOperatorOptions }),
		suggest
	});
	await fireEvent.click(screen.getByRole('button', { name: 'Edit filter user.id = 16' }));
	await waitFor(() => expect(suggest).toHaveBeenCalled());
	const [prefix, target, signal] = suggest.mock.calls[0];
	expect(prefix.attributes).toEqual([route]);
	expect(prefix.values.kind).toBe('2');
	expect(target.key).toBe('user.id');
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

it('applies and clears the comparison in the advanced form', async () => {
	const { onApply } = setup({
		search: '',
		fields: [service],
		values: { serviceName: 'api', serviceOp: '!=' }
	});
	await fireEvent.click(screen.getByRole('button', { name: 'Add filter' }));
	const drawer = within(await screen.findByRole('dialog'));
	const select = drawer.getByLabelText('Service Operator') as HTMLSelectElement;
	expect(select.value).toBe('!=');
	await fireEvent.change(select, { target: { value: '!~=' } });
	await fireEvent.click(drawer.getByRole('button', { name: /^Apply 1/ }));
	expect(onApply.mock.lastCall?.[0].values).toEqual({ serviceName: 'api', serviceOp: '!~=' });
	await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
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
