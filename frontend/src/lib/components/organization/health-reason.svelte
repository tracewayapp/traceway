<script lang="ts">
	import { Activity, Goal, PhoneCall, Server } from '@lucide/svelte';
	import type { HealthReasonItem, HealthReasonKind } from '$lib/utils/project-health';
	import { formatRelativeTimeAgo } from '$lib/utils/formatters';
	import { resolveHref } from '$lib/utils/links';

	interface Props {
		reason: HealthReasonItem;
		showDetail?: boolean;
		onNavigate?: () => void;
	}

	let { reason, showDetail = false, onNavigate }: Props = $props();

	const ICONS: Record<HealthReasonKind, typeof Activity> = {
		monitor: Activity,
		page: PhoneCall,
		slo: Goal,
		server: Server
	};
	const Icon = $derived(ICONS[reason.kind]);
</script>

<a
	{...{ href: resolveHref(reason.href) }}
	onclick={onNavigate}
	class="group/reason flex min-w-0 items-start gap-2 rounded-sm focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
>
	<Icon
		class="mt-0.5 size-4 shrink-0 {reason.level === 'down'
			? 'text-red-600 dark:text-red-400'
			: 'text-amber-600 dark:text-amber-400'}"
	/>
	<span class="min-w-0">
		<span class="[overflow-wrap:anywhere] group-hover/reason:underline">{reason.title}</span>
		{#if showDetail}
			<span class="block text-xs text-muted-foreground">
				{reason.detail}{reason.since ? ` · ${formatRelativeTimeAgo(reason.since)}` : ''}
			</span>
		{/if}
	</span>
</a>
