import * as m from '$lib/paraglide/messages';

export type Mode = 'off' | 'buffer' | 'stream';

/** Video is MP4 from the device's hardware encoder; a wireframe is the widget tree as rrweb HTML. */
export type CaptureMode = 'video' | 'wireframe';

/**
 * When a wireframe replay may carry pictures: never, on an unmetered connection only, or always. The app's
 * replayImages option is a ceiling; the SDK applies the lower of the two.
 */
export type ReplayImages = 'off' | 'wifi' | 'always';

export const REPLAY_IMAGES_LABELS: Record<ReplayImages, string> = {
	get off() {
		return m.sdk_choice_off();
	},
	get wifi() {
		return m.sdk_replay_images_wifi();
	},
	get always() {
		return m.sdk_replay_images_always();
	}
};

export type ConditionOp =
	| 'eq'
	| 'neq'
	| 'in'
	| 'not_in'
	| 'contains'
	| 'icontains'
	| 'starts_with'
	| 'glob'
	| 'exists'
	| 'not_exists'
	| 'gt'
	| 'gte'
	| 'lt'
	| 'lte'
	| 'version';

export interface Condition {
	key: string;
	op: ConditionOp;
	value?: string | number | boolean;
	values?: Array<string | number | boolean>;
}

export interface Conditions {
	all?: Condition[];
	rollout?: { percent: number; by?: string };
}

export type SettingsDocument = Record<string, unknown> & {
	schemaVersion?: number;
	enabled?: boolean;
	signals?: Record<string, { mode?: Mode; sampleRate?: number; minSeverity?: string }>;
	sessions?: { enabled?: boolean; baselineSampleRate?: number };
	replay?: {
		mode?: Mode;
		sessionSampleRate?: number;
		maskAllInputs?: boolean;
		/** How the Flutter SDK records replay; it overrides the app's screenCaptureMode. Browser SDKs ignore it. */
		captureMode?: CaptureMode;
		/** When a replay may carry pictures; every SDK reads it (see REPLAY_IMAGES_HINTS). */
		images?: ReplayImages;
	};
	/**
	 * The aggregates: histograms and counters built on the device and uploaded as one small payload.
	 * The signals above govern the detailed events of the same measurements.
	 */
	metrics?: { enabled?: boolean; sampleRate?: number; flushSeconds?: number };
	triggers?: unknown[];
};

export interface SdkConfigRule {
	id: number;
	name: string;
	position: number;
	enabled: boolean;
	conditions: Conditions;
	settings: SettingsDocument;
	updatedAt: string;
}

export interface SdkCapture {
	id: string;
	label: string;
	expiresAt: string;
	createdAt: string;
	active: boolean;
	status: string;
}

export const SIGNALS: Array<{ key: string; label: string; hint: string }> = [
	{
		key: 'errors',
		get label() {
			return m.sdk_signal_errors();
		},
		get hint() {
			return m.sdk_signal_errors_hint();
		}
	},
	{
		key: 'messages',
		get label() {
			return m.sdk_signal_messages();
		},
		get hint() {
			return m.sdk_signal_messages_hint();
		}
	},
	{
		key: 'network',
		get label() {
			return m.sdk_signal_network();
		},
		get hint() {
			return m.sdk_signal_network_hint();
		}
	},
	{
		key: 'console',
		get label() {
			return m.sdk_signal_console();
		},
		get hint() {
			return m.sdk_signal_console_hint();
		}
	},
	{
		key: 'navigation',
		get label() {
			return m.sdk_signal_navigation();
		},
		get hint() {
			return m.sdk_signal_navigation_hint();
		}
	},
	{
		key: 'userActions',
		get label() {
			return m.sdk_signal_user_actions();
		},
		get hint() {
			return m.sdk_signal_user_actions_hint();
		}
	},
	{
		key: 'webVitals',
		get label() {
			return m.sdk_signal_web_vitals();
		},
		get hint() {
			return m.sdk_signal_web_vitals_hint();
		}
	},
	{
		key: 'resourceTiming',
		get label() {
			return m.sdk_signal_resource_timing();
		},
		get hint() {
			return m.sdk_signal_resource_timing_hint();
		}
	},
	{
		key: 'longTasks',
		get label() {
			return m.sdk_signal_long_tasks();
		},
		get hint() {
			return m.sdk_signal_long_tasks_hint();
		}
	},
	{
		key: 'routeTiming',
		get label() {
			return m.sdk_signal_route_timing();
		},
		get hint() {
			return m.sdk_signal_route_timing_hint();
		}
	},
	{
		key: 'custom',
		get label() {
			return m.sdk_signal_custom();
		},
		get hint() {
			return m.sdk_signal_custom_hint();
		}
	}
];

/**
 * Signals only the browser SDK has a source for. The Flutter SDK knows their names, so a document naming them
 * applies, but never reports them: its performance numbers are the app.* metrics.
 */
export const BROWSER_ONLY_SIGNALS: ReadonlySet<string> = new Set([
	'webVitals',
	'resourceTiming',
	'longTasks',
	'routeTiming'
]);

/**
 * The SDK that takes a project's settings: the browser SDK, or one of the app SDKs (Flutter, iOS, Android, React
 * Native), which share the settings document but report taps, screens and app logs instead of clicks, pages and
 * console calls. A React Native app runs on Android or iOS, so its project names neither.
 */
export type SdkPlatform = 'browser' | 'flutter' | 'ios' | 'android' | 'react-native';

export function sdkPlatform(framework: string | undefined | null): SdkPlatform {
	if (
		framework === 'flutter' ||
		framework === 'ios' ||
		framework === 'android' ||
		framework === 'react-native'
	)
		return framework;
	return 'browser';
}

/**
 * Whether replay comes from the wireframe recorder of the native Android and iOS SDKs, which the React Native SDK
 * embeds: always a wireframe of the view hierarchy, never the video the Flutter SDK can record.
 */
export function recordsNativeWireframe(platform: SdkPlatform): boolean {
	return platform === 'ios' || platform === 'android' || platform === 'react-native';
}

/** The SDK's name as the dashboard writes it: "the Flutter SDK", "the iOS SDK v2 required". */
export const SDK_PLATFORM_NAMES: Record<SdkPlatform, string> = {
	browser: 'JavaScript',
	flutter: 'Flutter',
	ios: 'iOS',
	android: 'Android',
	'react-native': 'React Native'
};

/**
 * The SDK version that applies remote settings and the one before it, as the dashboard writes them. The React
 * Native package shares the browser SDK's version numbers, and its 2.0 still posted to the legacy endpoint.
 */
export function sdkGenerations(platform: SdkPlatform): { current: string; legacy: string } {
	return platform === 'react-native'
		? { current: '2.1', legacy: m.sdk_legacy_rn_version() }
		: { current: 'v2', legacy: 'v1' };
}

const APP_SIGNAL_HINTS: Record<Exclude<SdkPlatform, 'browser'>, Record<string, () => string>> = {
	flutter: {
		network: () => m.sdk_signal_network_hint_flutter(),
		console: () => m.sdk_signal_console_hint_flutter(),
		userActions: () => m.sdk_signal_user_actions_hint_app()
	},
	ios: {
		network: () => m.sdk_signal_network_hint_ios(),
		// The record's log.source: `oslog` (iOS 15+, on by default), `stdout` (opt-in captureStdout) and `api`.
		console: () => m.sdk_signal_console_hint_ios(),
		userActions: () => m.sdk_signal_user_actions_hint_app()
	},
	android: {
		network: () => m.sdk_signal_network_hint_android(),
		// The record's log.source: `logcat` (Gradle plugin), `stdout`/`stderr` and `api`.
		console: () => m.sdk_signal_console_hint_android(),
		userActions: () => m.sdk_signal_user_actions_hint_app()
	},
	'react-native': {
		network: () => m.sdk_signal_network_hint_rn(),
		console: () => m.sdk_signal_console_hint_rn(),
		navigation: () => m.sdk_signal_navigation_hint_rn(),
		userActions: () => m.sdk_signal_user_actions_hint_app()
	}
};

/**
 * What the "Replay images" setting does on each SDK. The app SDKs inline small pictures of image views (Flutter keeps
 * URL references on a metered connection); the browser blocks pictures when off and adds small copies on Always.
 */
export const REPLAY_IMAGES_HINTS: Record<SdkPlatform, string> = {
	get browser() {
		return m.sdk_replay_images_hint_browser();
	},
	get flutter() {
		return m.sdk_replay_images_hint_flutter();
	},
	get ios() {
		return m.sdk_replay_images_hint_native();
	},
	get android() {
		return m.sdk_replay_images_hint_native();
	},
	get 'react-native'() {
		return m.sdk_replay_images_hint_native();
	}
};

/** The signals a project's SDK reports, described in its terms. */
export function signalsFor(
	platform: SdkPlatform
): Array<{ key: string; label: string; hint: string }> {
	if (platform === 'browser') return SIGNALS;
	const hints = APP_SIGNAL_HINTS[platform];
	return SIGNALS.filter((signal) => !BROWSER_ONLY_SIGNALS.has(signal.key)).map((signal) => ({
		...signal,
		hint: hints[signal.key] ? hints[signal.key]() : signal.hint
	}));
}

/** The modes as the dashboard names them: a buffered signal is kept on the device, a streamed one is sent. */
export const MODE_LABELS: Record<Mode, string> = {
	get off() {
		return m.sdk_choice_off();
	},
	get buffer() {
		return m.sdk_choice_buffer();
	},
	get stream() {
		return m.sdk_choice_stream();
	}
};

export const CONDITION_OPS: Array<{
	value: ConditionOp;
	label: string;
	needsValue: 'one' | 'many' | 'none';
}> = [
	{
		value: 'eq',
		get label() {
			return m.sdk_op_eq();
		},
		needsValue: 'one'
	},
	{
		value: 'neq',
		get label() {
			return m.sdk_op_neq();
		},
		needsValue: 'one'
	},
	{
		value: 'in',
		get label() {
			return m.sdk_op_in();
		},
		needsValue: 'many'
	},
	{
		value: 'not_in',
		get label() {
			return m.sdk_op_not_in();
		},
		needsValue: 'many'
	},
	{
		value: 'contains',
		get label() {
			return m.sdk_op_contains();
		},
		needsValue: 'one'
	},
	{
		value: 'icontains',
		get label() {
			return m.sdk_log_op_icontains();
		},
		needsValue: 'one'
	},
	{
		value: 'starts_with',
		get label() {
			return m.sdk_log_op_starts_with();
		},
		needsValue: 'one'
	},
	{
		value: 'glob',
		get label() {
			return m.sdk_log_op_glob();
		},
		needsValue: 'one'
	},
	{
		value: 'version',
		get label() {
			return m.sdk_op_version();
		},
		needsValue: 'one'
	},
	{ value: 'gt', label: '>', needsValue: 'one' },
	{ value: 'gte', label: '≥', needsValue: 'one' },
	{ value: 'lt', label: '<', needsValue: 'one' },
	{ value: 'lte', label: '≤', needsValue: 'one' },
	{
		value: 'exists',
		get label() {
			return m.sdk_op_exists();
		},
		needsValue: 'none'
	},
	{
		value: 'not_exists',
		get label() {
			return m.sdk_op_not_exists();
		},
		needsValue: 'none'
	}
];

const CLIENT_KEYS: Record<'browser' | 'app', string[]> = {
	browser: ['browser.name', 'browser.version', 'browser.mobile', 'os.name'],
	app: ['os.name', 'os.version', 'device.form_factor', 'device.manufacturer']
};

/** The attributes a rule usually targets: an app reports its device where a browser reports itself. */
export function suggestedKeysFor(platform: SdkPlatform): string[] {
	return [
		'service.version',
		'deployment.environment.name',
		...CLIENT_KEYS[platform === 'browser' ? 'browser' : 'app'],
		'user.id',
		'session.id',
		'service.instance.id'
	];
}

export const BUILT_IN_ERROR_TRIGGER = 'default-exception';

export const TRIGGER_TEMPLATES: Array<{
	label: string;
	trigger: Record<string, unknown>;
	/** Matches a signal only the browser SDK reports. */
	browserOnly?: boolean;
	/** A log-line trigger, which the rule editor's log-line builder makes with the text the user types. */
	logLine?: boolean;
}> = [
	{
		// The SDK already runs this trigger under this id. Adding it to a rule replaces the built-in one for
		// the clients the rule matches; under another id both would fire and every error would upload two clips.
		get label() {
			return m.sdk_trigger_tpl_error_clip_label();
		},
		trigger: {
			id: BUILT_IN_ERROR_TRIGGER,
			get name() {
				return m.sdk_trigger_tpl_error_clip_name();
			},
			cooldownSeconds: 5,
			maxPerSession: 20,
			steps: [{ match: { key: 'event.name', op: 'eq', value: 'exception' } }],
			actions: [
				{ type: 'flush', lookbackSeconds: 600, signals: ['*'], replay: false },
				{ type: 'flush', lookbackSeconds: 30, signals: [], replay: true }
			]
		}
	},
	{
		get label() {
			return m.sdk_trigger_tpl_failed_requests_label();
		},
		trigger: {
			id: 'failed-requests',
			get name() {
				return m.sdk_trigger_tpl_failed_requests_name();
			},
			cooldownSeconds: 300,
			steps: [
				{
					match: { key: 'attributes.http.response.status_code', op: 'gte', value: 500 },
					count: 3,
					periodSeconds: 60
				}
			],
			actions: [
				{ type: 'flush', lookbackSeconds: 120, signals: ['*'], replay: true },
				{ type: 'stream', durationSeconds: 300, signals: ['*'], replay: true }
			]
		}
	},
	{
		get label() {
			return m.sdk_trigger_tpl_log_line_label();
		},
		logLine: true,
		get trigger() {
			return logLineTrigger({
				text: 'payment failed',
				op: 'icontains',
				minSeverity: 0,
				count: 1,
				periodSeconds: 60,
				durationMinutes: 30,
				lookbackSeconds: 120,
				replay: true
			});
		}
	},
	{
		get label() {
			return m.sdk_trigger_tpl_error_log_burst_label();
		},
		get trigger() {
			return {
				...logLineTrigger({
					text: '*',
					op: 'glob',
					minSeverity: 17,
					count: 5,
					periodSeconds: 60,
					durationMinutes: 15,
					lookbackSeconds: 300,
					replay: true
				}),
				id: 'error-log-burst',
				name: m.sdk_trigger_tpl_error_log_burst_name()
			};
		}
	},
	{
		get label() {
			return m.sdk_trigger_tpl_frozen_page_label();
		},
		browserOnly: true,
		get trigger() {
			return performanceTrigger({
				id: 'frozen-page',
				name: m.sdk_trigger_tpl_frozen_page_name(),
				signal: 'longTasks',
				attribute: 'browser.long_task.duration',
				thresholdMs: 1000
			});
		}
	},
	{
		get label() {
			return m.sdk_trigger_tpl_slow_route_label();
		},
		browserOnly: true,
		get trigger() {
			return performanceTrigger({
				id: 'slow-route-change',
				name: m.sdk_trigger_tpl_slow_route_name(),
				signal: 'routeTiming',
				attribute: 'browser.route_timing.duration',
				thresholdMs: 3000
			});
		}
	},
	{
		get label() {
			return m.sdk_trigger_tpl_custom_event_label();
		},
		trigger: {
			id: 'checkout-failed',
			get name() {
				return m.sdk_trigger_tpl_custom_event_name();
			},
			steps: [{ match: { key: 'event.name', op: 'eq', value: 'checkout_failed' } }],
			actions: [{ type: 'flush', lookbackSeconds: 300, signals: ['*'], replay: true }]
		}
	}
];

/**
 * "When this measurement reaches the threshold, capture this device for ten minutes." The signal is matched while
 * it is off, and it is off by default, so the capture names it next to `*` to have it sent.
 */
function performanceTrigger(o: {
	id: string;
	name: string;
	signal: 'longTasks' | 'routeTiming';
	attribute: string;
	thresholdMs: number;
}): Record<string, unknown> {
	return {
		id: o.id,
		name: o.name,
		cooldownSeconds: 300,
		steps: [
			{
				match: {
					all: [
						{ key: 'signal', op: 'eq', value: o.signal },
						{ key: `attributes.${o.attribute}`, op: 'gte', value: o.thresholdMs }
					]
				}
			}
		],
		actions: [
			{
				type: 'capture',
				durationSeconds: 600,
				lookbackSeconds: 120,
				signals: ['*', 'longTasks', 'routeTiming'],
				replay: true
			}
		]
	};
}

export type LogMatchOp = 'icontains' | 'glob' | 'starts_with';

export interface LogLineTriggerOptions {
	text: string;
	op: LogMatchOp;
	/** OpenTelemetry severity number the line must reach: 13 = warn, 17 = error; 0 = any. */
	minSeverity: number;
	count: number;
	periodSeconds: number;
	durationMinutes: number;
	lookbackSeconds: number;
	replay: boolean;
}

function slug(text: string): string {
	return text
		.toLowerCase()
		.replace(/[^a-z0-9]+/g, '-')
		.replace(/^-+|-+$/g, '')
		.slice(0, 40);
}

/**
 * The trigger for "when this log line shows up (N times within M seconds), capture this device for Y minutes".
 * It matches every log line: console calls, the OpenTelemetry logs API and captureMessage, the same records a
 * "Log" step of a recorded sequence matches.
 */
export function logLineTrigger(o: LogLineTriggerOptions): Record<string, unknown> {
	const conditions: Condition[] = [
		{ key: 'signal', op: 'in', values: ['console', 'messages'] },
		{ key: 'body', op: o.op, value: o.text }
	];
	if (o.minSeverity > 0) conditions.push({ key: 'severity', op: 'gte', value: o.minSeverity });
	const step: Record<string, unknown> = { match: { all: conditions } };
	if (o.count > 1) {
		step.count = o.count;
		step.periodSeconds = o.periodSeconds;
	}
	const name =
		o.count > 1
			? m.sdk_log_trigger_name_times({
					text: o.text,
					count: o.count,
					periodSeconds: o.periodSeconds
				})
			: m.sdk_log_trigger_name_once({ text: o.text });
	return {
		id: `log-${slug(o.text) || 'line'}`,
		name,
		steps: [step],
		actions: [
			{
				type: 'capture',
				durationSeconds: o.durationMinutes * 60,
				lookbackSeconds: o.lookbackSeconds,
				signals: ['*'],
				replay: o.replay
			}
		]
	};
}

/** An id for a trigger made in the dashboard. Not crypto.randomUUID, which a plain-HTTP dashboard does not have. */
export function newTriggerId(): string {
	const bytes = crypto.getRandomValues(new Uint8Array(8));
	return 'journey-' + Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
}

/**
 * What a rule makes its devices record, as the rule editor offers it. `everything` is what `recordAllSessions: true`
 * does in the app, `context` the SDK defaults written out, `errors` the errors without what led up to them, `custom`
 * a mode per signal, and `unchanged` a rule that sets no mode (one that only adds triggers or other settings).
 */
export type RecordPreset = 'everything' | 'context' | 'errors' | 'custom' | 'unchanged';

/**
 * The signals the presets set. They are the ones `recordAllSessions` streams; the browser's performance signals
 * (web vitals, resource timing, long tasks, route timing) keep their own modes, since their numbers reach Traceway
 * as aggregated metrics whatever the mode.
 */
export const PRESET_SIGNALS = [
	'errors',
	'messages',
	'network',
	'console',
	'navigation',
	'userActions',
	'custom'
] as const;

/** The mode each preset gives the preset signals and replay (under the key `replay`). */
export function presetModes(preset: 'everything' | 'context' | 'errors'): Record<string, Mode> {
	const modes: Record<string, Mode> = {};
	for (const key of PRESET_SIGNALS) {
		if (key === 'errors' || key === 'messages' || preset === 'everything') modes[key] = 'stream';
		else modes[key] = preset === 'errors' ? 'off' : 'buffer';
	}
	modes.replay = preset === 'everything' ? 'stream' : preset === 'errors' ? 'off' : 'buffer';
	return modes;
}

const PRESET_SUMMARIES: Partial<Record<RecordPreset, () => string>> = {
	everything: () => m.sdk_summary_preset_everything(),
	context: () => m.sdk_summary_preset_context(),
	errors: () => m.sdk_summary_preset_errors()
};

/** The preset a rule's settings match, judged only by the modes they set. */
export function presetOf(settings: SettingsDocument): RecordPreset {
	const modes: Record<string, Mode> = {};
	for (const [key, signal] of Object.entries(settings.signals ?? {})) {
		if (signal?.mode) modes[key] = signal.mode;
	}
	if (settings.replay?.mode) modes.replay = settings.replay.mode;
	const keys = Object.keys(modes);
	if (keys.length === 0) return 'unchanged';
	for (const preset of ['everything', 'context', 'errors'] as const) {
		const want = presetModes(preset);
		if (keys.length === Object.keys(want).length && keys.every((key) => want[key] === modes[key]))
			return preset;
	}
	return 'custom';
}

type TriggerLike = { id?: unknown; enabled?: unknown; name?: unknown };

/** Whether the SDK's built-in error clip runs for the clients a rule with these triggers matches. */
export function errorClipEnabled(triggers: unknown[]): boolean {
	const builtIn = triggers.find((t) => (t as TriggerLike)?.id === BUILT_IN_ERROR_TRIGGER);
	return (builtIn as TriggerLike | undefined)?.enabled !== false;
}

/**
 * Switches the built-in error clip on or off: off is the patch `{id: "default-exception", enabled: false}`, on drops
 * that patch again. A changed copy of the built-in trigger keeps its changes and only has `enabled` set or removed.
 */
export function withErrorClip(triggers: unknown[], on: boolean): unknown[] {
	const index = triggers.findIndex((t) => (t as TriggerLike)?.id === BUILT_IN_ERROR_TRIGGER);
	if (index === -1)
		return on ? triggers : [...triggers, { id: BUILT_IN_ERROR_TRIGGER, enabled: false }];
	const current = triggers[index] as Record<string, unknown>;
	const patchOnly = Object.keys(current).every((key) => key === 'id' || key === 'enabled');
	if (on && patchOnly) return triggers.filter((_, i) => i !== index);
	const next = { ...current };
	if (on) delete next.enabled;
	else next.enabled = false;
	return triggers.map((t, i) => (i === index ? next : t));
}

/** A trigger the recording-trigger builder edits: steps of events, then one capture with replay. */
export function isRecordingSequence(value: unknown): boolean {
	const t = value as {
		steps?: Array<{ match?: { event?: unknown } }>;
		actions?: Array<{ type?: unknown; replay?: unknown }>;
	};
	return (
		!!t &&
		Array.isArray(t.steps) &&
		t.steps.every((s) => !!s.match?.event) &&
		t.actions?.length === 1 &&
		t.actions[0].type === 'capture' &&
		t.actions[0].replay === true
	);
}

/** A trigger as a list shows it: its name, else its id. */
export function triggerLabel(trigger: unknown): string {
	const t = trigger as TriggerLike;
	if (typeof t?.name === 'string' && t.name.trim()) return t.name;
	return typeof t?.id === 'string' ? t.id : m.sdk_trigger_fallback();
}

/**
 * The trigger ids other rules of the project use. A client that matches two rules gets one trigger per id, the
 * later rule's, so a template added to a second rule needs an id of its own. The built-in error trigger is left
 * out: replacing it is what a rule names it for.
 */
export function triggerIdsOfRules(rules: SdkConfigRule[], exceptRuleId?: number): string[] {
	const ids = new Set<string>();
	for (const rule of rules) {
		if (rule.id === exceptRuleId) continue;
		for (const trigger of (rule.settings?.triggers ?? []) as Array<{ id?: unknown }>) {
			if (typeof trigger?.id === 'string' && trigger.id !== BUILT_IN_ERROR_TRIGGER)
				ids.add(trigger.id);
		}
	}
	return [...ids];
}

/** Adds a template or built trigger to a rule's triggers under an id no trigger of the project uses yet. */
export function withTrigger(
	triggers: Array<{ id?: unknown }>,
	trigger: Record<string, unknown>,
	idsInOtherRules: string[] = []
): Array<{ id?: unknown }> {
	const added = structuredClone(trigger);
	if (added.id === BUILT_IN_ERROR_TRIGGER) {
		return triggers.some((t) => t.id === BUILT_IN_ERROR_TRIGGER)
			? triggers.map((t) => (t.id === BUILT_IN_ERROR_TRIGGER ? added : t))
			: [...triggers, added];
	}
	added.id = uniqueTriggerId(String(added.id), [
		...triggers,
		...idsInOtherRules.map((id) => ({ id }))
	]);
	return [...triggers, added];
}

export function uniqueTriggerId(id: string, taken: Array<{ id?: unknown }>): string {
	const ids = new Set(taken.map((t) => t.id));
	if (!ids.has(id)) return id;
	for (let n = 2; ; n++) {
		const candidate = `${id.slice(0, 60)}-${n}`;
		if (!ids.has(candidate)) return candidate;
	}
}

export function summarizeConditions(conditions: Conditions): string {
	const parts = (conditions.all ?? []).map((c) => {
		const value = c.values ? c.values.join(', ') : c.value === undefined ? '' : String(c.value);
		const operator = CONDITION_OPS.find((operator) => operator.value === c.op)?.label ?? c.op;
		return `${c.key} ${operator}${value ? ` ${value}` : ''}`;
	});
	if (conditions.rollout)
		parts.push(m.sdk_summary_rollout({ percent: conditions.rollout.percent }));
	return parts.length > 0 ? parts.join(m.sdk_summary_and()) : m.sdk_all_clients();
}

const REPLAY_IMAGES_SUMMARY: Record<ReplayImages, () => string> = {
	off: () => m.sdk_summary_replay_images_off(),
	wifi: () => m.sdk_summary_replay_images_wifi(),
	always: () => m.sdk_summary_replay_images_always()
};

export function summarizeSettings(settings: SettingsDocument): string {
	const parts: string[] = [];
	if (settings.enabled === false) parts.push(m.sdk_summary_collection_off());
	// A rule made from a preset is named by it instead of listing the eight modes it sets.
	const presetSummary = PRESET_SUMMARIES[presetOf(settings)];
	const preset = presetSummary ? presetSummary() : undefined;
	if (preset) parts.push(preset);
	for (const signal of SIGNALS) {
		const mode = preset ? undefined : settings.signals?.[signal.key]?.mode;
		const severity = settings.signals?.[signal.key]?.minSeverity;
		const label = signal.label.toLowerCase();
		if (mode && severity)
			parts.push(
				m.sdk_summary_signal_mode_severity({
					label,
					mode: MODE_LABELS[mode].toLowerCase(),
					severity
				})
			);
		else if (mode)
			parts.push(m.sdk_summary_signal_mode({ label, mode: MODE_LABELS[mode].toLowerCase() }));
		else if (severity) parts.push(m.sdk_summary_signal_severity({ label, severity }));
	}
	if (settings.replay?.mode && !preset)
		parts.push(
			m.sdk_summary_replay_mode({ mode: MODE_LABELS[settings.replay.mode].toLowerCase() })
		);
	if (settings.replay?.captureMode)
		parts.push(m.sdk_summary_replay_capture_mode({ mode: settings.replay.captureMode }));
	if (settings.replay?.images) {
		const imageSummary = REPLAY_IMAGES_SUMMARY[settings.replay.images];
		parts.push(
			imageSummary
				? imageSummary()
				: m.sdk_summary_replay_images_other({ policy: settings.replay.images })
		);
	}
	if (settings.sessions?.baselineSampleRate !== undefined)
		parts.push(
			m.sdk_summary_baseline_sample({ percent: settings.sessions.baselineSampleRate * 100 })
		);
	if (settings.sessions?.enabled === false) parts.push(m.sdk_summary_sessions_off());
	if (settings.metrics?.enabled === false) parts.push(m.sdk_summary_metrics_off());
	else if (settings.metrics?.sampleRate !== undefined)
		parts.push(m.sdk_summary_metrics_sample({ percent: settings.metrics.sampleRate * 100 }));
	const triggers = settings.triggers?.length ?? 0;
	if (triggers > 0)
		parts.push(
			triggers === 1
				? m.sdk_summary_triggers_one({ count: triggers })
				: m.sdk_summary_triggers_many({ count: triggers })
		);
	return parts.length > 0 ? parts.join(', ') : m.sdk_summary_no_changes();
}

type JsonObject = Record<string, unknown>;

function isObject(value: unknown): value is JsonObject {
	return typeof value === 'object' && value !== null && !Array.isArray(value);
}

/** The fields of each settings section the form edits; everything else is shown only by the JSON tab. */
const FORM_SECTION_FIELDS: Record<'sessions' | 'replay' | 'metrics', string[]> = {
	sessions: ['enabled', 'baselineSampleRate'],
	replay: ['mode', 'captureMode', 'images'],
	metrics: ['enabled', 'sampleRate']
};
const FORM_TOP_FIELDS = ['schemaVersion', 'enabled', 'triggers'];

/**
 * Whether the form can load the document: an object whose sections are objects and whose triggers are a list. Fields
 * the form does not show (sample rates, buffer sizes, minimum severities) do not stop it; see mergeFormSettings.
 */
export function fitsForm(settings: SettingsDocument): boolean {
	if (!isObject(settings)) return false;
	if (settings.triggers !== undefined && !Array.isArray(settings.triggers)) return false;
	for (const section of ['signals', 'sessions', 'replay', 'metrics'] as const) {
		if (settings[section] !== undefined && !isObject(settings[section])) return false;
	}
	return Object.values(settings.signals ?? {}).every((signal) => isObject(signal));
}

/**
 * The document without the fields the form edits: what only the JSON tab shows. A JSON copy, not structuredClone,
 * which throws on the $state proxy a rule arrives in.
 */
function jsonOnlyPart(settings: SettingsDocument): JsonObject {
	const rest: JsonObject = JSON.parse(JSON.stringify(settings));
	for (const key of FORM_TOP_FIELDS) delete rest[key];
	for (const [section, fields] of Object.entries(FORM_SECTION_FIELDS)) {
		const value = rest[section];
		if (!isObject(value)) continue;
		for (const field of fields) delete value[field];
		if (Object.keys(value).length === 0) delete rest[section];
	}
	if (isObject(rest.signals)) {
		const signals = rest.signals;
		for (const { key } of SIGNALS) {
			const signal = signals[key];
			if (!isObject(signal)) continue;
			delete signal.mode;
			if (Object.keys(signal).length === 0) delete signals[key];
		}
		if (Object.keys(signals).length === 0) delete rest.signals;
	}
	return rest;
}

/** The dotted paths of the fields only the JSON tab shows, e.g. `signals.custom.sampleRate`. */
export function jsonOnlyFields(settings: SettingsDocument): string[] {
	const paths: string[] = [];
	const walk = (value: unknown, path: string) => {
		if (isObject(value) && Object.keys(value).length > 0) {
			for (const [key, child] of Object.entries(value)) walk(child, path ? `${path}.${key}` : key);
		} else paths.push(path);
	};
	if (isObject(settings)) walk(jsonOnlyPart(settings), '');
	return paths.filter(Boolean);
}

/**
 * Lays what the form edits over the document it was loaded from. A field only the JSON tab shows (say
 * `signals.custom.sampleRate` next to the `mode` the form sets) is saved exactly as it was, so opening a rule in the
 * form and saving it never drops what the form cannot show.
 */
export function mergeFormSettings(
	loaded: SettingsDocument,
	form: SettingsDocument
): SettingsDocument {
	const merged: JsonObject = isObject(loaded) ? jsonOnlyPart(loaded) : {};
	for (const [key, value] of Object.entries(form)) {
		if (value === undefined) continue;
		const kept = merged[key];
		if (key === 'signals' && isObject(value) && isObject(kept)) {
			const signals: JsonObject = { ...kept };
			for (const [name, signal] of Object.entries(value)) {
				const before = signals[name];
				signals[name] = isObject(before) && isObject(signal) ? { ...before, ...signal } : signal;
			}
			merged.signals = signals;
		} else if (isObject(value) && isObject(kept)) {
			merged[key] = { ...kept, ...value };
		} else {
			merged[key] = value;
		}
	}
	const { schemaVersion, ...rest } = merged;
	return { schemaVersion: (schemaVersion as number | undefined) ?? 1, ...rest };
}

export type ConditionRow = { key: string; op: ConditionOp; value: string; original?: Condition };

export function conditionText(condition: Condition): string {
	return condition.values
		? condition.values.join(', ')
		: condition.value === undefined
			? ''
			: String(condition.value);
}

const NUMERIC_OPS: ReadonlySet<ConditionOp> = new Set(['gt', 'gte', 'lt', 'lte']);
const DECIMAL = /^[+-]?(\d+\.?\d*|\.\d+)(e[+-]?\d+)?$/i;

export function isNumericOp(op: ConditionOp): boolean {
	return NUMERIC_OPS.has(op);
}

/** The server compares gt/gte/lt/lte against a JSON number, so a numeric text goes out as one. */
export function conditionValue(op: ConditionOp, text: string): string | number {
	const trimmed = text.trim();
	if (isNumericOp(op) && DECIMAL.test(trimmed)) {
		const number = Number(trimmed);
		if (Number.isFinite(number)) return number;
	}
	return trimmed;
}

/**
 * A cleared `<input type="number">` binds null (Svelte 5), and an unparsable one NaN; both mean "not set",
 * never 0.
 */
export function optionalNumber(value: number | string | null | undefined): number | undefined {
	if (value === null || value === undefined || (typeof value === 'string' && value.trim() === ''))
		return undefined;
	const number = Number(value);
	return Number.isFinite(number) ? number : undefined;
}

export function buildRuleConditions(
	rows: ConditionRow[],
	percent: number | string | null | undefined,
	by: string
): Conditions {
	const all = rows
		.filter((row) => row.key.trim() !== '')
		.map((row): Condition => {
			const original = row.original;
			const sameText = original !== undefined && row.value === conditionText(original);
			if (sameText && row.key === original.key && row.op === original.op)
				return {
					...original,
					...(original.values ? { values: [...original.values] } : {})
				};
			const condition: Condition = { key: row.key.trim(), op: row.op };
			const kind = CONDITION_OPS.find((op) => op.value === row.op)?.needsValue ?? 'one';
			if (kind === 'many')
				condition.values =
					sameText && original.values
						? [...original.values]
						: row.value
								.split(',')
								.map((value) => value.trim())
								.filter(Boolean);
			else if (kind === 'one')
				condition.value =
					sameText && keepsTypedValue(row.op, original.value)
						? original.value
						: conditionValue(row.op, row.value);
			return condition;
		});
	const conditions: Conditions = {};
	if (all.length) conditions.all = all;
	const rollout = optionalNumber(percent);
	if (rollout !== undefined)
		conditions.rollout = { percent: rollout, ...(by.trim() ? { by: by.trim() } : {}) };
	return conditions;
}

// A number or boolean the text still shows (one created through the CLI or the API) keeps its JSON type when
// the key or operator changes, since the server compares a number numerically and a string as text.
function keepsTypedValue(op: ConditionOp, value: Condition['value']): boolean {
	if (typeof value === 'number') return true;
	return typeof value === 'boolean' && !isNumericOp(op);
}
