<script lang="ts">
	import { page } from '$app/state';
	import { Button } from '$lib/components/ui/button';
	import { Plus } from '@lucide/svelte';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import PersonalAccessTokens from '../personal-access-tokens.svelte';
	import ContactMethods from '../contact-methods.svelte';
	import NotificationRules from '../notification-rules.svelte';
	import Preferences from '../preferences.svelte';
	import * as m from '$lib/paraglide/messages';

	const titles = $derived<Record<string, string>>({
		tokens: m.account_tab_tokens(),
		'contact-methods': m.account_tab_contact_methods(),
		'notification-rules': m.account_tab_notification_rules(),
		preferences: m.account_tab_preferences()
	});

	const activeTab = $derived(page.params.section ?? 'tokens');

	let methodsVersion = $state(0);
	let tokensSection = $state<PersonalAccessTokens>();
	let methodsSection = $state<ContactMethods>();

	const newAction = $derived.by(() => {
		if (activeTab === 'tokens') {
			return { label: m.account_new_token(), onclick: () => tokensSection?.openCreate() };
		}
		if (activeTab === 'contact-methods') {
			return { label: m.account_new_contact_method(), onclick: () => methodsSection?.openCreate() };
		}
		return undefined;
	});
</script>

<div class="space-y-4">
	<PageHeader title={titles[activeTab]}>
		{#snippet actions()}
			{#if newAction}
				<Button size="sm" variant="success" onclick={newAction.onclick}>
					<Plus class="mr-2 h-4 w-4" />
					{newAction.label}
				</Button>
			{/if}
		{/snippet}
	</PageHeader>

	{#if activeTab === 'tokens'}
		<PersonalAccessTokens bind:this={tokensSection} />
	{:else if activeTab === 'contact-methods'}
		<ContactMethods bind:this={methodsSection} onMethodsChanged={() => (methodsVersion += 1)} />
	{:else if activeTab === 'notification-rules'}
		{#key methodsVersion}
			<NotificationRules />
		{/key}
	{:else}
		<Preferences />
	{/if}
</div>
