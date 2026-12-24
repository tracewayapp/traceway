<!-- The same field shares a suggestion preference across pages in the current project. -->
<script lang="ts">
	import { page } from '$app/state';
	import { Info } from '@lucide/svelte';
	import * as m from '$lib/paraglide/messages';
	import { defaultMode, modeFor, type SuggestionModes } from './suggestion-mode';

	let {
		modes,
		sources,
		onChange
	}: {
		modes: SuggestionModes;
		sources: { id: string; label: string }[];
		onChange: (modes: SuggestionModes) => void;
	} = $props();
	const uid = $props.id();
	const options = $derived([
		{ value: 'off', label: m.shell_filter_suggestion_mode_off() },
		{ value: 'search', label: m.shell_filter_suggestion_mode_search() },
		{ value: 'always', label: m.shell_filter_suggestion_mode_always() }
	] as const);
	const customized = $derived(sources.some(({ id }) => modeFor(modes, id) !== defaultMode(id)));
	function reset() {
		const next = { ...modes };
		for (const { id } of sources) delete next[id];
		onChange(next);
	}
</script>

<div class="flex flex-wrap items-center justify-between gap-1 border-t px-4 pt-3">
	<h3 class="text-sm font-medium">{m.shell_filter_suggestion_mode()}</h3>
	<button
		type="button"
		class="cursor-pointer rounded text-xs text-muted-foreground hover:text-foreground focus-visible:ring-2 focus-visible:ring-ring disabled:cursor-default disabled:opacity-50"
		disabled={!customized}
		onclick={reset}>{m.shell_filter_suggestion_mode_reset()}</button
	>
</div>
<div class="@container space-y-2.5 px-3 py-3 sm:px-4">
	{#each sources as source (source.id)}
		<div
			class="grid items-center gap-1.5 @min-[18.5rem]:grid-cols-[minmax(0,1fr)_12.5rem] @min-[22rem]:grid-cols-[minmax(0,1fr)_13.75rem]"
		>
			<span id={uid + source.id} class="text-[13px] leading-4 font-medium">{source.label}</span>
			<div
				role="radiogroup"
				aria-labelledby={uid + source.id}
				class="grid grid-cols-3 gap-0.5 rounded-lg border bg-muted p-0.5"
			>
				{#each options as option (option.value)}
					{@const hint =
						option.value === 'search' ? m.shell_filter_suggestion_mode_search_hint() : option.label}
					<label class="relative cursor-pointer" title={hint}>
						<input
							type="radio"
							name={uid + source.id}
							class="peer sr-only"
							value={option.value}
							checked={modeFor(modes, source.id) === option.value}
							aria-label={hint}
							onchange={() => onChange({ ...modes, [source.id]: option.value })}
						/>
						<span
							class="flex h-7 items-center justify-center rounded-md text-xs font-medium text-muted-foreground transition-colors select-none peer-checked:bg-background peer-checked:text-foreground peer-checked:shadow-sm peer-checked:ring-1 peer-checked:ring-border peer-focus-visible:ring-2 peer-focus-visible:ring-ring hover:text-foreground"
							>{option.label}</span
						>
					</label>
				{/each}
			</div>
		</div>
	{/each}
</div>
<div class="flex gap-2 border-t px-4 py-3 text-xs leading-relaxed text-muted-foreground">
	<Info size={14} class="mt-0.5 shrink-0" aria-hidden="true" />
	<div>
		<p>{m.shell_filter_suggestion_mode_resources()}</p>
		<p>
			{page.url.pathname.startsWith('/organization')
				? m.shell_filter_suggestion_mode_scope_organization()
				: m.shell_filter_suggestion_mode_scope()}
		</p>
	</div>
</div>
