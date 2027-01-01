<script lang="ts">
	import { onMount, untrack } from 'svelte';
	import { SvelteMap } from 'svelte/reactivity';
	import { ArrowUpRight, ChevronDown, Plug, Plus, Trash2 } from '@lucide/svelte';
	import { toast } from 'svelte-sonner';
	import { Button } from '$lib/components/ui/button';
	import { Switch } from '$lib/components/ui/switch';
	import * as Select from '$lib/components/ui/select';
	import FrameworkIcon from '$lib/components/framework-icon.svelte';
	import CopyButton from '$lib/components/traceway/copy-button.svelte';
	import { codingAgents } from '$lib/state/coding-agents.svelte';
	import { organizationContext } from '$lib/state/organization-context.svelte';
	import { projectsState } from '$lib/state/projects.svelte';
	import { skillAgentState } from '$lib/state/skill-agent.svelte';
	import {
		AGENT_TOOL_IDS,
		agentConnectionName,
		agentConnectionTool,
		agentMcpUrl,
		agentProjectMcpUrl,
		agentSetup,
		agentToolIcon,
		agentToolLabel,
		readAgentTool,
		saveAgentTool,
		skillAgentForTool,
		type AgentConnection,
		type AgentToolId
	} from '$lib/utils/agent-connect';
	import { formatDateTime, formatRelativeTimeAgo } from '$lib/utils/formatters';
	import { getErrorMessage } from '$lib/utils/errors';
	import { cn } from '$lib/utils';
	import * as m from '$lib/paraglide/messages';
	import McpIcon from './mcp-icon.svelte';

	const POLL_MS = 2000;

	let tool = $state<AgentToolId>(readAgentTool(skillAgentState.id));
	let adding = $state(false);
	let advanced = $state(false);
	let folderOnly = $state(false);
	let asPrompt = $state(false);
	let manualCopy = $state('');

	// The organization pages have no current project, so a one-folder setup asks for one.
	const projectChoices = $derived(organizationContext.active ? organizationContext.projects : []);
	let chosenProjectId = $state('');
	const project = $derived(
		organizationContext.active
			? (projectChoices.find((p) => p.id === chosenProjectId) ?? projectChoices[0] ?? null)
			: projectsState.currentProject
	);
	const inFolder = $derived(folderOnly && project !== null);
	const mcpUrl = $derived(agentMcpUrl(project?.backendUrl, window.location.origin));
	const setup = $derived(
		inFolder && project
			? agentSetup(tool, agentProjectMcpUrl(mcpUrl, project.id), project.name)
			: agentSetup(tool, mcpUrl)
	);
	const question = $derived(
		project ? m.conn_agent_question({ project: project.name }) : m.conn_agent_question_all()
	);

	const connections = $derived(codingAgents.connections);
	const logins = $derived.by(() => {
		const names = connections.map(agentConnectionName);
		const counts = new SvelteMap<string, number>();
		for (const name of names) counts.set(name, (counts.get(name) ?? 0) + 1);
		return connections.map((connection, i) => ({
			connection,
			name: counts.get(names[i]) === 1 ? names[i] : `${names[i]} · ${connection.id.slice(0, 8)}`
		}));
	});
	const showSetup = $derived(adding || connections.length === 0);

	let removingId = $state('');
	let removeBusy = $state(false);
	let removeError = $state('');

	let knownCount = untrack(() => connections.length);
	$effect(() => {
		if (connections.length > knownCount) adding = false;
		knownCount = connections.length;
	});

	function selectTool(next: AgentToolId) {
		tool = next;
		saveAgentTool(next);
		const skillAgent = skillAgentForTool(next);
		if (skillAgent) skillAgentState.select(skillAgent);
		manualCopy = '';
	}

	async function remove(connection: AgentConnection) {
		removeBusy = true;
		removeError = '';
		try {
			await codingAgents.remove(connection.id);
			removingId = '';
			toast.success(m.conn_agent_removed(), { position: 'top-center' });
		} catch (e) {
			removeError = getErrorMessage(e) || m.conn_agent_remove_failed();
		} finally {
			removeBusy = false;
		}
	}

	onMount(() => {
		codingAgents.refresh();
		const timer = setInterval(() => {
			if (!document.hidden) codingAgents.refresh();
		}, POLL_MS);
		return () => clearInterval(timer);
	});
</script>

{#snippet logo(id: AgentToolId | null)}
	{@const icon = id && agentToolIcon(id)}
	{#if icon}
		<svg
			class="size-5 shrink-0"
			viewBox="0 0 24 24"
			fill="currentColor"
			fill-rule={icon.evenOdd ? 'evenodd' : undefined}
			aria-hidden="true"
		>
			<path d={icon.path} />
		</svg>
	{:else}
		<Plug class="size-5 shrink-0" aria-hidden="true" />
	{/if}
{/snippet}

{#snippet withCode(text: string)}
	{#each text.split('`') as part, i (i)}{#if i % 2}<code
				class="inline-block max-w-full rounded bg-muted px-1 py-0.5 font-mono text-[13px] [overflow-wrap:anywhere]"
				>{part}</code
			>{:else}{part}{/if}{/each}
{/snippet}

{#snippet step(number: 1 | 2)}
	<span
		class="mt-px flex size-5 shrink-0 items-center justify-center rounded-full bg-primary text-xs font-medium text-primary-foreground"
		aria-hidden="true">{number}</span
	>
{/snippet}

{#snippet copyBlock(title: string, value: string, action: string)}
	<div class="flex min-h-8 flex-wrap items-start justify-between gap-2">
		<h3 class="flex min-w-0 flex-[1_1_10rem] gap-2.5 pt-1 font-medium">
			{@render step(1)}<span>{@render withCode(title)}</span>
		</h3>
		<CopyButton
			text={value}
			title={action}
			label={action}
			variant="default"
			onCopyError={() => (manualCopy = value)}
		/>
	</div>
	{#if manualCopy === value}
		<label class="mt-2 block text-[13px]">
			{m.conn_agent_manual_copy()}
			<textarea
				class="mt-1 block field-sizing-content max-h-52 w-full rounded-lg border bg-background p-3 font-mono text-[13px] leading-5"
				readonly
				{value}
				{@attach (node: HTMLTextAreaElement) => {
					node.focus();
					node.select();
				}}
			></textarea>
		</label>
	{:else}
		<code
			class="mt-2 block rounded-lg border bg-muted/55 p-3 font-mono text-[13px] leading-5 [overflow-wrap:anywhere] whitespace-pre-wrap select-all"
			>{value}</code
		>
	{/if}
{/snippet}

<div class="@container min-w-0 text-sm [overflow-wrap:anywhere]" data-testid="coding-agents-panel">
	<div class="flex items-start gap-3 pr-8">
		<span class="grid size-9 shrink-0 place-items-center rounded-lg bg-primary/10 text-primary">
			<McpIcon class="size-5" />
		</span>
		<div class="min-w-0">
			<h2 class="text-base leading-6 font-semibold">
				{connections.length ? m.shell_nav_coding_agents() : m.conn_agent_title()}
			</h2>
			<p class="text-pretty text-muted-foreground">
				{connections.length ? m.conn_agent_connected_desc() : m.conn_agent_desc()}
			</p>
		</div>
	</div>

	{#if connections.length}
		<ul class="mt-4 divide-y rounded-lg border">
			{#each logins as { connection, name } (connection.id)}
				{@const time = formatRelativeTimeAgo(connection.lastActiveAt)}
				<li class="px-3 py-2.5">
					{#if removingId === connection.id}
						<p class="text-pretty">
							<span class="font-medium">{m.conn_agent_remove_title({ name })}</span>
							{m.conn_agent_remove_desc()}
						</p>
						{#if removeError}
							<p class="mt-1 text-destructive" role="alert">{removeError}</p>
						{/if}
						<div class="mt-2.5 flex flex-wrap justify-end gap-2">
							<Button variant="outline" size="sm" onclick={() => (removingId = '')}>
								{m.shell_cancel()}
							</Button>
							<Button
								variant="destructive"
								size="sm"
								class="gap-1.5"
								disabled={removeBusy}
								onclick={() => remove(connection)}
							>
								<Trash2 class="size-4" />
								{m.conn_agent_remove_confirm()}
							</Button>
						</div>
					{:else}
						<div class="flex items-center gap-3">
							{@render logo(agentConnectionTool(connection))}
							<div class="min-w-0 flex-1">
								<p class="flex flex-wrap items-center gap-x-2.5 font-medium">
									<span>{name}</span>
									{#if !codingAgents.unavailable}
										<span
											class="flex shrink-0 items-center gap-1.5 text-[13px] text-green-700 dark:text-green-400"
										>
											<span class="size-2 rounded-full bg-green-500" aria-hidden="true"></span>
											{m.conn_agent_connected()}
										</span>
									{/if}
								</p>
								<p
									class="text-[13px] text-pretty text-muted-foreground"
									title={formatDateTime(connection.lastActiveAt)}
								>
									{connection.scope === 'traceway:write'
										? m.conn_agent_used_write({ time })
										: m.conn_agent_used_read({ time })}
								</p>
							</div>
							<Button
								variant="ghost"
								size="sm"
								class="text-muted-foreground"
								aria-label={m.conn_agent_remove_aria({ name })}
								onclick={() => {
									removingId = connection.id;
									removeError = '';
								}}
							>
								{m.conn_agent_remove()}
							</Button>
						</div>
					{/if}
				</li>
			{/each}
		</ul>
		{#if codingAgents.unavailable && !showSetup}
			<p class="mt-2 text-muted-foreground" role="status">{m.conn_agent_status_unavailable()}</p>
		{/if}
	{/if}

	{#if !showSetup}
		<div class="mt-3 flex items-center justify-between gap-3 rounded-lg bg-muted/55 py-2 pr-2 pl-3">
			<p class="text-pretty">{m.conn_agent_ask({ question })}</p>
			<CopyButton text={question} title={m.conn_agent_copy_question()} label={m.setup_copy()} />
		</div>
		<Button variant="outline" class="mt-4 gap-2" onclick={() => (adding = true)}>
			<Plus class="size-4" />
			{m.conn_agent_banner_another()}
		</Button>
	{:else}
		<div
			class="mt-4 grid grid-cols-3 gap-1.5 @min-[30rem]:grid-cols-6"
			role="radiogroup"
			aria-label={m.conn_agent_tools_label()}
		>
			{#each AGENT_TOOL_IDS as id (id)}
				<button
					type="button"
					role="radio"
					aria-checked={tool === id}
					class={cn(
						'flex h-16 cursor-pointer flex-col items-center justify-center gap-1.5 rounded-lg border text-xs whitespace-nowrap transition-colors focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none',
						tool === id
							? 'border-primary bg-primary/10 font-medium'
							: 'text-muted-foreground hover:bg-muted/60 hover:text-foreground'
					)}
					onclick={() => selectTool(id)}
				>
					{@render logo(id)}
					{agentToolLabel(id)}
				</button>
			{/each}
		</div>

		<p class="mt-3 text-[13px] font-medium text-muted-foreground">
			{inFolder && project
				? m.conn_agent_scope_folder({ project: project.name })
				: m.conn_agent_scope_all()}
		</p>
		<ol class="mt-2 space-y-3">
			<li>
				{#if asPrompt}
					{@render copyBlock(
						inFolder && project
							? m.conn_agent_prompt_paste_folder({ project: project.name })
							: m.conn_agent_prompt_paste(),
						setup.prompt,
						m.conn_agent_prompt_copy()
					)}
				{:else if setup.code && setup.copyLabel}
					{@render copyBlock(setup.title, setup.code, setup.copyLabel)}
				{:else if setup.link}
					<div class="flex flex-wrap items-center justify-between gap-2">
						<h3 class="flex gap-2.5 font-medium">{@render step(1)}{setup.title}</h3>
						<Button href={setup.link.href} size="sm" class="gap-1.5">
							{setup.link.label}
							<ArrowUpRight class="size-4" aria-hidden="true" />
						</Button>
					</div>
				{/if}
				{#if !asPrompt}
					<p class="mt-2 text-[13px] text-pretty text-muted-foreground">
						{@render withCode(setup.hint)}
					</p>
				{/if}
			</li>
			<li class="flex gap-2.5">
				{@render step(2)}
				<div class="min-w-0">
					<p class="text-pretty">
						{#if asPrompt}
							{m.conn_agent_prompt_approve()}
						{:else}
							{@render withCode(setup.approve)}
						{/if}
					</p>
					{#if setup.note && !asPrompt}
						<p class="mt-2 text-[13px] text-pretty text-muted-foreground">
							{@render withCode(setup.note)}
						</p>
					{/if}
				</div>
			</li>
		</ol>

		<div class="mt-4 border-t pt-3">
			<div class="flex items-center justify-between gap-4 text-[13px] text-muted-foreground">
				<span role="status" class="flex items-center gap-2">
					{#if codingAgents.unavailable}
						{m.conn_agent_status_unavailable()}
					{:else}
						<span
							class="mx-0.5 size-1.5 animate-pulse rounded-full bg-amber-500 ring-[3px] ring-amber-500/20 motion-reduce:animate-none"
							aria-hidden="true"
						></span>
						{m.conn_agent_status_waiting()}
					{/if}
				</span>
				<Button
					variant="ghost"
					size="sm"
					class="-mr-2 gap-1.5 text-muted-foreground"
					aria-expanded={advanced}
					aria-controls="coding-agents-advanced"
					onclick={() => (advanced = !advanced)}
				>
					{m.conn_agent_advanced()}
					<ChevronDown
						class={cn('size-4 transition-transform', advanced && 'rotate-180')}
						aria-hidden="true"
					/>
				</Button>
			</div>
			{#if advanced}
				<div id="coding-agents-advanced" class="mt-2 space-y-4 rounded-lg bg-muted/55 p-3">
					{#if project}
						<label class="flex cursor-pointer items-start justify-between gap-4">
							<span>
								<span class="block font-medium">{m.conn_agent_folder_only()}</span>
								<span class="block text-[13px] text-pretty text-muted-foreground">
									{m.conn_agent_folder_only_desc({ project: project.name })}
								</span>
							</span>
							<Switch
								bind:checked={folderOnly}
								class="mt-0.5"
								aria-label={m.conn_agent_folder_only()}
							/>
						</label>
						{#if folderOnly && projectChoices.length > 1}
							<Select.Root
								type="single"
								value={project.id}
								onValueChange={(id) => (chosenProjectId = id)}
							>
								<Select.Trigger class="w-full" aria-label={m.conn_agent_folder_project()}>
									<span class="flex items-center gap-2 font-medium">
										<FrameworkIcon framework={project.framework} class="size-5" />
										{project.name}
									</span>
								</Select.Trigger>
								<Select.Content align="start">
									{#each projectChoices as choice (choice.id)}
										<Select.Item value={choice.id} label={choice.name}>
											<FrameworkIcon framework={choice.framework} class="size-5" />
											{choice.name}
										</Select.Item>
									{/each}
								</Select.Content>
							</Select.Root>
						{/if}
					{/if}
					<label class="flex cursor-pointer items-start justify-between gap-4">
						<span>
							<span class="block font-medium">{m.conn_agent_as_prompt()}</span>
							<span class="block text-[13px] text-pretty text-muted-foreground">
								{m.conn_agent_as_prompt_desc()}
							</span>
						</span>
						<Switch bind:checked={asPrompt} class="mt-0.5" aria-label={m.conn_agent_as_prompt()} />
					</label>
					<a
						href="https://docs.tracewayapp.com/learn/ai-agents"
						target="_blank"
						rel="noopener noreferrer"
						class="inline-flex items-center gap-0.5 text-[13px] text-muted-foreground underline-offset-4 hover:text-foreground hover:underline"
					>
						{m.conn_agent_more_link()}
						<ArrowUpRight class="size-3.5" aria-hidden="true" />
					</a>
				</div>
			{/if}
		</div>
	{/if}
</div>
