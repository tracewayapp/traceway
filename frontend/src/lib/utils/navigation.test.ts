import { describe, expect, it, vi } from 'vitest';

const goto = vi.hoisted(() => vi.fn());
vi.mock('$app/navigation', () => ({ goto }));

import {
	accessibleReturnPath,
	authenticatedLandingPath,
	defaultAuthenticatedPath
} from './landing';
import { gotoHref } from './navigation';

describe('gotoHref', () => {
	it('navigates to a bracketed path instead of throwing', async () => {
		await gotoHref('/a[b]c?returnTo=1', { replaceState: true });

		expect(goto).toHaveBeenCalledWith('/a[b]c?returnTo=1', { replaceState: true });
	});
});

describe('defaultAuthenticatedPath', () => {
	it('opens the first organization when it has multiple projects', () => {
		expect(
			defaultAuthenticatedPath(
				[{ id: 10 }, { id: 20 }],
				[
					{ id: 'other', organizationId: 20 },
					{ id: 'first-a', organizationId: 10 },
					{ id: 'first-b', organizationId: 10 }
				]
			)
		).toBe('/organization?organizationId=10');
	});

	it('opens the project directly when the first organization has one project', () => {
		expect(
			defaultAuthenticatedPath(
				[{ id: 10 }, { id: 20 }],
				[
					{ id: 'other', organizationId: 20 },
					{ id: 'only', organizationId: 10 }
				]
			)
		).toBe('/?projectId=only');
	});

	it('falls back to the first available project, then setup', () => {
		expect(defaultAuthenticatedPath([{ id: 10 }], [{ id: 'other', organizationId: 20 }])).toBe(
			'/?projectId=other'
		);
		expect(defaultAuthenticatedPath([], [])).toBe('/setup');
	});

	it('skips an empty organization when a later membership has projects', () => {
		expect(
			defaultAuthenticatedPath(
				[{ id: 10 }, { id: 20 }],
				[
					{ id: 'second-a', organizationId: 20 },
					{ id: 'second-b', organizationId: 20 }
				]
			)
		).toBe('/organization?organizationId=20');
	});
});

describe('authenticatedLandingPath', () => {
	it('uses the default destination for an absent or root return path', () => {
		const organizations = [{ id: 10 }];
		const projects = [
			{ id: 'one', organizationId: 10 },
			{ id: 'two', organizationId: 10 }
		];

		expect(authenticatedLandingPath(null, organizations, projects)).toBe(
			'/organization?organizationId=10'
		);
		expect(authenticatedLandingPath('/', organizations, projects)).toBe(
			'/organization?organizationId=10'
		);
	});

	it('preserves a safe explicit destination', () => {
		expect(
			authenticatedLandingPath(
				'/issues?projectId=one',
				[{ id: 10 }],
				[{ id: 'one', organizationId: 10 }]
			)
		).toBe('/issues?projectId=one');
	});

	it('uses the account landing page for an inaccessible project', () => {
		const path = '/issues?projectId=previous&preset=24h';
		expect(authenticatedLandingPath(path, [{ id: 10 }], [{ id: 'mine', organizationId: 10 }])).toBe(
			'/?projectId=mine'
		);
		expect(authenticatedLandingPath(path, [], [])).toBe('/setup');
	});

	it('discards an inaccessible SSO return path before first-project setup', () => {
		expect(accessibleReturnPath('/issues?projectId=previous', [])).toBe('/');
		expect(accessibleReturnPath('/device?user_code=1234', [])).toBe('/device?user_code=1234');
	});

	it('rejects return paths that leave the dashboard', () => {
		for (const path of [
			'//evil.example.com',
			'/\\evil.example.com',
			'/%2F/evil.example.com',
			'/%5Cevil.example.com',
			'/.//evil.example.com',
			'/\t/evil.example.com',
			'https://evil.example.com/',
			'issues',
			'/%E0%A4%A'
		])
			expect(accessibleReturnPath(path, []), path).toBe('/');
	});

	it('keeps escaped query values and matches project ids regardless of case', () => {
		const projects = [{ id: '0a1b2c3d-0000-4000-8000-000000000001', organizationId: 10 }];
		expect(accessibleReturnPath('/logs?search=a%26b', projects)).toBe('/logs?search=a%26b');
		expect(
			accessibleReturnPath(
				'/issues?projectId=0A1B2C3D-0000-4000-8000-000000000001&search=a%26b',
				projects
			)
		).toBe('/issues?projectId=0a1b2c3d-0000-4000-8000-000000000001&search=a%26b');
	});

	it('lands a multi-project account on its organization for a stale return link', () => {
		expect(
			authenticatedLandingPath(
				'/issues?projectId=previous',
				[{ id: 20 }],
				[
					{ id: 'api', organizationId: 20 },
					{ id: 'web', organizationId: 20 }
				]
			)
		).toBe('/organization?organizationId=20');
	});

	it('preserves a device approval link without a project', () => {
		expect(authenticatedLandingPath('/device?user_code=1234', [], [])).toBe(
			'/device?user_code=1234'
		);
	});
});
