const FADE_PX = 32;

/**
 * Keeps `--fade-top` and `--fade-bottom` on a scroll container at the height of the fade each edge
 * needs: 0 when nothing is hidden there, growing with what is scrolled out of sight.
 */
export function scrollFade(container: HTMLElement): () => void {
	const size = (hidden: number) => `${Math.min(FADE_PX, Math.max(0, Math.round(hidden)))}px`;
	const update = () => {
		const { scrollTop, scrollHeight, clientHeight } = container;
		container.style.setProperty('--fade-top', size(scrollTop));
		container.style.setProperty('--fade-bottom', size(scrollHeight - clientHeight - scrollTop));
	};

	// The container keeps its size when a sub-list opens, so its children are watched too.
	const resize = new ResizeObserver(update);
	const watch = () => {
		resize.disconnect();
		for (const element of [container, ...container.children]) resize.observe(element);
	};
	const children = new MutationObserver(watch);
	children.observe(container, { childList: true });
	container.addEventListener('scroll', update, { passive: true });
	watch();
	update();

	return () => {
		resize.disconnect();
		children.disconnect();
		container.removeEventListener('scroll', update);
	};
}
