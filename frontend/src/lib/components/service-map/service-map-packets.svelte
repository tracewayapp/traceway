<script lang="ts">
	import { themeState } from '$lib/state/theme.svelte';
	import type { ServiceMapEdge, ServiceMapLayout } from '$lib/utils/service-map';
	import { edgeKey } from '$lib/utils/service-map';
	import { packetsAt, packetTrack } from '$lib/utils/service-map-packets';

	interface Props {
		edges: readonly ServiceMapEdge[];
		layout: ServiceMapLayout;
		// With a selection, only its connections carry dots.
		lit: ReadonlySet<string> | null;
		single: boolean;
	}

	let { edges, layout, lit, single }: Props = $props();

	const RADIUS = 2.6;
	const FAILED_RADIUS = 3.3;
	// A map can be several thousand pixels high. Past this the dots get softer rather than the page slow.
	const MAX_PIXELS = 6_000_000;

	let canvas = $state<HTMLCanvasElement>();
	let visible = $state(true);

	const tracks = $derived.by(() => {
		const byKey = new Map(edges.map((edge) => [edgeKey(edge), edge]));
		const busiest = Math.max(1, ...edges.map((edge) => edge.calls));
		return layout.edges.map((placed) =>
			packetTrack(byKey.get(placed.key)!, placed.curves, busiest, single)
		);
	});
	const shown = $derived(lit ? tracks.filter((track) => lit.has(track.key)) : tracks);

	$effect(() => {
		if (!canvas || typeof IntersectionObserver === 'undefined') return;
		const observer = new IntersectionObserver((entries) => {
			visible = entries[entries.length - 1].isIntersecting;
		});
		observer.observe(canvas);
		return () => observer.disconnect();
	});

	$effect(() => {
		void themeState.isDark;
		if (!canvas || !visible) return;
		const { width, height } = layout;
		const context = canvas.getContext('2d');
		if (!context) return;
		const ratio = Math.min(
			2,
			window.devicePixelRatio || 1,
			Math.sqrt(MAX_PIXELS / Math.max(1, width * height))
		);
		canvas.width = Math.round(width * ratio);
		canvas.height = Math.round(height * ratio);
		const { color, outlineColor } = getComputedStyle(canvas);
		const drawn = shown;
		let frame = requestAnimationFrame(function draw(now) {
			context.setTransform(ratio, 0, 0, ratio, 0, 0);
			context.clearRect(0, 0, width, height);
			for (const track of drawn) {
				for (const packet of packetsAt(track, now / 1000)) {
					context.globalAlpha = packet.opacity;
					context.fillStyle = packet.failed ? outlineColor : color;
					context.beginPath();
					context.arc(packet.x, packet.y, packet.failed ? FAILED_RADIUS : RADIUS, 0, Math.PI * 2);
					context.fill();
				}
			}
			frame = requestAnimationFrame(draw);
		});
		return () => cancelAnimationFrame(frame);
	});
</script>

<!-- A canvas cannot use classes for what it draws: the text color is the dots', the outline color the failed ones'. -->
<canvas
	bind:this={canvas}
	class="pointer-events-none absolute inset-0 text-primary outline-red-600 dark:text-(--cobalt-text) dark:outline-red-400"
	style="width:{layout.width}px;height:{layout.height}px"
	data-testid="service-map-packets"
	aria-hidden="true"
></canvas>
