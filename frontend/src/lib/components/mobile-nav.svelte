<script lang="ts">
	import { Boxes, ChevronsUpDown, Menu } from '@lucide/svelte';
	import { useSidebar } from '$lib/components/ui/sidebar';
	import { organizationContext } from '$lib/state/organization-context.svelte';
	import { projectsState } from '$lib/state/projects.svelte';
	import FrameworkIcon from './framework-icon.svelte';
	import * as m from '$lib/paraglide/messages';

	let { onOpenPicker }: { onOpenPicker: () => void } = $props();

	const sidebar = useSidebar();
	const project = $derived(projectsState.currentProject);
	const focusRing =
		'focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none focus-visible:ring-inset';
</script>

<div data-app-header class="sticky top-0 z-30 flex h-12 border-b bg-background md:hidden">
	<button
		type="button"
		class="grid w-12 shrink-0 place-items-center {focusRing}"
		aria-label={m.shell_open_menu()}
		data-testid="mobile-menu"
		onclick={() => sidebar.setOpenMobile(true)}
	>
		<Menu class="size-5" />
	</button>
	<button
		type="button"
		class="flex min-w-0 flex-1 items-center gap-2.5 pr-4 pl-1 text-left {focusRing}"
		aria-label={m.shell_switcher_aria_label()}
		aria-haspopup="dialog"
		data-testid="mobile-project-picker"
		onclick={onOpenPicker}
	>
		{#if organizationContext.active}
			<Boxes class="size-5 shrink-0 text-muted-foreground" />
			<span class="truncate font-medium"
				>{organizationContext.organization?.name || m.shell_select_organization()}</span
			>
		{:else}
			{#if project}
				<FrameworkIcon framework={project.framework} class="size-5 shrink-0" />
			{/if}
			<span class="truncate font-medium">{project?.name || m.shell_select_project()}</span>
		{/if}
		<ChevronsUpDown class="size-4 shrink-0 text-muted-foreground" />
	</button>
</div>
