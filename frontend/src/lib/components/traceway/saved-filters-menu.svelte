<script lang="ts">
	import { onMount } from 'svelte';
	import type { FilterField } from './filter-bar/fields';
	import { toast } from 'svelte-sonner';
	import {
		Bookmark,
		BookmarkCheck,
		LockKeyhole,
		Users,
		Check,
		ChevronDown,
		Pencil,
		Plus,
		Trash2
	} from '@lucide/svelte';
	import { api } from '$lib/api';
	import { projectsState } from '$lib/state/projects.svelte';
	import { getErrorMessage } from '$lib/utils/errors';
	import * as Popover from '$lib/components/ui/popover';
	import * as AlertDialog from '$lib/components/ui/alert-dialog';
	import { Button } from '$lib/components/ui/button';
	import { Input } from '$lib/components/ui/input';
	import { Checkbox } from '$lib/components/ui/checkbox';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import FormField from '$lib/components/traceway/form-field.svelte';
	import ConfirmDeleteDialog from '$lib/components/traceway/confirm-delete-dialog.svelte';
	import {
		describeSavedFilter,
		hasTimeRange,
		savedFilterMatcher,
		normalizeQuery,
		type SavedFilter,
		type SavedFilterPage
	} from '$lib/utils/saved-filters';
	import * as m from '$lib/paraglide/messages';

	let {
		page,
		currentQuery,
		timeRangeLabel,
		fields,
		searchLabel,
		namePlaceholder = m.shell_saved_filters_name_placeholder(),
		onApply,
		disabled = false
	}: {
		page: SavedFilterPage;
		// Only committed conditions belong in a saved filter.
		currentQuery: string;
		timeRangeLabel?: string;
		fields: readonly FilterField[];
		searchLabel?: string;
		namePlaceholder?: string;
		onApply: (filter: SavedFilter) => string | void;
		// True while the page's search is out: a saved filter cannot run another until it answers.
		disabled?: boolean;
	} = $props();

	let filters = $state.raw<SavedFilter[]>([]);
	let loadError = $state('');
	let open = $state(false);

	let saveOpen = $state(false);
	let editing = $state<SavedFilter | null>(null);
	let deleting = $state<SavedFilter | null>(null);
	let deleteOpen = $state(false);
	let name = $state('');
	let personal = $state(true);
	let snapshot = $state('');
	let applyError = $state('');
	const groups = $derived([
		{
			personal: true,
			label: m.shell_saved_filters_personal(),
			items: filters.filter((f) => f.ownerId != null)
		},
		{
			personal: false,
			label: m.shell_saved_filters_shared(),
			items: filters.filter((f) => f.ownerId == null)
		}
	]);

	function describe(query: string) {
		return describeSavedFilter(query, page, fields, searchLabel).join(' · ');
	}
	let includeTime = $state(false);
	let replaceFilters = $state(false);
	let dialogError = $state('');
	let busy = $state(false);

	const canWrite = $derived(projectsState.canWriteCurrentProject);
	let selectedId = $state<number | null>(null);
	const match = $derived(savedFilterMatcher(page, filters));
	const active = $derived(match(currentQuery, selectedId));
	const nothingToSave = $derived(normalizeQuery(currentQuery, page, false) === '');

	const savePreview = $derived(describe(normalizeQuery(snapshot, page, includeTime)));

	async function loadFilters() {
		try {
			const response = (await api.get(`/saved-filters?page=${page}`, {
				projectId: projectsState.currentProjectId ?? undefined
			})) as { data: SavedFilter[] };
			filters = response.data ?? [];
			loadError = '';
		} catch (e) {
			loadError = getErrorMessage(e) || m.shell_saved_filters_load_failed();
		}
	}

	onMount(() => {
		loadFilters();
	});

	function openSave() {
		personal = true;
		snapshot = currentQuery;
		applyError = '';
		name = '';
		includeTime = false;
		dialogError = '';
		editing = null;
		open = false;
		saveOpen = true;
	}

	function openEdit(filter: SavedFilter) {
		snapshot = currentQuery;
		personal = filter.ownerId != null;
		applyError = '';
		name = filter.name;
		replaceFilters = false;
		includeTime = hasTimeRange(filter.query);
		dialogError = '';
		editing = filter;
		open = false;
		saveOpen = true;
	}

	function openDelete(filter: SavedFilter) {
		deleting = filter;
		dialogError = '';
		open = false;
		deleteOpen = true;
	}

	async function submit() {
		if (busy) return;
		busy = true;
		dialogError = '';
		try {
			if (editing) {
				const body: { name: string; query?: string } = { name };
				if (replaceFilters) body.query = normalizeQuery(snapshot, page, includeTime);
				await api.put(`/saved-filters/${editing.id}`, body, {
					projectId: projectsState.currentProjectId ?? undefined
				});
				if (replaceFilters) selectedId = editing.id;
				toast.success(m.shell_saved_filters_updated_toast(), { position: 'top-center' });
			} else {
				const created = (await api.post(
					'/saved-filters',
					{
						page,
						name,
						visibility: personal ? 'personal' : 'shared',
						query: normalizeQuery(snapshot, page, includeTime)
					},
					{ projectId: projectsState.currentProjectId ?? undefined }
				)) as { id: number };
				selectedId = created.id;
				toast.success(m.shell_saved_filters_created_toast(), { position: 'top-center' });
			}
			saveOpen = false;
			await loadFilters();
		} catch (e) {
			dialogError = getErrorMessage(e) || m.shell_saved_filters_save_failed();
		} finally {
			busy = false;
		}
	}

	async function confirmDelete() {
		if (!deleting || busy) return;
		busy = true;
		dialogError = '';
		try {
			await api.delete(`/saved-filters/${deleting.id}`, {
				projectId: projectsState.currentProjectId ?? undefined
			});
			toast.success(m.shell_saved_filters_deleted_toast(), { position: 'top-center' });
			deleteOpen = false;
			await loadFilters();
		} catch (e) {
			dialogError = getErrorMessage(e) || m.shell_saved_filters_delete_failed();
		} finally {
			busy = false;
		}
	}

	function apply(filter: SavedFilter) {
		if (disabled) return;
		applyError = onApply(filter) || '';
		if (!applyError) {
			selectedId = filter.id;
			open = false;
		}
	}

	function handleNameKeydown(e: KeyboardEvent) {
		if (e.key === 'Enter' && !busy) {
			e.preventDefault();
			submit();
		}
	}
</script>

<Popover.Root
	bind:open
	onOpenChange={(next) => {
		if (!next) applyError = '';
	}}
>
	<Popover.Trigger
		class="inline-flex h-10.5 max-w-64 cursor-pointer items-center gap-1.5 rounded-[11px] border px-3 text-sm font-medium whitespace-nowrap transition-colors @max-[620px]:h-11 @max-[620px]:border-transparent @max-[620px]:px-2 {active
			? 'border-primary/40 bg-primary/10 text-primary dark:text-brand'
			: 'border-input text-foreground/80 hover:bg-muted hover:text-foreground @max-[620px]:text-muted-foreground'}"
		aria-label={m.shell_saved_filters_title()}
	>
		{#if active}
			<BookmarkCheck class="size-4 shrink-0" />
			<span class="truncate">{active.name}</span>
		{:else}
			<Bookmark class="size-4 shrink-0 text-muted-foreground" />
			{m.shell_saved_filters_title()}
			{#if filters.length > 0}
				<span class="rounded-md bg-muted px-1.5 text-xs leading-5 font-semibold tabular-nums"
					>{filters.length}</span
				>
			{/if}
		{/if}
		<ChevronDown class="size-3.5 shrink-0 opacity-60" />
	</Popover.Trigger>
	<Popover.Content align="end" collisionPadding={12} class="w-96 max-w-[calc(100vw-1.5rem)] p-0">
		<div class="border-b px-3 py-2">
			<p class="text-sm font-medium">{m.shell_saved_filters_title()}</p>
		</div>
		{#if applyError}
			<p role="alert" class="px-3 py-2 text-xs text-destructive">{applyError}</p>
		{/if}
		{#if loadError}
			<p class="px-3 py-4 text-xs text-red-500">{loadError}</p>
		{:else if filters.length === 0}
			<p class="px-3 py-4 text-xs text-muted-foreground">
				{m.shell_saved_filters_empty()}
			</p>
		{:else}
			<div class="max-h-[min(20rem,50dvh)] overflow-y-auto">
				{#each groups as group (group.label)}
					{#if group.items.length}
						<section class="py-1 not-first:border-t" aria-label={group.label}>
							<h3
								class="flex items-center gap-1.5 px-3 py-1.5 text-xs font-medium text-muted-foreground"
							>
								{#if group.personal}<LockKeyhole class="size-3.5" />{:else}<Users
										class="size-3.5"
									/>{/if}
								{group.label}
							</h3>
							<ul>
								{#each group.items as filter (filter.id)}
									{@const preview = describe(filter.query)}
									<li class="group flex items-start gap-1 px-1">
										<button
											type="button"
											class="flex min-w-0 flex-1 items-start gap-2 rounded-md px-2 py-1.5 text-left hover:bg-muted disabled:pointer-events-none disabled:opacity-50"
											{disabled}
											onclick={() => apply(filter)}
										>
											<Check
												class="mt-0.5 h-3.5 w-3.5 shrink-0 {active?.id === filter.id
													? 'text-primary'
													: 'opacity-0'}"
											/>
											<span class="min-w-0">
												<span class="block truncate text-sm">{filter.name}</span>
												<span class="block truncate text-xs text-muted-foreground" title={preview}>
													{preview}
												</span>
												{#if !group.personal && filter.createdByName}
													<span class="block text-[11px] text-muted-foreground/80">
														{m.shell_saved_filters_by({ name: filter.createdByName })}
													</span>
												{/if}
											</span>
										</button>
										{#if group.personal || canWrite}
											<div
												class="flex shrink-0 items-center gap-0.5 pt-1.5 opacity-100 md:opacity-0 md:group-focus-within:opacity-100 md:group-hover:opacity-100"
											>
												<button
													type="button"
													class="rounded p-1 text-muted-foreground hover:bg-muted hover:text-foreground"
													aria-label={m.shell_saved_filters_edit_aria({ name: filter.name })}
													title={m.shell_saved_filters_rename_or_replace()}
													onclick={() => openEdit(filter)}
												>
													<Pencil class="h-3.5 w-3.5" />
												</button>
												<button
													type="button"
													class="rounded p-1 text-muted-foreground hover:bg-muted hover:text-red-500"
													aria-label={m.shell_saved_filters_delete_aria({ name: filter.name })}
													title={m.shell_delete()}
													onclick={() => openDelete(filter)}
												>
													<Trash2 class="h-3.5 w-3.5" />
												</button>
											</div>
										{/if}
									</li>
								{/each}
							</ul>
						</section>
					{/if}
				{/each}
			</div>
		{/if}
		<div class="border-t p-2">
			<Button
				variant="ghost"
				size="sm"
				class="w-full justify-start"
				onclick={openSave}
				disabled={nothingToSave || disabled}
				title={nothingToSave ? m.shell_saved_filters_nothing_to_save() : undefined}
			>
				<Plus class="h-4 w-4" />
				{m.shell_saved_filters_save_current()}
			</Button>
		</div>
	</Popover.Content>
</Popover.Root>

<AlertDialog.Root open={saveOpen} onOpenChange={(o) => (saveOpen = o)}>
	<AlertDialog.Content class="max-h-[90dvh] overflow-y-auto">
		<AlertDialog.Header>
			<AlertDialog.Title
				>{editing
					? m.shell_saved_filters_edit_title()
					: m.shell_saved_filters_save_title()}</AlertDialog.Title
			>
			<AlertDialog.Description>
				{personal ? m.shell_saved_filters_personal_hint() : m.shell_saved_filters_shared_hint()}
			</AlertDialog.Description>
		</AlertDialog.Header>
		<div class="flex flex-col gap-3">
			<FormField label={m.shell_name()}>
				<Input placeholder={namePlaceholder} bind:value={name} onkeydown={handleNameKeydown} />
			</FormField>
			{#if !editing && canWrite}
				<fieldset
					class="flex rounded-lg border bg-muted p-1"
					aria-label={m.shell_saved_filters_visibility()}
				>
					{#each groups as group (group.label)}
						<label
							class="flex min-h-8 flex-1 cursor-pointer items-center justify-center gap-1.5 rounded-md px-2 text-sm has-checked:bg-background has-checked:shadow-xs has-focus-visible:ring-2 has-focus-visible:ring-ring"
						>
							<input
								class="sr-only"
								type="radio"
								name="visibility"
								value={group.personal}
								bind:group={personal}
								disabled={busy}
							/>
							{#if group.personal}<LockKeyhole class="size-3.5" />{:else}<Users
									class="size-3.5"
								/>{/if}
							{group.label}
						</label>
					{/each}
				</fieldset>
			{/if}
			{#if editing}
				<label class="flex cursor-pointer items-start gap-2 text-sm">
					<Checkbox
						checked={replaceFilters}
						onCheckedChange={(checked) => (replaceFilters = checked === true)}
						class="mt-0.5"
					/>
					<span>
						{m.shell_saved_filters_replace_label()}
						<span class="block text-xs text-muted-foreground">
							{m.shell_saved_filters_replace_hint()}
						</span>
					</span>
				</label>
			{/if}
			{#if !editing || replaceFilters}
				{#if timeRangeLabel}
					<label class="flex cursor-pointer items-start gap-2 text-sm">
						<Checkbox
							checked={includeTime}
							onCheckedChange={(checked) => (includeTime = checked === true)}
							class="mt-0.5"
						/>
						<span>
							{m.shell_saved_filters_include_time({ range: timeRangeLabel })}
							<span class="block text-xs text-muted-foreground">
								{m.shell_saved_filters_include_time_hint()}
							</span>
						</span>
					</label>
				{/if}
				<div class="rounded-md bg-muted px-3 py-2">
					<p class="mb-1 text-xs font-medium text-muted-foreground">
						{m.shell_saved_filters_saves()}
					</p>
					<p class="text-sm wrap-anywhere">{savePreview}</p>
				</div>
			{/if}
			<ErrorAlert error={dialogError || null} />
		</div>
		<AlertDialog.Footer>
			<Button variant="outline" onclick={() => (saveOpen = false)} disabled={busy}
				>{m.shell_cancel()}</Button
			>
			{#if editing}
				<Button onclick={submit} disabled={busy}>
					<Check class="h-4 w-4" />
					{m.shell_saved_filters_update_btn()}
				</Button>
			{:else}
				<Button variant="success" onclick={submit} disabled={busy}>
					<Plus class="h-4 w-4" />
					{m.shell_saved_filters_new_btn()}
				</Button>
			{/if}
		</AlertDialog.Footer>
	</AlertDialog.Content>
</AlertDialog.Root>

<ConfirmDeleteDialog
	bind:open={deleteOpen}
	entity={m.shell_saved_filters_entity()}
	description={deleting
		? deleting.ownerId == null
			? m.shell_saved_filters_delete_confirm_desc({ name: deleting.name })
			: m.shell_saved_filters_delete_personal({ name: deleting.name })
		: undefined}
	error={dialogError || null}
	loading={busy}
	onConfirm={confirmDelete}
/>
