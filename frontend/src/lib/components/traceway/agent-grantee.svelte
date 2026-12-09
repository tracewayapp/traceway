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

	const ROLE_LABELS: Record<string, string> = {
		owner: 'Owner',
		admin: 'Admin',
		user: 'Member',
		readonly: 'Read-only member'
	};

	// Mirrors the agent gate: a write login writes only where an admin opted the
	// organization in and the member's role allows writes at all.
	function access(org: AgentGrantOrganization): { label: string; writes: boolean } {
		if (!write) return { label: 'Read', writes: false };
		if (org.role === 'readonly') return { label: 'Read only: your role', writes: false };
		if (!org.agentWriteEnabled) return { label: 'Read only: writes off', writes: false };
		return { label: 'Read and write', writes: true };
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
			<div class="text-xs text-muted-foreground">Signed in as</div>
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
			Not you?
		</button>
	</div>
	<div class="p-3">
		<div class="mb-2 text-xs text-muted-foreground">
			{#if grantee.organizations.length === 0}
				You are not a member of any organization, so it will see no projects.
			{:else if grantee.organizations.length === 1}
				It will reach every project of this organization:
			{:else}
				It will reach every project of these {grantee.organizations.length} organizations:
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
							{ROLE_LABELS[org.role] ?? org.role} · {org.projectCount}
							{org.projectCount === 1 ? 'project' : 'projects'}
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
