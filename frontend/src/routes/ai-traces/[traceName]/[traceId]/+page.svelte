<script lang="ts">
	import { untrack } from 'svelte';
	import * as m from '$lib/paraglide/messages';
	import SpanWaterfall from '$lib/components/spans/span-waterfall.svelte';
	import SpanGraphNotice from '$lib/components/spans/span-graph-notice.svelte';
	import type { Span, SpanGraphStatus, TraceIdentity } from '$lib/types/spans';
	import { api } from '$lib/api';
	import { formatDuration, formatDateTime } from '$lib/utils/formatters';
	import { getTimezone } from '$lib/state/timezone.svelte';
	import * as Card from '$lib/components/ui/card';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import { ErrorDisplay } from '$lib/components/ui/error-display';
	import { projectsState } from '$lib/state/projects.svelte';
	import { LabelValue } from '$lib/components/ui/label-value';
	import { AttributesGrid } from '$lib/components/ui/attributes-grid/index.js';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import { createSmartBackHandler } from '$lib/utils/back-navigation';
	import { resolve } from '$app/paths';
	import TraceLogsPanel from '$lib/components/trace-logs/trace-logs-panel.svelte';
	import { formatCost } from '$lib/utils/ai-format';
	import { extractMessages, formatConversationContent } from '$lib/utils/ai-conversation';
	import ConversationMessages from '$lib/components/ai/conversation-messages.svelte';
	import FlaggedBadge from '$lib/components/ai/flagged-badge.svelte';
	import { addStickyParamsToHref } from '$lib/utils/navigation';

	const pageProjectId = projectsState.currentProjectId;

	type AiTrace = TraceIdentity & {
		id: string;
		recordedAt: string;
		duration: number;
		statusCode: number;
		model: string;
		responseModel: string;
		provider: string;
		operation: string;
		inputTokens: number;
		outputTokens: number;
		totalTokens: number;
		cachedTokens: number;
		reasoningTokens: number;
		inputCost: number;
		outputCost: number;
		totalCost: number;
		traceName: string;
		userId: string;
		finishReason: string;
		serverName: string;
		appVersion: string;
		attributes: Record<string, string> | null;
		conversationId?: string;
		toolCallCount?: number;
		toolNames?: string[] | null;
		flagged?: boolean;
		flaggedTerms?: string[] | null;
	};

	type AiTraceDetailResponse = {
		spanGraphStatus?: SpanGraphStatus;
		spans?: Span[];
		aiTrace: AiTrace;
		conversation?: {
			input: string;
			output: string;
		};
	};

	let { data } = $props();

	const timezone = $derived(getTimezone());

	// Raw on purpose: the response can carry 20,000 spans and is only ever replaced, never edited.
	let response = $state.raw<AiTraceDetailResponse | null>(null);
	let loading = $state(true);
	let error = $state('');
	let notFound = $state(false);

	let showRawJson = $state(false);

	let loadSequence = 0;

	async function loadData() {
		const sequence = ++loadSequence;
		loading = true;
		error = '';
		notFound = false;

		try {
			const result = await api.post(
				`/ai-traces/${data.traceId}`,
				data.recordedAt ? { recordedAt: data.recordedAt } : {},
				{ projectId: projectsState.currentProjectId ?? undefined }
			);
			if (sequence !== loadSequence) return;
			response = result;
		} catch (e: unknown) {
			if (sequence !== loadSequence) return;
			console.error(e);
			const err = e as { status?: number; message?: string };
			if (err.status === 404) {
				notFound = true;
			} else {
				error = err.message || m.ai_failed_to_load_trace_details();
			}
		} finally {
			if (sequence === loadSequence) loading = false;
		}
	}

	$effect(() => {
		void data.traceId;
		void data.recordedAt;
		untrack(() => {
			response = null;
			showRawJson = false;
			loadData();
		});
		return () => {
			loadSequence++;
		};
	});
</script>

<div class="space-y-6">
	<PageHeader
		title={decodeURIComponent(data.traceName)}
		subtitle={m.ai_trace_id_subtitle({ traceId: data.traceId })}
		onBack={createSmartBackHandler({
			fallbackPath: resolve('/ai-traces/[traceName]', {
				traceName: encodeURIComponent(data.traceName)
			})
		})}
	/>

	{#if loading}
		<div class="flex items-center justify-center py-20">
			<LoadingCircle size="xlg" />
		</div>
	{:else if notFound}
		<ErrorDisplay
			status={404}
			title={m.ai_trace_not_found_title()}
			description={m.ai_trace_detail_not_found_desc()}
			onBack={createSmartBackHandler({
				fallbackPath: resolve('/ai-traces/[traceName]', {
					traceName: encodeURIComponent(data.traceName)
				})
			})}
			backLabel={m.ai_back_to_trace()}
			onRetry={loadData}
			identifier={data.traceId}
		/>
	{:else if error}
		<ErrorDisplay
			status={400}
			title={m.ai_failed_to_load_trace_title()}
			description={error}
			onBack={createSmartBackHandler({
				fallbackPath: resolve('/ai-traces/[traceName]', {
					traceName: encodeURIComponent(data.traceName)
				})
			})}
			backLabel={m.ai_back_to_trace()}
			onRetry={loadData}
		/>
	{:else if response}
		{@const trace = response.aiTrace}

		<Card.Root>
			<Card.Header>
				<div class="flex items-center gap-2">
					<Card.Title>{m.ai_trace_details_title()}</Card.Title>
					{#if trace.flagged && trace.flaggedTerms?.length}
						<FlaggedBadge terms={trace.flaggedTerms} />
					{/if}
				</div>
				<Card.Description>{m.ai_trace_details_desc()}</Card.Description>
			</Card.Header>
			<Card.Content>
				<div class="grid grid-cols-2 gap-4 md:grid-cols-4">
					<LabelValue label={m.ai_col_model()} value={trace.model || '-'} mono />
					<LabelValue label={m.ai_col_provider()} value={trace.provider || '-'} mono />
					<LabelValue
						label={m.ai_col_duration()}
						value={formatDuration(trace.duration)}
						mono
						large
					/>
					<LabelValue
						label={m.ai_col_recorded_at()}
						value={formatDateTime(trace.recordedAt, { timezone })}
						mono
					/>
					<LabelValue
						label={m.ai_label_input_tokens()}
						value={trace.inputTokens.toLocaleString()}
						mono
					/>
					<LabelValue
						label={m.ai_label_output_tokens()}
						value={trace.outputTokens.toLocaleString()}
						mono
					/>
					<LabelValue
						label={m.ai_col_total_tokens()}
						value={trace.totalTokens.toLocaleString()}
						mono
					/>
					<LabelValue
						label={m.ai_col_total_cost()}
						value={formatCost(trace.totalCost)}
						mono
						large
					/>
					<LabelValue label={m.ai_label_input_cost()} value={formatCost(trace.inputCost)} mono />
					<LabelValue label={m.ai_label_output_cost()} value={formatCost(trace.outputCost)} mono />
					<LabelValue label={m.ai_label_finish_reason()} value={trace.finishReason || '-'} mono />
					<LabelValue label={m.ai_label_operation()} value={trace.operation || '-'} mono />
					{#if trace.cachedTokens > 0}
						<LabelValue
							label={m.ai_label_cached_tokens()}
							value={trace.cachedTokens.toLocaleString()}
							mono
						/>
					{/if}
					{#if trace.reasoningTokens > 0}
						<LabelValue
							label={m.ai_label_reasoning_tokens()}
							value={trace.reasoningTokens.toLocaleString()}
							mono
						/>
					{/if}
					{#if trace.userId}
						<LabelValue label={m.ai_label_user_id()} value={trace.userId} mono />
					{/if}
					{#if trace.toolCallCount}
						<LabelValue
							label={m.ai_label_tool_calls()}
							value={trace.toolCallCount.toLocaleString()}
							mono
						/>
					{/if}
					{#if trace.conversationId}
						<div class="space-y-1">
							<p class="text-sm text-muted-foreground">{m.ai_label_conversation()}</p>
							<a
								class="block truncate font-mono text-sm text-primary hover:underline"
								href={resolve(
									addStickyParamsToHref(
										resolve('/ai-traces/conversations/[conversationId]', {
											conversationId: encodeURIComponent(trace.conversationId)
										}),
										'preset',
										'from',
										'to'
									) as '/'
								)}
								title={trace.conversationId}
							>
								{trace.conversationId}
							</a>
						</div>
					{/if}
					<LabelValue label={m.ai_label_server()} value={trace.serverName || '-'} mono />
					<LabelValue label={m.ai_label_version()} value={trace.appVersion || '-'} mono />
				</div>
			</Card.Content>
		</Card.Root>

		{#if trace.attributes && Object.keys(trace.attributes).length > 0}
			<Card.Root>
				<Card.Header>
					<Card.Title>{m.ai_attributes_title()}</Card.Title>
					<Card.Description>{m.ai_attributes_desc()}</Card.Description>
				</Card.Header>
				<Card.Content>
					<AttributesGrid attributes={trace.attributes} />
				</Card.Content>
			</Card.Root>
		{/if}

		{#if response.spans?.length || (response.spanGraphStatus && response.spanGraphStatus.state !== 'complete')}
			<Card.Root>
				<Card.Header><Card.Title>{m.ai_spans_title()}</Card.Title></Card.Header>
				<Card.Content class="space-y-3">
					<SpanGraphNotice status={response.spanGraphStatus} />
					{#if response.spans?.length}
						<SpanWaterfall
							spans={response.spans}
							traceDuration={trace.duration}
							traceStartTime={trace.recordedAt}
							traceId={trace.traceId}
							rootSpanId={trace.spanId}
						/>
					{/if}
				</Card.Content>
			</Card.Root>
		{/if}

		{#if response.conversation}
			{@const conv = response.conversation}
			{@const chatMessages = extractMessages(conv.input, conv.output)}

			<Card.Root>
				<Card.Header class="flex flex-row items-center justify-between">
					<div>
						<Card.Title>{m.ai_label_conversation()}</Card.Title>
						<Card.Description>{m.ai_conversation_desc()}</Card.Description>
					</div>
					<button
						class="text-xs text-muted-foreground transition-colors hover:text-foreground"
						onclick={() => (showRawJson = !showRawJson)}
					>
						{showRawJson ? m.ai_chat_view() : m.ai_raw_json()}
					</button>
				</Card.Header>
				<Card.Content>
					{#if showRawJson || !chatMessages}
						<div class="space-y-4">
							{#if conv.input}
								<div>
									<p class="mb-2 text-xs font-medium tracking-wide text-muted-foreground uppercase">
										{m.ai_label_input()}
									</p>
									<div class="max-h-96 overflow-auto rounded-md bg-muted p-4">
										<pre
											class="font-mono text-sm break-words whitespace-pre-wrap">{formatConversationContent(
												conv.input
											)}</pre>
									</div>
								</div>
							{/if}
							{#if conv.output}
								<div>
									<p class="mb-2 text-xs font-medium tracking-wide text-muted-foreground uppercase">
										{m.ai_label_output()}
									</p>
									<div class="max-h-96 overflow-auto rounded-md bg-muted p-4">
										<pre
											class="font-mono text-sm break-words whitespace-pre-wrap">{formatConversationContent(
												conv.output
											)}</pre>
									</div>
								</div>
							{/if}
						</div>
					{:else}
						<ConversationMessages messages={chatMessages} />
					{/if}
				</Card.Content>
			</Card.Root>
		{/if}

		<TraceLogsPanel
			projectId={pageProjectId ?? ''}
			traceId={trace.traceId}
			spans={response.spans ?? []}
			rootSpan={{ spanId: trace.spanId, name: trace.traceName }}
			traceRecordedAt={trace.recordedAt}
		/>
	{/if}
</div>
