<script lang="ts">
	import { tick } from 'svelte';
	import {
		Card,
		CardContent,
		CardDescription,
		CardHeader,
		CardTitle
	} from '$lib/components/ui/card';
	import { goto } from '$app/navigation';
	import { resolve } from '$app/paths';
	import { Bot, ExternalLink } from '@lucide/svelte';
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
	import CopyButton from '$lib/components/traceway/copy-button.svelte';
	import PageHeader from '$lib/components/traceway/page-header.svelte';
	import { normalizeBaseUrl } from '$lib/utils/connection-string';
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
	import * as m from '$lib/paraglide/messages';

	let projectWithToken = $derived(projectsState.currentProject);
	const agentGuideUrl = 'https://tracewayapp.com/llm.txt';
	const agentPrompt = $derived.by(() => {
		const base = normalizeBaseUrl(projectWithToken?.backendUrl) ?? window.location.origin;
		const { origin, pathname } = new URL(base);
		const instance = pathname === '/' ? origin : origin + pathname;
		return m.conn_agent_prompt({ guide: agentGuideUrl, instance });
	});
	let showAgentPrompt = $state(false);
	let promptField = $state<HTMLTextAreaElement>();

	async function selectAgentPrompt() {
		showAgentPrompt = true;
		await tick();
		promptField?.focus();
		promptField?.select();
	}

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
		if (fw === 'symfony' || fw === 'laravel') return m.conn_install_packages_composer();
		if (fw === 'django') return m.conn_install_packages_pip();
		if (fw === 'ios') return m.conn_install_packages_spm();
		if (fw === 'flutter') return m.conn_install_packages_pub();
		if (fw === 'android') return m.conn_install_packages_gradle();
		if (fw === 'react-native') return m.conn_install_packages_rn();
		if (!isJs) return m.conn_install_packages_go();
		return m.conn_install_packages();
	});
	const installNote = $derived(projectWithToken ? getInstallNote(projectWithToken.framework) : '');
	const showSymbolUpload = $derived(
		projectWithToken ? supportsSymbolUpload(projectWithToken.framework) : false
	);
</script>

<div class="space-y-4">
	<PageHeader title={m.conn_page_title()} />

	<section
		aria-labelledby="agent-setup-title"
		class="@container space-y-3 rounded-lg border border-primary/25 bg-primary/5 p-4"
	>
		<div
			class="flex flex-col gap-3 @2xl:flex-row @2xl:items-center @2xl:justify-between @2xl:gap-6"
		>
			<div class="min-w-0">
				<h2 id="agent-setup-title" class="flex items-center gap-2 text-lg font-semibold">
					<Bot class="size-5 shrink-0 text-primary" aria-hidden="true" />
					{m.conn_agent_title()}
				</h2>
				<p class="mt-1 max-w-prose text-sm text-muted-foreground">
					{m.conn_agent_instructions()}
				</p>
			</div>
			<div class="flex shrink-0 flex-col items-center gap-2 @2xl:w-52">
				<CopyButton
					text={agentPrompt}
					label={m.conn_agent_copy_prompt()}
					copiedLabel={m.conn_agent_prompt_copied()}
					onCopyError={selectAgentPrompt}
					size="default"
					variant="default"
					class="w-full"
				/>
				<a
					href={agentGuideUrl}
					target="_blank"
					rel="noopener noreferrer"
					class="inline-flex items-center gap-1 text-sm text-primary underline-offset-4 hover:underline"
				>
					{m.conn_agent_guide()}
					<ExternalLink class="size-3.5" aria-hidden="true" />
				</a>
			</div>
		</div>

		{#if showAgentPrompt}
			<label class="block space-y-2 text-sm">
				<span>{m.conn_agent_copy_manually()}</span>
				<textarea
					bind:this={promptField}
					class="block field-sizing-content w-full rounded-md border bg-background p-3 text-sm"
					readonly
					rows="4"
					value={agentPrompt}
				></textarea>
			</label>
		{/if}
	</section>

	{#if projectWithToken}
		<h2 class="pt-2 text-lg font-semibold">{m.conn_app_title()}</h2>
		<SetupModeTabs mode={setupMode} onModeChange={(mode) => (setupMode = mode)} />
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
						{m.conn_otel_exporter_title()}
					</CardTitle>
					<CardDescription>
						{m.conn_otel_exporter_desc()}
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
						{m.conn_cloudflare_title()}
					</CardTitle>
					<CardDescription>
						{m.conn_cloudflare_desc()}
					</CardDescription>
				</CardHeader>
				<CardContent>
					<div class="space-y-6">
						<div>
							<p class="mb-2 text-sm font-medium">{m.conn_cloudflare_step1_title()}</p>
							<p class="mb-2 text-xs text-muted-foreground">
								{m.conn_cloudflare_step1_desc()}
							</p>
							<CopyableInline value={cloudflareOtelEndpoint} />
						</div>
						<div>
							<p class="mb-2 text-sm font-medium">{m.conn_cloudflare_step2_title()}</p>
							<p class="mb-2 text-xs text-muted-foreground">
								{m.conn_cloudflare_step2_desc()}
							</p>
							<CopyableInline value={cloudflareAuthHeader} secret />
						</div>
						<div>
							<p class="mb-2 text-sm font-medium">{m.conn_cloudflare_step3_title()}</p>
							<p class="mb-2 text-xs text-muted-foreground">
								{m.conn_cloudflare_step3_desc()}
							</p>
							<CopyableCodeBlock code={wranglerConfig} language={javascript} />
						</div>
						<div>
							<p class="mb-2 text-sm font-medium">{m.conn_cloudflare_step4_title()}</p>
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
						{m.conn_framework_integration({
							framework: getFrameworkLabel(projectWithToken.framework)
						})}
					</CardTitle>
					<CardDescription>
						{m.conn_framework_desc()}
					</CardDescription>
				</CardHeader>
				<CardContent>
					<div class="space-y-4">
						<StartVariantTabs variants={startVariants} bind:value={startVariant} />
						<StartConfigFiles files={startConfig} />
						<div>
							{#if startConfig.length > 0}
								<p class="mb-2 text-sm font-medium">{m.conn_start_sdk()}</p>
							{/if}
							<CopyableCodeBlock code={sdkCode} language={highlightLanguage} secret />
						</div>
					</div>
				</CardContent>
			</Card>

			<Card>
				<CardHeader>
					<CardTitle>{m.conn_installation_title()}</CardTitle>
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
					{m.conn_no_project_desc()}
				</p>
				<Button onclick={() => goto(resolve('/setup'))}>{m.setup_setup_projects_title()}</Button>
			</CardContent>
		</Card>
	{/if}
</div>
