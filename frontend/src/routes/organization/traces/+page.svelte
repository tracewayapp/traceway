<script lang="ts">
	import { ArrowDown, ChevronRight, CircleAlert } from '@lucide/svelte';
	import { api } from '$lib/api';
	import { organizationContext } from '$lib/state/organization-context.svelte';
	import { getTimezone } from '$lib/state/timezone.svelte';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import { PaginationFooter } from '$lib/components/ui/pagination-footer';
	import { TimeRangePicker } from '$lib/components/ui/time-range-picker';
	import {
		FilterBar,
		describeTimeRange,
		traceIdField,
		type FilterApply,
		type FilterField
	} from '$lib/components/traceway/filter-bar';
	import EmptyState from '$lib/components/traceway/empty-state.svelte';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import ProjectFilter from '$lib/components/organization/project-filter.svelte';
	import ProjectName from '$lib/components/organization/project-name.svelte';
	import { getErrorMessage } from '$lib/utils/errors';
	import { formatDateTime, formatDurationMs } from '$lib/utils/formatters';
	import { hrefWithParams, resolveHref } from '$lib/utils/links';
	import { onOrganizationPage } from '$lib/utils/organization-page.svelte';
	import { projectColor } from '$lib/utils/project-colors';
	import { DEFAULT_SPAN_SEARCH_PRESET } from '$lib/utils/span-explorer';
	import { TimeRangeState } from '$lib/utils/time-range-state.svelte';
	import { updateUrl } from '$lib/utils/url-params';
	import * as m from '$lib/paraglide/messages';

	type TracePart = {
		projectId: string;
		serviceName: string;
		startMs: number;
		endMs: number;
		errors: number;
	};
	type TraceRow = {
		traceId: string;
		startedAt: string;
		durationMs: number;
		name: string;
		projectId: string;
		error: { projectId: string; serviceName: string; message: string } | null;
		parts: TracePart[];
	};

	const COLUMNS =
		'grid grid-cols-[minmax(0,1fr)_auto] items-center gap-x-5 gap-y-2 @4xl:grid-cols-[11.5rem_minmax(0,1fr)_minmax(0,1.15fr)_5rem_1rem]';

	const timezone = $derived(getTimezone());
	const range = new TimeRangeState(DEFAULT_SPAN_SEARCH_PRESET);

	function readFilters() {
		const params = new URLSearchParams(window.location.search);
		const one = (key: string, values: string[]) => {
			const value = params.get(key) ?? '';
			return values.includes(value) ? value : '';
		};
		return {
			project: params.get('project') ?? '',
			search: params.get('search') ?? '',
			service: params.get('service') ?? '',
			traceId: params.get('traceId') ?? '',
			status: one('status', ['ok', 'error']),
			scope: one('scope', ['all']) || 'across',
			sort: one('sort', ['duration']) || 'started',
			minMs: params.get('minMs') ?? '',
			maxMs: params.get('maxMs') ?? ''
		};
	}

	let filters = $state.raw(readFilters());
	let traces = $state.raw<TraceRow[]>([]);
	let loading = $state(true);
	let error = $state('');
	let page = $state(1);
	let pageSize = $state(20);
	let total = $state(0);
	let totalPages = $state(0);
	let generation = 0;

	const fields = $derived<FilterField[]>([
		{
			kind: 'select',
			key: 'status',
			label: m.org_traces_filter_status(),
			inSearch: true,
			options: [
				{ value: 'error', label: m.org_traces_failed() },
				{ value: 'ok', label: m.org_traces_status_ok() }
			]
		},
		{
			kind: 'select',
			key: 'scope',
			label: m.org_traces_filter_scope(),
			emptyValue: 'across',
			anyLabel: m.org_traces_scope_across(),
			narrowsByDefault: true,
			options: [
				{ value: 'across', label: m.org_traces_scope_across(), pill: m.org_traces_scope_across() },
				{ value: 'all', label: m.org_traces_scope_all(), pill: m.org_traces_scope_all() }
			]
		},
		{
			kind: 'range',
			key: 'duration',
			label: m.org_traces_filter_duration(),
			minKey: 'minMs',
			maxKey: 'maxMs',
			unit: 'ms'
		},
		{
			kind: 'text',
			key: 'service',
			examples: [
				...new Set(traces.flatMap((trace) => trace.parts.map((part) => part.serviceName)))
			].filter(Boolean),
			label: m.org_traces_filter_service()
		},
		traceIdField('traceId', m.org_traces_trace_hint())
	]);

	async function load(pushToHistory = false) {
		const organizationId = organizationContext.organizationId;
		if (organizationId === null) return;
		const request = ++generation;
		loading = true;
		error = '';
		range.resolvePreset();
		updateUrl(
			{
				...range.urlParams(),
				...filters,
				scope: filters.scope === 'across' ? null : filters.scope,
				sort: filters.sort === 'started' ? null : filters.sort
			},
			{ pushToHistory }
		);
		try {
			const response = await api.post(`/organizations/${organizationId}/overview/traces`, {
				fromDate: range.fromUTC(),
				toDate: range.toUTC(),
				scope: filters.scope,
				throughProjectId: filters.project || null,
				search: filters.search,
				serviceName: filters.service,
				traceId: filters.traceId,
				status: filters.status,
				minDurationMs: Number(filters.minMs) || 0,
				maxDurationMs: Number(filters.maxMs) || 0,
				orderBy: filters.sort,
				pagination: { page, pageSize }
			});
			if (request !== generation) return;
			traces = response.data ?? [];
			total = response.pagination.total;
			totalPages = response.pagination.totalPages;
		} catch (e) {
			if (request !== generation) return;
			traces = [];
			total = totalPages = 0;
			error = getErrorMessage(e) || m.org_traces_error_load();
		} finally {
			if (request === generation) loading = false;
		}
	}

	function apply(next: Partial<typeof filters>) {
		filters = { ...filters, ...next };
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

	const traceHref = (trace: TraceRow) =>
		hrefWithParams(`/spans/${trace.traceId}`, { at: trace.startedAt, projectId: trace.projectId });

	const projectsOf = (trace: TraceRow) => [...new Set(trace.parts.map((part) => part.projectId))];

	function barStyle(trace: TraceRow, part: TracePart): string {
		const share = (ms: number) =>
			trace.durationMs > 0 ? Math.min(100, Math.max(0, (ms / trace.durationMs) * 100)) : 0;
		const width = Math.max(1, share(part.endMs) - share(part.startMs));
		const left = Math.min(100 - width, share(part.startMs));
		return `left:${left}%;width:${width}%;background:${projectColor(organizationContext.projects, part.projectId)}`;
	}
</script>

{#snippet sortHeader(sort: string, label: string, className = '')}
	<button
		type="button"
		class="inline-flex items-center gap-1 rounded hover:text-foreground focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none {className}"
		aria-pressed={filters.sort === sort}
		onclick={() => filters.sort !== sort && apply({ sort })}
	>
		{label}
		{#if filters.sort === sort}<ArrowDown class="size-3.5" />{/if}
	</button>
{/snippet}

<div class="space-y-4">
	<PageHeader title={m.shell_nav_traces()} description={m.org_traces_desc()}>
		{#snippet actions()}
			<TimeRangePicker
				bind:fromDate={range.fromDate}
				bind:toDate={range.toDate}
				bind:fromTime={range.fromTime}
				bind:toTime={range.toTime}
				bind:preset={range.preset}
				onApply={(from, to, preset) => {
					range.apply(from, to, preset);
					page = 1;
					load(true);
				}}
			/>
		{/snippet}
	</PageHeader>

	<ProjectFilter value={filters.project} onSelect={(project) => apply({ project })} swatches />

	<FilterBar
		search={filters.search}
		searchPlaceholder={m.org_traces_search_placeholder()}
		{fields}
		values={{
			status: filters.status,
			scope: filters.scope,
			service: filters.service,
			traceId: filters.traceId,
			minMs: filters.minMs,
			maxMs: filters.maxMs
		}}
		onApply={(next: FilterApply) =>
			apply({
				search: next.search.trim(),
				status: next.values.status ?? '',
				scope: next.values.scope || 'across',
				service: (next.values.service ?? '').trim(),
				traceId: (next.values.traceId ?? '').trim(),
				minMs: next.values.minMs ?? '',
				maxMs: next.values.maxMs ?? ''
			})}
		disabled={loading}
		noun={m.org_traces_noun()}
		rangeLabel={describeTimeRange(range.preset)}
	>
		{#if loading && traces.length === 0}
			<div class="flex h-48 items-center justify-center rounded-md border">
				<LoadingCircle size="xlg" />
			</div>
		{:else if error}
			<p class="rounded-md border p-8 text-center text-sm text-red-600 dark:text-red-400">
				{error}
			</p>
		{:else if traces.length === 0}
			<EmptyState
				message={filters.scope === 'across'
					? m.org_traces_empty_across()
					: m.org_traces_empty_all()}
			/>
		{:else}
			<div class="@container">
				<div class="overflow-hidden rounded-md border {loading ? 'opacity-60' : ''}">
					<div
						class="{COLUMNS} border-b bg-muted/40 px-4 py-2.5 text-sm font-medium text-muted-foreground"
					>
						<span>{@render sortHeader('started', m.org_traces_col_started())}</span>
						<span class="hidden @4xl:block">{m.org_traces_col_request()}</span>
						<span class="hidden @4xl:block">{m.org_traces_col_parts()}</span>
						<span class="text-right">
							{@render sortHeader('duration', m.org_traces_col_duration())}
						</span>
						<span class="hidden @4xl:block"></span>
					</div>
					<ul class="divide-y">
						{#each traces as trace (trace.traceId)}
							<li>
								<a
									{...{ href: resolveHref(traceHref(trace)) }}
									class="{COLUMNS} px-4 py-2.5 hover:bg-muted/50 focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none focus-visible:ring-inset"
									data-testid="org-trace-row"
								>
									<span
										class="order-3 text-sm whitespace-nowrap text-muted-foreground tabular-nums @4xl:order-none"
									>
										{formatDateTime(trace.startedAt, { timezone, format: 'datetime-seconds' })}
									</span>
									<span class="col-span-2 min-w-0 @4xl:col-span-1">
										<span class="block truncate font-mono text-sm" title={trace.name}>
											{#if trace.error}
												<CircleAlert
													class="mr-1 inline size-3.5 align-[-2px] text-destructive"
													aria-label={m.org_traces_failed()}
												/>
											{/if}{trace.name}
										</span>
										<span
											class="mt-0.5 flex min-w-0 items-center gap-1.5 text-sm text-muted-foreground"
										>
											{#each projectsOf(trace) as projectId, index (projectId)}
												{#if index}<ChevronRight class="size-3 shrink-0" />{/if}
												<ProjectName id={projectId} iconOnly={index > 0} class="shrink-0" />
											{/each}
											{#if trace.error}
												<span class="truncate text-red-600 dark:text-red-400">
													{trace.error.message || m.org_traces_failed()}
												</span>
											{/if}
										</span>
									</span>
									<span class="col-span-2 space-y-[3px] @4xl:col-span-1">
										{#each trace.parts as part (part.projectId + part.serviceName)}
											<span
												class="relative block h-[7px] rounded-[2px] bg-foreground/5"
												title={m.org_traces_part_title({
													service: part.serviceName,
													duration: formatDurationMs(part.endMs - part.startMs)
												})}
											>
												<span class="absolute inset-y-0 rounded-[2px]" style={barStyle(trace, part)}
												></span>
											</span>
										{/each}
									</span>
									<span class="order-4 text-right text-sm tabular-nums @4xl:order-none">
										{formatDurationMs(trace.durationMs)}
									</span>
									<ChevronRight class="hidden size-4 text-muted-foreground @4xl:block" />
								</a>
							</li>
						{/each}
					</ul>
				</div>
			</div>
		{/if}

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
			itemLabel={m.org_traces_item_label()}
		/>
	</FilterBar>
</div>
