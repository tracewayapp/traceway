<script lang="ts">
	import { resolve } from '$app/paths';
	import { goto } from '$app/navigation';
	import { gotoHref } from '$lib/utils/navigation';
	import { page } from '$app/state';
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
	import { Check } from '@lucide/svelte';
	import { authState } from '$lib/state/auth.svelte';
	import { projectsState } from '$lib/state/projects.svelte';
	import { themeState } from '$lib/state/theme.svelte';
	import * as m from '$lib/paraglide/messages';

	interface InvitationInfo {
		email: string;
		organizationName: string;
		inviterName: string;
		existsAsUser: boolean;
		role: string;
	}

	let loading = $state(true);
	let submitting = $state(false);
	let error = $state('');
	let invitationInfo = $state<InvitationInfo | null>(null);
	let name = $state('');
	let password = $state('');
	let confirmPassword = $state('');
	let success = $state(false);

	const token = $derived(page.url.searchParams.get('token'));
	const invitationEndpoint = $derived(`/api/invitations/${encodeURIComponent(token ?? '')}`);

	onMount(async () => {
		if (!token) {
			error = m.auth_invite_invalid_link();
			loading = false;
			return;
		}

		try {
			const response = await fetch(invitationEndpoint);

			if (!response.ok) {
				const data = await response.json();
				throw new Error(data.error || m.auth_invite_invalid_or_expired());
			}

			invitationInfo = await response.json();
		} catch (e) {
			error = e instanceof Error ? e.message : m.auth_invite_load_failed();
		} finally {
			loading = false;
		}
	});

	async function handleNewUserSubmit() {
		if (password !== confirmPassword) {
			error = m.auth_error_passwords_mismatch();
			return;
		}

		if (password.length < 8) {
			error = m.auth_error_password_min_length();
			return;
		}

		submitting = true;
		error = '';

		try {
			const response = await fetch(`${invitationEndpoint}/accept`, {
				method: 'POST',
				headers: { 'Content-Type': 'application/json' },
				body: JSON.stringify({ name, password })
			});

			if (!response.ok) {
				const data = await response.json();
				throw new Error(data.error || m.auth_invite_accept_failed());
			}

			const data = await response.json();

			authState.setToken(data.token);
			authState.setOrganizations(data.organizations || []);
			projectsState.setProjects(data.projects);

			success = true;
			setTimeout(() => goto(resolve('/')), 1500);
		} catch (e) {
			error = e instanceof Error ? e.message : m.auth_invite_accept_failed();
		} finally {
			submitting = false;
		}
	}

	async function handleExistingUserAccept() {
		submitting = true;
		error = '';

		try {
			const response = await fetch(`${invitationEndpoint}/accept-existing`, {
				method: 'POST',
				headers: {
					'Content-Type': 'application/json',
					Authorization: `Bearer ${authState.token}`
				}
			});

			if (!response.ok) {
				const data = await response.json();
				throw new Error(data.error || m.auth_invite_accept_failed());
			}

			const data = await response.json();
			projectsState.setProjects(data.projects);
			success = true;
			setTimeout(() => goto(resolve('/')), 1500);
		} catch (e) {
			error = e instanceof Error ? e.message : m.auth_invite_accept_failed();
		} finally {
			submitting = false;
		}
	}

	function handleLoginRedirect() {
		const returnTo = encodeURIComponent(page.url.pathname + page.url.search);
		gotoHref(`/login?returnTo=${returnTo}`);
	}

	function getRoleLabel(role: string): string {
		switch (role) {
			case 'admin':
				return m.auth_role_admin();
			case 'readonly':
				return m.auth_role_readonly();
			default:
				return m.auth_role_member();
		}
	}
</script>

<div class="flex min-h-screen w-full items-center justify-center px-4 py-8">
	<Card class="w-[400px]">
		<CardHeader>
			<CardTitle class="text-2xl">
				<div class="flex flex-row items-center justify-center gap-2">
					{#if themeState.isDark}
						<img src="/traceway-logo-white.svg" alt={m.auth_logo_alt()} class="h-8 w-auto" />
					{:else}
						<img src="/traceway-logo.png" alt={m.auth_logo_alt()} class="h-8 w-auto" />
					{/if}
				</div>
			</CardTitle>
			{#if invitationInfo && !success}
				<CardDescription class="text-center">
					{m.auth_invite_heading()} <strong>{invitationInfo.organizationName}</strong>
				</CardDescription>
			{/if}
		</CardHeader>
		<CardContent>
			{#if loading}
				<div class="flex items-center justify-center py-8">
					<div class="h-8 w-8 animate-spin rounded-full border-b-2 border-primary"></div>
				</div>
			{:else if success}
				<div class="flex flex-col items-center justify-center gap-4 py-8">
					<div class="rounded-full bg-green-100 p-3">
						<Check class="h-8 w-8 text-green-600" />
					</div>
					<p class="text-center text-lg font-medium">
						{m.auth_invite_welcome({ orgName: invitationInfo?.organizationName ?? '' })}
					</p>
					<p class="text-center text-muted-foreground">{m.auth_invite_redirecting()}</p>
				</div>
			{:else if error && !invitationInfo}
				<ErrorAlert {error} />
				<div class="mt-4 text-center">
					<Button variant="outline" onclick={() => goto(resolve('/login'))}
						>{m.auth_go_to_login()}</Button
					>
				</div>
			{:else if invitationInfo}
				<div class="space-y-4">
					<div class="rounded-md bg-muted/50 p-4 text-sm">
						<p>
							{m.auth_invite_by_as({
								inviterName: invitationInfo.inviterName,
								role: getRoleLabel(invitationInfo.role)
							})}
						</p>
					</div>

					{#if error}
						<ErrorAlert {error} />
					{/if}

					{#if invitationInfo.existsAsUser}
						{#if authState.isAuthenticated}
							<p class="text-center text-muted-foreground">{m.auth_invite_click_to_join()}</p>
							<Button class="w-full" onclick={handleExistingUserAccept} disabled={submitting}>
								{#if submitting}
									{m.auth_invite_joining()}
								{:else}
									{m.auth_invite_accept_button()}
								{/if}
							</Button>
							<div>
								<p class="text-sm text-muted-foreground">
									{m.auth_invite_go_to_login_prefix()}
									<a href={resolve('/login')} class="text-primary hover:underline"
										>{m.auth_invite_click_here()}</a
									>
								</p>
							</div>
						{:else}
							<p class="text-center text-muted-foreground">
								{m.auth_invite_existing_account_desc()}
							</p>
							<Button class="w-full" onclick={handleLoginRedirect}
								>{m.auth_invite_login_to_accept()}</Button
							>
						{/if}
					{:else}
						<form
							onsubmit={(e) => {
								e.preventDefault();
								handleNewUserSubmit();
							}}
							class="space-y-4"
						>
							<div class="space-y-2">
								<Label for="email">{m.auth_email_label()}</Label>
								<Input id="email" type="email" value={invitationInfo.email} disabled />
							</div>
							<div class="space-y-2">
								<Label for="name">{m.auth_your_name_label()}</Label>
								<Input
									id="name"
									type="text"
									bind:value={name}
									placeholder={m.auth_name_placeholder()}
									required
								/>
							</div>
							<div class="space-y-2">
								<Label for="password">{m.auth_password_label()}</Label>
								<Input
									id="password"
									type="password"
									bind:value={password}
									placeholder={m.auth_password_min_short_placeholder()}
									required
								/>
							</div>
							<div class="space-y-2">
								<Label for="confirmPassword">{m.auth_confirm_password_label()}</Label>
								<Input
									id="confirmPassword"
									type="password"
									bind:value={confirmPassword}
									placeholder={m.auth_confirm_password_placeholder()}
									required
								/>
							</div>
							<Button type="submit" class="w-full" disabled={submitting}>
								{#if submitting}
									{m.auth_creating_account()}
								{:else}
									{m.auth_invite_create_and_join()}
								{/if}
							</Button>
						</form>
					{/if}
				</div>
			{/if}
		</CardContent>
	</Card>
</div>
