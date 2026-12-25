import { error, redirect } from '@sveltejs/kit';
import { authState } from '$lib/state/auth.svelte';
import { redirectLegacyTab } from '$lib/utils/page-sections';
import type { PageLoad } from './$types';

// The extension's page (Traceway Cloud's AI SRE), open to every signed-in member: the page
// decides what each one sees. The open-source build resolves the module to null, and the
// route is the ordinary 404 page.
export const load: PageLoad = async ({ url }) => {
	if (!authState.isAuthenticated) {
		throw redirect(302, `/login?returnTo=${encodeURIComponent(url.pathname + url.search)}`);
	}
	redirectLegacyTab('/ai-sre', url);
	const slot = await import('$billing/ai-sre-page.svelte').catch(() => null);
	if (!slot?.default) throw error(404, 'Not Found');
};
