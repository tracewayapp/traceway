<script lang="ts">
	import { getErrorMessage, getErrorStatus } from '$lib/utils/errors';
	import * as AlertDialog from '$lib/components/ui/alert-dialog';
	import { Button } from '$lib/components/ui/button';
	import { Input } from '$lib/components/ui/input';
	import { Label } from '$lib/components/ui/label';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import { Plus } from '@lucide/svelte';
	import { toast } from 'svelte-sonner';
	import { api } from '$lib/api';
	import { onMount } from 'svelte';
	import { goto } from '$app/navigation';
	import { resolve } from '$app/paths';
	import { projectsState } from '$lib/state/projects.svelte';
	import * as m from '$lib/paraglide/messages';

	interface Props {
		open: boolean;
		incidentId?: number | null;
		incidentLabel?: string;
	}

	let { open = $bindable(), incidentId = null, incidentLabel = '' }: Props = $props();

	const projectId = $derived(projectsState.currentProjectId);

	let title = $state('');
	let saving = $state(false);
	let dialogError = $state('');
	let mounted = false;

	onMount(() => {
		mounted = true;
		return () => {
			mounted = false;
		};
	});

	$effect(() => {
		if (open) {
			title = '';
			dialogError = '';
		}
	});

	async function create() {
		if (projectId === null) return;
		saving = true;
		dialogError = '';
		try {
			const created = await api.post(
				'/post-mortems',
				{ title, contentMd: '', tags: [], incidentId },
				{ projectId: projectId ?? undefined }
			);
			toast.success(m.monitors_pm_toast_created(), { position: 'top-center' });
			// Navigate only while the page that opened the dialog is still shown.
			if (!mounted) return;
			open = false;
			goto(resolve(`/monitors/post-mortems/${created.id}`));
		} catch (e) {
			if (getErrorStatus(e) !== 403) {
				dialogError = e instanceof Error ? getErrorMessage(e) : m.monitors_pm_create_error();
			}
		} finally {
			saving = false;
		}
	}
</script>

<AlertDialog.Root bind:open>
	<AlertDialog.Content class="sm:max-w-md" interactOutsideBehavior={saving ? 'ignore' : 'close'}>
		<AlertDialog.Header>
			<AlertDialog.Title>{m.monitors_action_new_post_mortem()}</AlertDialog.Title>
			<AlertDialog.Description>
				{#if incidentId}
					{m.monitors_pm_linked_to({
						label: incidentLabel || m.monitors_pm_incident_fallback({ id: incidentId })
					})}
				{/if}
				{m.monitors_pm_new_desc()}
			</AlertDialog.Description>
		</AlertDialog.Header>

		<form
			onsubmit={(e) => {
				e.preventDefault();
				create();
			}}
			class="space-y-4"
		>
			<ErrorAlert error={dialogError} />
			<div class="space-y-2">
				<Label for="new-post-mortem-title">{m.monitors_pm_field_title()}</Label>
				<Input
					id="new-post-mortem-title"
					bind:value={title}
					placeholder={m.monitors_pm_title_placeholder()}
					disabled={saving}
				/>
			</div>
		</form>

		<AlertDialog.Footer>
			<AlertDialog.Cancel disabled={saving}>{m.monitors_action_cancel()}</AlertDialog.Cancel>
			<Button variant="success" onclick={create} disabled={saving}>
				<Plus class="mr-2 h-4 w-4" />
				{saving ? m.monitors_action_creating() : m.monitors_action_new_post_mortem()}
			</Button>
		</AlertDialog.Footer>
	</AlertDialog.Content>
</AlertDialog.Root>
