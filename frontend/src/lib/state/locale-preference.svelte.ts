import { api } from '$lib/api';
import type { Locale } from '$lib/paraglide/runtime';
import { authState } from './auth.svelte';
import {
	SUPPORTED_LOCALES,
	changeLocale,
	followBrowserLocale,
	readStoredLocale
} from './locale.svelte';

// The language a user chose for their account. '' follows the browser, which is also what a user who never
// chose one gets. This browser's localStorage keeps a copy, so a reload shows the language before the request
// answers, and keeps the pick of a signed-out visitor on the login and register pages.
export type LocaleChoice = Locale | '';

export function normalizeLocaleChoice(value: unknown): LocaleChoice {
	return SUPPORTED_LOCALES.some((option) => option.code === value) ? (value as Locale) : '';
}

export const localePreference = $state<{ choice: LocaleChoice }>({
	choice: readStoredLocale() ?? ''
});

let loadedFor: string | null = null;
let saves = 0;

// A language picked on the login or register page before the account was known. An account with no language
// of its own takes it, since the user just chose it. Kept for the tab, so a reload or an SSO redirect between
// the pick and the sign-in keeps it, while another account signing in on this browser later does not inherit it.
const PICK_KEY = 'traceway_locale_pick';

function readPick(): Locale | null {
	try {
		const pick = normalizeLocaleChoice(sessionStorage.getItem(PICK_KEY));
		return pick || null;
	} catch {
		return null;
	}
}

function writePick(pick: Locale | null) {
	try {
		if (pick) {
			sessionStorage.setItem(PICK_KEY, pick);
		} else {
			sessionStorage.removeItem(PICK_KEY);
		}
	} catch {
		// Without storage the pick lasts until the page reloads.
		memoryPick = pick;
		return;
	}
	memoryPick = null;
}

let memoryPick: Locale | null = null;

function apply(choice: LocaleChoice) {
	localePreference.choice = choice;
	if (choice) {
		changeLocale(choice);
	} else {
		followBrowserLocale();
	}
}

export async function saveLocalePreference(choice: LocaleChoice): Promise<void> {
	saves++;
	writePick(null);
	apply(choice);
	await api.put('/me/preferences/language', { locale: choice });
}

// The language switcher of the signed-out pages.
export function pickLocale(locale: Locale) {
	if (authState.isAuthenticated) {
		saveLocalePreference(locale).catch((e) => console.error(e));
		return;
	}
	writePick(locale);
	apply(locale);
}

// Once per session. Another account signing in on this browser loads its own.
export async function loadLocalePreference(): Promise<void> {
	const token = authState.token;
	if (!token || loadedFor === token) return;
	loadedFor = token;
	const savesBefore = saves;
	try {
		const response = (await api.get('/me/preferences')) as { language?: { locale?: unknown } };
		// A change applied while the request was on its way is newer than its answer.
		if (authState.token !== token || saves !== savesBefore) return;
		const stored = normalizeLocaleChoice(response?.language?.locale);
		const pick = readPick() ?? memoryPick;
		if (!stored && pick) {
			await saveLocalePreference(pick);
			return;
		}
		writePick(null);
		apply(stored);
	} catch (e) {
		console.error(e);
		if (loadedFor === token) loadedFor = null;
	}
}
