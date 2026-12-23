<script lang="ts">
	import { onMount } from 'svelte';
	import { resolve } from '$app/paths';
	import { Film } from '@lucide/svelte';
	import { api } from '$lib/api';
	import type { Project } from '$lib/state/projects.svelte';
	import { formatRelativeTimeAgo } from '$lib/utils/formatters';
	import { createRowClickHandler } from '$lib/utils/navigation';
	import * as Table from '$lib/components/ui/table';
	import { TracewayTableHeader } from '$lib/components/ui/traceway-table-header';
	import { ViewAllTableRow } from '$lib/components/ui/view-all-table-row';
	import * as m from '$lib/paraglide/messages';

	let { project }: { project: Project } = $props();

	interface SessionRow {
		id: string;
		startedAt: string;
		appVersion: string;
		attributes?: Record<string, string>;
	}

	let sessions = $state<SessionRow[]>([]);

	onMount(async () => {
		const to = new Date();
		const from = new Date(to.getTime() - 24 * 60 * 60 * 1000);
		try {
			const response = await api.post(
				'/sessions',
				{
					fromDate: from.toISOString(),
					toDate: to.toISOString(),
					orderBy: 'started_at',
					sortDirection: 'desc',
					pagination: { page: 1, pageSize: 5 }
				},
				{ projectId: project.id }
			);
			sessions = response.data ?? [];
		} catch {
			sessions = [];
		}
	});

	function device(session: SessionRow): string {
		const a = session.attributes ?? {};
		const name = a['device.model.name'] || a['browser.name'] || '';
		const os = [a['os.name'], a['os.version']].filter(Boolean).join(' ');
		return [name, os].filter(Boolean).join(' · ');
	}
</script>

{#if sessions.length > 0}
	<div data-testid="client-latest-sessions">
		<div class="mb-4 flex items-center gap-1">
			<div class="mr-2 flex h-8 w-8 items-center justify-center rounded-md bg-brand/10">
				<Film class="h-5 w-5 text-brand" />
			</div>
			<h2 class="text-2xl font-semibold tracking-tight">{m.shell_client_home_latest_sessions()}</h2>
		</div>
		<div class="overflow-hidden rounded-md border">
			<Table.Root>
				<Table.Header>
					<Table.Row class="hover:bg-transparent">
						<TracewayTableHeader label={m.shell_client_home_col_device()} />
						<TracewayTableHeader
							label={m.shell_client_home_col_version()}
							align="right"
							class="w-[100px]"
						/>
						<TracewayTableHeader
							label={m.shell_client_home_col_started()}
							align="right"
							class="w-[110px]"
						/>
					</Table.Row>
				</Table.Header>
				<Table.Body>
					{#each sessions as session (session.id)}
						<Table.Row
							class="cursor-pointer"
							onclick={createRowClickHandler(
								`${resolve(`/sessions/${session.id}`)}?t=${encodeURIComponent(session.startedAt)}`
							)}
						>
							<Table.Cell class="max-w-[480px] py-3">
								<div class="truncate text-[15px]/6 font-semibold">
									{session.attributes?.['user.id'] || m.shell_client_home_anonymous()}
								</div>
								<div class="truncate text-sm text-muted-foreground">{device(session)}</div>
							</Table.Cell>
							<Table.Cell class="py-3 text-right font-mono text-sm"
								>{session.appVersion || '—'}</Table.Cell
							>
							<Table.Cell class="py-3 text-right text-sm text-muted-foreground tabular-nums"
								>{formatRelativeTimeAgo(session.startedAt)}</Table.Cell
							>
						</Table.Row>
					{/each}
					<ViewAllTableRow
						colspan={3}
						href="/sessions?preset=24h"
						label={m.shell_client_home_view_all_sessions()}
					/>
				</Table.Body>
			</Table.Root>
		</div>
	</div>
{/if}
