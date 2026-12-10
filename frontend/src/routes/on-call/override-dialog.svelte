<script lang="ts">
	import * as m from '$lib/paraglide/messages';
	import * as AlertDialog from '$lib/components/ui/alert-dialog';
	import { Button } from '$lib/components/ui/button';
	import { Label } from '$lib/components/ui/label';
	import { DateTimePicker } from '$lib/components/ui/datetime-picker';
	import * as Select from '$lib/components/ui/select';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import { Plus } from '@lucide/svelte';
	import { toast } from 'svelte-sonner';
	import { oncallState, getCurrentUserFromToken, type Schedule } from '$lib/state/oncall.svelte';
	import { toLocalInputValue } from '$lib/utils/formatters';

	interface Props {
		open: boolean;
		organizationId: number;
		schedule: Schedule;
		onSaved: () => void;
	}

	let { open = $bindable(), organizationId, schedule, onSaved }: Props = $props();

	let userId = $state<number | null>(null);
	let startAt = $state('');
	let endAt = $state('');
	let loading = $state(false);
	let error = $state('');

	const browserTz = Intl.DateTimeFormat().resolvedOptions().timeZone;

	const candidates = $derived.by(() => {
		const team = oncallState.teams.find((t) => t.id === schedule.teamId);
		const list = (team?.members ?? []).map((m) => ({
			userId: m.userId,
			label: m.name || m.email
		}));
		const currentUser = getCurrentUserFromToken();
		if (currentUser && !list.some((c) => c.userId === currentUser.userId)) {
			list.push({
				userId: currentUser.userId,
				label: m.oncall_override_you({ email: currentUser.email })
			});
		}
		return list;
	});

	$effect(() => {
		if (open) {
			const now = new Date();
			const inEightHours = new Date(now.getTime() + 8 * 3600 * 1000);
			startAt = toLocalInputValue(now);
			endAt = toLocalInputValue(inEightHours);
			userId = getCurrentUserFromToken()?.userId ?? candidates[0]?.userId ?? null;
			error = '';
		}
	});

	async function handleSubmit() {
		loading = true;
		error = '';
		try {
			await oncallState.createOverride(organizationId, schedule.id, {
				userId: userId ?? 0,
				startAt: startAt ? new Date(startAt).toISOString() : '',
				endAt: endAt ? new Date(endAt).toISOString() : ''
			});
			toast.success(m.oncall_override_created_toast(), { position: 'top-center' });
			onSaved();
		} catch (e: unknown) {
			error = e instanceof Error ? e.message : m.oncall_override_create_failed();
		} finally {
			loading = false;
		}
	}
</script>

<AlertDialog.Root {open} onOpenChange={(isOpen) => (open = isOpen)}>
	<AlertDialog.Content class="max-w-md">
		<AlertDialog.Header>
			<AlertDialog.Title>{m.oncall_add_override()}</AlertDialog.Title>
			<AlertDialog.Description>
				{m.oncall_override_dialog_desc({ name: schedule.name })}
			</AlertDialog.Description>
		</AlertDialog.Header>

		<form
			onsubmit={(e) => {
				e.preventDefault();
				handleSubmit();
			}}
			class="space-y-4"
		>
			<ErrorAlert {error} />

			<div class="space-y-2">
				<Label>{m.oncall_target_user()}</Label>
				<Select.Root
					type="single"
					value={userId !== null ? String(userId) : undefined}
					onValueChange={(val) => {
						if (val) userId = Number(val);
					}}
				>
					<Select.Trigger class="w-full">
						{candidates.find((c) => c.userId === userId)?.label ?? m.oncall_select_user()}
					</Select.Trigger>
					<Select.Content>
						{#each candidates as candidate (candidate.userId)}
							<Select.Item value={String(candidate.userId)}>{candidate.label}</Select.Item>
						{/each}
					</Select.Content>
				</Select.Root>
			</div>

			<div class="space-y-2">
				<Label for="override-start">{m.oncall_field_start()}</Label>
				<DateTimePicker id="override-start" bind:value={startAt} />
			</div>

			<div class="space-y-2">
				<Label for="override-end">{m.oncall_field_end()}</Label>
				<DateTimePicker id="override-end" bind:value={endAt} />
			</div>

			<p class="text-xs text-muted-foreground">
				{#if schedule.timezone && schedule.timezone !== browserTz}
					{m.oncall_override_tz_diff({ localTz: browserTz, scheduleTz: schedule.timezone })}
				{:else}
					{m.oncall_override_tz_same({ localTz: browserTz })}
				{/if}
			</p>
		</form>

		<AlertDialog.Footer>
			<AlertDialog.Cancel disabled={loading}>{m.oncall_cancel()}</AlertDialog.Cancel>
			<Button variant="success" onclick={handleSubmit} disabled={loading}>
				<Plus class="mr-2 h-4 w-4" />
				{loading ? m.oncall_creating() : m.oncall_new_override()}
			</Button>
		</AlertDialog.Footer>
	</AlertDialog.Content>
</AlertDialog.Root>
