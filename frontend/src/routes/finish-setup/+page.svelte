<script lang="ts">
	import { resolve } from '$app/paths';
	import { goto } from '$app/navigation';
	import { onMount } from 'svelte';
	import { Button } from '$lib/components/ui/button';
	import { Input } from '$lib/components/ui/input';
	import { Label } from '$lib/components/ui/label';
	import {
		Card,
		CardContent,
		CardDescription,
		CardHeader,
		CardTitle
	} from '$lib/components/ui/card';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import * as Select from '$lib/components/ui/select';
	import { Check, LogOut, RotateCw } from '@lucide/svelte';
	import { authState } from '$lib/state/auth.svelte';
	import { projectsState } from '$lib/state/projects.svelte';
	import { themeState } from '$lib/state/theme.svelte';
	import {
		consumeSsoReturnTo,
		gotoHref,
		accessibleReturnPath,
		authenticatedLandingPath
	} from '$lib/utils/navigation';
	import SetupProjectsStep from '$lib/components/setup/setup-projects-step.svelte';
	import SignupExtensionSlot from '$lib/components/signup-extension-slot.svelte';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import PendingInvitations from '$lib/components/invitations/pending-invitations.svelte';
	import {
		loadPendingInvitations,
		type JoinedOrganization,
		type PendingInvitation
	} from '$lib/components/invitations/pending-invitations';
	import { getErrorMessage } from '$lib/utils/errors';

	let phase = $state<
		'loading' | 'lookup-failed' | 'invitations' | 'no-access' | 'organization' | 'projects'
	>('loading');
	let invitations = $state<PendingInvitation[]>([]);
	// Unknown until the lookup answers; the server refuses a second organization
	// on a self-hosted instance anyway.
	let canCreateOrganization = $state(true);
	let lookupError = $state('');
	let organizationName = $state('');
	let timezone = $state(Intl.DateTimeFormat().resolvedOptions().timeZone);
	let error = $state('');
	let loading = $state(false);
	let newOrgId = $state<number | null>(null);
	let returnTo = $state('/');

	const timezones = Intl.supportedValuesOf('timeZone');

	onMount(async () => {
		if (!authState.token) {
			goto(resolve('/login'));
			return;
		}
		await loadInvitations();
	});

	// Someone invited to an organization who signs in instead of following the
	// emailed link should join it, not start a second one.
	async function loadInvitations() {
		phase = 'loading';
		lookupError = '';
		try {
			const mine = await loadPendingInvitations();
			invitations = mine.invitations;
			canCreateOrganization = mine.canCreateOrganization;
			if (invitations.length > 0) {
				phase = 'invitations';
			} else {
				phase = canCreateOrganization ? 'organization' : 'no-access';
			}
		} catch (e) {
			lookupError = getErrorMessage(e, 'Failed to load your invitations');
			phase = 'lookup-failed';
		}
	}

	function handleLogout() {
		authState.logout('explicit');
		projectsState.clear();
		goto(resolve('/login'));
	}

	function handleJoined(joined: JoinedOrganization) {
		authState.setOrganizations(joined.organizations);
		projectsState.setProjects(joined.projects);
		gotoHref(authenticatedLandingPath(consumeSsoReturnTo(), joined.organizations, joined.projects));
	}

	async function handleSubmit() {
		loading = true;
		error = '';
		try {
			const response = await fetch('/api/auth/finish-setup', {
				method: 'POST',
				headers: {
					'Content-Type': 'application/json',
					Authorization: `Bearer ${authState.token}`
				},
				body: JSON.stringify({ organizationName, timezone })
			});

			if (!response.ok) {
				const data = await response.json().catch(() => ({}));
				throw new Error(data.error || 'Setup failed');
			}

			const data = await response.json();
			authState.setToken(data.token);
			authState.setOrganizations(data.organizations || []);
			projectsState.setProjects(data.projects ?? []);
			newOrgId = data.organizations?.[0]?.id ?? null;
			returnTo = accessibleReturnPath(consumeSsoReturnTo(), data.projects ?? []);

			if (newOrgId === null) {
				gotoHref(returnTo);
				return;
			}
			phase = 'projects';
		} catch (e) {
			error = e instanceof Error ? e.message : 'Setup failed';
		} finally {
			loading = false;
		}
	}
</script>

<div class="flex min-h-screen w-full items-center justify-center px-4 py-8">
	<Card class={phase === 'projects' ? 'w-full max-w-2xl' : 'w-[400px]'}>
		<CardHeader>
			<CardTitle class="text-2xl">
				<div class="flex flex-row items-center justify-center gap-2">
					{#if themeState.isDark}
						<img src="/traceway-logo-white.svg" alt="Traceway Logo" class="h-8 w-auto" />
					{:else}
						<img src="/traceway-logo.png" alt="Traceway Logo" class="h-8 w-auto" />
					{/if}
				</div>
			</CardTitle>
			<CardDescription class="text-center">
				{#if phase === 'projects'}
					Set up your projects
				{:else if phase === 'invitations'}
					You have been invited to join
				{:else if phase === 'no-access'}
					You are not a member of an organization yet
				{:else}
					Finish setting up your account
				{/if}
			</CardDescription>
		</CardHeader>
		<CardContent>
			{#if phase === 'loading'}
				<div class="flex justify-center py-6">
					<LoadingCircle size="lg" />
				</div>
			{:else if phase === 'lookup-failed'}
				<div class="space-y-4">
					<ErrorAlert error={lookupError} />
					<Button variant="outline" class="w-full" onclick={loadInvitations}>
						<RotateCw class="mr-2 size-4" />
						Try again
					</Button>
					<Button variant="ghost" class="w-full" onclick={() => (phase = 'organization')}>
						Create a new organization instead
					</Button>
				</div>
			{:else if phase === 'invitations'}
				<div class="space-y-4">
					<PendingInvitations {invitations} onjoined={handleJoined} />
					{#if canCreateOrganization}
						<Button variant="ghost" class="w-full" onclick={() => (phase = 'organization')}>
							Create a new organization instead
						</Button>
					{/if}
				</div>
			{:else if phase === 'no-access'}
				<div class="space-y-4">
					<p class="text-sm text-muted-foreground">
						This instance already has an organization. Ask one of its admins to invite you, then
						open the link in the invitation email.
					</p>
					<Button variant="outline" class="w-full" onclick={handleLogout}>
						<LogOut class="mr-2 size-4" />
						Log out
					</Button>
				</div>
			{:else if phase === 'projects' && newOrgId !== null}
				<SetupProjectsStep
					organizationId={newOrgId}
					redirectTo={returnTo === '/' ? null : returnTo}
				/>
			{:else}
				{#if error}
					<ErrorAlert {error} class="mb-4" />
				{/if}
				<form
					onsubmit={(e) => {
						e.preventDefault();
						handleSubmit();
					}}
					class="grid w-full items-center gap-4"
				>
					<div class="flex flex-col space-y-1.5">
						<Label for="organizationName">Organization Name</Label>
						<Input
							id="organizationName"
							type="text"
							bind:value={organizationName}
							placeholder="Your company or team"
							required
						/>
					</div>
					<div class="flex flex-col space-y-1.5">
						<Label for="timezone">Timezone</Label>
						<Select.Root type="single" bind:value={timezone}>
							<Select.Trigger class="w-full">
								<span>{timezone}</span>
							</Select.Trigger>
							<Select.Content class="max-h-60">
								{#each timezones as tz, __index (__index)}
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
					<SignupExtensionSlot />
					<Button type="submit" disabled={loading} class="mt-2 w-full">
						{#if loading}
							Finishing setup...
						{:else}
							Finish setup
						{/if}
					</Button>
					{#if invitations.length > 0}
						<Button
							type="button"
							variant="ghost"
							class="w-full"
							disabled={loading}
							onclick={() => (phase = 'invitations')}
						>
							Back to invitations
						</Button>
					{/if}
				</form>
			{/if}
		</CardContent>
	</Card>
</div>
