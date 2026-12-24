<script lang="ts">
	import type { HealthLevel } from '$lib/utils/project-health';
	import * as m from '$lib/paraglide/messages';

	let { level }: { level: HealthLevel } = $props();

	const LABELS: Record<HealthLevel, () => string> = {
		down: m.org_home_level_down,
		warn: m.org_home_level_warn,
		ok: m.org_home_level_ok
	};
	const DOTS: Record<HealthLevel, string> = {
		down: 'bg-red-600 dark:bg-red-500',
		warn: 'bg-amber-500',
		ok: 'bg-emerald-500'
	};
</script>

<span class="inline-flex shrink-0 items-center gap-1.5 text-sm font-medium">
	<span class="size-2.5 rounded-full {DOTS[level]}"></span>
	{LABELS[level]()}
</span>
