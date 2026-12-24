import type { FilterOption } from '$lib/components/traceway/filter-bar/fields';

// The lowest severity number of each level. A level filter keeps that level and worse.
const LOG_LEVELS = [
	['1', 'TRACE'],
	['5', 'DEBUG'],
	['9', 'INFO'],
	['13', 'WARN'],
	['17', 'ERROR'],
	['21', 'FATAL']
] as const;

export function logLevelOptions(): FilterOption[] {
	return LOG_LEVELS.map(([value, label]) => ({
		value,
		label,
		color: `var(--log-${label.toLowerCase()})`
	}));
}
