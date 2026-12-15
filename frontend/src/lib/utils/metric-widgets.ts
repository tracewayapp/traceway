import * as m from '$lib/paraglide/messages';
import type { DashboardWidgetSource, QueryLanguage, TimeSeriesPoint } from '$lib/types/dashboard';

export const PERCENTILE_AGGREGATIONS = ['p50', 'p75', 'p90', 'p95', 'p99'];
export const GOOD_RATIO = 'good_ratio';

/** Aggregations only a distribution metric (registry type `histogram`) answers. */
export function isDistributionAggregation(aggregation: string | undefined): boolean {
	return (
		!!aggregation && (PERCENTILE_AGGREGATIONS.includes(aggregation) || aggregation === GOOD_RATIO)
	);
}

export const WHOLE_RANGE_WIDGETS = ['rating_bar', 'breakdown_table'];

/**
 * Whether a widget shows one value per series for the whole range. A percentile of the range
 * cannot be put together from the percentiles of its time buckets, so the server computes it.
 */
export function needsWholeRange(
	widgetType: string,
	sources: DashboardWidgetSource[] | undefined
): boolean {
	if (WHOLE_RANGE_WIDGETS.includes(widgetType)) return true;
	if (widgetType !== 'single_value' && widgetType !== 'gauge') return false;
	return isDistributionAggregation(sources?.[0]?.aggregation);
}

function total(points: TimeSeriesPoint[] | undefined): number {
	return (points ?? []).reduce((sum, point) => sum + point.value, 0);
}

export type RatingShare = {
	key: 'good' | 'needs-improvement' | 'poor';
	label: string;
	count: number;
	share: number;
};

const RATINGS: Array<{ key: RatingShare['key']; label: () => string }> = [
	{ key: 'good', label: () => m.dashboards_rating_good() },
	{ key: 'needs-improvement', label: () => m.dashboards_rating_needs_improvement() },
	{ key: 'poor', label: () => m.dashboards_rating_poor() }
];

/** Counts grouped by `rating` as shares of the rated total. Unrated observations are left out. */
export function ratingShares(series: Record<string, TimeSeriesPoint[]>): RatingShare[] {
	const counts = RATINGS.map((rating) => total(series[rating.key]));
	const sum = counts.reduce((a, b) => a + b, 0);
	return RATINGS.map((rating, i) => ({
		key: rating.key,
		get label() {
			return rating.label();
		},
		count: counts[i],
		share: sum > 0 ? counts[i] / sum : 0
	}));
}

export type BreakdownRow = { key: string; value: number; count: number; share: number };

/** A breakdown of a counter adds up: its value is the total of the range, and that is its weight too. */
export function isAdditiveAggregation(aggregation: string | undefined): boolean {
	return aggregation === 'sum' || aggregation === 'count';
}

/**
 * One row per group, busiest first: what is slow matters in proportion to how many hit it.
 * `additive` is for counters, where the value of a group is the total of its points.
 */
export function breakdownRows(
	values: Record<string, TimeSeriesPoint[]>,
	counts: Record<string, TimeSeriesPoint[]>,
	limit = 10,
	additive = false
): BreakdownRow[] {
	const rows = Object.keys(values).map((key) => {
		const points = values[key] ?? [];
		const sum = total(points);
		return {
			key,
			value: additive ? sum : points.length > 0 ? points[points.length - 1].value : 0,
			count: additive ? sum : total(counts[key]),
			share: 0
		};
	});
	const sum = rows.reduce((a, row) => a + row.count, 0);
	for (const row of rows) row.share = sum > 0 ? row.count / sum : 0;
	return rows
		.sort((a, b) => b.count - a.count || a.key.localeCompare(b.key))
		.slice(0, Math.max(1, limit));
}

const languageNames = {
	promql: m.dashboards_source_promql,
	logql: m.dashboards_source_logql,
	traceql: m.dashboards_source_traceql
} satisfies Record<QueryLanguage, () => string>;

export function isQueryLanguage(type: unknown): type is QueryLanguage {
	return typeof type === 'string' && Object.hasOwn(languageNames, type);
}

export function isQuerySource(
	source: DashboardWidgetSource | undefined
): source is DashboardWidgetSource & { type: QueryLanguage } {
	return isQueryLanguage(source?.type);
}

export function queryLanguageName(type: QueryLanguage): string {
	return languageNames[type]();
}

export function queryLabel(type: QueryLanguage): string {
	return m.dashboards_widget_query_label({ language: queryLanguageName(type) });
}

export function metricSourceOptions(metricLabel: string) {
	const languages = Object.keys(languageNames) as QueryLanguage[];
	return [
		{ value: 'metric' as const, label: metricLabel },
		...languages.map((value) => ({ value, label: queryLanguageName(value) }))
	];
}

/** Widgets that read a distribution's buckets per group, which a query result does not have. */
export const METRIC_ONLY_WIDGETS = ['rating_bar', 'breakdown_table'];

/** Whether saving would lose a written query, because the widget takes metric sources only. */
export function dropsWrittenQuery(widgetType: string, sources: DashboardWidgetSource[]): boolean {
	return (
		METRIC_ONLY_WIDGETS.includes(widgetType) &&
		sources.some((s) => isQuerySource(s) && !!s.query?.trim())
	);
}

/** The legend text of one series of a query result, as Grafana writes it: the metric name, then its other labels in braces. */
export function querySeriesLabel(key: string): string {
	if (key === '__all__') return '';
	if (!key.startsWith('{') || !key.endsWith('}')) return key;
	const inner = key.slice(1, -1);
	const name = /(?:^|, )__name__="((?:[^"\\]|\\.)*)"/.exec(inner);
	if (!name) return inner;
	const rest = inner.replace(name[0], '').replace(/^, /, '');
	return rest ? `${name[1]}{${rest}}` : name[1];
}
