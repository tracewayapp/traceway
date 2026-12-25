<script lang="ts">
	import { ArrowRight, Plug } from '@lucide/svelte';
	import { projectHref, type ProjectHealth } from '$lib/utils/project-health';
	import { formatDurationMs } from '$lib/utils/formatters';
	import { resolveHref } from '$lib/utils/links';
	import { isBrowserFramework } from '$lib/state/projects.svelte';
	import { Button } from '$lib/components/ui/button';
	import FrameworkIcon from '$lib/components/framework-icon.svelte';
	import HealthReasons from './health-reasons.svelte';
	import HealthStatus from './health-status.svelte';
	import TrafficChart from './traffic-chart.svelte';
	import * as m from '$lib/paraglide/messages';

	let { items }: { items: ProjectHealth[] } = $props();

	function speedLabel(item: ProjectHealth): string {
		if (!item.client) return m.org_home_stat_response_p95();
		return isBrowserFramework(item.project.framework)
			? m.org_home_stat_lcp_p75()
			: m.org_home_stat_cold_start_p75();
	}
</script>

{#snippet arrow(className: string)}
	<ArrowRight
		class="size-5 shrink-0 text-muted-foreground transition-transform group-hover/project:translate-x-0.5 group-hover/project:text-foreground {className}"
	/>
{/snippet}

{#snippet stat(label: string, value: string)}
	<div>
		<dt class="text-xs text-muted-foreground">{label}</dt>
		<dd class="mt-0.5 text-lg font-semibold">{value}</dd>
	</div>
{/snippet}

<div class="@container">
	<ul class="space-y-4">
		{#each items as item (item.project.id)}
			{@const href = resolveHref(projectHref(item.project))}
			<li
				class="group/project relative flex flex-col gap-5 rounded-lg border bg-card p-5 transition-colors focus-within:border-ring hover:border-foreground/25 @3xl:flex-row @3xl:items-center @3xl:gap-8"
				data-testid="org-project"
			>
				<div class="min-w-0 @3xl:w-58 @3xl:shrink-0">
					<div class="flex items-center gap-3">
						<FrameworkIcon framework={item.project.framework} class="size-6 shrink-0" />
						<a
							{...{ href }}
							class="min-w-0 flex-1 truncate font-semibold outline-none after:absolute after:inset-0 after:rounded-lg focus-visible:after:ring-2 focus-visible:after:ring-ring"
							>{item.project.name}</a
						>
						{@render arrow('@3xl:hidden')}
					</div>
					<p class="mt-2.5 flex flex-wrap items-baseline gap-x-2 tabular-nums">
						<span class="text-4xl font-semibold tracking-tight"
							>{item.traffic?.toLocaleString() ?? '—'}</span
						>
						<span class="text-sm whitespace-nowrap text-muted-foreground"
							>{item.client ? m.org_home_day_sessions() : m.org_home_day_requests()}</span
						>
					</p>
				</div>
				<div class="min-w-0 flex-1">
					{#if item.traffic === 0 && item.errors === 0}
						<div class="flex flex-wrap items-center gap-x-5 gap-y-3 text-sm">
							<p class="min-w-0 flex-1 basis-64">
								{item.client ? m.org_home_silent_sessions() : m.org_home_silent_requests()}
								<span class="block text-muted-foreground">{m.org_home_silent_hint()}</span>
							</p>
							<Button
								variant="outline"
								class="relative z-10"
								href={resolveHref(`/connection?projectId=${item.project.id}`)}
							>
								<Plug class="size-4" />
								{m.org_home_check_connection()}
							</Button>
						</div>
					{:else}
						<a {...{ href }} tabindex="-1" aria-hidden="true" class="relative z-10 block">
							<TrafficChart {item} class="h-18" />
						</a>
					{/if}
				</div>
				<div class="flex min-w-0 flex-col gap-3.5 @3xl:w-50 @3xl:shrink-0">
					<HealthStatus level={item.level} />
					<HealthReasons reasons={item.reasons} />
					{#if item.traffic !== 0}
						<dl class="flex flex-wrap gap-x-8 gap-y-3.5 tabular-nums @3xl:flex-col">
							{@render stat(
								item.client ? m.org_home_stat_error_free_sessions() : m.org_home_stat_success(),
								item.successPct === null ? '—' : `${item.successPct.toFixed(1)}%`
							)}
							{#if item.reasons.length === 0}
								{@render stat(
									speedLabel(item),
									item.speedMs === null ? '—' : formatDurationMs(item.speedMs)
								)}
							{/if}
						</dl>
					{/if}
				</div>
				{@render arrow('hidden @3xl:block')}
			</li>
		{/each}
	</ul>
</div>
