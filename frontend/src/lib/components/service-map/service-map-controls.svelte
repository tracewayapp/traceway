<script lang="ts">
	import { LayoutGrid, Pause, Play, Rows3 } from '@lucide/svelte';
	import { Button } from '$lib/components/ui/button';
	import { serviceMapView } from '$lib/state/service-map-view.svelte';
	import * as m from '$lib/paraglide/messages';

	const styles = $derived([
		{ id: 'cards', label: m.spans_map_style_cards(), icon: Rows3 },
		{ id: 'tiles', label: m.spans_map_style_tiles(), icon: LayoutGrid }
	] as const);
	const motion = $derived(
		serviceMapView.moving ? m.spans_map_motion_pause() : m.spans_map_motion_play()
	);
</script>

<div class="flex items-center gap-2">
	<div
		class="flex h-9 flex-1 rounded-md border bg-background p-0.5 text-sm"
		role="group"
		aria-label={m.spans_map_style_aria()}
	>
		{#each styles as style (style.id)}
			<button
				type="button"
				class="inline-flex flex-1 items-center justify-center gap-1.5 rounded px-2.5 text-muted-foreground transition-colors hover:text-foreground focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none aria-pressed:bg-muted aria-pressed:font-medium aria-pressed:text-foreground"
				aria-pressed={serviceMapView.style === style.id}
				onclick={() => (serviceMapView.style = style.id)}
			>
				<style.icon class="size-3.5" />
				{style.label}
			</button>
		{/each}
	</div>
	<Button
		variant="outline"
		size="icon"
		aria-label={motion}
		title={motion}
		onclick={() => (serviceMapView.moving = !serviceMapView.moving)}
	>
		{#if serviceMapView.moving}<Pause class="size-4" />{:else}<Play class="size-4" />{/if}
	</Button>
</div>
