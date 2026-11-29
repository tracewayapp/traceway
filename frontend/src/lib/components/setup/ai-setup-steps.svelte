<script lang="ts">
	import bash from 'svelte-highlight/languages/bash';
	import {
		SKILL_INSTALL_COMMAND,
		getSetupPromptParts,
		uploadTokenLabel
	} from '$lib/utils/ai-setup';
	import { projectsState } from '$lib/state/projects.svelte';
	import { skillAgentState } from '$lib/state/skill-agent.svelte';
	import CopyableCodeBlock from './copyable-code-block.svelte';
	import CopyablePrompt from './copyable-prompt.svelte';
	import SkillAgentSelect from './skill-agent-select.svelte';

	let { backendUrl, token }: { backendUrl: string; token: string } = $props();

	const sourceMapToken = $derived(projectsState.currentProject?.sourceMapToken ?? null);
	const framework = $derived(projectsState.currentProject?.framework ?? null);
	const promptParts = $derived(
		getSetupPromptParts(backendUrl, token, sourceMapToken, framework, skillAgentState.agent)
	);
</script>

<div class="rounded-md border bg-card">
	<div class="border-b px-4 py-3">
		<div class="flex items-center gap-3">
			<div
				class="flex h-6 w-6 items-center justify-center rounded-full bg-primary text-sm font-medium text-primary-foreground"
			>
				1
			</div>
			<h3 class="font-semibold">Install the Traceway Skill</h3>
		</div>
		<p class="mt-1 ml-9 text-sm text-muted-foreground">
			Add the Traceway setup skill to your coding agent. Works with Claude Code, Cursor, and any
			agent that supports agent skills.
		</p>
	</div>
	<div class="p-4">
		<CopyableCodeBlock code={SKILL_INSTALL_COMMAND} language={bash} />
	</div>
</div>

<div class="rounded-md border bg-card">
	<div class="border-b px-4 py-3">
		<div class="flex items-center gap-3">
			<div
				class="flex h-6 w-6 items-center justify-center rounded-full bg-primary text-sm font-medium text-primary-foreground"
			>
				2
			</div>
			<h3 class="font-semibold">Run the Setup Prompt</h3>
			<SkillAgentSelect class="ml-auto" />
		</div>
		<p class="mt-1 ml-9 text-sm text-muted-foreground">
			Paste this prompt into your agent. Your instance URL and project token are already filled in{sourceMapToken
				? `, along with your ${uploadTokenLabel(framework)}`
				: ''}.
		</p>
	</div>
	<div class="p-4">
		<CopyablePrompt parts={promptParts} />
	</div>
</div>
