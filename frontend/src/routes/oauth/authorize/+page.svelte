<script lang="ts">
	import { page } from '$app/state';
	import { gotoHref } from '$lib/utils/navigation';
	import { onMount, tick } from 'svelte';
	import { Button } from '$lib/components/ui/button';
	import {
		Card,
		CardContent,
		CardDescription,
		CardHeader,
		CardTitle
	} from '$lib/components/ui/card';
	import { Alert, AlertDescription, AlertTitle } from '$lib/components/ui/alert';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import { WarningCallout } from '$lib/components/ui/warning-callout';
	import { Check, CircleAlert, Copy, ShieldCheck } from '@lucide/svelte';
	import AgentGranteePanel, {
		type AgentGrantee
	} from '$lib/components/traceway/agent-grantee.svelte';
	import { authState } from '$lib/state/auth.svelte';
	import { themeState } from '$lib/state/theme.svelte';

	type Status =
		| 'loading'
		| 'needLogin'
		| 'confirm'
		| 'redirecting'
		| 'approved'
		| 'denied'
		| 'invalid'
		| 'unknownClient'
		| 'error';

	let status = $state<Status>('loading');
	let error = $state('');
	let clientName = $state('');
	let grantee = $state<AgentGrantee | null>(null);
	let redirectTo = $state('');

	const params = $derived({
		responseType: page.url.searchParams.get('response_type'),
		clientId: page.url.searchParams.get('client_id'),
		redirectUri: page.url.searchParams.get('redirect_uri'),
		state: page.url.searchParams.get('state') ?? '',
		codeChallenge: page.url.searchParams.get('code_challenge'),
		codeChallengeMethod: page.url.searchParams.get('code_challenge_method'),
		resource: page.url.searchParams.get('resource') ?? '',
		scope: page.url.searchParams.get('scope') ?? ''
	});

	const wantsWrite = $derived(params.scope.split(/\s+/).includes('traceway:write'));

	const redirectHost = $derived.by(() => {
		try {
			return new URL(params.redirectUri ?? '').host || params.redirectUri;
		} catch {
			return params.redirectUri;
		}
	});

	// A loopback redirect only reaches the client when the browser runs on the
	// same machine as the agent. From a phone, an SSH session or a container it
	// lands on a connection error, so the page hands over the address to paste
	// back instead of navigating to it.
	const loopback = $derived.by(() => {
		try {
			const url = new URL(params.redirectUri ?? '');
			return url.protocol === 'http:' && ['localhost', '127.0.0.1', '[::1]'].includes(url.hostname);
		} catch {
			return false;
		}
	});

	const isClaudeCode = $derived(/claude code/i.test(clientName));

	// Shortens the code in the terminal mock only; the copied text is always whole.
	const redirectPreview = $derived(redirectTo.replace(/(code=[^&]{6})[^&]*/, '$1…'));

	let copied = $state(false);
	let showRedirectText = $state(false);
	let redirectTextarea = $state<HTMLTextAreaElement | null>(null);

	async function copyRedirect() {
		try {
			await navigator.clipboard.writeText(redirectTo);
			copied = true;
		} catch {
			// The clipboard API is missing on plain-http self-hosted instances.
			showRedirectText = true;
			await tick();
			redirectTextarea?.select();
		}
	}

	function switchAccount() {
		authState.logout('explicit');
		loginRedirect();
	}

	function loginRedirect() {
		const target = page.url.pathname + page.url.search;
		gotoHref(`/login?returnTo=${encodeURIComponent(target)}`);
	}

	async function lookupClient() {
		status = 'loading';
		error = '';
		try {
			const res = await fetch(
				`/api/oauth/client?client_id=${encodeURIComponent(params.clientId ?? '')}`,
				{
					headers: { Authorization: `Bearer ${authState.token}` }
				}
			);
			if (res.status === 401) {
				authState.logout();
				loginRedirect();
				return;
			}
			if (res.status === 404) {
				status = 'unknownClient';
				return;
			}
			if (!res.ok) {
				status = 'error';
				error = 'We could not look up the requesting application.';
				return;
			}
			const data = await res.json();
			clientName = data.clientName || 'An application';
			grantee = data.grantee ?? null;
			status = 'confirm';
		} catch {
			status = 'error';
			error = 'We could not reach the server. Please try again.';
		}
	}

	async function resolve(approve: boolean) {
		status = 'loading';
		error = '';
		try {
			const body = approve
				? {
						client_id: params.clientId,
						redirect_uri: params.redirectUri,
						state: params.state,
						code_challenge: params.codeChallenge,
						code_challenge_method: params.codeChallengeMethod,
						resource: params.resource,
						scope: params.scope
					}
				: { client_id: params.clientId, redirect_uri: params.redirectUri, state: params.state };
			const res = await fetch(`/api/oauth/${approve ? 'approve' : 'deny'}`, {
				method: 'POST',
				headers: {
					'Content-Type': 'application/json',
					Authorization: `Bearer ${authState.token}`
				},
				body: JSON.stringify(body)
			});
			if (res.status === 401) {
				authState.logout();
				loginRedirect();
				return;
			}
			if (!res.ok) {
				status = 'error';
				error =
					'The authorization request was rejected. Restart the connection from your application.';
				return;
			}
			const data = await res.json();
			redirectTo = data.redirectTo;
			if (loopback) {
				status = approve ? 'approved' : 'denied';
				return;
			}
			status = 'redirecting';
			window.location.href = redirectTo;
		} catch {
			status = 'error';
			error = 'We could not reach the server. Please try again.';
		}
	}

	onMount(() => {
		if (!authState.isAuthenticated) {
			status = 'needLogin';
			return;
		}
		if (
			params.responseType !== 'code' ||
			!params.clientId ||
			!params.redirectUri ||
			!params.codeChallenge ||
			params.codeChallengeMethod !== 'S256'
		) {
			status = 'invalid';
			return;
		}
		lookupClient();
	});
</script>

<div class="flex min-h-screen w-full items-center justify-center px-4 py-8">
	<Card class="w-full max-w-[440px]">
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
			<CardDescription class="text-center">Connect an AI agent</CardDescription>
		</CardHeader>
		<CardContent>
			{#if status === 'loading' || status === 'redirecting'}
				<div class="flex items-center justify-center py-8">
					<div class="h-8 w-8 animate-spin rounded-full border-b-2 border-primary"></div>
				</div>
			{:else if status === 'needLogin'}
				<div class="space-y-4">
					<p class="text-center text-muted-foreground">
						Log in to review an application's access request.
					</p>
					<Button class="w-full" onclick={loginRedirect}>Log in to continue</Button>
				</div>
			{:else if status === 'confirm'}
				<div class="space-y-4">
					<p class="text-center">
						<strong>{clientName}</strong>
						<span class="text-muted-foreground">
							wants {wantsWrite ? 'read and write' : 'read-only'} access to Traceway on your behalf.
						</span>
					</p>
					{#if grantee}
						<AgentGranteePanel {grantee} write={wantsWrite} onSwitchAccount={switchAccount} />
					{/if}
					{#if wantsWrite}
						<WarningCallout title="It can change data">
							Where the list says read and write, it can archive issues, acknowledge and resolve
							pages, snooze alerts and edit post-mortems as you. Every change is recorded in the
							organization's activity log.
						</WarningCallout>
					{/if}
					<p class="text-center text-xs text-muted-foreground">
						The application named itself. Only approve if you just started connecting it.
						{#if !loopback}
							Approving sends you back to <strong>{redirectHost}</strong>.
						{/if}
					</p>
					<div class="flex gap-2">
						<Button class="flex-1" onclick={() => resolve(true)}>
							<ShieldCheck class="mr-2 h-4 w-4" />
							Approve
						</Button>
						<Button variant="outline" class="flex-1" onclick={() => resolve(false)}>Deny</Button>
					</div>
				</div>
			{:else if status === 'approved'}
				<div class="space-y-4">
					<div class="flex flex-col items-center gap-2 text-center">
						<div class="rounded-full bg-green-100 p-2 dark:bg-green-950">
							<Check class="h-6 w-6 text-green-600" />
						</div>
						<p class="text-lg font-medium">Approved. Finish in your terminal</p>
						<p class="text-sm text-muted-foreground">
							<strong>{clientName}</strong> is waiting in the terminal where you started the login. Copy
							the text below and paste it there.
						</p>
					</div>
					<div
						class="overflow-hidden rounded-md bg-[#0f1420] p-3 font-mono text-xs leading-relaxed text-[#dfe6f5]"
						aria-hidden="true"
					>
						<span class="text-[#7c869c]"
							>{isClaudeCode ? 'Or paste the redirect URL here:' : 'Paste the redirect URL:'}</span
						>
						<span class="break-all text-[#4fd39a]">{redirectPreview}</span><span
							class="ml-0.5 inline-block h-3.5 w-1.5 translate-y-0.5 animate-pulse bg-[#dfe6f5] motion-reduce:animate-none"
						></span>
					</div>
					<Button variant="success" class="w-full" onclick={copyRedirect}>
						{#if copied}
							<Check class="mr-2 h-4 w-4" />
							Copied. Paste it in your terminal
						{:else}
							<Copy class="mr-2 h-4 w-4" />
							Copy text to paste
						{/if}
					</Button>
					<p class="text-center text-xs text-muted-foreground">
						Don't open it in this browser: it points at the machine running the agent. It holds a
						one-time code that works for 5 minutes, only for the login you started.
					</p>
					<details bind:open={showRedirectText} class="text-xs text-muted-foreground">
						<summary class="cursor-pointer text-center select-none">Copy did not work?</summary>
						<textarea
							bind:this={redirectTextarea}
							readonly
							rows="4"
							class="mt-2 w-full resize-none rounded-md border bg-muted/40 p-2 font-mono text-xs break-all text-foreground"
							aria-label="Text to paste into the agent's terminal"
							onfocus={(e) => e.currentTarget.select()}>{redirectTo}</textarea
						>
						Select all of it and copy it by hand.
					</details>
					<p class="border-t pt-3 text-center text-xs text-muted-foreground">
						Agent running on this computer?
						<Button
							variant="link"
							href={redirectTo}
							class="h-auto p-0 text-xs text-muted-foreground underline hover:text-foreground"
							>Finish here instead</Button
						>
					</p>
				</div>
			{:else if status === 'denied'}
				<div class="space-y-4">
					<Alert>
						<CircleAlert class="h-4 w-4" />
						<AlertTitle>Access denied</AlertTitle>
						<AlertDescription>
							{clientName} gets no access. You can close this page; the login in your terminal stops waiting
							after a few minutes.
						</AlertDescription>
					</Alert>
					<p class="text-center text-xs text-muted-foreground">
						Agent running on this computer?
						<Button
							variant="link"
							href={redirectTo}
							class="h-auto p-0 text-xs text-muted-foreground underline hover:text-foreground"
							>Tell it here</Button
						>
					</p>
				</div>
			{:else if status === 'invalid'}
				<Alert variant="destructive">
					<CircleAlert class="h-4 w-4" />
					<AlertTitle>Invalid authorization request</AlertTitle>
					<AlertDescription>
						The request is missing required parameters or uses an unsupported flow. Restart the
						connection from your application.
					</AlertDescription>
				</Alert>
			{:else if status === 'unknownClient'}
				<Alert variant="destructive">
					<CircleAlert class="h-4 w-4" />
					<AlertTitle>Unknown application</AlertTitle>
					<AlertDescription>
						We don't recognize the application making this request. Restart the connection from your
						application.
					</AlertDescription>
				</Alert>
			{:else}
				<ErrorAlert title="Something went wrong" error={error || 'Please try again.'} />
			{/if}
		</CardContent>
	</Card>
</div>
