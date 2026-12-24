import { redirect } from '@sveltejs/kit';
import type { PageLoad } from './$types';

export const prerender = false;

export const load: PageLoad = ({ params, url }) => {
	// The runners page was removed (runners are operator infra); without this it would match [checkId].
	if (params.checkId === 'runners') {
		throw redirect(301, '/monitors');
	}
	return {
		checkId: params.checkId,
		preset: url.searchParams.get('preset'),
		from: url.searchParams.get('from'),
		to: url.searchParams.get('to')
	};
};
