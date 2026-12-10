import * as m from '$lib/paraglide/messages';

export interface BrowserMetricPreset {
	id: string;
	label: string;
	ruleName: string;
	metricName: string;
	aggregation: string;
	operator: string;
	thresholdValue: number;
	lookbackMinutes: number;
	groupBy: string;
}

/**
 * Starting points for metric alerts on a browser project. The web vitals are read at their 75th percentile, the
 * percentile they are defined by, against their "poor" boundary; a freeze is a block of a second or more.
 */
export const BROWSER_METRIC_PRESETS: BrowserMetricPreset[] = [
	{
		id: 'slow-lcp',
		get label() {
			return m.notif_preset_slow_lcp_label();
		},
		get ruleName() {
			return m.notif_preset_slow_lcp_name();
		},
		metricName: 'browser.web_vital.lcp',
		aggregation: 'p75',
		operator: 'gt',
		thresholdValue: 4000,
		lookbackMinutes: 15,
		groupBy: ''
	},
	{
		id: 'slow-inp',
		get label() {
			return m.notif_preset_slow_inp_label();
		},
		get ruleName() {
			return m.notif_preset_slow_inp_name();
		},
		metricName: 'browser.web_vital.inp',
		aggregation: 'p75',
		operator: 'gt',
		thresholdValue: 500,
		lookbackMinutes: 15,
		groupBy: ''
	},
	{
		id: 'layout-shift',
		get label() {
			return m.notif_preset_layout_shift_label();
		},
		get ruleName() {
			return m.notif_preset_layout_shift_name();
		},
		metricName: 'browser.web_vital.cls',
		aggregation: 'p75',
		operator: 'gt',
		thresholdValue: 0.25,
		lookbackMinutes: 15,
		groupBy: ''
	},
	{
		id: 'slow-route',
		get label() {
			return m.notif_preset_slow_route_label();
		},
		get ruleName() {
			return m.notif_preset_slow_route_name();
		},
		metricName: 'browser.route_timing.duration',
		aggregation: 'p75',
		operator: 'gt',
		thresholdValue: 3000,
		lookbackMinutes: 15,
		groupBy: 'url.path'
	},
	{
		id: 'frozen-page',
		get label() {
			return m.notif_preset_frozen_page_label();
		},
		get ruleName() {
			return m.notif_preset_frozen_page_name();
		},
		metricName: 'browser.long_task.duration',
		aggregation: 'max',
		operator: 'gte',
		thresholdValue: 1000,
		lookbackMinutes: 5,
		groupBy: 'url.path'
	},
	{
		id: 'few-good-loads',
		get label() {
			return m.notif_preset_few_good_loads_label();
		},
		get ruleName() {
			return m.notif_preset_few_good_loads_name();
		},
		metricName: 'browser.web_vital.lcp',
		aggregation: 'good_ratio',
		operator: 'lt',
		thresholdValue: 75,
		lookbackMinutes: 30,
		groupBy: ''
	}
];

/** The same for a mobile project, on the app.* metrics a mobile SDK reports. */
export const MOBILE_METRIC_PRESETS: BrowserMetricPreset[] = [
	{
		id: 'slow-start',
		get label() {
			return m.notif_preset_slow_start_label();
		},
		get ruleName() {
			return m.notif_preset_slow_start_name();
		},
		metricName: 'app.start.duration',
		aggregation: 'p75',
		operator: 'gt',
		thresholdValue: 3000,
		lookbackMinutes: 60,
		groupBy: ''
	},
	{
		id: 'slow-screen',
		get label() {
			return m.notif_preset_slow_screen_label();
		},
		get ruleName() {
			return m.notif_preset_slow_screen_name();
		},
		metricName: 'app.screen.ttid',
		aggregation: 'p75',
		operator: 'gt',
		thresholdValue: 1000,
		lookbackMinutes: 60,
		groupBy: 'screen'
	},
	{
		id: 'long-hangs',
		get label() {
			return m.notif_preset_long_hangs_label();
		},
		get ruleName() {
			return m.notif_preset_long_hangs_name();
		},
		metricName: 'app.hang.duration',
		aggregation: 'p95',
		operator: 'gte',
		thresholdValue: 2000,
		lookbackMinutes: 60,
		groupBy: ''
	}
];

export const MOBILE_METRIC_NAMES = [
	'app.start.duration',
	'app.screen.ttid',
	'app.screen.ttfd',
	'app.hang.duration',
	'app.memory.peak',
	'app.request.duration'
];

/** The React Native SDK reports requests, not app start, screen display or hang metrics. */
export const REACT_NATIVE_METRIC_PRESETS: BrowserMetricPreset[] = [
	{
		id: 'slow-requests',
		get label() {
			return m.notif_preset_slow_requests_label();
		},
		get ruleName() {
			return m.notif_preset_slow_requests_name();
		},
		metricName: 'app.request.duration',
		aggregation: 'p75',
		operator: 'gt',
		thresholdValue: 3000,
		lookbackMinutes: 60,
		groupBy: ''
	}
];

export const REACT_NATIVE_METRIC_NAMES = ['app.request.duration', 'app.request.bytes'];

export const BROWSER_METRIC_NAMES = [
	'browser.web_vital.lcp',
	'browser.web_vital.inp',
	'browser.web_vital.cls',
	'browser.web_vital.fcp',
	'browser.web_vital.ttfb',
	'browser.route_timing.duration',
	'browser.long_task.duration',
	'browser.long_task.blocking_time',
	'browser.request.duration',
	'browser.page_load.duration',
	'browser.page_load.dom_content_loaded'
];
