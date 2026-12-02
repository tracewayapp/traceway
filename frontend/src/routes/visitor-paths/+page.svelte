<script lang="ts">
	import { page } from '$app/state';
	import { SvelteURLSearchParams } from 'svelte/reactivity';
	import { RefreshCw, Route } from '@lucide/svelte';
	import { api } from '$lib/api';
	import EmptyState from '$lib/components/traceway/empty-state.svelte';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import { Button } from '$lib/components/ui/button';
	import { Input } from '$lib/components/ui/input';
	import { Label } from '$lib/components/ui/label';
	import { ErrorDisplay } from '$lib/components/ui/error-display';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import { TimeRangePicker } from '$lib/components/ui/time-range-picker';
	import { isBrowserFramework, projectsState } from '$lib/state/projects.svelte';
	import { getTimezone } from '$lib/state/timezone.svelte';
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

	const timezone = $derived(getTimezone());
	const timeParams = $derived(parseTimeRangeFromUrl(timezone, '24h', page.url.searchParams));
	const eventName = $derived(page.url.searchParams.get('event')?.trim() ?? '');
	let eventDraft = $derived(eventName);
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
		updateUrl({ ...params, event: eventName }, { pushToHistory: true });
	}

	function applyEvent(value: string) {
		eventDraft = value.trim();
		if (eventDraft === eventName) return;
		updateUrl(
			{
				event: eventDraft,
				preset: timeParams.preset,
				from: timeParams.from?.toISOString(),
				to: timeParams.to?.toISOString()
			},
			{ pushToHistory: true }
		);
	}

	async function loadPaths(
		projectId: string,
		range: { from: Date; to: Date },
		event: string,
		signal: AbortSignal
	) {
		paths = null;
		error = null;
		if (range.from >= range.to) {
			error = { status: 400, message: 'Choose an end time after the start time.' };
			return;
		}
		const query = new SvelteURLSearchParams({
			from: range.from.toISOString(),
			to: range.to.toISOString()
		});
		if (event) query.set('event', event);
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
			eventName,
			request.signal
		);
		return () => request.abort();
	});
</script>

<div class="space-y-4 pb-4">
	<PageHeader
		title="Visitor Paths"
		description="See the first five recorded page views of browser sessions that entered during this period."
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
			<Button variant="outline" onclick={() => revision++}>
				<RefreshCw class="size-4" />
				Refresh
			</Button>
		{/snippet}
	</PageHeader>

	<form
		class="space-y-2"
		onsubmit={(event) => {
			event.preventDefault();
			applyEvent(eventDraft);
		}}
	>
		<Label for="visitor-path-event">Session event</Label>
		<div class="flex flex-wrap gap-2">
			<Input
				id="visitor-path-event"
				bind:value={eventDraft}
				placeholder="e.g. purchase"
				autocomplete="off"
				class="min-w-36 flex-1 sm:max-w-64"
			/>
			<Button type="submit" variant="outline">Apply</Button>
			{#if eventName}
				<Button variant="ghost" onclick={() => applyEvent('')}>Clear</Button>
			{/if}
		</div>
		<p class="text-xs text-muted-foreground">
			Include sessions that recorded this exact event name in the selected period.
		</p>
	</form>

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
			message={eventName
				? `No visitor paths with the event “${eventName}” in this period.`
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
			Exit marks a recorded session end inside the period. Paths stop at the period boundary or
			after five views.
		</p>
	{/if}
</div>
