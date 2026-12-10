<script lang="ts" module>
	export type AgentGrantOrganization = {
		id: number;
		name: string;
		role: string;
		agentWriteEnabled: boolean;
		projectCount: number;
	};

	export type AgentGrantee = {
		name: string;
		email: string;
		organizations: AgentGrantOrganization[];
	};
</script>

<script lang="ts">
	import { Badge } from '$lib/components/ui/badge';
	import { Building2 } from '@lucide/svelte';
	import * as m from '$lib/paraglide/messages';

	let {
		grantee,
		write,
		onSwitchAccount
	}: {
		grantee: AgentGrantee;
		write: boolean;
		onSwitchAccount: () => void;
	} = $props();

	const initials = $derived(
		(grantee.name || grantee.email)
			.split(/[\s@.]+/)
			.filter(Boolean)
			.slice(0, 2)
			.map((part) => part[0]?.toUpperCase())
			.join('')
	);

	const ROLE_LABELS = $derived<Record<string, string>>({
		owner: m.shell_agent_grantee_role_owner(),
		admin: m.shell_agent_grantee_role_admin(),
		user: m.shell_agent_grantee_role_member(),
		readonly: m.shell_agent_grantee_role_readonly()
	});

	// Mirrors the agent gate: a write login writes only where an admin opted the
	// organization in and the member's role allows writes at all.
	function access(org: AgentGrantOrganization): { label: string; writes: boolean } {
		if (!write) return { label: m.shell_agent_grantee_access_read(), writes: false };
		if (org.role === 'readonly')
			return { label: m.shell_agent_grantee_access_readonly_role(), writes: false };
		if (!org.agentWriteEnabled)
			return { label: m.shell_agent_grantee_access_readonly_writes_off(), writes: false };
		return { label: m.shell_agent_grantee_access_read_write(), writes: true };
	}
</script>

<div class="overflow-hidden rounded-md border text-left">
	<div class="flex items-center gap-3 border-b bg-muted/40 p-3">
		<div
			class="flex size-9 shrink-0 items-center justify-center rounded-full bg-primary text-sm font-semibold text-primary-foreground"
			aria-hidden="true"
		>
			{initials}
		</div>
		<div class="min-w-0 flex-1">
			<div class="text-xs text-muted-foreground">{m.shell_agent_grantee_signed_in_as()}</div>
			{#if grantee.name}
				<div class="truncate text-sm font-medium">{grantee.name}</div>
			{/if}
			<div class="truncate text-sm {grantee.name ? 'text-muted-foreground' : 'font-medium'}">
				{grantee.email}
			</div>
		</div>
		<button
			type="button"
			class="shrink-0 cursor-pointer text-xs text-muted-foreground underline underline-offset-2 hover:text-foreground"
			onclick={onSwitchAccount}
		>
			{m.shell_agent_grantee_not_you()}
		</button>
	</div>
	<div class="p-3">
		<div class="mb-2 text-xs text-muted-foreground">
			{#if grantee.organizations.length === 0}
				{m.shell_agent_grantee_no_orgs()}
			{:else if grantee.organizations.length === 1}
				{m.shell_agent_grantee_one_org()}
			{:else}
				{m.shell_agent_grantee_many_orgs({ count: String(grantee.organizations.length) })}
			{/if}
		</div>
		<ul class="max-h-52 space-y-2 overflow-y-auto">
			{#each grantee.organizations as org (org.id)}
				{@const a = access(org)}
				<li class="flex items-center gap-2">
					<Building2 class="size-4 shrink-0 text-muted-foreground" />
					<div class="min-w-0 flex-1">
						<div class="truncate text-sm font-medium">{org.name}</div>
						<div class="text-xs text-muted-foreground">
							{org.projectCount === 1
								? m.shell_agent_grantee_org_meta_one({
										role: ROLE_LABELS[org.role] ?? org.role,
										count: String(org.projectCount)
									})
								: m.shell_agent_grantee_org_meta_other({
										role: ROLE_LABELS[org.role] ?? org.role,
										count: String(org.projectCount)
									})}
						</div>
					</div>
					<Badge
						variant="outline"
						class={a.writes ? 'border-[#ffab01] text-[#b97c00] dark:text-[#ffab01]' : ''}
					>
						{a.label}
					</Badge>
				</li>
			{/each}
		</ul>
	</div>
</div>
