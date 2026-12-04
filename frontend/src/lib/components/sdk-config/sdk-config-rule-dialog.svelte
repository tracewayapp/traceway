<script lang="ts">
	import { untrack } from 'svelte';
	import SdkVersionWarning from './sdk-version-warning.svelte';
	import * as Sheet from '$lib/components/ui/sheet';
	import * as Select from '$lib/components/ui/select';
	import { Button } from '$lib/components/ui/button';
	import { Checkbox } from '$lib/components/ui/checkbox';
	import { Input } from '$lib/components/ui/input';
	import { Label } from '$lib/components/ui/label';
	import { Switch } from '$lib/components/ui/switch';
	import { CodeEditor } from '$lib/components/ui/code-editor';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import { ArrowLeft, ArrowRight, Check, Info, Plus, Trash2, X } from '@lucide/svelte';
	import { toast } from 'svelte-sonner';
	import { api } from '$lib/api';
	import { getErrorMessage, getErrorStatus } from '$lib/utils/errors';
	import { isBrowserFramework, projectsState } from '$lib/state/projects.svelte';
	import LogTriggerBuilder from './log-trigger-builder.svelte';
	import SequenceTriggerBuilder from './sequence-trigger-builder.svelte';
	import {
		BROWSER_ONLY_SIGNALS,
		BUILT_IN_ERROR_TRIGGER,
		CONDITION_OPS,
		PRESET_SIGNALS,
		REPLAY_IMAGES_HINTS,
		REPLAY_IMAGES_LABELS,
		SIGNALS,
		suggestedKeysFor,
		TRIGGER_TEMPLATES,
		fitsForm,
		jsonOnlyFields,
		mergeFormSettings,
		withTrigger,
		buildRuleConditions,
		conditionText,
		errorClipEnabled,
		isNumericOp,
		isRecordingSequence,
		optionalNumber,
		presetModes,
		presetOf,
		recordsNativeWireframe,
		sdkPlatform,
		signalsFor,
		summarizeConditions,
		summarizeSettings,
		triggerLabel,
		withErrorClip,
		type CaptureMode,
		type ConditionOp,
		type ConditionRow,
		type Mode,
		type RecordPreset,
		type ReplayImages,
		type SdkConfigRule,
		type SettingsDocument
	} from './sdk-config';

	interface Props {
		open: boolean;
		rule: SdkConfigRule | null;
		/** Trigger ids the project's other rules use; a trigger added here gets an id none of them has. */
		otherTriggerIds?: string[];
		onSaved: () => void;
	}

	let { open = $bindable(), rule, otherTriggerIds = [], onSaved }: Props = $props();
	let platform = $derived(sdkPlatform(projectsState.currentProject?.framework));
	let flutter = $derived(platform === 'flutter');
	// An app SDK (Flutter, iOS, Android, React Native): taps, screens and app logs instead of clicks, pages and
	// console calls.
	let app = $derived(platform !== 'browser');
	// Recorded sequences match clicks, hovers and navigation, which the browser and app SDKs report.
	let recordsSequences = $derived(
		!!projectsState.currentProject &&
			(isBrowserFramework(projectsState.currentProject.framework) || app)
	);
	// The log-line builder makes the log-line template with the user's own text, and the error clip has its own row.
	let momentTemplates = $derived(
		TRIGGER_TEMPLATES.filter(
			(t) => t.trigger.id !== BUILT_IN_ERROR_TRIGGER && !t.logLine && (!app || !t.browserOnly)
		)
	);

	type Choice = 'inherit' | Mode;
	type Step = 'record' | 'upload' | 'who' | 'review';

	const STEPS: Array<{ key: Step; label: string }> = [
		{ key: 'record', label: 'What to record' },
		{ key: 'upload', label: 'When to upload' },
		{ key: 'who', label: 'Who' },
		{ key: 'review', label: 'Review' }
	];
	const CHOICES: Array<{ value: Choice; label: string }> = [
		{ value: 'inherit', label: 'Unchanged' },
		{ value: 'off', label: 'Off' },
		{ value: 'buffer', label: 'Kept' },
		{ value: 'stream', label: 'Sent' }
	];
	const QUICK_CONDITIONS: Array<{ label: string; key: string; op: ConditionOp }> = [
		{ label: 'App version', key: 'service.version', op: 'eq' },
		{ label: 'User', key: 'user.id', op: 'eq' },
		{ label: 'Environment', key: 'deployment.environment.name', op: 'eq' },
		{ label: 'Operating system', key: 'os.name', op: 'eq' },
		{ label: 'Any attribute', key: '', op: 'eq' }
	];

	let step = $state<Step>('record');
	let preset = $state<RecordPreset | null>(null);
	let audience = $state<'all' | 'some'>('all');
	let showJson = $state(false);
	let showLogBuilder = $state(false);

	let name = $state('');
	let formTriggers = $state<unknown[]>([]);
	let enabled = $state(true);
	let rows = $state<ConditionRow[]>([]);
	let rolloutPercent = $state<number | null | undefined>(undefined);
	let rolloutBy = $state('');
	let baselinePercent = $state<number | null | undefined>(undefined);
	let editAsJson = $state(false);
	let signalChoices = $state<Record<string, Choice>>({});
	let shownSignals = $state(SIGNALS);
	let replayChoice = $state<Choice>('inherit');
	let captureModeChoice = $state<'inherit' | CaptureMode>('inherit');
	let showCaptureMode = $state(false);
	let imagesChoice = $state<'inherit' | ReplayImages>('inherit');
	let sessionsChoice = $state<'inherit' | 'on' | 'off'>('inherit');
	let collectionChoice = $state<'inherit' | 'on' | 'off'>('inherit');
	let metricsChoice = $state<'inherit' | 'on' | 'off'>('inherit');
	let metricsSamplePercent = $state<number | null | undefined>(undefined);
	let settingsJson = $state('');
	// The document the form was loaded from: saving from the form keeps the fields only the JSON editor shows.
	let loadedSettings = $state<SettingsDocument>({ schemaVersion: 1 });
	let jsonOnly = $derived(jsonOnlyFields(loadedSettings));
	let saving = $state(false);
	let dialogError = $state('');

	const toggleLabels = { inherit: 'Unchanged', on: 'On', off: 'Off' };
	const captureModeLabels: Record<'inherit' | CaptureMode, string> = {
		inherit: 'Unchanged',
		video: 'Video',
		wireframe: 'Wireframe'
	};
	const imagesLabels: Record<'inherit' | ReplayImages, string> = {
		inherit: 'Unchanged',
		...REPLAY_IMAGES_LABELS
	};

	let replayHint = $derived(
		flutter
			? 'Screen recording or wireframe'
			: recordsNativeWireframe(platform)
				? 'Wireframe of the view hierarchy'
				: 'rrweb recording'
	);

	let presets = $derived<Array<{ value: RecordPreset; label: string; hint: string; tag?: string }>>(
		[
			{
				value: 'everything',
				label: 'Every session, in full',
				hint: `Every error, log line, request, ${app ? 'screen change and tap' : 'page change and click'}, and the whole replay, as they happen.`
			},
			{
				value: 'context',
				label: 'Errors with context',
				tag: 'App default',
				hint: 'Errors as they happen. The rest waits on the device and is uploaded with an error: up to 10 minutes of it and a replay clip.'
			},
			{
				value: 'errors',
				label: 'Errors only',
				hint: 'Errors and messages, without what led up to them. No replay.'
			},
			{
				value: 'custom',
				label: 'Signal by signal',
				hint: 'Choose sent, kept or off for each signal.'
			},
			{
				value: 'unchanged',
				label: 'No change',
				hint: 'Keep what earlier rules and the app set. Pick this to only add upload moments or other settings.'
			}
		]
	);

	// Only opening the dialog, or opening it on another rule, loads it. The load reads back form state it writes, so
	// tracking it would reload the rule and drop what was typed.
	$effect(() => {
		if (!open) return;
		const current = rule;
		untrack(() => loadRule(current));
	});

	function loadRule(current: SdkConfigRule | null) {
		dialogError = '';
		name = current?.name ?? '';
		enabled = current?.enabled ?? true;
		rows = (current?.conditions.all ?? []).map((c) => ({
			key: c.key,
			op: c.op,
			value: conditionText(c),
			original: c
		}));
		rolloutPercent = current?.conditions.rollout?.percent;
		rolloutBy = current?.conditions.rollout?.by ?? '';
		audience = rows.length > 0 || optionalNumber(rolloutPercent) !== undefined ? 'some' : 'all';
		const settings = current?.settings ?? { schemaVersion: 1 };
		editAsJson = !fitsForm(settings);
		loadForm(editAsJson ? { schemaVersion: 1 } : settings);
		settingsJson = JSON.stringify(settings, null, 2);
		preset = current ? (editAsJson ? 'custom' : presetOf(settings)) : null;
		showJson = editAsJson;
		showLogBuilder = false;
		// A saved rule opens on its summary, where each part has its own Edit link.
		step = current ? 'review' : 'record';
	}

	function loadForm(settings: SettingsDocument) {
		loadedSettings = JSON.parse(JSON.stringify(settings));
		formTriggers = JSON.parse(JSON.stringify(settings.triggers ?? []));
		baselinePercent =
			settings.sessions?.baselineSampleRate === undefined
				? undefined
				: settings.sessions.baselineSampleRate * 100;
		const next: Record<string, Choice> = {};
		for (const signal of SIGNALS)
			next[signal.key] = settings.signals?.[signal.key]?.mode ?? 'inherit';
		signalChoices = next;
		// An app project is not offered the browser-only signals, but a rule that already sets one keeps
		// showing it, so the form can still change it.
		shownSignals = app
			? [
					...signalsFor(platform),
					...SIGNALS.filter(
						(signal) => BROWSER_ONLY_SIGNALS.has(signal.key) && next[signal.key] !== 'inherit'
					)
				]
			: SIGNALS;
		replayChoice = settings.replay?.mode ?? 'inherit';
		captureModeChoice = settings.replay?.captureMode ?? 'inherit';
		// Only the Flutter SDK reads the replay type, but a rule that already sets one keeps showing it.
		showCaptureMode = flutter || captureModeChoice !== 'inherit';
		imagesChoice = settings.replay?.images ?? 'inherit';
		sessionsChoice =
			settings.sessions?.enabled === undefined
				? 'inherit'
				: settings.sessions.enabled
					? 'on'
					: 'off';
		collectionChoice = settings.enabled === undefined ? 'inherit' : settings.enabled ? 'on' : 'off';
		metricsChoice =
			settings.metrics?.enabled === undefined ? 'inherit' : settings.metrics.enabled ? 'on' : 'off';
		metricsSamplePercent =
			settings.metrics?.sampleRate === undefined ? undefined : settings.metrics.sampleRate * 100;
	}

	function formFields(): SettingsDocument {
		const settings: SettingsDocument = { schemaVersion: 1 };
		if (formTriggers.length) settings.triggers = formTriggers;
		const signals: NonNullable<SettingsDocument['signals']> = {};
		for (const [key, choice] of Object.entries(signalChoices)) {
			if (choice !== 'inherit') signals[key] = { mode: choice };
		}
		if (Object.keys(signals).length > 0) settings.signals = signals;
		const replay: NonNullable<SettingsDocument['replay']> = {};
		if (replayChoice !== 'inherit') replay.mode = replayChoice;
		if (captureModeChoice !== 'inherit') replay.captureMode = captureModeChoice;
		if (imagesChoice !== 'inherit') replay.images = imagesChoice;
		if (Object.keys(replay).length > 0) settings.replay = replay;
		if (sessionsChoice !== 'inherit') settings.sessions = { enabled: sessionsChoice === 'on' };
		const baseline = optionalNumber(baselinePercent);
		if (baseline !== undefined)
			settings.sessions = { ...settings.sessions, baselineSampleRate: baseline / 100 };
		if (collectionChoice !== 'inherit') settings.enabled = collectionChoice === 'on';
		if (metricsChoice !== 'inherit') settings.metrics = { enabled: metricsChoice === 'on' };
		const metricsSample = optionalNumber(metricsSamplePercent);
		if (metricsSample !== undefined)
			settings.metrics = { ...settings.metrics, sampleRate: metricsSample / 100 };
		return settings;
	}

	function formSettings(): SettingsDocument {
		return mergeFormSettings(loadedSettings, formFields());
	}

	function choosePreset(next: RecordPreset) {
		preset = next;
		dialogError = '';
		if (next === 'custom') return;
		const choices: Record<string, Choice> = { ...signalChoices };
		for (const key of PRESET_SIGNALS) choices[key] = 'inherit';
		replayChoice = 'inherit';
		if (next !== 'unchanged') {
			const modes = presetModes(next);
			for (const key of PRESET_SIGNALS) choices[key] = modes[key];
			replayChoice = modes.replay;
		}
		signalChoices = choices;
	}

	function setAll(choice: Choice) {
		const choices: Record<string, Choice> = { ...signalChoices };
		for (const signal of shownSignals) choices[signal.key] = choice;
		signalChoices = choices;
		replayChoice = choice;
	}

	// With every signal and replay sent as it happens, nothing waits on the device for an upload moment.
	let everythingSent = $derived(
		PRESET_SIGNALS.every((key) => signalChoices[key] === 'stream') && replayChoice === 'stream'
	);
	let errorClipOn = $derived(errorClipEnabled(formTriggers));
	let addedMoments = $derived(
		formTriggers.filter(
			(t) => (t as { id?: unknown })?.id !== BUILT_IN_ERROR_TRIGGER && !isRecordingSequence(t)
		)
	);
	let sequenceCount = $derived(formTriggers.filter(isRecordingSequence).length);
	let visibleSteps = $derived(STEPS.filter((s) => !(s.key === 'upload' && everythingSent)));
	let stepIndex = $derived(STEPS.findIndex((s) => s.key === step));

	function sequences(): unknown[] {
		return formTriggers.filter(isRecordingSequence);
	}

	function setSequences(next: unknown[]) {
		formTriggers = [...formTriggers.filter((t) => !isRecordingSequence(t)), ...next];
	}

	function addMoment(trigger: Record<string, unknown>) {
		formTriggers = withTrigger(formTriggers as Array<{ id?: unknown }>, trigger, otherTriggerIds);
		showLogBuilder = false;
	}

	function removeMoment(trigger: unknown) {
		formTriggers = formTriggers.filter((t) => t !== trigger);
	}

	function switchToJson() {
		settingsJson = JSON.stringify(formSettings(), null, 2);
		editAsJson = true;
	}

	function switchToForm() {
		let parsed: SettingsDocument;
		try {
			parsed = JSON.parse(settingsJson);
		} catch {
			dialogError = 'The JSON does not parse; fix it before going back to the steps.';
			return;
		}
		if (!fitsForm(parsed)) {
			dialogError =
				'The settings must be an object whose sections are objects and whose triggers are a list.';
			return;
		}
		dialogError = '';
		loadForm(parsed);
		preset = presetOf(parsed);
		editAsJson = false;
	}

	function toggleJson() {
		if (showJson) {
			switchToForm();
			if (editAsJson) return;
			showJson = false;
		} else {
			switchToJson();
			showJson = true;
		}
	}

	function suggestedName(): string {
		const base: Record<RecordPreset, string> = {
			everything: 'Record every session',
			context: 'Errors with context',
			errors: 'Errors only',
			custom: 'Custom collection',
			unchanged: 'Upload moments'
		};
		const label = base[preset ?? 'custom'];
		return audience === 'some' ? `${label} for some devices` : label;
	}

	function goTo(target: Step) {
		if (target === step) return;
		if (editAsJson && (target === 'record' || target === 'upload')) {
			switchToForm();
			if (editAsJson) return;
			showJson = false;
		}
		if (preset === null && target !== 'record') {
			dialogError = 'Pick what these devices should record.';
			step = 'record';
			return;
		}
		if (target === 'review' && !name.trim()) name = suggestedName();
		dialogError = '';
		step = target;
	}

	function move(delta: number) {
		const keys = visibleSteps.map((s) => s.key);
		const at = keys.indexOf(step);
		const target = keys[Math.min(keys.length - 1, Math.max(0, (at === -1 ? 0 : at) + delta))];
		goTo(target);
	}

	let whoSummary = $derived(
		audience === 'all'
			? 'Every device'
			: summarizeConditions(buildRuleConditions(rows, rolloutPercent, rolloutBy)).replace(
					/^All clients$/,
					'Every device'
				)
	);

	let recordSummary = $derived.by(() => {
		switch (preset) {
			case 'everything':
				return 'Every session in full: every signal and the whole replay, as they happen.';
			case 'context':
				return 'Errors as they happen. The rest waits on the device and is uploaded with an error, with a replay clip.';
			case 'errors':
				return 'Only errors and messages. Nothing around them, no replay.';
			case 'unchanged':
				return 'No change: what earlier rules and the app set.';
			default: {
				const groups: Record<Mode, string[]> = { stream: [], buffer: [], off: [] };
				for (const signal of shownSignals) {
					const choice = signalChoices[signal.key];
					if (choice && choice !== 'inherit') groups[choice].push(signal.label);
				}
				if (replayChoice !== 'inherit') groups[replayChoice].push('Replay');
				const parts: string[] = [];
				if (groups.stream.length) parts.push(`Sent as it happens: ${groups.stream.join(', ')}`);
				if (groups.buffer.length) parts.push(`Kept on the device: ${groups.buffer.join(', ')}`);
				if (groups.off.length) parts.push(`Off: ${groups.off.join(', ')}`);
				return parts.length ? parts.join('. ') + '.' : 'No change to any signal.';
			}
		}
	});

	let uploadSummary = $derived.by(() => {
		if (everythingSent) return 'Not needed: nothing waits on the device.';
		const moments: string[] = [];
		if (errorClipOn) moments.push('An error happens');
		for (const trigger of formTriggers) {
			if ((trigger as { id?: unknown })?.id === BUILT_IN_ERROR_TRIGGER) continue;
			moments.push(triggerLabel(trigger));
		}
		return moments.length
			? moments.join(' · ')
			: 'Only when someone starts a capture. Kept data is otherwise deleted on the device.';
	});

	let otherSummary = $derived.by(() => {
		const fields = formFields();
		const extras: SettingsDocument = { schemaVersion: 1 };
		if (fields.enabled !== undefined) extras.enabled = fields.enabled;
		if (fields.sessions) extras.sessions = fields.sessions;
		if (fields.metrics) extras.metrics = fields.metrics;
		const replay = { ...fields.replay };
		delete replay.mode;
		if (Object.keys(replay).length > 0) extras.replay = replay;
		const text = summarizeSettings(extras);
		return text === 'No changes' ? '' : text;
	});

	async function save() {
		const projectId = projectsState.currentProjectId;
		if (!projectId) return;
		let settings: SettingsDocument;
		if (editAsJson) {
			try {
				settings = JSON.parse(settingsJson);
			} catch {
				dialogError = 'Settings must be valid JSON.';
				return;
			}
		} else {
			settings = formSettings();
		}
		if (!name.trim()) name = suggestedName();
		saving = true;
		dialogError = '';
		const body = {
			name,
			enabled,
			conditions: audience === 'all' ? {} : buildRuleConditions(rows, rolloutPercent, rolloutBy),
			settings
		};
		try {
			if (rule) {
				await api.put(`/sdk-config/rules/${rule.id}`, body, { projectId });
				toast.success('Successfully updated the Rule', { position: 'top-center' });
			} else {
				await api.post('/sdk-config/rules', body, { projectId });
				toast.success('Successfully created the Rule', { position: 'top-center' });
			}
			open = false;
			onSaved();
		} catch (e) {
			if (getErrorStatus(e) !== 403) {
				dialogError = getErrorMessage(e) || 'Failed to save the rule';
			}
		} finally {
			saving = false;
		}
	}
</script>

<datalist id="sdk-config-keys">
	{#each suggestedKeysFor(platform) as key (key)}
		<option value={key}></option>
	{/each}
</datalist>

{#snippet modePicker(label: string, value: Choice, set: (choice: Choice) => void)}
	<div role="radiogroup" aria-label={label} class="flex shrink-0 gap-0.5 rounded-md bg-muted p-0.5">
		{#each CHOICES as choice (choice.value)}
			<button
				type="button"
				role="radio"
				aria-checked={value === choice.value}
				disabled={saving}
				onclick={() => set(choice.value)}
				class="rounded px-2.5 py-1 text-xs transition-colors {value === choice.value
					? choice.value === 'stream'
						? 'bg-primary text-primary-foreground'
						: choice.value === 'buffer'
							? 'bg-amber-600 text-white'
							: 'bg-background text-foreground shadow-sm'
					: 'text-muted-foreground hover:text-foreground'}"
			>
				{choice.label}
			</button>
		{/each}
	</div>
{/snippet}

{#snippet selectRow(
	label: string,
	hint: string,
	labels: Record<string, string>,
	value: string,
	set: (value: string) => void
)}
	<div class="flex items-center justify-between gap-3">
		<div class="min-w-0">
			<div class="text-sm">{label}</div>
			<div class="text-xs text-muted-foreground">{hint}</div>
		</div>
		<Select.Root type="single" {value} onValueChange={set} disabled={saving}>
			<Select.Trigger class="w-32" aria-label={label}>{labels[value]}</Select.Trigger>
			<Select.Content>
				{#each Object.entries(labels) as [option, text] (option)}
					<Select.Item value={option}>{text}</Select.Item>
				{/each}
			</Select.Content>
		</Select.Root>
	</div>
{/snippet}

<Sheet.Root bind:open>
	<Sheet.Content
		side="right"
		class="flex w-full flex-col gap-0 overflow-y-auto sm:w-[760px] sm:max-w-[min(760px,100vw)]"
		interactOutsideBehavior={saving ? 'ignore' : 'close'}
	>
		<Sheet.Header class="border-b px-6 pb-4">
			<Sheet.Title>{rule ? 'Edit Rule' : 'New Rule'}</Sheet.Title>
			<Sheet.Description>
				Pick what devices record, when they upload what they kept, and which devices this is for.
			</Sheet.Description>
			<SdkVersionWarning compact />
		</Sheet.Header>

		<form
			class="flex flex-1 flex-col gap-6 px-6 py-5"
			onsubmit={(e) => {
				e.preventDefault();
				if (step === 'review' || rule) save();
				else move(1);
			}}
		>
			<ol class="grid grid-cols-4 gap-2">
				{#each STEPS as item, index (item.key)}
					{@const skipped = item.key === 'upload' && everythingSent}
					<li>
						<button
							type="button"
							onclick={() => goTo(item.key)}
							aria-current={step === item.key ? 'step' : undefined}
							disabled={saving}
							class="w-full border-t-[3px] pt-2 text-left {step === item.key
								? 'border-primary'
								: index < stepIndex
									? 'border-primary/50'
									: 'border-border'}"
						>
							<span
								class="block text-xs {step === item.key ? 'text-primary' : 'text-muted-foreground'}"
							>
								Step {index + 1}{skipped ? ' · not needed' : ''}
							</span>
							<span
								class="block text-sm font-medium {step === item.key || index < stepIndex
									? 'text-foreground'
									: 'text-muted-foreground'} {skipped ? 'line-through' : ''}"
							>
								{item.label}
							</span>
						</button>
					</li>
				{/each}
			</ol>

			<ErrorAlert error={dialogError} />

			{#if !editAsJson && jsonOnly.length > 0 && (step === 'record' || step === 'upload')}
				<p class="flex gap-2 rounded-md border bg-muted/40 px-3 py-2 text-xs text-muted-foreground">
					<Info class="mt-px h-3.5 w-3.5 shrink-0" />
					<span>
						This rule also sets <span class="font-mono">{jsonOnly.join(', ')}</span>, which only the
						JSON editor shows. Saving keeps {jsonOnly.length === 1
							? 'it as it is'
							: 'them as they are'}.
					</span>
				</p>
			{/if}

			{#if step === 'record'}
				<section class="space-y-4">
					<div>
						<h3 class="text-lg font-semibold">What should these devices record?</h3>
						<p class="text-sm text-muted-foreground">
							To record every session, pick the first option.
						</p>
					</div>
					<div role="radiogroup" aria-label="What to record" class="grid gap-2">
						{#each presets as option (option.value)}
							<button
								type="button"
								role="radio"
								aria-checked={preset === option.value}
								disabled={saving}
								onclick={() => choosePreset(option.value)}
								class="flex items-start gap-3 rounded-lg border p-3 text-left transition-colors {preset ===
								option.value
									? 'border-primary bg-primary/15 ring-1 ring-primary'
									: 'hover:bg-muted/50'}"
							>
								<span
									class="mt-0.5 flex h-4 w-4 shrink-0 items-center justify-center rounded-full border-2 {preset ===
									option.value
										? 'border-primary'
										: 'border-muted-foreground/50'}"
								>
									{#if preset === option.value}<span class="h-1.5 w-1.5 rounded-full bg-primary"
										></span>{/if}
								</span>
								<span class="min-w-0 flex-1">
									<span class="flex items-center gap-2 text-sm font-medium">
										{option.label}
										{#if option.tag}<span
												class="rounded-full border px-2 text-[11px] font-normal text-muted-foreground"
												>{option.tag}</span
											>{/if}
									</span>
									<span class="block text-xs text-muted-foreground">{option.hint}</span>
								</span>
							</button>
						{/each}
					</div>

					{#if preset === 'custom'}
						<div class="space-y-3 rounded-lg border p-4">
							<p class="text-xs text-muted-foreground">
								<strong>Sent</strong> goes to Traceway as it happens. <strong>Kept</strong> stays on
								the device for up to 10 minutes and is uploaded by the moments of the next step.
								<strong>Off</strong> is dropped on the device. <strong>Unchanged</strong> leaves it to
								earlier rules and the app.
							</p>
							<div class="flex flex-wrap items-center gap-2">
								<span class="text-sm text-muted-foreground">Set every signal to</span>
								{#each [...CHOICES].reverse() as choice (choice.value)}
									<Button
										type="button"
										variant="outline"
										size="sm"
										disabled={saving}
										onclick={() => setAll(choice.value)}>{choice.label}</Button
									>
								{/each}
							</div>
							<div class="divide-y">
								{#each shownSignals as signal (signal.key)}
									<div class="flex items-center justify-between gap-3 py-2">
										<div class="min-w-0">
											<div class="text-sm">{signal.label}</div>
											<div class="text-xs text-muted-foreground">{signal.hint}</div>
										</div>
										{@render modePicker(
											signal.label,
											signalChoices[signal.key] ?? 'inherit',
											(choice) => (signalChoices[signal.key] = choice)
										)}
									</div>
								{/each}
								<div class="flex items-center justify-between gap-3 py-2">
									<div class="min-w-0">
										<div class="text-sm">Replay</div>
										<div class="text-xs text-muted-foreground">{replayHint}</div>
									</div>
									{@render modePicker('Replay', replayChoice, (choice) => (replayChoice = choice))}
								</div>
							</div>
						</div>
					{/if}

					<details class="group rounded-lg border">
						<summary class="cursor-pointer px-4 py-3 text-sm font-medium">
							More settings
							<span class="ml-1 font-normal text-muted-foreground"
								>(replay images, sessions, metrics, sampling, kill switch)</span
							>
						</summary>
						<div class="space-y-4 border-t px-4 py-4">
							{#if showCaptureMode}
								{@render selectRow(
									'Replay type',
									flutter
										? 'A wireframe of the widget tree, or video with the traceway_video add-on (a wireframe without it)'
										: 'Flutter SDK only',
									captureModeLabels,
									captureModeChoice,
									(value) => (captureModeChoice = value as 'inherit' | CaptureMode)
								)}
							{/if}
							{@render selectRow(
								'Replay images',
								REPLAY_IMAGES_HINTS[platform],
								imagesLabels,
								imagesChoice,
								(value) => (imagesChoice = value as 'inherit' | ReplayImages)
							)}
							{@render selectRow(
								'Sessions',
								'Session start and end',
								toggleLabels,
								sessionsChoice,
								(value) => (sessionsChoice = value as 'inherit' | 'on' | 'off')
							)}
							{@render selectRow(
								'Performance metrics',
								'Aggregated on the device, one small upload per flush',
								toggleLabels,
								metricsChoice,
								(value) => (metricsChoice = value as 'inherit' | 'on' | 'off')
							)}
							{@render selectRow(
								'All collection',
								'Off sends nothing at all, captures included',
								toggleLabels,
								collectionChoice,
								(value) => (collectionChoice = value as 'inherit' | 'on' | 'off')
							)}
							<div class="space-y-2">
								<div class="flex items-center justify-between gap-3">
									<Label for="sdk-rule-baseline">Healthy session sample (%)</Label>
									<Button
										type="button"
										variant="outline"
										size="sm"
										disabled={saving}
										onclick={() => (baselinePercent = 1)}>Use 1% baseline</Button
									>
								</div>
								<Input
									id="sdk-rule-baseline"
									type="number"
									min="0"
									max="100"
									step="0.1"
									bind:value={baselinePercent}
									placeholder="Unchanged (0% by default)"
									disabled={saving}
								/>
								<p class="text-xs text-muted-foreground">
									Breadcrumbs and request spans of this share of sessions are sent even without an
									error. Replay is not included.
								</p>
							</div>
							<div class="space-y-2">
								<Label for="sdk-rule-metrics-sample">Sessions that record metrics (%)</Label>
								<Input
									id="sdk-rule-metrics-sample"
									type="number"
									min="0"
									max="100"
									step="0.1"
									bind:value={metricsSamplePercent}
									placeholder="Unchanged (100% by default)"
									disabled={saving}
								/>
								<p class="text-xs text-muted-foreground">
									Counts are scaled back up by the sample rate, so charts stay comparable. Use 0 for
									none, or at least 0.1.
								</p>
							</div>
						</div>
					</details>
				</section>
			{:else if step === 'upload'}
				<section class="space-y-4">
					<div>
						<h3 class="text-lg font-semibold">When should they upload what they kept?</h3>
						<p class="text-sm text-muted-foreground">
							Kept data leaves the device only at these moments, and only from the device where it
							happened.
						</p>
					</div>
					{#if everythingSent}
						<p class="rounded-md border bg-muted/40 px-3 py-2 text-sm text-muted-foreground">
							Every session is already sent in full, so nothing waits on the device. You can skip
							this step.
						</p>
					{/if}

					<div class="flex items-start gap-3 rounded-lg border p-3">
						<Checkbox
							aria-label="An error happens"
							checked={errorClipOn}
							onCheckedChange={(checked) =>
								(formTriggers = withErrorClip(formTriggers, checked === true))}
							disabled={saving}
							class="mt-0.5"
						/>
						<div class="min-w-0">
							<Label
								class="cursor-pointer text-sm font-medium"
								onclick={() => {
									if (!saving) formTriggers = withErrorClip(formTriggers, !errorClipOn);
								}}>An error happens</Label
							>
							<p class="text-xs text-muted-foreground">
								Built in. Uploads up to 10 minutes of kept data and a 30-second replay clip.
							</p>
						</div>
					</div>

					{#if addedMoments.length > 0}
						<ul class="divide-y rounded-lg border">
							{#each addedMoments as moment, index (index)}
								<li class="flex items-center gap-3 px-3 py-2">
									<span class="min-w-0 flex-1 truncate text-sm">{triggerLabel(moment)}</span>
									<Button
										type="button"
										variant="ghost"
										size="icon"
										aria-label="Remove {triggerLabel(moment)}"
										onclick={() => removeMoment(moment)}
										disabled={saving}
									>
										<Trash2 class="h-4 w-4" />
									</Button>
								</li>
							{/each}
						</ul>
					{/if}

					<div class="space-y-2">
						<div class="text-sm font-medium">Add a moment</div>
						<div class="flex flex-wrap gap-2">
							<Button
								type="button"
								variant="outline"
								size="sm"
								disabled={saving}
								onclick={() => (showLogBuilder = !showLogBuilder)}
							>
								<Plus class="mr-1 h-3.5 w-3.5" />
								A log line appears
							</Button>
							{#each momentTemplates as template (template.label)}
								<Button
									type="button"
									variant="outline"
									size="sm"
									disabled={saving}
									onclick={() => addMoment(template.trigger)}
								>
									<Plus class="mr-1 h-3.5 w-3.5" />
									{String(template.trigger.name)}
								</Button>
							{/each}
						</div>
					</div>

					{#if showLogBuilder}
						<LogTriggerBuilder disabled={saving} onAdd={addMoment} {platform} />
					{/if}

					{#if recordsSequences}
						<SequenceTriggerBuilder
							bind:triggers={sequences, setSequences}
							disabled={saving}
							{platform}
						/>
					{/if}
				</section>
			{:else if step === 'who'}
				<section class="space-y-4">
					<div>
						<h3 class="text-lg font-semibold">Which devices is this for?</h3>
						<p class="text-sm text-muted-foreground">
							A device that matches gets this rule. When two rules disagree, the lower one in the
							list wins.
						</p>
					</div>
					<div role="radiogroup" aria-label="Which devices" class="grid gap-2 sm:grid-cols-2">
						{#each [{ value: 'all', label: 'Every device', hint: 'Every install of the app' }, { value: 'some', label: 'Only some devices', hint: 'By version, user, environment or any attribute' }] as option (option.value)}
							<button
								type="button"
								role="radio"
								aria-checked={audience === option.value}
								disabled={saving}
								onclick={() => (audience = option.value as 'all' | 'some')}
								class="rounded-lg border p-3 text-left transition-colors {audience === option.value
									? 'border-primary bg-primary/15 ring-1 ring-primary'
									: 'hover:bg-muted/50'}"
							>
								<span class="block text-sm font-medium">{option.label}</span>
								<span class="block text-xs text-muted-foreground">{option.hint}</span>
							</button>
						{/each}
					</div>

					{#if audience === 'some'}
						<div class="space-y-3 rounded-lg border p-4">
							<div class="flex flex-wrap items-center gap-2">
								<span class="text-sm text-muted-foreground">Match by</span>
								{#each QUICK_CONDITIONS as quick (quick.label)}
									<Button
										type="button"
										variant="outline"
										size="sm"
										disabled={saving}
										onclick={() => (rows = [...rows, { key: quick.key, op: quick.op, value: '' }])}
									>
										<Plus class="mr-1 h-3.5 w-3.5" />
										{quick.label}
									</Button>
								{/each}
							</div>
							{#each rows as row, index (index)}
								<div class="flex items-center gap-2">
									<Input
										class="min-w-0 flex-[3]"
										list="sdk-config-keys"
										placeholder="user.id"
										aria-label="Attribute"
										bind:value={row.key}
										disabled={saving}
									/>
									<Select.Root type="single" bind:value={row.op} disabled={saving}>
										<Select.Trigger class="w-40 shrink-0" aria-label="Operator">
											{CONDITION_OPS.find((o) => o.value === row.op)?.label ?? row.op}
										</Select.Trigger>
										<Select.Content>
											{#each CONDITION_OPS as option (option.value)}
												<Select.Item value={option.value}>{option.label}</Select.Item>
											{/each}
										</Select.Content>
									</Select.Root>
									{#if CONDITION_OPS.find((o) => o.value === row.op)?.needsValue !== 'none'}
										<Input
											class="min-w-0 flex-[2]"
											aria-label="Value"
											placeholder={row.op === 'version'
												? '>=2.4 <3'
												: row.op === 'in' || row.op === 'not_in'
													? 'a, b, c'
													: isNumericOp(row.op)
														? 'number'
														: 'value'}
											bind:value={row.value}
											disabled={saving}
										/>
									{/if}
									<Button
										type="button"
										variant="ghost"
										size="icon"
										aria-label="Remove condition"
										onclick={() => (rows = rows.filter((_, i) => i !== index))}
										disabled={saving}
									>
										<X class="h-4 w-4" />
									</Button>
								</div>
							{/each}
							{#if rows.length > 1}
								<p class="text-xs text-muted-foreground">A device has to match every condition.</p>
							{/if}
							<div class="flex flex-wrap items-center gap-2">
								<Label for="sdk-rule-rollout" class="text-sm font-normal text-muted-foreground"
									>Only</Label
								>
								<Input
									id="sdk-rule-rollout"
									class="w-20"
									type="number"
									min="0"
									max="100"
									placeholder="100"
									bind:value={rolloutPercent}
									disabled={saving}
								/>
								<span class="text-sm text-muted-foreground">% of the matching devices</span>
							</div>
							{#if optionalNumber(rolloutPercent) !== undefined}
								<div class="space-y-2">
									<Label for="sdk-rule-rollout-by">Keep the same devices by</Label>
									<Input
										id="sdk-rule-rollout-by"
										placeholder="Device (default), or user.id"
										bind:value={rolloutBy}
										disabled={saving}
									/>
								</div>
							{/if}
						</div>
					{/if}
				</section>
			{:else}
				<section class="space-y-5">
					<div class="flex items-end gap-4">
						<div class="flex-1 space-y-2">
							<Label for="sdk-rule-name">Name</Label>
							<Input
								id="sdk-rule-name"
								bind:value={name}
								placeholder="Record every session"
								disabled={saving}
							/>
						</div>
						<div class="flex items-center gap-2 pb-2">
							<Switch id="sdk-rule-enabled" bind:checked={enabled} disabled={saving} />
							<Label for="sdk-rule-enabled">Enabled</Label>
						</div>
					</div>

					<dl class="divide-y rounded-lg border">
						{#if !showJson}
							<div class="grid grid-cols-[140px_1fr_auto] items-start gap-3 px-4 py-3">
								<dt class="text-sm text-muted-foreground">Records</dt>
								<dd class="text-sm">{recordSummary}</dd>
								<button
									type="button"
									class="text-sm text-primary hover:underline"
									onclick={() => goTo('record')}>Edit</button
								>
							</div>
							<div class="grid grid-cols-[140px_1fr_auto] items-start gap-3 px-4 py-3">
								<dt class="text-sm text-muted-foreground">Uploads when</dt>
								<dd class="text-sm">
									{uploadSummary}{sequenceCount > 0
										? ` (${sequenceCount} recording trigger${sequenceCount === 1 ? '' : 's'})`
										: ''}
								</dd>
								<button
									type="button"
									class="text-sm text-primary hover:underline"
									onclick={() => goTo('upload')}>Edit</button
								>
							</div>
						{/if}
						<div class="grid grid-cols-[140px_1fr_auto] items-start gap-3 px-4 py-3">
							<dt class="text-sm text-muted-foreground">For</dt>
							<dd class="text-sm">{whoSummary}</dd>
							<button
								type="button"
								class="text-sm text-primary hover:underline"
								onclick={() => goTo('who')}>Edit</button
							>
						</div>
						{#if !showJson && otherSummary}
							<div class="grid grid-cols-[140px_1fr_auto] items-start gap-3 px-4 py-3">
								<dt class="text-sm text-muted-foreground">Also</dt>
								<dd class="text-sm">{otherSummary}</dd>
								<button
									type="button"
									class="text-sm text-primary hover:underline"
									onclick={() => goTo('record')}>Edit</button
								>
							</div>
						{/if}
					</dl>

					<div class="space-y-3">
						<Button
							type="button"
							variant="outline"
							size="sm"
							onclick={toggleJson}
							disabled={saving}
						>
							{showJson ? 'Back to the steps' : 'Edit as JSON'}
						</Button>
						{#if showJson}
							<p class="text-xs text-muted-foreground">
								The whole settings document. Sample rates, buffer sizes and triggers the steps
								cannot build are edited here.
							</p>
							<CodeEditor bind:value={settingsJson} minHeight="260px" />
						{/if}
					</div>
				</section>
			{/if}
		</form>

		<div class="sticky bottom-0 flex items-center gap-2 border-t bg-background px-6 py-4">
			<Button variant="outline" onclick={() => (open = false)} disabled={saving}>Cancel</Button>
			<div class="ml-auto flex gap-2">
				{#if stepIndex > 0}
					<Button variant="outline" onclick={() => move(-1)} disabled={saving}>
						<ArrowLeft class="mr-2 h-4 w-4" />
						Back
					</Button>
				{/if}
				{#if step !== 'review'}
					<Button variant={rule ? 'outline' : 'default'} onclick={() => move(1)} disabled={saving}>
						Next
						<ArrowRight class="ml-2 h-4 w-4" />
					</Button>
				{/if}
				{#if rule}
					<Button onclick={save} disabled={saving}>
						<Check class="mr-2 h-4 w-4" />
						{saving ? 'Saving...' : 'Update Rule'}
					</Button>
				{:else if step === 'review'}
					<Button variant="success" onclick={save} disabled={saving}>
						<Plus class="mr-2 h-4 w-4" />
						{saving ? 'Creating...' : 'New Rule'}
					</Button>
				{/if}
			</div>
		</div>
	</Sheet.Content>
</Sheet.Root>
