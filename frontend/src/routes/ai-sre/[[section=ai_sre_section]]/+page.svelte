<script lang="ts">
	import type { Component } from 'svelte';

	// The extension's page (the load already answered 404 without it). It is imported
	// here rather than handed over by the load, so it mounts after the layout: its
	// toasts need the layout's toaster, and it cleans up its return parameters after
	// the layout has settled the URL.
	let ExtensionPage = $state<Component | null>(null);
	let title = $state('');
	import('$billing/ai-sre-page.svelte')
		.then((m) => {
			ExtensionPage = m.default;
			title = m.nav?.title ?? '';
		})
		.catch(() => {});
</script>

<svelte:head><title>{title ? title + ' · Traceway' : 'Traceway'}</title></svelte:head>

{#if ExtensionPage}
	<ExtensionPage />
{/if}
