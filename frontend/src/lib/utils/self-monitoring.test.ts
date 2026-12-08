import { describe, expect, it } from 'vitest';
import {
	SELF_MONITORING_IGNORE_ERRORS,
	monitoringTarget,
	shouldMonitorUrl
} from './self-monitoring';

// How the SDK applies ignoreErrors: each RegExp is tested against `type: message`, or the message alone.
const ignored = (line: string) =>
	SELF_MONITORING_IGNORE_ERRORS.some((pattern) => pattern.test(line));

describe('SELF_MONITORING_IGNORE_ERRORS', () => {
	it("ignores the Outlook Safe Links scanner's CefSharp rejections", () => {
		for (const line of [
			'Object Not Found Matching Id:6, MethodName:update, ParamCount:4',
			'Error: Object Not Found Matching Id:1, MethodName:update, ParamCount:4',
			'Object Not Found Matching Id:12, MethodName:simulateEvent, ParamCount:2'
		])
			expect(ignored(line), line).toBe(true);
	});

	it("keeps the dashboard's own errors", () => {
		for (const line of [
			"TypeError: Cannot read properties of undefined (reading 'update')",
			'Error: Object not found',
			'Error: Project not found'
		])
			expect(ignored(line), line).toBe(false);
	});
});

const at = (path: string) => new URL(path, 'https://traceway.example.com');

describe('shouldMonitorUrl', () => {
	it('monitors dashboard pages', () => {
		for (const path of [
			'/',
			'/issues?preset=24h',
			'/account?tab=tokens',
			'/login',
			'/login?returnTo=%2Fissues%3Fpreset%3D7d',
			'/settings?tab=agent-access',
			'/statuses'
		])
			expect(shouldMonitorUrl(at(path), null), path).toBe(true);
	});

	it('never monitors public status pages or a custom status domain', () => {
		expect(shouldMonitorUrl(at('/status/acme'), null)).toBe(false);
		expect(shouldMonitorUrl(at('/status/acme/'), null)).toBe(false);
		expect(shouldMonitorUrl(at('/'), 'acme')).toBe(false);
		expect(shouldMonitorUrl(at('/issues'), 'acme')).toBe(false);
	});

	it('does not monitor pages that carry a credential in their URL', () => {
		for (const path of [
			'/ack/twk_abc123',
			'/reset-password?token=abc',
			'/accept-invitation?token=abc',
			'/auth/callback#token=eyJhbGciOi&needsSetup=false',
			'/login?returnTo=%2Faccept-invitation%3Ftoken%3Dabc',
			'/login?returnTo=' + encodeURIComponent('/login?returnTo=/accept-invitation?token=abc'),
			'/issues?search=twp_abc123'
		])
			expect(shouldMonitorUrl(at(path), null), path).toBe(false);
	});

	it('tolerates malformed escapes', () => {
		expect(shouldMonitorUrl(at('/logs?search=100%25'), null)).toBe(true);
	});
});

describe('monitoringTarget', () => {
	const origin = 'https://traceway.example.com';

	it('reads any spelling of a connection string', () => {
		for (const connection of [
			'tok@https://cloud.tracewayapp.com/api/report',
			' tok@cloud.tracewayapp.com/ ',
			'tok@https://cloud.tracewayapp.com'
		])
			expect(monitoringTarget(connection, origin), connection).toEqual({
				token: 'tok',
				baseUrl: 'https://cloud.tracewayapp.com'
			});
	});

	it('resolves the same-origin form against the page', () => {
		expect(monitoringTarget('tok@/api/report', origin)).toEqual({ token: 'tok', baseUrl: origin });
		expect(monitoringTarget(' tok@/ ', origin)).toEqual({ token: 'tok', baseUrl: origin });
		expect(monitoringTarget('tok@/traceway/api/report', origin)).toEqual({
			token: 'tok',
			baseUrl: `${origin}/traceway`
		});
	});

	it('rejects what is not a connection string', () => {
		for (const connection of ['tok', '@/api/report', 'tok@', 'tok@ftp://host', 'tok@//host'])
			expect(monitoringTarget(connection, origin), connection).toBeNull();
	});
});
