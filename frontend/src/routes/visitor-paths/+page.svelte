<script lang="ts">
	import { page } from '$app/state';
	import { SvelteURLSearchParams } from 'svelte/reactivity';
	import { RefreshCw, Route } from '@lucide/svelte';
	import { api } from '$lib/api';
	import EmptyState from '$lib/components/traceway/empty-state.svelte';
	import {
		attributeConfig,
		FilterBar,
		parseAttributeInput
	} from '$lib/components/traceway/filter-bar';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import { Button } from '$lib/components/ui/button';
	import { ErrorDisplay } from '$lib/components/ui/error-display';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import * as Select from '$lib/components/ui/select';
	import { TimeRangePicker } from '$lib/components/ui/time-range-picker';
	import { isBrowserFramework, projectsState } from '$lib/state/projects.svelte';
	import { getTimezone } from '$lib/state/timezone.svelte';
	import {
		filterOperator,
		formatAttributeFilter,
		operatorFlags,
		operatorOption,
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

	const depths = [
		{ value: '5', label: '5 steps' },
		{ value: '10', label: '10 steps' },
		{ value: '20', label: '20 steps' },
		{ value: 'all', label: 'All steps' }
	];
	const rules = {
		operators: [operatorOption('=')],
		keyPlaceholder: 'e.g. user.id or event.name',
		requireValue: true,
		max: 16,
		hint: 'All conditions must occur in the same session during the selected period. Add event.name again to require another event.'
	};
	const timezone = $derived(getTimezone());
	const timeParams = $derived(parseTimeRangeFromUrl(timezone, '24h', page.url.searchParams));
	const depth = $derived(
		depths.find((option) => option.value === page.url.searchParams.get('depth')) ?? depths[0]
	);
	const filters = $derived.by(() => {
		const applied = page.url.searchParams.getAll('attr').flatMap((raw) => {
			const filter = parseAttributeFilter(raw);
			return filter && filterOperator(filter) === '=' && filter.value ? [filter] : [];
		});
		const legacyEvent = page.url.searchParams.get('event')?.trim();
		if (legacyEvent) applied.push({ key: 'event.name', value: legacyEvent, ...operatorFlags('=') });
		return applied;
	});
	const filterConfig = $derived({
		...attributeConfig(filters, rules),
		suggest: loadSuggestions,
		parse: (...args: Parameters<ReturnType<typeof attributeConfig>['parse']>) => {
			const [key, value, operator, existing, editing] = args;
			const result = parseAttributeInput(rules, key, value, operator, existing, editing);
			if (
				typeof result !== 'string' &&
				result.key !== 'event.name' &&
				existing.some((filter, index) => index !== editing && filter.key === result.key)
			) {
				return `${result.key} already has a filter. Edit that one instead.`;
			}
			return result;
		}
	});
	const pickerRange = $derived(getResolvedTimeRange(timeParams, timezone));
	const pickerEnd = $derived(new Date(pickerRange.to.getTime() - 1));
	const browserProjectId = $derived.by(() => {
		const project = projectsState.currentProject;
		return project && isBrowserFramework(project.framework) ? project.id : null;
	});
	let paths = $state<VisitorPaths | null>(null);
	let error = $state<{ status: number; message: string } | null>(null);
	let revision = $state(0);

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
		for (const { key, value } of scope) query.append('filter', JSON.stringify({ key, value }));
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
			error = { status: 400, message: 'Choose an end time after the start time.' };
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
			if (!signal.aborted)
				error = { status: getErrorStatus(e) ?? 500, message: getErrorMessage(e) };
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
	<PageHeader
		title="Visitor Paths"
		description="Follow the recorded page views of browser sessions that entered during this period."
	>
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
				<Select.Trigger aria-label="Path depth">{depth.label}</Select.Trigger>
				<Select.Content>
					{#each depths as option (option.value)}
						<Select.Item value={option.value} label={option.label}>{option.label}</Select.Item>
					{/each}
				</Select.Content>
			</Select.Root>
			<Button variant="outline" onclick={() => revision++}>
				<RefreshCw class="size-4" />
				Refresh
			</Button>
		{/snippet}
	</PageHeader>

	<FilterBar
		showSearch={false}
		attributes={filterConfig}
		noun="sessions"
		onApply={({ attributes }) => updateView(attributes, depth.value)}
	/>

	{#if error}
		<ErrorDisplay
			status={error.status}
			title="Could not load visitor paths"
			description={error.message}
			onRetry={() => revision++}
		/>
	{:else if !paths}
		<div class="flex justify-center py-20"><LoadingCircle size="xlg" /></div>
	{:else if paths.sessions === 0}
		<EmptyState
			message={filters.length
				? 'No visitor paths match these filters in this period.'
				: 'No visitor paths in this period. Page views need a page_view event with http.route and session.id.'}
		>
			{#snippet icon()}<Route class="size-6 text-muted-foreground" />{/snippet}
		</EmptyState>
	{:else}
		<p class="text-sm text-muted-foreground">
			<strong class="font-medium text-foreground"
				>{paths.sessions.toLocaleString()} {paths.sessions === 1 ? 'session' : 'sessions'}</strong
			>
			<span class="mx-1">·</span>
			Band widths show session counts. Other groups less common routes at each step.
		</p>
		<VisitorPathsChart {paths} />
		<p class="text-xs text-muted-foreground">
			Exit marks a recorded session end inside the period. Paths stop at the period boundary or the
			selected depth.
		</p>
	{/if}
</div>
