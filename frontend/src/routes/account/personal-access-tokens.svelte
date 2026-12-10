<script lang="ts">
	import { onMount } from 'svelte';
	import { Button } from '$lib/components/ui/button';
	import * as Table from '$lib/components/ui/table';
	import { Badge } from '$lib/components/ui/badge';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import InfoCallout from '$lib/components/traceway/info-callout.svelte';
	import EmptyState from '$lib/components/traceway/empty-state.svelte';
	import ErrorRetryBox from '$lib/components/traceway/error-retry-box.svelte';
	import TableContainer from '$lib/components/traceway/table-container.svelte';
	import StatusPill from '$lib/components/traceway/status-pill.svelte';
	import ConfirmDeleteDialog from '$lib/components/traceway/confirm-delete-dialog.svelte';
	import { Trash2 } from '@lucide/svelte';
	import { toast } from 'svelte-sonner';
	import { formatDateTime } from '$lib/utils/formatters';
	import {
		personalAccessTokensState,
		type PersonalAccessToken
	} from '$lib/state/personal-access-tokens.svelte';
	import CreateTokenDialog from './create-token-dialog.svelte';
	import * as m from '$lib/paraglide/messages';

	let showCreate = $state(false);

	export function openCreate() {
		showCreate = true;
	}
	let tokenToRevoke = $state<PersonalAccessToken | null>(null);
	let revokeDialogOpen = $state(false);
	let revoking = $state(false);
	let revokeError = $state('');

	onMount(() => personalAccessTokensState.load());

	function formatDate(value: string | null): string {
		if (!value) return '';
		return formatDateTime(value, { format: 'date' });
	}

	function isExpired(value: string | null): boolean {
		return !!value && new Date(value).getTime() < Date.now();
	}

	async function confirmRevoke() {
		if (!tokenToRevoke) return;
		revoking = true;
		revokeError = '';
		try {
			await personalAccessTokensState.revoke(tokenToRevoke.id);
			toast.success(m.account_token_toast_revoked());
			revokeDialogOpen = false;
			tokenToRevoke = null;
		} catch (e: unknown) {
			revokeError = e instanceof Error ? e.message : m.account_token_error_revoke();
		} finally {
			revoking = false;
		}
	}
</script>

<InfoCallout>
	{m.account_token_info()}
</InfoCallout>

{#if personalAccessTokensState.loading}
	<div class="flex justify-center py-12"><LoadingCircle size="lg" /></div>
{:else if personalAccessTokensState.error}
	<ErrorRetryBox
		message={personalAccessTokensState.error}
		onRetry={() => personalAccessTokensState.load()}
	/>
{:else if personalAccessTokensState.tokens.length === 0}
	<EmptyState
		message={m.account_token_empty_message()}
		actionLabel={m.account_token_empty_action()}
		onAction={() => (showCreate = true)}
	/>
{:else}
	<TableContainer>
		<Table.Root>
			<Table.Header>
				<Table.Row class="hover:bg-transparent">
					<Table.Head>{m.account_token_name_label()}</Table.Head>
					<Table.Head>{m.account_token_col_prefix()}</Table.Head>
					<Table.Head>{m.account_token_access_label()}</Table.Head>
					<Table.Head>{m.account_token_col_created()}</Table.Head>
					<Table.Head>{m.account_token_col_last_used()}</Table.Head>
					<Table.Head>{m.account_token_col_expires()}</Table.Head>
					<Table.Head class="w-[80px]"></Table.Head>
				</Table.Row>
			</Table.Header>
			<Table.Body>
				{#each personalAccessTokensState.tokens as token (token.id)}
					<Table.Row>
						<Table.Cell class="font-medium">{token.name}</Table.Cell>
						<Table.Cell>
							<code class="rounded bg-muted px-1.5 py-0.5 font-mono text-xs">{token.prefix}…</code>
						</Table.Cell>
						<Table.Cell>
							{#if token.scope === 'traceway:write'}
								<StatusPill tone="warning" label={m.account_token_scope_write()} />
							{:else}
								<Badge variant="outline">{m.account_token_scope_read()}</Badge>
							{/if}
						</Table.Cell>
						<Table.Cell>{formatDate(token.createdAt)}</Table.Cell>
						<Table.Cell>
							{#if token.lastUsedAt}
								{formatDate(token.lastUsedAt)}
							{:else}
								<Badge variant="outline">{m.account_token_never()}</Badge>
							{/if}
						</Table.Cell>
						<Table.Cell>
							{#if !token.expiresAt}
								<span class="text-muted-foreground">{m.account_token_never_expires()}</span>
							{:else if isExpired(token.expiresAt)}
								<StatusPill tone="warning" label={m.account_token_expired()} />
							{:else}
								{formatDate(token.expiresAt)}
							{/if}
						</Table.Cell>
						<Table.Cell>
							<Button
								variant="ghost"
								size="icon"
								onclick={() => {
									revokeError = '';
									tokenToRevoke = token;
									revokeDialogOpen = true;
								}}
							>
								<Trash2 class="h-4 w-4 text-destructive" />
							</Button>
						</Table.Cell>
					</Table.Row>
				{/each}
			</Table.Body>
		</Table.Root>
	</TableContainer>
{/if}

<CreateTokenDialog bind:open={showCreate} />

<ConfirmDeleteDialog
	bind:open={revokeDialogOpen}
	entity={m.account_token_entity()}
	verb="Revoke"
	description={tokenToRevoke?.name
		? m.account_token_revoke_desc_named({ name: tokenToRevoke.name })
		: m.account_token_revoke_desc_unnamed()}
	error={revokeError}
	loading={revoking}
	onConfirm={confirmRevoke}
/>
