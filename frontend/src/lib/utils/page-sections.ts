import { redirect } from '@sveltejs/kit';

// Pages whose sections each have a URL and a sidebar link of their own. The first section is the page's
// bare path; ?tab= is how links from before the split name one.
const PAGE_SECTIONS = {
	'/monitors': ['monitors', 'status-pages', 'post-mortems'],
	'/notifications': ['channels', 'rules', 'history'],
	'/on-call': ['pages', 'overview', 'teams', 'schedules', 'policies'],
	'/ai-sre': ['setup', 'reports'],
	'/account': ['tokens', 'contact-methods', 'notification-rules', 'preferences']
} as const;

export type SectionedPath = keyof typeof PAGE_SECTIONS;

export function isPageSection(base: SectionedPath, section: string): boolean {
	return (PAGE_SECTIONS[base].slice(1) as readonly string[]).includes(section);
}

export function sectionHref(base: SectionedPath, section: string): string {
	return isPageSection(base, section) ? `${base}/${section}` : base;
}

export function legacyTabHref(base: SectionedPath, url: URL): string | null {
	const tab = url.searchParams.get('tab');
	if (tab === null) return null;
	const params = new URLSearchParams(url.searchParams);
	params.delete('tab');
	const query = params.toString();
	return sectionHref(base, tab) + (query ? `?${query}` : '');
}

export function redirectLegacyTab(base: SectionedPath, url: URL): void {
	const href = legacyTabHref(base, url);
	if (href) redirect(307, href);
}
