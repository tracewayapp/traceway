<script lang="ts">
	import * as DropdownMenu from '$lib/components/ui/dropdown-menu';
	import { buttonVariants } from '$lib/components/ui/button';
	import { Globe, Check } from '@lucide/svelte';
	import { SUPPORTED_LOCALES, localeState } from '$lib/state/locale.svelte';
	import { pickLocale } from '$lib/state/locale-preference.svelte';
	import * as m from '$lib/paraglide/messages';
</script>

<DropdownMenu.Root>
	<DropdownMenu.Trigger
		class={buttonVariants({ variant: 'ghost', size: 'icon' })}
		title={m.language_switch_label()}
		aria-label={m.language_switch_label()}
	>
		<Globe class="h-5 w-5" />
	</DropdownMenu.Trigger>
	<DropdownMenu.Content align="end">
		{#each SUPPORTED_LOCALES as option (option.code)}
			<DropdownMenu.Item
				onclick={() => pickLocale(option.code)}
				class="flex items-center justify-between gap-4"
			>
				<span>{option.label}</span>
				{#if localeState.current === option.code}
					<Check class="h-4 w-4 text-primary" />
				{/if}
			</DropdownMenu.Item>
		{/each}
	</DropdownMenu.Content>
</DropdownMenu.Root>
