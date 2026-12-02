import { api } from '$lib/api';
import { authState } from './auth.svelte';
import { dashboardStorage } from '$lib/utils/dashboard-embed';

export type SpanViewerConfig = {
	layout: 'tree' | 'flame';
	selfTime: boolean;
	breakdown: boolean;
	parentBox: boolean;
};

export const SPAN_VIEWER_DEFAULTS: SpanViewerConfig = {
	layout: 'tree',
	selfTime: false,
	breakdown: false,
	parentBox: false
};

// The settings belong to the user and live on the server. This copy only spares a reload the default view while the
// request is on its way.
const CACHE_KEY = 'traceway_span_viewer';

export function normalizeSpanViewerConfig(value: unknown): SpanViewerConfig {
	const stored = (value && typeof value === 'object' ? value : {}) as Record<string, unknown>;
	return {
		layout: stored.layout === 'flame' ? 'flame' : 'tree',
		selfTime: stored.selfTime === true,
		breakdown: stored.breakdown === true,
		parentBox: stored.parentBox === true
	};
}

function readCache(): SpanViewerConfig {
	try {
		return normalizeSpanViewerConfig(JSON.parse(dashboardStorage()?.getItem(CACHE_KEY) ?? 'null'));
	} catch {
		return { ...SPAN_VIEWER_DEFAULTS };
	}
}

function writeCache(config: SpanViewerConfig) {
	try {
		dashboardStorage()?.setItem(CACHE_KEY, JSON.stringify(config));
	} catch {
		// A full or blocked store only costs the default view until the request answers.
	}
}

export const spanViewerConfig = $state<SpanViewerConfig>(readCache());

let loadedFor: string | null = null;
let saves = 0;

// Once per session, from the first viewer on screen. Another account signing in on this browser loads its own.
export async function loadSpanViewerConfig(): Promise<void> {
	const token = authState.token;
	if (!token || loadedFor === token) return;
	loadedFor = token;
	const savesBefore = saves;
	try {
		const response = (await api.get('/me/preferences')) as { spanViewer?: unknown };
		// A change applied while the request was on its way is newer than its answer.
		if (authState.token !== token || saves !== savesBefore) return;
		Object.assign(spanViewerConfig, normalizeSpanViewerConfig(response?.spanViewer));
		writeCache(spanViewerConfig);
	} catch (e) {
		console.error(e);
		if (loadedFor === token) loadedFor = null;
	}
}

// The view changes at once. A rejected promise means the server did not keep the choice.
export async function saveSpanViewerConfig(next: SpanViewerConfig): Promise<void> {
	saves++;
	const config = normalizeSpanViewerConfig(next);
	Object.assign(spanViewerConfig, config);
	writeCache(config);
	await api.put('/me/preferences/span-viewer', config);
}
