import { onMount, untrack } from 'svelte';
import { organizationContext } from '$lib/state/organization-context.svelte';

// Loads a page of the organization level: `load` on the first organization and after every switch to another one,
// `restore` when Back or Forward changed the URL under the page.
export function onOrganizationPage(load: () => void, restore: () => void) {
	let shown: number | null = null;
	$effect(() => {
		const organizationId = organizationContext.organizationId;
		if (organizationId === null || organizationId === shown) return;
		shown = organizationId;
		untrack(load);
	});
	onMount(() => {
		const path = window.location.pathname;
		const onPopState = () => {
			if (window.location.pathname === path) restore();
		};
		window.addEventListener('popstate', onPopState);
		return () => window.removeEventListener('popstate', onPopState);
	});
}
