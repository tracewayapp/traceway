import type { PageLoad } from './$types';

export const prerender = false;

export const load: PageLoad = ({ params, url }) => {
	return {
		traceName: params.traceName,
		traceId: params.traceId,
		recordedAt: url.searchParams.get('t')
	};
};
