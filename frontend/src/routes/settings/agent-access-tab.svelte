<script lang="ts">
	import { untrack } from 'svelte';
	import {
		Card,
		CardContent,
		CardDescription,
		CardHeader,
		CardTitle
	} from '$lib/components/ui/card';
	import { Switch } from '$lib/components/ui/switch';
	import { Label } from '$lib/components/ui/label';
	import * as Table from '$lib/components/ui/table';
	import { Badge } from '$lib/components/ui/badge';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import { PaginationFooter } from '$lib/components/ui/pagination-footer';
	import { WarningCallout } from '$lib/components/ui/warning-callout';
	import TableContainer from '$lib/components/traceway/table-container.svelte';
	import EmptyState from '$lib/components/traceway/empty-state.svelte';
	import ErrorRetryBox from '$lib/components/traceway/error-retry-box.svelte';
	import { toast } from 'svelte-sonner';
	import { formatDateTime } from '$lib/utils/formatters';
	import { organizationState, type AgentWriteEvent } from '$lib/state/organization.svelte';
	import * as m from '$lib/paraglide/messages';

	let { organizationId }: { organizationId: number } = $props();

	let saving = $state(false);
	// Overridden while a change is saving, and set back if it fails, so the
	// switch never shows a state the server did not accept.
	let writeEnabled = $derived(organizationState.agentWriteEnabled);
	let events = $state<AgentWriteEvent[]>([]);
	let loading = $state(true);
	let error = $state('');
	let page = $state(1);
	let pageSize = $state(20);
	let total = $state(0);
	let totalPages = $state(0);

	async function loadActivity() {
		loading = true;
		error = '';
		try {
			const res = await organizationState.loadAgentActivity(organizationId, page, pageSize);
			events = res.data;
			total = res.pagination.total;
			totalPages = res.pagination.totalPages;
		} catch (e: unknown) {
			error = e instanceof Error ? e.message : m.settings_agent_error_load();
		} finally {
			loading = false;
		}
	}

	// Only a change of organization reloads from page 1; loadActivity reads
	// page and pageSize, which must not become dependencies of this effect.
	$effect(() => {
		if (organizationId) {
			untrack(() => {
				page = 1;
				loadActivity();
			});
		}
	});

	async function toggle(enabled: boolean) {
		saving = true;
		try {
			await organizationState.setAgentWriteEnabled(organizationId, enabled);
			toast.success(
				enabled ? m.settings_agent_toast_enabled() : m.settings_agent_toast_disabled(),
				{
					position: 'top-center'
				}
			);
		} catch (e: unknown) {
			writeEnabled = organizationState.agentWriteEnabled;
			toast.error(e instanceof Error ? e.message : m.settings_agent_error_update());
		} finally {
			saving = false;
		}
	}

	function describeRoute(event: AgentWriteEvent): string {
		return `${event.method} ${event.path.replace(/^\/api/, '')}`;
	}

	function credentialLabel(event: AgentWriteEvent): string {
		if (event.credentialKind === 'pat') {
			return event.credentialName
				? m.settings_agent_cred_token_named({ name: event.credentialName })
				: m.settings_agent_cred_pat();
		}
		if (event.credentialRef === 'traceway-cli-write') return m.settings_agent_cred_write_cli();
		return event.credentialName
			? m.settings_agent_cred_mcp_named({ name: event.credentialName })
			: m.settings_agent_cred_mcp();
	}
</script>

<Card>
	<CardHeader>
		<CardTitle>{m.settings_agent_title()}</CardTitle>
		<CardDescription>
			{m.settings_agent_desc()}
		</CardDescription>
	</CardHeader>
	<CardContent class="space-y-6">
		<div class="flex items-start justify-between gap-4">
			<div class="space-y-1">
				<Label for="agent-write-toggle">{m.settings_agent_allow_writes()}</Label>
				<div class="space-y-1 text-sm text-muted-foreground">
					<p>{m.settings_agent_when_on()}</p>
					<ul class="list-disc space-y-0.5 pl-5">
						<li>{m.settings_agent_cap_issues()}</li>
						<li>{m.settings_agent_cap_alerts()}</li>
						<li>{m.settings_agent_cap_monitors()}</li>
						<li>{m.settings_agent_cap_postmortems()}</li>
						<li>{m.settings_agent_cap_data_collection()}</li>
					</ul>
					<p>{m.settings_agent_scope_note()}</p>
				</div>
			</div>
			<Switch
				id="agent-write-toggle"
				checked={writeEnabled}
				disabled={saving}
				onCheckedChange={(checked) => {
					writeEnabled = checked;
					toggle(checked);
				}}
			/>
		</div>

		{#if organizationState.agentWriteEnabled}
			<WarningCallout title={m.settings_agent_warning_title()}>
				{m.settings_agent_warning_desc()}
			</WarningCallout>
		{/if}

		<div class="space-y-3">
			<h3 class="text-sm font-medium">{m.settings_agent_activity_title()}</h3>
			{#if loading}
				<div class="flex justify-center py-8"><LoadingCircle size="lg" /></div>
			{:else if error}
				<ErrorRetryBox message={error} onRetry={loadActivity} />
			{:else if events.length === 0}
				<EmptyState message={m.settings_agent_activity_empty()} />
			{:else}
				<TableContainer>
					<Table.Root>
						<Table.Header>
							<Table.Row class="hover:bg-transparent">
								<Table.Head>{m.settings_agent_col_when()}</Table.Head>
								<Table.Head>{m.settings_agent_col_who()}</Table.Head>
								<Table.Head>{m.settings_agent_col_credential()}</Table.Head>
								<Table.Head>{m.settings_agent_col_project()}</Table.Head>
								<Table.Head>{m.settings_agent_col_action()}</Table.Head>
								<Table.Head>{m.settings_agent_col_result()}</Table.Head>
							</Table.Row>
						</Table.Header>
						<Table.Body>
							{#each events as event (event.id)}
								<Table.Row>
									<Table.Cell class="whitespace-nowrap"
										>{formatDateTime(event.createdAt, { format: 'short' })}</Table.Cell
									>
									<Table.Cell>{event.userEmail}</Table.Cell>
									<Table.Cell>{credentialLabel(event)}</Table.Cell>
									<Table.Cell>{event.projectName || event.projectId}</Table.Cell>
									<Table.Cell>
										<code class="rounded bg-muted px-1.5 py-0.5 font-mono text-xs"
											>{describeRoute(event)}</code
										>
									</Table.Cell>
									<Table.Cell>
										{#if event.statusCode < 400}
											<Badge variant="outline">{event.statusCode}</Badge>
										{:else}
											<Badge variant="destructive">{event.statusCode}</Badge>
										{/if}
									</Table.Cell>
								</Table.Row>
							{/each}
						</Table.Body>
					</Table.Root>
				</TableContainer>
				<PaginationFooter
					currentPage={page}
					{totalPages}
					{pageSize}
					totalItems={total}
					onPageChange={(p) => {
						page = p;
						loadActivity();
					}}
					onPageSizeChange={(size) => {
						pageSize = size;
						page = 1;
						loadActivity();
					}}
					{loading}
					itemLabel={m.settings_agent_item_label()}
				/>
			{/if}
		</div>
	</CardContent>
</Card>
