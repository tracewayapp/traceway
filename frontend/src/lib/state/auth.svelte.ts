import { dashboardStorage } from '$lib/utils/dashboard-embed';
import { clearNavDepth } from '$lib/utils/back-navigation';

export interface UserOrganizationResponse {
	id: number;
	name: string;
	role: string;
	timezone: string;
}

export interface CurrentUser {
	id: number;
	email: string;
	name: string;
}

function readStoredUser(): CurrentUser | null {
	try {
		return JSON.parse(dashboardStorage()?.getItem('CURRENT_USER') || 'null');
	} catch {
		return null;
	}
}

function readStoredToken(): string | null {
	const token = dashboardStorage()?.getItem('AUTH_TOKEN');
	if (!token) return null;
	try {
		const { exp } = JSON.parse(atob(token.split('.')[1].replace(/-/g, '+').replace(/_/g, '/')));
		return exp * 1000 <= Date.now() ? null : token;
	} catch {
		return token;
	}
}

function readStoredOrganizations(): UserOrganizationResponse[] {
	try {
		const parsed = JSON.parse(dashboardStorage()?.getItem('USER_ORGANIZATIONS') || '[]');
		return Array.isArray(parsed) ? parsed : [];
	} catch {
		return [];
	}
}

class AuthState {
	explicitlyLoggedOut = false;
	token = $state<string | null>(readStoredToken());
	organizations = $state<UserOrganizationResponse[]>(readStoredOrganizations());

	user = $state<CurrentUser | null>(readStoredUser());

	isAuthenticated = $derived(!!this.token);

	constructor() {
		$effect.root(() => {
			$effect(() => {
				if (this.token) {
					dashboardStorage()?.setItem('AUTH_TOKEN', this.token);
				} else {
					dashboardStorage()?.removeItem('AUTH_TOKEN');
				}
			});
			$effect(() => {
				if (this.organizations.length > 0) {
					dashboardStorage()?.setItem('USER_ORGANIZATIONS', JSON.stringify(this.organizations));
				} else {
					dashboardStorage()?.removeItem('USER_ORGANIZATIONS');
				}
			});
			$effect(() => {
				if (this.user) {
					dashboardStorage()?.setItem('CURRENT_USER', JSON.stringify(this.user));
				} else {
					dashboardStorage()?.removeItem('CURRENT_USER');
				}
			});
		});
	}

	setToken(token: string) {
		this.explicitlyLoggedOut = false;
		this.token = token;
	}

	setUser(user: CurrentUser | null) {
		this.user = user ? { id: user.id, email: user.email, name: user.name } : null;
	}

	setOrganizations(organizations: UserOrganizationResponse[]) {
		this.organizations = organizations;
	}

	getRoleForOrganization(organizationId: number): string | null {
		const organization = this.organizations.find((o) => o.id === organizationId);
		return organization?.role || null;
	}

	canManageOrganization(organizationId: number): boolean {
		const role = this.getRoleForOrganization(organizationId);
		return role === 'owner' || role === 'admin';
	}

	canWriteOrganization(organizationId: number): boolean {
		return this.getRoleForOrganization(organizationId) !== 'readonly';
	}

	getTimezoneForOrganization(organizationId: number): string | null {
		const organization = this.organizations.find((o) => o.id === organizationId);
		return organization?.timezone || null;
	}

	updateOrganizationTimezone(organizationId: number, timezone: string) {
		const organization = this.organizations.find((o) => o.id === organizationId);
		if (organization) {
			organization.timezone = timezone;
			this.organizations = [...this.organizations];
		}
	}

	logout(reason: 'explicit' | 'session' = 'session') {
		this.explicitlyLoggedOut = reason === 'explicit';
		this.token = null;
		this.organizations = [];
		this.user = null;
		clearNavDepth();
	}
}

export const authState = new AuthState();

export function getCurrentUserFromToken(): { userId: number; email: string } | null {
	const token = authState.token;
	if (!token) return null;
	try {
		const payload = JSON.parse(atob(token.split('.')[1].replace(/-/g, '+').replace(/_/g, '/')));
		if (typeof payload.userId !== 'number') return null;
		return { userId: payload.userId, email: payload.email ?? '' };
	} catch {
		return null;
	}
}
