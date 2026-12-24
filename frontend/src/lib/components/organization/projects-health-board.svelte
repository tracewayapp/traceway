<script lang="ts">
	import type { ProjectHealth } from '$lib/utils/project-health';
	import { resolveHref } from '$lib/utils/links';
	import FrameworkIcon from '$lib/components/framework-icon.svelte';
	import ErrorBars from './error-bars.svelte';
	import HealthReason from './health-reason.svelte';
	import HealthStatus from './health-status.svelte';
	import ServerMeters from './server-meters.svelte';
	import * as m from '$lib/paraglide/messages';

	let { items }: { items: ProjectHealth[] } = $props();
	const REASONS_SHOWN = 2;
</script>

<div class="@container">
	<ul class="grid gap-4 @2xl:grid-cols-2 @5xl:grid-cols-3">
		{#each items as item (item.project.id)}
			<li class="flex flex-col rounded-lg border bg-card p-4" data-testid="org-project">
				<div class="flex items-center gap-3">
					<FrameworkIcon framework={item.project.framework} class="size-6 shrink-0" />
					<a
						{...{ href: resolveHref(`/?projectId=${item.project.id}`) }}
						class="min-w-0 flex-1 truncate font-semibold hover:underline">{item.project.name}</a
					>
					<HealthStatus level={item.level} />
				</div>
				<dl class="mt-4 grid grid-cols-3 gap-3 tabular-nums">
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
				<ErrorBars points={item.errorTrend} class="mt-3 h-12" />
				{#if item.reasons.length > 0}
					<ul class="mt-3 space-y-1.5 text-sm">
						{#each item.reasons.slice(0, REASONS_SHOWN) as reason (reason.key)}
							<li><HealthReason {reason} /></li>
						{/each}
						{#if item.reasons.length > REASONS_SHOWN}
							<li class="pl-6 text-muted-foreground">
								{m.org_home_more({ count: item.reasons.length - REASONS_SHOWN })}
							</li>
						{/if}
					</ul>
				{/if}
				{#if item.monitorsTotal > 0 || item.servers.length > 0}
					<div
						class="mt-auto flex items-center justify-between gap-3 pt-4 text-sm text-muted-foreground"
					>
						{#if item.monitorsTotal > 0}
							<span class="tabular-nums"
								>{m.org_home_col_monitors()} {item.monitorsUp}/{item.monitorsTotal}</span
							>
						{/if}
						{#if item.servers.length > 0}
							<span class="flex items-center gap-2"
								>{m.org_home_col_servers()} <ServerMeters servers={item.servers} /></span
							>
						{/if}
					</div>
				{/if}
			</li>
		{/each}
	</ul>
</div>
