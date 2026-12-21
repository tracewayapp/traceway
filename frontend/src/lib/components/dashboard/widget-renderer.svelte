<script lang="ts">
	import * as m from '$lib/paraglide/messages';
	import type { LoadEmbedWidget } from '$lib/utils/dashboard-embed';
	import D3LineChart from './d3-line-chart.svelte';
	import D3HorizontalBarChart from './d3-horizontal-bar-chart.svelte';
	import D3StackedAreaChart from './d3-stacked-area-chart.svelte';
	import { CHART_COLORS } from '$lib/utils/chart-colors';
	import D3Gauge from './d3-gauge.svelte';
	import WidgetTable from './widget-table.svelte';
	import RatingBar from './rating-bar.svelte';
	import BreakdownTable from './breakdown-table.svelte';
	import ExemplarList from './exemplar-list.svelte';
	import {
		breakdownRows,
		isDistributionAggregation,
		needsWholeRange,
		isAdditiveAggregation,
		isQuerySource,
		querySeriesLabel,
		ratingShares,
		type BreakdownRow,
		type RatingShare
	} from '$lib/utils/metric-widgets';
	import Sparkline from './sparkline.svelte';
	import { activeThresholdColor } from './gauge-thresholds';
	import { SvelteMap, SvelteSet } from 'svelte/reactivity';
	import { api } from '$lib/api';
	import { projectsState } from '$lib/state/projects.svelte';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import { widgetLoads } from './widget-loads.svelte';
	import type {
		DashboardWidgetConfig,
		DashboardWidgetSource,
		MetricTrendPoint,
		MetricQueryResponse
	} from '$lib/types/dashboard';
	import { formatMetricLabel, formatMetricValue } from '$lib/utils/metric-format';

	const pageProjectId = projectsState.currentProjectId;

	let {
		widget,
		fromDateUTC,
		toDateUTC,
		timeDomain = null,
		onRangeSelect,
		sharedHoverTime = null,
		isSourceChart = false,
		onHoverTimeChange,
		loadEmbedWidget,
		scopeTagFilters = {}
	} = $props<{
		widget: {
			id: number | string;
			title: string;
			widgetType: string;
			config: DashboardWidgetConfig;
		};
		fromDateUTC: string;
		toDateUTC: string;
		timeDomain: [Date, Date] | null;
		onRangeSelect?: (from: Date, to: Date) => void;
		sharedHoverTime?: Date | null;
		isSourceChart?: boolean;
		onHoverTimeChange?: (time: Date | null) => void;
		loadEmbedWidget?: LoadEmbedWidget;
		scopeTagFilters?: Record<string, string>;
	}>();

	let series = $state<Array<{ key: string; data: MetricTrendPoint[]; color: string }>>([]);
	let loading = $state(true);
	let singleValue = $state<number | null>(null);
	let resolvedUnit = $state('');
	let truncated = $state(false);
	let rangeError = $state('');
	let ratings = $state<RatingShare[]>([]);
	let breakdown = $state<BreakdownRow[]>([]);
	let loadSequence = 0;

	// A distribution keeps a few sessions for its worst values, so a bad percentile leads somewhere.
	const exemplarSource = $derived(
		(widget.config.sources ?? []).find(
			(s: DashboardWidgetSource) =>
				isDistributionAggregation(s.aggregation) ||
				['rating_bar', 'breakdown_table'].includes(widget.widgetType)
		)
	);

	const colors = CHART_COLORS;

	const effectiveUnit = $derived(widget.config.unit ?? resolvedUnit);
	const scopeFilterKey = $derived(JSON.stringify(scopeTagFilters));

	// Fallbacks for the first render; once mounted the chart fills the measured card space
	const chartHeights: Record<string, number> = { sm: 200, md: 300, lg: 420 };
	let chartAreaHeight = $state(0);
	const chartHeight = $derived(
		chartAreaHeight > 0 ? chartAreaHeight : (chartHeights[widget.config.size ?? 'sm'] ?? 200)
	);

	function reduceSeries(points: MetricTrendPoint[], aggregation: string): number | null {
		if (points.length === 0) return null;
		const values = points.map((p) => p.value);
		switch (aggregation) {
			case 'max':
				return Math.max(...values);
			case 'min':
				return Math.min(...values);
			case 'sum':
			case 'count':
				return values.reduce((a, b) => a + b, 0);
			case 'avg':
				return values.reduce((a, b) => a + b, 0) / values.length;
			default:
				return values[values.length - 1];
		}
	}

	let hiddenSeries = new SvelteSet<string>();
	const visibleSeries = $derived(series.filter((s) => !hiddenSeries.has(s.key)));

	function complementValue(value: number, unit: string): number {
		return unit === '%' ? 100 - value : 1 - value;
	}

	function toggleSeries(key: string) {
		if (hiddenSeries.has(key)) {
			hiddenSeries.delete(key);
		} else {
			hiddenSeries.add(key);
		}
	}

	const singleValueColor = $derived(
		widget.widgetType === 'single_value' &&
			singleValue !== null &&
			(widget.config.thresholds?.length || widget.config.baseColor)
			? activeThresholdColor(singleValue, widget.config.baseColor, widget.config.thresholds)
			: null
	);

	const legendVisible = $derived(
		['line_chart', 'area_chart', 'stacked_area'].includes(widget.widgetType) &&
			series.length > 0 &&
			(widget.config.showLegend === true ||
				(widget.config.showLegend !== false && series.length > 1))
	);

	const loads = widgetLoads();

	async function loadData() {
		const sequence = ++loadSequence;
		const sources = widget.config.sources;
		if (!sources || sources.length === 0) {
			if (sequence === loadSequence) loading = false;
			return;
		}

		loading = true;
		loads?.start();
		try {
			const newSeries: Array<{ key: string; data: MetricTrendPoint[]; color: string }> = [];
			let colorIdx = 0;

			const queries = sources.map((s: DashboardWidgetSource) =>
				isQuerySource(s)
					? {
							type: s.type,
							query: s.query ?? '',
							...(s.type === 'traceql' && s.instant ? { instant: true } : {}),
							tagFilters: { ...scopeTagFilters }
						}
					: {
							name: s.name,
							aggregation: s.aggregation || 'avg',
							tagFilters: { ...(s.tagFilters ?? {}), ...scopeTagFilters },
							groupBy: s.groupBy,
							threshold: s.threshold
						}
			);
			const wholeRange = needsWholeRange(widget.widgetType, sources);
			// A breakdown ranks by how many observations a group has, which is a second query.
			const additive = isAdditiveAggregation(sources[0]?.aggregation || 'avg');
			if (widget.widgetType === 'breakdown_table') {
				queries.splice(1, queries.length - 1);
				if (!additive) queries.push({ ...queries[0], aggregation: 'count' });
			}

			const response: MetricQueryResponse = loadEmbedWidget
				? await loadEmbedWidget(widget.id)
				: await api.post(
						'/metrics/query',
						{ queries, from: fromDateUTC, to: toDateUTC, ...(wholeRange ? { wholeRange } : {}) },
						{ projectId: pageProjectId ?? undefined }
					);
			if (sequence !== loadSequence) return;
			truncated = response.results.some((r) => r.truncatedGroups);
			rangeError = '';

			if (widget.widgetType === 'rating_bar') {
				ratings = ratingShares(response.results[0]?.series ?? {});
				resolvedUnit = '';
				return;
			}
			if (widget.widgetType === 'breakdown_table') {
				breakdown = breakdownRows(
					response.results[0]?.series ?? {},
					response.results[1]?.series ?? {},
					widget.config.limit ?? 10,
					additive
				);
				resolvedUnit = response.results[0]?.unit ?? '';
				return;
			}

			const units = new SvelteSet<string>();
			const usedKeys = new SvelteSet<string>();
			for (const [idx, result] of response.results.entries()) {
				if (result.unit) units.add(result.unit);
				const written = isQuerySource(sources[idx]);
				const customLabel = sources[idx]?.label?.trim();
				const baseName = customLabel || result.name;
				const complement = sources[idx]?.complement === true;
				const multiple = Object.keys(result.series).length > 1;
				for (const [key, points] of Object.entries(result.series)) {
					// A query series is named by its labels, as Grafana's legend does.
					const seriesLabel = written ? querySeriesLabel(key) : key;
					let label = multiple ? `${baseName} (${seriesLabel})` : baseName;
					if (written && !customLabel) label = seriesLabel || result.name;
					else if (written && multiple && !seriesLabel) label = baseName;
					let uniqueKey = label;
					for (let n = 2; usedKeys.has(uniqueKey); n++) {
						uniqueKey = `${label} (${n})`;
					}
					usedKeys.add(uniqueKey);
					newSeries.push({
						key: uniqueKey,
						data: points.map((p) => ({
							timestamp: new Date(p.timestamp),
							value: complement ? complementValue(p.value, result.unit) : p.value
						})),
						color: colors[colorIdx % colors.length]
					});
					colorIdx++;
				}
			}

			resolvedUnit = units.size === 1 ? [...units][0] : '';
			series = newSeries;

			if (widget.widgetType === 'single_value' || widget.widgetType === 'gauge') {
				const first = widget.config.sources?.[0];
				const aggregation = isQuerySource(first) ? 'last' : first?.aggregation || 'avg';
				singleValue = newSeries.length > 0 ? reduceSeries(newSeries[0].data, aggregation) : null;
			}
		} catch (e) {
			if (sequence !== loadSequence) return;
			// Retain the last successful snapshot during transient query failures.
			rangeError = loadEmbedWidget
				? m.dashboards_widget_load_error()
				: (e as { status?: number }).status === 422
					? (e as Error).message
					: '';
		} finally {
			loads?.end();
			if (sequence === loadSequence) loading = false;
		}
	}

	$effect(() => {
		void scopeFilterKey;
		if (fromDateUTC && toDateUTC) {
			loadData();
		}
	});

	const barData = $derived(
		series.map((s) => ({
			endpoint: s.key,
			value: s.data.length > 0 ? s.data[s.data.length - 1].value : 0
		}))
	);

	const stackedPoints = $derived(
		visibleSeries.flatMap((s) =>
			s.data.map((p) => ({ timestamp: p.timestamp, endpoint: s.key, value: p.value }))
		)
	);

	// Widen the y-axis gutter to fit the largest tick label (e.g. "139.7 GB"),
	// which the charts' fixed default would clip
	const axisMaxValue = $derived.by(() => {
		if (widget.widgetType === 'stacked_area') {
			const sums = new SvelteMap<number, number>();
			for (const s of visibleSeries) {
				for (const p of s.data) {
					const t = p.timestamp.getTime();
					sums.set(t, (sums.get(t) ?? 0) + p.value);
				}
			}
			return sums.size > 0 ? Math.max(...sums.values()) * 1.1 : 0;
		}
		let maxVal = 0;
		for (const s of visibleSeries) {
			for (const p of s.data) {
				if (p.value > maxVal) maxVal = p.value;
			}
		}
		return maxVal * 1.1;
	});

	const chartPadding = $derived.by(() => {
		// Ticks show the scaled number; the unit renders once above the axis
		const { text, unit: axisUnit } = formatMetricValue(axisMaxValue || 0, effectiveUnit);
		const chars = Math.max(text.length, axisUnit.length);
		return { top: 10, right: 4, bottom: 20, left: Math.max(45, Math.round(chars * 6.5) + 16) };
	});
</script>

<div class="flex h-full min-h-[200px] w-full flex-col">
	<div class="min-h-0 w-full flex-1" bind:clientHeight={chartAreaHeight}>
		{#if loading}
			<div class="flex h-full items-center justify-center">
				<LoadingCircle size="md" />
			</div>
		{:else if widget.widgetType === 'single_value'}
			<div class="flex h-full flex-col items-center justify-center gap-2">
				<span
					class="text-3xl font-bold"
					style={singleValueColor ? `color: ${singleValueColor};` : ''}
				>
					{singleValue !== null ? formatMetricLabel(singleValue, effectiveUnit) : '-'}
				</span>
				{#if widget.config.showSparkline && series[0]?.data && series[0].data.length > 1}
					<div class="w-full px-6">
						<Sparkline data={series[0].data} color={singleValueColor ?? series[0].color} />
					</div>
				{/if}
			</div>
		{:else if widget.widgetType === 'gauge'}
			{#if singleValue !== null}
				<D3Gauge
					value={singleValue}
					min={widget.config.min ?? 0}
					max={widget.config.max ?? 100}
					baseColor={widget.config.baseColor}
					thresholds={widget.config.thresholds}
					formatValue={(v) => formatMetricLabel(v, effectiveUnit)}
				/>
			{:else}
				<div class="flex h-full items-center justify-center text-sm text-muted-foreground">
					{m.dashboards_no_data()}
				</div>
			{/if}
		{:else if widget.widgetType === 'bar_chart'}
			{#if barData.length > 0}
				<D3HorizontalBarChart
					data={barData}
					height={chartHeight}
					unit={effectiveUnit}
					formatValue={(v) => formatMetricLabel(v, effectiveUnit)}
				/>
			{:else}
				<div class="flex h-full items-center justify-center text-sm text-muted-foreground">
					{m.dashboards_no_data()}
				</div>
			{/if}
		{:else if widget.widgetType === 'rating_bar'}
			<RatingBar shares={ratings} />
		{:else if widget.widgetType === 'breakdown_table'}
			<BreakdownTable
				rows={breakdown}
				unit={effectiveUnit}
				dimension={widget.config.sources?.[0]?.groupBy ?? m.dashboards_group_fallback()}
				aggregation={widget.config.sources?.[0]?.label ||
					widget.config.sources?.[0]?.aggregation ||
					'avg'}
				additive={isAdditiveAggregation(widget.config.sources?.[0]?.aggregation)}
			/>
		{:else if widget.widgetType === 'table'}
			{#if series.length > 0}
				<WidgetTable {series} unit={effectiveUnit} />
			{:else}
				<div class="flex h-full items-center justify-center text-sm text-muted-foreground">
					{m.dashboards_no_data()}
				</div>
			{/if}
		{:else if widget.widgetType === 'area_chart'}
			{#if series.length > 0}
				<D3LineChart
					series={visibleSeries}
					xDomain={timeDomain ?? undefined}
					height={chartHeight}
					padding={chartPadding}
					{onRangeSelect}
					data={visibleSeries[0]?.data ?? []}
					areaFill={true}
					unit={effectiveUnit}
					formatValue={(v) => formatMetricLabel(v, effectiveUnit)}
					{sharedHoverTime}
					{isSourceChart}
					{onHoverTimeChange}
				/>
			{:else}
				<div class="flex h-full items-center justify-center text-sm text-muted-foreground">
					{m.dashboards_no_data()}
				</div>
			{/if}
		{:else if widget.widgetType === 'stacked_area'}
			{#if series.length > 0}
				<D3StackedAreaChart
					endpoints={visibleSeries.map((s) => s.key)}
					series={stackedPoints}
					height={chartHeight}
					padding={chartPadding}
					unit={effectiveUnit}
					formatValue={(v) => formatMetricLabel(v, effectiveUnit)}
					{onRangeSelect}
					colors={visibleSeries.map((s) => s.color)}
					showBuiltinLegend={false}
				/>
			{:else}
				<div class="flex h-full items-center justify-center text-sm text-muted-foreground">
					{m.dashboards_no_data()}
				</div>
			{/if}
		{:else if series.length > 0}
			<D3LineChart
				series={visibleSeries}
				xDomain={timeDomain ?? undefined}
				height={chartHeight}
				padding={chartPadding}
				{onRangeSelect}
				data={visibleSeries[0]?.data ?? []}
				unit={effectiveUnit}
				formatValue={(v) => formatMetricLabel(v, effectiveUnit)}
				{sharedHoverTime}
				{isSourceChart}
				{onHoverTimeChange}
			/>
		{:else}
			<div class="flex h-full items-center justify-center text-sm text-muted-foreground">
				{m.dashboards_no_data()}
			</div>
		{/if}
	</div>

	{#if legendVisible && !loading}
		<div class="flex flex-wrap gap-x-3 gap-y-1 px-2 pt-1">
			{#each series as s (s.key)}
				<button
					type="button"
					class="flex items-center gap-1.5 text-xs transition-opacity {hiddenSeries.has(s.key)
						? 'opacity-40'
						: ''}"
					onclick={() => toggleSeries(s.key)}
					title={s.key}
				>
					<span class="h-2 w-2 flex-shrink-0 rounded-full" style="background-color: {s.color};"
					></span>
					<span
						class="max-w-[180px] truncate text-muted-foreground {hiddenSeries.has(s.key)
							? 'line-through'
							: ''}">{s.key}</span
					>
				</button>
			{/each}
		</div>
	{/if}

	{#if !loadEmbedWidget && exemplarSource && !loading}
		<div class="flex justify-end px-1 pt-1">
			<ExemplarList
				metric={exemplarSource.name}
				unit={effectiveUnit}
				{fromDateUTC}
				{toDateUTC}
				tagFilters={{ ...(exemplarSource.tagFilters ?? {}), ...scopeTagFilters }}
			/>
		</div>
	{/if}

	{#if truncated && !loading}
		<div class="px-2 pt-1 text-xs text-muted-foreground">{m.dashboards_truncated_groups()}</div>
	{/if}
	{#if rangeError && !loading}
		<div class="px-2 pt-1 text-xs text-destructive">{rangeError}</div>
	{/if}
</div>
