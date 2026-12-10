<script lang="ts">
	import yaml from 'svelte-highlight/languages/yaml';
	import CopyableInline from './copyable-inline.svelte';
	import CopyableCodeBlock from './copyable-code-block.svelte';
	import * as m from '$lib/paraglide/messages';

	let {
		endpoint,
		authHeader,
		collectorConfig
	}: { endpoint: string; authHeader: string; collectorConfig: string } = $props();
</script>

<div class="space-y-6">
	<div>
		<p class="mb-1 text-sm font-medium">{m.setup_otlp_endpoint()}</p>
		<p class="mb-2 text-xs text-muted-foreground">
			{m.setup_otlp_endpoint_desc_prefix()}
			<code class="rounded bg-muted px-1 py-0.5 font-mono text-xs">/v1/traces</code>
			{m.setup_otlp_endpoint_desc_and()}
			<code class="rounded bg-muted px-1 py-0.5 font-mono text-xs">/v1/metrics</code>
			{m.setup_otlp_endpoint_desc_suffix()}
		</p>
		<CopyableInline value={endpoint} />
	</div>
	<div>
		<p class="mb-2 text-sm font-medium">{m.setup_auth_header()}</p>
		<CopyableInline value={authHeader} secret />
	</div>
	<div>
		<p class="mb-2 text-sm font-medium">{m.setup_otel_collector_example()}</p>
		<CopyableCodeBlock code={collectorConfig} language={yaml} secret />
	</div>
</div>
