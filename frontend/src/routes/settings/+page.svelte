<script lang="ts">
	import { page } from '$app/state';
	import { resolve } from '$app/paths';
	import { goto } from '$app/navigation';
	import { authState } from '$lib/state/auth.svelte';
	import { projectsState } from '$lib/state/projects.svelte';
	import {
		organizationContext,
		organizationSettingsHref
	} from '$lib/state/organization-context.svelte';
	import { gotoHref } from '$lib/utils/navigation';
	import { organizationState } from '$lib/state/organization.svelte';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import OrgSwitcher from '$lib/components/traceway/org-switcher.svelte';
	import OrganizationTab from './organization-tab.svelte';
	import UsersTab from './users-tab.svelte';
	import AgentAccessTab from './agent-access-tab.svelte';
	import type { Component } from 'svelte';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import * as m from '$lib/paraglide/messages';

	let loading = $state(true);
	let error = $state<string | null>(null);
	let BillingTab = $state<Component<{ organizationId: number }> | null>(null);

	async function loadBillingModule() {
		try {
			const module = await import('$billing/billing-tab.svelte');
			BillingTab = module.default;
		} catch {
			// Billing extension not available - this is expected for open source builds
		}
	}

	$effect(() => {
		loadBillingModule();
	});

	const manageableOrgs = $derived(
		authState.organizations.filter((o) => o.role === 'owner' || o.role === 'admin')
	);

	const pageProjectId = projectsState.currentProjectId;
	const pageProject = $derived(projectsState.findProject(pageProjectId));

	const currentOrganizationId = $derived.by(() => {
		const organizationId = organizationContext.active
			? organizationContext.organizationId
			: pageProject?.organizationId;
		if (organizationId && manageableOrgs.some((o) => o.id === organizationId)) {
			return organizationId;
		}
		return manageableOrgs[0]?.id ?? null;
	});

	const currentOrganizationName = $derived(
		manageableOrgs.find((o) => o.id === currentOrganizationId)?.name ?? ''
	);

	const hasAccess = $derived(currentOrganizationId !== null);

	$effect(() => {
		if (!hasAccess) {
			goto(resolve('/'));
		}
	});

	// A bare /settings (from an email, or back from checkout) and a link that names a project open the
	// settings where the organization has them, with the rest of the address kept.
	const settingsHref = $derived.by(() => {
		if (currentOrganizationId === null || !projectsState.loaded) return null;
		const wanted = new URL(organizationSettingsHref(currentOrganizationId), page.url);
		const same = ['organizationId', 'projectId'].every(
			(name) => wanted.searchParams.get(name) === page.url.searchParams.get(name)
		);
		if (same) return null;
		for (const [name, value] of page.url.searchParams) {
			if (name !== 'organizationId' && name !== 'projectId')
				wanted.searchParams.append(name, value);
		}
		return wanted.pathname + wanted.search;
	});

	$effect(() => {
		if (settingsHref) gotoHref(settingsHref, { replaceState: true });
	});

	let loadSeq = 0;

	$effect(() => {
		if (currentOrganizationId && hasAccess) {
			const seq = ++loadSeq;
			loading = true;
			error = null;
			organizationState.loadSettings(currentOrganizationId).then(() => {
				if (seq !== loadSeq) return;
				error = organizationState.error;
				loading = false;
			});
		}
	});
</script>

<div class="space-y-4">
	<PageHeader title={m.settings_page_title()}>
		{#snippet actions()}
			{#if manageableOrgs.length > 1}
				<OrgSwitcher
					organizations={manageableOrgs.map((o) => ({ id: o.id, name: o.name }))}
					{currentOrganizationId}
					{currentOrganizationName}
					onChange={(id) => gotoHref(organizationSettingsHref(id))}
				/>
			{/if}
		{/snippet}
	</PageHeader>

	{#if loading}
		<div class="flex items-center justify-center py-12">
			<LoadingCircle size="xlg" />
		</div>
	{:else if error}
		<div class="py-12 text-center text-destructive">
			{error}
		</div>
	{:else}
		<div class="space-y-4">
			<OrganizationTab />
			<UsersTab organizationId={currentOrganizationId!} />
			<AgentAccessTab organizationId={currentOrganizationId!} />
			{#if BillingTab}
				<BillingTab organizationId={currentOrganizationId!} />
			{/if}
		</div>
	{/if}
</div>
