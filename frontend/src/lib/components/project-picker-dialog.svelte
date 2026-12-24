<script lang="ts">
	import type { Snippet } from 'svelte';
	import { Dialog as DialogPrimitive } from 'bits-ui';
	import {
		Check,
		ChevronRight,
		LayoutGrid,
		Pencil,
		Plus,
		Search,
		Settings,
		X
	} from '@lucide/svelte';
	import { Button } from '$lib/components/ui/button';
	import { authState } from '$lib/state/auth.svelte';
	import {
		organizationContext,
		organizationSettingsHref
	} from '$lib/state/organization-context.svelte';
	import { projectsState, getFrameworkLabel, type Project } from '$lib/state/projects.svelte';
	import { gotoHref } from '$lib/utils/navigation';
	import FrameworkIcon from './framework-icon.svelte';
	import { cn } from '$lib/utils';
	import * as m from '$lib/paraglide/messages';

	interface Props {
		open: boolean;
		onAddProject: () => void;
		onEditProject: (project: Project) => void;
	}

	let { open = $bindable(false), onAddProject, onEditProject }: Props = $props();

	let query = $state('');
	// The one open organization, so its projects stay in view. Undefined until the user picks one (null
	// when they closed it): then it is the organization they are in.
	let openedId = $state<number | null>();

	$effect(() => {
		if (open) return;
		query = '';
		openedId = undefined;
	});

	const currentOrganizationId = $derived(
		organizationContext.active
			? organizationContext.organizationId
			: (projectsState.currentProject?.organizationId ?? null)
	);
	const collapsible = $derived(authState.organizations.length > 1);

	function isExpanded(organizationId: number) {
		if (!collapsible || query.trim()) return true;
		return organizationId === (openedId === undefined ? currentOrganizationId : openedId);
	}

	const countLabel = (count: number) =>
		count === 1 ? m.shell_project_picker_count_one() : m.shell_project_picker_count_many({ count });

	const matches = (project: Project) =>
		!query.trim() || project.name.toLowerCase().includes(query.trim().toLowerCase());

	const groups = $derived.by(() => {
		const knownOrganizationIds = new Set(authState.organizations.map((o) => o.id));
		const grouped = authState.organizations.map((organization) => {
			const all = projectsState.projects.filter((p) => p.organizationId === organization.id);
			return { organization, all, projects: all.filter(matches) };
		});
		const ungrouped = projectsState.projects.filter(
			(p) =>
				(p.organizationId === null || !knownOrganizationIds.has(p.organizationId)) && matches(p)
		);
		return { grouped, ungrouped };
	});

	const nothingMatches = $derived(
		groups.ungrouped.length === 0 && groups.grouped.every((g) => g.projects.length === 0)
	);

	const showSearch = $derived(projectsState.projects.length > 5);

	function isCurrent(project: Project) {
		return !organizationContext.active && project.id === projectsState.currentProjectId;
	}

	function canEdit(project: Project) {
		return (
			project.organizationId !== null && authState.canManageOrganization(project.organizationId)
		);
	}

	function close() {
		open = false;
	}

	function selectProject(project: Project) {
		close();
		gotoHref(`/?projectId=${project.id}`);
	}

	function editProject(project: Project) {
		close();
		onEditProject(project);
	}

	function addProject() {
		close();
		onAddProject();
	}

	function openOverview(organizationId: number) {
		close();
		gotoHref(`/organization?organizationId=${organizationId}`);
	}

	function openSettings(organizationId: number) {
		close();
		gotoHref(organizationSettingsHref(organizationId));
	}

	function selectFirstMatch(event: KeyboardEvent) {
		if (event.key !== 'Enter') return;
		const first = groups.grouped.flatMap((g) => g.projects)[0] ?? groups.ungrouped[0];
		if (first) selectProject(first);
	}
</script>

{#snippet row(
	current: boolean,
	testId: string,
	title: string,
	detail: string,
	onclick: () => void,
	icon: Snippet,
	action?: Snippet
)}
	<li
		class={cn(
			'flex items-center rounded-lg border transition-colors',
			current
				? 'border-primary/50 bg-primary/8 dark:border-white/20 dark:bg-white/8'
				: 'border-transparent hover:bg-accent/60'
		)}
	>
		<button
			type="button"
			class="flex min-w-0 flex-1 items-center gap-3 rounded-lg px-3 py-2 text-left focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
			aria-current={current ? 'true' : undefined}
			data-testid={testId}
			{onclick}
		>
			<span class="grid size-6 shrink-0 place-items-center">{@render icon()}</span>
			<span class="min-w-0 flex-1">
				<span class="block truncate text-sm font-medium">{title}</span>
				<span class="block truncate text-xs text-muted-foreground">{detail}</span>
			</span>
			{#if current}
				<Check class="size-4 shrink-0 text-primary dark:text-foreground" />
			{/if}
		</button>
		{@render action?.()}
	</li>
{/snippet}

{#snippet projectRow(project: Project)}
	{#snippet icon()}
		<FrameworkIcon framework={project.framework} class="size-6" />
	{/snippet}
	{#snippet edit()}
		{#if canEdit(project)}
			<Button
				variant="ghost"
				size="icon"
				class="mr-1.5 size-8 shrink-0 text-muted-foreground hover:text-foreground"
				title={m.shell_project_picker_edit({ name: project.name })}
				aria-label={m.shell_project_picker_edit({ name: project.name })}
				data-testid="project-picker-edit"
				onclick={() => editProject(project)}
			>
				<Pencil class="size-4" />
			</Button>
		{/if}
	{/snippet}
	{@render row(
		isCurrent(project),
		'project-picker-project',
		project.name,
		getFrameworkLabel(project.framework),
		() => selectProject(project),
		icon,
		edit
	)}
{/snippet}

{#snippet allProjectsIcon()}
	<LayoutGrid class="size-5 text-muted-foreground" />
{/snippet}

<DialogPrimitive.Root bind:open>
	<DialogPrimitive.Portal>
		<DialogPrimitive.Overlay
			class="fixed inset-0 z-50 bg-black/50 data-[state=closed]:animate-out data-[state=closed]:fade-out-0 data-[state=open]:animate-in data-[state=open]:fade-in-0"
		/>
		<DialogPrimitive.Content
			data-testid="project-picker"
			class="fixed top-[12vh] left-1/2 z-50 flex max-h-[76vh] w-[calc(100%-2rem)] max-w-md -translate-x-1/2 flex-col overflow-hidden rounded-lg border bg-background duration-200 data-[state=closed]:animate-out data-[state=closed]:fade-out-0 data-[state=closed]:zoom-out-95 data-[state=open]:animate-in data-[state=open]:fade-in-0 data-[state=open]:zoom-in-95"
		>
			<div class="flex items-start justify-between gap-2 px-4 pt-4 pb-2">
				<div class="min-w-0">
					<DialogPrimitive.Title class="text-base font-semibold"
						>{m.shell_project_picker_title()}</DialogPrimitive.Title
					>
					<DialogPrimitive.Description class="text-sm text-muted-foreground">
						{m.shell_project_picker_description()}
					</DialogPrimitive.Description>
				</div>
				<DialogPrimitive.Close
					class="-mt-1 -mr-1 rounded-md p-1.5 text-muted-foreground hover:bg-accent hover:text-foreground focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
					aria-label={m.shell_close()}
				>
					<X class="size-4" />
				</DialogPrimitive.Close>
			</div>

			{#if showSearch}
				<div class="px-4 pb-2">
					<div class="relative">
						<Search
							class="pointer-events-none absolute top-1/2 left-2.5 size-4 -translate-y-1/2 text-muted-foreground"
						/>
						<input
							type="search"
							bind:value={query}
							onkeydown={selectFirstMatch}
							placeholder={m.shell_project_picker_search()}
							aria-label={m.shell_project_picker_search()}
							data-testid="project-picker-search"
							class="h-9 w-full rounded-md border border-input bg-transparent pr-3 pl-8 text-sm outline-none placeholder:text-muted-foreground focus-visible:border-ring focus-visible:ring-[3px] focus-visible:ring-ring/50"
						/>
					</div>
				</div>
			{/if}

			<div class="min-h-0 flex-1 space-y-2 overflow-y-auto px-3 pt-1 pb-3">
				{#each groups.grouped as { organization, all, projects } (organization.id)}
					{#if projects.length > 0 || (!query.trim() && all.length === 0)}
						{@const expanded = isExpanded(organization.id)}
						<section
							class={cn(collapsible && 'rounded-xl border')}
							data-testid="project-picker-organization"
						>
							<div class={cn('flex items-center gap-1', collapsible ? 'p-1' : 'pl-3')}>
								{#if collapsible}
									<button
										type="button"
										class="flex min-w-0 flex-1 items-center gap-2 rounded-lg px-2 py-2 text-left hover:bg-accent/60 focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
										aria-expanded={expanded}
										data-testid="project-picker-organization-toggle"
										onclick={() => (openedId = expanded ? null : organization.id)}
									>
										<ChevronRight
											class={cn(
												'size-4 shrink-0 text-muted-foreground transition-transform duration-150',
												expanded && 'rotate-90'
											)}
										/>
										<span class="truncate text-sm font-semibold">{organization.name}</span>
										<span class="ml-auto shrink-0 text-xs text-muted-foreground"
											>{countLabel(all.length)}</span
										>
									</button>
								{:else}
									<h3
										class="min-w-0 flex-1 truncate py-1.5 text-sm font-medium text-muted-foreground"
									>
										{organization.name}
									</h3>
								{/if}
								{#if authState.canManageOrganization(organization.id)}
									<Button
										variant="ghost"
										size="icon"
										class="mr-0.5 size-8 shrink-0 text-muted-foreground hover:text-foreground"
										title={m.shell_project_picker_org_settings({ name: organization.name })}
										aria-label={m.shell_project_picker_org_settings({ name: organization.name })}
										data-testid="project-picker-org-settings"
										onclick={() => openSettings(organization.id)}
									>
										<Settings class="size-4" />
									</Button>
								{/if}
							</div>
							{#if expanded}
								{#if all.length === 0}
									<p class="px-3 pb-3 text-sm text-muted-foreground">{m.shell_no_projects_yet()}</p>
								{:else}
									<ul class={cn('space-y-0.5', collapsible && 'px-1.5 pb-1.5')}>
										{#if all.length > 1 && !query.trim()}
											{@render row(
												organizationContext.active &&
													organizationContext.organizationId === organization.id,
												'project-picker-all-projects',
												m.shell_nav_overview(),
												m.shell_project_picker_all_desc(),
												() => openOverview(organization.id),
												allProjectsIcon
											)}
										{/if}
										{#each projects as project (project.id)}
											{@render projectRow(project)}
										{/each}
									</ul>
								{/if}
							{/if}
						</section>
					{/if}
				{/each}

				{#if groups.ungrouped.length > 0}
					<section class="mt-1">
						<h3 class="px-3 py-1.5 text-sm font-medium text-muted-foreground">
							{m.shell_other_projects()}
						</h3>
						<ul class="space-y-0.5">
							{#each groups.ungrouped as project (project.id)}
								{@render projectRow(project)}
							{/each}
						</ul>
					</section>
				{/if}

				{#if query.trim() && nothingMatches}
					<p class="px-2.5 py-6 text-center text-sm text-muted-foreground">
						{m.shell_project_picker_no_match()}
					</p>
				{:else if projectsState.projects.length === 0 && authState.organizations.length === 0}
					<p class="px-2.5 py-6 text-center text-sm text-muted-foreground">
						{m.shell_no_projects_yet()}
					</p>
				{/if}
			</div>

			<div class="border-t p-3">
				<Button
					variant="success"
					class="w-full shadow-none"
					data-testid="project-picker-new"
					onclick={addProject}
				>
					<Plus class="mr-2 size-4" />
					{m.shell_new_project()}
				</Button>
			</div>
		</DialogPrimitive.Content>
	</DialogPrimitive.Portal>
</DialogPrimitive.Root>
