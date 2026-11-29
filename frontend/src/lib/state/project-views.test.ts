import { describe, expect, it } from 'vitest';
import {
	clientScopeMetrics,
	defaultClientDashboard,
	isProjectViewAvailable,
	SDK_CONFIG_FRAMEWORKS
} from './projects.svelte';

describe('project view availability', () => {
	it('enables the session, collection, dashboard, SLO, log and span views for react-native', () => {
		expect(SDK_CONFIG_FRAMEWORKS).toContain('react-native');
		for (const path of [
			'/sessions',
			'/sessions/session-id',
			'/data-collection',
			'/slos',
			'/slos/slo-id',
			'/dashboards',
			'/logs',
			'/spans',
			'/issues',
			'/issues/hash/event',
			'/connection',
			'/notifications'
		]) {
			expect(isProjectViewAvailable('react-native', path), path).toBe(true);
		}
	});
	it.each(['react', 'vuejs', 'svelte', 'jquery'] as const)(
		'enables browser views for %s',
		(framework) => {
			expect(SDK_CONFIG_FRAMEWORKS).toContain(framework);
			for (const path of [
				'/sessions',
				'/sessions/id',
				'/data-collection',
				'/slos',
				'/dashboards'
			]) {
				expect(isProjectViewAvailable(framework, path), path).toBe(true);
			}
		}
	);
	it.each(['flutter', 'android'] as const)(
		'enables the session, collection, dashboard and SLO views for %s',
		(framework) => {
			expect(SDK_CONFIG_FRAMEWORKS).toContain(framework);
			for (const path of [
				'/sessions',
				'/sessions/session-id',
				'/data-collection',
				'/slos',
				'/slos/slo-id',
				'/dashboards',
				'/logs',
				'/spans',
				'/issues',
				'/connection'
			]) {
				expect(isProjectViewAvailable(framework, path), path).toBe(true);
			}
		}
	);
	it('enables the session, collection, dashboard and SLO views for flutter', () => {
		expect(SDK_CONFIG_FRAMEWORKS).toContain('flutter');
		for (const path of [
			'/sessions',
			'/sessions/session-id',
			'/data-collection',
			'/slos',
			'/slos/slo-id',
			'/dashboards',
			'/logs',
			'/spans',
			'/issues',
			'/connection'
		]) {
			expect(isProjectViewAvailable('flutter', path), path).toBe(true);
		}
	});
	it('enables the session, collection, dashboard and SLO views for ios', () => {
		expect(SDK_CONFIG_FRAMEWORKS).toContain('ios');
		for (const path of [
			'/sessions',
			'/sessions/session-id',
			'/data-collection',
			'/logs',
			'/spans',
			'/issues',
			'/connection'
		]) {
			expect(isProjectViewAvailable('ios', path), path).toBe(true);
		}
		for (const path of ['/slos', '/slos/slo-id', '/dashboards']) {
			expect(isProjectViewAvailable('ios', path), path).toBe(true);
		}
	});
	it.each(['opentelemetry', 'gin', 'nestjs', 'nextjs', 'remix'] as const)(
		'preserves backend monitoring for %s',
		(framework) => {
			expect(isProjectViewAvailable(framework, '/slos')).toBe(true);
			expect(isProjectViewAvailable(framework, '/dashboards')).toBe(true);
			expect(isProjectViewAvailable(framework, '/sessions')).toBe(false);
			expect(isProjectViewAvailable(framework, '/data-collection')).toBe(false);
		}
	);
});

describe('default client dashboard', () => {
	it('names the dashboard the server installs for each client framework', () => {
		expect(defaultClientDashboard('react').name).toBe('Web Performance');
		expect(defaultClientDashboard('jquery').name).toBe('Web Performance');
		expect(defaultClientDashboard('flutter').name).toBe('Flutter Performance');
		expect(defaultClientDashboard('android').name).toBe('Mobile Performance');
		expect(defaultClientDashboard('ios').name).toBe('Mobile Performance');
		expect(defaultClientDashboard('react-native').name).toBe('React Native Performance');
	});

	it('describes the React Native dashboard by what its SDK measures', () => {
		const { description } = defaultClientDashboard('react-native');
		expect(description).toContain('sessions, users, crashes and requests');
		expect(description).not.toMatch(/app start|frames|hangs|memory/);
	});

	it('fills the release, OS and country filters from metrics the SDK sends', () => {
		expect(clientScopeMetrics('react')).toEqual(['browser.page_view', 'browser.web_vital.lcp']);
		expect(clientScopeMetrics('android')).toEqual(['app.session', 'app.start.duration']);
		expect(clientScopeMetrics('react-native')).toEqual(['app.session', 'app.request.duration']);
	});
});
