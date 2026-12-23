<script lang="ts">
	import TimezoneChip from '$lib/components/traceway/timezone-chip.svelte';
	import type { TimezoneNotice } from '$lib/utils/timezone-notice';
	import * as m from '$lib/paraglide/messages';

	let {
		HelpSlot,
		timezone
	}: {
		HelpSlot: typeof import('$billing/header-slot.svelte').default | null;
		timezone: TimezoneNotice | null;
	} = $props();
</script>

{#if HelpSlot || timezone}
	<div
		data-testid="sidebar-utilities"
		class="flex items-center justify-between gap-1 group-data-[collapsible=icon]:flex-col"
	>
		{#if HelpSlot}
			<HelpSlot placement="sidebar" />
		{/if}
		{#if timezone}
			<TimezoneChip
				organizationZone={timezone.organizationZone}
				browserZone={timezone.browserZone}
				settingsHref={timezone.settingsHref}
				announce={timezone.announce}
				label={HelpSlot ? timezone.label : m.shell_timezone_times_in({ zone: timezone.label })}
				class={HelpSlot ? undefined : 'w-full'}
			/>
		{/if}
	</div>
{/if}
