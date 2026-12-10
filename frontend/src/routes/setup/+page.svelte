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

	const requestedOrgId = $derived(data.organizationId);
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
			invitationsError = getErrorMessage(e, 'Failed to load your invitations');
			invitationsStatus = 'failed';
		}
	}

	onMount(async () => {
		loadInvitations();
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
			toast.success('Successfully created the Organization', { position: 'top-center' });
		} catch (e) {
			createError = getErrorMessage(e, 'Failed to create the organization');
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
				<h1 class="text-2xl font-bold">You've been invited</h1>
				<p class="mt-1 text-sm text-muted-foreground">
					Join an organization that invited you, or create a new one.
				</p>
			</div>

			<PendingInvitations {invitations} onjoined={handleJoined} />

			<div class="flex flex-wrap gap-2">
				{#if canCreateOrganization}
					<Button variant="outline" onclick={() => (step = 'organization')}>
						<Plus class="mr-2 size-4" />
						New Organization
					</Button>
				{/if}
				<Button variant="outline" onclick={handleLogout}>
					<LogOut class="mr-2 size-4" />
					Log out
				</Button>
			</div>
		{:else if step === 'choice'}
			<div>
				<h1 class="text-2xl font-bold">You're not in an organization</h1>
				<p class="mt-1 text-sm text-muted-foreground">
					{#if canCreateOrganization}
						Looks like you are not part of any organizations. Would you like to register for one? If
						you were removed from one, an admin can also invite you back — logging out and returning
						once the invitation arrives keeps you in that organization rather than starting a
						second.
					{:else}
						Looks like you are not part of any organizations. Ask an admin to invite you, then open
						the link in the invitation email.
					{/if}
				</p>
			</div>

			{#if invitationsStatus === 'failed'}
				<div class="space-y-2">
					<ErrorAlert error={invitationsError} />
					<Button variant="outline" size="sm" onclick={loadInvitations}>
						<RotateCw class="mr-2 size-4" />
						Check for invitations again
					</Button>
				</div>
			{/if}

			<div class="flex flex-wrap gap-2">
				{#if canCreateOrganization}
					<Button variant="success" onclick={() => (step = 'organization')}>
						<Plus class="mr-2 size-4" />
						New Organization
					</Button>
				{/if}
				<Button variant="outline" onclick={handleLogout}>
					<LogOut class="mr-2 size-4" />
					Log out
				</Button>
			</div>
		{:else}
			<div>
				<h1 class="text-2xl font-bold">Create an Organization</h1>
				<p class="mt-1 text-sm text-muted-foreground">
					Name it and pick the timezone its on-call schedules should follow. You'll own it, and can
					invite the rest of your team afterwards.
				</p>
			</div>

			<form class="space-y-4" onsubmit={createOrganization}>
				<div class="flex max-w-sm flex-col space-y-1.5">
					<Label for="organization-name">Organization name</Label>
					<Input
						id="organization-name"
						bind:value={newOrgName}
						placeholder="Acme Inc."
						autocomplete="organization"
					/>
				</div>

				<div class="flex max-w-sm flex-col space-y-1.5">
					<Label for="timezone">Timezone</Label>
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
						New Organization
					</Button>
					<Button
						type="button"
						variant="ghost"
						disabled={creating}
						onclick={() => (step = 'choice')}
					>
						Back
					</Button>
				</div>
			</form>
		{/if}
	{:else}
		<div class="flex items-start justify-between gap-4">
			<div class="min-w-0">
				<h1 class="text-2xl font-bold">
					{data.existingAccount ? 'Add Projects' : 'Set Up Projects'}
				</h1>
				<p class="mt-1 text-sm text-muted-foreground">
					Let your coding agent propose the project setup for your approval, or create projects
					manually.
				</p>
			</div>
			{#if data.existingAccount}
				<Button variant="outline" size="sm" class="shrink-0" onclick={() => goto(resolve('/'))}>
					<ArrowLeft class="mr-2 size-4" />
					Back to Dashboard
				</Button>
			{/if}
		</div>

		{#if writableOrgs.length === 0}
			<p class="text-sm text-muted-foreground">
				You need an owner, admin, or user role in an organization to create projects.
			</p>
		{:else}
			{#if writableOrgs.length > 1 || selectedOrgId === null}
				<div class="flex max-w-xs flex-col space-y-1.5">
					<Label>Organization</Label>
					<Select.Root
						type="single"
						value={selectedOrgId !== null ? String(selectedOrgId) : undefined}
						onValueChange={(val) => {
							if (val) pickedOrgId = Number(val);
						}}
					>
						<Select.Trigger class="w-full">
							{selectedOrgName || 'Select organization'}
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
