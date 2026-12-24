<script lang="ts">
	import { page } from '$app/state';
	import * as m from '$lib/paraglide/messages';
	import { SvelteURLSearchParams } from 'svelte/reactivity';
	import { ClockArrowDown, DatabaseZap, FunnelX, RefreshCw, Route } from '@lucide/svelte';
	import { api } from '$lib/api';
	import EmptyState from '$lib/components/traceway/empty-state.svelte';
	import {
		attributeConfig,
		FilterBar,
		parseAttributeInput,
		storedValueRules
	} from '$lib/components/traceway/filter-bar';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import { Button } from '$lib/components/ui/button';
	import { ErrorDisplay } from '$lib/components/ui/error-display';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import * as Select from '$lib/components/ui/select';
	import { TimeRangePicker } from '$lib/components/ui/time-range-picker';
	import { WarningCallout } from '$lib/components/ui/warning-callout';
	import { isBrowserFramework, projectsState } from '$lib/state/projects.svelte';
	import { getTimezone } from '$lib/state/timezone.svelte';
	import {
		formatAttributeFilter,
		operatorFlags,
		parseAttributeFilter,
		type AttributeFilter
	} from '$lib/utils/attribute-filters';
	import { calendarDateTimeToLuxon, toUTCISO } from '$lib/utils/formatters';
	import { getErrorMessage, getErrorStatus } from '$lib/utils/errors';
	import {
		dateToCalendarDate,
		dateToTimeString,
		getResolvedTimeRange,
		parseTimeRangeFromUrl,
		updateUrl
	} from '$lib/utils/url-params';
	import type { CalendarDate } from '@internationalized/date';
	import VisitorPathsChart, { type VisitorPaths } from './visitor-paths-chart.svelte';

	const depths = $derived([
		{ value: '5', label: m.visitor_depth_steps({ count: '5' }) },
		{ value: '10', label: m.visitor_depth_steps({ count: '10' }) },
		{ value: '20', label: m.visitor_depth_steps({ count: '20' }) },
		{ value: 'all', label: m.visitor_depth_all() }
	]);
	const rules = $derived({
		...storedValueRules(
			m.visitor_attr_key_placeholder(),
			m.visitor_attr_value_placeholder(),
			m.sessions_noun()
		),
		max: 16,
		hint: m.visitor_attr_hint()
	});
	const timezone = $derived(getTimezone());
	const timeParams = $derived(parseTimeRangeFromUrl(timezone, '24h', page.url.searchParams));
	const depth = $derived(
		depths.find((option) => option.value === page.url.searchParams.get('depth')) ?? depths[0]
	);
	const filters = $derived.by(() => {
		const applied = page.url.searchParams.getAll('attr').flatMap((raw) => {
			const filter = parseAttributeFilter(raw);
			return filter && !filter.exists ? [filter] : [];
		});
		const legacyEvent = page.url.searchParams.get('event')?.trim();
		if (legacyEvent) applied.push({ key: 'event.name', value: legacyEvent, ...operatorFlags('=') });
		return applied;
	});
	const filterConfig = $derived({
		...attributeConfig(filters, rules),
		suggest: loadSuggestions,
		severalValues: true,
		parse: (...args: Parameters<ReturnType<typeof attributeConfig>['parse']>) => {
			const [key, value, operator, existing, editing] = args;
			const result = parseAttributeInput(rules, key, value, operator, existing, editing);
			if (
				typeof result !== 'string' &&
				result.key !== 'event.name' &&
				existing.some((filter, index) => index !== editing && filter.key === result.key)
			) {
				return m.visitor_attr_duplicate_error({ key: result.key });
			}
			return result;
		}
	});
	const pickerRange = $derived(getResolvedTimeRange(timeParams, timezone));
	const pickerEnd = $derived(new Date(pickerRange.to.getTime() - 1));
	const pageProjectId = projectsState.currentProjectId;
	const pageProject = $derived(projectsState.findProject(pageProjectId));

	const browserProjectId = $derived.by(() => {
		const project = pageProject;
		return project && isBrowserFramework(project.framework) ? project.id : null;
	});
	let paths = $state.raw<VisitorPaths | null>(null);
	// 'limit' is the API's 422 for a read over its budget, 'range' a period the API would refuse.
	let error = $state<{ status: number; message: string; kind?: 'limit' | 'range' } | null>(null);
	let revision = $state(0);

	const maxRangeMs = 90 * 24 * 60 * 60 * 1000;
	const shortestPreset = { value: '30m', ms: 30 * 60 * 1000 };
	const canShorten = $derived(
		pickerRange.to.getTime() - pickerRange.from.getTime() > shortestPreset.ms
	);
	const canClearFilters = $derived(error?.kind === 'limit' && filters.length > 0);
	const limitCopy = $derived.by(() => {
		if (error?.kind === 'range') {
			return {
				title: m.visitor_limit_range_title(),
				text: m.visitor_limit_range_text()
			};
		}
		if (filters.length) {
			return {
				title: m.visitor_limit_filtered_title(),
				text: m.visitor_limit_filtered_text()
			};
		}
		return {
			title: m.visitor_limit_period_title(),
			text: m.visitor_limit_period_text()
		};
	});

	function clearFilters() {
		updateView([], depth.value);
	}

	function tryShorterPeriod() {
		updateUrl(
			{
				preset: shortestPreset.value,
				attr: filters.map(formatAttributeFilter),
				depth: depth.value
			},
			{ pushToHistory: true }
		);
	}

	function pickerDateTime(value: { date: CalendarDate; time: string }) {
		const [hour, minute] = value.time.split(':').map(Number);
		return calendarDateTimeToLuxon({ ...value.date, hour, minute }, timezone);
	}

	function updateView(nextFilters: readonly AttributeFilter[], nextDepth: string) {
		updateUrl(
			{
				preset: timeParams.preset,
				from: timeParams.from?.toISOString(),
				to: timeParams.to?.toISOString(),
				attr: nextFilters.map(formatAttributeFilter),
				depth: nextDepth
			},
			{ pushToHistory: true }
		);
	}

	function handleTimeRangeChange(
		from: { date: CalendarDate; time: string },
		to: { date: CalendarDate; time: string },
		preset: string | null
	) {
		const params = preset
			? { preset }
			: {
					from: toUTCISO(pickerDateTime(from)),
					to: toUTCISO(pickerDateTime(to).plus({ minutes: 1 }))
				};
		updateUrl(
			{ ...params, attr: filters.map(formatAttributeFilter), depth: depth.value },
			{ pushToHistory: true }
		);
	}

	function queryParams(range: { from: Date; to: Date }, scope: readonly AttributeFilter[]) {
		const query = new SvelteURLSearchParams({
			from: range.from.toISOString(),
			to: range.to.toISOString()
		});
		for (const { key, value, contains, exclude } of scope) {
			query.append('filter', JSON.stringify({ key, value, contains, exclude }));
		}
		return query;
	}

	async function loadSuggestions(
		scope: readonly AttributeFilter[],
		key: string,
		search: string,
		signal: AbortSignal
	) {
		if (!browserProjectId) return [];
		const query = queryParams(getResolvedTimeRange(timeParams, timezone), scope);
		query.set('suggest', key ? 'values' : 'keys');
		if (key) query.set('key', key);
		if (search) query.set('search', search);
		const response: { suggestions: string[] } = await api.get(`/visitor-paths?${query}`, {
			projectId: browserProjectId,
			signal
		});
		return response.suggestions;
	}

	async function loadPaths(
		projectId: string,
		range: { from: Date; to: Date },
		scope: readonly AttributeFilter[],
		maxSteps: string,
		signal: AbortSignal
	) {
		paths = null;
		error = null;
		if (range.from >= range.to) {
			error = { status: 400, message: m.visitor_invalid_range_error() };
			return;
		}
		if (range.to.getTime() - range.from.getTime() > maxRangeMs) {
			error = { status: 422, message: '', kind: 'range' };
			return;
		}
		const query = queryParams(range, scope);
		query.set('depth', maxSteps);
		try {
			const response: VisitorPaths = await api.get(`/visitor-paths?${query}`, {
				projectId,
				signal
			});
			if (!signal.aborted) paths = response;
		} catch (e) {
			if (!signal.aborted) {
				const status = getErrorStatus(e) ?? 500;
				error = {
					status,
					message: getErrorMessage(e),
					kind: status === 422 ? 'limit' : undefined
				};
			}
		}
	}

	$effect(() => {
		void revision;
		if (!browserProjectId) return;
		const request = new AbortController();
		void loadPaths(
			browserProjectId,
			getResolvedTimeRange(timeParams, timezone),
			filters,
			depth.value,
			request.signal
		);
		return () => request.abort();
	});
</script>

<div class="space-y-4 pb-4">
	<PageHeader title={m.visitor_title()} description={m.visitor_description()}>
		{#snippet actions()}
			{#key timeParams}
				<TimeRangePicker
					fromDate={dateToCalendarDate(pickerRange.from, timezone)}
					toDate={dateToCalendarDate(pickerEnd, timezone)}
					fromTime={dateToTimeString(pickerRange.from, timezone)}
					toTime={dateToTimeString(pickerEnd, timezone)}
					preset={timeParams.preset}
					onApply={handleTimeRangeChange}
				/>
			{/key}
			<Select.Root
				type="single"
				value={depth.value}
				onValueChange={(value) => updateView(filters, value)}
			>
				<Select.Trigger aria-label={m.visitor_path_depth_aria()}>{depth.label}</Select.Trigger>
				<Select.Content>
					{#each depths as option (option.value)}
						<Select.Item value={option.value} label={option.label}>{option.label}</Select.Item>
					{/each}
				</Select.Content>
			</Select.Root>
			<Button variant="outline" onclick={() => revision++}>
				<RefreshCw class="size-4" />
				{m.visitor_refresh()}
			</Button>
		{/snippet}
	</PageHeader>

	<FilterBar
		saved="visitor-paths"
		showSearch={false}
		attributes={filterConfig}
		noun={m.sessions_noun()}
		onApply={({ attributes }) => updateView(attributes, depth.value)}
	/>

	{#if filters.length && !error?.kind}
		<WarningCallout title={m.visitor_warning_title()}>
			{m.visitor_warning_body()}
		</WarningCallout>
	{/if}

	{#if error?.kind}
		<section
			class="flex flex-col items-center gap-5 rounded-lg border bg-card px-6 py-14 text-center"
			aria-labelledby="visitor-paths-limit"
		>
			<div class="flex size-12 items-center justify-center rounded-full bg-[#ffab01]/15">
				<DatabaseZap class="size-6 text-[#ffab01]" />
			</div>
			<div class="max-w-xl space-y-2">
				<h2 id="visitor-paths-limit" class="text-lg font-semibold">{limitCopy.title}</h2>
				<p class="text-sm text-muted-foreground">{limitCopy.text}</p>
			</div>
			{#if canClearFilters || canShorten}
				<div class="flex flex-wrap justify-center gap-2">
					{#if canClearFilters}
						<Button onclick={clearFilters}>
							<FunnelX class="size-4" />
							{m.visitor_clear_filters()}
						</Button>
					{/if}
					{#if canShorten}
						<Button variant={canClearFilters ? 'outline' : 'default'} onclick={tryShorterPeriod}>
							<ClockArrowDown class="size-4" />
							{m.visitor_try_shorter()}
						</Button>
					{/if}
				</div>
			{/if}
		</section>
	{:else if error}
		<ErrorDisplay
			status={error.status}
			title={m.visitor_load_error_title()}
			description={error.message}
			onRetry={() => revision++}
		/>
	{:else if !paths}
		<div class="flex justify-center py-20"><LoadingCircle size="xlg" /></div>
	{:else if paths.sessions === 0}
		<EmptyState message={filters.length ? m.visitor_empty_filtered() : m.visitor_empty()}>
			{#snippet icon()}<Route class="size-6 text-muted-foreground" />{/snippet}
		</EmptyState>
	{:else}
		<p class="text-sm text-muted-foreground">
			<strong class="font-medium text-foreground"
				>{paths.sessions === 1
					? m.visitor_session_count_one({ count: paths.sessions.toLocaleString() })
					: m.visitor_session_count_other({ count: paths.sessions.toLocaleString() })}</strong
			>
			<span class="mx-1">·</span>
			{m.visitor_chart_summary()}
		</p>
		<VisitorPathsChart {paths} />
		<p class="text-xs text-muted-foreground">
			{m.visitor_chart_footnote()}
		</p>
	{/if}
</div>
