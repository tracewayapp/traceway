import { describe, it, expect, beforeEach, afterEach } from 'vitest';
import { load } from './+page';

describe('register +page load', () => {
	beforeEach(() => {
		localStorage.clear();
	});

	afterEach(() => {
		localStorage.clear();
	});

	it('redirects to /setup when PROJECTS_CACHE_V2 has corrupted JSON', () => {
		localStorage.setItem('AUTH_TOKEN', 'tok');
		localStorage.setItem('PROJECTS_CACHE_V2', '{bad json');

		expect(() => load({} as never)).toThrowError(
			expect.objectContaining({ status: 302, location: '/setup' })
		);
	});

	it('redirects to /setup when PROJECTS_CACHE_V2 is non-array JSON', () => {
		localStorage.setItem('AUTH_TOKEN', 'tok');
		localStorage.setItem('PROJECTS_CACHE_V2', '{"id":"p1"}');

		expect(() => load({} as never)).toThrowError(
			expect.objectContaining({ status: 302, location: '/setup' })
		);
	});

	it('redirects to / when PROJECTS_CACHE_V2 is a non-empty array', () => {
		localStorage.setItem('AUTH_TOKEN', 'tok');
		localStorage.setItem('PROJECTS_CACHE_V2', '[{"id":"p1"}]');

		expect(() => load({} as never)).toThrowError(
			expect.objectContaining({ status: 302, location: '/' })
		);
	});
});
