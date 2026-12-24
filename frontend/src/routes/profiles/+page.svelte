<script lang="ts">
	import { getErrorMessage } from '$lib/utils/errors';
	import * as m from '$lib/paraglide/messages';
	import { onMount, onDestroy } from 'svelte';
	import { api } from '$lib/api';
	import { formatRelativeTimeAgo, toUTCISO, calendarDateTimeToLuxon } from '$lib/utils/formatters';
	import { formatValue, humanizeType } from '$lib/utils/profile-format';
	import { getTimezone } from '$lib/state/timezone.svelte';
	import * as Table from '$lib/components/ui/table';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import { TracewayTableHeader } from '$lib/components/ui/traceway-table-header';
	import { TableEmptyState } from '$lib/components/ui/table-empty-state';
	import { PaginationFooter } from '$lib/components/ui/pagination-footer';
	import { TimeRangePicker } from '$lib/components/ui/time-range-picker';
	import { CalendarDate } from '@internationalized/date';
	import { projectsState } from '$lib/state/projects.svelte';
	import { createRowClickHandler } from '$lib/utils/navigation';
	import { resolve } from '$app/paths';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import TableContainer from '$lib/components/traceway/table-container.svelte';
	import { FilterBar, type FilterApply } from '$lib/components/traceway/filter-bar';
	import ExperimentalBanner from '$lib/components/profiles/experimental-banner.svelte';
	import {
		getTimeRangeFromPreset,
		dateToCalendarDate,
		dateToTimeString,
		parseTimeRangeFromUrl,
		getResolvedTimeRange,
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

	type ProfileGroup = {
		serviceName: string;
		type: string;
		unit: string;
		isGauge: boolean;
		profileCount: number;
		sampleCount: number;
		totalValue: number;
		lastSeen: string;
		sparkline?: number[];
	};

	type SortField = 'profile_count' | 'sample_count' | 'total_value' | 'last_seen';

	let groups = $state<ProfileGroup[]>([]);
	let loading = $state(true);
	let error = $state('');

	let page = $state(1);
	let pageSize = $state(50);
	let total = $state(0);
	let totalPages = $state(0);
	let search = $state('');

	function handleFilterApply(next: FilterApply) {
		search = next.search;
		page = 1;
		loadData(false);
	}

	function sparkPath(values: number[]): string {
		if (!values || values.length < 2) return '';
		const max = Math.max(...values, 1);
		const step = 100 / (values.length - 1);
		return values
			.map(
				(v, i) =>
					`${i === 0 ? 'M' : 'L'} ${(i * step).toFixed(1)} ${(16 - (v / max) * 15).toFixed(1)}`
			)
			.join(' ');
	}

	const initialUrlParams = parseTimeRangeFromUrl(initialTimezone);
	const initialRange = getResolvedTimeRange(initialUrlParams, initialTimezone);

	let selectedPreset = $state<string | null>(initialUrlParams.preset);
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

	function handlePopState() {
		const urlParams = parseTimeRangeFromUrl(timezone);
		const range = getResolvedTimeRange(urlParams, timezone);

		selectedPreset = urlParams.preset;
		fromDate = dateToCalendarDate(range.from, timezone);
		fromTime = dateToTimeString(range.from, timezone);
		toDate = dateToCalendarDate(range.to, timezone);
		toTime = dateToTimeString(range.to, timezone);

		page = 1;
		loadData(false);
	}

	const SORT_STORAGE_KEY = 'profiles';
	const initialSort = getSortState(SORT_STORAGE_KEY, { field: 'total_value', direction: 'desc' });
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
		loadData(true);
	}

	function formatCount(count: number): string {
		if (count >= 1_000_000) return `${(count / 1_000_000).toFixed(1)}m`;
		if (count >= 1_000) return `${(count / 1_000).toFixed(1)}k`;
		return count.toLocaleString();
	}

	function typeLabel(type: string): string {
		return humanizeType(type);
	}

	function detailHref(group: ProfileGroup): string {
		return `${resolve(`/profiles/${encodeURIComponent(group.serviceName)}`)}?type=${encodeURIComponent(group.type)}`;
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

		updateTimeRangeUrl(pushToHistory);

		try {
			const requestBody = {
				fromDate: getFromDateTimeUTC(),
				toDate: getToDateTimeUTC(),
				orderBy,
				sortDirection,
				search,
				pagination: { page, pageSize }
			};

			const response = await api.post('/profiles/grouped', requestBody, {
				projectId: projectsState.currentProjectId ?? undefined
			});

			groups = response.data || [];
			total = response.pagination.total;
			totalPages = response.pagination.totalPages;
		} catch (e) {
			console.error(e);
			error = getErrorMessage(e) || m.profiles_failed_to_load_data();
		} finally {
			loading = false;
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
	<PageHeader title={m.profiles_title()}>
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

	<FilterBar
		saved="profiles"
		{search}
		searchPlaceholder={m.profiles_search_placeholder()}
		onApply={handleFilterApply}
		disabled={loading}
	>
		<TableContainer>
			<Table.Root>
				{#if loading}
					<Table.Body>
						<Table.Row>
							<Table.Cell colspan={7} class="h-48">
								<div class="flex h-full items-center justify-center">
									<LoadingCircle size="xlg" />
								</div>
							</Table.Cell>
						</Table.Row>
					</Table.Body>
				{:else if error}
					<Table.Body>
						<Table.Row>
							<Table.Cell colspan={7} class="h-24 text-center text-red-500">{error}</Table.Cell>
						</Table.Row>
					</Table.Body>
				{:else if groups.length === 0}
					<Table.Body>
						<TableEmptyState colspan={7} message={m.profiles_empty()} />
					</Table.Body>
				{:else}
					<Table.Header>
						<Table.Row>
							<TracewayTableHeader
								label={m.profiles_col_service()}
								tooltip={m.profiles_col_service_tooltip()}
							/>
							<TracewayTableHeader
								label={m.profiles_col_type()}
								tooltip={m.profiles_col_type_tooltip()}
							/>
							<TracewayTableHeader
								label={m.profiles_title()}
								tooltip={m.profiles_col_profiles_tooltip()}
								sortField="profile_count"
								currentSortField={orderBy}
								{sortDirection}
								onSort={(field) => handleSort(field as SortField)}
								class="w-[110px]"
							/>
							<TracewayTableHeader
								label={m.profiles_col_samples()}
								tooltip={m.profiles_col_samples_tooltip()}
								sortField="sample_count"
								currentSortField={orderBy}
								{sortDirection}
								onSort={(field) => handleSort(field as SortField)}
								class="w-[110px]"
							/>
							<TracewayTableHeader
								label={m.profiles_col_total()}
								tooltip={m.profiles_col_total_tooltip()}
								sortField="total_value"
								currentSortField={orderBy}
								{sortDirection}
								onSort={(field) => handleSort(field as SortField)}
								class="w-[120px]"
							/>
							<TracewayTableHeader
								label={m.profiles_col_trend()}
								tooltip={m.profiles_col_trend_tooltip()}
								class="w-[120px]"
							/>
							<TracewayTableHeader
								label={m.profiles_col_last_seen()}
								tooltip={m.profiles_col_last_seen_tooltip()}
								sortField="last_seen"
								currentSortField={orderBy}
								{sortDirection}
								onSort={(field) => handleSort(field as SortField)}
								class="w-[110px]"
							/>
						</Table.Row>
					</Table.Header>
					<Table.Body>
						{#each groups as group (group.serviceName + '::' + group.type)}
							<Table.Row
								class="cursor-pointer"
								onclick={createRowClickHandler(detailHref(group), 'preset', 'from', 'to')}
							>
								<Table.Cell class="font-mono text-sm">{group.serviceName}</Table.Cell>
								<Table.Cell class="text-sm">{typeLabel(group.type)}</Table.Cell>
								<Table.Cell class="tabular-nums">{formatCount(group.profileCount)}</Table.Cell>
								<Table.Cell class="tabular-nums">{formatCount(group.sampleCount)}</Table.Cell>
								<Table.Cell class="font-mono text-sm tabular-nums">
									{formatValue(group.unit, group.totalValue)}
								</Table.Cell>
								<Table.Cell>
									{#if group.sparkline && group.sparkline.length > 1}
										<svg
											viewBox="0 0 100 16"
											preserveAspectRatio="none"
											class="h-5 w-24 text-primary"
										>
											<path
												d={sparkPath(group.sparkline)}
												fill="none"
												stroke="currentColor"
												stroke-width="1.5"
												vector-effect="non-scaling-stroke"
											/>
										</svg>
									{:else}
										<span class="text-xs text-muted-foreground">—</span>
									{/if}
								</Table.Cell>
								<Table.Cell class="text-sm text-muted-foreground">
									{formatRelativeTimeAgo(group.lastSeen, timezone)}
								</Table.Cell>
							</Table.Row>
						{/each}
					</Table.Body>
				{/if}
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
			itemLabel={m.profiles_item_profile()}
		/>
	</FilterBar>
</div>
