export interface TimezoneNotice {
	label: string;
	organizationZone: string;
	browserZone: string;
	settingsHref: string | null;
	announce: boolean;
}
