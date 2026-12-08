<script lang="ts">
	import { page } from '$app/state';
	import type { Component } from 'svelte';
	import { authState } from '$lib/state/auth.svelte';
	import { projectsState } from '$lib/state/projects.svelte';

	// Cloud's AI SRE page (the load already answered 404 without it). It is imported
	// here rather than handed over by the load, so it mounts after the layout: its
	// toasts need the layout's toaster, and it cleans up its return parameters
	// (?sre=paid, ?github=…) after the layout has settled the URL.
	let AiSrePage = $state<Component<{ organizationId: number }> | null>(null);
	import('$billing/ai-sre-page.svelte').then((m) => (AiSrePage = m.default)).catch(() => {});

	// AI SRE is set up per organization; the page has an organization selector that
	// writes ?organizationId=. Without one it opens the current project's organization,
	// or the first one the user administers.
	const organizationId = $derived.by(() => {
		const orgs = authState.organizations;
		const requested = Number(page.url.searchParams.get('organizationId'));
		if (orgs.some((o) => o.id === requested)) return requested;
		const current = projectsState.currentProject?.organizationId;
		if (current && authState.canManageOrganization(current)) return current;
		return (
			orgs.find((o) => authState.canManageOrganization(o.id))?.id ?? current ?? orgs[0]?.id ?? null
		);
	});
</script>

<svelte:head><title>AI SRE · Traceway</title></svelte:head>

{#if AiSrePage && organizationId !== null}
	<AiSrePage {organizationId} />
{/if}
