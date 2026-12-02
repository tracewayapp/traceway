<script lang="ts" module>
	export type VisitorPathNode = {
		step: number;
		kind: 'route' | 'other' | 'exit';
		route?: string;
		sessions: number;
	};

	export type VisitorPaths = {
		sessions: number;
		nodes: VisitorPathNode[];
		links: { source: number; target: number; sessions: number }[];
	};
</script>

<script lang="ts">
	import { chartColor } from '$lib/utils/chart-colors';

	let { paths }: { paths: VisitorPaths } = $props();

	const number = new Intl.NumberFormat();
	const columnWidth = 210;
	const nodeWidth = 8;
	const gap = 28;
	const top = 48;
	const bodyHeight = 320;
	const chartHeight = top + bodyHeight + 20;

	function label(node: VisitorPathNode) {
		if (node.kind === 'other') return 'Other';
		if (node.kind === 'exit') return 'Exit';
		return node.route ?? '';
	}

	function color(node: VisitorPathNode) {
		return node.kind === 'route' ? chartColor(node.step - 1) : 'var(--muted-foreground)';
	}

	const layout = $derived.by(() => {
		const steps = Math.max(...paths.nodes.map((node) => node.step));
		const columns = Array.from({ length: steps }, (_, step) =>
			paths.nodes.filter((node) => node.step === step + 1)
		);
		const unit = Math.min(
			...columns.map(
				(column) =>
					(bodyHeight - (column.length - 1) * gap) /
					column.reduce((total, node) => total + node.sessions, 0)
			)
		);
		const nextY = columns.map(() => top);
		const nodes = paths.nodes.map((node) => {
			const step = node.step - 1;
			const height = node.sessions * unit;
			const x = step * columnWidth + 18;
			const y = nextY[step];
			nextY[step] += height + gap;
			return { x, y, height, incoming: y, outgoing: y };
		});
		const links = paths.links.map((link) => {
			const source = nodes[link.source];
			const target = nodes[link.target];
			const start = source.x + nodeWidth;
			const end = target.x;
			const mid = (start + end) / 2;
			const y1 = source.outgoing;
			const y2 = target.incoming;
			const size = link.sessions * unit;
			source.outgoing += size;
			target.incoming += size;
			return `M ${start},${y1} C ${mid},${y1} ${mid},${y2} ${end},${y2}
				v ${size} C ${mid},${y2 + size} ${mid},${y1 + size} ${start},${y1 + size} Z`;
		});
		return { columns, nodes, links, width: steps * columnWidth };
	});
</script>

<!-- Keyboard users need a focusable scroll container. -->
<!-- svelte-ignore a11y_no_noninteractive_tabindex -->
<div
	class="overflow-x-auto rounded-lg border"
	role="region"
	aria-label="Visitor paths diagram"
	tabindex="0"
>
	<svg
		role="img"
		aria-label={`Sankey diagram of ${number.format(paths.sessions)} browser sessions. See transition counts below for exact values.`}
		viewBox="0 0 {layout.width} {chartHeight}"
		width={layout.width}
		height={chartHeight}
		class="block max-w-none"
	>
		{#each layout.columns as column (column[0].step)}
			{@const step = column[0].step - 1}
			<text x={step * columnWidth + 18} y="26" class="fill-muted-foreground text-xs font-medium"
				>{step === 0 ? 'Entry' : `Step ${step + 1}`}</text
			>
		{/each}
		{#each paths.links as link, i (`${link.source}-${link.target}`)}
			<path
				d={layout.links[i]}
				fill={color(paths.nodes[link.source])}
				class="opacity-25 hover:opacity-60"
			>
				<title
					>{label(paths.nodes[link.source])} → {label(paths.nodes[link.target])} · {number.format(
						link.sessions
					)} sessions</title
				>
			</path>
		{/each}
		{#each paths.nodes as node, i (i)}
			{@const { x, y, height } = layout.nodes[i]}
			{@const name = label(node)}
			<g>
				<title>{name} · {number.format(node.sessions)} sessions</title>
				<rect {x} {y} width={nodeWidth} {height} rx="2" fill={color(node)} />
				<text
					x={x + nodeWidth + 6}
					y={y + height / 2}
					dominant-baseline="middle"
					class="fill-foreground stroke-background stroke-3 font-mono text-xs font-semibold [paint-order:stroke]"
					>{name.length > 20 ? name.slice(0, 19) + '…' : name}</text
				>
			</g>
		{/each}
	</svg>
</div>

<details class="rounded-lg border px-4 py-3">
	<summary class="cursor-pointer text-sm font-medium">Transition counts</summary>
	<div class="mt-3 overflow-x-auto">
		<table class="w-full text-left text-sm">
			<thead class="text-muted-foreground">
				<tr>
					<th scope="col" class="p-2">Step</th>
					<th scope="col" class="p-2">From</th>
					<th scope="col" class="p-2">To</th>
					<th scope="col" class="p-2 text-right">Sessions</th>
				</tr>
			</thead>
			<tbody>
				{#each paths.nodes.filter((node) => node.step === 1) as node (node)}
					<tr class="border-t">
						<td class="p-2">1</td>
						<td class="p-2">Entry</td>
						<td class="p-2 font-mono [overflow-wrap:anywhere]">{label(node)}</td>
						<td class="p-2 text-right tabular-nums">{number.format(node.sessions)}</td>
					</tr>
				{/each}
				{#each paths.links as link (`${link.source}-${link.target}`)}
					<tr class="border-t">
						<td class="p-2">{paths.nodes[link.target].step}</td>
						<td class="p-2 font-mono [overflow-wrap:anywhere]">{label(paths.nodes[link.source])}</td
						>
						<td class="p-2 font-mono [overflow-wrap:anywhere]">{label(paths.nodes[link.target])}</td
						>
						<td class="p-2 text-right tabular-nums">{number.format(link.sessions)}</td>
					</tr>
				{/each}
			</tbody>
		</table>
	</div>
</details>
