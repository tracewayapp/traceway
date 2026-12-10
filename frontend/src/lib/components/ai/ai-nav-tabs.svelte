<script lang="ts">
	import PageTabs from '$lib/components/traceway/page-tabs.svelte';
	import { resolve } from '$app/paths';
	import { addStickyParamsToHref, gotoHref } from '$lib/utils/navigation';
	import * as m from '$lib/paraglide/messages';

	type Props = {
		active: 'traces' | 'conversations' | 'users';
	};

	let { active }: Props = $props();

	const tabs = $derived([
		{ value: 'traces', label: m.ai_tab_traces(), href: resolve('/ai-traces') },
		{
			value: 'conversations',
			label: m.ai_tab_conversations(),
			href: resolve('/ai-traces/conversations')
		},
		{ value: 'users', label: m.ai_tab_users(), href: resolve('/ai-traces/users') }
	]);

	function onTabChange(value: string) {
		const tab = tabs.find((t) => t.value === value);
		if (!tab || tab.value === active) return;
		gotoHref(addStickyParamsToHref(tab.href, 'preset', 'from', 'to'));
	}
</script>

<PageTabs {tabs} activeTab={active} {onTabChange} />
