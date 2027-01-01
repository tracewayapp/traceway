<script lang="ts">
	import '$lib/polyfills';
	import { dashboardStorage, embedPage } from '$lib/utils/dashboard-embed';
	import { browser } from '$app/environment';
	import { resolve } from '$app/paths';
	import './layout.css';
	import { goto, afterNavigate } from '$app/navigation';
	import { authState } from '$lib/state/auth.svelte';
	import { codingAgents } from '$lib/state/coding-agents.svelte';
	import { projectsState, isProjectViewAvailable, type Project } from '$lib/state/projects.svelte';
	import EmptyState from '$lib/components/traceway/empty-state.svelte';
	import { themeState, initTheme, toggleTheme } from '$lib/state/theme.svelte';
	import { initLocale } from '$lib/state/locale.svelte';
	import { loadLocalePreference } from '$lib/state/locale-preference.svelte';
	import * as m from '$lib/paraglide/messages';
	import { getTimezone } from '$lib/state/timezone.svelte';
	import { setShellContext } from '$lib/shell-context';
	import { DateTime } from 'luxon';
	import { incrementNavDepth, decrementNavDepth, clearNavDepth } from '$lib/utils/back-navigation';
	import AppSidebar from '$lib/components/app-sidebar.svelte';
	import MobileNav from '$lib/components/mobile-nav.svelte';
	import AddProjectModal from '$lib/components/add-project-modal.svelte';
	import EditProjectModal from '$lib/components/edit-project-modal.svelte';
	import DashboardCommand from '$lib/components/dashboard/dashboard-command.svelte';
	import {
		isOrganizationUrl,
		organizationContext,
		organizationSettingsHref
	} from '$lib/state/organization-context.svelte';
	import * as Sidebar from '$lib/components/ui/sidebar';
	import { Button } from '$lib/components/ui/button';
	import { ErrorDisplay } from '$lib/components/ui/error-display';
	import { Sun, Moon, LogOut, X } from '@lucide/svelte';
	import { WarningCallout } from '$lib/components/ui/warning-callout';
	import { slide } from 'svelte/transition';
	import { SvelteSet } from 'svelte/reactivity';
	import { onMount } from 'svelte';
	import { Toaster, toast } from 'svelte-sonner';
	import { navigating, page } from '$app/state';
	import { defaultAuthenticatedPath, gotoHref } from '$lib/utils/navigation';
	import { panelScroll } from '$lib/utils/panel-scroll';
	import { DEFAULT_IGNORE_PATTERNS, captureException, init, setRoute } from '@tracewayapp/frontend';
	import * as Tooltip from '$lib/components/ui/tooltip';
	import type { Component } from 'svelte';
	import StatusPageView from '$lib/components/traceway/status-page-view.svelte';
	import { statusDomainSlug } from '$lib/status-domain';
	import { isPublicPath } from './public-paths';
	import type { LayoutProps } from './$types';
	import {
		SELF_MONITORING_IGNORE_ERRORS,
		monitoringTarget,
		shouldMonitorUrl
	} from '$lib/utils/self-monitoring';

	let monitoring = false;

	// Starts on the first URL that may be monitored, so a visit that begins on a status page or on a link
	// carrying a token only starts once it reaches the dashboard, and the public never does.
	function startMonitoring(url: URL) {
		if (monitoring || !__TRACEWAY_URL__ || !shouldMonitorUrl(url, statusDomainSlug)) return;
		monitoring = true;
		const target = monitoringTarget(__TRACEWAY_URL__, url.origin);
		if (!target) {
			console.warn('[Traceway] TRACEWAY_URL is not <token>@<server URL>; self-monitoring is off.');
			return;
		}
		init({
			...target,
			version: __APP_VERSION__,
			environment: import.meta.env.MODE,
			recordAllSessions: true,
			ignoreErrors: [...DEFAULT_IGNORE_PATTERNS, ...SELF_MONITORING_IGNORE_ERRORS]
		});
	}

	if (browser) startMonitoring(new URL(window.location.href));

	$effect(() => {
		startMonitoring(page.url);
	});

	$effect(() => {
		// Every navigation is a view to name, also between two pages of one route, hence the URL.
		void page.url;
		setRoute(page.route.id);
	});

	const projectViewAvailable = $derived(
		!projectsState.currentProject ||
			isProjectViewAvailable(projectsState.currentProject.framework, page.url.pathname)
	);

	const dashboardsAvailable = $derived(
		!!projectsState.currentProject &&
			isProjectViewAvailable(projectsState.currentProject.framework, '/dashboards')
	);

	let { children, data }: LayoutProps = $props();
	const accountUnavailable = $derived(authState.isAuthenticated && data.accountUnavailable);
	let showAddProjectModal = $state(false);
	let showEditProjectModal = $state(false);
	let editingProject = $state<Project | null>(null);
	let showCommandPalette = $state(false);
	let projectPickerOpen = $state(false);

	const isMacPlatform =
		typeof navigator !== 'undefined' && /Mac|iP(hone|ad|od)/.test(navigator.platform);

	function handleGlobalKeydown(e: KeyboardEvent) {
		if ((e.metaKey || e.ctrlKey) && e.key === 'k') {
			if (!authState.isAuthenticated || isPublicPath(page.url.pathname) || !dashboardsAvailable)
				return;
			if (isMacPlatform && !e.metaKey) return;
			if (page.url.pathname === '/dashboards' || organizationContext.active) return;
			e.preventDefault();
			showCommandPalette = !showCommandPalette;
		}
	}

	const SIDEBAR_OPEN_KEY = 'traceway_sidebar_open';
	let sidebarOpen = $state(dashboardStorage()?.getItem(SIDEBAR_OPEN_KEY) !== 'false');
	let CrossSiteNotificationBanner = $state<Component<{ organizationId: number }> | null>(null);
	let HeaderSlot = $state<typeof import('$billing/header-slot.svelte').default | null>(null);
	let GlobalSlot = $state<Component | null>(null);

	const contextOrganizationId = $derived(
		organizationContext.active
			? organizationContext.organizationId
			: (projectsState.currentProject?.organizationId ?? null)
	);
	const bannerOrganizationId = $derived(contextOrganizationId);
	// The banner decides itself whether it shows anything, so its gap waits for a height.
	let bannerHeight = $state(0);

	// Warn when the browser's timezone renders times differently from the
	// organization's timezone (all timestamps are shown in the org timezone).
	// Compare offsets, not zone names — Europe/Berlin vs Europe/Belgrade is
	// not a mismatch worth warning about.
	const browserZone = Intl.DateTimeFormat().resolvedOptions().timeZone;
	const orgZone = $derived(
		(contextOrganizationId ? authState.getTimezoneForOrganization(contextOrganizationId) : null) ||
			getTimezone()
	);
	const timezoneMismatch = $derived.by(() => {
		if (!orgZone || orgZone === browserZone) return false;
		const now = Date.now();
		return (
			DateTime.fromMillis(now, { zone: orgZone }).offset !==
			DateTime.fromMillis(now, { zone: browserZone }).offset
		);
	});

	function zoneLabel(zone: string): string {
		if (zone === 'UTC') return 'UTC';
		return `${zone} (UTC${DateTime.now().setZone(zone).toFormat('Z')})`;
	}

	function zoneOffsetLabel(zone: string): string {
		const now = DateTime.now().setZone(zone);
		return now.offset === 0 ? 'UTC' : `UTC${now.toFormat('Z')}`;
	}

	// Closed per pair of zones, so another organization timezone or a browser in another zone shows
	// the notice again. Zone names rather than offsets, so a daylight saving change does not.
	const timezoneNoticeKey = $derived(`traceway_timezone_notice_closed:${orgZone}|${browserZone}`);
	const closedTimezoneNotices = new SvelteSet<string>();
	const timezoneNoticeClosed = $derived(
		closedTimezoneNotices.has(timezoneNoticeKey) ||
			dashboardStorage()?.getItem(timezoneNoticeKey) === '1'
	);

	function closeTimezoneNotice() {
		dashboardStorage()?.setItem(timezoneNoticeKey, '1');
		closedTimezoneNotices.add(timezoneNoticeKey);
	}

	const timezoneSettingsHref = $derived(
		contextOrganizationId !== null && authState.canManageOrganization(contextOrganizationId)
			? organizationSettingsHref(contextOrganizationId)
			: null
	);

	const timezoneDifference = $derived(
		timezoneMismatch
			? {
					label: zoneOffsetLabel(orgZone),
					organizationZone: zoneLabel(orgZone),
					browserZone: zoneLabel(browserZone),
					settingsHref: timezoneSettingsHref
				}
			: null
	);

	setShellContext({
		get timezone() {
			return timezoneDifference;
		},
		get floatingHelp() {
			return HeaderSlot !== null;
		}
	});

	// An unauthenticated visit to a protected path matches neither layout
	// branch below and would render a blank page; send it to login instead,
	// carrying the original URL so login can return there.
	$effect(() => {
		if (!authState.isAuthenticated && !isPublicPath(page.url.pathname)) {
			const returnTo = page.url.pathname + page.url.search;
			const login =
				authState.explicitlyLoggedOut || returnTo === '/'
					? '/login'
					: `/login?returnTo=${encodeURIComponent(returnTo)}`;
			authState.explicitlyLoggedOut = false;
			gotoHref(login, { replaceState: true });
		}
	});

	// Zero-project accounts have no dashboard to show: they are locked to the
	// standalone /setup flow until their first project exists.
	const needsSetup = $derived(
		authState.isAuthenticated &&
			projectsState.loaded &&
			!projectsState.error &&
			projectsState.projects.length === 0
	);

	const inSetupFlow = $derived(needsSetup || page.url.pathname === '/setup');

	$effect(() => {
		if (needsSetup && !isPublicPath(page.url.pathname) && page.url.pathname !== '/setup') {
			goto(resolve('/setup'), { replaceState: true });
		}
	});

	const landingOwnsRoot = $derived(
		authState.isAuthenticated &&
			projectsState.projects.length > 0 &&
			defaultAuthenticatedPath(authState.organizations, projectsState.projects).startsWith(
				'/organization'
			)
	);

	$effect(() => {
		if (
			statusDomainSlug ||
			accountUnavailable ||
			!authState.isAuthenticated ||
			page.url.pathname !== '/' ||
			page.url.searchParams.has('projectId') ||
			projectsState.projects.length === 0
		) {
			return;
		}
		const destination = defaultAuthenticatedPath(authState.organizations, projectsState.projects);
		if (destination !== '/') {
			gotoHref(destination, { replaceState: true });
		}
	});

	// A successful list refresh can select a fallback without any request returning 403.
	// Commit that selection to the current URL so the keyed page remounts exactly once.
	$effect(() => {
		const url = page.url;
		const requested = url.searchParams.get('projectId');
		const selected = projectsState.currentProjectId;
		if (
			!authState.isAuthenticated ||
			navigating.to ||
			isPublicPath(url.pathname) ||
			isOrganizationUrl(url) ||
			inSetupFlow ||
			!projectsState.loaded ||
			projectsState.error ||
			!requested ||
			!selected ||
			requested === selected ||
			projectsState.findProject(requested) ||
			!projectsState.findProject(selected)
		)
			return;

		const next = new URL(url);
		next.searchParams.set('projectId', selected);
		gotoHref(next.pathname + next.search + next.hash, { replaceState: true, noScroll: true });
	});

	let panelScrollEl = $state<HTMLElement | null>(null);
	panelScroll(() => panelScrollEl);

	// Track navigation depth for smart back buttons
	let lastPathname = '';
	afterNavigate((navigation) => {
		if (!navigation.to?.url) return;
		const newUrl = navigation.to.url;
		const newPathname = newUrl.pathname;

		if (navigation.type === 'enter') {
			// Full page load (direct URL or refresh): the in-app history chain is
			// gone, so smart back buttons must use their fallback path
			clearNavDepth();
		} else if (navigation.type === 'popstate') {
			// Browser back/forward button
			decrementNavDepth();
		} else if (newPathname !== lastPathname) {
			// Navigated to a different page (not just param change)
			incrementNavDepth();
		}
		// Param-only changes (same pathname) don't affect depth

		lastPathname = newPathname;

		// Make the URL the source of truth for the selected project: stamp the
		// current project onto any project-scoped URL that lacks one, so the back
		// button, reloads, and shared links all resolve to the right project.
		if (
			authState.isAuthenticated &&
			!accountUnavailable &&
			!isPublicPath(newPathname) &&
			!isOrganizationUrl(newUrl) &&
			!(newPathname === '/' && landingOwnsRoot) &&
			projectsState.currentProjectId &&
			!newUrl.searchParams.get('projectId')
		) {
			const canonical = new URL(newUrl);
			canonical.searchParams.set('projectId', projectsState.currentProjectId);
			gotoHref(canonical.pathname + canonical.search, {
				replaceState: true,
				noScroll: true,
				keepFocus: true
			});
		}
	});

	// Setup pages share the connection list even when the sidebar is absent.
	$effect.pre(() => {
		if (authState.token) return () => codingAgents.reset();
	});

	$effect(() => {
		if (!authState.isAuthenticated || statusDomainSlug || page.url.pathname === embedPage) return;
		loadLocalePreference();
	});

	$effect(() => {
		if (
			authState.isAuthenticated &&
			!isPublicPath(page.url.pathname) &&
			!accountUnavailable &&
			!projectsState.loading &&
			!projectsState.loaded
		) {
			projectsState.loadProjects();
		}
	});

	onMount(() => {
		document.getElementById('splash')?.remove();
		if (page.url.pathname === embedPage) return;
		initTheme();
		initLocale();
		window.captureException = captureException;

		import('$billing/cross-site-notification-baner.svelte')
			.then((module) => {
				CrossSiteNotificationBanner = module.default;
			})
			.catch(() => {
				// Billing extension not available - expected for open source builds
			});

		import('$billing/header-slot.svelte')
			.then((module) => {
				HeaderSlot = module.default;
			})
			.catch(() => {
				// Billing extension not available - expected for open source builds
			});

		if (!statusDomainSlug) {
			import('$billing/global-slot.svelte')
				.then((module) => {
					GlobalSlot = module.default;
				})
				.catch(() => {
					// Billing extension not available - expected for open source builds
				});
		}
	});

	function handleLogout() {
		authState.logout('explicit');
		projectsState.clear();
	}

	function handleAddProjectClick() {
		const orgs = authState.organizations;
		if (orgs.length > 0 && orgs.every((o) => o.role === 'readonly')) {
			toast.error(m.shell_not_authorized());
			return;
		}
		showAddProjectModal = true;
	}

	function handleProjectCreated() {
		showAddProjectModal = false;
		goto(resolve('/connection'));
	}
</script>

<svelte:head><title>Traceway</title></svelte:head>

<svelte:window onkeydown={handleGlobalKeydown} />

{#snippet accountActions()}
	<div class="ml-auto flex items-center gap-2">
		{#if HeaderSlot}
			<HeaderSlot />
		{/if}
		<Button
			variant="ghost"
			size="icon"
			onclick={toggleTheme}
			title={themeState.isDark ? m.shell_switch_to_light_mode() : m.shell_switch_to_dark_mode()}
		>
			{#if themeState.isDark}
				<Sun class="h-5 w-5" />
			{:else}
				<Moon class="h-5 w-5" />
			{/if}
		</Button>
		<Button variant="ghost" size="icon" onclick={handleLogout} title={m.shell_logout()}>
			<LogOut class="h-5 w-5" />
		</Button>
	</div>
{/snippet}

{#snippet contextNotices()}
	{#if timezoneMismatch && !timezoneNoticeClosed}
		<div class="mb-2" out:slide={{ duration: 200 }}>
			<WarningCallout size="sm">
				{m.shell_timezone_notice_prefix()}<strong class="font-semibold text-foreground"
					>{zoneLabel(orgZone)}</strong
				>{m.shell_timezone_notice_suffix({ browserZone: zoneLabel(browserZone) })}
				{#snippet action()}
					<Button
						variant="ghost"
						size="icon"
						class="-my-1 -mr-1.5 size-7 shrink-0"
						title={m.shell_close()}
						aria-label={m.shell_close()}
						onclick={closeTimezoneNotice}
					>
						<X class="size-4" />
					</Button>
				{/snippet}
			</WarningCallout>
		</div>
	{/if}
	{#if CrossSiteNotificationBanner && bannerOrganizationId !== null}
		<div class={bannerHeight > 0 ? 'mb-4' : ''} bind:clientHeight={bannerHeight}>
			<CrossSiteNotificationBanner organizationId={bannerOrganizationId} />
		</div>
	{/if}
{/snippet}

{#snippet authenticatedOverlays()}
	<AddProjectModal
		open={showAddProjectModal}
		onOpenChange={(open) => (showAddProjectModal = open)}
		onProjectCreated={handleProjectCreated}
		initialOrganizationId={organizationContext.organizationId}
	/>

	<EditProjectModal
		open={showEditProjectModal}
		onOpenChange={(open) => (showEditProjectModal = open)}
		project={editingProject ?? projectsState.currentProject}
	/>

	{#if dashboardsAvailable}
		<DashboardCommand bind:open={showCommandPalette} />
	{/if}
	<Toaster position="top-center" />
{/snippet}

<Tooltip.Provider delayDuration={0}>
	<!-- This is not ideal, but because our layout is a top level route it can end up showing sidebar on the login page (after the login before the transition). -->
	<!-- We could consider moving this to a lower level layout for the actual app, for now it's just a path check -->
	{#if statusDomainSlug}
		<main class="h-screen w-screen">
			<StatusPageView slug={statusDomainSlug} />
		</main>
	{:else if accountUnavailable}
		<ErrorDisplay
			status={503}
			title={m.shell_error_something_went_wrong()}
			description={m.auth_callback_load_failed()}
			onRetry={() => window.location.reload()}
			onBack={handleLogout}
			backLabel={m.shell_logout()}
		/>
	{:else if authState.isAuthenticated && !isPublicPath(page.url.pathname) && inSetupFlow}
		<div class="flex min-h-screen flex-col">
			<header class="flex h-14 shrink-0 items-center justify-between px-4">
				{#if themeState.isDark}
					<img
						src="/traceway-logo-white.svg"
						alt={m.shell_traceway_logo_alt()}
						class="h-7 w-auto"
					/>
				{:else}
					<img src="/traceway-logo.png" alt={m.shell_traceway_logo_alt()} class="h-7 w-auto" />
				{/if}
				{@render accountActions()}
			</header>
			<main class="flex flex-1 justify-center px-4 py-10">
				{@render children()}
			</main>
		</div>
		<Toaster position="top-center" />
	{:else if authState.isAuthenticated && !isPublicPath(page.url.pathname)}
		<Sidebar.SidebarProvider
			bind:open={sidebarOpen}
			onOpenChange={(open) => dashboardStorage()?.setItem(SIDEBAR_OPEN_KEY, String(open))}
		>
			<AppSidebar
				onAddProject={handleAddProjectClick}
				onEditProject={(project) => {
					editingProject = project;
					showEditProjectModal = true;
				}}
				onLogout={handleLogout}
				bind:pickerOpen={projectPickerOpen}
			/>
			<Sidebar.SidebarInset class="md:h-[calc(100svh-1rem)] md:overflow-hidden">
				<MobileNav onOpenPicker={() => (projectPickerOpen = true)} />
				<main
					bind:this={panelScrollEl}
					data-app-scroll
					class={[
						'min-w-0 flex-1 p-4 md:min-h-0 md:overflow-y-auto',
						// Lets the end of a page scroll clear of the floating help button. A page that ends in
						// a pagination footer keeps clear of it sideways instead.
						HeaderSlot && 'pb-20 has-data-pagination-footer:pb-4'
					]}
				>
					{@render contextNotices()}
					{#if projectViewAvailable}
						{#key organizationContext.active ? 'organization' : (page.url.searchParams.get('projectId') ?? projectsState.currentProjectId)}
							{@render children()}
						{/key}
					{:else}
						<EmptyState message={m.shell_view_not_available()} />
					{/if}
				</main>
			</Sidebar.SidebarInset>
		</Sidebar.SidebarProvider>
		{#if HeaderSlot}
			<HeaderSlot placement="floating" />
		{/if}
		{@render authenticatedOverlays()}
	{:else if isPublicPath(page.url.pathname)}
		<main class="h-screen w-screen">
			{@render children()}
		</main>
	{/if}
</Tooltip.Provider>

{#if GlobalSlot}
	<GlobalSlot />
{/if}
