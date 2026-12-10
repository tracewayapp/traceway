<script lang="ts">
	import * as Alert from '$lib/components/ui/alert';
	import * as AlertDialog from '$lib/components/ui/alert-dialog';
	import { Button } from '$lib/components/ui/button';
	import { Input } from '$lib/components/ui/input';
	import { Label } from '$lib/components/ui/label';
	import * as Select from '$lib/components/ui/select';
	import { Plus, TriangleAlert } from '@lucide/svelte';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import { toast } from 'svelte-sonner';
	import CopyableInline from '$lib/components/setup/copyable-inline.svelte';
	import { WarningCallout } from '$lib/components/ui/warning-callout';
	import {
		personalAccessTokensState,
		type TokenScope
	} from '$lib/state/personal-access-tokens.svelte';
	import * as m from '$lib/paraglide/messages';

	let { open = $bindable() }: { open: boolean } = $props();

	let name = $state('');
	let expiry = $state('30');
	let scope = $state<TokenScope>('traceway:read');
	let loading = $state(false);
	let error = $state('');
	let createdToken = $state<string | null>(null);

	const scopeOptions = $derived<{ value: TokenScope; label: string }[]>([
		{ value: 'traceway:read', label: m.account_token_scope_read() },
		{ value: 'traceway:write', label: m.account_token_scope_write() }
	]);

	const expiryOptions = $derived([
		{ value: '7', label: m.account_token_expiry_days({ days: 7 }) },
		{ value: '30', label: m.account_token_expiry_days({ days: 30 }) },
		{ value: '60', label: m.account_token_expiry_days({ days: 60 }) },
		{ value: '90', label: m.account_token_expiry_days({ days: 90 }) },
		...(scope === 'traceway:write' ? [] : [{ value: '0', label: m.account_token_expiry_never() }])
	]);

	$effect(() => {
		if (scope === 'traceway:write' && expiry === '0') {
			expiry = '30';
		}
	});

	async function handleCreate() {
		loading = true;
		error = '';
		try {
			const days = parseInt(expiry, 10);
			const res = await personalAccessTokensState.create(
				name.trim(),
				days > 0 ? days : null,
				scope
			);
			createdToken = res.token;
			toast.success(m.account_token_toast_created(), { position: 'top-center' });
		} catch (e: unknown) {
			error = e instanceof Error ? e.message : m.account_token_error_create();
		} finally {
			loading = false;
		}
	}

	function handleOpenChange(isOpen: boolean) {
		if (!isOpen) {
			name = '';
			expiry = '30';
			scope = 'traceway:read';
			error = '';
			createdToken = null;
		}
		open = isOpen;
	}
</script>

<AlertDialog.Root {open} onOpenChange={handleOpenChange}>
	<AlertDialog.Content class="max-w-md">
		{#if createdToken}
			<AlertDialog.Header>
				<AlertDialog.Title>{m.account_token_created_title()}</AlertDialog.Title>
				<AlertDialog.Description>
					{m.account_token_created_desc()}
				</AlertDialog.Description>
			</AlertDialog.Header>
			<div class="space-y-3">
				<Alert.Root
					class="border-amber-200 bg-amber-50 text-amber-900 dark:border-amber-800 dark:bg-amber-950/50 dark:text-amber-200"
				>
					<TriangleAlert class="text-amber-600 dark:text-amber-400" />
					<Alert.Description class="text-amber-800 dark:text-amber-300">
						{m.account_token_created_warning()}
					</Alert.Description>
				</Alert.Root>
				<CopyableInline value={createdToken} secret />
			</div>
			<AlertDialog.Footer>
				<Button onclick={() => handleOpenChange(false)}>{m.account_done()}</Button>
			</AlertDialog.Footer>
		{:else}
			<AlertDialog.Header>
				<AlertDialog.Title>{m.account_new_token()}</AlertDialog.Title>
				<AlertDialog.Description>
					{m.account_token_create_desc()}
				</AlertDialog.Description>
			</AlertDialog.Header>
			<form
				onsubmit={(e) => {
					e.preventDefault();
					handleCreate();
				}}
				class="space-y-4"
			>
				<ErrorAlert {error} />
				<div class="space-y-2">
					<Label for="token-name">{m.account_token_name_label()}</Label>
					<Input
						id="token-name"
						bind:value={name}
						placeholder={m.account_token_name_placeholder()}
						required
					/>
				</div>
				<div class="space-y-2">
					<Label for="token-scope">{m.account_token_access_label()}</Label>
					<Select.Root type="single" bind:value={scope}>
						<Select.Trigger id="token-scope" class="w-full">
							{scopeOptions.find((o) => o.value === scope)?.label}
						</Select.Trigger>
						<Select.Content>
							{#each scopeOptions as option (option.value)}
								<Select.Item value={option.value}>{option.label}</Select.Item>
							{/each}
						</Select.Content>
					</Select.Root>
				</div>
				{#if scope === 'traceway:write'}
					<WarningCallout title={m.account_token_write_warning_title()}>
						{m.account_token_write_warning_desc()}
					</WarningCallout>
				{/if}
				<div class="space-y-2">
					<Label for="token-expiry">{m.account_token_expiry_label()}</Label>
					<Select.Root type="single" bind:value={expiry}>
						<Select.Trigger class="w-full">
							{expiryOptions.find((o) => o.value === expiry)?.label || m.account_select()}
						</Select.Trigger>
						<Select.Content>
							{#each expiryOptions as option, __index (__index)}
								<Select.Item value={option.value}>{option.label}</Select.Item>
							{/each}
						</Select.Content>
					</Select.Root>
				</div>
			</form>
			<AlertDialog.Footer>
				<AlertDialog.Cancel disabled={loading}>{m.account_cancel()}</AlertDialog.Cancel>
				<Button variant="success" onclick={handleCreate} disabled={loading}>
					<Plus class="mr-2 h-4 w-4" />
					{loading ? m.account_creating() : m.account_new_token()}
				</Button>
			</AlertDialog.Footer>
		{/if}
	</AlertDialog.Content>
</AlertDialog.Root>
