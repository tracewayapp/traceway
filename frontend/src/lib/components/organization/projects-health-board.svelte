<script lang="ts">
	import { ArrowRight } from '@lucide/svelte';
	import { projectHref, type ProjectHealth } from '$lib/utils/project-health';
	import { resolveHref } from '$lib/utils/links';
	import FrameworkIcon from '$lib/components/framework-icon.svelte';
	import HealthReasons from './health-reasons.svelte';
	import HealthStatus from './health-status.svelte';
	import ServerMeters from './server-meters.svelte';
	import TrafficChart from './traffic-chart.svelte';
	import * as m from '$lib/paraglide/messages';

	let { items }: { items: ProjectHealth[] } = $props();
</script>

<div class="@container">
	<ul class="grid grid-cols-1 gap-4 @2xl:grid-cols-2 @5xl:grid-cols-3">
		{#each items as item (item.project.id)}
			{@const href = resolveHref(projectHref(item.project))}
			<li
				class="group/project relative flex flex-col gap-4 rounded-lg border bg-card p-4 transition-colors focus-within:border-ring hover:border-foreground/25"
				data-testid="org-project"
			>
				<div class="flex items-center gap-3">
					<FrameworkIcon framework={item.project.framework} class="size-6 shrink-0" />
					<a
						{...{ href }}
						class="flex min-w-0 flex-1 items-center gap-1.5 font-semibold outline-none after:absolute after:inset-0 after:rounded-lg focus-visible:after:ring-2 focus-visible:after:ring-ring"
					>
						<span class="truncate">{item.project.name}</span>
						<ArrowRight
							class="size-4 shrink-0 text-muted-foreground transition-transform group-hover/project:translate-x-0.5 group-hover/project:text-foreground"
						/>
					</a>
					<HealthStatus level={item.level} />
				</div>
				<dl class="grid grid-cols-3 gap-3 tabular-nums">
					<div>
						<dt class="text-xs text-muted-foreground">
							{item.client ? m.org_home_stat_sessions() : m.org_home_stat_requests()}
						</dt>
						<dd class="mt-0.5 text-lg font-semibold">{item.traffic?.toLocaleString() ?? '—'}</dd>
					</div>
					<div>
						<dt class="text-xs text-muted-foreground">
							{item.client ? m.org_home_stat_crash_free() : m.org_home_stat_success()}
						</dt>
						<dd class="mt-0.5 text-lg font-semibold">
							{item.successPct === null ? '—' : `${item.successPct.toFixed(1)}%`}
						</dd>
					</div>
					<div>
						<dt class="text-xs text-muted-foreground">{m.org_home_stat_errors()}</dt>
						<dd class="mt-0.5 text-lg font-semibold">{item.errors.toLocaleString()}</dd>
					</div>
				</dl>
				<a {...{ href }} tabindex="-1" aria-hidden="true" class="relative z-10 block">
					<TrafficChart {item} />
				</a>
				<HealthReasons reasons={item.reasons} />
				{#if item.monitorsTotal > 0 || item.servers.length > 0}
					<div
						class="mt-auto flex items-center justify-between gap-3 text-sm text-muted-foreground"
					>
						{#if item.monitorsTotal > 0}
							<span class="tabular-nums"
								>{m.org_home_col_monitors()} {item.monitorsUp}/{item.monitorsTotal}</span
							>
						{/if}
						{#if item.servers.length > 0}
							<span class="flex items-center gap-2"
								>{m.org_home_col_servers()}
								<a {...{ href }} tabindex="-1" aria-hidden="true" class="relative z-10">
									<ServerMeters servers={item.servers} />
								</a></span
							>
						{/if}
					</div>
				{/if}
			</li>
		{/each}
	</ul>
</div>
