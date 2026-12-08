import type { PageLoad } from './$types';

export const prerender = false;

export const load: PageLoad = ({ params, url }) => {
	return {
		traceId: params.traceId.toLowerCase(),
		at: url.searchParams.get('at'),
		spanId: url.searchParams.get('span')
	};
};
