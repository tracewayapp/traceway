import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { SidebarFlyouts } from './sidebar-flyouts.svelte';

let flyouts: SidebarFlyouts;
beforeEach(() => {
	vi.useFakeTimers();
	flyouts = new SidebarFlyouts();
	flyouts.hover('alerts');
});
afterEach(() => vi.useRealTimers());

it('opens at once when nothing is open', () => {
	expect(flyouts.openId).toBe('alerts');
});

it('keeps the open flyout while the pointer crosses another icon', () => {
	flyouts.hover('on-call');
	for (let i = 0; i < 10; i++) {
		vi.advanceTimersByTime(100);
		flyouts.move('on-call');
	}
	expect(flyouts.openId).toBe('alerts');
	flyouts.leave('on-call');
	vi.advanceTimersByTime(1000);
	expect(flyouts.openId).toBe('alerts');
});

it('switches to an icon the pointer rests on', () => {
	flyouts.hover('on-call');
	vi.advanceTimersByTime(1000);
	expect(flyouts.openId).toBe('on-call');
});

it('switches at once when the open flyout closes', () => {
	flyouts.hover('on-call');
	flyouts.close('alerts');
	expect(flyouts.openId).toBe('on-call');
	flyouts.close('alerts');
	expect(flyouts.openId).toBe('on-call');
	flyouts.close('on-call');
	expect(flyouts.openId).toBeNull();
});
