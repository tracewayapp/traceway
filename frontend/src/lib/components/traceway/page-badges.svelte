<script lang="ts">
	import { Badge } from '$lib/components/ui/badge';
	import * as m from '$lib/paraglide/messages';

	interface Props {
		severity?: string;
		urgency?: string;
		status?: string;
		longUrgency?: boolean;
		fallback?: boolean;
	}

	let { severity, urgency, status, longUrgency = false, fallback = false }: Props = $props();
</script>

{#if severity === 'critical'}
	<Badge variant="destructive">{m.shell_badge_critical()}</Badge>
{:else if severity === 'warning'}
	<Badge class="bg-amber-500 text-white">{m.shell_badge_warning()}</Badge>
{:else if severity === 'info'}
	<Badge variant="secondary">{m.shell_badge_info()}</Badge>
{:else if fallback}
	<span class="text-muted-foreground">—</span>
{/if}

{#if urgency === 'high'}
	<Badge class="bg-rose-700 text-white"
		>{longUrgency ? m.shell_badge_high_urgency() : m.shell_badge_high()}</Badge
	>
{:else if urgency === 'low'}
	<Badge variant="secondary"
		>{longUrgency ? m.shell_badge_low_urgency() : m.shell_badge_low()}</Badge
	>
{/if}

{#if status === 'open'}
	<Badge variant="destructive">{m.shell_badge_open()}</Badge>
{:else if status === 'acknowledged'}
	<Badge class="bg-amber-500 text-white">{m.shell_badge_acknowledged()}</Badge>
{:else if status === 'resolved'}
	<Badge class="bg-green-600 text-white">{m.shell_badge_resolved()}</Badge>
{/if}
