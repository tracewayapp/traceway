<script lang="ts">
	import { resolve } from '$app/paths';
	import { goto } from '$app/navigation';
	import { authenticatedLandingPath, gotoHref } from '$lib/utils/navigation';
	import { page } from '$app/state';
	import { Button } from '$lib/components/ui/button';
	import { Input } from '$lib/components/ui/input';
	import { Label } from '$lib/components/ui/label';
	import { Card, CardContent, CardFooter, CardHeader, CardTitle } from '$lib/components/ui/card';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import { authState } from '$lib/state/auth.svelte';
	import { projectsState } from '$lib/state/projects.svelte';
	import { themeState } from '$lib/state/theme.svelte';
	import { toast } from 'svelte-sonner';
	import OauthButtons from '$lib/components/oauth-buttons.svelte';
	import HolidayArt from '$lib/components/holiday-art.svelte';
	import LanguageSwitcher from '$lib/components/language-switcher.svelte';
	import * as m from '$lib/paraglide/messages';

	const ERROR_MESSAGES: Record<string, () => string> = {
		oauth_failed: () => m.auth_error_oauth_failed(),
		oauth_no_email: () => m.auth_error_oauth_no_email(),
		oauth_email_unverified: () => m.auth_error_oauth_email_unverified(),
		invite_required: () => m.auth_error_invite_required(),
		invalid_credentials: () => m.auth_error_invalid_email_or_password()
	};

	let email = $state('');
	let password = $state('');
	const initialError = page.url.searchParams.get('error');

	let errorKey = $state<string | null>(initialError);
	let serverError = $state('');
	const displayError = $derived(
		serverError ||
			(errorKey
				? Object.hasOwn(ERROR_MESSAGES, errorKey)
					? ERROR_MESSAGES[errorKey]()
					: m.auth_error_oauth_failed()
				: '')
	);
	let loading = $state(false);
	let passwordLoginEnabled = $state(true);
	let providersLoaded = $state(false);

	if (initialError) {
		const cleanUrl = new URL(window.location.href);
		cleanUrl.searchParams.delete('error');
		window.history.replaceState({}, '', cleanUrl.pathname + cleanUrl.search);
	}

	// Get returnTo parameter for redirecting after login
	const returnTo = $derived(page.url.searchParams.get('returnTo'));

	if (!__CLOUD_MODE__) {
		$effect(() => {
			// Wait for providers to load - if password login is disabled, skip the /register redirect.
			if (!providersLoaded) return;
			if (!passwordLoginEnabled) return;

			loading = true;
			fetch('/api/has-organizations', {
				method: 'GET'
			})
				.then((response) => response.json())
				.then((response) => {
					if (response.hasOrganizations) {
						loading = false;
					} else {
						goto(resolve('/register'));
					}
				})
				.catch(() => {
					toast.error(m.auth_error_unexpected_refresh());
					setTimeout(() => {
						window.location.reload();
					}, 5000);
				});
		});
	}

	async function handleLogin() {
		loading = true;
		errorKey = null;
		serverError = '';
		try {
			const response = await fetch('/api/login', {
				method: 'POST',
				headers: {
					'Content-Type': 'application/json'
				},
				body: JSON.stringify({ email, password })
			});

			if (!response.ok) {
				if (response.status === 401) {
					errorKey = 'invalid_credentials';
					return;
				}
				const data = await response.json().catch(() => ({}));
				if (data.error) {
					serverError = data.error;
				} else {
					errorKey = 'invalid_credentials';
				}
				return;
			}

			const data = await response.json();

			authState.setToken(data.token);
			authState.setOrganizations(data.organizations || []);
			projectsState.setProjects(data.projects);

			gotoHref(authenticatedLandingPath(returnTo, data.organizations || [], data.projects || []));
		} catch (e) {
			if (e instanceof Error && e.message) {
				serverError = e.message;
			} else {
				errorKey = 'invalid_credentials';
			}
		} finally {
			loading = false;
		}
	}
</script>

<div class="fixed top-4 right-4 z-10">
	<LanguageSwitcher />
</div>

<div class="flex h-screen w-full items-center justify-center px-4">
	<Card class="relative w-[350px]">
		<HolidayArt name="snowman-on-skates" class="absolute -top-[58px] right-6 size-16" />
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
		</CardHeader>
		<CardContent>
			{#if displayError}
				<ErrorAlert error={displayError} class="mb-4" />
			{/if}
			<OauthButtons bind:passwordLoginEnabled bind:loaded={providersLoaded} />
			{#if providersLoaded && passwordLoginEnabled}
				<form
					onsubmit={(e) => {
						e.preventDefault();
						handleLogin();
					}}
					class="grid w-full items-center gap-4"
				>
					<div class="flex flex-col space-y-1.5">
						<Label for="email">{m.auth_email_label()}</Label>
						<Input
							id="email"
							type="email"
							bind:value={email}
							placeholder={m.auth_email_placeholder()}
							required
						/>
					</div>
					<div class="flex flex-col space-y-1.5">
						<Label for="password">{m.auth_password_label()}</Label>
						<Input
							id="password"
							type="password"
							bind:value={password}
							placeholder={m.auth_password_placeholder()}
							required
						/>
						<a
							href={resolve('/forgot-password')}
							class="self-end text-sm text-primary hover:underline"
							>{m.auth_forgot_password_link()}</a
						>
					</div>
					<Button type="submit" disabled={loading} class="w-full">
						{#if loading}
							{m.auth_logging_in()}
						{:else}
							{m.auth_login_button()}
						{/if}
					</Button>
				</form>
			{/if}
		</CardContent>

		<!-- If the backend is running in the cloud mode we'll allow registration to take place -->
		<!-- If we're running in the self hosted mode - we will not allow register -->
		{#if __CLOUD_MODE__}
			<CardFooter class="flex flex-col justify-center">
				<p class="text-sm text-muted-foreground">
					{m.auth_no_account_prompt()}
					<a href={resolve('/register')} class="text-primary hover:underline"
						>{m.auth_create_account_link()}</a
					>
				</p>
			</CardFooter>
		{/if}
	</Card>
</div>
