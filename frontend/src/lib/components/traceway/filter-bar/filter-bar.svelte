<script lang="ts">
	import { untrack, type Snippet } from 'svelte';
	import QuickFilter from './quick-filter.svelte';
	import { getCurrentUserFromToken } from '$lib/state/auth.svelte';
	import { projectsState } from '$lib/state/projects.svelte';
	import { asQuery, ordered, type Chip, type Suggestions } from './query';
	import { canRestore, queryKey, readChips, rememberChips } from './query-memory';
	import { Plus } from '@lucide/svelte';
	import { Button } from '$lib/components/ui/button';

	import * as Sheet from '$lib/components/ui/sheet';
	import {
		attributeFiltersEqual,
		filterOperator,
		type AttributeFilter
	} from '$lib/utils/attribute-filters';
	import AttributeChip from './attribute-chip.svelte';
	import AttributeEditor from './attribute-editor.svelte';
	import FieldInput from './field-input.svelte';
	import {
		activeCount,
		clearedValues,
		fieldError,
		valuesEqual,
		type AttributeConfig,
		type FilterApply,
		type FilterField,
		type FilterOption,
		type FilterValues
	} from './fields';
	import * as m from '$lib/paraglide/messages';

	type Props = {
		suggest?: Suggestions;
		section?: string;
		// The applied search text. Go (or Enter) runs what is typed.
		search?: string;
		searchPlaceholder?: string;
		// Pages without a search box (a filter-only list) pass false.
		showSearch?: boolean;
		fields?: readonly FilterField[];
		// The applied values of `fields`.
		values?: FilterValues;
		attributes?: AttributeConfig;
		onApply: (next: FilterApply) => void;
		// True while the page's request is out. Nothing that runs a search (Go, Enter, Apply, a
		// pill's ×, Clear all) works until it answers, so the backend cannot be sent the same
		// search again and again.
		disabled?: boolean;
		// What the filters narrow, for the drawer's subtitle ("spans").
		noun?: string;
		// The time range the page shows, for the drawer's subtitle ("last 1h").
		rangeLabel?: string;
		// Chart, saved filters: page tools at the right end of the pill row.
		actions?: Snippet;
		// The results the filters narrow.
		children?: Snippet;
	};

	let {
		section = '',
		suggest,
		search = '',
		searchPlaceholder = m.shell_search_placeholder(),
		showSearch = true,
		fields = [],
		values = {},
		attributes,
		onApply,
		disabled = false,
		noun = m.shell_filter_default_noun(),
		rangeLabel,
		actions,
		children
	}: Props = $props();

	const uid = $props.id();
	const hasFilters = $derived(fields.length > 0 || !!attributes);
	const appliedAttrs = $derived(attributes?.filters ?? []);
	const schema = $derived({ fields, attributes, showSearch });
	const applied = $derived({ search, values, attributes: [...appliedAttrs] });
	let order = $state.raw<Chip[]>([]);
	const chips = $derived(ordered(applied, fields, order));
	let restored = $state(false);
	const scope = $derived(
		typeof window === 'undefined'
			? null
			: queryKey(
					new URL(window.location.href),
					getCurrentUserFromToken()?.userId,
					projectsState.currentProjectId,
					section
				)
	);
	let initialized: string | null = null;
	let lastSelection = '';
	// Открытая ссылка важнее браузерной памяти. После загрузки учитываем и фильтры,
	// применённые с самой строки результата или из Saved filters.
	$effect(() => {
		if (!scope || disabled) return;
		const signature = JSON.stringify(chips);
		if (initialized === scope) {
			if (signature !== lastSelection) {
				lastSelection = signature;
				rememberChips(scope, chips);
			}
			return;
		}
		initialized = scope;
		restored = false;
		const stored = readChips(scope);
		order = stored;
		lastSelection = JSON.stringify(ordered(applied, fields, stored));
		if (!stored.length || chips.length || !canRestore(new URL(window.location.href))) return;
		const result = asQuery(stored, schema);
		if (typeof result === 'string') {
			rememberChips(scope, []);
			return;
		}
		restored = true;
		untrack(() => onApply(result));
	});
	let draftValues = $derived<FilterValues>({ ...values });
	let draftAttrs = $derived<AttributeFilter[]>([...appliedAttrs]);

	const editorConfig = $derived.by(() => {
		if (!attributes || !suggest) return attributes;
		const load = suggest;
		return {
			...attributes,
			suggest: (
				prefix: readonly AttributeFilter[],
				key: string,
				query: string,
				signal: AbortSignal
			) =>
				load(
					{ search, values: draftValues, attributes: [...prefix] },
					{ key, search: query },
					signal
				)
		};
	});
	const invalid = $derived(fields.some((f) => fieldError(f, draftValues)));
	const changedFields = $derived(
		new Set(fields.filter((f) => !valuesEqual([f], draftValues, values)).map((f) => f.key))
	);
	const attrChanges = $derived(
		draftAttrs.filter((f) => !appliedAttrs.some((a) => attributeFiltersEqual(a, f))).length +
			appliedAttrs.filter((a) => !draftAttrs.some((f) => attributeFiltersEqual(a, f))).length
	);
	const changeCount = $derived(changedFields.size + attrChanges);
	const draftCount = $derived(activeCount(fields, draftValues, draftAttrs));

	let drawerOpen = $state(false);
	let focusKey = $state<string | null>(null);
	let attrEditor = $state(false);
	let editIndex = $state<number | null>(null);
	let attrSeed = $state<AttributeFilter | null>(null);
	let loadedOptions = $state<Record<string, FilterOption[]>>({});
	let loadingOptions = $state<Record<string, boolean>>({});
	let failedOptions = $state<Record<string, boolean>>({});
	let loadRound = 0;

	// Fields whose values come from the data are asked again on every open, so a drawer
	// opened after the time range changed offers what that range holds.
	function loadFieldOptions() {
		const round = ++loadRound;
		for (const field of fields) {
			if (field.kind !== 'select' || !field.loadOptions) continue;
			const key = field.key;
			loadingOptions = { ...loadingOptions, [key]: true };
			failedOptions = { ...failedOptions, [key]: false };
			field
				.loadOptions()
				.then((options) => {
					if (round === loadRound) loadedOptions = { ...loadedOptions, [key]: options };
				})
				.catch(() => {
					// The field keeps the options it had; the applied value stays pickable.
					if (round === loadRound) failedOptions = { ...failedOptions, [key]: true };
				})
				.finally(() => {
					if (round === loadRound) loadingOptions = { ...loadingOptions, [key]: false };
				});
		}
	}

	function run(next: FilterApply, nextOrder = ordered(next, fields, chips)) {
		if (disabled) return false;
		order = nextOrder;
		restored = false;

		onApply(next);
		return true;
	}
	function apply() {
		if (invalid) return;
		const ran = run({
			search,
			values: { ...draftValues },
			attributes: [...draftAttrs]
		});
		if (ran) drawerOpen = false;
	}

	function resetDrawer() {
		draftValues = { ...values };
		draftAttrs = [...appliedAttrs];
		attrEditor = false;
		editIndex = null;
		attrSeed = null;
		focusKey = null;
	}

	function openDrawer(target: { seed?: AttributeFilter } = {}) {
		resetDrawer();
		if (target.seed) {
			editIndex = stageSeed(target.seed);
		}
		// With attributes as the only filters, Add filter goes straight to a new one.
		if (target.seed || fields.length === 0) {
			attrEditor = true;
			focusKey = 'attributes';
		}
		drawerOpen = true;
		loadFieldOptions();
	}

	// A filter from a value clicked in the results is staged at once, so Apply alone runs it,
	// and the editor opens on it for a change of operator or value first. One the page refuses
	// (past its limit) only fills the editor, whose Add filter then says why.
	function stageSeed(seed: AttributeFilter): number | null {
		const staged = draftAttrs.findIndex((f) => attributeFiltersEqual(f, seed));
		if (staged >= 0) return staged;
		const parsed = attributes?.parse(seed.key, seed.value, filterOperator(seed), draftAttrs, null);
		if (!parsed || typeof parsed === 'string') {
			attrSeed = seed;
			return null;
		}
		draftAttrs = [...draftAttrs, parsed];
		return draftAttrs.length - 1;
	}

	// For a value clicked in the results.
	export function openAttribute(seed: AttributeFilter) {
		openDrawer({ seed });
	}

	// A seeded attribute opens with focus in its editor.
	function focusTarget(e: Event) {
		if (!focusKey) return;
		const box = document.getElementById(`${uid}-${focusKey}`);
		const el = box?.querySelector<HTMLElement>('[data-filter-input], input');
		if (box && el) {
			e.preventDefault();
			el.focus({ preventScroll: true });
			box.scrollIntoView({ block: 'nearest' });
		}
	}

	function clearDrafts() {
		draftValues = clearedValues(fields, draftValues);
		draftAttrs = [];
		attrEditor = false;
		editIndex = null;
	}

	function submitAttr(filter: AttributeFilter, index: number | null) {
		draftAttrs =
			index === null
				? [...draftAttrs, filter]
				: draftAttrs.map((f, i) => (i === index ? filter : f));
		editIndex = null;
		attrSeed = null;
		attrEditor = false;
	}

	function removeDraftAttr(index: number) {
		draftAttrs = draftAttrs.filter((_, i) => i !== index);
		if (editIndex === index) {
			editIndex = null;
			attrEditor = false;
		}
	}

	function isApplied(f: AttributeFilter) {
		return appliedAttrs.some((a) => attributeFiltersEqual(a, f));
	}
</script>

{#key scope}
	<QuickFilter
		{chips}
		{applied}
		{schema}
		placeholder={searchPlaceholder}
		{disabled}
		{actions}
		{suggest}
		{restored}
		options={loadedOptions}
		loadOptions={loadFieldOptions}
		{openDrawer}
		{run}
	/>
{/key}
{@render children?.()}

{#if hasFilters}
	<Sheet.Root
		bind:open={drawerOpen}
		onOpenChange={(open) => {
			if (!open) resetDrawer();
		}}
	>
		<Sheet.Content side="right" class="w-full gap-0 sm:max-w-md" onOpenAutoFocus={focusTarget}>
			<Sheet.Header class="border-b">
				<Sheet.Title>{m.shell_filters_title()}</Sheet.Title>
				<Sheet.Description>
					{!rangeLabel
						? m.shell_filters_applied_to({ noun })
						: rangeLabel.startsWith('the ')
							? m.shell_filters_applied_to_range({ noun, range: rangeLabel })
							: m.shell_filters_applied_to_range_the({ noun, range: rangeLabel })}
				</Sheet.Description>
			</Sheet.Header>
			<div class="flex-1 space-y-5 overflow-y-auto p-4">
				{#each fields as field (field.key)}
					<FieldInput
						{field}
						id="{uid}-{field.key}"
						highlight={focusKey === field.key}
						changed={changedFields.has(field.key)}
						options={loadedOptions[field.key]}
						loading={loadingOptions[field.key] ?? false}
						failed={failedOptions[field.key] ?? false}
						values={draftValues}
						onChange={(v) => (draftValues = v)}
						onSubmit={apply}
					/>
				{/each}
				{#if attributes}
					<div
						id="{uid}-attributes"
						class="space-y-2 rounded-md {focusKey === 'attributes'
							? 'ring-2 ring-primary/40 ring-offset-4 ring-offset-background'
							: ''}"
					>
						<span class="text-xs font-medium">{m.shell_attributes()}</span>
						{#if attributes.hint}
							<p class="text-xs text-muted-foreground">{attributes.hint}</p>
						{/if}
						<div class="flex flex-wrap items-center gap-2">
							{#each draftAttrs as f, i (i)}
								<AttributeChip
									filter={f}
									pending={!isApplied(f)}
									onEdit={() => {
										editIndex = i;
										attrSeed = null;
										attrEditor = true;
									}}
									onRemove={() => removeDraftAttr(i)}
								/>
							{/each}
							{#if !attrEditor}
								<button
									type="button"
									class="inline-flex h-6 items-center gap-1 rounded-full border border-dashed border-muted-foreground/60 px-3 text-xs font-medium text-muted-foreground transition-colors hover:border-foreground hover:text-foreground"
									onclick={() => {
										editIndex = null;
										attrSeed = null;
										attrEditor = true;
									}}
								>
									<Plus class="h-3 w-3" />
									{m.shell_filter_add_attribute()}
								</button>
							{/if}
						</div>
						{#if attrEditor}
							<div class="rounded-md border bg-muted/30 p-3">
								<p class="mb-2 text-xs text-muted-foreground">
									{editIndex !== null
										? m.shell_filter_edit_attribute()
										: m.shell_filter_new_attribute()}
								</p>
								<!-- A fresh editor per filter, so an error shown for one does not stay on the next. -->
								{#key editIndex}
									<AttributeEditor
										config={editorConfig ?? attributes}
										filters={draftAttrs}
										{editIndex}
										seed={attrSeed}
										onSubmit={submitAttr}
										onCancel={() => {
											attrEditor = false;
											editIndex = null;
											attrSeed = null;
										}}
									/>
								{/key}
							</div>
						{/if}
					</div>
				{/if}
			</div>
			<Sheet.Footer class="flex-row items-center justify-between gap-2 border-t">
				{#if draftCount > 0}
					<Button variant="ghost" class="h-9" onclick={clearDrafts}>{m.shell_clear_all()}</Button>
				{:else}
					<span></span>
				{/if}
				<Button class="h-9" onclick={apply} {disabled}>
					{changeCount > 0
						? changeCount === 1
							? m.shell_filter_apply_change_one({ count: changeCount })
							: m.shell_filter_apply_change_other({ count: changeCount })
						: m.shell_apply()}
				</Button>
			</Sheet.Footer>
		</Sheet.Content>
	</Sheet.Root>
{/if}
