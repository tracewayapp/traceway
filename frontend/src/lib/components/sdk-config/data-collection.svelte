<script lang="ts">
	import { onMount } from 'svelte';
	import * as AlertDialog from '$lib/components/ui/alert-dialog';
	import { Button } from '$lib/components/ui/button';
	import { Switch } from '$lib/components/ui/switch';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import { ArrowDown, ArrowUp, Eye, Pencil, Plus, Trash2, Video, X } from '@lucide/svelte';
	import { resolve } from '$app/paths';
	import { toast } from 'svelte-sonner';
	import { api } from '$lib/api';
	import { getErrorMessage, getErrorStatus } from '$lib/utils/errors';
	import { projectsState } from '$lib/state/projects.svelte';
	import SdkConfigRuleDialog from './sdk-config-rule-dialog.svelte';
	import SdkConfigPreviewDialog from './sdk-config-preview-dialog.svelte';
	import SdkCaptureDialog from './sdk-capture-dialog.svelte';
	import * as m from '$lib/paraglide/messages';
	import {
		recordsNativeWireframe,
		sdkPlatform,
		summarizeConditions,
		summarizeSettings,
		triggerIdsOfRules,
		type SdkCapture,
		type SdkConfigRule
	} from './sdk-config';

	let rules = $state<SdkConfigRule[]>([]);
	let captures = $state<SdkCapture[]>([]);
	let loading = $state(true);
	let busy = $state(false);
	let error = $state('');
	let ruleDialogOpen = $state(false);
	let editingRule = $state<SdkConfigRule | null>(null);
	let previewOpen = $state(false);
	let captureOpen = $state(false);
	let deletingRule = $state<SdkConfigRule | null>(null);

	const canWrite = $derived(projectsState.canWriteCurrentProject);
	const platform = $derived(sdkPlatform(projectsState.currentProject?.framework));
	// An app SDK (Flutter, iOS, Android, React Native) polls when the app comes back to the foreground.
	const app = $derived(platform !== 'browser');

	async function load() {
		const projectId = projectsState.currentProjectId;
		if (!projectId) return;
		error = '';
		try {
			const [ruleList, captureList] = await Promise.all([
				api.get('/sdk-config/rules', { projectId }) as Promise<{
					data: SdkConfigRule[];
					heartbeatIntervalSeconds: number;
				}>,
				api.get('/sdk-config/captures', { projectId }) as Promise<{ data: SdkCapture[] }>
			]);
			rules = ruleList.data;
			captures = captureList.data;
		} catch (e) {
			error = getErrorMessage(e) || m.sdk_load_rules_error();
		} finally {
			loading = false;
		}
	}

	onMount(() => {
		void load();
		const timer = setInterval(() => {
			if (!document.hidden && !busy) void load();
		}, 15000);
		return () => clearInterval(timer);
	});

	async function mutate(action: () => Promise<unknown>, success?: string) {
		busy = true;
		error = '';
		try {
			await action();
			if (success) toast.success(success, { position: 'top-center' });
			await load();
		} catch (e) {
			if (getErrorStatus(e) !== 403) error = getErrorMessage(e) || m.sdk_change_failed();
		} finally {
			busy = false;
		}
	}

	function toggle(rule: SdkConfigRule, enabled: boolean) {
		const projectId = projectsState.currentProjectId ?? undefined;
		mutate(() =>
			api.put(
				`/sdk-config/rules/${rule.id}`,
				{ name: rule.name, enabled, conditions: rule.conditions, settings: rule.settings },
				{ projectId }
			)
		);
	}

	function move(index: number, delta: number) {
		const ids = rules.map((r) => r.id);
		const [moved] = ids.splice(index, 1);
		ids.splice(index + delta, 0, moved);
		mutate(() =>
			api.put(
				'/sdk-config/rules/reorder',
				{ ids },
				{ projectId: projectsState.currentProjectId ?? undefined }
			)
		);
	}

	function confirmDelete() {
		const rule = deletingRule;
		if (!rule) return;
		deletingRule = null;
		mutate(
			() =>
				api.delete(`/sdk-config/rules/${rule.id}`, {
					projectId: projectsState.currentProjectId ?? undefined
				}),
			m.sdk_rule_deleted_toast()
		);
	}

	function cancelCapture(capture: SdkCapture) {
		mutate(
			() =>
				api.delete(`/sdk-config/captures/${capture.id}`, {
					projectId: projectsState.currentProjectId ?? undefined
				}),
			m.sdk_capture_cancelled_toast()
		);
	}

	function remaining(expiresAt: string): string {
		const minutes = Math.max(0, Math.round((Date.parse(expiresAt) - Date.now()) / 60_000));
		return minutes >= 120
			? m.sdk_remaining_hours({ hours: Math.round(minutes / 60) })
			: m.sdk_remaining_minutes({ minutes });
	}
</script>

<div class="space-y-6">
	<ErrorAlert {error} />

	{#if loading}
		<div class="flex justify-center py-6"><LoadingCircle /></div>
	{:else}
		<section class="space-y-3">
			<div class="flex items-center justify-between">
				<h3 class="text-sm font-medium">{m.sdk_rules_heading()}</h3>
				<div class="flex gap-2">
					<Button variant="outline" size="sm" onclick={() => (previewOpen = true)}>
						<Eye class="mr-2 h-4 w-4" />
						{m.sdk_preview()}
					</Button>
					{#if canWrite}
						<Button
							variant="success"
							size="sm"
							onclick={() => {
								editingRule = null;
								ruleDialogOpen = true;
							}}
							disabled={busy}
						>
							<Plus class="mr-2 h-4 w-4" />
							{m.sdk_new_rule()}
						</Button>
					{/if}
				</div>
			</div>

			{#if rules.length === 0}
				<p class="rounded-md border border-dashed p-4 text-sm text-muted-foreground">
					{#if platform === 'flutter'}
						{m.sdk_no_rules_flutter()}
					{:else if recordsNativeWireframe(platform)}
						{m.sdk_no_rules_native()}
					{:else}
						{m.sdk_no_rules_browser()}
					{/if}
				</p>
			{:else}
				<ul class="divide-y rounded-md border">
					{#each rules as rule, index (rule.id)}
						<li class="flex items-start gap-3 p-3">
							<Switch
								checked={rule.enabled}
								onCheckedChange={(checked) => toggle(rule, checked)}
								disabled={!canWrite || busy}
								aria-label={m.sdk_enable_rule_aria()}
								class="mt-1"
							/>
							<div class="min-w-0 flex-1">
								<div class="text-sm font-medium" class:text-muted-foreground={!rule.enabled}>
									{rule.name}
								</div>
								<div class="text-xs text-muted-foreground">
									{summarizeConditions(rule.conditions)} → {summarizeSettings(rule.settings)}
								</div>
							</div>
							{#if (rule.settings?.triggers?.length ?? 0) > 0}
								<Button
									variant="outline"
									size="sm"
									class="shrink-0"
									href={resolve(
										`/sessions?projectId=${encodeURIComponent(projectsState.currentProjectId ?? '')}&ruleId=${rule.id}&preset=7d`
									)}
								>
									<Video class="mr-2 h-4 w-4" />
									{m.sdk_sessions()}
								</Button>
							{/if}
							{#if canWrite}
								<div class="flex shrink-0 items-center">
									<Button
										variant="ghost"
										size="icon"
										aria-label={m.sdk_move_up_aria()}
										onclick={() => move(index, -1)}
										disabled={busy || index === 0}
									>
										<ArrowUp class="h-4 w-4" />
									</Button>
									<Button
										variant="ghost"
										size="icon"
										aria-label={m.sdk_move_down_aria()}
										onclick={() => move(index, 1)}
										disabled={busy || index === rules.length - 1}
									>
										<ArrowDown class="h-4 w-4" />
									</Button>
									<Button
										variant="ghost"
										size="icon"
										aria-label={m.sdk_edit_rule_aria()}
										onclick={() => {
											editingRule = rule;
											ruleDialogOpen = true;
										}}
										disabled={busy}
									>
										<Pencil class="h-4 w-4" />
									</Button>
									<Button
										variant="ghost"
										size="icon"
										aria-label={m.sdk_delete_rule_aria()}
										onclick={() => (deletingRule = rule)}
										disabled={busy}
									>
										<Trash2 class="h-4 w-4" />
									</Button>
								</div>
							{/if}
						</li>
					{/each}
				</ul>
			{/if}
		</section>

		<section class="space-y-3">
			<div class="flex items-center justify-between">
				<h3 class="text-sm font-medium">{m.sdk_captures_heading()}</h3>
				{#if canWrite}
					<Button variant="success" size="sm" onclick={() => (captureOpen = true)} disabled={busy}>
						<Plus class="mr-2 h-4 w-4" />
						{m.sdk_new_capture()}
					</Button>
				{/if}
			</div>
			{#if captures.length === 0}
				<p class="text-sm text-muted-foreground">
					{m.sdk_no_captures()}
				</p>
			{:else}
				<ul class="divide-y rounded-md border">
					{#each captures as capture (capture.id)}
						<li class="flex items-center justify-between gap-3 p-3 text-sm">
							<span class="min-w-0 truncate font-mono text-xs">{capture.label}</span>
							<span class="flex shrink-0 items-center gap-2 text-xs text-muted-foreground">
								<span
									title={app
										? m.sdk_capture_status_title_app()
										: m.sdk_capture_status_title_browser()}>{capture.status}</span
								>
								{#if capture.active}{remaining(capture.expiresAt)}{/if}
								{#if canWrite && capture.active}
									<Button
										variant="ghost"
										size="icon"
										aria-label={m.sdk_cancel_capture_aria()}
										onclick={() => cancelCapture(capture)}
										disabled={busy}
									>
										<X class="h-4 w-4" />
									</Button>
								{/if}
							</span>
						</li>
					{/each}
				</ul>
			{/if}
		</section>
	{/if}
</div>

<SdkConfigRuleDialog
	bind:open={ruleDialogOpen}
	rule={editingRule}
	otherTriggerIds={triggerIdsOfRules(rules, editingRule?.id)}
	onSaved={load}
/>
<SdkConfigPreviewDialog bind:open={previewOpen} />
<SdkCaptureDialog bind:open={captureOpen} onCreated={load} />

<AlertDialog.Root
	open={deletingRule !== null}
	onOpenChange={(open) => {
		if (!open) deletingRule = null;
	}}
>
	<AlertDialog.Content class="sm:max-w-md">
		<AlertDialog.Header>
			<AlertDialog.Title>{m.sdk_delete_rule_title()}</AlertDialog.Title>
			<AlertDialog.Description>
				{m.sdk_delete_rule_desc({ name: deletingRule?.name ?? '' })}
			</AlertDialog.Description>
		</AlertDialog.Header>
		<AlertDialog.Footer>
			<AlertDialog.Cancel>{m.sdk_cancel()}</AlertDialog.Cancel>
			<Button variant="destructive" onclick={confirmDelete}>
				<Trash2 class="mr-2 h-4 w-4" />
				{m.sdk_delete_rule_title()}
			</Button>
		</AlertDialog.Footer>
	</AlertDialog.Content>
</AlertDialog.Root>
