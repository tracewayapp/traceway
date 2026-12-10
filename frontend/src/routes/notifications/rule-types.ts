import * as m from '$lib/paraglide/messages';

const ruleTypeGetters: Record<string, () => string> = {
	new_error: m.notif_rule_type_new_error,
	impact_score_critical: m.notif_rule_type_impact_score_critical,
	impact_score_high: m.notif_rule_type_impact_score_high,
	impact_score_medium: m.notif_rule_type_impact_score_medium,
	error_regression: m.notif_rule_type_error_regression,
	error_rate_threshold: m.notif_rule_type_error_rate_threshold,
	error_count_threshold: m.notif_rule_type_error_count_threshold,
	endpoint_p95_threshold: m.notif_rule_type_endpoint_p95_threshold,
	endpoint_p99_threshold: m.notif_rule_type_endpoint_p99_threshold,
	endpoint_error_rate: m.notif_rule_type_endpoint_error_rate,
	apdex_drop: m.notif_rule_type_apdex_drop,
	metric_threshold: m.notif_rule_type_metric_threshold,
	metric_release_regression: m.notif_rule_type_metric_release_regression,
	no_data: m.notif_rule_type_no_data,
	task_duration_threshold: m.notif_rule_type_task_duration_threshold,
	task_failure_rate: m.notif_rule_type_task_failure_rate,
	throughput_drop: m.notif_rule_type_throughput_drop,
	ai_trace_cost: m.notif_rule_type_ai_trace_cost,
	ai_conversation_cost: m.notif_rule_type_ai_conversation_cost,
	ai_flagged_content: m.notif_rule_type_ai_flagged_content,
	check_down: m.notif_rule_type_check_down,
	slo_burn_rate: m.notif_rule_type_slo_burn_rate,
	slo_budget_consumed: m.notif_rule_type_slo_budget_consumed
};

export function getRuleTypeOptions(): { value: string; label: string }[] {
	return Object.entries(ruleTypeGetters).map(([value, getter]) => ({
		value,
		label: getter()
	}));
}

export const ruleTypeOptions = Object.entries(ruleTypeGetters).map(([value, getter]) => ({
	value,
	get label() {
		return getter();
	}
}));

export const ruleTypeLabels: Record<string, string> = new Proxy({} as Record<string, string>, {
	get(_target, prop) {
		if (typeof prop === 'string' && prop in ruleTypeGetters) {
			return ruleTypeGetters[prop]();
		}
		return undefined;
	},
	has(_target, prop) {
		return typeof prop === 'string' && prop in ruleTypeGetters;
	},
	ownKeys() {
		return Object.keys(ruleTypeGetters);
	},
	getOwnPropertyDescriptor(_target, prop) {
		if (typeof prop === 'string' && prop in ruleTypeGetters) {
			return {
				enumerable: true,
				configurable: true,
				value: ruleTypeGetters[prop]()
			};
		}
		return undefined;
	}
});
