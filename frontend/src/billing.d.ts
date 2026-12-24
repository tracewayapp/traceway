declare module '$billing/cross-site-notification-baner.svelte' {
	import type { Component } from 'svelte';
	const component: Component<{ organizationId: number }>;
	export default component;
}

// An extension's help button: 'sidebar' is in the app's sidebar, 'header' in the setup flow's header.
declare module '$billing/header-slot.svelte' {
	import type { Component } from 'svelte';
	const component: Component<{ placement?: 'header' | 'floating' }>;
	export default component;
}

// Mounted inside the two forms that create an account's first organization (register and SSO
// finish-setup), above the submit button, for an extension's own optional fields. Core sends none
// of it: the extension carries what it collects to its own hooks, for example in a cookie.
declare module '$billing/signup-slot.svelte' {
	import type { Component } from 'svelte';
	const component: Component;
	export default component;
}

// Mounted once on every dashboard page, signed in or not (never on a status domain or the embed
// page), for extension code that has to run before sign-in.
declare module '$billing/global-slot.svelte' {
	import type { Component } from 'svelte';
	const component: Component;
	export default component;
}

declare module '$billing/billing-tab.svelte' {
	import type { Component } from 'svelte';
	const component: Component<{ organizationId: number }>;
	export default component;
}

// The page at /ai-sre (Traceway Cloud's AI SRE). It reads the organization it shows from the
// URL itself.
declare module '$billing/ai-sre-page.svelte' {
	import type { Component } from 'svelte';
	const component: Component;
	export default component;
	// Whether the server runs the page; without it the sidebar has no item for it.
	export const available: (() => Promise<boolean>) | undefined;
	// Its sidebar item. The sidebar calls visible() reactively: it says who sees the item.
	export const nav:
		| {
				title: string;
				icon: Component;
				isNew?: boolean;
				visible?: () => boolean;
				// Its sub-pages, by the section names of PAGE_SECTIONS['/ai-sre'].
				sections?: { id: string; title: string }[];
		  }
		| undefined;
}
declare module '$billing/issue-actions-slot.svelte' {
	import type { Component } from 'svelte';
	const component: Component<{ organizationId: number; projectId: string; issue: string }>;
	export default component;
}
