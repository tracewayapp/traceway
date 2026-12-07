import { redirect } from '@sveltejs/kit';
import type { PageLoad } from './$types';

export const prerender = false;

export const load: PageLoad = ({ params }) => {
	if (params.id === 'new') {
		throw redirect(301, '/monitors?tab=post-mortems');
	}
	return { id: params.id };
};
