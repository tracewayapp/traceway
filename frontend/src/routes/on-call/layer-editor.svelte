<script lang="ts">
	import * as m from '$lib/paraglide/messages';
	import { onMount } from 'svelte';
	import { DateTime } from 'luxon';
	import { Button } from '$lib/components/ui/button';
	import { Input } from '$lib/components/ui/input';
	import { Label } from '$lib/components/ui/label';
	import { DatePicker } from '$lib/components/ui/date-picker';
	import { TimePicker } from '$lib/components/ui/time-picker';
	import * as Select from '$lib/components/ui/select';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import { Plus, Check, Trash2, ChevronUp, ChevronDown, X } from '@lucide/svelte';
	import { toast } from 'svelte-sonner';
	import {
		oncallState,
		type Schedule,
		type ScheduleLayer,
		type ScheduleRestriction,
		type OrgMember
	} from '$lib/state/oncall.svelte';

	interface Props {
		organizationId: number;
		schedule: Schedule;
		onSaved: () => void;
		onCancel: () => void;
	}

	let { organizationId, schedule, onSaved, onCancel }: Props = $props();

	let layers = $state<ScheduleLayer[]>([]);
	let members = $state<OrgMember[]>([]);
	let loading = $state(false);
	let error = $state('');

	const dayOptions = $derived([
		{ value: 1, label: m.oncall_day_monday() },
		{ value: 2, label: m.oncall_day_tuesday() },
		{ value: 3, label: m.oncall_day_wednesday() },
		{ value: 4, label: m.oncall_day_thursday() },
		{ value: 5, label: m.oncall_day_friday() },
		{ value: 6, label: m.oncall_day_saturday() },
		{ value: 7, label: m.oncall_day_sunday() }
	]);

	const rotationOptions = $derived([
		{ value: 'daily', label: m.oncall_rotation_daily() },
		{ value: 'weekly', label: m.oncall_rotation_weekly() },
		{ value: 'custom', label: m.oncall_rotation_custom() }
	]);

	function dayLabel(day: number | undefined): string {
		return dayOptions.find((d) => d.value === day)?.label ?? m.oncall_select_day();
	}

	function memberLabel(userId: number): string {
		const member = members.find((m) => m.id === userId);
		return member ? member.name || member.email : m.oncall_user_fallback({ id: String(userId) });
	}

	// Today in the schedule's timezone, so the default rotation phase isn't off
	// by a day for users whose local date differs from the schedule-local date.
	function todayISODate(): string {
		return (
			DateTime.now().setZone(schedule.timezone).toISODate() ?? new Date().toISOString().slice(0, 10)
		);
	}

	function addLayer() {
		layers = [
			...layers,
			{
				name: m.oncall_layer_default_name({ index: String(layers.length + 1) }),
				rotationType: 'weekly',
				handoffTime: '09:00',
				handoffDay: 1,
				rotationStart: todayISODate(),
				userIds: [],
				restrictions: []
			}
		];
	}

	function removeLayer(index: number) {
		layers = layers.filter((_, i) => i !== index);
	}

	function moveLayer(index: number, direction: -1 | 1) {
		const target = index + direction;
		if (target < 0 || target >= layers.length) return;
		const next = [...layers];
		[next[index], next[target]] = [next[target], next[index]];
		layers = next;
	}

	function addLayerMember(layer: ScheduleLayer, userId: number) {
		if (!layer.userIds.includes(userId)) {
			layer.userIds = [...layer.userIds, userId];
		}
	}

	function removeLayerMember(layer: ScheduleLayer, index: number) {
		layer.userIds = layer.userIds.filter((_, i) => i !== index);
	}

	function moveLayerMember(layer: ScheduleLayer, index: number, direction: -1 | 1) {
		const target = index + direction;
		if (target < 0 || target >= layer.userIds.length) return;
		const next = [...layer.userIds];
		[next[index], next[target]] = [next[target], next[index]];
		layer.userIds = next;
	}

	function addRestriction(layer: ScheduleLayer) {
		layer.restrictions = [
			...layer.restrictions,
			{ type: 'daily', startTime: '09:00', endTime: '17:00' }
		];
	}

	function removeRestriction(layer: ScheduleLayer, index: number) {
		layer.restrictions = layer.restrictions.filter((_, i) => i !== index);
	}

	function setRestrictionType(restriction: ScheduleRestriction, type: 'daily' | 'weekly') {
		restriction.type = type;
		if (type === 'weekly') {
			restriction.startDay = restriction.startDay ?? 1;
			restriction.endDay = restriction.endDay ?? 5;
		} else {
			delete restriction.startDay;
			delete restriction.endDay;
		}
	}

	async function handleSave() {
		loading = true;
		error = '';
		try {
			const cleaned = layers.map((layer) => {
				const out: ScheduleLayer = { ...layer, userIds: [...layer.userIds] };
				if (layer.rotationType !== 'weekly') delete out.handoffDay;
				if (layer.rotationType !== 'custom') delete out.intervalDays;
				return out;
			});
			await oncallState.updateSchedule(organizationId, schedule.id, {
				teamId: schedule.teamId,
				name: schedule.name,
				description: schedule.description,
				timezone: schedule.timezone,
				definition: { schemaVersion: 1, layers: cleaned }
			});
			toast.success(m.oncall_schedule_updated_toast(), { position: 'top-center' });
			onSaved();
		} catch (e: unknown) {
			error = e instanceof Error ? e.message : m.oncall_layers_save_failed();
		} finally {
			loading = false;
		}
	}

	onMount(async () => {
		layers = JSON.parse(JSON.stringify(schedule.definition?.layers ?? []));
		try {
			members = await oncallState.getMembers(organizationId);
		} catch {
			members = [];
		}
	});
</script>

<div class="space-y-4 rounded-md border bg-muted/30 p-4">
	<div class="space-y-1">
		<h3 class="text-sm font-medium">{m.oncall_layers_heading()}</h3>
		<p class="text-xs text-muted-foreground">
			{m.oncall_layers_help()}
		</p>
	</div>

	<ErrorAlert {error} />

	{#each layers as layer, layerIndex (layerIndex)}
		<div class="space-y-3 rounded-md border bg-background p-3">
			<div class="flex items-center gap-2">
				<Input
					bind:value={layer.name}
					placeholder={m.oncall_layer_name_placeholder()}
					class="max-w-56"
				/>
				<div class="flex-1"></div>
				<Button
					variant="ghost"
					size="icon"
					class="h-7 w-7"
					disabled={layerIndex === 0}
					onclick={() => moveLayer(layerIndex, -1)}
				>
					<ChevronUp class="h-4 w-4" />
				</Button>
				<Button
					variant="ghost"
					size="icon"
					class="h-7 w-7"
					disabled={layerIndex === layers.length - 1}
					onclick={() => moveLayer(layerIndex, 1)}
				>
					<ChevronDown class="h-4 w-4" />
				</Button>
				<Button
					variant="ghost"
					size="icon"
					class="h-7 w-7"
					title={m.oncall_remove_layer()}
					onclick={() => removeLayer(layerIndex)}
				>
					<Trash2 class="h-4 w-4" />
				</Button>
			</div>

			<div class="grid gap-3 sm:grid-cols-2 lg:grid-cols-4">
				<div class="space-y-1">
					<Label class="text-xs">{m.oncall_field_rotation()}</Label>
					<Select.Root
						type="single"
						value={layer.rotationType}
						onValueChange={(val) => {
							if (val) layer.rotationType = val as ScheduleLayer['rotationType'];
						}}
					>
						<Select.Trigger class="w-full">
							{rotationOptions.find((o) => o.value === layer.rotationType)?.label}
						</Select.Trigger>
						<Select.Content>
							{#each rotationOptions as option (option.value)}
								<Select.Item value={option.value}>{option.label}</Select.Item>
							{/each}
						</Select.Content>
					</Select.Root>
				</div>
				<div class="space-y-1">
					<Label class="text-xs">{m.oncall_field_handoff_time()}</Label>
					<TimePicker bind:value={layer.handoffTime} />
				</div>
				{#if layer.rotationType === 'weekly'}
					<div class="space-y-1">
						<Label class="text-xs">{m.oncall_field_handoff_day()}</Label>
						<Select.Root
							type="single"
							value={layer.handoffDay !== undefined ? String(layer.handoffDay) : undefined}
							onValueChange={(val) => {
								if (val) layer.handoffDay = Number(val);
							}}
						>
							<Select.Trigger class="w-full">{dayLabel(layer.handoffDay)}</Select.Trigger>
							<Select.Content>
								{#each dayOptions as option (option.value)}
									<Select.Item value={String(option.value)}>{option.label}</Select.Item>
								{/each}
							</Select.Content>
						</Select.Root>
					</div>
				{:else if layer.rotationType === 'custom'}
					<div class="space-y-1">
						<Label class="text-xs">{m.oncall_field_interval_days()}</Label>
						<Input type="number" min={1} bind:value={layer.intervalDays} />
					</div>
				{/if}
				<div class="space-y-1">
					<Label class="text-xs">{m.oncall_field_rotation_start()}</Label>
					<DatePicker bind:value={layer.rotationStart} />
				</div>
			</div>

			<div class="space-y-1">
				<Label class="text-xs">{m.oncall_field_members_order()}</Label>
				{#each layer.userIds as userId, memberIndex (memberIndex)}
					<div class="flex items-center gap-2">
						<span class="w-5 text-xs text-muted-foreground">{memberIndex + 1}.</span>
						<span class="flex-1 truncate text-sm">{memberLabel(userId)}</span>
						<Button
							variant="ghost"
							size="icon"
							class="h-6 w-6"
							disabled={memberIndex === 0}
							onclick={() => moveLayerMember(layer, memberIndex, -1)}
						>
							<ChevronUp class="h-3.5 w-3.5" />
						</Button>
						<Button
							variant="ghost"
							size="icon"
							class="h-6 w-6"
							disabled={memberIndex === layer.userIds.length - 1}
							onclick={() => moveLayerMember(layer, memberIndex, 1)}
						>
							<ChevronDown class="h-3.5 w-3.5" />
						</Button>
						<Button
							variant="ghost"
							size="icon"
							class="h-6 w-6"
							onclick={() => removeLayerMember(layer, memberIndex)}
						>
							<X class="h-3.5 w-3.5" />
						</Button>
					</div>
				{:else}
					<p class="text-xs text-muted-foreground">{m.oncall_layer_no_members()}</p>
				{/each}
				{#if members.filter((m) => !layer.userIds.includes(m.id)).length > 0}
					<Select.Root
						type="single"
						value={undefined}
						onValueChange={(val) => {
							if (val) addLayerMember(layer, Number(val));
						}}
					>
						<Select.Trigger class="w-64">{m.oncall_add_member_placeholder()}</Select.Trigger>
						<Select.Content>
							{#each members.filter((m) => !layer.userIds.includes(m.id)) as member (member.id)}
								<Select.Item value={String(member.id)}>
									{member.name || member.email}
								</Select.Item>
							{/each}
						</Select.Content>
					</Select.Root>
				{/if}
			</div>

			<div class="space-y-1">
				<Label class="text-xs">{m.oncall_field_restrictions()}</Label>
				{#each layer.restrictions as restriction, restrictionIndex (restrictionIndex)}
					<div class="flex flex-wrap items-center gap-2">
						<Select.Root
							type="single"
							value={restriction.type}
							onValueChange={(val) => {
								if (val) setRestrictionType(restriction, val as 'daily' | 'weekly');
							}}
						>
							<Select.Trigger class="w-28">
								{restriction.type === 'daily'
									? m.oncall_rotation_daily()
									: m.oncall_rotation_weekly()}
							</Select.Trigger>
							<Select.Content>
								<Select.Item value="daily">{m.oncall_rotation_daily()}</Select.Item>
								<Select.Item value="weekly">{m.oncall_rotation_weekly()}</Select.Item>
							</Select.Content>
						</Select.Root>
						{#if restriction.type === 'weekly'}
							<Select.Root
								type="single"
								value={restriction.startDay !== undefined
									? String(restriction.startDay)
									: undefined}
								onValueChange={(val) => {
									if (val) restriction.startDay = Number(val);
								}}
							>
								<Select.Trigger class="w-32">{dayLabel(restriction.startDay)}</Select.Trigger>
								<Select.Content>
									{#each dayOptions as option (option.value)}
										<Select.Item value={String(option.value)}>{option.label}</Select.Item>
									{/each}
								</Select.Content>
							</Select.Root>
						{/if}
						<TimePicker bind:value={restriction.startTime} class="w-32" />
						<span class="text-xs text-muted-foreground">{m.oncall_restriction_to()}</span>
						{#if restriction.type === 'weekly'}
							<Select.Root
								type="single"
								value={restriction.endDay !== undefined ? String(restriction.endDay) : undefined}
								onValueChange={(val) => {
									if (val) restriction.endDay = Number(val);
								}}
							>
								<Select.Trigger class="w-32">{dayLabel(restriction.endDay)}</Select.Trigger>
								<Select.Content>
									{#each dayOptions as option (option.value)}
										<Select.Item value={String(option.value)}>{option.label}</Select.Item>
									{/each}
								</Select.Content>
							</Select.Root>
						{/if}
						<TimePicker bind:value={restriction.endTime} class="w-32" />
						<Button
							variant="ghost"
							size="icon"
							class="h-6 w-6"
							onclick={() => removeRestriction(layer, restrictionIndex)}
						>
							<X class="h-3.5 w-3.5" />
						</Button>
					</div>
				{:else}
					<p class="text-xs text-muted-foreground">{m.oncall_no_restrictions()}</p>
				{/each}
				<Button variant="outline" size="sm" onclick={() => addRestriction(layer)}>
					<Plus class="mr-1 h-3 w-3" />
					{m.oncall_add_restriction()}
				</Button>
			</div>
		</div>
	{/each}

	<div class="flex items-center justify-between">
		<Button variant="outline" size="sm" onclick={addLayer}>
			<Plus class="mr-2 h-4 w-4" />
			{m.oncall_add_layer()}
		</Button>
		<div class="flex gap-2">
			<Button variant="outline" onclick={onCancel} disabled={loading}>{m.oncall_cancel()}</Button>
			<Button onclick={handleSave} disabled={loading}>
				<Check class="mr-2 h-4 w-4" />
				{loading ? m.oncall_updating() : m.oncall_update_schedule()}
			</Button>
		</div>
	</div>
</div>
