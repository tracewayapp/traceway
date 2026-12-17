import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, expect, it, vi } from 'vitest';
import { projectsState, type Project } from '$lib/state/projects.svelte';
import ConnectionPage from './+page.svelte';

afterEach(() => {
	cleanup();
	projectsState.setProjects([]);
	vi.unstubAllGlobals();
});

it('links to the guide and keeps the instance path without exposing credentials', async () => {
	projectsState.setProjects([
		{
			id: 'project-id',
			framework: 'react',
			token: 'project-secret',
			sourceMapToken: 'upload-secret',
			backendUrl:
				'https://user:secret@traceway.example.org:8443/team/traceway/api/report/?key=url-secret#fragment'
		} as Project
	]);
	render(ConnectionPage);
	const guide = screen.getByRole('link', { name: /MCP/ });
	expect(guide.getAttribute('href')).toBe('https://tracewayapp.com/llm.txt');
	expect(guide.getAttribute('rel')).toContain('noreferrer');

	const writeText = vi.fn<(text: string) => Promise<void>>().mockResolvedValue(undefined);
	vi.stubGlobal('navigator', { clipboard: { writeText } });
	await fireEvent.click(screen.getByRole('button', { name: 'Copy prompt for AI' }));
	const [prompt] = writeText.mock.calls[0];
	expect(prompt).toContain(guide.getAttribute('href'));
	expect(prompt).toContain('https://traceway.example.org:8443/team/traceway');
	expect(prompt).toContain('read-only');
	expect(prompt).not.toMatch(/secret|project-id|\/api|fragment|user:/);
	expect(screen.queryByRole('textbox', { name: /copy the selected text/i })).toBeNull();
});

it.each(['unavailable', 'denied'])(
	'selects the prompt when clipboard access is %s',
	async (access) => {
		render(ConnectionPage);
		const clipboard =
			access === 'denied'
				? { writeText: vi.fn().mockRejectedValue(new DOMException('Denied', 'NotAllowedError')) }
				: undefined;
		vi.stubGlobal('navigator', { clipboard });
		await fireEvent.click(screen.getByRole('button', { name: 'Copy prompt for AI' }));

		const field = await screen.findByRole<HTMLTextAreaElement>('textbox', {
			name: /copy the selected text/i
		});
		expect(field.readOnly).toBe(true);
		expect(field.value).toContain('https://tracewayapp.com/llm.txt');
		expect(field.value).toContain(window.location.origin);
		expect(document.activeElement).toBe(field);
		expect(field.selectionStart).toBe(0);
		expect(field.selectionEnd).toBe(field.value.length);
	}
);
