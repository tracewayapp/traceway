<script lang="ts">
	import { formatDateTimeMilliseconds } from '$lib/utils/formatters';

	let { timestamp, timezone }: { timestamp: string; timezone: string } = $props();

	const time = $derived(formatDateTimeMilliseconds(timestamp, timezone));
</script>

{time.before}<span class="opacity-60">{time.fraction}</span>{time.after}
