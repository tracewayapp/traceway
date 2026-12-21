<script lang="ts">
	import { onMount } from 'svelte';
	import { Bot, CircleCheck, X } from '@lucide/svelte';
	import { api } from '$lib/api';
	import * as AlertDialog from '$lib/components/ui/alert-dialog';
	import { Button } from '$lib/components/ui/button';
	import { cn } from '$lib/utils';
	import { agentConnectionName, type AgentConnection } from '$lib/utils/agent-connect';
	import ConnectAgentPanel from './connect-agent-panel.svelte';
	import * as m from '$lib/paraglide/messages';

	let { class: className }: { class?: string } = $props();

	let open = $state(false);
	let connections = $state<AgentConnection[] | null>(null);

	const names = $derived(
		connections ? [...new Set(connections.map(agentConnectionName))].join(', ') : ''
	);

	onMount(async () => {
		try {
			const list: AgentConnection[] | null = await api.get('/me/agent-connections');
			connections = Array.isArray(list) ? list : [];
		} catch {
			connections = [];
		}
	});
</script>

{#if connections !== null}
	<div
		class={cn(
			'flex flex-col gap-3 rounded-lg border px-4 py-3 sm:flex-row sm:items-center',
			names ? 'bg-card' : 'border-primary/25 bg-primary/5',
			className
		)}
	>
		<div class="flex min-w-0 flex-1 items-start gap-3">
			{#if names}
				<CircleCheck
					class="mt-0.5 size-5 shrink-0 text-green-600 dark:text-green-500"
					aria-hidden="true"
				/>
				<p class="min-w-0 text-sm">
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
			onclick={() => (open = true)}
		>
			{names ? m.conn_agent_banner_another() : m.conn_agent_banner_button()}
		</Button>
	</div>
{/if}

<AlertDialog.Root bind:open>
	<AlertDialog.Content
		class="w-[calc(100%-1.5rem)] max-w-[46rem] gap-0 rounded-xl p-4 sm:p-6"
		interactOutsideBehavior="close"
	>
		<AlertDialog.Title class="sr-only">{m.conn_agent_title()}</AlertDialog.Title>
		<AlertDialog.Description class="sr-only">{m.conn_agent_desc()}</AlertDialog.Description>
		<ConnectAgentPanel onConnections={(list) => (connections = list)} />
		<AlertDialog.Cancel
			aria-label={m.shell_close()}
			class="absolute top-4 right-3 size-9 border-0 bg-transparent p-0 text-muted-foreground shadow-none hover:bg-muted sm:top-6 sm:right-5 dark:bg-transparent"
			><X class="size-[18px]" /></AlertDialog.Cancel
		>
	</AlertDialog.Content>
</AlertDialog.Root>
