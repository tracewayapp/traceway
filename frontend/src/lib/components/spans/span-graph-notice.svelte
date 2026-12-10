<script lang="ts">
	import type { SpanGraphStatus } from '$lib/types/spans';
	import { WarningCallout } from '$lib/components/ui/warning-callout';
	import * as m from '$lib/paraglide/messages';

	let { status }: { status?: SpanGraphStatus | null } = $props();
</script>

{#if status && status.state !== 'complete'}
	<WarningCallout
		title={status.state === 'unavailable'
			? m.spans_notice_unavailable_title()
			: status.reasons?.includes('row_limit')
				? m.spans_notice_row_limit_title()
				: m.spans_notice_partial_title()}
	>
		{#if status.state === 'unavailable'}
			{m.spans_notice_unavailable_body()}
		{:else if status.reasons?.includes('most_important')}
			{m.spans_notice_most_important_body()}
		{:else if status.reasons?.includes('row_limit')}
			{m.spans_notice_row_limit_body()}
		{:else}
			{m.spans_notice_partial_attrs_body()}
		{/if}
		{#if status.state === 'unavailable' || status.reasons?.includes('row_limit')}
			{m.spans_notice_missing_exceptions()}
		{/if}
		{#if status.omittedAttributes}
			{status.omittedAttributes === 1
				? m.spans_notice_omitted_attrs_one({ count: status.omittedAttributes })
				: m.spans_notice_omitted_attrs_many({ count: status.omittedAttributes })}
		{/if}
	</WarningCallout>
{/if}
