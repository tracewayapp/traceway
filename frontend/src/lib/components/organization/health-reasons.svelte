<script lang="ts">
	import type { HealthReasonItem } from '$lib/utils/project-health';
	import HealthReason from './health-reason.svelte';
	import * as m from '$lib/paraglide/messages';

	let { reasons }: { reasons: HealthReasonItem[] } = $props();
	const REASONS_SHOWN = 2;
</script>

{#if reasons.length > 0}
	<ul class="space-y-1.5 text-sm">
		{#each reasons.slice(0, REASONS_SHOWN) as reason (reason.key)}
			<li class="relative z-10 w-fit max-w-full"><HealthReason {reason} /></li>
		{/each}
		{#if reasons.length > REASONS_SHOWN}
			<li class="pl-6 text-muted-foreground">
				{m.org_home_more({ count: reasons.length - REASONS_SHOWN })}
			</li>
		{/if}
	</ul>
{/if}
