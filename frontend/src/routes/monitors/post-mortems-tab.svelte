<script lang="ts">
	import { onMount } from 'svelte';
	import { SvelteURLSearchParams } from 'svelte/reactivity';
	import * as Table from '$lib/components/ui/table';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import { TableEmptyState } from '$lib/components/ui/table-empty-state';
	import { PaginationFooter } from '$lib/components/ui/pagination-footer';
	import { Badge } from '$lib/components/ui/badge';
	import EmptyState from '$lib/components/traceway/empty-state.svelte';
	import TableContainer from '$lib/components/traceway/table-container.svelte';
	import {
		FilterBar,
		type FilterApply,
		type FilterField
	} from '$lib/components/traceway/filter-bar';
	import NewPostMortemDialog from './new-post-mortem-dialog.svelte';
	import { FileText, Link2 } from '@lucide/svelte';
	import { api } from '$lib/api';
	import { resolve } from '$app/paths';
	import { createRowClickHandler } from '$lib/utils/navigation';
	import { formatRelativeTimeAgo } from '$lib/utils/formatters';
	import { projectsState } from '$lib/state/projects.svelte';
	import { type PostMortemListItem } from '$lib/state/monitors.svelte';
	import * as m from '$lib/paraglide/messages';

	let items = $state<PostMortemListItem[]>([]);
	let loading = $state(true);
	let error = $state('');
	let searchQuery = $state('');
	let tagFilters = $state<string[]>([]);
	let currentPage = $state(1);
	let pageSize = $state(25);
	let total = $state(0);
	let totalPages = $state(0);

	const projectId = projectsState.currentProjectId;
	const canWrite = $derived(projectsState.canWriteCurrentProject);

	let createOpen = $state(false);

	export function openCreate() {
		createOpen = true;
	}

	let loadSeq = 0;

	async function load() {
		if (projectId === null) return;
		const seq = ++loadSeq;
		loading = true;
		error = '';
		try {
			const params = new SvelteURLSearchParams();
			if (searchQuery.trim()) params.set('search', searchQuery.trim());
			for (const tag of tagFilters) params.append('tag', tag);
			params.set('page', String(currentPage));
			params.set('pageSize', String(pageSize));
			const res = await api.get(`/post-mortems?${params}`, { projectId: projectId ?? undefined });
			if (seq !== loadSeq) return;
			items = res.data || [];
			total = res.pagination?.total || 0;
			totalPages = res.pagination?.totalPages || 0;
		} catch (e) {
			if (seq !== loadSeq) return;
			error = e instanceof Error ? e.message : m.monitors_pm_load_error();
		} finally {
			if (seq === loadSeq) loading = false;
		}
	}

	onMount(load);

	// Tags never contain a comma (the backend strips it on save), so a comma list round-trips.
	const filterFields = $derived<FilterField[]>([
		{
			kind: 'text',
			key: 'tags',
			examples: [...new Set(items.flatMap((item) => item.tags))],
			label: m.monitors_pm_filter_tags(),
			placeholder: m.monitors_pm_filter_tags_placeholder(),
			hint: m.monitors_pm_filter_tags_hint()
		}
	]);
	const filterValues = $derived({ tags: tagFilters.join(', ') });

	function parseTags(value: string): string[] {
		const tags = value
			.split(',')
			.map((t) => t.trim().toLowerCase())
			.filter((t) => t !== '');
		return tags.filter((t, i) => tags.indexOf(t) === i);
	}

	function handleFilterApply(next: FilterApply) {
		searchQuery = next.search;
		tagFilters = parseTags(next.values.tags ?? '');
		currentPage = 1;
		load();
	}

	function toggleTag(tag: string) {
		tagFilters = tagFilters.includes(tag)
			? tagFilters.filter((t) => t !== tag)
			: [...tagFilters, tag];
		currentPage = 1;
		load();
	}

	const hasFilters = $derived(searchQuery.trim() !== '' || tagFilters.length > 0);
</script>

<div class="space-y-4">
	<FilterBar
		saved="post-mortems"
		section="post-mortems"
		search={searchQuery}
		searchPlaceholder={m.monitors_pm_search_placeholder()}
		fields={filterFields}
		values={filterValues}
		onApply={handleFilterApply}
		disabled={loading}
		noun={m.monitors_pm_filter_noun()}
	>
		{#if loading}
			<div class="flex h-48 items-center justify-center">
				<LoadingCircle size="xlg" />
			</div>
		{:else if error}
			<div class="rounded-md border py-16 text-center text-red-500">{error}</div>
		{:else if items.length === 0 && !hasFilters}
			{#if canWrite}
				<EmptyState
					message={m.monitors_pm_empty_write()}
					actionLabel={m.monitors_pm_empty_action()}
					onAction={openCreate}
				/>
			{:else}
				<EmptyState message={m.monitors_pm_empty_readonly()} />
			{/if}
		{:else}
			<TableContainer>
				<Table.Root>
					<Table.Header>
						<Table.Row>
							<Table.Head>{m.monitors_pm_field_title()}</Table.Head>
							<Table.Head>{m.monitors_pm_filter_tags()}</Table.Head>
							<Table.Head class="w-[110px]">{m.monitors_pm_col_incident()}</Table.Head>
							<Table.Head class="w-[140px]">{m.monitors_pm_col_updated()}</Table.Head>
						</Table.Row>
					</Table.Header>
					<Table.Body>
						{#if items.length === 0}
							<TableEmptyState colspan={4} message={m.monitors_pm_empty_search()} />
						{:else}
							{#each items as item (item.id)}
								<Table.Row
									class="cursor-pointer"
									onclick={createRowClickHandler(resolve(`/monitors/post-mortems/${item.id}`))}
								>
									<Table.Cell>
										<div class="flex items-center gap-2 font-medium">
											<FileText class="size-4 shrink-0 text-muted-foreground" />
											{item.title}
										</div>
									</Table.Cell>
									<Table.Cell>
										{#if item.tags.length > 0}
											<div class="flex flex-wrap gap-1">
												{#each item.tags as tag (tag)}
													<button
														type="button"
														class="cursor-pointer"
														title={m.monitors_pm_filter_by_tag({ tag })}
														onclick={(e) => {
															e.stopPropagation();
															toggleTag(tag);
														}}
													>
														<Badge variant={tagFilters.includes(tag) ? 'default' : 'secondary'}>
															{tag}
														</Badge>
													</button>
												{/each}
											</div>
										{:else}
											<span class="text-muted-foreground">—</span>
										{/if}
									</Table.Cell>
									<Table.Cell>
										{#if item.incidentId}
											<span class="flex items-center gap-1 text-sm text-muted-foreground">
												<Link2 class="size-3.5" />
												{m.monitors_pm_linked()}
											</span>
										{:else}
											<span class="text-muted-foreground">—</span>
										{/if}
									</Table.Cell>
									<Table.Cell class="text-muted-foreground">
										<div>{formatRelativeTimeAgo(item.updatedAt)}</div>
										{#if item.updatedByName || item.createdByName}
											<div class="text-xs">
												{m.monitors_pm_by_author({
													name: item.updatedByName || item.createdByName || ''
												})}
											</div>
										{/if}
									</Table.Cell>
								</Table.Row>
							{/each}
						{/if}
					</Table.Body>
				</Table.Root>
			</TableContainer>

			<PaginationFooter
				{currentPage}
				{totalPages}
				{pageSize}
				totalItems={total}
				onPageChange={(page) => {
					currentPage = page;
					load();
				}}
				onPageSizeChange={(size) => {
					pageSize = size;
					currentPage = 1;
					load();
				}}
				{loading}
				itemLabel={m.monitors_pm_item_label()}
			/>
		{/if}
	</FilterBar>
</div>

<NewPostMortemDialog bind:open={createOpen} />
