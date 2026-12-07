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
		const base = 'http://localhost';
		const url = new URL(raw, base);
		// URLSearchParams already decoded returnTo. Inspect the decoded path for
		// unsafe separators, but keep escaped query delimiters in the destination.
		const path = decodeURIComponent(raw.split(/[?#]/, 1)[0]).replace(/[\t\n\r]/g, '');
		if (
			!raw.startsWith('/') ||
			url.origin !== base ||
			path.startsWith('//') ||
			path.startsWith('/\\') ||
			url.pathname.startsWith('//')
		) {
			return '/';
		}
		const projectId = url.searchParams.get('projectId');
		if (!projectId) return raw;
		const project = projects.find((project) => project.id === projectId.toLowerCase());
		if (!project) return '/';
		if (project.id === projectId) return raw;
		url.searchParams.set('projectId', project.id);
		return url.pathname + url.search + url.hash;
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
