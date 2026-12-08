import { afterEach, describe, expect, it, vi } from 'vitest';
import { EndOfListTrigger, SCROLL_PAUSE_MS, loadAtEnd, type ScrollBox } from './load-at-end';

const VIEW = 600;
const box = (scrollTop: number, scrollHeight = 2200): ScrollBox => ({
	scrollTop,
	clientHeight: VIEW,
	scrollHeight
});

function setup() {
	const onEnd = vi.fn();
	return { onEnd, trigger: new EndOfListTrigger(onEnd) };
}

describe('EndOfListTrigger', () => {
	it('does not load while a scroll stops short of the end', () => {
		const { onEnd, trigger } = setup();
		trigger.input(0);
		let t = 16;
		for (let top = 100; top <= 1590; top += 70, t += 16) trigger.scroll(box(top), t);
		trigger.scroll(box(1597), t);
		trigger.push(box(1597), t + 16);
		expect(onEnd).not.toHaveBeenCalled();
	});

	it('loads once when a scroll reaches the end', () => {
		const { onEnd, trigger } = setup();
		trigger.input(0);
		trigger.scroll(box(1000), 16);
		trigger.scroll(box(1600), 32);
		expect(onEnd).toHaveBeenCalledTimes(1);
	});

	it('counts an end a fraction of a pixel short', () => {
		const { onEnd, trigger } = setup();
		trigger.input(0);
		trigger.scroll(box(1599.4), 16);
		expect(onEnd).toHaveBeenCalledTimes(1);
	});

	it('loads only once for one scroll, even through the rows that arrive', () => {
		const { onEnd, trigger } = setup();
		trigger.input(0);
		trigger.scroll(box(1600), 16);
		// The wheel keeps going at the end, then the next page arrives and the same motion
		// carries on through it to the new end.
		trigger.push(box(1600), 40);
		trigger.push(box(1600), 80);
		let t = 100;
		for (let top = 1650; top <= 3800; top += 50, t += 16) trigger.scroll(box(top, 4400), t);
		trigger.push(box(3800, 4400), t + 16);
		expect(onEnd).toHaveBeenCalledTimes(1);
	});

	it('loads again on the next scroll after a pause', () => {
		const { onEnd, trigger } = setup();
		trigger.input(0);
		trigger.scroll(box(1600), 16);
		const later = 16 + SCROLL_PAUSE_MS;
		trigger.input(later);
		trigger.scroll(box(1000, 4400), later + 16);
		trigger.scroll(box(3800, 4400), later + 32);
		expect(onEnd).toHaveBeenCalledTimes(2);
	});

	it('loads on a push down while the list already sits at the end', () => {
		const { onEnd, trigger } = setup();
		trigger.scroll(box(1600), 0);
		expect(onEnd).not.toHaveBeenCalled();
		trigger.push(box(1600), 1000);
		trigger.push(box(1600), 1040);
		expect(onEnd).toHaveBeenCalledTimes(1);
		trigger.push(box(1600), 1040 + SCROLL_PAUSE_MS);
		expect(onEnd).toHaveBeenCalledTimes(2);
	});

	it('does not load on a push down that is not at the end', () => {
		const { onEnd, trigger } = setup();
		trigger.push(box(800), 0);
		expect(onEnd).not.toHaveBeenCalled();
	});

	it('does not load for a list that does not scroll', () => {
		const { onEnd, trigger } = setup();
		trigger.push(box(0, VIEW), 0);
		expect(onEnd).not.toHaveBeenCalled();
	});

	it('ignores the list moving without the user, such as live tail keeping rows in place', () => {
		const { onEnd, trigger } = setup();
		trigger.input(0);
		trigger.scroll(box(1000), 16);
		trigger.scroll(box(1600, 2200 + 440), 5000);
		trigger.scroll(box(2040, 2200 + 440), 5016);
		expect(onEnd).not.toHaveBeenCalled();
	});

	it('does not load when the list shrinks under a user at the end', () => {
		const { onEnd, trigger } = setup();
		trigger.scroll(box(2000, 2600), 0);
		// Collapsing an expanded row near the end pulls the position up to the new end.
		trigger.press(true, 1000);
		trigger.press(false, 1080);
		trigger.scroll(box(1600), 1100);
		expect(onEnd).not.toHaveBeenCalled();
	});

	it('follows a scrollbar drag however long the user holds it still', () => {
		const { onEnd, trigger } = setup();
		trigger.press(true, 0);
		trigger.scroll(box(900), 16);
		trigger.scroll(box(1600), 5000);
		trigger.press(false, 5100);
		expect(onEnd).toHaveBeenCalledTimes(1);
	});
});

describe('loadAtEnd', () => {
	afterEach(() => {
		document.body.innerHTML = '';
		vi.restoreAllMocks();
	});

	function mount(scrollHeight = 2200) {
		const node = document.createElement('div');
		document.body.appendChild(node);
		let top = 0;
		Object.defineProperty(node, 'clientHeight', { value: VIEW });
		Object.defineProperty(node, 'scrollHeight', { value: scrollHeight });
		Object.defineProperty(node, 'scrollTop', { get: () => top });
		const onEnd = vi.fn();
		const action = loadAtEnd(node, onEnd);
		const scrollTo = (next: number) => {
			top = next;
			node.dispatchEvent(new Event('scroll'));
		};
		return { node, onEnd, action, scrollTo };
	}

	it('loads once for a wheel scroll that reaches the end', () => {
		const { node, onEnd, scrollTo } = mount();
		node.dispatchEvent(new WheelEvent('wheel', { deltaY: 100 }));
		scrollTo(1000);
		scrollTo(1600);
		node.dispatchEvent(new WheelEvent('wheel', { deltaY: 100 }));
		expect(onEnd).toHaveBeenCalledTimes(1);
	});

	it('does not load for a scroll no input started', () => {
		const { onEnd, scrollTo } = mount();
		scrollTo(1600);
		expect(onEnd).not.toHaveBeenCalled();
	});

	it('does not treat keys typed into a field as a push', () => {
		const { node, onEnd, scrollTo } = mount();
		scrollTo(1600);
		const input = document.createElement('input');
		node.appendChild(input);
		input.dispatchEvent(new KeyboardEvent('keydown', { key: 'End', bubbles: true }));
		expect(onEnd).not.toHaveBeenCalled();
		node.dispatchEvent(new KeyboardEvent('keydown', { key: 'End' }));
		expect(onEnd).toHaveBeenCalledTimes(1);
	});

	it('calls the latest callback and stops listening once destroyed', () => {
		const { node, onEnd, action, scrollTo } = mount();
		const next = vi.fn();
		action.update(next);
		node.dispatchEvent(new WheelEvent('wheel', { deltaY: 100 }));
		scrollTo(1600);
		expect(onEnd).not.toHaveBeenCalled();
		expect(next).toHaveBeenCalledTimes(1);
		action.destroy();
		vi.spyOn(performance, 'now').mockReturnValue(performance.now() + 10_000);
		node.dispatchEvent(new WheelEvent('wheel', { deltaY: 100 }));
		expect(next).toHaveBeenCalledTimes(1);
	});
});
