<script lang="ts">
	import { Database, Globe, ListEnd } from '@lucide/svelte';
	import FrameworkIcon from '$lib/components/framework-icon.svelte';
	import { projectsState } from '$lib/state/projects.svelte';
	import { formatDurationMs } from '$lib/utils/formatters';
	import { formatRate, rateUnit } from '$lib/utils/service-map-packets';
	import { serviceMapView } from '$lib/state/service-map-view.svelte';
	import {
		BADLY_FAILING_SHARE,
		connectedTo,
		edgeKey,
		FAILING_SHARE,
		failedShare,
		formatFailedShare,
		layoutServiceMap,
		TILE_NAME_WIDTH,
		TILE_SIZE,
		type ServiceMap,
		type ServiceMapNode
	} from '$lib/utils/service-map';
	import { callsLabel, serviceMapNames } from './names';
	import ServiceMapPackets from './service-map-packets.svelte';
	import ServiceMapViewport from './service-map-viewport.svelte';
	import * as m from '$lib/paraglide/messages';

	interface Props {
		map: Pick<ServiceMap, 'nodes' | 'edges'>;
		// A node's id or an edge's key.
		selected?: string | null;
		onSelect: (key: string) => void;
		// The map of one request: every connection says how often and how long, and any failure counts.
		single?: boolean;
		// How long the counts were collected, for the rates on the tiles. The map of one request has none.
		rangeSeconds?: number;
	}

	let { map, selected = null, onSelect, single = false, rangeSeconds = 0 }: Props = $props();

	const markerId = $props.id();

	let width = $state(0);
	const layout = $derived(
		layoutServiceMap(map, width, { style: serviceMapView.style, labelled: single })
	);
	const names = $derived(serviceMapNames(map.nodes));
	const edges = $derived(new Map(map.edges.map((edge) => [edgeKey(edge), edge])));

	// The selection with what belongs to it; the rest of the map fades. In one trace that is the whole way of the
	// request, from where it started to the last call.
	const lit = $derived(selected ? connectedTo(map, selected, single) : null);

	function failing(counts: { calls: number; errors: number }): boolean {
		return single ? counts.errors > 0 : failedShare(counts) >= FAILING_SHARE;
	}

	function projectOf(node: ServiceMapNode) {
		return projectsState.projects.find((project) => project.id === node.projectId);
	}

	const unit = $derived(
		rateUnit(Math.max(0, ...map.nodes.map((node) => node.calls)), rangeSeconds)
	);
	function tileCount(node: ServiceMapNode): string {
		if (single) return `${node.calls.toLocaleString()}×`;
		const count = formatRate(node.calls, rangeSeconds, unit);
		return unit === 'minute'
			? m.spans_map_rate_minute({ count })
			: m.spans_map_rate_hour({ count });
	}

	type Tone = 'failed' | 'failing' | 'ok';
	function toneOf(node: ServiceMapNode): Tone {
		if (!failing(node)) return 'ok';
		return single || failedShare(node) >= BADLY_FAILING_SHARE ? 'failed' : 'failing';
	}
	const tones = $derived(new Map(map.nodes.map((node) => [node.id, toneOf(node)])));
	const TILE_TONE: Record<Tone, string> = {
		failed: 'border-red-600 bg-red-600 text-white',
		failing: 'border-amber-500 bg-amber-100 dark:border-amber-500/70 dark:bg-amber-500/20',
		ok: 'bg-muted/60 dark:bg-background'
	};
	const DOT_TONE: Record<Tone, string> = {
		failed: 'bg-red-600',
		failing: 'bg-amber-500',
		ok: 'bg-muted-foreground/70'
	};

	// What a card says in words, for the tile that has no room for it.
	function details(node: ServiceMapNode): string {
		const { title, project } = names.get(node.id)!;
		const parts = [title, node.kind === 'service' ? project : '', callsLabel(node.calls)];
		if (single && node.roots > 0) parts.push(m.spans_map_starts_here());
		if (node.errors > 0) parts.push(m.spans_map_failed({ percent: formatFailedShare(node) }));
		return parts.filter(Boolean).join(' · ');
	}

	const boxClass = (id: string) =>
		`absolute flex flex-col justify-center rounded-lg border bg-background text-left transition-opacity focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none ${
			selected === id
				? 'border-primary ring-1 ring-primary dark:border-white/60 dark:ring-white/60'
				: 'hover:border-foreground/40'
		} ${lit && !lit.has(id) ? 'opacity-35' : ''}`;
	const failedClass = 'font-medium text-red-600 dark:text-red-400';
</script>

{#snippet icon(node: ServiceMapNode, className: string)}
	{#if node.kind === 'service'}
		<FrameworkIcon
			framework={projectOf(node)?.framework ?? ''}
			class="size-4 shrink-0 {className}"
		/>
	{:else if node.kind === 'database'}
		<Database class="size-4 shrink-0 text-muted-foreground {className}" />
	{:else if node.kind === 'queue'}
		<ListEnd class="size-4 shrink-0 text-muted-foreground {className}" />
	{:else}
		<Globe class="size-4 shrink-0 text-muted-foreground {className}" />
	{/if}
{/snippet}

{#snippet card(node: ServiceMapNode)}
	{@const box = layout.nodes.get(node.id)!}
	{@const name = names.get(node.id)!}
	<button
		type="button"
		class="{boxClass(node.id)} px-3"
		style="left:{box.x}px;top:{box.y}px;width:{box.width}px;height:{box.height}px"
		aria-pressed={selected === node.id}
		title={name.title}
		data-node={name.title}
		onclick={() => onSelect(node.id)}
	>
		<span class="flex w-full min-w-0 items-center gap-2 text-sm">
			{@render icon(node, '')}
			<span class="truncate {node.kind === 'service' ? 'font-semibold' : 'font-medium'}">
				{name.title}
			</span>
		</span>
		{#if node.kind === 'service'}
			<span class="w-full truncate text-xs text-muted-foreground">
				{single && node.roots > 0 ? m.spans_map_starts_here() : name.project}
			</span>
		{/if}
		<span class="flex w-full gap-2 text-xs text-muted-foreground tabular-nums">
			<span class="truncate">{callsLabel(node.calls)}</span>
			{#if node.errors > 0}
				<span class="shrink-0 {failing(node) ? failedClass : ''}">
					{m.spans_map_failed({ percent: formatFailedShare(node) })}
				</span>
			{/if}
		</span>
	</button>
{/snippet}

{#snippet tile(node: ServiceMapNode)}
	{@const box = layout.nodes.get(node.id)!}
	{@const tone = tones.get(node.id)!}
	<button
		type="button"
		class="group absolute flex flex-col items-center gap-1 transition-opacity focus-visible:outline-none {lit &&
		!lit.has(node.id)
			? 'opacity-35'
			: ''}"
		style="left:{box.x -
			(TILE_NAME_WIDTH - box.width) /
				2}px;top:{box.y}px;width:{TILE_NAME_WIDTH}px;height:{box.height}px"
		aria-pressed={selected === node.id}
		aria-label={details(node)}
		title={details(node)}
		data-node={names.get(node.id)!.title}
		data-tone={tone}
		onclick={() => onSelect(node.id)}
	>
		<span
			class="flex shrink-0 flex-col items-center justify-center gap-1 rounded-xl border group-focus-visible:ring-2 group-focus-visible:ring-ring {TILE_TONE[
				tone
			]} {selected === node.id
				? 'ring-2 ring-primary ring-offset-2 ring-offset-card dark:ring-white/60'
				: 'group-hover:border-foreground/40'}"
			style="width:{TILE_SIZE}px;height:{TILE_SIZE}px"
		>
			{@render icon(node, tone === 'failed' ? 'brightness-0 invert' : '')}
			<span class="text-xs leading-4 font-semibold whitespace-nowrap tabular-nums">
				{tileCount(node)}
			</span>
		</span>
		<span class="max-w-full truncate rounded bg-card px-1 text-[13px] leading-5 font-medium">
			{names.get(node.id)!.title}
		</span>
	</button>
{/snippet}

{#snippet drawing()}
	<div class="relative" style="width:{layout.width}px;height:{layout.height}px">
		<svg class="absolute inset-0" width={layout.width} height={layout.height} aria-hidden="true">
			<defs>
				{#each ['ok', 'failing'] as tone (tone)}
					<marker
						id="{markerId}-{tone}"
						viewBox="0 0 8 8"
						refX="7"
						refY="4"
						markerWidth="8"
						markerHeight="8"
						markerUnits="userSpaceOnUse"
						orient="auto"
					>
						<path
							d="M0 0.5 L8 4 L0 7.5 Z"
							class={tone === 'ok' ? 'fill-muted-foreground' : 'fill-red-600'}
						/>
					</marker>
				{/each}
			</defs>
			{#each layout.edges as placed (placed.key)}
				{@const bad = failing(edges.get(placed.key)!)}
				<!-- Without the dots, the arrowhead says which way and the color says what fails. -->
				<path
					d={placed.path}
					fill="none"
					class="transition-opacity {serviceMapView.moving
						? 'stroke-primary/30 dark:stroke-(--cobalt-text)/35'
						: bad
							? 'stroke-red-600'
							: 'stroke-muted-foreground/50'}"
					stroke-width="1.5"
					opacity={lit && !lit.has(placed.key) ? 0.2 : 1}
					marker-end={serviceMapView.moving
						? undefined
						: `url(#${markerId}-${bad ? 'failing' : 'ok'})`}
				/>
			{/each}
		</svg>
		{#if serviceMapView.moving}
			<ServiceMapPackets edges={map.edges} {layout} {lit} {single} />
		{/if}

		{#each map.nodes as node (node.id)}
			{#if serviceMapView.style === 'tiles'}{@render tile(node)}{:else}{@render card(node)}{/if}
		{/each}

		{#if single}
			{#each layout.edges as placed (placed.key)}
				{@const edge = edges.get(placed.key)!}
				<button
					type="button"
					class="absolute -translate-x-1/2 -translate-y-1/2 rounded border bg-card px-1.5 py-px text-xs whitespace-nowrap tabular-nums transition-opacity focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none {selected ===
					placed.key
						? 'border-primary dark:border-white/60'
						: 'hover:border-foreground/40'} {lit && !lit.has(placed.key)
						? 'opacity-35'
						: ''} {failing(edge) ? failedClass : 'text-muted-foreground'}"
					style="left:{placed.label.x}px;top:{placed.label.y}px"
					aria-pressed={selected === placed.key}
					aria-label={m.spans_map_connection_aria({
						from: names.get(edge.from)!.title,
						to: names.get(edge.to)!.title,
						calls: callsLabel(edge.calls),
						duration: m.spans_map_average({ duration: formatDurationMs(edge.avgMs) }),
						failed: formatFailedShare(edge)
					})}
					onclick={() => onSelect(placed.key)}
				>
					{#if edge.calls > 1}{edge.calls.toLocaleString()}× ·
					{/if}{formatDurationMs(edge.avgMs)}
				</button>
			{/each}
		{/if}
	</div>
{/snippet}

<div
	class={serviceMapView.style === 'tiles' ? '' : 'overflow-x-auto'}
	bind:clientWidth={width}
	role="group"
	aria-label={m.spans_map_aria()}
	data-testid="service-map"
	data-style={serviceMapView.style}
>
	{#if width > 0}
		{#if serviceMapView.style === 'tiles'}
			<ServiceMapViewport {layout} available={width} tone={(id) => DOT_TONE[tones.get(id)!]}>
				{@render drawing()}
			</ServiceMapViewport>
		{:else}
			{@render drawing()}
		{/if}
	{/if}
</div>
