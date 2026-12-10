<script lang="ts">
	import { getErrorMessage, getErrorStatus } from '$lib/utils/errors';
	import * as m from '$lib/paraglide/messages';
	import { untrack } from 'svelte';
	import { api } from '$lib/api';
	import {
		formatDuration,
		formatDurationMs,
		formatDateTime,
		parseISO,
		toUTCISO,
		calendarDateTimeToLuxon
	} from '$lib/utils/formatters';
	import { getTimezone } from '$lib/state/timezone.svelte';
	import * as Table from '$lib/components/ui/table';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import { TimeRangePicker } from '$lib/components/ui/time-range-picker';
	import { TracewayTableHeader } from '$lib/components/ui/traceway-table-header';
	import { TableEmptyState } from '$lib/components/ui/table-empty-state';
	import { CalendarDate } from '@internationalized/date';
	import { ErrorDisplay } from '$lib/components/ui/error-display';
	import { projectsState } from '$lib/state/projects.svelte';
	import { createRowClickHandler } from '$lib/utils/navigation';
	import { createSmartBackHandler } from '$lib/utils/back-navigation';
	import PaginationFooter from '$lib/components/ui/pagination-footer/pagination-footer.svelte';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import TableContainer from '$lib/components/traceway/table-container.svelte';
	import StatRow from '$lib/components/traceway/stat-row.svelte';
	import StatTile from '$lib/components/traceway/stat-tile.svelte';
	import { formatCost, formatTokens } from '$lib/utils/ai-format';
	import { resolve } from '$app/paths';
	import {
		presetMinutes,
		getTimeRangeFromPreset,
		dateToCalendarDate,
		dateToTimeString,
		updateUrl
	} from '$lib/utils/url-params';
	import {
		getSortState,
		setSortState,
		handleSortClick,
		type SortDirection
	} from '$lib/utils/sort-storage';

	const timezone = $derived(getTimezone());
	const initialTimezone = getTimezone();

	type AiTrace = {
		id: string;
		recordedAt: string;
		duration: number;
		model: string;
		provider: string;
		inputTokens: number;
		outputTokens: number;
		totalTokens: number;
		totalCost: number;
		statusCode: number;
	};

	type AiTraceDetailStats = {
		count: number;
		avgDuration: number;
		medianDuration: number;
		p95Duration: number;
		totalTokens: number;
		totalCost: number;
		avgInputTokens: number;
		avgOutputTokens: number;
		throughput: number;
	};

	type SortField = 'recorded_at' | 'duration' | 'total_tokens' | 'total_cost';

	let { data } = $props();

	let traces = $state<AiTrace[]>([]);
	let stats = $state<AiTraceDetailStats | null>(null);
	let loading = $state(true);
	let error = $state('');
	let notFound = $state(false);
	let errorStatus = $state<number>(0);

	let page = $state(1);
	let pageSize = $state(50);
	let total = $state(0);
	let totalPages = $state(0);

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

	function updateTimeRangeUrl(pushToHistory = true) {
		updateUrl(
			selectedPreset
				? { preset: selectedPreset }
				: { from: getFromDateTimeUTC(), to: getToDateTimeUTC() },
			{ pushToHistory }
		);
	}

	const SORT_STORAGE_KEY = 'ai_trace_detail';
	const initialSort = getSortState(SORT_STORAGE_KEY, { field: 'recorded_at', direction: 'desc' });
	let orderBy = $state<SortField>(initialSort.field as SortField);
	let sortDirection = $state<SortDirection>(initialSort.direction);

	function getFromDateTimeUTC(): string {
		const [hour, minute] = (fromTime || '00:00').split(':').map(Number);
		const dt = calendarDateTimeToLuxon(
			{ year: fromDate.year, month: fromDate.month, day: fromDate.day, hour, minute },
			timezone
		);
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
		page = 1;
		loadData();
	}

	let loadSequence = 0;

	async function loadData(pushToHistory = true) {
		const sequence = ++loadSequence;
		loading = true;
		error = '';
		notFound = false;
		errorStatus = 0;

		updateTimeRangeUrl(pushToHistory);

		try {
			const requestBody = {
				fromDate: getFromDateTimeUTC(),
				toDate: getToDateTimeUTC(),
				orderBy: orderBy,
				sortDirection: sortDirection,
				pagination: { page, pageSize }
			};

			const response = await api.post(
				`/ai-traces/trace?traceName=${encodeURIComponent(data.traceName)}`,
				requestBody,
				{ projectId: projectsState.currentProjectId ?? undefined }
			);

			if (sequence !== loadSequence) return;
			traces = response.data || [];
			stats = response.stats || null;
			total = response.pagination.total;
			totalPages = response.pagination.totalPages;
		} catch (e) {
			if (sequence !== loadSequence) return;
			console.error(e);
			errorStatus = getErrorStatus(e) || 0;
			if (getErrorStatus(e) === 404) {
				notFound = true;
			} else {
				error = getErrorMessage(e) || m.ai_failed_to_load_data();
			}
		} finally {
			if (sequence === loadSequence) loading = false;
		}
	}

	function handlePageChange(newPage: number) {
		if (newPage >= 1 && newPage <= totalPages) {
			page = newPage;
			loadData(false);
		}
	}

	function handlePageSizeChange(newPageSize: number) {
		pageSize = newPageSize;
		page = 1;
		loadData(false);
	}

	function handleSort(field: SortField) {
		const newSort = handleSortClick(field, orderBy, sortDirection);
		orderBy = newSort.field as SortField;
		sortDirection = newSort.direction;
		setSortState(SORT_STORAGE_KEY, newSort);
		page = 1;
		loadData(false);
	}

	$effect(() => {
		void data.traceName;
		untrack(() => {
			traces = [];
			stats = null;
			page = 1;
			const range = getInitialRange();
			selectedPreset = range.preset;
			fromDate = dateToCalendarDate(range.from, timezone);
			toDate = dateToCalendarDate(range.to, timezone);
			fromTime = dateToTimeString(range.from, timezone);
			toTime = dateToTimeString(range.to, timezone);
			loadData(false);
		});
		return () => {
			loadSequence++;
		};
	});
</script>

<div class="space-y-6">
	{#if notFound}
		<ErrorDisplay
			status={404}
			title={m.ai_trace_not_found_title()}
			description={m.ai_trace_not_found_desc()}
			onBack={createSmartBackHandler({ fallbackPath: resolve('/ai-traces') })}
			backLabel={m.ai_back_to_traces()}
			onRetry={() => loadData(false)}
			identifier={decodeURIComponent(data.traceName)}
		/>
	{:else if error && !loading}
		<ErrorDisplay
			status={errorStatus === 400 ? 400 : 400}
			title={m.ai_failed_to_load_traces_title()}
			description={error}
			onBack={createSmartBackHandler({ fallbackPath: resolve('/ai-traces') })}
			backLabel={m.ai_back_to_traces()}
			onRetry={() => loadData(false)}
		/>
	{:else}
		<PageHeader
			title={decodeURIComponent(data.traceName)}
			subtitle={m.ai_trace_instances_subtitle()}
			onBack={createSmartBackHandler({ fallbackPath: resolve('/ai-traces') })}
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

		{#if stats}
			<StatRow columns={5}>
				<StatTile label={m.ai_stat_avg_duration()} value={formatDurationMs(stats.avgDuration)} />
				<StatTile
					label={m.ai_stat_median_duration()}
					value={formatDurationMs(stats.medianDuration)}
				/>
				<StatTile label={m.ai_stat_p95_duration()} value={formatDurationMs(stats.p95Duration)} />
				<StatTile label={m.ai_stat_total_cost()} value={formatCost(stats.totalCost)} />
				<StatTile label={m.ai_stat_total_tokens()} value={formatTokens(stats.totalTokens)} />
			</StatRow>
		{:else if loading}
			<div class="flex items-center justify-center py-8">
				<LoadingCircle size="lg" />
			</div>
		{/if}

		<TableContainer>
			<Table.Root>
				{#if loading || traces.length > 0}
					<Table.Header>
						<Table.Row>
							<TracewayTableHeader
								label={m.ai_col_recorded_at()}
								sortField="recorded_at"
								currentSortField={orderBy}
								{sortDirection}
								onSort={(field) => handleSort(field as SortField)}
								class="w-[180px]"
							/>
							<TracewayTableHeader
								label={m.ai_col_duration()}
								sortField="duration"
								currentSortField={orderBy}
								{sortDirection}
								onSort={(field) => handleSort(field as SortField)}
								class="w-[100px]"
							/>
							<TracewayTableHeader label={m.ai_col_model()} class="w-[200px]" />
							<TracewayTableHeader label={m.ai_col_tokens_in()} class="w-[90px]" />
							<TracewayTableHeader label={m.ai_col_tokens_out()} class="w-[90px]" />
							<TracewayTableHeader
								label={m.ai_col_cost()}
								sortField="total_cost"
								currentSortField={orderBy}
								{sortDirection}
								onSort={(field) => handleSort(field as SortField)}
								class="w-[90px]"
							/>
							<TracewayTableHeader label={m.ai_col_provider()} class="w-[100px]" />
						</Table.Row>
					</Table.Header>
				{/if}
				<Table.Body>
					{#if loading}
						<Table.Row>
							<Table.Cell colspan={7} class="h-48">
								<div class="flex h-full items-center justify-center">
									<LoadingCircle size="xlg" />
								</div>
							</Table.Cell>
						</Table.Row>
					{:else if traces.length === 0}
						<TableEmptyState colspan={7} message={m.ai_trace_instances_empty()} />
					{:else}
						{#each traces as trace, __index (__index)}
							<Table.Row
								class="cursor-pointer"
								onclick={createRowClickHandler(
									`/ai-traces/${encodeURIComponent(decodeURIComponent(data.traceName))}/${trace.id}?t=${encodeURIComponent(trace.recordedAt)}`,
									'preset',
									'from',
									'to'
								)}
							>
								<Table.Cell class="text-muted-foreground">
									{formatDateTime(trace.recordedAt, { timezone })}
								</Table.Cell>
								<Table.Cell class="font-mono text-sm">
									{formatDuration(trace.duration)}
								</Table.Cell>
								<Table.Cell class="font-mono text-sm">
									{trace.model || '-'}
								</Table.Cell>
								<Table.Cell class="font-mono text-sm tabular-nums">
									{trace.inputTokens.toLocaleString()}
								</Table.Cell>
								<Table.Cell class="font-mono text-sm tabular-nums">
									{trace.outputTokens.toLocaleString()}
								</Table.Cell>
								<Table.Cell class="font-mono text-sm tabular-nums">
									{formatCost(trace.totalCost)}
								</Table.Cell>
								<Table.Cell class="font-mono text-sm text-muted-foreground">
									{trace.provider || '-'}
								</Table.Cell>
							</Table.Row>
						{/each}
					{/if}
				</Table.Body>
			</Table.Root>
		</TableContainer>

		<PaginationFooter
			currentPage={page}
			{totalPages}
			{pageSize}
			totalItems={total}
			onPageChange={handlePageChange}
			onPageSizeChange={handlePageSizeChange}
			{loading}
			itemLabel={m.ai_item_trace()}
		/>
	{/if}
</div>
