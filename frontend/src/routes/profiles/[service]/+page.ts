import type { PageLoad } from './$types';

export const prerender = false;

export const load: PageLoad = ({ params, url }) => {
	return {
		service: params.service,
		type: url.searchParams.get('type'),
		preset: url.searchParams.get('preset') || null,
		from: url.searchParams.get('from') || null,
		to: url.searchParams.get('to') || null
	};
};
