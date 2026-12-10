<script lang="ts">
	import { untrack } from 'svelte';
	import * as Sheet from '$lib/components/ui/sheet';
	import { Button } from '$lib/components/ui/button';
	import { Input } from '$lib/components/ui/input';
	import { Label } from '$lib/components/ui/label';
	import * as Select from '$lib/components/ui/select';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import {
		projectsState,
		getFrameworkLabel,
		type ProjectWithToken,
		type Framework
	} from '$lib/state/projects.svelte';
	import { authState } from '$lib/state/auth.svelte';
	import { ExternalLink, Plus } from '@lucide/svelte';
	import CopyButton from '$lib/components/traceway/copy-button.svelte';
	import { REPLAY_BLOCK_CLASS } from '$lib/utils/self-monitoring';
	import FrameworkIcon from './framework-icon.svelte';
	import FrameworkCombobox from './framework-combobox.svelte';
	import * as m from '$lib/paraglide/messages';

	interface Props {
		open: boolean;
		onOpenChange: (open: boolean) => void;
		onProjectCreated: () => void;
		initialOrganizationId?: number | null;
	}

	let { open, onOpenChange, onProjectCreated, initialOrganizationId = null }: Props = $props();

	let projectName = $state('');
	let selectedFramework = $state<Framework>('opentelemetry');
	let loading = $state(false);
	let error = $state('');
	let createdProject = $state<ProjectWithToken | null>(null);
	let selectedOrgId = $state<number | null>(null);

	const writableOrgs = $derived(authState.organizations.filter((o) => o.role !== 'readonly'));
	const selectedOrgName = $derived(writableOrgs.find((o) => o.id === selectedOrgId)?.name ?? '');

	$effect(() => {
		if (open) {
			untrack(() => {
				const currentOrgId = projectsState.currentProject?.organizationId;
				selectedOrgId = writableOrgs.some((o) => o.id === initialOrganizationId)
					? initialOrganizationId
					: writableOrgs.some((o) => o.id === currentOrgId)
						? currentOrgId!
						: (writableOrgs[0]?.id ?? null);
			});
		}
	});

	async function handleSubmit(e: Event) {
		e.preventDefault();

		loading = true;
		error = '';

		try {
			const project = await projectsState.createProject(
				projectName.trim(),
				selectedFramework,
				selectedOrgId ?? undefined
			);
			createdProject = project;
		} catch (err) {
			error = err instanceof Error ? err.message : m.shell_create_project_failed();
		} finally {
			loading = false;
		}
	}

	function handleClose() {
		projectName = '';
		selectedFramework = 'opentelemetry';
		error = '';
		createdProject = null;
		selectedOrgId = null;
		onOpenChange(false);
	}

	function handleGoToConnection() {
		if (createdProject) {
			projectsState.selectProject(createdProject.id);
		}
		handleClose();
		onProjectCreated();
	}
</script>

<Sheet.Root {open} onOpenChange={handleClose}>
	<Sheet.Content side="right" class="w-[400px] sm:w-[540px]">
		<Sheet.Header>
			<Sheet.Title>
				{#if createdProject}
					{m.shell_project_created_title()}
				{:else}
					{m.shell_new_project()}
				{/if}
			</Sheet.Title>
			<Sheet.Description>
				{#if createdProject}
					{m.shell_project_created_desc()}
				{:else}
					{m.shell_new_project_desc()}
				{/if}
			</Sheet.Description>
		</Sheet.Header>

		{#if createdProject}
			<div class="space-y-6 px-6 py-6">
				<div class="space-y-2">
					<Label>{m.shell_project_name()}</Label>
					<div class="text-lg font-medium">{createdProject.name}</div>
				</div>

				<div class="space-y-2">
					<Label>{m.shell_organization()}</Label>
					<div class="text-sm text-muted-foreground">{selectedOrgName}</div>
				</div>

				<div class="space-y-2">
					<Label>{m.shell_framework()}</Label>
					<div class="flex items-center gap-2 text-sm text-muted-foreground">
						<FrameworkIcon framework={selectedFramework} />
						<span>{getFrameworkLabel(selectedFramework)}</span>
					</div>
				</div>

				<div class="space-y-2">
					<Label>{m.shell_project_token()}</Label>
					<div class="flex gap-2">
						<Input
							type="text"
							value={createdProject.token}
							readonly
							class="font-mono text-sm {REPLAY_BLOCK_CLASS}"
						/>
						<CopyButton text={() => createdProject?.token ?? ''} size="default" />
					</div>
					<p class="text-sm text-muted-foreground">
						{m.shell_project_token_hint()}
					</p>
				</div>
			</div>

			<div class="flex justify-end gap-2 px-6 pb-6">
				<Button variant="outline" onclick={handleClose}>{m.shell_close()}</Button>
				<Button onclick={handleGoToConnection}>
					<ExternalLink class="mr-2 h-4 w-4" />
					{m.shell_go_to_connection()}
				</Button>
			</div>
		{:else}
			<form onsubmit={handleSubmit} class="space-y-5 px-6 py-6">
				<ErrorAlert {error} />

				<div class="space-y-2">
					<Label>{m.shell_organization()}</Label>
					{#if writableOrgs.length > 1}
						<Select.Root
							type="single"
							value={selectedOrgId !== null ? String(selectedOrgId) : undefined}
							onValueChange={(val) => {
								if (val) selectedOrgId = Number(val);
							}}
						>
							<Select.Trigger class="w-full" disabled={loading}>
								{selectedOrgName || m.shell_select_organization()}
							</Select.Trigger>
							<Select.Content>
								{#each writableOrgs as org (org.id)}
									<Select.Item value={String(org.id)}>{org.name}</Select.Item>
								{/each}
							</Select.Content>
						</Select.Root>
					{:else}
						<div class="text-sm font-medium">{selectedOrgName}</div>
					{/if}
				</div>

				<div class="space-y-2">
					<Label for="project-name">{m.shell_project_name()}</Label>
					<Input
						id="project-name"
						type="text"
						placeholder={m.shell_project_name_placeholder()}
						bind:value={projectName}
						disabled={loading}
					/>
					<p class="text-xs text-muted-foreground">
						{m.shell_project_name_hint()}
					</p>
				</div>

				<div class="space-y-2">
					<Label for="framework">{m.shell_framework()}</Label>
					<FrameworkCombobox bind:value={selectedFramework} disabled={loading} />
					<p class="text-xs text-muted-foreground">
						{m.shell_framework_hint()}
					</p>
				</div>

				<div class="flex justify-end gap-2 pt-2">
					<Button type="button" variant="outline" onclick={handleClose} disabled={loading}>
						{m.shell_cancel()}
					</Button>
					<Button type="submit" variant="success" disabled={loading}>
						{#if loading}
							{m.shell_creating()}
						{:else}
							<Plus class="mr-2 h-4 w-4" />
							{m.shell_new_project()}
						{/if}
					</Button>
				</div>
			</form>
		{/if}
	</Sheet.Content>
</Sheet.Root>
