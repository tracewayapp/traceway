import { readdirSync, readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest';
import { changeLocale, getCurrentLocale, initLocale, matchBrowserLocale } from './locale.svelte';
import { getLocale } from '$lib/paraglide/runtime';
import * as m from '$lib/paraglide/messages';

function extractPlaceholders(message: string): string[] {
	const names = new Set<string>();
	for (const match of message.matchAll(/\{([a-zA-Z0-9_]+)\}/g)) {
		names.add(match[1]);
	}
	return [...names].sort();
}

describe('locale state', () => {
	beforeEach(() => {
		localStorage.clear();
		changeLocale('en');
		initLocale();
	});

	afterEach(() => {
		vi.restoreAllMocks();
	});

	it('defaults to English and updates document lang', () => {
		expect(getCurrentLocale()).toBe('en');
		expect(getLocale()).toBe('en');
		expect(document.documentElement.lang).toBe('en');
		expect(m.language_switch_label()).toBe('Switch language');
	});

	it('switches to zh-CN, persists to localStorage, and translates messages', () => {
		changeLocale('zh-CN');
		expect(getCurrentLocale()).toBe('zh-CN');
		expect(getLocale()).toBe('zh-CN');
		expect(document.documentElement.lang).toBe('zh-CN');
		expect(localStorage.getItem('traceway_locale')).toBe('zh-CN');
		expect(m.language_switch_label()).toBe('切换语言');
		expect(m.shell_logout()).toBe('退出登录');
	});

	it('keeps the message runtime consistent when localStorage throws', () => {
		const spy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
			throw new DOMException('QuotaExceededError');
		});
		try {
			changeLocale('zh-CN');
			expect(getCurrentLocale()).toBe('zh-CN');
			expect(getLocale()).toBe('zh-CN');
			expect(document.documentElement.lang).toBe('zh-CN');
			expect(m.shell_logout()).toBe('退出登录');
		} finally {
			spy.mockRestore();
		}
	});

	it('switches back to en', () => {
		changeLocale('zh-CN');
		changeLocale('en');
		expect(getCurrentLocale()).toBe('en');
		expect(getLocale()).toBe('en');
		expect(document.documentElement.lang).toBe('en');
		expect(m.shell_logout()).toBe('Logout');
	});

	it.each(['zh', 'zh-Hans', 'zh-Hans-CN', 'zh-SG', 'zh-CN'])(
		'maps browser language %s to zh-CN when no localStorage preference is stored',
		(tag) => {
			localStorage.clear();
			vi.spyOn(navigator, 'languages', 'get').mockReturnValue([tag]);
			initLocale();
			expect(getCurrentLocale()).toBe('zh-CN');
			expect(getLocale()).toBe('zh-CN');
			expect(document.documentElement.lang).toBe('zh-CN');
		}
	);

	it('respects browser language priority and keeps Traditional Chinese on en', () => {
		expect(matchBrowserLocale(['fr-FR', 'zh-Hans'])).toBe('zh-CN');
		expect(matchBrowserLocale(['en-GB', 'zh-CN'])).toBe('en');
		expect(matchBrowserLocale(['zh-TW', 'zh-HK', 'zh-MO', 'zh-Hant'])).toBeNull();
	});

	it('prefers stored localStorage locale over browser language', () => {
		localStorage.setItem('traceway_locale', 'en');
		vi.spyOn(navigator, 'languages', 'get').mockReturnValue(['zh-Hans-CN']);
		initLocale();
		expect(getCurrentLocale()).toBe('en');
	});
});

describe('message catalogs', () => {
	const messagesDir = join(dirname(fileURLToPath(import.meta.url)), '../../../messages');
	const localeFiles = readdirSync(messagesDir)
		.filter((file) => file.endsWith('.json'))
		.sort();

	function loadCatalog(file: string): Record<string, string> {
		const raw = JSON.parse(readFileSync(join(messagesDir, file), 'utf-8')) as Record<
			string,
			string
		>;
		delete raw.$schema;
		return raw;
	}

	it('keeps identical keys and placeholder parameters across all locales', () => {
		expect(localeFiles).toContain('en.json');
		expect(localeFiles.length).toBeGreaterThan(1);

		const baseCatalog = loadCatalog('en.json');
		const baseKeys = Object.keys(baseCatalog).sort();

		for (const file of localeFiles) {
			if (file === 'en.json') continue;
			const catalog = loadCatalog(file);
			const keys = Object.keys(catalog).sort();

			expect(keys, `${file} keys should match en.json`).toEqual(baseKeys);

			// Messages where a translation intentionally omits an English placeholder
			// (e.g. Chinese drops the measure-worded {noun} in "no records carry {label}").
			const allowedOmitted: Record<string, string[]> = {
				metrics_no_rows_carry_label: ['noun']
			};

			const placeholderMismatches: string[] = [];
			for (const key of baseKeys) {
				const expected = extractPlaceholders(baseCatalog[key]);
				const actual = extractPlaceholders(catalog[key]);
				const omitted = new Set(allowedOmitted[key] ?? []);
				const unexpected = actual.filter((p) => !expected.includes(p));
				const missing = expected.filter((p) => !actual.includes(p) && !omitted.has(p));
				if (unexpected.length > 0 || missing.length > 0) {
					placeholderMismatches.push(
						`${key}: expected {${expected.join(', ')}} got {${actual.join(', ')}}`
					);
				}
			}
			expect(placeholderMismatches, `${file} placeholders should match en.json`).toEqual([]);
		}
	});
});
