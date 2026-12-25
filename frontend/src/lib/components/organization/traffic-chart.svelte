<script lang="ts">
	import type { ProjectHealth, TrendPoint } from '$lib/utils/project-health';
	import { formatDateTime } from '$lib/utils/formatters';
	import * as m from '$lib/paraglide/messages';

	interface Props {
		item: ProjectHealth;
		class?: string;
	}

	let { item, class: className = 'h-14' }: Props = $props();

	const trafficPeak = $derived(peak(item.trafficTrend));
	const errorPeak = $derived(peak(item.errorTrend));

	function peak(points: TrendPoint[]): number {
		return Math.max(0, ...points.map((point) => point.value));
	}
</script>

{#snippet bars(points: TrendPoint[], top: number, height: string, color: string)}
	<div class="flex items-end gap-0.5 border-b {height}">
		{#each points as point (point.timestamp.getTime())}
			<div
				class="min-w-0 flex-1 rounded-t-[3px] {color}"
				style="height: {point.value > 0 ? Math.max(4, (point.value / top) * 100) : 0}%"
				title="{formatDateTime(point.timestamp)}: {point.value.toLocaleString()}"
			></div>
		{/each}
	</div>
{/snippet}

<div class="text-xs text-muted-foreground tabular-nums">
	<div class="mb-2 flex justify-between gap-3">
		<span>{item.client ? m.org_home_chart_sessions() : m.org_home_chart_requests()}</span>
		{#if trafficPeak > 0}
			<span>{m.org_home_chart_peak({ value: trafficPeak.toLocaleString() })}</span>
		{/if}
	</div>
	{#if item.traffic === 0}
		<p class="flex items-center justify-center border-b {className}">
			{item.client ? m.org_home_silent_sessions() : m.org_home_silent_requests()}
		</p>
	{:else}
		{@render bars(item.trafficTrend, trafficPeak, className, 'bg-chart-1')}
	{/if}
	{#if errorPeak > 0}
		<div class="mt-3 mb-1.5 flex justify-between gap-3">
			<span class="flex items-center gap-1.5">
				<span class="size-2 rounded-[2px] bg-destructive"></span>
				{m.org_home_chart_errors()}
			</span>
			<span>{m.org_home_chart_peak({ value: errorPeak.toLocaleString() })}</span>
		</div>
		{@render bars(item.errorTrend, errorPeak, 'h-6', 'bg-destructive')}
	{/if}
	<div class="mt-1.5 flex justify-between gap-3">
		<span>{m.org_home_chart_start()}</span>
		<span>{m.org_home_chart_middle()}</span>
		<span>{m.org_home_chart_end()}</span>
	</div>
</div>
