<script lang="ts">
	import { ChevronDown, ChevronRight, ExternalLink } from '@lucide/svelte';
	import { api } from '$lib/api';
	import { organizationContext } from '$lib/state/organization-context.svelte';
	import { getTimezone } from '$lib/state/timezone.svelte';
	import * as Table from '$lib/components/ui/table';
	import { Button } from '$lib/components/ui/button';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import { PaginationFooter } from '$lib/components/ui/pagination-footer';
	import { SeverityBadge } from '$lib/components/ui/severity-badge';
	import { TableEmptyState } from '$lib/components/ui/table-empty-state';
	import { TimeRangePicker } from '$lib/components/ui/time-range-picker';
	import { TracewayTableHeader } from '$lib/components/ui/traceway-table-header';
	import {
		FilterBar,
		attributeConfig,
		comparison,
		describeTimeRange,
		traceIdField,
		type FilterApply,
		type FilterField
	} from '$lib/components/traceway/filter-bar';
	import type { Suggestions } from '$lib/components/traceway/filter-bar/query';
	import { fetchOrganizationSuggestions } from '$lib/components/traceway/filter-bar/requests';
	import { IsMobile } from '$lib/hooks/is-mobile.svelte';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import TableContainer from '$lib/components/traceway/table-container.svelte';
	import ExpandedLogRow, {
		type ExpandedLogRecord
	} from '$lib/components/trace-logs/expanded-log-row.svelte';
	import LogVolumeChart, {
		type LogVolumeBucket
	} from '$lib/components/trace-logs/log-volume-chart.svelte';
	import ProjectFilter from '$lib/components/organization/project-filter.svelte';
	import ProjectName from '$lib/components/organization/project-name.svelte';
	import { getErrorMessage } from '$lib/utils/errors';
	import { fieldFilterBody, fieldFilterParams } from '$lib/utils/field-filters';
	import { formatDateTime } from '$lib/utils/formatters';
	import { hrefWithParams } from '$lib/utils/links';
	import {
		formatLogAttributeFilter,
		fromFlatLogFilter,
		LOG_ATTRIBUTE_RULES,
		readLogSearchFilters,
		toFlatLogFilter,
		type LogAttributeFilter
	} from '$lib/utils/log-filters';
	import { logLevelOptions } from '$lib/utils/log-levels';
	import { onOrganizationPage } from '$lib/utils/organization-page.svelte';
	import { TimeRangeState } from '$lib/utils/time-range-state.svelte';
	import { updateUrl } from '$lib/utils/url-params';
	import * as m from '$lib/paraglide/messages';

	type LogRow = ExpandedLogRecord & {
		id: string;
		projectId: string;
		timestamp: string;
		severityText: string;
		severityNumber: number;
	};
	type Volume = {
		intervalSeconds: number;
		total: number;
		buckets: LogVolumeBucket[];
		projectCounts: Record<string, number>;
	};

	// A phone has room for the message alone, so the other columns move above it.
	const phone = new IsMobile();
	const COLUMNS = $derived(phone.current ? 2 : 5);
	const LEVELS = logLevelOptions();

	const timezone = $derived(getTimezone());
	const range = new TimeRangeState('24h');

	function readFilters() {
		const params = new URLSearchParams(window.location.search);
		const level = params.get('minSeverity') ?? '';
		const shared = readLogSearchFilters(params);
		return {
			project: params.get('project') ?? '',
			search: params.get('search') ?? '',
			level: LEVELS.some(({ value }) => value === level) ? level : '0',
			service: params.get('service') ?? '',
			serviceOp: shared.operators.serviceOp,
			traceId: params.get('traceId') ?? '',
			traceIdOp: shared.operators.traceIdOp,
			fieldFilters: shared.fieldFilters.filter(
				({ key }) => key === 'serviceName' || key === 'traceId'
			),
			attributes: shared.attributeFilters
		};
	}

	let filters = $state.raw(readFilters());
	let logs = $state.raw<LogRow[]>([]);
	let volume = $state.raw<Volume | null>(null);
	let loading = $state(true);
	let error = $state('');
	let page = $state(1);
	let pageSize = $state(50);
	let total = $state(0);
	let totalPages = $state(0);
	let expandedId = $state<string | null>(null);
	let showAllAttributes = $state(false);
	let generation = 0;

	const fields = $derived<FilterField[]>([
		{
			kind: 'select',
			key: 'level',
			label: m.org_logs_col_level(),
			emptyValue: '0',
			inSearch: true,
			operatorWord: m.shell_filter_at_least(),
			options: LEVELS
		},
		{
			kind: 'text',
			key: 'serviceName',
			alias: 'service',
			comparison: comparison('serviceOp', true),
			remote: true,
			suggestInSearch: true,
			label: m.org_logs_filter_service(),
			placeholder: m.logs_filter_service_placeholder()
		},
		{
			...traceIdField('traceId', m.org_logs_trace_hint()),
			comparison: comparison('traceIdOp'),
			remote: true
		}
	]);

	function selection(next: FilterApply) {
		const service = (next.values.serviceName ?? '').trim();
		const traceId = (next.values.traceId ?? '').trim();
		return {
			search: next.search.trim(),
			level: next.values.level || '0',
			service,
			serviceOp: service ? next.values.serviceOp || '' : '',
			traceId,
			traceIdOp: traceId ? next.values.traceIdOp || '' : '',
			fieldFilters: next.fieldFilters ?? [],
			attributes: next.attributes.flatMap(fromFlatLogFilter)
		};
	}

	function filterBody(from: ReturnType<typeof selection>) {
		return {
			fromDate: range.fromUTC(),
			toDate: range.toUTC(),
			projectIds: filters.project ? [filters.project] : [],
			search: from.search,
			searchType: 'body',
			minSeverity: Number(from.level),
			serviceName: from.service,
			serviceOp: from.serviceOp,
			traceId: from.traceId,
			traceIdOp: from.traceIdOp,
			fieldFilters: fieldFilterBody(from.fieldFilters),
			attributeFilters: from.attributes
		};
	}

	// The project's Logs page reads the same parameters.
	const filterParams = () => ({
		search: filters.search,
		minSeverity: filters.level === '0' ? null : filters.level,
		service: filters.service,
		serviceOp: filters.serviceOp,
		traceId: filters.traceId,
		traceIdOp: filters.traceIdOp,
		field: fieldFilterParams(filters.fieldFilters),
		attr: filters.attributes.map((f: LogAttributeFilter) => formatLogAttributeFilter(f))
	});

	const suggest: Suggestions = (next, target, signal) =>
		fetchOrganizationSuggestions(
			`/organizations/${organizationContext.organizationId}/overview/logs`,
			filterBody(selection(next)),
			target,
			signal
		);

	async function load(pushToHistory = false) {
		const organizationId = organizationContext.organizationId;
		if (organizationId === null) return;
		const request = ++generation;
		loading = true;
		error = '';
		expandedId = null;
		range.resolvePreset();
		updateUrl(
			{
				...range.urlParams(),
				project: filters.project,
				...filterParams()
			},
			{ pushToHistory }
		);
		const body = filterBody(filters);
		const base = `/organizations/${organizationId}/overview/logs`;
		const [found, charted] = await Promise.allSettled([
			api.post(base, { ...body, pagination: { page, pageSize } }),
			api.post(`${base}/histogram`, { ...body, maxBuckets: 90 })
		]);
		if (request !== generation) return;
		if (found.status === 'fulfilled') {
			logs = found.value.data ?? [];
			total = found.value.pagination.total;
			totalPages = found.value.pagination.totalPages;
		} else {
			logs = [];
			total = totalPages = 0;
			error = getErrorMessage(found.reason) || m.org_logs_error_load();
		}
		volume = charted.status === 'fulfilled' ? charted.value : null;
		loading = false;
	}

	function apply(next: Partial<typeof filters>) {
		filters = { ...filters, ...next };
		page = 1;
		load(true);
	}

	function applyRange(change: () => void) {
		change();
		page = 1;
		load(true);
	}

	onOrganizationPage(
		() => {
			if (!organizationContext.projects.some((project) => project.id === filters.project)) {
				filters = { ...filters, project: '' };
			}
			page = 1;
			load();
		},
		() => {
			range.readUrl();
			filters = readFilters();
			page = 1;
			load();
		}
	);

	const projectLogsHref = (log: LogRow) =>
		hrefWithParams('/logs', {
			projectId: log.projectId,
			...range.urlParams(),
			...filterParams()
		});

	const traceHref = (log: LogRow) =>
		hrefWithParams(`/spans/${log.traceId}`, {
			at: log.timestamp,
			projectId: log.projectId,
			span: log.spanId
		});

	function projectNameOf(id: string): string {
		return organizationContext.projects.find((project) => project.id === id)?.name ?? '';
	}
</script>

<div class="space-y-4">
	<PageHeader title={m.shell_nav_logs()} description={m.org_logs_desc()}>
		{#snippet actions()}
			<TimeRangePicker
				bind:fromDate={range.fromDate}
				bind:toDate={range.toDate}
				bind:fromTime={range.fromTime}
				bind:toTime={range.toTime}
				bind:preset={range.preset}
				onApply={(from, to, preset) => applyRange(() => range.apply(from, to, preset))}
			/>
		{/snippet}
	</PageHeader>

	<ProjectFilter
		value={filters.project}
		counts={volume?.projectCounts}
		onSelect={(project) => apply({ project })}
	/>

	<FilterBar
		search={filters.search}
		searchPlaceholder={m.org_logs_search_placeholder()}
		searchLabel={m.logs_search_type_message()}
		fieldFilters={filters.fieldFilters}
		{suggest}
		{fields}
		values={{
			level: filters.level,
			serviceName: filters.service,
			serviceOp: filters.serviceOp,
			traceId: filters.traceId,
			traceIdOp: filters.traceIdOp
		}}
		attributes={attributeConfig(filters.attributes.map(toFlatLogFilter), LOG_ATTRIBUTE_RULES)}
		onApply={(next: FilterApply) => apply(selection(next))}
		disabled={loading}
		noun={m.org_logs_noun()}
		rangeLabel={describeTimeRange(range.preset)}
	>
		{#if volume}
			<div class="overflow-hidden rounded-md border">
				<LogVolumeChart
					buckets={volume.buckets}
					intervalSeconds={volume.intervalSeconds}
					total={volume.total}
					{timezone}
					{loading}
					height={56}
					onRangeSelect={(from, to) => applyRange(() => range.select(from, to))}
				/>
			</div>
		{/if}

		<TableContainer minWidth={phone.current ? undefined : '760px'} empty={logs.length === 0}>
			<Table.Root class="table-fixed">
				{#if loading && logs.length === 0}
					<Table.Body>
						<Table.Row>
							<Table.Cell colspan={COLUMNS} class="h-48">
								<div class="flex h-full items-center justify-center">
									<LoadingCircle size="xlg" />
								</div>
							</Table.Cell>
						</Table.Row>
					</Table.Body>
				{:else if error}
					<Table.Body>
						<Table.Row>
							<Table.Cell
								colspan={COLUMNS}
								class="h-24 text-center whitespace-normal text-red-600 dark:text-red-400"
							>
								{error}
							</Table.Cell>
						</Table.Row>
					</Table.Body>
				{:else if logs.length === 0}
					<Table.Body>
						<TableEmptyState colspan={COLUMNS} message={m.org_logs_empty()} />
					</Table.Body>
				{:else}
					<Table.Header>
						<Table.Row>
							<TracewayTableHeader label="" class="w-9" />
							{#if !phone.current}
								<TracewayTableHeader label={m.org_logs_col_time()} class="w-[212px]" />
								<TracewayTableHeader label={m.org_logs_col_level()} class="w-[88px]" />
								<TracewayTableHeader label={m.org_explore_col_project()} class="w-[190px]" />
							{/if}
							<TracewayTableHeader label={m.org_logs_col_message()} />
						</Table.Row>
					</Table.Header>
					<Table.Body class={loading ? 'opacity-60' : ''}>
						{#each logs as log (log.projectId + log.id)}
							{@const open = expandedId === log.id}
							<Table.Row
								class="cursor-pointer"
								data-testid="org-log-row"
								onclick={() => (expandedId = open ? null : log.id)}
							>
								<Table.Cell class="pr-0">
									<button
										type="button"
										class="flex size-5 items-center justify-center rounded text-muted-foreground focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
										aria-expanded={open}
										aria-label={m.org_logs_expand_aria()}
									>
										{#if open}<ChevronDown class="size-4" />{:else}<ChevronRight
												class="size-4"
											/>{/if}
									</button>
								</Table.Cell>
								{#if !phone.current}
									<Table.Cell class="text-sm text-muted-foreground tabular-nums">
										{formatDateTime(log.timestamp, { timezone, format: 'datetime-seconds' })}
									</Table.Cell>
									<Table.Cell>
										<SeverityBadge
											severityText={log.severityText}
											severityNumber={log.severityNumber}
										/>
									</Table.Cell>
									<Table.Cell class="text-sm">
										<ProjectName id={log.projectId} class="max-w-full" />
									</Table.Cell>
								{/if}
								<Table.Cell>
									{#if phone.current}
										<span
											class="mb-1 flex min-w-0 items-center gap-2 text-sm text-muted-foreground"
										>
											<SeverityBadge
												severityText={log.severityText}
												severityNumber={log.severityNumber}
											/>
											<ProjectName id={log.projectId} iconOnly />
											<span class="truncate tabular-nums">
												{formatDateTime(log.timestamp, { timezone, format: 'datetime-seconds' })}
											</span>
										</span>
									{/if}
									<span class="block truncate font-mono text-sm">{log.body}</span>
								</Table.Cell>
							</Table.Row>
							{#if open}
								<Table.Row class="border-b-0">
									<Table.Cell colspan={COLUMNS} class="!bg-background px-4 pt-3 pb-0">
										<div class="flex flex-wrap gap-2">
											{#if log.traceId}
												<Button variant="outline" size="sm" href={traceHref(log)}>
													{m.org_logs_open_trace()}
												</Button>
											{/if}
											<Button variant="outline" size="sm" href={projectLogsHref(log)}>
												<ExternalLink class="size-3.5" />
												{m.org_logs_open_project({ project: projectNameOf(log.projectId) })}
											</Button>
										</div>
									</Table.Cell>
								</Table.Row>
								<ExpandedLogRow {log} colspan={COLUMNS} bind:showAllAttributes />
							{/if}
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
			onPageChange={(next) => {
				page = next;
				load();
			}}
			onPageSizeChange={(size) => {
				pageSize = size;
				page = 1;
				load();
			}}
			{loading}
			itemLabel={m.org_logs_item_label()}
		/>
	</FilterBar>
</div>
