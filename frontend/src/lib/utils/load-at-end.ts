// Loads the next page when the user scrolls a list to its end, once per scroll.
//
// Only a scroll the user makes counts. Live tail prepending rows, the browser keeping the view in
// place while they arrive, or the page jumping back to the top move the list without anyone
// scrolling, and must never load. Scrolling that stops short of the end never loads either: there
// is no prefetch margin.
//
// A scroll lasts as long as input keeps coming: a held mouse wheel, a trackpad or touch fling, a
// dragged scrollbar. It loads at most once, so the rows that arrive cannot be scrolled straight
// through to a second load by the same motion. After a pause, the next scroll that reaches the
// end, or a push down while the list already sits there, loads again.

// A wheel held down sends an event every few dozen milliseconds and a fling one per frame, so a
// pause this long ends the scroll.
export const SCROLL_PAUSE_MS = 300;
// Zoom and fractional device pixel ratios can leave the end a fraction of a pixel short.
const END_TOLERANCE_PX = 2;

export type ScrollBox = { scrollTop: number; clientHeight: number; scrollHeight: number };

function atEnd(box: ScrollBox): boolean {
	return box.scrollHeight - box.clientHeight - box.scrollTop <= END_TOLERANCE_PX;
}

function overflows(box: ScrollBox): boolean {
	return box.scrollHeight - box.clientHeight > END_TOLERANCE_PX;
}

export class EndOfListTrigger {
	private lastInputAt = -Infinity;
	private lastTop = 0;
	private pressed = false;
	private spent = false;

	constructor(
		private readonly onEnd: () => void,
		private readonly pauseMs = SCROLL_PAUSE_MS
	) {}

	// Any wheel, key or touch input on the list starts a scroll or keeps the current one going.
	input(now: number) {
		if (now - this.lastInputAt >= this.pauseMs) this.spent = false;
		this.lastInputAt = now;
	}

	// A pointer held down on the list or its scrollbar: the scroll events of a drag are the user's.
	press(down: boolean, now: number) {
		this.pressed = down;
		if (down) this.input(now);
	}

	scroll(box: ScrollBox, now: number) {
		const movedDown = box.scrollTop > this.lastTop;
		this.lastTop = box.scrollTop;
		if (!this.pressed && now - this.lastInputAt >= this.pauseMs) return;
		this.input(now);
		if (movedDown && atEnd(box)) this.fire();
	}

	// Input that scrolls down. At the end the list cannot move, so no scroll event follows it.
	push(box: ScrollBox, now: number) {
		this.input(now);
		if (overflows(box) && atEnd(box)) this.fire();
	}

	private fire() {
		if (this.spent) return;
		this.spent = true;
		this.onEnd();
	}
}

const DOWN_KEYS = new Set(['ArrowDown', 'PageDown', 'End', ' ']);

// Keys typed into a field or pressed on a button act on it, not on the list.
function keepsKeys(target: EventTarget | null): boolean {
	return (
		target instanceof HTMLElement &&
		!!target.closest('input, textarea, select, button, [contenteditable]')
	);
}

export function loadAtEnd(node: HTMLElement, onEnd: () => void) {
	let callback = onEnd;
	const trigger = new EndOfListTrigger(() => callback());
	const now = () => performance.now();
	let touchY: number | null = null;

	const onScroll = () => trigger.scroll(node, now());
	const onWheel = (event: WheelEvent) => {
		if (event.ctrlKey) return;
		if (event.deltaY > 0) trigger.push(node, now());
		else trigger.input(now());
	};
	const onKeydown = (event: KeyboardEvent) => {
		if (DOWN_KEYS.has(event.key) && !event.shiftKey && !keepsKeys(event.target)) {
			trigger.push(node, now());
		} else {
			trigger.input(now());
		}
	};
	const onTouchStart = (event: TouchEvent) => {
		touchY = event.touches[0]?.clientY ?? null;
		trigger.input(now());
	};
	// A finger moving up scrolls the list down.
	const onTouchMove = (event: TouchEvent) => {
		const y = event.touches[0]?.clientY;
		if (y === undefined) return;
		const down = touchY !== null && y < touchY;
		touchY = y;
		if (down) trigger.push(node, now());
		else trigger.input(now());
	};
	const onPointerDown = () => trigger.press(true, now());
	const onPointerUp = () => trigger.press(false, now());

	node.addEventListener('scroll', onScroll, { passive: true });
	node.addEventListener('wheel', onWheel, { passive: true });
	node.addEventListener('keydown', onKeydown);
	node.addEventListener('touchstart', onTouchStart, { passive: true });
	node.addEventListener('touchmove', onTouchMove, { passive: true });
	node.addEventListener('pointerdown', onPointerDown);
	window.addEventListener('pointerup', onPointerUp);
	window.addEventListener('pointercancel', onPointerUp);

	return {
		update(next: () => void) {
			callback = next;
		},
		destroy() {
			node.removeEventListener('scroll', onScroll);
			node.removeEventListener('wheel', onWheel);
			node.removeEventListener('keydown', onKeydown);
			node.removeEventListener('touchstart', onTouchStart);
			node.removeEventListener('touchmove', onTouchMove);
			node.removeEventListener('pointerdown', onPointerDown);
			window.removeEventListener('pointerup', onPointerUp);
			window.removeEventListener('pointercancel', onPointerUp);
		}
	};
}
