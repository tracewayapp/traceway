export type MetricStatus = 'healthy' | 'warning' | 'critical';

export type MetricTrendPoint = {
	timestamp: Date;
	value: number;
};

export type ServerMetricTrend = {
	serverName: string;
	value: number;
	trend: MetricTrendPoint[];
};

export type DashboardMetric = {
	id: string;
	name: string;
	value: number;
	unit: string;
	trend: MetricTrendPoint[];
	status: MetricStatus;
	formatValue?: (value: number) => string;
	servers?: ServerMetricTrend[]; // Per-server breakdown for multi-server metrics
};

export type DashboardData = {
	metrics: DashboardMetric[];
	lastUpdated: Date;
	availableServers?: string[]; // List of servers with data in the time range
};

// Tab types for split metrics endpoints
export type MetricsTab = 'application' | 'stats' | 'server';

// Response type for /api/metrics/application
export type ApplicationMetricsData = {
	metrics: DashboardMetric[];
	availableServers: string[];
	lastUpdated: Date;
};

// Response type for /api/metrics/stats
export type StatsMetricsData = {
	metrics: DashboardMetric[];
	lastUpdated: Date;
};

// Response type for /api/metrics/server
export type ServerMetricsData = {
	metrics: DashboardMetric[];
	availableServers: string[];
	lastUpdated: Date;
};

// New metrics query API types
export type DiscoveredMetric = {
	name: string;
	tagKeys: string[];
	metricType?: string;
	unit?: string;
};

export type MetricQueryItem = {
	name: string;
	aggregation: string;
	tagFilters?: Record<string, string>;
	groupBy?: string;
	/** The "good" limit of `good_ratio`. Rated catalog metrics have a default. */
	threshold?: number;
};

export type MetricQueryRequest = {
	queries: MetricQueryItem[];
	from: string;
	to: string;
	intervalMinutes?: number;
	/** One value per series over the whole range instead of a time series. */
	wholeRange?: boolean;
};

export type TimeSeriesPoint = {
	timestamp: string;
	value: number;
};

export type MetricQueryResult = {
	name: string;
	unit: string;
	series: Record<string, TimeSeriesPoint[]>;
	truncatedGroups?: boolean;
};

export type MetricQueryResponse = {
	results: MetricQueryResult[];
	intervalMinutes?: number;
};

export type ExplorerMetricsTab = 'application' | 'stats' | 'server' | 'explorer';

export type QueryLanguage = 'promql' | 'logql' | 'traceql';

export type DashboardWidgetSource = {
	/** A 'promql', 'logql' or 'traceql' source evaluates `query`; a metric source reads `name` with `aggregation`. */
	type: 'metric' | QueryLanguage;
	instant?: boolean;
	name: string;
	aggregation: string;
	query?: string;
	tagFilters?: Record<string, string>;
	groupBy?: string;
	label?: string;
	complement?: boolean;
	threshold?: number;
};

export type DashboardWidgetConfig = {
	sources?: DashboardWidgetSource[];
	yAxisLabel?: string;
	showLegend?: boolean;
	unit?: string;
	colSpan?: number;
	size?: string;
	showSparkline?: boolean;
	min?: number;
	max?: number;
	baseColor?: string;
	thresholds?: Array<{ value: number; color: string }>;
	/** Rows a breakdown table shows. */
	limit?: number;
	[key: string]: unknown;
};

export type DashboardWidget = {
	id: number | string;
	title: string;
	widgetType: string;
	config: DashboardWidgetConfig;
};
