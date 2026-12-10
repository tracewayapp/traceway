<script lang="ts">
	import * as Popover from '$lib/components/ui/popover';
	import { Clock } from '@lucide/svelte';
	import { resolveHref } from '$lib/utils/links';
	import { cn } from '$lib/utils.js';
	import * as m from '$lib/paraglide/messages';

	let {
		label,
		organizationZone,
		browserZone,
		settingsHref = null,
		announce = false
	}: {
		label: string;
		organizationZone: string;
		browserZone: string;
		settingsHref?: string | null;
		// Pulses when the chip appears because the notice was just closed, so the eye follows it here.
		announce?: boolean;
	} = $props();

	let open = $state(false);
</script>

<Popover.Root bind:open>
	<Popover.Trigger
		class={cn(
			'inline-flex h-7 items-center gap-1.5 rounded-full border-[1.5px] border-[#f59e0b] bg-[#f59e0b] pr-[9.5px] pl-2.5 text-xs leading-none font-semibold tracking-[0.03em] text-white transition-colors hover:border-[#e08e00] hover:bg-[#e08e00] dark:border-[#ffab01] dark:bg-transparent dark:text-foreground dark:hover:border-[#ffab01] dark:hover:bg-white/6',
			announce && 'motion-safe:animate-[timezone-chip-pulse_1.1s_ease-out_2]'
		)}
		title={m.shell_timezone_chip_title({ organizationZone })}
	>
		<Clock class="size-[13px] text-white dark:text-[#ffab01]" strokeWidth={2.25} />
		<!-- 1px below the geometric middle by design. -->
		<span class="translate-y-px">{label}</span>
	</Popover.Trigger>
	<Popover.Content align="end" class="text-sm">
		<div class="font-semibold">{m.shell_timezone_chip_title({ organizationZone })}</div>
		<p class="mt-1 text-muted-foreground">
			{m.shell_timezone_chip_body({ browserZone })}
		</p>
		{#if settingsHref}
			<a
				{...{ href: resolveHref(settingsHref) }}
				class="mt-3 inline-block font-medium text-primary hover:underline"
				onclick={() => (open = false)}>{m.shell_timezone_chip_change_settings()}</a
			>
		{/if}
	</Popover.Content>
</Popover.Root>

<style>
	@keyframes -global-timezone-chip-pulse {
		from {
			box-shadow: 0 0 0 0 rgb(255 171 1 / 60%);
		}
		to {
			box-shadow: 0 0 0 10px rgb(255 171 1 / 0%);
		}
	}
</style>
