<script lang="ts">
	import { organizationContext } from '$lib/state/organization-context.svelte';
	import { ProjectHealthState } from '$lib/state/project-health.svelte';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import ProjectsHealthBoard from '$lib/components/organization/projects-health-board.svelte';
	import ServersOverview from '$lib/components/organization/servers-overview.svelte';
	import PartialNotice from '$lib/components/organization/partial-notice.svelte';
	import * as m from '$lib/paraglide/messages';

	const REFRESH_MS = 60 * 1000;
	const health = new ProjectHealthState();

	$effect(() => {
		const organizationId = organizationContext.organizationId;
		const projects = organizationContext.projects;
		if (organizationId === null || projects.length === 0) return;
		void health.load(organizationId, projects);
		const timer = setInterval(() => void health.load(organizationId, projects), REFRESH_MS);
		return () => clearInterval(timer);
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
	<PageHeader title={m.org_home_title()} description={items.length > 0 ? summary : undefined} />

	{#if health.partial}
		<PartialNotice message={m.org_home_load_failed()} />
	{/if}

	{#if health.loading && items.length === 0}
		<div class="flex h-48 items-center justify-center">
			<LoadingCircle size="xlg" />
		</div>
	{:else}
		<ProjectsHealthBoard {items} />
	{/if}

	{#if organizationContext.hasBackendProjects}
		<ServersOverview />
	{/if}
</div>
