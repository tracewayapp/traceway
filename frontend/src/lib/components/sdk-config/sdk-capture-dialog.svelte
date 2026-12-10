<script lang="ts">
	import * as AlertDialog from '$lib/components/ui/alert-dialog';
	import * as Select from '$lib/components/ui/select';
	import { Button } from '$lib/components/ui/button';
	import { Input } from '$lib/components/ui/input';
	import { Label } from '$lib/components/ui/label';
	import { Checkbox } from '$lib/components/ui/checkbox';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import { Plus } from '@lucide/svelte';
	import { toast } from 'svelte-sonner';
	import { api } from '$lib/api';
	import { getErrorMessage, getErrorStatus } from '$lib/utils/errors';
	import { projectsState } from '$lib/state/projects.svelte';
	import * as m from '$lib/paraglide/messages';

	type TargetKind = 'instance' | 'user' | 'session' | 'attribute';

	interface Props {
		open: boolean;
		kind?: TargetKind;
		value?: string;
		onCreated?: () => void;
	}

	let { open = $bindable(), kind = 'instance', value = '', onCreated }: Props = $props();

	const kindLabels = $derived<Record<TargetKind, string>>({
		instance: m.sdk_capture_kind_instance(),
		user: m.sdk_capture_kind_user(),
		session: m.sdk_capture_kind_session(),
		attribute: m.sdk_capture_kind_attribute()
	});
	const durations = $derived([
		{ value: '15', label: m.sdk_duration_15m() },
		{ value: '60', label: m.sdk_duration_1h() },
		{ value: '240', label: m.sdk_duration_4h() },
		{ value: '1440', label: m.sdk_duration_24h() }
	]);
	const lookbacks = $derived([
		{ value: '0', label: m.sdk_lookback_none() },
		{ value: '60', label: m.sdk_lookback_1m() },
		{ value: '600', label: m.sdk_lookback_10m() },
		{ value: '3600', label: m.sdk_lookback_1h() }
	]);

	let targetKind = $state<TargetKind>('instance');
	let targetValue = $state('');
	let attributeKey = $state('');
	let durationMinutes = $state('60');
	let lookbackSeconds = $state('600');
	let replay = $state(true);
	let saving = $state(false);
	let dialogError = $state('');

	$effect(() => {
		if (open) {
			targetKind = kind;
			targetValue = value;
			attributeKey = '';
			durationMinutes = '60';
			lookbackSeconds = '600';
			replay = true;
			dialogError = '';
		}
	});

	async function create() {
		const projectId = projectsState.currentProjectId;
		if (!projectId) return;
		saving = true;
		dialogError = '';
		try {
			await api.post(
				'/sdk-config/captures',
				{
					target: { kind: targetKind, key: attributeKey, value: targetValue },
					durationMinutes: Number(durationMinutes),
					lookbackSeconds: Number(lookbackSeconds),
					replay
				},
				{ projectId }
			);
			toast.success(m.sdk_capture_created_toast(), { position: 'top-center' });
			open = false;
			onCreated?.();
		} catch (e) {
			if (getErrorStatus(e) !== 403) {
				dialogError = getErrorMessage(e) || m.sdk_capture_start_error();
			}
		} finally {
			saving = false;
		}
	}
</script>

<AlertDialog.Root bind:open>
	<AlertDialog.Content class="sm:max-w-md" interactOutsideBehavior={saving ? 'ignore' : 'close'}>
		<AlertDialog.Header>
			<AlertDialog.Title>{m.sdk_new_capture()}</AlertDialog.Title>
			<AlertDialog.Description>
				{m.sdk_capture_dialog_desc()}
			</AlertDialog.Description>
		</AlertDialog.Header>

		<form
			class="space-y-4"
			onsubmit={(e) => {
				e.preventDefault();
				create();
			}}
		>
			<ErrorAlert error={dialogError} />
			<div class="space-y-2">
				<Label>{m.sdk_capture_target_label()}</Label>
				<Select.Root type="single" bind:value={targetKind} disabled={saving}>
					<Select.Trigger class="w-full">{kindLabels[targetKind]}</Select.Trigger>
					<Select.Content>
						{#each Object.entries(kindLabels) as [k, label] (k)}
							<Select.Item value={k}>{label}</Select.Item>
						{/each}
					</Select.Content>
				</Select.Root>
			</div>
			{#if targetKind === 'attribute'}
				<div class="space-y-2">
					<Label for="sdk-capture-key">{m.sdk_attribute_label()}</Label>
					<Input
						id="sdk-capture-key"
						placeholder="tenant.id"
						bind:value={attributeKey}
						disabled={saving}
					/>
				</div>
			{/if}
			<div class="space-y-2">
				<Label for="sdk-capture-value">{m.sdk_value_label()}</Label>
				<Input id="sdk-capture-value" bind:value={targetValue} disabled={saving} />
			</div>
			<div class="grid grid-cols-2 gap-3">
				<div class="space-y-2">
					<Label>{m.sdk_capture_for_label()}</Label>
					<Select.Root type="single" bind:value={durationMinutes} disabled={saving}>
						<Select.Trigger class="w-full"
							>{durations.find((d) => d.value === durationMinutes)?.label}</Select.Trigger
						>
						<Select.Content>
							{#each durations as d (d.value)}
								<Select.Item value={d.value}>{d.label}</Select.Item>
							{/each}
						</Select.Content>
					</Select.Root>
				</div>
				<div class="space-y-2">
					<Label>{m.sdk_capture_include_label()}</Label>
					<Select.Root type="single" bind:value={lookbackSeconds} disabled={saving}>
						<Select.Trigger class="w-full"
							>{lookbacks.find((l) => l.value === lookbackSeconds)?.label}</Select.Trigger
						>
						<Select.Content>
							{#each lookbacks as l (l.value)}
								<Select.Item value={l.value}>{l.label}</Select.Item>
							{/each}
						</Select.Content>
					</Select.Root>
				</div>
			</div>
			<div class="flex items-center gap-2">
				<Checkbox
					checked={replay}
					onCheckedChange={(checked) => (replay = checked === true)}
					disabled={saving}
					aria-label={m.sdk_record_session_replay()}
				/>
				<Label
					class="cursor-pointer"
					onclick={() => {
						if (!saving) replay = !replay;
					}}>{m.sdk_record_session_replay()}</Label
				>
			</div>
		</form>

		<AlertDialog.Footer>
			<AlertDialog.Cancel disabled={saving}>{m.sdk_cancel()}</AlertDialog.Cancel>
			<Button variant="success" onclick={create} disabled={saving}>
				<Plus class="mr-2 h-4 w-4" />
				{saving ? m.sdk_capture_starting() : m.sdk_new_capture()}
			</Button>
		</AlertDialog.Footer>
	</AlertDialog.Content>
</AlertDialog.Root>
