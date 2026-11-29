<script lang="ts">
	import * as Alert from '$lib/components/ui/alert';
	import { TriangleAlert } from '@lucide/svelte';
	import { projectsState } from '$lib/state/projects.svelte';
	import { sdkGenerations, sdkPlatform, SDK_PLATFORM_NAMES } from './sdk-config';

	const platform = $derived(sdkPlatform(projectsState.currentProject?.framework));
	const sdk = $derived(SDK_PLATFORM_NAMES[platform]);
	const generations = $derived(sdkGenerations(platform));
</script>

<Alert.Root class="border-amber-500/40 bg-amber-500/5">
	<TriangleAlert />
	<Alert.Title>{sdk} SDK {generations.current} required</Alert.Title>
	<Alert.Description>
		Remote client configuration (OpAMP), rules, and targeted captures work only with the Traceway
		{sdk} SDK {generations.current}{platform === 'react-native' ? ' or later' : ''}. Clients on
		{generations.legacy} continue sending data but do not apply these settings. Check the
		{sdk} SDK version in the session overview.
	</Alert.Description>
</Alert.Root>
