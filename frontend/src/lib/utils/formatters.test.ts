import { afterEach, describe, expect, it } from 'vitest';
import { Settings } from 'luxon';
import { formatDateTimeMilliseconds } from './formatters';

const defaultLocale = Settings.defaultLocale;
afterEach(() => {
	Settings.defaultLocale = defaultLocale;
});

describe('formatDateTimeMilliseconds', () => {
	it('sets the milliseconds apart, with the text a locale puts after them', () => {
		Settings.defaultLocale = 'en-US';
		const time = formatDateTimeMilliseconds('2026-12-08T21:15:58.621457123Z', 'UTC');
		expect(time.before).toBe('Dec 8, 2026, 9:15:58');
		expect(time.fraction).toBe('.621');
		// Newer ICU versions put a narrow no-break space before the day period.
		expect(time.after).toMatch(/^\s+PM$/);
	});

	it("keeps the locale's own separator and the timezone", () => {
		Settings.defaultLocale = 'de-DE';
		expect(formatDateTimeMilliseconds('2026-12-08T21:15:58.007Z', 'Europe/Belgrade')).toEqual({
			before: '8. Dez. 2026, 22:15:58',
			fraction: ',007',
			after: ''
		});
	});

	it('shows zero milliseconds for a timestamp without a fraction', () => {
		Settings.defaultLocale = 'en-GB';
		expect(formatDateTimeMilliseconds('2026-12-08T21:15:58Z', 'UTC')).toEqual({
			before: '8 Dec 2026, 21:15:58',
			fraction: '.000',
			after: ''
		});
	});

	it('reports an invalid date without a fraction', () => {
		expect(formatDateTimeMilliseconds('not a date', 'UTC')).toEqual({
			before: 'Invalid date',
			fraction: '',
			after: ''
		});
	});
});
