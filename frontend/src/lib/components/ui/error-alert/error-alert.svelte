<script lang="ts">
	import { Alert, AlertDescription, AlertTitle } from '$lib/components/ui/alert';
	import { CircleAlert } from '@lucide/svelte';
	import * as m from '$lib/paraglide/messages';

	let {
		error,
		title = m.shell_error_title(),
		class: className
	}: {
		error: string | string[] | null | undefined;
		title?: string;
		class?: string;
	} = $props();

	const messages = $derived(
		(Array.isArray(error) ? error : (error ?? '').split('\n'))
			.map((message) => message.trim())
			.filter(Boolean)
	);
</script>

{#if messages.length > 0}
	<Alert
		variant="destructive"
		class="rounded-sm border-red-400 bg-red-500 text-white has-[>svg]:grid-cols-[calc(var(--spacing)*5)_1fr] *:data-[slot=alert-description]:text-white/90 [&>svg]:size-5 {className ??
			''}"
	>
		<CircleAlert />
		<AlertTitle class="min-h-5 text-base font-semibold">{title}</AlertTitle>
		<AlertDescription class="font-medium tracking-normal">
			{#each messages as message (message)}
				<div>{message}</div>
			{/each}
		</AlertDescription>
	</Alert>
{/if}
