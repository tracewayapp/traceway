import type { PageLoad } from './$types';

export const prerender = false;

export const load: PageLoad = ({ params, url }) => {
	return {
		id: params.id,
		preset: url.searchParams.get('preset'),
		from: url.searchParams.get('from'),
		to: url.searchParams.get('to')
	};
};
