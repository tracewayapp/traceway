const DOCS_ORIGIN = 'https://docs.tracewayapp.com';

const DOCS_BY_PATH: [prefix: string, page: string][] = [
	['/monitors/post-mortems', '/learn/incidents'],
	['/monitors/status-pages', '/learn/incidents'],
	['/organization/issues', '/learn/issues'],
	['/organization/monitors', '/learn/monitors'],
	['/organization/on-call', '/learn/on-call'],
	['/organization/traces', '/learn/spans'],
	['/organization/service-map', '/learn/spans'],
	['/organization/logs', '/learn/logs'],
	['/organization/dashboards', '/learn/dashboards'],
	['/organization', '/learn/organization-overview'],
	['/issues', '/learn/issues'],
	['/dashboards', '/learn/dashboards'],
	['/spans', '/learn/spans'],
	['/endpoints', '/learn/traces'],
	['/tasks', '/learn/traces'],
	['/logs', '/learn/logs'],
	['/sessions', '/learn/sessions'],
	['/visitor-paths', '/learn/rum'],
	['/ai-traces', '/learn/ai-tracing'],
	['/ai-sre', '/learn/ai-sre-agent'],
	['/monitors', '/learn/monitors'],
	['/slos', '/learn/slos'],
	['/notifications', '/learn/alerts'],
	['/on-call', '/learn/on-call'],
	['/connection', '/client'],
	['/data-collection', '/learn/remote-config'],
	['/settings', '/learn/projects']
];

export function docsHrefForPath(pathname: string): string {
	const match = DOCS_BY_PATH.find(
		([prefix]) => pathname === prefix || pathname.startsWith(prefix + '/')
	);
	return DOCS_ORIGIN + (match?.[1] ?? '');
}
