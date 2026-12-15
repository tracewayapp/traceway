<script lang="ts">
	import * as m from '$lib/paraglide/messages';
	import { untrack } from 'svelte';
	import { api } from '$lib/api';
	import * as Sheet from '$lib/components/ui/sheet';
	import * as Select from '$lib/components/ui/select';
	import { Button } from '$lib/components/ui/button';
	import { Input } from '$lib/components/ui/input';
	import { Label } from '$lib/components/ui/label';
	import { Checkbox } from '$lib/components/ui/checkbox';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import { WarningCallout } from '$lib/components/ui/warning-callout';
	import KeyValueRows from '$lib/components/synthetics/key-value-rows.svelte';
	import TagFilter from '$lib/components/dashboard/tag-filter.svelte';
	import {
		projectsState,
		isFrontendFramework,
		isMobileFramework
	} from '$lib/state/projects.svelte';
	import {
		BACKEND_SLI_KINDS,
		FRONTEND_SLI_KINDS,
		SLO_WINDOW_OPTIONS,
		type GoodCondition,
		type MetricAggregation,
		type MetricOperator,
		type SliConfig,
		type SliKind,
		type SLO,
		type SloPreview,
		type SpanSliAttribute
	} from '$lib/state/slos.svelte';
	import type { DiscoveredMetric } from '$lib/types/dashboard';
	import { SPAN_KIND_OPTIONS } from '$lib/utils/span-fields';
	import { parseSpanAttributeFilter, type SpanAttributeFilter } from '$lib/utils/span-explorer';
	import { getErrorMessage } from '$lib/utils/errors';
	import { formatSloPercent } from '$lib/utils/slo-math';
	import { loadTagValues } from '$lib/utils/dashboard-scope';
	import { Check, FlaskConical, Plus } from '@lucide/svelte';
	import { toast } from 'svelte-sonner';

	interface Props {
		open: boolean;
		slo: SLO | null;
		onSaved: () => void;
	}

	let { open = $bindable(), slo, onSaved }: Props = $props();

	const isEditing = $derived(slo !== null);
	let loading = $state(false);
	let error = $state('');

	let name = $state('');
	let description = $state('');
	let sliKind = $state<SliKind>('endpoint');
	let targetPercent = $state('99.9');
	let windowDays = $state('30');
	let enabled = $state(true);

	let endpointName = $state('');
	let endpointGood = $state<GoodCondition>('availability');
	let endpointLatencyMs = $state('500');

	let spanService = $state('');
	let spanName = $state('');
	let spanKind = $state('');
	let spanAttrRows = $state<{ key: string; value: string }[]>([]);
	let spanGood = $state<GoodCondition>('availability');
	let spanLatencyMs = $state('500');

	let taskName = $state('');

	let checkIds = $state<string[]>([]);

	let metricSource = $state<'metric' | 'promql' | 'logql' | 'traceql'>('metric');
	let metricQuery = $state('');
	const sourceOptions = $derived([
		{ value: 'metric', label: m.slos_field_metric() },
		{ value: 'promql', label: m.dashboards_source_promql() },
		{ value: 'logql', label: m.dashboards_source_logql() },
		{ value: 'traceql', label: m.dashboards_source_traceql() }
	]);
	let metricName = $state('');
	let metricTags = $state<Record<string, string>>({});
	let metricAggregation = $state<MetricAggregation>('avg');
	const distribution = $derived(metricSource === 'metric' && metricAggregation === 'distribution');
	let metricOperator = $state<MetricOperator>('lt');
	let metricThreshold = $state('');
	let sliceMinutes = $state('5');
	let missingIsBad = $state(false);
	// Creating only: one objective per value of a dimension, so every OS or form factor
	// has its own error budget instead of an average that hides the worst one.
	let splitBy = $state('');
	const MAX_SPLIT_SLOS = 20;

	let sessionAppVersion = $state('');
	let includeMessages = $state(false);

	let endpointOptions = $state<string[]>([]);
	let taskOptions = $state<string[]>([]);
	let serviceOptions = $state<string[]>([]);
	let checks = $state<{ id: number; name: string; checkType: string }[]>([]);
	let metrics = $state<DiscoveredMetric[]>([]);
	let loadedPickers = $state<Record<string, boolean>>({});

	let previewing = $state(false);
	let preview = $state<SloPreview | null>(null);
	let previewError = $state('');

	let originalDefinition = $state('');

	const isFrontendProject = $derived(
		!!projectsState.currentProject && isFrontendFramework(projectsState.currentProject.framework)
	);
	// Mobile projects chart app.* metrics, not web vitals. React Native reports requests and sessions, but no app
	// start or screen display times.
	const isAppProject = $derived(
		!!projectsState.currentProject && isMobileFramework(projectsState.currentProject.framework)
	);
	const isReactNativeProject = $derived(projectsState.currentProject?.framework === 'react-native');
	const defaultKind = $derived<SliKind>(isFrontendProject ? 'session' : 'endpoint');
	function sliKindLabel(kind: SliKind): string {
		switch (kind) {
			case 'endpoint':
				return m.slos_kind_endpoint();
			case 'span':
				return m.slos_kind_span();
			case 'task':
				return m.slos_kind_task();
			case 'monitor':
				return m.slos_kind_monitor();
			case 'metric':
				return m.slos_kind_metric();
			case 'session':
				return m.slos_kind_session();
		}
	}

	const kindOptions = $derived.by(() => {
		const kinds = isFrontendProject ? FRONTEND_SLI_KINDS : BACKEND_SLI_KINDS;
		const list = slo && !kinds.includes(slo.sliKind) ? [...kinds, slo.sliKind] : kinds;
		return list.map((kind) => ({ value: kind, label: sliKindLabel(kind) }));
	});
	const windowOptions = $derived(
		SLO_WINDOW_OPTIONS.map((option) => ({
			value: option.value,
			label: m.slos_window_days({ days: option.value })
		}))
	);
	const kindHelp = $derived<Record<SliKind, string>>({
		endpoint: m.slos_kind_help_endpoint(),
		span: m.slos_kind_help_span(),
		task: m.slos_kind_help_task(),
		monitor: m.slos_kind_help_monitor(),
		metric: m.slos_kind_help_metric(),
		session: m.slos_kind_help_session()
	});
	const goodOptions = $derived([
		{ value: 'availability', label: m.slos_good_status_below_500() },
		{ value: 'latency', label: m.slos_good_faster_than_threshold() }
	]);
	const spanGoodOptions = $derived([
		{ value: 'availability', label: m.slos_good_span_not_error() },
		{ value: 'latency', label: m.slos_good_faster_than_threshold() }
	]);
	const spanKindOptions = $derived([{ value: '', label: m.slos_any_kind() }, ...SPAN_KIND_OPTIONS]);
	const sliceOptions = $derived([
		{ value: '1', label: m.slos_slice_1m() },
		{ value: '5', label: m.slos_slice_5m() },
		{ value: '15', label: m.slos_slice_15m() },
		{ value: '60', label: m.slos_slice_1h() }
	]);
	const aggregationOptions = $derived([
		{ value: 'avg', label: m.slos_agg_avg() },
		{ value: 'min', label: m.slos_agg_min() },
		{ value: 'max', label: m.slos_agg_max() },
		{ value: 'sum', label: m.slos_agg_sum() },
		{ value: 'last', label: m.slos_agg_last() },
		{ value: 'distribution', label: m.slos_agg_distribution() }
	]);
	const operatorOptions = $derived([
		{ value: 'lt', label: m.slos_op_lt() },
		{ value: 'lte', label: m.slos_op_lte() },
		{ value: 'gt', label: m.slos_op_gt() },
		{ value: 'gte', label: m.slos_op_gte() }
	]);

	function labelOf(options: { value: string; label: string }[], value: string, fallback: string) {
		return options.find((option) => option.value === value)?.label ?? fallback;
	}

	function resetForm() {
		name = '';
		description = '';
		sliKind = defaultKind;
		targetPercent = '99.9';
		windowDays = '30';
		enabled = true;
		endpointName = '';
		endpointGood = 'availability';
		endpointLatencyMs = '500';
		spanService = '';
		spanName = '';
		spanKind = '';
		spanAttrRows = [];
		spanGood = 'availability';
		spanLatencyMs = '500';
		taskName = '';
		checkIds = [];
		metricSource = 'metric';
		metricQuery = '';
		metricName = '';
		metricTags = {};
		splitBy = '';
		metricAggregation = isFrontendProject ? 'distribution' : 'avg';
		metricOperator = isFrontendProject ? 'lte' : 'lt';
		metricThreshold = '';
		sliceMinutes = '5';
		missingIsBad = false;
		sessionAppVersion = '';
		includeMessages = false;
		preview = null;
		previewError = '';
		error = '';
		originalDefinition = '';
	}

	function populateFromSlo(s: SLO) {
		resetForm();
		name = s.name;
		description = s.description;
		sliKind = s.sliKind;
		targetPercent = String(s.targetPercent);
		windowDays = String(s.windowDays);
		enabled = s.enabled;
		const cfg = s.sliConfig as unknown as Record<string, unknown>;
		switch (s.sliKind) {
			case 'endpoint':
				endpointName = (cfg.endpoint as string) ?? '';
				endpointGood = (cfg.good as GoodCondition) ?? 'availability';
				endpointLatencyMs = String((cfg.latencyThresholdMs as number) || 500);
				break;
			case 'span':
				spanService = (cfg.serviceName as string) ?? '';
				spanName = (cfg.name as string) ?? '';
				spanKind = cfg.kind === null || cfg.kind === undefined ? '' : String(cfg.kind);
				spanAttrRows = ((cfg.attributes as SpanSliAttribute[]) ?? []).map((a) => ({ ...a }));
				spanGood = (cfg.good as GoodCondition) ?? 'availability';
				spanLatencyMs = String((cfg.latencyThresholdMs as number) || 500);
				break;
			case 'task':
				taskName = (cfg.taskName as string) ?? '';
				break;
			case 'monitor':
				checkIds = ((cfg.checkIds as number[]) ?? []).map(String);
				break;
			case 'metric':
				metricSource =
					cfg.type === 'logql' || cfg.type === 'promql' || cfg.type === 'traceql'
						? cfg.type
						: 'metric';
				metricQuery = (cfg.query as string) ?? '';
				metricName = (cfg.metricName as string) ?? '';
				metricTags = { ...((cfg.tags as Record<string, string>) ?? {}) };
				metricAggregation = (cfg.aggregation as MetricAggregation) ?? 'avg';
				metricOperator = (cfg.operator as MetricOperator) ?? 'lt';
				metricThreshold = String(cfg.threshold ?? '');
				sliceMinutes = String(s.bucketMinutes || 5);
				missingIsBad = !!cfg.missingIsBad;
				break;
			case 'session':
				sessionAppVersion = (cfg.appVersion as string) ?? '';
				includeMessages = !!cfg.includeMessages;
				break;
		}
		originalDefinition = currentDefinition() ?? '';
	}

	$effect(() => {
		const current = slo;
		if (open && current) {
			untrack(() => populateFromSlo(current));
		} else if (open && !current) {
			untrack(resetForm);
		}
		if (!open) {
			loadedPickers = {};
		}
	});

	$effect(() => {
		if (!open) return;
		loadPickers(sliKind);
	});

	$effect(() => {
		void currentDefinition();
		preview = null;
		previewError = '';
	});

	function handleOpenChange(value: boolean) {
		open = value;
		if (!value) {
			error = '';
		}
	}

	function rangeParams(days: number): { fromDate: string; toDate: string } {
		const now = new Date();
		return {
			fromDate: new Date(now.getTime() - days * 24 * 60 * 60 * 1000).toISOString(),
			toDate: now.toISOString()
		};
	}

	const projectQuery = () => ({ projectId: projectsState.currentProjectId ?? undefined });

	async function loadPickers(kind: SliKind) {
		if (loadedPickers[kind]) return;
		loadedPickers = { ...loadedPickers, [kind]: true };
		try {
			switch (kind) {
				case 'endpoint': {
					const response = await api.post(
						'/endpoints/grouped',
						{
							...rangeParams(7),
							orderBy: 'count',
							sortDirection: 'desc',
							search: '',
							rootFilter: '',
							pagination: { page: 1, pageSize: 100 }
						},
						projectQuery()
					);
					endpointOptions = (response.data || []).map((row: { endpoint: string }) => row.endpoint);
					break;
				}
				case 'task': {
					const response = await api.post(
						'/tasks/grouped',
						{
							...rangeParams(7),
							orderBy: 'count',
							sortDirection: 'desc',
							search: '',
							rootFilter: '',
							pagination: { page: 1, pageSize: 100 }
						},
						projectQuery()
					);
					taskOptions = (response.data || []).map((row: { taskName: string }) => row.taskName);
					break;
				}
				case 'span': {
					const response = await api.post(
						'/spans/search',
						{ ...rangeParams(1), orderBy: 'start_time desc', pagination: { page: 1, pageSize: 1 } },
						projectQuery()
					);
					serviceOptions = response.services || [];
					break;
				}
				case 'monitor': {
					const response = await api.get('/synthetics/checks', projectQuery());
					checks = response.checks || [];
					break;
				}
				case 'metric': {
					const { fromDate, toDate } = rangeParams(7);
					const response = await api.get(
						`/metrics/discover?from=${fromDate}&to=${toDate}`,
						projectQuery()
					);
					metrics = response.metrics || [];
					break;
				}
			}
		} catch (e) {
			console.error('Failed to load SLO picker options:', e);
		}
	}

	const loadMetricTagValues = (key: string) =>
		loadTagValues(projectsState.currentProjectId ?? undefined, metricName, key);

	const metricTagKeys = $derived(metrics.find((m) => m.name === metricName)?.tagKeys ?? []);
	const SPLIT_DIMENSIONS = [
		'service.version',
		'os.name',
		'browser.name',
		'device.form_factor',
		'device.class',
		'country',
		'network.type'
	];
	const splitKeys = $derived(
		SPLIT_DIMENSIONS.filter((key) => metricTagKeys.includes(key) && !(key in metricTags))
	);

	const serviceSelectOptions = $derived([
		{ value: '', label: m.slos_any_service() },
		...[...new Set([...serviceOptions, spanService].filter((s) => !!s))].map((s) => ({
			value: s,
			label: s
		}))
	]);

	const checksLabel = $derived.by(() => {
		if (checkIds.length === 0) return m.slos_select_monitors();
		const names = checks.filter((c) => checkIds.includes(String(c.id))).map((c) => c.name);
		if (names.length === 0) return m.slos_monitors_selected({ count: String(checkIds.length) });
		return names.join(', ');
	});

	function buildSpanAttributes(): SpanAttributeFilter[] {
		let attributes: SpanAttributeFilter[] = [];
		for (const row of spanAttrRows) {
			if (!row.key.trim() && !row.value.trim()) continue;
			const parsed = parseSpanAttributeFilter(row.key, row.value, attributes);
			if (typeof parsed === 'string') {
				throw new Error(parsed);
			}
			attributes = [...attributes, parsed];
		}
		return attributes;
	}

	function buildSliConfig(): SliConfig {
		switch (sliKind) {
			case 'endpoint':
				return {
					endpoint: endpointName.trim(),
					good: endpointGood,
					latencyThresholdMs: Number(endpointLatencyMs) || 0
				};
			case 'span':
				return {
					serviceName: spanService,
					name: spanName.trim(),
					kind: spanKind === '' ? null : Number(spanKind),
					attributes: buildSpanAttributes(),
					good: spanGood,
					latencyThresholdMs: Number(spanLatencyMs) || 0
				};
			case 'task':
				return { taskName: taskName.trim() };
			case 'monitor':
				return { checkIds: checkIds.map(Number) };
			case 'metric':
				return {
					...(metricSource === 'metric'
						? { metricName: metricName.trim(), tags: metricTags, aggregation: metricAggregation }
						: { type: metricSource, query: metricQuery.trim() }),
					operator: metricOperator,
					threshold: String(metricThreshold ?? '').trim() === '' ? null : Number(metricThreshold),
					missingIsBad: distribution ? false : missingIsBad
				};
			case 'session':
				return { appVersion: sessionAppVersion.trim(), includeMessages };
		}
	}

	function currentDefinition(): string | null {
		try {
			return JSON.stringify({
				sliKind,
				sliConfig: buildSliConfig(),
				bucketMinutes: sliKind === 'metric' ? Number(sliceMinutes) : 1
			});
		} catch {
			return null;
		}
	}

	const definitionChanged = $derived.by(() => {
		if (!isEditing || !originalDefinition) return false;
		const current = currentDefinition();
		return current !== null && current !== originalDefinition;
	});

	async function runPreview() {
		previewing = true;
		previewError = '';
		preview = null;
		const definition = currentDefinition();
		try {
			const result = await api.post(
				'/slos/preview',
				{
					sliKind,
					sliConfig: buildSliConfig(),
					bucketMinutes: sliKind === 'metric' ? Number(sliceMinutes) : 1
				},
				projectQuery()
			);
			if (currentDefinition() === definition) preview = result;
		} catch (e) {
			if (currentDefinition() === definition)
				previewError = getErrorMessage(e) || m.slos_preview_failed();
		} finally {
			previewing = false;
		}
	}

	async function handleSubmit() {
		loading = true;
		error = '';
		try {
			const payload = {
				name: name.trim(),
				description: description.trim(),
				sliKind,
				sliConfig: buildSliConfig(),
				targetPercent: Number(targetPercent),
				windowDays: Number(windowDays),
				bucketMinutes: sliKind === 'metric' ? Number(sliceMinutes) : 1,
				enabled
			};
			if (isEditing && slo) {
				await api.put(`/slos/${slo.id}`, payload, projectQuery());
				toast.success(m.slos_updated_toast(), { position: 'top-center' });
			} else if (sliKind === 'metric' && metricSource === 'metric' && splitBy) {
				const values = (await loadMetricTagValues(splitBy)).filter((v) => v && v !== 'other');
				if (values.length === 0) {
					error = m.slos_split_no_values({ dimension: splitBy });
					return;
				}
				if (values.length > MAX_SPLIT_SLOS) {
					error = m.slos_split_too_many({
						dimension: splitBy,
						count: String(values.length),
						max: String(MAX_SPLIT_SLOS)
					});
					return;
				}
				for (const value of values) {
					await api.post(
						'/slos',
						{
							...payload,
							name: `${payload.name} (${value})`,
							sliConfig: { ...payload.sliConfig, tags: { ...metricTags, [splitBy]: value } }
						},
						projectQuery()
					);
				}
				toast.success(m.slos_created_many_toast({ count: String(values.length) }), {
					position: 'top-center'
				});
			} else {
				await api.post('/slos', payload, projectQuery());
				toast.success(m.slos_created_toast(), { position: 'top-center' });
			}
			open = false;
			onSaved();
		} catch (e) {
			error = getErrorMessage(e) || m.slos_save_failed();
		} finally {
			loading = false;
		}
	}
</script>

<Sheet.Root {open} onOpenChange={handleOpenChange}>
	<Sheet.Content
		side="right"
		class="flex w-full flex-col gap-0 overflow-y-auto sm:w-[760px] sm:max-w-[min(760px,100vw)]"
	>
		<Sheet.Header class="border-b px-6 pb-4">
			<Sheet.Title>{isEditing ? m.slos_sheet_title_edit() : m.slos_sheet_title_new()}</Sheet.Title>
			<Sheet.Description>
				{isEditing ? m.slos_sheet_desc_edit() : m.slos_sheet_desc_new()}
			</Sheet.Description>
		</Sheet.Header>

		<form
			onsubmit={(e) => {
				e.preventDefault();
				handleSubmit();
			}}
			class="flex-1 space-y-5 px-6 py-5"
		>
			<ErrorAlert {error} />

			<div class="grid gap-4 sm:grid-cols-2">
				<div class="space-y-2">
					<Label for="slo-name">{m.slos_field_name()}</Label>
					<Input
						id="slo-name"
						bind:value={name}
						placeholder={m.slos_field_name_placeholder()}
						disabled={loading}
					/>
				</div>
				<div class="space-y-2">
					<Label for="slo-description">{m.slos_field_description()}</Label>
					<Input
						id="slo-description"
						bind:value={description}
						placeholder={m.slos_field_description_placeholder()}
						disabled={loading}
					/>
				</div>
			</div>

			<div class="grid gap-4 sm:grid-cols-3">
				<div class="space-y-2">
					<Label>{m.slos_field_indicator()}</Label>
					<Select.Root type="single" bind:value={sliKind} disabled={loading}>
						<Select.Trigger class="w-full">{sliKindLabel(sliKind)}</Select.Trigger>
						<Select.Content>
							{#each kindOptions as option (option.value)}
								<Select.Item value={option.value}>{option.label}</Select.Item>
							{/each}
						</Select.Content>
					</Select.Root>
				</div>
				<div class="space-y-2">
					<Label for="slo-target">{m.slos_field_target_percent()}</Label>
					<Input
						id="slo-target"
						type="number"
						step="0.01"
						min="0"
						max="100"
						bind:value={targetPercent}
						disabled={loading}
					/>
				</div>
				<div class="space-y-2">
					<Label>{m.slos_field_window()}</Label>
					<Select.Root type="single" bind:value={windowDays} disabled={loading}>
						<Select.Trigger class="w-full">
							{labelOf(windowOptions, windowDays, m.slos_select_window())}
						</Select.Trigger>
						<Select.Content>
							{#each windowOptions as option (option.value)}
								<Select.Item value={option.value}>{option.label}</Select.Item>
							{/each}
						</Select.Content>
					</Select.Root>
				</div>
			</div>

			<div class="space-y-4 rounded-md border p-4">
				<p class="text-xs text-muted-foreground">{kindHelp[sliKind]}</p>

				{#if sliKind === 'endpoint'}
					<div class="space-y-2">
						<Label for="slo-endpoint">{m.slos_field_endpoint()}</Label>
						<Input
							id="slo-endpoint"
							list="slo-endpoint-options"
							bind:value={endpointName}
							placeholder={m.slos_field_endpoint_placeholder()}
							disabled={loading}
						/>
						<datalist id="slo-endpoint-options">
							{#each endpointOptions as option (option)}
								<option value={option}></option>
							{/each}
						</datalist>
					</div>
					<div class="grid gap-4 sm:grid-cols-2">
						<div class="space-y-2">
							<Label>{m.slos_field_good_when()}</Label>
							<Select.Root type="single" bind:value={endpointGood} disabled={loading}>
								<Select.Trigger class="w-full"
									>{labelOf(goodOptions, endpointGood, m.slos_select_placeholder())}</Select.Trigger
								>
								<Select.Content>
									{#each goodOptions as option (option.value)}
										<Select.Item value={option.value}>{option.label}</Select.Item>
									{/each}
								</Select.Content>
							</Select.Root>
						</div>
						{#if endpointGood === 'latency'}
							<div class="space-y-2">
								<Label for="slo-endpoint-latency">{m.slos_field_threshold_ms()}</Label>
								<Input
									id="slo-endpoint-latency"
									type="number"
									min="1"
									bind:value={endpointLatencyMs}
									disabled={loading}
								/>
							</div>
						{/if}
					</div>
				{:else if sliKind === 'span'}
					<div class="grid gap-4 sm:grid-cols-3">
						<div class="space-y-2">
							<Label>{m.slos_field_service()}</Label>
							<Select.Root type="single" bind:value={spanService} disabled={loading}>
								<Select.Trigger class="w-full">
									<span class="truncate"
										>{labelOf(serviceSelectOptions, spanService, m.slos_any_service())}</span
									>
								</Select.Trigger>
								<Select.Content class="max-h-64 overflow-y-auto">
									{#each serviceSelectOptions as option (option.value)}
										<Select.Item value={option.value}>{option.label}</Select.Item>
									{/each}
								</Select.Content>
							</Select.Root>
						</div>
						<div class="space-y-2">
							<Label for="slo-span-name">{m.slos_field_name_contains()}</Label>
							<Input
								id="slo-span-name"
								bind:value={spanName}
								placeholder="POST /checkout"
								disabled={loading}
							/>
						</div>
						<div class="space-y-2">
							<Label>{m.slos_field_kind()}</Label>
							<Select.Root type="single" bind:value={spanKind} disabled={loading}>
								<Select.Trigger class="w-full"
									>{labelOf(spanKindOptions, spanKind, m.slos_any_kind())}</Select.Trigger
								>
								<Select.Content>
									{#each spanKindOptions as option (option.value)}
										<Select.Item value={option.value}>{option.label}</Select.Item>
									{/each}
								</Select.Content>
							</Select.Root>
						</div>
					</div>
					<div class="space-y-2">
						<Label>{m.slos_field_attribute_filters()}</Label>
						<KeyValueRows
							bind:rows={spanAttrRows}
							keyPlaceholder="http.route"
							valuePlaceholder="/checkout"
							addLabel={m.slos_add_attribute()}
							disabled={loading}
						/>
						<p class="text-xs text-muted-foreground">
							{m.slos_attribute_filters_help()}
						</p>
					</div>
					<div class="grid gap-4 sm:grid-cols-2">
						<div class="space-y-2">
							<Label>{m.slos_field_good_when()}</Label>
							<Select.Root type="single" bind:value={spanGood} disabled={loading}>
								<Select.Trigger class="w-full"
									>{labelOf(spanGoodOptions, spanGood, m.slos_select_placeholder())}</Select.Trigger
								>
								<Select.Content>
									{#each spanGoodOptions as option (option.value)}
										<Select.Item value={option.value}>{option.label}</Select.Item>
									{/each}
								</Select.Content>
							</Select.Root>
						</div>
						{#if spanGood === 'latency'}
							<div class="space-y-2">
								<Label for="slo-span-latency">{m.slos_field_threshold_ms()}</Label>
								<Input
									id="slo-span-latency"
									type="number"
									min="1"
									bind:value={spanLatencyMs}
									disabled={loading}
								/>
							</div>
						{/if}
					</div>
				{:else if sliKind === 'task'}
					<div class="space-y-2">
						<Label for="slo-task">{m.slos_field_task()}</Label>
						<Input
							id="slo-task"
							list="slo-task-options"
							bind:value={taskName}
							placeholder={m.slos_field_task_placeholder()}
							disabled={loading}
						/>
						<datalist id="slo-task-options">
							{#each taskOptions as option (option)}
								<option value={option}></option>
							{/each}
						</datalist>
					</div>
				{:else if sliKind === 'monitor'}
					<div class="space-y-2">
						<Label>{m.slos_field_monitors()}</Label>
						<Select.Root type="multiple" bind:value={checkIds} disabled={loading}>
							<Select.Trigger class="w-full">
								<span class="truncate">{checksLabel}</span>
							</Select.Trigger>
							<Select.Content class="max-h-64 overflow-y-auto">
								{#each checks as check (check.id)}
									<Select.Item value={String(check.id)} label={check.name}>
										{check.name}
										<span class="ml-2 text-xs text-muted-foreground uppercase"
											>{check.checkType}</span
										>
									</Select.Item>
								{/each}
							</Select.Content>
						</Select.Root>
						{#if checks.length === 0}
							<p class="text-xs text-muted-foreground">{m.slos_no_monitors()}</p>
						{/if}
					</div>
				{:else if sliKind === 'metric'}
					<div class="space-y-2">
						<Label for="slo-source">{m.slos_field_source()}</Label>
						<Select.Root type="single" bind:value={metricSource} disabled={loading}>
							<Select.Trigger id="slo-source" class="w-full"
								>{labelOf(sourceOptions, metricSource, m.slos_field_metric())}</Select.Trigger
							>
							<Select.Content>
								{#each sourceOptions as option (option.value)}
									<Select.Item value={option.value}>{option.label}</Select.Item>
								{/each}
							</Select.Content>
						</Select.Root>
					</div>
					{#if metricSource !== 'metric'}
						<div class="space-y-2">
							<Label for="slo-query"
								>{metricSource === 'logql'
									? m.dashboards_widget_logql_aria()
									: metricSource === 'traceql'
										? m.dashboards_widget_traceql_aria()
										: m.dashboards_widget_promql_aria()}</Label
							>
							<textarea
								id="slo-query"
								class="w-full rounded-md border bg-background p-3 font-mono text-sm"
								rows="4"
								spellcheck="false"
								disabled={loading}
								bind:value={metricQuery}
								placeholder={metricSource === 'logql'
									? m.slos_query_logql_example({
											selector: '{service_name="api", detected_level="error"}'
										})
									: metricSource === 'traceql'
										? m.slos_query_traceql_example({
												filter: '{ resource.service.name = "api" && status = error }'
											})
										: m.slos_query_promql_example()}
							></textarea>
							<p class="text-xs text-muted-foreground">
								{metricSource === 'traceql' ? m.slos_query_traceql_help() : m.slos_query_help()}
							</p>
						</div>
					{:else}
						<div class="space-y-2">
							<Label for="slo-metric">{m.slos_field_metric()}</Label>
							<Input
								id="slo-metric"
								list="slo-metric-options"
								bind:value={metricName}
								placeholder={!isFrontendProject
									? 'system.cpu.utilization'
									: isReactNativeProject
										? 'app.request.duration'
										: isAppProject
											? 'app.start.duration'
											: 'browser.web_vital.lcp'}
								disabled={loading}
							/>
							<datalist id="slo-metric-options">
								{#each metrics as metric (metric.name)}
									<option value={metric.name}></option>
								{/each}
							</datalist>
						</div>
						{#if metricTagKeys.length > 0}
							<div class="space-y-2">
								<Label>{m.slos_field_tag_filters()}</Label>
								<TagFilter
									tagKeys={metricTagKeys}
									activeFilters={metricTags}
									onFilterChange={(filters) => (metricTags = filters)}
									onLoadTagValues={loadMetricTagValues}
								/>
							</div>
						{/if}
						{#if !isEditing && splitKeys.length > 0}
							<div class="space-y-2">
								<Label for="slo-split">{m.slos_field_one_slo_per()}</Label>
								<Select.Root type="single" bind:value={splitBy} disabled={loading}>
									<Select.Trigger id="slo-split" class="w-full">
										{splitBy || m.slos_no_split()}
									</Select.Trigger>
									<Select.Content>
										<Select.Item value="">{m.slos_no_split()}</Select.Item>
										{#each splitKeys as key (key)}
											<Select.Item value={key}>{key}</Select.Item>
										{/each}
									</Select.Content>
								</Select.Root>
								{#if splitBy}
									<p class="text-xs text-muted-foreground">
										{m.slos_split_help({ dimension: splitBy })}
									</p>
								{/if}
							</div>
						{/if}
					{/if}
					<div
						class={metricSource === 'metric'
							? 'grid gap-4 sm:grid-cols-3'
							: 'grid gap-4 sm:grid-cols-2'}
					>
						{#if metricSource === 'metric'}
							<div class="space-y-2">
								<Label
									>{metricAggregation === 'distribution'
										? m.slos_field_counts()
										: m.slos_field_aggregate_per_slice()}</Label
								>
								<Select.Root type="single" bind:value={metricAggregation} disabled={loading}>
									<Select.Trigger class="w-full">
										{labelOf(aggregationOptions, metricAggregation, m.slos_agg_avg())}
									</Select.Trigger>
									<Select.Content>
										{#each aggregationOptions as option (option.value)}
											<Select.Item value={option.value}>{option.label}</Select.Item>
										{/each}
									</Select.Content>
								</Select.Root>
							</div>
						{/if}
						<div class="space-y-2">
							<Label>{m.slos_field_good_when_value()}</Label>
							<Select.Root type="single" bind:value={metricOperator} disabled={loading}>
								<Select.Trigger class="w-full"
									>{labelOf(operatorOptions, metricOperator, m.slos_op_lt())}</Select.Trigger
								>
								<Select.Content>
									{#each operatorOptions as option (option.value)}
										<Select.Item value={option.value}>{option.label}</Select.Item>
									{/each}
								</Select.Content>
							</Select.Root>
						</div>
						<div class="space-y-2">
							<Label for="slo-metric-threshold">{m.slos_field_threshold()}</Label>
							<Input
								id="slo-metric-threshold"
								type="number"
								step="any"
								bind:value={metricThreshold}
								placeholder="90"
								disabled={loading}
							/>
						</div>
					</div>
					<div class="grid gap-4 sm:grid-cols-2">
						<div class="space-y-2">
							<Label>{m.slos_field_slice_length()}</Label>
							<Select.Root type="single" bind:value={sliceMinutes} disabled={loading}>
								<Select.Trigger class="w-full"
									>{labelOf(sliceOptions, sliceMinutes, m.slos_slice_5m())}</Select.Trigger
								>
								<Select.Content>
									{#each sliceOptions as option (option.value)}
										<Select.Item value={option.value}>{option.label}</Select.Item>
									{/each}
								</Select.Content>
							</Select.Root>
						</div>
						{#if distribution}
							<p class="pt-7 text-xs text-muted-foreground">
								{#if isReactNativeProject}
									{m.slos_dist_help_rn()}
								{:else if isAppProject}
									{m.slos_dist_help_app()}
								{:else}
									{m.slos_dist_help_web()}
								{/if}
							</p>
						{:else}
							<label class="flex cursor-pointer items-center gap-2 pt-7 text-sm">
								<Checkbox
									checked={missingIsBad}
									onCheckedChange={(checked) => (missingIsBad = checked === true)}
									disabled={loading}
								/>
								{m.slos_missing_is_bad()}
							</label>
						{/if}
					</div>
				{:else if sliKind === 'session'}
					<div class="grid gap-4 sm:grid-cols-2">
						<div class="space-y-2">
							<Label for="slo-app-version">{m.slos_field_app_version()}</Label>
							<Input
								id="slo-app-version"
								bind:value={sessionAppVersion}
								placeholder={m.slos_field_app_version_placeholder()}
								disabled={loading}
							/>
						</div>
						<label class="flex cursor-pointer items-center gap-2 pt-7 text-sm">
							<Checkbox
								checked={includeMessages}
								onCheckedChange={(checked) => (includeMessages = checked === true)}
								disabled={loading}
							/>
							{m.slos_include_messages()}
						</label>
					</div>
				{/if}

				<div class="flex flex-wrap items-center gap-3 border-t pt-3">
					<Button
						type="button"
						variant="outline"
						size="sm"
						onclick={runPreview}
						disabled={loading || previewing}
					>
						<FlaskConical class="mr-2 h-4 w-4" />
						{previewing ? m.slos_preview_computing() : m.slos_preview_last_24h()}
					</Button>
					{#if previewError}
						<span class="text-sm text-red-600 dark:text-red-400">{previewError}</span>
					{:else if preview}
						<span class="font-mono text-sm tabular-nums">
							{#if preview.sli === null}
								{m.slos_preview_no_events()}
							{:else}
								{m.slos_preview_result({
									percent: formatSloPercent(preview.sli, Number(targetPercent) || 99.9)
								})}
								<span class="text-muted-foreground">
									({preview.good.toLocaleString()} / {preview.total.toLocaleString()})
								</span>
							{/if}
						</span>
					{/if}
				</div>
			</div>

			{#if definitionChanged}
				<WarningCallout title={m.slos_recompute_warning_title()}>
					{m.slos_recompute_warning_body()}
				</WarningCallout>
			{/if}

			<label class="flex cursor-pointer items-center gap-2 text-sm">
				<Checkbox
					checked={enabled}
					onCheckedChange={(checked) => (enabled = checked === true)}
					disabled={loading}
				/>
				{m.slos_field_enabled()}
			</label>
		</form>

		<div class="flex justify-end gap-2 border-t px-6 py-4">
			<Button variant="outline" onclick={() => handleOpenChange(false)} disabled={loading}
				>{m.slos_cancel()}</Button
			>
			<Button variant={isEditing ? 'default' : 'success'} onclick={handleSubmit} disabled={loading}>
				{#if isEditing}
					<Check class="mr-2 h-4 w-4" />
					{loading ? m.slos_updating() : m.slos_update_slo()}
				{:else}
					<Plus class="mr-2 h-4 w-4" />
					{loading ? m.slos_creating() : m.slos_new_slo()}
				{/if}
			</Button>
		</div>
	</Sheet.Content>
</Sheet.Root>
