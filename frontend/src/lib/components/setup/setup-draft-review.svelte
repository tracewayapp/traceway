<script lang="ts">
	import { Check, Bot } from '@lucide/svelte';
	import { toast } from 'svelte-sonner';
	import { api } from '$lib/api';
	import { Button } from '$lib/components/ui/button';
	import { Input } from '$lib/components/ui/input';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import { getFrameworkLabel } from '$lib/state/projects.svelte';
	import {
		uploadTokenEnvFile,
		uploadTokenEnvVar,
		urlEnvVar,
		type SetupDraft
	} from '$lib/utils/setup-plan';
	import FrameworkIcon from '$lib/components/framework-icon.svelte';
	import * as m from '$lib/paraglide/messages';

	let { draft, onDecided }: { draft: SetupDraft; onDecided: () => void } = $props();

	let loading = $state(false);
	let error = $state('');
	let rejecting = $state(false);
	let rejectReason = $state('');

	async function approve() {
		loading = true;
		error = '';
		try {
			await api.post(`/setup/drafts/${draft.id}/approve`, {});
			toast.success(m.setup_projects_created_toast(), { position: 'top-center' });
			onDecided();
		} catch (e: unknown) {
			const err = e as Error & { status?: number };
			if (err.status === 409) {
				onDecided();
			} else {
				error = err.message || m.setup_approve_error();
			}
		} finally {
			loading = false;
		}
	}

	async function reject() {
		loading = true;
		error = '';
		try {
			await api.post(`/setup/drafts/${draft.id}/reject`, { reason: rejectReason.trim() });
			onDecided();
		} catch (e: unknown) {
			const err = e as Error & { status?: number };
			if (err.status === 409) {
				onDecided();
			} else {
				error = err.message || m.setup_reject_error();
			}
		} finally {
			loading = false;
		}
	}
</script>

<div class="rounded-md border-2 border-primary/40 bg-card">
	<div class="border-b px-4 py-3">
		<div class="flex items-center gap-3">
			<Bot class="h-5 w-5 text-primary" />
			<h3 class="font-semibold">{m.setup_proposal_title()}</h3>
		</div>
		<p class="mt-1 ml-8 text-sm text-muted-foreground">
			{m.setup_proposal_desc({ email: draft.requestedByEmail })}
		</p>
	</div>
	<div class="space-y-3 p-4">
		{#if error}
			<ErrorAlert {error} />
		{/if}

		<ul class="space-y-2">
			{#each draft.payload.projects as project (project.name)}
				{@const uploadFile = uploadTokenEnvFile(project)}
				{@const urlVar = project.envFile ? urlEnvVar(project, draft.backendUrl) : null}
				<li class="rounded-md border px-3 py-2.5">
					<div class="flex items-center gap-3">
						<FrameworkIcon framework={project.framework} class="size-5 shrink-0" />
						<div class="min-w-0 flex-1">
							<div class="truncate text-sm font-medium">{project.name}</div>
							<div class="text-xs text-muted-foreground">
								{getFrameworkLabel(project.framework as never) || project.framework}
							</div>
						</div>
					</div>
					{#if project.envFile || project.deployment || uploadFile}
						<div class="mt-2 ml-8 space-y-1 text-xs text-muted-foreground">
							{#if project.envFile}
								<div>
									{m.setup_token_written_to()}
									<code class="rounded bg-muted px-1 py-0.5">{project.envFile}</code>
									{m.setup_token_as()}
									<code class="rounded bg-muted px-1 py-0.5">{project.envVar}</code>
									{#if urlVar}
										{m.setup_server_url_as()}
										<code class="rounded bg-muted px-1 py-0.5">{urlVar}</code>
									{/if}
								</div>
							{/if}
							{#if uploadFile}
								<div>
									{m.setup_upload_token_written_to()}
									<code class="rounded bg-muted px-1 py-0.5">{uploadFile}</code>
									{m.setup_token_as()}
									<code class="rounded bg-muted px-1 py-0.5">{uploadTokenEnvVar(project)}</code>
								</div>
							{/if}
							{#if project.deployment}
								<div>
									{m.setup_deployment_line({ platform: project.deployment.platform })}
								</div>
							{/if}
						</div>
					{/if}
				</li>
			{/each}
		</ul>

		{#if rejecting}
			<div class="space-y-2">
				<Input
					type="text"
					placeholder={m.setup_reject_reason_placeholder()}
					bind:value={rejectReason}
					disabled={loading}
				/>
				<div class="flex justify-end gap-2">
					<Button variant="outline" onclick={() => (rejecting = false)} disabled={loading}>
						{m.setup_back()}
					</Button>
					<Button variant="destructive" onclick={reject} disabled={loading}>
						{m.setup_reject_proposal()}
					</Button>
				</div>
			</div>
		{:else}
			<div class="flex justify-end gap-2">
				<Button variant="outline" onclick={() => (rejecting = true)} disabled={loading}>
					{m.setup_reject()}
				</Button>
				<Button onclick={approve} disabled={loading}>
					{#if loading}
						{m.setup_approving()}
					{:else}
						<Check class="mr-2 h-4 w-4" />
						{m.setup_approve_setup()}
					{/if}
				</Button>
			</div>
		{/if}
	</div>
</div>
