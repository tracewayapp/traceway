<script lang="ts">
	import { tick, type ComponentProps, type Snippet } from 'svelte';
	import * as Sidebar from '$lib/components/ui/sidebar';
	import * as Tooltip from '$lib/components/ui/tooltip';
	import { resolveHref } from '$lib/utils/links';
	import type { SidebarFlyouts } from './sidebar-flyouts.svelte';

	interface Props {
		flyouts: SidebarFlyouts;
		id: string;
		title: string;
		links: { id: string; title: string; href: string }[];
		activeId: string | null;
		// Only the collapsed sidebar has flyouts; elsewhere the trigger is a plain button.
		enabled: boolean;
		// For an item without links, whose flyout is only its name.
		labelProps: Partial<ComponentProps<typeof Tooltip.Content>>;
		trigger: Snippet<[{ props: Record<string, unknown> }]>;
		onNavigate: (event: MouseEvent, href: string) => void;
		// Runs when a click has no links to open.
		onclick: (event: MouseEvent) => void;
	}

	let {
		flyouts,
		id,
		title,
		links,
		activeId,
		enabled,
		labelProps,
		trigger,
		onNavigate,
		onclick
	}: Props = $props();

	let triggerEl = $state<HTMLElement | null>(null);
	let contentEl = $state<HTMLElement | null>(null);

	// The tooltip closes when its trigger loses focus, also when the focus goes to one of its links.
	let focusingLink = false;

	function setOpen(open: boolean) {
		if (open) flyouts.hover(id);
		else if (!focusingLink) flyouts.close(id);
	}

	async function openFromClick(event: MouseEvent) {
		if (!enabled || links.length === 0) {
			flyouts.close(id);
			onclick(event);
			return;
		}
		flyouts.open(id);
		const fromKeyboard = event.detail === 0;
		if (!fromKeyboard) return;
		await tick();
		const link =
			contentEl?.querySelector<HTMLElement>('a[aria-current="page"]') ??
			contentEl?.querySelector<HTMLElement>('a');
		focusingLink = true;
		link?.focus();
		focusingLink = false;
	}

	// The links sit at the end of the document, so Tab has to continue from the icon.
	function onContentKeydown(event: KeyboardEvent) {
		if (event.key !== 'Tab') return;
		const anchors = contentEl?.querySelectorAll('a') ?? [];
		const last = event.shiftKey ? anchors[0] : anchors[anchors.length - 1];
		if (document.activeElement !== last) return;
		if (event.shiftKey) event.preventDefault();
		triggerEl?.focus();
	}
</script>

<Tooltip.Root
	bind:open={() => flyouts.openId === id, setOpen}
	disabled={!enabled}
	disableCloseOnTriggerClick
>
	<Tooltip.Trigger
		bind:ref={triggerEl}
		onclick={openFromClick}
		onpointermove={() => flyouts.move(id)}
		onpointerleave={() => flyouts.leave(id)}
	>
		{#snippet child({ props })}
			{@render trigger({ props })}
		{/snippet}
	</Tooltip.Trigger>
	{#if links.length > 0}
		<Tooltip.Content
			bind:ref={contentEl}
			side="right"
			align="start"
			sideOffset={8}
			collisionPadding={8}
			arrowClasses="hidden"
			class="max-h-(--bits-tooltip-content-available-height) max-w-64 min-w-44 overflow-y-auto rounded-md border-border bg-popover p-1.5 text-popover-foreground shadow-md"
			data-testid="sidebar-flyout-{id}"
			onkeydown={onContentKeydown}
			onmousedown={(event) => event.preventDefault()}
			onEscapeKeydown={() => triggerEl?.focus()}
		>
			<div class="px-2 py-1 text-xs font-medium text-muted-foreground">{title}</div>
			<ul aria-label={title} class="flex flex-col gap-0.5">
				{#each links as link (link.id)}
					<li>
						<Sidebar.SidebarMenuSubButton
							href={resolveHref(link.href)}
							title={link.title}
							isActive={activeId === link.id}
							data-testid="sidebar-flyout-{id}-{link.id}"
							aria-current={activeId === link.id ? 'page' : undefined}
							class="h-8 translate-x-0 font-medium data-[active=false]:hover:bg-foreground/5 data-[active=false]:hover:text-popover-foreground dark:data-[active=false]:hover:bg-white/8"
							onclick={(event) => {
								flyouts.close(id);
								onNavigate(event, link.href);
							}}
						>
							<span>{link.title}</span>
						</Sidebar.SidebarMenuSubButton>
					</li>
				{/each}
			</ul>
		</Tooltip.Content>
	{:else}
		<Tooltip.Content side="right" {...labelProps}>{title}</Tooltip.Content>
	{/if}
</Tooltip.Root>
