import type { PageLoad } from './$types';
import { redirectLegacyTab } from '$lib/utils/page-sections';

export const prerender = false;

export const load: PageLoad = ({ url }) => {
	redirectLegacyTab('/notifications', url);
};
