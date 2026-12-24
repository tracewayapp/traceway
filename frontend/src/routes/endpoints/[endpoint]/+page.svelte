<script lang="ts">
	import { fetchSuggestions } from '$lib/components/traceway/filter-bar/requests';
	import type { Suggestions } from '$lib/components/traceway/filter-bar/query';
	import { getErrorMessage, getErrorStatus } from '$lib/utils/errors';
	import { onMount, onDestroy, untrack } from 'svelte';
	import { SvelteURLSearchParams } from 'svelte/reactivity';
	import { api } from '$lib/api';
	import {
		formatDuration,
		formatDurationMs,
		getStatusColor,
		formatDateTime,
		parseISO,
		toUTCISO,
		calendarDateTimeToLuxon
	} from '$lib/utils/formatters';
	import { getTimezone } from '$lib/state/timezone.svelte';
	import * as Table from '$lib/components/ui/table';
	import { Button } from '$lib/components/ui/button';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import { TimeRangePicker } from '$lib/components/ui/time-range-picker';
	import {
		FilterBar,
		type FilterApply,
		describeTimeRange,
		attributeConfig,
		storedValueRules
	} from '$lib/components/traceway/filter-bar';
	import { Check, Snail } from '@lucide/svelte';
	import { TracewayTableHeader } from '$lib/components/ui/traceway-table-header';
	import { TableEmptyState } from '$lib/components/ui/table-empty-state';
	import { CalendarDate } from '@internationalized/date';
	import { ErrorDisplay } from '$lib/components/ui/error-display';
	import { projectsState } from '$lib/state/projects.svelte';
	import { isHealthcheckEndpoint } from '$lib/utils/healthcheck';
	import AttributesDisplay from '$lib/components/attributes-display.svelte';
	import { createRowClickHandler } from '$lib/utils/navigation';
	import { gotoHref } from '$lib/utils/navigation';
	import PaginationFooter from '$lib/components/ui/pagination-footer/pagination-footer.svelte';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import StatRow from '$lib/components/traceway/stat-row.svelte';
	import StatTile from '$lib/components/traceway/stat-tile.svelte';
	import TableContainer from '$lib/components/traceway/table-container.svelte';
	import FormField from '$lib/components/traceway/form-field.svelte';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import { Input } from '$lib/components/ui/input';
	import * as AlertDialog from '$lib/components/ui/alert-dialog';
	import * as Tooltip from '$lib/components/ui/tooltip';
	import { Badge } from '$lib/components/ui/badge';
	import { toast } from 'svelte-sonner';
	import {
		presetMinutes,
		getTimeRangeFromPreset,
		parseTimeRangeFromUrl,
		getResolvedTimeRange,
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
	import {
		formatAttributeFilter,
		parseAttributeFilter,
		type AttributeFilter
	} from '$lib/utils/attribute-filters';
	import * as m from '$lib/paraglide/messages';

	const timezone = $derived(getTimezone());
	const initialTimezone = getTimezone();

	type EndpointInstance = {
		id: string;
		endpoint: string;
		duration: number;
		recordedAt: string;
		statusCode: number;
		bodySize: number;
		clientIP: string;
		attributes: Record<string, string> | null;
		serverName: string;
		appVersion: string;
	};

	type EndpointStats = {
		count: number;
		avgDuration: number;
		medianDuration: number;
		p95Duration: number;
		p99Duration: number;
		apdex: number;
		errorRate: number;
		throughput: number;
		isStream?: boolean;
	};

	type SortField = 'recorded_at' | 'duration' | 'status_code' | 'body_size';

	let { data } = $props();

	let transactions = $state<EndpointInstance[]>([]);
	let stats = $state<EndpointStats | null>(null);
	let loading = $state(true);
	let error = $state('');
	let notFound = $state(false);
	let errorStatus = $state<number>(0);

	// Pagination State
	let page = $state(1);
	let pageSize = $state(50);
	let total = $state(0);
	let totalPages = $state(0);

	// Initialize from URL params (from page data)
	function getInitialRange(): { preset: string | null; from: Date; to: Date } {
		// If preset is provided, use it
		if (data.preset && presetMinutes[data.preset]) {
			const range = getTimeRangeFromPreset(data.preset, timezone);
			return { preset: data.preset, from: range.from, to: range.to };
		}

		// If custom from/to provided
		if (data.from && data.to) {
			const fromDt = parseISO(data.from, timezone);
			const toDt = parseISO(data.to, timezone);
			if (fromDt.isValid && toDt.isValid) {
				return { preset: null, from: fromDt.toJSDate(), to: toDt.toJSDate() };
			}
		}

		// Default to 24h preset
		const range = getTimeRangeFromPreset('24h', timezone);
		return { preset: '24h', from: range.from, to: range.to };
	}

	const initialRange = getInitialRange();

	// Date Range State
	let selectedPreset = $state<string | null>(initialRange.preset);
	let fromDate = $state<CalendarDate>(dateToCalendarDate(initialRange.from, initialTimezone));
	let toDate = $state<CalendarDate>(dateToCalendarDate(initialRange.to, initialTimezone));
	let fromTime = $state(dateToTimeString(initialRange.from, initialTimezone));
	let toTime = $state(dateToTimeString(initialRange.to, initialTimezone));

	function parseFilterUrlParams() {
		const params = new URLSearchParams(window.location.search);
		const attrs: AttributeFilter[] = [];
		for (const raw of params.getAll('attr')) {
			const parsed = parseAttributeFilter(raw);
			// The request search matches values only; it has no existence filter.
			if (parsed && !parsed.exists) attrs.push(parsed);
		}
		return { search: params.get('search') ?? '', attributeFilters: attrs };
	}

	let searchQuery = $state('');
	let attributeFilters = $state<AttributeFilter[]>([]);
	const attributeRules = $derived(
		storedValueRules('user.id', 'u_42', m.endpoints_traces_filter_noun())
	);

	const suggest: Suggestions = (next, target, signal) =>
		fetchSuggestions(
			`/endpoints/endpoint?endpoint=${encodeURIComponent(data.endpoint)}`,
			{
				fromDate: getFromDateTimeUTC(),
				toDate: getToDateTimeUTC(),
				search: next.search,
				attributeFilters: next.attributes
			},
			target,
			signal
		);
	function handleFilterApply(next: FilterApply) {
		searchQuery = next.search;
		attributeFilters = next.attributes;
		page = 1;
		loadData(true);
	}

	const timeRangeLabel = $derived(describeTimeRange(selectedPreset));

	function updateEndpointUrl(pushToHistory = true) {
		updateUrl(
			{
				preset: selectedPreset || null,
				from: selectedPreset ? null : getFromDateTimeUTC(),
				to: selectedPreset ? null : getToDateTimeUTC(),
				search: searchQuery.trim() || null,
				attr: attributeFilters.map(formatAttributeFilter)
			},
			{ pushToHistory }
		);
	}

	// Sorting State - persisted to localStorage
	const SORT_STORAGE_KEY = 'endpoint_detail';
	const initialSort = getSortState(SORT_STORAGE_KEY, { field: 'recorded_at', direction: 'desc' });
	let orderBy = $state<SortField>(initialSort.field as SortField);
	let sortDirection = $state<SortDirection>(initialSort.direction);

	// Slow endpoint state
	let offsetMs = $state<number>(0);
	let reason = $state('');
	let showSlowDialog = $state(false);
	let slowLoading = $state(false);
	let slowError = $state('');
	let offsetInput = $state('');
	let reasonInput = $state('');

	// Combine date and time into UTC ISO datetime string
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

	function goBackToEndpoints(event: MouseEvent) {
		const params = new SvelteURLSearchParams();
		if (selectedPreset) {
			params.set('preset', selectedPreset);
		} else {
			params.set('from', getFromDateTimeUTC());
			params.set('to', getToDateTimeUTC());
		}
		const href = '/endpoints?' + params.toString();
		if (event.ctrlKey || event.metaKey) {
			window.open(href, '_blank');
		} else {
			gotoHref(href);
		}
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

	function formatBytes(bytes: number): string {
		if (bytes < 1024) {
			return `${bytes} B`;
		} else if (bytes < 1024 * 1024) {
			return `${(bytes / 1024).toFixed(1)} KB`;
		} else {
			return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
		}
	}

	let loadSequence = 0;

	async function loadData(pushToHistory = true) {
		const sequence = ++loadSequence;
		loading = true;
		error = '';
		notFound = false;
		errorStatus = 0;

		if (selectedPreset) {
			const range = getTimeRangeFromPreset(selectedPreset, timezone);
			fromDate = dateToCalendarDate(range.from, timezone);
			toDate = dateToCalendarDate(range.to, timezone);
			fromTime = dateToTimeString(range.from, timezone);
			toTime = dateToTimeString(range.to, timezone);
		}

		updateEndpointUrl(pushToHistory);

		try {
			const requestBody = {
				fromDate: getFromDateTimeUTC(),
				toDate: getToDateTimeUTC(),
				orderBy: orderBy,
				sortDirection: sortDirection,
				search: searchQuery.trim(),
				attributeFilters,
				pagination: {
					page: page,
					pageSize: pageSize
				}
			};

			const response = await api.post(
				`/endpoints/endpoint?endpoint=${encodeURIComponent(data.endpoint)}`,
				requestBody,
				{ projectId: projectsState.currentProjectId ?? undefined }
			);

			if (sequence !== loadSequence) return;
			transactions = response.data || [];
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
				error = getErrorMessage(e) || m.endpoints_error_load_data();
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
		loadData(false); // Don't push to history for pagination
	}

	function handleSort(field: SortField) {
		const newSort = handleSortClick(field, orderBy, sortDirection);
		orderBy = newSort.field as SortField;
		sortDirection = newSort.direction;
		setSortState(SORT_STORAGE_KEY, newSort);
		page = 1;
		loadData(false);
	}

	let slowSequence = 0;

	async function loadSlowEndpoint() {
		const sequence = ++slowSequence;
		try {
			const response = await api.get(
				`/endpoints/slow?endpoint=${encodeURIComponent(data.endpoint)}`,
				{ projectId: projectsState.currentProjectId ?? undefined }
			);
			if (sequence !== slowSequence) return;
			offsetMs = response.offsetMs ?? 0;
			reason = response.reason ?? '';
		} catch {
			if (sequence !== slowSequence) return;
			offsetMs = 0;
			reason = '';
		}
	}

	async function saveSlowEndpoint() {
		slowLoading = true;
		slowError = '';
		try {
			const value = parseInt(offsetInput) || 0;
			await api.post(
				'/endpoints/slow',
				{
					endpoint: decodeURIComponent(data.endpoint),
					offsetMs: Math.max(0, value),
					reason: reasonInput
				},
				{ projectId: projectsState.currentProjectId ?? undefined }
			);
			offsetMs = Math.max(0, value);
			reason = reasonInput;
			showSlowDialog = false;
			toast.success(m.endpoints_toast_updated_expected_perf(), { position: 'top-center' });
		} catch (e) {
			slowError = getErrorMessage(e) || m.endpoints_error_save();
		} finally {
			slowLoading = false;
		}
	}

	function handlePopState() {
		const urlParams = parseTimeRangeFromUrl(timezone);
		const range = getResolvedTimeRange(urlParams, timezone);
		selectedPreset = urlParams.preset;
		fromDate = dateToCalendarDate(range.from, timezone);
		toDate = dateToCalendarDate(range.to, timezone);
		fromTime = dateToTimeString(range.from, timezone);
		toTime = dateToTimeString(range.to, timezone);
		const filterParams = parseFilterUrlParams();
		searchQuery = filterParams.search;
		attributeFilters = filterParams.attributeFilters;
		page = 1;
		loadData(false);
	}

	onMount(() => {
		window.addEventListener('popstate', handlePopState);
	});

	onDestroy(() => {
		if (typeof window !== 'undefined') {
			window.removeEventListener('popstate', handlePopState);
		}
	});

	$effect(() => {
		void data.endpoint;
		untrack(() => {
			transactions = [];
			stats = null;
			page = 1;
			const range = getInitialRange();
			selectedPreset = range.preset;
			fromDate = dateToCalendarDate(range.from, timezone);
			toDate = dateToCalendarDate(range.to, timezone);
			fromTime = dateToTimeString(range.from, timezone);
			toTime = dateToTimeString(range.to, timezone);
			const filterParams = parseFilterUrlParams();
			searchQuery = filterParams.search;
			attributeFilters = filterParams.attributeFilters;
			loadData(false);
			offsetMs = 0;
			reason = '';
			showSlowDialog = false;
			loadSlowEndpoint();
		});
		return () => {
			loadSequence++;
			slowSequence++;
		};
	});
</script>

<div class="space-y-6">
	{#if notFound}
		<ErrorDisplay
			status={404}
			title={m.endpoints_not_found_title()}
			description={m.endpoints_not_found_description()}
			onBack={goBackToEndpoints}
			backLabel={m.endpoints_back_to_endpoints()}
			onRetry={() => loadData(false)}
			identifier={decodeURIComponent(data.endpoint)}
		/>
	{:else if error && !loading}
		<ErrorDisplay
			status={errorStatus === 400 ? 400 : errorStatus === 422 ? 422 : 400}
			title={m.endpoints_error_load_traces_title()}
			description={error}
			onBack={goBackToEndpoints}
			backLabel={m.endpoints_back_to_endpoints()}
			onRetry={() => loadData(false)}
		/>
	{:else}
		<PageHeader
			title={decodeURIComponent(data.endpoint)}
			subtitle={m.endpoints_detail_subtitle()}
			onBack={goBackToEndpoints}
		>
			{#snippet trailing()}
				{#if stats?.isStream}
					<Tooltip.Root>
						<Tooltip.Trigger>
							<Badge variant="outline" class="font-sans">{m.endpoints_badge_stream()}</Badge>
						</Tooltip.Trigger>
						<Tooltip.Content side="bottom" class="max-w-xs">
							{m.endpoints_stream_detail_tooltip()}
						</Tooltip.Content>
					</Tooltip.Root>
				{/if}
				{#if (projectsState.currentProject?.dropHealthyHealthchecks ?? false) && isHealthcheckEndpoint(decodeURIComponent(data.endpoint), projectsState.currentProject?.healthcheckPaths)}
					<Tooltip.Root>
						<Tooltip.Trigger>
							<Badge variant="outline" class="font-sans">{m.endpoints_badge_healthcheck()}</Badge>
						</Tooltip.Trigger>
						<Tooltip.Content side="bottom" class="max-w-xs">
							{m.endpoints_healthcheck_detail_tooltip()}
						</Tooltip.Content>
					</Tooltip.Root>
				{/if}
			{/snippet}
			{#snippet actions()}
				{#if !stats?.isStream}
					<Button
						variant="outline"
						onclick={() => {
							offsetInput = offsetMs > 0 ? String(offsetMs) : '';
							reasonInput = reason;
							slowError = '';
							showSlowDialog = true;
						}}
					>
						<Snail class="h-4 w-4" />
						{offsetMs > 0
							? m.endpoints_offset_button({ ms: offsetMs })
							: m.endpoints_expected_performance()}
					</Button>
				{/if}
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

		{#if offsetMs > 0 && !stats?.isStream}
			<div
				class="flex items-center gap-2 rounded-md border border-border bg-muted/50 px-4 py-3 text-sm"
			>
				<Snail class="h-4 w-4 shrink-0 text-muted-foreground" />
				<span>
					<span class="font-medium">{m.endpoints_expected_performance_banner()}</span>
					{m.endpoints_expected_performance_applied({ ms: offsetMs })}
					{#if reason}
						{reason}
					{/if}
				</span>
			</div>
		{/if}

		<!-- Endpoint Stats -->
		{#if stats}
			{#if stats.isStream}
				<StatRow columns={3}>
					<StatTile label={m.endpoints_stat_connections()} value={stats.count.toLocaleString()} />
					<StatTile
						label={m.endpoints_stat_error_rate()}
						value={`${stats.errorRate.toFixed(2)} %`}
					/>
					<StatTile
						label={m.endpoints_stat_throughput()}
						value={`${stats.throughput.toFixed(0)} rpm`}
					/>
				</StatRow>
			{:else}
				<StatRow columns={4}>
					<StatTile
						label={m.endpoints_stat_avg_response()}
						value={formatDurationMs(stats.avgDuration)}
					/>
					<StatTile
						label={m.endpoints_stat_median_response()}
						value={formatDurationMs(stats.medianDuration)}
					/>
					<StatTile label={m.endpoints_stat_p95()} value={formatDurationMs(stats.p95Duration)} />
					<StatTile label={m.endpoints_stat_p99()} value={formatDurationMs(stats.p99Duration)} />
					<StatTile label={m.endpoints_stat_apdex()} value={stats.apdex.toFixed(2)} />
					<StatTile
						label={m.endpoints_stat_error_rate()}
						value={`${stats.errorRate.toFixed(2)} %`}
					/>
					<StatTile
						label={m.endpoints_stat_throughput()}
						value={`${stats.throughput.toFixed(0)} rpm`}
					/>
				</StatRow>
			{/if}
		{:else if loading}
			<div class="flex items-center justify-center py-8">
				<LoadingCircle size="lg" />
			</div>
		{/if}

		<FilterBar
			saved="endpoint-traces"
			{suggest}
			search={searchQuery}
			searchPlaceholder={m.endpoints_search_attributes_placeholder()}
			attributes={attributeConfig(attributeFilters, attributeRules)}
			onApply={handleFilterApply}
			disabled={loading}
			noun={m.endpoints_traces_filter_noun()}
			rangeLabel={timeRangeLabel}
		>
			<!-- Traces Table -->
			<TableContainer minWidth="960px" empty={!loading && transactions.length === 0}>
				<Table.Root>
					{#if loading || transactions.length > 0}
						<Table.Header>
							<Table.Row>
								<TracewayTableHeader
									label={m.endpoints_col_recorded_at()}
									sortField="recorded_at"
									currentSortField={orderBy}
									{sortDirection}
									onSort={(field) => handleSort(field as SortField)}
									class="w-[180px]"
								/>
								<TracewayTableHeader
									label={m.endpoints_col_duration()}
									sortField="duration"
									currentSortField={orderBy}
									{sortDirection}
									onSort={(field) => handleSort(field as SortField)}
									class="w-[120px]"
								/>
								<TracewayTableHeader
									label={m.endpoints_col_status()}
									sortField="status_code"
									currentSortField={orderBy}
									{sortDirection}
									onSort={(field) => handleSort(field as SortField)}
									class="w-[100px]"
								/>
								<TracewayTableHeader
									label={m.endpoints_col_body_size()}
									sortField="body_size"
									currentSortField={orderBy}
									{sortDirection}
									onSort={(field) => handleSort(field as SortField)}
									class="w-[100px]"
								/>
								<TracewayTableHeader label={m.endpoints_col_client_ip()} class="w-[140px]" />
								<TracewayTableHeader label={m.endpoints_col_server()} class="w-[120px]" />
								<TracewayTableHeader label={m.endpoints_col_version()} class="w-[100px]" />
								<TracewayTableHeader label={m.endpoints_col_attributes()} />
							</Table.Row>
						</Table.Header>
					{/if}
					<Table.Body>
						{#if loading}
							<Table.Row>
								<Table.Cell colspan={8} class="h-48">
									<div class="flex h-full items-center justify-center">
										<LoadingCircle size="xlg" />
									</div>
								</Table.Cell>
							</Table.Row>
						{:else if transactions.length === 0}
							<TableEmptyState
								colspan={8}
								message={searchQuery.trim() || attributeFilters.length
									? m.endpoints_empty_filtered()
									: m.endpoints_empty_range()}
							/>
						{:else}
							{#each transactions as transaction, __index (__index)}
								<Table.Row
									class="cursor-pointer"
									onclick={createRowClickHandler(
										`/endpoints/${encodeURIComponent(decodeURIComponent(data.endpoint))}/${transaction.id}?t=${encodeURIComponent(transaction.recordedAt)}`,
										'preset',
										'from',
										'to'
									)}
								>
									<Table.Cell class="text-muted-foreground">
										{formatDateTime(transaction.recordedAt, { timezone })}
									</Table.Cell>
									<Table.Cell class="font-mono text-sm">
										{formatDuration(transaction.duration)}
									</Table.Cell>
									<Table.Cell class="font-mono text-sm {getStatusColor(transaction.statusCode)}">
										{transaction.statusCode}
									</Table.Cell>
									<Table.Cell class="font-mono text-sm">
										{formatBytes(transaction.bodySize)}
									</Table.Cell>
									<Table.Cell class="font-mono text-sm text-muted-foreground">
										{transaction.clientIP}
									</Table.Cell>
									<Table.Cell class="font-mono text-sm text-muted-foreground">
										{transaction.serverName || '-'}
									</Table.Cell>
									<Table.Cell class="font-mono text-sm text-muted-foreground">
										{transaction.appVersion || '-'}
									</Table.Cell>
									<Table.Cell>
										<AttributesDisplay attributes={transaction.attributes} />
									</Table.Cell>
								</Table.Row>
							{/each}
						{/if}
					</Table.Body>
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
				itemLabel={m.endpoints_trace_item_label()}
			/>
		</FilterBar>
	{/if}
</div>

<AlertDialog.Root bind:open={showSlowDialog}>
	<AlertDialog.Content interactOutsideBehavior="close">
		<AlertDialog.Header>
			<AlertDialog.Title>{m.endpoints_expected_performance()}</AlertDialog.Title>
			<AlertDialog.Description>
				{m.endpoints_slow_dialog_description()}
			</AlertDialog.Description>
		</AlertDialog.Header>
		<div class="space-y-4">
			<FormField
				label={m.endpoints_slow_offset_label()}
				for="offset-input"
				hint={m.endpoints_slow_offset_hint()}
			>
				<Input
					id="offset-input"
					type="number"
					bind:value={offsetInput}
					placeholder={m.endpoints_slow_offset_placeholder()}
					min="0"
				/>
			</FormField>
			<FormField
				label={m.endpoints_slow_reason_label()}
				for="reason-input"
				hint={m.endpoints_slow_reason_hint()}
			>
				<Input
					id="reason-input"
					type="text"
					bind:value={reasonInput}
					placeholder={m.endpoints_slow_reason_placeholder()}
				/>
			</FormField>
			<ErrorAlert error={slowError} />
		</div>
		<AlertDialog.Footer>
			<Button variant="outline" onclick={() => (showSlowDialog = false)} disabled={slowLoading}
				>{m.endpoints_cancel()}</Button
			>
			<Button onclick={saveSlowEndpoint} disabled={slowLoading}>
				<Check class="mr-2 h-4 w-4" />
				{slowLoading ? m.endpoints_updating() : m.endpoints_update_expected_performance()}
			</Button>
		</AlertDialog.Footer>
	</AlertDialog.Content>
</AlertDialog.Root>
