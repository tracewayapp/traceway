<script lang="ts">
	import { ArrowRight } from '@lucide/svelte';
	import { api } from '$lib/api';
	import { organizationContext } from '$lib/state/organization-context.svelte';
	import { Button } from '$lib/components/ui/button';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import { TimeRangePicker } from '$lib/components/ui/time-range-picker';
	import EmptyState from '$lib/components/traceway/empty-state.svelte';
	import ErrorRetryBox from '$lib/components/traceway/error-retry-box.svelte';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import ServiceMapControls from '$lib/components/service-map/service-map-controls.svelte';
	import ServiceMapGraph from '$lib/components/service-map/service-map-graph.svelte';
	import { callsLabel, serviceMapNames } from '$lib/components/service-map/names';
	import { getErrorMessage } from '$lib/utils/errors';
	import { formatDurationMs } from '$lib/utils/formatters';
	import { hrefWithParams } from '$lib/utils/links';
	import { onOrganizationPage } from '$lib/utils/organization-page.svelte';
	import {
		edgeKey,
		FAILING_SHARE,
		failedShare,
		formatFailedShare,
		type ServiceMap
	} from '$lib/utils/service-map';
	import { serviceMapView } from '$lib/state/service-map-view.svelte';
	import { TimeRangeState } from '$lib/utils/time-range-state.svelte';
	import { updateUrl } from '$lib/utils/url-params';
	import * as m from '$lib/paraglide/messages';

	const SHORT_LIST = 12;

	const range = new TimeRangeState('24h');
	let map = $state.raw<ServiceMap | null>(null);
	let rangeSeconds = $state(0);
	let loading = $state(true);
	let error = $state('');
	let selected = $state<string | null>(null);
	let showAll = $state(false);
	let generation = 0;

	async function load(pushToHistory = false) {
		const organizationId = organizationContext.organizationId;
		if (organizationId === null) return;
		const request = ++generation;
		loading = true;
		error = '';
		range.resolvePreset();
		updateUrl(range.urlParams(), { pushToHistory });
		const fromDate = range.fromUTC();
		const toDate = range.toUTC();
		try {
			const found: ServiceMap = await api.post(
				`/organizations/${organizationId}/overview/service-map`,
				{ fromDate, toDate }
			);
			if (request !== generation) return;
			map = found;
			rangeSeconds = (Date.parse(toDate) - Date.parse(fromDate)) / 1000;
			if (!found.nodes.some((node) => node.id === selected)) selected = null;
		} catch (e) {
			if (request !== generation) return;
			map = null;
			error = getErrorMessage(e) || m.org_map_error_load();
		} finally {
			if (request === generation) loading = false;
		}
	}

	onOrganizationPage(
		() => {
			map = null;
			selected = null;
			load();
		},
		() => {
			range.readUrl();
			load();
		}
	);

	const names = $derived(serviceMapNames(map?.nodes ?? []));
	const selectedNode = $derived(map?.nodes.find((node) => node.id === selected));
	const selectedName = $derived(selected ? (names.get(selected)?.title ?? '') : '');
	const connections = $derived(
		(map?.edges ?? [])
			.filter((edge) => !selected || edge.from === selected || edge.to === selected)
			.sort((a, b) => failedShare(b) - failedShare(a) || b.calls - a.calls)
	);
	const shown = $derived(showAll ? connections : connections.slice(0, SHORT_LIST));

	const tracesHref = $derived(
		selectedNode?.kind === 'service' && selectedNode.name
			? hrefWithParams('/organization/traces', {
					organizationId: String(organizationContext.organizationId),
					...range.urlParams(),
					service: selectedNode.name,
					scope: 'all'
				})
			: null
	);
	const selectedProject = $derived(
		organizationContext.projects.find((project) => project.id === selectedNode?.projectId)
	);
</script>

<div class="@container space-y-4">
	<PageHeader title={m.org_map_title()} description={m.org_map_desc()}>
		{#snippet actions()}
			<ServiceMapControls />
			<TimeRangePicker
				bind:fromDate={range.fromDate}
				bind:toDate={range.toDate}
				bind:fromTime={range.fromTime}
				bind:toTime={range.toTime}
				bind:preset={range.preset}
				onApply={(from, to, preset) => {
					range.apply(from, to, preset);
					load(true);
				}}
			/>
		{/snippet}
	</PageHeader>

	{#if loading && !map}
		<div class="flex h-72 items-center justify-center rounded-lg border">
			<LoadingCircle size="xlg" />
		</div>
	{:else if error}
		<ErrorRetryBox message={error} onRetry={() => load()} />
	{:else if map && map.nodes.length === 0}
		<EmptyState message={m.org_map_empty()} />
	{:else if map}
		<div class="overflow-hidden rounded-lg border bg-card {loading ? 'opacity-60' : ''}">
			<ServiceMapGraph
				{map}
				{selected}
				{rangeSeconds}
				onSelect={(key) => {
					selected = selected === key ? null : key;
					showAll = false;
				}}
			/>
		</div>
		{#if serviceMapView.moving || serviceMapView.style === 'tiles' || map.sampledShare < 1 || map.truncated}
			<p class="text-sm text-muted-foreground">
				{#if serviceMapView.moving}{m.org_map_dots_hint()}{/if}
				{#if serviceMapView.style === 'tiles'}{m.org_map_tiles_hint()}{/if}
				{#if map.sampledShare < 1}
					{m.org_map_sampled({
						percent: map.sampledShare.toLocaleString(undefined, {
							style: 'percent',
							maximumSignificantDigits: 2
						})
					})}
				{/if}
				{#if map.truncated}{m.org_map_truncated()}{/if}
			</p>
		{/if}

		<section>
			<div class="mb-2 flex flex-wrap items-center gap-x-3 gap-y-2">
				<h2 class="text-lg font-semibold [overflow-wrap:anywhere]">
					{selected ? m.org_map_connections_of({ name: selectedName }) : m.org_map_connections()}
				</h2>
				{#if connections.length > 1}
					<span class="text-sm text-muted-foreground">{m.org_map_connections_order()}</span>
				{/if}
				{#if selected}
					<div class="flex flex-wrap gap-2 @2xl:ml-auto">
						{#if tracesHref}
							<Button variant="outline" size="sm" href={tracesHref}>
								{m.org_map_view_traces()}
							</Button>
						{/if}
						{#if selectedProject}
							<Button variant="outline" size="sm" href={`/?projectId=${selectedProject.id}`}>
								{m.org_map_open_project({ name: selectedProject.name })}
							</Button>
						{/if}
						<Button variant="ghost" size="sm" onclick={() => (selected = null)}>
							{m.org_map_show_all()}
						</Button>
					</div>
				{/if}
			</div>
			{#if connections.length === 0}
				<p class="rounded-lg border bg-card px-4 py-6 text-center text-sm text-muted-foreground">
					{selected
						? m.org_map_no_connections({ name: selectedName })
						: m.org_map_no_connections_any()}
				</p>
			{:else}
				<ul class="divide-y rounded-lg border bg-card">
					{#each shown as edge (edgeKey(edge))}
						<li
							class="grid grid-cols-2 items-center gap-x-5 gap-y-1 px-4 py-2.5 text-sm text-muted-foreground tabular-nums @2xl:grid-cols-[minmax(0,1.8fr)_1fr_1fr_1fr]"
							data-testid="org-map-connection"
						>
							<span
								class="col-span-2 flex min-w-0 items-center gap-2 font-medium text-foreground @2xl:col-span-1"
							>
								<span class="truncate">{names.get(edge.from)?.title}</span>
								<ArrowRight class="size-3.5 shrink-0 text-muted-foreground" />
								<span class="truncate">{names.get(edge.to)?.title}</span>
							</span>
							<span>{callsLabel(edge.calls)}</span>
							<span class="hidden @2xl:block">
								{m.spans_map_average({ duration: formatDurationMs(edge.avgMs) })}
							</span>
							<span
								class="text-right @2xl:text-left {failedShare(edge) >= FAILING_SHARE
									? 'font-medium text-red-600 dark:text-red-400'
									: ''}"
							>
								{m.spans_map_failed({ percent: formatFailedShare(edge) })}
							</span>
						</li>
					{/each}
				</ul>
				{#if connections.length > SHORT_LIST}
					<Button variant="ghost" size="sm" class="mt-2" onclick={() => (showAll = !showAll)}>
						{showAll
							? m.org_map_show_fewer()
							: m.org_map_show_more({ count: connections.length.toLocaleString() })}
					</Button>
				{/if}
			{/if}
		</section>
	{/if}
</div>
