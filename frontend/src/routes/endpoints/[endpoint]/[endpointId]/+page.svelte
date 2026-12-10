<script lang="ts">
	import { untrack } from 'svelte';
	import { goto } from '$app/navigation';
	import { api } from '$lib/api';
	import { formatDuration, getStatusColor, formatDateTime } from '$lib/utils/formatters';
	import { getTimezone } from '$lib/state/timezone.svelte';
	import { Button } from '$lib/components/ui/button';
	import * as Card from '$lib/components/ui/card';
	import * as Table from '$lib/components/ui/table';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import { ErrorDisplay } from '$lib/components/ui/error-display';
	import { projectsState } from '$lib/state/projects.svelte';
	import { ArrowRight, TriangleAlert, ClipboardList } from '@lucide/svelte';
	import { LabelValue } from '$lib/components/ui/label-value';
	import { AttributesGrid } from '$lib/components/ui/attributes-grid/index.js';
	import SpanWaterfall from '$lib/components/spans/span-waterfall.svelte';
	import SpanGraphNotice from '$lib/components/spans/span-graph-notice.svelte';
	import SpanEmptyState from '$lib/components/spans/span-empty-state.svelte';
	import type { TraceDetailResponse } from '$lib/types/spans';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import TableContainer from '$lib/components/traceway/table-container.svelte';
	import { createRowClickHandler } from '$lib/utils/navigation';
	import { createSmartBackHandler } from '$lib/utils/back-navigation';
	import { resolve } from '$app/paths';
	import DistributedTraceCard from '$lib/components/distributed-trace/distributed-trace-card.svelte';
	import TraceLogsPanel from '$lib/components/trace-logs/trace-logs-panel.svelte';
	import * as m from '$lib/paraglide/messages';

	const pageProjectId = projectsState.currentProjectId;

	let { data } = $props();

	const timezone = $derived(getTimezone());

	// Raw on purpose: the response can carry 20,000 spans and is only ever replaced, never edited.
	let response = $state.raw<TraceDetailResponse | null>(null);
	let loading = $state(true);
	let error = $state('');
	let notFound = $state(false);

	let loadSequence = 0;

	async function loadData() {
		const sequence = ++loadSequence;
		loading = true;
		error = '';
		notFound = false;

		try {
			const result = await api.post(
				`/endpoints/${data.endpointId}`,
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
				error = err.message || m.endpoints_error_load_details();
			}
		} finally {
			if (sequence === loadSequence) loading = false;
		}
	}

	function formatBytes(bytes: number): string {
		if (bytes < 1024) {
			return `${bytes} B`;
		} else if (bytes < 1024 * 1024) {
			return `${(bytes / 1024).toFixed(1)} KB`;
		} else {
			return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
		}
	}

	$effect(() => {
		void data.endpointId;
		void data.recordedAt;
		untrack(() => {
			response = null;
			loadData();
		});
		return () => {
			loadSequence++;
		};
	});
</script>

<div class="space-y-6">
	<PageHeader
		title={decodeURIComponent(data.endpoint)}
		subtitle={m.endpoints_id_subtitle({ id: data.endpointId })}
		onBack={createSmartBackHandler({
			fallbackPath: resolve('/endpoints/[endpoint]', {
				endpoint: encodeURIComponent(data.endpoint)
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
			title={m.endpoints_not_found_title()}
			description={m.endpoints_instance_not_found_description()}
			onBack={createSmartBackHandler({
				fallbackPath: resolve('/endpoints/[endpoint]', {
					endpoint: encodeURIComponent(data.endpoint)
				})
			})}
			backLabel={m.endpoints_back_to_endpoint()}
			onRetry={loadData}
			identifier={data.endpointId}
		/>
	{:else if error}
		<ErrorDisplay
			status={400}
			title={m.endpoints_error_load_title()}
			description={error}
			onBack={createSmartBackHandler({
				fallbackPath: resolve('/endpoints/[endpoint]', {
					endpoint: encodeURIComponent(data.endpoint)
				})
			})}
			backLabel={m.endpoints_back_to_endpoint()}
			onRetry={loadData}
		/>
	{:else if response}
		<!-- Endpoint Details Card -->
		<Card.Root>
			<Card.Header>
				<Card.Title>{m.endpoints_details_title()}</Card.Title>
				<Card.Description>{m.endpoints_details_description()}</Card.Description>
			</Card.Header>
			<Card.Content class="space-y-6">
				<div class="grid grid-cols-2 gap-4 md:grid-cols-4">
					<LabelValue
						label={m.endpoints_col_endpoint()}
						value={decodeURIComponent(data.endpoint)}
						mono
					/>
					<LabelValue
						label={m.endpoints_col_status()}
						value={response.endpoint.statusCode}
						mono
						large
						valueClass={getStatusColor(response.endpoint.statusCode)}
					/>
					<LabelValue
						label={m.endpoints_col_duration()}
						value={formatDuration(response.endpoint.duration)}
						mono
						large
					/>
					<LabelValue
						label={m.endpoints_col_recorded_at()}
						value={formatDateTime(response.endpoint.recordedAt, { timezone })}
						mono
					/>
					<LabelValue label={m.endpoints_col_server()} value={response.endpoint.serverName} mono />
					<LabelValue
						label={m.endpoints_col_version()}
						value={response.endpoint.appVersion || '-'}
						mono
					/>
					<LabelValue label={m.endpoints_col_client_ip()} value={response.endpoint.clientIP} mono />
					<LabelValue
						label={m.endpoints_col_body_size()}
						value={formatBytes(response.endpoint.bodySize)}
						mono
					/>
				</div>

				{#if response.endpoint.attributes && Object.keys(response.endpoint.attributes).length > 0}
					<hr class="border-border" />
					<div>
						<p class="mb-3 text-sm font-medium">{m.endpoints_col_attributes()}</p>
						<AttributesGrid attributes={response.endpoint.attributes} />
					</div>
				{/if}
			</Card.Content>
		</Card.Root>

		<!-- Exception Card (if exception exists) -->
		{#if response.exception}
			<Card.Root class="border-red-500/30 bg-red-500/5">
				<Card.Header>
					<div class="flex items-center gap-2">
						<TriangleAlert class="h-5 w-5 text-red-500" />
						<Card.Title class="text-red-600 dark:text-red-400"
							>{m.endpoints_exception_title()}</Card.Title
						>
					</div>
					<Card.Description>{m.endpoints_exception_description()}</Card.Description>
				</Card.Header>
				<Card.Content>
					<div class="mb-4 max-h-32 overflow-x-auto rounded-md bg-muted p-3">
						<pre class="font-mono text-sm whitespace-pre-wrap">{response.exception.stackTrace
								.split('\n')
								.slice(0, 4)
								.join('\n')}{response.exception.stackTrace.split('\n').length > 4
								? '\n...'
								: ''}</pre>
					</div>
					<Button
						variant="outline"
						size="sm"
						onclick={() => goto(resolve(`/issues/${response!.exception!.exceptionHash}`))}
					>
						{m.endpoints_view_full_exception()}
						<ArrowRight class="ml-2 h-4 w-4" />
					</Button>
				</Card.Content>
			</Card.Root>
		{/if}

		<!-- Messages Section (if messages exist) -->
		{#if response.messages.length > 0}
			<Card.Root>
				<Card.Header>
					<div class="flex items-center gap-2">
						<ClipboardList class="h-5 w-5 text-muted-foreground" />
						<Card.Title>{m.endpoints_messages_title()}</Card.Title>
					</div>
					<Card.Description>
						{response.messages.length === 1
							? m.endpoints_messages_logged_one({ count: response.messages.length })
							: m.endpoints_messages_logged_many({ count: response.messages.length })}
					</Card.Description>
				</Card.Header>
				<Card.Content class="px-0 pb-0">
					<TableContainer class="rounded-none border-0">
						<Table.Root>
							<Table.Header>
								<Table.Row>
									<Table.Head class="pl-6">{m.endpoints_col_message()}</Table.Head>
									<Table.Head class="w-[180px]">{m.endpoints_col_recorded_at()}</Table.Head>
									<Table.Head class="w-[100px] pr-6">{m.endpoints_col_attributes()}</Table.Head>
								</Table.Row>
							</Table.Header>
							<Table.Body>
								{#each response.messages as message, __index (__index)}
									<Table.Row
										class="cursor-pointer"
										onclick={createRowClickHandler(
											`/issues/${message.exceptionHash}/${message.id}`
										)}
									>
										<Table.Cell class="pl-6">
											<div class="max-w-md truncate font-mono text-sm">
												{message.stackTrace.split('\n')[0]}
											</div>
										</Table.Cell>
										<Table.Cell class="font-mono text-sm text-muted-foreground">
											{formatDateTime(message.recordedAt, { timezone })}
										</Table.Cell>
										<Table.Cell class="pr-6">
											{#if message.attributes && Object.keys(message.attributes).length > 0}
												{@const keyCount = Object.keys(message.attributes).length}
												<span class="text-xs text-muted-foreground">
													{keyCount === 1
														? m.endpoints_attr_keys_one({ count: keyCount })
														: m.endpoints_attr_keys_many({ count: keyCount })}
												</span>
											{:else}
												<span class="text-xs text-muted-foreground">-</span>
											{/if}
										</Table.Cell>
									</Table.Row>
								{/each}
							</Table.Body>
						</Table.Root>
					</TableContainer>
				</Card.Content>
			</Card.Root>
		{/if}

		<!-- Spans Section -->
		<Card.Root>
			{#if response.hasSpans}
				<Card.Header>
					<Card.Title>{m.endpoints_spans_title()}</Card.Title>
					<Card.Description>
						{m.endpoints_spans_description()}
					</Card.Description>
				</Card.Header>
			{/if}
			<Card.Content class="space-y-3">
				<SpanGraphNotice status={response.spanGraphStatus} />
				{#if response.hasSpans}
					<SpanWaterfall
						spans={response.spans}
						traceDuration={response.endpoint.duration}
						traceStartTime={response.endpoint.recordedAt}
						traceId={response.endpoint.traceId}
						rootSpanId={response.endpoint.spanId}
					/>
				{:else if !response.spanGraphStatus || response.spanGraphStatus.state === 'complete'}
					<SpanEmptyState framework={projectsState.currentProject?.framework ?? 'gin'} />
				{/if}
			</Card.Content>
		</Card.Root>

		<TraceLogsPanel
			projectId={pageProjectId ?? ''}
			traceId={response.endpoint.traceId}
			spans={response.spans ?? []}
			rootSpan={{ spanId: response.endpoint.spanId, name: response.endpoint.endpoint }}
			traceRecordedAt={response.endpoint.recordedAt}
		/>

		{#if response.endpoint.traceId}
			<DistributedTraceCard
				traceId={response.endpoint.traceId}
				currentNodeId={response.endpoint.id}
				recordedAt={response.endpoint.recordedAt}
			/>
		{/if}
	{/if}
</div>
