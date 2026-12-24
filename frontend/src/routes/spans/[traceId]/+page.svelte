<script lang="ts">
	import { tick, untrack } from 'svelte';
	import { resolve } from '$app/paths';
	import { api } from '$lib/api';
	import { getErrorMessage, getErrorStatus } from '$lib/utils/errors';
	import { projectsState } from '$lib/state/projects.svelte';
	import { getTimezone } from '$lib/state/timezone.svelte';
	import { formatDateTime, formatDuration } from '$lib/utils/formatters';
	import { createSmartBackHandler } from '$lib/utils/back-navigation';
	import { summarizeSpanTrace } from '$lib/utils/span-explorer';
	import * as Card from '$lib/components/ui/card';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import { ErrorDisplay } from '$lib/components/ui/error-display';
	import CopyButton from '$lib/components/traceway/copy-button.svelte';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import SpanWaterfall from '$lib/components/spans/span-waterfall.svelte';
	import SpanGraphNotice from '$lib/components/spans/span-graph-notice.svelte';
	import TraceServiceMap from '$lib/components/service-map/trace-service-map.svelte';
	import TraceLogsPanel from '$lib/components/trace-logs/trace-logs-panel.svelte';
	import type { Span, SpanAttributes, SpanGraphStatus } from '$lib/types/spans';
	import * as m from '$lib/paraglide/messages';

	const pageProjectId = projectsState.currentProjectId;

	let { data } = $props();

	type SpanTraceResponse = {
		spanGraphStatus?: SpanGraphStatus | null;
		spans: Span[] | null;
		projects?: { id: string; name: string }[] | null;
	};

	const timezone = $derived(getTimezone());
	const onBack = createSmartBackHandler({ fallbackPath: resolve('/spans') });

	// Raw on purpose: a deep proxy over 20,000 spans took minutes to read. The array is only ever replaced.
	let spans = $state.raw<Span[]>([]);
	let status = $state<SpanGraphStatus | null>(null);
	// The trace is read from every project of the organization, so a row may live in another project than this page.
	let projectNames = $state.raw<Record<string, string>>({});
	const projectCount = $derived(Object.keys(projectNames).length);
	let loading = $state(true);
	let error = $state('');
	let notFound = $state(false);
	let generation = 0;

	const summary = $derived(summarizeSpanTrace(spans));

	const truncated = $derived(!!status?.reasons?.includes('most_important'));

	let openedSpanId = $derived<string | null | undefined>(data.spanId);

	// Through nothing first, so that choosing the same call twice opens its span again.
	async function openSpan(spanId: string) {
		openedSpanId = null;
		await tick();
		openedSpanId = spanId;
	}

	function loadAttributes(span: Span): Promise<SpanAttributes> {
		return api.get(
			`/spans/traces/${data.traceId}/spans/${span.spanId}/attributes?at=${encodeURIComponent(span.recordedAt)}`,
			{ projectId: span.projectId }
		);
	}

	async function loadData() {
		const requestGeneration = ++generation;
		loading = true;
		error = '';
		notFound = false;
		spans = [];
		status = null;
		projectNames = {};
		if (!data.at) {
			notFound = true;
			loading = false;
			return;
		}
		try {
			const response = (await api.get(
				`/spans/traces/${data.traceId}?at=${encodeURIComponent(data.at)}`,
				{ projectId: projectsState.currentProjectId ?? undefined }
			)) as SpanTraceResponse;
			if (requestGeneration !== generation) return;
			spans = response.spans || [];
			status = response.spanGraphStatus ?? null;
			projectNames = Object.fromEntries((response.projects ?? []).map((p) => [p.id, p.name]));
		} catch (e) {
			if (requestGeneration !== generation) return;
			console.error(e);
			if (getErrorStatus(e) === 404) {
				notFound = true;
			} else {
				error = getErrorMessage(e) || m.spans_trace_error_load();
			}
		} finally {
			if (requestGeneration === generation) loading = false;
		}
	}

	$effect(() => {
		const identity = [data.traceId, data.at];
		if (identity[0]) untrack(loadData);
		return () => {
			generation++;
		};
	});
</script>

<div class="space-y-6">
	<PageHeader title={m.spans_trace_title()} {onBack}>
		{#snippet meta()}
			<div class="flex items-center gap-1 font-mono text-sm text-muted-foreground">
				<span class="break-all">{data.traceId}</span>
				<CopyButton bare text={data.traceId} iconClass="h-3.5 w-3.5" class="shrink-0" />
			</div>
		{/snippet}
	</PageHeader>

	{#if loading}
		<div class="flex items-center justify-center py-20">
			<LoadingCircle size="xlg" />
		</div>
	{:else if notFound}
		<ErrorDisplay
			status={404}
			title={m.spans_trace_not_found_title()}
			description={m.spans_trace_not_found_description()}
			{onBack}
			backLabel={m.spans_back_to_spans()}
			onRetry={loadData}
			identifier={data.traceId}
		/>
	{:else if error}
		<ErrorDisplay
			status={400}
			title={m.spans_trace_error_title()}
			description={error}
			{onBack}
			backLabel={m.spans_back_to_spans()}
			onRetry={loadData}
		/>
	{:else}
		{#if spans.length > 0 && data.at}
			<TraceServiceMap
				traceId={data.traceId}
				at={data.at}
				projectId={projectsState.currentProjectId ?? undefined}
				{spans}
				onOpenSpan={openSpan}
			/>
		{/if}
		<Card.Root>
			<Card.Header>
				<Card.Title>{m.spans_title()}</Card.Title>
				<Card.Description>
					{@const spansLabel =
						spans.length === 1
							? m.spans_trace_summary_spans_one({ count: spans.length.toLocaleString() })
							: m.spans_trace_summary_spans_many({ count: spans.length.toLocaleString() })}
					{@const servicesLabel =
						summary.services === 1
							? m.spans_trace_summary_services_one({ count: summary.services })
							: m.spans_trace_summary_services_many({ count: summary.services })}
					{@const projectsLabel =
						projectCount > 1 ? m.spans_trace_summary_in_projects({ count: projectCount }) : ''}
					{m.spans_trace_summary_base({
						spans: spansLabel,
						services: servicesLabel,
						projects: projectsLabel,
						duration: formatDuration(summary.duration)
					})}{#if summary.startTime}{m.spans_trace_summary_started({
							time: formatDateTime(summary.startTime, {
								timezone,
								format: 'datetime-seconds'
							})
						})}{/if}{#if summary.errors > 0}<span class="text-destructive"
							>{summary.errors === 1
								? m.spans_trace_summary_errors_one({ count: summary.errors })
								: m.spans_trace_summary_errors_many({ count: summary.errors })}</span
						>{/if}
				</Card.Description>
			</Card.Header>
			<Card.Content class="space-y-3">
				<SpanGraphNotice {status} />
				{#if spans.length > 0}
					<SpanWaterfall
						{spans}
						traceDuration={summary.duration}
						traceStartTime={summary.startTime}
						linkTraces={false}
						{loadAttributes}
						{projectNames}
						missingParentLabel={truncated ? m.spans_missing_parent_truncated() : undefined}
						selectedSpanId={openedSpanId}
					/>
				{/if}
			</Card.Content>
		</Card.Root>

		{#if spans.length > 0}
			<TraceLogsPanel
				wholeTrace
				projectId={pageProjectId ?? ''}
				traceId={data.traceId}
				{spans}
				traceRecordedAt={data.at ?? spans[0]?.recordedAt ?? summary.startTime}
			/>
		{/if}
	{/if}
</div>
