import type { PageLoad } from './$types';

export const prerender = false;

export const load: PageLoad = ({ params, url }) => {
	return {
		sessionId: params.sessionId,
		preset: url.searchParams.get('preset') || null,
		from: url.searchParams.get('from') || null,
		to: url.searchParams.get('to') || null
	};
};
