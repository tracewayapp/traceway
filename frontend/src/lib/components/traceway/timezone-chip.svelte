<script lang="ts">
	import * as Popover from '$lib/components/ui/popover';
	import { IsMobile } from '$lib/hooks/is-mobile.svelte.js';
	import { Clock } from '@lucide/svelte';
	import { resolveHref } from '$lib/utils/links';
	import { cn } from '$lib/utils.js';
	import * as m from '$lib/paraglide/messages';

	let {
		label,
		organizationZone,
		browserZone,
		settingsHref = null,
		announce = false,
		class: className
	}: {
		label: string;
		organizationZone: string;
		browserZone: string;
		settingsHref?: string | null;
		// Pulses when the chip appears because the notice was just closed, so the eye follows it here.
		announce?: boolean;
		class?: string;
	} = $props();

	let open = $state(false);
	const phone = new IsMobile();
</script>

<Popover.Root bind:open>
	<Popover.Trigger
		class={cn(
			'flex h-8 items-center gap-2 rounded-md px-2 text-sm text-sidebar-foreground transition-colors outline-none group-data-[collapsible=icon]:size-9 group-data-[collapsible=icon]:justify-center group-data-[collapsible=icon]:px-0 hover:bg-foreground/5 focus-visible:ring-2 focus-visible:ring-sidebar-ring data-[state=open]:bg-foreground/5 dark:hover:bg-white/8',
			className,
			announce && 'motion-safe:animate-[timezone-chip-pulse_1.1s_ease-out_2]'
		)}
		title={m.shell_timezone_chip_title({ organizationZone })}
	>
		<Clock class="size-4 shrink-0 text-amber-600 dark:text-[#ffab01]" />
		<span class="truncate group-data-[collapsible=icon]:hidden">{label}</span>
	</Popover.Trigger>
	<Popover.Content side={phone.current ? 'top' : 'right'} align="end" class="text-sm">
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
