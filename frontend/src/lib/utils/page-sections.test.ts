import { expect, it } from 'vitest';
import { isPageSection, legacyTabHref } from './page-sections';

const href = (base: Parameters<typeof legacyTabHref>[0], search: string) =>
	legacyTabHref(base, new URL(`https://traceway.test${base}${search}`));

it('sends an old tab link to the section and keeps the other parameters', () => {
	expect(href('/notifications', '?tab=history&preset=7d&projectId=p')).toBe(
		'/notifications/history?preset=7d&projectId=p'
	);
	expect(href('/on-call', '?tab=pages&page=12')).toBe('/on-call?page=12');
	expect(href('/ai-sre', '?tab=reports&organizationId=7')).toBe('/ai-sre/reports?organizationId=7');
	expect(href('/monitors', '?tab=nope')).toBe('/monitors');
});

it('leaves a link without a tab alone', () => {
	expect(href('/account', '?projectId=p')).toBeNull();
});

it('keeps the first section on the bare path', () => {
	expect(isPageSection('/monitors', 'status-pages')).toBe(true);
	expect(isPageSection('/monitors', 'monitors')).toBe(false);
	expect(isPageSection('/monitors', '12')).toBe(false);
});
