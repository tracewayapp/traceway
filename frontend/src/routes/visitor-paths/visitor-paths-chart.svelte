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
	import { Button } from '$lib/components/ui/button';
	import { chartColor } from '$lib/utils/chart-colors';
	import * as m from '$lib/paraglide/messages';

	let { paths }: { paths: VisitorPaths } = $props();

	const number = new Intl.NumberFormat();
	const columnWidth = 210;
	const nodeWidth = 8;
	const gap = 28;
	const top = 48;
	const bodyHeight = 320;
	const chartHeight = top + bodyHeight + 20;

	function label(node: VisitorPathNode) {
		if (node.kind === 'other') return m.visitor_node_other();
		if (node.kind === 'exit') return m.visitor_node_exit();
		return node.route ?? '';
	}

	function color(node: VisitorPathNode) {
		return node.kind === 'route' ? chartColor(node.step - 1) : 'var(--muted-foreground)';
	}

	const columnsPerPage = 12;
	const stride = columnsPerPage - 1;
	let stepPage = $state(0);
	const lastStep = $derived(paths.nodes.at(-1)?.step ?? 1);
	const pageCount = $derived(Math.max(1, Math.ceil((lastStep - 1) / stride)));
	const firstStep = $derived(stepPage * stride + 1);
	const endStep = $derived(Math.min(lastStep, firstStep + stride));
	const unit = $derived.by(() => {
		const columns: { count: number; sessions: number }[] = [];
		for (const node of paths.nodes) {
			const column = (columns[node.step - 1] ??= { count: 0, sessions: 0 });
			column.count++;
			column.sessions += node.sessions;
		}
		let scale = Infinity;
		for (const column of columns) {
			scale = Math.min(scale, (bodyHeight - (column.count - 1) * gap) / column.sessions);
		}
		return scale;
	});
	const visibleNodes = $derived.by(() => {
		const result: { id: number; node: VisitorPathNode }[] = [];
		for (const [id, node] of paths.nodes.entries()) {
			if (node.step > endStep) break;
			if (node.step >= firstStep) result.push({ id, node });
		}
		return result;
	});
	const visibleLinks = $derived(
		paths.links.filter(
			(link) =>
				paths.nodes[link.source].step >= firstStep && paths.nodes[link.target].step <= endStep
		)
	);
	const layout = $derived.by(() => {
		const steps = Array.from({ length: endStep - firstStep + 1 }, (_, index) => firstStep + index);
		const nextY = steps.map(() => top);
		const nodes: {
			x: number;
			y: number;
			height: number;
			incoming: number;
			outgoing: number;
		}[] = [];
		const firstId = visibleNodes[0]?.id ?? 0;
		for (const { node } of visibleNodes) {
			const index = node.step - firstStep;
			const height = node.sessions * unit;
			const x = index * columnWidth + 18;
			const y = nextY[index];
			nextY[index] += height + gap;
			nodes.push({ x, y, height, incoming: y, outgoing: y });
		}
		const links = visibleLinks.map((link) => {
			const source = nodes[link.source - firstId];
			const target = nodes[link.target - firstId];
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
		return { steps, nodes, links, firstId, width: steps.length * columnWidth };
	});
</script>

{#if pageCount > 1}
	<nav
		class="flex flex-wrap items-center justify-between gap-2"
		aria-label={m.visitor_nav_steps_aria()}
	>
		<span class="text-sm text-muted-foreground" aria-live="polite">
			{m.visitor_steps_range({
				first: number.format(firstStep),
				end: number.format(endStep),
				total: number.format(lastStep)
			})}
		</span>
		<div class="flex gap-2">
			<Button variant="outline" size="sm" disabled={stepPage === 0} onclick={() => stepPage--}>
				{m.visitor_prev_steps()}
			</Button>
			<Button
				variant="outline"
				size="sm"
				disabled={stepPage === pageCount - 1}
				onclick={() => stepPage++}
			>
				{m.visitor_next_steps()}
			</Button>
		</div>
	</nav>
{/if}

{#key stepPage}
	<!-- Keyboard users need a focusable scroll container. -->
	<!-- svelte-ignore a11y_no_noninteractive_tabindex -->
	<div
		class="overflow-x-auto rounded-lg border"
		role="region"
		aria-label={m.visitor_diagram_region_aria()}
		tabindex="0"
	>
		<svg
			role="img"
			aria-label={m.visitor_diagram_svg_aria({ count: number.format(paths.sessions) })}
			viewBox="0 0 {layout.width} {chartHeight}"
			width={layout.width}
			height={chartHeight}
			class="block max-w-none"
		>
			{#each layout.steps as step, i (step)}
				<text x={i * columnWidth + 18} y="26" class="fill-muted-foreground text-xs font-medium"
					>{step === 1 ? m.visitor_step_entry() : m.visitor_step_n({ step: String(step) })}</text
				>
			{/each}
			{#each visibleLinks as link, i (`${link.source}-${link.target}`)}
				<path
					d={layout.links[i]}
					fill={color(paths.nodes[link.source])}
					class="opacity-25 hover:opacity-60"
				>
					<title
						>{m.visitor_link_tooltip({
							from: label(paths.nodes[link.source]),
							to: label(paths.nodes[link.target]),
							count: number.format(link.sessions)
						})}</title
					>
				</path>
			{/each}
			{#each visibleNodes as { id, node } (id)}
				{@const { x, y, height } = layout.nodes[id - layout.firstId]}
				{@const name = label(node)}
				<g>
					<title>{m.visitor_node_tooltip({ name, count: number.format(node.sessions) })}</title>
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
{/key}

<details class="rounded-lg border px-4 py-3">
	<summary class="cursor-pointer text-sm font-medium">{m.visitor_transition_counts()}</summary>
	<div class="mt-3 overflow-x-auto">
		<table class="w-full text-left text-sm">
			<thead class="text-muted-foreground">
				<tr>
					<th scope="col" class="p-2">{m.visitor_col_step()}</th>
					<th scope="col" class="p-2">{m.visitor_col_from()}</th>
					<th scope="col" class="p-2">{m.visitor_col_to()}</th>
					<th scope="col" class="p-2 text-right">{m.visitor_col_sessions()}</th>
				</tr>
			</thead>
			<tbody>
				{#each visibleNodes.filter(({ node }) => node.step === 1) as { id, node } (id)}
					<tr class="border-t">
						<td class="p-2">1</td>
						<td class="p-2">{m.visitor_step_entry()}</td>
						<td class="p-2 font-mono [overflow-wrap:anywhere]">{label(node)}</td>
						<td class="p-2 text-right tabular-nums">{number.format(node.sessions)}</td>
					</tr>
				{/each}
				{#each visibleLinks as link (`${link.source}-${link.target}`)}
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
