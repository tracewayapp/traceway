<script lang="ts">
	import * as m from '$lib/paraglide/messages';
	import * as AlertDialog from '$lib/components/ui/alert-dialog';
	import { Button } from '$lib/components/ui/button';
	import { Check } from '@lucide/svelte';
	import { type OncallPage } from '$lib/state/oncall.svelte';
	import { runBulkPageAction } from './page-actions';

	interface Props {
		open: boolean;
		pages: OncallPage[];
		onAcknowledged: () => void;
	}

	let { open = $bindable(), pages, onAcknowledged }: Props = $props();
	let loading = $state(false);

	async function handleConfirm() {
		if (pages.length === 0) return;
		loading = true;
		try {
			const ok = await runBulkPageAction(
				pages.map((p) => p.id),
				'acknowledge'
			);
			if (ok) {
				open = false;
				onAcknowledged();
			}
		} finally {
			loading = false;
		}
	}

	function handleCancel() {
		if (!loading) {
			open = false;
		}
	}
</script>

<AlertDialog.Root bind:open>
	<AlertDialog.Content>
		<AlertDialog.Header>
			<AlertDialog.Title>
				{pages.length > 1 ? m.oncall_ack_dialog_title_many() : m.oncall_ack_dialog_title_one()}
			</AlertDialog.Title>
			<AlertDialog.Description>
				{pages.length === 1
					? m.oncall_ack_dialog_desc_one()
					: m.oncall_ack_dialog_desc_many({ count: String(pages.length) })}
			</AlertDialog.Description>
		</AlertDialog.Header>
		<AlertDialog.Footer>
			<Button variant="outline" onclick={handleCancel} disabled={loading}
				>{m.oncall_cancel()}</Button
			>
			<Button onclick={handleConfirm} disabled={loading}>
				<Check class="h-4 w-4" />
				{loading
					? m.oncall_acknowledging()
					: pages.length > 1
						? m.oncall_ack_dialog_title_many()
						: m.oncall_ack_dialog_title_one()}
			</Button>
		</AlertDialog.Footer>
	</AlertDialog.Content>
</AlertDialog.Root>
