<script lang="ts">
	import type { Component } from 'svelte';
	import * as Sidebar from '$lib/components/ui/sidebar';
	import { useSidebar } from '$lib/components/ui/sidebar';
	import { oncallState } from '$lib/state/oncall.svelte';
	import { monitorsState } from '$lib/state/monitors.svelte';
	import { slosState } from '$lib/state/slos.svelte';
	import { organizationContext } from '$lib/state/organization-context.svelte';
	import {
		Activity,
		Bell,
		Workflow,
		Bug,
		Link2,
		ChartGantt,
		ChartNoAxesCombined,
		FileText,
		Film,
		Route,
		Flame,
		FolderKanban,
		Gauge,
		Goal,
		ListEnd,
		PhoneCall,
		Server,
		Settings,
		BookOpen,
		KeyRound,
		Upload
	} from '@lucide/svelte';
	import { themeState } from '$lib/state/theme.svelte';
	import {
		projectsState,
		isFrontendFramework,
		isCloudflareFramework,
		isProjectViewAvailable
	} from '$lib/state/projects.svelte';
	import { LayoutDashboard } from '@lucide/svelte';
	import { page } from '$app/state';
	import { addStickyParamsToHref, createRowClickHandler } from '$lib/utils/navigation';
	import { resolveHref } from '$lib/utils/links';
	import HolidayArt from '$lib/components/holiday-art.svelte';
	import { cn } from '$lib/utils';
	import * as m from '$lib/paraglide/messages';

	interface SidebarItem {
		id: string;
		Icon: typeof LayoutDashboard | Component;
		href: string;
		title: string;
		stickyParams: string[];
		adminOnly?: boolean;
		external?: boolean;
		exact?: boolean;
		// A blue "New" chip on the right, for a recently added page.
		isNew?: boolean;
	}

	const hiddenForBrowser = new Set([
		'dashboard',
		'endpoints',
		'tasks',
		'profiles',
		'ai-traces',
		'monitors'
	]);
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
					stickyParams: [],
					isNew: extensionNav.isNew
				}
			: null
	);

	const allSidebarItems = $derived<SidebarItem[]>([
		{
			id: 'dashboard',
			Icon: LayoutDashboard,
			href: '/',
			title: m.shell_nav_dashboard(),
			stickyParams: []
		},
		{
			id: 'issues',
			Icon: Bug,
			href: '/issues',
			title: m.shell_nav_issues(),
			stickyParams: ['preset', 'from', 'to']
		},
		{
			id: 'logs',
			Icon: FileText,
			href: '/logs',
			title: m.shell_nav_logs(),
			stickyParams: ['preset', 'from', 'to']
		},
		{
			id: 'endpoints',
			Icon: Gauge,
			href: '/endpoints',
			title: m.shell_nav_endpoints(),
			stickyParams: ['preset', 'from', 'to']
		},
		{
			id: 'tasks',
			Icon: ListEnd,
			href: '/tasks',
			title: m.shell_nav_tasks(),
			stickyParams: ['preset', 'from', 'to']
		},
		{
			id: 'spans',
			Icon: ChartGantt,
			href: '/spans',
			title: m.shell_nav_spans(),
			stickyParams: ['preset', 'from', 'to']
		},
		{
			id: 'profiles',
			Icon: Flame,
			href: '/profiles',
			title: m.shell_nav_profiles(),
			stickyParams: ['preset', 'from', 'to']
		},
		{
			id: 'sessions',
			Icon: Film,
			href: '/sessions',
			title: m.shell_nav_sessions(),
			stickyParams: ['preset', 'from', 'to']
		},
		{
			id: 'visitor-paths',
			Icon: Route,
			href: '/visitor-paths',
			title: m.shell_nav_visitor_paths(),
			stickyParams: ['preset', 'from', 'to']
		},
		{
			id: 'ai-traces',
			Icon: Workflow,
			href: '/ai-traces',
			title: m.shell_nav_ai_traces(),
			stickyParams: ['preset', 'from', 'to']
		},
		{
			id: 'dashboards',
			Icon: ChartNoAxesCombined,
			href: '/dashboards',
			title: m.shell_nav_dashboards(),
			stickyParams: ['preset', 'from', 'to']
		},
		{
			id: 'monitors',
			Icon: Activity,
			href: '/monitors',
			title: m.shell_nav_monitors(),
			stickyParams: ['preset', 'from', 'to']
		},
		{ id: 'slos', Icon: Goal, href: '/slos', title: m.shell_nav_slos(), stickyParams: [] },
		{
			id: 'alerts',
			Icon: Bell,
			href: '/notifications',
			title: m.shell_nav_alerts(),
			stickyParams: ['preset', 'from', 'to']
		},
		{
			id: 'on-call',
			Icon: PhoneCall,
			href: '/on-call',
			title: m.shell_nav_on_call(),
			stickyParams: []
		},
		{
			id: 'data-collection',
			Icon: Upload,
			href: '/data-collection',
			title: m.shell_nav_data_collection(),
			stickyParams: []
		},
		{
			id: 'connection',
			Icon: Link2,
			href: '/connection',
			title: m.shell_nav_connection(),
			stickyParams: []
		}
	]);

	const projectItems = $derived.by(() => {
		const framework = projectsState.currentProject?.framework;
		const items = allSidebarItems.filter((item) =>
			framework
				? isProjectViewAvailable(framework, item.href)
				: !['/data-collection', '/visitor-paths'].includes(item.href)
		);
		if (framework && isFrontendFramework(framework)) {
			return items.filter((item) => !hiddenForBrowser.has(item.id));
		}
		if (framework && isCloudflareFramework(framework)) {
			return items.filter(
				(item) => !hiddenForCloudflare.has(item.id) && !frontendOnly.has(item.id)
			);
		}
		return items.filter((item) => !frontendOnly.has(item.id));
	});
	const sidebarItems = $derived(extensionItem ? [...projectItems, extensionItem] : projectItems);

	const allOrganizationItems = $derived<SidebarItem[]>([
		{
			id: 'servers',
			Icon: Server,
			href: '/organization',
			title: m.shell_nav_servers(),
			stickyParams: ['organizationId'],
			exact: true
		},
		{
			id: 'issues',
			Icon: Bug,
			href: '/organization/issues',
			title: m.shell_nav_issues(),
			stickyParams: ['organizationId']
		},
		{
			id: 'monitors',
			Icon: Activity,
			href: '/organization/monitors',
			title: m.shell_nav_monitors(),
			stickyParams: ['organizationId']
		},
		{
			id: 'on-call',
			Icon: PhoneCall,
			href: '/organization/on-call',
			title: m.shell_nav_on_call(),
			stickyParams: ['organizationId']
		},
		{
			id: 'projects',
			Icon: FolderKanban,
			href: '/organization/projects',
			title: m.shell_nav_projects(),
			stickyParams: ['organizationId']
		}
	]);
	const backendOnlyOrganizationItems = new Set(['servers', 'monitors']);

	const organizationItems = $derived([
		...allOrganizationItems.filter(
			(item) => organizationContext.hasBackendProjects || !backendOnlyOrganizationItems.has(item.id)
		),
		...(extensionItem ? [{ ...extensionItem, stickyParams: ['organizationId'] }] : [])
	]);

	const items = $derived(organizationContext.active ? organizationItems : sidebarItems);

	const allSidebarItemsBottom = $derived<SidebarItem[]>([
		{
			id: 'account',
			Icon: KeyRound,
			href: '/account',
			title: m.shell_nav_account(),
			stickyParams: []
		},
		{
			id: 'docs',
			Icon: BookOpen,
			href: 'https://docs.tracewayapp.com',
			title: m.shell_nav_docs(),
			stickyParams: [],
			external: true
		},
		{
			id: 'settings',
			Icon: Settings,
			href: '/settings',
			title: m.shell_nav_settings(),
			stickyParams: [],
			adminOnly: true
		}
	]);

	const sidebarItemsBottom = $derived(
		allSidebarItemsBottom.filter((item) => !item.adminOnly || projectsState.canManageCurrentProject)
	);

	const organizationProjectParam = $derived.by(() => {
		const project = organizationContext.projects[0];
		return project ? `?projectId=${project.id}` : '';
	});

	const itemsBottom = $derived.by((): SidebarItem[] => {
		if (!organizationContext.active) return sidebarItemsBottom;
		return allSidebarItemsBottom
			.filter((item) => !item.adminOnly || organizationContext.canManage)
			.map((item) =>
				item.external ? item : { ...item, href: item.href + organizationProjectParam }
			);
	});

	const sidebar = useSidebar();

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
		if (page.url.pathname === item.href) return true;
		if (item.exact) return false;
		return page.url.pathname.startsWith(item.href + '/');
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
		const hasMonitors = sidebarItems.some((item) => item.id === 'monitors');
		const hasSlos = sidebarItems.some((item) => item.id === 'slos');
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
		class="flex items-start overflow-hidden p-4 transition-[padding] duration-200 ease-linear group-data-[collapsible=icon]:items-center group-data-[collapsible=icon]:justify-center group-data-[collapsible=icon]:p-2.5"
	>
		<a
			{...{ href: resolveHref(homeHref) }}
			onclick={goHome}
			aria-label={homeItem ? m.shell_nav_go_to({ title: homeItem.title }) : m.shell_nav_home()}
			data-testid="sidebar-home"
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
				class="mt-1 hidden size-9 shrink-0 object-contain group-data-[collapsible=icon]:block dark:invert"
			/>
		</a>
	</Sidebar.SidebarHeader>
	<Sidebar.SidebarContent>
		<Sidebar.SidebarGroup
			class="p-4 pt-0 pb-0 transition-[padding] duration-200 ease-linear group-data-[collapsible=icon]:px-2.5 group-data-[collapsible=icon]:pt-2"
		>
			{#if organizationContext.active}
				<Sidebar.SidebarGroupLabel
					class="mb-1 text-[11px] font-semibold tracking-[0.14em] text-muted-foreground uppercase"
				>
					{m.shell_organization()}
				</Sidebar.SidebarGroupLabel>
			{/if}
			<Sidebar.SidebarGroupContent>
				<Sidebar.SidebarMenu>
					{#each items as sidebarItem (sidebarItem.href)}
						{@const active = isActive(sidebarItem)}
						{@const badge = badgeCount(sidebarItem)}
						<Sidebar.SidebarMenuItem>
							<Sidebar.SidebarMenuButton
								isActive={active}
								tooltipContent={sidebarItem.title}
								tooltipContentProps={navFlyoutProps(active)}
								onclick={(e) => {
									sidebar.setOpenMobile(false);
									createRowClickHandler(sidebarItem.href, ...sidebarItem.stickyParams)(e);
								}}
							>
								<sidebarItem.Icon />
								<span>{sidebarItem.title}</span>
							</Sidebar.SidebarMenuButton>
							{#if badge > 0}
								<Sidebar.MenuBadge
									class="rounded-full bg-destructive text-[10px] text-white peer-hover/menu-button:text-white peer-data-[active=true]/menu-button:text-white"
								>
									{badge}
								</Sidebar.MenuBadge>
							{:else if sidebarItem.isNew}
								<Sidebar.MenuBadge
									class="rounded-full bg-blue-500/15 px-2 text-[10px] font-semibold text-blue-600 peer-hover/menu-button:text-blue-600 peer-data-[active=true]/menu-button:bg-white/25 peer-data-[active=true]/menu-button:text-white dark:bg-blue-400/20 dark:text-blue-300 dark:peer-hover/menu-button:text-blue-300 dark:peer-data-[active=true]/menu-button:text-white"
								>
									{m.shell_nav_badge_new()}
								</Sidebar.MenuBadge>
							{/if}
						</Sidebar.SidebarMenuItem>
					{/each}
				</Sidebar.SidebarMenu>
			</Sidebar.SidebarGroupContent>
		</Sidebar.SidebarGroup>

		{#if itemsBottom.length}
			<div class="flex-1"></div>

			<Sidebar.SidebarGroup
				class="p-4 pt-0 transition-[padding] duration-200 ease-linear group-data-[collapsible=icon]:px-2.5 group-data-[collapsible=icon]:pb-2.5"
			>
				<Sidebar.SidebarGroupContent>
					<Sidebar.SidebarMenu>
						{#each itemsBottom as sidebarItem (sidebarItem.id)}
							<Sidebar.SidebarMenuItem>
								{#if sidebarItem.external}
									<Sidebar.SidebarMenuButton
										tooltipContent={sidebarItem.title}
										tooltipContentProps={navFlyoutProps(false)}
										onclick={() => {
											sidebar.setOpenMobile(false);
											window.open(sidebarItem.href, '_blank', 'noopener,noreferrer');
										}}
									>
										<sidebarItem.Icon />
										<span>{sidebarItem.title}</span>
									</Sidebar.SidebarMenuButton>
								{:else}
									{@const active = isActive(sidebarItem)}
									<Sidebar.SidebarMenuButton
										isActive={active}
										tooltipContent={sidebarItem.title}
										tooltipContentProps={navFlyoutProps(active)}
										onclick={(e) => {
											sidebar.setOpenMobile(false);
											createRowClickHandler(sidebarItem.href, ...sidebarItem.stickyParams)(e);
										}}
									>
										<sidebarItem.Icon />
										<span>{sidebarItem.title}</span>
									</Sidebar.SidebarMenuButton>
								{/if}
							</Sidebar.SidebarMenuItem>
						{/each}
					</Sidebar.SidebarMenu>
				</Sidebar.SidebarGroupContent>
			</Sidebar.SidebarGroup>
		{/if}
	</Sidebar.SidebarContent>
	<Sidebar.SidebarFooter class="flex flex-row justify-center border-t border-border py-1 italic">
		<div class="hidden group-data-[collapsible=icon]:block">
			<span class="text-xs text-muted-foreground">&nbsp;</span>
		</div>

		<div class="flex items-center gap-1.5 group-data-[collapsible=icon]:hidden">
			<HolidayArt name="paper-star" class="size-4" />
			<span class="text-xs text-muted-foreground">Traceway - v{__APP_VERSION__}</span>
		</div>
	</Sidebar.SidebarFooter>
</Sidebar.Sidebar>
