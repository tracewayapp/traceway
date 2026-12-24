<script lang="ts">
	import type { HealthServer } from '$lib/utils/project-health';
	import * as m from '$lib/paraglide/messages';

	let { servers }: { servers: HealthServer[] } = $props();

	const pct = (value: number | null) => (value === null ? '—' : `${Math.round(value)}%`);
	const highest = (s: HealthServer) => Math.max(s.cpuPct ?? 0, s.memoryPct ?? 0, s.diskPct ?? 0);
</script>

<div class="flex flex-wrap items-center gap-1">
	{#each servers as server (server.serverName)}
		{@const value = highest(server)}
		<span
			class="relative h-5 w-2.5 overflow-hidden rounded-xs bg-muted-foreground/20"
			title={m.org_home_cpu_title({
				name: server.serverName,
				cpu: pct(server.cpuPct),
				memory: pct(server.memoryPct),
				disk: pct(server.diskPct)
			})}
		>
			<span
				class="absolute inset-x-0 bottom-0 {server.level === 'ok'
					? 'bg-emerald-500'
					: 'bg-amber-500'}"
				style="height: {value}%"
			></span>
		</span>
	{/each}
</div>
