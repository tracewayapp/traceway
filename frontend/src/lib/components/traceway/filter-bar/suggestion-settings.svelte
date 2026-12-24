<!-- The same field shares a suggestion preference across pages in the current project. -->
<script lang="ts">
	import { page } from '$app/state';
	import { Info, SlidersHorizontal } from '@lucide/svelte';
	import * as Popover from '$lib/components/ui/popover';
	import * as m from '$lib/paraglide/messages';
	import type { FilterField } from './fields';
	import {
		attributesId,
		defaultMode,
		modeFor,
		suggestionId,
		type SuggestionModes
	} from './suggestion-mode';

	let {
		modes,
		fields,
		hasAttributes,
		onChange,
		onOpen
	}: {
		modes: SuggestionModes;
		fields: readonly FilterField[];
		hasAttributes: boolean;
		onChange: (modes: SuggestionModes) => void;
		onOpen: () => void;
	} = $props();
	const uid = $props.id();
	const sources = $derived.by(() => {
		const rows = fields
			.filter((f) => f.remote || (f.kind === 'select' && f.loadOptions))
			.map((f) => ({ id: suggestionId(f), label: f.label }));
		if (hasAttributes)
			rows.push({ id: attributesId, label: m.shell_filter_suggestion_mode_attributes() });
		return rows;
	});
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

<Popover.Root
	onOpenChange={(open) => {
		if (open) onOpen();
	}}
>
	<Popover.Trigger
		type="button"
		class="inline-flex size-7 shrink-0 cursor-pointer items-center justify-center rounded-md text-muted-foreground hover:bg-accent hover:text-foreground data-[state=open]:bg-accent data-[state=open]:text-foreground"
		title={m.shell_filter_suggestion_mode()}
		aria-label={m.shell_filter_suggestion_mode()}
	>
		<SlidersHorizontal size={15} />
	</Popover.Trigger>
	<Popover.Content
		role="dialog"
		data-suggestion-settings
		align="end"
		sideOffset={8}
		collisionPadding={12}
		class="max-h-[var(--bits-popover-content-available-height)] w-[min(26rem,calc(100vw-1.5rem))] overflow-auto p-0"
		aria-label={m.shell_filter_suggestion_mode()}
	>
		<div class="flex flex-wrap items-center justify-between gap-1 border-b px-4 py-3">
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
								option.value === 'search'
									? m.shell_filter_suggestion_mode_search_hint()
									: option.label}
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
	</Popover.Content>
</Popover.Root>
