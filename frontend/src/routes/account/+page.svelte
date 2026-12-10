<script lang="ts">
	import { page } from '$app/state';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import PageTabs from '$lib/components/traceway/page-tabs.svelte';
	import { setTabParam } from '$lib/utils/url-params';
	import PersonalAccessTokens from './personal-access-tokens.svelte';
	import ContactMethods from './contact-methods.svelte';
	import NotificationRules from './notification-rules.svelte';
	import Preferences from './preferences.svelte';
	import * as m from '$lib/paraglide/messages';

	const TABS = $derived([
		{ value: 'tokens', label: m.account_tab_tokens() },
		{ value: 'contact-methods', label: m.account_tab_contact_methods() },
		{ value: 'notification-rules', label: m.account_tab_notification_rules() },
		{ value: 'preferences', label: m.account_tab_preferences() }
	]);

	const activeTab = $derived.by(() => {
		const tab = page.url.searchParams.get('tab') || 'tokens';
		return TABS.some((t) => t.value === tab) ? tab : 'tokens';
	});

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
	<PageHeader title={m.account_page_title()} />

	<PageTabs
		tabs={TABS}
		{activeTab}
		onTabChange={(tab) => setTabParam(tab)}
		actionLabel={newAction?.label}
		onAction={newAction?.onclick}
	/>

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
