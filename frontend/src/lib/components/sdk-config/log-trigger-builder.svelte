<script lang="ts">
	import * as Select from '$lib/components/ui/select';
	import { Button } from '$lib/components/ui/button';
	import { Input } from '$lib/components/ui/input';
	import { Label } from '$lib/components/ui/label';
	import { Checkbox } from '$lib/components/ui/checkbox';
	import { ScrollText } from '@lucide/svelte';
	import { logLineTrigger, type LogMatchOp, type SdkPlatform } from './sdk-config';
	import * as m from '$lib/paraglide/messages';

	interface Props {
		disabled?: boolean;
		/** The project's SDK: an app's capture goes on across screens, not pages. */
		platform?: SdkPlatform;
		onAdd: (trigger: Record<string, unknown>) => void;
	}

	let { disabled = false, platform = 'browser', onAdd }: Props = $props();

	const opLabels = $derived<Record<LogMatchOp, string>>({
		icontains: m.sdk_log_op_icontains(),
		glob: m.sdk_log_op_glob(),
		starts_with: m.sdk_log_op_starts_with()
	});
	const levelLabels = $derived<Record<string, string>>({
		'0': m.sdk_log_level_any(),
		'13': m.sdk_log_level_warn(),
		'17': m.sdk_log_level_error()
	});
	const lookbackLabels = $derived<Record<string, string>>({
		'60': m.sdk_lookback_60(),
		'300': m.sdk_lookback_300(),
		'600': m.sdk_lookback_600()
	});

	let text = $state('');
	let op = $state<LogMatchOp>('icontains');
	let level = $state('0');
	let count = $state('1');
	let periodSeconds = $state('60');
	let durationMinutes = $state('30');
	let lookback = $state('300');
	let replay = $state(true);
	let error = $state('');

	function add() {
		const n = Math.floor(Number(count));
		const period = Number(periodSeconds);
		const minutes = Number(durationMinutes);
		if (!text.trim()) {
			error = m.sdk_log_trigger_empty_error();
			return;
		}
		if (!(n >= 1 && n <= 1000) || !(minutes >= 1 && minutes <= 1440) || (n > 1 && !(period >= 1))) {
			error = m.sdk_log_trigger_range_error();
			return;
		}
		error = '';
		onAdd(
			logLineTrigger({
				text: text.trim(),
				op,
				minSeverity: Number(level),
				count: n,
				periodSeconds: period,
				durationMinutes: minutes,
				lookbackSeconds: Number(lookback),
				replay
			})
		);
		text = '';
	}
</script>

<div class="space-y-3 rounded-md border p-3">
	<div class="flex items-center gap-2 text-sm font-medium">
		<ScrollText class="h-4 w-4" />
		{m.sdk_log_trigger_title()}
	</div>
	<p class="text-xs text-muted-foreground">
		{platform === 'browser' ? m.sdk_log_trigger_desc_browser() : m.sdk_log_trigger_desc_app()}
	</p>
	<div class="grid gap-2 sm:grid-cols-[auto_1fr]">
		<Select.Root type="single" bind:value={op} {disabled}>
			<Select.Trigger class="w-48">{opLabels[op]}</Select.Trigger>
			<Select.Content>
				{#each Object.entries(opLabels) as [value, label] (value)}
					<Select.Item {value}>{label}</Select.Item>
				{/each}
			</Select.Content>
		</Select.Root>
		<Input
			placeholder={op === 'glob' ? m.sdk_log_placeholder_glob() : m.sdk_log_placeholder_text()}
			bind:value={text}
			{disabled}
		/>
	</div>
	<div class="flex flex-wrap items-center gap-2 text-sm">
		<Select.Root type="single" bind:value={level} {disabled}>
			<Select.Trigger class="w-40">{levelLabels[level]}</Select.Trigger>
			<Select.Content>
				{#each Object.entries(levelLabels) as [value, label] (value)}
					<Select.Item {value}>{label}</Select.Item>
				{/each}
			</Select.Content>
		</Select.Root>
		<Input class="w-20" type="number" min="1" max="1000" bind:value={count} {disabled} />
		<span class="text-muted-foreground">{m.sdk_log_times()}</span>
		{#if Number(count) > 1}
			<span class="text-muted-foreground">{m.sdk_log_within()}</span>
			<Input class="w-20" type="number" min="1" bind:value={periodSeconds} {disabled} />
			<span class="text-muted-foreground">{m.sdk_log_seconds_unit()}</span>
		{/if}
	</div>
	<div class="flex flex-wrap items-center gap-2 text-sm">
		<span class="text-muted-foreground">{m.sdk_log_capture_for()}</span>
		<Input class="w-20" type="number" min="1" max="1440" bind:value={durationMinutes} {disabled} />
		<span class="text-muted-foreground">{m.sdk_log_min_including()}</span>
		<Select.Root type="single" bind:value={lookback} {disabled}>
			<Select.Trigger class="w-40">{lookbackLabels[lookback]}</Select.Trigger>
			<Select.Content>
				{#each Object.entries(lookbackLabels) as [value, label] (value)}
					<Select.Item {value}>{label}</Select.Item>
				{/each}
			</Select.Content>
		</Select.Root>
		<Checkbox
			checked={replay}
			onCheckedChange={(checked) => (replay = checked === true)}
			{disabled}
			aria-label={m.sdk_record_session_replay()}
		/>
		<Label
			class="cursor-pointer font-normal"
			onclick={() => {
				if (!disabled) replay = !replay;
			}}>{m.sdk_log_with_replay()}</Label
		>
	</div>
	{#if error}
		<p class="text-xs text-destructive">{error}</p>
	{/if}
	<Button type="button" variant="outline" size="sm" onclick={add} {disabled}>
		{m.sdk_add_trigger()}
	</Button>
</div>
