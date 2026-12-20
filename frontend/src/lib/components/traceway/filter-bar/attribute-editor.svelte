<script lang="ts">
	import { Check, Plus } from '@lucide/svelte';
	import { Button } from '$lib/components/ui/button';
	import { Input } from '$lib/components/ui/input';
	import * as Select from '$lib/components/ui/select';
	import {
		filterOperator,
		isExistenceOperator,
		operatorOption,
		type AttributeFilter,
		type FilterOperator
	} from '$lib/utils/attribute-filters';
	import type { AttributeConfig } from './fields';
	import * as m from '$lib/paraglide/messages';

	let {
		config,
		filters,
		editIndex = null,
		seed = null,
		onSubmit,
		onCancel
	}: {
		config: AttributeConfig;
		// The staged list the new filter joins.
		filters: AttributeFilter[];
		editIndex?: number | null;
		// A new filter that starts filled in, from a value clicked in the results.
		seed?: AttributeFilter | null;
		onSubmit: (filter: AttributeFilter, editIndex: number | null) => void;
		onCancel?: () => void;
	} = $props();

	const uid = $props.id();
	const start = $derived(editIndex !== null ? filters[editIndex] : seed);
	let key = $derived(start?.key ?? '');
	let value = $derived(start?.value ?? '');
	let operator = $derived<FilterOperator>(start ? filterOperator(start) : '=');
	let error = $state('');
	let valueSuggestions = $state<string[]>([]);
	let keySuggestions = $state<string[]>([]);
	let suggestionStatus = $state<'idle' | 'loading' | 'ready' | 'unavailable'>('idle');
	const remainingFilters = $derived(editIndex === null ? filters : filters.slice(0, editIndex));
	let keyStatus = $state<'loading' | 'ready' | 'unavailable'>('loading');
	const keys = $derived(config.suggest ? undefined : config.keys);
	const matchingKeys = $derived(
		keySuggestions.filter((option) => option.toLowerCase().includes(key.trim().toLowerCase()))
	);

	const needsValue = $derived(!isExistenceOperator(operator));
	const selected = $derived(operatorOption(operator));

	// Values for the typed key, once it is one of the suggested keys.
	$effect(() => {
		const k = key.trim();
		const load = config.loadValues;
		if (config.suggest) return;
		if (!load || !k || (config.keys && !config.keys.includes(k))) {
			valueSuggestions = [];
			return;
		}
		let current = true;
		load(k)
			.then((values) => {
				if (current) valueSuggestions = values;
			})
			.catch(() => {
				if (current) valueSuggestions = [];
			});
		return () => {
			current = false;
		};
	});

	$effect(() => {
		const suggest = config.suggest;
		if (!suggest) return;
		const request = new AbortController();
		keySuggestions = [];
		keyStatus = 'loading';
		void suggest(remainingFilters, '', '', request.signal)
			.then((items) => {
				if (!request.signal.aborted) {
					keySuggestions = items;
					keyStatus = 'ready';
				}
			})
			.catch(() => {
				if (!request.signal.aborted) keyStatus = 'unavailable';
			});
		return () => request.abort();
	});

	$effect(() => {
		const suggest = config.suggest;
		const selectedKey = key.trim();
		const input = value.trim();
		if (!suggest) return;
		valueSuggestions = [];
		if (!selectedKey) {
			suggestionStatus = 'idle';
			return;
		}
		suggestionStatus = 'loading';
		const current = remainingFilters;
		const request = new AbortController();
		const timer = setTimeout(() => {
			void suggest(current, selectedKey, input, request.signal)
				.then((items) => {
					if (request.signal.aborted) return;
					valueSuggestions = items;
					suggestionStatus = 'ready';
				})
				.catch(() => {
					if (!request.signal.aborted) suggestionStatus = 'unavailable';
				});
		}, 250);
		return () => {
			clearTimeout(timer);
			request.abort();
		};
	});

	function submit() {
		const parsed = config.parse(key, value, operator, filters, editIndex);
		if (typeof parsed === 'string') {
			error = parsed;
			return;
		}
		error = '';
		onSubmit(parsed, editIndex);
		key = '';
		value = '';
		operator = '=';
	}

	function onKeydown(e: KeyboardEvent) {
		if (e.key === 'Enter') {
			e.preventDefault();
			e.stopPropagation();
			submit();
		}
	}
</script>

<div class="flex flex-col gap-2">
	<div class="grid grid-cols-[1fr_auto] gap-2">
		<Input
			placeholder={config.keyPlaceholder ?? 'attribute.key'}
			aria-label={m.shell_filter_attr_key_aria()}
			class="h-8 font-mono text-xs"
			list={keys?.length ? `${uid}-keys` : undefined}
			autocomplete="off"
			bind:value={key}
			onkeydown={onKeydown}
		/>
		{#if config.operators.length > 1}
			<Select.Root
				type="single"
				value={operator}
				onValueChange={(v) => (operator = v as FilterOperator)}
			>
				<Select.Trigger
					class="h-8 min-w-[120px] text-xs"
					aria-label={m.shell_filter_operator_aria()}
				>
					<span>
						<span class="font-mono text-muted-foreground">{selected.symbol}</span>
						{selected.label}
					</span>
				</Select.Trigger>
				<Select.Content>
					{#each config.operators as opt (opt.value)}
						<Select.Item value={opt.value} label={opt.label}>
							<span class="font-mono text-muted-foreground">{opt.symbol}</span>
							{opt.label}
						</Select.Item>
					{/each}
				</Select.Content>
			</Select.Root>
		{:else}
			<span class="self-center px-2 font-mono text-xs text-muted-foreground">=</span>
		{/if}
	</div>
	{#if needsValue}
		<Input
			placeholder={config.valuePlaceholder ?? m.shell_filter_attr_value_placeholder()}
			aria-label={m.shell_filter_attr_value_aria()}
			class="h-8 font-mono text-xs"
			list={!config.suggest && valueSuggestions.length ? `${uid}-values` : undefined}
			autocomplete="off"
			bind:value
			onkeydown={onKeydown}
		/>
	{/if}
	{#if keys?.length}
		<datalist id="{uid}-keys">
			{#each keys as k (k)}<option value={k}></option>{/each}
		</datalist>
	{/if}
	{#if !config.suggest && valueSuggestions.length}
		<datalist id="{uid}-values">
			{#each valueSuggestions as v (v)}<option value={v}></option>{/each}
		</datalist>
	{/if}
	{#if config.suggest}
		<div class="h-16 overflow-y-auto" aria-label={m.shell_filter_suggestions_aria()}>
			{#if !key.trim() || (!keySuggestions.includes(key.trim()) && matchingKeys.length)}
				<div class="flex flex-wrap gap-1">
					{#each matchingKeys as option (option)}
						<Button
							variant="outline"
							size="sm"
							title={option}
							onclick={() => {
								key = option;
								value = '';
							}}
						>
							<span class="max-w-48 truncate">{option}</span>
						</Button>
					{:else}
						<p class="text-xs text-muted-foreground" role="status">
							{keyStatus === 'loading'
								? m.shell_filter_loading_keys()
								: keyStatus === 'ready'
									? m.shell_filter_no_remaining_keys()
									: m.shell_filter_key_suggestions_unavailable()}
						</p>
					{/each}
				</div>
			{:else if valueSuggestions.length}
				<div class="flex flex-wrap gap-1">
					{#each valueSuggestions as option (option)}
						<Button variant="outline" size="sm" title={option} onclick={() => (value = option)}>
							<span class="max-w-48 truncate">{option}</span>
						</Button>
					{/each}
				</div>
			{:else if suggestionStatus === 'ready'}
				<p class="text-xs text-muted-foreground" role="status">
					{m.shell_filter_no_matching_values()}
				</p>
			{:else if suggestionStatus === 'unavailable'}
				<p class="text-xs text-muted-foreground" role="status">
					{m.shell_filter_suggestions_unavailable()}
				</p>
			{/if}
		</div>
	{/if}
	{#if error}
		<p class="text-xs text-destructive" role="alert">{error}</p>
	{/if}
	<div class="flex justify-end gap-2">
		{#if onCancel}
			<Button variant="ghost" size="sm" class="h-7 px-2 text-xs" onclick={onCancel}
				>{m.shell_cancel()}</Button
			>
		{/if}
		<Button variant="outline" size="sm" class="h-7 px-2 text-xs" onclick={submit}>
			{#if editIndex !== null}
				<Check class="h-3.5 w-3.5" /> {m.shell_filter_update()}
			{:else}
				<Plus class="h-3.5 w-3.5" /> {m.shell_filter_add()}
			{/if}
		</Button>
	</div>
</div>
