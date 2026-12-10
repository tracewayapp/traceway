<script lang="ts">
	import { TriangleAlert, CheckCircle } from '@lucide/svelte';
	import * as Tooltip from '$lib/components/ui/tooltip';
	import * as m from '$lib/paraglide/messages';

	let {
		score,
		showIcon,
		reason
	}: {
		score: number; // 0-1 impact score
		showIcon?: boolean;
		reason?: string;
	} = $props();

	function localizeImpactReason(raw: string): string {
		if (raw === 'Endpoint is healthy') return m.shell_impact_reason_healthy();
		if (raw === 'Streaming endpoint is healthy') return m.shell_impact_reason_stream_healthy();

		let match = raw.match(/^P99 latency is (.+)$/);
		if (match) return m.shell_impact_reason_p99({ duration: match[1] });

		match = raw.match(/^(.+) slow or failing requests \((.+)%\)$/);
		if (match) return m.shell_impact_reason_slow_volume({ count: match[1], rate: match[2] });

		match = raw.match(/^(.+)% of requests returning 4xx errors$/);
		if (match) return m.shell_impact_reason_4xx({ rate: match[1] });

		match = raw.match(/^(.+)% of requests are slow or failing$/);
		if (match) return m.shell_impact_reason_slow_rate({ rate: match[1] });

		match = raw.match(/^(.+) server errors with (.+)% error rate$/);
		if (match) return m.shell_impact_reason_stream_volume({ count: match[1], rate: match[2] });

		match = raw.match(/^(.+)% of stream requests returning 4xx errors$/);
		if (match) return m.shell_impact_reason_stream_4xx({ rate: match[1] });

		match = raw.match(/^(.+)% of stream requests returning 5xx errors$/);
		if (match) return m.shell_impact_reason_stream_5xx({ rate: match[1] });

		return raw;
	}

	const localizedReason = $derived(reason ? localizeImpactReason(reason) : undefined);

	// Map score to impact level
	type ImpactLevel = 'critical' | 'high' | 'medium' | 'good';
	const level = $derived<ImpactLevel>(
		score >= 0.75 ? 'critical' : score >= 0.5 ? 'high' : score >= 0.25 ? 'medium' : 'good'
	);

	// Default showIcon to true for critical and high levels
	const shouldShowIcon = $derived(showIcon ?? (level === 'critical' || level === 'high'));

	const config = $derived(() => {
		switch (level) {
			case 'critical':
				return {
					bg: 'bg-red-500/15',
					text: 'text-red-600 dark:text-red-400',
					label: m.shell_impact_critical(),
					icon: 'alert'
				};
			case 'high':
				return {
					bg: 'bg-orange-500/15',
					text: 'text-orange-600 dark:text-orange-400',
					label: m.shell_impact_high(),
					icon: 'alert'
				};
			case 'medium':
				return {
					bg: 'bg-yellow-500/15',
					text: 'text-yellow-600 dark:text-yellow-400',
					label: m.shell_impact_medium(),
					icon: 'alert'
				};
			case 'good':
				return {
					bg: 'bg-green-500/15',
					text: 'text-green-600 dark:text-green-400',
					label: m.shell_impact_good(),
					icon: 'check'
				};
		}
	});
</script>

{#snippet badge()}
	<span
		class="inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-xs font-medium {config()
			?.bg} {config()?.text}"
	>
		{#if shouldShowIcon}
			{#if config()?.icon === 'check'}
				<CheckCircle class="h-3 w-3" />
			{:else}
				<TriangleAlert class="h-3 w-3" />
			{/if}
		{/if}
		{config()?.label}
	</span>
{/snippet}

{#if config()}
	{#if localizedReason}
		<Tooltip.Root>
			<Tooltip.Trigger class="cursor-default">
				{@render badge()}
			</Tooltip.Trigger>
			<Tooltip.Content side="left">
				{localizedReason}
			</Tooltip.Content>
		</Tooltip.Root>
	{:else}
		{@render badge()}
	{/if}
{/if}
