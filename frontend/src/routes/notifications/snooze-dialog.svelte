<script lang="ts">
	import * as AlertDialog from '$lib/components/ui/alert-dialog';
	import { Button } from '$lib/components/ui/button';
	import { Clock } from '@lucide/svelte';
	import { toast } from 'svelte-sonner';
	import { api } from '$lib/api';
	import { projectsState } from '$lib/state/projects.svelte';
	import * as m from '$lib/paraglide/messages';

	interface Props {
		open: boolean;
		ruleId: number | null;
		onSaved: () => void;
	}

	let { open = $bindable(), ruleId, onSaved }: Props = $props();

	let loading = $state(false);

	const presets = $derived([
		{ label: m.notif_snooze_30m(), minutes: 30 },
		{ label: m.notif_snooze_1h(), minutes: 60 },
		{ label: m.notif_snooze_4h(), minutes: 240 },
		{ label: m.notif_snooze_8h(), minutes: 480 },
		{ label: m.notif_snooze_24h(), minutes: 1440 }
	]);

	async function snooze(durationMinutes: number) {
		if (!ruleId) return;
		loading = true;

		try {
			await api.post(
				`/notification-rules/${ruleId}/snooze`,
				{ durationMinutes },
				{ projectId: projectsState.currentProjectId ?? undefined }
			);
			toast.success(m.notif_snooze_toast_success());
			onSaved();
		} catch {
			toast.error(m.notif_snooze_toast_error());
		} finally {
			loading = false;
		}
	}

	async function clearSnooze() {
		if (!ruleId) return;
		loading = true;

		try {
			await api.post(
				`/notification-rules/${ruleId}/snooze`,
				{ durationMinutes: 0 },
				{ projectId: projectsState.currentProjectId ?? undefined }
			);
			toast.success(m.notif_snooze_clear_success());
			onSaved();
		} catch {
			toast.error(m.notif_snooze_clear_error());
		} finally {
			loading = false;
		}
	}

	function handleOpenChange(isOpen: boolean) {
		open = isOpen;
	}
</script>

<AlertDialog.Root {open} onOpenChange={handleOpenChange}>
	<AlertDialog.Content class="max-w-sm">
		<AlertDialog.Header>
			<AlertDialog.Title>{m.notif_snooze_title()}</AlertDialog.Title>
			<AlertDialog.Description>
				{m.notif_snooze_desc()}
			</AlertDialog.Description>
		</AlertDialog.Header>

		<div class="grid gap-2">
			{#each presets as preset, __index (__index)}
				<Button
					variant="outline"
					class="w-full justify-start"
					disabled={loading}
					onclick={() => snooze(preset.minutes)}
				>
					<Clock class="mr-2 h-4 w-4" />
					{preset.label}
				</Button>
			{/each}
			<Button
				variant="ghost"
				class="w-full justify-start text-muted-foreground"
				disabled={loading}
				onclick={clearSnooze}
			>
				{m.notif_snooze_clear()}
			</Button>
		</div>

		<AlertDialog.Footer>
			<AlertDialog.Cancel disabled={loading}>{m.notif_action_cancel()}</AlertDialog.Cancel>
		</AlertDialog.Footer>
	</AlertDialog.Content>
</AlertDialog.Root>
