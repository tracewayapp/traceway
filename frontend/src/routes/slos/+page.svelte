<script lang="ts">
	import * as m from '$lib/paraglide/messages';
	import { getErrorMessage } from '$lib/utils/errors';
	import { onMount, onDestroy } from 'svelte';
	import { api } from '$lib/api';
	import * as Table from '$lib/components/ui/table';
	import { Button } from '$lib/components/ui/button';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import { ErrorDisplay } from '$lib/components/ui/error-display';
	import { TracewayTableHeader } from '$lib/components/ui/traceway-table-header';
	import { TableEmptyState } from '$lib/components/ui/table-empty-state';
	import InfoCallout from '$lib/components/traceway/info-callout.svelte';
	import EmptyState from '$lib/components/traceway/empty-state.svelte';
	import TableContainer from '$lib/components/traceway/table-container.svelte';
	import {
		FilterBar,
		type FilterApply,
		type FilterField
	} from '$lib/components/traceway/filter-bar';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import SloKindBadge from '$lib/components/slos/slo-kind-badge.svelte';
	import SloStatusBadge from '$lib/components/slos/slo-status-badge.svelte';
	import SloSheet from './slo-sheet.svelte';
	import { browser } from '$app/environment';
	import { projectsState, isFrontendFramework } from '$lib/state/projects.svelte';
	import {
		slosState,
		BACKEND_SLI_KINDS,
		FRONTEND_SLI_KINDS,
		type SliKind,
		type SLO
	} from '$lib/state/slos.svelte';
	import { createRowClickHandler } from '$lib/utils/navigation';
	import { resolve } from '$app/paths';
	import { updateUrl } from '$lib/utils/url-params';
	import {
		budgetTone,
		burnTone,
		formatBudgetRemaining,
		formatBurnRate,
		formatSloPercent,
		sliSummary,
		toneBarClass,
		toneTextClass
	} from '$lib/utils/slo-math';
	import {
		getSortState,
		setSortState,
		handleSortClick,
		type SortDirection
	} from '$lib/utils/sort-storage';
	import { Plus } from '@lucide/svelte';

	type SortField =
		| 'name'
		| 'kind'
		| 'target'
		| 'window'
		| 'current_sli'
		| 'budget'
		| 'burn_1h'
		| 'status';

	let slos = $state<SLO[]>([]);
	let loading = $state(true);
	let error = $state('');
	let sheetOpen = $state(false);

	const isFrontendProject = $derived(
		!!projectsState.currentProject && isFrontendFramework(projectsState.currentProject.framework)
	);
	function sliKindLabel(kind: SliKind): string {
		switch (kind) {
			case 'endpoint':
				return m.slos_kind_endpoint();
			case 'span':
				return m.slos_kind_span();
			case 'task':
				return m.slos_kind_task();
			case 'monitor':
				return m.slos_kind_monitor();
			case 'metric':
				return m.slos_kind_metric();
			case 'session':
				return m.slos_kind_session();
		}
	}

	const filterFields = $derived<FilterField[]>([
		{
			kind: 'select',
			key: 'kind',
			label: m.slos_filter_sli_kind(),
			options: (isFrontendProject ? FRONTEND_SLI_KINDS : BACKEND_SLI_KINDS).map((kind) => ({
				value: kind,
				label: sliKindLabel(kind)
			}))
		}
	]);
	let kindFilter = $state('');
	const filterValues = $derived({ kind: kindFilter });

	function parseSearchFromUrl(): string {
		if (!browser) return '';
		return new URLSearchParams(window.location.search).get('search') || '';
	}

	let searchQuery = $state(parseSearchFromUrl());

	function updateSearchUrl(pushToHistory = true) {
		updateUrl({ search: searchQuery.trim() || null }, { pushToHistory });
	}

	function handlePopState() {
		searchQuery = parseSearchFromUrl();
		loadData(false);
	}

	const SORT_STORAGE_KEY = 'slos';
	const initialSort = getSortState(SORT_STORAGE_KEY, { field: 'status', direction: 'asc' });
	let orderBy = $state<SortField>(initialSort.field as SortField);
	let sortDirection = $state<SortDirection>(initialSort.direction);

	async function loadData(pushToHistory = true) {
		loading = true;
		error = '';
		updateSearchUrl(pushToHistory);
		try {
			const response = await api.get('/slos', {
				projectId: projectsState.currentProjectId ?? undefined
			});
			slos = response.slos || [];
			slosState.refreshBreachedCount();
		} catch (e) {
			console.error(e);
			error = getErrorMessage(e) || m.slos_load_failed();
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
		// The kind is not kept in the URL, so only a new search makes a history entry for Back.
		const searchChanged = next.search !== searchQuery;
		searchQuery = next.search;
		kindFilter = next.values.kind ?? '';
		if (searchChanged) updateSearchUrl(true);
	}

	const statusRank: Record<string, number> = { breached: 0, no_data: 1, ok: 2 };

	function numeric(value: number | null): number {
		return value === null ? Number.NEGATIVE_INFINITY : value;
	}

	const visibleSlos = $derived.by(() => {
		const query = searchQuery.trim().toLowerCase();
		let filtered = kindFilter ? slos.filter((s) => s.sliKind === kindFilter) : slos;
		if (query) {
			filtered = filtered.filter(
				(s) =>
					s.name.toLowerCase().includes(query) ||
					s.description.toLowerCase().includes(query) ||
					sliSummary(s).toLowerCase().includes(query)
			);
		}
		const direction = sortDirection === 'asc' ? 1 : -1;
		return [...filtered].sort((a, b) => {
			switch (orderBy) {
				case 'kind':
					return direction * a.sliKind.localeCompare(b.sliKind);
				case 'target':
					return direction * (a.targetPercent - b.targetPercent);
				case 'window':
					return direction * (a.windowDays - b.windowDays);
				case 'current_sli':
					return direction * (numeric(a.currentSli) - numeric(b.currentSli));
				case 'budget':
					return direction * (numeric(a.budgetRemaining) - numeric(b.budgetRemaining));
				case 'burn_1h':
					return direction * (numeric(a.burnRate1h) - numeric(b.burnRate1h));
				case 'status': {
					const rankA = a.enabled ? statusRank[a.status] : 3;
					const rankB = b.enabled ? statusRank[b.status] : 3;
					return direction * (rankA - rankB) || a.name.localeCompare(b.name);
				}
				default:
					return direction * a.name.localeCompare(b.name);
			}
		});
	});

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
	<PageHeader title={m.slos_page_title()}>
		{#snippet actions()}
			{#if projectsState.canWriteCurrentProject}
				<Button variant="success" size="sm" onclick={() => (sheetOpen = true)}>
					<Plus class="mr-2 h-4 w-4" />
					{m.slos_new_slo()}
				</Button>
			{/if}
		{/snippet}
	</PageHeader>

	<InfoCallout>
		{m.slos_info_callout()}
	</InfoCallout>

	<FilterBar
		saved="slos"
		search={searchQuery}
		searchPlaceholder={m.slos_search_placeholder()}
		fields={filterFields}
		values={filterValues}
		onApply={handleFilterApply}
		disabled={loading}
		noun={m.slos_filter_noun()}
	>
		{#if loading}
			<div class="flex h-48 items-center justify-center">
				<LoadingCircle size="xlg" />
			</div>
		{:else if error}
			<ErrorDisplay
				status={400}
				title={m.slos_error_title()}
				description={error}
				onRetry={() => loadData(false)}
			/>
		{:else if slos.length === 0}
			{#if projectsState.canWriteCurrentProject}
				<EmptyState
					message={isFrontendProject ? m.slos_empty_frontend() : m.slos_empty_backend()}
					actionLabel={m.slos_create_first()}
					onAction={() => (sheetOpen = true)}
				/>
			{:else}
				<EmptyState message={m.slos_empty_readonly()} />
			{/if}
		{:else}
			<TableContainer minWidth="960px" empty={visibleSlos.length === 0}>
				<Table.Root>
					{#if visibleSlos.length === 0}
						<Table.Body>
							<TableEmptyState colspan={8} message={m.slos_empty_search()} />
						</Table.Body>
					{:else}
						<Table.Header>
							<Table.Row>
								<TracewayTableHeader
									label={m.slos_col_name()}
									sortField="name"
									currentSortField={orderBy}
									{sortDirection}
									onSort={(field) => handleSort(field as SortField)}
								/>
								<TracewayTableHeader
									label={m.slos_col_sli()}
									sortField="kind"
									currentSortField={orderBy}
									{sortDirection}
									onSort={(field) => handleSort(field as SortField)}
									class="w-[110px]"
								/>
								<TracewayTableHeader
									label={m.slos_col_target()}
									sortField="target"
									currentSortField={orderBy}
									{sortDirection}
									onSort={(field) => handleSort(field as SortField)}
									class="w-[90px]"
								/>
								<TracewayTableHeader
									label={m.slos_col_window()}
									sortField="window"
									currentSortField={orderBy}
									{sortDirection}
									onSort={(field) => handleSort(field as SortField)}
									class="w-[90px]"
								/>
								<TracewayTableHeader
									label={m.slos_col_current_sli()}
									tooltip={m.slos_col_current_sli_tooltip()}
									sortField="current_sli"
									currentSortField={orderBy}
									{sortDirection}
									onSort={(field) => handleSort(field as SortField)}
									class="w-[120px]"
								/>
								<TracewayTableHeader
									label={m.slos_col_budget_left()}
									tooltip={m.slos_col_budget_left_tooltip()}
									sortField="budget"
									currentSortField={orderBy}
									{sortDirection}
									onSort={(field) => handleSort(field as SortField)}
									class="w-[170px]"
								/>
								<TracewayTableHeader
									label={m.slos_col_burn_1h()}
									tooltip={m.slos_col_burn_1h_tooltip()}
									sortField="burn_1h"
									currentSortField={orderBy}
									{sortDirection}
									onSort={(field) => handleSort(field as SortField)}
									class="w-[100px]"
								/>
								<TracewayTableHeader
									label={m.slos_col_status()}
									sortField="status"
									currentSortField={orderBy}
									{sortDirection}
									onSort={(field) => handleSort(field as SortField)}
									align="right"
									class="w-[120px]"
								/>
							</Table.Row>
						</Table.Header>
						<Table.Body>
							{#each visibleSlos as slo (slo.id)}
								{@const tone = budgetTone(slo.budgetRemaining)}
								<Table.Row
									class="cursor-pointer"
									onclick={createRowClickHandler(resolve(`/slos/${slo.id}`))}
								>
									<Table.Cell class="font-medium whitespace-normal">
										{slo.name}
										{#if slo.description}
											<div
												class="mt-0.5 max-w-[420px] truncate text-xs font-normal text-muted-foreground"
											>
												{slo.description}
											</div>
										{/if}
										<div
											class="mt-0.5 max-w-[420px] truncate font-mono text-xs font-normal text-muted-foreground"
										>
											{sliSummary(slo)}
										</div>
									</Table.Cell>
									<Table.Cell>
										<SloKindBadge kind={slo.sliKind} />
									</Table.Cell>
									<Table.Cell class="font-mono text-sm tabular-nums"
										>{slo.targetPercent}%</Table.Cell
									>
									<Table.Cell class="text-sm text-muted-foreground"
										>{m.slos_window_days_short({ days: String(slo.windowDays) })}</Table.Cell
									>
									<Table.Cell class="font-mono text-sm tabular-nums {toneTextClass(tone)}">
										{formatSloPercent(slo.currentSli, slo.targetPercent)}
									</Table.Cell>
									<Table.Cell>
										{#if slo.budgetRemaining === null}
											<span class="text-muted-foreground">—</span>
										{:else}
											<div class="flex items-center gap-2">
												<span
													class="w-16 shrink-0 font-mono text-sm tabular-nums {toneTextClass(tone)}"
												>
													{formatBudgetRemaining(slo.budgetRemaining)}
												</span>
												<div class="h-1.5 w-14 shrink-0 overflow-hidden rounded-full bg-muted">
													{#if slo.budgetRemaining > 0}
														<div
															class="h-full rounded-full {toneBarClass(tone)}"
															style="width: {Math.max(Math.min(slo.budgetRemaining, 100), 4)}%"
														></div>
													{/if}
												</div>
											</div>
										{/if}
									</Table.Cell>
									<Table.Cell
										class="font-mono text-sm tabular-nums {toneTextClass(burnTone(slo.burnRate1h))}"
									>
										{formatBurnRate(slo.burnRate1h)}
									</Table.Cell>
									<Table.Cell class="text-right">
										<SloStatusBadge status={slo.status} enabled={slo.enabled} />
									</Table.Cell>
								</Table.Row>
							{/each}
						</Table.Body>
					{/if}
				</Table.Root>
			</TableContainer>
		{/if}
	</FilterBar>
</div>

<SloSheet bind:open={sheetOpen} slo={null} onSaved={() => loadData(false)} />
