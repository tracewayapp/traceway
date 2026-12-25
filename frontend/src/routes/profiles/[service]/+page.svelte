<script lang="ts">
	import { getErrorMessage, getErrorStatus } from '$lib/utils/errors';
	import * as m from '$lib/paraglide/messages';
	import { onMount, onDestroy } from 'svelte';
	import { api } from '$lib/api';
	import { authState } from '$lib/state/auth.svelte';
	import { toast } from 'svelte-sonner';
	import { Button } from '$lib/components/ui/button';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import { TimeRangePicker } from '$lib/components/ui/time-range-picker';
	import { ErrorDisplay } from '$lib/components/ui/error-display';
	import * as Select from '$lib/components/ui/select';
	import { GitCompareArrows, Download, Layers, Gauge, X } from '@lucide/svelte';
	import { resolve } from '$app/paths';
	import { createSmartBackHandler } from '$lib/utils/back-navigation';
	import { projectsState } from '$lib/state/projects.svelte';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import PageTabs from '$lib/components/traceway/page-tabs.svelte';
	import StatRow from '$lib/components/traceway/stat-row.svelte';
	import StatTile from '$lib/components/traceway/stat-tile.svelte';
	import ChartCard from '$lib/components/traceway/chart-card.svelte';
	import ExperimentalBanner from '$lib/components/profiles/experimental-banner.svelte';
	import FlameGraph from '$lib/components/profiles/flame-graph.svelte';
	import ProfileSeriesChart, {
		type SeriesPoint,
		type SeriesGroup
	} from '$lib/components/profiles/profile-series-chart.svelte';
	import TopFunctionsTable, {
		type FunctionStat
	} from '$lib/components/profiles/top-functions-table.svelte';
	import {
		FilterBar,
		attributeConfig,
		describeTimeRange,
		type AttributeRules,
		type FilterApply
	} from '$lib/components/traceway/filter-bar';
	import {
		operatorFlags,
		operatorOption,
		type AttributeFilter
	} from '$lib/utils/attribute-filters';
	import { mergeFlameTrees } from '$lib/utils/flame-diff';
	import { collapseRecursion, buildSandwich } from '$lib/utils/flame-ops';
	import { CalendarDate } from '@internationalized/date';
	import {
		defaultProfileType,
		formatValue,
		formatRate,
		isTimeUnit,
		humanizeType,
		type ProfileTypeInfo
	} from '$lib/utils/profile-format';
	import {
		presetMinutes,
		getTimeRangeFromPreset,
		dateToCalendarDate,
		dateToTimeString,
		updateUrl
	} from '$lib/utils/url-params';
	import { getTimezone } from '$lib/state/timezone.svelte';
	import { toUTCISO, calendarDateTimeToLuxon, parseISO } from '$lib/utils/formatters';
	import type { FlameGraphNode } from 'd3-flame-graph';

	const timezone = $derived(getTimezone());
	const initialTimezone = getTimezone();

	let { data } = $props();

	let flameData = $state<FlameGraphNode | null>(null);
	let series = $state<SeriesPoint[]>([]);
	let breakdown = $state<SeriesGroup[]>([]);
	let totalValue = $state(0);
	let availableLabels = $state<Record<string, string[]>>({});
	let selectedLabels = $state<Record<string, string>>({});
	let topFunctions = $state<FunctionStat[]>([]);
	let dimensions = $state<{ appVersions: string[]; serverNames: string[] }>({
		appVersions: [],
		serverNames: []
	});
	let loading = $state(true);
	let error = $state('');
	let notFound = $state(false);

	let flameSearch = $state('');
	let selectedFrame = $state<string | null>(null);
	let collapseRecursionOn = $state(false);
	let normalize = $state(false);
	let groupBy = $state('');

	let compareMode = $state(false);
	let diffView = $state<'differential' | 'sidebyside'>('differential');
	let baseFlameData = $state<FlameGraphNode | null>(null);
	let baseTopFunctions = $state<FunctionStat[]>([]);
	let diffData = $state<FlameGraphNode | null>(null);
	let baseAppVersion = $state('');
	let baseServerName = $state('');
	let downloading = $state(false);

	let availableTypes = $state<ProfileTypeInfo[]>([]);
	// svelte-ignore state_referenced_locally
	let activeType = $state(data.type ?? '');

	function getInitialRange(): { preset: string | null; from: Date; to: Date } {
		if (data.preset && presetMinutes[data.preset]) {
			const range = getTimeRangeFromPreset(data.preset, timezone);
			return { preset: data.preset, from: range.from, to: range.to };
		}
		if (data.from && data.to) {
			const fromDt = parseISO(data.from, timezone);
			const toDt = parseISO(data.to, timezone);
			if (fromDt.isValid && toDt.isValid) {
				return { preset: null, from: fromDt.toJSDate(), to: toDt.toJSDate() };
			}
		}
		const range = getTimeRangeFromPreset('24h', timezone);
		return { preset: '24h', from: range.from, to: range.to };
	}

	const initialRange = getInitialRange();

	let selectedPreset = $state<string | null>(initialRange.preset);
	let fromDate = $state<CalendarDate>(dateToCalendarDate(initialRange.from, initialTimezone));
	let toDate = $state<CalendarDate>(dateToCalendarDate(initialRange.to, initialTimezone));
	let fromTime = $state(dateToTimeString(initialRange.from, initialTimezone));
	let toTime = $state(dateToTimeString(initialRange.to, initialTimezone));

	const baseInitial = getTimeRangeFromPreset('7d', initialTimezone);
	let baseSelectedPreset = $state<string | null>('7d');
	let baseFromDate = $state<CalendarDate>(dateToCalendarDate(baseInitial.from, initialTimezone));
	let baseToDate = $state<CalendarDate>(dateToCalendarDate(baseInitial.to, initialTimezone));
	let baseFromTime = $state(dateToTimeString(baseInitial.from, initialTimezone));
	let baseToTime = $state(dateToTimeString(baseInitial.to, initialTimezone));

	const activeMeta = $derived<ProfileTypeInfo | undefined>(
		availableTypes.find((t) => t.type === activeType)
	);
	const activeUnit = $derived(activeMeta?.unit ?? '');
	const activeIsGauge = $derived(activeMeta?.isGauge ?? false);
	const seriesPeak = $derived(series.reduce((max, p) => Math.max(max, p.value), 0));
	const rateActive = $derived(normalize && !activeIsGauge);
	const rateUnitIsTime = $derived(isTimeUnit(activeUnit));
	const rateToggleLabel = $derived(
		rateUnitIsTime ? m.profiles_rate_cores() : m.profiles_rate_per_second()
	);

	const mainFlame = $derived(
		collapseRecursionOn && flameData ? collapseRecursion(flameData) : flameData
	);
	const sandwich = $derived.by(() =>
		selectedFrame ? buildSandwich(flameData, selectedFrame) : null
	);

	const groupByOptions = $derived([
		{ value: '', label: m.profiles_group_none() },
		{ value: 'app_version', label: m.profiles_group_app_version() },
		{ value: 'server_name', label: m.profiles_group_server() },
		...Object.keys(availableLabels).map((k) => ({ value: `label:${k}`, label: k }))
	]);
	const groupByLabel = $derived(
		groupByOptions.find((o) => o.value === groupBy)?.label ?? m.profiles_group_none()
	);

	function updateUrlParams(pushToHistory = true) {
		const params: Record<string, string | undefined> = selectedPreset
			? { preset: selectedPreset }
			: { from: getFromDateTimeUTC(), to: getToDateTimeUTC() };
		params.type = activeType;
		updateUrl(params, { pushToHistory });
	}

	function getFromDateTimeUTC(): string {
		const [hour, minute] = (fromTime || '00:00').split(':').map(Number);
		const dt = calendarDateTimeToLuxon(
			{ year: fromDate.year, month: fromDate.month, day: fromDate.day, hour, minute },
			timezone
		).startOf('minute');
		return toUTCISO(dt);
	}

	function getToDateTimeUTC(): string {
		const [hour, minute] = (toTime || '23:59').split(':').map(Number);
		const dt = calendarDateTimeToLuxon(
			{ year: toDate.year, month: toDate.month, day: toDate.day, hour, minute },
			timezone
		).endOf('minute');
		return toUTCISO(dt);
	}

	function intervalMinutes(fromIso: string, toIso: string): number {
		const spanMinutes = Math.max(
			1,
			Math.round((new Date(toIso).getTime() - new Date(fromIso).getTime()) / 60_000)
		);
		return Math.max(1, Math.round(spanMinutes / 60));
	}

	function syncRangeFromUrl(): boolean {
		if (typeof window === 'undefined') return false;
		const params = new URLSearchParams(window.location.search);
		const presetParam = params.get('preset');
		const fromParam = params.get('from');
		const toParam = params.get('to');
		const typeParam = params.get('type');
		if (typeParam) activeType = typeParam;

		if (presetParam && presetMinutes[presetParam]) {
			selectedPreset = presetParam;
			return true;
		}
		if (fromParam && toParam) {
			const fromDt = parseISO(fromParam, timezone);
			const toDt = parseISO(toParam, timezone);
			if (fromDt.isValid && toDt.isValid) {
				selectedPreset = null;
				fromDate = dateToCalendarDate(fromDt.toJSDate(), timezone);
				fromTime = dateToTimeString(fromDt.toJSDate(), timezone);
				toDate = dateToCalendarDate(toDt.toJSDate(), timezone);
				toTime = dateToTimeString(toDt.toJSDate(), timezone);
				return true;
			}
		}
		return true;
	}

	function handlePopState() {
		syncRangeFromUrl();
		loadData(false);
	}

	function handleTimeRangeChange(
		from: { date: CalendarDate; time: string },
		to: { date: CalendarDate; time: string },
		preset: string | null
	) {
		fromDate = from.date;
		fromTime = from.time;
		toDate = to.date;
		toTime = to.time;
		selectedPreset = preset;
		loadData(true);
	}

	function handleBrushSelect(fromIso: string, toIso: string) {
		const fromDt = parseISO(fromIso, timezone);
		const toDt = parseISO(toIso, timezone);
		if (!fromDt.isValid || !toDt.isValid) return;
		selectedPreset = null;
		fromDate = dateToCalendarDate(fromDt.toJSDate(), timezone);
		fromTime = dateToTimeString(fromDt.toJSDate(), timezone);
		toDate = dateToCalendarDate(toDt.toJSDate(), timezone);
		toTime = dateToTimeString(toDt.toJSDate(), timezone);
		loadData(true);
	}

	function handleTypeChange(type: string) {
		activeType = type;
		selectedLabels = {};
		groupBy = '';
		selectedFrame = null;
		loadData(true);
	}

	// Profile labels are a key → value map, so each label takes one exact value. The backend
	// refuses a key outside the project's label allowlist, so only reported labels are taken.
	const labelKeys = $derived(Object.keys(availableLabels));
	const labelRules = $derived<AttributeRules>({
		operators: [operatorOption('=')],
		keyPlaceholder: m.profiles_label_key_placeholder(),
		valuePlaceholder: m.profiles_label_value_placeholder(),
		requireValue: true,
		uniqueKeys: true,
		keys: labelKeys,
		loadValues: (key) => Promise.resolve(availableLabels[key] ?? []),
		key: (key) =>
			labelKeys.includes(key)
				? key
				: {
						error: labelKeys.length
							? m.profiles_label_invalid_error()
							: m.profiles_label_none_error()
					}
	});
	const labelFilters = $derived<AttributeFilter[]>(
		Object.entries(selectedLabels).map(([key, value]) => ({ key, value, ...operatorFlags('=') }))
	);

	function handleLabelApply(next: FilterApply) {
		selectedLabels = Object.fromEntries(next.attributes.map((f) => [f.key, f.value]));
		loadData(true);
	}

	function focusFrame(name: string) {
		flameSearch = name;
	}

	async function loadData(pushToHistory = true) {
		loading = true;
		error = '';
		notFound = false;

		if (selectedPreset) {
			const range = getTimeRangeFromPreset(selectedPreset, timezone);
			fromDate = dateToCalendarDate(range.from, timezone);
			toDate = dateToCalendarDate(range.to, timezone);
			fromTime = dateToTimeString(range.from, timezone);
			toTime = dateToTimeString(range.to, timezone);
		}

		const fromIso = getFromDateTimeUTC();
		const toIso = getToDateTimeUTC();
		const projectId = projectsState.currentProjectId ?? undefined;

		try {
			const types = (await api
				.post(
					'/profiles/types',
					{ fromDate: fromIso, toDate: toIso, serviceName: data.service },
					{ projectId }
				)
				.catch(() => [])) as ProfileTypeInfo[];
			availableTypes = types || [];

			const typeNames = availableTypes.map((t) => t.type);
			if (!activeType || !typeNames.includes(activeType)) {
				activeType = defaultProfileType(typeNames);
			}
			const isGauge = availableTypes.find((t) => t.type === activeType)?.isGauge ?? false;

			updateUrlParams(pushToHistory);

			const body = {
				fromDate: fromIso,
				toDate: toIso,
				serviceName: data.service,
				type: activeType
			};
			const interval = intervalMinutes(fromIso, toIso);

			const [tree, points, labels, top, dims, groups] = await Promise.all([
				api.post(
					'/profiles/flamegraph',
					{ ...body, isGauge, labels: selectedLabels },
					{ projectId }
				),
				api.post(
					'/profiles/series',
					{ ...body, isGauge, intervalMinutes: interval, labels: selectedLabels, normalize },
					{ projectId }
				),
				api.post('/profiles/labels', body, { projectId }).catch(() => ({})),
				api
					.post(
						'/profiles/top',
						{ ...body, isGauge, labels: selectedLabels, limit: 100 },
						{ projectId }
					)
					.catch(() => []),
				api.post('/profiles/dimensions', body, { projectId }).catch(() => ({})),
				groupBy
					? api
							.post(
								'/profiles/series/breakdown',
								{
									...body,
									isGauge,
									intervalMinutes: interval,
									labels: selectedLabels,
									normalize,
									dimension: groupBy,
									limit: 8
								},
								{ projectId }
							)
							.catch(() => [])
					: Promise.resolve([])
			]);

			totalValue = tree?.value ?? 0;
			flameData = tree?.children?.length ? tree : null;
			series = points || [];
			availableLabels = labels || {};
			topFunctions = (top as FunctionStat[]) || [];
			dimensions = {
				appVersions: dims?.appVersions ?? [],
				serverNames: dims?.serverNames ?? []
			};
			breakdown = (groups as SeriesGroup[]) || [];
			if (selectedFrame && !flameData) selectedFrame = null;

			if (compareMode) await loadCompare(isGauge);
		} catch (e) {
			if (getErrorStatus(e) === 404) {
				notFound = true;
			} else {
				console.error(e);
				error = getErrorMessage(e) || m.profiles_failed_to_load_profile();
			}
		} finally {
			loading = false;
		}
	}

	function baseRangeFromUTC(): string {
		if (baseSelectedPreset) {
			return getTimeRangeFromPreset(baseSelectedPreset, timezone).from.toISOString();
		}
		const [hour, minute] = (baseFromTime || '00:00').split(':').map(Number);
		return toUTCISO(
			calendarDateTimeToLuxon(
				{ year: baseFromDate.year, month: baseFromDate.month, day: baseFromDate.day, hour, minute },
				timezone
			).startOf('minute')
		);
	}

	function baseRangeToUTC(): string {
		if (baseSelectedPreset) {
			return getTimeRangeFromPreset(baseSelectedPreset, timezone).to.toISOString();
		}
		const [hour, minute] = (baseToTime || '23:59').split(':').map(Number);
		return toUTCISO(
			calendarDateTimeToLuxon(
				{ year: baseToDate.year, month: baseToDate.month, day: baseToDate.day, hour, minute },
				timezone
			).endOf('minute')
		);
	}

	async function loadCompare(isGauge: boolean) {
		const projectId = projectsState.currentProjectId ?? undefined;
		const baseBody = {
			fromDate: baseRangeFromUTC(),
			toDate: baseRangeToUTC(),
			serviceName: data.service,
			type: activeType,
			isGauge,
			labels: selectedLabels,
			appVersion: baseAppVersion,
			serverName: baseServerName
		};
		try {
			const [baseTree, baseTop] = await Promise.all([
				api.post('/profiles/flamegraph', baseBody, { projectId }),
				api.post('/profiles/top', { ...baseBody, limit: 100 }, { projectId }).catch(() => [])
			]);
			baseFlameData = baseTree?.children?.length ? baseTree : null;
			baseTopFunctions = (baseTop as FunctionStat[]) || [];
			diffData = mergeFlameTrees(baseFlameData, flameData);
		} catch (e) {
			console.error(e);
			baseFlameData = null;
			baseTopFunctions = [];
			diffData = null;
		}
	}

	function toggleCompare() {
		compareMode = !compareMode;
		if (compareMode) loadCompare(activeIsGauge);
	}

	function handleBaseRangeChange(
		from: { date: CalendarDate; time: string },
		to: { date: CalendarDate; time: string },
		preset: string | null
	) {
		baseFromDate = from.date;
		baseFromTime = from.time;
		baseToDate = to.date;
		baseToTime = to.time;
		baseSelectedPreset = preset;
		loadCompare(activeIsGauge);
	}

	async function downloadPprof() {
		if (!flameData) return;
		downloading = true;
		try {
			const projectId = projectsState.currentProjectId;
			const url = `/api/profiles/pprof${projectId ? `?projectId=${projectId}` : ''}`;
			const res = await fetch(url, {
				method: 'POST',
				headers: {
					'Content-Type': 'application/json',
					...(authState.token ? { Authorization: `Bearer ${authState.token}` } : {})
				},
				body: JSON.stringify({
					fromDate: getFromDateTimeUTC(),
					toDate: getToDateTimeUTC(),
					serviceName: data.service,
					type: activeType,
					unit: activeUnit,
					isGauge: activeIsGauge,
					labels: selectedLabels
				})
			});
			if (!res.ok) {
				toast.error(m.profiles_export_failed());
				return;
			}
			const blob = await res.blob();
			const objectUrl = URL.createObjectURL(blob);
			const anchor = document.createElement('a');
			anchor.href = objectUrl;
			anchor.download = `${data.service}-${activeType.replace(/[^a-zA-Z0-9-_]/g, '_')}.pprof`;
			document.body.appendChild(anchor);
			anchor.click();
			anchor.remove();
			URL.revokeObjectURL(objectUrl);
		} catch (e) {
			console.error(e);
			toast.error(m.profiles_export_failed());
		} finally {
			downloading = false;
		}
	}

	onMount(() => {
		window.addEventListener('popstate', handlePopState);
		loadData(false);
	});

	onDestroy(() => {
		if (typeof window !== 'undefined') {
			window.removeEventListener('popstate', handlePopState);
		}
	});
</script>

<div class="space-y-4">
	<PageHeader
		title={data.service}
		onBack={createSmartBackHandler({ fallbackPath: resolve('/profiles') })}
	>
		{#snippet actions()}
			<TimeRangePicker
				bind:fromDate
				bind:toDate
				bind:fromTime
				bind:toTime
				bind:preset={selectedPreset}
				onApply={handleTimeRangeChange}
			/>
		{/snippet}
	</PageHeader>

	<ExperimentalBanner />

	{#if availableTypes.length}
		<PageTabs
			tabs={availableTypes.map((meta) => ({ value: meta.type, label: humanizeType(meta.type) }))}
			activeTab={activeType}
			onTabChange={handleTypeChange}
		/>
	{/if}

	<FilterBar
		saved="profile-labels"
		showSearch={false}
		attributes={attributeConfig(labelFilters, labelRules)}
		onApply={handleLabelApply}
		disabled={loading}
		noun={m.profiles_noun()}
		rangeLabel={describeTimeRange(selectedPreset)}
	>
		{#snippet actions()}
			<Select.Root
				type="single"
				value={groupBy}
				disabled={loading}
				onValueChange={(v) => {
					groupBy = v ?? '';
					loadData(false);
				}}
			>
				<Select.Trigger size="sm" class="w-44" data-testid="group-by-select">
					{m.profiles_group_by_trigger({ label: groupByLabel })}
				</Select.Trigger>
				<Select.Content>
					{#each groupByOptions as opt (opt.value)}
						<Select.Item value={opt.value}>{opt.label}</Select.Item>
					{/each}
				</Select.Content>
			</Select.Root>

			{#if !activeIsGauge}
				<Button
					variant={normalize ? 'secondary' : 'outline'}
					size="sm"
					disabled={loading}
					aria-pressed={normalize}
					onclick={() => {
						normalize = !normalize;
						loadData(false);
					}}
					data-testid="normalize-toggle"
					title={rateUnitIsTime
						? m.profiles_normalize_cores_title()
						: m.profiles_normalize_rate_title()}
				>
					<Gauge class="h-4 w-4" />
					{rateToggleLabel}
				</Button>
			{/if}
		{/snippet}
	</FilterBar>

	{#if loading}
		<div class="flex items-center justify-center py-20">
			<LoadingCircle size="xlg" />
		</div>
	{:else if notFound}
		<ErrorDisplay
			status={404}
			title={m.profiles_not_found_title()}
			description={m.profiles_not_found_desc()}
			onRetry={() => loadData()}
		/>
	{:else if error}
		<ErrorDisplay
			status={400}
			title={m.profiles_error_title()}
			description={error}
			onRetry={() => loadData()}
		/>
	{:else}
		<StatRow columns={2}>
			<StatTile
				label={activeType
					? m.profiles_stat_total_type({ type: humanizeType(activeType) })
					: m.profiles_col_total()}
				value={formatValue(activeUnit, totalValue)}
			/>
			<StatTile
				label={rateActive
					? rateUnitIsTime
						? m.profiles_stat_peak_utilization()
						: m.profiles_stat_peak_rate()
					: activeIsGauge
						? m.profiles_stat_peak_avg_bucket()
						: m.profiles_stat_peak_sum_bucket()}
				value={rateActive
					? formatRate(activeUnit, seriesPeak)
					: formatValue(activeUnit, seriesPeak)}
			/>
		</StatRow>

		<ChartCard
			title={groupBy
				? m.profiles_trend_by({ label: groupByLabel.toLowerCase() })
				: m.profiles_col_trend()}
		>
			<ProfileSeriesChart
				series={groupBy ? [] : series}
				groups={groupBy ? breakdown : []}
				unit={activeUnit}
				isRate={rateActive}
				onSelectRange={handleBrushSelect}
			/>
		</ChartCard>

		<div class="space-y-3 rounded-md border p-4">
			<div class="flex flex-wrap items-center gap-2">
				<Button
					variant={compareMode ? 'secondary' : 'outline'}
					size="sm"
					aria-pressed={compareMode}
					onclick={toggleCompare}
					data-testid="compare-toggle"
				>
					<GitCompareArrows class="h-4 w-4" />
					{m.profiles_compare()}
				</Button>

				<Button
					variant={collapseRecursionOn ? 'secondary' : 'outline'}
					size="sm"
					aria-pressed={collapseRecursionOn}
					onclick={() => (collapseRecursionOn = !collapseRecursionOn)}
					data-testid="collapse-recursion"
					title={m.profiles_collapse_recursion_title()}
				>
					<Layers class="h-4 w-4" />
					{m.profiles_collapse_recursion()}
				</Button>

				<div class="flex-1"></div>

				{#if compareMode}
					<div class="flex gap-1">
						<Button
							variant={diffView === 'differential' ? 'secondary' : 'outline'}
							size="sm"
							onclick={() => (diffView = 'differential')}
							data-testid="diff-differential"
						>
							{m.profiles_diff_differential()}
						</Button>
						<Button
							variant={diffView === 'sidebyside' ? 'secondary' : 'outline'}
							size="sm"
							onclick={() => (diffView = 'sidebyside')}
							data-testid="diff-sidebyside"
						>
							{m.profiles_diff_side_by_side()}
						</Button>
					</div>
				{/if}

				<Button
					variant="outline"
					size="sm"
					onclick={downloadPprof}
					disabled={downloading || !flameData}
					data-testid="download-pprof"
				>
					<Download class="h-4 w-4" />
					{m.profiles_download_pprof()}
				</Button>
			</div>

			{#if compareMode}
				<div class="flex flex-wrap items-center gap-2 rounded-md bg-muted/40 p-2">
					<span class="text-xs font-medium text-muted-foreground"
						>{m.profiles_baseline_label()}</span
					>
					<TimeRangePicker
						bind:fromDate={baseFromDate}
						bind:toDate={baseToDate}
						bind:fromTime={baseFromTime}
						bind:toTime={baseToTime}
						bind:preset={baseSelectedPreset}
						onApply={handleBaseRangeChange}
					/>
					<Select.Root
						type="single"
						value={baseAppVersion}
						onValueChange={(v) => {
							baseAppVersion = v ?? '';
							loadCompare(activeIsGauge);
						}}
					>
						<Select.Trigger size="sm" class="w-40" data-testid="base-app-version">
							{baseAppVersion || m.profiles_all_versions()}
						</Select.Trigger>
						<Select.Content>
							<Select.Item value="">{m.profiles_all_versions()}</Select.Item>
							{#each dimensions.appVersions as v (v)}
								<Select.Item value={v}>{v}</Select.Item>
							{/each}
						</Select.Content>
					</Select.Root>
					<Select.Root
						type="single"
						value={baseServerName}
						onValueChange={(v) => {
							baseServerName = v ?? '';
							loadCompare(activeIsGauge);
						}}
					>
						<Select.Trigger size="sm" class="w-40" data-testid="base-server">
							{baseServerName || m.profiles_all_servers()}
						</Select.Trigger>
						<Select.Content>
							<Select.Item value="">{m.profiles_all_servers()}</Select.Item>
							{#each dimensions.serverNames as s (s)}
								<Select.Item value={s}>{s}</Select.Item>
							{/each}
						</Select.Content>
					</Select.Root>
				</div>
			{/if}

			{#if compareMode && diffView === 'differential'}
				<div class="flex items-center gap-4 text-xs text-muted-foreground">
					<span class="inline-flex items-center gap-1.5">
						<span class="h-2.5 w-3.5 rounded-sm" style="background: hsl(8, 70%, 55%)"></span>
						{m.profiles_hotter_than_baseline()}
					</span>
					<span class="inline-flex items-center gap-1.5">
						<span class="h-2.5 w-3.5 rounded-sm" style="background: hsl(140, 60%, 50%)"></span>
						{m.profiles_cooler_than_baseline()}
					</span>
				</div>
				<FlameGraph data={diffData} unit={activeUnit} diff={true} />
			{:else if compareMode}
				<div class="grid gap-4 lg:grid-cols-2">
					<div>
						<div class="mb-1 text-xs font-medium text-muted-foreground">
							{m.profiles_baseline()}
						</div>
						<FlameGraph data={baseFlameData} unit={activeUnit} controls={false} />
					</div>
					<div>
						<div class="mb-1 text-xs font-medium text-muted-foreground">
							{m.profiles_current()}
						</div>
						<FlameGraph data={mainFlame} unit={activeUnit} controls={false} />
					</div>
				</div>
			{:else}
				<FlameGraph
					data={mainFlame}
					unit={activeUnit}
					bind:searchTerm={flameSearch}
					onFrameSelect={(name) => (selectedFrame = name)}
				/>
			{/if}
		</div>

		{#if sandwich && !compareMode}
			<div class="space-y-3 rounded-md border p-4">
				<div class="flex items-center justify-between gap-2">
					<div class="min-w-0">
						<div class="text-sm font-medium">{m.profiles_function_detail()}</div>
						<div class="truncate font-mono text-xs text-muted-foreground" title={sandwich.fn}>
							{sandwich.fn} · {formatValue(activeUnit, sandwich.total)}
						</div>
					</div>
					<Button
						variant="ghost"
						size="sm"
						onclick={() => (selectedFrame = null)}
						title={m.profiles_close()}
					>
						<X class="h-4 w-4" />
					</Button>
				</div>
				<div class="grid gap-4 lg:grid-cols-2">
					<div>
						<div class="mb-1 text-xs font-medium text-muted-foreground">
							{m.profiles_callers()}
						</div>
						<FlameGraph
							data={sandwich.callers}
							unit={activeUnit}
							controls={false}
							inverted={true}
						/>
					</div>
					<div>
						<div class="mb-1 text-xs font-medium text-muted-foreground">
							{m.profiles_callees()}
						</div>
						<FlameGraph data={sandwich.callees} unit={activeUnit} controls={false} />
					</div>
				</div>
			</div>
		{/if}

		<TopFunctionsTable
			rows={topFunctions}
			unit={activeUnit}
			onSelect={focusFrame}
			baselineRows={compareMode ? baseTopFunctions : undefined}
		/>
	{/if}
</div>
