declare module '$billing/cross-site-notification-baner.svelte' {
	import type { Component } from 'svelte';
	const component: Component<{ organizationId: number }>;
	export default component;
}

// Mounted at the start of the account actions in the signed-in header (the app shell's and the
// setup flow's), for an extension's own header buttons.
declare module '$billing/header-slot.svelte' {
	import type { Component } from 'svelte';
	const component: Component;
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

// The AI SRE page (/ai-sre, in the sidebar for admins), for the organization it is opened in.
declare module '$billing/ai-sre-page.svelte' {
	import type { Component } from 'svelte';
	const component: Component<{ organizationId: number }>;
	export default component;
	// Whether the server runs AI SRE; without it the sidebar hides the item.
	export const available: (() => Promise<boolean>) | undefined;
}
declare module '$billing/issue-actions-slot.svelte' {
	import type { Component } from 'svelte';
	const component: Component<{ organizationId: number; projectId: string; issue: string }>;
	export default component;
}
