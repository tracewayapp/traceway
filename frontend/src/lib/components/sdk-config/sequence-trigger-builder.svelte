<script lang="ts">
	import { Button } from '$lib/components/ui/button';
	import { Input } from '$lib/components/ui/input';
	import { Label } from '$lib/components/ui/label';
	import { Plus, Trash2, ArrowUp, ArrowDown } from '@lucide/svelte';
	import {
		isRecordingSequence,
		newTriggerId,
		recordsNativeWireframe,
		type SdkPlatform
	} from './sdk-config';
	import * as m from '$lib/paraglide/messages';
	type Step = {
		match: {
			event: {
				type: 'click' | 'hover' | 'navigation' | 'log';
				value: string;
				mode?: 'exact' | 'contains';
			};
		};
		withinSeconds?: number;
	};
	type Sequence = {
		id: string;
		name: string;
		enabled?: boolean;
		steps: Step[];
		actions: [
			{
				type: 'capture';
				replay: true;
				lookbackSeconds: number;
				durationSeconds: number;
				signals: string[];
			}
		];
		cooldownSeconds: number;
		maxPerSession: number;
	};
	let {
		triggers = $bindable<unknown[]>([]),
		disabled = false,
		platform = 'browser'
	}: {
		triggers?: unknown[];
		disabled?: boolean;
		/**
		 * The project's SDK. An app SDK's steps name widgets or views and screens instead of elements and URL
		 * paths; on iOS and React Native a hover never happens.
		 */
		platform?: SdkPlatform;
	} = $props();
	let app = $derived(platform !== 'browser');
	let reportsHover = $derived(platform !== 'ios' && platform !== 'react-native');
	function sequence(value: unknown): value is Sequence {
		return isRecordingSequence(value);
	}
	function add() {
		triggers = [
			...triggers,
			{
				id: newTriggerId(),
				name: m.sdk_seq_default_name(),
				steps: [{ match: { event: { type: 'click', value: '' } } }],
				actions: [
					{
						type: 'capture',
						replay: true,
						lookbackSeconds: 60,
						durationSeconds: 30,
						signals: ['console', 'navigation', 'userActions', 'network']
					}
				],
				cooldownSeconds: 60,
				maxPerSession: 3
			}
		];
	}
	function move(t: Sequence, i: number, delta: number) {
		const steps = [...t.steps];
		[steps[i], steps[i + delta]] = [steps[i + delta], steps[i]];
		t.steps = steps;
	}
</script>

<div class="space-y-4 rounded-lg border p-4" data-testid="sequence-builder">
	<div>
		<h3 class="font-medium">{m.sdk_seq_heading()}</h3>
		<p class="text-xs text-muted-foreground">
			{app ? m.sdk_seq_desc_app() : m.sdk_seq_desc_browser()}
		</p>
	</div>
	{#each triggers as item, index (item)}
		{#if sequence(item)}
			<div class="space-y-3 rounded-md border p-3" data-testid="sequence-trigger">
				<div class="flex items-end gap-2">
					<div class="flex-1 space-y-1">
						<Label for={`sequence-name-${index}`}>{m.sdk_seq_trigger_name()}</Label><Input
							id={`sequence-name-${index}`}
							bind:value={item.name}
							{disabled}
						/>
					</div>
					<Button
						type="button"
						variant="ghost"
						size="icon"
						aria-label={m.sdk_seq_remove_trigger_aria()}
						onclick={() => (triggers = triggers.filter((_, i) => i !== index))}
						{disabled}><Trash2 class="size-4" /></Button
					>
				</div>
				{#each item.steps as step, i (step)}
					<div class="space-y-2 rounded border bg-muted/20 p-3" data-testid="sequence-step">
						<div class="flex items-center gap-2">
							<span class="text-sm font-medium">{m.sdk_step_number({ number: i + 1 })}</span>
							<div class="ml-auto flex gap-1">
								{#if i > 0}<Button
										type="button"
										variant="ghost"
										size="icon"
										aria-label={m.sdk_seq_move_step_up_aria({ number: i + 1 })}
										onclick={() => move(item, i, -1)}
										{disabled}><ArrowUp class="size-3" /></Button
									>{/if}
								{#if i < item.steps.length - 1}<Button
										type="button"
										variant="ghost"
										size="icon"
										aria-label={m.sdk_seq_move_step_down_aria({ number: i + 1 })}
										onclick={() => move(item, i, 1)}
										{disabled}><ArrowDown class="size-3" /></Button
									>{/if}
								{#if item.steps.length > 1}<Button
										type="button"
										variant="ghost"
										size="icon"
										aria-label={m.sdk_seq_remove_step_aria({ number: i + 1 })}
										onclick={() => (item.steps = item.steps.filter((_, n) => n !== i))}
										{disabled}><Trash2 class="size-3" /></Button
									>{/if}
							</div>
						</div>
						<div class="grid gap-2 sm:grid-cols-[140px_1fr]">
							<div class="space-y-1">
								<Label for={`seq-type-${index}-${i}`}>{m.sdk_seq_event_label()}</Label><select
									id={`seq-type-${index}-${i}`}
									class="h-9 w-full rounded-md border bg-background px-2 text-sm"
									bind:value={step.match.event.type}
									{disabled}
									><option value="click"
										>{app ? m.sdk_seq_event_tap() : m.sdk_seq_event_click()}</option
									>{#if reportsHover || step.match.event.type === 'hover'}<option value="hover"
											>{m.sdk_seq_event_hover()}</option
										>{/if}<option value="navigation">{m.sdk_seq_event_navigation()}</option><option
										value="log">{m.sdk_seq_event_log()}</option
									></select
								>
							</div>
							<div class="space-y-1">
								<Label for={`seq-value-${index}-${i}`}
									>{step.match.event.type === 'navigation'
										? m.sdk_seq_route_pattern()
										: step.match.event.type === 'log'
											? m.sdk_seq_log_message()
											: platform === 'flutter'
												? m.sdk_seq_widget_selector()
												: recordsNativeWireframe(platform)
													? m.sdk_seq_view_selector()
													: m.sdk_seq_css_selector()}</Label
								><Input
									id={`seq-value-${index}-${i}`}
									bind:value={step.match.event.value}
									placeholder={step.match.event.type === 'navigation'
										? '/users/{id}'
										: step.match.event.type === 'log'
											? m.sdk_seq_log_placeholder()
											: platform === 'flutter'
												? '#pay or ElevatedButton[text="Pay now"]'
												: platform === 'ios'
													? '#pay or UIButton[text="Pay now"]'
													: platform === 'android'
														? '#pay or MaterialButton[text="Pay now"]'
														: platform === 'react-native'
															? 'ReactViewGroup[key="pay"]'
															: '#someId .some-class'}
									{disabled}
								/>
							</div>
						</div>
						{#if step.match.event.type === 'log'}<div class="space-y-1">
								<Label for={`seq-mode-${index}-${i}`}>{m.sdk_seq_message_matching()}</Label><select
									id={`seq-mode-${index}-${i}`}
									class="h-9 w-full rounded-md border bg-background px-2 text-sm"
									value={step.match.event.mode ?? 'exact'}
									onchange={(e) =>
										(step.match.event.mode = e.currentTarget.value as 'exact' | 'contains')}
									{disabled}
									><option value="exact">{m.sdk_seq_match_exact()}</option><option value="contains"
										>{m.sdk_seq_match_contains()}</option
									></select
								>
							</div>{/if}
						{#if i > 0}<div class="space-y-1">
								<Label for={`seq-within-${index}-${i}`}>{m.sdk_seq_within_seconds()}</Label><Input
									id={`seq-within-${index}-${i}`}
									type="number"
									min="1"
									max="300"
									bind:value={step.withinSeconds}
									{disabled}
								/>
							</div>{/if}
					</div>
				{/each}
				{#if item.steps.length < 5}<Button
						type="button"
						variant="outline"
						size="sm"
						onclick={() =>
							(item.steps = [
								...item.steps,
								{ match: { event: { type: 'navigation', value: '' } }, withinSeconds: 30 }
							])}
						{disabled}><Plus class="size-3" /> {m.sdk_seq_add_step()}</Button
					>{/if}
				<div class="grid gap-3 sm:grid-cols-2">
					<div class="space-y-1">
						<Label for={`seq-before-${index}`}>{m.sdk_seq_replay_lookback()}</Label><Input
							id={`seq-before-${index}`}
							type="number"
							min="1"
							max="86400"
							bind:value={item.actions[0].lookbackSeconds}
							{disabled}
						/>
					</div>
					<div class="space-y-1">
						<Label for={`seq-after-${index}`}>{m.sdk_seq_continue_recording()}</Label><Input
							id={`seq-after-${index}`}
							type="number"
							min="1"
							max="86400"
							bind:value={item.actions[0].durationSeconds}
							{disabled}
						/>
					</div>
					<div class="space-y-1">
						<Label for={`seq-cooldown-${index}`}>{m.sdk_seq_cooldown()}</Label><Input
							id={`seq-cooldown-${index}`}
							type="number"
							min="0"
							bind:value={item.cooldownSeconds}
							{disabled}
						/>
					</div>
					<div class="space-y-1">
						<Label for={`seq-limit-${index}`}>{m.sdk_seq_captures_per_session()}</Label><Input
							id={`seq-limit-${index}`}
							type="number"
							min="0"
							bind:value={item.maxPerSession}
							{disabled}
						/>
					</div>
				</div>
			</div>
		{:else}<p class="text-xs text-muted-foreground">
				{m.sdk_seq_advanced_preserved()}
			</p>{/if}
	{/each}
	{#if triggers.length < 20}<Button type="button" variant="outline" onclick={add} {disabled}
			><Plus class="size-4" /> {m.sdk_seq_add_recording_trigger()}</Button
		>{/if}
	{#snippet codeText(text: string)}
		{#each text.split('`') as part, idx (idx)}
			{#if idx % 2 === 1}<code>{part}</code>{:else}{part}{/if}
		{/each}
	{/snippet}
	{#if !triggers.some(sequence)}
		<!-- The selector reference only matters once there is a step to write. -->
	{:else if platform === 'ios'}
		<div class="space-y-1.5 text-xs text-muted-foreground">
			<p>{m.sdk_seq_help_ios_intro()}</p>
			<ul class="list-disc space-y-0.5 pl-4">
				<li><code>UIButton</code> — {m.sdk_seq_help_ios_class()}</li>
				<li><code>#pay</code> — <code>accessibilityIdentifier</code></li>
				<li>
					<code>[text="Pay now"]</code>, <code>[text^="Pay"]</code> — {m.sdk_seq_help_ios_text()}
				</li>
				<li><code>[label="Delete"]</code> — <code>accessibilityLabel</code></li>
				<li><code>[key="42"]</code> — <code>tag</code></li>
				<li>
					<code>[identifier="order.42"]</code> — {@render codeText(m.sdk_seq_help_ios_identifier())}
				</li>
				<li><code>[type="_PayButton"]</code> — {m.sdk_seq_help_ios_type()}</li>
				<li><code>.button</code> — {m.sdk_seq_help_ios_role()}</li>
				<li><code>#cart UIButton</code> — {m.sdk_seq_help_combinators()}</li>
			</ul>
			<p>{@render codeText(m.sdk_seq_help_ios_footer({ routeParam: '{id}' }))}</p>
		</div>
	{:else if platform === 'android'}
		<div class="space-y-1.5 text-xs text-muted-foreground">
			<p>{m.sdk_seq_help_android_intro()}</p>
			<ul class="list-disc space-y-0.5 pl-4">
				<li>
					<code>MaterialButton</code> — {@render codeText(m.sdk_seq_help_android_class())}
				</li>
				<li><code>#pay</code> — {@render codeText(m.sdk_seq_help_android_id())}</li>
				<li>
					<code>[text="Pay now"]</code>, <code>[text^="Pay"]</code> — {m.sdk_seq_help_android_text()}
				</li>
				<li><code>[label="Delete"]</code> — {m.sdk_seq_help_android_label()}</li>
				<li><code>[key="42"]</code> — <code>android:tag</code></li>
				<li>
					<code>[identifier="order.42"]</code> — {@render codeText(
						m.sdk_seq_help_android_identifier()
					)}
				</li>
				<li><code>[type="com.example.PayButton"]</code> — {m.sdk_seq_help_android_type()}</li>
				<li><code>.button</code> — {m.sdk_seq_help_android_role()}</li>
				<li><code>#cart MaterialButton</code> — {m.sdk_seq_help_combinators()}</li>
			</ul>
			<p>{@render codeText(m.sdk_seq_help_android_footer({ routeParam: '{id}' }))}</p>
		</div>
	{:else if platform === 'react-native'}
		<p class="text-xs text-muted-foreground">
			{@render codeText(m.sdk_seq_help_react_native_formatted({ routeParam: '{id}' }))}
		</p>
	{:else if platform === 'flutter'}
		<div class="space-y-1.5 text-xs text-muted-foreground">
			<p>{m.sdk_seq_help_flutter_intro()}</p>
			<ul class="list-disc space-y-0.5 pl-4">
				<li><code>ElevatedButton</code> — {m.sdk_seq_help_flutter_class()}</li>
				<li><code>#pay</code> — {@render codeText(m.sdk_seq_help_flutter_id())}</li>
				<li>
					<code>[text="Pay now"]</code>, <code>[text^="Pay"]</code> — {m.sdk_seq_help_flutter_text()}
				</li>
				<li><code>[label="Delete"]</code> — {m.sdk_seq_help_flutter_label()}</li>
				<li><code>[key="42"]</code> — <code>ValueKey(42)</code></li>
				<li>
					<code>[identifier="order.42"]</code> — {@render codeText(
						m.sdk_seq_help_flutter_identifier()
					)}
				</li>
				<li><code>[type="_PayButton"]</code> — {m.sdk_seq_help_flutter_type()}</li>
				<li><code>.button</code> — {m.sdk_seq_help_flutter_role()}</li>
				<li><code>#cart ElevatedButton</code> — {m.sdk_seq_help_combinators()}</li>
			</ul>
			<p>{@render codeText(m.sdk_seq_help_flutter_footer({ routeParam: '{id}' }))}</p>
		</div>
	{:else}
		<p class="text-xs text-muted-foreground">
			{m.sdk_seq_help_browser()}
		</p>
	{/if}
</div>
