import { normalizeBaseUrl, parseConnectionString } from './connection-string';
import { embedPage } from './dashboard-embed';

/**
 * Keeps an element out of the dashboard's own session replay. The browser SDK hands rrweb nothing but
 * `maskAllInputs`, which remote config can switch off, so rrweb's default block class is the one mechanism
 * that always applies: a blocked element is recorded as an empty box of the same size, without its text,
 * attributes, input values or children. Put it on every element that shows a credential.
 */
export const REPLAY_BLOCK_CLASS = 'rr-block';

/**
 * Browser, extension and link-scanner noise with no stack frame in the dashboard's code, ignored on top of the
 * SDK's DEFAULT_IGNORE_PATTERNS. The SDK matches each pattern against `type: message`.
 */
export const SELF_MONITORING_IGNORE_ERRORS: RegExp[] = [
	/ResizeObserver loop/,
	/^(\w+: )?Script error\.?$/,
	/window\.ethereum/,
	/The play\(\) request was interrupted/,
	// CefSharp's JavaScript binding error, rejected as a plain string by the headless Chrome that Microsoft's
	// Outlook / Defender Safe Links runs when it scans a link from an email, e.g. one to /login.
	/Object Not Found Matching Id:\d+, MethodName:\w+, ParamCount:\d+/
];

const UNMONITORED_PREFIXES = ['/status/', '/ack/', '/accept-invitation/'];
const UNMONITORED_PATHS = new Set([
	'/status',
	embedPage,
	'/reset-password',
	'/accept-invitation',
	'/auth/callback'
]);
const CREDENTIAL_IN_URL = /(^|[?&#])token=|\/accept-invitation\/|tw[kpw]_/i;

function carriesCredential(url: URL): boolean {
	let text = url.search + url.hash;
	// A returnTo parameter nests another URL, encoded once more per level.
	for (let depth = 0; depth < 4; depth++) {
		if (CREDENTIAL_IN_URL.test(text)) return true;
		let decoded: string;
		try {
			decoded = decodeURIComponent(text);
		} catch {
			return false;
		}
		if (decoded === text) return false;
		text = decoded;
	}
	return CREDENTIAL_IN_URL.test(text);
}

/**
 * Whether the dashboard may start reporting itself (errors, network spans, navigation and session replay) on
 * this URL. Public status pages and custom status domains are visited by the public, not by dashboard users,
 * and the pages that carry a credential in their URL (password reset, invitation, page acknowledgement, the
 * SSO callback) would put it into the recorded URLs.
 */
export function shouldMonitorUrl(url: URL, statusDomainSlug: string | null): boolean {
	if (statusDomainSlug !== null) return false;
	const path = url.pathname.replace(/\/+$/, '') || '/';
	if (UNMONITORED_PATHS.has(path) || UNMONITORED_PREFIXES.some((prefix) => path.startsWith(prefix)))
		return false;
	return !carriesCredential(url);
}

/**
 * The token and server the dashboard reports itself to, from the build's TRACEWAY_URL: any spelling of a connection
 * string the SDKs accept, or the same-origin form `<token>@/api/report`, which names no host and is resolved against
 * the page's origin because the SDK's `baseUrl` needs one. Null when it is neither.
 */
export function monitoringTarget(
	connection: string,
	origin: string
): { token: string; baseUrl: string } | null {
	const sameOrigin = /^([^@\s]+)@(\/(?!\/).*)$/.exec(connection.trim());
	if (!sameOrigin) return parseConnectionString(connection);
	const baseUrl = normalizeBaseUrl(origin + sameOrigin[2]);
	return baseUrl ? { token: sameOrigin[1], baseUrl } : null;
}
