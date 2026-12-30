import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

const get = vi.hoisted(() => vi.fn());
vi.mock('$lib/api', () => ({ api: { get } }));
vi.mock('$lib/paraglide/messages', () => ({}));

const project = { id: 'p1', name: 'API', framework: 'opentelemetry', organizationId: 1 };
const org = { id: 1, name: 'Team', timezone: 'UTC', role: 'owner' };
const bundle = {
	user: { id: 1, name: 'Owner', email: 'owner@example.test' },
	projects: [project, { ...project, id: 'p2' }],
	organizations: [org]
};

beforeEach(() => {
	vi.resetModules();
	localStorage.setItem('AUTH_TOKEN', 'tok');
	localStorage.setItem('USER_ORGANIZATIONS', JSON.stringify(bundle.organizations));
	localStorage.setItem('PROJECTS_CACHE_V2', JSON.stringify(bundle.projects));
	get.mockResolvedValue(bundle);
});

afterEach(() => {
	localStorage.clear();
	get.mockReset();
});

async function visit(path: string) {
	const url = new URL(path, 'http://localhost');
	const { load } = await import('./+layout');
	let layout: ReturnType<typeof load>;
	return { url, parent: async () => (layout ??= load({ url } as Parameters<typeof load>[0])) };
}

describe('account cache recovery before routing', () => {
	it.each(['{bad', '{}', '[]', '[null]', JSON.stringify([project, {}])])(
		'restores projects before redirecting from /register with cache %s',
		async (raw) => {
			localStorage.setItem('PROJECTS_CACHE_V2', raw);
			const { load } = await import('./register/+page');
			const event = await visit('/register');
			await expect(load(event as Parameters<typeof load>[0])).rejects.toMatchObject({
				status: 302,
				location: '/'
			});
			expect(get).toHaveBeenCalledExactlyOnceWith('/me/login-bundle');
			expect(JSON.parse(localStorage.getItem('PROJECTS_CACHE_V2')!)).toEqual(bundle.projects);
		}
	);

	it('restores a missing project list without losing a requested project', async () => {
		localStorage.removeItem('PROJECTS_CACHE_V2');
		const event = await visit('/issues?projectId=p2');
		await event.parent();
		const { projectsState } = await import('$lib/state/projects.svelte');
		expect(projectsState.currentProject?.id).toBe('p2');
		expect(projectsState.loaded).toBe(true);
	});

	it.each(['{bad', '{}', '[null]', JSON.stringify([org, { ...org, role: 42 }])])(
		'recovers memberships before checking settings access with cache %s',
		async (raw) => {
			localStorage.setItem('USER_ORGANIZATIONS', raw);
			const { load } = await import('./settings/+page');
			const event = await visit('/settings?organizationId=1');
			await expect(load(event as Parameters<typeof load>[0])).resolves.toEqual({});
			const { authState } = await import('$lib/state/auth.svelte');
			expect(authState.canManageOrganization(1)).toBe(true);
			expect(authState.user).toEqual(bundle.user);
			expect(JSON.parse(localStorage.getItem('USER_ORGANIZATIONS')!)).toEqual([org]);
			expect(get).toHaveBeenCalledExactlyOnceWith('/me/login-bundle');
		}
	);

	it('sends an existing account away from plain /setup after recovery', async () => {
		localStorage.removeItem('PROJECTS_CACHE_V2');
		get.mockResolvedValueOnce(bundle).mockResolvedValueOnce({ draft: null });
		const { load } = await import('./setup/+page');
		const event = await visit('/setup');
		await expect(load(event as Parameters<typeof load>[0])).rejects.toMatchObject({
			location: '/'
		});
		expect(get).toHaveBeenLastCalledWith('/setup/drafts?organizationId=1');
	});

	it('allows onboarding once the server confirms the account has no projects', async () => {
		localStorage.removeItem('PROJECTS_CACHE_V2');
		get.mockResolvedValue({ ...bundle, projects: [] });
		const { load } = await import('./register/+page');
		const event = await visit('/register');
		await expect(load(event as Parameters<typeof load>[0])).rejects.toMatchObject({
			location: '/setup'
		});
		await (await visit('/setup')).parent();
		expect(get).toHaveBeenCalledTimes(1);
	});

	it('checks restored memberships before leaving an existing user on finish-setup', async () => {
		localStorage.removeItem('USER_ORGANIZATIONS');
		const { load } = await import('./finish-setup/+page');
		const event = await visit('/finish-setup');
		await expect(load(event as Parameters<typeof load>[0])).rejects.toMatchObject({
			location: '/'
		});
	});

	it('keeps finish-setup available for an SSO user without memberships', async () => {
		localStorage.removeItem('USER_ORGANIZATIONS');
		get.mockResolvedValue({ ...bundle, projects: [], organizations: null });
		const { load } = await import('./finish-setup/+page');
		const event = await visit('/finish-setup');
		await expect(load(event as Parameters<typeof load>[0])).resolves.toEqual({});
		expect(get).toHaveBeenCalledExactlyOnceWith('/me/login-bundle');
	});

	it('lets the user retry a failed recovery without entering onboarding', async () => {
		localStorage.removeItem('PROJECTS_CACHE_V2');
		get.mockRejectedValueOnce(new Error('offline'));
		const { load } = await import('./setup/+page');
		const event = await visit('/setup');
		await expect(event.parent()).resolves.toMatchObject({ accountUnavailable: true });
		await expect(load(event as Parameters<typeof load>[0])).resolves.toBeUndefined();
		const retry = await visit('/setup?mode=add');
		await expect(load(retry as Parameters<typeof load>[0])).resolves.toMatchObject({
			existingAccount: true
		});
		expect(get).toHaveBeenCalledTimes(2);
	});

	it('rejects a malformed login bundle without treating it as an empty account', async () => {
		localStorage.removeItem('PROJECTS_CACHE_V2');
		get.mockResolvedValue({ ...bundle, projects: [null] });
		await expect((await visit('/')).parent()).resolves.toMatchObject({ accountUnavailable: true });
	});

	it('uses the recovered account in memory when the browser cache is full', async () => {
		localStorage.removeItem('PROJECTS_CACHE_V2');
		localStorage.removeItem('USER_ORGANIZATIONS');
		const event = await visit('/settings');
		const { authState } = await import('$lib/state/auth.svelte');
		const { projectsState } = await import('$lib/state/projects.svelte');
		const write = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
			throw new DOMException('Storage full', 'QuotaExceededError');
		});

		try {
			await expect(event.parent()).resolves.toMatchObject({ accountRecovered: true });
			expect(authState.canManageOrganization(1)).toBe(true);
			expect(projectsState.currentProject?.id).toBe('p1');
			expect(projectsState.loaded).toBe(true);
			expect(projectsState.error).toBeNull();
			expect(write).toHaveBeenCalledWith('PROJECTS_CACHE_V2', JSON.stringify(bundle.projects));
		} finally {
			write.mockRestore();
		}
	});

	it('discards a late response from a previous session', async () => {
		localStorage.removeItem('USER_ORGANIZATIONS');
		const pending = Promise.withResolvers<typeof bundle>();
		get.mockReturnValueOnce(pending.promise);
		const event = await visit('/');
		const { authState } = await import('$lib/state/auth.svelte');
		const loading = event.parent();
		authState.logout();
		pending.resolve(bundle);
		await loading;
		expect(authState.organizations).toEqual([]);
		expect(authState.user).toBeNull();
	});

	it('keeps the normal path free of a blocking login bundle request', async () => {
		await (await visit('/')).parent();
		expect(get).not.toHaveBeenCalled();
	});

	it.each(['/status/test', '/embed/dashboard', '/auth/callback', '/device'])(
		'skips recovery on %s',
		async (path) => {
			localStorage.removeItem('USER_ORGANIZATIONS');
			await (await visit(path)).parent();
			expect(get).not.toHaveBeenCalled();
		}
	);

	it('leaves signed-out registration available even with broken storage', async () => {
		localStorage.removeItem('AUTH_TOKEN');
		localStorage.setItem('USER_ORGANIZATIONS', '[null]');
		localStorage.setItem('PROJECTS_CACHE_V2', '{');
		const { load } = await import('./register/+page');
		const event = await visit('/register');
		await expect(load(event as Parameters<typeof load>[0])).resolves.toEqual({});
		expect(get).not.toHaveBeenCalled();
	});
});
