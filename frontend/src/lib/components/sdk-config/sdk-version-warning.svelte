<script lang="ts">
	import { TriangleAlert } from '@lucide/svelte';
	import { projectsState } from '$lib/state/projects.svelte';
	import { sdkGenerations, sdkPlatform, SDK_PLATFORM_NAMES } from './sdk-config';

	const platform = $derived(sdkPlatform(projectsState.currentProject?.framework));
	const sdk = $derived(SDK_PLATFORM_NAMES[platform]);
	const generations = $derived(sdkGenerations(platform));
</script>

<p class="flex items-center gap-2 text-xs text-muted-foreground">
	<TriangleAlert class="h-3.5 w-3.5 shrink-0 text-amber-500" />
	<span>
		Needs the {sdk} SDK {generations.current}{platform === 'react-native' ? ' or later' : ''}.
		Devices on {generations.legacy} keep sending data but ignore rules.
	</span>
</p>
