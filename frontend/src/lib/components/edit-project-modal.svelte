<script lang="ts">
	import { resolve } from '$app/paths';
	import * as Sheet from '$lib/components/ui/sheet';
	import * as AlertDialog from '$lib/components/ui/alert-dialog';
	import * as Tabs from '$lib/components/ui/tabs';
	import * as Select from '$lib/components/ui/select';
	import { Button } from '$lib/components/ui/button';
	import { Input } from '$lib/components/ui/input';
	import { Label } from '$lib/components/ui/label';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import { Checkbox } from '$lib/components/ui/checkbox';
	import { DEFAULT_HEALTHCHECK_PATHS } from '$lib/utils/healthcheck';
	import { projectsState, type Project, type Framework } from '$lib/state/projects.svelte';
	import { Check, Trash2, CircleAlert } from '@lucide/svelte';
	import CopyButton from '$lib/components/traceway/copy-button.svelte';
	import { underlineTabTriggerClass, underlineTabListClass } from '$lib/utils/tabs';
	import { cn } from '$lib/utils';
	import FrameworkCombobox from './framework-combobox.svelte';
	import { toast } from 'svelte-sonner';
	import { goto } from '$app/navigation';
	import * as m from '$lib/paraglide/messages';

	interface Props {
		open: boolean;
		onOpenChange: (open: boolean) => void;
		project: Project | null;
		initialTab?: string;
	}

	let { open, onOpenChange, project, initialTab = 'project' }: Props = $props();

	const PROFILE_LABEL_KEY_REGEX = /^[a-zA-Z0-9._:-]+$/;

	let activeTab = $state('project');
	let projectName = $state('');
	let selectedFramework = $state<Framework>('gin');
	let dropHealthyHealthchecks = $state(true);
	let healthcheckPathsText = $state('');
	let showDefaultHealthcheckPaths = $state(false);
	let profileLabelsText = $state('');
	let aiFlaggedTermsText = $state('');
	let aiFlaggedLanguages = $state<string[]>(['en']);
	let loading = $state(false);

	// Must match contentflag.AvailableLanguages() on the backend.
	const FLAGGED_LANGUAGE_OPTIONS = $derived([
		{ code: 'en', label: m.shell_lang_en() },
		{ code: 'de', label: m.shell_lang_de() },
		{ code: 'es', label: m.shell_lang_es() },
		{ code: 'fr', label: m.shell_lang_fr() },
		{ code: 'it', label: m.shell_lang_it() },
		{ code: 'pt', label: m.shell_lang_pt() },
		{ code: 'sr', label: m.shell_lang_sr() }
	]);

	const flaggedLanguagesLabel = $derived(
		aiFlaggedLanguages.length === 0
			? m.shell_edit_project_flagged_langs_none()
			: FLAGGED_LANGUAGE_OPTIONS.filter((o) => aiFlaggedLanguages.includes(o.code))
					.map((o) => o.label)
					.join(', ')
	);
	let error = $state('');
	let showDeleteConfirm = $state(false);
	let deleting = $state(false);
	let deleteConfirmName = $state('');

	$effect(() => {
		if (open && project) {
			activeTab = initialTab;
			projectName = project.name;
			selectedFramework = project.framework;
			dropHealthyHealthchecks = project.dropHealthyHealthchecks ?? true;
			healthcheckPathsText = (project.healthcheckPaths ?? []).join('\n');
			profileLabelsText = (project.profileLabelAllowlist ?? []).join('\n');
			aiFlaggedTermsText = (project.aiFlaggedTerms ?? []).join('\n');
			aiFlaggedLanguages = project.aiFlaggedLanguages ?? ['en'];
			error = '';
		}
	});

	$effect(() => {
		if (!showDeleteConfirm) {
			deleteConfirmName = '';
		}
	});

	let deleteConfirmMatches = $derived(!!project && deleteConfirmName === project.name);

	let subtitle = $derived(
		activeTab === 'healthchecks'
			? m.shell_edit_project_subtitle_healthchecks()
			: activeTab === 'profiles'
				? m.shell_edit_project_subtitle_profiles()
				: activeTab === 'ai'
					? m.shell_edit_project_subtitle_ai()
					: activeTab === 'danger'
						? m.shell_edit_project_subtitle_danger()
						: ''
	);

	let profileLabelKeys = $derived(
		profileLabelsText
			.split('\n')
			.map((p) => p.trim())
			.filter((p) => p.length > 0)
	);

	let profileLabelError = $derived.by(() => {
		const keys = profileLabelKeys;
		if (keys.length > 20) {
			return m.shell_edit_project_profile_labels_max();
		}
		for (const key of keys) {
			if (key.toLowerCase() === 'endpoint') continue;
			if (key.length > 100) {
				return m.shell_edit_project_profile_label_max_len();
			}
			if (!PROFILE_LABEL_KEY_REGEX.test(key)) {
				return m.shell_edit_project_profile_label_invalid({ key });
			}
		}
		return '';
	});

	let aiFlaggedTerms = $derived(
		aiFlaggedTermsText
			.split('\n')
			.map((t) => t.trim().toLowerCase())
			.filter((t) => t.length > 0)
	);

	let aiFlaggedTermsError = $derived.by(() => {
		if (aiFlaggedTerms.length > 200) {
			return m.shell_edit_project_flagged_terms_max();
		}
		for (const term of aiFlaggedTerms) {
			if (term.length > 100) {
				return m.shell_edit_project_flagged_term_max_len();
			}
		}
		return '';
	});

	async function handleSubmit(e: Event) {
		e.preventDefault();
		if (!projectName.trim()) {
			error = m.shell_edit_project_name_required();
			return;
		}
		if (!project) return;

		loading = true;
		error = '';

		const healthcheckPaths = healthcheckPathsText
			.split('\n')
			.map((p) => p.trim())
			.filter((p) => p.length > 0);

		const profileLabelAllowlist = profileLabelsText
			.split('\n')
			.map((p) => p.trim())
			.filter((p) => p.length > 0);

		try {
			await projectsState.updateProject(
				project.id,
				projectName.trim(),
				selectedFramework,
				dropHealthyHealthchecks,
				healthcheckPaths,
				profileLabelAllowlist,
				aiFlaggedTerms,
				aiFlaggedLanguages
			);
			toast.success(m.shell_edit_project_updated_toast(), { position: 'top-center' });
			onOpenChange(false);
		} catch (err) {
			error = err instanceof Error ? err.message : m.shell_edit_project_update_failed();
		} finally {
			loading = false;
		}
	}

	async function handleDelete() {
		if (!project || !deleteConfirmMatches) return;

		deleting = true;
		try {
			await projectsState.deleteProject(project.id, project.name);
			toast.success(m.shell_edit_project_deleted_toast());
			showDeleteConfirm = false;
			onOpenChange(false);
			goto(resolve('/'));
		} catch (err) {
			toast.error(err instanceof Error ? err.message : m.shell_edit_project_delete_failed());
		} finally {
			deleting = false;
		}
	}

	function handleClose() {
		error = '';
		showDeleteConfirm = false;
		onOpenChange(false);
	}
</script>

<Sheet.Root {open} onOpenChange={handleClose}>
	<Sheet.Content side="right" class="w-full overflow-y-auto sm:w-[680px] sm:max-w-[680px]">
		<Sheet.Header class="px-6 pb-0">
			<Sheet.Title>{m.shell_edit_project()}</Sheet.Title>
		</Sheet.Header>

		<Tabs.Root
			value={activeTab}
			onValueChange={(v) => {
				if (v) activeTab = v;
			}}
		>
			<Tabs.List class={cn(underlineTabListClass, 'flex-nowrap overflow-x-auto px-6')}>
				<Tabs.Trigger value="project" class={underlineTabTriggerClass}
					>{m.shell_edit_project_tab_project()}</Tabs.Trigger
				>
				<Tabs.Trigger value="healthchecks" class={underlineTabTriggerClass}
					>{m.shell_edit_project_tab_healthchecks()}</Tabs.Trigger
				>
				<Tabs.Trigger value="profiles" class={underlineTabTriggerClass}
					>{m.shell_edit_project_tab_profiles()}</Tabs.Trigger
				>
				<Tabs.Trigger value="ai" class={underlineTabTriggerClass}
					>{m.shell_edit_project_tab_ai()}</Tabs.Trigger
				>
				<Tabs.Trigger value="danger" class={underlineTabTriggerClass}
					>{m.shell_edit_project_tab_danger()}</Tabs.Trigger
				>
			</Tabs.List>
		</Tabs.Root>

		{#if subtitle}
			<Sheet.Description class="px-6">{subtitle}</Sheet.Description>
		{/if}

		{#if activeTab === 'danger'}
			<div class="space-y-3 px-6 pb-6">
				<p class="text-sm text-muted-foreground">
					{m.shell_edit_project_danger_desc()}
				</p>
				<Button
					type="button"
					variant="destructiveOutline"
					onclick={() => (showDeleteConfirm = true)}
				>
					<Trash2 class="mr-2 h-4 w-4" />
					{m.shell_delete_project()}
				</Button>
			</div>
		{:else}
			<form onsubmit={handleSubmit} class="space-y-5 px-6 pb-6">
				<ErrorAlert {error} />

				{#if activeTab === 'project'}
					<div class="space-y-2">
						<Label for="edit-project-name">{m.shell_project_name()}</Label>
						<Input
							id="edit-project-name"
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
						<Label for="edit-framework">{m.shell_framework()}</Label>
						<FrameworkCombobox bind:value={selectedFramework} disabled={loading} />
						<p class="text-xs text-muted-foreground">
							{m.shell_framework_hint()}
						</p>
					</div>
				{:else if activeTab === 'healthchecks'}
					<div class="flex items-start gap-2">
						<Checkbox
							checked={dropHealthyHealthchecks}
							onCheckedChange={(checked) => (dropHealthyHealthchecks = checked === true)}
							disabled={loading}
							class="mt-0.5"
							aria-label={m.shell_edit_project_drop_healthchecks()}
						/>
						<div class="space-y-1">
							<Label
								class="cursor-pointer"
								onclick={() => {
									if (!loading) dropHealthyHealthchecks = !dropHealthyHealthchecks;
								}}>{m.shell_edit_project_drop_healthchecks()}</Label
							>
							<p class="text-xs text-muted-foreground">
								{m.shell_edit_project_drop_healthchecks_desc()}
								<button
									type="button"
									class="underline hover:text-foreground"
									onclick={() => (showDefaultHealthcheckPaths = !showDefaultHealthcheckPaths)}
								>
									{showDefaultHealthcheckPaths
										? m.shell_edit_project_hide_builtin_paths()
										: m.shell_edit_project_show_builtin_paths()}
								</button>
							</p>
							{#if showDefaultHealthcheckPaths}
								<div class="flex flex-wrap gap-1 pt-1">
									{#each DEFAULT_HEALTHCHECK_PATHS as path, __index (__index)}
										<code class="rounded bg-muted px-1.5 py-0.5 text-xs">{path}</code>
									{/each}
								</div>
							{/if}
						</div>
					</div>

					{#if dropHealthyHealthchecks}
						<div class="space-y-2">
							<Label for="edit-healthcheck-paths"
								>{m.shell_edit_project_additional_healthcheck_paths()}</Label
							>
							<textarea
								id="edit-healthcheck-paths"
								bind:value={healthcheckPathsText}
								disabled={loading}
								rows="3"
								placeholder="/internal/probe&#10;/checks/*"
								class="flex w-full rounded-md border border-input bg-background px-3 py-2 text-sm shadow-xs transition-[color,box-shadow] outline-none placeholder:text-muted-foreground focus-visible:border-ring focus-visible:ring-[3px] focus-visible:ring-ring/50 disabled:cursor-not-allowed disabled:opacity-50 dark:bg-input/30"
							></textarea>
							<p class="text-xs text-muted-foreground">
								{m.shell_edit_project_additional_healthcheck_paths_hint()}
							</p>
						</div>
					{/if}
				{:else if activeTab === 'profiles'}
					<div class="space-y-2">
						<Label>{m.shell_edit_project_builtin_label()}</Label>
						<div class="flex flex-wrap gap-1">
							<code class="rounded bg-muted px-1.5 py-0.5 text-xs">endpoint</code>
						</div>
						<p class="text-xs text-muted-foreground">
							{m.shell_edit_project_builtin_label_desc_prefix()}
							<code class="rounded bg-muted px-1 py-0.5 text-[0.7rem]">endpoint</code>
							{m.shell_edit_project_builtin_label_desc_suffix()}
						</p>
					</div>

					<div class="space-y-2">
						<Label for="edit-profile-labels"
							>{m.shell_edit_project_additional_profile_labels()}</Label
						>
						<textarea
							id="edit-profile-labels"
							bind:value={profileLabelsText}
							disabled={loading}
							rows="3"
							placeholder="tenant&#10;region"
							class="flex w-full rounded-md border border-input bg-background px-3 py-2 text-sm shadow-xs transition-[color,box-shadow] outline-none placeholder:text-muted-foreground focus-visible:border-ring focus-visible:ring-[3px] focus-visible:ring-ring/50 disabled:cursor-not-allowed disabled:opacity-50 dark:bg-input/30"
						></textarea>
						{#if profileLabelError}
							<p class="flex items-center gap-1 text-xs text-destructive">
								<CircleAlert class="h-3.5 w-3.5 shrink-0" />
								{profileLabelError}
							</p>
						{/if}
						<p class="text-xs text-muted-foreground">
							{m.shell_edit_project_additional_profile_labels_hint()}
						</p>
						<p class="text-xs text-muted-foreground">
							{m.shell_edit_project_cardinality_warning_prefix()}
							<code class="rounded bg-muted px-1 py-0.5 text-[0.7rem]">user_id</code>
							{m.shell_or()}
							<code class="rounded bg-muted px-1 py-0.5 text-[0.7rem]">request_id</code
							>{m.shell_edit_project_cardinality_warning_suffix()}
						</p>
					</div>
				{:else if activeTab === 'ai'}
					<div class="space-y-2">
						<Label>{m.shell_edit_project_flagged_term_languages()}</Label>
						<Select.Root type="multiple" bind:value={aiFlaggedLanguages} disabled={loading}>
							<Select.Trigger class="w-full">
								<span class="truncate">{flaggedLanguagesLabel}</span>
							</Select.Trigger>
							<Select.Content>
								{#each FLAGGED_LANGUAGE_OPTIONS as option (option.code)}
									<Select.Item value={option.code} label={option.label}>
										{option.label}
									</Select.Item>
								{/each}
							</Select.Content>
						</Select.Root>
						<p class="text-xs text-muted-foreground">
							{m.shell_edit_project_flagged_term_languages_hint()}
						</p>
					</div>

					<div class="space-y-2">
						<Label for="edit-ai-flagged-terms">{m.shell_edit_project_custom_flagged_terms()}</Label>
						<textarea
							id="edit-ai-flagged-terms"
							bind:value={aiFlaggedTermsText}
							disabled={loading}
							rows="4"
							placeholder={m.shell_edit_project_custom_flagged_terms_placeholder()}
							class="flex w-full rounded-md border border-input bg-background px-3 py-2 text-sm shadow-xs transition-[color,box-shadow] outline-none placeholder:text-muted-foreground focus-visible:border-ring focus-visible:ring-[3px] focus-visible:ring-ring/50 disabled:cursor-not-allowed disabled:opacity-50 dark:bg-input/30"
						></textarea>
						{#if aiFlaggedTermsError}
							<p class="flex items-center gap-1 text-xs text-destructive">
								<CircleAlert class="h-3.5 w-3.5 shrink-0" />
								{aiFlaggedTermsError}
							</p>
						{/if}
						<p class="text-xs text-muted-foreground">
							{m.shell_edit_project_custom_flagged_terms_hint()}
						</p>
					</div>
				{/if}

				<div class="flex justify-end gap-2 pt-2">
					<Button type="button" variant="outline" onclick={handleClose} disabled={loading}>
						{m.shell_cancel()}
					</Button>
					<Button type="submit" disabled={loading}>
						{#if loading}
							{m.shell_updating()}
						{:else}
							<Check class="mr-2 h-4 w-4" />
							{m.shell_update_project()}
						{/if}
					</Button>
				</div>
			</form>
		{/if}
	</Sheet.Content>
</Sheet.Root>

<AlertDialog.Root bind:open={showDeleteConfirm}>
	<AlertDialog.Content interactOutsideBehavior="close">
		<AlertDialog.Header>
			<AlertDialog.Title>{m.shell_delete_project()}</AlertDialog.Title>
			<AlertDialog.Description>
				{m.shell_edit_project_delete_confirm_desc()}
			</AlertDialog.Description>
		</AlertDialog.Header>

		<div class="rounded-md border border-destructive/30 bg-destructive/10 px-3 py-2">
			<p class="text-sm">
				<span class="font-semibold text-destructive">{m.shell_warning_prefix()}</span>
				<span class="text-destructive/90">{m.shell_action_not_reversible()}</span>
			</p>
		</div>

		<div class="space-y-2">
			<Label
				for="delete-confirm-name"
				class="text-sm leading-relaxed font-normal text-muted-foreground"
			>
				{m.shell_edit_project_enter_name_prefix()}
				<span class="font-semibold text-foreground">{project?.name}</span><CopyButton
					bare
					text={() => project?.name ?? ''}
					title={m.shell_copy_project_name()}
					iconClass="h-3.5 w-3.5"
					class="ml-1 inline-flex items-center p-0.5 align-middle hover:bg-accent"
				/>
				{m.shell_edit_project_enter_name_suffix()}
			</Label>
			<Input
				id="delete-confirm-name"
				type="text"
				autocomplete="off"
				bind:value={deleteConfirmName}
				disabled={deleting}
			/>
			{#if deleteConfirmName.length > 0 && !deleteConfirmMatches}
				<p class="flex items-center gap-1 text-xs text-destructive">
					<CircleAlert class="h-3.5 w-3.5" />
					{m.shell_edit_project_name_mismatch()}
				</p>
			{/if}
		</div>

		<AlertDialog.Footer class="sm:justify-between">
			<Button variant="outline" onclick={() => (showDeleteConfirm = false)} disabled={deleting}>
				{m.shell_cancel()}
			</Button>
			<Button
				variant="destructive"
				onclick={handleDelete}
				disabled={deleting || !deleteConfirmMatches}
			>
				<Trash2 class="mr-2 h-4 w-4" />
				{deleting ? m.shell_deleting() : m.shell_delete_project()}
			</Button>
		</AlertDialog.Footer>
	</AlertDialog.Content>
</AlertDialog.Root>
