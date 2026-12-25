<script lang="ts">
	import { Check, Plus } from '@lucide/svelte';
	import { toast } from 'svelte-sonner';
	import { api } from '$lib/api';
	import { authState } from '$lib/state/auth.svelte';
	import { organizationContext } from '$lib/state/organization-context.svelte';
	import { isProjectReadonly } from '$lib/state/projects.svelte';
	import * as AlertDialog from '$lib/components/ui/alert-dialog';
	import { Button } from '$lib/components/ui/button';
	import { Checkbox } from '$lib/components/ui/checkbox';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import { Input } from '$lib/components/ui/input';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import EmptyState from '$lib/components/traceway/empty-state.svelte';
	import ErrorRetryBox from '$lib/components/traceway/error-retry-box.svelte';
	import { FilterBar, type FilterField } from '$lib/components/traceway/filter-bar';
	import FormField from '$lib/components/traceway/form-field.svelte';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import FrameworkIcon from '$lib/components/framework-icon.svelte';
	import ProjectName from '$lib/components/organization/project-name.svelte';
	import { getErrorMessage } from '$lib/utils/errors';
	import { formatRelativeTimeAgo } from '$lib/utils/formatters';
	import { resolveHref } from '$lib/utils/links';
	import { gotoHref } from '$lib/utils/navigation';
	import { onOrganizationPage } from '$lib/utils/organization-page.svelte';
	import * as m from '$lib/paraglide/messages';

	type LibraryDashboard = {
		id: number;
		name: string;
		description: string;
		widgetCount: number;
		appliedProjectIds: string[];
		updatedAt: string;
	};

	let dashboards = $state.raw<LibraryDashboard[]>([]);
	let loading = $state(true);
	let error = $state('');
	let search = $state('');
	let projectId = $state('');
	let generation = 0;

	async function load() {
		const organizationId = organizationContext.organizationId;
		if (organizationId === null) return;
		const request = ++generation;
		loading = true;
		error = '';
		try {
			const response: { organizations: { id: number; dashboards: LibraryDashboard[] }[] } =
				await api.get('/dashboards/library');
			if (request !== generation) return;
			dashboards =
				response.organizations.find((org) => org.id === organizationId)?.dashboards ?? [];
		} catch (e) {
			if (request !== generation) return;
			error = getErrorMessage(e) || m.org_dashboards_error_load();
		} finally {
			if (request === generation) loading = false;
		}
	}

	onOrganizationPage(
		() => {
			dashboards = [];
			load();
		},
		() => {}
	);

	const shown = $derived(
		dashboards
			.filter(
				(dashboard) =>
					dashboard.name.toLowerCase().includes(search.trim().toLowerCase()) &&
					(!projectId || dashboard.appliedProjectIds.includes(projectId))
			)
			.sort(
				(a, b) =>
					b.appliedProjectIds.length - a.appliedProjectIds.length || a.name.localeCompare(b.name)
			)
	);

	const filterFields = $derived<FilterField[]>([
		{
			kind: 'select',
			key: 'project',
			label: m.org_explore_col_project(),
			options: organizationContext.projects.map(({ id, name }) => ({ value: id, label: name }))
		}
	]);

	const writable = $derived(
		organizationContext.projects.filter((project) => !isProjectReadonly(project))
	);
	const canWrite = $derived(
		organizationContext.organizationId !== null &&
			authState.canWriteOrganization(organizationContext.organizationId)
	);

	// The dialog creates a dashboard, or gives one that no project shows its first projects.
	let dialogOpen = $state(false);
	let editing = $state.raw<LibraryDashboard | null>(null);
	let name = $state('');
	let chosen = $state.raw<string[]>([]);
	let saving = $state(false);
	let saveError = $state('');

	function openDialog(dashboard: LibraryDashboard | null) {
		editing = dashboard;
		name = '';
		chosen = dashboard ? [] : writable.slice(0, 1).map((project) => project.id);
		saveError = '';
		dialogOpen = true;
	}

	async function save() {
		saving = true;
		saveError = '';
		try {
			if (editing) {
				await api.put(`/dashboards/${editing.id}/apply`, { projectIds: chosen });
				toast.success(m.dashboards_toast_updated(), { position: 'top-center' });
				dialogOpen = false;
				await load();
				return;
			}
			const created: { id: number } = await api.post('/dashboards', {
				name,
				organizationId: organizationContext.organizationId,
				applyToProjectIds: chosen
			});
			toast.success(m.dashboards_toast_created(), { position: 'top-center' });
			dialogOpen = false;
			if (chosen.length)
				await gotoHref(`/dashboards?projectId=${chosen[0]}&dashboard=${created.id}`);
			else await load();
		} catch (e) {
			saveError = getErrorMessage(e) || m.org_dashboards_error_save();
		} finally {
			saving = false;
		}
	}

	const linkTo = (dashboard: LibraryDashboard, projectId: string) => ({
		href: resolveHref(`/dashboards?projectId=${projectId}&dashboard=${dashboard.id}`)
	});
	const widgetsLabel = (count: number) =>
		count === 1
			? m.org_dashboards_widgets_one()
			: m.org_dashboards_widgets_many({ count: count.toLocaleString() });
</script>

<div class="@container space-y-4">
	<PageHeader title={m.org_dashboards_title()} description={m.org_dashboards_desc()}>
		{#snippet actions()}
			{#if canWrite}
				<Button variant="success" onclick={() => openDialog(null)}>
					<Plus />
					{m.dashboards_dialog_new_title()}
				</Button>
			{/if}
		{/snippet}
	</PageHeader>

	{#if loading && dashboards.length === 0}
		<div class="flex h-72 items-center justify-center rounded-lg border">
			<LoadingCircle size="xlg" />
		</div>
	{:else if error}
		<ErrorRetryBox message={error} onRetry={load} />
	{:else if dashboards.length === 0}
		<EmptyState
			message={m.org_dashboards_empty()}
			actionLabel={canWrite ? m.dashboards_dialog_new_title() : undefined}
			onAction={() => openDialog(null)}
		/>
	{:else}
		<FilterBar
			{search}
			searchPlaceholder={m.org_dashboards_search()}
			fields={filterFields}
			values={{ project: projectId }}
			onApply={(next) => {
				search = next.search;
				projectId = next.values.project ?? '';
			}}
			noun={m.dashboards_filter_noun()}
		/>
		{#if shown.length === 0}
			<EmptyState message={m.org_dashboards_no_match()} />
		{:else}
			<ul class="grid gap-4 @2xl:grid-cols-2 @5xl:grid-cols-3">
				{#each shown as dashboard (dashboard.id)}
					<li
						class="flex min-w-0 flex-col rounded-lg border bg-card p-4"
						data-testid="org-dashboard-card"
					>
						<h2 class="font-semibold [overflow-wrap:anywhere]">
							{#if dashboard.appliedProjectIds.length}
								<a class="hover:underline" {...linkTo(dashboard, dashboard.appliedProjectIds[0])}
									>{dashboard.name}</a
								>
							{:else}
								{dashboard.name}
							{/if}
						</h2>
						{#if dashboard.description}
							<p class="mt-1 line-clamp-2 text-sm text-muted-foreground">{dashboard.description}</p>
						{/if}
						<div class="mt-3 mb-3 flex flex-wrap items-center gap-x-4 gap-y-1.5 text-sm">
							{#each dashboard.appliedProjectIds as id (id)}
								<a class="max-w-full min-w-0 hover:underline" {...linkTo(dashboard, id)}>
									<ProjectName {id} class="max-w-full" />
								</a>
							{:else}
								<span class="text-muted-foreground">{m.org_dashboards_unused()}</span>
								{#if canWrite && writable.length}
									<Button variant="outline" size="sm" onclick={() => openDialog(dashboard)}>
										{m.org_dashboards_choose_projects()}
									</Button>
								{/if}
							{/each}
						</div>
						<p class="mt-auto text-sm text-muted-foreground">
							{m.org_dashboards_updated({
								widgets: widgetsLabel(dashboard.widgetCount),
								time: formatRelativeTimeAgo(dashboard.updatedAt)
							})}
						</p>
					</li>
				{/each}
			</ul>
		{/if}
	{/if}
</div>

<AlertDialog.Root bind:open={dialogOpen}>
	<AlertDialog.Content interactOutsideBehavior="close">
		<AlertDialog.Header>
			<AlertDialog.Title>
				{editing ? m.org_dashboards_choose_projects() : m.dashboards_dialog_new_title()}
			</AlertDialog.Title>
			{#if editing}
				<AlertDialog.Description>
					{m.org_dashboards_choose_projects_desc({ name: editing.name })}
				</AlertDialog.Description>
			{/if}
		</AlertDialog.Header>
		<ErrorAlert error={saveError} />
		{#if !editing}
			<FormField label={m.dashboards_dialog_name_label()} for="org-dashboard-name">
				<Input
					id="org-dashboard-name"
					bind:value={name}
					placeholder={m.dashboards_dialog_name_placeholder()}
					maxlength={100}
				/>
			</FormField>
		{/if}
		<fieldset>
			<legend class="mb-2 text-sm font-medium">{m.org_dashboards_col_projects()}</legend>
			<div class="max-h-64 space-y-1 overflow-y-auto">
				{#each writable as project (project.id)}
					<label
						class="flex cursor-pointer items-center gap-2 rounded-md px-2 py-1.5 hover:bg-muted"
					>
						<Checkbox
							checked={chosen.includes(project.id)}
							onCheckedChange={(checked) => {
								chosen = writable
									.map((candidate) => candidate.id)
									.filter((id) => (id === project.id ? checked === true : chosen.includes(id)));
							}}
						/>
						<FrameworkIcon framework={project.framework} class="size-4 shrink-0" />
						<span class="truncate text-sm">{project.name}</span>
					</label>
				{/each}
			</div>
		</fieldset>
		<AlertDialog.Footer>
			<Button variant="outline" onclick={() => (dialogOpen = false)} disabled={saving}>
				{m.dashboards_cancel()}
			</Button>
			{#if editing}
				<Button onclick={save} disabled={saving}>
					<Check class="mr-2 h-4 w-4" />
					{m.dashboards_update_button()}
				</Button>
			{:else}
				<Button variant="success" onclick={save} disabled={saving}>
					{#if saving}{m.dashboards_creating()}{:else}<Plus class="mr-2 h-4 w-4" />
						{m.dashboards_dialog_new_title()}{/if}
				</Button>
			{/if}
		</AlertDialog.Footer>
	</AlertDialog.Content>
</AlertDialog.Root>
