<script lang="ts">
	import { Check, Mail } from '@lucide/svelte';
	import { Button } from '$lib/components/ui/button';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import { getErrorMessage } from '$lib/utils/errors';
	import {
		acceptPendingInvitation,
		type JoinedOrganization,
		type PendingInvitation
	} from './pending-invitations';
	import * as m from '$lib/paraglide/messages';

	let {
		invitations,
		onjoined
	}: {
		invitations: PendingInvitation[];
		onjoined: (joined: JoinedOrganization) => void;
	} = $props();

	let acceptingId = $state<number | null>(null);
	let error = $state('');

	async function accept(invitation: PendingInvitation) {
		acceptingId = invitation.id;
		error = '';
		try {
			onjoined(await acceptPendingInvitation(invitation.id));
		} catch (e) {
			error = getErrorMessage(e, m.auth_invitations_accept_failed());
		} finally {
			acceptingId = null;
		}
	}
</script>

<div class="space-y-3">
	<ErrorAlert {error} />
	<ul class="divide-y rounded-md border">
		{#each invitations as invitation (invitation.id)}
			<li class="flex flex-wrap items-center justify-between gap-3 p-3">
				<div class="flex min-w-0 items-start gap-3">
					<Mail class="mt-0.5 size-4 shrink-0 text-muted-foreground" />
					<div class="min-w-0">
						<p class="truncate font-medium">{invitation.organizationName}</p>
						<p class="text-sm text-muted-foreground">
							{m.auth_invitations_invited_as({
								inviter: invitation.inviterName,
								role: invitation.role
							})}
						</p>
					</div>
				</div>
				<Button
					variant="success"
					size="sm"
					disabled={acceptingId !== null}
					onclick={() => accept(invitation)}
				>
					<Check class="mr-2 size-4" />
					{acceptingId === invitation.id
						? m.auth_invitations_joining()
						: m.auth_invitations_join_btn()}
				</Button>
			</li>
		{/each}
	</ul>
</div>
