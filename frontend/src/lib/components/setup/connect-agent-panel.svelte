<script lang="ts">
	import { onMount, tick } from 'svelte';
	import {
		ArrowLeft,
		ArrowUpRight,
		ChevronDown,
		CircleCheck,
		MessageSquareText,
		ShieldCheck
	} from '@lucide/svelte';
	import { api } from '$lib/api';
	import { Button } from '$lib/components/ui/button';
	import CopyButton from '$lib/components/traceway/copy-button.svelte';
	import AgentToolSelect from './agent-tool-select.svelte';
	import { projectsState } from '$lib/state/projects.svelte';
	import { skillAgentState } from '$lib/state/skill-agent.svelte';
	import {
		agentConnectionName,
		agentMcpUrl,
		agentPrompt,
		agentToolLabel,
		claudeCodeCommand,
		codexCommand,
		cursorInstallLink,
		newAgentConnections,
		readAgentTool,
		saveAgentTool,
		skillAgentForTool,
		vscodeInstallLink,
		type AgentConnection,
		type AgentToolId
	} from '$lib/utils/agent-connect';
	import * as m from '$lib/paraglide/messages';

	let { onConnections }: { onConnections?: (connections: AgentConnection[]) => void } = $props();

	const POLL_MS = 3000;

	let tool = $state<AgentToolId>(readAgentTool(skillAgentState.id));
	let showPrompt = $state(false);
	let manualCopy = $state(false);
	let copyField = $state<HTMLTextAreaElement>();

	let unavailable = $state(false);
	let known = $state<Set<string> | null>(null);
	let connections = $state<AgentConnection[]>([]);

	const mcpUrl = $derived(
		agentMcpUrl(projectsState.currentProject?.backendUrl, window.location.origin)
	);
	const prompt = $derived(agentPrompt(tool, mcpUrl));
	const approval = $derived.by(() => {
		if (showPrompt && prompt) {
			return tool === 'claude-code'
				? m.conn_agent_approve_claude_prompt()
				: m.conn_agent_prompt_approve();
		}
		switch (tool) {
			case 'claude-code':
				return m.conn_agent_approve_claude_code();
			case 'codex':
				return m.conn_agent_approve_codex();
			case 'cursor':
				return m.conn_agent_approve_cursor();
			case 'vscode':
				return m.conn_agent_approve_vscode();
			case 'claude-app':
				return m.conn_agent_approve_claude_app();
			case 'other':
				return m.conn_agent_approve_other();
		}
	});
	const fresh = $derived(known ? newAgentConnections(known, connections) : []);
	const existing = $derived(known ? connections.filter((c) => known!.has(c.id)) : []);
	const existingNames = $derived([...new Set(existing.map(agentConnectionName))].join(', '));

	function selectTool(next: AgentToolId) {
		tool = next;
		saveAgentTool(next);
		const skillAgent = skillAgentForTool(next);
		if (skillAgent) skillAgentState.select(skillAgent);
		manualCopy = false;
		showPrompt = false;
	}

	async function selectText() {
		manualCopy = true;
		await tick();
		copyField?.focus();
		copyField?.select();
	}

	let polling = false;
	async function poll() {
		if (polling || document.hidden) return;
		polling = true;
		try {
			const list: AgentConnection[] | null = await api.get('/me/agent-connections');
			unavailable = false;
			connections = Array.isArray(list) ? list : [];
			onConnections?.(connections);
			if (!known) known = new Set(connections.map((c) => c.id));
		} catch {
			unavailable = true;
		} finally {
			polling = false;
		}
	}

	onMount(() => {
		poll();
		const interval = setInterval(poll, POLL_MS);
		return () => clearInterval(interval);
	});
</script>

{#snippet step(number: 1 | 2)}
	<span
		class="flex size-6 shrink-0 items-center justify-center rounded-full bg-primary text-sm font-medium text-primary-foreground sm:size-7"
		aria-hidden="true">{number}</span
	>
{/snippet}

{#snippet copyBlock(title: string, value: string, action: string, command = false)}
	<div class="space-y-2">
		<div class="flex items-center justify-between gap-2">
			<h3 class="flex items-center gap-3 leading-5 font-medium">
				{@render step(1)}
				{title}
			</h3>
			<CopyButton
				text={value}
				title={action}
				label={m.setup_copy()}
				variant="default"
				onCopyError={selectText}
			/>
		</div>
		{#if manualCopy}
			<label class="block text-sm sm:ml-10">
				{m.conn_agent_manual_copy()}
				<textarea
					bind:this={copyField}
					class="mt-1 block field-sizing-content max-h-52 w-full rounded-md border bg-background p-2 font-mono text-[13px]"
					readonly
					rows="3"
					{value}
				></textarea>
			</label>
		{:else}
			<code
				class="block rounded-lg border bg-muted/55 p-3 font-mono text-xs leading-5 [overflow-wrap:anywhere] whitespace-pre-wrap select-all max-[374px]:text-balance max-[340px]:px-2 min-[405px]:text-[13px] sm:ml-10 sm:p-4 sm:text-sm sm:leading-6"
			>
				{#if command}
					{#each value.split(' ') as word, i (i)}{i ? ' ' : ''}<span
							class="inline-block max-w-full align-top">{word}</span
						>{/each}
				{:else}
					{value}
				{/if}
			</code>
		{/if}
	</div>
{/snippet}

<div class="min-w-0">
	<div class="flex flex-wrap items-center gap-1.5 pr-8 min-[360px]:gap-2">
		<span class="text-lg font-semibold tracking-tight min-[360px]:text-xl sm:text-2xl"
			>{m.conn_agent_connect()}</span
		>
		<AgentToolSelect
			value={tool}
			onChange={selectTool}
			class="gap-1.5 px-2 text-sm font-semibold data-[size=sm]:h-9 min-[360px]:px-2.5 min-[360px]:text-base sm:text-lg sm:data-[size=sm]:h-10 [&_svg]:size-4"
		/>
	</div>
	<details class="group mt-2 text-sm text-muted-foreground sm:mt-3 sm:text-[15px]">
		<summary
			class="flex w-fit cursor-pointer list-none items-center gap-1.5 rounded-sm py-0.5 hover:text-foreground [&::-webkit-details-marker]:hidden"
		>
			<ShieldCheck class="size-4 shrink-0" aria-hidden="true" />
			{m.conn_agent_access_summary()}
			<ChevronDown class="size-3.5 shrink-0 group-open:rotate-180" aria-hidden="true" />
		</summary>
		<p class="mt-1 ml-6 text-pretty">{m.conn_agent_access_detail()}</p>
	</details>

	<ol class="mt-4 space-y-4 text-sm leading-6 sm:mt-6 sm:space-y-5 sm:text-base sm:leading-7">
		<li>
			{#key tool}
				{#if showPrompt && prompt}
					{@render copyBlock(
						tool === 'other'
							? m.conn_agent_prompt_paste_other()
							: m.conn_agent_prompt_paste({ tool: agentToolLabel(tool) }),
						prompt,
						m.conn_agent_prompt_copy()
					)}
				{:else if tool === 'claude-code' || tool === 'codex'}
					{@render copyBlock(
						m.conn_agent_add_terminal(),
						tool === 'claude-code' ? claudeCodeCommand(mcpUrl) : codexCommand(mcpUrl),
						m.conn_agent_copy_command(),
						true
					)}
				{:else if tool === 'cursor' || tool === 'vscode'}
					<div class="flex items-center gap-3">
						{@render step(1)}
						<Button
							href={tool === 'cursor' ? cursorInstallLink(mcpUrl) : vscodeInstallLink(mcpUrl)}
							class="gap-2"
						>
							{tool === 'cursor' ? m.conn_agent_cursor_button() : m.conn_agent_vscode_button()}
							<ArrowUpRight class="size-4" aria-hidden="true" />
						</Button>
					</div>
				{:else}
					{@render copyBlock(
						tool === 'claude-app' ? m.conn_agent_claude_app_title() : m.conn_agent_other_title(),
						mcpUrl,
						m.conn_agent_copy_url()
					)}
					<p class="mt-2 text-pretty sm:ml-10">
						{tool === 'claude-app' ? m.conn_agent_claude_app_desc() : m.conn_agent_other_desc()}
						{#if tool === 'claude-app' && !__CLOUD_MODE__}
							<span class="text-muted-foreground">{m.conn_agent_claude_app_public()}</span>
						{/if}
					</p>
				{/if}
			{/key}
		</li>
		<li class="flex items-start gap-3 text-pretty">
			{@render step(2)}
			<p>
				{#each approval.split('`') as part, index (index)}
					{#if index % 2 === 1}<code
							class="rounded bg-muted px-1 py-0.5 font-mono text-[13px] whitespace-nowrap sm:text-sm"
							>{part}</code
						>{:else}{part}{/if}
				{/each}
			</p>
		</li>
	</ol>
	{#if prompt}
		<button
			type="button"
			class="mt-2 ml-9 inline-flex min-h-8 cursor-pointer items-center gap-1.5 rounded-sm text-sm font-medium text-primary underline-offset-4 hover:underline sm:ml-10 sm:text-[15px]"
			onclick={() => {
				showPrompt = !showPrompt;
				manualCopy = false;
			}}
		>
			{#if showPrompt}
				<ArrowLeft class="size-4" aria-hidden="true" />
				{m.conn_agent_prompt_hide()}
			{:else}
				<MessageSquareText class="size-4" aria-hidden="true" />
				{m.conn_agent_prompt_show()}
			{/if}
		</button>
	{/if}

	<div
		class="mt-4 flex flex-wrap items-start justify-between gap-x-2 gap-y-1 border-t pt-4 text-xs leading-5 text-muted-foreground min-[360px]:text-[13px] sm:mt-6 sm:pt-5 sm:text-sm"
	>
		<div role="status" aria-live="polite" class="min-w-0 [overflow-wrap:anywhere]">
			{#if unavailable}
				{m.conn_agent_status_unavailable()}
			{:else if fresh.length > 0}
				<p class="flex items-start gap-1.5 font-medium text-green-700 dark:text-green-500">
					<CircleCheck class="mt-0.5 size-4 shrink-0" aria-hidden="true" />
					<span>
						{m.conn_agent_status_connected({ name: agentConnectionName(fresh[0]) })}
						· {fresh[0].scope === 'traceway:write'
							? m.conn_agent_access_write()
							: m.conn_agent_access_read()}
					</span>
				</p>
				<p class="mt-1">{m.conn_agent_status_connected_hint()}</p>
			{:else}
				<p class="flex items-center gap-2">
					<span
						class="mx-0.5 size-1.5 rounded-full bg-amber-500 ring-[3px] ring-amber-500/15"
						aria-hidden="true"
					></span>
					{m.conn_agent_status_waiting()}
				</p>
				{#if existingNames}
					<p class="mt-1">{m.conn_agent_status_existing({ names: existingNames })}</p>
				{/if}
			{/if}
		</div>
		<a
			href="https://docs.tracewayapp.com/learn/ai-agents"
			target="_blank"
			rel="noopener noreferrer"
			class="inline-flex items-center gap-0.5 underline-offset-4 hover:text-foreground hover:underline"
		>
			{m.conn_agent_more_link()}
			<ArrowUpRight class="size-3.5" aria-hidden="true" />
		</a>
	</div>
</div>
