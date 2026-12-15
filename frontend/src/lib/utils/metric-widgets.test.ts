import { describe, expect, it } from 'vitest';
import {
	querySeriesLabel,
	breakdownRows,
	isDistributionAggregation,
	needsWholeRange,
	isAdditiveAggregation,
	ratingShares,
	dropsWrittenQuery
} from './metric-widgets';
import type { DashboardWidgetSource } from '$lib/types/dashboard';

const points = (...values: number[]) =>
	values.map((value, i) => ({ timestamp: `2026-11-15T10:0${i}:00Z`, value }));

describe('needsWholeRange', () => {
	it('asks for one value over the range where a time series cannot be reduced on the client', () => {
		expect(needsWholeRange('rating_bar', [])).toBe(true);
		expect(needsWholeRange('breakdown_table', undefined)).toBe(true);
		expect(
			needsWholeRange('single_value', [{ type: 'metric', name: 'lcp', aggregation: 'p75' }])
		).toBe(true);
		expect(
			needsWholeRange('gauge', [{ type: 'metric', name: 'lcp', aggregation: 'good_ratio' }])
		).toBe(true);
		expect(
			needsWholeRange('single_value', [{ type: 'metric', name: 'cpu', aggregation: 'avg' }])
		).toBe(false);
		expect(
			needsWholeRange('line_chart', [{ type: 'metric', name: 'lcp', aggregation: 'p75' }])
		).toBe(false);
	});

	it('keeps interval samples for TraceQL single values and gauges', () => {
		const source: DashboardWidgetSource = {
			type: 'traceql',
			name: '',
			aggregation: '',
			query: '{} | count_over_time()'
		};
		expect(needsWholeRange('single_value', [source])).toBe(false);
		expect(needsWholeRange('gauge', [source])).toBe(false);
	});

	it('knows which aggregations need a distribution', () => {
		expect(['p50', 'p99', 'good_ratio'].every(isDistributionAggregation)).toBe(true);
		expect(['avg', 'count', 'rate', '', undefined].some(isDistributionAggregation)).toBe(false);
	});
});

describe('ratingShares', () => {
	it('turns counts by rating into shares, in a fixed order', () => {
		const shares = ratingShares({
			poor: points(10, 15),
			good: points(50, 10),
			'needs-improvement': points(15),
			other: points(900)
		});
		expect(shares.map((s) => s.key)).toEqual(['good', 'needs-improvement', 'poor']);
		expect(shares.map((s) => s.count)).toEqual([60, 15, 25]);
		expect(shares.map((s) => s.share)).toEqual([0.6, 0.15, 0.25]);
	});

	it('has no shares without data', () => {
		expect(ratingShares({}).every((s) => s.share === 0 && s.count === 0)).toBe(true);
	});
});

describe('breakdownRows', () => {
	it('ranks groups by how many observations they have and keeps the top ones', () => {
		const rows = breakdownRows(
			{ '/a': points(1200), '/b': points(4000), '/c': points(900), '/d': points(100) },
			{ '/a': points(60), '/b': points(30), '/c': points(10) },
			3
		);
		expect(rows.map((r) => r.key)).toEqual(['/a', '/b', '/c']);
		expect(rows[1]).toEqual({ key: '/b', value: 4000, count: 30, share: 0.3 });
	});
});

describe('breakdownRows of a counter', () => {
	it('adds up the points of a group and ranks by the total', () => {
		const at = (value: number) => ({ timestamp: '2026-11-16T00:00:00Z', value });
		const rows = breakdownRows(
			{ 'img.hero': [at(3), at(4)], 'button#pay': [at(20)], footer: [at(1)] },
			{},
			2,
			true
		);
		expect(rows.map((row) => row.key)).toEqual(['button#pay', 'img.hero']);
		expect(rows[1]).toMatchObject({ value: 7, count: 7 });
		expect(rows[0].share).toBeCloseTo(20 / 28);
	});

	it('keeps interval samples for TraceQL single values and gauges', () => {
		const source: DashboardWidgetSource = {
			type: 'traceql',
			name: '',
			aggregation: '',
			query: '{} | count_over_time()'
		};
		expect(needsWholeRange('single_value', [source])).toBe(false);
		expect(needsWholeRange('gauge', [source])).toBe(false);
	});

	it('knows which aggregations add up', () => {
		expect(isAdditiveAggregation('sum')).toBe(true);
		expect(isAdditiveAggregation('count')).toBe(true);
		expect(isAdditiveAggregation('p75')).toBe(false);
		expect(isAdditiveAggregation(undefined)).toBe(false);
	});
});

describe('querySeriesLabel', () => {
	it('names a series by its labels', () => {
		expect(querySeriesLabel('{host_name="a", state="idle"}')).toBe('host_name="a", state="idle"');
		expect(querySeriesLabel('__all__')).toBe('');
	});

	it('puts the metric name in front of the other labels, as Grafana does', () => {
		expect(querySeriesLabel('{__name__="node_load1", instance="web-1"}')).toBe(
			'node_load1{instance="web-1"}'
		);
		expect(querySeriesLabel('{__name__="http.server.requests"}')).toBe('http.server.requests');
	});
});

describe('dropsWrittenQuery', () => {
	const source = (s: Partial<DashboardWidgetSource>): DashboardWidgetSource => ({
		type: 'metric',
		name: '',
		aggregation: 'avg',
		...s
	});
	const promql = source({ type: 'promql', query: 'sum(up)' });
	it('flags a written PromQL, LogQL or TraceQL query in a metric-only widget', () => {
		expect(dropsWrittenQuery('rating_bar', [promql])).toBe(true);
		expect(
			dropsWrittenQuery('rating_bar', [
				source({ type: 'traceql', query: '{ status = error } | rate()' })
			])
		).toBe(true);
		expect(
			dropsWrittenQuery('rating_bar', [
				source({ type: 'logql', query: 'sum(count_over_time({service_name="api"}[5m]))' })
			])
		).toBe(true);
		expect(dropsWrittenQuery('breakdown_table', [source({ name: 'x' }), promql])).toBe(true);
	});
	it('lets other widgets and empty queries through', () => {
		expect(dropsWrittenQuery('line_chart', [promql])).toBe(false);
		expect(dropsWrittenQuery('rating_bar', [source({ type: 'promql', query: '  ' })])).toBe(false);
		expect(dropsWrittenQuery('rating_bar', [source({ name: 'x' })])).toBe(false);
	});
});
