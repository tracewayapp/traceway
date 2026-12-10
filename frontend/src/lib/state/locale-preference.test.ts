import { beforeEach, expect, it, vi } from 'vitest';

const api = vi.hoisted(() => ({ get: vi.fn(), put: vi.fn() }));
vi.mock('$lib/api', () => ({ api }));

const STORAGE_KEY = 'traceway_locale';

async function freshModule(token: string | null = 'token') {
	vi.resetModules();
	const { authState } = await import('./auth.svelte');
	authState.token = token;
	const locale = await import('./locale.svelte');
	return { authState, locale, ...(await import('./locale-preference.svelte')) };
}

beforeEach(() => {
	localStorage.clear();
	sessionStorage.clear();
	vi.restoreAllMocks();
	vi.spyOn(navigator, 'languages', 'get').mockReturnValue(['en-US']);
	api.get.mockReset();
	api.put.mockReset().mockResolvedValue({});
});

it('takes the language stored on the account and keeps a copy in this browser', async () => {
	const { locale, localePreference, loadLocalePreference } = await freshModule();
	api.get.mockResolvedValue({ language: { locale: 'zh-CN' } });
	await loadLocalePreference();
	expect(localePreference.choice).toBe('zh-CN');
	expect(locale.getCurrentLocale()).toBe('zh-CN');
	expect(localStorage.getItem(STORAGE_KEY)).toBe('zh-CN');
});

it('follows the browser when the account has no language', async () => {
	localStorage.setItem(STORAGE_KEY, 'en');
	vi.spyOn(navigator, 'languages', 'get').mockReturnValue(['zh-Hans-CN']);
	const { locale, localePreference, loadLocalePreference } = await freshModule();
	expect(locale.getCurrentLocale()).toBe('en');
	api.get.mockResolvedValue({ language: { locale: '' } });
	await loadLocalePreference();
	expect(localePreference.choice).toBe('');
	expect(locale.getCurrentLocale()).toBe('zh-CN');
	expect(localStorage.getItem(STORAGE_KEY)).toBeNull();
	expect(api.put).not.toHaveBeenCalled();
});

it('reads an unknown language from the server as the browser default', async () => {
	const { localePreference, loadLocalePreference, normalizeLocaleChoice } = await freshModule();
	expect(normalizeLocaleChoice('fr')).toBe('');
	expect(normalizeLocaleChoice(3)).toBe('');
	api.get.mockResolvedValue({ language: { locale: 'fr' } });
	await loadLocalePreference();
	expect(localePreference.choice).toBe('');
});

it('saves a language picked on the login page to an account that has none', async () => {
	const { authState, locale, localePreference, pickLocale, loadLocalePreference } =
		await freshModule(null);
	pickLocale('zh-CN');
	expect(locale.getCurrentLocale()).toBe('zh-CN');
	expect(api.put).not.toHaveBeenCalled();

	authState.token = 'token';
	api.get.mockResolvedValue({ language: { locale: '' } });
	await loadLocalePreference();
	expect(api.put).toHaveBeenCalledWith('/me/preferences/language', { locale: 'zh-CN' });
	expect(localePreference.choice).toBe('zh-CN');
	expect(locale.getCurrentLocale()).toBe('zh-CN');
});

it('keeps a pick from the login page across a reload of the tab', async () => {
	const first = await freshModule(null);
	first.pickLocale('zh-CN');
	const { loadLocalePreference } = await freshModule('token');
	api.get.mockResolvedValue({ language: { locale: '' } });
	await loadLocalePreference();
	expect(api.put).toHaveBeenCalledWith('/me/preferences/language', { locale: 'zh-CN' });
	expect(sessionStorage.getItem('traceway_locale_pick')).toBeNull();
});

it('lets the account language win over one picked on the login page', async () => {
	const { authState, locale, pickLocale, loadLocalePreference } = await freshModule(null);
	pickLocale('zh-CN');
	authState.token = 'token';
	api.get.mockResolvedValue({ language: { locale: 'en' } });
	await loadLocalePreference();
	expect(api.put).not.toHaveBeenCalled();
	expect(locale.getCurrentLocale()).toBe('en');
});

it('keeps a choice made while the account was loading', async () => {
	const { locale, loadLocalePreference, saveLocalePreference } = await freshModule();
	let answer!: (value: unknown) => void;
	api.get.mockReturnValue(new Promise((resolve) => (answer = resolve)));
	const loading = loadLocalePreference();
	await saveLocalePreference('zh-CN');
	answer({ language: { locale: 'en' } });
	await loading;
	expect(locale.getCurrentLocale()).toBe('zh-CN');
});

it('asks once per session, and again after a failure or for another account', async () => {
	vi.spyOn(console, 'error').mockImplementation(() => {});
	const { authState, loadLocalePreference } = await freshModule();
	api.get.mockRejectedValueOnce(new Error('offline'));
	await loadLocalePreference();
	api.get.mockResolvedValue({ language: { locale: 'en' } });
	await loadLocalePreference();
	await loadLocalePreference();
	expect(api.get).toHaveBeenCalledTimes(2);
	authState.token = 'someone else';
	await loadLocalePreference();
	expect(api.get).toHaveBeenCalledTimes(3);
});
