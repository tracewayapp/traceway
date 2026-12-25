<script lang="ts">
	import { organizationContext } from '$lib/state/organization-context.svelte';
	import { ProjectHealthState } from '$lib/state/project-health.svelte';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import { RefreshCw } from '@lucide/svelte';
	import { Button } from '$lib/components/ui/button';
	import { formatRelativeTimeAgo } from '$lib/utils/formatters';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import ProjectsHealthBoard from '$lib/components/organization/projects-health-board.svelte';
	import ProjectsHealthRows from '$lib/components/organization/projects-health-rows.svelte';
	import ServersOverview from '$lib/components/organization/servers-overview.svelte';
	import PartialNotice from '$lib/components/organization/partial-notice.svelte';
	import * as m from '$lib/paraglide/messages';

	const REFRESH_MS = 60 * 1000;
	const health = new ProjectHealthState();
	let refreshing = $state(false);

	async function refreshNow() {
		const organizationId = organizationContext.organizationId;
		if (organizationId === null || refreshing) return;
		refreshing = true;
		try {
			await health.load(organizationId, organizationContext.projects, { recount: true });
		} finally {
			refreshing = false;
		}
	}

	$effect(() => {
		const organizationId = organizationContext.organizationId;
		const projects = organizationContext.projects;
		if (organizationId === null || projects.length === 0) return;
		let busy = false;
		let loadedAt = 0;
		const load = async () => {
			if (busy || (loadedAt > 0 && refreshing)) return;
			busy = true;
			loadedAt = Date.now();
			try {
				await health.load(organizationId, projects);
			} finally {
				busy = false;
			}
		};
		const refresh = () => {
			if (!document.hidden) void load();
		};
		const refreshIfStale = () => {
			if (Date.now() - loadedAt >= REFRESH_MS) refresh();
		};
		void load();
		const timer = setInterval(refresh, REFRESH_MS);
		document.addEventListener('visibilitychange', refreshIfStale);
		return () => {
			clearInterval(timer);
			document.removeEventListener('visibilitychange', refreshIfStale);
			health.stop();
		};
	});

	const items = $derived(health.list(organizationContext.projects));
	const attention = $derived(items.filter((item) => item.level !== 'ok').length);
	const summary = $derived(
		attention === 0
			? m.org_home_all_ok({ total: items.length })
			: attention === 1
				? m.org_home_attention_one({ total: items.length })
				: m.org_home_attention_many({ count: attention, total: items.length })
	);
</script>

<div class="space-y-6">
	<PageHeader title={m.org_home_title()} description={items.length > 0 ? summary : undefined}>
		{#snippet actions()}
			{#if health.hasServers === false}
				{#if health.refreshedAt}
					<span class="text-xs text-muted-foreground">
						{m.org_servers_updated({ time: formatRelativeTimeAgo(health.refreshedAt) })}
					</span>
				{/if}
				<Button variant="outline" size="sm" disabled={refreshing} onclick={refreshNow}>
					<RefreshCw class="size-4 {refreshing ? 'animate-spin' : ''}" />
					{m.org_servers_refresh()}
				</Button>
			{/if}
		{/snippet}
	</PageHeader>

	{#if health.partial}
		<PartialNotice message={m.org_home_load_failed()} />
	{/if}

	{#if health.loading && items.length === 0}
		<div class="flex h-48 items-center justify-center">
			<LoadingCircle size="xlg" />
		</div>
	{:else if health.hasServers === false}
		<ProjectsHealthRows {items} />
	{:else}
		<ProjectsHealthBoard {items} />
	{/if}

	{#if health.hasServers}
		<ServersOverview />
	{/if}
</div>
