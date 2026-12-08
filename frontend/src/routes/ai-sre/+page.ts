import { error, redirect } from '@sveltejs/kit';
import { authState } from '$lib/state/auth.svelte';
import type { PageLoad } from './$types';

// Every member may open it: the Slack bot sends members here to link their Slack account.
// The page is Cloud's: the open-source build resolves the slot to null, and the route is
// the ordinary 404 page.
export const load: PageLoad = async ({ url }) => {
	if (!authState.isAuthenticated) {
		throw redirect(302, `/login?returnTo=${encodeURIComponent(url.pathname + url.search)}`);
	}
	const slot = await import('$billing/ai-sre-page.svelte').catch(() => null);
	if (!slot?.default) throw error(404, 'Not Found');
};
