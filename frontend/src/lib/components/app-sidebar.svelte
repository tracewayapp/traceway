<script lang="ts">
	import { onMount, tick, type Component } from 'svelte';
	import * as Sidebar from '$lib/components/ui/sidebar';
	import { useSidebar } from '$lib/components/ui/sidebar';
	import * as DropdownMenu from '$lib/components/ui/dropdown-menu';
	import { dashboardsNav } from '$lib/state/dashboards-nav.svelte';
	import { docsHrefForPath } from '$lib/utils/docs-links';
	import { oncallState } from '$lib/state/oncall.svelte';
	import { monitorsState } from '$lib/state/monitors.svelte';
	import { slosState } from '$lib/state/slos.svelte';
	import { organizationContext, organizationHref } from '$lib/state/organization-context.svelte';
	import { authState, type CurrentUser } from '$lib/state/auth.svelte';
	import {
		Activity,
		Bell,
		BellRing,
		Workflow,
		Bug,
		Boxes,
		Link2,
		ChartGantt,
		ChartNoAxesCombined,
		ChevronRight,
		ChevronsUpDown,
		Contact,
		ExternalLink,
		FileText,
		Film,
		Route,
		Flame,
		Gauge,
		Goal,
		ListEnd,
		LogOut,
		Moon,
		PhoneCall,
		Settings,
		SlidersHorizontal,
		Sun,
		Tag,
		BookOpen,
		KeyRound,
		Upload,
		LayoutDashboard,
		LayoutGrid,
		Waypoints
	} from '@lucide/svelte';
	import { themeState, toggleTheme } from '$lib/state/theme.svelte';
	import {
		projectsState,
		isFrontendFramework,
		isCloudflareFramework,
		isProjectViewAvailable,
		type Project
	} from '$lib/state/projects.svelte';
	import { page } from '$app/state';
	import { api } from '$lib/api';
	import { addStickyParamsToHref, createRowClickHandler, gotoHref } from '$lib/utils/navigation';
	import { sectionHref } from '$lib/utils/page-sections';
	import { scrollFade } from '$lib/utils/scroll-fade';
	import { resolveHref } from '$lib/utils/links';
	import FrameworkIcon from '$lib/components/framework-icon.svelte';
	import ProjectPickerDialog from '$lib/components/project-picker-dialog.svelte';
	import SidebarFlyout from '$lib/components/sidebar-flyout.svelte';
	import { SidebarFlyouts } from '$lib/components/sidebar-flyouts.svelte';
	import CodingAgentsButton from '$lib/components/coding-agents/coding-agents-button.svelte';
	import CodingAgentsDialog from '$lib/components/coding-agents/coding-agents-dialog.svelte';
	import { codingAgents } from '$lib/state/coding-agents.svelte';
	import { cn } from '$lib/utils';
	import * as m from '$lib/paraglide/messages';

	interface Props {
		onAddProject: () => void;
		onEditProject: (project: Project) => void;
		onLogout: () => void;
		pickerOpen: boolean;
	}

	let { onAddProject, onEditProject, onLogout, pickerOpen = $bindable(false) }: Props = $props();

	// A page listed under its parent. The parent's first one also stands for its detail pages.
	interface SubItem {
		id: string;
		title: string;
		href: string;
		// For a sub-page the path does not name, such as a dashboard.
		active?: boolean;
	}

	interface SidebarItem {
		id: string;
		Icon: typeof LayoutDashboard | Component;
		href: string;
		title: string;
		stickyParams: string[];
		adminOnly?: boolean;
		exact?: boolean;
		// A blue "New" chip on the right, for a recently added page.
		isNew?: boolean;
		children?: SubItem[];
		// Runs in place of the navigation, for an item that opens a sheet or another site.
		action?: () => void;
	}

	interface SidebarGroup {
		id: string;
		title?: string;
		items: SidebarItem[];
	}

	const dashboardLinks = $derived.by(() => {
		const projectId = projectsState.currentProjectId;
		if (!projectId) return undefined;
		const dashboards = dashboardsNav.byProject[projectId];
		if (dashboards?.length === 0) return undefined;
		return (dashboards ?? []).map((dashboard) => ({
			id: String(dashboard.id),
			title: dashboard.name,
			href: `/dashboards?dashboard=${dashboard.id}`,
			active: String(dashboard.id) === dashboardsNav.activeId
		}));
	});

	const hiddenForBrowser = new Set(['endpoints', 'tasks', 'profiles', 'ai-traces', 'monitors']);
	const hiddenForCloudflare = new Set(['dashboards']);
	// Items that only make sense for frontend (browser) projects - dropped from
	// the sidebar for any other framework, so a Go backend project doesn't
	// surface a Sessions tab that can never be populated.
	const frontendOnly = new Set(['sessions']);

	// The extension's page at /ai-sre (Traceway Cloud's AI SRE): its module names the
	// sidebar item and says who sees it, and the item shows only while the server runs
	// the page (available()). The open-source build resolves the module to null.
	interface ExtensionNav {
		title: string;
		icon: Component;
		isNew?: boolean;
		visible?: () => boolean;
		sections?: { id: string; title: string }[];
	}
	let extensionNav = $state<ExtensionNav | null>(null);
	import('$billing/ai-sre-page.svelte')
		.then(async (mod) => {
			if (mod.nav && ((await mod.available?.()) ?? true)) extensionNav = mod.nav;
		})
		.catch(() => {});
	const extensionItem = $derived<SidebarItem | null>(
		extensionNav && (extensionNav.visible?.() ?? true)
			? {
					id: 'ai-sre',
					Icon: extensionNav.icon,
					href: '/ai-sre',
					title: extensionNav.title,
					stickyParams: ['organizationId'],
					isNew: extensionNav.isNew,
					children: extensionNav.sections?.map(({ id, title }) => ({
						id,
						title,
						href: sectionHref('/ai-sre', id)
					}))
				}
			: null
	);

	const timeParams = ['preset', 'from', 'to'];

	const allItems = $derived({
		dashboard: {
			id: 'dashboard',
			Icon: LayoutDashboard,
			href: '/',
			title: m.shell_nav_dashboard(),
			stickyParams: []
		},
		issues: {
			id: 'issues',
			Icon: Bug,
			href: '/issues',
			title: m.shell_nav_issues(),
			stickyParams: timeParams
		},
		dashboards: {
			id: 'dashboards',
			Icon: ChartNoAxesCombined,
			href: '/dashboards',
			title: m.shell_nav_metrics(),
			stickyParams: timeParams,
			children: dashboardLinks
		},
		endpoints: {
			id: 'endpoints',
			Icon: Gauge,
			href: '/endpoints',
			title: m.shell_nav_endpoints(),
			stickyParams: timeParams
		},
		spans: {
			id: 'spans',
			Icon: ChartGantt,
			href: '/spans',
			title: m.shell_nav_traces(),
			stickyParams: timeParams
		},
		logs: {
			id: 'logs',
			Icon: FileText,
			href: '/logs',
			title: m.shell_nav_logs(),
			stickyParams: timeParams
		},
		tasks: {
			id: 'tasks',
			Icon: ListEnd,
			href: '/tasks',
			title: m.shell_nav_tasks(),
			stickyParams: timeParams
		},
		profiles: {
			id: 'profiles',
			Icon: Flame,
			href: '/profiles',
			title: m.shell_nav_profiles(),
			stickyParams: timeParams
		},
		sessions: {
			id: 'sessions',
			Icon: Film,
			href: '/sessions',
			title: m.shell_nav_sessions(),
			stickyParams: timeParams
		},
		'visitor-paths': {
			id: 'visitor-paths',
			Icon: Route,
			href: '/visitor-paths',
			title: m.shell_nav_visitor_paths(),
			stickyParams: timeParams
		},
		'ai-traces': {
			id: 'ai-traces',
			Icon: Workflow,
			href: '/ai-traces',
			title: m.shell_nav_ai_traces(),
			stickyParams: timeParams,
			children: [
				{ id: 'traces', title: m.ai_tab_traces(), href: '/ai-traces' },
				{
					id: 'conversations',
					title: m.ai_tab_conversations(),
					href: '/ai-traces/conversations'
				},
				{
					id: 'users',
					title: m.ai_tab_users(),
					href: '/ai-traces/users'
				}
			]
		},
		monitors: {
			id: 'monitors',
			Icon: Activity,
			href: '/monitors',
			title: m.shell_nav_monitors(),
			stickyParams: timeParams,
			children: [
				{
					id: 'monitors',
					title: m.shell_nav_monitors_all(),
					href: '/monitors'
				},
				...(projectsState.canManageCurrentProject
					? [
							{
								id: 'status-pages',
								title: m.monitors_tab_status_pages(),
								href: '/monitors/status-pages'
							}
						]
					: []),
				{
					id: 'post-mortems',
					title: m.monitors_tab_post_mortems(),
					href: '/monitors/post-mortems'
				}
			]
		},
		slos: { id: 'slos', Icon: Goal, href: '/slos', title: m.shell_nav_slos(), stickyParams: [] },
		alerts: {
			id: 'alerts',
			Icon: Bell,
			href: '/notifications',
			title: m.shell_nav_alerts(),
			stickyParams: [],
			children: [
				{
					id: 'channels',
					title: m.notif_tab_channels(),
					href: '/notifications'
				},
				{
					id: 'rules',
					title: m.notif_tab_rules(),
					href: '/notifications/rules'
				},
				{
					id: 'history',
					title: m.notif_tab_history(),
					href: '/notifications/history'
				}
			]
		},
		'on-call': {
			id: 'on-call',
			Icon: PhoneCall,
			href: '/on-call',
			title: m.shell_nav_on_call(),
			stickyParams: [],
			children: [
				{ id: 'pages', title: m.oncall_tab_pages(), href: '/on-call' },
				{
					id: 'overview',
					title: m.oncall_tab_overview(),
					href: '/on-call/overview'
				},
				{ id: 'teams', title: m.oncall_tab_teams(), href: '/on-call/teams' },
				{
					id: 'schedules',
					title: m.oncall_tab_schedules(),
					href: '/on-call/schedules'
				},
				{
					id: 'policies',
					title: m.oncall_tab_policies(),
					href: '/on-call/policies'
				}
			]
		},
		connection: {
			id: 'connection',
			Icon: Link2,
			href: '/connection',
			title: m.shell_nav_connection(),
			stickyParams: []
		},
		'data-collection': {
			id: 'data-collection',
			Icon: Upload,
			href: '/data-collection',
			title: m.shell_nav_data_collection(),
			stickyParams: []
		},
		'project-settings': {
			id: 'project-settings',
			Icon: Settings,
			href: '#project-settings',
			title: m.shell_nav_project_settings(),
			stickyParams: [],
			action: () => {
				if (projectsState.currentProject) onEditProject(projectsState.currentProject);
			}
		}
	} satisfies Record<string, SidebarItem>);

	const allGroups = $derived<SidebarGroup[]>([
		{
			id: 'top',
			items: [allItems.dashboard, allItems.issues]
		},
		{
			id: 'explore',
			title: m.shell_group_explore(),
			items: [
				allItems.sessions,
				allItems.endpoints,
				allItems.spans,
				allItems.logs,
				allItems.dashboards,
				allItems.tasks,
				allItems.profiles,
				allItems['ai-traces'],
				allItems['visitor-paths']
			]
		},
		{
			id: 'monitoring',
			title: m.shell_group_monitoring(),
			items: [
				allItems.monitors,
				allItems.slos,
				allItems.alerts,
				allItems['on-call'],
				...(extensionItem ? [extensionItem] : [])
			]
		},
		{
			id: 'configuration',
			title: m.shell_group_configuration(),
			items: [
				allItems.connection,
				allItems['data-collection'],
				...(projectsState.canManageCurrentProject ? [allItems['project-settings']] : [])
			]
		}
	]);

	function itemVisible(item: SidebarItem): boolean {
		if (item.id === 'ai-sre' || item.action) return true;
		const framework = projectsState.currentProject?.framework;
		if (
			framework
				? !isProjectViewAvailable(framework, item.href)
				: ['/data-collection', '/visitor-paths'].includes(item.href)
		) {
			return false;
		}
		if (framework && isFrontendFramework(framework)) return !hiddenForBrowser.has(item.id);
		if (framework && isCloudflareFramework(framework)) {
			return !hiddenForCloudflare.has(item.id) && !frontendOnly.has(item.id);
		}
		return !frontendOnly.has(item.id);
	}

	const projectGroups = $derived(
		allGroups
			.map((group) => ({ ...group, items: group.items.filter(itemVisible) }))
			.filter((group) => group.items.length > 0)
	);
	const projectItems = $derived(projectGroups.flatMap((group) => group.items));

	const organizationGroups = $derived<SidebarGroup[]>(
		[
			{
				id: 'top',
				items: [
					{
						id: 'overview',
						Icon: LayoutDashboard,
						href: '/organization',
						title: m.shell_nav_overview(),
						stickyParams: ['organizationId'],
						exact: true
					},
					{
						id: 'issues',
						Icon: Bug,
						href: '/organization/issues',
						title: m.shell_nav_issues(),
						stickyParams: ['organizationId']
					}
				]
			},
			{
				id: 'explore',
				title: m.shell_group_explore(),
				items: [
					{
						id: 'traces',
						Icon: ChartGantt,
						href: '/organization/traces',
						title: m.shell_nav_traces(),
						stickyParams: ['organizationId', ...timeParams]
					},
					{
						id: 'logs',
						Icon: FileText,
						href: '/organization/logs',
						title: m.shell_nav_logs(),
						stickyParams: ['organizationId', ...timeParams]
					},
					{
						id: 'dashboards',
						Icon: LayoutGrid,
						href: '/organization/dashboards',
						title: m.shell_nav_dashboards(),
						stickyParams: ['organizationId']
					},
					{
						id: 'service-map',
						Icon: Waypoints,
						href: '/organization/service-map',
						title: m.shell_nav_service_map(),
						stickyParams: ['organizationId', ...timeParams]
					}
				]
			},
			{
				id: 'monitoring',
				title: m.shell_group_monitoring(),
				items: [
					...(organizationContext.hasBackendProjects
						? [
								{
									id: 'monitors',
									Icon: Activity,
									href: '/organization/monitors',
									title: m.shell_nav_monitors(),
									stickyParams: ['organizationId']
								}
							]
						: []),
					{
						id: 'on-call',
						Icon: PhoneCall,
						href: '/organization/on-call',
						title: m.shell_nav_on_call(),
						stickyParams: ['organizationId']
					},
					...(extensionItem ? [extensionItem] : [])
				]
			},
			{
				id: 'configuration',
				title: m.shell_group_configuration(),
				items: organizationContext.canManage
					? [
							{
								id: 'organization-settings',
								Icon: Settings,
								href: '/settings',
								title: m.settings_page_title(),
								stickyParams: ['organizationId']
							}
						]
					: []
			}
		].filter((group) => group.items.length > 0)
	);

	const groups = $derived(organizationContext.active ? organizationGroups : projectGroups);
	const items = $derived(groups.flatMap((group) => group.items));

	const sidebar = useSidebar();
	const version = __APP_VERSION__.replace(/^v(?=\d)/, '');
	const iconMode = $derived(!sidebar.isMobile && sidebar.state === 'collapsed');

	// In icon mode the sub-pages of an item open beside its icon.
	const flyouts = new SidebarFlyouts();
	$effect(() => {
		if (!iconMode) flyouts.open(null);
	});

	const homeItem = $derived(items[0]);
	const homeHref = $derived.by(() => {
		void page.url;
		return homeItem ? addStickyParamsToHref(homeItem.href, ...homeItem.stickyParams) : '/';
	});

	function goHome(event: MouseEvent) {
		event.preventDefault();
		if (!homeItem) return;
		sidebar.setOpenMobile(false);
		createRowClickHandler(homeItem.href, ...homeItem.stickyParams)(event);
	}

	function isActive(item: SidebarItem): boolean {
		if (item.action) return false;
		if (page.url.pathname === item.href) return true;
		if (item.exact) return false;
		return page.url.pathname.startsWith(item.href + '/');
	}

	function activeChildId(item: SidebarItem): string | null {
		if (!item.children || !isActive(item)) return null;
		const path = page.url.pathname;
		const named = item.children.find(
			(child, index) =>
				child.active || (index > 0 && (path === child.href || path.startsWith(child.href + '/')))
		);
		return (named ?? item.children[0])?.id ?? null;
	}

	// Explicit opens and closes; an item nobody toggled is open while it is active,
	// until the project or organization changes, after which everything starts closed.
	let toggled = $state<Record<string, boolean>>({});
	let collapseAll = $state(false);

	function isOpen(item: SidebarItem): boolean {
		return toggled[item.id] ?? (!collapseAll && isActive(item));
	}

	const scopeKey = $derived(
		organizationContext.active
			? `organization:${organizationContext.organizationId}`
			: `project:${projectsState.currentProjectId}`
	);
	let previousScopeKey: string | null = null;

	$effect(() => {
		const key = scopeKey;
		if (previousScopeKey !== null && previousScopeKey !== key) {
			toggled = {};
			collapseAll = true;
		}
		previousScopeKey = key;
	});

	function navigate(event: MouseEvent, href: string, stickyParams: string[]) {
		event.preventDefault();
		sidebar.setOpenMobile(false);
		createRowClickHandler(href, ...stickyParams)(event);
	}

	function openDocs() {
		window.open(docsHrefForPath(page.url.pathname), '_blank', 'noopener,noreferrer');
	}

	function openItem(event: MouseEvent, item: SidebarItem) {
		if (item.action) {
			sidebar.setOpenMobile(false);
			item.action();
			return;
		}
		// In icon mode a click opens the flyout and gets here only when it has no links, such as the
		// dashboards before they load.
		if (item.children && !iconMode) {
			event.preventDefault();
			toggled[item.id] = !isOpen(item);
			return;
		}
		navigate(event, item.href, item.stickyParams);
	}

	function badgeCount(item: SidebarItem): number {
		if (item.id === 'monitors') {
			return organizationContext.active
				? organizationContext.downMonitorsCount
				: monitorsState.downChecksCount;
		}
		if (item.id === 'on-call') {
			return organizationContext.active
				? organizationContext.openPagesCount
				: oncallState.openPagesCount;
		}
		if (item.id === 'slos') {
			return organizationContext.active ? 0 : slosState.breachedCount;
		}
		return 0;
	}

	// Synchronous read so the badge tracks project switches.
	$effect(() => {
		if (organizationContext.active) return;
		const projectId = projectsState.currentProjectId;
		if (!projectId) return;
		const hasMonitors = projectItems.some((item) => item.id === 'monitors');
		const hasSlos = projectItems.some((item) => item.id === 'slos');
		oncallState.refreshOpenCount();
		if (hasMonitors) monitorsState.refreshDownCount();
		if (hasSlos) slosState.refreshBreachedCount();
		const interval = setInterval(() => {
			oncallState.refreshOpenCount();
			if (hasMonitors) monitorsState.refreshDownCount();
			if (hasSlos) slosState.refreshBreachedCount();
		}, 60000);
		return () => clearInterval(interval);
	});

	$effect(() => {
		if (!organizationContext.active) return;
		const organizationId = organizationContext.organizationId;
		if (organizationId === null) return;
		organizationContext.refreshCounts(organizationId);
		const interval = setInterval(() => organizationContext.refreshCounts(organizationId), 60000);
		return () => clearInterval(interval);
	});

	onMount(() => {
		codingAgents.refresh();
		const refresh = () => codingAgents.refresh();
		window.addEventListener('focus', refresh);
		return () => {
			window.removeEventListener('focus', refresh);
			codingAgents.reset();
		};
	});

	// Sessions from before the user was kept in the auth state learn it once.
	let userRequested = false;
	$effect(() => {
		if (!authState.isAuthenticated || authState.user || userRequested) return;
		userRequested = true;
		api
			.get('/me/login-bundle')
			.then((bundle: { user?: CurrentUser } | null) => {
				if (bundle?.user) authState.setUser(bundle.user);
			})
			.catch(() => {});
	});

	$effect(() => {
		const projectId = projectsState.currentProjectId;
		if (organizationContext.active || !projectId || !dashboardLinks) return;
		if (isOpen(allItems.dashboards) || flyouts.openId === allItems.dashboards.id) {
			void dashboardsNav.load(projectId);
		}
	});

	// On a short screen the current page's item can sit outside the visible part of the menu.
	let menuEl = $state<HTMLElement | null>(null);
	$effect(() => {
		if (menuEl) return scrollFade(menuEl);
	});
	$effect(() => {
		void page.url.pathname;
		void organizationContext.active;
		const menu = menuEl;
		if (!menu) return;
		tick().then(() =>
			menu.querySelector('[data-active="true"]')?.scrollIntoView({ block: 'nearest' })
		);
	});

	const userName = $derived(authState.user?.name || authState.user?.email || m.shell_nav_account());
	const userInitials = $derived.by(() => {
		const source = authState.user?.name?.trim() || authState.user?.email || '';
		const parts = source.split(/[\s@._-]+/).filter(Boolean);
		const letters = parts.length > 1 ? parts[0][0] + parts[1][0] : (parts[0] ?? '?').slice(0, 2);
		return letters.toUpperCase();
	});
	const onAccountPage = $derived(page.url.pathname.startsWith('/account'));
	let accountMenuOpen = $state(false);
	const accountLit = $derived(onAccountPage || accountMenuOpen);

	const accountSection = $derived(page.params.section ?? 'tokens');
	const accountLinks = $derived([
		{ section: 'tokens', title: m.account_tab_tokens(), Icon: KeyRound },
		{ section: 'contact-methods', title: m.account_tab_contact_methods(), Icon: Contact },
		{ section: 'notification-rules', title: m.account_tab_notification_rules(), Icon: BellRing },
		{ section: 'preferences', title: m.account_tab_preferences(), Icon: SlidersHorizontal }
	]);

	function openAccount(section: string) {
		sidebar.setOpenMobile(false);
		const href = sectionHref('/account', section);
		const organizationId = organizationContext.organizationId;
		gotoHref(
			organizationId === null ? addStickyParamsToHref(href) : organizationHref(href, organizationId)
		);
	}

	const currentOrganizationName = $derived.by(() => {
		const organizationId = projectsState.currentProject?.organizationId;
		if (!organizationId || authState.organizations.length < 2) return '';
		return authState.organizations.find((o) => o.id === organizationId)?.name ?? '';
	});

	function openPicker() {
		sidebar.setOpenMobile(false);
		pickerOpen = true;
	}

	function navFlyoutProps(active: boolean) {
		return {
			sideOffset: 8,
			arrowClasses: 'hidden',
			class: cn(
				'flex h-9 items-center rounded-md border-border bg-popover px-3 text-sm font-medium text-popover-foreground shadow-md',
				active && 'border-transparent bg-sidebar-accent text-sidebar-accent-foreground'
			)
		};
	}
</script>

<Sidebar.Sidebar collapsible="icon" variant="inset" class="dark:border-white/12">
	<Sidebar.SidebarHeader
		class="flex items-stretch overflow-hidden p-4 pb-2 transition-[padding] duration-200 ease-linear group-data-[collapsible=icon]:items-center group-data-[collapsible=icon]:justify-center group-data-[collapsible=icon]:p-2.5"
	>
		<div
			class="flex items-center justify-between gap-2 group-data-[collapsible=icon]:flex-col group-data-[collapsible=icon]:gap-1"
		>
			<a
				{...{ href: resolveHref(homeHref) }}
				onclick={goHome}
				aria-label={homeItem ? m.shell_nav_go_to({ title: homeItem.title }) : m.shell_nav_home()}
				data-testid="sidebar-home"
				title={iconMode ? m.shell_version_label({ version }) : undefined}
				class="flex shrink-0 rounded-md focus-visible:ring-2 focus-visible:ring-sidebar-ring focus-visible:outline-none"
			>
				{#if themeState.isDark}
					<img
						src="/traceway-logo-white.svg"
						alt={m.shell_traceway_logo_alt()}
						class="h-9 w-auto max-w-none shrink-0 group-data-[collapsible=icon]:hidden"
					/>
				{:else}
					<img
						src="/traceway-logo.png"
						alt={m.shell_traceway_logo_alt()}
						class="h-9 w-auto max-w-none shrink-0 group-data-[collapsible=icon]:hidden"
					/>
				{/if}
				<img
					src="/traceway-mark.png"
					alt={m.shell_traceway_logo_alt()}
					class="mt-1.5 hidden size-9 shrink-0 object-contain group-data-[collapsible=icon]:block dark:invert"
				/>
			</a>
			<Sidebar.SidebarTrigger
				class="hidden size-8 text-muted-foreground md:inline-flex"
				title={m.shell_toggle_sidebar()}
				aria-label={m.shell_toggle_sidebar()}
			/>
		</div>
		<Sidebar.SidebarMenu class="mt-2 w-full">
			<Sidebar.SidebarMenuItem>
				<Sidebar.SidebarMenuButton
					size="lg"
					class="border border-sidebar-border bg-background/60 px-2.5 group-data-[collapsible=icon]:justify-center group-data-[collapsible=icon]:border-0 group-data-[collapsible=icon]:bg-transparent dark:bg-white/4"
					aria-label={m.shell_switcher_aria_label()}
					aria-haspopup="dialog"
					data-testid="project-picker-trigger"
					tooltipContent={organizationContext.active
						? organizationContext.organization?.name || m.shell_select_organization()
						: projectsState.currentProject?.name || m.shell_select_project()}
					tooltipContentProps={navFlyoutProps(false)}
					onclick={openPicker}
				>
					{#if organizationContext.active}
						<Boxes class="size-5.5! text-sidebar-foreground" />
						<span class="grid min-w-0 flex-1 leading-tight group-data-[collapsible=icon]:hidden">
							<span class="truncate font-semibold"
								>{organizationContext.organization?.name || m.shell_select_organization()}</span
							>
							<span class="truncate text-xs font-normal text-muted-foreground"
								>{m.shell_nav_overview()}</span
							>
						</span>
					{:else}
						{#if projectsState.currentProject}
							<FrameworkIcon
								framework={projectsState.currentProject.framework}
								class="size-6 shrink-0"
							/>
						{/if}
						<span class="grid min-w-0 flex-1 leading-tight group-data-[collapsible=icon]:hidden">
							<span class="truncate font-semibold"
								>{projectsState.currentProject?.name || m.shell_select_project()}</span
							>
							{#if currentOrganizationName}
								<span class="truncate text-xs font-normal text-muted-foreground"
									>{currentOrganizationName}</span
								>
							{/if}
						</span>
					{/if}
					<ChevronsUpDown
						class="ml-auto size-4! text-muted-foreground group-data-[collapsible=icon]:hidden"
					/>
				</Sidebar.SidebarMenuButton>
			</Sidebar.SidebarMenuItem>
		</Sidebar.SidebarMenu>
	</Sidebar.SidebarHeader>
	<Sidebar.SidebarContent bind:ref={menuEl} class="sidebar-fade gap-0">
		<Sidebar.SidebarGroup
			class="px-4 pt-1 pb-2 transition-[padding] duration-200 ease-linear group-data-[collapsible=icon]:px-2.5"
		>
			<Sidebar.SidebarMenu>
				<Sidebar.SidebarMenuItem>
					<CodingAgentsButton />
				</Sidebar.SidebarMenuItem>
			</Sidebar.SidebarMenu>
		</Sidebar.SidebarGroup>
		{#each groups as group, index (group.id)}
			<Sidebar.SidebarGroup
				data-testid="sidebar-group-{group.id}"
				class={cn(
					'px-4 py-1 transition-[padding] duration-200 ease-linear group-data-[collapsible=icon]:px-2.5',
					// Without labels, a rule keeps the groups apart in icon mode.
					index > 0 &&
						'group-data-[collapsible=icon]:mt-1 group-data-[collapsible=icon]:border-t group-data-[collapsible=icon]:border-sidebar-border group-data-[collapsible=icon]:pt-2'
				)}
			>
				{#if group.title}
					<Sidebar.SidebarGroupLabel class="h-7 text-xs font-medium text-muted-foreground">
						{group.title}
					</Sidebar.SidebarGroupLabel>
				{/if}
				<Sidebar.SidebarGroupContent>
					<Sidebar.SidebarMenu class="gap-0.5">
						{#each group.items as sidebarItem (sidebarItem.id + sidebarItem.href)}
							{@const active = isActive(sidebarItem)}
							{@const badge = badgeCount(sidebarItem)}
							{@const open = !!sidebarItem.children && isOpen(sidebarItem)}
							{@const activeChild = activeChildId(sidebarItem)}
							<Sidebar.SidebarMenuItem data-testid="sidebar-item-{sidebarItem.id}">
								<SidebarFlyout
									{flyouts}
									id={sidebarItem.id}
									title={sidebarItem.title}
									links={sidebarItem.children ?? []}
									activeId={activeChild}
									enabled={iconMode}
									labelProps={navFlyoutProps(active)}
									onNavigate={(e, href) => navigate(e, href, sidebarItem.stickyParams)}
									onclick={(e) => openItem(e, sidebarItem)}
								>
									{#snippet trigger({ props })}
										<Sidebar.SidebarMenuButton
											{...props}
											isActive={active && (iconMode || !activeChild)}
											class={cn(
												'h-8 group-data-[collapsible=icon]:h-9',
												active && activeChild && 'font-semibold'
											)}
											aria-expanded={sidebarItem.children
												? iconMode
													? flyouts.openId === sidebarItem.id
													: open
												: undefined}
										>
											<sidebarItem.Icon />
											<span>{sidebarItem.title}</span>
											{#if sidebarItem.children}
												<ChevronRight
													aria-hidden="true"
													data-testid="sidebar-toggle-{sidebarItem.id}"
													class={cn(
														'ml-auto size-4! text-muted-foreground transition-transform duration-150 group-data-[collapsible=icon]:hidden',
														open && 'rotate-90',
														active && !activeChild && 'text-sidebar-accent-foreground'
													)}
												/>
											{/if}
										</Sidebar.SidebarMenuButton>
									{/snippet}
								</SidebarFlyout>
								{#if badge > 0}
									<span
										class="pointer-events-none absolute top-1 right-1 hidden size-2 rounded-full bg-destructive ring-2 ring-sidebar group-data-[collapsible=icon]:block"
									></span>
								{/if}
								{#if badge > 0}
									<Sidebar.MenuBadge
										class={cn(
											'rounded-full bg-destructive text-[10px] text-white peer-hover/menu-button:text-white peer-data-[active=true]/menu-button:text-white',
											// Its item grows with the open sub-list; stay on the parent row.
											sidebarItem.children && 'end-7 top-4'
										)}
									>
										{badge}
									</Sidebar.MenuBadge>
								{:else if sidebarItem.isNew}
									<Sidebar.MenuBadge
										class="rounded-full bg-blue-500/15 px-2 text-[10px] font-semibold text-blue-600 peer-hover/menu-button:text-blue-600 peer-active/menu-button:bg-white/25! peer-active/menu-button:text-white! peer-data-[active=true]/menu-button:bg-white/25 peer-data-[active=true]/menu-button:text-white dark:bg-blue-400/20 dark:text-blue-300 dark:peer-hover/menu-button:text-blue-300 dark:peer-data-[active=true]/menu-button:text-white"
									>
										{m.shell_nav_badge_new()}
									</Sidebar.MenuBadge>
								{/if}
								{#if sidebarItem.children && open}
									<Sidebar.SidebarMenuSub class="mr-0 py-1 pr-0 dark:border-white/15">
										{#each sidebarItem.children as child (child.id)}
											<Sidebar.SidebarMenuSubItem>
												<Sidebar.SidebarMenuSubButton
													href={resolveHref(child.href)}
													title={child.title}
													isActive={activeChild === child.id}
													data-testid="sidebar-sub-{sidebarItem.id}-{child.id}"
													aria-current={activeChild === child.id ? 'page' : undefined}
													class="h-8 data-[active=true]:font-medium"
													onclick={(e) => navigate(e, child.href, sidebarItem.stickyParams)}
												>
													<span>{child.title}</span>
												</Sidebar.SidebarMenuSubButton>
											</Sidebar.SidebarMenuSubItem>
										{/each}
									</Sidebar.SidebarMenuSub>
								{/if}
							</Sidebar.SidebarMenuItem>
						{/each}
					</Sidebar.SidebarMenu>
				</Sidebar.SidebarGroupContent>
			</Sidebar.SidebarGroup>
		{/each}
	</Sidebar.SidebarContent>
	<Sidebar.SidebarFooter
		class="p-2 transition-[padding] group-data-[collapsible=icon]:p-2.5 md:pb-0"
	>
		<Sidebar.SidebarMenu>
			<Sidebar.SidebarMenuItem>
				<DropdownMenu.Root bind:open={accountMenuOpen}>
					<DropdownMenu.Trigger>
						{#snippet child({ props })}
							<Sidebar.SidebarMenuButton
								{...props}
								size="lg"
								isActive={accountLit}
								data-testid="user-menu-trigger"
								aria-label={m.shell_user_menu_aria({ name: userName })}
								class="px-2 group-data-[collapsible=icon]:justify-center"
							>
								<span
									class={cn(
										'relative flex size-8 shrink-0 items-center justify-center rounded-full text-xs font-semibold',
										accountLit
											? 'bg-white/20 text-white'
											: 'bg-primary/12 text-primary group-active/menu-button:bg-white/20 dark:bg-white/10 dark:text-foreground'
									)}
									aria-hidden="true">{userInitials}</span
								>
								<span
									class="grid min-w-0 flex-1 leading-tight group-data-[collapsible=icon]:hidden"
								>
									<span class="truncate text-sm font-semibold" data-testid="user-menu-name"
										>{userName}</span
									>
									{#if authState.user?.email && authState.user.email !== userName}
										<span
											class={cn(
												'truncate text-xs font-normal',
												accountLit ? 'text-white/80' : 'text-muted-foreground'
											)}
											data-testid="user-menu-email">{authState.user.email}</span
										>
									{/if}
								</span>
								<ChevronsUpDown
									class={cn(
										'ml-auto size-4! group-data-[collapsible=icon]:hidden',
										accountLit ? 'text-white/80' : 'text-muted-foreground'
									)}
								/>
							</Sidebar.SidebarMenuButton>
						{/snippet}
					</DropdownMenu.Trigger>
					<DropdownMenu.Content
						side={sidebar.isMobile ? 'top' : 'right'}
						align="end"
						sideOffset={8}
						class="w-64"
						data-testid="user-menu"
					>
						<DropdownMenu.Label class="font-normal">
							<div class="truncate text-sm font-semibold">{userName}</div>
							{#if authState.user?.email && authState.user.email !== userName}
								<div class="truncate text-xs text-muted-foreground">{authState.user.email}</div>
							{/if}
						</DropdownMenu.Label>
						<DropdownMenu.Separator />
						<DropdownMenu.Group>
							{#each accountLinks as link (link.section)}
								{@const current = onAccountPage && accountSection === link.section}
								<DropdownMenu.Item
									class={cn('cursor-pointer', current && 'bg-accent/60 font-medium')}
									data-testid="user-menu-{link.section}"
									onclick={() => openAccount(link.section)}
								>
									<link.Icon class="size-4" />
									{link.title}
								</DropdownMenu.Item>
							{/each}
						</DropdownMenu.Group>
						<DropdownMenu.Separator />
						<DropdownMenu.Item
							class="cursor-pointer"
							closeOnSelect={false}
							data-testid="user-menu-theme"
							onclick={toggleTheme}
						>
							{#if themeState.isDark}
								<Sun class="size-4" />
								{m.shell_switch_to_light_mode()}
							{:else}
								<Moon class="size-4" />
								{m.shell_switch_to_dark_mode()}
							{/if}
						</DropdownMenu.Item>
						<DropdownMenu.Separator />
						<DropdownMenu.Item
							class="cursor-pointer"
							data-testid="user-menu-docs"
							onclick={openDocs}
						>
							<BookOpen class="size-4" />
							{m.shell_nav_documentation()}
							<ExternalLink class="ml-auto size-3.5 text-muted-foreground" />
						</DropdownMenu.Item>
						<DropdownMenu.Separator />
						<DropdownMenu.Item
							class="cursor-pointer"
							data-testid="user-menu-logout"
							onclick={onLogout}
						>
							<LogOut class="size-4" />
							{m.shell_logout()}
						</DropdownMenu.Item>
					</DropdownMenu.Content>
				</DropdownMenu.Root>
			</Sidebar.SidebarMenuItem>
		</Sidebar.SidebarMenu>
		{#if !iconMode}
			<div
				data-testid="sidebar-version"
				class="flex shrink-0 items-center justify-center gap-1 border-t border-border px-2 pt-1.5 font-mono text-[11px] leading-4 wrap-anywhere text-muted-foreground select-text"
			>
				<Tag class="size-2.75 shrink-0" aria-hidden="true" />
				{m.shell_version_number({ version })}
			</div>
		{/if}
	</Sidebar.SidebarFooter>
</Sidebar.Sidebar>

{#if sidebar.isMobile}
	<CodingAgentsDialog />
{/if}

<ProjectPickerDialog bind:open={pickerOpen} {onAddProject} {onEditProject} />
