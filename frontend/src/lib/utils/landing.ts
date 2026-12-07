export interface LandingOrganization {
	id: number;
}

export interface LandingProject {
	id: string;
	organizationId: number | null;
}

export function accessibleReturnPath(raw: string | null, projects: LandingProject[]): string {
	if (!raw) return '/';
	try {
		const decoded = decodeURIComponent(raw);
		if (!decoded.startsWith('/') || decoded.startsWith('//') || decoded.startsWith('/\\')) {
			return '/';
		}
		const base = 'http://localhost';
		const url = new URL(decoded, base);
		const projectId = url.searchParams.get('projectId');
		if (
			url.origin !== base ||
			(projectId && !projects.some((project) => project.id === projectId))
		) {
			return '/';
		}
		return decoded;
	} catch {
		return '/';
	}
}

export function defaultAuthenticatedPath(
	organizations: LandingOrganization[],
	projects: LandingProject[]
): string {
	const firstOrganization = organizations.find((organization) =>
		projects.some((project) => project.organizationId === organization.id)
	);
	if (firstOrganization) {
		const organizationProjects = projects.filter(
			(project) => project.organizationId === firstOrganization.id
		);
		if (organizationProjects.length > 1) {
			return `/organization?organizationId=${firstOrganization.id}`;
		}
		return `/?projectId=${organizationProjects[0].id}`;
	}

	return projects[0] ? `/?projectId=${projects[0].id}` : '/setup';
}

export function authenticatedLandingPath(
	returnTo: string | null,
	organizations: LandingOrganization[],
	projects: LandingProject[]
): string {
	const requestedPath = accessibleReturnPath(returnTo, projects);
	return requestedPath === '/' ? defaultAuthenticatedPath(organizations, projects) : requestedPath;
}
