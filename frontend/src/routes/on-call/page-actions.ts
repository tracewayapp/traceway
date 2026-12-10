import * as m from '$lib/paraglide/messages';
import { toast } from 'svelte-sonner';
import { api } from '$lib/api';
import { projectsState } from '$lib/state/projects.svelte';
import { oncallState } from '$lib/state/oncall.svelte';

function localizedStatus(status: string): string {
	switch (status) {
		case 'open':
			return m.oncall_status_open();
		case 'acknowledged':
			return m.oncall_status_acknowledged();
		case 'resolved':
			return m.oncall_status_resolved();
		default:
			return m.oncall_status_unknown();
	}
}

async function conflictStatus(id: number): Promise<string> {
	try {
		const res = await api.get(`/pages/${id}`, {
			projectId: projectsState.currentProjectId ?? undefined
		});
		return localizedStatus(res?.page?.status ?? 'unknown');
	} catch {
		return m.oncall_status_unknown();
	}
}

// Runs an acknowledge/resolve call with the shared toast handling and sidebar
// badge refresh; callers refresh their own views afterwards.
export async function runPageAction(id: number, action: 'acknowledge' | 'resolve'): Promise<void> {
	try {
		await api.post(
			`/pages/${id}/${action}`,
			{},
			{ projectId: projectsState.currentProjectId ?? undefined }
		);
		toast.success(
			action === 'acknowledge' ? m.oncall_page_acknowledged_toast() : m.oncall_page_resolved_toast()
		);
	} catch (e: unknown) {
		if ((e as { status?: number }).status === 409) {
			toast.error(m.oncall_page_already_status({ status: await conflictStatus(id) }));
		} else {
			toast.error(
				action === 'acknowledge' ? m.oncall_page_ack_failed() : m.oncall_page_resolve_failed()
			);
		}
	}
	oncallState.refreshOpenCount();
}

// Runs a bulk acknowledge/resolve with shared toasts and badge refresh.
// Returns true when the call succeeded (even if every page was skipped), so
// dialogs know whether to close.
export async function runBulkPageAction(
	ids: number[],
	action: 'acknowledge' | 'resolve',
	options: { archiveIssues?: boolean } = {}
): Promise<boolean> {
	try {
		const res = await api.post(
			`/pages/bulk-${action}`,
			action === 'resolve' ? { ids, archiveIssues: options.archiveIssues ?? false } : { ids },
			{ projectId: projectsState.currentProjectId ?? undefined }
		);
		const count = (action === 'acknowledge' ? res.acknowledged : res.resolved) ?? 0;
		const archived = res.archivedIssues ?? 0;
		if (count === 0 && archived === 0) {
			if (action === 'acknowledge') {
				toast.error(
					ids.length === 1
						? m.oncall_page_already_acknowledged()
						: m.oncall_pages_already_acknowledged()
				);
			} else {
				toast.error(
					ids.length === 1 ? m.oncall_page_already_resolved() : m.oncall_pages_already_resolved()
				);
			}
		} else {
			let message: string;
			if (count === 1 && ids.length === 1) {
				message =
					action === 'acknowledge'
						? m.oncall_page_acknowledged_toast()
						: m.oncall_page_resolved_toast();
			} else if (count === 1) {
				message =
					action === 'acknowledge'
						? m.oncall_pages_acknowledged_count_one({ count: String(count) })
						: m.oncall_pages_resolved_count_one({ count: String(count) });
			} else {
				message =
					action === 'acknowledge'
						? m.oncall_pages_acknowledged_count({ count: String(count) })
						: m.oncall_pages_resolved_count({ count: String(count) });
			}
			if (archived === 1) {
				message = m.oncall_pages_with_archived_one({ message });
			} else if (archived > 1) {
				message = m.oncall_pages_with_archived_many({ message, archived: String(archived) });
			}
			toast.success(message);
		}
		oncallState.refreshOpenCount();
		return true;
	} catch {
		if (action === 'acknowledge') {
			toast.error(ids.length === 1 ? m.oncall_page_ack_failed() : m.oncall_pages_ack_failed());
		} else {
			toast.error(
				ids.length === 1 ? m.oncall_page_resolve_failed() : m.oncall_pages_resolve_failed()
			);
		}
		oncallState.refreshOpenCount();
		return false;
	}
}
