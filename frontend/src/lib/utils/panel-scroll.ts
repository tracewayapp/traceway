import { onMount } from 'svelte';
import { afterNavigate, beforeNavigate } from '$app/navigation';

// From the md breakpoint up the app shell scrolls inside the page panel, so the sidebar frame and
// the header stay put. The browser and SvelteKit only handle the window's scroll, so this does
// their job for the panel: a new page opens at the top, a query-only change (filters, time range)
// keeps the position, Back/Forward return to where the page was left, and the scroll keys work
// while nothing else has focus. Below md the panel does not scroll and none of this applies.

// Pages fetch their data after they mount, so a restored position may not exist yet; keep trying
// for this long, and give up as soon as the user scrolls, clicks or types.
const RESTORE_WINDOW_MS = 3000;
// A navigation this soon after a popstate event came from Back/Forward. SvelteKit reports some of
// those as 'goto' (a history entry it did not write), so its navigation type is not enough.
const POPSTATE_WINDOW_MS = 1000;
const LINE_PX = 40;

const scrolls = (el: HTMLElement) => getComputedStyle(el).overflowY !== 'visible';
const key = (url: URL) => url.pathname + url.search;

export function panelScroll(getPanel: () => HTMLElement | null) {
	const positions = new Map<string, number>();
	let lastPopstate = -Infinity;

	onMount(() => {
		const onPopstate = () => (lastPopstate = performance.now());
		const onKeydown = (event: KeyboardEvent) => {
			const el = getPanel();
			if (el && scrolls(el)) scrollByKey(el, event);
		};
		window.addEventListener('popstate', onPopstate);
		window.addEventListener('keydown', onKeydown);
		return () => {
			window.removeEventListener('popstate', onPopstate);
			window.removeEventListener('keydown', onKeydown);
		};
	});

	beforeNavigate(({ from }) => {
		const el = getPanel();
		if (el && from && scrolls(el)) positions.set(key(from.url), el.scrollTop);
	});

	afterNavigate(({ type, from, to }) => {
		const el = getPanel();
		if (!el || !to || !scrolls(el)) return;
		const throughHistory =
			type === 'popstate' || performance.now() - lastPopstate < POPSTATE_WINDOW_MS;
		if (throughHistory) restore(el, positions.get(key(to.url)) ?? 0);
		else if (type !== 'enter' && from?.url.pathname !== to.url.pathname) el.scrollTop = 0;
	});
}

// The keys the browser would use to scroll the window, applied to the panel. Only while focus is
// on the page itself: a focused input, list or menu keeps its keys.
function scrollByKey(el: HTMLElement, event: KeyboardEvent) {
	if (event.defaultPrevented || event.ctrlKey || event.metaKey || event.altKey) return;
	const target = event.target;
	if (target !== document.body && target !== document.documentElement && target !== el) return;
	const page = el.clientHeight * 0.875;
	const delta: Record<string, number> = {
		PageDown: page,
		PageUp: -page,
		ArrowDown: LINE_PX,
		ArrowUp: -LINE_PX,
		' ': event.shiftKey ? -page : page
	};
	if (event.key === 'Home') el.scrollTop = 0;
	else if (event.key === 'End') el.scrollTop = el.scrollHeight;
	else if (event.key in delta) el.scrollBy({ top: delta[event.key] });
	else return;
	event.preventDefault();
}

function restore(el: HTMLElement, top: number) {
	el.scrollTop = top;
	if (el.scrollTop >= top - 1) return;

	const deadline = performance.now() + RESTORE_WINDOW_MS;
	const events = ['wheel', 'touchstart', 'pointerdown', 'keydown'] as const;
	let stopped = false;
	const stop = () => {
		stopped = true;
		for (const type of events) window.removeEventListener(type, stop, true);
	};
	for (const type of events) window.addEventListener(type, stop, { capture: true, passive: true });
	const tick = () => {
		if (stopped) return;
		el.scrollTop = top;
		if (el.scrollTop >= top - 1 || performance.now() > deadline) return stop();
		requestAnimationFrame(tick);
	};
	requestAnimationFrame(tick);
}
