<script lang="ts">
	import JSONTree from '@sveltejs/svelte-json-tree';
	import { ChartLine, Filter, FilterX } from '@lucide/svelte';
	import CopyButton from '$lib/components/traceway/copy-button.svelte';
	import FilterOperatorMenu from '$lib/components/traceway/filter-operator-menu.svelte';
	import * as DropdownMenu from '$lib/components/ui/dropdown-menu';
	import {
		operatorFlags,
		operatorOption,
		operatorOptions,
		type FilterOperator,
		type OperatorOption
	} from '$lib/utils/attribute-filters';
	import * as m from '$lib/paraglide/messages';

	let {
		title,
		value,
		onFilterToggle,
		activeOperator = null,
		onFilterOperator,
		operators = operatorOptions,
		onChart
	}: {
		title: string;
		value: string;
		onFilterToggle?: () => void;
		activeOperator?: FilterOperator | null;
		// Opens the operator menu instead of toggling; null clears the filter.
		onFilterOperator?: (operator: FilterOperator | null) => void;
		operators?: readonly OperatorOption[];
		// Adds "Chart values" to the operator menu.
		onChart?: () => void;
	} = $props();

	// Hidden-until-hover only where hovering exists: always visible on small
	// screens and coarse (touch) pointers, hover-revealed on md+ fine pointers.
	const hoverRevealClass =
		'opacity-100 md:opacity-0 md:group-hover:opacity-100 md:focus-visible:opacity-100 md:pointer-coarse:opacity-100';

	const tileFilterState = $derived(
		activeOperator === null ? 'none' : operatorFlags(activeOperator).exclude ? 'exclude' : 'include'
	);

	const activeOption = $derived(activeOperator ? operatorOption(activeOperator) : undefined);

	const filterTitle = $derived(
		!activeOption
			? m.shell_attributes_filter_by_value()
			: onFilterOperator
				? m.shell_attributes_filter_change({ operator: activeOption.label.toLowerCase() })
				: m.shell_attributes_filter_clear()
	);

	const filterButtonClass = $derived(
		`transition-opacity ${
			tileFilterState === 'none'
				? `${hoverRevealClass} text-muted-foreground hover:text-foreground`
				: tileFilterState === 'include'
					? 'text-blue-500 dark:text-blue-400'
					: 'text-red-500'
		}`
	);

	let showFull = $state(false);
	let clamped = $state(false);
	let valueEl = $state<HTMLElement | null>(null);

	$effect(() => {
		if (valueEl && !showFull) {
			clamped = valueEl.scrollHeight > valueEl.clientHeight + 1;
		}
	});

	const parsedJson = $derived.by(() => {
		try {
			const parsed = JSON.parse(value);
			if (typeof parsed === 'object' && parsed !== null) {
				return parsed;
			}
		} catch {
			// Not valid JSON
		}
		return null;
	});
</script>

<div class="group relative flex flex-col gap-1 rounded-md bg-muted p-3">
	<div class="flex items-center justify-between">
		<span class="text-xs font-medium text-muted-foreground">{title}</span>
		<div class="flex items-center gap-2">
			{#snippet filterIcon()}
				{#if tileFilterState === 'exclude'}
					<FilterX class="h-3.5 w-3.5" />
				{:else}
					<Filter class="h-3.5 w-3.5 {tileFilterState === 'include' ? 'fill-current' : ''}" />
				{/if}
			{/snippet}
			{#if onFilterOperator}
				{#snippet chartItem()}
					<DropdownMenu.Item onclick={onChart}>
						<ChartLine class="h-4 w-4" />
						<span class="w-4"></span>
						{m.shell_attributes_chart_values()}
					</DropdownMenu.Item>
				{/snippet}
				<FilterOperatorMenu
					active={activeOperator}
					label={title}
					options={operators}
					extra={onChart ? chartItem : undefined}
					onSelect={onFilterOperator}
					onClear={() => onFilterOperator?.(null)}
					triggerClass="inline-flex items-center gap-0.5 {filterButtonClass} data-[state=open]:opacity-100"
					triggerTitle={filterTitle}
					triggerAriaLabel={filterTitle}
				>
					{@render filterIcon()}
					{#if activeOption}
						<span class="font-mono text-xs leading-none">{activeOption.symbol}</span>
					{/if}
				</FilterOperatorMenu>
			{:else if onFilterToggle}
				<button onclick={onFilterToggle} class={filterButtonClass} title={filterTitle}>
					{@render filterIcon()}
				</button>
			{/if}
			<CopyButton
				bare
				text={value}
				iconClass="h-3.5 w-3.5"
				class="{hoverRevealClass} p-0 transition-opacity hover:bg-transparent"
			/>
		</div>
	</div>
	{#if parsedJson}
		<div class="json-tree-container overflow-x-auto whitespace-normal">
			<JSONTree value={parsedJson} />
		</div>
	{:else}
		<span
			bind:this={valueEl}
			class="font-mono text-sm break-all whitespace-pre-wrap {showFull ? '' : 'line-clamp-4'}"
			>{value}</span
		>
		{#if clamped || showFull}
			<button
				onclick={() => (showFull = !showFull)}
				class="self-start text-xs text-muted-foreground transition-colors hover:text-foreground"
			>
				{showFull ? m.shell_show_less() : m.shell_show_more()}
			</button>
		{/if}
	{/if}
</div>

<style>
	.json-tree-container {
		--json-tree-font-size: 0.875rem;
		--json-tree-font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
		--json-tree-li-indentation: 1.25em;
		--json-tree-li-line-height: 1.5;

		/* Light mode colors */
		--json-tree-string-color: oklch(0.6 0.15 25);
		--json-tree-symbol-color: oklch(0.6 0.15 25);
		--json-tree-boolean-color: oklch(0.5 0.15 260);
		--json-tree-function-color: oklch(0.5 0.15 260);
		--json-tree-number-color: oklch(0.5 0.18 280);
		--json-tree-label-color: oklch(0.5 0.15 320);
		--json-tree-property-color: oklch(0.35 0.05 265);
		--json-tree-arrow-color: oklch(0.55 0.03 265);
		--json-tree-operator-color: oklch(0.55 0.03 265);
		--json-tree-null-color: oklch(0.55 0.03 265);
		--json-tree-undefined-color: oklch(0.55 0.03 265);
		--json-tree-date-color: oklch(0.55 0.03 265);
		--json-tree-internal-color: oklch(0.55 0.03 265);
		--json-tree-regex-color: oklch(0.6 0.15 25);
	}

	:global(.dark) .json-tree-container {
		/* Dark mode colors */
		--json-tree-string-color: oklch(0.75 0.15 25);
		--json-tree-symbol-color: oklch(0.75 0.15 25);
		--json-tree-boolean-color: oklch(0.7 0.15 260);
		--json-tree-function-color: oklch(0.7 0.15 260);
		--json-tree-number-color: oklch(0.7 0.18 280);
		--json-tree-label-color: oklch(0.7 0.15 320);
		--json-tree-property-color: oklch(0.9 0.02 265);
		--json-tree-arrow-color: oklch(0.65 0 0);
		--json-tree-operator-color: oklch(0.65 0 0);
		--json-tree-null-color: oklch(0.65 0 0);
		--json-tree-undefined-color: oklch(0.65 0 0);
		--json-tree-date-color: oklch(0.65 0 0);
		--json-tree-internal-color: oklch(0.65 0 0);
		--json-tree-regex-color: oklch(0.75 0.15 25);
	}
</style>
