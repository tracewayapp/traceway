<script lang="ts">
	import { resolveHref } from '$lib/utils/links';
	import ToolCallBlock from './tool-call-block.svelte';
	import * as m from '$lib/paraglide/messages';
	import {
		getMessageText,
		getMessageImages,
		getRoleLabel,
		pairToolResults,
		type ChatMessage
	} from '$lib/utils/ai-conversation';

	type Props = {
		messages: ChatMessage[];
		pairedResults?: ReturnType<typeof pairToolResults>;
	};

	let { messages, pairedResults }: Props = $props();

	const toolResults = $derived(pairedResults ?? pairToolResults(messages));

	// Tool-result messages that render inside their call's ToolCallBlock are
	// hidden from the top-level list; unpaired ones still render standalone.
	const visibleMessages = $derived(messages.filter((msg) => !toolResults.pairedMessages.has(msg)));
</script>

<div class="space-y-3 empty:hidden">
	{#each visibleMessages as msg, __index (__index)}
		<div class="flex gap-3">
			<div
				class="flex h-7 w-7 shrink-0 items-center justify-center rounded-full text-xs font-medium
				{msg.role === 'user'
					? 'bg-primary text-primary-foreground'
					: msg.role === 'assistant'
						? 'border bg-muted text-muted-foreground'
						: msg.role === 'system'
							? 'bg-amber-500/15 text-amber-700 dark:text-amber-400'
							: 'bg-muted text-muted-foreground'}"
			>
				{getRoleLabel(msg.role).charAt(0)}
			</div>
			<div class="min-w-0 flex-1">
				<p class="mb-1 text-xs font-medium text-muted-foreground">
					{getRoleLabel(msg.role)}
				</p>
				{#each getMessageImages(msg.content) as image, __index (__index)}
					{#if 'src' in image}
						<div class="mb-2 max-w-sm">
							<img
								src={image.src}
								alt={m.ai_message_attachment_alt()}
								class="max-h-64 rounded-md border object-contain"
							/>
						</div>
					{:else}
						<a
							{...{ href: resolveHref(image.href) }}
							target="_blank"
							rel="external noreferrer noopener"
							class="mb-2 block text-sm text-primary underline"
							>{m.ai_open_image_on_host({ host: image.host })}</a
						>
					{/if}
				{/each}
				{#if getMessageText(msg.content)}
					<div
						class="rounded-md px-3 py-2 text-sm break-words whitespace-pre-wrap
						{msg.role === 'user'
							? 'bg-primary/10'
							: msg.role === 'system'
								? 'bg-amber-500/10 font-mono text-xs'
								: 'bg-muted'}"
					>
						{getMessageText(msg.content)}
					</div>
				{/if}
				{#each msg.toolCalls ?? [] as call, __index (__index)}
					<ToolCallBlock {call} result={toolResults.byCall.get(call)} />
				{/each}
			</div>
		</div>
	{/each}
</div>
