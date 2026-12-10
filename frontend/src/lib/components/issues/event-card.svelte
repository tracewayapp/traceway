<script lang="ts">
	import { resolve } from '$app/paths';
	import { goto } from '$app/navigation';
	import { Button } from '$lib/components/ui/button';
	import * as Card from '$lib/components/ui/card';
	import * as Tabs from '$lib/components/ui/tabs';
	import { ArrowRight, Radar } from '@lucide/svelte';
	import SdkCaptureDialog from '$lib/components/sdk-config/sdk-capture-dialog.svelte';
	import type { ExceptionOccurrence, LinkedTrace, SessionRecording } from '$lib/types/exceptions';
	import { formatDuration, getStatusColor, formatDateTime } from '$lib/utils/formatters';
	import { getTimezone } from '$lib/state/timezone.svelte';
	import { AttributesGrid } from '$lib/components/ui/attributes-grid';
	import { LabelValue } from '../ui/label-value';
	import {
		projectsState,
		isFrontendFramework,
		SDK_CONFIG_FRAMEWORKS,
		isBrowserFramework
	} from '$lib/state/projects.svelte';
	import SessionReplay from './session-replay.svelte';
	import SessionLogsTable from './session-logs-table.svelte';
	import SessionActionsTable from './session-actions-table.svelte';
	import DistributedTraceCard from '$lib/components/distributed-trace/distributed-trace-card.svelte';
	import {
		loadSessionTimeline,
		pickBreadcrumbs,
		type SessionBreadcrumbs
	} from '$lib/utils/session-timeline';
	import { cleanRecording, recordingOrigin } from '$lib/utils/session-recording';
	import { formatElapsed, formatViewport, hangDetails, screenContext } from '$lib/utils/app-issue';
	import { sdkPlatform } from '$lib/components/sdk-config/sdk-config';
	import * as m from '$lib/paraglide/messages';

	interface Props {
		occurrence: ExceptionOccurrence;
		linkedTrace: LinkedTrace | null;
		sessionRecording?: SessionRecording | null;
		sessionId?: string | null;
		title?: string;
		description?: string;
		timezone?: string;
	}

	const pageProjectId = projectsState.currentProjectId;
	const pageProject = $derived(projectsState.findProject(pageProjectId));

	let {
		occurrence,
		linkedTrace,
		sessionRecording = null,
		sessionId = null,
		title = m.issues_event_title(),
		description = m.issues_event_description(),
		timezone
	}: Props = $props();

	const RELATED_LABELS = $derived({
		endpoint: { label: m.issues_related_endpoint(), route: 'endpoints' },
		task: { label: m.issues_related_task(), route: 'tasks' },
		ai_trace: { label: m.issues_related_ai_trace(), route: 'ai-traces' }
	} as const);

	const tz = $derived(timezone ?? getTimezone());
	// Every SDK stamps where the app or page was; shown whenever the occurrence carries it.
	const screen = $derived(screenContext(occurrence.attributes));
	const isBrowserScreen = $derived(sdkPlatform(pageProject?.framework) === 'browser');
	const screenNoun = $derived(isBrowserScreen ? m.issues_screen_page() : m.issues_screen_screen());
	const hang = $derived(hangDetails(occurrence.stackTrace, occurrence.attributes));
	const isFrontend = $derived(
		pageProject?.framework ? isFrontendFramework(pageProject.framework) : false
	);

	// The clip holds what the SDK uploaded.
	const recording = $derived(cleanRecording(sessionRecording));
	const recordingEvents = $derived(recording?.events ?? null);
	const hasReplay = $derived(!!recordingEvents && recordingEvents.length > 0);
	const replayStatus = $derived(occurrence.attributes?.['traceway.replay.status']);
	const replayExplanation = $derived(
		(
			{
				disabled: m.issues_replay_reason_disabled(),
				cooldown: m.issues_replay_reason_cooldown(),
				session_clip_limit: m.issues_replay_reason_session_clip_limit(),
				trigger_disabled: m.issues_replay_reason_trigger_disabled(),
				sampled_out: m.issues_replay_reason_sampled_out(),
				collection_limit: m.issues_replay_reason_collection_limit(),
				buffer_unavailable: m.issues_replay_reason_buffer_unavailable(),
				requested: m.issues_replay_reason_requested(),
				not_triggered: m.issues_replay_reason_not_triggered()
			} as Record<string, string>
		)[replayStatus ?? ''] ?? m.issues_replay_reason_unknown()
	);
	let timeline = $state<SessionBreadcrumbs | null>(null);
	$effect(() => {
		const id = sessionId;
		const at = Date.parse(occurrence.recordedAt);
		timeline = null;
		if (!id || !isFrontend || !Number.isFinite(at)) return;
		let cancelled = false;
		loadSessionTimeline(id, at - 600_000, at + 1_000, pageProjectId ?? undefined, 'end').then(
			(result) => {
				if (!cancelled) timeline = result;
			}
		);
		return () => {
			cancelled = true;
		};
	});
	const breadcrumbs = $derived(pickBreadcrumbs(timeline, recording));
	// A read cut short at its limit kept the latest breadcrumbs; the oldest of them is where the list becomes complete.
	const truncationNote = $derived.by(() => {
		const rows = [...(timeline?.logs ?? []), ...(timeline?.actions ?? [])];
		if (!timeline?.truncated || rows.length === 0) return '';
		const earliest = rows.reduce((min, row) => Math.min(min, Date.parse(row.timestamp)), Infinity);
		const from = formatDateTime(earliest, { timezone: tz, format: 'datetime-seconds' });
		return m.issues_breadcrumbs_truncated({ from });
	});
	const logs = $derived(breadcrumbs.logs);
	const actions = $derived(breadcrumbs.actions);
	// The player and the tables count from the recording's start, the clip's first event when it does not say; without
	// a recording, times read best relative to the exception.
	const recordingStart = $derived(recordingOrigin(recording));
	const timelineOrigin = $derived(recordingStart ?? occurrence.recordedAt);
	const hasLogs = $derived(logs.length > 0);
	const hasActions = $derived(actions.length > 0);
	// Logs/actions tables are only meaningful for frontend-framework projects.
	// Backend / OTel exception pages must look identical to before.
	const showSessionContext = $derived(isFrontend && (hasLogs || hasActions));
	const defaultTab = $derived(hasLogs ? 'logs' : 'actions');

	let currentTimeMs = $state(0);
	let replayRef = $state<{ seek: (ms: number) => void } | null>(null);

	function handleSeek(offsetMs: number) {
		replayRef?.seek(offsetMs);
	}

	// The OpenTelemetry SDKs (browser, Flutter, iOS, Android, React Native) report whole sessions, so an occurrence
	// links to its session page.
	const hasFullSessions = $derived(
		!!pageProject &&
			(isBrowserFramework(pageProject.framework) ||
				SDK_CONFIG_FRAMEWORKS.includes(pageProject.framework))
	);
	let captureOpen = $state(false);
	const canCapture = $derived(
		!!pageProject &&
			SDK_CONFIG_FRAMEWORKS.includes(pageProject.framework) &&
			projectsState.canWriteCurrentProject
	);
	const captureTarget = $derived.by(() => {
		const attrs = occurrence.attributes ?? {};
		if (attrs['service.instance.id']) {
			return {
				kind: 'instance' as const,
				value: attrs['service.instance.id'],
				label: m.issues_capture_device()
			};
		}
		if (attrs['user.id']) {
			return { kind: 'user' as const, value: attrs['user.id'], label: m.issues_capture_user() };
		}
		return sessionId
			? { kind: 'session' as const, value: sessionId, label: m.issues_capture_session() }
			: null;
	});
</script>

{#snippet sessionActions()}
	{#if hasFullSessions}
		<div class="flex items-center gap-2">
			{#if canCapture && captureTarget}
				<Button variant="outline" size="sm" onclick={() => (captureOpen = true)}>
					<Radar class="size-4" />
					{captureTarget.label}
				</Button>
			{/if}
			<Button variant="outline" size="sm" onclick={() => goto(resolve(`/sessions/${sessionId}`))}>
				{m.issues_view_full_session()}
				<ArrowRight class="size-4" />
			</Button>
		</div>
	{/if}
{/snippet}

{#if canCapture && captureTarget}
	<SdkCaptureDialog bind:open={captureOpen} kind={captureTarget.kind} value={captureTarget.value} />
{/if}

{#if hasFullSessions && (Number(occurrence.attributes?.['traceway.context.evicted']) > 0 || Number(occurrence.attributes?.['traceway.collection.dropped']) > 0)}
	<p class="text-sm text-muted-foreground" role="status">
		{m.issues_context_incomplete({
			evicted: occurrence.attributes?.['traceway.context.evicted'] ?? '0',
			dropped: occurrence.attributes?.['traceway.collection.dropped'] ?? '0'
		})}
	</p>
{/if}

{#if hasFullSessions && !hasReplay}
	<div class="rounded-md border p-4 text-sm" role="status">
		<p class="font-medium">{m.issues_replay_unavailable()}</p>
		<p class="mt-1 text-muted-foreground">{replayExplanation}</p>
		{#if sessionId && hasFullSessions}
			<Button variant="link" class="px-0" onclick={() => goto(resolve(`/sessions/${sessionId}`))}
				>{m.issues_open_session_context()}</Button
			>
		{/if}
	</div>
{/if}

{#if hasReplay}
	<Card.Root class="pb-0">
		<Card.Header class="flex flex-row items-center justify-between gap-2">
			<Card.Title>{m.issues_session_replay_title()}</Card.Title>
			{#if sessionId && hasFullSessions}
				{@render sessionActions()}
			{/if}
		</Card.Header>
		<Card.Content class="p-0">
			{#key recordingEvents}
				<SessionReplay
					issueClip
					bind:this={replayRef}
					events={recordingEvents}
					startedAt={timelineOrigin}
					onTimeUpdate={(ms) => (currentTimeMs = ms)}
				/>
			{/key}
		</Card.Content>
	</Card.Root>
{:else if sessionId}
	<Card.Root>
		<Card.Header class="flex flex-row items-center justify-between gap-2">
			<Card.Title>{m.issues_session_title()}</Card.Title>
			{@render sessionActions()}
		</Card.Header>
		<Card.Content class="text-sm text-muted-foreground">
			{m.issues_session_linked_description()}
		</Card.Content>
	</Card.Root>
{/if}

<!-- Session Context (logs + actions). Frontend projects only. -->
{#if showSessionContext}
	<Card.Root>
		<Card.Header>
			<Card.Title>{m.issues_session_context_title()}</Card.Title>
			<Card.Description>
				{recordingStart
					? m.issues_session_context_desc_recording()
					: m.issues_session_context_desc_exception()}
				{truncationNote}
			</Card.Description>
		</Card.Header>
		<Card.Content>
			<Tabs.Root value={defaultTab}>
				<Tabs.List class="mb-4">
					{#if hasLogs}
						<Tabs.Trigger value="logs">{m.issues_tab_logs({ count: logs.length })}</Tabs.Trigger>
					{/if}
					{#if hasActions}
						<Tabs.Trigger value="actions"
							>{m.issues_tab_actions({ count: actions.length })}</Tabs.Trigger
						>
					{/if}
				</Tabs.List>
				{#if hasLogs}
					<Tabs.Content value="logs">
						<SessionLogsTable
							{logs}
							startedAt={timelineOrigin}
							{currentTimeMs}
							onSeek={handleSeek}
						/>
					</Tabs.Content>
				{/if}
				{#if hasActions}
					<Tabs.Content value="actions">
						<SessionActionsTable
							{actions}
							startedAt={timelineOrigin}
							{currentTimeMs}
							onSeek={handleSeek}
						/>
					</Tabs.Content>
				{/if}
			</Tabs.Root>
		</Card.Content>
	</Card.Root>
{/if}

<Card.Root>
	<Card.Header>
		<Card.Title>{title}</Card.Title>
		<Card.Description>{description}</Card.Description>
	</Card.Header>
	<Card.Content class="space-y-6">
		<!-- Event Details -->
		<div class="grid grid-cols-2 gap-4 {isFrontend ? 'md:grid-cols-2' : 'md:grid-cols-4'}">
			<div class="min-w-0 space-y-1">
				<p class="text-sm text-muted-foreground">{m.issues_col_recorded_at()}</p>
				<p class="font-mono text-sm">{formatDateTime(occurrence.recordedAt, { timezone: tz })}</p>
			</div>
			{#if !isFrontend}
				<div class="min-w-0 space-y-1">
					<p class="text-sm text-muted-foreground">{m.issues_col_server()}</p>
					<p class="font-mono text-sm">{occurrence.serverName || '-'}</p>
				</div>
			{/if}
			<div class="min-w-0 space-y-1">
				<p class="text-sm text-muted-foreground">{m.issues_field_version()}</p>
				<p class="font-mono text-sm">{occurrence.appVersion || '-'}</p>
			</div>
			{#if !isFrontend}
				<div class="min-w-0 space-y-1">
					<p class="text-sm text-muted-foreground">{m.issues_col_trace()}</p>
					<p class="font-mono text-sm break-all">{occurrence.traceId || '-'}</p>
				</div>
			{/if}
		</div>

		{#if hang}
			<hr class="border-border" />
			<div>
				<p class="mb-3 text-sm font-medium">{m.issues_app_hang_title()}</p>
				<div class="grid grid-cols-2 gap-4 md:grid-cols-4">
					<LabelValue
						label={m.issues_app_hang_blocked_for()}
						value={hang.durationMs !== null ? formatElapsed(hang.durationMs) : null}
						mono
					/>
					<LabelValue
						label={m.issues_app_hang_fatal()}
						value={hang.fatal ? m.issues_app_hang_fatal_yes() : m.issues_app_hang_fatal_no()}
						valueClass={hang.fatal ? 'font-medium text-rose-600 dark:text-rose-400' : ''}
					/>
				</div>
			</div>
		{/if}

		{#if screen}
			<hr class="border-border" />
			<div>
				<p class="mb-3 text-sm font-medium">{screenNoun}</p>
				<div class="grid grid-cols-2 gap-4 md:grid-cols-5">
					{#if screen.name}
						<LabelValue label={screenNoun} value={screen.name} mono />
					{/if}
					{#if screen.route}
						<LabelValue label={m.issues_screen_route()} value={screen.route} mono />
					{/if}
					{#if screen.previous}
						<LabelValue
							label={isBrowserScreen
								? m.issues_screen_previous_page()
								: m.issues_screen_previous_screen()}
							value={screen.previous}
							mono
						/>
					{/if}
					{#if screen.durationMs !== undefined}
						<LabelValue
							label={isBrowserScreen
								? m.issues_screen_time_on_page()
								: m.issues_screen_time_on_screen()}
							value={formatElapsed(screen.durationMs)}
							mono
						/>
					{/if}
					{#if screen.viewport}
						<LabelValue
							label={m.issues_screen_viewport()}
							value={formatViewport(screen.viewport)}
							mono
						/>
					{/if}
				</div>
			</div>
		{/if}

		<!-- AttributesGrid -->
		{#if occurrence.attributes && Object.keys(occurrence.attributes).length > 0}
			<hr class="border-border" />
			<div>
				<p class="mb-3 text-sm font-medium">{m.issues_attributes_title()}</p>
				<AttributesGrid attributes={occurrence.attributes} />
			</div>
		{/if}

		<!-- Related Trace -->
		{#if linkedTrace}
			{@const related = RELATED_LABELS[linkedTrace.traceType]}
			<hr class="border-border" />
			<div>
				<p class="mb-3 text-sm font-medium">{m.issues_related_title({ label: related.label })}</p>
				<div class="mb-4 grid grid-cols-2 gap-4 md:grid-cols-4">
					<LabelValue label={related.label} value={linkedTrace.endpoint} mono />
					{#if linkedTrace.traceType === 'endpoint'}
						<LabelValue
							label={m.issues_field_status()}
							value={linkedTrace.statusCode}
							mono
							large
							valueClass={getStatusColor(linkedTrace.statusCode)}
						/>
					{/if}
					<LabelValue
						label={m.issues_field_duration()}
						value={formatDuration(linkedTrace.duration)}
						mono
						large
					/>
					<LabelValue
						label={m.issues_col_recorded_at()}
						value={formatDateTime(linkedTrace.recordedAt, { timezone })}
						mono
					/>
				</div>
				<Button
					variant="outline"
					size="sm"
					onclick={() =>
						goto(
							resolve(
								`/${related.route}/${encodeURIComponent(linkedTrace.endpoint)}/${linkedTrace.id}?preset=24h&t=${encodeURIComponent(linkedTrace.recordedAt)}`
							)
						)}
				>
					{m.issues_view_related_details({ label: related.label })}
					<ArrowRight class="ml-2 h-4 w-4" />
				</Button>
			</div>
		{/if}
	</Card.Content>
</Card.Root>

{#if occurrence.traceId}
	<DistributedTraceCard
		traceId={occurrence.traceId}
		currentExceptionHash={occurrence.exceptionHash}
		recordedAt={linkedTrace?.recordedAt ?? occurrence.recordedAt}
	/>
{/if}
