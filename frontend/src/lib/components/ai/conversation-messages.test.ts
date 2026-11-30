import { render, screen } from '@testing-library/svelte';
import { expect, it } from 'vitest';
import { extractMessages } from '$lib/utils/ai-conversation';
import ConversationMessages from './conversation-messages.svelte';

it('renders a named GenAI tool call without arguments or an ID', () => {
	const output = [{ role: 'assistant', parts: [{ type: 'tool_call', name: 'get_weather' }] }];
	const messages = extractMessages('', JSON.stringify(output))!;
	render(ConversationMessages, { messages });
	expect(screen.getByRole('button', { name: 'get_weather' })).toBeTruthy();
});

it('embeds raster data and presents remote images as links across message formats', () => {
	const inline = 'data:image/png;base64,iVBORw0KGgo=';
	const external = 'https://images.example.test/photo.png';
	const genAiImage = (uri: string) => ({ type: 'uri', modality: 'image', uri });
	const input = [
		{ role: 'user', parts: [genAiImage(inline), genAiImage(external), genAiImage('/local.png')] },
		{ role: 'user', content: [{ type: 'image_url', image_url: { url: external } }] }
	];
	const messages = extractMessages(JSON.stringify(input), '')!;
	render(ConversationMessages, { messages });
	expect(screen.getAllByRole('img').map((img) => img.getAttribute('src'))).toEqual([inline]);
	const links = screen.getAllByRole('link');
	expect(links).toHaveLength(2);
	for (const link of links) {
		expect(link.getAttribute('href')).toBe(external);
		expect(link.textContent).toContain('images.example.test');
		expect(link.getAttribute('rel')).toContain('noreferrer');
	}
});
