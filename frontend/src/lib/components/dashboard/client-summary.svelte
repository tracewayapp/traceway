<script lang="ts">
	import { onMount } from 'svelte';
	import { api } from '$lib/api';
	import { isBrowserFramework, type Project } from '$lib/state/projects.svelte';
	import StatTile from '$lib/components/traceway/stat-tile.svelte';
	import type { MetricQueryResponse } from '$lib/types/dashboard';
	import * as m from '$lib/paraglide/messages';

	let { project }: { project: Project } = $props();

	const web = $derived(isBrowserFramework(project.framework));
	let sessions = $state<number | null>(null);
	let errorFree = $state<number | null>(null);
	let errors = $state<number | null>(null);
	let speedMs = $state<number | null>(null);

	onMount(() => {
		const to = new Date();
		const from = new Date(to.getTime() - 24 * 60 * 60 * 1000);
		const options = { projectId: project.id };

		api
			.post('/slos/preview', { sliKind: 'session', sliConfig: {}, bucketMinutes: 1 }, options)
			.then((preview: { total: number; sli: number }) => {
				sessions = preview.total;
				errorFree = preview.total > 0 ? preview.sli : null;
			})
			.catch(() => {});
		api
			.post(
				'/exception-stack-traces',
				{
					fromDate: from.toISOString(),
					toDate: to.toISOString(),
					orderBy: 'count',
					pagination: { page: 1, pageSize: 100 }
				},
				options
			)
			.then((response: { data?: { count: number }[] }) => {
				errors = (response.data ?? []).reduce((sum, issue) => sum + issue.count, 0);
			})
			.catch(() => {});
		api
			.post(
				'/metrics/query',
				{
					from: from.toISOString(),
					to: to.toISOString(),
					wholeRange: true,
					queries: [
						web
							? { name: 'browser.web_vital.lcp', aggregation: 'p75' }
							: {
									name: 'app.start.duration',
									aggregation: 'p75',
									tagFilters: { start_type: 'cold' }
								}
					]
				},
				options
			)
			.then((response: MetricQueryResponse) => {
				speedMs = Object.values(response.results[0]?.series ?? {})[0]?.[0]?.value ?? null;
			})
			.catch(() => {});
	});

	const count = (value: number | null) => value?.toLocaleString() ?? '—';
	const seconds = (ms: number | null) => (ms === null ? '—' : `${(ms / 1000).toFixed(1)} s`);
</script>

<div class="@container" data-testid="client-summary">
	<div
		class="grid grid-cols-2 gap-px overflow-hidden rounded-lg border bg-border *:bg-card @3xl:grid-cols-4"
	>
		<StatTile
			label={m.shell_client_home_error_free()}
			value={errorFree === null ? '—' : `${errorFree.toFixed(1)}%`}
			sub={m.shell_client_home_last_24h()}
		/>
		<StatTile
			label={m.shell_client_home_sessions()}
			value={count(sessions)}
			sub={m.shell_client_home_last_24h()}
		/>
		<StatTile
			label={m.shell_client_home_errors()}
			value={count(errors)}
			sub={m.shell_client_home_last_24h()}
		/>
		<StatTile
			label={web ? m.shell_client_home_lcp() : m.shell_client_home_app_start()}
			value={seconds(speedMs)}
			sub={m.shell_client_home_last_24h()}
		/>
	</div>
</div>
