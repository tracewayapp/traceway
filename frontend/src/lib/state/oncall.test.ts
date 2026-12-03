import { beforeEach, expect, it, vi } from 'vitest';

const api = vi.hoisted(() => ({ get: vi.fn() }));
vi.mock('$lib/api', () => ({ api }));

import { channelTargetOptions, policyTargetLabels } from './oncall.svelte';
import { projectsState } from './projects.svelte';

beforeEach(() => {
	api.get.mockReset();
});

it('keys every target label by type and id', () => {
	expect(
		policyTargetLabels({
			schedule: [{ id: 1, label: 'Primary' }],
			user: [{ id: 1, label: 'Maya Torres' }],
			channel: []
		})
	).toEqual({ 'schedule:1': 'Primary', 'user:1': 'Maya Torres' });
});

it('lists the alert channels of the organization, not its escalation channels', async () => {
	projectsState.projects = [
		{ id: 'api', name: 'API', organizationId: 1 },
		{ id: 'web', name: 'Web', organizationId: 1 },
		{ id: 'other', name: 'Other', organizationId: 2 }
	] as typeof projectsState.projects;
	api.get.mockImplementation((_path: string, { projectId }: { projectId: string }) => {
		if (projectId === 'web') return Promise.reject(new Error('down'));
		return Promise.resolve({
			channels: [
				{ id: 2, name: '#alerts', channelType: 'slack' },
				{ id: 3, name: 'Page on-call', channelType: 'escalation' }
			]
		});
	});

	expect(await channelTargetOptions(1)).toEqual([{ id: 2, label: 'API: #alerts' }]);
	expect(api.get).toHaveBeenCalledTimes(2);
});
