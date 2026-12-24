import { describe, expect, it } from 'vitest';
import { comparison, type FilterField } from '$lib/components/traceway/filter-bar/fields';
import { SPAN_KIND_OPTIONS, SPAN_STATUS_OPTIONS } from './span-fields';
import {
	chipFilterPages,
	describeSavedFilter,
	hasTimeRange,
	savedFilterMatcher,
	type SavedFilterPage,
	normalizeQuery,
	paramsToApply,
	type SavedFilter
} from './saved-filters';

const saved = (query: string, page: SavedFilterPage = 'logs'): SavedFilter => ({
	id: 1,
	projectId: 'p',
	ownerId: null,
	page,
	name: 'n',
	query,
	createdBy: null,
	createdByName: null,
	createdAt: '',
	updatedAt: ''
});

describe('normalizeQuery', () => {
	it('keeps the page params in a fixed order, whatever encoded them', () => {
		const browser =
			'projectId=p1&preset=24h&attr=log.NodeId%3D7&attr=log.Label!%3Da&minSeverity=17';
		const server = 'attr=log.NodeId%3D7&attr=log.Label%21%3Da&minSeverity=17&preset=24h';
		expect(normalizeQuery(browser, 'logs')).toBe(normalizeQuery(server, 'logs'));
		expect(normalizeQuery(browser, 'logs')).not.toContain('projectId');
	});

	it('can leave the time range out', () => {
		expect(normalizeQuery('preset=24h&search=timeout', 'logs', false)).toBe('search=timeout');
	});

	it('keeps each page to its own params', () => {
		const query = 'preset=60m&name=checkout&search=timeout&minMs=40&kind=3';
		expect(normalizeQuery(query, 'spans')).toBe('kind=3&minMs=40&name=checkout&preset=60m');
		expect(normalizeQuery(query, 'logs')).toBe('preset=60m&search=timeout');
	});
});

it.each(['service', 'trace'])(
	'restores legacy log searchType=%s alongside the service filter',
	(searchType) => {
		const query = normalizeQuery(`search=abc&searchType=${searchType}&service=api`, 'logs');
		const params = paramsToApply(saved(query), { preset: '24h', from: '', to: '' });
		expect(Object.fromEntries(params)).toMatchObject({ search: 'abc', searchType, service: 'api' });
	}
);

const matchesSavedFilter = (current: string, filter: SavedFilter) =>
	savedFilterMatcher(filter.page, [filter])(current) === filter;

describe('savedFilterMatcher', () => {
	it('prefers the chosen entry when personal and shared queries are the same', () => {
		const shared = saved('service=shop');
		const personal = { ...shared, ownerId: 1, id: 2 };
		const match = savedFilterMatcher('logs', [shared, personal]);
		expect(match('service=shop', 2)).toBe(personal);
		expect(match('service=shop', 1)).toBe(shared);
		expect(match('service=other', 1)).toBeNull();
	});
	it('matches a filter saved without a time range in any range', () => {
		const filter = saved('attr=log.NodeId%3D7');
		expect(matchesSavedFilter('preset=24h&attr=log.NodeId%3D7', filter)).toBe(true);
		expect(matchesSavedFilter('preset=7d&attr=log.NodeId%3D7', filter)).toBe(true);
		expect(matchesSavedFilter('preset=7d&attr=log.NodeId%3D8', filter)).toBe(false);
	});

	it('matches a filter saved with a range only in that range', () => {
		const filter = saved('preset=24h&attr=log.NodeId%3D7');
		expect(hasTimeRange(filter.query)).toBe(true);
		expect(matchesSavedFilter('preset=24h&attr=log.NodeId%3D7', filter)).toBe(true);
		expect(matchesSavedFilter('preset=7d&attr=log.NodeId%3D7', filter)).toBe(false);
	});

	it('tells filters with extra pills apart', () => {
		const filter = saved('attr=log.NodeId%3D7');
		expect(matchesSavedFilter('attr=log.NodeId%3D7&attr=log.Label%3Da', filter)).toBe(false);
	});

	it('compares a spans filter by the spans params', () => {
		const filter = saved('service=checkout-api&minMs=40', 'spans');
		expect(matchesSavedFilter('preset=60m&minMs=40&service=checkout-api', filter)).toBe(true);
		expect(matchesSavedFilter('preset=60m&minMs=40&service=inventory', filter)).toBe(false);
	});
});

describe('describeSavedFilter', () => {
	const logs: FilterField[] = [
		{
			kind: 'select',
			key: 'searchType',
			label: 'Search in',
			emptyValue: 'body',
			hideFromSuggestions: true,
			options: [
				{ value: 'service', label: 'Service' },
				{ value: 'trace', label: 'Trace ID' }
			]
		},
		{
			kind: 'select',
			key: 'minSeverity',
			label: 'Level',
			operatorWord: 'is at least',
			emptyValue: '0',
			options: [{ value: '17', label: 'ERROR' }]
		},
		{
			kind: 'text',
			key: 'serviceName',
			label: 'Service',
			comparison: comparison('serviceOp', true)
		}
	];
	const spans: FilterField[] = [
		{ kind: 'text', key: 'service', label: 'Service', comparison: comparison('serviceOp', true) },
		{ kind: 'select', key: 'kind', label: 'Kind', options: SPAN_KIND_OPTIONS },
		{ kind: 'select', key: 'status', label: 'Status', options: SPAN_STATUS_OPTIONS },
		{
			kind: 'range',
			key: 'duration',
			minKey: 'minMs',
			maxKey: 'maxMs',
			unit: 'ms',
			label: 'Duration'
		}
	];
	it.each(['logs', 'spans'] as const)(
		'keeps %s service exclusions distinct from equality',
		(page) => {
			const query = 'service=payments&serviceOp=!%3D';
			expect(
				describeSavedFilter(normalizeQuery(query, page), page, page === 'logs' ? logs : spans)
			).toEqual(['Service is not payments']);
			expect(matchesSavedFilter('service=payments', saved(query, page))).toBe(false);
		}
	);
	it('distinguishes message, service and trace searches while keeping independent constraints', () => {
		expect(describeSavedFilter('search=pay', 'logs', logs)).toEqual(['Text contains pay']);
		expect(describeSavedFilter('search=pay&searchType=service&service=api', 'logs', logs)).toEqual([
			'Search in Service: pay',
			'Service is api'
		]);
		expect(describeSavedFilter('search=abc&searchType=trace', 'logs', logs)).toEqual([
			'Search in Trace ID: abc'
		]);
		expect(describeSavedFilter('searchType=service', 'logs', logs)).toEqual([
			'Search in is Service'
		]);
	});
	it('keeps the saved order and the full attribute scope, chart and time range', () => {
		const query =
			'search=timeout&minSeverity=17&attr=log.NodeId%3D7&attr=resource.Retry%3F%3D&chart=log.TimerSend&chartView=distribution&preset=24h&filterOrder=text,attr0,minSeverity,attr1';
		const canonical = normalizeQuery(query, 'logs');
		expect(describeSavedFilter(canonical, 'logs', logs)).toEqual([
			'Text contains timeout',
			'log.NodeId is 7',
			'Level is at least ERROR',
			'resource.Retry exists',
			'Distribution: log.TimerSend',
			'last 24 hours'
		]);
		expect(matchesSavedFilter(query, saved(canonical))).toBe(true);
		expect(matchesSavedFilter(query.split('&filterOrder')[0], saved(canonical))).toBe(false);
	});
	it('tells apart and describes several filters on one field', () => {
		const query = 'service=api&serviceOp=!%3D&field=serviceName!%3Dweb';
		const kept = normalizeQuery(query, 'logs');
		expect(describeSavedFilter(kept, 'logs', logs)).toEqual([
			'Service is not api',
			'Service is not web'
		]);
		expect(matchesSavedFilter('service=api&serviceOp=!%3D', saved(kept))).toBe(false);
	});
	it('uses span chip labels, range units and operators for old and new queries', () => {
		const query =
			'name=SELECT&service=checkout-api&kind=3&status=2&minMs=40&attr=db.system%3Dpostgresql&attr=cache.hit!%3F%3D&chart=attr.db.rows&chartView=distribution&preset=60m';
		expect(describeSavedFilter(query, 'spans', spans, 'Name')).toEqual([
			'Service is checkout-api',
			'Kind is Client',
			'Status is Error',
			'Duration is at least 40 ms',
			'db.system is postgresql',
			"cache.hit doesn't exist",
			'Name contains SELECT',
			'Distribution: db.rows',
			'last 60 minutes'
		]);
		expect(describeSavedFilter('status=0&kind=3&filterOrder=status,kind', 'spans', spans)).toEqual([
			'Status is Unset',
			'Kind is Client'
		]);
		expect(describeSavedFilter('chartView=distribution', 'spans', spans)).toEqual([
			'Distribution: Duration'
		]);
	});
});

it.each(chipFilterPages)(
	'keeps only ordered chips on %s and recognizes server JSON escapes',
	(page) => {
		const params = new URLSearchParams({
			projectId: 'p1',
			preset: '24h',
			from: 'x',
			dashboardId: 'd',
			page: '2'
		});
		params.append('chip', JSON.stringify({ kind: 'attr', key: 'x', value: 'A&B', op: '!=' }));
		params.append('chip', JSON.stringify({ kind: 'text', key: 'text', value: 'other' }));
		const query = normalizeQuery(params, page);
		const expected = new URLSearchParams(query);
		expect([...expected.keys()]).toEqual(['chip', 'chip']);
		expect(expected.getAll('chip')).toEqual(params.getAll('chip'));
		expect(matchesSavedFilter(query, saved(query.replace('%26', '%5Cu0026'), page))).toBe(true);
		expect(
			matchesSavedFilter(
				query,
				saved(new URLSearchParams([...expected.entries()].reverse()).toString(), page)
			)
		).toBe(false);
	}
);
