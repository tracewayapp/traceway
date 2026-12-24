<script lang="ts">
	import FrameworkIcon from '$lib/components/framework-icon.svelte';
	import { organizationContext } from '$lib/state/organization-context.svelte';
	import { projectColor } from '$lib/utils/project-colors';
	import * as m from '$lib/paraglide/messages';

	interface Props {
		// The selected project, or '' for all of them.
		value: string;
		onSelect: (id: string) => void;
		counts?: Record<string, number>;
		swatches?: boolean;
	}

	let { value, onSelect, counts, swatches = false }: Props = $props();

	const projects = $derived(organizationContext.projects);
	const total = $derived(
		counts ? Object.values(counts).reduce((sum, count) => sum + count, 0) : undefined
	);

	function compact(count: number): string {
		return count >= 10_000
			? count.toLocaleString(undefined, { notation: 'compact', maximumFractionDigits: 1 })
			: count.toLocaleString();
	}
</script>

{#snippet countLabel(count: number | undefined)}
	{#if count !== undefined}
		<span class="font-normal text-muted-foreground tabular-nums">{compact(count)}</span>
	{/if}
{/snippet}

{#snippet choice(id: string)}
	{@const project = projects.find((candidate) => candidate.id === id)}
	<button
		type="button"
		class="flex h-8 shrink-0 items-center gap-2 rounded-md border px-2.5 text-sm focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none focus-visible:ring-inset {value ===
		id
			? 'border-primary bg-primary/8 font-medium dark:border-white/30 dark:bg-white/10'
			: 'hover:bg-muted/60'}"
		aria-pressed={value === id}
		onclick={() => onSelect(value === id ? '' : id)}
	>
		{#if project}
			{#if swatches}
				<span class="size-2.5 rounded-[3px]" style="background:{projectColor(projects, id)}"></span>
			{/if}
			<FrameworkIcon framework={project.framework} class="size-4" />
			{project.name}
			{@render countLabel(counts ? (counts[id] ?? 0) : undefined)}
		{:else}
			{m.org_explore_all_projects()}
			{@render countLabel(total)}
		{/if}
	</button>
{/snippet}

<div
	class="flex gap-1.5 overflow-x-auto [scrollbar-width:none]"
	role="group"
	aria-label={m.org_explore_filter_aria()}
>
	{@render choice('')}
	{#each projects as project (project.id)}
		{@render choice(project.id)}
	{/each}
</div>
