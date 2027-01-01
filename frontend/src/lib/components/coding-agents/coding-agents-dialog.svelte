<script lang="ts">
	import { X } from '@lucide/svelte';
	import * as AlertDialog from '$lib/components/ui/alert-dialog';
	import { codingAgents } from '$lib/state/coding-agents.svelte';
	import * as m from '$lib/paraglide/messages';
	import CodingAgentsPanel from './coding-agents-panel.svelte';
</script>

<!-- For screens where the sidebar button cannot hold the popup: phones and the setup pages. -->
<AlertDialog.Root bind:open={codingAgents.open}>
	<AlertDialog.Content
		class="block w-[calc(100%-1rem)] max-w-[38rem] rounded-xl p-4 sm:p-5"
		interactOutsideBehavior="close"
	>
		<AlertDialog.Title class="sr-only">{m.shell_nav_coding_agents()}</AlertDialog.Title>
		<AlertDialog.Description class="sr-only">{m.conn_agent_desc()}</AlertDialog.Description>
		<CodingAgentsPanel />
		<AlertDialog.Cancel
			aria-label={m.shell_close()}
			class="absolute top-3 right-3 size-9 border-0 bg-transparent p-0 text-muted-foreground shadow-none hover:bg-muted dark:bg-transparent"
			><X class="size-4" /></AlertDialog.Cancel
		>
	</AlertDialog.Content>
</AlertDialog.Root>
