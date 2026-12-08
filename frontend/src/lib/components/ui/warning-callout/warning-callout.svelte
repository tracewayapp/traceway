<script lang="ts">
	import type { Snippet } from 'svelte';
	import { TriangleAlert, OctagonAlert } from '@lucide/svelte';
	import { cn } from '$lib/utils.js';

	let {
		title,
		variant = 'warning',
		size = 'default',
		children,
		action,
		class: className
	}: {
		title?: string;
		variant?: 'warning' | 'destructive';
		size?: 'default' | 'sm';
		children: Snippet;
		action?: Snippet;
		class?: string;
	} = $props();

	const destructive = $derived(variant === 'destructive');
	const small = $derived(size === 'sm');
</script>

<div
	class={cn(
		'overflow-hidden rounded-md border bg-card',
		destructive ? 'border-destructive' : 'border-[#ffab01]',
		className
	)}
	role="alert"
>
	<div class="flex items-stretch">
		<div
			class="flex items-center justify-center text-white {small ? 'px-2.5' : 'px-3'} {destructive
				? 'bg-destructive'
				: 'bg-[#ffab01]'}"
		>
			{#if destructive}
				<OctagonAlert class="size-4" />
			{:else}
				<TriangleAlert class="size-4" />
			{/if}
		</div>
		<div
			class="flex min-w-0 flex-1 items-center justify-between gap-3 {small ? 'px-3 py-1.5' : 'p-3'}"
		>
			<div class="min-w-0 flex-1">
				{#if title}
					<div
						class="leading-tight font-black {destructive ? 'text-destructive' : 'text-[#ffab01]'}"
					>
						{title}
					</div>
				{/if}
				<div class="text-sm text-muted-foreground {small ? '' : 'mt-0.5'}">
					{@render children()}
				</div>
			</div>
			{#if action}
				{@render action()}
			{/if}
		</div>
	</div>
</div>
