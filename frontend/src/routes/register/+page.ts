import { redirect } from '@sveltejs/kit';
import type { PageLoad } from './$types';

function cachedProjectCount(): number {
	try {
		const cached = JSON.parse(localStorage.getItem('PROJECTS_CACHE_V2') || '[]');
		return Array.isArray(cached) ? cached.length : 0;
	} catch {
		return 0;
	}
}

export const load: PageLoad = () => {
	const token = localStorage.getItem('AUTH_TOKEN');
	if (token) {
		throw redirect(302, cachedProjectCount() === 0 ? '/setup' : '/');
	}
	return {};
};
