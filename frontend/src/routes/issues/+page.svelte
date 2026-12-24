<script lang="ts">
	import { getErrorMessage } from '$lib/utils/errors';
	import { onMount, onDestroy } from 'svelte';
	import { SvelteSet } from 'svelte/reactivity';
	import { browser } from '$app/environment';
	import { createRowClickHandler } from '$lib/utils/navigation';
	import { api } from '$lib/api';
	import * as Table from '$lib/components/ui/table';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import { Checkbox } from '$lib/components/ui/checkbox';
	import { projectsState } from '$lib/state/projects.svelte';
	import { getTimezone } from '$lib/state/timezone.svelte';
	import IssueTrendChart from '$lib/components/issue-trend-chart.svelte';
	import Archive from '@lucide/svelte/icons/archive';
	import { toast } from 'svelte-sonner';
	import ArchiveConfirmationDialog from '$lib/components/archive-confirmation-dialog.svelte';
	import { TracewayTableHeader } from '$lib/components/ui/traceway-table-header';
	import { TableEmptyState } from '$lib/components/ui/table-empty-state';
	import HolidayArt from '$lib/components/holiday-art.svelte';
	import { PaginationFooter } from '$lib/components/ui/pagination-footer';
	import { TimeRangePicker } from '$lib/components/ui/time-range-picker';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import BulkActionsBar from '$lib/components/traceway/bulk-actions-bar.svelte';
	import TableContainer from '$lib/components/traceway/table-container.svelte';
	import {
		FilterBar,
		type FilterApply,
		type FilterField,
		describeTimeRange,
		issueTypeField
	} from '$lib/components/traceway/filter-bar';
	import { CalendarDate } from '@internationalized/date';
	import {
		parseTimeRangeFromUrl,
		getResolvedTimeRange,
		getTimeRangeFromPreset,
		dateToCalendarDate,
		dateToTimeString,
		updateUrl
	} from '$lib/utils/url-params';
	import { calendarDateTimeToLuxon, toUTCISO, formatDateTime } from '$lib/utils/formatters';
	import {
		getSortState,
		setSortState,
		handleSortClick,
		type SortDirection
	} from '$lib/utils/sort-storage';
	import Button from '$lib/components/ui/button/button.svelte';
	import * as m from '$lib/paraglide/messages';

	const timezone = $derived(getTimezone());
	const initialTimezone = getTimezone();

	// Sort state (persisted to localStorage)
	const SORT_STORAGE_KEY = 'issues';
	const initialSort = getSortState(SORT_STORAGE_KEY, { field: 'last_seen', direction: 'desc' });
	let sortField = $state(initialSort.field);
	let sortDirection = $state<SortDirection>(initialSort.direction);

	type ExceptionTrendPoint = {
		timestamp: string;
		count: number;
	};

	type ExceptionGroup = {
		exceptionHash: string;
		stackTrace: string;
		lastSeen: string;
		firstSeen: string;
		count: number;
		hourlyTrend: ExceptionTrendPoint[];
	};

	let exceptions = $state<ExceptionGroup[]>([]);
	let loading = $state(true);
	let error = $state('');
	let archiving = $state(false);
	let showArchiveDialog = $state(false);

	// Pagination State
	let page = $state(1);
	let pageSize = $state(20);
	let total = $state(0);
	let totalPages = $state(0);

	// Selection State
	let selectedHashes = $state<Set<string>>(new Set());

	// Derived selection states
	const selectedCount = $derived(selectedHashes.size);
	const allSelected = $derived(exceptions.length > 0 && selectedHashes.size === exceptions.length);
	const someSelected = $derived(selectedHashes.size > 0 && selectedHashes.size < exceptions.length);

	// Parse URL params on init
	function parseIssuesUrlParams() {
		if (!browser) return { preset: '24h', from: null, to: null, search: '', searchType: 'all' };
		const params = new URLSearchParams(window.location.search);
		const timeParams = parseTimeRangeFromUrl(timezone, '24h');
		return {
			...timeParams,
			search: params.get('search') || '',
			searchType: params.get('searchType') || 'all'
		};
	}

	const initialUrlParams = parseIssuesUrlParams();
	const initialRange = getResolvedTimeRange(initialUrlParams, initialTimezone);

	// Time range state
	let selectedPreset = $state<string | null>(initialUrlParams.preset);
	let fromDate = $state<CalendarDate>(dateToCalendarDate(initialRange.from, initialTimezone));
	let toDate = $state<CalendarDate>(dateToCalendarDate(initialRange.to, initialTimezone));
	let fromTime = $state(dateToTimeString(initialRange.from, initialTimezone));
	let toTime = $state(dateToTimeString(initialRange.to, initialTimezone));

	let searchQuery = $state(initialUrlParams.search);
	let searchType = $state(initialUrlParams.searchType);

	const filterFields: FilterField[] = [issueTypeField()];
	const filterValues = $derived({ searchType });
	const timeRangeLabel = $derived(describeTimeRange(selectedPreset));

	// Helper functions for date/time conversion
	function getFromDateTimeUTC(): string {
		const [hour, minute] = fromTime.split(':').map(Number);
		const luxonDt = calendarDateTimeToLuxon(
			{ year: fromDate.year, month: fromDate.month, day: fromDate.day, hour, minute },
			timezone
		);
		return toUTCISO(luxonDt);
	}

	function getToDateTimeUTC(): string {
		const [hour, minute] = toTime.split(':').map(Number);
		const luxonDt = calendarDateTimeToLuxon(
			{ year: toDate.year, month: toDate.month, day: toDate.day, hour, minute },
			timezone
		).endOf('minute');
		return toUTCISO(luxonDt);
	}

	function updateIssuesUrl(pushToHistory = true) {
		const params: Record<string, string | null | undefined> = {};
		if (selectedPreset) {
			params.preset = selectedPreset;
		} else {
			params.from = getFromDateTimeUTC();
			params.to = getToDateTimeUTC();
		}
		if (searchQuery.trim()) params.search = searchQuery.trim();
		if (searchType !== 'all') params.searchType = searchType;
		updateUrl(params, { pushToHistory });
	}

	async function loadData(pushToHistory = true) {
		loading = true;
		error = '';

		if (selectedPreset) {
			const range = getTimeRangeFromPreset(selectedPreset, timezone);
			fromDate = dateToCalendarDate(range.from, timezone);
			toDate = dateToCalendarDate(range.to, timezone);
			fromTime = dateToTimeString(range.from, timezone);
			toTime = dateToTimeString(range.to, timezone);
		}

		updateIssuesUrl(pushToHistory);

		try {
			// Build orderBy with direction suffix for backend
			const orderBy = sortDirection === 'asc' ? `${sortField}_asc` : sortField;

			const requestBody = {
				fromDate: getFromDateTimeUTC(),
				toDate: getToDateTimeUTC(),
				orderBy,
				pagination: {
					page: page,
					pageSize: pageSize
				},
				search: searchQuery.trim(),
				searchType: searchType,
				includeArchived: false
			};

			const response = await api.post('/exception-stack-traces', requestBody, {
				projectId: projectsState.currentProjectId ?? undefined
			});

			exceptions = response.data || [];
			total = response.pagination.total;
			totalPages = response.pagination.totalPages;

			// Clear selection when data changes
			selectedHashes = new Set();
		} catch (e) {
			console.error(e);
			error = getErrorMessage(e) || m.issues_error_load_data();
		} finally {
			loading = false;
		}
	}

	function handlePageChange(newPage: number) {
		if (newPage >= 1 && newPage <= totalPages) {
			page = newPage;
			loadData(true);
		}
	}

	function handlePageSizeChange(newPageSize: number) {
		pageSize = newPageSize;
		page = 1;
		loadData(true);
	}

	function handleTimeRangeChange(
		from: { date: CalendarDate; time: string },
		to: { date: CalendarDate; time: string },
		preset: string | null
	) {
		fromDate = from.date;
		toDate = to.date;
		fromTime = from.time;
		toTime = to.time;
		selectedPreset = preset;
		page = 1;
		loadData(true);
	}

	function handleFilterApply(next: FilterApply) {
		searchQuery = next.search;
		searchType = next.values.searchType || 'all';
		page = 1;
		loadData(true);
	}

	function handleSort(field: string) {
		const newSort = handleSortClick(field, sortField, sortDirection);
		sortField = newSort.field;
		sortDirection = newSort.direction;
		setSortState(SORT_STORAGE_KEY, newSort);
		page = 1;
		loadData(true);
	}

	function handlePopState() {
		const urlParams = parseIssuesUrlParams();
		const range = getResolvedTimeRange(urlParams, timezone);
		selectedPreset = urlParams.preset;
		fromDate = dateToCalendarDate(range.from, timezone);
		toDate = dateToCalendarDate(range.to, timezone);
		fromTime = dateToTimeString(range.from, timezone);
		toTime = dateToTimeString(range.to, timezone);
		searchQuery = urlParams.search;
		searchType = urlParams.searchType;
		page = 1;
		loadData(false);
	}

	// Selection handlers
	function toggleSelectAll() {
		if (allSelected) {
			selectedHashes = new Set();
		} else {
			selectedHashes = new Set(exceptions.map((e) => e.exceptionHash));
		}
	}

	function toggleSelect(hash: string) {
		const newSet = new SvelteSet(selectedHashes);
		if (newSet.has(hash)) {
			newSet.delete(hash);
		} else {
			newSet.add(hash);
		}
		selectedHashes = newSet;
	}

	function isSelected(hash: string): boolean {
		return selectedHashes.has(hash);
	}

	// Archive handler
	async function archiveSelected(resolvePages: boolean) {
		if (selectedHashes.size === 0) return;

		archiving = true;
		try {
			await api.post(
				'/exception-stack-traces/archive',
				{
					hashes: Array.from(selectedHashes),
					resolvePages
				},
				{ projectId: projectsState.currentProjectId ?? undefined }
			);

			toast.success(
				selectedHashes.size > 1 ? m.issues_toast_archived_many() : m.issues_toast_archived_one()
			);
			selectedHashes = new Set();
			await loadData();
		} catch (e) {
			console.error('Archive failed:', e);
			error = getErrorMessage(e) || m.issues_error_archive();
			throw e;
		} finally {
			archiving = false;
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
	<PageHeader title={m.issues_title()}>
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

	<FilterBar
		saved="issues"
		search={searchQuery}
		searchPlaceholder={m.issues_search_placeholder()}
		fields={filterFields}
		values={filterValues}
		onApply={handleFilterApply}
		disabled={loading}
		noun={m.issues_filter_noun()}
		rangeLabel={timeRangeLabel}
	>
		{#if selectedCount > 0}
			<BulkActionsBar
				count={selectedCount}
				itemLabel={m.issues_item_label()}
				onClear={() => (selectedHashes = new Set())}
			>
				<Button
					variant="outline"
					size="sm"
					onclick={() => (showArchiveDialog = true)}
					disabled={archiving}
				>
					<Archive class="mr-2 h-4 w-4" />
					{m.issues_archive()}
				</Button>
			</BulkActionsBar>
		{/if}

		<TableContainer>
			<Table.Root>
				{#if loading}
					<Table.Body>
						<Table.Row>
							<Table.Cell colspan={5} class="h-48">
								<div class="flex h-full items-center justify-center">
									<LoadingCircle size="xlg" />
								</div>
							</Table.Cell>
						</Table.Row>
					</Table.Body>
				{:else if error}
					<Table.Body>
						<Table.Row>
							<Table.Cell colspan={5} class="h-24 text-center text-red-500">
								{error}
							</Table.Cell>
						</Table.Row>
					</Table.Body>
				{:else if exceptions.length === 0}
					<Table.Body>
						<TableEmptyState colspan={5} message={m.issues_empty()}>
							<HolidayArt name="midnight-globe" class="mx-auto mb-2 size-20" />
						</TableEmptyState>
					</Table.Body>
				{:else}
					<Table.Header>
						<Table.Row>
							<Table.Head class="w-[40px] pl-4">
								<Checkbox
									checked={allSelected ? true : someSelected ? 'indeterminate' : false}
									onCheckedChange={toggleSelectAll}
									aria-label={m.issues_select_all()}
								/>
							</Table.Head>
							<TracewayTableHeader
								label={m.issues_col_issue()}
								tooltip={m.issues_col_issue_tooltip()}
							/>
							<TracewayTableHeader
								label={m.issues_col_trend()}
								tooltip={m.issues_col_trend_tooltip()}
								class="w-[190px]"
							/>
							<TracewayTableHeader
								label={m.issues_col_events()}
								tooltip={m.issues_col_events_tooltip()}
								align="right"
								class="w-[80px]"
								sortField="count"
								currentSortField={sortField}
								{sortDirection}
								onSort={handleSort}
							/>
							<TracewayTableHeader
								label={m.issues_col_last_seen()}
								tooltip={m.issues_col_last_seen_tooltip()}
								class="w-[180px]"
								sortField="last_seen"
								currentSortField={sortField}
								{sortDirection}
								onSort={handleSort}
							/>
						</Table.Row>
					</Table.Header>
					<Table.Body>
						{#each exceptions as exception (exception.exceptionHash)}
							<Table.Row
								class="group cursor-pointer"
								data-state={isSelected(exception.exceptionHash) ? 'selected' : undefined}
							>
								<Table.Cell class="pl-4" onclick={(e) => e.stopPropagation()}>
									<Checkbox
										checked={isSelected(exception.exceptionHash)}
										onCheckedChange={() => toggleSelect(exception.exceptionHash)}
										aria-label={m.issues_select_row()}
									/>
								</Table.Cell>
								{@const firstLine = exception.stackTrace.split('\n')[0]}
								{@const colonIndex = firstLine.indexOf(':')}
								{@const errorType = colonIndex > 0 ? firstLine.slice(0, colonIndex) : firstLine}
								{@const errorMessage = colonIndex > 0 ? firstLine.slice(colonIndex + 1).trim() : ''}
								<Table.Cell
									class="max-w-[520px] py-3"
									onclick={createRowClickHandler(
										`/issues/${exception.exceptionHash}`,
										'preset',
										'from',
										'to'
									)}
								>
									<div class="min-w-0">
										<div
											class="truncate text-[15px]/6 font-semibold text-foreground group-hover:text-primary dark:group-hover:text-blue-300"
										>
											{errorType}
										</div>
										{#if errorMessage}
											<div class="truncate text-sm text-muted-foreground">{errorMessage}</div>
										{/if}
									</div>
								</Table.Cell>
								<Table.Cell
									onclick={createRowClickHandler(
										`/issues/${exception.exceptionHash}`,
										'preset',
										'from',
										'to'
									)}
								>
									<IssueTrendChart trend={exception.hourlyTrend || []} />
								</Table.Cell>
								<Table.Cell
									class="text-right text-[15px] font-semibold tabular-nums"
									onclick={createRowClickHandler(
										`/issues/${exception.exceptionHash}`,
										'preset',
										'from',
										'to'
									)}
								>
									{exception.count.toLocaleString()}
								</Table.Cell>
								<Table.Cell
									class="text-muted-foreground tabular-nums"
									onclick={createRowClickHandler(
										`/issues/${exception.exceptionHash}`,
										'preset',
										'from',
										'to'
									)}
								>
									{formatDateTime(exception.lastSeen, { timezone })}
								</Table.Cell>
							</Table.Row>
						{/each}
					</Table.Body>
				{/if}
			</Table.Root>
		</TableContainer>

		<!-- Pagination Footer -->
		<PaginationFooter
			currentPage={page}
			{totalPages}
			{pageSize}
			totalItems={total}
			onPageChange={handlePageChange}
			onPageSizeChange={handlePageSizeChange}
			{loading}
			itemLabel={m.issues_item_label()}
		/>
	</FilterBar>
</div>

<ArchiveConfirmationDialog
	open={showArchiveDialog}
	onOpenChange={(open) => (showArchiveDialog = open)}
	count={selectedCount}
	hashes={Array.from(selectedHashes)}
	onConfirm={archiveSelected}
/>
