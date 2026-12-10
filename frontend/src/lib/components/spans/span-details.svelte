<script lang="ts">
	import X from '@lucide/svelte/icons/x';
	import CornerLeftUp from '@lucide/svelte/icons/corner-left-up';
	import ListFilter from '@lucide/svelte/icons/list-filter';
	import ChartLine from '@lucide/svelte/icons/chart-line';
	import * as DropdownMenu from '$lib/components/ui/dropdown-menu';
	import CopyButton from '$lib/components/traceway/copy-button.svelte';
	import FilterOperatorMenu from '$lib/components/traceway/filter-operator-menu.svelte';
	import {
		keyOperatorOptions,
		operatorFlags,
		type FilterOperator
	} from '$lib/utils/attribute-filters';
	import { isNumericAttributeValue } from '$lib/utils/value-chart';
	import { spanExplorerHref } from '$lib/utils/span-explorer';
	import { gotoHref } from '$lib/utils/navigation';
	import { resolveHref } from '$lib/utils/links';
	import { spanKindLabel, spanStatusLabel } from '$lib/utils/span-fields';
	import { SPAN_ERROR_COLOR, spanBarColor, spanIconColor } from '$lib/utils/span-colors';
	import {
		SPAN_TYPE_LABEL,
		formatSpanMs,
		type SpanModel,
		type SpanNode
	} from '$lib/utils/span-model';
	import SpanTypeIcon from './span-type-icon.svelte';
	import * as m from '$lib/paraglide/messages';

	type Props = {
		node: SpanNode;
		model: SpanModel;
		attributeState?: 'ready' | 'loading' | 'failed';
		projectName?: string;
		traceHref?: string;
		missingParentLabel?: string;
		onpick: (node: SpanNode) => void;
		// Left out inside a sheet, which brings its own close button.
		onclose?: () => void;
	};
	let {
		node,
		model,
		attributeState = 'ready',
		projectName,
		traceHref,
		missingParentLabel = m.spans_missing_parent_default(),
		onpick,
		onclose
	}: Props = $props();

	const CHILD_LIMIT = 8;

	const pct = (ms: number) => (ms / model.totalMs) * 100;
	const stats = $derived([
		[m.spans_stat_duration(), formatSpanMs(node.durMs)],
		[m.spans_stat_self_time(), formatSpanMs(node.selfMs)],
		[m.spans_stat_of_trace(), `${Math.round(pct(node.durMs))}%`],
		[m.spans_stat_starts_at(), `+${formatSpanMs(node.startMs)}`]
	]);
	const fields = $derived(
		(
			[
				['project', m.spans_field_project(), projectName ?? ''],
				['service', m.spans_field_service(), node.service],
				['kind', m.spans_field_kind(), spanKindLabel(node.span.spanKind)],
				['status', m.spans_field_status(), spanStatusLabel(node.span.statusCode)],
				['scope', m.spans_field_scope(), node.span.scopeName ?? '']
			] as const
		).filter((entry) => entry[2])
	);
	const attributes = $derived(
		Object.entries(node.span.attributes ?? {}).sort((a, b) => a[0].localeCompare(b[0]))
	);
	const attributesMissing = $derived(node.span.attributesOmitted || attributeState === 'failed');

	// An attribute of the span opens the span explorer: the spans that share it, or the chart of its values across the
	// same operation.
	function findSpans(key: string, value: string, operator: FilterOperator) {
		const flags = operatorFlags(operator);
		const filter = { key, value: flags.exists ? '' : value, ...flags };
		gotoHref(spanExplorerHref(node.span, { filter }, window.location.search));
	}
	function chartValues(key: string) {
		gotoHref(spanExplorerHref(node.span, { chartKey: key }, window.location.search));
	}
</script>

{#snippet jump(target: SpanNode)}
	<SpanTypeIcon
		type={target.type}
		kind={target.span.spanKind}
		class="h-3.5 w-3.5 shrink-0"
		style="color: {spanIconColor(target)}"
	/>
	<span
		class="min-w-0 flex-1 truncate font-mono"
		style={target.error ? `color: ${SPAN_ERROR_COLOR}` : ''}>{target.label}</span
	>
	<span class="shrink-0 font-mono text-[11px] text-muted-foreground"
		>{formatSpanMs(target.durMs)}</span
	>
{/snippet}

<div class="flex h-full min-h-0 flex-col font-sans" data-testid="span-details">
	<div class={['flex items-start gap-3 pt-1 pb-3 pl-4', onclose ? 'pr-1' : 'pr-10']}>
		<span
			class="flex h-9 w-9 shrink-0 items-center justify-center rounded-md"
			style="color: {spanIconColor(node)}; background: color-mix(in oklab, {spanIconColor(
				node
			)} 16%, transparent)"
		>
			<SpanTypeIcon type={node.type} kind={node.span.spanKind} class="h-[18px] w-[18px]" />
		</span>
		<div class="min-w-0 flex-1">
			<div class="text-[11px] text-muted-foreground">
				{SPAN_TYPE_LABEL[node.type]}{#if node.status}<span class="mx-1">·</span><span
						class="font-mono"
						style={+node.status >= 400 ? `color: ${SPAN_ERROR_COLOR}` : ''}>{node.status}</span
					>{/if}
			</div>
			<div class="flex items-start gap-1.5">
				<span class="font-mono text-[13px] leading-snug font-medium break-all select-text"
					>{node.span.name}</span
				>
				<CopyButton bare text={node.span.name} iconClass="h-3.5 w-3.5" class="mt-0.5 shrink-0" />
			</div>
		</div>
		{#if onclose}
			<button
				type="button"
				class="-mr-1 shrink-0 cursor-pointer rounded-md p-1 text-muted-foreground hover:bg-muted hover:text-foreground"
				aria-label={m.spans_close_details()}
				onclick={onclose}><X class="h-4 w-4" /></button
			>
		{/if}
	</div>

	<div class="min-h-0 flex-1 overflow-y-auto pr-1 pb-1 pl-4">
		<!-- Where the span sits in the trace. -->
		<div class="relative h-2 overflow-hidden rounded-full bg-muted">
			<div
				class="absolute inset-y-0"
				style="left: {pct(node.startMs)}%; width: {pct(
					node.durMs
				)}%; min-width: 3px; background: {spanBarColor(node)}"
			></div>
		</div>
		<div class="mt-1 flex justify-between font-mono text-[10px] text-muted-foreground">
			<span>0</span><span>{formatSpanMs(model.totalMs)}</span>
		</div>

		<div class="mt-3 grid grid-cols-4 gap-2">
			{#each stats as [label, value] (label)}
				<div class="rounded-md bg-muted/50 px-2 py-1.5">
					<div class="text-[10px] text-muted-foreground">{label}</div>
					<div class="font-mono text-xs">{value}</div>
				</div>
			{/each}
		</div>

		{#if node.missingParent}
			<p class="mt-3 text-xs text-muted-foreground">{missingParentLabel}.</p>
		{/if}

		<dl class="mt-4 grid grid-cols-[auto_1fr] gap-x-4 gap-y-1 text-xs">
			{#each fields as [key, label, value] (key)}
				<dt class="text-muted-foreground">{label}</dt>
				<dd
					class="font-mono break-all select-text"
					style={key === 'status' && node.error ? `color: ${SPAN_ERROR_COLOR}` : ''}
				>
					{value}
				</dd>
			{/each}
			<dt class="text-muted-foreground">{m.spans_col_trace()}</dt>
			<dd class="flex min-w-0 items-center gap-1.5 font-mono">
				{#if traceHref}
					<a
						class="truncate underline underline-offset-2"
						{...{ href: resolveHref(traceHref) }}
						title={m.spans_open_whole_trace()}>{node.span.traceId}</a
					>
				{:else}
					<span class="truncate select-text">{node.span.traceId}</span>
				{/if}
				<CopyButton bare text={node.span.traceId} iconClass="h-3 w-3" class="shrink-0" />
			</dd>
			<dt class="text-muted-foreground">{m.spans_col_span()}</dt>
			<dd class="flex min-w-0 items-center gap-1.5 font-mono">
				<span class="truncate select-text">{node.span.spanId}</span>
				<CopyButton bare text={node.span.spanId} iconClass="h-3 w-3" class="shrink-0" />
			</dd>
		</dl>

		{#if node.parent || node.children.length}
			<div class="mt-4 border-t border-border pt-3">
				{#if node.parent}
					{@const parent = node.parent}
					<button
						type="button"
						class="-mx-1 flex w-[calc(100%+8px)] cursor-pointer items-center gap-2 rounded px-1 py-1 text-left text-xs hover:bg-muted"
						aria-label={m.spans_open_parent_aria({ label: parent.label })}
						onclick={() => onpick(parent)}
					>
						<CornerLeftUp class="h-3.5 w-3.5 shrink-0 text-muted-foreground" />
						{@render jump(parent)}
					</button>
				{/if}
				{#if node.children.length}
					<div
						class="mt-2 mb-1 text-[10px] font-medium tracking-wide text-muted-foreground uppercase"
					>
						{node.children.length === 1
							? m.spans_children_one({ count: node.children.length.toLocaleString() })
							: m.spans_children_many({ count: node.children.length.toLocaleString() })}
					</div>
					{#each node.children.slice(0, CHILD_LIMIT) as child (child.key)}
						<button
							type="button"
							class="-mx-1 flex w-[calc(100%+8px)] cursor-pointer items-center gap-2 rounded px-1 py-1 text-left text-xs hover:bg-muted"
							onclick={() => onpick(child)}
						>
							{@render jump(child)}
						</button>
					{/each}
					{#if node.children.length > CHILD_LIMIT}
						<div class="py-1 text-[11px] text-muted-foreground">
							{m.spans_children_more({
								count: (node.children.length - CHILD_LIMIT).toLocaleString()
							})}
						</div>
					{/if}
				{/if}
			</div>
		{/if}

		<div class="mt-4 border-t border-border pt-3">
			<div class="mb-2 text-[10px] font-medium tracking-wide text-muted-foreground uppercase">
				{m.spans_attributes_title()}{attributes.length ? ` · ${attributes.length}` : ''}
			</div>
			{#if attributesMissing}
				<p class="text-xs text-muted-foreground">{m.spans_attributes_failed()}</p>
			{:else if attributeState === 'loading' && !attributes.length}
				<p class="text-xs text-muted-foreground">{m.spans_attributes_loading()}</p>
			{:else if !attributes.length}
				<p class="text-xs text-muted-foreground">{m.spans_attributes_empty()}</p>
			{/if}
			<div class="flex flex-col gap-2">
				{#each attributes as [key, value] (key)}
					<div class="flex items-start gap-2">
						<div class="min-w-0 flex-1">
							<div class="font-mono text-[11px] break-all text-muted-foreground">{key}</div>
							<div class="font-mono text-xs break-all select-text">{value}</div>
						</div>
						{#snippet chartItem()}
							<DropdownMenu.Item onclick={() => chartValues(key)}>
								<ChartLine class="h-4 w-4" />
								{m.spans_chart_values()}
							</DropdownMenu.Item>
						{/snippet}
						<FilterOperatorMenu
							active={null}
							label={key}
							options={keyOperatorOptions}
							onSelect={(operator) => findSpans(key, value, operator)}
							triggerClass="shrink-0 rounded p-0.5 text-muted-foreground hover:bg-muted hover:text-foreground"
							triggerTitle={m.spans_find_by_attr_title()}
							triggerAriaLabel={m.spans_find_by_attr_aria({ key })}
							extra={isNumericAttributeValue(value) ? chartItem : undefined}
							side="bottom"
							align="end"
						>
							<ListFilter class="h-3.5 w-3.5" />
						</FilterOperatorMenu>
						<CopyButton bare text={value} iconClass="h-3.5 w-3.5" class="shrink-0" />
					</div>
				{/each}
			</div>
		</div>
	</div>
</div>
