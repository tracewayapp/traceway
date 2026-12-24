<script lang="ts">
	import { ArrowUpRight, Bot } from '@lucide/svelte';
	import { Badge } from '$lib/components/ui/badge';
	import { Button } from '$lib/components/ui/button';
	import { TracewayTableHeader } from '$lib/components/ui/traceway-table-header';
	import * as Table from '$lib/components/ui/table';
	import FrameworkIcon from '$lib/components/framework-icon.svelte';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import TableContainer from '$lib/components/traceway/table-container.svelte';
	import CountPill from '$lib/components/organization/count-pill.svelte';
	import { authState } from '$lib/state/auth.svelte';
	import { organizationContext } from '$lib/state/organization-context.svelte';
	import { getFrameworkLabel, type Project } from '$lib/state/projects.svelte';
	import { formatRelativeTimeAgo } from '$lib/utils/formatters';
	import { resolveHref } from '$lib/utils/links';
	import { createRowClickHandler } from '$lib/utils/navigation';
	import * as m from '$lib/paraglide/messages';

	const projects = $derived(organizationContext.projects);

	// The coding agent's setup flow (setup token, proposal review) for an organization that already has projects.
	const agentSetupHref = $derived.by(() => {
		const organizationId = organizationContext.organizationId;
		if (organizationId === null || !authState.canWriteOrganization(organizationId)) return null;
		return resolveHref(`/setup?mode=add&organizationId=${organizationId}`);
	});

	function projectRole(project: Project): string {
		const organizationId = organizationContext.organizationId;
		return (
			project.role ||
			(organizationId === null ? null : authState.getRoleForOrganization(organizationId)) ||
			'user'
		);
	}

	function roleLabel(role: string): string {
		switch (role) {
			case 'owner':
				return m.org_projects_role_owner();
			case 'admin':
				return m.org_projects_role_admin();
			case 'readonly':
				return m.org_projects_role_readonly();
			default:
				return m.org_projects_role_member();
		}
	}
</script>

<div class="space-y-4">
	<PageHeader title={m.org_projects_title()} description={m.org_projects_desc()}>
		{#snippet trailing()}
			<CountPill count={projects.length} />
		{/snippet}
		{#snippet actions()}
			{#if agentSetupHref}
				<Button variant="outline" size="sm" href={agentSetupHref}>
					<Bot class="size-4" />
					{m.org_projects_add_with_agent()}
				</Button>
			{/if}
		{/snippet}
	</PageHeader>

	{#if projects.length === 0}
		<div class="rounded-md border py-16 text-center text-sm text-muted-foreground">
			{m.org_projects_empty()}
		</div>
	{:else}
		<TableContainer minWidth="680px">
			<Table.Root>
				<Table.Header>
					<Table.Row>
						<TracewayTableHeader label={m.org_projects_col_project()} />
						<TracewayTableHeader label={m.org_projects_col_framework()} class="w-[200px]" />
						<TracewayTableHeader label={m.org_projects_col_access()} class="w-[130px]" />
						<TracewayTableHeader
							label={m.org_projects_col_added()}
							class="w-[150px]"
							align="right"
						/>
						<TracewayTableHeader label="" class="w-[48px]" />
					</Table.Row>
				</Table.Header>
				<Table.Body>
					{#each projects as project (project.id)}
						<Table.Row
							class="group cursor-pointer"
							onclick={createRowClickHandler(`/?projectId=${project.id}`)}
						>
							<Table.Cell>
								<div class="flex items-center gap-3">
									<div
										class="flex size-9 shrink-0 items-center justify-center rounded-md border bg-muted/30"
									>
										<FrameworkIcon framework={project.framework} class="size-5" />
									</div>
									<span class="font-medium group-hover:text-primary">{project.name}</span>
								</div>
							</Table.Cell>
							<Table.Cell class="text-sm text-muted-foreground">
								{getFrameworkLabel(project.framework)}
							</Table.Cell>
							<Table.Cell>
								<Badge variant="outline">{roleLabel(projectRole(project))}</Badge>
							</Table.Cell>
							<Table.Cell class="text-right text-sm text-muted-foreground">
								{formatRelativeTimeAgo(project.createdAt)}
							</Table.Cell>
							<Table.Cell>
								<ArrowUpRight class="size-4 text-muted-foreground group-hover:text-foreground" />
							</Table.Cell>
						</Table.Row>
					{/each}
				</Table.Body>
			</Table.Root>
		</TableContainer>
	{/if}
</div>
