<script lang="ts">
	import { Building2, Menu } from '@lucide/svelte';
	import { useSidebar } from '$lib/components/ui/sidebar';
	import { organizationContext } from '$lib/state/organization-context.svelte';
	import { projectsState } from '$lib/state/projects.svelte';
	import FrameworkIcon from './framework-icon.svelte';
	import * as m from '$lib/paraglide/messages';

	const sidebar = useSidebar();
	const project = $derived(projectsState.currentProject);
</script>

<div data-app-header class="sticky top-0 z-30 border-b bg-background md:hidden">
	<button
		type="button"
		class="flex h-12 w-full items-center gap-3 px-4 text-left focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none focus-visible:ring-inset"
		aria-label={m.shell_open_menu()}
		data-testid="mobile-menu"
		onclick={() => sidebar.setOpenMobile(true)}
	>
		<Menu class="size-5 shrink-0" />
		{#if organizationContext.active}
			<Building2 class="size-5 shrink-0 text-muted-foreground" />
			<span class="truncate font-medium">{organizationContext.organization?.name ?? ''}</span>
		{:else if project}
			<FrameworkIcon framework={project.framework} class="size-5 shrink-0" />
			<span class="truncate font-medium">{project.name}</span>
		{/if}
	</button>
</div>
