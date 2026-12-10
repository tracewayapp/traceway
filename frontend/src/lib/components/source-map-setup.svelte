<script lang="ts">
	import { Button } from '$lib/components/ui/button';
	import { KeyRound, RefreshCw } from '@lucide/svelte';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import * as AlertDialog from '$lib/components/ui/alert-dialog';
	import * as Tabs from '$lib/components/ui/tabs';
	import { toast } from 'svelte-sonner';
	import javascript from 'svelte-highlight/languages/javascript';
	import typescript from 'svelte-highlight/languages/typescript';
	import bash from 'svelte-highlight/languages/bash';
	import CopyButton from '$lib/components/traceway/copy-button.svelte';
	import CopyableCodeBlock from '$lib/components/setup/copyable-code-block.svelte';
	import StartConfigFiles from '$lib/components/setup/start-config-files.svelte';
	import { projectsState, isProjectReadonly } from '$lib/state/projects.svelte';
	import { REPLAY_BLOCK_CLASS } from '$lib/utils/self-monitoring';
	import { normalizeBaseUrl } from '$lib/utils/connection-string';
	import {
		ANDROID_SYMBOL_UPLOAD_COMMAND,
		getAndroidSymbolUploadFiles
	} from '$lib/utils/symbol-upload';
	import * as m from '$lib/paraglide/messages';

	type Bundler = 'vite' | 'rollup' | 'webpack';

	const bundlerConfigs: Record<
		Bundler,
		{
			label: string;
			file: string;
			directory: string;
			language: typeof javascript | typeof typescript;
			code: string;
		}
	> = {
		vite: {
			label: 'Vite',
			file: 'vite.config.ts',
			directory: 'dist/assets',
			language: typescript,
			code: `import { defineConfig } from "vite";
import { tracewayDebugIds } from "@tracewayapp/bundler-plugin/vite";

export default defineConfig({
  build: {
    sourcemap: true,
  },
  plugins: [tracewayDebugIds()],
});`
		},
		rollup: {
			label: 'Rollup',
			file: 'rollup.config.js',
			directory: 'dist',
			language: javascript,
			code: `import { tracewayDebugIds } from "@tracewayapp/bundler-plugin/rollup";

export default {
  output: {
    sourcemap: true,
  },
  plugins: [tracewayDebugIds()],
};`
		},
		webpack: {
			label: 'webpack',
			file: 'webpack.config.js',
			directory: 'dist',
			language: javascript,
			code: `const {
  TracewayDebugIdsWebpackPlugin,
} = require("@tracewayapp/bundler-plugin/webpack");

module.exports = {
  devtool: "source-map",
  plugins: [new TracewayDebugIdsWebpackPlugin()],
};`
		}
	};

	let bundler = $state<Bundler>('vite');
	let generatingToken = $state(false);

	const pluginInstallCommand = 'npm install -D @tracewayapp/bundler-plugin';

	const project = $derived(projectsState.currentProject);
	const instanceUrl = $derived(
		project ? (normalizeBaseUrl(project.backendUrl) ?? project.backendUrl) : ''
	);
	const sourceMapToken = $derived(project?.sourceMapToken ?? null);
	const isReadonly = $derived(isProjectReadonly(project));

	const isFlutter = $derived(project?.framework === 'flutter');
	const isIOS = $derived(project?.framework === 'ios');
	const isAndroid = $derived(project?.framework === 'android');
	const artifactLabel = $derived(
		isFlutter || isIOS || isAndroid
			? m.shell_sourcemap_artifact_debug_symbols()
			: m.shell_sourcemap_artifact_source_maps()
	);

	const showBundlerSetup = $derived(project?.framework !== 'react-native');

	const uploadCommand = $derived(
		project && sourceMapToken
			? `npx @tracewayapp/sourcemap-upload \\
  --url ${instanceUrl} \\
  --token ${sourceMapToken} \\
  --directory ${showBundlerSetup ? bundlerConfigs[bundler].directory : 'dist'}`
			: ''
	);

	const flutterBuildCommand =
		'flutter build apk --release --obfuscate --split-debug-info=build/symbols';

	const flutterUploadCommand = $derived(
		project && sourceMapToken
			? `dart run traceway:upload_symbols \\
  --token ${sourceMapToken} \\
  --url ${instanceUrl}`
			: ''
	);

	const iosBuildCommand =
		'xcodebuild -scheme MyApp -configuration Release \\\n  -archivePath build/MyApp.xcarchive archive';

	const iosUploadCommand = $derived(
		project && sourceMapToken
			? `curl -X POST ${instanceUrl}/api/symbols/upload \\
  -H "Authorization: Bearer ${sourceMapToken}" \\
  -F "files=@build/MyApp.xcarchive/dSYMs/MyApp.app.dSYM/Contents/Resources/DWARF/MyApp"`
			: ''
	);

	// The token goes to local.properties (or the CI environment), never into build.gradle.kts.
	const androidSetupFiles = $derived(
		project && sourceMapToken ? getAndroidSymbolUploadFiles(sourceMapToken, project.backendUrl) : []
	);

	let regenerateDialogOpen = $state(false);

	async function generateToken() {
		generatingToken = true;
		try {
			await projectsState.generateSourceMapToken();
		} finally {
			generatingToken = false;
		}
	}

	async function confirmRegenerate() {
		generatingToken = true;
		try {
			await projectsState.generateSourceMapToken();
			regenerateDialogOpen = false;
			toast.success(m.shell_sourcemap_token_regenerated_toast());
		} finally {
			generatingToken = false;
		}
	}
</script>

{#if sourceMapToken}
	<div class="space-y-6">
		<div>
			<p class="mb-2 text-sm font-medium">{m.shell_sourcemap_upload_token()}</p>
			<div class="flex items-center gap-2">
				<code
					class="flex-1 rounded-md bg-muted px-3 py-2 font-mono text-sm break-all {REPLAY_BLOCK_CLASS}"
					>{sourceMapToken}</code
				>
				<CopyButton text={sourceMapToken ?? ''} />
				<Button
					variant="destructiveOutline"
					size="sm"
					onclick={() => (regenerateDialogOpen = true)}
				>
					<RefreshCw class="mr-2 h-4 w-4" />
					{m.shell_sourcemap_regenerate()}
				</Button>
			</div>
		</div>
		{#if isFlutter}
			<div>
				<p class="mb-2 text-sm font-medium">{m.shell_sourcemap_flutter_step1_title()}</p>
				<CopyableCodeBlock code={flutterBuildCommand} language={bash} />
				<p class="mt-2 text-xs text-muted-foreground">
					{m.shell_sourcemap_flutter_step1_desc()}
				</p>
			</div>
			<div>
				<p class="mb-2 text-sm font-medium">{m.shell_sourcemap_flutter_step2_title()}</p>
				<CopyableCodeBlock code={flutterUploadCommand} language={bash} secret />
				<p class="mt-2 text-xs text-muted-foreground">
					{m.shell_sourcemap_flutter_step2_desc_prefix()}
					<code class="font-mono">TRACEWAY_UPLOAD_TOKEN</code>
					{m.shell_sourcemap_flutter_step2_desc_suffix()}
				</p>
			</div>
		{:else if isIOS}
			<div>
				<p class="mb-2 text-sm font-medium">{m.shell_sourcemap_ios_step1_title()}</p>
				<CopyableCodeBlock code={iosBuildCommand} language={bash} />
				<p class="mt-2 text-xs text-muted-foreground">
					{m.shell_sourcemap_ios_step1_desc()}
				</p>
			</div>
			<div>
				<p class="mb-2 text-sm font-medium">{m.shell_sourcemap_ios_step2_title()}</p>
				<CopyableCodeBlock code={iosUploadCommand} language={bash} secret />
				<p class="mt-2 text-xs text-muted-foreground">
					{m.shell_sourcemap_ios_step2_desc()}
				</p>
			</div>
		{:else if isAndroid}
			<div>
				<p class="mb-2 text-sm font-medium">{m.shell_sourcemap_android_step1_title()}</p>
				<div class="space-y-4">
					<StartConfigFiles files={androidSetupFiles} />
				</div>
				<p class="mt-2 text-xs text-muted-foreground">
					{m.shell_sourcemap_android_step1_desc()}
				</p>
			</div>
			<div>
				<p class="mb-2 text-sm font-medium">{m.shell_sourcemap_android_step2_title()}</p>
				<CopyableCodeBlock code={ANDROID_SYMBOL_UPLOAD_COMMAND} language={bash} />
				<p class="mt-2 text-xs text-muted-foreground">
					{m.shell_sourcemap_android_step2_desc_part1()}
					<code class="font-mono">mapping.txt</code>{m.shell_sourcemap_android_step2_desc_part2()}
					<code class="font-mono">versionCode</code>
					{m.shell_or()}
					<code class="font-mono">versionName</code>
					{m.shell_sourcemap_android_step2_desc_part3()}
				</p>
			</div>
		{:else}
			{#if showBundlerSetup}
				<div>
					<p class="mb-2 text-sm font-medium">{m.shell_sourcemap_bundler_step1_title()}</p>
					<CopyableCodeBlock code={pluginInstallCommand} language={bash} />
				</div>
				<div>
					<p class="mb-2 text-sm font-medium">{m.shell_sourcemap_bundler_step2_title()}</p>
					<Tabs.Root
						value={bundler}
						onValueChange={(v) => {
							if (v) bundler = v as Bundler;
						}}
					>
						<Tabs.List class="mb-2">
							{#each Object.entries(bundlerConfigs) as [value, config] (value)}
								<Tabs.Trigger {value}>{config.label}</Tabs.Trigger>
							{/each}
						</Tabs.List>
					</Tabs.Root>
					<p class="mb-2 font-mono text-xs text-muted-foreground">
						{bundlerConfigs[bundler].file}
					</p>
					<CopyableCodeBlock
						code={bundlerConfigs[bundler].code}
						language={bundlerConfigs[bundler].language}
					/>
				</div>
			{/if}
			<div>
				<p class="mb-2 text-sm font-medium">
					{showBundlerSetup ? m.shell_sourcemap_bundler_step3_title() : m.shell_sourcemap_usage()}
				</p>
				<CopyableCodeBlock code={uploadCommand} language={bash} secret />
			</div>
		{/if}
	</div>
{:else if isReadonly}
	<p class="text-sm text-muted-foreground">
		{m.shell_sourcemap_readonly_notice({ artifact: artifactLabel })}
	</p>
{:else}
	<div class="flex items-center justify-between gap-4">
		{#if isFlutter}
			<p class="text-sm text-muted-foreground">
				{m.shell_sourcemap_flutter_intro_part1()}<code
					class="rounded bg-muted px-1 py-0.5 font-mono text-xs">--obfuscate</code
				>{m.shell_sourcemap_flutter_intro_part2()}
				<code class="rounded bg-muted px-1 py-0.5 font-mono text-xs">.symbols</code>
				{m.shell_sourcemap_flutter_intro_part3()}
				<a
					href="https://docs.tracewayapp.com/client/flutter"
					target="_blank"
					rel="noopener noreferrer"
					class="underline hover:text-foreground">{m.shell_sourcemap_flutter_docs()}</a
				>
			</p>
		{:else if isIOS}
			<p class="text-sm text-muted-foreground">
				{m.shell_sourcemap_ios_intro_part1()}
				<code class="rounded bg-muted px-1 py-0.5 font-mono text-xs">.dSYM</code>
				{m.shell_sourcemap_ios_intro_part2()}
				<a
					href="https://docs.tracewayapp.com/client/ios"
					target="_blank"
					rel="noopener noreferrer"
					class="underline hover:text-foreground">{m.shell_sourcemap_ios_docs()}</a
				>
			</p>
		{:else if isAndroid}
			<p class="text-sm text-muted-foreground">
				{m.shell_sourcemap_android_intro_part1()}
				<code class="rounded bg-muted px-1 py-0.5 font-mono text-xs">mapping.txt</code>
				{m.shell_sourcemap_android_intro_part2()}
				<a
					href="https://docs.tracewayapp.com/symbolicator/android"
					target="_blank"
					rel="noopener noreferrer"
					class="underline hover:text-foreground">{m.shell_sourcemap_android_docs()}</a
				>
			</p>
		{:else}
			<p class="text-sm text-muted-foreground">
				{m.shell_sourcemap_generate_intro({ artifact: artifactLabel })}
			</p>
		{/if}
		<Button variant="outline" size="sm" onclick={generateToken} disabled={generatingToken}>
			{#if generatingToken}
				<LoadingCircle class="mr-2 h-4 w-4" />
				{m.shell_sourcemap_generating()}
			{:else}
				<KeyRound class="mr-2 h-4 w-4" />
				{m.shell_sourcemap_generate_token()}
			{/if}
		</Button>
	</div>
{/if}

<AlertDialog.Root bind:open={regenerateDialogOpen}>
	<AlertDialog.Content interactOutsideBehavior="close">
		<AlertDialog.Header>
			<AlertDialog.Title>{m.shell_sourcemap_regenerate_title()}</AlertDialog.Title>
			<AlertDialog.Description>
				{m.shell_sourcemap_regenerate_desc()}
			</AlertDialog.Description>
		</AlertDialog.Header>

		<div class="rounded-md border border-destructive/30 bg-destructive/10 px-3 py-2">
			<p class="text-sm">
				<span class="font-semibold text-destructive">{m.shell_warning_prefix()}</span>
				<span class="text-destructive/90">{m.shell_sourcemap_regenerate_warning()}</span>
			</p>
		</div>

		<AlertDialog.Footer class="sm:justify-between">
			<Button
				variant="outline"
				onclick={() => (regenerateDialogOpen = false)}
				disabled={generatingToken}
			>
				{m.shell_cancel()}
			</Button>
			<Button variant="destructive" onclick={confirmRegenerate} disabled={generatingToken}>
				{generatingToken ? m.shell_sourcemap_regenerating() : m.shell_sourcemap_regenerate_token()}
			</Button>
		</AlertDialog.Footer>
	</AlertDialog.Content>
</AlertDialog.Root>
