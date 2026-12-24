// Store suggestion preferences per user and project. Filter values belong in query history.
import type { FilterField } from './fields';

export type SuggestionMode = 'always' | 'search' | 'off';
export type SuggestionModes = Readonly<Partial<Record<string, SuggestionMode>>>;
export const attributesId = '@attributes';

export function suggestionKey(user: number | undefined, project: string | null) {
	return user && project
		? 'traceway:filter-suggestions:v1:' + JSON.stringify([user, project])
		: null;
}

// Logs aliases serviceName to service, which is the field name in Spans. Both share one preference.
export function suggestionId(field: FilterField) {
	return field.alias ?? field.key;
}

export function defaultMode(id: string): SuggestionMode {
	return id === 'traceId' || id === 'spanId' ? 'off' : 'always';
}

export function modeFor(modes: SuggestionModes, id: string): SuggestionMode {
	const mode = modes[id];
	return isMode(mode) ? mode : defaultMode(id);
}

export function canSuggest(mode: SuggestionMode, query: string) {
	return mode === 'always' || (mode === 'search' && [...query.trim()].length >= 3);
}

function isMode(value: unknown): value is SuggestionMode {
	return value === 'always' || value === 'search' || value === 'off';
}

export function readSuggestionModes(key: string | null): SuggestionModes {
	if (!key) return {};
	try {
		const raw = localStorage.getItem(key);
		if (!raw || raw === 'recommended') return {};
		// Earlier versions used a single mode for all sources, including dashboard fields.
		if (isMode(raw)) {
			const ids = [
				'service',
				'scope',
				'traceId',
				'spanId',
				attributesId,
				'server',
				'release',
				'os',
				'country'
			];
			return Object.fromEntries(ids.map((id) => [id, raw]));
		}
		const stored: unknown = JSON.parse(raw);
		if (stored && typeof stored === 'object' && !Array.isArray(stored)) {
			return Object.fromEntries(Object.entries(stored).filter(([, value]) => isMode(value)));
		}
	} catch {
		// Storage may be unavailable under the browser's privacy settings.
	}
	return {};
}

export function saveSuggestionModes(key: string | null, modes: SuggestionModes) {
	if (!key) return;
	try {
		const custom = Object.entries(modes).filter(([id, mode]) => mode !== defaultMode(id));
		if (custom.length) localStorage.setItem(key, JSON.stringify(Object.fromEntries(custom)));
		else localStorage.removeItem(key);
	} catch {
		// If storage is blocked, the choice still applies while this page is open.
	}
}
