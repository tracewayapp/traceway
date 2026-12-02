<script lang="ts">
	import type { SpanType } from '$lib/utils/span-model';
	import ArrowDownToLine from '@lucide/svelte/icons/arrow-down-to-line';
	import Globe from '@lucide/svelte/icons/globe';
	import Database from '@lucide/svelte/icons/database';
	import Zap from '@lucide/svelte/icons/zap';
	import Send from '@lucide/svelte/icons/send';
	import Inbox from '@lucide/svelte/icons/inbox';
	import Braces from '@lucide/svelte/icons/braces';
	import Bot from '@lucide/svelte/icons/bot';
	import Hexagon from '@lucide/svelte/icons/hexagon';
	import Wrench from '@lucide/svelte/icons/wrench';
	import Brackets from '@lucide/svelte/icons/brackets';
	import ShieldCheck from '@lucide/svelte/icons/shield-check';

	type Props = { type: SpanType; kind?: number; class?: string; style?: string };
	let { type, kind, class: className = 'h-3.5 w-3.5', style = '' }: Props = $props();

	const icons = {
		server: ArrowDownToLine,
		http: Globe,
		db: Database,
		cache: Zap,
		queue: Send,
		internal: Braces,
		agent: Bot,
		llm: Hexagon,
		tool: Wrench,
		embed: Brackets,
		guard: ShieldCheck
	};
	// A consumer receives what a producer sent.
	const Icon = $derived(type === 'queue' && kind === 5 ? Inbox : icons[type]);
</script>

<Icon class={className} {style} strokeWidth={1.75} aria-hidden="true" />
