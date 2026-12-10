<script lang="ts">
	import { untrack } from 'svelte';
	import { getErrorMessage, getErrorStatus } from '$lib/utils/errors';
	import { api } from '$lib/api';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import { ErrorDisplay } from '$lib/components/ui/error-display';
	import { projectsState, isJsFramework, isJsLanguage } from '$lib/state/projects.svelte';
	import { getTimezone } from '$lib/state/timezone.svelte';
	import { formatDateTime } from '$lib/utils/formatters';
	import { StackTraceCard, EventCard, EventsTable } from '$lib/components/issues';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import { linkedTraceFrom } from '$lib/types/exceptions';
	import type { ExceptionOccurrence, LinkedTrace, SessionRecording } from '$lib/types/exceptions';
	import { createSmartBackHandler } from '$lib/utils/back-navigation';
	import { resolve } from '$app/paths';
	import ArchiveConfirmationDialog from '$lib/components/archive-confirmation-dialog.svelte';
	import { goto } from '$app/navigation';
	import { toast } from 'svelte-sonner';
	import * as m from '$lib/paraglide/messages';

	let { data } = $props();

	const timezone = $derived(getTimezone());

	let occurrence = $state<ExceptionOccurrence | null>(null);
	let allOccurrences = $state<ExceptionOccurrence[]>([]);
	let loading = $state(true);
	let error = $state('');
	let notFound = $state(false);
	let total = $state(0);
	let linkedTrace = $state<LinkedTrace | null>(null);
	let sessionRecording = $state.raw<SessionRecording | null>(null);
	let sessionId = $state<string | null>(null);
	let showArchiveDialog = $state(false);
	let archiving = $state(false);

	const isMessage = $derived(occurrence?.isMessage ?? false);
	const isJavaScript = $derived(
		(projectsState.currentProject?.framework
			? isJsFramework(projectsState.currentProject.framework)
			: false) || isJsLanguage(occurrence?.attributes?.['telemetry.sdk.language'])
	);
	const isFlutter = $derived(projectsState.currentProject?.framework === 'flutter');
	const isIOS = $derived(
		projectsState.currentProject?.framework === 'ios' ||
			['ios', 'swift'].includes(
				(occurrence?.attributes?.['telemetry.sdk.language'] ?? '').toLowerCase()
			)
	);
	const firstLineOfStackTrace = $derived(
		occurrence?.stackTrace.split('\n')[0] || m.issues_default_exception_title()
	);
	const hasMoreOccurrences = $derived(total > 10);
	const subtitleText = $derived(
		occurrence
			? m.issues_event_from_subtitle({ time: formatDateTime(occurrence.recordedAt, { timezone }) })
			: m.issues_loading()
	);

	let loadSequence = 0;

	async function loadData() {
		const sequence = ++loadSequence;
		loading = true;
		error = '';
		notFound = false;
		linkedTrace = null;
		sessionRecording = null;

		try {
			// Load the specific exception by ID
			const exceptionResponse = await api.post(
				`/exception-stack-traces/by-id/${data.exceptionId}`,
				data.recordedAt ? { recordedAt: data.recordedAt } : {},
				{ projectId: projectsState.currentProjectId ?? undefined }
			);
			if (sequence !== loadSequence) return;
			occurrence = exceptionResponse.exception;
			linkedTrace = linkedTraceFrom(exceptionResponse.relatedEntity);
			sessionRecording = exceptionResponse.sessionRecording ?? null;
			sessionId = exceptionResponse.sessionId ?? null;

			if (!occurrence) {
				notFound = true;
				return;
			}

			// Load all occurrences for this hash (for the events table)
			const response = await api.post(
				`/exception-stack-traces/${data.exceptionHash}`,
				{
					pagination: {
						page: 1,
						pageSize: 10
					}
				},
				{ projectId: projectsState.currentProjectId ?? undefined }
			);

			if (sequence !== loadSequence) return;
			allOccurrences = response.occurrences || [];
			total = response.pagination.total;
		} catch (e) {
			if (sequence !== loadSequence) return;
			console.error(e);
			if (getErrorStatus(e) === 404) {
				notFound = true;
			} else {
				error = getErrorMessage(e) || m.issues_error_load_details();
			}
		} finally {
			if (sequence === loadSequence) loading = false;
		}
	}

	async function archiveIssue(resolvePages: boolean) {
		archiving = true;
		try {
			await api.post(
				'/exception-stack-traces/archive',
				{ hashes: [data.exceptionHash], resolvePages },
				{ projectId: projectsState.currentProjectId ?? undefined }
			);
			toast.success(m.issues_toast_archived_one());
			goto(resolve('/issues'));
		} catch (e) {
			console.error('Archive failed:', e);
			throw e;
		} finally {
			archiving = false;
		}
	}

	$effect(() => {
		void data.exceptionId;
		void data.exceptionHash;
		void data.recordedAt;
		untrack(() => {
			occurrence = null;
			allOccurrences = [];
			sessionId = null;
			loadData();
		});
		return () => {
			loadSequence++;
		};
	});
</script>

<div class="space-y-6">
	<PageHeader
		title={firstLineOfStackTrace}
		subtitle={subtitleText}
		onBack={createSmartBackHandler({
			fallbackPath: resolve('/issues/[exceptionHash]', { exceptionHash: data.exceptionHash })
		})}
	/>

	{#if loading && !occurrence}
		<div class="flex items-center justify-center py-20">
			<LoadingCircle size="xlg" />
		</div>
	{:else if notFound}
		<ErrorDisplay
			status={404}
			title={m.issues_event_not_found_title()}
			description={m.issues_event_not_found_description()}
			onBack={createSmartBackHandler({
				fallbackPath: resolve('/issues/[exceptionHash]', { exceptionHash: data.exceptionHash })
			})}
			backLabel={m.issues_back_to_exception()}
			onRetry={() => loadData()}
		/>
	{:else if error}
		<ErrorDisplay
			status={400}
			title={m.issues_error_title()}
			description={error}
			onBack={createSmartBackHandler({
				fallbackPath: resolve('/issues/[exceptionHash]', { exceptionHash: data.exceptionHash })
			})}
			backLabel={m.issues_back_to_exception()}
			onRetry={() => loadData()}
		/>
	{:else if occurrence}
		<StackTraceCard
			stackTrace={occurrence.stackTrace}
			{isMessage}
			{isJavaScript}
			{isFlutter}
			{isIOS}
			bind:showArchiveDialog
			bind:archiving
		/>

		<EventCard
			{occurrence}
			{linkedTrace}
			{sessionRecording}
			{sessionId}
			title={m.issues_event_title()}
			description={m.issues_event_description()}
		/>

		<EventsTable
			occurrences={allOccurrences}
			exceptionHash={data.exceptionHash}
			{total}
			hasMore={hasMoreOccurrences}
			showViewAll={true}
			currentExceptionId={data.exceptionId}
		/>
	{/if}
</div>

<ArchiveConfirmationDialog
	open={showArchiveDialog}
	onOpenChange={(open) => (showArchiveDialog = open)}
	count={1}
	hashes={[data.exceptionHash]}
	onConfirm={archiveIssue}
/>
