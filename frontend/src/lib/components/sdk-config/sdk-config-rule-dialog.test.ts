import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';

const state = vi.hoisted(() => ({ framework: 'android' }));
const post = vi.hoisted(() => vi.fn().mockResolvedValue({}));
const put = vi.hoisted(() => vi.fn().mockResolvedValue({}));

vi.mock('$lib/api', () => ({ api: { get: vi.fn().mockResolvedValue(null), post, put } }));
vi.mock('$lib/state/projects.svelte', async (importOriginal) => ({
	...(await importOriginal<typeof import('$lib/state/projects.svelte')>()),
	projectsState: {
		currentProjectId: 'project-1',
		get currentProject() {
			return { id: 'project-1', framework: state.framework };
		},
		canWriteCurrentProject: true
	}
}));

import RuleDialog from './sdk-config-rule-dialog.svelte';
import LogTriggerBuilder from './log-trigger-builder.svelte';
import { BUILT_IN_ERROR_TRIGGER, PRESET_SIGNALS, type SdkConfigRule } from './sdk-config';

beforeEach(() => {
	state.framework = 'android';
	post.mockClear();
	put.mockClear();
});

afterEach(() => cleanup());

const button = (name: string | RegExp) => screen.getByRole('button', { name });
const radio = (name: RegExp) => screen.getByRole('radio', { name });
const nameInput = () => document.getElementById('sdk-rule-name') as HTMLInputElement;
const heading = () => screen.getAllByRole('heading', { level: 3 })[0].textContent?.trim();

describe('rule editor steps', () => {
	it('records every session in three clicks and skips the upload step', async () => {
		render(RuleDialog, { open: true, rule: null, onSaved: vi.fn() });
		expect(heading()).toBe('What should these devices record?');

		await fireEvent.click(radio(/^Every session, in full/));
		await fireEvent.click(button('Next'));
		expect(heading()).toBe('Which devices is this for?');
		expect(radio(/^Every device/).getAttribute('aria-checked')).toBe('true');

		await fireEvent.click(button('Next'));
		expect(nameInput().value).toBe('Record every session');
		expect(screen.getByText('Not needed: nothing waits on the device.')).toBeTruthy();

		await fireEvent.click(button('New Rule'));
		expect(post).toHaveBeenCalledTimes(1);
		const [url, body] = post.mock.calls[0];
		expect(url).toBe('/sdk-config/rules');
		expect(body.name).toBe('Record every session');
		expect(body.conditions).toEqual({});
		for (const key of PRESET_SIGNALS)
			expect(body.settings.signals[key]).toEqual({ mode: 'stream' });
		expect(body.settings.replay).toEqual({ mode: 'stream' });
	});

	it('asks for a choice before leaving the first step', async () => {
		render(RuleDialog, { open: true, rule: null, onSaved: vi.fn() });
		await fireEvent.click(button('Next'));
		expect(screen.getByText('Pick what these devices should record.')).toBeTruthy();
		expect(heading()).toBe('What should these devices record?');
	});

	it('keeps conditions and an added log trigger across steps and the JSON editor', async () => {
		render(RuleDialog, { open: true, rule: null, onSaved: vi.fn() });

		await fireEvent.click(radio(/^No change/));
		await fireEvent.click(button('Next'));
		expect(heading()).toBe('When should they upload what they kept?');
		await fireEvent.click(button('A log line appears'));
		await fireEvent.input(screen.getByPlaceholderText('payment failed'), {
			target: { value: 'Payment declined' }
		});
		await fireEvent.click(button('Add trigger'));
		expect(screen.getByText('Capture when "Payment declined" is logged')).toBeTruthy();

		await fireEvent.click(button('Next'));
		await fireEvent.click(radio(/^Only some devices/));
		await fireEvent.click(button('User'));
		await fireEvent.input(screen.getByPlaceholderText('value'), { target: { value: 'u-42' } });

		await fireEvent.click(button('Next'));
		await fireEvent.input(nameInput(), { target: { value: 'Checkout journey' } });
		await fireEvent.click(button('Edit as JSON'));
		await fireEvent.click(button('Back to the steps'));
		expect(screen.getByText('user.id equals u-42')).toBeTruthy();

		await fireEvent.click(button('New Rule'));
		const [, body] = post.mock.calls[0];
		expect(body.name).toBe('Checkout journey');
		expect(body.conditions).toEqual({ all: [{ key: 'user.id', op: 'eq', value: 'u-42' }] });
		expect(body.settings.signals).toBeUndefined();
		expect(body.settings.triggers).toHaveLength(1);
		expect(JSON.stringify(body.settings.triggers[0])).toContain('Payment declined');
	});

	it('switches the built-in error clip off with its patch', async () => {
		render(RuleDialog, { open: true, rule: null, onSaved: vi.fn() });
		await fireEvent.click(radio(/^Errors with context/));
		await fireEvent.click(button('Next'));
		await fireEvent.click(screen.getByRole('checkbox', { name: 'An error happens' }));
		await fireEvent.click(button('Next'));
		await fireEvent.click(button('Next'));
		await fireEvent.click(button('New Rule'));
		const [, body] = post.mock.calls[0];
		expect(body.settings.triggers).toEqual([{ id: BUILT_IN_ERROR_TRIGGER, enabled: false }]);
		expect(body.settings.replay).toEqual({ mode: 'buffer' });
	});

	it('opens a saved rule on its summary and saves it unchanged through the JSON editor', async () => {
		const rule: SdkConfigRule = {
			id: 7,
			name: 'Quiet logs in production',
			position: 0,
			enabled: true,
			conditions: { all: [{ key: 'deployment.environment.name', op: 'eq', value: 'production' }] },
			settings: { schemaVersion: 1, signals: { console: { mode: 'buffer', minSeverity: 'warn' } } },
			updatedAt: '2026-11-27T10:00:00Z'
		};
		render(RuleDialog, { open: true, rule, onSaved: vi.fn() });
		expect(screen.getByText('Kept on the device: Console.')).toBeTruthy();

		await fireEvent.input(nameInput(), { target: { value: 'Quiet logs everywhere' } });
		await fireEvent.click(button('Edit as JSON'));
		await fireEvent.click(button('Back to the steps'));
		await fireEvent.click(button(/^Step 1/));
		expect(radio(/^Signal by signal/).getAttribute('aria-checked')).toBe('true');

		await fireEvent.click(button('Update Rule'));
		const [url, body] = put.mock.calls[0];
		expect(url).toBe('/sdk-config/rules/7');
		expect(body.name).toBe('Quiet logs everywhere');
		expect(body.conditions).toEqual(rule.conditions);
		expect(body.settings).toEqual(rule.settings);
	});

	it('says that video replay on Flutter needs the traceway_video add-on', async () => {
		state.framework = 'flutter';
		render(RuleDialog, { open: true, rule: null, onSaved: vi.fn() });

		const hint = screen.getByText('Replay type').nextElementSibling?.textContent ?? '';
		expect(hint).toContain('traceway_video');
		expect(hint).toContain('wireframe');
	});
});

describe('log-line trigger builder', () => {
	it.each(['browser', 'flutter', 'ios', 'android'] as const)(
		'offers a minimum level on %s, whose logs all carry one',
		(platform) => {
			render(LogTriggerBuilder, { platform, onAdd: vi.fn() });
			expect(screen.getByText('any level')).toBeTruthy();
		}
	);
});
