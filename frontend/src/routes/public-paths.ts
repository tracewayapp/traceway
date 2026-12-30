import { embedPage } from '$lib/utils/dashboard-embed';
import { statusDomainSlug } from '$lib/status-domain';

const PUBLIC_PATHS = new Set([
	embedPage,
	'/login',
	'/register',
	'/auth/callback',
	'/finish-setup',
	'/forgot-password',
	'/reset-password',
	'/device',
	'/oauth/authorize'
]);

export function isPublicPath(pathname: string): boolean {
	return (
		statusDomainSlug !== null ||
		PUBLIC_PATHS.has(pathname) ||
		pathname.startsWith('/accept-invitation') ||
		pathname.startsWith('/ack/') ||
		pathname.startsWith('/status/')
	);
}
