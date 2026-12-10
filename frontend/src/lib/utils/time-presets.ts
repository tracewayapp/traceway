import * as m from '$lib/paraglide/messages';

export type TimeRangePreset = { value: string; label: string; minutes: number };

// The time range picker's presets, in the groups it shows them.
export const presetGroups: readonly (readonly TimeRangePreset[])[] = [
	[
		{
			value: '5m',
			get label() {
				return m.time_preset_5m();
			},
			minutes: 5
		},
		{
			value: '30m',
			get label() {
				return m.time_preset_30m();
			},
			minutes: 30
		},
		{
			value: '60m',
			get label() {
				return m.time_preset_60m();
			},
			minutes: 60
		}
	],
	[
		{
			value: '3h',
			get label() {
				return m.time_preset_3h();
			},
			minutes: 180
		},
		{
			value: '6h',
			get label() {
				return m.time_preset_6h();
			},
			minutes: 360
		},
		{
			value: '12h',
			get label() {
				return m.time_preset_12h();
			},
			minutes: 720
		},
		{
			value: '24h',
			get label() {
				return m.time_preset_24h();
			},
			minutes: 1440
		}
	],
	[
		{
			value: '3d',
			get label() {
				return m.time_preset_3d();
			},
			minutes: 4320
		},
		{
			value: '7d',
			get label() {
				return m.time_preset_7d();
			},
			minutes: 10080
		}
	],
	[
		{
			value: '1M',
			get label() {
				return m.time_preset_1m();
			},
			minutes: 43200
		},
		{
			value: '3M',
			get label() {
				return m.time_preset_3m();
			},
			minutes: 129600
		}
	]
];

export const presetMinutes: Record<string, number> = Object.fromEntries(
	presetGroups.flat().map((p) => [p.value, p.minutes])
);
