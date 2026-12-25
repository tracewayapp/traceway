<script lang="ts">
	import * as m from '$lib/paraglide/messages';
	import { onMount } from 'svelte';
	import { page } from '$app/state';
	import { authState } from '$lib/state/auth.svelte';
	import { projectsState } from '$lib/state/projects.svelte';
	import { oncallState } from '$lib/state/oncall.svelte';
	import { addStickyParamsToHref, gotoHref } from '$lib/utils/navigation';
	import { clearUrlParams } from '$lib/utils/url-params';
	import InfoCallout from '$lib/components/traceway/info-callout.svelte';
	import { Button } from '$lib/components/ui/button';
	import { Plus } from '@lucide/svelte';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import OrgSwitcher from '$lib/components/traceway/org-switcher.svelte';
	import EmptyState from '$lib/components/traceway/empty-state.svelte';
	import OverviewTab from '../overview-tab.svelte';
	import TeamsTab from '../teams-tab.svelte';
	import SchedulesTab from '../schedules-tab.svelte';
	import PagesTab from '../pages-tab.svelte';
	import PoliciesTab from '../policies-tab.svelte';

	const TITLES = $derived<Record<string, string>>({
		pages: m.oncall_title_pages(),
		overview: m.oncall_title_overview(),
		teams: m.oncall_title_teams(),
		schedules: m.oncall_title_schedules(),
		policies: m.oncall_title_policies()
	});

	const TAB_DESCRIPTIONS = $derived<Record<string, string>>({
		pages: m.oncall_desc_pages(),
		overview: m.oncall_desc_overview(),
		teams: m.oncall_desc_teams(),
		schedules: m.oncall_desc_schedules(),
		policies: m.oncall_desc_policies()
	});

	const NEW_BUTTON_LABELS = $derived<Record<string, string>>({
		teams: m.oncall_new_team(),
		schedules: m.oncall_new_schedule(),
		policies: m.oncall_new_policy()
	});

	const orgs = $derived(authState.organizations);

	let selectedOrgId = $state<number | null>(null);

	const initialPageParam = page.url.searchParams.get('page');
	const deepLinkPageId =
		initialPageParam && !Number.isNaN(Number(initialPageParam)) ? Number(initialPageParam) : null;

	// Ack links carry the page's project id: pages resolve against the selected
	// project, so switch before the pages tab issues its first request.
	const initialProjectParam = page.url.searchParams.get('projectId');
	if (initialProjectParam && initialProjectParam !== projectsState.currentProjectId) {
		projectsState.selectProject(initialProjectParam);
	}

	const pageProjectId = projectsState.currentProjectId;
	const pageProject = $derived(projectsState.findProject(pageProjectId));

	const currentOrganizationId = $derived.by(() => {
		if (selectedOrgId !== null && orgs.some((o) => o.id === selectedOrgId)) {
			return selectedOrgId;
		}
		const projectOrgId = pageProject?.organizationId;
		if (projectOrgId && orgs.some((o) => o.id === projectOrgId)) {
			return projectOrgId;
		}
		return orgs[0]?.id ?? null;
	});

	const currentOrganizationName = $derived(
		orgs.find((o) => o.id === currentOrganizationId)?.name ?? ''
	);

	const canManage = $derived(
		currentOrganizationId !== null && oncallState.canManage(currentOrganizationId)
	);

	const activeTab = $derived(page.params.section ?? 'pages');

	const newButtonLabel = $derived(canManage ? NEW_BUTTON_LABELS[activeTab] : undefined);

	let teamsTab = $state<TeamsTab>();
	let schedulesTab = $state<SchedulesTab>();
	let policiesTab = $state<PoliciesTab>();

	function openNewForTab() {
		if (activeTab === 'teams') teamsTab?.openNew();
		else if (activeTab === 'schedules') schedulesTab?.openNew();
		else if (activeTab === 'policies') policiesTab?.openNew();
	}

	$effect(() => {
		if (currentOrganizationId !== null) {
			oncallState.loadTeams(currentOrganizationId);
			oncallState.loadSchedules(currentOrganizationId);
		}
	});

	onMount(() => {
		if (deepLinkPageId !== null) {
			clearUrlParams('page', 'projectId');
		}
	});
</script>

<div class="space-y-4">
	<PageHeader title={TITLES[activeTab]}>
		{#snippet actions()}
			{#if orgs.length > 1}
				<OrgSwitcher
					organizations={orgs.map((o) => ({ id: o.id, name: o.name }))}
					{currentOrganizationId}
					{currentOrganizationName}
					onChange={(id) => (selectedOrgId = id)}
				/>
			{/if}
			{#if newButtonLabel}
				<Button size="sm" variant="success" onclick={openNewForTab}>
					<Plus class="mr-2 h-4 w-4" />
					{newButtonLabel}
				</Button>
			{/if}
		{/snippet}
	</PageHeader>

	{#if TAB_DESCRIPTIONS[activeTab]}
		<InfoCallout>{TAB_DESCRIPTIONS[activeTab]}</InfoCallout>
	{/if}

	{#if currentOrganizationId === null}
		<EmptyState message={m.oncall_no_organization()} />
	{:else if activeTab === 'pages'}
		<PagesTab {deepLinkPageId} />
	{:else if activeTab === 'overview'}
		<OverviewTab
			organizationId={currentOrganizationId}
			onGoToTeams={() => gotoHref(addStickyParamsToHref('/on-call/teams'))}
		/>
	{:else if activeTab === 'teams'}
		<TeamsTab bind:this={teamsTab} organizationId={currentOrganizationId} {canManage} />
	{:else if activeTab === 'schedules'}
		<SchedulesTab bind:this={schedulesTab} organizationId={currentOrganizationId} {canManage} />
	{:else if activeTab === 'policies'}
		<PoliciesTab bind:this={policiesTab} organizationId={currentOrganizationId} {canManage} />
	{/if}
</div>
