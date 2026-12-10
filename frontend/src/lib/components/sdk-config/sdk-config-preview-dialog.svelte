<script lang="ts">
	import * as AlertDialog from '$lib/components/ui/alert-dialog';
	import { Button } from '$lib/components/ui/button';
	import { Input } from '$lib/components/ui/input';
	import { Label } from '$lib/components/ui/label';
	import { CodeEditor } from '$lib/components/ui/code-editor';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import { Eye } from '@lucide/svelte';
	import { api } from '$lib/api';
	import { getErrorMessage } from '$lib/utils/errors';
	import { projectsState } from '$lib/state/projects.svelte';
	import { sdkPlatform } from './sdk-config';
	import * as m from '$lib/paraglide/messages';

	interface Props {
		open: boolean;
	}

	let { open = $bindable() }: Props = $props();

	interface PreviewResult {
		settings: Record<string, unknown>;
		configHash: string;
		matchedRules: Array<{ id: number; name: string }>;
		matchedCaptures: string[];
		heartbeatIntervalSeconds: number;
	}

	const platform = $derived(sdkPlatform(projectsState.currentProject?.framework));
	let attributesText = $state(
		{
			flutter: 'service.version=2.4.0\ndevice.form_factor=phone\nuser.id=',
			ios: 'service.version=2.4.0\nos.name=ios\nuser.id=',
			android: 'service.version=2.4.0\nos.name=android\nuser.id=',
			'react-native': 'service.version=2.4.0\nos.name=android\nuser.id=',
			browser: 'service.version=2.4.0\nbrowser.name=Chrome\nuser.id='
		}[sdkPlatform(projectsState.currentProject?.framework)]
	);
	let instanceUid = $state('');
	let result = $state<PreviewResult | null>(null);
	let resultJson = $state('');
	let loading = $state(false);
	let dialogError = $state('');

	$effect(() => {
		if (open) {
			result = null;
			dialogError = '';
		}
	});

	function parseAttributes(): Record<string, string> {
		const attributes: Record<string, string> = {};
		for (const line of attributesText.split('\n')) {
			const index = line.indexOf('=');
			if (index <= 0) continue;
			const key = line.slice(0, index).trim();
			const value = line.slice(index + 1).trim();
			if (key && value) attributes[key] = value;
		}
		return attributes;
	}

	async function preview() {
		const projectId = projectsState.currentProjectId;
		if (!projectId) return;
		loading = true;
		dialogError = '';
		try {
			result = (await api.post(
				'/sdk-config/preview',
				{ attributes: parseAttributes(), instanceUid: instanceUid.trim() || undefined },
				{ projectId }
			)) as PreviewResult;
			resultJson = JSON.stringify(result.settings, null, 2);
		} catch (e) {
			dialogError = getErrorMessage(e) || m.sdk_preview_error();
		} finally {
			loading = false;
		}
	}
</script>

<AlertDialog.Root bind:open>
	<AlertDialog.Content class="max-h-[90vh] overflow-y-auto sm:max-w-xl">
		<AlertDialog.Header>
			<AlertDialog.Title>{m.sdk_preview_title()}</AlertDialog.Title>
			<AlertDialog.Description>
				{m.sdk_preview_desc()}
			</AlertDialog.Description>
		</AlertDialog.Header>

		<div class="space-y-4">
			<ErrorAlert error={dialogError} />
			<div class="space-y-2">
				<Label for="sdk-preview-attributes">{m.sdk_preview_attributes_label()}</Label>
				<textarea
					id="sdk-preview-attributes"
					class="min-h-28 w-full rounded-md border bg-transparent px-3 py-2 font-mono text-sm"
					bind:value={attributesText}
				></textarea>
			</div>
			<div class="space-y-2">
				<Label for="sdk-preview-instance">{m.sdk_preview_instance_label()}</Label>
				<Input
					id="sdk-preview-instance"
					placeholder={m.sdk_preview_instance_placeholder()}
					bind:value={instanceUid}
				/>
			</div>

			{#if result}
				<div class="space-y-2 text-sm">
					<div>
						<span class="text-muted-foreground">{m.sdk_preview_matched_rules()}</span>
						{result.matchedRules.length > 0
							? result.matchedRules.map((r) => r.name).join(', ')
							: m.sdk_preview_no_matched_rules()}
					</div>
					{#if result.matchedCaptures.length > 0}
						<div>
							<span class="text-muted-foreground">{m.sdk_preview_active_captures()}</span>
							{result.matchedCaptures.length}
						</div>
					{/if}
					<div class="text-muted-foreground">
						{platform !== 'browser'
							? m.sdk_preview_polls_app({
									minutes: Math.round(result.heartbeatIntervalSeconds / 60)
								})
							: m.sdk_preview_polls_browser({
									minutes: Math.round(result.heartbeatIntervalSeconds / 60)
								})}
					</div>
					<CodeEditor value={resultJson} readOnly minHeight="160px" />
				</div>
			{/if}
		</div>

		<AlertDialog.Footer>
			<AlertDialog.Cancel>{m.sdk_close()}</AlertDialog.Cancel>
			<Button onclick={preview} disabled={loading}>
				<Eye class="mr-2 h-4 w-4" />
				{loading ? m.sdk_previewing() : m.sdk_preview()}
			</Button>
		</AlertDialog.Footer>
	</AlertDialog.Content>
</AlertDialog.Root>
