<script lang="ts">
	import { toast } from 'svelte-sonner';
	import * as Popover from '$lib/components/ui/popover';
	import { Switch } from '$lib/components/ui/switch';
	import { Button } from '$lib/components/ui/button';
	import Settings from '@lucide/svelte/icons/settings';
	import ListTree from '@lucide/svelte/icons/list-tree';
	import Flame from '@lucide/svelte/icons/flame';
	import {
		saveSpanViewerConfig,
		spanViewerConfig,
		type SpanViewerConfig
	} from '$lib/state/span-viewer.svelte';

	type Props = { open?: boolean };
	let { open = $bindable(false) }: Props = $props();

	// The menu edits a copy. Apply puts it on the view and saves it for the user.
	let draft = $state<SpanViewerConfig>({ ...spanViewerConfig });
	$effect(() => {
		if (open) draft = { ...spanViewerConfig };
	});
	const changed = $derived(
		(Object.keys(draft) as (keyof SpanViewerConfig)[]).some(
			(key) => draft[key] !== spanViewerConfig[key]
		)
	);

	const LAYOUTS = [
		{ id: 'tree', label: 'Tree', icon: ListTree },
		{ id: 'flame', label: 'Flame', icon: Flame }
	] as const;

	type Toggle = 'selfTime' | 'breakdown' | 'parentBox';
	const TOGGLES: { key: Toggle; label: string; hint: string; treeOnly: boolean }[] = [
		{
			key: 'selfTime',
			label: 'Self time',
			hint: 'Solid for own work, faded while waiting',
			treeOnly: true
		},
		{
			key: 'breakdown',
			label: 'Time breakdown',
			hint: 'Where the time went, by span type',
			treeOnly: false
		},
		{
			key: 'parentBox',
			label: 'Parent box',
			hint: 'A box behind everything a span contains',
			treeOnly: true
		}
	];
	// An option that does nothing on the chosen layout is left out. Its value is kept for the way back.
	const toggles = $derived(TOGGLES.filter((toggle) => !toggle.treeOnly || draft.layout === 'tree'));

	function apply() {
		saveSpanViewerConfig({ ...draft }).catch((e) => {
			console.error(e);
			toast.error('The view changed here, but it could not be saved to your account', {
				position: 'top-center'
			});
		});
		open = false;
	}
</script>

<Popover.Root bind:open>
	<Popover.Trigger
		class="inline-flex h-7 w-7 cursor-pointer items-center justify-center rounded-md text-muted-foreground hover:bg-muted hover:text-foreground data-[state=open]:bg-muted data-[state=open]:text-foreground"
		aria-label="View settings"
		title="View settings"
	>
		<Settings class="h-4 w-4" />
	</Popover.Trigger>
	<Popover.Content align="end" class="w-[300px] max-w-[calc(100vw-2rem)] p-3 font-sans">
		<div class="grid grid-cols-2 gap-1 rounded-md bg-muted/60 p-1" role="group" aria-label="Layout">
			{#each LAYOUTS as layout (layout.id)}
				<button
					type="button"
					class={[
						'flex cursor-pointer items-center justify-center gap-1.5 rounded px-2 py-1.5 text-xs transition-colors',
						draft.layout === layout.id
							? 'bg-background font-medium text-foreground shadow-sm'
							: 'text-muted-foreground hover:text-foreground'
					]}
					aria-pressed={draft.layout === layout.id}
					onclick={() => (draft.layout = layout.id)}
				>
					<layout.icon class="h-3.5 w-3.5" />
					{layout.label}
				</button>
			{/each}
		</div>

		<div class="mt-2 flex flex-col">
			{#each toggles as toggle (toggle.key)}
				<label class="flex cursor-pointer items-center gap-3 py-1.5">
					<span class="min-w-0 flex-1">
						<span class="block text-xs font-medium">{toggle.label}</span>
						<span class="block truncate text-[11px] text-muted-foreground">{toggle.hint}</span>
					</span>
					<Switch
						checked={draft[toggle.key]}
						aria-label={toggle.label}
						onCheckedChange={(checked) => (draft[toggle.key] = checked)}
					/>
				</label>
			{/each}
		</div>

		<div class="mt-2 flex justify-end border-t border-border pt-3">
			<Button size="sm" class="h-7 px-3 text-xs" disabled={!changed} onclick={apply}>Apply</Button>
		</div>
	</Popover.Content>
</Popover.Root>
