import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { scrollFade } from './scroll-fade';

describe('scrollFade', () => {
	let resized: () => void;

	beforeEach(() => {
		vi.stubGlobal(
			'ResizeObserver',
			class {
				constructor(callback: () => void) {
					resized = callback;
				}
				observe() {}
				disconnect() {}
			}
		);
	});
	afterEach(() => vi.unstubAllGlobals());

	function menu(scrollHeight: number, clientHeight: number) {
		const element = document.createElement('div');
		const size = { scrollHeight, clientHeight };
		for (const key of ['scrollHeight', 'clientHeight'] as const)
			Object.defineProperty(element, key, { get: () => size[key] });
		return { element, size };
	}
	const fades = (element: HTMLElement) =>
		['--fade-top', '--fade-bottom'].map((name) => element.style.getPropertyValue(name));

	it('shows no fade when everything fits', () => {
		const { element } = menu(300, 300);
		scrollFade(element);
		expect(fades(element)).toEqual(['0px', '0px']);
	});

	it('fades only the edges that hide something, and grows with how much', () => {
		const { element } = menu(500, 300);
		scrollFade(element);
		expect(fades(element)).toEqual(['0px', '32px']);

		element.scrollTop = 190;
		element.dispatchEvent(new Event('scroll'));
		expect(fades(element)).toEqual(['32px', '10px']);

		element.scrollTop = 200;
		element.dispatchEvent(new Event('scroll'));
		expect(fades(element)).toEqual(['32px', '0px']);
	});

	it('follows a menu that grows, and stops when it is removed', () => {
		const { element, size } = menu(300, 300);
		const stop = scrollFade(element);
		size.scrollHeight = 420;
		resized();
		expect(fades(element)).toEqual(['0px', '32px']);

		stop();
		element.scrollTop = 120;
		element.dispatchEvent(new Event('scroll'));
		expect(fades(element)).toEqual(['0px', '32px']);
	});
});
