<script lang="ts">
	import { resolveHref } from '$lib/utils/links';
	import * as AlertDialog from '$lib/components/ui/alert-dialog';
	import { Button } from '$lib/components/ui/button';
	import { Input } from '$lib/components/ui/input';
	import { Label } from '$lib/components/ui/label';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import * as Select from '$lib/components/ui/select';
	import { Plus, Check, Trash2 } from '@lucide/svelte';
	import { toast } from 'svelte-sonner';
	import { api } from '$lib/api';
	import { projectsState } from '$lib/state/projects.svelte';
	import type { NotificationChannelConfig } from '$lib/types/notifications';
	import { REPLAY_BLOCK_CLASS } from '$lib/utils/self-monitoring';
	import * as m from '$lib/paraglide/messages';

	interface NotificationChannel {
		id: number;
		projectId: string;
		name: string;
		channelType: string;
		config: NotificationChannelConfig;
		enabled: boolean;
		createdAt: string;
	}

	const projectId = projectsState.currentProjectId ?? undefined;

	interface Props {
		open: boolean;
		channel: NotificationChannel | null;
		onSaved: () => void;
	}

	let { open = $bindable(), channel, onSaved }: Props = $props();

	let name = $state('');
	let channelType = $state('email');
	let loading = $state(false);
	let error = $state('');

	let emailRecipients = $state<string[]>(['']);
	let webhookUrl = $state('');
	let webhookMethod = $state('POST');
	let webhookSecret = $state('');
	let webhookHeaders = $state<{ key: string; value: string }[]>([]);
	let slackWebhookUrl = $state('');
	let slackChannel = $state('');
	let slackUsername = $state('');
	let githubToken = $state('');
	let githubOwner = $state('');
	let githubRepo = $state('');
	let githubLabels = $state('');
	let pushoverUserKey = $state('');
	let pushoverAppToken = $state('');
	let pushoverDevice = $state('');
	let pushoverPriority = $state('0');
	let pushoverRetry = $state(30);
	let pushoverExpire = $state(3600);
	let pushoverCallback = $state('');
	let pushoverSound = $state('');
	let pushoverHtml = $state(false);
	let pushoverTtl = $state(0);
	let telegramBotToken = $state('');
	let telegramChatId = $state('');
	let escalationPolicyId = $state<number | null>(null);
	let escalationPolicies = $state<{ id: number; name: string }[]>([]);
	let escalationPoliciesLoaded = $state(false);

	const isEditing = $derived(channel !== null);

	const channelTypeOptions = $derived([
		{ value: 'email', label: m.notif_channel_type_email() },
		{ value: 'webhook', label: m.notif_channel_type_webhook() },
		{ value: 'slack', label: m.notif_channel_type_slack() },
		{ value: 'github', label: m.notif_channel_type_github() },
		{ value: 'pushover', label: m.notif_channel_type_pushover() },
		{ value: 'telegram', label: m.notif_channel_type_telegram() },
		{ value: 'escalation', label: m.notif_channel_type_escalation() }
	]);

	async function loadEscalationPolicies() {
		try {
			const res = await api.get('/escalation-policies', {
				projectId
			});
			escalationPolicies = res.policies || [];
		} catch {
			escalationPolicies = [];
		} finally {
			escalationPoliciesLoaded = true;
		}
	}

	$effect(() => {
		if (open && channelType === 'escalation' && !escalationPoliciesLoaded) {
			loadEscalationPolicies();
		}
	});

	function resetForm() {
		name = '';
		channelType = 'email';
		error = '';
		emailRecipients = [''];
		webhookUrl = '';
		webhookMethod = 'POST';
		webhookSecret = '';
		webhookHeaders = [];
		slackWebhookUrl = '';
		slackChannel = '';
		slackUsername = '';
		githubToken = '';
		githubOwner = '';
		githubRepo = '';
		githubLabels = '';
		pushoverUserKey = '';
		pushoverAppToken = '';
		pushoverDevice = '';
		pushoverPriority = '0';
		pushoverRetry = 30;
		pushoverExpire = 3600;
		pushoverCallback = '';
		pushoverSound = '';
		pushoverHtml = false;
		pushoverTtl = 0;
		telegramBotToken = '';
		telegramChatId = '';
		escalationPolicyId = null;
		escalationPoliciesLoaded = false;
	}

	function populateFromChannel(ch: NotificationChannel) {
		name = ch.name;
		channelType = ch.channelType;
		const config = ch.config || {};

		if (ch.channelType === 'email') {
			emailRecipients = config.recipients?.length ? [...config.recipients] : [''];
		} else if (ch.channelType === 'webhook') {
			webhookUrl = config.url || '';
			webhookMethod = config.method || 'POST';
			webhookSecret = config.secret || '';
			webhookHeaders = config.headers
				? Object.entries(config.headers).map(([key, value]) => ({
						key,
						value: value as string
					}))
				: [];
		} else if (ch.channelType === 'slack') {
			slackWebhookUrl = config.webhookUrl || '';
			slackChannel = config.channel || '';
			slackUsername = config.username || '';
		} else if (ch.channelType === 'github') {
			githubToken = config.token || '';
			githubOwner = config.owner || '';
			githubRepo = config.repo || '';
			githubLabels = (config.labels || []).join(', ');
		} else if (ch.channelType === 'pushover') {
			pushoverUserKey = config.userKey || '';
			pushoverAppToken = config.appToken || '';
			pushoverDevice = config.device || '';
			pushoverPriority = String(config.priority ?? 0);
			pushoverRetry = config.retry ?? 30;
			pushoverExpire = config.expire ?? 3600;
			pushoverCallback = config.callback || '';
			pushoverSound = config.sound || '';
			pushoverHtml = config.html ?? false;
			pushoverTtl = config.ttl ?? 0;
		} else if (ch.channelType === 'telegram') {
			telegramBotToken = config.botToken || '';
			telegramChatId = config.chatId || '';
		} else if (ch.channelType === 'escalation') {
			escalationPolicyId = config.policyId ?? null;
		}
	}

	function buildConfig(): NotificationChannelConfig {
		if (channelType === 'email') {
			return { recipients: emailRecipients.filter((e) => e.trim() !== '') };
		} else if (channelType === 'webhook') {
			const config: NotificationChannelConfig = { url: webhookUrl };
			if (webhookMethod !== 'POST') config.method = webhookMethod;
			if (webhookSecret) config.secret = webhookSecret;
			const headers: Record<string, string> = {};
			for (const h of webhookHeaders) {
				if (h.key.trim()) headers[h.key.trim()] = h.value;
			}
			if (Object.keys(headers).length > 0) config.headers = headers;
			return config;
		} else if (channelType === 'slack') {
			const config: NotificationChannelConfig = { webhookUrl: slackWebhookUrl };
			if (slackChannel) config.channel = slackChannel;
			if (slackUsername) config.username = slackUsername;
			return config;
		} else if (channelType === 'github') {
			const config: NotificationChannelConfig = {
				token: githubToken,
				owner: githubOwner,
				repo: githubRepo
			};
			const labels = githubLabels
				.split(',')
				.map((l) => l.trim())
				.filter((l) => l);
			if (labels.length > 0) config.labels = labels;
			return config;
		} else if (channelType === 'pushover') {
			const config: NotificationChannelConfig = {
				userKey: pushoverUserKey,
				appToken: pushoverAppToken
			};
			if (pushoverDevice) config.device = pushoverDevice;
			if (pushoverPriority !== '0') config.priority = Number(pushoverPriority);
			if (pushoverPriority === '2') {
				config.retry = Number(pushoverRetry);
				config.expire = Number(pushoverExpire);
				if (pushoverCallback) config.callback = pushoverCallback;
			}
			if (pushoverSound) config.sound = pushoverSound;
			if (pushoverHtml) config.html = pushoverHtml;
			if (Number(pushoverTtl) > 0) config.ttl = Number(pushoverTtl);
			return config;
		} else if (channelType === 'telegram') {
			return {
				botToken: telegramBotToken,
				chatId: telegramChatId
			};
		} else if (channelType === 'escalation') {
			return { policyId: escalationPolicyId };
		}
		return {};
	}

	function addEmailRecipient() {
		emailRecipients = [...emailRecipients, ''];
	}

	function removeEmailRecipient(index: number) {
		emailRecipients = emailRecipients.filter((_, i) => i !== index);
		if (emailRecipients.length === 0) emailRecipients = [''];
	}

	function addWebhookHeader() {
		webhookHeaders = [...webhookHeaders, { key: '', value: '' }];
	}

	function removeWebhookHeader(index: number) {
		webhookHeaders = webhookHeaders.filter((_, i) => i !== index);
	}

	async function handleSubmit() {
		loading = true;
		error = '';

		try {
			const body = {
				name,
				channelType,
				config: buildConfig()
			};

			if (isEditing) {
				await api.put(`/notification-channels/${channel!.id}`, body, {
					projectId
				});
				toast.success(m.notif_channel_toast_updated(), { position: 'top-center' });
			} else {
				await api.post('/notification-channels', body, {
					projectId
				});
				toast.success(m.notif_channel_toast_created(), { position: 'top-center' });
			}
			onSaved();
		} catch (e: unknown) {
			error = e instanceof Error ? e.message : m.notif_channel_save_error();
		} finally {
			loading = false;
		}
	}

	function handleOpenChange(isOpen: boolean) {
		if (!isOpen) {
			resetForm();
		} else if (channel) {
			populateFromChannel(channel);
		} else {
			resetForm();
		}
		open = isOpen;
	}

	$effect(() => {
		if (open && channel) {
			populateFromChannel(channel);
		} else if (open && !channel) {
			resetForm();
		}
	});
</script>

<AlertDialog.Root {open} onOpenChange={handleOpenChange}>
	<AlertDialog.Content class="max-h-[90vh] max-w-md overflow-y-auto">
		<AlertDialog.Header>
			<AlertDialog.Title
				>{isEditing
					? m.notif_channel_edit_title()
					: m.notif_action_new_channel()}</AlertDialog.Title
			>
			<AlertDialog.Description>
				{isEditing ? m.notif_channel_edit_desc() : m.notif_channel_new_desc()}
			</AlertDialog.Description>
		</AlertDialog.Header>

		<form
			onsubmit={(e) => {
				e.preventDefault();
				handleSubmit();
			}}
			class="space-y-4"
		>
			<ErrorAlert {error} />

			<div class="space-y-2">
				<Label for="channel-name">{m.notif_col_name()}</Label>
				<Input
					id="channel-name"
					bind:value={name}
					placeholder={m.notif_channel_name_placeholder()}
					required
				/>
			</div>

			<div class="space-y-2">
				<Label for="channel-type">{m.notif_col_type()}</Label>
				<Select.Root type="single" bind:value={channelType}>
					<Select.Trigger class="w-full">
						{channelTypeOptions.find((o) => o.value === channelType)?.label ||
							m.notif_select_type()}
					</Select.Trigger>
					<Select.Content>
						{#each channelTypeOptions as option, __index (__index)}
							<Select.Item value={option.value}>{option.label}</Select.Item>
						{/each}
					</Select.Content>
				</Select.Root>
			</div>

			{#if channelType === 'email'}
				<div class="space-y-2">
					<Label>{m.notif_channel_email_recipients()}</Label>
					{#each emailRecipients as recipient, index (index)}
						<div class="flex gap-2">
							<Input
								type="email"
								value={recipient}
								oninput={(event) =>
									(emailRecipients[index] = (event.currentTarget as HTMLInputElement).value)}
								placeholder="email@example.com"
							/>
							{#if emailRecipients.length > 1}
								<Button
									variant="ghost"
									size="icon"
									type="button"
									onclick={() => removeEmailRecipient(index)}
								>
									<Trash2 class="h-4 w-4" />
								</Button>
							{/if}
						</div>
					{/each}
					{#if emailRecipients.length < 10}
						<Button variant="outline" size="sm" type="button" onclick={addEmailRecipient}>
							<Plus class="mr-1 h-3 w-3" />
							{m.notif_channel_email_add()}
						</Button>
					{/if}
				</div>
			{:else if channelType === 'webhook'}
				<div class="space-y-2">
					<Label for="webhook-url">{m.notif_channel_webhook_url()}</Label>
					<Input
						id="webhook-url"
						bind:value={webhookUrl}
						placeholder="https://example.com/webhook"
						class={REPLAY_BLOCK_CLASS}
						required
					/>
				</div>
				<div class="space-y-2">
					<Label for="webhook-method">{m.notif_channel_webhook_method()}</Label>
					<Select.Root type="single" bind:value={webhookMethod}>
						<Select.Trigger class="w-full">
							{webhookMethod}
						</Select.Trigger>
						<Select.Content>
							<Select.Item value="POST">POST</Select.Item>
							<Select.Item value="PUT">PUT</Select.Item>
						</Select.Content>
					</Select.Root>
				</div>
				<div class="space-y-2">
					<Label for="webhook-secret">{m.notif_channel_webhook_secret()}</Label>
					<Input
						id="webhook-secret"
						bind:value={webhookSecret}
						placeholder={m.notif_channel_webhook_secret_placeholder()}
						class={REPLAY_BLOCK_CLASS}
					/>
				</div>
				<div class="space-y-2">
					<Label>{m.notif_channel_webhook_headers()}</Label>
					{#each webhookHeaders as header, index (index)}
						<div class="flex gap-2">
							<Input
								bind:value={header.key}
								placeholder={m.notif_channel_webhook_header_name()}
								class="flex-1"
							/>
							<Input
								bind:value={header.value}
								placeholder={m.notif_channel_webhook_header_value()}
								class="flex-1 {REPLAY_BLOCK_CLASS}"
							/>
							<Button
								variant="ghost"
								size="icon"
								type="button"
								onclick={() => removeWebhookHeader(index)}
							>
								<Trash2 class="h-4 w-4" />
							</Button>
						</div>
					{/each}
					<Button variant="outline" size="sm" type="button" onclick={addWebhookHeader}>
						<Plus class="mr-1 h-3 w-3" />
						{m.notif_channel_webhook_add_header()}
					</Button>
				</div>
			{:else if channelType === 'slack'}
				<div class="space-y-2">
					<Label for="slack-url">{m.notif_channel_slack_url()}</Label>
					<Input
						id="slack-url"
						bind:value={slackWebhookUrl}
						placeholder="https://hooks.slack.com/services/..."
						class={REPLAY_BLOCK_CLASS}
						required
					/>
				</div>
				<div class="space-y-2">
					<Label for="slack-channel">{m.notif_channel_slack_channel()}</Label>
					<Input id="slack-channel" bind:value={slackChannel} placeholder="#alerts" />
				</div>
				<div class="space-y-2">
					<Label for="slack-username">{m.notif_channel_slack_username()}</Label>
					<Input id="slack-username" bind:value={slackUsername} placeholder="Traceway" />
				</div>
			{:else if channelType === 'github'}
				<div class="space-y-2">
					<Label for="gh-token">{m.notif_channel_github_token()}</Label>
					<Input
						id="gh-token"
						type="password"
						bind:value={githubToken}
						placeholder="ghp_..."
						required
					/>
				</div>
				<div class="space-y-2">
					<Label for="gh-owner">{m.notif_channel_github_owner()}</Label>
					<Input id="gh-owner" bind:value={githubOwner} placeholder="owner" required />
				</div>
				<div class="space-y-2">
					<Label for="gh-repo">{m.notif_channel_github_repo()}</Label>
					<Input id="gh-repo" bind:value={githubRepo} placeholder="repo" required />
				</div>
				<div class="space-y-2">
					<Label for="gh-labels">{m.notif_channel_github_labels()}</Label>
					<Input id="gh-labels" bind:value={githubLabels} placeholder="bug, traceway" />
				</div>
			{:else if channelType === 'pushover'}
				<div class="space-y-2">
					<Label for="po-user-key">{m.notif_channel_pushover_user_key()}</Label>
					<Input
						id="po-user-key"
						bind:value={pushoverUserKey}
						placeholder={m.notif_channel_pushover_user_key_placeholder()}
						class={REPLAY_BLOCK_CLASS}
						required
					/>
				</div>
				<div class="space-y-2">
					<Label for="po-app-token">{m.notif_channel_pushover_app_token()}</Label>
					<Input
						id="po-app-token"
						type="password"
						bind:value={pushoverAppToken}
						placeholder={m.notif_channel_pushover_app_token_placeholder()}
						required
					/>
				</div>
				<div class="space-y-2">
					<Label for="po-device">{m.notif_channel_pushover_device()}</Label>
					<Input
						id="po-device"
						bind:value={pushoverDevice}
						placeholder={m.notif_channel_pushover_device_placeholder()}
					/>
				</div>
				<div class="space-y-2">
					<Label for="po-priority">{m.notif_channel_pushover_priority()}</Label>
					<Select.Root type="single" bind:value={pushoverPriority}>
						<Select.Trigger class="w-full">
							{pushoverPriority === '0'
								? m.notif_channel_pushover_priority_normal()
								: pushoverPriority === '1'
									? m.notif_channel_pushover_priority_high()
									: m.notif_channel_pushover_priority_emergency()}
						</Select.Trigger>
						<Select.Content>
							<Select.Item value="0">{m.notif_channel_pushover_priority_normal()}</Select.Item>
							<Select.Item value="1">{m.notif_channel_pushover_priority_high()}</Select.Item>
							<Select.Item value="2">{m.notif_channel_pushover_priority_emergency()}</Select.Item>
						</Select.Content>
					</Select.Root>
				</div>
				{#if pushoverPriority === '2'}
					<div class="space-y-2">
						<Label for="po-retry">{m.notif_channel_pushover_retry()}</Label>
						<Input id="po-retry" type="number" bind:value={pushoverRetry} min={30} />
					</div>
					<div class="space-y-2">
						<Label for="po-expire">{m.notif_channel_pushover_expire()}</Label>
						<Input id="po-expire" type="number" bind:value={pushoverExpire} min={1} max={10800} />
					</div>
					<div class="space-y-2">
						<Label for="po-callback">{m.notif_channel_pushover_callback()}</Label>
						<Input
							id="po-callback"
							bind:value={pushoverCallback}
							placeholder="https://hooks.example.com/acknowledged"
						/>
					</div>
				{/if}
				<div class="space-y-2">
					<Label for="po-sound">{m.notif_channel_pushover_sound()}</Label>
					<Input
						id="po-sound"
						bind:value={pushoverSound}
						placeholder={m.notif_channel_pushover_sound_placeholder()}
					/>
				</div>
				<div class="flex items-center gap-2">
					<input
						id="po-html"
						type="checkbox"
						bind:checked={pushoverHtml}
						class="h-4 w-4 cursor-pointer"
					/>
					<Label for="po-html" class="cursor-pointer">{m.notif_channel_pushover_html()}</Label>
				</div>
				<div class="space-y-2">
					<Label for="po-ttl">{m.notif_channel_pushover_ttl()}</Label>
					<Input id="po-ttl" type="number" bind:value={pushoverTtl} min={0} placeholder="0" />
				</div>
			{:else if channelType === 'telegram'}
				<div class="space-y-2">
					<Label for="tg-bot-token">{m.notif_channel_telegram_bot_token()}</Label>
					<Input
						id="tg-bot-token"
						type="password"
						bind:value={telegramBotToken}
						placeholder={m.notif_channel_telegram_bot_token_placeholder()}
						required
					/>
				</div>
				<div class="space-y-2">
					<Label for="tg-chat-id">{m.notif_channel_telegram_chat_id()}</Label>
					<Input
						id="tg-chat-id"
						bind:value={telegramChatId}
						placeholder={m.notif_channel_telegram_chat_id_placeholder()}
						required
					/>
				</div>
			{:else if channelType === 'escalation'}
				<div class="space-y-2">
					<Label>{m.notif_channel_escalation_label()}</Label>
					{#if escalationPoliciesLoaded && escalationPolicies.length === 0}
						<p class="text-sm text-muted-foreground">
							{m.notif_channel_escalation_empty_prefix()}
							<a
								{...{ href: resolveHref('/on-call?tab=policies') }}
								class="text-blue-600 hover:underline dark:text-blue-400"
								>{m.notif_channel_escalation_on_call_link()}</a
							>{m.notif_channel_escalation_empty_suffix()}
						</p>
					{:else}
						<Select.Root
							type="single"
							value={escalationPolicyId !== null ? String(escalationPolicyId) : undefined}
							onValueChange={(val) => {
								if (val) escalationPolicyId = Number(val);
							}}
						>
							<Select.Trigger class="w-full">
								{escalationPolicies.find((p) => p.id === escalationPolicyId)?.name ??
									m.notif_channel_escalation_select()}
							</Select.Trigger>
							<Select.Content>
								{#each escalationPolicies as policy (policy.id)}
									<Select.Item value={String(policy.id)}>{policy.name}</Select.Item>
								{/each}
							</Select.Content>
						</Select.Root>
					{/if}
					<p class="text-xs text-muted-foreground">
						{m.notif_channel_escalation_test_hint()}
					</p>
				</div>
			{/if}
		</form>

		<AlertDialog.Footer>
			<AlertDialog.Cancel disabled={loading}>{m.notif_action_cancel()}</AlertDialog.Cancel>
			<Button variant={isEditing ? 'default' : 'success'} onclick={handleSubmit} disabled={loading}>
				{#if isEditing}
					<Check class="mr-2 h-4 w-4" />
					{#if loading}
						{m.notif_action_updating()}
					{:else}
						{m.notif_action_update_channel()}
					{/if}
				{:else}
					<Plus class="mr-2 h-4 w-4" />
					{#if loading}
						{m.notif_action_creating()}
					{:else}
						{m.notif_action_new_channel()}
					{/if}
				{/if}
			</Button>
		</AlertDialog.Footer>
	</AlertDialog.Content>
</AlertDialog.Root>
