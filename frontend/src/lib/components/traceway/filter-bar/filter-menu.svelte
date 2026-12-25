<!-- What is used less often than the pills: the query as text, and what the bar suggests. -->
<script lang="ts">
	import { Copy, Ellipsis, History, TextCursorInput } from '@lucide/svelte';
	import * as Popover from '$lib/components/ui/popover';
	import * as m from '$lib/paraglide/messages';
	import SuggestionSettings from './suggestion-settings.svelte';
	import { attributesId, suggestionId, type SuggestionModes } from './suggestion-mode';
	import type { FilterField } from './fields';

	let {
		query,
		restored,
		modes,
		fields,
		hasAttributes,
		onModesChange,
		onOpen,
		onEditRaw
	}: {
		// The applied filters as text.
		query: string;
		restored: boolean;
		modes: SuggestionModes;
		fields: readonly FilterField[];
		hasAttributes: boolean;
		onModesChange?: (modes: SuggestionModes) => void;
		onOpen: () => void;
		onEditRaw: () => void;
	} = $props();

	let open = $state(false);
	let copied = $state<boolean | null>(null);
	let editing = false;
	const sources = $derived.by(() => {
		if (!onModesChange) return [];
		const rows = fields
			.filter((f) => f.remote || (f.kind === 'select' && f.loadOptions))
			.map((f) => ({ id: suggestionId(f), label: f.label }));
		if (hasAttributes)
			rows.push({ id: attributesId, label: m.shell_filter_suggestion_mode_attributes() });
		return rows;
	});
	async function copy() {
		try {
			await navigator.clipboard.writeText(query);
			copied = true;
		} catch {
			// Browsers refuse the clipboard on plain HTTP.
			copied = false;
		}
	}
	const item =
		'flex min-h-9 w-full cursor-pointer items-center gap-2.5 rounded-md px-2.5 text-left text-sm hover:bg-accent disabled:cursor-default disabled:opacity-50 disabled:hover:bg-transparent pointer-coarse:min-h-11 [&>svg]:size-4 [&>svg]:text-muted-foreground';
</script>

<Popover.Root
	bind:open
	onOpenChange={(next) => {
		copied = null;
		if (next) onOpen();
	}}
>
	<Popover.Trigger
		type="button"
		class="menu-trigger cursor-pointer"
		title={m.shell_filter_more()}
		aria-label={m.shell_filter_more()}
	>
		<Ellipsis class="size-4" />
	</Popover.Trigger>
	<Popover.Content
		role="dialog"
		data-filter-menu
		align="end"
		sideOffset={8}
		collisionPadding={12}
		class="max-h-[var(--bits-popover-content-available-height)] overflow-auto rounded-xl p-0 {sources.length
			? 'w-[min(26rem,calc(100vw-1.5rem))]'
			: 'w-60'}"
		aria-label={m.shell_filter_more()}
		onCloseAutoFocus={(e) => {
			if (editing) e.preventDefault();
			editing = false;
		}}
	>
		<div class="p-1.5">
			<button
				type="button"
				class={item}
				onclick={() => {
					editing = true;
					open = false;
					onEditRaw();
				}}><TextCursorInput />{m.shell_filter_raw()}</button
			>
			<button type="button" class={item} disabled={!query} onclick={copy}
				><Copy /><span aria-live="polite"
					>{copied === null
						? m.shell_filter_copy()
						: copied
							? m.shell_filter_copied()
							: m.shell_filter_copy_failed()}</span
				></button
			>
		</div>
		{#if restored}
			<p class="flex items-center gap-2 border-t px-4 py-2.5 text-xs text-muted-foreground">
				<History class="size-3.5 shrink-0" />{m.shell_filter_remembered()}
			</p>
		{/if}
		{#if sources.length && onModesChange}
			<SuggestionSettings {modes} {sources} onChange={onModesChange} />
		{/if}
	</Popover.Content>
</Popover.Root>
