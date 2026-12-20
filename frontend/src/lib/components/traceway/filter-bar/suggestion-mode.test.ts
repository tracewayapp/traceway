// Независимость источников подсказок, настройки проекта и переход с прежнего общего режима.
import { expect, it } from 'vitest';
import {
	attributesId,
	canSuggest,
	modeFor,
	readSuggestionModes,
	saveSuggestionModes,
	suggestionId,
	suggestionKey
} from './suggestion-mode';

it.each(['traceId', 'spanId'])('disables %s by default but supports an explicit override', (id) => {
	expect(modeFor({}, id)).toBe('off');
	expect(modeFor({ [id]: 'always' }, id)).toBe('always');
	expect(modeFor({ [attributesId]: 'search' }, id)).toBe('off');
});

it.each(['service', 'scope', attributesId, 'release', 'server', 'country', 'os'])(
	'offers %s immediately by default',
	(id) => {
		expect(modeFor({}, id)).toBe('always');
		expect(modeFor({ [id]: 'off' }, id)).toBe('off');
	}
);

it('uses the same preference for Service in both Logs and Spans', () => {
	const logs = suggestionId({
		kind: 'text',
		key: 'serviceName',
		label: 'Service',
		alias: 'service'
	});
	const spans = suggestionId({ kind: 'select', key: 'service', label: '服务', options: [] });
	expect(logs).toEqual(spans);
	expect(modeFor({ [logs]: 'search' }, spans)).toBe('search');
});

it('counts trimmed Unicode characters only in search mode', () => {
	expect(canSuggest('search', ' 🧡🧡 ')).toBe(false);
	expect(canSuggest('search', 'абв')).toBe(true);
	expect(canSuggest('always', '')).toBe(true);
	expect(canSuggest('off', 'abc')).toBe(false);
});

it('stores only changes, isolated by account and project, and clears them on reset', () => {
	const k = suggestionKey(1, 'project')!;
	expect(suggestionKey(undefined, 'project')).toBeNull();
	expect(suggestionKey(1, null)).toBeNull();
	saveSuggestionModes(k, {
		traceId: 'always',
		spanId: 'off',
		service: 'always',
		scope: 'search',
		[attributesId]: 'off'
	});
	expect(readSuggestionModes(k)).toEqual({
		traceId: 'always',
		scope: 'search',
		[attributesId]: 'off'
	});
	expect(readSuggestionModes(suggestionKey(2, 'project'))).toEqual({});
	expect(readSuggestionModes(suggestionKey(1, 'other'))).toEqual({});
	saveSuggestionModes(k, { traceId: 'off', scope: 'always' });
	expect(localStorage.getItem(k)).toBeNull();
});

it('recovers the old mode and ignores corrupt preferences', () => {
	const k = suggestionKey(1, 'project')!;
	localStorage.setItem(k, 'off');
	expect(readSuggestionModes(k)).toMatchObject({
		service: 'off',
		scope: 'off',
		[attributesId]: 'off'
	});
	localStorage.setItem(k, '{"service":"bad","traceId":"search"}');
	expect(readSuggestionModes(k)).toEqual({ traceId: 'search' });
	localStorage.setItem(k, '{bad data');
	expect(readSuggestionModes(k)).toEqual({});
	localStorage.removeItem(k);
});
