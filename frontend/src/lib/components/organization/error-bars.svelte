<script lang="ts">
	interface Props {
		points: { timestamp: Date; value: number }[];
		max?: number;
		class?: string;
	}

	let { points, max = 0, class: className = 'h-8' }: Props = $props();
	const top = $derived(Math.max(max, 1, ...points.map((p) => p.value)));
</script>

<div class="flex items-end gap-px {className}" aria-hidden="true">
	{#each points as point (point.timestamp.getTime())}
		<div
			class="min-w-0 flex-1 rounded-t-[1px] {point.value > 0 ? 'bg-destructive/70' : 'bg-border'}"
			style="height: {point.value > 0 ? Math.max(8, (point.value / top) * 100) : 4}%"
		></div>
	{/each}
</div>
