<script lang="ts">
	import { resolve } from '$app/paths';
	import { page } from '$app/state';
	import { ErrorDisplay } from '$lib/components/ui/error-display';
	import { createRowClickHandler } from '$lib/utils/navigation';
	import * as m from '$lib/paraglide/messages';

	const status = $derived(page.status);
	const errorMessage = $derived(page.error?.message);
</script>

<ErrorDisplay
	{status}
	title={status === 404 ? m.shell_error_page_not_found() : m.shell_error_something_went_wrong()}
	description={errorMessage ||
		(status === 404
			? m.shell_error_page_not_found_description()
			: m.shell_error_unexpected_description())}
	onBack={createRowClickHandler(resolve('/'))}
	backLabel={m.shell_go_to_dashboard()}
/>
