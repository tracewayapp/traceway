<script lang="ts">
	import * as m from '$lib/paraglide/messages';
	import { Button } from '$lib/components/ui/button';
	import {
		Card,
		CardContent,
		CardDescription,
		CardHeader,
		CardTitle
	} from '$lib/components/ui/card';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import EmptyState from '$lib/components/traceway/empty-state.svelte';
	import ErrorRetryBox from '$lib/components/traceway/error-retry-box.svelte';
	import ConfirmDeleteDialog from '$lib/components/traceway/confirm-delete-dialog.svelte';
	import { Pencil, Trash2 } from '@lucide/svelte';
	import { toast } from 'svelte-sonner';
	import {
		channelTargetOptions,
		oncallState,
		policyTargetLabels,
		type EscalationPolicy,
		type PolicyTargetOption,
		type PolicyTargetType
	} from '$lib/state/oncall.svelte';
	import EscalationChain from '$lib/components/traceway/escalation-chain.svelte';
	import PolicyDialog from './policy-dialog.svelte';

	interface Props {
		organizationId: number;
		canManage: boolean;
	}

	let { organizationId, canManage }: Props = $props();

	let memberOptions = $state<PolicyTargetOption[]>([]);
	let channelOptions = $state<PolicyTargetOption[]>([]);

	let policyDialogOpen = $state(false);
	let editingPolicy = $state<EscalationPolicy | null>(null);

	let deletingPolicy = $state<EscalationPolicy | null>(null);
	let deleteDialogOpen = $state(false);
	let deleting = $state(false);
	let deleteError = $state('');

	const scheduleOptions = $derived<PolicyTargetOption[]>(
		oncallState.schedules.map((s) => ({ id: s.id, label: s.name }))
	);
	const teamOptions = $derived<PolicyTargetOption[]>(
		oncallState.teams.map((t) => ({ id: t.id, label: t.name }))
	);

	const targetOptions = $derived<Record<PolicyTargetType, PolicyTargetOption[]>>({
		schedule: scheduleOptions,
		user: memberOptions,
		team: teamOptions,
		channel: channelOptions
	});

	const labels = $derived(policyTargetLabels(targetOptions));

	$effect(() => {
		oncallState.loadPolicies(organizationId);
	});

	$effect(() => {
		if (canManage) {
			oncallState
				.getMembers(organizationId)
				.then((members) => {
					memberOptions = (members || []).map((m) => ({ id: m.id, label: m.name || m.email }));
				})
				.catch(() => {
					memberOptions = [];
				});
		} else {
			memberOptions = [];
		}
	});

	$effect(() => {
		channelTargetOptions(organizationId).then((options) => {
			channelOptions = options;
		});
	});

	export function openNew() {
		editingPolicy = null;
		policyDialogOpen = true;
	}

	function openEdit(policy: EscalationPolicy) {
		editingPolicy = policy;
		policyDialogOpen = true;
	}

	async function confirmDelete() {
		if (!deletingPolicy) return;
		deleting = true;
		deleteError = '';
		try {
			await oncallState.deletePolicy(organizationId, deletingPolicy.id);
			toast.success(m.oncall_policy_deleted_toast());
			deleteDialogOpen = false;
			deletingPolicy = null;
		} catch (e: unknown) {
			deleteError = e instanceof Error ? e.message : m.oncall_policy_delete_failed();
		} finally {
			deleting = false;
		}
	}
</script>

<div class="space-y-4">
	{#if oncallState.policiesLoading}
		<div class="flex justify-center py-12"><LoadingCircle size="xlg" /></div>
	{:else if oncallState.policiesError}
		<ErrorRetryBox
			message={oncallState.policiesError}
			onRetry={() => oncallState.loadPolicies(organizationId)}
		/>
	{:else if oncallState.policies.length === 0}
		<EmptyState
			message={m.oncall_policies_empty()}
			actionLabel={canManage ? m.oncall_policies_create_first() : undefined}
			onAction={openNew}
		/>
	{:else}
		<div class="space-y-3">
			{#each oncallState.policies as policy (policy.id)}
				{@const stepCount = policy.definition?.steps?.length ?? 0}
				<Card>
					<CardHeader class="pb-2">
						<div class="flex items-start justify-between gap-2">
							<div>
								<CardTitle class="text-base">{policy.name}</CardTitle>
								<CardDescription>
									{stepCount === 1
										? m.oncall_policy_step_count_one()
										: m.oncall_policy_step_count_many({ count: String(stepCount) })}
								</CardDescription>
							</div>
							{#if canManage}
								<div class="flex gap-1">
									<Button
										variant="ghost"
										size="icon"
										title={m.oncall_action_edit()}
										onclick={() => openEdit(policy)}
									>
										<Pencil class="h-4 w-4" />
									</Button>
									<Button
										variant="ghost"
										size="icon"
										title={m.oncall_action_delete()}
										onclick={() => {
											deleteError = '';
											deletingPolicy = policy;
											deleteDialogOpen = true;
										}}
									>
										<Trash2 class="h-4 w-4" />
									</Button>
								</div>
							{/if}
						</div>
					</CardHeader>
					<CardContent>
						<EscalationChain definition={policy.definition} {labels} compact />
					</CardContent>
				</Card>
			{/each}
		</div>
	{/if}
</div>

<PolicyDialog
	bind:open={policyDialogOpen}
	{organizationId}
	policy={editingPolicy}
	{targetOptions}
	{labels}
	onSaved={() => {
		policyDialogOpen = false;
	}}
/>

<ConfirmDeleteDialog
	bind:open={deleteDialogOpen}
	entity={m.oncall_entity_policy()}
	description={m.oncall_delete_confirm({ name: deletingPolicy?.name ?? '' })}
	error={deleteError}
	loading={deleting}
	onConfirm={confirmDelete}
/>
