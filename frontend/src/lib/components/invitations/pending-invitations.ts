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

export interface MyInvitations {
	invitations: PendingInvitation[];
	canCreateOrganization: boolean;
}

export async function loadPendingInvitations(): Promise<MyInvitations> {
	const mine = (await api.get('/me/invitations')) as MyInvitations;
	return { invitations: mine.invitations ?? [], canCreateOrganization: mine.canCreateOrganization };
}

export async function acceptPendingInvitation(id: number): Promise<JoinedOrganization> {
	return (await api.post(`/me/invitations/${id}/accept`, {})) as JoinedOrganization;
}
