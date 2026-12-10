<script lang="ts" module>
	import {
		credentialValue,
		substituteToken,
		uploadTokenEnvFile,
		uploadTokenEnvVar,
		type SetupDraft,
		type SetupDraftProject,
		type SetupPlanProject
	} from '$lib/utils/setup-plan';

	type UploadStep = { planned: SetupPlanProject; project: SetupDraftProject; envVar: string };

	// Upload tokens the plan did not ask `traceway setup` to write: the release build needs them for source maps,
	// symbols, mappings and dSYMs.
	function uploadTokenSteps(draft: SetupDraft): UploadStep[] {
		const byName = new Map((draft.projects ?? []).map((p) => [p.name, p]));
		const result: UploadStep[] = [];
		for (const planned of draft.payload.projects) {
			const project = byName.get(planned.name);
			if (!project?.sourceMapToken || uploadTokenEnvFile(planned)) continue;
			result.push({ planned, project, envVar: uploadTokenEnvVar(planned) });
		}
		return result;
	}

	/** Whether the plan leaves credentials for the user to copy from the cards below. */
	export function hasNextSteps(draft: SetupDraft): boolean {
		return draft.payload.projects.some((p) => p.deployment) || uploadTokenSteps(draft).length > 0;
	}
</script>

<script lang="ts">
	import bash from 'svelte-highlight/languages/bash';
	import { KeyRound, Rocket } from '@lucide/svelte';
	import CopyableCodeBlock from './copyable-code-block.svelte';
	import CopyableInline from './copyable-inline.svelte';
	import * as m from '$lib/paraglide/messages';

	let { draft }: { draft: SetupDraft } = $props();

	type NextStep = {
		planned: SetupPlanProject;
		project: SetupDraftProject;
		instructions: string;
		value: string;
	};

	const steps = $derived.by((): NextStep[] => {
		const byName = new Map((draft.projects ?? []).map((p) => [p.name, p]));
		const result: NextStep[] = [];
		for (const planned of draft.payload.projects) {
			if (!planned.deployment) continue;
			const project = byName.get(planned.name);
			if (!project) continue;
			const value = credentialValue(planned, project);
			result.push({
				planned,
				project,
				instructions: substituteToken(planned.deployment.instructions, value, project.backendUrl),
				value
			});
		}
		return result;
	});

	const uploadSteps = $derived(uploadTokenSteps(draft));
</script>

{#if steps.length > 0}
	<div class="rounded-md border bg-card">
		<div class="border-b px-4 py-3">
			<div class="flex items-center gap-3">
				<Rocket class="h-5 w-5 text-primary" />
				<h3 class="font-semibold">{m.setup_next_steps_deploy_title()}</h3>
			</div>
			<p class="mt-1 ml-8 text-sm text-muted-foreground">
				{m.setup_next_steps_deploy_desc()}
			</p>
		</div>
		<div class="space-y-4 p-4">
			{#each steps as step (step.project.id)}
				<div class="space-y-2">
					<div class="text-sm font-medium">
						{step.planned.name}
						<span class="text-muted-foreground">
							{m.setup_next_steps_on_platform({
								platform: step.planned.deployment?.platform ?? ''
							})}
						</span>
					</div>
					<CopyableCodeBlock code={step.instructions} language={bash} secret />
					{#if !step.planned.deployment?.instructions.includes('<token>')}
						<div class="space-y-1">
							<div class="text-xs text-muted-foreground">
								{step.planned.envVar
									? m.setup_next_steps_credential_value_for({ envVar: step.planned.envVar })
									: m.setup_next_steps_credential_value()}
							</div>
							<CopyableInline value={step.value} secret />
						</div>
					{/if}
				</div>
			{/each}
		</div>
	</div>
{/if}

{#if uploadSteps.length > 0}
	<div class="rounded-md border bg-card">
		<div class="border-b px-4 py-3">
			<div class="flex items-center gap-3">
				<KeyRound class="h-5 w-5 text-primary" />
				<h3 class="font-semibold">{m.setup_next_steps_upload_title()}</h3>
			</div>
			<p class="mt-1 ml-8 text-sm text-muted-foreground">
				{m.setup_next_steps_upload_desc()}
			</p>
		</div>
		<div class="space-y-4 p-4">
			{#each uploadSteps as step (step.project.id)}
				<div class="space-y-1">
					<div class="text-sm font-medium">
						{step.planned.name}
						<span class="text-muted-foreground">
							{m.setup_next_steps_as_envvar({ envVar: step.envVar })}
						</span>
					</div>
					<CopyableInline value={step.project.sourceMapToken ?? ''} secret />
				</div>
			{/each}
		</div>
	</div>
{/if}
