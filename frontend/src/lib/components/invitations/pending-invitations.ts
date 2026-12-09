import { api } from '$lib/api';
import type { UserOrganizationResponse } from '$lib/state/auth.svelte';
import type { Project } from '$lib/state/projects.svelte';

export interface PendingInvitation {
	id: number;
	organizationId: number;
	organizationName: string;
	inviterName: string;
	role: string;
	expiresAt: string;
	createdAt: string;
}

export interface JoinedOrganization {
	organizationId: number;
	organizations: UserOrganizationResponse[];
	projects: Project[];
}

// A failed lookup must never block someone from creating an organization, so it
// reads as "no invitations".
export async function loadPendingInvitations(): Promise<PendingInvitation[]> {
	try {
		return ((await api.get('/me/invitations')) as PendingInvitation[]) ?? [];
	} catch {
		return [];
	}
}

export async function acceptPendingInvitation(id: number): Promise<JoinedOrganization> {
	return (await api.post(`/me/invitations/${id}/accept`, {})) as JoinedOrganization;
}
