import type { PageLoad } from './$types';

export const prerender = false;

export const load: PageLoad = ({ params, url }) => {
	return {
		endpoint: params.endpoint,
		endpointId: params.endpointId,
		recordedAt: url.searchParams.get('t'),
		preset: url.searchParams.get('preset') || null,
		from: url.searchParams.get('from') || null,
		to: url.searchParams.get('to') || null
	};
};
