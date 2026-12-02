import { beforeEach, expect, it, vi } from 'vitest';

const api = vi.hoisted(() => ({ get: vi.fn(), put: vi.fn() }));
vi.mock('$lib/api', () => ({ api }));

const CACHE_KEY = 'traceway_span_viewer';
const flame = { layout: 'flame', selfTime: false, breakdown: true, parentBox: false };

async function freshModule(token: string | null = 'token') {
	vi.resetModules();
	const { authState } = await import('./auth.svelte');
	authState.token = token;
	return { authState, ...(await import('./span-viewer.svelte')) };
}

beforeEach(() => {
	localStorage.clear();
	api.get.mockReset();
	api.put.mockReset().mockResolvedValue({});
});

it('keeps only what the viewer understands from a stored value', async () => {
	const { normalizeSpanViewerConfig, SPAN_VIEWER_DEFAULTS } = await freshModule();
	expect(normalizeSpanViewerConfig(null)).toEqual(SPAN_VIEWER_DEFAULTS);
	expect(normalizeSpanViewerConfig('flame')).toEqual(SPAN_VIEWER_DEFAULTS);
	expect(
		normalizeSpanViewerConfig({ layout: 'lanes', selfTime: 'yes', breakdown: true, extra: 1 })
	).toEqual({ layout: 'tree', selfTime: false, breakdown: true, parentBox: false });
});

it('starts from the copy kept in this browser, then takes what the server holds', async () => {
	localStorage.setItem(CACHE_KEY, JSON.stringify({ layout: 'tree', selfTime: true }));
	const { spanViewerConfig, loadSpanViewerConfig } = await freshModule();
	expect(spanViewerConfig).toEqual({
		layout: 'tree',
		selfTime: true,
		breakdown: false,
		parentBox: false
	});
	api.get.mockResolvedValue({ spanViewer: flame });
	await loadSpanViewerConfig();
	expect(api.get).toHaveBeenCalledWith('/me/preferences');
	expect(spanViewerConfig).toEqual(flame);
	expect(JSON.parse(localStorage.getItem(CACHE_KEY)!)).toEqual(flame);
});

it('asks the server once per session, and again after a failure or for another account', async () => {
	const error = vi.spyOn(console, 'error').mockImplementation(() => {});
	const { authState, spanViewerConfig, loadSpanViewerConfig } = await freshModule();
	api.get.mockRejectedValueOnce(new Error('offline'));
	await loadSpanViewerConfig();
	expect(spanViewerConfig.layout).toBe('tree');
	api.get.mockResolvedValue({ spanViewer: flame });
	await loadSpanViewerConfig();
	await loadSpanViewerConfig();
	expect(api.get).toHaveBeenCalledTimes(2);
	expect(spanViewerConfig.layout).toBe('flame');

	authState.token = 'someone else';
	api.get.mockResolvedValue({ spanViewer: { layout: 'tree', parentBox: true } });
	await loadSpanViewerConfig();
	expect(api.get).toHaveBeenCalledTimes(3);
	expect(spanViewerConfig).toEqual({
		layout: 'tree',
		selfTime: false,
		breakdown: false,
		parentBox: true
	});
	error.mockRestore();
});

it('does not ask without a session', async () => {
	const { loadSpanViewerConfig } = await freshModule(null);
	await loadSpanViewerConfig();
	expect(api.get).not.toHaveBeenCalled();
});

it('changes the view at once, keeps a copy here and saves it to the server', async () => {
	const { spanViewerConfig, saveSpanViewerConfig } = await freshModule();
	let saved!: () => void;
	api.put.mockReturnValue(new Promise<void>((resolve) => (saved = resolve)));
	const saving = saveSpanViewerConfig(flame as never);
	expect(spanViewerConfig).toEqual(flame);
	expect(JSON.parse(localStorage.getItem(CACHE_KEY)!)).toEqual(flame);
	expect(api.put).toHaveBeenCalledWith('/me/preferences/span-viewer', flame);
	saved();
	await saving;
});

it('keeps the view and tells the caller when the server refuses the save', async () => {
	const { spanViewerConfig, saveSpanViewerConfig } = await freshModule();
	api.put.mockRejectedValue(new Error('500'));
	await expect(saveSpanViewerConfig(flame as never)).rejects.toThrow('500');
	expect(spanViewerConfig).toEqual(flame);
});

it('does not let a slow first load undo a change applied in the meantime', async () => {
	const { spanViewerConfig, loadSpanViewerConfig, saveSpanViewerConfig } = await freshModule();
	let answer!: (value: unknown) => void;
	api.get.mockReturnValue(new Promise((resolve) => (answer = resolve)));
	const loading = loadSpanViewerConfig();
	await saveSpanViewerConfig(flame as never);
	answer({ spanViewer: { layout: 'tree' } });
	await loading;
	expect(spanViewerConfig).toEqual(flame);
});
