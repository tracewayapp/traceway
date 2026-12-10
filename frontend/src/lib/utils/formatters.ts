import { DateTime } from 'luxon';
import { getTimezone } from '$lib/state/timezone.svelte';
import { getLocale } from '$lib/paraglide/runtime';
import * as m from '$lib/paraglide/messages';

export function preciseTimeMs(isoString: string): number {
	const match = isoString.match(/^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(?:\.(\d+))?Z$/);
	if (!match) return new Date(isoString).getTime();

	const [, year, month, day, hour, minute, second, frac] = match;
	const baseMs = Date.UTC(+year, +month - 1, +day, +hour, +minute, +second);
	if (!frac) return baseMs;

	return baseMs + parseFloat('0.' + frac) * 1000;
}

export function formatDuration(nanoseconds: number): string {
	const ms = nanoseconds / 1_000_000;
	if (ms < 1) {
		return `${(nanoseconds / 1000).toFixed(0)}µs`;
	} else if (ms < 1000) {
		return `${ms.toFixed(0)}ms`;
	} else {
		return `${(ms / 1000).toFixed(1)}s`;
	}
}

export function formatDurationMs(ms: number): string {
	if (ms < 1) {
		return `${(ms * 1000).toFixed(0)} µs`;
	} else if (ms < 1000) {
		return `${ms.toFixed(0)} ms`;
	} else {
		return `${(ms / 1000).toFixed(2)} s`;
	}
}

export function getStatusColor(statusCode: number): string {
	if (statusCode >= 200 && statusCode < 300) return 'text-green-500';
	if (statusCode >= 300 && statusCode < 400) return 'text-blue-500';
	if (statusCode >= 400 && statusCode < 500) return 'text-yellow-400';
	return 'text-red-500';
}

export function truncateStackTrace(stackTrace: string, maxLength = 70): string {
	const firstLine = stackTrace.split('\n')[0];
	if (firstLine.length > maxLength) {
		return firstLine.slice(0, maxLength) + '...';
	}
	return firstLine;
}

export function formatRelativeTime(dateStr: string, timezone?: string): string {
	const tz = timezone ?? getTimezone();
	const dt = DateTime.fromISO(dateStr, { zone: 'utc' }).setZone(tz);
	const now = DateTime.now().setZone(tz);
	const diffMs = now.toMillis() - dt.toMillis();
	const diffMins = Math.floor(diffMs / 60000);
	const diffHours = Math.floor(diffMs / 3600000);
	const diffDays = Math.floor(diffMs / 86400000);

	if (diffMins < 1) return m.time_just_now();
	if (diffMins < 60) return m.time_minutes_short({ count: String(diffMins) });
	if (diffHours < 24) return m.time_hours_short({ count: String(diffHours) });
	return m.time_days_short({ count: String(diffDays) });
}

export function formatRelativeTimeAgo(dateStr: string, timezone?: string): string {
	const tz = timezone ?? getTimezone();
	const dt = DateTime.fromISO(dateStr, { zone: 'utc' }).setZone(tz);
	const now = DateTime.now().setZone(tz);
	const diffMs = now.toMillis() - dt.toMillis();
	const diffMins = Math.floor(diffMs / 60000);
	const diffHours = Math.floor(diffMs / 3600000);
	const diffDays = Math.floor(diffMs / 86400000);

	if (diffMins < 1) return m.time_just_now();
	if (diffMins < 60) return m.time_minutes_ago({ count: String(diffMins) });
	if (diffHours < 24) return m.time_hours_ago({ count: String(diffHours) });
	return m.time_days_ago({ count: String(diffDays) });
}

export type DateTimeFormat =
	| 'full'
	| 'short'
	| 'date'
	| 'time'
	| 'datetime'
	| 'datetime-seconds'
	| 'iso';

export function formatDateTime(
	dateInput: string | Date | number,
	options: {
		timezone?: string;
		format?: DateTimeFormat;
	} = {}
): string {
	const locale = getLocale();
	let dt = toZoned(dateInput, options.timezone);
	if (locale !== 'en') {
		dt = dt.setLocale(locale);
	}

	if (!dt.isValid) {
		return m.time_invalid_date();
	}

	switch (options.format) {
		case 'full':
			return dt.toLocaleString(DateTime.DATETIME_FULL);
		case 'short':
			return dt.toLocaleString(DateTime.DATETIME_SHORT);
		case 'date':
			return dt.toLocaleString(DateTime.DATE_MED);
		case 'time':
			return dt.toLocaleString(DateTime.TIME_SIMPLE);
		case 'iso':
			return dt.toISO() ?? '';
		case 'datetime-seconds':
			return dt.toLocaleString(DateTime.DATETIME_MED_WITH_SECONDS);
		case 'datetime':
		default:
			return dt.toLocaleString(DateTime.DATETIME_MED);
	}
}

function toZoned(dateInput: string | Date | number, timezone?: string): DateTime {
	const isoStr =
		typeof dateInput === 'string'
			? dateInput
			: dateInput instanceof Date
				? dateInput.toISOString()
				: new Date(dateInput).toISOString();
	return DateTime.fromISO(isoStr, { zone: 'utc' }).setZone(timezone ?? getTimezone());
}

export type MillisecondDateTime = { before: string; fraction: string; after: string };

// A date and time to the millisecond, with the fraction (separator included) apart so a page can
// set it in a quieter tone. Locales put text after it ("PM"), hence the three pieces.
export function formatDateTimeMilliseconds(
	dateInput: string | Date | number,
	timezone?: string
): MillisecondDateTime {
	const dt = toZoned(dateInput, timezone);
	if (!dt.isValid) return { before: 'Invalid date', fraction: '', after: '' };
	const parts = dt.toLocaleParts({
		...DateTime.DATETIME_MED_WITH_SECONDS,
		fractionalSecondDigits: 3
	});
	const at = parts.findIndex((part) => part.type === 'fractionalSecond');
	const join = (from: number, to?: number) =>
		parts
			.slice(from, to)
			.map((part) => part.value)
			.join('');
	if (at < 1) return { before: join(0), fraction: '', after: '' };
	return { before: join(0, at - 1), fraction: join(at - 1, at + 1), after: join(at + 1) };
}

export function getNow(timezone?: string): DateTime {
	const tz = timezone ?? getTimezone();
	return DateTime.now().setZone(tz);
}

export function luxonToCalendarDateTime(dt: DateTime): {
	year: number;
	month: number;
	day: number;
	hour: number;
	minute: number;
	second: number;
} {
	return {
		year: dt.year,
		month: dt.month,
		day: dt.day,
		hour: dt.hour,
		minute: dt.minute,
		second: dt.second
	};
}

export function calendarDateTimeToLuxon(
	calDt: {
		year: number;
		month: number;
		day: number;
		hour?: number;
		minute?: number;
		second?: number;
	},
	timezone?: string
): DateTime {
	const tz = timezone ?? getTimezone();
	return DateTime.fromObject(
		{
			year: calDt.year,
			month: calDt.month,
			day: calDt.day,
			hour: calDt.hour ?? 0,
			minute: calDt.minute ?? 0,
			second: calDt.second ?? 0
		},
		{ zone: tz }
	);
}

export function toUTCISO(dt: DateTime): string {
	return dt.toUTC().toISO() ?? '';
}

export function parseISO(dateStr: string, timezone?: string): DateTime {
	const tz = timezone ?? getTimezone();
	return DateTime.fromISO(dateStr, { zone: 'utc' }).setZone(tz);
}

export function toLocalInputValue(date: Date): string {
	const pad = (n: number) => String(n).padStart(2, '0');
	return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`;
}
