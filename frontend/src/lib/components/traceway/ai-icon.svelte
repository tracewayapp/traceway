<script lang="ts">
	// The mark for AI features (AI SRE, AI Help): a broken ring around a prompt.
	// Sized and colored like a Lucide icon: 24px by default, stroke in currentColor.
	import type { SVGAttributes } from 'svelte/elements';

	let { class: className = '', ...rest }: SVGAttributes<SVGSVGElement> = $props();
</script>

<svg
	xmlns="http://www.w3.org/2000/svg"
	viewBox="0 0 24 24"
	width="24"
	height="24"
	class={className}
	fill="none"
	stroke="currentColor"
	stroke-linecap="round"
	stroke-linejoin="round"
	aria-hidden="true"
	{...rest}
>
	<path
		transform="scale(.048)"
		stroke-width="38"
		d="M250 41.67c115.06 0 208.33 93.27 208.33 208.33c0 37.94-10.15 73.54-27.88 104.17M104.17 101.23A207.71 207.71 0 0 0 41.67 250c0 115.06 93.27 208.33 208.33 208.33c37.94 0 73.54-10.15 104.17-27.88"
	/>
	<path stroke-width="2" d="M7.2 8.5l3.5 3.5-3.5 3.5M13 15.5h4.2" />
</svg>
