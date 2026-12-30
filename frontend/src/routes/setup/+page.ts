import { redirect } from '@sveltejs/kit';
import { projectsState } from '$lib/state/projects.svelte';
import { authState } from '$lib/state/auth.svelte';
import { findPendingProposalOrganization, setupEntry } from './entry';
import type { PageLoad } from './$types';

// The setup flow is the onboarding of zero-project accounts. An account with projects comes here to mint a setup
// token or to decide a proposal: through ?mode=add or ?organizationId=<id> (the links the CLI and the skill give),
// or while one of its organizations has a proposal waiting. Any other visit goes to the dashboard, where new
// projects are added from the project dropdown.
export const load: PageLoad = async ({ url, parent }) => {
	if ((await parent()).accountUnavailable) return;
	if (!authState.isAuthenticated) {
		throw redirect(302, `/login?returnTo=${encodeURIComponent(url.pathname + url.search)}`);
	}
	const entry = setupEntry(url.searchParams, projectsState.projects.length);
	if (entry) return entry;

	const writable = authState.organizations.filter((o) => o.role !== 'readonly').map((o) => o.id);
	const pending = await findPendingProposalOrganization(writable);
	if (pending !== null) return { existingAccount: true, organizationId: pending };
	throw redirect(302, '/');
};
