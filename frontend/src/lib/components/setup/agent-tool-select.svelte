<script lang="ts">
	import { Plug } from '@lucide/svelte';
	import * as Select from '$lib/components/ui/select';
	import {
		AGENT_TOOL_IDS,
		agentToolIcon,
		agentToolLabel,
		type AgentToolId
	} from '$lib/utils/agent-connect';
	import { cn } from '$lib/utils';
	import * as m from '$lib/paraglide/messages';

	let {
		value,
		onChange,
		class: className
	}: { value: AgentToolId; onChange: (tool: AgentToolId) => void; class?: string } = $props();
</script>

{#snippet toolIcon(tool: AgentToolId)}
	{@const icon = agentToolIcon(tool)}
	{#if icon}
		<svg
			class="size-3.5 shrink-0 text-foreground"
			viewBox="0 0 24 24"
			fill="currentColor"
			fill-rule={icon.evenOdd ? 'evenodd' : undefined}
			aria-hidden="true"
		>
			<path d={icon.path} />
		</svg>
	{:else}
		<Plug class="size-3.5 shrink-0 text-foreground" aria-hidden="true" />
	{/if}
{/snippet}

<Select.Root
	type="single"
	{value}
	onValueChange={(id) => {
		if (AGENT_TOOL_IDS.includes(id as AgentToolId)) onChange(id as AgentToolId);
	}}
>
	<Select.Trigger
		size="sm"
		class={cn('shrink-0', className)}
		aria-label={m.conn_agent_tools_label()}
	>
		<span class="flex items-center gap-2">
			{@render toolIcon(value)}
			{agentToolLabel(value)}
		</span>
	</Select.Trigger>
	<Select.Content align="start">
		{#each AGENT_TOOL_IDS as tool (tool)}
			<Select.Item value={tool} label={agentToolLabel(tool)}>
				{@render toolIcon(tool)}
				{agentToolLabel(tool)}
			</Select.Item>
		{/each}
	</Select.Content>
</Select.Root>
