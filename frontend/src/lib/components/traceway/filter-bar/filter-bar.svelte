<script lang="ts">
	import { tick, untrack, type Snippet } from 'svelte';
	import { page } from '$app/state';
	import SavedFiltersMenu from '../saved-filters-menu.svelte';
	import type { ChipFilterPage, ExplorerPage, SavedFilter } from '$lib/utils/saved-filters';
	import { savedChipQuery, restoreSavedChips } from './saved-chips';
	import QuickFilter from './quick-filter.svelte';
	import { getCurrentUserFromToken } from '$lib/state/auth.svelte';
	import { projectsState } from '$lib/state/projects.svelte';
	import { withoutNewHistoryEntry } from '$lib/utils/url-params';
	import { asQuery, ordered, type Chip, type Suggestions } from './query';
	import { canRestore, queryKey, readChips, rememberChips, rememberRecent } from './query-memory';
	import {
		type SuggestionModes,
		readSuggestionModes,
		saveSuggestionModes,
		suggestionKey
	} from './suggestion-mode';
	import type { AttributeFilter } from '$lib/utils/attribute-filters';
	import type { FieldFilter } from '$lib/utils/field-filters';
	import {
		type AttributeConfig,
		type FilterApply,
		type FilterField,
		type FilterValues
	} from './fields';
	import * as m from '$lib/paraglide/messages';

	type Props = {
		suggest?: Suggestions;
		section?: string;
		// Explorer pages also keep the order in their shareable URL.
		order?: Chip[];
		// Logs and Spans also store a chart and optional time range in their existing URL format.
		saved?:
			| ChipFilterPage
			| {
					page: ExplorerPage;
					currentQuery: string;
					namePlaceholder?: string;
					onApply: (filter: SavedFilter) => void;
			  };
		// The applied search text.
		search?: string;
		searchPlaceholder?: string;
		// What the text search looks at, as a pill names it ("Message").
		searchLabel?: string;
		// Pages without a search box (a filter-only list) pass false.
		showSearch?: boolean;
		fields?: readonly FilterField[];
		// The applied values of `fields`.
		values?: FilterValues;
		// Further filters on a field that already has one in `values`.
		fieldFilters?: readonly FieldFilter[];
		attributes?: AttributeConfig;
		onApply: (next: FilterApply) => void;
		disabled?: boolean;
		// Describe the scope of the search to screen readers.
		noun?: string;
		rangeLabel?: string;
		// Chart, saved filters: page tools at the right end of the pill row.
		actions?: Snippet;
		// The results the filters narrow.
		children?: Snippet;
	};

	let {
		section = '',
		order = $bindable<Chip[]>([]),
		saved,
		suggest,
		search = '',
		searchPlaceholder = m.shell_search_placeholder(),
		searchLabel,
		showSearch = true,
		fields = [],
		values = {},
		fieldFilters = [],
		attributes,
		onApply,
		disabled = false,
		noun = m.shell_filter_default_noun(),
		rangeLabel,
		actions: pageActions,
		children
	}: Props = $props();

	let quickFilter = $state<ReturnType<typeof QuickFilter>>();
	const description = $derived(
		!rangeLabel
			? m.shell_filters_applied_to({ noun })
			: rangeLabel.startsWith('the ')
				? m.shell_filters_applied_to_range({ noun, range: rangeLabel })
				: m.shell_filters_applied_to_range_the({ noun, range: rangeLabel })
	);
	const appliedAttrs = $derived(attributes?.filters ?? []);
	const schema = $derived({ fields, attributes, showSearch, searchLabel });
	const applied = $derived({
		search,
		values,
		attributes: [...appliedAttrs],
		fieldFilters: [...fieldFilters]
	});
	const chips = $derived(ordered(applied, fields, order));
	let restored = $state(false);
	let recent = $state.raw<Chip[][]>([]);
	// The same bar stays mounted from one endpoint or service to the next, so read the reactive URL.
	const scope = $derived(
		typeof window === 'undefined'
			? null
			: queryKey(
					page.url,
					getCurrentUserFromToken()?.userId,
					projectsState.currentProjectId,
					section
				)
	);
	const hasRemote = $derived(
		!!(suggest || attributes?.suggest || fields.some((f) => f.kind === 'select' && f.loadOptions))
	);
	const preferenceKey = $derived(
		hasRemote && typeof window !== 'undefined'
			? suggestionKey(
					getCurrentUserFromToken()?.userId,
					page.url.pathname.startsWith('/organization')
						? 'organization:' + page.url.searchParams.get('organizationId')
						: projectsState.currentProjectId || page.url.searchParams.get('projectId')
				)
			: null
	);
	let suggestionModes = $derived(readSuggestionModes(preferenceKey));
	function changeSuggestionModes(value: SuggestionModes) {
		suggestionModes = value;
		saveSuggestionModes(preferenceKey, suggestionModes);
	}

	// On a client navigation this bar's effects run before the page has read the new URL, so the
	// chips still belong to the previous scope. Wait for the page before reading or writing memory.
	let settled = $state<string | null>(untrack(() => scope));
	$effect(() => {
		const next = scope;
		void tick().then(() => {
			if (scope === next) settled = next;
		});
	});

	let initialized: string | null = null;
	let lastSelection = '';
	// An explicit URL takes precedence over local history. After initialization, also
	// remember filters applied from a result row or the Saved filters menu.
	$effect(() => {
		if (!scope || scope !== settled || disabled) return;
		const signature = JSON.stringify(chips);
		if (initialized === scope) {
			if (signature !== lastSelection) {
				lastSelection = signature;
				rememberChips(scope, chips);
				recent = rememberRecent(scope, chips);
			}
			return;
		}
		initialized = scope;
		restored = false;
		recent = rememberRecent(scope, chips);
		// A link or saved explorer query owns its order, including the default order.
		if (saved && typeof saved !== 'string' && chips.length) {
			lastSelection = signature;
			return;
		}
		const stored = readChips(scope);
		order = stored;
		lastSelection = JSON.stringify(ordered(applied, fields, stored));
		if (!stored.length || chips.length || !canRestore(new URL(window.location.href))) return;
		const result = asQuery(stored, schema, {}, true);
		if (typeof result === 'string') {
			rememberChips(scope, []);
			return;
		}
		restored = true;
		untrack(() => withoutNewHistoryEntry(() => onApply(result)));
	});
	export function openAttribute(seed: AttributeFilter) {
		quickFilter?.openAttribute(seed);
	}

	function run(next: FilterApply, nextOrder: Chip[]) {
		if (disabled) return false;
		order = nextOrder;
		restored = false;

		onApply(next);
		return true;
	}
	function applySaved(filter: SavedFilter) {
		if (!saved || disabled) return;
		if (typeof saved === 'string') {
			const next = restoreSavedChips(filter.query, schema);
			if (typeof next === 'string') return next;
			run(next.result, next.chips);
		} else {
			restored = false;
			saved.onApply(filter);
		}
		quickFilter?.reset();
	}
	function syncPreference(event: StorageEvent) {
		if (preferenceKey && (event.key === preferenceKey || event.key === null))
			suggestionModes = readSuggestionModes(preferenceKey);
	}
</script>

<svelte:window onstorage={syncPreference} />

{#key scope}
	<QuickFilter
		bind:this={quickFilter}
		{description}
		{chips}
		{applied}
		{schema}
		placeholder={searchPlaceholder}
		{disabled}
		{suggest}
		{suggestionModes}
		{restored}
		{recent}
		onModesChange={hasRemote ? changeSuggestionModes : undefined}
		{run}
	>
		{#snippet actions()}
			{@render pageActions?.()}
			{#if saved && projectsState.currentProjectId}
				<SavedFiltersMenu
					page={typeof saved === 'string' ? saved : saved.page}
					currentQuery={typeof saved === 'string' ? savedChipQuery(chips) : saved.currentQuery}
					namePlaceholder={typeof saved === 'string' ? undefined : saved.namePlaceholder}
					timeRangeLabel={typeof saved === 'string' ? undefined : rangeLabel}
					{fields}
					{searchLabel}
					onApply={applySaved}
					{disabled}
				/>
			{/if}
		{/snippet}
	</QuickFilter>
{/key}
{@render children?.()}
