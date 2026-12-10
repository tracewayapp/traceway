<script lang="ts">
	import * as Select from '$lib/components/ui/select';
	import { skillAgentState } from '$lib/state/skill-agent.svelte';
	import { SKILL_AGENTS, type SkillAgent } from '$lib/utils/skill-agents';
	import { cn } from '$lib/utils';
	import * as m from '$lib/paraglide/messages';

	let { class: className }: { class?: string } = $props();
</script>

{#snippet agentIcon(agent: SkillAgent)}
	<svg
		class="size-3.5 text-foreground"
		viewBox="0 0 24 24"
		fill="currentColor"
		fill-rule={agent.iconEvenOdd ? 'evenodd' : undefined}
		aria-hidden="true"
	>
		<path d={agent.iconPath} />
	</svg>
{/snippet}

<Select.Root
	type="single"
	value={skillAgentState.id}
	onValueChange={(id) => skillAgentState.select(id)}
>
	<Select.Trigger
		size="sm"
		class={cn('shrink-0', className)}
		aria-label={m.setup_coding_agent_aria()}
	>
		<span class="flex items-center gap-2">
			{@render agentIcon(skillAgentState.agent)}
			{skillAgentState.agent.name}
		</span>
	</Select.Trigger>
	<Select.Content align="end">
		{#each SKILL_AGENTS as agent (agent.id)}
			<Select.Item value={agent.id} label={agent.name}>
				{@render agentIcon(agent)}
				{agent.name}
			</Select.Item>
		{/each}
	</Select.Content>
</Select.Root>
