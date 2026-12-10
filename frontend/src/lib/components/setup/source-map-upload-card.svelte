<script lang="ts">
	import {
		Card,
		CardContent,
		CardDescription,
		CardHeader,
		CardTitle
	} from '$lib/components/ui/card';
	import { KeyRound } from '@lucide/svelte';
	import { projectsState, isProjectReadonly } from '$lib/state/projects.svelte';
	import SourceMapSetup from '$lib/components/source-map-setup.svelte';
	import * as m from '$lib/paraglide/messages';

	let projectWithToken = $derived(projectsState.currentProject);

	// Flutter, iOS and Android upload debug symbols (symbols, dSYMs, R8 mappings); browsers upload source maps.
	const uploadsSymbols = $derived(
		projectWithToken?.framework === 'flutter' ||
			projectWithToken?.framework === 'ios' ||
			projectWithToken?.framework === 'android'
	);

	const isReadonly = $derived(isProjectReadonly(projectsState.currentProject));
</script>

{#if projectWithToken && !isReadonly}
	<Card>
		<CardHeader>
			<CardTitle class="flex items-center gap-2">
				<KeyRound class="h-5 w-5" />
				{uploadsSymbols ? m.setup_symbol_upload_title() : m.setup_source_map_upload_title()}
			</CardTitle>
			{#if !uploadsSymbols}
				<CardDescription>
					{m.setup_source_map_upload_desc()}
				</CardDescription>
			{/if}
		</CardHeader>
		<CardContent>
			<SourceMapSetup />
		</CardContent>
	</Card>
{/if}
