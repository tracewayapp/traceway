<script lang="ts">
	import {
		Card,
		CardContent,
		CardDescription,
		CardHeader,
		CardTitle
	} from '$lib/components/ui/card';
	import { goto } from '$app/navigation';
	import { resolve } from '$app/paths';
	import { Button } from '$lib/components/ui/button';
	import {
		projectsState,
		isJsFramework,
		isOtelFramework,
		usesOtelSetupGuide,
		isCloudflareFramework,
		supportsSymbolUpload
	} from '$lib/state/projects.svelte';
	import FrameworkIcon from '$lib/components/framework-icon.svelte';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import go from 'svelte-highlight/languages/go';
	import javascript from 'svelte-highlight/languages/javascript';
	import bash from 'svelte-highlight/languages/bash';
	import php from 'svelte-highlight/languages/php';
	import python from 'svelte-highlight/languages/python';
	import dart from 'svelte-highlight/languages/dart';
	import kotlin from 'svelte-highlight/languages/kotlin';
	import swift from 'svelte-highlight/languages/swift';
	import {
		getFrameworkCode,
		getInstallCommand,
		getInstallLanguage,
		getInstallNote,
		getFrameworkLabel
	} from '$lib/utils/framework-code';
	import { getStartConfigFiles, getStartVariants, type StartVariant } from '$lib/utils/sdk-start';
	import StartConfigFiles from '$lib/components/setup/start-config-files.svelte';
	import StartVariantTabs from '$lib/components/setup/start-variant-tabs.svelte';
	import { getSetupMode } from '$lib/utils/setup-storage';
	import SetupModeTabs from '$lib/components/setup/setup-mode-tabs.svelte';
	import AiSetupSteps from '$lib/components/setup/ai-setup-steps.svelte';
	import OtelSetupSteps from '$lib/components/setup/otel-setup-steps.svelte';
	import { legacyOtelGuide } from '$lib/utils/otel-setup';
	import OtelExporterConfig from '$lib/components/setup/otel-exporter-config.svelte';
	import SourceMapUploadCard from '$lib/components/setup/source-map-upload-card.svelte';
	import CopyableInline from '$lib/components/setup/copyable-inline.svelte';
	import CopyableCodeBlock from '$lib/components/setup/copyable-code-block.svelte';

	let projectWithToken = $derived(projectsState.currentProject);
	let setupMode = $state(getSetupMode());
	let startVariant = $state<StartVariant>('vite');
	const startVariants = $derived(
		projectWithToken ? getStartVariants(projectWithToken.framework) : []
	);

	const isOtel = $derived(projectWithToken ? isOtelFramework(projectWithToken.framework) : false);
	const isOtelGeneric = $derived(
		projectWithToken ? usesOtelSetupGuide(projectWithToken.framework) : false
	);
	const otelGuide = $derived(projectWithToken ? legacyOtelGuide(projectWithToken.framework) : null);
	const isCloudflare = $derived(
		projectWithToken ? isCloudflareFramework(projectWithToken.framework) : false
	);
	const otelEndpoint = $derived(projectWithToken ? `${projectWithToken.backendUrl}/api/otel` : '');
	const otelAuthHeader = $derived(projectWithToken ? `Bearer ${projectWithToken.token}` : '');
	const otelCollectorConfig = $derived(
		projectWithToken
			? `exporters:
  otlphttp:
    endpoint: "${projectWithToken.backendUrl}/api/otel"
    headers:
      Authorization: "Bearer ${projectWithToken.token}"

service:
  pipelines:
    traces:
      exporters: [otlphttp]
    metrics:
      exporters: [otlphttp]`
			: ''
	);
	const cloudflareOtelEndpoint = $derived(
		projectWithToken ? `${projectWithToken.backendUrl}/api/otel/v1/traces` : ''
	);
	const cloudflareAuthHeader = $derived(projectWithToken ? `Bearer ${projectWithToken.token}` : '');
	const wranglerConfig = $derived(
		projectWithToken
			? `{
  "observability": {
    "traces": {
      "enabled": true,
      "head_sample_rate": 1,
      "destinations": [
        {
          "name": "traceway",
          "type": "otlp"
        }
      ]
    }
  }
}`
			: ''
	);

	const sdkCode = $derived(
		projectWithToken
			? getFrameworkCode(
					projectWithToken.framework,
					projectWithToken.token,
					projectWithToken.backendUrl,
					startVariant
				)
			: ''
	);

	const installCommand = $derived(
		projectWithToken ? getInstallCommand(projectWithToken.framework) : ''
	);

	const startConfig = $derived(
		projectWithToken
			? getStartConfigFiles(
					projectWithToken.framework,
					projectWithToken.token,
					projectWithToken.backendUrl,
					startVariant
				)
			: []
	);

	const highlightLanguage = $derived.by(() => {
		if (!projectWithToken) return go;
		const fw = projectWithToken.framework;
		if (fw === 'symfony' || fw === 'laravel') return php;
		if (fw === 'django') return python;
		if (fw === 'ios') return swift;
		if (fw === 'flutter') return dart;
		if (fw === 'android') return kotlin;
		if (isJsFramework(fw)) return javascript;
		return go;
	});

	const installLanguage = $derived.by(() => {
		const language = projectWithToken ? getInstallLanguage(projectWithToken.framework) : 'bash';
		return language === 'kotlin' ? kotlin : language === 'swift' ? swift : bash;
	});

	const isJs = $derived(projectWithToken ? isJsFramework(projectWithToken.framework) : false);
	const installDescription = $derived.by(() => {
		const fw = projectWithToken?.framework;
		let suffix = '';
		if (fw === 'symfony' || fw === 'laravel') suffix = ' using composer';
		else if (fw === 'django') suffix = ' using pip';
		else if (fw === 'ios') suffix = ' using Swift Package Manager';
		else if (fw === 'flutter') suffix = ' using pub';
		else if (fw === 'android') suffix = ' using Gradle';
		else if (fw === 'react-native') suffix = ' using npm, then the iOS pod';
		else if (!isJs) suffix = ' using go get';
		return `Install the required packages${suffix}.`;
	});
	const installNote = $derived(projectWithToken ? getInstallNote(projectWithToken.framework) : '');
	const showSymbolUpload = $derived(
		projectWithToken ? supportsSymbolUpload(projectWithToken.framework) : false
	);
</script>

<div class="space-y-4">
	<PageHeader title="Connection" description="Connect your application to Traceway using the SDK" />

	{#if projectWithToken}
		<SetupModeTabs mode={setupMode} onModeChange={(m) => (setupMode = m)} />
		{#if setupMode === 'ai'}
			<AiSetupSteps backendUrl={projectWithToken.backendUrl} token={projectWithToken.token} />
		{:else if isOtelGeneric}
			<OtelSetupSteps
				backendUrl={projectWithToken.backendUrl}
				token={projectWithToken.token}
				initialTarget={otelGuide?.target}
				initialFramework={otelGuide?.framework}
			/>
		{:else if isOtel}
			<Card>
				<CardHeader>
					<CardTitle class="flex items-center gap-2">
						<FrameworkIcon framework={projectWithToken.framework} />
						Configure the OTLP Exporter
					</CardTitle>
					<CardDescription>
						Point your OTLP/HTTP exporter at Traceway using the endpoint and token below.
					</CardDescription>
				</CardHeader>
				<CardContent>
					<OtelExporterConfig
						endpoint={otelEndpoint}
						authHeader={otelAuthHeader}
						collectorConfig={otelCollectorConfig}
					/>
				</CardContent>
			</Card>
		{:else if isCloudflare}
			<Card>
				<CardHeader>
					<CardTitle class="flex items-center gap-2">
						<FrameworkIcon framework={projectWithToken.framework} />
						Cloudflare Workers Integration
					</CardTitle>
					<CardDescription>
						Use Cloudflare's native Observability Destinations to send traces to Traceway
					</CardDescription>
				</CardHeader>
				<CardContent>
					<div class="space-y-6">
						<div>
							<p class="mb-2 text-sm font-medium">Step 1: OTLP Traces Endpoint</p>
							<p class="mb-2 text-xs text-muted-foreground">
								Enter this URL when creating your OTLP destination in the Cloudflare dashboard.
							</p>
							<CopyableInline value={cloudflareOtelEndpoint} />
						</div>
						<div>
							<p class="mb-2 text-sm font-medium">Step 2: Authorization Header</p>
							<p class="mb-2 text-xs text-muted-foreground">
								Add this as an authorization header in your OTLP destination settings.
							</p>
							<CopyableInline value={cloudflareAuthHeader} secret />
						</div>
						<div>
							<p class="mb-2 text-sm font-medium">Step 3: wrangler.jsonc</p>
							<p class="mb-2 text-xs text-muted-foreground">
								Enable observability traces in your wrangler.jsonc configuration file.
							</p>
							<CopyableCodeBlock code={wranglerConfig} language={javascript} />
						</div>
						<div>
							<p class="mb-2 text-sm font-medium">Step 4: Deploy</p>
							<CopyableInline value="npx wrangler deploy" />
						</div>
					</div>
				</CardContent>
			</Card>
		{:else}
			<Card>
				<CardHeader>
					<CardTitle class="flex items-center gap-2">
						<FrameworkIcon framework={projectWithToken.framework} />
						{getFrameworkLabel(projectWithToken.framework)} Integration
					</CardTitle>
					<CardDescription>
						Add Traceway to your application with just a few lines of code.
					</CardDescription>
				</CardHeader>
				<CardContent>
					<div class="space-y-4">
						<StartVariantTabs variants={startVariants} bind:value={startVariant} />
						<StartConfigFiles files={startConfig} />
						<div>
							{#if startConfig.length > 0}
								<p class="mb-2 text-sm font-medium">Start the SDK</p>
							{/if}
							<CopyableCodeBlock code={sdkCode} language={highlightLanguage} secret />
						</div>
					</div>
				</CardContent>
			</Card>

			<Card>
				<CardHeader>
					<CardTitle>Installation</CardTitle>
					<CardDescription>{installDescription}</CardDescription>
				</CardHeader>
				<CardContent>
					<CopyableCodeBlock code={installCommand} language={installLanguage} />
					{#if installNote}
						<p class="mt-2 text-sm text-muted-foreground">{installNote}</p>
					{/if}
				</CardContent>
			</Card>
			{#if showSymbolUpload}
				<SourceMapUploadCard />
			{/if}
		{/if}
	{:else}
		<Card>
			<CardContent class="p-6 text-center">
				<p class="mb-4 text-muted-foreground">
					No project selected yet. Let your coding agent propose the setup, or create a project from
					the dropdown above.
				</p>
				<Button onclick={() => goto(resolve('/setup'))}>Set Up Projects</Button>
			</CardContent>
		</Card>
	{/if}
</div>
