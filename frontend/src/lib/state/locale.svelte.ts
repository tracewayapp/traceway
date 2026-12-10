import {
	getLocale,
	setLocale,
	overwriteGetLocale,
	locales,
	localStorageKey,
	type Locale
} from '$lib/paraglide/runtime';

export interface LocaleOption {
	code: Locale;
	label: string;
	shortLabel: string;
}

export const SUPPORTED_LOCALES: readonly LocaleOption[] = [
	{ code: 'en', label: 'English', shortLabel: 'EN' },
	{ code: 'zh-CN', label: '简体中文', shortLabel: '中文' }
];

const readDefaultLocale = getLocale;

export function matchBrowserLocale(languages: readonly string[]): Locale | null {
	for (const raw of languages) {
		const tag = raw.trim().toLowerCase().replace(/_/g, '-');
		if (!tag) continue;
		if (tag === 'en' || tag.startsWith('en-')) return 'en';
		if (
			tag === 'zh' ||
			tag === 'zh-cn' ||
			tag === 'zh-sg' ||
			tag === 'zh-hans' ||
			tag.startsWith('zh-hans-')
		) {
			return 'zh-CN';
		}
	}
	return null;
}

function readStoredLocale(): Locale | null {
	try {
		if (typeof localStorage === 'undefined') return null;
		const stored = localStorage.getItem(localStorageKey);
		if (stored && (locales as readonly string[]).includes(stored)) {
			return stored as Locale;
		}
	} catch {
		// Storage access may fail in restricted contexts.
	}
	return null;
}

function resolveInitialLocale(): Locale {
	const stored = readStoredLocale();
	if (stored) return stored;

	if (typeof navigator !== 'undefined') {
		const browserLanguages =
			navigator.languages && navigator.languages.length > 0
				? navigator.languages
				: navigator.language
					? [navigator.language]
					: [];
		const matched = matchBrowserLocale(browserLanguages);
		if (matched) return matched;
	}

	try {
		return readDefaultLocale();
	} catch {
		return 'en';
	}
}

export const localeState = $state<{ current: Locale }>({
	current: resolveInitialLocale()
});

overwriteGetLocale(() => localeState.current);

function applyDocumentLang(locale: Locale) {
	if (typeof document !== 'undefined') {
		document.documentElement.lang = locale;
	}
}

export function initLocale() {
	const current = resolveInitialLocale();
	localeState.current = current;
	applyDocumentLang(current);
}

export function changeLocale(next: Locale) {
	if (!locales.includes(next) || next === localeState.current) return;
	localeState.current = next;
	applyDocumentLang(next);
	try {
		setLocale(next, { reload: false });
	} catch {
		// Persistence is best-effort; localeState remains the active source of truth.
	}
}

export function getCurrentLocale(): Locale {
	return localeState.current;
}
