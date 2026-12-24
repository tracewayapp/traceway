<script lang="ts">
	import { getErrorMessage } from '$lib/utils/errors';
	import { onMount, onDestroy, untrack } from 'svelte';
	import { api } from '$lib/api';
	import { formatDurationMs } from '$lib/utils/formatters';
	import * as Table from '$lib/components/ui/table';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import { TracewayTableHeader } from '$lib/components/ui/traceway-table-header';
	import { TableEmptyState } from '$lib/components/ui/table-empty-state';
	import InfoCallout from '$lib/components/traceway/info-callout.svelte';
	import EmptyState from '$lib/components/traceway/empty-state.svelte';
	import TableContainer from '$lib/components/traceway/table-container.svelte';
	import {
		FilterBar,
		type FilterApply,
		type FilterField,
		checkTypeField
	} from '$lib/components/traceway/filter-bar';
	import CheckStatusBadge from '$lib/components/synthetics/check-status-badge.svelte';
	import MonitorTypeBadge from '$lib/components/synthetics/monitor-type-badge.svelte';
	import MonitorSheet from '../monitor-sheet.svelte';
	import StatusPagesTab from '../status-pages-tab.svelte';
	import PostMortemsTab from '../post-mortems-tab.svelte';
	import { browser } from '$app/environment';
	import { page } from '$app/state';
	import { projectsState } from '$lib/state/projects.svelte';
	import { authState } from '$lib/state/auth.svelte';
	import { monitorsState, type CheckOverview } from '$lib/state/monitors.svelte';
	import { createRowClickHandler } from '$lib/utils/navigation';
	import { resolve } from '$app/paths';
	import { Button } from '$lib/components/ui/button';
	import { Plus } from '@lucide/svelte';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import { updateUrl } from '$lib/utils/url-params';
	import { uptimeClass } from '$lib/utils/uptime';
	import {
		getSortState,
		setSortState,
		handleSortClick,
		type SortDirection
	} from '$lib/utils/sort-storage';
	import * as m from '$lib/paraglide/messages';

	type SortField = 'name' | 'check_type' | 'status' | 'uptime' | 'latency' | 'last_run';

	// Uptime and latency aggregate over a fixed window of recent runs — this
	// page deliberately has no time filter. Keep in sync with the monitor
	// detail page, which shows the same window.
	const WINDOW_DAYS = 30;

	let checks = $state<CheckOverview[]>([]);
	let loading = $state(true);
	let error = $state('');

	let dialogOpen = $state(false);

	let statusPagesTab = $state<{ openCreate: () => void } | null>(null);
	let postMortemsTab = $state<{ openCreate: () => void } | null>(null);

	const SECTIONS = $derived([
		{ value: 'monitors', label: m.monitors_tab_monitors() },
		...(projectsState.canManageCurrentProject
			? [{ value: 'status-pages', label: m.monitors_tab_status_pages() }]
			: []),
		{ value: 'post-mortems', label: m.monitors_tab_post_mortems() }
	]);

	const tabDescriptions = $derived<Record<string, string>>({
		monitors: m.monitors_tab_desc_monitors(),
		'status-pages': m.monitors_tab_desc_status_pages(),
		'post-mortems': m.monitors_tab_desc_post_mortems()
	});

	const canWritePostMortems = $derived.by(() => {
		const orgId = projectsState.currentProject?.organizationId;
		if (!orgId) return false;
		return authState.canWriteOrganization(orgId);
	});

	const activeTab = $derived.by(() => {
		const section = page.params.section ?? 'monitors';
		return SECTIONS.some((t) => t.value === section) ? section : 'monitors';
	});

	// The sections share this component, so moving between them does not mount it again.
	let loadedTab = untrack(() => activeTab);
	$effect(() => {
		const tab = activeTab;
		untrack(() => {
			if (tab === loadedTab) return;
			loadedTab = tab;
			if (tab === 'monitors') loadData(false);
		});
	});

	const newAction = $derived.by(() => {
		if (activeTab === 'monitors') {
			return projectsState.canWriteCurrentProject
				? { label: m.monitors_action_new_monitor(), onclick: () => (dialogOpen = true) }
				: null;
		}
		if (activeTab === 'status-pages') {
			return {
				label: m.monitors_action_new_status_page(),
				onclick: () => statusPagesTab?.openCreate()
			};
		}
		if (activeTab === 'post-mortems') {
			return canWritePostMortems
				? {
						label: m.monitors_action_new_post_mortem(),
						onclick: () => postMortemsTab?.openCreate()
					}
				: null;
		}
		return null;
	});

	const filterFields: FilterField[] = [checkTypeField()];
	let typeFilter = $state('');
	const filterValues = $derived({ type: typeFilter });

	function parseSearchFromUrl(): string {
		if (!browser) return '';
		return new URLSearchParams(window.location.search).get('search') || '';
	}

	let searchQuery = $state(parseSearchFromUrl());

	function updateSearchUrl(pushToHistory = true) {
		updateUrl({ search: searchQuery.trim() || null }, { pushToHistory });
	}

	function handlePopState() {
		const tab = new URLSearchParams(window.location.search).get('tab') || 'monitors';
		if (tab !== 'monitors') return;
		searchQuery = parseSearchFromUrl();
		loadData(false);
	}

	const SORT_STORAGE_KEY = 'monitors';
	const initialSort = getSortState(SORT_STORAGE_KEY, { field: 'name', direction: 'asc' });
	let orderBy = $state<SortField>(initialSort.field as SortField);
	let sortDirection = $state<SortDirection>(initialSort.direction);

	async function loadData(pushToHistory = true) {
		loading = true;
		error = '';

		updateSearchUrl(pushToHistory);

		const now = new Date();
		const from = new Date(now.getTime() - WINDOW_DAYS * 24 * 60 * 60 * 1000);
		try {
			const response = await api.post(
				'/synthetics/overview',
				{ fromDate: from.toISOString(), toDate: now.toISOString() },
				{ projectId: projectsState.currentProjectId ?? undefined }
			);
			checks = response.checks || [];
			monitorsState.refreshDownCount();
		} catch (e) {
			console.error(e);
			error = getErrorMessage(e) || m.monitors_load_error();
		} finally {
			loading = false;
		}
	}

	function handleSort(field: SortField) {
		const newSort = handleSortClick(field, orderBy, sortDirection);
		orderBy = newSort.field as SortField;
		sortDirection = newSort.direction;
		setSortState(SORT_STORAGE_KEY, newSort);
	}

	function handleFilterApply(next: FilterApply) {
		// The type is not kept in the URL, so only a new search makes a history entry for Back.
		const searchChanged = next.search !== searchQuery;
		searchQuery = next.search;
		typeFilter = next.values.type ?? '';
		if (searchChanged) updateSearchUrl(true);
	}

	function uptimePct(check: CheckOverview): number | null {
		const agg = check.aggregates;
		if (!agg || agg.total === 0) return null;
		const measured = agg.total - agg.missed;
		if (measured === 0) return null;
		return (agg.up / measured) * 100;
	}

	const statusRank: Record<string, number> = { down: 0, unknown: 1, up: 2 };

	const visibleChecks = $derived.by(() => {
		const query = searchQuery.trim().toLowerCase();
		let filtered = typeFilter ? checks.filter((c) => c.checkType === typeFilter) : checks;
		if (query) {
			filtered = filtered.filter(
				(c) => c.name.toLowerCase().includes(query) || c.checkType.includes(query)
			);
		}
		const direction = sortDirection === 'asc' ? 1 : -1;
		return [...filtered].sort((a, b) => {
			switch (orderBy) {
				case 'check_type':
					return direction * a.checkType.localeCompare(b.checkType);
				case 'status': {
					const rankA = a.enabled ? statusRank[a.currentStatus] : 3;
					const rankB = b.enabled ? statusRank[b.currentStatus] : 3;
					return direction * (rankA - rankB);
				}
				case 'uptime':
					return direction * ((uptimePct(a) ?? -1) - (uptimePct(b) ?? -1));
				case 'latency':
					return (
						direction * ((a.aggregates?.avgLatencyMs ?? -1) - (b.aggregates?.avgLatencyMs ?? -1))
					);
				case 'last_run': {
					const timeA = a.lastRunAt ? new Date(a.lastRunAt).getTime() : 0;
					const timeB = b.lastRunAt ? new Date(b.lastRunAt).getTime() : 0;
					return direction * (timeA - timeB);
				}
				default:
					return direction * a.name.localeCompare(b.name);
			}
		});
	});

	function formatRelative(iso: string | null): string {
		if (!iso) return m.monitors_relative_never();
		const diffMs = Date.now() - new Date(iso).getTime();
		const diffSec = Math.floor(diffMs / 1000);
		if (diffSec < 60) return m.monitors_relative_sec_ago({ count: diffSec });
		const diffMin = Math.floor(diffSec / 60);
		if (diffMin < 60) return m.monitors_relative_min_ago({ count: diffMin });
		const diffHours = Math.floor(diffMin / 60);
		if (diffHours < 24) return m.monitors_relative_hour_ago({ count: diffHours });
		return m.monitors_relative_day_ago({ count: Math.floor(diffHours / 24) });
	}

	onMount(() => {
		window.addEventListener('popstate', handlePopState);
		if (activeTab === 'monitors') {
			loadData(false);
		}
	});

	onDestroy(() => {
		if (typeof window !== 'undefined') {
			window.removeEventListener('popstate', handlePopState);
		}
	});
</script>

<div class="space-y-4">
	<PageHeader title={SECTIONS.find((s) => s.value === activeTab)?.label ?? ''}>
		{#snippet actions()}
			{#if newAction}
				<Button size="sm" variant="success" onclick={newAction.onclick}>
					<Plus class="mr-2 h-4 w-4" />
					{newAction.label}
				</Button>
			{/if}
		{/snippet}
	</PageHeader>

	<InfoCallout>{tabDescriptions[activeTab]}</InfoCallout>

	{#if activeTab === 'monitors'}
		<FilterBar
			saved="monitors"
			search={searchQuery}
			searchPlaceholder={m.monitors_search_placeholder()}
			fields={filterFields}
			values={filterValues}
			onApply={handleFilterApply}
			disabled={loading}
			noun={m.monitors_filter_noun()}
		>
			{#if loading}
				<div class="flex h-48 items-center justify-center">
					<LoadingCircle size="xlg" />
				</div>
			{:else if error}
				<div class="rounded-md border py-16 text-center text-red-500">{error}</div>
			{:else if checks.length === 0}
				{#if projectsState.canWriteCurrentProject}
					<EmptyState
						message={m.monitors_empty_write()}
						actionLabel={m.monitors_empty_action()}
						onAction={() => (dialogOpen = true)}
					/>
				{:else}
					<EmptyState message={m.monitors_empty_readonly()} />
				{/if}
			{:else}
				<TableContainer minWidth="820px" empty={visibleChecks.length === 0}>
					<Table.Root>
						{#if visibleChecks.length === 0}
							<Table.Body>
								<TableEmptyState colspan={6} message={m.monitors_empty_search()} />
							</Table.Body>
						{:else}
							<Table.Header>
								<Table.Row>
									<TracewayTableHeader
										label={m.monitors_col_name()}
										sortField="name"
										currentSortField={orderBy}
										{sortDirection}
										onSort={(field) => handleSort(field as SortField)}
									/>
									<TracewayTableHeader
										label={m.monitors_col_type()}
										sortField="check_type"
										currentSortField={orderBy}
										{sortDirection}
										onSort={(field) => handleSort(field as SortField)}
										class="w-[100px]"
									/>
									<TracewayTableHeader
										label={m.monitors_col_status()}
										tooltip={m.monitors_col_status_tooltip()}
										sortField="status"
										currentSortField={orderBy}
										{sortDirection}
										onSort={(field) => handleSort(field as SortField)}
										class="w-[110px]"
									/>
									<TracewayTableHeader
										label={m.monitors_col_uptime()}
										tooltip={m.monitors_col_uptime_tooltip()}
										sortField="uptime"
										currentSortField={orderBy}
										{sortDirection}
										onSort={(field) => handleSort(field as SortField)}
										class="w-[160px]"
									/>
									<TracewayTableHeader
										label={m.monitors_col_avg_latency()}
										tooltip={m.monitors_col_avg_latency_tooltip()}
										sortField="latency"
										currentSortField={orderBy}
										{sortDirection}
										onSort={(field) => handleSort(field as SortField)}
										class="w-[120px]"
									/>
									<TracewayTableHeader
										label={m.monitors_col_last_run()}
										sortField="last_run"
										currentSortField={orderBy}
										{sortDirection}
										onSort={(field) => handleSort(field as SortField)}
										align="right"
										class="w-[110px]"
									/>
								</Table.Row>
							</Table.Header>
							<Table.Body>
								{#each visibleChecks as check, __index (__index)}
									{@const uptime = uptimePct(check)}
									<Table.Row
										class="cursor-pointer"
										onclick={createRowClickHandler(resolve(`/monitors/${check.id}`))}
									>
										<Table.Cell class="font-medium whitespace-normal">
											{check.name}
											<div
												class="mt-0.5 max-w-[420px] truncate font-mono text-xs font-normal text-muted-foreground"
											>
												{#if check.checkType === 'http'}
													{check.config?.method || 'GET'}
													{check.config?.url}
												{:else if check.checkType === 'tcp'}
													{check.config?.host}:{check.config?.port}
												{:else}
													{m.monitors_playwright_script()}
												{/if}
											</div>
										</Table.Cell>
										<Table.Cell>
											<MonitorTypeBadge type={check.checkType} />
										</Table.Cell>
										<Table.Cell>
											<CheckStatusBadge status={check.currentStatus} enabled={check.enabled} />
										</Table.Cell>
										<Table.Cell>
											{#if uptime === null}
												<span class="text-muted-foreground">—</span>
											{:else}
												<div class="flex items-center gap-2">
													<span
														class="w-16 shrink-0 font-mono text-sm tabular-nums {uptimeClass(
															uptime
														)}"
													>
														{uptime.toFixed(uptime === 100 ? 0 : 2)}%
													</span>
													<div class="h-1.5 w-14 shrink-0 overflow-hidden rounded-full bg-muted">
														<div
															class="h-full rounded-full {uptime >= 99.9
																? 'bg-green-500'
																: uptime >= 99
																	? 'bg-amber-500'
																	: 'bg-red-500'}"
															style="width: {Math.max(uptime, 4)}%"
														></div>
													</div>
												</div>
											{/if}
										</Table.Cell>
										<Table.Cell class="font-mono text-sm text-muted-foreground tabular-nums">
											{check.aggregates && check.aggregates.total - check.aggregates.missed > 0
												? formatDurationMs(check.aggregates.avgLatencyMs)
												: '—'}
										</Table.Cell>
										<Table.Cell class="text-right text-sm text-muted-foreground">
											{formatRelative(check.lastRunAt)}
										</Table.Cell>
									</Table.Row>
								{/each}
							</Table.Body>
						{/if}
					</Table.Root>
				</TableContainer>
			{/if}
		</FilterBar>
	{:else if activeTab === 'status-pages'}
		<StatusPagesTab bind:this={statusPagesTab} />
	{:else if activeTab === 'post-mortems'}
		<PostMortemsTab bind:this={postMortemsTab} />
	{/if}
</div>

<MonitorSheet bind:open={dialogOpen} check={null} onSaved={() => loadData(false)} />
