<script lang="ts">
	import { onMount } from 'svelte';
	import { Bot, CircleCheck } from '@lucide/svelte';
	import { Button } from '$lib/components/ui/button';
	import { codingAgents } from '$lib/state/coding-agents.svelte';
	import { cn } from '$lib/utils';
	import { agentConnectionName } from '$lib/utils/agent-connect';
	import * as m from '$lib/paraglide/messages';

	let { class: className }: { class?: string } = $props();

	const names = $derived(
		[...new Set(codingAgents.connections.map(agentConnectionName))].join(', ')
	);

	// The popup belongs to the sidebar button and closes on a click outside it, this one included,
	// so it opens once this click is over.
	function openPopup() {
		setTimeout(() => (codingAgents.open = true));
	}

	onMount(() => codingAgents.refresh());
</script>

{#if codingAgents.loaded || codingAgents.unavailable}
	<div
		class={cn(
			'flex flex-col gap-3 rounded-lg border px-4 py-3 sm:flex-row sm:items-center',
			names ? 'bg-card' : 'border-primary/25 bg-primary/5',
			className
		)}
	>
		<div class="flex min-w-0 flex-1 items-start gap-3">
			{#if codingAgents.unavailable}
				<p class="text-sm text-muted-foreground" role="status">
					{m.conn_agent_status_unavailable()}
				</p>
			{:else if names}
				<CircleCheck
					class="mt-0.5 size-5 shrink-0 text-green-600 dark:text-green-500"
					aria-hidden="true"
				/>
				<p class="min-w-0 text-sm [overflow-wrap:anywhere]">
					<span class="font-medium">{m.conn_agent_banner_connected({ names })}</span>
					<span class="text-muted-foreground">{m.conn_agent_banner_connected_desc()}</span>
				</p>
			{:else}
				<Bot class="mt-0.5 size-5 shrink-0 text-primary" aria-hidden="true" />
				<p class="min-w-0 text-sm">
					<span class="font-medium">{m.conn_agent_banner_title()}</span>
					<span class="text-muted-foreground">{m.conn_agent_banner_desc()}</span>
				</p>
			{/if}
		</div>
		<Button
			variant={names ? 'link' : 'default'}
			size="sm"
			class={cn('ml-8 shrink-0 self-start sm:ml-0 sm:self-auto', names && 'h-auto px-0')}
			onclick={openPopup}
		>
			{names ? m.conn_agent_banner_manage() : m.conn_agent_banner_button()}
		</Button>
	</div>
{/if}
