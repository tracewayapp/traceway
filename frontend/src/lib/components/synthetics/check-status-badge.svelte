<script lang="ts">
	import type { CheckStatus } from '$lib/state/monitors.svelte';
	import * as m from '$lib/paraglide/messages';

	interface Props {
		status: CheckStatus;
		enabled?: boolean;
	}

	let { status, enabled = true }: Props = $props();

	const pillBase = 'inline-flex items-center gap-1.5 rounded-full px-2 py-0.5 text-xs font-medium';
</script>

{#if !enabled}
	<span class="{pillBase} bg-muted text-muted-foreground">
		<span class="h-1.5 w-1.5 rounded-full bg-muted-foreground/60"></span>
		{m.monitors_status_paused()}
	</span>
{:else if status === 'up'}
	<span class="{pillBase} bg-green-500/15 text-green-600 dark:text-green-400">
		<span class="h-1.5 w-1.5 rounded-full bg-green-500"></span>
		{m.monitors_status_up()}
	</span>
{:else if status === 'down'}
	<span class="{pillBase} bg-red-500/15 text-red-600 dark:text-red-400">
		<span class="h-1.5 w-1.5 rounded-full bg-red-500"></span>
		{m.monitors_status_down()}
	</span>
{:else}
	<span class="{pillBase} bg-muted text-muted-foreground">
		<span class="h-1.5 w-1.5 rounded-full bg-muted-foreground/60"></span>
		{m.monitors_status_pending()}
	</span>
{/if}
