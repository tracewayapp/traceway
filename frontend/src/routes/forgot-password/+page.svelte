<script lang="ts">
	import { goto } from '$app/navigation';
	import { resolve } from '$app/paths';
	import { onMount } from 'svelte';
	import { Button } from '$lib/components/ui/button';
	import { Input } from '$lib/components/ui/input';
	import { Label } from '$lib/components/ui/label';
	import { Card, CardContent, CardFooter, CardHeader, CardTitle } from '$lib/components/ui/card';
	import { Alert, AlertDescription, AlertTitle } from '$lib/components/ui/alert';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import { CircleCheck } from '@lucide/svelte';
	import { themeState } from '$lib/state/theme.svelte';
	import HolidayArt from '$lib/components/holiday-art.svelte';
	import * as m from '$lib/paraglide/messages';

	let email = $state('');
	let error = $state('');
	let loading = $state(false);
	let success = $state(false);

	onMount(async () => {
		try {
			const response = await fetch('/api/auth/providers');
			if (response.ok) {
				const data = await response.json();
				// password login disabled, so just skip this entirely and redirect to SSO login
				if (data.passwordLoginEnabled === false) {
					goto(resolve('/login'));
				}
			}
		} catch {
			// leave the page usable even if we manage to get here since we still have the backend check
		}
	});

	async function handleSubmit() {
		loading = true;
		error = '';

		try {
			const response = await fetch('/api/forgot-password', {
				method: 'POST',
				headers: {
					'Content-Type': 'application/json'
				},
				body: JSON.stringify({ email })
			});

			if (!response.ok) {
				const data = await response.json();
				throw new Error(data.error || m.auth_forgot_error_failed());
			}

			success = true;
		} catch (e) {
			error = e instanceof Error ? e.message : m.auth_error_unexpected();
		} finally {
			loading = false;
		}
	}
</script>

<div class="flex h-screen w-full items-center justify-center px-4">
	<Card class="relative w-[350px]">
		<HolidayArt name="chimney-mishap" class="absolute -top-[56px] right-6 size-16" />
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
			{#if success}
				<Alert class="mb-4 border-green-200 bg-green-50">
					<CircleCheck class="h-4 w-4 text-green-700" />
					<AlertTitle class="text-green-800">{m.auth_forgot_check_email_title()}</AlertTitle>
					<AlertDescription class="text-green-700">
						{m.auth_forgot_check_email_desc()}
					</AlertDescription>
				</Alert>
			{:else}
				{#if error}
					<ErrorAlert {error} class="mb-4" />
				{/if}
				<p class="mb-4 text-sm text-muted-foreground">
					{m.auth_forgot_instructions()}
				</p>
				<form
					onsubmit={(e) => {
						e.preventDefault();
						handleSubmit();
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
					<Button type="submit" disabled={loading} class="w-full">
						{#if loading}
							{m.auth_sending()}
						{:else}
							{m.auth_send_reset_link()}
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
