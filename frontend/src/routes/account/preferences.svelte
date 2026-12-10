<script lang="ts">
	import * as Select from '$lib/components/ui/select';
	import { Label } from '$lib/components/ui/label';
	import { toast } from 'svelte-sonner';
	import { SUPPORTED_LOCALES, browserLocale } from '$lib/state/locale.svelte';
	import {
		localePreference,
		normalizeLocaleChoice,
		saveLocalePreference
	} from '$lib/state/locale-preference.svelte';
	import { getErrorMessage } from '$lib/utils/errors';
	import * as m from '$lib/paraglide/messages';

	// Select items need a non-empty value; the stored choice for the browser's language is ''.
	const BROWSER = 'browser';

	function localeLabel(code: string): string {
		return SUPPORTED_LOCALES.find((option) => option.code === code)?.label ?? code;
	}

	const browserDefaultLabel = $derived(
		m.account_language_browser_default({ language: localeLabel(browserLocale()) })
	);

	async function onChange(value: string) {
		const choice = normalizeLocaleChoice(value === BROWSER ? '' : value);
		if (choice === localePreference.choice) return;
		try {
			await saveLocalePreference(choice);
			toast.success(m.account_language_saved(), { position: 'top-center' });
		} catch (e) {
			toast.error(getErrorMessage(e) || m.account_language_save_failed(), {
				position: 'top-center'
			});
		}
	}
</script>

<div class="max-w-md space-y-2">
	<Label for="account-language">{m.account_language_label()}</Label>
	<Select.Root
		type="single"
		value={localePreference.choice || BROWSER}
		onValueChange={(value) => value && onChange(value)}
	>
		<Select.Trigger id="account-language" class="w-full">
			{localePreference.choice ? localeLabel(localePreference.choice) : browserDefaultLabel}
		</Select.Trigger>
		<Select.Content>
			<Select.Item value={BROWSER}>{browserDefaultLabel}</Select.Item>
			{#each SUPPORTED_LOCALES as option (option.code)}
				<Select.Item value={option.code}>{option.label}</Select.Item>
			{/each}
		</Select.Content>
	</Select.Root>
	<p class="text-sm text-muted-foreground">{m.account_language_hint()}</p>
</div>
