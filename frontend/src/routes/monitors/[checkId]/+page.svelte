<script lang="ts">
	import { projectsState } from '$lib/state/projects.svelte';
	import type { PageData } from './$types';
	import MonitorDetail from './monitor-detail.svelte';

	let { data }: { data: PageData } = $props();
	const projectId = projectsState.currentProjectId;
</script>

{#if projectId}
	{#key data.checkId}
		<MonitorDetail {projectId} checkId={data.checkId} />
	{/key}
{/if}
