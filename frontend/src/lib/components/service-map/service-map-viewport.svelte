<script lang="ts">
	import { tick, untrack, type Snippet } from 'svelte';
	import { Minus, Plus } from '@lucide/svelte';
	import type { ServiceMapLayout } from '$lib/utils/service-map';
	import * as m from '$lib/paraglide/messages';

	interface Props {
		layout: ServiceMapLayout;
		// The width there is for the map.
		available: number;
		// The color class of each box in the small overview.
		tone: (id: string) => string;
		children: Snippet;
	}

	let { layout, available, tone, children }: Props = $props();

	const MAX_HEIGHT = 560;
	const LEAST = 0.3;
	const MOST = 2;
	const STEP = 1.25;
	// A map opens as small as it can still be read.
	const READABLE = 0.8;
	const OVERVIEW = { width: 168, height: 120 };
	const TOOLS_WIDTH = 200;
	const COMPACT = 560;
	const DRAG_START = 4;

	let area = $state<HTMLDivElement>();
	let zoom = $state(1);
	let scroll = $state({ left: 0, top: 0 });

	const roomy = $derived(layout.width <= available && layout.height <= MAX_HEIGHT);
	// A narrow map is swiped, so it does without the overview.
	const compact = $derived(available < COMPACT);
	const toolsHeight = $derived(roomy ? 0 : compact ? 64 : 190);
	const height = $derived(Math.min(MAX_HEIGHT, layout.height + toolsHeight));
	const fit = $derived(
		Math.max(LEAST, Math.min(1, available / layout.width, MAX_HEIGHT / layout.height))
	);
	const small = $derived(Math.min(OVERVIEW.width / layout.width, OVERVIEW.height / layout.height));
	const drawn = $derived({ width: layout.width * zoom, height: layout.height * zoom });
	// Centred, but beside the tools where there is room for that.
	const left = $derived.by(() => {
		const spare = Math.max(0, available - drawn.width);
		return roomy || spare < TOOLS_WIDTH ? spare / 2 : Math.min(spare / 2, spare - TOOLS_WIDTH);
	});
	const seen = $derived.by(() => {
		const x = Math.max(0, (scroll.left - left) / zoom);
		const y = Math.min(layout.height, scroll.top / zoom);
		return {
			x,
			y,
			width: Math.min(layout.width - x, available / zoom),
			height: Math.min(layout.height - y, height / zoom)
		};
	});

	// `at` is the point of the drawing that stays where it is on the screen, by default the middle.
	async function zoomTo(next: number, at?: { x: number; y: number }) {
		if (!area) return;
		const from = zoom;
		const x = at?.x ?? available / 2;
		const y = at?.y ?? height / 2;
		const point = { x: (area.scrollLeft + x - left) / from, y: (area.scrollTop + y) / from };
		zoom = Math.max(LEAST, Math.min(MOST, next));
		await tick();
		area.scrollTo(point.x * zoom + left - x, point.y * zoom - y);
	}

	async function showAll() {
		zoom = fit;
		await tick();
		area?.scrollTo(0, 0);
	}

	function centre(x: number, y: number) {
		area?.scrollTo(x * zoom + left - available / 2, y * zoom - height / 2);
	}

	$effect(() => {
		void layout;
		untrack(async () => {
			zoom = roomy ? 1 : Math.max(fit, READABLE);
			await tick();
			area?.scrollTo(0, Math.max(0, (layout.height * zoom - height) / 2));
		});
	});

	// Pinching on a touchpad arrives as a wheel with Ctrl held. Svelte's own wheel handler could not stop the page zoom.
	$effect(() => {
		if (!area || roomy) return;
		const element = area;
		const onwheel = (event: WheelEvent) => {
			if (!event.ctrlKey) return;
			event.preventDefault();
			const box = element.getBoundingClientRect();
			zoomTo(zoom * Math.exp(-event.deltaY / 200), {
				x: event.clientX - box.left,
				y: event.clientY - box.top
			});
		};
		element.addEventListener('wheel', onwheel, { passive: false });
		return () => element.removeEventListener('wheel', onwheel);
	});

	// Touch scrolls the area by itself. The mouse drags it, and a drag that began on a tile does not choose it.
	let drag: { x: number; y: number; left: number; top: number; moved: boolean } | null = null;
	function startDrag(event: PointerEvent) {
		if (!area || roomy || event.pointerType !== 'mouse' || event.button !== 0) return;
		drag = {
			x: event.clientX,
			y: event.clientY,
			left: area.scrollLeft,
			top: area.scrollTop,
			moved: false
		};
	}
	function moveDrag(event: PointerEvent) {
		if (!(event.buttons & 1)) drag = null;
		if (!drag || !area) return;
		const x = event.clientX - drag.x;
		const y = event.clientY - drag.y;
		if (!drag.moved && Math.hypot(x, y) > DRAG_START) {
			drag.moved = true;
			area.setPointerCapture(event.pointerId);
		}
		if (drag.moved) area.scrollTo(drag.left - x, drag.top - y);
	}

	function jump(event: PointerEvent) {
		if (event.type === 'pointermove' && !(event.buttons & 1)) return;
		const element = event.currentTarget as HTMLElement;
		if (event.type === 'pointerdown') element.setPointerCapture(event.pointerId);
		const box = element.getBoundingClientRect();
		centre((event.clientX - box.left) / small, (event.clientY - box.top) / small);
	}

	const toolClass =
		'flex h-9 min-w-9 items-center justify-center px-2 hover:bg-muted focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none focus-visible:ring-inset';
</script>

<div class="relative">
	<!-- svelte-ignore a11y_no_static_element_interactions -->
	<div
		bind:this={area}
		class="overflow-auto select-none [scrollbar-width:none] {roomy
			? ''
			: 'cursor-grab active:cursor-grabbing'}"
		style="height:{height}px"
		onscroll={() => area && (scroll = { left: area.scrollLeft, top: area.scrollTop })}
		onpointerdown={startDrag}
		onpointermove={moveDrag}
		onpointerup={() => (drag = null)}
		onpointercancel={() => (drag = null)}
	>
		<!-- The space at the end lets the last tiles scroll out from under the overview. -->
		<div
			class="relative overflow-hidden"
			style="margin-left:{left}px;width:{drawn.width}px;height:{drawn.height + toolsHeight}px"
		>
			<div class="absolute top-0 left-0 origin-top-left" style="transform:scale({zoom})">
				{@render children()}
			</div>
		</div>
	</div>

	{#if !roomy}
		<div
			class="absolute right-3 bottom-3 overflow-hidden rounded-lg border bg-background text-sm"
			data-testid="service-map-tools"
		>
			{#if !compact}
				<!-- The same moves are there with the scroll keys and the buttons below. -->
				<div
					class="relative m-2 cursor-pointer touch-none"
					style="width:{layout.width * small}px;height:{layout.height * small}px"
					aria-hidden="true"
					onpointerdown={jump}
					onpointermove={jump}
				>
					{#each layout.nodes.values() as box (box.id)}
						<span
							class="absolute size-1.5 rounded-[2px] {tone(box.id)}"
							style="left:{(box.x + box.width / 2) * small - 3}px;top:{(box.y + box.body / 2) *
								small -
								3}px"
						></span>
					{/each}
					<span
						class="absolute rounded-[3px] border-[1.5px] border-primary dark:border-(--cobalt-text)"
						style="left:{seen.x * small}px;top:{seen.y * small}px;width:{seen.width *
							small}px;height:{seen.height * small}px"
					></span>
				</div>
			{/if}
			<div class="flex items-center justify-between {compact ? '' : 'border-t'}">
				<button
					type="button"
					class={toolClass}
					aria-label={m.spans_map_zoom_out()}
					onclick={() => zoomTo(zoom / STEP)}
				>
					<Minus class="size-4" />
				</button>
				<span class="text-xs tabular-nums" aria-live="polite">
					{Math.round(zoom * 100)}%
				</span>
				<button
					type="button"
					class={toolClass}
					aria-label={m.spans_map_zoom_in()}
					onclick={() => zoomTo(zoom * STEP)}
				>
					<Plus class="size-4" />
				</button>
				<button type="button" class="{toolClass} text-xs" onclick={showAll}>
					{m.spans_map_zoom_fit()}
				</button>
			</div>
		</div>
	{/if}
</div>
