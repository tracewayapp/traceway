import { vi } from 'vitest';

export function createReplayPlayer(events: { type: number }[]) {
	const emitter = new EventTarget();
	const replayer = {
		getCurrentTime: () => 0,
		on: emitter.addEventListener.bind(emitter),
		off: emitter.removeEventListener.bind(emitter)
	};
	if (events.some((event) => event.type === 4)) {
		queueMicrotask(() => emitter.dispatchEvent(new Event('resize')));
	}
	return {
		events,
		goto: vi.fn(),
		getReplayer: () => replayer,
		$set: vi.fn(),
		triggerResize: vi.fn(),
		$destroy: vi.fn()
	};
}
