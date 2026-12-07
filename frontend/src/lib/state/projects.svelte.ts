import { dashboardStorage } from '$lib/utils/dashboard-embed';
import { api } from '$lib/api';
import { authState } from './auth.svelte';

export type Framework =
	| 'gin'
	| 'fiber'
	| 'chi'
	| 'fasthttp'
	| 'stdlib'
	| 'custom'
	| 'react'
	| 'svelte'
	| 'vuejs'
	| 'nextjs'
	| 'nestjs'
	| 'express'
	| 'remix'
	| 'jquery'
	| 'react-native'
	| 'hono'
	| 'cloudflare'
	| 'opentelemetry'
	| 'symfony'
	| 'laravel'
	| 'django'
	| 'flutter'
	| 'android'
	| 'ios';

export const FRONTEND_FRAMEWORKS: Framework[] = [
	'react',
	'svelte',
	'vuejs',
	'jquery',
	'react-native',
	'flutter',
	'android',
	'ios'
];
// Browser frameworks, instrumented by the OpenTelemetry SDK (@tracewayapp/frontend 2.x): it sends logs and
// spans, and the backend turns its page performance events (web vitals, long tasks, route timing) into metrics.
export const BROWSER_FRAMEWORKS: Framework[] = ['react', 'svelte', 'vuejs', 'jquery'];
// The OpenTelemetry SDKs take remote collection settings over OpAMP: the browser 2.x SDK, the Flutter, iOS and
// Android 2.x SDKs and the React Native SDK from 2.1.
export const SDK_CONFIG_FRAMEWORKS: Framework[] = [
	...BROWSER_FRAMEWORKS,
	'flutter',
	'ios',
	'android',
	'react-native'
];

export const JS_FRAMEWORKS: Framework[] = [
	'react',
	'svelte',
	'vuejs',
	'nextjs',
	'nestjs',
	'express',
	'remix',
	'jquery',
	'react-native'
];

export const FRAMEWORK_LABELS: Record<Framework, string> = {
	gin: 'Gin',
	fiber: 'Fiber',
	chi: 'Chi',
	fasthttp: 'FastHTTP',
	stdlib: 'Standard Library',
	custom: 'Custom',
	react: 'React',
	svelte: 'Svelte',
	vuejs: 'Vue.js',
	nextjs: 'Next.js',
	nestjs: 'NestJS',
	express: 'Express',
	remix: 'Remix',
	jquery: 'jQuery',
	'react-native': 'React Native',
	hono: 'Hono',
	cloudflare: 'Cloudflare',
	opentelemetry: 'OpenTelemetry',
	symfony: 'Symfony',
	laravel: 'Laravel',
	django: 'Django',
	flutter: 'Flutter',
	android: 'Android',
	ios: 'iOS'
};

export const MOBILE_FRAMEWORKS: Framework[] = ['react-native', 'flutter', 'android', 'ios'];

export function getFrameworkLabel(fw: Framework): string {
	return FRAMEWORK_LABELS[fw] ?? fw;
}

export function isMobileFramework(fw: Framework): boolean {
	return MOBILE_FRAMEWORKS.includes(fw);
}

export function isFrontendFramework(fw: Framework): boolean {
	return FRONTEND_FRAMEWORKS.includes(fw);
}

export function isBrowserFramework(fw: Framework): boolean {
	return BROWSER_FRAMEWORKS.includes(fw);
}

// Sessions and Data Collection are shared by the browser and mobile SDKs.
export function isProjectViewAvailable(fw: Framework, pathname: string): boolean {
	const view = pathname.split('/')[1];
	if (view === 'visitor-paths') return isBrowserFramework(fw);
	if (view === 'data-collection' || view === 'sessions') return SDK_CONFIG_FRAMEWORKS.includes(fw);
	return true;
}

/**
 * The dashboard a browser or mobile project starts with, as the Dashboards page offers it to a project that has
 * none. The server installs it by the project's framework (`defaultTemplateKeysForFramework`).
 */
export function defaultClientDashboard(fw: Framework | undefined): {
	name: string;
	description: string;
} {
	if (fw && isBrowserFramework(fw))
		return {
			name: 'Web Performance',
			description:
				"Web Performance charts the web vitals, route changes and main-thread blocking this project's SDK reports, as percentiles over every page view."
		};
	if (fw === 'flutter')
		return {
			name: 'Flutter Performance',
			description:
				'Flutter Performance charts the app start, screen display times, frames, hangs, unhandled errors, memory and requests the Flutter SDK measures, over every session.'
		};
	if (fw === 'react-native')
		return {
			name: 'React Native Performance',
			description:
				'React Native Performance charts the sessions, users, crashes and requests the React Native SDK measures, by release, operating system, host and country.'
		};
	return {
		name: 'Mobile Performance',
		description:
			'Mobile Performance charts app start, screen display times, frames, hangs and crashes, as percentiles over every session.'
	};
}

/**
 * The metrics whose dimension values fill a client project's release, OS and country filters: two its SDK sends.
 * The React Native SDK measures no app start.
 */
export function clientScopeMetrics(fw: Framework | undefined): string[] {
	if (fw && isBrowserFramework(fw)) return ['browser.page_view', 'browser.web_vital.lcp'];
	if (fw === 'react-native') return ['app.session', 'app.request.duration'];
	return ['app.session', 'app.start.duration'];
}

export function isBackendFramework(fw: Framework): boolean {
	return !isFrontendFramework(fw);
}

export function isJsFramework(fw: Framework): boolean {
	return JS_FRAMEWORKS.includes(fw);
}

export function supportsSymbolUpload(fw: Framework): boolean {
	return isJsFramework(fw) || fw === 'flutter' || fw === 'ios' || fw === 'android';
}

export const JS_LANGUAGES = ['webjs', 'nodejs', 'javascript', 'typescript'];

export function isJsLanguage(lang?: string | null): boolean {
	return !!lang && JS_LANGUAGES.includes(lang.toLowerCase());
}

export function isOtelFramework(fw: Framework): boolean {
	return fw === 'opentelemetry' || fw === 'hono';
}

// Projects created for the retired Traceway Go SDK. Go instruments with OpenTelemetry now, so they get
// the same setup guide as an `opentelemetry` project.
export const LEGACY_GO_FRAMEWORKS: Framework[] = [
	'gin',
	'fiber',
	'chi',
	'fasthttp',
	'stdlib',
	'custom'
];

// Projects created for the retired 1.x Node.js SDKs. Node.js instruments with OpenTelemetry now, so they get
// the same setup guide, opened on Node.js.
export const LEGACY_NODE_FRAMEWORKS: Framework[] = ['nextjs', 'nestjs', 'express', 'remix'];

export function usesOtelSetupGuide(fw: Framework): boolean {
	return (
		fw === 'opentelemetry' ||
		LEGACY_GO_FRAMEWORKS.includes(fw) ||
		LEGACY_NODE_FRAMEWORKS.includes(fw)
	);
}

export function isCloudflareFramework(fw: Framework): boolean {
	return fw === 'cloudflare';
}

export interface Project {
	id: string;
	name: string;
	token: string;
	framework: Framework;
	organizationId: number | null;
	createdAt: string;
	sourceMapToken: string | null;
	backendUrl: string;
	dropHealthyHealthchecks: boolean;
	healthcheckPaths: string[] | null;
	profileLabelAllowlist: string[] | null;
	aiFlaggedTerms: string[] | null;
	aiFlaggedLanguages: string[] | null;
	role?: string;
}

export function isProjectReadonly(project: Project | null): boolean {
	if (!project) return false;
	if (project.role) return project.role === 'readonly';
	if (!project.organizationId) return false;
	return authState.getRoleForOrganization(project.organizationId) === 'readonly';
}

export interface ProjectWithToken extends Project {
	token: string;
}

const PROJECTS_CACHE_KEY = 'PROJECTS_CACHE_V2';

class ProjectsState {
	projects = $state<Project[]>(JSON.parse(dashboardStorage()?.getItem(PROJECTS_CACHE_KEY) || '[]'));
	currentProjectId = $state<string | null>(
		dashboardStorage()?.getItem('CURRENT_PROJECT_ID') ?? null
	);
	loading = $state(false);
	error = $state<string | null>(null);
	loaded = $state(false);

	currentProject = $derived(this.findProject(this.currentProjectId) || this.projects[0] || null);

	canManageCurrentProject = $derived.by(() => {
		const organizationId = this.currentProject?.organizationId;
		if (!organizationId) return false;
		return authState.canManageOrganization(organizationId);
	});

	canWriteCurrentProject = $derived(!isProjectReadonly(this.currentProject));

	constructor() {
		$effect.root(() => {
			$effect(() => {
				if (this.currentProjectId) {
					dashboardStorage()?.setItem('CURRENT_PROJECT_ID', this.currentProjectId);
				} else {
					dashboardStorage()?.removeItem('CURRENT_PROJECT_ID');
				}
			});
		});
	}

	setProjects(projects: Project[]) {
		this.projects = projects;
		this.error = null;
		this.loaded = true;

		// If no current project selected or current project not in list, select first one
		if (!this.currentProjectId || !this.findProject(this.currentProjectId)) {
			this.currentProjectId = this.projects.length > 0 ? this.projects[0].id : null;
		}

		// Cache in localStorage
		dashboardStorage()?.setItem(PROJECTS_CACHE_KEY, JSON.stringify(this.projects));
	}

	async loadProjects() {
		this.loading = true;
		this.error = null;

		try {
			const response = await api.get('/projects');
			this.setProjects(response);
		} catch (e: unknown) {
			const errorMessage = e instanceof Error ? e.message : 'Failed to load projects';
			this.error = errorMessage;

			// Try to load from cache
			const cached = dashboardStorage()?.getItem(PROJECTS_CACHE_KEY);
			if (cached) {
				this.projects = JSON.parse(cached);
			}
		} finally {
			this.loading = false;
			this.loaded = true;
		}
	}

	async createProjects(
		organizationId: number,
		projects: { name: string; framework: Framework }[]
	): Promise<ProjectWithToken[]> {
		const response = await api.post('/projects/batch', { organizationId, projects });
		await this.loadProjects();
		return response.projects;
	}

	async createProject(
		name: string,
		framework: Framework = 'gin',
		organizationId?: number
	): Promise<ProjectWithToken> {
		const targetOrgId = organizationId ?? this.currentProject?.organizationId;
		if (!targetOrgId) {
			throw new Error('No organization selected');
		}
		const created = await this.createProjects(targetOrgId, [{ name, framework }]);
		return created[0];
	}

	async updateProject(
		id: string,
		name: string,
		framework: Framework,
		dropHealthyHealthchecks: boolean,
		healthcheckPaths: string[],
		profileLabelAllowlist: string[],
		aiFlaggedTerms: string[],
		aiFlaggedLanguages: string[]
	): Promise<Project> {
		const response = await api.put(
			'/projects',
			{
				name,
				framework,
				dropHealthyHealthchecks,
				healthcheckPaths,
				profileLabelAllowlist,
				aiFlaggedTerms,
				aiFlaggedLanguages
			},
			{
				projectId: id
			}
		);
		await this.loadProjects();
		return response;
	}

	async deleteProject(id: string, name: string): Promise<void> {
		await api.delete('/projects', { projectId: id }, { name });
		await this.loadProjects();
	}

	async generateSourceMapToken(): Promise<string> {
		const resp = await api.post(
			'/projects/source-map-token',
			{},
			{
				projectId: this.currentProjectId ?? undefined
			}
		);
		await this.loadProjects();
		return resp.sourceMapToken;
	}

	findProject(id: string | null) {
		return this.projects.find((project) => project.id === id);
	}

	selectProject(projectId: string) {
		this.currentProjectId = projectId;
	}

	clear() {
		this.projects = [];
		this.currentProjectId = null;
		this.loaded = false;
		dashboardStorage()?.removeItem(PROJECTS_CACHE_KEY);
	}

	initFromCache() {
		const cached = dashboardStorage()?.getItem(PROJECTS_CACHE_KEY);
		if (cached) {
			this.projects = JSON.parse(cached);
		}
	}
}

export const projectsState = new ProjectsState();
