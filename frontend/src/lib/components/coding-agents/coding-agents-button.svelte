<script lang="ts">
	import { X } from '@lucide/svelte';
	import * as Popover from '$lib/components/ui/popover';
	import * as Sidebar from '$lib/components/ui/sidebar';
	import { useSidebar } from '$lib/components/ui/sidebar';
	import { codingAgents } from '$lib/state/coding-agents.svelte';
	import { cn } from '$lib/utils';
	import { agentConnectionTool, agentToolIcon, type AgentToolId } from '$lib/utils/agent-connect';
	import * as m from '$lib/paraglide/messages';
	import CodingAgentsPanel from './coding-agents-panel.svelte';
	import McpIcon from './mcp-icon.svelte';

	const sidebar = useSidebar();
	const iconMode = $derived(sidebar.state === 'collapsed' && !sidebar.isMobile);
	const connected = $derived(codingAgents.connections.length > 0);
	const label = $derived(
		!codingAgents.loaded || codingAgents.unavailable
			? m.shell_nav_coding_agents()
			: connected
				? m.shell_coding_agents_connected_aria()
				: m.shell_coding_agents_not_connected_aria()
	);
	const connectedTools = $derived(
		[...new Set(codingAgents.connections.map(agentConnectionTool))].filter((tool) => tool !== null)
	);
	// Nothing until the list is in, so the examples don't flash before the connected ones.
	const logos = $derived<AgentToolId[]>(
		connectedTools.length > 0
			? connectedTools.slice(0, 3)
			: codingAgents.loaded || codingAgents.unavailable
				? ['claude-code', 'codex', 'cursor']
				: []
	);
</script>

{#snippet trigger(props: Record<string, unknown>)}
	<Sidebar.SidebarMenuButton
		{...props}
		data-testid="coding-agents-button"
		aria-label={label}
		tooltipContent={label}
		tooltipContentProps={{ hidden: !iconMode || codingAgents.open }}
		isActive={codingAgents.open}
		class={cn(
			// The border takes a pixel from the padding, so the icon stays in line with the menu's.
			'h-9 border px-[7px] group-data-[collapsible=icon]:p-[7px]! active:border-transparent!',
			codingAgents.open
				? 'border-transparent'
				: 'border-sidebar-border bg-background/60 dark:border-white/14 dark:bg-white/4'
		)}
	>
		<McpIcon />
		<span class="mr-auto truncate group-data-[collapsible=icon]:hidden"
			>{m.shell_nav_coding_agents()}</span
		>
		<span
			class={cn(
				'-ml-1 flex shrink-0 items-center gap-1 group-data-[collapsible=icon]:hidden',
				!codingAgents.open && 'text-foreground/65'
			)}
			aria-hidden="true"
		>
			{#each logos as tool (tool)}
				{@const icon = agentToolIcon(tool)}
				{#if icon}
					<svg
						data-testid="coding-agents-logo-{tool}"
						class="size-[13px]!"
						viewBox="0 0 24 24"
						fill="currentColor"
						fill-rule={icon.evenOdd ? 'evenodd' : undefined}><path d={icon.path} /></svg
					>
				{/if}
			{/each}
		</span>
	</Sidebar.SidebarMenuButton>
{/snippet}

{#if sidebar.isMobile}
	{@render trigger({
		onclick: () => {
			sidebar.setOpenMobile(false);
			codingAgents.open = true;
		}
	})}
{:else}
	<Popover.Root bind:open={codingAgents.open}>
		<Popover.Trigger>
			{#snippet child({ props })}{@render trigger(props)}{/snippet}
		</Popover.Trigger>
		<Popover.Content
			side="right"
			align="start"
			sideOffset={iconMode ? 10 : 18}
			collisionPadding={12}
			class="relative max-h-[var(--bits-popover-content-available-height)] w-[36rem] max-w-[var(--bits-popover-content-available-width)] overflow-y-auto rounded-xl p-5 shadow-xl"
		>
			<CodingAgentsPanel />
			<Popover.Close
				aria-label={m.shell_close()}
				class="absolute top-4 right-4 grid size-8 cursor-pointer place-items-center rounded-md text-muted-foreground hover:bg-muted hover:text-foreground"
				><X class="size-4" /></Popover.Close
			>
		</Popover.Content>
	</Popover.Root>
{/if}
