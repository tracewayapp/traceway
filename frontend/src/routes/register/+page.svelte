<script lang="ts">
	import { resolve } from '$app/paths';
	import { goto } from '$app/navigation';
	import { page } from '$app/state';
	import { Button } from '$lib/components/ui/button';
	import { Input } from '$lib/components/ui/input';
	import { Label } from '$lib/components/ui/label';
	import {
		Card,
		CardContent,
		CardFooter,
		CardHeader,
		CardTitle,
		CardDescription
	} from '$lib/components/ui/card';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import * as Select from '$lib/components/ui/select';
	import { Check } from '@lucide/svelte';
	import { authState } from '$lib/state/auth.svelte';
	import { projectsState, FRAMEWORK_LABELS, type Framework } from '$lib/state/projects.svelte';
	import { themeState } from '$lib/state/theme.svelte';
	import { toast } from 'svelte-sonner';
	import TurnstileWidget from '$lib/components/turnstile-widget.svelte';
	import OauthButtons from '$lib/components/oauth-buttons.svelte';
	import SetupProjectsStep from '$lib/components/setup/setup-projects-step.svelte';
	import SignupExtensionSlot from '$lib/components/signup-extension-slot.svelte';
	import HolidayArt from '$lib/components/holiday-art.svelte';
	import LanguageSwitcher from '$lib/components/language-switcher.svelte';
	import * as m from '$lib/paraglide/messages';

	const DEFAULT_FRAMEWORK: Framework = 'opentelemetry';

	function parseFrameworkParam(value: string | null): Framework {
		if (!value) return DEFAULT_FRAMEWORK;
		return (value in FRAMEWORK_LABELS ? value : DEFAULT_FRAMEWORK) as Framework;
	}

	let step = $state<'account' | 'projects'>('account');
	let email = $state(page.url.searchParams.get('email') ?? '');
	let name = $state('');
	let password = $state('');
	let confirmPassword = $state('');
	let organizationName = $state('');
	let timezone = $state(Intl.DateTimeFormat().resolvedOptions().timeZone);
	let error = $state('');
	let loading = $state(false);
	let captchaToken = $state('');
	let passwordLoginEnabled = $state(true);
	let providersLoaded = $state(false);
	let newOrgId = $state<number | null>(null);
	let turnstileWidget = $state<TurnstileWidget | null>(null);

	const initialFramework = parseFrameworkParam(page.url.searchParams.get('framework'));

	const turnstileSiteKey = __TURNSTILE_SITE_KEY__;
	const captchaEnabled = turnstileSiteKey !== '';

	const timezones = Intl.supportedValuesOf('timeZone');

	if (!__CLOUD_MODE__) {
		$effect(() => {
			if (!providersLoaded || step !== 'account') return;

			// Password login is disabled - this page is inaccessible, send to login.
			if (!passwordLoginEnabled) {
				goto(resolve('/login'));
				return;
			}

			// if we're not in the cloud mode we have to check if an organization exists and if it does we should go to the login page
			loading = true;
			fetch('/api/has-organizations', {
				method: 'GET'
			})
				.then((response) => response.json())
				.then((response) => {
					if (response.hasOrganizations) {
						goto(resolve('/login'));
					}
					loading = false;
				})
				.catch(() => {
					toast.error(m.auth_error_unexpected_refresh());
					setTimeout(() => {
						window.location.reload();
					}, 5000);
				});
		});
	}

	async function handleRegister() {
		if (password !== confirmPassword) {
			error = m.auth_error_passwords_mismatch();
			return;
		}

		if (password.length < 8) {
			error = m.auth_error_password_min_length();
			return;
		}

		if (captchaEnabled && !captchaToken) {
			error = m.auth_error_captcha_required();
			return;
		}

		loading = true;
		error = '';

		try {
			const response = await fetch('/api/register', {
				method: 'POST',
				headers: {
					'Content-Type': 'application/json'
				},
				body: JSON.stringify({
					email,
					name,
					password,
					organizationName,
					timezone,
					captchaToken
				})
			});

			if (!response.ok) {
				const data = await response.json();
				throw new Error(data.error || m.auth_error_registration_failed());
			}

			const data = await response.json();

			authState.setToken(data.token);
			authState.setOrganizations(data.organizations || []);
			projectsState.setProjects(data.projects ?? []);
			newOrgId = data.organizations?.[0]?.id ?? null;

			if (newOrgId === null) {
				goto(resolve('/'));
				return;
			}
			step = 'projects';
		} catch (e) {
			error = e instanceof Error ? e.message : m.auth_error_registration_failed();
			turnstileWidget?.reset();
		} finally {
			loading = false;
		}
	}
</script>

<div class="fixed top-4 right-4 z-10">
	<LanguageSwitcher />
</div>

<div class="flex min-h-screen w-full items-center justify-center px-4 py-8">
	<Card class={step === 'projects' ? 'relative w-full max-w-2xl' : 'relative w-[400px]'}>
		<HolidayArt name="gingerbread-dancer" class="absolute -top-[58px] right-6 size-16" />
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
			<CardDescription class="text-center">
				{#if step === 'projects'}
					{m.auth_setup_projects_title()}
				{:else}
					{m.auth_create_account_title()}
				{/if}
			</CardDescription>
		</CardHeader>
		<CardContent>
			{#if step === 'projects' && newOrgId !== null}
				<SetupProjectsStep organizationId={newOrgId} {initialFramework} />
			{:else}
				{#if error}
					<ErrorAlert {error} class="mb-4" />
				{/if}
				<OauthButtons bind:passwordLoginEnabled bind:loaded={providersLoaded} />
				{#if providersLoaded && passwordLoginEnabled}
					<form
						onsubmit={(e) => {
							e.preventDefault();
							handleRegister();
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
							<Label for="name">{m.auth_name_label()}</Label>
							<Input
								id="name"
								type="text"
								bind:value={name}
								placeholder={m.auth_name_placeholder()}
								required
							/>
						</div>
						<div class="flex flex-col space-y-1.5">
							<Label for="password">{m.auth_password_label()}</Label>
							<Input
								id="password"
								type="password"
								bind:value={password}
								placeholder={m.auth_password_min_placeholder()}
								required
							/>
						</div>
						<div class="flex flex-col space-y-1.5">
							<Label for="confirmPassword">{m.auth_confirm_password_label()}</Label>
							<Input
								id="confirmPassword"
								type="password"
								bind:value={confirmPassword}
								placeholder={m.auth_confirm_password_placeholder()}
								required
							/>
						</div>

						<div class="mt-2 flex items-center gap-3">
							<div class="flex-1 border-t"></div>
							<p class="text-sm text-muted-foreground">{m.auth_organization_divider()}</p>
							<div class="flex-1 border-t"></div>
						</div>

						<div class="flex flex-col space-y-1.5">
							<Label for="organizationName">{m.auth_organization_name_label()}</Label>
							<Input
								id="organizationName"
								type="text"
								bind:value={organizationName}
								placeholder={m.auth_organization_name_placeholder()}
								required
							/>
						</div>
						<div class="flex flex-col space-y-1.5">
							<Label for="timezone">{m.auth_timezone_label()}</Label>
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

						{#if captchaEnabled}
							<div class="mt-2 flex flex-col space-y-1.5">
								<TurnstileWidget
									bind:this={turnstileWidget}
									siteKey={turnstileSiteKey}
									onVerify={(token) => (captchaToken = token)}
									onError={() => (captchaToken = '')}
								/>
							</div>
						{/if}

						<Button
							type="submit"
							disabled={loading || (captchaEnabled && !captchaToken)}
							class="mt-2 w-full"
						>
							{#if loading}
								{m.auth_creating_account()}
							{:else}
								{m.auth_create_account_button()}
							{/if}
						</Button>

						{#if __CLOUD_MODE__}
							<p class="mt-3 text-center text-xs text-muted-foreground">
								{m.auth_terms_prefix()}
								<a
									href="https://tracewayapp.com/terms-of-use"
									target="_blank"
									rel="noopener noreferrer"
									class="underline hover:text-primary">{m.auth_terms_of_use()}</a
								>
								{m.auth_terms_middle()}
								<a
									href="https://tracewayapp.com/privacy-policy"
									target="_blank"
									rel="noopener noreferrer"
									class="underline hover:text-primary">{m.auth_privacy_policy()}</a
								>{m.auth_terms_suffix()}
							</p>
						{/if}
					</form>
				{/if}
			{/if}
		</CardContent>

		{#if __CLOUD_MODE__ && step === 'account'}
			<CardFooter class="flex flex-col justify-center">
				<p class="text-sm text-muted-foreground">
					{m.auth_already_have_account()}
					<a href={resolve('/login')} class="text-primary hover:underline"
						>{m.auth_login_button()}</a
					>
				</p>
			</CardFooter>
		{/if}
	</Card>
</div>
