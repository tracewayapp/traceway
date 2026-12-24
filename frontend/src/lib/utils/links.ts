import { base } from '$app/paths';

function splitHref(href: string): { pathname: string; suffix: string } {
	const suffixIndex = href.search(/[?#]/);
	if (suffixIndex === -1) return { pathname: href, suffix: '' };
	return { pathname: href.slice(0, suffixIndex), suffix: href.slice(suffixIndex) };
}

// Not resolve() from $app/paths: that reads its argument as a route id and
// throws on the literal brackets a concrete pathname can carry. Prefixing the
// base path is what a concrete href needs instead.
export function resolveHref(href: string): string {
	if (/^(?:https?:|mailto:|tel:|\/\/|#)/i.test(href)) return href;
	const { pathname, suffix } = splitHref(href);
	return base + (pathname || '/') + suffix;
}

export function hrefWithParams(
	path: string,
	params: Record<string, string | string[] | null | undefined>
): string {
	const query = new URLSearchParams();
	for (const [key, value] of Object.entries(params)) {
		for (const item of Array.isArray(value) ? value : [value]) if (item) query.append(key, item);
	}
	return query.size ? `${path}?${query}` : path;
}
