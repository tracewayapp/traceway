import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest';

describe('authState localStorage resilience', () => {
	beforeEach(() => {
		localStorage.clear();
		vi.resetModules();
	});

	afterEach(() => {
		localStorage.clear();
		vi.restoreAllMocks();
	});

	it('recovers with empty organizations when USER_ORGANIZATIONS has corrupted JSON', async () => {
		localStorage.setItem('USER_ORGANIZATIONS', '{not valid json');

		const { authState } = await import('./auth.svelte');

		expect(authState.organizations).toEqual([]);
		expect(authState.getRoleForOrganization(1)).toBeNull();
	}, 15_000);

	it('recovers with empty organizations when USER_ORGANIZATIONS is non-array JSON', async () => {
		localStorage.setItem('USER_ORGANIZATIONS', '{"id":1,"role":"owner"}');

		const { authState } = await import('./auth.svelte');

		expect(authState.organizations).toEqual([]);
		expect(authState.getRoleForOrganization(1)).toBeNull();
	});
});
