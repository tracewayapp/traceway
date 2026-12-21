<script lang="ts">
	import { FilterBar } from '$lib/components/traceway/filter-bar';
	import * as m from '$lib/paraglide/messages';
	import { onMount } from 'svelte';
	import { SvelteSet } from 'svelte/reactivity';
	import { Button } from '$lib/components/ui/button';
	import { Checkbox } from '$lib/components/ui/checkbox';
	import * as Table from '$lib/components/ui/table';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import { TableEmptyState } from '$lib/components/ui/table-empty-state';
	import { PaginationFooter } from '$lib/components/ui/pagination-footer';
	import BulkActionsBar from '$lib/components/traceway/bulk-actions-bar.svelte';
	import TableContainer from '$lib/components/traceway/table-container.svelte';
	import { Check, CheckCheck } from '@lucide/svelte';
	import { api } from '$lib/api';
	import { formatDateTime, formatRelativeTimeAgo } from '$lib/utils/formatters';
	import { projectsState } from '$lib/state/projects.svelte';
	import { type OncallPage } from '$lib/state/oncall.svelte';
	import { runPageAction } from './page-actions';
	import PageBadges from '$lib/components/traceway/page-badges.svelte';
	import PageDetailSheet from './page-detail-sheet.svelte';
	import ResolvePageDialog from './resolve-page-dialog.svelte';
	import AcknowledgePagesDialog from './acknowledge-pages-dialog.svelte';

	interface Props {
		deepLinkPageId?: number | null;
	}

	let { deepLinkPageId = null }: Props = $props();

	const filters = $derived([
		{ value: 'active', label: m.oncall_pages_filter_active() },
		{ value: 'open', label: m.oncall_pages_filter_open() },
		{ value: 'acknowledged', label: m.oncall_pages_filter_acknowledged() },
		{ value: 'resolved', label: m.oncall_pages_filter_resolved() }
	]);

	const emptyMessages = $derived<Record<string, string>>({
		active: m.oncall_pages_empty_active(),
		open: m.oncall_pages_empty_open(),
		acknowledged: m.oncall_pages_empty_acknowledged(),
		resolved: m.oncall_pages_empty_resolved()
	});

	let statusFilter = $state('active');
	let pages = $state<OncallPage[]>([]);
	let loading = $state(true);
	// "All quiet" and "we could not load your incidents" must never look the
	// same on the incident queue.
	let error = $state('');
	let currentPage = $state(1);
	let pageSize = $state(25);
	let total = $state(0);
	let totalPages = $state(0);

	let sheetOpen = $state(false);
	let selectedPageId = $state<number | null>(null);

	// Bulk selection: resolved pages have no actions, so the resolved tab has
	// no checkboxes at all.
	let selectedIds = $state<Set<number>>(new Set());
	const selectable = $derived(statusFilter !== 'resolved');
	const selectedCount = $derived(selectedIds.size);
	const allSelected = $derived(pages.length > 0 && selectedIds.size === pages.length);
	const someSelected = $derived(selectedIds.size > 0 && selectedIds.size < pages.length);
	const selectedPages = $derived(pages.filter((p) => selectedIds.has(p.id)));
	const selectedOpenPages = $derived(selectedPages.filter((p) => p.status === 'open'));

	// Columns vary by tab: active/open show Status + Actions, acknowledged
	// swaps Status for who/when acknowledged, resolved drops Actions and shows
	// both who/when columns.
	const showStatus = $derived(statusFilter === 'active' || statusFilter === 'open');
	const showAcknowledged = $derived(statusFilter === 'acknowledged' || statusFilter === 'resolved');
	const showResolved = $derived(statusFilter === 'resolved');
	const showActions = $derived(statusFilter !== 'resolved');
	const colCount = $derived(selectable ? 8 : 7);

	function ackLabel(item: OncallPage): string {
		if (item.acknowledgedBy !== null) {
			const name =
				item.acknowledgedByName || m.oncall_user_fallback({ id: String(item.acknowledgedBy) });
			return item.acknowledgedVia === 'link' ? m.oncall_ack_via_link_user({ name }) : name;
		}
		return m.oncall_ack_via_link();
	}

	function resolvedLabel(item: OncallPage): string {
		if (item.resolvedByName) return item.resolvedByName;
		return item.resolvedBy !== null ? m.oncall_user_fallback({ id: String(item.resolvedBy) }) : '—';
	}

	let loadSeq = 0;

	async function loadPages() {
		const seq = ++loadSeq;
		loading = true;
		error = '';
		try {
			const res = await api.post(
				'/pages',
				{
					status: statusFilter,
					pagination: { page: currentPage, pageSize }
				},
				{ projectId: projectsState.currentProjectId ?? undefined }
			);
			if (seq !== loadSeq) return;
			pages = res.data || [];
			total = res.pagination?.total || 0;
			totalPages = res.pagination?.totalPages || 0;
			selectedIds = new Set();
		} catch (e: unknown) {
			if (seq !== loadSeq) return;
			error = e instanceof Error ? e.message : m.oncall_pages_load_failed();
			pages = [];
			total = 0;
			totalPages = 0;
		} finally {
			if (seq === loadSeq) loading = false;
		}
	}

	function setFilter(value: string) {
		statusFilter = value;
		currentPage = 1;
		loadPages();
	}

	function handlePageChange(newPage: number) {
		currentPage = newPage;
		loadPages();
	}

	function handlePageSizeChange(newSize: number) {
		pageSize = newSize;
		currentPage = 1;
		loadPages();
	}

	function levelLabel(item: OncallPage): string {
		const stepCount = item.policySnapshot?.steps?.length ?? 0;
		if (item.escalationLevel < 0) {
			// -1 = "next escalation starts at level 0", also how a page waiting
			// for its next repeat is stored.
			if (item.repeatIteration > 0) {
				return m.oncall_level_repeat({
					level: String(stepCount),
					total: String(stepCount),
					repeat: String(item.repeatIteration)
				});
			}
			return '—';
		}
		if (item.status === 'open' && item.nextEscalationAt === null) {
			return m.oncall_level_exhausted({
				level: String(item.escalationLevel + 1),
				total: String(stepCount)
			});
		}
		return m.oncall_level_of({
			level: String(item.escalationLevel + 1),
			total: String(stepCount)
		});
	}

	async function acknowledge(item: OncallPage, e: Event) {
		e.stopPropagation();
		await runPageAction(item.id, 'acknowledge');
		loadPages();
	}

	let resolveDialogOpen = $state(false);
	let resolveTargets = $state<OncallPage[]>([]);
	let ackDialogOpen = $state(false);

	function resolve(item: OncallPage, e: Event) {
		e.stopPropagation();
		resolveTargets = [item];
		resolveDialogOpen = true;
	}

	function openBulkResolve() {
		resolveTargets = selectedPages;
		resolveDialogOpen = true;
	}

	// Selection handlers
	function toggleSelectAll() {
		if (allSelected) {
			selectedIds = new Set();
		} else {
			selectedIds = new Set(pages.map((p) => p.id));
		}
	}

	function toggleSelect(id: number) {
		const newSet = new SvelteSet(selectedIds);
		if (newSet.has(id)) {
			newSet.delete(id);
		} else {
			newSet.add(id);
		}
		selectedIds = newSet;
	}

	function isSelected(id: number): boolean {
		return selectedIds.has(id);
	}

	function openDetail(item: OncallPage) {
		selectedPageId = item.id;
		sheetOpen = true;
	}

	onMount(() => {
		loadPages();
		if (deepLinkPageId !== null) {
			selectedPageId = deepLinkPageId;
			sheetOpen = true;
		}
	});
</script>

<div class="space-y-4">
	<FilterBar
		saved="on-call-pages"
		showSearch={false}
		fields={[
			{
				kind: 'select',
				key: 'status',
				label: m.org_oncall_filter_status(),
				anyLabel: m.oncall_pages_filter_active(),
				emptyValue: 'active',
				narrowsByDefault: true,
				options: filters
			}
		]}
		values={{ status: statusFilter }}
		onApply={(next) => setFilter(next.values.status || 'active')}
		disabled={loading}
		noun={m.org_oncall_noun()}
	/>
	{#if selectable && selectedCount > 0}
		<BulkActionsBar
			count={selectedCount}
			itemLabel={m.oncall_item_label_page()}
			onClear={() => (selectedIds = new Set())}
		>
			<!-- Reachable even though the bar needs a selection: on the active tab a
			     selection of only-acknowledged pages has nothing left to acknowledge. -->
			<Button
				variant="outline"
				size="sm"
				onclick={() => (ackDialogOpen = true)}
				disabled={selectedOpenPages.length === 0}
				class="gap-1.5"
			>
				<Check class="h-4 w-4" />
				{m.oncall_action_acknowledge()}
			</Button>
			<Button variant="outline" size="sm" onclick={openBulkResolve} class="gap-1.5">
				<CheckCheck class="h-4 w-4" />
				{m.oncall_action_resolve()}
			</Button>
		</BulkActionsBar>
	{/if}

	<TableContainer>
		<Table.Root>
			{#if loading}
				<Table.Body>
					<Table.Row>
						<Table.Cell colspan={colCount} class="h-48">
							<div class="flex h-full items-center justify-center">
								<LoadingCircle size="xlg" />
							</div>
						</Table.Cell>
					</Table.Row>
				</Table.Body>
			{:else if error}
				<Table.Body>
					<Table.Row>
						<Table.Cell colspan={colCount} class="h-48">
							<div class="flex h-full flex-col items-center justify-center gap-3">
								<p class="text-sm text-destructive">{error}</p>
								<Button variant="outline" size="sm" onclick={() => loadPages()}
									>{m.oncall_retry()}</Button
								>
							</div>
						</Table.Cell>
					</Table.Row>
				</Table.Body>
			{:else if pages.length === 0}
				<Table.Body>
					<TableEmptyState colspan={colCount} message={emptyMessages[statusFilter]} />
				</Table.Body>
			{:else}
				<Table.Header>
					<Table.Row>
						{#if selectable}
							<Table.Head class="w-[40px] pl-4">
								<Checkbox
									checked={allSelected ? true : someSelected ? 'indeterminate' : false}
									onCheckedChange={toggleSelectAll}
									aria-label={m.oncall_select_all()}
								/>
							</Table.Head>
						{/if}
						<Table.Head>{m.oncall_col_severity()}</Table.Head>
						<Table.Head>{m.oncall_col_subject()}</Table.Head>
						<Table.Head>{m.oncall_col_level()}</Table.Head>
						<Table.Head>{m.oncall_col_age()}</Table.Head>
						<Table.Head>{m.oncall_col_events()}</Table.Head>
						{#if showStatus}
							<Table.Head>{m.oncall_col_status()}</Table.Head>
						{/if}
						{#if showAcknowledged}
							<Table.Head>{m.oncall_col_acknowledged()}</Table.Head>
						{/if}
						{#if showResolved}
							<Table.Head>{m.oncall_col_resolved()}</Table.Head>
						{/if}
						{#if showActions}
							<Table.Head class="text-right">{m.oncall_col_actions()}</Table.Head>
						{/if}
					</Table.Row>
				</Table.Header>
				<Table.Body>
					{#each pages as item (item.id)}
						<Table.Row
							class="cursor-pointer"
							data-state={selectable && isSelected(item.id) ? 'selected' : undefined}
							onclick={() => openDetail(item)}
						>
							{#if selectable}
								<Table.Cell class="pl-4" onclick={(e) => e.stopPropagation()}>
									<Checkbox
										checked={isSelected(item.id)}
										onCheckedChange={() => toggleSelect(item.id)}
										aria-label={m.oncall_select_row()}
									/>
								</Table.Cell>
							{/if}
							<Table.Cell>
								<div class="flex items-center gap-1">
									<PageBadges severity={item.severity} urgency={item.urgency} fallback />
								</div>
							</Table.Cell>
							<Table.Cell class="max-w-xs">
								<div class="truncate font-medium">{item.subject || '—'}</div>
								{#if item.ruleName}
									<div class="truncate text-xs text-muted-foreground">{item.ruleName}</div>
								{/if}
							</Table.Cell>
							<Table.Cell class="whitespace-nowrap">{levelLabel(item)}</Table.Cell>
							<Table.Cell class="whitespace-nowrap text-muted-foreground"
								>{formatRelativeTimeAgo(item.createdAt)}</Table.Cell
							>
							<Table.Cell>{item.eventCount}</Table.Cell>
							{#if showStatus}
								<Table.Cell>
									<PageBadges status={item.status} />
								</Table.Cell>
							{/if}
							{#if showAcknowledged}
								<Table.Cell class="whitespace-nowrap">
									{#if item.acknowledgedAt}
										<div>{ackLabel(item)}</div>
										<div class="text-xs text-muted-foreground">
											{formatDateTime(item.acknowledgedAt, { format: 'short' })}
										</div>
									{:else}
										<span class="text-muted-foreground">—</span>
									{/if}
								</Table.Cell>
							{/if}
							{#if showResolved}
								<Table.Cell class="whitespace-nowrap">
									{#if item.resolvedAt}
										<div>{resolvedLabel(item)}</div>
										<div class="text-xs text-muted-foreground">
											{formatDateTime(item.resolvedAt, { format: 'short' })}
										</div>
									{:else}
										<span class="text-muted-foreground">—</span>
									{/if}
								</Table.Cell>
							{/if}
							{#if showActions}
								<Table.Cell class="text-right">
									<div class="flex justify-end gap-1">
										{#if item.status === 'open'}
											<Button
												variant="ghost"
												size="icon"
												title={m.oncall_action_acknowledge()}
												onclick={(e) => acknowledge(item, e)}
											>
												<Check class="h-4 w-4" />
											</Button>
										{/if}
										{#if item.status !== 'resolved'}
											<Button
												variant="ghost"
												size="icon"
												title={m.oncall_action_resolve()}
												onclick={(e) => resolve(item, e)}
											>
												<CheckCheck class="h-4 w-4" />
											</Button>
										{/if}
									</div>
								</Table.Cell>
							{/if}
						</Table.Row>
					{/each}
				</Table.Body>
			{/if}
		</Table.Root>
	</TableContainer>

	<PaginationFooter
		{currentPage}
		{totalPages}
		{pageSize}
		totalItems={total}
		onPageChange={handlePageChange}
		onPageSizeChange={handlePageSizeChange}
		itemLabel={m.oncall_item_label_page()}
	/>
</div>

<PageDetailSheet bind:open={sheetOpen} pageId={selectedPageId} onChanged={loadPages} />
<ResolvePageDialog bind:open={resolveDialogOpen} pages={resolveTargets} onResolved={loadPages} />
<AcknowledgePagesDialog
	bind:open={ackDialogOpen}
	pages={selectedOpenPages}
	onAcknowledged={loadPages}
/>
