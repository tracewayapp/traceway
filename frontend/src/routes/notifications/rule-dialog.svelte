<script lang="ts">
	import * as AlertDialog from '$lib/components/ui/alert-dialog';
	import { Button } from '$lib/components/ui/button';
	import { Input } from '$lib/components/ui/input';
	import { Label } from '$lib/components/ui/label';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import * as Select from '$lib/components/ui/select';
	import { Plus, Check, TriangleAlert } from '@lucide/svelte';
	import * as Alert from '$lib/components/ui/alert';
	import { toast } from 'svelte-sonner';
	import { api } from '$lib/api';
	import {
		projectsState,
		isBrowserFramework,
		isFrontendFramework
	} from '$lib/state/projects.svelte';
	import {
		BROWSER_METRIC_NAMES,
		MOBILE_METRIC_NAMES,
		MOBILE_METRIC_PRESETS,
		REACT_NATIVE_METRIC_NAMES,
		REACT_NATIVE_METRIC_PRESETS,
		BROWSER_METRIC_PRESETS,
		type BrowserMetricPreset
	} from './browser-metric-presets';
	import { ruleTypeOptions } from './rule-types';
	import type { NotificationChannelConfig, NotificationRuleConfig } from '$lib/types/notifications';
	import { BURN_RATE_PRESETS } from '$lib/utils/slo-math';
	import { SLI_KIND_LABELS, type SLO } from '$lib/state/slos.svelte';
	import { WarningCallout } from '$lib/components/ui/warning-callout';
	import { resolve } from '$app/paths';
	import * as m from '$lib/paraglide/messages';

	interface NotificationChannel {
		id: number;
		projectId: string;
		name: string;
		channelType: string;
		config: NotificationChannelConfig;
		enabled: boolean;
		createdAt: string;
	}

	interface NotificationRule {
		id: number;
		projectId: string;
		channelId: number;
		name: string;
		ruleType: string;
		config: NotificationRuleConfig;
		enabled: boolean;
		cooldownMinutes: number;
		severity: string;
		snoozedUntil: string | null;
		channelName: string;
		channelType: string;
		createdAt: string;
	}

	interface Props {
		open: boolean;
		rule: NotificationRule | null;
		channels: NotificationChannel[];
		onSaved: () => void;
	}

	let { open = $bindable(), rule, channels, onSaved }: Props = $props();

	let name = $state('');
	let channelId = $state('');
	let ruleType = $state('new_error');
	let cooldownMinutes = $state(15);
	let severity = $state('');
	let loading = $state(false);
	let error = $state('');

	const severityOptions = $derived([
		{ value: '', label: m.notif_severity_auto() },
		{ value: 'critical', label: m.notif_severity_critical() },
		{ value: 'warning', label: m.notif_severity_warning() },
		{ value: 'info', label: m.notif_severity_info() }
	]);

	let thresholdPercent = $state(5);
	let lookbackMinutes = $state(5);
	let minRequests = $state(10);
	let endpoint = $state('*');
	let thresholdMs = $state(500);
	let thresholdApdex = $state(0.85);
	let metricName = $state('');
	let operator = $state('gt');
	let thresholdValue = $state(90);
	let aggregation = $state('avg');
	let metricMinCount = $state('');
	let goodThreshold = $state('');
	let regressionPercent = $state(20);
	let regressionSplit = $state('');
	const regressionSplits = $derived([
		{ value: '', label: m.notif_regression_split_whole() },
		{ value: 'device.form_factor', label: m.notif_regression_split_form_factor() },
		{ value: 'os.name', label: m.notif_regression_split_os() },
		{ value: 'browser.name', label: m.notif_regression_split_browser() },
		{ value: 'device.class', label: m.notif_regression_split_device_class() },
		{ value: 'country', label: m.notif_regression_split_country() },
		{ value: 'network.type', label: m.notif_regression_split_network() }
	]);
	let metricTags = $state('');
	let metricGroupBy = $state('');
	let dataType = $state('any');
	let silenceMinutes = $state(10);
	let thresholdCount = $state(100);
	let taskName = $state('*');
	let minExecutions = $state(5);
	let dropPercent = $state(50);
	let baselineWindowMinutes = $state(60);
	let ignorePatterns = $state('');
	let traceName = $state('*');
	let thresholdCost = $state(0.5);
	let conversationThresholdCost = $state(5);
	let flaggedTermsFilter = $state('');
	let sloId = $state('');
	let longWindowMinutes = $state(60);
	let shortWindowMinutes = $state(5);
	let burnRateThreshold = $state(14.4);
	let consumedPercent = $state(80);
	let slos = $state<SLO[]>([]);
	let slosLoaded = $state(false);
	let slosStatus = $state<'loading' | 'loaded' | 'error'>('loading');

	const isEditing = $derived(rule !== null);

	const isSloRule = $derived(ruleType === 'slo_burn_rate' || ruleType === 'slo_budget_consumed');
	const burnPreset = $derived(
		BURN_RATE_PRESETS.find(
			(p) =>
				p.longWindowMinutes === longWindowMinutes &&
				p.shortWindowMinutes === shortWindowMinutes &&
				p.burnRateThreshold === burnRateThreshold
		)?.id ?? 'custom'
	);

	const selectedSlo = $derived(slos.find((s) => String(s.id) === sloId));
	const sloSliceMinutes = $derived(selectedSlo?.bucketMinutes ?? 1);
	const roundsBurnWindows = $derived(
		sloSliceMinutes > 1 &&
			(shortWindowMinutes % sloSliceMinutes !== 0 || longWindowMinutes % sloSliceMinutes !== 0)
	);

	function roundUpToSlice(minutes: number): number {
		return Math.ceil(minutes / sloSliceMinutes) * sloSliceMinutes;
	}

	async function loadSlos() {
		slosStatus = 'loading';
		try {
			const response = await api.get('/slos', {
				projectId: projectsState.currentProjectId ?? undefined
			});
			slos = response.slos ?? [];
			slosStatus = 'loaded';
		} catch {
			slos = [];
			slosStatus = 'error';
		}
	}

	$effect(() => {
		if (open && isSloRule && !slosLoaded) {
			slosLoaded = true;
			loadSlos();
		}
		if (!open) slosLoaded = false;
	});

	function windowLabel(minutes: number): string {
		if (minutes >= 1440) return `${minutes / 1440}d`;
		if (minutes >= 60) return `${minutes / 60}h`;
		return `${minutes}m`;
	}

	function applyBurnPreset(id: string) {
		const preset = BURN_RATE_PRESETS.find((p) => p.id === id);
		if (!preset) return;
		longWindowMinutes = preset.longWindowMinutes;
		shortWindowMinutes = preset.shortWindowMinutes;
		burnRateThreshold = preset.burnRateThreshold;
	}

	const isFrontendProject = $derived(
		!!projectsState.currentProject && isFrontendFramework(projectsState.currentProject.framework)
	);

	const isBrowserProject = $derived(
		!!projectsState.currentProject && isBrowserFramework(projectsState.currentProject.framework)
	);

	// Client projects have metrics too: the performance their SDKs measure, stored as distributions.
	const frontendRuleTypes = new Set([
		'new_error',
		'slo_burn_rate',
		'slo_budget_consumed',
		'metric_threshold',
		'metric_release_regression'
	]);
	const visibleRuleTypes = $derived(
		isFrontendProject
			? ruleTypeOptions.filter((o) => frontendRuleTypes.has(o.value))
			: ruleTypeOptions
	);
	const isReactNativeProject = $derived(projectsState.currentProject?.framework === 'react-native');
	const metricPresets = $derived(
		isBrowserProject
			? BROWSER_METRIC_PRESETS
			: isReactNativeProject
				? REACT_NATIVE_METRIC_PRESETS
				: MOBILE_METRIC_PRESETS
	);
	const metricNames = $derived(
		isBrowserProject
			? BROWSER_METRIC_NAMES
			: isReactNativeProject
				? REACT_NATIVE_METRIC_NAMES
				: MOBILE_METRIC_NAMES
	);

	function applyBrowserMetricPreset(preset: BrowserMetricPreset) {
		metricName = preset.metricName;
		aggregation = preset.aggregation;
		operator = preset.operator;
		thresholdValue = preset.thresholdValue;
		lookbackMinutes = preset.lookbackMinutes;
		metricGroupBy = preset.groupBy;
		metricTags = '';
		metricMinCount = '';
		goodThreshold = '';
		if (!name.trim()) name = preset.ruleName;
	}

	$effect(() => {
		if (open && !visibleRuleTypes.some((o) => o.value === ruleType)) {
			ruleType = 'new_error';
		}
	});

	const ruleTypeDescriptions = $derived<Record<string, string>>({
		new_error: m.notif_rule_desc_new_error(),
		impact_score_critical: m.notif_rule_desc_impact_score_critical(),
		impact_score_high: m.notif_rule_desc_impact_score_high(),
		impact_score_medium: m.notif_rule_desc_impact_score_medium(),
		ai_trace_cost: m.notif_rule_desc_ai_trace_cost(),
		ai_conversation_cost: m.notif_rule_desc_ai_conversation_cost(),
		ai_flagged_content: m.notif_rule_desc_ai_flagged_content(),
		error_regression: m.notif_rule_desc_error_regression(),
		check_down: m.notif_rule_desc_check_down(),
		slo_burn_rate: m.notif_rule_desc_slo_burn_rate(),
		slo_budget_consumed: m.notif_rule_desc_slo_budget_consumed(),
		error_rate_threshold: m.notif_rule_desc_error_rate_threshold(),
		error_count_threshold: m.notif_rule_desc_error_count_threshold(),
		endpoint_p95_threshold: m.notif_rule_desc_endpoint_p95_threshold(),
		endpoint_p99_threshold: m.notif_rule_desc_endpoint_p99_threshold(),
		endpoint_error_rate: m.notif_rule_desc_endpoint_error_rate(),
		apdex_drop: m.notif_rule_desc_apdex_drop(),
		metric_threshold: m.notif_rule_desc_metric_threshold(),
		metric_release_regression: m.notif_rule_desc_metric_release_regression(),
		no_data: m.notif_rule_desc_no_data(),
		task_duration_threshold: m.notif_rule_desc_task_duration_threshold(),
		task_failure_rate: m.notif_rule_desc_task_failure_rate(),
		throughput_drop: m.notif_rule_desc_throughput_drop()
	});

	const operatorOptions = $derived([
		{ value: 'gt', label: m.notif_op_gt() },
		{ value: 'gte', label: m.notif_op_gte() },
		{ value: 'lt', label: m.notif_op_lt() },
		{ value: 'lte', label: m.notif_op_lte() },
		{ value: 'eq', label: m.notif_op_eq() }
	]);

	const aggregationOptions = $derived([
		{ value: 'avg', label: m.notif_agg_avg() },
		{ value: 'max', label: m.notif_agg_max() },
		{ value: 'min', label: m.notif_agg_min() },
		{ value: 'sum', label: m.notif_agg_sum() },
		{ value: 'count', label: m.notif_agg_count() },
		{ value: 'p50', label: 'P50' },
		{ value: 'p75', label: 'P75' },
		{ value: 'p90', label: 'P90' },
		{ value: 'p95', label: 'P95' },
		{ value: 'p99', label: 'P99' },
		{ value: 'good_ratio', label: m.notif_agg_good_ratio() },
		{ value: 'last', label: m.notif_agg_last() }
	]);
	const regressionAggregations = $derived(
		aggregationOptions.filter((o) => o.value === 'avg' || /^p\d+$/.test(o.value))
	);

	function optionalNumber(value: string | number): number | undefined {
		const n = typeof value === 'number' ? value : parseFloat(value);
		return Number.isFinite(n) && n > 0 ? n : undefined;
	}

	const dataTypeOptions = $derived([
		{ value: 'any', label: m.notif_data_type_any() },
		{ value: 'endpoints', label: m.notif_data_type_endpoints() },
		{ value: 'exceptions', label: m.notif_data_type_exceptions() },
		{ value: 'metrics', label: m.notif_data_type_metrics() },
		{ value: 'tasks', label: m.notif_data_type_tasks() }
	]);

	function resetForm() {
		name = '';
		channelId = '';
		ruleType = 'new_error';
		cooldownMinutes = 15;
		severity = '';
		error = '';
		thresholdPercent = 5;
		lookbackMinutes = 5;
		minRequests = 10;
		endpoint = '*';
		thresholdMs = 500;
		thresholdApdex = 0.85;
		metricName = '';
		operator = 'gt';
		thresholdValue = 90;
		aggregation = 'avg';
		metricTags = '';
		metricGroupBy = '';
		regressionSplit = '';
		dataType = 'any';
		silenceMinutes = 10;
		thresholdCount = 100;
		taskName = '*';
		minExecutions = 5;
		dropPercent = 50;
		baselineWindowMinutes = 60;
		ignorePatterns = '';
		traceName = '*';
		thresholdCost = 0.5;
		sloId = '';
		longWindowMinutes = 60;
		shortWindowMinutes = 5;
		burnRateThreshold = 14.4;
		consumedPercent = 80;
	}

	function populateFromRule(r: NotificationRule) {
		name = r.name;
		channelId = r.channelId.toString();
		ruleType = r.ruleType;
		cooldownMinutes = r.cooldownMinutes;
		severity = r.severity || '';
		const cfg = r.config || {};

		switch (r.ruleType) {
			case 'error_rate_threshold':
				thresholdPercent = cfg.thresholdPercent ?? 5;
				lookbackMinutes = cfg.lookbackMinutes ?? 5;
				minRequests = cfg.minRequests ?? 10;
				break;
			case 'endpoint_p95_threshold':
			case 'endpoint_p99_threshold':
				endpoint = cfg.endpoint ?? '*';
				thresholdMs = cfg.thresholdMs ?? 500;
				lookbackMinutes = cfg.lookbackMinutes ?? 5;
				break;
			case 'apdex_drop':
				thresholdApdex = cfg.thresholdApdex ?? 0.85;
				lookbackMinutes = cfg.lookbackMinutes ?? 15;
				minRequests = cfg.minRequests ?? 50;
				break;
			case 'metric_threshold':
				metricName = cfg.metricName ?? '';
				operator = cfg.operator ?? 'gt';
				thresholdValue = cfg.thresholdValue ?? 90;
				aggregation = cfg.aggregation ?? 'avg';
				metricTags = Object.entries(cfg.tags ?? {})
					.map(([k, v]) => `${k}=${v}`)
					.join(', ');
				metricGroupBy = (cfg.groupBy ?? []).join(', ');
				lookbackMinutes = cfg.lookbackMinutes ?? 5;
				metricMinCount = cfg.minCount ? String(cfg.minCount) : '';
				goodThreshold = cfg.goodThreshold ? String(cfg.goodThreshold) : '';
				break;
			case 'metric_release_regression':
				metricName = cfg.metricName ?? '';
				aggregation = cfg.aggregation ?? 'p75';
				regressionPercent = cfg.thresholdPercent ?? 20;
				regressionSplit = (cfg.groupBy ?? [])[0] ?? '';
				metricMinCount = cfg.minCount ? String(cfg.minCount) : '';
				lookbackMinutes = cfg.lookbackMinutes ?? 180;
				break;
			case 'no_data':
				dataType = cfg.dataType ?? 'any';
				silenceMinutes = cfg.silenceMinutes ?? 10;
				break;
			case 'error_count_threshold':
				thresholdCount = cfg.thresholdCount ?? 100;
				lookbackMinutes = cfg.lookbackMinutes ?? 60;
				break;
			case 'task_duration_threshold':
				taskName = cfg.taskName ?? '*';
				thresholdMs = cfg.thresholdMs ?? 30000;
				lookbackMinutes = cfg.lookbackMinutes ?? 30;
				break;
			case 'task_failure_rate':
				taskName = cfg.taskName ?? '*';
				thresholdPercent = cfg.thresholdPercent ?? 10;
				lookbackMinutes = cfg.lookbackMinutes ?? 60;
				minExecutions = cfg.minExecutions ?? 5;
				break;
			case 'throughput_drop':
				dropPercent = cfg.dropPercent ?? 50;
				lookbackMinutes = cfg.lookbackMinutes ?? 15;
				baselineWindowMinutes = cfg.baselineWindowMinutes ?? 60;
				break;
			case 'endpoint_error_rate':
				endpoint = cfg.endpoint ?? '*';
				thresholdPercent = cfg.thresholdPercent ?? 2;
				lookbackMinutes = cfg.lookbackMinutes ?? 10;
				minRequests = cfg.minRequests ?? 20;
				break;
			case 'new_error':
				ignorePatterns = (cfg.ignorePatterns || []).join(', ');
				break;
			case 'impact_score_critical':
			case 'impact_score_high':
			case 'impact_score_medium':
				minRequests = cfg.minRequests ?? 50;
				break;
			case 'ai_trace_cost':
				traceName = cfg.traceName ?? '*';
				thresholdCost = cfg.thresholdCost ?? 0.5;
				break;
			case 'ai_conversation_cost':
				conversationThresholdCost = cfg.thresholdCost ?? 5;
				break;
			case 'ai_flagged_content':
				flaggedTermsFilter = (cfg.terms || []).join(', ');
				break;
			case 'slo_burn_rate':
				sloId = cfg.sloId ? String(cfg.sloId) : '';
				longWindowMinutes = cfg.longWindowMinutes ?? 60;
				shortWindowMinutes = cfg.shortWindowMinutes ?? 5;
				burnRateThreshold = cfg.burnRateThreshold ?? 14.4;
				break;
			case 'slo_budget_consumed':
				sloId = cfg.sloId ? String(cfg.sloId) : '';
				consumedPercent = cfg.consumedPercent ?? 80;
				break;
		}
	}

	function parseMetricTags(value: string): Record<string, string> {
		const tags: Record<string, string> = {};
		for (const part of value.split(',')) {
			if (!part.trim()) continue;
			const eq = part.indexOf('=');
			const key = (eq === -1 ? part : part.slice(0, eq)).trim();
			tags[key] = eq === -1 ? '' : part.slice(eq + 1).trim();
		}
		return tags;
	}

	function buildConfig(): NotificationRuleConfig {
		switch (ruleType) {
			case 'error_rate_threshold':
				return { thresholdPercent, lookbackMinutes, minRequests };
			case 'endpoint_p95_threshold':
			case 'endpoint_p99_threshold':
				return { endpoint, thresholdMs, lookbackMinutes };
			case 'apdex_drop':
				return { thresholdApdex, lookbackMinutes, minRequests };
			case 'metric_threshold':
				return {
					metricName,
					operator,
					thresholdValue,
					aggregation,
					lookbackMinutes,
					tags: parseMetricTags(metricTags),
					groupBy: metricGroupBy
						.split(',')
						.map((k) => k.trim())
						.filter(Boolean),
					minCount: optionalNumber(metricMinCount),
					goodThreshold: aggregation === 'good_ratio' ? optionalNumber(goodThreshold) : undefined
				};
			case 'metric_release_regression':
				return {
					metricName,
					aggregation,
					thresholdPercent: regressionPercent,
					minCount: optionalNumber(metricMinCount),
					lookbackMinutes,
					groupBy: regressionSplit ? [regressionSplit] : undefined
				};
			case 'no_data':
				return { dataType, silenceMinutes };
			case 'error_count_threshold':
				return { thresholdCount, lookbackMinutes };
			case 'task_duration_threshold':
				return { taskName, thresholdMs, lookbackMinutes };
			case 'task_failure_rate':
				return { taskName, thresholdPercent, lookbackMinutes, minExecutions };
			case 'throughput_drop':
				return { dropPercent, lookbackMinutes, baselineWindowMinutes };
			case 'endpoint_error_rate':
				return { endpoint, thresholdPercent, lookbackMinutes, minRequests };
			case 'new_error': {
				const patterns = ignorePatterns
					.split(',')
					.map((p) => p.trim())
					.filter((p) => p);
				return { ignorePatterns: patterns };
			}
			case 'impact_score_critical':
			case 'impact_score_high':
			case 'impact_score_medium':
				return { minRequests };
			case 'ai_trace_cost':
				return { traceName, thresholdCost };
			case 'ai_conversation_cost':
				return { thresholdCost: conversationThresholdCost };
			case 'ai_flagged_content': {
				const terms = flaggedTermsFilter
					.split(',')
					.map((t) => t.trim().toLowerCase())
					.filter((t) => t);
				return { terms };
			}
			case 'slo_burn_rate':
				return {
					sloId: parseInt(sloId) || 0,
					longWindowMinutes,
					shortWindowMinutes,
					burnRateThreshold
				};
			case 'slo_budget_consumed':
				return { sloId: parseInt(sloId) || 0, consumedPercent };
			default:
				return {};
		}
	}

	async function handleSubmit() {
		loading = true;
		error = '';

		try {
			const body = {
				channelId: parseInt(channelId),
				name,
				ruleType,
				config: buildConfig(),
				cooldownMinutes,
				severity
			};

			if (isEditing) {
				await api.put(`/notification-rules/${rule!.id}`, body, {
					projectId: projectsState.currentProjectId ?? undefined
				});
				toast.success(m.notif_rule_toast_updated(), { position: 'top-center' });
			} else {
				await api.post('/notification-rules', body, {
					projectId: projectsState.currentProjectId ?? undefined
				});
				toast.success(m.notif_rule_toast_created(), { position: 'top-center' });
			}
			onSaved();
		} catch (e: unknown) {
			error = e instanceof Error ? e.message : m.notif_rule_save_error();
		} finally {
			loading = false;
		}
	}

	function handleOpenChange(isOpen: boolean) {
		if (!isOpen) {
			resetForm();
		} else if (rule) {
			populateFromRule(rule);
		} else {
			resetForm();
		}
		open = isOpen;
	}

	$effect(() => {
		if (open && rule) {
			populateFromRule(rule);
		} else if (open && !rule) {
			resetForm();
		}
	});
</script>

<AlertDialog.Root {open} onOpenChange={handleOpenChange}>
	<AlertDialog.Content class="max-h-[85vh] max-w-lg overflow-y-auto">
		<AlertDialog.Header>
			<AlertDialog.Title
				>{isEditing ? m.notif_rule_edit_title() : m.notif_action_new_rule()}</AlertDialog.Title
			>
			<AlertDialog.Description>
				{isEditing ? m.notif_rule_edit_desc() : m.notif_rule_new_desc()}
			</AlertDialog.Description>
		</AlertDialog.Header>

		<form
			onsubmit={(e) => {
				e.preventDefault();
				handleSubmit();
			}}
			class="space-y-4"
		>
			<ErrorAlert {error} />

			<div class="space-y-2">
				<Label for="rule-name">{m.notif_col_name()}</Label>
				<Input
					id="rule-name"
					bind:value={name}
					placeholder={m.notif_rule_name_placeholder()}
					required
				/>
			</div>

			<div class="space-y-2">
				<Label for="rule-channel">{m.notif_col_channel()}</Label>
				<Select.Root type="single" bind:value={channelId}>
					<Select.Trigger class="w-full">
						{channels.find((c) => c.id.toString() === channelId)?.name ||
							m.notif_rule_select_channel()}
					</Select.Trigger>
					<Select.Content>
						{#each channels as ch, __index (__index)}
							<Select.Item value={ch.id.toString()}>{ch.name}</Select.Item>
						{/each}
					</Select.Content>
				</Select.Root>
			</div>

			<div class="space-y-2">
				<Label for="rule-type">{m.notif_rule_field_type()}</Label>
				<Select.Root
					type="single"
					bind:value={ruleType}
					onValueChange={(type) => {
						// Releases are compared the way web vitals are read. A new rule would otherwise
						// inherit the average the other rule types start from.
						if (type === 'metric_release_regression' && !rule) aggregation = 'p75';
					}}
				>
					<Select.Trigger class="w-full">
						{ruleTypeOptions.find((o) => o.value === ruleType)?.label || m.notif_select_type()}
					</Select.Trigger>
					<Select.Content>
						{#each visibleRuleTypes as option, __index (__index)}
							<Select.Item value={option.value}>{option.label}</Select.Item>
						{/each}
					</Select.Content>
				</Select.Root>
			</div>

			{#if ruleTypeDescriptions[ruleType]}
				<Alert.Root
					class="border-amber-200 bg-amber-50 text-amber-900 dark:border-amber-800 dark:bg-amber-950/50 dark:text-amber-200 "
				>
					<TriangleAlert class="text-amber-600 dark:text-amber-400" />
					<Alert.Description class="text-amber-800 dark:text-amber-300"
						>{ruleTypeDescriptions[ruleType]}</Alert.Description
					>
				</Alert.Root>
			{/if}

			<div class="space-y-3 rounded-md border p-3">
				<p class="text-sm font-medium text-muted-foreground">{m.notif_rule_config_heading()}</p>

				{#if ruleType === 'error_rate_threshold'}
					<div class="space-y-2">
						<Label for="cfg-threshold">{m.notif_rule_field_threshold_pct()}</Label>
						<Input
							id="cfg-threshold"
							type="number"
							bind:value={thresholdPercent}
							step="0.1"
							min="0"
						/>
					</div>
					<div class="space-y-2">
						<Label for="cfg-lookback">{m.notif_rule_field_lookback_min()}</Label>
						<Input id="cfg-lookback" type="number" bind:value={lookbackMinutes} min="1" />
					</div>
					<div class="space-y-2">
						<Label for="cfg-min-req">{m.notif_rule_field_min_requests()}</Label>
						<Input id="cfg-min-req" type="number" bind:value={minRequests} min="1" />
					</div>
				{:else if ruleType === 'endpoint_p95_threshold' || ruleType === 'endpoint_p99_threshold'}
					<div class="space-y-2">
						<Label for="cfg-endpoint">{m.notif_rule_field_endpoint_all()}</Label>
						<Input id="cfg-endpoint" bind:value={endpoint} placeholder="GET /api/users" />
					</div>
					<div class="space-y-2">
						<Label for="cfg-threshold-ms">{m.notif_rule_field_threshold_ms()}</Label>
						<Input id="cfg-threshold-ms" type="number" bind:value={thresholdMs} min="1" />
					</div>
					<div class="space-y-2">
						<Label for="cfg-lookback-p">{m.notif_rule_field_lookback_min()}</Label>
						<Input id="cfg-lookback-p" type="number" bind:value={lookbackMinutes} min="1" />
					</div>
				{:else if ruleType === 'apdex_drop'}
					<div class="space-y-2">
						<Label for="cfg-apdex">{m.notif_rule_field_apdex()}</Label>
						<Input
							id="cfg-apdex"
							type="number"
							bind:value={thresholdApdex}
							step="0.01"
							min="0"
							max="1"
						/>
					</div>
					<div class="space-y-2">
						<Label for="cfg-lookback-a">{m.notif_rule_field_lookback_min()}</Label>
						<Input id="cfg-lookback-a" type="number" bind:value={lookbackMinutes} min="1" />
					</div>
					<div class="space-y-2">
						<Label for="cfg-min-req-a">{m.notif_rule_field_min_requests()}</Label>
						<Input id="cfg-min-req-a" type="number" bind:value={minRequests} min="1" />
					</div>
				{:else if ruleType === 'metric_release_regression'}
					<div class="space-y-2">
						<Label for="cfg-regression-metric">{m.notif_rule_field_metric_name()}</Label>
						<Input
							id="cfg-regression-metric"
							bind:value={metricName}
							placeholder={isFrontendProject ? metricNames[0] : 'http.server.request.duration'}
							list={isFrontendProject ? 'cfg-client-metrics' : undefined}
						/>
						{#if isFrontendProject}
							<datalist id="cfg-client-metrics">
								{#each metricNames as metric (metric)}
									<option value={metric}></option>
								{/each}
							</datalist>
						{/if}
						<p class="text-xs text-muted-foreground">
							{m.notif_rule_regression_metric_hint()}
						</p>
					</div>
					<div class="space-y-2">
						<Label for="cfg-regression-agg">{m.notif_rule_field_compared_by()}</Label>
						<Select.Root type="single" bind:value={aggregation}>
							<Select.Trigger class="w-full">
								{regressionAggregations.find((o) => o.value === aggregation)?.label || aggregation}
							</Select.Trigger>
							<Select.Content>
								{#each regressionAggregations as option (option.value)}
									<Select.Item value={option.value}>{option.label}</Select.Item>
								{/each}
							</Select.Content>
						</Select.Root>
					</div>
					<div class="space-y-2">
						<Label for="cfg-regression-split">{m.notif_rule_field_compare_within()}</Label>
						<Select.Root type="single" bind:value={regressionSplit}>
							<Select.Trigger id="cfg-regression-split" class="w-full">
								{regressionSplits.find((o) => o.value === regressionSplit)?.label ||
									regressionSplit}
							</Select.Trigger>
							<Select.Content>
								{#each regressionSplits as option (option.value)}
									<Select.Item value={option.value}>{option.label}</Select.Item>
								{/each}
							</Select.Content>
						</Select.Root>
						<p class="text-xs text-muted-foreground">
							{regressionSplit
								? m.notif_rule_regression_split_hint_each()
								: m.notif_rule_regression_split_hint_weighted()}
							{m.notif_rule_regression_chance_hint()}
						</p>
					</div>
					<div class="space-y-2">
						<Label for="cfg-regression-pct">{m.notif_rule_field_allowed_regression()}</Label>
						<Input id="cfg-regression-pct" type="number" bind:value={regressionPercent} min="1" />
					</div>
					<div class="space-y-2">
						<Label for="cfg-regression-min"
							>{m.notif_rule_field_observations_before_judging()}</Label
						>
						<Input
							id="cfg-regression-min"
							type="number"
							bind:value={metricMinCount}
							min="1"
							placeholder="100"
						/>
					</div>
					<div class="space-y-2">
						<Label for="cfg-regression-lookback">{m.notif_rule_field_lookback_min()}</Label>
						<Input
							id="cfg-regression-lookback"
							type="number"
							bind:value={lookbackMinutes}
							min="60"
							step="60"
						/>
					</div>
				{:else if ruleType === 'metric_threshold'}
					{#if isFrontendProject}
						<div class="space-y-2">
							<Label>{m.notif_rule_field_performance_presets()}</Label>
							<div class="flex flex-wrap gap-2">
								{#each metricPresets as preset (preset.id)}
									<Button
										type="button"
										variant="outline"
										size="sm"
										onclick={() => applyBrowserMetricPreset(preset)}
									>
										{preset.label}
									</Button>
								{/each}
							</div>
							<p class="text-xs text-muted-foreground">
								{m.notif_rule_performance_presets_hint()}
							</p>
						</div>
					{/if}
					<div class="space-y-2">
						<Label for="cfg-metric">{m.notif_rule_field_metric_name()}</Label>
						<Input
							id="cfg-metric"
							bind:value={metricName}
							placeholder={isFrontendProject ? metricNames[0] : 'cpu.used_pcnt'}
							list={isFrontendProject ? 'cfg-browser-metrics' : undefined}
						/>
						{#if isFrontendProject}
							<datalist id="cfg-browser-metrics">
								{#each metricNames as metric (metric)}
									<option value={metric}></option>
								{/each}
							</datalist>
						{/if}
					</div>
					<div class="space-y-2">
						<Label for="cfg-operator">{m.notif_rule_field_operator()}</Label>
						<Select.Root type="single" bind:value={operator}>
							<Select.Trigger class="w-full">
								{operatorOptions.find((o) => o.value === operator)?.label || operator}
							</Select.Trigger>
							<Select.Content>
								{#each operatorOptions as option, __index (__index)}
									<Select.Item value={option.value}>{option.label}</Select.Item>
								{/each}
							</Select.Content>
						</Select.Root>
					</div>
					<div class="space-y-2">
						<Label for="cfg-value">{m.notif_rule_field_threshold_value()}</Label>
						<Input id="cfg-value" type="number" bind:value={thresholdValue} step="0.1" />
					</div>
					<div class="space-y-2">
						<Label for="cfg-agg">{m.notif_rule_field_aggregation()}</Label>
						<Select.Root type="single" bind:value={aggregation}>
							<Select.Trigger class="w-full">
								{aggregationOptions.find((o) => o.value === aggregation)?.label || aggregation}
							</Select.Trigger>
							<Select.Content>
								{#each aggregationOptions as option, __index (__index)}
									<Select.Item value={option.value}>{option.label}</Select.Item>
								{/each}
							</Select.Content>
						</Select.Root>
					</div>
					{#if aggregation === 'good_ratio'}
						<div class="space-y-2">
							<Label for="cfg-good-threshold">{m.notif_rule_field_good_threshold()}</Label>
							<Input
								id="cfg-good-threshold"
								type="number"
								bind:value={goodThreshold}
								placeholder={m.notif_rule_good_threshold_placeholder()}
							/>
							<p class="text-xs text-muted-foreground">
								{m.notif_rule_good_threshold_hint()}
							</p>
						</div>
					{/if}
					<div class="space-y-2">
						<Label for="cfg-lookback-m">{m.notif_rule_field_lookback_min()}</Label>
						<Input id="cfg-lookback-m" type="number" bind:value={lookbackMinutes} min="1" />
					</div>
					<div class="space-y-2">
						<Label for="cfg-min-count">{m.notif_rule_field_min_observations()}</Label>
						<Input
							id="cfg-min-count"
							type="number"
							bind:value={metricMinCount}
							min="1"
							placeholder="10"
						/>
						<p class="text-xs text-muted-foreground">
							{m.notif_rule_min_observations_hint()}
						</p>
					</div>
					<div class="space-y-2">
						<Label for="cfg-metric-tags">{m.notif_rule_field_tag_filters()}</Label>
						<Input
							id="cfg-metric-tags"
							bind:value={metricTags}
							placeholder="outcome=failed, host.name=web-1"
						/>
					</div>
					<div class="space-y-2">
						<Label for="cfg-metric-group-by">{m.notif_rule_field_group_by_tags()}</Label>
						<Input id="cfg-metric-group-by" bind:value={metricGroupBy} placeholder="host.name" />
						<p class="text-xs text-muted-foreground">
							{m.notif_rule_group_by_hint()}
						</p>
					</div>
				{:else if ruleType === 'no_data'}
					<div class="space-y-2">
						<Label for="cfg-data-type">{m.notif_rule_field_data_type()}</Label>
						<Select.Root type="single" bind:value={dataType}>
							<Select.Trigger class="w-full">
								{dataTypeOptions.find((o) => o.value === dataType)?.label || dataType}
							</Select.Trigger>
							<Select.Content>
								{#each dataTypeOptions as option, __index (__index)}
									<Select.Item value={option.value}>{option.label}</Select.Item>
								{/each}
							</Select.Content>
						</Select.Root>
					</div>
					<div class="space-y-2">
						<Label for="cfg-silence">{m.notif_rule_field_silence_min()}</Label>
						<Input id="cfg-silence" type="number" bind:value={silenceMinutes} min="1" />
					</div>
				{:else if ruleType === 'error_count_threshold'}
					<div class="space-y-2">
						<Label for="cfg-count">{m.notif_rule_field_threshold_count()}</Label>
						<Input id="cfg-count" type="number" bind:value={thresholdCount} min="1" />
					</div>
					<div class="space-y-2">
						<Label for="cfg-lookback-ec">{m.notif_rule_field_lookback_min()}</Label>
						<Input id="cfg-lookback-ec" type="number" bind:value={lookbackMinutes} min="1" />
					</div>
				{:else if ruleType === 'task_duration_threshold'}
					<div class="space-y-2">
						<Label for="cfg-task">{m.notif_rule_field_task_name_all()}</Label>
						<Input id="cfg-task" bind:value={taskName} placeholder="sync_users" />
					</div>
					<div class="space-y-2">
						<Label for="cfg-threshold-ms-t">{m.notif_rule_field_threshold_ms()}</Label>
						<Input id="cfg-threshold-ms-t" type="number" bind:value={thresholdMs} min="1" />
					</div>
					<div class="space-y-2">
						<Label for="cfg-lookback-td">{m.notif_rule_field_lookback_min()}</Label>
						<Input id="cfg-lookback-td" type="number" bind:value={lookbackMinutes} min="1" />
					</div>
				{:else if ruleType === 'slo_burn_rate' || ruleType === 'slo_budget_consumed'}
					<div class="space-y-2">
						<Label>{m.notif_rule_field_slo()}</Label>
						<Select.Root type="single" bind:value={sloId}>
							<Select.Trigger class="w-full">
								{slos.find((s) => String(s.id) === sloId)?.name || m.notif_rule_select_slo()}
							</Select.Trigger>
							<Select.Content class="max-h-64 overflow-y-auto">
								{#each slos as s (s.id)}
									<Select.Item value={String(s.id)} label={s.name}>
										{s.name}
										<span class="ml-2 text-xs text-muted-foreground">
											{SLI_KIND_LABELS[s.sliKind]} · {s.targetPercent}% / {s.windowDays}d
										</span>
									</Select.Item>
								{/each}
							</Select.Content>
						</Select.Root>
						{#if slosStatus === 'error'}
							<p class="text-xs text-destructive">
								{m.notif_rule_slos_load_error()}
								<button
									type="button"
									class="underline underline-offset-2"
									onclick={() => loadSlos()}
								>
									{m.notif_rule_action_retry()}
								</button>
							</p>
						{:else if slosStatus === 'loaded' && slos.length === 0}
							<p class="text-xs text-muted-foreground">
								{m.notif_rule_slos_empty_prefix()}
								<a class="text-primary underline-offset-2 hover:underline" href={resolve('/slos')}
									>{m.notif_rule_slos_page_link()}</a
								>{m.notif_rule_slos_empty_suffix()}
							</p>
						{/if}
					</div>
					{#if ruleType === 'slo_burn_rate'}
						<div class="space-y-2">
							<Label>{m.notif_rule_field_preset()}</Label>
							<div class="flex flex-wrap gap-2">
								{#each BURN_RATE_PRESETS as preset (preset.id)}
									<Button
										type="button"
										size="sm"
										variant={burnPreset === preset.id ? 'secondary' : 'outline'}
										onclick={() => applyBurnPreset(preset.id)}
									>
										{preset.label}
										{preset.burnRateThreshold}x · {windowLabel(preset.longWindowMinutes)} / {windowLabel(
											preset.shortWindowMinutes
										)}
									</Button>
								{/each}
							</div>
						</div>
						<div class="space-y-2">
							<Label for="cfg-burn-long">{m.notif_rule_field_long_window()}</Label>
							<Input id="cfg-burn-long" type="number" bind:value={longWindowMinutes} min="5" />
						</div>
						<div class="space-y-2">
							<Label for="cfg-burn-short">{m.notif_rule_field_short_window()}</Label>
							<Input id="cfg-burn-short" type="number" bind:value={shortWindowMinutes} min="1" />
						</div>
						<div class="space-y-2">
							<Label for="cfg-burn-threshold">{m.notif_rule_field_burn_rate_threshold()}</Label>
							<Input
								id="cfg-burn-threshold"
								type="number"
								bind:value={burnRateThreshold}
								step="0.1"
								min="0.1"
							/>
							<p class="text-xs text-muted-foreground">
								{m.notif_rule_burn_rate_hint()}
							</p>
						</div>
						{#if roundsBurnWindows}
							<WarningCallout title={m.notif_rule_burn_round_title()}>
								{m.notif_rule_burn_round_body({
									sliceMinutes: sloSliceMinutes,
									shortWindow: windowLabel(roundUpToSlice(shortWindowMinutes)),
									longWindow: windowLabel(roundUpToSlice(longWindowMinutes))
								})}
							</WarningCallout>
						{/if}
					{:else}
						<div class="space-y-2">
							<Label for="cfg-budget-consumed">{m.notif_rule_field_budget_consumed()}</Label>
							<Input
								id="cfg-budget-consumed"
								type="number"
								bind:value={consumedPercent}
								min="1"
								max="100"
							/>
						</div>
					{/if}
				{:else if ruleType === 'task_failure_rate'}
					<div class="space-y-2">
						<Label for="cfg-task-f">{m.notif_rule_field_task_name_all()}</Label>
						<Input id="cfg-task-f" bind:value={taskName} placeholder="sync_users" />
					</div>
					<div class="space-y-2">
						<Label for="cfg-threshold-pct">{m.notif_rule_field_threshold_pct()}</Label>
						<Input
							id="cfg-threshold-pct"
							type="number"
							bind:value={thresholdPercent}
							step="0.1"
							min="0"
						/>
					</div>
					<div class="space-y-2">
						<Label for="cfg-lookback-tf">{m.notif_rule_field_lookback_min()}</Label>
						<Input id="cfg-lookback-tf" type="number" bind:value={lookbackMinutes} min="1" />
					</div>
					<div class="space-y-2">
						<Label for="cfg-min-exec">{m.notif_rule_field_min_executions()}</Label>
						<Input id="cfg-min-exec" type="number" bind:value={minExecutions} min="1" />
					</div>
				{:else if ruleType === 'throughput_drop'}
					<div class="space-y-2">
						<Label for="cfg-drop">{m.notif_rule_field_drop_pct()}</Label>
						<Input id="cfg-drop" type="number" bind:value={dropPercent} step="0.1" min="0" />
					</div>
					<div class="space-y-2">
						<Label for="cfg-lookback-tp">{m.notif_rule_field_lookback_min()}</Label>
						<Input id="cfg-lookback-tp" type="number" bind:value={lookbackMinutes} min="1" />
					</div>
					<div class="space-y-2">
						<Label for="cfg-baseline">{m.notif_rule_field_baseline_window()}</Label>
						<Input id="cfg-baseline" type="number" bind:value={baselineWindowMinutes} min="1" />
					</div>
				{:else if ruleType === 'endpoint_error_rate'}
					<div class="space-y-2">
						<Label for="cfg-endpoint-er">{m.notif_rule_field_endpoint()}</Label>
						<Input id="cfg-endpoint-er" bind:value={endpoint} placeholder="POST /api/checkout" />
					</div>
					<div class="space-y-2">
						<Label for="cfg-threshold-er">{m.notif_rule_field_threshold_pct()}</Label>
						<Input
							id="cfg-threshold-er"
							type="number"
							bind:value={thresholdPercent}
							step="0.1"
							min="0"
						/>
					</div>
					<div class="space-y-2">
						<Label for="cfg-lookback-er">{m.notif_rule_field_lookback_min()}</Label>
						<Input id="cfg-lookback-er" type="number" bind:value={lookbackMinutes} min="1" />
					</div>
					<div class="space-y-2">
						<Label for="cfg-min-req-er">{m.notif_rule_field_min_requests()}</Label>
						<Input id="cfg-min-req-er" type="number" bind:value={minRequests} min="1" />
					</div>
				{:else if ruleType === 'new_error'}
					<div class="space-y-2">
						<Label for="cfg-ignore">{m.notif_rule_field_ignore_patterns()}</Label>
						<Input
							id="cfg-ignore"
							bind:value={ignorePatterns}
							placeholder="*timeout*, *context canceled*"
						/>
					</div>
				{:else if ruleType === 'impact_score_critical' || ruleType === 'impact_score_high' || ruleType === 'impact_score_medium'}
					<div class="space-y-2">
						<Label for="cfg-min-req-impact">{m.notif_rule_field_min_requests()}</Label>
						<Input id="cfg-min-req-impact" type="number" bind:value={minRequests} min="1" />
					</div>
				{:else if ruleType === 'ai_trace_cost'}
					<div class="space-y-2">
						<Label for="cfg-trace-name">{m.notif_rule_field_trace_name_all()}</Label>
						<Input
							id="cfg-trace-name"
							bind:value={traceName}
							placeholder={m.notif_rule_trace_name_placeholder()}
						/>
					</div>
					<div class="space-y-2">
						<Label for="cfg-threshold-cost">{m.notif_rule_field_cost_threshold()}</Label>
						<Input
							id="cfg-threshold-cost"
							type="number"
							bind:value={thresholdCost}
							step="0.01"
							min="0"
						/>
					</div>
				{:else if ruleType === 'ai_conversation_cost'}
					<div class="space-y-2">
						<Label for="cfg-conv-threshold-cost">{m.notif_rule_field_cost_threshold()}</Label>
						<Input
							id="cfg-conv-threshold-cost"
							type="number"
							bind:value={conversationThresholdCost}
							step="0.01"
							min="0"
						/>
					</div>
				{:else if ruleType === 'ai_flagged_content'}
					<div class="space-y-2">
						<Label for="cfg-flagged-terms">{m.notif_rule_field_flagged_terms()}</Label>
						<Input
							id="cfg-flagged-terms"
							bind:value={flaggedTermsFilter}
							placeholder={m.notif_rule_flagged_terms_placeholder()}
						/>
						<p class="text-xs text-muted-foreground">
							{m.notif_rule_flagged_terms_hint()}
						</p>
					</div>
				{/if}
			</div>

			{#if ruleType !== 'check_down'}
				<div class="space-y-2">
					<Label for="rule-cooldown">{m.notif_rule_field_cooldown()}</Label>
					<Input id="rule-cooldown" type="number" bind:value={cooldownMinutes} min="1" />
				</div>
			{/if}

			<div class="space-y-2">
				<Label for="rule-severity">{m.notif_col_severity()}</Label>
				<Select.Root type="single" bind:value={severity}>
					<Select.Trigger class="w-full">
						{severityOptions.find((o) => o.value === severity)?.label || m.notif_severity_auto()}
					</Select.Trigger>
					<Select.Content>
						{#each severityOptions as option, __index (__index)}
							<Select.Item value={option.value}>{option.label}</Select.Item>
						{/each}
					</Select.Content>
				</Select.Root>
			</div>
		</form>

		<AlertDialog.Footer>
			<AlertDialog.Cancel disabled={loading}>{m.notif_action_cancel()}</AlertDialog.Cancel>
			<Button variant={isEditing ? 'default' : 'success'} onclick={handleSubmit} disabled={loading}>
				{#if isEditing}
					<Check class="mr-2 h-4 w-4" />
					{#if loading}
						{m.notif_action_updating()}
					{:else}
						{m.notif_action_update_rule()}
					{/if}
				{:else}
					<Plus class="mr-2 h-4 w-4" />
					{#if loading}
						{m.notif_action_creating()}
					{:else}
						{m.notif_action_new_rule()}
					{/if}
				{/if}
			</Button>
		</AlertDialog.Footer>
	</AlertDialog.Content>
</AlertDialog.Root>
