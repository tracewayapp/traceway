<script lang="ts">
	import * as AlertDialog from '$lib/components/ui/alert-dialog';
	import { Button } from '$lib/components/ui/button';
	import { Checkbox } from '$lib/components/ui/checkbox';
	import { Archive } from '@lucide/svelte';
	import { api } from '$lib/api';
	import { projectsState } from '$lib/state/projects.svelte';
	import * as m from '$lib/paraglide/messages';

	const projectId = projectsState.currentProjectId ?? undefined;

	interface Props {
		open: boolean;
		onOpenChange: (open: boolean) => void;
		count: number;
		hashes: string[];
		onConfirm: (resolvePages: boolean) => Promise<void>;
	}

	let { open, onOpenChange, count, hashes, onConfirm }: Props = $props();
	let loading = $state(false);
	let linkedPages = $state(0);
	let resolvePages = $state(true);

	// On-call pages opened for these issues (new-error/regression rules) can be
	// resolved together with the archive; the option only shows when some exist.
	$effect(() => {
		if (open) {
			resolvePages = true;
			linkedPages = 0;
			loadLinkedPages(hashes);
		}
	});

	async function loadLinkedPages(forHashes: string[]) {
		if (forHashes.length === 0) return;
		try {
			const res = await api.post('/pages/for-issues', { hashes: forHashes }, { projectId });
			linkedPages = res.count ?? 0;
		} catch {
			linkedPages = 0;
		}
	}

	async function handleConfirm() {
		loading = true;
		try {
			await onConfirm(linkedPages > 0 && resolvePages);
			onOpenChange(false);
		} catch {
			// Error handling done in parent, just reset loading
		} finally {
			loading = false;
		}
	}

	function handleCancel() {
		if (!loading) {
			onOpenChange(false);
		}
	}
</script>

<AlertDialog.Root {open} {onOpenChange}>
	<AlertDialog.Content>
		<AlertDialog.Header>
			<AlertDialog.Title>
				{count > 1 ? m.shell_archive_issues_title() : m.shell_archive_issue_title()}
			</AlertDialog.Title>
			<AlertDialog.Description>
				{count > 1 ? m.shell_archive_issues_desc({ count }) : m.shell_archive_issue_desc({ count })}
			</AlertDialog.Description>
		</AlertDialog.Header>
		{#if linkedPages > 0}
			<label class="flex cursor-pointer items-center gap-2 text-sm">
				<Checkbox
					checked={resolvePages}
					onCheckedChange={(checked) => (resolvePages = checked === true)}
					disabled={loading}
					aria-label={m.shell_archive_resolve_pages_aria()}
				/>
				{linkedPages > 1
					? count > 1
						? m.shell_archive_resolve_pages_many_issues({ count: linkedPages })
						: m.shell_archive_resolve_pages_one_issue({ count: linkedPages })
					: count > 1
						? m.shell_archive_resolve_page_many_issues({ count: linkedPages })
						: m.shell_archive_resolve_page_one_issue({ count: linkedPages })}
			</label>
		{/if}
		<AlertDialog.Footer>
			<Button variant="outline" onclick={handleCancel} disabled={loading}>{m.shell_cancel()}</Button
			>
			<Button variant="destructiveOutline" onclick={handleConfirm} disabled={loading}>
				<Archive class="h-4 w-4" />
				{loading ? m.shell_archiving() : m.shell_archive()}
			</Button>
		</AlertDialog.Footer>
	</AlertDialog.Content>
</AlertDialog.Root>
