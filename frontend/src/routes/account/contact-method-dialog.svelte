<script lang="ts">
	import * as AlertDialog from '$lib/components/ui/alert-dialog';
	import { Button } from '$lib/components/ui/button';
	import { Input } from '$lib/components/ui/input';
	import { Label } from '$lib/components/ui/label';
	import * as Select from '$lib/components/ui/select';
	import { ErrorAlert } from '$lib/components/ui/error-alert';
	import { Check, Plus } from '@lucide/svelte';
	import { toast } from 'svelte-sonner';
	import { api } from '$lib/api';
	import { getCurrentUserFromToken, type ContactMethod } from '$lib/state/oncall.svelte';
	import { REPLAY_BLOCK_CLASS } from '$lib/utils/self-monitoring';
	import * as m from '$lib/paraglide/messages';

	interface Props {
		open: boolean;
		smsEnabled: boolean;
		// When set, the dialog edits that method instead of creating one.
		method?: ContactMethod | null;
		onSaved: (created?: ContactMethod) => void;
	}

	let { open = $bindable(), smsEnabled, method = null, onSaved }: Props = $props();

	const isEditing = $derived(method !== null);

	let methodType = $state('email');
	let loading = $state(false);
	let error = $state('');

	let email = $state('');
	let slackWebhookUrl = $state('');
	let slackChannel = $state('');
	let slackUsername = $state('');
	let pushoverUserKey = $state('');
	let pushoverAppToken = $state('');
	let telegramBotToken = $state('');
	let telegramChatId = $state('');
	let smsPhoneNumber = $state('');

	const accountEmail = getCurrentUserFromToken()?.email ?? '';
	const emailPlaceholder = $derived(
		accountEmail
			? m.account_cm_email_placeholder_with_email({ email: accountEmail })
			: m.account_cm_email_placeholder_empty()
	);

	// SMS is only offered when the server has Twilio credentials; without them
	// the instance cannot send anything to a phone.
	const methodTypeOptions = $derived([
		{ value: 'email', label: m.account_cm_type_email() },
		{ value: 'slack', label: m.account_cm_type_slack() },
		{ value: 'pushover', label: m.account_cm_type_pushover() },
		{ value: 'telegram', label: m.account_cm_type_telegram() },
		...(smsEnabled ? [{ value: 'sms', label: m.account_cm_type_sms_twilio() }] : [])
	]);

	$effect(() => {
		if (!open) return;
		const editing = method;
		const config = (editing?.config ?? {}) as Record<string, string>;
		methodType = editing?.methodType ?? 'email';
		email = config.email ?? '';
		slackWebhookUrl = config.webhookUrl ?? '';
		slackChannel = config.channel ?? '';
		slackUsername = config.username ?? '';
		pushoverUserKey = config.userKey ?? '';
		pushoverAppToken = config.appToken ?? '';
		telegramBotToken = config.botToken ?? '';
		telegramChatId = config.chatId ?? '';
		smsPhoneNumber = config.phoneNumber ?? '';
		error = '';
	});

	function buildConfig(): Record<string, string> {
		if (methodType === 'email') {
			const config: Record<string, string> = {};
			if (email.trim()) config.email = email.trim();
			return config;
		}
		if (methodType === 'slack') {
			const config: Record<string, string> = { webhookUrl: slackWebhookUrl };
			if (slackChannel) config.channel = slackChannel;
			if (slackUsername) config.username = slackUsername;
			return config;
		}
		if (methodType === 'pushover') {
			return { userKey: pushoverUserKey, appToken: pushoverAppToken };
		}
		if (methodType === 'sms') {
			return { phoneNumber: smsPhoneNumber.trim() };
		}
		return { botToken: telegramBotToken, chatId: telegramChatId };
	}

	async function handleSubmit() {
		loading = true;
		error = '';
		try {
			if (method) {
				const updated = await api.put(`/contact-methods/${method.id}`, {
					methodType,
					config: buildConfig()
				});
				toast.success(m.account_cm_toast_updated(), { position: 'top-center' });
				onSaved(updated);
			} else {
				const created = await api.post('/contact-methods', { methodType, config: buildConfig() });
				toast.success(m.account_cm_toast_created(), { position: 'top-center' });
				onSaved(created);
			}
		} catch (e: unknown) {
			error = e instanceof Error ? e.message : m.account_cm_error_save();
		} finally {
			loading = false;
		}
	}
</script>

<AlertDialog.Root {open} onOpenChange={(isOpen) => (open = isOpen)}>
	<AlertDialog.Content class="max-h-[90vh] max-w-md overflow-y-auto">
		<AlertDialog.Header>
			<AlertDialog.Title
				>{isEditing ? m.account_cm_edit_title() : m.account_new_contact_method()}</AlertDialog.Title
			>
			<AlertDialog.Description>
				{isEditing ? m.account_cm_edit_desc() : m.account_cm_create_desc()}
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
				<Label>{m.account_cm_type_label()}</Label>
				<Select.Root type="single" bind:value={methodType}>
					<Select.Trigger class="w-full">
						{methodTypeOptions.find((o) => o.value === methodType)?.label ||
							m.account_cm_select_type()}
					</Select.Trigger>
					<Select.Content>
						{#each methodTypeOptions as option (option.value)}
							<Select.Item value={option.value}>{option.label}</Select.Item>
						{/each}
					</Select.Content>
				</Select.Root>
			</div>

			{#if methodType === 'email'}
				<div class="space-y-2">
					<Label for="cm-email">{m.account_cm_email_optional_label()}</Label>
					<Input id="cm-email" type="email" bind:value={email} placeholder={emailPlaceholder} />
				</div>
			{:else if methodType === 'slack'}
				<div class="space-y-2">
					<Label for="cm-slack-url">{m.account_cm_slack_url_label()}</Label>
					<Input
						id="cm-slack-url"
						bind:value={slackWebhookUrl}
						placeholder="https://hooks.slack.com/services/..."
						class={REPLAY_BLOCK_CLASS}
						required
					/>
				</div>
				<div class="space-y-2">
					<Label for="cm-slack-channel">{m.account_cm_slack_channel_label()}</Label>
					<Input id="cm-slack-channel" bind:value={slackChannel} placeholder="#pages" />
				</div>
				<div class="space-y-2">
					<Label for="cm-slack-username">{m.account_cm_slack_username_label()}</Label>
					<Input id="cm-slack-username" bind:value={slackUsername} placeholder="Traceway" />
				</div>
			{:else if methodType === 'pushover'}
				<div class="space-y-2">
					<Label for="cm-po-user-key">{m.account_cm_pushover_user_key_label()}</Label>
					<Input
						id="cm-po-user-key"
						bind:value={pushoverUserKey}
						placeholder={m.account_cm_pushover_user_key_placeholder()}
						class={REPLAY_BLOCK_CLASS}
						required
					/>
				</div>
				<div class="space-y-2">
					<Label for="cm-po-app-token">{m.account_cm_pushover_app_token_label()}</Label>
					<Input
						id="cm-po-app-token"
						type="password"
						bind:value={pushoverAppToken}
						placeholder={m.account_cm_pushover_app_token_placeholder()}
						required
					/>
				</div>
			{:else if methodType === 'telegram'}
				<div class="space-y-2">
					<Label for="cm-tg-bot-token">{m.account_cm_telegram_bot_token_label()}</Label>
					<Input
						id="cm-tg-bot-token"
						type="password"
						bind:value={telegramBotToken}
						placeholder={m.account_cm_telegram_bot_token_placeholder()}
						required
					/>
				</div>
				<div class="space-y-2">
					<Label for="cm-tg-chat-id">{m.account_cm_telegram_chat_id_label()}</Label>
					<Input
						id="cm-tg-chat-id"
						bind:value={telegramChatId}
						placeholder={m.account_cm_telegram_chat_id_placeholder()}
						required
					/>
				</div>
			{:else if methodType === 'sms'}
				<div class="space-y-2">
					<Label for="cm-sms-phone">{m.account_cm_sms_phone_label()}</Label>
					<Input
						id="cm-sms-phone"
						bind:value={smsPhoneNumber}
						placeholder="+12025550123"
						required
					/>
					<p class="text-xs text-muted-foreground">
						{m.account_cm_sms_phone_hint()}
					</p>
				</div>
			{/if}
		</form>

		<AlertDialog.Footer>
			<AlertDialog.Cancel disabled={loading}>{m.account_cancel()}</AlertDialog.Cancel>
			<Button variant={isEditing ? 'default' : 'success'} onclick={handleSubmit} disabled={loading}>
				{#if isEditing}
					<Check class="mr-2 h-4 w-4" />
					{loading ? m.account_updating() : m.account_cm_update_button()}
				{:else}
					<Plus class="mr-2 h-4 w-4" />
					{loading ? m.account_creating() : m.account_new_contact_method()}
				{/if}
			</Button>
		</AlertDialog.Footer>
	</AlertDialog.Content>
</AlertDialog.Root>
