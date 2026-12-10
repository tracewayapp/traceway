<script lang="ts">
	import * as m from '$lib/paraglide/messages';
	import { getErrorMessage, getErrorStatus } from '$lib/utils/errors';
	import * as Command from '$lib/components/ui/command';
	import { api } from '$lib/api';
	import { addStickyParamsToHref, gotoHref } from '$lib/utils/navigation';
	import { page } from '$app/state';
	import { projectsState } from '$lib/state/projects.svelte';
	import { authState } from '$lib/state/auth.svelte';
	import { toast } from 'svelte-sonner';
	import {
		Plus,
		Upload,
		FolderInput,
		LayoutDashboard,
		Store,
		ChartLine,
		Check,
		Building2
	} from '@lucide/svelte';

	type LibraryDashboard = {
		id: number;
		name: string;
		description: string;
		templateKey: string | null;
		widgetCount: number;
		appliedProjectIds: string[];
	};

	type LibraryOrganization = {
		id: number;
		name: string;
		role: string;
		dashboards: LibraryDashboard[];
	};

	type Template = {
		key: string;
		name: string;
		description: string;
		category: string;
		widgetCount: number;
	};

	type OrgMetric = {
		name: string;
		unit?: string;
		projectIds: string[];
	};

	let {
		open = $bindable(false),
		onCreateNew,
		onImportJson,
		onImportGrafana,
		onApplied,
		onAddMetric
	} = $props<{
		open: boolean;
		onCreateNew?: () => void;
		onImportJson?: () => void;
		onImportGrafana?: () => void;
		onApplied?: (dashboardId: number) => void;
		onAddMetric?: (metricName: string) => void;
	}>();

	let organizations = $state<LibraryOrganization[]>([]);
	let templates = $state<Template[]>([]);
	let metrics = $state<OrgMetric[]>([]);
	let metricsTruncated = $state(false);
	let loaded = $state(false);
	let busy = $state(false);

	const currentProjectId = $derived(projectsState.currentProjectId);
	const currentOrgId = $derived(projectsState.currentProject?.organizationId ?? null);
	const multiOrg = $derived(authState.organizations.length > 1);

	$effect(() => {
		if (open && !loaded) {
			loadData();
		}
		if (!open) {
			loaded = false;
		}
	});

	async function loadData() {
		loaded = true;
		const projectId = currentProjectId ?? undefined;
		const [library, templateList, orgMetrics] = await Promise.all([
			api.get('/dashboards/library', { projectId }).catch(() => ({ organizations: [] })),
			api.get('/dashboard-templates', { projectId }).catch(() => ({ templates: [] })),
			currentOrgId
				? api
						.get(`/metrics/discover/org?organizationId=${currentOrgId}`, { projectId })
						.catch(() => ({ metrics: [], truncated: false }))
				: Promise.resolve({ metrics: [], truncated: false })
		]);
		organizations = library.organizations ?? [];
		templates = templateList.templates ?? [];
		metrics = orgMetrics.metrics ?? [];
		metricsTruncated = !!orgMetrics.truncated;
	}

	function close() {
		open = false;
	}

	function gotoDashboards(params: string) {
		const target = addStickyParamsToHref(`/dashboards${params}`, 'preset', 'from', 'to');
		const current = page.url.pathname + page.url.search;
		if (current === target) return;
		gotoHref(target);
	}

	function runAction(action: 'create' | 'import' | 'grafana') {
		close();
		if (action === 'create' && onCreateNew) return onCreateNew();
		if (action === 'import' && onImportJson) return onImportJson();
		if (action === 'grafana' && onImportGrafana) return onImportGrafana();
		gotoDashboards(`?action=${action}`);
	}

	function finishWithDashboard(dashboardId: number) {
		close();
		if (onApplied) {
			onApplied(dashboardId);
		} else {
			gotoDashboards(`?dashboard=${dashboardId}`);
		}
	}

	async function selectDashboard(org: LibraryOrganization, dashboard: LibraryDashboard) {
		if (!currentProjectId) {
			toast.error(m.dashboards_cmd_select_project_first());
			return;
		}
		if (dashboard.appliedProjectIds.includes(currentProjectId)) {
			finishWithDashboard(dashboard.id);
			return;
		}
		busy = true;
		try {
			if (currentOrgId !== null && org.id !== currentOrgId) {
				const copy = await api.post(
					`/dashboards/${dashboard.id}/copy`,
					{ organizationId: currentOrgId, applyToProjectIds: [currentProjectId] },
					{ projectId: currentProjectId }
				);
				toast.success(m.dashboards_cmd_toast_copied());
				finishWithDashboard(copy.id);
			} else {
				const current = await api.get(`/dashboards/${dashboard.id}`, {
					projectId: currentProjectId
				});
				const appliedNow: string[] = current.appliedProjectIds ?? dashboard.appliedProjectIds;
				if (!appliedNow.includes(currentProjectId)) {
					await api.put(
						`/dashboards/${dashboard.id}/apply`,
						{ projectIds: [...appliedNow, currentProjectId] },
						{ projectId: currentProjectId }
					);
				}
				toast.success(m.dashboards_cmd_toast_applied());
				finishWithDashboard(dashboard.id);
			}
		} catch (e) {
			if (getErrorStatus(e) !== 403) {
				toast.error(getErrorMessage(e) || m.dashboards_error_add());
			}
		} finally {
			busy = false;
		}
	}

	async function installTemplate(template: Template) {
		if (!currentProjectId) {
			toast.error(m.dashboards_cmd_select_project_first());
			return;
		}
		busy = true;
		try {
			const dashboard = await api.post(
				`/dashboard-templates/${template.key}/install`,
				{},
				{ projectId: currentProjectId }
			);
			toast.success(m.dashboards_cmd_toast_installed());
			finishWithDashboard(dashboard.id);
		} catch (e) {
			if (getErrorStatus(e) !== 403) {
				toast.error(getErrorMessage(e) || m.dashboards_cmd_error_install_template());
			}
		} finally {
			busy = false;
		}
	}

	function selectMetric(metric: OrgMetric) {
		close();
		if (onAddMetric) {
			onAddMetric(metric.name);
		} else {
			gotoDashboards(`?addMetric=${encodeURIComponent(metric.name)}`);
		}
	}
</script>

<Command.Dialog
	bind:open
	title={m.dashboards_cmd_title()}
	description={m.dashboards_cmd_description()}
>
	<Command.Input placeholder={m.dashboards_cmd_placeholder()} />
	<Command.List>
		<Command.Empty>{m.dashboards_cmd_empty()}</Command.Empty>
		<Command.Group heading={m.dashboards_cmd_group_actions()}>
			<Command.Item
				value="action-new-dashboard"
				keywords={['new', 'create', 'dashboard', m.dashboards_dialog_new_title()]}
				onSelect={() => runAction('create')}
			>
				<Plus />
				<span>{m.dashboards_dialog_new_title()}</span>
			</Command.Item>
			<Command.Item
				value="action-import-json"
				keywords={['import', 'json', 'file', m.dashboards_cmd_import_json()]}
				onSelect={() => runAction('import')}
			>
				<Upload />
				<span>{m.dashboards_cmd_import_json()}</span>
			</Command.Item>
			<Command.Item
				value="action-import-grafana"
				keywords={['import', 'grafana', 'convert', m.dashboards_dialog_grafana_title()]}
				onSelect={() => runAction('grafana')}
			>
				<FolderInput />
				<span>{m.dashboards_dialog_grafana_title()}</span>
			</Command.Item>
		</Command.Group>
		{#each organizations as org (org.id)}
			{#if org.dashboards.length > 0}
				<Command.Group
					heading={multiOrg
						? m.dashboards_cmd_group_org({ name: org.name })
						: m.dashboards_cmd_group_yours()}
				>
					{#each org.dashboards as dashboard (dashboard.id)}
						{@const applied = currentProjectId
							? dashboard.appliedProjectIds.includes(currentProjectId)
							: false}
						<Command.Item
							value={`dashboard-${org.id}-${dashboard.id}`}
							keywords={[dashboard.name, dashboard.description, org.name]}
							disabled={busy}
							onSelect={() => selectDashboard(org, dashboard)}
						>
							<LayoutDashboard />
							<div class="flex min-w-0 flex-1 flex-col">
								<span class="truncate">{dashboard.name}</span>
								<span class="truncate text-xs text-muted-foreground">
									{dashboard.widgetCount === 1
										? m.dashboards_cmd_widget_count_one({ count: String(dashboard.widgetCount) })
										: m.dashboards_cmd_widget_count_many({ count: String(dashboard.widgetCount) })}
									{#if dashboard.description}&middot; {dashboard.description}{/if}
								</span>
							</div>
							{#if currentOrgId !== null && org.id !== currentOrgId}
								<span class="flex items-center gap-1 text-xs text-muted-foreground">
									<Building2 class="h-3 w-3" />
									{m.dashboards_cmd_will_copy()}
								</span>
							{:else if applied}
								<span class="flex items-center gap-1 text-xs text-muted-foreground">
									<Check class="h-3 w-3" />
									{m.dashboards_cmd_applied()}
								</span>
							{/if}
						</Command.Item>
					{/each}
				</Command.Group>
			{/if}
		{/each}
		{#if templates.length > 0}
			<Command.Group heading={m.dashboards_cmd_group_templates()}>
				{#each templates as template (template.key)}
					<Command.Item
						value={`template-${template.key}`}
						keywords={[template.name, template.description, template.category, 'template']}
						disabled={busy}
						onSelect={() => installTemplate(template)}
					>
						<Store />
						<div class="flex min-w-0 flex-1 flex-col">
							<span class="truncate">{template.name}</span>
							<span class="truncate text-xs text-muted-foreground">
								{template.category} &middot; {template.widgetCount === 1
									? m.dashboards_cmd_widget_count_one({ count: String(template.widgetCount) })
									: m.dashboards_cmd_widget_count_many({ count: String(template.widgetCount) })}
								{#if template.description}&middot; {template.description}{/if}
							</span>
						</div>
					</Command.Item>
				{/each}
			</Command.Group>
		{/if}
		{#if metrics.length > 0}
			<Command.Group heading={m.dashboards_cmd_group_metrics()}>
				{#each metrics as metric (metric.name)}
					<Command.Item
						value={`metric-${metric.name}`}
						keywords={[metric.name, 'metric', 'chart']}
						disabled={busy}
						onSelect={() => selectMetric(metric)}
					>
						<ChartLine />
						<div class="flex min-w-0 flex-1 flex-col">
							<span class="truncate">{metric.name}</span>
							<span class="truncate text-xs text-muted-foreground">
								{m.dashboards_cmd_add_as_widget()}
								{#if metric.projectIds.length > 1}
									&middot; {m.dashboards_cmd_seen_in_projects({
										count: String(metric.projectIds.length)
									})}
								{/if}
							</span>
						</div>
					</Command.Item>
				{/each}
			</Command.Group>
		{/if}
	</Command.List>
	{#if metricsTruncated && metrics.length > 0}
		<div class="border-t px-3 py-2 text-xs text-muted-foreground">
			{m.dashboards_cmd_metrics_truncated()}
		</div>
	{/if}
</Command.Dialog>
