<script lang="ts">
	import FrameworkIcon from '$lib/components/framework-icon.svelte';
	import { organizationContext } from '$lib/state/organization-context.svelte';

	let {
		id,
		iconOnly = false,
		class: className = ''
	}: { id: string; iconOnly?: boolean; class?: string } = $props();

	const project = $derived(organizationContext.projects.find((candidate) => candidate.id === id));
</script>

{#if project}
	<span class="inline-flex min-w-0 items-center gap-2 {className}" title={project.name}>
		<FrameworkIcon framework={project.framework} class="size-4 shrink-0" />
		<span class={iconOnly ? 'sr-only' : 'truncate'}>{project.name}</span>
	</span>
{/if}
