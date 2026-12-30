<script lang="ts">
	import { onMount } from 'svelte';
	import { goto } from '$app/navigation';
	import { resolve } from '$app/paths';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import { ArrowLeft, Check, LogOut, Plus, RotateCw } from '@lucide/svelte';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import * as Select from '$lib/components/ui/select';
	import { Button } from '$lib/components/ui/button';
	import { Input } from '$lib/components/ui/input';
	import { Label } from '$lib/components/ui/label';
	import { toast } from 'svelte-sonner';
	import { authState, type UserOrganizationResponse } from '$lib/state/auth.svelte';
	import { projectsState, type Project } from '$lib/state/projects.svelte';
	import { api } from '$lib/api';
	import { getErrorMessage } from '$lib/utils/errors';
	import * as m from '$lib/paraglide/messages';
	import SetupProjectsStep from '$lib/components/setup/setup-projects-step.svelte';
	import PendingInvitations from '$lib/components/invitations/pending-invitations.svelte';
	import {
		loadPendingInvitations,
		type JoinedOrganization,
		type PendingInvitation
	} from '$lib/components/invitations/pending-invitations';
	import { defaultAuthenticatedPath, gotoHref } from '$lib/utils/navigation';

	import { setupOrganization } from './entry';

	let { data } = $props();

	const writableOrgs = $derived(authState.organizations.filter((o) => o.role !== 'readonly'));

	const requestedOrgId = $derived(data.organizationId ?? null);
	let pickedOrgId = $state<number | null>(null);
	$effect.pre(() => {
		// A picker choice belongs to the current setup link.
		void requestedOrgId;
		pickedOrgId = null;
	});
	const selectedOrgId = $derived(
		setupOrganization(
			writableOrgs,
			requestedOrgId,
			projectsState.currentProject?.organizationId,
			pickedOrgId
		)
	);

	const selectedOrgName = $derived(writableOrgs.find((o) => o.id === selectedOrgId)?.name ?? '');

	// The cached organization list can be stale after a mid-session removal.
	let created = false;
	let invitations = $state<PendingInvitation[]>([]);
	let canCreateOrganization = $state(true);
	let invitationsStatus = $state<'loading' | 'ready' | 'failed'>('loading');
	let invitationsError = $state('');

	// The choice waits for the lookup, so an invited user sees the invitation
	// before the button that would start a second organization.
	async function loadInvitations() {
		invitationsStatus = 'loading';
		invitationsError = '';
		try {
			const mine = await loadPendingInvitations();
			invitations = mine.invitations;
			canCreateOrganization = mine.canCreateOrganization;
			invitationsStatus = 'ready';
		} catch (e) {
			invitationsError = getErrorMessage(e, m.auth_invitations_load_failed());
			invitationsStatus = 'failed';
		}
	}

	onMount(async () => {
		loadInvitations();
		if (data.accountRecovered) return;
		try {
			const bundle = (await api.get('/me/login-bundle')) as {
				organizations?: UserOrganizationResponse[];
				projects?: Project[];
			};
			if (created) return;
			authState.setOrganizations(bundle.organizations || []);
			projectsState.setProjects(bundle.projects || []);
		} catch {
			// keep the cached list
		}
	});

	const hasNoOrganizations = $derived(authState.organizations.length === 0);

	let step = $state<'choice' | 'organization'>('choice');
	let newOrgName = $state('');
	let timezone = $state(Intl.DateTimeFormat().resolvedOptions().timeZone);
	let creating = $state(false);
	let createError = $state('');

	const timezones = Intl.supportedValuesOf('timeZone');

	async function createOrganization(event: SubmitEvent) {
		event.preventDefault();
		creating = true;
		createError = '';
		try {
			const organization = (await api.post('/organizations', {
				name: newOrgName,
				timezone
			})) as UserOrganizationResponse;
			created = true;
			authState.setOrganizations([...authState.organizations, organization]);
			newOrgName = '';
			toast.success(m.setup_org_created_toast(), { position: 'top-center' });
		} catch (e) {
			createError = getErrorMessage(e, m.setup_org_create_error());
		} finally {
			creating = false;
		}
	}

	function handleJoined(joined: JoinedOrganization) {
		created = true;
		authState.setOrganizations(joined.organizations);
		projectsState.setProjects(joined.projects);
		toast.success('Successfully joined the Organization', { position: 'top-center' });
		gotoHref(defaultAuthenticatedPath(joined.organizations, joined.projects));
	}

	function handleLogout() {
		authState.logout('explicit');
		projectsState.clear();
	}
</script>

<div class="mx-auto w-full max-w-2xl space-y-6">
	{#if hasNoOrganizations}
		{#if step === 'choice' && invitationsStatus === 'loading'}
			<div class="flex justify-center py-12">
				<LoadingCircle size="lg" />
			</div>
		{:else if step === 'choice' && invitations.length > 0}
			<div>
				<h1 class="text-2xl font-bold">{m.setup_invited_title()}</h1>
				<p class="mt-1 text-sm text-muted-foreground">
					{m.setup_invited_desc()}
				</p>
			</div>

			<PendingInvitations {invitations} onjoined={handleJoined} />

			<div class="flex flex-wrap gap-2">
				{#if canCreateOrganization}
					<Button variant="outline" onclick={() => (step = 'organization')}>
						<Plus class="mr-2 size-4" />
						{m.setup_new_org()}
					</Button>
				{/if}
				<Button variant="outline" onclick={handleLogout}>
					<LogOut class="mr-2 size-4" />
					{m.shell_logout()}
				</Button>
			</div>
		{:else if step === 'choice'}
			<div>
				<h1 class="text-2xl font-bold">{m.setup_no_org_title()}</h1>
				<p class="mt-1 text-sm text-muted-foreground">
					{#if canCreateOrganization}
						{m.setup_no_org_desc()}
					{:else}
						{m.setup_no_org_no_create_desc()}
					{/if}
				</p>
			</div>

			{#if invitationsStatus === 'failed'}
				<div class="space-y-2">
					<ErrorAlert error={invitationsError} />
					<Button variant="outline" size="sm" onclick={loadInvitations}>
						<RotateCw class="mr-2 size-4" />
						{m.setup_check_invitations_again()}
					</Button>
				</div>
			{/if}

			<div class="flex flex-wrap gap-2">
				{#if canCreateOrganization}
					<Button variant="success" onclick={() => (step = 'organization')}>
						<Plus class="mr-2 size-4" />
						{m.setup_new_org()}
					</Button>
				{/if}
				<Button variant="outline" onclick={handleLogout}>
					<LogOut class="mr-2 size-4" />
					{m.setup_log_out()}
				</Button>
			</div>
		{:else}
			<div>
				<h1 class="text-2xl font-bold">{m.setup_create_org_title()}</h1>
				<p class="mt-1 text-sm text-muted-foreground">
					{m.setup_create_org_desc()}
				</p>
			</div>

			<form class="space-y-4" onsubmit={createOrganization}>
				<div class="flex max-w-sm flex-col space-y-1.5">
					<Label for="organization-name">{m.setup_org_name_label()}</Label>
					<Input
						id="organization-name"
						bind:value={newOrgName}
						placeholder={m.setup_org_name_placeholder()}
						autocomplete="organization"
					/>
				</div>

				<div class="flex max-w-sm flex-col space-y-1.5">
					<Label for="timezone">{m.setup_timezone_label()}</Label>
					<Select.Root type="single" bind:value={timezone}>
						<Select.Trigger id="timezone" class="w-full">
							<span>{timezone}</span>
						</Select.Trigger>
						<Select.Content class="max-h-60">
							{#each timezones as tz (tz)}
								<Select.Item value={tz}>
									{#snippet children({ selected })}
										<span>{tz}</span>
										{#if selected}
											<Check class="absolute end-2 size-4" />
										{/if}
									{/snippet}
								</Select.Item>
							{/each}
						</Select.Content>
					</Select.Root>
				</div>

				<ErrorAlert error={createError} />

				<div class="flex flex-wrap gap-2">
					<Button type="submit" variant="success" disabled={creating}>
						<Plus class="mr-2 size-4" />
						{m.setup_new_org()}
					</Button>
					<Button
						type="button"
						variant="ghost"
						disabled={creating}
						onclick={() => (step = 'choice')}
					>
						{m.setup_back()}
					</Button>
				</div>
			</form>
		{/if}
	{:else}
		<div class="flex items-start justify-between gap-4">
			<div class="min-w-0">
				<h1 class="text-2xl font-bold">
					{data.existingAccount ? m.setup_add_projects_title() : m.setup_setup_projects_title()}
				</h1>
				<p class="mt-1 text-sm text-muted-foreground">
					{m.setup_projects_desc()}
				</p>
			</div>
			{#if data.existingAccount}
				<Button variant="outline" size="sm" class="shrink-0" onclick={() => goto(resolve('/'))}>
					<ArrowLeft class="mr-2 size-4" />
					{m.setup_back_to_dashboard()}
				</Button>
			{/if}
		</div>

		{#if writableOrgs.length === 0}
			<p class="text-sm text-muted-foreground">
				{m.setup_role_required()}
			</p>
		{:else}
			{#if writableOrgs.length > 1 || selectedOrgId === null}
				<div class="flex max-w-xs flex-col space-y-1.5">
					<Label>{m.setup_org_label()}</Label>
					<Select.Root
						type="single"
						value={selectedOrgId !== null ? String(selectedOrgId) : undefined}
						onValueChange={(val) => {
							if (val) pickedOrgId = Number(val);
						}}
					>
						<Select.Trigger class="w-full">
							{selectedOrgName || m.setup_select_org()}
						</Select.Trigger>
						<Select.Content>
							{#each writableOrgs as org (org.id)}
								<Select.Item value={String(org.id)}>{org.name}</Select.Item>
							{/each}
						</Select.Content>
					</Select.Root>
				</div>
			{/if}

			{#if selectedOrgId !== null}
				{#key selectedOrgId}
					<SetupProjectsStep
						organizationId={selectedOrgId}
						initialMode={data.existingAccount ? 'ai' : undefined}
					/>
				{/key}
			{/if}
		{/if}
	{/if}
</div>
