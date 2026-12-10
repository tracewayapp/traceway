<script lang="ts">
	import SpanTypeIcon from './span-type-icon.svelte';
	import {
		SPAN_ERROR_COLOR,
		spanBarFill,
		spanBarInk,
		spanBarLabelChip,
		spanIconColor
	} from '$lib/utils/span-colors';
	import {
		SPAN_TYPE_LABEL,
		fittingTicks,
		flameBlocks,
		formatSpanMs,
		spanTickShift,
		type SpanModel,
		type SpanNode
	} from '$lib/utils/span-model';
	import * as m from '$lib/paraglide/messages';

	// Flame layout: one band per nesting depth, the whole trace across the width.
	type Props = {
		model: SpanModel;
		pickedKey: string | null;
		selectedKey: string | null;
		onpick: (node: SpanNode, byKeyboard?: boolean) => void;
	};
	let { model, pickedKey, selectedKey, onpick }: Props = $props();

	const ROW = 24;
	// A trace of thousands of spans is mostly slivers. The widest are drawn, and the rest are counted below.
	const MAX_BLOCKS = 2500;
	const pct = (ms: number) => (ms / model.totalMs) * 100;

	let width = $state(0);
	const scale = $derived((width || 1000) / 100);
	const ticks = $derived(fittingTicks(model.major, model.totalMs, width));

	const marked = $derived(
		[pickedKey, selectedKey].flatMap((key) => (key && model.byKey.get(key)) || [])
	);
	const blocks = $derived(flameBlocks(model, marked, MAX_BLOCKS));
	const drawn = $derived(blocks.drawn);
	const lanes = $derived(blocks.lanes);
	const depth = $derived.by(() => {
		let deepest = 0;
		for (const node of drawn) deepest = Math.max(deepest, lanes.get(node.key) ?? 0);
		return deepest + 1;
	});

	let hovered = $state<SpanNode | null>(null);
	let cursorMs = $state<number | null>(null);
	let chart = $state<HTMLDivElement>();

	// The span under the pointer; without one, the open span, else the first error or the root.
	const shown = $derived(
		hovered ??
			(pickedKey ? model.byKey.get(pickedKey) : undefined) ??
			model.nodes.find((node) => node.error) ??
			model.roots[0]
	);

	function onpointermove(event: PointerEvent) {
		if (event.pointerType !== 'mouse' || !chart) return;
		const rect = chart.getBoundingClientRect();
		const position = (event.clientX - rect.left) / (rect.width || 1);
		cursorMs = position >= 0 && position <= 1 ? position * model.totalMs : null;
	}
</script>

<div class="font-mono text-xs" bind:clientWidth={width}>
	<div class="relative h-7">
		{#each ticks as tick (tick.ms)}
			<span
				class="absolute top-1/2 text-[11px] whitespace-nowrap text-muted-foreground"
				style="left: {pct(tick.ms)}%; transform: translate({spanTickShift(tick.ms, model.totalMs) *
					100}%, -50%)">{tick.label}</span
			>
		{/each}
		{#if cursorMs !== null}
			<span
				class="absolute top-1/2 z-10 -translate-x-1/2 -translate-y-1/2 rounded-md border bg-popover px-1.5 py-0.5 text-[11px] whitespace-nowrap text-popover-foreground shadow-md"
				style="left: {pct(cursorMs)}%">{formatSpanMs(cursorMs)}</span
			>
		{/if}
	</div>

	<div
		bind:this={chart}
		class="relative"
		style="height: {Math.max(depth * ROW, 40)}px"
		role="presentation"
		{onpointermove}
		onpointerleave={() => (cursorMs = null)}
	>
		<div class="pointer-events-none absolute inset-0">
			{#each model.major as tick (tick.ms)}
				<div class="grid-line absolute inset-y-0" style="left: {pct(tick.ms)}%"></div>
			{/each}
			{#each model.minor as ms (ms)}
				<div class="grid-line minor absolute inset-y-0" style="left: {pct(ms)}%"></div>
			{/each}
			{#if cursorMs !== null}
				<div class="cursor-line absolute inset-y-0 z-10" style="left: {pct(cursorMs)}%"></div>
			{/if}
		</div>
		{#each drawn as node (node.key)}
			{@const share = pct(node.durMs)}
			{@const px = share * scale}
			<button
				type="button"
				class={[
					'wf-block absolute flex cursor-pointer items-center gap-1 overflow-hidden px-1',
					pickedKey === node.key && 'picked',
					selectedKey === node.key && 'selected'
				]}
				style="top: {(lanes.get(node.key) ?? 0) * ROW + 1}px; height: {ROW - 2}px; left: {pct(
					node.startMs
				)}%; width: calc({share}% - 1px); min-width: 2px; background: {spanBarFill(
					node
				)}; color: {spanBarInk(node)}"
				aria-label="{node.error ? m.spans_error_prefix() : ''}{node.label}, {formatSpanMs(
					node.durMs
				)}"
				aria-current={selectedKey === node.key ? 'true' : undefined}
				data-span-key={node.key}
				onmouseenter={() => (hovered = node)}
				onmouseleave={() => (hovered = null)}
				onclick={(event) => onpick(node, event.detail === 0)}
			>
				{#if px > 22}
					<SpanTypeIcon type={node.type} kind={node.span.spanKind} class="h-3 w-3 shrink-0" />
				{/if}
				{#if px > 56}
					<span class="truncate text-[11px] font-medium" style={spanBarLabelChip(node)}
						>{node.label}</span
					>
				{/if}
				{#if px > 170}
					<span
						class={['ml-auto shrink-0 text-[10px]', node.error ? 'ml-2' : 'pl-2 opacity-70']}
						style={spanBarLabelChip(node)}>{formatSpanMs(node.durMs)}</span
					>
				{/if}
			</button>
		{/each}
	</div>

	{#if shown}
		<div
			class="mt-3 flex flex-wrap items-center gap-x-3 gap-y-1 border-t border-border pt-2.5 font-sans text-[11px]"
		>
			<span class="inline-flex items-center gap-1.5" style="color: {spanIconColor(shown)}">
				<SpanTypeIcon type={shown.type} kind={shown.span.spanKind} class="h-3.5 w-3.5" />
				<span class="font-medium">{SPAN_TYPE_LABEL[shown.type]}</span>
			</span>
			<span class="max-w-full min-w-0 truncate font-mono text-xs sm:max-w-[46ch]"
				>{shown.label}</span
			>
			{#if shown.status}
				<span class="font-mono" style={+shown.status >= 400 ? `color: ${SPAN_ERROR_COLOR}` : ''}
					>{shown.status}</span
				>
			{/if}
			{#if shown.service}<span class="text-muted-foreground">{shown.service}</span>{/if}
			<span class="ml-auto font-mono text-muted-foreground"
				>+{formatSpanMs(shown.startMs)} · {formatSpanMs(shown.durMs)} · {formatSpanMs(shown.selfMs)}
				{m.spans_self_suffix()}</span
			>
		</div>
	{/if}
	{#if drawn.length < model.nodes.length}
		<p class="mt-2 font-sans text-[11px] text-muted-foreground">
			{m.spans_flame_truncated({
				drawn: drawn.length.toLocaleString(),
				total: model.nodes.length.toLocaleString()
			})}
		</p>
	{/if}
</div>

<style>
	.wf-block {
		border-radius: 2px;
		text-align: left;
	}
	.wf-block.selected {
		outline: 1.5px solid var(--primary);
		outline-offset: 0;
		z-index: 1;
	}
	.wf-block:hover,
	.wf-block.picked {
		outline: 1.5px solid var(--foreground);
		outline-offset: 0;
		z-index: 2;
	}
	.grid-line {
		border-left: 1px dotted color-mix(in oklab, var(--foreground) 22%, transparent);
	}
	.grid-line.minor {
		border-left-color: color-mix(in oklab, var(--foreground) 11%, transparent);
	}
	.cursor-line {
		border-left: 1px solid color-mix(in oklab, var(--foreground) 45%, transparent);
	}
</style>
