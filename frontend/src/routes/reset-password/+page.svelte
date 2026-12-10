<script lang="ts">
	import { resolve } from '$app/paths';
	import { goto } from '$app/navigation';
	import { page } from '$app/state';
	import { Button } from '$lib/components/ui/button';
	import { Input } from '$lib/components/ui/input';
	import { Label } from '$lib/components/ui/label';
	import { Card, CardContent, CardFooter, CardHeader, CardTitle } from '$lib/components/ui/card';
	import { Alert, AlertDescription, AlertTitle } from '$lib/components/ui/alert';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import { CircleAlert, CircleCheck, Loader2 } from '@lucide/svelte';
	import { themeState } from '$lib/state/theme.svelte';
	import * as m from '$lib/paraglide/messages';

	let password = $state('');
	let confirmPassword = $state('');
	let error = $state('');
	let loading = $state(false);
	let success = $state(false);
	let validating = $state(true);
	let tokenValid = $state(false);
	let email = $state('');

	const token = $derived(page.url.searchParams.get('token'));

	$effect(() => {
		if (token) {
			validateToken(token);
		} else {
			validating = false;
			tokenValid = false;
		}
	});

	async function validateToken(token: string) {
		try {
			const response = await fetch(`/api/password-reset/${token}`);
			const data = await response.json();

			if (data.valid) {
				tokenValid = true;
				email = data.email;
			} else {
				tokenValid = false;
			}
		} catch {
			tokenValid = false;
		} finally {
			validating = false;
		}
	}

	async function handleSubmit() {
		if (password !== confirmPassword) {
			error = m.auth_error_passwords_mismatch();
			return;
		}

		if (password.length < 8) {
			error = m.auth_error_password_min_length();
			return;
		}

		loading = true;
		error = '';

		try {
			const response = await fetch(`/api/password-reset/${token}`, {
				method: 'POST',
				headers: {
					'Content-Type': 'application/json'
				},
				body: JSON.stringify({ password })
			});

			if (!response.ok) {
				const data = await response.json();
				throw new Error(data.error || m.auth_reset_error_failed());
			}

			success = true;
			setTimeout(() => {
				goto(resolve('/login'));
			}, 2000);
		} catch (e) {
			error = e instanceof Error ? e.message : m.auth_error_unexpected();
		} finally {
			loading = false;
		}
	}
</script>

<div class="flex h-screen w-full items-center justify-center px-4">
	<Card class="w-[350px]">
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
			{#if validating}
				<div class="flex flex-col items-center justify-center py-8">
					<Loader2 class="h-8 w-8 animate-spin text-muted-foreground" />
					<p class="mt-4 text-sm text-muted-foreground">{m.auth_reset_validating()}</p>
				</div>
			{:else if !tokenValid}
				<Alert variant="destructive">
					<CircleAlert class="h-4 w-4" />
					<AlertTitle>{m.auth_reset_invalid_title()}</AlertTitle>
					<AlertDescription>
						{m.auth_reset_invalid_desc()}
					</AlertDescription>
				</Alert>
			{:else if success}
				<Alert class="border-green-200 bg-green-50">
					<CircleCheck class="h-4 w-4 text-green-700" />
					<AlertTitle class="text-green-800">{m.auth_reset_success_title()}</AlertTitle>
					<AlertDescription class="text-green-700">
						{m.auth_reset_success_desc()}
					</AlertDescription>
				</Alert>
			{:else}
				{#if error}
					<ErrorAlert {error} class="mb-4" />
				{/if}
				<p class="mb-4 text-sm text-muted-foreground">{m.auth_reset_instructions()}</p>
				<form
					onsubmit={(e) => {
						e.preventDefault();
						handleSubmit();
					}}
					class="grid w-full items-center gap-4"
				>
					<div class="flex flex-col space-y-1.5">
						<Label for="email">{m.auth_email_label()}</Label>
						<Input id="email" type="email" value={email} disabled class="bg-muted" />
					</div>
					<div class="flex flex-col space-y-1.5">
						<Label for="password">{m.auth_new_password_label()}</Label>
						<Input
							id="password"
							type="password"
							bind:value={password}
							placeholder={m.auth_new_password_placeholder()}
							required
							minlength={8}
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
							minlength={8}
						/>
					</div>
					<Button type="submit" disabled={loading} class="w-full">
						{#if loading}
							{m.auth_resetting()}
						{:else}
							{m.auth_reset_password_button()}
						{/if}
					</Button>
				</form>
			{/if}
		</CardContent>
		<CardFooter class="flex flex-col justify-center">
			<p class="text-sm text-muted-foreground">
				<a href={resolve('/login')} class="text-primary hover:underline">{m.auth_back_to_login()}</a
				>
			</p>
		</CardFooter>
	</Card>
</div>
