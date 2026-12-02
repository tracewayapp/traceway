<script lang="ts">
	import type { Span, SpanAttributeLoader } from '$lib/types/spans';
	import { onMount, tick, untrack } from 'svelte';
	import { SvelteSet } from 'svelte/reactivity';
	import ChevronsDownUp from '@lucide/svelte/icons/chevrons-down-up';
	import ChevronsUpDown from '@lucide/svelte/icons/chevrons-up-down';
	import * as Sheet from '$lib/components/ui/sheet';
	import { initiallyCollapsed, spanTreeKey } from '$lib/utils/span-tree';
	import {
		SPAN_TYPE_LABEL,
		buildSpanModel,
		formatSpanMs,
		spanTreeLines,
		type SpanNode
	} from '$lib/utils/span-model';
	import { SPAN_TYPE_COLOR, spanServiceColor, spanTypeIconColor } from '$lib/utils/span-colors';
	import { spanTraceHref } from '$lib/utils/span-explorer';
	import { resolveHref } from '$lib/utils/links';
	import { loadSpanViewerConfig, spanViewerConfig as config } from '$lib/state/span-viewer.svelte';
	import SpanTypeIcon from './span-type-icon.svelte';
	import SpanTree from './span-tree.svelte';
	import SpanFlame from './span-flame.svelte';
	import SpanDetails from './span-details.svelte';
	import SpanViewSettings from './span-view-settings.svelte';

	type Props = {
		spans: Span[];
		traceDuration: number;
		traceStartTime: string;
		// The trace the waterfall belongs to, for the link to the whole trace. Without it the first span names the trace.
		traceId?: string;
		rootSpanId?: string;
		linkTraces?: boolean;
		selectedSpanId?: string | null;
		// Set by a page whose spans arrive without attributes: the details ask for them when a span is opened.
		loadAttributes?: SpanAttributeLoader;
		missingParentLabel?: string;
		// Set by the whole trace view, whose spans come from every project of the organization.
		projectNames?: Record<string, string>;
	};

	let {
		spans: rawSpans,
		traceDuration,
		traceStartTime,
		traceId,
		rootSpanId,
		linkTraces = true,
		selectedSpanId = null,
		loadAttributes,
		missingParentLabel = 'Parent span is unavailable',
		projectNames
	}: Props = $props();

	onMount(() => {
		loadSpanViewerConfig();
	});

	const acrossProjects = $derived(!!projectNames);

	// Attributes fetched for the spans someone opened. An entry holds only for the span object it was fetched for, so a
	// newer version of the span is asked again.
	type Loaded = { span: Span; attributes: Record<string, string>; omitted: boolean };
	let loaded = $state.raw(new Map<string, Loaded>());
	let loadingKey = $state<string | null>(null);
	let failed = $state.raw<{ key: string; span: Span } | null>(null);

	const spans = $derived.by(() => {
		if (!loaded.size) return rawSpans;
		return rawSpans.map((span) => {
			const hit = loaded.get(spanTreeKey(span, acrossProjects));
			return hit && hit.span === span
				? { ...span, attributes: hit.attributes, attributesOmitted: hit.omitted }
				: span;
		});
	});

	const model = $derived(
		buildSpanModel(spans, { rootSpanId, acrossProjects, traceStartTime, traceDuration })
	);

	// A large trace opens with its widest nodes folded. What someone clicks is kept as the difference from that default,
	// so the default can follow the spans without an effect.
	const foldedByDefault = $derived(initiallyCollapsed(model.tree));
	const flipped = new SvelteSet<string>();
	const collapsed = $derived(
		new Set([
			...[...foldedByDefault].filter((key) => !flipped.has(key)),
			...[...flipped].filter((key) => !foldedByDefault.has(key))
		])
	);

	// A complete trace can hold thousands of spans. Rendering them all at once stalls the page.
	const ROW_PAGE = 500;
	let visibleRows = $state(ROW_PAGE);
	const lines = $derived(spanTreeLines(model, collapsed));
	const visibleLines = $derived(lines.length > visibleRows ? lines.slice(0, visibleRows) : lines);

	function toggle(node: SpanNode) {
		if (!flipped.delete(node.key)) flipped.add(node.key);
	}

	function flipExactly(keys: Iterable<string>) {
		flipped.clear();
		for (const key of keys) flipped.add(key);
		visibleRows = ROW_PAGE;
	}

	const expandAll = () => flipExactly(foldedByDefault);
	const collapseAll = () =>
		flipExactly([...model.tree.childrenById.keys()].filter((key) => !foldedByDefault.has(key)));

	let container = $state<HTMLDivElement>();
	let containerWidth = $state(0);
	// Beside the chart only where both fit. Below that the details slide over it: from the side, or from the bottom on a
	// phone.
	const DETAILS_BESIDE_MIN = 880;
	const COMPACT_MAX = 640;
	const besideFits = (width: number) => width === 0 || width >= DETAILS_BESIDE_MIN;
	const beside = $derived(besideFits(containerWidth));
	const compact = $derived(containerWidth > 0 && containerWidth < COMPACT_MAX);
	let windowWidth = $state(0);
	const sheetSide = $derived(windowWidth > 0 && windowWidth < COMPACT_MAX ? 'bottom' : 'right');

	let pickedKey = $state<string | null>(null);
	const picked = $derived(pickedKey ? model.byKey.get(pickedKey) : undefined);

	const selectedKey = $derived.by(() => {
		if (!selectedSpanId) return null;
		for (const node of model.nodes) if (node.span.spanId === selectedSpanId) return node.key;
		return null;
	});

	function reveal(node: SpanNode) {
		for (let parent = node.parent; parent; parent = parent.parent) {
			if (foldedByDefault.has(parent.key)) flipped.add(parent.key);
			else flipped.delete(parent.key);
		}
		const index = lines.findIndex((line) => line.node.key === node.key);
		visibleRows = Math.max(visibleRows, index + 1);
		tick().then(() => {
			const row = [...(container?.querySelectorAll('[data-span-key]') ?? [])].find(
				(element) => element.getAttribute('data-span-key') === node.key
			);
			row?.scrollIntoView?.({ block: 'nearest' });
		});
	}

	// The span a link points at is unfolded and, where the details sit beside the chart, opened.
	$effect(() => {
		const key = selectedKey;
		if (!key) return;
		untrack(() => {
			const node = model.byKey.get(key);
			if (!node) return;
			reveal(node);
			if (besideFits(container?.clientWidth ?? 0)) pickedKey = key;
		});
	});

	function pick(node: SpanNode) {
		pickedKey = pickedKey === node.key ? null : node.key;
	}

	function jump(node: SpanNode) {
		pickedKey = node.key;
		reveal(node);
	}

	async function ensureAttributes(node: SpanNode) {
		const span = node.span;
		if (!loadAttributes || span.attributes || span.attributesOmitted) return;
		if (loadingKey === node.key || (failed?.key === node.key && failed.span === span)) return;
		loadingKey = node.key;
		try {
			const result = await loadAttributes(span);
			loaded = new Map([
				...loaded,
				[
					node.key,
					{ span, attributes: result.attributes ?? {}, omitted: !!result.attributesOmitted }
				]
			]);
		} catch (e) {
			console.error(e);
			failed = { key: node.key, span };
		} finally {
			if (loadingKey === node.key) loadingKey = null;
		}
	}

	$effect(() => {
		const node = picked;
		if (node) untrack(() => ensureAttributes(node));
	});

	const attributeState = $derived(
		!picked
			? 'ready'
			: loadingKey === picked.key
				? 'loading'
				: failed?.key === picked.key && failed.span === picked.span
					? 'failed'
					: 'ready'
	);

	const wholeTraceHref = $derived.by(() => {
		if (!linkTraces) return undefined;
		if (traceId) return spanTraceHref({ traceId, spanId: '', recordedAt: traceStartTime });
		return rawSpans.length ? spanTraceHref(rawSpans[0]) : undefined;
	});

	const hiddenRows = $derived(config.layout === 'tree' ? lines.length - visibleLines.length : 0);

	function onkeydown(event: KeyboardEvent) {
		// A menu that was open has taken the key already, and closes alone.
		if (event.key === 'Escape' && !event.defaultPrevented && pickedKey && beside) pickedKey = null;
	}
</script>

<svelte:window {onkeydown} bind:innerWidth={windowWidth} />

{#snippet details(node: SpanNode, onclose?: () => void)}
	<SpanDetails
		{node}
		{model}
		{attributeState}
		projectName={projectNames?.[node.span.projectId]}
		traceHref={linkTraces ? spanTraceHref(node.span) : undefined}
		{missingParentLabel}
		onpick={jump}
		{onclose}
	/>
{/snippet}

<div bind:this={container} bind:clientWidth={containerWidth}>
	<!-- The legend, or the time breakdown in its place, and the view controls. -->
	<div class="mb-2 flex items-center gap-3">
		{#if config.breakdown}
			<div class="flex min-w-0 flex-1 flex-wrap items-baseline gap-x-3 text-xs">
				<span class="font-medium">Where the time went</span>
				<span class="truncate text-muted-foreground"
					>self time, {formatSpanMs(model.selfMs)} of work in {formatSpanMs(model.totalMs)}</span
				>
			</div>
		{:else}
			<div
				class="flex min-w-0 flex-1 flex-wrap gap-x-3.5 gap-y-1 text-[11px] text-muted-foreground"
			>
				{#each model.byType as entry (entry.type)}
					<span class="inline-flex items-center gap-1.5">
						<SpanTypeIcon
							type={entry.type}
							class="h-3 w-3"
							style="color: {spanTypeIconColor(entry.type)}"
						/>
						{SPAN_TYPE_LABEL[entry.type]}
						<span class="font-mono opacity-70">{entry.count.toLocaleString()}</span>
					</span>
				{/each}
			</div>
		{/if}
		<div class="flex shrink-0 items-center gap-0.5 self-start">
			{#if config.layout === 'tree' && model.tree.childrenById.size > 0}
				<button
					type="button"
					class="inline-flex h-7 w-7 cursor-pointer items-center justify-center rounded-md text-muted-foreground hover:bg-muted hover:text-foreground"
					title="Expand all"
					aria-label="Expand all"
					onclick={expandAll}><ChevronsUpDown class="h-4 w-4" /></button
				>
				<button
					type="button"
					class="inline-flex h-7 w-7 cursor-pointer items-center justify-center rounded-md text-muted-foreground hover:bg-muted hover:text-foreground"
					title="Collapse all"
					aria-label="Collapse all"
					onclick={collapseAll}><ChevronsDownUp class="h-4 w-4" /></button
				>
			{/if}
			<SpanViewSettings />
		</div>
	</div>

	{#if config.breakdown && model.selfMs > 0}
		<div class="mb-4">
			<div class="flex h-2.5 gap-px overflow-hidden rounded-full">
				{#each model.byType as entry (entry.type)}
					<div
						style="width: {(entry.selfMs / model.selfMs) * 100}%; background: {SPAN_TYPE_COLOR[
							entry.type
						]}"
					></div>
				{/each}
			</div>
			<div class="mt-2 flex flex-wrap gap-x-4 gap-y-1 text-[11px]">
				{#each model.byType as entry (entry.type)}
					<span class="inline-flex items-center gap-1.5">
						<SpanTypeIcon
							type={entry.type}
							class="h-3 w-3"
							style="color: {spanTypeIconColor(entry.type)}"
						/>
						<span>{SPAN_TYPE_LABEL[entry.type]}</span>
						<span class="font-mono text-muted-foreground"
							>{Math.round((entry.selfMs / model.selfMs) * 100)}% · {formatSpanMs(
								entry.selfMs
							)}</span
						>
					</span>
				{/each}
			</div>
		</div>
	{/if}

	<!-- Above the chart and the details, so opening a span does not rewrap them and move the rows. -->
	{#if config.layout === 'tree' && model.services.length > 1}
		<div class="mb-3 flex flex-wrap gap-2 text-[11px]">
			{#each model.byService as entry (entry.service)}
				<span
					class="inline-flex items-center gap-1.5 rounded-full border border-border px-2 py-0.5"
					style="background: color-mix(in oklab, {spanServiceColor(entry.index)} 10%, transparent)"
				>
					<span class="h-2 w-2 rounded-[2px]" style="background: {spanServiceColor(entry.index)}"
					></span>
					<span class="font-medium">{entry.service}</span>
					<span class="font-mono text-muted-foreground"
						>{entry.count}
						{entry.count === 1 ? 'span' : 'spans'} · {formatSpanMs(entry.selfMs)}</span
					>
				</span>
			{/each}
		</div>
	{/if}

	<div class="flex items-stretch">
		<div class="min-w-0 flex-1">
			{#if config.layout === 'tree'}
				<SpanTree
					{model}
					lines={visibleLines}
					{config}
					{compact}
					{pickedKey}
					{selectedKey}
					traceId={traceId ?? rawSpans[0]?.traceId ?? ''}
					{missingParentLabel}
					ontoggle={toggle}
					onpick={pick}
				/>
			{:else}
				<SpanFlame {model} {pickedKey} {selectedKey} onpick={pick} />
			{/if}

			{#if hiddenRows > 0 || wholeTraceHref}
				<div
					class="mt-2 flex flex-wrap items-center justify-between gap-2 border-t border-border pt-2 text-xs text-muted-foreground"
				>
					{#if hiddenRows > 0}
						<button
							type="button"
							class="cursor-pointer underline underline-offset-2 hover:text-foreground"
							onclick={() => (visibleRows += ROW_PAGE)}
						>
							Show {Math.min(ROW_PAGE, hiddenRows)} more of {hiddenRows} hidden spans
						</button>
					{:else}
						<span></span>
					{/if}
					{#if wholeTraceHref}
						<a
							class="underline underline-offset-2 hover:text-foreground"
							{...{ href: resolveHref(wholeTraceHref) }}>Open the whole trace</a
						>
					{/if}
				</div>
			{/if}
		</div>
		{#if picked && beside}
			<!-- A rule the height of the chart separates the details, which stay in view while the page scrolls. -->
			<aside class="ml-4 w-[340px] shrink-0 border-l border-border" aria-label="Span details">
				<div class="sticky top-4 flex max-h-[calc(100vh-2rem)] flex-col overflow-hidden">
					{@render details(picked, () => (pickedKey = null))}
				</div>
			</aside>
		{/if}
	</div>
</div>

{#if !beside}
	<Sheet.Root
		open={!!picked}
		onOpenChange={(open) => {
			if (!open) pickedKey = null;
		}}
	>
		<Sheet.Content
			side={sheetSide}
			class={sheetSide === 'bottom'
				? 'max-h-[85dvh] gap-0 rounded-t-xl pt-4 pr-3 pb-[max(0.75rem,env(safe-area-inset-bottom))]'
				: 'w-[400px] max-w-[90vw] gap-0 pt-4 pr-3 pb-3 sm:max-w-md'}
			aria-describedby={undefined}
		>
			<Sheet.Title class="sr-only">Span details</Sheet.Title>
			{#if picked}
				{@render details(picked)}
			{/if}
		</Sheet.Content>
	</Sheet.Root>
{/if}
