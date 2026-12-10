<script lang="ts">
	import { page } from '$app/state';
	import { gotoHref } from '$lib/utils/navigation';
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
	import { Alert, AlertDescription, AlertTitle } from '$lib/components/ui/alert';
	import { WarningCallout } from '$lib/components/ui/warning-callout';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import { CircleAlert, Check, ShieldCheck } from '@lucide/svelte';
	import AgentGranteePanel, {
		type AgentGrantee
	} from '$lib/components/traceway/agent-grantee.svelte';
	import { authState } from '$lib/state/auth.svelte';
	import { themeState } from '$lib/state/theme.svelte';
	import * as m from '$lib/paraglide/messages';

	type Status =
		| 'loading'
		| 'needLogin'
		| 'needCode'
		| 'confirm'
		| 'approving'
		| 'approved'
		| 'denied'
		| 'notFound'
		| 'expired'
		| 'alreadyHandled'
		| 'error';

	let status = $state<Status>('loading');
	let error = $state('');
	let info = $state<{
		userCode: string;
		clientName: string;
		write: boolean;
		grantee: AgentGrantee | null;
	} | null>(null);
	let manualCode = $state('');

	const userCode = $derived(page.url.searchParams.get('user_code'));

	// Codes are generated uppercase in the XXXX-XXXX shape; users may paste them
	// lowercase, with spaces, or without the hyphen. Normalize to match the
	// server's exact lookup.
	function normalizeUserCode(raw: string): string {
		const cleaned = raw.toUpperCase().replace(/[^0-9A-Z]/g, '');
		return cleaned.length === 8 ? `${cleaned.slice(0, 4)}-${cleaned.slice(4)}` : cleaned;
	}

	function loginRedirect() {
		const target = `/device${userCode ? `?user_code=${encodeURIComponent(userCode)}` : ''}`;
		gotoHref(`/login?returnTo=${encodeURIComponent(target)}`);
	}

	function switchAccount() {
		authState.logout('explicit');
		loginRedirect();
	}

	async function lookup(code: string) {
		status = 'loading';
		error = '';
		try {
			const res = await fetch(`/api/device?user_code=${encodeURIComponent(code)}`, {
				headers: { Authorization: `Bearer ${authState.token}` }
			});
			if (res.status === 401) {
				// The stored session is dead; clear it or the login page's
				// authenticated-redirect bounces us to / and loses the code.
				authState.logout();
				loginRedirect();
				return;
			}
			if (res.status === 404) {
				status = 'notFound';
				return;
			}
			if (res.status === 410) {
				status = 'expired';
				return;
			}
			if (!res.ok) {
				status = 'error';
				error = m.auth_device_lookup_error();
				return;
			}
			const data = await res.json();
			if (data.status === 'approved' || data.status === 'denied') {
				status = 'alreadyHandled';
				return;
			}
			if (data.status === 'expired') {
				status = 'expired';
				return;
			}
			info = {
				userCode: data.user_code,
				clientName: data.clientName || m.auth_device_default_client(),
				write: data.scope === 'traceway:write',
				grantee: data.grantee ?? null
			};
			status = 'confirm';
		} catch {
			status = 'error';
			error = m.auth_network_error();
		}
	}

	async function resolve(approve: boolean) {
		if (!info) return;
		status = 'approving';
		error = '';
		try {
			const res = await fetch(`/api/device/${approve ? 'approve' : 'deny'}`, {
				method: 'POST',
				headers: {
					'Content-Type': 'application/json',
					Authorization: `Bearer ${authState.token}`
				},
				body: JSON.stringify({ user_code: info.userCode })
			});
			if (!res.ok) {
				if (res.status === 401) {
					authState.logout();
					loginRedirect();
					return;
				}
				if (res.status === 404) {
					status = 'notFound';
					return;
				}
				if (res.status === 410) {
					status = 'expired';
					return;
				}
				status = 'error';
				error = m.auth_request_error();
				return;
			}
			status = approve ? 'approved' : 'denied';
		} catch {
			status = 'error';
			error = m.auth_network_error();
		}
	}

	function submitManual(e: SubmitEvent) {
		e.preventDefault();
		const code = normalizeUserCode(manualCode);
		if (code) lookup(code);
	}

	onMount(() => {
		if (!authState.isAuthenticated) {
			status = 'needLogin';
			return;
		}
		if (userCode) {
			lookup(normalizeUserCode(userCode));
		} else {
			status = 'needCode';
		}
	});
</script>

<div class="flex min-h-screen w-full items-center justify-center px-4 py-8">
	<Card class="w-full max-w-[440px]">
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
			<CardDescription class="text-center">{m.auth_device_title()}</CardDescription>
		</CardHeader>
		<CardContent>
			{#if status === 'loading' || status === 'approving'}
				<div class="flex items-center justify-center py-8">
					<div class="h-8 w-8 animate-spin rounded-full border-b-2 border-primary"></div>
				</div>
			{:else if status === 'needLogin'}
				<div class="space-y-4">
					<p class="text-center text-muted-foreground">
						{m.auth_device_need_login()}
					</p>
					<Button class="w-full" onclick={loginRedirect}>{m.auth_log_in_to_continue()}</Button>
				</div>
			{:else if status === 'needCode'}
				<form onsubmit={submitManual} class="space-y-4">
					<div class="space-y-2">
						<Label for="code">{m.auth_device_code_label()}</Label>
						<Input id="code" bind:value={manualCode} placeholder="XXXX-XXXX" autocomplete="off" />
					</div>
					<Button type="submit" class="w-full" disabled={!manualCode.trim()}
						>{m.auth_continue_button()}</Button
					>
				</form>
			{:else if status === 'confirm' && info}
				<div class="space-y-4">
					<p class="text-center text-muted-foreground">
						{m.auth_device_requesting_access({
							clientName: info.clientName,
							access: info.write
								? m.auth_device_access_read_write()
								: m.auth_device_access_read_only()
						})}
					</p>
					{#if info.grantee}
						<AgentGranteePanel
							grantee={info.grantee}
							write={info.write}
							onSwitchAccount={switchAccount}
						/>
					{/if}
					{#if info.write}
						<WarningCallout title={m.auth_device_write_warning_title()}>
							{m.auth_device_write_warning_scoped_desc()}
						</WarningCallout>
					{/if}
					<div class="py-4 text-center font-mono text-4xl font-semibold tracking-[0.3em]">
						{info.userCode}
					</div>
					<p class="text-center text-sm text-muted-foreground">
						{m.auth_device_match_code_hint()}
					</p>
					<div class="flex gap-2">
						<Button class="flex-1" onclick={() => resolve(true)}>
							<ShieldCheck class="mr-2 h-4 w-4" />
							{m.auth_approve_button()}
						</Button>
						<Button variant="outline" class="flex-1" onclick={() => resolve(false)}
							>{m.auth_deny_button()}</Button
						>
					</div>
				</div>
			{:else if status === 'approved'}
				<div class="flex flex-col items-center justify-center gap-4 py-8">
					<div class="rounded-full bg-green-100 p-3">
						<Check class="h-8 w-8 text-green-600" />
					</div>
					<p class="text-center text-lg font-medium">{m.auth_device_approved_title()}</p>
					<p class="text-center text-muted-foreground">{m.auth_device_approved_desc()}</p>
				</div>
			{:else if status === 'denied'}
				<Alert>
					<CircleAlert class="h-4 w-4" />
					<AlertTitle>{m.auth_device_denied_title()}</AlertTitle>
					<AlertDescription>{m.auth_device_denied_desc()}</AlertDescription>
				</Alert>
			{:else if status === 'notFound'}
				<WarningCallout variant="destructive" title={m.auth_device_not_found_title()}>
					{m.auth_device_not_found_desc()}
				</WarningCallout>
			{:else if status === 'expired'}
				<WarningCallout variant="destructive" title={m.auth_device_expired_title()}>
					{m.auth_device_expired_desc()}
				</WarningCallout>
			{:else if status === 'alreadyHandled'}
				<Alert>
					<CircleAlert class="h-4 w-4" />
					<AlertTitle>{m.auth_device_already_handled_title()}</AlertTitle>
					<AlertDescription>{m.auth_device_already_handled_desc()}</AlertDescription>
				</Alert>
			{:else}
				<ErrorAlert
					title={m.auth_something_went_wrong()}
					error={error || m.auth_please_try_again()}
				/>
			{/if}
		</CardContent>
	</Card>
</div>
