<script lang="ts">
	import * as m from '$lib/paraglide/messages';
	import { Button } from '$lib/components/ui/button';
	import { Input } from '$lib/components/ui/input';
	import { Checkbox } from '$lib/components/ui/checkbox';
	import * as Select from '$lib/components/ui/select';
	import * as Sheet from '$lib/components/ui/sheet';
	import TagFilter from './tag-filter.svelte';
	import { THRESHOLD_COLOR_NAMES, resolveThresholdColor } from './gauge-thresholds';
	import { loadTagValues } from '$lib/utils/dashboard-scope';
	import { projectsState } from '$lib/state/projects.svelte';
	import { Plus, Check, X } from '@lucide/svelte';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import {
		GOOD_RATIO,
		METRIC_ONLY_WIDGETS,
		PERCENTILE_AGGREGATIONS,
		dropsWrittenQuery,
		isDistributionAggregation,
		isQuerySource
	} from '$lib/utils/metric-widgets';
	import type {
		DashboardWidget,
		DashboardWidgetConfig,
		DashboardWidgetSource,
		DiscoveredMetric
	} from '$lib/types/dashboard';

	const CHART_TYPES = ['line_chart', 'area_chart', 'stacked_area'];

	// A saved query source has no metric fields; the editor keeps them so that
	// switching a source back to a metric has something to bind to.
	function editableSources(saved?: DashboardWidgetSource[]): DashboardWidgetSource[] {
		if (!saved) return [{ type: 'metric', name: '', aggregation: 'avg' }];
		return saved.map((s) => ({ ...s, name: s.name ?? '', aggregation: s.aggregation ?? 'avg' }));
	}

	function legendFromConfig(config?: DashboardWidgetConfig): 'auto' | 'on' | 'off' {
		if (config?.showLegend === true) return 'on';
		if (config?.showLegend === false) return 'off';
		return 'auto';
	}

	function thresholdsFromConfig(
		config: DashboardWidgetConfig | undefined,
		savedType: string | undefined
	): Array<{ value: string; color: string }> {
		if (Array.isArray(config?.thresholds) && config.thresholds.length > 0) {
			return config.thresholds.map((t: { value: number; color: string }) => ({
				value: String(t.value),
				color: t.color
			}));
		}
		if (savedType === 'single_value') return [];
		return [{ value: '80', color: 'red' }];
	}

	let {
		open = $bindable(false),
		widget = null,
		availableMetrics = [],
		error = '',
		onSave,
		onCancel
	} = $props<{
		open: boolean;
		widget: (Omit<DashboardWidget, 'id'> & { id?: number | string }) | null;
		availableMetrics: DiscoveredMetric[];
		error?: string;
		onSave: (data: { title: string; widgetType: string; config: DashboardWidgetConfig }) => void;
		onCancel: () => void;
	}>();

	// svelte-ignore state_referenced_locally
	const initialWidget = widget;

	let title = $state(initialWidget?.title ?? '');
	let widgetType = $state(initialWidget?.widgetType ?? 'line_chart');
	let unit = $state(initialWidget?.config?.unit ?? '');
	let unitManuallySet = $state(!!initialWidget?.config?.unit);
	let sources = $state<DashboardWidgetSource[]>(editableSources(initialWidget?.config?.sources));
	let legend = $state<'auto' | 'on' | 'off'>(legendFromConfig(initialWidget?.config));
	let showSparkline = $state(!!initialWidget?.config?.showSparkline);
	let gaugeMin = $state(
		initialWidget?.config?.min != null ? String(initialWidget.config.min) : '0'
	);
	let gaugeMax = $state(
		initialWidget?.config?.max != null ? String(initialWidget.config.max) : '100'
	);
	let baseColor = $state(initialWidget?.config?.baseColor ?? 'green');
	let thresholds = $state<Array<{ value: string; color: string }>>(
		thresholdsFromConfig(initialWidget?.config, initialWidget?.widgetType)
	);
	let validationError = $state('');

	$effect(() => {
		if (open) {
			title = widget?.title ?? '';
			widgetType = widget?.widgetType ?? 'line_chart';
			unit = widget?.config?.unit ?? '';
			unitManuallySet = !!widget?.config?.unit;
			sources = editableSources(widget?.config?.sources);
			legend = legendFromConfig(widget?.config);
			showSparkline = !!widget?.config?.showSparkline;
			gaugeMin = widget?.config?.min != null ? String(widget.config.min) : '0';
			gaugeMax = widget?.config?.max != null ? String(widget.config.max) : '100';
			baseColor = widget?.config?.baseColor ?? 'green';
			thresholds = thresholdsFromConfig(widget?.config, widget?.widgetType);
			validationError = '';
		}
	});

	function addThreshold() {
		const values = thresholds.map((t) => parseFloat(t.value)).filter((v) => Number.isFinite(v));
		const nextValue = values.length > 0 ? Math.max(...values) + 10 : 80;
		const usedColors = new Set(thresholds.map((t) => t.color));
		const nextColor =
			['red', 'yellow', 'orange', 'blue', 'green'].find((c) => !usedColors.has(c)) ?? 'red';
		thresholds = [...thresholds, { value: String(nextValue), color: nextColor }];
	}

	function removeThreshold(index: number) {
		thresholds = thresholds.filter((_, i) => i !== index);
	}

	function handleTypeChange(newType: string) {
		const wasValueType = widgetType === 'gauge' || widgetType === 'single_value';
		const isValueType = newType === 'gauge' || newType === 'single_value';
		widgetType = newType;
		validationError = '';
		if (newType === 'rating_bar') {
			for (const s of sources) {
				s.aggregation = 'count';
				s.groupBy = 'rating';
			}
			return;
		}
		if (isValueType && !wasValueType) {
			for (const s of sources) {
				if (s.aggregation === 'avg' && !isDistribution(s.name)) s.aggregation = 'last';
			}
		} else if (!isValueType && wasValueType) {
			for (const s of sources) {
				if (s.aggregation === 'last') s.aggregation = 'avg';
			}
		}
	}

	function getMetricTagKeys(metricName: string): string[] {
		const m = availableMetrics.find((m: DiscoveredMetric) => m.name === metricName);
		return m?.tagKeys ?? [];
	}

	function isDistribution(metricName: string): boolean {
		return (
			availableMetrics.find((m: DiscoveredMetric) => m.name === metricName)?.metricType ===
			'histogram'
		);
	}

	function getMetricUnit(metricName: string): string {
		const m = availableMetrics.find((m: DiscoveredMetric) => m.name === metricName);
		return m?.unit ?? '';
	}

	function handleMetricChange(index: number, value: string) {
		sources[index].name = value;
		const aggregation = sources[index].aggregation;
		if (isDistribution(value)) {
			// The web vitals convention: a distribution is read at its 75th percentile.
			if (aggregation === 'avg' || aggregation === 'last') sources[index].aggregation = 'p75';
		} else if (isDistributionAggregation(aggregation)) {
			sources[index].aggregation = 'avg';
		}
		if (!unitManuallySet) {
			unit = getMetricUnit(value);
		}
	}

	function setSourceType(index: number, type: DashboardWidgetSource['type']) {
		sources[index].type = type;
		validationError = '';
		if (!unitManuallySet && index === 0) {
			unit = type === 'metric' ? getMetricUnit(sources[index].name ?? '') : '';
		}
	}

	function handleSave() {
		if (dropsWrittenQuery(widgetType, sources)) {
			validationError = m.dashboards_widget_promql_metric_only_error();
			return;
		}
		const validSources = sources
			.filter((s: DashboardWidgetSource) => (isQuerySource(s) ? s.query?.trim() : s.name))
			.map((s: DashboardWidgetSource) => {
				const { label, ...rest } = s;
				const source = isQuerySource(s)
					? ({
							type: s.type,
							query: s.query?.trim(),
							...(s.complement ? { complement: true } : {})
						} as DashboardWidgetSource)
					: { ...rest, query: undefined };
				return label?.trim() ? { ...source, label: label.trim() } : source;
			});
		const first = validSources[0];
		const displayTitle =
			title.trim() ||
			(isQuerySource(first)
				? first?.label ||
					(first?.type === 'logql'
						? m.dashboards_widget_logql_default_title()
						: first?.type === 'traceql'
							? m.dashboards_widget_traceql_default_title()
							: m.dashboards_widget_promql_default_title())
				: first?.name) ||
			'';
		const config: DashboardWidgetConfig = { sources: validSources };
		if (unit) config.unit = unit;
		if (widget?.config?.colSpan != null) config.colSpan = widget.config.colSpan;
		if (widget?.config?.size != null) config.size = widget.config.size;
		if (CHART_TYPES.includes(widgetType) && legend !== 'auto') config.showLegend = legend === 'on';
		if (widgetType === 'single_value' && showSparkline) config.showSparkline = true;
		if (widgetType === 'gauge') {
			const minValue = parseFloat(gaugeMin);
			const maxValue = parseFloat(gaugeMax);
			config.min = Number.isFinite(minValue) ? minValue : 0;
			config.max = Number.isFinite(maxValue) ? maxValue : 100;
		}
		if (widgetType === 'gauge' || widgetType === 'single_value') {
			if (baseColor !== 'green') config.baseColor = baseColor;
			const steps = thresholds
				.map((t) => ({ value: parseFloat(t.value), color: t.color }))
				.filter((t) => Number.isFinite(t.value))
				.sort((a, b) => a.value - b.value);
			if (steps.length > 0) config.thresholds = steps;
		}
		onSave({
			title: displayTitle,
			widgetType,
			config
		});
	}

	function colorLabel(colorName: string): string {
		switch (colorName) {
			case 'green':
				return m.dashboards_color_green();
			case 'yellow':
				return m.dashboards_color_yellow();
			case 'orange':
				return m.dashboards_color_orange();
			case 'red':
				return m.dashboards_color_red();
			case 'blue':
				return m.dashboards_color_blue();
			default:
				return colorName;
		}
	}

	function handleClose() {
		open = false;
		onCancel();
	}
</script>

{#snippet invertCheckbox(i: number)}
	<label class="flex items-center gap-2 text-xs text-muted-foreground">
		<Checkbox
			checked={sources[i].complement === true}
			onCheckedChange={(checked) => {
				sources[i].complement = checked === true ? true : undefined;
			}}
			aria-label={m.dashboards_widget_invert_aria()}
		/>
		{m.dashboards_widget_invert_label()}
	</label>
{/snippet}

<Sheet.Root
	bind:open
	onOpenChange={(v) => {
		if (!v) onCancel();
	}}
>
	<Sheet.Content side="right" class="w-full gap-0 sm:max-w-[520px]">
		<Sheet.Header class="border-b px-6">
			<Sheet.Title
				>{widget?.id
					? m.dashboards_widget_edit_title()
					: m.dashboards_widget_new_title()}</Sheet.Title
			>
		</Sheet.Header>
		<div class="flex-1 space-y-4 overflow-y-auto px-6 py-4">
			<ErrorAlert error={validationError || error} />
			<div>
				<label class="text-sm font-medium" for="widget-title"
					>{m.dashboards_widget_title_label()}</label
				>
				<Input
					id="widget-title"
					bind:value={title}
					placeholder={m.dashboards_widget_title_placeholder()}
				/>
			</div>

			<div>
				<label for="widget-type" class="text-sm font-medium"
					>{m.dashboards_widget_type_label()}</label
				>
				<Select.Root
					type="single"
					value={widgetType}
					onValueChange={(v) => {
						if (v) handleTypeChange(v);
					}}
				>
					<Select.Trigger id="widget-type">
						{(
							{
								line_chart: m.dashboards_widget_type_line_chart(),
								area_chart: m.dashboards_widget_type_area_chart(),
								stacked_area: m.dashboards_widget_type_stacked_area(),
								bar_chart: m.dashboards_widget_type_bar_chart(),
								single_value: m.dashboards_widget_type_single_value(),
								gauge: m.dashboards_widget_type_gauge(),
								table: m.dashboards_widget_type_table(),
								rating_bar: m.dashboards_widget_type_rating_bar(),
								breakdown_table: m.dashboards_widget_type_breakdown_table()
							} as Record<string, string>
						)[widgetType] ?? widgetType}
					</Select.Trigger>
					<Select.Content>
						<Select.Item value="line_chart">{m.dashboards_widget_type_line_chart()}</Select.Item>
						<Select.Item value="area_chart">{m.dashboards_widget_type_area_chart()}</Select.Item>
						<Select.Item value="stacked_area">{m.dashboards_widget_type_stacked_area()}</Select.Item
						>
						<Select.Item value="bar_chart">{m.dashboards_widget_type_bar_chart()}</Select.Item>
						<Select.Item value="single_value">{m.dashboards_widget_type_single_value()}</Select.Item
						>
						<Select.Item value="gauge">{m.dashboards_widget_type_gauge()}</Select.Item>
						<Select.Item value="table">{m.dashboards_widget_type_table()}</Select.Item>
						<Select.Item value="rating_bar">{m.dashboards_widget_type_rating_bar()}</Select.Item>
						<Select.Item value="breakdown_table"
							>{m.dashboards_widget_type_breakdown_table()}</Select.Item
						>
					</Select.Content>
				</Select.Root>
			</div>

			{#if CHART_TYPES.includes(widgetType)}
				<div>
					<label for="widget-legend" class="text-sm font-medium"
						>{m.dashboards_widget_legend_label()}</label
					>
					<Select.Root
						type="single"
						value={legend}
						onValueChange={(v) => {
							if (v) legend = v as 'auto' | 'on' | 'off';
						}}
					>
						<Select.Trigger id="widget-legend">
							{(
								{
									auto: m.dashboards_widget_legend_auto(),
									on: m.dashboards_widget_legend_on(),
									off: m.dashboards_widget_legend_off()
								} as Record<string, string>
							)[legend]}
						</Select.Trigger>
						<Select.Content>
							<Select.Item value="auto">{m.dashboards_widget_legend_auto()}</Select.Item>
							<Select.Item value="on">{m.dashboards_widget_legend_on()}</Select.Item>
							<Select.Item value="off">{m.dashboards_widget_legend_off()}</Select.Item>
						</Select.Content>
					</Select.Root>
				</div>
			{/if}

			{#if widgetType === 'single_value'}
				<div class="flex items-center gap-2">
					<Checkbox
						checked={showSparkline}
						onCheckedChange={(c) => (showSparkline = c === true)}
						aria-label={m.dashboards_widget_show_sparkline()}
					/>
					<button
						type="button"
						class="cursor-pointer text-sm font-medium"
						onclick={() => (showSparkline = !showSparkline)}
					>
						{m.dashboards_widget_show_sparkline()}
					</button>
				</div>
			{/if}

			{#if widgetType === 'gauge'}
				<div class="grid grid-cols-2 gap-2">
					<div>
						<label class="text-sm font-medium" for="gauge-min">{m.dashboards_stat_min()}</label>
						<Input id="gauge-min" type="number" bind:value={gaugeMin} />
					</div>
					<div>
						<label class="text-sm font-medium" for="gauge-max">{m.dashboards_stat_max()}</label>
						<Input id="gauge-max" type="number" bind:value={gaugeMax} />
					</div>
				</div>
			{/if}

			{#if widgetType === 'gauge' || widgetType === 'single_value'}
				<div>
					<span class="text-sm font-medium">{m.dashboards_widget_thresholds_label()}</span>
					<p class="mb-2 text-xs text-muted-foreground">
						{m.dashboards_widget_thresholds_hint()}
					</p>
					<div class="space-y-2">
						{#each thresholds as threshold, i (i)}
							<div class="flex items-center gap-2">
								<Input type="number" bind:value={thresholds[i].value} class="h-8 w-28 text-xs" />
								<div class="flex items-center gap-1.5">
									{#each THRESHOLD_COLOR_NAMES as colorName, __index (__index)}
										<button
											type="button"
											class="h-5 w-5 cursor-pointer rounded-full transition-transform {threshold.color ===
											colorName
												? 'ring-2 ring-ring ring-offset-2 ring-offset-background'
												: 'opacity-50 hover:opacity-100'}"
											style="background-color: {resolveThresholdColor(colorName)};"
											aria-label={colorLabel(colorName)}
											title={colorLabel(colorName)}
											onclick={() => (thresholds[i].color = colorName)}
										></button>
									{/each}
								</div>
								<Button
									variant="ghost"
									size="icon"
									class="h-8 w-8"
									aria-label={m.dashboards_widget_remove_threshold()}
									onclick={() => removeThreshold(i)}
								>
									<X class="h-4 w-4" />
								</Button>
							</div>
						{/each}
						<div class="flex items-center gap-2">
							<span class="w-28 px-3 text-xs text-muted-foreground"
								>{m.dashboards_widget_threshold_base()}</span
							>
							<div class="flex items-center gap-1.5">
								{#each THRESHOLD_COLOR_NAMES as colorName, __index (__index)}
									<button
										type="button"
										class="h-5 w-5 cursor-pointer rounded-full transition-transform {baseColor ===
										colorName
											? 'ring-2 ring-ring ring-offset-2 ring-offset-background'
											: 'opacity-50 hover:opacity-100'}"
										style="background-color: {resolveThresholdColor(colorName)};"
										aria-label={colorLabel(colorName)}
										title={colorLabel(colorName)}
										onclick={() => (baseColor = colorName)}
									></button>
								{/each}
							</div>
						</div>
					</div>
					<Button variant="outline" size="sm" class="mt-2" onclick={addThreshold}>
						<Plus class="mr-1 h-3.5 w-3.5" />
						{m.dashboards_widget_add_threshold()}
					</Button>
				</div>
			{/if}

			<div>
				<label class="text-sm font-medium" for="widget-unit"
					>{m.dashboards_widget_unit_label()}</label
				>
				<Input
					id="widget-unit"
					bind:value={unit}
					placeholder={m.dashboards_widget_unit_placeholder()}
					oninput={() => {
						unitManuallySet = unit.length > 0;
					}}
				/>
				<p class="mt-1 text-xs text-muted-foreground">%, ms, s, MB, GB, bytes, count, ns</p>
			</div>

			{#each sources as source, i (i)}
				<div class="space-y-2 rounded-md border p-3">
					{#if !METRIC_ONLY_WIDGETS.includes(widgetType) || isQuerySource(source)}
						<div
							class="inline-flex rounded-md border p-0.5 text-xs"
							role="radiogroup"
							aria-label={m.dashboards_widget_source_type_aria()}
						>
							{#each [{ value: 'metric', label: m.dashboards_widget_source_metric() }, { value: 'promql', label: m.dashboards_source_promql() }, { value: 'logql', label: m.dashboards_source_logql() }, { value: 'traceql', label: m.dashboards_source_traceql() }] as option (option.value)}
								<button
									type="button"
									role="radio"
									aria-checked={(source.type ?? 'metric') === option.value}
									class="cursor-pointer rounded px-2.5 py-1 {(source.type ?? 'metric') ===
									option.value
										? 'bg-muted font-medium text-foreground'
										: 'text-muted-foreground hover:text-foreground'}"
									onclick={() => setSourceType(i, option.value as DashboardWidgetSource['type'])}
								>
									{option.label}
								</button>
							{/each}
						</div>
					{/if}

					{#if isQuerySource(source)}
						{@const logql = source.type === 'logql'}
						{@const traceql = source.type === 'traceql'}
						<textarea
							bind:value={sources[i].query}
							rows="3"
							spellcheck="false"
							aria-label={logql
								? m.dashboards_widget_logql_aria()
								: traceql
									? m.dashboards_widget_traceql_aria()
									: m.dashboards_widget_promql_aria()}
							placeholder={logql
								? 'sum by (detected_level) (count_over_time({service_name="api"} |= "timeout" [$__auto]))'
								: traceql
									? m.dashboards_widget_traceql_example({
											filter: '{ resource.service.name = "api" && kind = server }'
										})
									: 'histogram_quantile(0.95, sum by (http_route) (rate(http_server_request_duration[$__rate_interval])))'}
							class="w-full rounded-md border border-input bg-transparent px-3 py-2 font-mono text-xs shadow-xs outline-none focus-visible:border-ring focus-visible:ring-[3px] focus-visible:ring-ring/50"
						></textarea>
						<p class="text-xs text-muted-foreground">
							{#if logql}
								{m.dashboards_widget_logql_hint({
									service: 'service_name',
									escaped: 'k8s_namespace_name',
									level: 'detected_level',
									variables: '$__auto, $__interval, $__range'
								})}
							{:else if traceql}
								{m.dashboards_widget_traceql_hint({
									functions: 'rate(), count_over_time(), quantile_over_time(duration, .95)',
									scoped: 'span.http.route, resource.service.name'
								})}
							{:else}
								{m.dashboards_widget_promql_hint({
									stored: '{"host.name"="a"}',
									escaped: 'host_name',
									variables: '$__rate_interval, $__interval, $__range'
								})}
							{/if}
						</p>
						<Input
							bind:value={sources[i].label}
							placeholder={m.dashboards_widget_promql_label_placeholder()}
							class="h-8 text-xs"
						/>

						{@render invertCheckbox(i)}
					{:else}
						<div class="flex items-center gap-2">
							<Select.Root
								type="single"
								value={source.name}
								onValueChange={(v) => {
									if (v) handleMetricChange(i, v);
								}}
							>
								<Select.Trigger class="flex-1"
									>{source.name || m.dashboards_widget_select_metric()}</Select.Trigger
								>
								<Select.Content>
									{#each availableMetrics as metric, __index (__index)}
										<Select.Item value={metric.name}>{metric.name}</Select.Item>
									{/each}
								</Select.Content>
							</Select.Root>

							<Select.Root
								type="single"
								value={source.aggregation}
								onValueChange={(v) => {
									if (v) sources[i].aggregation = v;
								}}
							>
								<Select.Trigger class="w-28"
									>{source.aggregation === GOOD_RATIO
										? m.dashboards_widget_agg_good_ratio()
										: source.aggregation}</Select.Trigger
								>
								<Select.Content>
									{#if !isDistribution(source.name)}
										<Select.Item value="last">last</Select.Item>
									{/if}
									<Select.Item value="avg">avg</Select.Item>
									<Select.Item value="min">min</Select.Item>
									<Select.Item value="max">max</Select.Item>
									<Select.Item value="sum">sum</Select.Item>
									<Select.Item value="count">count</Select.Item>
									<Select.Item value="rate">rate</Select.Item>
									{#if isDistribution(source.name)}
										{#each PERCENTILE_AGGREGATIONS as percentile (percentile)}
											<Select.Item value={percentile}>{percentile}</Select.Item>
										{/each}
										<Select.Item value={GOOD_RATIO}
											>{m.dashboards_widget_agg_good_ratio()}</Select.Item
										>
									{/if}
								</Select.Content>
							</Select.Root>
						</div>

						{#if source.aggregation === GOOD_RATIO}
							<Input
								type="number"
								value={source.threshold ?? ''}
								oninput={(e) => {
									const value = parseFloat(e.currentTarget.value);
									sources[i].threshold = Number.isFinite(value) ? value : undefined;
								}}
								placeholder={m.dashboards_widget_good_threshold_placeholder()}
								class="h-8 text-xs"
							/>
						{/if}

						<Input
							bind:value={sources[i].label}
							placeholder={m.dashboards_widget_label_placeholder()}
							class="h-8 text-xs"
						/>

						{@render invertCheckbox(i)}

						{#if source.name && getMetricTagKeys(source.name).length > 0}
							<div class="space-y-1">
								<span class="text-xs text-muted-foreground"
									>{m.dashboards_widget_tag_filters()}</span
								>
								<TagFilter
									tagKeys={getMetricTagKeys(source.name)}
									activeFilters={source.tagFilters ?? {}}
									onFilterChange={(filters) => {
										sources[i].tagFilters = Object.keys(filters).length > 0 ? filters : undefined;
									}}
									onLoadTagValues={(key) =>
										loadTagValues(projectsState.currentProjectId ?? undefined, source.name, key)}
								/>
							</div>

							<div>
								<span class="text-xs text-muted-foreground">{m.dashboards_widget_group_by()}</span>
								<Select.Root
									type="single"
									value={source.groupBy ?? ''}
									onValueChange={(v) => {
										sources[i].groupBy = v || undefined;
									}}
								>
									<Select.Trigger class="h-7 w-[160px] text-xs"
										>{source.groupBy || m.dashboards_widget_none()}</Select.Trigger
									>
									<Select.Content>
										<Select.Item value="">{m.dashboards_widget_none()}</Select.Item>
										{#each getMetricTagKeys(source.name) as key, __index (__index)}
											<Select.Item value={key}>{key}</Select.Item>
										{/each}
									</Select.Content>
								</Select.Root>
							</div>
						{/if}
					{/if}
				</div>
			{/each}
		</div>
		<Sheet.Footer class="flex-row justify-end border-t px-6">
			<Button variant="outline" onclick={handleClose}>{m.dashboards_cancel()}</Button>
			<Button variant={widget?.id ? 'default' : 'success'} onclick={handleSave}>
				{#if widget?.id}<Check class="mr-2 h-4 w-4" />
					{m.dashboards_widget_update_button()}{:else}<Plus class="mr-2 h-4 w-4" />
					{m.dashboards_widget_new_title()}{/if}
			</Button>
		</Sheet.Footer>
	</Sheet.Content>
</Sheet.Root>
