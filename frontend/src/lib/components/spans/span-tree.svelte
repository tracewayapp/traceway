<script lang="ts">
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import CircleAlert from '@lucide/svelte/icons/circle-alert';
	import Unlink from '@lucide/svelte/icons/unlink';
	import SpanTypeIcon from './span-type-icon.svelte';
	import type { SpanViewerConfig } from '$lib/state/span-viewer.svelte';
	import {
		SPAN_ERROR_COLOR,
		spanBarColor,
		spanBarFill,
		spanBarInk,
		spanBarLabelChip,
		spanHatch,
		spanIconColor,
		spanServiceColor
	} from '$lib/utils/span-colors';
	import {
		MAX_SPAN_INDENT,
		SPAN_LABEL_CHAR_PX,
		SPAN_TYPE_LABEL,
		fittingTicks,
		formatSpanMs,
		spanTickShift,
		type SpanModel,
		type SpanNode,
		type SpanTreeLine
	} from '$lib/utils/span-model';
	import * as m from '$lib/paraglide/messages';

	type Props = {
		model: SpanModel;
		lines: SpanTreeLine[];
		config: SpanViewerConfig;
		// On a narrow screen a row is two lines, the name above its bar, so the bar keeps the whole width.
		compact: boolean;
		pickedKey: string | null;
		selectedKey: string | null;
		traceId: string;
		missingParentLabel: string;
		ontoggle: (node: SpanNode) => void;
		// byKeyboard: the click came from Enter or Space on the row's button, not from a pointer.
		onpick: (node: SpanNode, byKeyboard?: boolean) => void;
	};
	let {
		model,
		lines,
		config,
		compact,
		pickedKey,
		selectedKey,
		traceId,
		missingParentLabel,
		ontoggle,
		onpick
	}: Props = $props();

	const ROW = $derived(compact ? 42 : 28);
	const BAR = $derived(compact ? 8 : 14);
	const COMPACT_INDENT = 10;
	const COMPACT_MAX_INDENT = 8;

	// Rows are tinted by service as soon as a trace crosses services.
	const bands = $derived(model.services.length > 1);
	const pct = (ms: number) => (ms / model.totalMs) * 100;

	// Parent box: behind the rows of everything a span contains, as wide as the span is long.
	const boxes = $derived.by(() => {
		if (!config.parentBox) return [];
		const out: { node: SpanNode; top: number; height: number }[] = [];
		const open: { node: SpanNode; row: number }[] = [];
		const close = (until: number) => {
			const { node, row } = open.pop()!;
			if (until > row) out.push({ node, top: row * ROW + 2, height: (until - row + 1) * ROW - 4 });
		};
		lines.forEach((line, row) => {
			while (open.length && open[open.length - 1].node.depth >= line.node.depth) close(row - 1);
			if (line.node.children.length && !line.folded) open.push({ node: line.node, row });
		});
		while (open.length) close(lines.length - 1);
		return out;
	});

	// A deep trace narrows every indent step alike, so the name column keeps room for names.
	const indentLevels = $derived(
		Math.min(
			MAX_SPAN_INDENT,
			model.nodes.reduce((deepest, node) => Math.max(deepest, node.depth), 1)
		)
	);

	let track = $state<HTMLDivElement>();
	let trackWidth = $state(0);
	let cursorMs = $state<number | null>(null);
	const ticks = $derived(fittingTicks(model.major, model.totalMs, trackWidth));

	// A duration goes after its bar where it fits, else before it, else over the end of the track.
	function labelSide(left: number, end: number, text: string): 'after' | 'before' | 'over' {
		const needed = ((text.length * SPAN_LABEL_CHAR_PX + 12) / (trackWidth || 600)) * 100;
		return 100 - end >= needed ? 'after' : left >= needed ? 'before' : 'over';
	}

	function onpointermove(event: PointerEvent) {
		if (event.pointerType !== 'mouse' || !track) return;
		const rect = track.getBoundingClientRect();
		const position = (event.clientX - rect.left) / (rect.width || 1);
		cursorMs = position >= 0 && position <= 1 ? position * model.totalMs : null;
	}
</script>

{#snippet label(line: SpanTreeLine)}
	{@const node = line.node}
	{#if node.children.length}
		<button
			type="button"
			class="wf-toggle mr-2 flex shrink-0 cursor-pointer items-center justify-center"
			style="color: {spanIconColor(node)}"
			aria-label={line.folded ? m.spans_expand_children() : m.spans_collapse_children()}
			aria-expanded={!line.folded}
			title={line.folded
				? m.spans_click_to_expand({ type: SPAN_TYPE_LABEL[node.type] })
				: m.spans_click_to_collapse({ type: SPAN_TYPE_LABEL[node.type] })}
			onclick={(event) => {
				event.stopPropagation();
				ontoggle(node);
			}}
		>
			<SpanTypeIcon type={node.type} kind={node.span.spanKind} class="wf-type h-3.5 w-3.5" />
			{#if line.folded}
				<ChevronRight class="wf-chevron h-3.5 w-3.5" aria-hidden="true" />
			{:else}
				<ChevronDown class="wf-chevron h-3.5 w-3.5" aria-hidden="true" />
			{/if}
		</button>
	{:else}
		<span
			class="mr-2 flex shrink-0"
			style="color: {spanIconColor(node)}"
			title={SPAN_TYPE_LABEL[node.type]}
		>
			<SpanTypeIcon type={node.type} kind={node.span.spanKind} />
		</span>
	{/if}
	<div class="flex min-w-0 flex-1 items-center gap-2">
		{#if node.missingParent}
			<Unlink
				class="h-3 w-3 shrink-0 text-muted-foreground"
				role="img"
				aria-label={missingParentLabel}
			/>
		{/if}
		<button
			type="button"
			class="min-w-[4ch] cursor-pointer truncate text-left"
			style={node.error ? `color: ${SPAN_ERROR_COLOR}` : ''}
			title={node.label}
			>{#if node.error}<span class="sr-only">{m.spans_error_prefix()}</span
				>{/if}{node.label}</button
		>
		{#if node.status}
			<span
				class="shrink-0"
				style="color: {+node.status >= 400 ? SPAN_ERROR_COLOR : 'var(--muted-foreground)'}"
				>{node.status}</span
			>
		{/if}
		{#if bands && node.serviceHop && !compact}
			<span
				class="hidden min-w-[6ch] shrink-[100] truncate rounded-[3px] px-1 py-px font-sans text-[10px] ring-1 ring-border @min-[320px]:block"
				title={node.service}
				style="color: color-mix(in oklab, {spanServiceColor(
					node.serviceIndex
				)} 70%, var(--foreground))">{node.service}</span
			>
		{/if}
		{#if line.folded}
			<button
				type="button"
				class="inline-flex shrink-0 cursor-pointer items-center gap-1 rounded-full bg-muted px-1.5 py-px text-[10px] text-muted-foreground hover:bg-muted-foreground/20 hover:text-foreground"
				aria-label={node.descendants === 1
					? m.spans_show_hidden_one({ count: node.descendants })
					: m.spans_show_hidden_many({ count: node.descendants })}
				onclick={(event) => {
					event.stopPropagation();
					ontoggle(node);
				}}
			>
				{#if node.errorBelow}
					<CircleAlert
						class="h-2.5 w-2.5 text-destructive"
						role="img"
						aria-label={m.spans_error_in_hidden()}
					/>
				{/if}+{node.descendants.toLocaleString()}
			</button>
		{/if}
	</div>
{/snippet}

{#snippet bar(node: SpanNode, labelled: boolean)}
	{@const left = pct(node.startMs)}
	{@const width = pct(node.durMs)}
	{@const end = left + width}
	{@const color = spanBarColor(node)}
	{@const self =
		config.selfTime && node.children.length
			? ` · ${formatSpanMs(node.selfMs)} ${m.spans_self_suffix()}`
			: ''}
	{@const side = labelSide(left, end, formatSpanMs(node.durMs) + self)}
	{#if config.selfTime}
		<div
			class="absolute top-1/2 -translate-y-1/2"
			style="left: {left}%; width: {width}%; min-width: 2px; height: {BAR}px; background: color-mix(in oklab, {color} 26%, transparent)"
		></div>
		{#each node.selfSegments as [from, to] (from)}
			<div
				class="absolute top-1/2 -translate-y-1/2"
				style="left: {pct(from)}%; width: {pct(
					to - from
				)}%; min-width: 1px; height: {BAR}px; background: {node.error ? spanHatch(color) : color}"
			></div>
		{/each}
	{:else}
		<div
			class="absolute top-1/2 flex -translate-y-1/2 items-center justify-end overflow-hidden"
			style="left: {left}%; width: {width}%; min-width: 2px; height: {BAR}px; background: {spanBarFill(
				node
			)}; color: {spanBarInk(node)}"
		>
			{#if labelled && width > 62}
				<span
					class={['text-[11px] font-medium', node.error ? 'mr-0.5' : 'pr-1.5']}
					style={spanBarLabelChip(node)}>{formatSpanMs(node.durMs)}</span
				>
			{/if}
		</div>
	{/if}
	{#if labelled && (width <= 62 || config.selfTime)}
		<span
			class="absolute top-1/2 -translate-y-1/2 text-[11px] whitespace-nowrap"
			style="{side === 'after'
				? `left: calc(${end}% + 6px)`
				: side === 'before'
					? `right: calc(${100 - left}% + 6px)`
					: 'right: 6px; padding: 1px 5px; border-radius: 3px; background: var(--card)'}; color: {node.error
				? SPAN_ERROR_COLOR
				: 'var(--muted-foreground)'}"
			>{formatSpanMs(node.durMs)}{#if self}<span class="opacity-60">{self}</span>{/if}</span
		>
	{/if}
{/snippet}

<div
	class={['wf-tree font-mono text-xs', compact && 'compact']}
	style="--wf-levels: {indentLevels}"
>
	<div class="flex h-7 items-center">
		{#if !compact}
			<div
				class="wf-name shrink-0 truncate pr-3 pl-1 text-[11px] tracking-[0.08em] text-muted-foreground uppercase"
			>
				{#if traceId}{m.spans_col_trace()}
					<span class="tracking-normal normal-case">{traceId.slice(0, 16)}…</span>{/if}
			</div>
		{/if}
		<div class="relative h-full min-w-0 flex-1">
			<div class="wf-inset absolute inset-y-0">
				{#each ticks as tick (tick.ms)}
					<span
						class="absolute top-1/2 text-[11px] whitespace-nowrap text-muted-foreground"
						style="left: {pct(tick.ms)}%; transform: translate({spanTickShift(
							tick.ms,
							model.totalMs
						) * 100}%, -50%)">{tick.label}</span
					>
				{/each}
				{#if cursorMs !== null}
					<span
						class="absolute top-1/2 z-10 -translate-x-1/2 -translate-y-1/2 rounded-md border bg-popover px-1.5 py-0.5 text-[11px] whitespace-nowrap text-popover-foreground shadow-md"
						style="left: {pct(cursorMs)}%">{formatSpanMs(cursorMs)}</span
					>
				{/if}
			</div>
		</div>
	</div>

	<div
		class="relative"
		role="presentation"
		{onpointermove}
		onpointerleave={() => (cursorMs = null)}
	>
		<div
			bind:this={track}
			bind:clientWidth={trackWidth}
			class="wf-track pointer-events-none absolute inset-y-0"
		>
			{#each boxes as box (box.node.key)}
				{@const color = spanBarColor(box.node)}
				<div
					class="absolute rounded-[3px]"
					style="top: {box.top}px; height: {box.height}px; left: calc({pct(
						box.node.startMs
					)}% - 3px); width: calc({pct(
						box.node.durMs
					)}% + 6px); background: color-mix(in oklab, {color} 8%, transparent); box-shadow: inset 0 0 0 1px color-mix(in oklab, {color} 26%, transparent)"
				></div>
			{/each}
			{#each model.major as tick (tick.ms)}
				<div class="wf-grid absolute inset-y-0" style="left: {pct(tick.ms)}%"></div>
			{/each}
			{#each model.minor as ms (ms)}
				<div class="wf-grid minor absolute inset-y-0" style="left: {pct(ms)}%"></div>
			{/each}
			{#if cursorMs !== null}
				<div class="wf-cursor absolute inset-y-0" style="left: {pct(cursorMs)}%"></div>
			{/if}
		</div>

		{#each lines as line (line.node.key)}
			{@const node = line.node}
			<!-- The name inside the row is a button, which is what the keyboard reaches. -->
			<!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
			<div
				class={[
					'wf-row relative cursor-pointer',
					!compact && 'flex items-center',
					selectedKey === node.key && 'selected',
					pickedKey === node.key && 'picked'
				]}
				style="height: {ROW}px; {bands && node.service
					? `background-image: linear-gradient(color-mix(in oklab, ${spanServiceColor(node.serviceIndex)} 8%, transparent) 0 0)`
					: ''}"
				aria-current={selectedKey === node.key ? 'true' : undefined}
				data-span-key={node.key}
				onclick={(event) => onpick(node, event.detail === 0)}
			>
				{#if bands && node.service}
					<span
						class="absolute inset-y-0 left-0 w-[3px]"
						style="background: {spanServiceColor(node.serviceIndex)}"
					></span>
				{/if}
				{#if compact}
					<div
						class="flex h-[24px] items-center pr-3"
						style="padding-left: {(bands ? 12 : 8) +
							Math.min(node.depth, COMPACT_MAX_INDENT) * COMPACT_INDENT}px"
					>
						{@render label(line)}
						<span
							class="ml-2 shrink-0 text-[11px]"
							style="color: {node.error ? SPAN_ERROR_COLOR : 'var(--muted-foreground)'}"
							>{formatSpanMs(node.durMs)}</span
						>
					</div>
					<div class="wf-inset relative h-[12px]">
						{@render bar(node, false)}
					</div>
				{:else}
					<!-- A container, so the service label of a hop can step aside when the column is narrow. -->
					<div
						class={[
							'wf-name @container flex h-full shrink-0 items-center pr-3',
							bands ? 'pl-3' : 'pl-1'
						]}
					>
						{#each line.guides as guide, level (level)}
							<span class={['wf-guide', guide && 'on']}></span>
						{/each}
						{#if node.depth > 0}
							<span class={['wf-guide elbow on', line.last && 'last']}></span>
						{/if}
						{@render label(line)}
					</div>
					<div class="relative h-full min-w-0 flex-1">
						<div class="wf-inset absolute inset-y-0">
							{@render bar(node, true)}
						</div>
					</div>
				{/if}
			</div>
		{/each}
	</div>
</div>

<style>
	.wf-tree {
		--wf-name: clamp(220px, 34%, 400px);
	}
	.wf-name {
		width: var(--wf-name);
	}
	.wf-inset {
		left: 12px;
		right: 16px;
	}
	.wf-track {
		left: calc(var(--wf-name) + 12px);
		right: 16px;
	}
	.compact .wf-inset {
		margin: 0 12px;
		left: 0;
		right: 0;
	}
	.compact .wf-track {
		left: 12px;
		right: 12px;
	}
	.wf-row:hover {
		background-color: color-mix(in oklab, var(--foreground) 5%, transparent);
	}
	.wf-row.selected {
		background-color: color-mix(in oklab, var(--primary) 10%, transparent);
	}
	.wf-row.picked {
		background-color: color-mix(in oklab, var(--primary) 18%, transparent);
	}
	.wf-grid {
		border-left: 1px dotted color-mix(in oklab, var(--foreground) 22%, transparent);
	}
	.wf-grid.minor {
		border-left-color: color-mix(in oklab, var(--foreground) 11%, transparent);
	}
	.wf-cursor {
		border-left: 1px solid color-mix(in oklab, var(--foreground) 45%, transparent);
	}
	.wf-toggle :global(.wf-chevron) {
		display: none;
	}
	@media (hover: hover) {
		.wf-toggle:hover :global(.wf-type) {
			display: none;
		}
		.wf-toggle:hover :global(.wf-chevron) {
			display: block;
		}
	}
	/* The name column is a container: its indent steps share what a name of a dozen characters leaves over. */
	.wf-guide {
		position: relative;
		flex: none;
		width: clamp(7px, calc((100cqw - 120px) / var(--wf-levels)), 18px);
		align-self: stretch;
	}
	.wf-guide.on::before {
		content: '';
		position: absolute;
		left: 39%;
		top: 0;
		bottom: 0;
		border-left: 1px solid color-mix(in oklab, var(--foreground) 24%, transparent);
	}
	.wf-guide.elbow.last::before {
		bottom: 50%;
	}
	.wf-guide.elbow::after {
		content: '';
		position: absolute;
		left: 39%;
		right: 15%;
		top: 50%;
		border-top: 1px solid color-mix(in oklab, var(--foreground) 24%, transparent);
	}
</style>
