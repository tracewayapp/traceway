<script lang="ts">
	import { getErrorMessage, getErrorStatus } from '$lib/utils/errors';
	import { api } from '$lib/api';
	import * as AlertDialog from '$lib/components/ui/alert-dialog';
	import * as Table from '$lib/components/ui/table';
	import { TracewayTableHeader } from '$lib/components/ui/traceway-table-header';
	import EmptyState from '$lib/components/traceway/empty-state.svelte';
	import TableContainer from '$lib/components/traceway/table-container.svelte';
	import StatusPill from '$lib/components/traceway/status-pill.svelte';
	import ConfirmDeleteDialog from '$lib/components/traceway/confirm-delete-dialog.svelte';
	import { Button } from '$lib/components/ui/button';
	import { Input } from '$lib/components/ui/input';
	import { Label } from '$lib/components/ui/label';
	import { Checkbox } from '$lib/components/ui/checkbox';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import { LoadingCircle } from '$lib/components/ui/loading-circle';
	import { projectsState } from '$lib/state/projects.svelte';
	import { authState } from '$lib/state/auth.svelte';
	import type { SyntheticCheck } from '$lib/state/monitors.svelte';
	import { Check, ExternalLink, Globe, ImageUp, Pencil, Plus, Siren, Trash2 } from '@lucide/svelte';
	import { toast } from 'svelte-sonner';
	import { goto } from '$app/navigation';
	import { resolve } from '$app/paths';
	import * as m from '$lib/paraglide/messages';

	interface StatusPage {
		id: number;
		organizationId: number;
		slug: string;
		name: string;
		isPublic: boolean;
		checkIds: number[];
		description: string;
		logoKey: string;
		customDomain: string;
	}

	const pageProjectId = projectsState.currentProjectId;
	const pageProject = $derived(projectsState.findProject(pageProjectId));

	const organizationId = $derived(pageProject?.organizationId ?? null);

	let pages = $state<StatusPage[]>([]);
	let checks = $state<SyntheticCheck[]>([]);
	let loading = $state(true);

	let dialogOpen = $state(false);
	let editing = $state<StatusPage | null>(null);
	let saving = $state(false);
	let dialogError = $state('');
	let pageName = $state('');
	let pageSlug = $state('');
	let pagePublic = $state(true);
	let pageDescription = $state('');
	let pageCustomDomain = $state('');
	let selectedCheckIds = $state<number[]>([]);
	let logoFile = $state<File | null>(null);
	let logoInput = $state<HTMLInputElement | null>(null);

	let deleteTarget = $state<StatusPage | null>(null);
	let deleting = $state(false);

	function openIncidents(page: StatusPage) {
		goto(resolve(`/monitors/status-pages/${page.id}/incidents`));
	}

	async function loadAll() {
		if (!organizationId) return;
		loading = true;
		try {
			const [pagesResponse, checksResponse] = await Promise.all([
				api.get(`/organizations/${organizationId}/status-pages`, { skipProjectId: true }),
				api.get('/synthetics/checks', { projectId: pageProjectId ?? undefined })
			]);
			pages = pagesResponse.statusPages || [];
			checks = checksResponse.checks || [];
		} catch (e) {
			console.error('Failed to load status pages:', e);
		} finally {
			loading = false;
		}
	}

	$effect(() => {
		if (organizationId) {
			loadAll();
		}
	});

	export function openCreate() {
		editing = null;
		pageName = '';
		pageSlug = '';
		pagePublic = true;
		pageDescription = '';
		pageCustomDomain = '';
		selectedCheckIds = [];
		logoFile = null;
		dialogError = '';
		dialogOpen = true;
	}

	function openEdit(page: StatusPage) {
		editing = page;
		pageName = page.name;
		pageSlug = page.slug;
		pagePublic = page.isPublic;
		pageDescription = page.description || '';
		pageCustomDomain = page.customDomain || '';
		selectedCheckIds = [...(page.checkIds || [])];
		logoFile = null;
		dialogError = '';
		dialogOpen = true;
	}

	function toggleCheck(checkId: number, checked: boolean) {
		if (checked) {
			selectedCheckIds = [...selectedCheckIds, checkId];
		} else {
			selectedCheckIds = selectedCheckIds.filter((id) => id !== checkId);
		}
	}

	async function uploadLogo(pageId: number) {
		if (!logoFile) return;
		const body = await logoFile.arrayBuffer();
		const response = await fetch(
			`/api/organizations/${organizationId}/status-pages/${pageId}/logo`,
			{
				method: 'POST',
				headers: { Authorization: `Bearer ${authState.token}` },
				body
			}
		);
		if (!response.ok) {
			const data = await response.json().catch(() => ({}));
			throw new Error(data.error || m.status_logo_upload_error());
		}
	}

	async function savePage() {
		saving = true;
		dialogError = '';
		try {
			const payload = {
				name: pageName.trim(),
				slug: pageSlug.trim().toLowerCase(),
				isPublic: pagePublic,
				checkIds: selectedCheckIds,
				description: pageDescription.trim(),
				customDomain: pageCustomDomain.trim().toLowerCase()
			};
			let savedId: number;
			if (editing) {
				const response = await api.put(
					`/organizations/${organizationId}/status-pages/${editing.id}`,
					payload,
					{ skipProjectId: true }
				);
				savedId = response.id;
			} else {
				const response = await api.post(`/organizations/${organizationId}/status-pages`, payload, {
					skipProjectId: true
				});
				savedId = response.id;
			}
			if (logoFile) {
				await uploadLogo(savedId);
			}
			toast.success(editing ? m.status_toast_updated() : m.status_toast_created(), {
				position: 'top-center'
			});
			dialogOpen = false;
			loadAll();
		} catch (e) {
			dialogError = e instanceof Error ? getErrorMessage(e) : m.status_save_error();
		} finally {
			saving = false;
		}
	}

	async function deletePage() {
		if (!deleteTarget) return;
		deleting = true;
		try {
			await api.delete(`/organizations/${organizationId}/status-pages/${deleteTarget.id}`, {
				skipProjectId: true
			});
			toast.success(m.status_toast_deleted());
			deleteTarget = null;
			loadAll();
		} catch (e) {
			if (getErrorStatus(e) !== 403) {
				toast.error(getErrorMessage(e) || m.status_delete_error());
			}
		} finally {
			deleting = false;
		}
	}
</script>

{#if loading}
	<div class="flex h-48 items-center justify-center">
		<LoadingCircle size="xlg" />
	</div>
{:else if pages.length === 0}
	<EmptyState
		message={m.status_empty_message()}
		actionLabel={m.status_empty_action()}
		onAction={openCreate}
	/>
{:else}
	<TableContainer>
		<Table.Root>
			<Table.Header>
				<Table.Row>
					<TracewayTableHeader label={m.monitors_col_name()} />
					<TracewayTableHeader label={m.status_col_public_url()} class="w-[220px]" />
					<TracewayTableHeader label={m.status_col_custom_domain()} class="w-[200px]" />
					<TracewayTableHeader label={m.monitors_page_title()} class="w-[100px]" />
					<TracewayTableHeader label={m.status_col_visibility()} class="w-[110px]" />
					<TracewayTableHeader label="" align="right" class="w-[160px]" />
				</Table.Row>
			</Table.Header>
			<Table.Body>
				{#each pages as page, __index (__index)}
					<Table.Row class="group">
						<Table.Cell class="font-medium">
							{page.name}
							{#if page.description}
								<div class="mt-0.5 text-xs font-normal text-muted-foreground">
									{page.description}
								</div>
							{/if}
						</Table.Cell>
						<Table.Cell>
							<a
								class="inline-flex items-center gap-1 font-mono text-xs text-primary underline-offset-2 hover:underline"
								href={resolve(`/status/${page.slug}`)}
								target="_blank"
								rel="noopener"
							>
								/status/{page.slug}
								<ExternalLink class="h-3 w-3" />
							</a>
						</Table.Cell>
						<Table.Cell class="font-mono text-xs text-muted-foreground">
							{page.customDomain || '—'}
						</Table.Cell>
						<Table.Cell class="text-sm text-muted-foreground tabular-nums">
							{(page.checkIds || []).length}
						</Table.Cell>
						<Table.Cell>
							{#if page.isPublic}
								<StatusPill tone="success">
									<Globe class="h-3 w-3" />
									{m.status_visibility_public()}
								</StatusPill>
							{:else}
								<StatusPill tone="neutral" label={m.status_visibility_private()} />
							{/if}
						</Table.Cell>
						<Table.Cell class="text-right">
							<div class="flex justify-end gap-1">
								<Button
									variant="ghost"
									size="icon-sm"
									onclick={() => openIncidents(page)}
									title={m.monitors_incidents_title()}
								>
									<Siren class="h-4 w-4" />
								</Button>
								<Button
									variant="ghost"
									size="icon-sm"
									onclick={() => openEdit(page)}
									title={m.monitors_detail_edit()}
								>
									<Pencil class="h-4 w-4" />
								</Button>
								<Button
									variant="ghost"
									size="icon-sm"
									onclick={() => (deleteTarget = page)}
									title={m.monitors_detail_delete()}
								>
									<Trash2 class="h-4 w-4" />
								</Button>
							</div>
						</Table.Cell>
					</Table.Row>
				{/each}
			</Table.Body>
		</Table.Root>
	</TableContainer>
{/if}

<AlertDialog.Root open={dialogOpen} onOpenChange={(v) => (dialogOpen = v)}>
	<AlertDialog.Content
		class="max-h-[90vh] overflow-y-auto sm:max-w-xl"
		interactOutsideBehavior={saving ? 'ignore' : 'close'}
	>
		<AlertDialog.Header>
			<AlertDialog.Title
				>{editing
					? m.status_dialog_edit_title()
					: m.monitors_action_new_status_page()}</AlertDialog.Title
			>
			<AlertDialog.Description>
				{m.status_dialog_desc()}
			</AlertDialog.Description>
		</AlertDialog.Header>

		<form
			onsubmit={(e) => {
				e.preventDefault();
				savePage();
			}}
			class="space-y-4"
		>
			<ErrorAlert error={dialogError} />
			<div class="grid grid-cols-2 gap-4">
				<div class="space-y-2">
					<Label for="status-page-name">{m.monitors_pm_field_title()}</Label>
					<Input
						id="status-page-name"
						bind:value={pageName}
						placeholder={m.status_field_title_placeholder()}
						disabled={saving}
					/>
				</div>
				<div class="space-y-2">
					<Label for="status-page-slug">{m.status_field_slug()}</Label>
					<div class="flex items-center gap-2">
						<span class="text-sm text-muted-foreground">/status/</span>
						<Input
							id="status-page-slug"
							bind:value={pageSlug}
							placeholder="acme"
							class="flex-1"
							disabled={saving}
						/>
					</div>
				</div>
			</div>
			<div class="space-y-2">
				<Label for="status-page-description">{m.status_field_description()}</Label>
				<Input
					id="status-page-description"
					bind:value={pageDescription}
					placeholder={m.status_field_description_placeholder()}
					disabled={saving}
				/>
			</div>
			<div class="space-y-2">
				<Label>{m.status_field_logo()}</Label>
				<div class="flex items-center gap-3">
					{#if editing?.logoKey && !logoFile && editing.isPublic}
						<!-- The preview uses the public logo route, which 404s for
						     private pages, so it only renders for public ones. -->
						<img
							src={`/api/status/${editing.slug}/logo`}
							alt={m.status_logo_alt()}
							class="h-9 w-9 rounded border object-contain"
						/>
					{/if}
					<input
						bind:this={logoInput}
						type="file"
						accept="image/png,image/jpeg"
						class="hidden"
						onchange={(e) => (logoFile = (e.currentTarget as HTMLInputElement).files?.[0] ?? null)}
					/>
					<Button
						variant="outline"
						size="sm"
						type="button"
						onclick={() => logoInput?.click()}
						disabled={saving}
					>
						<ImageUp class="mr-2 h-4 w-4" />
						{logoFile
							? logoFile.name
							: editing?.logoKey
								? m.status_logo_replace()
								: m.status_logo_upload()}
					</Button>
				</div>
			</div>
			<div class="space-y-2">
				<Label for="status-page-domain">{m.status_field_custom_domain()}</Label>
				<Input
					id="status-page-domain"
					bind:value={pageCustomDomain}
					placeholder="status.acme.com"
					class="font-mono text-sm"
					disabled={saving}
				/>
				<p class="text-xs text-muted-foreground">
					{m.status_custom_domain_hint()}
				</p>
			</div>
			<label class="flex cursor-pointer items-center gap-2 text-sm">
				<Checkbox
					checked={pagePublic}
					onCheckedChange={(checked) => (pagePublic = checked === true)}
					disabled={saving}
				/>
				{m.status_field_publicly_accessible()}
			</label>
			<div class="space-y-2">
				<Label>{m.status_field_monitors()}</Label>
				{#if checks.length === 0}
					<p class="text-sm text-muted-foreground">{m.status_field_monitors_empty()}</p>
				{:else}
					<div class="max-h-48 space-y-1 overflow-y-auto rounded-md border p-2">
						{#each checks as check, __index (__index)}
							<label
								class="flex cursor-pointer items-center gap-2 rounded p-1.5 text-sm hover:bg-muted/50"
							>
								<Checkbox
									checked={selectedCheckIds.includes(check.id)}
									onCheckedChange={(checked) => toggleCheck(check.id, checked === true)}
									disabled={saving}
								/>
								{check.name}
								<span class="font-mono text-xs text-muted-foreground uppercase"
									>{check.checkType}</span
								>
							</label>
						{/each}
					</div>
					{#if editing}
						<p class="text-xs text-muted-foreground">
							{m.status_field_monitors_other_projects_hint()}
						</p>
					{/if}
				{/if}
			</div>
		</form>

		<AlertDialog.Footer>
			<AlertDialog.Cancel disabled={saving}>{m.monitors_action_cancel()}</AlertDialog.Cancel>
			<Button variant={editing ? 'default' : 'success'} onclick={savePage} disabled={saving}>
				{#if editing}
					<Check class="mr-2 h-4 w-4" />
					{saving ? m.monitors_action_updating() : m.status_action_update()}
				{:else}
					<Plus class="mr-2 h-4 w-4" />
					{saving ? m.monitors_action_creating() : m.monitors_action_new_status_page()}
				{/if}
			</Button>
		</AlertDialog.Footer>
	</AlertDialog.Content>
</AlertDialog.Root>

<ConfirmDeleteDialog
	bind:open={() => deleteTarget !== null, (v) => !v && (deleteTarget = null)}
	entity={m.status_entity_status_page()}
	description={m.status_delete_confirm_desc({
		name: deleteTarget?.name ?? '',
		slug: deleteTarget?.slug ?? ''
	})}
	loading={deleting}
	onConfirm={deletePage}
/>
