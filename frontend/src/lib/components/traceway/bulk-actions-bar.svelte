<script lang="ts">
	import type { Snippet } from 'svelte';
	import { Button } from '$lib/components/ui/button';
	import * as m from '$lib/paraglide/messages';

	interface Props {
		count: number;
		itemLabel?: string;
		onClear: () => void;
		children: Snippet;
	}

	let { count, itemLabel = m.shell_pagination_item(), onClear, children }: Props = $props();
</script>

<div
	class="flex animate-in flex-wrap items-center gap-3 rounded-md border bg-muted/50 p-3 duration-200 fade-in slide-in-from-top-1"
>
	<span class="text-sm font-medium">
		{count === 1
			? m.shell_bulk_selected_one({ count, label: itemLabel })
			: m.shell_bulk_selected_other({ count, label: itemLabel })}
	</span>
	{@render children()}
	<Button variant="ghost" size="sm" onclick={onClear}>{m.shell_bulk_clear_selection()}</Button>
</div>
