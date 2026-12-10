<script lang="ts">
	import * as m from '$lib/paraglide/messages';
	import type { SloStatus } from '$lib/state/slos.svelte';
	import StatusPill from '$lib/components/traceway/status-pill.svelte';

	interface Props {
		status: SloStatus;
		enabled?: boolean;
	}

	let { status, enabled = true }: Props = $props();
</script>

{#if !enabled}
	<StatusPill tone="neutral" dot label={m.slos_status_paused()} />
{:else if status === 'ok'}
	<StatusPill tone="success" dot label={m.slos_status_meeting()} />
{:else if status === 'breached'}
	<StatusPill tone="danger" dot label={m.slos_status_breached()} />
{:else}
	<StatusPill tone="neutral" dot label={m.slos_status_no_data()} />
{/if}
